/*
 * App-side SELinux-Enforcing Zero-Copy Display JNI (`ASurfaceControl` + triple-buffered `AHardwareBuffer`).
 * - Global mutex + refcounted handle table eliminates cross-thread raw-pointer UAF.
 * - Allocates 3x AHardwareBuffer inside unprivileged untrusted_app process (GPU-only by default to
 *   preserve Adreno UBWC / Mali AFBC, with optional CPU_WRITE_OFTEN fallback mode).
 * - Applies HWC transforms cleanly via API 31+ ASurfaceTransaction_setCrop/setScale/setPosition.
 * - Implements true triple-buffer backpressure via ASurfaceTransaction_setOnComplete() + previousReleaseFenceFd.
 * - Reports real measured FPS and immediately notifies Kotlin when aegis-presenter disconnects unexpectedly.
 */

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/rect.h>
#include <android/surface_control.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <poll.h>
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

#include "aegis_display_session.h"

#define DLOGI(...) __android_log_print(ANDROID_LOG_INFO, "AegisDisplayJNI", __VA_ARGS__)
#define DLOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AegisDisplayJNI", __VA_ARGS__)

#define MAX_DISP_SESSIONS 16

typedef struct {
    uint64_t id;
    AegisDisplaySession *session;
    jmethodID on_cursor_pos_mid;
    jmethodID on_evdev_released_mid;
    int refcount;
    int closing;
} DisplayHandleSlot;

static pthread_mutex_t g_disp_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_disp_umask_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_disp_cond = PTHREAD_COND_INITIALIZER;
static DisplayHandleSlot g_disp_slots[MAX_DISP_SESSIONS];
static uint64_t g_next_disp_id = 1;

static uint64_t register_display_session(AegisDisplaySession *s,
                                         jmethodID on_cursor_pos_mid,
                                         jmethodID on_evdev_released_mid) {
    pthread_mutex_lock(&g_disp_mtx);
    for (int i = 0; i < MAX_DISP_SESSIONS; i++) {
        if (g_disp_slots[i].session == NULL) {
            uint64_t id = g_next_disp_id++;
            if (id == 0) id = g_next_disp_id++;
            s->handle_id = id;
            g_disp_slots[i].id = id;
            g_disp_slots[i].session = s;
            g_disp_slots[i].on_cursor_pos_mid = on_cursor_pos_mid;
            g_disp_slots[i].on_evdev_released_mid = on_evdev_released_mid;
            g_disp_slots[i].refcount = 0;
            g_disp_slots[i].closing = 0;
            pthread_mutex_unlock(&g_disp_mtx);
            return id;
        }
    }
    pthread_mutex_unlock(&g_disp_mtx);
    return 0;
}

AegisDisplaySession *aegis_acquire_display_session(uint64_t handle_id, int *out_slot) {
    if (handle_id == 0) return NULL;
    pthread_mutex_lock(&g_disp_mtx);
    for (int i = 0; i < MAX_DISP_SESSIONS; i++) {
        if (g_disp_slots[i].session != NULL && g_disp_slots[i].id == handle_id && !g_disp_slots[i].closing) {
            g_disp_slots[i].refcount++;
            if (out_slot) *out_slot = i;
            AegisDisplaySession *s = g_disp_slots[i].session;
            pthread_mutex_unlock(&g_disp_mtx);
            return s;
        }
    }
    pthread_mutex_unlock(&g_disp_mtx);
    return NULL;
}

void aegis_release_display_session(int slot_idx) {
    if (slot_idx < 0 || slot_idx >= MAX_DISP_SESSIONS) return;
    pthread_mutex_lock(&g_disp_mtx);
    if (g_disp_slots[slot_idx].refcount > 0) {
        g_disp_slots[slot_idx].refcount--;
        if (g_disp_slots[slot_idx].refcount == 0 && g_disp_slots[slot_idx].closing) {
            pthread_cond_broadcast(&g_disp_cond);
        }
    }
    pthread_mutex_unlock(&g_disp_mtx);
}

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

