// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/**
 * Reports of AI-generated content ("/report" in the chat). A report is kept only ON THE PHONE (reports/reports.jsonl in the app's folder): the
 * request, what the model answered or the prompt it drew, the user's note and the edition. Nothing is sent anywhere by itself. In the app
 * (Advanced → Reports) the user can read each one, delete it, or open a prefilled GitHub issue to send it to the developer.
 * Pictures and videos are NOT stored, only the text of the request and the prompt.
 */
class ReportStore(private val dir: File) {

    data class Report(
        val id: Long,
        val time: Long,
        /** "text", "image" or "video". */
        val kind: String,
        val request: String,
        /** The answer (text) or the prompt that was drawn (image, video). */
        val content: String,
        val note: String,
        val edition: String,
        val filters: Boolean
    )

    private val file get() = File(dir, "reports.jsonl")

    @Synchronized
    fun add(kind: String, request: String, content: String, note: String): Report {
        dir.mkdirs()
        val r = Report(
            id = System.currentTimeMillis(), time = System.currentTimeMillis(), kind = kind,
            request = request.take(MAX_FIELD), content = content.take(MAX_FIELD), note = note.take(1000),
            edition = if (BuildConfig.EDITION_PLAY) "play" else "github", filters = ContentGuard.enabled
        )
        file.appendText(
            JSONObject().put("id", r.id).put("time", r.time).put("kind", r.kind).put("request", r.request).put("content", r.content)
                .put("note", r.note).put("edition", r.edition).put("filters", r.filters).toString() + "\n"
        )
        return r
    }

    /** Newest first. */
    @Synchronized
    fun list(): List<Report> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { line ->
            try {
                val o = JSONObject(line)
                Report(o.getLong("id"), o.optLong("time"), o.optString("kind"), o.optString("request"), o.optString("content"),
                    o.optString("note"), o.optString("edition"), o.optBoolean("filters", true))
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.time }
    }

    fun count(): Int = list().size

    @Synchronized
    fun delete(id: Long) {
        val keep = file.takeIf { it.exists() }?.readLines()?.filter { !it.contains("\"id\":$id") } ?: return
        file.writeText(keep.joinToString("") { it + "\n" })
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    companion object {
        private const val MAX_FIELD = 3000

        /** A prefilled "new issue" page of the project: the user reads it and sends it (or not) from the browser. */
        fun issueUrl(r: Report): String {
            val body = buildString {
                append("**Content report** (").append(r.kind).append(", edition ").append(r.edition)
                append(", content filters ").append(if (r.filters) "on" else "off").append(")\n\n")
                append("Request:\n```\n").append(r.request.take(800)).append("\n```\n\n")
                append(if (r.kind == "text") "Answer:" else "Prompt that was drawn:").append("\n```\n").append(r.content.take(800)).append("\n```\n\n")
                if (r.note.isNotBlank()) append("Note: ").append(r.note).append("\n")
            }
            fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
            return "https://github.com/joglezn/LATAS/issues/new?title=" + enc("Content report: ${r.kind}") + "&body=" + enc(body)
        }
    }
}
