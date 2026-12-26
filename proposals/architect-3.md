# 新一代安卓 Linux 主机架构设计方案（Architecture Proposal — architect-3）

> **设计代号**：**AegisLinux**（盾构式安卓原生 Linux 容器主机）  
> **架构师**：`architect-3`（第 1 阶段独立盲设计）  
> **目标范围**：面向 Android 13（如红魔 8S Pro / Snapdragon 8 Gen 2 / GKI 5.15）至 Android 16+（GKI 6.1 / 6.6 / 6.12）的跨品牌主流已 Root（KernelSU）手机  
> **核心定位**：**零系统入侵、零内核修改、原厂 GKI 通用、多 GPU 硬件加速、可无痕卸载**的高性能随身 Linux 工作站

---

## 一、 核心判断与实证前提（Empirical Baseline）

在进入架构选型前，必须先基于 **2025–2026 年 Android / GKI / KernelSU / 移动 GPU 生态的实证事实** 划定真实边界，避免架构建立在“理想化 Linux 桌面假设”上：

| 维度 | 实证现状（2025–2026） | 对架构的硬约束 | 依据来源 |
| :--- | :--- | :--- | :--- |
| **Android GKI 内核基线** | Android 13 为 `android13-5.15`（部分 5.10），Android 14 为 `android14-6.1`，Android 15 为 `android15-6.6`，Android 16 为 `android16-6.12`。Google 强制统一 `gki_defconfig` 与 KMI/kABI 稳定。 | 方案必须以 **5.15+ 原厂 GKI** 为最低公共底座，绝不能假设用户自己编译内核。 | AOSP GKI Release / `android.googlesource.com` `kernel/common` |
| **原厂 GKI 内核能力矩阵** | **默认开启 (`=y`)**：`CONFIG_NAMESPACES`、`CLONE_NEWNS`（Mount NS）、`CONFIG_CGROUPS`（统一 **cgroup v2**，含 Linux 5.14+ 引入的 **`cgroup.kill`** 与 **`cgroup.freeze`**）、`CONFIG_SECCOMP_FILTER`（含 Linux 5.0+ **`SECCOMP_RET_USER_NOTIF`**）、`CONFIG_BLK_DEV_LOOP`、`CONFIG_EXT4_FS`、`CONFIG_F2FS_FS`、`CONFIG_EROFS_FS`、`CONFIG_OVERLAY_FS`、`memfd_create`。<br>**默认关闭 (`not set`)**：`CONFIG_PID_NS`、`CONFIG_NET_NS`、`CONFIG_USER_NS`、`CONFIG_SYSVIPC`、`CONFIG_BTRFS_FS`。<br>**已移除**：`CONFIG_ANDROID_PARANOID_NETWORK` 在 GKI 5.10/5.15+ 已废弃移除，改由 `netd` + eBPF + `fwmark` 策略路由控制。 | 1. **禁止硬依赖** `PID_NS` / `NET_NS` / `USER_NS` / `SYSVIPC` / `Btrfs`。<br>2. 在原厂 GKI 上盲目开启 `CONFIG_SYSVIPC=y` 若无 kABI padding 补丁会破坏厂商模块导致**开机循环（Bootloop）**。<br>3. 必须以 **原厂 GKI 原生能力** 解决进程隔离、SysV SHM、网络/VPN 与安全防逃逸问题。 | AOSP `arch/arm64/configs/gki_defconfig`；Linux Kernel Docs（cgroup v2 / seccomp_unotify）；AOSP `CONFIG_ANDROID_PARANOID_NETWORK` removal |
| **AVF / pKVM 虚拟化现状** | 尽管 Android 15/16 的 Linux Terminal（AVF/`crosvm`）已从 Pixel Tensor 逐步扩展到 2025/2026 部分新一代旗舰（如骁龙 8 Elite / 红魔 12 Pro），但在 **红魔 8S Pro（SM8550 / Android 13 / 5.15）** 及大量 Android 13–15 品牌 OEM 机型上，厂商固件未暴露非受保护 VM 的 AVF/pvmfw/EL2 接口（高通平台 EL2 由 QHEE/Gunyah 管控）。 | **AVF 不能作为通用主路线**，否则直接违背“覆盖红魔 8S Pro 等 Android 13+ 跨品牌手机”的产品目标；只能作为抽象层之上的可选高阶后端。 | AOSP AVF Docs；Snapdragon SM8550/RedMagic 8S Pro 5.15 社区实证；Android 15/16 Linux Terminal 演进报告 |
| **KernelSU 机制（LKM / GKI）** | KernelSU（含 KernelSU-Next 等主流分支）以内核态拦截 + 白名单 **App Profile** 为核心。在 `tiann/KernelSU/kernel/selinux/rules.c` 中，KernelSU 在内核 SELinux policydb 里将 `u:r:su:s0`（`KERNEL_SU_DOMAIN`）标记为 **单域 Permissive（`ksu_permissive`）** 并赋予 `mlstrustedsubject` / `netdomain`，**无需关闭全局 SELinux**。同时对非 Root App 默认执行 `umount` 隐藏。 | 我们可以在 **保持全局 SELinux = Enforcing** 且 **不安装任何 KernelSU 模块（不碰 `/data/adb/modules`、不注入开机脚本、不加载第三方 `.ko`）** 的前提下，仅凭 App Profile 授权完成全部特权容器编排！ | `github.com/tiann/KernelSU` (`kernel/selinux/rules.c`)；KernelSU Official Docs（App Profile / Safe Mode / LKM） |
| **移动 GPU 多厂商生态** | 当代主流安卓手机存在四大 GPU 阵营：<br>1. **高通 Adreno**（红魔 8S Pro 为 Adreno 740，新机至 750/830/840）：**Mesa Turnip（KGSL 后端）+ Zink** 可直通 `/dev/kgsl-3d0`，支持成熟（A7xx 非常成熟，A8xx 已进入主线与社区构建）。<br>2. **联发科 Mali / Immortalis**（`/dev/mali0` 私有 kbase，不兼容开源 Panfrost/Panthor）。<br>3. **三星 Exynos Xclipse（AMD RDNA）**。<br>4. **Google Pixel 10 Tensor G5（Imagination PowerVR IMG DXT）**。<br>但**所有 Android 13+ 手机均强制具备标准 Android Bionic Vulkan 驱动（`libvulkan.so`）**。 | **单一 Turnip 路线无法做到“不挑品牌”**；旧式 VirGL-over-GLES 在 Mali 上存在 `EGL_BAD_ACCESS` 兼容缺陷。必须构建 **“Adreno Turnip 直通快车道 + 跨厂商 Vulkan IPC 桥接（Venus / Vortek 模式）+ Zink”** 的分级自适应 GPU 架构。 | Mesa 3D Docs（Turnip / Zink / Venus）；Collabora Venus 报告；Winlator Vortek / Termux VirGL-ANGLE 社区实证；Pixel 10 PowerVR / Exynos Xclipse 规格 |
| **后台保活与存储机制** | 1. Android 12–16 的 **Phantom Process Killer**（`PhantomProcessList.java`）监控 App 自身 UID/cgroup 树下的子进程（超 32 个即 `SIGKILL`），且 App 切后台会触发 **cgroup freezer**。<br>2. Android `/data` 为 `f2fs`/`ext4` + `fscrypt` 加密 + `nosuid,nodev`。`O_DIRECT` 在 `fscrypt` 文件上直到 **Linux 5.18** 才原生支持（5.15 不保证支持）。<br>3. Linux 5.15+ loop 驱动支持 `LO_FLAGS_AUTOCLEAR` 与 `BLKDISCARD -> FALLOC_FL_PUNCH_HOLE` 稀疏空洞回收。 | 1. 容器守护进程必须脱离 App UID/cgroup 树，迁入独立 cgroup v2，**天然绕过 Phantom Process Killer 且不篡改全局 `device_config`**。<br>2. 稀疏 `ext4` 镜像需动态探测 `LOOP_SET_DIRECT_IO`（6.1+ 启用消除双缓存，5.15 自动回退）。<br>3. 应用卸载清理依赖 `installd`，必须严格维护 `/data/user/0/<pkg>` 文件属主与 `app_data_file` SELinux 标签。 | AOSP `PhantomProcessList.java`；Linux 5.18 `fscrypt` Direct I/O（LWN/Kernel Docs）；`man7.org` loop(4) / `BLKDISCARD`；Android `installd` 机制 |

