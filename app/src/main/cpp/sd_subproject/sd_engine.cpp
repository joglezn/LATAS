// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "sd_engine.h"
#include "../latas_lang.h"

#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <sched.h>
#include <vector>

#include "npu_engine.h"
#include "progress.h"
#include "stable-diffusion.h"

// Private (static) copy of the stb PNG writer so it cannot clash with the one inside sd.cpp.
#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include "stb_image_write.h"

#define LOG_TAG "LATAS_SD"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace latas_sd {

static std::mutex g_mutex;

// Steps of the current picture: progress reports with this count are sampling steps; other
// counts are model loading or VAE tiles.
static std::atomic<int> g_sample_steps{0};

// Where the picture is, from the engine's own log lines (the progress callback alone cannot tell the
// loading of a model, the sampling steps and the decoding tiles apart: a model with as many tensors
// as steps looked like the end of sampling).
static std::atomic<int> g_phase{0};  // 0 loading/encoding, 1 sampling, 2 decoding

static void note_phase(const char * text) {
    using namespace latas_progress;
    int bi = 0, bn = 0;
    if (const char * g = strstr(text, "generating image:")) {
        if (sscanf(g, "generating image: %d/%d", &bi, &bn) == 2 && bn > 0) {
            latas_progress::set_batch(bi - 1, bn);
        }
    }
    if (strstr(text, "sampling using")) {
        g_phase = 1;
        set(SAMPLING, 0, g_sample_steps.load(), 0.0f);
    } else if (strstr(text, "decoding ") && strstr(text, "latent")) {
        g_phase = 2;
        set(DECODING);
    }
}

static void log_cb(enum sd_log_level_t level, const char * text, void * /*data*/) {
    note_phase(text);
    int prio = ANDROID_LOG_INFO;
    if (level == SD_LOG_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == SD_LOG_WARN) prio = ANDROID_LOG_WARN;
    else if (level == SD_LOG_DEBUG || level == SD_LOG_VERBOSE) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "%s", text);
}

static void progress_cb(int step, int steps, float time, void * /*data*/) {
    LOGI("step %d/%d (%.1fs/it)", step, steps, time);
    using namespace latas_progress;
    const int phase = g_phase.load();
    if (phase == 1 && steps == g_sample_steps.load()) {
        set(SAMPLING, step, steps, time);       // a sampling step
    } else if (phase == 2) {
        set(DECODING, step, steps, time);       // a decoding tile
    }                                           // otherwise: tensors being loaded; the stage stays LOADING
}

// Restricts the calling thread (and so the worker threads ggml creates from it, which inherit the
// mask) to the phone's performance cores while drawing: the slow efficiency cores otherwise make
// every step wait for them. The previous mask is put back by the destructor.
struct FastCores {
    cpu_set_t old{};
    bool active = false;
    FastCores() {
        std::vector<int> ids;
        std::vector<long> freq;
        for (int i = 0; i < CPU_SETSIZE && i < 32; ++i) {
            char path[96];
            snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
            FILE * f = fopen(path, "r");
            if (!f) break;
            long khz = 0;
            if (fscanf(f, "%ld", &khz) != 1) khz = 0;
            fclose(f);
            if (khz <= 0) return;
            ids.push_back(i);
            freq.push_back(khz);
        }
        if (ids.size() < 2 || sched_getaffinity(0, sizeof(old), &old) != 0) return;
        allowed = CPU_COUNT(&old);
        const long slowest = *std::min_element(freq.begin(), freq.end());
        cpu_set_t fast;
        CPU_ZERO(&fast);
        int n_fast = 0, n = 0;
        // Only the performance cores Android lets the app use right now (in the background it can
        // allow only the slow ones; the earlier version asked for cores the app could not have).
        for (size_t k = 0; k < ids.size(); ++k) {
            if (freq[k] <= slowest) continue;
            ++n_fast;
            if (CPU_ISSET(ids[k], &old)) { CPU_SET(ids[k], &fast); ++n; }
        }
        restricted = n_fast >= 2 && n < 2;
        if (restricted) {
            LOGE("CPU restricted by Android: %d allowed CPUs, no performance core; the image will be very slow", allowed);
            return;
        }
        if (n < 2) return;
        active = sched_setaffinity(0, sizeof(fast), &fast) == 0;
        if (active) {
            threads = n;
            LOGI("Image threads limited to the %d allowed performance cores", n);
        }
    }
    int threads = 0;      // cores to use when limited (0 = no limit)
    int allowed = 0;      // CPUs the app may use
    bool restricted = false;
    ~FastCores() { if (active) sched_setaffinity(0, sizeof(old), &old); }
};

