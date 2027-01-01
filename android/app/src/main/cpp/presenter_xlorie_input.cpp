/*
 * Persistent AF_UNIX XI2 input client from aegis-presenter -> headless Xlorie (<host_dir>/.xaux/input.sock).
 * Dedicated rx_thread_ is the SOLE owner of connect() and close(fd_), eliminating FD races while
 * forwarding zero-blocking CURSOR_POS and EVDEV_RELEASED events from Xlorie back to the presenter.
 */

#include "presenter_xlorie_input.h"
#include "presenter_x11.h"

#include <errno.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <chrono>
#include <utility>

static_assert(sizeof(AegisSmoothScroll) == 8, "AegisSmoothScroll wire size mismatch");
static_assert(sizeof(AegisTouchEvent) == 16, "AegisTouchEvent wire size mismatch");
static_assert(sizeof(AegisStylusEvent) == 20, "AegisStylusEvent wire size mismatch");
static_assert(sizeof(AegisPointerMove) == 8, "AegisPointerMove wire size mismatch");
static_assert(sizeof(AegisEvdevReleased) == 4, "AegisEvdevReleased wire size mismatch");

namespace {

constexpr int kReconnectBackoffSteps = 10;
constexpr int kReconnectStepMs = 25; /* 10 * 25ms = 250ms backoff with responsive stop() */
constexpr int kMaxFallbackClicksPerEvent = 16;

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
    stop();
}

void XlorieInputClient::set_socket_path(const std::string &path) {
    std::lock_guard<std::mutex> lk(mtx_);
    sock_path_ = path;
}

void XlorieInputClient::start_rx(std::function<void(int32_t, int32_t)> on_cursor_pos,
                                 std::function<void(uint8_t)> on_evdev_released) {
    stop();
    on_cursor_pos_ = std::move(on_cursor_pos);
    on_evdev_released_ = std::move(on_evdev_released);
    stop_.store(false, std::memory_order_release);
    rx_thread_ = std::thread(&XlorieInputClient::rx_loop, this);
}

void XlorieInputClient::stop() {
    stop_.store(true, std::memory_order_release);
    send_touch_cancel_all();
    {
        std::lock_guard<std::mutex> lk(mtx_);
        if (fd_ >= 0) {
            shutdown(fd_, SHUT_RDWR);
        }
    }
    if (rx_thread_.joinable()) {
        rx_thread_.join();
    }
}

