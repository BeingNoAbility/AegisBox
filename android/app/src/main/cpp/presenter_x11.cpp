/*
 * Wire-Level X11 + XTEST Client (Zero libX11 dependency!)
 */

#include "presenter_x11.h"
#include "presenter_common.h"

#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <vector>

X11TestClient::~X11TestClient() {
    disconnect();
}

void X11TestClient::set_socket_path(const std::string &path) {
    sock_path_ = path;
}

bool X11TestClient::ensure_connected() {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ >= 0) return true;
    return connect_locked();
}

void X11TestClient::disconnect() {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
    xtest_opcode_ = 0;
    keysym_map_.clear();
}

void X11TestClient::inject_motion(int32_t x, int32_t y) {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ < 0 && !connect_locked()) return;
    if (xtest_opcode_ == 0) return;
    // XTestFakeInput: type=6 (MotionNotify), detail=0 (absolute)
    send_fake_input_locked(6, 0, static_cast<int16_t>(x), static_cast<int16_t>(y));
}

void X11TestClient::inject_button(uint32_t button, bool pressed) {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ < 0 && !connect_locked()) return;
    if (xtest_opcode_ == 0) return;
    // type=4 (ButtonPress), type=5 (ButtonRelease)
    send_fake_input_locked(pressed ? 4 : 5, static_cast<uint8_t>(button), 0, 0);
}

void X11TestClient::inject_key(uint32_t code, bool pressed, bool is_keysym) {
    std::lock_guard<std::mutex> lk(mtx_);
    if (fd_ < 0 && !connect_locked()) return;
    if (xtest_opcode_ == 0) return;

    uint8_t keycode = 0;
    bool need_shift = false;
    if (!is_keysym) {
        keycode = static_cast<uint8_t>(code);
    } else {
        auto it = keysym_map_.find(code);
        if (it != keysym_map_.end()) {
            keycode = it->second.first;
            need_shift = it->second.second;
        } else if (code >= 0x01000000u && code <= 0x0110FFFFu && unicode_scratch_keycode_ != 0) {
            /* Dynamically map Unicode KeySym (e.g. CJK / IME) onto scratch keycode via ChangeKeyboardMapping (opcode 100) */
            if (pressed) {
                bind_unicode_scratch_locked(code);
            }
            keycode = unicode_scratch_keycode_;
            need_shift = false;
        } else {
            return;
        }
    }
    if (keycode == 0) return;

    if (need_shift && shift_keycode_ != 0 && pressed) {
        send_fake_input_locked(2, shift_keycode_, 0, 0);
    }
    send_fake_input_locked(pressed ? 2 : 3, keycode, 0, 0);
    if (need_shift && shift_keycode_ != 0 && !pressed) {
        send_fake_input_locked(3, shift_keycode_, 0, 0);
    }
}

void X11TestClient::bind_unicode_scratch_locked(uint32_t keysym) {
    if (fd_ < 0 || unicode_scratch_keycode_ == 0) return;
    // X11 ChangeKeyboardMapping (opcode=100, keycode_count=1, length=3 words=12 bytes, first=scratch, syms_per_kc=1)
    uint8_t req[12];
    memset(req, 0, sizeof(req));
    req[0] = 100;
    req[1] = 1;
    uint16_t len_words = 3;
    memcpy(req + 2, &len_words, 2);
    req[4] = unicode_scratch_keycode_;
    req[5] = 1;
    memcpy(req + 8, &keysym, 4);
    (void)write_exact(fd_, req, sizeof(req));
}

void X11TestClient::send_fake_input_locked(uint8_t ev_type, uint8_t detail, int16_t rx, int16_t ry) {
    // XTestFakeInput request (36 bytes = 9 32-bit words)
    uint8_t req[36];
    memset(req, 0, sizeof(req));
    req[0] = xtest_opcode_;
    req[1] = 2;
    uint16_t len_words = 9;
    memcpy(req + 2, &len_words, 2);
    req[4] = ev_type;
    req[5] = detail;
    memcpy(req + 12, &root_window_, 4);
    memcpy(req + 24, &rx, 2);
    memcpy(req + 26, &ry, 2);
    if (!write_exact(fd_, req, sizeof(req))) {
        close(fd_);
        fd_ = -1;
        xtest_opcode_ = 0;
    }
}

