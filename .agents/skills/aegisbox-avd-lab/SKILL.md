---
name: aegisbox-avd-lab
description: Manage, boot, root, inspect, and screen-record AegisBox's 3-tier Android Emulator (AVD) test matrix (Android 13 API 33 GKI 5.15 L1, Android 15 API 35 GKI 6.6 L2, Android 16 API 36 16KB GKI 6.12 L3) safely on Windows without touching the user's daily-driver phone.
---

# AegisBox AVD Test Lab Runbook

## 3-Tier Rootable AVD Matrix

Always test on `google_apis` (userdebug, supports `adb root`) AVDs — never `google_apis_playstore` (production build without `adb root`):

| AVD Name | System Image | Kernel / Tier Covered | Key Verification Target |
| :--- | :--- | :--- | :--- |
| `aegis_a13_api33` | `system-images/android-33/google_apis/x86_64` | Android 13 / GKI 5.15 (`CONFIG_SECURITY_LANDLOCK=n`, **L1**, mirrors RedMagic 8S Pro) | Hybrid Cgroup v1/v2, `hidepid=2,gid=65533`, `SECCOMP_RET_USER_NOTIF`, RO procfs + static host UID 0 mask |
| `aegis_a15_api35` | `system-images/android-35/google_apis/x86_64` | Android 15 / GKI 6.6.50 (Note: stock AOSP goldfish kernel has `CONFIG_SECURITY_LANDLOCK=n` -> exercises **L1** fallback on API 35) | SELinux `Enforcing` reverse socket + AHB swapchain, Android 15 API 35 compatibility (L2 Landlock requires a Landlock-enabled GKI 6.1–6.6 kernel) |
| `aegis_a16_ps16k` | `system-images/android-36/google_apis_ps16k/x86_64` | Android 16 / GKI 6.6.66 **16KB Page Size** (Note: stock AOSP goldfish kernel has `CONFIG_SECURITY_LANDLOCK=n` -> exercises **L1 + 16KB**) | 16KB ELF alignment, static 16KB Bionic helpers, `ext4 -b 4096` portability, OverlayFS `override_creds=on` (L3 Landlock v6 requires a Landlock-enabled GKI 6.12+ kernel) |

## Starting & Stopping AVDs (Headless CI or Visible GPU)

- List running devices first: `adb devices -l` and `android emulator list`.
- Start with hardware GPU as a persistent daemon (`run_command` with `IsDaemon: true`, otherwise Windows Job Object terminates the emulator when the command exits!):
  ```powershell
  C:\Workspace\android-sdk\emulator\emulator.exe -avd aegis_a13_api33 -gpu host -no-boot-anim -memory 4096 -cores 4
  ```
  *(Note: `ANDROID_AVD_HOME` is `C:\Workspace\android-avd`; all 3 AVDs have matching `.ini` files synced to both `C:\Workspace\android-avd` and `%USERPROFILE%\.android\avd` so both `emulator.exe` and `android` CLI see them.)*
- Wait for boot & verify `adb root` + `Enforcing`:
  ```powershell
  adb -s <serial> wait-for-device
  adb -s <serial> shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done'
  adb -s <serial> root
  adb -s <serial> shell 'uname -a; getenforce; getconf PAGESIZE'
  ```
- **IMPORTANT**: Keep SELinux `Enforcing`! Never run `setenforce 0` in tests — AegisBox must pass with `getenforce == Enforcing` and zero AVC denials (`adb logcat -d | Select-String 'avc: denied'`).

## Simulating KernelSU `u:r:su:s0` on `userdebug` AVD

- `google_apis` AVDs have `adb root` and `/system/xbin/su` (running in `u:r:su:s0`, which is permissive on `userdebug` just like KernelSU's `ksu_permissive`!).
- Always verify context before running daemon tests: `adb -s <serial> shell su 0 id -Z`.
- Test App -> `su` launch path as the real unprivileged `u:r:untrusted_app` UID, NOT via `adb shell` alone, so SELinux `connectto` and `tclass=fd` rules are authentically exercised.

## Visual Inspection (Prefer Short Video Recording Over Blind Static Screenshots)

When verifying UI flows, desktop rendering, frame pacing, or animations:
1. Record a short MP4 directly on the AVD (e.g., 5–15 seconds):
   ```powershell
   adb -s <serial> shell screenrecord --time-limit 10 --bit-rate 4000000 /data/local/tmp/demo.mp4
   adb -s <serial> pull /data/local/tmp/demo.mp4 "$env:TEMP\aegis_demo.mp4"
   adb -s <serial> shell rm -f /data/local/tmp/demo.mp4
   ```
2. Inspect `$env:TEMP\aegis_demo.mp4` using `read_file` with `VideoOptions` (`FPS: 1` or `2`, `MediaResolution: "medium"`).
3. For exact UI tree / click bounds, combine with `android layout --device <serial> --pretty` or `android screen capture`.
