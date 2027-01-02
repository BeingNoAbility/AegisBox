/*
 * Vulkan AHardwareBuffer Blit Engine Implementation (200ms GPU canary + DMA-BUF/memfd + CPU fallback).
 */

#include "presenter_vulkan.h"
#include "presenter_common.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

static inline void convert_bgra_to_rgba_row(uint8_t *dst, const uint8_t *src, uint32_t width) {
    uint32_t x = 0;
#if defined(__aarch64__)
    const uint8x16_t opaque_a = vdupq_n_u8(0xFFu);
    for (; x + 16u <= width; x += 16u) {
        uint8x16x4_t px = vld4q_u8(src + static_cast<size_t>(x) * 4u);
        uint8x16x4_t out;
        out.val[0] = px.val[2];
        out.val[1] = px.val[1];
        out.val[2] = px.val[0];
        out.val[3] = opaque_a;
        vst4q_u8(dst + static_cast<size_t>(x) * 4u, out);
    }
#else
    const uint32_t *s32 = reinterpret_cast<const uint32_t *>(src);
    uint32_t *d32 = reinterpret_cast<uint32_t *>(dst);
    for (; x + 4u <= width; x += 4u) {
        uint32_t p0 = s32[x + 0];
        uint32_t p1 = s32[x + 1];
        uint32_t p2 = s32[x + 2];
        uint32_t p3 = s32[x + 3];
        d32[x + 0] = 0xFF000000u | ((p0 & 0x000000FFu) << 16) | (p0 & 0x0000FF00u) | ((p0 & 0x00FF0000u) >> 16);
        d32[x + 1] = 0xFF000000u | ((p1 & 0x000000FFu) << 16) | (p1 & 0x0000FF00u) | ((p1 & 0x00FF0000u) >> 16);
        d32[x + 2] = 0xFF000000u | ((p2 & 0x000000FFu) << 16) | (p2 & 0x0000FF00u) | ((p2 & 0x00FF0000u) >> 16);
        d32[x + 3] = 0xFF000000u | ((p3 & 0x000000FFu) << 16) | (p3 & 0x0000FF00u) | ((p3 & 0x00FF0000u) >> 16);
    }
#endif
    const uint32_t *tail_s = reinterpret_cast<const uint32_t *>(src);
    uint32_t *tail_d = reinterpret_cast<uint32_t *>(dst);
    for (; x < width; x++) {
        uint32_t px = tail_s[x];
        tail_d[x] = 0xFF000000u | ((px & 0x000000FFu) << 16) | (px & 0x0000FF00u) | ((px & 0x00FF0000u) >> 16);
    }
}

AegisVulkanPresenter::~AegisVulkanPresenter() {
    cleanup();
}

bool AegisVulkanPresenter::init(uint32_t w, uint32_t h, const std::vector<AHardwareBuffer *> &ahbs,
                                AegisGpuStatus &out_status) {
    width_ = w;
    height_ = h;
    slots_.resize(ahbs.size());
    for (size_t i = 0; i < ahbs.size(); i++) {
        slots_[i].ahb = ahbs[i];
    }

    memset(&out_status, 0, sizeof(out_status));
    out_status.track_id = AEGIS_GPU_TRACK_CPU_AHB;
    strncpy(out_status.gpu_name, "CPU AHB Fallback", sizeof(out_status.gpu_name) - 1);

    if (init_vulkan_ahb(out_status)) {
        if (run_200ms_canary()) {
            vulkan_active_ = true;
            LOGI("Vulkan AHB GPU canary PASSED: track=%u gpu=%s", out_status.track_id, out_status.gpu_name);
            return true;
        }
        LOGE("Vulkan AHB GPU canary failed/timed out -> falling back to CPU AHB");
    }
    cleanup_vulkan();
    memset(&out_status, 0, sizeof(out_status));
    out_status.track_id = AEGIS_GPU_TRACK_CPU_AHB;
    strncpy(out_status.gpu_name, "CPU AHB Fallback (Zero-Fail)", sizeof(out_status.gpu_name) - 1);
    vulkan_active_ = false;
    return true;
}

bool AegisVulkanPresenter::present_rgba(uint32_t idx, const uint8_t *rgba_pixels) {
    if (idx >= slots_.size()) return false;
    if (vulkan_active_) {
        if (upload_via_vulkan(idx, rgba_pixels)) {
            return true;
        }
        LOGE("Vulkan upload error -> automatic fallback to CPU AHB");
        vulkan_active_ = false;
    }
    return upload_via_cpu_ahb(idx, rgba_pixels);
}

