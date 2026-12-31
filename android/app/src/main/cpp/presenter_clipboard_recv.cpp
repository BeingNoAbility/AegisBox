/*
 * Wire-level X11 XFIXES + TARGETS + INCR Non-Blocking Clipboard Receiver (Linux -> Android).
 * - Subscribes ONLY to CLIPBOARD (never PRIMARY) via XFIXES 5.0 SelectSelectionInput.
 * - Drops own owner_window_ notifications (Layer 1 echo prevention) and x-kde-passwordManagerHint
 *   entries (Linux password-manager symmetry with Android EXTRA_IS_SENSITIVE).
 * - Coalesces bursts with a 250ms throttle, supports INCR up to 256 KiB (1500ms step / 3000ms total),
 *   and volatile-scrubs all transient clipboard buffers.
 */

#include "presenter_clipboard.h"
#include "presenter_common.h"

#include <limits.h>
#include <string.h>

#include <algorithm>
#include <vector>

namespace {

constexpr int64_t kThrottleMs = 250;
constexpr int64_t kStepTimeoutMs = 1500;
constexpr int64_t kIncrTotalTimeoutMs = 3000;
constexpr uint32_t kTargetsLongLen = 256u;
constexpr uint32_t kDataLongLen = (AEGIS_CLIPBOARD_MAX_BYTES / 4u) + 1u;
constexpr uint32_t kMaxKeepReplyWords = (AEGIS_CLIPBOARD_MAX_BYTES / 4u) + 1024u;

} /* namespace */

bool X11ClipboardClient::read_x11_reply_body(
    uint32_t extra_words, std::vector<uint8_t> &out, bool &truncated) {
    out.clear();
    truncated = false;
    if (extra_words == 0) return true;
    if (extra_words <= kMaxKeepReplyWords) {
        out.resize(static_cast<size_t>(extra_words) * 4u);
        return read_exact(xfd_, out.data(), out.size());
    }
    truncated = true;
    uint8_t discard[4096];
    uint64_t rem = static_cast<uint64_t>(extra_words) * 4ULL;
    while (rem > 0) {
        const size_t chunk = (rem > sizeof(discard)) ? sizeof(discard) : static_cast<size_t>(rem);
        if (!read_exact(xfd_, discard, chunk)) {
            scrub_bytes(discard, sizeof(discard));
            return false;
        }
        rem -= chunk;
    }
    scrub_bytes(discard, sizeof(discard));
    return true;
}

bool X11ClipboardClient::init_xfixes() {
    xfixes_ready_ = false;
    xfixes_opcode_ = 0;
    xfixes_event_base_ = 0;
    if (xfd_ < 0 || owner_window_ == 0 || atom_clipboard_ == 0) return false;

    uint8_t qreq[16] = {};
    qreq[0] = 98; /* QueryExtension("XFIXES"), 4 words = 16B */
    uint16_t qwords = 4, qnlen = 6;
    memcpy(qreq + 2, &qwords, 2);
    memcpy(qreq + 4, &qnlen, 2);
    memcpy(qreq + 8, "XFIXES", 6);
    uint8_t qrep[32];
    if (!send_x11_req(qreq, sizeof(qreq)) || !read_sync_reply(qrep)) return false;
    if (qrep[8] == 0) {
        LOGI("X11ClipboardClient: XFIXES extension unavailable (Linux->Android sync inactive)");
        return true;
    }
    const uint8_t opcode = qrep[9], ev_base = qrep[10];

    /* X_XFixesQueryVersion (minor=0): 12B = 3 words, request 5.0 */
    uint8_t vreq[12] = {};
    vreq[0] = opcode;
    vreq[1] = 0;
    uint16_t vwords = 3;
    uint32_t major = 5, minor = 0;
    memcpy(vreq + 2, &vwords, 2);
    memcpy(vreq + 4, &major, 4);
    memcpy(vreq + 8, &minor, 4);
    uint8_t vrep[32];
    if (!send_x11_req(vreq, sizeof(vreq)) || !read_sync_reply(vrep)) return false;
    uint32_t srv_major = 0, srv_minor = 0;
    memcpy(&srv_major, vrep + 8, 4);
    memcpy(&srv_minor, vrep + 12, 4);
    if (srv_major < 1u) return true;

    /* X_XFixesSelectSelectionInput (minor=2): 16B = 4 words, CLIPBOARD only (never PRIMARY!). */
    uint8_t sreq[16] = {};
    sreq[0] = opcode;
    sreq[1] = 2;
    uint16_t swords = 4;
    uint32_t ev_mask = 1u; /* XFixesSetSelectionOwnerNotifyMask */
    memcpy(sreq + 2, &swords, 2);
    memcpy(sreq + 4, &owner_window_, 4);
    memcpy(sreq + 8, &atom_clipboard_, 4);
    memcpy(sreq + 12, &ev_mask, 4);
    if (!send_x11_req(sreq, sizeof(sreq))) return false;

    xfixes_opcode_ = opcode;
    xfixes_event_base_ = ev_base;
    xfixes_ready_ = true;
    LOGI("X11ClipboardClient: XFIXES %u.%u ready (op=%u ev_base=%u)",
         srv_major, srv_minor, opcode, ev_base);
    return true;
}

