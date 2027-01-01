#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * AegisBox Display IPC Protocol (SELinux Enforcing Zero-AVC Architecture).
 * - Unprivileged App creates & listens on /data/user/0/<pkg>/cache/run/ct_<id>/display.sock (0600).
 * - Privileged aegis-presenter connects INWARD, verifies SO_PEERCRED == app_uid + 64-byte hex token.
 * - App pre-allocates 3x AHardwareBuffer and transfers handles via AHardwareBuffer_sendHandleToUnixSocket().
 * - Presenter NEVER sends any su-owned FD (DMA-BUF/memfd/sync_file) to App!
 * - Presenter finishes vkWaitForFences / unlock inside u:r:su:s0 and sends ONLY 8-byte FrameReady!
 */

#define AEGIS_DISPLAY_TOKEN_LEN 64
#define AEGIS_SWAPCHAIN_MAX_BUFFERS 3

/* App -> Presenter message types */
#define AEGIS_DMSG_SWAPCHAIN_INIT  0x01u
#define AEGIS_DMSG_FRAME_CONSUMED  0x02u
#define AEGIS_DMSG_POINTER_MOVE    0x10u
#define AEGIS_DMSG_POINTER_BUTTON  0x11u
#define AEGIS_DMSG_KEY_EVENT       0x12u
#define AEGIS_DMSG_SET_CLIPBOARD      0x13u
#define AEGIS_DMSG_SET_CLIPBOARD_SYNC 0x14u /* 1B payload: 0=off (default on connect), 1=on */
#define AEGIS_DMSG_SMOOTH_SCROLL      0x15u /* 8B AegisSmoothScroll */
#define AEGIS_DMSG_TOUCH_EVENT        0x16u /* 16B AegisTouchEvent */
#define AEGIS_DMSG_STYLUS_EVENT       0x17u /* 20B AegisStylusEvent */
#define AEGIS_DMSG_SHOW_CURSOR        0x18u /* 0B payload: presenter->xlorie only to restore cursor after touch */
/* Daemon -> Xlorie native evdev passthrough (.xaux/evdev.sock, root-only 0600) */
#define AEGIS_EVDEV_KEY               0x20u /* 4B AegisEvdevKey (Linux evdev code 1..=247 -> X11 code+8) */
#define AEGIS_EVDEV_REL               0x21u /* 8B AegisEvdevRel (relative dx, dy) */
#define AEGIS_EVDEV_BTN               0x22u /* 4B AegisEvdevBtn (X11 button 1,2,3,8,9,10) */
#define AEGIS_EVDEV_SCROLL            0x23u /* 8B AegisSmoothScroll (1000 == 1.0 XI2 wheel notch) */
#define AEGIS_EVDEV_RELEASE_ALL       0x24u /* 0B or 4B AegisEvdevReleased */
#define AEGIS_DMSG_SHUTDOWN           0xFFu

/* Evdev release reasons (AegisEvdevReleased.reason) */
#define AEGIS_EVDEV_RELEASE_APP       0u
#define AEGIS_EVDEV_RELEASE_HOTKEY    1u
#define AEGIS_EVDEV_RELEASE_UNPLUG    2u

/* Touch event phases (AegisTouchEvent.phase) */
#define AEGIS_TOUCH_BEGIN             0u
#define AEGIS_TOUCH_UPDATE            1u
#define AEGIS_TOUCH_END               2u
#define AEGIS_TOUCH_CANCEL_ALL        3u

/* Stylus event flag bits (AegisStylusEvent.flags) */
#define AEGIS_STYLUS_FLAG_IN_RANGE    0x01u
#define AEGIS_STYLUS_FLAG_ERASER      0x02u
#define AEGIS_STYLUS_FLAG_TIP         0x04u
#define AEGIS_STYLUS_FLAG_BTN1        0x08u
#define AEGIS_STYLUS_FLAG_BTN2        0x10u

#define AEGIS_CLIPBOARD_MAX_BYTES  (256u * 1024u)

/* Presenter -> App message types (zero FDs!) */
#define AEGIS_DMSG_GPU_STATUS         0x80u
#define AEGIS_DMSG_FRAME_READY        0x81u
#define AEGIS_DMSG_CLIPBOARD_CHANGED  0x82u /* 1..=AEGIS_CLIPBOARD_MAX_BYTES raw UTF-8 (never empty) */
#define AEGIS_DMSG_CURSOR_POS         0x83u /* 8B AegisPointerMove (ground-truth Xorg cursor pos) */
#define AEGIS_DMSG_EVDEV_RELEASED     0x84u /* 4B AegisEvdevReleased (hotkey / unplug push notify) */

