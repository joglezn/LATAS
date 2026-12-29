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
    const val COMPAT_MIN = 12591
    const val COMPAT_MAX = 12633

    /**
     * SHA-256 of `llama-b<N>-bin-android-arm64-snapdragon.tar.gz` for each compatible build that has the package (the same builds as `matching` in
     * assets/hexagon-plugin.json). The package is native code that the app loads, so it is only installed if it matches one of these:
     * a missing or different hash is an error, never "not checked". When the range above changes, add the hashes of the new builds
     * (`sha256sum` of the asset, or the digest GitHub shows on the release).
     */
    private val KNOWN_SHA256 = mapOf(
        12591 to "0d4f9ec8016d69f6683bedfda2d408c3ba21da630ea40af825e03a5bc3ef8248",
        12596 to "27a4c583a11f4ae214820c6a7baa4b9438df23826c04575d3af27af93c2e7ffb",
        12597 to "13138d8d42c6e9bc9489eee087bf00c270d19513a327b40b1b5f34c5fdd8f5b8",
        12599 to "105c3565191af97bcf32fa4cde4380a77235745d5008743e9847ecaedc8ae072",
        12600 to "2668cf92c4ea29e99fbddab8c42d8f57df44d3c14354d586f8f2c0d437ccae0e",
        12602 to "b3a4e60d96dca0bf6d17fe13643614a0791079a5b1fd933f99c331520abf645d",
        12603 to "23a103daaeb6a24f1332058d2c36ac9a5c1708db160c0f90e33c86cad71d06b2",
        12604 to "1cb5f92e1cc887ce2d06a64a02d21dcaea76c388b5d92c81a90d717ccb934e31",
        12606 to "5de2d782bb02742d4a9f4d957fc07fb54c74f165b30e9c926f21ad3b14c5f707",
        12608 to "b03d54178001fff70c73b22a39b6a1f15e308d0a69c4d15d4c51601bbbb9a03b",
        12609 to "74d8a0ba9ea2d45444bab38217e161d5e0c3e807c7c35b23e8dd4ddf40bfa8b2",
        12611 to "23e9f0c526b0d2b44436c33f4f7a07b3be44a4aded3c17a13b9ebe5b8eb2f44c",
        12612 to "277c80ba5d9436f8ca5ac1b18a949d0f2fd80bcc4b48800ef947ac3ef3254512",
        12613 to "734c4fc7845d9df9847bec5f18f9df55ce9e8aa118669ae9af974a974ca58816",
        12615 to "ec125310f20271420dd871e847d5a41ffbc869cefd7e77df50d9cc646dbe3679",
        12617 to "c851426896c74411ecc6a64ac4bd6a4fbabf5c0f712fd96fec1731c29a5f3298",
        12618 to "070ffde6e1040ce8f0c7f6c41144dbf1772e850f22fd1b02de448dd92f74fbfb",
        12619 to "b1244a71b36698749e786508afa95439dedf70e0b79de016cf7931943ad2e4aa",
        12620 to "9703e4e0918ae2fde38d41247aadd83c0dbfe9466be09bd5c62feccbfc7b1572",
        12621 to "a3b71f08da4f169dcf122205d07707755626721a0a6a85466df82d26eaa8a6ef",
        12622 to "fdcc9e158263fb315d58ffc3dda9fd30fc6ad4d12bab7d9c5bcfe23105d29a6b",
        12623 to "771c51343ec98ae042248f0fe0d411aeb9967d52c7b0b125185f92b1b82dabd3",
        12624 to "52ca8782cece55466d911f5193c6b80d57c415e04f8db71728c10ddc0230e4dd",
        12625 to "a1dc0e10049a5b19cad23bd3923d92d19aa893b83556cf5701de4ab46cd0c327",
        12626 to "7681e128956a65dd052907598a1db95f87147d2119a0ab0a1be9fd6e1cf1eb33",
        12627 to "a88c1ac293c1b4bb28105dceedf5a2885c57c301bab7eca07db0dc22524c69e3",
        12628 to "463436a2fa066a560435cc15e6c7676aebb256205ea10e2396470b62f3cc0569",
        12629 to "ca179e2161c7795dfaf653803aee6db72bf5005c42f97dec283c33fd98683339",
        12631 to "fb4ad7a08bbc99b5f64570d955c0bbd02eba77a877e37a6594c8adbc98e78310",
        12632 to "607c480faca2812ac61792427296eb2b53e913e5a78bd25c8675b96b530acb68",
        12633 to "294c16264b5c7fd5c40bb5f931bc6f98f65d2d8bed3d0a298e1653bd17a881b2"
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
