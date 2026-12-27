/*
 * App-side SELinux-Enforcing Zero-Copy Display JNI (`ASurfaceControl` + triple-buffered `AHardwareBuffer`).
 * - Allocates 3x AHardwareBuffer inside unprivileged untrusted_app process.
 * - Listens on filesystem-path AF_UNIX socket (0600), accepts reverse-connect from aegis-presenter (uid=0).
 * - Sends handles via AHardwareBuffer_sendHandleToUnixSocket().
 * - Receives ONLY 8-byte FrameReady{buffer_idx, seq} (ZERO FDs from su domain!) and calls
 *   ASurfaceTransaction_setBuffer(tx, sc, ahb[idx], -1) -> zero AVC denials in Enforcing mode!
 */

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "aegis_display_proto.h"

#define DLOGI(...) __android_log_print(ANDROID_LOG_INFO, "AegisDisplayJNI", __VA_ARGS__)
#define DLOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AegisDisplayJNI", __VA_ARGS__)

typedef struct {
    JavaVM *jvm;
    jobject callback_ref;
    jmethodID on_gpu_status_mid;
    jmethodID on_frame_stats_mid;
    jmethodID on_error_mid;

    ANativeWindow *window;
    ASurfaceControl *surface_ctrl;
    AHardwareBuffer *buffers[AEGIS_SWAPCHAIN_MAX_BUFFERS];
    uint32_t width;
    uint32_t height;
    uint32_t buf_count;

    int server_fd;
    int client_fd;
    char sock_path[108];
    char token[AEGIS_DISPLAY_TOKEN_LEN + 1];

    pthread_t worker;
    pthread_mutex_t write_mtx;
    atomic_int running;
} AegisDisplaySession;

static int read_exact_fd(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        got += (size_t)n;
    }
    return 1;
}

static int write_exact_fd(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        sent += (size_t)n;
    }
    return 1;
}

static int ct_eq_64(const char *a, const char *b) {
    uint8_t d = 0;
    for (int i = 0; i < AEGIS_DISPLAY_TOKEN_LEN; i++) {
        d |= (uint8_t)(a[i] ^ b[i]);
    }
    return d == 0;
}

static int send_display_msg(AegisDisplaySession *s, uint32_t type, const void *payload, uint32_t len) {
    pthread_mutex_lock(&s->write_mtx);
    int fd = s->client_fd;
    if (fd < 0) {
        pthread_mutex_unlock(&s->write_mtx);
        return 0;
    }
    AegisDisplayHdr hdr = {type, len};
    int ok = write_exact_fd(fd, &hdr, sizeof(hdr));
    if (ok && len > 0 && payload != NULL) {
        ok = write_exact_fd(fd, payload, len);
    }
    pthread_mutex_unlock(&s->write_mtx);
    return ok;
}

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static void notify_error(JNIEnv *env, AegisDisplaySession *s, const char *msg) {
    if (!env || !s->callback_ref || !s->on_error_mid) return;
    jstring jmsg = (*env)->NewStringUTF(env, msg ? msg : "unknown error");
    if (jmsg) {
        (*env)->CallVoidMethod(env, s->callback_ref, s->on_error_mid, jmsg);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jmsg);
    }
}

