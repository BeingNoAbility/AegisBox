# Custom Rootfs & Runtime Compatibility Guide

This guide covers how AegisBox runs everyday Linux desktop applications across both first-party distributions and custom imported rootfs tarballs (Fedora, Void, Gentoo, NixOS, etc.) on stock OEM Android kernels without modifying your root filesystem.

## 1. Design Principle: Uniform Runtime vs. Zero Rootfs Mutation

- **Uniform process-level compatibility**: `aegisd` applies runtime compatibility environment variables identically to **every** Linux host (`!is_oci`, official and custom rootfs alike) strictly inside unprivileged **Lane A** (`UID 8000 + id`, `8001..=8999`). It never mutates guest configuration files (such as `/etc/chromium.d/` or `.desktop` launchers), never leaks desktop variables into **Lane B** (`aegis-sudo`, `UID 0`) or **OCI containers** (`is_oci`), and keeps App Settings free of low-level toolkit toggles.
- **No silent package-manager mutation**: Package-manager workflows (one-click desktop installation, mirror switching, automatic Dropbear SSH install) stay scoped to first-party distros (`apk`, `apt`, `pacman`). Custom rootfs images are never silently modified after the one-time tarball import bootstrap.

| Layer | Applies To | Mutates Rootfs? |
| :--- | :--- | :--- |
| Process env (`aegisd` Lane A) | All Linux hosts (`!is_oci`, official & custom) | **No** (process memory only; never leaked to Lane B or OCI) |
| One-time import bootstrap | Newly imported `.tar.*` hosts | Minimal baseline (`aegis` user, `resolv.conf`, `machine-id`, CA bundle, `sudo` symlink) |
| One-click DE / Mirrors / Auto SSH | First-party `apk` / `apt` / `pacman` hosts | Only on explicit user action |

## 2. Host Kernel & Container Environment Reality

AegisBox targets stock OEM Android GKI **5.15 – 6.12+** (Android 13 – 16+, including GRF devices) and probes kernel features dynamically at runtime rather than inferring support from `Build.VERSION.SDK_INT`:

- **No `CONFIG_USER_NS` or `CONFIG_PID_NS`**: Stock OEM GKI kernels disable user and PID namespaces. Every container process runs with `PR_SET_NO_NEW_PRIVS=1`, disabling traditional SUID binaries—use AegisBox's injected non-SUID proxy `/run/aegis/bin/aegis-sudo` (symlinked at `/usr/local/bin/sudo` and `/usr/local/bin/su`).
- **UID & 16 KB page-size awareness**: Ordinary Lane A processes run as **`UID 8000 + inst_id`** (`8001..=8999`, inside AOSP unassigned `8000..=9996`, plus supplementary `AID_INET` `3003`), avoiding Android `AID_SYSTEM` (`1000`) while passing all Android 15+ `netd` firewall chains. On Android 15/16+ 16 KB devices (`AEGIS_PAGE_SIZE=16384`), avoid legacy 4 KB-only ELF binaries or older `jemalloc` builds compiled with a fixed 4 KB page size.

| Path | Backing Store & Flags | Notes |
| :--- | :--- | :--- |
| `/` | Sparse `ext4 -b 4096` (`MS_NOATIME`, `data=ordered,barrier=1`) | Portable across 4 KB and 16 KB kernels |
| `/tmp` | Persistent `ext4` rootfs (`01777`, **executable**) | **Not** RAM `tmpfs`, **not** `noexec`; safe for AppImage extraction |
| `/dev` | `16 MiB` tmpfs (`nosuid,noexec`) | Synthetic minimal set (`null`, `zero`, `full`, `random`, `urandom`, `tty`, isolated `devpts`, `fd` symlinks). **No `/dev/fuse`**, **no `/dev/dri/renderD128`**. Optional Adreno `/dev/kgsl-3d0` + `/dev/dma_heap/{system,qcom,system}` on Track 1 |
| `/dev/shm` | `512 MiB` RAM `tmpfs` (`mode=1777`) | POSIX shared memory (`shm_open`); SysV SHM uses `libaegis-sysvshm.so` when `CONFIG_SYSVIPC=n` |
| `/run` | `128 MiB` RAM `tmpfs` (`mode=755`) | Houses `0700` `/run/user/<uid>` sockets and read-only `/run/aegis/bin` |
| `/proc`, `/sys` | Independent `procfs` (`hidepid=2,gid=65533,nosuid,nodev,noexec`), RO masked `sysfs` | Hardened against host process inspection; `/proc` and `/sys` carry 0 write permission under Landlock L2/L3 |

