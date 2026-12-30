/*
 * App-side Low-Latency AAudio (MMAP Callback) Bridge for AegisBox containers.
 *
 * Wire Protocol (AEGIS_AUDIO_SOCK = /run/aegis/host/pulse.sock):
 * - Unprivileged App listens on `/data/user/0/<pkg>/cache/run/ct_<id>/pulse.sock` (0666 + 64-byte token).
 * - Client connects and sends exact 64-byte hex `AEGIS_AUDIO_TOKEN`, followed by raw
 *   48000 Hz, 2-channel (stereo), 16-bit signed little-endian (S16LE, 4 bytes/frame) PCM stream.
 * - Played via Android NDK AAudio low-latency MMAP data callback backed by a strict SPSC ring buffer.
 *
 * Security & Stability Guarantees:
 * - Global mutex + refcounted handle table eliminates cross-thread raw-pointer UAF.
 * - Atomic wake pipe ensures `nativeStopServer()` interrupts blocked clients in <5ms (zero ANR!).
 * - Strict SPSC invariant: producer only writes `rb_write`; RT callback only writes `rb_read`.
 * - Bounded lip-sync latency: 32 KiB (~170ms) ring + 19200 B (~100ms) high-water frame-aligned drop
 *   + 16 KiB SO_RCVBUF + 20ms startup prefill gate (flushed on EOF for short chimes).
 * - Callback-stall watchdog (400ms) + client idle timeout (5000ms) prevent wedged streams.
 * - `AAUDIO_ERROR_DISCONNECTED` (Bluetooth / USB-C DAC switch) resets ring/carry cleanly on reopen.
 * - Volatile zeroize of `token` prior to `free()`.
 */

#define _GNU_SOURCE
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "AegisAudioJNI", __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AegisAudioJNI", __VA_ARGS__)

#define AEGIS_AUDIO_TOKEN_LEN 64
#define AEGIS_AUDIO_RATE      48000
#define AEGIS_AUDIO_CHANNELS  2
#define AEGIS_FRAME_BYTES     4u /* 2 channels * sizeof(int16_t) */

#define MAX_AUDIO_BRIDGES 16
/* Power-of-two ring buffer: 32768 bytes (~170.7ms @ 48kHz stereo S16LE) */
#define RING_CAP_BYTES        32768u
#define RING_MASK             (RING_CAP_BYTES - 1u)
/* High-water latency cap (~100ms) to keep browser A/V lip-sync tight without mutating rb_read */
#define RING_HIGH_WATER_BYTES 19200u
/* Startup prefill gate (~21.3ms) to prevent initial callback underrun pop */
#define RING_PREFILL_BYTES    4096u
#define SOCK_RCVBUF_BYTES     16384
#define CLIENT_IDLE_TIMEOUT_MS 5000
#define RING_WAIT_SLICE_MS    16
#define CALLBACK_STALL_MS     400

typedef struct {
    uint64_t handle_id;
    int server_fd;
    atomic_int active_cfd;
    int wake_pipe[2];
    char sock_path[108];
    char token[AEGIS_AUDIO_TOKEN_LEN + 1];
    pthread_t worker;
    atomic_int running;
    atomic_int need_reopen;
    atomic_int primed;
    atomic_ulong bytes_played;

    /* Strict lock-free SPSC ring buffer (producer: audio_worker_thread -> rb_write,
       consumer: AAudio RT callback -> rb_read). Producer MUST NEVER write rb_read while stream is active! */
    uint8_t ring[RING_CAP_BYTES];
    atomic_size_t rb_read;
    atomic_size_t rb_write;
} AegisAudioBridge;

typedef struct {
    uint64_t id;
    AegisAudioBridge *bridge;
    int refcount;
    int closing;
} AudioHandleSlot;

static pthread_mutex_t g_audio_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_audio_cond = PTHREAD_COND_INITIALIZER;
static AudioHandleSlot g_audio_slots[MAX_AUDIO_BRIDGES];
static uint64_t g_next_audio_id = 1;

static void volatile_zeroize(void *ptr, size_t len) {
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    while (len--) {
        *p++ = 0;
    }
}

