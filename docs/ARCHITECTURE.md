# 新时代安卓随身高性能 Linux 主机统一架构方案（Final v1.0 终审封板）

> **产品代号**：**AegisBox**（零内核侵袭 · 盾构式安卓原生 Linux 主机平台）  
> **文档状态**：**Final v1.0 终审封板**（已完成第 1 阶段三位架构师独立盲设计、第 2 阶段 11 项实证攻防收敛、第 3 阶段首席架构师 `@coordinator` 6 项终审质证与二次核验，获 `coordinator`、`architect-1`、`architect-2`、`architect-3` 全票签字定案）  
> **目标基线**：覆盖出厂 **Android 13（GKI 5.15，如红魔 8S Pro / 骁龙 8 Gen 2 / Adreno 740）** 至 **Android 16/17+（GKI 6.1 / 6.6 / 6.12+）** 的跨品牌主流已 Root（KernelSU / KernelSU-Next / SukiSU 等 LKM 或 GKI 模式）手机  
> **三条不可妥协红线**：① **隔离彻底，绝不砖机**（含 OTA 与极端折腾）；② **绝不碰用户数据，不干扰手机日常使用**；③ **卸载无痕**（含运行中强行桌面卸载与覆盖升级场景）

---

## 1. 联网实证基线与顶层技术路线决策

### 1.1 2025–2026 关键生态与内核硬约束实证表

本架构每一项关键决策均严格建立在公开内核配置、AOSP 源码与硬件实证之上，不依赖任何“理想化桌面 Linux”臆想：

| 核查维度 | 实证现状（2025–2026 公开源码与文档） | 对架构的决定性硬约束 | 实证依据 |
| :--- | :--- | :--- | :--- |
| **Android GKI 原厂内核能力（5.15 / 6.1 / 6.6 / 6.12）** | **原生内置 (`=y`)**：`CONFIG_NAMESPACES`（含 Mount NS `CLONE_NEWNS`）、`CONFIG_CGROUPS`（含 5.14+ `cgroup.kill`/`cgroup.freeze`）、`CONFIG_SECCOMP_FILTER`（含 5.0+ `SECCOMP_RET_USER_NOTIF`）、`CONFIG_BLK_DEV_LOOP`、`CONFIG_EXT4_FS`、`CONFIG_F2FS_FS`、`CONFIG_EROFS_FS`、`CONFIG_OVERLAY_FS`、`memfd_create`、`close_range`（5.9+）、Linux 5.8+ 每挂载独立 `procfs` superblock。<br>**默认关闭 (`not set`)**：`CONFIG_PID_NS`、`CONFIG_IPC_NS`、`CONFIG_UTS_NS`、`CONFIG_NET_NS`、`CONFIG_USER_NS`、`CONFIG_SYSVIPC`、`CONFIG_BTRFS_FS`、`CONFIG_DM_SNAPSHOT`（已移除）。<br>**Landlock 分代**：`android13-5.15` 默认未启用；`android14-6.1` / `android15-6.6` / `android16-6.12` 默认启用 `CONFIG_SECURITY_LANDLOCK=y`，其中 Linux 6.12 引入 **ABI v6**（`LANDLOCK_SCOPE_SIGNAL` 与 `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`）。 | 1. **主运行时必须 100% 适配未修改的原厂 GKI**，绝不要求刷第三方内核或加载外部 `.ko`（开启 `PID_NS`/`SYSVIPC` 会改变 `task_struct` 等结构体布局破坏 GKI kABI，引发厂商驱动崩溃或 OTA 变砖）。<br>2. 必须在无 `PID_NS`/`NET_NS`/`USER_NS`/`SYSVIPC` 的原厂 5.15–6.12 内核上实现高可靠隔离与软件兼容，并**诚实界定 GKI 5.15 物理安全边界**。<br>3. 不能依赖 Btrfs / `dm-snapshot`，须基于内置 `ext4` + `overlayfs` + `loop`。 | AOSP `kernel/common` `arch/arm64/configs/gki_defconfig`；Linux Kernel Docs（Landlock ABI v6 / `cgroup.kill` / `seccomp_unotify` / `close_range` / `fs/proc/base.c`） |
| **AOSP Hybrid Cgroup v1/v2 与 `Optional` 约束** | 核查 AOSP `system/core/libprocessgroup/profiles/cgroups.json`：Android 13–15（含红魔 8S Pro）默认采用 **Hybrid 混合模式**——`/sys/fs/cgroup`（v2）**仅挂载 `freezer`**（及核心 `cgroup.procs`/`cgroup.freeze`/`cgroup.kill`），而 **`memory`（标注 `Optional: true`）挂在 v1 `/dev/memcg`**、**`cpuset` 挂在 v1 `/dev/cpuset`**、**`cpu` 挂在 v1 `/dev/cpuctl`**。Linux 严禁同一控制器同时绑定 v1 和 v2；且 v1 `/dev/cpuset` 子目录必须先拷贝父级 `cpus`/`mems` 才能迁入进程（否则 `-ENOSPC`）。 | 1. 实现 **Hybrid Cgroup v1/v2 动态适配层**；<br>2. v1 `cpuset` 必先拷贝父级 `cpus`/`mems`；<br>3. 增加 **三级内存保护兜底**（v2 `memory.max` → v1 `/dev/memcg` → 客体进程 `oom_score_adj=+500` + RSS 水位监控）。 | AOSP `system/core/libprocessgroup/profiles/cgroups.json`；Linux Cgroup v1/v2 Docs |
| **AVF / KVM 虚拟化碎片化** | 尽管 Android 15/16+ Linux Terminal（AVF/`crosvm`）正从 Pixel 逐步扩展至 2025/2026 部分新一代旗舰，但 **红魔 8S Pro（SM8550 / 骁龙 8 Gen 2 / Android 13 / GKI 5.15）** 及大量零售高通/OEM 机型由 EL2 **Gunyah Hypervisor** 管控，固件封锁 non-pVM，`/dev/kvm` 不存在。 | **AVF 不能作为通用主路线**；仅作为 v2.0+ 远期架构预留的 `RuntimeBackend` 可选插件接口（Tier 3）。 | AOSP AVF Docs；高通 Gunyah / 红魔 8S Pro `vm info` 社区实证 |
| **KernelSU 机制、跨分支兼容与 SELinux Enforcing 跨域限制** | 1. KernelSU（含 KernelSU-Next / SukiSU）采用 **Metamodule 架构**（单 Metamodule 约束）+ 白名单 **App Profile** + LKM 模式（仅修补 `init_boot.img` 保留原厂内核）。<br>2. `tiann/KernelSU/kernel/selinux/rules.c` 将 `u:r:su:s0` 设为**单域 Permissive** 并赋予 `mlstrustedsubject`/`netdomain`，**无需关闭全局 SELinux**。<br>3. **关键约束**：主 App 处于严格 **Enforcing 的 `u:r:untrusted_app:s0:c...`**。在零全局 `sepolicy.rule` 修改下，`untrusted_app` 主动 `connect()` `su` Socket 触发 `denied { connectto }`；经 `SCM_RIGHTS` 接收 `su` 分配的 `DMA-BUF`/`memfd`/`sync_file` FD 触发 **`avc: denied { use } tclass=fd`**！ | 1. **绝对零 KernelSU 模块、零 `/data/adb/` 写入、零全局 `sepolicy.rule`、全局 SELinux 恒为 `Enforcing`**；仅经标准 `su` 提权接口拉起守护进程，**不硬编码任何分支私有 `ioctl`**。<br>2. 采用**反转建连 + App 预分配 `AHardwareBuffer` 交换链 + 独立 `u:r:su:s0` 呈现进程 `aegis-presenter`（域内完成 Fence 等待，零 `su:fd` 越域）**。 | `github.com/tiann/KernelSU`（`kernel/selinux/rules.c`）；KernelSU Docs；Android SELinux `tclass=fd` 实证；Android NDK `AHardwareBuffer_sendHandleToUnixSocket` & `ASurfaceTransaction_setBuffer` |
| **Android UID、网络、VPN 与保活机制** | 1. AOSP `android_filesystem_config.h`：**`UID 1000` 为 `AID_SYSTEM`（`system_server`）**、`10000–19999` 为普通 App、`20000–59999` 为缓存/共享、`90000–99999` 为隔离进程、`100000+` 为多用户；**`8000–9996` 为低于 `AID_APP_START (10000)` 的未分配安全区**。<br>2. Android 15+ `netd.c` eBPF 四条防火墙链（`BACKGROUND_MATCH`/`POWERSAVE_MATCH`/`DOZABLE_MATCH`/`RESTRICTED_MATCH`）通过 `is_system_uid(uid)`（`(uid % 100000) < 10000`）放行系统/未分配低段 UID；同时 `VpnService` 通过 `ip rule uidrange 10000–19999` 路由，非 App UID 需经 App-UID 代理或 Socket FD 经纪人方可自动走 VPN；且 glibc `/etc/resolv.conf` 硬编码 **53 端口**。<br>3. `PhantomProcessList.java` 仅监控 App UID（`>=10000`）对应 cgroup 子树（超 32 子进程即 `SIGKILL`）。 | 1. 桌面容器普通用户固定分配 **`UID 8000 + inst_id`**（`8001..=8999`，处于 AOSP 未分配 `8000..=9996` 安全区，同时满足 `is_system_uid(uid)` 与 16 位 UID/`useradd`/USTAR 兼容，保留 `GID 3003` 作兜底）；OCI 容器分配合成高 UserId 100-ID 块 `200_008_000..=1_999_908_099`。<br>2. 桌面主机（默认 `Transparent`）、OCI 容器与 Pod 统一运行于 **`AnyIP-lo + TPROXY + App 铸造 Socket FD Broker + epoll`** 透明网络引擎，原生支持 TCP/UDP/IPv6 与 `VpnService`（零改宿主 `iptables`），配合 `127.0.53.1:53` 本地 DNS 转发及休眠态 256 连接上限 `VpnProxyBridge` 回退。<br>3. 守护进程与容器迁入 `/sys/fs/cgroup/aegis/`，**不修改全局 `device_config`** 即 100% 免疫 Phantom Process Killer。 | AOSP `android_filesystem_config.h`、`netd.c`、`PhantomProcessList.java` |
| **存储 F2FS+FBE、`/dev/ashmem` 与 16KB 页大小** | 1. Android `/data` 为 F2FS + `fscrypt`（FBE）；在稀疏 `fscrypt` 文件上开 `LO_FLAGS_DIRECT_IO`（`O_DIRECT`）在 5.15 不支持，在 5.18–6.6 存在动态块分配掉电 NAT/SIT 元数据不一致风险；而 `fstrim` → `BLKDISCARD` → `FALLOC_FL_PUNCH_HOLE` 可安全回收稀疏空洞。<br>2. `/dev/ashmem` 自 Linux 5.18 移除，全面转向 `memfd_create`。<br>3. Android 15/16+ 引入 **16KB 页大小 (`CONFIG_ARM64_16K_PAGES`)**：所有 APK 原生 `.so` 须 16KB ELF 对齐，4KB 编译的 `jemalloc`（Firefox/`rustc`/Redis）会崩溃；`ext4` 支持 `blocksize <= pagesize`。 | 1. 稀疏 `ext4` 镜像**统一格式化 `-b 4096`**（保证 4KB/16KB 机型间备份双向可迁移），**默认禁用 `O_DIRECT`** 走安全日志模式（仅非稀疏预分配固定镜像 + GKI 6.6+ 可选开启）。<br>2. SysV SHM 垫片严格基于 `memfd_create`。<br>3. 宿主二进制用 NDK r27+ `aarch64-linux-android` 编译（原生 16KB 对齐 + 原生 `__system_property_wait`），并提供 16KB 容器分配器兼容仓。 | Linux 5.18 `fscrypt`/ashmem 变更；Android Developers 16KB Page Size 指南；`jemalloc` `LG_PAGE=14` 实证；Linux `loop(4)` 文档 |
| **全品牌移动 GPU 生态与零拷贝边界（2025–2026）** | 1. **高通 Adreno 6xx/7xx/8xx**（红魔 8S Pro Adreno 740 / 750 / 830）：**Mesa Turnip（KGSL `/dev/kgsl-3d0`）+ Zink** 已成熟，且 Android KGSL 版 Turnip 同时支持 `VK_EXT_external_memory_dma_buf` 与 `VK_ANDROID_external_memory_android_hardware_buffer`。<br>2. **消费级高通/联发科原厂闭源 `libvulkan.so`/`libEGL.so`** 强制实现 `VK_ANDROID_external_memory_android_hardware_buffer`，但**不普遍暴露裸 Linux `VK_EXT_external_memory_dma_buf` / `EGL_EXT_image_dma_buf_import`**。<br>3. **全品牌通用底座**：100% Android 13+ 机型强制具备标准 Bionic `libvulkan.so`，上游 **`virglrenderer`** 已支持 **Venus AHB 导出** 与 **VirGL+ANGLE** 双后端。 | 1. **Track 1（高通 Adreno 快车道）**：由 `aegis-presenter` 加载 Turnip 完成 `DMA-BUF → App AHardwareBuffer` GPU Blit（或动态探测宿主直导，协商失败自动退化至 `XShmAttachFd` `memfd` 防黑屏）。<br>2. **Track 2（全品牌默认主力）**：聚焦**单一上游标准栈 `virglrenderer`（Venus AHB over `memfd` 共享环，不兼容旧驱动复用同套 `virglrenderer` VirGL+ANGLE）**，直接绑定渲染至 App `AHardwareBuffer`（省去额外 Blit）；**移除并行自研代理与 `PanVK-kbase` 主干维护**（仅留外部驱动插件槽）。 | Mesa Turnip/Zink/Venus 文档；`virglrenderer` AHB 导出源码；Pixel 10 PowerVR / Exynos Xclipse / Mali 实证 |

