/*
 * AegisBox Xlorie Native XI2 & Evdev Input Bridge (Smooth Scroll + Multi-Touch + Stylus + Evdev).
 *
 * Runs strictly on the Xorg main thread via SetNotifyFd (ZERO extra threads):
 * - Accepts root-only (SO_PEERCRED uid == 0) presenter connections on <host_dir>/.xaux/input.sock
 *   and daemon native evdev connections on <host_dir>/.xaux/evdev.sock.
 * - Non-blocking partial/coalesced AegisDisplayHdr framing with bounded reads per wake.
 * - Dispatches input.sock:
 *   - AEGIS_DMSG_SHOW_CURSOR  -> lorieSetCursorVisible(TRUE)
 *   - AEGIS_DMSG_SMOOTH_SCROLL -> QueuePointerEvents(lorieMouse, axis 2/3 relative)
 *   - AEGIS_DMSG_TOUCH_EVENT  -> QueueTouchEvents(lorieTouch, XI_TouchBegin/Update/End, 20 slots)
 *   - AEGIS_DMSG_STYLUS_EVENT -> lazy lorieSetStylusEnabled(TRUE) + loriePen/lorieEraser valuators 0..5
 * - Dispatches evdev.sock:
 *   - AEGIS_EVDEV_KEY         -> deduplicated QueueKeyboardEvents(lorieKeyboard, code + 8)
 *   - AEGIS_EVDEV_REL         -> QueuePointerEvents(lorieMouse, POINTER_RELATIVE | POINTER_ACCELERATE)
 *   - AEGIS_EVDEV_BTN         -> deduplicated QueuePointerEvents(lorieMouse, buttons {1,2,3,8,9,10})
 *   - AEGIS_EVDEV_SCROLL      -> smooth scroll valuators 2/3
 *   - AEGIS_EVDEV_RELEASE_ALL -> release all held evdev keys/buttons + push CURSOR_POS / EVDEV_RELEASED
 * - Always flushes active touches / stylus buttons on input.sock disconnect and held evdev keys /
 *   buttons on evdev.sock disconnect without cross-affecting the other socket.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif

#include <errno.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#ifdef HAVE_DIX_CONFIG_H
#include <dix-config.h>
#endif

#include <android/log.h>
#include <X11/X.h>
#include <X11/extensions/XI2.h>

#include "scrnintstr.h"
#include "inputstr.h"
#include "inpututils.h"
#include "mipointer.h"
#include "eventstr.h"
#include "os.h"
#include "lorie.h"

#include "aegis_display_proto.h"

#define ILOGW(...) __android_log_print(ANDROID_LOG_WARN, "AegisXlorieInput", __VA_ARGS__)

#define AEGIS_MAX_TOUCH_SLOTS  20
#define AEGIS_INPUT_RX_BUF_CAP 4096u
#define AEGIS_INPUT_MAX_PAYLOAD 256u
#define AEGIS_INPUT_MAX_READS_PER_WAKE 64
#define AEGIS_CURSOR_PUSH_INTERVAL_MS 66ULL

extern DeviceIntPtr lorieMouse, lorieTouch, lorieKeyboard, loriePen, lorieEraser;

/* Exported hooks (prototypes declared here to satisfy -Wmissing-declarations) */
void aegis_xlorie_set_input_fd(int listen_fd);
void aegis_xlorie_set_evdev_fd(int listen_fd);
void aegis_xlorie_register_input_fds(void);

typedef struct {
    bool active;
    uint32_t id;
    double last_x;
    double last_y;
} AegisTouchSlot;

static int g_input_listen_fd = -1;
static int g_input_client_fd = -1;
static uint8_t g_rx_buf[AEGIS_INPUT_RX_BUF_CAP];
static size_t g_rx_len = 0;