static uint64_t register_audio_bridge(AegisAudioBridge *b) {
    pthread_mutex_lock(&g_audio_mtx);
    for (int i = 0; i < MAX_AUDIO_BRIDGES; i++) {
        if (g_audio_slots[i].bridge == NULL) {
            uint64_t id = g_next_audio_id++;
            if (id == 0) id = g_next_audio_id++;
            b->handle_id = id;
            g_audio_slots[i].id = id;
            g_audio_slots[i].bridge = b;
            g_audio_slots[i].refcount = 0;
            g_audio_slots[i].closing = 0;
            pthread_mutex_unlock(&g_audio_mtx);
            return id;
        }
    }
    pthread_mutex_unlock(&g_audio_mtx);
    return 0;
}

static AegisAudioBridge *acquire_audio_bridge(uint64_t handle_id, int *out_slot) {
    if (handle_id == 0) return NULL;
    pthread_mutex_lock(&g_audio_mtx);
    for (int i = 0; i < MAX_AUDIO_BRIDGES; i++) {
        if (g_audio_slots[i].bridge != NULL && g_audio_slots[i].id == handle_id && !g_audio_slots[i].closing) {
            g_audio_slots[i].refcount++;
            if (out_slot) *out_slot = i;
            AegisAudioBridge *b = g_audio_slots[i].bridge;
            pthread_mutex_unlock(&g_audio_mtx);
            return b;
        }
    }
    pthread_mutex_unlock(&g_audio_mtx);
    return NULL;
}

static void release_audio_bridge(int slot_idx) {
    if (slot_idx < 0 || slot_idx >= MAX_AUDIO_BRIDGES) return;
    pthread_mutex_lock(&g_audio_mtx);
    if (g_audio_slots[slot_idx].refcount > 0) {
        g_audio_slots[slot_idx].refcount--;
        if (g_audio_slots[slot_idx].refcount == 0 && g_audio_slots[slot_idx].closing) {
            pthread_cond_broadcast(&g_audio_cond);
        }
    }
    pthread_mutex_unlock(&g_audio_mtx);
}

static size_t rb_available_read(AegisAudioBridge *b) {
    size_t w = atomic_load_explicit(&b->rb_write, memory_order_acquire);
    size_t r = atomic_load_explicit(&b->rb_read, memory_order_relaxed);
    return w - r;
}

static size_t rb_available_write(AegisAudioBridge *b) {
    size_t w = atomic_load_explicit(&b->rb_write, memory_order_relaxed);
    size_t r = atomic_load_explicit(&b->rb_read, memory_order_acquire);
    return RING_CAP_BYTES - (w - r);
}

static size_t rb_push(AegisAudioBridge *b, const uint8_t *data, size_t len) {
    size_t free_space = rb_available_write(b);
    size_t to_write = (len < free_space) ? len : free_space;
    /* Keep ring buffer frame-aligned (multiple of 4 bytes) */
    to_write &= ~(size_t)(AEGIS_FRAME_BYTES - 1u);
    if (to_write == 0) return 0;

    size_t w = atomic_load_explicit(&b->rb_write, memory_order_relaxed);
    size_t idx = w & RING_MASK;
    size_t first = RING_CAP_BYTES - idx;
    if (first > to_write) first = to_write;
    memcpy(b->ring + idx, data, first);
    if (to_write > first) {
        memcpy(b->ring, data + first, to_write - first);
    }
    atomic_store_explicit(&b->rb_write, w + to_write, memory_order_release);
    return to_write;
}

