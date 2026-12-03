// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import com.localai.latas.tr
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The Whisper speech-to-text model ships inside the APK (assets/whisper/<model>.bin,
 * added at build time by the latasDownloadWhisper Gradle task). whisper.cpp
 * needs a real file path, so on first use it is copied once to internal storage.
 */
class WhisperModelInstaller(context: Context) {

    private val appContext = context.applicationContext
    private val targetDir = File(appContext.filesDir, "whisper")

    /** Name of the bundled model, e.g. "ggml-base-q5_1.bin", or null if the APK has none. */
    val bundledModelName: String? by lazy {
        try {
            appContext.assets.list(ASSET_DIR)?.firstOrNull { it.endsWith(".bin", ignoreCase = true) }
        } catch (_: IOException) {
            null
        }
    }

    /** Human-readable model name, e.g. "Whisper base q5_1". */
    val displayName: String
        get() = bundledModelName
            ?.removePrefix("ggml-")?.removeSuffix(".bin")
            ?.replace('-', ' ')
            ?.let { "Whisper $it" }
            ?: "Whisper"

    private fun bundledSize(name: String): Long = try {
        // Works because "bin" is stored uncompressed (noCompress in build.gradle.kts).
        appContext.assets.openFd("$ASSET_DIR/$name").use { it.length }
    } catch (_: IOException) {
        -1L
    }

    /** Returns the ready-to-use model file if it was already extracted. */
    fun findInstalledModel(): File? {
        val name = bundledModelName ?: return null
        val file = File(targetDir, name)
        if (!file.exists()) return null
        val expected = bundledSize(name)
        return if (expected <= 0 || file.length() == expected) file else null
    }

    /** Copies the bundled model out of the APK if needed (only the first time). */
    suspend fun ensureInstalled(): Result<File> = withContext(Dispatchers.IO) {
        try {
            findInstalledModel()?.let { return@withContext Result.success(it) }
            val name = bundledModelName
                ?: return@withContext Result.failure(IOException(tr("This APK does not include the Whisper voice model.", "Esta APK no incluye el modelo de voz Whisper.")))

            targetDir.mkdirs()
            // Remove older extracted versions and the legacy downloaded ggml-tiny.bin.
            targetDir.listFiles()?.filter { it.name != name }?.forEach { it.delete() }
            File(appContext.filesDir, "models").listFiles { f ->
                f.name.startsWith("ggml-") && (f.extension == "bin" || f.name.endsWith(".bin.part"))
            }?.forEach { it.delete() }

            val tmp = File(targetDir, "$name.tmp")
            appContext.assets.open("$ASSET_DIR/$name").use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output, 1024 * 1024) }
            }
            val dest = File(targetDir, name)
            dest.delete()
            if (!tmp.renameTo(dest)) throw IOException(tr("The voice model could not be prepared.", "No se pudo preparar el modelo de voz."))
            Result.success(dest)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val ASSET_DIR = "whisper"
    }
}
