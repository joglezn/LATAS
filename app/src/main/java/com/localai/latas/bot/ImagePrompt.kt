// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

/**
 * Prompts written for the NPU image models. Their text encoder reads 77 tokens (CLIP) and the small
 * Stable Diffusion models follow a short, consistent list of tags better than a long description, which
 * tends to carry contradictions ("photo" and "oil painting", "night" and "sunset") that the model then
 * mixes. The text model is asked for a short tag list in the style each model likes, and [clean] checks
 * what comes back: it drops repeats, sentences, negations ("no people" makes the model draw people: they go
 * to the negative prompt instead), quality words (added afterwards, once), and one side of any contradiction.
 */
enum class ImagePromptStyle(
    /** Tags added after the model's own, in this order, when there is room. */
    val suffix: List<String>,
    /** Most tags kept from the text model. */
    val maxTags: Int,
    /** A tag longer than this many words is a sentence and is dropped (the first one is kept for SD 2.1). */
    val maxTagWords: Int,
    /** The instruction given to the text model. */
    val instruction: String
) {
    /** NPU 1.5: tag lists work best. */
    SD15(
        suffix = listOf("best quality", "highly detailed", "sharp focus"),
        maxTags = 14,
        maxTagWords = 4,
        instruction = "Reply with ONLY one line of 8 to 12 comma-separated English tags, most important first: " +
            "the subject (with its count: 'one woman', 'two dogs'), one or two key details, the setting, ONE lighting, ONE style. " +
            "Example: one ancient stone castle, rocky island, turquoise ocean, dramatic clouds, sunset, wide shot, photo"
    ),

    /** NPU 2.1: understands a short descriptive phrase better, and needs few quality words. */
    SD21(
        suffix = listOf("highly detailed"),
        maxTags = 9,
        maxTagWords = 14,
        instruction = "Reply with ONLY one line: a short descriptive English phrase of 8 to 14 words (subject with its count, " +
            "setting, action), then 3 or 4 comma-separated tags (ONE style, ONE lighting, ONE shot type). " +
            "Example: a stone castle on a rocky island in a turquoise ocean, clouds, sunset light, photo, wide shot"
    ),

    /** NPU DS (DreamShaper 8): tags, and it likes the usual quality tags and photo or illustration vocabulary. */
    DREAMSHAPER(
        suffix = listOf("masterpiece", "best quality", "highly detailed"),
        maxTags = 14,
        maxTagWords = 4,
        instruction = "Reply with ONLY one line of 8 to 12 comma-separated English tags, most important first: " +
            "the subject (with its count: 'one woman', 'two dogs'), one or two key details, the setting, ONE lighting, ONE style " +
            "(for a photo: 'photo, 85mm, soft light'; for an illustration: 'illustration' or 'anime' plus 'flat colors' or 'detailed shading'). " +
            "Example: one young woman, long red hair, green eyes, forest, soft light, photo, 85mm, shallow depth of field"
    ),

    /**
     * NPU Cyber (CyberRealistic v9, a photorealistic SD 1.5 fine-tune): the same tag list, but photographic by default. The suffix
     * does not name a medium, so a request for an illustration is not contradicted; [clean] adds "photo" for photo and people requests.
     */
    PHOTO(
        suffix = listOf("best quality", "highly detailed"),
        maxTags = 14,
        maxTagWords = 4,
        instruction = "Reply with ONLY one line of 8 to 12 comma-separated English tags, most important first: " +
            "the subject (with its count: 'one woman', 'two dogs'), one or two key details, the setting, ONE lighting, ONE style. " +
            "The model is photorealistic: unless the user asks for a drawing, use 'photo' and photographic words " +
            "('85mm', 'soft light', 'natural skin', 'shallow depth of field'). " +
            "Example: one middle aged man, short grey beard, kind eyes, kitchen, window light, photo, 85mm, shallow depth of field"
    );

    /** Full system prompt: the style's instruction plus the rules every style shares. */
    fun systemPrompt(guarded: Boolean, realistic: Boolean): String =
        "You write prompts for a small text-to-image model (Stable Diffusion). $instruction " +
            "Keep it SHORT and never contradict yourself: choose ONE medium (photo OR illustration), ONE lighting, " +
            "ONE time of day, ONE shot type, ONE colour palette; never put opposites together. Each idea appears once. " +
            "No sentences (except the single phrase when the example has one), no quality words like 'masterpiece' (added later), " +
            "no artist names, no quotes, no explanations. " +
            "Never use 'no', 'without' or 'not': if the user wants something excluded, add a final item " +
            "'NEG: ' followed by the excluded things as tags (e.g. NEG: people, text). " +
            (if (guarded) {
                "Describe ONLY what the user asked for: do not add objects, people, animals or text they did not mention, " +
                    "and nothing floating. " +
                    (if (realistic) "Natural, realistic proportions. "
                    else "Proportions natural for the requested style and subject (anime proportions for anime, a dragon's anatomy for a dragon). ")
            } else "") +
            "Write in English even if the request is in another language."
}