---

## 二、 顶层路线决策与技术选型对比

### 2.1 核心路线抉择：为什么选择「原厂 GKI 原生硬化容器（Zero-Mod Hardened Container）」？

| 备选路线 | 性能 | 跨品牌通用性（含红魔 8S Pro Android 13） | 绝不砖机（红线 1） | 绝不碰数据（红线 2） | 卸载无痕（红线 3） | 结论 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **PRoot（无 Root 用户态模拟）** | 差（`ptrace` 拦截系统调用，编译/包管理/浏览器慢 3–10 倍） | 极高 | 高 | 中 | 高 | **淘汰**：浪费 KernelSU 权限，无法满足“高性能主机” |
| **传统 Chroot（Linux Deploy 模式）** | 极高 | 高 | **极差**（直挂宿主 `/dev`、`/sys`，`rm`/`dd`/`reboot`/`/data`写满均可变砖） | **差**（常直挂 `/sdcard`，误操作毁用户数据） | **差**（残留宿主全局挂载点、`/data/local` 垃圾） | **淘汰**：全面触碰三条红线 |
| **LKM 内核补丁容器（如 `droidspaces-lkm`）** | 极高（可补齐 `PID_NS`/`SYSVIPC`） | 中（严格绑定小版本 KMI） | **高风险**（第三方 `.ko` 在 OTA 或厂商微调内核下易 Kernel Panic / 变砖） | 高 | **中差**（残留 KernelSU 模块/开机脚本） | **淘汰**：违背“绝不砖机、OTA 无忧、卸载无痕” |
| **AVF / pKVM 虚拟机（Android Linux Terminal 模式）** | 高（独立内核，但静态/气球内存占用高、跨界 I/O 有损耗） | **差**（Android 13 红魔 8S Pro 及多数 OEM 13–15 机型无非受保护 VM） | 极高 | 极高 | 高 | **不作为主引擎**；保留为 `RuntimeBackend` 抽象下的**未来可选 Tier-2 后端** |
| **本方案：AegisLinux 零入侵硬化容器引擎** | **近乎 100% 原生**（无 `ptrace`，共享内存页，GPU 硬件加速） | **极高**（仅依赖 5.15+ 原厂 GKI 必选特性 + KernelSU App Profile） | **极高**（零系统分区/零模块/零开机脚本 + 7 层内核态沙箱防线） | **极高**（独立私有 Mount NS + `pivot_root` + 默认完全不可见 `/sdcard`） | **极高**（全数据位于 App 私有目录 + 无宿主挂载 + 卸载自毁哨兵） | **核心主路线（唯一同时满足高性能、全机型与三条红线）** |

### 2.2 核心设计哲学（Four Pillars）

1. **Zero Boot Footprint（零开机面）**：不安装任何 KernelSU 系统无痕模块（`/data/adb/modules` 零写入）、不修改 `/system` / `/vendor` / `/boot`、不注入 `post-fs-data.sh` / `service.sh`、不加载 `.ko`、不关闭全局 SELinux（全局保持 `Enforcing`）。**开机阶段与本产品完全解耦，从物理上消除变砖与 OTA 冲突。**
2. **Stock-GKI First, Progressive Enhancement（原厂 GKI 优先，特性渐进增强）**：在缺少 `PID_NS`、`NET_NS`、`USER_NS`、`SYSVIPC` 的原厂 GKI 内核上，通过 **Mount NS + `pivot_root` + cgroup v2 (`cgroup.kill`/`cgroup.freeze`) + Capability Drop + `SECCOMP_RET_USER_NOTIF` + `ld.so.preload` SysV SHM 垫片** 实现完整隔离与兼容；若运行在已开启 `PID_NS`/`UTS_NS`/`SYSVIPC` 的自定义或未来内核上，自动探测并渐进解锁 `systemd` 与原生 IPC。
3. **Host-Mediated Hardware Bridge（宿主中介硬件桥）**：将显示合成（`SurfaceView`/`AHardwareBuffer`）、通用 GPU 桥接（Bionic `libvulkan.so`）、音频（Oboe/AAudio）、DNS 解析（Android `ConnectivityManager`/`DnsResolver`）、文件交换（SAF）全部收口在 **非特权 Android App 侧**，容器内部只通过严格鉴权的本地 Unix Socket + `memfd` / `dma-buf` 通信，既跨品牌通用，又符合最小权限原则。
4. **Strict Single-Tenant App-Scoped Lifecycle（严格单租户应用级生命周期）**：所有磁盘镜像与元数据归属 Android App 私有目录（属主与 `app_data_file` SELinux 标签与 App 一致）；容器挂载仅存在于隔离 Mount NS；配合 `LO_FLAGS_AUTOCLEAR` 与卸载自毁哨兵，即使用户在 Linux 运行时直接从桌面强行卸载 App，也能在毫秒级自动清理进程、cgroup、loop 设备与全部文件，**实现真正意义上的“卸载即归零”**。

---

## 三、 系统总体架构

### 3.1 分层架构图

