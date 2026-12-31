// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

/** A speech-to-text engine for the voice notes (Whisper, or TinyASR as an option). Input: mono 16 kHz float PCM. */
interface SpeechEngine {
    /** Short name shown in /stats. */
    val label: String
    fun isLoaded(): Boolean
    /** Text of the audio, or "" when nothing was recognised. */
    suspend fun transcribe(pcm: FloatArray): String
    fun release()
}
