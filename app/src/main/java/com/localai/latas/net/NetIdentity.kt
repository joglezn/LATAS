// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

/**
 * The identity of this phone on the network: an EC P-256 key made in the Android Keystore (the private key cannot be read out of it) and the
 * self-signed certificate built from it ([CertBuilder]). The same key is used for the phone-to-phone link and for the HTTPS of the API.
 */
object NetIdentity {
    // "latas_net_key" (beta.5) was made without DIGEST_NONE: Android signs the TLS handshake with "ECDSA without digest" and the Keystore refused it (SSLHandshakeException).
    private const val OLD_ALIAS = "latas_net_key"
    private const val ALIAS = "latas_net_key2"
    private const val PROVIDER = "AndroidKeyStore"

    private fun ks(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    /** Replaces the key of beta.5 by one that works in TLS. True if the old key was there (and so every pairing made with it is void). */
    @Synchronized fun migrate(): Boolean = try {
        val old = ks().containsAlias(OLD_ALIAS)
        if (old) ks().deleteEntry(OLD_ALIAS)
        ensure(); old
    } catch (_: Exception) { false }

    @Synchronized private fun ensure() {
        if (ks().containsAlias(ALIAS)) return
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        kpg.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=LATAS"))
                .build()
        )
        kpg.generateKeyPair()
    }

    fun privateKey(): PrivateKey { ensure(); return ks().getKey(ALIAS, null) as PrivateKey }
    fun publicKey(): PublicKey { ensure(); return ks().getCertificate(ALIAS).publicKey }
    /** True if the private key lives in secure hardware (TEE / StrongBox), false if only in Android's software Keystore, null if it cannot be told. */
    fun hardwareBacked(): Boolean? = try {
        val k = privateKey()
        val info = java.security.KeyFactory.getInstance(k.algorithm, PROVIDER).getKeySpec(k, android.security.keystore.KeyInfo::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 31) info.securityLevel != KeyProperties.SECURITY_LEVEL_SOFTWARE
        else @Suppress("DEPRECATION") info.isInsideSecureHardware
    } catch (_: Exception) { null }

    fun fingerprint(): String = CertBuilder.keyFingerprint(publicKey())
    fun pin(): String = CertBuilder.keyPin(publicKey())

    /** A new key (the old one stops being valid: every paired phone has to pair again). */
    @Synchronized fun reset() { try { ks().deleteEntry(ALIAS) } catch (_: Exception) {} }

    /** A fresh certificate for the current addresses of the phone (signed inside the Keystore). */
    fun certificate(ips: List<InetAddress>, validDays: Int = 365): X509Certificate {
        val key = privateKey(); val pub = publicKey()
        val serial = ByteArray(8).also { SecureRandom().nextBytes(it) }.also { it[0] = (it[0].toInt() and 0x7f).toByte() }
        val now = System.currentTimeMillis()
        val der = CertBuilder.selfSigned(pub, "LATAS", ips, emptyList(), serial, Date(now - 86_400_000L), Date(now + validDays * 86_400_000L), true) { tbs ->
            Signature.getInstance("SHA256withECDSA").apply { initSign(key); update(tbs) }.sign()
        }
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    fun pem(cert: X509Certificate): String =
        "-----BEGIN CERTIFICATE-----\n" + android.util.Base64.encodeToString(cert.encoded, android.util.Base64.NO_WRAP).chunked(64).joinToString("\n") + "\n-----END CERTIFICATE-----\n"

    fun serverContext(cert: X509Certificate, requireClientCerts: Boolean): SSLContext = Tls.serverContext(privateKey(), cert, requireClientCerts)
    fun clientContext(cert: X509Certificate, hostFingerprint: String): SSLContext = Tls.clientContext(privateKey(), cert, hostFingerprint)
}
