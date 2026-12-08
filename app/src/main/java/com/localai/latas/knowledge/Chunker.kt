// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

/** A piece of text and the page it starts on. */
data class Piece(val page: Int, val text: String)

/**
 * Cuts the pages of a document into pieces of about 700 characters (450 when precise), along paragraph and sentence
 * limits, with a short overlap so an answer that straddles a cut is still found whole in one piece.
 *
 * Titles are followed: a numbered section ("14.7 Check the tyre pressure"), a clause or chapter heading, a line in capitals. A piece never
 * mixes two sections, and one whose section title is not in its own text starts with it in brackets, so a table of figures keeps
 * the words of the title it hangs from and a question that uses them finds it.
 */
object Chunker {
    private const val MIN_USEFUL = 40
    /** A new section closes the piece being built when that already has this much text of its own. */
    private const val SPLIT_AT_SECTION = 150

    private class Unit(val text: String, val section: String, val context: String, val startsSection: Boolean)

    /** [precise]: smaller pieces (450 characters), so a match points at the exact passage; standard is 700. */
    fun chunk(pages: List<String>, precise: Boolean = false): List<Piece> {
        val TARGET = if (precise) 450 else 700
        val MAX = if (precise) 700 else 1000
        val OVERLAP = 150
        val out = ArrayList<Piece>()
        val buf = StringBuilder()
        var bufPage = 1
        var fresh = 0 // characters in buf that are new (not the overlap carried from the previous piece)
        var bufSection = ""
        var bufContext = ""
        val state = Titles()

        fun emit(t: String) {
            if (t.length < MIN_USEFUL) return
            // The title the piece hangs from, when its own text does not begin with it.
            val text = if (bufContext.isNotEmpty() && !t.take(bufSection.length + 40).contains(bufSection.ifEmpty { bufContext })) "[$bufContext] $t" else t
            out.add(Piece(bufPage, text))
        }

        fun flush(keepTail: Boolean) {
            val t = buf.toString().trim()
            emit(t)
            val tail = if (keepTail && t.length > OVERLAP) t.takeLast(OVERLAP).let { s -> s.substringAfter(' ', s) } else ""
            buf.setLength(0)
            buf.append(tail)
            fresh = 0
        }

        pages.forEachIndexed { i, raw ->
            val page = i + 1
            state.startPage(page)
            for (unit in units(raw, TARGET, MAX, state, page)) {
                if (unit.startsSection && fresh >= SPLIT_AT_SECTION) { flush(false); bufPage = page }
                if (fresh == 0) { bufPage = page; bufSection = unit.section; bufContext = unit.context }
                if (buf.isNotEmpty() && fresh > 0 && buf.length + unit.text.length + 1 > TARGET) {
                    flush(true)
                    bufPage = page; bufSection = unit.section; bufContext = unit.context
                }
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(unit.text)
                fresh += unit.text.length
            }
        }
        if (fresh > 0) emit(buf.toString().trim())
        return out
    }

    /** Where a document is: the chapter and the section its text belongs to, carried from page to page. */
    private class Titles {
        var chapter = ""
        var section = ""
        var chapterPage = 0
        var sectionPage = 0
        val context: String get() = listOf(chapter, section).filter { it.isNotEmpty() }.joinToString(" › ")

        /** A title does not govern the rest of the document: without being seen again (a running header repeats the chapter on every page) it lapses. */
        fun startPage(page: Int) {
            if (section.isNotEmpty() && page - sectionPage > REACH) section = ""
            if (chapter.isNotEmpty() && page - chapterPage > REACH) { chapter = ""; section = "" }
        }
    }

    /** Pages after a title that its context still applies to. */
    private const val REACH = 2

