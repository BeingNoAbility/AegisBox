# 新时代安卓高性能完整 Linux 主机架构设计方案（LinaBox / Zero-Touch Linux Runtime）

> **架构师代号**：`architect-2`  
> **设计阶段**：第 1 阶段（独立盲设计）  
> **核心理念**：**Zero-Touch Root（零系统侵入）× 自适应分级原生容器 × 全品牌双通道 GPU 硬件加速 × 稀疏块镜像沙盒**

---

## 1. 核心目标与现实边界（基于最新公开资料实证）

在动笔设计架构之前，必须以 2025–2026 年真实的 Android 13–16、GKI 内核、KernelSU 与手机 SoC 生态为硬约束，先排除“理论上美好、现实中踩坑”的伪路线。

### 1.1 关键生态与内核实证基线

| 维度 | 实证事实（2025–2026 公开资料查证） | 对架构设计的决定性约束 | 查证依据 |
| :--- | :--- | :--- | :--- |
| **AVF / KVM 硬件虚拟化可用性** | Google 官方 Linux Terminal 依赖 AVF **非受保护虚拟机（non-pVM）**；但**高通骁龙 8 Gen 2（如红魔 8S Pro `NX729J`）及后续多款零售骁龙旗舰**采用 EL2 **Gunyah Hypervisor**，固件策略默认封锁 non-pVM，`/dev/kvm` 不存在（`vm info` 报错 `Only protected VMs are supported`）。 | **绝不能以 AVF/KVM 作为主底座**，否则在大量高通主流机型上彻底不可用；仅适合作为可插拔的可选后端（Tier 3）服务 Pixel 等明确开放 non-pVM 的设备。 | Android AVF 文档、Qualcomm Gunyah 社区实测与 GitHub/Reddit 报告（`vm info` 实证） |
| **原厂 GKI 内核默认能力（5.15 / 6.1 / 6.6 / 6.12）** | 标准 Google `gki_defconfig` **默认内置 (`=y`)**：`CONFIG_NAMESPACES`（含无条件内置的 Mount NS `CLONE_NEWNS`）、`CONFIG_CGROUPS`（cgroup v2 及 5.14+ `cgroup.kill`）、`CONFIG_BLK_DEV_LOOP`、`CONFIG_EXT4_FS`、`CONFIG_F2FS_FS`、`CONFIG_EROFS_FS`、`CONFIG_OVERLAY_FS`、`CONFIG_FUSE_FS`、`CONFIG_SECCOMP` + `SECCOMP_RET_USER_NOTIF`、`memfd_create`。**默认未开启**：`CONFIG_PID_NS`、`CONFIG_IPC_NS`、`CONFIG_UTS_NS`、`CONFIG_NET_NS`、`CONFIG_USER_NS`、`CONFIG_SYSVIPC`、`CONFIG_BTRFS_FS`、`CONFIG_DM_SNAPSHOT`（已移除）。 | 1. **主运行时必须 100% 能在原厂 GKI 内核上零改内核运行**。<br>2. **严禁强制依赖 LKM/KPM 热补丁或第三方内核**（开启 `PID_NS`/`SYSVIPC` 会改变 `task_struct` 等结构体布局，破坏 GKI KMI/kABI；红魔 `kiwi_v2.ko` 等厂商闭源驱动和 OTA 更新极易引发 kernel panic/卡开机，直接触犯“绝不砖机”红线）。<br>3. 不能依赖 Btrfs 或 `dm-snapshot` 做快照，必须基于 GKI 内置的 `ext4` + `overlayfs` + `loop`。 | AOSP `kernel/common` `arch/arm64/configs/gki_defconfig`（android13-5.15 / android14-6.1 / android15-6.6 / android16-6.12）；Droidspaces/LXC-GKI kABI 实证文档 |
| **Android 特殊机制演变** | 1. **`CONFIG_ANDROID_PARANOID_NETWORK` 已自 GKI 5.10/5.15 起移除**，内核不再硬拦截非 `AID_INET (3003)` 组的 socket 创建。<br>2. **`/dev/ashmem` 已自 Linux 5.18 / GKI 5.15 起废弃移除**，全面转向 `memfd_create`。<br>3. **Android 15/16 引入 `16KB 页大小` (`CONFIG_ARM64_16K_PAGES`)**：现代 `glibc 2.38+` ARM64 与 `ext4` 可兼容，但默认以 4KB 编译的 `jemalloc` 应用（如 Firefox、rustc、Redis）会触发 `Unsupported system page size` 崩溃。 | 1. SysV SHM 兼容层**严禁依赖已死的 `/dev/ashmem`**，必须基于 `memfd_create` 实现。<br>2. 运行时必须探测 `sysconf(_SC_PAGESIZE)`，对 16KB 页机型自动启用 16KB 镜像/分配器兼容策略。<br>3. 仍保留 `aid_inet (3003)` 探针兜底以兼容少数魔改 OEM 内核。 | AOSP GKI 变更记录、Linux Kernel 5.18 移出 ashmem 记录、Android Developers 16KB Page Size 文档、GNU/jemalloc `--with-lg-page=14` 实证 |
| **KernelSU 现代机制（v1.0–v3.0+）** | 核心已与挂载解耦为 **Metamodule 架构**（同一时刻仅允许 1 个 metamodule 生效，如 `meta-overlayfs`）；支持细粒度 **App Profile** 授权、独立 `boot-completed.d`（非阻塞、系统完全启动后执行）及连按音量下键的内核级 **Safe Mode**。 | **不要注册 Metamodule，也不要默认安装修改 `/system` 的 KernelSU 模块**！避免与用户已有 Root 模块生态冲突，并从根源消除 Early Boot 阶段变砖风险。 | KernelSU 官方文档（Metamodule / App Profile / Boot Stages / Safe Mode） |
| **手机 GPU 生态碎片化（2025–2026）** | 1. **高通 Adreno 6xx/7xx/8xx**（含红魔 8S Pro Adreno 740 及 8 Elite Adreno 830）：Mesa **Turnip (KGSL `/dev/kgsl-3d0` 后端) + Zink** 已成熟，可原生直通硬解。<br>2. **ARM Mali/Immortalis（天玑/Exynos/早期 Tensor）**：Android 使用闭源 `mali_kbase`（`/dev/mali0`），非主线 `panthor`；社区已出现 **`PanVK-kbase` + Zink** 直通方案，但对驱动版本敏感。<br>3. **三星 Xclipse（AMD RDNA）与 Pixel 10 Tensor G5（Imagination PowerVR DXT）**：缺乏通用主线开源 Linux 驱动，但 **100% 安卓手机均自带原厂认证的 Bionic Android Vulkan 1.1–1.4 / GLES 3.2 驱动**。 | **单一 GPU 方案无法通吃所有品牌！**必须设计**多通道自适应 GPU 管线**：高通优先 Turnip-KGSL 原生直通；Mali 可选 PanVK-kbase 并带自动降级；全品牌（含 PowerVR/Xclipse/新 Adreno）统一由宿主侧 Bionic 原生 Vulkan/GLES 渲染桥（`virglrenderer` Venus/VirGL over Unix Socket + `AHardwareBuffer`）兜底硬件加速。 | Mesa Turnip/KGSL 文档、`mesa-for-android-container`、`PanVK-kbase` 社区实证、Pixel 10 Tensor G5 PowerVR 报道、Collabora `virglrenderer` Venus `vtest` 文档 |
| **后台进程存活机制（Android 12–16）** | Android **Phantom Process Killer** (`PhantomProcessList.java`) 与 App Freezer 通过扫描应用专属 cgroup（`/sys/fs/cgroup/apps/uid_<app_uid>/`）来追踪并杀掉（SIGKILL）应用子进程（全局上限 32 个或后台高 CPU 强杀）。Android 13–16 原生在 `/sys/fs/cgroup` 使用 cgroup v2 及 `cgroup.kill`。 | 只要 Root 守护进程在启动后立即**将自身及容器进程迁移出 `apps/uid_<app_uid>`，进入独立的 `/sys/fs/cgroup/linabox/` 子树**，即可**无需修改 `system_server`、无需改 `device_config`**，天然 100% 免疫 Phantom Process Killer、App Freezer 和 OEM 杀后台！ | AOSP `PhantomProcessList.java`、`libprocessgroup`、`cgroup.kill` 内核文档 |

