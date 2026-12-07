// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings and secrets of the network modes. The API key is kept encrypted (AES-256-GCM, key in the Android Keystore, like the Telegram token),
 * and, unlike the token, never in plain text: if the Keystore cannot be used the key is not saved and the server does not start.
 */
class NetStore(private val prefs: SharedPreferences) {
    companion object {
        private const val ALIAS = "latas_net_secret_key"
        /** The key in memory: every request is checked against it, and asking the Keystore each time would let a stranger make the phone work by sending wrong keys. */
        @Volatile private var cachedKey: String? = null
        private const val P_KEY = "NET_API_KEY_ENC"
        const val P_API_ON = "NET_API_ENABLED"       // computer API on in the server mode
        const val P_API_HTTPS = "NET_API_HTTPS"      // HTTPS (default) or plain HTTP
        const val P_API_PORT = "NET_API_PORT"
        const val P_LINK_ON = "NET_LINK_ENABLED"     // phone-to-phone link on in the server mode
        const val P_LINK_PORT = "NET_LINK_PORT"
        const val P_PAIRED = "NET_PAIRED"            // the paired phones (host side)
        const val P_REMOTE = "NET_REMOTE_HOST"       // the host this phone is paired with (remote client side): host, port, fingerprint
        const val P_EPOCH = "NET_REMOTE_EPOCH"
        const val P_AFTER = "NET_REMOTE_AFTER"
        const val DEFAULT_API_PORT = 8443
        const val DEFAULT_LINK_PORT = 8444

        /** The private addresses of this phone on Wi-Fi/Ethernet/VPN, not the mobile data ones. */
        fun privateAddresses(): List<InetAddress> {
            val out = ArrayList<Pair<Int, InetAddress>>()
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val n = ni.name.lowercase()
                    if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-") || n.startsWith("clat") || n.startsWith("dummy") || n.startsWith("pdp")) continue   // mobile data
                    for (a in ni.inetAddresses) {
                        if (a.isLoopbackAddress || a.isLinkLocalAddress) continue
                        if (a.address.size == 4 && NetGuard.isPrivate(a)) out.add((if (n.startsWith("wlan") || n.startsWith("eth")) 0 else 1) to a)
                    }
                }
            } catch (_: Exception) {}
            return out.sortedBy { it.first }.map { it.second }
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return g.generateKey()
    }
    private fun enc(t: String): String { val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key()); return Base64.encodeToString(c.iv + c.doFinal(t.toByteArray()), Base64.NO_WRAP) }
    private fun dec(b: String): String { val r = Base64.decode(b, Base64.NO_WRAP); val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, r, 0, 12)); return String(c.doFinal(r, 12, r.size - 12)) }

    /** The API key (256 random bits). Made on first use. Throws if the Keystore cannot keep it. */
    @Synchronized fun apiKey(): String {
        cachedKey?.let { return it }
        prefs.getString(P_KEY, null)?.let { try { return dec(it).also { k -> cachedKey = k } } catch (_: Exception) { /* lost key: make a new one */ } }
        return regenerateApiKey()
    }
    @Synchronized fun regenerateApiKey(): String {
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val k = "latas_" + Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        prefs.edit().putString(P_KEY, enc(k)).apply()
        cachedKey = k
        return k
    }

    var apiEnabled: Boolean get() = prefs.getBoolean(P_API_ON, true); set(v) { prefs.edit().putBoolean(P_API_ON, v).apply() }
    var apiHttps: Boolean get() = prefs.getBoolean(P_API_HTTPS, true); set(v) { prefs.edit().putBoolean(P_API_HTTPS, v).apply() }
    var apiPort: Int get() = prefs.getInt(P_API_PORT, DEFAULT_API_PORT); set(v) { prefs.edit().putInt(P_API_PORT, v.coerceIn(1024, 65535)).apply() }
    var linkEnabled: Boolean get() = prefs.getBoolean(P_LINK_ON, true); set(v) { prefs.edit().putBoolean(P_LINK_ON, v).apply() }
    var linkPort: Int get() = prefs.getInt(P_LINK_PORT, DEFAULT_LINK_PORT); set(v) { prefs.edit().putInt(P_LINK_PORT, v.coerceIn(1024, 65535)).apply() }

    /** Host side: the paired phones. Fingerprints are public information, so plain preferences are enough. */
    val pairedStore = object : PairedStore {
        override fun load(): List<PairedDevice> = try {
            val a = JSONArray(prefs.getString(P_PAIRED, "[]"))
            (0 until a.length()).map { val o = a.getJSONObject(it); PairedDevice(o.getString("fp"), o.getString("name"), o.optLong("added")) }
        } catch (_: Exception) { emptyList() }
        override fun save(list: List<PairedDevice>) {
            val a = JSONArray(); list.forEach { a.put(JSONObject().put("fp", it.fingerprint).put("name", it.name).put("added", it.added)) }
            prefs.edit().putString(P_PAIRED, a.toString()).apply()
        }
    }

    /** Remote side: the host this phone is paired with. */
    class RemoteHost(val host: String, val port: Int, val fingerprint: String, val model: String)
    var remoteHost: RemoteHost?
        get() {
            val t = prefs.getString(P_REMOTE, null) ?: return null
            return try { JSONObject(t).let { RemoteHost(it.getString("h"), it.getInt("p"), it.getString("f"), it.optString("m")) } } catch (_: Exception) { null }
        }
        set(v) { prefs.edit().apply { if (v == null) remove(P_REMOTE) else putString(P_REMOTE, JSONObject().put("h", v.host).put("p", v.port).put("f", v.fingerprint).put("m", v.model).toString()) }.apply() }
    var remoteEpoch: Long get() = prefs.getLong(P_EPOCH, 0); set(v) { prefs.edit().putLong(P_EPOCH, v).apply() }
    var remoteAfter: Long get() = prefs.getLong(P_AFTER, 0); set(v) { prefs.edit().putLong(P_AFTER, v).apply() }
}
