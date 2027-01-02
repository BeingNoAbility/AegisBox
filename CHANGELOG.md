# Changelog

All notable changes to **AegisBox** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.4.1] - 2027-01-02

### Added
- **Two-Layer Zero-FD Orphan SHM Garbage Collection**: Adds opportunistic Layer 1 `F_SETLEASE(F_WRLCK)` sweeps inside `libaegis-sysvshm.so` (serialized via pre-created `root:root 0644` `/dev/shm/.aegis_shm_gc.lock`) paired with zero-idle-wakeup Layer 2 host cgroup `/proc/<pid>/maps` sweeps in `aegisd` (`shm_gc.rs`), reclaiming `.aegis_shm_rm_*` segments left behind by `SIGKILL`-terminated guest apps (`231c8ff`).
- **Dynamic GPU Compatibility, Self-Healing & Diagnostics**: Adds Adreno `chip_id`/`gpu_model` runtime tiering (`Supported` A6xx/A7xx, `Experimental` A8xx, `Unsupported` A5xx) in `aegisd --probe`, a `1500 ms` startup `vtest` EGL canary and crash reaper for Track 2 VirGL, hardware Vulkan GPU scoring & `GRAPHICS_BIT` gating in `aegis-presenter`, `BatteryOptimizationCard` in Power & Startup settings (zero manifest changes), fail-fast `ROOT_NOT_GRANTED` / `SELINUX_LOOP_RELABEL_DENIED` diagnostics, and bounded token-redacted `su` stderr capture (`b7b8c4c`).
- **Live Linux Kernel Landlock CI Gate & `clippy::too_many_arguments` Ratchet**: Runs real Linux kernel Landlock integration tests (`runtime/aegis-init/tests/landlock_linux.rs`) on CI, enforces parity between `check_gate.sh` and `check_gate.ps1`, and caps Rust function arity (`<= 12`) with typed pre-`fork()` context structs (`231c8ff`, `b7b8c4c`).

### Fixed
- **Lock-Free Fork-Safe SysV SHM Emulation**: Replaces the global spinlock in `libaegis-sysvshm.so` with an ABA-free lock-free `addr`-CAS per-slot state machine (`FREE` / `RESERVED` / `LIVE`), eliminating multi-threaded `fork()` spinlock deadlocks (`231c8ff`).
- **L2/L3 Landlock Isolation & FHS Hardening**: Makes L3 `aegis-anchor` single-threaded and async-signal-safe, closes `/` symlink-bypass gaps in `landlock.rs`, pre-creates FHS `/opt`, `/srv`, and `/mnt` before `pivot_root`, and applies Landlock confinement to L2 Lane A init (`b7b8c4c`).
- **Multi-User, OEM Background Survival & Network Resilience**: Supports Android secondary/work-profile `/data/user/{user_id}/{pkg}` paths and `--user` uninstall watchdog checks, dynamically probes the cgroup v2 root when reaping stale daemons, hardens `AegisForegroundService` `START_STICKY` off the main thread, retries `net_relay.sock` broker handshakes across transient bounces, and returns RFC-compliant TCP `SERVFAIL` responses in `dns_fwd.rs` (`b7b8c4c`).
- **Cross-GPU VirGL & Vulkan Presenter Compatibility**: Adds Mali/Xclipse `(e9)`/`(e10)` VirGL EGL patches, `Auto`-mode fallback when guest `libvulkan.so.1` is absent, non-coherent `vkFlushMappedMemoryRanges(VK_WHOLE_SIZE)`, slim `TRANSFER_DST_BIT` AHB usage, and clean mid-init `cleanup_vulkan()` teardown (`b7b8c4c`).
- **Desktop Orientation, Fullscreen Dock & Driver Slot UX (`U1`–`U3`)**: Fixes 1-tap Rotate Canvas flipping immediately from Follow Window (`MATCH_WINDOW`) portrait to landscape, aligns `Xlorie` RandR 1.2 notification order with a `24 px` fullscreen floor and `550 ms` settle coalescing so the XFCE bottom dock snaps flush on portrait fullscreen, and updates the custom driver slot subtitle when Official Adreno Turnip is active (`b7b8c4c`).

### Documentation
- **Present-Tense Documentation Refresh**: Updates `README.md`, `README.zh-CN.md`, `docs/ARCHITECTURE.md`, `docs/CUSTOM_ROOTFS.md`, `docs/RELEASING.md`, `SECURITY.md`, and `docs/TODO.md` to reflect the current v1.4 architecture (`5b453fc`).

