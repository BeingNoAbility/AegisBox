/*
 * Wire-level X11 Clipboard Selection Owner (zero libX11 dependency).
 * Uses a dedicated AF_UNIX X11 connection (separate from X11TestClient so replies never
 * interleave) and a cleanly-joinable background thread serving CLIPBOARD + PRIMARY
 * SelectionRequest events for GTK, Qt, Chromium, Firefox, xterm, xfce4-terminal, and xclip.
 */
#pragma once

#include <stdint.h>

#include <atomic>
#include <mutex>
#include <string>
#include <thread>

class X11ClipboardClient {
public:
    ~X11ClipboardClient();

    void start(const std::string &sock_path);
    void set_clipboard(std::string utf8_text);
    void stop();

private:
    void worker_loop();
    bool ensure_connected();
    void close_x11();
    bool intern_atom(const char *name, uint32_t &out_atom);
    bool create_owner_window();
    bool claim_selection(uint32_t selection_atom);
    void handle_selection_request(const uint8_t ev[32]);
    bool send_change_property(
        uint32_t requestor,
        uint32_t property,
        uint32_t type,
        uint8_t format,
        const void *data,
        uint32_t data_bytes,
        uint32_t num_items);
    bool send_selection_notify(
        uint32_t time,
        uint32_t requestor,
        uint32_t selection,
        uint32_t target,
        uint32_t property);
    void wake_worker();

    std::string sock_path_;
    std::mutex mtx_;
    std::string clipboard_text_;
    uint64_t desired_gen_ = 0;

    std::atomic<bool> stop_flag_{false};
    int wake_rd_ = -1;
    int wake_wr_ = -1;
    std::thread worker_;

    /* Worker-thread-only X11 connection state */
    int xfd_ = -1;
    uint32_t root_window_ = 0;
    uint32_t owner_window_ = 0;
    uint32_t max_req_bytes_ = 65535u * 4u;
    bool bigreq_enabled_ = false;
    uint32_t atom_clipboard_ = 0;
    uint32_t atom_primary_ = 1; /* Predefined XA_PRIMARY = 1 */
    uint32_t atom_utf8_string_ = 0;
    uint32_t atom_targets_ = 0;
    uint32_t atom_string_ = 31; /* Predefined XA_STRING = 31 */
    uint32_t atom_text_ = 0;
    uint32_t atom_text_plain_utf8_ = 0;
};