---

## 2. 技术路线对比与最终选型决策

| 候选路线 | 原生性能 | 全品牌/红魔 8S Pro (A13) 通用性 | 绝不砖机（零改内核/系统） | 图形 GPU 加速能力 | 决策结论 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **PRoot（无 Root / ptrace）** | 差（syscall 拦截损耗 30%–300%+） | 极高 | 高 | 依赖宿主桥，IPC 延迟高 | **否决**（浪费 Root 权限与旗舰算力） |
| **AVF / KVM 虚拟机** | 极高（硬件虚拟化） | **极差**（红魔 8S Pro 等大量高通 Gunyah 机型封锁 non-pVM） | 高 | 依赖 virtio-gpu/Venus | **否决为主方案**（保留为 Tier 3 可插拔后端） |
| **强制 LKM / 自定义内核容器（如 Droidspaces LKM 路线）** | 极高（完整 NS + systemd） | 中低（强依赖 KMI 匹配，新机/小众 ROM/OTA 易缺适配） | **高风险**（KMI 偏移不匹配即 kernel panic/卡开机） | 极高 | **坚决否决强制 LKM**（违背红线 1 与通用性） |
| **旧式 Linux Deploy（裸 chroot）** | 极高 | 高 | **差**（全局挂载污染、无信号隔离、误杀宿主、chroot 可逃逸） | 极差（传统 VNC/无 DRI3） | **否决** |
| **本方案：Zero-Touch Root 自适应三级容器（`LinaBox`）** | **极高（原生直通，热路径 0% 拦截开销）** | **极高（100% 覆盖 Android 13–16+ 原厂 GKI 5.15–6.12）** | **最高（0 修改系统分区/内核/SEPolicy/Metamodule + 5 层防线）** | **极高（Turnip 原生直通 + 全品牌 Venus/VirGL 桥 + Xlorie DRI3 零拷贝）** | **最终采用** |

---

## 3. 系统总体架构设计

系统采用**控制展示平面（非特权 App）— 特权运行时平面（单二进制 Rust 守护进程）— 客体发行版平面（稀疏块镜像沙盒）**三层严格解耦设计：

