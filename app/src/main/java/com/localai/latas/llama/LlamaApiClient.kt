// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import com.localai.latas.L10n
import com.localai.latas.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.json.JSONArray
import java.io.File

/** Where the text model's layers are offloaded. */
enum class Accel(val code: Int) {
    CPU(0),
    /** Adreno GPU through OpenCL. */
    GPU(1),
    /** Hexagon NPU through llama.cpp's ggml-hexagon backend. */
    NPU(2)
}

class LlamaApiClient {

    private val inferenceMutex = Mutex()

    private external fun loadModelNative(
        modelPath: String,
        mmprojPath: String?,
        nCtx: Int,
        nThreads: Int,
        nGpuLayers: Int,
        accel: Int,
        libDir: String,
        npuSessions: Int
    ): String

    private external fun formatChatNative(
        roles: Array<String>,
        contents: Array<String>
    ): String

    private external fun setSamplingNative(topP: Float, topK: Int, minP: Float, repeatPenalty: Float, seed: Long)
    private external fun generateNative(prompt: String, maxTokens: Int, temperature: Float): String
    private external fun generateStreamNative(prompt: String, maxTokens: Int, temperature: Float, listener: TokenListener): String

    private external fun generateWithImageNative(
        promptWithMediaMarker: String,
        imagePath: String,
        maxTokens: Int,
        temperature: Float
    ): String

    private external fun unloadModelNative()
    private external fun setLanguageNative(spanish: Boolean)
    private external fun contextSizeNative(): Int
    private external fun visionReasonNative(): String
    private external fun setForceVisionNative(v: Boolean)

    /** Tells the native code which language its messages use (English by default, Spanish on a Spanish phone). */
    private fun syncLanguage() { try { setLanguageNative(L10n.isSpanish()) } catch (_: Throwable) {} }

    /** Context size (tokens) of the loaded model, 0 without one. */
    /** Why vision is not active although it was asked for (empty: it is active, or it was not asked for). */
    /** Keep vision even when the free RAM is short (read at the next model load). */
    fun setForceVision(v: Boolean) { try { setForceVisionNative(v) } catch (_: Throwable) {} }

    fun visionReason(): String = try { visionReasonNative() } catch (_: Throwable) { "" }

    fun contextSize(): Int = try { contextSizeNative() } catch (_: Throwable) { 0 }

    private external fun setCpuBusyNative(busy: Boolean): Int

    private external fun cpuNoteNative(): String

    /** Warning when Android only lets the app use the slow cores, or "". */
    fun cpuNote(): String = try {
        cpuNoteNative()
    } catch (_: Throwable) {
        ""
    }

    /** Leave one performance core free while something else (a big download) needs the CPU. */
    fun setCpuBusy(busy: Boolean): Int = try {
        setCpuBusyNative(busy)
    } catch (_: Throwable) {
        0
    }
    private external fun isModelLoadedNative(): Boolean
    private external fun isVisionLoadedNative(): Boolean
    private external fun backendInfoNative(): String
    private external fun lastStatsNative(): String
    private external fun benchNative(nPrompt: Int, nGen: Int): String

