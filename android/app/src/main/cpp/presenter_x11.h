/*
 * Wire-level X11 + XTEST input injection client (zero libX11 dependency).
 * Connects to <host_dir>/X11-unix/X0 (container /tmp/.X11-unix/X0) and injects
 * MotionNotify, ButtonPress/Release, and KeyPress/Release (including dynamic Unicode KeySym mapping).
 */
#pragma once

#include <stdint.h>

#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>

class X11TestClient {
public:
    ~X11TestClient();

    void set_socket_path(const std::string &path);
    bool ensure_connected();
    void disconnect();

    void inject_motion(int32_t x, int32_t y);
    void inject_button(uint32_t button, bool pressed);
    void inject_key(uint32_t code, bool pressed, bool is_keysym);

private:
    std::string sock_path_;
    std::mutex mtx_;
    int fd_ = -1;
    uint32_t root_window_ = 0;
    uint8_t min_keycode_ = 8;
    uint8_t max_keycode_ = 255;
    uint8_t xtest_opcode_ = 0;
    uint8_t shift_keycode_ = 50;
    static constexpr size_t kUnicodeRingSize = 8;
    uint8_t unicode_scratch_keycodes_[kUnicodeRingSize] = {};
    uint32_t unicode_slot_keysyms_[kUnicodeRingSize] = {};
    size_t unicode_scratch_count_ = 0;
    size_t unicode_scratch_cursor_ = 0;
    bool unicode_ring_wrapped_ = false;
    uint8_t last_unicode_keycode_ = 0;
    std::unordered_map<uint32_t, std::pair<uint8_t, bool>> keysym_map_;

    void bind_unicode_keycode_locked(uint8_t keycode, uint32_t keysym);
    void sync_x11_locked();
    void send_fake_input_locked(uint8_t ev_type, uint8_t detail, int16_t rx, int16_t ry);
    bool connect_locked();
};