## 3. Auto-Injected Lane A Environment Variables

All session and compatibility variables below are injected in process memory by `aegisd` for Linux hosts (`!is_oci`). The five **Desktop Runtime Compatibility** variables below (and conditional `LD_PRELOAD`) use `push_env_if_absent` so explicit caller-supplied values are never overwritten, and none of the Lane A desktop or compatibility variables leak into Lane B (`aegis-sudo`, `UID 0`) or OCI containers (`is_oci`).

### Session, Locale, Display, Audio & Networking

| Variable | Value / Condition | Purpose |
| :--- | :--- | :--- |
| `LANG` | `C.UTF-8` (default) or `zh_CN.UTF-8` (`!is_oci`, host-wide) | Managed at the Linux host level (`StartInstanceParams.locale` / `UpdateInstanceLocale`) across terminals, `exec`, desktop sessions, `dropbear` SSH, and `aegis-sudo`. **Never sets `LC_ALL`**, so developers can always run `LANG=C <cmd>` or `LC_ALL=C <cmd>` for English CLI output. Strictly excluded from OCI containers (`is_oci`) |
| `LANGUAGE` | `zh_CN:zh` (`!is_oci`, when `zh_CN.UTF-8` is active) | Paired with `LANG=zh_CN.UTF-8` for GNU `gettext`/GTK/Qt fallback chains |
| `MUSL_LOCPATH` | `/usr/share/i18n/locales/musl` (`!is_oci`, musl/Alpine hosts when directory exists) | Injected strictly by `aegisd` itself (never accepted from unprivileged `sudo.sock` clients) |
| `DISPLAY` | `:0` (`!is_oci`) | Targets AegisBox headless `Xlorie` X11 display server |
| `XDG_SESSION_TYPE`, `GDK_BACKEND` | `x11` (Lane A) | Forces X11 backend on GTK2/3/4 and session-aware toolkits |
| `QT_QPA_PLATFORM`, `CLUTTER_BACKEND` | `xcb` / `x11` (Lane A) | Forces X11 backend on Qt5/6 and Clutter apps |
| `MOZ_ENABLE_WAYLAND`, `MOZ_DISABLE_VAAPI` | `0` (Lane A) / `1` (`!is_oci`) | Keeps Firefox on X11 and disables missing `/dev/dri` VA-API |
| `ELECTRON_OZONE_PLATFORM_HINT` | `x11` (Lane A) | Directs Electron Ozone builds to X11 instead of Wayland |
| `SDL_VIDEODRIVER`, `SDL_VIDEO_DRIVER` | `x11` (Lane A) | Directs SDL2 and SDL3 apps to X11 |
| `XDG_RUNTIME_DIR` | `/run/user/<uid>` (Lane A) | `0700` RAM tmpfs for path-based sockets (L3 Landlock safe) |
| `DBUS_SESSION_BUS_ADDRESS` | `unix:path=/run/user/<uid>/bus` (Lane A) | Path-based session D-Bus shared between DE and Terminal |
| `PULSE_SERVER`, `PULSE_CLIENTCONFIG` | `unix:/run/user/<uid>/pulse/native` / `/run/user/<uid>/pulse/client.conf` (Lane A) | Headless PulseAudio socket and client config bridged to Android AAudio |
| `LD_PRELOAD` | `/run/aegis/bin/libaegis-sysvshm.so` | Conditional (Lane A, `!has_sysvipc` and unset): zero-`libc` SysV SHM shim |
| `HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`, `NO_PROXY` | `http://127.0.53.1:<port>` (or upstream Wi-Fi proxy) | Default **Transparent** mode routes TCP/UDP/IPv6 transparently via `AnyIP-lo + TPROXY + App-Minted Socket FD Broker` with no `HTTP_PROXY` needed; injected only in opt-in **HostShared** mode, on kernels without `has_netns_tproxy` (dormant `VpnProxyBridge` fallback), or when Android reports an upstream non-VPN HTTP proxy |
| `AEGIS_PAGE_SIZE` | `4096` or `16384` | Exposes live host kernel page size |