bool AegisVulkanPresenter::present_dmabuf_fd(uint32_t idx, int dmabuf_fd, uint32_t src_w, uint32_t src_h,
                                             uint32_t src_stride, uint32_t src_format, uint32_t src_offset) {
    if (idx >= slots_.size() || !vulkan_active_ || !has_graphics_queue_ || !has_dmabuf_import_ ||
        !pfnGetMemFdProps_ || dmabuf_fd < 0) {
        return false;
    }
    if (src_w == 0 || src_h == 0 || src_w > 8192u || src_h > 8192u) return false;
    uint64_t min_row = static_cast<uint64_t>(src_w) * 4ULL;
    uint64_t row_bytes = src_stride ? static_cast<uint64_t>(src_stride) : min_row;
    if (row_bytes < min_row || row_bytes > 8192ULL * 16ULL) return false;
    uint64_t img_bytes = row_bytes * static_cast<uint64_t>(src_h);
    if (img_bytes == 0 || img_bytes > 256ULL * 1024ULL * 1024ULL) return false;
    uint64_t total_need = static_cast<uint64_t>(src_offset) + img_bytes;
    if (total_need < img_bytes || total_need > 256ULL * 1024ULL * 1024ULL) return false;

    VkFormat vk_fmt = (src_format == 1u) ? VK_FORMAT_B8G8R8A8_UNORM : VK_FORMAT_R8G8B8A8_UNORM;
    VkFormatProperties fmt_props{};
    vkGetPhysicalDeviceFormatProperties(phys_dev_, vk_fmt, &fmt_props);
    if (!has_drm_modifier_ && !(fmt_props.linearTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) {
        return false;
    }

    int dup_fd = dup(dmabuf_fd);
    if (dup_fd < 0) return false;

    VkMemoryFdPropertiesKHR fd_props{};
    fd_props.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR;
    if (pfnGetMemFdProps_(device_, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, dup_fd, &fd_props) != VK_SUCCESS) {
        close(dup_fd);
        return false;
    }

    VkSubresourceLayout plane_layout{};
    plane_layout.offset = src_offset;
    plane_layout.rowPitch = row_bytes;
    plane_layout.size = 0; // Must be 0 for VkImageDrmFormatModifierExplicitCreateInfoEXT
    plane_layout.arrayPitch = 0;
    plane_layout.depthPitch = 0;

    VkExternalMemoryImageCreateInfo emi{};
    emi.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    emi.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;

    VkImageDrmFormatModifierExplicitCreateInfoEXT drm_mod_ci{};
    drm_mod_ci.sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT;
    drm_mod_ci.drmFormatModifier = 0ULL; // DRM_FORMAT_MOD_LINEAR
    drm_mod_ci.drmFormatModifierPlaneCount = 1;
    drm_mod_ci.pPlaneLayouts = &plane_layout;

    VkImageCreateInfo imci{};
    imci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imci.imageType = VK_IMAGE_TYPE_2D;
    imci.format = vk_fmt;
    imci.extent = {src_w, src_h, 1};
    imci.mipLevels = 1;
    imci.arrayLayers = 1;
    imci.samples = VK_SAMPLE_COUNT_1_BIT;
    imci.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    imci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    // VUID-VkImageCreateInfo-initialLayout-00993: MUST be UNDEFINED for external memory images!
    imci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    bool using_drm_mod = false;
    if (has_drm_modifier_) {
        emi.pNext = &drm_mod_ci;
        imci.pNext = &emi;
        imci.tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT;
        using_drm_mod = true;
    } else {
        imci.pNext = &emi;
        imci.tiling = VK_IMAGE_TILING_LINEAR;
    }

    VkImage src_img = VK_NULL_HANDLE;
    if (vkCreateImage(device_, &imci, nullptr, &src_img) != VK_SUCCESS) {
        if (using_drm_mod && (fmt_props.linearTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) {
            emi.pNext = nullptr;
            imci.tiling = VK_IMAGE_TILING_LINEAR;
            using_drm_mod = false;
            if (vkCreateImage(device_, &imci, nullptr, &src_img) != VK_SUCCESS) {
                close(dup_fd);
                return false;
            }
        } else {
            close(dup_fd);
            return false;
        }
    }

    VkMemoryRequirements req{};
    vkGetImageMemoryRequirements(device_, src_img, &req);
    VkDeviceSize bind_offset = using_drm_mod ? 0 : static_cast<VkDeviceSize>(src_offset);
    if (!using_drm_mod && req.alignment > 0 && (bind_offset % req.alignment) != 0) {
        vkDestroyImage(device_, src_img, nullptr);
        close(dup_fd);
        return false;
    }
    uint32_t mtype = find_mem_type_pref(req.memoryTypeBits & fd_props.memoryTypeBits, 0, 0, nullptr);
    if (mtype == UINT32_MAX) {
        vkDestroyImage(device_, src_img, nullptr);
        close(dup_fd);
        return false;
    }

    VkImportMemoryFdInfoKHR imp{};
    imp.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR;
    imp.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    imp.fd = dup_fd;

    VkMemoryDedicatedAllocateInfo ded{};
    ded.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    ded.pNext = &imp;
    ded.image = src_img;

    VkMemoryAllocateInfo mai{};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.pNext = (bind_offset == 0) ? static_cast<void *>(&ded) : static_cast<void *>(&imp);
    VkDeviceSize min_alloc = bind_offset + req.size;
    mai.allocationSize = (min_alloc > total_need) ? min_alloc : total_need;
    mai.memoryTypeIndex = mtype;

    VkDeviceMemory src_mem = VK_NULL_HANDLE;
    if (vkAllocateMemory(device_, &mai, nullptr, &src_mem) != VK_SUCCESS) {
        vkDestroyImage(device_, src_img, nullptr);
        close(dup_fd);
        return false;
    }
    // Vulkan owns dup_fd after successful vkAllocateMemory!
    if (vkBindImageMemory(device_, src_img, src_mem, bind_offset) != VK_SUCCESS) {
        vkFreeMemory(device_, src_mem, nullptr);
        vkDestroyImage(device_, src_img, nullptr);
        return false;
    }

    bool ok = blit_image_to_slot(src_img, src_w, src_h, idx, 500'000'000ULL);
    vkFreeMemory(device_, src_mem, nullptr);
    vkDestroyImage(device_, src_img, nullptr);
    return ok;
}

bool AegisVulkanPresenter::present_memfd_fd(uint32_t idx, int mem_fd, uint32_t kind, uint32_t src_w, uint32_t src_h,
                                            uint32_t src_stride, uint32_t src_format, uint32_t src_offset,
                                            std::vector<uint8_t> &scratch, std::vector<uint8_t> &io_buf) {
    if (idx >= slots_.size() || mem_fd < 0 || src_w == 0 || src_h == 0 || src_w > 8192u || src_h > 8192u) {
        return false;
    }
    uint64_t min_row = static_cast<uint64_t>(src_w) * 4ULL;
    uint64_t row_bytes = src_stride ? static_cast<uint64_t>(src_stride) : min_row;
    if (row_bytes < min_row || row_bytes > 8192ULL * 16ULL) return false;
    uint64_t img_bytes = row_bytes * static_cast<uint64_t>(src_h);
    if (img_bytes == 0 || img_bytes > 256ULL * 1024ULL * 1024ULL) return false;
    uint64_t need = static_cast<uint64_t>(src_offset) + img_bytes;
    if (need < img_bytes || need > 256ULL * 1024ULL * 1024ULL) return false;

    struct DmaBufSyncGuard {
        int fd = -1;
        bool active = false;
        ~DmaBufSyncGuard() {
            if (active && fd >= 0) {
                struct dma_buf_sync sync_end{};
                sync_end.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ;
                (void)ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync_end);
            }
        }
    } dmabuf_guard;

    if (kind == AEGIS_DMABUF_KIND_DMABUF) {
        struct dma_buf_sync sync_start{};
        sync_start.flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ;
        if (ioctl(mem_fd, DMA_BUF_IOCTL_SYNC, &sync_start) == 0) {
            dmabuf_guard.fd = mem_fd;
            dmabuf_guard.active = true;
        }
    }
    const bool is_verified_dmabuf = dmabuf_guard.active;

    struct stat st{};
    if (fstat(mem_fd, &st) != 0 || st.st_size < 0) return false;
    if (!is_verified_dmabuf && !S_ISREG(st.st_mode)) return false;
    if (static_cast<uint64_t>(st.st_size) < need) return false;

    const uint8_t *src = nullptr;
    void *mapped = MAP_FAILED;
    size_t map_len = 0;

    int seals = fcntl(mem_fd, F_GET_SEALS);
    bool sealed_no_shrink = (seals >= 0) && ((seals & F_SEAL_SHRINK) != 0);
    if (sealed_no_shrink || is_verified_dmabuf) {
        map_len = static_cast<size_t>(need);
        mapped = mmap(nullptr, map_len, PROT_READ, MAP_SHARED, mem_fd, 0);
        if (mapped != MAP_FAILED) {
            src = static_cast<const uint8_t *>(mapped) + src_offset;
        }
    }

    if (!src) {
        io_buf.resize(static_cast<size_t>(img_bytes));
        size_t got = 0;
        while (got < static_cast<size_t>(img_bytes)) {
            ssize_t r = pread(mem_fd, io_buf.data() + got, static_cast<size_t>(img_bytes) - got,
                              static_cast<off_t>(src_offset + got));
            if (r < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (r == 0) break;
            got += static_cast<size_t>(r);
        }
        if (got < static_cast<size_t>(img_bytes)) {
            return false;
        }
        src = io_buf.data();
    }

    const bool direct_staging = vulkan_active_ && (staging_mapped_ != nullptr);
    uint8_t *dst = nullptr;
    if (direct_staging) {
        dst = staging_mapped_;
    } else {
        scratch.resize(static_cast<size_t>(width_) * height_ * 4u);
        dst = scratch.data();
    }
    for (uint32_t y = 0; y < height_; y++) {
        uint32_t sy = (src_h == height_) ? y : static_cast<uint32_t>((static_cast<uint64_t>(y) * src_h) / height_);
        const uint8_t *srow = src + static_cast<size_t>(sy) * static_cast<size_t>(row_bytes);
        uint8_t *drow = dst + static_cast<size_t>(y) * width_ * 4u;
        if (src_w == width_ && src_format == 0u) {
            memcpy(drow, srow, static_cast<size_t>(width_) * 4u);
        } else if (src_w == width_ && src_format == 1u) {
            convert_bgra_to_rgba_row(drow, srow, width_);
        } else {
            for (uint32_t x = 0; x < width_; x++) {
                uint32_t sx = (src_w == width_) ? x : static_cast<uint32_t>((static_cast<uint64_t>(x) * src_w) / width_);
                if (src_format == 1u) {
                    drow[x * 4 + 0] = srow[sx * 4 + 2];
                    drow[x * 4 + 1] = srow[sx * 4 + 1];
                    drow[x * 4 + 2] = srow[sx * 4 + 0];
                    drow[x * 4 + 3] = 0xFF;
                } else {
                    drow[x * 4 + 0] = srow[sx * 4 + 0];
                    drow[x * 4 + 1] = srow[sx * 4 + 1];
                    drow[x * 4 + 2] = srow[sx * 4 + 2];
                    drow[x * 4 + 3] = 0xFF;
                }
            }
        }
    }

    if (mapped != MAP_FAILED) {
        munmap(mapped, map_len);
    }
    return present_rgba(idx, dst);
}

static const char *vk_device_type_str(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "INTEGRATED_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU:   return "DISCRETE_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU:    return "VIRTUAL_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_CPU:            return "CPU";
        case VK_PHYSICAL_DEVICE_TYPE_OTHER:          return "OTHER";
        default:                                     return "UNKNOWN";
    }
}

uint32_t AegisVulkanPresenter::find_mem_type_pref(uint32_t type_bits,
                                                  VkMemoryPropertyFlags required,
                                                  VkMemoryPropertyFlags preferred,
                                                  bool *out_has_preferred) {
    VkPhysicalDeviceMemoryProperties mp{};
    vkGetPhysicalDeviceMemoryProperties(phys_dev_, &mp);
    const VkMemoryPropertyFlags both = required | preferred;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        if ((type_bits & (1u << i)) && ((mp.memoryTypes[i].propertyFlags & both) == both)) {
            if (out_has_preferred) *out_has_preferred = true;
            return i;
        }
    }
    if (preferred != 0) {
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
            if ((type_bits & (1u << i)) && ((mp.memoryTypes[i].propertyFlags & required) == required)) {
                if (out_has_preferred) *out_has_preferred = false;
                return i;
            }
        }
    }
    if (out_has_preferred) *out_has_preferred = false;
    return UINT32_MAX;
}

