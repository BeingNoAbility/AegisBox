# Custom Rootfs & Runtime Compatibility Guide

This guide documents how AegisBox v1.4.0 runs Linux desktop applications, GPU-accelerated workloads, and custom imported rootfs tarballs (Fedora, Void, Gentoo, NixOS, etc.) alongside the five first-party distributions (Alpine 3.21, Ubuntu 24.04 LTS, Debian 12 Bookworm, Debian 13 Trixie, and Arch Linux) on stock OEM Android kernels without mutating your root filesystem.

## 1. Design Principle: Uniform Runtime vs. Zero Rootfs Mutation

- **Uniform process-level compatibility**: `aegisd` injects runtime compatibility environment variables identically across **every** Linux host (`!is_oci`, official and custom rootfs alike) strictly in process memory. Desktop and toolkit compatibility variables stay scoped to unprivileged **Lane A** (`UID 8000 + id`, `8001..=8999`), never modify guest configuration files (such as `/etc/chromium.d/` or `.desktop` launchers), and never leak into **Lane B** (`aegis-sudo`, `UID 0`) or **OCI containers** (`is_oci`).
- **No silent package-manager mutation**: Package-manager workflows (one-click desktop installation, mirror switching, automatic Dropbear SSH install) stay scoped to first-party package managers (`apk`, `apt`, `pacman`). Custom rootfs images are never silently modified after the one-time tarball import bootstrap.

| Layer | Applies To | Mutates Rootfs? |
| :--- | :--- | :--- |
| Process env (`aegisd` Lane A) | All Linux hosts (`!is_oci`, official & custom) | **No** (process memory only; never leaked to Lane B or OCI) |
| One-time import bootstrap | Newly imported `.tar.*` hosts | Minimal baseline (`aegis` user, `~/Exchange`, `resolv.conf`, `hosts`, `machine-id`, CA bundle, `sudo` symlink) |
| One-click DE / Mirrors / Auto SSH | First-party `apk` / `apt` / `pacman` hosts | Only on explicit user action |

## 2. Host Kernel & Container Filesystem Reality

AegisBox targets stock OEM Android GKI **5.15 – 6.12+** (Android 13 – 16+, including GRF devices) and probes kernel features dynamically at runtime rather than inferring support from `Build.VERSION.SDK_INT`:

- **No `CONFIG_USER_NS` or `CONFIG_PID_NS`**: Stock OEM GKI kernels disable user and PID namespaces. Every container process runs with `PR_SET_NO_NEW_PRIVS=1`, disabling traditional SUID binaries—use AegisBox's injected non-SUID proxy `/run/aegis/bin/aegis-sudo` (symlinked at `/usr/local/bin/sudo` on import and `/usr/local/bin/su` on boot).
- **UID & 16 KB page-size awareness**: Ordinary Lane A processes run as **`UID 8000 + inst_id`** (`8001..=8999`, inside AOSP unassigned `8000..=9996`, plus supplementary `AID_INET` `3003`), avoiding Android `AID_SYSTEM` (`1000`) while passing all Android 15+ `netd` firewall chains. On Android 15/16+ 16 KB devices (`AEGIS_PAGE_SIZE=16384`), avoid legacy 4 KB-only ELF binaries or older `jemalloc` builds compiled with a fixed 4 KB page size.

| Path | Backing Store & Flags | Notes |
| :--- | :--- | :--- |
| `/` | Sparse `ext4 -b 4096` (`MS_NOATIME`, `data=ordered,barrier=1`) | Portable across 4 KB and 16 KB kernels (or single-layer OverlayFS RO base + RW delta when snapshotting) |
| `/tmp` | Persistent `ext4` rootfs (`root:root`, `01777`, **executable**) | **Not** RAM `tmpfs`, **not** `noexec`; safe for AppImage extraction. Houses `/tmp/.X11-unix` (bind-mounted `noexec`) and, under Track 2 VirGL only, a `root:root` compatibility symlink `/tmp/.virgl_test -> /run/aegis/host/virgl.sock` |
| `/dev` | `16 MiB` tmpfs (`nosuid,noexec`) | Synthetic minimal set (`null`, `zero`, `full`, `random`, `urandom`, `tty`, isolated `devpts`, `fd`/`stdin`/`stdout`/`stderr` symlinks). **No `/dev/fuse`**, **no `/dev/dri/renderD128`**. On Track 1 Adreno Turnip, whitelists `/dev/kgsl-3d0`, `/dev/dma_heap/system`, and `/dev/dma_heap/qcom,system` (when present) |
| `/dev/shm` | `512 MiB` RAM `tmpfs` (`mode=1777`, `nosuid,nodev`) | POSIX shared memory (`shm_open`); SysV SHM uses `libaegis-sysvshm.so` when `CONFIG_SYSVIPC=n` |
| `/run` | `128 MiB` RAM `tmpfs` (`mode=755`, `nosuid,nodev`) | Houses `0700` `/run/user/<uid>` sockets, RO `/run/aegis/bin`, `noexec` `/run/aegis/host/` (`sudo.sock`, `pulse.sock`, `dmabuf.sock`, `virgl.sock`, optional `oci-ctl.sock`), and when a matching Linux GPU driver is active, RO `/run/aegis/drivers` + synthesized `/run/aegis/drivers_icd.json` |
| `/proc`, `/sys` | Independent `procfs` (`hidepid=2,gid=65533,nosuid,nodev,noexec`), RO masked `sysfs` | Hardened against host process inspection; `/proc` and `/sys` carry 0 write permission under Landlock L2/L3 |
| `~/Exchange` | `/home/aegis/Exchange` on container `ext4` (`aegis:aegis`) | Dedicated host↔guest file transfer folder used by SAF Send/Export and Android Share Sheet (containers never bind-mount `/sdcard`) |

