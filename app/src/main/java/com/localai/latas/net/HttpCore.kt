// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/*
 * The small, strict HTTP/1.1 layer of the network server. No Android classes in this file, so that it can be tested on a PC
 * (tools/test_net_core.sh). Strict on purpose: whatever is not understood is refused, and every size has a limit.
 */

/** A request that is refused with [status]; the text is for the client (never echoes what the client sent). */
class HttpError(val status: Int, override val message: String) : IOException(message)

class Limits(
    val maxHeaderBytes: Int = 16 * 1024,
    val maxHeaders: Int = 64,
    val maxTargetChars: Int = 2048,
    val maxBodyBytes: Int = 1 * 1024 * 1024,
    /** The whole request line and headers must arrive within this time: a client that trickles bytes (slowloris) cannot hold a connection. */
    val headDeadlineMs: Long = 15_000
)

class HttpHead(
    val method: String,
    /** The path without the query string. */
    val path: String,
    val query: String?,
    /** Lower-case names. Headers that matter for security cannot be repeated (see [SINGLE]). */
    val headers: Map<String, String>
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

class HttpRequest(val head: HttpHead, val body: ByteArray) {
    val method get() = head.method
    val path get() = head.path
    fun header(name: String) = head.header(name)
}

object HttpParser {
    /** Headers that must appear once: a repeated one is how requests get smuggled past a check. */
    private val SINGLE = setOf("content-length", "host", "authorization", "x-api-key", "content-type", "transfer-encoding", "expect", "origin")
    private val METHODS = setOf("GET", "POST", "OPTIONS", "HEAD", "PUT", "DELETE", "PATCH")

    /** Reads the request line and the headers (not the body). The stream must already have a read timeout. */
    fun readHead(input: InputStream, limits: Limits = Limits()): HttpHead {
        val raw = readUntilBlankLine(input, limits.maxHeaderBytes, System.currentTimeMillis() + limits.headDeadlineMs)
        val text = String(raw, Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        if (lines.isEmpty() || lines[0].isEmpty()) throw HttpError(400, "bad request")
        // request line: METHOD SP target SP HTTP/1.x
        val parts = lines[0].split(' ')
        if (parts.size != 3) throw HttpError(400, "bad request line")
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (method !in METHODS) throw HttpError(405, "method not allowed")
        if (version != "HTTP/1.1" && version != "HTTP/1.0") throw HttpError(505, "http version not supported")
        if (target.length > limits.maxTargetChars) throw HttpError(414, "target too long")
        if (!target.startsWith("/") || target.startsWith("//")) throw HttpError(400, "bad target")   // no absolute URLs, no "//host" tricks
        if (target.any { it.code < 0x21 || it.code > 0x7e }) throw HttpError(400, "bad target")
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = if (q >= 0) target.substring(q + 1) else null
        if (path.contains("..") || path.contains('%') || path.contains('\\')) throw HttpError(400, "bad path")   // no encoded or relative paths: none are needed

        val headers = HashMap<String, String>()
        var n = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue   // the blank line at the end
            if (line[0] == ' ' || line[0] == '\t') throw HttpError(400, "folded header")
            val c = line.indexOf(':')
            if (c <= 0) throw HttpError(400, "bad header")
            val name = line.substring(0, c)
            if (!name.all { it.isLetterOrDigit() || it == '-' || it == '_' } || name.any { it.code > 0x7e }) throw HttpError(400, "bad header name")
            val value = line.substring(c + 1).trim(' ', '\t')
            if (value.any { it.code < 0x20 && it != '\t' || it.code == 0x7f }) throw HttpError(400, "bad header value")
            if (++n > limits.maxHeaders) throw HttpError(431, "too many headers")
            val key = name.lowercase()
            if (headers.containsKey(key)) {
                if (key in SINGLE) throw HttpError(400, "repeated header")
                headers[key] = headers[key] + ", " + value
            } else headers[key] = value
        }
        return HttpHead(method, path, query, headers)
    }

    /** Reads the body that the head announces. Chunked uploads are not supported (411). */
    fun readBody(head: HttpHead, input: InputStream, limits: Limits = Limits()): ByteArray {
        if (head.header("transfer-encoding") != null) throw HttpError(411, "content-length required")
        val cl = head.header("content-length")
        if (cl == null) {
            if (head.method == "POST" || head.method == "PUT" || head.method == "PATCH") throw HttpError(411, "content-length required")
            return ByteArray(0)
        }
        if (cl.isEmpty() || cl.length > 9 || !cl.all { it in '0'..'9' }) throw HttpError(400, "bad content-length")
        val len = cl.toInt()
        if (len > limits.maxBodyBytes) throw HttpError(413, "body too large")
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(body, off, len - off)
            if (r < 0) throw HttpError(400, "body cut short")
            off += r
        }
        return body
    }

    private fun readUntilBlankLine(input: InputStream, max: Int, deadline: Long): ByteArray {
        val out = ByteArrayOutputStream(512)
        var state = 0   // how much of \r\n\r\n has been seen
        while (true) {
            val b = input.read()
            if (b < 0) throw HttpError(400, "connection closed")
            out.write(b)
            if (out.size() > max) throw HttpError(431, "headers too large")
            if (System.currentTimeMillis() > deadline) throw HttpError(408, "too slow")
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) return out.toByteArray().copyOf(out.size() - 4)
        }
    }
}

/** Writes a reply. Every reply closes the connection ("Connection: close"): no keep-alive state to get wrong. */
class HttpResponder(private val out: OutputStream) {
    private var started = false

