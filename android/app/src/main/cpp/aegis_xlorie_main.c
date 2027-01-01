/*
 * AegisBox Standalone Headless Xlorie Server (GPLv3 Process-Isolated PIE)
 *
 * Architecture & Security Invariants:
 * - Runs as an independent 16KB-aligned PIE executable (`jniLibs/<abi>/libaegis_xlorie.so`)
 *   inside the privileged helper cgroup (`helpers_<id>`), NEVER inside `untrusted_app`
 *   (prevents `u:r:ksu:s0 -> untrusted_app` `tclass=fd` SELinux AVC denials).
 * - Zero JNI, zero ANativeWindow, zero TCP knock listener (no port 7892).
 * - Immediately sets `PR_SET_DUMPABLE = 0` and `PR_SET_PDEATHSIG = SIGKILL` on startup.
 * - Exposes full Xorg DDX (DRI3 + Present + MIT-SHM / XShmAttachFd + XTEST + RandR + GLX)
 *   on `<host_dir>/X11-unix/X<display>` (bind-mounted as `/tmp/.X11-unix` in container).
 * - Pushes frames over same-domain `<host_dir>/dmabuf.sock` to `aegis-presenter` via
 *   double-buffered `F_SEAL_SHRINK | F_SEAL_GROW` sealed `memfd` (`AEGIS_DMABUF_KIND_MEMFD`)
 *   with premultiplied Porter-Duff SrcOver cursor compositing, zero-copy mmap'd by presenter.
 * - Dynamic 60 / 90 / 120 / 144 Hz vsync pacing via `clock_nanosleep(CLOCK_MONOTONIC)` -> `eventfd`
 *   with post-freeze catch-up clamp.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <linux/futex.h>
#include <linux/memfd.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <android/log.h>

#include "lorie.h"

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "AegisXlorie", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "AegisXlorie", __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AegisXlorie", __VA_ARGS__)

/* Wire protocol shared with aegis_presenter_main.cpp */
#define AEGIS_DMABUF_MAGIC       0x41474442u /* 'AGDB' */
#define AEGIS_DMABUF_KIND_DMABUF 1u
#define AEGIS_DMABUF_KIND_MEMFD  2u

struct __attribute__((packed)) AegisDmabufMsg {
    uint32_t magic;
    uint32_t kind;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format; /* 0 = RGBA/RGBX, 1 = BGRA/BGRX */
    uint32_t offset;
};

/* Symbols required by Xorg / Xtrans / InitOutput.c / InitInput.c */
extern int dix_main(int argc, char *argv[], char *envp[]);
extern const char *XkbBaseDirectory;
extern int LorieBuffer_getFd(LorieBuffer *buffer, off_t *outOffset, bool *outImported);
extern void aegis_xlorie_set_initial_mode(uint32_t width, uint32_t height, uint32_t fps);
extern void aegis_xlorie_set_dpi(uint32_t dpi);
extern void aegis_xlorie_set_vsync_fd(int fd);
extern void aegis_xlorie_set_resize_fd(int fd);
extern void aegis_xlorie_set_input_fd(int listen_fd);
extern void aegis_xlorie_set_evdev_fd(int listen_fd);

char *xtrans_unix_path_x11 = NULL;
char *xtrans_unix_dir_x11 = NULL;
char *xtrans_unix_path_xim = NULL;
char *xtrans_unix_dir_xim = NULL;
char *xtrans_unix_path_fs = NULL;
char *xtrans_unix_dir_fs = NULL;
char *xtrans_unix_path_ice = NULL;
char *xtrans_unix_dir_ice = NULL;

volatile int conn_fd = 1;

static atomic_int g_stop = 0;
static char g_host_dir[512] = {0};
static char g_display_num[16] = "0";
static _Atomic uint32_t g_width = 1280;
static _Atomic uint32_t g_height = 720;
static _Atomic uint32_t g_refresh_hz = 60;
static _Atomic uint32_t g_dpi = 96;
static int g_vsync_efd = -1;
static int g_input_sock_fd = -1;
static int g_evdev_sock_fd = -1;

#include "aegis_xlorie_ctrl.h"

/* Thread-safe registry of active LorieBuffers */
#define MAX_REG_BUFFERS 64
static pthread_mutex_t g_buf_mtx = PTHREAD_MUTEX_INITIALIZER;
static LorieBuffer *g_reg_buffers[MAX_REG_BUFFERS];

/* Renderer bridge state */
static struct lorie_shared_server_state *g_shared = NULL;
static struct lorie_renderer_state g_rstate;
static pthread_mutex_t g_wake_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_wake_cond;
static bool g_wake_cond_init = false;
static bool g_wake_pending = false;
static pthread_t g_bridge_thread;
static pthread_t g_vsync_thread;
static atomic_int g_bridge_started = 0;

static void handle_term_signal(int sig) {
    (void)sig;
    atomic_store(&g_stop, 1);
    /* Async-signal-safe immediate clean exit so SIGTERM/timeout never stalls inside dix_main() */
    _exit(0);
}

static int create_sealed_memfd(const char *name, size_t size, void **out_map) {
#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#elif defined(__x86_64__)
#define __NR_memfd_create 319
#endif
#endif
    int fd = (int)syscall(__NR_memfd_create, name, MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    /* Seal against shrinking/growing so aegis-presenter uses zero-copy mmap() with 0 SIGBUS risk! */
    (void)fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
    void *m = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) {
        close(fd);
        return -1;
    }
    *out_map = m;
    return fd;
}

