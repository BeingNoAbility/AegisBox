/*
 * aegis-presenter (packaged as jniLibs/<abi>/libaegis_presenter.so, 16KB ELF aligned).
 *
 * Independent crash-isolated privileged presentation engine (u:r:su:s0 / u:r:ksu:s0):
 * 1. Calls prctl(PR_SET_DUMPABLE, 0) on startup.
 * 2. Reverse-connects to App's filesystem-path display.sock, verifies SO_PEERCRED + 256-bit token.
 * 3. Receives App's triple-buffered AHardwareBuffer swapchain via AHardwareBuffer_recvHandleFromUnixSocket().
 * 4. Runs a 200ms Vulkan AHB GPU canary (VK_ANDROID_external_memory_android_hardware_buffer):
 *    - Imports all 3 App AHBs as VkImages, blits guest frames via vkCmdCopyBufferToImage,
 *      waits vkWaitForFences strictly inside u:r:su:s0 (ZERO su-domain FDs ever sent to App!).
 *    - Falls back cleanly to AHardwareBuffer_lock/unlock CPU path if Vulkan AHB is unavailable.
 * 5. Ingests live Linux X11 desktop pixels via zero-copy RAM mmap of <host_dir>/Xvfb_screen0
 *    (XWD v7 framebuffer) AND injects real mouse/keyboard events via wire-level X11 + XTEST
 *    directly over <host_dir>/X11-unix/X0 (zero libX11 dependency!).
 */

#define VK_USE_PLATFORM_ANDROID_KHR 1

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "aegis_display_proto.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "aegis-presenter", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "aegis-presenter", __VA_ARGS__)

static std::atomic<bool> g_stop{false};

static void on_signal(int) {
    g_stop.store(true, std::memory_order_relaxed);
}

static bool read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = static_cast<uint8_t *>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

