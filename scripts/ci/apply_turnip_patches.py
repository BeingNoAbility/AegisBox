#!/usr/bin/env python3
"""Apply and verify AegisBox's minimal MIT patches for Mesa Turnip KGSL + X11 DRI3.

Targets upstream Mesa 26.3.x (pinned baseline: mesa-26.3.3).
Every anchor asserts exact count == 1 before patching, supports strict
idempotency (0 modifications on a second run), and runs post-condition checks.
"""

from __future__ import annotations

import pathlib
import re
import sys


class PatchError(RuntimeError):
    """Raised when an expected upstream anchor or post-condition fails."""


def read_text(path: pathlib.Path) -> str:
    if not path.is_file():
        raise PatchError(f"Expected Mesa source file missing: {path}")
    return path.read_text(encoding="utf-8")


def write_text_lf(path: pathlib.Path, content: str) -> None:
    with path.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(content)


def apply_exact_hunk(
    text: str,
    *,
    file_label: str,
    hunk_label: str,
    target: str,
    replacement: str,
    applied_marker: str | None = None,
) -> tuple[str, bool]:
    """Replace an exact single-occurrence anchor or verify it is already applied."""
    marker = applied_marker if applied_marker is not None else replacement
    if marker in text:
        if target != replacement and target in text.replace(replacement, ""):
            raise PatchError(
                f"[{file_label} :: {hunk_label}] Both old anchor and patched marker exist; "
                "source tree is in an inconsistent state."
            )
        return text, False

    count = text.count(target)
    if count != 1:
        raise PatchError(
            f"[{file_label} :: {hunk_label}] Anchor match count mismatch: "
            f"expected exactly 1 occurrence, found {count}."
        )

    updated = text.replace(target, replacement, 1)
    if marker not in updated:
        raise PatchError(
            f"[{file_label} :: {hunk_label}] Post-condition failed: marker not present after replace."
        )
    return updated, True


def patch_file(
    src_root: pathlib.Path,
    rel_path: str,
    hunks: list[dict[str, str | None]],
    post_checks: list[tuple[str, str]] | None = None,
) -> int:
    path = src_root / rel_path
    text = read_text(path)
    original = text
    applied_count = 0

    for hunk in hunks:
        text, changed = apply_exact_hunk(
            text,
            file_label=rel_path,
            hunk_label=str(hunk["label"]),
            target=str(hunk["target"]),
            replacement=str(hunk["replacement"]),
            applied_marker=hunk.get("marker"),
        )
        status = "APPLIED" if changed else "IDEMPOTENT"
        print(f"  [{status}] {rel_path} :: {hunk['label']}")
        if changed:
            applied_count += 1

    if post_checks:
        for check_label, snippet in post_checks:
            if snippet not in text:
                raise PatchError(
                    f"[{rel_path} :: post-check '{check_label}'] Required invariant missing."
                )

    if text != original:
        write_text_lf(path, text)

    return applied_count