bool X11ClipboardClient::send_convert_selection(uint32_t target_atom) {
    if (xfd_ < 0 || !owner_window_ || !atom_clipboard_ || !atom_aegis_clip_prop_ || !target_atom) {
        return false;
    }
    uint8_t req[24] = {};
    req[0] = 24; /* ConvertSelection, 6 words = 24B */
    uint16_t len_words = 6;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &atom_clipboard_, 4);
    memcpy(req + 12, &target_atom, 4);
    memcpy(req + 16, &atom_aegis_clip_prop_, 4);
    return send_x11_req(req, sizeof(req));
}

bool X11ClipboardClient::send_get_property(uint32_t long_len) {
    if (xfd_ < 0 || !owner_window_ || !atom_aegis_clip_prop_) return false;
    uint8_t req[24] = {};
    req[0] = 20; /* GetProperty, delete=1, AnyPropertyType=0, offset=0, 6 words = 24B */
    req[1] = 1;
    uint16_t len_words = 6;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &atom_aegis_clip_prop_, 4);
    memcpy(req + 20, &long_len, 4);
    if (!send_x11_req(req, sizeof(req))) return false;
    pending_getprop_seq_ = req_seq_;
    return true;
}

bool X11ClipboardClient::send_delete_property() {
    if (xfd_ < 0 || !owner_window_ || !atom_aegis_clip_prop_) return false;
    uint8_t req[12] = {};
    req[0] = 19; /* DeleteProperty, 3 words = 12B */
    uint16_t len_words = 3;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &atom_aegis_clip_prop_, 4);
    return send_x11_req(req, sizeof(req));
}

void X11ClipboardClient::reset_recv_state() {
    scrub_string(incr_buf_);
    recv_state_ = RecvState::Idle;
    pending_getprop_seq_ = 0;
    chosen_target_ = 0;
    targets_fallback_tried_ = false;
    step_deadline_ms_ = 0;
    incr_start_ms_ = 0;
}

void X11ClipboardClient::abort_recv(bool delete_prop) {
    if (delete_prop && xfd_ >= 0 && owner_window_ != 0 && atom_aegis_clip_prop_ != 0) {
        if (!send_delete_property()) {
            close_x11();
            return;
        }
    }
    reset_recv_state();
}

void X11ClipboardClient::start_targets_fetch(int64_t now_ms) {
    reset_recv_state();
    if (!send_convert_selection(atom_targets_)) {
        close_x11();
        return;
    }
    recv_state_ = RecvState::WaitTargetsNotify;
    step_deadline_ms_ = now_ms + kStepTimeoutMs;
}

