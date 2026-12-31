/*
 * Wire-level X11 Clipboard Selection Owner & X11 connection/event loop (zero libX11 dependency).
 * Receive-side XFIXES + INCR state machine lives in presenter_clipboard_recv.cpp.
 */

#include "presenter_clipboard.h"
#include "presenter_common.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <vector>

namespace {

constexpr uint32_t kAtomTypeAtom = 4u; /* Predefined XA_ATOM */

size_t clamp_utf8_len(const std::string &s, size_t max_bytes) {
    if (s.size() <= max_bytes) return s.size();
    size_t n = max_bytes;
    while (n > 0 && (static_cast<uint8_t>(s[n]) & 0xC0u) == 0x80u) n--;
    return n;
}

} /* namespace */

void X11ClipboardClient::scrub_bytes(void *ptr, size_t len) {
    if (!ptr || len == 0) return;
    volatile uint8_t *p = static_cast<volatile uint8_t *>(ptr);
    for (size_t i = 0; i < len; i++) p[i] = 0;
}

void X11ClipboardClient::scrub_string(std::string &s) {
    if (!s.empty()) {
        scrub_bytes(s.data(), s.size());
        s.clear();
    }
}

int64_t X11ClipboardClient::steady_now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

X11ClipboardClient::~X11ClipboardClient() {
    stop();
}

void X11ClipboardClient::start(const std::string &sock_path, RemoteClipboardCallback on_remote_clip) {
    stop();
    if (sock_path.empty()) return;
    sock_path_ = sock_path;
    on_remote_clip_ = std::move(on_remote_clip);
    sync_enabled_.store(false, std::memory_order_release);
    int p[2] = {-1, -1};
    if (pipe2(p, O_CLOEXEC | O_NONBLOCK) != 0) {
        LOGE("X11ClipboardClient pipe2 failed: %s", strerror(errno));
        on_remote_clip_ = {};
        return;
    }
    wake_rd_ = p[0];
    wake_wr_ = p[1];
    stop_flag_.store(false, std::memory_order_release);
    worker_ = std::thread(&X11ClipboardClient::worker_loop, this);
}

void X11ClipboardClient::set_clipboard(std::string utf8_text) {
    if (utf8_text.size() > AEGIS_CLIPBOARD_MAX_BYTES) {
        utf8_text.resize(clamp_utf8_len(utf8_text, AEGIS_CLIPBOARD_MAX_BYTES));
    }
    {
        std::lock_guard<std::mutex> lk(mtx_);
        scrub_string(clipboard_text_);
        clipboard_text_ = std::move(utf8_text);
        desired_gen_++;
    }
    wake_worker();
}

void X11ClipboardClient::set_sync_enabled(bool enabled) {
    sync_enabled_.store(enabled, std::memory_order_release);
    wake_worker();
}

void X11ClipboardClient::stop() {
    stop_flag_.store(true, std::memory_order_release);
    sync_enabled_.store(false, std::memory_order_release);
    wake_worker();
    if (worker_.joinable()) worker_.join();
    close_x11();
    if (wake_rd_ >= 0) { close(wake_rd_); wake_rd_ = -1; }
    if (wake_wr_ >= 0) { close(wake_wr_); wake_wr_ = -1; }
    on_remote_clip_ = {};
    std::lock_guard<std::mutex> lk(mtx_);
    scrub_string(clipboard_text_);
}

void X11ClipboardClient::wake_worker() {
    int fd = wake_wr_;
    if (fd >= 0) {
        uint8_t b = 1;
        (void)write(fd, &b, 1);
    }
}

void X11ClipboardClient::close_x11() {
    if (xfd_ >= 0) {
        close(xfd_);
        xfd_ = -1;
    }
    req_seq_ = 0;
    owner_window_ = 0;
    root_window_ = 0;
    bigreq_enabled_ = false;
    max_req_bytes_ = 65535u * 4u;
    xfixes_ready_ = false;
    xfixes_opcode_ = 0;
    xfixes_event_base_ = 0;
    pending_refetch_ = false;
    reset_recv_state();
}

bool X11ClipboardClient::send_x11_req(const void *buf, size_t len) {
    if (xfd_ < 0 || !buf || len == 0 || (len % 4u) != 0) return false;
    if (!write_exact(xfd_, buf, len)) return false;
    req_seq_ = static_cast<uint16_t>(req_seq_ + 1u);
    return true;
}

