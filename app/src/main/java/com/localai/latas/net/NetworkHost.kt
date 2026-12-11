// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import android.content.SharedPreferences
import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.InetAddress

/** What the "API for computers" / "Phone host" modes are doing, for the screen. */
data class NetStatus(
    val running: Boolean = false,
    /** Base URL of the API for computers ("https://192.168.1.5:8443"), or null if it is off. */
    val apiUrl: String? = null,
    val apiHttps: Boolean = true,
    /** "192.168.1.5:8444" of the phone-to-phone link, or null if it is off. */
    val linkAddress: String? = null,
    val error: String? = null
)

/**
 * Starts and stops the listeners of the "API for computers" and "Phone host" modes on the private address of the phone:
 * the API for computers (key + HTTPS) and the phone-to-phone link (mutual TLS). Each can be switched off in the settings.
 */
class NetworkHost(private val prefs: SharedPreferences, private val cacheDir: File, private val llama: LlamaApiClient, private val log: (String) -> Unit) {
    companion object {
        private val _status = MutableStateFlow(NetStatus())
        val status: StateFlow<NetStatus> = _status
        @Volatile var current: NetworkHost? = null
        /** A phone with a valid code is waiting for the owner to accept it (the settings screen asks). */
        class PendingPair(val name: String, val fingerprint: String, val decide: (Boolean) -> Unit)
        private val _pending = MutableStateFlow<PendingPair?>(null)
        val pending: StateFlow<PendingPair?> = _pending
    }

    private val store = NetStore(prefs)
    val book = PairingBook(store.pairedStore)
    private var api: ApiServer? = null
    private var link: ApiServer? = null
    private var host: AppHost? = null

    val appHost: AppHost get() = host ?: error("not started")

    /**
     * Starts the listeners of the mode: [withApi] = the API for computers ("API for computers" mode), [withLink] = the link with other phones
     * ("Phone host" mode). The two modes are separate. Returns an error text for the screen, or null.
     */
    fun start(withApi: Boolean, withLink: Boolean): String? {
        stop()
        val addrs = NetStore.privateAddresses()
        if (addrs.isEmpty()) return fail(tr("There is no Wi-Fi or private network: connect the phone to the same Wi-Fi as the other device (or to a VPN such as Tailscale).",
            "No hay Wi-Fi ni red privada: conecta el teléfono a la misma Wi-Fi que el otro dispositivo (o a una VPN como Tailscale)."))
        val bind = addrs.first()
        val hosts = addrs.mapNotNull { it.hostAddress }.toSet()
        try {
            val cert = NetIdentity.certificate(addrs)
            val apiThrottle = AuthThrottle()
            val linkThrottle = AuthThrottle()   // shared by the pairing handler and the listener of the link
            if (withApi) {
                val key = store.apiKey()
                val handler = ApiHandler(LlamaBackend(llama), GuardPolicy)
                val tls = if (store.apiHttps) NetIdentity.serverContext(cert, false) else null
                api = ApiServer({ q, r, _ -> handler.handle(q, r) }, keyAuth { store.apiKey() }, hosts, tls, log = log, throttle = apiThrottle)
                    .also { it.start(bind, store.apiPort) }
                check(key.length >= 32)
            }
            if (withLink) {
                val h = AppHost(book, linkThrottle, File(cacheDir, "link_in"), { llama.modelName() })
                host = h
                h.approvePairing = { name, fp ->
                    val answer = java.util.concurrent.CompletableFuture<Boolean>()
                    _pending.value = PendingPair(name, fp) { answer.complete(it) }
                    val ok = try { answer.get(60, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { false }
                    _pending.value = null
                    ok
                }
                link = ApiServer({ q, r, p -> h.handle(q, r, p) }, h.authenticate(), hosts, NetIdentity.serverContext(cert, true),
                    Limits(maxBodyBytes = AppHost.MAX_UPLOAD), requireClientCert = true, log = log, throttle = linkThrottle, ownAuthPaths = AppHost.OWN_AUTH_PATHS)
                    .also { it.start(bind, store.linkPort) }
            }
        } catch (e: Exception) {
            stop()
            return fail(tr("The network server could not start: ${e.javaClass.simpleName}${e.message?.let { " – $it" } ?: ""}", "No se pudo iniciar el servidor de red: ${e.javaClass.simpleName}${e.message?.let { " – $it" } ?: ""}"))
        }
        val ip = bind.hostAddress
        _status.value = NetStatus(true, api?.let { "${if (store.apiHttps) "https" else "http"}://$ip:${store.apiPort}" }, store.apiHttps, link?.let { "$ip:${store.linkPort}" })
        current = this
        return null
    }

    private fun fail(msg: String): String { _status.value = NetStatus(false, error = msg); return msg }

    fun stop() {
        api?.stop(); link?.stop(); api = null; link = null; host = null
        if (current === this) current = null
        _status.value = NetStatus()
    }

    /** A new pairing code for the phone-to-phone link (valid 5 minutes, once). Null if the link is off. */
    fun pairingCode(): String? {
        val addr = link?.let { _status.value.linkAddress } ?: return null
        val ip = addr.substringBefore(':'); val port = addr.substringAfter(':').toInt()
        val secret = book.newSecret() ?: return null   // a phone is already paired
        return PairingCode(ip, port, NetIdentity.fingerprint(), secret).encode()
    }

    /** The certificate of the API in PEM (to trust it on the computer) and its pin. */
    fun apiCertificatePem(): String = NetIdentity.pem(NetIdentity.certificate(NetStore.privateAddresses()))
}
