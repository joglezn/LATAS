// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "embed_engine.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <mutex>
#include <sched.h>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LATAS_EMBED", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LATAS_EMBED", __VA_ARGS__)
#else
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
int g_threads = 4;
ggml_threadpool_t g_pool = nullptr;
std::vector<int> g_pool_cores;

// Same lesson as the chat engine (llama_engine.cpp): unpinned worker threads end up on an efficiency core now and then and every step waits
// for them. The first measurement on the tablet was 1 piece per second, about 4 times less than the cores should give.
// Cores of the phone faster than the slowest cluster (all of them, not only the ones this process may use right now).
std::vector<int> performance_cores() {
    std::vector<int> ids;
    std::vector<long> freq;
    for (int i = 0; i < 32 && i < GGML_MAX_N_THREADS; ++i) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        FILE * f = fopen(path, "r");
        if (!f) break;
        long khz = 0;
        if (fscanf(f, "%ld", &khz) != 1) khz = 0;
        fclose(f);
        if (khz <= 0) return {};
        ids.push_back(i);
        freq.push_back(khz);
    }
    if (ids.empty()) return {};
    const long slowest = *std::min_element(freq.begin(), freq.end());
    std::vector<int> fast;
    for (size_t k = 0; k < ids.size(); ++k) if (freq[k] > slowest) fast.push_back(ids[k]);
    return fast;
}

// Cores this process may use right now (Android restricts them with the app's state).
std::vector<int> allowed_cores() {
    std::vector<int> out;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) return out;
    for (int i = 0; i < 32; ++i) if (CPU_ISSET(i, &set)) out.push_back(i);
    return out;
}

void free_pool_locked() {
    if (g_ctx != nullptr) llama_detach_threadpool(g_ctx);
    if (g_pool != nullptr) { ggml_threadpool_free(g_pool); g_pool = nullptr; }
    g_pool_cores.clear();
}

// One thread per performance core the app may use now (one core left free for the app itself when there are four or more); when Android
// allows fewer than two of them, unpinned threads on the cores it allows. Rebuilt only when the set of cores changes.
void adapt_threads_locked() {
    if (g_ctx == nullptr) return;
    const std::vector<int> fast = performance_cores();
    const std::vector<int> allowed = allowed_cores();
    std::vector<int> use;
    for (int c : fast) if (std::find(allowed.begin(), allowed.end(), c) != allowed.end()) use.push_back(c);
    if (use.size() >= 4) use.erase(use.begin());
    const bool pinned = use.size() >= 2;
    if (!pinned) {
        use = allowed;
        if ((int) use.size() > g_threads) use.resize(g_threads);
    }
    if (use.empty() || use == g_pool_cores) return;
    llama_detach_threadpool(g_ctx);
    if (g_pool != nullptr) { ggml_threadpool_free(g_pool); g_pool = nullptr; }
    ggml_threadpool_params tp = ggml_threadpool_params_default((int) use.size());
    for (int c : use) tp.cpumask[c] = true;
    tp.strict_cpu = pinned;
    g_pool = ggml_threadpool_new(&tp);
    if (g_pool != nullptr) llama_attach_threadpool(g_ctx, g_pool, g_pool);
    g_pool_cores = use;
    llama_set_n_threads(g_ctx, (int) use.size(), (int) use.size());
    LOGI("embeddings: %zu threads %s", use.size(), pinned ? "pinned to the performance cores" : "unpinned");
}

void free_locked() {
    free_pool_locked();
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
    g_threads = std::max(1, n_threads);
    g_ctx = llama_init_from_model(g_model, cp);
    if (g_ctx == nullptr) { free_locked(); return "ERROR: the embeddings context could not be created"; }
    adapt_threads_locked();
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
    adapt_threads_locked();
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
