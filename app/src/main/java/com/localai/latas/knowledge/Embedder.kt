// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.content.Context
import android.util.Log
import com.localai.latas.Integrity
import com.localai.latas.llama.LlamaApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * The embeddings model of the "semantic search" of the offline documents: EmbeddingGemma 2 (Google DeepMind, Apache-2.0), Q8_0, 310 MB.
 * It is downloaded once from Hugging Face (fixed commit and fixed SHA-256, like the other pinned downloads), runs on the CPU with its own
 * llama.cpp context, and is freed a short while after its last use. The chat model is not touched.
 */
object Embedder {
    private const val TAG = "Embedder"

    const val REPO = "ggml-org/embeddinggemma-2-GGUF"
    const val COMMIT = "6ea3e3a309d12a4779cfda98b8c19800d2d5da71"
    const val FILE = "embeddinggemma-2-Q8_0.gguf"
    const val SIZE = 309_855_456L
    const val SHA256 = "2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135"
    const val URL = "https://huggingface.co/$REPO/resolve/$COMMIT/$FILE"
    /** Number of values of a vector (matches [DenseIndex.FORMAT] 1). */
    const val DIM = 768

    /** Prefixes the model was trained with: a question and a passage are not written the same way. */
    private const val QUERY_PREFIX = "task: search result | query: "
    private const val DOC_PREFIX = "title: none | text: "

    /** Seconds the model stays in memory after its last use. */
    private const val IDLE_SECONDS = 90L

    private external fun loadNative(path: String, threads: Int): String
    private external fun isLoadedNative(): Boolean
    private external fun dimNative(): Int
    private external fun embedNative(text: String): FloatArray?
    private external fun unloadNative()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private var idleJob: Job? = null
    @Volatile private var lastUse = 0L

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun modelFile(context: Context): File = File(File(context.applicationContext.filesDir, "embeddings"), FILE)

    /** True when the model file is complete (a partial download is a ".part" file and does not count). */
    fun isInstalled(context: Context): Boolean = modelFile(context).let { it.exists() && it.length() == SIZE }

    /** Whether the native library can be used (a phone without the CPU features of the engine cannot). */
    private fun nativeOk(): Boolean = try { LlamaApiClient.ensureNativeLoaded(); true } catch (e: Throwable) { Log.w(TAG, "native library unavailable: ${e.message}"); false }

    /**
     * Downloads the model (about 310 MB), resuming a partial file, and checks its SHA-256 against the pinned one. [onProgress] gets the bytes
     * so far. A file that does not match is deleted, so a damaged or altered model is never loaded.
     */
    suspend fun download(context: Context, onProgress: (Long) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        val dest = modelFile(context)
        if (isInstalled(context)) return@withContext Result.success(dest)
        val part = File(dest.parentFile, "$FILE.part")
        try {
            dest.parentFile?.mkdirs()
            var have = if (part.exists()) part.length() else 0L
            if (have > SIZE) { part.delete(); have = 0L }
            if (have < SIZE) {
                val req = Request.Builder().url(URL).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
                http.newCall(req).execute().use { resp ->
                    if (resp.code == 200 && have > 0) { part.delete(); have = 0L }   // the server ignored the range: start again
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
            dest.delete()
            if (!part.renameTo(dest)) throw IOException("the model could not be saved")
            Result.success(dest)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteModel(context: Context) {
        scope.launch { lock.withLock { runCatching { if (nativeOk() && isLoadedNative()) unloadNative() } } }
        modelFile(context).parentFile?.listFiles()?.forEach { it.delete() }
    }

    /**
     * Runs [block] with the model loaded (loading it if needed); it is freed [IDLE_SECONDS] after the last use. Returns null when the model is
     * not installed or cannot be loaded. Only one use at a time.
     */
    suspend fun <T> use(context: Context, block: suspend () -> T): T? = withContext(Dispatchers.Default) {
        if (!isInstalled(context) || !nativeOk()) return@withContext null
        lock.withLock {
            if (!isLoadedNative()) {
                val threads = LlamaApiClient.recommendedThreads().coerceIn(1, 4)
                val res = loadNative(modelFile(context).absolutePath, threads)
                if (res.isNotEmpty()) { Log.w(TAG, res); return@withLock null }
            }
            try { block() } finally { lastUse = System.currentTimeMillis(); scheduleUnload() }
        }
    }

    private fun scheduleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_SECONDS * 1000)
            lock.withLock { if (System.currentTimeMillis() - lastUse >= IDLE_SECONDS * 1000 - 500) runCatching { unloadNative() } }
        }
    }

    /** The vector of a question. Call inside [use]. */
    fun embedQuery(text: String): FloatArray? = embedNative(QUERY_PREFIX + text.take(1000))?.takeIf { it.size == DIM }

    /** The vector of a piece of a document. Call inside [use]. */
    fun embedDocument(text: String): FloatArray? = embedNative(DOC_PREFIX + text.take(1800))?.takeIf { it.size == DIM }
}
