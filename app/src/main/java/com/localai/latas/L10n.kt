// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import java.util.Locale

/**
 * The app speaks English, and Spanish when the phone's language is Spanish. Texts of the screen live in `res/values` (English) and
 * `res/values-es`; the texts the code builds (the bot's replies, dialogs, notifications) go through [tr], which reads the phone's
 * language each time, so a language change takes effect without restarting the service.
 */
object L10n {
    /** True when the phone (or the per-app language of Android 13+) is Spanish. */
    fun isSpanish(): Boolean = Locale.getDefault().language.equals("es", ignoreCase = true)

    /** [en] by default, [es] on a Spanish phone. */
    fun tr(en: String, es: String): String = if (isSpanish()) es else en
}

/** Shorthand used all over the code: `tr("English", "Español")`. */
fun tr(en: String, es: String): String = L10n.tr(en, es)