def patch_1_meson_and_zero_libdrm_wsi(src_root: pathlib.Path) -> int:
    """Patch 1: Enable X11 DRI3/DMA-BUF WSI on Turnip KGSL without linking libdrm.so.2.

    Upstream mesa-26.3.3 sets system_has_kms_drm=false for KGSL-only Turnip builds
    (so dep_libdrm=null_dep and libdrm.so.2 is never linked), which caused:
      1) meson.build to drop with_dri_platform to 'none' (losing HAVE_X11_DRM and
         libxcb-dri3/present/sync/shm/xshmfence) when gallium-drivers is empty.
      2) src/vulkan/wsi/meson.build and wsi_common.c to omit wsi_common_drm.c and
         the WSI_IMAGE_TYPE_DRM switch cases (which would hit UNREACHABLE on
         vkCreateSwapchainKHR).
    wsi_common_drm.c only needs libdrm for drmIoctl (a trivial ioctl retry loop) and
    PCI/DRM fd comparisons (unused on KGSL, where tu_wsi_can_present_on_device returns true).
    """
    changes = 0

    changes += patch_file(
        src_root,
        "meson.build",
        [
            {
                "label": "pseudo-drm-for-kgsl-x11-turnip",
                "target": (
                    "elif host_machine.system() == 'gnu' or "
                    "(freedreno_kmds.contains('kgsl') and with_gallium_zink)\n"
                    "  with_dri_platform = 'pseudo-drm'"
                ),
                "replacement": (
                    "elif host_machine.system() == 'gnu' or "
                    "(freedreno_kmds.contains('kgsl') and "
                    "(with_gallium_zink or (with_freedreno_vk and get_option('platforms').contains('x11'))))\n"
                    "  with_dri_platform = 'pseudo-drm'"
                ),
            },
        ],
        post_checks=[
            ("keep-kgsl-no-libdrm", "system_has_kms_drm = false"),
            (
                "pseudo-drm-enables-have-x11-drm",
                "if with_dri_platform == 'drm' or with_dri_platform == 'pseudo-drm'\n"
                "    dep_xcb_dri3 = dependency('xcb-dri3', version : dep_xcb_dri3_version)",
            ),
            ("define-have-x11-drm", "pre_args += '-DHAVE_X11_DRM'"),
        ],
    )

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/meson.build",
        [
            {
                "label": "compile-wsi-common-drm-for-pseudo-drm-x11",
                "target": (
                    "if dep_libdrm.found()\n"
                    "  files_vulkan_wsi += files('wsi_common_drm.c')\n"
                    "endif"
                ),
                "replacement": (
                    "if dep_libdrm.found() or (with_dri_platform == 'pseudo-drm' and with_platform_x11)\n"
                    "  files_vulkan_wsi += files('wsi_common_drm.c')\n"
                    "endif"
                ),
            },
        ],
    )

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/wsi_common_drm.c",
        [
            {
                "label": "zero-libdrm-ioctl-shim",
                "target": (
                    "#include <stdlib.h>\n"
                    "#include <stdio.h>\n"
                    "#include <xf86drm.h>"
                ),
                "replacement": (
                    "#include <stdlib.h>\n"
                    "#include <stdio.h>\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "#include <xf86drm.h>\n"
                    "#else\n"
                    "#include <sys/ioctl.h>\n"
                    "#include \"drm-uapi/drm.h\"\n"
                    "#include \"util/libdrm.h\"\n"
                    "\n"
                    "static inline int\n"
                    "drmIoctl(int fd, unsigned long request, void *arg)\n"
                    "{\n"
                    "   int ret;\n"
                    "   do {\n"
                    "      ret = ioctl(fd, request, arg);\n"
                    "   } while (ret == -1 && (errno == EINTR || errno == EAGAIN));\n"
                    "   return ret;\n"
                    "}\n"
                    "#endif"
                ),
            },
            {
                "label": "guard-wsi-common-drm-devices-equal",
                "target": (
                    "bool\n"
                    "wsi_common_drm_devices_equal(int fd_a, int fd_b)\n"
                    "{\n"
                    "   drmDevicePtr device_a, device_b;\n"
                    "   int ret;\n"
                    "\n"
                    "   ret = drmGetDevice2(fd_a, 0, &device_a);\n"
                    "   if (ret)\n"
                    "      return false;\n"
                    "\n"
                    "   ret = drmGetDevice2(fd_b, 0, &device_b);\n"
                    "   if (ret) {\n"
                    "      drmFreeDevice(&device_a);\n"
                    "      return false;\n"
                    "   }\n"
                    "\n"
                    "   bool result = drmDevicesEqual(device_a, device_b);\n"
                    "\n"
                    "   drmFreeDevice(&device_a);\n"
                    "   drmFreeDevice(&device_b);\n"
                    "\n"
                    "   return result;\n"
                    "}"
                ),
                "replacement": (
                    "bool\n"
                    "wsi_common_drm_devices_equal(int fd_a, int fd_b)\n"
                    "{\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "   drmDevicePtr device_a, device_b;\n"
                    "   int ret;\n"
                    "\n"
                    "   ret = drmGetDevice2(fd_a, 0, &device_a);\n"
                    "   if (ret)\n"
                    "      return false;\n"
                    "\n"
                    "   ret = drmGetDevice2(fd_b, 0, &device_b);\n"
                    "   if (ret) {\n"
                    "      drmFreeDevice(&device_a);\n"
                    "      return false;\n"
                    "   }\n"
                    "\n"
                    "   bool result = drmDevicesEqual(device_a, device_b);\n"
                    "\n"
                    "   drmFreeDevice(&device_a);\n"
                    "   drmFreeDevice(&device_b);\n"
                    "\n"
                    "   return result;\n"
                    "#else\n"
                    "   (void)fd_a;\n"
                    "   (void)fd_b;\n"
                    "   return false;\n"
                    "#endif\n"
                    "}"
                ),
            },
        ],
    )

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/wsi_common_private.h",
        [
            {
                "label": "expose-wsi-drm-protos-for-have-x11-drm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "VkResult\n"
                    "wsi_prepare_signal_dma_buf_from_semaphore(struct wsi_swapchain *chain,"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "VkResult\n"
                    "wsi_prepare_signal_dma_buf_from_semaphore(struct wsi_swapchain *chain,"
                ),
            },
        ],
    )

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/wsi_common.c",
        [
            {
                "label": "get-blit-type-dmabuf-without-libdrm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "   case WSI_IMAGE_TYPE_DRM: {\n"
                    "      const struct wsi_drm_image_params *drm_params =\n"
                    "         container_of(params, const struct wsi_drm_image_params, base);\n"
                    "      return wsi_drm_image_needs_buffer_blit(wsi, drm_params) ?\n"
                    "         WSI_SWAPCHAIN_BUFFER_BLIT : WSI_SWAPCHAIN_NO_BLIT;\n"
                    "   }\n"
                    "#endif"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   case WSI_IMAGE_TYPE_DRM: {\n"
                    "      const struct wsi_drm_image_params *drm_params =\n"
                    "         container_of(params, const struct wsi_drm_image_params, base);\n"
                    "      return wsi_drm_image_needs_buffer_blit(wsi, drm_params) ?\n"
                    "         WSI_SWAPCHAIN_BUFFER_BLIT : WSI_SWAPCHAIN_NO_BLIT;\n"
                    "   }\n"
                    "#endif"
                ),
            },
            {
                "label": "configure-image-dmabuf-without-libdrm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "   case WSI_IMAGE_TYPE_DRM: {\n"
                    "      const struct wsi_drm_image_params *drm_params =\n"
                    "         container_of(params, const struct wsi_drm_image_params, base);\n"
                    "      return wsi_drm_configure_image(chain, pCreateInfo, drm_params, info);\n"
                    "   }\n"
                    "#endif"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   case WSI_IMAGE_TYPE_DRM: {\n"
                    "      const struct wsi_drm_image_params *drm_params =\n"
                    "         container_of(params, const struct wsi_drm_image_params, base);\n"
                    "      return wsi_drm_configure_image(chain, pCreateInfo, drm_params, info);\n"
                    "   }\n"
                    "#endif"
                ),
            },
            {
                "label": "init-swapchain-implicit-sync-without-libdrm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "   result = wsi_drm_init_swapchain_implicit_sync(chain);\n"
                    "   if (result != VK_SUCCESS)\n"
                    "      goto fail;\n"
                    "#endif"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   result = wsi_drm_init_swapchain_implicit_sync(chain);\n"
                    "   if (result != VK_SUCCESS)\n"
                    "      goto fail;\n"
                    "#endif"
                ),
            },
            {
                "label": "create-image-explicit-sync-without-libdrm",
                "target": (
                    "   if (info->explicit_sync) {\n"
                    "#if HAVE_LIBDRM\n"
                    "      result = wsi_create_image_explicit_sync_drm(chain, image);"
                ),
                "replacement": (
                    "   if (info->explicit_sync) {\n"
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "      result = wsi_create_image_explicit_sync_drm(chain, image);"
                ),
            },
            {
                "label": "destroy-image-explicit-sync-without-libdrm",
                "target": (
                    "   if (image->explicit_sync[WSI_ES_ACQUIRE].semaphore) {\n"
                    "#if HAVE_LIBDRM\n"
                    "      wsi_destroy_image_explicit_sync_drm(chain, image);\n"
                    "#endif"
                ),
                "replacement": (
                    "   if (image->explicit_sync[WSI_ES_ACQUIRE].semaphore) {\n"
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "      wsi_destroy_image_explicit_sync_drm(chain, image);\n"
                    "#endif"
                ),
            },
            {
                "label": "acquire-semaphore-dmabuf-sync-without-libdrm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "   VkResult result = chain->image_info.explicit_sync ?\n"
                    "      wsi_create_sync_for_image_syncobj(chain, image,\n"
                    "                                        VK_SYNC_FEATURE_GPU_WAIT,\n"
                    "                                        &semaphore->temporary) :\n"
                    "      wsi_create_sync_for_dma_buf_wait(chain, image,\n"
                    "                                       VK_SYNC_FEATURE_GPU_WAIT,\n"
                    "                                       &semaphore->temporary);"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   VkResult result = chain->image_info.explicit_sync ?\n"
                    "      wsi_create_sync_for_image_syncobj(chain, image,\n"
                    "                                        VK_SYNC_FEATURE_GPU_WAIT,\n"
                    "                                        &semaphore->temporary) :\n"
                    "      wsi_create_sync_for_dma_buf_wait(chain, image,\n"
                    "                                       VK_SYNC_FEATURE_GPU_WAIT,\n"
                    "                                       &semaphore->temporary);"
                ),
            },
            {
                "label": "acquire-fence-dmabuf-sync-without-libdrm",
                "target": (
                    "#ifdef HAVE_LIBDRM\n"
                    "   VkResult result = chain->image_info.explicit_sync ?\n"
                    "      wsi_create_sync_for_image_syncobj(chain, image,\n"
                    "                                        VK_SYNC_FEATURE_CPU_WAIT,\n"
                    "                                        &fence->temporary) :\n"
                    "      wsi_create_sync_for_dma_buf_wait(chain, image,\n"
                    "                                       VK_SYNC_FEATURE_CPU_WAIT,\n"
                    "                                       &fence->temporary);"
                ),
                "replacement": (
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   VkResult result = chain->image_info.explicit_sync ?\n"
                    "      wsi_create_sync_for_image_syncobj(chain, image,\n"
                    "                                        VK_SYNC_FEATURE_CPU_WAIT,\n"
                    "                                        &fence->temporary) :\n"
                    "      wsi_create_sync_for_dma_buf_wait(chain, image,\n"
                    "                                       VK_SYNC_FEATURE_CPU_WAIT,\n"
                    "                                       &fence->temporary);"
                ),
            },
            {
                "label": "signal-dmabuf-from-semaphore-without-libdrm",
                "target": (
                    "      if (swapchain->dma_buf_semaphore != VK_NULL_HANDLE) {\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "         assert(!swapchain->image_info.explicit_sync);\n"
                    "         results[i] = wsi_signal_dma_buf_from_semaphore(swapchain, image);"
                ),
                "replacement": (
                    "      if (swapchain->dma_buf_semaphore != VK_NULL_HANDLE) {\n"
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "         assert(!swapchain->image_info.explicit_sync);\n"
                    "         results[i] = wsi_signal_dma_buf_from_semaphore(swapchain, image);"
                ),
            },
        ],
    )

    return changes


