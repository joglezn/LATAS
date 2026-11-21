// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Text-to-image through stable-diffusion.cpp (liblatas_sd.so), fully on-device. */
class ImageGenerator {

    private val mutex = Mutex()

    private external fun generateImageNative(
        modelPath: String,
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        nThreads: Int,
        taesdPath: String,
        guidance: Float,
        sampler: String,
        scheduler: String,
        llmPath: String,
        vaePath: String,
        gpu: Boolean,
        stepCache: Boolean,
        keepLoaded: Boolean,
        libDir: String,
        upscaler: String,
        upscaleTo: Int,
        outPath: String
    ): String

    private external fun generateNpuNative(
        modelDir: String,
        libDir: String,
        prompt: String,
        negativePrompt: String,
        steps: Int,
        guidance: Float,
        seed: Long,
        sdVersion: Int,
        upscaler: String,
        upscaleTo: Int,
        refineSteps: Int,
        outPath: String
    ): String

    private external fun npuCompiledInNative(): Boolean

    private external fun progressNative(): String

    private external fun releaseNative()

    private external fun coresRestrictedNative(): Boolean

    /** Frees an image model kept loaded between the pictures of a request. */
    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock { if (libraryLoaded) try { releaseNative() } catch (_: Throwable) {} }
    }

    /** The last picture ran while Android allowed only the slow cores. */
    fun coresRestricted(): Boolean = libraryLoaded && try { coresRestrictedNative() } catch (_: Throwable) { false }

    /** What the picture being made is at (polled while [generate] / [generateNpu] run), or null. */
    fun progress(): ImageProgress? = if (!libraryLoaded) null else try {
        val p = progressNative().split('|', limit = 5)
        ImageProgress(p[0].toInt(), p[1].toInt(), p[2].toInt(), p[3].toFloat(), p.getOrElse(4) { "" })
    } catch (_: Throwable) {
        null
    }

    /**
     * Stable Diffusion 1.5 or 2.1 ([sdVersion]) on the Snapdragon NPU (QNN): [modelDir] holds the context
     * binaries, [libDir] the app's native library directory with the QNN runtime.
     */
    suspend fun generateNpu(
        modelDir: File,
        libDir: String,
        prompt: String,
        out: File,
        steps: Int,
        guidance: Float,
        sdVersion: Int = 1,
        /** Null = random. A fixed seed reproduces an image (same prompt, steps and model). */
        seed: Long? = null,
        /** Null = the default for SD 1.5 / 2.1. */
        negativePrompt: String? = null,
        /** Real-ESRGAN upscaler (x4 on the NPU); null = no upscaling. */
        upscaler: File? = null,
        /** Final size per side with an [upscaler]: 1024 or 2048. A ".jpg" [out] is written as JPEG. */
        upscaleTo: Int = 1024,
        /** Extra low-noise "restart" steps after sampling (0 = off); about +25% time for ~10. */
        refineSteps: Int = 0,
        /** Add the default guard (no invented or floating objects, consistent anatomy) to the negative prompt. */
        guarded: Boolean = true,
        /** Also add realistic human proportions (photographic requests, not anime / fantasy). */
        realistic: Boolean = true
    ): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!libraryLoaded) {
                return@withLock Result.failure(IllegalStateException("La librería de imágenes no está disponible en esta compilación."))
            }
            try {
                out.parentFile?.mkdirs()
                val res = generateNpuNative(
                    modelDir = modelDir.absolutePath,
                    libDir = libDir,
                    prompt = prompt,
                    negativePrompt = withDefaults(negativePrompt, NPU_NEGATIVE_PROMPT, guarded, realistic),
                    steps = steps,
                    guidance = guidance,
                    seed = seed ?: (System.currentTimeMillis() and 0x7fffffff),
                    sdVersion = sdVersion,
                    upscaler = upscaler?.absolutePath ?: "",
                    upscaleTo = if (upscaler != null) upscaleTo else 0,
                    refineSteps = refineSteps,
                    outPath = out.absolutePath
                )
                if (res == "OK" && out.exists() && out.length() > 0) Result.success(out)
                else Result.failure(IllegalStateException(res.removePrefix("ERROR: ")))
            } catch (t: Throwable) {
                Result.failure(IllegalStateException(t.message ?: t.toString()))
            }
        }
    }

    /**
     * Generates one PNG into [out]. The model is loaded for this call only and freed
     * afterwards, so the LLM keeps the RAM the rest of the time.
     */
    suspend fun generate(
        modelFile: File,
        prompt: String,
        out: File,
        size: Int = 512,
        steps: Int = 4,
        /** Tiny autoencoder for fast decoding; null = full VAE (slow, decoded in tiles). */
        decoder: File? = null,
        seed: Long? = null,
        negativePrompt: String? = null,
        guarded: Boolean = true,
        realistic: Boolean = true,
        /** Classifier-free guidance: 1 = off (the negative prompt is then ignored); > 1 doubles the work per step. */
        guidance: Float = 1.0f,
        sampler: String = "euler_a",
        scheduler: String = "sgm_uniform",
        /** Text encoder and VAE files of a model in parts (Z-Image); null for single-file checkpoints. */
        textEncoder: File? = null,
        vae: File? = null,
        /** Run the diffusion model on the GPU (OpenCL). */
        gpu: Boolean = false,
        /** Reuse work between similar steps (diffusion transformers only, e.g. Z-Image). */
        stepCache: Boolean = false,
        /** More pictures follow in this request: keep the model loaded (call [release] afterwards). */
        keepLoaded: Boolean = false,
        /** App native library dir (QNN runtime) and Real-ESRGAN model, to upscale on the NPU; null = no upscaling. */
        libDir: String = "",
        upscaler: File? = null,
        upscaleTo: Int = 1024
    ): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!libraryLoaded) {
                return@withLock Result.failure(IllegalStateException("La librería de imágenes no está disponible en esta compilación."))
            }
            try {
                out.parentFile?.mkdirs()
                val res = generateImageNative(
                    modelPath = modelFile.absolutePath,
                    prompt = prompt,
                    negativePrompt = withDefaults(negativePrompt, NEGATIVE_PROMPT, guarded, realistic),
                    width = size,
                    height = size,
                    steps = steps,
                    seed = seed ?: (System.currentTimeMillis() and 0x7fffffff),
                    // Performance cores only (5 on this phone), like the LLM: with all 8 threads the
                    // slow efficiency cores make every other thread wait (UNet steps took 74-103 s).
                    nThreads = com.localai.latas.llama.LlamaApiClient.recommendedThreads(),
                    taesdPath = decoder?.takeIf { it.exists() }?.absolutePath ?: "",
                    guidance = guidance,
                    sampler = sampler,
                    scheduler = scheduler,
                    llmPath = textEncoder?.absolutePath ?: "",
                    vaePath = vae?.absolutePath ?: "",
                    gpu = gpu,
                    stepCache = stepCache,
                    keepLoaded = keepLoaded,
                    libDir = libDir,
                    upscaler = upscaler?.absolutePath ?: "",
                    upscaleTo = if (upscaler != null) upscaleTo else 0,
                    outPath = out.absolutePath
                )
                if (res == "OK" && out.exists() && out.length() > 0) Result.success(out)
                else Result.failure(IllegalStateException(res.removePrefix("ERROR: ")))
            } catch (t: Throwable) {
                Result.failure(IllegalStateException(t.message ?: t.toString()))
            }
        }
    }

    companion object {
        /** The user's negative prompt is added to the default one, so hands/faces protection is never lost. */
        private fun withDefaults(user: String?, default: String, guarded: Boolean, realistic: Boolean) =
            listOfNotNull(
                default,
                com.localai.latas.bot.RealismGuard.NEGATIVE_ALWAYS.takeIf { guarded },
                com.localai.latas.bot.RealismGuard.NEGATIVE_REALISTIC.takeIf { guarded && realistic },
                user?.takeIf { it.isNotBlank() }
            ).joinToString(", ")

        private const val NEGATIVE_PROMPT = "blurry, low quality, deformed, text, watermark, bad anatomy, extra arms, extra legs, " +
            "extra limbs, duplicate limbs, multiple heads, bad hands, extra fingers, mutated hands, conjoined"

        /** SD 1.5 uses classifier-free guidance, so a rich negative prompt really steers it (the Turbo models do not). */
        private const val NPU_NEGATIVE_PROMPT =
            "lowres, bad anatomy, bad hands, mutated hands, poorly drawn hands, extra fingers, fused fingers, " +
                "extra arms, extra legs, third arm, third leg, duplicate limbs, multiple heads, conjoined, " +
                "missing fingers, too many fingers, extra limbs, extra arms, extra legs, malformed limbs, " +
                "deformed, disfigured, poorly drawn face, ugly face, asymmetrical eyes, cross-eyed, bad proportions, " +
                "long neck, cropped, out of frame, worst quality, low quality, jpeg artifacts, blurry, " +
                "text, watermark, signature"

        /** True if liblatas_sd.so was built against the QNN SDK (NPU engine compiled in). */
        fun npuCompiledIn(): Boolean = libraryLoaded && try {
            ImageGenerator().npuCompiledInNative()
        } catch (_: Throwable) {
            false
        }

        private val libraryLoaded: Boolean by lazy {
            try {
                System.loadLibrary("latas_sd")
                true
            } catch (t: Throwable) {
                android.util.Log.e("ImageGenerator", "No se pudo cargar liblatas_sd: ${t.message}")
                false
            }
        }
    }
}

/** Stage of the picture being made: see progress.h (0 idle, 1 loading, 2 sampling, 3 decoding, 4 upscaling). */
data class ImageProgress(
    val stage: Int,
    val step: Int,
    val steps: Int,
    val secPerStep: Float,
    /** Where it runs, in words: "CPU, 5 núcleos rápidos", "GPU (OpenCL)", "NPU", or a warning. */
    val info: String = ""
) {
    companion object {
        const val IDLE = 0
        const val LOADING = 1
        const val SAMPLING = 2
        const val DECODING = 3
        const val UPSCALING = 4
    }
}