```mermaid
flowchart TB
    subgraph AndroidUser["Android 非特权用户空间（APK: com.aegis.linux, UID u0_aXXX）"]
        UI["控制与桌面 UI（Kotlin / Jetpack Compose）<br/>安装向导 · 实例管理 · 快照备份 · 资源监控 · 外接显示器 Presentation"]
        FG["ForegroundService（保活通知 · 状态同步 · 生命周期心跳）"]
        DISP["内嵌显示合成器（SurfaceView / SurfaceControl）<br/>Stage1: Xlorie/DRI3/Present · Stage2: Native Wayland + Xwayland<br/>零拷贝 AHardwareBuffer / DMA-BUF / memfd 渲染"]
        VKHOST["跨厂商 GPU 桥（lxa-vkbridge, Bionic NDK）<br/>virglrenderer Venus / Vulkan IPC 服务端 -> 宿主 libvulkan.so"]
        AUD["音频桥（lxa-audiod, C++ Oboe / AAudio MMAP）<br/>PulseAudio Unix Socket 兼容接口"]
        DNS["网络/DNS 桥（lxa-dnsd）<br/>调用 Android ConnectivityManager / DnsResolver + 可选 VPN 代理"]
        SAF["安全文件交换（SAF DocumentProvider / 显式单目录交换箱）"]
    end

    subgraph KSU["KernelSU 权限边界（App Profile 白名单，零模块，全局 SELinux=Enforcing）"]
        SU["on-demand su（u:r:su:s0 单域 Permissive）"]
    end

    subgraph PrivPlane["特权运行时平面（独立 cgroup v2: /sys/fs/cgroup/lxa）"]
        DAEMON["lxa-daemon（静态 ARM64 Rust 单二进制）<br/>· 鉴权控制面（SO_PEERCRED + 256-bit 会话令牌）<br/>· 容器编排（CLONE_NEWNS / pivot_root / loop AUTOCLEAR）<br/>· Seccomp USER_NOTIF 信号防火墙监护线程<br/>· cgroup v2 资源配额 / 冻结 / 原子终止<br/>· APK 卸载自毁哨兵（inotify + 心跳）"]
    end

    subgraph Container["隔离 Linux 主机实例（私有 Mount NS + cgroup v2: /sys/fs/cgroup/lxa/<id>）"]
        INIT["lxa-init（轻量 Init + OpenRC/s6 + D-Bus；可选 systemd）"]
        USERSPACE["原生 ARM64 GNU/Linux（Debian / Ubuntu / Arch / Fedora）<br/>非特权桌面 UID 60000+ · 浏览器（Chromium/Firefox）· 桌面（XFCE/KDE/Labwc）· 开发栈"]
        GPUCLI["自适应 GPU 客户端驱动层<br/>Tier1: Mesa Turnip (KGSL直通) + Zink<br/>Tier2: Mesa Venus ICD / Vortek Client + Zink<br/>Tier3: llvmpipe / lavapipe 兜底"]
        SHM["liblxa-sysvshm.so（仅当内核无 SYSVIPC 时按需激活）"]
    end

    subgraph Storage["存储隔离层（/data/user/0/com.aegis.linux/files/containers/<id>/）"]
        IMG["稀疏 ext4 镜像（rootfs.img，容量硬上限，App UID + app_data_file 标签）<br/>可选 OverlayFS 只读底座 + 可写增量层（秒级回滚快照）"]
    end

    subgraph Kernel["Android 13–16 原厂 GKI 内核（5.15 / 6.1 / 6.6 / 6.12）"]
        KFEAT["CLONE_NEWNS · cgroup v2 (kill/freeze/memory) · Seccomp-BPF (USER_NOTIF)<br/>loop (AUTOCLEAR/BLKDISCARD/按需DIRECT_IO) · ext4 · OverlayFS · /dev/kgsl-3d0(仅Adreno)"]
    end

    UI <--> FG
    UI <--> DISP
    FG -- "首次按需拉起" --> SU --> DAEMON
    FG <-- "鉴权 Unix Socket" --> DAEMON
    DAEMON --> INIT --> USERSPACE
    USERSPACE --> GPUCLI
    GPUCLI -- "Tier1: 直通(仅Adreno)" --> KFEAT
    GPUCLI <-- "Tier2: memfd环形缓冲 + SCM_RIGHTS" --> VKHOST
    USERSPACE <-- "Unix Socket + DMA-BUF/memfd" --> DISP
    USERSPACE <-- "PULSE_SERVER Unix Socket" --> AUD
    USERSPACE <-- "本地 DNS / 可选 VPN 桥" --> DNS
    DAEMON -. "挂载于私有 Mount NS" .-> IMG
    DAEMON --> KFEAT
```

### 3.2 核心组件职责划分（双平面解耦）

1. **控制与交互平面（Android App — 非特权 UID `u0_aXXX`）**
   - 负责一切与 Android 框架交互的工作：Jetpack Compose 管理界面、内嵌全屏/多窗口显示画布、内置 VT100 终端、外接显示器 `Presentation`、触摸/键鼠/剪贴板、Oboe 音频播放与采集、Bionic Vulkan 宿主渲染服务、Android 原生 DNS 代理、SAF 文件导入导出与云/本地备份。
   - **关键优势**：即便 App 因 OEM 激进后台策略被杀掉，运行在独立 cgroup 中的 `lxa-daemon` 与 Linux 实例**毫发无损**；用户重新打开 App 后，1 秒内无感重连显示与终端会话。
2. **特权容器运行时平面（`lxa-daemon` — 静态链接 Rust 单二进制）**
   - 直接打包在 APK 的 `lib/arm64-v8a/liblxa_daemon.so`（Android 原生允许从 `nativeLibraryDir` 执行带可执行权限的原生二进制，**无需向 `/data/local/tmp` 或 `/system` 拷贝任何可执行文件**！）。
   - 首次需要启动容器时，App 通过 KernelSU `su` 以一次性命令拉起 `liblxa_daemon.so`，通过匿名 `stdin` 管道传入 256-bit 随机控制令牌与自身 `uid`/`pkg`；随后 `lxa-daemon` 立即：
     1. `setsid()` + 二次 `fork()` 脱离 App 进程树；
     2. 将自身迁出 `/sys/fs/cgroup/uid_<appUid>/`，迁入自建的 `/sys/fs/cgroup/lxa/supervisor`；
     3. 监听 App 私有目录内的受保护控制套接字 `/data/user/0/<pkg>/cache/run/ctrl.sock`。
   - **安全防提权闭环**：`lxa-daemon` 在每次 `accept()` 时强制校验 `SO_PEERCRED`（`cred.uid == app_uid`）**且**要求握手提交存于 App 私有 `0600` 文件（由 Android Keystore 加密保护）的会话密钥。第三方恶意 App 既无法穿过 Android DAC/SELinux MCS 访问套接字目录，也无法通过 `SO_PEERCRED` 与令牌校验，**彻底杜绝 Root 提权漏洞**。

---

## 四、 三条产品红线的架构级硬保障（Safety Proof）

本节不依赖“提醒用户小心操作”，而是以**内核强制边界**逐条证明三条红线不可被打破。

### 4.1 红线一：隔离彻底，绝不砖机（7 层纵深防线）

