/*
 * aegis-presenter (jniLibs/<abi>/libaegis_presenter.so, 16KB ELF aligned).
 * Crash-isolated privileged presentation engine: PR_SET_DUMPABLE=0, reverse display.sock
 * auth, Vulkan/CPU triple-buffered AHB swapchain, dmabuf.sock ingest, XTEST & clipboard bridge.
 */

#include <android/hardware_buffer.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "presenter_clipboard.h"
#include "presenter_common.h"
#include "presenter_vulkan.h"
#include "presenter_x11.h"
#include "presenter_xlorie_input.h"

std::atomic<bool> g_stop{false};

static void on_signal(int) {
    g_stop.store(true, std::memory_order_relaxed);
}

/* Calm matte obsidian graphite (#111315) standby canvas with minimal breathing monochrome ring */
static void render_standby_pattern(uint8_t *rgba, uint32_t w, uint32_t h, uint32_t seq, bool vk_ok) {
    (void)vk_ok;
    const uint8_t bg_bytes[4] = {0x11, 0x13, 0x15, 0xFF};
    uint32_t bg_px = 0;
    memcpy(&bg_px, bg_bytes, sizeof(bg_px));
    uint32_t *pixels = reinterpret_cast<uint32_t *>(rgba);
    const size_t total = static_cast<size_t>(w) * static_cast<size_t>(h);
    for (size_t i = 0; i < total; i++) {
        pixels[i] = bg_px;
    }
    if (w < 48 || h < 48) return;

    const double phase = 0.5 - 0.5 * std::cos(static_cast<double>(seq) * 0.055);
    const double ring_r = 38.0 + phase * (74.0 - 38.0);   /* #26 -> #4A */
    const double ring_g = 43.0 + phase * (85.0 - 43.0);   /* #2B -> #55 */
    const double ring_b = 50.0 + phase * (100.0 - 50.0);  /* #32 -> #64 */

    const double cx = (static_cast<double>(w) - 1.0) * 0.5;
    const double cy = (static_cast<double>(h) - 1.0) * 0.5;
    constexpr double kRadius = 18.0;
    constexpr int kBound = 22;

    const uint32_t x0 = (w / 2u > static_cast<uint32_t>(kBound)) ? (w / 2u - kBound) : 0u;
    const uint32_t y0 = (h / 2u > static_cast<uint32_t>(kBound)) ? (h / 2u - kBound) : 0u;
    const uint32_t x1 = (w / 2u + kBound < w) ? (w / 2u + kBound) : (w - 1u);
    const uint32_t y1 = (h / 2u + kBound < h) ? (h / 2u + kBound) : (h - 1u);

    for (uint32_t y = y0; y <= y1; y++) {
        uint8_t *row = rgba + static_cast<size_t>(y) * w * 4u;
        const double dy = static_cast<double>(y) - cy;
        for (uint32_t x = x0; x <= x1; x++) {
            const double dx = static_cast<double>(x) - cx;
            const double edge = std::fabs(std::sqrt(dx * dx + dy * dy) - kRadius);
            if (edge >= 1.5) continue;
            const double alpha = (edge <= 0.5) ? 1.0 : (1.5 - edge);
            row[x * 4 + 0] = static_cast<uint8_t>(17.0 + alpha * (ring_r - 17.0) + 0.5);
            row[x * 4 + 1] = static_cast<uint8_t>(19.0 + alpha * (ring_g - 19.0) + 0.5);
            row[x * 4 + 2] = static_cast<uint8_t>(21.0 + alpha * (ring_b - 21.0) + 0.5);
            row[x * 4 + 3] = 0xFF;
        }
    }
}

