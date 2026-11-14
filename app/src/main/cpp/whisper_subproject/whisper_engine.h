#pragma once

#include <string>
#include <vector>

namespace latas_whisper {

bool load_model(const std::string & model_path);
std::string transcribe_pcm(const std::vector<float> & pcm, int n_threads);
bool is_loaded();
void free_model();

} // namespace latas_whisper
