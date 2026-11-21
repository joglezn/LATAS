// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.video

/** One slide of a presentation: what it says and what it shows ([image] is empty when it was not given). */
data class Slide(val title: String, val text: String, val image: String)

/** What the text model planned: a title, a visual style shared by all the pictures, and the slides. */
data class VideoPlan(val title: String, val style: String, val slides: List<Slide>)

/**
 * The text model plans a presentation in a plain line format instead of JSON: a small model gets a
 * line format right far more often than brackets and quotes, and a half-finished reply still parses.
 *
 *     TITULO_GENERAL: ...
 *     ESTILO_VISUAL: english, tags, shared, by, every, picture
 *     DIAPOSITIVA 1
 *     TITULO: ...
 *     TEXTO: ...
 *     IMAGEN: english, tags
 */
object VideoPlanner {

    /** Seconds a slide stays on screen: about 2 s plus the time to read its text at 3 words per second, between 5 and 15. */
    fun autoSeconds(slide: Slide): Int {
        val words = (slide.title + " " + slide.text).trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        return (2 + Math.round(words / 3.0).toInt()).coerceIn(5, 15)
    }

    /** What the fast image models draw badly (faces and hands): kept out of the pictures, see [avoidCloseups]. Close-ups of objects are fine. */
    const val CLOSEUP_NEGATIVE = "portrait, face, hands, fingers, extra fingers, deformed"

    private val CLOSEUP_TAG = Regex(
        "\\b(portraits?|headshots?|faces?|facial|hands?|fingers?|eyes?|selfie|smil\\w*|lips|mouth|teeth|gazing|staring)\\b",
        RegexOption.IGNORE_CASE
    )

    /** Drops the tags of [image] that ask for a face or a hand (close-ups of anything else stay) and adds "wide shot" when no shot is named; "" when nothing but shot words would be left. */
    fun avoidCloseups(image: String): String {
        val kept = image.split(',').map { it.trim() }.filter { it.isNotEmpty() && !CLOSEUP_TAG.containsMatchIn(it) }
        // Only shot words left (the subject was a face or a hand): nothing to draw, the caller writes another description.
        if (kept.none { t -> !(t.contains("shot", true) || t.contains("view", true) || t.contains("close", true)) }) return ""
        val withShot = if (kept.any { it.contains("shot", true) || it.contains("view", true) || it.contains("landscape", true) || it.contains("close", true) }) kept
            else kept + "wide shot"
        return withShot.joinToString(", ")
    }

    /** System prompt for a presentation of [slides] slides, or of as many as the topic needs when null. */
    fun systemPrompt(slides: Int?): String =
        "Eres un diseñador de presentaciones. Planifica una presentación en vídeo sobre el tema del usuario con " +
            (if (slides != null) "EXACTAMENTE $slides diapositivas. "
            else "las diapositivas que el tema necesite: entre 4 y 10 (4 o 5 para un tema sencillo, hasta 10 para uno con muchas partes). ") +
            "Responde SOLO con este formato, sin nada más:\n" +
            "TITULO_GENERAL: <título corto de la presentación>\n" +
            "ESTILO_VISUAL: <3 a 5 etiquetas en inglés que se repiten en todas las imágenes, p. ej. flat illustration, pastel colors>\n" +
            "DIAPOSITIVA 1\n" +
            "TITULO: <máximo 6 palabras>\n" +
            "TEXTO: <1 o 2 frases cortas, máximo 25 palabras>\n" +
            "IMAGEN: <6 a 8 etiquetas en inglés separadas por comas: el sujeto con su número, la escena, la luz; plano general o primer plano de un objeto>\n" +
            "(y así hasta la última)\n" +
            "Reglas: la primera es la portada y la última la conclusión; cada diapositiva trata UNA idea distinta y la IMAGEN la " +
            "muestra visualmente; la IMAGEN nunca lleva texto, letras, gráficos ni personas famosas; " +
            "la IMAGEN es un plano general, medio o primer plano de paisajes, objetos, edificios, animales o escenas: " +
            "NUNCA caras ni manos, ni de cerca ni de lejos en detalle (los modelos rápidos las dibujan mal); si hace falta una persona, " +
            "que se vea pequeña, de lejos, de espaldas o como silueta; no repitas ideas; " +
            "TITULO y TEXTO en el idioma del tema, IMAGEN siempre en inglés."

    private val SLIDE_HEADER = Regex("(?imu)^\\s*[#*\\s]*(?:diapositiva|slide|lámina|lamina)\\s*(\\d+)\\b[^\\n]*$")
    private val KEY = Regex("(?imu)^\\s*[#*\\s-]*(titulo_general|estilo_visual|titulo|título|texto|imagen|image|text|title)\\s*[:：]\\s*(.*)$")

    private fun clean(s: String) = s.replace("**", "").replace("*", "").replace("`", "").trim().trim('"', '«', '»').trim()

    /** The text has at least one "DIAPOSITIVA n" header: it is a ready-made presentation, not a topic. */
    fun hasSlides(text: String): Boolean = SLIDE_HEADER.containsMatchIn(text)

    /** Parses the model's [raw] reply; at most [max] slides. Returns null when there is no slide at all. */
    fun parse(raw: String, max: Int, topic: String): VideoPlan? {
        val headers = SLIDE_HEADER.findAll(raw).toList()
        if (headers.isEmpty()) return null
        val head = raw.substring(0, headers.first().range.first)
        fun value(block: String, vararg keys: String): String {
            // A value may continue on the following lines until the next key.
            val sb = StringBuilder()
            var capture = false
            for (line in block.lines()) {
                val m = KEY.find(line)
                if (m != null) {
                    capture = m.groupValues[1].lowercase() in keys
                    if (capture) sb.append(m.groupValues[2]).append(' ')
                } else if (capture && line.isNotBlank()) sb.append(line.trim()).append(' ')
            }
            return clean(sb.toString())
        }
        val slides = headers.mapIndexedNotNull { i, h ->
            val end = headers.getOrNull(i + 1)?.range?.first ?: raw.length
            val block = raw.substring(h.range.last + 1, end)
            val title = value(block, "titulo", "título", "title")
            val text = value(block, "texto", "text")
            val image = value(block, "imagen", "image")
            if (title.isEmpty() && text.isEmpty() && image.isEmpty()) null
            else Slide(title.ifEmpty { topic }.take(80), text.take(300), image.take(200))
        }.take(max)
        if (slides.isEmpty()) return null
        return VideoPlan(
            title = value(head, "titulo_general", "titulo", "título").ifEmpty { slides.first().title },
            style = value(head, "estilo_visual"),
            slides = slides
        )
    }
}
