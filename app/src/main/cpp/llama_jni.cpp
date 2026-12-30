// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include <jni.h>
#include <string>
#include <vector>
#include "llama_subproject/llama_engine.h"
#include "llama_subproject/embed_engine.h"
#include "latas_lang.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_loadModelNative(
        JNIEnv * env,
        jobject /* this */,
        jstring modelPathJ,
        jstring mmprojPathJ,
        jint nCtx,
        jint nThreads,
        jint nGpuLayers,
        jint accel,
        jstring libDirJ,
        jint nNpuSessions) {
    const char * modelPath = env->GetStringUTFChars(modelPathJ, nullptr);
    std::string pathStr(modelPath);
    env->ReleaseStringUTFChars(modelPathJ, modelPath);

    std::string mmprojStr;
    if (mmprojPathJ != nullptr) {
        const char * mmprojPath = env->GetStringUTFChars(mmprojPathJ, nullptr);
        mmprojStr = mmprojPath;
        env->ReleaseStringUTFChars(mmprojPathJ, mmprojPath);
    }

    std::string libDir;
    if (libDirJ != nullptr) {
        const char * s = env->GetStringUTFChars(libDirJ, nullptr);
        libDir = s;
        env->ReleaseStringUTFChars(libDirJ, s);
    }
    std::string res = latas::load_model(pathStr, mmprojStr, nCtx, nThreads, nGpuLayers, accel, libDir, nNpuSessions);
    return env->NewStringUTF(res.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_formatChatNative(
        JNIEnv * env,
        jobject /* this */,
        jobjectArray rolesJ,
        jobjectArray contentsJ) {
    const int count = env->GetArrayLength(rolesJ);
    std::vector<std::string> roles(count);
    std::vector<std::string> contents(count);

    for (int i = 0; i < count; ++i) {
        auto rObj = (jstring) env->GetObjectArrayElement(rolesJ, i);
        auto cObj = (jstring) env->GetObjectArrayElement(contentsJ, i);
        const char * rPtr = env->GetStringUTFChars(rObj, nullptr);
        const char * cPtr = env->GetStringUTFChars(cObj, nullptr);
        roles[i] = rPtr;
        contents[i] = cPtr;
        env->ReleaseStringUTFChars(rObj, rPtr);
        env->ReleaseStringUTFChars(cObj, cPtr);
        env->DeleteLocalRef(rObj);
        env->DeleteLocalRef(cObj);
    }

    std::string formatted = latas::format_chat(roles, contents);
    return env->NewStringUTF(formatted.c_str());
}

// Sampling besides the temperature; applies to the next generations (the caller holds the inference lock). seed < 0: random.
extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_llama_LlamaApiClient_setSamplingNative(
        JNIEnv * /* env */,
        jobject /* this */,
        jfloat topP,
        jint topK,
        jfloat minP,
        jfloat repeatPenalty,
        jlong seed) {
    latas::Sampling s;
    s.top_p = topP;
    s.top_k = topK;
    s.min_p = minP;
    s.repeat_penalty = repeatPenalty;
    s.seed = seed;
    latas::set_sampling(s);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_generateNative(
        JNIEnv * env,
        jobject /* this */,
        jstring promptJ,
        jint maxTokens,
        jfloat temperature) {
    const char * promptCStr = env->GetStringUTFChars(promptJ, nullptr);
    std::string prompt(promptCStr);
    env->ReleaseStringUTFChars(promptJ, promptCStr);

    std::string output = latas::generate_text(prompt, maxTokens, temperature);
    return env->NewStringUTF(output.c_str());
}

// Streaming: calls TokenListener.onToken(String): Boolean for every piece of clean text; false (or an exception) stops the generation.
extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_generateStreamNative(
        JNIEnv * env,
        jobject /* this */,
        jstring promptJ,
        jint maxTokens,
        jfloat temperature,
        jobject listener) {
    const char * promptCStr = env->GetStringUTFChars(promptJ, nullptr);
    std::string prompt(promptCStr);
    env->ReleaseStringUTFChars(promptJ, promptCStr);

    jclass cls = env->GetObjectClass(listener);
    jmethodID onToken = env->GetMethodID(cls, "onToken", "(Ljava/lang/String;)Z");
    env->DeleteLocalRef(cls);
    if (onToken == nullptr) {
        env->ExceptionClear();
        std::string output = latas::generate_text(prompt, maxTokens, temperature);
        return env->NewStringUTF(output.c_str());
    }
    latas::TokenSink sink = [&](const std::string & piece) -> bool {
        jstring js = env->NewStringUTF(piece.c_str());   // pieces are complete UTF-8 (StreamEmitter)
        if (js == nullptr) { env->ExceptionClear(); return false; }
        jboolean keep = env->CallBooleanMethod(listener, onToken, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
        return keep == JNI_TRUE;
    };
    std::string output = latas::generate_text(prompt, maxTokens, temperature, &sink);
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_generateWithImageNative(
        JNIEnv * env,
        jobject /* this */,
        jstring promptWithMediaMarkerJ,
        jstring imagePathJ,
        jint maxTokens,
        jfloat temperature) {
    const char * promptCStr = env->GetStringUTFChars(promptWithMediaMarkerJ, nullptr);
    std::string prompt(promptCStr);
    env->ReleaseStringUTFChars(promptWithMediaMarkerJ, promptCStr);

    const char * imgCStr = env->GetStringUTFChars(imagePathJ, nullptr);
    std::string imgPath(imgCStr);
    env->ReleaseStringUTFChars(imagePathJ, imgCStr);

    std::string output = latas::generate_with_image(prompt, imgPath, maxTokens, temperature);
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_llama_LlamaApiClient_unloadModelNative(
        JNIEnv * /* env */,
        jobject /* this */) {
    latas::unload_model();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_llama_LlamaApiClient_isModelLoadedNative(
        JNIEnv * /* env */,
        jobject /* this */) {
    return latas::is_model_loaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_llama_LlamaApiClient_isVisionLoadedNative(
        JNIEnv * /* env */,
        jobject /* this */) {
    return latas::is_vision_loaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_backendInfoNative(
        JNIEnv * env,
        jobject /* this */) {
    return env->NewStringUTF(latas::backend_info().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_cpuNoteNative(JNIEnv * env, jobject) {
    return env->NewStringUTF(latas::cpu_note().c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_localai_latas_llama_LlamaApiClient_setCpuBusyNative(JNIEnv *, jobject, jboolean busy) {
    return latas::set_cpu_busy(busy == JNI_TRUE);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_lastStatsNative(
        JNIEnv * env,
        jobject /* this */) {
    return env->NewStringUTF(latas::last_stats().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_benchNative(
        JNIEnv * env,
        jobject /* this */,
        jint nPrompt,
        jint nGen) {
    return env->NewStringUTF(latas::bench(nPrompt, nGen).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_llama_LlamaApiClient_setLanguageNative(JNIEnv *, jobject, jboolean spanish) {
    latas_es_flag().store(spanish == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_llama_LlamaApiClient_setForceVisionNative(JNIEnv *, jobject, jboolean v) {
    latas::set_force_vision(v == JNI_TRUE);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_llama_LlamaApiClient_visionReasonNative(JNIEnv * env, jobject) {
    return env->NewStringUTF(latas::vision_reason().c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_localai_latas_llama_LlamaApiClient_contextSizeNative(JNIEnv *, jobject) {
    return (jint) latas::context_size();
}

// ---- Embeddings model of the offline document search (knowledge/Embedder.kt); independent of the chat model ----

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_knowledge_Embedder_loadNative(JNIEnv * env, jobject, jstring pathJ, jint nThreads) {
    const char * p = env->GetStringUTFChars(pathJ, nullptr);
    std::string path(p);
    env->ReleaseStringUTFChars(pathJ, p);
    return env->NewStringUTF(latas::embed_load(path, nThreads).c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_knowledge_Embedder_isLoadedNative(JNIEnv *, jobject) {
    return latas::embed_loaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_localai_latas_knowledge_Embedder_dimNative(JNIEnv *, jobject) {
    return (jint) latas::embed_dim();
}

// The unit-length vector of the text, or null when it could not be embedded.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_localai_latas_knowledge_Embedder_embedNative(JNIEnv * env, jobject, jstring textJ) {
    const char * t = env->GetStringUTFChars(textJ, nullptr);
    std::string text(t);
    env->ReleaseStringUTFChars(textJ, t);
    std::vector<float> v;
    if (!latas::embed_text(text, v)) return nullptr;
    jfloatArray out = env->NewFloatArray((jsize) v.size());
    if (out == nullptr) return nullptr;
    env->SetFloatArrayRegion(out, 0, (jsize) v.size(), v.data());
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_knowledge_Embedder_unloadNative(JNIEnv *, jobject) {
    latas::embed_unload();
}
