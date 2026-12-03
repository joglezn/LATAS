// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import com.localai.latas.tr
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Manages model files: the user's own imported GGUFs ([importDir], internal
 * storage) plus the catalog downloads ([extraDirs]). Used by the app and by the
 * Telegram /ls_models and /rm_model commands.
 */
class ModelManager(
    private val importDir: File,
    private val extraDirs: List<File> = emptyList()
) {

    init {
        if (!importDir.exists()) importDir.mkdirs()
    }

    private fun allDirs(): List<File> = listOf(importDir) + extraDirs

    fun getAvailableModels(): List<File> {
        return allDirs().flatMap { dir ->
            dir.listFiles { file -> file.isFile && file.extension.equals("gguf", true) }?.toList().orEmpty()
        }.sortedBy { it.name }
    }

    /** User-imported base models (catalog models are listed separately in the app). */
    fun getImportedBaseModels(): List<File> =
        importDir.listFiles { f -> f.isFile && f.extension.equals("gguf", true) && !f.name.contains("mmproj", true) }
            ?.sortedBy { it.name }.orEmpty()

    fun getImportedMmprojModels(): List<File> =
        importDir.listFiles { f -> f.isFile && f.extension.equals("gguf", true) && f.name.contains("mmproj", true) }
            ?.sortedBy { it.name }.orEmpty()

    suspend fun importModelFromUri(context: Context, uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        try {
            val fileName = queryFileName(context, uri) ?: "model_${System.currentTimeMillis()}.gguf"
            val destFile = File(importDir, fileName)
            val tmpFile = File(importDir, "$fileName.importing")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    input.copyTo(output, bufferSize = 1024 * 1024)
                }
            } ?: return@withContext Result.failure(IllegalStateException(tr("The selected file could not be opened.", "No se pudo abrir el archivo seleccionado.")))
            destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.delete()
                return@withContext Result.failure(IllegalStateException(tr("The file could not be saved.", "No se pudo guardar el archivo.")))
            }
            Result.success(destFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                return cursor.getString(nameIndex)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    fun getModelsReport(): String {
        val models = getAvailableModels()
        if (models.isEmpty()) {
            return tr("📂 No models downloaded. Pick one in the LATAS app and tap Download.", "📂 No hay modelos descargados. Elige uno en la app LATAS y pulsa Descargar.")
        }
        return buildString {
            append(tr("📂 Models in LATAS:\n", "📂 Modelos en LATAS:\n"))
            models.forEachIndexed { index, file ->
                append("${index + 1}. ${file.name} (${formatSize(file.length())})\n")
            }
            append(tr("\nTo delete one: /rm_model <exact_name>", "\nPara borrar uno: /rm_model <nombre_exacto>"))
        }
    }

    fun deleteModel(fileName: String): String {
        val file = allDirs().map { File(it, fileName) }.firstOrNull { it.exists() }
        return if (file != null && file.delete()) {
            tr("🗑️ Model deleted: $fileName", "🗑️ Modelo eliminado: $fileName")
        } else {
            tr("⚠️ Not found: $fileName", "⚠️ No se encontró: $fileName")
        }
    }

    fun getRecommendations(): String = buildString {
        append(tr("🌟 Models available in LATAS 🌟\n", "🌟 Modelos disponibles en LATAS 🌟\n"))
        append(tr("Pick them in the app's drop-down; they download by themselves.\n\n", "Elígelos en el desplegable de la app; se descargan solos.\n\n"))
        ModelCatalog.models.forEach { m ->
            append("• ${m.displayName} (≈${m.approxSizeGb} GB) — ${m.description}\n  ${m.repoUrl}\n")
        }
        append(tr("\n⚡ The \"· GPU\" versions (Q4_0) appear in the app when GPU acceleration is on.", "\n⚡ Las versiones «· GPU» (Q4_0) aparecen en la app al activar la aceleración por GPU."))
        append(tr("\n🎙️ Voice (Whisper) already comes with the app.", "\n🎙️ La voz (Whisper) ya viene incluida en la app."))
    }

    companion object {
        fun formatSize(bytes: Long): String {
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) String.format("%.1f GB", gb)
            else String.format("%.0f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
