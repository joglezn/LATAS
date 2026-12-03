// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once

#include <cstdint>
#include <string>
#include <vector>

// Stable Diffusion 1.5 on the Snapdragon NPU (Hexagon HTP) through Qualcomm's QNN runtime.
//
// Runs the three QNN context binaries of Qualcomm AI Hub's "stable_diffusion_v1_5"
// w8a16 export (text_encoder.bin, unet.bin, vae.bin): the CLIP tokenizer, the DPM++ 2M Karras
// scheduler and classifier-free guidance run on the CPU, every network on the NPU.
// The QNN libraries are loaded at run time from lib_dir, so the app still starts on
// phones without them.
namespace latas_npu {

struct Image {
    std::string error;  // empty on success
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgb;  // width * height * 3
};

// Image to image: weights (one per latent position, 1 = keep the photo there) that pin the faces of the starting photo during the
// sampler steps of the next picture; empty = no pinning. Set before generate(), cleared by the caller afterwards.
void set_face_keep_mask(const std::vector<float> & mask, float frac = 1.0f);

// True when this build was compiled against the QNN SDK.
bool compiled_in();

Image generate(const std::string & model_dir,
               const std::string & lib_dir,
               const std::string & prompt,
               const std::string & negative_prompt,
               int steps,
               float guidance,
               uint64_t seed,
               int sd_version,   // 1 = SD 1.5 (epsilon), 2 = SD 2.1 (v-prediction)
               const std::string & upscaler_model = "",  // Real-ESRGAN context binary; "" = no upscaling
               int upscale_to = 0,   // 1024 or 2048 (pixels per side)
               int refine_steps = 0,   // steps of each extra low-noise pass after the main loop (0 = off)
               int refine_passes = 1,  // how many of those passes (restart sampling), each from a slightly lower noise level
               // Image-to-image: a raw 512x512 RGB picture (init_rgb, 786432 bytes) is encoded by the VAE encoder
               // context binary init_encoder_model (loaded only for this, then freed) and the sampler starts from it,
               // noised to `strength` (0 = keep it, 1 = ignore it). "" / empty = draw from noise.
               const std::string & init_encoder_model = "",
               const std::vector<uint8_t> & init_rgb = {},
               float strength = 0.6f,
               // More pictures of the same request follow (same model): keep the runtime, the networks and the prompt's
               // embeddings loaded for them instead of loading and encoding again (freed by release_session()).
               // Not used when starting from a photo.
               bool keep_loaded = false,
               // SDXL only: sampling schedule. 0 = the engine's default (Align Your Steps), 1 = AYS, 2 = evenly spaced timesteps.
               int schedule = 0);

// Frees what generate(keep_loaded = true) kept.
void release_session();

// NPU XL only: `count` pictures (seeds seed, seed+1, ...) from one load of the networks and one encoding of the prompt.
std::vector<Image> generate_many(const std::string & model_dir,
                                 const std::string & lib_dir,
                                 const std::string & prompt,
                                 const std::string & negative_prompt,
                                 int steps,
                                 float guidance,
                                 uint64_t seed,
                                 const std::string & upscaler_model,
                                 int upscale_to,
                                 int count,
                                 int refine_steps,
                                 int refine_passes,
                                 int schedule);

// Real-ESRGAN x4 on the NPU for any RGB picture (e.g. the CPU models' output): replaces rgb/w/h
// with a picture of upscale_to px per side (x4, or x4 averaged down to x2). Returns "" on success.
// `texture` > 0 puts back the fine texture Real-ESRGAN General smooths away (pores, grain): result += texture * (original upscaled - its blur).
std::string upscale_image(const std::string & lib_dir, const std::string & upscaler_model,
                          std::vector<uint8_t> & rgb, int & width, int & height, int upscale_to, float texture = 0.0f);

}  // namespace latas_npu
