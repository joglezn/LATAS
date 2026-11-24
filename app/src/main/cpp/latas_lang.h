// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
#pragma once
// The language of the texts the native code sends back to the app (English by default, Spanish when the phone is
// in Spanish). Kotlin sets it with setLanguageNative() before calling into the engine; lt(en, es) picks the text.
#include <atomic>
#include <string>

inline std::atomic<bool> & latas_es_flag() {
    static std::atomic<bool> es{false};
    return es;
}

inline std::string lt(const std::string & en, const std::string & es) {
    return latas_es_flag().load() ? es : en;
}