## 3. Auto-Injected Environment Variables (Lane A & Lane B)

All variables below are injected in process memory by `aegisd` (`runtime/aegisd/src/container/exec.rs` and `runtime/aegis-proto/src/desktop_env.rs`). Lane A desktop and compatibility variables never leak into Lane B (`aegis-sudo`, `UID 0`) or OCI containers (`is_oci`).

### 3.1 Base Identity & Execution Context

| Variable | Lane A (`UID 8000 + id`) | Lane B (`UID 0`) | Notes |
| :--- | :--- | :--- | :--- |
| `PATH` | `/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/run/aegis/bin` | Same | Protected from client override in Lane B |
| `HOME` | `/home/aegis` | `/root` | Protected from client override in Lane B |
| `USER` | `aegis` | `root` | Protected from client override in Lane B |
| `AEGIS_LANE` | `A` | `B` | Protected from client override in Lane B |
| `AEGIS_UID` | `8000 + id` (`8001..=8999`) | `0` | Protected from client override in Lane B |

### 3.2 Session, Locale, Timezone, Display, Audio, Sockets & Networking

| Variable | Value / Condition | Scope | Purpose |
| :--- | :--- | :--- | :--- |
| `TZ` | Resolved host timezone (when matched in guest rootfs) | All containers (unless OCI image sets `TZ`) | Aligns container wall clock with Android host timezone |
| `LANG` | `C.UTF-8` (default) or `zh_CN.UTF-8` | `!is_oci` (Lane A & B) | Managed host-wide across terminals, `exec`, desktops, `dropbear` SSH, and `aegis-sudo`. **Never sets `LC_ALL`**, so `LANG=C <cmd>` / `LC_ALL=C <cmd>` always works. Excluded from OCI |
| `LANGUAGE` | `zh_CN:zh` (when `zh_CN.UTF-8` is active) | `!is_oci` (Lane A & B) | Paired with `LANG=zh_CN.UTF-8` for GNU `gettext`/GTK/Qt fallback chains |
| `MUSL_LOCPATH` | `/usr/share/i18n/locales/musl` (musl hosts when dir exists) | `!is_oci` (Lane A & B) | Injected strictly by `aegisd` (never accepted from unprivileged `sudo.sock` clients) |
| `DISPLAY` | `:0` | `!is_oci` (Lane A & B) | Targets AegisBox headless `Xlorie` X11 display server |
| `AEGIS_AUDIO_SOCK` | `/run/aegis/host/pulse.sock` | `!is_oci` (Lane A & B) | Host audio bridge socket path inside `/run/aegis/host/` |
| `AEGIS_DMABUF_SOCK` | `/run/aegis/host/dmabuf.sock` | `!is_oci` (Lane A & B) | Presenter DMA-BUF/SHM frame submission socket path |
| `MOZ_DISABLE_VAAPI` | `1` | `!is_oci` (Lane A & B) | Disables missing `/dev/dri` VA-API probing in Firefox/Gecko |
| `XDG_RUNTIME_DIR` | `/run/user/<uid>` | Lane A (`!is_oci && !lane_b`) | `0700` RAM tmpfs for path-based sockets (L3 Landlock safe) |
| `DBUS_SESSION_BUS_ADDRESS` | `unix:path=/run/user/<uid>/bus` | Lane A (`!is_oci && !lane_b`) | Path-based session D-Bus shared between Desktop and Terminal |
| `PULSE_SERVER`, `PULSE_CLIENTCONFIG` | `unix:/run/user/<uid>/pulse/native` / `/run/user/<uid>/pulse/client.conf` | Lane A (`!is_oci && !lane_b`) | Headless PulseAudio socket and client config bridged to Android AAudio |
| `XDG_SESSION_TYPE`, `GDK_BACKEND` | `x11` | Lane A (`!is_oci && !lane_b`) | Forces X11 backend on GTK2/3/4 and session-aware toolkits |
| `QT_QPA_PLATFORM`, `CLUTTER_BACKEND` | `xcb` / `x11` | Lane A (`!is_oci && !lane_b`) | Forces X11 backend on Qt5/6 and Clutter apps |
| `MOZ_ENABLE_WAYLAND` | `0` | Lane A (`!is_oci && !lane_b`) | Keeps Firefox on X11 instead of probing Wayland |
| `SDL_VIDEODRIVER`, `SDL_VIDEO_DRIVER` | `x11` | Lane A (`!is_oci && !lane_b`) | Directs SDL2 and SDL3 apps to X11 |
| `ELECTRON_OZONE_PLATFORM_HINT` | `x11` | Lane A (`!is_oci && !lane_b`) | Directs Electron Ozone builds to X11 instead of Wayland |
| `LD_PRELOAD` | `/run/aegis/bin/libaegis-sysvshm.so` | Lane A (`!has_sysvipc`, shim present, `LD_PRELOAD` unset) | Zero-`libc` SysV SHM shim when the kernel lacks `CONFIG_SYSVIPC` |
| `AEGIS_SYSVSHM_SHIM` | `/run/aegis/bin/libaegis-sysvshm.so` | All containers (`!has_sysvipc`) | Advertises shim path for session scripts |
| `AEGIS_AUDIO_TOKEN` | Per-session auth token (when configured) | Lane A (`!is_oci && !lane_b`) | Consumed by `aegis-init --audio-bridge` and immediately `unset` by Desktop and Dropbear SSH launchers before launching apps |
| `AEGIS_OCI_CTL_SOCK`, `AEGIS_OCI_CTL_TOKEN` | `/run/aegis/host/oci-ctl.sock` + token | `!is_oci` (only when opt-in `aegis-oci` CLI is enabled) | Credentials for the opt-in guest `aegis-oci` CLI bridge |
| `AEGIS_PAGE_SIZE` | `4096` or `16384` | All containers | Exposes live host kernel page size |
| `AEGIS_NET_MODE` | `transparent` or `host_shared` | All containers | Reflects active host network mode |
| `HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`, `NO_PROXY` (+ lowercase) | Upstream proxy URL (`NO_PROXY=localhost,127.0.0.1,127.0.53.1,127.0.53.2,::1`) | Conditional | Default **Transparent** mode routes TCP/UDP/IPv6 via `AnyIP-lo + TPROXY + App-Minted Socket FD Broker` and injects proxy vars **only** when Android configures a non-VPN Wi-Fi HTTP proxy. Opt-in **HostShared** mode (or kernels lacking `has_netns_tproxy`) uses `127.0.53.1:<port>` (`VpnProxyBridge`) |

