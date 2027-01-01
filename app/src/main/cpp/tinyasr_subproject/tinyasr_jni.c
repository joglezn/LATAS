/* SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Jorge González Núñez (https://github.com/joglezn)
 *
 * Unofficial Android (JNI) bindings for TinyASR (https://github.com/dkaraush/tinyasr, Apache-2.0).
 * Written from scratch against the public C headers (tinyasr.h, tinylid.h). Not affiliated with or endorsed by Telegram.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include "tinyasr.h"
#include "tinylid.h"

#define TAG "TinyAsrJni"
#define MAX_THREADS 4

typedef struct {
    tinyasr_models *asr;
    TinylidModel *lid; /* optional */
    uint32_t threads;  /* how many threads the models were set up with */
    cpu_set_t big;     /* the fast cores, or empty when unknown */
    int has_big;
} handle_t;

static void throw_ise(JNIEnv *env, const char *msg) {
    jclass c = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (c) (*env)->ThrowNew(env, c, msg);
}

static uint8_t *read_file(const char *path, size_t *len) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n <= 0) { fclose(f); return NULL; }
    uint8_t *b = (uint8_t *)malloc((size_t)n);
    if (b && fread(b, 1, (size_t)n, f) != (size_t)n) { free(b); b = NULL; }
    fclose(f);
    if (b) *len = (size_t)n;
    return b;
}

/* The cores whose capacity is within 10 % of the largest one (the same idea as the example in TinyASR's include/tinyasr.h, Apache-2.0). */
static int find_big_cores(cpu_set_t *set) {
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[80];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    CPU_ZERO(set);
    for (int i = 0; i < n; i++)
        if (max > 0 && cap[i] * 10 >= max * 9) { CPU_SET(i, set); big++; }
    return big;
}

JNIEXPORT jlong JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeLoad(JNIEnv *env, jclass cls, jstring jmodel,
                                                                    jstring jvad, jstring jlid, jint threads) {
    (void)cls;
    char err[512] = {0};
    const char *model = (*env)->GetStringUTFChars(env, jmodel, NULL);
    const char *vad = (*env)->GetStringUTFChars(env, jvad, NULL);
    handle_t *h = (handle_t *)calloc(1, sizeof *h);
    h->asr = tinyasr_load_file(model, vad, err, sizeof err);
    (*env)->ReleaseStringUTFChars(env, jmodel, model);
    (*env)->ReleaseStringUTFChars(env, jvad, vad);
    if (!h->asr) {
        free(h);
        throw_ise(env, err[0] ? err : "tinyasr_load_file failed");
        return 0;
    }
    int big = find_big_cores(&h->big);
    h->has_big = big > 0;
    int want = threads > 0 ? threads : (big > 0 ? big : 1);
    if (want > MAX_THREADS) want = MAX_THREADS;
    if (big > 0 && want > big) want = big;
    h->threads = (uint32_t)want;

    if (jlid) {
        const char *lidp = (*env)->GetStringUTFChars(env, jlid, NULL);
        const char *vadp = (*env)->GetStringUTFChars(env, jvad, NULL);
        size_t ln = 0, vn = 0;
        uint8_t *lb = read_file(lidp, &ln), *vb = read_file(vadp, &vn);
        if (lb && vb) {
            h->lid = tinylid_load(lb, ln);
            if (h->lid && tinylid_set_vad(h->lid, vb, vn) != 0)
                __android_log_print(ANDROID_LOG_WARN, TAG, "tinylid: VAD rejected");
        } else {
            __android_log_print(ANDROID_LOG_WARN, TAG, "tinylid files unreadable");
        }
        free(lb);
        free(vb);
        (*env)->ReleaseStringUTFChars(env, jlid, lidp);
        (*env)->ReleaseStringUTFChars(env, jvad, vadp);
    }
    return (jlong)(intptr_t)h;
}

JNIEXPORT void JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeFree(JNIEnv *env, jclass cls, jlong ptr) {
    (void)env; (void)cls;
    handle_t *h = (handle_t *)(intptr_t)ptr;
    if (!h) return;
    tinyasr_free(h->asr);
    if (h->lid) tinylid_free(h->lid);
    free(h);
}

