// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import android.util.Log
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/** One web source given to the text model: where it comes from and the text read from it. */
data class WebSource(val title: String, val url: String, val text: String)

/**
 * Web search for the bot, without API keys: DuckDuckGo's HTML results page, then the first
 * pages are read (their paragraphs). If DuckDuckGo gives nothing (it sometimes answers bots
 * with a check page), Wikipedia's search API is used instead. Only the query and the pages
 * opened leave the phone; the answer is still written by the local model.
 */
class WebSearch(base: OkHttpClient) {

    private val client = base.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class Hit(val title: String, val url: String, val snippet: String)

    /**
     * Sources for [query]: up to [maxSources] results, each with up to [charsPerSource]
     * characters of text (the model's context is small on a phone).
     */
    fun search(query: String, maxSources: Int = 3, charsPerSource: Int = 600): List<WebSource> {
        // Each page is read further than it is kept: TextCompressor then keeps the sentences that
        // match the question (and drops ones repeated across sources) within charsPerSource.
        val readChars = charsPerSource * 6
        val seen = mutableSetOf<String>()
        val hits = try {
            duckDuckGo(query)
        } catch (t: Throwable) {
            Log.w(TAG, "DuckDuckGo falló: ${t.message}")
            emptyList()
        }
        if (hits.isEmpty()) {
            Log.i(TAG, "Sin resultados de DuckDuckGo; uso Wikipedia")
            return wikipedia(query, maxSources, readChars).map {
                it.copy(text = TextCompressor.compress(it.text, query, charsPerSource, seen))
            }
        }
        return hits.take(maxSources).map { h ->
            val page = try {
                pageText(h.url, readChars)
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo leer ${h.url}: ${t.message}")
                ""
            }
            // The snippet is a summary of the page; keep it when the page gave little or nothing.
            val text = if (page.length >= 200) page else listOf(h.snippet, page).filter { it.isNotBlank() }.joinToString(" ")
            WebSource(h.title, h.url, TextCompressor.compress(text, query, charsPerSource, seen))
        }.filter { it.text.isNotBlank() || it.title.isNotBlank() }
    }

