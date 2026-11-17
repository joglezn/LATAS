package com.localai.latas.bot

import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.memory.AdvancedMemoryManager

class AgentOrchestrator(
    private val llamaClient: LlamaApiClient,
    private val memoryManager: AdvancedMemoryManager
) {
    suspend fun processUserPrompt(sessionId: String, userPrompt: String): String {
        val t0 = System.currentTimeMillis()
        val messagesPayload = memoryManager.prepareCompressedPayload(sessionId, userPrompt)
        android.util.Log.i("LATAS_AGENT", "Contexto preparado (${messagesPayload.length()} mensajes) en ${System.currentTimeMillis() - t0} ms; generando…")
        val response = llamaClient.generateChatCompletion(messagesPayload)
        android.util.Log.i("LATAS_AGENT", "Respuesta lista: ${response.length} caracteres, ${System.currentTimeMillis() - t0} ms en total")
        memoryManager.saveAssistantResponse(sessionId, response)
        return response
    }

    /** Summarises old history if it has grown; call after the reply was sent. */
    suspend fun compactMemoryIfNeeded(sessionId: String) {
        val t0 = System.currentTimeMillis()
        if (memoryManager.compactIfNeeded(sessionId)) {
            android.util.Log.i("LATAS_AGENT", "Historial compactado en ${System.currentTimeMillis() - t0} ms")
        }
    }

    /**
     * Turns the user's request (any language) into a short English prompt for the image
     * model, using the loaded LLM. Falls back to the raw text if the LLM is unavailable.
     */
    suspend fun buildImagePrompt(request: String): String {
        val messages = org.json.JSONArray()
            .put(
                org.json.JSONObject()
                    .put("role", "system")
                    .put(
                        "content",
                        "You write prompts for a text-to-image model (Stable Diffusion). " +
                            "Reply with ONLY one English prompt of at most 40 words: the subject, " +
                            "its setting, style and lighting, as comma-separated phrases. " +
                            "No quotes, no explanations, no line breaks."
                    )
            )
            .put(org.json.JSONObject().put("role", "user").put("content", request))
        val reply = try {
            llamaClient.generateChatCompletion(messages, maxTokens = 120, temperature = 0.4f)
        } catch (_: Throwable) {
            ""
        }
        val cleaned = reply.trim().trim('"').replace('\n', ' ').take(400)
        return if (cleaned.isBlank() || cleaned.startsWith("⚠️")) request else cleaned
    }

    suspend fun processImagePrompt(sessionId: String, userPrompt: String, imagePath: String): String {
        val messagesPayload = memoryManager.prepareCompressedPayload(sessionId, "[Imagen enviada] $userPrompt")
        if (messagesPayload.length() > 0) {
            val lastIdx = messagesPayload.length() - 1
            val lastMsg = messagesPayload.getJSONObject(lastIdx)
            lastMsg.put("content", "<__media__>\n$userPrompt")
        }
        val response = llamaClient.generateVisionCompletion(messagesPayload, imagePath)
        memoryManager.saveAssistantResponse(sessionId, response)
        return response
    }
}
