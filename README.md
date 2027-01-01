<div align="center">
  <img src="docs/assets/aegisbox-logo.svg" alt="AegisBox Logo" width="96" height="96" />
  <h1>AegisBox</h1>
  <p><strong>Run native Linux desktops and OCI containers on KernelSU-rooted Android — cleanly sandboxed inside the app's private storage.</strong></p>

  <p>
    <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a>
  </p>

  <p>
    <a href="https://github.com/BeingNoAbility/AegisBox/actions/workflows/ci.yml"><img src="https://github.com/BeingNoAbility/AegisBox/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
    <a href="https://github.com/BeingNoAbility/AegisBox/releases"><img src="https://img.shields.io/github/v/release/BeingNoAbility/AegisBox?sort=semver&label=release&color=2C5B8A" alt="Release" /></a>
    <img src="https://img.shields.io/badge/Android-13%E2%80%9316%2B%20(GKI%205.15%E2%80%936.12%2B)-2C5B8A" alt="Android 13-16+" />
    <img src="https://img.shields.io/badge/16KB%20Page%20Size-Ready-2E7D5B" alt="16KB Ready" />
    <img src="https://img.shields.io/badge/SELinux-Enforcing-2E7D5B" alt="SELinux Enforcing" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-2C5B8A" alt="License: GPLv3" /></a>
    <a href="#support"><img src="https://img.shields.io/badge/Sponsor-Ko--fi%20%7C%20Afdian-2C5B8A" alt="Sponsor" /></a>
  </p>
</div>

---

## Why AegisBox?

Running Linux on Android typically involves a trade-off between unprivileged `proot` environments, which add syscall overhead and compatibility quirks, and traditional root `chroot` setups that require manual mount management, root modules, or broad filesystem access.

**AegisBox** brings native Linux distributions and OCI/Docker containers to KernelSU-rooted Android devices as a self-contained app — combining near-native performance and hardware-accelerated graphics with clean, sandboxed lifecycle management suitable for a daily-driver phone.

### Design Principles

1. **System-Partition Clean** — Runs as a regular APK using on-demand `su` under stock `Enforcing` SELinux, requiring no `/system`, `/vendor`, or `/boot` modifications, root modules, kernel modules, or boot scripts.
2. **Scoped Storage** — Keeps Linux filesystems, container volumes, and caches inside the app's private sandbox without requesting broad storage or media permissions (`MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*`, `READ_EXTERNAL_STORAGE`). Individual files can be transferred on demand via Android's system file picker into `~/Exchange`, while global Android settings, `iptables`, and `/etc/hosts` remain untouched.
3. **Clean Lifecycle & Uninstall** — All disk images and container mounts live inside private mount namespaces with automatic loop teardown. Stopping or uninstalling AegisBox cleanly stops running hosts, unmounts every image, and clears its cgroups and sandbox data, while normal APK upgrades preserve running hosts.

---

## Interface

<p align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/assets/screenshots/linux-light.png" width="210" alt="Linux Hosts (Light)" /><br /><sub><b>Linux Hosts · Light</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/linux-dark.png" width="210" alt="Linux Hosts (Dark)" /><br /><sub><b>Linux Hosts · Dark</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/containers-light.png" width="210" alt="OCI Containers & Compose" /><br /><sub><b>Containers &amp; Compose</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/settings-light.png" width="210" alt="Settings" /><br /><sub><b>Appliance Settings</b></sub></td>
    </tr>
  </table>
</p>

---

## What You Can Do