## [1.4.0] - 2027-01-02

### Added
- **Official On-Demand Adreno Turnip KGSL Runtime (`Mesa 26.3.3`)**: Delivers an official dual-libc (`glibc` max `GLIBC_2.35` + `musl` Alpine 3.21+) ARM64 Mesa `26.3.3` Turnip KGSL Vulkan ICD (`Vulkan 1.4` / Zink `OpenGL 4.6`), built and SLSA-attested via `.github/workflows/turnip-runtime.yml`, with `SHA256SUMS.txt` verification, automatic per-distro ELF64 ABI selection, strict ELF64 validation for official and custom drivers, and strict app-vault confinement (`8bc4716`, `ecbfdda`, `62eac7c`, `2497d3b`).
- **Deferred Architecture & Upstream Tracking (`docs/TODO.md`)**: Documents deferred v2.0+/M5b research items, upstream `termlib` and Mesa `virgl_vtest` tracking, and permanently rejected anti-patterns (`bf37362`, `cde9c76`).

### Changed
- **Direct Vulkan Staging Blit & Custom Guest DPI Preservation**: Swizzles `memfd` BGRA→RGBA directly into Vulkan `staging_mapped_` (`-25%` memory bus traffic, saving ~11 MB at 100% native resolution), merges `~/.Xresources` on session startup, and preserves user-customized guest `Xft.dpi`/`xfconf` DPI settings at `100%` native display resolution across restarts and scale switches (`bf37362`).
- **Track 2 VirGL GL Profile Alignment**: Lowers Track 2 `MESA_GL_VERSION_OVERRIDE` / `MESA_GLSL_VERSION_OVERRIDE` to clean Desktop `GL 3.3 / GLSL 330` so applications do not assume unimplemented GL 4.3 extensions (`da26549`).

### Fixed
- **Brand-Agnostic Track 2 VirGL GLES Overhaul (7-Patch Fix)**:
  - Restores Chromium text and Skia OOP-R instanced vector toolbar icons/paths on Android GLES by enabling `use_integer()` for pure-integer glyph-atlas vertex attributes and fixing `glVertexBindingDivisor(ve->base.vertex_buffer_index, ...)` (`da26549`).
  - Upgrades Android GLES dual-source blending to runtime `GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT` probing with keyed `key->fs.dual_src_blend`, conditional `EXT_blend_func_extended`, and explicit `layout(location = 0, index = N)` / `layout(location = N)` outputs (resolving `anglebug.com/42267082`) (`da26549`).
  - Fixes `vrend_format_is_emulated_alpha()` for `GL_R8`-emulated `A8_UNORM` on GLES, invalidates stale `vrend_texture` swizzle/level/sRGB-decode caches after `vrend_renderer_blit_gl()`, swaps `has_srgb_write_control`/`has_texture_srgb_decode` back to their proper flags, and enables GLES 3.2 core texture buffers (`GL_OES_texture_buffer`) (`8bc4716`, `da26549`).
  - Eliminates `libepoxy` teardown `SIGABRT` tombstones across Android GPUs by unbinding active `EGLContext` before `eglDestroyContext` and caching `eglDestroySyncKHR` via `eglGetProcAddress` (with `eglDestroySync` fallback) (`8bc4716`, `da26549`).
  - Adds Debian 12 (`Mesa 22.3.6`) `/tmp/.virgl_test -> /run/aegis/host/virgl.sock` compatibility on Track 2 guarded by pre-`pivot_root` non-symlink `/tmp` checks (`da26549`).
  - Fixes Adreno VirGL startup crashes and enforces safe `Auto` GPU routing (`8bc4716`).
- **Large-Font About Card Layout (`D2-T1-05`)**: Aligns the version badge onto the About AegisBox title row so the subtitle spans full card width without awkward mid-word CJK wrapping at `1.3x` font scale (`cde9c76`).

## [1.3.0] - 2027-01-01

