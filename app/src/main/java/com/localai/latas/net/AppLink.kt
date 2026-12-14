// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

/*
 * Phone to phone. The HOST phone runs the model and the bot engine; the REMOTE phone is only the chat screen. They talk over TLS 1.3 with
 * mutual authentication (see Tls). Pairing: the host shows a code (address, port, fingerprint of its key, a one-time secret that works once,
 * for 5 minutes); the remote phone connects, checks the host key against the code, and sends the secret with its own certificate; from then on
 * the host knows that phone only by the fingerprint of its key. No Android classes: tested on a PC.
 */

class PairedDevice(val fingerprint: String, val name: String, val added: Long)

/** Where the paired devices are kept (the app: encrypted preferences). */
interface PairedStore { fun load(): List<PairedDevice>; fun save(list: List<PairedDevice>) }

/** What the pairing code carries. */
class PairingCode(val host: String, val port: Int, val hostFingerprint: String, val secret: String) {
    fun encode(): String = "latas://pair?h=$host&p=$port&f=${b64(hexToBytes(hostFingerprint))}&s=$secret"

    companion object {
        private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        fun hexToBytes(fp: String): ByteArray = fp.split(":").map { it.toInt(16).toByte() }.toByteArray()
        fun bytesToFp(b: ByteArray) = b.joinToString(":") { "%02X".format(it) }

        /** Null if the text is not a valid code (anything is checked: the code comes from outside). */
        fun parse(text: String): PairingCode? {
            val t = text.trim()
            if (!t.startsWith("latas://pair?") || t.length > 400) return null
            val q = t.substringAfter('?').split('&').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
            val h = q["h"] ?: return null; val p = q["p"]?.toIntOrNull() ?: return null
            val f = try { Base64.getUrlDecoder().decode(q["f"] ?: return null) } catch (_: Exception) { return null }
            val s = q["s"] ?: return null
            if (f.size != 32 || p !in 1..65535 || s.length !in 16..64 || !s.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
            if (h.isEmpty() || !h.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' || it in 'A'..'F' }) return null   // an IP address, not a name
            if (!NetGuard.isPrivate(InetAddress.getByName(h))) return null
            return PairingCode(h, p, bytesToFp(f), s)
        }
    }
}

/** A passage of the host's offline documents and where it comes from, for a remote phone that taps a source in the chat. */
class SourceInfo(val name: String, val page: Int, val text: String, val isPdf: Boolean, val file: File?)

/** Who may talk to the host: the paired fingerprints, and the one-time pairing secret. */
class PairingBook(private val store: PairedStore, private val now: () -> Long = { System.currentTimeMillis() }) {
    private val rnd = SecureRandom()
    private var secret: String? = null
    private var expires = 0L
    @Synchronized fun list(): List<PairedDevice> = store.load()
    @Synchronized fun isAuthorized(fp: String?): Boolean = fp != null && store.load().any { NetGuard.constantTimeEquals(it.fingerprint, fp) }

    /** Only one phone can be paired at a time: to pair another one, the paired one has to be revoked first. */
    @Synchronized fun hasPaired(): Boolean = store.load().isNotEmpty()

    /** A new secret (128 random bits), valid 5 minutes and once. Null if a phone is already paired (revoke it first). */
    @Synchronized fun newSecret(): String? {
        if (hasPaired()) return null
        val b = ByteArray(16); rnd.nextBytes(b)
        secret = Base64.getUrlEncoder().withoutPadding().encodeToString(b); expires = now() + 5 * 60_000
        return secret!!
    }
    @Synchronized fun cancelPairing() { secret = null }
    @Synchronized fun pairingOpen() = secret != null && now() < expires

    /** True if [given] is the open secret. The secret is used up when it matches, whatever happens next (a code is never tried twice). */
    @Synchronized fun claim(given: String): Boolean {
        val s = secret
        if (hasPaired()) { secret = null; return false }   // never a second phone, even with a valid code
        if (s == null || now() >= expires || !NetGuard.constantTimeEquals(s, given)) return false
        secret = null
        return true
    }

    fun cleanName(name: String) = name.filter { it.isLetterOrDigit() || it in " ._-" }.take(40).ifBlank { "phone" }

    /** Saves the device (after the owner of the host accepted it). False if a phone got paired in the meantime. */
    @Synchronized fun add(fp: String, name: String): Boolean {
        if (hasPaired()) return false
        store.save(listOf(PairedDevice(fp, cleanName(name), now())))
        return true
    }

    /** The code and the saving in one step, without asking the owner (tests). */
    fun pair(given: String, fp: String, name: String): Boolean = claim(given) && add(fp, name)
    @Synchronized fun revoke(fp: String) { store.save(store.load().filter { it.fingerprint != fp }) }
    @Synchronized fun revokeAll() { store.save(emptyList()); secret = null }
}

/**
 * The host side: the events that go to the remote phones, the messages that come from them, and the HTTP routes.
 * [onEvent] types: text, html, edit, media. A phone asks for what it has not seen with /app/events?after=N (long poll).
 */
class AppHost(private val book: PairingBook, private val throttle: AuthThrottle, private val filesDir: File, private val modelName: () -> String) {
    class Event(val id: Long, val json: String)
    private val events = ArrayList<Event>()
    private var nextEvent = 1L
    private val lock = Object()
    private var nextMid = 1
    private val files = HashMap<String, File>()
    /** What the remote phones wrote (Telegram-shaped updates, as strings of JSON); the Android side turns them into JSONObject. */
    val inbox = LinkedBlockingQueue<String>()
    /** Changes every time the host starts: a phone that remembers event numbers knows they restarted. */
    val epoch: Long = SecureRandom().nextLong() and Long.MAX_VALUE
    @Volatile var connectedSince = 0L
    var onPaired: (String) -> Unit = {}
    /** Looks up a piece of the host's offline documents by its number (the one in the sources under an answer); null if it does not exist. Set by the app. */
    var sourceProvider: (Long) -> SourceInfo? = { null }
    /**
     * Asked when a phone with a valid code wants to pair: shows the owner its name and key fingerprint and waits (the app: up to 60 s) for
     * Accept or Reject. A code that leaks (sent by a messenger) is then not enough to get in: the owner of the host sees who is asking.
     */
    var approvePairing: (name: String, fingerprint: String) -> Boolean = { _, _ -> true }

    companion object {
        const val MAX_UPLOAD = 32 * 1024 * 1024
        val OWN_AUTH_PATHS = setOf("/app/pair")
        private val SAFE = Regex("[^A-Za-z0-9._-]")
        private fun rid() = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }

    fun authenticate(): (HttpHead, Peer) -> Boolean = { _, peer -> book.isAuthorized(peer.certFingerprint()) }

    // ---- what the engine sends
    fun newMid(): Int = synchronized(lock) { nextMid++ }
    fun post(fields: Map<String, Any?>) {
        synchronized(lock) {
            val id = nextEvent++
            events.add(Event(id, Json.write(fields + ("id" to id))))
            while (events.size > 500) events.removeAt(0)
            lock.notifyAll()
        }
    }
    /** Offers a file to the phones; returns the id they download it with. */
    fun offerFile(f: File): String { val id = rid(); synchronized(lock) { files[id] = f; if (files.size > 200) files.remove(files.keys.first()) }; return id }
    fun clearAll() { synchronized(lock) { events.clear(); files.clear() } }

    private fun eventsAfter(after: Long, waitMs: Long): List<Event> {
        val end = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            while (true) {
                val l = events.filter { it.id > after }
                if (l.isNotEmpty()) return l
                val left = end - System.currentTimeMillis()
                if (left <= 0) return emptyList()
                lock.wait(left)
            }
        }
    }

    // ---- routes
    fun handle(req: HttpRequest, resp: HttpResponder, peer: Peer) {
        try {
            when (req.path) {
                "/app/pair" -> pair(req, resp, peer)
                "/app/status" -> resp.json(200, Json.write(mapOf("ok" to true, "model" to modelName(), "epoch" to epoch)))
                "/app/events" -> {
                    val q = (req.head.query ?: "").split('&').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
                    val after = q["after"]?.toLongOrNull() ?: 0L
                    val wait = (q["wait"]?.toLongOrNull() ?: 0L).coerceIn(0L, 25L) * 1000
                    if (connectedSince == 0L) connectedSince = System.currentTimeMillis()
                    val l = eventsAfter(after, wait)
                    resp.json(200, "{\"epoch\":$epoch,\"events\":[" + l.joinToString(",") { it.json } + "],\"last\":" + (l.lastOrNull()?.id ?: after) + "}")
                }
                "/app/send" -> {
                    need(req, "POST")
                    val m = Json.parseObject(String(req.body, Charsets.UTF_8))
                    val text = (m["text"] as? String).orEmpty().take(20_000)
                    val upload = m["file"] as? String
                    val message = LinkedHashMap<String, Any?>()
                    message["chat"] = mapOf("id" to 1L); message["date"] = System.currentTimeMillis() / 1000
                    if (upload != null) {
                        val f = File(filesDir, "up_" + upload.replace(SAFE, "_"))
                        if (!f.exists()) throw HttpError(400, "unknown file")
                        message["photo"] = listOf(mapOf("file_id" to f.absolutePath)); if (text.isNotBlank()) message["caption"] = text
                    } else message["text"] = text
                    if (inbox.size < 100) inbox.offer(Json.write(mapOf("message" to message))) else throw HttpError(429, "too many messages waiting")
                    resp.json(200, "{\"ok\":true}")
                }
                "/app/upload" -> {
                    need(req, "POST")
                    val name = rid() + "_" + ((req.head.query ?: "").substringAfter("name=", "photo.jpg").substringBefore('&').replace(SAFE, "_").take(60))
                    filesDir.mkdirs()
                    filesDir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }?.forEach { it.delete() }   // do not fill the phone
                    File(filesDir, "up_$name").writeBytes(req.body)
                    resp.json(200, Json.write(mapOf("file" to name)))
                }
                "/app/source" -> {
                    // A paired phone asks for the document behind a source of an answer: the passage, its page and the original file (to show it with the quote).
                    val q = (req.head.query ?: "").split('&').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
                    val id = q["chunk"]?.toLongOrNull() ?: throw HttpError(400, "bad request")
                    val s = sourceProvider(id) ?: throw HttpError(404, "no such source")
                    val f = s.file?.takeIf { it.exists() }
                    resp.json(200, Json.write(mapOf("name" to s.name, "page" to s.page.toLong(), "text" to s.text, "pdf" to s.isPdf, "size" to (f?.length() ?: 0L), "mtime" to (f?.lastModified() ?: 0L), "file" to f?.let { offerFile(it) })))
                }
                "/app/unpair" -> { need(req, "POST"); peer.certFingerprint()?.let { book.revoke(it) }; resp.json(200, "{\"ok\":true}") }
                else -> if (req.path.startsWith("/app/file/")) {
                    val f = synchronized(lock) { files[req.path.removePrefix("/app/file/")] }
                    if (f == null || !f.exists()) throw HttpError(404, "no such file") else resp.file(f)
                } else throw HttpError(404, "not found")
            }
        } catch (e: HttpError) { if (!resp.hasStarted) resp.json(e.status, Json.write(mapOf("error" to e.message))) }
        catch (e: JsonError) { if (!resp.hasStarted) resp.json(400, Json.write(mapOf("error" to "bad json"))) }
    }