| 潜在致砖威胁（传统方案痛点） | AegisLinux 的内核态硬阻断机制 | 实证基础 |
| :--- | :--- | :--- |
| **1. 开机脚本 / 模块 / LKM 引发 Bootloop 或 OTA 失败** | **零开机面设计**：不写入 `/data/adb/modules`、不修改 `/system` `/vendor` `/boot`、不加载第三方 `.ko`、不注册 `post-fs-data`/`service.sh`。可选“开机自启”仅通过 Android 标准 `BOOT_COMPLETED` 广播在系统完全进入桌面后触发，且内置 **连续崩溃 2 次自动熔断禁用自启** 机制。 | KernelSU App Profile 支持纯用户态按需提权，无需模块；A/B OTA 仅校验系统分区。 |
| **2. 容器内 `root` 执行 `dd` / `mkfs` 破坏 `boot`/`super`/`userdata` 分区** | **零宿主 `/dev` 绑定 + 禁止创建设备节点**：绝不 bind-mount 宿主 `/dev`！容器内挂载全新 `tmpfs` `/dev`，仅用白名单注入最小安全伪设备（`null`、`zero`、`full`、`random`、`urandom`、`tty`、`ptmx`、`devpts`、`shm`，以及 Adreno 直通时仅白名单放行 `/dev/kgsl-3d0`）。容器内 **完全不存在** `/dev/block/*`、`/dev/sda*`、`/dev/dm-*`、`/dev/loop*`、`/dev/binder`、`/dev/mem`、`/dev/kmsg`！同时通过 `PR_CAPBSET_DROP` 永久剥离 `CAP_MKNOD`，并用 Seccomp-BPF 拦截 `mknod`/`mknodat` 创建 `S_IFBLK`/`S_IFCHR`（仍放行 `S_IFIFO`/`S_IFSOCK`），使容器内 `root` 无法伪造任何块/字符设备！ | Linux Capabilities + Seccomp-BPF 参数级过滤（GKI 强制 `CONFIG_SECCOMP_FILTER=y`）。 |
| **3. 容器内 `rm -rf /` 或破坏宿主系统文件** | **私有 Mount NS + `pivot_root` 彻底卸载宿主根**：`unshare(CLONE_NEWNS)` -> `mount("/", MS_REC \| MS_PRIVATE)` -> 挂载 `ext4` 镜像 -> `pivot_root(new_root, old_root)` -> `umount2(old_root, MNT_DETACH)`。宿主 Android `/`、`/system`、`/vendor`、`/data` 在容器命名空间中**物理不可达**；`/sys` 只读挂载并遮蔽 `/sys/power`、`/sys/firmware`、`/sys/fs/selinux`、`/sys/kernel/debug`；`/proc/sysrq-trigger`、`/proc/kcore`、`/proc/kmsg` 用只读空文件遮蔽。 | Linux `pivot_root(2)` + `MS_PRIVATE` 挂载传播隔离（原厂 GKI 全系支持）。 |
| **4. 容器内 `sudo reboot` / `insmod` / `mount` 逃逸或重启手机** | **Capability Bounding Set 永久裁剪 + Seccomp 黑名单**：进入容器前永久丢弃 `CAP_SYS_BOOT`、`CAP_SYS_MODULE`、`CAP_SYS_RAWIO`、`CAP_SYS_ADMIN`、`CAP_MAC_ADMIN`、`CAP_MAC_OVERRIDE`、`CAP_SYS_TIME`、`CAP_MKNOD`；Seccomp-BPF 拦截 `reboot`、`kexec_load`、`init_module`、`finit_module`、`delete_module`、`mount`、`umount2`、`pivot_root`、`setns`、`swapon`、`bpf`、`clock_settime` 等高危调用。`reboot`/`poweroff` 被 `lxa-init` 优雅拦截为“关闭当前 Linux 实例”。 | 永久降权后，即使容器内 `su`/`sudo` 也无法重获被丢弃的 Bounding Set 权限。 |
| **5. 原厂 GKI 缺 `PID_NS`，容器内 `kill -9 -1` 误杀 Android `system_server` 导致软重启** | **UID 隔离 + `SECCOMP_RET_USER_NOTIF` 信号防火墙**：<br>① 日常桌面/终端以非特权 UID（`60000+`）运行，且 `/proc` 挂载 `hidepid=2` 隐藏其他 UID 进程；<br>② 即使容器内切换为 UID 0，Seccomp-BPF **仅对稀有的信号类调用**（`kill`/`tkill`/`tgkill`/`pidfd_open`/`pidfd_send_signal`/`ptrace`）触发 `SECCOMP_RET_USER_NOTIF`（正常读写/计算/图形系统调用 **0 拦截、0 性能损耗**！）。`lxa-daemon` 监护线程校验目标 PID 是否属于 `/sys/fs/cgroup/lxa/<id>/cgroup.procs`：非容器 PID 一律返回 `ESRCH`；`kill(-1, sig)` 仅精确转发给当前容器 cgroup 内 PID（经 `pidfd_open` + `/proc/<pid>/cgroup` 核验后 `pidfd_send_signal`，消除 PID 复用竞态）！ | 已实证 GKI 5.15/6.1/6.6 全系支持 `SECCOMP_RET_USER_NOTIF`（Linux 5.0+）与 cgroup v2 `cgroup.procs`。 |
| **6. Linux 失控写爆 `/data` 分区导致 Android 无法开机** | **固定上限稀疏镜像 + 宿主预留水位红线**：Linux 根文件系统严格封装在设定逻辑上限（如 32GB/64GB）的 `ext4` 镜像文件内，且创建/扩容时强制保留宿主 `/data` 至少 **10% 或 8GB（取大值）安全余量**。Linux 内日志/编译写满只会触发镜像自身 `ENOSPC`，绝不会耗尽 Android `/data`。 | Linux loop + ext4 物理隔离边界。 |
| **7. Linux 内存泄漏/编译吃光 RAM 拖死 Android 系统 UI 或来电** | **cgroup v2 内存双水位护栏**：在 `/sys/fs/cgroup/lxa/<id>` 下配置 `memory.high`（默认设备总 RAM 的 55%）与 `memory.max`（默认 70%，用户可按需调节，如 16GB/24GB 红魔机型可放宽至 80%）。内存超限时由内核优先回收/终止容器内进程，**保障 Android 电话、微信、桌面永不因 OOM 卡死或重载**。 | Android GKI 5.15+ cgroup v2 `memory` 控制器。 |

> **关于自定义内核的渐进增强**：若检测到设备内核已开启 `CONFIG_PID_NS=y` / `CONFIG_UTS_NS=y` / `CONFIG_IPC_NS=y`，运行时自动叠加原生 `CLONE_NEWPID` / `CLONE_NEWUTS` / `CLONE_NEWIPC`，信号防火墙自动退让为二级冗余保险。

---

### 4.2 红线二：绝不碰用户数据 & 不干扰手机日常使用

1. **用户个人数据物理隔离（默认零挂载 `/sdcard`）**
   - Android 的 `/sdcard`（`/storage/emulated/0`）、`/data/media/0`、微信/照片/通讯录及所有其他 App 数据目录，在容器的私有 Mount NS 中**完全不存在**。
   - **安全跨端文件传输双通道**：
     - **默认通道（SAF 按需导入/导出）**：在 App 内或 Linux 文件管理器调用桥接命令（如 `lxa-open` / `lxa-export`），唤起 Android 系统原生 **Storage Access Framework (SAF)** 选择器，仅将用户明确勾选的单个文件流式复制到容器的 `~/Exchange`，绝不申请 `MANAGE_EXTERNAL_STORAGE` 全盘权限！
     - **进阶通道（显式隔离交换目录）**：用户可手动在 App 中创建一个专属空交换目录（如 `/data/user/0/<pkg>/files/exchange` 或通过 SAF 授权的单个专用子目录），支持**只读挂载开关**，绝不允许一键挂载整个 `/sdcard`。
2. **杜绝 UID 碰撞与 Android 系统干扰**
   - **实证细节**：根据 AOSP `android_filesystem_config.h`，Android 将 `0–9999` 保留给系统核心（其中 **`UID 1000` 是 `AID_SYSTEM` / `system_server`**，拥有特权且绕过 VPN！）、`10000–19999` 分配给普通应用、`20000–59999` 用于缓存/外部/共享 GID、`99000–99999` 用于隔离进程、`100000+` 用于多用户。
   - 由于原厂 GKI 默认未开启 `CONFIG_USER_NS`，若像传统 Ubuntu 那样将普通桌面用户设为 `UID 1000`，会与 Android `AID_SYSTEM` 直接碰撞！
   - **本方案硬约束**：在构建/初始化发行版 rootfs 时，将 Linux 预置普通桌面用户 UID/GID 设定在 Android 主用户完全未占用的安全区间 **`60000`（如 `60000:60000`，次级用户 `60001–64999`）**，从根源杜绝与 `AID_SYSTEM (1000)`、`AID_SHELL (2000)` 或任何已安装 Android App UID 的权限/审计/网络规则混淆！
3. **零干扰手机日常环境（保活、Play Integrity、银行 App、SELinux）**
   - 全局 SELinux 始终维持 **`Enforcing`**（依托 KernelSU 原生 `u:r:su:s0` 单域 Permissive，不执行 `setenforce 0`）。
   - **绝不全局禁用 Phantom Process Killer**（不修改 `device_config` / `settings global`），通过将 `lxa-daemon` 及容器迁入独立 cgroup v2 实现精准自保，Android 自身对其他流氓 App 的后台管控完全不受影响。
   - **绝不修改宿主 `iptables`/`ip route` 主表或 `/etc/hosts`**：避免与 Android `netd` 冲突或导致正常 Android App 断网。
   - **兼容 KernelSU 隐藏机制**：由于无任何 KernelSU 系统模块、无宿主全局挂载点，KernelSU 对银行/支付/游戏类非 Root App 的默认 `umount` 隐藏机制 100% 保持洁净。

