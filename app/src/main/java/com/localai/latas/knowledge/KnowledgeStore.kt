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
import java.io.File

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

    /** Index with smaller pieces and word pairs (slower to add, finds the exact passage better; on by default). Applies to files added from now on. */
    var preciseIndex: Boolean
        get() = prefs.getBoolean(PREF_PRECISE, true)
        set(v) { prefs.edit().putBoolean(PREF_PRECISE, v).apply() }

    /** Before searching, the model rewrites the question as keywords, synonyms and translations (a few seconds more per question). */
    var thorough: Boolean
        get() = prefs.getBoolean(PREF_THOROUGH, false)
        set(v) { prefs.edit().putBoolean(PREF_THOROUGH, v).apply() }

    /**
     * Prioritize the offline content: the documents are used even when they match the question loosely (a lower coverage is enough).
     * Off, only a clear match brings them in, so questions about other things are answered without spending prompt time on them.
     */
    var prioritize: Boolean
        get() = prefs.getBoolean(PREF_PRIORITY, true)
        set(v) { prefs.edit().putBoolean(PREF_PRIORITY, v).apply() }

    /** Dictionary synonyms of the question's words help to order the results (a rewording of the same thing is found; nothing extra is let in). Off by default. */
    var synonyms: Boolean
        get() = prefs.getBoolean(PREF_SYNONYMS, false)
        set(v) { prefs.edit().putBoolean(PREF_SYNONYMS, v).apply() }

    /** A question that asks to reason (why, explain, compare…) gets the Deep amount of text, whatever depth is chosen; off by default (slower: ~+1300 prompt tokens). */
    var reasonDeeper: Boolean
        get() = prefs.getBoolean(PREF_REASON, false)
        set(v) { prefs.edit().putBoolean(PREF_REASON, v).apply() }

    /** Topic the answers come from ("" = every document). */
    var activeTopic: String
        get() = prefs.getString(PREF_TOPIC, "").orEmpty()
        set(v) { prefs.edit().putString(PREF_TOPIC, v).apply() }

    /** Topics in use, sorted. */
    suspend fun topics(): List<String> = dao.docs().map { it.topic }.filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() }

    suspend fun setTopic(docId: Long, topic: String) {
        dao.setTopic(docId, topic.trim())
        // A topic that no document has any more cannot stay selected.
        if (activeTopic.isNotEmpty() && activeTopic !in topics()) activeTopic = ""
        invalidate()
    }

    fun currentDepth(): Depth = Depth.of(depth)

    /** The depth for [question]: the chosen one, or Deep when it asks to reason and [reasonDeeper] is on. */
    fun depthFor(question: String): Depth = if (reasonDeeper && QuestionType.needsReasoning(question)) maxOf(currentDepth(), Depth.DEEP) else currentDepth()

    suspend fun documents(): List<KnowledgeDocEntity> = dao.docs()

    /**
     * Reads, cuts and indexes [uri]. [onProgress] gets a short status line. Returns the stored document, or throws
     * [DocumentReader.ReadError] with a message that is fit to show.
     */
    suspend fun import(uri: Uri, topic: String = "", onProgress: (String) -> Unit = {}): KnowledgeDocEntity = withContext(Dispatchers.IO) {
        val read = DocumentReader.read(context, uri) { done, total ->
            onProgress(tr("Reading page $done of $total…", "Leyendo página $done de $total…"))
        }
        onProgress(tr("Tokenizing…", "Tokenizando…"))
        mutex.withLock { ensureTokenizer() }
        val precise = preciseIndex
        val pieces = Chunker.chunk(read.pages, precise)
        if (pieces.isEmpty()) { read.copy.delete(); throw DocumentReader.ReadError(
            tr("No text found. A scanned PDF (pictures of pages) has none: it needs OCR first.",
                "No se encontró texto. Un PDF escaneado (fotos de páginas) no tiene: hace falta pasarlo antes por OCR.")
        ) }
        val chars = pieces.sumOf { it.text.length.toLong() }
        var doc = KnowledgeDocEntity(name = read.name, pages = read.pages.size, chunks = pieces.size, chars = chars, addedAt = System.currentTimeMillis(), topic = topic.trim())
        val replaced = ArrayList<Long>()
        database.withTransaction {
            // Adding the same file again to the same topic replaces it; the same name in another topic is another document.
            dao.docs().filter { it.name == read.name && it.topic == doc.topic }.forEach { dao.deleteChunks(it.id); dao.deleteDoc(it.id); replaced.add(it.id) }
            val id = dao.insertDoc(doc)
            doc = doc.copy(id = id)
            pieces.chunked(200).forEach { group ->
                dao.insertChunks(group.map { KnowledgeChunkEntity(docId = id, page = it.page, text = it.text, terms = Tokenizer.terms(it.text).let { t -> if (precise) t + Tokenizer.bigrams(t) else t }.joinToString(" ")) })
            }
        }
        // Files are touched only once the database has the document, so a failure leaves nothing behind. The original is kept
        // (private to the app) so a source can be opened at its page; without it the viewer still shows the passage.
        replaced.forEach { fileOf(it)?.delete() }
        try {
            originalsDir().mkdirs()
            read.copy.copyTo(File(originalsDir(), "${doc.id}." + if (read.isPdf) "pdf" else "txt"), overwrite = true)
        } catch (_: Exception) { }
        read.copy.delete()
        invalidate()
        doc
    }

    /** Folder of the original files (`filesDir/knowledge/<id>.pdf|txt`). */
    fun originalsDir(): File = File(context.applicationContext.filesDir, "knowledge")

    /** The stored original of document [docId], or null if there is none. */
    fun fileOf(docId: Long): File? = listOf("pdf", "txt").map { File(originalsDir(), "$docId.$it") }.firstOrNull { it.exists() }

    /** A found piece and its document, for the viewer; null if it was removed. */
    suspend fun chunk(chunkId: Long): Pair<KnowledgeChunkEntity, KnowledgeDocEntity>? {
        val c = dao.chunk(chunkId) ?: return null
        val d = dao.doc(c.docId) ?: return null
        return c to d
    }

    suspend fun delete(docId: Long) {
        database.withTransaction { dao.deleteChunks(docId); dao.deleteDoc(docId) }
        fileOf(docId)?.delete()
        if (activeTopic.isNotEmpty() && activeTopic !in topics()) activeTopic = ""
        invalidate()
    }

    suspend fun clear() {
        originalsDir().listFiles()?.forEach { it.delete() }
        database.withTransaction { dao.deleteAllChunks(); dao.deleteAllDocs() }
        activeTopic = ""
        invalidate()
    }

    /** True when there is something to search. */
    suspend fun hasDocuments(): Boolean = enabled && dao.countChunks() > 0

    /** True when any document is stored, whatever the switch says. */
    suspend fun hasAnyDocuments(): Boolean = dao.countChunks() > 0

    /**
     * The best [limit] pieces for [question], within [maxChars] of text in all, from the active topic (or from every
     * document); empty when nothing matches well, so a question about something else gets no documents at all. With [force] (the /docs
     * command) the switch "Answer using my documents" is ignored and a loose match is enough.
     */
    suspend fun search(question: String, limit: Int = 4, maxChars: Int = 3200, expansion: String = "", force: Boolean = false): List<Hit> {
        if (!enabled && !force) return emptyList()
        val idx = index() ?: return emptyList()
        val topic = activeTopic.ifEmpty { null }
        val ranked = withContext(Dispatchers.Default) {
            val syn = if (synonyms) try { Synonyms.load(context).expand(question) } catch (_: Exception) { "" } else ""
            idx.search(question, limit, maxChars, expansion, topic, if (force) Bm25Index.COVERAGE_FORCED else if (prioritize) Bm25Index.COVERAGE_PRIORITY else Bm25Index.COVERAGE_STRICT, if (force) 1 else Bm25Index.minTerms, syn)
        }
        if (ranked.isEmpty()) return emptyList()
        val chosen = ranked
        // Only the pieces chosen are read from the database; a neighbour that was chosen too lets the overlap be trimmed.
        val texts = dao.texts(chosen.map { it.chunkId }).associate { it.id to it.text }
        return idx.toHits(chosen, texts)
    }

    // ---- in-memory index (no texts), rebuilt after any change ------------------------------------------------------

    /**
     * The stored tokens must come from the same tokenizer as the questions. If the tokenizer changed since they were written (an
     * update of the app), they are rewritten from the stored text, once; pieces that had word pairs keep them.
     */
    private suspend fun ensureTokenizer() {
        if (prefs.getInt(PREF_TOKENIZER, 0) == Tokenizer.VERSION) return
        var after = 0L
        while (true) {
            val page = dao.rawPage(after, 500)
            if (page.isEmpty()) break
            database.withTransaction {
                for (c in page) {
                    val t = Tokenizer.terms(c.text)
                    dao.setTerms(c.id, (if (c.terms.contains('_')) t + Tokenizer.bigrams(t) else t).joinToString(" "))
                }
            }
            after = page.last().id
        }
        prefs.edit().putInt(PREF_TOKENIZER, Tokenizer.VERSION).apply()
        invalidate()
    }

    private suspend fun index(): Bm25Index? = withContext(Dispatchers.Default) {
        mutex.withLock {
            ensureTokenizer()
            val cached = cache
            if (cached != null && cachedVersion == version) return@withLock cached
            val docs = dao.docs()
            removeOrphans(docs.map { it.id }.toSet())
            val builder = Bm25Index.Builder()
            docs.forEach { builder.addDoc(it.id, it.name, it.topic) }
            // Read in pages, so the whole library is never in memory as text at once.
            var after = 0L
            while (true) {
                val page = dao.termsPage(after, 1000)
                if (page.isEmpty()) break
                page.forEach { builder.addChunk(it.docId, it.page, it.id, it.textLen, it.terms) }
                after = page.last().id
            }
            val built = builder.build().takeIf { it.size > 0 }
            cache = built
            cachedVersion = version
            built
        }
    }

    /** Originals whose document is gone (a crash between the two steps, an old version) are deleted. */
    private fun removeOrphans(ids: Set<Long>) {
        originalsDir().listFiles()?.forEach { f -> val id = f.nameWithoutExtension.toLongOrNull(); if (id == null || id !in ids) f.delete() }
    }

    private fun invalidate() { version++ }

    companion object {
        const val PREF_ENABLED = "KNOWLEDGE_ENABLED"
        const val PREF_TOKENIZER = "KNOWLEDGE_TOKENIZER_VERSION"
        const val PREF_PRIORITY = "KNOWLEDGE_PRIORITY"
        const val PREF_TOPIC = "KNOWLEDGE_TOPIC"
        const val PREF_DEPTH = "KNOWLEDGE_DEPTH"
        const val PREF_PRECISE = "KNOWLEDGE_PRECISE"
        const val PREF_THOROUGH = "KNOWLEDGE_THOROUGH"
        const val PREF_SYNONYMS = "KNOWLEDGE_SYNONYMS"
        const val PREF_REASON = "KNOWLEDGE_REASON_DEEPER"

        // The service and the screen each hold a store: they share the index and its version.
        private val mutex = Mutex()
        @Volatile private var version = 0L
        @Volatile private var cachedVersion = -1L
        @Volatile private var cache: Bm25Index? = null
    }
}