static bool write_exact(int fd, const void *buf, size_t len) {
    const uint8_t *p = static_cast<const uint8_t *>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static bool constant_time_eq(const char *a, const char *b, size_t n) {
    uint8_t diff = 0;
    for (size_t i = 0; i < n; i++) {
        diff |= static_cast<uint8_t>(a[i] ^ b[i]);
    }
    return diff == 0;
}

static bool send_packet(int fd, std::mutex &mtx, uint32_t type, const void *payload, uint32_t len) {
    std::lock_guard<std::mutex> lk(mtx);
    AegisDisplayHdr hdr{type, len};
    if (!write_exact(fd, &hdr, sizeof(hdr))) return false;
    if (len > 0 && payload) {
        if (!write_exact(fd, payload, len)) return false;
    }
    return true;
}

/* ============================================================================
 * Wire-Level X11 + XTEST Client (Zero libX11 dependency!)
 * Connects to <host_dir>/X11-unix/X0 (container /tmp/.X11-unix/X0) and injects
 * real MotionNotify, ButtonPress/Release, and KeyPress/Release events!
 * ============================================================================ */
class X11TestClient {
public:
    ~X11TestClient() { disconnect(); }

    void set_socket_path(const std::string &path) { sock_path_ = path; }

    bool ensure_connected() {
        std::lock_guard<std::mutex> lk(mtx_);
        if (fd_ >= 0) return true;
        return connect_locked();
    }

    void disconnect() {
        std::lock_guard<std::mutex> lk(mtx_);
        if (fd_ >= 0) {
            close(fd_);
            fd_ = -1;
        }
        xtest_opcode_ = 0;
        keysym_map_.clear();
    }

    void inject_motion(int32_t x, int32_t y) {
        std::lock_guard<std::mutex> lk(mtx_);
        if (fd_ < 0 && !connect_locked()) return;
        if (xtest_opcode_ == 0) return;
        // XTestFakeInput: type=6 (MotionNotify), detail=0 (absolute)
        send_fake_input_locked(6, 0, static_cast<int16_t>(x), static_cast<int16_t>(y));
    }

    void inject_button(uint32_t button, bool pressed) {
        std::lock_guard<std::mutex> lk(mtx_);
        if (fd_ < 0 && !connect_locked()) return;
        if (xtest_opcode_ == 0) return;
        // type=4 (ButtonPress), type=5 (ButtonRelease)
        send_fake_input_locked(pressed ? 4 : 5, static_cast<uint8_t>(button), 0, 0);
    }

    void inject_key(uint32_t code, bool pressed, bool is_keysym) {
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

private:
    std::string sock_path_;
    std::mutex mtx_;
    int fd_ = -1;
    uint32_t root_window_ = 0;
    uint8_t min_keycode_ = 8;
    uint8_t max_keycode_ = 255;
    uint8_t xtest_opcode_ = 0;
    uint8_t shift_keycode_ = 50;
    uint8_t unicode_scratch_keycode_ = 0;
    std::unordered_map<uint32_t, std::pair<uint8_t, bool>> keysym_map_;

    void bind_unicode_scratch_locked(uint32_t keysym) {
        if (fd_ < 0 || unicode_scratch_keycode_ == 0) return;
        // X11 ChangeKeyboardMapping (opcode=100, keycode_count=1, length=3 words=12 bytes, first=scratch, syms_per_kc=1)
        uint8_t req[12];
        memset(req, 0, sizeof(req));
        req[0] = 100;
        req[1] = 1; // keycode-count = 1
        uint16_t len_words = 3;
        memcpy(req + 2, &len_words, 2);
        req[4] = unicode_scratch_keycode_;
        req[5] = 1; // keysyms-per-keycode = 1
        memcpy(req + 8, &keysym, 4);
        (void)write_exact(fd_, req, sizeof(req));
    }

    void send_fake_input_locked(uint8_t ev_type, uint8_t detail, int16_t rx, int16_t ry) {
        // XTestFakeInput request (36 bytes = 9 32-bit words):
        // [0] major_opcode (xtest_opcode_)
        // [1] minor_opcode (2 = X_XTestFakeInput)
        // [2..3] request length = 9
        // [4] type (2=KeyPress, 3=KeyRelease, 4=ButtonPress, 5=ButtonRelease, 6=MotionNotify)
        // [5] detail (keycode / button / 0=absolute)
        // [6..7] pad
        // [8..11] time = 0 (CurrentTime)
        // [12..15] root = root_window_
        // [16..23] pad
        // [24..25] rootX
        // [26..27] rootY
        // [28..35] pad + deviceid=0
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

    bool connect_locked() {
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

        // 2. QueryExtension("XTEST") (opcode 98, len = 2 + pad(5)/4 = 4 words = 16 bytes)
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
};

/* ============================================================================
 * Vulkan AHardwareBuffer Blit Engine (with 200ms GPU Canary + CPU Fallback)
 * Runs entirely inside u:r:su:s0; completes vkWaitForFences BEFORE FrameReady!
 * ============================================================================ */
struct VulkanSlot {
    AHardwareBuffer *ahb = nullptr;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    bool initialized_layout = false;
    bool released_to_foreign = false;
};

class AegisVulkanPresenter {
public:
    ~AegisVulkanPresenter() { cleanup(); }

    bool init(uint32_t w, uint32_t h, const std::vector<AHardwareBuffer *> &ahbs, AegisGpuStatus &out_status) {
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
            cleanup_vulkan();
        }
        out_status.track_id = AEGIS_GPU_TRACK_CPU_AHB;
        strncpy(out_status.gpu_name, "CPU AHB Fallback (Zero-Fail)", sizeof(out_status.gpu_name) - 1);
        vulkan_active_ = false;
        return true;
    }

    /* Upload RGBA8888 frame of size width_*height_*4 into slots_[idx] and synchronize inside su domain! */
    bool present_rgba(uint32_t idx, const uint8_t *rgba_pixels) {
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

    /* Zero-copy DMA-BUF -> App AHB Vulkan GPU blit (Khronos-compliant VUID-00993/VUID-02816/FOREIGN_EXT) */
    bool present_dmabuf_fd(uint32_t idx, int dmabuf_fd, uint32_t src_w, uint32_t src_h,
                           uint32_t src_stride, uint32_t src_format, uint32_t src_offset) {
        if (idx >= slots_.size() || !vulkan_active_ || !has_dmabuf_import_ || !pfnGetMemFdProps_ || dmabuf_fd < 0) {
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
        uint32_t mtype = find_mem_type(req.memoryTypeBits & fd_props.memoryTypeBits, 0);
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

    /* Hardened memfd / DMA-BUF CPU fallback:
     * - 64-bit overflow & bounds checks (<= 8192x8192, row_bytes >= src_w*4, st_size >= 0)
     * - Probes kernel DMA_BUF_IOCTL_SYNC BEFORE trusting `kind` or calling mmap()!
     * - Zero SIGBUS risk: mmap() ONLY when F_SEAL_SHRINK is set OR kernel DMA_BUF_IOCTL_SYNC succeeded
     *   (genuine immutable-size dma_buf); untrusted/unsealed memfds ALWAYS use safe pread()!
     * - RAII guard guarantees DMA_BUF_SYNC_END on every return path.
     * - Always scales/swizzles into cached RAM scratch FIRST, then single sequential memcpy into Vulkan staging! */
    bool present_memfd_fd(uint32_t idx, int mem_fd, uint32_t kind, uint32_t src_w, uint32_t src_h,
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

        /* Kernel-verified DMA-BUF check BEFORE S_ISREG / mmap: DMA_BUF_IOCTL_SYNC only succeeds on genuine dma_buf FDs! */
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
            // Safe pread() path: 100% immune to SIGBUS even if an unsealed memfd is truncated mid-read!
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

        // Always compose/scale into cached RAM `scratch` first (avoids 15x uncached Vulkan WC staging penalty!)
        scratch.resize(static_cast<size_t>(width_) * height_ * 4u);
        uint8_t *dst = scratch.data();
        for (uint32_t y = 0; y < height_; y++) {
            uint32_t sy = (src_h == height_) ? y : static_cast<uint32_t>((static_cast<uint64_t>(y) * src_h) / height_);
            const uint8_t *srow = src + static_cast<size_t>(sy) * static_cast<size_t>(row_bytes);
            uint8_t *drow = dst + static_cast<size_t>(y) * width_ * 4u;
            if (src_w == width_ && src_format == 0u) {
                memcpy(drow, srow, static_cast<size_t>(width_) * 4u);
            } else if (src_w == width_ && src_format == 1u) {
                const uint32_t *srow32 = reinterpret_cast<const uint32_t *>(srow);
                uint32_t *drow32 = reinterpret_cast<uint32_t *>(drow);
                for (uint32_t x = 0; x < width_; x++) {
                    uint32_t px = srow32[x];
                    drow32[x] = 0xFF000000u | ((px & 0x000000FFu) << 16) | (px & 0x0000FF00u) | ((px & 0x00FF0000u) >> 16);
                }
            } else {
                for (uint32_t x = 0; x < width_; x++) {
                    uint32_t sx = (src_w == width_) ? x : static_cast<uint32_t>((static_cast<uint64_t>(x) * src_w) / width_);
                    if (src_format == 1u) { // BGRA -> RGBA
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

    uint8_t *staging_ptr() { return staging_mapped_; }
    bool is_vulkan_active() const { return vulkan_active_; }
    bool has_dmabuf_import() const { return has_dmabuf_import_; }

private:
    uint32_t width_ = 0;
    uint32_t height_ = 0;
    bool vulkan_active_ = false;
    bool has_dmabuf_import_ = false;
    bool has_queue_foreign_ = false;
    bool has_drm_modifier_ = false;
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

    uint32_t find_mem_type(uint32_t type_bits, VkMemoryPropertyFlags props) {
        VkPhysicalDeviceMemoryProperties mp{};
        vkGetPhysicalDeviceMemoryProperties(phys_dev_, &mp);
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
            if ((type_bits & (1u << i)) && ((mp.memoryTypes[i].propertyFlags & props) == props)) {
                return i;
            }
        }
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
            if (type_bits & (1u << i)) return i;
        }
        return UINT32_MAX;
    }

    bool init_vulkan_ahb(AegisGpuStatus &status) {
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
        vkEnumeratePhysicalDevices(instance_, &pcount, devs.data());
        phys_dev_ = devs[0];

        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(phys_dev_, &props);
        strncpy(status.gpu_name, props.deviceName, sizeof(status.gpu_name) - 1);

        // Probe extensions
        uint32_t ext_count = 0;
        vkEnumerateDeviceExtensionProperties(phys_dev_, nullptr, &ext_count, nullptr);
        std::vector<VkExtensionProperties> exts(ext_count);
        vkEnumerateDeviceExtensionProperties(phys_dev_, nullptr, &ext_count, exts.data());

        bool has_ahb = false;
        bool has_dmabuf = false;
        bool has_ext_mem_fd = false;
        bool has_dedicated = false;
        bool has_ext_mem = false;
        bool has_queue_foreign = false;
        bool has_drm_modifier = false;
        bool has_bind_mem2 = false;
        bool has_sampler_ycbcr = false;
        bool has_img_fmt_list = false;
        for (const auto &e : exts) {
            if (strcmp(e.extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0) has_ahb = true;
            if (strcmp(e.extensionName, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME) == 0) has_dmabuf = true;
            if (strcmp(e.extensionName, VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0) has_ext_mem_fd = true;
            if (strcmp(e.extensionName, VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME) == 0) has_dedicated = true;
            if (strcmp(e.extensionName, VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME) == 0) has_ext_mem = true;
            if (strcmp(e.extensionName, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) == 0) has_queue_foreign = true;
            if (strcmp(e.extensionName, VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME) == 0) has_drm_modifier = true;
            if (strcmp(e.extensionName, VK_KHR_BIND_MEMORY_2_EXTENSION_NAME) == 0) has_bind_mem2 = true;
            if (strcmp(e.extensionName, VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME) == 0) has_sampler_ycbcr = true;
            if (strcmp(e.extensionName, VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME) == 0) has_img_fmt_list = true;
        }
        status.has_dmabuf_ext = (has_dmabuf && has_ext_mem_fd) ? 1u : 0u;
        if (!has_ahb) {
            LOGE("GPU %s lacks VK_ANDROID_external_memory_android_hardware_buffer", props.deviceName);
            return false;
        }

        // Report TURNIP_KGSL ONLY when Adreno KGSL AND VK_EXT_external_memory_dma_buf are actually present
        bool has_kgsl = (access("/dev/kgsl-3d0", F_OK) == 0);
        if (has_kgsl && strstr(props.deviceName, "Adreno") != nullptr && has_dmabuf && has_ext_mem_fd) {
            status.track_id = AEGIS_GPU_TRACK_TURNIP_KGSL;
        } else {
            status.track_id = AEGIS_GPU_TRACK_VULKAN_AHB;
        }

        // Find graphics/transfer queue
        uint32_t qcount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(phys_dev_, &qcount, nullptr);
        std::vector<VkQueueFamilyProperties> qprops(qcount);
        vkGetPhysicalDeviceQueueFamilyProperties(phys_dev_, &qcount, qprops.data());
        queue_family_ = UINT32_MAX;
        for (uint32_t i = 0; i < qcount; i++) {
            if (qprops[i].queueFlags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_TRANSFER_BIT)) {
                queue_family_ = i;
                break;
            }
        }
        if (queue_family_ == UINT32_MAX) return false;

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qci{};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = queue_family_;
        qci.queueCount = 1;
        qci.pQueuePriorities = &prio;

        std::vector<const char *> dev_exts = {
            VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
        };
        if (has_ext_mem) dev_exts.push_back(VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME);
        if (has_ext_mem_fd) dev_exts.push_back(VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME);
        if (has_dmabuf && has_ext_mem_fd) dev_exts.push_back(VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME);
        if (has_dedicated) dev_exts.push_back(VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME);
        if (has_queue_foreign) dev_exts.push_back(VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);
        // Per Khronos Vulkan 1.1 spec (VUID-vkCreateDevice-ppEnabledExtensionNames-01387),
        // VK_EXT_image_drm_format_modifier requires VK_KHR_image_format_list under VK_API_VERSION_1_1!
        const bool can_enable_drm_mod = has_drm_modifier && has_bind_mem2 && has_sampler_ycbcr && has_img_fmt_list;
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
        has_queue_foreign_ = has_queue_foreign;
        has_drm_modifier_ = can_enable_drm_mod;

        if (has_dmabuf && has_ext_mem_fd) {
            pfnGetMemFdProps_ = reinterpret_cast<PFN_vkGetMemoryFdPropertiesKHR>(
                vkGetDeviceProcAddr(device_, "vkGetMemoryFdPropertiesKHR"));
            has_dmabuf_import_ = (pfnGetMemFdProps_ != nullptr);
        }

        auto pfnGetAhbProps = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
            vkGetDeviceProcAddr(device_, "vkGetAndroidHardwareBufferPropertiesANDROID"));
        if (!pfnGetAhbProps) return false;

        // Import each App-owned AHardwareBuffer into a VkImage!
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
            imci.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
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

            uint32_t mtype = find_mem_type(ahb_props.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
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

        // Create persistent host-visible staging buffer for fast RGBA upload -> GPU AHB image
        VkDeviceSize buf_bytes = static_cast<VkDeviceSize>(width_) * height_ * 4u;
        VkBufferCreateInfo bci{};
        bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bci.size = buf_bytes;
        bci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vkCreateBuffer(device_, &bci, nullptr, &staging_buf_) != VK_SUCCESS) return false;

        VkMemoryRequirements req{};
        vkGetBufferMemoryRequirements(device_, staging_buf_, &req);
        uint32_t stype = find_mem_type(
            req.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (stype == UINT32_MAX) return false;

        VkMemoryAllocateInfo smai{};
        smai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        smai.allocationSize = req.size;
        smai.memoryTypeIndex = stype;
        if (vkAllocateMemory(device_, &smai, nullptr, &staging_mem_) != VK_SUCCESS) return false;
        if (vkBindBufferMemory(device_, staging_buf_, staging_mem_, 0) != VK_SUCCESS) return false;
        void *mapped = nullptr;
        if (vkMapMemory(device_, staging_mem_, 0, buf_bytes, 0, &mapped) != VK_SUCCESS) return false;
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

    bool run_200ms_canary() {
        if (slots_.empty() || !staging_mapped_) return false;
        memset(staging_mapped_, 0x18, static_cast<size_t>(width_) * height_ * 4u);
        return submit_staging_to_slot(0, 200'000'000ULL);
    }

    bool upload_via_vulkan(uint32_t idx, const uint8_t *rgba_pixels) {
        if (rgba_pixels != staging_mapped_) {
            memcpy(staging_mapped_, rgba_pixels, static_cast<size_t>(width_) * height_ * 4u);
        }
        return submit_staging_to_slot(idx, 500'000'000ULL);
    }

    bool submit_staging_to_slot(uint32_t idx, uint64_t timeout_ns) {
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

        /* VUID-02816: dstAccessMask MUST be 0 on BOTTOM_OF_PIPE_BIT; release to FOREIGN_EXT for Adreno UBWC / Mali AFBC coherency! */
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

        /* CRITICAL INVARIANT: wait vkWaitForFences STRICTLY INSIDE u:r:su:s0 (zero sync_file FD sent to App!) */
        if (vkWaitForFences(device_, 1, &fence_, VK_TRUE, timeout_ns) != VK_SUCCESS) return false;
        slots_[idx].initialized_layout = true;
        slots_[idx].released_to_foreign = has_queue_foreign_;
        return true;
    }

    bool blit_image_to_slot(VkImage src_img, uint32_t src_w, uint32_t src_h, uint32_t idx, uint64_t timeout_ns) {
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

    bool upload_via_cpu_ahb(uint32_t idx, const uint8_t *rgba_pixels) {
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

    void cleanup_vulkan() {
        if (device_ != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(device_);
            if (fence_ != VK_NULL_HANDLE) vkDestroyFence(device_, fence_, nullptr);
            if (cmd_pool_ != VK_NULL_HANDLE) vkDestroyCommandPool(device_, cmd_pool_, nullptr);
            if (staging_mapped_) vkUnmapMemory(device_, staging_mem_);
            if (staging_buf_ != VK_NULL_HANDLE) vkDestroyBuffer(device_, staging_buf_, nullptr);
            if (staging_mem_ != VK_NULL_HANDLE) vkFreeMemory(device_, staging_mem_, nullptr);
            for (auto &s : slots_) {
                if (s.image != VK_NULL_HANDLE) vkDestroyImage(device_, s.image, nullptr);
                if (s.memory != VK_NULL_HANDLE) vkFreeMemory(device_, s.memory, nullptr);
                s.image = VK_NULL_HANDLE;
                s.memory = VK_NULL_HANDLE;
            }
            vkDestroyDevice(device_, nullptr);
            device_ = VK_NULL_HANDLE;
        }
        if (instance_ != VK_NULL_HANDLE) {
            vkDestroyInstance(instance_, nullptr);
            instance_ = VK_NULL_HANDLE;
        }
        fence_ = VK_NULL_HANDLE;
        cmd_pool_ = VK_NULL_HANDLE;
        staging_buf_ = VK_NULL_HANDLE;
        staging_mem_ = VK_NULL_HANDLE;
        staging_mapped_ = nullptr;
    }

    void cleanup() {
        cleanup_vulkan();
        for (auto &s : slots_) {
            if (s.ahb) {
                AHardwareBuffer_release(s.ahb);
                s.ahb = nullptr;
            }
        }
        slots_.clear();
    }
};

/* ============================================================================
 * Zero-Copy Xvfb XWD v7 Framebuffer Reader (<host_dir>/Xvfb_screen0)
 * ============================================================================ */
class XvfbMmapSource {
public:
    ~XvfbMmapSource() { unmap(); }

    void set_path(const std::string &path) { path_ = path; }

    bool refresh_mapping() {
        struct stat st{};
        if (stat(path_.c_str(), &st) != 0 || st.st_size < 104) {
            unmap();
            return false;
        }
        if (mapped_ && st.st_ino == ino_ && static_cast<size_t>(st.st_size) == map_size_) {
            return true;
        }
        unmap();
        int fd = open(path_.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        void *p = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_SHARED, fd, 0);
        close(fd);
        if (p == MAP_FAILED) return false;

        mapped_ = static_cast<const uint8_t *>(p);
        map_size_ = static_cast<size_t>(st.st_size);
        ino_ = st.st_ino;

        // Parse big-endian XWD v7 header (X11/XWDFile.h)
        uint32_t hdr_size = be32(0);
        uint32_t ver = be32(4);
        fb_w_ = be32(16);
        fb_h_ = be32(20);
        bpp_ = be32(44);
        bpl_ = be32(48);
        uint32_t ncolors = be32(76);
        pixel_off_ = static_cast<size_t>(hdr_size) + static_cast<size_t>(ncolors) * 12u;

        if (ver != 7 || fb_w_ == 0 || fb_h_ == 0 || (bpp_ != 32 && bpp_ != 24) ||
            pixel_off_ + static_cast<size_t>(bpl_) * fb_h_ > map_size_) {
            unmap();
            return false;
        }
        LOGI("Mapped live Xvfb framebuffer %s (%ux%u, bpp=%u, bpl=%u)",
             path_.c_str(), fb_w_, fb_h_, bpp_, bpl_);
        return true;
    }

    uint64_t sample_dirty_hash() const {
        if (!mapped_) return 0;
        const uint8_t *src = mapped_ + pixel_off_;
        uint64_t h = 1469598103934665603ULL;
        const size_t total = static_cast<size_t>(bpl_) * fb_h_;
        const size_t step = (total > 65536) ? ((total / 4096) & ~7u) : 8u;
        for (size_t off = 0; off + 8 <= total; off += (step ? step : 8)) {
            uint64_t v = 0;
            memcpy(&v, src + off, 8);
            h ^= v;
            h *= 1099511628211ULL;
        }
        return h;
    }

    bool copy_to_rgba(uint8_t *dst_rgba, uint32_t dst_w, uint32_t dst_h) {
        if (!mapped_) return false;
        const uint8_t *src = mapped_ + pixel_off_;

        // Fast 32-bit word BGRX -> Android RGBA8888 swizzle (4-8x faster than byte loops)
        for (uint32_t y = 0; y < dst_h; y++) {
            uint32_t sy = (fb_h_ == dst_h) ? y : static_cast<uint32_t>((static_cast<uint64_t>(y) * fb_h_) / dst_h);
            const uint8_t *srow = src + static_cast<size_t>(sy) * bpl_;
            uint32_t *drow32 = reinterpret_cast<uint32_t *>(dst_rgba + static_cast<size_t>(y) * dst_w * 4u);
            if (fb_w_ == dst_w && bpp_ == 32) {
                const uint32_t *srow32 = reinterpret_cast<const uint32_t *>(srow);
                for (uint32_t x = 0; x < dst_w; x++) {
                    uint32_t px = srow32[x]; // 0xXXRRGGBB (little-endian B,G,R,X)
                    drow32[x] = 0xFF000000u | ((px & 0x000000FFu) << 16) | (px & 0x0000FF00u) | ((px & 0x00FF0000u) >> 16);
                }
            } else {
                uint8_t *drow = reinterpret_cast<uint8_t *>(drow32);
                uint32_t spx = bpp_ / 8u;
                for (uint32_t x = 0; x < dst_w; x++) {
                    uint32_t sx = static_cast<uint32_t>((static_cast<uint64_t>(x) * fb_w_) / dst_w);
                    drow[x * 4 + 0] = srow[sx * spx + 2];
                    drow[x * 4 + 1] = srow[sx * spx + 1];
                    drow[x * 4 + 2] = srow[sx * spx + 0];
                    drow[x * 4 + 3] = 0xFF;
                }
            }
        }
        return true;
    }

    uint32_t width() const { return fb_w_; }
    uint32_t height() const { return fb_h_; }
    bool active() const { return mapped_ != nullptr; }

private:
    std::string path_;
    const uint8_t *mapped_ = nullptr;
    size_t map_size_ = 0;
    ino_t ino_ = 0;
    uint32_t fb_w_ = 0;
    uint32_t fb_h_ = 0;
    uint32_t bpp_ = 0;
    uint32_t bpl_ = 0;
    size_t pixel_off_ = 0;

    uint32_t be32(size_t off) const {
        return (static_cast<uint32_t>(mapped_[off]) << 24) |
               (static_cast<uint32_t>(mapped_[off + 1]) << 16) |
               (static_cast<uint32_t>(mapped_[off + 2]) << 8) |
               static_cast<uint32_t>(mapped_[off + 3]);
    }

    void unmap() {
        if (mapped_) {
            munmap(const_cast<uint8_t *>(mapped_), map_size_);
            mapped_ = nullptr;
            map_size_ = 0;
            ino_ = 0;
            fb_w_ = fb_h_ = 0;
        }
    }
};

/* Crisp animated Vulkan/AHB diagnostic wallpaper when waiting for guest X11 Xvfb */
static void render_standby_pattern(uint8_t *rgba, uint32_t w, uint32_t h, uint32_t seq, bool vk_ok) {
    uint32_t bar_x = (seq * 7u) % (w > 64 ? w - 64 : 1);
    for (uint32_t y = 0; y < h; y++) {
        uint8_t *row = rgba + static_cast<size_t>(y) * w * 4u;
        uint8_t bg_r = static_cast<uint8_t>(11 + (y * 14) / (h ? h : 1));
        uint8_t bg_g = static_cast<uint8_t>(18 + (y * 26) / (h ? h : 1));
        uint8_t bg_b = static_cast<uint8_t>(28 + (y * 42) / (h ? h : 1));
        bool grid_y = (y % 48 == 0);
        for (uint32_t x = 0; x < w; x++) {
            uint8_t r = bg_r, g = bg_g, b = bg_b;
            if (grid_y || (x % 48 == 0)) {
                r += 10; g += 18; b += 24;
            }
            // Animated Emerald/Cyan GPU heartbeat bar proving live zero-copy AHB frame pacing
            if (y >= h / 2 - 28 && y <= h / 2 + 28 && x >= bar_x && x < bar_x + 64) {
                r = vk_ok ? 16 : 245;
                g = vk_ok ? 185 : 158;
                b = vk_ok ? 129 : 11;
            }
            // Corner border accent
            if (y < 6 || y >= h - 6 || x < 6 || x >= w - 6) {
                r = 56; g = 189; b = 248;
            }
            row[x * 4 + 0] = r;
            row[x * 4 + 1] = g;
            row[x * 4 + 2] = b;
            row[x * 4 + 3] = 0xFF;
        }
    }
}

int main(int argc, char **argv) {
    /* HARD INVARIANT: prevent ptrace / /proc/pid/mem inspection & auto-exit if parent aegisd dies */
    prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
    prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    if (getppid() == 1) {
        return 1;
    }
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);

    std::string display_sock;
    std::string host_dir;
    uint32_t app_uid = 0;
    uint32_t lane_a_uid = 0;
    uint32_t req_w = 1280;
    uint32_t req_h = 720;
    uint32_t req_hz = 60;
    bool token_stdin = false;
    bool test_pattern = false;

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

    /* 5. Wire up X11 Xvfb mmap source + X11 XTEST input client */
    XvfbMmapSource xvfb;
    X11TestClient x11;
    if (!host_dir.empty()) {
        xvfb.set_path(host_dir + "/fb/Xvfb_screen0");
        x11.set_socket_path(host_dir + "/X11-unix/X0");
    }

    std::atomic<uint32_t> inflight_mask{0};
    std::atomic<int64_t> last_dmabuf_ms{0};
    std::atomic<bool> dmabuf_client_active{false};
    std::atomic<uint32_t> dmabuf_src_w{0};
    std::atomic<uint32_t> dmabuf_src_h{0};

    /* Input reader thread (App -> Presenter -> X11 XTEST) */
    std::thread input_thread([&]() {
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
                if ((src_w == 0 || src_h == 0) && xvfb.active()) {
                    src_w = xvfb.width();
                    src_h = xvfb.height();
                }
                if (src_w > 0 && src_h > 0 && sw_w > 0 && sw_h > 0) {
                    tx = static_cast<int32_t>((static_cast<int64_t>(mv.x) * src_w) / sw_w);
                    ty = static_cast<int32_t>((static_cast<int64_t>(mv.y) * src_h) / sw_h);
                }
                x11.inject_motion(tx, ty);
            } else if (hdr.type == AEGIS_DMSG_POINTER_BUTTON && hdr.payload_len == sizeof(AegisPointerButton)) {
                AegisPointerButton btn{};
                if (!read_exact(sock, &btn, sizeof(btn))) break;
                x11.inject_button(btn.button, btn.pressed != 0);
            } else if (hdr.type == AEGIS_DMSG_KEY_EVENT && hdr.payload_len == sizeof(AegisKeyEvent)) {
                AegisKeyEvent kev{};
                if (!read_exact(sock, &kev, sizeof(kev))) break;
                x11.inject_key(kev.code, kev.pressed != 0, kev.is_keysym != 0);
            } else {
                // Skip unknown payload via fixed 256B stack buffer (OOM-immune)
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
    });

    /* 6. Main dynamic-Hz render / presentation loop + hardened multiplexed zero-copy DMA-BUF/memfd receiver thread */
    std::mutex present_mtx;
    std::atomic<uint32_t> next_slot{0};
    std::atomic<uint32_t> seq{1};

    /* Acquire a free swapchain buffer slot respecting SurfaceFlinger OnComplete inflight_mask backpressure! */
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
        struct sockaddr_un addr{};
        addr.sun_family = AF_UNIX;
        if (dmabuf_sock_path.size() >= sizeof(addr.sun_path)) {
            close(srv);
            return;
        }
        strncpy(addr.sun_path, dmabuf_sock_path.c_str(), sizeof(addr.sun_path) - 1);
        if (bind(srv, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0) {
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

            // 1. Service existing readable clients in reverse order FIRST so pfds[1 + ci] is
            //    strictly 1:1 aligned with clients[ci] (erasing ci never shifts indices < ci!).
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
                    // Evict silent non-root Lane A clients so they can never starve UID 0 Xlorie!
                    close(clients[ci].fd);
                    clients.erase(clients.begin() + static_cast<ptrdiff_t>(ci));
                }
            }

            // 2. Accept incoming connections AFTER servicing pfds[1..n] so eviction/push_back
            //    can NEVER misalign pfds indices; UID 0 Xlorie can always preempt non-root clients!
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
                                // Evict oldest non-root client (or oldest client if all are root)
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
        // Only unlink dmabuf.sock if path STILL points to our bound (st_dev, st_ino) inode!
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

    uint64_t last_fb_hash = 0;
    uint32_t idle_ticks = 0;

    while (!g_stop.load(std::memory_order_relaxed)) {
        auto frame_start = std::chrono::steady_clock::now();
        auto now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            frame_start.time_since_epoch()).count();
        bool dmabuf_active = dmabuf_client_active.load(std::memory_order_acquire) ||
                             (now_ms - last_dmabuf_ms.load(std::memory_order_acquire)) < 2000;

        if (dmabuf_active) {
            x11.ensure_connected();
            // Sleep 50ms when Xlorie owns presentation (avoids 120Hz busy wakeups on standby thread)
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
            continue;
        }

        bool has_xvfb = !test_pattern && xvfb.refresh_mapping();
        // Compose into cached RAM buffer OUTSIDE present_mtx so dmabuf_thread is NEVER starved!
        uint8_t *dst_buf = cpu_scratch.data();

        bool should_present = false;
        if (has_xvfb) {
            x11.ensure_connected();
            uint64_t hash = xvfb.sample_dirty_hash();
            if (hash != last_fb_hash || idle_ticks >= 30 || seq.load() <= 3) {
                if (xvfb.copy_to_rgba(dst_buf, sw_w, sw_h)) {
                    last_fb_hash = hash;
                    idle_ticks = 0;
                    should_present = true;
                }
            } else {
                idle_ticks++;
            }
        } else {
            render_standby_pattern(dst_buf, sw_w, sw_h, seq.load(), presenter.is_vulkan_active());
            should_present = true;
        }

        if (should_present) {
            std::lock_guard<std::mutex> plk(present_mtx);
            /* Re-check BOTH client_active and 2s window inside present_mtx so a stale standby/Xvfb
             * frame NEVER clobbers a freshly arrived or reconnecting Xlorie frame! */
            auto recheck_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            if (!dmabuf_client_active.load(std::memory_order_acquire) &&
                (recheck_ms - last_dmabuf_ms.load(std::memory_order_acquire)) >= 2000) {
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
        auto target = std::chrono::microseconds(1000000u / req_hz); // Dynamic 60 / 90 / 120 / 144 Hz pacing
        if (elapsed < target) {
            std::this_thread::sleep_for(target - elapsed);
        }
    }

    shutdown(sock, SHUT_RDWR);
    if (input_thread.joinable()) input_thread.join();
    if (dmabuf_thread.joinable()) dmabuf_thread.join();
    close(sock);
    LOGI("aegis-presenter exited cleanly (frames presented=%u)", seq.load() - 1);
    return 0;
}