static int g_evdev_listen_fd = -1;
static int g_evdev_client_fd = -1;
static uint8_t g_evdev_rx_buf[AEGIS_INPUT_RX_BUF_CAP];
static size_t g_evdev_rx_len = 0;
static uint8_t g_evdev_pressed_keys[32];
static uint16_t g_evdev_pressed_buttons = 0u;
static int32_t g_last_pushed_cx = -1;
static int32_t g_last_pushed_cy = -1;
static uint64_t g_last_cursor_push_ms = 0;

static AegisTouchSlot g_touches[AEGIS_MAX_TOUCH_SLOTS];
static DeviceIntPtr g_stylus_dev = NULL;
static uint8_t g_stylus_buttons = 0;

static double clamp_double(double v, double lo, double hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

static ScreenPtr active_screen(void) {
    if (screenInfo.numScreens <= 0) return NULL;
    ScreenPtr scr = screenInfo.screens[0];
    if (!scr || scr->width <= 0 || scr->height <= 0) return NULL;
    return scr;
}

static void cancel_all_touches(void) {
    bool can_queue = (lorieTouch != NULL && lorieTouch->enabled);
    if (can_queue) {
        input_lock();
    }
    for (int i = 0; i < AEGIS_MAX_TOUCH_SLOTS; i++) {
        if (!g_touches[i].active) continue;
        if (can_queue) {
            ValuatorMask mask;
            valuator_mask_zero(&mask);
            valuator_mask_set_double(&mask, 0, g_touches[i].last_x);
            valuator_mask_set_double(&mask, 1, g_touches[i].last_y);
            QueueTouchEvents(lorieTouch, XI_TouchEnd, g_touches[i].id, 0, &mask);
        }
        g_touches[i].active = false;
    }
    if (can_queue) {
        input_unlock();
    }
}

static void release_stylus_buttons(void) {
    if (g_stylus_buttons != 0u && g_stylus_dev != NULL && g_stylus_dev->enabled) {
        input_lock();
        for (int b = 0; b < 3; b++) {
            if ((g_stylus_buttons & (uint8_t)(1u << b)) != 0u) {
                QueuePointerEvents(g_stylus_dev, ButtonRelease, b + 1, POINTER_RELATIVE, NULL);
            }
        }
        input_unlock();
    }
    g_stylus_buttons = 0u;
    g_stylus_dev = NULL;
}

static void close_input_client(void) {
    cancel_all_touches();
    release_stylus_buttons();
    if (g_input_client_fd >= 0) {
        RemoveNotifyFd(g_input_client_fd);
        close(g_input_client_fd);
        g_input_client_fd = -1;
    }
    g_rx_len = 0;
}

static int find_touch_slot(uint32_t id) {
    for (int i = 0; i < AEGIS_MAX_TOUCH_SLOTS; i++) {
        if (g_touches[i].active && g_touches[i].id == id) {
            return i;
        }
    }
    return -1;
}

static int alloc_touch_slot(void) {
    for (int i = 0; i < AEGIS_MAX_TOUCH_SLOTS; i++) {
        if (!g_touches[i].active) {
            return i;
        }
    }
    return -1;
}

static void handle_smooth_scroll(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisSmoothScroll)) return;
    AegisSmoothScroll msg;
    memcpy(&msg, payload, sizeof(msg));

    lorieSetCursorVisible(TRUE);
    if (!lorieMouse || !lorieMouse->enabled) return;

    ValuatorMask mask;
    if (msg.dx_1000 != 0) {
        valuator_mask_zero(&mask);
        valuator_mask_set_double(&mask, 2, (double)msg.dx_1000 / 1000.0);
        input_lock();
        QueuePointerEvents(lorieMouse, MotionNotify, 0, POINTER_RELATIVE, &mask);
        input_unlock();
    }
    if (msg.dy_1000 != 0) {
        valuator_mask_zero(&mask);
        valuator_mask_set_double(&mask, 3, (double)msg.dy_1000 / 1000.0);
        input_lock();
        QueuePointerEvents(lorieMouse, MotionNotify, 0, POINTER_RELATIVE, &mask);
        input_unlock();
    }
}