void X11ClipboardClient::handle_xfixes_selection_notify(const uint8_t ev[32]) {
    if (ev[1] != 0) return; /* XFixesSetSelectionOwnerNotify only */
    uint32_t owner = 0, selection = 0;
    memcpy(&owner, ev + 8, 4);
    memcpy(&selection, ev + 12, 4);
    if (selection != atom_clipboard_ || !sync_enabled_.load(std::memory_order_acquire)) return;
    if (owner == 0 || owner == owner_window_) return; /* Layer 1 echo prevention */

    if (recv_state_ != RecvState::Idle) {
        abort_recv(true);
        if (xfd_ < 0) return;
    }
    const int64_t now = steady_now_ms();
    if (has_emitted_ && now < last_emit_ms_ + kThrottleMs) {
        pending_refetch_ = true;
    } else {
        pending_refetch_ = false;
        start_targets_fetch(now);
    }
}

void X11ClipboardClient::handle_selection_notify(const uint8_t ev[32]) {
    uint32_t requestor = 0, selection = 0, target = 0, prop = 0;
    memcpy(&requestor, ev + 8, 4);
    memcpy(&selection, ev + 12, 4);
    memcpy(&target, ev + 16, 4);
    memcpy(&prop, ev + 20, 4);
    if (requestor != owner_window_ || selection != atom_clipboard_) return;

    if (recv_state_ == RecvState::WaitTargetsNotify) {
        if (target != atom_targets_) return;
        if (prop == 0) {
            if (!targets_fallback_tried_) {
                targets_fallback_tried_ = true;
                chosen_target_ = atom_utf8_string_;
                if (!send_convert_selection(chosen_target_)) { close_x11(); return; }
                recv_state_ = RecvState::WaitDataNotify;
                step_deadline_ms_ = steady_now_ms() + kStepTimeoutMs;
            } else {
                abort_recv(false);
            }
            return;
        }
        if (prop != atom_aegis_clip_prop_) { abort_recv(false); return; }
        if (!send_get_property(kTargetsLongLen)) { close_x11(); return; }
        recv_state_ = RecvState::WaitTargetsProp;
        step_deadline_ms_ = steady_now_ms() + kStepTimeoutMs;
    } else if (recv_state_ == RecvState::WaitDataNotify) {
        if (target != chosen_target_) return;
        if (prop == 0 || prop != atom_aegis_clip_prop_) { abort_recv(false); return; }
        if (!send_get_property(kDataLongLen)) { close_x11(); return; }
        recv_state_ = RecvState::WaitDataProp;
        step_deadline_ms_ = steady_now_ms() + kStepTimeoutMs;
    }
}

void X11ClipboardClient::handle_property_notify(const uint8_t ev[32]) {
    if (recv_state_ != RecvState::WaitIncrChunk) return;
    /* X11 PropertyNotify (28): window@[4..8], atom@[8..12], time@[12..16], state@[16] */
    uint32_t win = 0, atom = 0;
    memcpy(&win, ev + 4, 4);
    memcpy(&atom, ev + 8, 4);
    if (win != owner_window_ || atom != atom_aegis_clip_prop_ || ev[16] != 0) return;
    if (!send_get_property(kDataLongLen)) { close_x11(); return; }
    step_deadline_ms_ = std::min(steady_now_ms() + kStepTimeoutMs, incr_start_ms_ + kIncrTotalTimeoutMs);
    recv_state_ = RecvState::WaitIncrProp;
}

void X11ClipboardClient::handle_x11_error(const uint8_t pkt[32]) {
    uint16_t err_seq = 0;
    memcpy(&err_seq, pkt + 2, 2);
    const bool awaiting =
        recv_state_ == RecvState::WaitTargetsProp ||
        recv_state_ == RecvState::WaitDataProp ||
        recv_state_ == RecvState::WaitIncrProp;
    if (awaiting && err_seq == pending_getprop_seq_) abort_recv(false);
}

