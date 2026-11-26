// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once

#include <atomic>

// What the image engine is doing right now, read by the app (ImageGenerator.progress) while a
// picture is being made, to show it in Telegram.
namespace latas_progress {

// ENCODING: the image model is already loaded (kept from the previous picture of the request) and only the prompt is encoded.
enum Stage { IDLE = 0, LOADING = 1, SAMPLING = 2, DECODING = 3, UPSCALING = 4, ENCODING = 5 };

inline std::atomic<int> stage{IDLE};
inline std::atomic<int> step{0};
inline std::atomic<int> steps{0};
inline std::atomic<float> sec_per_step{0.0f};

// Picture being drawn (0-based) and how many the current call makes (a batch from one load of the model).
inline std::atomic<int> batch_index{0};
inline std::atomic<int> batch_total{1};
inline void set_batch(int index, int total) {
    batch_index = index;
    batch_total = total;
}

inline void set(int st, int s = 0, int n = 0, float sps = 0.0f) {
    step = s;
    steps = n;
    sec_per_step = sps;
    stage = st;
}

}  // namespace latas_progress