static void handle_touch_event(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisTouchEvent)) return;
    AegisTouchEvent msg;
    memcpy(&msg, payload, sizeof(msg));

    if (msg.phase == AEGIS_TOUCH_CANCEL_ALL) {
        cancel_all_touches();
        return;
    }

    ScreenPtr pScreen = active_screen();
    if (!pScreen || !lorieTouch || !lorieTouch->enabled) return;

    double px_x = (double)msg.x_fp16 / 65536.0;
    double px_y = (double)msg.y_fp16 / 65536.0;
    double sx = clamp_double(px_x * 65535.0 / (double)pScreen->width, 0.0, 65535.0);
    double sy = clamp_double(px_y * 65535.0 / (double)pScreen->height, 0.0, 65535.0);

    ValuatorMask mask;
    valuator_mask_zero(&mask);
    valuator_mask_set_double(&mask, 0, sx);
    valuator_mask_set_double(&mask, 1, sy);

    int idx = find_touch_slot(msg.touch_id);
    switch (msg.phase) {
    case AEGIS_TOUCH_BEGIN:
        if (idx >= 0) {
            g_touches[idx].last_x = sx;
            g_touches[idx].last_y = sy;
            input_lock();
            QueueTouchEvents(lorieTouch, XI_TouchUpdate, msg.touch_id, 0, &mask);
            input_unlock();
        } else {
            int slot = alloc_touch_slot();
            if (slot < 0) return;
            g_touches[slot].active = true;
            g_touches[slot].id = msg.touch_id;
            g_touches[slot].last_x = sx;
            g_touches[slot].last_y = sy;
            input_lock();
            QueueTouchEvents(lorieTouch, XI_TouchBegin, msg.touch_id, 0, &mask);
            input_unlock();
            lorieSetCursorVisible(FALSE);
        }
        break;
    case AEGIS_TOUCH_UPDATE:
        if (idx >= 0) {
            g_touches[idx].last_x = sx;
            g_touches[idx].last_y = sy;
            input_lock();
            QueueTouchEvents(lorieTouch, XI_TouchUpdate, msg.touch_id, 0, &mask);
            input_unlock();
        }
        break;
    case AEGIS_TOUCH_END:
        if (idx >= 0) {
            g_touches[idx].active = false;
            input_lock();
            QueueTouchEvents(lorieTouch, XI_TouchEnd, msg.touch_id, 0, &mask);
            input_unlock();
        }
        break;
    default:
        break;
    }
}