- **Multi-Distro Linux Hosts in Minutes** — One-tap SHA-256-verified installation of **Ubuntu 24.04.5 LTS**, **Debian 13 Trixie**, **Debian 12 Bookworm**, **Alpine Linux 3.21**, or **Arch Linux**, plus custom `.tar.*` import, built-in key-only **Dropbear SSH** (with live port publishing), and `.abox` full-host backup & restore.
- **Instant Checkpoints & Fast Rollback** — Take a clean OverlayFS checkpoint before experimenting with packages or system configs; roll back in a second or commit permanently when satisfied.
- **Native OCI / Docker Containers (No `dockerd`)** — Pull images over HTTPS from Docker Hub, GHCR, or custom mirrors (or import `docker save` / `oci-archive` tarballs), mount persistent ext4 volumes, map TCP/UDP ports, run multi-service **`compose.yaml`** stacks in isolated Pods, configure healthchecks and restart policies, and store registry credentials & secrets in Android Keystore.
- **Built-in Terminal & Hardware-Accelerated Linux Desktop** — Multi-tab native terminal (`termlib`) paired with a 60/120 Hz zero-copy X11 desktop supporting one-tap **Openbox**, **XFCE**, and **LXQt** presets (or custom `~/.xinitrc`), resolution/DPI & input customization, bidirectional desktop clipboard sync, Adreno Turnip + Zink / VirGL 3D / CPU graphics tracks (plus an external read-only Linux Vulkan driver slot), low-latency AAudio sound, and USB-C DisplayPort Alt Mode external monitor output.
- **Unified Transparent Networking** — Transparent TCP, UDP, and IPv6 networking across Linux hosts, OCI containers, and Pods that automatically follows Android's active network and VPNs (Clash, V2Ray, WireGuard, etc.) under Android 15/16 background rules, complete with App-UID DNS bridging, automatic `localhost` port mirroring, and an optional loopback proxy fallback for host-shared mode or older kernels.
- **Power-Aware Scheduling** — Automatic screen-off `cgroup.freeze` pauses balanced Linux hosts to save battery and resumes instantly on wake, alongside optional crash-loop-protected boot auto-start.

---

## Requirements & Quick Start

### Requirements

- **Android 13 – 16+** (stock OEM GKI kernel **5.15 – 6.12+**, 4 KB or 16 KB page size).
- **KernelSU** (or compatible root manager providing standard `su` — KernelSU, KernelSU-Next, SukiSU, APatch, or Magisk).
- **`arm64-v8a`** device (recommended for phones/tablets) or **`x86_64`** (emulators / x86 devices).

### Getting Started