#### Zero-Warning Safe Probing (Container System Language)

- **glibc hosts (Ubuntu, Debian, Arch, custom glibc rootfs)**: Before injecting `LANG=zh_CN.UTF-8`, `aegisd` inspects `/usr/lib/locale/{zh_CN.utf8,zh_CN.UTF-8}/LC_CTYPE` and the bounded string table of `/usr/lib/locale/locale-archive`. If `zh_CN.UTF-8` is not yet generated, `aegisd` safely falls back to `C.UTF-8`—avoiding `perl`/`apt`/`bash` locale warnings and ASCII fallback—and automatically re-probes on subsequent spawns once generated.
- **musl hosts (Alpine)**: `musl` handles UTF-8 natively without glibc locale errors, so `aegisd` passes `LANG=zh_CN.UTF-8` + `LANGUAGE=zh_CN:zh` directly for GTK/Qt/`gettext` `.mo` catalogs. Alpine installs targeted desktop `-lang` subpackages rather than the global `lang` meta-package to avoid pulling dozens of unused languages.
- **Custom rootfs hosts**: AegisBox never invokes an unknown package manager; once you generate `zh_CN.UTF-8` inside your rootfs (for example via `locale-gen`), AegisBox detects and activates it automatically on the next terminal or desktop session.

### 3.3 Desktop Runtime Compatibility (Lane A Only)

All six compatibility variables below are appended via `push_env_if_absent` (exact key match before `=`), so caller-supplied overrides—including empty values—are preserved, and none ever leak into Lane B or OCI containers. `aegisd` intentionally **never** emits `WEBKIT_*` variables.

| Variable | Value | Injection Condition | Purpose |
| :--- | :--- | :--- | :--- |
| `GVFS_DISABLE_FUSE` | `1` | `!is_oci && !lane_b` | Prevents GTK/GLib apps from probing missing `/dev/fuse` for GVfs |
| `NO_AT_BRIDGE` | `1` | `!is_oci && !lane_b` | Suppresses AT-SPI accessibility bus warnings and startup stalls |
| `APPIMAGE_EXTRACT_AND_RUN` | `1` | `!is_oci && !lane_b` | Runs AppImages transparently via executable `ext4` `/tmp` without `/dev/fuse` |
| `MOZ_USE_XINPUT2` | `1` | `!is_oci && !lane_b` | Enables XInput2 native touch, pinch, and smooth scrolling in Firefox/Gecko |
| `ELECTRON_DISABLE_SANDBOX` | `1` | `!is_oci && !lane_b && (!has_user_ns \|\| !has_pid_ns)` | Lets Electron apps launch on stock GKI lacking `USER_NS`/`PID_NS` |
| `QTWEBENGINE_DISABLE_SANDBOX` | `1` | `!is_oci && !lane_b && (!has_user_ns \|\| !has_pid_ns)` | Lets QtWebEngine apps launch on stock GKI lacking `USER_NS`/`PID_NS` |

> [!IMPORTANT]
> **Presence-Only Trap (`HasVar` / `qEnvironmentVariableIsSet`)**: Both Electron (`env->HasVar("ELECTRON_DISABLE_SANDBOX")`) and QtWebEngine (`qEnvironmentVariableIsSet("QTWEBENGINE_DISABLE_SANDBOX")`) check whether the variable is **defined**, not whether its value equals `1`. Setting `ELECTRON_DISABLE_SANDBOX=0` or `QTWEBENGINE_DISABLE_SANDBOX=0` **still disables the sandbox**. To clear it, explicitly `unset` it (for example in `~/.bashrc` or `~/.xinitrc`):
> ```bash
> unset ELECTRON_DISABLE_SANDBOX QTWEBENGINE_DISABLE_SANDBOX
> ```