// Image model kept between the pictures of one request (see generate's keep_loaded).
static sd_ctx_t * g_kept_ctx = nullptr;
static std::string g_kept_key;
static std::atomic<bool> g_cores_restricted{false};

// Where the current picture runs, in words for the Telegram status ("CPU, 5 núcleos rápidos", …).
static std::mutex g_info_mutex;
static std::string g_info;

static void set_info(const std::string & s) {
    std::lock_guard<std::mutex> lock(g_info_mutex);
    g_info = s;
}

static void release_kept_ctx() {
    if (g_kept_ctx != nullptr) {
        sd_ctx_free(g_kept_ctx);
        g_kept_ctx = nullptr;
        g_kept_key.clear();
        LOGI("Image model released");
    }
}

static bool ends_with(const std::string & s, const char * suffix) {
    const size_t n = strlen(suffix);
    return s.size() >= n && s.compare(s.size() - n, n, suffix) == 0;
}

// Writes the picture: JPEG for a ".jpg" path (2048 px pictures), PNG otherwise.
static bool write_image(const std::string & path, int w, int h, const uint8_t * rgb) {
    return (ends_with(path, ".jpg") ? stbi_write_jpg(path.c_str(), w, h, 3, rgb, 93)
                                    : stbi_write_png(path.c_str(), w, h, 3, rgb, w * 3)) != 0;
}

static std::string last_error(const char * what) {
    const char * e = sd_get_last_error();
    return std::string("ERROR: ") + what + (e ? std::string(": ") + e : std::string());
}

