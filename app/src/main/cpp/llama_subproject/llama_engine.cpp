// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "llama_engine.h"
#include "../latas_lang.h"
#include "stream_emitter.h"
#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <sched.h>
#include <vector>
#include <sys/stat.h>
#include <android/log.h>
#include "llama.h"
#include "gguf.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include <dlfcn.h>

#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#define LOG_TAG "LATAS_LLAMA"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace latas {

static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
static mtmd_context * g_mtmd_ctx = nullptr;
#endif
static std::mutex g_llama_mutex;
static bool g_backend_initialized = false;
// Set by unload_model() so that stopping the server interrupts a running generation
// instead of waiting for it (which froze the UI thread and crashed the app).
static std::atomic<bool> g_abort{false};
// Where the loaded model ended up running (shown by /stats and /bench).
static std::string g_backend_info = lt("no model", "sin modelo");

static bool abort_cb(void * /*data*/) {
    return g_abort.load();
}

static double now_ms() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

// Free memory of the phone, from /proc/meminfo (MiB). A big model that does not stay in RAM is read
// back from storage on every token: ~0.3-0.5 GB/s instead of tens of GB/s.
struct MemInfo {
    bool ok = false;
    double avail = 0, swap_free = 0, swap_total = 0;
};

static MemInfo read_meminfo() {
    MemInfo m;
    FILE * f = fopen("/proc/meminfo", "r");
    if (!f) return m;
    char line[160];
    while (fgets(line, sizeof(line), f)) {
        double kb = 0;
        if (sscanf(line, "MemAvailable: %lf kB", &kb) == 1) { m.avail = kb / 1024.0; m.ok = true; }
        else if (sscanf(line, "SwapTotal: %lf kB", &kb) == 1) m.swap_total = kb / 1024.0;
        else if (sscanf(line, "SwapFree: %lf kB", &kb) == 1) m.swap_free = kb / 1024.0;
    }
    fclose(f);
    return m;
}

static void log_memory(const char * when) {
    const MemInfo m = read_meminfo();
    if (m.ok) LOGI("Memory %s: %.0f MiB available, swap %.0f of %.0f MiB free", when, m.avail, m.swap_free, m.swap_total);
}

// Which cores this process may use and how fast they run. A big model on the CPU can be 10x slower
// than expected when Android confines the process to the small cores (background / power saving)
// or the phone throttles; the numbers show it.
static void log_cpu_state(const char * when) {
    char allowed[64] = "?", adj[16] = "?";
    if (FILE * f = fopen("/proc/self/status", "r")) {
        char line[256];
        while (fgets(line, sizeof(line), f)) {
            if (strncmp(line, "Cpus_allowed_list:", 18) == 0) sscanf(line + 18, " %63[^\n]", allowed);
        }
        fclose(f);
    }
    if (FILE * f = fopen("/proc/self/oom_score_adj", "r")) {
        if (fscanf(f, "%15s", adj) != 1) strcpy(adj, "?");
        fclose(f);
    }
    char freqs[160] = "";
    size_t off = 0;
    for (int i = 0; i < 16 && off < sizeof(freqs) - 8; ++i) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", i);
        FILE * f = fopen(path, "r");
        if (!f) break;
        long khz = 0;
        if (fscanf(f, "%ld", &khz) == 1) off += snprintf(freqs + off, sizeof(freqs) - off, "%s%ld", i ? " " : "", khz / 1000);
        fclose(f);
    }
    LOGI("CPU state %s: allowed CPUs %s, oom_score_adj %s, MHz [%s]", when, allowed, adj, freqs);
}

// Set when a model was loaded with less than planned because RAM was short (shown in /stats).
static std::string g_ram_note;
// Why the vision projector is NOT active although it was asked for (empty: it is active, or it was not asked for).
static std::string g_vision_reason;
// The user chose to keep vision even when the free RAM is short (it may get the app closed by Android).
static std::atomic<bool> g_force_vision{false};
// Vision projector kept on disk and loaded only when a picture arrives (when it does not fit next to the model).
static std::string g_lazy_mmproj;
static double g_lazy_mmproj_mb = 0.0;
static int g_lazy_threads = 4, g_lazy_image_tokens = 512;

// Speed of the last reply, for the footer the bot can add to each answer.
struct LastStats { int prompt_tokens = 0; double prompt_s = 0; int gen_tokens = 0; double gen_s = 0; };
static LastStats g_last;

// Forward llama.cpp / ggml / mtmd logs to logcat so load failures
// (unknown architecture, out of memory, bad file...) are visible.
// The last error line each log source printed, so a failure can be shown in the app (no logcat needed).
static std::string g_last_error_line;
static void android_log_callback(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level == GGML_LOG_LEVEL_ERROR && text != nullptr && text[0] != '\0' && text[0] != '\n') {
        g_last_error_line = text;
        while (!g_last_error_line.empty() && (g_last_error_line.back() == '\n' || g_last_error_line.back() == '\r')) g_last_error_line.pop_back();
    }
    int prio = ANDROID_LOG_INFO;
    if (level == GGML_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else if (level == GGML_LOG_LEVEL_DEBUG) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "%s", text);
}

static void replace_all(std::string & s, const std::string & from, const std::string & to) {
    if (from.empty()) return;
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
}

// Removes Gemma 4 style "thinking" channels (<|channel>...<channel|>) and
// stray end-of-turn markers from the generated answer.
static std::string clean_output(std::string out) { return latas::clean_model_text(std::move(out)); }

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

// Tokens currently held in the KV cache / recurrent state of g_ctx (sequence 0), in order: the
// last prompt and the reply generated after it. The next prompt usually starts with exactly
// these tokens (system prompt, memory, history), so only the new part needs to be read.
// Empty when the cache holds something else (an image chunk, a benchmark) or nothing.
static std::vector<llama_token> g_cache_tokens;

// Threads the context was created with (CPU runs), and whether one is currently left free.
static int g_base_threads = 0;
static bool g_cpu_busy = false;

static void clear_kv_cache(llama_context * ctx) {
    if (ctx != nullptr) {
        clear_kv_impl(ctx, 0);
    }
    g_cache_tokens.clear();
}

// Thread pool pinned to the performance cores (CPU runs). Without pinning Android's scheduler is free to
// move one of the worker threads onto an efficiency core, and every token then waits for it.
static ggml_threadpool_t g_threadpool = nullptr;

static void free_threadpool_locked() {
    if (g_threadpool != nullptr) {
        ggml_threadpool_free(g_threadpool);
        g_threadpool = nullptr;
    }
}

// Cores of the whole phone faster than the slowest cluster (e.g. 5 of 8 on a Snapdragon 8 Gen 2). It must not
// depend on the cores this process may use right now: in the background Android restricts the process to
// fewer cores (seen: 0-6 at load, 0-7 later), and a mask taken then would stay too small for the whole session.
static std::vector<int> performance_cores() {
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
        if (khz <= 0) return {};  // cannot tell the cores apart: leave scheduling to Android
        ids.push_back(i);
        freq.push_back(khz);
    }
    if (ids.empty()) return {};
    const long slowest = *std::min_element(freq.begin(), freq.end());
    std::vector<int> fast;
    for (size_t k = 0; k < ids.size(); ++k) if (freq[k] > slowest) fast.push_back(ids[k]);
    return fast;
}

// Cores this process may use right now. Android changes it with the app's state (seen on the phone:
// 0-7 in front, 0-6 with the screen off, 0-2 only when the system restricts the app).
static std::vector<int> allowed_cores() {
    std::vector<int> out;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) return out;
    for (int i = 0; i < 32; ++i) if (CPU_ISSET(i, &set)) out.push_back(i);
    return out;
}

// State of the CPU thread pool (CPU-only runs): the cores it runs on, and a note for the user when
// Android only lets the app use the slow cores.
static bool g_cpu_only = false;
static std::vector<int> g_pool_cores;
static std::string g_cpu_note;

static std::string join_cores(const std::vector<int> & v) {
    std::string out;
    for (int c : v) out += (out.empty() ? "" : ",") + std::to_string(c);
    return out;
}

