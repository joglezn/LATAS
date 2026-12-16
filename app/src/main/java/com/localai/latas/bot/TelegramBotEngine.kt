// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.tr
import android.util.Log
import com.localai.latas.image.ImageGenerator
import com.localai.latas.image.ImageSelection
import com.localai.latas.image.PhotoMask
import com.localai.latas.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class TelegramBotEngine(
    private val transport: ChatTransport,
    private val allowedChatId: Long,
    private val cacheDir: File,
    private val agentOrchestrator: AgentOrchestrator,
    private val commandProcessor: CommandProcessor,
    private val voiceManager: VoiceManager,
    private val imageGenerator: ImageGenerator,
    /** Current image-model choice, read on every request (null = image generation is off). */
    private val imageSelection: () -> ImageSelection?,
    /** Add a line with the reply's speed and device to every answer (a testing aid). */
    private val showSpeed: () -> Boolean = { false },
    /** Search the web by itself when a message needs current information (keywords, then the model decides). */
    private val autoWeb: () -> Boolean = { false },
    /** Whether there is a working internet connection; without one the web search is not tried. */
    private val online: () -> Boolean = { true },
    /** Downloads the image model's tiny decoder now if missing; returns its file, or null if that failed. */
    private val ensureDecoder: suspend (com.localai.latas.image.ImageVariant) -> File? = { null },
    private val ensureNpuEncoder: suspend (Int) -> File? = { null },
    /** "Dibujar en la GPU" in the app (separate from the text model's GPU). */
    private val imageGpu: () -> Boolean = { false },
    /** NPU XL schedule from the app's setting (1 = AYS, 2 = uniform), read per picture. */
    private val imageSchedule: () -> Int = { 1 },
    /** True while one of the app's downloads is running (it takes CPU and disk from the text model). */
    private val downloadsActive: () -> Boolean = { false },
    /** Tells the text model how many cores it may use (see LlamaApiClient.setCpuBusy). */
    private val setCpuBusy: (Boolean) -> Unit = {},
    /** Where /report keeps its reports (null = the command is not available). */
    private val reports: ReportStore? = null,
    /** Where the segmentation models for `--keep` / `--only` live (null = masks are not available). */
    private val maskDir: File? = null,
    private val unloadLlm: () -> Unit,
    private val reloadLlm: suspend () -> Result<String>
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    /** What the bot last sent that a model made, for /report. Only the text of the request and of the answer or prompt, never the picture. */
    private data class LastOutput(val kind: String, val request: String, val content: String)
    @Volatile private var lastOutput: LastOutput? = null
    @Volatile private var currentRequest: String = ""

    private var pollingJob: Job? = null
    private val webSearch = WebSearch(client)

    private companion object {
        /** "docs: question" at the start of a message (any case, a space before the colon allowed). */
        private val DOCS_PREFIX = Regex("""(?is)^docs\s*:\s*(.*)$""")
        const val TAG = "LATAS_BOT"
        /** Free RAM needed to draw with an NPU model while the text model stays loaded: ≈ 1.5 GB for the model plus ~2 GB for Android. */
        const val KEEP_LLM_MIN_FREE_MIB = 3600L
        /** How long the image model stays loaded after a direct /img waiting for the next one. */
        const val IMAGE_SESSION_IDLE_MS = 5 * 60 * 1000L
        /** `/image` (English); `/image` is still accepted. */
        val IMAGE_COMMAND = Regex("^/(?:image|imagen)(?:@\\w+)?(?:\\s|$)", RegexOption.IGNORE_CASE)
        /** Same for an NPU image model: the NPU keeps its burst-mode power vote while the networks are loaded, so it is freed sooner. */
        const val NPU_SESSION_IDLE_MS = 90 * 1000L
    }

    /**
     * "Image session": after a direct /img with a CPU/GPU model the image model stays loaded and the text model stays
     * unloaded, so the next /img skips both reloads. Any other message (it needs the text model), five idle minutes,
     * a failure or stopping the bot end it: the image model is freed and the text model is loaded again.
     * Only touched from the single worker coroutine.
     */
    private var imageSession = false

    /** The text model stayed loaded during the session (NPU image models with free RAM): ending it only frees the image model. */
    private var imageSessionLlmKept = false
    private var imageSessionIdleMs = IMAGE_SESSION_IDLE_MS

    private suspend fun endImageSession() {
        if (!imageSession) return
        imageSession = false
        imageGenerator.release()
        if (imageSessionLlmKept) return
        reloadLlm().onFailure { err ->
            sendTelegramMessage(allowedChatId, "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app.")
        }
    }

    /** A text message or photo caption that is a direct `/img` (not `/image`): the only thing that can run with the text model unloaded. */
    private fun isDirectImg(update: JSONObject): Boolean {
        val m = update.optJSONObject("message") ?: return false
        val t = (m.optString("text", "").ifBlank { m.optString("caption", "") }).trim()
        return Regex("^/img(?:@\\w+)?(?:\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(t)
    }

    private var workerJob: Job? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)  // Channel.isEmpty
    fun start(scope: CoroutineScope) {
        pollingJob?.cancel()
        workerJob?.cancel()

        // Messages are processed by a separate worker so the polling loop can keep calling
        // getUpdates (which is what makes Telegram forget a message). Processing inside the
        // polling loop left the message unconfirmed for the whole (slow) generation, so a
        // stop or crash meant it was delivered, and answered, again on the next start.
        val queue = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        workerJob = scope.launch(Dispatchers.IO) {
            while (true) {
                // With an image session open, wait at most IMAGE_SESSION_IDLE_MS for the next message.
                val update = if (imageSession) {
                    val r = kotlinx.coroutines.withTimeoutOrNull(imageSessionIdleMs) { queue.receiveCatching() }
                    if (r == null) { // idle: free the image model, load the text model again
                        try { endImageSession() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (t: Throwable) { Log.e(TAG, "Error cerrando la sesión de imagen", t) }
                        continue
                    }
                    r.getOrNull() ?: break
                } else {
                    queue.receiveCatching().getOrNull() ?: break
                }
                try {
                    if (imageSession && !isDirectImg(update)) endImageSession()
                    handleUpdate(update)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Error procesando el mensaje", t)
                    reportError(update, t)
                }
                // Memory upkeep after the reply went out: summary (skipped while another
                // message waits, so it never delays one) and then saving the turn. It runs in
                // this same worker, so it never overlaps the next message.
                try {
                    // The summary needs the text model, which an open image session has unloaded.
                    if (!imageSession) agentOrchestrator.afterReply("telegram_$allowedChatId", idle = queue.isEmpty)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Error guardando la memoria", t)
                }
            }
        }

        pollingJob = scope.launch(Dispatchers.IO) {
            Log.i(TAG, "Chat iniciado (chat permitido: $allowedChatId)")
            transport.poll { queue.trySend(it) }
        }
    }

    /** Tells the owner that something broke instead of leaving the chat silent. */
    private fun reportError(update: JSONObject, t: Throwable) {
        try {
            val chatId = update.optJSONObject("message")?.optJSONObject("chat")?.optLong("id") ?: return
            if (chatId == allowedChatId) {
                // An error in a class initializer arrives as ExceptionInInitializerError: null; the cause and the place say what broke.
                val chain = generateSequence(t) { it.cause }.take(4).joinToString(" ← ") { "${it.javaClass.simpleName}${it.message?.let { m -> ": " + m.take(160) } ?: ""}" }
                val where = generateSequence(t) { it.cause }.last().stackTrace.firstOrNull { it.className.startsWith("com.localai") }?.let { "\n@ ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
                Log.e(TAG, "Error interno", t)
                sendTelegramMessage(chatId, tr("⚠️ Internal error: $chain$where", "⚠️ Error interno: $chain$where"))
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun handleUpdate(update: JSONObject) {
        if (!update.has("message")) return
        val message = update.getJSONObject("message")
        val chatId = message.getJSONObject("chat").getLong("id")

        if (chatId != allowedChatId) {
            Log.w(TAG, "Mensaje ignorado: chat $chatId no coincide con el Chat ID configurado ($allowedChatId)")
            return
        }
        // Messages sent while the server was off pile up at Telegram; answering hours-old
        // questions on startup is confusing, so skip anything older than 10 minutes.
        val ageSeconds = System.currentTimeMillis() / 1000 - message.optLong("date", 0L)
        if (message.has("date") && ageSeconds > 600) {
            Log.w(TAG, "Mensaje antiguo ignorado (${ageSeconds / 60} min)")
            return
        }
        Log.i(TAG, "Mensaje recibido: " + listOf("photo", "voice", "text").filter { message.has(it) }.joinToString())

        val sessionId = "telegram_$chatId"  // keep in sync with the afterReply call in start()

        when {
            message.has("photo") -> {
                setCpuBusy(downloadsActive())
                val statusMsgId = sendTelegramMessage(chatId, tr("👁️ Downloading and analysing the image...", "👁️ Descargando y analizando imagen..."))
                val photoArray = message.getJSONArray("photo")
                val fileId = photoArray.getJSONObject(photoArray.length() - 1).getString("file_id")
                val caption = message.optString("caption", tr("Describe and analyse this image in detail.", "Describe y analiza esta imagen en detalle."))
                currentRequest = caption

                val imgFile = downloadTelegramFile(fileId, "img_${System.currentTimeMillis()}.jpg")
                if (imgFile == null) {
                    deliverReply(chatId, statusMsgId, tr("⚠️ The image could not be downloaded from Telegram.", "⚠️ No se pudo descargar la imagen desde Telegram."))
                    return
                }

                // A photo with /img, /image, /video or /videop in its caption is the starting point of a picture or a video.
                val cmd = Regex("^/(img|image|imagen|videop|video)(?:@\\w+)?(?:\\s+(.*))?$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(caption.trim())
                if (cmd != null) {
                    try {
                        handlePhotoCommand(chatId, statusMsgId, cmd.groupValues[1].lowercase(), cmd.groupValues[2].trim(), imgFile)
                    } finally {
                        if (imgFile.exists()) imgFile.delete()
                    }
                    return
                }

                try {
                    val reply = agentOrchestrator.processImagePrompt(sessionId, caption, imgFile.absolutePath)
                    deliverReply(chatId, statusMsgId, reply + speedFooter())
                } finally {
                    if (imgFile.exists()) imgFile.delete()
                }
            }

            message.has("voice") -> {
                setCpuBusy(downloadsActive())
                val statusMsgId = sendTelegramMessage(chatId, tr("🎧 Listening to the voice note...", "🎧 Escuchando nota de voz..."))
                val fileId = message.getJSONObject("voice").getString("file_id")
                val voiceResult = voiceManager.processTelegramVoice(fileId)

                voiceResult.onSuccess { transcript ->
                    currentRequest = transcript
                    editOrSend(chatId, statusMsgId, tr("🗣️ You: \"$transcript\"\n\n🧠 Thinking...", "🗣️ Tú: \"$transcript\"\n\n🧠 Pensando..."))
                    val reply = agentOrchestrator.processUserPrompt(sessionId, transcript)
                    deliverReply(chatId, statusMsgId, "🗣️ \"$transcript\"\n\n$reply" + agentOrchestrator.sourcesFooter(reply) + speedFooter())
                }.onFailure { err ->
                    deliverReply(chatId, statusMsgId, "⚠️ ${err.message}")
                }
            }

            message.has("text") -> {
                setCpuBusy(downloadsActive())
                val text = message.getString("text")
                val trimmed = text.trim()
                if (!trimmed.startsWith("/report", ignoreCase = true)) currentRequest = trimmed
                val imageSel = imageSelection()
                val autoSubject = if (imageSel != null && !commandProcessor.isCommand(text)) ImageIntent.extractPrompt(text) else null
                if (trimmed.equals("/img", ignoreCase = true) || trimmed.startsWith("/img ", ignoreCase = true)) {
                    val direct = DirectImage.parse(trimmed.substring("/img".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎨 Image generation is turned off.\nTurn it on in the LATAS app → \"Images\".", "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\".")
                        )
                    } else if (direct == null) {
                        // Chosen from Telegram's "/" menu there is only "/img": answer with the template, ready to copy (tap it).
                        sendTelegramHtml(
                            chatId,
                            tr("🎨 <b>/img</b> draws EXACTLY what you write, without rewriting it with the text model.\n", "🎨 <b>/img</b> dibuja EXACTAMENTE lo que escribas, sin reescribirlo con el modelo de texto.\n") +
                                tr("Tap the template to copy it, change the text before the <b>|</b> and send it:\n\n", "Toca la plantilla para copiarla, cambia el texto de antes de <b>|</b> y envíala:\n\n") +
                                "<code>/img a young woman smiling in a cafe, natural light, photo | ${RealismGuard.SUGGESTED_NEGATIVE}</code>\n\n" +
                                tr("• What comes after the <b>|</b> is the negative (what you do NOT want). If you leave it out, one is added by default ", "• Lo de después de <b>|</b> es el negativo (lo que NO quieres). Si no lo pones, ya se añade uno por defecto ") +
                                tr("against bad anatomy (hands, fingers, limbs) and objects you did not ask for. Nothing about style is added: ", "contra malas anatomías (manos, dedos, extremidades) y objetos que no pediste. No se añade nada de estilo: ") +
                                tr("anime, cartoon or photo come out as you write.\n", "anime, cartoon o foto salen según lo que escribas.\n") +
                                tr("• Best in English and with short tags.\n", "• Mejor en inglés y con etiquetas cortas.\n") +
                                tr("• Useful options: <code>--n 4</code> variants (up to 10), <code>--seed 42</code>, <code>--steps 30</code>, ", "• Opciones útiles: <code>--n 4</code> variantes (hasta 10), <code>--seed 42</code>, <code>--steps 30</code>, ") +
                                PlayText.clean(tr("<code>--refine x3</code> (NPU), <code>--vary</code>. With a PHOTO and this command in the caption: <code>--strength 0.6</code>, and the masks <code>--keep car</code> (keep it, redraw the rest) or <code>--only body</code> (change only that).\n", "<code>--refine x3</code> (NPU), <code>--vary</code>. Con una FOTO y este comando en el pie: <code>--strength 0.6</code>, y las máscaras <code>--keep coche</code> (conservarlo, redibujar el resto) o <code>--only cuerpo</code> (cambiar solo eso).\n")) +
                                tr("• All the options: /help", "• Todas las opciones: /help")
                        )
                        sendTelegramHtml(chatId, OptionSnippets.img())
                    } else {
                        handleImageRequest(chatId, direct.prompt, imageSel, direct)
                    }
                } else if (IMAGE_COMMAND.containsMatchIn(trimmed)) {
                    val subject = trimmed.replaceFirst(IMAGE_COMMAND, "").trim()
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎨 Image generation is turned off.\nTurn it on in the LATAS app → \"Images\" (RealVisXL, DreamShaper XL, Z-Image or an NPU model).", "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\" (RealVisXL, DreamShaper XL, Z-Image o un modelo NPU).")
                        )
                    } else if (subject.isEmpty()) {
                        sendTelegramMessage(chatId, tr("🎨 Write what to draw, for example:\n/image an astronaut cat on the moon", "🎨 Escribe qué dibujar, por ejemplo:\n/image un gato astronauta en la luna"))
                    } else {
                        handleImageRequest(chatId, subject, imageSel)
                    }
                } else if (trimmed.equals("/video", ignoreCase = true) || trimmed.startsWith("/video ", ignoreCase = true)) {
                    val req = ClipRequest.parse(trimmed.substring("/video".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎞️ Videos need the image model.\nTurn it on in the LATAS app → \"Images\".", "🎞️ Los vídeos necesitan el modelo de imágenes.\nActívalo en la app LATAS → \"Generación de imágenes\".")
                        )
                    } else if (req == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎞️ /video makes a short, silent video with few frames per second: the text model plans a ", "🎞️ /video crea un vídeo corto y mudo con pocos fotogramas por segundo: el modelo de texto planifica una ") +
                                tr("sequence of pictures that change little from one to the next, the image model draws each one starting from the ", "secuencia de imágenes que cambian poco una de otra, el modelo de imágenes dibuja cada una partiendo de la ") +
                                tr("previous one, and they are joined with cross-fades.\n\n", "anterior y se unen con fundidos.\n\n") +
                                tr("/video a boat sailing towards a storm\n", "/video un barco que navega hacia una tormenta\n") +
                                tr("/video a boat… --sec 6   ← seconds (2-10, default 4)\n", "/video un barco… --sec 6   ← segundos (2-10, por defecto 4)\n") +
                                tr("/video a boat… --fps 3   ← pictures per second (1-4, default 2); more fps = more pictures to draw\n", "/video un barco… --fps 3   ← imágenes por segundo (1-4, por defecto 2); más fps = más imágenes que dibujar\n") +
                                tr("/video a boat… --strength 0.4   ← how much each picture changes from the previous one (0.2-0.9, default 0.55)\n\n", "/video un barco… --strength 0.4   ← cuánto cambia cada imagen respecto a la anterior (0.2-0.9, por defecto 0.55)\n\n") +
                                tr("With a photo and /video in the caption, the photo is the first frame and it is animated.\n", "Con una foto y /video en el pie, la foto es el primer fotograma y se anima.\n") +
                                tr("For presentations with slides and text use /videop.", "Para presentaciones con diapositivas y texto usa /videop.")
                        )
                        sendTelegramHtml(chatId, OptionSnippets.video())
                    } else {
                        handleClipRequest(chatId, req, imageSel)
                    }
                } else if (trimmed.equals("/videop", ignoreCase = true) || trimmed.startsWith("/videop ", ignoreCase = true)) {
                    val req = VideoRequest.parse(trimmed.substring("/videop".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎬 Videos need the image model.\nTurn it on in the LATAS app → \"Images\".", "🎬 Los vídeos necesitan el modelo de imágenes.\nActívalo en la app LATAS → \"Generación de imágenes\".")
                        )
                    } else if (req == null) {
                        sendTelegramMessage(
                            chatId,
                            tr("🎬 /videop makes a video presentation: the text model plans the slides ", "🎬 /videop crea una presentación en vídeo: el modelo de texto planifica las diapositivas ") +
                                tr("(title, text and picture) and the image model draws each one.\n\n", "(título, texto e imagen) y el modelo de imágenes dibuja cada una.\n\n") +
                                tr("/videop how a volcano works\n", "/videop cómo funciona un volcán\n") +
                                tr("/videop history of coffee --slides 8   ← fix the number of slides (2-12); without it the model decides from the topic (4-10)\n", "/videop historia del café --slides 8   ← fijar el número de diapositivas (2-12); sin esto lo decide el modelo según el tema (4-10)\n") +
                                tr("/videop history of coffee --sec 6   ← fix the seconds per slide (4-15); without it each one lasts as long as its text takes to read (5-15 s)\n\n", "/videop historia del café --sec 6   ← fijar los segundos por diapositiva (4-15); sin esto cada una dura lo que se tarda en leer su texto (5-15 s)\n\n") +
                                tr("With the content already prepared (so the text model does not invent it), write it yourself:\n", "Con el contenido ya preparado (sin que el modelo de texto lo invente), escríbelo tú:\n") +
                                tr("/videop --sec 6\nGENERAL_TITLE: Coffee\nVISUAL_STYLE: flat illustration, warm colors\n", "/videop --sec 6\nTITULO_GENERAL: El café\nESTILO_VISUAL: flat illustration, warm colors\n") +
                                tr("SLIDE 1\nTITLE: Origin\nTEXT: Coffee was born in Ethiopia.\nIMAGE: coffee plant, green hills, sunrise\n", "DIAPOSITIVA 1\nTITULO: Origen\nTEXTO: El café nació en Etiopía.\nIMAGEN: coffee plant, green hills, sunrise\n") +
                                tr("SLIDE 2\n…\n", "DIAPOSITIVA 2\n…\n") +
                                tr("(VISUAL_STYLE and IMAGE are optional: if IMAGE is missing the text model writes it from the title and the text)\n\n", "(ESTILO_VISUAL e IMAGEN son opcionales: si falta IMAGEN el modelo de texto la escribe a partir del título y el texto)\n\n") +
                                PlayText.clean(tr("With an NPU model it takes a few minutes; with the CPU ones, several minutes per slide.", "Con un modelo NPU tarda pocos minutos; con los de CPU, varios minutos por diapositiva."))
                        )
                        sendTelegramHtml(chatId, OptionSnippets.videop())
                    } else {
                        handleVideoRequest(chatId, req, imageSel)
                    }
                } else if (trimmed.equals("/source", ignoreCase = true) || trimmed.startsWith("/source ", ignoreCase = true)) {
                    handleSource(chatId, trimmed.substring("/source".length).trim())
                } else if (trimmed.equals("/docs", ignoreCase = true) || trimmed.startsWith("/docs ", ignoreCase = true)) {
                    handleDocs(chatId, sessionId, trimmed.substring("/docs".length).trim())
                } else if (trimmed.equals("/cita", ignoreCase = true) || trimmed.startsWith("/cita ", ignoreCase = true) || trimmed.equals("/quote", ignoreCase = true) || trimmed.startsWith("/quote ", ignoreCase = true)) {
                    val question = trimmed.substringAfter(' ', "").trim()
                    if (question.isEmpty()) sendTelegramMessage(chatId, tr("📚 Write what to look for and you get the passages of your documents with their sources, without the model, for example:\n/quote pressure valve inspection", "📚 Escribe qué buscar y recibes los pasajes de tus documentos con sus fuentes, sin usar el modelo, por ejemplo:\n/cita revisión de la válvula de presión"))
                    else deliverReply(chatId, null, agentOrchestrator.quotePassages(question))
                } else if (DOCS_PREFIX.matchEntire(trimmed) != null) {
                    handleDocs(chatId, sessionId, DOCS_PREFIX.matchEntire(trimmed)!!.groupValues[1].trim())
                } else if (trimmed.equals("/report", ignoreCase = true) || trimmed.startsWith("/report ", ignoreCase = true)) {
                    handleReport(chatId, trimmed.substring("/report".length).trim())
                } else if (trimmed.equals("/web", ignoreCase = true) || trimmed.startsWith("/web ", ignoreCase = true)) {
                    val query = trimmed.substring("/web".length).trim()
                    if (query.isEmpty()) {
                        sendTelegramMessage(chatId, tr("🔎 Write what to search for, for example:\n/web yesterday\'s league results", "🔎 Escribe qué buscar, por ejemplo:\n/web resultados de la liga de ayer"))
                    } else {
                        handleWebRequest(chatId, sessionId, query)
                    }
                } else if (!commandProcessor.isCommand(text) && WebIntent.extractQuery(text) != null) {
                    handleWebRequest(chatId, sessionId, WebIntent.extractQuery(text)!!)
                } else if (imageSel != null && autoSubject != null) {
                    handleImageRequest(chatId, autoSubject, imageSel)
                } else if (commandProcessor.isCommand(text)) {
                    val reply = commandProcessor.processCommand(sessionId, text)
                    if (reply == CommandProcessor.HELP_MARKER) splitHtml(CommandProcessor.HELP_HTML, 3800).forEach { sendTelegramHtml(chatId, it) }
                    else sendTelegramMessage(chatId, reply)
                } else {
                    val statusMsgId = sendTelegramMessage(chatId, tr("🧠 Thinking...", "🧠 Pensando..."))
                    if (autoWeb() && wantsWeb(sessionId, text)) {
                        handleWebRequest(chatId, sessionId, text, fallbackToChat = true, existingStatusId = statusMsgId)
                    } else {
                        // If the documents do not hold the answer and the web search is allowed, search the web instead of making it up.
                        val webOk = autoWeb() && online()
                        val reply = agentOrchestrator.processUserPrompt(sessionId, text, deferToWeb = webOk)
                        if (webOk && agentOrchestrator.takeDocsMissed()) {
                            handleWebRequest(chatId, sessionId, text, fallbackToChat = true, existingStatusId = statusMsgId)
                        } else {
                            deliverReply(chatId, statusMsgId, reply + agentOrchestrator.sourcesFooter(reply) + speedFooter())
                        }
                    }
                }
            }
        }
    }

    /** /report [note]: keeps a report of the last thing a model made, on the phone only (see ReportStore). */
    private fun handleReport(chatId: Long, note: String) {
        val store = reports
        val last = lastOutput
        when {
            store == null -> sendTelegramMessage(chatId, tr("🚩 Reports are not available in this build.", "🚩 Las denuncias no están disponibles en esta compilación."))
            last == null -> sendTelegramMessage(chatId, tr("🚩 There is nothing to report yet: send /report right after an answer, picture or video you want to report.", "🚩 Todavía no hay nada que denunciar: envía /report justo después de la respuesta, imagen o vídeo que quieras denunciar."))
            else -> {
                store.add(last.kind, last.request, last.content, note)
                sendTelegramMessage(
                    chatId,
                    tr("🚩 Report saved. It stays on your phone: in the LATAS app → Advanced → \"Reports\" you can read it, delete it or send it to the developer. ", "🚩 Denuncia guardada. Se queda en tu teléfono: en la app LATAS → Avanzado → «Denuncias» puedes leerla, borrarla o enviarla al desarrollador. ") +
                        tr("If the content is illegal, also report it to the authorities.", "Si el contenido es ilegal, denúncialo también a las autoridades.")
                )
                lastOutput = null
            }
        }
    }

    /** Photo sent with a /img, /image, /video or /videop caption. */
    private suspend fun handlePhotoCommand(chatId: Long, statusId: Int?, command: String, args: String, photo: File) {
        // Content filters: the photo is looked at BEFORE anything is made from it (the keyword filter cannot see a picture). Fails closed.
        // The check for children cannot be turned off (both editions, filters on or off); the other categories of the photo only stop it while the filters are on.
        run {
            if (imageSession) endImageSession()   // an open image session has the text model unloaded: bring the vision model back to look at the photo
            val verdict = agentOrchestrator.screenPhoto(photo.absolutePath)
            if (ContentGuard.photoBlocked(verdict)) {
                editOrSend(chatId, statusId, ContentGuard.photoRefusal(verdict) +
                    (if (verdict == ContentGuard.PhotoVerdict.UNCLEAR) "\n(" + tr("model answer", "respuesta del modelo") + ": " + agentOrchestrator.lastScreenReply.ifBlank { "—" } + ")" else ""))
                return
            }
        }
        val sel = imageSelection()
        if (sel == null) {
            editOrSend(chatId, statusId, tr("🎨 Image generation is turned off.\nTurn it on in the LATAS app → \"Images\".", "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\"."))
            return
        }
        when (command) {
            "video" -> {
                val req = ClipRequest.parse(args, allowEmpty = true)
                if (req == null) editOrSend(chatId, statusId, tr("🎞️ I did not understand the video command. Try: /video the person waves --sec 4", "🎞️ No entendí el comando del vídeo. Prueba: /video la persona saluda --sec 4"))
                else {
                    editOrSend(chatId, statusId, tr("🎞️ Photo received.", "🎞️ Foto recibida."))
                    handleClipRequest(chatId, req, sel, photo)
                }
            }
            "videop" -> {
                val req = VideoRequest.parse(args, allowEmptyTopic = true)
                if (req == null) editOrSend(chatId, statusId, tr("🎬 I did not understand the presentation command. Try: /videop the topic --sec 6", "🎬 No entendí el comando de la presentación. Prueba: /videop el tema --sec 6"))
                else {
                    editOrSend(chatId, statusId, tr("🎬 Photo received.", "🎬 Foto recibida."))
                    handleVideoRequest(chatId, req, sel, photo)
                }
            }
            "img" -> {
                val direct = DirectImage.parse(args)
                if (direct == null) editOrSend(chatId, statusId, tr("🎨 Write what to change in the photo caption, for example:\n/img same scene at night, rain --strength 0.6", "🎨 Escribe qué cambiar en el pie de la foto, por ejemplo:\n/img misma escena de noche, lluvia --strength 0.6"))
                else {
                    editOrSend(chatId, statusId, tr("🎨 Photo received.", "🎨 Foto recibida."))
                    handleImageRequest(chatId, direct.prompt, sel, direct, photo)
                }
            }
            else -> {
                if (args.isEmpty()) editOrSend(chatId, statusId, tr("🎨 Write what you want in the photo caption, for example:\n/image the same scene as a watercolour", "🎨 Escribe qué quieres en el pie de la foto, por ejemplo:\n/image la misma escena como una acuarela"))
                else {
                    editOrSend(chatId, statusId, tr("🎨 Photo received.", "🎨 Foto recibida."))
                    handleImageRequest(chatId, args, sel, null, photo)
                }
            }
        }
    }

    /**
     * Text-to-image. By default the LLM writes the English prompt from [subject]; with [direct] (the
     * `/img` command) the prompt is used exactly as typed, with its own negative prompt, seed and
     * number of variants.
     */
    private suspend fun handleImageRequest(chatId: Long, subject: String, sel: ImageSelection, direct: DirectImage? = null, photo: File? = null) {
        ContentGuard.checkImage(subject, hasPhoto = photo != null)?.let { sendTelegramMessage(chatId, ContentGuard.refusal(it)); return }
        // --keep X / --only X: find that part of the photo first, so a wrong name or a photo without it fails before anything is loaded.
        var photoMask: PhotoMask.Mask? = null
        var maskSpec: PhotoMask.Spec? = null
        var maskInit: File? = null
        var maskNegative: String? = null
        var maskSubject: String? = null
        var promptNote: String? = null
        var placeNote: String? = null
        var viewWords: String? = null
        var viewPending = false
        var viewNote: String? = null
        var ghostPending = false
        var ghostNote: String? = null
        // After pasting with --keep a second, light pass lets the model settle the object into the scene (light, contact, shadow): --noblend skips it.
        val doBlend = direct != null && direct.maskText != null && photo != null && direct.noBlend != true && (direct.maskKeep || direct.blend != null)
        val blendStrength = direct?.blend ?: 0.4f
        // Start files of earlier --keep runs that were cut short.
        cacheDir.listFiles { f -> f.name.startsWith("maskinit_") && System.currentTimeMillis() - f.lastModified() > 10 * 60 * 1000 }?.forEach { it.delete() }
        if (direct?.maskText != null) {
            val dir = maskDir
            if (photo == null) {
                sendTelegramMessage(chatId, tr("🎭 --keep and --only work on a photo: send the photo with the command in its caption.", "🎭 --keep y --only trabajan sobre una foto: envía la foto con la orden en el pie.")); return
            }
            if (dir == null) {
                sendTelegramMessage(chatId, tr("🎭 Masks are not available in this build.", "🎭 Las máscaras no están disponibles en esta compilación.")); return
            }
            val maskStatus = sendTelegramMessage(chatId, tr("🎭 Looking for \"${direct.maskText}\" in the photo…", "🎭 Buscando \"${direct.maskText}\" en la foto…"))
            try {
                val spec = PhotoMask.parse(direct.maskText, direct.maskKeep)
                val ok = kotlinx.coroutines.withContext(Dispatchers.IO) { PhotoMask.ensureModels(dir, spec) }
                if (!ok) {
                    editOrSend(chatId, maskStatus, tr("🎭 I could not download the mask models (no connection?). Try again later.", "🎭 No pude descargar los modelos de máscara (¿sin conexión?). Inténtalo más tarde.")); return
                }
                photoMask = kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.build(dir, photo, spec) }
                maskSpec = spec
                if (spec.keep && (direct.maskScale != null || direct.maskAt != null || direct.maskFlip)) {
                    val at = direct.maskAt?.let { PhotoMask.parseAt(it) }
                    photoMask = photoMask!!.placed(direct.maskScale ?: 1f, at?.first, at?.second, direct.maskFlip)
                    placeNote = tr("object placed: scale ${direct.maskScale ?: 1f}, at ${direct.maskAt ?: "same place"}${if (direct.maskFlip) ", mirrored" else ""}",
                        "objeto colocado: escala ${direct.maskScale ?: 1f}, en ${direct.maskAt ?: "el mismo sitio"}${if (direct.maskFlip) ", volteado" else ""}")
                } else if (!spec.keep && (direct.maskScale != null || direct.maskAt != null || direct.maskFlip || direct.viewText != null)) {
                    sendTelegramMessage(chatId, tr("ℹ️ --scale, --at, --flip and --view only work with --keep; ignored.", "ℹ️ --scale, --at, --flip y --view solo funcionan con --keep; se ignoran."))
                }
                if (spec.keep && direct.viewText != null) { viewWords = PhotoMask.viewPhrase(direct.viewText); viewPending = true }
                if (spec.keep && direct.ghost) ghostPending = true
                if (spec.keep) {
                    // The model starts from the photo WITHOUT the kept object, and its name goes into the negative: it must not draw a second one.
                    maskInit = kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.erasedStart(photo, photoMask!!, cacheDir) }
                    val named = if (spec.targets.any { it.source == PhotoMask.Source.SUBJECT }) kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.subjectClassName(dir, photo, photoMask!!) } else null
                    maskSubject = named
                    maskNegative = PhotoMask.keepNegative(spec, named)
                } else {
                    maskNegative = PhotoMask.onlyNegative(spec)   // --only body/clothes: no second head inside the area that changes
                    // The area that changes is ERASED in the picture the model starts from (filled from its surroundings), so it draws the new clothes there
                    // instead of redrawing the old ones (or a person with a face) from what it sees.
                    if (PhotoMask.onlyKeepsHead(spec)) maskInit = kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.erasedStart(photo, photoMask!!, cacheDir) }
                }
                editOrSend(chatId, maskStatus, tr("🎭 Mask ready: ${spec.label} (${if (spec.keep) "kept from the photo" else "the only part that changes"}).", "🎭 Máscara lista: ${spec.label} (${if (spec.keep) "se conserva de la foto" else "es lo único que cambia"})."))
            } catch (e: PhotoMask.MaskException) {
                editOrSend(chatId, maskStatus, "🎭 ${e.message}"); return
            } catch (t: Throwable) {
                Log.w(TAG, "Máscara fallida", t)
                editOrSend(chatId, maskStatus, tr("🎭 The mask could not be made: ${t.message}", "🎭 No se pudo hacer la máscara: ${t.message}")); return
            }
        }
        val imageModelFile = sel.file
        // A photo with an NPU model needs the NPU's VAE encoder (a small separate download, loaded only for this).
        var npuEncoder: File? = null
        if (photo != null && sel.variant.npu) {
            val note = sendTelegramMessage(chatId, tr("📥 Preparing the NPU image encoder…", "📥 Preparando el codificador de imagen del NPU…"))
            npuEncoder = ensureNpuEncoder(if (sel.variant.sdVersion == 3) sel.variant.size else 512)
            if (npuEncoder == null) {
                editOrSend(
                    chatId, note,
                    tr("🎨 I could not get the NPU image encoder for this phone (no connection, or there is not one published yet ", "🎨 No pude conseguir el codificador de imagen del NPU para este teléfono (sin conexión, o aún no hay uno publicado ") +
                        tr("for your chip).\nPick DreamShaper XL or Z-Image in the LATAS app → \"Images\" to start from a photo.", "para tu chip).\nElige DreamShaper XL o Z-Image en la app LATAS → \"Generación de imágenes\" para partir de una foto.")
                )
                return
            }
        }
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                tr("🎨 I do not have the ${sel.variant.label} image model yet.\n", "🎨 Aún no tengo el modelo de imágenes ${sel.variant.label}.\n") +
                    tr("Open the LATAS app → \"Images\" and tap Download (≈ ${sel.variant.approxGb} GB).", "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB).")
            )
            return
        }
        // Realistic proportions and no invented objects, unless the request is stylised or has --free.
        val guarded = direct?.free != true
        val realistic = guarded && RealismGuard.applies(subject)
        val statusId: Int?
        val prompt: String
        // Things the user excluded ("sin gente"), found by the text model: they go to the negative prompt.
        var llmNegative: String? = null
        // Timings of each phase, shown at the end ("⏱ prompt 14 s · carga 20 s · 8 pasos 160 s …").
        val phases = mutableListOf<String>()
        if (direct != null) {
            statusId = sendTelegramMessage(chatId, tr("🎨 Preparing…", "🎨 Preparando…"))
            // --vary adds random composition / light choices (a direct prompt is otherwise used as typed).
            // --keep: the text describes the new scene; the kept object's name is cut out so the model does not draw another one.
            val spec0 = maskSpec
            val directText = if (spec0 != null && spec0.keep) PhotoMask.scenePrompt(direct.prompt, spec0, maskSubject)
                else if (spec0 != null) PhotoMask.onlyPrompt(direct.prompt, spec0) else direct.prompt
            if (directText != direct.prompt) promptNote = tr("text without the object's or person's name: \"$directText\"", "texto sin el nombre del objeto o la persona: \"$directText\"")
            prompt = if (direct.vary == true) "$directText, ${PromptVariety.pick(directText)}" else directText
        } else {
            statusId = sendTelegramMessage(chatId, tr("✍️ The text model is writing the prompt…", "✍️ El modelo de texto escribe el prompt…"))
            val t0 = System.currentTimeMillis()
            if (sel.variant.npu) {
                // Short tags in the style each NPU model likes, without repeats or contradictions (see ImagePrompt.kt).
                val style = when (sel.variant) {
                    com.localai.latas.image.ImageVariant.NPUDS -> ImagePromptStyle.DREAMSHAPER
                    com.localai.latas.image.ImageVariant.NPUCY -> ImagePromptStyle.PHOTO
                    com.localai.latas.image.ImageVariant.NPUXL -> ImagePromptStyle.DREAMSHAPER
                    com.localai.latas.image.ImageVariant.NPUXLH -> ImagePromptStyle.DREAMSHAPER
                    com.localai.latas.image.ImageVariant.NPUXL1K -> ImagePromptStyle.DREAMSHAPER
                    com.localai.latas.image.ImageVariant.NPUXLL -> ImagePromptStyle.PHOTO
                    com.localai.latas.image.ImageVariant.NPUXLL1K -> ImagePromptStyle.PHOTO
                    else -> ImagePromptStyle.SD15
                }
                val ip = agentOrchestrator.buildNpuImagePrompt(subject, style, guarded, realistic)
                prompt = ip.positive
                llmNegative = ip.negative.ifBlank { null }
            } else {
                // Z-Image Turbo gives nearly the same picture for the same request: its prompts are written freely and get random choices.
                val creative = sel.variant == com.localai.latas.image.ImageVariant.ZIMG
                val written = agentOrchestrator.buildImagePrompt(subject, guarded, realistic, creative)
                prompt = if (creative) "$written, ${PromptVariety.pick(subject + " " + written)}" else written
            }
            val speed = agentOrchestrator.speedLine().removePrefix("⏱ ").substringBefore("\n").substringBefore(" · prompt")
            phases += tr("prompt ${secs(t0)}", "prompt ${secs(t0)}") + if (speed.isNotBlank()) " ($speed)" else ""
        }
        val count = direct?.count ?: 1
        val eta = when {
            sel.variant.sdVersion == 3 && sel.variant.npu -> tr("longer than the other NPU models: it is SDXL at ${sel.variant.size} px, on the NPU", "más que los otros modelos NPU: es SDXL a ${sel.variant.size} px, en el NPU")
            sel.variant.npu -> tr("a few seconds per picture, on the NPU", "unos segundos por imagen, en el NPU")
            sel.variant == com.localai.latas.image.ImageVariant.ZIMG || sel.variant == com.localai.latas.image.ImageVariant.DSXL ||
                sel.variant == com.localai.latas.image.ImageVariant.RVXL ->
                tr("several minutes per picture", "varios minutos por imagen")
            else -> tr("1-3 minutes per picture", "1-3 minutos por imagen")
        }
        val photoStrength = direct?.strength ?: (if (maskSpec?.keep == true) 0.75f else if (maskSpec != null && PhotoMask.onlyKeepsHead(maskSpec)) 0.8f else 0.6f)
        val header = tr("🎨 ${if (count > 1) "$count pictures" else "Picture"} with ${sel.variant.label} (may take $eta)", "🎨 ${if (count > 1) "$count imágenes" else "Imagen"} con ${sel.variant.label} (puede tardar $eta)") +
            (if (photo != null) tr("\n📷 From your photo, strength ${"%.2f".format(java.util.Locale.US, photoStrength)}", "\n📷 A partir de tu foto, fuerza ${"%.2f".format(java.util.Locale.US, photoStrength)}") +
                (if (sel.variant.npu && com.localai.latas.image.FaceKeep.amount(direct?.face ?: -1f, direct?.prompt ?: subject) > 0f) tr(" · faces kept if found", " · caras conservadas si las encuentra") else "") else "") + "\n«$prompt»"
        // NPU models are small (≈ 1.1 GB): with enough free RAM the text model can stay loaded, which saves
        // unloading it and reading it again for every picture (and keeps its prompt cache).
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        // A text model running on the NPU holds NPU memory the image networks need ("the NPU rejected text_encoder.bin"): unloaded too.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && !agentOrchestrator.llmOnNpu() && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        // A direct /img opens (or continues) an image session: the image model stays loaded for the next /img (and the text
        // model stays unloaded, or loaded if it was kept above). Anything else needing the text model closes a session first.
        // With an NPU model a photo start is left out: it loads the VAE encoder next to the networks and keeps nothing.
        val keepSession = direct != null && (!sel.variant.npu || photo == null)
        if (imageSession && !keepSession) endImageSession()
        val resumed = imageSession && !imageSessionLlmKept   // text model already unloaded, image model possibly loaded
        val llmUnloaded = !keepLlm || resumed
        if (!keepLlm && !resumed) editOrSend(chatId, statusId, "$header\n" + tr("📤 Freeing the text model's RAM…", "📤 Liberando la RAM del modelo de texto…"))

        // The tiny decoder (≈ 10 MB) must be there: without it the full VAE takes ≈ 30 minutes on the CPU.
        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n" + tr("⬇️ Downloading the fast decoder (≈ 10 MB)…", "⬇️ Descargando el decodificador rápido (≈ 10 MB)…"))
            decoderFile = ensureDecoder(sel.variant)
            if (decoderFile == null) editOrSend(chatId, statusId, tr("⚠️ I could not download the fast decoder; decoding will be very slow.", "⚠️ No pude descargar el decodificador rápido; la decodificación será muy lenta."))
        }

        // The text model and the image model do not fit in RAM together (a 6 GB LLM plus
        // Android leaves too little for Stable Diffusion), so the LLM is unloaded while drawing.
        if (!keepLlm && !resumed) unloadLlm()
        if (keepSession) {
            imageSession = true   // from here on, a failure must close it (the catch below does)
            imageSessionLlmKept = !llmUnloaded
            imageSessionIdleMs = if (sel.variant.npu) NPU_SESSION_IDLE_MS else IMAGE_SESSION_IDLE_MS
        }
        try {
            var sent = 0
            // The CPU/GPU models and NPU XL draw the pictures of one /img (--n) in ONE call: one load of the model and one encoding of the
            // prompt (seeds seed, seed+1, …). The pictures arrive together at the end. The other NPU models keep their networks and
            // embeddings between pictures instead (and send each one as soon as it is ready).
            val batch = count > 1 && photo == null && (!sel.variant.npu || sel.variant.sdVersion == 3)
            val batchFiles = mutableListOf<File>()
            val baseSeed = direct?.seed ?: (System.currentTimeMillis() and 0x7fffffff)
            for (k in 0 until count) {
                val picLabel = if (count > 1) tr("Picture ${k + 1} of $count · ", "Imagen ${k + 1} de $count · ") else ""
                val seed = baseSeed + k
                // Pictures (NPU and CPU models) are upscaled by Real-ESRGAN on the NPU when this chip has a build (1024 px, or 2048 with --x4).
                // Steps: the model's default, or --steps (Turbo models 1-6, NPU SD models 8-50, NPU XL 2-16).
                val steps = direct?.steps?.let {
                    if (sel.variant.sdVersion == 3) it.coerceIn(sel.variant.stepRange.first, sel.variant.stepRange.last)
                    else if (sel.variant.npu) it.coerceIn(8, 50)
                    else it.coerceIn(sel.variant.stepRange.first, sel.variant.stepRange.last)
                }
                    ?: sel.variant.steps
                val upscaleTo = when {
                    sel.upscaler == null || direct?.noUpscale == true -> 0
                    // 768 px pictures (NPU XL) are only enlarged on request (--x4): the engine makes a 1536 px picture.
                    sel.variant.sdVersion == 3 && direct?.big != true -> 0
                    direct?.big == true -> 2048
                    else -> 1024
                }
                // --view: draw the kept object again from another side, once, before the scene (the model is loaded for both).
                if (viewPending && photoMask != null && photo != null && maskSpec != null && viewWords != null) {
                    viewPending = false
                    val swapped = viewPass(chatId, statusId, header, picLabel, photo, photoMask, viewWords, direct, maskSubject, sel, imageModelFile, steps, seed, npuEncoder, decoderFile)
                    if (swapped != null) { photoMask = swapped; viewNote = tr("new view: ${direct?.viewText} ✓", "vista nueva: ${direct?.viewText} ✓") }
                    else viewNote = tr("new view FAILED (the object keeps its pose)", "vista nueva FALLÓ (el objeto conserva su postura)")
                }
                // --ghost: the scene is drawn from a start that already has a soft silhouette of the object in its final place and size.
                if (ghostPending && photoMask != null && photo != null && maskInit != null) {
                    ghostPending = false
                    val ghost = kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.ghostStart(photo, photoMask!!, maskInit!!, cacheDir) }
                    if (ghost != null) { maskInit?.delete(); maskInit = ghost; ghostNote = tr("ghost silhouette ✓", "silueta guía ✓") }
                    else ghostNote = tr("ghost silhouette FAILED", "silueta guía FALLÓ")
                }
                val out = File(cacheDir, "gen_${System.currentTimeMillis()}_$k.${if (upscaleTo >= 2048) "jpg" else "png"}")
                try {
                    val result = if (batch && k > 0) {
                        batchFiles.getOrNull(k)?.let { Result.success(it) }
                            ?: Result.failure(IllegalStateException(tr("the picture is missing", "falta la imagen")))
                    } else withProgress(chatId, statusId, header, picLabel, phases.takeIf { k == 0 }, batchTotal = if (batch) count else 0) { if (sel.variant.npu) {
                        // The text model's prompt is already short, clean and has its quality tags (ImagePrompt.kt);
                        // a direct (/img) one is used as typed (the CLIP encoder cuts anything past 77 tokens).
                        imageGenerator.generateNpu(
                            imageModelFile, sel.libDir, prompt, out, steps, sel.variant.guidance,
                            sel.variant.sdVersion, seed = seed, negativePrompt = listOfNotNull(direct?.negative ?: llmNegative, maskNegative).joinToString(", ").ifBlank { null },
                            upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                            refineSteps = if ((direct?.refine ?: 0) > 0) 10 else 0, refinePasses = direct?.refine ?: 1,
                            guarded = guarded, realistic = realistic,
                            initImage = maskInit ?: photo, encoder = npuEncoder, initSize = if (sel.variant.sdVersion == 3) sel.variant.size else 512,
                            keepFaces = com.localai.latas.image.FaceKeep.amount(direct?.face ?: -1f, direct?.prompt ?: subject), strength = photoStrength,
                            schedule = direct?.schedule?.takeIf { it != 0 } ?: imageSchedule(),
                            keepLoaded = keepSession || (!batch && k < count - 1) || doBlend,
                            count = if (batch) count else 1, batchOut = if (batch) batchFiles else null
                        )
                    } else {
                        // Turbo models ignore the negative prompt (no guidance), so the default rules go in the prompt.
                        val cpuPrompt = if (direct != null || !guarded) prompt
                            else "$prompt, " + if (realistic) RealismGuard.POSITIVE_REALISTIC else RealismGuard.POSITIVE_STYLED
                        // --size: multiples of 64 between 512 and 1024; --cfg between 1 and 4.
                        val size = direct?.size?.let { (it.coerceIn(512, 1024) / 64) * 64 } ?: sel.variant.size
                        val cfg = direct?.cfg?.coerceIn(1f, 4f) ?: sel.variant.guidance
                        imageGenerator.generate(
                            imageModelFile, cpuPrompt, out, size = size, steps = steps, decoder = decoderFile,
                            guidance = cfg, sampler = sel.variant.sampler, scheduler = sel.variant.scheduler,
                            // With the tiny decoder the full VAE is not needed at all.
                            textEncoder = sel.textEncoder, vae = if (decoderFile != null) null else sel.vae,
                            gpu = direct?.gpu ?: (sel.variant.gpuByDefault || imageGpu()),
                            stepCache = direct?.stepCache ?: sel.variant.stepCache,
                            keepLoaded = keepSession || (!batch && k < count - 1) || doBlend,
                            seed = seed, negativePrompt = listOfNotNull(direct?.negative, maskNegative).joinToString(", ").ifBlank { null }, guarded = guarded, realistic = realistic,
                            libDir = sel.libDir, upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                            initImage = maskInit ?: photo, strength = photoStrength,
                            count = if (batch) count else 1, batchOut = if (batch) batchFiles else null
                        )
                    } }
                    var failed = false
                    result.onSuccess { file ->
                        // --keep / --only: paste the photo's part (or the generated part) with the mask before sending.
                        // What ran, so a test shows which step did or did not happen (added to the line with the timings).
                        val notes = mutableListOf<String>()
                        if (photoMask != null && photo != null && maskSpec != null) {
                            if (maskSpec.targets.any { it.source == PhotoMask.Source.SUBJECT }) notes += tr("main subject: ${maskSubject ?: "not recognised"}", "sujeto principal: ${maskSubject ?: "no reconocido"}")
                            promptNote?.let { notes += it }
                            placeNote?.let { notes += it }
                            viewNote?.let { notes += it }
                            ghostNote?.let { notes += it }
                            notes += if (maskInit != null) tr("start with the area erased ✓", "inicio con la zona borrada ✓") else if (maskSpec.keep) tr("start NOT erased", "inicio SIN borrar") else ""
                            maskNegative?.let { notes += tr("negative: $it", "negativo: $it") }
                            val judging = direct?.judge == true && maskSpec.keep
                            val sceneCopy = if (judging) File(file.path + ".scene").also { file.copyTo(it, overwrite = true) } else null
                            val pasted = composeWithMask(file, photo, photoMask!!, maskSpec.keep, harmonise = direct?.maskRaw != true)
                            notes += if (pasted) tr("pasted ✓", "pegado ✓") else tr("paste FAILED ($lastComposeError)", "pegado FALLÓ ($lastComposeError)")
                            if (judging && sceneCopy != null) {
                                if (llmUnloaded) notes += tr("size judge skipped (the text model is not loaded: little memory)", "juicio de tamaño omitido (el modelo de texto no está cargado: poca memoria)")
                                else {
                                    var cur = photoMask!!
                                    val what = maskSubject ?: direct?.asText ?: maskSpec.label
                                    for (round in 1..2) {
                                        val verdict = agentOrchestrator.judgeSize(file.absolutePath, what)
                                        if (verdict == null) { notes += tr("size judge: no answer (is vision on?)", "juicio de tamaño: sin respuesta (¿hay visión?)"); break }
                                        if (verdict == "ok") { notes += tr("size judge: ok", "juicio de tamaño: bien"); break }
                                        val factor = if (verdict == "big") 0.75f else 1.3f
                                        cur = cur.placed((cur.scale * factor).coerceIn(0.2f, 1.5f), cur.atX, cur.atY, cur.flip)
                                        notes += tr("size judge: $verdict → scale ${"%.2f".format(java.util.Locale.US, cur.scale)}", "juicio de tamaño: $verdict → escala ${"%.2f".format(java.util.Locale.US, cur.scale)}")
                                        sceneCopy.copyTo(file, overwrite = true)
                                        composeWithMask(file, photo, cur, maskSpec.keep, harmonise = direct?.maskRaw != true)
                                    }
                                    photoMask = cur
                                }
                                sceneCopy.delete()
                            }
                        }
                        if (k == count - 1) maskInit?.delete()   // the start picture serves every variant
                        if (doBlend && photoMask != null && photo != null && maskSpec != null && File(file.path).exists()) {
                            val blended = blendPass(chatId, statusId, header, picLabel, file, photo, photoMask!!, maskSpec, direct, sel, imageModelFile, prompt, steps, seed, upscaleTo,
                                npuEncoder, decoderFile, guarded, realistic, llmNegative, maskNegative, blendStrength, keepSession || (!batch && k < count - 1), k)
                            notes += if (blended) tr("second pass ✓", "segunda pasada ✓") else tr("second pass FAILED (composite kept)", "segunda pasada FALLÓ (se queda el pegado)")
                        }
                        // A wide or tall photo was fitted between blurred bands to be drawn as a square: give the picture back the photo's own shape.
                        if (photo != null) cropToPhotoShape(file, photo)?.let { notes += it }
                        if (photo != null && photoMask != null && maskSpec != null && !maskSpec.keep) PhotoMask.restoreOriginalDetail(file, photo, photoMask!!)?.let { notes += it }
                        val noteLine = notes.filter { it.isNotBlank() }.joinToString(" · ")
                        if (noteLine.isNotEmpty() && k == 0) phases += "🎭 $noteLine"
                        val caption = tr("🎨 $prompt · seed $seed", "🎨 $prompt · semilla $seed").take(1000)
                        // 2048 px goes as a file: Telegram shrinks and recompresses photos.
                        val ok = if (upscaleTo >= 2048) sendTelegramDocument(chatId, file, caption) else sendTelegramPhoto(chatId, file, caption)
                        if (ok) { sent++; lastOutput = LastOutput("image", currentRequest, prompt) }
                        else {
                            failed = true
                            editOrSend(chatId, statusId, tr("⚠️ The picture was generated but could not be sent to Telegram.", "⚠️ La imagen se generó pero no se pudo enviar a Telegram."))
                        }
                    }.onFailure { err ->
                        failed = true
                        editOrSend(chatId, statusId, tr("⚠️ The picture could not be generated: ${err.message}", "⚠️ No se pudo generar la imagen: ${err.message}"))
                    }
                    if (failed) break
                } finally {
                    if (out.exists()) out.delete()
                    if (batch) batchFiles.getOrNull(k)?.delete()
                }
            }
            if (batch) batchFiles.forEach { it.delete() }
            if (keepSession && sent == count) {
                // Image session: nothing is freed or reloaded; the next /img starts straight away.
                if (imageGenerator.coresRestricted()) {
                    phases += tr("⚠️ Android only allowed the slow cores (turn off battery saver and set the LATAS battery to \"Unrestricted\")", "⚠️ Android solo dejó usar los núcleos lentos (quita el ahorro de energía y pon la batería de LATAS «Sin restricciones»)")
                }
                val done = if (count > 1) tr("✅ $count pictures ready.", "✅ $count imágenes listas.") else tr("✅ Picture ready.", "✅ Imagen lista.")
                val idle = if (imageSessionIdleMs >= 5 * 60 * 1000L) "5 min" else "${imageSessionIdleMs / 1000} s"
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}\n" +
                    if (imageSessionLlmKept) tr("🖼 Image model loaded: the next /img starts without reloading it. With any other message (or after $idle) I free it.",
                        "🖼 Modelo de imagen cargado: la siguiente /img sale sin recargarlo. Con otro mensaje (o a los $idle) lo libero.")
                    else tr("🖼 Image model loaded: the next /img starts without reloading. With any other message (or after $idle) I free it and reload the text model.",
                        "🖼 Modelo de imagen cargado: la siguiente /img sale sin recargar. Con otro mensaje (o a los $idle) lo libero y vuelvo a cargar el modelo de texto."))
                return
            }
            if (keepSession) imageSession = false   // a picture failed: close the session below (release + reload)
            imageGenerator.release()
            if (imageGenerator.coresRestricted()) {
                phases += tr("⚠️ Android only allowed the slow cores (turn off battery saver and set the LATAS battery to \"Unrestricted\")", "⚠️ Android solo dejó usar los núcleos lentos (quita el ahorro de energía y pon la batería de LATAS «Sin restricciones»)")
            }
            if (sent == count) {
                val done = if (count > 1) tr("✅ $count pictures ready.", "✅ $count imágenes listas.") else tr("✅ Picture ready.", "✅ Imagen lista.")
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}" + if (!llmUnloaded) "" else tr("\n📥 Reloading the text model…", "\n📥 Recargando el modelo de texto…"))
            }
            if (!llmUnloaded) {
                phases += tr("text model kept loaded", "modelo de texto sin descargar")
                if (sent == count) editOrSend(chatId, statusId, "${if (count > 1) tr("✅ $count pictures ready.", "✅ $count imágenes listas.") else tr("✅ Picture ready.", "✅ Imagen lista.")}\n⏱ ${phases.joinToString(" · ")}")
                return
            }
            val t0 = System.currentTimeMillis()
            val reload = reloadLlm()
            reload.onFailure { err ->
                sendTelegramMessage(
                    chatId,
                    tr("⚠️ I could not reload the text model: ${err.message}\nRestart the server from the app.", "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app.")
                )
            }
            if (sent == count && reload.isSuccess) {
                phases += tr("text model reload ${secs(t0)}", "recarga del modelo de texto ${secs(t0)}")
                val done = if (count > 1) tr("✅ $count pictures ready.", "✅ $count imágenes listas.") else tr("✅ Picture ready.", "✅ Imagen lista.")
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}")
            }
        } catch (t: Throwable) {
            if (keepSession && imageSession) {
                try { endImageSession() } catch (_: Throwable) {}
            } else {
                imageGenerator.release()
                if (llmUnloaded) reloadLlm()
            }
            throw t
        }
    }

    /**
     * `--view` (experimental): draws the kept object again from another side with the image model, starting from the object alone on grey (strong
     * strength, so the pose can change), cuts it out and swaps it in for the photo's object. Null on any failure (the original object is kept).
     */
    private suspend fun viewPass(
        chatId: Long, statusId: Int?, header: String, picLabel: String, photo: File, mask: PhotoMask.Mask, viewWords: String,
        direct: DirectImage?, subjectName: String?, sel: ImageSelection, imageModelFile: File, steps: Int, seed: Long, npuEncoder: File?, decoderFile: File?
    ): PhotoMask.Mask? {
        val dir = maskDir ?: return null
        editOrSend(chatId, statusId, tr("🎭 Drawing the object again (${direct?.viewText})…", "🎭 Dibujando el objeto de nuevo (${direct?.viewText})…"))
        val start = PhotoMask.objectStart(photo, mask, cacheDir) ?: return null
        val out = File(cacheDir, "viewobj_${System.currentTimeMillis()}.png")
        try {
            val what = direct?.asText ?: subjectName ?: tr("the object", "the object")
            val prompt = "$viewWords of $what, full object visible, centered, studio photo, plain neutral grey background"
            val negative = "cropped, cut off, several objects, duplicate, text, watermark, cluttered background, people"
            val r = genPass(chatId, statusId, header, picLabel, sel, imageModelFile, prompt, negative, steps, seed, npuEncoder, decoderFile, start, 0.9f, out, direct)
            val file = r.getOrNull() ?: return null
            val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return null
            val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, PhotoMask.MASK_SIZE, PhotoMask.MASK_SIZE, true)
            val m = kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.centreSubject(dir, scaled) } ?: return null
            return kotlinx.coroutines.withContext(Dispatchers.Default) { PhotoMask.swapObject(photo, mask, scaled, m) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Vista nueva fallida", t)
            return null
        } finally {
            start.delete(); if (out.exists()) out.delete()
        }
    }

    /** One drawing with the loaded image model, from [init] at [strength]; no upscaling, the model stays loaded for the next pass. */
    private suspend fun genPass(
        chatId: Long, statusId: Int?, header: String, picLabel: String, sel: ImageSelection, imageModelFile: File, prompt: String, negative: String?,
        steps: Int, seed: Long, npuEncoder: File?, decoderFile: File?, init: File, strength: Float, out: File, direct: DirectImage?
    ): Result<File> = withProgress(chatId, statusId, header, picLabel, null) {
        if (sel.variant.npu) {
            imageGenerator.generateNpu(
                imageModelFile, sel.libDir, prompt, out, steps, sel.variant.guidance,
                sel.variant.sdVersion, seed = seed, negativePrompt = negative,
                upscaler = null, upscaleTo = 0, refineSteps = 0, refinePasses = 1,
                guarded = false, realistic = false,
                initImage = init, encoder = npuEncoder, initSize = if (sel.variant.sdVersion == 3) sel.variant.size else 512,
                keepFaces = 0f, strength = strength,
                schedule = direct?.schedule?.takeIf { it != 0 } ?: imageSchedule(),
                keepLoaded = true, count = 1, batchOut = null
            )
        } else {
            val size = direct?.size?.let { (it.coerceIn(512, 1024) / 64) * 64 } ?: sel.variant.size
            val cfg = direct?.cfg?.coerceIn(1f, 4f) ?: sel.variant.guidance
            imageGenerator.generate(
                imageModelFile, prompt, out, size = size, steps = steps, decoder = decoderFile,
                guidance = cfg, sampler = sel.variant.sampler, scheduler = sel.variant.scheduler,
                textEncoder = sel.textEncoder, vae = if (decoderFile != null) null else sel.vae,
                gpu = direct?.gpu ?: (sel.variant.gpuByDefault || imageGpu()),
                stepCache = direct?.stepCache ?: sel.variant.stepCache,
                keepLoaded = true,
                seed = seed, negativePrompt = negative, guarded = false, realistic = false,
                libDir = sel.libDir, upscaler = null, upscaleTo = 0,
                initImage = init, strength = strength,
                count = 1, batchOut = null
            )
        }
    }

    /**
     * Second, light pass of `--keep` (also `--blend X`): the pasted composite goes through the image model again at a low strength so that it settles the
     * object into the scene (light, contact, shadow), then part of the original object is put back so its details (plate, lettering) survive.
     * On any failure the composite stays as it is.
     */
    private suspend fun blendPass(
        chatId: Long, statusId: Int?, header: String, picLabel: String, file: File, photo: File, mask: PhotoMask.Mask, spec: PhotoMask.Spec,
        direct: DirectImage?, sel: ImageSelection, imageModelFile: File, prompt: String, steps: Int, seed: Long, upscaleTo: Int,
        npuEncoder: File?, decoderFile: File?, guarded: Boolean, realistic: Boolean, llmNegative: String?, maskNegative: String?,
        strength: Float, keepLoaded: Boolean, k: Int
    ): Boolean {
        var applied = false
        editOrSend(chatId, statusId, tr("🎭 Settling the object into the scene (second pass)…", "🎭 Asentando el objeto en la escena (segunda pasada)…"))
        val out2 = File(cacheDir, "gen_${System.currentTimeMillis()}_${k}b.${file.extension}")
        try {
            val negative = listOfNotNull(if (sel.variant.npu) (direct?.negative ?: llmNegative) else direct?.negative, maskNegative).joinToString(", ").ifBlank { null }
            val r2 = withProgress(chatId, statusId, header, picLabel, null) {
                if (sel.variant.npu) {
                    imageGenerator.generateNpu(
                        imageModelFile, sel.libDir, prompt, out2, steps, sel.variant.guidance,
                        sel.variant.sdVersion, seed = seed, negativePrompt = negative,
                        upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                        refineSteps = 0, refinePasses = 1,
                        guarded = guarded, realistic = realistic,
                        initImage = file, encoder = npuEncoder, initSize = if (sel.variant.sdVersion == 3) sel.variant.size else 512,
                        keepFaces = com.localai.latas.image.FaceKeep.amount(direct?.face ?: -1f, direct?.prompt ?: prompt), strength = strength,
                        schedule = direct?.schedule?.takeIf { it != 0 } ?: imageSchedule(),
                        keepLoaded = keepLoaded, count = 1, batchOut = null
                    )
                } else {
                    val cpuPrompt = if (direct != null || !guarded) prompt
                        else "$prompt, " + if (realistic) RealismGuard.POSITIVE_REALISTIC else RealismGuard.POSITIVE_STYLED
                    val size = direct?.size?.let { (it.coerceIn(512, 1024) / 64) * 64 } ?: sel.variant.size
                    val cfg = direct?.cfg?.coerceIn(1f, 4f) ?: sel.variant.guidance
                    imageGenerator.generate(
                        imageModelFile, cpuPrompt, out2, size = size, steps = steps, decoder = decoderFile,
                        guidance = cfg, sampler = sel.variant.sampler, scheduler = sel.variant.scheduler,
                        textEncoder = sel.textEncoder, vae = if (decoderFile != null) null else sel.vae,
                        gpu = direct?.gpu ?: (sel.variant.gpuByDefault || imageGpu()),
                        stepCache = direct?.stepCache ?: sel.variant.stepCache,
                        keepLoaded = keepLoaded,
                        seed = seed, negativePrompt = negative, guarded = guarded, realistic = realistic,
                        libDir = sel.libDir, upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                        initImage = file, strength = strength,
                        count = 1, batchOut = null
                    )
                }
            }
            r2.onSuccess { f2 ->
                val blended = android.graphics.BitmapFactory.decodeFile(f2.absolutePath)
                val orig = blended?.let { PhotoMask.originalFor(photo, mask, it.width) }
                if (blended != null && orig != null) {
                    // Most of the object comes back from the photo (details), the rest of the picture keeps what the second pass did.
                    val out = PhotoMask.compose(orig, blended, mask, spec.keep, harmonise = false, amount = 0.6f)
                    val jpg = file.extension.equals("jpg", ignoreCase = true)
                    file.outputStream().use { out.compress(if (jpg) android.graphics.Bitmap.CompressFormat.JPEG else android.graphics.Bitmap.CompressFormat.PNG, 95, it) }
                    applied = true
                }
            }.onFailure { err -> Log.w(TAG, "Segunda pasada fallida: ${err.message}") }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Segunda pasada fallida", t)
        } finally {
            if (out2.exists()) out2.delete()
        }
        return applied
    }

    /** Cuts the blurred bands off [file] (a square) when [photo] was wide or tall, so the picture has the photo's shape. */
    private fun cropToPhotoShape(file: File, photo: File): String? {
        return try {
            val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return tr("crop FAILED (cannot read the picture)", "recorte FALLÓ (no se lee la imagen)")
            val r = com.localai.latas.image.ImageGenerator.fittedRect(photo, bmp.width)
                ?: return tr("photo ${com.localai.latas.image.ImageGenerator.photoSize(photo)?.let { "${it.first}x${it.second}" } ?: "?"}: nearly square, no bands", "foto ${com.localai.latas.image.ImageGenerator.photoSize(photo)?.let { "${it.first}x${it.second}" } ?: "?"}: casi cuadrada, sin bandas")
            if (r.width() <= 0 || r.height() <= 0 || r.right > bmp.width || r.bottom > bmp.height) return tr("crop FAILED (bad size)", "recorte FALLÓ (tamaño)")
            val cut = android.graphics.Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
            val jpg = file.extension.equals("jpg", ignoreCase = true)
            file.outputStream().use { cut.compress(if (jpg) android.graphics.Bitmap.CompressFormat.JPEG else android.graphics.Bitmap.CompressFormat.PNG, 95, it) }
            tr("bands cut off → ${cut.width}x${cut.height}", "bandas recortadas → ${cut.width}x${cut.height}")
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo recortar a la forma de la foto", t)
            tr("crop FAILED", "recorte FALLÓ")
        }
    }

    /** Replaces the generated picture [file] by the composition of it with [photo] through [mask] (same file, same format). */
    @Volatile private var lastComposeError: String = ""

    private fun composeWithMask(file: File, photo: File, mask: PhotoMask.Mask, keep: Boolean, harmonise: Boolean = true): Boolean {
        lastComposeError = ""
        return try {
            val gen = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: run { lastComposeError = "cannot read ${file.name}"; return false }
            val orig = PhotoMask.originalFor(photo, mask, gen.width) ?: run { lastComposeError = "cannot read the photo at ${gen.width} px"; return false }
            val out = PhotoMask.compose(orig, gen, mask, keep, harmonise)
            val jpg = file.extension.equals("jpg", ignoreCase = true)
            file.outputStream().use { out.compress(if (jpg) android.graphics.Bitmap.CompressFormat.JPEG else android.graphics.Bitmap.CompressFormat.PNG, 95, it) }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo componer con la máscara", t)
            lastComposeError = (t::class.java.simpleName + ": " + (t.message ?: "")).take(160)
            false
        }
    }

    /** Options of `/videop`: the topic, how many slides and how many seconds each one stays. */
    /** [slides] and [sec] null = the text model decides how many slides / each stays as long as its text takes to read. */
    private data class VideoRequest(val topic: String, val slides: Int?, val sec: Int?, val script: String? = null, val base: Boolean = false) {
        companion object {
            fun parse(args: String, allowEmptyTopic: Boolean = false): VideoRequest? {
                var text = args.trim()
                fun flag(name: String): Int? {
                    val m = Regex("(?i)--$name\\s+(\\d+)").find(text) ?: return null
                    text = text.removeRange(m.range).trim()
                    return m.groupValues[1].toIntOrNull()
                }
                val slides = flag("slides")
                val sec = flag("sec")
                // --base: the photo is also the starting point of every other picture (non-NPU models).
                val base = Regex("(?i)--base\\b").containsMatchIn(text)
                text = text.replace(Regex("(?i)--base\\b"), " ").trim()
                if (text.isBlank() && !allowEmptyTopic) return null
                val script = text.takeIf { com.localai.latas.video.VideoPlanner.hasSlides(it) }
                return VideoRequest(text, slides?.coerceIn(2, 12), sec?.coerceIn(4, 15), script, base)
            }
        }
    }

    /**
     * Video presentation: the text model plans it (title, style, and per slide title, text and picture),
     * the image model draws each picture, each slide is rendered as a frame and the frames are encoded
     * as an MP4 that is sent to the chat.
     */
    private suspend fun handleVideoRequest(chatId: Long, req: VideoRequest, sel: ImageSelection, photo: File? = null) {
        ContentGuard.checkImage(req.topic + "\n" + (req.script ?: ""), hasPhoto = photo != null)?.let { sendTelegramMessage(chatId, ContentGuard.refusal(it)); return }
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                tr("🎬 I do not have the ${sel.variant.label} image model yet.\n", "🎬 Aún no tengo el modelo de imágenes ${sel.variant.label}.\n") +
                    tr("Open the LATAS app → \"Images\" and tap Download (≈ ${sel.variant.approxGb} GB).", "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB).")
            )
            return
        }
        val statusId = sendTelegramMessage(
            chatId,
            if (req.script != null) tr("🎬 Reading your presentation…", "🎬 Leyendo tu presentación…") else tr("🎬 The text model is planning the presentation…", "🎬 El modelo de texto planifica la presentación…")
        )
        val phases = mutableListOf<String>()
        val t0 = System.currentTimeMillis()
        // With a photo: the vision model describes it, the video is about it (or about the topic given, using it as
        // the cover); a ready-made script needs no description.
        var photoTopic = req.topic
        if (photo != null && req.script == null) {
            editOrSend(chatId, statusId, tr("👁️ The model is looking at your photo…", "👁️ El modelo mira tu foto…"))
            val desc = agentOrchestrator.describePhoto(photo.absolutePath)
            if (desc == null && req.topic.isBlank()) {
                editOrSend(chatId, statusId, tr("⚠️ I cannot see the photo (the loaded text model has no vision) and you gave no topic. ", "⚠️ No puedo ver la foto (el modelo de texto cargado no tiene visión) y no diste un tema. ") +
                    tr("Write it in the caption: /videop the topic, or load a model with vision (Qwen3-VL, Qwen3.5, Gemma 4).", "Escríbelo en el pie: /videop el tema, o carga un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4)."))
                return
            }
            photoTopic = when {
                desc == null -> req.topic
                req.topic.isBlank() -> tr("A presentation about what this photo shows: $desc", "Una presentación sobre lo que muestra esta foto: $desc")
                else -> "${req.topic}. La foto adjunta muestra: $desc"
            }
            editOrSend(chatId, statusId, tr("🎬 The text model is planning the presentation…", "🎬 El modelo de texto planifica la presentación…"))
        }
        // Ready-made content (DIAPOSITIVA n / TITULO / TEXTO / IMAGEN) is used as written; otherwise the text model plans it.
        var plan = if (req.script != null) com.localai.latas.video.VideoPlanner.parse(req.script, 20, tr("Presentation", "Presentación"))
            else agentOrchestrator.planPresentation(photoTopic, req.slides)
        if (plan == null) {
            editOrSend(chatId, statusId, tr("⚠️ I could not extract the slides. Try again or with a more specific topic.", "⚠️ No pude sacar las diapositivas. Prueba otra vez o con un tema más concreto."))
            return
        }
        // The fast image models draw faces and hands badly: the planned pictures have none (close-ups of objects are fine).
        // (Images the user wrote in a ready-made script are used as typed; only the negative prompt below applies.)
        if (req.script == null) {
            plan = plan.copy(slides = plan.slides.map { it.copy(image = com.localai.latas.video.VideoPlanner.avoidCloseups(it.image)) })
        }
        // A slide with no IMAGEN: the text model describes its picture from the title and text.
        if (plan.slides.any { it.image.isBlank() }) {
            editOrSend(chatId, statusId, tr("🎬 The text model is writing the missing pictures…", "🎬 El modelo de texto escribe las imágenes que faltan…"))
            plan = plan.copy(slides = plan.slides.map { sl ->
                if (sl.image.isNotBlank()) sl
                else sl.copy(image = com.localai.latas.video.VideoPlanner.avoidCloseups(
                    agentOrchestrator.buildImagePrompt("${sl.title}. ${sl.text}".take(300)).take(200)).ifBlank { sl.title })
            })
        }
        phases += (if (req.script != null) tr("reading", "lectura") else tr("plan", "plan")) + " ${secs(t0)}"
        val n = plan.slides.size
        val outline = plan.slides.mapIndexed { i, sl -> "${i + 1}. ${sl.title}" }.joinToString("\n")
        sendTelegramMessage(chatId, "📝 ${plan.title}\n$outline")

        // Picture prompts: for the NPU models the cleaner keeps them short and free of contradictions, with the
        // deck's style on every one; for the others the tags are used as written plus the style.
        val style = when (sel.variant) {
            com.localai.latas.image.ImageVariant.NPUDS -> ImagePromptStyle.DREAMSHAPER
            com.localai.latas.image.ImageVariant.NPUCY -> ImagePromptStyle.PHOTO
            else -> ImagePromptStyle.SD15
        }
        val noText = "text, letters, words, watermark, logo, caption, ${com.localai.latas.video.VideoPlanner.CLOSEUP_NEGATIVE}"
        val prompts = plan.slides.map { sl ->
            val tags = listOf(sl.image, plan.style).filter { it.isNotBlank() }.joinToString(", ")
            if (sel.variant.npu) {
                val ip = PromptCleaner.clean(tags, "${plan.title} ${sl.title}", style)
                ip.positive to listOf(ip.negative, noText).filter { it.isNotBlank() }.joinToString(", ")
            } else {
                tags to noText
            }
        }

        val eta = when {
            sel.variant.npu -> tr("a few minutes", "unos minutos")
            sel.variant == com.localai.latas.image.ImageVariant.ZIMG || sel.variant == com.localai.latas.image.ImageVariant.DSXL ->
                tr("a long time (several minutes per slide)", "mucho rato (varios minutos por diapositiva)")
            else -> tr("several minutes", "varios minutos")
        }
        // Each slide stays as long as its text takes to read, unless --sec fixes it.
        val durations = plan.slides.map { req.sec ?: com.localai.latas.video.VideoPlanner.autoSeconds(it) }
        val totalSec = durations.sum()
        val header = tr("🎬 «${plan.title}» · $n slides, ${totalSec} s, with ${sel.variant.label} (may take $eta)", "🎬 «${plan.title}» · $n diapositivas, ${totalSec} s, con ${sel.variant.label} (puede tardar $eta)")
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && !agentOrchestrator.llmOnNpu() && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        if (!keepLlm) editOrSend(chatId, statusId, "$header\n" + tr("📤 Freeing the text model's RAM…", "📤 Liberando la RAM del modelo de texto…"))

        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n" + tr("⬇️ Downloading the fast decoder (≈ 10 MB)…", "⬇️ Descargando el decodificador rápido (≈ 10 MB)…"))
            decoderFile = ensureDecoder(sel.variant)
        }
        if (!keepLlm) unloadLlm()
        val frames = mutableListOf<android.graphics.Bitmap>()
        val video = File(cacheDir, "video_${System.currentTimeMillis()}.mp4")
        var failedPics = 0
        try {
            val upscaleTo = if (sel.upscaler != null) 1024 else 0
            // --base on an NPU model: the photo goes through the NPU's VAE encoder (downloaded once, loaded per picture).
            val videoEncoder = if (photo != null && req.base && sel.variant.npu && sel.variant.sdVersion != 3) ensureNpuEncoder(512) else null
            if (photo != null && req.base && sel.variant.npu && videoEncoder == null) {
                phases += if (sel.variant.sdVersion == 3) tr("⚠️ NPU XL cannot start from the photo: the pictures are drawn from scratch", "⚠️ NPU XL no parte de la foto: las imágenes se dibujan desde cero")
                          else tr("⚠️ no NPU encoder: the pictures do not start from the photo", "⚠️ sin codificador del NPU: las imágenes no parten de la foto")
            }
            val baseSeed = System.currentTimeMillis() and 0x7fffffff
            for ((i, sl) in plan.slides.withIndex()) {
                val (prompt, negative) = prompts[i]
                val out = File(cacheDir, "slide_${System.currentTimeMillis()}_$i.png")
                val label = tr("Slide ${i + 1} of $n · ", "Diapositiva ${i + 1} de $n · ")
                var image: android.graphics.Bitmap? = null
                if (photo != null && i == 0) {
                    // The cover is the photo itself: nothing to draw.
                    image = android.graphics.BitmapFactory.decodeFile(photo.absolutePath, android.graphics.BitmapFactory.Options().apply {
                        inSampleSize = 2
                    }) ?: android.graphics.BitmapFactory.decodeFile(photo.absolutePath)
                    frames += com.localai.latas.video.SlideRenderer.render(sl, i, n, image, plan.title)
                    image?.recycle()
                    continue
                }
                try {
                    val result = withProgress(chatId, statusId, header, label, phases.takeIf { i == 0 }) {
                        if (sel.variant.npu) {
                            imageGenerator.generateNpu(
                                sel.file, sel.libDir, prompt, out, sel.variant.steps, sel.variant.guidance,
                                sel.variant.sdVersion, seed = baseSeed + i, negativePrompt = negative,
                                upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                                refineSteps = 0, guarded = false, realistic = false,
                                initImage = photo.takeIf { videoEncoder != null }, encoder = videoEncoder, strength = 0.75f,
                                keepLoaded = i < n - 1
                            )
                        } else {
                            imageGenerator.generate(
                                sel.file, prompt, out, size = sel.variant.size, steps = sel.variant.steps, decoder = decoderFile,
                                guidance = sel.variant.guidance, sampler = sel.variant.sampler, scheduler = sel.variant.scheduler,
                                textEncoder = sel.textEncoder, vae = if (decoderFile != null) null else sel.vae,
                                gpu = sel.variant.gpuByDefault || imageGpu(), stepCache = sel.variant.stepCache,
                                keepLoaded = i < n - 1,
                                seed = baseSeed + i, negativePrompt = negative, guarded = false, realistic = false,
                                libDir = sel.libDir, upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                                initImage = photo.takeIf { req.base }, strength = 0.75f
                            )
                        }
                    }
                    result.onSuccess { file -> image = android.graphics.BitmapFactory.decodeFile(file.absolutePath) }
                        .onFailure { err -> Log.w(TAG, "Diapositiva ${i + 1}: ${err.message}") }
                } finally {
                    if (out.exists()) out.delete()
                }
                if (image == null) failedPics++
                frames += com.localai.latas.video.SlideRenderer.render(sl, i, n, image, plan.title)
                image?.recycle()
            }
            imageGenerator.release()
            editOrSend(chatId, statusId, "$header\n" + tr("🎞️ Assembling the video…", "🎞️ Montando el vídeo…"))
            val te = System.currentTimeMillis()
            com.localai.latas.video.VideoEncoder.encode(frames, durations, video)
            phases += tr("video ${secs(te)}", "vídeo ${secs(te)}")
            val duration = totalSec
            val caption = tr("🎬 ${plan.title} · $n slides · ${duration} s", "🎬 ${plan.title} · $n diapositivas · ${duration} s").take(1000)
            val ok = sendTelegramVideo(chatId, video, caption, duration)
            if (ok) lastOutput = LastOutput("video", currentRequest, caption)
            if (failedPics > 0) phases += tr("⚠️ $failedPics pictures failed (those slides carry only text)", "⚠️ $failedPics imágenes fallaron (esas diapositivas llevan solo texto)")
            editOrSend(
                chatId, statusId,
                (if (ok) tr("✅ Video ready.", "✅ Vídeo listo.") else tr("⚠️ The video was created but could not be sent to Telegram.", "⚠️ El vídeo se creó pero no se pudo enviar a Telegram.")) +
                    "\n⏱ ${phases.joinToString(" · ")}" + if (keepLlm) "" else tr("\n📥 Reloading the text model…", "\n📥 Recargando el modelo de texto…")
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Vídeo falló", t)
            imageGenerator.release()
            sendTelegramMessage(chatId, tr("⚠️ The video could not be created: ${t.javaClass.simpleName}: ${t.message}", "⚠️ No se pudo crear el vídeo: ${t.javaClass.simpleName}: ${t.message}"))
        } finally {
            frames.forEach { it.recycle() }
            if (video.exists()) video.delete()
        }
        if (!keepLlm) {
            reloadLlm().onFailure { err ->
                sendTelegramMessage(chatId, tr("⚠️ I could not reload the text model: ${err.message}\nRestart the server from the app.", "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app."))
            }
        }
    }

    /** Options of `/video`: the idea, seconds, pictures per second and how much each picture may change from the previous one. */
    private data class ClipRequest(val description: String, val sec: Int, val fps: Int, val strength: Float) {
        companion object {
            fun parse(args: String, allowEmpty: Boolean = false): ClipRequest? {
                var text = args.trim()
                fun num(name: String): Double? {
                    val m = Regex("(?i)--$name\\s+(\\d*[.,]?\\d+)").find(text) ?: return null
                    text = text.removeRange(m.range).trim()
                    return m.groupValues[1].replace(',', '.').toDoubleOrNull()
                }
                val sec = num("sec")?.toInt()?.coerceIn(2, 10) ?: 4
                val fps = num("fps")?.toInt()?.coerceIn(1, 4) ?: 2
                val strength = num("strength")?.toFloat()?.coerceIn(0.2f, 0.9f) ?: 0.55f
                if (text.isBlank() && !allowEmpty) return null
                return ClipRequest(text, sec, fps, strength)
            }
        }
    }

    /**
     * Normal video: the text model plans a sequence of pictures with small changes between them, the image model draws the
     * first (or the photo is the first) and each next one from the previous one (image to image, same seed), and the pictures
     * are cross-faded into a clip played at 10 frames per second. Few real pictures per second (1-4): it moves like a stop-motion.
     */
    private suspend fun handleClipRequest(chatId: Long, req: ClipRequest, sel: ImageSelection, photo: File? = null) {
        ContentGuard.checkImage(req.description, hasPhoto = photo != null)?.let { sendTelegramMessage(chatId, ContentGuard.refusal(it)); return }
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                tr("🎞️ I do not have the ${sel.variant.label} image model yet.\n", "🎞️ Aún no tengo el modelo de imágenes ${sel.variant.label}.\n") +
                    tr("Open the LATAS app → \"Images\" and tap Download (≈ ${sel.variant.approxGb} GB).", "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB).")
            )
            return
        }
        val count = (req.sec * req.fps).coerceIn(3, 40)
        val statusId = sendTelegramMessage(chatId, tr("🎞️ The text model is planning the video ($count pictures)…", "🎞️ El modelo de texto planifica el vídeo ($count imágenes)…"))
        val phases = mutableListOf<String>()
        val t0 = System.currentTimeMillis()
        var topic = req.description
        if (photo != null) {
            editOrSend(chatId, statusId, tr("👁️ The model is looking at your photo…", "👁️ El modelo mira tu foto…"))
            val desc = agentOrchestrator.describePhoto(photo.absolutePath)
            if (desc == null && topic.isBlank()) {
                editOrSend(chatId, statusId, tr("⚠️ I cannot see the photo (the loaded text model has no vision) and you did not say what should happen. ", "⚠️ No puedo ver la foto (el modelo de texto cargado no tiene visión) y no dijiste qué debe pasar. ") +
                    tr("Write it in the caption: /video the person waves, or load a model with vision (Qwen3-VL, Qwen3.5, Gemma 4).", "Escríbelo en el pie: /video la persona saluda, o carga un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4)."))
                return
            }
            topic = when {
                desc == null -> topic
                topic.isBlank() -> tr("A short video that animates this scene with gentle movements: $desc", "Un vídeo corto que anima esta escena con movimientos suaves: $desc")
                else -> tr("$topic. The starting scene is: $desc", "$topic. La escena de partida es: $desc")
            }
            editOrSend(chatId, statusId, tr("🎞️ The text model is planning the video ($count pictures)…", "🎞️ El modelo de texto planifica el vídeo ($count imágenes)…"))
        }
        val planned = agentOrchestrator.planClip(topic, count)
        if (planned == null) {
            editOrSend(chatId, statusId, tr("⚠️ The text model could not plan the video. Try again or with a more specific idea.", "⚠️ El modelo de texto no pudo planificar el vídeo. Prueba otra vez o con una idea más concreta."))
            return
        }
        val (style, rawFrames) = planned
        phases += tr("plan ${secs(t0)}", "plan ${secs(t0)}")
        // Faces and hands drawn close up come out badly in the fast models: their tags are dropped (see VideoPlanner.avoidCloseups).
        var last = topic
        val tags = rawFrames.map { f ->
            val t = com.localai.latas.video.VideoPlanner.avoidCloseups(f).ifBlank { last }
            last = t
            t
        }
        val n = tags.size
        val promptStyle = when (sel.variant) {
            com.localai.latas.image.ImageVariant.NPUDS -> ImagePromptStyle.DREAMSHAPER
            com.localai.latas.image.ImageVariant.NPUCY -> ImagePromptStyle.PHOTO
            else -> ImagePromptStyle.SD15
        }
        val noText = "text, letters, words, watermark, logo, caption, ${com.localai.latas.video.VideoPlanner.CLOSEUP_NEGATIVE}"
        val prompts = tags.map { t ->
            val all = listOf(t, style).filter { it.isNotBlank() }.joinToString(", ")
            if (sel.variant.npu) {
                val ip = PromptCleaner.clean(all, topic, promptStyle)
                ip.positive to listOf(ip.negative, noText).filter { it.isNotBlank() }.joinToString(", ")
            } else all to noText
        }
        val eta = when {
            sel.variant.npu -> tr("a few minutes", "unos minutos")
            else -> tr("a long time (several minutes per picture on the CPU: better an NPU model)", "mucho rato (varios minutos por imagen en CPU: mejor un modelo NPU)")
        }
        val header = tr("🎞️ Video of $n pictures at ${req.fps} per second with ${sel.variant.label} (may take $eta)", "🎞️ Vídeo de $n imágenes a ${req.fps} por segundo con ${sel.variant.label} (puede tardar $eta)")
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && !agentOrchestrator.llmOnNpu() && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        if (!keepLlm) editOrSend(chatId, statusId, "$header\n" + tr("📤 Freeing the text model's RAM…", "📤 Liberando la RAM del modelo de texto…"))
        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n" + tr("⬇️ Downloading the fast decoder (≈ 10 MB)…", "⬇️ Descargando el decodificador rápido (≈ 10 MB)…"))
            decoderFile = ensureDecoder(sel.variant)
        }
        if (!keepLlm) unloadLlm()

        val size = sel.variant.size   // 512 for SD 1.x NPU models, 768 for NPU XL and the SDXL ones
        val frames = mutableListOf<android.graphics.Bitmap>()
        val video = File(cacheDir, "clip_${System.currentTimeMillis()}.mp4")
        val files = mutableListOf<File>()
        var failed = 0
        try {
            // Each picture starts from the previous one; on the NPU that needs the VAE encoder (a small download).
            val npuEncoder = if (sel.variant.npu && sel.variant.sdVersion != 3) ensureNpuEncoder(512) else null
            val chain = !sel.variant.npu || npuEncoder != null
            if (!chain) phases += if (sel.variant.sdVersion == 3) tr("⚠️ NPU XL cannot start from the previous picture: the pictures do not build on each other and the video will be less smooth", "⚠️ NPU XL no parte de la imagen anterior: las imágenes no parten unas de otras y el vídeo será menos fluido")
                                  else tr("⚠️ no NPU encoder: the pictures do not build on each other and the video will be less smooth", "⚠️ sin codificador del NPU: las imágenes no parten unas de otras y el vídeo será menos fluido")
            val seed = System.currentTimeMillis() and 0x7fffffff
            var prev: File? = null
            for (k in 0 until n) {
                val out = File(cacheDir, "clip_${System.currentTimeMillis()}_$k.png")
                files += out
                var ok = false
                if (k == 0 && photo != null) {
                    // The photo is the first picture: cut to a square at the model's size.
                    val sq = com.localai.latas.image.ImageGenerator.loadSquare(photo, size)
                    if (sq != null) {
                        out.outputStream().use { sq.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        sq.recycle()
                        ok = true
                    }
                } else {
                    val (prompt, negative) = prompts[k]
                    val label = tr("Picture ${k + 1} of $n · ", "Imagen ${k + 1} de $n · ")
                    val result = withProgress(chatId, statusId, header, label, phases.takeIf { k == 0 }) {
                        if (sel.variant.npu) {
                            imageGenerator.generateNpu(
                                sel.file, sel.libDir, prompt, out, sel.variant.steps, sel.variant.guidance,
                                sel.variant.sdVersion, seed = seed, negativePrompt = negative,
                                upscaler = null, upscaleTo = 0, refineSteps = 0, guarded = false, realistic = false,
                                initImage = prev.takeIf { chain && k > 0 }, encoder = npuEncoder, strength = req.strength,
                                keepLoaded = k < n - 1
                            )
                        } else {
                            imageGenerator.generate(
                                sel.file, prompt, out, size = size, steps = sel.variant.steps, decoder = decoderFile,
                                guidance = sel.variant.guidance, sampler = sel.variant.sampler, scheduler = sel.variant.scheduler,
                                textEncoder = sel.textEncoder, vae = if (decoderFile != null) null else sel.vae,
                                gpu = sel.variant.gpuByDefault || imageGpu(), stepCache = sel.variant.stepCache,
                                keepLoaded = k < n - 1,
                                seed = seed, negativePrompt = negative, guarded = false, realistic = false,
                                libDir = sel.libDir, upscaler = null, upscaleTo = 0,
                                initImage = prev.takeIf { k > 0 }, strength = req.strength
                            )
                        }
                    }
                    result.onSuccess { ok = true }.onFailure { err -> Log.w(TAG, "Imagen ${k + 1}: ${err.message}") }
                }
                val bmp = if (ok) android.graphics.BitmapFactory.decodeFile(out.absolutePath) else null
                if (bmp != null) {
                    frames += bmp
                    prev = out
                } else {
                    failed++
                    // Repeat the previous picture so the clip keeps its length; the first one must exist.
                    if (frames.isEmpty()) throw IllegalStateException(tr("the first picture could not be drawn", "no se pudo dibujar la primera imagen"))
                    frames += frames.last().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                }
            }
            imageGenerator.release()
            editOrSend(chatId, statusId, "$header\n" + tr("🎞️ Assembling the video…", "🎞️ Montando el vídeo…"))
            val te = System.currentTimeMillis()
            com.localai.latas.video.VideoEncoder.encodeClip(frames, req.fps, video)
            phases += tr("video ${secs(te)}", "vídeo ${secs(te)}")
            val duration = maxOf(1, Math.round(n.toDouble() / req.fps).toInt())
            val caption = tr("🎞️ ${req.description.ifBlank { "video" }} · $n pictures · $duration s", "🎞️ ${req.description.ifBlank { "vídeo" }} · $n imágenes · $duration s").take(1000)
            val sent = sendTelegramVideo(chatId, video, caption, duration, frames[0].width and 1.inv(), frames[0].height and 1.inv())
            if (sent) lastOutput = LastOutput("video", currentRequest, caption)
            if (failed > 0) phases += tr("⚠️ $failed pictures failed (the previous one was repeated)", "⚠️ $failed imágenes fallaron (se repitió la anterior)")
            editOrSend(
                chatId, statusId,
                (if (sent) tr("✅ Video ready.", "✅ Vídeo listo.") else tr("⚠️ The video was created but could not be sent to Telegram.", "⚠️ El vídeo se creó pero no se pudo enviar a Telegram.")) +
                    "\n⏱ ${phases.joinToString(" · ")}" + if (keepLlm) "" else tr("\n📥 Reloading the text model…", "\n📥 Recargando el modelo de texto…")
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Vídeo falló", t)
            imageGenerator.release()
            sendTelegramMessage(chatId, tr("⚠️ The video could not be created: ${t.javaClass.simpleName}: ${t.message}", "⚠️ No se pudo crear el vídeo: ${t.javaClass.simpleName}: ${t.message}"))
        } finally {
            frames.forEach { it.recycle() }
            files.forEach { if (it.exists()) it.delete() }
            if (video.exists()) video.delete()
        }
        if (!keepLlm) {
            reloadLlm().onFailure { err ->
                sendTelegramMessage(chatId, tr("⚠️ I could not reload the text model: ${err.message}\nRestart the server from the app.", "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app."))
            }
        }
    }


    /** Free RAM in MiB (MemAvailable), or 0 if it cannot be read. */
    private fun freeRamMib(): Long = try {
        File("/proc/meminfo").useLines { lines ->
            lines.firstOrNull { it.startsWith("MemAvailable:") }
                ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.div(1024) ?: 0L
        }
    } catch (_: Exception) {
        0L
    }

    /** Automatic web search: keywords first; for other questions the text model decides. */
    private suspend fun wantsWeb(sessionId: String, text: String): Boolean = if (!online()) false else when (WebIntent.needsWeb(text)) {
        WebIntent.Need.YES -> true
        WebIntent.Need.NO -> false
        // A question the user's own documents answer does not go to the internet.
        WebIntent.Need.MAYBE -> !agentOrchestrator.documentsCover(text) && agentOrchestrator.needsWebSearch(sessionId, text)
    }

    /**
     * Web search: DuckDuckGo (or Wikipedia), the first pages read, and the local model answers citing
     * them. With [fallbackToChat] (automatic search) no results means a normal answer instead of an error.
     */
    private suspend fun handleWebRequest(
        chatId: Long,
        sessionId: String,
        query: String,
        fallbackToChat: Boolean = false,
        existingStatusId: Int? = null
    ) {
        // /web and the automatic search: a search for sexual content involving minors does not go out (always, filters on or off).
        ContentGuard.checkChat(query)?.let { sendTelegramMessage(chatId, ContentGuard.refusal(it)); return }
        if (!online()) {
            // No connection: do not wait for timeouts. An explicit search says so; an automatic one never gets here (see wantsWeb).
            val msg = tr("📴 There is no internet connection on this phone, so I cannot search the web. Try again when it is back.", "📴 Este teléfono no tiene conexión a internet, así que no puedo buscar en la web. Inténtalo de nuevo cuando vuelva.")
            if (existingStatusId != null) editOrSend(chatId, existingStatusId, msg) else sendTelegramMessage(chatId, msg)
            return
        }
        val searching = tr("🔎 Searching the internet: «${query.take(120)}»…", "🔎 Buscando en internet: «${query.take(120)}»…")
        val statusId = if (existingStatusId != null) existingStatusId.also { editOrSend(chatId, it, searching) }
            else sendTelegramMessage(chatId, searching)
        val sources = kotlinx.coroutines.withContext(Dispatchers.IO) { webSearch.search(query.take(300)) }
        if (sources.isEmpty()) {
            if (fallbackToChat) {
                editOrSend(chatId, statusId, tr("🧠 No results on the internet; I will answer with what I know…", "🧠 Sin resultados en internet; respondo con lo que sé…"))
                // The search failed: answer, but keep this turn out of the memory and the summaries.
                val reply = agentOrchestrator.processUserPrompt(sessionId, query, remember = false, useDocs = false)
                deliverReply(chatId, statusId, reply + speedFooter())
            } else {
                editOrSend(chatId, statusId, tr("⚠️ The search returned no results (no connection?). Try other words.", "⚠️ La búsqueda no devolvió resultados (¿sin conexión?). Prueba con otras palabras."))
            }
            return
        }
        editOrSend(chatId, statusId, tr("🧠 Read ${sources.size} sources; the model is writing the answer…", "🧠 Leídas ${sources.size} fuentes; el modelo escribe la respuesta…"))
        val reply = agentOrchestrator.answerWithSources(sessionId, query, sources)
        val links = sources.mapIndexed { i, s -> "[${i + 1}] ${s.title.take(80)}\n${s.url}" }.joinToString("\n")
        deliverReply(chatId, statusId, "$reply\n\n🔗 Fuentes:\n$links" + speedFooter())
    }

    private fun secs(t0: Long) = "${(System.currentTimeMillis() - t0 + 500) / 1000} s"

    /**
     * Runs [block] (one picture) while showing in the status message what the image engine is
     * doing: loading the model, step i/N with seconds per step and time left, decoding, upscaling.
     * With [phases], the time of each stage is added to it.
     */
    private suspend fun <T> withProgress(
        chatId: Long,
        statusId: Int?,
        header: String,
        picLabel: String,
        phases: MutableList<String>?,
        /** More than 1: the engine draws that many pictures in one call and the label follows the picture it is on. */
        batchTotal: Int = 0,
        block: suspend () -> T
    ): T = kotlinx.coroutines.coroutineScope {
        val start = System.currentTimeMillis()
        val stageStart = LongArray(5) { 0L }
        var lastSteps = 0
        var lastSps = 0f
        var where = ""
        val poller = launch(Dispatchers.IO) {
            var lastText = ""
            var lastEdit = 0L
            while (isActive) {
                val p = imageGenerator.progress()
                val now = System.currentTimeMillis()
                if (p != null && p.stage in 1..4 && stageStart[p.stage] == 0L) stageStart[p.stage] = now
                if (p != null && p.stage == com.localai.latas.image.ImageProgress.SAMPLING) {
                    lastSteps = p.steps
                    if (p.secPerStep > 0f) lastSps = p.secPerStep
                }
                if (p != null && p.info.isNotBlank()) where = p.info
                val line = when (p?.stage) {
                    com.localai.latas.image.ImageProgress.LOADING ->
                        tr("📥 Loading the image model and encoding the prompt… ${(now - start) / 1000} s", "📥 Cargando el modelo de imagen y codificando el prompt… ${(now - start) / 1000} s")
                    com.localai.latas.image.ImageProgress.SAMPLING -> {
                        val left = if (p.secPerStep > 0f) tr(" · ~${((p.steps - p.step) * p.secPerStep).toInt()} s left", " · quedan ~${((p.steps - p.step) * p.secPerStep).toInt()} s") else ""
                        val sps = if (p.secPerStep > 0f) String.format(java.util.Locale.US, tr(" · %.1f s/step", " · %.1f s/paso"), p.secPerStep) else ""
                        // Before the first step ends there is no s/step yet: show how long it has been going.
                        val running = if (p.secPerStep <= 0f && stageStart[p.stage] > 0L) tr(" · ${(now - stageStart[p.stage]) / 1000} s in this step", " · ${(now - stageStart[p.stage]) / 1000} s en este paso") else ""
                        tr("🎨 Step ${p.step}/${p.steps}$sps$left$running", "🎨 Paso ${p.step}/${p.steps}$sps$left$running")
                    }
                    com.localai.latas.image.ImageProgress.ENCODING -> tr("✍️ Encoding the prompt (the image model is already loaded)…", "✍️ Codificando el prompt (el modelo de imagen ya está cargado)…")
                    com.localai.latas.image.ImageProgress.DECODING -> tr("🖼️ Decoding the picture…", "🖼️ Decodificando la imagen…")
                    com.localai.latas.image.ImageProgress.UPSCALING -> tr("🔍 Upscaling with Real-ESRGAN (NPU)…", "🔍 Ampliando con Real-ESRGAN (NPU)…")
                    else -> ""
                }
                // One update every 30 s is enough (and the summary at the end); the first one as soon as
                // the device is known, so it is visible at once where the picture runs.
                val first = lastEdit == 0L && where.isNotBlank()
                if (line.isNotEmpty() && line != lastText && (first || now - lastEdit >= 30_000)) {
                    val device = if (where.isNotBlank()) "\n🖥️ $where" else ""
                    val label = if (batchTotal > 1 && p != null) tr("Picture ${p.batchIndex + 1} of $batchTotal · ", "Imagen ${p.batchIndex + 1} de $batchTotal · ") else picLabel
                    editOrSend(chatId, statusId, "$header$device\n$label$line")
                    lastText = line
                    lastEdit = now
                }
                delay(1000)
            }
        }
        try {
            block()
        } finally {
            poller.cancel()
            if (phases != null) {
                if (where.isNotBlank()) phases += tr("on $where", "en $where")
                val end = System.currentTimeMillis()
                // Each stage lasts until the next one seen (or the end).
                val order = (1..4).filter { stageStart[it] > 0L }
                for ((i, st) in order.withIndex()) {
                    val until = order.getOrNull(i + 1)?.let { stageStart[it] } ?: end
                    val dur = "${(until - stageStart[st] + 500) / 1000} s"
                    phases += when (st) {
                        com.localai.latas.image.ImageProgress.LOADING -> tr("image model load $dur", "carga del modelo de imagen $dur")
                        com.localai.latas.image.ImageProgress.SAMPLING ->
                            tr("$lastSteps steps $dur", "$lastSteps pasos $dur") + if (lastSps > 0f) String.format(java.util.Locale.US, tr(" (%.1f s/step)", " (%.1f s/paso)"), lastSps) else ""
                        com.localai.latas.image.ImageProgress.DECODING -> tr("decoding $dur", "decodificación $dur")
                        else -> tr("upscaling $dur", "ampliación $dur")
                    }
                }
            }
        }
    }




    /** "\n\n⏱ …" with the speed of the last answer when the setting is on, otherwise "". */
    private fun speedFooter(): String {
        if (!showSpeed()) return ""
        val line = agentOrchestrator.speedLine()
        return if (line.isBlank()) "" else "\n\n$line"
    }

    /** /docs question, or a message that starts with "docs:": the answer comes only from the offline documents. */
    private suspend fun handleDocs(chatId: Long, sessionId: String, question: String) {
        if (question.isEmpty()) {
            sendTelegramMessage(chatId, tr("📚 Write your question after the command, and the answer comes only from your documents, for example:\n/docs how often is the pressure valve checked?\nor: docs: how often is the pressure valve checked?", "📚 Escribe tu pregunta tras el comando y la respuesta saldrá solo de tus documentos, por ejemplo:\n/docs ¿cada cuánto se revisa la válvula de presión?\no: docs: ¿cada cuánto se revisa la válvula de presión?"))
            return
        }
        val statusMsgId = sendTelegramMessage(chatId, tr("📚 Searching your documents...", "📚 Buscando en tus documentos..."))
        val reply = agentOrchestrator.processDocsPrompt(sessionId, question)
        deliverReply(chatId, statusMsgId, reply + agentOrchestrator.sourcesFooter(reply) + speedFooter())
    }

    /** /source 345: sends the page of the document where piece 345 (from the end of an answer) is, with the passage as caption. */
    private suspend fun handleSource(chatId: Long, arg: String) {
        val id = arg.filter { it.isDigit() }.toLongOrNull()
        val store = agentOrchestrator.knowledge()
        if (id == null || store == null) {
            sendTelegramMessage(chatId, tr("Use /source and the piece number shown under an answer, e.g. /source 345.", "Usa /source y el número de fragmento que sale bajo una respuesta, p. ej. /source 345."))
            return
        }
        val found = store.chunk(id)
        if (found == null) {
            sendTelegramMessage(chatId, tr("That piece no longer exists (the document was removed or added again).", "Ese fragmento ya no existe (se quitó el documento o se añadió de nuevo)."))
            return
        }
        val (chunk, doc) = found
        val caption = "${doc.name} · ${tr("p.", "pág.")}${chunk.page}\n\n" + chunk.text.take(900)
        val original = store.fileOf(doc.id)
        val image = original?.takeIf { it.extension == "pdf" }?.let {
            kotlinx.coroutines.withContext(Dispatchers.IO) { com.localai.latas.knowledge.PageRenderer.renderToFile(it, chunk.page, File(cacheDir, "source_${doc.id}_${chunk.page}.jpg"), 1400) }
        }
        if (image != null) {
            try {
                if (!transport.sendPhoto(chatId, image, caption.take(1000))) sendTelegramMessage(chatId, caption)
            } finally { image.delete() }
        } else {
            sendTelegramMessage(chatId, caption)
        }
    }

    private fun deliverReply(chatId: Long, placeholderMsgId: Int?, fullText: String) {
        lastOutput = LastOutput("text", currentRequest, fullText)
        val cleanText = fullText.ifBlank { tr("(No answer)", "(Sin respuesta)") }
        // A long answer goes in several messages (Telegram allows ~4096 characters each), cut at paragraph or sentence ends.
        splitForTelegram(cleanText).forEachIndexed { idx, chunk ->
            if (idx == 0 && placeholderMsgId != null) {
                if (!editTelegramMessage(chatId, placeholderMsgId, chunk)) sendOneMessage(chatId, chunk)
            } else {
                sendOneMessage(chatId, chunk)
            }
        }
    }

    private fun editOrSend(chatId: Long, messageId: Int?, text: String) {
        if (messageId == null || !editTelegramMessage(chatId, messageId, text)) {
            sendTelegramMessage(chatId, text)
        }
    }

    /** Sends Telegram-HTML text (used for the collapsible help). */
    /** Splits [html] into messages under Telegram's 4096-character limit, only between blockquote groups. */
    private fun splitHtml(html: String, max: Int): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (part in html.split(Regex("(?<=</blockquote>)\\n\\n")).map { "$it\n\n" }) {
            if (cur.isNotEmpty() && cur.length + part.length > max) { out += cur.toString().trim(); cur.clear() }
            cur.append(part)
        }
        if (cur.isNotBlank()) out += cur.toString().trim()
        return out
    }



    /**
     * Cuts [text] into parts of at most [max] characters for Telegram (its limit is 4096 per message), preferably at a blank line,
     * then at a line end, a sentence end or a space in the last quarter of the part, never in the middle of an emoji.
     */
    private fun splitForTelegram(text: String, max: Int = 4000): List<String> {
        if (text.length <= max) return listOf(text)
        val parts = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            val window = rest.substring(0, max)
            val from = max * 3 / 4
            var cut = -1
            for (sep in listOf("\n\n", "\n", ". ", "? ", "! ", " ")) {
                val k = window.lastIndexOf(sep)
                if (k >= from) { cut = k + sep.length; break }
            }
            if (cut <= 0) cut = max
            if (cut < rest.length && Character.isHighSurrogate(rest[cut - 1])) cut -= 1
            parts += rest.substring(0, cut).trimEnd()
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }




    // The chat itself (Telegram or the app's chat screen) is behind [transport]; these keep the names the handlers use.
    /** Sends [text] (split into several messages when it is longer than the chat allows); returns the id of the first one. */
    private fun sendTelegramMessage(chatId: Long, text: String): Int? {
        var first: Int? = null
        splitForTelegram(text, transport.maxMessageChars).forEachIndexed { i, part ->
            val id = transport.sendText(chatId, part)
            if (i == 0) first = id
        }
        return first
    }
    private fun sendOneMessage(chatId: Long, text: String): Int? = transport.sendText(chatId, text)
    private fun editTelegramMessage(chatId: Long, messageId: Int, text: String): Boolean = transport.editText(chatId, messageId, text)
    private fun sendTelegramHtml(chatId: Long, html: String) = transport.sendHtml(chatId, html)
    private fun sendTelegramPhoto(chatId: Long, file: File, caption: String): Boolean = transport.sendPhoto(chatId, file, caption)
    private fun sendTelegramDocument(chatId: Long, file: File, caption: String): Boolean = transport.sendDocument(chatId, file, caption)
    private fun sendTelegramVideo(
        chatId: Long, file: File, caption: String, durationSec: Int,
        width: Int = com.localai.latas.video.SlideRenderer.WIDTH, height: Int = com.localai.latas.video.SlideRenderer.HEIGHT
    ): Boolean = transport.sendVideo(chatId, file, caption, durationSec, width, height)
    private fun downloadTelegramFile(fileId: String, localName: String): File? = transport.downloadFile(fileId, localName)

    fun stop() {
        pollingJob?.cancel()
        workerJob?.cancel()
        // An open image session holds the image model (the service unloads the text model itself when it stops).
        if (imageSession) { imageSession = false; kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { imageGenerator.release() } }
    }
}