std::string generate(
        const std::string & model_path,
        const std::string & prompt,
        const std::string & negative_prompt,
        int width,
        int height,
        int steps,
        long long seed,
        int n_threads,
        const std::string & taesd_path,
        float guidance,
        const std::string & sampler,
        const std::string & scheduler,
        const std::string & llm_path,
        const std::string & vae_path,
        bool gpu,
        bool step_cache,
        bool keep_loaded,
        const std::string & lib_dir,
        const std::string & upscaler_model,
        int upscale_to,
        const std::string & init_rgb_path,
        float strength,
        const std::string & out_png_path,
        int count) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (count < 1) count = 1;
    latas_progress::set_batch(0, count);
    FastCores fast_cores;
    g_cores_restricted = fast_cores.restricted;
    if (gpu) {
        set_info("GPU (OpenCL)");
    } else if (fast_cores.restricted) {
        set_info(lt("CPU, ⚠️ Android only allows ", "CPU, ⚠️ Android solo deja ") + std::to_string(fast_cores.allowed) + lt(" slow cores", " núcleos lentos"));
    } else if (fast_cores.threads > 0) {
        set_info("CPU, " + std::to_string(fast_cores.threads) + lt(" fast cores", " núcleos rápidos"));
    } else {
        set_info("CPU");
    }
    // Never more threads than cores to run them on: they wait for each other at every step.
    if (fast_cores.threads > 0) n_threads = std::min(n_threads > 0 ? n_threads : fast_cores.threads, fast_cores.threads);
    else if (fast_cores.allowed > 0 && n_threads > fast_cores.allowed) n_threads = fast_cores.allowed;
    const bool split = !llm_path.empty();
    // A model kept loaded from the previous picture of the same request (/img --n) is reused when
    // nothing that shapes the context changed.
    const std::string key = model_path + "|" + llm_path + "|" + vae_path + "|" + taesd_path + "|" +
                            (gpu ? "gpu" : "cpu") + "|" + std::to_string(n_threads);
    g_sample_steps = steps;
    g_phase = 0;
    latas_progress::set(latas_progress::LOADING);
    // The pictures of the call: raw RGB each, all the same size.
    std::vector<std::vector<uint8_t>> pictures;
    int pw = 0, ph = 0;

    // Start picture for image-to-image: raw RGB, exactly width x height.
    sd_tensor_t * init_tensor = nullptr;
    std::string init_error;
    if (!init_rgb_path.empty()) {
        std::vector<uint8_t> raw;
        if (FILE * f = fopen(init_rgb_path.c_str(), "rb")) {
            fseek(f, 0, SEEK_END);
            const long n = ftell(f);
            fseek(f, 0, SEEK_SET);
            if (n > 0) {
                raw.resize((size_t) n);
                if (fread(raw.data(), 1, raw.size(), f) != raw.size()) raw.clear();
            }
            fclose(f);
        }
        if (raw.size() != (size_t) width * height * 3) {
            init_error = "ERROR: " + lt("the starting picture does not have the expected size", "la imagen de partida no tiene el tamaño esperado");
        } else {
            const int64_t shape[3] = {3, width, height};
            init_tensor = sd_tensor_create(SD_TENSOR_U8, 3, shape, raw.data(), raw.size());
            if (init_tensor == nullptr) init_error = "ERROR: " + lt("the starting picture could not be prepared", "no se pudo preparar la imagen de partida");
        }
    }

    sd_set_log_callback(log_cb, nullptr);
    sd_set_progress_callback(progress_cb, nullptr);

    sd_ctx_t * ctx = nullptr;
    sd_result_t * result = nullptr;
    sd_ctx_opt_t * ctx_opt = sd_ctx_opt_create();
    sd_img_gen_opt_t * img_opt = sd_img_gen_opt_create();
    std::string out = "OK";

    auto fail = [&](const char * what) { out = last_error(what); };

    if (!ctx_opt || !img_opt) {
        out = "ERROR: " + lt("out of memory creating the options", "sin memoria al crear las opciones");
    } else if (split && (sd_opt_set_string(ctx_opt, "diffusion_model_path", model_path.c_str()) != SD_STATUS_OK ||
                         sd_opt_set_string(ctx_opt, "llm_path", llm_path.c_str()) != SD_STATUS_OK ||
                         (!vae_path.empty() && sd_opt_set_string(ctx_opt, "vae_path", vae_path.c_str()) != SD_STATUS_OK))) {
        // A model in parts (Z-Image: transformer, Qwen3 text encoder, Flux VAE). Each part is loaded
        // when first used, so the text encoder runs before the transformer is read in.
        fail(lt("model part paths", "rutas del modelo por partes").c_str());
    } else if (!split && sd_opt_set_string(ctx_opt, "model_path", model_path.c_str()) != SD_STATUS_OK) {
        fail("model_path");
    } else if (sd_opt_set_int(ctx_opt, "n_threads", n_threads > 0 ? n_threads : 4) != SD_STATUS_OK) {
        fail("n_threads");
    } else if (sd_opt_set_string(ctx_opt, "backend", gpu ? "CPU,diffusion=GPUOpenCL" : "CPU") != SD_STATUS_OK) {
        // Always explicit: the build has the OpenCL backend and the default would pick the GPU,
        // which was slower than the CPU for the SD UNets. With `gpu` only the diffusion model
        // (Z-Image's transformer, mostly Q4_0 matrix products the Adreno kernels are tuned for)
        // runs there; text encoder and VAE stay on the CPU.
        fail("backend");
    } else if (sd_opt_set_bool(ctx_opt, "diffusion_flash_attn", true) != SD_STATUS_OK) {
        // Flash attention in the UNet: the 4096x4096 attention matrices of a 64x64 latent are
        // never built, which saves memory traffic (and RAM) on the CPU.
        fail("diffusion_flash_attn");
    } else if (sd_opt_set_bool(ctx_opt, "enable_mmap", true) != SD_STATUS_OK) {
        // Map the weights instead of reading them into new buffers: faster to load each time
        // (the model is loaded per picture) and the pages can be dropped instead of swapped.
        fail("enable_mmap");
    } else if (!split && sd_opt_set_string(ctx_opt, "prediction", "eps") != SD_STATUS_OK) {
        // Both SD-Turbo and SDXL-Turbo are eps-prediction models. Stating it skips the
        // automatic detection, a full UNet pass that took ~42 s on the phone.
        fail("prediction");
    } else if (!taesd_path.empty() &&
               sd_opt_set_string(ctx_opt, "taesd_path", taesd_path.c_str()) != SD_STATUS_OK) {
        // The full VAE decode took 240 s and a 1.6 GB buffer on the phone (it runs at the
        // full 512x512 resolution); the tiny autoencoder decodes in a second or two with a
        // small, mostly invisible loss of detail.
        fail("taesd_path");
    } else {
        LOGI("Image settings: %dx%d, %d steps, cfg %.1f, %s / %s, %s%s", width, height, steps, guidance,
             sampler.c_str(), scheduler.empty() ? "model default" : scheduler.c_str(), gpu ? "GPU (OpenCL)" : "CPU",
             step_cache ? ", step cache" : "");
        bool created = false;
        if (g_kept_ctx != nullptr && g_kept_key == key) {
            ctx = g_kept_ctx;
            created = true;
            latas_progress::set(latas_progress::ENCODING);   // nothing to load: only the prompt is encoded again
            LOGI("Reusing the image model already loaded");
        } else {
            release_kept_ctx();
            LOGI("Loading image model: %s (decoder: %s)", model_path.c_str(),
                 taesd_path.empty() ? "full VAE, tiled" : taesd_path.c_str());
            created = sd_ctx_create(ctx_opt, &ctx) == SD_STATUS_OK && ctx != nullptr;
        }
        if (!created && gpu) {
            // No usable OpenCL device (or the model does not fit there): draw on the CPU instead.
            LOGE("GPU context failed (%s); retrying on the CPU", sd_get_last_error() ? sd_get_last_error() : "?");
            set_info(lt("CPU (the GPU could not be used)", "CPU (la GPU no se pudo usar)"));
            if (ctx) { sd_ctx_free(ctx); ctx = nullptr; }
            created = sd_opt_set_string(ctx_opt, "backend", "CPU") == SD_STATUS_OK &&
                      sd_ctx_create(ctx_opt, &ctx) == SD_STATUS_OK && ctx != nullptr;
        }
        if (!init_error.empty()) {
            out = init_error;
        } else if (!created) {
            fail(lt("the image model could not be loaded", "no se pudo cargar el modelo de imagen").c_str());
        } else if (sd_opt_set_string(img_opt, "prompt", prompt.c_str()) != SD_STATUS_OK ||
                   sd_opt_set_string(img_opt, "negative_prompt", negative_prompt.c_str()) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "width", width) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "height", height) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "seed", seed) != SD_STATUS_OK ||
                   // One load of the model and one encoding of the prompt for all the pictures (seeds seed, seed+1, ...).
                   (count > 1 && sd_opt_set_int(img_opt, "batch_count", count) != SD_STATUS_OK) ||
                   sd_opt_set_int(img_opt, "sample.steps", steps) != SD_STATUS_OK ||
                   sd_opt_set_string(img_opt, "sample.method", sampler.empty() ? "euler_a" : sampler.c_str()) != SD_STATUS_OK ||
                   // "Trailing" timesteps (999, 499 for 2 steps), as the Turbo models are run in diffusers.
                   // The default "discrete" schedule spaces them 999 -> 0, so with 2 steps the second UNet
                   // pass ran at t = 0 and did almost nothing: half the time for a 1-step picture.
                   (!scheduler.empty() && sd_opt_set_string(img_opt, "sample.scheduler", scheduler.c_str()) != SD_STATUS_OK) ||
                   // Step cache for diffusion transformers (DBCache + TaylorSeer): steps whose first blocks
                   // barely change reuse the rest of the network. Warm-up lowered from 8 to 2 steps,
                   // otherwise a 5-8 step run would never use it.
                   (step_cache && (sd_opt_set_string(img_opt, "cache.mode", "cache_dit") != SD_STATUS_OK ||
                                   sd_opt_set_int(img_opt, "cache.max_warmup_steps", 2) != SD_STATUS_OK)) ||
                   // The Turbo models are distilled for guidance-free sampling (1); > 1 makes the
                   // negative prompt count, at two UNet passes per step.
                   sd_opt_set_float(img_opt, "sample.guidance.txt_cfg", guidance >= 1.0f ? guidance : 1.0f) != SD_STATUS_OK ||
                   // Image-to-image: the model starts from the given picture, noised to `strength`.
                   (init_tensor != nullptr && (sd_opt_set_tensor(img_opt, "init_image", init_tensor) != SD_STATUS_OK ||
                                               sd_opt_set_float(img_opt, "strength", strength) != SD_STATUS_OK)) ||
                   // Without TAESD, decode the full VAE in tiles: the untiled decode needs a
                   // 1.6 GB buffer, which pushes the phone into swapping.
                   (taesd_path.empty() &&
                    sd_opt_set_bool(img_opt, "vae_tiling.enabled", true) != SD_STATUS_OK)) {
            fail(lt("generation options", "opciones de generación").c_str());
        } else if (sd_generate_image(ctx, img_opt, &result) != SD_STATUS_OK || result == nullptr) {
            fail(lt("generation failed", "falló la generación").c_str());
        } else if (sd_result_get_image_count(result) < 1) {
            out = "ERROR: " + lt("the model returned no picture", "el modelo no devolvió ninguna imagen");
        } else {
            const int n_images = std::min<int>(count, (int) sd_result_get_image_count(result));
            for (int i = 0; i < n_images && out == "OK"; ++i) {
                const sd_tensor_t * img = sd_result_get_image(result, i);
                const int channels = (int) sd_tensor_dim(img, 0);
                const int w = (int) sd_tensor_dim(img, 1);
                const int h = (int) sd_tensor_dim(img, 2);
                const void * data = sd_tensor_data(img);
                if (!data || channels != 3) {
                    out = "ERROR: " + lt("the generated picture does not have the expected format", "la imagen generada no tiene el formato esperado");
                } else {
                    pictures.emplace_back((const uint8_t *) data, (const uint8_t *) data + (size_t) w * h * 3);
                    pw = w;
                    ph = h;
                }
            }
        }
    }

    sd_result_free(result);
    if (init_tensor != nullptr) sd_tensor_free(init_tensor);
    if (keep_loaded && ctx != nullptr && out == "OK") {
        // More pictures follow in this request: keep the weights (released by release()).
        g_kept_ctx = ctx;
        g_kept_key = key;
    } else {
        if (ctx == g_kept_ctx) g_kept_ctx = nullptr;
        sd_ctx_free(ctx);  // free the weights right away: the LLM needs the RAM
    }
    sd_opt_free(ctx_opt);
    sd_opt_free(img_opt);

    if (out == "OK") {
        for (size_t i = 0; i < pictures.size() && out == "OK"; ++i) {
            std::vector<uint8_t> & pixels = pictures[i];
            int w = pw, h = ph;
            // Same Real-ESRGAN upscaler as the NPU models, when this phone has it (only logged if it fails).
            if (!upscaler_model.empty() && upscale_to > w) {
                latas_progress::set(latas_progress::UPSCALING);
                const std::string err = latas_npu::upscale_image(lib_dir, upscaler_model, pixels, w, h, upscale_to);
                if (!err.empty()) LOGE("upscale skipped: %s", err.c_str());
            }
            const std::string path = batch_path(out_png_path, (int) i, count);
            if (!write_image(path, w, h, pixels.data())) {
                out = "ERROR: " + lt("the picture could not be saved", "no se pudo guardar la imagen");
            } else {
                LOGI("Image written: %s (%dx%d)", path.c_str(), w, h);
            }
        }
    }
    latas_progress::set(latas_progress::IDLE);
    return out;
}

