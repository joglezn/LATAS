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
    class Mask(
        val size: Int, val data: FloatArray, val scale: Float = 1f, val atX: Float? = null, val atY: Float? = null, val flip: Boolean = false,
        /** `--view`: a picture (square, like the photo) with the object drawn again; used instead of the photo when the object is pasted. */
        val source: Bitmap? = null
    ) {
        /** The same mask with the kept object moved, scaled or mirrored when it is pasted (`--scale`, `--at`, `--flip`). */
        fun placed(scale: Float, atX: Float?, atY: Float?, flip: Boolean = false) = Mask(size, data, scale, atX, atY, flip, source)
        /** The same placement with another object (the new view) and its mask. */
        fun withObject(newData: FloatArray, bitmap: Bitmap) = Mask(size, newData, scale, atX, atY, flip, bitmap)
        val moves: Boolean get() = scale != 1f || atX != null || atY != null || flip
    }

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
                t in SUBJECT || word in SUBJECT || t.split(" ").all { it in SUBJECT } -> targets += Target(Source.SUBJECT)  // "main", "subject", "main subject", "sujeto principal"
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

    // ------------------------------------------------------------------ keep mode: stop the model from drawing the kept object again

    private val DEEPLAB_EN = listOf("", "aeroplane", "bicycle", "bird", "boat", "bottle", "bus", "car", "cat", "chair", "cow", "table", "dog", "horse",
        "motorbike", "person", "potted plant", "sheep", "sofa", "train", "tv")

    /** With --keep the kept object is pasted from the photo, so the model must not draw another one: its name goes into the negative prompt. */
    fun keepNegative(spec: Spec, subjectName: String? = null): String {
        val words = linkedSetOf("duplicate", "two copies", "clone")
        subjectName?.let { words += it; when (it) { "car", "bus", "motorbike", "train" -> words += "vehicle"; "person" -> { words += "man"; words += "woman" } } }
        for (t in spec.targets) when (t.source) {
            Source.DEEPLAB -> t.classes.forEach { c -> DEEPLAB_EN.getOrNull(c)?.takeIf { it.isNotEmpty() }?.let { words += it; if (it == "car") words += "vehicle" } }
            Source.SELFIE -> { words += "person"; words += "man"; words += "woman"; words += "face" }
            Source.SUBJECT -> words += "extra object"
        }
        return words.joinToString(", ")
    }

    /** `--only` on the body or the clothes (the face and the hair are NOT selected): the model must not draw a second head inside that area. */
    fun onlyKeepsHead(spec: Spec): Boolean =
        !spec.keep && spec.targets.isNotEmpty() && spec.targets.all { it.source == Source.SELFIE && it.classes.none { c -> c == 1 || c == 3 } }

    fun onlyNegative(spec: Spec): String? =
        if (onlyKeepsHead(spec)) "face, head, portrait, second person, extra head, duplicate person, deformed face" else null

    private val ONLY_PERSON = Regex("(?:\\b(?:a|an|the|un|una|el|la)\\s+)?\\b(?:man|men|woman|women|person|people|guy|lady|boy|girl|hombre|mujer|persona|gente|chico|chica|senor|senora)\\b")

    /**
     * With --only on the body or the clothes, the person is already in the photo: naming one in the text ("man wearing a suit") makes the model
     * draw a whole man, face included, inside the area it may change. The person's name is cut out and only the look is left. Unchanged when nothing matches.
     */
    fun onlyPrompt(prompt: String, spec: Spec): String {
        if (!onlyKeepsHead(spec)) return prompt
        val plain = plain(prompt)
        if (plain.length != prompt.length) return prompt   // decomposed accents: the indexes would not match
        val found = ONLY_PERSON.findAll(plain).toList()
        if (found.isEmpty()) return prompt
        val sb = StringBuilder(prompt)
        for (m in found.reversed()) sb.delete(m.range.first, m.range.last + 1)
        val cleaned = sb.toString().replace(Regex("\\s{2,}"), " ").replace(Regex("\\s+,"), ",").trim().trim(',').trim()
        return if (cleaned.length < 3) prompt else cleaned
    }

    private val MODIFIERS = "police|policia|red|rojo|roja|blue|azul|white|blanco|blanca|black|negro|negra|old|viejo|vieja|new|nuevo|nueva|sports|deportivo|deportiva|" +
        "big|grande|small|pequeno|pequena|yellow|amarillo|amarilla|green|verde|silver|plateado|plateada|gris|gray|grey|vintage|classic|clasico|clasica"

    /**
     * With --keep, the text of the request should describe the NEW SCENE. If it names the kept object ("coche de policia en una montana") the model draws
     * one more of them (the negative prompt alone is too weak at guidance 2), so the object's name is cut out of the text: the noun with a leading article, a
     * colour or type word before or after it ("police car", "coche rojo") and a "de/of X" just after it ("coche de policia"). Returns [prompt] unchanged
     * when nothing matches. [subjectName] is what DeepLab found for `--keep main` (see [subjectClassName]).
     */
    fun scenePrompt(prompt: String, spec: Spec, subjectName: String?): String {
        val words = mutableSetOf<String>()
        fun addClass(idx: Int) { DEEPLAB_NAMES.filterValues { it == idx }.keys.forEach { words += it } }
        for (t in spec.targets) when (t.source) {
            Source.DEEPLAB -> t.classes.forEach { addClass(it) }
            Source.SELFIE -> if (t.classes.size >= 5) words += PERSON else SELFIE_NAMES.filterValues { it.all { c -> c in t.classes } }.keys.forEach { words += it }
            Source.SUBJECT -> {}
        }
        subjectName?.let { n -> val i = DEEPLAB_EN.indexOf(n); if (i > 0) addClass(i); if (n == "person") words += PERSON }
        if (words.isEmpty()) return prompt
        val plain = plain(prompt)
        if (plain.length != prompt.length) return prompt   // decomposed accents: the indexes would not match
        val alt = words.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val rx = Regex("(?:\\b(?:a|an|the|un|una|el|la)\\s+)?(?:\\b(?:$MODIFIERS)\\s+)?\\b(?:$alt)s?\\b(?:\\s+(?:de|del|of)\\s+\\w+)?(?:\\s+(?:$MODIFIERS)\\b)?")
        val found = rx.findAll(plain).toList()
        if (found.isEmpty()) return prompt
        val sb = StringBuilder(prompt)
        for (m in found.reversed()) sb.delete(m.range.first, m.range.last + 1)
        val cleaned = sb.toString().replace(Regex("\\s{2,}"), " ").replace(Regex("\\s+,"), ",").trim().trim(',').trim()
        return if (cleaned.length < 3) "a landscape" else cleaned
    }

    /**
     * The photo as a start for the generator with the kept part ERASED (filled from its surroundings): at a high strength the model otherwise
     * redraws that object (or keeps ghosts of it) next to the one that is pasted back. Returns a square JPEG in [dir], or null on failure.
     */
    fun erasedStart(photo: File, mask: Mask, dir: File): File? = try {
        val size = 768
        val sq = ImageGenerator.loadSquare(photo, size) ?: throw IllegalStateException("decode")
        val w = size; val h = size
        var m = resize(mask.data, mask.size, size)
        m = boxBlur(m, w, h, (size / 40).coerceAtLeast(3))      // grow the hole a little: the border of the object is not in the mask
        val px = IntArray(w * h); sq.getPixels(px, 0, w, 0, 0, w, h)
        val hole = BooleanArray(w * h) { m[it] > 0.08f }
        val out = px.copyOf()
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (!hole[y * w + x]) { x++; continue }
                var e = x; while (e < w && hole[y * w + e]) e++
                val left = if (x > 0) px[y * w + x - 1] else -1
                val right = if (e < w) px[y * w + e] else -1
                for (i in x until e) {
                    out[y * w + i] = when {
                        left != -1 && right != -1 -> lerp(left, right, (i - x + 1).toFloat() / (e - x + 1))
                        left != -1 -> left
                        right != -1 -> right
                        else -> 0xFF808080.toInt()
                    }
                }
                x = e
            }
        }
        // Smooth the filled rows against each other (the fill is row by row): blur only inside the hole.
        val blurred = blurInts(out, w, h, (size / 30).coerceAtLeast(4))
        for (i in out.indices) if (hole[i]) out[i] = blurred[i]
        dir.mkdirs()
        val f = File(dir, "maskinit_${System.currentTimeMillis()}.jpg")
        Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).let { b -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        f
    } catch (_: Throwable) { null }

    private fun lerp(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun blurInts(px: IntArray, w: Int, h: Int, r: Int): IntArray {
        val chans = Array(3) { c -> FloatArray(px.size) { ((px[it] shr (16 - 8 * c)) and 0xFF).toFloat() } }
        val b = chans.map { boxBlur(boxBlur(it, w, h, r), w, h, r) }
        return IntArray(px.size) { (0xFF shl 24) or (b[0][it].toInt().coerceIn(0, 255) shl 16) or (b[1][it].toInt().coerceIn(0, 255) shl 8) or b[2][it].toInt().coerceIn(0, 255) }
    }

    /** `--at`: "left", "right", "center", "far", "near", combinations ("left near"), or "0.3,0.8" (x, y of the object's feet as fractions of the picture). Returns x, y (null = unchanged). */
    fun parseAt(text: String): Pair<Float?, Float?> {
        val t = plain(text)
        Regex("(\\d*[.,]?\\d+)\\s*[,;\\s]\\s*(\\d*[.,]?\\d+)").find(t)?.let { m ->
            fun f(v: String) = v.replace(',', '.').toFloatOrNull()?.let { if (it > 1f) it / 100f else it }?.coerceIn(0.05f, 0.95f)
            val x = f(m.groupValues[1]); val y = f(m.groupValues[2])
            if (x != null && y != null) return x to y
        }
        val words = t.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.toSet()
        var x: Float? = null; var y: Float? = null
        if (words.any { it in setOf("left", "izquierda", "izquierdo") }) x = 0.25f
        if (words.any { it in setOf("right", "derecha", "derecho") }) x = 0.75f
        if (words.any { it in setOf("center", "centre", "centro", "medio", "middle") }) x = 0.5f
        if (words.any { it in setOf("far", "lejos", "arriba", "top", "back", "fondo") }) y = 0.58f
        if (words.any { it in setOf("near", "cerca", "abajo", "bottom", "front", "frente") }) y = 0.9f
        if (x == null && y == null) throw MaskException(tr("I do not understand --at \"$text\". Use left, center, right, far, near (for example \"left near\") or two numbers: --at 0.3,0.8", "No entiendo --at \"$text\". Usa izquierda, centro, derecha, lejos, cerca (por ejemplo «izquierda cerca») o dos números: --at 0.3,0.8"))
        return x to y
    }

    /**
     * Moves and scales the kept object for the paste: [px] (the photo's pixels) and [m] (the mask) are re-sampled so that the feet of the object (bottom
     * middle of the mask) go to the `--at` point and the object is [Mask.scale] times its size. Returns the new pixels and mask.
     */
    private fun placeObject(px: IntArray, m: FloatArray, w: Int, h: Int, mask: Mask): Pair<IntArray, FloatArray> {
        var x0 = w; var x1 = -1; var y1 = -1
        for (y in 0 until h) for (x in 0 until w) if (m[y * w + x] > 0.5f) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y > y1) y1 = y }
        if (x1 < 0) return px to m
        val ax = (x0 + x1) / 2f; val ay = y1.toFloat()
        val tx = (mask.atX ?: (ax / w)) * w; val ty = (mask.atY ?: (ay / h)) * h
        val s = mask.scale
        val outPx = IntArray(w * h); val outM = FloatArray(w * h)
        for (y in 0 until h) {
            val sy = ay + (y - ty) / s
            if (sy < 0f || sy > h - 1f) continue
            val y0i = sy.toInt(); val y1i = (y0i + 1).coerceAtMost(h - 1); val fy = sy - y0i
            for (x in 0 until w) {
                val sx0 = ax + (x - tx) / s
                val sx = if (mask.flip) 2f * ax - sx0 else sx0   // --flip: mirror around the object's vertical axis
                if (sx < 0f || sx > w - 1f) continue
                val x0i = sx.toInt(); val x1i = (x0i + 1).coerceAtMost(w - 1); val fx = sx - x0i
                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                val i00 = y0i * w + x0i; val i10 = y0i * w + x1i; val i01 = y1i * w + x0i; val i11 = y1i * w + x1i
                val o = y * w + x
                outM[o] = m[i00] * w00 + m[i10] * w10 + m[i01] * w01 + m[i11] * w11
                fun ch(sh: Int) = (((px[i00] shr sh) and 0xFF) * w00 + ((px[i10] shr sh) and 0xFF) * w10 + ((px[i01] shr sh) and 0xFF) * w01 + ((px[i11] shr sh) and 0xFF) * w11 + 0.5f).toInt().coerceIn(0, 255)
                outPx[o] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
        return outPx to outM
    }

    /** The picture to start from when the object is pasted: the new view if there is one, else the photo (as [ImageGenerator.loadSquare] shows it). */
    fun originalFor(photo: File, mask: Mask, size: Int): Bitmap? =
        mask.source?.let { if (it.width == size) it else Bitmap.createScaledBitmap(it, size, size, true) } ?: ImageGenerator.loadSquare(photo, size)

    /** `--view`: the words for the drawing prompt, or throws [MaskException] with the list of views. */
    fun viewPhrase(view: String): String {
        val t = plain(view).trim()
        return when {
            t in setOf("front", "frente", "frontal", "delante") -> "front view, facing the camera"
            t in setOf("back", "rear", "atras", "detras", "trasera", "espalda") -> "rear view, seen from behind"
            t in setOf("left", "izquierda") -> "side view, facing left"
            t in setOf("right", "derecha") -> "side view, facing right"
            t in setOf("3/4", "3-4", "three-quarter", "three quarter", "tres cuartos", "diagonal") -> "three-quarter front view"
            t in setOf("top", "arriba", "aerial", "aerea", "cenital") -> "top-down view from above"
            else -> throw MaskException(tr("I do not know the view \"$view\". Use front, back, left, right, 3/4 or top.", "No conozco la vista \"$view\". Usa frente, atrás, izquierda, derecha, 3/4 o arriba."))
        }
    }

    /**
     * The object alone, centred on neutral grey (a square JPEG in [dir]): the start for drawing it again from another side. The object's bounding
     * box plus a margin fills the picture, so the model draws it large and in detail. Null on failure.
     */
    fun objectStart(photo: File, mask: Mask, dir: File): File? = try {
        val size = 768
        val sq = ImageGenerator.loadSquare(photo, size) ?: throw IllegalStateException("decode")
        val mk = resize(mask.data, mask.size, size)
        var x0 = size; var x1 = -1; var y0 = size; var y1 = -1
        for (y in 0 until size) for (x in 0 until size) if (mk[y * size + x] > 0.5f) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
        if (x1 < 0) throw IllegalStateException("empty")
        val side = (maxOf(x1 - x0, y1 - y0) * 1.3f).toInt().coerceAtLeast(64)
        val left = (x0 + x1) / 2 - side / 2; val top = (y0 + y1) / 2 - side / 2
        val px = IntArray(size * size); sq.getPixels(px, 0, size, 0, 0, size, size)
        val out = IntArray(size * size) { 0xFF808080.toInt() }
        for (y in 0 until size) for (x in 0 until size) {
            val sx = left + x * side / size; val sy = top + y * side / size
            if (sx < 0 || sy < 0 || sx >= size || sy >= size) continue
            if (mk[sy * size + sx] > 0.4f) out[y * size + x] = px[sy * size + sx]
        }
        dir.mkdirs()
        val f = File(dir, "viewinit_${System.currentTimeMillis()}.jpg")
        Bitmap.createBitmap(out, size, size, Bitmap.Config.ARGB_8888).let { b -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        f
    } catch (_: Throwable) { null }

    /** The mask (512x512) of the thing in the middle of [bmp], with the same model as `--keep main`; null when it is empty or covers everything. */
    fun centreSubject(dir: File, bmp: Bitmap): FloatArray? = try {
        val sq = if (bmp.width == MASK_SIZE && bmp.height == MASK_SIZE) bmp else Bitmap.createScaledBitmap(bmp, MASK_SIZE, MASK_SIZE, true)
        val m = subject(dir, sq)
        val cov = m.count { it > 0.5f }.toFloat() / m.size
        if (cov < 0.02f || cov > 0.9f) null else m
    } catch (_: Throwable) { null }

    /**
     * Puts a freshly drawn object ([objBmp], with its mask [objMask], both 512x512) where the photo's object was: its feet at the old feet and
     * the same height. Returns the mask to use from now on, carrying the new picture as the source of the pasted pixels (so `--scale`, `--at`
     * and `--flip` apply to the new object). Null if the two shapes make no sense.
     */
    fun swapObject(photo: File, mask: Mask, objBmp: Bitmap, objMask: FloatArray): Mask? {
        val n = MASK_SIZE
        fun box(m: FloatArray, size: Int): IntArray? {
            var x0 = size; var x1 = -1; var y0 = size; var y1 = -1
            for (y in 0 until size) for (x in 0 until size) if (m[y * size + x] > 0.5f) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
            return if (x1 < 0) null else intArrayOf(x0, x1, y0, y1)
        }
        val a = box(mask.data, mask.size) ?: return null
        val b = box(objMask, n) ?: return null
        val oldH = (a[3] - a[2] + 1).toFloat(); val newH = (b[3] - b[2] + 1).toFloat()
        val s = (oldH / newH).coerceIn(0.25f, 4f)
        val tx = (a[0] + a[1]) / 2f; val ty = a[3].toFloat()          // the old feet
        val cx = (b[0] + b[1]) / 2f; val cy = b[3].toFloat()          // the new feet
        val scene = ImageGenerator.loadSquare(photo, n) ?: return null
        val sceneIdx = IntArray(n * n); scene.getPixels(sceneIdx, 0, n, 0, 0, n, n)
        val obj = IntArray(n * n); objBmp.let { if (it.width == n) it else Bitmap.createScaledBitmap(it, n, n, true) }.getPixels(obj, 0, n, 0, 0, n, n)
        val outPx = sceneIdx.copyOf(); val outM = FloatArray(n * n)
        for (y in 0 until n) {
            val sy = cy + (y - ty) / s
            if (sy < 0f || sy > n - 1f) continue
            val y0i = sy.toInt(); val y1i = (y0i + 1).coerceAtMost(n - 1); val fy = sy - y0i
            for (x in 0 until n) {
                val sx = cx + (x - tx) / s
                if (sx < 0f || sx > n - 1f) continue
                val x0i = sx.toInt(); val x1i = (x0i + 1).coerceAtMost(n - 1); val fx = sx - x0i
                val w00 = (1 - fx) * (1 - fy); val w10 = fx * (1 - fy); val w01 = (1 - fx) * fy; val w11 = fx * fy
                val i00 = y0i * n + x0i; val i10 = y0i * n + x1i; val i01 = y1i * n + x0i; val i11 = y1i * n + x1i
                val o = y * n + x
                val mv = objMask[i00] * w00 + objMask[i10] * w10 + objMask[i01] * w01 + objMask[i11] * w11
                outM[o] = mv
                if (mv > 0.01f) {
                    fun ch(sh: Int) = (((obj[i00] shr sh) and 0xFF) * w00 + ((obj[i10] shr sh) and 0xFF) * w10 + ((obj[i01] shr sh) and 0xFF) * w01 + ((obj[i11] shr sh) and 0xFF) * w11 + 0.5f).toInt().coerceIn(0, 255)
                    outPx[o] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
                }
            }
        }
        return mask.withObject(outM, Bitmap.createBitmap(outPx, n, n, Bitmap.Config.ARGB_8888))
    }

    /**
     * `--ghost`: the picture the scene is drawn from, with a soft blurred silhouette of the object (at its final size and place, new view and
     * `--scale` / `--at` / `--flip` included) pasted over the erased start. The model then builds the road, the perspective and the shadows around a
     * mass of the right size and colour instead of inventing the scene blind. Returns a JPEG in [dir], or null on failure.
     */
    fun ghostStart(photo: File, mask: Mask, start: File, dir: File): File? = try {
        val base = android.graphics.BitmapFactory.decodeFile(start.absolutePath) ?: throw IllegalStateException("decode")
        val w = base.width; val h = base.height
        val orig = originalFor(photo, mask, w) ?: throw IllegalStateException("original")
        var m = resize(mask.data, mask.size, w)
        var a = IntArray(w * h); orig.getPixels(a, 0, w, 0, 0, w, h)
        if (mask.moves) { val moved = placeObject(a, m, w, h, mask); a = moved.first; m = moved.second }
        val r = (w / 28).coerceAtLeast(4)
        val weight = boxBlur(boxBlur(m, w, h, r), w, h, r)
        val chans = Array(3) { c -> boxBlur(boxBlur(FloatArray(a.size) { ((a[it] shr (16 - 8 * c)) and 0xFF) * m[it] }, w, h, r), w, h, r) }
        val px = IntArray(w * h); base.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val wgt = weight[i]
            if (wgt < 0.02f) continue
            val alpha = (wgt * 1.4f).coerceIn(0f, 0.9f)
            fun mix(sh: Int, c: Int): Int { val soft = chans[c][i] / wgt; val old = (px[i] shr sh) and 0xFF; return (old * (1 - alpha) + soft * alpha + 0.5f).toInt().coerceIn(0, 255) }
            px[i] = (0xFF shl 24) or (mix(16, 0) shl 16) or (mix(8, 1) shl 8) or mix(0, 2)
        }
        dir.mkdirs()
        val f = File(dir, "ghostinit_${System.currentTimeMillis()}.jpg")
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).let { b -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        f
    } catch (_: Throwable) { null }

    // ------------------------------------------------------------------ models

    /** Downloads the models [spec] needs that are not in [dir] yet (checking their SHA-256). Returns false if one could not be had. */
    fun ensureModels(dir: File, spec: Spec, client: OkHttpClient = OkHttpClient()): Boolean {
        dir.mkdirs()
        val sources = spec.targets.map { it.source }.toMutableSet()
        if (Source.SUBJECT in sources && spec.keep) sources += Source.DEEPLAB   // to name what the main subject is
        for (src in sources) {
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

    /**
     * What the main subject is, by the DeepLab class that most of the mask covers ("car", "dog"...), or null when it is none of the 20 classes.
     * DeepLab is run on a zoomed crop of the subject (its bounding box plus a margin): on the whole photo a small subject is mostly background to it.
     */
    fun subjectClassName(dir: File, photo: File, mask: Mask): String? = try {
        val square = ImageGenerator.loadSquare(photo, MASK_SIZE) ?: throw IllegalStateException("decode")
        val n = mask.size
        var x0 = n; var x1 = -1; var y0 = n; var y1 = -1
        for (y in 0 until n) for (x in 0 until n) if (mask.data[y * n + x] > 0.5f) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        if (x1 < 0) throw IllegalStateException("empty")
        val side = (maxOf(x1 - x0, y1 - y0) * 1.2f).toInt().coerceIn(48, n)
        val left = ((x0 + x1) / 2 - side / 2).coerceIn(0, n - side); val top = ((y0 + y1) / 2 - side / 2).coerceIn(0, n - side)
        val crop = Bitmap.createBitmap(square, left, top, side, side)
        val m = MODELS.getValue(Source.DEEPLAB)
        val inp = input(crop, m.inSize, 3) { (it - 127.5f) / 127.5f }
        val out = ByteBuffer.allocateDirect(m.inSize * m.inSize * 21 * 4).order(ByteOrder.nativeOrder())
        interpreter(dir, Source.DEEPLAB).use { it.run(inp, out) }
        out.rewind()
        val f = out.asFloatBuffer()
        val counts = IntArray(21)
        var total = 0
        for (yy in 0 until m.inSize) for (xx in 0 until m.inSize) {
            val mx = left + xx * side / m.inSize; val my = top + yy * side / m.inSize
            if (mask.data[my * n + mx] <= 0.5f) continue
            total++
            val i = yy * m.inSize + xx
            var best = 0; var bv = -Float.MAX_VALUE
            for (c in 0 until 21) { val v = f.get(i * 21 + c); if (v > bv) { bv = v; best = c } }
            counts[best]++
        }
        var topClass = 1; for (c in 1 until 21) if (counts[c] > counts[topClass]) topClass = c
        if (total > 0 && counts[topClass].toFloat() / total >= 0.15f) DEEPLAB_EN[topClass].takeIf { it.isNotEmpty() } else null
    } catch (_: Throwable) { null }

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
     * [amount] (< 1) lets only that share of the masked side show (used after a blend pass, to keep the object's details without undoing the new light).
     * With [harmonise] (keep only) the kept part is also nudged towards the light and colour of the new surroundings, and a soft contact
     * shadow is drawn under it, so it does not look cut out. This is a cheap fix, not real relighting.
     */
    fun compose(original: Bitmap, generated: Bitmap, mask: Mask, keep: Boolean, harmonise: Boolean = true, amount: Float = 1f): Bitmap {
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
        if (amount < 1f) for (i in m.indices) m[i] *= amount   // after a blend pass: only part of the original comes back
        var a = IntArray(w * h); val b = IntArray(w * h)
        orig.getPixels(a, 0, w, 0, 0, w, h)
        generated.getPixels(b, 0, w, 0, 0, w, h)
        if (keep && mask.moves) { val moved = placeObject(a, m, w, h, mask); a = moved.first; m = moved.second }
        if (keep && harmonise) {
            matchColour(a, b, m)
            shadowMap(m, w, h)?.let { sh ->
                for (i in b.indices) {
                    val f = 1f - sh[i] * (1f - m[i])
                    if (f < 0.999f) {
                        val p = b[i]
                        b[i] = (0xFF shl 24) or (((p shr 16 and 0xFF) * f).toInt() shl 16) or (((p shr 8 and 0xFF) * f).toInt() shl 8) or ((p and 0xFF) * f).toInt()
                    }
                }
            }
        }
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

    /**
     * `--only`: the picture was drawn and composed at 512-1024 px, so everything outside the mask is a blurry copy of the photo. This puts the
     * photo's own pixels back: it takes the photo at its real resolution (long side up to 2048), stretches the composed picture [file] to that
     * size and blends the two with the same mask, so the part that must stay as it is stays sharp and at the photo's own size and framing.
     * Returns a short note for the result line, or null when nothing was done (the photo is not larger than the picture, or it failed).
     */
    fun restoreOriginalDetail(file: File, photo: File, mask: Mask): String? {
        if (mask.moves || mask.source != null) return null
        return try {
            val gen = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return null
            val up = ImageGenerator.loadUpright(photo, 1600) ?: return null
            val rect = ImageGenerator.fittedRect(photo, mask.size)   // null: the photo was cut to a centred square
            val (ox, oy, rw, rh) = if (rect != null) listOf(0, 0, up.width, up.height) else {
                val side = minOf(up.width, up.height)
                listOf((up.width - side) / 2, (up.height - side) / 2, side, side)
            }
            if (rw <= gen.width && rh <= gen.height) return null
            val region = Bitmap.createBitmap(up, ox, oy, rw, rh)
            val genUp = Bitmap.createScaledBitmap(gen, rw, rh, true)
            // The mask part that belongs to the photo, stretched to the region (bilinear).
            val mx0 = rect?.left ?: 0; val my0 = rect?.top ?: 0
            val mw = rect?.width() ?: mask.size; val mh = rect?.height() ?: mask.size
            var m = FloatArray(rw * rh)
            for (y in 0 until rh) {
                val fy = (my0 + (y + 0.5f) * mh / rh - 0.5f).coerceIn(0f, mask.size - 1f)
                val y0 = fy.toInt(); val y1 = minOf(y0 + 1, mask.size - 1); val ty = fy - y0
                for (x in 0 until rw) {
                    val fx = (mx0 + (x + 0.5f) * mw / rw - 0.5f).coerceIn(0f, mask.size - 1f)
                    val x0 = fx.toInt(); val x1 = minOf(x0 + 1, mask.size - 1); val tx = fx - x0
                    val top = mask.data[y0 * mask.size + x0] * (1 - tx) + mask.data[y0 * mask.size + x1] * tx
                    val bot = mask.data[y1 * mask.size + x0] * (1 - tx) + mask.data[y1 * mask.size + x1] * tx
                    m[y * rw + x] = top * (1 - ty) + bot * ty
                }
            }
            val r = (rw / 140).coerceAtLeast(2)
            m = boxBlur(boxBlur(m, rw, rh, r), rw, rh, r)
            for (i in m.indices) m[i] = ((m[i] - 0.05f) / 0.9f).coerceIn(0f, 1f)
            val a = IntArray(rw * rh); val b = IntArray(rw * rh)
            region.getPixels(a, 0, rw, 0, 0, rw, rh)
            genUp.getPixels(b, 0, rw, 0, 0, rw, rh)
            val out = IntArray(rw * rh)
            for (i in out.indices) {
                val k = m[i]
                fun ch(shift: Int): Int = (((b[i] shr shift) and 0xFF) * k + ((a[i] shr shift) and 0xFF) * (1f - k) + 0.5f).toInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
            val result = Bitmap.createBitmap(out, rw, rh, Bitmap.Config.ARGB_8888)
            val jpg = file.extension.equals("jpg", ignoreCase = true)
            file.outputStream().use { result.compress(if (jpg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 95, it) }
            tr("original detail restored → ${rw}x$rh", "detalle original recuperado → ${rw}x$rh")
        } catch (t: Throwable) {
            android.util.Log.w("PhotoMask", "could not restore the photo's detail", t)
            null
        }
    }

    // ------------------------------------------------------------------ light: colour match and shadow

    /**
     * Moves the kept pixels ([orig] where [m] is high) part of the way towards the brightness and colour of the new surroundings ([gen]
     * where [m] is ~0), in CIE Lab: Reinhard's colour transfer, but weak (brightness 50 %, spread within 0.85-1.2, colour 25 %), so a red car stays red.
     */
    private fun matchColour(orig: IntArray, gen: IntArray, m: FloatArray) {
        val lo = FloatArray(3); val so = FloatArray(3); val lb = FloatArray(3); val sb = FloatArray(3)
        val no = stats(orig, m, true, lo, so); val nb = stats(gen, m, false, lb, sb)
        if (no < 200 || nb < 200) return
        val gain = floatArrayOf(
            (sb[0] / so[0].coerceAtLeast(1e-3f)).coerceIn(0.85f, 1.2f),
            1f, 1f
        )
        val mix = floatArrayOf(0.5f, 0.25f, 0.25f)
        val lab = FloatArray(3)
        for (i in orig.indices) {
            if (m[i] < 0.01f) continue
            rgbToLab(orig[i], lab)
            for (c in 0 until 3) {
                val shifted = (lab[c] - lo[c]) * (if (c == 0) gain[0] else 1f) + lb[c]
                lab[c] = lab[c] * (1f - mix[c]) + shifted * mix[c]
            }
            orig[i] = labToRgb(lab)
        }
    }

    /** Mean and standard deviation of L, a, b over the pixels with [m] > 0.6 ([inside]) or < 0.02; returns how many pixels. */
    private fun stats(px: IntArray, m: FloatArray, inside: Boolean, mean: FloatArray, sd: FloatArray): Int {
        val lab = FloatArray(3)
        var n = 0
        val sum = DoubleArray(3); val sq = DoubleArray(3)
        val step = (px.size / 200_000).coerceAtLeast(1)  // a sample is enough
        var i = 0
        while (i < px.size) {
            if (if (inside) m[i] > 0.6f else m[i] < 0.02f) {
                rgbToLab(px[i], lab)
                for (c in 0 until 3) { val v = lab[c].toDouble(); sum[c] = sum[c] + v; sq[c] = sq[c] + v * v }
                n++
            }
            i += step
        }
        if (n == 0) return 0
        for (c in 0 until 3) { mean[c] = (sum[c] / n).toFloat(); sd[c] = Math.sqrt((sq[c] / n - (sum[c] / n) * (sum[c] / n)).coerceAtLeast(0.0)).toFloat() }
        return n
    }

    private fun lin(c: Float) = if (c <= 0.04045f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    private fun gam(c: Float) = (if (c <= 0.0031308f) 12.92f * c else (1.055 * Math.pow(c.toDouble(), 1 / 2.4) - 0.055).toFloat()).coerceIn(0f, 1f)
    private fun fLab(t: Float) = if (t > 0.008856f) Math.cbrt(t.toDouble()).toFloat() else 7.787f * t + 16f / 116f
    private fun fInv(t: Float) = if (t * t * t > 0.008856f) t * t * t else (t - 16f / 116f) / 7.787f

    private fun rgbToLab(p: Int, out: FloatArray) {
        val r = lin((p shr 16 and 0xFF) / 255f); val g = lin((p shr 8 and 0xFF) / 255f); val b = lin((p and 0xFF) / 255f)
        val x = 0.4124564f * r + 0.3575761f * g + 0.1804375f * b
        val y = 0.2126729f * r + 0.7151522f * g + 0.0721750f * b
        val z = 0.0193339f * r + 0.1191920f * g + 0.9503041f * b
        val fx = fLab(x / 0.95047f); val fy = fLab(y); val fz = fLab(z / 1.08883f)
        out[0] = 116f * fy - 16f; out[1] = 500f * (fx - fy); out[2] = 200f * (fy - fz)
    }

    private fun labToRgb(lab: FloatArray): Int {
        val fy = (lab[0] + 16f) / 116f; val fx = fy + lab[1] / 500f; val fz = fy - lab[2] / 200f
        val x = 0.95047f * fInv(fx); val y = fInv(fy); val z = 1.08883f * fInv(fz)
        val r = 3.2404542f * x - 1.5371385f * y - 0.4985314f * z
        val g = -0.9692660f * x + 1.8760108f * y + 0.0415560f * z
        val b = 0.0556434f * x - 0.2040259f * y + 1.0572252f * z
        return (0xFF shl 24) or ((gam(r) * 255f + 0.5f).toInt() shl 16) or ((gam(g) * 255f + 0.5f).toInt() shl 8) or (gam(b) * 255f + 0.5f).toInt()
    }

    /**
     * A soft contact shadow: the bottom strip of the kept part, moved down and blurred, as a 0..~0.45 map to darken the surroundings with.
     * Null when the object touches the bottom edge of the picture (there is no floor to cast it on) or is tiny.
     */
    private fun shadowMap(m: FloatArray, w: Int, h: Int): FloatArray? {
        var minX = w; var maxX = -1; var minY = h; var maxY = -1
        for (y in 0 until h) for (x in 0 until w) if (m[y * w + x] > 0.5f) {
            if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        if (maxY < 0 || maxY >= h - h / 25 || maxX - minX < w / 12) return null
        val band = ((maxY - minY) * 0.10f).toInt().coerceAtLeast(3)
        val down = (band * 0.8f).toInt().coerceAtLeast(2)
        val s = FloatArray(w * h)
        for (y in maxY - band..maxY) {
            val ty = y + down
            if (ty >= h) continue
            for (x in minX..maxX) if (m[y * w + x] > 0.5f) s[ty * w + x] = 1f
        }
        val r = ((maxX - minX) / 14).coerceAtLeast(3)
        val blurred = boxBlur(boxBlur(s, w, h, r), w, h, r)
        var peak = 0f
        for (v in blurred) if (v > peak) peak = v
        if (peak < 1e-3f) return null
        val k = 0.45f / peak
        for (i in blurred.indices) blurred[i] = (blurred[i] * k).coerceAtMost(0.45f)
        return blurred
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