### 1.2 顶层技术路线否决与选定结论

| 候选路线 | 性能 | 覆盖 Android 13（红魔 8S Pro）及全品牌 | 红线 1（绝不砖机） | 红线 2（绝不碰数据） | 红线 3（卸载无痕） | 裁决 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **PRoot（用户态 ptrace）** | 差（3×–10× 损耗） | 极高 | 高 | 中 | 高 | **否决**：浪费 KernelSU 权限，难当高性能主机 |
| **传统裸 Chroot（Linux Deploy）** | 极高 | 高 | **极差** | **差** | **差** | **否决**：全面触碰三条红线 |
| **强制 LKM / 第三方定制内核** | 极高 | 中低（强绑 KMI） | **高风险**（OTA 易变砖） | 高 | **差**（残留模块） | **否决**：违背红线 1、红线 3 与通用性 |
| **AVF / KVM 虚拟机主路线** | 高（内存开销较大） | **差**（高通 Gunyah 封锁 non-pVM） | 极高 | 极高 | 高 | **否决为主引擎**（仅保留 v2.0+ Tier 3 插件接口） |
| **本终审方案：AegisBox 零侵袭硬化自适应容器** | **近 100% 原生**（常规通道 0% 拦截开销） | **100% 通用**（原厂 GKI 5.15–6.12+ 全覆盖） | **最高**（零开机面 + 8 层内核防线） | **最高**（私有 Mount NS + 零 `/sdcard` + 零敏感权限） | **最高**（单私有目录 + 双条件卸载哨兵 + 零 `/data/adb`） | **唯一选定核心架构** |

---

## 2. 系统总体架构与组件解耦

系统采用**四平面严格解耦**设计，做到“单 APK 安装即用、零系统分区改动、零第三方 App 拼接（免装 Termux/Termux:X11/VNC）、零全局 SELinux 修改”：

```mermaid
flowchart TB
    subgraph AppPlane["1. 控制与交互平面：AegisBox App（u:r:untrusted_app:s0:c..., Enforcing, 零存储权限）"]
        UI["Jetpack Compose 控制台 & 内置 PTY 终端 & 镜像/快照管理"]
        FGS["ForegroundService（状态通知 · 电量/温控策略 · ACTION_SHUTDOWN）"]
        SC["SurfaceView / ASurfaceControl 显示槽 & USB-C DP 外接屏 Presentation<br/>本进程分配三缓冲 AHardwareBuffer 交换链 · 键鼠捕获 · IME 桥 · 剪贴板"]
        AUD["Oboe / AAudio MMAP 音频服务（监听 /cache/run/ct_id/pulse.sock）"]
        NET["Android DnsResolver 后端 + App-Minted Socket FD Broker (net_relay.sock) + AegisNetworkMonitor + 休眠态 VpnProxyBridge 回退"]
        SAF["Android SAF 文件投递 & 备份导入导出（DocumentsProvider）"]
    end

    subgraph KSU["KernelSU 跨分支标准授权层（仅标准 su + App Profile · 零模块 · 零 /data/adb · 零私有 ioctl）"]
        SU["按需 su 提权（u:r:su:s0 单域 Permissive，全局 SELinux 恒为 Enforcing）"]
    end

    subgraph DaemonPlane["2. 特权运行时平面：aegisd（Rust aarch64-linux-android, libaegisd.so, 16KB 对齐, <2MB, PR_SET_DUMPABLE=0）"]
        RPC["反向连接 App 控制 Socket（SO_PEERCRED + Keystore 256-bit 双向令牌）"]
        ORCH["容器编排器（CLONE_NEWNS / pivot_root / close_range / loop AUTOCLEAR）"]
        CG["Hybrid Cgroup v1/v2 控制器（含 v1 cpuset 父拷贝 + 无 memcg 时的客体 oom_score_adj=+500 兜底）"]
        GUARD["双看门狗：__system_property_wait(sys.shutdown.requested)<br/>+ 双条件 AND 卸载自毁哨兵（防覆盖升级误杀）"]
        ADM["Admin 通道经纪人（sudo 代理 · L3 aegis-anchor / L1-L2 setns 派生 · Landlock / 全分支 USER_NOTIF）"]
        DNSFWD["二级 DNS 入口（绑定 127.0.53.1:53，避开 Clash/AdGuard，转发至 App DnsResolver）"]
    end

    subgraph PresenterPlane["3. 独立图形/GPU 呈现平面：aegis-presenter（独立 u:r:su:s0 进程, PR_SET_DUMPABLE=0, 崩溃与 GPLv3 隔离）"]
        DISP["v1.0: 独立进程 Xlorie (DRI3+Present+XShmFd, GPLv3 进程隔离)<br/>v2.0+ 预留: 自研宽松协议 Native Android Wayland Compositor"]
        VKH["Track 1: Turnip Blit (DMA-BUF -> App AHB) / 动态直导 / memfd 兜底<br/>Track 2: 上游 virglrenderer (Venus AHB 直渲至 App AHB / VirGL+ANGLE)"]
        FENCE["零越域同步器：域内 vkWaitForFences / sync_wait (<0.3ms) -> 仅发 8B FrameReady"]
    end

    subgraph GuestPlane["4. 隔离客体 Linux 平面（私有 Mount NS + 稀疏 ext4 -b 4096 镜像）"]
        INIT["aegis-init（静态 musl）+ s6/OpenRC + dbus + systemctl 垫片<br/>（Tier 2 内核支持 PID_NS 时自动升档原生 systemd）"]
        LANEA["常规桌面/终端通道（Lane A：UID 8000+inst_id，setsid）<br/>丢 CAP_KILL · NO_NEW_PRIVS · 纯静态 BPF (0 USER_NOTIF 开销) · procfs hidepid=2,gid=65533"]
        LANEB["按需管理通道（Lane B：UID 0，setsid，经 sudo 代理派生）<br/>procfs hidepid=2,gid=65533 + L3 Landlock v6 / L2 Landlock+USER_NOTIF / L1 RO procfs+静态核心遮罩+USER_NOTIF"]
        GPUC["自适应 GPU 客户端：Track 1 Turnip(KGSL)+Zink · Track 2 Mesa Venus/Virpipe+Zink · Track 3 llvmpipe"]
        SHM["/dev/shm (tmpfs) + memfd 版 libaegis-sysvshm.so（按需注入）"]
    end

    subgraph Vault["单一持久化保险库：/data/user/0/<pkg>/files/vault/（App 自建，原生 app_data_file MCS 标签）"]
        IMG["instances/<id>/rootfs.img（稀疏 ext4 -b 4096）+ 可选单层 OverlayFS base.img(RO)+delta.img(RW)"]
    end

    FGS -- "首次按需拉起" --> SU --> DaemonPlane
    RPC -- "反转建连（su -> untrusted_app）" --> FGS
    SC -- "AHardwareBuffer_sendHandleToUnixSocket()" --> FENCE
    FENCE -- "8B FrameReady (acquire_fence=-1)" --> SC
    GPUC <-- "同域 su->su DMA-BUF / memfd 零拦截" --> PresenterPlane
    GuestPlane -- "反转建连 /run/aegis/host/pulse.sock" --> AUD
    GuestPlane -- "127.0.53.1:53" --> DNSFWD --> NET
    ORCH -. "仅挂载于私有 Mount NS" .-> IMG
    ORCH --> GuestPlane
    CG -.-> GuestPlane
```

### 2.1 编译目标、二进制分发与 KernelSU 跨分支规范

