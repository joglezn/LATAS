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

    /** One entry per document page (the best piece of it); empty when [hits] is. With [reply], only the pieces it drew on. */
    fun build(all: List<Hit>, reply: String = ""): String {
        val hits = usedBy(all, reply)
        if (hits.isEmpty()) return ""
        val seen = HashSet<Pair<Long, Int>>()
        val unique = hits.filter { it.chunkId > 0 && seen.add(it.docId to it.page) }
        if (unique.isEmpty()) return ""
        return "\n\n" + tr("📚 Sources consulted:", "📚 Fuentes consultadas:") + "\n" + unique.mapIndexed { i, h ->
            "[${i + 1}] ${h.docName}${if (h.topic.isNotEmpty()) " [${h.topic}]" else ""} · " + tr("p.", "pág.") + "${h.page} · " + tr("piece", "frag.") + " ${h.chunkId}"
        }.joinToString("\n")
    }

    /** A source line found in a message: where it is in the text, and the piece it points to. */
    class Ref(val start: Int, val end: Int, val chunkId: Long)

    fun parse(text: String): List<Ref> =
        line.findAll(text).mapNotNull { m -> m.groupValues[4].toLongOrNull()?.let { Ref(m.range.first, m.range.last + 1, it) } }.toList()
}
