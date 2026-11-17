package com.localai.latas.memory

import com.localai.latas.db.ChatDao
import com.localai.latas.db.MessageEntity
import com.localai.latas.db.SessionEntity
import com.localai.latas.llama.LlamaApiClient
import org.json.JSONArray
import org.json.JSONObject

class AdvancedMemoryManager(
    private val chatDao: ChatDao,
    private val llamaClient: LlamaApiClient
) {
    suspend fun prepareCompressedPayload(sessionId: String, userPrompt: String): JSONArray {
        chatDao.insertMessage(
            MessageEntity(
                sessionId = sessionId,
                role = "user",
                content = userPrompt,
                timestamp = System.currentTimeMillis()
            )
        )

        // No compaction here: it used to run before every reply once the history passed 10
        // messages, and summarising took ~3 minutes on the phone while the user waited.
        // The bot now calls compactIfNeeded() after the reply has been sent, when idle.
        val session = chatDao.getSession(sessionId)
        val recentMessages = chatDao.getMessages(sessionId).takeLast(KEEP_RECENT)

        val payload = JSONArray()
        val systemPrompt = buildString {
            append("Eres LATAS, un asistente de IA local preciso y útil.")
            if (!session?.summary.isNullOrBlank()) {
                append("\nResumen de contexto previo: ${session?.summary}")
            }
        }
        payload.put(JSONObject().apply {
            put("role", "system")
            put("content", systemPrompt)
        })

        for (msg in recentMessages) {
            payload.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
            })
        }
        return payload
    }

    suspend fun saveAssistantResponse(sessionId: String, content: String) {
        chatDao.insertMessage(
            MessageEntity(
                sessionId = sessionId,
                role = "assistant",
                content = content,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    suspend fun clearRecentHistory(sessionId: String) {
        chatDao.deleteMessagesForSession(sessionId)
    }

    /**
     * Folds old messages into the summary once enough have piled up. Meant to run after the
     * reply was delivered, so it never delays one. Returns true if it compacted.
     */
    suspend fun compactIfNeeded(sessionId: String): Boolean {
        if (chatDao.getMessages(sessionId).size <= COMPACT_THRESHOLD) return false
        return forceCompactHistory(sessionId)
    }

    suspend fun forceCompactHistory(sessionId: String): Boolean {
        val messages = chatDao.getMessages(sessionId)
        if (messages.size <= KEEP_RECENT) return false

        // The messages still sent verbatim (the last KEEP_RECENT) stay out of the summary.
        val oldMessages = messages.dropLast(KEEP_RECENT)
        val existingSummary = chatDao.getSession(sessionId)?.summary ?: ""

        val summaryReq = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", "Resume brevemente los hechos clave de esta conversación en español.")
            })
            put(JSONObject().apply {
                put("role", "user")
                // Long messages are clipped: the summary needs the gist, and every prompt
                // token costs time on the phone (1335 tokens took 94 s to read).
                put("content", "Resumen previo: ${existingSummary.take(MAX_SUMMARY_CHARS)}\nNuevos mensajes:\n" +
                        oldMessages.joinToString("\n") { "${it.role}: ${clip(it.content)}" })
            })
        }

        val newSummary = llamaClient.generateChatCompletion(summaryReq, maxTokens = 160, temperature = 0.2f)
        if (newSummary.isBlank() || newSummary.startsWith("⚠️")) return false  // keep history intact
        chatDao.upsertSession(SessionEntity(sessionId, newSummary, System.currentTimeMillis()))
        // Delete exactly the summarised messages, so nothing written meanwhile is lost.
        chatDao.deleteMessagesByIds(oldMessages.map { it.id })
        return true
    }

    private fun clip(text: String): String =
        if (text.length <= MAX_MESSAGE_CHARS) text else text.take(MAX_MESSAGE_CHARS) + "…"

    private companion object {
        /** Messages sent verbatim with every prompt; older ones live only in the summary. */
        const val KEEP_RECENT = 6
        /** Compact once this many messages are stored (every ~4 exchanges, not every 1-2). */
        const val COMPACT_THRESHOLD = 14
        const val MAX_MESSAGE_CHARS = 400
        const val MAX_SUMMARY_CHARS = 1200
    }

    suspend fun deleteFullSession(sessionId: String) {
        chatDao.deleteMessagesForSession(sessionId)
        chatDao.deleteSession(sessionId)
    }
}
