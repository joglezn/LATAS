// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.content.Context

/**
 * A small offline dictionary of synonyms (English WordNet and the Spanish wordnet of the Multilingual Central Repository, see NOTICE).
 * Looked up by word stem, so "válvulas" finds the synonyms of "válvula". It is applied to the question, never to the documents: nothing
 * is added to the index and importing is not slower.
 */
class Synonyms private constructor(private val sets: List<Array<String>>) {
    /** Stem of a word -> the sets (indexes into [sets]) that have a word with that stem. */
    private val bySet = HashMap<String, MutableList<Int>>()

    init {
        sets.forEachIndexed { i, words ->
            for (w in words) { val s = Tokenizer.terms(w).firstOrNull() ?: continue; val l = bySet.getOrPut(s) { ArrayList(2) }; if (l.lastOrNull() != i) l.add(i) }
        }
    }

    /**
     * Synonyms of the words of [question], as text to give the search; empty if none. A synonym only helps if some document uses it, so with
     * [known] (does the index have this stem?) the dictionary is searched deeper for words the documents really contain, at most [perWord] per word.
     */
    fun expand(question: String, perWord: Int = PER_WORD, known: ((String) -> Boolean)? = null): String {
        val out = LinkedHashSet<String>()
        for (t in Tokenizer.terms(question).distinct()) {
            var n = 0
            var seen = 0
            for (i in bySet[t].orEmpty()) for (w in sets[i]) {
                if (n >= perWord || seen >= MAX_SCAN) break
                seen++
                val s = Tokenizer.terms(w).firstOrNull() ?: continue
                if (s == t) continue
                if (known != null && !known(s)) continue
                if (out.add(w)) n++
            }
        }
        return out.joinToString(" ")
    }

    companion object {
        const val PER_WORD = 5
        private const val MAX_SCAN = 200
        private val FILES = listOf("knowledge/synonyms_es.txt", "knowledge/synonyms_en.txt")
        @Volatile private var cached: Synonyms? = null

        /** Builds the dictionary from lines of words (one set per line). */
        fun of(lines: List<String>) = Synonyms(lines.map { it.split(' ').toTypedArray() }.filter { it.size >= 2 })

        /** Loaded from the app's assets the first time it is needed (about a second), then kept. */
        fun load(context: Context): Synonyms = cached ?: synchronized(this) {
            cached ?: of(FILES.flatMap { f -> context.applicationContext.assets.open(f).bufferedReader().useLines { it.toList() } }).also { cached = it }
        }
    }
}
