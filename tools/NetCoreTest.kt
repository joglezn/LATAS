// SPDX-License-Identifier: AGPL-3.0-only
// Test of the HTTP layer of the network server (see tools/test_net_core.sh).
import com.localai.latas.net.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress

var failures = 0
var checks = 0
fun check(cond: Boolean, what: String) { checks++; if (!cond) { failures++; println("FAIL: $what") } }
fun status(raw: String, body: Boolean = false): Int? = try {
    val s = ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))
    val h = HttpParser.readHead(s)
    if (body) HttpParser.readBody(h, s)
    null
} catch (e: HttpError) { e.status }

fun main() {
    // a good request
    val good = "POST /v1/chat/completions?x=1 HTTP/1.1\r\nHost: 192.168.1.5:8080\r\nAuthorization: Bearer abc\r\nContent-Length: 5\r\n\r\nhello"
    val s = ByteArrayInputStream(good.toByteArray())
    val h = HttpParser.readHead(s)
    check(h.method == "POST" && h.path == "/v1/chat/completions" && h.query == "x=1", "parse target")
    check(String(HttpParser.readBody(h, s)) == "hello", "parse body")
    check(NetGuard.credential(h) == "abc", "bearer")
    check(NetGuard.credential(HttpParser.readHead(ByteArrayInputStream("GET / HTTP/1.1\r\nx-api-key: k1\r\nHost: a\r\n\r\n".toByteArray()))) == "k1", "x-api-key")

    // refusals
    check(status("GET / HTTP/2\r\nHost: a\r\n\r\n") == 505, "version")
    check(status("TRACE / HTTP/1.1\r\nHost: a\r\n\r\n") == 405, "method")
    check(status("GET http://evil/ HTTP/1.1\r\nHost: a\r\n\r\n") == 400, "absolute url")
    check(status("GET //evil HTTP/1.1\r\nHost: a\r\n\r\n") == 400, "double slash")
    check(status("GET /a/../b HTTP/1.1\r\nHost: a\r\n\r\n") == 400, "dotdot")
    check(status("GET /a%2e%2e/b HTTP/1.1\r\nHost: a\r\n\r\n") == 400, "percent")
    check(status("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n") == 400, "repeated host")
    check(status("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\nxx", true) == 400, "repeated content-length")
    check(status("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\nx", true) == 411, "chunked")
    check(status("POST / HTTP/1.1\r\nHost: a\r\n\r\n", true) == 411, "post without length")
    check(status("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: -1\r\n\r\n", true) == 400, "negative length")
    check(status("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 99999999\r\n\r\n", true) == 413, "body too large")
    check(status("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 10\r\n\r\nshort", true) == 400, "body cut short")
    check(status("GET / HTTP/1.1\r\nHost: a\r\n X: folded\r\n\r\n") == 400, "folded header")
    check(status("GET / HTTP/1.1\r\nHost: a\r\nBad Header: x\r\n\r\n") == 400, "space in name")
    check(status("GET / HTTP/1.1\r\nHost: a\r\nX: a\u0001b\r\n\r\n") == 400, "control char in value")
    check(status("GET / HTTP/1.1\r\nHost: a\r\n" + "X-A: b\r\n".repeat(70) + "\r\n") == 431, "too many headers")
    check(status("GET / HTTP/1.1\r\nHost: a\r\nX: " + "a".repeat(20000) + "\r\n\r\n") == 431, "headers too large")
    check(status("GET /" + "a".repeat(3000) + " HTTP/1.1\r\nHost: a\r\n\r\n") == 414, "target too long")
    check(status("GET / HTTP/1.1\r\nHost: a\r\n") == 400, "closed before the blank line")
    check(status("GET / HTTP/1.1\nHost: a\n\n") == 400, "bare LF")

    // slowloris: bytes that trickle in cannot keep the connection for longer than the deadline
    val slow = object : java.io.InputStream() { var n = 0; override fun read(): Int { Thread.sleep(40); return "GET / HTTP/1.1\r\nX: ".getOrElse(n++ % 20) { 'a' }.code } }
    check(try { HttpParser.readHead(slow, Limits(headDeadlineMs = 300)); false } catch (e: HttpError) { e.status == 408 }, "slowloris is cut by the head deadline")

    // fuzz: whatever arrives, the parsers fail only in the expected way (no crash, no hang, no other exception)
    val rnd = java.util.Random(42)
    val seeds = listOf("GET /v1/models HTTP/1.1\r\nHost: a\r\nAuthorization: Bearer x\r\n\r\n", "POST /v1/chat/completions HTTP/1.1\r\nContent-Length: 12\r\nHost: a\r\n\r\n{\"a\":[1,2]}")
    var odd = 0
    repeat(20000) {
        val b = seeds[rnd.nextInt(seeds.size)].toByteArray(Charsets.ISO_8859_1)
        repeat(1 + rnd.nextInt(6)) { when (rnd.nextInt(3)) { 0 -> b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte(); 1 -> if (b.size > 3) b[rnd.nextInt(b.size)] = "\r\n: ".random().code.toByte(); else -> b[rnd.nextInt(b.size)] = 0 } }
        try { val s = ByteArrayInputStream(b); val h = HttpParser.readHead(s); HttpParser.readBody(h, s) } catch (e: HttpError) {} catch (e: Throwable) { odd++ ; if (odd < 3) println("fuzz http: " + e) }
    }
    check(odd == 0, "http fuzz: $odd unexpected exceptions")
    val jseeds = listOf("{\"a\":[1,2.5,\"x\\u00e9\",true,null],\"b\":{\"c\":-12e3}}", "[[[[1]]]]", "\"abc\\n\"")
    var jodd = 0
    repeat(30000) {
        val sb = StringBuilder(jseeds[rnd.nextInt(jseeds.size)])
        repeat(1 + rnd.nextInt(5)) { if (sb.isNotEmpty()) sb.setCharAt(rnd.nextInt(sb.length), "{}[]\":,\\-+.eE0123456789tfnu \u0000".random()) }
        try { Json.parse(sb.toString()) } catch (e: JsonError) {} catch (e: Throwable) { jodd++; if (jodd < 3) println("fuzz json: " + e) }
    }
    check(jodd == 0, "json fuzz: $jodd unexpected exceptions")
    check(try { Json.parse("[".repeat(100000)); false } catch (e: JsonError) { true }, "very deep JSON is refused, no stack overflow")

    // private addresses
    for (ok in listOf("10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "100.64.0.1", "100.127.1.1", "169.254.1.1", "fd7a:115c:a1e0::1", "fe80::1", "::ffff:192.168.1.9"))
        check(NetGuard.isPrivate(InetAddress.getByName(ok)), "private $ok")
    for (bad in listOf("8.8.8.8", "172.15.0.1", "172.32.0.1", "100.63.0.1", "100.128.0.1", "192.169.0.1", "1.1.1.1", "2606:4700::1111", "::ffff:8.8.8.8", "127.0.0.1"))
        check(!NetGuard.isPrivate(InetAddress.getByName(bad)), "public $bad")

    // browser attacks
    val allowed = setOf("192.168.1.5")
    fun head(vararg lines: String) = HttpParser.readHead(ByteArrayInputStream((("GET / HTTP/1.1\r\n" + lines.joinToString("") { it + "\r\n" }) + "\r\n").toByteArray()))
    check(!NetGuard.browserAttack(head("Host: 192.168.1.5:8443"), allowed), "own host passes")
    check(NetGuard.browserAttack(head("Host: evil.example.com"), allowed), "rebinding host refused")
    check(NetGuard.browserAttack(head("Host: 192.168.1.5", "Origin: https://evil.example"), allowed), "origin refused")
    check(NetGuard.browserAttack(head("X: y"), allowed), "no host refused")
    check(NetGuard.hostOnly("[fd7a::1]:8443") == "[fd7a::1]" && NetGuard.hostOnly("Phone.Local:1") == "phone.local", "hostOnly")

    // constant time compare
    check(NetGuard.constantTimeEquals("abc", "abc") && !NetGuard.constantTimeEquals("abc", "abd") && !NetGuard.constantTimeEquals("abc", "abcd"), "compare")

    // throttle
    var t = 0L
    val th = AuthThrottle { t }
    repeat(4) { th.failure("a") }
    check(th.blockedSeconds("a") == 0, "4 failures: not blocked")
    th.failure("a")
    check(th.blockedSeconds("a") in 1..1, "5th failure blocks 1 s")
    t += 2000; th.failure("a")
    check(th.blockedSeconds("a") == 2, "next block 2 s")
    repeat(20) { t += 1_000_000; th.failure("a") }
    check(th.blockedSeconds("a") <= 900, "never more than 15 min")
    th.success("a"); check(th.blockedSeconds("a") == 0, "success clears")
    check(th.blockedSeconds("b") == 0, "others not affected")

    // responder
    val bo = ByteArrayOutputStream(); val r = HttpResponder(bo)
    r.json(401, "{\"error\":1}")
    val txt = bo.toString("UTF-8")
    check(txt.startsWith("HTTP/1.1 401 Unauthorized\r\n") && txt.contains("Content-Length: 11\r\n") && txt.contains("Connection: close") &&
          !txt.contains("Access-Control", true), "json reply, no CORS")
    val b2 = ByteArrayOutputStream(); val r2 = HttpResponder(b2); r2.startSse(); r2.sse("{\"a\":1}", "x")
    check(b2.toString().endsWith("event: x\ndata: {\"a\":1}\n\n") && b2.toString().contains("text/event-stream"), "sse")
    CertTest.run()
    println("$checks checks, $failures failures")
    if (failures > 0) System.exit(1)
}

// ---- certificate builder (run from main through the test below) ----
object CertTest {
    fun run() {
        val kpg = java.security.KeyPairGenerator.getInstance("EC"); kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val now = java.util.Date()
        val der = CertBuilder.selfSigned(kp.public, "LATAS", listOf(InetAddress.getByName("192.168.1.5"), InetAddress.getByName("fd7a:115c:a1e0::5")),
            listOf("latas.local"), byteArrayOf(0x01, 0x80.toByte(), 0x33), java.util.Date(now.time - 86400000), java.util.Date(now.time + 365L * 86400000), true) { tbs ->
            val s = java.security.Signature.getInstance("SHA256withECDSA"); s.initSign(kp.private); s.update(tbs); s.sign()
        }
        val cert = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as java.security.cert.X509Certificate
        cert.verify(kp.public)   // throws if the signature does not match
        cert.checkValidity()
        check(cert.subjectX500Principal.name.contains("LATAS"), "subject")
        check(cert.publicKey == kp.public, "public key inside")
        check(cert.basicConstraints == -1, "not a CA")
        check(cert.keyUsage[0], "digitalSignature")
        check(cert.extendedKeyUsage.containsAll(listOf("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2")), "server and client auth")
        val san = cert.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }
        check(san.contains(7 to "192.168.1.5") && san.contains(2 to "latas.local") && san.any { it.first == 7 && it.second.startsWith("fd7a") }, "SAN $san")
        check(cert.serialNumber.signum() == 1, "positive serial")
        check(CertBuilder.keyFingerprint(kp.public).length == 95, "fingerprint format")
        java.io.File(System.getProperty("java.io.tmpdir"), "latas_test_cert.der").writeBytes(der)
    }
}