static int connect_dmabuf_sock(const char *host_dir) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct timeval tv = { 2, 0 };
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int pn = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/dmabuf.sock", host_dir);
    if (pn < 0 || (size_t)pn >= sizeof(addr.sun_path)) {
        ALOGE("dmabuf.sock path exceeds sun_path limit (%zu): %s", sizeof(addr.sun_path), host_dir);
        close(s);
        return -1;
    }
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(s);
        return -1;
    }
    return s;
}

static int send_dmabuf_frame(int sock, const struct AegisDmabufMsg *hdr, int fd) {
    struct iovec iov = { (void *)hdr, sizeof(*hdr) };
    _Alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd, sizeof(int));

    ssize_t sn;
    do {
        sn = sendmsg(sock, &msg, MSG_NOSIGNAL);
    } while (sn < 0 && errno == EINTR);
    if (sn != (ssize_t)sizeof(*hdr)) {
        return -1;
    }

    uint32_t ack = 0;
    uint8_t *ap = (uint8_t *)&ack;
    size_t got = 0;
    while (got < sizeof(ack)) {
        ssize_t r = recv(sock, ap + got, sizeof(ack) - got, 0);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) return -1;
        got += (size_t)r;
    }
    return (ack != 0u) ? 0 : -1;
}

static LorieBuffer *find_and_acquire_buffer(uint64_t id) {
    LorieBuffer *found = NULL;
    pthread_mutex_lock(&g_buf_mtx);
    for (int i = 0; i < MAX_REG_BUFFERS; i++) {
        if (g_reg_buffers[i]) {
            const LorieBuffer_Desc *d = LorieBuffer_description(g_reg_buffers[i]);
            if (d && d->id == id) {
                LorieBuffer_acquire(g_reg_buffers[i]);
                found = g_reg_buffers[i];
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_buf_mtx);
    return found;
}

static void composite_cursor_rgba(uint32_t *dst, uint32_t dst_w, uint32_t dst_h, bool dst_is_bgra) {
    if (!g_shared || !__atomic_load_n(&g_rstate.cursor.visible, __ATOMIC_RELAXED)) return;
    pthread_mutex_lock(&g_rstate.cursor.lock);
    uint32_t cw = g_shared->cursor.width;
    uint32_t ch = g_shared->cursor.height;
    int32_t raw_x = (int32_t)__atomic_load_n(&g_shared->cursor.x, __ATOMIC_RELAXED);
    int32_t raw_y = (int32_t)__atomic_load_n(&g_shared->cursor.y, __ATOMIC_RELAXED);
    int32_t cx = raw_x - (int32_t)g_shared->cursor.xhot;
    int32_t cy = raw_y - (int32_t)g_shared->cursor.yhot;
    if (cw > 0 && ch > 0 && cw <= 512 && ch <= 512) {
        for (uint32_t y = 0; y < ch; y++) {
            int32_t dy = cy + (int32_t)y;
            if (dy < 0 || dy >= (int32_t)dst_h) continue;
            uint32_t *dst_row = dst + (size_t)dy * dst_w;
            const uint32_t *src_row = g_rstate.cursor.bits + (size_t)y * cw;
            for (uint32_t x = 0; x < cw; x++) {
                int32_t dx = cx + (int32_t)x;
                if (dx < 0 || dx >= (int32_t)dst_w) continue;
                uint32_t sp = src_row[x]; /* Xorg CursorBits::argb is premultiplied RGBA (R=low byte) */
                uint32_t a = (sp >> 24) & 0xFFu;
                if (a == 0) continue;
                uint32_t sr = sp & 0xFFu;
                uint32_t sg = (sp >> 8) & 0xFFu;
                uint32_t sb = (sp >> 16) & 0xFFu;
                uint32_t out_c;
                if (a == 255) {
                    out_c = dst_is_bgra
                        ? (0xFF000000u | (sr << 16) | (sg << 8) | sb)
                        : (0xFF000000u | (sb << 16) | (sg << 8) | sr);
                } else {
                    /* Standard premultiplied Porter-Duff SrcOver: out = src + dst * (1 - a) */
                    uint32_t dp = dst_row[dx];
                    uint32_t dr = dst_is_bgra ? ((dp >> 16) & 0xFFu) : (dp & 0xFFu);
                    uint32_t dg = (dp >> 8) & 0xFFu;
                    uint32_t db = dst_is_bgra ? (dp & 0xFFu) : ((dp >> 16) & 0xFFu);
                    uint32_t inv = 255u - a;
                    uint32_t rr = sr + (dr * inv + 127u) / 255u;
                    uint32_t rg = sg + (dg * inv + 127u) / 255u;
                    uint32_t rb = sb + (db * inv + 127u) / 255u;
                    if (rr > 255u) rr = 255u;
                    if (rg > 255u) rg = 255u;
                    if (rb > 255u) rb = 255u;
                    out_c = dst_is_bgra
                        ? (0xFF000000u | (rr << 16) | (rg << 8) | rb)
                        : (0xFF000000u | (rb << 16) | (rg << 8) | rr);
                }
                dst_row[dx] = out_c;
            }
        }
    }
    pthread_mutex_unlock(&g_rstate.cursor.lock);
}

static void *vsync_thread_fn(void *arg) {
    (void)arg;
    struct timespec next_tick;
    clock_gettime(CLOCK_MONOTONIC, &next_tick);

    while (!atomic_load(&g_stop)) {
        uint32_t hz = atomic_load(&g_refresh_hz);
        if (hz < 30u) hz = 60u;
        if (hz > 144u) hz = 144u;
        const int64_t period_ns = 1000000000LL / (int64_t)hz;

        next_tick.tv_nsec += period_ns;
        while (next_tick.tv_nsec >= 1000000000LL) {
            next_tick.tv_sec += 1;
            next_tick.tv_nsec -= 1000000000LL;
        }
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next_tick, NULL);
        if (atomic_load(&g_stop)) break;

        /* Clamp catch-up drift after cgroup.freeze thaw so we never burst-storm eventfd! */
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int64_t drift_ns = (int64_t)(now.tv_sec - next_tick.tv_sec) * 1000000000LL
                         + (int64_t)(now.tv_nsec - next_tick.tv_nsec);
        if (drift_ns > 2LL * period_ns) {
            next_tick = now;
        }

        if (g_vsync_efd >= 0) {
            uint64_t one = 1;
            ssize_t r = write(g_vsync_efd, &one, sizeof(one));
            (void)r;
        }
    }
    return NULL;
}

static void *bridge_thread_fn(void *arg) {
    (void)arg;
    int dmabuf_sock = -1;
    int ring_fd[2] = { -1, -1 };
    void *ring_map[2] = { NULL, NULL };
    uint32_t ring_w = 0, ring_h = 0;
    size_t ring_bytes = 0;
    int slot = 0;

    while (!atomic_load(&g_stop)) {
        pthread_mutex_lock(&g_wake_mtx);
        while (!g_wake_pending && !atomic_load(&g_stop)) {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            ts.tv_nsec += 100000000L; /* 100ms monotonic keepalive wake for instant presenter reconnect */
            if (ts.tv_nsec >= 1000000000L) {
                ts.tv_sec += 1;
                ts.tv_nsec -= 1000000000L;
            }
            if (pthread_cond_timedwait(&g_wake_cond, &g_wake_mtx, &ts) == ETIMEDOUT) {
                break;
            }
        }
        g_wake_pending = false;
        pthread_mutex_unlock(&g_wake_mtx);

        if (atomic_load(&g_stop)) break;

        /* Detect presenter restart / tab-switch disconnect immediately during idle wake */
        if (dmabuf_sock >= 0) {
            struct pollfd hp = { .fd = dmabuf_sock, .events = POLLIN | POLLHUP | POLLERR };
            if (poll(&hp, 1, 0) > 0) {
                char peek_b = 0;
                if ((hp.revents & (POLLHUP | POLLERR | POLLNVAL)) != 0 ||
                    ((hp.revents & POLLIN) && recv(dmabuf_sock, &peek_b, 1, MSG_PEEK | MSG_DONTWAIT) == 0)) {
                    close(dmabuf_sock);
                    dmabuf_sock = -1;
                    __atomic_store_n(&g_rstate.drawRequested, 1, __ATOMIC_RELEASE);
                }
            }
        }

        if (dmabuf_sock < 0) {
            dmabuf_sock = connect_dmabuf_sock(g_host_dir);
            if (dmabuf_sock < 0) {
                usleep(100000);
                continue;
            }
            /* Force immediate full-frame push to freshly attached presenter! */
            __atomic_store_n(&g_rstate.drawRequested, 1, __ATOMIC_RELEASE);
            ALOGI("Connected to aegis-presenter dmabuf.sock (%ux%u @ %uHz, %u DPI)",
                  atomic_load(&g_width), atomic_load(&g_height),
                  atomic_load(&g_refresh_hz), atomic_load(&g_dpi));
        }

        bool need_draw = __atomic_load_n(&g_rstate.drawRequested, __ATOMIC_ACQUIRE) != 0;
        bool need_cmove = __atomic_load_n(&g_rstate.cursor.moved, __ATOMIC_ACQUIRE) != 0;
        bool need_cupd = __atomic_load_n(&g_rstate.cursor.updated, __ATOMIC_ACQUIRE) != 0;
        if (!need_draw && !need_cmove && !need_cupd) {
            continue;
        }

        /* Handshake lock with X server main thread */
        __atomic_store_n(&g_rstate.rendererWaiting, 1, __ATOMIC_RELEASE);
        pthread_mutex_lock(&g_rstate.lock);
        __atomic_store_n(&g_rstate.rendererWaiting, 0, __ATOMIC_RELEASE);
        syscall(SYS_futex, &g_rstate.rendererWaiting, FUTEX_WAKE, INT32_MAX, NULL, NULL, 0);

        uint64_t tex_id = __atomic_load_n(&g_rstate.rootWindowTextureID, __ATOMIC_ACQUIRE);
        (void)__atomic_exchange_n(&g_rstate.drawRequested, 0, __ATOMIC_ACQ_REL);
        (void)__atomic_exchange_n(&g_rstate.cursor.moved, 0, __ATOMIC_ACQ_REL);
        (void)__atomic_exchange_n(&g_rstate.cursor.updated, 0, __ATOMIC_ACQ_REL);
        memset(g_rstate.damagedRows, 0, sizeof(g_rstate.damagedRows));

        LorieBuffer *buf = find_and_acquire_buffer(tex_id);
        if (!buf) {
            pthread_mutex_unlock(&g_rstate.lock);
            continue;
        }

        const LorieBuffer_Desc *desc = LorieBuffer_description(buf);
        uint32_t bw = (desc && desc->width > 0) ? (uint32_t)desc->width : 0;
        uint32_t bh = (desc && desc->height > 0) ? (uint32_t)desc->height : 0;
        uint32_t bstride = (desc && desc->stride > 0) ? (uint32_t)desc->stride : bw;
        bool is_bgra = (desc && !desc->rgbaContent);

        /* M2.5 verified transport: Double-buffered F_SEAL_SHRINK|F_SEAL_GROW sealed memfd
         * (zero-copy mmap in aegis-presenter with full hardware cursor compositing).
         * Direct DRI3 DMA-BUF pass-through is intentionally gated off until Turnip presenter
         * exposes dmabuf=1 + LorieBuffer_waitFence + cursor plane overlay. */
        if (bw == 0 || bh == 0 || bw > 8192 || bh > 8192 || !desc->data) {
            pthread_mutex_unlock(&g_rstate.lock);
            LorieBuffer_release(buf);
            continue;
        }

        if (bw != ring_w || bh != ring_h || ring_fd[0] < 0 || ring_fd[1] < 0) {
            for (int k = 0; k < 2; k++) {
                if (ring_map[k]) { munmap(ring_map[k], ring_bytes); ring_map[k] = NULL; }
                if (ring_fd[k] >= 0) { close(ring_fd[k]); ring_fd[k] = -1; }
            }
            ring_w = bw;
            ring_h = bh;
            ring_bytes = (size_t)bw * (size_t)bh * 4u;
            ring_fd[0] = create_sealed_memfd("aegis_xlorie_0", ring_bytes, &ring_map[0]);
            ring_fd[1] = create_sealed_memfd("aegis_xlorie_1", ring_bytes, &ring_map[1]);
        }

        if (ring_fd[slot] < 0 || !ring_map[slot]) {
            pthread_mutex_unlock(&g_rstate.lock);
            LorieBuffer_release(buf);
            continue;
        }

        uint8_t *dst_px = (uint8_t *)ring_map[slot];
        const uint8_t *src_px = (const uint8_t *)desc->data;
        const size_t row_bytes = (size_t)bw * 4u;
        const size_t src_pitch = (size_t)bstride * 4u;
        if (src_pitch == row_bytes) {
            memcpy(dst_px, src_px, row_bytes * bh);
        } else {
            for (uint32_t y = 0; y < bh; y++) {
                memcpy(dst_px + (size_t)y * row_bytes, src_px + (size_t)y * src_pitch, row_bytes);
            }
        }
        /* Release X server lock IMMEDIATELY before cursor blend + socket I/O! */
        pthread_mutex_unlock(&g_rstate.lock);
        LorieBuffer_release(buf);

        composite_cursor_rgba((uint32_t *)dst_px, bw, bh, is_bgra);

        struct AegisDmabufMsg hdr = {
            .magic = AEGIS_DMABUF_MAGIC,
            .kind = AEGIS_DMABUF_KIND_MEMFD,
            .width = bw,
            .height = bh,
            .stride = (uint32_t)row_bytes,
            .format = is_bgra ? 1u : 0u,
            .offset = 0u,
        };
        if (send_dmabuf_frame(dmabuf_sock, &hdr, ring_fd[slot]) < 0) {
            close(dmabuf_sock);
            dmabuf_sock = -1;
            __atomic_store_n(&g_rstate.drawRequested, 1, __ATOMIC_RELEASE);
        } else {
            __atomic_fetch_add(&g_rstate.renderedFrames, 1, __ATOMIC_RELAXED);
            slot ^= 1;
        }
    }

    if (dmabuf_sock >= 0) close(dmabuf_sock);
    for (int k = 0; k < 2; k++) {
        if (ring_map[k]) munmap(ring_map[k], ring_bytes);
        if (ring_fd[k] >= 0) close(ring_fd[k]);
    }
    return NULL;
}

/* ============================================================================
 * Lorie Host Callbacks (Clean Headless Implementation, Zero JNI / Zero TCP)
 * ============================================================================ */

bool lorieStartRenderer(struct lorie_shared_server_state *shared, struct lorie_renderer_state **state) {
    g_shared = shared;
    memset(&g_rstate, 0, sizeof(g_rstate));
    pthread_mutex_init(&g_rstate.lock, NULL);
    pthread_mutex_init(&g_rstate.cursor.lock, NULL);
    g_rstate.surfaceAvailable = 1;
    g_rstate.cursor.visible = 1;
    __atomic_store_n(&g_rstate.drawRequested, 1, __ATOMIC_RELEASE);
    *state = &g_rstate;

    /* NOTE: Worker threads (g_bridge_thread & g_vsync_thread) are intentionally deferred
     * to aegis_xlorie_on_ready() (ddxReady()), strictly AFTER InitAndStartDevices() finishes
     * its single-threaded fork() + xkbcomp_main() without execve()! */
    /* Return true => legacyDrawing = TRUE => root pixmap backed by LORIEBUFFER_FD (memfd)! */
    return true;
}

void lorieWakeRenderer(void) {
    pthread_mutex_lock(&g_wake_mtx);
    g_wake_pending = true;
    if (g_wake_cond_init) {
        pthread_cond_signal(&g_wake_cond);
    }
    pthread_mutex_unlock(&g_wake_mtx);
}

void lorieRegisterBuffer(LorieBuffer *buffer) {
    if (!buffer) return;
    pthread_mutex_lock(&g_buf_mtx);
    for (int i = 0; i < MAX_REG_BUFFERS; i++) {
        if (g_reg_buffers[i] == buffer) {
            pthread_mutex_unlock(&g_buf_mtx);
            return;
        }
    }
    bool inserted = false;
    for (int i = 0; i < MAX_REG_BUFFERS; i++) {
        if (!g_reg_buffers[i]) {
            LorieBuffer_acquire(buffer);
            g_reg_buffers[i] = buffer;
            inserted = true;
            break;
        }
    }
    pthread_mutex_unlock(&g_buf_mtx);
    if (!inserted) {
        ALOGW("LorieBuffer registry full (%d slots); buffer dropped", MAX_REG_BUFFERS);
    }
    lorieWakeRenderer();
}

void lorieUnregisterBuffer(LorieBuffer *buffer) {
    if (!buffer) return;
    pthread_mutex_lock(&g_buf_mtx);
    for (int i = 0; i < MAX_REG_BUFFERS; i++) {
        if (g_reg_buffers[i] == buffer) {
            g_reg_buffers[i] = NULL;
            LorieBuffer_release(buffer);
            break;
        }
    }
    pthread_mutex_unlock(&g_buf_mtx);
}

bool lorieConnectionAlive(int fd) {
    (void)fd;
    return !atomic_load(&g_stop);
}

void lorieListenForKnocks(int port, const char *tag) {
    /* Deliberately disabled: zero TCP listening ports! */
    (void)port;
    (void)tag;
}

void lorieSendSharedServerState(int memfd) { (void)memfd; }
void lorieSendShownChanged(void) {}
void lorieSendSyncReply(uint32_t serial) { (void)serial; }
void lorieSendHeartbeat(void) {}
void lorieReportFatalError(const char *message) {
    ALOGE("Xlorie fatal error: %s", message ? message : "(null)");
}
void DDXNotifyFocusChanged(void) {}

/* Clipboard stubs (clipboard paste is handled by aegis-presenter XTEST / future extension) */
void lorieEnableClipboardSync(Bool enable) { (void)enable; }
void lorieSendClipboardData(const char *data) { (void)data; }
void lorieInitClipboard(void) {}
void lorieRequestClipboard(void) {}
void lorieHandleClipboardAnnounce(void) {}
void lorieHandleClipboardData(const char *data) { (void)data; }

/* Minimal self-contained evdev/us XKB fallback so Xlorie starts cleanly even on bare rootfs before xkeyboard-config is installed! */
static bool write_text_file(const char *path, const char *content) {
    FILE *f = fopen(path, "wb");
    if (!f) return false;
    size_t len = strlen(content);
    bool ok = (fwrite(content, 1, len, f) == len);
    fclose(f);
    return ok;
}

static bool create_builtin_xkb_dir(const char *base_dir) {
    char d[640], f[700];
    mkdir(base_dir, 0755);
    const char *subdirs[] = { "rules", "keycodes", "types", "compat", "symbols", "geometry" };
    for (int i = 0; i < 6; i++) {
        snprintf(d, sizeof(d), "%s/%s", base_dir, subdirs[i]);
        mkdir(d, 0755);
    }

    static const char *RULES_EVDEV =
        "! model = keycodes\n"
        "  *     = evdev\n"
        "! model = types\n"
        "  *     = complete\n"
        "! model = compat\n"
        "  *     = complete\n"
        "! model = symbols\n"
        "  *     = us\n"
        "! model = geometry\n"
        "  *     = pc(pc104)\n";

    static const char *GEOMETRY_PC =
        "default xkb_geometry \"pc104\" {\n"
        "  width = 470;\n"
        "  height = 180;\n"
        "};\n";

    static const char *KEYCODES_EVDEV =
        "default xkb_keycodes \"evdev\" {\n"
        "  minimum = 8;\n"
        "  maximum = 255;\n"
        "  <ESC> = 9;   <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13;\n"
        "  <AE05> = 14; <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18;\n"
        "  <AE10> = 19; <AE11> = 20; <AE12> = 21; <BKSP> = 22; <TAB> = 23;\n"
        "  <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28;\n"
        "  <AD06> = 29; <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33;\n"
        "  <AD11> = 34; <AD12> = 35; <RTRN> = 36; <LCTL> = 37; <AC01> = 38;\n"
        "  <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42; <AC06> = 43;\n"
        "  <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47; <AC11> = 48;\n"
        "  <TLDE> = 49; <LFSH> = 50; <BKSL> = 51; <AB01> = 52; <AB02> = 53;\n"
        "  <AB03> = 54; <AB04> = 55; <AB05> = 56; <AB06> = 57; <AB07> = 58;\n"
        "  <AB08> = 59; <AB09> = 60; <AB10> = 61; <RTSH> = 62; <LALT> = 64;\n"
        "  <SPCE> = 65; <CAPS> = 66; <FK01> = 67; <FK02> = 68; <FK03> = 69;\n"
        "  <FK04> = 70; <FK05> = 71; <FK06> = 72; <FK07> = 73; <FK08> = 74;\n"
        "  <FK09> = 75; <FK10> = 76; <FK11> = 95; <FK12> = 96; <RCTL> = 105;\n"
        "  <RALT> = 108; <HOME> = 110; <UP> = 111; <PGUP> = 112; <LEFT> = 113;\n"
        "  <RGHT> = 114; <END> = 115; <DOWN> = 116; <PGDN> = 117; <INS> = 118;\n"
        "  <DELE> = 119; <LWIN> = 133; <RWIN> = 134;\n"
        "};\n";

    static const char *TYPES_COMPLETE =
        "default xkb_types \"complete\" {\n"
        "  virtual_modifiers Alt, Meta, Super, Hyper, NumLock, ScrollLock, LevelThree;\n"
        "  type \"ONE_LEVEL\" {\n"
        "    modifiers = None;\n"
        "    map[None] = Level1;\n"
        "    level_name[Level1] = \"Any\";\n"
        "  };\n"
        "  type \"TWO_LEVEL\" {\n"
        "    modifiers = Shift;\n"
        "    map[Shift] = Level2;\n"
        "    level_name[Level1] = \"Base\";\n"
        "    level_name[Level2] = \"Shift\";\n"
        "  };\n"
        "  type \"ALPHABETIC\" {\n"
        "    modifiers = Shift+Lock;\n"
        "    map[Shift] = Level2;\n"
        "    map[Lock] = Level2;\n"
        "    level_name[Level1] = \"Base\";\n"
        "    level_name[Level2] = \"Caps\";\n"
        "  };\n"
        "};\n";

    static const char *COMPAT_COMPLETE =
        "default xkb_compatibility \"complete\" {\n"
        "  virtual_modifiers Alt, Meta, Super, Hyper, NumLock, ScrollLock, LevelThree;\n"
        "  interpret.repeat = False;\n"
        "  setMods.clearLocks = True;\n"
        "  interpret Caps_Lock+AnyOfOrNone(all) { action = LockMods(modifiers=Lock); };\n"
        "  interpret Shift_L+AnyOf(all) { action = SetMods(modifiers=Shift); };\n"
        "  interpret Shift_R+AnyOf(all) { action = SetMods(modifiers=Shift); };\n"
        "  interpret Control_L+AnyOf(all) { action = SetMods(modifiers=Control); };\n"
        "  interpret Control_R+AnyOf(all) { action = SetMods(modifiers=Control); };\n"
        "  interpret Alt_L+AnyOf(all) { action = SetMods(modifiers=Mod1); };\n"
        "  interpret Alt_R+AnyOf(all) { action = SetMods(modifiers=Mod1); };\n"
        "  interpret Super_L+AnyOf(all) { action = SetMods(modifiers=Mod4); };\n"
        "  interpret Super_R+AnyOf(all) { action = SetMods(modifiers=Mod4); };\n"
        "  interpret Any+AnyOf(all) { action = SetMods(modifiers=modMapMods); };\n"
        "};\n";

    static const char *SYMBOLS_US =
        "default xkb_symbols \"us\" {\n"
        "  name[Group1] = \"English (US)\";\n"
        "  key <ESC>  { [ Escape ] };\n"
        "  key <TLDE> { [ grave, asciitilde ] };\n"
        "  key <AE01> { [ 1, exclam ] };       key <AE02> { [ 2, at ] };\n"
        "  key <AE03> { [ 3, numbersign ] };   key <AE04> { [ 4, dollar ] };\n"
        "  key <AE05> { [ 5, percent ] };      key <AE06> { [ 6, asciicircum ] };\n"
        "  key <AE07> { [ 7, ampersand ] };    key <AE08> { [ 8, asterisk ] };\n"
        "  key <AE09> { [ 9, parenleft ] };    key <AE10> { [ 0, parenright ] };\n"
        "  key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
        "  key <BKSP> { [ BackSpace ] };       key <TAB>  { [ Tab, ISO_Left_Tab ] };\n"
        "  key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] };\n"
        "  key <AD04> { [ r, R ] }; key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] };\n"
        "  key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] }; key <AD09> { [ o, O ] };\n"
        "  key <AD10> { [ p, P ] }; key <AD11> { [ bracketleft, braceleft ] };\n"
        "  key <AD12> { [ bracketright, braceright ] }; key <RTRN> { [ Return ] };\n"
        "  key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] };\n"
        "  key <AC04> { [ f, F ] }; key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] };\n"
        "  key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] }; key <AC09> { [ l, L ] };\n"
        "  key <AC10> { [ semicolon, colon ] }; key <AC11> { [ apostrophe, quotedbl ] };\n"
        "  key <BKSL> { [ backslash, bar ] };\n"
        "  key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] };\n"
        "  key <AB04> { [ v, V ] }; key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] };\n"
        "  key <AB07> { [ m, M ] }; key <AB08> { [ comma, less ] };\n"
        "  key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
        "  key <SPCE> { [ space ] }; key <CAPS> { [ Caps_Lock ] };\n"
        "  key <LFSH> { [ Shift_L ] }; key <RTSH> { [ Shift_R ] };\n"
        "  key <LCTL> { [ Control_L ] }; key <RCTL> { [ Control_R ] };\n"
        "  key <LALT> { [ Alt_L ] }; key <RALT> { [ Alt_R ] };\n"
        "  key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
        "  key <FK01> { [ F1 ] };  key <FK02> { [ F2 ] };  key <FK03> { [ F3 ] };  key <FK04> { [ F4 ] };\n"
        "  key <FK05> { [ F5 ] };  key <FK06> { [ F6 ] };  key <FK07> { [ F7 ] };  key <FK08> { [ F8 ] };\n"
        "  key <FK09> { [ F9 ] };  key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
        "  key <HOME> { [ Home ] }; key <UP>   { [ Up ] };    key <PGUP> { [ Prior ] };\n"
        "  key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] }; key <END>  { [ End ] };\n"
        "  key <DOWN> { [ Down ] }; key <PGDN> { [ Next ] };  key <INS>  { [ Insert ] };\n"
        "  key <DELE> { [ Delete ] };\n"
        "  modifier_map Shift   { Shift_L, Shift_R };\n"
        "  modifier_map Lock    { Caps_Lock };\n"
        "  modifier_map Control { Control_L, Control_R };\n"
        "  modifier_map Mod1    { Alt_L, Alt_R };\n"
        "  modifier_map Mod4    { Super_L, Super_R };\n"
        "};\n";

    bool ok = true;
    snprintf(f, sizeof(f), "%s/rules/evdev", base_dir); ok &= write_text_file(f, RULES_EVDEV);
    snprintf(f, sizeof(f), "%s/keycodes/evdev", base_dir); ok &= write_text_file(f, KEYCODES_EVDEV);
    snprintf(f, sizeof(f), "%s/types/complete", base_dir); ok &= write_text_file(f, TYPES_COMPLETE);
    snprintf(f, sizeof(f), "%s/compat/complete", base_dir); ok &= write_text_file(f, COMPAT_COMPLETE);
    snprintf(f, sizeof(f), "%s/symbols/us", base_dir); ok &= write_text_file(f, SYMBOLS_US);
    snprintf(f, sizeof(f), "%s/geometry/pc", base_dir); ok &= write_text_file(f, GEOMETRY_PC);
    return ok;
}

static int aegis_bind_aux_socket(const char *aux_dir, const char *name) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int pn = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/%s", aux_dir, name);
    if (pn < 0 || (size_t)pn >= sizeof(addr.sun_path)) {
        ALOGW("%s path exceeds sun_path limit (%zu): %s", name, sizeof(addr.sun_path), aux_dir);
        return -1;
    }
    unlink(addr.sun_path);
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) != 0 ||
        chmod(addr.sun_path, 0600) != 0 ||
        listen(s, 4) != 0) {
        ALOGW("%s setup failed on %s: %s", name, addr.sun_path, strerror(errno));
        close(s);
        return -1;
    }
    return s;
}

