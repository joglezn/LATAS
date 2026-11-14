package com.localai.latas.bot

import com.localai.latas.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class TelegramBotEngine(
    private val botToken: String,
    private val allowedChatId: Long,
    private val cacheDir: File,
    private val agentOrchestrator: AgentOrchestrator,
    private val commandProcessor: CommandProcessor,
    private val voiceManager: VoiceManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private var pollingJob: Job? = null

    fun start(scope: CoroutineScope) {
        pollingJob?.cancel()
        pollingJob = scope.launch(Dispatchers.IO) {
            var offset = 0L
            while (isActive) {
                try {
                    val url = "https://api.telegram.org/bot$botToken/getUpdates?offset=$offset&timeout=25"
                    val request = Request.Builder().url(url).build()

                    client.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string() ?: ""
                            val json = JSONObject(body)
                            if (json.optBoolean("ok", false)) {
                                val results = json.getJSONArray("result")
                                for (i in 0 until results.length()) {
                                    val update = results.getJSONObject(i)
                                    offset = update.getLong("update_id") + 1
                                    handleUpdate(update)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    delay(3000)
                }
            }
        }
    }

    private suspend fun handleUpdate(update: JSONObject) {
        if (!update.has("message")) return
        val message = update.getJSONObject("message")
        val chatId = message.getJSONObject("chat").getLong("id")

        if (chatId != allowedChatId) return

        val sessionId = "telegram_$chatId"

        when {
            message.has("photo") -> {
                val statusMsgId = sendTelegramMessage(chatId, "👁️ Descargando y analizando imagen...")
                val photoArray = message.getJSONArray("photo")
                val fileId = photoArray.getJSONObject(photoArray.length() - 1).getString("file_id")
                val caption = message.optString("caption", "Describe y analiza esta imagen en detalle.")

                val imgFile = downloadTelegramFile(fileId, "img_${System.currentTimeMillis()}.jpg")
                if (imgFile == null) {
                    deliverReply(chatId, statusMsgId, "⚠️ No se pudo descargar la imagen desde Telegram.")
                    return
                }

                try {
                    val reply = agentOrchestrator.processImagePrompt(sessionId, caption, imgFile.absolutePath)
                    deliverReply(chatId, statusMsgId, reply)
                } finally {
                    if (imgFile.exists()) imgFile.delete()
                }
            }

            message.has("voice") -> {
                val statusMsgId = sendTelegramMessage(chatId, "🎧 Escuchando nota de voz...")
                val fileId = message.getJSONObject("voice").getString("file_id")
                val voiceResult = voiceManager.processTelegramVoice(fileId)

                voiceResult.onSuccess { transcript ->
                    editOrSend(chatId, statusMsgId, "🗣️ Tú: \"$transcript\"\n\n🧠 Pensando...")
                    val reply = agentOrchestrator.processUserPrompt(sessionId, transcript)
                    deliverReply(chatId, statusMsgId, "🗣️ \"$transcript\"\n\n$reply")
                }.onFailure { err ->
                    deliverReply(chatId, statusMsgId, "⚠️ ${err.message}")
                }
            }

            message.has("text") -> {
                val text = message.getString("text")
                if (commandProcessor.isCommand(text)) {
                    val reply = commandProcessor.processCommand(sessionId, text)
                    sendTelegramMessage(chatId, reply)
                } else {
                    val statusMsgId = sendTelegramMessage(chatId, "🧠 Pensando...")
                    val reply = agentOrchestrator.processUserPrompt(sessionId, text)
                    deliverReply(chatId, statusMsgId, reply)
                }
            }
        }
    }

    private fun downloadTelegramFile(fileId: String, localName: String): File? {
        return try {
            val pathUrl = "https://api.telegram.org/bot$botToken/getFile?file_id=$fileId"
            val filePath = client.newCall(Request.Builder().url(pathUrl).build()).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                json.getJSONObject("result").getString("file_path")
            }
            val downloadUrl = "https://api.telegram.org/file/bot$botToken/$filePath"
            val dest = File(cacheDir, localName)
            client.newCall(Request.Builder().url(downloadUrl).build()).execute().use { resp ->
                resp.body?.byteStream()?.use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
            }
            if (dest.exists() && dest.length() > 0) dest else null
        } catch (_: Exception) {
            null
        }
    }

    private fun deliverReply(chatId: Long, placeholderMsgId: Int?, fullText: String) {
        val cleanText = fullText.ifBlank { "(Sin respuesta)" }
        if (cleanText.length <= 4000 && placeholderMsgId != null) {
            if (!editTelegramMessage(chatId, placeholderMsgId, cleanText)) {
                sendTelegramMessage(chatId, cleanText)
            }
        } else {
            val chunks = cleanText.chunked(4000)
            chunks.forEachIndexed { idx, chunk ->
                if (idx == 0 && placeholderMsgId != null) {
                    if (!editTelegramMessage(chatId, placeholderMsgId, chunk)) {
                        sendTelegramMessage(chatId, chunk)
                    }
                } else {
                    sendTelegramMessage(chatId, chunk)
                }
            }
        }
    }

    private fun editOrSend(chatId: Long, messageId: Int?, text: String) {
        if (messageId == null || !editTelegramMessage(chatId, messageId, text)) {
            sendTelegramMessage(chatId, text)
        }
    }

    private fun sendTelegramMessage(chatId: Long, text: String): Int? {
        return try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", text.take(4000))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/sendMessage")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optBoolean("ok", false)) {
                    json.getJSONObject("result").getInt("message_id")
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun editTelegramMessage(chatId: Long, messageId: Int, text: String): Boolean {
        return try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("message_id", messageId)
                put("text", text.take(4000))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/editMessageText")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        pollingJob?.cancel()
    }
}
