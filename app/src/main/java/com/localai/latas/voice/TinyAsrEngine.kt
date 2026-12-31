// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tinyasr.unofficial.TinyAsr
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * The voice engine: TinyASR (Telegram, Apache-2.0) through the unofficial Android bindings in org.tinyasr.unofficial.
 * The English/Spanish/Italian/Portuguese pack, the Silero VAD and the language identifier ship inside the APK (gzip files named *.gz.packed in assets/tinyasr) and are
 * unpacked once to the app's private storage. The spoken language is detected on each voice note among the pack's languages.
 */
class TinyAsrEngine(context: Context) : SpeechEngine {

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var engine: TinyAsr? = null

    override val label: String = "TinyASR"

    override fun isLoaded(): Boolean = engine != null

    /** Unpacks the models if needed and loads them. False if the build has no TinyASR (no native library or no models). */
    suspend fun load(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (engine != null) return@withLock true
            try {
                if (!isBundled(appContext)) return@withLock false
                val (model, vad, lid) = unpackAll(appContext)
                engine = TinyAsr.load(model.absolutePath, vad.absolutePath, lid.absolutePath)
                Log.i(TAG, "loaded, ${engine?.threads} threads, languages ${engine?.languages}")
                true
            } catch (t: Throwable) {
                // Covers UnsatisfiedLinkError and a corrupt model: voice is left off, the rest of the app keeps working.
                Log.w(TAG, "TinyASR not available: ${t.message}")
                false
            }
        }
    }

    override suspend fun transcribe(pcm: FloatArray): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val e = engine ?: return@withLock ""
            val r = e.transcribe(pcm, language = null, candidates = e.languages, beam = 0)
            Log.i(TAG, "language ${r.language}, ${r.words.size} words")
            r.text
        }
    }

    override fun release() {
        engine?.close()
        engine = null
    }

    companion object {
        private const val TAG = "TinyAsrEngine"
        const val DISPLAY_NAME = "TinyASR (en, es, it, pt)"
        private const val MODEL_ASSET = "tinyasr/en-es-it-pt.tzf.gz.packed"
        private const val VAD_ASSET = "tinyasr/silero_vad.onnx.gz.packed"
        private const val LID_ASSET = "tinyasr/tinylid.bin.gz.packed"

        private fun dir(context: Context) = File(context.applicationContext.filesDir, "tinyasr")

        private fun target(context: Context, asset: String, outName: String): Pair<File, File> =
            File(dir(context), outName) to File(dir(context), "$outName.ok")

        private fun isFresh(context: Context, asset: String, outName: String): Boolean {
            val (out, marker) = target(context, asset, outName)
            val size = try { context.assets.openFd(asset).use { it.length }.toString() } catch (_: IOException) { return false }
            return out.exists() && marker.exists() && marker.readText() == size
        }

        /** True when the models were already unpacked to the app's storage (so the first voice use does not wait). */
        fun isUnpacked(context: Context): Boolean =
            isFresh(context, MODEL_ASSET, "en-es-it-pt.tzf") && isFresh(context, VAD_ASSET, "silero_vad.onnx") && isFresh(context, LID_ASSET, "tinylid.bin")

        /** Unpacks (once) the three model files from the APK and returns them: pack, VAD, language identifier. */
        fun unpackAll(context: Context): Triple<File, File, File> = Triple(
            unpack(context, MODEL_ASSET, "en-es-it-pt.tzf"),
            unpack(context, VAD_ASSET, "silero_vad.onnx"),
            unpack(context, LID_ASSET, "tinylid.bin")
        )

        private fun unpack(context: Context, asset: String, outName: String): File {
            val d = dir(context)
            d.mkdirs()
            if (isFresh(context, asset, outName)) return target(context, asset, outName).first
            val (out, marker) = target(context, asset, outName)
            val size = context.assets.openFd(asset).use { it.length }.toString()
            val tmp = File(d, "$outName.part")
            context.assets.open(asset).use { raw ->
                GZIPInputStream(raw, 1 shl 16).use { gz -> tmp.outputStream().use { gz.copyTo(it, 1 shl 20) } }
            }
            if (!tmp.renameTo(out)) throw IOException("Could not move $outName into place")
            marker.writeText(size)
            return out
        }

        /** True when this APK has the TinyASR models and the native library . */
        fun isBundled(context: Context): Boolean = try {
            val names = context.assets.list("tinyasr")?.toSet().orEmpty()
            val hasModels = listOf(MODEL_ASSET, VAD_ASSET, LID_ASSET).all { it.substringAfter('/') in names }
            // Loads libtinyasr_jni.so (throws UnsatisfiedLinkError when it is not in the APK).
            hasModels && Class.forName("org.tinyasr.unofficial.TinyAsrNative") != null
        } catch (_: Throwable) { false }
    }
}