    private val tocLine = Regex("\\.{3,}|\\(\\s*p[aá]g")
    private val numbered = Regex("^\\d{1,2}(\\.\\d{1,2}){1,3}\\s+\\p{L}.{2,90}$")
    private val keyword = Regex("^(cl[aá]usula|art[ií]culo|cap[ií]tulo|secci[oó]n|t[ií]tulo|anexo|article|chapter|section|appendix)\\s+\\S.{0,80}$", RegexOption.IGNORE_CASE)
    private val markdown = Regex("^#{1,4}\\s+(.{2,100})$")
    private val pageNumber = Regex("^\\d{1,3}\\s+|\\s+\\d{1,3}$")

    private enum class Kind { SECTION, CHAPTER }

    /** The kind of title a line is, or null: a numbered section, a clause / chapter word, a Markdown heading, or a line in capitals. */
    private fun kindOf(line: String): Kind? {
        if (line.length < 4 || line.length > 100 || tocLine.containsMatchIn(line)) return null
        val last = line.last()
        if (last == '.' || last == ',' || last == ';' || last == ':') return null
        if (markdown.matches(line)) return Kind.SECTION
        if (numbered.matches(line) || keyword.matches(line)) return Kind.SECTION
        val bare = line.replace(pageNumber, "").trim()
        val letters = bare.count { it.isLetter() }
        if (letters >= 6 && bare.length <= 70 && bare.count { it.isUpperCase() } >= letters * 0.9 && bare.any { it.isLetter() && bare.split(' ').any { w -> w.count { c -> c.isLetter() } >= 4 } }) return Kind.CHAPTER
        return null
    }

    /** Paragraphs (blank-line separated, PDF line breaks joined), cut at titles, and sentences of any paragraph longer than [MAX]. */
    private fun units(page: String, TARGET: Int, MAX: Int, state: Titles, pageNo: Int): List<Unit> {
        val res = ArrayList<Unit>()
        val para = ArrayList<String>()
        var paraSection = ""
        var paraContext = ""
        var paraStarts = false

        fun closePara() {
            if (para.isEmpty()) return
            // Join the hard line breaks of the PDF; "extra-\nordinary" loses its hyphen.
            val p = para.joinToString("\n").replace(Regex("-\n(?=[a-záéíóúñ])"), "").replace(Regex("\\s*\n\\s*"), " ").replace(Regex("\\s{2,}"), " ").trim()
            para.clear()
            if (p.isEmpty()) return
            if (p.length <= MAX) { res.add(Unit(p, paraSection, paraContext, paraStarts)); paraStarts = false; return }
            val sb = StringBuilder()
            fun add(t: String) { res.add(Unit(t, paraSection, paraContext, paraStarts)); paraStarts = false }
            for (s in p.split(Regex("(?<=[.!?;:])\\s+"))) {
                var sentence = s
                while (sentence.length > MAX) { // no punctuation at all: cut by length
                    if (sb.isNotEmpty()) { add(sb.toString()); sb.setLength(0) }
                    add(sentence.take(MAX))
                    sentence = sentence.drop(MAX)
                }
                if (sb.isNotEmpty() && sb.length + sentence.length + 1 > TARGET) { add(sb.toString()); sb.setLength(0) }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(sentence)
            }
            if (sb.isNotEmpty()) add(sb.toString())
        }

        for (rawLine in page.replace("\r", "").split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) { closePara(); continue }
            when (kindOf(line)) {
                Kind.SECTION -> { closePara(); state.section = line.removePrefix("#").trim(); state.sectionPage = pageNo; paraStarts = true }
                Kind.CHAPTER -> {
                    val c = line.replace(pageNumber, "").trim()
                    // A running header (the same chapter on every page) changes nothing; a different one starts a new chapter.
                    state.chapterPage = pageNo
                    if (c != state.chapter) { closePara(); state.chapter = c; state.section = ""; paraStarts = true }
                    else continue
                }
                null -> {}
            }
            if (para.isEmpty()) { paraSection = state.section; paraContext = state.context }
            para.add(line)
        }
        closePara()
        return res
    }
}
