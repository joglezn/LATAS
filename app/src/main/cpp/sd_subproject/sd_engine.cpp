#include "sd_engine.h"

#include <android/log.h>
#include <cstdint>
#include <mutex>

#include "npu_engine.h"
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

static void log_cb(enum sd_log_level_t level, const char * text, void * /*data*/) {
    int prio = ANDROID_LOG_INFO;
    if (level == SD_LOG_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == SD_LOG_WARN) prio = ANDROID_LOG_WARN;
    else if (level == SD_LOG_DEBUG || level == SD_LOG_VERBOSE) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "%s", text);
}

static void progress_cb(int step, int steps, float time, void * /*data*/) {
    LOGI("step %d/%d (%.1fs/it)", step, steps, time);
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
        const std::string & out_png_path) {
    std::lock_guard<std::mutex> lock(g_mutex);

    sd_set_log_callback(log_cb, nullptr);
    sd_set_progress_callback(progress_cb, nullptr);

    sd_ctx_t * ctx = nullptr;
    sd_result_t * result = nullptr;
    sd_ctx_opt_t * ctx_opt = sd_ctx_opt_create();
    sd_img_gen_opt_t * img_opt = sd_img_gen_opt_create();
    std::string out = "OK";

    auto fail = [&](const char * what) { out = last_error(what); };

    if (!ctx_opt || !img_opt) {
        out = "ERROR: sin memoria al crear las opciones";
    } else if (sd_opt_set_string(ctx_opt, "model_path", model_path.c_str()) != SD_STATUS_OK) {
        fail("model_path");
    } else if (sd_opt_set_int(ctx_opt, "n_threads", n_threads > 0 ? n_threads : 4) != SD_STATUS_OK) {
        fail("n_threads");
    } else if (sd_opt_set_string(ctx_opt, "prediction", "eps") != SD_STATUS_OK) {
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
        LOGI("Loading image model: %s (decoder: %s)", model_path.c_str(),
             taesd_path.empty() ? "full VAE, tiled" : taesd_path.c_str());
        if (sd_ctx_create(ctx_opt, &ctx) != SD_STATUS_OK || ctx == nullptr) {
            fail("no se pudo cargar el modelo de imagen");
        } else if (sd_opt_set_string(img_opt, "prompt", prompt.c_str()) != SD_STATUS_OK ||
                   sd_opt_set_string(img_opt, "negative_prompt", negative_prompt.c_str()) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "width", width) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "height", height) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "seed", seed) != SD_STATUS_OK ||
                   sd_opt_set_int(img_opt, "sample.steps", steps) != SD_STATUS_OK ||
                   sd_opt_set_string(img_opt, "sample.method", "euler_a") != SD_STATUS_OK ||
                   // SD-Turbo is distilled for guidance-free sampling.
                   sd_opt_set_float(img_opt, "sample.guidance.txt_cfg", 1.0) != SD_STATUS_OK ||
                   // Without TAESD, decode the full VAE in tiles: the untiled decode needs a
                   // 1.6 GB buffer, which pushes the phone into swapping.
                   (taesd_path.empty() &&
                    sd_opt_set_bool(img_opt, "vae_tiling.enabled", true) != SD_STATUS_OK)) {
            fail("opciones de generación");
        } else if (sd_generate_image(ctx, img_opt, &result) != SD_STATUS_OK || result == nullptr) {
            fail("falló la generación");
        } else if (sd_result_get_image_count(result) < 1) {
            out = "ERROR: el modelo no devolvió ninguna imagen";
        } else {
            const sd_tensor_t * img = sd_result_get_image(result, 0);
            const int channels = (int) sd_tensor_dim(img, 0);
            const int w = (int) sd_tensor_dim(img, 1);
            const int h = (int) sd_tensor_dim(img, 2);
            const void * data = sd_tensor_data(img);
            if (!data || stbi_write_png(out_png_path.c_str(), w, h, channels, data, w * channels) == 0) {
                out = "ERROR: no se pudo guardar el PNG";
            } else {
                LOGI("Image written: %s (%dx%d)", out_png_path.c_str(), w, h);
            }
        }
    }

    sd_result_free(result);
    sd_ctx_free(ctx);  // free the weights right away: the LLM needs the RAM
    sd_opt_free(ctx_opt);
    sd_opt_free(img_opt);
    return out;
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
        const std::string & out_png_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    LOGI("NPU generation: SD %s, %d steps, guidance %.1f, model %s", sd_version == 2 ? "2.1" : "1.5", steps, guidance,
         model_dir.c_str());
    latas_npu::Image img = latas_npu::generate(model_dir, lib_dir, prompt, negative_prompt, steps, guidance,
                                               (uint64_t) seed, sd_version, upscaler_model, upscale_to, refine_steps);
    if (!img.error.empty()) return "ERROR: " + img.error;
    // A .jpg path (the big x4 pictures) is written as JPEG: a 2048 px PNG is too heavy for Telegram.
    const bool jpg = out_png_path.size() > 4 && out_png_path.compare(out_png_path.size() - 4, 4, ".jpg") == 0;
    if ((jpg ? stbi_write_jpg(out_png_path.c_str(), img.width, img.height, 3, img.rgb.data(), 93)
             : stbi_write_png(out_png_path.c_str(), img.width, img.height, 3, img.rgb.data(), img.width * 3)) == 0) {
        return "ERROR: no se pudo guardar el PNG";
    }
    LOGI("Image written: %s (%dx%d, NPU)", out_png_path.c_str(), img.width, img.height);
    return "OK";
}

bool npu_compiled_in() {
    return latas_npu::compiled_in();
}

}  // namespace latas_sd
