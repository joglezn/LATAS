// SPDX-License-Identifier: AGPL-3.0-only
// Test of the phone-to-phone link (mutual TLS, pairing, events) on a PC. See tools/test_net_core.sh.
import com.localai.latas.net.*
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

class Phone(val kp: KeyPair, val cert: X509Certificate) { val fp = CertBuilder.keyFingerprint(kp.public) }
fun phone(): Phone {
    val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val now = System.currentTimeMillis()
    val der = CertBuilder.selfSigned(kp.public, "LATAS", listOf(InetAddress.getByName("127.0.0.1")), emptyList(), byteArrayOf(7), java.util.Date(now - 86400000), java.util.Date(now + 86400000L * 3650), true) {
        Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(it) }.sign()
    }
    return Phone(kp, CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate)
}

object AppLinkTest {
    fun run() {
        val host = phone(); val remote = phone(); val stranger = phone()
        var saved: List<PairedDevice> = emptyList()
        var clock = 1_000_000L
        val book = PairingBook(object : PairedStore { override fun load() = saved; override fun save(list: List<PairedDevice>) { saved = list } }) { clock }
        val tmp = File(System.getProperty("java.io.tmpdir"), "latas_link_test").apply { deleteRecursively(); mkdirs() }
        val throttle = AuthThrottle()
        val appHost = AppHost(book, throttle, tmp) { "fake-model" }
        var approved = true; var asked = ArrayList<Pair<String, String>>()
        appHost.approvePairing = { n, f -> asked.add(n to f); approved }
        val server = ApiServer({ q, r, p -> appHost.handle(q, r, p) }, appHost.authenticate(), setOf("127.0.0.1"),
            Tls.serverContext(host.kp.private, host.cert, true), Limits(maxBodyBytes = AppHost.MAX_UPLOAD), requireClientCert = true, throttle = throttle,
            ownAuthPaths = AppHost.OWN_AUTH_PATHS, isPrivate = { NetGuard.isPrivate(it) || it.isLoopbackAddress })
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val port = server.port
        fun client(p: Phone, pinned: String = host.fp) = AppClient("127.0.0.1", port, Tls.clientContext(p.kp.private, p.cert, pinned))

        // pairing code
        val secret = book.newSecret()!!
        val code = PairingCode("192.168.1.7", 8443, host.fp, secret)
        val back = PairingCode.parse(code.encode())
        check(back != null && back.host == "192.168.1.7" && back.port == 8443 && back.hostFingerprint == host.fp && back.secret == secret, "code round trip")
        check(PairingCode.parse("latas://pair?h=8.8.8.8&p=1&f=AAAA&s=x") == null, "code with a public address refused")
        check(PairingCode.parse("latas://pair?h=192.168.1.7&p=99999&f=" + code.encode().substringAfter("&f=").substringBefore("&") + "&s=" + secret) == null, "bad port refused")
        check(PairingCode.parse("http://evil/") == null && PairingCode.parse("") == null, "garbage refused")

        // an unpaired phone cannot do anything but pair
        check(try { client(stranger).events(0, 0); false } catch (e: Exception) { true }, "unpaired phone refused")
        // wrong host key: the phone refuses to talk (pinning)
        check(try { client(remote, stranger.fp).status(); false } catch (e: Exception) { true }, "a host with another key is refused by the client")
        // a stranger cannot make the host take a big body on the pairing path (no memory exhaustion before authentication)
        check(try { val c = java.net.URL("https://127.0.0.1:$port/app/pair").openConnection() as javax.net.ssl.HttpsURLConnection
            c.sslSocketFactory = Tls.clientContext(stranger.kp.private, stranger.cert, host.fp).socketFactory; c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            c.requestMethod = "POST"; c.doOutput = true; c.setFixedLengthStreamingMode(5_000_000); c.outputStream.use { it.write(ByteArray(5_000_000)) }; c.responseCode != 413 } catch (e: Exception) { false }.not(), "pairing path refuses a big body")
        // wrong secret
        check(try { client(remote).pair("wrong-wrong-wrong-wrong", "x"); false } catch (e: Exception) { true }, "wrong secret refused")
        check(book.list().isEmpty(), "nothing saved after a wrong secret")
        // the owner of the host rejects: the phone is not paired and the code is used up
        approved = false
        check(try { client(remote).pair(secret, "Attacker"); false } catch (e: Exception) { true }, "the owner can reject a pairing")
        check(book.list().isEmpty() && asked.size == 1 && asked[0].second == remote.fp, "rejected: nothing saved, the owner was shown name and fingerprint")
        check(try { client(remote).pair(secret, "retry"); false } catch (e: Exception) { true }, "a rejected code cannot be used again")
        approved = true
        val secretB = book.newSecret()!!
        // right secret
        check(client(remote).pair(secretB, "My <phone>!") == "fake-model", "pairing works")
        check(book.list().size == 1 && book.list()[0].fingerprint == remote.fp && book.list()[0].name == "My phone", "device saved with a clean name: ${book.list().map { it.name }}")
        // the secret works once
        check(try { client(stranger).pair(secretB, "again"); false } catch (e: Exception) { true }, "secret cannot be reused")
        check(book.list().size == 1, "still one device")
        // only one phone at a time: no new code while one is paired, and a code made before cannot be used either
        check(book.newSecret() == null, "no new code while a phone is paired")
        check(book.hasPaired(), "hasPaired")
        // revoke it, then a new pairing is possible; an expired secret is refused
        book.revoke(remote.fp); check(!book.hasPaired(), "revoked")
        val s2 = book.newSecret()!!; clock += 6 * 60_000
        check(try { client(stranger).pair(s2, "late"); false } catch (e: Exception) { true }, "expired secret refused")
        val s4 = book.newSecret()!!
        check(client(remote).pair(s4, "again ok") == "fake-model" && book.list().size == 1, "pairs again after the old one was revoked")
        val s5 = ""
        check(book.newSecret() == null, "and again no code")

        // events (long poll) and messages
        val rc = client(remote)
        check(rc.status() == "fake-model", "status")
        val t0 = System.currentTimeMillis()
        check(rc.events(0, 1).first.isEmpty() && System.currentTimeMillis() - t0 >= 900, "long poll waits when there is nothing")
        val mid = appHost.newMid()
        appHost.post(mapOf("t" to "text", "mid" to mid, "text" to "hello ñ😊"))
        val (ev, last) = rc.events(0, 5)
        check(ev.size == 1 && ev[0]["text"] == "hello ñ😊" && last == 1L, "event delivered: $ev")
        Thread { Thread.sleep(300); appHost.post(mapOf("t" to "edit", "mid" to mid, "text" to "edited")) }.start()
        val (ev2, _) = rc.events(last, 5)
        check(ev2.size == 1 && ev2[0]["t"] == "edit", "long poll wakes up on a new event")
        rc.send("question from the phone")
        check(appHost.inbox.poll(2, java.util.concurrent.TimeUnit.SECONDS)?.contains("question from the phone") == true, "message reaches the host")
        // files both ways
        val pic = File(tmp, "pic.bin").apply { writeBytes(ByteArray(300_000) { (it % 251).toByte() }) }
        val up = rc.upload(pic)
        rc.send("look", up)
        val m = appHost.inbox.poll(2, java.util.concurrent.TimeUnit.SECONDS)!!
        val path = ((Json.parseObject(m)["message"] as Map<*, *>)["photo"] as List<*>).let { ((it[0] as Map<*, *>)["file_id"] as String) }
        check(File(path).readBytes().contentEquals(pic.readBytes()), "uploaded file arrived intact")
        val out = File(tmp, "out.bin").apply { writeBytes(ByteArray(1000) { 9 }) }
        val fid = appHost.offerFile(out)
        val dl = File(tmp, "dl.bin"); check(rc.download(fid, dl) && dl.readBytes().contentEquals(out.readBytes()), "download works")
        check(!rc.download("nope", File(tmp, "x")), "unknown file id refused")
        // the document behind a source: the passage plus the original file, only for paired phones
        val srcFile = File(tmp, "doc.pdf").apply { writeBytes(ByteArray(5000) { 7 }) }
        appHost.sourceProvider = { id -> if (id == 42L) SourceInfo("manual.pdf", 12, "the quoted passage ñ", true, srcFile) else null }
        val si = rc.source(42)!!
        check(si["name"] == "manual.pdf" && si["page"] == 12L && si["text"] == "the quoted passage ñ" && si["pdf"] == true && si["size"] == 5000L, "source info: $si")
        val sdl = File(tmp, "src.pdf"); check(rc.download(si["file"] as String, sdl) && sdl.readBytes().contentEquals(srcFile.readBytes()), "source file downloads intact")
        check(rc.source(7) == null, "unknown source is a 404, not an error")
        // path tricks
        check(try { rc.send("x", "../../etc/passwd"); false } catch (e: Exception) { true }, "upload name cannot escape the folder")

        // revoke: the phone is out at once
        // the host changes its address: the client finds it again by the fingerprint of its key
        run {
            val decoyPhone = phone()
            val decoyThrottle = AuthThrottle()
            val decoy = ApiServer({ q, r, p -> appHost.handle(q, r, p) }, appHost.authenticate(), setOf("127.0.0.2"),
                Tls.serverContext(decoyPhone.kp.private, decoyPhone.cert, true), Limits(maxBodyBytes = AppHost.MAX_UPLOAD), requireClientCert = true, throttle = decoyThrottle,
                ownAuthPaths = AppHost.OWN_AUTH_PATHS, isPrivate = { NetGuard.isPrivate(it) || it.isLoopbackAddress })
            decoy.start(InetAddress.getByName("127.0.0.2"), port)
            val ctx = Tls.clientContext(remote.kp.private, remote.cert, host.fp)
            val list = listOf("127.0.0.3", "127.0.0.2", "127.0.0.1")
            check(book.isAuthorized(remote.fp), "(the remote phone is paired here)")
            run {
                check(HostFinder.find(list, port, ctx) == "127.0.0.1", "the host is found at its new address by its key")
                check(HostFinder.find(list, port, ctx, skip = "127.0.0.1") == null, "a device with another key is never taken for the host")
                check(HostFinder.find(listOf("127.0.0.3", "127.0.0.4"), port, ctx, budgetMs = 3000) == null, "nothing found when the host is not on the list")
            }
            check(HostFinder.candidates(listOf(InetAddress.getByName("192.168.1.7"))).let { it.size == 253 && "192.168.1.7" !in it && "192.168.1.1" in it && "192.168.1.254" in it }, "candidates: the other 253 addresses of the /24")
            check(HostFinder.candidates(listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1"))).isEmpty(), "candidates: no public addresses")
            check(HostFinder.candidates(listOf(InetAddress.getByName("192.168.1.7"), InetAddress.getByName("10.0.0.5")), around = "192.168.1.20").let { it.size == 253 && it.all { a -> a.startsWith("192.168.1.") } }, "candidates: only the network of the saved address")
            check(HostFinder.candidates(listOf(InetAddress.getByName("192.168.1.7")), around = "192.168.0.20").isEmpty(), "candidates: another network than the saved one is not searched")
            decoy.stop()
        }
        book.revoke(remote.fp)
        check(try { rc.events(0, 0); false } catch (e: Exception) { true }, "revoked phone refused")
        // too many wrong secrets: the address is blocked even for a right one
        val s3 = book.newSecret()!!
        repeat(6) { try { client(stranger).pair("wrong-wrong-wrong-wrong", "x") } catch (_: Exception) {} }
        check(try { client(stranger).pair(s3, "x"); false } catch (e: Exception) { true }, "pairing attempts are throttled")
        server.stop()
    }
}