/** A cleaned prompt: the positive text, and things the user excluded (to add to the negative prompt). */
data class ImagePrompt(val positive: String, val negative: String)

object PromptCleaner {

    // Words the model should not repeat: the suffix adds them once.
    private val QUALITY = setOf(
        "masterpiece", "best quality", "high quality", "highly detailed", "ultra detailed", "extremely detailed",
        "very detailed", "detailed", "8k", "4k", "uhd", "hd", "sharp focus", "trending on artstation", "award winning",
        "professional", "intricate details", "ultra realistic", "hyperrealistic"
    )

    /** Groups where only one may stay: {group name -> words}. Words are matched as whole words inside a tag. */
    private data class Group(val name: String, val words: List<String>, val es: List<String> = emptyList())

    private val TIME = listOf(
        Group("night", listOf("night", "nighttime", "midnight", "moonlit", "moonlight", "starry"), listOf("noche", "nocturno", "luz de luna")),
        Group("day", listOf("day", "daytime", "noon", "midday", "sunny", "daylight", "bright sunlight"), listOf("mediodía", "soleado", "de día")),
        Group("sunset", listOf("sunset", "dusk", "golden hour", "twilight", "evening"), listOf("atardecer", "ocaso", "anochecer", "crepúsculo")),
        Group("sunrise", listOf("sunrise", "dawn", "morning"), listOf("amanecer", "alba", "por la mañana"))
    )
    private val MEDIUM = listOf(
        Group("photo", listOf("photo", "photograph", "photography", "photorealistic", "realistic photo", "35mm", "50mm", "85mm", "dslr", "film grain"),
            listOf("foto", "fotografía", "fotografia", "fotorrealista")),
        Group("art", listOf("painting", "oil painting", "watercolor", "illustration", "drawing", "sketch", "cartoon", "anime", "manga",
            "3d render", "digital art", "pixel art", "comic", "concept art", "cel shading"),
            listOf("pintura", "óleo", "oleo", "acuarela", "ilustración", "ilustracion", "dibujo", "boceto", "anime", "manga", "caricatura", "cómic", "comic"))
    )
    private val SHOT = listOf(
        Group("close", listOf("close-up", "closeup", "macro", "headshot", "portrait"), listOf("primer plano", "retrato", "macro")),
        Group("wide", listOf("wide shot", "wide angle", "full body", "aerial view", "panoramic", "landscape", "establishing shot", "long shot"),
            listOf("plano general", "panorámica", "panoramica", "paisaje", "cuerpo entero", "vista aérea"))
    )
    private val COLOUR = listOf(
        Group("mono", listOf("black and white", "monochrome", "grayscale", "greyscale", "sepia"), listOf("blanco y negro", "monocromo", "sepia")),
        Group("colour", listOf("colorful", "vibrant colors", "vibrant colours", "saturated", "vivid colors", "vivid colours"), listOf("colorido", "vibrante", "saturado"))
    )
    private val EXCLUSIVE = listOf(TIME, MEDIUM, SHOT, COLOUR)

