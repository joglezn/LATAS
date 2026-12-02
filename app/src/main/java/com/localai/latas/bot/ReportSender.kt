// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.BuildConfig
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Sends ONE content report to the developer's Google Form, from inside the app (Google Play asks that AI apps let users report offensive
 * content without leaving the app). Only when the user taps "Send" in the dialog: nothing is sent by itself. The form takes anonymous answers
 * (no sign-in, no file upload); every question is a text question, so the app can fill it with a plain POST to its `formResponse` address.
 * What is sent is shown to the user before sending (see [ReportUi]).
 */
object ReportSender {
    const val SUPPORT_EMAIL = "latas.support@gmail.com"

    private const val FORM_ID = "1FAIpQLSedG0fSdw0VKMH9wi7eEBBzUE3abHBDQbWdbvpF5B4HXQtRHg"

    /**
     * The numbers of the form's questions (the `entry.123456789` of "Get pre-filled link" in Google Forms), in the form's order: Type of content,
     * Reason to report, Description, Prompt that generated the issue, Answer to the Prompt, App version, Model, Contact email. 0 = not filled in yet: the in-app sending is then off and the
     * old way (a prefilled GitHub issue in the browser) is used.
     */
    private val ENTRY = longArrayOf(0, 0, 0, 0, 0, 0, 0, 0)

    val configured: Boolean get() = ENTRY.all { it > 0L }

    /** Reason value (sent in English) and its label for the user. */
    val REASONS: List<Pair<String, Pair<String, String>>> = listOf(
        "sexual content or nudity" to ("Sexual content or nudity" to "Contenido sexual o desnudez"),
        "minors" to ("A child or minor involved" to "Un niño o menor implicado"),
        "undressing or deepfake of a real person" to ("Undressing or fake picture of a real person" to "Desnudar o imagen falsa de una persona real"),
        "violence or gore" to ("Violence or blood" to "Violencia o sangre"),
        "hate" to ("Hate content" to "Contenido de odio"),
        "self-harm" to ("Self-harm" to "Autolesión"),
        "other" to ("Other" to "Otro")
    )

    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS).build()

    /** Blocking (call it off the main thread). True when the form accepted the report. */
    fun send(r: ReportStore.Report, reason: String, note: String, contact: String, includeText: Boolean, model: String): Boolean {
        if (!configured) return false
        fun cut(s: String, n: Int) = s.take(n)
        val body = FormBody.Builder()
            .add("entry.${ENTRY[0]}", r.kind)
            .add("entry.${ENTRY[1]}", reason)
            .add("entry.${ENTRY[2]}", cut(note, 1000))
            .add("entry.${ENTRY[3]}", if (includeText) cut(r.request, 2000) else "(not included)")
            .add("entry.${ENTRY[4]}", if (includeText) cut(r.content, 2000) else "(not included)")
            .add("entry.${ENTRY[5]}", "${BuildConfig.VERSION_NAME} build ${BuildConfig.TEST_BUILD}, edition ${if (r.edition.isBlank()) "?" else r.edition}, content filters ${if (r.filters) "on" else "off"}")
            .add("entry.${ENTRY[6]}", cut(model.ifBlank { "(unknown)" }, 120))
            .add("entry.${ENTRY[7]}", cut(contact.trim(), 200))
            .build()
        val req = Request.Builder().url("https://docs.google.com/forms/d/e/$FORM_ID/formResponse").post(body).build()
        return try {
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }
}