#### Zero-Warning Safe Probing (Container System Language)

- **glibc hosts (Ubuntu, Debian, Arch, custom glibc rootfs)**: Before injecting `LANG=zh_CN.UTF-8`, `aegisd` inspects `/usr/lib/locale/{zh_CN.utf8,zh_CN.UTF-8}/LC_CTYPE` and the bounded string table of `/usr/lib/locale/locale-archive`. If `zh_CN.UTF-8` is not yet generated, `aegisd` safely falls back to `C.UTF-8`—avoiding `perl`/`apt`/`bash` locale warnings and ASCII fallback—and automatically re-probes on subsequent spawns once generated.
- **musl hosts (Alpine)**: `musl` natively handles UTF-8 without glibc locale errors (and upstream `musl-locales` only ships European locales, not `zh_CN`), so `aegisd` passes `LANG=zh_CN.UTF-8` + `LANGUAGE=zh_CN:zh` directly for GTK/Qt/`gettext` `.mo` catalogs. Alpine uses targeted desktop `-lang` subpackages rather than the global `apk add lang` meta-package to avoid pulling 50+ languages across every package.
- **Custom rootfs hosts**: AegisBox never invokes an unknown package manager; once you generate `zh_CN.UTF-8` inside your rootfs (e.g., via `locale-gen`), AegisBox detects and activates it automatically on the next terminal or desktop session.

### Desktop Runtime Compatibility (Lane A Only)

| Variable | Value | Injection Condition | Purpose |
| :--- | :--- | :--- | :--- |
| `GVFS_DISABLE_FUSE` | `1` | `!is_oci && !lane_b` | Prevents GTK/GLib apps from probing missing `/dev/fuse` for GVfs |
| `NO_AT_BRIDGE` | `1` | `!is_oci && !lane_b` | Suppresses AT-SPI accessibility bus warnings and startup stalls |
| `APPIMAGE_EXTRACT_AND_RUN` | `1` | `!is_oci && !lane_b` | Runs AppImages transparently via ext4 `/tmp` without `/dev/fuse` |
| `ELECTRON_DISABLE_SANDBOX` | `1` | `!is_oci && !lane_b && (!has_user_ns \|\| !has_pid_ns)` | Lets Electron apps launch on stock GKI lacking `USER_NS`/`PID_NS` |
| `QTWEBENGINE_DISABLE_SANDBOX` | `1` | `!is_oci && !lane_b && (!has_user_ns \|\| !has_pid_ns)` | Lets QtWebEngine apps launch on stock GKI lacking `USER_NS`/`PID_NS` |

> [!IMPORTANT]
> **Presence-Only Trap (`HasVar` / `qEnvironmentVariableIsSet`)**: Both Electron (`env->HasVar("ELECTRON_DISABLE_SANDBOX")`) and QtWebEngine (`qEnvironmentVariableIsSet("QTWEBENGINE_DISABLE_SANDBOX")`) check whether the variable is **defined**, not whether its value equals `1`. Setting `ELECTRON_DISABLE_SANDBOX=0` or `QTWEBENGINE_DISABLE_SANDBOX=0` **still disables the sandbox**. To clear it, you must explicitly `unset` it (for example in `~/.bashrc` or `~/.xinitrc`):
> ```bash
> unset ELECTRON_DISABLE_SANDBOX QTWEBENGINE_DISABLE_SANDBOX
> ```

Verify Lane A vs. Lane B scoping at any time with `env | grep -E 'ELECTRON|QTWEBENGINE|GVFS|NO_AT_BRIDGE|APPIMAGE'` vs. `sudo env`.

