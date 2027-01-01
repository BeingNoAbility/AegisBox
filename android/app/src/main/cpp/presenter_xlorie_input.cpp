/*
 * Persistent AF_UNIX XI2 input client from aegis-presenter -> headless Xlorie (<host_dir>/.xaux/input.sock).
 */

#include "presenter_xlorie_input.h"
#include "presenter_x11.h"

#include <errno.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <chrono>

static_assert(sizeof(AegisSmoothScroll) == 8, "AegisSmoothScroll wire size mismatch");
static_assert(sizeof(AegisTouchEvent) == 16, "AegisTouchEvent wire size mismatch");
static_assert(sizeof(AegisStylusEvent) == 20, "AegisStylusEvent wire size mismatch");

namespace {

constexpr int64_t kReconnectBackoffMs = 250;
constexpr int kMaxFallbackClicksPerEvent = 16;

int64_t steady_now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

void emit_fallback_axis(int32_t &accum, int32_t delta, uint32_t neg_btn, uint32_t pos_btn,
                        X11TestClient &x11) {
    int64_t next = static_cast<int64_t>(accum) + static_cast<int64_t>(delta);
    if (next > 1000000) next = 1000000;
    if (next < -1000000) next = -1000000;
    accum = static_cast<int32_t>(next);

    int emitted = 0;
    while (accum >= 1000 && emitted < kMaxFallbackClicksPerEvent) {
        accum -= 1000;
        x11.inject_button(pos_btn, true);
        x11.inject_button(pos_btn, false);
        emitted++;
    }
    while (accum <= -1000 && emitted < kMaxFallbackClicksPerEvent) {
        accum += 1000;
        x11.inject_button(neg_btn, true);
        x11.inject_button(neg_btn, false);
        emitted++;
    }
    if (emitted >= kMaxFallbackClicksPerEvent) {
        accum = 0;
    }
}

} // namespace

XlorieInputClient::~XlorieInputClient() {
    send_touch_cancel_all();
    disconnect();
}

void XlorieInputClient::set_socket_path(const std::string &path) {
    std::lock_guard<std::mutex> lk(mtx_);
    sock_path_ = path;
}

void XlorieInputClient::disconnect() {
    std::lock_guard<std::mutex> lk(mtx_);
    close_locked();
}

void XlorieInputClient::close_locked() {
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
}

bool XlorieInputClient::ensure_connected_locked() {
    if (fd_ >= 0) return true;
    if (sock_path_.empty()) return false;

    int64_t now = steady_now_ms();
    if (last_connect_fail_ms_ > 0 && (now - last_connect_fail_ms_) < kReconnectBackoffMs) {
        return false;
    }

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sock_path_.size() >= sizeof(addr.sun_path)) {
        last_connect_fail_ms_ = now;
        return false;
    }
    memcpy(addr.sun_path, sock_path_.c_str(), sock_path_.size() + 1);

    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) {
        last_connect_fail_ms_ = now;
        return false;
    }

    struct timeval tv{0, 200'000};
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    if (connect(s, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0) {
        close(s);
        last_connect_fail_ms_ = now;
        return false;
    }

    fd_ = s;
    last_connect_fail_ms_ = 0;
    return true;
}

bool XlorieInputClient::write_all_nosig_locked(const void *buf, size_t len) {
    const uint8_t *p = static_cast<const uint8_t *>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd_, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool XlorieInputClient::send_frame_locked(uint32_t type, const void *payload, uint32_t len, bool allow_connect) {
    if (fd_ < 0 && (!allow_connect || !ensure_connected_locked())) {
        return false;
    }

    uint8_t frame[sizeof(AegisDisplayHdr) + 64];
    if (len > 64u) return false;
    AegisDisplayHdr hdr{type, len};
    memcpy(frame, &hdr, sizeof(hdr));
    if (len > 0 && payload) {
        memcpy(frame + sizeof(hdr), payload, len);
    }
    const size_t total = sizeof(hdr) + len;

    if (write_all_nosig_locked(frame, total)) {
        return true;
    }

    /* Peer closed or EPIPE: reconnect once immediately and retry */
    close_locked();
    if (!allow_connect) return false;
    last_connect_fail_ms_ = 0;
    if (!ensure_connected_locked()) return false;
    if (write_all_nosig_locked(frame, total)) {
        return true;
    }
    close_locked();
    last_connect_fail_ms_ = steady_now_ms();
    return false;
}

void XlorieInputClient::notify_pointer_move() {
    if (!cursor_hidden_by_touch_.load(std::memory_order_acquire)) {
        return;
    }
    if (!cursor_hidden_by_touch_.exchange(false, std::memory_order_acq_rel)) {
        return;
    }
    std::lock_guard<std::mutex> lk(mtx_);
    (void)send_frame_locked(AEGIS_DMSG_SHOW_CURSOR, nullptr, 0u, true);
}

void XlorieInputClient::send_smooth_scroll(int32_t dx_1000, int32_t dy_1000, X11TestClient &x11_fallback) {
    if (dx_1000 == 0 && dy_1000 == 0) return;

    AegisSmoothScroll msg{dx_1000, dy_1000};
    bool sent = false;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        sent = send_frame_locked(AEGIS_DMSG_SMOOTH_SCROLL, &msg, sizeof(msg), true);
        if (sent) {
            fallback_accum_x_ = 0;
            fallback_accum_y_ = 0;
            cursor_hidden_by_touch_.store(false, std::memory_order_release);
            return;
        }
        emit_fallback_axis(fallback_accum_x_, dx_1000, 6u, 7u, x11_fallback);
        emit_fallback_axis(fallback_accum_y_, dy_1000, 4u, 5u, x11_fallback);
    }
}

bool XlorieInputClient::send_touch_event(const AegisTouchEvent &ev) {
    std::lock_guard<std::mutex> lk(mtx_);
    bool ok = send_frame_locked(AEGIS_DMSG_TOUCH_EVENT, &ev, sizeof(ev), true);
    if (ok && ev.phase == AEGIS_TOUCH_BEGIN) {
        cursor_hidden_by_touch_.store(true, std::memory_order_release);
    }
    return ok;
}

bool XlorieInputClient::send_stylus_event(const AegisStylusEvent &ev) {
    std::lock_guard<std::mutex> lk(mtx_);
    bool ok = send_frame_locked(AEGIS_DMSG_STYLUS_EVENT, &ev, sizeof(ev), true);
    if (ok) {
        cursor_hidden_by_touch_.store(false, std::memory_order_release);
    }
    return ok;
}

void XlorieInputClient::send_touch_cancel_all() {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ < 0) return;
    AegisTouchEvent cancel{};
    cancel.touch_id = 0u;
    cancel.phase = AEGIS_TOUCH_CANCEL_ALL;
    (void)send_frame_locked(AEGIS_DMSG_TOUCH_EVENT, &cancel, sizeof(cancel), false);
}
