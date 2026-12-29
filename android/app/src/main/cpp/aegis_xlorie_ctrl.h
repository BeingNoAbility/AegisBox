/*
 * AegisBox Headless Xlorie Control Socket (<host_dir>/.xaux/ctrl.sock) & RandR Hot-Resize Bridge.
 * Included by aegis_xlorie_main.c after atomic display globals (g_stop, g_width, g_height, g_refresh_hz, g_dpi).
 */
#pragma once

#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

static pthread_mutex_t g_ctrl_mtx = PTHREAD_MUTEX_INITIALIZER;
static uint32_t g_pending_w = 0;
static uint32_t g_pending_h = 0;
static uint32_t g_pending_hz = 0;
static uint32_t g_pending_dpi = 0;
static bool g_pending_resize = false;

static int g_ctrl_sock_fd = -1;
static int g_resize_efd = -1;
static pthread_t g_ctrl_thread;
static atomic_int g_ctrl_started = 0;

/* Invoked safely on Xorg main thread from InitOutput.c aegisResizeNotifyCallback(). */
bool aegis_xlorie_take_pending_resize(uint32_t *w, uint32_t *h, uint32_t *hz, uint32_t *dpi) {
    pthread_mutex_lock(&g_ctrl_mtx);
    if (!g_pending_resize) {
        pthread_mutex_unlock(&g_ctrl_mtx);
        return false;
    }
    if (w) *w = g_pending_w;
    if (h) *h = g_pending_h;
    if (hz) *hz = g_pending_hz;
    if (dpi) *dpi = g_pending_dpi;
    g_pending_resize = false;
    pthread_mutex_unlock(&g_ctrl_mtx);
    return true;
}

static int aegis_ctrl_bind_socket(const char *aux_dir) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int pn = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/ctrl.sock", aux_dir);
    if (pn < 0 || (size_t)pn >= sizeof(addr.sun_path)) {
        ALOGW("ctrl.sock path exceeds sun_path limit (%zu): %s", sizeof(addr.sun_path), aux_dir);
        return -1;
    }
    unlink(addr.sun_path);

    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) {
        ALOGW("socket(ctrl.sock) failed: %s", strerror(errno));
        return -1;
    }
    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        ALOGW("bind(%s) failed: %s", addr.sun_path, strerror(errno));
        close(s);
        return -1;
    }
    (void)chmod(addr.sun_path, 0600);
    if (listen(s, 4) != 0) {
        ALOGW("listen(%s) failed: %s", addr.sun_path, strerror(errno));
        close(s);
        return -1;
    }
    return s;
}

static bool aegis_ctrl_read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t r = recv(fd, p + got, len - got, 0);
        if (r < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (r == 0) return false;
        got += (size_t)r;
    }
    return true;
}

static void *aegis_ctrl_thread_fn(void *arg) {
    (void)arg;
    while (!atomic_load(&g_stop) && g_ctrl_sock_fd >= 0) {
        struct pollfd pfd = { .fd = g_ctrl_sock_fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, 250);
        if (pr <= 0) {
            if (pr < 0 && errno != EINTR) break;
            continue;
        }
        if ((pfd.revents & POLLIN) == 0) continue;

        int cfd = accept4(g_ctrl_sock_fd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) continue;

        /* Enforce root-only peer (aegisd) on top of 0700 .xaux + 0600 ctrl.sock */
        struct ucred cred = {0};
        socklen_t clen = sizeof(cred);
        if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 || cred.uid != 0) {
            ALOGW("Rejected non-root ctrl.sock peer uid=%u", cred.uid);
            close(cfd);
            continue;
        }

        struct timeval tv = { 1, 0 };
        setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

        uint32_t pkt[4] = { 0, 0, 0, 0 };
        bool ok = aegis_ctrl_read_exact(cfd, pkt, sizeof(pkt));
        close(cfd);
        if (!ok) continue;

        uint32_t w = pkt[0];
        uint32_t h = pkt[1];
        uint32_t hz = pkt[2];
        uint32_t dpi = pkt[3];
        uint64_t pixels = (uint64_t)w * (uint64_t)h;
        if (w < 640u || w > 3840u || h < 360u || h > 2560u || pixels > 8300000ULL ||
            hz < 30u || hz > 144u || dpi < 72u || dpi > 384u) {
            ALOGW("Rejected out-of-bounds ctrl.sock resize: %ux%u @ %uHz (%u DPI)", w, h, hz, dpi);
            continue;
        }

        pthread_mutex_lock(&g_ctrl_mtx);
        g_pending_w = w;
        g_pending_h = h;
        g_pending_hz = hz;
        g_pending_dpi = dpi;
        g_pending_resize = true;
        pthread_mutex_unlock(&g_ctrl_mtx);

        atomic_store(&g_width, w);
        atomic_store(&g_height, h);
        atomic_store(&g_refresh_hz, hz);
        atomic_store(&g_dpi, dpi);

        if (g_resize_efd >= 0) {
            uint64_t one = 1;
            ssize_t wr = write(g_resize_efd, &one, sizeof(one));
            (void)wr;
        }
        ALOGI("Queued RandR hot-resize: %ux%u @ %uHz (%u DPI)", w, h, hz, dpi);
    }
    return NULL;
}