void X11ClipboardClient::handle_x11_reply(const uint8_t pkt[32]) {
    uint16_t rep_seq = 0;
    uint32_t extra_words = 0;
    memcpy(&rep_seq, pkt + 2, 2);
    memcpy(&extra_words, pkt + 4, 4);

    std::vector<uint8_t> body;
    bool truncated = false;
    if (!read_x11_reply_body(extra_words, body, truncated)) {
        if (!body.empty()) scrub_bytes(body.data(), body.size());
        close_x11();
        return;
    }
    auto cleanup = [&]() { if (!body.empty()) scrub_bytes(body.data(), body.size()); };

    const bool awaiting =
        recv_state_ == RecvState::WaitTargetsProp ||
        recv_state_ == RecvState::WaitDataProp ||
        recv_state_ == RecvState::WaitIncrProp;
    if (!awaiting || rep_seq != pending_getprop_seq_) { cleanup(); return; }

    const uint8_t format = pkt[1];
    uint32_t type = 0, bytes_after = 0, n_items = 0;
    memcpy(&type, pkt + 8, 4);
    memcpy(&bytes_after, pkt + 12, 4);
    memcpy(&n_items, pkt + 16, 4);

    if (recv_state_ == RecvState::WaitTargetsProp) {
        if (bytes_after > 0) (void)send_delete_property();
        if (truncated || type == 0 || format != 32 || n_items == 0) {
            cleanup(); abort_recv(false); return;
        }
        const size_t count = std::min<size_t>(n_items, body.size() / 4u);
        bool has_pwd = false, has_utf8 = false, has_mime = false, has_str = false;
        for (size_t i = 0; i < count; i++) {
            uint32_t a = 0;
            memcpy(&a, body.data() + i * 4u, 4);
            if (a == atom_kde_password_hint_) has_pwd = true;
            else if (a == atom_utf8_string_) has_utf8 = true;
            else if (a == atom_text_plain_utf8_) has_mime = true;
            else if (a == atom_string_) has_str = true;
        }
        cleanup();
        const uint32_t best = has_pwd ? 0u
            : (has_utf8 ? atom_utf8_string_
               : (has_mime ? atom_text_plain_utf8_ : (has_str ? atom_string_ : 0u)));
        if (best == 0) { abort_recv(false); return; }
        chosen_target_ = best;
        if (!send_convert_selection(chosen_target_)) { close_x11(); return; }
        recv_state_ = RecvState::WaitDataNotify;
        step_deadline_ms_ = steady_now_ms() + kStepTimeoutMs;
        return;
    }

    if (recv_state_ == RecvState::WaitDataProp) {
        if (type == atom_incr_) {
            if (bytes_after > 0) (void)send_delete_property();
            if (!truncated && format == 32 && n_items >= 1 && body.size() >= 4u) {
                uint32_t lower = 0;
                memcpy(&lower, body.data(), 4);
                if (lower > AEGIS_CLIPBOARD_MAX_BYTES) { cleanup(); abort_recv(true); return; }
            }
            cleanup();
            scrub_string(incr_buf_);
            incr_start_ms_ = steady_now_ms();
            step_deadline_ms_ = incr_start_ms_ + kStepTimeoutMs;
            recv_state_ = RecvState::WaitIncrChunk;
            return;
        }
        if (bytes_after > 0 || truncated) { cleanup(); abort_recv(true); return; }
        if (type != 0 && format == 8 && n_items > 0 &&
            n_items <= AEGIS_CLIPBOARD_MAX_BYTES && n_items <= body.size()) {
            emit_clipboard_payload(body.data(), n_items);
        }
        cleanup();
        reset_recv_state();
        return;
    }

    /* RecvState::WaitIncrProp */
    if (bytes_after > 0 || truncated) { cleanup(); abort_recv(true); return; }
    if (type == 0) { cleanup(); abort_recv(false); return; }
    if (n_items == 0) {
        cleanup();
        if (!incr_buf_.empty()) {
            emit_clipboard_payload(reinterpret_cast<const uint8_t *>(incr_buf_.data()), incr_buf_.size());
        }
        reset_recv_state();
        return;
    }
    if (format != 8 || n_items > body.size() || n_items > AEGIS_CLIPBOARD_MAX_BYTES ||
        incr_buf_.size() > AEGIS_CLIPBOARD_MAX_BYTES - n_items) {
        cleanup(); abort_recv(true); return;
    }
    incr_buf_.append(reinterpret_cast<const char *>(body.data()), n_items);
    cleanup();
    const int64_t now = steady_now_ms();
    if (now >= incr_start_ms_ + kIncrTotalTimeoutMs) { abort_recv(true); return; }
    step_deadline_ms_ = std::min(now + kStepTimeoutMs, incr_start_ms_ + kIncrTotalTimeoutMs);
    recv_state_ = RecvState::WaitIncrChunk;
}

