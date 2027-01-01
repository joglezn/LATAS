// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Jorge González Núñez (https://github.com/joglezn)
//
// Unofficial Android bindings for TinyASR (https://github.com/dkaraush/tinyasr, Apache-2.0).
// Not affiliated with or endorsed by Telegram.

package org.tinyasr.unofficial

import org.json.JSONArray
import java.io.Closeable

/**
 * Offline speech recognition with TinyASR models.
 *
 * Models: one `.tzf` language pack (uncompressed; the repository ships them gzipped, gunzip them first), `silero_vad.onnx`
 * (uncompressed) and optionally `tinylid.bin` (uncompressed) to detect the spoken language.
 * Audio: mono 16 kHz float in [-1, 1]. Not thread-safe: call from one thread at a time.
 */
class TinyAsr private constructor(private var handle: Long) : Closeable {

    data class Word(val text: String, val start: Float, val end: Float)

    data class Result(val text: String, val language: String, val words: List<Word>)

    /** Language codes the loaded pack understands (e.g. "en", "es", "it", "pt"). */
    val languages: List<String> get() = TinyAsrNative.nativeLanguages(handle).toList()

    /** True when a language-identification model was loaded, so [detectLanguage] works. */
    val canDetectLanguage: Boolean get() = hasLid

    /** Number of threads the engine uses (the fast cores, at most 4). */
    val threads: Int get() = TinyAsrNative.nativeThreads(handle)

    private var hasLid = false

    /** The most likely language among [candidates] (codes of [languages]), or null if no speech was heard or no LID model is loaded. */
    fun detectLanguage(pcm: FloatArray, candidates: List<String> = languages): String? {
        check(handle != 0L) { "closed" }
        val code = TinyAsrNative.nativeDetect(handle, pcm, candidates.joinToString(","))
        return code.takeIf { it.isNotEmpty() }
    }

    /**
     * Transcribes [pcm] in [language] (one code of [languages]); when null the language is detected first among [candidates].
     * [beam]: 1 = greedy and fastest, 0 = the library's default (4).
     */
    fun transcribe(pcm: FloatArray, language: String? = null, candidates: List<String> = languages, beam: Int = 0): Result {
        check(handle != 0L) { "closed" }
        val lang = language
            ?: detectLanguage(pcm, candidates)
            ?: candidates.firstOrNull()
            ?: error("no language")
        val raw = TinyAsrNative.nativeTranscribe(handle, pcm, lang, beam)
        val words = ArrayList<Word>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val arr = JSONArray(line)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                words.add(Word(o.getString("text"), o.optDouble("start", 0.0).toFloat(), o.optDouble("end", 0.0).toFloat()))
            }
        }
        return Result(words.joinToString(" ") { it.text }.trim(), lang, words)
    }

    override fun close() {
        if (handle != 0L) { TinyAsrNative.nativeFree(handle); handle = 0L }
    }

    companion object {

        /**
         * Loads a language pack. [lidPath] is optional. [threads] 0 = the number of fast cores (at most 4).
         * Throws [IllegalStateException] with the library's reason when a file is corrupt or of another version.
         */
        fun load(modelPath: String, vadPath: String, lidPath: String? = null, threads: Int = 0): TinyAsr {
            val h = TinyAsrNative.nativeLoad(modelPath, vadPath, lidPath, threads)
            return TinyAsr(h).also { it.hasLid = lidPath != null }
        }
    }
}

/** The raw JNI entry points. Not part of the public API: use [TinyAsr]. */
object TinyAsrNative {
    init { System.loadLibrary("tinyasr_jni") }
    @JvmStatic external fun nativeLoad(model: String, vad: String, lid: String?, threads: Int): Long
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeLanguages(handle: Long): Array<String>
    @JvmStatic external fun nativeThreads(handle: Long): Int
    @JvmStatic external fun nativeDetect(handle: Long, pcm: FloatArray, candidates: String): String
    @JvmStatic external fun nativeTranscribe(handle: Long, pcm: FloatArray, lang: String, beam: Int): String
}
