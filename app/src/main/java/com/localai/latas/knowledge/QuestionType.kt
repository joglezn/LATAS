// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

/**
 * Tells a question that asks for a fact ("how many bar does the valve take?") from one that asks to reason ("why does the pump fail
 * at low pressure?"), by its wording. Cheap and predictable, and it does not use the model. Measured on 37 questions written by the
 * same person who chose the words (15 of them to reason): all 37 right, so on other people's wording it will miss some.
 */
object QuestionType {
    private val reasoning = Regex(
        "(?U)\\b(por qu[eé]|porqu[eé]|explica\\w*|compara\\w*|qu[eé] pasa\\w*|consecuencia\\w*|qu[eé] diferencia\\w*|" +
            "c[oó]mo se (forma\\w*|activa\\w*|produce\\w*)|c[oó]mo (funciona\\w*|regula\\w*)|calcula\\w*|diagnostic\\w*|" +
            "why|explain\\w*|compare\\w*|what happens|difference between|how does|how do)\\b",
        setOf(RegexOption.IGNORE_CASE)
    )

    fun needsReasoning(question: String): Boolean = reasoning.containsMatchIn(question)
}