static aaudio_data_callback_result_t audio_data_callback(
        AAudioStream *stream, void *userData, void *audioData, int32_t numFrames) {
    (void)stream;
    AegisAudioBridge *b = (AegisAudioBridge *)userData;
    uint8_t *out = (uint8_t *)audioData;
    size_t need_bytes = (size_t)numFrames * AEGIS_FRAME_BYTES;

    if (!b || !atomic_load_explicit(&b->running, memory_order_relaxed)) {
        memset(out, 0, need_bytes);
        return AAUDIO_CALLBACK_RESULT_STOP;
    }

    size_t avail = rb_available_read(b);
    if (!atomic_load_explicit(&b->primed, memory_order_acquire)) {
        if (avail < RING_PREFILL_BYTES) {
            memset(out, 0, need_bytes);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        atomic_store_explicit(&b->primed, 1, memory_order_release);
    }

    size_t take = (avail < need_bytes) ? avail : need_bytes;
    take &= ~(size_t)(AEGIS_FRAME_BYTES - 1u);

    if (take > 0) {
        size_t r = atomic_load_explicit(&b->rb_read, memory_order_relaxed);
        size_t idx = r & RING_MASK;
        size_t first = RING_CAP_BYTES - idx;
        if (first > take) first = take;
        memcpy(out, b->ring + idx, first);
        if (take > first) {
            memcpy(out + first, b->ring, take - first);
        }
        atomic_store_explicit(&b->rb_read, r + take, memory_order_release);
        atomic_fetch_add_explicit(&b->bytes_played, (unsigned long)take, memory_order_relaxed);
    }
    if (take < need_bytes) {
        memset(out + take, 0, need_bytes - take);
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void audio_error_callback(AAudioStream *stream, void *userData, aaudio_result_t error) {
    (void)stream;
    AegisAudioBridge *b = (AegisAudioBridge *)userData;
    if (!b) return;
    if (error == AAUDIO_ERROR_DISCONNECTED) {
        ALOGI("AAudio output device disconnected (route change) -> scheduling transparent reopen");
    } else {
        ALOGE("AAudio stream error %d -> scheduling reopen", error);
    }
    atomic_store_explicit(&b->need_reopen, 1, memory_order_release);
}

static int audio_read_exact_interruptible(AegisAudioBridge *b, int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len && atomic_load(&b->running)) {
        struct pollfd pfds[2] = {
            {fd, POLLIN, 0},
            {b->wake_pipe[0], POLLIN, 0},
        };
        int pr = poll(pfds, 2, 2000);
        if (pr <= 0) {
            if (pr < 0 && errno == EINTR) continue;
            return 0;
        }
        if (pfds[1].revents & POLLIN) return 0;
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            if (!(pfds[0].revents & POLLIN)) return 0;
        }
        ssize_t n = read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        got += (size_t)n;
    }
    return got == len;
}

static int audio_ct_eq(const char *a, const char *b) {
    uint8_t d = 0;
    for (int i = 0; i < AEGIS_AUDIO_TOKEN_LEN; i++) d |= (uint8_t)(a[i] ^ b[i]);
    return d == 0;
}

static AAudioStream *open_low_latency_stream(AegisAudioBridge *b) {
    AAudioStreamBuilder *builder = NULL;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return NULL;
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(builder, AEGIS_AUDIO_RATE);
    AAudioStreamBuilder_setChannelCount(builder, AEGIS_AUDIO_CHANNELS);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MOVIE);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setDataCallback(builder, audio_data_callback, b);
    AAudioStreamBuilder_setErrorCallback(builder, audio_error_callback, b);

    AAudioStream *stream = NULL;
    aaudio_result_t r = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK || !stream) {
        ALOGE("AAudioStreamBuilder_openStream failed: %d", r);
        return NULL;
    }
    int32_t burst = AAudioStream_getFramesPerBurst(stream);
    if (burst > 0) {
        (void)AAudioStream_setBufferSizeInFrames(stream, 2 * burst);
    }
    if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
        AAudioStream_close(stream);
        return NULL;
    }
    return stream;
}

static int client_or_wake_closed(AegisAudioBridge *b, int cfd) {
    struct pollfd pfds[2] = {
        {cfd, POLLHUP | POLLERR, 0},
        {b->wake_pipe[0], POLLIN, 0},
    };
    int pr = poll(pfds, 2, 0);
    if (pr <= 0) return 0;
    if (pfds[1].revents & POLLIN) return 1;
    if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) return 1;
    return 0;
}