int aegis_send_display_msg(AegisDisplaySession *s, uint32_t type, const void *payload, uint32_t len) {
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

static jstring new_safe_ascii_jstring(JNIEnv *env, const char *raw) {
    char safe[128];
    const char *src = raw ? raw : "";
    size_t i = 0;
    for (; i < sizeof(safe) - 1 && src[i] != '\0'; i++) {
        unsigned char c = (unsigned char)src[i];
        safe[i] = (c >= 0x20 && c <= 0x7E) ? (char)c : '?';
    }
    safe[i] = '\0';
    jstring js = (*env)->NewStringUTF(env, safe);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return js;
}

static jmethodID lookup_cb_method(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    jmethodID mid = (*env)->GetMethodID(env, cls, name, sig);
    if ((*env)->ExceptionCheck(env)) {
        DLOGE("DisplaySessionCallback lookup failed for %s%s", name, sig);
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return mid;
}

static void notify_error(JNIEnv *env, AegisDisplaySession *s, const char *msg) {
    if (!env || !s->callback_ref || !s->on_error_mid) return;
    jstring jmsg = new_safe_ascii_jstring(env, msg ? msg : "unknown error");
    if (jmsg) {
        (*env)->CallVoidMethod(env, s->callback_ref, s->on_error_mid, jmsg);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, jmsg);
    }
}

static void apply_viewport_to_tx(ASurfaceTransaction *tx, AegisDisplaySession *s) {
    if (!tx || !s || !s->surface_ctrl) return;
    ARect crop;
    float sx;
    float sy;
    int32_t px;
    int32_t py;

    pthread_mutex_lock(&s->viewport_mtx);
    if (s->vp_has_custom) {
        crop.left = s->vp_crop_l;
        crop.top = s->vp_crop_t;
        crop.right = s->vp_crop_r;
        crop.bottom = s->vp_crop_b;
        sx = s->vp_scale_x;
        sy = s->vp_scale_y;
        px = s->vp_pos_x;
        py = s->vp_pos_y;
    } else {
        uint32_t vw = atomic_load(&s->view_width);
        uint32_t vh = atomic_load(&s->view_height);
        if (vw == 0 || vh == 0) {
            vw = s->width;
            vh = s->height;
        }
        crop.left = 0;
        crop.top = 0;
        crop.right = (int32_t)s->width;
        crop.bottom = (int32_t)s->height;
        sx = (s->width > 0) ? ((float)vw / (float)s->width) : 1.0f;
        sy = (s->height > 0) ? ((float)vh / (float)s->height) : 1.0f;
        px = 0;
        py = 0;
    }
    pthread_mutex_unlock(&s->viewport_mtx);

    if (crop.right <= crop.left || crop.bottom <= crop.top) {
        crop.left = 0;
        crop.top = 0;
        crop.right = (int32_t)s->width;
        crop.bottom = (int32_t)s->height;
    }
    if (!isfinite(sx) || sx <= 0.0f) sx = 1.0f;
    if (!isfinite(sy) || sy <= 0.0f) sy = 1.0f;

    ASurfaceTransaction_setCrop(tx, s->surface_ctrl, &crop);
    ASurfaceTransaction_setScale(tx, s->surface_ctrl, sx, sy);
    ASurfaceTransaction_setPosition(tx, s->surface_ctrl, px, py);
}

typedef struct {
    uint64_t handle_id;
    int32_t prev_buf_idx;
    uint32_t seq;
} TxCompleteCtx;

static void on_tx_complete(void *context, ASurfaceTransactionStats *stats) {
    TxCompleteCtx *ctx = (TxCompleteCtx *)context;
    if (!ctx) return;
    int slot_idx = -1;
    AegisDisplaySession *s = aegis_acquire_display_session(ctx->handle_id, &slot_idx);
    if (s) {
        if (ctx->prev_buf_idx >= 0 && s->surface_ctrl && stats) {
            int rel_fd = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, s->surface_ctrl);
            if (rel_fd >= 0) {
                struct pollfd pfd = {rel_fd, POLLIN, 0};
                (void)poll(&pfd, 1, 50);
                close(rel_fd);
            }
            AegisFrameToken tok = {(uint32_t)ctx->prev_buf_idx, ctx->seq};
            aegis_send_display_msg(s, AEGIS_DMSG_FRAME_CONSUMED, &tok, sizeof(tok));
        }
        aegis_release_display_session(slot_idx);
    }
    free(ctx);
}

