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
        const std::string & out_png_path);

}  // namespace latas_sd