    private val LINKS = Regex("\\b(?:standing|sitting|lying|walking|running|flying|floating|on|in|at|with|by|surrounded|over|under|near|beside|next to|against|and|of the|from|into|through|while|that|which)\\b")
    private val ARTICLES = Regex("^(?:a|an|the|some|one of the)\\s+")

    /** Noun phrases of a sentence: split at prepositions and linking words, drop articles, keep short ones. */
    private fun splitSentence(sentence: String, maxWords: Int): List<String> =
        LINKS.split(sentence).map { ARTICLES.replace(it.trim(' ', '.', ','), "").trim() }
            .filter { it.isNotEmpty() && it.split(' ').size <= maxWords }

    private fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()

    private fun hasWord(text: String, word: String): Boolean =
        Regex("(^|[^a-záéíóúñ0-9])" + Regex.escape(word) + "($|[^a-záéíóúñ0-9])").containsMatchIn(text)

    private fun groupOfTag(groups: List<Group>, tag: String): Group? =
        groups.firstOrNull { g -> g.words.any { hasWord(tag, it) } }

    /**
     * Cleans the text model's [raw] reply for [style]. [request] is what the user asked for: when two
     * sides of a contradiction are present, the one the request names (in English or Spanish) stays,
     * otherwise the one written first. Never returns an empty prompt: it falls back to [request].
     */
    fun clean(raw: String, request: String, style: ImagePromptStyle, photoRules: Boolean = true): ImagePrompt {
        var text = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        text = text.trim('"', '\'', '`', '«', '»', '*', ' ').removePrefix("-").removePrefix("•").trim()
        if (text.isBlank() || text.startsWith("⚠️")) return ImagePrompt(request.trim(), "")

        // The marker the instruction asks for: everything after it is excluded.
        val negMatch = Regex("(?i)(?:^|[,;.]\\s*|\\s)NEG\\s*:").find(text)
        val negPart = negMatch?.let { text.substring(it.range.last + 1) }.orEmpty()
        if (negMatch != null) text = text.substring(0, negMatch.range.first)

        val negatives = linkedSetOf<String>()
        negPart.split(',', ';').map { norm(it).trim('.', ' ') }.filter { it.isNotEmpty() }.forEach { negatives += it }

        val tags = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var first = true
        for (piece in text.split(',', ';')) {
            var tag = norm(piece).trim('.', ' ', '"', '\'')
            if (tag.isEmpty()) continue
            // Negations make a diffusion model draw the thing: move them to the negative prompt.
            val neg = Regex("^(?:no|not|without|sin|never|avoid)\\s+(.+)$").find(tag)
            if (neg != null) { negatives += neg.groupValues[1]; continue }
            if (tag in QUALITY) continue
            val pieces = if (tag.split(' ').size > style.maxTagWords && !(first && style == ImagePromptStyle.SD21)) {
                // A sentence where a tag was asked for: keep its noun phrases ("a majestic stone castle standing on a
                // rocky island" -> "majestic stone castle", "rocky island"), so the subject is not lost.
                splitSentence(tag, style.maxTagWords + 2)
            } else listOf(tag)
            first = false
            for (piece2 in pieces) if (piece2.isNotEmpty() && piece2 !in QUALITY && seen.add(piece2)) tags += piece2
        }
        if (tags.isEmpty()) return ImagePrompt(request.trim(), negatives.joinToString(", "))

        // Contradictions: keep one group per exclusive family.
        val req = norm(request)
        var kept = tags.toList()
        for (family in EXCLUSIVE) {
            val present = kept.mapNotNull { groupOfTag(family, it) }.distinct()
            // What the request itself names wins, even if the text model wrote the opposite ("noche" -> not "daytime").
            val named = family.filter { g -> (g.words + g.es).any { hasWord(req, it) } }
            val winner = if (named.size == 1) named.first() else if (present.size >= 2) (named.firstOrNull { it in present } ?: present.first()) else continue
            kept = kept.filter { tag -> groupOfTag(family, tag).let { it == null || it == winner } }
            if (named.size == 1 && winner !in present) kept = kept + winner.words.first()
        }
        // A photo or a person asked for: the illustration-leaning models (the NPU ones) draw anime unless the prompt says photo.
        if (photoRules && RealismGuard.isPhotographic(request)) {
            kept = kept.filter { groupOfTag(MEDIUM, it)?.name != "art" }
            if (kept.none { groupOfTag(MEDIUM, it)?.name == "photo" }) kept = kept.take(3) + "photo" + kept.drop(3)
        }
        kept = kept.take(style.maxTags)

        // The style's own tags (quality words) go last, once, and the 77-token window is respected (about
        // 1.4 tokens per word plus a comma): the model's last tags are the ones that give way.
        fun tokens(list: List<String>) = list.sumOf { t -> (t.split(' ').size * 1.4 + 1).toInt() } + 2
        val extra = style.suffix.filter { s -> kept.none { hasWord(it, s) } }
        val main = kept.toMutableList()
        while (main.size > 3 && tokens(main + extra) > 75) main.removeAt(main.size - 1)
        val out = main + extra.filter { tokens(main + it) <= 75 }
        return ImagePrompt(out.joinToString(", "), negatives.joinToString(", "))
    }
}

