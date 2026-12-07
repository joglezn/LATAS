// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.net.AppHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The chat of the "Network server" mode when another phone with LATAS is the screen: what the bot says becomes events that the remote phones
 * collect over the encrypted link ([AppHost]); what they write comes back through [AppHost.inbox].
 */
class RemoteSessionTransport(private val host: AppHost, private val cacheDir: File) : ChatTransport {
    override val maxMessageChars: Int = Int.MAX_VALUE

    override fun sendText(chatId: Long, text: String): Int? { val m = host.newMid(); host.post(mapOf("t" to "text", "mid" to m, "text" to text)); return m }
    override fun sendHtml(chatId: Long, html: String) { host.post(mapOf("t" to "html", "mid" to host.newMid(), "text" to html)) }
    override fun editText(chatId: Long, messageId: Int, text: String): Boolean { host.post(mapOf("t" to "edit", "mid" to messageId, "text" to text)); return true }
    override fun sendPhoto(chatId: Long, file: File, caption: String) = media("photo", file, caption)
    override fun sendDocument(chatId: Long, file: File, caption: String) = media("document", file, caption)
    override fun sendVideo(chatId: Long, file: File, caption: String, durationSec: Int, width: Int, height: Int) = media("video", file, caption)

    private fun media(kind: String, file: File, caption: String): Boolean = try {
        // a copy: the engine may delete its file as soon as it has sent it
        val dir = File(cacheDir, "link_out").also { it.mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }?.forEach { it.delete() }
        val copy = File(dir, "${System.nanoTime()}_${file.name}")
        file.copyTo(copy, overwrite = true)
        host.post(mapOf("t" to "media", "kind" to kind, "mid" to host.newMid(), "caption" to caption, "name" to file.name, "file" to host.offerFile(copy)))
        true
    } catch (_: Exception) { false }

    /** The "file id" of a photo that came from a remote phone is the path of the upload (the link only builds paths inside its own folder). */
    override fun downloadFile(fileId: String, localName: String): File? = try {
        File(fileId).copyTo(File(cacheDir, localName), overwrite = true).takeIf { it.length() > 0 }
    } catch (_: Exception) { null }

    override suspend fun poll(onUpdate: (JSONObject) -> Unit) {
        while (currentCoroutineContext().isActive) {
            val s = withContext(Dispatchers.IO) { host.inbox.poll(1, TimeUnit.SECONDS) }
            if (s != null) onUpdate(JSONObject(s))
        }
    }
}