static void handle_stylus_event(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisStylusEvent)) return;
    AegisStylusEvent msg;
    memcpy(&msg, payload, sizeof(msg));

    ScreenPtr pScreen = active_screen();
    if (!pScreen) return;

    if (loriePen == NULL || lorieEraser == NULL) {
        lorieSetStylusEnabled(TRUE);
    }

    DeviceIntPtr dev = ((msg.flags & AEGIS_STYLUS_FLAG_ERASER) != 0u) ? lorieEraser : loriePen;
    if (!dev || !dev->enabled) return;

    if (g_stylus_dev != NULL && g_stylus_dev != dev && g_stylus_buttons != 0u) {
        release_stylus_buttons();
    }

    double px_x = (double)msg.x_fp16 / 65536.0;
    double px_y = (double)msg.y_fp16 / 65536.0;
    /* Valuators 0..1 are scaled into lorieStylusProc's [0..0x3FFFF] device axis range;
     * passing POINTER_ABSOLUTE alone (without POINTER_SCREEN/POINTER_DESKTOP) preserves
     * sub-pixel precision in getevents.c without double-rescaling via scale_from_screen(). */
    double sx = clamp_double(px_x * 262143.0 / (double)pScreen->width, 0.0, 262143.0);
    double sy = clamp_double(px_y * 262143.0 / (double)pScreen->height, 0.0, 262143.0);
    double pressure = clamp_double((double)msg.pressure, 0.0, 65535.0);
    double tilt_x = clamp_double((double)msg.tilt_x, -64.0, 63.0);
    double tilt_y = clamp_double((double)msg.tilt_y, -64.0, 63.0);
    double rot = clamp_double((double)msg.rotation, -900.0, 899.0);

    uint8_t new_buttons = 0u;
    if ((msg.flags & AEGIS_STYLUS_FLAG_IN_RANGE) != 0u) {
        if ((msg.flags & AEGIS_STYLUS_FLAG_TIP) != 0u)  new_buttons |= 0x01u; /* X11 Button 1: Tip / Left */
        if ((msg.flags & AEGIS_STYLUS_FLAG_BTN1) != 0u) new_buttons |= 0x04u; /* X11 Button 3: Primary barrel / Right */
        if ((msg.flags & AEGIS_STYLUS_FLAG_BTN2) != 0u) new_buttons |= 0x02u; /* X11 Button 2: Secondary barrel / Middle */
    }

    ValuatorMask mask;
    valuator_mask_zero(&mask);
    valuator_mask_set_double(&mask, 0, sx);
    valuator_mask_set_double(&mask, 1, sy);
    valuator_mask_set_double(&mask, 2, pressure);
    valuator_mask_set_double(&mask, 3, tilt_x);
    valuator_mask_set_double(&mask, 4, tilt_y);
    valuator_mask_set_double(&mask, 5, rot);

    uint8_t prev = (g_stylus_dev == dev) ? g_stylus_buttons : 0u;
    uint8_t diff = (uint8_t)(prev ^ new_buttons);
    uint8_t released = (uint8_t)(diff & (uint8_t)~new_buttons);
    uint8_t pressed = (uint8_t)(diff & new_buttons);

    input_lock();
    if ((msg.flags & AEGIS_STYLUS_FLAG_IN_RANGE) != 0u) {
        QueuePointerEvents(dev, MotionNotify, 0, POINTER_ABSOLUTE, &mask);
    }
    for (int b = 0; b < 3; b++) {
        uint8_t bit = (uint8_t)(1u << b);
        if ((released & bit) != 0u) {
            QueuePointerEvents(dev, ButtonRelease, b + 1, POINTER_RELATIVE, NULL);
        }
        if ((pressed & bit) != 0u) {
            QueuePointerEvents(dev, ButtonPress, b + 1, POINTER_RELATIVE, NULL);
        }
    }
    input_unlock();

    g_stylus_dev = dev;
    g_stylus_buttons = new_buttons;
    lorieSetCursorVisible(TRUE);
}

static void dispatch_input_packet(uint32_t type, const uint8_t *payload, uint32_t len) {
    switch (type) {
    case AEGIS_DMSG_SHOW_CURSOR:
        if (len == 0u) {
            lorieSetCursorVisible(TRUE);
        }
        break;
    case AEGIS_DMSG_SMOOTH_SCROLL:
        handle_smooth_scroll(payload, len);
        break;
    case AEGIS_DMSG_TOUCH_EVENT:
        handle_touch_event(payload, len);
        break;
    case AEGIS_DMSG_STYLUS_EVENT:
        handle_stylus_event(payload, len);
        break;
    default:
        break;
    }
}

typedef void (*AegisPacketDispatchFn)(uint32_t type, const uint8_t *payload, uint32_t len);
typedef void (*AegisCloseClientFn)(void);