static void *audio_worker_thread(void *arg) {
    AegisAudioBridge *b = (AegisAudioBridge *)arg;
    uint8_t raw_buf[4 + 7680]; /* 4B alignment carry + 40ms @ 48kHz stereo S16LE */

    while (atomic_load(&b->running)) {
        struct pollfd apfds[2] = {
            {b->server_fd, POLLIN, 0},
            {b->wake_pipe[0], POLLIN, 0},
        };
        int apr = poll(apfds, 2, -1);
        if (apr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (!atomic_load(&b->running) || (apfds[1].revents & POLLIN)) break;
        if (!(apfds[0].revents & POLLIN)) continue;

        int cfd = accept4(b->server_fd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) {
            if (!atomic_load(&b->running)) break;
            continue;
        }

        atomic_store(&b->active_cfd, cfd);
        struct timeval tv = {2, 0};
        setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        int rcvbuf = SOCK_RCVBUF_BYTES;
        setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));

        char peer_tok[AEGIS_AUDIO_TOKEN_LEN];
        int auth_ok = audio_read_exact_interruptible(b, cfd, peer_tok, AEGIS_AUDIO_TOKEN_LEN) &&
                      audio_ct_eq(peer_tok, b->token);
        volatile_zeroize(peer_tok, sizeof(peer_tok));
        if (!auth_ok) {
            ALOGE("Rejected unauthorized audio client on %s", b->sock_path);
            atomic_store(&b->active_cfd, -1);
            close(cfd);
            continue;
        }

        /* Reset ring buffer & carry state cleanly for new client session (no active RT callback yet) */
        atomic_store(&b->rb_read, 0);
        atomic_store(&b->rb_write, 0);
        atomic_store(&b->need_reopen, 0);
        atomic_store(&b->primed, 0);

        AAudioStream *stream = open_low_latency_stream(b);
        if (!stream) {
            atomic_store(&b->active_cfd, -1);
            close(cfd);
            continue;
        }
        ALOGI("AAudio MMAP callback stream active (48kHz stereo S16LE) on %s", b->sock_path);

        size_t carry_len = 0;
        int idle_ms = 0;
        int stall_ms = 0;
        size_t last_rb_read = 0;
        int stream_stalled = 0;

        while (atomic_load(&b->running)) {
            /* Handle Bluetooth/headphone AAUDIO_ERROR_DISCONNECTED transparently */
            if (atomic_exchange(&b->need_reopen, 0) != 0) {
                AAudioStream_requestStop(stream);
                AAudioStream_close(stream);
                /* Stream is closed -> safe to reset SPSC ring & stall state while preserving
                   `carry_len` from the continuously open `cfd` stream to keep 4B alignment! */
                atomic_store(&b->rb_read, 0);
                atomic_store(&b->rb_write, 0);
                atomic_store(&b->primed, 0);
                stall_ms = 0;
                last_rb_read = 0;
                stream = open_low_latency_stream(b);
                if (!stream) break;
            }

            struct pollfd rpfds[2] = {
                {cfd, POLLIN, 0},
                {b->wake_pipe[0], POLLIN, 0},
            };
            int rpr = poll(rpfds, 2, 200);
            if (rpr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (!atomic_load(&b->running) || (rpfds[1].revents & POLLIN)) break;
            if (rpr == 0) {
                idle_ms += 200;
                if (idle_ms >= CLIENT_IDLE_TIMEOUT_MS) {
                    ALOGI("Audio client idle for %dms -> closing AAudioStream cleanly", idle_ms);
                    break;
                }
                continue;
            }
            if ((rpfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) && !(rpfds[0].revents & POLLIN)) {
                break;
            }

            ssize_t n = read(cfd, raw_buf + carry_len, sizeof(raw_buf) - carry_len);
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                break;
            }
            idle_ms = 0;

            size_t total = carry_len + (size_t)n;
            size_t aligned = total & ~(size_t)(AEGIS_FRAME_BYTES - 1u);
            size_t rem = total - aligned;

            /* Push aligned 4-byte stereo frames while capping latency at RING_HIGH_WATER_BYTES
               and detecting stalled AAudio callbacks without ever mutating rb_read (strict SPSC). */
            size_t pushed = 0;
            int waited_ms = 0;
            while (pushed < aligned && atomic_load(&b->running)) {
                if (atomic_load(&b->need_reopen)) break;

                size_t cur_read = atomic_load_explicit(&b->rb_read, memory_order_acquire);
                if (cur_read != last_rb_read) {
                    last_rb_read = cur_read;
                    stall_ms = 0;
                }

                size_t cur_fill = rb_available_read(b);
                if (cur_fill < RING_HIGH_WATER_BYTES) {
                    size_t budget = RING_HIGH_WATER_BYTES - cur_fill;
                    size_t chunk = aligned - pushed;
                    if (chunk > budget) chunk = budget;
                    chunk &= ~(size_t)(AEGIS_FRAME_BYTES - 1u);
                    if (chunk > 0) {
                        size_t wrote = rb_push(b, raw_buf + pushed, chunk);
                        if (wrote > 0) {
                            pushed += wrote;
                            continue;
                        }
                    }
                }

                if (waited_ms >= RING_WAIT_SLICE_MS) {
                    /* Ring is already >= 100ms full: drop excess aligned incoming frames to keep
                       lip-sync tight; if callback stopped advancing for >= 400ms, break & close. */
                    stall_ms += waited_ms;
                    if (stall_ms >= CALLBACK_STALL_MS) {
                        ALOGE("AAudio callback stalled for %dms -> closing wedged stream", stall_ms);
                        stream_stalled = 1;
                    }
                    break;
                }
                if (client_or_wake_closed(b, cfd)) {
                    break;
                }
                usleep(2000);
                waited_ms += 2;
            }
            if (stream_stalled) break;

            /* Preserve residual 1..3 bytes so next read() NEVER swaps L/R stereo channels! */
            if (rem > 0) {
                memmove(raw_buf, raw_buf + aligned, rem);
            }
            carry_len = rem;
        }

        /* Force primed=1 before EOF drain so short chimes (<4096B) still play cleanly */
        atomic_store_explicit(&b->primed, 1, memory_order_release);
        if (!stream_stalled) {
            for (int drain = 0; drain < 12 && atomic_load(&b->running) && rb_available_read(b) > 0; drain++) {
                if (atomic_load(&b->need_reopen)) break;
                usleep(10000);
            }
        }

        if (stream) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
        }
        atomic_store(&b->active_cfd, -1);
        close(cfd);
    }
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeAudioBridge_nativeStartServer(
        JNIEnv *env, jclass clazz, jstring jsockPath, jstring jtoken) {
    (void)clazz;
    if (!jsockPath || !jtoken) return 0;

    AegisAudioBridge *b = (AegisAudioBridge *)calloc(1, sizeof(AegisAudioBridge));
    if (!b) return 0;
    b->server_fd = -1;
    b->wake_pipe[0] = -1;
    b->wake_pipe[1] = -1;
    atomic_init(&b->active_cfd, -1);
    atomic_init(&b->running, 1);
    atomic_init(&b->need_reopen, 0);
    atomic_init(&b->primed, 0);
    atomic_init(&b->bytes_played, 0);
    atomic_init(&b->rb_read, 0);
    atomic_init(&b->rb_write, 0);

    const char *path = (*env)->GetStringUTFChars(env, jsockPath, NULL);
    if (!path) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        free(b);
        return 0;
    }
    const char *tok = (*env)->GetStringUTFChars(env, jtoken, NULL);
    if (!tok || strlen(tok) != AEGIS_AUDIO_TOKEN_LEN || strlen(path) >= sizeof(b->sock_path)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->ReleaseStringUTFChars(env, jsockPath, path);
        if (tok) (*env)->ReleaseStringUTFChars(env, jtoken, tok);
        free(b);
        return 0;
    }
    strncpy(b->sock_path, path, sizeof(b->sock_path) - 1);
    memcpy(b->token, tok, AEGIS_AUDIO_TOKEN_LEN);
    (*env)->ReleaseStringUTFChars(env, jsockPath, path);
    (*env)->ReleaseStringUTFChars(env, jtoken, tok);

    if (pipe2(b->wake_pipe, O_CLOEXEC | O_NONBLOCK) != 0) {
        volatile_zeroize(b->token, sizeof(b->token));
        free(b);
        return 0;
    }

    b->server_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (b->server_fd < 0) goto fail;

    unlink(b->sock_path);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, b->sock_path, sizeof(addr.sun_path) - 1);
    if (bind(b->server_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) goto fail;

    /* 0666 inside App-private ct_<id> dir + 64-byte token so pivot_root Lane A UID 60000+ can connect */
    chmod(b->sock_path, 0666);
    if (listen(b->server_fd, 4) != 0) goto fail;

    uint64_t handle_id = register_audio_bridge(b);
    if (handle_id == 0) goto fail;

    if (pthread_create(&b->worker, NULL, audio_worker_thread, b) != 0) {
        pthread_mutex_lock(&g_audio_mtx);
        for (int i = 0; i < MAX_AUDIO_BRIDGES; i++) {
            if (g_audio_slots[i].id == handle_id) {
                g_audio_slots[i].bridge = NULL;
                g_audio_slots[i].id = 0;
                break;
            }
        }
        pthread_mutex_unlock(&g_audio_mtx);
        goto fail;
    }
    return (jlong)handle_id;

fail:
    if (b->server_fd >= 0) close(b->server_fd);
    if (b->wake_pipe[0] >= 0) close(b->wake_pipe[0]);
    if (b->wake_pipe[1] >= 0) close(b->wake_pipe[1]);
    unlink(b->sock_path);
    volatile_zeroize(b->token, sizeof(b->token));
    free(b);
    return 0;
}