bool X11ClipboardClient::read_sync_reply(uint8_t rep[32]) {
    for (int tries = 0; tries < 32; tries++) {
        if (!read_exact(xfd_, rep, 32)) return false;
        if (rep[0] == 1) {
            uint16_t rep_seq = 0;
            uint32_t extra_words = 0;
            memcpy(&rep_seq, rep + 2, 2);
            memcpy(&extra_words, rep + 4, 4);
            std::vector<uint8_t> skip;
            bool trunc = false;
            if (!read_x11_reply_body(extra_words, skip, trunc)) return false;
            if (!skip.empty()) scrub_bytes(skip.data(), skip.size());
            if (rep_seq == req_seq_) return true;
        } else if (rep[0] == 0) {
            uint16_t err_seq = 0;
            memcpy(&err_seq, rep + 2, 2);
            if (err_seq == req_seq_) return false;
        }
    }
    return false;
}

bool X11ClipboardClient::intern_atom(const char *name, uint32_t &out_atom) {
    if (xfd_ < 0 || !name) return false;
    const size_t nlen = strlen(name);
    const size_t pad = (4u - (nlen % 4u)) % 4u;
    const size_t total = 8u + nlen + pad;
    const uint16_t len_words = static_cast<uint16_t>(total / 4u);
    const uint16_t name_len_u16 = static_cast<uint16_t>(nlen);

    std::vector<uint8_t> req(total, 0);
    req[0] = 16; /* InternAtom */
    req[1] = 0;  /* only_if_exists = false */
    memcpy(req.data() + 2, &len_words, 2);
    memcpy(req.data() + 4, &name_len_u16, 2);
    memcpy(req.data() + 8, name, nlen);
    if (!send_x11_req(req.data(), req.size())) return false;

    uint8_t rep[32];
    if (!read_sync_reply(rep)) return false;
    memcpy(&out_atom, rep + 8, 4);
    return out_atom != 0;
}

bool X11ClipboardClient::create_owner_window() {
    if (xfd_ < 0 || root_window_ == 0 || owner_window_ == 0) return false;
    /* CreateWindow (opcode=1, 9 words=36B): 1x1 InputOnly window + PropertyChangeMask for INCR. */
    uint8_t req[36] = {};
    req[0] = 1;
    uint16_t len_words = 9, one = 1, cls_input_only = 2;
    uint32_t value_mask = (1u << 11); /* CWEventMask */
    uint32_t event_mask = (1u << 22); /* PropertyChangeMask */
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &root_window_, 4);
    memcpy(req + 16, &one, 2);
    memcpy(req + 18, &one, 2);
    memcpy(req + 22, &cls_input_only, 2);
    memcpy(req + 28, &value_mask, 4);
    memcpy(req + 32, &event_mask, 4);
    return send_x11_req(req, sizeof(req));
}

bool X11ClipboardClient::claim_selection(uint32_t selection_atom) {
    if (xfd_ < 0 || owner_window_ == 0 || selection_atom == 0) return false;
    uint8_t req[16] = {};
    req[0] = 22; /* SetSelectionOwner */
    uint16_t len_words = 4;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &selection_atom, 4);
    return send_x11_req(req, sizeof(req));
}