// (Re)builds the thread pool for the cores allowed now: pinned to the performance cores the app may
// use; when Android allows none of them, unpinned on the cores it does allow. Called before every
// run, so the pool follows the app's state instead of the state at load time. With the earlier pool
// pinned to cores 3-7, a phone that only allowed 0-2 ran 5 threads on 3 slow cores (0.09 tok/s).
static void adapt_threads_locked() {
    if (g_ctx == nullptr || !g_cpu_only) return;
    const std::vector<int> fast = performance_cores();
    const std::vector<int> allowed = allowed_cores();
    std::vector<int> use;
    for (int c : fast) if (std::find(allowed.begin(), allowed.end(), c) != allowed.end()) use.push_back(c);
    // Restricted = the phone has performance cores but Android lets the app use fewer than two of
    // them. Without frequency data (or with equal cores) nothing is pinned and nothing is reported.
    const bool restricted = fast.size() >= 2 && use.size() < 2;
    const bool pinned = use.size() >= 2;
    if (!pinned) use = allowed;
    if (use.empty() || use == g_pool_cores) return;

    llama_detach_threadpool(g_ctx);
    free_threadpool_locked();
    ggml_threadpool_params tp = ggml_threadpool_params_default((int) use.size());
    for (int c : use) tp.cpumask[c] = true;
    tp.strict_cpu = pinned;  // pin one thread per fast core; never pin onto shared slow cores
    g_threadpool = ggml_threadpool_new(&tp);
    if (g_threadpool) llama_attach_threadpool(g_ctx, g_threadpool, g_threadpool);
    g_pool_cores = use;
    g_base_threads = (int) use.size();
    const int n = g_cpu_busy && g_base_threads > 1 ? g_base_threads - 1 : g_base_threads;
    llama_set_n_threads(g_ctx, n, n);
    if (restricted) {
        g_cpu_note = lt("Android only lets LATAS use the slow cores (CPU ", "Android solo deja a LATAS usar los núcleos lentos (CPU ") + join_cores(allowed) +
                     lt("): everything will be very slow. Turn off battery saver and set LATAS's battery to \"Unrestricted\".",
                        "): todo irá muy lento. Quita el ahorro de energía y pon la batería de LATAS en «Sin restricciones».");
        LOGW("CPU restricted by Android: allowed CPUs %s, no performance core; %d unpinned threads", join_cores(allowed).c_str(), n);
    } else {
        g_cpu_note.clear();
        if (pinned) {
            LOGI("CPU threads pinned to the %zu performance cores (%s; allowed %s)", use.size(), join_cores(use).c_str(),
                 join_cores(allowed).c_str());
        } else {
            LOGI("CPU threads: %d unpinned on CPUs %s (performance cores not identified)", n, join_cores(allowed).c_str());
        }
    }
}

static void free_llama_locked() {
    g_cache_tokens.clear();  // the cache dies with the context
    g_lazy_mmproj.clear();
    g_pool_cores.clear();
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
    free_threadpool_locked();
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

static Sampling g_sampling;

void set_sampling(const Sampling & s) { g_sampling = s; }

static std::string run_token_generation_loop(
        llama_context * ctx,
        const llama_vocab * vocab,
        llama_pos start_pos,
        int max_tokens,
        float temperature,
        std::vector<llama_token> * cache_tokens = nullptr,
        StreamEmitter * emitter = nullptr) {
    auto sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    const Sampling sp = g_sampling;
    // top-k first: the penalty scans the candidates for repeats, which is slow over the whole vocabulary.
    if (sp.top_k > 0) llama_sampler_chain_add(smpl, llama_sampler_init_top_k(sp.top_k));
    if (sp.repeat_penalty > 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, sp.repeat_penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(sp.top_p, 1));
    if (sp.min_p > 0.0f) llama_sampler_chain_add(smpl, llama_sampler_init_min_p(sp.min_p, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(sp.seed >= 0 ? (uint32_t) sp.seed : LLAMA_DEFAULT_SEED));

    const int n_ctx = llama_n_ctx(ctx);
    const int limit = max_tokens > 0 ? max_tokens : 384;
    std::string output;
    int n_decoded = 0;
    const double t0 = now_ms();

    while (n_decoded < limit && (start_pos + n_decoded) < n_ctx && !g_abort.load()) {
        llama_token new_token = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) {
            break;
        }

        char buf[256];
        int n = llama_token_to_piece(vocab, new_token, buf, sizeof(buf), 0, true);
        if (n > 0) {
            output.append(buf, n);
        } else if (n < 0) {
            std::vector<char> big(-n);
            int m = llama_token_to_piece(vocab, new_token, big.data(), big.size(), 0, true);
            if (m > 0) output.append(big.data(), m);
        }

        // Early break if a textual stop sequence was generated
        bool stop = false;
        for (const char * s : {"<|im_end|>", "<|endoftext|>", "<end_of_turn>", "<turn|>", "<|end_message|>"}) {
            size_t pos = output.rfind(s);
            if (pos != std::string::npos) {
                output.erase(pos);
                stop = true;
                break;
            }
        }
        if (stop) break;
        // Streaming: the consumer gets the clean text so far; if it left (returns false) the generation ends.
        if (emitter && !emitter->push(output)) break;

        llama_batch next_batch = llama_batch_get_one(&new_token, 1);
        if (llama_decode(ctx, next_batch) != 0) {
            LOGE("llama_decode failed during generation at step %d", n_decoded);
            if (cache_tokens) cache_tokens->clear();
            break;
        }
        if (cache_tokens) cache_tokens->push_back(new_token);
        n_decoded++;
        // Progress in the log: tells a slow model from a stuck one ("Pensando…" can last minutes).
        if (n_decoded % 32 == 0) {
            const double e = (now_ms() - t0) / 1000.0;
            LOGI("Generated %d tokens so far (%.2f tok/s, %.0f MiB RAM available)", n_decoded,
                 e > 0 ? n_decoded / e : 0.0, read_meminfo().avail);
            if (n_decoded % 64 == 0) log_cpu_state("while generating");
        }
    }

    llama_sampler_free(smpl);
    const double secs = (now_ms() - t0) / 1000.0;
    LOGI("Generated %d tokens in %.1fs (%.2f tok/s)%s", n_decoded, secs,
         secs > 0 ? n_decoded / secs : 0.0, g_abort.load() ? " [aborted]" : "");
    g_last.gen_tokens = n_decoded;
    g_last.gen_s = secs;
    std::string cleaned = clean_output(output);
    if (emitter) emitter->finish(cleaned);
    return cleaned;
}

// Weight types the Adreno OpenCL backend has well-tuned kernels for. K-quants (Q4_K_M etc.)
// go through generic or worked-around kernels there (the E031.4x compilers of Adreno 7xx
// miscompile the flat K-quant GEMV, so the backend even sends lm_head back to the CPU),
// and on the phone they ran no faster than on the CPU.
static bool is_gpu_friendly_type(ggml_type t) {
    return t == GGML_TYPE_Q4_0 || t == GGML_TYPE_Q8_0 || t == GGML_TYPE_F16;
}

struct QuantReport {
    bool ok = false;            // header could be read
    double gpu_friendly = 0.0;  // share of layer-weight bytes in GPU-friendly types
    std::string dominant;       // most common layer-weight type, e.g. "q4_K"
};

// Reads only the GGUF header (no tensor data) and measures the repeating-layer weights.
static QuantReport inspect_quant(const std::string & path) {
    QuantReport r;
    gguf_init_params params = { /*no_alloc =*/ true, /*ctx =*/ nullptr };
    gguf_context * g = gguf_init_from_file(path.c_str(), params);
    if (g == nullptr) return r;

    size_t total = 0, friendly = 0;
    size_t by_type[GGML_TYPE_COUNT] = {};
    const int64_t n = gguf_get_n_tensors(g);
    for (int64_t i = 0; i < n; ++i) {
        const std::string name = gguf_get_tensor_name(g, i);
        if (name.rfind("blk.", 0) != 0 || name.size() < 7 ||
            name.compare(name.size() - 7, 7, ".weight") != 0) continue;
        const ggml_type t = gguf_get_tensor_type(g, i);
        if (t == GGML_TYPE_F32 || t < 0 || t >= GGML_TYPE_COUNT) continue;  // norms: tiny
        const size_t sz = gguf_get_tensor_size(g, i);
        total += sz;
        by_type[t] += sz;
        if (is_gpu_friendly_type(t)) friendly += sz;
    }
    gguf_free(g);
    if (total == 0) return r;

    int best = 0;
    for (int t = 1; t < GGML_TYPE_COUNT; ++t) if (by_type[t] > by_type[best]) best = t;
    r.ok = true;
    r.gpu_friendly = (double) friendly / (double) total;
    r.dominant = ggml_type_name((ggml_type) best);
    return r;
}

// Every device whose name starts with prefix ("GPUOpenCL", "HTP"), in registry order.
static std::vector<ggml_backend_dev_t> find_devices(const char * prefix) {
    std::vector<ggml_backend_dev_t> out;
    for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        const char * name = ggml_backend_dev_name(dev);
        if (name && strncmp(name, prefix, strlen(prefix)) == 0) out.push_back(dev);
    }
    return out;
}

