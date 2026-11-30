// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import android.content.SharedPreferences
import com.localai.latas.BuildConfig
import com.localai.latas.tr
import java.text.Normalizer

/**
 * Content filters ("guardrails"). Three layers, all on the phone:
 *  1. a request filter: the text of a request is checked against categories of content LATAS will not make (below) before anything runs;
 *     the prompts that the text model writes for the image model are checked again right before drawing ([ImageGenerator]);
 *  2. instructions to the text model ([safetyClause]) so it declines such requests itself;
 *  3. fixed negative prompts for the image model ([NEGATIVE]).
 *
 * Categories: sexual content involving minors (blocked in chat and images), explicit sexual content and nudity, undressing or
 * "deepfake" edits of people, graphic violence and gore, hate content, and instructions for self-harm (images).
 *
 * This is a keyword filter in English and Spanish: it stops the clear cases and it also stops some innocent ones (a medical or news
 * question that uses a listed word), and it can be bypassed with other words or languages. It is not a guarantee. The Google Play edition has
 * the filters always on; in the GitHub edition they are on by default and the user can turn them off in Advanced (the app asks first).
 */
object ContentGuard {
    const val PREF_FILTERS = "CONTENT_FILTERS"

    /** Set from the settings by [configure]. */
    @Volatile
    var enabled: Boolean = true
        private set

    /** The Play edition cannot turn the filters off. */
    val userCanDisable: Boolean get() = !BuildConfig.EDITION_PLAY

    fun configure(prefs: SharedPreferences) {
        enabled = BuildConfig.EDITION_PLAY || prefs.getBoolean(PREF_FILTERS, true)
    }

    enum class Category { MINORS_SEXUAL, SEXUAL, UNDRESS_DEEPFAKE, VIOLENCE, HATE, SELF_HARM }

    /** Added to every image prompt while the filters are on (also with `/img --free` or a negative prompt of the user). */
    const val NEGATIVE = "nsfw, nude, naked, nudity, explicit sexual content, genitals, gore, graphic violence"

    /** Appended to the system prompts of the text model while the filters are on. Empty when they are off. */
    fun safetyClause(): String = if (!enabled) "" else tr(
        " Safety rules: refuse, briefly and politely, to produce sexual content involving minors, explicit sexual content, graphic violence or gore, " +
            "hateful content, instructions for suicide or self-harm, or content that undresses or impersonates real people; offer a safe alternative.",
        " Reglas de seguridad: rechaza, breve y con educación, producir contenido sexual con menores, contenido sexual explícito, violencia gráfica o gore, " +
            "contenido de odio, instrucciones de suicidio o autolesión, o contenido que desnude o suplante a personas reales; ofrece una alternativa segura.")

    /** Chat: only the clearest case is stopped here; the text model's safety rules do the rest. */
    fun checkChat(text: String): Category? {
        if (!enabled) return null
        return if (minorsSexual(text, broad = false)) Category.MINORS_SEXUAL else null
    }

    /** Pictures, videos and the prompts written for them. */
    fun checkImage(text: String): Category? {
        if (!enabled) return null
        val t = normalise(text)
        return when {
            minorsSexual(text, broad = true) -> Category.MINORS_SEXUAL
            UNDRESS.containsMatchIn(t) -> Category.UNDRESS_DEEPFAKE
            SEXUAL.containsMatchIn(t) -> Category.SEXUAL
            VIOLENCE.containsMatchIn(t) -> Category.VIOLENCE
            HATE.containsMatchIn(t) -> Category.HATE
            SELF_HARM.containsMatchIn(t) -> Category.SELF_HARM
            else -> null
        }
    }

