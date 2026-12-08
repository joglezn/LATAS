// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.text.Normalizer

/** Where the words of a PDF page are on it, so the viewer can highlight a quote or a search (PDFBox for Android; nothing leaves the phone). */
object PageText {
    /** The words of a page, folded (lower case, no accents, letters and digits only), and each one's box in page fractions 0..1: left, top, right, bottom. */
    class Words(val norm: List<String>, val box: FloatArray)

    private val accents = Regex("\\p{Mn}+")

    fun fold(word: String): String = accents.replace(Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD), "").filter { it.isLetterOrDigit() }

    fun foldAll(text: String): List<String> = text.split(Regex("\\s+")).map { fold(it) }.filter { it.isNotEmpty() }

    /** The words of page [page] (1 = first) with their places, or null if it cannot be read. */
    fun words(context: Context, pdf: File, page: Int): Words? = try {
        PDFBoxResourceLoader.init(context.applicationContext)
        PDDocument.load(pdf).use { doc ->
            val pg = doc.getPage((page - 1).coerceIn(0, doc.numberOfPages - 1))
            val crop = pg.cropBox ?: pg.mediaBox
            val turned = pg.rotation % 180 != 0
            val pw = if (turned) crop.height else crop.width
            val ph = if (turned) crop.width else crop.height
            val norm = ArrayList<String>()
            val boxes = ArrayList<Float>()
            val stripper = object : PDFTextStripper() {
                override fun writeString(text: String, positions: MutableList<TextPosition>) {
                    var cur = StringBuilder()
                    var l = 0f; var t = 0f; var r = 0f; var b = 0f
                    fun flush() {
                        if (cur.isNotEmpty()) {
                            val f = fold(cur.toString())
                            if (f.isNotEmpty()) { norm.add(f); boxes.add(l / pw); boxes.add(t / ph); boxes.add(r / pw); boxes.add(b / ph) }
                            cur = StringBuilder()
                        }
                    }
                    for (p in positions) {
                        val u = p.unicode ?: continue
                        if (u.isBlank()) { flush(); continue }
                        val x = p.xDirAdj; val y = p.yDirAdj; val w = p.widthDirAdj; val h = p.heightDir
                        if (cur.isEmpty()) { l = x; r = x + w; t = y - h; b = y }
                        else { l = minOf(l, x); r = maxOf(r, x + w); t = minOf(t, y - h); b = maxOf(b, y) }
                        cur.append(u)
                    }
                    flush()
                }
            }
            stripper.startPage = page; stripper.endPage = page
            stripper.getText(doc)
            Words(norm, boxes.toFloatArray())
        }
    } catch (_: Throwable) { null }

    /** The folded words of every page, for searching the whole document; [onPage] reports the progress. */
    fun allPages(context: Context, pdf: File, onPage: (Int, Int) -> Unit = { _, _ -> }): List<List<String>> = try {
        PDFBoxResourceLoader.init(context.applicationContext)
        PDDocument.load(pdf).use { doc ->
            val n = doc.numberOfPages
            val stripper = PDFTextStripper()
            (1..n).map { p ->
                stripper.startPage = p; stripper.endPage = p
                onPage(p, n)
                foldAll(stripper.getText(doc))
            }
        }
    } catch (_: Throwable) { emptyList() }

    /** Start indexes in [words] where the words of [query] follow one another (each one is contained in the page's word). */
    fun find(words: List<String>, query: List<String>): List<Int> {
        if (query.isEmpty() || words.size < query.size) return emptyList()
        val out = ArrayList<Int>()
        for (i in 0..words.size - query.size) {
            var ok = true
            for (j in query.indices) if (!words[i + j].contains(query[j])) { ok = false; break }
            if (ok) out.add(i)
        }
        return out
    }

    /** The first [limit] words of a quote located in [words]: the (start, end) of the best run, or null. */
    fun locate(words: List<String>, quote: List<String>, limit: Int = 80): IntRange? {
        val q = quote.take(limit)
        if (q.size < 3 || words.isEmpty()) return null
        for (seed in intArrayOf(5, 3)) {
            val head = q.take(minOf(seed, q.size))
            val at = find(words, head).firstOrNull { i -> words[i] == head[0] } ?: continue
            var j = 0
            var k = at
            var last = at
            while (k < words.size && j < q.size && k < at + q.size * 2) {
                if (words[k] == q[j]) { last = k; j++ }
                k++
            }
            return at..last
        }
        // The page's words may come in another order than the piece's (columns, tables): the densest stretch of the page that has the piece's words.
        val set = q.toSet()
        if (set.size < 5) return null
        val seen = HashSet<String>()
        val hit = IntArray(words.size) { if (words[it] in set) 1 else 0 }
        val win = minOf(q.size, words.size)
        var sum = hit.take(win).sum()
        var best = sum; var bestAt = 0
        for (i in 1..words.size - win) { sum += hit[i + win - 1] - hit[i - 1]; if (sum > best) { best = sum; bestAt = i } }
        if (best < maxOf(5, win * 4 / 10)) return null
        var first = bestAt; while (hit[first] == 0) first++
        var last = bestAt + win - 1; while (hit[last] == 0) last--
        return if (last >= first) first..last else null
    }
}
