// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import android.graphics.Bitmap
import com.localai.latas.tr
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.Normalizer

/**
 * Masks for editing a photo: which part of it is "the car", "the face", "the body". Three small segmentation models run on the phone
 * (LiteRT, no network except to download them once from Google's public MediaPipe model storage), and [compose] pastes the result:
 *  - `--keep X`: the part X of the ORIGINAL photo is kept and everything else comes from the generated picture (put this car on a mountain);
 *  - `--only X`: only the part X comes from the generated picture; the rest stays as in the photo (make this person strong, face and background untouched).
 * Nothing is sent anywhere and no picture leaves the phone. The models (CC/Apache terms to be confirmed by their model cards, see docs/plan-masks.md)
 * are checked against pinned SHA-256 hashes after download.
 */
object PhotoMask {
    enum class Source { SELFIE, DEEPLAB, SUBJECT }

    /** One thing to select: classes of one of the models (SELFIE: 1 hair, 2 body skin, 3 face skin, 4 clothes, 5 others; DEEPLAB: Pascal VOC 1-20). */
    data class Target(val source: Source, val classes: Set<Int> = emptySet())

    data class Spec(val targets: List<Target>, val keep: Boolean, val label: String)

    /** A probability (0..1) per pixel of the square the photo became ([ImageGenerator.loadSquare]); [size] x [size]. */
    class Mask(val size: Int, val data: FloatArray)

    /** Why a mask could not be made (the text is for the user). */
    class MaskException(message: String) : Exception(message)

    const val MASK_SIZE = 512

    private class Model(val file: String, val url: String, val sha256: String, val inSize: Int, val inChannels: Int)

    private const val BASE = "https://storage.googleapis.com/mediapipe-models/"
    private val MODELS = mapOf(
        Source.SELFIE to Model("selfie_multiclass_256x256.tflite", BASE + "image_segmenter/selfie_multiclass_256x256/float32/latest/selfie_multiclass_256x256.tflite",
            "c6748b1253a99067ef71f7e26ca71096cd449baefa8f101900ea23016507e0e0", 256, 3),
        Source.DEEPLAB to Model("deeplab_v3.tflite", BASE + "image_segmenter/deeplab_v3/float32/1/deeplab_v3.tflite",
            "ff36e24d40547fe9e645e2f4e8745d1876d6e38b332d39a82f0bf0f5d1d561b3", 257, 3),
        Source.SUBJECT to Model("magic_touch.tflite", BASE + "interactive_segmenter/magic_touch/float32/1/magic_touch.tflite",
            "e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25", 512, 4)
    )

    // ------------------------------------------------------------------ what the user can name

    private val SELFIE_NAMES = mapOf(
        "face" to setOf(3), "cara" to setOf(3), "rostro" to setOf(3),
        "hair" to setOf(1), "pelo" to setOf(1), "cabello" to setOf(1),
        "head" to setOf(1, 3), "cabeza" to setOf(1, 3),
        "skin" to setOf(2), "piel" to setOf(2),
        "body" to setOf(2, 4), "cuerpo" to setOf(2, 4),
        "clothes" to setOf(4), "clothing" to setOf(4), "ropa" to setOf(4), "ropas" to setOf(4)
    )
    private val DEEPLAB_NAMES: Map<String, Int> = buildMap {
        fun add(cls: Int, vararg names: String) = names.forEach { put(it, cls) }
        add(1, "aeroplane", "airplane", "plane", "avion"); add(2, "bicycle", "bike", "bicicleta", "bici")
        add(3, "bird", "pajaro", "ave"); add(4, "boat", "ship", "barco", "barca"); add(5, "bottle", "botella")
        add(6, "bus", "autobus"); add(7, "car", "coche", "carro", "auto", "automovil", "vehicle", "vehiculo")
        add(8, "cat", "gato"); add(9, "chair", "silla"); add(10, "cow", "vaca"); add(11, "table", "mesa")
        add(12, "dog", "perro"); add(13, "horse", "caballo"); add(14, "motorbike", "motorcycle", "moto", "motocicleta")
        add(16, "plant", "planta", "maceta"); add(17, "sheep", "oveja"); add(18, "sofa", "couch")
        add(19, "train", "tren"); add(20, "tv", "television", "monitor")
    }
    private val PERSON = listOf("person", "persona", "people", "gente", "man", "woman", "hombre", "mujer", "chico", "chica")
    private val SUBJECT = listOf("subject", "sujeto", "principal", "main", "object", "objeto", "thing", "cosa", "everything", "todo")
    private val ARTICLES = setOf("the", "a", "an", "this", "that", "el", "la", "los", "las", "un", "una", "este", "esta", "ese", "esa", "mi", "my", "de", "of")