bool AegisVulkanPresenter::init_vulkan_ahb(AegisGpuStatus &status) {
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "aegis-presenter";
    app.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    if (vkCreateInstance(&ici, nullptr, &instance_) != VK_SUCCESS) {
        return false;
    }

    uint32_t pcount = 0;
    if (vkEnumeratePhysicalDevices(instance_, &pcount, nullptr) != VK_SUCCESS || pcount == 0) {
        return false;
    }
    std::vector<VkPhysicalDevice> devs(pcount);
    VkResult enum_res = vkEnumeratePhysicalDevices(instance_, &pcount, devs.data());
    if ((enum_res != VK_SUCCESS && enum_res != VK_INCOMPLETE) || pcount == 0) {
        return false;
    }
    devs.resize(pcount);

    struct CandidateGpu {
        VkPhysicalDevice dev = VK_NULL_HANDLE;
        VkPhysicalDeviceProperties props{};
        uint32_t queue_family = UINT32_MAX;
        bool has_graphics_queue = false;
        bool has_dmabuf = false;
        bool has_ext_mem_fd = false;
        bool has_dedicated = false;
        bool has_ext_mem = false;
        bool has_queue_foreign = false;
        bool has_drm_modifier = false;
        bool has_bind_mem2 = false;
        bool has_sampler_ycbcr = false;
        bool has_img_fmt_list = false;
        int score = -1;
    };

    CandidateGpu best{};
    for (VkPhysicalDevice dev : devs) {
        CandidateGpu cand{};
        cand.dev = dev;
        vkGetPhysicalDeviceProperties(dev, &cand.props);

        uint32_t ext_count = 0;
        if (vkEnumerateDeviceExtensionProperties(dev, nullptr, &ext_count, nullptr) != VK_SUCCESS) {
            continue;
        }
        std::vector<VkExtensionProperties> exts(ext_count);
        if (ext_count > 0 &&
            vkEnumerateDeviceExtensionProperties(dev, nullptr, &ext_count, exts.data()) != VK_SUCCESS) {
            continue;
        }

        bool has_ahb = false;
        for (const auto &e : exts) {
            if (strcmp(e.extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0) has_ahb = true;
            if (strcmp(e.extensionName, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME) == 0) cand.has_dmabuf = true;
            if (strcmp(e.extensionName, VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0) cand.has_ext_mem_fd = true;
            if (strcmp(e.extensionName, VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME) == 0) cand.has_dedicated = true;
            if (strcmp(e.extensionName, VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME) == 0) cand.has_ext_mem = true;
            if (strcmp(e.extensionName, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) == 0) cand.has_queue_foreign = true;
            if (strcmp(e.extensionName, VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME) == 0) cand.has_drm_modifier = true;
            if (strcmp(e.extensionName, VK_KHR_BIND_MEMORY_2_EXTENSION_NAME) == 0) cand.has_bind_mem2 = true;
            if (strcmp(e.extensionName, VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME) == 0) cand.has_sampler_ycbcr = true;
            if (strcmp(e.extensionName, VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME) == 0) cand.has_img_fmt_list = true;
        }
        if (!has_ahb) {
            LOGI("Skipping Vulkan GPU %s (type=%s): lacks VK_ANDROID_external_memory_android_hardware_buffer",
                 cand.props.deviceName, vk_device_type_str(cand.props.deviceType));
            continue;
        }

        uint32_t qcount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(dev, &qcount, nullptr);
        if (qcount == 0) continue;
        std::vector<VkQueueFamilyProperties> qprops(qcount);
        vkGetPhysicalDeviceQueueFamilyProperties(dev, &qcount, qprops.data());

        uint32_t first_gfx = UINT32_MAX;
        uint32_t first_xfer = UINT32_MAX;
        for (uint32_t i = 0; i < qcount; i++) {
            if (qprops[i].queueCount == 0) continue;
            if (first_gfx == UINT32_MAX && (qprops[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
                first_gfx = i;
            }
            if (first_xfer == UINT32_MAX && (qprops[i].queueFlags & VK_QUEUE_TRANSFER_BIT)) {
                first_xfer = i;
            }
        }
        if (first_gfx != UINT32_MAX) {
            cand.queue_family = first_gfx;
            cand.has_graphics_queue = true;
        } else if (first_xfer != UINT32_MAX) {
            cand.queue_family = first_xfer;
            cand.has_graphics_queue = false;
        } else {
            continue;
        }

        int score = 0;
        switch (cand.props.deviceType) {
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU:
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU:
                score += 1000;
                break;
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU:
                score += 500;
                break;
            case VK_PHYSICAL_DEVICE_TYPE_OTHER:
                score += 200;
                break;
            case VK_PHYSICAL_DEVICE_TYPE_CPU:
                score += 50;
                break;
            default:
                break;
        }
        if (cand.has_graphics_queue) score += 100;
        if (cand.has_dmabuf && cand.has_ext_mem_fd) score += 20;
        cand.score = score;

        if (cand.score > best.score) {
            best = cand;
        }
    }

    if (best.dev == VK_NULL_HANDLE) {
        LOGE("No eligible Vulkan physical device found (enumerated=%u; require AHB + graphics/transfer queue)", pcount);
        return false;
    }

    phys_dev_ = best.dev;
    queue_family_ = best.queue_family;
    has_graphics_queue_ = best.has_graphics_queue;
    memset(status.gpu_name, 0, sizeof(status.gpu_name));
    strncpy(status.gpu_name, best.props.deviceName, sizeof(status.gpu_name) - 1);
    LOGI("Selected Vulkan GPU: %s (type=%s, score=%d, qfam=%u, gfx=%d, dmabuf_ext=%d)",
         best.props.deviceName, vk_device_type_str(best.props.deviceType),
         best.score, queue_family_, has_graphics_queue_ ? 1 : 0,
         (best.has_dmabuf && best.has_ext_mem_fd) ? 1 : 0);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci{};
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = queue_family_;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;

    std::vector<const char *> dev_exts = {
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
    };
    if (best.has_ext_mem) dev_exts.push_back(VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME);
    if (best.has_dedicated) dev_exts.push_back(VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME);
    if (best.has_queue_foreign) dev_exts.push_back(VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);
    const bool enable_dmabuf_exts = has_graphics_queue_ && best.has_dmabuf && best.has_ext_mem_fd;
    if (enable_dmabuf_exts) {
        dev_exts.push_back(VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME);
        dev_exts.push_back(VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME);
    }
    const bool can_enable_drm_mod =
        enable_dmabuf_exts && best.has_drm_modifier && best.has_bind_mem2 &&
        best.has_sampler_ycbcr && best.has_img_fmt_list;
    if (can_enable_drm_mod) {
        dev_exts.push_back(VK_KHR_BIND_MEMORY_2_EXTENSION_NAME);
        dev_exts.push_back(VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME);
        dev_exts.push_back(VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME);
        dev_exts.push_back(VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME);
    }

    VkDeviceCreateInfo dci{};
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = static_cast<uint32_t>(dev_exts.size());
    dci.ppEnabledExtensionNames = dev_exts.data();
    if (vkCreateDevice(phys_dev_, &dci, nullptr, &device_) != VK_SUCCESS) {
        return false;
    }
    vkGetDeviceQueue(device_, queue_family_, 0, &queue_);
    has_queue_foreign_ = best.has_queue_foreign;
    has_drm_modifier_ = can_enable_drm_mod;

    if (enable_dmabuf_exts) {
        pfnGetMemFdProps_ = reinterpret_cast<PFN_vkGetMemoryFdPropertiesKHR>(
            vkGetDeviceProcAddr(device_, "vkGetMemoryFdPropertiesKHR"));
        has_dmabuf_import_ = (pfnGetMemFdProps_ != nullptr);
    } else {
        pfnGetMemFdProps_ = nullptr;
        has_dmabuf_import_ = false;
    }
    status.has_dmabuf_ext = has_dmabuf_import_ ? 1u : 0u;

    bool has_kgsl = (access("/dev/kgsl-3d0", F_OK) == 0);
    if (has_kgsl && strstr(best.props.deviceName, "Adreno") != nullptr && has_dmabuf_import_) {
        status.track_id = AEGIS_GPU_TRACK_TURNIP_KGSL;
    } else {
        status.track_id = AEGIS_GPU_TRACK_VULKAN_AHB;
    }

    auto pfnGetAhbProps = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
        vkGetDeviceProcAddr(device_, "vkGetAndroidHardwareBufferPropertiesANDROID"));
    if (!pfnGetAhbProps) return false;

    for (auto &slot : slots_) {
        VkAndroidHardwareBufferFormatPropertiesANDROID fmt_props{};
        fmt_props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;

        VkAndroidHardwareBufferPropertiesANDROID ahb_props{};
        ahb_props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
        ahb_props.pNext = &fmt_props;
        if (pfnGetAhbProps(device_, slot.ahb, &ahb_props) != VK_SUCCESS) {
            return false;
        }

        VkExternalMemoryImageCreateInfo emi{};
        emi.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
        emi.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

        VkImageCreateInfo imci{};
        imci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        imci.pNext = &emi;
        imci.imageType = VK_IMAGE_TYPE_2D;
        imci.format = (fmt_props.format != VK_FORMAT_UNDEFINED) ? fmt_props.format : VK_FORMAT_R8G8B8A8_UNORM;
        imci.extent = {width_, height_, 1};
        imci.mipLevels = 1;
        imci.arrayLayers = 1;
        imci.samples = VK_SAMPLE_COUNT_1_BIT;
        imci.tiling = VK_IMAGE_TILING_OPTIMAL;
        imci.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        imci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        imci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vkCreateImage(device_, &imci, nullptr, &slot.image) != VK_SUCCESS) {
            return false;
        }

        VkImportAndroidHardwareBufferInfoANDROID import_info{};
        import_info.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
        import_info.buffer = slot.ahb;

        VkMemoryDedicatedAllocateInfo ded_info{};
        ded_info.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
        ded_info.pNext = &import_info;
        ded_info.image = slot.image;

        uint32_t mtype = find_mem_type_pref(ahb_props.memoryTypeBits, 0, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, nullptr);
        if (mtype == UINT32_MAX) return false;

        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.pNext = &ded_info;
        mai.allocationSize = ahb_props.allocationSize;
        mai.memoryTypeIndex = mtype;
        if (vkAllocateMemory(device_, &mai, nullptr, &slot.memory) != VK_SUCCESS) {
            return false;
        }
        if (vkBindImageMemory(device_, slot.image, slot.memory, 0) != VK_SUCCESS) {
            return false;
        }
    }

    VkDeviceSize buf_bytes = static_cast<VkDeviceSize>(width_) * height_ * 4u;
    VkBufferCreateInfo bci{};
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = buf_bytes;
    bci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(device_, &bci, nullptr, &staging_buf_) != VK_SUCCESS) return false;

    VkMemoryRequirements req{};
    vkGetBufferMemoryRequirements(device_, staging_buf_, &req);
    bool staging_coherent = false;
    uint32_t stype = find_mem_type_pref(
        req.memoryTypeBits,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
        VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
        &staging_coherent);
    if (stype == UINT32_MAX) {
        LOGE("No HOST_VISIBLE memory type available for staging buffer (typeBits=0x%x)", req.memoryTypeBits);
        return false;
    }
    staging_coherent_ = staging_coherent;

    VkMemoryAllocateInfo smai{};
    smai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    smai.allocationSize = req.size;
    smai.memoryTypeIndex = stype;
    if (vkAllocateMemory(device_, &smai, nullptr, &staging_mem_) != VK_SUCCESS) return false;
    if (vkBindBufferMemory(device_, staging_buf_, staging_mem_, 0) != VK_SUCCESS) return false;
    void *mapped = nullptr;
    if (vkMapMemory(device_, staging_mem_, 0, VK_WHOLE_SIZE, 0, &mapped) != VK_SUCCESS) return false;
    staging_mapped_ = static_cast<uint8_t *>(mapped);

    VkCommandPoolCreateInfo cpci{};
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.queueFamilyIndex = queue_family_;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    if (vkCreateCommandPool(device_, &cpci, nullptr, &cmd_pool_) != VK_SUCCESS) return false;

    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = cmd_pool_;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (vkAllocateCommandBuffers(device_, &cbai, &cmd_buf_) != VK_SUCCESS) return false;

    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence(device_, &fci, nullptr, &fence_) != VK_SUCCESS) return false;
    return true;
}

