// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.localai.latas.db.AppDatabase
import com.localai.latas.db.KnowledgeChunkEntity
import com.localai.latas.db.KnowledgeDocEntity
import com.localai.latas.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.ln

/** A piece of a document found for a question. */
data class Hit(val docName: String, val page: Int, val text: String, val score: Double)

/**
 * Offline knowledge: PDFs (and text files) the user adds are read, cut into pieces, tokenized and kept in the
 * app's database. For every question the pieces that best match it (BM25 over the tokens) are found and
 * given to the model with the question, so it answers from the documents. No embedding model, no network:
 * the search is instant and costs no RAM beyond the index.
 */
/**
 * Speed against knowledge. On the phone every prompt token costs time (reading ~1300 tokens took 94 s on the CPU),
 * so the text given with a question is capped. [chars] is the cap, [pieces] the most pieces; the real cap is also
 * limited to a share of the model's context window ([maxFor]), so history and answer keep their room.
 */
enum class Depth(val pieces: Int, val chars: Int) {
    FAST(2, 1200),      // ~350 tokens extra: a quick fact
    BALANCED(3, 2400),  // ~700 tokens
    DEEP(5, 4500);      // ~1300 tokens: only with a large context window

    /** Characters allowed with a context of [contextTokens]: at most ~25 % of it (3.5 characters per token). */
    fun maxFor(contextTokens: Int): Int = minOf(chars, (contextTokens * 0.25 * 3.5).toInt())
    /** Rough extra prompt tokens. */
    fun approxTokens(contextTokens: Int): Int = maxFor(contextTokens) * 2 / 7

    companion object { fun of(i: Int) = entries[i.coerceIn(0, 2)] }
}