// What the NPU runs with: a smaller context and micro-batch than the CPU/GPU, because everything
// the model needs on the NPU (weights, KV cache, compute buffers) must be mapped into the
// DSP's address space, which is tiny: about 3000 MiB per session on Hexagon V73
// (Snapdragon 8 Gen 2). The compute buffer grows with the micro-batch, the KV cache with the context.
static constexpr int    NPU_N_CTX        = 2048;
static constexpr int    NPU_N_UBATCH     = 256;
static constexpr int    NPU_IMAGE_TOKENS = 256;  // an image chunk must fit one micro-batch
[[maybe_unused]] static constexpr double NPU_SESSION_BYTES = 2.6 * 1024.0 * 1024.0 * 1024.0;  // usable per session

// Estimated bytes the model needs mapped on the NPU, from the GGUF header (no tensor data read):
// the weights, the KV cache for n_ctx and the compute buffer (about 1 MiB per micro-batch token,
// measured: 809 MiB at 1024 for a 4B model, 913 MiB for an 8B one).
[[maybe_unused]] static double estimate_npu_bytes(const std::string & path, int n_ctx, int n_ubatch, double * kv_out) {
    struct stat st {};
    const double weights = stat(path.c_str(), &st) == 0 ? (double) st.st_size : 0.0;
    double kv = weights * 0.12;  // fallback when the metadata is missing
    gguf_init_params params = { /*no_alloc =*/ true, /*ctx =*/ nullptr };
    if (gguf_context * g = gguf_init_from_file(path.c_str(), params)) {
        auto u32 = [&](const std::string & key) -> double {
            const int64_t id = gguf_find_key(g, key.c_str());
            if (id < 0) return 0.0;
            switch (gguf_get_kv_type(g, id)) {
                case GGUF_TYPE_UINT32: return gguf_get_val_u32(g, id);
                case GGUF_TYPE_INT32:  return gguf_get_val_i32(g, id);
                case GGUF_TYPE_UINT64: return (double) gguf_get_val_u64(g, id);
                case GGUF_TYPE_ARRAY: {  // per-layer values: use the largest
                    const gguf_type t = gguf_get_arr_type(g, id);
                    const size_t n = gguf_get_arr_n(g, id);
                    const void * d = gguf_get_arr_data(g, id);
                    double m = 0.0;
                    for (size_t i = 0; i < n; ++i) {
                        if (t == GGUF_TYPE_UINT32) m = std::max(m, (double) ((const uint32_t *) d)[i]);
                        if (t == GGUF_TYPE_INT32)  m = std::max(m, (double) ((const int32_t *) d)[i]);
                    }
                    return m;
                }
                default: return 0.0;
            }
        };
        const int64_t arch_id = gguf_find_key(g, "general.architecture");
        if (arch_id >= 0) {
            const std::string a = gguf_get_val_str(g, arch_id);
            const double layers = u32(a + ".block_count");
            const double heads = u32(a + ".attention.head_count");
            const double kv_heads = std::max(u32(a + ".attention.head_count_kv"), 0.0);
            const double emb = u32(a + ".embedding_length");
            double klen = u32(a + ".attention.key_length");
            double vlen = u32(a + ".attention.value_length");
            if (klen <= 0 && heads > 0) klen = emb / heads;
            if (vlen <= 0) vlen = klen;
            if (layers > 0 && kv_heads > 0 && klen > 0) kv = layers * (double) n_ctx * kv_heads * (klen + vlen) * 2.0;
        }
        gguf_free(g);
    }
    if (kv_out) *kv_out = kv;
    // Weights take ~10% more on the NPU than the file size (measured: 2609 MiB for a 2.32 GiB file).
    return weights * 1.10 + kv + (double) n_ubatch * 1024.0 * 1024.0 + 64.0 * 1024.0 * 1024.0;
}

// Layers of the model that will run on the NPU in this load (see plan_npu_layers); 0 = all.
static int g_npu_partial_layers = 0;
static int g_npu_total_layers = 0;

// How many of the model's layers can run on the NPU within a memory budget. llama.cpp offloads the LAST n
// layers of a model to a device (the output layer too only when all of them go), so a model too big for the
// NPU's ≈ 3 GB per session can still run with its last layers there and the first ones on the CPU: one
// hand-over of the activations per token in each direction. Every weight is used once per token, so the
// compute a layer offloads is proportional to its bytes: the best choice is simply as many consecutive layers
// as fit (there is no "most important" layer for speed, and the maths is the same on both).
struct NpuPlan {
    int n_layers = 0;      // layers in the model (0 = unknown)
    int on_npu = 0;        // layers to offload (n_layers = all of them)
    double need = 0.0;     // bytes the plan needs mapped on the NPU
};

[[maybe_unused]] static NpuPlan plan_npu_layers(const std::string & path, int n_ctx, int n_ubatch, double budget) {
    NpuPlan plan;
    double kv = 0.0;
    const double all = estimate_npu_bytes(path, n_ctx, n_ubatch, &kv);
    gguf_init_params params = { /*no_alloc =*/ true, /*ctx =*/ nullptr };
    gguf_context * g = gguf_init_from_file(path.c_str(), params);
    if (g == nullptr) { plan.need = all; return plan; }
    std::vector<double> layer_bytes;
    const int64_t n_t = gguf_get_n_tensors(g);
    for (int64_t i = 0; i < n_t; ++i) {
        const char * name = gguf_get_tensor_name(g, i);
        int blk = -1;
        if (sscanf(name, "blk.%d.", &blk) == 1 && blk >= 0 && blk < 512) {
            if ((int) layer_bytes.size() <= blk) layer_bytes.resize(blk + 1, 0.0);
            layer_bytes[blk] += (double) gguf_get_tensor_size(g, i);
        }
    }
    gguf_free(g);
    plan.n_layers = (int) layer_bytes.size();
    if (plan.n_layers == 0) { plan.need = all; return plan; }
    if (all <= budget) { plan.on_npu = plan.n_layers; plan.need = all; return plan; }
    // Partial: the last layers, from the end, while they fit (weights +10 %, KV cache share, compute buffer).
    const double fixed = (double) n_ubatch * 1024.0 * 1024.0 + 64.0 * 1024.0 * 1024.0;
    const double kv_layer = kv / plan.n_layers;
    double used = fixed;
    for (int i = plan.n_layers - 1; i >= 0; --i) {
        const double cost = layer_bytes[i] * 1.10 + kv_layer;
        if (used + cost > budget) break;
        used += cost;
        ++plan.on_npu;
    }
    plan.need = used;
    return plan;
}

static bool g_hexagon_registered = false;
static std::string g_plugin_dir;   // where libggml-hexagon.so (llama.cpp's Hexagon plugin) and its NPU kernels are

// llama.cpp publishes the Hexagon backend as a plugin (libggml-hexagon.so); LATAS does not compile it. It is loaded
// from the given folder and its registry entry is handed to ggml. "" when it worked, otherwise why not.
static std::string load_hexagon_plugin(ggml_backend_reg_t & reg) {
#if defined(LATAS_NO_NPU_TEXT_PLUGIN)
    (void) reg;
    return lt("this edition of the app has no NPU text support", "esta edición de la app no incluye texto en NPU");
#else
    if (g_plugin_dir.empty()) return lt("the NPU plugin is not installed", "el complemento del NPU no está instalado");
    const std::string path = g_plugin_dir + "/libggml-hexagon.so";
    void * h = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (h == nullptr) {
        const char * e = dlerror();
        LOGE("dlopen(%s) failed: %s", path.c_str(), e ? e : "?");
        return lt("the NPU plugin could not be loaded: ", "no se pudo cargar el complemento del NPU: ") + std::string(e ? e : "?");
    }
    typedef ggml_backend_reg_t (*reg_fn_t)(void);
    reg_fn_t fn = (reg_fn_t) dlsym(h, "ggml_backend_hexagon_reg");
    if (fn == nullptr) {
        LOGE("ggml_backend_hexagon_reg not found in %s", path.c_str());
        return lt("the NPU plugin does not match this app", "el complemento del NPU no corresponde a esta aplicación");
    }
    reg = fn();
    return "";
#endif
}

