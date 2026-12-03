// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import com.localai.latas.L10n
import com.localai.latas.tr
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
        initPath: String,
        strength: Float,
        outPath: String,
        count: Int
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
        refinePasses: Int,
        initEncoder: String,
        initRgb: String,
        strength: Float,
        outPath: String,
        keepLoaded: Boolean,
        schedule: Int,
        count: Int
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
    private external fun setLanguageNative(spanish: Boolean)
    private fun syncLanguage() { try { setLanguageNative(L10n.isSpanish()) } catch (_: Throwable) {} }

    fun coresRestricted(): Boolean = libraryLoaded && try { coresRestrictedNative() } catch (_: Throwable) { false }

    /** What the picture being made is at (polled while [generate] / [generateNpu] run), or null. */
    fun progress(): ImageProgress? = if (!libraryLoaded) null else try {
        val p = progressNative().split('|', limit = 7)
        ImageProgress(p[0].toInt(), p[1].toInt(), p[2].toInt(), p[3].toFloat(), p.getOrElse(6) { "" },
            batchIndex = p.getOrNull(4)?.toIntOrNull() ?: 0, batchTotal = p.getOrNull(5)?.toIntOrNull() ?: 1)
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
        /** How many of those passes, 1-20 (each from a slightly lower noise level). */
        refinePasses: Int = 1,
        /** Add the default guard (no invented or floating objects, consistent anatomy) to the negative prompt. */
        guarded: Boolean = true,
        /** Also add realistic human proportions (photographic requests, not anime / fantasy). */
        realistic: Boolean = true,
        /** A photo to start from: needs the NPU VAE [encoder] (a separate download). Cut to a square, 512 px. */
        initImage: File? = null,
        encoder: File? = null,
        /** Side of the square photo given to the encoder: 512 for SD 1.x / 2.1, 768 or 1024 for NPU XL (the model's size). */
        initSize: Int = 512,
        /** NPU, with [initImage]: how long the faces found in the photo stay pinned, 0..1 (see [FaceKeep.amount]); 0 = not at all. */
        keepFaces: Float = 0f,
        /** With [initImage]: 0 keeps the photo, 1 ignores it. */
        strength: Float = 0.6f,
        /** More pictures of the request follow: the NPU networks and the prompt's embeddings stay loaded for them (freed by [release]). Ignored when starting from a photo. */
        keepLoaded: Boolean = false,
        /** NPU XL only: 0 = the default schedule (Align Your Steps), 1 = AYS, 2 = evenly spaced timesteps (`/img --sched uniform`). */
        schedule: Int = 0,
        /** NPU XL only: that many pictures from one load of the networks and one encoding of the prompt, as [batchPath] files added to [batchOut]. */
        count: Int = 1,
        batchOut: MutableList<File>? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!libraryLoaded) {
                return@withLock Result.failure(IllegalStateException(tr("The image library is not available in this build.", "La librería de imágenes no está disponible en esta compilación.")))
            }
            com.localai.latas.bot.ContentGuard.checkImage(prompt, initImage != null)?.let {
                return@withLock Result.failure(IllegalStateException(com.localai.latas.bot.ContentGuard.refusal(it)))
            }
            val rawInit = if (initImage != null && encoder != null) File(out.parentFile ?: File("."), "init_${System.nanoTime()}.rgb") else null
            try {
                out.parentFile?.mkdirs()
                // A wide or tall photo is fitted between blurred bands (loadSquare); the picture is cropped back to the photo's shape afterwards, so nothing is lost.
                var cropRect: FloatArray? = null
                if (initImage != null && rawInit != null) {
                    cropRect = prepareInitFit(initImage, initSize, rawInit, keepFaces)
                        ?: return@withLock Result.failure(IllegalStateException(tr("The starting photo could not be read.", "No se pudo leer la foto de partida.")))
                }
                syncLanguage()
                val res = generateNpuNative(
                    modelDir = modelDir.absolutePath,
                    libDir = libDir,
                    prompt = prompt,
                    negativePrompt = NegativePrompt.build(
                        negativePrompt, NPU_NEGATIVE_PROMPT,
                        com.localai.latas.bot.RealismGuard.NEGATIVE_ALWAYS.takeIf { guarded },
                        com.localai.latas.bot.RealismGuard.NEGATIVE_REALISTIC.takeIf { guarded && realistic },
                        com.localai.latas.bot.ContentGuard.negativeText()),
                    steps = steps,
                    guidance = guidance,
                    seed = seed ?: (System.currentTimeMillis() and 0x7fffffff),
                    sdVersion = sdVersion,
                    upscaler = upscaler?.absolutePath ?: "",
                    upscaleTo = if (upscaler != null) upscaleTo else 0,
                    refineSteps = refineSteps,
                    refinePasses = refinePasses.coerceIn(1, 20),
                    initEncoder = if (rawInit != null) encoder!!.absolutePath else "",
                    initRgb = rawInit?.absolutePath ?: "",
                    strength = strength.coerceIn(0.05f, 1f),
                    outPath = out.absolutePath,
                    keepLoaded = keepLoaded,
                    schedule = schedule,
                    count = count.coerceAtLeast(1)
                )
                val files = (0 until count.coerceAtLeast(1)).map { batchPath(out, it, count) }
                if (res == "OK" && files.all { it.exists() && it.length() > 0 }) {
                    cropRect?.takeIf { it[2] < 0.99f || it[3] < 0.99f }?.let { r -> files.forEach { cropToRect(it, r) } }
                    batchOut?.addAll(files)
                    Result.success(files.first())
                } else {
                    files.forEach { it.delete() }
                    Result.failure(IllegalStateException(res.removePrefix("ERROR: ")))
                }
            } catch (t: Throwable) {
                Result.failure(IllegalStateException(t.message ?: t.toString()))
            } finally {
                rawInit?.delete()
                rawInit?.let { File(it.path + ".mask").delete() }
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
        upscaleTo: Int = 1024,
        /** A photo to start from (image-to-image): cut to a square and scaled to [size]. null = draw from nothing. */
        initImage: File? = null,
        /** With [initImage]: 0 keeps the photo, 1 ignores it; around 0.5-0.7 changes it while keeping its composition. */
        strength: Float = 0.6f,
        /**
         * More than 1: that many pictures (seeds seed, seed+1, …) from ONE load of the model and ONE encoding of the prompt. They are
         * written as [batchPath] files and all of them are added to [batchOut]; the result is the first one.
         */
        count: Int = 1,
        batchOut: MutableList<File>? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!libraryLoaded) {
                return@withLock Result.failure(IllegalStateException(tr("The image library is not available in this build.", "La librería de imágenes no está disponible en esta compilación.")))
            }
            com.localai.latas.bot.ContentGuard.checkImage(prompt, initImage != null)?.let {
                return@withLock Result.failure(IllegalStateException(com.localai.latas.bot.ContentGuard.refusal(it)))
            }
            val rawInit = initImage?.let { File(out.parentFile ?: File("."), "init_${System.nanoTime()}.rgb") }
            try {
                out.parentFile?.mkdirs()
                if (initImage != null && rawInit != null && !prepareInit(initImage, size, rawInit)) {
                    return@withLock Result.failure(IllegalStateException(tr("The starting picture could not be read.", "No se pudo leer la imagen de partida.")))
                }
                syncLanguage()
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
                    initPath = rawInit?.absolutePath ?: "",
                    strength = strength.coerceIn(0.05f, 1f),
                    outPath = out.absolutePath,
                    count = count.coerceAtLeast(1)
                )
                val files = (0 until count.coerceAtLeast(1)).map { batchPath(out, it, count) }
                if (res == "OK" && files.all { it.exists() && it.length() > 0 }) {
                    batchOut?.addAll(files)
                    Result.success(files.first())
                } else {
                    files.forEach { it.delete() }
                    Result.failure(IllegalStateException(res.removePrefix("ERROR: ")))
                }
            } catch (t: Throwable) {
                Result.failure(IllegalStateException(t.message ?: t.toString()))
            } finally {
                rawInit?.delete()
                rawInit?.let { File(it.path + ".mask").delete() }
            }
        }
    }

    companion object {
        /** File of picture [index] of a batch of [count]: "name_<index>.ext" (the file itself with a single picture); same rule as the native code. */
        fun batchPath(out: File, index: Int, count: Int): File {
            if (count <= 1) return out
            val name = out.name
            val dot = name.lastIndexOf('.')
            val tagged = if (dot < 0) "${name}_$index" else "${name.substring(0, dot)}_$index${name.substring(dot)}"
            return File(out.parentFile, tagged)
        }

        /**
         * Writes [photo] as raw RGB ([size] x [size] x 3 bytes) for the image engine: turned upright by its EXIF
         * orientation, cut to a centred square and scaled. False if it cannot be read.
         */
        fun prepareInit(photo: File, size: Int, rawOut: File, keepFaces: Float = 0f): Boolean = try {
            val scaled = loadSquare(photo, size) ?: throw IllegalStateException("decode")
            File(rawOut.path + ".mask").delete()
            if (keepFaces > 0f) {
                // faces of the photo to leave alone (NPU engine: pinned in latent space); none found = nothing written
                FaceKeep.mask(scaled, size / 8)?.let {
                    FaceKeep.write(it, keepFaces, File(rawOut.path + ".mask"))
                    android.util.Log.i("ImageGenerator", "face keeping: ${it.count { v -> v > 0.5f }} of ${it.size} latent positions pinned")
                }
            }
            val px = IntArray(size * size)
            scaled.getPixels(px, 0, size, 0, 0, size, size)
            val rgb = ByteArray(size * size * 3)
            for (i in px.indices) {
                rgb[i * 3] = ((px[i] shr 16) and 0xff).toByte()
                rgb[i * 3 + 1] = ((px[i] shr 8) and 0xff).toByte()
                rgb[i * 3 + 2] = (px[i] and 0xff).toByte()
            }
            rawOut.writeBytes(rgb)
            scaled.recycle()
            true
        } catch (_: Throwable) {
            false
        }

        /** [photo] upright (EXIF), cut to a centred square and scaled to [size]; null if it cannot be read. */
        /** Width and height of [photo] as it is shown (EXIF rotation applied), or null if it cannot be read. */
        fun photoSize(photo: File): Pair<Int, Int>? = try {
            val b = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(photo.absolutePath, b)
            val turned = when (android.media.ExifInterface(photo.absolutePath).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90, android.media.ExifInterface.ORIENTATION_ROTATE_270 -> true
                else -> false
            }
            if (b.outWidth <= 0) null else if (turned) b.outHeight to b.outWidth else b.outWidth to b.outHeight
        } catch (_: Throwable) { null }

        /**
         * Where the whole photo sits inside a square picture of side [size] when [loadSquare] fitted it between blurred bands (a wide or tall photo):
         * a rectangle inset by 2 px so no band shows. Null when the photo was cropped to a square instead (nearly square photos).
         */
        fun fittedRect(photo: File, size: Int): android.graphics.Rect? {
            val (w, h) = photoSize(photo) ?: return null
            val side = minOf(w, h); val long = maxOf(w, h)
            if (long.toFloat() / side <= 1.12f) return null
            val scale = size.toFloat() / long
            val cw = (w * scale).toInt(); val ch = (h * scale).toInt()
            val l = (size - cw) / 2; val t = (size - ch) / 2
            return android.graphics.Rect(l + 2, t + 2, l + cw - 2, t + ch - 2)
        }

        /** Like [prepareInit], and returns where the photo sits in the square picture as fractions (left, top, width, height); (0, 0, 1, 1) when it was cropped to a square. Null if it cannot be read. */
        fun prepareInitFit(photo: File, size: Int, rawOut: File, keepFaces: Float = 0f): FloatArray? {
            if (!prepareInit(photo, size, rawOut, keepFaces)) return null
            val r = fittedRect(photo, size) ?: return floatArrayOf(0f, 0f, 1f, 1f)
            return floatArrayOf(r.left.toFloat() / size, r.top.toFloat() / size, r.width().toFloat() / size, r.height().toFloat() / size)
        }

        /** Keeps the part [r] (left, top, width, height as fractions) of the picture in [file], same format (PNG, or JPEG for .jpg). */
        private fun cropToRect(file: File, r: FloatArray) {
            try {
                val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return
                val x = Math.round(r[0] * bmp.width).coerceIn(0, bmp.width - 1)
                val y = Math.round(r[1] * bmp.height).coerceIn(0, bmp.height - 1)
                val cw = Math.round(r[2] * bmp.width).coerceIn(1, bmp.width - x)
                val ch = Math.round(r[3] * bmp.height).coerceIn(1, bmp.height - y)
                val c = android.graphics.Bitmap.createBitmap(bmp, x, y, cw, ch)
                java.io.FileOutputStream(file).use {
                    if (file.name.endsWith(".jpg")) c.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it)
                    else c.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            } catch (t: Throwable) {
                android.util.Log.w("ImageGenerator", "could not crop the picture back to the photo's shape", t)
            }
        }

        /** [photo] upright (EXIF applied), scaled down so its long side is at most [maxLong] (never up); null if it cannot be read. */
        fun loadUpright(photo: File, maxLong: Int): android.graphics.Bitmap? = try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(photo.absolutePath, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxLong) sample *= 2
            var bmp = android.graphics.BitmapFactory.decodeFile(photo.absolutePath, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalStateException("decode")
            val rotation = when (android.media.ExifInterface(photo.absolutePath)
                .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (rotation != 0f) bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(rotation) }, true)
            val long = maxOf(bmp.width, bmp.height)
            if (long > maxLong) {
                val f = maxLong.toFloat() / long
                bmp = android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt().coerceAtLeast(1), (bmp.height * f).toInt().coerceAtLeast(1), true)
            }
            bmp
        } catch (t: Throwable) {
            android.util.Log.w("ImageGenerator", "could not load the photo upright", t)
            null
        }

        fun loadSquare(photo: File, size: Int): android.graphics.Bitmap? = try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(photo.absolutePath, bounds)
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = android.graphics.BitmapFactory.decodeFile(photo.absolutePath, opts) ?: throw IllegalStateException("decode")
            val rotation = when (android.media.ExifInterface(photo.absolutePath)
                .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (rotation != 0f) {
                val m = android.graphics.Matrix().apply { postRotate(rotation) }
                bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            val side = minOf(bmp.width, bmp.height)
            val longSide = maxOf(bmp.width, bmp.height)
            if (longSide.toFloat() / side <= 1.12f) {
                // Nearly square: a centred crop loses almost nothing.
                val square = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
                android.graphics.Bitmap.createScaledBitmap(square, size, size, true)
            } else {
                // A wide or tall photo: a centred crop would cut the sides and the subject with them. Keep the WHOLE photo and fill the
                // two bands with a blurred, enlarged copy of itself (the model then redraws them like the rest of the picture).
                val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(out)
                val cover = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
                val tiny = android.graphics.Bitmap.createScaledBitmap(cover, 24, 24, true)
                canvas.drawBitmap(android.graphics.Bitmap.createScaledBitmap(tiny, size, size, true), 0f, 0f, null)
                val scale = size.toFloat() / longSide
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                canvas.drawBitmap(android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true), ((size - w) / 2).toFloat(), ((size - h) / 2).toFloat(),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                out
            }
        } catch (_: Throwable) {
            null
        }

        /** The user's negative prompt is added to the default one, so hands/faces protection is never lost. */
        private fun withDefaults(user: String?, default: String, guarded: Boolean, realistic: Boolean) =
            listOfNotNull(
                default,
                com.localai.latas.bot.ContentGuard.negativeText(),
                com.localai.latas.bot.RealismGuard.NEGATIVE_ALWAYS.takeIf { guarded },
                com.localai.latas.bot.RealismGuard.NEGATIVE_REALISTIC.takeIf { guarded && realistic },
                user?.takeIf { it.isNotBlank() }
            ).joinToString(", ")

        private const val NEGATIVE_PROMPT = "blurry, low quality, deformed, text, watermark, bad anatomy, extra arms, extra legs, " +
            "extra limbs, duplicate limbs, multiple heads, bad hands, extra fingers, mutated hands, conjoined"

        /**
         * SD 1.5 uses classifier-free guidance, so a negative prompt really steers it (the Turbo models do not). The engine keeps only the first
         * 75 tokens (see [NegativePrompt]): this list was 116 tokens, so its last 40 never reached the model; it is now ordered by importance
         * and short (about 45 tokens), which leaves room for the user's part and the photo layer, which go before it.
         */
        private const val NPU_NEGATIVE_PROMPT =
            "lowres, worst quality, low quality, blurry, bad anatomy, bad hands, extra fingers, missing fingers, " +
                "extra limbs, deformed, disfigured, poorly drawn face, text, watermark, jpeg artifacts, fused fingers"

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
    /** Where it runs, in words: tr("CPU, 5 fast cores", "CPU, 5 núcleos rápidos"), "GPU (OpenCL)", "NPU", or a warning. */
    val info: String = "",
    /** Picture being drawn (0-based) and how many the call makes (a batch from one load of the model and one encoding of the prompt). */
    val batchIndex: Int = 0,
    val batchTotal: Int = 1
) {
    companion object {
        const val IDLE = 0
        const val LOADING = 1
        const val SAMPLING = 2
        const val DECODING = 3
        const val UPSCALING = 4
        /** The image model is already loaded (kept from the previous picture): only the prompt is encoded. */
        const val ENCODING = 5
    }
}