static void drain_framed_client(int fd, int ready, const char *sock_name,
                                uint8_t *buf, size_t cap, size_t *rx_len,
                                AegisPacketDispatchFn dispatch, AegisCloseClientFn on_close) {
    if ((ready & X_NOTIFY_ERROR) != 0) {
        on_close();
        return;
    }
    for (int iter = 0; iter < AEGIS_INPUT_MAX_READS_PER_WAKE; iter++) {
        if (*rx_len >= cap) {
            on_close();
            return;
        }
        ssize_t n = recv(fd, buf + *rx_len, cap - *rx_len, MSG_DONTWAIT);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            on_close();
            return;
        }
        if (n == 0) {
            on_close();
            return;
        }
        *rx_len += (size_t)n;

        size_t off = 0;
        while (*rx_len - off >= sizeof(AegisDisplayHdr)) {
            AegisDisplayHdr hdr;
            memcpy(&hdr, buf + off, sizeof(hdr));
            if (hdr.payload_len > AEGIS_INPUT_MAX_PAYLOAD) {
                ILOGW("Closing %s client due to invalid payload_len=%u", sock_name, hdr.payload_len);
                on_close();
                return;
            }
            size_t total = sizeof(AegisDisplayHdr) + (size_t)hdr.payload_len;
            if (*rx_len - off < total) break;
            dispatch(hdr.type, buf + off + sizeof(AegisDisplayHdr), hdr.payload_len);
            off += total;
        }
        if (off > 0) {
            if (off < *rx_len) {
                memmove(buf, buf + off, *rx_len - off);
            }
            *rx_len -= off;
        }
    }
}

static int accept_root_peer(int listen_fd, const char *sock_name) {
    for (;;) {
        int cfd = accept4(listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        struct ucred cred;
        memset(&cred, 0, sizeof(cred));
        socklen_t clen = sizeof(cred);
        if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 || cred.uid != 0) {
            ILOGW("Rejected non-root %s peer uid=%u", sock_name, cred.uid);
            close(cfd);
            continue;
        }
        return cfd;
    }
}

static void aegis_input_client_cb(int fd, int ready, void *data) {
    (void)data;
    if (fd != g_input_client_fd) return;
    drain_framed_client(fd, ready, "input.sock", g_rx_buf, sizeof(g_rx_buf), &g_rx_len,
                        dispatch_input_packet, close_input_client);
}