bool AegisVulkanPresenter::run_200ms_canary() {
    if (slots_.empty() || !staging_mapped_) return false;
    memset(staging_mapped_, 0x18, static_cast<size_t>(width_) * height_ * 4u);
    return submit_staging_to_slot(0, 200'000'000ULL);
}

bool AegisVulkanPresenter::upload_via_vulkan(uint32_t idx, const uint8_t *rgba_pixels) {
    if (rgba_pixels != staging_mapped_) {
        memcpy(staging_mapped_, rgba_pixels, static_cast<size_t>(width_) * height_ * 4u);
    }
    return submit_staging_to_slot(idx, 500'000'000ULL);
}

bool AegisVulkanPresenter::submit_staging_to_slot(uint32_t idx, uint64_t timeout_ns) {
    vkResetFences(device_, 1, &fence_);
    vkResetCommandBuffer(cmd_buf_, 0);

    VkCommandBufferBeginInfo bi{};
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (vkBeginCommandBuffer(cmd_buf_, &bi) != VK_SUCCESS) return false;

    VkImageMemoryBarrier to_dst{};
    to_dst.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    to_dst.srcAccessMask = 0;
    to_dst.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    to_dst.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    to_dst.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    if (has_queue_foreign_ && slots_[idx].released_to_foreign) {
        to_dst.srcQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
        to_dst.dstQueueFamilyIndex = queue_family_;
    } else {
        to_dst.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        to_dst.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    }
    to_dst.image = slots_[idx].image;
    to_dst.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd_buf_, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &to_dst);

    VkBufferImageCopy region{};
    region.bufferOffset = 0;
    region.bufferRowLength = 0;
    region.bufferImageHeight = 0;
    region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.imageOffset = {0, 0, 0};
    region.imageExtent = {width_, height_, 1};
    vkCmdCopyBufferToImage(cmd_buf_, staging_buf_, slots_[idx].image,
                           VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

    VkImageMemoryBarrier to_gen{};
    to_gen.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    to_gen.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    to_gen.dstAccessMask = 0;
    to_gen.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    to_gen.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    if (has_queue_foreign_) {
        to_gen.srcQueueFamilyIndex = queue_family_;
        to_gen.dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
    } else {
        to_gen.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        to_gen.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    }
    to_gen.image = slots_[idx].image;
    to_gen.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd_buf_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &to_gen);

    if (vkEndCommandBuffer(cmd_buf_) != VK_SUCCESS) return false;

    if (!staging_coherent_) {
        VkMappedMemoryRange range{};
        range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
        range.memory = staging_mem_;
        range.offset = 0;
        range.size = VK_WHOLE_SIZE;
        if (vkFlushMappedMemoryRanges(device_, 1, &range) != VK_SUCCESS) return false;
    }

    VkSubmitInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd_buf_;
    if (vkQueueSubmit(queue_, 1, &si, fence_) != VK_SUCCESS) return false;

    /* CRITICAL INVARIANT: wait vkWaitForFences STRICTLY INSIDE u:r:su:s0 (zero sync_file FD sent to App!) */
    if (vkWaitForFences(device_, 1, &fence_, VK_TRUE, timeout_ns) != VK_SUCCESS) return false;
    slots_[idx].initialized_layout = true;
    slots_[idx].released_to_foreign = has_queue_foreign_;
    return true;
}