| 原生二进制 | 编译目标（Target） | 打包与位置 | 设计考量 |
| :--- | :--- | :--- | :--- |
| **`aegisd`**（宿主特权守护进程） | Rust **`aarch64-linux-android`**（NDK r27+，强制 `-Wl,-z,max-page-size=16384`） | `lib/arm64-v8a/libaegisd.so`（`useLegacyPackaging = true` 解压于只读 `nativeLibraryDir`） | 动态链接每台 Android 13–17 设备必有的 `/system/lib64/libc.so`，原生调用 **`__system_property_wait("sys.shutdown.requested")`**、体积极小（<2MB）、原生 16KB ELF 对齐、**不向 `/data/local` 或 `/data/adb` 复制任何文件**、卸载 APK 自动随目录销毁；**启动首行强制调用 `prctl(PR_SET_DUMPABLE, 0)`** 且保留受保护低 `oom_score_adj`（`-500`）。 |
| **`aegis-presenter`**（独立显示/GPU 呈现进程） | C++20 / Rust **`aarch64-linux-android`**（NDK r27+，16KB 对齐） | `lib/arm64-v8a/libaegis_presenter.so` | 链接 NDK `libandroid.so` / `libvulkan.so` / `libEGL.so` / `AHardwareBuffer` API；**启动首行强制调用 `prctl(PR_SET_DUMPABLE, 0)`**；独立进程彻底攻克 SELinux `Enforcing` 跨域 FD 限制，同时隔离 GPU 驱动崩溃与 GPLv3 传染边界。 |
| **`aegis-init` & `aegis-sudo`**（容器内部辅助） | Rust 静态链接 **`aarch64-unknown-linux-musl`**（强制 `-C link-arg=-Wl,-z,max-page-size=16384`） | 启动时只读 bind-mount 注入容器 `/run/aegis/bin/` | 脱离宿主 Bionic 与客体发行版 glibc 版本差异，通吃 Debian/Ubuntu/Arch/Fedora/Alpine，原生 16KB 页兼容。 |

- **KernelSU 跨分支兼容规范**：主 App 严格且仅通过标准 `su` 提权接口拉起 `libaegisd.so`，**不硬编码官方 KernelSU、KernelSU-Next 或 SukiSU 任一分支的私有 `ioctl` 或内部路径**，保障跨分支长期兼容。

---

## 3. SELinux `Enforcing` 零修改策略下的跨域通信与零拷贝渲染

这是保证“**全局 SELinux 恒为 `Enforcing`、零 `sepolicy.rule` 修改、躲避网银 App `DirtySepolicy`/App Zygote 探针、同时实现 120Hz 零拷贝硬件渲染**”的核心机制：

### 3.1 反转建连、容器侧 DAC 可达性与双向强鉴权
1. **全部宿主侧 Socket 均由非特权 App (`untrusted_app`) 创建并 `listen()`** 于 `/data/user/0/<pkg>/cache/run/`（严格采用**文件系统路径 Unix Socket**，严禁跨界抽象命名空间 `@...` 以避免被 Landlock ABI v6 `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET` 误拦；目录与 Socket 节点自带原生 `<pkg>` UID 与 `u:object_r:app_data_file:s0:c...,c...` MCS 标签，监听 Socket 主体域为 `untrusted_app`）。
   - **跨 `pivot_root` + 无 `CAP_DAC_OVERRIDE` 的容器侧可达性闭环**：App 为每个实例创建独立空子目录 `/data/user/0/<pkg>/cache/run/ct_<id>/`（外层 `/data/user/0/<pkg>` 受 `0700` 与 SELinux MCS 保护，第三方 App 无法穿越），`aegisd` 在 `pivot_root` 前**仅将该单一 Socket 子目录** bind-mount 至容器 `/run/aegis/host/`（绝不暴露 `vault/` 或父目录）；其中供容器直连的音频 Socket（`/run/aegis/host/pulse.sock`）设 `0666` + 随机 Session Token 鉴权，确保已 `pivot_root` 且丢弃 `CAP_DAC_OVERRIDE` 的 Lane A (`UID 8000+`) 既可物理触达并通过 DAC 校验，又处于 `new_root` 内天然兼容 Landlock。
2. `aegisd`、`aegis-presenter` 及容器进程（`u:r:su:s0`，KernelSU 单域 Permissive）**主动向 App Socket 发起 `connect()`**：
   - `su → untrusted_app` 的 `connectto` 由 `su` 单域 Permissive 放行；
   - App 侧 `accept()` 的连接继承监听端 `untrusted_app` 上下文，App 读写属 `untrusted_app → untrusted_app`，**在严格 `Enforcing` 下 0 条 AVC denial**。
3. **防恶意第三方 App 提权**：首次 `su` 拉起 `aegisd` 时，App 通过匿名 `stdin` 管道注入 256-bit 随机控制令牌（加密持久化于 Android Keystore 保护的 `0600` 私有文件供重启重连）及自身 `app_uid`；`aegisd` 每次连接强制核验 `SO_PEERCRED`（`cred.uid == app_uid`）+ 256-bit 双向令牌挑战。

### 3.2 App 预分配 `AHardwareBuffer` 交换链 + 域内同步零拷贝显示管道
彻底消除 `avc: denied { use } scontext=u:r:untrusted_app tcontext=u:r:su tclass=fd`，并打通 Track 1 / Track 2 两条真实可跑通的零拷贝数据流：

1. **App 端分配**：App（`untrusted_app`）按 `SurfaceView` / 外接屏 `Presentation` 分辨率调用 `AHardwareBuffer_allocate()` 预分配三缓冲 `AHardwareBuffer` 交换链（`USAGE_COMPOSER_OVERLAY | USAGE_GPU_COLOR_OUTPUT | USAGE_GPU_SAMPLED_IMAGE`），经 NDK **`AHardwareBuffer_sendHandleToUnixSocket()`** 传给 `aegis-presenter`（`su` 域使用 `untrusted_app` FD 合法）。
2. **两条真实零拷贝渲染通道（修补宿主闭源驱动缺 `dma_buf` 扩展断链）**：
   - **Track 2（全品牌默认 Bionic `libvulkan.so` 桥 — 上游 `virglrenderer` Venus AHB）**：`aegis-presenter` 直接使用厂商 Bionic `libvulkan.so`（Android 13+ 100% 强制实现 `VK_ANDROID_external_memory_android_hardware_buffer`）将渲染目标**直接绑定至 App 预分配的 `AHardwareBuffer`**，连额外 Blit 都省去！
   - **Track 1（高通 Adreno Turnip 直通快车道）**：因消费级闭源 `libvulkan.so`/`libEGL.so` 并不普遍暴露裸 Linux `VK_EXT_external_memory_dma_buf` / `EGL_EXT_image_dma_buf_import`，明确三级运行时探测选路：
     1. **首选零拷贝路**：Track 1 启用时，`aegis-presenter` 合成 Blit 路径加载 **Turnip** 自身（已实证 Android KGSL 版 Turnip 同时具备 `VK_EXT_external_memory_dma_buf` 与 `VK_ANDROID_external_memory_android_hardware_buffer`）完成 `客体 DMA-BUF → App AHardwareBuffer` 的单次 GPU Blit（或复用 Termux:X11 已验证的 Turnip WSI `AHardwareBuffer`/gralloc 分配路径）；
     2. **动态探测次选**：若宿主 `libEGL`/`libvulkan` 运行时探测支持 `EGL_EXT_image_dma_buf_import` / `VK_EXT_external_memory_dma_buf` 则直导；
     3. **防黑屏兜底**：若 OEM 魔改 Gralloc 导致零拷贝协商失败，自动平滑退化至 `XShmAttachFd` (`memfd`) 零越域共享内存呈现，绝不黑屏。
3. **域内 Fence 等待（零 `su:fd` 越域）**：`aegis-presenter` 在独立异步完成线程中于**自身 `u:r:su:s0` 域内完成 `vkWaitForFences` / `sync_wait`**（旗舰 GPU 屏幕级合成 <0.3ms），**绝不将 `su` 域创建的 `sync_file` acquire fence FD 传给 App**；落盘后仅经 App Socket 发送 8 字节 `FrameReady{buffer_idx, seq}`。
4. **App 零撕裂上屏**：App 对**自身拥有**的 `AHardwareBuffer[buffer_idx]` 调用 **`ASurfaceTransaction_setBuffer(tx, sc, ahb[idx], /*acquireFenceFd=*/-1)`** 交 SurfaceFlinger / HWC 硬件合成（`untrusted_app → untrusted_app` 合法），支持本机与外接屏 **60Hz / 120Hz / 144Hz** 刷新。

---

## 4. 自适应分级硬化容器引擎（红线一与核心隔离证明）

`aegisd` 启动实例前自动运行硬件与内核探针（检测 `unshare()`、`landlock_create_ruleset(VERSION)`、`/proc/mounts` cgroup 布局、`sysconf(_SC_PAGESIZE)`、`shmget` 可用性与 GPU 型号），匹配执行档位：

- **Tier 1（v1.0 全原厂 GKI 通用主档，覆盖 100% Android 13–17 原厂内核）**：零改内核、双执行通道 + 8 层内核防线 + `s6`/OpenRC + `dbus` + `systemctl` 兼容垫片。
- **Tier 2（全命名空间自动无感升档）**：当内核已启用 `CONFIG_PID_NS`/`UTS_NS`/`IPC_NS`/`SYSVIPC` 时自动叠加原生命名空间，支持勾选原生 **`systemd` (PID 1)** 并卸除冗余垫片。
- **Tier 3（v2.0+ 远期预留 `RuntimeBackend` 插件接口）**：架构预留统一抽象，不在 v1.0 交付范围内，供未来原生开放 AVF non-pVM 的旗舰按需扩展。

### 4.1 Tier 1 公共基础隔离层
1. **私有 Mount NS + `pivot_root` + 防 FD 泄漏（Anti-`CVE-2024-21626`）**：
   - `unshare(CLONE_NEWNS)` → `mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL)` 切断向宿主机挂载传播；
   - 在私有内存 `tmpfs` 下挂载容器 `ext4` 镜像 → `pivot_root(new_root, old_root)` → `chdir("/")` → `umount2(old_root, MNT_DETACH)`；
   - `aegisd` 全程默认 `O_CLOEXEC`，在进入容器 `exec` 前强制执行 **`close_range(3, ~0U, 0)`**（Linux 5.9+ / GKI 5.15+ 全系内置），彻底消灭宿主目录 FD 经 `/proc/self/fd` 泄露逃逸。
2. **极简白名单合成 `/dev` 与脱敏 `/sys`、独立 `procfs`**：
   - 严禁 bind-mount 宿主 `/dev`！在容器内建独立 `tmpfs` `/dev`，仅白名单注入 `null`、`zero`、`full`、`random`、`urandom`、`tty`、`ptmx`、独立 `devpts` (`newinstance`)、独立 `tmpfs` `/dev/shm`（默认 512MB–1GB 防浏览器崩盘），以及仅当 Track 1 高通直通启用时白名单放行 `/dev/kgsl-3d0` + `/dev/dma_heap/system`。**绝对不存在 `/dev/block/*`、`/dev/loop*`、`/dev/mem`、`/dev/kmsg`、`/dev/binder`、`/dev/hwbinder`、`/dev/socket/*`**。
   - `/sys` 只读挂载并遮蔽 `/sys/power`、`/sys/firmware`、`/sys/fs/selinux`、`/sys/kernel/debug`、`/sys/kernel/uevent_helper`、`/sys/block`。
   - **独立 `procfs` + 非零占位 `gid=65533`（防 `UID 0 / GID 0` 绕过 `hidepid=2`）**：利用 Linux 5.8+ `procfs` 每挂载独立 superblock 特性（绝不污染宿主 `/proc`），容器内挂载 **`mount -t proc -o hidepid=2,gid=65533,nosuid,nodev,noexec`**（因 `fs/proc/base.c` `has_pid_permissions()` 在省略 `gid=` 时默认 `pid_gid=0`，不设占位组会让 Lane B `UID 0 / GID 0` 静默绕过 `hidepid=2`！设未占用 `gid=65533` 并丢弃 `CAP_SYS_PTRACE` 后，内核强制走 `ptrace_may_access()`，**全部 Android 普通 App `10000+`（微信/网银）与 `AID_SYSTEM 1000` 即使对 Lane B `UID 0` 也彻底 `ENOENT` 不可见**），同时遮蔽 `/proc/sysrq-trigger`、`/proc/kcore`、`/proc/kmsg`、`/proc/keys`、`/proc/acpi`、`/proc/scsi` 及 `/proc/sys/kernel`。