// Registers the backend if needed. Returns "" when the NPU devices are available, otherwise why not.
// `sessions` is how many virtual sessions of the NPU can be used: 1 on Hexagon V73 (the backend
// forces it: "forcing ndev to 1 for SoCs archs lower than v75"), more on newer chips, where a
// model is split by layers over them.
static std::string ensure_hexagon(const std::string & model_path, int sessions) {
    sessions = std::max(1, std::min(sessions, 4));
    // The app lowers this share after a crash while loading on the NPU (LATAS_NPU_BUDGET_PCT, 25-100): a smaller budget puts fewer layers there.
    double scale = 1.0;
    if (const char * e = getenv("LATAS_NPU_BUDGET_PCT")) { const double v = atof(e); if (v >= 10.0 && v <= 100.0) scale = v / 100.0; }
    double have = NPU_SESSION_BYTES * sessions * scale;
    NpuPlan plan = plan_npu_layers(model_path, NPU_N_CTX, NPU_N_UBATCH, have);
    // Dynamic part: what the NPU maps is shared memory that must be resident (it cannot be swapped), so when the phone's free RAM is short the plan is
    // cut to what is free minus ~1 GiB of headroom (never below 1 GiB). It only acts when the plan would not fit the RAM available now; with enough
    // free RAM nothing changes. A phone with 1.8 GB free and Honor's memory manager killing the app is what this is for.
    {
        const MemInfo mem = read_meminfo();
        if (mem.ok) {
            const double cap = std::max(1024.0, mem.avail - 1024.0) * 1048576.0;
            if (plan.need > cap && cap < have) {
                LOGW("NPU budget cut to the free RAM: %.0f MiB free, plan needed %.2f GB, budget %.2f GB -> %.2f GB",
                     mem.avail, plan.need / 1073741824.0, have / 1073741824.0, cap / 1073741824.0);
                have = cap;
                plan = plan_npu_layers(model_path, NPU_N_CTX, NPU_N_UBATCH, have);
            }
        }
    }
    LOGI("NPU memory estimate: %.2f GB (context %d, micro-batch %d) for %d of %d layers, %.2f GB available in %d session(s)",
         plan.need / 1073741824.0, NPU_N_CTX, NPU_N_UBATCH, plan.on_npu, plan.n_layers, have / 1073741824.0, sessions);
    g_npu_partial_layers = 0;
    g_npu_total_layers = plan.n_layers;
    if (plan.n_layers == 0 && plan.need > have) {
        char buf[200];
        snprintf(buf, sizeof(buf), lt("the model needs ≈ %.1f GB on the NPU and this chip supports ≈ %.1f GB; use a smaller model (e.g. 2B)",
                                      "el modelo necesita ≈ %.1f GB en el NPU y este chip admite ≈ %.1f GB; usa un modelo más pequeño (p. ej. 2B)").c_str(),
                 plan.need / 1073741824.0, have / 1073741824.0);
        return buf;
    }
    if (plan.n_layers > 0 && plan.on_npu < plan.n_layers) {
        // Worth it only with a good share of the layers on the NPU (each hand-over costs a little).
        if (plan.on_npu < std::max(8, plan.n_layers / 3)) {
            char buf[240];
            snprintf(buf, sizeof(buf), lt("this chip's NPU only fits %d of the model's %d layers (≈ %.1f GB per session): not worth it; use a smaller model (e.g. 2B)",
                                          "al NPU de este chip solo le caben %d de las %d capas del modelo (≈ %.1f GB por sesión): no compensa; usa un modelo más pequeño (p. ej. 2B)").c_str(),
                     plan.on_npu, plan.n_layers, have / 1073741824.0);
            return buf;
        }
        g_npu_partial_layers = plan.on_npu;
        LOGW("NPU: the model does not fit whole; the last %d of %d layers go to the NPU and the rest stay on the CPU",
             plan.on_npu, plan.n_layers);
    }
    if (!g_hexagon_registered) {
        setenv("GGML_HEXAGON_DEVICES", std::to_string(sessions).c_str(), 1);
        // CPU-assigned tensors (token embeddings) stay in normal memory instead of being mapped
        // into the DSP's address space as well.
        setenv("GGML_HEXAGON_HOSTBUF", "0", 1);
        ggml_backend_reg_t reg = nullptr;
        const std::string perr = load_hexagon_plugin(reg);
        if (!perr.empty()) return perr;
        if (reg == nullptr) return lt("the NPU could not be opened (libcdsprpc.so missing or no DSP access)", "no se pudo abrir el NPU (falta libcdsprpc.so o no hay acceso al DSP)");
        ggml_backend_register(reg);
        g_hexagon_registered = true;
        for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
            ggml_backend_dev_t dev = ggml_backend_dev_get(i);
            LOGI("ggml device %zu: %s (%s)", i, ggml_backend_dev_name(dev), ggml_backend_dev_description(dev));
        }
    }
    return find_devices("HTP").empty() ? lt("the Hexagon NPU has no session (check the LATAS_LLAMA log)", "el NPU Hexagon no tiene ninguna sesión (revisa el log LATAS_LLAMA)") : "";
}

static void init_backends_once(const std::string & lib_dir) {
    // The Hexagon backend opens its NPU session when the backend registry is created, and
    // the DSP loads libggml-htp-v*.so from ADSP_LIBRARY_PATH, so set it before that.
    // This runs on every load while the plugin is not registered yet: the NPU plugin can be downloaded after a first load in the same
    // process (which used the APK's lib folder), and the first folder must not stick, or dlopen looks for the plugin in the APK.
    if (!lib_dir.empty() && !g_hexagon_registered) {
        g_plugin_dir = lib_dir;
        const std::string adsp = lib_dir + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
    }
    if (g_backend_initialized) return;
    LOGI("ADSP_LIBRARY_PATH=%s", getenv("ADSP_LIBRARY_PATH") ? getenv("ADSP_LIBRARY_PATH") : "(not set)");
    llama_log_set(android_log_callback, nullptr);
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    mtmd_log_set(android_log_callback, nullptr);
#endif
    llama_backend_init();
    g_backend_initialized = true;
    for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        LOGI("ggml device %zu: %s (%s)", i, ggml_backend_dev_name(dev), ggml_backend_dev_description(dev));
    }
}