    private fun duckDuckGo(query: String): List<Hit> {
        val body = FormBody.Builder().add("q", query).add("kl", "es-es").build()
        val req = Request.Builder()
            .url("https://html.duckduckgo.com/html/")
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.6")
            .post(body)
            .build()
        val html = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "DuckDuckGo HTTP ${resp.code}")
                return emptyList()
            }
            resp.body?.string().orEmpty()
        }
        val links = RESULT_LINK.findAll(html).toList()
        val snippets = RESULT_SNIPPET.findAll(html).map { clean(it.groupValues[1]) }.toList()
        val hits = mutableListOf<Hit>()
        for ((i, m) in links.withIndex()) {
            val href = HREF.find(m.groupValues[1])?.groupValues?.get(1) ?: continue
            val url = realUrl(href) ?: continue
            if (url.contains("duckduckgo.com/y.js")) continue  // ads
            hits += Hit(clean(m.groupValues[2]), url, snippets.getOrElse(i) { "" })
        }
        Log.i(TAG, "DuckDuckGo: ${hits.size} resultados para «$query»")
        return hits
    }

    /** DuckDuckGo links go through //duckduckgo.com/l/?uddg=<encoded url>. */
    private fun realUrl(href: String): String? {
        val h = decodeEntities(href)
        val uddg = Regex("[?&]uddg=([^&]+)").find(h)?.groupValues?.get(1)
        val url = if (uddg != null) URLDecoder.decode(uddg, "UTF-8") else if (h.startsWith("//")) "https:$h" else h
        return url.takeIf { it.startsWith("http") }
    }

    /** The readable paragraphs of a page (navigation and scripts left out). */
    private fun pageText(url: String, maxChars: Int): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.6")
            .build()
        val html = client.newCall(req).execute().use { resp ->
            val type = resp.header("Content-Type").orEmpty()
            if (!resp.isSuccessful || !type.contains("html")) return ""
            val src = resp.body?.source() ?: return ""
            src.request(MAX_PAGE_BYTES)
            src.buffer.readUtf8(minOf(src.buffer.size, MAX_PAGE_BYTES))
        }
        val noScripts = SCRIPTS.replace(html, " ")
        val sb = StringBuilder()
        for (m in PARAGRAPH.findAll(noScripts)) {
            val p = clean(m.groupValues[1])
            if (p.length < 60) continue  // menus, captions, cookie notes
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(p)
            if (sb.length >= maxChars) break
        }
        return sb.toString().take(maxChars)
    }

    private fun wikipedia(query: String, maxSources: Int, charsPerSource: Int): List<WebSource> {
        for (lang in listOf("es", "en")) {
            try {
                val url = "https://$lang.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
                    .addQueryParameter("action", "query")
                    .addQueryParameter("generator", "search")
                    .addQueryParameter("gsrsearch", query)
                    .addQueryParameter("gsrlimit", maxSources.toString())
                    .addQueryParameter("prop", "extracts")
                    // Lead sections only: the API gives whole-article extracts for one page per request.
                    .addQueryParameter("exintro", "1")
                    .addQueryParameter("explaintext", "1")
                    .addQueryParameter("format", "json")
                    .build()
                // Wikimedia answers 429 to browser-like user agents from apps; it wants one that names the client.
                val json = client.newCall(Request.Builder().url(url).header("User-Agent", WIKI_USER_AGENT).build())
                    .execute().use { it.body?.string().orEmpty() }
                val pages = JSONObject(json).optJSONObject("query")?.optJSONObject("pages") ?: continue
                val out = mutableListOf<WebSource>()
                for (key in pages.keys()) {
                    val p = pages.getJSONObject(key)
                    val title = p.optString("title")
                    val text = p.optString("extract").replace(Regex("\\s+"), " ").trim()
                    if (title.isBlank() || text.isBlank()) continue
                    out += WebSource(title, "https://$lang.wikipedia.org/wiki/" + title.replace(' ', '_'), text.take(charsPerSource))
                }
                if (out.isNotEmpty()) return out.take(maxSources)
            } catch (t: Throwable) {
                Log.w(TAG, "Wikipedia ($lang) falló: ${t.message}")
            }
        }
        return emptyList()
    }

    private fun clean(html: String): String =
        decodeEntities(TAGS.replace(html, " "))
            .replace(REFS, "")  // "[1]", "[cita requerida]": they would mix with the [n] of the sources
            .replace(Regex("\\s+"), " ")
            .replace(SPACE_BEFORE_PUNCT, "$1")
            .trim()

    private fun decodeEntities(s: String): String =
        if (!s.contains('&')) s else android.text.Html.fromHtml(s, android.text.Html.FROM_HTML_MODE_LEGACY).toString()

    companion object {
        private const val TAG = "LATAS_WEB"
        private const val MAX_PAGE_BYTES = 600_000L
        private const val WIKI_USER_AGENT = "LATAS/1.0 (Android app; on-device assistant)"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

        /** A result title link: its attributes (class result__a, href) and its text. */
        private val RESULT_LINK = Regex(
            "<a([^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*)>(.*?)</a>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val HREF = Regex("href=\"([^\"]+)\"")
        private val RESULT_SNIPPET = Regex(
            "<(?:a|div|span)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</(?:a|div|span)>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val PARAGRAPH = Regex("<p(?:\\s[^>]*)?>(.*?)</p>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val SCRIPTS = Regex("<(script|style|noscript|nav|header|footer|aside)[^>]*>.*?</\\1>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val TAGS = Regex("<[^>]+>")
        private val REFS = Regex("\\[\\s*[^\\]]{0,40}\\]")
        private val SPACE_BEFORE_PUNCT = Regex("\\s+([.,;:!?)»])")
    }
}
