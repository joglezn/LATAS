// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import kotlin.math.ln

/** A piece of a document found for a question. */
data class Hit(val docName: String, val page: Int, val text: String, val score: Double, val docId: Long = 0, val chunkId: Long = 0)

/** One indexed piece: where it comes from and its tokens (space separated, see [Tokenizer]). No Android here, so it can be tested on a PC. */
class SearchChunk(val docId: Long, val docName: String, val topic: String, val page: Int, val text: String, val terms: String, val chunkId: Long = 0)

/**
 * BM25 ranking over [chunks]. Built once (term counts per piece), searched for every question.
 * Statistics (document frequency, average length) cover all pieces; [search] may be limited to some topic.
 */
class Bm25Index(private val chunks: List<SearchChunk>) {
    private val tfs = ArrayList<Map<String, Int>>(chunks.size)
    private val lens = IntArray(chunks.size)
    private val df = HashMap<String, Int>()
    private val avgLen: Double

    init {
        chunks.forEachIndexed { i, c ->
            val tf = HashMap<String, Int>()
            var len = 0
            for (t in c.terms.split(' ')) {
                if (t.isEmpty()) continue
                tf.merge(t, 1, Int::plus)
                if ('_' !in t) len++ // word pairs are not words
            }
            tf.keys.forEach { df.merge(it, 1, Int::plus) }
            lens[i] = len
            tfs.add(tf)
        }
        avgLen = lens.average().coerceAtLeast(1.0)
    }

    val size: Int get() = chunks.size

    /**
     * The best [limit] pieces for [question] within [maxChars] of text, empty when nothing matches well. [expansion] is
     * extra text (keywords the model added) that counts less than the question. With [topic] non-null only pieces of
     * that topic are considered.
     */
    fun search(question: String, limit: Int, maxChars: Int, expansion: String = "", topic: String? = null): List<Hit> {
        val qTerms = Tokenizer.terms(question)
        val weight = HashMap<String, Double>()
        qTerms.forEach { weight[it] = 1.0 }
        Tokenizer.terms(expansion).forEach { weight.putIfAbsent(it, 0.6) }
        if (weight.isEmpty()) return emptyList()
        val original = qTerms.toSet()
        val pairs = Tokenizer.bigrams(qTerms).distinct()

        val n = chunks.size.toDouble()
        val idf = weight.keys.associateWith { t ->
            val d = df[t] ?: 0
            ln(1.0 + (n - d + 0.5) / (d + 0.5))
        }
        val scored = ArrayList<Pair<Int, Double>>()
        for (i in chunks.indices) {
            if (topic != null && chunks[i].topic != topic) continue
            val tf = tfs[i]
            var score = 0.0
            var matchedOriginal = 0
            var matched = 0
            for ((t, w) in weight) {
                val f = tf[t] ?: continue
                matched++
                if (t in original) matchedOriginal++
                score += w * idf.getValue(t) * (f * (K1 + 1)) / (f + K1 * (1 - B + B * lens[i] / avgLen))
            }
            if (matched == 0) continue
            // Several different words of the question in one piece beat one word repeated (the words the model added do not count here).
            score *= if (original.isEmpty()) 1.0 else 0.5 + 0.5 * matchedOriginal / original.size
            // Pieces indexed in precise mode carry word pairs: a phrase of the question found as such is a strong sign.
            for (b in pairs) if (tf.containsKey(b)) score += PAIR_BONUS
            scored.add(i to score)
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.second }
        val best = scored.first().second
        // Too weak a match is noise: one common word in a huge book.
        if (best < MIN_SCORE) return emptyList()

        // Pieces of several documents: no document takes more than half the places while others match too.
        val perDocCap = maxOf(1, (limit + 1) / 2)
        val taken = ArrayList<Pair<Int, Double>>()
        val perDoc = HashMap<Long, Int>()
        var chars = 0
        fun fits(i: Int) = taken.isEmpty() || chars + chars(i) <= maxChars
        for (p in scored) {
            if (taken.size >= limit || p.second < best * RELATIVE_CUT) break
            val d = chunks[p.first].docId
            if ((perDoc[d] ?: 0) >= perDocCap || !fits(p.first)) continue
            taken.add(p); perDoc.merge(d, 1, Int::plus); chars += chars(p.first)
        }
        for (p in scored) { // free places go to the best of what is left
            if (taken.size >= limit || p.second < best * RELATIVE_CUT) break
            if (taken.any { it.first == p.first } || !fits(p.first)) continue
            taken.add(p); chars += chars(p.first)
        }
        taken.sortByDescending { it.second }
        // Neighbouring pieces share a short overlap (see Chunker): when both are chosen, the second one drops it, so no token is spent twice.
        val chosen = taken.map { it.first }.toSet()
        return taken.map { (i, s) ->
            val c = chunks[i]
            val prev = if (i > 0 && i - 1 in chosen && chunks[i - 1].docId == c.docId) chunks[i - 1] else null
            Hit(c.docName, c.page, if (prev == null) c.text else c.text.drop(overlap(prev.text, c.text)).trimStart(), s, c.docId, c.chunkId)
        }
    }

    /** Length of the longest tail of [a] (20 to 300 characters) that [b] starts with, or 0. */
    private fun overlap(a: String, b: String): Int {
        var k = minOf(300, a.length, b.length)
        while (k >= 20) {
            if (b.startsWith(a.substring(a.length - k))) return k
            k--
        }
        return 0
    }

    private fun chars(i: Int) = chunks[i].text.length

    companion object {
        private const val K1 = 1.5
        private const val B = 0.75
        const val MIN_SCORE = 1.2
        private const val RELATIVE_CUT = 0.45
        private const val PAIR_BONUS = 1.5
    }
}
