/*
 * Clipboard JNI bridge and remote Linux -> Android clipboard callback dispatcher for libaegis_ipc.
 * - Uses GetByteArrayRegion / NewByteArray + SetByteArrayRegion (zero managed heap pinning,
 *   never calls NewStringUTF on arbitrary UTF-8 bytes so 4-byte emoji never trip ART CheckJNI).
 * - Explicitly scrubs all transient native clipboard buffers with a volatile loop before free().
 */

#include <android/log.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "aegis_display_session.h"

#define CLOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AegisDisplayJNI", __VA_ARGS__)

void aegis_scrub_memory(void *ptr, size_t len) {
    if (!ptr || len == 0) return;
    volatile uint8_t *vp = (volatile uint8_t *)ptr;
    for (size_t i = 0; i < len; i++) {
        vp[i] = 0;
    }
}

void aegis_display_dispatch_remote_clipboard(
        AegisDisplaySession *s, JNIEnv *env, const uint8_t *payload, uint32_t len) {
    if (!s || !env || !payload || len == 0 || len > AEGIS_CLIPBOARD_MAX_BYTES) {
        return;
    }
    if (!s->callback_ref || !s->on_remote_clipboard_mid) {
        return;
    }

    jbyteArray jarr = (*env)->NewByteArray(env, (jsize)len);
    if (!jarr || (*env)->ExceptionCheck(env)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (jarr) (*env)->DeleteLocalRef(env, jarr);
        return;
    }

    (*env)->SetByteArrayRegion(env, jarr, 0, (jsize)len, (const jbyte *)payload);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jarr);
        return;
    }

    (*env)->CallVoidMethod(env, s->callback_ref, s->on_remote_clipboard_mid, jarr);
    if ((*env)->ExceptionCheck(env)) {
        CLOGE("onRemoteClipboardChanged callback threw an exception");
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, jarr);
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSetClipboard(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray utf8_bytes) {
    (void)clazz;
    if (!env || handle == 0 || !utf8_bytes) return JNI_FALSE;

    jsize len = (*env)->GetArrayLength(env, utf8_bytes);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return JNI_FALSE;
    }
    if (len < 0 || (uint32_t)len > AEGIS_CLIPBOARD_MAX_BYTES) {
        return JNI_FALSE;
    }

    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return JNI_FALSE;

    if (len == 0) {
        int ok = aegis_send_display_msg(s, AEGIS_DMSG_SET_CLIPBOARD, NULL, 0);
        aegis_release_display_session(slot);
        return ok ? JNI_TRUE : JNI_FALSE;
    }

    uint8_t *copy = (uint8_t *)malloc((size_t)len);
    if (!copy) {
        aegis_release_display_session(slot);
        return JNI_FALSE;
    }

    (*env)->GetByteArrayRegion(env, utf8_bytes, 0, len, (jbyte *)copy);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        aegis_scrub_memory(copy, (size_t)len);
        free(copy);
        aegis_release_display_session(slot);
        return JNI_FALSE;
    }

    int ok = aegis_send_display_msg(s, AEGIS_DMSG_SET_CLIPBOARD, copy, (uint32_t)len);
    aegis_scrub_memory(copy, (size_t)len);
    free(copy);
    aegis_release_display_session(slot);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSetClipboardSyncEnabled(
        JNIEnv *env, jclass clazz, jlong handle, jboolean enabled) {
    (void)env;
    (void)clazz;
    if (handle == 0) return JNI_FALSE;

    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return JNI_FALSE;

    uint8_t flag = (enabled != JNI_FALSE) ? 1u : 0u;
    int ok = aegis_send_display_msg(s, AEGIS_DMSG_SET_CLIPBOARD_SYNC, &flag, 1u);
    aegis_release_display_session(slot);
    return ok ? JNI_TRUE : JNI_FALSE;
}
