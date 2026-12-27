/*
 * App-side Low-Latency AAudio (MMAP) Bridge for AegisBox containers.
 * - Unprivileged App creates & listens on `/data/user/0/<pkg>/cache/run/ct_<id>/pulse.sock` (0666 + 64-byte token).
 * - Container reaches it inside `/run/aegis/host/pulse.sock` after pivot_root without CAP_DAC_OVERRIDE.
 * - Container writes 64-byte session token followed by raw 48000 Hz stereo S16LE PCM -> played directly
 *   through Android NDK AAudio (low-latency MMAP path: speaker / Bluetooth LDAC / USB-C DAC), 0 AVC denials!
 */

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <errno.h>
#include <jni.h>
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
#define AEGIS_AUDIO_RATE 48000
#define AEGIS_AUDIO_CHANNELS 2

typedef struct {
    int server_fd;
    char sock_path[108];
    char token[AEGIS_AUDIO_TOKEN_LEN + 1];
    pthread_t worker;
    atomic_int running;
    atomic_ulong bytes_played;
} AegisAudioBridge;

static int audio_read_exact(int fd, void *buf, size_t len) {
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

static int audio_ct_eq(const char *a, const char *b) {
    uint8_t d = 0;
    for (int i = 0; i < AEGIS_AUDIO_TOKEN_LEN; i++) d |= (uint8_t)(a[i] ^ b[i]);
    return d == 0;
}

static AAudioStream *open_low_latency_stream(void) {
    AAudioStreamBuilder *builder = NULL;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return NULL;
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(builder, AEGIS_AUDIO_RATE);
    AAudioStreamBuilder_setChannelCount(builder, AEGIS_AUDIO_CHANNELS);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);

    AAudioStream *stream = NULL;
    aaudio_result_t r = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK || !stream) {
        ALOGE("AAudioStreamBuilder_openStream failed: %d", r);
        return NULL;
    }
    if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
        AAudioStream_close(stream);
        return NULL;
    }
    return stream;
}

static void *audio_worker_thread(void *arg) {
    AegisAudioBridge *b = (AegisAudioBridge *)arg;
    int16_t pcm_buf[1920]; /* 20ms @ 48kHz stereo */

    while (atomic_load(&b->running)) {
        int cfd = accept4(b->server_fd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) {
            if (!atomic_load(&b->running)) break;
            usleep(50000);
            continue;
        }

        char peer_tok[AEGIS_AUDIO_TOKEN_LEN];
        if (!audio_read_exact(cfd, peer_tok, AEGIS_AUDIO_TOKEN_LEN) ||
            !audio_ct_eq(peer_tok, b->token)) {
            ALOGE("Rejected unauthorized audio client on %s", b->sock_path);
            close(cfd);
            continue;
        }

        AAudioStream *stream = open_low_latency_stream();
        if (!stream) {
            close(cfd);
            continue;
        }
        ALOGI("AAudio low-latency stream active (48kHz stereo S16LE) on %s", b->sock_path);

        while (atomic_load(&b->running)) {
            ssize_t n = read(cfd, pcm_buf, sizeof(pcm_buf));
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                break;
            }
            int32_t frames = (int32_t)(n / (AEGIS_AUDIO_CHANNELS * (ssize_t)sizeof(int16_t)));
            if (frames > 0) {
                aaudio_result_t wr = AAudioStream_write(stream, pcm_buf, frames, 100000000LL);
                if (wr > 0) {
                    atomic_fetch_add(&b->bytes_played, (unsigned long)(wr * 4));
                }
            }
        }

        AAudioStream_requestStop(stream);
        AAudioStream_close(stream);
        close(cfd);
    }
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_com_aegisbox_app_core_NativeAudioBridge_nativeStartServer(
        JNIEnv *env, jclass clazz, jstring jsockPath, jstring jtoken) {
    (void)clazz;
    if (!jsockPath || !jtoken) return 0;

    AegisAudioBridge *b = (AegisAudioBridge *)calloc(1, sizeof(AegisAudioBridge));
    if (!b) return 0;
    b->server_fd = -1;
    atomic_init(&b->running, 1);
    atomic_init(&b->bytes_played, 0);

    const char *path = (*env)->GetStringUTFChars(env, jsockPath, NULL);
    const char *tok = (*env)->GetStringUTFChars(env, jtoken, NULL);
    if (!path || !tok || strlen(tok) != AEGIS_AUDIO_TOKEN_LEN || strlen(path) >= sizeof(b->sock_path)) {
        if (path) (*env)->ReleaseStringUTFChars(env, jsockPath, path);
        if (tok) (*env)->ReleaseStringUTFChars(env, jtoken, tok);
        free(b);
        return 0;
    }
    strncpy(b->sock_path, path, sizeof(b->sock_path) - 1);
    memcpy(b->token, tok, AEGIS_AUDIO_TOKEN_LEN);
    (*env)->ReleaseStringUTFChars(env, jsockPath, path);
    (*env)->ReleaseStringUTFChars(env, jtoken, tok);

    b->server_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (b->server_fd < 0) {
        free(b);
        return 0;
    }
    unlink(b->sock_path);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, b->sock_path, sizeof(addr.sun_path) - 1);
    if (bind(b->server_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(b->server_fd);
        free(b);
        return 0;
    }
    /* 0666 inside App-private ct_<id> dir + 64-byte token so pivot_root Lane A UID 60000+ can connect */
    chmod(b->sock_path, 0666);
    if (listen(b->server_fd, 4) != 0) {
        close(b->server_fd);
        unlink(b->sock_path);
        free(b);
        return 0;
    }

    if (pthread_create(&b->worker, NULL, audio_worker_thread, b) != 0) {
        close(b->server_fd);
        unlink(b->sock_path);
        free(b);
        return 0;
    }
    return (jlong)(intptr_t)b;
}

JNIEXPORT jlong JNICALL
Java_com_aegisbox_app_core_NativeAudioBridge_nativeBytesPlayed(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AegisAudioBridge *b = (AegisAudioBridge *)(intptr_t)handle;
    return b ? (jlong)atomic_load(&b->bytes_played) : 0;
}

JNIEXPORT void JNICALL
Java_com_aegisbox_app_core_NativeAudioBridge_nativeStopServer(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AegisAudioBridge *b = (AegisAudioBridge *)(intptr_t)handle;
    if (!b) return;
    atomic_store(&b->running, 0);
    if (b->server_fd >= 0) {
        shutdown(b->server_fd, SHUT_RDWR);
        close(b->server_fd);
        b->server_fd = -1;
    }
    pthread_join(b->worker, NULL);
    unlink(b->sock_path);
    free(b);
}
