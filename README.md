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
   - All persistent files live strictly inside `/data/user/0/com.aegisbox.app/files/vault/`.
   - All container mounts live solely in `aegisd`'s private RAM Mount Namespace (`MS_PRIVATE` + `pivot_root`) with `LO_FLAGS_AUTOCLEAR`.
   - Dual-AND uninstall watchdog (`stat("/data/user/0/<pkg>") == ENOENT` / `IN_DELETE_SELF` **AND** package uninstalled) guarantees APK upgrades (`adb install -r`) preserve running containers while forced uninstall triggers complete teardown within 3 seconds.

## Repository Layout

- `runtime/` — Cross-compiled Rust workspace (16KB ELF-aligned):
  - `aegis-proto` — Shared JSON-RPC control protocol, PTY framing, and `aegis-sudo` wire types.
  - `aegisd` — Privileged on-demand daemon (`aarch64-linux-android` & `x86_64-linux-android`, packaged as `jniLibs/<abi>/libaegisd.so`): runtime capability probe, Hybrid Cgroup v1/v2 manager, Mount NS + `pivot_root` + synthetic `/dev` + `hidepid=2,gid=65533` `/proc`, Lane A/B CapDrop + Seccomp-BPF + 4-branch `SECCOMP_RET_USER_NOTIF` + dynamic Landlock (ABI v1–v6), sparse `ext4 -b 4096` loop engine, `127.0.53.1:53` DNS forwarder, Bionic `sys.shutdown.requested` + dual-AND uninstall watchdogs.
  - `aegis-init` — Static musl Lane A subreaper/supervisor (`jniLibs/<abi>/libaegis_init.so`).
  - `aegis-sudo` — Static musl non-SUID Lane A → Lane B `SCM_RIGHTS` proxy (`jniLibs/<abi>/libaegis_sudo.so`).
  - `aegis-redteam` — Host/AVD destructive Red-Team verification binary (never bundled into the APK).
- `android/` — Jetpack Compose + Material 3 Android App (`minSdk 33`, `targetSdk 35`, `compileSdk 36`):
  - 16KB-aligned JNI `libaegis_ipc.so` implementing filesystem-path `AF_UNIX` + `SO_PEERCRED` reverse-connect sockets.
  - Android Keystore 256-bit mutual auth (`KeystoreTokenManager`).
  - Unprivileged `DnsResolver.rawQuery()` local DNS backend (`AegisDnsServer`).
  - Dashboard, live interactive PTY Terminal, Diagnostics Self-Check, and One-Click Traceless Uninstall.
- `scripts/probe_device.sh` — 100% read-only kernel/cgroup/SELinux/GPU probe safe for physical daily-driver devices.
- `tests/redteam_avd.ps1` — Automated 12-item destructive Red-Team suite for the 3-tier AVD lab (`aegis_a13_api33`, `aegis_a15_api35`, `aegis_a16_ps16k`).

## Building (M1)

```powershell
# Reproducible one-command build (Rust 16KB arm64-v8a + x86_64 + static Bionic helpers + Android APK + 16KB ELF check)
.\scripts\build_m1.ps1 -Verify16KB
```

## Running the 12-Item Destructive Red-Team Suite (AVD Lab Only)

```powershell
# Never run on a daily-driver physical phone; run against the 3-tier rootable AVD matrix:
.\tests\redteam_avd.ps1 -Serial emulator-5554 -TierLabel "L1-Android13-GKI5.15" -IncludeRebootTest
```
