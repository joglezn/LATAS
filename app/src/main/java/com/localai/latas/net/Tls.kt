// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLS without certificate authorities, for the phone-to-phone link. Each phone has its own key (kept in the Android Keystore) and a
 * self-signed certificate. The client trusts the host only if the SHA-256 of its public key is the one in the pairing code (pinning);
 * the host asks every client for a certificate and then lets through only the keys that were paired. No Android classes.
 */
object Tls {
    private const val ALIAS = "latas"

    /** Always answers with this key and certificate (the key may live in the Keystore: only [PrivateKey] operations are used). */
    fun keyManager(key: PrivateKey, cert: X509Certificate) = object : X509ExtendedKeyManager() {
        override fun getClientAliases(t: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = ALIAS
        override fun getServerAliases(t: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(t: String?, i: Array<out Principal>?, s: Socket?) = ALIAS
        override fun chooseEngineClientAlias(t: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = ALIAS
        override fun chooseEngineServerAlias(t: String?, i: Array<out Principal>?, e: SSLEngine?) = ALIAS
        override fun getCertificateChain(a: String?) = arrayOf(cert)
        override fun getPrivateKey(a: String?) = key
    }

    /** Client side: only the host whose public key has this fingerprint. */
    fun pinnedTrust(fingerprint: String) = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val c = chain?.firstOrNull() ?: throw CertificateException("no certificate")
            if (!NetGuard.constantTimeEquals(CertBuilder.keyFingerprint(c.publicKey), fingerprint.uppercase())) throw CertificateException("the host is not the paired one")
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("not a server")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Host side: any client certificate gets in the TLS handshake (a phone that is not paired yet must be able to pair); [AppHost] then lets through only authorised keys. */
    fun anyClientTrust() = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { if (chain.isNullOrEmpty()) throw CertificateException("no certificate") }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("not a client")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun serverContext(key: PrivateKey, cert: X509Certificate, trustClients: Boolean): SSLContext =
        SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager(key, cert)), if (trustClients) arrayOf(anyClientTrust()) else null, SecureRandom()) }

    fun clientContext(key: PrivateKey, cert: X509Certificate, hostFingerprint: String): SSLContext =
        SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager(key, cert)), arrayOf(pinnedTrust(hostFingerprint)), SecureRandom()) }
}
