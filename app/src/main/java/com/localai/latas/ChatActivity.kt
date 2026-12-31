// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Html
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.TypefaceSpan
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.appbar.MaterialToolbar
import com.localai.latas.bot.ContentGuard
import com.localai.latas.bot.InAppChat
import com.localai.latas.bot.ReportStore
import com.localai.latas.db.AppDatabase
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.service.TelegramLlamaService
import com.localai.latas.voice.SpeechEngine
import com.localai.latas.voice.TinyAsrEngine
import com.localai.latas.voice.WhisperEngine
import com.localai.latas.voice.WhisperModelInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The chat screen of the "In-app chat" connection mode: the same bot as in Telegram, without Telegram. */
class ChatActivity : AppCompatActivity() {
    private lateinit var rv: RecyclerView
    private lateinit var et: EditText
    private lateinit var hint: TextView
    private lateinit var btnAttach: MaterialButton
    private val adapter = ChatAdapter()
    private var pendingPhoto: File? = null
    private lateinit var btnMic: MaterialButton
    private var recording = false
    private var recordJob: Job? = null
    private var voiceEngine: SpeechEngine? = null
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording()
        else Toast.makeText(this, tr("The microphone permission is needed to dictate.", "Hace falta el permiso del micrófono para dictar."), Toast.LENGTH_LONG).show()
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                try {
                    File(cacheDir, "attach_${System.currentTimeMillis()}.jpg").also { out ->
                        contentResolver.openInputStream(uri)?.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                    }.takeIf { it.length() > 0 }
                } catch (_: Exception) { null }
            }
            pendingPhoto = f
            btnAttach.text = if (f != null) "📎✓" else "📎"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        InAppChat.init(this)
        ContentGuard.configure(getSharedPreferences("latas_prefs", Context.MODE_PRIVATE))

        findViewById<MaterialToolbar>(R.id.chatToolbar).apply {
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationOnClickListener { finish() }
            setOnMenuItemClickListener {
                if (it.itemId == R.id.action_delete_chat) { confirmDelete(); true } else false
            }
        }
        rv = findViewById(R.id.rvChat)
        et = findViewById(R.id.etChat)
        hint = findViewById(R.id.tvChatHint)
        btnAttach = findViewById(R.id.btnChatAttach)
        rv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rv.adapter = adapter
        findViewById<View>(R.id.btnChatSend).setOnClickListener { send() }
        // Hardware keyboard: Enter sends, Shift+Enter (or Alt+Enter) inserts a new line.
        et.setOnKeyListener { _, keyCode, ev ->
            val isEnter = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!isEnter || ev.isShiftPressed || ev.isAltPressed) false
            else { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) send(); true }
        }
        et.setOnEditorActionListener { _, a, _ -> if (a == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        btnAttach.setOnClickListener { pickPhoto.launch("image/*") }
        findViewById<View>(R.id.btnChatCommands).setOnClickListener { showCommands() }
        btnMic = findViewById(R.id.btnChatMic)
        btnMic.setOnClickListener {
            if (recording) stopRecording()
            else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
            else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }

        lifecycleScope.launch {
            InAppChat.messages.collect { list ->
                adapter.submit(list)
                if (list.isNotEmpty()) rv.scrollToPosition(list.size - 1)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hint.visibility = if (TelegramLlamaService.isRunning) View.GONE else View.VISIBLE
    }

    private fun send() {
        if (!TelegramLlamaService.isRunning) { hint.visibility = View.VISIBLE; return }
        val text = et.text.toString().trim()
        val photo = pendingPhoto
        if (text.isEmpty() && photo == null) return
        InAppChat.send(text, photo)
        photo?.delete()
        pendingPhoto = null
        btnAttach.text = "📎"
        et.setText("")
    }

    // ---- Dictation: the microphone button records, the voice engine chosen in "Voice notes" (Whisper or TinyASR) writes the text in the message box. ----
    private val recordedChunks = ArrayList<ShortArray>()

    private fun startRecording() {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate * 2))
        } catch (_: SecurityException) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            Toast.makeText(this, tr("The microphone could not be opened.", "No se pudo abrir el micrófono."), Toast.LENGTH_LONG).show()
            return
        }
        recording = true
        btnMic.text = "⏹"
        recordedChunks.clear()
        // Prepare the engine while the user speaks (unpacking and loading the model takes a few seconds the first time).
        lifecycleScope.launch { ensureVoiceEngine() }
        recordJob = lifecycleScope.launch(Dispatchers.IO) {
            rec.startRecording()
            var total = 0
            val maxSamples = rate * 300   // five minutes at most
            try {
                while (isActive && recording && total < maxSamples) {
                    val buf = ShortArray(rate / 4)
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) break
                    synchronized(recordedChunks) { recordedChunks.add(if (n == buf.size) buf else buf.copyOf(n)) }
                    total += n
                }
            } finally {
                try { rec.stop() } catch (_: Throwable) {}
                rec.release()
            }
            withContext(Dispatchers.Main) { if (recording) stopRecording() }
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        btnMic.text = "⏳"
        btnMic.isEnabled = false
        val job = recordJob
        lifecycleScope.launch {
            job?.join()
            val pcm = withContext(Dispatchers.Default) {
                val chunks = synchronized(recordedChunks) { recordedChunks.toList().also { recordedChunks.clear() } }
                val out = FloatArray(chunks.sumOf { it.size })
                var i = 0
                for (c in chunks) for (v in c) out[i++] = v / 32768f
                out
            }
            try {
                if (pcm.size < 16000 / 2) {
                    Toast.makeText(this@ChatActivity, tr("Too short: hold on a little longer.", "Muy corto: habla un poco más."), Toast.LENGTH_SHORT).show()
                } else {
                    val engine = ensureVoiceEngine()
                    if (engine == null) {
                        Toast.makeText(this@ChatActivity, tr("The voice model is not available in this build.", "El modelo de voz no está disponible en esta versión."), Toast.LENGTH_LONG).show()
                    } else {
                        val t0 = System.currentTimeMillis()
                        val text = engine.transcribe(pcm).trim()
                        val secs = (System.currentTimeMillis() - t0) / 1000.0
                        if (text.isEmpty()) {
                            Toast.makeText(this@ChatActivity, tr("No clear speech was detected.", "No se detectó voz clara."), Toast.LENGTH_SHORT).show()
                        } else {
                            val cur = et.text.toString()
                            val next = if (cur.isBlank()) text else cur.trimEnd() + " " + text
                            et.setText(next); et.setSelection(next.length); et.requestFocus()
                            val a = "%.1f".format(pcm.size / 16000.0); val b = "%.1f".format(secs)
                            Toast.makeText(this@ChatActivity, tr("${engine.label}: $a s of audio in $b s", "${engine.label}: $a s de audio en $b s"), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (t: Throwable) {
                Toast.makeText(this@ChatActivity, tr("Dictation failed: ${t.message}", "Falló el dictado: ${t.message}"), Toast.LENGTH_LONG).show()
            } finally {
                btnMic.text = "🎤"
                btnMic.isEnabled = true
            }
        }
    }

    /** The engine the user chose under "Voice notes" (TinyASR if its switch is on and this build has it, else Whisper), loaded on first use. */
    private suspend fun ensureVoiceEngine(): SpeechEngine? {
        voiceEngine?.let { return it }
        val prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        val wantTiny = prefs.getBoolean(TelegramLlamaService.PREF_VOICE_TINYASR, false) && TinyAsrEngine.isBundled(this)
        try {
            if (wantTiny) {
                val e = TinyAsrEngine(this)
                if (e.load()) { voiceEngine = e; return e }
            } else {
                val file = WhisperModelInstaller(this).ensureInstalled().getOrNull() ?: return null
                val e = WhisperEngine()
                if (e.loadModel(file.absolutePath)) { voiceEngine = e; return e }
            }
        } catch (_: Throwable) {}
        return null
    }

    override fun onDestroy() {
        recording = false
        try { voiceEngine?.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    /** Puts [snippet] in the message box: a command (starts with "/") replaces what is there; an option (--n 4) is added at the end. */
    private fun insertSnippet(snippet: String) {
        val cur = et.text.toString()
        val next = if (snippet.startsWith("/") || cur.isBlank()) "$snippet " else cur.trimEnd() + " " + snippet + " "
        et.setText(next)
        et.setSelection(next.length)
        et.requestFocus()
    }

    /** The commands, one tap each, so nobody has to remember them. */
    private fun showCommands() {
        val items = listOf(
            "/img" to tr("/img: draw exactly what you write (shows its options)", "/img: dibujar justo lo que escribas (muestra sus opciones)"),
            "/image" to tr("/image: draw, the model improves your description", "/image: dibujar, el modelo mejora tu descripción"),
            "/video" to tr("/video: short video (shows its options)", "/video: vídeo corto (muestra sus opciones)"),
            "/videop" to tr("/videop: video presentation (shows its options)", "/videop: presentación en vídeo (muestra sus opciones)"),
            "/web" to tr("/web: search the internet", "/web: buscar en internet"),
            "/cita" to tr("/cita: show the passages of my documents, no model (instant)", "/cita: mostrar los pasajes de mis documentos, sin modelo (instantáneo)"),
            "/docs" to tr("/docs (or \"docs:\" first): answer only from my offline documents", "/docs (o «docs:» al inicio): responder solo con mis documentos sin conexión"),
            "/report" to tr("/report: report the last answer, picture or video", "/report: denunciar la última respuesta, imagen o vídeo"),
            "/help" to tr("/help: explanation of everything", "/help: explicación de todo"),
            "/stats" to tr("/stats: model, where it runs, memory", "/stats: modelo, dónde corre, memoria"),
            "/compact" to tr("/compact: summarise the conversation now", "/compact: resumir ahora la conversación"),
            "/clear" to tr("/clear: delete recent messages, keep the summary", "/clear: borrar mensajes recientes, conservar resumen"),
            "/reset" to tr("/reset: delete history and summary", "/reset: borrar historial y resumen")
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.chat_commands_title)
            .setItems(items.map { it.second }.toTypedArray()) { _, i -> insertSnippet(items[i].first) }
            .setNegativeButton(tr("Close", "Cerrar"), null)
            .show()
    }

    /** Telegram-style HTML to what a TextView shows: code and pre in monospace, line breaks, and a tap on a snippet puts it in the message box. */
    private fun renderHtml(view: TextView, html: String) {
        val prepared = html.replace("<code>", "<tt>").replace("</code>", "</tt>")
            .replace("<pre>", "<tt>").replace("</pre>", "</tt>").replace("\n", "<br>")
        val sp = SpannableStringBuilder(Html.fromHtml(prepared, Html.FROM_HTML_MODE_LEGACY))
        for (t in sp.getSpans(0, sp.length, TypefaceSpan::class.java)) {
            if (t.family != "monospace") continue
            val start = sp.getSpanStart(t); val end = sp.getSpanEnd(t)
            val piece = sp.subSequence(start, end).toString().trim()
            if (piece.isEmpty()) continue
            sp.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) { insertSnippet(piece) }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        view.movementMethod = LinkMovementMethod.getInstance()
        view.text = sp
    }

    private fun confirmDelete() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.chat_delete_title)
            .setMessage(R.string.chat_delete_body)
            .setNegativeButton(tr("Cancel", "Cancelar"), null)
            .setPositiveButton(R.string.chat_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        AdvancedMemoryManager.wipeAll(AppDatabase.getDatabase(this@ChatActivity))
                        InAppChat.clearAll()
                        cacheDir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
                    }
                    Toast.makeText(this@ChatActivity, R.string.chat_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun report(m: InAppChat.Msg) {
        val list = InAppChat.messages.value
        val request = list.lastOrNull { it.fromUser && it.id < m.id }?.text.orEmpty()
        val kind = when (m.kind) { InAppChat.Kind.PHOTO, InAppChat.Kind.DOCUMENT -> "image"; InAppChat.Kind.VIDEO -> "video"; else -> "text" }
        val store = ReportStore(File(filesDir, "reports"))
        val saved = store.add(kind, request, m.text, "")
        if (com.localai.latas.bot.ReportSender.configured) ReportUi.showSend(this, store, saved) {}
        else Toast.makeText(this, R.string.chat_report_saved, Toast.LENGTH_LONG).show()
    }

    private fun open(file: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Toast.makeText(this, tr("No app can open this file.", "Ninguna app puede abrir este archivo."), Toast.LENGTH_SHORT).show()
        }
    }

    private inner class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {
        private var items: List<InAppChat.Msg> = emptyList()

        fun submit(list: List<InAppChat.Msg>) { items = list; notifyDataSetChanged() }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val bubble: View = v.findViewById(R.id.bubble)
            val msg: TextView = v.findViewById(R.id.tvMsg)
            val img: ImageView = v.findViewById(R.id.ivMedia)
            val open: MaterialButton = v.findViewById(R.id.btnOpenMedia)
            val report: TextView = v.findViewById(R.id.tvReport)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_chat_message, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val m = items[position]
            val mine = m.fromUser
            val lp = h.bubble.layoutParams as FrameLayout.LayoutParams
            lp.gravity = if (mine) Gravity.END else Gravity.START
            h.bubble.layoutParams = lp
            h.bubble.background = GradientDrawable().apply {
                cornerRadius = 32f
                setColor(MaterialColors.getColor(h.bubble, if (mine) com.google.android.material.R.attr.colorPrimaryContainer else com.google.android.material.R.attr.colorSurfaceVariant))
            }
            if (m.html) {
                renderHtml(h.msg, m.text)
            } else {
                val refs = if (mine) emptyList() else com.localai.latas.knowledge.SourceFooter.parse(m.text)
                if (refs.isEmpty()) {
                    h.msg.text = m.text
                } else {
                    // The source lines at the end of an answer from the user's documents open the document at that piece.
                    val sp = SpannableStringBuilder(m.text)
                    for (r in refs) sp.setSpan(object : ClickableSpan() {
                        override fun onClick(widget: View) {
                            // Connected to a host phone, the numbers belong to ITS documents: the viewer fetches them from there.
                            if (getSharedPreferences("latas_prefs", MODE_PRIVATE).getString("CONNECTION_MODE", null) == "remote") KnowledgeViewerActivity.openRemote(this@ChatActivity, r.chunkId)
                            else KnowledgeViewerActivity.open(this@ChatActivity, r.chunkId)
                        }
                    }, r.start, r.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    h.msg.movementMethod = LinkMovementMethod.getInstance()
                    h.msg.text = sp
                }
            }
            h.msg.visibility = if (m.text.isBlank()) View.GONE else View.VISIBLE

            val file = InAppChat.fileOf(m)
            h.img.visibility = View.GONE
            h.open.visibility = View.GONE
            if (file != null) {
                when (m.kind) {
                    InAppChat.Kind.PHOTO, InAppChat.Kind.DOCUMENT -> {
                        val bmp = decodeScaled(file, 1024)
                        if (bmp != null) {
                            h.img.setImageBitmap(bmp)
                            h.img.visibility = View.VISIBLE
                            h.img.setOnClickListener { open(file, "image/*") }
                        }
                    }
                    InAppChat.Kind.VIDEO -> {
                        h.open.text = getString(R.string.chat_open_video)
                        h.open.visibility = View.VISIBLE
                        h.open.setOnClickListener { open(file, "video/mp4") }
                    }
                    else -> {}
                }
            }
            h.report.visibility = if (mine) View.GONE else View.VISIBLE
            h.report.setOnClickListener { report(m) }
        }

        private fun decodeScaled(f: File, max: Int) = try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, o)
            var s = 1
            while (o.outWidth / s > max || o.outHeight / s > max) s *= 2
            BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
        } catch (_: Throwable) { null }
    }
}