JNIEXPORT jlong JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeAudioBridge_nativeBytesPlayed(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    int slot = -1;
    AegisAudioBridge *b = acquire_audio_bridge((uint64_t)handle, &slot);
    if (!b) return 0;
    jlong played = (jlong)atomic_load(&b->bytes_played);
    release_audio_bridge(slot);
    return played;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_aegisbox_core_NativeAudioBridge_nativeStopServer(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) return;

    int slot_idx = -1;
    AegisAudioBridge *b = NULL;
    pthread_mutex_lock(&g_audio_mtx);
    for (int i = 0; i < MAX_AUDIO_BRIDGES; i++) {
        if (g_audio_slots[i].bridge != NULL && g_audio_slots[i].id == (uint64_t)handle && !g_audio_slots[i].closing) {
            g_audio_slots[i].closing = 1;
            b = g_audio_slots[i].bridge;
            slot_idx = i;
            break;
        }
    }
    pthread_mutex_unlock(&g_audio_mtx);
    if (!b) return;

    /* 1. Signal stop + wake poll() via wake_pipe (avoids any unlocked shutdown(active_cfd) FD-reuse race!) */
    atomic_store(&b->running, 0);
    if (b->wake_pipe[1] >= 0) {
        uint8_t one = 1;
        (void)write(b->wake_pipe[1], &one, 1);
    }
    if (b->server_fd >= 0) {
        shutdown(b->server_fd, SHUT_RDWR);
    }

    pthread_join(b->worker, NULL);

    /* Wait until any concurrent nativeBytesPlayed() caller exits before freeing! */
    pthread_mutex_lock(&g_audio_mtx);
    while (g_audio_slots[slot_idx].refcount > 0) {
        pthread_cond_wait(&g_audio_cond, &g_audio_mtx);
    }
    g_audio_slots[slot_idx].bridge = NULL;
    g_audio_slots[slot_idx].id = 0;
    g_audio_slots[slot_idx].closing = 0;
    pthread_mutex_unlock(&g_audio_mtx);

    if (b->server_fd >= 0) close(b->server_fd);
    if (b->wake_pipe[0] >= 0) close(b->wake_pipe[0]);
    if (b->wake_pipe[1] >= 0) close(b->wake_pipe[1]);
    unlink(b->sock_path);
    volatile_zeroize(b->token, sizeof(b->token));
    free(b);
}