static std::string load_model_locked(
        const std::string & model_path,
        const std::string & mmproj_path,
        int n_ctx,
        int n_threads,
        int n_gpu_layers,
        const std::vector<ggml_backend_dev_t> & devs,
        bool npu) {
    std::string dev_names;
    for (ggml_backend_dev_t d : devs) dev_names += std::string(dev_names.empty() ? "" : ",") + ggml_backend_dev_name(d);
    LOGI("Loading GGUF model: %s (mmproj=%s, n_ctx=%d, threads=%d, gpu_layers=%d, device=%s)",
         model_path.c_str(), mmproj_path.c_str(), n_ctx, n_threads, n_gpu_layers,
         dev_names.empty() ? "CPU" : dev_names.c_str());

    free_llama_locked();

    struct stat st {};
    if (stat(model_path.c_str(), &st) != 0) {
        LOGE("Model file not found: %s", model_path.c_str());
        return "ERROR: " + lt("Model file not found: ", "No se encontró el archivo del modelo: ") + model_path;
    }
    if (st.st_size < 1024 * 1024) {
        return "ERROR: " + lt("The model file is incomplete or damaged (", "El archivo del modelo está incompleto o dañado (") +
               std::to_string(st.st_size) + lt(" bytes). Import it again.", " bytes). Vuelve a importarlo.");
    }

    // Effective parameters. On the CPU they are tightened when the phone's free RAM is short,
    // because a model that does not stay in memory runs 10-40x slower (it is paged in from storage).
    // The context asked for (8192 from the app) is a ceiling: on the CPU it is the largest of 8192 / 4096 / 2048 / 1024 that fits the free
    // RAM; the GPU and the NPU keep the former 4096 at most (their memory is not measured here).
    int eff_ctx = n_ctx > 0 ? n_ctx : 4096;
    if (npu || !devs.empty()) eff_ctx = std::min(eff_ctx, 4096);
    int eff_ubatch = npu ? NPU_N_UBATCH : 1024;
    int eff_image_tokens = npu ? NPU_IMAGE_TOKENS : 1024;
    std::string mmproj_use = mmproj_path;
    bool vision_skipped = false;
    g_ram_note.clear();
    g_vision_reason.clear();
    g_lazy_mmproj.clear();
    log_memory("before loading");
    if (!npu && devs.empty()) {
        const MemInfo mem = read_meminfo();
        if (mem.ok) {
            struct stat ms {};
            const double mmproj_mb = (!mmproj_use.empty() && stat(mmproj_use.c_str(), &ms) == 0) ? ms.st_size / 1048576.0 : 0.0;
            auto need_mb = [&](int ctx, int ub, double mm_mb) {
                double kv = 0.0;
                estimate_npu_bytes(model_path, ctx, 0, &kv);
                // weights (repacked in RAM, ~ file size) + KV cache + compute buffer (~0.93 MiB per
                // micro-batch token, measured) + vision projector + app, Whisper and runtime overhead
                // KV in q8_0 (8.5 bits per value instead of 16).
                return st.st_size / 1048576.0 + kv * 0.54 / 1048576.0 + 0.93 * ub + mm_mb * 1.05 + 300.0;
            };
            // Android kills an app (LOW_MEMORY) well before MemAvailable reaches zero, so keep ~2 GB of headroom
            // instead of using almost all of it (an 8B vision model "fitting" in 90% was killed on a 12 GB phone).
            const double budget_ram = std::max(mem.avail * 0.60, mem.avail - 2048.0);
            // Phones with swap on storage ("RAM Plus", "RAM extension") can page out what is not in use instead of killing the app:
            // count a third of the free swap (at most 3 GiB). It is slower, so it is said in the note.
            const double swap_allow = mem.swap_total > 0 ? std::min(mem.swap_free * 0.33, 3072.0) : 0.0;
            const double budget = budget_ram + swap_allow;
            double need = need_mb(eff_ctx, eff_ubatch, mmproj_mb);
            LOGI("CPU memory estimate: %.0f MiB needed, %.0f MiB available (budget %.0f)", need, mem.avail, budget);
            // A larger context than the old 4096 is only taken when it fits with the same headroom; otherwise step down to 4096.
            while (need > budget && eff_ctx > 4096) {
                eff_ctx = std::max(4096, eff_ctx / 2);
                need = need_mb(eff_ctx, eff_ubatch, mmproj_mb);
            }
            if (need > budget) {
                eff_ctx = std::min(eff_ctx, 2048);
                eff_ubatch = 512;
                eff_image_tokens = 512;
                need = need_mb(eff_ctx, eff_ubatch, mmproj_mb);
                g_ram_note = lt("Tight RAM: context 2048, batch 512", "RAM justa: contexto 2048, lote 512");
            }
            if (need > budget && mmproj_mb > 0.0 && g_force_vision.load()) {
                // The owner asked to keep vision anyway: the smallest settings that still work, and the projector stays.
                eff_ctx = std::min(eff_ctx, 1024);
                eff_ubatch = 256;
                eff_image_tokens = 256;
                need = need_mb(eff_ctx, eff_ubatch, mmproj_mb);
                g_ram_note += std::string(g_ram_note.empty() ? "" : "; ") + lt("vision kept on purpose: context 1024, batch 256, small pictures", "visión mantenida a propósito: contexto 1024, lote 256, imágenes pequeñas");
            }
            if (need > budget && mmproj_mb > 0.0 && !mmproj_use.empty()) {
                // Does not fit with the projector: text first, the projector is loaded only when a picture arrives (and freed afterwards).
                g_lazy_mmproj = mmproj_use;
                g_lazy_mmproj_mb = mmproj_mb;
                g_lazy_image_tokens = eff_image_tokens;
                mmproj_use.clear();
                need = need_mb(eff_ctx, eff_ubatch, 0.0);
                g_ram_note += std::string(g_ram_note.empty() ? "" : "; ") + lt("vision on demand (loaded only when a picture arrives)", "visión bajo demanda (se carga solo al llegar una foto)");
            }
            if (need > budget) {
                eff_ctx = 1024;
                eff_ubatch = 256;
                need = need_mb(eff_ctx, eff_ubatch, 0.0);
                g_ram_note += lt("; context 1024, batch 256", "; contexto 1024, lote 256");
            }
            if (need > budget_ram && need <= budget) {
                g_ram_note += std::string(g_ram_note.empty() ? "" : "; ") + lt("fits using the phone's swap: it will be slower", "cabe usando el swap del teléfono: irá más lento");
            }
            if (need > budget) {
                // Over the safe budget: it is risky, but it only is "very slow" if it does not even fit in what is free.
                g_ram_note += std::string(g_ram_note.empty() ? "" : "; ") + (need > mem.avail * 0.9
                    ? lt("Not enough RAM, it may be very slow: use a smaller model", "RAM insuficiente, puede ir muy lento: usa un modelo más pequeño")
                    : lt("Little free RAM: close other apps if it is slow or the app closes", "Poca RAM libre: cierra otras apps si va lento o la app se cierra"));
            }
            if (!g_ram_note.empty()) LOGW("%s (need %.0f MiB, available %.0f MiB)", g_ram_note.c_str(), need, mem.avail);
        } else {
            eff_ctx = std::min(eff_ctx, 4096);   // free RAM unknown: do not go above the old default
        }
    }

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = devs.empty() ? 0 : n_gpu_layers;
    // NPU with a model that does not fit whole: only its last layers go there (see plan_npu_layers).
    if (npu && g_npu_partial_layers > 0) model_params.n_gpu_layers = g_npu_partial_layers;
    // Always give an explicit, null-terminated device list. The default selection would
    // pick the GPU even for "CPU", and an empty list means really CPU only.
    std::vector<ggml_backend_dev_t> device_list(devs);
    device_list.push_back(nullptr);
    model_params.devices = device_list.data();
    // On the NPU, tensors kept on the CPU stay in normal memory instead of a DSP-mapped host buffer.
    if (npu) model_params.no_host = true;

    g_model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_model == nullptr) {
        LOGE("Failed to load model from %s", model_path.c_str());
        return "ERROR: " + lt("The GGUF file could not be loaded. Unsupported architecture, damaged file or not enough RAM (see logcat, tag LATAS_LLAMA).",
                              "No se pudo cargar el archivo GGUF. Arquitectura no soportada, archivo dañado o RAM insuficiente (revisa logcat, etiqueta LATAS_LLAMA).");
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = eff_ctx;
    if (npu) ctx_params.n_ctx = std::min<int>(ctx_params.n_ctx, NPU_N_CTX);
    // Image chunks use non-causal attention, which llama.cpp only accepts when the whole
    // chunk fits in one micro-batch (n_ubatch >= image tokens); with 512 a larger image
    // hits a GGML_ASSERT and kills the process.
    // 1024 (not 2048): the compute buffer scales with n_ubatch and 2048 cost ~1.9 GB of RAM.
    ctx_params.n_batch = 1024;
    ctx_params.n_ubatch = eff_ubatch;
    // CPU: KV cache in 8 bits (half the RAM of f16, quality loss negligible). A quantized V cache
    // needs flash attention, which the CPU backend has.
    if (devs.empty()) {
        ctx_params.type_k = GGML_TYPE_Q8_0;
        ctx_params.type_v = GGML_TYPE_Q8_0;
        ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    }
    int num_cpus = n_threads > 0 ? n_threads : 6;
    // Never run more threads than cores the process may use: ggml's threads spin-wait on each
    // other, and oversubscribing the cores makes the whole thing many times slower.
    {
        cpu_set_t allowed;
        CPU_ZERO(&allowed);
        if (sched_getaffinity(0, sizeof(allowed), &allowed) == 0) {
            const int n_allowed = CPU_COUNT(&allowed);
            if (n_allowed > 0 && n_allowed < num_cpus) {
                LOGW("Only %d CPUs are allowed for this process: using %d threads instead of %d", n_allowed, n_allowed, num_cpus);
                num_cpus = n_allowed;
            }
        }
    }
    // CPU-only: use exactly the performance cores (the pool below is pinned to them).
    // Also with a partly offloaded NPU model: its CPU layers run on these threads.
    const bool cpu_threads = devs.empty() || (npu && g_npu_partial_layers > 0);
    const std::vector<int> fast_cores = cpu_threads ? performance_cores() : std::vector<int>();
    if (fast_cores.size() >= 2) num_cpus = (int) fast_cores.size();
    log_cpu_state("at load");
    ctx_params.n_threads = num_cpus;
    g_base_threads = num_cpus;
    g_cpu_busy = false;
    ctx_params.n_threads_batch = num_cpus;

    g_ctx = llama_init_from_model(g_model, ctx_params);
    if (g_ctx == nullptr && ctx_params.type_v != GGML_TYPE_F16) {
        // Some models cannot use flash attention (and so a quantized V cache) on the CPU: retry in f16.
        LOGW("Context with a q8_0 KV cache failed; retrying with f16");
        ctx_params.type_k = GGML_TYPE_F16;
        ctx_params.type_v = GGML_TYPE_F16;
        ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        g_ctx = llama_init_from_model(g_model, ctx_params);
    }
    if (g_ctx == nullptr) {
        LOGE("Failed to create llama_context");
        llama_model_free(g_model);
        g_model = nullptr;
        return "ERROR: Memoria insuficiente para inicializar el contexto (KV Cache).";
    }

    llama_set_abort_callback(g_ctx, abort_cb, nullptr);

    // CPU-only runs: pin the workers to the performance cores the app may use (see adapt_threads_locked).
    g_cpu_only = cpu_threads;
    g_pool_cores.clear();
    g_cpu_note.clear();
    adapt_threads_locked();

    g_lazy_threads = ctx_params.n_threads;
    if (!mmproj_use.empty()) {
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
        mtmd_context_params mparams = mtmd_context_params_default();
        mparams.use_gpu = false;
        mparams.n_threads = ctx_params.n_threads;
        mparams.warmup = false;
        mparams.image_max_tokens = eff_image_tokens; // keep every image well inside n_ubatch / n_ctx
        g_mtmd_ctx = mtmd_init_from_file(mmproj_use.c_str(), g_model, mparams);
        if (g_mtmd_ctx == nullptr) {
            LOGE("Warning: Failed to load mmproj from %s", mmproj_path.c_str());
            g_vision_reason = lt("the vision projector file could not be loaded (it may be damaged or not match this model): delete the model and download it again.", "no se pudo cargar el archivo del proyector de visión (puede estar dañado o no corresponder a este modelo): borra el modelo y descárgalo otra vez.");
            return "OK_NO_VISION";
        }
        LOGI("Multimodal mmproj loaded successfully.");
#else
        return "OK_NO_VISION";
#endif
    }

    LOGI("Model and context loaded successfully.");
    log_memory("after loading");
    return vision_skipped ? "OK_NO_VISION" : "OK";
}

