# AegisBox — Project Engineering Rules (`GEMINI.md`)

> Single source of truth for all agents working in `c:\Users\Agent\Documents\LinuxOnAndroid`.  
> Architecture specification: `docs/ARCHITECTURE.md` (originated from `proposals/converged.md`, Final v1.0).

## 1. Product Identity & Platform Baseline

- **Project**: **AegisBox** — Zero-kernel-invasion, hardened native Linux host platform for KernelSU-rooted Android.
- **Target baseline**: Stock OEM Android GKI **5.15 to 6.12+** (**Android 13 / API 33** through **Android 16/17+ / API 36+**; note GRF devices like RedMagic 8S Pro `NX729J` run **Android 15 / SDK 35 on GKI `5.15.167-android13-8`** — ALWAYS probe kernel features dynamically at runtime, NEVER infer kernel capabilities like Landlock from `Build.VERSION.SDK_INT`), brand-agnostic, ARM64 production + x86_64 AVD development/testing.
- **Development safety rule**: The user's RedMagic 8S Pro is a **daily-driver phone**. Never run unverified mutating experiments on a physical device. All development, integration tests, and destructive red-team tests MUST run first on our rootable Android Emulator (AVD) lab (`aegis_a13_api33`, `aegis_a15_api35`, `aegis_a16_ps16k`). Physical devices only receive audited read-only probes (`scripts/probe_device.sh`) until a milestone passes all 12 red-team tests on AVDs.

## 2. Three Non-Negotiable Product Red Lines

1. **Thorough isolation, never brick**:
   - Zero `/system`, `/vendor`, `/boot` changes.
   - Zero `/data/adb/modules` files, zero KernelSU boot scripts (`post-fs-data.sh`, `service.sh`, `boot-completed.d`), zero third-party `.ko` LKM injection, zero `sepolicy.rule` patches.
   - Global SELinux MUST remain **`Enforcing`** at all times.
   - Only launch `aegisd` on-demand via standard `su` + KernelSU App Profile (never hardcode KernelSU / KernelSU-Next / SukiSU private `ioctl`s).
2. **Never touch user data or disrupt daily Android use**:
   - App manifest MUST NOT request `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*`, or `READ_EXTERNAL_STORAGE`.
   - Containers MUST NOT bind-mount `/sdcard`, `/storage/emulated/0`, or `/data/media/0` by default.
   - Never mutate global Android `settings`, `device_config`, `iptables`, or `/etc/hosts`.
   - Container ordinary user UID MUST be **`60000 + inst_id`** (never `UID 1000`, which collides with Android `AID_SYSTEM`).
3. **100% traceless uninstall (including forced uninstall while running)**:
   - Every persistent file lives strictly inside `/data/user/0/<pkg>/files/vault/` and is created by the unprivileged Android App process so it carries native App UID/GID and `app_data_file` MCS SELinux context.
   - All container mounts live ONLY inside `aegisd`'s private RAM Mount Namespace (`MS_PRIVATE` + `pivot_root`) with `LO_FLAGS_AUTOCLEAR`.
   - Uninstall watchdog MUST use a **dual-AND condition** (`stat("/data/user/0/<pkg>") == ENOENT` or `IN_DELETE_SELF` **AND** package confirmed uninstalled) so APK upgrade/reinstall NEVER kills a running container.

## 3. Hard-Won Kernel, SELinux, Storage & Graphics Invariants (Do Not Regress)

1. **Cross-compilation targets & 16KB page size**:
   - Host privileged daemon (`aegisd`) and presenter (`aegis-presenter`): compile with Android NDK r28+ target **`aarch64-linux-android`** (and `x86_64-linux-android` for AVD), dynamically linked to device `/system/lib64/libc.so` (so `__system_property_wait("sys.shutdown.requested")` works natively) with 16KB ELF alignment (`-Wl,-z,max-page-size=16384`).
   - Guest helpers (`aegis-init`, `aegis-sudo`): compile 100% statically with Android NDK Bionic (`aarch64-linux-android` & `x86_64-linux-android` + `-C target-feature=+crt-static -C link-arg=-static` + `libclang_rt.builtins-*-android.a` + `-Wl,-z,max-page-size=16384`). Live-verified on Android 16 16KB `x86_64` AVD (`PAGESIZE=16384`): upstream `x86_64-unknown-linux-musl` hardcodes `PAGE_SIZE=4096` and segfaults on 16KB kernels, whereas static 16KB Bionic has zero `.so` dependencies and runs identically inside any Linux distro across 4KB and 16KB kernels!
   - Package `aegisd` and `aegis-presenter` inside APK `jniLibs/<abi>/lib*.so` (`useLegacyPackaging = true`) so they execute from read-only `nativeLibraryDir` and vanish on uninstall.
   - `aegisd` and `aegis-presenter` MUST call **`prctl(PR_SET_DUMPABLE, 0)`** on startup; `aegisd` keeps protected `oom_score_adj = -500`.