    suspend fun loadModel(
        modelPath: String,
        mmprojPath: String? = null,
        nCtx: Int = 4096,
        nThreads: Int = recommendedThreads(),
        /** Device for the offloaded layers; CPU keeps everything on the CPU. */
        accel: Accel = Accel.CPU,
        /** App native library directory (the NPU loads its kernels from there). */
        libDir: String = "",
        /** Virtual NPU sessions the chip allows (1 on Hexagon V73, the Snapdragon 8 Gen 2). */
        npuSessions: Int = 1
    ): Result<String> = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            // 99 = every layer; native code falls back to the CPU if the device fails.
            val layers = if (accel == Accel.CPU) 0 else 99
            syncLanguage()
            val res = loadModelNative(modelPath, mmprojPath, nCtx, nThreads, layers, accel.code, libDir, npuSessions)
            if (res == "OK" || res == "OK_NO_VISION") loadedModelName = File(modelPath).nameWithoutExtension
            if (res == "OK" || res == "OK_NO_VISION") Result.success(res)
            else Result.failure(IllegalStateException(res))
        }
    }

    /** Sampling besides the temperature. The defaults must match `latas::Sampling` in llama_engine.h; [seed] < 0 is random. Values are clamped. */
    data class Sampling(val topP: Float = 0.9f, val topK: Int = 40, val minP: Float = 0.05f, val repeatPenalty: Float = 1.1f, val seed: Long = -1L)

    /** Sends [this] to the engine; call it under [inferenceMutex], right before generating. */
    private fun Sampling.pushToEngine() = setSamplingNative(topP.coerceIn(0.05f, 1f), topK.coerceIn(0, 200), minP.coerceIn(0f, 1f), repeatPenalty.coerceIn(1f, 2f), seed)

    suspend fun generateChatCompletion(
        messages: JSONArray,
        maxTokens: Int = 384,
        temperature: Float = 0.7f,
        sampling: Sampling = Sampling()
    ): String = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            if (!isModelLoadedNative()) {
                return@withLock tr("⚠️ The model is not loaded in memory. Start the server in the LATAS app.", "⚠️ El modelo no está cargado en memoria. Inicia el servidor en la app LATAS.")
            }
            val formattedPrompt = applyNativeChatTemplate(messages)
            syncLanguage()
            sampling.pushToEngine()
            generateNative(formattedPrompt, maxTokens, temperature).trim()
        }
    }

    /**
     * Like [generateChatCompletion], but [onPiece] receives the clean text piece by piece while the model writes it (it runs on the
     * generation thread: keep it short). Cancelling the coroutine, or [onPiece] returning false, stops the generation.
     * Returns the whole text, as the other call does.
     */
    suspend fun generateChatCompletionStream(
        messages: JSONArray,
        maxTokens: Int = 384,
        temperature: Float = 0.7f,
        sampling: Sampling = Sampling(),
        onPiece: (String) -> Boolean
    ): String = withContext(Dispatchers.IO) {
        val job = coroutineContext[kotlinx.coroutines.Job]
        inferenceMutex.withLock {
            if (!isModelLoadedNative()) {
                return@withLock tr("⚠️ The model is not loaded in memory. Start the server in the LATAS app.", "⚠️ El modelo no está cargado en memoria. Inicia el servidor en la app LATAS.")
            }
            val formattedPrompt = applyNativeChatTemplate(messages)
            syncLanguage()
            sampling.pushToEngine()
            generateStreamNative(formattedPrompt, maxTokens, temperature, TokenListener { piece ->
                (job?.isActive != false) && onPiece(piece)
            }).trim()
        }
    }

    suspend fun generateVisionCompletion(
        messages: JSONArray,
        imagePath: String,
        maxTokens: Int = 384,
        temperature: Float = 0.5f
    ): String = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            if (!isModelLoadedNative()) {
                return@withLock tr("⚠️ The model is not loaded in memory.", "⚠️ El modelo no está cargado en memoria.")
            }
            val formattedPrompt = applyNativeChatTemplate(messages)
            syncLanguage()
            Sampling().pushToEngine()
            val small = downscaledCopy(imagePath)
            try {
                generateWithImageNative(formattedPrompt, small ?: imagePath, maxTokens, temperature).trim()
            } finally {
                small?.let { File(it).delete() }
            }
        }
    }

    /**
     * Phone photos are 4000x3000 or more: the vision encoder only needs about 1024 px on the long side, and a very large picture can fail to be
     * prepared (error code 2). Returns the path of a smaller JPEG copy (cache dir) when the picture is bigger than that, or null to use the original.
     */
    private fun downscaledCopy(path: String): String? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (longSide <= 1280) return null
            var sample = 1
            while (longSide / (sample * 2) >= 1280) sample *= 2
            val bmp = android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scale = 1280f / maxOf(bmp.width, bmp.height)
            val out = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
            val f = File.createTempFile("vis", ".jpg", File(path).parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp"))
            f.outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            f.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    fun isLoaded(): Boolean = isModelLoadedNative()

    fun isVisionLoaded(): Boolean = isVisionLoadedNative()

    /** File name (no extension) of the loaded model, for the speed line. */
    @Volatile private var loadedModelName: String = ""
    fun modelName(): String = loadedModelName

    /** "libre 4.5 GB, swap 1.8 GB": what the phone has left, which explains many slow runs. */
    private fun memoryNote(): String {
        return try {
            val kb = File("/proc/meminfo").readLines().associate { l ->
                l.substringBefore(':') to (l.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0L)
            }
            val avail = (kb["MemAvailable"] ?: 0L) / 1048576.0
            val swap = ((kb["SwapTotal"] ?: 0L) - (kb["SwapFree"] ?: 0L)) / 1048576.0
            String.format(java.util.Locale.US, tr("Free RAM %.1f GB, swap %.1f GB", "RAM libre %.1f GB, swap %.1f GB"), avail, swap)
        } catch (_: Exception) {
            ""
        }
    }

    /** One line with the speed of the last reply and where it ran, or "" if there is nothing to report yet. */
    fun speedLine(): String {
        val p = lastStatsNative().split('|')
        if (p.size < 4) return ""
        val promptTokens = p[0].toIntOrNull() ?: 0
        val promptSecs = p[1].toDoubleOrNull() ?: 0.0
        val genTokens = p[2].toIntOrNull() ?: 0
        val genSecs = p[3].toDoubleOrNull() ?: 0.0
        if (genTokens <= 0 || genSecs <= 0.0) return ""
        val device = backendInfo().substringBefore(" (").ifBlank { "?" }
        val line = String.format(
            java.util.Locale.US, tr("⏱ %d tokens · %.1f tok/s · prompt %d tokens in %.1f s · %s", "⏱ %d tokens · %.1f tok/s · prompt %d tokens en %.1f s · %s"),
            genTokens, genTokens / genSecs, promptTokens, promptSecs, device
        )
        val extra = listOf(loadedModelName.take(40), memoryNote()).filter { it.isNotBlank() }.joinToString(" · ")
        val note = cpuNote().takeIf { it.isNotBlank() }?.let { "\n⚠️ $it" } ?: ""
        return (if (extra.isBlank()) line else "$line\n📦 $extra") + note
    }

    /** Where the loaded model runs: "GPU (OpenCL)", "CPU" or "CPU (reason the GPU was not used)". */
    fun backendInfo(): String = backendInfoNative()

    /** Fixed synthetic benchmark (prompt processing + generation) on the loaded model. */
    suspend fun bench(nPrompt: Int = 512, nGen: Int = 64): Result<String> = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            syncLanguage()
            val res = benchNative(nPrompt, nGen)
            if (res.startsWith("ERROR")) Result.failure(IllegalStateException(res.removePrefix("ERROR: ")))
            else Result.success(res)
        }
    }

    fun unload() {
        unloadModelNative()
    }

    private fun applyNativeChatTemplate(messages: JSONArray): String {
        val roles = Array(messages.length()) { i ->
            messages.getJSONObject(i).optString("role", "user")
        }
        val contents = Array(messages.length()) { i ->
            messages.getJSONObject(i).optString("content", "")
        }
        return formatChatNative(roles, contents)
    }

    companion object {

        /** Loads the native library (see the init block) without creating a client: the embeddings of the document search use it too. */
        @JvmStatic fun ensureNativeLoaded() {}

        /** CPU features every build needs (see llama_subproject/CMakeLists.txt). */
        private val BASE_CPU_FEATURES = listOf("asimddp", "fphp", "asimdhp")

        init {
            // Without this check an older CPU would crash with SIGILL on the first matmul.
            val missing = missingCpuFeatures(BASE_CPU_FEATURES)
            if (missing.isNotEmpty()) {
                throw UnsupportedOperationException(
                    tr("Incompatible CPU: missing instructions ${missing.joinToString()} (an ARMv8.2+ processor with dotprod and fp16 is required, e.g. Snapdragon 855 or newer).",
                        "CPU no compatible: faltan instrucciones ${missing.joinToString()} (se requiere un procesador ARMv8.2+ con dotprod y fp16, p. ej. Snapdragon 855 o superior).")
                )
            }
            // The faster build uses i8mm (ARMv8.6+); phones without it get the same engine compiled without it.
            System.loadLibrary(if (missingCpuFeatures(listOf("i8mm")).isEmpty()) "latas_llama" else "latas_llama_compat")
        }

        private fun missingCpuFeatures(required: List<String>): List<String> {
            val features = try {
                File("/proc/cpuinfo").readLines()
                    .filter { it.startsWith("Features") }
                    .map { line -> line.substringAfter(':').trim().split(Regex("\\s+")).toSet() }
            } catch (_: Exception) {
                return emptyList() // Can't tell: don't block.
            }
            if (features.isEmpty()) return emptyList()
            // Every core must support them, since threads can be scheduled anywhere.
            return required.filter { f -> features.any { f !in it } }
        }

        /**
         * Token generation is memory-bandwidth bound, and the small efficiency
         * cores slow everyone down (threads wait for the slowest one). Use only
         * the performance/prime cores: every core faster than the slowest cluster.
         */
        fun recommendedThreads(): Int {
            val cpuCount = Runtime.getRuntime().availableProcessors()
            val maxFreqs = (0 until cpuCount).mapNotNull { i ->
                try {
                    File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
                } catch (_: Exception) {
                    null
                }
            }
            if (maxFreqs.size != cpuCount || maxFreqs.distinct().size < 2) {
                return cpuCount.coerceIn(1, 4)
            }
            val slowest = maxFreqs.minOrNull() ?: return 4
            return maxFreqs.count { it > slowest }.coerceIn(2, 8)
        }
    }
}

/** Called from native code (generateStreamNative) with each piece of clean text; false stops the generation. Name kept in proguard-rules.pro. */
fun interface TokenListener {
    fun onToken(piece: String): Boolean
}