    private fun plain(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /** "car", "the face + hair", "cuerpo y ropa"... -> targets; throws [MaskException] with the list of names when one is unknown. */
    fun parse(text: String, keep: Boolean): Spec {
        val tokens = plain(text).split(Regex("[+,&]|\\band\\b|\\by\\b")).map { part ->
            part.trim().split(Regex("\\s+")).filter { it.isNotEmpty() && it !in ARTICLES }.joinToString(" ")
        }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) throw MaskException(help())
        val targets = mutableListOf<Target>()
        for (t in tokens) {
            val word = t.trimEnd('s')  // plural: coches, caras
            when {
                t in PERSON || word in PERSON -> { targets += Target(Source.SELFIE, setOf(1, 2, 3, 4, 5)); targets += Target(Source.DEEPLAB, setOf(15)) }
                t in SELFIE_NAMES -> targets += Target(Source.SELFIE, SELFIE_NAMES.getValue(t))
                word in SELFIE_NAMES -> targets += Target(Source.SELFIE, SELFIE_NAMES.getValue(word))
                t in DEEPLAB_NAMES -> targets += Target(Source.DEEPLAB, setOf(DEEPLAB_NAMES.getValue(t)))
                word in DEEPLAB_NAMES -> targets += Target(Source.DEEPLAB, setOf(DEEPLAB_NAMES.getValue(word)))
                t in SUBJECT || word in SUBJECT -> targets += Target(Source.SUBJECT)
                else -> throw MaskException(tr("I do not know \"$t\". ", "No conozco \"$t\". ") + help())
            }
        }
        return Spec(targets, keep, tokens.joinToString(" + "))
    }

    private fun help() = tr(
        "Names I know: person, face, hair, head, skin, body, clothes; car, bus, bicycle, motorbike, boat, aeroplane, train, cat, dog, horse, cow, sheep, bird, bottle, chair, sofa, table, plant, tv; " +
            "or \"subject\" for the main thing in the photo. Join with +, for example --only body + hair.",
        "Nombres que conozco: persona, cara, pelo, cabeza, piel, cuerpo, ropa; coche, autobús, bicicleta, moto, barco, avión, tren, gato, perro, caballo, vaca, oveja, pájaro, botella, silla, sofá, mesa, planta, tv; " +
            "o \"sujeto\" para lo principal de la foto. Une con +, por ejemplo --only cuerpo + pelo."
    )

    // ------------------------------------------------------------------ models

