// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include <jni.h>
#include <string>
#include "sd_subproject/sd_engine.h"
#include "latas_lang.h"

static std::string to_str(JNIEnv * env, jstring s) {
    if (s == nullptr) return "";
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_image_ImageGenerator_generateImageNative(
        JNIEnv * env,
        jobject /* this */,
        jstring modelPathJ,
        jstring promptJ,
        jstring negativeJ,
        jint width,
        jint height,
        jint steps,
        jlong seed,
        jint nThreads,
        jstring taesdPathJ,
        jfloat guidance,
        jstring samplerJ,
        jstring schedulerJ,
        jstring llmPathJ,
        jstring vaePathJ,
        jboolean gpu,
        jboolean stepCache,
        jboolean keepLoaded,
        jstring libDirJ,
        jstring upscalerJ,
        jint upscaleTo,
        jstring initPathJ,
        jfloat strength,
        jstring outPathJ,
        jint count) {
    std::string res = latas_sd::generate(
            to_str(env, modelPathJ), to_str(env, promptJ), to_str(env, negativeJ),
            width, height, steps, (long long) seed, nThreads,
            to_str(env, taesdPathJ), guidance, to_str(env, samplerJ), to_str(env, schedulerJ), to_str(env, llmPathJ), to_str(env, vaePathJ), gpu == JNI_TRUE, stepCache == JNI_TRUE, keepLoaded == JNI_TRUE, to_str(env, libDirJ), to_str(env, upscalerJ), upscaleTo, to_str(env, initPathJ), strength, to_str(env, outPathJ), count);
    return env->NewStringUTF(res.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_image_ImageGenerator_generateNpuNative(
        JNIEnv * env,
        jobject /* this */,
        jstring modelDirJ,
        jstring libDirJ,
        jstring promptJ,
        jstring negativeJ,
        jint steps,
        jfloat guidance,
        jlong seed,
        jint sdVersion,
        jstring upscalerJ,
        jint upscaleTo,
        jint refineSteps,
        jint refinePasses,
        jstring initEncoderJ,
        jstring initRgbJ,
        jfloat strength,
        jstring outPathJ,
        jboolean keepLoaded,
        jint schedule,
        jint count) {
    std::string res = latas_sd::generate_npu(
            to_str(env, modelDirJ), to_str(env, libDirJ), to_str(env, promptJ), to_str(env, negativeJ),
            steps, guidance, (long long) seed, sdVersion, to_str(env, upscalerJ), upscaleTo, refineSteps, refinePasses,
            to_str(env, initEncoderJ), to_str(env, initRgbJ), strength, to_str(env, outPathJ), keepLoaded == JNI_TRUE, schedule, count);
    return env->NewStringUTF(res.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localai_latas_image_ImageGenerator_progressNative(JNIEnv * env, jobject) {
    return env->NewStringUTF(latas_sd::progress().c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_image_ImageGenerator_npuCompiledInNative(JNIEnv *, jobject) {
    return latas_sd::npu_compiled_in() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_image_ImageGenerator_releaseNative(JNIEnv *, jobject) {
    latas_sd::release();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localai_latas_image_ImageGenerator_coresRestrictedNative(JNIEnv *, jobject) {
    return latas_sd::cores_restricted() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_localai_latas_image_ImageGenerator_setLanguageNative(JNIEnv *, jobject, jboolean spanish) {
    latas_es_flag().store(spanish == JNI_TRUE);
}
