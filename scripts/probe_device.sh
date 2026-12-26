#!/system/bin/sh
# ==============================================================================
# AegisBox Strictly Read-Only Device Diagnostic Probe (v1.0)
# ==============================================================================
# SAFETY GUARANTEE:
#   - 100% READ-ONLY. Writes ZERO files to disk, modifies ZERO settings,
#     performs ZERO mounts, loads ZERO modules, changes ZERO permissions.
#   - Safe to audit line-by-line and run on a daily-driver phone (e.g. RedMagic 8S Pro)
#     either unprivileged (adb shell) or via KernelSU su for /proc/config.gz & cgroups.
# ==============================================================================

set +e

section() {
    echo ""
    echo "================ $1 ================"
}

section "1. DEVICE & ANDROID BASELINE"
echo "Model:          $(getprop ro.product.model)"
echo "Brand/Device:   $(getprop ro.product.brand) / $(getprop ro.product.device)"
echo "Hardware/SoC:   $(getprop ro.hardware) / $(getprop ro.soc.model)"
echo "Android Ver:    $(getprop ro.build.version.release) (SDK $(getprop ro.build.version.sdk))"
echo "ABI List:       $(getprop ro.product.cpu.abilist)"
echo "Kernel:         $(uname -a)"
echo "Page Size:      $(getconf PAGESIZE 2>/dev/null || echo unknown)"
echo "SELinux:        $(getenforce 2>/dev/null || echo unknown)"
echo "Current ID:     $(id)"
echo "Current Label:  $(id -Z 2>/dev/null || cat /proc/self/attr/current 2>/dev/null)"

section "2. ROOT / KERNELSU DETECTION (READ-ONLY)"
for p in /system/bin/su /system/xbin/su /vendor/bin/su /data/adb/ksud; do
    if [ -e "$p" ]; then
        echo "EXISTS: $p"
    fi
done
if [ -r /proc/kallsyms ]; then
    echo "kallsyms readable: yes"
else
    echo "kallsyms readable: no (normal)"
fi
if [ -d /data/adb/ksu ]; then
    echo "/data/adb/ksu: exists"
fi

section "3. KERNEL CONFIG (/proc/config.gz)"
if [ -r /proc/config.gz ]; then
    zcat /proc/config.gz | grep -E '^(# )?CONFIG_(NAMESPACES|PID_NS|IPC_NS|UTS_NS|NET_NS|USER_NS|SYSVIPC|CGROUPS|MEMCG|CPUSETS|CGROUP_FREEZER|CGROUP_PIDS|SECCOMP|SECCOMP_FILTER|SECURITY_LANDLOCK|SECURITY_YAMA|BLK_DEV_LOOP|EXT4_FS|F2FS_FS|EROFS_FS|OVERLAY_FS|FUSE_FS|BTRFS_FS|BINFMT_MISC|VETH|ANDROID_PARANOID_NETWORK|ARM64_16K_PAGES|MODULE_SIG_PROTECT|DM_SNAPSHOT)(=| is not set)' | sort
else
    echo "/proc/config.gz not readable (run with su if you want kernel flags, or check kernel features below)"
fi

section "4. FILESYSTEMS & BLOCK / LOOP SUPPORT"
echo "--- /proc/filesystems (filtered) ---"
grep -E '(ext4|f2fs|erofs|overlay|fuse|tmpfs|devpts|cgroup|binfmt_misc|btrfs)' /proc/filesystems 2>/dev/null
echo "--- /dev/loop-control & loop count ---"
ls -la /dev/loop-control 2>/dev/null || echo "loop-control not visible"
echo "Existing /dev/block/loop* count: $(ls /dev/block/loop* 2>/dev/null | wc -l)"
echo "--- /data mount info ---"
grep ' /data ' /proc/mounts 2>/dev/null | head -n 5
echo "--- /data free space ---"
df -h /data 2>/dev/null

section "5. HYBRID CGROUP v1 / v2 LAYOUT"
echo "--- Cgroup mounts in /proc/mounts ---"
grep 'cgroup' /proc/mounts 2>/dev/null
echo "--- /proc/cgroups ---"
cat /proc/cgroups 2>/dev/null
echo "--- /sys/fs/cgroup files & controllers ---"
ls -la /sys/fs/cgroup 2>/dev/null | head -n 30
echo "v2 controllers:      $(cat /sys/fs/cgroup/cgroup.controllers 2>/dev/null || echo N/A)"
echo "v2 subtree_control:  $(cat /sys/fs/cgroup/cgroup.subtree_control 2>/dev/null || echo N/A)"
echo "v2 root procs count: $(wc -l < /sys/fs/cgroup/cgroup.procs 2>/dev/null || echo N/A)"
for d in /dev/memcg /dev/cpuset /dev/cpuctl /dev/blkio; do
    if [ -d "$d" ]; then
        echo "v1 dir exists: $d (cpus=$(cat $d/cpuset.cpus 2>/dev/null || cat $d/cpus 2>/dev/null || echo -), mems=$(cat $d/cpuset.mems 2>/dev/null || cat $d/mems 2>/dev/null || echo -))"
    fi
done

section "6. LANDLOCK / SECCOMP / PROCFS / AVF"
echo "LSM list: $(cat /sys/kernel/security/lsm 2>/dev/null || echo unreadable)"
grep -E '^(Seccomp|Seccomp_filters|CapBnd|NoNewPrivs):' /proc/self/status 2>/dev/null
echo "--- /proc mount options ---"
grep ' /proc ' /proc/mounts 2>/dev/null | head -n 3
echo "--- AVF / KVM / Gunyah nodes ---"
for n in /dev/kvm /dev/gunyah /apex/com.android.virt/bin/vm; do
    if [ -e "$n" ]; then echo "EXISTS: $n"; else echo "ABSENT: $n"; fi
done
if [ -x /apex/com.android.virt/bin/vm ]; then
    /apex/com.android.virt/bin/vm info 2>&1 | head -n 10
fi

section "7. GPU / VULKAN / DMA-BUF NODES"
echo "EGL/GLES Renderer prop: $(getprop ro.hardware.egl) / $(getprop ro.hardware.vulkan)"
for g in /dev/kgsl-3d0 /dev/mali0 /dev/dma_heap/system /dev/dma_heap/qcom,system /dev/ion /dev/ashmem; do
    if [ -e "$g" ]; then
        ls -laZ "$g" 2>/dev/null || ls -la "$g"
    else
        echo "ABSENT: $g"
    fi
done
echo "--- Vendor Vulkan HALs ---"
ls -la /vendor/lib64/hw/vulkan*.so /system/lib64/libvulkan.so 2>/dev/null
echo "--- Display / External DP ---"
dumpsys display 2>/dev/null | grep -E '(mBaseDisplayInfo|DisplayDeviceInfo|DisplayMode)' | head -n 8

section "8. NETWORK & VPN SUMMARY (READ-ONLY)"
ip rule list 2>/dev/null | head -n 20
echo "Done. Zero files written, zero settings modified."