// Quick check that the chosen device really runs the model: one prompt batch and one
// generated token. A hard crash here (the NPU backend aborts the process on some failures)
// is caught by the caller's "attempt in progress" flag at the next start instead of
// happening in the middle of a chat.
static bool run_self_test() {
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const char * text = "Hola, ¿qué tal?";
    std::vector<llama_token> toks(32);
    const int n = llama_tokenize(vocab, text, (int) strlen(text), toks.data(), (int) toks.size(), true, true);
    if (n <= 0) return true;  // cannot build a test prompt: do not block the model
    clear_kv_cache(g_ctx);
    const double t0 = now_ms();
    bool ok = llama_decode(g_ctx, llama_batch_get_one(toks.data(), n)) == 0;
    if (ok) {
        llama_token t = toks[n - 1];
        ok = llama_decode(g_ctx, llama_batch_get_one(&t, 1)) == 0;
    }
    clear_kv_cache(g_ctx);
    LOGI("Self-test %s in %.1fs", ok ? "passed" : "FAILED", (now_ms() - t0) / 1000.0);
    return ok;
}

std::string load_model(
        const std::string & model_path,
        const std::string & mmproj_path,
        int n_ctx,
        int n_threads,
        int n_gpu_layers,
        int accel,
        const std::string & lib_dir,
        int npu_sessions) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    init_backends_once(lib_dir);
    if (n_gpu_layers <= 0) accel = ACCEL_CPU;

    std::string cpu_reason;
    std::vector<ggml_backend_dev_t> devs;
    if (accel == ACCEL_GPU) {
        devs = find_devices("GPUOpenCL");
        if (devs.size() > 1) devs.resize(1);
        if (devs.empty()) cpu_reason = "no hay GPU OpenCL disponible";
        const QuantReport q = devs.empty() ? QuantReport{} : inspect_quant(model_path);
        if (q.ok) {
            LOGI("Quantization: mostly %s, %.0f%% of layer weights in GPU-friendly types (q4_0/q8_0/f16)",
                 q.dominant.c_str(), q.gpu_friendly * 100.0);
            if (q.gpu_friendly < 0.8) {
                cpu_reason = q.dominant + lt(" has no fast GPU kernels; use a Q4_0 version", " no tiene kernels rápidos en GPU; usa una versión Q4_0");
                LOGI("GPU requested but the model is mostly %s: loading on CPU instead", q.dominant.c_str());
                devs.clear();
            }
        }
    } else if (accel == ACCEL_NPU) {
        cpu_reason = ensure_hexagon(model_path, npu_sessions);
        if (cpu_reason.empty()) devs = find_devices("HTP");
    }

    // The NPU backend reports some failures (e.g. "fastrpc_mmap failed", out of address space)
    // as C++ exceptions; uncaught, they kill the whole app. Catch them and fall back to the CPU.
    const bool npu_run = accel == ACCEL_NPU && !devs.empty();
    std::string res;
    try {
        res = load_model_locked(model_path, mmproj_path, n_ctx, n_threads, n_gpu_layers, devs, npu_run);
        if (npu_run && res.rfind("ERROR", 0) != 0 && !run_self_test()) {
            res = "ERROR: " + lt("the NPU self-test failed", "falló la prueba de ejecución en el NPU");
        }
    } catch (const std::exception & e) {
        LOGE("Exception while loading with %s: %s", devs.empty() ? "CPU" : ggml_backend_dev_name(devs[0]), e.what());
        res = std::string("ERROR: ") + e.what();
    } catch (...) {
        res = "ERROR: " + lt("unknown exception", "excepción desconocida");
    }
    if (!devs.empty() && res.rfind("ERROR", 0) == 0) {
        LOGE("%s load failed (%s), retrying on CPU", ggml_backend_dev_name(devs[0]), res.c_str());
        cpu_reason = accel == ACCEL_NPU ? lt("loading on the NPU failed", "falló la carga en el NPU") : lt("loading on the GPU failed", "falló la carga en GPU");
        devs.clear();
        try {
            res = load_model_locked(model_path, mmproj_path, n_ctx, n_threads, 0, devs, false);
        } catch (const std::exception & e) {
            res = std::string("ERROR: ") + e.what();
        }
    }

    if (res.rfind("ERROR", 0) == 0) {
        g_backend_info = lt("no model", "sin modelo");
    } else if (!devs.empty()) {
        g_backend_info = accel == ACCEL_NPU
            ? (g_npu_partial_layers > 0
                   ? lt("NPU partial (Hexagon: last ", "NPU parcial (Hexagon: últimas ") + std::to_string(g_npu_partial_layers) + lt(" of ", " de ") + std::to_string(g_npu_total_layers) +
                         lt(" layers on the NPU, the rest on the CPU)", " capas en el NPU, el resto en la CPU)")
                   : "NPU (Hexagon, " + std::to_string(devs.size()) + lt(" sessions)", " sesiones)"))
                                            : std::string("GPU (OpenCL)");
    } else {
        std::string why = cpu_reason;
        if (!g_ram_note.empty()) why += std::string(why.empty() ? "" : "; ") + g_ram_note;
        g_backend_info = why.empty() ? "CPU" : "CPU (" + why + ")";
    }
    LOGI("Backend: %s", g_backend_info.c_str());
    return res;
}