bool X11ClipboardClient::ensure_connected() {
    if (xfd_ >= 0) return true;
    if (sock_path_.empty()) return false;

    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return false;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sock_path_.size() >= sizeof(addr.sun_path)) {
        close(s);
        return false;
    }
    strncpy(addr.sun_path, sock_path_.c_str(), sizeof(addr.sun_path) - 1);
    if (connect(s, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0) {
        close(s);
        return false;
    }
    struct timeval tv{2, 0};
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    uint8_t setup[12] = {'l', 0, 11, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    uint8_t hdr[8];
    if (!write_exact(s, setup, sizeof(setup)) || !read_exact(s, hdr, sizeof(hdr)) || hdr[0] != 1) {
        close(s);
        return false;
    }
    uint16_t extra_words = 0;
    memcpy(&extra_words, hdr + 6, 2);
    std::vector<uint8_t> body(static_cast<size_t>(extra_words) * 4u);
    if (!read_exact(s, body.data(), body.size()) || body.size() < 40) {
        close(s);
        return false;
    }

    uint32_t rid_base = 0, rid_mask = 0;
    uint16_t vendor_len = 0, max_req_words = 65535;
    memcpy(&rid_base, body.data() + 4, 4);
    memcpy(&rid_mask, body.data() + 8, 4);
    memcpy(&vendor_len, body.data() + 16, 2);
    memcpy(&max_req_words, body.data() + 18, 2);
    size_t vendor_pad = (vendor_len + 3u) & ~3u;
    size_t screen_off = 32u + vendor_pad + static_cast<size_t>(body[21]) * 8u;
    if (screen_off + 4 > body.size()) {
        close(s);
        return false;
    }
    memcpy(&root_window_, body.data() + screen_off, 4);
    owner_window_ = rid_base | (1u & rid_mask);
    max_req_bytes_ = (max_req_words ? static_cast<uint32_t>(max_req_words) : 65535u) * 4u;
    bigreq_enabled_ = false;
    req_seq_ = 0;
    xfd_ = s;

    /* Enable BIG-REQUESTS so 256 KiB UTF-8 payloads fit in one ChangeProperty. */
    uint8_t qbr[20] = {};
    qbr[0] = 98; /* QueryExtension */
    uint16_t qwords = 5, qnlen = 12;
    memcpy(qbr + 2, &qwords, 2);
    memcpy(qbr + 4, &qnlen, 2);
    memcpy(qbr + 8, "BIG-REQUESTS", 12);
    uint8_t qrep[32];
    if (!send_x11_req(qbr, sizeof(qbr)) || !read_sync_reply(qrep)) {
        close_x11();
        return false;
    }
    if (qrep[8] != 0) {
        uint8_t en[4] = {qrep[9], 0, 1, 0};
        uint8_t erep[32];
        if (!send_x11_req(en, sizeof(en)) || !read_sync_reply(erep)) {
            close_x11();
            return false;
        }
        uint32_t big_words = 0;
        memcpy(&big_words, erep + 8, 4);
        if (big_words > 65535u) {
            bigreq_enabled_ = true;
            max_req_bytes_ = std::min(big_words, 262144u) * 4u;
        }
    }

    if (!create_owner_window() ||
        !intern_atom("CLIPBOARD", atom_clipboard_) ||
        !intern_atom("PRIMARY", atom_primary_) ||
        !intern_atom("UTF8_STRING", atom_utf8_string_) ||
        !intern_atom("TARGETS", atom_targets_) ||
        !intern_atom("STRING", atom_string_) ||
        !intern_atom("TEXT", atom_text_) ||
        !intern_atom("text/plain;charset=utf-8", atom_text_plain_utf8_) ||
        !intern_atom("AEGIS_CLIP_PROP", atom_aegis_clip_prop_) ||
        !intern_atom("INCR", atom_incr_) ||
        !intern_atom("x-kde-passwordManagerHint", atom_kde_password_hint_) ||
        !init_xfixes()) {
        LOGE("X11ClipboardClient setup/intern failed on %s", sock_path_.c_str());
        close_x11();
        return false;
    }

    LOGI("X11ClipboardClient connected to %s (win=0x%x, bigreq=%d, xfixes=%d, max_bytes=%u)",
         sock_path_.c_str(), owner_window_, bigreq_enabled_ ? 1 : 0,
         xfixes_ready_ ? 1 : 0, max_req_bytes_);
    return true;
}

bool X11ClipboardClient::send_change_property(
    uint32_t requestor,
    uint32_t property,
    uint32_t type,
    uint8_t format,
    const void *data,
    uint32_t data_bytes,
    uint32_t num_items) {
    if (xfd_ < 0) return false;
    const size_t pad = (4u - (data_bytes % 4u)) % 4u;
    const size_t std_total = 24u + data_bytes + pad;
    const uint32_t std_words = static_cast<uint32_t>(std_total / 4u);

    if (std_words <= 65535u) {
        std::vector<uint8_t> req(std_total, 0);
        req[0] = 18; /* ChangeProperty, mode=Replace(0) */
        uint16_t lw = static_cast<uint16_t>(std_words);
        memcpy(req.data() + 2, &lw, 2);
        memcpy(req.data() + 4, &requestor, 4);
        memcpy(req.data() + 8, &property, 4);
        memcpy(req.data() + 12, &type, 4);
        req[16] = format;
        memcpy(req.data() + 20, &num_items, 4);
        if (data_bytes > 0 && data) memcpy(req.data() + 24, data, data_bytes);
        bool ok = send_x11_req(req.data(), req.size());
        scrub_bytes(req.data(), req.size());
        return ok;
    }

    if (!bigreq_enabled_) return false;
    const size_t big_total = 28u + data_bytes + pad;
    const uint32_t big_words = static_cast<uint32_t>(big_total / 4u);
    std::vector<uint8_t> req(big_total, 0);
    req[0] = 18; /* ChangeProperty, BIG-REQUESTS 32-bit length at [4..8] */
    memcpy(req.data() + 4, &big_words, 4);
    memcpy(req.data() + 8, &requestor, 4);
    memcpy(req.data() + 12, &property, 4);
    memcpy(req.data() + 16, &type, 4);
    req[20] = format;
    memcpy(req.data() + 24, &num_items, 4);
    if (data_bytes > 0 && data) memcpy(req.data() + 28, data, data_bytes);
    bool ok = send_x11_req(req.data(), req.size());
    scrub_bytes(req.data(), req.size());
    return ok;
}

bool X11ClipboardClient::send_selection_notify(
    uint32_t time, uint32_t requestor, uint32_t selection, uint32_t target, uint32_t property) {
    if (xfd_ < 0) return false;
    uint8_t req[44] = {};
    req[0] = 25; /* SendEvent, propagate=0 */
    uint16_t len_words = 11;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &requestor, 4);

    uint8_t *ev = req + 12;
    ev[0] = 31; /* SelectionNotify */
    memcpy(ev + 4, &time, 4);
    memcpy(ev + 8, &requestor, 4);
    memcpy(ev + 12, &selection, 4);
    memcpy(ev + 16, &target, 4);
    memcpy(ev + 20, &property, 4);
    return send_x11_req(req, sizeof(req));
}

