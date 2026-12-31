/*
 * Shared internal session state and hidden helper declarations for libaegis_ipc display JNI.
 */
#pragma once

#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>

#include "aegis_display_proto.h"

typedef struct {
    uint64_t handle_id;
    JavaVM *jvm;
    jobject callback_ref;
    jmethodID on_gpu_status_mid;
    jmethodID on_frame_stats_mid;
    jmethodID on_error_mid;
    jmethodID on_remote_clipboard_mid;

    ANativeWindow *window;
    ASurfaceControl *surface_ctrl;
    AHardwareBuffer *buffers[AEGIS_SWAPCHAIN_MAX_BUFFERS];
    uint32_t width;
    uint32_t height;
    atomic_uint view_width;
    atomic_uint view_height;
    uint32_t buf_count;
    int32_t presented_buf_idx;

    int server_fd;
    int client_fd;
    char sock_path[108];
    char token[AEGIS_DISPLAY_TOKEN_LEN + 1];

    pthread_t worker;
    pthread_mutex_t write_mtx;
    pthread_mutex_t viewport_mtx;
    int32_t vp_crop_l;
    int32_t vp_crop_t;
    int32_t vp_crop_r;
    int32_t vp_crop_b;
    float vp_scale_x;
    float vp_scale_y;
    int32_t vp_pos_x;
    int32_t vp_pos_y;
    int vp_has_custom;
    atomic_int running;
} AegisDisplaySession;

__attribute__((visibility("hidden")))
AegisDisplaySession *aegis_acquire_display_session(uint64_t handle_id, int *out_slot);

__attribute__((visibility("hidden")))
void aegis_release_display_session(int slot_idx);

__attribute__((visibility("hidden")))
int aegis_send_display_msg(AegisDisplaySession *s, uint32_t type, const void *payload, uint32_t len);

__attribute__((visibility("hidden")))
void aegis_scrub_memory(void *ptr, size_t len);

__attribute__((visibility("hidden")))
void aegis_display_dispatch_remote_clipboard(
        AegisDisplaySession *s, JNIEnv *env, const uint8_t *payload, uint32_t len);
