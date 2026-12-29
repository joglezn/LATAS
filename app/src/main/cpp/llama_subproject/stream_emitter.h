// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
//
// Token streaming without llama.cpp: turns the raw text the model produces into the clean text the app shows, piece by piece.
// Header only, so that it can be tested on a PC (tools/test_stream_emitter.cpp).
//
// The rules are those of clean_model_text(), which the non-streaming path uses on the finished text:
//  - reasoning blocks (<think>...</think>, <|channel>...<channel|>) are dropped; a block that is still open hides everything after it;
//  - stop markers are dropped;
//  - leading and trailing white space is trimmed.
// So that what was sent never has to be taken back, the emitter holds back: the end of the text while it could be the start of a marker
// ("<thi"), trailing white space (it may be the trim at the end), and the bytes of a UTF-8 character that is not complete yet.
#pragma once

#include <algorithm>
#include <cstddef>
#include <functional>
#include <string>

namespace latas {

/** Receives a piece of clean text; returns false to stop the generation (the consumer left). */
using TokenSink = std::function<bool(const std::string &)>;

inline void replace_all_text(std::string & s, const std::string & from, const std::string & to) {
    if (from.empty()) return;
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
}

/** Removes the reasoning blocks; an unterminated one removes the rest of the text. */
inline std::string strip_reasoning_blocks(std::string out) {
    for (;;) {
        size_t start = out.find("<|channel>");
        if (start == std::string::npos) break;
        size_t end = out.find("<channel|>", start);
        if (end == std::string::npos) { out.erase(start); break; }
        out.erase(start, end + std::string("<channel|>").size() - start);
    }
    for (;;) {
        size_t start = out.find("<think>");
        if (start == std::string::npos) break;
        size_t end = out.find("</think>", start);
        if (end == std::string::npos) { out.erase(start); break; }
        out.erase(start, end + std::string("</think>").size() - start);
    }
    return out;
}

inline const char * const * stop_markers() {
    static const char * const list[] = {"<turn|>", "<end_of_turn>", "<|im_end|>", "<|endoftext|>", "<|end_message|>", nullptr};
    return list;
}

/** The text of the answer as the user must see it (the same cleaning for the finished text and for the stream). */
inline std::string clean_model_text(std::string out) {
    out = strip_reasoning_blocks(std::move(out));
    for (const char * const * s = stop_markers(); *s; ++s) replace_all_text(out, *s, "");
    size_t first = out.find_first_not_of(" \n\r\t");
    if (first == std::string::npos) return "";
    size_t last = out.find_last_not_of(" \n\r\t");
    return out.substr(first, last - first + 1);
}

/** Length of the longest end of [s] that is the beginning (but not the whole) of a marker that is cut out of the text. */
inline size_t marker_prefix_len(const std::string & s) {
    static const char * const markers[] = {"<think>", "</think>", "<|channel>", "<channel|>", "<turn|>", "<end_of_turn>", "<|im_end|>", "<|endoftext|>", "<|end_message|>", nullptr};
    size_t best = 0;
    for (const char * const * m = markers; *m; ++m) {
        const std::string mk(*m);
        for (size_t k = std::min(mk.size() - 1, s.size()); k > best; --k) {
            if (s.compare(s.size() - k, k, mk, 0, k) == 0) { best = k; break; }
        }
    }
    return best;
}

/** The largest end <= [end] that does not cut a UTF-8 character in two. */
inline size_t utf8_complete_end(const std::string & s, size_t end) {
    if (end == 0) return 0;
    size_t j = end - 1;
    while (j > 0 && (static_cast<unsigned char>(s[j]) & 0xC0) == 0x80) --j;   // back to the first byte of the last character
    const unsigned char lead = static_cast<unsigned char>(s[j]);
    size_t need = 1;
    if (lead >= 0xF0) need = 4; else if (lead >= 0xE0) need = 3; else if (lead >= 0xC0) need = 2;
    return (j + need > end) ? j : end;
}

class StreamEmitter {
public:
    explicit StreamEmitter(TokenSink sink) : sink_(std::move(sink)) {}

    /** [raw] is ALL the text produced so far. Sends what is new and safe to show. False: the consumer asked to stop. */
    bool push(const std::string & raw) {
        if (stopped_) return false;
        std::string t = strip_reasoning_blocks(raw);
        for (const char * const * s = stop_markers(); *s; ++s) replace_all_text(t, *s, "");
        const size_t first = t.find_first_not_of(" \n\r\t");
        if (first == std::string::npos) return true;
        t.erase(0, first);
        size_t end = t.size();
        end -= marker_prefix_len(t);
        while (end > 0 && (t[end - 1] == ' ' || t[end - 1] == '\n' || t[end - 1] == '\r' || t[end - 1] == '\t')) --end;
        end = utf8_complete_end(t, end);
        return send_from(t, end);
    }

    /** The generation is over: sends the rest of the finished, trimmed text. */
    void finish(const std::string & final_clean) {
        if (stopped_) return;
        send_from(final_clean, final_clean.size());
    }

    const std::string & emitted() const { return emitted_; }
    bool stopped() const { return stopped_; }

private:
    bool send_from(const std::string & t, size_t end) {
        if (end <= emitted_.size() || t.compare(0, emitted_.size(), emitted_) != 0) return true;   // nothing new (or text that no longer matches: never take back)
        const std::string piece = t.substr(emitted_.size(), end - emitted_.size());
        emitted_ += piece;
        if (!sink_(piece)) { stopped_ = true; return false; }
        return true;
    }

    TokenSink sink_;
    std::string emitted_;
    bool stopped_ = false;
};

}  // namespace latas