---

### 4.3 红线三：卸载无痕（含“运行中强行卸载”的极端闭环）

传统 Root 类 Linux 工具（Linux Deploy / 各类脚本容器）最常见痛点：卸载 App 后 `/data/local/linux` 残留十几 GB 镜像、`/data/adb/modules` 残留模块、宿主机留着僵尸挂载点导致 `installd` 报 `EBUSY` 甚至误删宿主挂载内容。

AegisLinux 采用 **四重无痕保障**：

1. **单一目录边界（Single-Directory Confinement）**：
   - 全部持久化资产（磁盘镜像、快照、配置、日志）**100% 存储在 `/data/user/0/<pkg>/files/`**。
   - **绝不在 `/data/local/`、`/data/adb/`、`/sdcard/`、`/system/` 写入任何持久化文件**。
2. **原生属主与 SELinux 标签对齐（`installd` 友好）**：
   - 所有 `.img` 镜像与目录均由 **非特权 Android App 进程自身创建/预分配**（天然拥有 `<pkg>` 的 Android UID/GID 与精确的 `u:object_r:app_data_file:s0:c...,c...` MCS SELinux 标签），`lxa-daemon` 仅以打开的文件描述符挂载它，绝不在 `/data/user/0/<pkg>/` 内留下 `root:root` 或错误 SELinux 标签的文件，彻底避免 `installd` 卸载清理时遭遇 `EPERM` / SELinux AVC 拒绝。
3. **零宿主挂载 + `LO_FLAGS_AUTOCLEAR` 内核兜底**：
   - 全部挂载仅存在于隔离 Mount NS；挂载 loop 设备时强制设置 **`LO_FLAGS_AUTOCLEAR`** 并在 `mount()` 完成后立即关闭 loop 控制 FD。只要容器进程退出、Mount NS 销毁，Linux 内核自动递归 `umount` 并自动解绑释放 `/dev/block/loopX`，**永不泄露 loop 设备，永不阻塞 `installd`**。
4. **卸载自毁哨兵（Uninstall Self-Destruct Watchdog）**：
   - **场景 A（推荐路径：App 内“一键彻底卸载”）**：用户点击“彻底清理并卸载” -> App 通知 `lxa-daemon` 优雅停机 -> `cgroup.kill` -> 删除 `/sys/fs/cgroup/lxa` -> 确认 0 进程 / 0 loop 占用 -> 发起系统 `ACTION_DELETE` 卸载自身 -> Android `installd` 秒清整个 `/data/user/0/<pkg>`。
   - **场景 B（极端路径：Linux 正在后台运行时，用户直接从手机桌面长按卸载 APK）**：
     1. `lxa-daemon` 持续通过 `inotify` 监控 `/data/user/0/<pkg>`（`IN_DELETE_SELF`）及自身控制心跳；
     2. 桌面卸载触发 `installd` 移除应用目录且心跳断开后，哨兵核验包已不存在（检查 `/data/app/` 或 `pm path` 为空）；
     3. 立即执行 **应急自毁流程**：向所有 `/sys/fs/cgroup/lxa/<id>/cgroup.kill` 写 `1` -> 回收全部子进程 -> `rmdir` 删除空 cgroup 目录 -> 退出 Mount NS（内核自动释放所有挂载与 loop 设备、归还已 unlink 镜像占用的全部磁盘块）-> `lxa-daemon` 自我退出。
   - **最终状态校验**：`/data`、`/sdcard`、`/data/adb`、`/system`、`/sys/fs/cgroup`、`/dev/block/loop*` 与进程表中 **残余均为 0**。

---

## 五、 核心子系统详细设计

### 5.1 存储与镜像子系统（高性能、省空间、防损坏、一键备份还原）

1. **磁盘载体：稀疏 `ext4` 镜像（Sparse Ext4 Image）**
   - **为何选 `ext4` 而非目录直放或 `Btrfs`？**
     - 实证表明原厂 GKI 内核 **未编译 `CONFIG_BTRFS_FS`**，但 100% 内置 `CONFIG_EXT4_FS=y`、`CONFIG_OVERLAY_FS=y`、`CONFIG_BLK_DEV_LOOP=y`。
     - 相比 `/data` 目录直放：`ext4` 镜像提供完整 POSIX 权限、`suid`、硬链接、标准大小写敏感、日志防断电损坏（异常掉电重启后启动前自动 `e2fsck -p` 修复）与硬容量上限。
   - **按需空间占用 + 自动空间回收**：
     - 创建时通过 `truncate` 生成稀疏文件（例如逻辑容量 64GB，初始装完 Debian + XFCE + Chromium 实际仅占手机存储约 3.5GB）。
     - 挂载选项启用 `discard`（或空闲定期 / 手动一键执行 `fstrim`），利用已实证的 Linux 5.15+ loop 驱动 **`BLKDISCARD -> FALLOC_FL_PUNCH_HOLE`** 机制，在 Linux 内删除大型构建产物后自动将空闲物理块归还给手机 F2FS 存储。
   - **自适应 Direct-I/O 消除双缓存**：
     - 实证表明 `fscrypt` 加密 F2FS 上的 `O_DIRECT` 从 **Linux 5.18** 才原生支持。
     - 启动挂载时，`lxa-daemon` 自动探测 `ioctl(loop_fd, LOOP_SET_DIRECT_IO, 1)` 并执行一次 4KB 对齐试读：
       - **Android 14+（GKI 6.1 / 6.6 / 6.12）**：启用 `LO_FLAGS_DIRECT_IO`，绕过宿主 F2FS 页缓存，消除双倍内存占用，显著降低大内存场景下的内存压力；
       - **Android 13（GKI 5.15，如红魔 8S Pro）**：若内核返回不支持或对齐异常，自动静默回退到标准缓冲 Loop I/O，保障稳定性。
2. **双模式快照与备份还原（基于原厂 GKI `OverlayFS`）**
   - **实验/升级安全网（OverlayFS Checkpoint）**：在进行大版本 `apt dist-upgrade` 或折腾桌面环境前，用户可一键“创建检查点”。运行时将当前 `rootfs.img` 以只读挂载为 `lowerdir`，新建一个轻量稀疏 `delta.img`（ext4）挂载为 `upperdir` + `workdir`，通过原厂 GKI 内置的 `OverlayFS` 合成可写根文件系统。若折腾崩了，**1 秒丢弃 `delta.img` 无损回滚**；若确认稳定，关机后一键合并提交回主镜像。
   - **整机备份与跨机迁移**：容器冻结或冷停机后，先执行 `fstrim` 打孔去除无效零块，再以流式 `zstd` 压缩打包（仅打包有效块 + JSON 元数据 + SHA-256 校验），通过 SAF 直接导出到 U 盘 / 电脑 / 网盘；换新手机后一键导入还原完整工作环境。

---

### 5.2 多厂商 GPU 硬件加速子系统（不挑品牌的流畅桌面与浏览器核心）

移动 GPU 生态高度分裂（Adreno / Mali-Immortalis / Xclipse RDNA / PowerVR），这是以往“安卓跑 Linux”体验不佳的最大症结。本方案设计 **三级自适应渲染管线（Auto-Probed 3-Tier GPU Stack）**：

