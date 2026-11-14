#include "llama_engine.h"
#include <mutex>
#include <algorithm>
#include <android/log.h>
#include "llama.h"

#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#define LOG_TAG "LATAS_LLAMA"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace latas {

static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
static mtmd_context * g_mtmd_ctx = nullptr;
#endif
static std::mutex g_llama_mutex;
static bool g_backend_initialized = false;

template <typename Ctx>
static auto clear_kv_impl(Ctx * ctx, int) -> decltype(llama_kv_cache_clear(ctx), void()) {
    llama_kv_cache_clear(ctx);
}

template <typename Ctx>
static auto clear_kv_impl(Ctx * ctx, long) -> decltype(llama_kv_self_clear(ctx), void()) {
    llama_kv_self_clear(ctx);
}

template <typename Ctx>
static auto clear_kv_impl(Ctx * ctx, ...) -> decltype(llama_memory_clear(llama_get_memory(ctx), true), void()) {
    llama_memory_clear(llama_get_memory(ctx), true);
}

static void clear_kv_cache(llama_context * ctx) {
    if (ctx != nullptr) {
        clear_kv_impl(ctx, 0);
    }
}

static void free_llama_locked() {
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    if (g_mtmd_ctx != nullptr) {
        mtmd_free(g_mtmd_ctx);
        g_mtmd_ctx = nullptr;
    }
#endif
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_free_model(g_model);
        g_model = nullptr;
    }
}

static std::string run_token_generation_loop(
        llama_context * ctx,
        const llama_vocab * vocab,
        llama_pos start_pos,
        int max_tokens,
        float temperature) {
    auto sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const int n_ctx = llama_n_ctx(ctx);
    const int limit = max_tokens > 0 ? max_tokens : 384;
    std::string output;
    int n_decoded = 0;

    while (n_decoded < limit && (start_pos + n_decoded) < n_ctx) {
        llama_token new_token = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) {
            break;
        }

        char buf[256];
        int n = llama_token_to_piece(vocab, new_token, buf, sizeof(buf), 0, true);
        if (n > 0) {
            output.append(buf, n);
        }

        // Early break if ChatML / stop sequence generated
        if (output.size() >= 10 && output.rfind("<|im_end|>") != std::string::npos) {
            size_t pos = output.rfind("<|im_end|>");
            output.erase(pos);
            break;
        }
        if (output.size() >= 13 && output.rfind("<|endoftext|>") != std::string::npos) {
            size_t pos = output.rfind("<|endoftext|>");
            output.erase(pos);
            break;
        }

        llama_batch next_batch = llama_batch_get_one(&new_token, 1);
        if (llama_decode(ctx, next_batch) != 0) {
            LOGE("llama_decode failed during generation at step %d", n_decoded);
            break;
        }
        n_decoded++;
    }

    llama_sampler_free(smpl);
    return output;
}

std::string load_model(
        const std::string & model_path,
        const std::string & mmproj_path,
        int n_ctx,
        int n_threads) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    LOGI("Loading GGUF model: %s (mmproj=%s, n_ctx=%d, threads=%d)",
         model_path.c_str(), mmproj_path.c_str(), n_ctx, n_threads);

    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    free_llama_locked();

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;

    g_model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_model == nullptr) {
        LOGE("Failed to load model from %s", model_path.c_str());
        return "ERROR: No se pudo cargar el archivo GGUF. Verifica formato y RAM disponible.";
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = n_ctx > 0 ? n_ctx : 4096;
    ctx_params.n_batch = 512;
    int num_cpus = n_threads > 0 ? n_threads : 6;
    ctx_params.n_threads = num_cpus;
    ctx_params.n_threads_batch = num_cpus;

    g_ctx = llama_init_from_model(g_model, ctx_params);
    if (g_ctx == nullptr) {
        LOGE("Failed to create llama_context");
        llama_free_model(g_model);
        g_model = nullptr;
        return "ERROR: Memoria insuficiente para inicializar el contexto (KV Cache).";
    }

    if (!mmproj_path.empty()) {
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
        mtmd_context_params mparams = mtmd_context_params_default();
        mparams.use_gpu = false;
        mparams.n_threads = ctx_params.n_threads;
        g_mtmd_ctx = mtmd_init_from_file(mmproj_path.c_str(), g_model, mparams);
        if (g_mtmd_ctx == nullptr) {
            LOGE("Warning: Failed to load mmproj from %s", mmproj_path.c_str());
            return "OK_NO_VISION";
        }
        LOGI("Multimodal mmproj loaded successfully.");
#else
        return "OK_NO_VISION";
#endif
    }

    LOGI("Model and context loaded successfully.");
    return "OK";
}

