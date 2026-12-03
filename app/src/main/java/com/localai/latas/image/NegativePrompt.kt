// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

/**
 * The negative prompt of the NPU models. CLIP reads 77 tokens (BOS + 75 + EOS) and the engine cuts the rest, so what comes
 * first is what counts. The old order (default list first, the user's text last) lost everything after the 75th token: the
 * rest of the default list and the user's own negatives. Here the order is by priority and whole tags are kept or dropped:
 *
 *  1. what the user asked to avoid (their own `--neg`, the text model's "sin gente", the photo layer), capped at [USER_BUDGET] so it
 *     can never push the default out;
 *  2. the default list, 3. the "no invented objects" layer, 4. the "human proportions" layer, in the room that is left.
 *
 * Tags are compared without case and repeated ones are dropped. Token counts are an estimate, ceil(1.5 per word) plus the comma: measured
 * against CLIP's tokenizer on 90 typical tags it is 0.8 too high per tag on average (never more than 2 too high or 1 too low), so a list that
 * fits the estimate fits the window; the engine's cut stays as the safety net.
 */
object NegativePrompt {
    /**
     * CLIP keeps 75 tokens of text (77 minus BOS and EOS). The budgets below are in units of [estimate], which runs about 25 % above the real
     * count (see above), so 90 estimated units come to about 70 real tokens: under the window with a margin for the tags that count worse than average.
     */
    const val WINDOW = 90

    /** Most of the window the user's part (their negatives and the photo layer) may take, so it can never push the default out. */
    const val USER_BUDGET = 45

    fun tags(text: String?): List<String> = text.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun estimate(tag: String): Int = kotlin.math.ceil(tag.trim().split(Regex("\\s+")).size * 1.5).toInt() + 1

    private fun dedupe(list: List<String>, seen: MutableSet<String> = mutableSetOf()): List<String> =
        list.filter { seen.add(it.lowercase()) }

    /** The tags that fit in [budget] estimated tokens, in order; a tag that does not fit is skipped and shorter ones after it may still go in. */
    fun fit(list: List<String>, budget: Int): List<String> {
        var used = 0
        val out = mutableListOf<String>()
        for (t in list) {
            val c = estimate(t)
            if (used + c <= budget) { out += t; used += c }
        }
        return out
    }

    fun build(user: String?, default: String, always: String?, realistic: String?, safety: String? = null): String {
        val seen = mutableSetOf<String>()
        val u = fit(dedupe(tags(user), seen), USER_BUDGET)
        val used = u.sumOf { estimate(it) }
        // The content filters' terms come first: they are the last to be cut when the window is full.
        val rest = dedupe(tags(safety) + tags(default) + tags(always) + tags(realistic), seen)
        return (u + fit(rest, WINDOW - used)).joinToString(", ")
    }
}