> [!WARNING]
> **In-Container Security Boundary**: Disabling Electron or QtWebEngine's inner renderer sandbox **never** weakens AegisBox's host Android isolation (private Mount NS, `pivot_root`, `UID 8000 + id`, zero capabilities, `PR_SET_NO_NEW_PRIVS`, Seccomp-BPF, Landlock L2/L3, no `/sdcard`). However, a compromised renderer inside the container can access everything reachable by that Lane A user: `/home/aegis`, `~/Exchange`, `$DISPLAY`, `$AEGIS_AUDIO_TOKEN` (in shells where it is retained; desktop session launchers unset it after starting the audio bridge), and—if the opt-in `aegis-oci` CLI bridge is enabled on that host—`$AEGIS_OCI_CTL_TOKEN`. **Do not run untrusted web or chat Electron apps on hosts with `aegis-oci` enabled.**

## 4. Explicit Opt-In Recipes (Intentionally Not Auto-Injected)

### Web Browsers: Prefer Firefox; Manual Chromium Opt-In

- **Firefox (recommended)**: Gracefully degrades when `CONFIG_USER_NS` is unavailable while keeping its internal Seccomp-BPF content sandbox active, and works out of the box with AegisBox's X11 env (`MOZ_ENABLE_WAYLAND=0`, `MOZ_DISABLE_VAAPI=1`).
- **Chromium / Chrome / Brave**: AegisBox never patches `/etc/chromium.d/` or `.desktop` launchers. If you choose to run Chromium on a stock GKI kernel lacking `USER_NS`, opt in explicitly per command or via `~/.config/chromium-flags.conf`:
  ```bash
  chromium --no-sandbox
  # or persist per user without modifying system packages:
  mkdir -p ~/.config && printf '%s\n' '--no-sandbox' >> ~/.config/chromium-flags.conf
  ```
  Running Chromium with `--no-sandbox` carries the same in-container renderer boundary warning as Electron above.

### Ubuntu 24.04 Snap Transitional Packages (`firefox` / `chromium-browser`)

In Ubuntu 24.04, the stock `firefox` and `chromium-browser` APT packages are Snap transitional stubs, and `snapd` cannot run on stock Android kernels without `systemd`, `CONFIG_USER_NS`, and `/dev/fuse`.

- **Why Ubuntu's stock APT repositories stay pure**: AegisBox never pre-installs third-party PPAs or Mozilla repo GPG keys and never writes an `/etc/apt/preferences.d/` `nosnap` pin that breaks standard APT error clarity or violates zero-mutation principles—keeping `apt update` fast and reliable with domestic mirrors.
- **Zero-setup native alternatives**: **Debian 13 (`firefox-esr`)**, **Arch Linux (`firefox`)**, and **Alpine Linux (`firefox`)** ship native non-Snap browser packages directly in their official mirrors with zero extra setup.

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

### WebKitGTK & Tauri Versioned Recipes

AegisBox intentionally does **not** globally inject `WEBKIT_DISABLE_DMABUF_RENDERER=1` or `WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1`:
- **WebKit Bugzilla `#324730`**: On WebKitGTK **2.48 – 2.52** (Arch Linux, Debian 13, Alpine 3.21), setting `WEBKIT_DISABLE_DMABUF_RENDERER=1` causes `AcceleratedBackingStore::create()` to return `nullptr` and immediately `SIGSEGV`.
- **Browser / Email exposure**: Globally setting `WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1` would silently strip sandboxing from Epiphany (GNOME Web) and Evolution's HTML mail renderer.

Apply targeted per-app overrides instead:

```bash
# WebKitGTK 2.44+ (Arch, Debian 13, Ubuntu 24.04, Alpine 3.21): force SHM rendering safely
WEBKIT_DMABUF_RENDERER_FORCE_SHM=1 <app>

# WebKitGTK <= 2.42 (Debian 12 Bookworm): disable DMA-BUF renderer
WEBKIT_DISABLE_DMABUF_RENDERER=1 <app>

# Tauri / WebKitGTK apps failing bubblewrap (bwrap) sandbox init on stock GKI (per-app opt-in only)
WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1 <app>
```

### GTK4 Accessibility & Incompatible Packaging Systems

- **GTK4 accessibility warnings**: Optionally set `GTK_A11Y=none` per app or in `~/.bashrc` to silence GTK4 accessibility log noise.
- **Flatpak & Snap**: Structurally incompatible with stock zero-kernel-invasion Android because both depend on `systemd`, `CONFIG_USER_NS`, and `/dev/fuse`. Use native distro packages, static binaries, AppImages, or AegisBox OCI containers instead.

