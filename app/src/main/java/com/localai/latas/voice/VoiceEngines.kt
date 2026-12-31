// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import android.content.Context
import android.util.Log

/**
 * Which voice engine is used: TinyASR (default, bundled, English/Spanish/Italian/Portuguese) or Whisper (optional, downloaded on request, more
 * languages). Only the chosen engine is created and loaded, so the other one takes no memory.
 */
object VoiceEngines {
    /** Preference key (in latas_prefs): "tinyasr" (default) or "whisper". */
    const val PREF_VOICE_ENGINE = "VOICE_ENGINE"
    const val TINYASR = "tinyasr"
    const val WHISPER = "whisper"

    /** The engine the user chose, falling back to TinyASR when Whisper was chosen but its model is not downloaded. */
    fun chosen(context: Context): String {
        val prefs = context.getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        val v = prefs.getString(PREF_VOICE_ENGINE, TINYASR)
        return if (v == WHISPER && WhisperModelInstaller(context).findInstalledModel() != null) WHISPER else TINYASR
    }

    /** A new, not yet loaded engine of the chosen kind. */
    fun create(context: Context): SpeechEngine =
        if (chosen(context) == WHISPER) WhisperEngine() else TinyAsrEngine(context)

    /** Loads [engine]; false when its model or native library is missing (voice stays off, the rest of the app works). */
    suspend fun load(context: Context, engine: SpeechEngine): Boolean = try {
        when (engine) {
            is TinyAsrEngine -> engine.load()
            is WhisperEngine -> WhisperModelInstaller(context).findInstalledModel()?.let { engine.loadModel(it.absolutePath) } ?: false
            else -> false
        }
    } catch (t: Throwable) {
        Log.w("VoiceEngines", "voice engine not available: ${t.message}")
        false
    }
}