static void aegis_input_listen_cb(int fd, int ready, void *data) {
    (void)ready;
    (void)data;
    if (fd != g_input_listen_fd) return;
    for (;;) {
        int cfd = accept_root_peer(fd, "input.sock");
        if (cfd < 0) break;
        if (g_input_client_fd >= 0) {
            close_input_client();
        }
        g_input_client_fd = cfd;
        g_rx_len = 0;
        g_last_pushed_cx = -1;
        g_last_pushed_cy = -1;
        g_last_cursor_push_ms = 0;
        SetNotifyFd(cfd, aegis_input_client_cb, X_NOTIFY_READ, NULL);
    }
}

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static bool push_presenter_msg(uint32_t type, const void *payload, uint32_t len) {
    if (g_input_client_fd < 0 || len > 64u) return false;
    uint8_t frame[sizeof(AegisDisplayHdr) + 64u];
    AegisDisplayHdr hdr = { type, len };
    memcpy(frame, &hdr, sizeof(hdr));
    if (len > 0u && payload != NULL) {
        memcpy(frame + sizeof(hdr), payload, len);
    }
    const size_t total = sizeof(hdr) + (size_t)len;
    ssize_t n;
    do {
        n = send(g_input_client_fd, frame, total, MSG_DONTWAIT | MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    /* Drop silently on EAGAIN/error — Xorg main thread MUST NEVER block! */
    return (n == (ssize_t)total);
}

static void push_cursor_pos_if_needed(bool force) {
    if (g_input_client_fd < 0 || !inputInfo.pointer) return;
    int px = 0, py = 0;
    miPointerGetPosition(inputInfo.pointer, &px, &py);
    uint64_t now = monotonic_ms();
    bool changed = (px != g_last_pushed_cx || py != g_last_pushed_cy);
    if (!force) {
        if (!changed || (g_last_cursor_push_ms != 0 && (now - g_last_cursor_push_ms) < AEGIS_CURSOR_PUSH_INTERVAL_MS)) {
            return;
        }
    }
    AegisPointerMove mv = { (int32_t)px, (int32_t)py };
    if (push_presenter_msg(AEGIS_DMSG_CURSOR_POS, &mv, sizeof(mv))) {
        g_last_pushed_cx = px;
        g_last_pushed_cy = py;
        g_last_cursor_push_ms = now;
    }
}

static void release_all_evdev_inputs(void) {
    bool kbd_ok = (lorieKeyboard != NULL && lorieKeyboard->enabled);
    bool any_key = false;
    for (int i = 0; i < 32; i++) {
        if (g_evdev_pressed_keys[i] != 0u) {
            any_key = true;
            break;
        }
    }
    if (any_key && kbd_ok) {
        input_lock();
        for (int byte_i = 0; byte_i < 32; byte_i++) {
            uint8_t bits = g_evdev_pressed_keys[byte_i];
            if (bits == 0u) continue;
            for (int bit_i = 0; bit_i < 8; bit_i++) {
                if ((bits & (uint8_t)(1u << bit_i)) != 0u) {
                    int xkc = (byte_i << 3) | bit_i;
                    if (xkc >= 9 && xkc <= 255) {
                        QueueKeyboardEvents(lorieKeyboard, KeyRelease, xkc);
                    }
                }
            }
        }
        input_unlock();
    }
    memset(g_evdev_pressed_keys, 0, sizeof(g_evdev_pressed_keys));

    if (g_evdev_pressed_buttons != 0u && lorieMouse != NULL && lorieMouse->enabled) {
        input_lock();
        for (int b = 1; b <= 15; b++) {
            if ((g_evdev_pressed_buttons & (uint16_t)(1u << b)) != 0u) {
                QueuePointerEvents(lorieMouse, ButtonRelease, b, POINTER_RELATIVE, NULL);
            }
        }
        input_unlock();
    }
    g_evdev_pressed_buttons = 0u;
}

static void close_evdev_client(void) {
    release_all_evdev_inputs();
    push_cursor_pos_if_needed(true);
    if (g_evdev_client_fd >= 0) {
        RemoveNotifyFd(g_evdev_client_fd);
        close(g_evdev_client_fd);
        g_evdev_client_fd = -1;
    }
    g_evdev_rx_len = 0;
}

static void handle_evdev_key(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisEvdevKey)) return;
    AegisEvdevKey msg;
    memcpy(&msg, payload, sizeof(msg));
    if (msg.code < 1u || msg.code > 247u) return;
    if (!lorieKeyboard || !lorieKeyboard->enabled) return;

    int xkc = (int)msg.code + 8;
    uint8_t bit = (uint8_t)(1u << (xkc & 7));
    bool pressed = (msg.pressed != 0u);
    bool was_pressed = (g_evdev_pressed_keys[xkc >> 3] & bit) != 0u;
    if (pressed == was_pressed) return;

    if (pressed) {
        g_evdev_pressed_keys[xkc >> 3] |= bit;
    } else {
        g_evdev_pressed_keys[xkc >> 3] &= (uint8_t)~bit;
    }
    input_lock();
    QueueKeyboardEvents(lorieKeyboard, pressed ? KeyPress : KeyRelease, xkc);
    input_unlock();
}

static void handle_evdev_rel(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisEvdevRel)) return;
    AegisEvdevRel msg;
    memcpy(&msg, payload, sizeof(msg));
    if (msg.dx == 0 && msg.dy == 0) return;

    lorieSetCursorVisible(TRUE);
    if (!lorieMouse || !lorieMouse->enabled) return;

    ValuatorMask mask;
    valuator_mask_zero(&mask);
    valuator_mask_set_double(&mask, 0, (double)msg.dx);
    valuator_mask_set_double(&mask, 1, (double)msg.dy);
    input_lock();
    QueuePointerEvents(lorieMouse, MotionNotify, 0, POINTER_RELATIVE | POINTER_ACCELERATE, &mask);
    input_unlock();
    push_cursor_pos_if_needed(false);
}

