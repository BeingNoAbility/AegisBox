/*
 * Wire-level X11 Clipboard Bridge (zero libX11 dependency).
 * Uses a dedicated AF_UNIX X11 connection (separate from X11TestClient so replies never
 * interleave) and a cleanly-joinable background thread providing:
 *   1. Android -> Linux: CLIPBOARD + PRIMARY Selection Owner (GTK/Qt/Chromium/Firefox/xclip).
 *   2. Linux -> Android (opt-in): XFIXES CLIPBOARD-only listener + non-blocking TARGETS + INCR
 *      state machine with password-manager hint blocking and 250ms coalescing throttle.
 */
#pragma once

#include <stddef.h>
#include <stdint.h>

#include <atomic>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

class X11ClipboardClient {
public:
    using RemoteClipboardCallback = std::function<void(const uint8_t *data, size_t len)>;

    ~X11ClipboardClient();

    void start(const std::string &sock_path, RemoteClipboardCallback on_remote_clip = {});
    void set_clipboard(std::string utf8_text);
    void set_sync_enabled(bool enabled);
    void stop();

private:
    enum class RecvState : uint8_t {
        Idle = 0,
        WaitTargetsNotify,
        WaitTargetsProp,
        WaitDataNotify,
        WaitDataProp,
        WaitIncrChunk,
        WaitIncrProp,
    };

    static void scrub_string(std::string &s);
    static void scrub_bytes(void *ptr, size_t len);
    static int64_t steady_now_ms();

    void worker_loop();
    bool ensure_connected();
    void close_x11();
    bool send_x11_req(const void *buf, size_t len);
    bool read_x11_reply_body(uint32_t extra_words, std::vector<uint8_t> &out, bool &truncated);
    bool read_sync_reply(uint8_t rep[32]);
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

    /* Linux -> Android XFIXES + INCR non-blocking receiver (presenter_clipboard_recv.cpp) */
    bool init_xfixes();
    bool send_convert_selection(uint32_t target_atom);
    bool send_get_property(uint32_t long_len);
    bool send_delete_property();
    void reset_recv_state();
    void abort_recv(bool delete_prop);
    void start_targets_fetch(int64_t now_ms);
    void handle_xfixes_selection_notify(const uint8_t ev[32]);
    void handle_selection_notify(const uint8_t ev[32]);
    void handle_property_notify(const uint8_t ev[32]);
    void handle_x11_reply(const uint8_t pkt[32]);
    void handle_x11_error(const uint8_t pkt[32]);
    void emit_clipboard_payload(const uint8_t *data, size_t len);
    void on_recv_timer_tick();
    int compute_poll_timeout_ms() const;

    std::string sock_path_;
    RemoteClipboardCallback on_remote_clip_;
    std::mutex mtx_;
    std::string clipboard_text_;
    uint64_t desired_gen_ = 0;

    std::atomic<bool> stop_flag_{false};
    std::atomic<bool> sync_enabled_{false};
    int wake_rd_ = -1;
    int wake_wr_ = -1;
    std::thread worker_;

    /* Worker-thread-only X11 connection state */
    int xfd_ = -1;
    uint16_t req_seq_ = 0;
    uint32_t root_window_ = 0;
    uint32_t owner_window_ = 0;
    uint32_t max_req_bytes_ = 65535u * 4u;
    bool bigreq_enabled_ = false;
    bool xfixes_ready_ = false;
    uint8_t xfixes_opcode_ = 0;
    uint8_t xfixes_event_base_ = 0;

    uint32_t atom_clipboard_ = 0;
    uint32_t atom_primary_ = 1; /* Predefined XA_PRIMARY = 1 */
    uint32_t atom_utf8_string_ = 0;
    uint32_t atom_targets_ = 0;
    uint32_t atom_string_ = 31; /* Predefined XA_STRING = 31 */
    uint32_t atom_text_ = 0;
    uint32_t atom_text_plain_utf8_ = 0;
    uint32_t atom_aegis_clip_prop_ = 0;
    uint32_t atom_incr_ = 0;
    uint32_t atom_kde_password_hint_ = 0;

    /* Worker-thread-only Linux -> Android receive state machine */
    RecvState recv_state_ = RecvState::Idle;
    uint16_t pending_getprop_seq_ = 0;
    uint32_t chosen_target_ = 0;
    bool targets_fallback_tried_ = false;
    bool pending_refetch_ = false;
    bool has_emitted_ = false;
    int64_t last_emit_ms_ = 0;
    int64_t step_deadline_ms_ = 0;
    int64_t incr_start_ms_ = 0;
    std::string incr_buf_;
};
