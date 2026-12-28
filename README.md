# AegisBox

**Zero-kernel-invasion, hardened native Linux host platform for KernelSU-rooted Android (GKI 5.15–6.12+, Android 13–16+).**

Architecture specification: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)  
Engineering invariants: [`GEMINI.md`](GEMINI.md)

## Three Non-Negotiable Red Lines

1. **Thorough isolation, never brick**
   - Zero modifications to `/system`, `/vendor`, or `/boot`.
   - Zero `/data/adb/modules` files, zero KernelSU boot scripts (`post-fs-data.sh`, `service.sh`, `boot-completed.d`), zero `.ko` LKM injection, zero `sepolicy.rule` patches.
   - Global SELinux remains **`Enforcing`** at all times; `aegisd` launches strictly on-demand via standard `su` + KernelSU App Profile.
2. **Never touch user data or disrupt daily Android use**
   - Zero `MANAGE_EXTERNAL_STORAGE` / `READ_MEDIA_*` / `READ_EXTERNAL_STORAGE` permissions.
   - Zero default `/sdcard` or `/data/media/0` bind mounts inside Linux containers.
   - Never mutates global Android `settings`, `device_config`, `iptables`, or `/etc/hosts`.
   - Ordinary container user runs as **`UID 60000 + inst_id`** (never colliding with `AID_SYSTEM 1000`).
3. **100% traceless uninstall (including forced uninstall while running)**
   - All persistent files live strictly inside `/data/user/0/io.github.beingnoability.aegisbox*/files/vault/`.
   - All container mounts live solely in `aegisd`'s private RAM Mount Namespace (`MS_PRIVATE` + `pivot_root`) with `LO_FLAGS_AUTOCLEAR`.
   - Dual-AND uninstall watchdog (`stat("/data/user/0/<pkg>") == ENOENT` / `IN_DELETE_SELF` **AND** package uninstalled) guarantees APK upgrades (`adb install -r`) preserve running containers while forced uninstall triggers complete teardown within 3 seconds.

## Repository Layout

- `runtime/` — Cross-compiled Rust workspace (16KB ELF-aligned):
  - `aegis-proto` — Shared JSON-RPC control protocol (including OverlayFS checkpoints, SAF file exchange, and presenter lifecycle), PTY framing, and `aegis-sudo` wire types.
  - `aegisd` — Privileged on-demand daemon (`aarch64-linux-android` & `x86_64-linux-android`, packaged as `jniLibs/<abi>/libaegisd.so`): runtime capability probe, Hybrid Cgroup v1/v2 manager, Mount NS + `pivot_root` + single-layer OverlayFS (`base.img` RO + `delta.img` RW) + synthetic `/dev` + `hidepid=2,gid=65533` `/proc` + `/tmp/.X11-unix` bind-mount, Lane A/B CapDrop + Seccomp-BPF + 4-branch `SECCOMP_RET_USER_NOTIF` + dynamic Landlock (ABI v1–v6), sparse `ext4 -b 4096` loop engine, `127.0.53.1:53` DNS forwarder, Bionic `sys.shutdown.requested` + dual-AND uninstall watchdogs.
  - `aegis-init` — Static 16KB-aligned Bionic Lane A subreaper/supervisor (`jniLibs/<abi>/libaegis_init.so`).
  - `aegis-sudo` — Static 16KB-aligned Bionic non-SUID Lane A → Lane B `SCM_RIGHTS` proxy (`jniLibs/<abi>/libaegis_sudo.so`).
  - `aegis-redteam` — Host/AVD destructive Red-Team verification binary (never bundled into the APK).
- `android/app/src/main/cpp/` — 16KB-aligned C/C++20 native layer:
  - `aegis_sysvshm.c` → `libaegis_sysvshm.so` — Zero-`libc` (`DT_NEEDED: none`, raw syscalls) SysV SHM preload shim for stock `CONFIG_SYSVIPC=n` GKI kernels.
  - `aegis_presenter_main.cpp` → `libaegis_presenter.so` — Crash-isolated privileged C++20 PIE (`PR_SET_DUMPABLE=0`): reverse-connects to App `display.sock`, imports App's triple-buffered `AHardwareBuffer` swapchain into Vulkan (`VK_ANDROID_external_memory_android_hardware_buffer`, 200ms GPU canary, in-domain `vkWaitForFences` with CPU AHB fallback, zero `su:fd` ever sent to App), supports `dmabuf.sock` (`VK_EXT_external_memory_dma_buf` → `vkCmdBlitImage` + `memfd` fallback), zero-copy mmaps live X11 `Xvfb_screen0`, and injects wire-level X11 `XTEST` mouse/keyboard events.
  - `scripts/build_virgl.ps1` → `libaegis_virgl.so` — Cross-compiled official upstream `virglrenderer 1.3.0` (`libepoxy` Android EGL/GLES + in-process thread-mode `venus-protocol 1.1.3` Vulkan + `virgl_test_server`, `PR_SET_DUMPABLE=0`, 16KB aligned for `arm64-v8a` & `x86_64`) providing brand-agnostic Track 2 hardware OpenGL 4.3 / Vulkan 3D acceleration over `/run/aegis/host/virgl.sock`.
  - `aegis_ipc_jni.c`, `aegis_display_jni.c`, `aegis_audio_jni.c` → `libaegis_ipc.so` — Filesystem-path `AF_UNIX` + `SO_PEERCRED` sockets, `ASurfaceControl` + triple-buffered `AHardwareBuffer` swapchain presenter client, and low-latency `AAudio` MMAP audio bridge (`pulse.sock` + 256-bit Keystore-derived token).
- `android/` — Jetpack Compose + Material 3 Android App (`minSdk 33`, `targetSdk 35`, `compileSdk 36`):
  - Android Keystore 256-bit mutual auth (`KeystoreTokenManager`) and unprivileged `DnsResolver.rawQuery()` local DNS backend (`AegisDnsServer`).
  - 4-tab workstation UI (`Instances`, `Desktop`, `Terminal`, `Diagnostics`): single-layer OverlayFS Checkpoint / 1s Rollback / Cold Commit, per-instance GPU Track selector (`Auto` / Track 1 Adreno Turnip+Zink / Track 2 VirGL+Venus / Track 3 CPU), read-only External GPU Driver Overlay Slot (`/run/aegis/drivers`, zero distro pollution), SAF File Exchange (`~/Exchange`), live zero-copy X11 Desktop + one-click `3D GPU Gears`, `AAudio` bridge, and USB-C DP Alt Mode `Presentation` external monitor switcher.
- `scripts/probe_device.sh` — 100% read-only kernel/cgroup/SELinux/GPU probe safe for physical daily-driver devices.
- `tests/redteam_avd.ps1` — Automated destructive Red-Team suite for the 3-tier AVD lab (`aegis_a13_api33`, `aegis_a15_api35`, `aegis_a16_ps16k`).

## Building (M1 + M2a + M2b)

```powershell
# Reproducible one-command build (Rust 16KB arm64-v8a + x86_64 + static Bionic helpers + C++20 presenter + zero-libc SysV SHM + upstream virglrenderer + Android APK + 16KB ELF / DT_NEEDED checks)
.\scripts\build_m1.ps1 -Verify16KB
```

## Running the Destructive Red-Team Suite (AVD Lab Only)

```powershell
# Never run on a daily-driver physical phone; run against the 3-tier rootable AVD matrix:
.\tests\redteam_avd.ps1 -Serial emulator-5554 -TierLabel "M2a-L1-Android13-GKI5.15" -IncludeRebootTest
```
