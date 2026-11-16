package com.localai.latas.image

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import com.localai.latas.llama.DownloadState
import java.io.File

/** The text-to-image checkpoints the user can choose from (besides "off"). */
enum class ImageVariant(
    val key: String,
    val label: String,
    val fileName: String,
    val url: String,
    val approxGb: Double,
    /** Sampling steps: both models are distilled for very few steps. */
    val steps: Int
) {
    LITE(
        key = "lite",
        label = "SD-Turbo (Lite)",
        fileName = "image-sd-turbo.gguf",
        url = "https://huggingface.co/Green-Sky/SD-Turbo-GGUF/resolve/main/sd_turbo-f16-q8_0.gguf?download=true",
        approxGb = 2.0,
        steps = 4
    ),
    XL(
        key = "xl",
        label = "SDXL-Turbo (XL)",
        fileName = "image-sdxl-turbo.gguf",
        url = "https://huggingface.co/OlegSkutte/sdxl-turbo-GGUF/resolve/main/sd_xl_turbo_1.0.q8_0.gguf?download=true",
        approxGb = 4.1,
        steps = 2
    )
}

/** The model the bot should draw with right now. */
data class ImageSelection(val variant: ImageVariant, val file: File)

/**
 * Downloads the text-to-image checkpoints with the system DownloadManager and stores which
 * one is selected. Like ModelDownloader it writes a ".part" file and renames it when
 * finished, so a file that exists is complete.
 */
class ImageModelManager(context: Context) {

    private val appContext = context.applicationContext
    private val dm = appContext.getSystemService(DownloadManager::class.java)
    private val dlPrefs = appContext.getSharedPreferences("latas_downloads", Context.MODE_PRIVATE)
    private val appPrefs = appContext.getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)

    private val modelsDir: File? = appContext.getExternalFilesDir(null)?.let { File(it, "models") }?.apply { mkdirs() }

    fun modelFile(v: ImageVariant): File = File(modelsDir ?: appContext.filesDir, v.fileName)
    private fun partFile(v: ImageVariant) = File(modelFile(v).parentFile, "${v.fileName}.part")

    /** Selected variant, or null when image generation is switched off. */
    fun selectedVariant(): ImageVariant? = when (appPrefs.getString(PREF_IMAGE_MODEL, "lite")) {
        "off" -> null
        "xl" -> ImageVariant.XL
        else -> ImageVariant.LITE
    }

    fun select(v: ImageVariant?) {
        appPrefs.edit().putString(PREF_IMAGE_MODEL, v?.key ?: "off").apply()
    }

    fun currentSelection(): ImageSelection? = selectedVariant()?.let { ImageSelection(it, modelFile(it)) }

    fun isDownloaded(v: ImageVariant) = modelFile(v).let { it.exists() && it.length() > 1_000_000 }

    fun start(v: ImageVariant): Result<Unit> {
        return try {
            if (modelsDir == null) return Result.failure(IllegalStateException("Almacenamiento no disponible."))
            if (activeId(v) != null) return Result.success(Unit)
            partFile(v).delete()
            val request = DownloadManager.Request(Uri.parse(v.url))
                .setTitle("LATAS · ${v.label}")
                .setDescription(v.fileName)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(appContext, null, "models/${v.fileName}.part")
                .setAllowedOverMetered(true)
            dlPrefs.edit().putLong(key(v), dm.enqueue(request)).apply()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun state(v: ImageVariant): DownloadState {
        val id = activeId(v) ?: return if (isDownloaded(v)) DownloadState.Downloaded else DownloadState.NotDownloaded
        var done = 0L
        var total = 0L
        var failure: String? = null
        var running = false
        dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) {
                total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).coerceAtLeast(0)
                done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).coerceAtLeast(0)
                when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_SUCCESSFUL -> finalizePart(v)
                    DownloadManager.STATUS_FAILED ->
                        failure = "Error de descarga (código ${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))})"
                    else -> running = true
                }
            }
        }
        val fail = failure
        return when {
            fail != null -> { clear(v); DownloadState.Failed(fail) }
            running -> DownloadState.Downloading(done, total)
            else -> { clear(v); if (isDownloaded(v)) DownloadState.Downloaded else DownloadState.Failed("Descarga incompleta") }
        }
    }

    fun cancel(v: ImageVariant) {
        activeId(v)?.let { dm.remove(it) }
        clear(v)
        partFile(v).delete()
    }

    fun delete(v: ImageVariant) {
        cancel(v)
        modelFile(v).delete()
    }

    private fun finalizePart(v: ImageVariant) {
        val part = partFile(v)
        val target = modelFile(v)
        if (part.exists() && !target.exists() && !part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

    private fun key(v: ImageVariant) = "image_dl_${v.key}"
    private fun activeId(v: ImageVariant): Long? = dlPrefs.getLong(key(v), -1L).takeIf { it >= 0 }
    private fun clear(v: ImageVariant) = dlPrefs.edit().remove(key(v)).apply()

    companion object {
        const val PREF_IMAGE_MODEL = "IMAGE_MODEL"
    }
}