static void *display_worker_thread(void *arg) {
    AegisDisplaySession *s = (AegisDisplaySession *)arg;
    JNIEnv *env = NULL;
    if ((*s->jvm)->AttachCurrentThread(s->jvm, &env, NULL) != JNI_OK) {
        env = NULL;
    }

    jmethodID on_cursor_pos_mid = NULL;
    jmethodID on_evdev_released_mid = NULL;
    pthread_mutex_lock(&g_disp_mtx);
    for (int i = 0; i < MAX_DISP_SESSIONS; i++) {
        if (g_disp_slots[i].session == s && g_disp_slots[i].id == s->handle_id) {
            on_cursor_pos_mid = g_disp_slots[i].on_cursor_pos_mid;
            on_evdev_released_mid = g_disp_slots[i].on_evdev_released_mid;
            break;
        }
    }
    pthread_mutex_unlock(&g_disp_mtx);

    int unexpected_disconnect = 0;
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
    if (!aegis_send_display_msg(s, AEGIS_DMSG_SWAPCHAIN_INIT, &init_msg, sizeof(init_msg))) {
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
            if (atomic_load(&s->running)) {
                unexpected_disconnect = 1;
            }
            break;
        }
        if (hdr.type == AEGIS_DMSG_GPU_STATUS && hdr.payload_len == sizeof(AegisGpuStatus)) {
            AegisGpuStatus st;
            if (!read_exact_fd(cfd, &st, sizeof(st))) {
                if (atomic_load(&s->running)) unexpected_disconnect = 1;
                break;
            }
            st.gpu_name[sizeof(st.gpu_name) - 1] = '\0';
            DLOGI("Presenter GPU ready: track=%u dmabuf=%u gpu=%s", st.track_id, st.has_dmabuf_ext, st.gpu_name);
            if (env && s->callback_ref && s->on_gpu_status_mid) {
                jstring jgpu = new_safe_ascii_jstring(env, st.gpu_name);
                if (jgpu) {
                    (*env)->CallVoidMethod(env, s->callback_ref, s->on_gpu_status_mid,
                                           (jint)st.track_id, (jboolean)(st.has_dmabuf_ext != 0), jgpu);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    (*env)->DeleteLocalRef(env, jgpu);
                }
            }
        } else if (hdr.type == AEGIS_DMSG_FRAME_READY && hdr.payload_len == sizeof(AegisFrameToken)) {
            AegisFrameToken tok;
            if (!read_exact_fd(cfd, &tok, sizeof(tok))) {
                if (atomic_load(&s->running)) unexpected_disconnect = 1;
                break;
            }
            if (tok.buffer_idx < s->buf_count && s->surface_ctrl) {
                int32_t prev_idx = s->presented_buf_idx;
                s->presented_buf_idx = (int32_t)tok.buffer_idx;

                /* ZERO-COPY HWC PRESENTATION: App owns buffers[idx], acquireFenceFd = -1!
                 * API 31+ setCrop/setScale/setPosition applies exact HWC viewport transform atomically.
                 * ASurfaceTransaction_setOnComplete releases previous buffer ONLY after HWC finishes scanning it out! */
                ASurfaceTransaction *tx = ASurfaceTransaction_create();
                if (tx) {
                    ASurfaceTransaction_setVisibility(tx, s->surface_ctrl, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
                    ASurfaceTransaction_setBufferTransparency(tx, s->surface_ctrl, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
                    ASurfaceTransaction_setBuffer(tx, s->surface_ctrl, s->buffers[tok.buffer_idx], -1);
                    apply_viewport_to_tx(tx, s);
                    if (prev_idx >= 0) {
                        TxCompleteCtx *cctx = (TxCompleteCtx *)malloc(sizeof(TxCompleteCtx));
                        if (cctx) {
                            cctx->handle_id = s->handle_id;
                            cctx->prev_buf_idx = prev_idx;
                            cctx->seq = tok.seq;
                            ASurfaceTransaction_setOnComplete(tx, cctx, on_tx_complete);
                        }
                    }
                    ASurfaceTransaction_apply(tx);
                    ASurfaceTransaction_delete(tx);
                }

                fps_frames++;
                total_frames++;
                uint64_t tnow = now_ms();
                uint64_t dt = (tnow > fps_window_start) ? (tnow - fps_window_start) : 0;
                if (dt >= 1000 || (total_frames == 1 && dt >= 1)) {
                    int fps = (dt >= 250) ? (int)((fps_frames * 1000ULL) / dt) : 1;
                    if (dt >= 1000) {
                        fps_frames = 0;
                        fps_window_start = tnow;
                    }
                    if (env && s->callback_ref && s->on_frame_stats_mid) {
                        (*env)->CallVoidMethod(env, s->callback_ref, s->on_frame_stats_mid,
                                               (jint)fps, (jint)total_frames);
                        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                    }
                }
            }
        } else if (hdr.type == AEGIS_DMSG_CLIPBOARD_CHANGED &&
                   hdr.payload_len >= 1u && hdr.payload_len <= AEGIS_CLIPBOARD_MAX_BYTES) {
            uint8_t *cbuf = (uint8_t *)malloc(hdr.payload_len);
            if (!cbuf) {
                uint8_t discard[256];
                uint32_t rem = hdr.payload_len;
                while (rem > 0) {
                    uint32_t chunk = rem > sizeof(discard) ? sizeof(discard) : rem;
                    if (!read_exact_fd(cfd, discard, chunk)) {
                        aegis_scrub_memory(discard, sizeof(discard));
                        if (atomic_load(&s->running)) unexpected_disconnect = 1;
                        goto done;
                    }
                    rem -= chunk;
                }
                aegis_scrub_memory(discard, sizeof(discard));
            } else {
                if (!read_exact_fd(cfd, cbuf, hdr.payload_len)) {
                    aegis_scrub_memory(cbuf, hdr.payload_len);
                    free(cbuf);
                    if (atomic_load(&s->running)) unexpected_disconnect = 1;
                    break;
                }
                aegis_display_dispatch_remote_clipboard(s, env, cbuf, hdr.payload_len);
                aegis_scrub_memory(cbuf, hdr.payload_len);
                free(cbuf);
            }
        } else if (hdr.type == AEGIS_DMSG_CURSOR_POS && hdr.payload_len == sizeof(AegisPointerMove)) {
            AegisPointerMove mv;
            if (!read_exact_fd(cfd, &mv, sizeof(mv))) {
                if (atomic_load(&s->running)) unexpected_disconnect = 1;
                break;
            }
            if (env && s->callback_ref && on_cursor_pos_mid) {
                (*env)->CallVoidMethod(env, s->callback_ref, on_cursor_pos_mid, (jint)mv.x, (jint)mv.y);
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            }
        } else if (hdr.type == AEGIS_DMSG_EVDEV_RELEASED && hdr.payload_len == sizeof(AegisEvdevReleased)) {
            AegisEvdevReleased rel;
            if (!read_exact_fd(cfd, &rel, sizeof(rel))) {
                if (atomic_load(&s->running)) unexpected_disconnect = 1;
                break;
            }
            if (env && s->callback_ref && on_evdev_released_mid) {
                (*env)->CallVoidMethod(env, s->callback_ref, on_evdev_released_mid, (jint)rel.reason);
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            }
        } else {
            uint8_t discard[256];
            uint32_t rem = hdr.payload_len;
            while (rem > 0) {
                uint32_t chunk = rem > sizeof(discard) ? sizeof(discard) : rem;
                if (!read_exact_fd(cfd, discard, chunk)) {
                    if (atomic_load(&s->running)) unexpected_disconnect = 1;
                    goto done;
                }
                rem -= chunk;
            }
        }
    }

done:
    if (unexpected_disconnect) {
        if (env && s->callback_ref && s->on_frame_stats_mid) {
            (*env)->CallVoidMethod(env, s->callback_ref, s->on_frame_stats_mid, (jint)0, (jint)0);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        }
        notify_error(env, s, "PRESENTER_DISCONNECTED");
    }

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
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeCreateSession(
        JNIEnv *env, jclass clazz, jobject jsurface, jstring jsockPath, jstring jtoken,
        jint width, jint height, jint viewWidth, jint viewHeight, jboolean allowCpuFallback,
        jobject jcallback) {
    (void)clazz;
    if (!jsurface || !jsockPath || !jtoken || width <= 0 || height <= 0) return 0;

    AegisDisplaySession *s = (AegisDisplaySession *)calloc(1, sizeof(AegisDisplaySession));
    if (!s) return 0;
    s->server_fd = -1;
    s->client_fd = -1;
    s->presented_buf_idx = -1;
    s->width = (uint32_t)width;
    s->height = (uint32_t)height;
    s->buf_count = AEGIS_SWAPCHAIN_MAX_BUFFERS;
    s->vp_crop_r = (int32_t)width;
    s->vp_crop_b = (int32_t)height;
    s->vp_scale_x = 1.0f;
    s->vp_scale_y = 1.0f;
    pthread_mutex_init(&s->write_mtx, NULL);
    pthread_mutex_init(&s->viewport_mtx, NULL);
    atomic_init(&s->running, 1);
    (*env)->GetJavaVM(env, &s->jvm);

    const char *sock_c = (*env)->GetStringUTFChars(env, jsockPath, NULL);
    if (!sock_c) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        pthread_mutex_destroy(&s->viewport_mtx);
        pthread_mutex_destroy(&s->write_mtx);
        free(s);
        return 0;
    }
    const char *tok_c = (*env)->GetStringUTFChars(env, jtoken, NULL);
    if (!tok_c || strlen(tok_c) != AEGIS_DISPLAY_TOKEN_LEN || strlen(sock_c) >= sizeof(s->sock_path)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->ReleaseStringUTFChars(env, jsockPath, sock_c);
        if (tok_c) (*env)->ReleaseStringUTFChars(env, jtoken, tok_c);
        pthread_mutex_destroy(&s->viewport_mtx);
        pthread_mutex_destroy(&s->write_mtx);
        free(s);
        return 0;
    }
    strncpy(s->sock_path, sock_c, sizeof(s->sock_path) - 1);
    memcpy(s->token, tok_c, AEGIS_DISPLAY_TOKEN_LEN);
    (*env)->ReleaseStringUTFChars(env, jsockPath, sock_c);
    (*env)->ReleaseStringUTFChars(env, jtoken, tok_c);

    jmethodID on_cursor_pos_mid = NULL;
    jmethodID on_evdev_released_mid = NULL;
    if (jcallback) {
        s->callback_ref = (*env)->NewGlobalRef(env, jcallback);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            s->callback_ref = NULL;
        }
        if (s->callback_ref) {
            jclass cb_cls = (*env)->GetObjectClass(env, jcallback);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                cb_cls = NULL;
            }
            if (cb_cls) {
                s->on_gpu_status_mid = lookup_cb_method(env, cb_cls, "onGpuStatus", "(IZLjava/lang/String;)V");
                s->on_frame_stats_mid = lookup_cb_method(env, cb_cls, "onFrameStats", "(II)V");
                s->on_error_mid = lookup_cb_method(env, cb_cls, "onError", "(Ljava/lang/String;)V");
                s->on_remote_clipboard_mid = lookup_cb_method(env, cb_cls, "onRemoteClipboardChanged", "([B)V");
                on_cursor_pos_mid = lookup_cb_method(env, cb_cls, "onRemoteCursorPos", "(II)V");
                on_evdev_released_mid = lookup_cb_method(env, cb_cls, "onExternalInputReleased", "(I)V");
                (*env)->DeleteLocalRef(env, cb_cls);
            }
        }
    }

    /* 1. Acquire ANativeWindow & child ASurfaceControl from SurfaceView */
    s->window = ANativeWindow_fromSurface(env, jsurface);
    if (!s->window) {
        DLOGE("ANativeWindow_fromSurface failed");
        goto fail;
    }
    int32_t nw = viewWidth > 0 ? viewWidth : ANativeWindow_getWidth(s->window);
    int32_t nh = viewHeight > 0 ? viewHeight : ANativeWindow_getHeight(s->window);
    atomic_init(&s->view_width, (uint32_t)(nw > 0 ? nw : width));
    atomic_init(&s->view_height, (uint32_t)(nh > 0 ? nh : height));

    s->surface_ctrl = ASurfaceControl_createFromWindow(s->window, "AegisDesktop");
    if (!s->surface_ctrl) {
        DLOGE("ASurfaceControl_createFromWindow failed");
        goto fail;
    }

    /* 2. Pre-allocate triple-buffered AHardwareBuffer swapchain inside App process.
     * Omit CPU_WRITE_OFTEN by default so Qualcomm UBWC & Mali AFBC framebuffer compression stay active! */
    AHardwareBuffer_Desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.width = s->width;
    desc.height = s->height;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                 AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                 AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (allowCpuFallback) {
        desc.usage |= AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    }

    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (AHardwareBuffer_allocate(&desc, &s->buffers[i]) != 0 || !s->buffers[i]) {
            desc.usage = AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                         AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                         AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
            if (AHardwareBuffer_allocate(&desc, &s->buffers[i]) != 0 || !s->buffers[i]) {
                DLOGE("AHardwareBuffer_allocate(%u) failed", i);
                goto fail;
            }
        }
    }

    /* 3. Bind & listen on filesystem-path AF_UNIX display.sock (0600, umask-protected) */
    s->server_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s->server_fd < 0) goto fail;
    unlink(s->sock_path);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, s->sock_path, sizeof(addr.sun_path) - 1);
    pthread_mutex_lock(&g_disp_umask_mtx);
    mode_t old_mask = umask(0177);
    int bind_rc = bind(s->server_fd, (struct sockaddr *)&addr, sizeof(addr));
    umask(old_mask);
    pthread_mutex_unlock(&g_disp_umask_mtx);
    if (bind_rc != 0) {
        DLOGE("bind(%s) failed: %s", s->sock_path, strerror(errno));
        goto fail;
    }
    chmod(s->sock_path, 0600);
    if (listen(s->server_fd, 4) != 0) goto fail;

    uint64_t handle_id = register_display_session(s, on_cursor_pos_mid, on_evdev_released_mid);
    if (handle_id == 0) {
        DLOGE("display session table full");
        goto fail;
    }

    if (pthread_create(&s->worker, NULL, display_worker_thread, s) != 0) {
        pthread_mutex_lock(&g_disp_mtx);
        for (int i = 0; i < MAX_DISP_SESSIONS; i++) {
            if (g_disp_slots[i].id == handle_id) {
                g_disp_slots[i].session = NULL;
                g_disp_slots[i].id = 0;
                g_disp_slots[i].on_cursor_pos_mid = NULL;
                g_disp_slots[i].on_evdev_released_mid = NULL;
                break;
            }
        }
        pthread_mutex_unlock(&g_disp_mtx);
        goto fail;
    }
    return (jlong)handle_id;