static void handle_evdev_btn(const uint8_t *payload, uint32_t len) {
    if (len != sizeof(AegisEvdevBtn)) return;
    AegisEvdevBtn msg;
    memcpy(&msg, payload, sizeof(msg));
    if (msg.button != 1u && msg.button != 2u && msg.button != 3u &&
        msg.button != 8u && msg.button != 9u && msg.button != 10u) {
        return;
    }

    lorieSetCursorVisible(TRUE);
    if (!lorieMouse || !lorieMouse->enabled) return;

    uint16_t bit = (uint16_t)(1u << msg.button);
    bool pressed = (msg.pressed != 0u);
    bool was_pressed = (g_evdev_pressed_buttons & bit) != 0u;
    if (pressed == was_pressed) return;

    if (pressed) {
        g_evdev_pressed_buttons |= bit;
    } else {
        g_evdev_pressed_buttons &= (uint16_t)~bit;
    }
    input_lock();
    QueuePointerEvents(lorieMouse, pressed ? ButtonPress : ButtonRelease, (int)msg.button, POINTER_RELATIVE, NULL);
    input_unlock();
    push_cursor_pos_if_needed(true);
}

static void handle_evdev_release_all(const uint8_t *payload, uint32_t len) {
    if (len != 0u && len != sizeof(AegisEvdevReleased)) return;
    AegisEvdevReleased rel;
    memset(&rel, 0, sizeof(rel));
    rel.reason = AEGIS_EVDEV_RELEASE_APP;
    if (len == sizeof(AegisEvdevReleased) && payload != NULL) {
        memcpy(&rel, payload, sizeof(rel));
    }
    release_all_evdev_inputs();
    push_cursor_pos_if_needed(true);
    if (rel.reason != AEGIS_EVDEV_RELEASE_APP) {
        (void)push_presenter_msg(AEGIS_DMSG_EVDEV_RELEASED, &rel, sizeof(rel));
    }
}

static void dispatch_evdev_packet(uint32_t type, const uint8_t *payload, uint32_t len) {
    switch (type) {
    case AEGIS_EVDEV_KEY:
        handle_evdev_key(payload, len);
        break;
    case AEGIS_EVDEV_REL:
        handle_evdev_rel(payload, len);
        break;
    case AEGIS_EVDEV_BTN:
        handle_evdev_btn(payload, len);
        break;
    case AEGIS_EVDEV_SCROLL:
        handle_smooth_scroll(payload, len);
        break;
    case AEGIS_EVDEV_RELEASE_ALL:
        handle_evdev_release_all(payload, len);
        break;
    default:
        break;
    }
}

static void aegis_evdev_client_cb(int fd, int ready, void *data) {
    (void)data;
    if (fd != g_evdev_client_fd) return;
    drain_framed_client(fd, ready, "evdev.sock", g_evdev_rx_buf, sizeof(g_evdev_rx_buf), &g_evdev_rx_len,
                        dispatch_evdev_packet, close_evdev_client);
}

static void aegis_evdev_listen_cb(int fd, int ready, void *data) {
    (void)ready;
    (void)data;
    if (fd != g_evdev_listen_fd) return;
    for (;;) {
        int cfd = accept_root_peer(fd, "evdev.sock");
        if (cfd < 0) break;
        if (g_evdev_client_fd >= 0) {
            close_evdev_client();
        }
        g_evdev_client_fd = cfd;
        g_evdev_rx_len = 0;
        SetNotifyFd(cfd, aegis_evdev_client_cb, X_NOTIFY_READ, NULL);
    }
}

void aegis_xlorie_set_input_fd(int listen_fd) {
    g_input_listen_fd = listen_fd;
}

void aegis_xlorie_set_evdev_fd(int listen_fd) {
    g_evdev_listen_fd = listen_fd;
}

void aegis_xlorie_register_input_fds(void) {
    if (g_input_listen_fd >= 0) {
        SetNotifyFd(g_input_listen_fd, aegis_input_listen_cb, X_NOTIFY_READ, NULL);
    }
    if (g_evdev_listen_fd >= 0) {
        SetNotifyFd(g_evdev_listen_fd, aegis_evdev_listen_cb, X_NOTIFY_READ, NULL);
    }
}