## 5. AppImage Operational Notes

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

## 6. Custom Rootfs Preparation Checklist

### Packing & Importing `.tar.*` Archives

- **Formats & ABI**: Auto-detected by magic bytes—`.tar`, `.tar.gz`/`.tgz`, `.tar.xz`/`.txz`, and `.tar.zst`/`.tzst` (single top-level `root.aarch64/` or `root.x86_64/` Arch bootstrap prefixes are stripped automatically). Match your device ABI (`aarch64` on ARM64 phones, `x86_64` on emulators) and ensure `/bin/sh` exists. Device nodes and `..` path traversal entries are skipped or rejected during hardened extraction.
- **Packing from an existing Linux rootfs or container export**:
  ```bash
  tar --numeric-owner --exclude='./dev/*' --exclude='./proc/*' --exclude='./sys/*' \
      --exclude='./tmp/*' --exclude='./run/*' -C /path/to/rootfs -cpf - . | zstd -T0 -o custom-aarch64.tar.zst
  ```
- **One-time import bootstrap**: On import, AegisBox automatically creates `/home/aegis` and `~/Exchange`, appends user `aegis` (`UID 8000 + id`, `GID 8000 + id`, supplementary `aid_inet` `3003`) to `/etc/passwd`, `/etc/shadow`, and `/etc/group` if absent, seeds `/etc/resolv.conf` (`nameserver 127.0.53.1`), `/etc/machine-id`, and host CA certificates, and links `/usr/local/bin/sudo` (plus `/usr/local/bin/su` on boot) to `/run/aegis/bin/aegis-sudo`.

### Graphical Desktop (`~/.xinitrc` & Raw X11 `:0`)

Custom rootfs hosts integrate directly with AegisBox's headless `Xlorie` (`:0`) display without requiring `apt`, `apk`, or `pacman`:

1. **`~/.xinitrc` session**: Create a non-empty `/home/aegis/.xinitrc` and choose **`~/.xinitrc`** in the Desktop session picker. AegisBox initializes `Xlorie :0`, optional path-based `dbus-daemon`, and optional PulseAudio inside an isolated `setsid()` PGID, then runs `~/.xinitrc` directly (if executable with `#!` shebang) or via `sh ~/.xinitrc`:
   ```sh
   #!/bin/sh
   # Example ~/.xinitrc for a custom Fedora / Void / Gentoo rootfs
   exec i3
   ```
2. **Raw X11 (`:0`) session**: Starts only the `Xlorie :0` canvas (plus PulseAudio/D-Bus if installed) so you can launch any window manager or GUI app directly from Terminal with `DISPLAY=:0`.

### Audio, SSH, CJK Fonts & Adreno OpenCL

- **Audio**: Install `pulseaudio` (and your distro's ALSA PulseAudio plugin such as `libasound2-plugins`, `alsa-plugins-pulse`, or `pulseaudio-alsa`). AegisBox's session launcher automatically creates `$XDG_RUNTIME_DIR/pulse/native` and bridges PCM audio to Android AAudio.
- **SSH**: Install `dropbear` (providing `dropbear` and `dropbearkey`) plus an SFTP server (`openssh-sftp-server` or `openssh` linked at `/usr/libexec/sftp-server`). Once installed, AegisBox's SSH panel manages key-only unprivileged Lane A Dropbear automatically.
- **Lightweight CJK Fonts**:
  ```bash
  sudo apt-get install -y fonts-wqy-microhei        # Debian / Ubuntu
  sudo pacman -S --noconfirm wqy-microhei           # Arch Linux
  sudo apk add --no-cache font-wqy-zenhei           # Alpine Linux
  sudo dnf install -y google-noto-sans-cjk-fonts    # Fedora
  ```
- **Adreno OpenCL GPU Compute (Track 1)**: Install your distro's `mesa-opencl-icd` package and launch OpenCL workloads with `RUSTICL_ENABLE=zink` (Gallium `freedreno` does not support Android KGSL; Zink routes Rusticl OpenCL cleanly over Turnip Vulkan):
  ```bash
  RUSTICL_ENABLE=zink clinfo
  ```