int XlorieInputClient::connect_once() {
    std::string path;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        path = sock_path_;
    }
    if (path.empty()) return -1;

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (path.size() >= sizeof(addr.sun_path)) {
        return -1;
    }
    memcpy(addr.sun_path, path.c_str(), path.size() + 1);

    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;

    struct timeval tv{0, 200'000};
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    if (connect(s, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0) {
        close(s);
        return -1;
    }
    return s;
}

void XlorieInputClient::rx_loop() {
    uint8_t rx_buf[1024];
    while (!stop_.load(std::memory_order_acquire)) {
        int cur_fd = connect_once();
        if (cur_fd < 0) {
            for (int i = 0; i < kReconnectBackoffSteps && !stop_.load(std::memory_order_acquire); i++) {
                std::this_thread::sleep_for(std::chrono::milliseconds(kReconnectStepMs));
            }
            continue;
        }
        {
            std::lock_guard<std::mutex> lk(mtx_);
            if (stop_.load(std::memory_order_acquire)) {
                close(cur_fd);
                break;
            }
            fd_ = cur_fd;
        }

        size_t rx_len = 0;
        while (!stop_.load(std::memory_order_acquire)) {
            struct pollfd pfd{cur_fd, POLLIN, 0};
            int pr = poll(&pfd, 1, 50);
            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pr == 0) continue;
            if ((pfd.revents & (POLLERR | POLLNVAL)) != 0) break;
            if ((pfd.revents & (POLLIN | POLLHUP)) == 0) continue;

            if (rx_len >= sizeof(rx_buf)) break;
            ssize_t n = recv(cur_fd, rx_buf + rx_len, sizeof(rx_buf) - rx_len, MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
                break;
            }
            if (n == 0) break;
            rx_len += static_cast<size_t>(n);

            size_t off = 0;
            bool proto_err = false;
            while (rx_len - off >= sizeof(AegisDisplayHdr)) {
                AegisDisplayHdr hdr{};
                memcpy(&hdr, rx_buf + off, sizeof(hdr));
                if (hdr.payload_len > 256u) {
                    proto_err = true;
                    break;
                }
                const size_t total = sizeof(hdr) + static_cast<size_t>(hdr.payload_len);
                if (rx_len - off < total) break;
                const uint8_t *payload = rx_buf + off + sizeof(hdr);
                if (hdr.type == AEGIS_DMSG_CURSOR_POS &&
                    hdr.payload_len == sizeof(AegisPointerMove) &&
                    on_cursor_pos_) {
                    AegisPointerMove mv{};
                    memcpy(&mv, payload, sizeof(mv));
                    on_cursor_pos_(mv.x, mv.y);
                } else if (hdr.type == AEGIS_DMSG_EVDEV_RELEASED &&
                           hdr.payload_len == sizeof(AegisEvdevReleased) &&
                           on_evdev_released_) {
                    AegisEvdevReleased rel{};
                    memcpy(&rel, payload, sizeof(rel));
                    on_evdev_released_(rel.reason);
                }
                off += total;
            }
            if (proto_err) break;
            if (off > 0) {
                if (off < rx_len) {
                    memmove(rx_buf, rx_buf + off, rx_len - off);
                }
                rx_len -= off;
            }
        }

        {
            std::lock_guard<std::mutex> lk(mtx_);
            if (fd_ == cur_fd) {
                fd_ = -1;
            }
            close(cur_fd);
        }
        if (!stop_.load(std::memory_order_acquire)) {
            for (int i = 0; i < kReconnectBackoffSteps && !stop_.load(std::memory_order_acquire); i++) {
                std::this_thread::sleep_for(std::chrono::milliseconds(kReconnectStepMs));
            }
        }
    }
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

bool XlorieInputClient::send_frame_locked(uint32_t type, const void *payload, uint32_t len) {
    if (fd_ < 0 || len > 64u) {
        return false;
    }

    uint8_t frame[sizeof(AegisDisplayHdr) + 64];
    AegisDisplayHdr hdr{type, len};
    memcpy(frame, &hdr, sizeof(hdr));
    if (len > 0 && payload) {
        memcpy(frame + sizeof(hdr), payload, len);
    }
    const size_t total = sizeof(hdr) + len;

    if (write_all_nosig_locked(frame, total)) {
        return true;
    }

    /* Never close(fd_) from a writer thread: shutdown() wakes rx_thread_ cleanly to close & reopen! */
    shutdown(fd_, SHUT_RDWR);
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
    (void)send_frame_locked(AEGIS_DMSG_SHOW_CURSOR, nullptr, 0u);
}

void XlorieInputClient::send_smooth_scroll(int32_t dx_1000, int32_t dy_1000, X11TestClient &x11_fallback) {
    if (dx_1000 == 0 && dy_1000 == 0) return;

    AegisSmoothScroll msg{dx_1000, dy_1000};
    std::lock_guard<std::mutex> lk(mtx_);
    if (send_frame_locked(AEGIS_DMSG_SMOOTH_SCROLL, &msg, sizeof(msg))) {
        fallback_accum_x_ = 0;
        fallback_accum_y_ = 0;
        cursor_hidden_by_touch_.store(false, std::memory_order_release);
        return;
    }
    emit_fallback_axis(fallback_accum_x_, dx_1000, 6u, 7u, x11_fallback);
    emit_fallback_axis(fallback_accum_y_, dy_1000, 4u, 5u, x11_fallback);
}

bool XlorieInputClient::send_touch_event(const AegisTouchEvent &ev) {
    std::lock_guard<std::mutex> lk(mtx_);
    bool ok = send_frame_locked(AEGIS_DMSG_TOUCH_EVENT, &ev, sizeof(ev));
    if (ok && ev.phase == AEGIS_TOUCH_BEGIN) {
        cursor_hidden_by_touch_.store(true, std::memory_order_release);
    }
    return ok;
}

bool XlorieInputClient::send_stylus_event(const AegisStylusEvent &ev) {
    std::lock_guard<std::mutex> lk(mtx_);
    bool ok = send_frame_locked(AEGIS_DMSG_STYLUS_EVENT, &ev, sizeof(ev));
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
    (void)send_frame_locked(AEGIS_DMSG_TOUCH_EVENT, &cancel, sizeof(cancel));
}
