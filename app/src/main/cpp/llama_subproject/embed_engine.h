// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once

#include <string>
#include <vector>

namespace latas {

/**
 * Text embeddings for the offline document search (EmbeddingGemma 2). A model of its own, loaded on the CPU next to (and independent of) the
 * chat model: it has its own context and lock, so loading, using or unloading it never touches a chat in progress.
 */

/** Loads the embeddings model at [path]. Returns "" on success or a message that starts with "ERROR: ". */
std::string embed_load(const std::string & path, int n_threads);

/** True while the embeddings model is loaded. */
bool embed_loaded();

/** Length of a vector (0 when nothing is loaded). */
int embed_dim();

/**
 * Embeds [text] (cut at the model's input limit) into [out], a unit-length vector. Returns false if no model is loaded or the text could
 * not be processed.
 */
bool embed_text(const std::string & text, std::vector<float> & out);

/** Frees the model and its context. */
void embed_unload();

}  // namespace latas
