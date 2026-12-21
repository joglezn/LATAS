// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.memory

import com.localai.latas.tr
import androidx.room.withTransaction
import com.localai.latas.db.AppDatabase
import com.localai.latas.db.MessageEntity
import com.localai.latas.db.SessionEntity
import com.localai.latas.knowledge.Hit
import com.localai.latas.knowledge.KnowledgeStore
import com.localai.latas.llama.LlamaApiClient
import org.json.JSONArray
import org.json.JSONObject

/** One question and its answer, kept in RAM until it is written to memory. */
data class PendingTurn(
    val sessionId: String,
    val userText: String,
    val reply: String,
    /** [AdvancedMemoryManager.wipeEpoch] when the turn started; a wipe since then discards it. */
    val epoch: Long
)

/**
 * Conversation memory: a rolling summary plus the most recent messages, per session.
 *
 * Order of a turn: the prompt is built from memory (read-only), the reply is generated and
 * sent, and only then is memory updated: the summary first (when the history has grown and
 * nothing else is waiting), then the turn, both in one transaction. A failed or cancelled
 * reply is never stored, and a half-written turn cannot exist.
 */
class AdvancedMemoryManager(
    private val db: AppDatabase,
    private val llamaClient: LlamaApiClient,
    /** Offline documents the user added; null = none. */
    private val knowledge: KnowledgeStore? = null
) {
    private val chatDao = db.chatDao()

    /**
     * Builds the prompt for [userPrompt] from memory without writing anything. With [useKnowledge], the pieces of the
     * user's offline documents that match [userPrompt] go in front of the question (this turn only: the memory keeps
     * the plain question, see [newTurn]).
     */
    suspend fun buildPayload(sessionId: String, userPrompt: String, useKnowledge: Boolean = true, force: Boolean = false, expandQuery: Boolean = false): JSONArray {
        val summary = chatDao.getSession(sessionId)?.summary.orEmpty()
        val recent = recentWithinBudget(chatDao.getMessages(sessionId))

        val payload = JSONArray()
        val systemPrompt = buildString {
            append(tr("You are LATAS, a precise and helpful local AI assistant.", "Eres LATAS, un asistente de IA local preciso y útil."))
            append(com.localai.latas.bot.ContentGuard.safetyClause())
            if (summary.isNotBlank()) append(tr("\nSummary of the earlier context: $summary", "\nResumen de contexto previo: $summary"))
        }
        payload.put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (msg in recent) {
            payload.put(JSONObject().put("role", msg.role).put("content", clip(msg.content, MAX_PROMPT_MESSAGE_CHARS)))
        }
        val hits = if (useKnowledge || force) findKnowledge(userPrompt, force, expandQuery = expandQuery) else emptyList()
        lastHits = hits
        payload.put(JSONObject().put("role", "user").put("content", if (hits.isEmpty()) userPrompt else withKnowledge(userPrompt, hits, force)))
        return payload
    }

    /** The pieces given to the model for the prompt built last; [takeSources] hands them over once. */
    @Volatile private var lastHits: List<Hit> = emptyList()

    /** The documents the last answer drew on, as the line list for the end of the reply ("" if none). Forgets them. */
    /** True when the prompt built last carries pieces of the documents. */
    fun hasSources(): Boolean = lastHits.isNotEmpty()

    /** The text of the pieces of the last prompt, numbered like the model saw them, for the high-effort second pass ("" if none). Does not forget them. */
    fun sourcesText(): String = lastHits.mapIndexed { i, h -> "[${i + 1}] ${h.docName} p.${h.page}\n${h.text.trim()}" }.joinToString("\n\n")

    fun takeSources(reply: String = ""): String {
        val hits = lastHits
        lastHits = emptyList()
        return com.localai.latas.knowledge.SourceFooter.build(hits, reply)
    }

    /** The store of offline documents, if any. */
    val knowledgeStore: KnowledgeStore? get() = knowledge

    /** Pieces of the offline documents that answer [question]; empty with no documents, with the switch off, or no match. */
    /** [noModel]: the model is not used at all (no expansion of the question), and the pieces are cut only by the depth, not by the context window. */
    suspend fun findKnowledge(question: String, force: Boolean = false, noModel: Boolean = false, expandQuery: Boolean = false): List<Hit> {
        val store = knowledge ?: return emptyList()
        return try {
            // The depth the user chose, capped by the context window: the history and the answer need room, and every token costs time.
            val d = if (noModel) store.currentDepth() else store.depthFor(question)
            store.search(question, limit = d.pieces, maxChars = if (noModel) d.chars else d.maxFor(contextTokens), expansion = if (!noModel && (store.thorough || expandQuery) && (force && store.hasAnyDocuments() || store.hasDocuments())) expand(question) else "", force = force)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Also errors of a class initializer: a broken search must not take the answer down with it.
            android.util.Log.w("LATAS_AGENT", "Búsqueda en documentos fallida: ${e.javaClass.simpleName} ${e.message} / ${e.cause}", e)
            emptyList()
        }.also { if (it.isNotEmpty()) android.util.Log.i("LATAS_AGENT", "Documentos: ${it.size} fragmentos (${it.joinToString { h -> "${h.docName} p.${h.page}" }})") }
    }

    @Volatile private var lastExpansion: Pair<String, String>? = null

    /**
     * Thorough search: the model lists keywords, synonyms and translations of [question], so a document that says
     * "pressure valve" is found by "válvula de presión". Short (about 40 tokens); kept for the same question, since
     * the engine asks twice per turn.
     */
    private suspend fun expand(question: String): String {
        lastExpansion?.let { if (it.first == question) return it.second }
        val req = JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                "List 10 search keywords for finding the answer to the user's question in a technical document: the key terms, synonyms, " +
                    "and their translations into English and Spanish. Reply only with the words separated by commas."))
            .put(JSONObject().put("role", "user").put("content", clip(question, 400)))
        val words = try {
            llamaClient.generateChatCompletion(req, maxTokens = 48, temperature = 0f).trim().take(300)
        } catch (_: Throwable) {
            ""
        }
        val out = if (isStorableReply(words)) words else ""
        lastExpansion = question to out
        android.util.Log.i("LATAS_AGENT", "Búsqueda minuciosa: «${out.take(80)}»")
        return out
    }

    private fun withKnowledge(question: String, hits: List<Hit>, only: Boolean = false): String = buildString {
        append(tr("Excerpts from the user's own documents (their offline knowledge):\n", "Fragmentos de los documentos del usuario (su conocimiento sin conexión):\n"))
        hits.forEachIndexed { i, h ->
            append("[").append(i + 1).append("] ").append(h.docName).append(", ").append(tr("page ", "pág. ")).append(h.page).append(":\n")
            append(h.text).append("\n\n")
        }
        if (only) append(tr("Answer the question below ONLY from these excerpts, and mention the document and page. " +
            "If they do not contain the answer, say that the documents do not say it; do not make it up.\n\nQuestion: ",
            "Responde a la pregunta de abajo SOLO con estos fragmentos, y menciona el documento y la página. " +
            "Si no contienen la respuesta, di que los documentos no lo dicen; no te lo inventes.\n\nPregunta: "))
        else append(tr("Answer the question below using these excerpts when they are relevant, and mention the document and page. " +
            "If they do not contain the answer to the question (an excerpt about a different thing than the question asks does not answer it), " +
            "reply with ONLY the exact text $NOT_IN_DOCUMENTS and nothing else. Never state a number, value or specification (pressures, torques, capacities, dates, prices) that is not written in the excerpts.\n\nQuestion: ",
            "Responde a la pregunta de abajo usando estos fragmentos cuando sean relevantes, y menciona el documento y la página. " +
            "Si no contienen la respuesta a la pregunta (un fragmento que trata de otra cosa distinta de la que se pregunta no la responde), " +
            "responde SOLO con el texto exacto $NOT_IN_DOCUMENTS y nada más. Nunca des un número, valor o especificación (presiones, pares de apriete, capacidades, fechas, precios) que no esté escrito en los fragmentos.\n\nPregunta: "))
        append(question)
    }

    /** Starts a turn; pass the result to [commitTurn] once the reply has been sent. */
    fun newTurn(sessionId: String, userText: String, reply: String) =
        PendingTurn(sessionId, userText, reply, wipeEpoch)

    /**
     * Writes a finished turn to memory. With [summarize], and once the history has grown
     * past [compactThreshold], the oldest messages are first folded into the summary.
     * Returns what was done, for the log.
     */
    suspend fun commitTurn(turn: PendingTurn, summarize: Boolean): String {
        if (turn.epoch != wipeEpoch) return "descartado (memoria borrada)"
        if (!isStorableReply(turn.reply)) return "no guardado (respuesta fallida)"

        val stored = chatDao.getMessages(turn.sessionId)
        // Keep keepRecent messages after adding the 2 of this turn.
        val old: List<MessageEntity> =
            if (summarize && stored.size + 2 > compactThreshold) stored.dropLast(keepRecent - 2) else emptyList()
        val newSummary: String? = summarize(turn.sessionId, old)
        val summarized: List<MessageEntity> = if (newSummary != null) old else emptyList()
        if (turn.epoch != wipeEpoch) return "descartado (memoria borrada)"

        val now = System.currentTimeMillis()
        db.withTransaction {
            if (newSummary != null) {
                chatDao.upsertSession(SessionEntity(turn.sessionId, newSummary, now))
                chatDao.deleteMessagesByIds(summarized.map { it.id })
            }
            chatDao.insertMessage(MessageEntity(sessionId = turn.sessionId, role = "user", content = turn.userText, timestamp = now))
            chatDao.insertMessage(MessageEntity(sessionId = turn.sessionId, role = "assistant", content = turn.reply, timestamp = now + 1))
        }
        return if (newSummary != null) "guardado y resumido (${summarized.size} mensajes al resumen)" else "guardado"
    }

    /**
     * Folds old messages into the summary if a busy moment made [commitTurn] skip it.
     * Returns true if it compacted.
     */
    suspend fun compactIfNeeded(sessionId: String): Boolean {
        if (chatDao.getMessages(sessionId).size <= compactThreshold) return false
        return forceCompactHistory(sessionId)
    }

    /** /compact: summarise everything but the recent messages, now. */
    suspend fun forceCompactHistory(sessionId: String): Boolean {
        val epoch = wipeEpoch
        val messages = chatDao.getMessages(sessionId)
        if (messages.size <= keepRecent) return false
        val old = messages.dropLast(keepRecent)
        val summary = summarize(sessionId, old) ?: return false
        if (epoch != wipeEpoch) return false
        db.withTransaction {
            chatDao.upsertSession(SessionEntity(sessionId, summary, System.currentTimeMillis()))
            chatDao.deleteMessagesByIds(old.map { it.id })
        }
        return true
    }

    /** New summary covering the existing one plus [old], or null if the model failed. */
    private suspend fun summarize(sessionId: String, old: List<MessageEntity>): String? {
        if (old.isEmpty()) return null
        val existingSummary = chatDao.getSession(sessionId)?.summary.orEmpty()
        val summaryReq = JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                tr("Briefly summarise the key facts of this conversation in English: ", "Resume brevemente los hechos clave de esta conversación en español: ") +
                    tr("the user's details, preferences, decisions and pending topics.", "datos del usuario, preferencias, decisiones y temas pendientes.")))
            .put(JSONObject().put("role", "user").put("content",
                // Messages are clipped: the summary needs the gist, and every prompt token
                // costs time on the phone (1335 tokens took 94 s to read).
                tr("Previous summary: ${existingSummary.take(MAX_SUMMARY_CHARS)}\nNew messages:\n", "Resumen previo: ${existingSummary.take(MAX_SUMMARY_CHARS)}\nNuevos mensajes:\n") +
                    old.joinToString("\n") { "${it.role}: ${clip(it.content, MAX_SUMMARY_MESSAGE_CHARS)}" }))
        val summary = llamaClient.generateChatCompletion(summaryReq, maxTokens = 160, temperature = 0.2f).trim()
        return summary.takeIf { isStorableReply(it) }
    }

    /** Message count and summary size of a session, for /stats. */
    suspend fun describe(sessionId: String): String {
        val count = chatDao.getMessages(sessionId).size
        val summary = chatDao.getSession(sessionId)?.summary.orEmpty()
        return tr("$count recent messages", "$count mensajes recientes") + if (summary.isNotBlank()) tr(" + summary (${summary.length} characters)", " + resumen (${summary.length} caracteres)") else tr(", no summary", ", sin resumen")
    }

    /** /clear: forget the recent messages, keep the summary. */
    suspend fun clearRecentHistory(sessionId: String) {
        chatDao.deleteMessagesForSession(sessionId)
    }

    /** /reset: forget this chat completely. */
    suspend fun deleteFullSession(sessionId: String) {
        wipeEpoch++
        db.withTransaction {
            chatDao.deleteMessagesForSession(sessionId)
            chatDao.deleteSession(sessionId)
        }
    }

    /** Most recent messages, at most [keepRecent] and [recentCharBudget] characters. */
    private fun recentWithinBudget(messages: List<MessageEntity>): List<MessageEntity> {
        val out = ArrayDeque<MessageEntity>()
        var chars = 0
        for (msg in messages.asReversed()) {
            if (out.size >= keepRecent) break
            val len = minOf(msg.content.length, MAX_PROMPT_MESSAGE_CHARS)
            if (out.isNotEmpty() && chars + len > recentCharBudget) break
            out.addFirst(msg)
            chars += len
        }
        // Chat templates expect a user message first after the system prompt.
        while (out.isNotEmpty() && out.first().role != "user") out.removeFirst()
        return out
    }

    private fun isStorableReply(text: String): Boolean {
        val t = text.trim()
        return t.isNotEmpty() && !t.startsWith("⚠️") && !t.startsWith("(El modelo no generó") && !t.startsWith("(The model generated no")
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "…"

    companion object {
        /**
         * Context size (tokens) of the loaded text model, set by the service after loading it. With the old 4096 the
         * values below are the original ones; a larger window (8192 when the phone's RAM allows it) keeps more history.
         */
        @Volatile var contextTokens: Int = 4096
        /** What the model answers when the pieces of the user's documents do not hold the answer (see [withKnowledge]). */
        const val NOT_IN_DOCUMENTS = "NOT_IN_DOCUMENTS"

        /** Messages sent verbatim with every prompt; older ones live only in the summary. */
        val keepRecent: Int get() = if (contextTokens >= 8192) 10 else 6
        /** Summarise once this many messages are stored (every ~4 exchanges; ~6 with the larger window). */
        val compactThreshold: Int get() = if (contextTokens >= 8192) 22 else 14
        /** 6000 characters (~1700 tokens) of recent history with 4096 tokens, so the context keeps room to answer; ~2 more characters per extra token. */
        val recentCharBudget: Int get() = (6000 + (contextTokens - 4096).coerceAtLeast(0) * 2).coerceAtMost(14000)
        const val MAX_PROMPT_MESSAGE_CHARS = 2000
        const val MAX_SUMMARY_MESSAGE_CHARS = 400
        const val MAX_SUMMARY_CHARS = 1200

        /**
         * Bumped by every wipe. A turn started before a wipe is dropped instead of being
         * written back into the freshly emptied memory.
         */
        @Volatile var wipeEpoch: Long = 0L
            private set

        /** Deletes every conversation and summary (app button and "wipe on start"). */
        suspend fun wipeAll(db: AppDatabase) {
            wipeEpoch++
            db.withTransaction {
                db.chatDao().deleteAllMessages()
                db.chatDao().deleteAllSessions()
            }
        }
    }
}
