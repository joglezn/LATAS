// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "embed_engine.h"

#include <algorithm>
#include <cmath>
#include <mutex>

#include "llama.h"
#include "ggml-backend.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LATAS_EMBED", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LATAS_EMBED", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) do { std::fprintf(stderr, __VA_ARGS__); std::fputc('\n', stderr); } while (0)
#define LOGE(...) LOGI(__VA_ARGS__)
#endif

namespace latas {

namespace {

constexpr int EMBED_N_CTX = 512;   // the pieces of a document are about 200 tokens; the model reads far more, but a longer text is cut

std::mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_ctx = nullptr;
int g_dim = 0;

void free_locked() {
    if (g_ctx != nullptr) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model != nullptr) { llama_model_free(g_model); g_model = nullptr; }
    g_dim = 0;
}

}  // namespace

std::string embed_load(const std::string & path, int n_threads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    free_locked();
    llama_backend_init();   // safe to repeat

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    // An explicit, null-terminated list with only the CPU: the default would pick the GPU or the NPU, which the chat model may be using.
    ggml_backend_dev_t cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    ggml_backend_dev_t devs[2] = { cpu, nullptr };
    mp.devices = devs;
    g_model = llama_model_load_from_file(path.c_str(), mp);
    if (g_model == nullptr) return "ERROR: the embeddings model could not be loaded (" + path + ")";

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = EMBED_N_CTX;
    cp.n_batch = EMBED_N_CTX;
    cp.n_ubatch = EMBED_N_CTX;   // a non-causal model must see the whole text in one micro-batch
    cp.n_seq_max = 1;
    cp.embeddings = true;
    cp.n_threads = std::max(1, n_threads);
    cp.n_threads_batch = std::max(1, n_threads);
    g_ctx = llama_init_from_model(g_model, cp);
    if (g_ctx == nullptr) { free_locked(); return "ERROR: the embeddings context could not be created"; }
    g_dim = llama_model_n_embd_out(g_model);
    if (g_dim <= 0) g_dim = llama_model_n_embd(g_model);
    LOGI("embeddings model loaded: %d dimensions, pooling %d", g_dim, (int) llama_pooling_type(g_ctx));
    return "";
}

bool embed_loaded() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_ctx != nullptr;
}

int embed_dim() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_dim;
}

bool embed_text(const std::string & text, std::vector<float> & out) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx == nullptr || g_model == nullptr) return false;
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::vector<llama_token> tokens(EMBED_N_CTX + 8);
    int n = llama_tokenize(vocab, text.data(), (int32_t) text.size(), tokens.data(), (int32_t) tokens.size(), true, true);
    if (n < 0) {   // longer than the buffer: the text is cut, not refused
        tokens.resize((size_t) -n);
        n = llama_tokenize(vocab, text.data(), (int32_t) text.size(), tokens.data(), (int32_t) tokens.size(), true, true);
    }
    if (n <= 0) return false;
    const llama_token eos = llama_vocab_eos(vocab);
    if (n > EMBED_N_CTX) {
        // Keep the start and finish with the end-of-text token a model like Qwen3 reads its result from.
        n = EMBED_N_CTX;
        if (llama_vocab_get_add_eos(vocab) && eos != LLAMA_TOKEN_NULL) tokens[n - 1] = eos;
    }

    llama_memory_clear(llama_get_memory(g_ctx), true);
    const int rc = llama_decode(g_ctx, llama_batch_get_one(tokens.data(), n));   // sequence 0, positions from 0
    if (rc != 0) { LOGE("embedding decode failed (%d)", rc); return false; }

    const float * e = llama_get_embeddings_seq(g_ctx, 0);
    if (e == nullptr) e = llama_get_embeddings_ith(g_ctx, n - 1);
    if (e == nullptr) return false;
    out.assign(e, e + g_dim);
    double sum = 0.0;
    for (float v : out) sum += (double) v * v;
    const float inv = sum > 0.0 ? (float) (1.0 / std::sqrt(sum)) : 1.0f;
    for (float & v : out) v *= inv;
    return true;
}

void embed_unload() {
    std::lock_guard<std::mutex> lock(g_mutex);
    free_locked();
}

}  // namespace latas
