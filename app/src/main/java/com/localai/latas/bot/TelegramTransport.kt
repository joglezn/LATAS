// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import android.util.Log
import com.localai.latas.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/** The Telegram Bot API side of the bot: long polling, sending, editing and downloading. The code was moved here from TelegramBotEngine unchanged. */
class TelegramTransport(private val botToken: String, private val cacheDir: File) : ChatTransport {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    override val maxMessageChars: Int = 4000

    override suspend fun poll(onUpdate: (JSONObject) -> Unit) {
        registerCommands()
        var offset = 0L
        var loggedOk = false
        while (currentCoroutineContext().isActive) {
            try {
                val url = "https://api.telegram.org/bot$botToken/getUpdates?offset=$offset&timeout=25"
                val request = Request.Builder().url(url).build()

                var failed = false
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string() ?: ""
                        val json = JSONObject(body)
                        if (json.optBoolean("ok", false)) {
                            val results = json.getJSONArray("result")
                            if (!loggedOk) {
                                loggedOk = true
                                Log.i(TAG, "Conexión con Telegram correcta (getUpdates OK)")
                            }
                            for (i in 0 until results.length()) {
                                val update = results.getJSONObject(i)
                                offset = update.getLong("update_id") + 1
                                onUpdate(update)
                            }
                        }
                    } else {
                        // 401 = bad token, 409 = another client is polling the same bot.
                        Log.e(TAG, "getUpdates devolvió HTTP ${response.code}: ${response.body?.string()?.take(200)}")
                        failed = true
                    }
                }
                if (failed) delay(5000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Fallo de red al consultar Telegram: ${e.message}")
                delay(3000)
            }
        }
    }

    override fun sendText(chatId: Long, text: String): Int? {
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

    override fun editText(chatId: Long, messageId: Int, text: String): Boolean {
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

    override fun sendHtml(chatId: Long, html: String) {
        try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", html)
                put("parse_mode", "HTML")
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendMessage").post(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "sendMessage (HTML) HTTP ${resp.code}: ${resp.body?.string()?.take(200)}")
                    // Fall back to plain text so /help never comes back empty.
                    sendText(chatId, android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString())
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "sendMessage (HTML) falló: ${t.message}")
        }
    }

    override fun sendPhoto(chatId: Long, file: File, caption: String): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("photo", file.name, file.asRequestBody("image/png".toMediaType()))
                .build()
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/sendPhoto")
                .post(body)
                .build()
            client.newBuilder().writeTimeout(120, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    override fun sendDocument(chatId: Long, file: File, caption: String): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("document", file.name, file.asRequestBody("image/jpeg".toMediaType()))
                .build()
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendDocument").post(body).build()
            client.newBuilder().writeTimeout(180, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    override fun sendVideo(chatId: Long, file: File, caption: String, durationSec: Int, width: Int, height: Int): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("supports_streaming", "true")
                .addFormDataPart("width", width.toString())
                .addFormDataPart("height", height.toString())
                .addFormDataPart("duration", durationSec.toString())
                .addFormDataPart("video", file.name, file.asRequestBody("video/mp4".toMediaType()))
                .build()
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendVideo").post(body).build()
            client.newBuilder().writeTimeout(300, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    override fun downloadFile(fileId: String, localName: String): File? {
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

    /** Fills Telegram's "/" menu so /image and /img are one tap away. */
    override fun registerCommands() {
        try {
            val cmds = org.json.JSONArray()
            fun add(c: String, d: String) = cmds.put(JSONObject().put("command", c).put("description", d))
            add("image", tr("Draw: the model improves your description", "Dibujar: el modelo mejora tu descripción"))
            add("video", tr("Short video: pictures that change little, few fps (accepts a photo)", "Vídeo corto: imágenes que cambian poco, pocos fps (admite una foto)"))
            add("videop", tr("Video presentation: slides with text and pictures", "Presentación en vídeo: diapositivas con texto e imágenes"))
            add("web", tr("Search the internet and answer with sources", "Buscar en internet y responder con fuentes"))
            add("sched", tr("NPU XL schedule: ays or uniform", "Calendario de NPU XL: ays o uniform"))
            add("img", tr("Draw: your text as is; with no text it gives you the template with a negative", "Dibujar: tu texto tal cual; sin texto te da la plantilla con negativo"))
            add("help", tr("Explanation of all the commands", "Explicación de todos los comandos"))
            add("stats", tr("Model, where it runs (CPU/GPU/NPU) and memory", "Modelo, dónde corre (CPU/GPU/NPU) y memoria"))
            add("bench", tr("Measure the text model\'s speed", "Medir la velocidad del modelo de texto"))
            add("reset", tr("Delete history and summary", "Borrar historial y resumen"))
            add("clear", tr("Delete recent messages, keep the summary", "Borrar mensajes recientes, conservar resumen"))
            add("compact", tr("Summarise the conversation now", "Resumir ahora la conversación"))
            add("recommend", tr("Recommended models for your phone", "Modelos recomendados para tu teléfono"))
            add("ls_models", tr("Downloaded models", "Modelos descargados"))
            add("report", tr("Report the last answer, picture or video", "Denunciar la última respuesta, imagen o vídeo"))
            add("stop", tr("Shut down the LATAS server", "Apagar el servidor LATAS"))
            val body = JSONObject().put("commands", cmds).toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/setMyCommands").post(body).build()
            client.newCall(req).execute().use { }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo registrar el menú de comandos: ${t.message}")
        }
    }

    private companion object { const val TAG = "LATAS_BOT" }
}