def patch_2_tu_wsi(src_root: pathlib.Path) -> int:
    """Patch 2: KGSL WSI helper, can_present_on_device, and X11 present fence wait."""
    return patch_file(
        src_root,
        "src/freedreno/vulkan/tu_wsi.cc",
        [
            {
                "label": "include-string-udebug-tuknl",
                "target": (
                    "#include \"vk_util.h\"\n"
                    "#include \"wsi_common_drm.h\"\n"
                    "\n"
                    "#include \"tu_device.h\""
                ),
                "replacement": (
                    "#include <string.h>\n"
                    "\n"
                    "#include \"util/u_debug.h\"\n"
                    "#include \"vk_util.h\"\n"
                    "#include \"wsi_common_drm.h\"\n"
                    "\n"
                    "#include \"tu_device.h\"\n"
                    "#include \"tu_knl.h\""
                ),
            },
            {
                "label": "tu-wsi-is-kgsl-and-can-present",
                "target": (
                    "static bool\n"
                    "tu_wsi_can_present_on_device(VkPhysicalDevice physicalDevice, int fd)\n"
                    "{\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "   VK_FROM_HANDLE(tu_physical_device, pdevice, physicalDevice);\n"
                    "   return wsi_common_drm_devices_equal(fd, pdevice->local_fd);\n"
                    "#else\n"
                    "   return true;\n"
                    "#endif\n"
                    "}"
                ),
                "replacement": (
                    "static bool\n"
                    "tu_wsi_is_kgsl(const struct tu_physical_device *pdevice)\n"
                    "{\n"
                    "   return pdevice->instance->knl &&\n"
                    "          strcmp(pdevice->instance->knl->name, \"kgsl\") == 0;\n"
                    "}\n"
                    "\n"
                    "static bool\n"
                    "tu_wsi_can_present_on_device(VkPhysicalDevice physicalDevice, int fd)\n"
                    "{\n"
                    "   VK_FROM_HANDLE(tu_physical_device, pdevice, physicalDevice);\n"
                    "   if (tu_wsi_is_kgsl(pdevice))\n"
                    "      return true;\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "   return wsi_common_drm_devices_equal(fd, pdevice->local_fd);\n"
                    "#else\n"
                    "   return true;\n"
                    "#endif\n"
                    "}"
                ),
            },
            {
                "label": "enable-kgsl-x11-wait-for-fences",
                "target": (
                    "   physical_device->wsi_device.supports_modifiers = true;\n"
                    "   physical_device->wsi_device.can_present_on_device =\n"
                    "      tu_wsi_can_present_on_device;"
                ),
                "replacement": (
                    "   physical_device->wsi_device.supports_modifiers = true;\n"
                    "   physical_device->wsi_device.can_present_on_device =\n"
                    "      tu_wsi_can_present_on_device;\n"
                    "   physical_device->wsi_device.x11.wait_for_fences =\n"
                    "      tu_wsi_is_kgsl(physical_device) &&\n"
                    "      !debug_get_bool_option(\"MESA_DRI3_DISABLE_PRESENT_WAIT_FENCE\", false);"
                ),
            },
        ],
    )