    private fun reason(s: Int) = when (s) {
        100 -> "Continue"; 200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
        405 -> "Method Not Allowed"; 408 -> "Request Timeout"; 411 -> "Length Required"; 413 -> "Payload Too Large"; 414 -> "URI Too Long"
        429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"; 500 -> "Internal Server Error"; 501 -> "Not Implemented"
        503 -> "Service Unavailable"; 505 -> "HTTP Version Not Supported"; else -> "Error"
    }

    private fun head(status: Int, contentType: String, length: Int?, extra: Map<String, String> = emptyMap()) {
        val sb = StringBuilder("HTTP/1.1 $status ${reason(status)}\r\n")
        sb.append("Content-Type: $contentType\r\n")
        if (length != null) sb.append("Content-Length: $length\r\n")
        sb.append("Connection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n")
        // No CORS headers on purpose: a web page in a browser must not be able to use this server.
        for ((k, v) in extra) { require(!k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')); sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        started = true
    }

    val hasStarted get() = started

    fun continue100() { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() }

    fun json(status: Int, body: String, extra: Map<String, String> = emptyMap()) {
        val b = body.toByteArray(Charsets.UTF_8)
        head(status, "application/json; charset=utf-8", b.size, extra)
        out.write(b); out.flush()
    }

    fun text(status: Int, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        head(status, "text/plain; charset=utf-8", b.size)
        out.write(b); out.flush()
    }

    /** Sends a file as the whole reply. */
    fun file(f: java.io.File, contentType: String = "application/octet-stream") {
        head(200, contentType, f.length().toInt().also { require(f.length() < Int.MAX_VALUE) })
        f.inputStream().use { it.copyTo(out, 16 * 1024) }; out.flush()
    }

    /** Starts a Server-Sent-Events stream (the body ends when the connection closes). */
    fun startSse() = head(200, "text/event-stream; charset=utf-8", null, mapOf("X-Accel-Buffering" to "no"))

    /** One SSE event. [data] must be one line (JSON). Returns false if the client is gone. */
    fun sse(data: String, event: String? = null): Boolean = try {
        require(!data.contains('\n') && (event == null || !event.contains('\n')))
        val sb = StringBuilder()
        if (event != null) sb.append("event: ").append(event).append('\n')
        sb.append("data: ").append(data).append("\n\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8)); out.flush(); true
    } catch (e: IOException) { false }
}

/** Address, comparison and rate-limit helpers. */
object NetGuard {
    /** 10/8, 172.16/12, 192.168/16, 100.64/10 (Tailscale), 169.254/16 and, for IPv6, fc00::/7 and fe80::/10. */
    fun isPrivate(a: InetAddress): Boolean {
        val b = a.address
        if (b.size == 4) {
            val x = b[0].toInt() and 0xff
            val y = b[1].toInt() and 0xff
            return x == 10 || (x == 172 && y in 16..31) || (x == 192 && y == 168) || (x == 100 && y in 64..127) || (x == 169 && y == 254)
        }
        if (b.size == 16) {
            val x = b[0].toInt() and 0xff
            val y = b[1].toInt() and 0xff
            if ((x and 0xfe) == 0xfc) return true
            if (x == 0xfe && (y and 0xc0) == 0x80) return true
            // IPv4-mapped (::ffff:a.b.c.d)
            if (b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff)
                return isPrivate(InetAddress.getByAddress(b.copyOfRange(12, 16)))
        }
        return false
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** The credential of a request: "Authorization: Bearer x" or "x-api-key: x". Never from the URL. */
    fun credential(head: HttpHead): String? {
        head.header("x-api-key")?.let { if (it.isNotEmpty()) return it }
        val a = head.header("authorization") ?: return null
        if (a.length > 7 && a.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) return a.substring(7).trim()
        return null
    }

    /**
     * Browser protection: a web page in the computer's browser must not reach the phone (CSRF, DNS rebinding).
     * Browsers always send "Origin" on cross-site POSTs and "Host" is the name they used: refuse any Origin and any Host that is not ours.
     */
    fun browserAttack(head: HttpHead, allowedHosts: Set<String>): Boolean {
        if (head.header("origin") != null) return true
        val host = head.header("host") ?: return true
        val h = hostOnly(host)
        return h !in allowedHosts
    }

    fun hostOnly(host: String): String {
        val h = host.trim().lowercase()
        if (h.startsWith("[")) { val e = h.indexOf(']'); return if (e > 0) h.substring(0, e + 1) else h }
        val c = h.lastIndexOf(':')
        return if (c >= 0) h.substring(0, c) else h
    }
}

/** Counts failed logins per address: after 5 failures the address is refused for a time that doubles (up to 15 minutes). */
class AuthThrottle(private val now: () -> Long = { System.currentTimeMillis() }) {
    private class Entry(var fails: Int = 0, var blockedUntil: Long = 0, var last: Long = 0)
    private val map = ConcurrentHashMap<String, Entry>()

    /** Seconds until [who] may try again, or 0. */
    fun blockedSeconds(who: String): Int {
        val e = map[who] ?: return 0
        val left = e.blockedUntil - now()
        return if (left > 0) ((left + 999) / 1000).toInt() else 0
    }

    fun failure(who: String) {
        if (map.size > 2048) { val t = now() - 3_600_000; map.entries.removeIf { it.value.last < t } }
        if (map.size > 4096) return   // under a flood the oldest entries were already dropped; do not grow without limit
        val e = map.getOrPut(who) { Entry() }
        synchronized(e) {
            e.fails++; e.last = now()
            if (e.fails >= 5) {
                val secs = minOf(900L, 1L shl minOf(e.fails - 5, 10))
                e.blockedUntil = now() + secs * 1000
            }
        }
    }

    fun success(who: String) { map.remove(who) }
}
