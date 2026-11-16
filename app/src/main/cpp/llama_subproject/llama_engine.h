#pragma once

#include <string>
#include <vector>

namespace latas {

std::string load_model(
    const std::string & model_path,
    const std::string & mmproj_path,
    int n_ctx,
    int n_threads,
    int n_gpu_layers
);

std::string format_chat(
    const std::vector<std::string> & roles,
    const std::vector<std::string> & contents
);

std::string generate_text(
    const std::string & prompt,
    int max_tokens,
    float temperature
);

std::string generate_with_image(
    const std::string & prompt_with_marker,
    const std::string & image_path,
    int max_tokens,
    float temperature
);

void unload_model();
bool is_model_loaded();
bool is_vision_loaded();

} // namespace latas