std::string format_chat(
        const std::vector<std::string> & roles,
        const std::vector<std::string> & contents) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);

    const size_t count = std::min(roles.size(), contents.size());
    const char * tmpl = g_model != nullptr ? llama_model_chat_template(g_model, nullptr) : nullptr;

    // Hybrid-thinking models get an empty think block before each reply (see below). Past replies
    // carry the same block, so the history is written exactly as it sits in the prompt cache;
    // otherwise every turn would differ from the cache right after the previous question.
    const bool no_think = tmpl != nullptr && std::string(tmpl).find("enable_thinking") != std::string::npos;
    std::vector<std::string> texts(contents.begin(), contents.begin() + count);
    if (no_think) {
        for (size_t i = 0; i < count; ++i) {
            if (roles[i] == "assistant" && texts[i].rfind("<think>", 0) != 0) texts[i] = "<think>\n\n</think>\n\n" + texts[i];
        }
    }
    std::vector<llama_chat_message> chat_msgs(count);
    for (size_t i = 0; i < count; ++i) {
        chat_msgs[i].role = roles[i].c_str();
        chat_msgs[i].content = texts[i].c_str();
    }

    // Inkling 2 uses "<|message_user|><|content_text|>...<|end_message|>", which the built-in (non-jinja)
    // llama_chat_apply_template does not know; build it by hand, as its chat template does. A "thinking
    // effort level" system message comes before the first non-system message; level 0 turns thinking off
    // (a phone cannot wait for it), and the reply is opened directly as text.
    if (tmpl != nullptr && std::string(tmpl).find("<|message_user|>") != std::string::npos) {
        std::string out;
        bool effort_done = false;
        auto emit_effort = [&]() {
            out += "<|message_system|><|content_text|>Thinking effort level: 0<|end_message|>";
            effort_done = true;
        };
        for (size_t i = 0; i < count; ++i) {
            if (!effort_done && roles[i] != "system") emit_effort();
            const std::string role = roles[i] == "assistant" ? "<|message_model|>"
                                   : roles[i] == "system"    ? "<|message_system|>"
                                   : roles[i] == "tool"      ? "<|message_tool|>" : "<|message_user|>";
            out += role + "<|content_text|>" + contents[i] + "<|end_message|>";
            if (roles[i] == "assistant") out += "<|content_model_end_sampling|>";
        }
        if (!effort_done) emit_effort();
        out += "<|message_model|><|content_text|>";
        return out;
    }

    // Gemma 4 uses "<|turn>role ... <turn|>", which the built-in (non-jinja)
    // llama_chat_apply_template does not know; build it by hand.
    if (tmpl != nullptr && std::string(tmpl).find("<|turn>") != std::string::npos) {
        std::string out;
        for (size_t i = 0; i < count; ++i) {
            std::string role = roles[i] == "assistant" ? "model" : roles[i];
            out += "<|turn>" + role + "\n" + contents[i] + "<turn|>\n";
        }
        // Empty thought channel = thinking disabled (same as the official template).
        out += "<|turn>model\n<|channel>thought\n<channel|>";
        return out;
    }

    if (tmpl != nullptr && count > 0) {
        {
            int32_t needed = llama_chat_apply_template(tmpl, chat_msgs.data(), chat_msgs.size(), true, nullptr, 0);
            if (needed > 0) {
                std::vector<char> buf(needed + 1, 0);
                int32_t written = llama_chat_apply_template(tmpl, chat_msgs.data(), chat_msgs.size(), true, buf.data(), buf.size());
                if (written > 0) {
                    std::string out(buf.data(), written);
                    // Hybrid-thinking models (Qwen3.5, Qwen3) think by default; on a phone that is a long
                    // wait for every answer. An empty think block is what their template writes with
                    // enable_thinking = false.
                    const std::string t(tmpl);
                    const std::string gen = "<|im_start|>assistant\n";
                    if (t.find("enable_thinking") != std::string::npos && out.size() >= gen.size() &&
                        out.compare(out.size() - gen.size(), gen.size(), gen) == 0) {
                        out += "<think>\n\n</think>\n\n";
                    }
                    return out;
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
        float temperature,
        const TokenSink * sink) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    adapt_threads_locked();

    if (g_model == nullptr || g_ctx == nullptr) {
        return lt("⚠️ Error: no model loaded in memory.", "⚠️ Error: Ningún modelo cargado en memoria.");
    }

    g_abort = false;

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const int n_prompt = -llama_tokenize(vocab, prompt.c_str(), prompt.size(), nullptr, 0, true, true);
    if (n_prompt <= 0) {
        return "⚠️ Error al tokenizar el prompt.";
    }

    std::vector<llama_token> prompt_tokens(n_prompt);
    if (llama_tokenize(vocab, prompt.c_str(), prompt.size(), prompt_tokens.data(), prompt_tokens.size(), true, true) < 0) {
        return lt("⚠️ Internal tokenisation error.", "⚠️ Error interno de tokenización.");
    }

    const int n_ctx = llama_n_ctx(g_ctx);
    if (n_prompt >= n_ctx - 32) {
        return "⚠️ Contexto lleno. Usa /compact o /clear para liberar tokens.";
    }

    // Prompt cache: keep the part of the KV cache that matches the start of this prompt and read
    // only the rest. At least the last prompt token is always read (its logits start the reply).
    int n_keep = 0;
    while (n_keep < (int) g_cache_tokens.size() && n_keep < n_prompt && g_cache_tokens[n_keep] == prompt_tokens[n_keep]) {
        ++n_keep;
    }
    if (n_keep >= n_prompt) n_keep = n_prompt - 1;
    // Recurrent / hybrid models (Qwen3.5, LFM2) cannot cut their state in the middle: there
    // seq_rm fails unless the prompt simply continues the cached tokens, and everything is read again.
    if (n_keep > 0 && !llama_memory_seq_rm(llama_get_memory(g_ctx), 0, n_keep, -1)) n_keep = 0;
    if (n_keep == 0) {
        clear_kv_cache(g_ctx);
    } else {
        g_cache_tokens.resize(n_keep);
    }

    LOGI("generate_text: prompt = %d tokens (%d reused from the cache, %d to read)", n_prompt, n_keep, n_prompt - n_keep);
    log_cpu_state("before the prompt");
    const double t_prompt = now_ms();
    const int n_batch = 512;
    for (int i = n_keep; i < n_prompt; i += n_batch) {
        if (g_abort.load()) return "⚠️ Cancelado.";
        int cur_len = std::min(n_batch, n_prompt - i);
        llama_batch batch = llama_batch_get_one(prompt_tokens.data() + i, cur_len);
        if (llama_decode(g_ctx, batch) != 0) {
            LOGE("llama_decode failed on prompt chunk at %d", i);
            clear_kv_cache(g_ctx);
            return "⚠️ Error durante llama_decode del prompt.";
        }
        g_cache_tokens.insert(g_cache_tokens.end(), prompt_tokens.begin() + i, prompt_tokens.begin() + i + cur_len);
        LOGI("generate_text: prompt %d/%d tokens read (%.1fs)", std::min(i + n_batch, n_prompt), n_prompt,
             (now_ms() - t_prompt) / 1000.0);
    }
    LOGI("generate_text: prompt processed in %.1fs", (now_ms() - t_prompt) / 1000.0);
    g_last.prompt_tokens = n_prompt - n_keep;  // tokens actually read this time
    g_last.prompt_s = (now_ms() - t_prompt) / 1000.0;

    std::unique_ptr<StreamEmitter> emitter;
    if (sink) emitter.reset(new StreamEmitter(*sink));
    std::string output = run_token_generation_loop(g_ctx, vocab, n_prompt, max_tokens, temperature, &g_cache_tokens, emitter.get());
    return output.empty() ? lt("(The model generated no text)", "(El modelo no generó texto)") : output;
}

std::string generate_with_image(
        const std::string & prompt_with_marker,
        const std::string & image_path,
        int max_tokens,
        float temperature) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    adapt_threads_locked();

    if (g_model == nullptr || g_ctx == nullptr) {
        return lt("⚠️ Error: no model loaded in memory.", "⚠️ Error: Ningún modelo cargado en memoria.");
    }

#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    bool loaded_on_demand = false;
    if (g_mtmd_ctx == nullptr && !g_lazy_mmproj.empty()) {
        const MemInfo mem = read_meminfo();
        const double swap_allow = mem.swap_total > 0 ? std::min(mem.swap_free * 0.33, 3072.0) : 0.0;
        // The model and its context are already in RAM: what is left must hold the projector and its working buffers.
        const double need = g_lazy_mmproj_mb * 1.05 + 250.0;
        const double have = std::max(mem.avail * 0.85, mem.avail - 1024.0) + swap_allow;
        if (mem.ok && need > have) {
            g_vision_reason = lt("not enough free RAM to load the vision projector now (", "no hay RAM libre suficiente para cargar ahora el proyector de visión (") +
                              std::to_string((long) mem.avail) + lt(" MiB free, about ", " MiB libres, hacen falta unos ") + std::to_string((long) need) +
                              lt(" MiB needed). Close other apps and send the picture again, or use a smaller model.", " MiB). Cierra otras apps y vuelve a enviar la foto, o usa un modelo más pequeño.");
        } else {
            mtmd_context_params mparams = mtmd_context_params_default();
            mparams.use_gpu = false;
            mparams.n_threads = g_lazy_threads;
            mparams.warmup = false;
            mparams.image_max_tokens = g_lazy_image_tokens;
            g_mtmd_ctx = mtmd_init_from_file(g_lazy_mmproj.c_str(), g_model, mparams);
            if (g_mtmd_ctx == nullptr) {
                g_vision_reason = lt("the vision projector file could not be loaded (it may be damaged or not match this model): delete the model and download it again.", "no se pudo cargar el archivo del proyector de visión (puede estar dañado o no corresponder a este modelo): borra el modelo y descárgalo otra vez.");
            } else {
                loaded_on_demand = true;
                g_vision_reason.clear();
                LOGI("Vision projector loaded on demand (%.0f MiB free before).", mem.avail);
            }
        }
    }
    // Free the projector after the reply when it was loaded on demand and RAM is tight.
    struct LazyRelease {
        bool active;
        ~LazyRelease() {
            if (active && g_mtmd_ctx != nullptr && read_meminfo().avail < 3000.0) {
                mtmd_free(g_mtmd_ctx);
                g_mtmd_ctx = nullptr;
                LOGI("Vision projector freed after the picture (RAM is tight).");
            }
        }
    } lazy_release{loaded_on_demand};
    if (g_mtmd_ctx == nullptr) {
        if (!g_vision_reason.empty())
            return lt("⚠️ Vision is NOT active: ", "⚠️ La visión NO está activa: ") + g_vision_reason;
        return lt("⚠️ Vision is not active. Tick the \"Vision\" box in the app and start the server again (the box is read when the server starts); with an imported model, also select its mmproj-*.gguf file.",
                  "⚠️ La visión no está activa. Marca la casilla «Visión» en la app y vuelve a iniciar el servidor (la casilla se lee al iniciar); con un modelo importado, selecciona también su archivo mmproj-*.gguf.");
    }

    std::string prompt = prompt_with_marker;
    const char * marker = mtmd_default_marker();
    if (prompt.find(marker) == std::string::npos) {
        prompt = std::string(marker) + "\n" + prompt;
    }

    mtmd_helper_bitmap_wrapper wrapped = mtmd_helper_bitmap_init_from_file(
            g_mtmd_ctx, image_path.c_str(), false, mtmd_helper_init_opt_default());
    mtmd_bitmap * bmp = wrapped.bitmap;
    if (bmp == nullptr) {
        return lt("⚠️ Error decoding the image that was sent.", "⚠️ Error al decodificar la imagen enviada.");
    }

    clear_kv_cache(g_ctx);

    // text_len must be set: llama.cpp 1.0.0 reads the text with this length (an uninitialised one made mtmd_tokenize throw std::bad_alloc).
    mtmd_input_text inp_txt{};
    inp_txt.text = prompt.c_str();
    inp_txt.text_len = prompt.size();
    inp_txt.add_special = true;
    inp_txt.parse_special = true;

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    const mtmd_bitmap * bitmaps[1] = { bmp };
    const uint32_t bmp_w = mtmd_bitmap_get_nx(bmp), bmp_h = mtmd_bitmap_get_ny(bmp);
    int markers = 0;
    for (size_t pos = prompt.find(marker); pos != std::string::npos; pos = prompt.find(marker, pos + 1)) ++markers;
    g_last_error_line.clear();
    int32_t tok_res = mtmd_tokenize(g_mtmd_ctx, chunks, &inp_txt, bitmaps, 1);
    mtmd_bitmap_free(bmp);

    if (tok_res != 0) {
        mtmd_input_chunks_free(chunks);
        // 1 = the number of media markers in the prompt differs from the number of images; 2 = the picture could not be prepared.
        LOGE("mtmd_tokenize failed: code %d, picture %ux%u, %d media marker(s) in the prompt, prompt %zu characters, n_ctx %d",
             (int) tok_res, bmp_w, bmp_h, markers, prompt.size(), (int) llama_n_ctx(g_ctx));
        return lt("⚠️ Error processing the image's visual tokens (code ", "⚠️ Error al procesar tokens visuales de la imagen (código ") +
               std::to_string(tok_res) + ", " + std::to_string(markers) + lt(" media marker(s) in the prompt; picture ", " marcador(es) en el prompt; imagen ") +
               std::to_string(bmp_w) + "x" + std::to_string(bmp_h) + lt(", vision ", ", visión ") + (mtmd_support_vision(g_mtmd_ctx) ? "1" : "0") + lt(", free RAM ", ", RAM libre ") + std::to_string((long) read_meminfo().avail) + " MiB; " + g_last_error_line.substr(0, 220) + ").";
    }

    llama_pos new_n_past = 0;
    const double t_eval = now_ms();
    int32_t eval_res = mtmd_helper_eval_chunks(g_mtmd_ctx, g_ctx, chunks, 0, 0, 1024, true, &new_n_past);
    mtmd_input_chunks_free(chunks);
    g_last.prompt_tokens = (int) new_n_past;
    g_last.prompt_s = (now_ms() - t_eval) / 1000.0;

    if (eval_res != 0) {
        return lt("⚠️ Error evaluating the image in the context (check the context window).", "⚠️ Error evaluando imagen en el contexto (verifica ventana de contexto).");
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::string output = run_token_generation_loop(g_ctx, vocab, new_n_past, max_tokens, temperature);
    return output.empty() ? lt("(The model generated no description of the image)", "(El modelo no generó descripción de la imagen)") : output;
#else
    return lt("⚠️ Multimodal support is not compiled into this version.", "⚠️ Soporte multimodal no compilado en esta versión.");
#endif
}

int set_cpu_busy(bool busy) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (g_ctx == nullptr || g_base_threads < 2) return g_base_threads;
    const int n = busy ? g_base_threads - 1 : g_base_threads;
    if (busy != g_cpu_busy) {
        llama_set_n_threads(g_ctx, n, n);
        g_cpu_busy = busy;
        LOGI("CPU %s: %d threads", busy ? "busy (a download is running), one performance core left free" : "free again", n);
    }
    return n;
}

std::string cpu_note() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return g_cpu_note;
}