std::string batch_path(const std::string & path, int index, int count) {
    if (count <= 1) return path;
    const size_t dot = path.find_last_of('.');
    const size_t slash = path.find_last_of('/');
    const std::string tag = "_" + std::to_string(index);
    return (dot == std::string::npos || (slash != std::string::npos && dot < slash)) ? path + tag : path.substr(0, dot) + tag + path.substr(dot);
}

std::string generate_npu(
        const std::string & model_dir,
        const std::string & lib_dir,
        const std::string & prompt,
        const std::string & negative_prompt,
        int steps,
        float guidance,
        long long seed,
        int sd_version,
        const std::string & upscaler_model,
        int upscale_to,
        int refine_steps,
        int refine_passes,
        const std::string & init_encoder_model,
        const std::string & init_rgb_path,
        float strength,
        const std::string & out_png_path,
        bool keep_loaded,
        int schedule,
        int count) {
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<uint8_t> init_rgb;
    if (count > 1 && sd_version == 3 && init_encoder_model.empty()) {
        // NPU XL: several pictures from one load of the networks and one encoding of the prompt.
        set_info("NPU");
        latas_progress::set_batch(0, count);
        latas_progress::set(latas_progress::LOADING);
        std::vector<latas_npu::Image> imgs = latas_npu::generate_many(model_dir, lib_dir, prompt, negative_prompt, steps, guidance,
                                                                        (uint64_t) seed, upscaler_model, upscale_to, count,
                                                                        refine_steps, refine_passes, schedule);
        latas_progress::set(latas_progress::IDLE);
        for (const latas_npu::Image & img : imgs) if (!img.error.empty()) return "ERROR: " + img.error;
        if ((int) imgs.size() < count) return "ERROR: " + lt("the model returned no picture", "el modelo no devolvió ninguna imagen");
        for (int i = 0; i < count; ++i) {
            const std::string path = batch_path(out_png_path, i, count);
            if (!write_image(path, imgs[i].width, imgs[i].height, imgs[i].rgb.data())) {
                return "ERROR: " + lt("the PNG could not be saved", "no se pudo guardar el PNG");
            }
            LOGI("Image written: %s (%dx%d, NPU)", path.c_str(), imgs[i].width, imgs[i].height);
        }
        return "OK";
    }
    if (!init_encoder_model.empty() && !init_rgb_path.empty()) {
        if (FILE * f = fopen(init_rgb_path.c_str(), "rb")) {
            // SD 1.x / 2.1: a 512 px square. NPU XL: 768 or 1024 px, the size of its model (the file's length tells which).
            fseek(f, 0, SEEK_END);
            const long len = ftell(f);
            fseek(f, 0, SEEK_SET);
            size_t want = 512 * 512 * 3;
            if (sd_version == 3) want = len == 1024L * 1024 * 3 ? (size_t) len : 768 * 768 * 3;
            init_rgb.resize(want);
            if (len != (long) want || fread(init_rgb.data(), 1, init_rgb.size(), f) != init_rgb.size()) init_rgb.clear();
            fclose(f);
        }
        if (init_rgb.empty()) return "ERROR: " + lt("the starting photo could not be read", "no se pudo leer la foto de partida");
    }
    // Image to image with faces to keep: the app writes a weight per latent position next to the photo's raw file (<raw>.mask, float32).
    {
        std::vector<float> keep;
        float keep_frac = 1.0f;
        if (!init_rgb.empty() && !init_rgb_path.empty()) {
            const int side = (int) std::lround(std::sqrt(init_rgb.size() / 3.0));
            const size_t want = (size_t) (side / 8) * (side / 8);
            if (FILE * f = fopen((init_rgb_path + ".mask").c_str(), "rb")) {
                // float32: first the fraction of the steps in which the faces stay pinned (1 = all), then the weights
                float frac = 1.0f;
                keep.resize(want);
                if (fread(&frac, sizeof(float), 1, f) != 1 || fread(keep.data(), sizeof(float), want, f) != want) keep.clear();
                fclose(f);
                keep_frac = std::max(0.05f, std::min(1.0f, frac));
            }
        }
        latas_npu::set_face_keep_mask(keep, keep_frac);
    }
    LOGI("NPU generation: %s, %d steps, guidance %.1f, model %s", sd_version == 3 ? "SDXL" : sd_version == 2 ? "SD 2.1" : "SD 1.5", steps, guidance,
         model_dir.c_str());
    set_info("NPU");
    latas_progress::set_batch(0, 1);
    latas_progress::set(latas_progress::LOADING);
    latas_npu::Image img = latas_npu::generate(model_dir, lib_dir, prompt, negative_prompt, steps, guidance,
                                               (uint64_t) seed, sd_version, upscaler_model, upscale_to, refine_steps, refine_passes,
                                               init_rgb.empty() ? std::string() : init_encoder_model, init_rgb, strength, keep_loaded, schedule);
    latas_npu::set_face_keep_mask({}, 1.0f);
    latas_progress::set(latas_progress::IDLE);
    if (!img.error.empty()) return "ERROR: " + img.error;
    // A .jpg path (the big x4 pictures) is written as JPEG: a 2048 px PNG is too heavy for Telegram.
    if (!write_image(out_png_path, img.width, img.height, img.rgb.data())) {
        return "ERROR: " + lt("the PNG could not be saved", "no se pudo guardar el PNG");
    }
    LOGI("Image written: %s (%dx%d, NPU)", out_png_path.c_str(), img.width, img.height);
    return "OK";
}

void release() {
    std::lock_guard<std::mutex> lock(g_mutex);
    release_kept_ctx();
    latas_npu::release_session();
}

bool cores_restricted() {
    return g_cores_restricted.load();
}

std::string progress() {
    using namespace latas_progress;
    std::string info;
    {
        std::lock_guard<std::mutex> lock(g_info_mutex);
        info = g_info;
    }
    return std::to_string(stage.load()) + "|" + std::to_string(step.load()) + "|" + std::to_string(steps.load()) + "|" +
           std::to_string(sec_per_step.load()) + "|" + std::to_string(latas_progress::batch_index.load()) + "|" + std::to_string(latas_progress::batch_total.load()) + "|" + info;
}

bool npu_compiled_in() {
    return latas_npu::compiled_in();
}

}  // namespace latas_sd
