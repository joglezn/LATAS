// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import java.text.Normalizer

/**
 * Basic extractive compression for text given to the model (web pages): keeps the sentences that
 * share the most words with the question, in their original order, up to a character budget, and
 * drops repeated sentences. The model reads fewer tokens (the prompt is the slow part on a phone)
 * and what it reads is more on topic. Words are never removed from inside a sentence: with small
 * models that changes the meaning more than it saves.
 */
object TextCompressor {

    private val STOPWORDS = setOf(
        // Spanish
        "a", "al", "algo", "ante", "antes", "aqui", "asi", "aun", "bajo", "bien", "cada", "como", "con", "contra",
        "cual", "cuales", "cuando", "de", "del", "desde", "donde", "dos", "el", "ella", "ellas", "ellos", "en", "entre",
        "era", "es", "esa", "ese", "eso", "esta", "estan", "este", "esto", "fue", "ha", "hace", "han", "hasta", "hay",
        "la", "las", "le", "les", "lo", "los", "mas", "me", "mi", "muy", "ni", "no", "nos", "o", "otra", "otro", "para",
        "pero", "por", "porque", "que", "quien", "se", "segun", "ser", "si", "sin", "sobre", "son", "su", "sus",
        "tambien", "te", "tiene", "todo", "tu", "un", "una", "uno", "unos", "unas", "y", "ya", "yo", "dime", "busca",
        "buscame", "buscar", "ahora", "hoy", "favor", "puedes", "quiero", "saber", "cuanto", "cuanta", "cual",
        // English
        "the", "of", "and", "or", "to", "in", "on", "for", "with", "is", "are", "was", "were", "be", "by", "at", "an",
        "it", "this", "that", "from", "as", "what", "who", "how", "when", "where", "which", "about", "now", "today",
        "please", "tell", "me", "search", "find"
    )

    private val WORD = Regex("[\\p{L}\\p{N}]+")
    private val SENTENCE_END = Regex("(?<=[.!?…])\\s+(?=[\\p{Lu}¿¡\"«(0-9])")
    private val DIGIT = Regex("\\d")
    private val NUMERIC_QUESTION = Regex(
        "precio|cuesta|vale|cotiza|cu[aá]nt|valor|habitantes|poblaci|resultado|marcador|temperatura|grados|fecha|" +
            "price|cost|how much|how many|population|score|stock",
        RegexOption.IGNORE_CASE
    )

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /** Content words of [text], accent-free, cut to 5 letters so "precio"/"precios" match. */
    fun keywords(text: String): Set<String> =
        WORD.findAll(norm(text)).map { it.value }.filter { it.length >= 3 && it !in STOPWORDS }.map { it.take(5) }.toSet()

    private val INVISIBLE = Regex("[\u200B-\u200D\uFEFF\u00AD]")
    private val BREAK = Regex("\\s*\\n+\\s*")

    /** Sentences of [text]: split at line breaks and sentence ends (zero-width spaces removed first). */
    fun sentences(text: String): List<String> =
        BREAK.split(INVISIBLE.replace(text, ""))
            .flatMap { it.split(SENTENCE_END) }
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.length in 25..900 && !it.startsWith("==") }

    /**
     * The sentences of [text] most related to [query], in order, within [maxChars]. Sentences whose
     * normalised form is in [seen] are skipped and the kept ones are added to it, so the same sentence
     * from two sources is given once. With no related sentence the text's first sentences are kept.
     */
    fun compress(text: String, query: String, maxChars: Int, seen: MutableSet<String> = mutableSetOf()): String {
        val all = sentences(text)
        if (all.isEmpty()) return text.take(maxChars)
        val q = keywords(query)
        val numeric = NUMERIC_QUESTION.containsMatchIn(query)
        val words = all.map { keywords(it) }
        // Rare words weigh more (inverse document frequency over the page's sentences): in an
        // article about Madrid every sentence says "Madrid", but few say "habitantes".
        val idf = q.associateWith { w ->
            kotlin.math.ln((all.size + 1.0) / (1.0 + words.count { w in it }))
        }
        val scored = all.mapIndexed { i, s ->
            var score = q.sumOf { w -> if (w in words[i]) idf.getValue(w) else 0.0 }
            if (numeric && DIGIT.containsMatchIn(s)) score += 0.75   // prices, dates, figures
            score -= i * 0.01                                           // earlier sentences first on ties
            Triple(i, s, score)
        }
        val picked = mutableListOf<Pair<Int, String>>()
        var used = 0
        val ranked = if (scored.any { it.third > 0.3 }) scored.filter { it.third > 0.3 }.sortedByDescending { it.third }
            else scored  // nothing matches: the beginning of the page
        for ((i, s, _) in ranked) {
            val key = norm(s).replace(Regex("\\s+"), " ")
            if (key in seen) continue
            if (used + s.length + 1 > maxChars) {
                if (picked.isEmpty()) { picked += i to s.take(maxChars); seen += key }
                continue
            }
            picked += i to s
            seen += key
            used += s.length + 1
        }
        return picked.sortedBy { it.first }.joinToString(" ") { it.second }
    }
}
