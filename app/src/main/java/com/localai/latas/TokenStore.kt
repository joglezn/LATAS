// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the Telegram bot token encrypted: AES-256-GCM with a key that lives in the Android Keystore (hardware
 * backed where the phone has it) and never leaves it, so the token is not readable from the preferences file,
 * a backup or an extracted copy of the app's data. A token saved in plain text by an older version is
 * encrypted the first time it is read.
 *
 * If the Keystore cannot be used on a phone, the token is NOT written to disk: it is kept only in memory until the
 * app's process ends (a warning is logged and [save] returns false), so the user has to type it again next time. A
 * token already stored in plain text by an older version stays as it is until the Keystore works. If the key is gone (for example data restored to another phone) the token reads as
 * empty and has to be typed again.
 */
object TokenStore {
    private const val TAG = "TokenStore"
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "latas_bot_token_key"
    private const val PREF_ENC = "BOT_TOKEN_ENC"
    private const val PREF_PLAIN = "BOT_TOKEN"

    /** Used only when the Keystore is unusable: never reaches the preferences file. */
    @Volatile private var memoryOnly: String? = null

    fun load(prefs: SharedPreferences): String {
        memoryOnly?.let { return it }
        val enc = prefs.getString(PREF_ENC, null)
        if (enc != null) {
            return try {
                decrypt(enc)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo descifrar el token (clave perdida?): ${e.message}")
                ""
            }
        }
        val plain = prefs.getString(PREF_PLAIN, "").orEmpty()
        if (plain.isNotEmpty()) save(prefs, plain)   // migrate: encrypts it and removes the plain copy
        return plain
    }

    /** Returns false when the Keystore cannot be used: the token then lives only in memory and is not written to disk. */
    fun save(prefs: SharedPreferences, token: String): Boolean {
        val enc = try {
            encrypt(token)
        } catch (e: Exception) {
            Log.w(TAG, "Keystore no disponible, el token no se guarda en disco: ${e.message}")
            null
        }
        if (enc == null) {
            memoryOnly = token
            return false
        }
        memoryOnly = null
        prefs.edit().putString(PREF_ENC, enc).remove(PREF_PLAIN).apply()
        return true
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(text.toByteArray(Charsets.UTF_8))   // 12-byte IV, then ciphertext + tag
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        return String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }
}