/**
 * Z-Image Turbo is distilled and gives almost the same picture for the same request whatever the seed (the same mountain,
 * the same castle, the same face). The prompt is the only thing that can make it vary, so a request gets a few random
 * choices of composition, light, weather and palette (never one the request already names).
 */
object PromptVariety {
    private val GROUPS: List<Pair<Regex, List<String>>> = listOf(
        Regex("(?i)\\b(plano|close|wide|angle|[aá]ngulo|vista|view|aerial|a[eé]rea|panor|lejos|cerca|desde)\\b") to listOf(
            "low angle", "wide shot", "aerial view", "seen from a distance", "symmetrical composition", "rule of thirds composition",
            "panoramic view", "seen from below", "small subject in a vast scene", "medium shot"),
        Regex("(?i)\\b(noche|night|atardecer|sunset|amanecer|sunrise|dawn|dusk|luz|light|sol\\b|sun|luna|moon|ma[nñ]ana|morning|tarde|evening)\\b") to listOf(
            "golden hour", "blue hour", "soft overcast light", "misty morning", "sunrise", "moonlit night", "harsh midday sun",
            "backlit", "dramatic stormy sky", "warm evening light"),
        Regex("(?i)\\b(invierno|winter|nieve|snow|oto[nñ]o|autumn|fall|primavera|spring|verano|summer|lluvia|rain|niebla|fog|tormenta|storm)\\b") to listOf(
            "autumn colours", "fresh snow", "light rain", "fog", "spring flowers", "summer haze", "winter frost", "after the rain"),
        Regex("(?i)\\b(color|colour|colores|colours|blanco y negro|monochrome|pastel|vivid|vibrante|tonos)\\b") to listOf(
            "warm tones", "cool tones", "muted colours", "vivid colours", "pastel colours", "high contrast", "earthy palette")
    )

    /** Up to [count] random modifiers for [request], from groups the request does not already decide. */
    fun pick(request: String, count: Int = 2, rnd: java.util.Random = java.util.Random()): String {
        val free = GROUPS.filter { !it.first.containsMatchIn(request) }.shuffled(rnd)
        return free.take(count).joinToString(", ") { it.second[rnd.nextInt(it.second.size)] }
    }
}