fail:
    if (s->server_fd >= 0) close(s->server_fd);
    for (uint32_t i = 0; i < s->buf_count; i++) {
        if (s->buffers[i]) AHardwareBuffer_release(s->buffers[i]);
    }
    if (s->surface_ctrl) ASurfaceControl_release(s->surface_ctrl);
    if (s->window) ANativeWindow_release(s->window);
    if (s->callback_ref) (*env)->DeleteGlobalRef(env, s->callback_ref);
    pthread_mutex_destroy(&s->viewport_mtx);
    pthread_mutex_destroy(&s->write_mtx);
    free(s);
    return 0;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeUpdateSurfaceSize(
        JNIEnv *env, jclass clazz, jlong handle, jint viewWidth, jint viewHeight) {
    (void)env;
    (void)clazz;
    if (viewWidth <= 0 || viewHeight <= 0) return;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    atomic_store(&s->view_width, (uint32_t)viewWidth);
    atomic_store(&s->view_height, (uint32_t)viewHeight);
    if (s->surface_ctrl) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        if (tx) {
            apply_viewport_to_tx(tx, s);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
        }
    }
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeUpdateViewport(
        JNIEnv *env, jclass clazz, jlong handle,
        jint cropL, jint cropT, jint cropR, jint cropB,
        jfloat scaleX, jfloat scaleY, jint posX, jint posY) {
    (void)env;
    (void)clazz;
    if (!isfinite(scaleX) || scaleX <= 0.0f || !isfinite(scaleY) || scaleY <= 0.0f) return;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;

    pthread_mutex_lock(&s->viewport_mtx);
    if (cropR > cropL && cropB > cropT) {
        s->vp_crop_l = (int32_t)cropL;
        s->vp_crop_t = (int32_t)cropT;
        s->vp_crop_r = (int32_t)cropR;
        s->vp_crop_b = (int32_t)cropB;
    } else {
        s->vp_crop_l = 0;
        s->vp_crop_t = 0;
        s->vp_crop_r = (int32_t)s->width;
        s->vp_crop_b = (int32_t)s->height;
    }
    s->vp_scale_x = (float)scaleX;
    s->vp_scale_y = (float)scaleY;
    s->vp_pos_x = (int32_t)posX;
    s->vp_pos_y = (int32_t)posY;
    s->vp_has_custom = 1;
    pthread_mutex_unlock(&s->viewport_mtx);

    if (s->surface_ctrl) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        if (tx) {
            apply_viewport_to_tx(tx, s);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
        }
    }
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendPointerMove(
        JNIEnv *env, jclass clazz, jlong handle, jint x, jint y) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisPointerMove mv = {(int32_t)x, (int32_t)y};
    aegis_send_display_msg(s, AEGIS_DMSG_POINTER_MOVE, &mv, sizeof(mv));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendPointerButton(
        JNIEnv *env, jclass clazz, jlong handle, jint button, jboolean pressed) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisPointerButton btn = {(uint32_t)button, pressed ? 1u : 0u};
    aegis_send_display_msg(s, AEGIS_DMSG_POINTER_BUTTON, &btn, sizeof(btn));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendKeyEvent(
        JNIEnv *env, jclass clazz, jlong handle, jint code, jboolean pressed, jboolean isKeysym) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisKeyEvent kev = {(uint32_t)code, pressed ? 1u : 0u, isKeysym ? 1u : 0u};
    aegis_send_display_msg(s, AEGIS_DMSG_KEY_EVENT, &kev, sizeof(kev));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendSmoothScroll(
        JNIEnv *env, jclass clazz, jlong handle, jint dx1000, jint dy1000) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisSmoothScroll sc = {(int32_t)dx1000, (int32_t)dy1000};
    aegis_send_display_msg(s, AEGIS_DMSG_SMOOTH_SCROLL, &sc, sizeof(sc));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendTouchEvent(
        JNIEnv *env, jclass clazz, jlong handle,
        jint touchId, jint phase, jint xFp16, jint yFp16) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisTouchEvent tev;
    memset(&tev, 0, sizeof(tev));
    tev.touch_id = (uint32_t)touchId;
    tev.phase = (uint8_t)(phase & 0xFF);
    tev.x_fp16 = (int32_t)xFp16;
    tev.y_fp16 = (int32_t)yFp16;
    aegis_send_display_msg(s, AEGIS_DMSG_TOUCH_EVENT, &tev, sizeof(tev));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeSendStylusEvent(
        JNIEnv *env, jclass clazz, jlong handle,
        jint flags, jint pressure, jint tiltX, jint tiltY, jint rotation,
        jint xFp16, jint yFp16) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisDisplaySession *s = aegis_acquire_display_session((uint64_t)handle, &slot);
    if (!s) return;
    AegisStylusEvent sev;
    memset(&sev, 0, sizeof(sev));
    sev.flags = (uint8_t)(flags & 0xFF);
    if (pressure < 0) pressure = 0;
    if (pressure > 65535) pressure = 65535;
    if (tiltX < -64) tiltX = -64;
    if (tiltX > 63) tiltX = 63;
    if (tiltY < -64) tiltY = -64;
    if (tiltY > 63) tiltY = 63;
    if (rotation < -900) rotation = -900;
    if (rotation > 899) rotation = 899;
    sev.pressure = (uint16_t)pressure;
    sev.tilt_x = (int16_t)tiltX;
    sev.tilt_y = (int16_t)tiltY;
    sev.rotation = (int16_t)rotation;
    sev.x_fp16 = (int32_t)xFp16;
    sev.y_fp16 = (int32_t)yFp16;
    aegis_send_display_msg(s, AEGIS_DMSG_STYLUS_EVENT, &sev, sizeof(sev));
    aegis_release_display_session(slot);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeDisplayBridge_nativeDestroySession(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (handle == 0) return;

    int slot_idx = -1;
    AegisDisplaySession *s = NULL;
    pthread_mutex_lock(&g_disp_mtx);
    for (int i = 0; i < MAX_DISP_SESSIONS; i++) {
        if (g_disp_slots[i].session != NULL && g_disp_slots[i].id == (uint64_t)handle && !g_disp_slots[i].closing) {
            g_disp_slots[i].closing = 1;
            s = g_disp_slots[i].session;
            slot_idx = i;
            break;
        }
    }
    pthread_mutex_unlock(&g_disp_mtx);
    if (!s) return;

    atomic_store(&s->running, 0);
    aegis_send_display_msg(s, AEGIS_DMSG_SHUTDOWN, NULL, 0);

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

    /* Wait until ALL concurrent UI/OnComplete callers have exited before freeing! */
    pthread_mutex_lock(&g_disp_mtx);
    while (g_disp_slots[slot_idx].refcount > 0) {
        pthread_cond_wait(&g_disp_cond, &g_disp_mtx);
    }
    g_disp_slots[slot_idx].session = NULL;
    g_disp_slots[slot_idx].id = 0;
    g_disp_slots[slot_idx].on_cursor_pos_mid = NULL;
    g_disp_slots[slot_idx].on_evdev_released_mid = NULL;
    g_disp_slots[slot_idx].closing = 0;
    pthread_mutex_unlock(&g_disp_mtx);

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
    pthread_mutex_destroy(&s->viewport_mtx);
    pthread_mutex_destroy(&s->write_mtx);
    free(s);
}
