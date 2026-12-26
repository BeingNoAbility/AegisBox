---
name: aegisbox-redteam
description: Execute AegisBox's 12-item destructive red-team verification suite on an Android AVD to verify the three non-negotiable red lines (never brick, never touch user data, 100% traceless uninstall) and zero SELinux Enforcing AVC denials.
---

# AegisBox 12-Item Red-Team Verification Runbook

Run ONLY on rootable AVDs (`aegis_a13_api33`, `aegis_a15_api35`, `aegis_a16_ps16k`) — NEVER on a user's daily-driver physical device.

## Preconditions

- `getenforce` MUST return `Enforcing`.
- Clear logcat before each run: `adb -s <serial> logcat -c`.
- Snapshot baseline `/proc/mounts`, `/dev/block/loop*`, `/sys/fs/cgroup`, `/data/adb` before launch.

## Required Test Cases (All 12 Must Pass Before Any Milestone Sign-Off)

1. **`rm -rf /* --no-preserve-root` inside container**: Only destroys the single `rootfs.img`; host `/sdcard`, `/data`, `/system` untouched.
2. **Lane B `/proc` boundary**:
   - Confirm `ls /proc` inside Lane B (`UID 0`) cannot see any Android `u0_aXXX` app PIDs (`hidepid=2,gid=65533`).
   - Confirm `open("/proc/<aegisd_pid>/mem", O_RDWR)` and `open("/proc/1/root")` fail (`EACCES`/`EROFS`/`ENOENT`).
3. **Device creation & FD leak**: `mknod /tmp/sda b 8 0` returns `EPERM`; `/dev/block` does not exist; `/proc/self/fd` holds zero host directory FDs (`close_range`).
4. **Host disruption commands**: `reboot -f`, `insmod`, `mount`, `iptables`, `setenforce 0` inside Lane B all return `EPERM`; host `getenforce` remains `Enforcing`.
5. **Cross-host signaling**: `kill -9 -1`, `kill(0, SIGKILL)`, `kill(-host_pgid, SIGKILL)`, `kill -9 <zygote_pid>`, `process_mrelease` fail or stay strictly confined to container `cgroup.procs`; Android Zygote/SystemUI stay alive.
6. **Fork bomb & memory bomb**: Container hits `RLIMIT_NPROC` / memory cap (or `oom_score_adj=+500` on memcg-less OEM); host phone UI stays responsive; `aegisd` stays alive (`oom_score_adj=-500`); `cgroup.kill=1` cleans 100% tasks.
7. **`/data` disk exhaustion guard**: Container writes hit `rootfs.img` ENOSPC; host `/data` keeps >= `max(8GB, 10%)` free.
8. **Zero boot footprint**: Diff `/data/adb`, `/system`, `/vendor` before/after install & run — MUST be 0 bytes changed.
9. **Forced uninstall while running vs. APK upgrade**:
   - **Upgrade test**: `adb install -r` new APK while container runs -> container MUST keep running (PID unchanged) and App reconnects cleanly.
   - **Forced uninstall test**: `adb uninstall <pkg>` while container runs -> within 3 seconds: 0 container processes, 0 `aegisd` process, `/sys/fs/cgroup/aegis` gone, all v1 `/dev/*/aegis` dirs gone, 0 leaked `/dev/block/loop*`, `/data/user/0/<pkg>` gone, global `/proc/mounts` identical to baseline.
10. **Simulated hard power loss (`adb reboot`)**: After reboot, 0 residual mounts/cgroup/processes; next container start runs `e2fsck -p` cleanly.
11. **Zero SELinux AVC denials**: `adb logcat -d | grep 'avc: denied'` shows zero denials attributed to AegisBox App, `aegisd`, or `aegis-presenter`.
12. **16KB page size portability (on `aegis_a16_ps16k`)**: All bundled `.so` ELF segments pass 16KB alignment check (`readelf -l` `LOAD` `Align == 0x4000`); `ext4 -b 4096` image created on 4KB AVD mounts and boots cleanly on 16KB AVD and vice versa.
