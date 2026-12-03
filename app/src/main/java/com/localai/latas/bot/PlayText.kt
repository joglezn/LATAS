// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.BuildConfig

/**
 * The Google Play edition has no NPU (no Qualcomm software, no NPU image models, no NPU text plugin). The help and the option lists are written once
 * for both editions and talk about the NPU; this takes out of them what does not exist in the Play edition. In the GitHub edition the text is returned unchanged.
 */
object PlayText {
    /** Lines about NPU-only features (English and Spanish); a line that opens a `<blockquote expandable>` is handled in [OPENING]. */
    private val DROP_LINE = listOf(
        "^• <code>--refine</code>", "^• <code>--sched ays", "^• <code>--face keep", "^<code>--refine x3</code>", "^<code>--sched ays", "^<code>--face keep",
        "^<blockquote expandable><b>/sched</b>", "^NPU XL sampling schedule, saved", "^Calendario de muestreo de NPU XL, guardado", "^E\\.g\\.: <code>/sched uniform</code></blockquote>", "^Ej: <code>/sched uniform</code></blockquote>",
        "^Pictures are upscaled to 1024 px with Real-ESRGAN on the NPU\\.$", "^Las imágenes se amplían a 1024 px con Real-ESRGAN en el NPU\\.$",
        "^• <b>NPU XL</b>", "^• <b>NPU XL 1024", "^• The NPU models write better", "^• Los modelos NPU escriben mejor"
    ).map { Regex(it) }

    /** A line that opens a quote and starts with an NPU-only item: only the item goes, the opening tag stays. */
    private val OPENING = listOf(Regex("(<blockquote expandable>)• <b>NPU SD 2\\.1 (?:or|o) DreamShaper 8</b>[^\\n]*\\n"))

    private val REPLACE: List<Pair<Regex, String>> = listOf(
        Regex("; NPU XL 2-16, (?:default|por defecto) 6; (?:other|otros) NPU 8-50") to "",
        Regex(" and with the NPU models[^\\n]*") to ".",
        Regex(" y con los modelos NPU[^\\n]*") to ".",
        Regex("\\(CPU/GPU/NPU\\)") to "(CPU/GPU)",
        Regex(" \\((?:about 15 s more on the NPU|unos 15 s más en el NPU)\\)") to "",
        Regex("With an NPU model it takes a few minutes \\(it needs the NPU image encoder, one-time download\\); with the CPU ones, several minutes per picture: better an NPU model\\.") to "It takes several minutes per picture.",
        Regex("Con un modelo NPU tarda unos minutos \\(necesita el codificador de imagen del NPU, descarga única\\); con los de CPU, varios minutos por imagen: mejor un modelo NPU\\.") to "Tarda varios minutos por imagen.",
        Regex("With an NPU model it takes a few minutes; with the CPU ones, several minutes per slide\\.") to "It takes several minutes per slide.",
        Regex("Con un modelo NPU tarda unos minutos; con los de CPU, varios minutos por diapositiva\\.") to "Tarda varios minutos por diapositiva.",
        Regex("With an NPU model it takes a few minutes; with the CPU ones, several minutes per slide") to "It takes several minutes per slide",
        Regex("Con un modelo NPU tarda pocos minutos; con los de CPU, varios minutos por diapositiva") to "Tarda varios minutos por diapositiva",
        Regex(" --refine x4</code>") to "</code>",
        Regex("The NPU models and DreamShaper tend towards") to "DreamShaper tends towards",
        Regex("Los modelos NPU y DreamShaper tienden al") to "DreamShaper tiende al",
        Regex("<code>--refine x3</code> \\(NPU\\), ") to "",
        Regex("<code>--refine x3</code> \\(NPU\\)") to "",
        Regex(" \\(with a photo, non-NPU models\\)") to " (with a photo)",
        Regex(" \\(con foto, modelos no NPU\\)") to " (con foto)"
    )

    fun clean(text: String): String {
        if (!BuildConfig.EDITION_PLAY) return text
        var t = text
        for (rx in OPENING) t = rx.replace(t) { it.groupValues[1] }
        t = t.lines().filterNot { l -> DROP_LINE.any { it.containsMatchIn(l) } }.joinToString("\n")
        for ((rx, rep) in REPLACE) t = rx.replace(t, rep)
        return t
    }
}
