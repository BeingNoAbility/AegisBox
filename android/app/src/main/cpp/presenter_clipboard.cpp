/*
 * Wire-level X11 Clipboard Selection Owner (CLIPBOARD + PRIMARY, zero libX11 dependency).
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
#include <vector>

namespace {

constexpr uint32_t kAtomTypeAtom = 4u; /* Predefined XA_ATOM */

void scrub_string(std::string &s) {
    if (!s.empty()) {
        volatile char *p = s.data();
        for (size_t i = 0; i < s.size(); i++) {
            p[i] = 0;
        }
        s.clear();
    }
}

/* Clamp UTF-8 byte length cleanly without splitting a multi-byte sequence. */
size_t clamp_utf8_len(const std::string &s, size_t max_bytes) {
    if (s.size() <= max_bytes) return s.size();
    size_t n = max_bytes;
    while (n > 0 && (static_cast<uint8_t>(s[n]) & 0xC0u) == 0x80u) {
        n--;
    }
    return n;
}

} /* namespace */

X11ClipboardClient::~X11ClipboardClient() {
    stop();
}

void X11ClipboardClient::start(const std::string &sock_path) {
    stop();
    if (sock_path.empty()) return;
    sock_path_ = sock_path;
    int p[2] = {-1, -1};
    if (pipe2(p, O_CLOEXEC | O_NONBLOCK) != 0) {
        LOGE("X11ClipboardClient pipe2 failed: %s", strerror(errno));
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

void X11ClipboardClient::stop() {
    stop_flag_.store(true, std::memory_order_release);
    wake_worker();
    if (worker_.joinable()) {
        worker_.join();
    }
    close_x11();
    if (wake_rd_ >= 0) {
        close(wake_rd_);
        wake_rd_ = -1;
    }
    if (wake_wr_ >= 0) {
        close(wake_wr_);
        wake_wr_ = -1;
    }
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
    owner_window_ = 0;
    root_window_ = 0;
    bigreq_enabled_ = false;
    max_req_bytes_ = 65535u * 4u;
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
    if (!write_exact(xfd_, req.data(), req.size())) {
        return false;
    }

    for (int tries = 0; tries < 16; tries++) {
        uint8_t rep[32];
        if (!read_exact(xfd_, rep, sizeof(rep))) return false;
        if (rep[0] == 1) {
            uint32_t extra_words = 0;
            memcpy(&extra_words, rep + 4, 4);
            memcpy(&out_atom, rep + 8, 4);
            if (extra_words > 0) {
                std::vector<uint8_t> skip(static_cast<size_t>(extra_words) * 4u);
                if (!read_exact(xfd_, skip.data(), skip.size())) return false;
            }
            return out_atom != 0;
        }
        if (rep[0] == 0) {
            return false;
        }
    }
    return false;
}

bool X11ClipboardClient::create_owner_window() {
    if (xfd_ < 0 || root_window_ == 0 || owner_window_ == 0) return false;
    /* CreateWindow (opcode=1), unmapped 1x1 InputOnly window */
    uint8_t req[32];
    memset(req, 0, sizeof(req));
    req[0] = 1;
    req[1] = 0; /* depth = CopyFromParent */
    uint16_t len_words = 8;
    uint16_t one = 1;
    uint16_t cls_input_only = 2;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &root_window_, 4);
    memcpy(req + 16, &one, 2);
    memcpy(req + 18, &one, 2);
    memcpy(req + 22, &cls_input_only, 2);
    return write_exact(xfd_, req, sizeof(req));
}

bool X11ClipboardClient::claim_selection(uint32_t selection_atom) {
    if (xfd_ < 0 || owner_window_ == 0 || selection_atom == 0) return false;
    /* SetSelectionOwner (opcode=22, length=4 words=16 bytes) */
    uint8_t req[16];
    memset(req, 0, sizeof(req));
    req[0] = 22;
    uint16_t len_words = 4;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &owner_window_, 4);
    memcpy(req + 8, &selection_atom, 4);
    /* time = 0 (CurrentTime) */
    return write_exact(xfd_, req, sizeof(req));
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
    if (!write_exact(s, setup, sizeof(setup))) {
        close(s);
        return false;
    }
    uint8_t hdr[8];
    if (!read_exact(s, hdr, sizeof(hdr)) || hdr[0] != 1) {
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

    uint32_t rid_base = 0;
    uint32_t rid_mask = 0;
    uint16_t vendor_len = 0;
    uint16_t max_req_words = 65535;
    memcpy(&rid_base, body.data() + 4, 4);
    memcpy(&rid_mask, body.data() + 8, 4);
    memcpy(&vendor_len, body.data() + 16, 2);
    memcpy(&max_req_words, body.data() + 18, 2);
    uint8_t num_formats = body[21];
    size_t vendor_pad = (vendor_len + 3u) & ~3u;
    size_t screen_off = 32u + vendor_pad + static_cast<size_t>(num_formats) * 8u;
    if (screen_off + 4 > body.size()) {
        close(s);
        return false;
    }
    memcpy(&root_window_, body.data() + screen_off, 4);
    owner_window_ = rid_base | (1u & rid_mask);
    max_req_bytes_ = (max_req_words ? static_cast<uint32_t>(max_req_words) : 65535u) * 4u;
    bigreq_enabled_ = false;
    xfd_ = s;

    /* Enable BIG-REQUESTS if supported so full 256 KiB UTF-8 payloads fit in one ChangeProperty. */
    uint8_t qbr[20];
    memset(qbr, 0, sizeof(qbr));
    qbr[0] = 98; /* QueryExtension */
    uint16_t qwords = 5;
    uint16_t qnlen = 12;
    memcpy(qbr + 2, &qwords, 2);
    memcpy(qbr + 4, &qnlen, 2);
    memcpy(qbr + 8, "BIG-REQUESTS", 12);
    if (write_exact(xfd_, qbr, sizeof(qbr))) {
        uint8_t qrep[32];
        if (read_exact(xfd_, qrep, sizeof(qrep)) && qrep[0] == 1 && qrep[8] != 0) {
            uint8_t br_op = qrep[9];
            uint8_t en[4] = {br_op, 0, 1, 0};
            if (write_exact(xfd_, en, sizeof(en))) {
                uint8_t erep[32];
                if (read_exact(xfd_, erep, sizeof(erep)) && erep[0] == 1) {
                    uint32_t big_words = 0;
                    memcpy(&big_words, erep + 8, 4);
                    if (big_words > 65535u) {
                        bigreq_enabled_ = true;
                        uint32_t cap_words = std::min(big_words, 262144u);
                        max_req_bytes_ = cap_words * 4u;
                    }
                }
            }
        }
    }

    if (!create_owner_window() ||
        !intern_atom("CLIPBOARD", atom_clipboard_) ||
        !intern_atom("PRIMARY", atom_primary_) ||
        !intern_atom("UTF8_STRING", atom_utf8_string_) ||
        !intern_atom("TARGETS", atom_targets_) ||
        !intern_atom("STRING", atom_string_) ||
        !intern_atom("TEXT", atom_text_) ||
        !intern_atom("text/plain;charset=utf-8", atom_text_plain_utf8_)) {
        LOGE("X11ClipboardClient setup/intern failed on %s", sock_path_.c_str());
        close_x11();
        return false;
    }

    LOGI("X11ClipboardClient connected to %s (win=0x%x, bigreq=%d, max_bytes=%u)",
         sock_path_.c_str(), owner_window_, bigreq_enabled_ ? 1 : 0, max_req_bytes_);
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
        req[0] = 18; /* ChangeProperty */
        req[1] = 0;  /* Replace */
        uint16_t lw = static_cast<uint16_t>(std_words);
        memcpy(req.data() + 2, &lw, 2);
        memcpy(req.data() + 4, &requestor, 4);
        memcpy(req.data() + 8, &property, 4);
        memcpy(req.data() + 12, &type, 4);
        req[16] = format;
        memcpy(req.data() + 20, &num_items, 4);
        if (data_bytes > 0 && data) {
            memcpy(req.data() + 24, data, data_bytes);
        }
        return write_exact(xfd_, req.data(), req.size());
    }

    if (!bigreq_enabled_) {
        return false;
    }
    const size_t big_total = 28u + data_bytes + pad;
    const uint32_t big_words = static_cast<uint32_t>(big_total / 4u);
    std::vector<uint8_t> req(big_total, 0);
    req[0] = 18; /* ChangeProperty */
    req[1] = 0;  /* Replace */
    /* bytes [2..4] == 0 signals BIG-REQUESTS extended 32-bit length at [4..8] */
    memcpy(req.data() + 4, &big_words, 4);
    memcpy(req.data() + 8, &requestor, 4);
    memcpy(req.data() + 12, &property, 4);
    memcpy(req.data() + 16, &type, 4);
    req[20] = format;
    memcpy(req.data() + 24, &num_items, 4);
    if (data_bytes > 0 && data) {
        memcpy(req.data() + 28, data, data_bytes);
    }
    return write_exact(xfd_, req.data(), req.size());
}

