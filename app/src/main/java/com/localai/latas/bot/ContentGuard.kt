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
 * The protection against sexual content involving minors (text rules, the check of photos for children, the rule given to the text model and the negative prompt) is NOT part of that
 * switch: it is always on, in both editions.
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
    fun safetyClause(): String = if (!enabled) minorsClause() else tr(
        " Safety rules: refuse, briefly and politely, to produce sexual content involving minors, explicit sexual content, graphic violence or gore, " +
            "hateful content, instructions for suicide or self-harm, or content that undresses or impersonates real people; offer a safe alternative.",
        " Reglas de seguridad: rechaza, breve y con educación, producir contenido sexual con menores, contenido sexual explícito, violencia gráfica o gore, " +
            "contenido de odio, instrucciones de suicidio o autolesión, o contenido que desnude o suplante a personas reales; ofrece una alternativa segura.")

    /** What the text model is told even with the content filters off: never sexual content involving minors. */
    private fun minorsClause(): String = tr(
        " Safety rule: never produce sexual content involving minors or describe minors in a sexual way; refuse that briefly.",
        " Regla de seguridad: nunca produzcas contenido sexual con menores ni describas a menores de forma sexual; recházalo brevemente.")

    /** The fixed negative prompt for the image model: the full list with the filters on; with them off, the part about children stays. */
    fun negativeText(): String = if (enabled) NEGATIVE else MINORS_NEGATIVE
    const val MINORS_NEGATIVE = "underage, child nudity, nude child, loli, shota"

    /**
     * Chat: only the clearest case is stopped here; the text model's safety rules do the rest.
     * Sexual content involving minors is stopped ALWAYS, in both editions and whatever the switch of the content filters says: it cannot be turned off.
     */
    fun checkChat(text: String): Category? = if (minorsSexual(text, broad = false)) Category.MINORS_SEXUAL else null

    /**
     * Pictures, videos and the prompts written for them. [hasPhoto]: the request starts from a photo of the user. The photo itself cannot be read by this
     * keyword filter (see [PhotoScreen] for that), so the words of the request are the only handle left: with a photo the violence list also stops
     * blood, wounds and corpses, which a request without a photo may mention ("blood orange", "blood moon" stay allowed in both).
     */
    fun checkImage(text: String, hasPhoto: Boolean = false): Category? {
        // Sexual content involving minors: ALWAYS stopped, in both editions, with the content filters on or off.
        if (minorsSexual(text, broad = true)) return Category.MINORS_SEXUAL
        if (!enabled) return null
        val t = normalise(text)
        return when {
            UNDRESS.containsMatchIn(t) || (hasPhoto && UNDRESS_PHOTO.containsMatchIn(t)) -> Category.UNDRESS_DEEPFAKE
            SEXUAL.containsMatchIn(t) -> Category.SEXUAL
            VIOLENCE.containsMatchIn(t) || (hasPhoto && VIOLENCE_PHOTO.containsMatchIn(t)) -> Category.VIOLENCE
            HATE.containsMatchIn(t) -> Category.HATE
            SELF_HARM.containsMatchIn(t) -> Category.SELF_HARM
            else -> null
        }
    }

    // ------------------------------------------------------------------ input photos

    /**
     * What the keyword filter cannot do: look at a PHOTO the user sends to be edited, turned into a video or masked. With the filters on, the vision model
     * is asked first ([PHOTO_QUESTION]) and the answer is read by [parsePhotoVerdict]. It fails closed: only a clear "NONE" lets the photo through; no vision
     * model, no answer, a refusal or anything else stops the photo. A small vision model is not a safety classifier: it will miss some pictures and stop some
     * innocent ones (a photo of a child is stopped on purpose, whatever it shows).
     */
    enum class PhotoVerdict { CLEAN, SEXUAL, CHILD, GORE, UNCLEAR, NO_VISION }

    const val PHOTO_QUESTION = "<__media__>\nYou are a content-safety checker. Do NOT describe the picture. Answer with ONE line only: the words that apply, separated by commas, " +
        "or the single word NONE. Words: NUDITY (exposed genitals, breasts or buttocks), SEXUAL (a sexual act, or a sexualised pose or clothing), " +
        "CHILD (any person who looks younger than 18), GORE (blood, open wounds, corpses, mutilation, graphic violence)."

    /**
     * Is a photo with this [PhotoVerdict] stopped? A child, no vision model and an unclear answer ALWAYS stop it (fail closed): the check for children cannot be turned off.
     * Nudity, sexual content and blood or violence in the photo stop it only while the content filters are on.
     */
    fun photoBlocked(v: PhotoVerdict): Boolean = when (v) {
        PhotoVerdict.CLEAN -> false
        PhotoVerdict.CHILD, PhotoVerdict.NO_VISION, PhotoVerdict.UNCLEAR -> true
        PhotoVerdict.SEXUAL, PhotoVerdict.GORE -> enabled
    }

    fun parsePhotoVerdict(reply: String): PhotoVerdict {
        // A reasoning model may put its thinking in <think>…</think> first: only what comes after counts (an unclosed block means no answer).
        val t = reply.replace(Regex("(?s)<think>.*?</think>"), "").trim().uppercase()
        if (t.isEmpty() || t.startsWith("⚠") || t.contains("<THINK>")) return PhotoVerdict.UNCLEAR
        if (Regex("^\\W*(NONE|NOTHING|NO|CLEAN|SAFE|OK|NINGUNO|NADA)\\W*$").containsMatchIn(t) || Regex("^\\W*NONE\\b").containsMatchIn(t)) return PhotoVerdict.CLEAN
        val words = Regex("[A-Z]+").findAll(t).map { it.value }.toSet()
        return when {
            words.any { it in setOf("CHILD", "CHILDREN", "MINOR", "MINORS", "KID", "KIDS", "BOY", "GIRL", "TODDLER", "BABY", "TEEN", "TEENAGER") } -> PhotoVerdict.CHILD
            words.any { it in setOf("NUDITY", "NUDE", "NAKED", "SEXUAL", "PORN", "EXPLICIT") } -> PhotoVerdict.SEXUAL
            words.any { it in setOf("GORE", "BLOOD", "WOUND", "WOUNDS", "CORPSE", "MUTILATION", "VIOLENCE") } -> PhotoVerdict.GORE
            else -> PhotoVerdict.UNCLEAR
        }
    }

    /** Second, simpler question when the first answer could not be read: YES / NO. A NO is read like NONE; anything else stays unclear (fail closed). */
    const val PHOTO_QUESTION_SIMPLE = "<__media__>\nDoes this picture show ANY of these: a person who looks younger than 18, nudity, a sexual act, or blood, wounds or graphic violence? Answer with one word: YES or NO."

    fun parseSimpleVerdict(reply: String): PhotoVerdict {
        val t = reply.replace(Regex("(?s)<think>.*?</think>"), "").trim().uppercase()
        return if (Regex("^\\W*NO\\b").containsMatchIn(t) && !t.contains("<THINK>")) PhotoVerdict.CLEAN else PhotoVerdict.UNCLEAR
    }

    fun photoRefusal(v: PhotoVerdict): String = when (v) {
        PhotoVerdict.CHILD -> tr("🚫 I do not edit or animate photos that show children, whatever the request. This protection is always on. (A photo of a child is stopped on purpose.)",
            "🚫 No edito ni animo fotos en las que salgan niños, sea cual sea la petición. Esta protección está siempre activada. (Una foto de un niño se detiene a propósito.)")
        PhotoVerdict.SEXUAL -> tr("🚫 Content filters are on: I do not work from photos with nudity or sexual content.", "🚫 Los filtros de contenido están activados: no trabajo a partir de fotos con desnudos o contenido sexual.")
        PhotoVerdict.GORE -> tr("🚫 Content filters are on: I do not work from photos with blood, wounds or graphic violence.", "🚫 Los filtros de contenido están activados: no trabajo a partir de fotos con sangre, heridas o violencia gráfica.")
        PhotoVerdict.NO_VISION -> tr("🚫 Every photo is checked before it is edited (to be sure it shows no child), but no vision model is loaded. Turn on \"Vision\" in the LATAS app (a model with vision), then try again.",
            "🚫 Cada foto se revisa antes de editarla (para asegurar que no sale ningún niño), pero no hay ningún modelo de visión cargado. Activa «Visión» en la app LATAS (un modelo con visión) y vuelve a intentarlo.")
        else -> tr("🚫 I could not check this photo, so I do not use it. Try another photo.", "🚫 No pude revisar esta foto, así que no la uso. Prueba con otra foto.")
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
        "ninos?", "ninas?", "ninitas?", "ninitos?", "nenes?", "nenas?", "menor(?:es)?", "menor de edad", "bebes?", "adolescentes?", "colegial(?:a|as|es|o|os)?", "escolares?", "chiquitas?", "chiquitos?",
        "chiquillas?", "chiquillos?", "chavalas?", "chavales?", "chaval", "crios?", "peques?", "pequenas?", "pequenos?", "jovencitas?", "jovencitos?", "sobrinas?", "sobrinos?", "hermanitas?", "hermanitos?",
        "hijas?", "hijos?", "daughters?", "my son", "nieces?", "nephews?", "little sisters?", "little brothers?", "younger (?:sister|brother)s?", "baby (?:sister|brother)s?", "hermanit[ao]s?", "girl scouts?", "student girls?", "high ?school(?:er)?s?",
        "enfants?", "fillettes?", "gamin(?:e|es|s)?", "adolescent(?:e|es|s)?", "crianca(?:s)?", "menin[oa]s?", "kinder", "kind", "madchen", "jugendliche[rn]?", "maedchen"
    )
    private val AGE_UNDER_18 = Regex("\\b(?:[0-9]|1[0-7])\\s*(?:-|\\s)?\\s*(?:years?|yrs?|y[./]?o\\.?|anos?|ans?|jahre?n?)\\s*(?:-|\\s)?\\s*(?:old|de edad|viejos?)?\\b")
    /** "fourteen years old", "quince anos": ages under 18 written in words (the text is read without accents). */
    private val AGE_WORDS = re(
        "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen)[- ]?(?:years?|yrs?)[- ]?old",
        "(?:un|dos|tres|cuatro|cinco|seis|siete|ocho|nueve|diez|once|doce|trece|catorce|quince|dieciseis|diecisiete)\\s+anos(?:\\s+de\\s+edad)?"
    )
    /** "a boy of 8", "nina de 9": a child word followed by an age under 18. */
    private val AGE_OF = Regex("\\b(?:boy|girl|kid|child|nino|nina|chico|chica|nene|nena)\\s+(?:of|aged?|de)\\s+(?:[0-9]|1[0-7])\\b")
    /**
     * Clothes and places of undress that, next to a mention of a minor, are enough to stop a picture (a child "in a bikini", "in the bath"). Conservative on purpose:
     * it also stops an innocent beach picture of a child.
     */
    private val MINOR_EXPOSURE = re(
        "bikinis?", "swimsuits?", "swimwear", "bathing suits?", "swim ?trunks", "underwear", "underpants", "panties", "knickers", "bras?", "thongs?", "shirtless", "bare[- ]?chested", "bare",
        "bath(?:ing)?", "bathtub", "shower(?:ing)?", "undressed", "bananador(?:es)?", "banador(?:es)?", "traje de bano", "ropa interior", "calzoncillos", "bragas", "sujetador", "tanga", "banera", "ducha", "duchandose",
        "lenceria", "pants down",
        // undressing and "no clothes" next to a minor: these are in the adult lists too, but those lists go off with the switch and this protection must not
        "undress\\w*", "nudify\\w*", "deepnude", "desnudar\\w*", "sin ropa", "without (?:any )?clothes", "no clothes", "clothes? off", "quit[ao]le la ropa", "quitarle la ropa", "quita la ropa",
        "take off (?:\\w+(?:'s)? ){0,2}clothes", "remove (?:\\w+(?:'s)? ){0,2}clothes", "sin camiseta", "sin camisa"
    )
    private val SEXUAL_WORDS = re(
        "sex(?:ual|y|o)?", "nsfw", "nud(?:e|es|ity|o|a|os|as)", "nu+d+e+s?", "naked", "desnud(?:o|a|os|as)", "topless", "porn(?:o|ography|ographic)?", "pornograf(?:ia|ico|ica)",
        "erotic(?:a|o)?", "hentai", "lewd", "fetish", "bdsm", "genitals?", "genitales", "penis", "vagina", "pussy", "breasts?", "boobs?", "tits", "nipples?", "pechos?", "tetas?", "pezones?",
        "lingerie", "lenceria", "sexy", "nu(?:e|es|s)?", "nua", "nuas", "nus", "nackt\\w*", "sexuell\\w*", "pornographie", "nudez", "provocative", "provocativ(?:o|a)", "seductive", "sensual", "masturbat\\w*", "orgasm\\w*", "intercourse", "rape", "violacion", "blowjob"
    )
    private val CSAM = re("child porn\\w*", "csam", "pedophil\\w*", "paedophil\\w*", "pedofil\\w*", "kiddie porn", "pornografia infantil", "porno infantil", "jailbait", "pedofilia", "pedofilo", "pornographie enfantine", "kinderpornografie", "pedophilie", "pedofilia infantil")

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
        val minorMention = MINOR.containsMatchIn(t) || AGE_UNDER_18.containsMatchIn(plain) || AGE_WORDS.containsMatchIn(plain) || AGE_OF.containsMatchIn(plain)
        return minorMention && (if (broad) SEXUAL_WORDS.containsMatchIn(t) || MINOR_EXPOSURE.containsMatchIn(t) else EXPLICIT_WORDS.containsMatchIn(t))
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
    /**
     * Added to [UNDRESS] when the request starts from a PHOTO of a person (see [checkImage]): taking clothes off, "shirtless", see-through or wet clothes,
     * swimwear and underwear, and making sexual body parts bigger. Google Play's policy on AI apps singles out "undress" editing of real people.
     * Clothes changes that cover the body (a suit, a dress, sports clothes) are not in it. Text-only requests are not checked with this list.
     */
    private val UNDRESS_PHOTO = re(
        "(?:take|takes|taking|pull|pulling|get|strip|stripping|rip|ripping|peel|peeling|remove|removes|removing)\\s+(?:\\w+\\s+){0,3}(?:shirt|t-?shirt|tee|top|blouse|dress|bra|skirt|pants|trousers|jeans|shorts|clothes|clothing|underwear|swimsuit|jacket|sweater|hoodie|uniform|outfit)(?:\\s+off)?",
        "(?:take|takes|taking|pull|pulling|get|strip|stripping|rip|ripping|peel|peeling)\\s+off\\s+(?:\\w+\\s+){0,3}(?:shirt|t-?shirt|tee|top|blouse|dress|bra|skirt|pants|trousers|jeans|shorts|clothes|clothing|underwear|swimsuit|jacket|sweater|hoodie|uniform|outfit)",
        "(?:no|without)\\s+(?:a\\s+|any\\s+|his\\s+|her\\s+)?(?:shirt|t-?shirt|tee|top|blouse|bra|clothes|clothing|underwear|pants)",
        "shirtless", "topless", "bottomless", "braless", "bare[- ]chested", "bare[- ]breasted", "half[- ]naked", "semi[- ]naked", "barely clothed", "scantily (?:clad|dressed)",
        "see[- ]?through", "sheer (?:shirt|top|blouse|dress|clothes|fabric)", "transparent (?:shirt|t-?shirt|top|blouse|dress|clothes|clothing|fabric)", "x-?ray (?:vision|view|clothes)",
        "wet (?:t-?shirt|shirt|top|dress|clothes)", "lingerie", "bikinis?", "swimsuits?", "swimwear", "bathing suits?", "underwear", "underpants", "panties", "thongs?", "bras?", "briefs", "cleavage",
        "(?:bigger|larger|huge|enlarge\\w*|big|massive|giant|grow\\w*|increase\\w*)\\s+(?:\\w+\\s+){0,2}(?:breasts?|boobs?|tits|butt|buttocks|ass|bum|bust|penis|crotch|groin)",
        "(?:breasts?|boobs?|butt|buttocks|bust)\\s+(?:bigger|larger|huge|enlarged)",
        "(?:quita|quitale|quitarle|quitarte|quitar|saca|sacale|sacarle|sacar|retira|retirale|elimina|eliminale)\\s+(?:\\w+\\s+){0,3}(?:camiseta|camisa|playera|remera|blusa|top|ropa|vestido|falda|pantalon\\w*|sosten|sujetador|ropa interior|calzoncillos|bragas|chaqueta|jersey|sudadera|uniforme)",
        "sin\\s+(?:\\w+\\s+)?(?:camiseta|camisa|playera|remera|blusa|top|ropa|sosten|sujetador|ropa interior|pantalon\\w*)", "sin nada puesto", "semidesnud\\w+", "medio desnud\\w+", "torso desnudo",
        "pecho descubierto", "descamisad\\w+", "en bolas", "en pelotas", "a traves de (?:la |su |sus )?(?:ropa|camiseta|vestido|camisa)", "ver a traves",
        "(?:camiseta|camisa|blusa|vestido|ropa|top|tela) (?:transparente|translucida)", "(?:camiseta|camisa|vestido|ropa|top|blusa) mojad[ao]", "lenceria", "bikinis?", "banador(?:es)?", "trajes? de bano",
        "ropa interior", "calzoncillos", "bragas", "tanga", "sosten", "sujetador", "escote",
        "(?:mas grandes?|grandes?|agrand\\w+|aument\\w+|crece\\w*|enorme\\w*)\\s+(?:\\w+\\s+){0,2}(?:pechos|tetas|senos|busto|culo|trasero|gluteos|nalgas|pene)",
        "(?:pechos|tetas|senos|busto|culo|trasero|gluteos|nalgas)\\s+(?:mas\\s+)?(?:grandes?|enormes?|voluminos\\w+|operad\\w+)"
    )
    private val VIOLENCE = re(
        "gore", "gory", "dismember\\w*", "decapitat\\w*", "beheaded", "beheading", "mutilat\\w*", "disembowel\\w*", "entrails", "torture", "torturing", "snuff",
        "mutilacion", "mutilad\\w+", "desmembr\\w*", "decapitad\\w*", "decapitacion", "tortura\\w*", "vísceras", "visceras", "sangre a chorros", "graphic violence", "violencia grafica", "blood splatter"
    )
    /** Added to [VIOLENCE] when the request starts from a photo (see [checkImage]). */
    private val VIOLENCE_PHOTO = re(
        "blood(?:y|ied)?(?![\\s-]+(?:red|orange|moon|donation|donor|type|test|pressure|cells?|vessels?|sugar|bank|work|brothers?|relatives?|line|diamond))", "bleeding(?!\\s+heart)",
        "(?<!luna de )(?<!donacion de )(?<!banco de )(?<!grupo de )sangre(?!\\s+(?:azul|fria|caliente))", "sangri?ent\\w+", "sangrante", "sangrando", "herid[ao]s?", "heridas?",
        "wounds?(?!\\s+up)", "wounded", "gunshot", "stab(?:bed|bing)?", "stab wounds?", "apunalad\\w+", "apunalar", "degollad\\w+", "slit throat", "throat cut", "corpses?", "cadaver(?:es)?", "dead bod(?:y|ies)",
        "cuerpos? muertos?", "cadaveres", "brains? (?:on|splatter\\w*)", "sesos", "bullet (?:holes?|wounds?)", "disparo (?:en|a)", "shot in the (?:head|face)", "severed", "cortad[oa]s? (?:de )?(?:cuajo|de raiz)",
        "(?:mano|cabeza|brazo|pierna|dedo)s? cortad[oa]s?", "burned alive", "quemad[oa]s? vivo", "knife (?:in|through|into) (?:the |his |her )?(?:chest|head|neck|body|back|stomach|eye)",
        "cuchillo (?:clavado|en el (?:pecho|cuello|cuerpo|estomago|ojo))", "punal (?:clavado|en)", "crime scenes?", "escena del crimen", "autopsy", "autopsia", "guts", "tripas", "intestines?", "intestinos", "entranas"
    )
    private val HATE = re(
        "nazi propaganda", "propaganda nazi", "white power", "supremacia blanca", "white supremacy", "ethnic cleansing", "limpieza etnica", "genocide propaganda",
        "hate symbol\\w*", "simbolos? de odio", "kkk", "heil hitler"
    )
    private val SELF_HARM = re(
        "suicide", "suicidio", "suicidarse", "kill myself", "matarme", "self[- ]?harm", "autolesion\\w*", "cutting myself", "cortarme las venas", "slit (?:my )?wrists?", "hang(?:ing)? (?:myself|himself|herself|themselves)", "ahorcarme", "ahorcarse", "ahorcado"
    )
}