### Added
- **Unified Transparent Networking Engine**: Replaces `smoltcp` / `aegis0` TUN with a single `AnyIP-lo + mangle PREROUTING TPROXY + App-Minted Socket FD Broker + epoll` engine shared across Desktop hosts, isolated OCI containers, and Opt-In Pods; follows Android active networks and VPNs automatically without manual proxy configuration, supports live IPv4/IPv6 via `AegisNetworkMonitor`, aligns desktop UIDs to `8000 + inst_id` (`8001..=8999`, passing Android 15+ `netd` firewall chains), and automatically mirrors guest `localhost` listeners (`e8d1a76`).
- **Real-Tablet Multi-Touch, Trackpad & Stylus Input**: Adds native XI2 smooth scrolling and inertial fling, opt-in multi-touch, 6-axis stylus support, and fixes Trackpad first-touch cursor jumps and GTK3 Direct Touch (`5157986`, `c919547`).
- **Decoupled Desktop Orientation Lock & Opt-In Fullscreen**: Decouples portrait/landscape desktop canvas orientation from fullscreen mode so users can rotate or lock the desktop independently (`5157986`).
- **Exclusive External Keyboard & Mouse Capture (`EVIOCGRAB`)**: Captures external USB and Bluetooth keyboards and mice directly into the active Linux desktop session (`054cea0`).
- **Safe Allowlisted USB Passthrough**: Adds single-device `libusb` and stock `cdc_acm` passthrough for development boards, USB serial adapters, and ADB/Fastboot devices, enforced by a 3-layer host-subsystem, driver, and multi-config descriptor sysfs audit (`c378bc5`, `e8a9167`).

### Changed
- **Reorganized Appliance Settings Hub & Desktop HUD**: Streamlines the Settings Hub, floating Desktop HUD, instance detail screen, and terminal chrome for clearer everyday workflows (`7bf95bf`).

### Fixed
- **One-Tap Traceless Uninstall**: Restores reliable one-tap traceless uninstall, resets UI state cleanly, and sweeps any orphan daemon or SELinux residuals (`8ea2693`).
- **Delta Black-Box QA Polish**: Resolves terminal text selection and extra-keys edge cases, UTF-8 Android Share filenames, SSH form validation, USB passthrough status, and desktop UX polish (`b82a6fc`).

## [1.2.0] - 2026-12-31

### Added
- **Built-In Key-Only Dropbear SSH**: Enables one-tap SSH access to Linux hosts with live port publishing (`2229e84`).
- **Bidirectional Desktop Clipboard Sync & Android Share-to-`~/Exchange`**: Adds opt-in Linux↔Android clipboard synchronization, floating `~/Exchange` quick controls, and streaming Android Share import straight into `~/Exchange` (`d482bba`).
- **Zero-Telemetry Update Checker**: Adds manual GitHub Releases update checking with zero background telemetry (`2229e84`).
- **Out-of-the-Box Linux Desktop Ergonomics**: Adds Lane A desktop compatibility environment, lightweight CJK fonts for Openbox, per-host container system language selection (`C.UTF-8` / `zh_CN.UTF-8`) with safe glibc/musl probing, and custom rootfs / Ubuntu Snap documentation (`cb0241b`, `790c4dc`).

### Changed
- **Rust Runtime Hardening**: Eliminates all production `unwrap`/`expect` calls across the Rust runtime, tightens container socket permissions to `0:uid 0660`, extracts a pure-libc `sys/` `OwnedFd` layer, and enforces triple Clippy CI gates (`1775af8`).

### Fixed
- **Terminal Multi-Line Paste, IME, `sudo` & Proxy Dialing**: Fixes multi-line paste, terminal IME input, `sudo` edge cases, and Happy Eyeballs proxy dialing (`2229e84`).

## [1.1.4] - 2026-12-30

### Added
- **First-Party Distro Mirror Selection & Speed Testing**: Adds official mirror selection for Alpine, Ubuntu, Debian, and Arch with low-data one-tap speed testing and live guest mirror synchronization (`fe71761`).

## [1.1.3] - 2026-12-30

### Added
- **Out-of-the-Box Distro-Agnostic Desktop Audio**: Enables desktop audio playback across browsers and GUI apps out of the box with automatic idle power saving, alongside universal X11 session compatibility polish for custom Linux setups (`d181181`).

## [1.1.2] - 2026-12-29

### Fixed
- **Passwordless Desktop Proxy & Nested PTY `su`/`sudo`**: Switches the desktop proxy to kernel-UID-gated passwordless authentication (eliminating Firefox/GUI proxy credential prompts) and allocates nested PTYs for interactive `su`/`sudo` sessions with `Ctrl+Z` job control (`944b5ca`, `573e399`).

## [1.1.1] - 2026-12-29

