// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import android.content.Context
import android.util.Log
import com.localai.latas.image.NpuSupport
import com.localai.latas.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * The Hexagon NPU plugin for the text model (docs/plan-hexagon-plugin.md, path 5). LATAS does not contain it and is not built with the
 * Hexagon SDK: the llama.cpp project publishes it in its releases and the app downloads it, on request, to its own data folder.
 *
 * From the Snapdragon package it keeps `libggml-hexagon.so` (the host-side backend, loaded with dlopen) and the NPU-side kernels
 * `libggml-htp-v<arch>.so` of this phone's chip (loaded by the NPU through ADSP_LIBRARY_PATH), in [dir]. The version is looked up dynamically
 * inside the range of llama.cpp builds whose ggml equals the ggml that LATAS carries ([COMPAT_MIN]..[COMPAT_MAX], from
 * tools/pin_hexagon_plugin.py; newest first, the first one that has the package).
 */
object NpuKernels {
    private const val TAG = "NpuKernels"

    /** llama.cpp builds whose ggml (headers and Hexagon backend) equal the ones LATAS carries: keep in step with assets/hexagon-plugin.json. */
    const val COMPAT_MIN = 12347
    const val COMPAT_MAX = 12360

    /**
     * SHA-256 of `llama-b<N>-bin-android-arm64-snapdragon.tar.gz` for each compatible build that has the package (the same three as `matching` in
     * assets/hexagon-plugin.json). The package is native code that the app loads, so it is only installed if it matches one of these:
     * a missing or different hash is an error, never "not checked". When the range above changes, add the hashes of the new builds
     * (`sha256sum` of the asset, or the digest GitHub shows on the release).
     */
    private val KNOWN_SHA256 = mapOf(
        12347 to "7bb5e598f3b324de4b91407296aa9d4dc8d4173f4aae9b36ea4e4a23e3b6cbe2",
        12359 to "8183b26d575a74fbc3ea75214669b622eb01b309013b0349814f7bad4dfe01e1",
        12360 to "a7ca584b39472c4cb64f4877172fcc6b013e46550ce37b1db23842c03e33950a"
    )

    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val httpFollow = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun dir(context: Context): File = File(context.filesDir, "hexagon")

    /** `libggml-htp-v73.so` etc. for this phone's Hexagon generation, or null on an unsupported chip. */
    fun skelName(): String? = NpuSupport.hexagonArch()?.let { "libggml-htp-$it.so" }

    const val PLUGIN = "libggml-hexagon.so"

    fun isInstalled(context: Context): Boolean =
        skelName()?.let { File(dir(context), it).let { f -> f.exists() && f.length() > 100_000 } } == true &&
            File(dir(context), PLUGIN).let { it.exists() && it.length() > 1_000_000 }

    /** Folder of the downloaded plugin and kernels, or null when they are not installed. */
    fun installedDirOrNull(context: Context): File? = dir(context).takeIf { isInstalled(context) }

    fun remove(context: Context) {
        dir(context).listFiles()?.forEach { it.setWritable(true); it.delete() }
    }

    /** The newest llama.cpp build in the matching range that has the Snapdragon package, or null. */
    private fun findTag(): String? {
        for (n in KNOWN_SHA256.keys.filter { it in COMPAT_MIN..COMPAT_MAX }.sortedDescending()) {
            val url = assetUrl("b$n")
            try {
                http.newCall(Request.Builder().url(url).head().build()).execute().use { r ->
                    if (r.code in 200..399) return "b$n"
                }
            } catch (e: Exception) {
                Log.w(TAG, "b$n: ${e.message}")
            }
        }
        return null
    }

    private fun assetName(tag: String) = "llama-$tag-bin-android-arm64-snapdragon.tar.gz"
    private fun assetUrl(tag: String) = "https://github.com/ggml-org/llama.cpp/releases/download/$tag/${assetName(tag)}"

