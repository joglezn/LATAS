package com.localai.latas.bot

import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.memory.AdvancedMemoryManager

class AgentOrchestrator(
    private val llamaClient: LlamaApiClient,
    private val memoryManager: AdvancedMemoryManager
) {
    suspend fun processUserPrompt(sessionId: String, userPrompt: String): String {
        val messagesPayload = memoryManager.prepareCompressedPayload(sessionId, userPrompt)
        val response = llamaClient.generateChatCompletion(messagesPayload)
        memoryManager.saveAssistantResponse(sessionId, response)
        return response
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
