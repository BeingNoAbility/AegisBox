/*
 * Vulkan AHardwareBuffer Blit Engine (with 200ms GPU Canary, zero-copy DMA-BUF import,
 * hardened memfd/DMA-BUF CPU path, and zero-fail AHardwareBuffer_lock/unlock fallback).
 * Runs entirely inside privileged u:r:su:s0 / u:r:ksu:s0; completes vkWaitForFences BEFORE FrameReady!
 */
#pragma once

#define VK_USE_PLATFORM_ANDROID_KHR 1

#include <android/hardware_buffer.h>
#include <stdint.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <vector>

#include "aegis_display_proto.h"

struct VulkanSlot {
    AHardwareBuffer *ahb = nullptr;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    bool initialized_layout = false;
    bool released_to_foreign = false;
};

class AegisVulkanPresenter {
public:
    ~AegisVulkanPresenter();

    bool init(uint32_t w, uint32_t h, const std::vector<AHardwareBuffer *> &ahbs, AegisGpuStatus &out_status);
    bool present_rgba(uint32_t idx, const uint8_t *rgba_pixels);
    bool present_dmabuf_fd(uint32_t idx, int dmabuf_fd, uint32_t src_w, uint32_t src_h,
                           uint32_t src_stride, uint32_t src_format, uint32_t src_offset);
    bool present_memfd_fd(uint32_t idx, int mem_fd, uint32_t kind, uint32_t src_w, uint32_t src_h,
                          uint32_t src_stride, uint32_t src_format, uint32_t src_offset,
                          std::vector<uint8_t> &scratch, std::vector<uint8_t> &io_buf);

    uint8_t *staging_ptr() { return staging_mapped_; }
    bool is_vulkan_active() const { return vulkan_active_; }
    bool has_dmabuf_import() const { return has_dmabuf_import_; }

private:
    uint32_t width_ = 0;
    uint32_t height_ = 0;
    bool vulkan_active_ = false;
    bool has_graphics_queue_ = false;
    bool has_dmabuf_import_ = false;
    bool has_queue_foreign_ = false;
    bool has_drm_modifier_ = false;
    bool staging_coherent_ = false;
    PFN_vkGetMemoryFdPropertiesKHR pfnGetMemFdProps_ = nullptr;
    std::vector<VulkanSlot> slots_;

    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice phys_dev_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue queue_ = VK_NULL_HANDLE;
    uint32_t queue_family_ = 0;
    VkCommandPool cmd_pool_ = VK_NULL_HANDLE;
    VkCommandBuffer cmd_buf_ = VK_NULL_HANDLE;
    VkFence fence_ = VK_NULL_HANDLE;
    VkBuffer staging_buf_ = VK_NULL_HANDLE;
    VkDeviceMemory staging_mem_ = VK_NULL_HANDLE;
    uint8_t *staging_mapped_ = nullptr;

    uint32_t find_mem_type_pref(uint32_t type_bits,
                                VkMemoryPropertyFlags required,
                                VkMemoryPropertyFlags preferred,
                                bool *out_has_preferred);
    bool init_vulkan_ahb(AegisGpuStatus &status);
    bool run_200ms_canary();
    bool upload_via_vulkan(uint32_t idx, const uint8_t *rgba_pixels);
    bool submit_staging_to_slot(uint32_t idx, uint64_t timeout_ns);
    bool blit_image_to_slot(VkImage src_img, uint32_t src_w, uint32_t src_h, uint32_t idx, uint64_t timeout_ns);
    bool upload_via_cpu_ahb(uint32_t idx, const uint8_t *rgba_pixels);
    void cleanup_vulkan();
    void cleanup();
};
