package com.localai.latas.bot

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