1. Download the latest **`AegisBox-v*-github-arm64-v8a.apk`** (or `universal.apk`) from [GitHub Releases](https://github.com/BeingNoAbility/AegisBox/releases) and install it.
2. Open your **KernelSU Manager**, grant superuser permission to **AegisBox** (package `io.github.beingnoability.aegisbox.github`), and keep the default profile (no kernel modules or extra scripts required).
3. Launch **AegisBox**, tap **Connect**, then tap **Create First Linux Host** to install your preferred Linux distribution — or open the **Containers** tab to pull an OCI image or deploy a `compose.yaml` stack.

### Distribution Variants

AegisBox uses Gradle product flavors and a `.debug` build suffix so release and test builds can coexist side by side with completely separate private sandboxes:

| Variant | Package Name (`applicationId`) | Intended Use |
| :--- | :--- | :--- |
| **`github` Release** | `io.github.beingnoability.aegisbox.github` | Official GitHub Releases (recommended) |
| **`standard` Release** | `io.github.beingnoability.aegisbox` | Base distribution channel |
| **`github` Debug** | `io.github.beingnoability.aegisbox.github.debug` | CI / developer debug builds (coexists with release) |
| **`standard` Debug** | `io.github.beingnoability.aegisbox.debug` | Local debug builds (coexists with release) |

---

## Technical Reference

> The sections below cover AegisBox's internal kernel isolation model, storage/network/graphics pipelines, and source build instructions. Click any section to expand.
>
> **Docs:** [Architecture](docs/ARCHITECTURE.md) · [Custom Rootfs & Runtime Compatibility](docs/CUSTOM_ROOTFS.md) · [Release Runbook](docs/RELEASING.md)

<details>
<summary><strong>Architecture &amp; Kernel Isolation Model</strong></summary>

AegisBox probes kernel capabilities dynamically at runtime (never inferring kernel support from `Build.VERSION.SDK_INT`, cleanly supporting GRF devices such as Android 15 running on GKI 5.15).

- **Privileged On-Demand Daemon (`aegisd`)**: Compiled as a 16 KB-aligned Android NDK PIE (`libaegisd.so` inside read-only `nativeLibraryDir`), started via standard `su` with `PR_SET_DUMPABLE=0` and `oom_score_adj=-500`. On startup while single-threaded, `aegisd` calls `setns("/proc/1/ns/mnt", CLONE_NEWNS)` to escape KernelSU/Zygote's per-app `IsolateAppData` tmpfs mount namespace so forced uninstalls never pin zombie mounts; all container mounts live strictly inside private child `unshare(CLONE_NEWNS) + MS_PRIVATE` namespaces.
- **SELinux `Enforcing` Zero-AVC Reverse-Connect IPC**: The unprivileged Android app (`untrusted_app`) binds filesystem-path Unix domain sockets inside `/data/user/0/<pkg>/cache/run/` (never abstract sockets). Privileged processes (`u:r:ksu:s0` / `u:r:su:s0`) connect inward and perform mutual authentication via `SO_PEERCRED` + Android Keystore-derived 256-bit tokens. Root-domain-owned FDs (`DMA-BUF`, `memfd`, `sync_file`) are never passed to `untrusted_app`.
- **Dual Execution Lanes &amp; `/proc` Hardening**:
  - **Lane A (Default Desktop / CLI — `UID 8000 + inst_id`, `8001..=8999`)**: `setsid()`, permanent capability drop (including `CAP_KILL`, `CAP_SYS_PTRACE`, `CAP_SYS_ADMIN`, `CAP_DAC_OVERRIDE`), `PR_SET_NO_NEW_PRIVS`, static Seccomp-BPF filter (zero `USER_NOTIF` overhead). Strictly inside AOSP unassigned `8000..=9996` (`< AID_APP_START 10_000`), passing all 4 Android 15+ `netd` eBPF firewall chains cleanly via `is_system_uid(uid)` while never colliding with Android `AID_SYSTEM (1000)`.
  - **Lane B (On-Demand Admin via non-SUID `aegis-sudo` socket proxy — `UID 0`)**: `setsid()`, `close_range(3, ~0U, 0)`, host-dangerous capability drop, `PR_SET_NO_NEW_PRIVS`, independent per-superblock procfs mounted with `hidepid=2,gid=65533,nosuid,nodev,noexec`.
  - **Dynamic 3-Tier Security Enforcement**:
    - **L3 (GKI 6.12+, Landlock ABI ≥ 6)**: `aegis-anchor` applies dynamic `readdir("/") \ {"proc", "sys"}` Landlock FS rules (`/proc` &amp; `/sys` strictly 0 write permission) + `LANDLOCK_SCOPE_SIGNAL` + `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`.
    - **L2 (GKI 6.1–6.6, Landlock ABI 1–5)**: Dynamic Landlock FS rules + 4-branch `SECCOMP_RET_USER_NOTIF` signal/scheduling confinement.
    - **L1 (GKI 5.15 / non-Landlock GKI)**: Read-only native `procfs` (`ro,hidepid=2,gid=65533`) + static bind-mask of host core `UID 0` PID directories + 4-branch `SECCOMP_RET_USER_NOTIF`.
- **Synthetic High-UserId OCI UID Blocks**: Each OCI container receives a disjoint 100-ID block at `200_008_000..=1_999_908_099` (`(2000 + slot) * 100_000 + 8000`, `appId` in `8000..=8099 < 10_000`), keeping containers strictly isolated from each other while naturally exempt from all 4 Android 15+ `netd` eBPF firewall chains (`is_system_uid(uid)`) without mutating host BPF or `iptables`.
- **Hybrid Cgroup v1/v2 &amp; Dual-AND Watchdog**: Uses cgroup v2 (`/sys/fs/cgroup/aegis/inst_<id>/`) for `cgroup.freeze`, `cgroup.kill`, and Phantom Process Killer immunity while dynamically probing v2/v1 `cpuset` (handling `noprefix`), `cpu`, and `memory` with 3-tier OOM fallback. The uninstall watchdog enforces a dual-AND check (app data unlinked **AND** package confirmed uninstalled) plus Bionic `__system_property_wait("sys.shutdown.requested")` clean shutdown.

For the full architectural specification, see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

</details>

<details>
<summary><strong>Storage, Networking &amp; Graphics Stack</strong></summary>

- **Elastic Sparse `ext4` Storage & Guard**: All host (2–256 GB), OCI rootfs (1–64 GB), and Named Volume (1–128 GB) images are sparse `ext4 -b 4096 -i 32768` files (portable across 4 KB and 16 KB kernels, `-m 1` for Linux hosts / `-m 0` for OCI, zero-preallocation metadata with `noinit_itable`) mounted with `LO_FLAGS_AUTOCLEAR` and buffered I/O (`data=ordered,barrier=1`, never `O_DIRECT` on sparse `fscrypt` files). Supports lossless offline grow-only expansion (`e2fsck -p` + same-inode `ftruncate64` + `resize2fs`), automatic `FITRIM` hole-punching on clean stop with physical `st_blocks` accounting, and a zero-idle-wakeup runtime `/data` storage guard (`max(8 GB, 10%)` reserve, auto-trim at `reserve + 2 GB`, atomic `cgroup.freeze` below reserve).
- **Zero-Policy SELinux Loop Bridge**: `aegisd` labels image files `u:object_r:media_rw_data_file:s0` prior to `LOOP_SET_FD` (the intersection permitted for both `kernel` loop kworkers and `installd` uninstall cleanup) while parent directories remain `0700` App-UID `app_data_file` MCS, restoring MCS labels on clean unmount with zero AVC denials.
- **Checkpoints &amp; `.abox` Backups**: Single-layer OverlayFS (`rootfs.img` RO + `delta.img` RW) provides instant rollback and cold commit; `.abox` streams `tar.zst` + `AGSP` sparse extent maps + SHA-256 verification directly through Android SAF without temporary host copies.
- **Unified Transparent Networking Engine**:
  - **Default Transparent Mode (Desktop Hosts, OCI Containers &amp; Opt-In Pods)**: Runs inside a private `CLONE_NEWNET` namespace with AnyIP-`lo` (`10.88.0.2` and live IPv6 `fd88:ae61::2` gated by `AegisNetworkMonitor`) and single-table `mangle PREROUTING TPROXY` (`has_netns_tproxy` / `has_netns_tproxy_v6` probed dynamically at runtime). Intercepted TCP and UDP flows are relayed by `aegisd`'s native `epoll` loop using App-UID sockets minted on demand over a persistent `0600` reverse `AF_UNIX` **App-Minted Socket FD Broker** (`net_relay.sock`, `SO_PEERCRED == 0` + 256-bit Keystore token, SSRF-guarded and bound to `ConnectivityManager.activeNetwork` via `SCM_RIGHTS`), naturally following Android's active network and `VpnService` with no userspace TCP stack or `/dev/tun` interface.
  - **DNS, Localhost Port Mirroring &amp; Live Publishing**: `aegisd` binds `127.0.53.1:53` (avoiding Clash/AdGuard on `127.0.0.1:53`) and forwards queries to Android's unprivileged `DnsResolver` (plus Compose internal service discovery inside Pods). Desktop `Transparent` hosts automatically mirror guest `localhost` listeners and support live `UpdatePublishedPorts` (e.g., Dropbear SSH with optional LAN binding), alongside optional `oci-ctl.sock` (`aegis-oci` static CLI).
  - **Dormant Loopback Proxy Fallback**: An authenticated App-UID HTTP/HTTPS loopback proxy (SSRF-guarded, 256-connection cap) activates only for opt-in `HostShared` desktop hosts or kernels where `has_netns_tproxy == false`.
- **Graphics &amp; Zero-Copy Display**:
  - **Display Server**: Standalone headless 16 KB PIE `Xlorie` (`libaegis_xlorie.so`, process-isolated in `helpers_<id>`, DRI3 + Present + `XShmAttachFd` + dynamic 60/120 Hz refresh rate).
  - **Presenter**: Privileged `aegis-presenter` (`libaegis_presenter.so`, C++20 PIE, `PR_SET_DUMPABLE=0`) imports the App's triple-buffered `AHardwareBuffer` swapchain via `AHardwareBuffer_recvHandleFromUnixSocket()`, waits on GPU fences inside the privileged domain, and sends 8-byte `FrameReady` notifications so the App calls `ASurfaceTransaction_setBuffer(..., acquireFenceFd = -1)` with zero cross-domain FD AVC denials.
  - **GPU Tracks**: Track 1 Adreno Turnip KGSL + Zink + Vulkan Compute (whitelisting `/dev/kgsl-3d0` &amp; `/dev/dma_heap/*`), Track 2 brand-agnostic upstream `virglrenderer` (`libaegis_virgl.so`, VirGL EGL/GLES + experimental opt-in `--venus`), Track 3 software fallback, plus a read-only external Linux Vulkan driver overlay slot (`/run/aegis/drivers`).
  - **SysV SHM Shim**: Zero-`libc` (`DT_NEEDED: none`, raw syscalls) `libaegis_sysvshm.so` preload shim supporting X11/Chromium/PulseAudio on stock `CONFIG_SYSVIPC=n` GKI kernels.

</details>

<details>
<summary><strong>Building from Source &amp; Verification</strong></summary>

### Prerequisites

- **JDK 21** (`JAVA_HOME`)
- **Android SDK** (`compileSdk 37.1` / `targetSdk 35` / `minSdk 33`), **CMake 3.31.6**, and **Android NDK r28c (`28.2.13676358`)** (`ANDROID_NDK_HOME`)
- **Rust toolchain** with Android targets:
  ```bash
  rustup target add aarch64-linux-android x86_64-linux-android
  ```
- **Meson**, **Ninja**, **Python 3**, and **`patch`** (for cross-compiling pinned upstream `libepoxy`, `virglrenderer`, and headless `Xlorie`)

### Build Commands

**Linux / macOS (also used by GitHub Actions CI):**
```bash
# 1. Cross-compile all 16 KB-aligned Rust, C/C++20, virglrenderer, and Xlorie binaries
./scripts/ci/build_runtime.sh

# 2. Build APK (githubDebug / standardDebug / githubRelease / standardRelease)
cd android && ./gradlew :app:assembleGithubDebug

# 3. Verify 16 KB ELF alignment, zero-libc shim, tests, and Red-Line/LOC gates
cd .. && ./scripts/ci/verify_16kb_elf.sh android/app/build/outputs/apk/github/debug/app-github-debug.apk
./scripts/ci/check_gate.sh --with-merged-manifests
```

**Windows (PowerShell):**
```powershell
# Full native build + APK + 16 KB ELF check + Rust/Android tests + Lint + Red-Line & LOC gates
.\scripts\check_gate.ps1

# Build a specific flavor/buildType
.\scripts\build_m1.ps1 -Flavor github -BuildType release -Verify16KB
```

### Release Signing &amp; Official Releases

Release builds read signing credentials from environment variables (`ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) and support per-ABI split APKs (`-PaegisSplitApks=true`) and explicit version overrides (`-PaegisVersionName=1.0.0 -PaegisVersionCode=10000`). See [docs/RELEASING.md](docs/RELEASING.md) for the complete maintainer release checklist.

</details>

<details>
<summary><strong>Repository Structure &amp; Third-Party Notices</strong></summary>

### Repository Layout

```text
.
├── android/                  # Jetpack Compose + Material 3 Android App & JNI C/C++20 layer
│   └── app/src/main/
│       ├── cpp/              # aegis_presenter (Vulkan AHB+X11), zero-libc SysV SHM, JNI bridges, Xlorie entrypoint
│       ├── kotlin/           # io.github.beingnoability.aegisbox (core, ui, theme)
│       └── res/              # Bilingual EN/ZH strings, L3+ adaptive/monochrome/status-bar vectors
├── runtime/                  # 16 KB-aligned Rust workspace
│   ├── aegis-proto/          # Shared JSON-RPC protocol, PTY framing, golden contract tests
│   ├── aegisd/               # Privileged on-demand host daemon (cgroups, namespaces, Landlock/Seccomp, TPROXY/epoll networking)
│   ├── aegis-init/           # Static 16 KB Bionic container subreaper/supervisor
│   ├── aegis-sudo/           # Static 16 KB Bionic non-SUID Lane A -> Lane B SCM_RIGHTS proxy
│   ├── aegis-oci/            # Static 16 KB Bionic container-side OCI control CLI
│   └── aegis-redteam/        # Automated AVD destructive security & isolation test runner (never bundled in APK)
├── scripts/                  # Reproducible Windows (PowerShell) & Linux CI (Bash) build and verification scripts
├── tests/                    # End-to-end AVD red-team orchestration scripts
├── docs/                     # Architecture spec, golden RPC contract, brand assets, release guide
└── .github/workflows/        # GitHub Actions CI & automated Release pipelines
```

### Key Upstream Components &amp; Attributions

- **[Termux:X11 (`Xlorie`)](https://github.com/termux/termux-x11)** — GPLv3, compiled from a pinned commit as a standalone, process-isolated headless executable (`libaegis_xlorie.so`) communicating strictly over sockets/buffers.
- **[virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer)** &amp; **[libepoxy](https://github.com/anholt/libepoxy)** — MIT, compiled from pinned commits as a standalone executable (`libaegis_virgl.so`).
- **[ConnectBot `termlib`](https://github.com/connectbot/termlib)** — Apache-2.0, embedded native terminal emulator.
- **[SnakeYAML Engine](https://bitbucket.org/snakeyaml/snakeyaml-engine)** — Apache-2.0, strict non-reflective YAML 1.2 parser for `compose.yaml`.

</details>

---

## Support

AegisBox is free, open-source software licensed under GPLv3. If it's useful to you, optional sponsorship is welcome:

- **Ko-fi**: [ko-fi.com/beingnoability](https://ko-fi.com/beingnoability)
- **Afdian (爱发电)**: [afdian.com/a/BeingNoAbility](https://afdian.com/a/BeingNoAbility)

---

## License

AegisBox is free software licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE) for full terms.
