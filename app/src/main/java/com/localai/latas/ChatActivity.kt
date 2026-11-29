// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Html
import android.text.method.LinkMovementMethod
import android.view.Gravity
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
import kotlinx.coroutines.Dispatchers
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
        btnAttach.setOnClickListener { pickPhoto.launch("image/*") }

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
        ReportStore(File(filesDir, "reports")).add(kind, request, m.text, "")
        Toast.makeText(this, R.string.chat_report_saved, Toast.LENGTH_LONG).show()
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
                h.msg.movementMethod = LinkMovementMethod.getInstance()
                h.msg.text = Html.fromHtml(m.text, Html.FROM_HTML_MODE_LEGACY)
            } else {
                h.msg.text = m.text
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