3. **Android UID 零碰撞映射**：
   - 预置普通桌面用户按实例顺序分配 **`UID 8000 + inst_id` / `GID 8000 + inst_id`**（`8001..=8999`，处于 AOSP `8000–9996` 未分配安全区且满足 Android 15+ `netd` `is_system_uid(uid)` 放行全部 4 条防火墙链），彻底杜绝与 `AID_SYSTEM (1000)` 碰撞及多实例跨界干扰；按需附加 `GID 3003` 兼容极少数魔改 OEM 内核。
4. **Hybrid Cgroup v1/v2 统一资源墙、v1 必踩坑修复与三级内存保护兜底**：
   - **v2 统一锚点（全版本必选）**：在 `/sys/fs/cgroup/aegis/inst_<id>/` 建立独立切片（脱离 Android `/sys/fs/cgroup/uid_<app_uid>`，免疫 Phantom Process Killer 与 App Freezer，**零修改 `device_config`**），用于全量进程追踪（`cgroup.procs`）、毫秒级冻结/解冻（`cgroup.freeze`）及停机原子清场（`cgroup.kill = 1`）。
   - **v1/v2 动态探测与坑点修复**：启动时解析 `/proc/mounts` 与 `/sys/fs/cgroup/cgroup.controllers`：
     - **大小核 / CPU 调度**：v2 写 `cpuset.cpus`/`cpu.max`；Hybrid 模式路由至 `/dev/cpuset/aegis/inst_<id>/` 与 `/dev/cpuctl/aegis/inst_<id>/cpu.shares`，且新建 v1 `/dev/cpuset/aegis/inst_<id>` 后**强制先从父目录拷贝 `cpuset.cpus` 与 `cpuset.mems` 再迁入进程**（根治 `-ENOSPC` 报错）。
     - **三级内存保护兜底（应对 `cgroups.json` `memory` 为 `Optional: true`）**：
       1. 优先 v2 `memory.high`（默认 55% RAM）/ `memory.max`（默认 70% RAM，大内存机型可调至 80%）；
       2. 次选 v1 `/dev/memcg/aegis/inst_<id>/memory.soft_limit_in_bytes` 与 `memory.limit_in_bytes`；
       3. 若个别 OEM 机型既无 `/dev/memcg` 又因 v2 根域有进程导致写 `+memory` 报 `EBUSY`：自动为**容器客体进程单独设置 `oom_score_adj = +500`**（确保 `lmkd` 危机时优先回收容器而不杀 Android 来电/桌面；**严禁波及 `aegisd` 自身，守护进程始终保持受保护低分值 `-500`**）+ `aegisd` 用户态 RSS 水位监控告警。
   - **双树同步清理**：停机与卸载时同步销毁 v2 与所有已创建的 v1 切片目录。

### 4.2 双执行通道架构（全版本零 `sudo` 破坏、零 `tgkill` 抖动、防 `/proc/*/mem` 注入与全分支信号防火墙）

| 隔离维度 | **Lane A：常规桌面与终端通道（默认，99.9% 运行时间）** | **Lane B：Admin 管理通道（按需经 `aegis-sudo` 代理派生）** |
| :--- | :--- | :--- |
| **运行身份与会话隔离** | **`UID 8000 + inst_id`**（`8001..=8999`），启动必调 **`setsid()`** 使容器 PGID 与宿主机严格分离 | **`UID 0`**，派生必调 **`setsid()`** 独立 PGID；容器内 `/usr/local/bin/sudo` 为无 SUID 代理，经受限 Socket 向 `aegisd` 申请（核验 `SO_PEERCRED == 8000+inst_id` + 可选密码/生物识别） |
| **精确派生与降权时序** | **L3（GKI 6.12+，Landlock ABI ≥ 6）**：由完成 `pivot_root`、`prctl(PR_SET_DUMPABLE, 0)`、已丢弃 `CAP_SYS_ADMIN` 并一次性施加容器共享 Landlock ABI v6 规则集的 `aegis-anchor` 派生；**L1/L2（GKI 5.15–6.6）**：由 `aegisd` 直接派生。<br>随后子进程立即永久丢弃全部高危能力（含 `CAP_KILL`、`CAP_SYS_ADMIN`、`CAP_DAC_OVERRIDE`、`CAP_SYS_PTRACE`）→ 切 `UID/GID 8000+inst_id` → `PR_SET_NO_NEW_PRIVS` → 静默装静态 BPF → `close_range(3, ~0U, 0)` → `exec` `aegis-init`。 | **仅 L3（Landlock ABI ≥ 6）**：由同容器共享父 Landlock 域的 `aegis-anchor` 派生（天然共享父域允许同容器发信号，且 L3 无需 `CAP_SYS_ADMIN`）。<br>**L1 / L2（GKI 5.15–6.6）**：由容器外持有 `CAP_SYS_ADMIN` 的 `aegisd` 直接派生：`setns(容器 Mount NS)` →（L1 建子 Mount NS 挂只读 `procfs` + 静态遮罩宿主核心 `UID 0` PID 目录）→ `chdir("/")` → `close_range(3, ~0U, 0)` → 永久裁剪 `CAP_SYS_ADMIN` 及全部危及宿主能力（保留最小包管理集：`CHOWN`/`DAC_OVERRIDE`/`FOWNER`/`SETUID`/`SETGID`/`NET_BIND_SERVICE`/`KILL`）→ `PR_SET_NO_NEW_PRIVS` → 施加（L2 精细拆权 Landlock FS +）`SECCOMP_RET_USER_NOTIF` → `exec`。 |
| **Seccomp-BPF 与跨 PID 资源破坏封堵** | **纯静态零开销 BPF（零 `USER_NOTIF`）**：封死 `reboot`、`kexec_load`、`init_module`、`finit_module`、`mount`、`umount2`、`pivot_root`、`setns`、`swapon`、`bpf`、`io_uring_setup`、`mknod`/`mknodat` (`S_IFBLK`/`S_IFCHR`) 及跨进程破坏调用 **`process_mrelease`、`process_madvise`、`kcmp`、`move_pages`、`userfaultfd`**。<br>**切勿静态拦截 `prlimit64`/`sched_set*`/`ioprio_set` 的 `pid != 0`**（保留 Chromium/FFmpeg/JVM/OpenMP/Rayon 合法同进程兄弟线程 `pthread_setaffinity_np`，内核 DAC 已天然禁止跨 UID 影响宿主）。Go `SIGURG`/JVM/Chromium 零抖动！ | 继承全部静态 BPF 黑名单（含 `process_mrelease`/`process_madvise`/`kcmp`/`move_pages`/`userfaultfd`）。<br>**`prlimit64`/`sched_set*`/`ioprio_set` 分级**：L1/L2 中 BPF 放行 `pid == 0`、非 0 交 `USER_NOTIF` 核验属本容器；**L3（Landlock ABI ≥ 6）**因 `LANDLOCK_SCOPE_SIGNAL` 不管亲和度，故静态 BPF 放行 `pid == 0`、非 0 直接返 `-EPERM`（`apt`/`dpkg` 无需跨 PID 调亲和度，保住 L3 100% 零 `USER_NOTIF`）。 |
| **`/proc/1/root`、`/proc/*/mem` 与跨宿主信号全闭环** | **原生内核零开销闭环**：内核 DAC `check_kill_permission()` 天然禁止 `UID 8000+inst_id` 向宿主或其他容器发信号；独立 `procfs`（`hidepid=2,gid=65533`）令宿主进程彻底 `ENOENT`。 | **三段式全版本精确封堵（含诚实边界声明）**：<br>· **档位 L3（GKI 6.12 / Android 16+，Landlock ABI ≥ 6）**：原生 `procfs`（`hidepid=2,gid=65533`）+ `aegis-anchor` 精细拆权 Landlock：**启动时动态枚举 `readdir("/") \ {"proc", "sys"}` 授完整读写权，`/` 仅授 `READ_DIR|READ_FILE|REFER`（绝不授 `WRITE_FILE`），`/proc` 与 `/sys` 严格 0 写权**（LSM 层零开销同时封死 `/proc/1/root` 与 `open("/proc/*/mem", O_RDWR)` 返 `EACCES`！）+ **`LANDLOCK_SCOPE_SIGNAL`**（零开销封跨宿主信号，免除 `USER_NOTIF`）+ **`LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`**。<br>· **档位 L2（GKI 6.1 / 6.6 / Android 14–15，Landlock ABI 1–5）**：原生 `procfs`（`hidepid=2,gid=65533`）+ 同上**动态精细拆权 Landlock FS**（零开销封 `/proc/1/root` 与 `/proc/*/mem`）+ Admin 专属 **全分支 `SECCOMP_RET_USER_NOTIF` 信号防火墙**（覆盖 `kill`/`tkill`/`tgkill`/`pidfd_open`/`pidfd_send_signal`/`rt_sigqueueinfo`/`rt_tgsigqueueinfo`/`ptrace`/`process_vm_*`，完整处理四分支：`pid > 0` 校验属本容器；`pid == 0` 仅向同 PGID 且属容器 cgroup 转发；`pid == -1` 仅向容器 `cgroup.procs` 转发；`pid < -1` 提取 `pgid = -pid` 仅向容器 cgroup 内匹配该 PGID 的进程转发，**绝不直接 `CONTINUE` 原始负 PGID**；5.15–6.6 避开 6.9+ `PIDFD_THREAD` 对 `tgkill` 校验 `tgid` ∈ 容器 + `NOTIF_ID_VALID`）。<br>· **档位 L1（GKI 5.15 / Android 13 如红魔 8S Pro，无 `PID_NS` 且无 Landlock）**：**砍掉不稳定 FUSE `/proc`**，保留**原生只读 `procfs`（`ro,hidepid=2,gid=65533,nosuid,nodev,noexec`）**保障 `/proc/self/fd`/`exe`/`maps`、`bash <(cmd)`、`dpkg`/`apt` 100% 原生无损且 `MS_RDONLY` 阻断 `/proc/*/mem` 写入（`EROFS`）+ **静态核心宿主 `UID 0` PID 挂载遮罩**（派生时扫描 `/proc` 中 `uid==0 && !in_container_cgroup` 的 `/proc/1`、`vold`/`netd`/`lmkd`/`zygote`/`ksud`/`aegisd`/`aegis-presenter` 等，以空只读 `tmpfs` bind-mount 遮罩）+ 同上全分支 `SECCOMP_RET_USER_NOTIF` 信号防火墙。<br>· **诚实安全边界声明**：L1（原厂 GKI 5.15 无 `PID_NS`/无 Landlock）对**一切日常误操作（`rm -rf /`、`killall`、`reboot`、`dd`）、全部用户 App 与静态核心宿主进程**做到 100% 绝对隔离，但不夸大声称在 L1 Lane B `UID 0` 内能抵御针对“新动态拉起宿主 `UID 0` 进程”的国家级恶意 Root 逃逸；强对抗恶意 Root 边界由 GKI 6.1+ Landlock / Tier 2 (`PID_NS`) / 未来 Tier 3 (`AVF`) 承接。 |

