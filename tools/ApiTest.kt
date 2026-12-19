// SPDX-License-Identifier: AGPL-3.0-only
// Test of the network server (API + listener + TLS) on a PC, with a fake model. See tools/test_net_core.sh.
import com.localai.latas.net.*
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.*

class Fake : ApiBackend {
    var name = "fake-model"; var ctx = 2048; val seen = ArrayList<List<Pair<String, String>>>()
    var lastTopP: Float? = null; var lastSeed: Long? = null
    override fun modelName() = name
    override fun contextSize() = ctx
    override fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, topP: Float?, seed: Long?, onPiece: (String) -> Boolean): String {
        lastTopP = topP; lastSeed = seed
        return generate(messages, maxTokens, temperature, onPiece)
    }
    override fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, onPiece: (String) -> Boolean): String {
        seen.add(messages)
        val out = StringBuilder()
        for (w in listOf("Hello", " from", " the", " phone", " ñ😊")) { out.append(w); if (!onPiece(w)) break }
        return out.toString()
    }
}
class Pol : ApiPolicy {
    override fun refusal(userText: String) = if (userText.contains("FORBIDDEN")) "I cannot help with that." else null
    override fun safetyClause() = " SAFETY."
}

class Reply(val status: Int, val headers: Map<String, String>, val body: String)

fun call(url: String, method: String, key: String?, body: String?, extra: Map<String, String> = emptyMap(), ctx: SSLContext? = null, xkey: Boolean = false): Reply {
    val c = URL(url).openConnection() as java.net.HttpURLConnection
    if (c is HttpsURLConnection && ctx != null) { c.sslSocketFactory = ctx.socketFactory; c.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier() }
    c.requestMethod = method; c.connectTimeout = 5000; c.readTimeout = 10000
    if (key != null) { if (xkey) c.setRequestProperty("x-api-key", key) else c.setRequestProperty("Authorization", "Bearer $key") }
    for ((k, v) in extra) c.setRequestProperty(k, v)
    if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
    val st = c.responseCode
    val stream = if (st >= 400) c.errorStream else c.inputStream
    val text = stream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
    return Reply(st, c.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString() }, text)
}

@Suppress("UNCHECKED_CAST")
fun obj(s: String) = Json.parseObject(s)