bool AegisVulkanPresenter::blit_image_to_slot(VkImage src_img, uint32_t src_w, uint32_t src_h,
                                              uint32_t idx, uint64_t timeout_ns) {
    if (!has_graphics_queue_) return false;
    vkResetFences(device_, 1, &fence_);
    vkResetCommandBuffer(cmd_buf_, 0);

    VkCommandBufferBeginInfo bi{};
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (vkBeginCommandBuffer(cmd_buf_, &bi) != VK_SUCCESS) return false;

    VkImageMemoryBarrier barriers[2]{};
    barriers[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barriers[0].srcAccessMask = 0;
    barriers[0].dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    barriers[0].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    barriers[0].newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    barriers[0].srcQueueFamilyIndex = has_queue_foreign_ ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_IGNORED;
    barriers[0].dstQueueFamilyIndex = has_queue_foreign_ ? queue_family_ : VK_QUEUE_FAMILY_IGNORED;
    barriers[0].image = src_img;
    barriers[0].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    barriers[1].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barriers[1].srcAccessMask = 0;
    barriers[1].dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barriers[1].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    barriers[1].newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    if (has_queue_foreign_ && slots_[idx].released_to_foreign) {
        barriers[1].srcQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
        barriers[1].dstQueueFamilyIndex = queue_family_;
    } else {
        barriers[1].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        barriers[1].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    }
    barriers[1].image = slots_[idx].image;
    barriers[1].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    vkCmdPipelineBarrier(cmd_buf_, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, nullptr, 0, nullptr, 2, barriers);

    VkImageBlit blit{};
    blit.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    blit.srcOffsets[0] = {0, 0, 0};
    blit.srcOffsets[1] = {static_cast<int32_t>(src_w), static_cast<int32_t>(src_h), 1};
    blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    blit.dstOffsets[0] = {0, 0, 0};
    blit.dstOffsets[1] = {static_cast<int32_t>(width_), static_cast<int32_t>(height_), 1};
    vkCmdBlitImage(cmd_buf_, src_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                   slots_[idx].image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                   1, &blit, VK_FILTER_LINEAR);

    VkImageMemoryBarrier to_gen{};
    to_gen.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    to_gen.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    to_gen.dstAccessMask = 0;
    to_gen.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    to_gen.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    if (has_queue_foreign_) {
        to_gen.srcQueueFamilyIndex = queue_family_;
        to_gen.dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
    } else {
        to_gen.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        to_gen.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    }
    to_gen.image = slots_[idx].image;
    to_gen.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd_buf_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &to_gen);

    if (vkEndCommandBuffer(cmd_buf_) != VK_SUCCESS) return false;

    VkSubmitInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd_buf_;
    if (vkQueueSubmit(queue_, 1, &si, fence_) != VK_SUCCESS) return false;

    if (vkWaitForFences(device_, 1, &fence_, VK_TRUE, timeout_ns) != VK_SUCCESS) return false;
    slots_[idx].initialized_layout = true;
    slots_[idx].released_to_foreign = has_queue_foreign_;
    return true;
}