---

## 5. 存储引擎、16KB 页兼容、零数据触碰与无痕卸载（红线二与红线三闭环）

### 5.1 虚拟块镜像与安全快照策略
1. **单一持久化保险库**：全部镜像、快照与配置严格落盘于 `/data/user/0/<pkg>/files/vault/`；`AndroidManifest.xml` 强制设置 `android:allowBackup="false"` 与 `dataExtractionRules` 全排除。**绝不向 `/system`、`/vendor`、`/boot`、`/data/adb/`、`/data/local/`、`/sdcard/` 写入任何持久化文件**。
2. **原生属主与 SELinux `Enforcing` 零 AVC 挂载/卸载闭环（Android 13–16 实证）**：所有 `.img` 文件与目录**必须由非特权 Android App 进程自身创建与稀疏预分配**（父目录保持 `0700` App UID 与精确 `u:object_r:app_data_file:s0:c...,c...` MCS 隔离标签，阻断一切其他 App 与 MediaProvider 遍历）。经实测 AOSP 13–16 原厂 `plat_sepolicy.cil`：Linux loop 驱动的 `kworker` (`u:r:kernel:s0`) 在 `Enforcing` 下禁止写 `app_data_file`（会报 `EIO`），而原厂策略在全系生产版同时显式放行 `(allow kernel media_rw_data_file (file create_file_perms))` 与 `(allow installd media_rw_data_file (file (getattr unlink)))`。因此 `aegisd` 在 `LOOP_SET_FD` 前将 `rootfs.img` 单文件上下文设为 `u:object_r:media_rw_data_file:s0`、优雅停机卸载后自动恢复为父目录的 `app_data_file` MCS 上下文——做到**零 `sepolicy.rule` 补丁、零 SELinux AVC 拒绝、且即使断电崩溃或运行时强行卸载 `installd` 仍可 100% 无阻力清空**。
3. **稀疏 `ext4` 统一格式与掉电一致性**：
   - 无论设备页大小是 4KB 还是 16KB，镜像统一格式化为 **`ext4 -b 4096`**（`has_journal,metadata_csum,dir_index`），保障跨代新旧手机备份包 100% 双向可迁移。
   - 通过 `/dev/loop-control` 调用 `LOOP_CTL_GET_FREE` 动态分配 loop 设备并设置 **`LO_FLAGS_AUTOCLEAR`**（挂载后立即关闭控制 FD，命名空间销毁即内核自动解绑）。
   - **安全 I/O 铁律**：默认稀疏镜像**严禁开启 `LO_FLAGS_DIRECT_IO`（`O_DIRECT`）**，统一走标准缓冲 I/O + `data=ordered,barrier=1` 日志模式 + 每次启动前自动 `e2fsck -p` 修复，彻底规避 F2FS+`fscrypt` 稀疏块动态分配掉电元数据损坏风险；仅当用户显式创建“非稀疏 `fallocate` 预分配固定镜像”且内核 `>= 6.6` 时，提供可选高级开关以消除双页缓存。
   - **自动空间回收与防爆盘红线**：支持挂载 `discard` / 空闲或关机前 `fstrim`（经 loop 触发 `FALLOC_FL_PUNCH_HOLE` 将空闲块归还宿主机 F2FS）；强制监控宿主 `/data` 剩余空间，始终保留 **`max(8GB, 10%)`** 安全水位线，从根本上防止写爆 `/data` 致手机无法开机。
4. **单层 OverlayFS 秒级快照 + SAF 流式备份还原**：
   - 利用原厂 GKI 内置的 `CONFIG_OVERLAY_FS=y`，提供一键检查点模式：稳定镜像只读挂载为 `base.img (RO)`，新建稀疏 `ext4` 镜像作为 `delta.img (RW)` 在容器私有 Mount NS 内联合挂载（双层均在纯净 `ext4` 块设备内，**100% 免疫宿主 F2FS OverlayFS 兼容故障**），折腾崩了 1 秒丢弃 `delta.img` 无损回滚，确认稳定后冷合并提交。
   - 整机备份：优雅停机（或 `cgroup.freeze` + `sync`）→ `e2fsck -p` → `fstrim` 打洞去零块 → 流式 `zstd` 稀疏归档（`.abox` 含 `manifest.json` + SHA-256 校验），全程经 **Android SAF** 导出至外接 U 盘/PC/网盘，换机一键还原。

### 5.2 Android 15/16+ `16KB Page Size` 全链路适配
- **宿主层**：APK 内全部 NDK 库、`libaegisd.so`、`libaegis_presenter.so`、`aegis-init` 均以 `-Wl,-z,max-page-size=16384` 编译对齐。
- **客体层**：`aegisd` 启动时探测 `sysconf(_SC_PAGESIZE)`：检测到 `16384` 时自动选用现代 `glibc 2.38+` 发行版镜像，并自动配置维护的 **16KB 兼容内存分配器软件源**（`--with-lg-page=14` 编译的 `jemalloc` / Firefox / `rustc` / Redis 适配包），杜绝 16KB 手机闪退。

### 5.3 绝不碰用户数据（红线二闭环）
- **零敏感存储权限**：`AndroidManifest.xml` **绝不声明** `MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_*`、`READ_EXTERNAL_STORAGE`。
- **容器内默认零挂载 `/sdcard`**：用户相册、聊天记录、网银与其他应用数据在容器内物理不可见、不可达。
- **可控安全文件交换**：默认仅通过 Android **SAF 文件选择器**按需单文件导入/导出至容器 `~/Exchange`；进阶用户可在单实例设置中显式开启独立空目录「中转交换箱」（通过 `DocumentsProvider` 暴露给手机系统文件管理器，支持**只读开关**，严禁挂载 `/sdcard` 根目录或 `DCIM`/`Android`）。

### 5.4 100% 无痕卸载双路径闭环（含防覆盖升级误杀）
- **路径 1（推荐：App 内一键彻底清理并卸载）**：优雅 `SIGTERM`（5s）→ `cgroup.freeze=1` → `cgroup.kill=1` → 验证 `cgroup.events populated=0` → 退出私有 Mount NS（内核自动递归 `umount` + `LO_FLAGS_AUTOCLEAR` 释放 loop）→ 删除 v2 及全部 v1 cgroup 切片目录 → 清空 `/data/user/0/<pkg>/files/vault/` → 拉起系统 `ACTION_DELETE` 卸载自身，并提示可选在 KernelSU Manager 清理 App Profile 记录。
- **路径 2（极端：Linux 满载运行时直接从桌面长按卸载 APK）**：
  1. 因所有挂载点均驻留于 `aegisd` 私有 Mount NS 的内存 `tmpfs` 中，Android `installd` 删除 `/data/user/0/<pkg>` 时**永不触发 `EBUSY`**，且因文件全为原生 App 属主与 MCS 标签，清空无阻；
  2. **双条件 AND 卸载哨兵与 KernelSU Zygote `IsolateAppData` 破壳（红魔 8S Pro Android 15 真机实证加固）**：
     - 真机实证：KernelSU 默认 `Inherited` 挂载命名空间会让 `aegisd` 继承 Android Zygote 的 `IsolateAppData` 私有 `tmpfs` bind-mount，导致 `installd` 删除 `/data/user/0/<pkg>` 后私有命名空间内 `stat()` 仍返回 `0`（仅 `st_nlink == 0`）。因此 `aegisd` 启动时必须在单线程阶段立即执行 `setns(open("/proc/1/ns/mnt"), CLONE_NEWNS)` 切出 Zygote 私有命名空间（不硬编码 `--mount-master`，容器仍严格在独立子 `unshare(CLONE_NEWNS) + MS_PRIVATE` 内挂载），既避免钉死僵尸 bind-mount，又确保卸载瞬间立见全局 `ENOENT`；
     - 因用户覆盖升级新版 APK 时 Android 会杀掉 App 进程导致心跳瞬间断开但保留 `/data/user/0/<pkg>`，故强制规定**严禁仅凭心跳断开触发自毁**；唯有同时满足 **`(lstat("/data/user/0/<pkg>") == ENOENT || st_nlink == 0 || /proc/self/exe deleted)` 且复核包名已彻底卸载（`cmd package path <pkg>` 为空且 `/data/app` 不存在）** 时，哨兵才触发应急自毁：`cgroup.kill=1` → 删空 v2/v1 cgroup → 退出 Mount NS（内核自动卸载、释放 loop 并回收已 unlink 镜像占用的全部 F2FS 物理块）→ 自我退出。
  - **最终状态**：系统分区 0 改动、`/data/adb/` 0 残留、`/sdcard/` 0 残留、`device_config`/`settings` 0 改动、后台进程/cgroup/loop 0 残留。

---

## 6. 全品牌 GPU 硬件加速、高刷显示、音频、网络与运维体验

### 6.1 聚焦收敛的三级全品牌 GPU 加速管线（防过度工程）

```mermaid
flowchart LR
    APP["Linux 桌面 / Chromium / Firefox / VS Code / 3D 应用<br/>(OpenGL 4.6 / GLES 3.2 / Vulkan 1.3)"]

    subgraph T1["Track 1：高通 Adreno 直通快车道（红魔 8S Pro 740 / 750 / 830）"]
        Z1["Mesa Zink (GL 4.6 -> Vulkan)"] --> TU["只读叠加层 Mesa Turnip (KGSL)<br/>含 200ms 金丝雀自检 + 应用内驱动版本切换"] --> KGSL["受控节点 /dev/kgsl-3d0 + /dev/dma_heap"]
    end

    subgraph T2["Track 2：全品牌统一上游标准栈（Mali / Immortalis / Exynos Xclipse / Pixel 10 PowerVR / 新 Adreno）"]
        Z2["Mesa Zink / 原生 Vulkan"] --> VKC["Guest 上游 Mesa Venus ICD / Virpipe"]
        VKC <-- "memfd 共享内存环 + 同域 Unix Socket" --> VKH["aegis-presenter 内置单一上游 virglrenderer<br/>主路: Venus AHB 直渲至 App AHardwareBuffer（零额外 Blit）<br/>旧驱动兜底: 同套 virglrenderer VirGL + Android ANGLE"]
    end

    subgraph T3["Track 3：零失败软件保底"]
        SW["Mesa llvmpipe / lavapipe (ARM64 NEON 多线程)"]
    end

    PRES["aegis-presenter (u:r:su:s0) 呈现管线<br/>Track 1: Turnip Blit (DMA-BUF -> App AHB) / 动态直导 / XShmFd 兜底<br/>Track 2: Venus 直绑 App AHB -> 域内 vkWaitForFences -> 8B FrameReady -> App ASurfaceTransaction"]

    APP -->|"Adreno 且金丝雀通过"| T1 --> PRES
    APP -->|"非 Adreno 或新 Adreno 未适配"| T2 --> PRES
    APP -->|"硬件异常自动熔断或无头模式"| T3 --> PRES
```