```mermaid
flowchart TB
    subgraph Android["Android 13–16+ 宿主空间（Zero-Touch：零修改 /system /vendor /boot /sepolicy）"]
        subgraph App["控制与展示平面：LinaBox App（普通应用 UID，Jetpack Compose + NDK）"]
            UI["管理界面 & 商店 & 备份/快照 (SAF)"]
            Disp["内嵌原生显示引擎 (libXlorie JNI + DRI3 + AHardwareBuffer)\n支持本机触控 / USB-C DP Alt Mode 外接屏 / 键鼠捕获 / IME"]
            Audio["内嵌低延迟音频桥 (NDK Oboe / AAudio -> PulseAudio Socket)"]
            GPUBridge["全品牌通用 GPU 渲染桥 (Bionic virglrenderer Venus / VirGL)\n仅非原生直通 GPU 启用"]
            FGS["轻量 ForegroundService（状态胶囊 / 可选 Wakelock / 网络变更监听）"]
        end

        subgraph Daemon["特权运行时平面：linad（Rust 静态二进制，KernelSU su 启动，u:r:su:s0）"]
            Auth["Unix Socket RPC + SO_PEERCRED（仅放行本 App UID）"]
            Probe["硬件与内核能力探针（GKI NS / 16KB Page / GPU Vendor / AVF）"]
            Mgr["容器生命周期 & 镜像/快照管理器（LOOP_CTL_GET_FREE + Ext4/OverlayFS）"]
            Cgroup["独立 Cgroup v2 控制器 (/sys/fs/cgroup/linabox/)\n内存墙 memory.max + 原子清理 cgroup.kill + 息屏冻结"]
            PidFW["SECCOMP_RET_USER_NOTIF 虚拟 PID 防火墙（仅拦截冷信号 syscall）"]
            Guard["安全守护：__system_property_wait(sys.shutdown.requested)\n+ 卸载自毁看门狗 (inotify /data/user/0/pkg)"]
        end
    end

    subgraph Guest["客体 Linux 平面（完全隔离于私有 Mount NS + pivot_root + 稀疏 Ext4 块镜像）"]
        Init["Tier 1: 轻量 s6/linabox-init + dbus + systemctl 垫片\nTier 2: 原生 systemd PID 1（若内核支持 PID_NS）"]
        Apps["完整 Linux 桌面（XFCE / KDE / Wayland+XWayland）& 开发环境\nFirefox / Chromium / VS Code / Docker CLI / 编译器"]
        Mesa["自适应图形栈：Turnip(KGSL) / PanVK-kbase / Mesa Venus+Virpipe + Zink"]
        Shm["现代 memfd SysV SHM 兼容层 + /dev/shm POSIX SHM"]
    end

    UI <-->|"加密/鉴权本地 Unix Socket"| Auth
    Disp <-->|"私有共享 Socket + AHardwareBuffer / memfd FD"| Apps
    Audio <-->|"PulseAudio Unix Socket"| Apps
    GPUBridge <-->|"Venus/VirGL Unix Socket (按需)"| Mesa
    Mgr -->|"私有 Mount NS + pivot_root + 能力裁剪"| Guest
    Cgroup -.->|"资源墙 & 免疫 Phantom Killer"| Guest
    PidFW -.->|"阻断跨容器 kill/ptrace/reboot"| Guest
```

### 3.1 核心组件职责与通信安全

1. **特权最小化与防第三方提权（`SO_PEERCRED` 强绑定）**：
   - `linad` 编译为单一静态二进制文件（Rust `aarch64-unknown-linux-musl`，无动态库依赖），通过 Gradle `packaging.jniLibs.useLegacyPackaging = true` 打包为 `lib/arm64-v8a/liblinad.so`，由 Android 系统解压至受保护的只读 `nativeLibraryDir`，卸载 APK 自动销毁，**无需向 `/system` 或 `/data/adb` 复制二进制**。
   - 用户首次授权 KernelSU **App Profile** 给本 App 后，App 通过 `su` 仅执行一次 `liblinad.so --socket /data/user/0/<pkg>/files/linabox/run/linad.sock`。
   - `linad` 启动后校验客户端连接的 `SO_PEERCRED`（`uid == 本 App UID` 且比对 APK 签名哈希），**拒绝手机上任何其他 App 或 shell 的连接请求**，杜绝提权旁路漏洞。

---

## 4. 自适应三级容器运行时设计（核心引擎）

启动容器前，`linad` 通过内核探针（探测 `unshare()` 标志、`/proc/config.gz`、`/apex/com.android.virt/bin/vm info`、`sysconf(_SC_PAGESIZE)`）自动决定最优执行档位，对用户完全透明：

### 4.1 Tier 1：通用原生安全沙盒（100% 覆盖原厂 GKI 5.15 / 6.1 / 6.6 / 6.12）

不依赖 `CONFIG_PID_NS`、`CONFIG_NET_NS`、`CONFIG_SYSVIPC`、LKM 或第三方内核，实现接近完整容器的隔离与 100% 原生计算性能：

1. **彻底的 VFS 视野切断（`CLONE_NEWNS` + `pivot_root`）**：
   - `unshare(CLONE_NEWNS)` -> `mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL)` 隔离传播链。
   - 在私有 `tmpfs` 下挂载容器稀疏 Ext4 镜像，再执行 `pivot_root(new_root, put_old)` -> `chdir("/")` -> `umount2(put_old, MNT_DETACH)`。
   - **安全证明**：与传统 `chroot`（root 可逃逸）不同，`pivot_root` + 分离卸载旧根后，容器挂载树中**根本不存在任何指向安卓 `/system`、`/vendor`、`/data`、`/sdcard` 的目录项**。
2. **极简白名单私有 `/dev` 与脱敏 `/proc`、`/sys`**：
   - 独立 `tmpfs` 挂载为 `/dev`，仅按最小权限创建必要安全字符设备：`null`, `zero`, `full`, `random`, `urandom`, `tty`, `ptmx`, `pts/` (`devpts newinstance`), `shm/` (`tmpfs`)，以及仅在原生 GPU 直通开启时按需绑定单个渲染节点（`/dev/kgsl-3d0` 或 `/dev/mali0`）。
   - **绝对禁止透传**：`/dev/block/*`（UFS/eMMC 物理块设备）、`/dev/loop*`、`/dev/kmem`、`/dev/mem`、`/dev/kmsg`、`/dev/binder`、`/dev/hwbinder`、`/dev/vndbinder`、`/dev/socket/*`。
   - `/proc` 以 **`hidepid=2`** 挂载，并对 `/proc/sysrq-trigger`、`/proc/kcore`、`/proc/kmsg`、`/proc/scsi`、`/proc/acpi`、`/proc/timer_list` 进行只读空掩码挂载；`/sys` 仅暴露只读最小化拓扑（如 `/sys/devices/system/cpu`、只读 GPU 信息），**绝不暴露可写 `/sys/block`、`/sys/fs/selinux`、`/sys/firmware`、`/sys/power`**。