/* GPU Track IDs */
#define AEGIS_GPU_TRACK_TURNIP_KGSL  1u
#define AEGIS_GPU_TRACK_VULKAN_AHB   2u
#define AEGIS_GPU_TRACK_CPU_AHB      3u

typedef struct __attribute__((packed)) {
    uint32_t type;
    uint32_t payload_len;
} AegisDisplayHdr;

typedef struct __attribute__((packed)) {
    uint32_t width;
    uint32_t height;
    uint32_t count;
} AegisSwapchainInit;

/* 8-byte FrameReady / FrameConsumed payload */
typedef struct __attribute__((packed)) {
    uint32_t buffer_idx;
    uint32_t seq;
} AegisFrameToken;

typedef struct __attribute__((packed)) {
    uint32_t track_id;
    uint32_t has_dmabuf_ext;
    char gpu_name[64];
} AegisGpuStatus;

typedef struct __attribute__((packed)) {
    int32_t x;
    int32_t y;
} AegisPointerMove;

typedef struct __attribute__((packed)) {
    uint32_t button;   /* X11: 1=left, 2=middle, 3=right, 4=wheel-up, 5=wheel-down */
    uint32_t pressed;  /* 1=down, 0=up */
} AegisPointerButton;

typedef struct __attribute__((packed)) {
    uint32_t code;      /* X11 KeySym (when is_keysym=1) or raw keycode */
    uint32_t pressed;   /* 1=down, 0=up */
    uint32_t is_keysym; /* 1=KeySym lookup, 0=direct X11 keycode */
} AegisKeyEvent;

typedef struct __attribute__((packed)) {
    int32_t dx_1000; /* 1000 == 1.0 XI2 horizontal scroll valuator unit */
    int32_t dy_1000; /* 1000 == 1.0 XI2 vertical scroll valuator unit */
} AegisSmoothScroll;

typedef struct __attribute__((packed)) {
    uint32_t touch_id;
    uint8_t phase;   /* AEGIS_TOUCH_* */
    uint8_t pad[3];
    int32_t x_fp16;  /* desktop pixel coordinate << 16 */
    int32_t y_fp16;  /* desktop pixel coordinate << 16 */
} AegisTouchEvent;

typedef struct __attribute__((packed)) {
    uint8_t flags;     /* AEGIS_STYLUS_FLAG_* bitmask */
    uint8_t pad;
    uint16_t pressure; /* 0..65535 */
    int16_t tilt_x;    /* -64..63 */
    int16_t tilt_y;    /* -64..63 */
    int16_t rotation;  /* -900..899 */
    int16_t pad2;
    int32_t x_fp16;    /* desktop pixel coordinate << 16 */
    int32_t y_fp16;    /* desktop pixel coordinate << 16 */
} AegisStylusEvent;

typedef struct __attribute__((packed)) {
    uint16_t code;     /* Linux evdev KEY_* code in 1..=247 (X11 keycode = code + 8) */
    uint8_t pressed;   /* 1=down, 0=up */
    uint8_t pad;
} AegisEvdevKey;

typedef struct __attribute__((packed)) {
    int32_t dx;
    int32_t dy;
} AegisEvdevRel;

typedef struct __attribute__((packed)) {
    uint8_t button;    /* X11 button: 1=left, 2=middle, 3=right, 8=back, 9=forward, 10=extra */
    uint8_t pressed;   /* 1=down, 0=up */
    uint8_t pad[2];
} AegisEvdevBtn;

typedef struct __attribute__((packed)) {
    uint8_t reason;    /* AEGIS_EVDEV_RELEASE_* */
    uint8_t pad[3];
} AegisEvdevReleased;

/*
 * Container -> aegis-presenter zero-copy frame submission over /run/aegis/host/dmabuf.sock (SCM_RIGHTS).
 * Stays strictly inside privileged/container domains; App receives ONLY 8-byte FrameReady (zero su:fd!).
 */
#define AEGIS_DMABUF_MAGIC       0x41474442u /* 'AGDB' */
#define AEGIS_DMABUF_KIND_DMABUF 1u          /* Linux DMA-BUF FD (VK_EXT_external_memory_dma_buf -> vkCmdBlitImage) */
#define AEGIS_DMABUF_KIND_MEMFD  2u          /* Zero-copy memfd/SHM FD -> mmap -> Vulkan staging -> AHB */

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t kind;      /* 1=DMA-BUF, 2=memfd */
    uint32_t width;
    uint32_t height;
    uint32_t stride;    /* bytes per row (0 => width * 4) */
    uint32_t format;    /* 0=RGBA8888, 1=BGRA8888 */
    uint32_t offset;    /* byte offset into FD */
} AegisDmabufFrameMsg;

#ifdef __cplusplus
}
#endif
