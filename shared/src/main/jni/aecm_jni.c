/*
 * WebRTC AECM (Acoustic Echo Cancellation, Mobile edition) JNI wrapper.
 *
 * 64-bit safe: AECM instance handles are passed across JNI as jlong, which
 * holds a full native pointer on all supported ABIs (armeabi-v7a, arm64-v8a,
 * x86_64). The old example wrapper that returned jint handles is NOT used.
 *
 * Java/Kotlin side: companion object of
 *     com.shilapi.xcertplay.media.WebRtcAecm
 * declares the six native* methods bound below (as @JvmStatic external fun),
 * which is why all symbols use the plain outer-class JNI name form.
 *
 * The wrapped C API is the BSD-licensed WebRTC AECM code vendored under
 * jni/aecm/ (see jni/aecm/LISENCE).
 */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "echo_control_mobile.h"

/* Convert the opaque jlong handle back to the native AECM instance pointer. */
#define AECM_INSTANCE(handle) ((void *)(intptr_t)(handle))

/* The AECM C API takes int16_t sample counts / delays. */
#define AECM_MAX_INT16 32767

JNIEXPORT jlong JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeCreate(JNIEnv *env,
                                                         jclass clazz) {
    void *instance = NULL;
    (void)env;
    (void)clazz;
    if (WebRtcAecm_Create(&instance) != 0 || instance == NULL) {
        return 0;
    }
    return (jlong)(intptr_t)instance;
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeInit(JNIEnv *env,
                                                       jclass clazz,
                                                       jlong handle,
                                                       jint sampleRate) {
    void *instance = AECM_INSTANCE(handle);
    (void)env;
    (void)clazz;
    if (instance == NULL || sampleRate <= 0) {
        return -1;
    }
    return (jint)WebRtcAecm_Init(instance, (int32_t)sampleRate);
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeSetConfig(JNIEnv *env,
                                                            jclass clazz,
                                                            jlong handle,
                                                            jint echoMode,
                                                            jint cngMode) {
    void *instance = AECM_INSTANCE(handle);
    AecmConfig config;
    (void)env;
    (void)clazz;
    if (instance == NULL) {
        return -1;
    }
    /* Negative echoMode means "keep the WebRTC default configuration". */
    if (echoMode < 0) {
        return 0;
    }
    config.echoMode = (int16_t)echoMode;
    config.cngMode = (int16_t)cngMode;
    return (jint)WebRtcAecm_set_config(instance, config);
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeBufferFarend(
        JNIEnv *env,
        jclass clazz,
        jlong handle,
        jshortArray farend,
        jint samples) {
    void *instance = AECM_INSTANCE(handle);
    jshort *farendElements = NULL;
    jint result = -1;
    (void)clazz;
    if (instance == NULL || farend == NULL || samples <= 0 ||
        samples > AECM_MAX_INT16) {
        return -1;
    }
    if ((*env)->GetArrayLength(env, farend) < samples) {
        return -1;
    }
    farendElements = (*env)->GetShortArrayElements(env, farend, NULL);
    if (farendElements == NULL) {
        return -1; /* OutOfMemoryError already pending. */
    }
    result = (jint)WebRtcAecm_BufferFarend(instance, farendElements,
                                           (int16_t)samples);
    /* Input only: no copy back needed. */
    (*env)->ReleaseShortArrayElements(env, farend, farendElements, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeProcess(JNIEnv *env,
                                                          jclass clazz,
                                                          jlong handle,
                                                          jshortArray near,
                                                          jshortArray out,
                                                          jint samples,
                                                          jint delayMs) {
    void *instance = AECM_INSTANCE(handle);
    jshort *nearElements = NULL;
    jshort *outElements = NULL;
    jint result = -1;
    (void)clazz;
    if (instance == NULL || near == NULL || out == NULL || samples <= 0 ||
        samples > AECM_MAX_INT16) {
        return -1;
    }
    if ((*env)->GetArrayLength(env, near) < samples ||
        (*env)->GetArrayLength(env, out) < samples) {
        return -1;
    }
    if (delayMs < -32768) {
        delayMs = -32768;
    } else if (delayMs > AECM_MAX_INT16) {
        delayMs = AECM_MAX_INT16;
    }

    nearElements = (*env)->GetShortArrayElements(env, near, NULL);
    if (nearElements == NULL) {
        return -1; /* OutOfMemoryError already pending. */
    }
    outElements = (*env)->GetShortArrayElements(env, out, NULL);
    if (outElements == NULL) {
        (*env)->ReleaseShortArrayElements(env, near, nearElements, JNI_ABORT);
        return -1; /* OutOfMemoryError already pending. */
    }

    /* nearendClean == NULL: no separate clean (noise-reduced) signal. */
    result = (jint)WebRtcAecm_Process(instance, nearElements, NULL, outElements,
                                      (int16_t)samples, (int16_t)delayMs);

    /* Processed output must be copied back to the Java array (mode 0). */
    (*env)->ReleaseShortArrayElements(env, out, outElements, 0);
    /* Input only: discard any local changes. */
    (*env)->ReleaseShortArrayElements(env, near, nearElements, JNI_ABORT);
    return result;
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_media_WebRtcAecm_nativeFree(JNIEnv *env,
                                                       jclass clazz,
                                                       jlong handle) {
    void *instance = AECM_INSTANCE(handle);
    (void)env;
    (void)clazz;
    if (instance != NULL) {
        (void)WebRtcAecm_Free(instance);
    }
    /* The handle is invalid after this call; the caller must drop it. */
}