bool AegisVulkanPresenter::upload_via_cpu_ahb(uint32_t idx, const uint8_t *rgba_pixels) {
    AHardwareBuffer *ahb = slots_[idx].ahb;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(ahb, &desc);
    void *vaddr = nullptr;
    if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &vaddr) != 0 || !vaddr) {
        return false;
    }
    uint8_t *dst = static_cast<uint8_t *>(vaddr);
    uint32_t row_bytes = width_ * 4u;
    uint32_t dst_stride = desc.stride * 4u;
    for (uint32_t y = 0; y < height_; y++) {
        memcpy(dst + static_cast<size_t>(y) * dst_stride,
               rgba_pixels + static_cast<size_t>(y) * row_bytes,
               row_bytes);
    }
    AHardwareBuffer_unlock(ahb, nullptr);
    return true;
}

void AegisVulkanPresenter::cleanup_vulkan() {
    if (device_ != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device_);
        if (fence_ != VK_NULL_HANDLE) vkDestroyFence(device_, fence_, nullptr);
        if (cmd_pool_ != VK_NULL_HANDLE) vkDestroyCommandPool(device_, cmd_pool_, nullptr);
        if (staging_mapped_ && staging_mem_ != VK_NULL_HANDLE) vkUnmapMemory(device_, staging_mem_);
        if (staging_buf_ != VK_NULL_HANDLE) vkDestroyBuffer(device_, staging_buf_, nullptr);
        if (staging_mem_ != VK_NULL_HANDLE) vkFreeMemory(device_, staging_mem_, nullptr);
        for (auto &s : slots_) {
            if (s.image != VK_NULL_HANDLE) vkDestroyImage(device_, s.image, nullptr);
            if (s.memory != VK_NULL_HANDLE) vkFreeMemory(device_, s.memory, nullptr);
            s.image = VK_NULL_HANDLE;
            s.memory = VK_NULL_HANDLE;
            s.initialized_layout = false;
            s.released_to_foreign = false;
        }
        vkDestroyDevice(device_, nullptr);
        device_ = VK_NULL_HANDLE;
    }
    if (instance_ != VK_NULL_HANDLE) {
        vkDestroyInstance(instance_, nullptr);
        instance_ = VK_NULL_HANDLE;
    }
    phys_dev_ = VK_NULL_HANDLE;
    queue_ = VK_NULL_HANDLE;
    queue_family_ = 0;
    fence_ = VK_NULL_HANDLE;
    cmd_pool_ = VK_NULL_HANDLE;
    cmd_buf_ = VK_NULL_HANDLE;
    staging_buf_ = VK_NULL_HANDLE;
    staging_mem_ = VK_NULL_HANDLE;
    staging_mapped_ = nullptr;
    staging_coherent_ = false;
    has_graphics_queue_ = false;
    has_dmabuf_import_ = false;
    has_queue_foreign_ = false;
    has_drm_modifier_ = false;
    pfnGetMemFdProps_ = nullptr;
}

void AegisVulkanPresenter::cleanup() {
    cleanup_vulkan();
    for (auto &s : slots_) {
        if (s.ahb) {
            AHardwareBuffer_release(s.ahb);
            s.ahb = nullptr;
        }
    }
    slots_.clear();
}
