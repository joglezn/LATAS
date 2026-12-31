// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.L10n
import com.localai.latas.tr
import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.llama.ModelManager
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.voice.SpeechEngine

class CommandProcessor(
    private val memoryManager: AdvancedMemoryManager,
    private val modelManager: ModelManager,
    private val llamaClient: LlamaApiClient,
    private val speechEngine: SpeechEngine,
    /** Device temperature state, e.g. "normal" or "moderado"; a hot phone throttles and skews /bench. */
    private val thermalStatus: () -> String = { tr("unknown", "desconocido") },
    /** NPU XL sampling schedule setting (1 = AYS, 2 = uniform) and its setter, shared with the checkbox in the app. */
    private val imageSchedule: () -> Int = { 1 },
    private val setImageSchedule: (Int) -> Unit = {},
    private val serviceCallback: () -> Unit
) {
    suspend fun processCommand(sessionId: String, text: String): String {
        val command = text.trim().lowercase()
        return when {
            command.startsWith("/reset") -> {
                memoryManager.deleteFullSession(sessionId)
                tr("🔄 Session fully reset.", "🔄 Sesión reseteada por completo.")
            }
            command.startsWith("/clear") -> {
                memoryManager.clearRecentHistory(sessionId)
                tr("🧹 Recent history cleared (summary kept).", "🧹 Historial reciente limpiado (resumen conservado).")
            }
            command.startsWith("/compact") -> {
                val ok = memoryManager.forceCompactHistory(sessionId)
                if (ok) tr("🗜️ Context compacted.", "🗜️ Contexto compactado.") else tr("ℹ️ Not enough messages to compact.", "ℹ️ No hay suficientes mensajes para compactar.")
            }
            command.startsWith("/sched") && com.localai.latas.BuildConfig.EDITION_PLAY -> tr("ℹ️ /sched is not available in this edition.", "ℹ️ /sched no está disponible en esta edición.")
            command.startsWith("/sched") -> {
                val arg = command.removePrefix("/schedule").removePrefix("/sched").trim()
                when (arg) {
                    "ays" -> { setImageSchedule(1); tr("✅ NPU XL schedule: AYS (Align Your Steps). Applies from the next picture; /img … --sched uniform overrides it once.", "✅ Calendario de NPU XL: AYS (Align Your Steps). Se aplica desde la próxima imagen; /img … --sched uniform lo cambia solo esa vez.") }
                    "uniform" -> { setImageSchedule(2); tr("✅ NPU XL schedule: uniform (evenly spaced timesteps). Applies from the next picture; /img … --sched ays overrides it once.", "✅ Calendario de NPU XL: uniforme (pasos espaciados por igual). Se aplica desde la próxima imagen; /img … --sched ays lo cambia solo esa vez.") }
                    else -> {
                        val now = if (imageSchedule() == 2) "uniform" else "AYS"
                        tr("NPU XL schedule now: $now. Change it with /sched ays or /sched uniform (AYS: fine detail and focus on the subject; uniform: a more neutral look). The same switch is in the app.", "Calendario de NPU XL ahora: $now. Cámbialo con /sched ays o /sched uniform (AYS: buen detalle y foco en el sujeto; uniform: aspecto más neutro). El mismo interruptor está en la app.")
                    }
                }
            }
            command.startsWith("/stats") -> {
                val loaded = if (llamaClient.isLoaded()) tr("Yes (active in RAM)", "Sí (Activo en RAM)") else tr("No", "No")
                val vision = if (llamaClient.isVisionLoaded()) tr("Active (mmproj loaded)", "Activa (mmproj cargado)") else tr("Inactive", "Inactiva")
                val voice = if (speechEngine.isLoaded()) tr("Active (${speechEngine.label} loaded)", "Activo (${speechEngine.label} cargado)") else tr("Inactive", "Inactivo")
                tr("📊 LATAS status:\n- Build: ${com.localai.latas.BuildConfig.TEST_BUILD} (${if (com.localai.latas.BuildConfig.EDITION_PLAY) "play" else "github"})\n- LLM model: $loaded\n- Running on: ${llamaClient.backendInfo()}\n- Memory: ${memoryManager.describe(sessionId)}\n- Vision: $vision\n- Voice: $voice\n- Context: ${llamaClient.contextSize()} tokens (2 GB reserve)",
                    "📊 Estado LATAS:\n- Versión: ${com.localai.latas.BuildConfig.TEST_BUILD} (${if (com.localai.latas.BuildConfig.EDITION_PLAY) "play" else "github"})\n- Modelo LLM: $loaded\n- Ejecución: ${llamaClient.backendInfo()}\n- Memoria: ${memoryManager.describe(sessionId)}\n- Visión: $vision\n- Voz: $voice\n- Contexto: ${llamaClient.contextSize()} tokens (Reserva 2 GB)")
            }
            command.startsWith("/bench") -> {
                if (!llamaClient.isLoaded()) return tr("⚠️ No model is loaded.", "⚠️ No hay ningún modelo cargado.")
                val before = thermalStatus()
                llamaClient.bench().fold(
                    onSuccess = { line ->
                        tr("⏱️ Benchmark (512 prompt tokens + 64 generated)\n" +
                            "- Running on: ${llamaClient.backendInfo()}\n" +
                            "- CPU features: ${com.localai.latas.image.NpuSupport.cpuFeatures()}\n" +
                            "- $line\n" +
                            "- Phone temperature: $before → ${thermalStatus()}\n" +
                            "To compare GPU and CPU, repeat it with the phone cold and the GPU switch changed.",
                            "⏱️ Benchmark (512 tokens de prompt + 64 generados)\n" +
                            "- Ejecución: ${llamaClient.backendInfo()}\n" +
                            "- Características de la CPU: ${com.localai.latas.image.NpuSupport.cpuFeatures()}\n" +
                            "- $line\n" +
                            "- Temperatura del teléfono: $before → ${thermalStatus()}\n" +
                            "Para comparar GPU y CPU, repítelo con el teléfono frío y el interruptor de GPU cambiado.")
                    },
                    onFailure = { tr("⚠️ Benchmark failed: ${it.message}", "⚠️ Benchmark fallido: ${it.message}") }
                )
            }
            command.startsWith("/recommend") || command.startsWith("/modelos") -> {
                modelManager.getRecommendations()
            }
            command.startsWith("/ls_models") -> {
                modelManager.getModelsReport()
            }
            command.startsWith("/rm_model ") -> {
                val name = text.removePrefix("/rm_model ").trim()
                modelManager.deleteModel(name)
            }
            command.startsWith("/stop") -> {
                serviceCallback.invoke()
                tr("🛑 Shutting down the LATAS server...", "🛑 Apagando servidor LATAS...")
            }
            command.startsWith("/help") || command.startsWith("/start") -> HELP_MARKER
            else -> tr("⚠️ Unknown command. Type /help to see them all.", "⚠️ Comando desconocido. Escribe /help para ver todos.")
        }
    }

    fun isCommand(text: String): Boolean = text.trim().startsWith("/")

    companion object {
        /** Returned for /help: the bot sends [HELP_HTML] instead (Telegram HTML, with collapsible sections). */
        const val HELP_MARKER = "\u0000help"

        /**
         * What every command does, as Telegram HTML: each group is an expandable quote (tap to open),
         * so the list stays short now that there are many commands.
         */
        /** The help in the phone's language (English by default). */
        val HELP_HTML: String get() = PlayText.clean(if (L10n.isSpanish()) HELP_HTML_ES else HELP_HTML_EN)

        private val HELP_HTML_EN = """📖 <b>LATAS commands</b>
Tap each group to see what each command does.

🎨 <b>Images</b>
<blockquote expandable><b>/image &lt;description&gt;</b>
The text model turns your idea into a (more detailed) English prompt and draws it.
E.g.: <code>/image an astronaut cat</code>

<b>/img &lt;prompt&gt;</b>
Draws EXACTLY what you write, without rewriting it. If you pick it from Telegram's menu or send it with no text, the bot answers with a <b>template ready to copy</b> (with a negative already filled in). Options:
• <code>| negative</code>: what you do not want (added to the default one, which already covers bad anatomy and objects you did not ask for; nothing about style is added: anime, cartoon or photo come out as you write)
• <code>--n 1-10</code>: variants (each one takes its time)
• <code>--seed N</code>: repeat a picture
• <code>--refine</code>: one extra general improvement pass (+25 % time). <code>--refine N</code> or <code>--refine xN</code> (1-20): N passes, each from a slightly lower noise level (the first repaints more, the last ones only polish). Each pass adds another +25 %, so x20 takes about 6 times longer than no refine; NPU models only. More passes is not always better: with many, the picture can get soft
• <code>--x4</code>: upscale to 2048 px (sent as a file)
• <code>--sched ays</code> / <code>--sched uniform</code>: (NPU XL) sampling schedule. AYS (default): Align Your Steps, fine detail and focus on the subject; uniform: evenly spaced timesteps, a more neutral look
• <code>--noup</code>: no upscaling (512 px)
• <code>--free</code>: without the default rules
• <code>--cfg X</code>: (RV/DS/Z) guidance 1-4; with 1.5-2 the negative prompt counts (better anatomy), twice the time
• <code>--size N</code>: (RV/DS/Z) size 512-1024
• <code>--gpu</code> / <code>--cpu</code>: draw on the GPU or the CPU this time (RV/DS/Z). By default the app's "Draw on the GPU" check box decides (separate from the text GPU); Z-Image always uses the GPU, except with <code>--cpu</code>
• <code>--strength 0.1-1</code>: only with a photo, see "Photos"
• <code>--keep X</code> / <code>--only X</code> / <code>--raw</code> / <code>--scale</code> / <code>--at</code> / <code>--flip</code> / <code>--view</code> / <code>--ghost</code> / <code>--judge</code>: (photo) masks, see "Masks"
• <code>--face keep</code> / <code>--face free</code> / <code>--face 0.5</code>: (photo, NPU models) keep the faces of the photo, let them change, or in between (0.5 = the face keeps its identity early on, then adapts: same person, a bit different); without it they are kept unless your text talks about the face
• <code>--vary</code>: adds a random angle, light, weather and palette to the prompt, so the same request does not always give the same picture. <code>/image</code> with Z-Image already does it by itself (<code>--novary</code> in /img turns it off): Z-Image Turbo is a distilled model that hardly varies with the seed
• <code>--nocache</code>: (Z) without the step cache, which is on by default
• <code>--steps N</code>: sampling steps (RV/DS 2-10, default 5/6; Z 2-12, default 5; NPU XL 2-16, default 6; other NPU 8-50). More steps, more detail and more time
By default: no invented or floating objects, and proportions consistent with the style you ask for (anime anatomy in an anime, a dragon's in a dragon, a believable muscular body…). Realistic human proportions are only required in photographic requests. <code>--free</code> turns everything off.
Pictures are upscaled to 1024 px with Real-ESRGAN on the NPU.
E.g.: <code>/img red fox, snow, 85mm photo | blurry --n 3 --refine x4</code></blockquote>
<blockquote expandable><b>/sched</b> [ays|uniform]
NPU XL sampling schedule, saved and applied from the next picture (no restart). <b>ays</b> (default): Align Your Steps, fine detail and focus on the subject; <b>uniform</b>: evenly spaced timesteps, a more neutral look. With no argument it shows the current one. The same switch is in the app ("Images" section), and <code>/img … --sched ays|uniform</code> overrides it for a single request.
E.g.: <code>/sched uniform</code></blockquote>

📷 <b>Photos: analyse, vary and video</b>
<blockquote expandable>Send a <b>photo</b> (as a normal Telegram photo, not as a file) and what you write in the <b>caption</b> decides what happens:

• <b>No command</b> (or a question): the vision model looks at it and answers. A vision model is needed (Qwen3-VL, Qwen3.5, Gemma 4).
• <b>/img or /image</b> + description: draws a variation from your photo (image to image). E.g.: <code>/img same scene at night, rain --strength 0.6</code>
  – <code>--strength 0.1-1</code> (default 0.6): how far it may move away from your photo. 0.3 = small changes (light, colour, style); 0.6 = keeps the composition but changes a lot; 0.9 = almost a new picture. The higher, the more steps and time.
  – A nearly square photo is cut to a centred square; a wide or tall one is drawn whole between two blurred bands that are cut off afterwards, so the picture has the shape of your photo and nothing of it is lost.
  – <b>It is not an exact edit</b>: you cannot ask "take his hat off". It is a variation guided by your text; it may change more than you want. If you do not like it, try another strength or <code>--seed</code>.
  – <b>Masks</b>: <code>--keep X</code> / <code>--only X</code>, see "Masks" below.
  – Works with DreamShaper XL and Z-Image (CPU/GPU) and with the NPU models (SD 1.5, SD 2.1, DreamShaper 8, NPU XL). With the NPU ones (including NPU XL) a small image encoder (≈ 42 MB; 55-80 MB for NPU XL, one per picture size) is downloaded once and only loaded when you send a photo.
• <b>/video</b> + what should happen: the photo is the first frame and it is animated (see "Video"). E.g.: <code>/video the boat sails towards the storm</code>
• <b>/videop</b> (with or without a topic): presentation about the photo: the vision model describes it and the video is about it; with <code>/videop the topic</code> it is about the topic and the photo is the cover. The photo is always slide 1, not drawn. With <code>--base</code> it is also the starting point of the other pictures (keeps colours and composition). Without a topic a vision model is needed.</blockquote>

🎭 <b>Masks: keep something, or change only a part</b>
<blockquote expandable>With a photo, <code>--keep X</code> and <code>--only X</code> tell the bot WHERE to change. The bot finds X in your photo on the phone and pastes the result with that mask. Write them in the <b>caption</b> of the photo, after the text and before the other options.

• <code>--keep X</code>: X is kept from your photo and everything else is redrawn. To put an object somewhere else: <code>/img a red car on a mountain road at sunset --keep car --strength 0.75</code> (default strength with --keep: 0.75). After pasting, a second, light pass of the model settles the object into the scene (light, contact, shadow) and part of the original object is put back to keep its details; it takes about twice as long. <code>--noblend</code> skips it, <code>--blend 0.3</code> sets its strength (0.1-0.7).
• <code>--only X</code>: only X changes; the rest stays exactly as in the photo. To change a person without touching the background or the face: <code>/img muscular, athletic body --only body --strength 0.6</code> (default strength: 0.6).

<b>What X can be</b>: <code>person</code>, <code>face</code>, <code>hair</code>, <code>head</code> (face and hair), <code>skin</code>, <code>body</code> (skin and clothes, without face or hair), <code>clothes</code>; <code>car</code>, <code>bus</code>, <code>bicycle</code>, <code>motorbike</code>, <code>boat</code>, <code>aeroplane</code>, <code>train</code>, <code>cat</code>, <code>dog</code>, <code>horse</code>, <code>cow</code>, <code>sheep</code>, <code>bird</code>, <code>bottle</code>, <code>chair</code>, <code>sofa</code>, <code>table</code>, <code>plant</code>, <code>tv</code>; or <code>main</code> (or <code>subject</code>) for the main thing in the middle of the photo (a camera, a lamp, anything not in the list): <code>--keep main</code>. In Spanish the options are also accepted as <code>--conservar</code> and <code>--solo</code>, and the names in Spanish or English. Join several with +: <code>--only body + hair</code>.

<b>Good to know</b>
• The first time, three small models (≈ 25 MB in all) are downloaded from Google's public model storage; after that it works offline. Your photo never leaves the phone.
• If X is not in the photo, or it covers all of it, the bot says so before drawing anything.
• With --keep, describe the NEW SCENE, not the kept object ("mountain at sunset", not "police car on a mountain"): the bot erases the object from the picture it starts from, adds its name to the negative and cuts its name out of your text (the result line shows the text it used). The kept object keeps the pose and size it has in the photo.
• With --keep, a strength of 0.7-0.8 changes the surroundings while the scene still follows the layout of your photo (higher values lose the ground under the object); with --only, a middle one (0.5-0.7) changes the part without losing it.
• It is not real relighting: the kept part can still look cut out. Try another seed or a prompt that names the light ("at sunset, warm light").
• It works in the Telegram chat and in the in-app chat, in both editions, and with all the image models that accept a photo.</blockquote>

🎭 <b>Masks (2): size, place, mirror, other view, light</b>
<blockquote expandable>• <code>--scale 0.6</code> (with --keep): size of the kept object (0.2-1.5; 1 = as in the photo). It scales around its feet. <code>--at left</code> / <code>right</code> / <code>center</code> / <code>far</code> / <code>near</code> (also together: <code>--at left near</code>) or <code>--at 0.3,0.8</code> (x, y of its feet, as fractions of the picture) moves it. Example: <code>/img snowy mountain road --keep main --scale 0.6 --at right near</code>. Describe a surface for it to stand on (road, ledge) in the text.
• <code>--flip</code> (with --keep): mirrors the kept object so it faces the other way.
• <code>--view front</code> (with --keep, EXPERIMENTAL): draws the kept object AGAIN from another side: <code>front</code>, <code>back</code>, <code>left</code>, <code>right</code>, <code>3/4</code> or <code>top</code>. It is a new drawing, not a 3D reconstruction: the type and colour will be alike, but details (lettering, lights, plate) will differ. Say what it is with <code>--as "white police SUV"</code> (if you do not, the bot uses what it recognised, like "car"). It starts from the object alone at a high strength, cuts the new drawing out and puts it where the old one was, with the same height; then <code>--scale</code>, <code>--at</code> and <code>--flip</code> apply to it. It adds one more drawing (about 15 s more on the NPU). Example: <code>/img snowy mountain road at sunset --keep main --view front --as "white police SUV"</code>
• <code>--ghost</code> (with --keep, experimental): before drawing the scene, a soft blurred silhouette of the object (at its final size and place) is put in the picture it starts from, so the road, the perspective and the shadows form around it instead of being invented blind. It can also make the model draw the object itself; compare with and without.
• <code>--judge</code> (with --keep, experimental): after pasting, the vision model looks at the result and says if the object is too big, too small or right for the surroundings; the bot rescales it (x0.75 or x1.3, up to twice) and shows what it decided. It needs the text model with vision loaded at that moment (it is skipped, with a note, if memory forced it out) and its opinion is not always right.
• <code>--raw</code> (with --keep): paste the kept part as it is. Without it, the kept part is nudged towards the light and colour of the new surroundings and gets a soft contact shadow.</blockquote>

💡 <b>Without commands</b>
<blockquote expandable>• Just write and the model chats; it remembers the conversation (with an automatic summary).
• <b>Voice note</b>: it transcribes it and answers.
• <b>Draw without a command</b>: "draw an astronaut cat", "make me a picture of…", "dibuja un gato…" are the same as /image.
• <b>Search without a command</b>: "search the web for…" is the same as /web; with automatic search, also when the question is about current events.</blockquote>

🧭 <b>Which image model to pick</b> (in the LATAS app → "Images")
<blockquote expandable>• <b>NPU SD 2.1 or DreamShaper 8</b>: a few seconds per picture, 512 px (upscaled to 1024). The best option to try things and for videos with many slides. DreamShaper 8 should draw better faces and hands; compare them with the same prompt. SD 1.5 is the fastest and the weakest. Only on Snapdragon phones with a compatible NPU.
• <b>RealVisXL Lightning</b> ("RealVis (people)"): photorealistic, the best of the CPU/GPU ones for people and faces; 768 px, 5 steps, several minutes per picture. The NPU models and DreamShaper tend towards an illustration/anime look.
• <b>Z-Image Turbo</b>: the best anatomy and quality, the slowest (with the GPU on, much less than on the CPU).
• <b>DreamShaper XL Turbo</b>: good quality on the CPU, 768 px, a licence that allows commercial use.
• <b>NPU XL</b> (DreamShaper XL on the NPU, 3.7 GB, only on supported Snapdragons): 768 px, 6 steps by default, speed on a phone not measured yet; the schedule can be changed with /sched. <b>NPU XL hands</b>: the same with a "nice hands" LoRA merged in (it reduced tangled arms in some hug pictures; hands stay a weak point).
• <b>NPU XL 1024 (experimental)</b>: the same weights at 1024 px (about 1.8 times more pixels per face), for every supported Snapdragon (only the 8 Gen 2 build has been run on a phone). On a Galaxy Z Fold 5 one picture took about 21 s (6 steps, 2.4 s per step); other phones and longer use are untested, so it may be slow or fail to load.
• The NPU models write better with short English prompts, as tags; the bot already rewrites them that way with /image.
• The fast models draw faces and hands badly up close: videos avoid close-ups of them.</blockquote>

🎬 <b>Video</b>
<blockquote expandable><b>/video &lt;idea&gt;</b>
A short, silent video with <b>few frames per second</b>. The text model plans a sequence of pictures of the same scene that change little from one to the next (the subject moves, the camera gets closer, the light changes); the image model draws the first one and each of the following ones starting from the previous one (image to image, same seed), and they are joined with cross-fades so it looks smooth (10 fps playback). It is like stop-motion, not a real video.
• <code>--sec 2-10</code>: duration (default 4 s)
• <code>--fps 1-4</code>: pictures drawn per second (default 2). More fps = smoother but more pictures to draw (4 s at 2 fps = 8 pictures)
• <code>--strength 0.2-0.9</code>: how much each picture changes from the previous one (default 0.55): low = smooth movement but the scene hardly advances; high = more movement but coherence is lost
With a photo and <code>/video</code> in the caption, the photo is the first frame. With an NPU model it takes a few minutes (it needs the NPU image encoder, one-time download); with the CPU ones, several minutes per picture: better an NPU model. It avoids close-up faces and hands.
E.g.: <code>/video a boat sailing towards a storm --sec 6 --fps 2</code>

<b>/videop &lt;topic&gt;</b> (presentation)
Video presentation: the text model plans the slides (title, text and which picture to show) and the image model draws each one. An MP4 without audio is sent, each slide lasting as long as it takes to read it.
• <code>--slides 2-12</code>: fix the number of slides (without it the model decides from the topic, 4-10)
• <code>--sec 4-15</code>: fix the seconds per slide (without it each one lasts as long as its text takes to read, 5-15 s)
E.g.: <code>/videop history of coffee --slides 8 --sec 6</code>
With the content already prepared, write it yourself after the command (so the text model does not invent it):
<code>/videop --sec 6
GENERAL_TITLE: Coffee
VISUAL_STYLE: flat illustration
SLIDE 1
TITLE: Origin
TEXT: Coffee was born in Ethiopia.
IMAGE: coffee plant, green hills
SLIDE 2
…</code>
VISUAL_STYLE and IMAGE are optional: if IMAGE is missing the text model writes it. (The Spanish words DIAPOSITIVA, TITULO, TEXTO, IMAGEN, TITULO_GENERAL and ESTILO_VISUAL also work.)
With an NPU model it takes a few minutes; with the CPU ones, several minutes per slide.</blockquote>

🔎 <b>Internet</b>
<blockquote expandable><b>/web &lt;query&gt;</b>
Searches the internet (DuckDuckGo, or Wikipedia if it fails), reads the first pages and the model answers citing the sources. You can also write "search the web for …".
With "Search the web when needed" on in the app, the bot searches by itself: if the question is about something current (today, price, news, results, the weather…) or, for other questions, if the model decides it needs to.
Only the query and the pages opened leave the phone; the answer is written by the local model.
E.g.: <code>/web petrol price today in Spain</code></blockquote>

💬 <b>Conversation and memory</b>
<blockquote expandable><b>/reset</b>: deletes everything: history and summary.
<b>/clear</b>: deletes the recent messages but keeps the summary.
<b>/compact</b>: summarises the conversation now to free up context.</blockquote>

📊 <b>Status and speed</b>
<blockquote expandable><b>/stats</b>: loaded model, where it runs (CPU/GPU/NPU), memory, vision and voice.
<b>/bench</b>: measures the model's speed (512 prompt tokens + 64 generated).</blockquote>

📦 <b>Models</b>
<blockquote expandable><b>/recommend</b>: recommended models for your phone.
<b>/ls_models</b>: downloaded models and their size.
<b>/rm_model &lt;name&gt;</b>: deletes a downloaded model.</blockquote>

🛑 <b>Server</b>
<blockquote expandable><b>/report [note]</b>: reports the last answer, picture or video (kept only on the phone; the app → Advanced → Reports lets you send it to the developer).
<b>/cita question</b> (also /quote): shows the passages of your documents that match, with their sources, without running the model: instant, and nothing can be made up.
<b>/docs question</b> (or start the message with <b>docs:</b>): answers only from your offline documents, even if "Answer using my documents" is off, and says so when they have nothing on it (no guessing, no web search).
<b>/source N</b>: after an answer that used your documents, sends the page where piece N (shown under the answer) is, with the passage. In the in-app chat, tap the source line instead.
<b>/stop</b>: shuts down the LATAS server on the phone (you have to start it again from the app).
<b>/help</b>: this help.</blockquote>

⚖️ <b>Licences</b>: in the app, "Licences and notices". Each model keeps its own licence; some restrict commercial use.
📜 LATAS by Jorge González Núñez (joglezn) · AGPL-3.0 · https://github.com/joglezn/LATAS · closed commercial use: contact the author first
"""

        private val HELP_HTML_ES = """📖 <b>Comandos de LATAS</b>
Toca cada grupo para ver qué hace cada comando.

🎨 <b>Imágenes</b>
<blockquote expandable><b>/image &lt;descripción&gt;</b>
El modelo de texto convierte tu idea en un prompt en inglés (más detallado) y la dibuja.
Ej: <code>/image un gato astronauta</code>

<b>/img &lt;prompt&gt;</b>
Dibuja EXACTAMENTE lo que escribes, sin reescribirlo. Si lo eliges del menú de Telegram o lo envías sin texto, el bot te contesta con una <b>plantilla lista para copiar</b> (con un negativo ya puesto). Opciones:
• <code>| negativo</code>: lo que no quieres (se suma al de serie, que ya cubre malas anatomías y objetos que no pediste; no se añade nada de estilo: anime, cartoon o foto salen según lo que escribas)
• <code>--n 1-10</code>: variantes (cada una tarda lo suyo)
• <code>--seed N</code>: repetir una imagen
• <code>--refine</code>: una pasada extra de mejora general (+25 % de tiempo). <code>--refine N</code> o <code>--refine xN</code> (1-20): N pasadas, cada una desde un nivel de ruido algo menor (la primera repinta más, las últimas solo pulen). Cada pasada suma otro +25 %, así que x20 tarda unas 6 veces más que sin refine; solo en los modelos NPU. Más pasadas no es siempre mejor: con muchas la imagen puede quedar blanda
• <code>--x4</code>: ampliar a 2048 px (se envía como archivo)
• <code>--sched ays</code> / <code>--sched uniform</code>: (NPU XL) calendario de muestreo. AYS (por defecto): Align Your Steps, buen detalle y foco en el sujeto; uniform: pasos espaciados por igual, aspecto más neutro
• <code>--noup</code>: sin ampliar (512 px)
• <code>--free</code>: sin las reglas por defecto
• <code>--cfg X</code>: (RV/DS/Z) guía 1-4; con 1.5-2 cuenta el prompt negativo (mejor anatomía), el doble de tiempo
• <code>--size N</code>: (RV/DS/Z) tamaño 512-1024
• <code>--gpu</code> / <code>--cpu</code>: dibuja en la GPU o en la CPU esta vez (RV/DS/Z). Por defecto manda la casilla «Dibujar en la GPU» de la app (independiente de la GPU del texto); Z-Image usa la GPU siempre, salvo con <code>--cpu</code>
• <code>--strength 0.1-1</code>: solo con una foto, ver «Fotos»
• <code>--keep X</code> / <code>--only X</code> / <code>--raw</code> / <code>--scale</code> / <code>--at</code> / <code>--flip</code> / <code>--view</code> / <code>--ghost</code> / <code>--judge</code>: (foto) máscaras, ver «Máscaras»
• <code>--face keep</code> / <code>--face free</code> / <code>--face 0.5</code>: (foto, modelos NPU) conserva las caras de la foto, deja que cambien, o algo intermedio (0.5 = la cara mantiene su identidad al principio y luego se adapta: la misma persona, algo distinta); sin esto se conservan salvo que tu texto hable de la cara
• <code>--vary</code>: añade al azar ángulo, luz, clima y paleta al prompt, para que la misma petición no dé siempre la misma imagen. <code>/image</code> con Z-Image ya lo hace solo (<code>--novary</code> en /img lo desactiva): Z-Image Turbo es un modelo destilado que apenas varía con la semilla
• <code>--nocache</code>: (Z) sin la caché de pasos, que está activada por defecto
• <code>--steps N</code>: pasos de muestreo (RV/DS 2-10, por defecto 5/6; Z 2-12, por defecto 5; NPU XL 2-16, por defecto 6; otros NPU 8-50). Más pasos, más detalle y más tiempo
Por defecto: sin objetos inventados ni flotantes, y proporciones coherentes con el estilo que pidas (anatomía de anime en un anime, de dragón en un dragón, un cuerpo musculoso creíble…). Las proporciones humanas realistas solo se exigen en peticiones fotográficas. <code>--free</code> lo desactiva todo.
Las imágenes se amplían a 1024 px con Real-ESRGAN en el NPU.
Ej: <code>/img red fox, snow, 85mm photo | blurry --n 3 --refine x4</code></blockquote>
<blockquote expandable><b>/sched</b> [ays|uniform]
Calendario de muestreo de NPU XL, guardado y aplicado desde la próxima imagen (sin reiniciar). <b>ays</b> (por defecto): Align Your Steps, buen detalle y foco en el sujeto; <b>uniform</b>: pasos espaciados por igual, aspecto más neutro. Sin argumento muestra el actual. El mismo interruptor está en la app (sección «Imágenes»), y <code>/img … --sched ays|uniform</code> lo cambia solo en esa petición.
Ej: <code>/sched uniform</code></blockquote>

📷 <b>Fotos: analizar, variar y vídeo</b>
<blockquote expandable>Envía una <b>foto</b> (como foto normal de Telegram, no como archivo) y lo que escribas en el <b>pie</b> decide qué hace:

• <b>Sin comando</b> (o con una pregunta): el modelo con visión la mira y responde. Hace falta un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4).
• <b>/img o /image</b> + descripción: dibuja una variación a partir de tu foto (imagen a imagen). Ej: <code>/img misma escena de noche, lluvia --strength 0.6</code>
  – <code>--strength 0.1-1</code> (por defecto 0.6): cuánto puede alejarse de tu foto. 0.3 = cambios pequeños (luz, color, estilo); 0.6 = conserva la composición pero cambia mucho; 0.9 = casi una imagen nueva. Cuanto más alto, más pasos y más tiempo.
  – Una foto casi cuadrada se recorta a un cuadrado centrado; una apaisada o vertical se dibuja entera entre dos bandas borrosas que luego se recortan, así la imagen tiene la forma de tu foto y no se pierde nada de ella.
  – <b>No es una edición exacta</b>: no se puede pedir «quítale el sombrero». Es una variación guiada por tu texto; puede cambiar más de lo que quieres. Si no gusta, prueba otra fuerza o <code>--seed</code>.
  – <b>Máscaras</b>: <code>--keep X</code> / <code>--only X</code>, ver «Máscaras» más abajo.
  – Funciona con DreamShaper XL y Z-Image (CPU/GPU) y con los modelos NPU (SD 1.5, SD 2.1, DreamShaper 8, NPU XL). Con los NPU (también NPU XL) se descarga una vez un pequeño codificador de imagen (≈ 42 MB; 55-80 MB en NPU XL, uno por tamaño de imagen) que solo se carga cuando envías una foto.
• <b>/video</b> + lo que debe pasar: la foto es el primer fotograma y se anima (ver «Vídeo»). Ej: <code>/video el barco avanza hacia la tormenta</code>
• <b>/videop</b> (con o sin tema): presentación sobre la foto: el modelo con visión la describe y el vídeo trata de ella; con <code>/videop el tema</code> trata del tema y la foto es la portada. La foto es siempre la diapositiva 1, sin dibujarla. Con <code>--base</code> también es el punto de partida de las demás imágenes (conserva colores y composición). Sin tema hace falta un modelo con visión.</blockquote>

🎭 <b>Máscaras: conservar algo, o cambiar solo una parte</b>
<blockquote expandable>Con una foto, <code>--keep X</code> y <code>--only X</code> dicen al bot DÓNDE cambiar. El bot encuentra X en tu foto, en el teléfono, y pega el resultado con esa máscara. Escríbelos en el <b>pie</b> de la foto, después del texto y antes de las demás opciones.

• <code>--keep X</code>: X se conserva de tu foto y todo lo demás se redibuja. Para poner un objeto en otro sitio: <code>/img un coche rojo en una carretera de montaña al atardecer --keep coche --strength 0.75</code> (fuerza por defecto con --keep: 0.75). Tras pegar, una segunda pasada suave del modelo asienta el objeto en la escena (luz, contacto, sombra) y se devuelve parte del objeto original para conservar sus detalles; tarda cerca del doble. <code>--noblend</code> la omite, <code>--blend 0.3</code> fija su fuerza (0.1-0.7).
• <code>--only X</code>: solo cambia X; el resto queda exactamente como en la foto. Para cambiar a una persona sin tocar el fondo ni la cara: <code>/img cuerpo musculoso, atlético --only cuerpo --strength 0.6</code> (fuerza por defecto: 0.6).

<b>Qué puede ser X</b>: <code>persona</code>, <code>cara</code>, <code>pelo</code>, <code>cabeza</code> (cara y pelo), <code>piel</code>, <code>cuerpo</code> (piel y ropa, sin cara ni pelo), <code>ropa</code>; <code>coche</code>, <code>autobús</code>, <code>bicicleta</code>, <code>moto</code>, <code>barco</code>, <code>avión</code>, <code>tren</code>, <code>gato</code>, <code>perro</code>, <code>caballo</code>, <code>vaca</code>, <code>oveja</code>, <code>pájaro</code>, <code>botella</code>, <code>silla</code>, <code>sofá</code>, <code>mesa</code>, <code>planta</code>, <code>tv</code>; o <code>principal</code> (o <code>sujeto</code>) para lo principal del centro de la foto (una cámara, una lámpara, cualquier cosa que no esté en la lista): <code>--keep principal</code>. Las opciones también se aceptan como <code>--conservar</code> y <code>--solo</code>, y los nombres en español o en inglés. Une varias con +: <code>--only cuerpo + pelo</code>.

<b>Conviene saber</b>
• La primera vez se descargan tres modelos pequeños (≈ 25 MB en total) del almacén público de modelos de Google; después funciona sin conexión. Tu foto nunca sale del teléfono.
• Si X no está en la foto, o la ocupa entera, el bot lo dice antes de dibujar nada.
• Con --keep, describe la ESCENA NUEVA, no el objeto conservado («montaña al atardecer», no «coche de policía en una montaña»): el bot borra el objeto de la imagen de partida, añade su nombre al negativo y quita su nombre de tu texto (la línea del resultado muestra el texto que usó). El objeto conservado mantiene la postura y el tamaño que tiene en la foto.
• Con --keep, una fuerza de 0.7-0.8 cambia el entorno y la escena aún sigue la disposición de tu foto (con valores más altos se pierde el suelo bajo el objeto); con --only, una media (0.5-0.7) cambia la parte sin perderla.
• No es reiluminar de verdad: la parte conservada aún puede verse recortada. Prueba otra semilla o un texto que nombre la luz («al atardecer, luz cálida»).
• Funciona en el chat de Telegram y en el chat de la app, en las dos ediciones, y con todos los modelos de imagen que aceptan una foto.</blockquote>

🎭 <b>Máscaras (2): tamaño, sitio, espejo, otra vista, luz</b>
<blockquote expandable>• <code>--scale 0.6</code> (con --keep): tamaño del objeto conservado (0.2-1.5; 1 = como en la foto). Escala alrededor de sus pies. <code>--at izquierda</code> / <code>derecha</code> / <code>centro</code> / <code>lejos</code> / <code>cerca</code> (también juntos: <code>--at izquierda cerca</code>) o <code>--at 0.3,0.8</code> (x, y de sus pies, como fracciones de la imagen) lo mueve. Ejemplo: <code>/img carretera de montaña con nieve --keep principal --scale 0.6 --at derecha cerca</code>. Describe una superficie donde se apoye (carretera, repisa) en el texto.
• <code>--flip</code> (con --keep): voltea el objeto conservado para que mire al otro lado.
• <code>--view frente</code> (con --keep, EXPERIMENTAL): dibuja el objeto conservado DE NUEVO desde otro lado: <code>frente</code>, <code>atrás</code>, <code>izquierda</code>, <code>derecha</code>, <code>3/4</code> o <code>arriba</code>. Es un dibujo nuevo, no una reconstrucción en 3D: el tipo y el color serán parecidos, pero los detalles (letras, luces, matrícula) serán distintos. Di qué es con <code>--as "SUV de policía blanco"</code> (si no, el bot usa lo que reconoció, como «car»). Parte del objeto solo con una fuerza alta, recorta el dibujo nuevo y lo pone donde estaba el viejo, con la misma altura; después <code>--scale</code>, <code>--at</code> y <code>--flip</code> se aplican a él. Añade un dibujo más (unos 15 s más en el NPU). Ejemplo: <code>/img carretera de montaña con nieve al atardecer --keep principal --view frente --as "SUV de policía blanco"</code>
• <code>--ghost</code> (con --keep, experimental): antes de dibujar la escena, se pone en la imagen de partida una silueta borrosa y suave del objeto (con su tamaño y sitio finales), para que la carretera, la perspectiva y las sombras se formen alrededor de él en vez de inventarse a ciegas. También puede hacer que el modelo dibuje el propio objeto; compara con y sin.
• <code>--judge</code> (con --keep, experimental): tras pegar, el modelo de visión mira el resultado y dice si el objeto se ve demasiado grande, demasiado pequeño o bien para el entorno; el bot lo reescala (x0.75 o x1.3, hasta dos veces) y muestra lo que decidió. Necesita el modelo de texto con visión cargado en ese momento (se omite, con una nota, si la memoria lo sacó) y su opinión no siempre acierta.
• <code>--raw</code> (con --keep): pega la parte conservada tal cual. Sin él, la parte conservada se acerca a la luz y el color del nuevo entorno y recibe una sombra de contacto suave.</blockquote>

💡 <b>Sin comandos</b>
<blockquote expandable>• Escribe normal y el modelo conversa; recuerda la conversación (con resumen automático).
• <b>Nota de voz</b>: la transcribe y responde.
• <b>Dibujar sin comando</b>: «dibuja un gato astronauta», «hazme una imagen de…», «draw a cat…» equivalen a /image.
• <b>Buscar sin comando</b>: «busca en internet…» equivale a /web; con la búsqueda automática, también cuando la pregunta es de actualidad.</blockquote>

🧭 <b>Qué modelo de imagen elegir</b> (en la app LATAS → «Generación de imágenes»)
<blockquote expandable>• <b>NPU SD 2.1 o DreamShaper 8</b>: unos segundos por imagen, 512 px (se amplía a 1024). La mejor opción para probar y para vídeos con muchas diapositivas. DreamShaper 8 debería dibujar mejores caras y manos; compáralos con el mismo prompt. SD 1.5 es el más rápido y flojo. Solo en móviles Snapdragon con NPU compatible.
• <b>RealVisXL Lightning</b> («RealVis (personas)»): fotorrealista, el mejor de los de CPU/GPU para personas y caras; 768 px, 5 pasos, varios minutos por imagen. Los modelos NPU y DreamShaper tienden al estilo ilustración/anime.
• <b>Z-Image Turbo</b>: la mejor anatomía y calidad, el más lento (con la GPU activada, mucho menos que en CPU).
• <b>DreamShaper XL Turbo</b>: buena calidad en CPU, 768 px, licencia que permite uso comercial.
• <b>NPU XL</b> (DreamShaper XL en el NPU, 3,7 GB, solo en Snapdragon compatibles): 768 px, 6 pasos por defecto, velocidad en el móvil aún sin medir; el calendario se cambia con /sched. <b>NPU XL hands</b>: lo mismo con un LoRA «nice hands» fusionado (redujo brazos enredados en algunos abrazos; las manos siguen siendo un punto débil).
• <b>NPU XL 1024 (experimental)</b>: los mismos pesos a 1024 px (unas 1,8 veces más píxeles por cara), para todos los Snapdragon compatibles (solo la versión del 8 Gen 2 se ha probado en un móvil). En un Galaxy Z Fold 5 una imagen tardó unos 21 s (6 pasos, 2,4 s por paso); otros móviles y un uso prolongado sin probar, así que puede ir lenta o no cargar.
• Los modelos NPU escriben mejor con prompts cortos en inglés, en forma de etiquetas; el bot ya los reescribe así con /image.
• Los modelos rápidos dibujan mal caras y manos de cerca: los vídeos evitan primeros planos de ellas.</blockquote>

🎬 <b>Vídeo</b>
<blockquote expandable><b>/video &lt;idea&gt;</b>
Vídeo corto y mudo con <b>pocos fotogramas por segundo</b>. El modelo de texto planifica una secuencia de imágenes de la misma escena que cambian poco de una a la siguiente (el sujeto avanza, la cámara se acerca, cambia la luz); el modelo de imágenes dibuja la primera y cada una de las siguientes partiendo de la anterior (imagen a imagen, misma semilla), y se unen con fundidos para que se vea fluido (10 fps de reproducción). Es como un stop-motion, no un vídeo de verdad.
• <code>--sec 2-10</code>: duración (por defecto 4 s)
• <code>--fps 1-4</code>: imágenes dibujadas por segundo (por defecto 2). Más fps = más fluido pero más imágenes que dibujar (4 s a 2 fps = 8 imágenes)
• <code>--strength 0.2-0.9</code>: cuánto cambia cada imagen respecto a la anterior (por defecto 0.55): bajo = movimiento suave pero la escena casi no avanza; alto = más movimiento pero se pierde coherencia
Con una foto y <code>/video</code> en el pie, la foto es el primer fotograma. Con un modelo NPU tarda unos minutos (necesita el codificador de imagen del NPU, descarga única); con los de CPU, varios minutos por imagen: mejor un modelo NPU. Evita caras y manos de cerca.
Ej: <code>/video un barco que navega hacia una tormenta --sec 6 --fps 2</code>

<b>/videop &lt;tema&gt;</b> (presentación)
Presentación en vídeo: el modelo de texto planifica las diapositivas (título, texto y qué imagen enseñar) y el modelo de imágenes dibuja cada una. Se envía un MP4 sin audio, con cada diapositiva el tiempo de leerla.
• <code>--slides 2-12</code>: fijar el número de diapositivas (sin esto lo decide el modelo según el tema, 4-10)
• <code>--sec 4-15</code>: fijar los segundos por diapositiva (sin esto cada una dura lo que se tarda en leer su texto, 5-15 s)
Ej: <code>/videop historia del café --slides 8 --sec 6</code>
Con el contenido ya preparado, escríbelo tú después del comando (sin que el modelo de texto lo invente):
<code>/videop --sec 6
TITULO_GENERAL: El café
ESTILO_VISUAL: flat illustration
DIAPOSITIVA 1
TITULO: Origen
TEXTO: El café nació en Etiopía.
IMAGEN: coffee plant, green hills
DIAPOSITIVA 2
…</code>
ESTILO_VISUAL e IMAGEN son opcionales: si falta IMAGEN la escribe el modelo de texto.
Con un modelo NPU tarda unos minutos; con los de CPU, varios minutos por diapositiva.</blockquote>

🔎 <b>Internet</b>
<blockquote expandable><b>/web &lt;consulta&gt;</b>
Busca en internet (DuckDuckGo, o Wikipedia si falla), lee las primeras páginas y el modelo responde citando las fuentes. También vale escribir «busca en internet …».
Con «Buscar en internet cuando haga falta» activado en la app, el bot busca solo: si la pregunta habla de algo actual (hoy, precio, noticias, resultados, el tiempo…) o, en otras preguntas, si el modelo decide que lo necesita.
Solo la consulta y las páginas abiertas salen del teléfono; la respuesta la escribe el modelo local.
Ej: <code>/web precio de la gasolina hoy en España</code></blockquote>

💬 <b>Conversación y memoria</b>
<blockquote expandable><b>/reset</b>: borra todo: historial y resumen.
<b>/clear</b>: borra los mensajes recientes pero conserva el resumen.
<b>/compact</b>: resume ahora la conversación para liberar contexto.</blockquote>

📊 <b>Estado y velocidad</b>
<blockquote expandable><b>/stats</b>: modelo cargado, dónde corre (CPU/GPU/NPU), memoria, visión y voz.
<b>/bench</b>: mide la velocidad del modelo (512 tokens de prompt + 64 generados).</blockquote>

📦 <b>Modelos</b>
<blockquote expandable><b>/recommend</b>: modelos recomendados para tu teléfono.
<b>/ls_models</b>: modelos descargados y su tamaño.
<b>/rm_model &lt;nombre&gt;</b>: borra un modelo descargado.</blockquote>

🛑 <b>Servidor</b>
<blockquote expandable><b>/report [nota]</b>: denuncia la última respuesta, imagen o vídeo (se guarda solo en el teléfono; en la app → Avanzado → Denuncias puedes enviarla al desarrollador).
<b>/cita pregunta</b> (también /quote): muestra los pasajes de tus documentos que coinciden, con sus fuentes, sin usar el modelo: instantáneo y sin nada inventado.
<b>/docs pregunta</b> (o empieza el mensaje con <b>docs:</b>): responde solo con tus documentos sin conexión, aunque «Responder usando mis documentos» esté apagado, y avisa si no tienen nada (sin inventar, sin búsqueda web).
<b>/source N</b>: tras una respuesta que usó tus documentos, envía la página donde está el fragmento N (sale bajo la respuesta) con el pasaje. En el chat de la app, pulsa la línea de la fuente.
<b>/stop</b>: apaga el servidor LATAS del teléfono (hay que volver a encenderlo desde la app).
<b>/help</b>: esta ayuda.</blockquote>

⚖️ <b>Licencias</b>: en la app, «Licencias y avisos». Cada modelo conserva su licencia; algunas restringen el uso comercial.
📜 LATAS by Jorge González Núñez (joglezn) · AGPL-3.0 · https://github.com/joglezn/LATAS · uso comercial cerrado: contacta antes con el autor
"""
    }
}