    private fun need(req: HttpRequest, m: String) { if (req.method != m) throw HttpError(405, "method not allowed") }

    private fun pair(req: HttpRequest, resp: HttpResponder, peer: Peer) {
        need(req, "POST")
        val fp = peer.certFingerprint() ?: throw HttpError(401, "certificate required")
        val m = Json.parseObject(String(req.body, Charsets.UTF_8))
        if (!book.claim((m["secret"] as? String).orEmpty())) {
            throttle.failure(peer.address)
            resp.json(401, Json.write(mapOf("error" to "wrong or expired code"))); return
        }
        val name = book.cleanName((m["name"] as? String).orEmpty())
        if (!approvePairing(name, fp) || !book.add(fp, name)) {
            resp.json(403, Json.write(mapOf("error" to "the owner of the host did not accept the pairing"))); return
        }
        throttle.success(peer.address); onPaired(fp)
        resp.json(200, Json.write(mapOf("ok" to true, "model" to modelName())))
    }
}

/** The remote side: talks to the host over TLS, pinned to the host key. */
class AppClient(private val host: String, private val port: Int, private val ctx: SSLContext, private val connectMs: Int = 8000) {
    private val MAX_DOWNLOAD = 200L * 1024 * 1024
    private fun open(path: String, method: String, readTimeoutMs: Int): HttpsURLConnection {
        val c = URL("https://$host:$port$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = ctx.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }   // identity is the pinned key, not a name
        c.requestMethod = method; c.connectTimeout = connectMs; c.readTimeout = readTimeoutMs
        return c
    }
    private fun read(c: HttpsURLConnection): Pair<Int, String> {
        val st = c.responseCode
        val t = (if (st >= 400) c.errorStream else c.inputStream)?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
        return st to t
    }
    private fun post(path: String, body: ByteArray, type: String, timeout: Int = 30_000): Pair<Int, String> {
        val c = open(path, "POST", timeout); c.doOutput = true; c.setRequestProperty("Content-Type", type); c.setFixedLengthStreamingMode(body.size)
        c.outputStream.use { it.write(body) }; return read(c)
    }

    /** Pairs this phone with the host. Returns the model name, or throws. */
    fun pair(secret: String, deviceName: String): String {
        val (st, t) = post("/app/pair", Json.write(mapOf("secret" to secret, "name" to deviceName)).toByteArray(), "application/json", 75_000)   // the host waits up to 60 s for its owner to accept
        if (st != 200) throw IOException(if (st == 401) "wrong or expired code" else if (st == 403) "the host did not accept the pairing" else "host answered $st")
        return (Json.parseObject(t)["model"] as? String).orEmpty()
    }
    /** True if the host with the pinned key answers here and still knows this phone (used to find the host again at another address). */
    fun probe(): Boolean {
        val c = open("/app/status", "GET", 3000)
        return try { c.responseCode == 200 } finally { c.disconnect() }
    }
    fun status(): String {
        val (st, t) = read(open("/app/status", "GET", 10_000)); if (st != 200) throw IOException("status $st")
        val m = Json.parseObject(t); hostEpoch = (m["epoch"] as? Long) ?: 0
        return (m["model"] as? String).orEmpty()
    }

    /** Events after [after] (waits up to [waitSec] seconds). Returns the events and the last id. */
    @Volatile var hostEpoch: Long = 0
    fun events(after: Long, waitSec: Int): Pair<List<Map<String, Any?>>, Long> {
        val (st, t) = read(open("/app/events?after=$after&wait=$waitSec", "GET", (waitSec + 10) * 1000))
        if (st == 401) throw IOException("not paired (any more)")
        if (st != 200) throw IOException("events $st")
        val m = Json.parseObject(t)
        hostEpoch = (m["epoch"] as? Long) ?: 0
        @Suppress("UNCHECKED_CAST") val list = (m["events"] as? List<Map<String, Any?>>).orEmpty()
        return list to ((m["last"] as? Long) ?: after)
    }
    /** The document behind source [chunkId] of an answer: name, page, text, "pdf", "size", "mtime" and "file" (an id for [download]; null if the host has no original). */
    fun source(chunkId: Long): Map<String, Any?>? {
        val (st, t) = read(open("/app/source?chunk=$chunkId", "GET", 15_000))
        if (st == 404) return null
        if (st != 200) throw IOException("source $st")
        return Json.parseObject(t)
    }
    fun send(text: String, uploadedFile: String? = null) {
        val (st, _) = post("/app/send", Json.write(mapOf("text" to text, "file" to uploadedFile)).toByteArray(), "application/json")
        if (st != 200) throw IOException("send $st")
    }
    fun upload(f: File): String {
        if (f.length() > AppHost.MAX_UPLOAD) throw IOException("file too large")
        val (st, t) = post("/app/upload?name=" + f.name.replace(Regex("[^A-Za-z0-9._-]"), "_"), f.readBytes(), "application/octet-stream", 120_000)
        if (st != 200) throw IOException("upload $st")
        return Json.parseObject(t)["file"] as String
    }
    fun download(id: String, dest: File): Boolean {
        val c = open("/app/file/" + id.replace(Regex("[^A-Za-z0-9]"), ""), "GET", 120_000)
        if (c.responseCode != 200) { c.disconnect(); return false }
        // a file from the host is capped (a damaged or hostile host cannot fill this phone)
        var total = 0L
        dest.outputStream().use { o -> c.inputStream.use { i ->
            val buf = ByteArray(16 * 1024)
            while (true) { val n = i.read(buf); if (n < 0) break; total += n; if (total > MAX_DOWNLOAD) { dest.delete(); return false }; o.write(buf, 0, n) }
        } }
        return true
    }
    fun unpair() { try { post("/app/unpair", ByteArray(0), "application/json", 8000) } catch (_: Exception) {} }
}
