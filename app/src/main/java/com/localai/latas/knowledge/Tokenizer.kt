// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import java.text.Normalizer

/**
 * Turns text into search terms: lower case, no accents, split on anything that is not a letter or
 * digit, without the most common Spanish and English words, with a light stemmer (plurals, a few
 * suffixes) so "casas" finds "casa" and "prices" finds "price". Runs on the phone, no model needed.
 */
object Tokenizer {
    private val accents = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val splitter = Regex("[^a-z0-9]+")

    private val stop: Set<String> = (
        // Spanish
        "de la que el en y a los se del las un por con no una su para es al lo como mas pero sus le ya o fue este ha si porque esta son entre esta cuando muy sin sobre " +
        "tambien me hasta hay donde quien desde todo nos durante todos uno les ni contra otros ese eso ante ellos e esto mi antes algunos que unos yo otro otras otra el " +
        "tanto esa estos mucho quienes nada muchos cual poco ella estar estas algunas algo nosotros mis tu te ti tus ellas cual cuales como cuanto cuanta cuantos " +
        "ser fue era eran sido tiene tienen tener hacer hace hacen puede pueden dime dice dicen segun documento " +
        // English
        "the of and to in is it that for on with as was are be by this at from or an but not have has had were been their which will would can could there what when " +
        "who how why about into than then them they you your we our his her its if so do does did done also more most such only other some any these those i me my " +
        "tell says say according document"
        ).split(' ').filter { it.isNotEmpty() }.toSet()

    /** Terms of [text], in order, repeated when repeated (frequency matters for ranking). */
    fun terms(text: String): List<String> {
        val flat = accents.replace(Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD), "")
        val out = ArrayList<String>()
        for (raw in splitter.split(flat)) {
            if (raw.length < 2 || raw in stop) continue
            out.add(stem(raw))
        }
        return out
    }

    /** Pairs of consecutive terms ("valvula_presion"): a phrase matches better than its words apart. '_' never appears in a term. */
    fun bigrams(terms: List<String>): List<String> = terms.zipWithNext { a, b -> a + "_" + b }

    /** Longest stem kept: words are cut to this many letters so conjugations and derivations (revisar, revisarse, revisión) meet. */
    @JvmStatic var maxStem = 8

    /** Bump when [terms] changes: the stored index is then rebuilt from the stored text (see KnowledgeStore). */
    const val VERSION = 3

    /** Strips verb endings and -ion nouns too (revisar / revisarse / revisión, erosión / erosionar, lubricación / lubricar). */
    @JvmStatic var deepStem = true

    private fun stem(w: String): String {
        var x = stem0(w)
        if (deepStem && !x[0].isDigit()) x = deep(x)
        if (x.length > 4 && x.endsWith('e')) x = x.dropLast(1) // price/prices/pricing -> pric
        if (x.length > maxStem && !x[0].isDigit()) x = x.take(maxStem)
        return x
    }

    /** Each cut keeps at least 4 letters, so short words are not ground down to a syllable. */
    private fun deep(w: String): String {
        var x = w
        if (x.length > 6 && (x.endsWith("arse") || x.endsWith("erse") || x.endsWith("irse"))) x = x.dropLast(2)       // revisarse -> revisar
        if (x.length > 5 && (x.endsWith("ar") || x.endsWith("er") || x.endsWith("ir"))) x = x.dropLast(2)           // revisar -> revis
        if (x.length > 8 && x.endsWith("acion")) x = x.dropLast(5)                                                  // lubricacion -> lubric
        else if (x.length > 6 && x.endsWith("ion")) x = x.dropLast(3)                                               // revision -> revis
        return x
    }

    private fun stem0(w: String): String {
        if (w.length <= 4 || w[0].isDigit()) return w
        return when {
            w.endsWith("ies") -> w.dropLast(3) + "y"
            w.endsWith("ciones") -> w.dropLast(6) + "cion"
            w.endsWith("iones") -> w.dropLast(5) + "ion"
            w.endsWith("ing") && w.length > 6 -> w.dropLast(3)
            w.endsWith("ed") && w.length > 5 -> w.dropLast(2)
            // Spanish plurals of words ending in a consonant: ciudades, motores, ladrones, luces stay as they are.
            w.endsWith("es") && w.length > 5 && w[w.length - 3] in "drnz" -> w.dropLast(2)
            w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }
    }
}
