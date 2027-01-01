// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import com.localai.latas.Integrity
import com.localai.latas.tr
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class DownloadState {
    object NotDownloaded : DownloadState()
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : DownloadState() {
        val percent: Int get() = if (totalBytes > 0) ((downloadedBytes * 100) / totalBytes).toInt() else -1
    }
    data class Failed(val reason: String) : DownloadState()
    object Downloaded : DownloadState()
}

/**
 * Downloads catalog models with the system DownloadManager, so multi-GB
 * downloads keep going (and show progress in the notification shade) even if
 * LATAS is closed. Files are written as "*.part" and only renamed to their
 * final name when complete, so a file that exists is a finished download.
 */
class ModelDownloader(context: Context) {

    private val appContext = context.applicationContext
    private val dm = appContext.getSystemService(DownloadManager::class.java)
    private val prefs = appContext.getSharedPreferences("latas_downloads", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** App-specific external storage: no permission needed and DownloadManager can write here. */
    val modelsDir: File? get() = SharedModels.dir() ?: appContext.getExternalFilesDir(null)?.let { File(it, "models") }?.apply { mkdirs() }

    /** Every folder a downloaded model may be in (test builds: the shared folder and the app's own). */
    private fun dirs(): List<File> = SharedModels.searchDirs(appContext)
    fun modelFile(m: CatalogModel): File? = dirs().map { File(it, "${m.id}.gguf") }.firstOrNull { it.exists() } ?: modelsDir?.let { File(it, "${m.id}.gguf") }
    fun mmprojFile(m: CatalogModel): File? = dirs().map { File(it, "mmproj-${m.id}.gguf") }.firstOrNull { it.exists() } ?: modelsDir?.let { File(it, "mmproj-${m.id}.gguf") }

    fun isDownloaded(m: CatalogModel): Boolean {
        val model = modelFile(m) ?: return false
        val mmproj = mmprojFile(m)
        return model.exists() && (!m.hasVision || mmproj?.exists() == true)
    }

    fun downloadedSizeBytes(m: CatalogModel): Long =
        listOfNotNull(modelFile(m), mmprojFile(m)).filter { it.exists() }.sumOf { it.length() }

    /** Resolves the files on Hugging Face and enqueues whatever is missing. */
    suspend fun start(m: CatalogModel): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val dir = modelsDir ?: throw IOException(tr("Storage not available.", "Almacenamiento no disponible."))
            if (activeIds(m).isNotEmpty()) return@withContext Result.success(Unit)

            val files = listRepoGgufFiles(m.repo)
            val modelFiles = if (m.modelSubdir == null && m.modelExtension == ".gguf") files
                else listRepoGgufFiles(m.repo, m.modelSubdir, m.modelExtension)
            val modelPath = pickFile(
                // Not the vision projector, nor the multi-token-prediction heads some repos ship (mtp-*.gguf).
                modelFiles.filterNot { it.contains("mmproj", true) || it.substringAfterLast('/').startsWith("mtp-", true) },
                m.quantPreference, strict = m.gpuOptimized, extension = m.modelExtension
            )
                ?: throw IOException(tr("No ${m.quantPreference.joinToString("/")} .gguf found in ${m.repo}", "No se encontró un .gguf ${m.quantPreference.joinToString("/")} en ${m.repo}"))
            val mmprojPath = if (m.hasVision) {
                pickFile(files.filter { it.contains("mmproj", true) }, m.mmprojPreference)
                    ?: throw IOException(tr("The mmproj was not found in ${m.repo}", "No se encontró el mmproj en ${m.repo}"))
            } else null

            val ids = mutableListOf<Long>()
            if (!modelFile(m)!!.exists()) ids += enqueue(m, modelPath, modelFile(m)!!, dir)
            if (mmprojPath != null && !mmprojFile(m)!!.exists()) ids += enqueue(m, mmprojPath, mmprojFile(m)!!, dir)
            prefs.edit().putString(key(m), ids.joinToString(",")).apply()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Current state; also finalizes (renames) completed parts. Cheap enough to poll. */
    fun state(m: CatalogModel): DownloadState {
        val ids = activeIds(m)
        if (ids.isEmpty()) {
            return if (isDownloaded(m)) DownloadState.Downloaded else DownloadState.NotDownloaded
        }

        var done = 0L
        var total = 0L
        var failure: String? = null
        var running = false
        dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
            val idCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val statusCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val doneCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val totalCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val reasonCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val t = c.getLong(totalCol)
                val d = c.getLong(doneCol)
                if (t > 0) total += t
                done += d.coerceAtLeast(0)
                when (c.getInt(statusCol)) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val r = finalize(id)
                        if (r.verifying) running = true
                        r.error?.let { failure = it }
                    }
                    DownloadManager.STATUS_FAILED -> failure = tr("Download error (code ${c.getInt(reasonCol)})", "Error de descarga (código ${c.getInt(reasonCol)})")
                    else -> running = true
                }
            }
        }

        return when {
            failure != null -> {
                clear(m)
                DownloadState.Failed(failure!!)
            }
            running -> DownloadState.Downloading(done, total)
            else -> {
                clear(m)
                if (isDownloaded(m)) DownloadState.Downloaded else DownloadState.Failed(tr("Incomplete download", "Descarga incompleta"))
            }
        }
    }

    fun cancel(m: CatalogModel) {
        val ids = activeIds(m)
        if (ids.isNotEmpty()) dm.remove(*ids.toLongArray())
        clear(m)
        modelsDir?.listFiles { f -> f.name.endsWith(".part") && f.name.contains(m.id) }?.forEach { it.delete() }
    }

    fun delete(m: CatalogModel) {
        cancel(m)
        modelFile(m)?.delete()
        mmprojFile(m)?.delete()
    }

    // ---------------------------------------------------------------------

    private fun enqueue(m: CatalogModel, repoPath: String, target: File, dir: File): Long {
        val partName = "${target.name}.part"
        File(dir, partName).delete()
        val url = "https://huggingface.co/${m.repo}/resolve/main/${Uri.encode(repoPath, "/")}?download=true"
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("LATAS · ${m.displayName}")
            .setDescription(repoPath.substringAfterLast('/'))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(appContext, null, "models/$partName")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
        val id = dm.enqueue(request)
        prefs.edit().putString("target_$id", target.absolutePath).putString("url_$id", url).apply()
        return id
    }

    private class Finalized(val verifying: Boolean = false, val error: String? = null)

    /**
     * Moves a finished download to its final name after checking its SHA-256 (in the background: [Integrity]).
     * [Finalized.verifying] is true while that check runs; [Finalized.error] when the file was corrupt (it is deleted).
     */
    private fun finalize(id: Long): Finalized {
        val targetPath = prefs.getString("target_$id", null) ?: return Finalized()
        val target = File(targetPath)
        val part = File("$targetPath.part")
        if (Integrity.isVerifying(target)) return Finalized(verifying = true)
        val error = Integrity.takeFailure(target)
        if (error == null && part.exists() && !target.exists()) {
            if (Integrity.finishDownload(part, target, prefs.getString("url_$id", "").orEmpty())) return Finalized(verifying = true)
        }
        prefs.edit().remove("target_$id").remove("url_$id").apply()
        return Finalized(error = error)
    }

    private fun activeIds(m: CatalogModel): List<Long> =
        prefs.getString(key(m), "").orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }

    private fun clear(m: CatalogModel) {
        prefs.edit().remove(key(m)).apply()
    }

    private fun key(m: CatalogModel) = "ids_${m.id}"

    private fun listRepoGgufFiles(repo: String, subdir: String? = null, extension: String = ".gguf"): List<String> {
        val path = if (subdir == null) "" else "/" + Uri.encode(subdir, "/")
        val req = Request.Builder().url("https://huggingface.co/api/models/$repo/tree/main$path").build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) {
                throw IOException(tr("The repository $repo requires accepting its licence on Hugging Face.", "El repositorio $repo requiere aceptar la licencia en Hugging Face."))
            }
            if (!resp.isSuccessful) throw IOException(tr("Hugging Face answered ${resp.code} for $repo", "Hugging Face respondió ${resp.code} para $repo"))
            val arr = JSONArray(resp.body?.string() ?: "[]")
            return (0 until arr.length())
                .map { arr.getJSONObject(it) }
                .filter { it.optString("type") == "file" }
                .map { it.optString("path") }
                .filter { it.endsWith(extension, ignoreCase = true) }
        }
    }

    /**
     * Picks the file for the first available quantization. A name that ends in exactly
     * "<quant>.gguf" wins over one that merely contains it ("Q4_0" must not pick
     * "Q4_0_4_4" or "IQ4_0"-style variants). With [strict] nothing else is accepted.
     */
    private fun pickFile(candidates: List<String>, preference: List<String>, strict: Boolean = false, extension: String = ".gguf"): String? {
        for (pref in preference) {
            val exact = Regex("(^|[-_./])${Regex.escape(pref)}${Regex.escape(extension)}$", RegexOption.IGNORE_CASE)
            candidates.firstOrNull { exact.containsMatchIn(it.substringAfterLast('/')) }?.let { return it }
            if (!strict) candidates.firstOrNull { it.contains(pref, ignoreCase = true) }?.let { return it }
        }
        return if (strict) null else candidates.firstOrNull()
    }
}