def patch_3_wsi_x11_fences_and_xlorie(src_root: pathlib.Path) -> int:
    """Patch 3: X11 WSI KGSL wait_for_fences + Xlorie SHM fence fallback + modifiers gate."""
    changes = 0

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/wsi_common.h",
        [
            {
                "label": "add-wsi-device-x11-wait-for-fences",
                "target": (
                    "      /* Never report VK_SUBOPTIMAL_KHR. Used to workaround\n"
                    "       * games that cannot handle SUBOPTIMAL correctly. */\n"
                    "      bool ignore_suboptimal;\n"
                    "   } x11;"
                ),
                "replacement": (
                    "      /* Never report VK_SUBOPTIMAL_KHR. Used to workaround\n"
                    "       * games that cannot handle SUBOPTIMAL correctly. */\n"
                    "      bool ignore_suboptimal;\n"
                    "\n"
                    "      /* Wait for swapchain fences before submitting DRI3 presents even\n"
                    "       * outside MAILBOX mode (required on KGSL DMA-BUFs without implicit\n"
                    "       * kernel fences). */\n"
                    "      bool wait_for_fences;\n"
                    "   } x11;"
                ),
            },
        ],
    )

    changes += patch_file(
        src_root,
        "src/vulkan/wsi/wsi_common_x11.c",
        [
            {
                "label": "define-xcb-value-fallback",
                "target": (
                    "#ifndef XCB_PRESENT_CAPABILITY_ASYNC_MAY_TEAR\n"
                    "#define XCB_PRESENT_CAPABILITY_ASYNC_MAY_TEAR 8\n"
                    "#endif"
                ),
                "replacement": (
                    "#ifndef XCB_PRESENT_CAPABILITY_ASYNC_MAY_TEAR\n"
                    "#define XCB_PRESENT_CAPABILITY_ASYNC_MAY_TEAR 8\n"
                    "#endif\n"
                    "#ifndef XCB_VALUE\n"
                    "#define XCB_VALUE 2\n"
                    "#endif"
                ),
            },
            {
                "label": "add-disable-shm-fences-to-x11-swapchain",
                "target": (
                    "struct x11_swapchain {\n"
                    "   struct wsi_swapchain                        base;\n"
                    "\n"
                    "   bool                                         has_dri3_modifiers;\n"
                    "   bool                                         has_mit_shm;\n"
                    "   bool                                         has_async_may_tear;\n"
                    "   bool                                         msc_estimate_is_stable;"
                ),
                "replacement": (
                    "struct x11_swapchain {\n"
                    "   struct wsi_swapchain                        base;\n"
                    "\n"
                    "   bool                                         has_dri3_modifiers;\n"
                    "   bool                                         has_mit_shm;\n"
                    "   bool                                         has_async_may_tear;\n"
                    "   bool                                         msc_estimate_is_stable;\n"
                    "   bool                                         disable_shm_fences;"
                ),
            },
            {
                "label": "explicit-sync-release-without-libdrm",
                "target": (
                    "   VkResult result;\n"
                    "#ifdef HAVE_LIBDRM\n"
                    "   result = wsi_drm_wait_for_explicit_sync_release(&chain->base,"
                ),
                "replacement": (
                    "   VkResult result;\n"
                    "#if defined(HAVE_LIBDRM) || defined(HAVE_X11_DRM)\n"
                    "   result = wsi_drm_wait_for_explicit_sync_release(&chain->base,"
                ),
            },
            {
                "label": "guard-xshmfence-reset-null",
                "target": (
                    "   if (chain->has_dri3_modifiers &&\n"
                    "       !wsi_device->x11.ignore_suboptimal)\n"
                    "      options |= XCB_PRESENT_OPTION_SUBOPTIMAL;\n"
                    "\n"
                    "   xshmfence_reset(image->shm_fence);"
                ),
                "replacement": (
                    "   if (chain->has_dri3_modifiers &&\n"
                    "       !wsi_device->x11.ignore_suboptimal)\n"
                    "      options |= XCB_PRESENT_OPTION_SUBOPTIMAL;\n"
                    "\n"
                    "   if (image->shm_fence)\n"
                    "      xshmfence_reset(image->shm_fence);"
                ),
            },
            {
                "label": "check-x11-wait-for-fences-in-present-queue",
                "target": (
                    "      /* Not necessary to block when we have explicit sync */\n"
                    "      bool need_fence_wait =\n"
                    "            x11_needs_wait_for_fences(chain->base.wsi, wsi_conn, present_mode) &&\n"
                    "            !chain->base.image_info.explicit_sync;"
                ),
                "replacement": (
                    "      /* Not necessary to block when we have explicit sync */\n"
                    "      bool need_fence_wait =\n"
                    "            (chain->base.wsi->x11.wait_for_fences ||\n"
                    "             x11_needs_wait_for_fences(chain->base.wsi, wsi_conn, present_mode)) &&\n"
                    "            !chain->base.image_info.explicit_sync;"
                ),
            },
            {
                "label": "xlorie-dri3-fence-from-fd-fallback",
                "target": (
                    "out_fence:\n"
                    "   fence_fd = xshmfence_alloc_shm();\n"
                    "   if (fence_fd < 0)\n"
                    "      goto fail_pixmap;\n"
                    "\n"
                    "   image->shm_fence = xshmfence_map_shm(fence_fd);\n"
                    "   if (image->shm_fence == NULL)\n"
                    "      goto fail_shmfence_alloc;\n"
                    "\n"
                    "   image->sync_fence = xcb_generate_id(chain->conn);\n"
                    "   xcb_dri3_fence_from_fd(chain->conn,\n"
                    "                          image->pixmap,\n"
                    "                          image->sync_fence,\n"
                    "                          false,\n"
                    "                          fence_fd);\n"
                    "\n"
                    "   xshmfence_trigger(image->shm_fence);\n"
                    "   return VK_SUCCESS;"
                ),
                "replacement": (
                    "out_fence:\n"
                    "   if (chain->disable_shm_fences && !chain->base.image_info.explicit_sync) {\n"
                    "      image->shm_fence = NULL;\n"
                    "      image->sync_fence = XCB_NONE;\n"
                    "      return VK_SUCCESS;\n"
                    "   }\n"
                    "\n"
                    "   fence_fd = xshmfence_alloc_shm();\n"
                    "   if (fence_fd < 0)\n"
                    "      goto fail_pixmap;\n"
                    "\n"
                    "   image->shm_fence = xshmfence_map_shm(fence_fd);\n"
                    "   if (image->shm_fence == NULL)\n"
                    "      goto fail_shmfence_alloc;\n"
                    "\n"
                    "   image->sync_fence = xcb_generate_id(chain->conn);\n"
                    "   cookie = xcb_dri3_fence_from_fd_checked(chain->conn,\n"
                    "                                           image->pixmap,\n"
                    "                                           image->sync_fence,\n"
                    "                                           false,\n"
                    "                                           fence_fd);\n"
                    "   error = xcb_request_check(chain->conn, cookie);\n"
                    "   if (error != NULL) {\n"
                    "      uint8_t err_code = error->error_code;\n"
                    "      free(error);\n"
                    "      xshmfence_unmap_shm(image->shm_fence);\n"
                    "      image->shm_fence = NULL;\n"
                    "      image->sync_fence = XCB_NONE;\n"
                    "      if (err_code == XCB_VALUE && !chain->base.image_info.explicit_sync) {\n"
                    "         chain->disable_shm_fences = true;\n"
                    "         return VK_SUCCESS;\n"
                    "      }\n"
                    "      goto fail_pixmap;\n"
                    "   }\n"
                    "\n"
                    "   xshmfence_trigger(image->shm_fence);\n"
                    "   return VK_SUCCESS;"
                ),
            },
            {
                "label": "guard-x11-image-finish-sync-and-shm-fence",
                "target": (
                    "#ifdef HAVE_X11_DRM\n"
                    "      cookie = xcb_sync_destroy_fence(chain->conn, image->sync_fence);\n"
                    "      xcb_discard_reply(chain->conn, cookie.sequence);\n"
                    "      xshmfence_unmap_shm(image->shm_fence);\n"
                    "#endif"
                ),
                "replacement": (
                    "#ifdef HAVE_X11_DRM\n"
                    "      if (image->sync_fence != XCB_NONE) {\n"
                    "         cookie = xcb_sync_destroy_fence(chain->conn, image->sync_fence);\n"
                    "         xcb_discard_reply(chain->conn, cookie.sequence);\n"
                    "      }\n"
                    "      if (image->shm_fence)\n"
                    "         xshmfence_unmap_shm(image->shm_fence);\n"
                    "#endif"
                ),
            },
            {
                "label": "gate-has-dri3-modifiers-on-use-modifiers",
                "target": "   chain->has_dri3_modifiers = wsi_conn->has_dri3_modifiers;",
                "replacement": (
                    "   chain->has_dri3_modifiers = wsi_conn->has_dri3_modifiers && use_modifiers(wsi_device);"
                ),
            },
        ],
        post_checks=[
            (
                "wsi-x11-check-dri3-compatible-allows-no-drm-fd",
                "int dri3_fd = wsi_dri3_open(conn, screen->root, None);\n"
                "   if (dri3_fd == -1)\n"
                "      return true;",
            ),
            (
                "acquire-next-image-guards-null-shm-fence",
                "if (chain->images[*image_index].shm_fence &&\n"
                "       !chain->base.image_info.explicit_sync)\n"
                "      xshmfence_await(chain->images[*image_index].shm_fence);",
            ),
        ],
    )

    return changes


