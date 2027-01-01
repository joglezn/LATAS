// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class WhisperEngine : SpeechEngine {

    private val whisperMutex = Mutex()

    private external fun loadWhisperModelNative(modelPath: String): Boolean
    private external fun transcribePcmNative(pcmSamples: FloatArray, nThreads: Int): String
    private external fun isWhisperLoadedNative(): Boolean
    private external fun freeWhisperNative()

    suspend fun loadModel(modelPath: String): Boolean = withContext(Dispatchers.IO) {
        whisperMutex.withLock {
            loadWhisperModelNative(modelPath)
        }
    }

    suspend fun transcribePcm(
        pcmSamples: FloatArray,
        nThreads: Int = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
    ): String = withContext(Dispatchers.IO) {
        whisperMutex.withLock {
            if (!isWhisperLoadedNative()) return@withLock ""
            transcribePcmNative(pcmSamples, nThreads).trim()
        }
    }

    override val label: String = "Whisper"

    override suspend fun transcribe(pcm: FloatArray): String = transcribePcm(pcm)

    override fun isLoaded(): Boolean = isWhisperLoadedNative()

    override fun release() {
        freeWhisperNative()
    }

    companion object {
        init {
            System.loadLibrary("latas_whisper")
        }
    }
}