Verify Lane A vs. Lane B scoping at any time with `env | grep -E 'ELECTRON|QTWEBENGINE|GVFS|NO_AT_BRIDGE|APPIMAGE|MOZ_USE_XINPUT2'` vs. `sudo env`.

> [!WARNING]
> **In-Container Security Boundary**: Disabling Electron or QtWebEngine's inner renderer sandbox **never** weakens AegisBox's host Android isolation (private Mount NS, `pivot_root`, `UID 8000 + id`, zero capabilities, `PR_SET_NO_NEW_PRIVS`, Seccomp-BPF, Landlock L2/L3, no `/sdcard`). However, a compromised renderer inside the container can access everything reachable by that Lane A user: `/home/aegis`, `~/Exchange`, `$DISPLAY`, `$AEGIS_AUDIO_TOKEN` (in shells where it is retained; desktop and SSH session launchers unset it before starting apps), and—if the opt-in `aegis-oci` CLI bridge is enabled on that host—`$AEGIS_OCI_CTL_TOKEN`. **Do not run untrusted web or chat Electron apps on hosts with `aegis-oci` enabled.**

### 3.4 GPU Track Variables

`aegisd` injects the exact environment set matching the container's active GPU track (`append_gpu_env` in `exec.rs`):

| Active Track | Auto-Injected Variables |
| :--- | :--- |
| **Track 1 — Adreno Turnip** | `AEGIS_GPU_TRACK=track1_adreno`, `AEGIS_VULKAN_COMPUTE=1`, `MESA_LOADER_DRIVER_OVERRIDE=zink`, `GALLIUM_DRIVER=zink`, `TU_DEBUG=noconform`, plus `VK_DRIVER_FILES` & `VK_ICD_FILENAMES` (pointing to `/run/aegis/drivers/<name>.json` or synthesized `/run/aegis/drivers_icd.json` when a matching driver overlay is mounted), plus `LIBGL_DRIVERS_PATH=/run/aegis/drivers` when the overlay includes a `*_dri.so` library |
| **Track 2 — VirGL** | `AEGIS_GPU_TRACK=track2_virgl`, `LIBGL_ALWAYS_SOFTWARE=1`, `GALLIUM_DRIVER=virpipe`, `VTEST_SOCKET_NAME=/run/aegis/host/virgl.sock`, `MESA_GL_VERSION_OVERRIDE=3.3`, `MESA_GLSL_VERSION_OVERRIDE=330`, plus `VK_DRIVER_FILES` & `VK_ICD_FILENAMES` if an explicit compatible Vulkan ICD overlay is configured |
| **Track 3 — Software** | `AEGIS_GPU_TRACK=track3_software`, `LIBGL_ALWAYS_SOFTWARE=1`, `GALLIUM_DRIVER=llvmpipe` |

## 4. GPU Acceleration & Driver Compatibility (Track 1 Turnip vs. Track 2 VirGL vs. Track 3 Software)

### 4.1 Automatic Track Selection