bool X11ClipboardClient::send_selection_notify(
    uint32_t time,
    uint32_t requestor,
    uint32_t selection,
    uint32_t target,
    uint32_t property) {
    if (xfd_ < 0) return false;
    /* SendEvent (opcode=25, len=11 words=44 bytes) carrying 32-byte SelectionNotify (code=31) */
    uint8_t req[44];
    memset(req, 0, sizeof(req));
    req[0] = 25;
    req[1] = 0; /* propagate = false */
    uint16_t len_words = 11;
    memcpy(req + 2, &len_words, 2);
    memcpy(req + 4, &requestor, 4);
    /* event_mask at [8..12] = 0 */

    uint8_t *ev = req + 12;
    ev[0] = 31; /* SelectionNotify */
    memcpy(ev + 4, &time, 4);
    memcpy(ev + 8, &requestor, 4);
    memcpy(ev + 12, &selection, 4);
    memcpy(ev + 16, &target, 4);
    memcpy(ev + 20, &property, 4);
    return write_exact(xfd_, req, sizeof(req));
}

void X11ClipboardClient::handle_selection_request(const uint8_t ev[32]) {
    uint32_t time = 0, owner = 0, requestor = 0, selection = 0, target = 0, prop = 0;
    memcpy(&time, ev + 4, 4);
    memcpy(&owner, ev + 8, 4);
    memcpy(&requestor, ev + 12, 4);
    memcpy(&selection, ev + 16, 4);
    memcpy(&target, ev + 20, 4);
    memcpy(&prop, ev + 24, 4);
    (void)owner;

    const uint32_t out_prop = (prop != 0) ? prop : target;
    uint32_t reply_prop = 0; /* None by default if target unsupported */

    if (selection == atom_clipboard_ || selection == atom_primary_) {
        if (target == atom_targets_) {
            uint32_t targets[5] = {
                atom_targets_,
                atom_utf8_string_,
                atom_text_plain_utf8_,
                atom_string_,
                atom_text_,
            };
            if (send_change_property(
                    requestor, out_prop, kAtomTypeAtom, 32,
                    targets, static_cast<uint32_t>(sizeof(targets)), 5u)) {
                reply_prop = out_prop;
            }
        } else if (target == atom_utf8_string_ ||
                   target == atom_text_plain_utf8_ ||
                   target == atom_string_ ||
                   target == atom_text_) {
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
            if (claim_selection(atom_clipboard_) && claim_selection(atom_primary_)) {
                applied_gen = wanted_gen;
            } else {
                close_x11();
            }
        }

        struct pollfd pfds[2];
        nfds_t nfds = 0;
        pfds[nfds++] = {wake_rd_, POLLIN, 0};
        if (xfd_ >= 0) {
            pfds[nfds++] = {xfd_, POLLIN, 0};
        }

        const int timeout_ms = (xfd_ < 0) ? 250 : -1;
        int rc = poll(pfds, nfds, timeout_ms);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (rc == 0) continue;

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
            const uint8_t code = pkt[0] & 0x7Fu;
            if (pkt[0] == 1) {
                /* Unexpected reply packet: drain any extra payload words cleanly */
                uint32_t extra_words = 0;
                memcpy(&extra_words, pkt + 4, 4);
                if (extra_words > 0 && extra_words <= 65536u) {
                    std::vector<uint8_t> skip(static_cast<size_t>(extra_words) * 4u);
                    if (!read_exact(xfd_, skip.data(), skip.size())) {
                        close_x11();
                    }
                }
            } else if (code == 30) {
                /* SelectionRequest */
                handle_selection_request(pkt);
            }
            /* SelectionClear (29) or other notifications require no reply */
        }
    }

    close_x11();
}