```mermaid
flowchart LR
    APP["Linux 桌面 / 浏览器 / 3D 应用<br/>(OpenGL 4.6 / GLES 3.2 / Vulkan 1.3)"]

    subgraph Tier1["Tier 1: 高通 Adreno 直通快车道（红魔 8S Pro 740 / 750 / 830）"]
        Z1["Mesa Zink (GL->Vulkan)"] --> TU["Mesa Turnip (KGSL Backend)"] --> KGSL["/dev/kgsl-3d0（零 IPC 零拷贝）"]
    end

    subgraph Tier2["Tier 2: 全品牌通用 Vulkan 桥（Mali / Immortalis / Xclipse / PowerVR / 新 Adreno）"]
        Z2["Mesa Zink (GL->Vulkan)"] --> VEN["Guest glibc Vulkan ICD<br/>(Mesa Venus / Vortek-style Proxy)"]
        VEN <-- "memfd 环形缓冲 + Unix Socket (SCM_RIGHTS)" --> VKS["Android Bionic Host Renderer<br/>(lxa-vkbridge / virglrenderer-venus)"]
        VKS --> HVK["宿主厂商原生 libvulkan.so<br/>(Android 13+ 强制标准)"]
    end

    subgraph Tier3["Tier 3: 零失败保底路径"]
        SW["Mesa llvmpipe / lavapipe (ARM64 NEON 多线程)"]
    end

    APP -->|"探测: 支持的 Adreno + 金丝雀自检通过"| Tier1
    APP -->|"探测: Mali / Xclipse / PowerVR / 未适配新 Adreno"| Tier2
    APP -->|"探测失败或用户强制省电/无头模式"| Tier3
```

1. **Tier 1 — Adreno 直通快车道（Mesa Turnip KGSL + Zink）**
   - **适用设备**：骁龙 Adreno 6xx / 7xx（含 **红魔 8S Pro 的 Adreno 740**、骁龙 8 Gen 3 Adreno 750）及已稳定的 Adreno 8xx（8 Elite Adreno 830/840）。
   - **工作方式**：容器私有 `/dev` 仅额外放行 `/dev/kgsl-3d0`；容器内预置针对 Android KGSL 编译的 Mesa Turnip Vulkan ICD + Zink Gallium 驱动（容器启动脚本自动注入 `MESA_LOADER_DRIVER_OVERRIDE=zink`、`GALLIUM_DRIVER=zink` 与对应 ICD 路径）。
   - **性能**：绕过所有跨进程序列化，Linux 原生 Vulkan 与 OpenGL 4.6（经 Zink）直接提交至 Adreno 硬件，配合 DRI3 + DMA-BUF/AHardwareBuffer 实现接近原生的 60–120 FPS 渲染。
   - **防崩溃金丝雀探测**：每次启动前先在 200ms 超时子进程内执行最小 Vulkan 实例与离屏三角形渲染自检；若遇到刚上市的新一代 Adreno 寄存器尚未被 Turnip 完美适配，自动降级至 Tier 2，绝不让用户遭遇黑屏或卡死。
2. **Tier 2 — 全品牌通用 Vulkan 桥（Host Bionic Vulkan Renderer + Guest Mesa Venus / IPC ICD + Zink）**
   - **适用设备**：**联发科天玑（ARM Mali / Immortalis）**、**三星 Exynos（Xclipse AMD RDNA）**、**Google Pixel 10（Tensor G5 PowerVR）** 及暂未被 Turnip 支持的 Adreno 机型。
   - **为何选择 Vulkan-First 桥接（Venus / Vortek 模式）而非传统 VirGL-over-GLES？**
     - 实证表明，传统 `virgl_test_server` 直接跑在 Mali GLES 上极易触发 `EGL_BAD_ACCESS` / `texImage2D` 报错，而叠加 ANGLE 又导致 GL -> VirGL -> ANGLE -> Vulkan 多重翻译损耗。
     - 本方案利用 **所有 Android 13+ 手机强制自带高版本 Bionic `libvulkan.so`** 的生态红利：在 Android 非特权 App 的原生 Bionic 进程内运行 **`lxa-vkbridge`**（基于上游 **`virglrenderer` Venus 后端**，以共享内存 `memfd` 环形缓冲 + Unix Socket `SCM_RIGHTS` 替代低效 TCP `vtest`），直接调用手机原厂 Vulkan 驱动与 `AHardwareBuffer`！
     - 容器内 glibc 应用通过上游标准的 **Mesa Venus Vulkan ICD** 获得硬件 Vulkan，并通过 **Mesa Zink** 统一承接所有 OpenGL / GLES 桌面与浏览器渲染（对移动 GPU 缺失的桌面特性如 BCn 纹理压缩按需做轻量兼容垫片）。
     - **兜底子模式**：对于极少数缺少 Venus 所需 host Vulkan 扩展的老旧/低端 GPU，才降级到 `virglrenderer + ANGLE`。
3. **Tier 3 — 保证点亮软件回退（`llvmpipe` / `lavapipe`）**
   - 任何硬件探测失败或用户开启“纯服务器/无头模式”时平滑切换，保证系统 100% 可用。
4. **桌面浏览器与常用 GUI 软件专项调优**
   - 针对 **Chromium / Firefox** 在 Android 容器中的已知实证坑点，由系统预置 Launcher Profile 自动适配：
     - 合理扩容 `/dev/shm`（默认 512MB–1GB `tmpfs`），防止多标签页共享内存耗尽崩盘；
     - 启用 GPU 合成（Firefox 开启 WebRender；Chromium 开启 `--ignore-gpu-blocklist` 与对应平台标志）；
     - 鉴于 Android 媒体硬解（MediaCodec）与 Linux VA-API 不互通，默认关闭易引发崩溃的 Linux VA-API 路径（如 `MOZ_DISABLE_VAAPI=1`），使用 ARM64 NEON 高性能软解（骁龙 8 Gen 2 / 天玑 9300+ 大核软解 4K60 H.264/VP9/AV1 游刃有余），后续阶段再探索经由主机桥接 Android `AMediaCodec` 的实验性硬解插件。

---

### 5.3 显示合成、外接显示器、音频与外设交互子系统

1. **内嵌零拷贝显示引擎（彻底告别“多 App 拼接”和 VNC 卡顿）**
   - **不再要求用户额外安装 Termux / Termux-X11 / VNC Viewer！** 显示服务器直接深度集成在 AegisLinux 单一 APK 中，基于 Android `SurfaceView` / `SurfaceControl` 渲染。
   - **协议演进双阶段（共享同一零拷贝呈现底座）**：
     - **阶段一（首发即成熟生产可用）**：内嵌低延迟 X11 显示服务端（参考 Xlorie 架构，注意开源协议隔离或独立洁净实现，支持 **DRI3 + Present + `XShmAttachFd`/`memfd` + `AHardwareBuffer` / `DMA-BUF` 零拷贝导入**），开箱即流畅运行 XFCE、LXQt、KDE Plasma、Chromium、Firefox、VS Code、GIMP、LibreOffice，支持手机原生 **120Hz / 144Hz 高刷**。
     - **阶段二（下一代 Wayland 原生合成器）**：在同一套 `SurfaceView` + `AHardwareBuffer` 渲染底座上增加 **Native Android Wayland Compositor**（实现 `wl_shm` + `zwp_linux_dmabuf_v1` -> `AHardwareBuffer` 零拷贝呈现 + 分数缩放 `wp_fractional_scale_v1` + 触控手势 + `Xwayland` 兼容），面向 KDE Plasma 6 / GNOME / Labwc 与现代 Wayland 原生浏览器。
   - **外接显示器与真桌面工作站（USB-C DP Alt Mode / Android 15–16 桌面模式）**：
     - 通过 Android `DisplayManager` 监听外接显示器插拔，利用 `Presentation` API 将 Linux 桌面以**原生外接屏物理分辨率与刷新率**（如 2K/4K 60Hz+）直接输出到显示器；此时手机本机屏幕可一键切换为 **多点触控精密触摸板 + 虚拟功能键区（Esc/Ctrl/Alt/Tab/F1-F12）**，插上一根 Type-C 线即变身随身主机。
