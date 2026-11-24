// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import android.util.Log
import com.localai.latas.image.ImageGenerator
import com.localai.latas.image.ImageSelection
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
    private val botToken: String,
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
    /** Downloads the image model's tiny decoder now if missing; returns its file, or null if that failed. */
    private val ensureDecoder: suspend (com.localai.latas.image.ImageVariant) -> File? = { null },
    private val ensureNpuEncoder: suspend () -> File? = { null },
    /** "Dibujar en la GPU" in the app (separate from the text model's GPU). */
    private val imageGpu: () -> Boolean = { false },
    /** True while one of the app's downloads is running (it takes CPU and disk from the text model). */
    private val downloadsActive: () -> Boolean = { false },
    /** Tells the text model how many cores it may use (see LlamaApiClient.setCpuBusy). */
    private val setCpuBusy: (Boolean) -> Unit = {},
    private val unloadLlm: () -> Unit,
    private val reloadLlm: suspend () -> Result<String>
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private var pollingJob: Job? = null
    private val webSearch = WebSearch(client)

    private companion object {
        const val TAG = "LATAS_BOT"
        /** Free RAM needed to draw with an NPU model while the text model stays loaded: ≈ 1.5 GB for the model plus ~2 GB for Android. */
        const val KEEP_LLM_MIN_FREE_MIB = 3600L
        /** How long the image model stays loaded after a direct /img waiting for the next one. */
        const val IMAGE_SESSION_IDLE_MS = 5 * 60 * 1000L
    }

    /**
     * "Image session": after a direct /img with a CPU/GPU model the image model stays loaded and the text model stays
     * unloaded, so the next /img skips both reloads. Any other message (it needs the text model), five idle minutes,
     * a failure or stopping the bot end it: the image model is freed and the text model is loaded again.
     * Only touched from the single worker coroutine.
     */
    private var imageSession = false

    private suspend fun endImageSession() {
        if (!imageSession) return
        imageSession = false
        imageGenerator.release()
        reloadLlm().onFailure { err ->
            sendTelegramMessage(allowedChatId, "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app.")
        }
    }

    /** A text message or photo caption that is a direct `/img` (not `/imagen`): the only thing that can run with the text model unloaded. */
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
                    val r = kotlinx.coroutines.withTimeoutOrNull(IMAGE_SESSION_IDLE_MS) { queue.receiveCatching() }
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
            registerCommandMenu()
            var offset = 0L
            var loggedOk = false
            Log.i(TAG, "Polling de Telegram iniciado (chat permitido: $allowedChatId)")
            while (isActive) {
                try {
                    val url = "https://api.telegram.org/bot$botToken/getUpdates?offset=$offset&timeout=25"
                    val request = Request.Builder().url(url).build()

                    var failed = false
                    client.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string() ?: ""
                            val json = JSONObject(body)
                            if (json.optBoolean("ok", false)) {
                                val results = json.getJSONArray("result")
                                if (!loggedOk) {
                                    loggedOk = true
                                    Log.i(TAG, "Conexión con Telegram correcta (getUpdates OK)")
                                }
                                for (i in 0 until results.length()) {
                                    val update = results.getJSONObject(i)
                                    offset = update.getLong("update_id") + 1
                                    queue.trySend(update)
                                }
                            }
                        } else {
                            // 401 = bad token, 409 = another client is polling the same bot.
                            Log.e(TAG, "getUpdates devolvió HTTP ${response.code}: ${response.body?.string()?.take(200)}")
                            failed = true
                        }
                    }
                    if (failed) delay(5000)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Fallo de red al consultar Telegram: ${e.message}")
                    delay(3000)
                }
            }
        }
    }

    /** Tells the owner that something broke instead of leaving the chat silent. */
    private fun reportError(update: JSONObject, t: Throwable) {
        try {
            val chatId = update.optJSONObject("message")?.optJSONObject("chat")?.optLong("id") ?: return
            if (chatId == allowedChatId) {
                sendTelegramMessage(chatId, "⚠️ Error interno: ${t.javaClass.simpleName}: ${t.message}")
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
                val statusMsgId = sendTelegramMessage(chatId, "👁️ Descargando y analizando imagen...")
                val photoArray = message.getJSONArray("photo")
                val fileId = photoArray.getJSONObject(photoArray.length() - 1).getString("file_id")
                val caption = message.optString("caption", "Describe y analiza esta imagen en detalle.")

                val imgFile = downloadTelegramFile(fileId, "img_${System.currentTimeMillis()}.jpg")
                if (imgFile == null) {
                    deliverReply(chatId, statusMsgId, "⚠️ No se pudo descargar la imagen desde Telegram.")
                    return
                }

                // A photo with /img, /imagen, /video or /videop in its caption is the starting point of a picture or a video.
                val cmd = Regex("^/(img|imagen|videop|video)(?:@\\w+)?(?:\\s+(.*))?$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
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
                val statusMsgId = sendTelegramMessage(chatId, "🎧 Escuchando nota de voz...")
                val fileId = message.getJSONObject("voice").getString("file_id")
                val voiceResult = voiceManager.processTelegramVoice(fileId)

                voiceResult.onSuccess { transcript ->
                    editOrSend(chatId, statusMsgId, "🗣️ Tú: \"$transcript\"\n\n🧠 Pensando...")
                    val reply = agentOrchestrator.processUserPrompt(sessionId, transcript)
                    deliverReply(chatId, statusMsgId, "🗣️ \"$transcript\"\n\n$reply" + speedFooter())
                }.onFailure { err ->
                    deliverReply(chatId, statusMsgId, "⚠️ ${err.message}")
                }
            }

            message.has("text") -> {
                setCpuBusy(downloadsActive())
                val text = message.getString("text")
                val trimmed = text.trim()
                val imageSel = imageSelection()
                val autoSubject = if (imageSel != null && !commandProcessor.isCommand(text)) ImageIntent.extractPrompt(text) else null
                if (trimmed.equals("/img", ignoreCase = true) || trimmed.startsWith("/img ", ignoreCase = true)) {
                    val direct = DirectImage.parse(trimmed.substring("/img".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\"."
                        )
                    } else if (direct == null) {
                        // Chosen from Telegram's "/" menu there is only "/img": answer with the template, ready to copy (tap it).
                        sendTelegramHtml(
                            chatId,
                            "🎨 <b>/img</b> dibuja EXACTAMENTE lo que escribas, sin reescribirlo con el modelo de texto.\n" +
                                "Toca la plantilla para copiarla, cambia el texto de antes de <b>|</b> y envíala:\n\n" +
                                "<code>/img a young woman smiling in a cafe, natural light, photo | ${RealismGuard.SUGGESTED_NEGATIVE}</code>\n\n" +
                                "• Lo de después de <b>|</b> es el negativo (lo que NO quieres). Si no lo pones, para fotos y personas ya se añade " +
                                "<code>${RealismGuard.NEGATIVE_PHOTO}</code> (los modelos NPU tiran a anime).\n" +
                                "• Mejor en inglés y con etiquetas cortas.\n" +
                                "• Opciones útiles: <code>--n 4</code> variantes (hasta 10), <code>--seed 42</code>, <code>--steps 30</code>, " +
                                "<code>--refine x3</code> (NPU), <code>--vary</code>. Con una FOTO y este comando en el pie: <code>--strength 0.6</code>.\n" +
                                "• Todas las opciones: /help"
                        )
                    } else {
                        handleImageRequest(chatId, direct.prompt, imageSel, direct)
                    }
                } else if (trimmed.equals("/imagen", ignoreCase = true) || trimmed.startsWith("/imagen ", ignoreCase = true)) {
                    val subject = trimmed.substring("/imagen".length).trim()
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\" (RealVisXL, DreamShaper XL, Z-Image o un modelo NPU)."
                        )
                    } else if (subject.isEmpty()) {
                        sendTelegramMessage(chatId, "🎨 Escribe qué dibujar, por ejemplo:\n/imagen un gato astronauta en la luna")
                    } else {
                        handleImageRequest(chatId, subject, imageSel)
                    }
                } else if (trimmed.equals("/video", ignoreCase = true) || trimmed.startsWith("/video ", ignoreCase = true)) {
                    val req = ClipRequest.parse(trimmed.substring("/video".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎞️ Los vídeos necesitan el modelo de imágenes.\nActívalo en la app LATAS → \"Generación de imágenes\"."
                        )
                    } else if (req == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎞️ /video crea un vídeo corto y mudo con pocos fotogramas por segundo: el modelo de texto planifica una " +
                                "secuencia de imágenes que cambian poco una de otra, el modelo de imágenes dibuja cada una partiendo de la " +
                                "anterior y se unen con fundidos.\n\n" +
                                "/video un barco que navega hacia una tormenta\n" +
                                "/video un barco… --sec 6   ← segundos (2-10, por defecto 4)\n" +
                                "/video un barco… --fps 3   ← imágenes por segundo (1-4, por defecto 2); más fps = más imágenes que dibujar\n" +
                                "/video un barco… --strength 0.4   ← cuánto cambia cada imagen respecto a la anterior (0.2-0.9, por defecto 0.55)\n\n" +
                                "Con una foto y /video en el pie, la foto es el primer fotograma y se anima.\n" +
                                "Para presentaciones con diapositivas y texto usa /videop."
                        )
                    } else {
                        handleClipRequest(chatId, req, imageSel)
                    }
                } else if (trimmed.equals("/videop", ignoreCase = true) || trimmed.startsWith("/videop ", ignoreCase = true)) {
                    val req = VideoRequest.parse(trimmed.substring("/videop".length))
                    if (imageSel == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎬 Los vídeos necesitan el modelo de imágenes.\nActívalo en la app LATAS → \"Generación de imágenes\"."
                        )
                    } else if (req == null) {
                        sendTelegramMessage(
                            chatId,
                            "🎬 /videop crea una presentación en vídeo: el modelo de texto planifica las diapositivas " +
                                "(título, texto e imagen) y el modelo de imágenes dibuja cada una.\n\n" +
                                "/videop cómo funciona un volcán\n" +
                                "/videop historia del café --slides 8   ← fijar el número de diapositivas (2-12); sin esto lo decide el modelo según el tema (4-10)\n" +
                                "/videop historia del café --sec 6   ← fijar los segundos por diapositiva (4-15); sin esto cada una dura lo que se tarda en leer su texto (5-15 s)\n\n" +
                                "Con el contenido ya preparado (sin que el modelo de texto lo invente), escríbelo tú:\n" +
                                "/videop --sec 6\nTITULO_GENERAL: El café\nESTILO_VISUAL: flat illustration, warm colors\n" +
                                "DIAPOSITIVA 1\nTITULO: Origen\nTEXTO: El café nació en Etiopía.\nIMAGEN: coffee plant, green hills, sunrise\n" +
                                "DIAPOSITIVA 2\n…\n" +
                                "(ESTILO_VISUAL e IMAGEN son opcionales: si falta IMAGEN el modelo de texto la escribe a partir del título y el texto)\n\n" +
                                "Con un modelo NPU tarda pocos minutos; con los de CPU, varios minutos por diapositiva."
                        )
                    } else {
                        handleVideoRequest(chatId, req, imageSel)
                    }
                } else if (trimmed.equals("/web", ignoreCase = true) || trimmed.startsWith("/web ", ignoreCase = true)) {
                    val query = trimmed.substring("/web".length).trim()
                    if (query.isEmpty()) {
                        sendTelegramMessage(chatId, "🔎 Escribe qué buscar, por ejemplo:\n/web resultados de la liga de ayer")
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
                    val statusMsgId = sendTelegramMessage(chatId, "🧠 Pensando...")
                    if (autoWeb() && wantsWeb(sessionId, text)) {
                        handleWebRequest(chatId, sessionId, text, fallbackToChat = true, existingStatusId = statusMsgId)
                    } else {
                        val reply = agentOrchestrator.processUserPrompt(sessionId, text)
                        deliverReply(chatId, statusMsgId, reply + speedFooter())
                    }
                }
            }
        }
    }

    /** Photo sent with a /img, /imagen, /video or /videop caption. */
    private suspend fun handlePhotoCommand(chatId: Long, statusId: Int?, command: String, args: String, photo: File) {
        val sel = imageSelection()
        if (sel == null) {
            editOrSend(chatId, statusId, "🎨 La generación de imágenes está desactivada.\nActívala en la app LATAS → \"Generación de imágenes\".")
            return
        }
        when (command) {
            "video" -> {
                val req = ClipRequest.parse(args, allowEmpty = true)
                if (req == null) editOrSend(chatId, statusId, "🎞️ No entendí el comando del vídeo. Prueba: /video la persona saluda --sec 4")
                else {
                    editOrSend(chatId, statusId, "🎞️ Foto recibida.")
                    handleClipRequest(chatId, req, sel, photo)
                }
            }
            "videop" -> {
                val req = VideoRequest.parse(args, allowEmptyTopic = true)
                if (req == null) editOrSend(chatId, statusId, "🎬 No entendí el comando de la presentación. Prueba: /videop el tema --sec 6")
                else {
                    editOrSend(chatId, statusId, "🎬 Foto recibida.")
                    handleVideoRequest(chatId, req, sel, photo)
                }
            }
            "img" -> {
                val direct = DirectImage.parse(args)
                if (direct == null) editOrSend(chatId, statusId, "🎨 Escribe qué cambiar en el pie de la foto, por ejemplo:\n/img misma escena de noche, lluvia --strength 0.6")
                else {
                    editOrSend(chatId, statusId, "🎨 Foto recibida.")
                    handleImageRequest(chatId, direct.prompt, sel, direct, photo)
                }
            }
            else -> {
                if (args.isEmpty()) editOrSend(chatId, statusId, "🎨 Escribe qué quieres en el pie de la foto, por ejemplo:\n/imagen la misma escena como una acuarela")
                else {
                    editOrSend(chatId, statusId, "🎨 Foto recibida.")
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
        val imageModelFile = sel.file
        // NPU XL has no VAE encoder (the NPU encoder is the 512 px SD 1.x one): it cannot start from a photo yet.
        if (photo != null && sel.variant.npu && sel.variant.sdVersion == 3) {
            sendTelegramMessage(
                chatId,
                "🎨 NPU XL todavía no admite dibujar a partir de una foto.\nElige NPU 1.5, 2.1 o DS, DreamShaper XL (CPU) o Z-Image " +
                    "en la app LATAS → \"Generación de imágenes\" para partir de una foto."
            )
            return
        }
        // A photo with an NPU model needs the NPU's VAE encoder (a small separate download, loaded only for this).
        var npuEncoder: File? = null
        if (photo != null && sel.variant.npu) {
            val note = sendTelegramMessage(chatId, "📥 Preparando el codificador de imagen del NPU…")
            npuEncoder = ensureNpuEncoder()
            if (npuEncoder == null) {
                editOrSend(
                    chatId, note,
                    "🎨 No pude conseguir el codificador de imagen del NPU para este teléfono (sin conexión, o aún no hay uno publicado " +
                        "para tu chip).\nElige DreamShaper XL o Z-Image en la app LATAS → \"Generación de imágenes\" para partir de una foto."
                )
                return
            }
        }
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                "🎨 Aún no tengo el modelo de imágenes ${sel.variant.label}.\n" +
                    "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB)."
            )
            return
        }
        // Realistic proportions and no invented objects, unless the request is stylised or has --free.
        val guarded = direct?.free != true
        val realistic = guarded && RealismGuard.applies(subject)
        // Photos and people: push away from the illustration look (the NPU models drift to anime), on top of the user's own negative.
        val photoNegative = if (guarded && RealismGuard.isPhotographic(subject)) RealismGuard.NEGATIVE_PHOTO else null
        fun withPhotoNegative(n: String?) = listOfNotNull(n?.takeIf { it.isNotBlank() }, photoNegative).joinToString(", ").ifBlank { null }
        val statusId: Int?
        val prompt: String
        // Things the user excluded ("sin gente"), found by the text model: they go to the negative prompt.
        var llmNegative: String? = null
        // Timings of each phase, shown at the end ("⏱ prompt 14 s · carga 20 s · 8 pasos 160 s …").
        val phases = mutableListOf<String>()
        if (direct != null) {
            statusId = sendTelegramMessage(chatId, "🎨 Preparando…")
            // --vary adds random composition / light choices (a direct prompt is otherwise used as typed).
            prompt = if (direct.vary == true) "${direct.prompt}, ${PromptVariety.pick(direct.prompt)}" else direct.prompt
        } else {
            statusId = sendTelegramMessage(chatId, "✍️ El modelo de texto escribe el prompt…")
            val t0 = System.currentTimeMillis()
            if (sel.variant.npu) {
                // Short tags in the style each NPU model likes, without repeats or contradictions (see ImagePrompt.kt).
                val style = when (sel.variant) {
                    com.localai.latas.image.ImageVariant.NPU21 -> ImagePromptStyle.SD21
                    com.localai.latas.image.ImageVariant.NPUDS -> ImagePromptStyle.DREAMSHAPER
                    com.localai.latas.image.ImageVariant.NPUCY -> ImagePromptStyle.PHOTO
                    com.localai.latas.image.ImageVariant.NPUXL -> ImagePromptStyle.DREAMSHAPER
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
            phases += "prompt ${secs(t0)}" + if (speed.isNotBlank()) " ($speed)" else ""
        }
        val count = direct?.count ?: 1
        val eta = when {
            sel.variant.sdVersion == 3 && sel.variant.npu -> "más que los otros modelos NPU: es SDXL a 768 px, en el NPU"
            sel.variant.npu -> "unos segundos por imagen, en el NPU"
            sel.variant == com.localai.latas.image.ImageVariant.ZIMG || sel.variant == com.localai.latas.image.ImageVariant.DSXL ||
                sel.variant == com.localai.latas.image.ImageVariant.RVXL ->
                "varios minutos por imagen"
            else -> "1-3 minutos por imagen"
        }
        val photoStrength = direct?.strength ?: 0.6f
        val header = "🎨 ${if (count > 1) "$count imágenes" else "Imagen"} con ${sel.variant.label} (puede tardar $eta)" +
            (if (photo != null) "\n📷 A partir de tu foto, fuerza ${"%.2f".format(java.util.Locale.US, photoStrength)}" else "") + "\n«$prompt»"
        // NPU models are small (≈ 1.1 GB): with enough free RAM the text model can stay loaded, which saves
        // unloading it and reading it again for every picture (and keeps its prompt cache).
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        // A direct /img with a CPU/GPU model opens (or continues) an image session: the image model stays loaded and the
        // text model stays unloaded for the next /img. Anything else needing the text model closes a session first.
        val keepSession = direct != null && !sel.variant.npu
        if (imageSession && !keepSession) endImageSession()
        val resumed = imageSession   // text model already unloaded, image model possibly loaded
        if (!keepLlm && !resumed) editOrSend(chatId, statusId, "$header\n📤 Liberando la RAM del modelo de texto…")

        // The tiny decoder (≈ 10 MB) must be there: without it the full VAE takes ≈ 30 minutes on the CPU.
        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n⬇️ Descargando el decodificador rápido (≈ 10 MB)…")
            decoderFile = ensureDecoder(sel.variant)
            if (decoderFile == null) editOrSend(chatId, statusId, "⚠️ No pude descargar el decodificador rápido; la decodificación será muy lenta.")
        }

        // The text model and the image model do not fit in RAM together (a 6 GB LLM plus
        // Android leaves too little for Stable Diffusion), so the LLM is unloaded while drawing.
        if (!keepLlm && !resumed) unloadLlm()
        if (keepSession) imageSession = true   // from here on, a failure must close it (the catch below does)
        try {
            var sent = 0
            for (k in 0 until count) {
                val picLabel = if (count > 1) "Imagen ${k + 1} de $count · " else ""
                val seed = direct?.seed?.plus(k) ?: ((System.currentTimeMillis() and 0x7fffffff) + k)
                // Pictures (NPU and CPU models) are upscaled by Real-ESRGAN on the NPU when this chip has a build (1024 px, or 2048 with --x4).
                // Steps: the model's default, or --steps (Turbo models 1-6, NPU SD models 8-50, NPU XL 2-12).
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
                val out = File(cacheDir, "gen_${System.currentTimeMillis()}_$k.${if (upscaleTo >= 2048) "jpg" else "png"}")
                try {
                    val result = withProgress(chatId, statusId, header, picLabel, phases.takeIf { k == 0 }) { if (sel.variant.npu) {
                        // The text model's prompt is already short, clean and has its quality tags (ImagePrompt.kt);
                        // a direct (/img) one is used as typed (the CLIP encoder cuts anything past 77 tokens).
                        imageGenerator.generateNpu(
                            imageModelFile, sel.libDir, prompt, out, steps, sel.variant.guidance,
                            sel.variant.sdVersion, seed = seed, negativePrompt = withPhotoNegative(direct?.negative ?: llmNegative),
                            upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                            refineSteps = if ((direct?.refine ?: 0) > 0) 10 else 0, refinePasses = direct?.refine ?: 1,
                            guarded = guarded, realistic = realistic,
                            initImage = photo, encoder = npuEncoder, strength = photoStrength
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
                            keepLoaded = keepSession || k < count - 1,
                            seed = seed, negativePrompt = withPhotoNegative(direct?.negative), guarded = guarded, realistic = realistic,
                            libDir = sel.libDir, upscaler = sel.upscaler.takeIf { upscaleTo > 0 }, upscaleTo = upscaleTo,
                            initImage = photo, strength = photoStrength
                        )
                    } }
                    var failed = false
                    result.onSuccess { file ->
                        val caption = "🎨 $prompt · semilla $seed".take(1000)
                        // 2048 px goes as a file: Telegram shrinks and recompresses photos.
                        val ok = if (upscaleTo >= 2048) sendTelegramDocument(chatId, file, caption) else sendTelegramPhoto(chatId, file, caption)
                        if (ok) sent++
                        else {
                            failed = true
                            editOrSend(chatId, statusId, "⚠️ La imagen se generó pero no se pudo enviar a Telegram.")
                        }
                    }.onFailure { err ->
                        failed = true
                        editOrSend(chatId, statusId, "⚠️ No se pudo generar la imagen: ${err.message}")
                    }
                    if (failed) break
                } finally {
                    if (out.exists()) out.delete()
                }
            }
            if (keepSession && sent == count) {
                // Image session: nothing is freed or reloaded; the next /img starts straight away.
                if (imageGenerator.coresRestricted()) {
                    phases += "⚠️ Android solo dejó usar los núcleos lentos (quita el ahorro de energía y pon la batería de LATAS «Sin restricciones»)"
                }
                val done = if (count > 1) "✅ $count imágenes listas." else "✅ Imagen lista."
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}\n" +
                    "🖼 Modelo de imagen cargado: la siguiente /img sale sin recargar. Con otro mensaje (o a los 5 min) lo libero y vuelvo a cargar el modelo de texto.")
                return
            }
            if (keepSession) imageSession = false   // a picture failed: close the session below (release + reload)
            imageGenerator.release()
            if (imageGenerator.coresRestricted()) {
                phases += "⚠️ Android solo dejó usar los núcleos lentos (quita el ahorro de energía y pon la batería de LATAS «Sin restricciones»)"
            }
            if (sent == count) {
                val done = if (count > 1) "✅ $count imágenes listas." else "✅ Imagen lista."
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}" + if (keepLlm) "" else "\n📥 Recargando el modelo de texto…")
            }
            if (keepLlm) {
                phases += "modelo de texto sin descargar"
                if (sent == count) editOrSend(chatId, statusId, "${if (count > 1) "✅ $count imágenes listas." else "✅ Imagen lista."}\n⏱ ${phases.joinToString(" · ")}")
                return
            }
            val t0 = System.currentTimeMillis()
            val reload = reloadLlm()
            reload.onFailure { err ->
                sendTelegramMessage(
                    chatId,
                    "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app."
                )
            }
            if (sent == count && reload.isSuccess) {
                phases += "recarga del modelo de texto ${secs(t0)}"
                val done = if (count > 1) "✅ $count imágenes listas." else "✅ Imagen lista."
                editOrSend(chatId, statusId, "$done\n⏱ ${phases.joinToString(" · ")}")
            }
        } catch (t: Throwable) {
            if (keepSession && imageSession) {
                try { endImageSession() } catch (_: Throwable) {}
            } else {
                imageGenerator.release()
                if (!keepLlm && !resumed) reloadLlm()
            }
            throw t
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
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                "🎬 Aún no tengo el modelo de imágenes ${sel.variant.label}.\n" +
                    "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB)."
            )
            return
        }
        val statusId = sendTelegramMessage(
            chatId,
            if (req.script != null) "🎬 Leyendo tu presentación…" else "🎬 El modelo de texto planifica la presentación…"
        )
        val phases = mutableListOf<String>()
        val t0 = System.currentTimeMillis()
        // With a photo: the vision model describes it, the video is about it (or about the topic given, using it as
        // the cover); a ready-made script needs no description.
        var photoTopic = req.topic
        if (photo != null && req.script == null) {
            editOrSend(chatId, statusId, "👁️ El modelo mira tu foto…")
            val desc = agentOrchestrator.describePhoto(photo.absolutePath)
            if (desc == null && req.topic.isBlank()) {
                editOrSend(chatId, statusId, "⚠️ No puedo ver la foto (el modelo de texto cargado no tiene visión) y no diste un tema. " +
                    "Escríbelo en el pie: /videop el tema, o carga un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4).")
                return
            }
            photoTopic = when {
                desc == null -> req.topic
                req.topic.isBlank() -> "Una presentación sobre lo que muestra esta foto: $desc"
                else -> "${req.topic}. La foto adjunta muestra: $desc"
            }
            editOrSend(chatId, statusId, "🎬 El modelo de texto planifica la presentación…")
        }
        // Ready-made content (DIAPOSITIVA n / TITULO / TEXTO / IMAGEN) is used as written; otherwise the text model plans it.
        var plan = if (req.script != null) com.localai.latas.video.VideoPlanner.parse(req.script, 20, "Presentación")
            else agentOrchestrator.planPresentation(photoTopic, req.slides)
        if (plan == null) {
            editOrSend(chatId, statusId, "⚠️ No pude sacar las diapositivas. Prueba otra vez o con un tema más concreto.")
            return
        }
        // The fast image models draw faces and hands badly: the planned pictures have none (close-ups of objects are fine).
        // (Images the user wrote in a ready-made script are used as typed; only the negative prompt below applies.)
        if (req.script == null) {
            plan = plan.copy(slides = plan.slides.map { it.copy(image = com.localai.latas.video.VideoPlanner.avoidCloseups(it.image)) })
        }
        // A slide with no IMAGEN: the text model describes its picture from the title and text.
        if (plan.slides.any { it.image.isBlank() }) {
            editOrSend(chatId, statusId, "🎬 El modelo de texto escribe las imágenes que faltan…")
            plan = plan.copy(slides = plan.slides.map { sl ->
                if (sl.image.isNotBlank()) sl
                else sl.copy(image = com.localai.latas.video.VideoPlanner.avoidCloseups(
                    agentOrchestrator.buildImagePrompt("${sl.title}. ${sl.text}".take(300)).take(200)).ifBlank { sl.title })
            })
        }
        phases += (if (req.script != null) "lectura" else "plan") + " ${secs(t0)}"
        val n = plan.slides.size
        val outline = plan.slides.mapIndexed { i, sl -> "${i + 1}. ${sl.title}" }.joinToString("\n")
        sendTelegramMessage(chatId, "📝 ${plan.title}\n$outline")

        // Picture prompts: for the NPU models the cleaner keeps them short and free of contradictions, with the
        // deck's style on every one; for the others the tags are used as written plus the style.
        val style = when (sel.variant) {
            com.localai.latas.image.ImageVariant.NPU21 -> ImagePromptStyle.SD21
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
            sel.variant.npu -> "unos minutos"
            sel.variant == com.localai.latas.image.ImageVariant.ZIMG || sel.variant == com.localai.latas.image.ImageVariant.DSXL ->
                "mucho rato (varios minutos por diapositiva)"
            else -> "varios minutos"
        }
        // Each slide stays as long as its text takes to read, unless --sec fixes it.
        val durations = plan.slides.map { req.sec ?: com.localai.latas.video.VideoPlanner.autoSeconds(it) }
        val totalSec = durations.sum()
        val header = "🎬 «${plan.title}» · $n diapositivas, ${totalSec} s, con ${sel.variant.label} (puede tardar $eta)"
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        if (!keepLlm) editOrSend(chatId, statusId, "$header\n📤 Liberando la RAM del modelo de texto…")

        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n⬇️ Descargando el decodificador rápido (≈ 10 MB)…")
            decoderFile = ensureDecoder(sel.variant)
        }
        if (!keepLlm) unloadLlm()
        val frames = mutableListOf<android.graphics.Bitmap>()
        val video = File(cacheDir, "video_${System.currentTimeMillis()}.mp4")
        var failedPics = 0
        try {
            val upscaleTo = if (sel.upscaler != null) 1024 else 0
            // --base on an NPU model: the photo goes through the NPU's VAE encoder (downloaded once, loaded per picture).
            val videoEncoder = if (photo != null && req.base && sel.variant.npu && sel.variant.sdVersion != 3) ensureNpuEncoder() else null
            if (photo != null && req.base && sel.variant.npu && videoEncoder == null) {
                phases += if (sel.variant.sdVersion == 3) "⚠️ NPU XL no parte de la foto: las imágenes se dibujan desde cero"
                          else "⚠️ sin codificador del NPU: las imágenes no parten de la foto"
            }
            val baseSeed = System.currentTimeMillis() and 0x7fffffff
            for ((i, sl) in plan.slides.withIndex()) {
                val (prompt, negative) = prompts[i]
                val out = File(cacheDir, "slide_${System.currentTimeMillis()}_$i.png")
                val label = "Diapositiva ${i + 1} de $n · "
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
                                initImage = photo.takeIf { videoEncoder != null }, encoder = videoEncoder, strength = 0.75f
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
            editOrSend(chatId, statusId, "$header\n🎞️ Montando el vídeo…")
            val te = System.currentTimeMillis()
            com.localai.latas.video.VideoEncoder.encode(frames, durations, video)
            phases += "vídeo ${secs(te)}"
            val duration = totalSec
            val caption = "🎬 ${plan.title} · $n diapositivas · ${duration} s".take(1000)
            val ok = sendTelegramVideo(chatId, video, caption, duration)
            if (failedPics > 0) phases += "⚠️ $failedPics imágenes fallaron (esas diapositivas llevan solo texto)"
            editOrSend(
                chatId, statusId,
                (if (ok) "✅ Vídeo listo." else "⚠️ El vídeo se creó pero no se pudo enviar a Telegram.") +
                    "\n⏱ ${phases.joinToString(" · ")}" + if (keepLlm) "" else "\n📥 Recargando el modelo de texto…"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Vídeo falló", t)
            imageGenerator.release()
            sendTelegramMessage(chatId, "⚠️ No se pudo crear el vídeo: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            frames.forEach { it.recycle() }
            if (video.exists()) video.delete()
        }
        if (!keepLlm) {
            reloadLlm().onFailure { err ->
                sendTelegramMessage(chatId, "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app.")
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
        if (!sel.ready) {
            sendTelegramMessage(
                chatId,
                "🎞️ Aún no tengo el modelo de imágenes ${sel.variant.label}.\n" +
                    "Abre la app LATAS → \"Generación de imágenes\" y pulsa Descargar (≈ ${sel.variant.approxGb} GB)."
            )
            return
        }
        val count = (req.sec * req.fps).coerceIn(3, 40)
        val statusId = sendTelegramMessage(chatId, "🎞️ El modelo de texto planifica el vídeo ($count imágenes)…")
        val phases = mutableListOf<String>()
        val t0 = System.currentTimeMillis()
        var topic = req.description
        if (photo != null) {
            editOrSend(chatId, statusId, "👁️ El modelo mira tu foto…")
            val desc = agentOrchestrator.describePhoto(photo.absolutePath)
            if (desc == null && topic.isBlank()) {
                editOrSend(chatId, statusId, "⚠️ No puedo ver la foto (el modelo de texto cargado no tiene visión) y no dijiste qué debe pasar. " +
                    "Escríbelo en el pie: /video la persona saluda, o carga un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4).")
                return
            }
            topic = when {
                desc == null -> topic
                topic.isBlank() -> "Un vídeo corto que anima esta escena con movimientos suaves: $desc"
                else -> "$topic. La escena de partida es: $desc"
            }
            editOrSend(chatId, statusId, "🎞️ El modelo de texto planifica el vídeo ($count imágenes)…")
        }
        val planned = agentOrchestrator.planClip(topic, count)
        if (planned == null) {
            editOrSend(chatId, statusId, "⚠️ El modelo de texto no pudo planificar el vídeo. Prueba otra vez o con una idea más concreta.")
            return
        }
        val (style, rawFrames) = planned
        phases += "plan ${secs(t0)}"
        // Faces and hands drawn close up come out badly in the fast models: their tags are dropped (see VideoPlanner.avoidCloseups).
        var last = topic
        val tags = rawFrames.map { f ->
            val t = com.localai.latas.video.VideoPlanner.avoidCloseups(f).ifBlank { last }
            last = t
            t
        }
        val n = tags.size
        val promptStyle = when (sel.variant) {
            com.localai.latas.image.ImageVariant.NPU21 -> ImagePromptStyle.SD21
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
            sel.variant.npu -> "unos minutos"
            else -> "mucho rato (varios minutos por imagen en CPU: mejor un modelo NPU)"
        }
        val header = "🎞️ Vídeo de $n imágenes a ${req.fps} por segundo con ${sel.variant.label} (puede tardar $eta)"
        // NPU XL is the biggest one (~3.7 GB of binaries, not measured on a phone): the text model is always unloaded for it.
        val keepLlm = sel.variant.npu && sel.variant.sdVersion != 3 && freeRamMib() >= KEEP_LLM_MIN_FREE_MIB
        if (!keepLlm) editOrSend(chatId, statusId, "$header\n📤 Liberando la RAM del modelo de texto…")
        var decoderFile = sel.decoder
        if (!sel.variant.npu && decoderFile == null && sel.variant.decoderFileName.isNotEmpty()) {
            editOrSend(chatId, statusId, "$header\n⬇️ Descargando el decodificador rápido (≈ 10 MB)…")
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
            val npuEncoder = if (sel.variant.npu && sel.variant.sdVersion != 3) ensureNpuEncoder() else null
            val chain = !sel.variant.npu || npuEncoder != null
            if (!chain) phases += if (sel.variant.sdVersion == 3) "⚠️ NPU XL no parte de la imagen anterior: las imágenes no parten unas de otras y el vídeo será menos fluido"
                                  else "⚠️ sin codificador del NPU: las imágenes no parten unas de otras y el vídeo será menos fluido"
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
                    val label = "Imagen ${k + 1} de $n · "
                    val result = withProgress(chatId, statusId, header, label, phases.takeIf { k == 0 }) {
                        if (sel.variant.npu) {
                            imageGenerator.generateNpu(
                                sel.file, sel.libDir, prompt, out, sel.variant.steps, sel.variant.guidance,
                                sel.variant.sdVersion, seed = seed, negativePrompt = negative,
                                upscaler = null, upscaleTo = 0, refineSteps = 0, guarded = false, realistic = false,
                                initImage = prev.takeIf { chain && k > 0 }, encoder = npuEncoder, strength = req.strength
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
                    if (frames.isEmpty()) throw IllegalStateException("no se pudo dibujar la primera imagen")
                    frames += frames.last().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                }
            }
            imageGenerator.release()
            editOrSend(chatId, statusId, "$header\n🎞️ Montando el vídeo…")
            val te = System.currentTimeMillis()
            com.localai.latas.video.VideoEncoder.encodeClip(frames, req.fps, video)
            phases += "vídeo ${secs(te)}"
            val duration = maxOf(1, Math.round(n.toDouble() / req.fps).toInt())
            val caption = "🎞️ ${req.description.ifBlank { "vídeo" }} · $n imágenes · $duration s".take(1000)
            val sent = sendTelegramVideo(chatId, video, caption, duration, frames[0].width and 1.inv(), frames[0].height and 1.inv())
            if (failed > 0) phases += "⚠️ $failed imágenes fallaron (se repitió la anterior)"
            editOrSend(
                chatId, statusId,
                (if (sent) "✅ Vídeo listo." else "⚠️ El vídeo se creó pero no se pudo enviar a Telegram.") +
                    "\n⏱ ${phases.joinToString(" · ")}" + if (keepLlm) "" else "\n📥 Recargando el modelo de texto…"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Vídeo falló", t)
            imageGenerator.release()
            sendTelegramMessage(chatId, "⚠️ No se pudo crear el vídeo: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            frames.forEach { it.recycle() }
            files.forEach { if (it.exists()) it.delete() }
            if (video.exists()) video.delete()
        }
        if (!keepLlm) {
            reloadLlm().onFailure { err ->
                sendTelegramMessage(chatId, "⚠️ No pude volver a cargar el modelo de texto: ${err.message}\nReinicia el servidor desde la app.")
            }
        }
    }

    private fun sendTelegramVideo(
        chatId: Long, file: File, caption: String, durationSec: Int,
        width: Int = com.localai.latas.video.SlideRenderer.WIDTH, height: Int = com.localai.latas.video.SlideRenderer.HEIGHT
    ): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("supports_streaming", "true")
                .addFormDataPart("width", width.toString())
                .addFormDataPart("height", height.toString())
                .addFormDataPart("duration", durationSec.toString())
                .addFormDataPart("video", file.name, file.asRequestBody("video/mp4".toMediaType()))
                .build()
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendVideo").post(body).build()
            client.newBuilder().writeTimeout(300, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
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
    private suspend fun wantsWeb(sessionId: String, text: String): Boolean = when (WebIntent.needsWeb(text)) {
        WebIntent.Need.YES -> true
        WebIntent.Need.NO -> false
        WebIntent.Need.MAYBE -> agentOrchestrator.needsWebSearch(sessionId, text)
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
        val searching = "🔎 Buscando en internet: «${query.take(120)}»…"
        val statusId = if (existingStatusId != null) existingStatusId.also { editOrSend(chatId, it, searching) }
            else sendTelegramMessage(chatId, searching)
        val sources = kotlinx.coroutines.withContext(Dispatchers.IO) { webSearch.search(query.take(300)) }
        if (sources.isEmpty()) {
            if (fallbackToChat) {
                editOrSend(chatId, statusId, "🧠 Sin resultados en internet; respondo con lo que sé…")
                val reply = agentOrchestrator.processUserPrompt(sessionId, query)
                deliverReply(chatId, statusId, reply + speedFooter())
            } else {
                editOrSend(chatId, statusId, "⚠️ La búsqueda no devolvió resultados (¿sin conexión?). Prueba con otras palabras.")
            }
            return
        }
        editOrSend(chatId, statusId, "🧠 Leídas ${sources.size} fuentes; el modelo escribe la respuesta…")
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
                        "📥 Cargando el modelo de imagen y codificando el prompt… ${(now - start) / 1000} s"
                    com.localai.latas.image.ImageProgress.SAMPLING -> {
                        val left = if (p.secPerStep > 0f) " · quedan ~${((p.steps - p.step) * p.secPerStep).toInt()} s" else ""
                        val sps = if (p.secPerStep > 0f) String.format(java.util.Locale.US, " · %.1f s/paso", p.secPerStep) else ""
                        // Before the first step ends there is no s/step yet: show how long it has been going.
                        val running = if (p.secPerStep <= 0f && stageStart[p.stage] > 0L) " · ${(now - stageStart[p.stage]) / 1000} s en este paso" else ""
                        "🎨 Paso ${p.step}/${p.steps}$sps$left$running"
                    }
                    com.localai.latas.image.ImageProgress.DECODING -> "🖼️ Decodificando la imagen…"
                    com.localai.latas.image.ImageProgress.UPSCALING -> "🔍 Ampliando con Real-ESRGAN (NPU)…"
                    else -> ""
                }
                // One update every 30 s is enough (and the summary at the end); the first one as soon as
                // the device is known, so it is visible at once where the picture runs.
                val first = lastEdit == 0L && where.isNotBlank()
                if (line.isNotEmpty() && line != lastText && (first || now - lastEdit >= 30_000)) {
                    val device = if (where.isNotBlank()) "\n🖥️ $where" else ""
                    editOrSend(chatId, statusId, "$header$device\n$picLabel$line")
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
                if (where.isNotBlank()) phases += "en $where"
                val end = System.currentTimeMillis()
                // Each stage lasts until the next one seen (or the end).
                val order = (1..4).filter { stageStart[it] > 0L }
                for ((i, st) in order.withIndex()) {
                    val until = order.getOrNull(i + 1)?.let { stageStart[it] } ?: end
                    val dur = "${(until - stageStart[st] + 500) / 1000} s"
                    phases += when (st) {
                        com.localai.latas.image.ImageProgress.LOADING -> "carga del modelo de imagen $dur"
                        com.localai.latas.image.ImageProgress.SAMPLING ->
                            "$lastSteps pasos $dur" + if (lastSps > 0f) String.format(java.util.Locale.US, " (%.1f s/paso)", lastSps) else ""
                        com.localai.latas.image.ImageProgress.DECODING -> "decodificación $dur"
                        else -> "ampliación $dur"
                    }
                }
            }
        }
    }

    private fun sendTelegramDocument(chatId: Long, file: File, caption: String): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("document", file.name, file.asRequestBody("image/jpeg".toMediaType()))
                .build()
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendDocument").post(body).build()
            client.newBuilder().writeTimeout(180, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    private fun sendTelegramPhoto(chatId: Long, file: File, caption: String): Boolean {
        return try {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .addFormDataPart("caption", caption)
                .addFormDataPart("photo", file.name, file.asRequestBody("image/png".toMediaType()))
                .build()
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/sendPhoto")
                .post(body)
                .build()
            client.newBuilder().writeTimeout(120, TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    private fun downloadTelegramFile(fileId: String, localName: String): File? {
        return try {
            val pathUrl = "https://api.telegram.org/bot$botToken/getFile?file_id=$fileId"
            val filePath = client.newCall(Request.Builder().url(pathUrl).build()).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                json.getJSONObject("result").getString("file_path")
            }
            val downloadUrl = "https://api.telegram.org/file/bot$botToken/$filePath"
            val dest = File(cacheDir, localName)
            client.newCall(Request.Builder().url(downloadUrl).build()).execute().use { resp ->
                resp.body?.byteStream()?.use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
            }
            if (dest.exists() && dest.length() > 0) dest else null
        } catch (_: Exception) {
            null
        }
    }

    /** "\n\n⏱ …" with the speed of the last answer when the setting is on, otherwise "". */
    private fun speedFooter(): String {
        if (!showSpeed()) return ""
        val line = agentOrchestrator.speedLine()
        return if (line.isBlank()) "" else "\n\n$line"
    }

    private fun deliverReply(chatId: Long, placeholderMsgId: Int?, fullText: String) {
        val cleanText = fullText.ifBlank { "(Sin respuesta)" }
        if (cleanText.length <= 4000 && placeholderMsgId != null) {
            if (!editTelegramMessage(chatId, placeholderMsgId, cleanText)) {
                sendTelegramMessage(chatId, cleanText)
            }
        } else {
            val chunks = cleanText.chunked(4000)
            chunks.forEachIndexed { idx, chunk ->
                if (idx == 0 && placeholderMsgId != null) {
                    if (!editTelegramMessage(chatId, placeholderMsgId, chunk)) {
                        sendTelegramMessage(chatId, chunk)
                    }
                } else {
                    sendTelegramMessage(chatId, chunk)
                }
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

    private fun sendTelegramHtml(chatId: Long, html: String) {
        try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", html)
                put("parse_mode", "HTML")
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/sendMessage").post(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "sendMessage (HTML) HTTP ${resp.code}: ${resp.body?.string()?.take(200)}")
                    // Fall back to plain text so /help never comes back empty.
                    sendTelegramMessage(chatId, android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString())
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "sendMessage (HTML) falló: ${t.message}")
        }
    }

    /** Fills Telegram's "/" menu so /imagen and /img are one tap away. */
    private fun registerCommandMenu() {
        try {
            val cmds = org.json.JSONArray()
            fun add(c: String, d: String) = cmds.put(JSONObject().put("command", c).put("description", d))
            add("imagen", "Dibujar: el modelo mejora tu descripción")
            add("video", "Vídeo corto: imágenes que cambian poco, pocos fps (admite una foto)")
            add("videop", "Presentación en vídeo: diapositivas con texto e imágenes")
            add("web", "Buscar en internet y responder con fuentes")
            add("img", "Dibujar: tu texto tal cual; sin texto te da la plantilla con negativo")
            add("help", "Explicación de todos los comandos")
            add("stats", "Modelo, dónde corre (CPU/GPU/NPU) y memoria")
            add("bench", "Medir la velocidad del modelo de texto")
            add("reset", "Borrar historial y resumen")
            add("clear", "Borrar mensajes recientes, conservar resumen")
            add("compact", "Resumir ahora la conversación")
            add("recommend", "Modelos recomendados para tu teléfono")
            add("ls_models", "Modelos descargados")
            add("stop", "Apagar el servidor LATAS")
            val body = JSONObject().put("commands", cmds).toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("https://api.telegram.org/bot$botToken/setMyCommands").post(body).build()
            client.newCall(req).execute().use { }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo registrar el menú de comandos: ${t.message}")
        }
    }

    private fun sendTelegramMessage(chatId: Long, text: String): Int? {
        return try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("text", text.take(4000))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/sendMessage")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optBoolean("ok", false)) {
                    json.getJSONObject("result").getInt("message_id")
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun editTelegramMessage(chatId: Long, messageId: Int, text: String): Boolean {
        return try {
            val payload = JSONObject().apply {
                put("chat_id", chatId)
                put("message_id", messageId)
                put("text", text.take(4000))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/editMessageText")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        pollingJob?.cancel()
        workerJob?.cancel()
        // An open image session holds the image model (the service unloads the text model itself when it stops).
        if (imageSession) { imageSession = false; kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { imageGenerator.release() } }
    }
}