- **`Auto` (default for Linux hosts)**: Selects **Track 1 (Adreno Turnip)** automatically on Snapdragon/Adreno devices (`/dev/kgsl-3d0` present) when a valid Linux Vulkan driver overlay is installed (either the official dual-libc Turnip runtime with both `glibc` and `musl` variants verified, or a custom SAF driver matching the guest's libc). Otherwise falls through to **Track 2 (VirGL)** whenever the bundled `virgl_test_server` (`libaegis_virgl.so`) is available, and finally **Track 3 (Software / `llvmpipe`)** if neither is available.
- **Explicit per-host overrides**: Selecting **Adreno Turnip** explicitly enables `/dev/kgsl-3d0` + DMA-Heap passthrough even without a host driver overlay (for power users installing a custom in-guest KGSL Turnip driver), falling back to VirGL/Software on non-KGSL devices. Selecting **VirGL** or **Software** locks the host to Track 2 or Track 3 respectively.
- **OCI containers**: Always run on **Track 3 Software** (never mount `/dev/kgsl-3d0` or VirGL).

### 4.2 Track 1: Adreno Turnip KGSL (Official Dual-Libc Runtime & Custom Driver Slot)

- **Official one-tap dual-libc runtime**: Install from **Settings → Graphics & External Drivers → Adreno Turnip Acceleration** (~7 MB on `aarch64`). The bundle ships upstream **Mesa `26.3.3`** Turnip KGSL binaries for both **`glibc`** (`glibc/libvulkan_freedreno.so`) and **`musl`** (`musl/libvulkan_freedreno.so`), delivering native **Vulkan 1.4** and **OpenGL 4.6 via Zink** with X11 DRI3/DMA-BUF WSI support over KGSL (zero `libdrm.so.2` dependency). Downloads are restricted to allowlisted GitHub HTTPS hosts, verified by archive + per-variant SHA-256 and ELF64 ABI checks, and committed via atomic directory rename (`SIGBUS`-safe while running containers have the previous `.so` mapped).
- **Automatic ELF64 ABI selection**: On container boot, `aegisd` detects the guest rootfs libc in `< 0.1 ms` using `lstat` (checking `musl` first so Alpine hosts with `gcompat` still resolve to `musl`), bind-mounts only the matching ABI directory read-only at `/run/aegis/drivers`, and writes `/run/aegis/drivers_icd.json` whenever the directory does not supply a validated Khronos ICD JSON pointing to `/run/aegis/drivers/<leaf>` or `./<leaf>`. Unknown guest libcs fail closed so a wrong-libc `.so` is never mounted.
- **Guest loader requirement**: Track 1 requires the guest distro's Vulkan loader (`libvulkan.so.1`) and Mesa GLX/Zink packages—included automatically in AegisBox's one-click desktop profiles, and easy to install manually on minimal or custom rootfs hosts:
  ```bash
  sudo apt install -y libvulkan1 libgl1-mesa-dri libglx-mesa0 libegl-mesa0   # Debian / Ubuntu
  sudo apk add --no-cache vulkan-loader mesa-dri-gallium mesa-gl mesa-egl    # Alpine Linux
  sudo pacman -S --noconfirm vulkan-icd-loader mesa                          # Arch Linux
  sudo dnf install -y vulkan-loader mesa-dri-drivers mesa-libGL mesa-libEGL  # Fedora
  ```
- **Custom read-only driver slot (SAF import)**: Supports importing custom `.so` files or `.zip` archives (flat layout or dual-libc `glibc/` + `musl/` subdirs) into **Settings → Graphics & External Drivers**. Every `.so` is checked at both SAF import time and container boot time:
  - **Accepted**: Little-endian **ELF64 `ET_DYN`** shared libraries matching the device architecture (`aarch64` on ARM64 phones, `x86_64` on emulators) whose `DT_NEEDED` entries link Linux `glibc` (`libc.so.6`) or `musl` (`ld-musl-*` / `libc.musl-*`).
  - **Hard-rejected**: **Android Bionic** drivers (such as AdrenoTools `.adpkg` / Winlator packages linking `libc.so`, `liblog.so`, `libandroid.so`, or `libnativewindow.so`) and wrong-architecture binaries.
  - Host-hardcoded ICD JSON paths (e.g., `/usr/lib/aarch64-linux-gnu/...`) are safely bypassed in favor of AegisBox's synthesized `/run/aegis/drivers_icd.json`.

### 4.3 Track 2: Brand-Agnostic VirGL (`OpenGL 3.3 / GLSL 330` & `OpenGL ES 3.2`)

Track 2 runs upstream `virgl_test_server` (`--use-egl-surfaceless --use-gles`) inside the privileged `helpers_<id>` cgroup and exposes `/run/aegis/host/virgl.sock` to the container, giving brand-agnostic hardware acceleration (**OpenGL 3.3 / GLSL 330** and **OpenGL ES 3.2**) across Snapdragon/Adreno (without Turnip), Mali/Immortalis, Xclipse, PowerVR, and x86_64 AVDs.

- **Automatic `/tmp/.virgl_test` compatibility symlink**: Older guest Mesa releases—such as **Debian 12 Bookworm (`Mesa 22.3.6`)**—ignore `VTEST_SOCKET_NAME` and connect strictly to `/tmp/.virgl_test`. Whenever Track 2 VirGL is active, `aegisd` automatically creates a `root:root` symlink `/tmp/.virgl_test -> /run/aegis/host/virgl.sock` inside sticky `root:root` `/tmp` (safe under `fs.protected_symlinks=1`) and removes it cleanly whenever switching to Track 1 Turnip or Track 3 Software.
- **Chromium (`--no-sandbox`)**: Runs cleanly with full GPU rasterization across all five official distros (Alpine 3.21, Ubuntu 24.04, Debian 12, Debian 13, Arch Linux), delivering **91–95 FPS** under VirGL.
- **Blender 3.x vs. Blender 4.x**: **Blender 3.x** runs cleanly on VirGL's OpenGL 3.3 profile. **Blender 4.x** requires shader storage buffer object (SSBO) limits (`>= 12`) that exceed host GLES/VirGL limits—use **Track 1 Turnip** on Snapdragon/Adreno devices or switch the host to **Track 3 Software (`llvmpipe`)** on non-Adreno devices.
- **Single-process `Qt5WebEngine` apps (e.g., `Falkon`)**: Upstream guest Mesa `virgl_vtest` has a known multi-thread socket limitation that affects single-process `Qt5WebEngine` applications under Track 2 VirGL. On Snapdragon/Adreno devices, use **Track 1 Turnip**; otherwise use standalone **Firefox** or **Chromium (`--no-sandbox`)**, or disable WebEngine GPU compositing per app under VirGL:
  ```bash
  QTWEBENGINE_CHROMIUM_FLAGS="--disable-gpu" falkon
  ```

### 4.4 Track 3: Software (`llvmpipe`)

Always available via explicit per-host GPU selection (`AEGIS_GPU_TRACK=track3_software`, `LIBGL_ALWAYS_SOFTWARE=1`, `GALLIUM_DRIVER=llvmpipe`). Use Track 3 for diagnosing graphics issues or running desktop OpenGL applications (such as Blender 4.x) on non-Adreno devices whose GL feature requirements exceed VirGL's GL 3.3 / GLES ceiling.

### 4.5 Adreno OpenCL GPU Compute (`Rusticl`)

On Snapdragon/Adreno hosts running Track 1 Turnip, install your distro's `mesa-opencl-icd` package and run OpenCL workloads with `RUSTICL_ENABLE=zink` (Gallium `freedreno` does not support Android KGSL; Zink routes Rusticl OpenCL cleanly over Turnip Vulkan):

```bash
RUSTICL_ENABLE=zink clinfo
```

## 5. Display Scaling, Custom Guest DPI & Desktop Sessions

AegisBox runs a standalone headless `Xlorie` (`:0`) X11 server in the privileged `helpers_<id>` domain (feeding `aegis-presenter` and the App's triple-buffered `AHardwareBuffer` swapchain at native `60/120 Hz`), with zero Display Managers (`lightdm`/`sddm`/`gdm`) and zero screen lockers (container user `aegis` is passwordless).

### 5.1 Built-In Desktop Presets (First-Party Distros)

First-party `apk`, `apt`, and `pacman` hosts support one-click installation and switching between three desktop presets:

| Preset | Approx. Download / RAM | D-Bus | Notes |
| :--- | :--- | :--- | :--- |
| **`Openbox`** (default) | ~60 MB / ~50 MB | Not required | Ultra-lightweight WM + terminal (`>= 160 MB` guest free, `10k` inodes) |
| **`XFCE`** | ~400 MB / ~300 MB | Path-based `/run/user/<uid>/bus` | Full desktop with `xfwm4` compositing disabled on first launch (prevents black screens across Turnip/VirGL/CPU) and screen lockers hidden (`>= 800 MB` guest free, `45k` inodes) |
| **`LXQt`** | ~350 MB / ~200 MB | Path-based `/run/user/<uid>/bus` | Qt desktop on Openbox with auto-detected icon theme and quicklaunch panel (`>= 600 MB` guest free, `45k` inodes) |

### 5.2 Custom Sessions (`~/.xinitrc` & Raw X11 `:0`)

Custom rootfs tarballs and custom window managers (`i3`, `fluxbox`, `awesome`, etc.) integrate directly with `Xlorie :0` without requiring `apk`, `apt`, or `pacman`:

1. **`~/.xinitrc` session**: Create a non-empty `/home/aegis/.xinitrc` and select **`~/.xinitrc`** in the Desktop session picker. AegisBox prepares `Xlorie :0`, optional path-based `dbus-daemon`, and optional PulseAudio inside an isolated `setsid()` PGID, then runs `~/.xinitrc` directly (if executable with a `#!` shebang) or via `sh ~/.xinitrc`:
   ```sh
   #!/bin/sh
   # Example ~/.xinitrc for a custom Fedora / Void / Gentoo rootfs
   [ -f "$HOME/.Xresources" ] && xrdb -merge "$HOME/.Xresources"
   exec i3
   ```
2. **Raw X11 (`:0`) session**: Starts only the `Xlorie :0` canvas (plus PulseAudio/D-Bus if installed) so you can launch any window manager or GUI app directly from Terminal with `DISPLAY=:0`.

### 5.3 Aspect Modes, Scaled Display Presets & 100% Native Custom DPI Preservation

In **Settings → Desktop Display** (or the Desktop control panel), resolution and scaling are configured orthogonally:

- **Aspect Mode**: **`Auto Fit`** (default, exact viewport aspect ratio with zero black bars up to 4K `3840×2560` / 8.3M pixel budget), **`720p (16:9)`** (`1280×720`), or **`1080p (16:9)`** (`1920×1080`), paired with **Canvas Orientation** (`Landscape`, `Portrait`, or `Match Window`). External USB-C DP monitors always render native 1:1 (`Match Window` + `Auto Fit` + `100%`).
- **Scaled Display Presets (`125%` default, `150%`, `200%` in `Auto Fit`)**: Automatically divide the logical `Xlorie` framebuffer resolution by the chosen scale factor (`1.25x` / `1.50x` / `2.00x`) and hot-resize via RandR with a uniform `96 DPI` / `24 px` cursor baseline. Every panel, widget, font, icon, titlebar, and cursor scales uniformly with zero font-vs-panel mismatch and lower swapchain VRAM usage—no manual Linux DPI tweaks required.
- **100% Native Display Resolution (`100%`) Preserves Custom Guest DPI**: Renders sharpest 1:1 physical pixels while keeping your custom Linux DPI settings intact:
  - For built-in desktop presets (`Openbox`, `XFCE`, `LXQt`), the session launcher merges `~/.Xresources` first and only seeds the `96 DPI` / `24 px` baseline when `Xft.dpi`, `Xcursor.size`, or XFCE `xfconf` `/Xft/DPI` and `/Gtk/CursorThemeSize` are **not already set**. Live runtime reconfigurations at the `96 DPI` / `24 px` baseline likewise never overwrite existing custom guest DPI or cursor values.
  - Customize guest DPI freely via `~/.Xresources` (`Xft.dpi: 144`), XFCE Settings (`Appearance → Fonts → Custom DPI` / `xfconf-query -c xsettings -p /Xft/DPI -s 144`), or toolkit env vars (`GDK_SCALE`, `QT_SCALE_FACTOR`). For `~/.xinitrc` sessions, merge `~/.Xresources` inside `~/.xinitrc` (as shown above) so your custom `Xft.dpi` runs after the session prelude.

## 6. Explicit Opt-In Application Recipes (Intentionally Not Auto-Injected)

### 6.1 Web Browsers: Prefer Firefox; Manual Chromium Opt-In

- **Firefox (recommended)**: Gracefully degrades when `CONFIG_USER_NS` is unavailable while keeping its internal Seccomp-BPF content sandbox active, and works out of the box with AegisBox's X11 env (`MOZ_ENABLE_WAYLAND=0`, `MOZ_DISABLE_VAAPI=1`, `MOZ_USE_XINPUT2=1`).
- **Chromium / Chrome / Brave**: AegisBox never patches `/etc/chromium.d/` or `.desktop` launchers. To run Chromium on a stock GKI kernel lacking `USER_NS`, opt in explicitly per command or via `~/.config/chromium-flags.conf`:
  ```bash
  chromium --no-sandbox
  # or persist per user without modifying system packages:
  mkdir -p ~/.config && printf '%s\n' '--no-sandbox' >> ~/.config/chromium-flags.conf
  ```
  Running Chromium with `--no-sandbox` carries the same in-container renderer boundary warning as Electron in Section 3.3.

### 6.2 Ubuntu 24.04 Snap Transitional Packages (`firefox` / `chromium-browser`)

In Ubuntu 24.04, the stock `firefox` and `chromium-browser` APT packages are Snap transitional stubs, and `snapd` cannot run on stock Android kernels without `systemd`, `CONFIG_USER_NS`, and `/dev/fuse`.

- **Why Ubuntu's stock APT repositories stay pure**: AegisBox never pre-installs third-party PPAs or Mozilla repo GPG keys and never writes an `/etc/apt/preferences.d/` `nosnap` pin—keeping `apt update` fast and reliable with domestic mirrors.
- **Zero-setup native alternatives**: **Debian 13 (`firefox-esr`)**, **Debian 12 (`firefox-esr`)**, **Arch Linux (`firefox`)**, and **Alpine Linux (`firefox`)** ship native non-Snap browser packages directly in their official mirrors.

To install native Firefox on Ubuntu 24.04 (`arm64` & `amd64`), opt in explicitly to the **Mozilla Official `.deb` APT Repository** (`deb822` + `Pin-Priority: 1001/-1`):

```bash
# 1. Ensure HTTPS tools exist and import Mozilla's official signing key
sudo apt update && sudo apt install -y ca-certificates wget
sudo install -d -m 0755 /etc/apt/keyrings
wget -qO- https://packages.mozilla.org/apt/repo-signing-key.gpg \
  | sudo tee /etc/apt/keyrings/packages.mozilla.org.asc > /dev/null

# 2. Add Mozilla's APT repository in deb822 format (supports arm64 & amd64)
sudo tee /etc/apt/sources.list.d/mozilla.sources > /dev/null <<'EOF'
Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main
Signed-By: /etc/apt/keyrings/packages.mozilla.org.asc
EOF

# 3. Prioritize Mozilla's .deb builds (1001) and block Ubuntu's Snap stub (-1)
sudo tee /etc/apt/preferences.d/mozilla > /dev/null <<'EOF'
Package: *
Pin: origin packages.mozilla.org
Pin-Priority: 1001

Package: firefox*
Pin: release o=Ubuntu
Pin-Priority: -1
EOF

# 4. Update package lists and install native Firefox
sudo apt update && sudo apt install firefox
```

### 6.3 WebKitGTK & Tauri Versioned Recipes

AegisBox intentionally does **not** globally inject `WEBKIT_DISABLE_DMABUF_RENDERER=1` or `WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1`:
- **WebKit Bugzilla `#324730`**: On WebKitGTK **2.48 – 2.52** (Arch Linux, Debian 13, Alpine 3.21), setting `WEBKIT_DISABLE_DMABUF_RENDERER=1` causes `AcceleratedBackingStore::create()` to return `nullptr` and immediately `SIGSEGV`.
- **Browser / Email exposure**: Globally setting `WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1` silently strips sandboxing from Epiphany (GNOME Web) and Evolution's HTML mail renderer.

Apply targeted per-app overrides instead:

```bash
# WebKitGTK 2.44+ (Arch, Debian 13, Ubuntu 24.04, Alpine 3.21): force SHM rendering safely
WEBKIT_DMABUF_RENDERER_FORCE_SHM=1 <app>

# WebKitGTK <= 2.42 (Debian 12 Bookworm): disable DMA-BUF renderer
WEBKIT_DISABLE_DMABUF_RENDERER=1 <app>

# Tauri / WebKitGTK apps failing bubblewrap (bwrap) sandbox init on stock GKI (per-app opt-in only)
WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1 <app>
```

### 6.4 GTK4 Accessibility & Incompatible Packaging Systems

- **GTK4 accessibility warnings**: Optionally set `GTK_A11Y=none` per app or in `~/.bashrc` to silence GTK4 accessibility log noise.
- **Flatpak & Snap**: Structurally incompatible with zero-kernel-invasion stock Android because both depend on `systemd`, `CONFIG_USER_NS`, and `/dev/fuse`. Use native distro packages, static binaries, AppImages, or AegisBox OCI containers instead.

### 6.5 AppImage Operational Notes

Because `/tmp` resides on the container's executable `ext4` rootfs (`MS_NOATIME`) rather than RAM `tmpfs`, `APPIMAGE_EXTRACT_AND_RUN=1` works out of the box without consuming phone RAM. Keep two storage details in mind:

- **Temporary extraction footprint**: AppImage `type2-runtime` unpacks `2–3x` the archive size into `$TMPDIR/appimage_extracted_<md5>` (default `/tmp/appimage_extracted_*`). If a container is forcibly stopped (`SIGKILL` / `cgroup.kill`), those temporary directories remain on disk.
- **Reclaiming space & fast startup**: Periodically inspect and clear stale extractions, then run AegisBox's **Reclaim Free Space** (`fstrim`) action on the host—or unpack large frequently used AppImages once:
  ```bash
  # Inspect and clean orphaned temporary extractions
  du -sh /tmp/appimage_extracted_* 2>/dev/null
  rm -rf /tmp/appimage_extracted_*

  # Or extract a frequently used AppImage once into your home directory
  ./MyApp-aarch64.AppImage --appimage-extract
  ./squashfs-root/AppRun
  ```

## 7. Custom Rootfs Preparation, File Exchange & Guest Services

### 7.1 Packing & Importing `.tar.*` Archives

- **Formats & ABI**: Auto-detected by magic bytes—`.tar`, `.tar.gz`/`.tgz`, `.tar.xz`/`.txz`, and `.tar.zst`/`.tzst` (single top-level `root.aarch64/` or `root.x86_64/` Arch bootstrap prefixes are stripped automatically). Match your device ABI (`aarch64` on ARM64 phones, `x86_64` on emulators) and ensure `/bin/sh` exists. Device nodes are skipped and tar-slip (`..`), symlink escapes, and hardlinks to symlinks are rejected during hardened `pivot_root` extraction (up to 500,000 entries / 64 GiB unpacked safety cap while enforcing the host `/data` free-space reserve).
- **Packing from an existing Linux rootfs or container export**:
  ```bash
  tar --numeric-owner --exclude='./dev/*' --exclude='./proc/*' --exclude='./sys/*' \
      --exclude='./tmp/*' --exclude='./run/*' -C /path/to/rootfs -cpf - . | zstd -T0 -o custom-aarch64.tar.zst
  ```
- **One-time import bootstrap**: On import, AegisBox automatically creates `/home/aegis` and `~/Exchange`, appends user `aegis` (`UID 8000 + id`, `GID 8000 + id`, supplementary `aid_inet` `3003`) to `/etc/passwd`, `/etc/shadow`, and `/etc/group` if absent, writes `/etc/resolv.conf` (`nameserver 127.0.53.1`), `/etc/hosts`, a non-zero `/etc/machine-id`, `/etc/profile.d/aegis-host.sh`, and host CA certificates, applies distro-specific container safeguards when detected (`/etc/apt/apt.conf.d/99aegisbox` + `/usr/sbin/policy-rc.d`, Alpine `community` repo, Arch `pacman.conf` `DisableSandbox`), and symlinks `/usr/local/bin/sudo` (plus `/usr/local/bin/su` on boot) to `/run/aegis/bin/aegis-sudo`.

### 7.2 File Exchange (`~/Exchange`): SAF Send/Export & Android Share Sheet

AegisBox never requests Android storage permissions and never bind-mounts `/sdcard`. All host↔guest file transfers use `/home/aegis/Exchange` (`~/Exchange`):

- **SAF Send & Export** (available from Host Details and the Desktop floating HUD): Send any Android file into `~/Exchange` via the system document picker, or export regular non-hidden files from `~/Exchange` directly to an Android destination (streamed in 64 KiB chunks as Lane A UID with strict `O_NOFOLLOW` protection and zero temporary files in `/data`).
- **Android Share Sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`)**: Share one or more files (up to **16 files** per batch) from any Android app directly into a running Linux host's `~/Exchange` directory. Only third-party `content://` URIs are accepted; filenames are sanitized (`<= 240` UTF-8 bytes, stripping control/BiDi characters and leading `.`) and disambiguated automatically.

### 7.3 Audio, Dropbear SSH & Lightweight CJK Fonts

- **Audio**: Install `pulseaudio` and your distro's ALSA PulseAudio plugin (`libasound2-plugins` on Debian/Ubuntu, `alsa-plugins-pulse` / `pulseaudio-alsa` on Alpine, `pulseaudio-alsa` on Arch, `alsa-plugins-pulseaudio` on Fedora). AegisBox's desktop session launcher automatically initializes `$XDG_RUNTIME_DIR/pulse/native` (with SHM/memfd disabled for container safety), writes a managed `~/.asoundrc` if absent, starts `aegis-init --audio-bridge`, and unsets `AEGIS_AUDIO_TOKEN` before starting apps.
- **Dropbear SSH**: Install `dropbear` (providing `dropbear` and `dropbearkey`) plus an SFTP server (`openssh-sftp-server` or `openssh`, symlinked at `/usr/libexec/sftp-server`). Once present, AegisBox's SSH panel manages unprivileged Lane A key-only Dropbear (`-w -s -e -K 30`), atomic `~/.ssh/authorized_keys` sync, and live port publishing (`UpdatePublishedPorts`, including optional LAN binding in default Transparent networking mode).
- **Lightweight CJK Fonts**:
  ```bash
  sudo apt-get install -y fonts-wqy-microhei        # Debian / Ubuntu
  sudo pacman -S --noconfirm wqy-microhei           # Arch Linux
  sudo apk add --no-cache font-wqy-zenhei           # Alpine Linux
  sudo dnf install -y google-noto-sans-cjk-fonts    # Fedora
  ```