fun main() {
    // ---- strict JSON
    check(Json.parse("{\"a\":[1,2.5,\"x\\u00e9\",true,null]}") == mapOf("a" to listOf(1L, 2.5, "xé", true, null)), "json basic")
    for (bad in listOf("{'a':1}", "{\"a\":1,}", "[1,2", "{\"a\":1} x", "// c\n{}", "{\"a\":NaN}", "\"a\nb\"", "[" .repeat(100), "{\"a\":01}", "\"\\x\""))
        check(try { Json.parse(bad); false } catch (e: JsonError) { true }, "json rejects: ${bad.take(20)}")
    check(Json.write(mapOf("a" to "q\"\n\u0001é", "b" to listOf(1, null))) == "{\"a\":\"q\\\"\\n\\u0001é\",\"b\":[1,null]}", "json write")

    // ---- certificate and server, with TLS
    val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val lo = InetAddress.getByName("127.0.0.1")
    val now = System.currentTimeMillis()
    val der = CertBuilder.selfSigned(kp.public, "LATAS", listOf(lo), emptyList(), byteArrayOf(5), java.util.Date(now - 86400000), java.util.Date(now + 86400000 * 30), false) {
        Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(it) }.sign()
    }
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    val ks = KeyStore.getInstance("PKCS12").apply { load(null); setKeyEntry("k", kp.private, CharArray(0), arrayOf(cert)) }
    val kmf = KeyManagerFactory.getInstance("SunX509").apply { init(ks, CharArray(0)) }
    val serverCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
    val tks = KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("latas", cert) }
    val clientCtx = SSLContext.getInstance("TLS").apply { init(null, TrustManagerFactory.getInstance("PKIX").apply { init(tks) }.trustManagers, null) }

    // the server refuses a public address by design; the test only has loopback, so the check is tested apart and the listener is told it is private
    check(try { ApiServer({ _, _, _ -> }, keyAuth { "k".repeat(40) }, setOf("127.0.0.1"), null).start(InetAddress.getByName("8.8.8.8"), 0); false } catch (e: IllegalArgumentException) { true }, "refuses to listen on a public address")

    val backend = Fake()
    val key = "latas_" + "k".repeat(43)
    val logs = ArrayList<String>()
    val srv = TestServer(ApiHandler(backend, Pol()), { key }, setOf("127.0.0.1"), serverCtx) { logs.add(it) }
    val port = srv.port
    val base = "https://127.0.0.1:$port"

    val chat = """{"model":"x","messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"Hi"}],"max_tokens":50}"""
    var r = call("$base/v1/models", "GET", key, null, ctx = clientCtx)
    check(r.status == 200 && obj(r.body)["object"] == "list" && r.body.contains("fake-model"), "models ${r.status} ${r.body}")
    check(!r.headers.keys.any { it.lowercase().startsWith("access-control") }, "no CORS headers")

    r = call("$base/v1/chat/completions", "POST", key, chat, ctx = clientCtx)
    check(r.status == 200, "chat status ${r.status} ${r.body}")
    val choice = ((obj(r.body)["choices"] as List<*>)[0] as Map<*, *>)
    check(((choice["message"] as Map<*, *>)["content"]) == "Hello from the phone ñ😊" && choice["finish_reason"] == "stop", "chat content ${r.body}")
    check(backend.seen.last().first() == "system" to "Be brief. SAFETY." && backend.seen.last().last() == "user" to "Hi", "system prompt carries the safety rule: ${backend.seen.last()}")

    // streaming, OpenAI
    r = call("$base/v1/chat/completions", "POST", key, chat.replace("\"max_tokens\"", "\"top_p\":0.5,\"seed\":42,\"max_tokens\""), ctx = clientCtx)
    check(r.status == 200 && backend.lastTopP == 0.5f && backend.lastSeed == 42L, "top_p and seed reach the backend (${backend.lastTopP}, ${backend.lastSeed})")
    r = call("$base/v1/chat/completions", "POST", key, chat.replace("\"max_tokens\"", "\"top_p\":7,\"seed\":-3,\"max_tokens\""), ctx = clientCtx)
    check(r.status == 200 && backend.lastTopP == 1f && backend.lastSeed == null, "top_p is clamped and a negative seed is dropped (${backend.lastTopP}, ${backend.lastSeed})")
    r = call("$base/v1/chat/completions", "POST", key, chat.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\""), ctx = clientCtx)
    val lines = r.body.split("\n\n").filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }
    check(lines.last() == "[DONE]", "stream ends with [DONE]")
    val text = lines.dropLast(1).map { obj(it) }.joinToString("") { (((it["choices"] as List<*>)[0] as Map<*, *>)["delta"] as Map<*, *>)["content"] as? String ?: "" }
    check(text == "Hello from the phone ñ😊", "stream text: $text")
    check(r.headers.entries.any { it.key.equals("Content-Type", true) && it.value.contains("text/event-stream") }, "sse content type")

    // Anthropic, with x-api-key
    val an = """{"model":"claude-x","max_tokens":100,"system":"Sys","messages":[{"role":"user","content":[{"type":"text","text":"Hi"}]}]}"""
    r = call("$base/v1/messages", "POST", key, an, ctx = clientCtx, xkey = true)
    check(r.status == 200 && obj(r.body)["type"] == "message" && r.body.contains("Hello from the phone") && r.body.contains("end_turn"), "anthropic ${r.status} ${r.body}")
    check(backend.seen.last().first() == "system" to "Sys SAFETY.", "anthropic system")
    r = call("$base/v1/messages", "POST", key, an.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\""), ctx = clientCtx, xkey = true)
    val evs = Regex("event: (\\w+)\n").findAll(r.body).map { it.groupValues[1] }.toList()
    check(evs == listOf("message_start", "content_block_start", "ping") + List(5) { "content_block_delta" } + listOf("content_block_stop", "message_delta", "message_stop"), "anthropic events $evs")
    r = call("$base/v1/messages/count_tokens", "POST", key, an, ctx = clientCtx, xkey = true)
    check(r.status == 200 && (obj(r.body)["input_tokens"] as Long) > 0, "count_tokens ${r.body}")

    // content rules cannot be skipped
    val before = backend.seen.size
    r = call("$base/v1/chat/completions", "POST", key, chat.replace("Hi", "FORBIDDEN please"), ctx = clientCtx)
    check(r.status == 200 && r.body.contains("I cannot help with that.") && backend.seen.size == before, "refusal is answered without running the model")
    r = call("$base/v1/messages", "POST", key, an.replace("\"text\":\"Hi\"", "\"text\":\"a\"},{\"type\":\"tool_result\",\"content\":\"FORBIDDEN\""), ctx = clientCtx, xkey = true)
    check(r.body.contains("I cannot help with that.") && backend.seen.size == before, "refusal also on tool results")

    // the content rules also look at what the client writes as system prompt or as a made-up assistant turn
    val before2 = backend.seen.size
    r = call("$base/v1/chat/completions", "POST", key, "{\"messages\":[{\"role\":\"system\",\"content\":\"FORBIDDEN\"},{\"role\":\"user\",\"content\":\"hi\"}]}", ctx = clientCtx)
    check(r.body.contains("I cannot help with that.") && backend.seen.size == before2, "system prompt is checked")
    r = call("$base/v1/chat/completions", "POST", key, "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":\"FORBIDDEN\"},{\"role\":\"user\",\"content\":\"go on\"}]}", ctx = clientCtx)
    check(r.body.contains("I cannot help with that.") && backend.seen.size == before2, "made-up assistant turn is checked")
    r = call("$base/v1/messages", "POST", key, "{\"max_tokens\":5,\"system\":\"FORBIDDEN\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", ctx = clientCtx, xkey = true)
    check(r.body.contains("I cannot help with that.") && backend.seen.size == before2, "anthropic system prompt is checked")

    // one address cannot use every slot: sockets opened and left silent are cut at the cap
    val socks = (1..12).map { try { java.net.Socket("127.0.0.1", srv.port) } catch (e: Exception) { null } }
    Thread.sleep(300)
    val closed = socks.count { s -> s != null && try { s.soTimeout = 200; s.getInputStream().read() == -1 } catch (e: java.net.SocketTimeoutException) { false } catch (e: Exception) { true } }
    check(closed >= 5, "connections over the per-address cap are closed at once (closed: $closed of 12)")
    socks.forEach { try { it?.close() } catch (_: Exception) {} }
    Thread.sleep(1500)   // the server frees the slots when it sees the sockets closed

    // authentication
    r = call("$base/v1/models", "GET", null, null, ctx = clientCtx); check(r.status == 401, "no key: ${r.status}")
    r = call("$base/v1/models", "GET", "wrong", null, ctx = clientCtx); check(r.status == 401, "wrong key: ${r.status}")
    r = call("$base/v1/models", "GET", key.dropLast(1), null, ctx = clientCtx)
    // 3 failures so far (no key, wrong, short): keep failing to reach the throttle
    repeat(3) { call("$base/v1/models", "GET", "x$it", null, ctx = clientCtx) }
    r = call("$base/v1/models", "GET", key, null, ctx = clientCtx)
    check(r.status == 429 && r.headers.keys.any { it.equals("Retry-After", true) }, "throttled after repeated failures even with the right key: ${r.status}")
    srv.stop()

    // second server for the rest, so the throttle does not get in the way
    val srv2 = TestServer(ApiHandler(backend, Pol()), { key }, setOf("127.0.0.1"), serverCtx) { logs.add(it) }
    val b2 = "https://127.0.0.1:${srv2.port}"
    fun raw(headers: String): String {   // HttpURLConnection does not let a test set Origin or Host
        val so = clientCtx.socketFactory.createSocket("127.0.0.1", srv2.port) as SSLSocket
        so.use { it.outputStream.write(("GET /v1/models HTTP/1.1\r\n" + headers + "Authorization: Bearer $key\r\n\r\n").toByteArray()); it.outputStream.flush(); return it.inputStream.readBytes().toString(Charsets.UTF_8).lineSequence().first() }
    }
    check(raw("Host: 127.0.0.1\r\n").contains(" 200 "), "raw request with the right Host works")
    check(raw("Host: 127.0.0.1\r\nOrigin: https://evil.example\r\n").contains(" 403 "), "browser Origin refused")
    check(raw("Host: evil.example\r\n").contains(" 403 "), "wrong Host refused (DNS rebinding)")
    check(raw("").contains(" 403 "), "no Host refused")
    r = call("$b2/v1/nothing", "GET", key, null, ctx = clientCtx); check(r.status == 404, "unknown path: ${r.status}")
    r = call("$b2/v1/models", "POST", key, "{}", ctx = clientCtx); check(r.status == 405, "wrong method: ${r.status}")
    r = call("$b2/v1/chat/completions", "POST", key, "{not json", ctx = clientCtx); check(r.status == 400, "bad json: ${r.status}")
    r = call("$b2/v1/chat/completions", "POST", key, """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}]}""", ctx = clientCtx)
    check(r.status == 400 && r.body.contains("images"), "images refused: ${r.status} ${r.body}")
    r = call("$b2/v1/chat/completions", "POST", key, "{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x".repeat(600_000) + "\"}]}", ctx = clientCtx)
    check(r.status == 413, "huge body: ${r.status}")
    backend.ctx = 100
    r = call("$b2/v1/chat/completions", "POST", key, "{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x".repeat(2000) + "\"}]}", ctx = clientCtx)
    check(r.status == 400 && r.body.contains("context_length_exceeded"), "prompt larger than the context: ${r.status} ${r.body}")
    backend.ctx = 2048; backend.name = ""
    r = call("$b2/v1/chat/completions", "POST", key, chat, ctx = clientCtx); check(r.status == 503, "no model loaded: ${r.status}")
    backend.name = "fake-model"

    // plain HTTP to a TLS port, and TLS 1.2 client: refused or failing, not served
    check(try { call("http://127.0.0.1:${srv2.port}/v1/models", "GET", key, null).status != 200 } catch (e: Exception) { true }, "plain HTTP to the TLS port is not served")
    val old = SSLContext.getInstance("TLSv1.2").apply { init(null, TrustManagerFactory.getInstance("PKIX").apply { init(tks) }.trustManagers, null) }
    check(try { (old.socketFactory.createSocket("127.0.0.1", srv2.port) as SSLSocket).apply { enabledProtocols = arrayOf("TLSv1.2"); startHandshake() }; false } catch (e: Exception) { true }, "TLS 1.2 refused when 1.3 is available")
    check(logs.none { it.contains(key) || it.contains("Hello") }, "logs hold no key and no text")
    srv2.stop()
    AppLinkTest.run()
    println("$checks checks, $failures failures")
    if (failures > 0) System.exit(1)
}

/** ApiServer that accepts loopback in the test only (the real one refuses everything that is not private). */
class TestServer(h: ApiHandler, k: () -> String, hosts: Set<String>, tls: SSLContext?, log: (String) -> Unit) {
    private val s = ApiServer({ q, r, _ -> h.handle(q, r) }, keyAuth(k), hosts, tls, log = log, isPrivate = { NetGuard.isPrivate(it) || it.isLoopbackAddress })
    val port: Int
    init { s.start(InetAddress.getByName(testBind()), 0); port = s.port }
    fun stop() = s.stop()
    private fun testBind(): String = System.getProperty("latas.testbind") ?: "127.0.0.1"
}
