// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** The other end of a connection. */
class Peer(val address: String, val socket: Socket) {
    /** SHA-256 (hex, upper case, colons) of the public key of the certificate the peer showed in the TLS handshake (mutual TLS), or null. */
    fun certFingerprint(): String? = try {
        ((socket as? SSLSocket)?.session?.peerCertificates?.firstOrNull() as? java.security.cert.X509Certificate)?.publicKey?.let { CertBuilder.keyFingerprint(it) }
    } catch (_: Exception) { null }
}

/** Authentication by key: "Authorization: Bearer <key>" or "x-api-key: <key>", compared in constant time. */
fun keyAuth(apiKey: () -> String): (HttpHead, Peer) -> Boolean = { head, _ ->
    val c = NetGuard.credential(head)
    c != null && NetGuard.constantTimeEquals(c, apiKey())
}

/**
 * The listener of the network server. One thread per connection, at most [maxConnections]; every connection is closed after one request.
 * Order of the checks (nothing of the application is read before it passes): peer in a private range -> head -> browser rules -> throttle ->
 * credential -> body -> API.
 */
class ApiServer(
    private val handler: (HttpRequest, HttpResponder, Peer) -> Unit,
    /** Decides whether a request may go on (the key for the computer API, the phone's certificate for the phone-to-phone link). */
    private val authenticate: (HttpHead, Peer) -> Boolean,
    /** Host names the clients may use (the phone's IPs); anything else is refused (DNS rebinding). */
    private val allowedHosts: Set<String>,
    private val tls: SSLContext?,
    private val limits: Limits = Limits(),
    private val maxConnections: Int = 16,
    /** Open connections one address may have: a device on the network cannot use up every slot by opening sockets and sending nothing. */
    private val maxPerAddress: Int = 6,
    /** Mutual TLS: every client must show a certificate (the app layer decides which are authorised). */
    private val requireClientCert: Boolean = false,
    private val log: (String) -> Unit = {},
    val throttle: AuthThrottle = AuthThrottle(),
    /** Paths that do their own check in the handler (pairing: a one-time secret); they never reset the failure counter. */
    private val ownAuthPaths: Set<String> = emptySet(),
    /** Which addresses count as private (the tests widen it to loopback; the app never passes it). */
    private val isPrivate: (InetAddress) -> Boolean = NetGuard::isPrivate
) {
    private var server: ServerSocket? = null
    private var acceptor: Thread? = null
    private val perAddress = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val pool = ThreadPoolExecutor(0, maxConnections, 30, TimeUnit.SECONDS, SynchronousQueue())
    @Volatile private var running = false

    val port: Int get() = server?.localPort ?: -1
    val isRunning: Boolean get() = running

    /** Opens the port on [bind] (the address of the Wi-Fi interface: never 0.0.0.0). Throws if the address is not private. */
    fun start(bind: InetAddress, port: Int) {
        require(isPrivate(bind)) { "the server only listens on a private address" }
        val ss: ServerSocket = if (tls != null) {
            (tls.serverSocketFactory.createServerSocket() as SSLServerSocket).also { s ->
                val protos = s.supportedProtocols.toSet()
                s.enabledProtocols = if ("TLSv1.3" in protos) arrayOf("TLSv1.3") else arrayOf("TLSv1.2")   // Android 9 has no 1.3
                if (requireClientCert) s.needClientAuth = true
            }
        } else ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bind, port), 16)
        server = ss; running = true
        acceptor = Thread({ acceptLoop(ss) }, "latas-api-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: IOException) {}
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val s = try { ss.accept() } catch (e: IOException) { if (running) log("accept: ${e.javaClass.simpleName}"); break }
            try {
                if (!isPrivate(s.inetAddress)) { s.close(); continue }   // never talks to a public address
                val who = s.inetAddress.hostAddress ?: "?"
                val n = perAddress.getOrPut(who) { java.util.concurrent.atomic.AtomicInteger() }
                if (n.incrementAndGet() > maxPerAddress) { n.decrementAndGet(); s.close(); continue }
                pool.execute { try { serve(s) } finally { if (n.decrementAndGet() <= 0) perAddress.remove(who, n) } }
            } catch (e: RejectedExecutionException) { try { s.close() } catch (_: IOException) {} }
        }
    }

    private fun serve(s: Socket) {
        val who = s.inetAddress.hostAddress ?: "?"
        s.use { sock ->
            try {
                sock.tcpNoDelay = true
                sock.soTimeout = 10_000
                val input = sock.getInputStream().buffered(8192)
                val resp = HttpResponder(sock.getOutputStream().buffered(8192))
                var status = 0
                try {
                    val head = HttpParser.readHead(input, limits)
                    if (NetGuard.browserAttack(head, allowedHosts)) { status = 403; resp.json(403, err("forbidden")); return }
                    val wait = throttle.blockedSeconds(who)
                    if (wait > 0) { status = 429; resp.json(429, err("too many attempts"), mapOf("Retry-After" to wait.toString())); return }
                    val peer = Peer(who, sock)
                    if (head.path !in ownAuthPaths) {
                        if (!authenticate(head, peer)) {
                            throttle.failure(who); status = 401
                            resp.json(401, err("unauthorized"), mapOf("WWW-Authenticate" to "Bearer")); return
                        }
                        throttle.success(who)
                    }
                    if (head.header("expect")?.equals("100-continue", true) == true) resp.continue100()
                    sock.soTimeout = 30_000
                    // a path that does its own check runs before anybody is authenticated: it only gets a tiny body (a stranger cannot make the phone hold megabytes)
                    val body = HttpParser.readBody(head, input, if (head.path in ownAuthPaths) Limits(maxBodyBytes = 4096) else limits)
                    val req = HttpRequest(head, body)
                    sock.soTimeout = 0
                    status = 200   // the handler writes the real status
                    handler(req, resp, peer)
                    log("${head.method} ${head.path} from $who")   // never the key, never the text
                } catch (e: HttpError) {
                    status = e.status
                    if (!resp.hasStarted) resp.json(e.status, err(e.message))
                } catch (e: java.net.SocketTimeoutException) {
                    if (!resp.hasStarted) resp.json(408, err("timeout"))
                } catch (e: ApiError) {
                    if (!resp.hasStarted) resp.json(e.status, err(e.message))
                }
                if (status >= 400) log("refused $status from $who")
            } catch (e: IOException) {
                // the client left, or the TLS handshake failed: nothing to say
            } catch (e: Exception) {
                log("error ${e.javaClass.simpleName}")
            }
        }
    }

    private fun err(m: String) = Json.write(mapOf("error" to mapOf("message" to m, "type" to "invalid_request_error")))
}