std::string last_stats() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    char buf[128];
    snprintf(buf, sizeof(buf), "%d|%.2f|%d|%.2f", g_last.prompt_tokens, g_last.prompt_s, g_last.gen_tokens, g_last.gen_s);
    return buf;
}

/** Context size of the loaded model (0 without one). */
int context_size() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return g_ctx != nullptr ? (int) llama_n_ctx(g_ctx) : 0;
}

std::string backend_info() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return g_model != nullptr ? g_backend_info : lt("no model", "sin modelo");
}

// Fixed synthetic workload so GPU and CPU runs compare like for like: a warm-up decode,
// then n_prompt tokens of prompt processing and n_gen generated tokens (greedy, with
// end-of-generation ignored so every run generates the same number of tokens).
std::string bench(int n_prompt, int n_gen) {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    adapt_threads_locked();
    if (g_model == nullptr || g_ctx == nullptr) return "ERROR: " + lt("no model loaded", "ningún modelo cargado");

    const int n_ctx = llama_n_ctx(g_ctx);
    n_prompt = std::max(16, std::min(n_prompt, n_ctx / 2));
    n_gen = std::max(8, std::min(n_gen, n_ctx / 4));

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const char * filler = " La casa es grande y el perro duerme en el jardín.";
    std::vector<llama_token> unit(64);
    const int n_unit = llama_tokenize(vocab, filler, (int) strlen(filler), unit.data(), (int) unit.size(), false, false);
    if (n_unit <= 0) return "ERROR: " + lt("tokenisation", "tokenización");
    std::vector<llama_token> tokens(n_prompt);
    for (int i = 0; i < n_prompt; ++i) tokens[i] = unit[i % n_unit];

    g_abort = false;

    // Warm-up: the first decodes pay one-off costs (kernel setup, weight repacks).
    clear_kv_cache(g_ctx);
    if (llama_decode(g_ctx, llama_batch_get_one(tokens.data(), 16)) != 0) {
        clear_kv_cache(g_ctx);
        return "ERROR: llama_decode (calentamiento)";
    }
    clear_kv_cache(g_ctx);

    const double t_pp = now_ms();
    const int n_batch = 512;
    for (int i = 0; i < n_prompt; i += n_batch) {
        const int len = std::min(n_batch, n_prompt - i);
        if (g_abort.load() || llama_decode(g_ctx, llama_batch_get_one(tokens.data() + i, len)) != 0) {
            clear_kv_cache(g_ctx);
            return "ERROR: llama_decode (prompt)";
        }
    }
    const double pp_s = (now_ms() - t_pp) / 1000.0;

    llama_sampler * smpl = llama_sampler_init_greedy();
    const double t_tg = now_ms();
    int done = 0;
    while (done < n_gen && !g_abort.load()) {
        llama_token t = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_decode(g_ctx, llama_batch_get_one(&t, 1)) != 0) break;
        done++;
    }
    const double tg_s = (now_ms() - t_tg) / 1000.0;
    llama_sampler_free(smpl);
    clear_kv_cache(g_ctx);

    char buf[192];
    snprintf(buf, sizeof(buf), lt("prompt %.1f tok/s (%d tok, %.1f s) · generation %.2f tok/s (%d tok, %.1f s)",
                                  "prompt %.1f tok/s (%d tok, %.1f s) · generación %.2f tok/s (%d tok, %.1f s)").c_str(),
             pp_s > 0 ? n_prompt / pp_s : 0.0, n_prompt, pp_s,
             tg_s > 0 ? done / tg_s : 0.0, done, tg_s);
    LOGI("bench [%s]: %s", g_backend_info.c_str(), buf);
    return buf;
}

void unload_model() {
    g_abort = true;  // interrupt any running generation before waiting for the lock
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    free_llama_locked();
    g_abort = false;
    LOGI("Model unloaded.");
}

void set_force_vision(bool v) { g_force_vision = v; }

std::string vision_reason() { return g_vision_reason; }

bool is_model_loaded() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return g_model != nullptr && g_ctx != nullptr;
}

bool is_vision_loaded() {
    std::lock_guard<std::mutex> lock(g_llama_mutex);
#if defined(LATAS_HAS_MTMD) && LATAS_HAS_MTMD
    return g_mtmd_ctx != nullptr || !g_lazy_mmproj.empty();   // loaded, or loaded on demand
#else
    return false;
#endif
}

} // namespace latas