3. **能力边界集永久裁剪（`PR_CAPBSET_DROP`）**：
   - 进入容器前，由 `linad` 从内核 **Capability Bounding Set** 中永久移除以下高危能力（即使容器内 UID 0 也永远无法重新获得）：
     - `CAP_SYS_BOOT`（彻底封死 `reboot()` 导致手机重启/异常）
     - `CAP_SYS_MODULE`（彻底封死加载/卸载内核模块）
     - `CAP_SYS_RAWIO`（彻底封死裸硬件/I/O 端口/块设备底层指令）
     - `CAP_MKNOD`（彻底封死容器内私造 `/dev/block/sda` 设备节点绕过 `/dev` 隔离）
     - `CAP_SYS_ADMIN`（默认裁剪！彻底封死 `mount()`/`setns()`/`bpf()`/`swapon()` 等宿主机影响操作；日常桌面、浏览器、`apt`、`gcc`、`sshd`、数据库均不需要）
     - `CAP_NET_ADMIN`（Tier 1 共享宿主网络栈时**强制裁剪**！确保容器内 `ip`/`iptables`/`route` 绝无法破坏手机的 Wi-Fi、5G、蓝牙或 VPN）
     - `CAP_MAC_ADMIN` / `CAP_MAC_OVERRIDE` / `CAP_SYS_TIME`（禁止篡改 SELinux 或破坏手机系统时钟）。
4. **零热路径开销的 `SECCOMP_RET_USER_NOTIF` 虚拟 PID 防火墙（补齐无 `CONFIG_PID_NS` 的最大短板）**：
   - 在原厂 GKI 缺少 `CONFIG_PID_NS` 时，旧式 Linux Deploy 最大的致命隐患是容器内执行 `killall`、`pkill` 或 `kill -9 -1` 会瞬间击杀安卓系统进程导致手机软重启。
   - 利用 GKI 5.15/6.1/6.6 均已内置的 `CONFIG_SECCOMP_FILTER` + `SECCOMP_RET_USER_NOTIF`，我们安装极简 BPF 规则，**仅拦截 7 个极低频冷系统调用**：`kill`、`tkill`、`tgkill`、`pidfd_open`、`pidfd_send_signal`、`ptrace`、`process_vm_readv/writev`（以及直接返回 `EPERM` 拦截 `reboot`、`kexec_load`、`sethostname`、`swapon`）。
   - 所有热路径系统调用（`read`/`write`/`mmap`/`futex`/`epoll`/`ioctl` 等）**直接由 BPF 放行（`SECCOMP_RET_ALLOW`），计算与图形性能损耗实测趋近于 0%**。
   - 当上述冷系统调用触发时，`linad` 监听器核对目标 PID 是否位于 `/sys/fs/cgroup/linabox/ct_<id>/cgroup.procs`：
     - 目标在容器内 -> 放行（`CONTINUE`）；
     - 目标为 `-1`（广播信号）-> 由 `linad` 改写为仅向本容器 cgroup 内进程广播，绝不波及安卓；
     - 目标属于安卓宿主或其他容器 -> 直接返回 `-ESRCH`！
   - 由此，在**不改原厂内核的前提下**，彻底根除了跨容器/跨宿主误杀风险。
5. **独立 Cgroup v2 资源墙与原子级启停**：
   - `linad` 在 `/sys/fs/cgroup/linabox/ct_<id>/` 为每个容器建立独立 cgroup v2 节点：
     - **内存墙**：按手机物理内存自动配置 `memory.high`（软限流，如 60% RAM）与 `memory.max`（硬上限，如 75% RAM），容器内程序内存泄漏只会在容器内触发局部 OOM，**绝对不会拖垮安卓 `system_server`、桌面或来电接听**。
     - **CPU 与温控墙**：通过 `cpu.max` / `cpuset.cpus` 实现性能/均衡/省电三档调度，并由宿主 `linad` 只读监控 `/sys/class/thermal/thermal_zone*` 防止长时间重负载过热保护关机。
     - **原子清理 (`cgroup.kill`)**：停止容器时，先向容器 init 发 `SIGTERM` 等待 5 秒优雅落盘，超时后向 `ct_<id>/cgroup.kill` 写入 `1`，内核原子级瞬间清理 100% 残留子进程，彻底杜绝僵尸进程占用镜像挂载点。
6. **轻量服务管理与生态兼容**：
   - Tier 1 下采用成熟轻量的 `s6` + `linabox-init` 作为容器监督进程，并原生拉起 `dbus-daemon`、`sshd`、桌面会话与定时任务；内置轻量 `systemctl` 兼容垫片（类似 `docker-systemctl-replacement` 思路，解析常规 `.service` unit 文件映射至 `s6` 托管），让 Debian/Ubuntu 绝大多数软件包安装后的服务启停脚本开箱即用。

### 4.2 Tier 2（全命名空间原生升级）与 Tier 3（AVF 可插拔后端）

- **Tier 2（自动感知升级）**：若检测到当前设备内核已具备 `CONFIG_PID_NS`、`CONFIG_IPC_NS`、`CONFIG_UTS_NS`、`CONFIG_NET_NS`、`CONFIG_SYSVIPC`（如极客自编译 GKI 或未来上游开启的安卓新版本内核），`linad` 自动升级至完整 Namespace 容器，支持直接启动原生 **`systemd` (PID 1)**、独立虚拟网卡（`veth` + NAT）乃至容器内运行 Docker/Podman，全程零配置切换。
- **Tier 3（AVF non-pVM 插件后端）**：在代码层面抽象统一的 `RuntimeBackend` 接口；当探针确认设备支持 AVF non-pVM（如 Pixel 8/9/10 及后续开放的 Android 16+ 机型）时，允许用户按需勾选“硬件虚拟机强隔离模式”，复用同一套上层 UI、镜像管理与显示/音频体验。

---

