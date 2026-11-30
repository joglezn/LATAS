// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

/**
 * The `/img` command: the text is the image prompt exactly as typed (the LLM does not rewrite it).
 *
 *     /img a red fox in the snow, studio photo | blurry, text --n 3 --seed 42
 *
 * After `|` comes the negative prompt; `--n N` makes N variants (1-4); `--seed S` fixes the seed.
 */
data class DirectImage(
    val prompt: String,
    val negative: String?,
    val count: Int,
    val seed: Long?,
    /** `--x4`: upscale to 2048 px (sent as a file) instead of the default 1024. */
    val big: Boolean = false,
    /** `--noup`: keep the plain 512 px picture. */
    val noUpscale: Boolean = false,
    /** `--refine` (1 pass) or `--refine N` / `--refine xN` (1-20): extra low-noise passes over the whole picture (NPU models); 0 = off. */
    val refine: Int = 0,
    /** `--free`: no realism defaults (proportions / invented objects); the prompt is taken at its word. */
    val free: Boolean = false,
    /** `--steps N`: sampling steps instead of the model's default (clamped per model). */
    val steps: Int? = null,
    /** `--size N`: picture size for the CPU models (512-1024). */
    val size: Int? = null,
    /** `--cfg X`: guidance for the CPU models (1 = off; 1.5-2 makes the negative prompt count, at twice the time). */
    val cfg: Float? = null,
    /** `--gpu` / `--cpu`: draw on the GPU or the CPU this time (null = the app's setting). */
    val gpu: Boolean? = null,
    /** `--cache` / `--nocache`: step cache on or off (null = the model's default). */
    val stepCache: Boolean? = null,
    /** `--strength X` (0.1-1): with a photo, how far the picture may depart from it (0.3 small changes, 0.9 almost new). */
    val strength: Float? = null,
    /** `--vary` adds random composition / light / weather choices to the prompt; `--novary` turns it off for Z-Image (null = Z-Image only, for /imagen). */
    val vary: Boolean? = null,
    /** `--sched ays` / `--sched uniform` (NPU XL): sampling schedule; 0 = the default (Align Your Steps), 1 = AYS, 2 = evenly spaced timesteps. */
    val schedule: Int = 0,
    /** `--face keep` / `free` / a number 0-1: with a photo on the NPU models, how long its faces stay pinned; negative = automatic (pinned unless the request talks about the face). */
    val face: Float = -1f,
    /** `--keep X` / `--only X` (Spanish: `--conservar` / `--solo`) (with a photo): what to keep from the photo, or the only part that may change. See [com.localai.latas.image.PhotoMask]. */
    val maskText: String? = null,
    val maskKeep: Boolean = false,
    /** `--raw` with `--keep`: paste the kept part as it is, without the colour match and the contact shadow. */
    val maskRaw: Boolean = false,
    /** `--blend X` (0.1-0.7): strength of the second pass that settles a pasted part into the new scene; null = the default (0.4 with --keep). */
    val blend: Float? = null,
    /** `--noblend`: no second pass. */
    val noBlend: Boolean = false,
    /** `--scale X` (0.2-1.5) with --keep: size of the kept object relative to the photo (around its feet). */
    val maskScale: Float? = null,
    /** `--at where` with --keep: where the kept object goes (left, center, right, far, near, or "0.3,0.8"). */
    val maskAt: String? = null,
    /** `--flip` with --keep: mirror the kept object (it faces the other way). */
    val maskFlip: Boolean = false,
    /** `--view front|back|left|right|3/4|top` with --keep: draw the kept object again from that side (experimental). */
    val viewText: String? = null,
    /** `--as "white police SUV"` with --view: what the object is, for the new drawing. */
    val asText: String? = null,
    /** `--ghost` with --keep: a blurred silhouette of the object (at its final size and place) is in the picture the scene is drawn from. */
    val ghost: Boolean = false,
    /** `--judge` with --keep: the vision model looks at the result and says if the object is too big or too small; the app rescales it (up to twice). */
    val judge: Boolean = false
) {
    companion object {
        private val gpuOpt = Regex("--(gpu|cpu)\\b", RegexOption.IGNORE_CASE)
        private val cacheOpt = Regex("--(no)?cache\\b", RegexOption.IGNORE_CASE)
        private val sizeOpt = Regex("--size\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val cfgOpt = Regex("--cfg\\s+(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
        private val stepsOpt = Regex("--steps\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val countOpt = Regex("--n\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val bigOpt = Regex("--x4\\b", RegexOption.IGNORE_CASE)
        private val freeOpt = Regex("--free\\b", RegexOption.IGNORE_CASE)
        private val refineOpt = Regex("--refine(?:[\\s=]+x?(\\d{1,2})\\b)?", RegexOption.IGNORE_CASE)
        private val noUpOpt = Regex("--noup\\b", RegexOption.IGNORE_CASE)
        private val schedOpt = Regex("--sched(?:ule)?[\\s=]+(ays|uniform)\\b", RegexOption.IGNORE_CASE)
        private val faceOpt = Regex("--face[\\s=]+(keep|free|[01]?[.,]\\d+|[01])(?![\\w.,])", RegexOption.IGNORE_CASE)
        private val seedOpt = Regex("--seed\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val varyOpt = Regex("--(no)?vary\\b", RegexOption.IGNORE_CASE)
        private val maskOpt = Regex("--(keep|only|conservar|mantener|solo|solamente)\\s+([^|]*?)(?=\\s--|\\||$)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val ghostOpt = Regex("--ghost\\b", RegexOption.IGNORE_CASE)
        private val judgeOpt = Regex("--judge\\b", RegexOption.IGNORE_CASE)
        private val flipOpt = Regex("--flip\\b", RegexOption.IGNORE_CASE)
        private val viewOpt = Regex("--view\\b[\\s=]+([^|]*?)(?=\\s--|\\||$)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val asOpt = Regex("--as\\b\\s+([^|]*?)(?=\\s--|\\||$)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val scaleOpt = Regex("--scale[\\s=]+(\\d*[.,]?\\d+)", RegexOption.IGNORE_CASE)
        private val atOpt = Regex("--at\\b\\s+([^|]*?)(?=\\s--|\\||$)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val noBlendOpt = Regex("--noblend\\b", RegexOption.IGNORE_CASE)
        private val blendOpt = Regex("--blend(?:[\\s=]+(\\d*[.,]?\\d+))?", RegexOption.IGNORE_CASE)
        private val rawOpt = Regex("--raw\\b", RegexOption.IGNORE_CASE)
        private val strengthOpt = Regex("--strength\\s+(\\d*[.,]?\\d+)", RegexOption.IGNORE_CASE)

        /** Parses what follows "/img"; null when there is no prompt. */
        fun parse(args: String): DirectImage? {
            var rest = args
            val gpu = gpuOpt.find(rest)?.let { it.groupValues[1].equals("gpu", ignoreCase = true) }
            rest = gpuOpt.replace(rest, " ")
            val cacheMatch = cacheOpt.find(rest)
            val stepCache = cacheMatch?.let { it.groupValues[1].isEmpty() }
            rest = cacheOpt.replace(rest, " ")
            val size = sizeOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()
            rest = sizeOpt.replace(rest, " ")
            val cfg = cfgOpt.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()
            rest = cfgOpt.replace(rest, " ")
            val steps = stepsOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()
            rest = stepsOpt.replace(rest, " ")
            val count = countOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 10) ?: 1
            rest = countOpt.replace(rest, " ")
            val seed = seedOpt.find(rest)?.groupValues?.get(1)?.toLongOrNull()
            rest = seedOpt.replace(rest, " ")
            val varyMatch = varyOpt.find(rest)
            val vary = varyMatch?.let { it.groupValues[1].isEmpty() }
            rest = varyOpt.replace(rest, " ")
            val strength = strengthOpt.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.coerceIn(0.1f, 1f)
            rest = strengthOpt.replace(rest, " ")
            val big = bigOpt.containsMatchIn(rest)
            rest = bigOpt.replace(rest, " ")
            val noUp = noUpOpt.containsMatchIn(rest)
            rest = noUpOpt.replace(rest, " ")
            val refineMatch = refineOpt.find(rest)
            val refine = refineMatch?.let { (it.groupValues[1].toIntOrNull() ?: 1).coerceIn(1, 20) } ?: 0
            rest = refineOpt.replace(rest, " ")
            val schedule = when (schedOpt.find(rest)?.groupValues?.get(1)?.lowercase()) { "ays" -> 1; "uniform" -> 2; else -> 0 }
            rest = schedOpt.replace(rest, " ")
            val face = faceOpt.find(rest)?.groupValues?.get(1)?.lowercase()?.let {
                when (it) { "keep" -> 1f; "free" -> 0f; else -> it.replace(',', '.').toFloatOrNull()?.coerceIn(0f, 1f) ?: -1f }
            } ?: -1f
            rest = faceOpt.replace(rest, " ")
            val ghost = ghostOpt.containsMatchIn(rest)
            rest = ghostOpt.replace(rest, " ")
            val judge = judgeOpt.containsMatchIn(rest)
            rest = judgeOpt.replace(rest, " ")
            val maskFlip = flipOpt.containsMatchIn(rest)
            rest = flipOpt.replace(rest, " ")
            val viewText = viewOpt.find(rest)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            rest = viewOpt.replace(rest, " ")
            val asText = asOpt.find(rest)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            rest = asOpt.replace(rest, " ")
            val maskScale = scaleOpt.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.coerceIn(0.2f, 1.5f)
            rest = scaleOpt.replace(rest, " ")
            val maskAt = atOpt.find(rest)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            rest = atOpt.replace(rest, " ")
            val noBlend = noBlendOpt.containsMatchIn(rest)
            rest = noBlendOpt.replace(rest, " ")
            val blendMatch = blendOpt.find(rest)
            val blend = blendMatch?.let { (it.groupValues[1].replace(',', '.').toFloatOrNull() ?: 0.4f).coerceIn(0.1f, 0.7f) }
            rest = blendOpt.replace(rest, " ")
            val maskRaw = rawOpt.containsMatchIn(rest)
            rest = rawOpt.replace(rest, " ")
            val maskMatch = maskOpt.find(rest)
            val maskText = maskMatch?.groupValues?.get(2)?.trim()?.takeIf { it.isNotEmpty() }
            val maskKeep = maskMatch?.groupValues?.get(1)?.lowercase() in setOf("keep", "conservar", "mantener")
            rest = maskOpt.replace(rest, " ")
            val free = freeOpt.containsMatchIn(rest)
            rest = freeOpt.replace(rest, " ")
            val parts = rest.split('|', limit = 2)
            val prompt = parts[0].trim().replace(Regex("\\s+"), " ")
            if (prompt.isEmpty()) return null
            val negative = parts.getOrNull(1)?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
            return DirectImage(prompt, negative, count, seed, big, noUp, refine, free, steps, size, cfg, gpu, stepCache, strength, vary, schedule, face, maskText, maskKeep, maskRaw, blend, noBlend, maskScale, maskAt, maskFlip, viewText, asText, ghost, judge)
        }
    }
}

/**
 * Default look of every picture, in two layers:
 *  - always (unless `/img --free`): nothing the user did not ask for, no floating objects, anatomy and
 *    proportions that stay consistent *for the requested style* (anime proportions in an anime, a
 *    dragon's anatomy for a dragon, a muscular build for a bodybuilder);
 *  - only for photographic requests: realistic human proportions. Stylised or fantastical requests
 *    (anime, cartoon, dragon, painting…) skip this layer, because "realistic" would fight the style.
 */
object RealismGuard {
    private val stylised = Regex(
        "fantas|surreal|cartoon|caricatur|anime|manga|chibi|c[oó]mic|abstract|monster|monstruo|dragon|drag[oó]n|" +
            "alien|gigante|giant|sci-?fi|ciencia ficci|cyberpunk|steampunk|m[ií]tic|mythic|pixel ?art|low ?poly|" +
            "cubis|pintura|painting|ilustraci|illustration|dibujo|drawing|sketch|boceto|pixar|disney|musculos|muscular|" +
            // Other ways of asking for a drawn / painted look, so that the photo rules never fight them.
            "animad|\\banim[eé]\\b|toon|acuarela|watercolou?r|[oó]leo|oil paint|gouache|carboncillo|charcoal|\\btinta\\b|\\bink\\b|" +
            "ghibli|dreamworks|simpsons|south park|marvel|lineart|line art|vector|flat design|\\b3d\\b|render|cel.?shad|" +
            "concept art|digital art|arte digital|pop art|retro|vintage|pastel|collage|lego|plastilina|clay|voxel|isom[eé]tric|" +
            "cuadro|lienzo|canvas|ilustrad|\\bart\\b|\\barte\\b|art[ií]stic|stylis|stylized|estiliz|cuento|fairy ?tale|storybook",
        RegexOption.IGNORE_CASE
    )

    /** True for a photographic / ordinary request, where realistic human proportions are wanted. */
    fun applies(text: String) = !stylised.containsMatchIn(text)

    /** The negative the bare `/img` template shows: the kind the app adds by default (bad anatomy, objects that were not asked for). */
    const val SUGGESTED_NEGATIVE =
        "bad anatomy, bad hands, extra fingers, extra limbs, deformed, extra objects, floating objects"

    /** Negative prompt layer for every style. */
    const val NEGATIVE_ALWAYS =
        "extra objects, random objects, invented objects, floating objects, duplicate, cloned, " +
            "extra people, extra animals, inconsistent proportions, malformed anatomy"

    /** Negative prompt layer for photographic requests only. */
    const val NEGATIVE_REALISTIC = "unrealistic proportions, distorted proportions, oversized hands, giant head, tiny head"

    /** Added to the prompt the model writes (not to a prompt typed with /img). */
    const val POSITIVE_REALISTIC = "realistic proportions, natural"
    const val POSITIVE_STYLED = "consistent proportions, coherent anatomy"
}

/**
 * Explicit web search requests in free text: "busca en internet …", "búscame en la web …",
 * "search the web for …". Returns the query, or null.
 */
object WebIntent {
    private val pattern = Regex(
        "^\\s*(?:por favor,?\\s*)?(?:b[uú]sca(?:me)?|buscar|investiga|mira|search(?: for)?|look up)\\s+" +
            "(?:en\\s+(?:internet|la\\s+web|google|la\\s+red)|on\\s+the\\s+web|online|the\\s+web\\s+for)\\s*[:,]?\\s*(.+)$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    fun extractQuery(text: String): String? = pattern.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.length >= 2 }

    /** Automatic web search, first stage: does this message need current information? */
    enum class Need { YES, MAYBE, NO }

    // Things that change and a local model cannot know: news, prices, results, weather, "today"…
    private val current = Regex(
        "\\b(noticias?|[uú]ltima hora|actualidad|news|headlines|precios?|cotizaci[oó]n|cu[aá]nto (cuesta|vale|est[aá])|" +
            "prices?|stock|bolsa|ibex|euribor|bitcoin|tipo de cambio|exchange rate|resultados?|marcador|" +
            "qui[eé]n (gan[oó]|va ganando|juega)|score|partido de (hoy|ayer|ma[nñ]ana)|el tiempo|clima|pron[oó]stico|" +
            "llover[aá]|weather|forecast|cartelera|estreno|elecciones|encuesta|" +
            "[uú]ltim[oa]s? (versi[oó]n|modelo|partido|cap[ií]tulo)|latest version|breaking)\\b",
        RegexOption.IGNORE_CASE
    )
    private val question = Regex(
        "\\?|^\\s*(¿\\s*)?(qu[eé]|qui[eé]n(es)?|cu[aá]l(es)?|cu[aá]ndo|d[oó]nde|c[oó]mo|cu[aá]nt[oa]s?|por qu[eé]|" +
            "what|who|which|when|where|how|why|is|are|does|did)\\b",
        RegexOption.IGNORE_CASE
    )
    // Time words alone are a weak signal ("ayer fui al cine"): the model decides.
    private val timeWords = Regex(
        "\\b(hoy|ayer|ma[nñ]ana|ahora mismo|esta (semana|noche|tarde)|este (mes|fin de semana|a[nñ]o)|" +
            "today|yesterday|tomorrow|tonight|this (week|month|year)|right now|horarios?|lanzamiento|" +
            "reci[eé]n|recientes?|latest|recent|currently|actualmente)\\b",
        RegexOption.IGNORE_CASE
    )
    // Greetings and small talk never need the web.
    private val smallTalk = Regex(
        "^\\s*(¿\\s*)?(hola|buenas|buenos d[ií]as|qu[eé] tal|c[oó]mo est[aá]s|gracias|ok|vale|hello|hi|thanks|how are you)\\b",
        RegexOption.IGNORE_CASE
    )
    private val year = Regex("\\b(20[2-9]\\d)\\b")

    /**
     * YES when the message clearly asks for something current, MAYBE for other questions (the
     * text model then decides), NO for chat, orders and very short messages.
     */
    fun needsWeb(text: String): Need {
        val t = text.trim()
        if (t.length < 8 || t.startsWith("/") || smallTalk.containsMatchIn(t)) return Need.NO
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        if (current.containsMatchIn(t)) return Need.YES
        if (year.findAll(t).any { it.value.toInt() >= thisYear - 1 }) return Need.YES
        return if ((question.containsMatchIn(t) || timeWords.containsMatchIn(t)) && t.length >= 12) Need.MAYBE else Need.NO
    }
}

/** Detects "draw me X" style requests in free text (Spanish and English). */
object ImageIntent {

    private val ci = setOf(RegexOption.IGNORE_CASE)

    // Verbs that mean "draw" by themselves: "dibuja un gato", "draw a cat".
    private val drawVerbs = Regex(
        "^\\s*(?:por favor,?\\s+|please\\s+)?(?:dibuja(?:me)?|dibújame|pinta(?:me)?|píntame|draw|paint)\\s+(?:me\\s+)?(.+)$",
        ci
    )

    // Other verbs only count when an image noun follows: "genera una imagen de ...".
    private val makeImage = Regex(
        "^\\s*(?:por favor,?\\s+|please\\s+)?" +
            "(?:genera(?:me)?|crea(?:me)?|haz(?:me)?|quiero|necesito|muéstrame|muestrame|" +
            "generate|create|make|render|show me|i want|i need)\\s+(?:me\\s+)?" +
            "(?:una?|un|unas?|unos?|la|el|an?|the|some)?\\s*" +
            "(?:imagen|imágenes|imagenes|foto|fotografía|fotografia|dibujo|ilustración|ilustracion|" +
            "pintura|retrato|póster|poster|wallpaper|image|picture|photo|drawing|illustration|painting|portrait)\\s*" +
            "(?:de|del|con|sobre|of|with|about|showing)?\\s*(.*)$",
        ci
    )

    /** The subject to draw, or null when [text] is not an image request. */
    fun extractPrompt(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.startsWith("/") || t.length > 600) return null
        drawVerbs.find(t)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        makeImage.find(t)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }
}