- **单一上游栈聚焦原则**：全品牌 Track 2 **仅深耕上游标准 `virglrenderer`（Venus AHB + 同套 VirGL/ANGLE 兜底）走本地 `memfd` 共享内存环**，借力 Google/Collabora 上游生态维护，**绝不并行维护多套自研 Vulkan 代理与 `PanVK-kbase` 主干**（仅保留标准化只读外部驱动插件槽供社区扩展）。
- **不污染发行版包管理**：Turnip/Zink/Venus 驱动库以独立只读覆盖层注入并通过 `VK_ICD_FILENAMES` / `LIBGL_DRIVERS_PATH` 生效，支持 App 内一键切换/回滚驱动版本。
- **无 `CONFIG_SYSVIPC` 补齐与浏览器专项优化**：
  - 探测到 `shmget() == ENOSYS` 时按需加载基于 `memfd_create` + `SCM_RIGHTS` 的 **`libaegis-sysvshm.so`**（零 `/dev/ashmem` 依赖），原生支持时自动跳过；
  - 预置 Chromium / Firefox / VS Code 优化配置（512MB–1GB `/dev/shm`、开启 WebRender / GPU 合成、默认 `MOZ_DISABLE_VAAPI=1` 走 ARM64 NEON 软解规避 Android VA-API 崩溃、外层双通道沙盒保护下传递 `--no-sandbox`）。

### 6.2 显示、外接屏、外设与低延迟音频
1. **v1.0 显示引擎与 GPLv3 协议边界**：
   - **v1.0 唯一聚焦**：在独立进程 `aegis-presenter` 中封装成熟开源的 **`Xlorie`（DRI3 + Present + `XShmAttachFd` + `AHardwareBuffer`）**。凭借独立进程 + 标准化 `AHardwareBuffer`/Socket IPC 边界，主 App 与 Rust 核心运行时可保持协议中立（仅将 `aegis-presenter` X11 插件作为合规 GPLv3 独立组件分发；或项目定位于全开源 GPLv3 时依然享有崩溃隔离红利）。
   - **v2.0+ 远期预留**：同一 `ASurfaceControl` + App 预分配 `AHardwareBuffer` 交换链底座平滑预留宽松协议自研 Native Android Wayland Compositor（+ `Xwayland`）接口。
2. **随身工作站交互**：
   - **USB-C DisplayPort Alt Mode 外接显示器**（红魔 8S Pro 满血 DP 输出及 Android 15–17 Desktop Mode）：`DisplayManager` + `Presentation` API 原生高刷 2K/4K 输出至外屏，手机本机屏幕一键变身**精密多点触控板 + 虚拟快捷键区（Esc/Ctrl/Alt/Super/F1-F12）**。
   - 支持 `View.requestPointerCapture()` 原始鼠标捕获、物理键盘完整快捷键透传、双向剪贴板同步与 **Android 原生中文 IME 桥接**。
3. **低延迟双向音频**：App 内嵌 NDK **Oboe (`AAudio` MMAP)** 音频桥，监听 `/cache/run/ct_<id>/pulse.sock`（容器内 `/run/aegis/host/pulse.sock`，`0666` + Token），自动跟随扬声器/蓝牙 LDAC/USB-C DAC 路由；麦克风默认关闭，按需经 `RECORD_AUDIO` 权限开启。

### 6.3 动态网络、VPN 穿透与后台稳态运维
1. **统一透明网络引擎（桌面 + OCI + Pod）与二级本地 DNS 桥（零端口冲突、零修改宿主 `iptables`）**：
   - **默认统一透明模式（`Transparent`）**：桌面主机、隔离 OCI 容器与 Opt-In Pod 共享单一私有 `CLONE_NEWNET` + AnyIP-`lo`（`10.88.0.2`，IPv6 由 `AegisNetworkMonitor` 实时开关 `fd88:ae61::2`）+ 单表 `mangle PREROUTING TPROXY`（动态探测 `has_netns_tproxy` / `has_netns_tproxy_v6`）引擎，通过常驻 `0600` 反向 `AF_UNIX` **App-Minted Socket FD Broker**（`net_relay.sock`，`SO_PEERCRED == 0` + 256-bit Keystore 双向鉴权）经 `SCM_RIGHTS` 获取已绑定 `ConnectivityManager.activeNetwork` 的原生 Socket FD 并在 `aegisd` 内做零拷贝 `epoll` 双向中继——无需 `HTTP_PROXY`、无用户态 TCP 协议栈开销、全协议（TCP/UDP/IPv6）自动跟随 Wi-Fi ↔ 5G 与 Android `VpnService`；桌面主机同时自动镜像客体 `localhost` 监听端口并支持运行中动态更新发布端口（如 Dropbear SSH 及可选局域网绑定）。
   - **二级本地 DNS 入口**：`aegisd` 绑定独立环回地址 **`127.0.53.1:53`**（避开 `127.0.0.1:53` 与 Clash/AdGuard 冲突），将 UDP/TCP DNS 透明转发给 App 非特权 `aegis-dnsd`（调用官方 **`DnsResolver` / `ConnectivityManager` API**，并随 `AegisNetworkMonitor` 自动控制 AAAA 抑制）。
   - **休眠态回退通道（`HostShared` / 无 TPROXY 内核）**：用户按需切入 `HostShared`（共享宿主网络命名空间）或内核不支持 `has_netns_tproxy` 时，自动激活休眠态 `VpnProxyBridge` 本地 HTTP 代理（256 并发上限，以 App UID 发起出站并严格反 SSRF）。
2. **后台稳态、能耗、关机同步与 OTA 零风险**：
   - **免疫杀后台**：容器位于 `/sys/fs/cgroup/aegis/`，App 被 OEM 杀掉或覆盖升级时容器持续存活，重开 App 秒级重连；ForegroundService 通知栏常驻展示资源与一键冻结/停止按钮。
   - **三档能耗与息屏冻结**：性能模式（全大核 + 轻量 Wakelock）、均衡模式（默认，息屏空闲超阈值写 `cgroup.freeze=1` 0% CPU 耗电，切回/SSH 唤醒 <10ms 解冻）、服务器模式（小核常驻）。
   - **关机双保险**：`aegisd` 专线程阻塞监听 Bionic **`__system_property_wait("sys.shutdown.requested")`** + App 监听 `ACTION_SHUTDOWN`，正常关机/重启前自动优雅落盘卸载。
   - **安全自启与 OTA**：绝不写入 `/data/adb/boot-completed.d/`；可选自启仅经解锁后 `ACTION_BOOT_COMPLETED` 触发，带**连续 2 次启动崩溃自动熔断**。官方 OTA 全程零冲突（按 KernelSU 官方“安装到未激活槽位”流程保留 Root；即使暂时失 Root 亦 100% 正常开机，恢复 KernelSU 后原镜像完好无损）。

---

## 7. 极端场景与三条红线对抗验证矩阵（Red-Team Audit）

| 序号 | 极端折腾 / 灾难场景 | 确定性内核级防护机制 | 宿主 Android 与用户数据影响 |
| :--- | :--- | :--- | :--- |
| 1 | 容器内执行 `rm -rf /* --no-preserve-root` | 私有 Mount NS + `pivot_root` + `umount2(old_root)` 下完全无 `/sdcard`、`/data`、`/system`；最坏仅毁单个 `rootfs.img`（支持单层 OverlayFS 秒级回滚） | **零影响** |
| 2 | 容器内 `sudo` (Lane B `UID 0`) 企图读写 `/proc/1/root`、`/proc/*/mem` 或窥探微信/网银进程 | 独立 `procfs`（`hidepid=2,gid=65533`）+ 丢 `CAP_SYS_PTRACE` 令全部 `u0_aXXX` App 与 `AID_SYSTEM` 彻底 `ENOENT`；`aegisd`/`aegis-presenter` 强制 `PR_SET_DUMPABLE=0`；GKI 6.1+ 动态拆权 Landlock（`/proc` 0 写权）同时封死 `/proc/1/root` 与 `/proc/*/mem`（`EACCES`）；GKI 5.15（红魔 8S Pro）只读 `procfs`（`EROFS`）+ 静态核心 `UID 0` PID 遮罩（并诚实声明无 `PID_NS`/Landlock 物理边界） | **零影响（全版本覆盖日常与核心进程，6.1+ 达成强 LSM 闭环）** |
| 3 | 容器内企图 `mknod /tmp/sda b 8 0` + `dd` 毁字库，或泄露 FD 逃逸（类 `CVE-2024-21626`） | 合成白名单 `/dev` 无块设备 + `PR_CAPBSET_DROP` 丢 `CAP_MKNOD`/`CAP_SYS_RAWIO`/`CAP_SYS_ADMIN` + Seccomp 拦截 `S_IFBLK`/`S_IFCHR` + `O_CLOEXEC` & **`close_range(3, ~0U, 0)`** | **零影响** |
| 4 | 容器内执行 `sudo reboot -f` / `insmod` / 篡改网络与 SELinux | 丢 `CAP_SYS_BOOT`/`CAP_SYS_MODULE`/`CAP_NET_ADMIN`/`CAP_MAC_*` + Seccomp 封死 `reboot`/`kexec_load`/`init_module`/`mount`/`bpf` + 全局 SELinux 恒为 `Enforcing` | **零影响** |
| 5 | 容器内执行 `kill -9 -1`、`kill(0)`、`kill(-pgid)`、`process_mrelease` 或 `kill <zygote_pid>` | 全会话 `setsid()` 隔离 PGID；静态 BPF 封死 `process_mrelease`/`process_madvise`/`kcmp`/`move_pages`/`userfaultfd`；Lane A 由内核 DAC 限死于 `UID 8000+id`；Lane B 在 GKI 6.12+ 由 `LANDLOCK_SCOPE_SIGNAL` 拦截，5.15–6.6 由四分支 `SECCOMP_RET_USER_NOTIF`（`>0`/`0`/`-1`/`<-1` 全覆盖，绝不 `CONTINUE` 负 PGID）严守本容器 `cgroup.procs` | **零影响** |
| 6 | 容器内触发 Fork Bomb 或内存泄漏爆 RAM（含无 `memcg` 的 OEM 机型） | `RLIMIT_NPROC`（+ `pids.max` 可用时）截断进程爆炸；三级内存保护（v2 `memory.max` → v1 `/dev/memcg` → 仅客体进程 `oom_score_adj=+500` + RSS 监控，`aegisd` 保 `-500`）；一键 `cgroup.freeze=1` + `cgroup.kill=1` 原子清零 | **零卡死（来电/微信/桌面流畅）** |
| 7 | 容器内日志失控企图写爆手机 `/data` | 镜像硬容量上限 + 宿主 `/data` 强制 `max(8GB, 10%)` 预留水位红线 | **绝不写满 `/data`、绝不致砖** |
| 8 | 手机收到 Android 大版本 OTA（13→15→16→17） | 零 `/system`/`/vendor`/`/boot` 改动、零 `/data/adb/` 模块、零第三方 `.ko`、零 `sepolicy.rule` | **绝不砖机，镜像无损** |
| 9 | Linux 满载运行时直接从桌面强行卸载 APK vs 正常覆盖升级新版 APK | 卸载：挂载全在 RAM 私有 Mount NS（无 `EBUSY`）；App 原生属主与 MCS 标签保 `installd` 秒清目录；双条件 AND 哨兵（目录消失 **AND** 包已移除）触发 `cgroup.kill` → 删 v2/v1 cgroup → 退 NS 自动释放 loop (`AUTOCLEAR`) → 自退。<br>覆盖升级：仅心跳断连不删目录，**绝不误杀运行中容器**，新版 App 启动后毫秒重连 | **100% 卸载无痕，覆盖升级不断线** |
| 10 | 运行中长按电源硬断电 / 耗尽电量关机 | 正常关机由 `__system_property_wait("sys.shutdown.requested")` 优雅落盘；极端硬掉电因稀疏镜像禁用 `O_DIRECT` + `ext4` 日志 + 启动前 `e2fsck -p` 自动恢复，RAM 态挂载重启即归零 | **零宿主机影响，镜像日志自愈** |
| 11 | GPU 驱动崩溃、闭源驱动缺 `dma_buf` 扩展或 Android 15/16 16KB 页跑 Firefox | GPU/显示隔离于 `aegis-presenter`，Track 1 优先 Turnip Blit 且支持 `XShmAttachFd` 退化、崩溃自动重连或降级 `llvmpipe`；16KB 探针自动启用 16KB 对齐原生库与 `LG_PAGE=14` 兼容源 | **零花屏/零黑屏/零闪退** |
| 12 | 银行/支付 App 检测 Root 或全局 SEPolicy 异常 | 全局 SELinux 恒为 `Enforcing`、零 `sepolicy.rule` 注入、零 KernelSU 模块、零宿主全局挂载，100% 兼容 KernelSU `umount` 与 `selinux_hide` | **不干扰手机日常金融与应用使用** |