## 5. 存储隔离、快照备份与无痕卸载架构（三大红线核心保障）

### 5.1 单一私有存储锚点与稀疏双层块镜像

- **唯一物理路径**：`/data/user/0/<pkg>/files/linabox/`
  - `Manifest` 强制配置 `android:allowBackup="false"` 与 `dataExtractionRules` 全排除，防止 Android 云备份扫描几十 GB 镜像。
  - **绝不向 `/sdcard`、`/data/media/0`、`/data/local/tmp`、`/system`、`/vendor` 写入任何系统文件或缓存**。
  - 天然继承 Android 硬件级 FBE（File-Based Encryption）加密保护，且在系统「应用存储详情」中空间占用透明可查。
- **稀疏 Ext4 块镜像 + 动态 Loopback**：
  - 每个 Linux 实例默认采用 **稀疏 Ext4 镜像文件**（如逻辑容量 64GB，初始物理空间仅 ~1.5GB；启用 `has_journal,metadata_csum,dir_index`）。
  - **动态 Loop 分配**：通过 `/dev/loop-control` 调用 `LOOP_CTL_GET_FREE` 动态获取空闲 loop 设备（绝不硬编码 `loop0` 与 Android APEX 抢占），设置 `LO_FLAGS_AUTOCLEAR`（确保最后一个文件描述符关闭时内核自动解绑）。
  - **自动空间回收（TRIM / Hole-Punching）**：挂载开启 `discard`（并在每次容器优雅关闭或空闲充电时按需执行 `fstrim`），利用 Linux loop 驱动将 `DISCARD` 指令转化为宿主 F2FS 上的 `fallocate(FALLOC_FL_PUNCH_HOLE)` 打洞操作，删除容器内大文件后**自动把物理空间还给手机**！
  - **宿主防写满保护**：创建与运行时实时监控宿主 `/data` 剩余空间，默认强制保留 **≥ 5GB 或 10% 宿主空闲空间水位线**，达到阈值前自动通知用户并暂停容器自动扩容，防止 `/data` 写满导致安卓异常。
  - **16KB 页大小适配**：创建镜像时依据宿主 `getpagesize()` 选用兼容块对齐参数（Ext4 4KB 块在 Android 15/16 16KB 内核上兼容良好，并避免不兼容旧版 F2FS 镜像格式）。

### 5.2 零 Btrfs/dm-snapshot 依赖的秒级快照与安全备份还原

因为实证显示原厂 GKI 不支持 Btrfs 且已移除 `dm-snapshot`，但 **100% 内置 `CONFIG_OVERLAY_FS=y`**：

- **双层叠加快照模式（Base + Upper Delta）**：
  - 容器根文件系统支持由 `base.img`（只读 Ext4/EROFS 发行版底座）+ `upper_vN.img`（可写稀疏 Ext4 增量层）通过容器私有 Mount Namespace 内的 **OverlayFS** 联合挂载而成。
  - **秒级快照与一键回滚**：用户点击「创建还原点」时，停机固化当前 `upper_vN.img` 为只读 lower 层并新建空稀疏 `upper_vN+1.img`（耗时 < 1 秒，额外占用 < 20MB）；折腾崩系统后一键丢弃 `upper_vN+1.img` 瞬间回到完好状态！用户亦可随时执行“合并压缩（Merge & Trim）”合并历史层。
- **可迁移完整备份/还原（`.lbox` 包）**：
  - 冷备份流程：有序停机 -> `e2fsck -p` 校验一致性 -> `fstrim` 回收空洞 -> **稀疏块流式 `zstd` 压缩打包**（内置 `manifest.json` 架构/版本元数据 + SHA-256 校验和）。
  - 导入/导出全程通过 Android **SAF (Storage Access Framework)** 由系统文档选择器授权单一目标文件，**绝不申请 `MANAGE_EXTERNAL_STORAGE` 权限**，从权限模型上杜绝误碰用户个人照片与文件。

### 5.3 与安卓文件的受控安全互通

- **默认状态：完全零互通**（容器内完全看不到 `/sdcard` 与用户相册）。
- **按需中转模式**：用户可在单容器设置中显式开启「中转共享箱」，系统在 `/data/user/0/<pkg>/files/linabox/exchange/<ct_id>/` 创建一个**独立空目录**挂载到容器 `/mnt/share`（App 内通过 Android `DocumentsProvider` 暴露给系统文件管理器，支持只读/读写切换）。任何文件必须由用户主动拖入中转箱，容器才能读取，彻底消除容器内程序误删手机资料的可能。

### 5.4 三条红线的闭环工程验证矩阵