def patch_4_tu_knl_kgsl(src_root: pathlib.Path) -> int:
    """Patch 4: KGSL UBWC 7.0 (Adreno 840+), /dev/dma_heap/qcom,system fallback, and FD leak audit."""
    rel_path = "src/freedreno/vulkan/tu_knl_kgsl.cc"
    path = src_root / rel_path
    text = read_text(path)

    hunks: list[dict[str, str | None]] = [
        {
            "label": "dma-heap-qcom-system-fallback",
            "target": (
                "   static const char dma_heap_path[] = \"/dev/dma_heap/system\";\n"
                "   static const char ion_path[] = \"/dev/ion\";\n"
                "   int dma_fd;\n"
                "\n"
                "   dma_fd = open(dma_heap_path, O_RDONLY);\n"
                "   if (dma_fd >= 0) {\n"
                "      device->kgsl_dma_type = TU_KGSL_DMA_TYPE_DMAHEAP;"
            ),
            "replacement": (
                "   static const char dma_heap_path[] = \"/dev/dma_heap/system\";\n"
                "   static const char qcom_dma_heap_path[] = \"/dev/dma_heap/qcom,system\";\n"
                "   static const char ion_path[] = \"/dev/ion\";\n"
                "   int dma_fd;\n"
                "\n"
                "   dma_fd = open(dma_heap_path, O_RDONLY);\n"
                "   if (dma_fd < 0)\n"
                "      dma_fd = open(qcom_dma_heap_path, O_RDONLY);\n"
                "   if (dma_fd >= 0) {\n"
                "      device->kgsl_dma_type = TU_KGSL_DMA_TYPE_DMAHEAP;"
            ),
        },
    ]

    if "case KGSL_UBWC_7_0:" not in text:
        hunks.extend(
            [
                {
                    "label": "define-kgsl-ubwc-7-0-fallback",
                    "target": "#define KGSL_ION_SYSTEM_HEAP_MASK (1u << 25)",
                    "replacement": (
                        "#define KGSL_ION_SYSTEM_HEAP_MASK (1u << 25)\n"
                        "#ifndef KGSL_UBWC_7_0\n"
                        "#define KGSL_UBWC_7_0 7\n"
                        "#endif"
                    ),
                },
                {
                    "label": "handle-kgsl-ubwc-7-0",
                    "target": (
                        "   case KGSL_UBWC_4_0:\n"
                        "   case KGSL_UBWC_5_0:\n"
                        "   case KGSL_UBWC_6_0:\n"
                        "      device->ubwc_config.bank_swizzle_levels = 0x6;\n"
                        "      device->ubwc_config.macrotile_mode = FDL_MACROTILE_8_CHANNEL;\n"
                        "      break;"
                    ),
                    "replacement": (
                        "   case KGSL_UBWC_4_0:\n"
                        "   case KGSL_UBWC_5_0:\n"
                        "   case KGSL_UBWC_6_0:\n"
                        "   case KGSL_UBWC_7_0:\n"
                        "      device->ubwc_config.bank_swizzle_levels = 0x6;\n"
                        "      device->ubwc_config.macrotile_mode = FDL_MACROTILE_8_CHANNEL;\n"
                        "      break;"
                    ),
                },
            ]
        )
    else:
        print(f"  [IDEMPOTENT] {rel_path} :: handle-kgsl-ubwc-7-0 (already present)")

    changes = patch_file(
        src_root,
        rel_path,
        hunks,
        post_checks=[
            ("kgsl-ubwc-7-0-handled", "case KGSL_UBWC_7_0:"),
            ("dma-heap-qcom-fallback", '"/dev/dma_heap/qcom,system"'),
        ],
    )

    # Verify bo_init_new_dmaheap closes alloc.fd (no DMA-BUF FD leak regression).
    updated = read_text(path)
    m = re.search(r"bo_init_new_dmaheap\([^)]*\)\s*\{.*?\n\}", updated, flags=re.S)
    if not m or "close(alloc.fd);" not in m.group(0):
        raise PatchError(
            f"[{rel_path} :: post-check 'bo_init_new_dmaheap-closes-alloc-fd'] "
            "bo_init_new_dmaheap does not close alloc.fd; refusing to build leaky Turnip!"
        )
    print(f"  [VERIFIED] {rel_path} :: bo_init_new_dmaheap closes alloc.fd cleanly")
    return changes


def main(argv: list[str]) -> int:
    if len(argv) != 2 or argv[1] in ("-h", "--help"):
        print(f"Usage: {argv[0]} <mesa_src_dir>", file=sys.stderr)
        return 2

    src_root = pathlib.Path(argv[1]).resolve()
    if not src_root.is_dir():
        print(f"ERROR: Mesa source directory does not exist: {src_root}", file=sys.stderr)
        return 1

    print(f">>> Applying AegisBox Turnip KGSL + X11 DRI3 patches to {src_root} ...")
    total_changes = 0
    total_changes += patch_1_meson_and_zero_libdrm_wsi(src_root)
    total_changes += patch_2_tu_wsi(src_root)
    total_changes += patch_3_wsi_x11_fences_and_xlorie(src_root)
    total_changes += patch_4_tu_knl_kgsl(src_root)
    print(f">>> Turnip patch set complete ({total_changes} hunk(s) newly applied, all post-conditions verified).")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main(sys.argv))
    except PatchError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
