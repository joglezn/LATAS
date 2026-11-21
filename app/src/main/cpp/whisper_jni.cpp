// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include <jni.h>
#include <string>
#include <vector>
#include "whisper_subproject/whisper_engine.h"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_voice_WhisperEngine_loadWhisperModelNative(
        JNIEnv * env,
        jobject /* this */,
        jstring modelPathJ) {
    const char * pathCStr = env->GetStringUTFChars(modelPathJ, nullptr);
    std::string pathStr(pathCStr);
    env->ReleaseStringUTFChars(modelPathJ, pathCStr);

    return latas_whisper::load_model(pathStr) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_voice_WhisperEngine_transcribePcmNative(
        JNIEnv * env,
        jobject /* this */,
        jfloatArray pcmSamplesJ,
        jint nThreads) {
    jsize nSamples = env->GetArrayLength(pcmSamplesJ);
    if (nSamples <= 0) {
        return env->NewStringUTF("");
    }

    std::vector<float> pcm(nSamples);
    env->GetFloatArrayRegion(pcmSamplesJ, 0, nSamples, pcm.data());

    std::string result = latas_whisper::transcribe_pcm(pcm, nThreads);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_voice_WhisperEngine_isWhisperLoadedNative(
        JNIEnv * /* env */,
        jobject /* this */) {
    return latas_whisper::is_loaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_voice_WhisperEngine_freeWhisperNative(
        JNIEnv * /* env */,
        jobject /* this */) {
    latas_whisper::free_model();
}