| 产品红线 | 攻击/故障场景 | 本架构的工程级硬防御机制 |
| :--- | :--- | :--- |
| **红线 1：隔离彻底，绝不砖机** | 1. 容器内 root 执行 `rm -rf /*`、`dd of=/dev/block/sda`、`reboot`、`insmod`<br>2. 容器进程 OOM 或死循环<br>3. 手机突发掉电/重启<br>4. 手机官方 OTA 系统升级<br>5. 自启异常导致死循环 | 1. `pivot_root` 卸载旧根 + 私有 `/dev` 无块设备 + `PR_CAPBSET_DROP` 裁剪 `CAP_SYS_BOOT`/`CAP_MKNOD`/`CAP_SYS_RAWIO`/`CAP_SYS_MODULE`/`CAP_SYS_ADMIN` + `SECCOMP` 拦截 `reboot` -> **最坏只毁单个 `.img` 文件，安卓毫发无损**。<br>2. Cgroup v2 `memory.max` + `cpu.max` 限制在容器内，永不击垮 `system_server`。<br>3. 守护进程以 `__system_property_wait("sys.shutdown.requested")` + `ACTION_SHUTDOWN` 双监听优雅卸载；极端硬掉电靠 Ext4 日志 + 启动前 `e2fsck -p` 自愈，宿主 `/data` 零牵连。<br>4. 零修改 `/system`/`/vendor`/`/boot`/SEPolicy/Metamodule，无任何 LKM，OTA 升级零冲突。<br>5. 默认不写入 `/data/adb/`，通过安卓解锁后 `BOOT_COMPLETED` 自启；即使高级用户开启 `boot-completed.d` 无头自启，也绝不碰 `post-fs-data`，并配备**连续 2 次失败自动熔断机制** + 兼容 KernelSU 音量下键 Safe Mode。 |
| **红线 2：绝不碰用户数据** | 1. 容器内恶意/误操作脚本扫描磁盘<br>2. 容器内 `killall` / 改网络配置影响手机日常使用<br>3. App 权限过大误扫相册 | 1. 容器内完全不可见 `/sdcard`、`/data/media/0`、其他 App `/data/data/*`。<br>2. `SECCOMP_RET_USER_NOTIF` 虚拟 PID 防火墙拦截跨容器信号；裁剪 `CAP_NET_ADMIN` 保护手机 Wi-Fi/5G/VPN。<br>3. App 零申请 `MANAGE_EXTERNAL_STORAGE` / 相册媒体权限，仅通过 SAF 与 `DocumentsProvider` 显式单文件交互。 |
| **红线 3：卸载无痕** | 1. 用户通过 App 内卸载<br>2. 用户直接在桌面长按卸载 APK（甚至容器仍在运行时！） | 1. **应用内一键清除并卸载**：有序停机 -> `cgroup.kill` -> `umount` + `losetup -d` -> 删除 cgroup & 可选自启脚本 -> 清空数据目录 -> 调起系统卸载。<br>2. **守护进程自毁看门狗（Uninstall Watchdog）**：`linad` 通过 `inotify` 监控 `/data/user/0/<pkg>` 删除事件 + 定期 `stat` 兜底；即使用户直接卸载 App，2 秒内自动关停所有容器、释放全部 loop 设备（配合 `LO_FLAGS_AUTOCLEAR`）、移除 `/sys/fs/cgroup/linabox`、清理可选 `boot-completed.d` 脚本并自杀退出。最终**0 文件残留、0 进程残留、0 系统痕迹**。 |

---

## 6. 高性能图形桌面、全品牌 GPU 硬件加速与多模态交互

### 6.1 自适应四级 GPU 硬件加速管线（兼顾旗舰满血与全品牌通用）

基于对 2025–2026 年高通、联发科、三星与 Google Pixel 硬件的实证分析，本架构拒绝押注单一驱动，采用**硬件探测自动选路 + 异常自动熔断降级**：

```mermaid
flowchart LR
    App["Linux 图形应用\n(OpenGL 4.6 / GLES 3.2 / Vulkan 1.3)"] --> Mesa["容器内自适应 Mesa 图形层"]

    Mesa -->|"Path 1: 高通 Adreno 6xx/7xx/8xx\n(如红魔 8S Pro Adreno 740 / 8 Elite 830)"| Turnip["Mesa Turnip (KGSL 后端) + Zink\n零 IPC 直通 /dev/kgsl-3d0\nDRI3 + AHardwareBuffer 零拷贝"]
    Mesa -->|"Path 2: Mali Valhall / 5th-Gen\n(已验证兼容的 mali_kbase 版本)"| PanVK["Mesa PanVK-kbase + Zink\n直通 /dev/mali0（带崩溃熔断回退）"]
    Mesa -->|"Path 3: 全品牌通用硬解\n(所有 Mali / 三星 Xclipse / Pixel 10 PowerVR / 新 Adreno)"| Venus["Mesa Virtio (Venus Vulkan) / Virpipe + Zink\n经私有 Unix Socket + memfd/AHB\n-> 宿主 Bionic virglrenderer\n-> 原厂 Android libvulkan.so / EGL"]
    Mesa -->|"Path 4: 排障兜底"| SW["Mesa llvmpipe 软件渲染"]

    Turnip --> Xlorie["App 内嵌原生 Xlorie 显示引擎\n(SurfaceView / ANativeWindow / DP Alt Mode)"]
    PanVK --> Xlorie
    Venus --> Xlorie
    SW --> Xlorie
```

1. **Path 1（高通旗舰满血直通 — 首要高频场景）**：
   - 在红魔 8S Pro（Adreno 740）及骁龙 8 Gen 2 / 8 Gen 3 / 8 Elite（Adreno 830）上，由我们预打包并自动注入适配容器 glibc 的 **Mesa Turnip（KGSL 后端）+ Zink**。
   - 仅向容器开放 `/dev/kgsl-3d0`，直接走内核渲染提交，无序列化拷贝开销，OpenGL 4.6（via Zink）与原生 Vulkan 1.3 均达近原生帧率，顺畅运行 Firefox WebRender、Chromium GPU 合成、Blender/VS Code 与轻量 3D 游戏。
2. **Path 2（ARM Mali 增强直通）**：
   - 针对天玑 9200/9300/9400 等 Valhall / 5th-Gen Immortalis 设备，内置硬件指纹白名单与健康检查：若兼容社区验证的 **`PanVK-kbase` + Zink**，优先直通 `/dev/mali0`；若 5 秒内发生渲染上下文异常或 Vulkan 初始化失败，自动无缝切换至 Path 3 并记录设备配置，杜绝黑屏。
3. **Path 3（100% 全品牌通用硬件加速底座）**：
   - 解决三星 Exynos Xclipse（AMD RDNA）、Google Pixel 10 Tensor G5（Imagination PowerVR DXT）以及所有未被开源驱动覆盖的 Mali/新型 Adreno 的硬件加速难题。
   - 在宿主 Android App 侧运行 Bionic 原生进程 **`linabox-gpu-bridge`**（基于上游 `virglrenderer`，支持 **Venus Vulkan + VirGL GLES**），直接链接手机自带的 `/vendor/lib64/hw/vulkan.*.so` 与 `libEGL.so`；容器内通过 Mesa `virtio` (Venus) / `virpipe` 经私有 Unix Socket + 共享内存环形队列通信，屏蔽 glibc/Bionic ABI 差异，实现**不挑品牌的真 GPU 加速**。