class KnowledgeStore(private val context: Context, db: AppDatabase) {
    private val dao = db.knowledgeDao()
    private val database = db
    private val prefs = context.applicationContext.getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)

    /** Whether the documents are used when answering. */
    var enabled: Boolean
        get() = prefs.getBoolean(PREF_ENABLED, true)
        set(v) { prefs.edit().putBoolean(PREF_ENABLED, v).apply() }

    /** How much text goes to the model with each question: 0 fast, 1 balanced, 2 deep (see [Depth]). */
    var depth: Int
        get() = prefs.getInt(PREF_DEPTH, 1).coerceIn(0, 2)
        set(v) { prefs.edit().putInt(PREF_DEPTH, v.coerceIn(0, 2)).apply() }

    fun currentDepth(): Depth = Depth.of(depth)

    suspend fun documents(): List<KnowledgeDocEntity> = dao.docs()

    /**
     * Reads, cuts and indexes [uri]. [onProgress] gets a short status line. Returns the stored document, or throws
     * [DocumentReader.ReadError] with a message that is fit to show.
     */
    suspend fun import(uri: Uri, onProgress: (String) -> Unit = {}): KnowledgeDocEntity = withContext(Dispatchers.IO) {
        val read = DocumentReader.read(context, uri) { done, total ->
            onProgress(tr("Reading page $done of $total…", "Leyendo página $done de $total…"))
        }
        onProgress(tr("Tokenizing…", "Tokenizando…"))
        val pieces = Chunker.chunk(read.pages)
        if (pieces.isEmpty()) throw DocumentReader.ReadError(
            tr("No text found. A scanned PDF (pictures of pages) has none: it needs OCR first.",
                "No se encontró texto. Un PDF escaneado (fotos de páginas) no tiene: hace falta pasarlo antes por OCR.")
        )
        val chars = pieces.sumOf { it.text.length.toLong() }
        var doc = KnowledgeDocEntity(name = read.name, pages = read.pages.size, chunks = pieces.size, chars = chars, addedAt = System.currentTimeMillis())
        database.withTransaction {
            // Adding the same file again replaces it.
            dao.docs().filter { it.name == read.name }.forEach { dao.deleteChunks(it.id); dao.deleteDoc(it.id) }
            val id = dao.insertDoc(doc)
            doc = doc.copy(id = id)
            pieces.chunked(200).forEach { group ->
                dao.insertChunks(group.map { KnowledgeChunkEntity(docId = id, page = it.page, text = it.text, terms = Tokenizer.terms(it.text).joinToString(" ")) })
            }
        }
        invalidate()
        doc
    }

    suspend fun delete(docId: Long) {
        database.withTransaction { dao.deleteChunks(docId); dao.deleteDoc(docId) }
        invalidate()
    }

    suspend fun clear() {
        database.withTransaction { dao.deleteAllChunks(); dao.deleteAllDocs() }
        invalidate()
    }

    /** True when there is something to search. */
    suspend fun hasDocuments(): Boolean = enabled && dao.countChunks() > 0

    /**
     * The best [limit] pieces for [question], within [maxChars] of text in all; empty when nothing matches well
     * (a question about something else must get no documents at all).
     */
    suspend fun search(question: String, limit: Int = 4, maxChars: Int = 3200): List<Hit> {
        if (!enabled) return emptyList()
        val q = Tokenizer.terms(question).distinct()
        if (q.isEmpty()) return emptyList()
        val idx = index() ?: return emptyList()

        val n = idx.chunks.size.toDouble()
        val idf = q.associateWith { t ->
            val df = idx.df[t] ?: 0
            ln(1.0 + (n - df + 0.5) / (df + 0.5))
        }
        val scored = ArrayList<Pair<Int, Double>>()
        for ((i, tf) in idx.tfs.withIndex()) {
            var score = 0.0
            var matched = 0
            val len = idx.lens[i]
            for (t in q) {
                val f = tf[t] ?: continue
                matched++
                score += idf.getValue(t) * (f * (K1 + 1)) / (f + K1 * (1 - B + B * len / idx.avgLen))
            }
            if (matched == 0) continue
            // Several different question words in one piece beat one word repeated.
            score *= 0.5 + 0.5 * matched / q.size
            scored.add(i to score)
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.second }
        val best = scored.first().second
        // Too weak a match is noise: one common word in a huge book.
        if (best < MIN_SCORE) return emptyList()

        val hits = ArrayList<Hit>()
        var chars = 0
        for ((i, s) in scored) {
            if (hits.size >= limit || s < best * 0.45) break
            val c = idx.chunks[i]
            if (hits.isNotEmpty() && chars + c.text.length > maxChars) continue
            hits.add(Hit(idx.docNames[c.docId] ?: "?", c.page, c.text, s))
            chars += c.text.length
        }
        return hits
    }

    // ---- in-memory index, rebuilt after any change -----------------------------------------------------------------

    private class Index(
        val chunks: List<KnowledgeChunkEntity>,
        val tfs: List<Map<String, Int>>,
        val lens: IntArray,
        val df: Map<String, Int>,
        val avgLen: Double,
        val docNames: Map<Long, String>
    )

    private suspend fun index(): Index? = withContext(Dispatchers.Default) {
        mutex.withLock {
            val cached = cache
            if (cached != null && cachedVersion == version) return@withLock cached
            val chunks = dao.allChunks()
            if (chunks.isEmpty()) { cache = null; cachedVersion = version; return@withLock null }
            val tfs = ArrayList<Map<String, Int>>(chunks.size)
            val df = HashMap<String, Int>()
            val lens = IntArray(chunks.size)
            chunks.forEachIndexed { i, c ->
                val tf = HashMap<String, Int>()
                var len = 0
                for (t in c.terms.split(' ')) { if (t.isEmpty()) continue; tf.merge(t, 1, Int::plus); len++ }
                tf.keys.forEach { df.merge(it, 1, Int::plus) }
                lens[i] = len
                tfs.add(tf)
            }
            val built = Index(chunks, tfs, lens, df, lens.average().coerceAtLeast(1.0), dao.docs().associate { it.id to it.name })
            cache = built
            cachedVersion = version
            built
        }
    }

    private fun invalidate() { version++ }

    companion object {
        const val PREF_ENABLED = "KNOWLEDGE_ENABLED"
        const val PREF_DEPTH = "KNOWLEDGE_DEPTH"
        private const val K1 = 1.5
        private const val B = 0.75
        private const val MIN_SCORE = 1.2

        // The service and the screen each hold a store: they share the index and its version.
        private val mutex = Mutex()
        @Volatile private var version = 0L
        @Volatile private var cachedVersion = -1L
        @Volatile private var cache: Index? = null
    }
}
