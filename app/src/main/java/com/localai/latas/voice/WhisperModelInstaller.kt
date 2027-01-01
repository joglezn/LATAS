// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import android.content.Context
import com.localai.latas.Integrity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * The optional Whisper voice model (OpenAI Whisper base, q5_1 by the whisper.cpp project, MIT). It is NOT in the APK: it is downloaded once from
 * Hugging Face, at a fixed commit and with a fixed SHA-256, only when the user chooses Whisper for languages TinyASR does not cover. Only the
 * engine that is chosen is loaded in memory.
 */
class WhisperModelInstaller(context: Context) {

    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "whisper")
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    val displayName: String get() = "Whisper base q5_1"

    /** The ready-to-use model file, or null if it was not downloaded (a partial download does not count). */
    fun findInstalledModel(): File? = File(dir, FILE).takeIf { it.exists() && it.length() == SIZE }

    /** Downloads the model (57 MB), resuming a partial file; [onProgress] gets the bytes so far. A file that does not match the pinned SHA-256 is deleted. */
    suspend fun download(onProgress: (Long) -> Unit = {}): Result<File> = withContext(Dispatchers.IO) {
        findInstalledModel()?.let { return@withContext Result.success(it) }
        val part = File(dir, "$FILE.part")
        try {
            dir.mkdirs()
            var have = if (part.exists()) part.length() else 0L
            if (have > SIZE) { part.delete(); have = 0L }
            if (have < SIZE) {
                val req = Request.Builder().url(URL).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
                http.newCall(req).execute().use { resp ->
                    if (resp.code == 200 && have > 0) { part.delete(); have = 0L }
                    else if (resp.code != 200 && resp.code != 206) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("empty answer")
                    RandomAccessFile(part, "rw").use { out ->
                        out.seek(have)
                        val buf = ByteArray(1 shl 18)
                        var total = have
                        body.byteStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                total += n
                                onProgress(total)
                            }
                        }
                    }
                }
            }
            if (part.length() != SIZE || Integrity.sha256(part) != SHA256) {
                part.delete()
                throw IOException("the downloaded file does not match the expected one (size or SHA-256)")
            }
            val dest = File(dir, FILE)
            dest.delete()
            if (!part.renameTo(dest)) throw IOException("the model could not be saved")
            Result.success(dest)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun delete() { dir.listFiles()?.forEach { it.delete() } }

    companion object {
        const val FILE = "ggml-base-q5_1.bin"
        const val SIZE = 59_707_625L
        const val SHA256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"
        /** Fixed commit of huggingface.co/ggerganov/whisper.cpp. */
        const val URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/$FILE"
    }
}