static void *display_worker_thread(void *arg) {
    AegisDisplaySession *s = (AegisDisplaySession *)arg;
    JNIEnv *env = NULL;
    if ((*s->jvm)->AttachCurrentThread(s->jvm, &env, NULL) != JNI_OK) {
        env = NULL;
    }

    int cfd = accept4(s->server_fd, NULL, NULL, SOCK_CLOEXEC);
    if (cfd < 0) {
        if (atomic_load(&s->running)) {
            notify_error(env, s, "display accept4 failed");
        }
        goto done;
    }

    /* Enforce SO_PEERCRED uid == 0 (privileged aegis-presenter) */
    struct ucred cred;
    socklen_t clen = sizeof(cred);
    if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 || cred.uid != 0) {
        DLOGE("Rejected non-root display peer uid=%u", cred.uid);
        close(cfd);
        notify_error(env, s, "display peer SO_PEERCRED rejected");
        goto done;
    }

    /* Mutual 256-bit token authentication */
    char peer_tok[AEGIS_DISPLAY_TOKEN_LEN];
    if (!read_exact_fd(cfd, peer_tok, AEGIS_DISPLAY_TOKEN_LEN) ||
        !ct_eq_64(peer_tok, s->token) ||
        !write_exact_fd(cfd, s->token, AEGIS_DISPLAY_TOKEN_LEN)) {
        close(cfd);
        notify_error(env, s, "display token authentication failed");
        goto done;
    }

    pthread_mutex_lock(&s->write_mtx);
    s->client_fd = cfd;
    pthread_mutex_unlock(&s->write_mtx);

    /* Send SWAPCHAIN_INIT + 3x App-owned AHardwareBuffer handles via NDK API */
    AegisSwapchainInit init_msg = {s->width, s->height, s->buf_count};
    if (!send_display_msg(s, AEGIS_DMSG_SWAPCHAIN_INIT, &init_msg, sizeof(init_msg))) {
        notify_error(env, s, "failed sending SWAPCHAIN_INIT");
        goto done;
    }
    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (AHardwareBuffer_sendHandleToUnixSocket(s->buffers[i], cfd) != 0) {
            notify_error(env, s, "AHardwareBuffer_sendHandleToUnixSocket failed");
            goto done;
        }
    }
    DLOGI("Transferred %u App-owned AHardwareBuffers (%ux%u) to aegis-presenter", s->buf_count, s->width, s->height);

    uint64_t fps_window_start = now_ms();
    uint32_t fps_frames = 0;
    uint32_t total_frames = 0;

    while (atomic_load(&s->running)) {
        AegisDisplayHdr hdr;
        if (!read_exact_fd(cfd, &hdr, sizeof(hdr))) {
            break;
        }
        if (hdr.type == AEGIS_DMSG_GPU_STATUS && hdr.payload_len == sizeof(AegisGpuStatus)) {
            AegisGpuStatus st;
            if (!read_exact_fd(cfd, &st, sizeof(st))) break;
            st.gpu_name[sizeof(st.gpu_name) - 1] = '\0';
            DLOGI("Presenter GPU ready: track=%u dmabuf=%u gpu=%s", st.track_id, st.has_dmabuf_ext, st.gpu_name);
            if (env && s->callback_ref && s->on_gpu_status_mid) {
                jstring jgpu = (*env)->NewStringUTF(env, st.gpu_name);
                if (jgpu) {
                    (*env)->CallVoidMethod(env, s->callback_ref, s->on_gpu_status_mid,
                                           (jint)st.track_id, (jboolean)(st.has_dmabuf_ext != 0), jgpu);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    (*env)->DeleteLocalRef(env, jgpu);
                }
            }
        } else if (hdr.type == AEGIS_DMSG_FRAME_READY && hdr.payload_len == sizeof(AegisFrameToken)) {
            AegisFrameToken tok;
            if (!read_exact_fd(cfd, &tok, sizeof(tok))) break;
            if (tok.buffer_idx < s->buf_count && s->surface_ctrl) {
                /* ZERO-COPY HWC PRESENTATION: App owns buffers[idx], acquireFenceFd = -1! */
                ASurfaceTransaction *tx = ASurfaceTransaction_create();
                if (tx) {
                    ASurfaceTransaction_setVisibility(tx, s->surface_ctrl, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
                    ASurfaceTransaction_setBuffer(tx, s->surface_ctrl, s->buffers[tok.buffer_idx], -1);
                    ASurfaceTransaction_apply(tx);
                    ASurfaceTransaction_delete(tx);
                }
                send_display_msg(s, AEGIS_DMSG_FRAME_CONSUMED, &tok, sizeof(tok));
                fps_frames++;
                total_frames++;
                uint64_t tnow = now_ms();
                if (tnow - fps_window_start >= 1000 || total_frames == 1) {
                    uint64_t dt = (tnow > fps_window_start) ? (tnow - fps_window_start) : 1000;
                    int fps = (total_frames == 1) ? 60 : (int)((fps_frames * 1000ULL) / dt);
                    fps_frames = 0;
                    fps_window_start = tnow;
                    if (env && s->callback_ref && s->on_frame_stats_mid) {
                        (*env)->CallVoidMethod(env, s->callback_ref, s->on_frame_stats_mid,
                                               (jint)fps, (jint)total_frames);
                        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    }
                }
            }
        } else {
            uint8_t discard[256];
            uint32_t rem = hdr.payload_len;
            while (rem > 0) {
                uint32_t chunk = rem > sizeof(discard) ? sizeof(discard) : rem;
                if (!read_exact_fd(cfd, discard, chunk)) goto done;
                rem -= chunk;
            }
        }
    }

done:
    pthread_mutex_lock(&s->write_mtx);
    if (s->client_fd >= 0) {
        close(s->client_fd);
        s->client_fd = -1;
    }
    pthread_mutex_unlock(&s->write_mtx);

    if (env) {
        (*s->jvm)->DetachCurrentThread(s->jvm);
    }
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_com_aegisbox_app_core_NativeDisplayBridge_nativeCreateSession(
        JNIEnv *env, jclass clazz, jobject jsurface, jstring jsockPath, jstring jtoken,
        jint width, jint height, jobject jcallback) {
    (void)clazz;
    if (!jsurface || !jsockPath || !jtoken || width <= 0 || height <= 0) return 0;

    AegisDisplaySession *s = (AegisDisplaySession *)calloc(1, sizeof(AegisDisplaySession));
    if (!s) return 0;
    s->server_fd = -1;
    s->client_fd = -1;
    s->width = (uint32_t)width;
    s->height = (uint32_t)height;
    s->buf_count = AEGIS_SWAPCHAIN_MAX_BUFFERS;
    pthread_mutex_init(&s->write_mtx, NULL);
    atomic_init(&s->running, 1);
    (*env)->GetJavaVM(env, &s->jvm);

    const char *sock_c = (*env)->GetStringUTFChars(env, jsockPath, NULL);
    const char *tok_c = (*env)->GetStringUTFChars(env, jtoken, NULL);
    if (!sock_c || !tok_c || strlen(tok_c) != AEGIS_DISPLAY_TOKEN_LEN || strlen(sock_c) >= sizeof(s->sock_path)) {
        if (sock_c) (*env)->ReleaseStringUTFChars(env, jsockPath, sock_c);
        if (tok_c) (*env)->ReleaseStringUTFChars(env, jtoken, tok_c);
        free(s);
        return 0;
    }
    strncpy(s->sock_path, sock_c, sizeof(s->sock_path) - 1);
    memcpy(s->token, tok_c, AEGIS_DISPLAY_TOKEN_LEN);
    (*env)->ReleaseStringUTFChars(env, jsockPath, sock_c);
    (*env)->ReleaseStringUTFChars(env, jtoken, tok_c);

    if (jcallback) {
        s->callback_ref = (*env)->NewGlobalRef(env, jcallback);
        jclass cb_cls = (*env)->GetObjectClass(env, jcallback);
        if (cb_cls) {
            s->on_gpu_status_mid = (*env)->GetMethodID(env, cb_cls, "onGpuStatus", "(IZLjava/lang/String;)V");
            s->on_frame_stats_mid = (*env)->GetMethodID(env, cb_cls, "onFrameStats", "(II)V");
            s->on_error_mid = (*env)->GetMethodID(env, cb_cls, "onError", "(Ljava/lang/String;)V");
            (*env)->DeleteLocalRef(env, cb_cls);
        }
    }

    /* 1. Acquire ANativeWindow & child ASurfaceControl from SurfaceView */
    s->window = ANativeWindow_fromSurface(env, jsurface);
    if (!s->window) {
        DLOGE("ANativeWindow_fromSurface failed");
        goto fail;
    }
    s->surface_ctrl = ASurfaceControl_createFromWindow(s->window, "AegisDesktop");
    if (!s->surface_ctrl) {
        DLOGE("ASurfaceControl_createFromWindow failed");
        goto fail;
    }

    /* 2. Pre-allocate triple-buffered AHardwareBuffer swapchain inside App process */
    AHardwareBuffer_Desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.width = s->width;
    desc.height = s->height;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                 AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                 AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;

    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (AHardwareBuffer_allocate(&desc, &s->buffers[i]) != 0 || !s->buffers[i]) {
            /* Retry without CPU_WRITE_OFTEN if GPU-only allocator requires it */
            desc.usage = AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                         AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                         AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
            if (AHardwareBuffer_allocate(&desc, &s->buffers[i]) != 0 || !s->buffers[i]) {
                DLOGE("AHardwareBuffer_allocate(%u) failed", i);
                goto fail;
            }
        }
    }

    /* 3. Bind & listen on filesystem-path AF_UNIX display.sock (0600) */
    s->server_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s->server_fd < 0) goto fail;
    unlink(s->sock_path);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, s->sock_path, sizeof(addr.sun_path) - 1);
    if (bind(s->server_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        DLOGE("bind(%s) failed: %s", s->sock_path, strerror(errno));
        goto fail;
    }
    chmod(s->sock_path, 0600);
    if (listen(s->server_fd, 4) != 0) goto fail;

    if (pthread_create(&s->worker, NULL, display_worker_thread, s) != 0) {
        goto fail;
    }
    return (jlong)(intptr_t)s;

fail:
    if (s->server_fd >= 0) close(s->server_fd);
    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (s->buffers[i]) AHardwareBuffer_release(s->buffers[i]);
    }
    if (s->surface_ctrl) ASurfaceControl_release(s->surface_ctrl);
    if (s->window) ANativeWindow_release(s->window);
    if (s->callback_ref) (*env)->DeleteGlobalRef(env, s->callback_ref);
    pthread_mutex_destroy(&s->write_mtx);
    free(s);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeDisplayBridge_nativeSendPointerMove(
        JNIEnv *env, jclass clazz, jlong handle, jint x, jint y) {
    (void)env;
    (void)clazz;
    AegisDisplaySession *s = (AegisDisplaySession *)(intptr_t)handle;
    if (!s) return;
    AegisPointerMove mv = {(int32_t)x, (int32_t)y};
    send_display_msg(s, AEGIS_DMSG_POINTER_MOVE, &mv, sizeof(mv));
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeDisplayBridge_nativeSendPointerButton(
        JNIEnv *env, jclass clazz, jlong handle, jint button, jboolean pressed) {
    (void)env;
    (void)clazz;
    AegisDisplaySession *s = (AegisDisplaySession *)(intptr_t)handle;
    if (!s) return;
    AegisPointerButton btn = {(uint32_t)button, pressed ? 1u : 0u};
    send_display_msg(s, AEGIS_DMSG_POINTER_BUTTON, &btn, sizeof(btn));
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeDisplayBridge_nativeSendKeyEvent(
        JNIEnv *env, jclass clazz, jlong handle, jint code, jboolean pressed, jboolean isKeysym) {
    (void)env;
    (void)clazz;
    AegisDisplaySession *s = (AegisDisplaySession *)(intptr_t)handle;
    if (!s) return;
    AegisKeyEvent kev = {(uint32_t)code, pressed ? 1u : 0u, isKeysym ? 1u : 0u};
    send_display_msg(s, AEGIS_DMSG_KEY_EVENT, &kev, sizeof(kev));
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeDisplayBridge_nativeDestroySession(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    AegisDisplaySession *s = (AegisDisplaySession *)(intptr_t)handle;
    if (!s) return;

    atomic_store(&s->running, 0);
    send_display_msg(s, AEGIS_DMSG_SHUTDOWN, NULL, 0);

    if (s->server_fd >= 0) {
        shutdown(s->server_fd, SHUT_RDWR);
        close(s->server_fd);
        s->server_fd = -1;
    }
    pthread_mutex_lock(&s->write_mtx);
    if (s->client_fd >= 0) {
        shutdown(s->client_fd, SHUT_RDWR);
    }
    pthread_mutex_unlock(&s->write_mtx);

    pthread_join(s->worker, NULL);
    unlink(s->sock_path);

    if (s->surface_ctrl) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        if (tx) {
            ASurfaceTransaction_reparent(tx, s->surface_ctrl, NULL);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
        }
        ASurfaceControl_release(s->surface_ctrl);
    }
    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (s->buffers[i]) AHardwareBuffer_release(s->buffers[i]);
    }
    if (s->window) ANativeWindow_release(s->window);
    if (s->callback_ref) (*env)->DeleteGlobalRef(env, s->callback_ref);
    pthread_mutex_destroy(&s->write_mtx);
    free(s);
}
