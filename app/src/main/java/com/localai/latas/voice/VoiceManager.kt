// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import com.localai.latas.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class VoiceManager(
    private val botToken: String,
    private val cacheDir: File,
    private val whisperEngine: WhisperEngine
) {
    private val client = OkHttpClient()

    suspend fun processTelegramVoice(fileId: String): Result<String> = withContext(Dispatchers.IO) {
        if (!whisperEngine.isLoaded()) {
            return@withContext Result.failure(
                IllegalStateException(tr("The voice model is still being prepared. Try again in a few seconds.", "El modelo de voz todavía se está preparando. Inténtalo de nuevo en unos segundos."))
            )
        }

        val oggFile = File(cacheDir, "voice_${System.currentTimeMillis()}.ogg")
        try {
            val pathUrl = "https://api.telegram.org/bot$botToken/getFile?file_id=$fileId"
            val filePath = client.newCall(Request.Builder().url(pathUrl).build()).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                json.getJSONObject("result").getString("file_path")
            }

            val downloadUrl = "https://api.telegram.org/file/bot$botToken/$filePath"
            client.newCall(Request.Builder().url(downloadUrl).build()).execute().use { resp ->
                resp.body?.byteStream()?.use { input ->
                    FileOutputStream(oggFile).use { output -> input.copyTo(output) }
                }
            }

            val pcm16k = AudioDecoder.decodeTo16kMonoFloat(oggFile)
            if (pcm16k.isEmpty()) {
                return@withContext Result.failure(IllegalStateException(tr("The voice audio could not be decoded.", "No se pudo decodificar el audio de voz.")))
            }

            val transcript = whisperEngine.transcribePcm(pcm16k)
            if (transcript.isBlank()) {
                return@withContext Result.failure(IllegalStateException(tr("No clear speech was detected in the audio.", "No se detectó voz clara en el audio.")))
            }

            Result.success(transcript)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (oggFile.exists()) oggFile.delete()
        }
    }
}