std::string format_chat(
        const std::vector<std::string> & roles,
        const std::vector<std::string> & contents) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    const size_t count = std::min(roles.size(), contents.size());
    std::vector<llama_chat_message> chat_msgs(count);
    for (size_t i = 0; i < count; ++i) {
        chat_msgs[i].role = roles[i].c_str();
        chat_msgs[i].content = contents[i].c_str();
    }

    if (g_model != nullptr && count > 0) {
        const char * tmpl = llama_model_chat_template(g_model, nullptr);
        if (tmpl != nullptr) {
            int32_t needed = llama_chat_apply_template(tmpl, chat_msgs.data(), chat_msgs.size(), true, nullptr, 0);
            if (needed > 0) {
                std::vector<char> buf(needed + 1, 0);
                int32_t written = llama_chat_apply_template(tmpl, chat_msgs.data(), chat_msgs.size(), true, buf.data(), buf.size());
                if (written > 0) {
                    return std::string(buf.data(), written);
                }
            }
        }
    }

    std::string fallback;
    for (size_t i = 0; i < count; ++i) {
        fallback += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
    }
    fallback += "<|im_start|>assistant\n";
    return fallback;
}

std::string generate_text(
        const std::string & prompt,
        int max_tokens,
        float temperature) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    if (g_model == nullptr || g_ctx == nullptr) {
        return "⚠️ Error: Ningún modelo cargado en memoria.";
    }

    clear_kv_cache(g_ctx);

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const int n_prompt = -llama_tokenize(vocab, prompt.c_str(), prompt.size(), nullptr, 0, true, true);
    if (n_prompt <= 0) {
        return "⚠️ Error al tokenizar el prompt.";
    }

    std::vector<llama_token> prompt_tokens(n_prompt);
    if (llama_tokenize(vocab, prompt.c_str(), prompt.size(), prompt_tokens.data(), prompt_tokens.size(), true, true) < 0) {
        return "⚠️ Error interno de tokenización.";
    }

    const int n_ctx = llama_n_ctx(g_ctx);
    if (n_prompt >= n_ctx - 32) {
        return "⚠️ Contexto lleno. Usa /compact o /clear para liberar tokens.";
    }

    const int n_batch = 512;
    for (int i = 0; i < n_prompt; i += n_batch) {
        int cur_len = std::min(n_batch, n_prompt - i);
        llama_batch batch = llama_batch_get_one(prompt_tokens.data() + i, cur_len);
        if (llama_decode(g_ctx, batch) != 0) {
            LOGE("llama_decode failed on prompt chunk at %d", i);
            return "⚠️ Error durante llama_decode del prompt.";
        }
    }

    std::string output = run_token_generation_loop(g_ctx, vocab, n_prompt, max_tokens, temperature);
    return output.empty() ? "(El modelo no generó texto)" : output;
}

std::string generate_with_image(
        const std::string & prompt_with_marker,
        const std::string & image_path,
        int max_tokens,
        float temperature) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    if (g_model == nullptr || g_ctx == nullptr) {
        return "⚠️ Error: Ningún modelo cargado en memoria.";
    }

#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    if (g_mtmd_ctx == nullptr) {
        return "⚠️ No hay proyector visual (mmproj) cargado. Importa y selecciona un archivo mmproj-*.gguf en la app.";
    }

    std::string prompt = prompt_with_marker;
    const char * marker = mtmd_default_marker();
    if (prompt.find(marker) == std::string::npos) {
        prompt = std::string(marker) + "\n" + prompt;
    }

    mtmd_bitmap * bmp = mtmd_helper_bitmap_init_from_file(g_mtmd_ctx, image_path.c_str());
    if (bmp == nullptr) {
        return "⚠️ Error al decodificar la imagen enviada.";
    }

    clear_kv_cache(g_ctx);

    mtmd_input_text inp_txt;
    inp_txt.text = prompt.c_str();
    inp_txt.add_special = true;
    inp_txt.parse_special = true;

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    const mtmd_bitmap * bitmaps[1] = { bmp };
    int32_t tok_res = mtmd_tokenize(g_mtmd_ctx, chunks, &inp_txt, bitmaps, 1);
    mtmd_bitmap_free(bmp);

    if (tok_res != 0) {
        mtmd_input_chunks_free(chunks);
        return "⚠️ Error al procesar tokens visuales de la imagen.";
    }

    llama_pos new_n_past = 0;
    int32_t eval_res = mtmd_helper_eval_chunks(g_mtmd_ctx, g_ctx, chunks, 0, 0, 512, true, &new_n_past);
    mtmd_input_chunks_free(chunks);

    if (eval_res != 0) {
        return "⚠️ Error evaluando imagen en el contexto (verifica ventana de contexto).";
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::string output = run_token_generation_loop(g_ctx, vocab, new_n_past, max_tokens, temperature);
    return output.empty() ? "(El modelo no generó descripción de la imagen)" : output;
#else
    return "⚠️ Soporte multimodal no compilado en esta versión.";
#endif
}

void unload_model() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    free_llama_locked();
    LOGI("Model unloaded.");
}

bool is_model_loaded() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return g_model != nullptr && g_ctx != nullptr;
}

bool is_vision_loaded() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    return g_mtmd_ctx != nullptr;
#else
    return false;
#endif
}

} // namespace latas
