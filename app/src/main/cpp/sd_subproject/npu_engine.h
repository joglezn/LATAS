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
               int refine_steps = 0);  // extra low-noise steps after the main loop (0 = off)

}  // namespace latas_npu
