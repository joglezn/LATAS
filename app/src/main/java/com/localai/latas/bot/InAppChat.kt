// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import android.content.Context
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The chat of the "In-app chat" connection mode: messages, the pictures, videos and documents that came with them, and the queue of
 * what the user wrote. Everything is in ONE folder (`filesDir/chat/`) so that "Delete chat" removes it completely. Nothing here leaves
 * the phone. The chat screen ([com.localai.latas.ChatActivity]) shows [messages]; [InAppTransport] is what the bot engine writes to.
 */
object InAppChat {
    /** The one chat of this mode (the engine wants a chat id; the app has no other chats). */
    const val CHAT_ID = 1L

    enum class Kind { TEXT, PHOTO, VIDEO, DOCUMENT }

    data class Msg(
        val id: Int,
        val fromUser: Boolean,
        val text: String,
        /** [text] uses the HTML subset of Telegram (b, i, code, pre, a, blockquote). */
        val html: Boolean,
        val kind: Kind,
        /** File name inside the chat folder (pictures, videos and documents). */
        val file: String?,
        val time: Long
    )

    private val _messages = MutableStateFlow<List<Msg>>(emptyList())
    val messages: StateFlow<List<Msg>> = _messages

    /** What the user wrote, as Telegram-shaped updates, for [InAppTransport.poll]. */
    val incoming = Channel<JSONObject>(Channel.UNLIMITED)

    private var dir: File? = null
    private var nextId = 1

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        val d = File(context.applicationContext.filesDir, "chat").also { it.mkdirs() }
        dir = d
        val f = File(d, INDEX)
        if (f.exists()) {
            try {
                val arr = JSONArray(f.readText())
                val list = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    Msg(o.getInt("id"), o.getBoolean("user"), o.getString("text"), o.optBoolean("html"),
                        Kind.valueOf(o.optString("kind", "TEXT")), o.optString("file").takeIf { it.isNotEmpty() }, o.optLong("time"))
                }
                _messages.value = list
                nextId = (list.maxOfOrNull { it.id } ?: 0) + 1
            } catch (_: Exception) { /* a damaged index: start empty */ }
        }
    }

    fun chatDir(): File = dir ?: error("InAppChat.init was not called")

    fun fileOf(m: Msg): File? = m.file?.let { File(chatDir(), it) }?.takeIf { it.exists() }

    @Synchronized
    private fun append(fromUser: Boolean, text: String, html: Boolean, kind: Kind, file: String?): Msg {
        val m = Msg(nextId++, fromUser, text, html, kind, file, System.currentTimeMillis())
        _messages.value = _messages.value + m
        save()
        return m
    }

    @Synchronized
    fun addBot(text: String, html: Boolean = false): Int = append(false, text, html, Kind.TEXT, null).id

    /** Copies [source] into the chat folder and adds it as a bot message with [caption]. */
    @Synchronized
    fun addBotMedia(kind: Kind, source: File, caption: String): Int {
        val name = "${System.currentTimeMillis()}_${source.name}"
        source.copyTo(File(chatDir(), name), overwrite = true)
        return append(false, caption, false, kind, name).id
    }

    @Synchronized
    fun edit(id: Int, text: String): Boolean {
        val list = _messages.value
        val i = list.indexOfFirst { it.id == id && !it.fromUser }
        if (i < 0) return false
        _messages.value = list.toMutableList().also { it[i] = it[i].copy(text = text, html = false) }
        save()
        return true
    }

    /** The user sends [text] (and maybe a [photo], which is copied into the chat folder) to the bot. */
    @Synchronized
    fun send(text: String, photo: File? = null) {
        val name = photo?.let { p ->
            val n = "${System.currentTimeMillis()}_${p.name}"
            p.copyTo(File(chatDir(), n), overwrite = true)
            n
        }
        append(true, text, false, if (name != null) Kind.PHOTO else Kind.TEXT, name)
        val message = JSONObject().put("chat", JSONObject().put("id", CHAT_ID)).put("date", System.currentTimeMillis() / 1000)
        if (name != null) {
            message.put("photo", JSONArray().put(JSONObject().put("file_id", File(chatDir(), name).absolutePath)))
            if (text.isNotBlank()) message.put("caption", text)
        } else {
            message.put("text", text)
        }
        incoming.trySend(JSONObject().put("message", message))
    }

    /** Deletes every message and every file of the chat (pictures, videos, documents, attached photos). */
    @Synchronized
    fun clearAll() {
        while (incoming.tryReceive().isSuccess) { /* drop what is waiting */ }
        chatDir().listFiles()?.forEach { it.deleteRecursively() }
        _messages.value = emptyList()
        nextId = 1
    }

    private fun save() {
        val arr = JSONArray()
        _messages.value.forEach { m ->
            arr.put(JSONObject().put("id", m.id).put("user", m.fromUser).put("text", m.text).put("html", m.html)
                .put("kind", m.kind.name).put("file", m.file ?: "").put("time", m.time))
        }
        try { File(chatDir(), INDEX).writeText(arr.toString()) } catch (_: Exception) { }
    }

    private const val INDEX = "messages.json"
}
