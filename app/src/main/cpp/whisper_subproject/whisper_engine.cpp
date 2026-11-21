// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "whisper_engine.h"
#include <mutex>
#include <android/log.h>
#include "whisper.h"

#define WLOG_TAG "LATAS_WHISPER"
#define WLOGI(...) __android_log_print(ANDROID_LOG_INFO, WLOG_TAG, __VA_ARGS__)
#define WLOGE(...) __android_log_print(ANDROID_LOG_ERROR, WLOG_TAG, __VA_ARGS__)

namespace latas_whisper {

static struct whisper_context * g_wctx = nullptr;
static std::mutex g_whisper_mutex;

bool load_model(const std::string & model_path) {
    std::lock_guard<std::mutex> lock(g_whisper_mutex);

    if (g_wctx != nullptr) {
        whisper_free(g_wctx);
        g_wctx = nullptr;
    }

    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;

    g_wctx = whisper_init_from_file_with_params(model_path.c_str(), cparams);
    if (g_wctx == nullptr) {
        WLOGE("Failed to load whisper model from %s", model_path.c_str());
        return false;
    }

    WLOGI("Whisper model loaded: %s", model_path.c_str());
    return true;
}

std::string transcribe_pcm(const std::vector<float> & pcm, int n_threads) {
    std::lock_guard<std::mutex> lock(g_whisper_mutex);

    if (g_wctx == nullptr || pcm.empty()) {
        return "";
    }

    struct whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.print_progress = false;
    wparams.print_special = false;
    wparams.print_realtime = false;
    wparams.print_timestamps = false;
    wparams.translate = false;
    wparams.language = "auto";
    wparams.n_threads = n_threads > 0 ? n_threads : 4;

    if (whisper_full(g_wctx, wparams, pcm.data(), static_cast<int>(pcm.size())) != 0) {
        WLOGE("whisper_full failed");
        return "";
    }

    std::string result;
    const int n_segments = whisper_full_n_segments(g_wctx);
    for (int i = 0; i < n_segments; ++i) {
        const char * text = whisper_full_get_segment_text(g_wctx, i);
        if (text != nullptr) {
            result += text;
        }
    }
    return result;
}

bool is_loaded() {
    std::lock_guard<std::mutex> lock(g_whisper_mutex);
    return g_wctx != nullptr;
}

void free_model() {
    std::lock_guard<std::mutex> lock(g_whisper_mutex);
    if (g_wctx != nullptr) {
        whisper_free(g_wctx);
        g_wctx = nullptr;
    }
}

} // namespace latas_whisper