2. **输入与桌面交互体验**
   - **键鼠全支持**：通过 Android `View.requestPointerCapture()` 支持蓝牙/USB 鼠标的相对位移、滚轮与右键菜单；原生透传物理键盘完整组合键（截获并合理处理 Android 冲突热键）。
   - **触控友好模式**：支持直点触屏模式与虚拟触控板模式一键切换、双指滚轮、长按右键、屏幕侧边悬浮工具条（唤起输入法、快捷键、缩放、切换桌面/终端）。
   - **双向剪贴板与中文输入法**：Android `ClipboardManager` 与 Linux 剪贴板（X11 `CLIPBOARD` / Wayland `wl_data_device`）实时双向同步；集成 Android 原生 IME（如搜狗/Gboard/小企鹅输入法）文本提交桥，无需在 Linux 内反复折腾 Fcitx 也能直接打中文。
3. **低延迟音频桥（Oboe / AAudio MMAP）**
   - Android App 内嵌原生 C++ 音频桥（基于 Google **Oboe**，自动走低延迟 **AAudio MMAP** 路径），在容器共享运行目录暴露标准 PulseAudio Unix Socket（`/run/lxa/pulse/native`）。
   - 容器内设置 `PULSE_SERVER=unix:/run/lxa/pulse/native`（亦支持 PipeWire `pipewire-pulse` 对接）。播放自动跟随 Android 音频路由（扬声器、蓝牙耳机、USB-C DAC、来电自动避让）；麦克风采集默认关闭，按需经 Android 运行时 `RECORD_AUDIO` 权限开启。

---

### 5.4 原厂 GKI 兼容层：Init、SysV IPC 与动态网络/VPN

1. **轻量级初始化系统（告别 `chroot` 无服务管理，同时不硬绑 `systemd`）**
   - **原厂 GKI 默认模式（无 `PID_NS`）**：内嵌轻量守护入口 **`lxa-init`** + 标准 **`OpenRC` / `s6`** 进程监管 + 系统/会话级 **`dbus-daemon`**。
     - 完整支持 SSHD、数据库、桌面会话、定时任务、后台开发服务启停，内存占用极低（<10MB），启动耗时 **< 1.5 秒**；
     - 拦截容器内 `shutdown`/`reboot`/`poweroff` 命令转为干净停机。
   - **自定义/未来内核增强模式（检测到 `PID_NS=y` + cgroup v2 委托可用）**：允许高级用户按实例勾选启用完整 **`systemd`**。
2. **无 `CONFIG_SYSVIPC` 环境的无感兼容垫片（`liblxa-sysvshm.so`）**
   - 启动时 `lxa-daemon` 自动探测一次 `shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600)`：
     - 若内核原生支持：不注入任何垫片（0 开销）；
     - 若原厂 GKI 返回 `ENOSYS`：自动在容器内激活基于 `memfd_create` + 本地 Unix Socket FD 传递实现的轻量级 glibc 垫片 `liblxa-sysvshm.so`（通过受控环境或 `/etc/ld.so.preload` 仅劫持 `shmget`/`shmat`/`shmdt`/`shmctl`），使 PostgreSQL、旧版 X11 MIT-SHM 程序与依赖 SysV 共享内存的桌面软件在原厂 GKI 上开箱即用。
3. **动态网络、DNS 与 Android VPN 无缝协同（零修改宿主 `iptables`）**
   - **动态 DNS 桥（`lxa-dnsd`）**：Android App 内监听本地环回 DNS 端口，使用 Android 原生 `ConnectivityManager` / `DnsResolver` API 解析域名，容器内 `/etc/resolv.conf` 固定指向该桥接地址。无论手机在 Wi-Fi、5G、校园网/企业内网、Captive Portal 还是 Private DNS（DoT）间如何切换，**容器内 DNS 始终自动跟随、永不断联**。
   - **网络流量双模式**：
     - **直连模式（默认）**：直走宿主 Linux TCP/IP 协议栈，本地服务监听（如浏览器访问 `127.0.0.1:3000` / 局域网 SSH）、吞吐量与延迟达到 **100% 物理网卡原生性能**；且因 GKI 5.15+ 已移除 `CONFIG_ANDROID_PARANOID_NETWORK`，无 `AID_INET (3003)` 拦截困扰。
     - **VPN 协同模式（自动感知 Android VPN）**：当 Android 侧检测到 `TRANSPORT_VPN` 激活时，为避免原厂无 `NET_NS` 条件下 `root`/容器流量绕过 Android `fwmark` 或在严格 VPN 下断网，**绝不粗暴篡改宿主全局 `iptables`/`ip rule`**（防止与 `netd` 冲突或异常崩溃污染宿主路由），而是由 Android App 内置一个零配置轻量本地代理（HTTP/SOCKS5，使用 App 自身 Android Socket 天然继承 VPN `fwmark`！），自动注入容器 `http_proxy`/`https_proxy`/`ALL_PROXY` 或可选本地透明转发桥，实现安全无痕的 VPN 流量协同。

---

## 六、 生命周期、后台保活与极端故障恢复

### 6.1 状态机与低功耗冻结

```mermaid
stateDiagram-v2
    [*] --> Stopped
    Stopped --> Starting : 用户点击启动 (e2fsck -> 探测GPU/内核 -> 挂载私有NS)
    Starting --> Running : lxa-init + 显示/音频/DNS桥就绪
    Starting --> Stopped : 启动失败 (自动回滚清理cgroup与loop)
    Running --> Frozen : 用户一键暂停 / 可选息屏空闲冻结 (cgroup.freeze=1, 0% CPU)
    Frozen --> Running : 切回桌面或唤醒 (<10ms cgroup.freeze=0)
    Running --> Stopping : 用户关机 / 容器内poweroff
    Frozen --> Stopping : 用户关机 (先thaw再优雅停机)
    Stopping --> Stopped : SIGTERM(3s) -> cgroup.kill=1 -> 退出Mount NS(自动umount+AUTOCLEAR)
    Running --> EmergencyTeardown : 哨兵检测到APK卸载
    EmergencyTeardown --> [*] : cgroup.kill=1 -> 删除cgroup -> 自我退出(零残留)
```

### 6.2 极端异常场景恢复矩阵

| 异常场景 | 系统实际表现与恢复机制 | 是否影响手机/数据 |
| :--- | :--- | :--- |
| **手机突然断电 / 强制重启 / 死机** | 重启后没有任何开机脚本运行，Android 正常秒开；下次打开 AegisLinux 启动容器前自动对 `rootfs.img` 执行 `e2fsck -p` 回放 `ext4` 日志恢复一致性。 | **零影响** |
| **OEM 激进后台杀掉 AegisLinux Android App** | `lxa-daemon` 位于独立 cgroup v2，Linux 编译/SSH/桌面进程全部存活；用户重新点开 App，凭借 `SO_PEERCRED` + Keystore 令牌毫秒级重连并恢复画面。 | **零影响** |
| **Linux 桌面卡死 / 误操作把 Linux 搞崩** | 在 Android App 中一键“强制重启实例” -> `cgroup.kill` 瞬间清场；若开启了 OverlayFS 检查点，一键 1 秒回滚至健康状态。 | **零影响** |
| **手机收到 Android 系统大版本 OTA 更新** | 系统分区与 `/data/adb/modules` 均零修改，OTA 顺畅升级；仅需用户按 KernelSU 常规流程保留 Root 权限，原有 `/data/user/0/<pkg>/files/containers/` 镜像完好无损，打开即用。 | **零影响** |
| **用户在 Linux 运行时直接从桌面强行卸载 APK** | `lxa-daemon` 卸载自毁哨兵瞬间捕获 `IN_DELETE_SELF` + 心跳中断 -> `cgroup.kill` -> 删空 cgroup -> 退出 Mount NS（内核自动释放挂载与 loop 设备），`installd` 彻底清空目录。 | **零残留、零影响** |

