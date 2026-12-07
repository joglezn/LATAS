// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.security.PublicKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

/**
 * Builds a self-signed X.509 certificate (DER) for an EC P-256 key, with the alternative names a client checks (the IP of the phone).
 * The key stays where it is (the Android Keystore): this class only writes the certificate and asks [sign] for the signature
 * (ECDSA with SHA-256). No Android classes, so that it is tested on a PC (tools/test_net_core.sh).
 */
object CertBuilder {
    private val OID_ECDSA_SHA256 = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)
    private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
    private val OID_SAN = byteArrayOf(0x55, 0x1d, 0x11)
    private val OID_BASIC = byteArrayOf(0x55, 0x1d, 0x13)
    private val OID_KEYUSAGE = byteArrayOf(0x55, 0x1d, 0x0f)
    private val OID_EKU = byteArrayOf(0x55, 0x1d, 0x25)
    private val OID_SERVER_AUTH = byteArrayOf(0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
    private val OID_CLIENT_AUTH = byteArrayOf(0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)

    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream(); parts.forEach { body.write(it) }
        val b = body.toByteArray()
        return byteArrayOf(tag.toByte()) + len(b.size) + b
    }
    private fun seq(vararg p: ByteArray) = tlv(0x30, *p)
    private fun oid(o: ByteArray) = tlv(0x06, o)
    private fun integer(v: ByteArray): ByteArray {
        var b = v.dropWhile { it.toInt() == 0 }.toByteArray()
        if (b.isEmpty()) b = byteArrayOf(0)
        if ((b[0].toInt() and 0x80) != 0) b = byteArrayOf(0) + b   // stays positive
        return tlv(0x02, b)
    }
    private fun utc(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'"); f.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
    }
    private fun extension(o: ByteArray, critical: Boolean, value: ByteArray): ByteArray =
        if (critical) seq(oid(o), tlv(0x01, byteArrayOf(0xff.toByte())), tlv(0x04, value)) else seq(oid(o), tlv(0x04, value))

    /**
     * @param ips   IP addresses of the phone (they go in the alternative names, which is what curl, Python and Node check)
     * @param names DNS names (optional)
     * @param clientAuth also valid for the client side of a TLS connection (phone to phone, mutual authentication)
     */
    fun selfSigned(
        publicKey: PublicKey, commonName: String, ips: List<InetAddress>, names: List<String>,
        serial: ByteArray, notBefore: Date, notAfter: Date, clientAuth: Boolean, sign: (ByteArray) -> ByteArray
    ): ByteArray {
        val name = seq(tlv(0x31, seq(oid(OID_CN), tlv(0x0c, commonName.toByteArray(Charsets.UTF_8)))))
        val sigAlg = seq(oid(OID_ECDSA_SHA256))
        val san = ByteArrayOutputStream()
        names.forEach { san.write(tlv(0x82, it.toByteArray(Charsets.US_ASCII))) }       // dNSName [2]
        ips.forEach { san.write(tlv(0x87, it.address)) }                                 // iPAddress [7]
        val exts = ArrayList<ByteArray>()
        exts += extension(OID_BASIC, true, seq())                                         // CA: false
        exts += extension(OID_KEYUSAGE, true, tlv(0x03, byteArrayOf(0x07, 0x80.toByte())))   // digitalSignature
        exts += extension(OID_EKU, false, if (clientAuth) seq(oid(OID_SERVER_AUTH), oid(OID_CLIENT_AUTH)) else seq(oid(OID_SERVER_AUTH)))
        if (san.size() > 0) exts += extension(OID_SAN, false, seq(san.toByteArray()))
        val tbs = seq(
            tlv(0xa0, integer(byteArrayOf(2))),            // version 3
            integer(serial), sigAlg, name,
            seq(utc(notBefore), utc(notAfter)),
            name,
            publicKey.encoded,                              // SubjectPublicKeyInfo as the key gives it
            tlv(0xa3, seq(*exts.toTypedArray()))
        )
        val signature = sign(tbs)
        return seq(tbs, sigAlg, tlv(0x03, byteArrayOf(0) + signature))
    }

    /** The same hash in base64: what `curl --pinnedpubkey sha256//<this>` expects. */
    fun keyPin(publicKey: PublicKey): String =
        java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey.encoded))

    /** SHA-256 of the public key (SubjectPublicKeyInfo), hex with colons: stays the same when the certificate is renewed. */
    fun keyFingerprint(publicKey: PublicKey): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey.encoded).joinToString(":") { "%02X".format(it) }
}
