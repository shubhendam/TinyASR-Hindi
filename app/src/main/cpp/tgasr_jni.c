// JNI bridge between TinyAsr.kt and tinyasr's C API (tinyasr/include/tinyasr.h).
//
// Threading: tinyasr objects are not thread-safe, so the Kotlin side calls everything below from ONE thread (the
// "engine" HandlerThread). nativePinBigCores() pins that thread to the phone's big cores; the helper threads that
// tinyasr_set_threads() starts later inherit that pinning.
//
// Strings: tinyasr returns UTF-8 JSON (Devanagari + English). It goes back to Kotlin as byte[] and is decoded there,
// because JNI's NewStringUTF expects "modified UTF-8" and would reject 4-byte characters (emoji etc.).
#define _GNU_SOURCE
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

#define TAG "tgasr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass c = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (c != NULL) (*env)->ThrowNew(env, c, msg);
}

static jbyteArray to_bytes(JNIEnv *env, const char *s) {
    if (s == NULL) s = "[]";
    jsize n = (jsize)strlen(s);
    jbyteArray out = (*env)->NewByteArray(env, n);
    if (out != NULL) (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *)s);
    return out;
}

// Monotonic clock for tinyasr: it spaces its re-decodes by how long the last one really took on this phone.
static double mono_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

// From tinyasr.h: pin the calling thread to the big cores (cpu_capacity >= 90% of the largest). Returns how many.
JNIEXPORT jint JNICALL
Java_com_example_tg_1asr_TinyAsr_nativePinBigCores(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    LOGI("cpus=%d big=%d (max capacity %d)", n, big, max);
    return big;
}

// Loads the recognizer (.tzf) and Silero VAD (.onnx) straight from the APK. Both are stored uncompressed
// (noCompress in build.gradle.kts), so AAsset_getBuffer maps them in place; tinyasr_load copies what it needs into its
// own packed model, then the mapping is closed. Returns the models handle, or throws with tinyasr's reason.
JNIEXPORT jlong JNICALL
Java_com_example_tg_1asr_TinyAsr_nativeLoad(JNIEnv *env, jclass cls, jobject jassets, jstring jasr, jstring jvad,
                                            jint threads) {
    (void)cls;
    AAssetManager *am = AAssetManager_fromJava(env, jassets);
    const char *asr_name = (*env)->GetStringUTFChars(env, jasr, NULL);
    const char *vad_name = (*env)->GetStringUTFChars(env, jvad, NULL);
    AAsset *asr = AAssetManager_open(am, asr_name, AASSET_MODE_BUFFER);
    AAsset *vad = AAssetManager_open(am, vad_name, AASSET_MODE_BUFFER);
    char err[512] = "";
    tinyasr_models *m = NULL;
    if (asr == NULL || vad == NULL) {
        snprintf(err, sizeof err, "asset missing: %s", asr == NULL ? asr_name : vad_name);
    } else {
        const void *asr_buf = AAsset_getBuffer(asr);
        const void *vad_buf = AAsset_getBuffer(vad);
        if (asr_buf == NULL || vad_buf == NULL) {
            snprintf(err, sizeof err, "could not map assets");
        } else {
            m = tinyasr_load((const uint8_t *)asr_buf, (size_t)AAsset_getLength(asr), (const uint8_t *)vad_buf,
                             (size_t)AAsset_getLength(vad), err, sizeof err);
        }
    }
    if (asr != NULL) AAsset_close(asr);
    if (vad != NULL) AAsset_close(vad);
    (*env)->ReleaseStringUTFChars(env, jasr, asr_name);
    (*env)->ReleaseStringUTFChars(env, jvad, vad_name);
    if (m == NULL) {
        throw_runtime(env, err[0] ? err : "tinyasr_load failed");
        return 0;
    }
    tinyasr_set_threads(m, threads > 0 ? (uint32_t)threads : 1);
    LOGI("loaded: tinyasr v%u, %u langs, chunk %u ms, %d threads", tinyasr_version(), tinyasr_lang_count(m),
         tinyasr_chunk_ms(m), (int)threads);
    return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_example_tg_1asr_TinyAsr_nativeFree(JNIEnv *env, jclass cls, jlong models) {
    (void)env;
    (void)cls;
    tinyasr_free((tinyasr_models *)(intptr_t)models);
}

// One live recognition in ONE language. "hi" = Hindi with inline English in Latin letters (code-mixed speech),
// "hi-Deva" = pure Devanagari. beam 0 = tinyasr's default (4) for the final passes; low_cpu 0.
// vad_on / vad_off: Silero VAD speech thresholds (tinyasr_session_set_vad, from scripts/patches/0001); the model's
// own are 0.5 / 0.35. A higher vad_off ends speech sooner after the last word, so sentences commit sooner.
// end_silence_ms: silence that ends a sentence (tinyasr_session_set_end_silence, scripts/patches/0002). hi-mr-ur.tzf
// has no end-of-turn head, so without this tinyasr waits a fixed 1.6 s.
JNIEXPORT jlong JNICALL
Java_com_example_tg_1asr_TinyAsr_nativeSessionNew(JNIEnv *env, jclass cls, jlong models, jstring jlang, jfloat vad_on,
                                                  jfloat vad_off, jint end_silence_ms) {
    (void)cls;
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    char err[512] = "";
    tinyasr_session *s = tinyasr_session_new((const tinyasr_models *)(intptr_t)models, lang, mono_clock, 0, 0, err,
                                             sizeof err);
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    if (s == NULL) {
        throw_runtime(env, err[0] ? err : "tinyasr_session_new failed");
        return 0;
    }
    if (!tinyasr_session_set_vad(s, vad_on, vad_off)) {
        LOGI("vad %.2f / %.2f rejected, keeping the model's", vad_on, vad_off);
    }
    if (!tinyasr_session_set_end_silence(s, end_silence_ms > 0 ? (uint32_t)end_silence_ms : 0)) {
        LOGI("end silence %d ms rejected, keeping 1600 ms", (int)end_silence_ms);
    }
    return (jlong)(intptr_t)s;
}

// Feeds n samples (16 kHz mono float, [-1, 1]). Returns the JSON event array (commit / partial / eou) as UTF-8 bytes.
JNIEXPORT jbyteArray JNICALL
Java_com_example_tg_1asr_TinyAsr_nativePush(JNIEnv *env, jclass cls, jlong session, jfloatArray jpcm, jint n) {
    (void)cls;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jpcm, NULL);
    if (pcm == NULL) return NULL;
    const char *json = tinyasr_session_push((tinyasr_session *)(intptr_t)session, pcm, (size_t)n);
    (*env)->ReleaseFloatArrayElements(env, jpcm, pcm, JNI_ABORT); // read only: nothing to copy back
    return to_bytes(env, json);
}

// Ends the recognition: commits the open sentence (full-context pass) and returns its events.
JNIEXPORT jbyteArray JNICALL
Java_com_example_tg_1asr_TinyAsr_nativeFinish(JNIEnv *env, jclass cls, jlong session) {
    (void)cls;
    return to_bytes(env, tinyasr_session_finish((tinyasr_session *)(intptr_t)session));
}

JNIEXPORT void JNICALL
Java_com_example_tg_1asr_TinyAsr_nativeSessionFree(JNIEnv *env, jclass cls, jlong session) {
    (void)env;
    (void)cls;
    tinyasr_session_free((tinyasr_session *)(intptr_t)session);
}