int main(int argc, char **argv) {
    prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
    prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    if (getppid() == 1) return 1;
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);

    std::string display_sock, host_dir;
    uint32_t app_uid = 0, lane_a_uid = 0, req_w = 1280, req_h = 720, req_hz = 60;
    bool token_stdin = false, test_pattern = false;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--display-sock") == 0 && i + 1 < argc) display_sock = argv[++i];
        else if (strcmp(argv[i], "--host-dir") == 0 && i + 1 < argc) host_dir = argv[++i];
        else if (strcmp(argv[i], "--app-uid") == 0 && i + 1 < argc) app_uid = static_cast<uint32_t>(strtoul(argv[++i], nullptr, 10));
        else if (strcmp(argv[i], "--lane-a-uid") == 0 && i + 1 < argc) lane_a_uid = static_cast<uint32_t>(strtoul(argv[++i], nullptr, 10));
        else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) req_w = static_cast<uint32_t>(strtoul(argv[++i], nullptr, 10));
        else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) req_h = static_cast<uint32_t>(strtoul(argv[++i], nullptr, 10));
        else if (strcmp(argv[i], "--refresh-hz") == 0 && i + 1 < argc) {
            uint32_t v = static_cast<uint32_t>(strtoul(argv[++i], nullptr, 10));
            if (v >= 30 && v <= 240) req_hz = v;
        }
        else if (strcmp(argv[i], "--token-stdin") == 0) token_stdin = true;
        else if (strcmp(argv[i], "--test-pattern") == 0) test_pattern = true;
    }

    if (display_sock.empty() || !token_stdin) {
        fprintf(stderr, "Usage: aegis-presenter --display-sock <path> --host-dir <dir> --app-uid <uid> --token-stdin\n");
        return 2;
    }

    char token_buf[128] = {};
    if (!fgets(token_buf, sizeof(token_buf), stdin)) {
        LOGE("Failed to read 256-bit auth token from stdin");
        return 1;
    }
    size_t tlen = strcspn(token_buf, "\r\n");
    if (tlen != AEGIS_DISPLAY_TOKEN_LEN) {
        LOGE("Invalid display token length %zu", tlen);
        return 1;
    }

    /* 1. Reverse-connect INWARD to App's filesystem-path display.sock */
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0) return 1;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, display_sock.c_str(), sizeof(addr.sun_path) - 1);

    bool connected = false;
    for (int attempt = 0; attempt < 30 && !g_stop.load(); attempt++) {
        if (connect(sock, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) == 0) {
            connected = true;
            break;
        }
        usleep(100'000);
    }
    if (!connected) {
        LOGE("connect(%s) failed: %s", display_sock.c_str(), strerror(errno));
        close(sock);
        return 1;
    }

    /* 2. Verify SO_PEERCRED == expected app_uid + mutual 256-bit token auth */
    struct ucred cred{};
    socklen_t clen = sizeof(cred);
    if (getsockopt(sock, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 || cred.uid != app_uid) {
        LOGE("SO_PEERCRED rejected: peer uid=%u expected=%u", cred.uid, app_uid);
        close(sock);
        return 1;
    }
    if (!write_exact(sock, token_buf, AEGIS_DISPLAY_TOKEN_LEN)) {
        close(sock);
        return 1;
    }
    char peer_tok[AEGIS_DISPLAY_TOKEN_LEN];
    if (!read_exact(sock, peer_tok, AEGIS_DISPLAY_TOKEN_LEN) ||
        !constant_time_eq(peer_tok, token_buf, AEGIS_DISPLAY_TOKEN_LEN)) {
        LOGE("Mutual display token verification failed");
        close(sock);
        return 1;
    }

    /* 3. Receive App's pre-allocated triple-buffered AHardwareBuffer swapchain */
    AegisDisplayHdr init_hdr{};
    AegisSwapchainInit init_msg{};
    if (!read_exact(sock, &init_hdr, sizeof(init_hdr)) ||
        init_hdr.type != AEGIS_DMSG_SWAPCHAIN_INIT ||
        init_hdr.payload_len != sizeof(init_msg) ||
        !read_exact(sock, &init_msg, sizeof(init_msg))) {
        LOGE("Failed to receive SWAPCHAIN_INIT");
        close(sock);
        return 1;
    }
    uint32_t sw_w = init_msg.width ? init_msg.width : req_w;
    uint32_t sw_h = init_msg.height ? init_msg.height : req_h;
    uint32_t sw_cnt = init_msg.count;
    if (sw_cnt == 0 || sw_cnt > AEGIS_SWAPCHAIN_MAX_BUFFERS) {
        LOGE("Invalid swapchain buffer count %u", sw_cnt);
        close(sock);
        return 1;
    }

    std::vector<AHardwareBuffer *> ahbs;
    ahbs.reserve(sw_cnt);
    for (uint32_t i = 0; i < sw_cnt; i++) {
        AHardwareBuffer *b = nullptr;
        if (AHardwareBuffer_recvHandleFromUnixSocket(sock, &b) != 0 || !b) {
            LOGE("AHardwareBuffer_recvHandleFromUnixSocket(%u) failed", i);
            for (auto *old : ahbs) AHardwareBuffer_release(old);
            close(sock);
            return 1;
        }
        ahbs.push_back(b);
    }

    /* 4. Initialize Vulkan AHB pipeline (200ms GPU canary) and send GPU status to App */
    AegisVulkanPresenter presenter;
    AegisGpuStatus gpu_status{};
    presenter.init(sw_w, sw_h, ahbs, gpu_status);

    std::mutex sock_write_mtx;
    send_packet(sock, sock_write_mtx, AEGIS_DMSG_GPU_STATUS, &gpu_status, sizeof(gpu_status));

    std::atomic<uint32_t> inflight_mask{0};
    std::atomic<int64_t> last_dmabuf_ms{0};
    std::atomic<bool> dmabuf_client_active{false};
    std::atomic<uint32_t> dmabuf_src_w{0};
    std::atomic<uint32_t> dmabuf_src_h{0};

    /* 5. Wire up X11 XTEST input client, Xlorie XI2 input client, & X11 clipboard bridge */
    X11TestClient x11;
    XlorieInputClient xlorie_input;
    X11ClipboardClient x11_clip;
    if (!host_dir.empty()) {
        std::string x0_sock = host_dir + "/X11-unix/X0";
        x11.set_socket_path(x0_sock);
        xlorie_input.set_socket_path(host_dir + "/.xaux/input.sock");
        xlorie_input.start_rx(
            [&](int32_t x, int32_t y) {
                if (g_stop.load(std::memory_order_relaxed)) return;
                int32_t tx = x;
                int32_t ty = y;
                if (dmabuf_client_active.load(std::memory_order_acquire)) {
                    uint32_t src_w = dmabuf_src_w.load(std::memory_order_acquire);
                    uint32_t src_h = dmabuf_src_h.load(std::memory_order_acquire);
                    if (src_w > 0 && src_h > 0 && sw_w > 0 && sw_h > 0) {
                        int64_t sx = (static_cast<int64_t>(x) * static_cast<int64_t>(sw_w)) / static_cast<int64_t>(src_w);
                        int64_t sy = (static_cast<int64_t>(y) * static_cast<int64_t>(sw_h)) / static_cast<int64_t>(src_h);
                        if (sx < 0) sx = 0;
                        if (sx >= static_cast<int64_t>(sw_w)) sx = static_cast<int64_t>(sw_w) - 1;
                        if (sy < 0) sy = 0;
                        if (sy >= static_cast<int64_t>(sw_h)) sy = static_cast<int64_t>(sw_h) - 1;
                        tx = static_cast<int32_t>(sx);
                        ty = static_cast<int32_t>(sy);
                    }
                }
                AegisPointerMove mv{tx, ty};
                (void)send_packet(sock, sock_write_mtx, AEGIS_DMSG_CURSOR_POS, &mv, sizeof(mv));
            },
            [&](uint8_t reason) {
                if (g_stop.load(std::memory_order_relaxed)) return;
                AegisEvdevReleased rel{reason, {0, 0, 0}};
                (void)send_packet(sock, sock_write_mtx, AEGIS_DMSG_EVDEV_RELEASED, &rel, sizeof(rel));
            });
        x11_clip.start(x0_sock, [&](const uint8_t *data, size_t len) {
            if (!data || len == 0 || len > AEGIS_CLIPBOARD_MAX_BYTES) return;
            if (g_stop.load(std::memory_order_relaxed)) return;
            (void)send_packet(sock, sock_write_mtx, AEGIS_DMSG_CLIPBOARD_CHANGED,
                              data, static_cast<uint32_t>(len));
        });
    }

    /* Input reader thread (App -> Presenter -> X11 XTEST + Xlorie XI2 input.sock) */
    std::thread input_thread([&]() {
        auto scale_fp16 = [&](int32_t &x_fp16, int32_t &y_fp16) {
            if (!dmabuf_client_active.load(std::memory_order_acquire)) return;
            uint32_t src_w = dmabuf_src_w.load(std::memory_order_acquire);
            uint32_t src_h = dmabuf_src_h.load(std::memory_order_acquire);
            if (src_w > 0 && src_h > 0 && sw_w > 0 && sw_h > 0) {
                int64_t sx = (static_cast<int64_t>(x_fp16) * static_cast<int64_t>(src_w)) / static_cast<int64_t>(sw_w);
                int64_t sy = (static_cast<int64_t>(y_fp16) * static_cast<int64_t>(src_h)) / static_cast<int64_t>(sw_h);
                if (sx < INT32_MIN) sx = INT32_MIN;
                if (sx > INT32_MAX) sx = INT32_MAX;
                if (sy < INT32_MIN) sy = INT32_MIN;
                if (sy > INT32_MAX) sy = INT32_MAX;
                x_fp16 = static_cast<int32_t>(sx);
                y_fp16 = static_cast<int32_t>(sy);
            }
        };
        while (!g_stop.load(std::memory_order_relaxed)) {
            AegisDisplayHdr hdr{};
            if (!read_exact(sock, &hdr, sizeof(hdr))) {
                g_stop.store(true, std::memory_order_relaxed);
                break;
            }
            if (hdr.type == AEGIS_DMSG_SHUTDOWN) {
                g_stop.store(true, std::memory_order_relaxed);
                break;
            }
            if (hdr.type == AEGIS_DMSG_FRAME_CONSUMED && hdr.payload_len == sizeof(AegisFrameToken)) {
                AegisFrameToken tok{};
                if (!read_exact(sock, &tok, sizeof(tok))) break;
                if (tok.buffer_idx < sw_cnt) {
                    inflight_mask.fetch_and(~(1u << tok.buffer_idx), std::memory_order_release);
                }
            } else if (hdr.type == AEGIS_DMSG_POINTER_MOVE && hdr.payload_len == sizeof(AegisPointerMove)) {
                AegisPointerMove mv{};
                if (!read_exact(sock, &mv, sizeof(mv))) break;
                int32_t tx = mv.x;
                int32_t ty = mv.y;
                uint32_t src_w = 0;
                uint32_t src_h = 0;
                if (dmabuf_client_active.load(std::memory_order_acquire)) {
                    src_w = dmabuf_src_w.load(std::memory_order_acquire);
                    src_h = dmabuf_src_h.load(std::memory_order_acquire);
                }
                if (src_w > 0 && src_h > 0 && sw_w > 0 && sw_h > 0) {
                    tx = static_cast<int32_t>((static_cast<int64_t>(mv.x) * src_w) / sw_w);
                    ty = static_cast<int32_t>((static_cast<int64_t>(mv.y) * src_h) / sw_h);
                }
                xlorie_input.notify_pointer_move();
                x11.inject_motion(tx, ty);
            } else if (hdr.type == AEGIS_DMSG_POINTER_BUTTON && hdr.payload_len == sizeof(AegisPointerButton)) {
                AegisPointerButton btn{};
                if (!read_exact(sock, &btn, sizeof(btn))) break;
                x11.inject_button(btn.button, btn.pressed != 0);
            } else if (hdr.type == AEGIS_DMSG_KEY_EVENT && hdr.payload_len == sizeof(AegisKeyEvent)) {
                AegisKeyEvent kev{};
                if (!read_exact(sock, &kev, sizeof(kev))) break;
                x11.inject_key(kev.code, kev.pressed != 0, kev.is_keysym != 0);
            } else if (hdr.type == AEGIS_DMSG_SMOOTH_SCROLL && hdr.payload_len == sizeof(AegisSmoothScroll)) {
                AegisSmoothScroll sc{};
                if (!read_exact(sock, &sc, sizeof(sc))) break;
                xlorie_input.send_smooth_scroll(sc.dx_1000, sc.dy_1000, x11);
            } else if (hdr.type == AEGIS_DMSG_TOUCH_EVENT && hdr.payload_len == sizeof(AegisTouchEvent)) {
                AegisTouchEvent tev{};
                if (!read_exact(sock, &tev, sizeof(tev))) break;
                if (tev.phase != AEGIS_TOUCH_CANCEL_ALL) {
                    scale_fp16(tev.x_fp16, tev.y_fp16);
                }
                xlorie_input.send_touch_event(tev);
            } else if (hdr.type == AEGIS_DMSG_STYLUS_EVENT && hdr.payload_len == sizeof(AegisStylusEvent)) {
                AegisStylusEvent sev{};
                if (!read_exact(sock, &sev, sizeof(sev))) break;
                scale_fp16(sev.x_fp16, sev.y_fp16);
                xlorie_input.send_stylus_event(sev);
            } else if (hdr.type == AEGIS_DMSG_SET_CLIPBOARD && hdr.payload_len <= AEGIS_CLIPBOARD_MAX_BYTES) {
                std::string clip_utf8(hdr.payload_len, '\0');
                if (hdr.payload_len > 0 && !read_exact(sock, clip_utf8.data(), hdr.payload_len)) break;
                x11_clip.set_clipboard(std::move(clip_utf8));
            } else if (hdr.type == AEGIS_DMSG_SET_CLIPBOARD_SYNC && hdr.payload_len == 1) {
                uint8_t sync_flag = 0;
                if (!read_exact(sock, &sync_flag, 1)) break;
                x11_clip.set_sync_enabled(sync_flag != 0);
            } else {
                uint8_t discard[256];
                uint32_t rem = hdr.payload_len;
                bool ok = true;
                while (rem > 0) {
                    uint32_t chunk = (rem > sizeof(discard)) ? static_cast<uint32_t>(sizeof(discard)) : rem;
                    if (!read_exact(sock, discard, chunk)) {
                        ok = false;
                        break;
                    }
                    rem -= chunk;
                }
                if (!ok) break;
            }
        }
        xlorie_input.send_touch_cancel_all();
    });

    /* 6. Main dynamic-Hz render loop + hardened multiplexed zero-copy DMA-BUF/memfd receiver thread */
    std::mutex present_mtx;
    std::atomic<uint32_t> next_slot{0};
    std::atomic<uint32_t> seq{1};

    auto acquire_free_slot = [&]() -> uint32_t {
        for (int wait_it = 0; wait_it < 16; wait_it++) {
            uint32_t mask = inflight_mask.load(std::memory_order_acquire);
            uint32_t start = next_slot.load(std::memory_order_relaxed);
            for (uint32_t off = 0; off < sw_cnt; off++) {
                uint32_t cand = (start + off) % sw_cnt;
                if ((mask & (1u << cand)) == 0) {
                    next_slot.store((cand + 1u) % sw_cnt, std::memory_order_relaxed);
                    return cand;
                }
            }
            if (g_stop.load(std::memory_order_relaxed)) break;
            usleep(1000);
        }
        return next_slot.fetch_add(1, std::memory_order_relaxed) % sw_cnt;
    };

    std::string dmabuf_sock_path = host_dir.empty() ? "" : (host_dir + "/dmabuf.sock");
    std::thread dmabuf_thread([&]() {
        if (dmabuf_sock_path.empty()) return;
        unlink(dmabuf_sock_path.c_str());
        int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (srv < 0) return;
        struct sockaddr_un srv_addr{};
        srv_addr.sun_family = AF_UNIX;
        if (dmabuf_sock_path.size() >= sizeof(srv_addr.sun_path)) {
            close(srv);
            return;
        }
        strncpy(srv_addr.sun_path, dmabuf_sock_path.c_str(), sizeof(srv_addr.sun_path) - 1);
        if (bind(srv, reinterpret_cast<struct sockaddr *>(&srv_addr), sizeof(srv_addr)) != 0) {
            close(srv);
            return;
        }
        struct stat bind_st{};
        bool has_bind_st = (lstat(dmabuf_sock_path.c_str(), &bind_st) == 0);
        chmod(dmabuf_sock_path.c_str(), 0666);
        listen(srv, 8);
        LOGI("Listening for zero-copy DMA-BUF/memfd frames on %s (vk_dmabuf=%d, lane_a_uid=%u)",
             dmabuf_sock_path.c_str(), presenter.has_dmabuf_import() ? 1 : 0, lane_a_uid);

        struct DmabufClient {
            int fd = -1;
            uid_t uid = 0;
            int64_t last_active_ms = 0;
            bool has_presented = false;
        };
        constexpr size_t MAX_DMABUF_CLIENTS = 4;
        constexpr int64_t NONROOT_IDLE_TIMEOUT_MS = 5000;
        std::vector<DmabufClient> clients;
        std::vector<uint8_t> dmabuf_scratch;
        std::vector<uint8_t> dmabuf_io_buf;

        auto steady_ms = []() -> int64_t {
            return std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
        };

        auto update_client_active_flag = [&]() {
            bool any_presented = false;
            for (const auto &c : clients) {
                if (c.has_presented) {
                    any_presented = true;
                    break;
                }
            }
            dmabuf_client_active.store(any_presented, std::memory_order_release);
        };

        while (!g_stop.load(std::memory_order_relaxed)) {
            std::vector<struct pollfd> pfds;
            pfds.reserve(1 + clients.size());
            pfds.push_back({srv, POLLIN, 0});
            for (const auto &c : clients) {
                pfds.push_back({c.fd, POLLIN, 0});
            }

            int pr = poll(pfds.data(), static_cast<nfds_t>(pfds.size()), 200);
            int64_t tick_ms = steady_ms();

            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }

            for (size_t idx = clients.size(); idx > 0; idx--) {
                size_t ci = idx - 1;
                short rev = (1 + ci < pfds.size()) ? pfds[1 + ci].revents : 0;

                if ((rev & (POLLERR | POLLNVAL)) != 0) {
                    close(clients[ci].fd);
                    clients.erase(clients.begin() + static_cast<ptrdiff_t>(ci));
                    continue;
                }

                if ((rev & (POLLIN | POLLHUP)) != 0) {
                    int cfd = clients[ci].fd;
                    AegisDmabufFrameMsg fmsg{};
                    struct iovec iov{&fmsg, sizeof(fmsg)};
                    alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 4)];
                    struct msghdr msg{};
                    msg.msg_iov = &iov;
                    msg.msg_iovlen = 1;
                    msg.msg_control = cbuf;
                    msg.msg_controllen = sizeof(cbuf);

                    ssize_t n = recvmsg(cfd, &msg, MSG_CMSG_CLOEXEC);
                    std::vector<int> recv_fds;
                    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                            if (cm->cmsg_len >= CMSG_LEN(0)) {
                                size_t dbytes = cm->cmsg_len - CMSG_LEN(0);
                                size_t cnt = dbytes / sizeof(int);
                                const uint8_t *dp = CMSG_DATA(cm);
                                for (size_t k = 0; k < cnt; k++) {
                                    int fd = -1;
                                    memcpy(&fd, dp + k * sizeof(int), sizeof(int));
                                    if (fd >= 0) recv_fds.push_back(fd);
                                }
                            }
                        }
                    }
                    if (n != static_cast<ssize_t>(sizeof(fmsg)) ||
                        (msg.msg_flags & MSG_CTRUNC) != 0 ||
                        recv_fds.size() != 1 ||
                        fmsg.magic != AEGIS_DMABUF_MAGIC) {
                        for (int fd : recv_fds) close(fd);
                        close(cfd);
                        clients.erase(clients.begin() + static_cast<ptrdiff_t>(ci));
                        continue;
                    }
                    int recv_fd = recv_fds[0];
                    clients[ci].last_active_ms = tick_ms;

                    bool presented = false;
                    uint32_t out_seq = 0;
                    {
                        if (fmsg.width >= 1 && fmsg.width <= 8192u && fmsg.height >= 1 && fmsg.height <= 8192u) {
                            last_dmabuf_ms.store(tick_ms, std::memory_order_release);
                        }

                        std::lock_guard<std::mutex> plk(present_mtx);
                        uint32_t slot = acquire_free_slot();
                        if (fmsg.kind == AEGIS_DMABUF_KIND_DMABUF && presenter.has_dmabuf_import()) {
                            presented = presenter.present_dmabuf_fd(
                                slot, recv_fd, fmsg.width, fmsg.height, fmsg.stride, fmsg.format, fmsg.offset);
                        }
                        if (!presented) {
                            presented = presenter.present_memfd_fd(
                                slot, recv_fd, fmsg.kind, fmsg.width, fmsg.height, fmsg.stride,
                                fmsg.format, fmsg.offset, dmabuf_scratch, dmabuf_io_buf);
                        }
                        if (presented) {
                            out_seq = seq.fetch_add(1);
                            inflight_mask.fetch_or(1u << slot, std::memory_order_release);
                            AegisFrameToken tok{slot, out_seq};
                            if (!send_packet(sock, sock_write_mtx, AEGIS_DMSG_FRAME_READY, &tok, sizeof(tok))) {
                                g_stop.store(true, std::memory_order_relaxed);
                            }
                            int64_t done_ms = steady_ms();
                            last_dmabuf_ms.store(done_ms, std::memory_order_release);
                            dmabuf_src_w.store(fmsg.width, std::memory_order_release);
                            dmabuf_src_h.store(fmsg.height, std::memory_order_release);
                            clients[ci].has_presented = true;
                            dmabuf_client_active.store(true, std::memory_order_release);
                        }
                    }
                    close(recv_fd);
                    uint32_t ack = presented ? out_seq : 0u;
                    if (!write_exact(cfd, &ack, sizeof(ack))) {
                        close(cfd);
                        clients.erase(clients.begin() + static_cast<ptrdiff_t>(ci));
                    }
                } else if (clients[ci].uid != 0 && (tick_ms - clients[ci].last_active_ms) > NONROOT_IDLE_TIMEOUT_MS) {
                    close(clients[ci].fd);
                    clients.erase(clients.begin() + static_cast<ptrdiff_t>(ci));
                }
            }

            if (pr > 0 && (pfds[0].revents & POLLIN) != 0) {
                int cfd = accept4(srv, nullptr, nullptr, SOCK_CLOEXEC);
                if (cfd >= 0) {
                    struct ucred dcred{};
                    socklen_t dclen = sizeof(dcred);
                    bool uid_ok = (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &dcred, &dclen) == 0) &&
                                  (dcred.uid == 0 || (lane_a_uid > 0 ? dcred.uid == lane_a_uid : dcred.uid >= 60000));
                    if (!uid_ok) {
                        LOGE("Rejected unauthorized dmabuf.sock peer uid=%u (expected 0 or %u)", dcred.uid, lane_a_uid);
                        close(cfd);
                    } else {
                        if (clients.size() >= MAX_DMABUF_CLIENTS) {
                            if (dcred.uid == 0) {
                                size_t evict_idx = 0;
                                bool found_nonroot = false;
                                for (size_t i = 0; i < clients.size(); i++) {
                                    if (clients[i].uid != 0) {
                                        if (!found_nonroot || clients[i].last_active_ms < clients[evict_idx].last_active_ms) {
                                            evict_idx = i;
                                            found_nonroot = true;
                                        }
                                    }
                                }
                                close(clients[evict_idx].fd);
                                clients.erase(clients.begin() + static_cast<ptrdiff_t>(evict_idx));
                            } else {
                                close(cfd);
                                cfd = -1;
                            }
                        }
                        if (cfd >= 0) {
                            struct timeval tv{2, 0};
                            setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
                            setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
                            clients.push_back(DmabufClient{cfd, dcred.uid, tick_ms, false});
                        }
                    }
                }
            }
            update_client_active_flag();
        }
        for (auto &c : clients) close(c.fd);
        clients.clear();
        dmabuf_client_active.store(false, std::memory_order_release);
        close(srv);
        if (has_bind_st) {
            struct stat cur_st{};
            if (lstat(dmabuf_sock_path.c_str(), &cur_st) == 0 &&
                cur_st.st_dev == bind_st.st_dev &&
                cur_st.st_ino == bind_st.st_ino) {
                unlink(dmabuf_sock_path.c_str());
            }
        }
    });

    std::vector<uint8_t> cpu_scratch(static_cast<size_t>(sw_w) * sw_h * 4u);

    while (!g_stop.load(std::memory_order_relaxed)) {
        auto frame_start = std::chrono::steady_clock::now();
        auto now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            frame_start.time_since_epoch()).count();
        bool dmabuf_active = !test_pattern &&
                             (dmabuf_client_active.load(std::memory_order_acquire) ||
                              (now_ms - last_dmabuf_ms.load(std::memory_order_acquire)) < 2000);

        if (dmabuf_active) {
            x11.ensure_connected();
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
            continue;
        }

        uint8_t *dst_buf = cpu_scratch.data();
        render_standby_pattern(dst_buf, sw_w, sw_h, seq.load(), presenter.is_vulkan_active());

        {
            std::lock_guard<std::mutex> plk(present_mtx);
            auto recheck_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            if (test_pattern ||
                (!dmabuf_client_active.load(std::memory_order_acquire) &&
                 (recheck_ms - last_dmabuf_ms.load(std::memory_order_acquire)) >= 2000)) {
                uint32_t slot = acquire_free_slot();
                if (presenter.present_rgba(slot, dst_buf)) {
                    inflight_mask.fetch_or(1u << slot, std::memory_order_release);
                    AegisFrameToken tok{slot, seq.fetch_add(1)};
                    if (!send_packet(sock, sock_write_mtx, AEGIS_DMSG_FRAME_READY, &tok, sizeof(tok))) {
                        g_stop.store(true, std::memory_order_relaxed);
                        break;
                    }
                }
            }
        }

        auto elapsed = std::chrono::steady_clock::now() - frame_start;
        auto target = std::chrono::microseconds(1000000u / req_hz);
        if (elapsed < target) {
            std::this_thread::sleep_for(target - elapsed);
        }
    }

    shutdown(sock, SHUT_RDWR);
    if (input_thread.joinable()) input_thread.join();
    xlorie_input.stop();
    x11_clip.stop();
    if (dmabuf_thread.joinable()) dmabuf_thread.join();
    close(sock);
    LOGI("aegis-presenter exited cleanly (frames presented=%u)", seq.load() - 1);
    return 0;
}
