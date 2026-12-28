/*
 * Shared framing, socket I/O, constant-time auth, and logging helpers for aegis-presenter.
 */
#pragma once

#include <android/log.h>
#include <errno.h>
#include <stdint.h>
#include <unistd.h>

#include <atomic>
#include <mutex>

#include "aegis_display_proto.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "aegis-presenter", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "aegis-presenter", __VA_ARGS__)

extern std::atomic<bool> g_stop;

inline bool read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = static_cast<uint8_t *>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

inline bool write_exact(int fd, const void *buf, size_t len) {
    const uint8_t *p = static_cast<const uint8_t *>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

inline bool constant_time_eq(const char *a, const char *b, size_t n) {
    uint8_t diff = 0;
    for (size_t i = 0; i < n; i++) {
        diff |= static_cast<uint8_t>(a[i] ^ b[i]);
    }
    return diff == 0;
}

inline bool send_packet(int fd, std::mutex &mtx, uint32_t type, const void *payload, uint32_t len) {
    std::lock_guard<std::mutex> lk(mtx);
    AegisDisplayHdr hdr{type, len};
    if (!write_exact(fd, &hdr, sizeof(hdr))) return false;
    if (len > 0 && payload) {
        if (!write_exact(fd, payload, len)) return false;
    }
    return true;
}
