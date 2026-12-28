# Changelog

All notable changes to **AegisBox** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-28

### Highlights
- **Zero-Kernel-Invasion Isolation**: Runs native Linux distributions and OCI containers on KernelSU-rooted Android 13–16+ (GKI 5.15–6.12+) with zero `/system`/`/vendor`/`/boot` modifications, zero `/data/adb/modules` files, zero boot scripts, and SELinux strictly `Enforcing` (`0 AVC` denials).
- **Zero Personal Data Access & Traceless Uninstall**: Declares zero storage permissions, never mounts `/sdcard` by default, and tears down all running processes, mounts, loop devices, and cgroups cleanly on forced uninstall while preserving running hosts across normal APK upgrades.
- **16 KB Page Size Ready**: Full 16 KB ELF alignment across all native binaries (Rust `aegisd`, static 16 KB Bionic `aegis-init`/`aegis-sudo`/`aegis-oci`, zero-`libc` `libaegis_sysvshm.so`, C++20 `aegis-presenter`, `virglrenderer`, headless `Xlorie`, and JNI libraries) with cross-4 KB/16 KB sparse `ext4 -b 4096` images.
- **Multi-Distro Linux Hosts & Checkpoints**: One-tap SHA-256-verified installation of Ubuntu 24.04.5 LTS, Debian 13 Trixie, Debian 12 Bookworm, Alpine Linux 3.21, and Arch Linux; custom tarball import; single-layer OverlayFS checkpoints with 1-second rollback & cold commit; streaming `.abox` sparse `tar.zst` SAF backup & restore.
- **Native OCI / Docker Container Engine (No `dockerd`)**: HTTPS registry pull with mirrors & Android Keystore credentials/secrets, offline `docker save` / `oci-archive` import, persistent ext4 volumes, TCP/UDP port mapping, isolated private-NetNS `aegis0` TUN + `smoltcp` networking, multi-service `compose.yaml` Pod deployment, unified `HEALTHCHECK`, crash-loop-protected restart policies, and optional `aegis-oci` control CLI.
- **Workstation & Hardware-Accelerated Graphics**: Multi-tab `termlib` terminal, process-isolated 60/120 Hz headless `Xlorie` + zero-copy Vulkan triple-buffered `AHardwareBuffer` presenter, Track 1 Adreno Turnip+Zink / Track 2 upstream `virglrenderer` / Track 3 CPU rendering, read-only external Linux Vulkan driver slot, low-latency AAudio bridge, and USB-C DP Alt Mode external display support.
- **Appliance-Grade Material 3 UI**: Calm Precision Light & Dark dual themes, full English & Simplified Chinese localization, distribution product flavors (`github` / `standard`) with `.debug` coexistence, and L3+ adaptive/monochrome/status-bar icons.