---

## 8. 聚焦工程交付路线图与 v1.0 范围边界

### 8.1 修订后工程里程碑（经委员会与首席架构师联合复审收敛）

| 里程碑 | 核心交付范围 | 硬性验收红线（AVD 先过，再受控真机复验） |
| :--- | :--- | :--- |
| **M1：安全基座与极速终端（已完成）** | `aegisd`（Rust `aarch64-linux-android` + `PR_SET_DUMPABLE=0`）+ 双执行通道（Lane A `UID 8000+` / Lane B `sudo` 代理 + `setsid` + `hidepid=2,gid=65533` + L1/L2/L3 三段防逃逸 + 全分支 `USER_NOTIF` + `close_range`）+ Hybrid Cgroup v1/v2 + 稀疏 `ext4 -b 4096`（`media_rw_data_file` 零 AVC 挂载闭环）+ 反转建连鉴权 + 关机与双条件卸载看门狗（含 Zygote `IsolateAppData` 切出 `/proc/1/ns/mnt`）+ 内置终端 + `127.0.53.1:53` 二级 DNS。 | 通过三档 AVD 全部 **12 项红队破坏性测试** + 覆盖升级保活 + 运行中强卸 0 残留 + `SELinux Enforcing` 0 AVC。 |
| **M2a / M2b / M2b-Phys：GPU/显示/音频/快照底座与红魔 8S Pro 真机首秀（已完成）** | 独立进程 `aegis-presenter`（App 三缓冲 `AHardwareBuffer` + 域内 `vkWaitForFences` + `ASurfaceTransaction_setGeometry` 零裁切 + `DmaBufSyncGuard` + `VK_KHR_image_format_list`）+ Oboe/AAudio 音频桥 + 单层 OverlayFS (`override_creds=on`) 检查点/冷合并/`FITRIM` + 零 libc `libaegis_sysvshm.so`（ARM64/x86_64 `GLOBAL_UND=0`）+ Track 2 上游 `virglrenderer`（VirGL EGL/GLES 实测 `254–315 FPS`）+ Track 1 Adreno KGSL 节点与驱动槽 + USB-C DP `Presentation` + SAF 文件交换。<br>**M2b-Phys 已实机通过**：红魔 8S Pro（Android 15 SDK 35 / GKI `5.15.167` / KernelSU `u:r:ksu:s0` / Adreno 740）完成非破坏性全项验收与 100% 无痕卸载零残留审计（实证闭源 `vulkan.adreno.so` `AHB` 可用、`dmabuf=0`）。 | 获三方架构委员会全票 **`[SIGN-OFF: PASS]`**（0 P0 / 0 P1 / 0 AVC），红魔 8S Pro 实机 12 项安全自检、ARM64 `libaegis_sysvshm.so`、Adreno 740 `62 FPS` Vulkan AHB 与强卸零残留全绿。 |
| **M2.5：高刷显示收口、Turnip Compute 与 App-UID VPN 代理（已完成）** | 1. **独立无头 16KB PIE `Xlorie`**（DRI3 + Present + `XShmAttachFd` + 动态 `Display.mode.refreshRate` 60/120Hz）：GPLv3 独立进程驻留特权 `helpers_<id>` 域（严禁放进 `untrusted_app` 避 `su:fd` AVC），剥离 JNI/`ANativeWindow` 接入 `aegis-presenter` `dmabuf.sock` → App 三缓冲 AHB（唯一 X11 后端，已退役 `Xvfb`）；<br>2. **Track 1 标准 Linux ARM64 Turnip KGSL 驱动叠加与 Vulkan Compute**（免费支持 `llama.cpp` Vulkan，零 APK 体积膨胀）；<br>3. **App-UID VPN 本地代理（~200–300 LOC）**：非特权 App 监听 `127.0.0.1:<port>`（强制随机令牌鉴权 + SSRF 拦截 `127.0.0.0/8`/`::1`/`169.254.0.0/16`），经 Android `ConnectivityManager.activeNetwork` 透明走 `VpnService`（`tun0`），零改宿主 `iptables`。 | 在 4KB（A13 `-gpu host`）与 16KB（A16）AVD 通过全部 16KB 对齐、60/120Hz 显示、VPN 代理鉴权与防 SSRF、全量红队回归与 0 AVC 验收后，方可受控上真机复验。 |
| **M3：运维闭环与 v1.0 正式版（v1.0 GA，已完成）** | Debian / Ubuntu / Arch 多发行版一键装机（含 16KB 兼容源与客体自装 `mesa-opencl-icd` + `RUSTICL_ENABLE=zink` 指南）+ `.abox` 流式 `zstd` SAF 备份/跨 4KB–16KB 还原 + 三档能耗与息屏 `cgroup.freeze` 省电 + 多实例完善 + 带 Landlock 真机补测 L2/L3 + Tier 2 原生 `systemd` 自动升档。 | 连续 72 小时后台稳态零被杀、官方大版本 OTA 零冲突、跨 4KB/16KB 手机 `.abox` 备份双向无损迁移。 |
| **M4：硬化原生无 `dockerd` OCI 运行器（v1.1，已完成）** | 非特权 App OCI Registry v2 拉取（`vault/oci_cache/` 按 digest 去重缓存）+ `docker save` / `oci-archive` SAF 导入 + `aegisd` 进程内 **Rust `tar+gzip+zstd` 层应用器**（`.wh.*`/`.wh..wh..opq` 白化、逐层 SHA-256、去设备节点与 SUID/SGID、防 tar-slip、落盘重写 `1..=59999` → 安全 `61000..=88999` UID/GID）+ **`LaneBOciService` 安全模型**（8 系统调用 Seccomp UID/GID 围栏 + 零 TOCTOU `setgroups` + L3 `SCOPE_SIGNAL`/静态 `ptrace`/`process_vm_*` 拦截）+ **默认 `CLONE_NEWNET`**（纯 Rust 环回 + `127.0.53.1` DNS + `127.0.53.2` App-UID 代理 + `-p 127.0.0.1` 同步唤醒转发）+ 单写锁/单挂载 Named Volumes（`vault/volumes/<name>.img`）+ 零唤醒 `aegis-init` 原地截断日志。 | 已通过 4KB（31/31）/ 16KB（32/32）AVD 回归、红魔 8S Pro 真机 ARM64 `nginx:alpine` + `redis:7-alpine` + `data_vol` 实测、运行中强卸 0 残留与 3/3 委员会签收（`0 AVC`）。 |
| **M4.5：OCI 单容器全功能增强（v1.1.1，已完成）** | 1. 释放后端全部已就绪单容器配置（自定义 `-e` + 保留键防污染、单容器最多 16 个 Named Volume + `:ro` 只读开关保持 `LOCK_EX`、磁盘 `1..32 GB`、`-m` 内存、`PowerProfile: Server/Balanced/Performance`、`WorkingDir`/`User`/`Entrypoint`/`Cmd`、实时 Tasks/RAM 监控、OCI `fstrim`、常用服务预设与日志增强）；<br>2. **硬件 Keystore 密文仓（`OciSecretStore`，`AES-256-GCM`、`0600`）**：托管加密 `-e` Secret（仅驻留 `PR_SET_DUMPABLE=0` `aegisd` 内存，stop/delete/熔断主动 `zeroize`）与私有仓凭据（`CVE-2020-15157` `(host, port)` 隔离 + `realm` 反 SSRF，绝不向第三方 Mirror 透传源站凭据）；<br>3. **可配置 HTTPS Registry Mirrors**（`containerd hosts.toml` 语义，保留规范镜像名）+ **编辑配置/保卷重建**（重生成 `aegis-oci-idmap.json`）；<br>4. 一次定型 `OciPortMapping`（默认 `127.0.0.1` + 逐端口 Opt-In `0.0.0.0` 强警告与 `LAN` 徽章 + 单线程有界 64 会话 UDP `-p`）；<br>5. **`--restart` 策略**（`no`/`on-failure`/`unless-stopped`，`aegisd` 指数退避 1s→60s + 60s 内 5 次非零退出 `CrashLoopBackOff` 熔断）。 | 已通过 4KB（32/32）/ 16KB（34/34）AVD、红魔 8S Pro 真机实测与 3/3 委员会全票签收（`0 AVC`，已推送至 `origin/main`）。 |
| **M5a：统一透明网络、Pod 互通、HEALTHCHECK 与轻量 Compose（v1.2+）** | 1. **统一透明网络引擎（桌面 + OCI + Pod，免 `HTTP_PROXY` 原始 TCP/UDP/IPv6 出站）**：桌面主机普通用户采用 `UID 8000 + inst_id`（`8001..=8999`，AOSP 未分配 `8000..=9996`），OCI 容器采用合成高 UserId 100-ID 块 `200_008_000..=1_999_908_099`（`appId=8000..8099 < 10000`），两类工作负载均通过 `is_system_uid(uid)` 零修改放行全部 4 条 Android 15+ `netd` 防火墙链；私有 `CLONE_NEWNET` 内启用 AnyIP-`lo`（`10.88.0.2`，由 `AegisNetworkMonitor` 实时驱动 IPv6 `fd88:ae61::2` 与 AAAA 抑制）+ 单表 `mangle PREROUTING TPROXY`（动态探测 `has_netns_tproxy` / `has_netns_tproxy_v6`）→ 常驻 `0600` 反向 `AF_UNIX` **App-Minted Socket FD Broker**（`net_relay.sock` + `SO_PEERCRED==0` + 256-bit Keystore 互认证 + `SCM_RIGHTS` 传递绑定 `ConnectivityManager.activeNetwork` 的原生 Socket FD + `aegisd` `epoll` 中继），100% 兼容 `VpnService` 且支持桌面 `localhost` 端口自动镜像与 Dropbear SSH 运行期 `UpdatePublishedPorts` 实时发布；`HostShared` 模式或无 TPROXY 内核自动回退休眠态 `VpnProxyBridge`（256 并发上限）；<br>2. **显式 Opt-In Pod 共享 `pod_net_fd`**：`aegisd` 独立持仓（`CreatePod`/`StopPod`/`ListPods` + `/sys/fs/cgroup/aegis/pod_<id>` + 服务名 DNS `127.0.0.1` + 独立 UID 块/Mount NS/cgroup/Seccomp/单写 Named Volumes）+ **`snakeyaml-engine 3.2`** Fail-Closed `compose.yaml` 子集解析与拓扑部署（默认 `127.0.0.1`、`0.0.0.0` 警告、硬拒 `network_mode: host`/bind-mount/`privileged`/`cap_add`/`devices`/`build:`）；<br>3. **统一完整 `HEALTHCHECK`**（OCI `Config.Healthcheck` + Compose TCP 拨号/有界容器命令探针 + `depends_on: service_healthy`，区间约束 `interval 5..300s`、`timeout 1..60s`、默认 `30s/10s`，超时按进程组强杀探针子进程且绝不自动强杀容器）+ 严格 Opt-In `oci-ctl.sock` 静态 16KB Bionic `aegis-oci` CLI（默认 OFF，仅允许 `ps/inspect/health/logs/stop/restart`，零 Secret 泄露）。<br>**M5b（按需观察）**：私有路由 NetNS（`veth+br0`）与 `RO+RO` 私有 Mount NS holder。<br>**永久硬拒绝**：`dockerd`/`docker.sock`、`pasta`/`passt`（`USER_NS=n` 且 `UID 0` 破 VPN）、跨容器共享只读 `ext4` OverlayFS、宿主 `veth`/`iptables` NAT、`/sdcard` bind-mount、容器内 `docker build`。 | 全量 `.so` 16KB ELF 全绿（`libaegis_oci.so` `INTERP=0, DT_NEEDED=0`），4KB/16KB AVD 全量红队回归（含桌面 `8001` 与 OCI `200_008_000` TPROXY TCP/UDP/IPv6、端口镜像、SSH 实时发布与反 SSRF）、`aegisd` 端侧单测、`OciComposeParserTest`、委员会签收及红魔 8S Pro Android 15 实机全项实测（`0 AVC`）。 |