    /** Downloads the package and installs this chip's kernels. Returns the llama.cpp build that was used. */
    suspend fun install(context: Context, onProgress: (done: Long, total: Long) -> Unit): Result<String> = withContext(Dispatchers.IO) {
        if (com.localai.latas.BuildConfig.EDITION_PLAY) return@withContext Result.failure(IllegalStateException("not available in this edition"))
        val skel = skelName() ?: return@withContext Result.failure(IllegalStateException(tr("This phone has no supported Hexagon NPU.", "Este teléfono no tiene un NPU Hexagon soportado.")))
        val tag = findTag() ?: return@withContext Result.failure(IllegalStateException(
            tr("No llama.cpp build with the Snapdragon package was found in the range b$COMPAT_MIN–b$COMPAT_MAX.", "No se encontró ninguna versión de llama.cpp con el paquete Snapdragon en el rango b$COMPAT_MIN–b$COMPAT_MAX.")))
        val expected = KNOWN_SHA256[tag.removePrefix("b").toIntOrNull()] ?: return@withContext Result.failure(IllegalStateException("no known SHA-256 for $tag"))
        Log.i(TAG, "using $tag, expected SHA-256 $expected")
        val tmp = File(context.cacheDir, "hexagon-pkg.tar.gz")
        try {
            val md = MessageDigest.getInstance("SHA-256")
            httpFollow.newCall(Request.Builder().url(assetUrl(tag)).build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext Result.failure(IllegalStateException("HTTP ${r.code}"))
                val body = r.body ?: return@withContext Result.failure(IllegalStateException("empty body"))
                val total = body.contentLength()
                var done = 0L
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                return@withContext Result.failure(IllegalStateException(tr("The download is corrupt (SHA-256 mismatch). It was not installed.", "La descarga está dañada o alterada (el SHA-256 no coincide). No se ha instalado.")))
            }
            Log.i(TAG, "package SHA-256 $actual")
            dir(context).mkdirs()
            dir(context).listFiles()?.forEach { it.setWritable(true); it.delete() }
            for (name in listOf(skel, PLUGIN)) {
                val target = File(dir(context), name)
                val found = tmp.inputStream().buffered(1 shl 16).use { raw ->
                    GZIPInputStream(raw, 1 shl 16).use { extractTar(it, "/lib/$name", target) }
                }
                if (!found) { remove(context); return@withContext Result.failure(IllegalStateException(tr("$name is not in the package.", "$name no está en el paquete."))) }
                target.setReadOnly()   // code that the app loads must not be writable
                Log.i(TAG, "installed ${target.absolutePath} (${target.length()} bytes) from $tag")
            }
            Result.success(tag)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            tmp.delete()
        }
    }

    /** Writes the first entry of the tar stream whose name ends with [suffix] to [target]; false if there is none. */
    private fun extractTar(input: InputStream, suffix: String, target: File): Boolean {
        val header = ByteArray(512)
        var longName: String? = null
        while (true) {
            if (!readFully(input, header)) return false
            if (header.all { it == 0.toByte() }) return false
            var name = cString(header, 0, 100)
            val prefix = cString(header, 345, 155)
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            val size = octal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val padded = (size + 511) / 512 * 512
            when (type) {
                'L' -> {   // GNU long name: the data is the next entry's name
                    val data = ByteArray(size.toInt())
                    if (!readFully(input, data)) return false
                    skip(input, padded - size)
                    longName = String(data, Charsets.UTF_8).trimEnd('\u0000')
                }
                '0', '\u0000' -> {
                    val entry = longName ?: name
                    longName = null
                    if (entry.endsWith(suffix)) {
                        val part = File(target.parentFile, target.name + ".part")
                        part.outputStream().use { out ->
                            var left = size
                            val buf = ByteArray(1 shl 16)
                            while (left > 0) {
                                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (n < 0) return false
                                out.write(buf, 0, n)
                                left -= n
                            }
                        }
                        skip(input, padded - size)
                        return part.renameTo(target)
                    }
                    skip(input, padded)
                }
                else -> { longName = null; skip(input, padded) }
            }
        }
    }

    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun octal(b: ByteArray, off: Int, len: Int): Long =
        cString(b, off, len).trim().ifEmpty { "0" }.toLong(8)

    private fun readFully(input: InputStream, b: ByteArray): Boolean {
        var read = 0
        while (read < b.size) {
            val n = input.read(b, read, b.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun skip(input: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(1 shl 14)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return
            left -= n
        }
    }
}