2. **SELinux `Enforcing` zero-AVC IPC & zero-copy presentation**:
   - Reverse connect: unprivileged App (`untrusted_app`) ALWAYS creates and listens on filesystem-path Unix sockets inside `/data/user/0/<pkg>/cache/run/ct_<id>/` (never abstract `@...` sockets). Privileged root-domain processes (`u:r:ksu:s0` on KernelSU, `u:r:su:s0` on AOSP `userdebug` AVD — never hardcode a single SELinux label string!) connect inward; `aegisd` authenticates with `SO_PEERCRED` + 256-bit Keystore token.
   - Never pass root-domain-owned (`u:r:ksu:s0` / `u:r:su:s0`) `DMA-BUF`, `memfd`, or `sync_file` FDs to `untrusted_app` over `SCM_RIGHTS` (causes `avc: denied { use } tclass=fd`). App allocates triple-buffered `AHardwareBuffer` swapchain and sends handles via `AHardwareBuffer_sendHandleToUnixSocket()` to `aegis-presenter`; `aegis-presenter` waits `vkWaitForFences`/`sync_wait` inside the privileged domain and sends only 8-byte `FrameReady{buffer_idx, seq}` so App calls `ASurfaceTransaction_setBuffer(..., acquireFenceFd = -1)`.
3. **Dual execution lanes & `/proc` hardening**:
   - **Lane A** (`UID 60000+inst_id`, default desktop/CLI): `setsid()`, permanent CapDrop (including `CAP_KILL`, `CAP_SYS_PTRACE`, `CAP_SYS_ADMIN`, `CAP_DAC_OVERRIDE`), `PR_SET_NO_NEW_PRIVS`, static BPF only (zero `USER_NOTIF` overhead; DO NOT static-block `sched_setaffinity`/`prlimit64` `pid != 0` so multi-threaded apps like Chromium/JVM/FFmpeg work).
   - **Lane B** (`UID 0`, spawned on-demand via non-SUID `aegis-sudo` socket proxy): `setsid()`, `close_range(3, ~0U, 0)`, permanent CapDrop of host-dangerous caps, `PR_SET_NO_NEW_PRIVS`.
   - **Procfs mount**: ALWAYS mount independent per-superblock procfs with **`hidepid=2,gid=65533,nosuid,nodev,noexec`** (explicit non-zero unused `gid` prevents `UID 0 / GID 0` from silently bypassing `hidepid=2` in `fs/proc/base.c`).
   - **L3 (GKI 6.12+, Landlock ABI >= 6)**: Single `aegis-anchor` applies Landlock with dynamic `readdir("/") \ {"proc", "sys"}` RW rules (`/` gets read/refer only, `/proc` and `/sys` strictly 0 write permission to block `/proc/*/mem`) + `LANDLOCK_SCOPE_SIGNAL` + `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`; static BPF blocks `prlimit64`/`sched_set*` `pid != 0`.
   - **L2 (GKI 6.1–6.6, Landlock ABI 1–5)**: `aegisd` spawns Lane B via `setns`, applies dynamic Landlock FS rules (`/proc` 0 write) + 4-branch `SECCOMP_RET_USER_NOTIF` (`kill` handling `>0`, `0`, `-1`, `<-1` never continuing raw negative PGID; `tgkill` checking `tgid` + `NOTIF_ID_VALID` without Linux 6.9 `PIDFD_THREAD`; `rt_sigqueueinfo`/`rt_tgsigqueueinfo`; `prlimit64`/`sched_set*`).
   - **L1 (GKI 5.15, Android 13)**: NO full FUSE `/proc` (breaks `S_IFIFO`/pipes/ioctls). Mount read-only native `procfs` (`ro,hidepid=2,gid=65533`) + static bind-mask of host core `UID 0` PID dirs + 4-branch `USER_NOTIF`.
   - Static BPF on BOTH lanes blocks `reboot`, `kexec_load`, `init_module`, `finit_module`, `mount`, `umount2`, `pivot_root`, `setns`, `swapon`, `bpf`, `io_uring_setup`, `mknod` (`S_IFBLK`/`S_IFCHR`), `process_mrelease`, `process_madvise`, `kcmp`, `move_pages`, `userfaultfd`.
