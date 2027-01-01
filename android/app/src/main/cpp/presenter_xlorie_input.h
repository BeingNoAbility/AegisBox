/*
 * Persistent AF_UNIX XI2 input client from aegis-presenter -> headless Xlorie (<host_dir>/.xaux/input.sock).
 * Handles Tier 1 smooth scroll (with XTEST discrete wheel fallback), Tier 2 multi-touch,
 * Tier 3 stylus, lazy cursor-restore notifications, guaranteed touch-cancel cleanup on shutdown,
 * and a dedicated FD-owner RX thread forwarding CURSOR_POS / EVDEV_RELEASED events from Xlorie.
 */
#pragma once

#include <stdint.h>

#include <atomic>
#include <functional>
#include <mutex>
#include <string>
#include <thread>

#include "aegis_display_proto.h"

class X11TestClient;

class XlorieInputClient {
public:
    ~XlorieInputClient();

    void set_socket_path(const std::string &path);

    /* Starts the sole FD-owner RX/connect thread for input.sock. */
    void start_rx(std::function<void(int32_t, int32_t)> on_cursor_pos,
                  std::function<void(uint8_t)> on_evdev_released);

    /* Stops the RX thread cleanly after cancelling touches and shutting down input.sock. */
    void stop();

    /* Restores Xlorie cursor ONLY when transitioning from touch back to pointer motion. */
    void notify_pointer_move();

    /* Sends XI2 smooth scroll over input.sock, falling back to accumulated XTEST buttons 4/5/6/7. */
    void send_smooth_scroll(int32_t dx_1000, int32_t dy_1000, X11TestClient &x11_fallback);

    /* Sends XI2 touch event over input.sock; safely no-ops when unavailable. */
    bool send_touch_event(const AegisTouchEvent &ev);

    /* Sends XI2 stylus event over input.sock; safely no-ops when unavailable. */
    bool send_stylus_event(const AegisStylusEvent &ev);

    /* Flushes all active touch points in Xlorie if currently connected (prevents stuck grabs). */
    void send_touch_cancel_all();

private:
    std::string sock_path_;
    std::mutex mtx_;
    int fd_ = -1;
    int32_t fallback_accum_x_ = 0;
    int32_t fallback_accum_y_ = 0;
    std::atomic<bool> cursor_hidden_by_touch_{false};
    std::atomic<bool> stop_{false};
    std::thread rx_thread_;
    std::function<void(int32_t, int32_t)> on_cursor_pos_;
    std::function<void(uint8_t)> on_evdev_released_;

    int connect_once();
    void rx_loop();
    bool send_frame_locked(uint32_t type, const void *payload, uint32_t len);
    bool write_all_nosig_locked(const void *buf, size_t len);
};
