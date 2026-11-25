// Reproduces the app's CPU image path (sd_engine.cpp: generate) on a PC with the same stable-diffusion.cpp C API calls and
// options: model (GGUF), tiny decoder (TAESD) or the model's own VAE, sampler / scheduler, guidance, steps, flash attention, mmap.
//   driver --model m.gguf [--taesd taesdxl.safetensors] --prompt "..." [--neg "..."] --size 768 --steps 6 --cfg 2
//          --sampler dpm++2m_sde --scheduler sgm_uniform --seed 11 --out out.png [--tiling]
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include "stable-diffusion.h"
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include "stb_image_write.h"

static void log_cb(enum sd_log_level_t level, const char * text, void *) { if (level >= SD_LOG_INFO) fputs(text, stderr); }
static void progress_cb(int step, int steps, float time, void *) { fprintf(stderr, "step %d/%d (%.1fs/it)\n", step, steps, time); }

int main(int argc, char ** argv) {
    std::string model, taesd, prompt, neg, sampler = "dpm++2m_sde", scheduler = "sgm_uniform", out = "out.png";
    int size = 768, steps = 6, threads = 4; long long seed = 11; float cfg = 2.0f; bool tiling = false;
    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        auto next = [&]() { return std::string(argv[++i]); };
        if (a == "--model") model = next(); else if (a == "--taesd") taesd = next(); else if (a == "--prompt") prompt = next();
        else if (a == "--neg") neg = next(); else if (a == "--size") size = atoi(next().c_str()); else if (a == "--steps") steps = atoi(next().c_str());
        else if (a == "--cfg") cfg = (float) atof(next().c_str()); else if (a == "--sampler") sampler = next(); else if (a == "--scheduler") scheduler = next();
        else if (a == "--seed") seed = atoll(next().c_str()); else if (a == "--out") out = next(); else if (a == "--threads") threads = atoi(next().c_str());
        else if (a == "--tiling") tiling = true;
    }
    sd_set_log_callback(log_cb, nullptr);
    sd_set_progress_callback(progress_cb, nullptr);
    sd_ctx_opt_t * co = sd_ctx_opt_create();
    sd_img_gen_opt_t * go = sd_img_gen_opt_create();
    bool ok = co && go &&
        sd_opt_set_string(co, "model_path", model.c_str()) == SD_STATUS_OK &&
        sd_opt_set_int(co, "n_threads", threads) == SD_STATUS_OK &&
        sd_opt_set_string(co, "backend", "CPU") == SD_STATUS_OK &&
        sd_opt_set_bool(co, "diffusion_flash_attn", true) == SD_STATUS_OK &&
        sd_opt_set_bool(co, "enable_mmap", true) == SD_STATUS_OK &&
        sd_opt_set_string(co, "prediction", "eps") == SD_STATUS_OK &&
        (taesd.empty() || sd_opt_set_string(co, "taesd_path", taesd.c_str()) == SD_STATUS_OK);
    if (!ok) { fprintf(stderr, "ctx options failed: %s\n", sd_get_last_error() ? sd_get_last_error() : "?"); return 2; }
    sd_ctx_t * ctx = nullptr;
    if (sd_ctx_create(co, &ctx) != SD_STATUS_OK || !ctx) { fprintf(stderr, "ctx create failed: %s\n", sd_get_last_error() ? sd_get_last_error() : "?"); return 3; }
    ok = sd_opt_set_string(go, "prompt", prompt.c_str()) == SD_STATUS_OK &&
         sd_opt_set_string(go, "negative_prompt", neg.c_str()) == SD_STATUS_OK &&
         sd_opt_set_int(go, "width", size) == SD_STATUS_OK && sd_opt_set_int(go, "height", size) == SD_STATUS_OK &&
         sd_opt_set_int(go, "seed", seed) == SD_STATUS_OK && sd_opt_set_int(go, "sample.steps", steps) == SD_STATUS_OK &&
         sd_opt_set_string(go, "sample.method", sampler.c_str()) == SD_STATUS_OK &&
         (scheduler.empty() || sd_opt_set_string(go, "sample.scheduler", scheduler.c_str()) == SD_STATUS_OK) &&
         sd_opt_set_float(go, "sample.guidance.txt_cfg", cfg >= 1.0f ? cfg : 1.0f) == SD_STATUS_OK &&
         ((!taesd.empty() && !tiling) || sd_opt_set_bool(go, "vae_tiling.enabled", true) == SD_STATUS_OK);
    if (!ok) { fprintf(stderr, "img options failed: %s\n", sd_get_last_error() ? sd_get_last_error() : "?"); return 4; }
    sd_result_t * res = nullptr;
    if (sd_generate_image(ctx, go, &res) != SD_STATUS_OK || !res || sd_result_get_image_count(res) < 1) { fprintf(stderr, "generate failed: %s\n", sd_get_last_error() ? sd_get_last_error() : "?"); return 5; }
    const sd_tensor_t * img = sd_result_get_image(res, 0);
    int c = (int) sd_tensor_dim(img, 0), w = (int) sd_tensor_dim(img, 1), h = (int) sd_tensor_dim(img, 2);
    if (c != 3 || !stbi_write_png(out.c_str(), w, h, 3, sd_tensor_data(img), w * 3)) { fprintf(stderr, "write failed\n"); return 6; }
    fprintf(stderr, "wrote %s (%dx%d)\n", out.c_str(), w, h);
    return 0;
}
