// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
package com.localai.latas.image

import android.graphics.Bitmap
import android.media.FaceDetector

/**
 * Faces of a starting photo, so image to image can leave them alone when the request does not ask to change them
 * (NPU models: the engine pins the masked latent positions to the photo's latent during sampling, see npu_engine.cpp).
 * Uses Android's built-in [FaceDetector] (frontal faces, no extra download); a face it misses is simply not protected.
 */
object FaceKeep {
    private const val DETECT = 384   // the detector works on a small RGB_565 copy (even width)

    /** Words (EN / ES) that mean the request is about the face itself: then nothing is pinned. */
    private val changesFace = Regex(
        "\\b(face|faces|facial|smile|smiling|smiley|eyes?|eyebrows?|lips|nose|expression|beard|moustache|mustache|makeup|make-up|" +
            "younger|older|aged|elderly|child|kid|baby|angry|sad|crying|laughing|surprised|cara|caras|rostro|rostros|facial|sonri\\w*|ojos?|cejas|labios|nariz|" +
            "expresi\\w*|barba|bigote|maquill\\w*|m[aá]s joven|m[aá]s viejo|m[aá]s mayor|anciano|ni[ñn][oa]|beb[eé]|enfad\\w*|triste|llor\\w*|riendo|sorprend\\w*)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * How much of the sampling the faces stay pinned for, 0..1: 0 = not at all, 1 = to the end (exactly the photo's face), in between =
     * the first part only (same person, details may change). [mode] is the `--face` value (keep = 1, free = 0, a number as given) or
     * negative for automatic: pinned unless the text talks about the face.
     */
    fun amount(mode: Float, text: String): Float = if (mode >= 0f) mode.coerceIn(0f, 1f) else if (changesFace.containsMatchIn(text)) 0f else 1f

    /**
     * Weights (1 = keep) on a [latSide] x [latSide] grid for the faces found in [square] (the photo as given to the encoder),
     * or null if none was found: a soft ellipse around each face, full inside, fading out over the surroundings.
     */
    fun mask(square: Bitmap, latSide: Int): FloatArray? = try {
        val small = Bitmap.createScaledBitmap(square, DETECT, DETECT, true).copy(Bitmap.Config.RGB_565, false)
        val faces = arrayOfNulls<FaceDetector.Face>(8)
        val n = FaceDetector(DETECT, DETECT, faces.size).findFaces(small, faces)
        small.recycle()
        val found = faces.take(n).filterNotNull().filter { it.confidence() >= 0.4f && it.eyesDistance() > 6f }
        if (found.isEmpty()) null else {
            val m = FloatArray(latSide * latSide)
            val mid = android.graphics.PointF()
            for (f in found) {
                f.getMidPoint(mid)
                val d = f.eyesDistance()
                // eyes sit about 40 % down a face: the centre goes below them; hair and chin included
                val cx = mid.x
                val cy = mid.y + 0.35f * d
                val rx = 1.3f * d
                val ry = 1.8f * d
                for (gy in 0 until latSide) for (gx in 0 until latSide) {
                    val x = (gx + 0.5f) / latSide * DETECT
                    val y = (gy + 0.5f) / latSide * DETECT
                    val dist = Math.sqrt((((x - cx) / rx) * ((x - cx) / rx) + ((y - cy) / ry) * ((y - cy) / ry)).toDouble()).toFloat()
                    val w = when {
                        dist <= 0.8f -> 1f
                        dist >= 1.2f -> 0f
                        else -> { val t = (1.2f - dist) / 0.4f; t * t * (3f - 2f * t) }   // smoothstep
                    }
                    if (w > m[gy * latSide + gx]) m[gy * latSide + gx] = w
                }
            }
            m
        }
    } catch (_: Throwable) {
        null
    }

    /** Writes [amount] then [mask] as little-endian float32 (what the engine reads from `<raw file>.mask`). */
    fun write(mask: FloatArray, amount: Float, file: java.io.File) {
        val bb = java.nio.ByteBuffer.allocate(mask.size * 4 + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.putFloat(amount)
        for (v in mask) bb.putFloat(v)
        file.writeBytes(bb.array())
    }
}
