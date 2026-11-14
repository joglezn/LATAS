package com.localai.latas.llama

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

class LlamaApiClient {

    private val inferenceMutex = Mutex()

    private external fun loadModelNative(
        modelPath: String,
        mmprojPath: String?,
        nCtx: Int,
        nThreads: Int
    ): String

    private external fun formatChatNative(
        roles: Array<String>,
        contents: Array<String>
    ): String

    private external fun generateNative(prompt: String, maxTokens: Int, temperature: Float): String

    private external fun generateWithImageNative(
        promptWithMediaMarker: String,
        imagePath: String,
        maxTokens: Int,
        temperature: Float
    ): String

    private external fun unloadModelNative()
    private external fun isModelLoadedNative(): Boolean
    private external fun isVisionLoadedNative(): Boolean

    suspend fun loadModel(
        modelPath: String,
        mmprojPath: String? = null,
        nCtx: Int = 4096,
        nThreads: Int = Runtime.getRuntime().availableProcessors().coerceAtMost(6)
    ): Result<String> = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            val res = loadModelNative(modelPath, mmprojPath, nCtx, nThreads)
            if (res == "OK" || res == "OK_NO_VISION") Result.success(res)
            else Result.failure(IllegalStateException(res))
        }
    }

    suspend fun generateChatCompletion(
        messages: JSONArray,
        maxTokens: Int = 384,
        temperature: Float = 0.7f
    ): String = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            if (!isModelLoadedNative()) {
                return@withLock "⚠️ El modelo no está cargado en memoria. Inicia el servidor en la app LATAS."
            }
            val formattedPrompt = applyNativeChatTemplate(messages)
            generateNative(formattedPrompt, maxTokens, temperature).trim()
        }
    }

    suspend fun generateVisionCompletion(
        messages: JSONArray,
        imagePath: String,
        maxTokens: Int = 384,
        temperature: Float = 0.5f
    ): String = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            if (!isModelLoadedNative()) {
                return@withLock "⚠️ El modelo no está cargado en memoria."
            }
            val formattedPrompt = applyNativeChatTemplate(messages)
            generateWithImageNative(formattedPrompt, imagePath, maxTokens, temperature).trim()
        }
    }

    fun isLoaded(): Boolean = isModelLoadedNative()

    fun isVisionLoaded(): Boolean = isVisionLoadedNative()

    fun unload() {
        unloadModelNative()
    }

    private fun applyNativeChatTemplate(messages: JSONArray): String {
        val roles = Array(messages.length()) { i ->
            messages.getJSONObject(i).optString("role", "user")
        }
        val contents = Array(messages.length()) { i ->
            messages.getJSONObject(i).optString("content", "")
        }
        return formatChatNative(roles, contents)
    }

    companion object {
        init {
            System.loadLibrary("latas_llama")
        }
    }
}