    /** Downloads the models [spec] needs that are not in [dir] yet (checking their SHA-256). Returns false if one could not be had. */
    fun ensureModels(dir: File, spec: Spec, client: OkHttpClient = OkHttpClient()): Boolean {
        dir.mkdirs()
        for (src in spec.targets.map { it.source }.toSet()) {
            val m = MODELS.getValue(src)
            val f = File(dir, m.file)
            if (f.exists() && sha(f) == m.sha256) continue
            val tmp = File(dir, m.file + ".part")
            try {
                client.newCall(Request.Builder().url(m.url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    resp.body?.byteStream()?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: return false
                }
                if (sha(tmp) != m.sha256) { tmp.delete(); return false }
                tmp.renameTo(f)
            } catch (_: Exception) {
                tmp.delete(); return false
            }
        }
        return true
    }

    private fun sha(f: File): String = MessageDigest.getInstance("SHA-256").also { md ->
        f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
    }.digest().joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ segmentation

    /** The mask of [spec] on [photo] (as [ImageGenerator.loadSquare] shows it). Run it off the main thread. */
    fun build(dir: File, photo: File, spec: Spec): Mask {
        val square = ImageGenerator.loadSquare(photo, MASK_SIZE) ?: throw MaskException(tr("I could not read the photo.", "No pude leer la foto."))
        val out = FloatArray(MASK_SIZE * MASK_SIZE)
        for (src in spec.targets.map { it.source }.toSet()) {
            val classes = spec.targets.filter { it.source == src }.flatMap { it.classes }.toSet()
            val part = when (src) {
                Source.SELFIE -> selfie(dir, square, classes)
                Source.DEEPLAB -> deeplab(dir, square, classes)
                Source.SUBJECT -> subject(dir, square)
            }
            for (i in out.indices) if (part[i] > out[i]) out[i] = part[i]
        }
        val coverage = out.count { it > 0.5f }.toFloat() / out.size
        if (coverage < 0.004f) throw MaskException(tr("I did not find \"${spec.label}\" in the photo.", "No encontré \"${spec.label}\" en la foto."))
        if (coverage > 0.985f) throw MaskException(tr("\"${spec.label}\" covers the whole photo, so there is nothing to keep apart.", "\"${spec.label}\" ocupa toda la foto, así que no hay nada que separar."))
        return Mask(MASK_SIZE, out)
    }

    private fun interpreter(dir: File, src: Source) = Interpreter(File(dir, MODELS.getValue(src).file), Interpreter.Options().setNumThreads(2))

    private fun input(bmp: Bitmap, size: Int, channels: Int, norm: (Int) -> Float): ByteBuffer {
        val scaled = if (bmp.width == size) bmp else Bitmap.createScaledBitmap(bmp, size, size, true)
        val px = IntArray(size * size)
        scaled.getPixels(px, 0, size, 0, 0, size, size)
        val buf = ByteBuffer.allocateDirect(size * size * channels * 4).order(ByteOrder.nativeOrder())
        for (p in px) {
            buf.putFloat(norm((p shr 16) and 0xFF)); buf.putFloat(norm((p shr 8) and 0xFF)); buf.putFloat(norm(p and 0xFF))
            if (channels == 4) buf.putFloat(0f)  // the 4th channel (the point) is filled by the caller
        }
        buf.rewind()
        return buf
    }

    /** SELFIE: 256x256 input in 0..1, six probabilities per pixel; the mask is the sum of the wanted classes. */
    private fun selfie(dir: File, square: Bitmap, classes: Set<Int>): FloatArray {
        val m = MODELS.getValue(Source.SELFIE)
        val inp = input(square, m.inSize, 3) { it / 255f }
        val out = ByteBuffer.allocateDirect(m.inSize * m.inSize * 6 * 4).order(ByteOrder.nativeOrder())
        interpreter(dir, Source.SELFIE).use { it.run(inp, out) }
        out.rewind()
        val f = out.asFloatBuffer()
        val low = FloatArray(m.inSize * m.inSize)
        for (i in low.indices) { var s = 0f; for (c in 0 until 6) { val v = f.get(i * 6 + c); if (c in classes) s += v }; low[i] = s.coerceIn(0f, 1f) }
        return resize(low, m.inSize, MASK_SIZE)
    }

    /** DEEPLAB: 257x257 input in -1..1, 21 scores per pixel; a pixel belongs to the class with the highest score. */
    private fun deeplab(dir: File, square: Bitmap, classes: Set<Int>): FloatArray {
        val m = MODELS.getValue(Source.DEEPLAB)
        val inp = input(square, m.inSize, 3) { (it - 127.5f) / 127.5f }
        val out = ByteBuffer.allocateDirect(m.inSize * m.inSize * 21 * 4).order(ByteOrder.nativeOrder())
        interpreter(dir, Source.DEEPLAB).use { it.run(inp, out) }
        out.rewind()
        val f = out.asFloatBuffer()
        val low = FloatArray(m.inSize * m.inSize)
        for (i in low.indices) {
            var best = 0; var bv = -Float.MAX_VALUE
            for (c in 0 until 21) { val v = f.get(i * 21 + c); if (v > bv) { bv = v; best = c } }
            low[i] = if (best in classes) 1f else 0f
        }
        return resize(low, m.inSize, MASK_SIZE)
    }

    /** SUBJECT: 512x512, RGB in 0..1 plus a 4th channel with a disk at the point to select (the middle of the photo). */
    private fun subject(dir: File, square: Bitmap): FloatArray {
        val m = MODELS.getValue(Source.SUBJECT)
        val n = m.inSize
        val inp = input(square, n, 4) { it / 255f }
        val cx = n / 2; val cy = n / 2; val r2 = 12 * 12
        for (y in cy - 12..cy + 12) for (x in cx - 12..cx + 12) {
            if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r2) inp.putFloat(((y * n + x) * 4 + 3) * 4, 1f)
        }
        inp.rewind()
        val out = ByteBuffer.allocateDirect(n * n * 4).order(ByteOrder.nativeOrder())
        interpreter(dir, Source.SUBJECT).use { it.run(inp, out) }
        out.rewind()
        val f = out.asFloatBuffer()
        return FloatArray(n * n) { f.get(it).coerceIn(0f, 1f) }
    }