void X11ClipboardClient::handle_selection_request(const uint8_t ev[32]) {
    uint32_t time = 0, requestor = 0, selection = 0, target = 0, prop = 0;
    memcpy(&time, ev + 4, 4);
    memcpy(&requestor, ev + 12, 4);
    memcpy(&selection, ev + 16, 4);
    memcpy(&target, ev + 20, 4);
    memcpy(&prop, ev + 24, 4);

    const uint32_t out_prop = (prop != 0) ? prop : target;
    uint32_t reply_prop = 0;

    if (selection == atom_clipboard_ || selection == atom_primary_) {
        if (target == atom_targets_) {
            uint32_t targets[5] = {
                atom_targets_, atom_utf8_string_, atom_text_plain_utf8_, atom_string_, atom_text_,
            };
            if (send_change_property(
                    requestor, out_prop, kAtomTypeAtom, 32,
                    targets, static_cast<uint32_t>(sizeof(targets)), 5u)) {
                reply_prop = out_prop;
            }
        } else if (target == atom_utf8_string_ || target == atom_text_plain_utf8_ ||
                   target == atom_string_ || target == atom_text_) {
            std::string text;
            {
                std::lock_guard<std::mutex> lk(mtx_);
                text = clipboard_text_;
            }
            const uint32_t max_payload = (max_req_bytes_ > 32u) ? (max_req_bytes_ - 32u) : 0u;
            const size_t send_len = clamp_utf8_len(text, max_payload);
            const uint32_t prop_type = (target == atom_text_) ? atom_utf8_string_ : target;
            if (send_change_property(
                    requestor, out_prop, prop_type, 8,
                    text.data(), static_cast<uint32_t>(send_len), static_cast<uint32_t>(send_len))) {
                reply_prop = out_prop;
            }
            scrub_string(text);
        }
    }

    if (!send_selection_notify(time, requestor, selection, target, reply_prop)) {
        close_x11();
    }
}

void X11ClipboardClient::worker_loop() {
    uint64_t applied_gen = 0;

    while (!stop_flag_.load(std::memory_order_acquire) &&
           !g_stop.load(std::memory_order_relaxed)) {
        if (xfd_ < 0) {
            applied_gen = 0;
            (void)ensure_connected();
        }

        uint64_t wanted_gen = 0;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            wanted_gen = desired_gen_;
        }

        if (wanted_gen != applied_gen && xfd_ >= 0) {
            if (recv_state_ != RecvState::Idle || pending_refetch_) {
                pending_refetch_ = false;
                abort_recv(true);
            }
            if (xfd_ >= 0 && claim_selection(atom_clipboard_) && claim_selection(atom_primary_)) {
                applied_gen = wanted_gen;
            } else {
                close_x11();
            }
        }

        on_recv_timer_tick();

        struct pollfd pfds[2];
        nfds_t nfds = 0;
        pfds[nfds++] = {wake_rd_, POLLIN, 0};
        if (xfd_ >= 0) pfds[nfds++] = {xfd_, POLLIN, 0};

        int rc = poll(pfds, nfds, compute_poll_timeout_ms());
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (rc == 0) {
            on_recv_timer_tick();
            continue;
        }

        if ((pfds[0].revents & POLLIN) != 0) {
            uint8_t drain[64];
            while (read(wake_rd_, drain, sizeof(drain)) > 0) {}
        }
        if (stop_flag_.load(std::memory_order_acquire) ||
            g_stop.load(std::memory_order_relaxed)) {
            break;
        }

        if (nfds == 2 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            uint8_t pkt[32];
            if (!read_exact(xfd_, pkt, sizeof(pkt))) {
                close_x11();
                continue;
            }
            if (pkt[0] == 1) {
                handle_x11_reply(pkt);
            } else if (pkt[0] == 0) {
                handle_x11_error(pkt);
            } else {
                const uint8_t code = pkt[0] & 0x7Fu;
                if (code == 30) handle_selection_request(pkt);
                else if (code == 31) handle_selection_notify(pkt);
                else if (code == 28) handle_property_notify(pkt);
                else if (xfixes_ready_ && code == xfixes_event_base_) handle_xfixes_selection_notify(pkt);
            }
        }
    }

    close_x11();
}
