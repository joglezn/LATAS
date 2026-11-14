package com.localai.latas.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Ensures a Whisper speech-to-text model is present in the app's models
 * directory. If none is installed, it automatically downloads the lightweight
 * ggml-tiny.bin (~75 MB) from the official whisper.cpp Hugging Face repo.
 */
class WhisperModelInstaller(private val modelsDir: File) {

    companion object {
        const val WHISPER_TINY_URL =
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin"
        const val WHISPER_TINY_NAME = "ggml-tiny.bin"
        const val WHISPER_TINY_SIZE_MB = 75
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Returns the first installed Whisper model, or null if none exists. */
    fun findInstalledModel(): File? {
        if (!modelsDir.exists()) return null
        return modelsDir.listFiles { file ->
            file.isFile &&
                (file.name.startsWith("ggml-", ignoreCase = true) ||
                    file.name.startsWith("whisper-", ignoreCase = true)) &&
                file.extension.equals("bin", ignoreCase = true)
        }?.firstOrNull()
    }

    fun isInstalled(): Boolean = findInstalledModel() != null

    /**
     * Returns the installed Whisper model, downloading ggml-tiny.bin first if
     * none is present. [onProgress] receives download progress as 0-100.
     */
    suspend fun ensureInstalled(onProgress: (Int) -> Unit = {}): Result<File> =
        withContext(Dispatchers.IO) {
            findInstalledModel()?.let { return@withContext Result.success(it) }
            downloadTiny(onProgress)
        }

    private fun downloadTiny(onProgress: (Int) -> Unit): Result<File> {
        if (!modelsDir.exists()) modelsDir.mkdirs()
        val tmpFile = File(modelsDir, "$WHISPER_TINY_NAME.part")
        val destFile = File(modelsDir, WHISPER_TINY_NAME)
        return try {
            val request = Request.Builder().url(WHISPER_TINY_URL).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Error HTTP ${response.code} descargando Whisper")
                }
                val body = response.body ?: throw IOException("Respuesta vacía del servidor")
                val totalBytes = body.contentLength()
                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var downloaded = 0L
                        var lastPercent = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val percent = ((downloaded * 100) / totalBytes).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            Result.success(destFile)
        } catch (e: Exception) {
            tmpFile.delete()
            Result.failure(e)
        }
    }
}
