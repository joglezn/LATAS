// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SHA-256 check of downloaded model files.
 *
 * Hugging Face sends the SHA-256 of every large (LFS/Xet) file in the `X-Linked-Etag` header of the
 * `resolve/` URL. After a download finishes, the file's hash is compared with that value: a truncated or
 * corrupted file (or one altered on the way) is deleted instead of being loaded by native code.
 * Files that are not on huggingface.co (the Qualcomm AI Hub zips) or have no such header cannot be checked
 * and are accepted as before; if Hugging Face cannot be reached at that moment the check is skipped too.
 */
object Integrity {
    private const val TAG = "Integrity"
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val running = ConcurrentHashMap.newKeySet<String>()
    private val failures = ConcurrentHashMap<String, String>()

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Can [url] be checked at all (a huggingface.co file)? */
    fun isVerifiable(url: String): Boolean =
        url.startsWith("https://huggingface.co/") || url.startsWith("https://www.huggingface.co/")

    /** The SHA-256 Hugging Face publishes for [url], or null when it gives none (small non-LFS file, other host, no connection). */
    fun expectedSha256(url: String): String? {
        if (!isVerifiable(url)) return null
        return try {
            http.newCall(Request.Builder().url(url).head().build()).execute().use { resp ->
                resp.header("X-Linked-Etag")?.trim('"', ' ', 'W', '/')?.lowercase()?.takeIf { SHA256.matches(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar el SHA-256 de $url: ${e.message}")
            null
        }
    }

    /** null = the file is fine or cannot be checked; otherwise the message to show (the caller deletes the file). Blocking: call from a worker thread. */
    fun check(file: File, url: String): String? {
        val expected = expectedSha256(url) ?: run {
            Log.i(TAG, "${file.name}: sin SHA-256 publicado, no se verifica")
            return null
        }
        val actual = sha256(file)
        if (actual == expected) {
            Log.i(TAG, "${file.name}: SHA-256 correcto")
            return null
        }
        Log.e(TAG, "${file.name}: SHA-256 distinto (esperado $expected, obtenido $actual)")
        return tr(
            "The downloaded file is corrupt (its SHA-256 does not match the one Hugging Face publishes). It was deleted: try again.",
            "El archivo descargado está dañado (su SHA-256 no coincide con el que publica Hugging Face). Se ha borrado: inténtalo de nuevo."
        )
    }

    /** Is a background check of [target] running? */
    fun isVerifying(target: File): Boolean = target.path in running

    /** The failure message of the last background check of [target], once. */
    fun takeFailure(target: File): String? = failures.remove(target.path)

    /**
     * Moves the finished [part] to [target], first checking its SHA-256 on a background thread when [url] is on
     * Hugging Face (hashing several GB takes a while, and callers poll from the UI thread). Returns true while that
     * check is running; afterwards either [target] exists or [takeFailure] has the reason.
     */
    fun finishDownload(part: File, target: File, url: String): Boolean {
        if (!part.exists()) return isVerifying(target)
        if (target.exists()) { part.delete(); return false }
        if (!isVerifiable(url)) { moveInto(part, target); return false }
        if (!running.add(target.path)) return true
        Thread {
            try {
                val error = check(part, url)
                if (error != null) {
                    part.delete()
                    failures[target.path] = error
                } else {
                    moveInto(part, target)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Verificación de ${target.name} falló", e)
                failures[target.path] = tr("Could not verify the download: ${e.message}", "No se pudo verificar la descarga: ${e.message}")
                part.delete()
            } finally {
                running.remove(target.path)
            }
        }.apply { name = "latas-sha256" }.start()
        return true
    }

    private fun moveInto(part: File, target: File) {
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }
}