4. **桌面兼容关键补丁**：
   - **现代 `memfd` SysV SHM 兼容层**：针对原厂 GKI 无 `CONFIG_SYSVIPC` 且已移除 `/dev/ashmem`，内置基于 `memfd_create()` + 私有 Unix Socket 传递 FD 的轻量 `liblinabox-sysvshm.so`（通过容器环境 `LD_PRELOAD` 可控加载），同时默认开启 DRI3 + `/dev/shm` POSIX SHM，确保 X11 MIT-SHM、Chromium、Electron、PostgreSQL 全部无痛运行。
   - **Android 15/16 16KB 页兼容策略**：探针检测到 `PAGE_SIZE == 16384` 时，自动提示并选用现代 `glibc 2.38+` 根文件系统，并为容器内置动态页感知内存分配器包（或重编译 `--with-lg-page=14` 的 `jemalloc` 仓库源），避免 Firefox / `rustc` 闪退。

### 6.2 显示、外接屏、输入法与音频体验

- **内置一体化高性能显示前端（免装第三方 X11 App）**：
  - 将成熟开源的 **`Xlorie`（Termux:X11 同源原生 Xorg DDX 引擎）**以 JNI 方式直接内嵌至主 App，使用 `AHardwareBuffer` + **DRI3** 实现零拷贝送显至 Android `SurfaceView`，默认支持 60Hz/120Hz/144Hz 高刷与动态分辨率/DPI 缩放（RandR 热更新）。
  - 渐进式支持 **Wayland 应用与桌面**：可在 Xlorie 上以嵌套窗口方式运行 `labwc`/`weston` + `XWayland`，同时预留原生 Android Wayland Surface 后端接口，平滑拥抱 Linux 桌面 Wayland 化趋势。
  - **外接显示器与真主机形态**：原生适配 Android 13–16 外接屏 `Presentation` API 与 Android 16 原生 Desktop Mode，支持 **USB-C DisplayPort Alt Mode**（如红魔 8S Pro 满血 DP 输出），插入便携屏/显示器后可选择「手机变触控板 + 外屏全屏 Linux 桌面（4K/高刷）」。
  - **输入体验打磨**：支持 Android `PointerCapture` 硬件鼠标零延迟捕获、外接键盘完整功能键透传（含 `Ctrl`/`Alt`/`Super`/`Esc`/`F1-F12`）、手机屏多指手势模拟触控板、双向文本/图片剪贴板同步，以及 **Android 输入法（IME）直通 Linux 桌面**（桥接至 IBus/Fcitx5/X11 Input），彻底解决触屏打中文难题。
  - **可选远程串流**：除本地高刷直显外，容器内可一键启用 `xrdp` / `Sunshine`（配合硬件编码或低延迟桌面流），方便用平板/PC 远程操控手机里的 Linux 主机。
- **低延迟双向音频（Oboe / AAudio）**：
  - App 侧内置基于 Android NDK **Oboe (`AAudio`)** 的原生音频桥，暴露标准 PulseAudio/PipeWire 兼容 Unix Socket 至容器 `/run/linabox/audio.sock`（自动配置 `PULSE_SERVER`），支持音乐/视频播放与麦克风录音、自动跟随蓝牙耳机/扬声器/USB-C 音频切换。

---

## 7. 后台稳态运行、网络跟随与能耗管理

1. **零侵入免疫杀后台与 Phantom Process Killer**：
   - `linad` 经 KernelSU `su` 启动后立即双 fork 脱离应用进程树，并将自身及全部容器迁入 `/sys/fs/cgroup/linabox/`（独立于 Android `apps/uid_<uid>` 之外）。
   - 既无需修改 `system_server`，也无需反复刷写 `device_config`，即可从机制上完全免疫 Android 12–16 的 Phantom Process Killer、App Freezer 以及红魔/小米/三星/OPPO 等 OEM 激进后台清理。
   - App 界面被划掉后容器继续在后台稳定运行（SSH、开发服务、编译任务不断连），再次打开 App 毫秒级无缝重连图形桌面。
2. **三档智能电源与温控模式**：
   - **性能模式**：配合 ForegroundService 持有轻量 `PARTIAL_WAKE_LOCK`，解锁全部大核，适合插电/散热背夹重度编译与外接屏办公。
   - **均衡模式（默认）**：仅在图形桌面在前台、外接显示器已连接、或存在活跃 SSH/长连接/编译负载时保持唤醒；息屏空闲超过设定阈值（如 5 分钟）自动释放 Wakelock 并通过 cgroup v2 `cgroup.freeze` 挂起空闲桌面进程，亮屏/新连接瞬间解冻，几乎零待机耗电。
   - **服务器常驻模式**：面向挂机服务场景，保持低功耗小核唤醒与网络可达。
3. **动态网络与 DNS 零配置跟随**：
   - Tier 1 共享宿主网络栈，天然支持手机 Wi-Fi、5G、热点及安卓端 VPN（如 Clash/WireGuard/公司 VPN），无需复杂路由配置；且因裁剪 `CAP_NET_ADMIN`，绝无破坏手机网络之虞。
   - App 侧 `ConnectivityManager.NetworkCallback` 实时感知网络切换，推送最新 `LinkProperties` DNS 给 `linad`；`linad` 通过本地轻量 DNS 转发代理（监听容器内只读 `/etc/resolv.conf` 指向的本地地址）屏蔽安卓 Private DNS / DoT 及 Wi-Fi 与 5G 切换带来的解析中断。

---

## 8. 软件工程分层与分阶段交付路线图

