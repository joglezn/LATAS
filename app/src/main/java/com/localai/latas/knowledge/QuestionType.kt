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

    /** Kinds of figure a question can ask for, and the units a piece shows when it holds one: the bit of each is its place in the mask. */
    private val kinds: List<Pair<Regex, Set<String>>> = listOf(
        Regex("(?U)\\b(presi[oó]n|pressure)\\b", RegexOption.IGNORE_CASE) to setOf("bar", "psi", "kpa", "mpa"),
        Regex("(?U)\\b(par de apriete|apriete|torque)\\b", RegexOption.IGNORE_CASE) to setOf("nm", "lbf"),
        Regex("(?U)\\b(capacidad|cantidad|litros?|capacity)\\b", RegexOption.IGNORE_CASE) to setOf("litro", "litros", "ml"),
        Regex("(?U)\\b(holgura|distancia|medida|tensi[oó]n de la cadena|clearance|distance)\\b", RegexOption.IGNORE_CASE) to setOf("mm", "cm"),
        Regex("(?U)\\b(peso|weight|kilos?)\\b", RegexOption.IGNORE_CASE) to setOf("kg"),
        Regex("(?U)\\b(velocidad|revoluciones|speed|rpm)\\b", RegexOption.IGNORE_CASE) to setOf("rpm", "mph"),
        Regex("(?U)\\b(voltios?|amperios?|potencia|voltage|current|power)\\b", RegexOption.IGNORE_CASE) to setOf("volt", "voltio", "amp", "kw")
    )

    /** All the units the questions can ask about (the index marks the pieces that have any of them). */
    val units: List<Set<String>> = kinds.map { it.second }

    /** Bit mask of the kinds of figure the question asks for (a pressure, a torque...); 0 when it asks for none. Pieces with those units are likelier to hold the answer. */
    fun valueKinds(question: String): Int {
        var m = 0
        kinds.forEachIndexed { i, (re, _) -> if (re.containsMatchIn(question)) m = m or (1 shl i) }
        return m
    }
}