    // ------------------------------------------------------------------ composition

    /**
     * Pastes: [keep] = true: the masked part of [original] over [generated]; false: the masked part of [generated] over [original].
     * Both bitmaps are the same square. The edge is softened so there is no cut-out line.
     */
    fun compose(original: Bitmap, generated: Bitmap, mask: Mask, keep: Boolean): Bitmap {
        val w = generated.width; val h = generated.height
        val orig = if (original.width == w && original.height == h) original else Bitmap.createScaledBitmap(original, w, h, true)
        var m = resize(mask.data, mask.size, w)
        val r = (w / 140).coerceAtLeast(2)
        m = boxBlur(boxBlur(m, w, h, r), w, h, r)
        if (keep) {
            // Shrink the kept part a little: its border still has some of the old background.
            for (i in m.indices) m[i] = ((m[i] - 0.2f) / 0.7f).coerceIn(0f, 1f)
        } else {
            for (i in m.indices) m[i] = ((m[i] - 0.05f) / 0.9f).coerceIn(0f, 1f)
        }
        val a = IntArray(w * h); val b = IntArray(w * h)
        orig.getPixels(a, 0, w, 0, 0, w, h)
        generated.getPixels(b, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (i in out.indices) {
            val k = m[i]  // how much of the "mask side" shows
            val top = if (keep) a[i] else b[i]
            val bottom = if (keep) b[i] else a[i]
            fun ch(shift: Int): Int = (((top shr shift) and 0xFF) * k + ((bottom shr shift) and 0xFF) * (1f - k) + 0.5f).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Bilinear resize of a square float map. */
    fun resize(src: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to) return src.copyOf()
        val out = FloatArray(to * to)
        val s = (from - 1).toFloat() / (to - 1).coerceAtLeast(1)
        for (y in 0 until to) {
            val fy = y * s; val y0 = fy.toInt().coerceAtMost(from - 1); val y1 = (y0 + 1).coerceAtMost(from - 1); val ty = fy - y0
            for (x in 0 until to) {
                val fx = x * s; val x0 = fx.toInt().coerceAtMost(from - 1); val x1 = (x0 + 1).coerceAtMost(from - 1); val tx = fx - x0
                val top = src[y0 * from + x0] * (1 - tx) + src[y0 * from + x1] * tx
                val bot = src[y1 * from + x0] * (1 - tx) + src[y1 * from + x1] * tx
                out[y * to + x] = top * (1 - ty) + bot * ty
            }
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size); val out = FloatArray(src.size)
        val d = (2 * r + 1).toFloat()
        for (y in 0 until h) {
            var sum = 0f
            for (x in -r..r) sum += src[y * w + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[y * w + x] = sum / d
                sum += src[y * w + (x + r + 1).coerceIn(0, w - 1)] - src[y * w + (x - r).coerceIn(0, w - 1)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / d
                sum += tmp[(y + r + 1).coerceIn(0, h - 1) * w + x] - tmp[(y - r).coerceIn(0, h - 1) * w + x]
            }
        }
        return out
    }
}
