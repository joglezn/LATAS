// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONObject
import java.io.File

/** The chat screen of the app as a [ChatTransport]: no network, no account. What the bot says goes to [InAppChat]; what the user types comes back through [InAppChat.incoming]. */
class InAppTransport(private val cacheDir: File) : ChatTransport {
    override val maxMessageChars: Int = Int.MAX_VALUE

    override fun sendText(chatId: Long, text: String): Int? = InAppChat.addBot(text)

    override fun sendHtml(chatId: Long, html: String) { InAppChat.addBot(html, html = true) }

    override fun editText(chatId: Long, messageId: Int, text: String): Boolean = InAppChat.edit(messageId, text)

    override fun sendPhoto(chatId: Long, file: File, caption: String): Boolean = media(InAppChat.Kind.PHOTO, file, caption)

    override fun sendDocument(chatId: Long, file: File, caption: String): Boolean = media(InAppChat.Kind.DOCUMENT, file, caption)

    override fun sendVideo(chatId: Long, file: File, caption: String, durationSec: Int, width: Int, height: Int): Boolean =
        media(InAppChat.Kind.VIDEO, file, caption)

    private fun media(kind: InAppChat.Kind, file: File, caption: String): Boolean = try {
        InAppChat.addBotMedia(kind, file, caption); true
    } catch (_: Exception) { false }

    /** The "file id" of an attached photo is its path in the chat folder. */
    override fun downloadFile(fileId: String, localName: String): File? = try {
        File(fileId).copyTo(File(cacheDir, localName), overwrite = true).takeIf { it.length() > 0 }
    } catch (_: Exception) { null }

    override suspend fun poll(onUpdate: (JSONObject) -> Unit) {
        while (currentCoroutineContext().isActive) onUpdate(InAppChat.incoming.receive())
    }
}
