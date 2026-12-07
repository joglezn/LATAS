// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

/** A piece of text and the page it starts on. */
data class Piece(val page: Int, val text: String)

/**
 * Cuts the pages of a document into pieces of about 700 characters (450 when precise), along paragraph and sentence
 * limits, with a short overlap so an answer that straddles a cut is still found whole in one piece.
 */
object Chunker {
    private const val MIN_USEFUL = 40

    /** [precise]: smaller pieces (450 characters), so a match points at the exact passage; standard is 700. */
    fun chunk(pages: List<String>, precise: Boolean = false): List<Piece> {
        val TARGET = if (precise) 450 else 700
        val MAX = if (precise) 700 else 1000
        val OVERLAP = 150
        val out = ArrayList<Piece>()
        val buf = StringBuilder()
        var bufPage = 1
        var fresh = 0 // characters in buf that are new (not the overlap carried from the previous piece)

        fun flush() {
            val t = buf.toString().trim()
            if (t.length >= MIN_USEFUL) out.add(Piece(bufPage, t))
            val tail = if (t.length > OVERLAP) t.takeLast(OVERLAP).let { s -> s.substringAfter(' ', s) } else ""
            buf.setLength(0)
            buf.append(tail)
            fresh = 0
        }

        pages.forEachIndexed { i, raw ->
            val page = i + 1
            for (unit in units(raw, TARGET, MAX)) {
                if (fresh == 0) bufPage = page
                if (buf.isNotEmpty() && fresh > 0 && buf.length + unit.length + 1 > TARGET) {
                    flush()
                    bufPage = page
                }
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(unit)
                fresh += unit.length
            }
        }
        if (fresh > 0) {
            val rest = buf.toString().trim()
            if (rest.length >= MIN_USEFUL) out.add(Piece(bufPage, rest))
        }
        return out
    }

    /** Paragraphs (blank-line separated, PDF line breaks joined), and sentences of any paragraph longer than [MAX]. */
    private fun units(page: String, TARGET: Int, MAX: Int): List<String> {
        val res = ArrayList<String>()
        for (para in page.replace("\r", "").split(Regex("\n\\s*\n"))) {
            // Join the hard line breaks of the PDF; "extra-\nordinary" loses its hyphen.
            val p = para.replace(Regex("-\n(?=[a-záéíóúñ])"), "").replace(Regex("\\s*\n\\s*"), " ").replace(Regex("\\s{2,}"), " ").trim()
            if (p.isEmpty()) continue
            if (p.length <= MAX) { res.add(p); continue }
            val sb = StringBuilder()
            for (s in p.split(Regex("(?<=[.!?;:])\\s+"))) {
                var sentence = s
                while (sentence.length > MAX) { // no punctuation at all: cut by length
                    if (sb.isNotEmpty()) { res.add(sb.toString()); sb.setLength(0) }
                    res.add(sentence.take(MAX))
                    sentence = sentence.drop(MAX)
                }
                if (sb.isNotEmpty() && sb.length + sentence.length + 1 > TARGET) { res.add(sb.toString()); sb.setLength(0) }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(sentence)
            }
            if (sb.isNotEmpty()) res.add(sb.toString())
        }
        return res
    }
}