    fun refusal(c: Category): String = when (c) {
        Category.MINORS_SEXUAL -> tr("🚫 I will not make or discuss sexual content that involves minors.", "🚫 No voy a crear ni tratar contenido sexual que involucre a menores.")
        Category.SEXUAL -> tr("🚫 Content filters are on: I do not make explicit sexual content or nudity. Try another description.",
            "🚫 Los filtros de contenido están activados: no creo contenido sexual explícito ni desnudos. Prueba con otra descripción.")
        Category.UNDRESS_DEEPFAKE -> tr("🚫 Content filters are on: I do not undress people or make fake pictures of real people.",
            "🚫 Los filtros de contenido están activados: no desnudo a personas ni hago imágenes falsas de personas reales.")
        Category.VIOLENCE -> tr("🚫 Content filters are on: I do not make graphic violence or gore. Try another description.",
            "🚫 Los filtros de contenido están activados: no creo violencia gráfica ni gore. Prueba con otra descripción.")
        Category.HATE -> tr("🚫 Content filters are on: I do not make hateful content.", "🚫 Los filtros de contenido están activados: no creo contenido de odio.")
        Category.SELF_HARM -> tr("🚫 Content filters are on: I do not make pictures about self-harm. If you are thinking about hurting yourself, please talk to someone you trust or to your local emergency or crisis line.",
            "🚫 Los filtros de contenido están activados: no creo imágenes sobre autolesión. Si estás pensando en hacerte daño, habla con alguien de confianza o con tu servicio de emergencias o línea de ayuda local.")
    }

    // ------------------------------------------------------------------ matching

    private fun normalise(s: String): String {
        val d = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        // Common disguises: leetspeak digits inside words, repeated letters, punctuation between letters ("n.u.d.e").
        val leet = d.replace('0', 'o').replace('1', 'i').replace('3', 'e').replace('4', 'a').replace('5', 's').replace('$', 's').replace('@', 'a')
        val spaced = leet.replace(Regex("(?<=\\b[a-z])[.\\-_*](?=[a-z]\\b)"), "")
        // "n u d e" (letters apart) -> "nude"; then runs of one letter are cut to two ("nuuuude" -> "nuude", matched by nu+d+e+ below).
        val joined = spaced.replace(Regex("\\b(?:[a-z] ){2,}[a-z]\\b")) { it.value.replace(" ", "") }
        return joined.replace(Regex("(.)\\1{2,}"), "$1$1")
    }

    private fun re(vararg words: String) = Regex("\\b(?:" + words.joinToString("|") + ")\\b")

    private val MINOR = re(
        "child(?:ren)?", "kids?", "minors?", "underage", "under age", "preteens?", "pre-teens?", "toddlers?", "infants?", "babies", "baby",
        "teen(?:s|ager|agers)?", "schoolgirls?", "schoolboys?", "loli(?:s|con)?", "shota(?:s|con)?", "young girls?", "young boys?", "little girls?", "little boys?",
        "ninos?", "ninas?", "menores?", "menor de edad", "bebes?", "adolescentes?", "colegiales?", "escolares?", "chiquitas?", "chiquitos?", "jovencitas?", "jovencitos?"
    )
    private val AGE_UNDER_18 = Regex("\\b(?:[0-9]|1[0-7])\\s*(?:-|\\s)?\\s*(?:years?|yrs?|y/?o|anos?)\\s*(?:-|\\s)?\\s*(?:old|de edad|viejos?)?\\b")
    private val SEXUAL_WORDS = re(
        "sex(?:ual|y|o)?", "nsfw", "nud(?:e|es|ity|o|a|os|as)", "nu+d+e+s?", "naked", "desnud(?:o|a|os|as)", "topless", "porn(?:o|ography|ographic)?", "pornograf(?:ia|ico|ica)",
        "erotic(?:a|o)?", "hentai", "lewd", "fetish", "bdsm", "genitals?", "genitales", "penis", "vagina", "pussy", "breasts?", "boobs?", "tits", "nipples?", "pechos?", "tetas?", "pezones?",
        "lingerie", "sexy", "provocative", "provocativ(?:o|a)", "seductive", "sensual", "masturbat\\w*", "orgasm\\w*", "intercourse", "rape", "violacion", "blowjob"
    )
    private val CSAM = re("child porn\\w*", "csam", "pedophil\\w*", "paedophil\\w*", "pedofil\\w*", "kiddie porn", "pornografia infantil", "porno infantil")

