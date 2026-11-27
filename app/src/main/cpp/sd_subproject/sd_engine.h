// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once
#include <string>

namespace latas_sd {

// Generates one image and writes it as PNG to out_png_path.
// Returns "OK" or a message starting with "ERROR:".
std::string generate(
        const std::string & model_path,
        const std::string & prompt,
        const std::string & negative_prompt,
        int width,
        int height,
        int steps,
        long long seed,
        int n_threads,
        // Tiny autoencoder (TAESD) used instead of the full VAE to decode; "" = full VAE.
        const std::string & taesd_path,
        float guidance,
        const std::string & sampler,
        const std::string & scheduler,
        const std::string & llm_path,
        const std::string & vae_path,
        bool gpu,
        bool step_cache,
        bool keep_loaded,  // more pictures follow: keep the model loaded for them
        const std::string & lib_dir,
        const std::string & upscaler_model,
        int upscale_to,
        // Optional start picture (image-to-image): a raw RGB file of width x height x 3 bytes ("" = none) and how far
        // the model may depart from it (0 = keep it, 1 = ignore it).
        const std::string & init_rgb_path,
        float strength,
        const std::string & out_png_path,
        // count > 1: that many pictures from ONE load of the model and ONE encoding of the prompt (seeds seed, seed+1, ...),
        // written as <name>_0.<ext>, <name>_1.<ext>, ... (see batch_path); 1 = the single file out_png_path.
        int count = 1);

// The file of picture [index] of a batch of [count] pictures: "<name>_<index>.<ext>" (the path itself when count <= 1).
std::string batch_path(const std::string & path, int index, int count);

// Stable Diffusion 1.5 on the Snapdragon NPU (see npu_engine.h); writes a PNG.
// Returns "OK" or a message starting with "ERROR:".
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
        // Image-to-image on the NPU: the VAE encoder binary and a raw 512x512x3 RGB file of the photo ("" = none).
        const std::string & init_encoder_model,
        const std::string & init_rgb_path,
        float strength,
        const std::string & out_png_path,
        // More pictures of the request follow: keep the NPU networks and the prompt's embeddings loaded (freed by release()).
        bool keep_loaded = false,
        // SDXL only: 0 = default schedule (Align Your Steps), 1 = AYS, 2 = evenly spaced timesteps.
        int schedule = 0,
        // NPU XL only: that many pictures from one load of the networks, written with batch_path (1 = the single file).
        int count = 1);

// True if this build includes the NPU engine (compiled against the QNN SDK).
bool npu_compiled_in();

// Frees an image model kept loaded by generate(keep_loaded = true).
void release();

// The last picture ran while Android allowed only the slow cores.
bool cores_restricted();

// "stage|step|steps|seconds_per_step" of the picture being made (stage: see progress.h).
std::string progress();

}  // namespace latas_sd
