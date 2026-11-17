#include <jni.h>
#include <string>
#include "sd_subproject/sd_engine.h"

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
        jstring outPathJ) {
    std::string res = latas_sd::generate(
            to_str(env, modelPathJ), to_str(env, promptJ), to_str(env, negativeJ),
            width, height, steps, (long long) seed, nThreads,
            to_str(env, taesdPathJ), to_str(env, outPathJ));
    return env->NewStringUTF(res.c_str());
}
