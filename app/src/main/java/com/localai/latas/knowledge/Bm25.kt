// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import kotlin.math.ln

/** A piece of a document found for a question. */
data class Hit @JvmOverloads constructor(val docName: String, val page: Int, val text: String, val score: Double, val docId: Long = 0, val chunkId: Long = 0, /** The topic, only when another document has the same name (so a source can be told apart). */ val topic: String = "", /** How clearly the piece matches the question (see [Ranked.coverage]). */ val coverage: Double = 0.0)

/** One indexed piece with its text, for [InMemoryIndex] (tests and small uses). The app's index never holds the text: see [Bm25Index]. */
class SearchChunk(val docId: Long, val docName: String, val topic: String, val page: Int, val text: String, val terms: String, val chunkId: Long = 0)

/** A piece chosen by [Bm25Index.search]: where it is and how good, without its text (which stays in the database until needed). */
class Ranked(val index: Int, val docIdx: Int, val docId: Long, val page: Int, val chunkId: Long, val score: Double, val textLen: Int, /** Share of the question's weight this piece covers (0..1): how clear the match is. */ val coverage: Double = 0.0)

/**
 * BM25 ranking over an inverted index kept in flat int/long arrays, so a large library fits in little RAM (about 3-4 bytes per
 * (term, piece) pair; the text of the pieces is not kept) and a question only walks the lists of its own words.
 *
 * - `postings` holds, term after term, the pieces that contain it as `(piece << 8) | min(count, 255)`; `start[t]..start[t+1]` is the list of term `t`.
 * - `bigrams` is a sorted list of `(hash of "a_b") << 32 | piece` for word pairs, looked up by binary search: a phrase of the question
 *   found as such in a piece is a strong sign (precise indexing writes the pairs).
 * Statistics (document frequency, average length) cover all pieces; [search] may be limited to a topic.
 * No Android in this file, so it can be tested on a PC.
 */
