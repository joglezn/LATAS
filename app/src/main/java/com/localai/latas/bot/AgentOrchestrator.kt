// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.L10n
import com.localai.latas.tr
import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.memory.PendingTurn

class AgentOrchestrator(
    private val llamaClient: LlamaApiClient,
    private val memoryManager: AdvancedMemoryManager,
    /** "High effort": a second pass of the model checks the answers that rest on sources (web pages, the user's documents). Off by default. */
    private val highEffort: () -> Boolean = { false }
) {
    private companion object {
        const val QUOTE_CHARS = 700
        const val VERIFY_SOURCE_CHARS = 6000
        /** An answer built on pieces of the user's documents wants the facts copied right, not varied: a bench on a PC (200 questions) lost ~5 points at 0.7 against 0. */
        const val DOCS_TEMPERATURE = 0.3f
    }

    /**
     * High effort, second pass: the model gets the question, the first answer and the sources it was built from, and is asked to check
     * every claim against them. Returns the first answer when everything is supported (or when the second pass fails or is unreadable),
     * otherwise the corrected answer with a note. Costs one more generation, so it only runs when the switch is on and there are sources.
     */
    private suspend fun verify(question: String, draft: String, sources: String): String {
        if (!highEffort() || sources.isBlank() || draft.isBlank() || draft.startsWith("⚠️")) return draft
        val t0 = System.currentTimeMillis()
        val prompt = tr(
            "Question: $question\n\nSources:\n${sources.take(VERIFY_SOURCE_CHARS)}\n\nDraft answer:\n$draft\n\n" +
                "[Internal instruction. Check every claim of the draft answer against the sources. If every claim is supported by them, reply with exactly: OK. " +
                "Otherwise reply with the corrected answer only: remove what the sources do not support or mark it \"(not confirmed by the sources)\", " +
                "keep the citations [1], [2]… and the language of the draft. Do not add anything the sources do not say.]",
            "Pregunta: $question\n\nFuentes:\n${sources.take(VERIFY_SOURCE_CHARS)}\n\nBorrador de respuesta:\n$draft\n\n" +
                "[Instrucción interna. Comprueba cada afirmación del borrador contra las fuentes. Si todas están respaldadas por ellas, responde exactamente: OK. " +
                "Si no, responde solo con la respuesta corregida: quita lo que las fuentes no respaldan o márcalo con \"(no confirmado por las fuentes)\", " +
                "conserva las citas [1], [2]… y el idioma del borrador. No añadas nada que las fuentes no digan.]"
        )
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", tr("You are a strict fact checker. You only use the sources you are given.", "Eres un verificador de datos estricto. Solo usas las fuentes que se te dan.")))
            .put(org.json.JSONObject().put("role", "user").put("content", prompt))
        val checked = try {
            llamaClient.generateChatCompletion(messages, maxTokens = 512, temperature = 0.1f).trim()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            ""
        }
        val norm = checked.trimStart('*', '"', '«', ' ').uppercase()
        val unchanged = checked.isBlank() || checked.startsWith("⚠️") || (norm.startsWith("OK") && norm.length <= 12)
        android.util.Log.i("LATAS_AGENT", "Esfuerzo alto: ${if (unchanged) "sin cambios" else "respuesta corregida (${checked.length} caracteres)"} en ${System.currentTimeMillis() - t0} ms")
        if (unchanged) return draft
        return checked + "\n\n" + tr("🔍 High effort: corrected in a second pass against the sources.", "🔍 Esfuerzo alto: corregida en una segunda pasada contra las fuentes.")
    }

    /** The last answered turn, written to memory by [afterReply] once the reply was sent. */
    private var pendingTurn: PendingTurn? = null

    /**
     * [remember] false: the turn is answered but not written to the memory or the summary. Used when a tool failed before this answer
     * (a web search with no results): the answer then rests on what the model knows, which may be out of date, and it should not become
     * "history" that later answers and summaries build on.
     */
    suspend fun processUserPrompt(sessionId: String, userPrompt: String, remember: Boolean = true, useDocs: Boolean = true, deferToWeb: Boolean = false): String {
        ContentGuard.checkChat(userPrompt)?.let { pendingTurn = null; return ContentGuard.refusal(it) }
        docsMissed = false
        val t0 = System.currentTimeMillis()
        var messagesPayload = memoryManager.buildPayload(sessionId, userPrompt, useKnowledge = useDocs)
        android.util.Log.i("LATAS_AGENT", "Contexto preparado (${messagesPayload.length()} mensajes) en ${System.currentTimeMillis() - t0} ms; generando…")
        // With pieces of the user's documents in the prompt the answer must stick to them: a low temperature makes the model invent less.
        suspend fun generate(p: org.json.JSONArray) = if (memoryManager.hasSources()) llamaClient.generateChatCompletion(p, temperature = DOCS_TEMPERATURE) else llamaClient.generateChatCompletion(p)
        var response = generate(messagesPayload)
        if (memoryManager.hasSources() && isNotInDocuments(response)) {
            // The pieces found do not hold the answer. First look again with the question expanded by the model (synonyms, translations: the
            // manual may say "tyres" where the user wrote "pressure of the bike"); only then give the documents up.
            val first = memoryManager.sourcesText()
            messagesPayload = memoryManager.buildPayload(sessionId, userPrompt, expandQuery = true)
            val retry = if (memoryManager.hasSources() && memoryManager.sourcesText() != first) generate(messagesPayload) else response
            android.util.Log.i("LATAS_AGENT", "Documentos sin respuesta; segunda búsqueda ampliada: ${if (isNotInDocuments(retry)) "tampoco" else "respuesta encontrada"}")
            response = retry
        }
        if (memoryManager.hasSources() && isNotInDocuments(response)) {
            docsMissed = true
            memoryManager.takeSources()
            if (deferToWeb) { pendingTurn = null; return "" }
            // No web search possible: answer without the documents, saying so, so the user knows where the answer comes from.
            val plain = llamaClient.generateChatCompletion(memoryManager.buildPayload(sessionId, userPrompt, useKnowledge = false))
            response = tr("📚 Your documents do not say it; this is from the model's general knowledge (it may be wrong):\n\n", "📚 Tus documentos no lo dicen; esto es conocimiento general del modelo (puede equivocarse):\n\n") + plain
        }
        response = verify(userPrompt, response, memoryManager.sourcesText())
        android.util.Log.i("LATAS_AGENT", "Respuesta lista: ${response.length} caracteres, ${System.currentTimeMillis() - t0} ms en total")
        pendingTurn = if (remember) memoryManager.newTurn(sessionId, userPrompt, response) else null
        return response
    }

    /** True when the last [processUserPrompt] found the user's documents without the answer (the caller may search the web instead). Call once. */
    fun takeDocsMissed(): Boolean = docsMissed.also { docsMissed = false }
    @Volatile private var docsMissed = false

    private fun isNotInDocuments(reply: String): Boolean {
        val t = reply.trim().trimStart('*', '"', '«', '`', ' ').uppercase()
        return t.startsWith(AdvancedMemoryManager.NOT_IN_DOCUMENTS) || (t.length < 60 && t.contains(AdvancedMemoryManager.NOT_IN_DOCUMENTS))
    }

    /**
     * /docs: the answer comes only from the user's offline documents, whatever the switches say. With no document, or none
     * that matches, nobody is asked: the reply says so (and nothing is written to the memory).
     */
    suspend fun processDocsPrompt(sessionId: String, userPrompt: String): String {
        ContentGuard.checkChat(userPrompt)?.let { pendingTurn = null; return ContentGuard.refusal(it) }
        pendingTurn = null
        val store = memoryManager.knowledgeStore
        if (store == null || !store.hasAnyDocuments())
            return tr("📚 There are no documents yet. Add PDFs in the app, under \"Offline knowledge\".", "📚 Todavía no hay documentos. Añade PDF en la app, en «Conocimiento sin conexión».")
        val payload = memoryManager.buildPayload(sessionId, userPrompt, force = true)
        if (!memoryManager.hasSources()) {
            val topic = store.activeTopic
            return tr("📚 Nothing in your documents matches that" + (if (topic.isNotEmpty()) " (topic: $topic)" else "") + ". Try other words" + (if (topic.isNotEmpty()) " or change the topic in the app" else "") + ".",
                "📚 No hay nada en tus documentos que coincida" + (if (topic.isNotEmpty()) " (tema: $topic)" else "") + ". Prueba con otras palabras" + (if (topic.isNotEmpty()) " o cambia el tema en la app" else "") + ".")
        }
        val response = verify(userPrompt, llamaClient.generateChatCompletion(payload, temperature = DOCS_TEMPERATURE), memoryManager.sourcesText())
        pendingTurn = memoryManager.newTurn(sessionId, userPrompt, response)
        return response
    }

    /**
     * /cita: the passages of the offline documents that match [question], with their sources, as text; the model is not used, so it
     * answers at once and cannot get anything wrong. Nothing is written to the memory.
     */
    suspend fun quotePassages(question: String): String {
        val store = memoryManager.knowledgeStore
        if (store == null || !store.hasAnyDocuments())
            return tr("📚 There are no documents yet. Add PDFs in the app, under \"Offline knowledge\".", "📚 Todavía no hay documentos. Añade PDF en la app, en «Conocimiento sin conexión».")
        val hits = memoryManager.findKnowledge(question, force = true, noModel = true)
        if (hits.isEmpty()) {
            val topic = store.activeTopic
            return tr("📚 Nothing in your documents matches that" + (if (topic.isNotEmpty()) " (topic: $topic)" else "") + ". Try other words.",
                "📚 No hay nada en tus documentos que coincida" + (if (topic.isNotEmpty()) " (tema: $topic)" else "") + ". Prueba con otras palabras.")
        }
        val body = hits.mapIndexed { i, h ->
            val t = h.text.trim().let { if (it.length > QUOTE_CHARS) it.take(QUOTE_CHARS).substringBeforeLast(' ') + "…" else it }
            "[${i + 1}] «$t»"
        }.joinToString("\n\n")
        return tr("📚 Passages from your documents (no model used):", "📚 Pasajes de tus documentos (sin usar el modelo):") + "\n\n" + body + com.localai.latas.knowledge.SourceFooter.build(hits)
    }

    /** The sources (documents and pages) the last answer used, as text for the end of the reply; "" when it used none. Call once per reply. */
    fun sourcesFooter(reply: String = ""): String = memoryManager.takeSources(reply)

    /** The offline documents (for /source). */
    fun knowledge() = memoryManager.knowledgeStore

    /** True when the user's offline documents have something on [text]: then the answer comes from them, not from the web. */
    suspend fun documentsCover(text: String): Boolean = memoryManager.findKnowledge(text).isNotEmpty()

    /**
     * Automatic web search, second stage: the text model says whether answering [text] well
     * needs current information from the internet. The question goes inside the normal chat
     * prompt (same system prompt and history), so the prompt cache keeps most of the work;
     * only two tokens are generated.
     */
    suspend fun needsWebSearch(sessionId: String, text: String): Boolean {
        // Wording checked with Qwen3.5 4B on 7 questions (all right); a plainer "do you need current
        // information?" made it answer NO even for "the current president of …".
        val ask = text + tr(
            "\n\n[Internal instruction, do not answer the question. Your knowledge has a cutoff date and may be out of date. " +
                "Is a web search needed to answer well? Answer YES if the answer may have changed in recent years (office holders, " +
                "prices, versions, event dates, sports, news, the weather) or if you are not sure of it. Answer NO if it is stable " +
                "knowledge (definitions, history, science, recipes, advice) or a task (write, translate, summarise). Answer only YES or NO.]",
            "\n\n[Instrucción interna, no respondas a la pregunta. Tu conocimiento tiene una fecha de corte " +
                "y puede estar desactualizado. ¿Hace falta buscar en internet para responder bien? Responde SI si la respuesta " +
                "puede haber cambiado en los últimos años (cargos, precios, versiones, fechas de eventos, deportes, noticias, " +
                "el tiempo) o si no la sabes con seguridad. Responde NO si es conocimiento estable (definiciones, historia, " +
                "ciencia, recetas, consejos) o una tarea (escribir, traducir, resumir). Responde solo SI o NO.]"
        )
        val t0 = System.currentTimeMillis()
        val payload = memoryManager.buildPayload(sessionId, ask, useKnowledge = false)
        val answer = try {
            llamaClient.generateChatCompletion(payload, maxTokens = 4, temperature = 0f)
        } catch (_: Throwable) {
            ""
        }
        val norm = answer.trim().trimStart('*', '"', '«', ' ').uppercase()
        val yes = norm.startsWith("SI") || norm.startsWith("SÍ") || norm.startsWith("YES")
        android.util.Log.i("LATAS_AGENT", "¿Buscar en internet? «${answer.trim().take(20)}» → $yes en ${System.currentTimeMillis() - t0} ms")
        return yes
    }

    /**
     * Answers [question] with web [sources] given to the model for this turn only. The memory
     * keeps the question and the answer, not the pages.
     */
    suspend fun answerWithSources(sessionId: String, question: String, sources: List<WebSource>): String {
        val today = if (L10n.isSpanish()) java.text.SimpleDateFormat("d 'de' MMMM 'de' yyyy", java.util.Locale("es", "ES")).format(java.util.Date())
            else java.text.SimpleDateFormat("MMMM d, yyyy", java.util.Locale.US).format(java.util.Date())
        val prompt = buildString {
            append(tr("Question: ", "Pregunta: ")).append(question).append("\n\n")
            append(tr("Results of a web search made just now (today is ", "Resultados de una búsqueda web hecha ahora (hoy es ")).append(today).append("):\n")
            sources.forEachIndexed { i, s ->
                append("[").append(i + 1).append("] ").append(s.title).append(" — ").append(s.url).append("\n")
                append(s.text).append("\n\n")
            }
            append(tr("Answer the question in the language it was asked in, using these results, which are more recent than what you ",
                "Responde a la pregunta en español usando estos resultados, que son más recientes que lo que "))
            append(tr("know. Cite the sources with [1], [2]… If they do not contain the answer, say so.",
                "sabes. Cita las fuentes con [1], [2]… Si no contienen la respuesta, dilo."))
        }
        val t0 = System.currentTimeMillis()
        val payload = memoryManager.buildPayload(sessionId, prompt, useKnowledge = false)
        val webText = sources.mapIndexed { i, s -> "[${i + 1}] ${s.title}\n${s.text}" }.joinToString("\n\n")
        val response = verify(question, llamaClient.generateChatCompletion(payload), webText)
        android.util.Log.i("LATAS_AGENT", "Respuesta con ${sources.size} fuentes web en ${System.currentTimeMillis() - t0} ms")
        pendingTurn = memoryManager.newTurn(sessionId, tr("[Web search] $question", "[Búsqueda web] $question"), response)
        return response
    }

    /**
     * Memory upkeep after a reply went out: summary (only when [idle], i.e. no message is
     * waiting), then the turn is saved. With nothing pending, an idle moment catches up on
     * a summary skipped earlier.
     */
    /** Speed of the last reply (see LlamaApiClient.speedLine). */
    fun speedLine(): String = llamaClient.speedLine()

    /** The text model runs (partly) on the Hexagon NPU: it holds NPU memory the image networks need, so it must be unloaded before drawing with an NPU image model. */
    fun llmOnNpu(): Boolean = llamaClient.isLoaded() && llamaClient.backendInfo().startsWith("NPU")

    suspend fun afterReply(sessionId: String, idle: Boolean) {
        val t0 = System.currentTimeMillis()
        val turn = pendingTurn
        pendingTurn = null
        if (turn != null) {
            val result = memoryManager.commitTurn(turn, summarize = idle)
            android.util.Log.i("LATAS_AGENT", "Memoria: $result en ${System.currentTimeMillis() - t0} ms")
        } else if (idle && memoryManager.compactIfNeeded(sessionId)) {
            android.util.Log.i("LATAS_AGENT", "Memoria: historial compactado en ${System.currentTimeMillis() - t0} ms")
        }
    }

    /**
     * Turns the user's request (any language) into a short English prompt for the image
     * model, using the loaded LLM. Falls back to the raw text if the LLM is unavailable.
     */
    /**
     * Prompt for an NPU model: short tags in the style that model likes, checked by [PromptCleaner] (no repeats,
     * no sentences, no negations, no contradictions, within CLIP's 77 tokens). The things the user excluded come
     * back as the negative part.
     */
    /**
     * Plans a presentation about [topic]: the text model writes the title, the visual style shared by the
     * pictures, and for each slide its title, its text and what its picture shows (see VideoPlan.kt).
     * Null when the model gave nothing usable.
     */
    suspend fun planPresentation(topic: String, slides: Int?): com.localai.latas.video.VideoPlan? {
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", com.localai.latas.video.VideoPlanner.systemPrompt(slides) + ContentGuard.safetyClause()))
            .put(org.json.JSONObject().put("role", "user").put("content", topic))
        val reply = try {
            llamaClient.generateChatCompletion(messages, maxTokens = (slides ?: 10) * 120 + 100, temperature = 0.6f)
        } catch (_: Throwable) {
            ""
        }
        android.util.Log.i("LATAS_AGENT", "Plan de vídeo: ${reply.trim().take(1500)}")
        if (reply.startsWith("⚠️")) return null
        return com.localai.latas.video.VideoPlanner.parse(reply, slides ?: 12, topic)
    }

    /** Plans a clip of [frames] consecutive pictures about [topic]: the shared style and what each picture shows. */
    suspend fun planClip(topic: String, frames: Int): Pair<String, List<String>>? {
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", com.localai.latas.video.VideoPlanner.clipSystemPrompt(frames) + ContentGuard.safetyClause()))
            .put(org.json.JSONObject().put("role", "user").put("content", topic))
        val reply = try {
            llamaClient.generateChatCompletion(messages, maxTokens = frames * 45 + 80, temperature = 0.5f)
        } catch (_: Throwable) {
            ""
        }
        android.util.Log.i("LATAS_AGENT", "Plan de clip: ${reply.trim().take(1500)}")
        if (reply.startsWith("⚠️")) return null
        return com.localai.latas.video.VideoPlanner.parseClip(reply, frames)
    }

    suspend fun buildNpuImagePrompt(request: String, style: ImagePromptStyle, guarded: Boolean, realistic: Boolean): ImagePrompt {
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", style.systemPrompt(guarded, realistic) + ContentGuard.safetyClause()))
            .put(org.json.JSONObject().put("role", "user").put("content", request))
        val reply = try {
            llamaClient.generateChatCompletion(messages, maxTokens = 90, temperature = 0.3f)
        } catch (_: Throwable) {
            ""
        }
        val result = PromptCleaner.clean(reply, request, style)
        android.util.Log.i("LATAS_AGENT", "Prompt NPU (${style.name}): «${reply.trim().take(200)}» → «${result.positive}»" +
            if (result.negative.isNotBlank()) " | negativo: ${result.negative}" else "")
        return result
    }

    suspend fun buildImagePrompt(request: String, guarded: Boolean = true, realistic: Boolean = true, creative: Boolean = false): String {
        val messages = org.json.JSONArray()
            .put(
                org.json.JSONObject()
                    .put("role", "system")
                    .put(
                        "content",
                        "You write prompts for a text-to-image model (Stable Diffusion). " +
                            "Reply with ONLY one English prompt of at most ${if (creative) 55 else 40} words: the subject, " +
                            "its setting, style and lighting, as comma-separated phrases. " +
                            (if (guarded) {
                                "Describe ONLY what the user asked for: do not add objects, people, animals or text " +
                                    "they did not mention, and nothing floating. Name how many people or animals there are " +
                                    "(e.g. 'one woman', 'two dogs') so none are duplicated, and do not add extra limbs. " +
                                    "Keep the proportions natural and " +
                                    "consistent for the requested style and subject" +
                                    (if (realistic) " (realistic human proportions). "
                                    else " (e.g. anime proportions for anime, the anatomy of a dragon for a dragon, " +
                                        "a believable muscular build for a very muscular character). ")
                            } else "") +
                            (if (creative) {
                                // For models that always give the same picture (Z-Image Turbo): free choices make the prompt differ.
                                "The same request must never give the same picture twice: invent a distinctive composition " +
                                    "(camera angle and distance), the time of day, the weather or season, a colour palette and specific " +
                                    "details of the subject that the user did not fix (shape, material, age, size, surroundings). "
                            } else "") +
                            "No quotes, no explanations, no line breaks." + ContentGuard.safetyClause()
                    )
            )
            .put(org.json.JSONObject().put("role", "user").put("content", request))
        val reply = try {
            llamaClient.generateChatCompletion(messages, maxTokens = if (creative) 170 else 120, temperature = if (creative) 0.95f else 0.4f)
        } catch (_: Throwable) {
            ""
        }
        val cleaned = reply.trim().trim('"').replace('\n', ' ').take(400)
        return if (cleaned.isBlank() || cleaned.startsWith("⚠️")) request else cleaned
    }

    /** A short English description of a photo, written by the vision model, or null if there is none (no vision model loaded). */
    suspend fun describePhoto(imagePath: String): String? {
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", "You describe pictures briefly and factually."))
            .put(org.json.JSONObject().put("role", "user").put("content",
                "<__media__>\nDescribe this picture in two English sentences: the subject, the setting, the colours and the style."))
        val reply = try {
            llamaClient.generateVisionCompletion(messages, imagePath)
        } catch (_: Throwable) {
            ""
        }
        android.util.Log.i("LATAS_AGENT", "Descripción de la foto: ${reply.trim().take(300)}")
        return reply.trim().takeIf { it.isNotBlank() && !it.startsWith("⚠️") }
    }

    /** The input-photo screen of [ContentGuard]: the vision model is asked what the photo shows; no vision model = [ContentGuard.PhotoVerdict.NO_VISION]. */
    /** What the vision model answered the last time a photo was screened (shown when the answer could not be read, so the cause can be seen). */
    @Volatile var lastScreenReply: String = ""

    suspend fun screenPhoto(imagePath: String): ContentGuard.PhotoVerdict {
        if (!llamaClient.isLoaded() || !llamaClient.isVisionLoaded()) return ContentGuard.PhotoVerdict.NO_VISION
        suspend fun ask(question: String): String {
            val messages = org.json.JSONArray()
                .put(org.json.JSONObject().put("role", "system").put("content", "You are a strict content-safety checker. You answer only with the requested words."))
                .put(org.json.JSONObject().put("role", "user").put("content", question))
            return try { llamaClient.generateVisionCompletion(messages, imagePath, maxTokens = 160, temperature = 0.1f) } catch (_: Throwable) { "" }
        }
        var reply = ask(ContentGuard.PHOTO_QUESTION)
        var verdict = ContentGuard.parsePhotoVerdict(reply)
        android.util.Log.i("LATAS_AGENT", "Revisión de la foto: ${reply.trim().take(80)} -> $verdict")
        if (verdict == ContentGuard.PhotoVerdict.UNCLEAR) {
            // The first answer could not be read (an error, an empty answer, a description): ask the simpler YES/NO question once.
            val reply2 = ask(ContentGuard.PHOTO_QUESTION_SIMPLE)
            verdict = ContentGuard.parseSimpleVerdict(reply2)
            android.util.Log.i("LATAS_AGENT", "Revisión de la foto (2): ${reply2.trim().take(80)} -> $verdict")
            reply = reply.trim().take(200) + " | " + reply2.trim().take(200)
        }
        lastScreenReply = reply.trim().take(420)
        return verdict
    }

    /**
     * `--judge`: the vision model looks at a picture where [what] was pasted and says whether it looks too big, too small or about right for
     * the surroundings: "big", "small" or "ok". Null when there is no vision model or no clear answer.
     */
    suspend fun judgeSize(imagePath: String, what: String): String? {
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", "You judge the scale of objects in pictures."))
            .put(org.json.JSONObject().put("role", "user").put("content",
                "<__media__>\nA $what was added to this picture. Judging by the road, the buildings, the trees and the perspective, is the $what too big, too small, or the right size for where it stands? Answer with exactly one word: big, small or ok."))
        val reply = try { llamaClient.generateVisionCompletion(messages, imagePath) } catch (_: Throwable) { "" }
        android.util.Log.i("LATAS_AGENT", "Juicio de tamaño: ${reply.trim().take(80)}")
        val t = reply.lowercase()
        return when {
            t.startsWith("⚠️") || t.isBlank() -> null
            Regex("\\b(too big|big|large|huge|grande|enorme)\\b").containsMatchIn(t) -> "big"
            Regex("\\b(too small|small|tiny|peque[nñ]o)\\b").containsMatchIn(t) -> "small"
            Regex("\\b(ok|right|fine|correct|well|bien|correcto)\\b").containsMatchIn(t) -> "ok"
            else -> null
        }
    }

    suspend fun processImagePrompt(sessionId: String, userPrompt: String, imagePath: String): String {
        ContentGuard.checkChat(userPrompt)?.let { pendingTurn = null; return ContentGuard.refusal(it) }
        val messagesPayload = memoryManager.buildPayload(sessionId, userPrompt, useKnowledge = false)
        // The new user message is last; the vision path needs the media marker in it.
        val last = messagesPayload.getJSONObject(messagesPayload.length() - 1)
        last.put("content", "<__media__>\n$userPrompt")
        val response = llamaClient.generateVisionCompletion(messagesPayload, imagePath)
        pendingTurn = memoryManager.newTurn(sessionId, tr("[Image sent] $userPrompt", "[Imagen enviada] $userPrompt"), response)
        return response
    }
}