JNIEXPORT jobjectArray JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeLanguages(JNIEnv *env, jclass cls, jlong ptr) {
    (void)cls;
    handle_t *h = (handle_t *)(intptr_t)ptr;
    uint32_t n = h ? tinyasr_lang_count(h->asr) : 0;
    jclass sc = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)n, sc, NULL);
    for (uint32_t i = 0; i < n; i++) {
        jstring s = (*env)->NewStringUTF(env, tinyasr_lang(h->asr, i));
        (*env)->SetObjectArrayElement(env, arr, (jsize)i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return arr;
}

/* Pins the calling thread to the fast cores for the duration of one call; restores its old affinity afterwards. */
typedef struct { cpu_set_t old; int pinned; } pin_t;
static void pin(handle_t *h, pin_t *p) {
    p->pinned = 0;
    if (!h->has_big) return;
    if (sched_getaffinity(0, sizeof p->old, &p->old) != 0) return;
    if (sched_setaffinity(0, sizeof h->big, &h->big) == 0) p->pinned = 1;
}
static void unpin(pin_t *p) { if (p->pinned) sched_setaffinity(0, sizeof p->old, &p->old); }

JNIEXPORT jstring JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeDetect(JNIEnv *env, jclass cls, jlong ptr,
                                                                        jfloatArray jpcm, jstring jcand) {
    (void)cls;
    handle_t *h = (handle_t *)(intptr_t)ptr;
    if (!h || !h->lid) return (*env)->NewStringUTF(env, "");
    jsize n = (*env)->GetArrayLength(env, jpcm);
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jpcm, NULL);
    const char *cand = (*env)->GetStringUTFChars(env, jcand, NULL);
    char lang[32] = {0};
    float p = 0;
    pin_t pt;
    pin(h, &pt);
    tinylid_set_threads(h->lid, h->threads);
    int r = tinylid_detect(h->lid, pcm, (size_t)n, cand, lang, sizeof lang, &p);
    unpin(&pt);
    (*env)->ReleaseStringUTFChars(env, jcand, cand);
    (*env)->ReleaseFloatArrayElements(env, jpcm, pcm, JNI_ABORT);
    if (r != 1) lang[0] = 0;
    return (*env)->NewStringUTF(env, lang);
}

/* Returns the JSON arrays the library produces, one per line (the Kotlin side parses them). */
JNIEXPORT jstring JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeTranscribe(JNIEnv *env, jclass cls, jlong ptr,
                                                                            jfloatArray jpcm, jstring jlang,
                                                                            jint beam) {
    (void)cls;
    handle_t *h = (handle_t *)(intptr_t)ptr;
    if (!h) { throw_ise(env, "closed"); return NULL; }
    jsize n = (*env)->GetArrayLength(env, jpcm);
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jpcm, NULL);
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    char err[512] = {0};
    pin_t pt;
    pin(h, &pt);
    tinyasr_set_threads(h->asr, h->threads);
    tinyasr_file *f = tinyasr_file_new(h->asr, lang, beam > 0 ? (uint32_t)beam : 0, err, sizeof err);
    char *out = NULL;
    size_t cap = 0, len = 0;
    if (f) {
        tinyasr_file_push(f, pcm, (size_t)n);
        tinyasr_file_finish(f);
        const char *piece;
        while ((piece = tinyasr_file_next(f)) != NULL) {
            size_t pl = strlen(piece);
            if (len + pl + 2 > cap) {
                cap = (len + pl + 2) * 2;
                out = (char *)realloc(out, cap);
            }
            memcpy(out + len, piece, pl);
            len += pl;
            out[len++] = '\n';
        }
        tinyasr_file_free(f);
    }
    unpin(&pt);
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    (*env)->ReleaseFloatArrayElements(env, jpcm, pcm, JNI_ABORT);
    if (!f) { throw_ise(env, err[0] ? err : "tinyasr_file_new failed"); return NULL; }
    if (out) out[len] = 0;
    jstring res = (*env)->NewStringUTF(env, out ? out : "");
    free(out);
    return res;
}

JNIEXPORT jint JNICALL Java_org_tinyasr_unofficial_TinyAsrNative_nativeThreads(JNIEnv *env, jclass cls, jlong ptr) {
    (void)env; (void)cls;
    handle_t *h = (handle_t *)(intptr_t)ptr;
    return h ? (jint)h->threads : 0;
}