4. **Hybrid Cgroup v1/v2 & OOM protection**:
   - Always use cgroup v2 `/sys/fs/cgroup/aegis/inst_<id>/` for `cgroup.procs`, `cgroup.freeze`, `cgroup.kill`, and Phantom Process Killer immunity.
   - Dynamically probe `/proc/mounts` for `cpuset`, `cpu`, and `memory` (v2 vs v1 `/dev/cpuset`, `/dev/cpuctl`, `/dev/memcg`).
   - When creating v1 `/dev/cpuset/aegis/inst_<id>`, check whether `/dev/cpuset` is mounted with `noprefix` (live-verified on Android 13 GKI 5.15: files are named `cpus` and `mems`, NOT `cpuset.cpus`/`cpuset.mems`!) and ALWAYS copy parent `cpus`/`mems` (or `cpuset.cpus`/`cpuset.mems`) BEFORE writing any PID (otherwise `-ENOSPC`).
   - Live-verified on Android 13 GKI `5.15.119-android13-8`: `CONFIG_UTS_NS=y`, `CONFIG_NET_NS=y`, `CONFIG_VETH=y`, `CONFIG_BINFMT_MISC=y` ARE enabled in stock GKI (while `PID_NS`, `SYSVIPC`, `USER_NS`, `CGROUP_PIDS`, `SECURITY_LANDLOCK`, `SECURITY_YAMA`, `BTRFS_FS` are `not set`). Container runtime should dynamically probe `unshare(CLONE_NEWUTS)` for isolated hostnames!
   - Memory 3-tier fallback: v2 `memory.max` -> v1 `/dev/memcg` -> guest-only `oom_score_adj = +500` + `aegisd` RSS monitor (keep `aegisd` at `-500`).
5. **Storage & Networking**:
   - Sparse `ext4` images formatted uniformly with **`-b 4096`** (cross-4KB/16KB portability). **NEVER enable `LO_FLAGS_DIRECT_IO` on sparse `fscrypt` images**; use buffered I/O + `data=ordered,barrier=1` + `e2fsck -p` + `fstrim` hole-punching + `max(8GB, 10%)` host `/data` reserve.
   - **SELinux `Enforcing` loop `kworker` vs `installd` intersection (live-verified on AOSP Android 13/15/16)**: Linux loop I/O executes in `kworker` (`u:r:kernel:s0`), which stock AOSP `plat_sepolicy.cil` denies `{ write }` on `app_data_file` (`EIO`), while allowing BOTH `(allow kernel media_rw_data_file (file create_file_perms))` AND `(allow installd media_rw_data_file (file (getattr unlink)))`. Therefore `aegisd` labels `rootfs.img` `u:object_r:media_rw_data_file:s0` right before `LOOP_SET_FD` (while all parent dirs under `/data/user/0/<pkg>/files/vault/` stay `0700` App-UID + `app_data_file` MCS so no other app can traverse) and restores the parent dir's `app_data_file` MCS label on clean unmount. Zero `sepolicy.rule` patches, zero AVC denials, 100% traceless uninstall even after crash or forced uninstall while running!
   - DNS: `aegisd` binds **`127.0.53.1:53`** (satisfies glibc port 53 without colliding with Clash/AdGuard on `127.0.0.1:53`) and forwards to App's `DnsResolver`.
6. **Graphics Scope Discipline (v1.0)**:
   - Track 1 (Adreno): Turnip KGSL + Zink (whitelist `/dev/kgsl-3d0`, `/dev/dma_heap/system`, and `/dev/dma_heap/qcom,system` when present); `aegis-presenter` blits `DMA-BUF -> App AHB` via Turnip (with `XShmAttachFd` fallback).
   - Track 2 (Brand-agnostic): single upstream **`virglrenderer`** stack (Venus AHB direct-to-App-AHB + VirGL/ANGLE fallback). Do NOT maintain parallel custom Vulkan proxies or in-tree `PanVK-kbase`.
   - Out of scope for v1.0 (reserved interfaces only): custom Wayland compositor, `AvfBackend`, `AMediaCodec` bridge, `Box64`/`FEX`.

## 4. Verification & Toolchain Discipline

- Verify all empirical kernel/Android/GPU claims against live docs or live AVD execution — never guess from memory.
- For visual verification of emulator UI or desktop rendering, prefer short `adb shell screenrecord` MP4 videos inspected with `read_file` (video mode) or `android layout` + `android screen capture`, rather than guessing from text logs alone.
- Host environment paths: `ANDROID_HOME=C:\Workspace\android-sdk`, `ANDROID_NDK_HOME=C:\Workspace\android-sdk\ndk\28.2.13676358`, `android` CLI at `C:\Users\Agent\AppData\AndroidCLI\android.exe`, Rust toolchain at `C:\Users\Agent\.cargo\bin`, JDK 21 in `JAVA_HOME`.
