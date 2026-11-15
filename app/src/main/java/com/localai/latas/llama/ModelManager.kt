package com.localai.latas.llama

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class ModelManager(private val modelsDir: File) {

    init {
        if (!modelsDir.exists()) modelsDir.mkdirs()
    }

    fun getAvailableModels(): List<File> {
        if (!modelsDir.exists()) modelsDir.mkdirs()
        return modelsDir.listFiles { file ->
            file.isFile && (file.extension.equals("gguf", true) || file.extension.equals("bin", true))
        }?.sortedBy { it.name } ?: emptyList()
    }

    fun getAvailableBaseModels(): List<File> {
        return getAvailableModels().filter { file ->
            file.extension.equals("gguf", true) &&
                !file.name.contains("mmproj", ignoreCase = true)
        }
    }

    fun getAvailableMmprojModels(): List<File> {
        return getAvailableModels().filter { file ->
            file.extension.equals("gguf", true) &&
                file.name.contains("mmproj", ignoreCase = true)
        }
    }

    fun getAvailableWhisperModels(): List<File> {
        return getAvailableModels().filter { file ->
            file.extension.equals("bin", true)
        }
    }

    suspend fun importModelFromUri(context: Context, uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        try {
            val fileName = queryFileName(context, uri) ?: "model_${System.currentTimeMillis()}.gguf"
            val destFile = File(modelsDir, fileName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, bufferSize = 1024 * 1024)
                }
            } ?: return@withContext Result.failure(IllegalStateException("No se pudo abrir el archivo seleccionado."))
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
            return "📂 No hay modelos importados en LATAS. Usa los enlaces de Hugging Face en la app para descargarlos e importarlos."
        }
        return buildString {
            append("📂 Modelos Locales en LATAS:\n")
            models.forEachIndexed { index, file ->
                val sizeGb = String.format("%.2f", file.length() / (1024.0 * 1024.0 * 1024.0))
                append("${index + 1}. ${file.name} ($sizeGb GB)\n")
            }
            append("\nPara borrar uno: /rm_model <nombre_exacto>")
        }
    }

    fun deleteModel(fileName: String): String {
        val file = File(modelsDir, fileName)
        return if (file.exists() && file.delete()) {
            "🗑️ Modelo eliminado: $fileName"
        } else {
            "⚠️ No se encontró: $fileName"
        }
    }

    fun getRecommendations(): String {
        return """🌟 Modelos Recomendados (12 GB RAM + 2 GB Contexto) 🌟

1) Qwen3-VL (Multimodal: Texto + Visión)
- Descarga el .gguf Q4_K_M + el mmproj-*.gguf del mismo repositorio
- 8B: $URL_QWEN3_VL
- 4B (ligero): $URL_QWEN3_VL_4B
- Página oficial Qwen: $URL_QWEN_ORG

2) Gemma 4 (Multimodal: Agentes + Visión + Creatividad)
- Descarga el .gguf + el mmproj-*.gguf del mismo repositorio
- 12B Q4_K_M: $URL_GEMMA4_12B
- 12B QAT Q4_0 (Google, más rápido en CPU): $URL_GEMMA4_12B_QAT
- E4B QAT Q4_0 (ligero): $URL_GEMMA4_E4B_QAT

3) Whisper.cpp (Voz Offline para notas de Telegram)
- Descarga ggml-tiny.bin o ggml-base.bin (~75-145 MB)
- Enlace directo: $URL_WHISPER""".trimIndent()
    }

    companion object {
        const val URL_QWEN3_VL = "https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF"
        const val URL_QWEN3_VL_4B = "https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF"
        const val URL_QWEN_ORG = "https://huggingface.co/Qwen"
        const val URL_GEMMA4_12B = "https://huggingface.co/ggml-org/gemma-4-12B-it-GGUF"
        const val URL_GEMMA4_12B_QAT = "https://huggingface.co/google/gemma-4-12B-it-qat-q4_0-gguf"
        const val URL_GEMMA4_E4B_QAT = "https://huggingface.co/google/gemma-4-E4B-it-qat-q4_0-gguf"
        const val URL_WHISPER = "https://huggingface.co/ggerganov/whisper.cpp/tree/main"
    }
}