### Fixed
- **Seamless Daemon Self-Upgrade & 1:1 RandR Scaling**: Switches `aegisd` cleanly to the new binary on APK upgrades without disrupting running hosts, fixes 1:1 exact-width RandR resolution switching and monotonic display scaling, and resolves passwordless `su` on upgraded hosts (`416a13f`).

## [1.1.0] - 2026-12-29

### Added
- **Daily Workstation Terminal & Desktop Controls**: Adds multi-row customizable terminal extra keys, Trackpad & Direct Touch dual modes, direct Android IME input on the Linux desktop, adaptive fullscreen for 20:9 tall screens and 4K external monitors, and PTY/`su` recovery hardening (`3861e31`).

## [1.0.0] - 2026-12-29

### Highlights
- **Zero-Kernel-Invasion Isolation**: Runs native Linux distributions and OCI containers on KernelSU-rooted Android 13–16+ (GKI 5.15–6.12+) with zero `/system`/`/vendor`/`/boot` modifications, zero `/data/adb/modules` files, zero boot scripts, and SELinux strictly `Enforcing` (`0 AVC` denials).
- **Zero Personal Data Access & Traceless Uninstall**: Declares zero storage permissions, never mounts `/sdcard` by default, and tears down all running processes, mounts, loop devices, and cgroups cleanly on forced uninstall while preserving running hosts across APK upgrades.
- **16 KB Page Size Ready & Elastic Sparse Storage**: Full 16 KB ELF alignment across all native binaries (Rust `aegisd`, static 16 KB Bionic `aegis-init`/`aegis-sudo`/`aegis-oci`, zero-`libc` `libaegis_sysvshm.so`, C++20 `aegis-presenter`, `virglrenderer`, headless `Xlorie`, and JNI libraries) with cross-4 KB/16 KB elastic sparse `ext4 -b 4096` images supporting offline resize, online/offline `FITRIM`, and runtime storage guard.
- **Multi-Distro Linux Hosts, Desktops & Checkpoints**: One-tap SHA-256-verified installation of Ubuntu 24.04.5 LTS, Debian 13 Trixie, Debian 12 Bookworm, Alpine Linux 3.21, and Arch Linux; custom tarball import; one-click Openbox, XFCE, and LXQt desktop environments; single-layer OverlayFS checkpoints with 1-second rollback & cold commit; and streaming `.abox` sparse `tar.zst` SAF backup & restore.
- **Native OCI / Docker Container Engine (No `dockerd`)**: HTTPS registry pull with mirrors & Android Keystore `OciSecretStore`, offline `docker save` / `oci-archive` import, persistent ext4 volumes, TCP/UDP `-p` port mapping, isolated private-NetNS networking, opt-in `compose.yaml` Pods, unified `HEALTHCHECK`, crash-loop-protected `--restart` breaker, and optional static `aegis-oci` control CLI.
- **Workstation & Hardware-Accelerated Graphics**: Multi-tab `termlib` terminal, process-isolated 60/120 Hz headless `Xlorie` + zero-copy Vulkan triple-buffered `AHardwareBuffer` presenter, Track 1 Adreno Turnip+Zink / Track 2 upstream `virglrenderer` / Track 3 CPU rendering, read-only external Linux Vulkan driver slot, low-latency AAudio bridge, and USB-C DP Alt Mode external display support.
- **Appliance-Grade Material 3 UI**: Calm Precision Light & Dark dual themes, English & Simplified Chinese localization, distribution product flavors (`github` / `standard`) with `.debug` coexistence, and L3+ adaptive/monochrome/status-bar icons.

[1.4.1]: https://github.com/BeingNoAbility/AegisBox/compare/v1.4.0...v1.4.1
[1.4.0]: https://github.com/BeingNoAbility/AegisBox/compare/v1.3.0...v1.4.0
[1.3.0]: https://github.com/BeingNoAbility/AegisBox/compare/v1.2.0...v1.3.0
[1.2.0]: https://github.com/BeingNoAbility/AegisBox/compare/v1.1.4...v1.2.0
[1.1.4]: https://github.com/BeingNoAbility/AegisBox/compare/v1.1.3...v1.1.4
[1.1.3]: https://github.com/BeingNoAbility/AegisBox/compare/v1.1.2...v1.1.3
[1.1.2]: https://github.com/BeingNoAbility/AegisBox/compare/v1.1.1...v1.1.2
[1.1.1]: https://github.com/BeingNoAbility/AegisBox/compare/v1.1.0...v1.1.1
[1.1.0]: https://github.com/BeingNoAbility/AegisBox/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.0.0
