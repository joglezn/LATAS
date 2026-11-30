// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import org.json.JSONObject
import java.io.File

/**
 * Where the bot's messages come from and go to. [TelegramBotEngine] holds all the logic (commands, web, images, videos, filters, memory)
 * and talks to a chat only through this interface: Telegram ([TelegramTransport]) or the chat screen of the app.
 * Incoming messages are handed over as Telegram-shaped updates (`{"message": {"chat": {"id"}, "date", "text" | "photo" | "voice"}}`).
 */
interface ChatTransport {
    /** The most characters of one message; longer texts are cut into several by the engine. */
    val maxMessageChars: Int

    /** Sends a plain-text message; returns its id (to edit it later), or null if it failed. */
    fun sendText(chatId: Long, text: String): Int?

    /** Sends text with the HTML subset of Telegram (b, i, code, pre, a, blockquote). */
    fun sendHtml(chatId: Long, html: String)

    /** Replaces the text of a message sent before; false if it could not. */
    fun editText(chatId: Long, messageId: Int, text: String): Boolean

    fun sendPhoto(chatId: Long, file: File, caption: String): Boolean
    fun sendDocument(chatId: Long, file: File, caption: String): Boolean
    fun sendVideo(chatId: Long, file: File, caption: String, durationSec: Int, width: Int, height: Int): Boolean

    /** Gets a file that came with an incoming message into [localName] in the cache folder; null if it failed. */
    fun downloadFile(fileId: String, localName: String): File?

    /** Publishes the list of commands where the chat has a menu (Telegram's "/" menu). */
    fun registerCommands() {}

    /** Delivers incoming updates to [onUpdate] until the coroutine is cancelled. */
    suspend fun poll(onUpdate: (JSONObject) -> Unit)
}