void X11ClipboardClient::emit_clipboard_payload(const uint8_t *data, size_t len) {
    if (!data || len == 0 || !on_remote_clip_ || !sync_enabled_.load(std::memory_order_acquire)) {
        return;
    }
    if (chosen_target_ == atom_string_) {
        std::string utf8;
        utf8.reserve(std::min<size_t>(len * 2u, AEGIS_CLIPBOARD_MAX_BYTES));
        for (size_t i = 0; i < len; i++) {
            const uint8_t b = data[i];
            if (b < 0x80u) {
                if (utf8.size() + 1u > AEGIS_CLIPBOARD_MAX_BYTES) { scrub_string(utf8); return; }
                utf8.push_back(static_cast<char>(b));
            } else {
                if (utf8.size() + 2u > AEGIS_CLIPBOARD_MAX_BYTES) { scrub_string(utf8); return; }
                utf8.push_back(static_cast<char>(0xC0u | (b >> 6)));
                utf8.push_back(static_cast<char>(0x80u | (b & 0x3Fu)));
            }
        }
        if (!utf8.empty() && sync_enabled_.load(std::memory_order_acquire)) {
            on_remote_clip_(reinterpret_cast<const uint8_t *>(utf8.data()), utf8.size());
            last_emit_ms_ = steady_now_ms();
            has_emitted_ = true;
        }
        scrub_string(utf8);
        return;
    }
    if (len > AEGIS_CLIPBOARD_MAX_BYTES) return;
    on_remote_clip_(data, len);
    last_emit_ms_ = steady_now_ms();
    has_emitted_ = true;
}

void X11ClipboardClient::on_recv_timer_tick() {
    if (!sync_enabled_.load(std::memory_order_acquire)) {
        if (recv_state_ != RecvState::Idle || pending_refetch_) {
            pending_refetch_ = false;
            abort_recv(true);
        }
        return;
    }
    if (xfd_ < 0) return;

    const int64_t now = steady_now_ms();
    if (recv_state_ != RecvState::Idle) {
        const bool incr_active =
            recv_state_ == RecvState::WaitIncrChunk || recv_state_ == RecvState::WaitIncrProp;
        if (now >= step_deadline_ms_ || (incr_active && now >= incr_start_ms_ + kIncrTotalTimeoutMs)) {
            pending_refetch_ = false;
            abort_recv(true);
        }
    }
    if (recv_state_ == RecvState::Idle && pending_refetch_ && xfd_ >= 0 &&
        (!has_emitted_ || now >= last_emit_ms_ + kThrottleMs)) {
        pending_refetch_ = false;
        start_targets_fetch(now);
    }
}

int X11ClipboardClient::compute_poll_timeout_ms() const {
    if (xfd_ < 0) return 250;
    const int64_t now = steady_now_ms();
    int64_t nearest = -1;
    if (recv_state_ != RecvState::Idle) {
        int64_t deadline = step_deadline_ms_;
        if (recv_state_ == RecvState::WaitIncrChunk || recv_state_ == RecvState::WaitIncrProp) {
            deadline = std::min(deadline, incr_start_ms_ + kIncrTotalTimeoutMs);
        }
        nearest = (deadline > now) ? (deadline - now) : 0;
    } else if (pending_refetch_ && sync_enabled_.load(std::memory_order_acquire)) {
        const int64_t ready_at = has_emitted_ ? (last_emit_ms_ + kThrottleMs) : now;
        nearest = (ready_at > now) ? (ready_at - now) : 0;
    }
    if (nearest < 0) return -1;
    return (nearest > INT_MAX) ? INT_MAX : static_cast<int>(nearest);
}