/* Called from InitOutput.c ddxReady() strictly AFTER InitAndStartDevices() finishes XKB fork()! */
void aegis_xlorie_on_ready(void) {
    char sock_path[640];
    snprintf(sock_path, sizeof(sock_path), "%s/X11-unix/X%s", g_host_dir, g_display_num);
    (void)chmod(sock_path, 0666);

    int expected = 0;
    if (atomic_compare_exchange_strong(&g_bridge_started, &expected, 1)) {
        pthread_create(&g_bridge_thread, NULL, bridge_thread_fn, NULL);
        pthread_create(&g_vsync_thread, NULL, vsync_thread_fn, NULL);
        lorieWakeRenderer();
    }
    if (g_ctrl_sock_fd >= 0) {
        int ctrl_expected = 0;
        if (atomic_compare_exchange_strong(&g_ctrl_started, &ctrl_expected, 1)) {
            pthread_create(&g_ctrl_thread, NULL, aegis_ctrl_thread_fn, NULL);
        }
    }
    ALOGI("Xlorie ready on %s (%ux%u @ %uHz, %u DPI, DRI3+Present+XShm+XTEST+GLX, cursor=visible)",
          sock_path, atomic_load(&g_width), atomic_load(&g_height),
          atomic_load(&g_refresh_hz), atomic_load(&g_dpi));
}

