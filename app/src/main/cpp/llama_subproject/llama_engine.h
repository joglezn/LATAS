// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once

#include <cstdint>
#include <string>
#include <vector>
#include "stream_emitter.h"

namespace latas {

enum Accel { ACCEL_CPU = 0, ACCEL_GPU = 1, ACCEL_NPU = 2 };

// accel picks the offload device (GPU = OpenCL, NPU = Hexagon); lib_dir is the app's
// native library directory, where the NPU-side libraries live; npu_sessions is how many
// virtual NPU sessions the chip allows (1 on Hexagon V73).
std::string load_model(
    const std::string & model_path,
    const std::string & mmproj_path,
    int n_ctx,
    int n_threads,
    int n_gpu_layers,
    int accel,
    const std::string & lib_dir,
    int npu_sessions
);

std::string format_chat(
    const std::vector<std::string> & roles,
    const std::vector<std::string> & contents
);

/** Sampling settings besides the temperature. Set before a generation with [set_sampling]; [reset_sampling] restores the defaults. */
struct Sampling {
    float top_p = 0.9f;          // nucleus sampling (1.0 = off)
    int top_k = 40;              // 0 = off
    float min_p = 0.05f;         // 0 = off
    float repeat_penalty = 1.1f; // over the last 64 generated tokens; 1.0 = off
    int64_t seed = -1;           // < 0: random
};
void set_sampling(const Sampling & s);

// [sink] (optional): receives the clean text piece by piece while it is generated; returning false stops the generation.
// The return value is still the whole clean text (as before).
std::string generate_text(
    const std::string & prompt,
    int max_tokens,
    float temperature,
    const TokenSink * sink = nullptr
);

std::string generate_with_image(
    const std::string & prompt_with_marker,
    const std::string & image_path,
    int max_tokens,
    float temperature
);

/** Speed of the last reply: "prompt_tokens|prompt_seconds|generated_tokens|generated_seconds". */
std::string last_stats();

/**
 * Something else is busy on the CPU (e.g. a large download: TLS decryption and disk writes take a
 * performance core). The workers are pinned and wait for each other, so one shared core slows every
 * token; with [busy] the model leaves one performance core free. Returns the thread count in use.
 */
int set_cpu_busy(bool busy);

/** A warning for the user when Android only lets the app use slow cores, or "". */
std::string cpu_note();

/** Context size (tokens) of the loaded model, 0 without one. */
int context_size();

/** Where the loaded model runs, e.g. "GPU (OpenCL)" or "CPU (reason)". */
std::string backend_info();

/** Synthetic prompt + generation benchmark: a readable result line, or "ERROR: …". */
std::string bench(int n_prompt, int n_gen);

void unload_model();
bool is_model_loaded();

// Why the vision projector is not active although it was asked for (empty if it is, or it was not asked for).
std::string vision_reason();

// Keep the vision projector even when the free RAM is short (set before loading the model).
void set_force_vision(bool v);
bool is_vision_loaded();

} // namespace latas