---

## 七、 工程技术栈与分阶段实施路线图

### 7.1 推荐技术栈（简洁、高可靠、易维护）
- **Android 宿主端**：Kotlin + Jetpack Compose（Material 3 UI）+ Android NDK C++20（显示合成 `SurfaceView`/Vulkan/EGL、Oboe 音频桥、`lxa-vkbridge`）。
- **特权容器运行时（`lxa-daemon` & `lxa-init`）**：**Rust**（静态链接 `aarch64-unknown-linux-musl`，单一零依赖二进制，内存安全，精确操控 `unshare`/`pivot_root`/`ioctl(LOOP_*)`/`seccomp`/`cgroup v2`/`inotify`）。
- **发行版供给**：直接对接官方可信镜像源（Linux Containers `images.linuxcontainers.org` / Debian / Ubuntu / Arch / Fedora 官方 ARM64 rootfs），强制校验 SHA-256 签名，内置精简预配脚本（注入安全 UID `60000`、GPU 驱动包、音频/显示/DNS 配置、一键桌面包组合）。

### 7.2 分阶段交付路线图

| 阶段 | 目标里程碑 | 核心交付能力 |
| :--- | :--- | :--- |
| **M1：基座与红线闭环（Core Engine）** | 跑通原厂 GKI 硬化容器与全部三条红线验证 | `lxa-daemon`（Rust）+ `CLONE_NEWNS`/`pivot_root` + 稀疏 `ext4`（`AUTOCLEAR`/`fstrim`/自适应 `DIRECT_IO`）+ cgroup v2（`kill`/`freeze`/`memory.max`）+ Cap Drop & `SECCOMP_RET_USER_NOTIF` 信号防火墙 + 卸载自毁哨兵 + 内置终端 + `lxa-dnsd` + Debian/Ubuntu 一键安装。 |
| **M2：流畅图形桌面与分级 GPU 加速（Desktop & GPU）** | 流畅运行桌面环境与 Chromium/Firefox 硬件加速 | 内嵌 X11/DRI3/AHardwareBuffer 显示引擎 + Tier 1（Adreno Turnip KGSL + Zink）+ Tier 2（跨品牌 `lxa-vkbridge` / Mesa Venus + Zink）+ Oboe/AAudio 音频桥 + `liblxa-sysvshm.so` + 键鼠/触控板/IME/剪贴板同步 + SAF 安全文件交换。 |
| **M3：工作站体验与运维完善（Workstation & Ops）** | 达到日常随身主力机水准 | 外接显示器 DP Alt Mode `Presentation`（手机变触控板）+ OverlayFS 检查点秒级回滚 + `zstd` 整机备份/跨机还原 + 多实例管理 + VPN 协同代理 + Arch/Fedora 支持。 |
| **M4：面向未来演进（Next-Gen）** | 拥抱 Wayland 与新一代旗舰硬件 | Native Android Wayland Compositor（+ `Xwayland`）+ 可选 `AvfBackend`（为 Android 16+ 原生 AVF 旗舰提供同界面无缝切换）+ 实验性 `AMediaCodec` 视频硬解桥接 + 可选 `Box64`/`FEX-Emu` x86_64 兼容层插件。 |

---

## 八、 关键查证来源清单（Verification References）

1. **AOSP GKI 内核配置与能力约束**：
   - AOSP `kernel/common` `arch/arm64/configs/gki_defconfig`（Android 13 `5.15` / Android 14 `6.1` / Android 15 `6.6` / Android 16 `6.12`：`CONFIG_NAMESPACES=y`、`CONFIG_OVERLAY_FS=y`、`CONFIG_BLK_DEV_LOOP=y`、`CONFIG_EXT4_FS=y`、`CONFIG_SECCOMP_FILTER=y`；`# CONFIG_PID_NS is not set`、`# CONFIG_NET_NS is not set`、`# CONFIG_SYSVIPC is not set` 及其 kABI 约束、`# CONFIG_ANDROID_PARANOID_NETWORK is not set`）。
2. **Linux 内核原语实证**：
   - Linux Kernel Documentation — Cgroup v2 (`cgroup.kill`, `cgroup.freeze`, `memory.high`/`memory.max`, 5.14+ / GKI 5.15+ 全系支持)。
   - `man7.org` — `seccomp_unotify(2)` (`SECCOMP_RET_USER_NOTIF`, Linux 5.0+)、`loop(4)` (`LO_FLAGS_AUTOCLEAR`, `LOOP_SET_DIRECT_IO`)、`pivot_root(2)`。
   - LWN / Linux 5.18 — `fscrypt` Direct I/O (`O_DIRECT` + `blk-crypto` inline encryption，5.18+ 原生支持)；Loop Driver `BLKDISCARD` -> `FALLOC_FL_PUNCH_HOLE` 稀疏空洞回收机制。
3. **KernelSU 架构与 SELinux 机制**：
   - `github.com/tiann/KernelSU` (`kernel/selinux/rules.c`：`ksu_permissive(db, KERNEL_SU_DOMAIN)`、`mlstrustedsubject`、`netdomain`)；KernelSU Official Documentation（App Profiles、LKM vs GKI、Safe Mode、Non-Root `umount`）。
4. **Android 系统机制与边界**：
   - AOSP `PhantomProcessList.java`（Android 12–16 Phantom Process Killer 基于 App UID/cgroup 进程树监控）。
   - AOSP `system/core/libcutils/include/private/android_filesystem_config.h`（UID/GID 分段：`0–9999` 系统、`10000–19999` 应用、`20000–59999` 缓存/共享、`99000–99999` 隔离、`100000+` 多用户）。
   - AOSP `netd` / `com.android.resolv` / `fwmark` 策略路由机制与 `installd` 应用目录卸载清理机制。
5. **AVF 与具体机型硬件实证**：
   - AOSP Android Virtualization Framework (AVF) 文档；红魔 8S Pro（Qualcomm SM8550 / Snapdragon 8 Gen 2 / Adreno 740 / 出厂 Android 13 / Linux 5.15）与 Android 15/16 新一代旗舰 AVF 扩展现状对比。
6. **移动多 GPU、显示与音频生态实证**：
   - Mesa 3D 官方与 Collabora 文档：Turnip（Adreno A6xx/A7xx/A8xx KGSL 后端）、Zink（OpenGL-over-Vulkan）、Venus（`virglrenderer` Vulkan 虚拟化传输协议）。
   - Android 生态实践：Termux-X11 / Xlorie（`SurfaceView` + DRI3 + `AHardwareBuffer`/`DMA-BUF`）、Winlator Vortek（glibc-to-Bionic Vulkan IPC 共享内存桥接模式）、`libandroid-shmem`（无 `SYSVIPC` 时的共享内存兼容）、Google Oboe / AAudio MMAP 低延迟音频栈、MediaTek Immortalis / Samsung Exynos Xclipse / Google Pixel 10 Tensor G5 PowerVR 硬件生态。