class Bm25Index private constructor(
    private val n: Int,
    private val chunkDoc: IntArray,
    private val chunkPage: IntArray,
    private val chunkIds: LongArray,
    private val textLen: IntArray,
    private val lens: IntArray,
    private val docIds: LongArray,
    private val docNames: Array<String>,
    private val docTopics: Array<String>,
    private val vocab: HashMap<String, Int>,
    private val start: IntArray,
    private val postings: IntArray,
    private val bigrams: LongArray,
    /** Per document: sorted term ids of its first pieces (cover, title, list of models): what the document is about. */
    private val docIdentity: Array<IntArray>
) {
    val size: Int get() = n
    private val avgLen: Double = if (n == 0) 1.0 else lens.average().coerceAtLeast(1.0)

    /** Terms of each document's file name ("manual_bombas.pdf" -> manual, bomba): a name that matches the question says what the document is about. */
    private val nameTerms: Array<Set<String>> = Array(docNames.size) { d ->
        Tokenizer.terms(docNames[d].substringBeforeLast('.').replace('_', ' ').replace('-', ' ')).toSet()
    }

    /**
     * The best [limit] pieces for [question] within [maxChars] of text, empty when nothing matches well. [expansion] is extra text
     * (keywords the model added) that counts less than the question. [synonyms] (from a dictionary) only reorder the pieces the question's own words
     * let in: they never make a piece pass, so they add no off-topic matches. With [topic] non-null only pieces of that topic count. A piece must
     * cover [minCoverage] of the question's weight: low = the documents are used on loose matches, high = only on clear ones.
     */
    @JvmOverloads
    fun search(question: String, limit: Int, maxChars: Int, expansion: String = "", topic: String? = null, minCoverage: Double = Bm25Index.minCoverage, minTerms: Int = Bm25Index.minTerms, synonyms: String = ""): List<Ranked> {
        if (n == 0) return emptyList()
        val qTerms = Tokenizer.terms(question)
        val weight = LinkedHashMap<String, Double>()
        qTerms.forEach { weight[it] = 1.0 }
        Tokenizer.terms(expansion).forEach { weight.putIfAbsent(it, 0.6) }
        if (weight.isEmpty()) return emptyList()
        val original = qTerms.toSet()
        val rankOnly = Tokenizer.terms(synonyms).filter { it !in weight }.distinct()

        class QT(val id: Int, val w: Double, val idf: Double, val orig: Boolean, val rankOnly: Boolean = false)
        // Words of the question that name the document itself (the model of a motorbike, the product): they are on its cover and then
        // hardly ever again, so a piece with the answer does not repeat them. For the pieces of that document they count as found.
        val identityMass = DoubleArray(docIdentity.size)
        val identityCount = IntArray(docIdentity.size)
        val nD = n.toDouble()
        val qts = ArrayList<QT>()
        val idfOf = HashMap<String, Double>()
        var origMass = 0.0
        var extraMass = 0.0
        for ((t, w) in weight) {
            val id = vocab[t]
            val df = if (id == null) 0 else start[id + 1] - start[id]
            val idf = ln(1.0 + (nD - df + 0.5) / (df + 0.5))
            idfOf[t] = idf
            // Words of the question that no piece has weigh in as missing, so a chit-chat question whose one rare word is somewhere does not pass.
            if (t in original) origMass += idf else extraMass += idf
            if (id != null) qts.add(QT(id, w, idf, t in original))
            if (id != null && t in original) for (d in docIdentity.indices) if (java.util.Arrays.binarySearch(docIdentity[d], id) >= 0) { identityMass[d] += idf; identityCount[d]++ }
        }
        for (t in rankOnly) {
            val id = vocab[t] ?: continue
            val df = start[id + 1] - start[id]
            qts.add(QT(id, SYNONYM_WEIGHT, ln(1.0 + (nD - df + 0.5) / (df + 0.5)), false, true))
        }

        val topicOk = topic?.let { tp -> BooleanArray(docTopics.size) { docTopics[it] == tp } }
        val score = DoubleArray(n)
        val origHit = DoubleArray(n)
        val extraHit = DoubleArray(n)
        val origCount = IntArray(n)
        val identityHit = DoubleArray(n)   // of origHit, the part that is a word naming the document
        val identityHitCount = IntArray(n)
        val touched = IntList()
        for (q in qts) {
            for (k in start[q.id] until start[q.id + 1]) {
                val e = postings[k]
                val ci = e ushr 8
                if (topicOk != null && !topicOk[chunkDoc[ci]]) continue
                val f = e and 255
                if (score[ci] == 0.0) touched.add(ci)
                // A word that names the document weighs little in its own pieces: it says which document, not which passage.
                var w = q.w
                if (q.orig) {
                    origHit[ci] += q.idf; origCount[ci]++
                    if (identityCount[chunkDoc[ci]] > 0 && java.util.Arrays.binarySearch(docIdentity[chunkDoc[ci]], q.id) >= 0) { identityHit[ci] += q.idf; identityHitCount[ci]++; w *= IDENTITY_WEIGHT }
                } else if (!q.rankOnly) extraHit[ci] += q.idf
                score[ci] += w * q.idf * (f * (K1 + 1)) / (f + K1 * (1 - B + B * lens[ci] / avgLen))
            }
        }
        if (touched.size == 0) return emptyList()

        // Word pairs of the question found as such (precise indexing).
        val pairBonus = HashMap<Int, Double>()
        for (pair in Tokenizer.bigrams(qTerms).distinct()) {
            val lo = pair.hashCode().toLong() shl 32
            var i = lowerBound(lo)
            while (i < bigrams.size && bigrams[i] <= (lo or 0xFFFFFFFFL)) {
                val ci = (bigrams[i] and 0xFFFFFFFFL).toInt()
                if (score[ci] != 0.0) pairBonus.merge(ci, PAIR_BONUS, Double::plus)
                i++
            }
        }
        val nameBonus = DoubleArray(docNames.size) { d -> original.sumOf { t -> if (t in nameTerms[d]) nameWeight * idfOf.getValue(t) else 0.0 } }

        // A long question (five words or more) needs three of them in one piece: two coincidences are likelier the more words there are.
        val needTerms = if (original.size >= LONG_QUESTION) maxOf(minTerms, longTerms) else minTerms
        val scored = ArrayList<Pair<Int, Double>>(touched.size)
        val covOf = HashMap<Int, Double>()
        for (j in 0 until touched.size) {
            val ci = touched[j]
            // The words that name the document count as found in any of its pieces, but never replace the words about the topic:
            // at least minTerms real words must be in the piece.
            val d = chunkDoc[ci]
            val nameIdf = identityMass[d] - identityHit[ci]
            val nameCount = identityCount[d] - identityHitCount[ci]
            val coverage = maxOf(if (origMass > 0) (origHit[ci] + nameIdf) / origMass else 0.0, if (extraMass > 0) extraHit[ci] / extraMass else 0.0)
            if (coverage < minCoverage) continue
            // With several words in the question, one lone word matching somewhere is not enough (unless the words the model added carry the match).
            if ((origCount[ci] < minOf(minTerms, original.size) || origCount[ci] + nameCount < minOf(needTerms, original.size)) && !(extraMass > 0 && extraHit[ci] / extraMass >= minCoverage)) continue
            // Several different words of the question in one piece beat one word repeated (the words the model added do not count here).
            val mult = if (original.isEmpty()) 1.0 else 0.5 + 0.5 * (origCount[ci] + nameCount) / original.size
            covOf[ci] = coverage
            scored.add(ci to score[ci] * mult + (pairBonus[ci] ?: 0.0) + nameBonus[chunkDoc[ci]])
        }
        if (scored.isEmpty()) return emptyList()
        if (docPrior > 0.0) {
            // A document with several good pieces is more likely what the question is about than one with a single lucky piece.
            val per = HashMap<Int, MutableList<Double>>()
            for ((ci, sc) in scored) per.getOrPut(chunkDoc[ci]) { ArrayList() }.add(sc)
            val agg = per.mapValues { (_, l) -> l.sortedDescending().take(3).sum() }
            for (k in scored.indices) scored[k] = scored[k].first to scored[k].second + docPrior * agg.getValue(chunkDoc[scored[k].first])
        }
        scored.sortByDescending { it.second }
        val best = scored.first().second
        if (best < minScore) return emptyList()

        // Pieces of several documents: no document takes more than half the places while others match too.
        val perDocCap = maxOf(1, (limit + 1) / 2)
        val taken = ArrayList<Pair<Int, Double>>()
        val perDoc = HashMap<Int, Int>()
        var chars = 0
        fun fits(ci: Int) = taken.isEmpty() || chars + textLen[ci] <= maxChars
        for (p in scored) {
            if (taken.size >= limit || p.second < best * RELATIVE_CUT) break
            val d = chunkDoc[p.first]
            if ((perDoc[d] ?: 0) >= perDocCap || !fits(p.first)) continue
            taken.add(p); perDoc.merge(d, 1, Int::plus); chars += textLen[p.first]
        }
        for (p in scored) { // free places go to the best of what is left
            if (taken.size >= limit || p.second < best * RELATIVE_CUT) break
            if (taken.any { it.first == p.first } || !fits(p.first)) continue
            taken.add(p); chars += textLen[p.first]
        }
        taken.sortByDescending { it.second }
        return taken.map { (ci, s) -> Ranked(ci, chunkDoc[ci], docIds[chunkDoc[ci]], chunkPage[ci], chunkIds[ci], s, textLen[ci], covOf[ci] ?: 0.0) }
    }

    /**
     * The hits for [ranked], with the texts the caller loaded ([texts]: piece id -> text). Neighbouring pieces share a short overlap
     * (see Chunker): when both are chosen, the second one drops it, so no token is spent twice.
     */
    fun toHits(ranked: List<Ranked>, texts: Map<Long, String>): List<Hit> {
        val chosen = ranked.map { it.index }.toSet()
        val sameName = docNames.groupingBy { it }.eachCount()
        return ranked.mapNotNull { r ->
            val text = texts[r.chunkId] ?: return@mapNotNull null
            val prev = r.index - 1
            val prevText = if (prev >= 0 && prev in chosen && chunkDoc[prev] == r.docIdx) texts[chunkIds[prev]] else null
            val out = if (prevText == null) text else {
                // The context marker "[chapter › section] " that a piece may start with is not part of the overlap: it stays, the repeated body goes.
                val m = MARKER.find(text)
                val head = m?.value ?: ""
                head + text.drop(head.length).let { body -> body.drop(overlap(prevText.removePrefixMarker(), body)).trimStart() }
            }
            Hit(docNames[r.docIdx], r.page, out, r.score, r.docId, r.chunkId, if ((sameName[docNames[r.docIdx]] ?: 1) > 1) docTopics[r.docIdx] else "", r.coverage)
        }
    }

    private fun String.removePrefixMarker(): String = MARKER.find(this)?.let { drop(it.value.length) } ?: this

    /** Length of the longest tail of [a] (20 to 300 characters) that [b] starts with, or 0. */
    private fun overlap(a: String, b: String): Int {
        var k = minOf(300, a.length, b.length)
        while (k >= 20) {
            if (b.startsWith(a.substring(a.length - k))) return k
            k--
        }
        return 0
    }

    private val byChunkId: HashMap<Long, Int> by lazy { HashMap<Long, Int>(n * 2).also { m -> for (i in 0 until n) m[chunkIds[i]] = i } }

    /** Position of the piece with database id [chunkId] in this index, or -1. */
    fun indexOfChunk(chunkId: Long): Int = byChunkId[chunkId] ?: -1

    /** Whether the piece at [index] may be used with [topic] (null = any). */
    fun inTopic(index: Int, topic: String?): Boolean = topic == null || docTopics[chunkDoc[index]] == topic

    /**
     * Joins the word search ([bm25], best first) with the meaning search ([dense]: piece id and similarity, best first) by reciprocal rank
     * fusion (k = 60), as measured in tools/rag_eval: it finds what either one finds, and a piece both like goes first. Then the best
     * [limit] pieces that fit in [maxChars] are taken. A piece only the meaning search found must already have passed its similarity gate.
     */
    fun fuse(bm25: List<Ranked>, dense: List<Pair<Long, Float>>, limit: Int, maxChars: Int): List<Ranked> {
        val rrf = HashMap<Int, Double>()
        val known = HashMap<Int, Ranked>()
        bm25.forEachIndexed { r, x -> rrf.merge(x.index, 1.0 / (RRF_K + r), Double::plus); known[x.index] = x }
        dense.forEachIndexed { r, (id, _) ->
            val ci = indexOfChunk(id)
            if (ci >= 0) rrf.merge(ci, 1.0 / (RRF_K + r), Double::plus)
        }
        val order = rrf.entries.sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
        val out = ArrayList<Ranked>()
        var chars = 0
        for ((ci, sc) in order) {
            if (out.size >= limit) break
            if (out.isNotEmpty() && chars + textLen[ci] > maxChars) continue
            val b = known[ci]
            out.add(b?.let { Ranked(it.index, it.docIdx, it.docId, it.page, it.chunkId, sc, it.textLen, it.coverage) }
                ?: Ranked(ci, chunkDoc[ci], docIds[chunkDoc[ci]], chunkPage[ci], chunkIds[ci], sc, textLen[ci], 0.0))
            chars += textLen[ci]
        }
        return out
    }

    /** True if some piece has the (already stemmed) [term]. */
    fun hasTerm(term: String): Boolean = vocab.containsKey(term)

    private fun lowerBound(key: Long): Int {
        var lo = 0
        var hi = bigrams.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (bigrams[mid] < key) lo = mid + 1 else hi = mid }
        return lo
    }

    /** Builds the index piece by piece (a database can be read in pages: no need to hold every text at once). */
    class Builder {
        private val docIndex = HashMap<Long, Int>()
        private val docIdList = LongList()
        private val docNameList = ArrayList<String>()
        private val docTopicList = ArrayList<String>()
        private val vocab = HashMap<String, Int>()
        private val chunkDoc = IntList()
        private val identity = ArrayList<java.util.TreeSet<Int>>()
        private val chunksOfDoc = ArrayList<Int>()
        private val chunkPage = IntList()
        private val chunkIds = LongList()
        private val textLen = IntList()
        private val lens = IntList()
        private val pairs = LongList()      // (term << 32) | (piece << 8 | count)
        private val bigrams = LongList()    // (hash << 32) | piece
        private var scratch = IntArray(256)

        fun addDoc(docId: Long, name: String, topic: String) {
            if (docIndex.containsKey(docId)) return
            docIndex[docId] = docIdList.size
            docIdList.add(docId); docNameList.add(name); docTopicList.add(topic)
            identity.add(java.util.TreeSet()); chunksOfDoc.add(0)
        }

        /** [terms]: the tokens of the piece separated by spaces (word pairs are the ones with '_'). */
        fun addChunk(docId: Long, page: Int, chunkId: Long, textLength: Int, terms: String) {
            val d = docIndex[docId] ?: return
            val ci = chunkDoc.size
            require(ci < (1 shl 23)) { "too many pieces" }
            var m = 0
            var len = 0
            var i = 0
            while (i < terms.length) {
                var j = terms.indexOf(' ', i)
                if (j < 0) j = terms.length
                if (j > i) {
                    val tok = terms.substring(i, j)
                    if (tok.indexOf('_') >= 0) {
                        bigrams.add((tok.hashCode().toLong() shl 32) or ci.toLong())
                    } else {
                        val id = vocab.getOrPut(tok) { vocab.size }
                        if (m == scratch.size) scratch = scratch.copyOf(m * 2)
                        scratch[m++] = id
                        if (chunksOfDoc[d] < IDENTITY_PIECES) identity[d].add(id)
                        len++
                    }
                }
                i = j + 1
            }
            java.util.Arrays.sort(scratch, 0, m)
            var k = 0
            while (k < m) {
                var e = k
                while (e < m && scratch[e] == scratch[k]) e++
                pairs.add((scratch[k].toLong() shl 32) or ((ci shl 8) or minOf(e - k, 255)).toLong())
                k = e
            }
            chunksOfDoc[d] = chunksOfDoc[d] + 1
            chunkDoc.add(d); chunkPage.add(page); chunkIds.add(chunkId); textLen.add(textLength); lens.add(len)
        }

        fun build(): Bm25Index {
            val p = pairs.toArray()
            java.util.Arrays.sort(p)
            val v = vocab.size
            val start = IntArray(v + 1)
            val postings = IntArray(p.size)
            for (i in p.indices) {
                start[(p[i] ushr 32).toInt() + 1]++
                postings[i] = (p[i] and 0xFFFFFFFFL).toInt()
            }
            for (t in 0 until v) start[t + 1] += start[t]
            val b = bigrams.toArray()
            java.util.Arrays.sort(b)
            var u = 0
            for (i in b.indices) if (i == 0 || b[i] != b[i - 1]) b[u++] = b[i] // a pair twice in a piece counts once
            return Bm25Index(
                chunkDoc.size, chunkDoc.toArray(), chunkPage.toArray(), chunkIds.toArray(), textLen.toArray(), lens.toArray(),
                docIdList.toArray(), docNameList.toTypedArray(), docTopicList.toTypedArray(), vocab, start, postings, b.copyOf(u),
                Array(identity.size) { identity[it].toIntArray() }
            )
        }
    }

    private class IntList {
        private var a = IntArray(1024)
        var size = 0
            private set
        fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        operator fun get(i: Int) = a[i]
        fun toArray(): IntArray = a.copyOf(size)
    }

    private class LongList {
        private var a = LongArray(1024)
        var size = 0
            private set
        fun add(v: Long) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        fun toArray(): LongArray = a.copyOf(size)
    }

    companion object {
        /** Pieces at the start of a document whose words say what the document is about (cover, title, models it covers). */
        private const val IDENTITY_PIECES = 3
        /** Weight in the score of a question word that names the document (see IDENTITY_PIECES) when the piece is of that document. */
        private const val IDENTITY_WEIGHT = 0.25
        private const val K1 = 1.5
        private const val B = 0.75
        /** Off: the coverage and word-count gates already stop noise, and an absolute score rejected every match in a tiny library (every term is in every piece, so its rarity is ~0). */
        @JvmStatic var minScore = 0.0
        /** Share of the question's weight (by rarity of its words) a piece must contain to count at all. */
        @JvmStatic var minCoverage = 0.35
        /** Coverage needed with "prioritize my documents" on / off (measured on 71 documents with 2 words required: 0.25 keeps 98.4 % of the real questions and lets 5 of 22 chit-chat questions through; 0.60 keeps 97.5 % and lets 1 of 22). */
        const val COVERAGE_PRIORITY = 0.25
        const val COVERAGE_STRICT = 0.60
        /** With /docs the user asks for the documents: a piece with any word of the question and a tenth of its weight is enough. */
        const val COVERAGE_FORCED = 0.10
        /** Weight of a dictionary synonym in the score (the question's own words weigh 1, the model's keywords 0.6). */
        const val SYNONYM_WEIGHT = 0.4
        /** Words of the question that must be in the same piece (fewer if the question has fewer). */
        @JvmStatic var minTerms = 2
        @JvmStatic var longTerms = 3
        const val LONG_QUESTION = 5
        @JvmStatic var nameWeight = 0.5
        @JvmStatic var docPrior = 0.15
        private const val RELATIVE_CUT = 0.45
        private const val RRF_K = 60.0
        private val MARKER = Regex("^\\[[^\\]]{1,200}\\] ")
        private const val PAIR_BONUS = 1.5
    }
}

/** An index plus the texts, all in memory: what the tests (and small uses) need. The app keeps the texts in its database instead. */
class InMemoryIndex(chunks: List<SearchChunk>) {
    private val index: Bm25Index
    fun hasTerm(term: String) = index.hasTerm(term)
    private val texts = HashMap<Long, String>()

    init {
        val b = Bm25Index.Builder()
        chunks.forEach { b.addDoc(it.docId, it.docName, it.topic) }
        chunks.forEachIndexed { i, c ->
            val id = if (c.chunkId > 0) c.chunkId else i + 1L
            texts[id] = c.text
            b.addChunk(c.docId, c.page, id, c.text.length, c.terms)
        }
        index = b.build()
    }

    @JvmOverloads
    fun search(question: String, limit: Int, maxChars: Int, expansion: String = "", topic: String? = null, minCoverage: Double = Bm25Index.minCoverage, minTerms: Int = Bm25Index.minTerms, synonyms: String = ""): List<Hit> {
        val ranked = index.search(question, limit, maxChars, expansion, topic, minCoverage, minTerms, synonyms)
        return index.toHits(ranked, texts)
    }
}