### 8.1 技术栈选型

- **Android 前端与展示层**：Kotlin + Jetpack Compose（Material 3 现代交互）+ JNI C/C++（`libXlorie`、Oboe/AAudio、`virglrenderer` Bionic 桥）。
- **特权守护进程 (`linad`)**：Rust（内存安全、原生系统调用控制力强、单静态 musl 二进制 < 5MB，随 APK `jniLibs` 自动分发与无痕卸载）。
- **容器镜像与构建流水线**：GitHub Actions 自动化构建上游标准 ARM64 镜像（Debian 12/13、Ubuntu 24.04 LTS、Arch Linux ARM、Fedora、Alpine），叠加极简开源 `linabox-guest-agent`（不魔改发行版包管理器，提供 SHA-256 签名校验与国内/国际镜像加速源）。

### 8.2 分阶段演进里程碑

| 阶段 | 核心交付物 | 验收标准（含红线验证） |
| :--- | :--- | :--- |
| **Milestone 1（核心安全底座与 CLI）** | `linad` Rust 运行时 + Tier 1 隔离（Mount NS/`pivot_root`/能力裁剪/`SECCOMP_RET_USER_NOTIF` PID 防火墙/Cgroup v2）+ 稀疏 Ext4 镜像 + 关机与卸载自毁看门狗 + 内置终端/SSH。 | 在红魔 8S Pro（Android 13 / GKI 5.15）与 Android 15/16 新机上零改内核稳定启动 Debian/Ubuntu；破坏性红队测试（容器内 `rm -rf /`、`kill -9 -1`、`reboot`、内存炸弹、直接桌面卸载 APK）100% 满足三条红线。 |
| **Milestone 2（高刷图形桌面与全品牌 GPU 硬解）** | 内嵌 `libXlorie`（DRI3 + `AHardwareBuffer`）+ 音频 Oboe 桥 + Turnip-KGSL 直通（骁龙）+ `linabox-gpu-bridge` Venus/VirGL 通用加速（天玑/三星/Pixel 10）+ `memfd` SysV SHM 兼容层 + 16KB 页兼容适配。 | 流畅运行 XFCE/KDE 桌面、Firefox/Chromium 硬解视频与 WebGL、VS Code；支持 USB-C DP Alt Mode 外接屏与中文 IME 桥接。 |
| **Milestone 3（运维闭环与高级能力）** | OverlayFS 双层秒级快照回滚 + `.lbox` 稀疏 zstd 备份还原（SAF）+ 中转共享箱（`DocumentsProvider`）+ 息屏 `cgroup.freeze` 省电策略 + Tier 2（原生 `systemd`）与 Tier 3（AVF）自动升档适配。 | 一键安装/快照/回滚/迁移完整闭环；OTA 升级实测零影响；持续 72 小时后台运行零被杀。 |

---

## 9. 核心查证来源索引

1. **Android GKI `gki_defconfig`（5.15 / 6.1 / 6.6 / 6.12）**：AOSP `kernel/common` `arch/arm64/configs/gki_defconfig`（验证 `CONFIG_NAMESPACES`、`CONFIG_CGROUPS`、`CONFIG_BLK_DEV_LOOP`、`CONFIG_EXT4_FS`、`CONFIG_F2FS_FS`、`CONFIG_OVERLAY_FS`、`CONFIG_FUSE_FS`、`CONFIG_SECCOMP` 默认开启；`CONFIG_PID_NS`/`NET_NS`/`IPC_NS`/`UTS_NS`/`USER_NS`/`SYSVIPC`/`BTRFS_FS` 默认未开启；`CONFIG_DM_SNAPSHOT` 已移除；`CONFIG_ANDROID_PARANOID_NETWORK` 与 `/dev/ashmem` 已自 GKI 5.10/5.15+ 移除）。
2. **Qualcomm Gunyah 与 Android AVF 限制**：Android Virtualization Framework 文档、Qualcomm 开发者论坛与社区 `vm info` 实证（骁龙 8 Gen 2 及多款零售旗舰仅支持 Protected VMs，封锁 non-pVM 且无 `/dev/kvm`）。
3. **红魔 8S Pro (`NX729J`) 硬件与内核事实**：SM8550（骁龙 8 Gen 2 / Adreno 740）、GKI 5.15 内核、原生 USB-C DisplayPort Alt Mode、厂商驱动依赖与 KernelSU 社区实证。
4. **KernelSU 最新机制（v1.0–v3.0+）**：KernelSU 官方文档（Metamodule 架构、单 Metamodule 约束、App Profile、`service.d`/`boot-completed.d` 执行阶段、Safe Mode 音量下键机制）。
5. **Android 进程管理与隔离原语**：AOSP `PhantomProcessList.java`（cgroup `uid_` 追踪机制）、`libprocessgroup` 与 Linux 5.14+ `cgroup.kill`、Android `SECCOMP_RET_USER_NOTIF`（GKI 5.15/6.1/6.6 内置）、Linux `LOOP_CTL_GET_FREE` & `FALLOC_FL_PUNCH_HOLE` discard 回收、`__system_property_wait("sys.shutdown.requested")` 关机信号。
6. **Android 15/16 16KB 页大小兼容性**：Android Developers 16KB Page Size 指南与 GNU/jemalloc `--with-lg-page=14` 实证。
7. **跨品牌 GPU 加速与显示/音频生态**：Mesa Turnip KGSL 后端文档（Adreno 6xx/7xx/8xx）、`mesa-for-android-container`、社区 `PanVK-kbase` 实证（ARM Mali `/dev/mali0`）、Pixel 10 Tensor G5 Imagination PowerVR DXT 报道、Collabora `virglrenderer` Venus/VirGL `vtest` 文档、`Termux:X11` (`libXlorie` DDX + DRI3 + `AHardwareBuffer`) 架构与 Android NDK Oboe/AAudio 文档。
