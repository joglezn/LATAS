// SPDX-License-Identifier: AGPL-3.0-only
// Test of app/src/main/cpp/llama_subproject/stream_emitter.h on a PC:
//   g++ -std=c++17 -O1 -I app/src/main/cpp/llama_subproject tools/test_stream_emitter.cpp -o /tmp/test_stream && /tmp/test_stream
// The model text is cut at random points (inside markers and inside multi-byte characters), like tokens do; what the stream sends has to be
// exactly the clean text of the finished answer, never contain a piece of a marker or half a character, and the stop request has to be obeyed.
#include "stream_emitter.h"
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

using namespace latas;

static bool valid_utf8(const std::string & s) {
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = s[i]; size_t n = c < 0x80 ? 1 : c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 0;
        if (n == 0 || i + n > s.size()) return false;
        for (size_t k = 1; k < n; k++) if ((static_cast<unsigned char>(s[i + k]) & 0xC0) != 0x80) return false;
        i += n;
    }
    return true;
}

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; std::printf("FAIL: "); std::printf(__VA_ARGS__); std::printf("\n"); } } while (0)

int main() {
    const std::vector<std::string> samples = {
        "Hello! How can I help you today?",
        "<think>The user says hi. I should greet.</think>\n\nHello! How can I help?",
        "<think>\nlong\nreasoning with < and <th and </ inside\n</think>Answer: 2 < 3 and <b>bold</b> stays.",
        "<|channel>thought: hidden<channel|>Visible text here.",
        "Hola, ¿qué tal? Aquí va un emoji 😊 y otro 🧠 y eñes: señor, año, ñandú.",
        "Texto con <|im_end|> marcador de parada en medio y más",
        "Answer ends with stop<|im_end|>",
        "   leading and trailing space  \n\n",
        "<think>only reasoning, never closed",
        "Code:\n```python\nfor i in range(3):\n    print(i)\n```\nDone.",
        "日本語のテキストと中文,混合 with ASCII and 😀😀😀.",
        "a<",
        "a<think",
        "<",
        "",
    };
    std::mt19937 rng(12345);
    int cases = 0;
    for (const auto & raw : samples) {
        for (int round = 0; round < 400; round++) {
            // cut the raw text at random byte positions
            std::vector<size_t> cuts = {0};
            for (size_t p = 1; p < raw.size(); p++) if (rng() % 4 == 0) cuts.push_back(p);
            cuts.push_back(raw.size());
            std::string sent;
            std::vector<std::string> pieces;
            StreamEmitter em([&](const std::string & piece) { pieces.push_back(piece); sent += piece; return true; });
            std::string so_far;
            for (size_t i = 1; i < cuts.size(); i++) {
                so_far.append(raw, cuts[i - 1], cuts[i] - cuts[i - 1]);
                em.push(so_far);
            }
            const std::string clean = clean_model_text(raw);
            em.finish(clean);
            cases++;
            CHECK(sent == clean, "stream differs from the clean text\n  raw  : %s\n  clean: %s\n  sent : %s", raw.c_str(), clean.c_str(), sent.c_str());
            // a text that ends in a cut marker ("a<think") keeps it, as the non-streaming path does: only check the others
            const bool clean_has_marker = clean.find("<think") != std::string::npos || clean.find("</think") != std::string::npos ||
                                          clean.find("<|") != std::string::npos;
            for (const auto & p : pieces) {
                CHECK(valid_utf8(p), "a piece is not valid UTF-8: %s", p.c_str());
                CHECK(clean_has_marker || (p.find("<think") == std::string::npos && p.find("</think") == std::string::npos && p.find("<|im_") == std::string::npos &&
                      p.find("<|channel") == std::string::npos), "a piece contains a marker: %s", p.c_str());
            }
        }
    }
    // the consumer asks to stop: nothing more is sent after that
    {
        int received = 0;
        StreamEmitter em([&](const std::string &) { received++; return received < 3; });
        std::string so_far;
        for (int i = 0; i < 50; i++) { so_far += "word" + std::to_string(i) + " "; em.push(so_far); }
        CHECK(received == 3, "stop request: received %d pieces, expected 3", received);
        CHECK(em.stopped(), "the emitter did not remember the stop");
    }
    // helpers
    CHECK(marker_prefix_len("abc<thi") == 4, "marker_prefix_len(<thi)=%zu", marker_prefix_len("abc<thi"));
    CHECK(marker_prefix_len("abc<think>") == 0, "a complete marker is not a prefix");
    CHECK(marker_prefix_len("x</") == 2, "marker_prefix_len(</)");
    CHECK(utf8_complete_end("a\xC3", 2) == 1, "half a 2-byte character");
    CHECK(utf8_complete_end("\xF0\x9F\x98", 3) == 0, "3 bytes of a 4-byte character");
    CHECK(utf8_complete_end("\xF0\x9F\x98\x8A", 4) == 4, "a whole emoji");
    std::printf("%d cases, %d failures\n", cases, failures);
    return failures ? 1 : 0;
}
