// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import com.localai.latas.tr

/**
 * The line list at the end of an answer that used the user's documents: `[1] manual.pdf · p.12 · frag. 345` (`manual.pdf [Pumps] · …` when another document has the same name, with its topic). Plain text, so it reads
 * the same in Telegram and in the chat of the app; in the app each line is a link that opens the viewer ([parse] finds them again),
 * in Telegram `/source 345` sends that page. The number is the id of the piece, which stays valid while the document stays.
 */
object SourceFooter {
    private val line = Regex("""^\[(\d+)] (.+?) · (?:p\.|pág\.)\s*(\d+) · (?:frag\.|piece)\s*(\d+)[ \t]*$""", RegexOption.MULTILINE)

    /**
     * The pieces the answer actually drew on. A piece is credited with the words of the answer that are in it and in no other piece
     * (a figure, a name, a term only that passage has); the pieces with at least half of the best credit stay, so an answer found in
     * one passage cites that passage alone. If no piece has anything of its own, or [reply] is empty, all of them stay.
     */
    fun usedBy(hits: List<Hit>, reply: String): List<Hit> {
        if (hits.size < 2 || reply.isBlank()) return hits
        val answer = Tokenizer.terms(reply).toSet()
        val terms = hits.map { h -> Tokenizer.terms(h.text.replace(Regex("^\\[[^\\]]{1,200}\\] "), "")).toSet() }
        val credit = hits.indices.map { i ->
            val others = HashSet<String>()
            terms.forEachIndexed { j, t -> if (j != i) others.addAll(t) }
            terms[i].count { it in answer && it !in others }
        }
        val best = credit.max()
        if (best < 1) return hits
        return hits.filterIndexed { i, _ -> credit[i] * 2 >= best }
    }

    private val number = Regex("""\d+(?:[.,]\d+)*""")
    private val quoted = Regex("""«([^»]{8,400})»|"([^"]{8,400})"|“([^”]{8,400})”""")

    /** Text as compared for the check: no accents, lower case, runs of anything else (spaces, punctuation, markdown) as one space. */
    private fun flat(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9]+"), " ").trim()

    /**
     * What in [reply] the pieces in [hits] do not back: figures (two digits or more, or with decimals) that no piece contains, and quoted
     * passages (at least four words, in quotes) that are not in any piece word for word. A figure counts as found when its digits appear
     * in a piece (so "1.200" matches "1200" and "1,200"). This is a plain text check, no model: it cannot tell a right answer from a
     * wrong one, only that a figure or a quotation the answer shows is not in the text it was given, which is how invented details look.
     * Empty when [hits] or [reply] is.
     */
    fun unsupported(hits: List<Hit>, reply: String): List<String> {
        if (hits.isEmpty() || reply.isBlank()) return emptyList()
        val text = hits.joinToString(" ") { it.text }
        val digits = text.replace(Regex("(?<=\\d)[.,\\s](?=\\d)"), "").let { Regex("\\d+").findAll(it).map { m -> m.value }.toSet() }
        val flatText = " " + flat(text) + " "
        val out = LinkedHashSet<String>()
        // Quotes first, and their figures are not judged again.
        var rest = reply
        for (m in quoted.findAll(reply)) {
            val q = m.groupValues.drop(1).first { it.isNotEmpty() }
            if (flat(q).split(' ').size >= 4 && !flatText.contains(" " + flat(q) + " ")) out.add(q.trim())
            rest = rest.replace(m.value, " ")
        }
        for (m in number.findAll(rest)) {
            val v = m.value
            val decimal = v.any { it == '.' || it == ',' } && v.last().isDigit() && v.split('.', ',').last().length != 3
            val d = v.replace(".", "").replace(",", "")
            if (d.length < 2 && !decimal) continue
            if (d in digits || (decimal && v.replace(',', '.').let { x -> text.contains(x) || text.contains(x.replace('.', ',')) })) continue
            out.add(v)
        }
        return out.toList()
    }

    /** One entry per document page (the best piece of it); empty when [hits] is. With [reply], only the pieces it drew on. */
    fun build(all: List<Hit>, reply: String = ""): String {
        val hits = usedBy(all, reply)
        if (hits.isEmpty()) return ""
        val seen = HashSet<Pair<Long, Int>>()
        val unique = hits.filter { it.chunkId > 0 && seen.add(it.docId to it.page) }
        if (unique.isEmpty()) return ""
        val warn = unsupported(all, reply).take(5)
        val check = if (warn.isEmpty()) "" else "\n\n" + tr("⚠️ Not found in the cited text, check before relying on it: ", "⚠️ No aparece en el texto citado, compruébalo antes de fiarte: ") + warn.joinToString("; ") { if (it.length > 60) "«" + it.take(57) + "…»" else it }
        return check + "\n\n" + tr("📚 Sources consulted:", "📚 Fuentes consultadas:") + "\n" + unique.mapIndexed { i, h ->
            "[${i + 1}] ${h.docName}${if (h.topic.isNotEmpty()) " [${h.topic}]" else ""} · " + tr("p.", "pág.") + "${h.page} · " + tr("piece", "frag.") + " ${h.chunkId}"
        }.joinToString("\n")
    }

    /** A source line found in a message: where it is in the text, and the piece it points to. */
    class Ref(val start: Int, val end: Int, val chunkId: Long)

    fun parse(text: String): List<Ref> =
        line.findAll(text).mapNotNull { m -> m.groupValues[4].toLongOrNull()?.let { Ref(m.range.first, m.range.last + 1, it) } }.toList()
}