### 8.2 明确 v1.0 非承诺边界（Out of Scope — v2.0+ 远期预留扩展接口）
为防止架构发散与工程烂尾，以下能力在架构层面仅保留标准化接口，**明确不纳入 v1.0 交付范围**：
1. 自研宽松协议 **Native Android Wayland Compositor**（预留复用于同一 `ASurfaceControl` + App `AHardwareBuffer` 交换链底座）；
2. **Tier 3 `AvfBackend`** 硬件虚拟机插件（预留于统一 `RuntimeBackend` 抽象之后）；
3. **跨品牌 VPU 硬编解码桥（`AMediaCodec`）**：经委员会 6 重实证否决自定义 slice 级 `libva` 插件方案（协议错配、无 `/dev/dri/renderD128`、浏览器要求 `DRM_PRIME_2` DMA-BUF、glibc/musl `libva` ABI 割裂、SELinux `tclass=fd` 与 `media.codec` 攻击面、UBWC 解压带宽劣势）；v2.0+ 若重访仅考虑**帧级解复用代理**（如 FFmpeg/MPV 外部解码器），永不做 slice 级 `libva` 码流重建；
4. **实验性 `virglrenderer --venus` 全量 Vulkan 透传**（留实验开关，不阻断 v1.0 VirGL EGL/GLES 基线）与 **OpenCL `Rusticl` 打入 APK**（Gallium `freedreno` 不支持 KGSL；客体可自行安装 `mesa-opencl-icd` 并启用 `RUSTICL_ENABLE=zink`）；
5. **厂商私有 NPU / Hexagon SDK** 与 **`Box64` / `FEX-Emu`** x86_64 翻译插件（仅保留外部只读插件槽规范，严禁写入宿主全局 `binfmt_misc`）。

---

## 9. 多阶段攻防与终审收敛总览（共闭环 17 项底层实证问题）

- **第 2 阶段（三位架构师互证闭环 11 项）**：① Hybrid Cgroup v1/v2 (`cgroups.json`)；② SELinux `Enforcing` 反转建连 + App 预分配 AHB + 独立 `aegis-presenter` 域内 `vkWaitForFences` 零越域 FD；③ 无 `PID_NS` 下 `/proc/1/root` 逃逸 + Landlock ABI v6 共享锚点 `aegis-anchor` + 文件系统路径 Socket 约束 + `close_range` 防 FD 泄漏；④ 双执行通道根治 `PR_SET_NO_NEW_PRIVS` 破坏 `sudo`、`PIDFD_THREAD`（6.9+）限制与 Go/JVM `tgkill` 抖动；⑤ Android 15/16 `16KB Page Size` 全链路与 `ext4 -b 4096` 跨机兼容；⑥ 稀疏 `fscrypt` F2FS 禁开 `O_DIRECT`；⑦ 宿主 `aegisd` 改用 `aarch64-linux-android` 原生调用 `__system_property_wait`；⑧ 彻底禁止 `/data/adb/boot-completed.d` 写入与多层链式快照、纠正 Android VPN `uidrange` 误判；⑨ 独立 `aegis-presenter` 进程化隔离 `Xlorie` GPLv3 传染边界；⑩ 跨 `pivot_root` 单实例音频 Socket `/run/aegis/host/` `0666`+Token 可达性及 L3 vs L1/L2 Admin 派生分治；⑪ `aegisd` 绑定 `127.0.53.1:53` 解决 glibc 53 端口硬编码与 Clash/AdGuard 冲突。
- **第 3 阶段（首席架构师终审 + 三位架构师二次实证闭环 6 项）**：⑫ L2/L3 Landlock 动态拆权（`readdir("/") \ {"proc", "sys"}`，`/proc` 0 写权封死 `/proc/*/mem`）+ `aegisd`/`aegis-presenter` 强制 `PR_SET_DUMPABLE=0` + 独立 `procfs` 显式 **`hidepid=2,gid=65533`**（防止默认 `gid=0` 让 Lane B 静默绕过 `hidepid=2`）；⑬ 砍掉会破坏 `fstat`/`S_IFIFO`/`ioctl` 的全量 FUSE `/proc`，L1（GKI 5.15 红魔 8S Pro）回归原生只读 `procfs` + 静态核心 `UID 0` PID 遮罩并诚实声明物理边界；⑭ `SECCOMP` 与 `USER_NOTIF` 补齐 `setsid()`、四分支 `kill`（`>0`/`0`/`-1`/`<-1`）、`rt_sigqueueinfo`/`rt_tgsigqueueinfo`、`process_mrelease`/`process_madvise`/`kcmp`/`move_pages`/`userfaultfd` 及双通道 `prlimit64`/`sched_set*` 分治；⑮ 打通 Track 1 Turnip `DMA-BUF → App AHB`（Turnip Blit 首选 + 动态直导 + `XShmAttachFd` 兜底）与 Track 2 Venus 直绑 App AHB 零拷贝实路；⑯ 修复 v1 `/dev/cpuset` 父拷贝防 `-ENOSPC`、补齐无 `memcg` 时的客体 `oom_score_adj=+500` 三级内存兜底（保护 `aegisd` `-500`）、写死双条件 AND 卸载哨兵防覆盖升级误杀；⑰ 砍掉并行自研代理与 `PanVK-kbase` 主干维护聚焦单一上游 `virglrenderer`、拆分 M2a/M2b、划清 v1.0 与 v2.0+ Out-of-Scope 边界、明确 KernelSU 跨分支标准 `su` 兼容规范。

---

## 10. 核心查证依据索引

1. **AOSP GKI 内核与系统配置**：`android.googlesource.com` `kernel/common` `arch/arm64/configs/gki_defconfig`（`android13-5.15` / `android14-6.1` / `android15-6.6` / `android16-6.12`）；`system/core/libprocessgroup/profiles/cgroups.json`；`system/core/libcutils/include/private/android_filesystem_config.h`；`netd.c` eBPF `uid_permission_map`；`PhantomProcessList.java`。
2. **Linux 内核安全与存储原语**：Linux `fs/proc/base.c`（`has_pid_permissions()` `pid_gid` 默认 `0`、`hidepid=2`、5.8+ 每挂载独立 superblock）；Linux 5.0+ `seccomp_unotify(2)`；Linux 5.9+ `close_range(2)` & `CVE-2024-21626`；Linux 5.14+ `cgroup.kill`/`cgroup.freeze`；Linux 5.15+ `process_mrelease`；Linux 6.9+ `PIDFD_THREAD`；Linux 6.12 Landlock ABI v6（`LANDLOCK_SCOPE_SIGNAL` / `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`）；`loop(4)`（`LOOP_CTL_GET_FREE` / `LO_FLAGS_AUTOCLEAR` / `BLKDISCARD` → `FALLOC_FL_PUNCH_HOLE`）；Linux 5.18 移除 `/dev/ashmem` 与 `fscrypt` `O_DIRECT` 变更。
3. **KernelSU 与 Android SELinux/NDK 机制**：`github.com/tiann/KernelSU`（`kernel/selinux/rules.c` 单域 `ksu_permissive`、`selinux_hide`、App Profile、Metamodule、LKM 模式、Safe Mode）；Android NDK `AHardwareBuffer_sendHandleToUnixSocket` / `ASurfaceTransaction_setBuffer` / Oboe (`AAudio`) / Bionic `__system_property_wait`；Android Developers 16KB Page Size 指南与 `jemalloc` `LG_PAGE=14`。
4. **移动芯片、AVF 与多品牌 GPU 生态**：Qualcomm SM8550（红魔 8S Pro / Adreno 740 / Gunyah EL2 封锁 non-pVM）实证；Mesa Turnip（Android KGSL 后端同时支持 `VK_EXT_external_memory_dma_buf` 与 `VK_ANDROID_external_memory_android_hardware_buffer`）、Zink、上游 `virglrenderer`（Venus `virgl_renderer_resource_export_ahb` 与 VirGL+ANGLE）；Termux:X11 (`Xlorie` GPLv3)；MediaTek Immortalis / Samsung Exynos Xclipse / Google Pixel 10 Tensor G5 PowerVR 生态实证。