int main(int argc, char **argv) {
    /* Security invariants: non-dumpable + auto-exit if parent aegisd died before or after prctl! */
    prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
    pid_t orig_ppid = getppid();
    prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    if (orig_ppid == 1 || getppid() != orig_ppid) _exit(1);

    /* Restrictive default umask; X11 socket X0 is explicitly chmod(0666) in aegis_xlorie_on_ready() */
    umask(0077);

    /* Initialize monotonic condvar BEFORE dix_main() invokes any Lorie callbacks */
    pthread_condattr_t cattr;
    pthread_condattr_init(&cattr);
    pthread_condattr_setclock(&cattr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_wake_cond, &cattr);
    pthread_condattr_destroy(&cattr);
    g_wake_cond_init = true;

    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, handle_term_signal);
    signal(SIGINT, handle_term_signal);

    const char *xkb_dir = NULL;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--host-dir") == 0 && i + 1 < argc) {
            snprintf(g_host_dir, sizeof(g_host_dir), "%s", argv[++i]);
        } else if (strcmp(argv[i], "--display") == 0 && i + 1 < argc) {
            const char *d = argv[++i];
            if (d[0] == ':') d++;
            snprintf(g_display_num, sizeof(g_display_num), "%s", d);
        } else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
            int v = atoi(argv[++i]);
            if (v >= 640 && v <= 3840) atomic_store(&g_width, (uint32_t)v);
        } else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
            int v = atoi(argv[++i]);
            if (v >= 360 && v <= 2560) atomic_store(&g_height, (uint32_t)v);
        } else if (strcmp(argv[i], "--refresh-hz") == 0 && i + 1 < argc) {
            int v = atoi(argv[++i]);
            if (v >= 30 && v <= 144) atomic_store(&g_refresh_hz, (uint32_t)v);
        } else if (strcmp(argv[i], "--dpi") == 0 && i + 1 < argc) {
            int v = atoi(argv[++i]);
            if (v < 72) v = 72;
            if (v > 384) v = 384;
            atomic_store(&g_dpi, (uint32_t)v);
        } else if (strcmp(argv[i], "--xkb-dir") == 0 && i + 1 < argc) {
            xkb_dir = argv[++i];
        }
    }

    if (g_host_dir[0] == '\0' || strlen(g_host_dir) >= 180) {
        fprintf(stderr, "Usage: aegis-xlorie --host-dir <dir(<180B)> [--display :0] [--width 1280] [--height 720] [--refresh-hz 120] [--dpi 96] [--xkb-dir <dir>]\n");
        return 2;
    }

    char x11_dir[600], x11_path[620], aux_dir[600];
    snprintf(x11_dir, sizeof(x11_dir), "%s/X11-unix", g_host_dir);
    snprintf(x11_path, sizeof(x11_path), "%s/X11-unix/X", g_host_dir);
    snprintf(aux_dir, sizeof(aux_dir), "%s/.xaux", g_host_dir);
    mkdir(x11_dir, 01777);
    chmod(x11_dir, 01777);
    mkdir(aux_dir, 0700);
    chmod(aux_dir, 0700);

    /* Keep Xorg temporary files & .X0-lock confined inside root-only 0700 .xaux! */
    setenv("TMPDIR", aux_dir, 1);

    /* Remove stale lock & socket from any crashed prior session */
    char old_sock[640], old_lock_aux[640], old_lock_host[640];
    snprintf(old_sock, sizeof(old_sock), "%s/X%s", x11_dir, g_display_num);
    snprintf(old_lock_aux, sizeof(old_lock_aux), "%s/.X%s-lock", aux_dir, g_display_num);
    snprintf(old_lock_host, sizeof(old_lock_host), "%s/.X%s-lock", g_host_dir, g_display_num);
    unlink(old_sock);
    unlink(old_lock_aux);
    unlink(old_lock_host);

    xtrans_unix_dir_x11 = strdup(x11_dir);
    xtrans_unix_path_x11 = strdup(x11_path);
    xtrans_unix_dir_xim = strdup(aux_dir);
    xtrans_unix_path_xim = strdup(aux_dir);
    xtrans_unix_dir_fs = strdup(aux_dir);
    xtrans_unix_path_fs = strdup(aux_dir);
    xtrans_unix_dir_ice = strdup(aux_dir);
    xtrans_unix_path_ice = strdup(aux_dir);

    /* Cap XkbBaseDirectory strictly < 200 bytes to guard upstream xserver.patch buf2[256] */
    if (xkb_dir && strlen(xkb_dir) < 200 && access(xkb_dir, R_OK) == 0) {
        setenv("XKB_CONFIG_ROOT", xkb_dir, 1);
        XkbBaseDirectory = strdup(xkb_dir);
    } else {
        char builtin_xkb[640];
        snprintf(builtin_xkb, sizeof(builtin_xkb), "%s/xkb", aux_dir);
        if (strlen(builtin_xkb) < 200 && create_builtin_xkb_dir(builtin_xkb)) {
            setenv("XKB_CONFIG_ROOT", builtin_xkb, 1);
            XkbBaseDirectory = strdup(builtin_xkb);
            ALOGI("Using built-in self-contained evdev/us XKB fallback at %s", builtin_xkb);
        }
    }

    g_vsync_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    g_resize_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    g_ctrl_sock_fd = aegis_ctrl_bind_socket(aux_dir);
    g_input_sock_fd = aegis_bind_aux_socket(aux_dir, "input.sock");
    g_evdev_sock_fd = aegis_bind_aux_socket(aux_dir, "evdev.sock");
    aegis_xlorie_set_vsync_fd(g_vsync_efd);
    aegis_xlorie_set_resize_fd(g_resize_efd);
    aegis_xlorie_set_input_fd(g_input_sock_fd);
    aegis_xlorie_set_evdev_fd(g_evdev_sock_fd);
    aegis_xlorie_set_dpi(atomic_load(&g_dpi));
    aegis_xlorie_set_initial_mode(atomic_load(&g_width), atomic_load(&g_height), atomic_load(&g_refresh_hz));

    char disp_arg[24];
    snprintf(disp_arg, sizeof(disp_arg), ":%s", g_display_num);

    char *xargv[] = {
        (char *)"Xlorie",
        disp_arg,
        (char *)"-nolisten",
        (char *)"tcp",
        (char *)"-ac",
        (char *)"-noreset",
        (char *)"-legacy-drawing",
        NULL,
    };
    int xargc = 7;

    int rc = dix_main(xargc, xargv, (char *[]){ NULL });

    atomic_store(&g_stop, 1);
    lorieWakeRenderer();
    if (atomic_load(&g_ctrl_started)) {
        pthread_join(g_ctrl_thread, NULL);
    }
    if (atomic_load(&g_bridge_started)) {
        pthread_join(g_vsync_thread, NULL);
        pthread_join(g_bridge_thread, NULL);
    }
    if (g_evdev_sock_fd >= 0) close(g_evdev_sock_fd);
    if (g_input_sock_fd >= 0) close(g_input_sock_fd);
    if (g_ctrl_sock_fd >= 0) close(g_ctrl_sock_fd);
    char clean_sock[640];
    const char *aux_socks[] = { "evdev.sock", "input.sock", "ctrl.sock" };
    for (int i = 0; i < 3; i++) {
        snprintf(clean_sock, sizeof(clean_sock), "%s/%s", aux_dir, aux_socks[i]);
        unlink(clean_sock);
    }
    if (g_resize_efd >= 0) close(g_resize_efd);
    if (g_vsync_efd >= 0) close(g_vsync_efd);
    return rc;
}
