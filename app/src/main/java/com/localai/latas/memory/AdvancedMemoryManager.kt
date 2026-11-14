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

        val allMessages = chatDao.getMessages(sessionId)
        if (allMessages.size > 10) {
            forceCompactHistory(sessionId)
        }

        val session = chatDao.getSession(sessionId)
        val recentMessages = chatDao.getMessages(sessionId).takeLast(6)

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

    suspend fun forceCompactHistory(sessionId: String): Boolean {
        val messages = chatDao.getMessages(sessionId)
        if (messages.size < 4) return false

        val oldMessages = messages.dropLast(4)
        val existingSummary = chatDao.getSession(sessionId)?.summary ?: ""

        val summaryReq = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", "Resume brevemente los hechos clave de esta conversación en español.")
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", "Resumen previo: $existingSummary\nNuevos mensajes:\n" +
                        oldMessages.joinToString("\n") { "${it.role}: ${it.content}" })
            })
        }

        val newSummary = llamaClient.generateChatCompletion(summaryReq, maxTokens = 256, temperature = 0.2f)
        chatDao.upsertSession(SessionEntity(sessionId, newSummary, System.currentTimeMillis()))
        chatDao.deleteMessagesForSession(sessionId)
        messages.takeLast(4).forEach { chatDao.insertMessage(it.copy(id = 0)) }
        return true
    }

    suspend fun deleteFullSession(sessionId: String) {
        chatDao.deleteMessagesForSession(sessionId)
        chatDao.deleteSession(sessionId)
    }
}
