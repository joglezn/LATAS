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
    /** `--refine`: an extra low-noise pass over the whole picture (NPU models). */
    val refine: Boolean = false,
    /** `--free`: no realism defaults (proportions / invented objects); the prompt is taken at its word. */
    val free: Boolean = false,
    /** `--steps N`: sampling steps instead of the model's default (clamped per model). */
    val steps: Int? = null,
    /** `--size N`: picture size for the CPU models (512-1024). */
    val size: Int? = null,
    /** `--cfg X`: guidance for the CPU models (1 = off; 1.5-2 makes the negative prompt count, at twice the time). */
    val cfg: Float? = null
) {
    companion object {
        private val sizeOpt = Regex("--size\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val cfgOpt = Regex("--cfg\\s+(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
        private val stepsOpt = Regex("--steps\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val countOpt = Regex("--n\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val bigOpt = Regex("--x4\\b", RegexOption.IGNORE_CASE)
        private val freeOpt = Regex("--free\\b", RegexOption.IGNORE_CASE)
        private val refineOpt = Regex("--refine\\b", RegexOption.IGNORE_CASE)
        private val noUpOpt = Regex("--noup\\b", RegexOption.IGNORE_CASE)
        private val seedOpt = Regex("--seed\\s+(\\d+)", RegexOption.IGNORE_CASE)

        /** Parses what follows "/img"; null when there is no prompt. */
        fun parse(args: String): DirectImage? {
            var rest = args
            val size = sizeOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()
            rest = sizeOpt.replace(rest, " ")
            val cfg = cfgOpt.find(rest)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()
            rest = cfgOpt.replace(rest, " ")
            val steps = stepsOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()
            rest = stepsOpt.replace(rest, " ")
            val count = countOpt.find(rest)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 4) ?: 1
            rest = countOpt.replace(rest, " ")
            val seed = seedOpt.find(rest)?.groupValues?.get(1)?.toLongOrNull()
            rest = seedOpt.replace(rest, " ")
            val big = bigOpt.containsMatchIn(rest)
            rest = bigOpt.replace(rest, " ")
            val noUp = noUpOpt.containsMatchIn(rest)
            rest = noUpOpt.replace(rest, " ")
            val refine = refineOpt.containsMatchIn(rest)
            rest = refineOpt.replace(rest, " ")
            val free = freeOpt.containsMatchIn(rest)
            rest = freeOpt.replace(rest, " ")
            val parts = rest.split('|', limit = 2)
            val prompt = parts[0].trim().replace(Regex("\\s+"), " ")
            if (prompt.isEmpty()) return null
            val negative = parts.getOrNull(1)?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
            return DirectImage(prompt, negative, count, seed, big, noUp, refine, free, steps, size, cfg)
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
            "cubis|pintura|painting|ilustraci|illustration|dibujo|drawing|sketch|boceto|pixar|disney|musculos|muscular",
        RegexOption.IGNORE_CASE
    )

    /** True for a photographic / ordinary request, where realistic human proportions are wanted. */
    fun applies(text: String) = !stylised.containsMatchIn(text)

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