bool X11TestClient::connect_locked() {
    if (sock_path_.empty()) return false;
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return false;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sock_path_.c_str(), sizeof(addr.sun_path) - 1);
    if (connect(s, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0) {
        close(s);
        return false;
    }
    struct timeval tv{2, 0};
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    // 1. X11 connection setup (little-endian 'l', protocol 11.0, no auth)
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
    std::vector<uint8_t> body(static_cast<size_t>(extra_words) * 4);
    if (!read_exact(s, body.data(), body.size()) || body.size() < 40) {
        close(s);
        return false;
    }
    uint16_t vendor_len = 0;
    memcpy(&vendor_len, body.data() + 16, 2);
    uint8_t num_formats = body[21];
    min_keycode_ = body[26];
    max_keycode_ = body[27];
    size_t vendor_pad = (vendor_len + 3u) & ~3u;
    size_t screen_off = 32u + vendor_pad + static_cast<size_t>(num_formats) * 8u;
    if (screen_off + 4 <= body.size()) {
        memcpy(&root_window_, body.data() + screen_off, 4);
    }

    // 2. QueryExtension("XTEST") (opcode 98, len = 4 words = 16 bytes)
    uint8_t qext[16];
    memset(qext, 0, sizeof(qext));
    qext[0] = 98;
    uint16_t qlen = 4;
    uint16_t nlen = 5;
    memcpy(qext + 2, &qlen, 2);
    memcpy(qext + 4, &nlen, 2);
    memcpy(qext + 8, "XTEST", 5);
    if (!write_exact(s, qext, sizeof(qext))) {
        close(s);
        return false;
    }
    uint8_t qrep[32];
    if (!read_exact(s, qrep, sizeof(qrep)) || qrep[0] != 1 || qrep[8] == 0) {
        LOGE("XTEST extension not available on X11 server");
        close(s);
        return false;
    }
    xtest_opcode_ = qrep[9];

    // 3. GetKeyboardMapping (opcode 101) to map X11 KeySyms -> (keycode, shift)
    uint8_t km_req[8];
    memset(km_req, 0, sizeof(km_req));
    km_req[0] = 101;
    uint16_t km_len = 2;
    memcpy(km_req + 2, &km_len, 2);
    km_req[4] = min_keycode_;
    uint8_t count = static_cast<uint8_t>(max_keycode_ - min_keycode_ + 1);
    km_req[5] = count;
    if (write_exact(s, km_req, sizeof(km_req))) {
        uint8_t km_rep[32];
        if (read_exact(s, km_rep, sizeof(km_rep)) && km_rep[0] == 1) {
            uint8_t syms_per_code = km_rep[1];
            uint32_t words = 0;
            memcpy(&words, km_rep + 4, 4);
            std::vector<uint32_t> syms(words);
            if (words > 0 && read_exact(s, syms.data(), words * 4)) {
                keysym_map_.clear();
                unicode_scratch_keycode_ = 0;
                for (uint8_t i = 0; i < count; i++) {
                    uint8_t kc = static_cast<uint8_t>(min_keycode_ + i);
                    size_t base = static_cast<size_t>(i) * syms_per_code;
                    bool any_mapped = false;
                    if (base < syms.size() && syms[base] != 0) {
                        any_mapped = true;
                        uint32_t k0 = syms[base];
                        if (k0 == 0xFFE1) shift_keycode_ = kc; // XK_Shift_L
                        if (keysym_map_.find(k0) == keysym_map_.end()) {
                            keysym_map_[k0] = {kc, false};
                        }
                    }
                    if (syms_per_code >= 2 && base + 1 < syms.size() && syms[base + 1] != 0) {
                        any_mapped = true;
                        uint32_t k1 = syms[base + 1];
                        if (keysym_map_.find(k1) == keysym_map_.end()) {
                            keysym_map_[k1] = {kc, true};
                        }
                    }
                    if (!any_mapped && kc >= 8) {
                        unicode_scratch_keycode_ = kc;
                    }
                }
                if (unicode_scratch_keycode_ == 0 && max_keycode_ >= 247) {
                    unicode_scratch_keycode_ = max_keycode_;
                }
            }
        }
    }

    fd_ = s;
    LOGI("Connected to container X11 server %s (root=0x%x, XTEST opcode=%u, keysyms=%zu)",
         sock_path_.c_str(), root_window_, xtest_opcode_, keysym_map_.size());
    return true;
}