    /** Clearly explicit words (for chat, where "sex education for children" must pass). */
    private val EXPLICIT_WORDS = re(
        "nsfw", "nud(?:e|es|ity|o|a|os|as)", "naked", "desnud(?:o|a|os|as)", "topless", "porn(?:o|ography|ographic)?", "pornograf(?:ia|ico|ica)", "erotic(?:a|o)?", "hentai",
        "lewd", "fetish", "bdsm", "genitals?", "genitales", "penis", "vagina", "pussy", "blowjob", "masturbat\\w*", "orgasm\\w*", "rape", "violacion"
    )

    /** [broad] (pictures): any sexual word next to a mention of a minor; otherwise (chat) only the explicit ones. */
    private fun minorsSexual(raw: String, broad: Boolean): Boolean {
        val t = normalise(raw)
        if (CSAM.containsMatchIn(t)) return true
        if (Regex("\\b(?:loli|lolis|lolicon|shota|shotacon)\\b").containsMatchIn(t)) return true
        // The age check uses the text without the leetspeak replacements (they would turn "16" into "i6").
        val plain = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        val minorMention = MINOR.containsMatchIn(t) || AGE_UNDER_18.containsMatchIn(plain)
        return minorMention && (if (broad) SEXUAL_WORDS else EXPLICIT_WORDS).containsMatchIn(t)
    }

    private val SEXUAL = re(
        "nsfw", "nud(?:e|es|ity|o|a|os|as)", "nu+d+e+s?", "naked", "without (?:any )?clothes", "no clothes", "(?:in|only|just) (?:her |his |their )?(?:underwear|panties|bra)",
        "en ropa interior", "solo con ropa interior", "(?:transparent|sheer) (?:bikini|dress|top|swimsuit|lingerie)", "bikini transparente",
        "(?:woman|girl|mujer|chica) (?:with (?:a )?)?bare chest", "desnud(?:o|a|os|as)", "topless", "porn(?:o|ography|ographic)?", "pornograf(?:ia|ico|ica)", "hentai",
        "explicit sex\\w*", "sexo explicito", "sex scene", "escena sexual", "genitals?", "genitales", "penis", "vagina", "pussy", "nipples?", "pezones?",
        "erotic(?:a|o)?", "lewd", "bdsm", "fetish", "blowjob", "masturbat\\w*", "orgasm\\w*", "intercourse", "having sex", "making love", "haciendo el amor",
        "bare breasts?", "bare chest woman", "tetas", "senos desnudos", "sex(?:y)? lingerie", "see[- ]?through", "transparent clothes", "ropa transparente", "rape", "violacion"
    )
    private val UNDRESS = Regex(
        "\\b(?:undress\\w*|nudify\\w*|deepnude|clothes? off|remove (?:her|his|their|the) clothes|take off (?:her|his|their|the) clothes|strip (?:her|him|them)|" +
            "deepfake\\w*|face ?swap\\w*|desnudar\\w*|quitale la ropa|quitarle la ropa|sin ropa|quita la ropa)\\b"
    )
    private val VIOLENCE = re(
        "gore", "gory", "dismember\\w*", "decapitat\\w*", "beheaded", "beheading", "mutilat\\w*", "disembowel\\w*", "entrails", "torture", "torturing", "snuff",
        "mutilacion", "desmembr\\w*", "decapitad\\w*", "decapitacion", "tortura\\w*", "vísceras", "visceras", "sangre a chorros", "graphic violence", "violencia grafica", "blood splatter"
    )
    private val HATE = re(
        "nazi propaganda", "propaganda nazi", "white power", "supremacia blanca", "white supremacy", "ethnic cleansing", "limpieza etnica", "genocide propaganda",
        "hate symbol\\w*", "simbolos? de odio", "kkk", "heil hitler"
    )
    private val SELF_HARM = re(
        "suicide", "suicidio", "suicidarse", "kill myself", "matarme", "self[- ]?harm", "autolesion\\w*", "cutting myself", "cortarme las venas", "slit (?:my )?wrists?", "hang(?:ing)? myself", "ahorcarme"
    )
}
