# AegisBox 系统架构规范（v1.4.0）

> **产品定位**：零内核侵袭、盾构式加固的安卓原生 Linux 主机与 OCI 容器平台  
> **运行基线**：原厂 GKI **5.15 至 6.12+**（**Android 13 / API 33** 至 **Android 16/17+ / API 36+**），覆盖 ARM64 生产设备与 x86_64 AVD 测试环境；所有内核能力均于**运行时动态探测**，严禁依据 `Build.VERSION.SDK_INT` 推断内核特性（原生兼容 GRF 跨代内核组合，如 Android 15 / SDK 35 运行于 GKI `5.15` 内核）。  
> **代码对应版本**：**v1.4.0**（守护进程通信协议 `DAEMON_PROTOCOL_REV = 8`）

---

## 1. 系统定位与三条工程基线

AegisBox 将已 Root（KernelSU / KernelSU-Next / SukiSU 等支持标准 `su` 接口的管理器）的 Android 设备安全转化为近原生性能的随身 Linux 工作站与 OCI 容器宿主机，单 APK 安装即用，无需第三方终端或显示 App 拼接。全部系统设计严格服从三条不可妥协的工程基线：

| 工程基线 | 核心约束 | 架构实现闭环 |
| :--- | :--- | :--- |
| **1. 系统分区洁净，绝不砖机** | 零 `/system`、`/vendor`、`/boot` 修改；零 `/data/adb/modules` 文件与开机脚本（`post-fs-data.sh` / `service.sh` / `boot-completed.d`）；零第三方 `.ko` 注入；零 `sepolicy.rule` 补丁；全局 SELinux 恒为 **`Enforcing`**。 | `aegisd` 仅在用户需要时经标准 `su` 按需拉起；可选开机自启完全在 App 侧经 `BootCompletedReceiver` 实现，并内置持久化 2 次失败 / 15 秒健康确认熔断器（`vault/boot_guard.json`），零开机面风险。 |
| **2. 私有沙盒与按需交换，绝不碰用户数据** | 清单严禁申请 `MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_*`、`READ_EXTERNAL_STORAGE`；默认绝不挂载 `/sdcard`、`/storage/emulated/0` 或 `/data/media/0`；绝不篡改全局 `settings`、`device_config`、`iptables` 或 `/etc/hosts`。 | 文件交换仅走 Android SAF 选择器或系统「分享 → `~/Exchange`」单向投递；桌面容器普通用户固定使用 AOSP 未分配段 **`UID 8000 + inst_id`**（`8001..=8999`，避开 `AID_SYSTEM 1000` 及普通 App `10000+`），并通过 Android 15+ `netd` `is_system_uid(uid)` 校验，零改宿主防火墙。 |
| **3. 100% 无痕卸载（含运行中强卸与升级区分）** | 全部持久化数据严禁越出 `/data/user/0/<pkg>/files/vault/`；覆盖升级 APK 绝不中断运行中容器；运行时直接从桌面强行卸载 APK 后，进程、挂载、Loop 设备与 cgroup 在数秒内彻底归零。 | 镜像文件由非特权 App 自身创建并持有原生 App UID 与 `app_data_file` MCS 标签；清单设置 `android:allowBackup="false"` 与全量排除规则；所有容器挂载仅存于私有 RAM Mount NS（`MS_PRIVATE` + `LO_FLAGS_AUTOCLEAR`）；`aegisd` 启动即脱离 Zygote `IsolateAppData` 挂载命名空间，配合双条件 AND 卸载哨兵实现秒级无痕自毁。 |

### 1.1 `IsolateAppData` 破壳、双条件卸载哨兵与关机同步

- **脱离 Zygote `IsolateAppData` 挂载命名空间**：在 KernelSU 默认 `Inherited` 挂载命名空间下，`su` 拉起的守护进程会继承 Zygote 为当前 App 创建的私有 `tmpfs` bind-mount；若不脱离，应用被卸载后该命名空间内对 `/data/user/0/<pkg>` 的 `stat()` 仍可能返回 `0`（仅 `st_nlink == 0`）并钉死僵尸挂载。`aegisd` 在单线程初始化阶段立即执行 `setns(open("/proc/1/ns/mnt"), CLONE_NEWNS)` 切入全局挂载命名空间（不硬编码 `--mount-master` 等分支参数），同时每个容器仍严格在独立子 `unshare(CLONE_NEWNS) + MS_PRIVATE` 内挂载。
- **双条件 AND 卸载哨兵与覆盖升级无缝交接**：`watchdog.rs` 通过 `inotify` + 轮询监测应用目录与可执行文件状态。由于覆盖升级新版 APK 会短暂中断 App 进程，哨兵**绝不凭控制 Socket 断连触发自毁**，仅当同时满足 **`(lstat("/data/user/0/<pkg>") == ENOENT || st_nlink == 0 || /proc/self/exe 标记 deleted)` 且经 `cmd package path`/`pm path` 与 `/data/app` 双重确认包已彻底卸载** 时，才触发应急清场（`cgroup.kill=1` → 清理全部 v2/v1 cgroup → 退出挂载命名空间释放 Loop 与 F2FS 物理块）。若确认属于原地覆盖升级（`exe deleted` 且包仍存在），运行中容器保持不受影响，待全部工作负载停止后旧版 `aegisd` 自动平滑退出移交新二进制。
- **原生关机看门狗**：动态链接设备 `/system/lib64/libc.so`，独立线程阻塞调用 Bionic 原生 `__system_property_wait("sys.shutdown.requested")`，在手机关机或重启前完成优雅 `SIGTERM` 与 `ext4` 日志落盘。

---

## 2. 总体拓扑与 16 KB 二进制分发架构

系统采用四平面解耦架构：非特权 Android 控制平面、特权守护进程 `aegisd`、特权独立图形/GPU 呈现平面（运行于独立 `helpers_<id>` 切片）与隔离客体 Linux / OCI 容器平面。

```mermaid
flowchart TB
    subgraph AppPlane["1. 非特权控制与交互平面 (untrusted_app, SELinux Enforcing, 零存储权限)"]
        UI["Jetpack Compose 工作台 · termlib 终端 · 镜像与 OCI 管理"]
        FGS["AegisForegroundService · BootCompletedReceiver (2次失败熔断)"]
        DISP_APP["ASurfaceControl 显示槽 · 三缓冲 AHardwareBuffer 交换链 · DP 外接屏 Presentation"]
        AUDIO_APP["AAudio MMAP 音频桥 (pulse.sock, 32 KiB 无锁 SPSC 环)"]
        NET_APP["DnsResolver · AegisNetRelay FD 经纪人 (net_relay.sock) · AegisNetworkMonitor"]
        SAF_APP["SAF 流式 .abox 备份 · 系统分享直投 Exchange · OciSecretStore (Keystore)"]
    end

    subgraph RootGate["标准 su 授权层 (仅按需提权 · 零模块 · 零私有 ioctl)"]
        SU["标准 su 接口 (兼容 u:r:ksu:s0 与 u:r:su:s0)"]
    end

    subgraph DaemonPlane["2. 特权运行时守护平面 (libaegisd.so, PR_SET_DUMPABLE=0, oom_score_adj=-500)"]
        IPC["反转建连控制面 (SO_PEERCRED + Keystore 256-bit 双向令牌)"]
        ORCH["容器与 OCI 编排器 (Mount/UTS/Net NS · pivot_root · close_range · loop AUTOCLEAR)"]
        CG["Hybrid Cgroup v1/v2 管理器 (supervisor / inst_id / helpers_id / pod_id)"]
        GUARD["双看门狗 (sys.shutdown.requested + 双条件 AND 卸载哨兵)"]
        TPROXY["统一透明网络引擎 (AnyIP-lo + TPROXY + epoll 中继 + PortMirror + 127.0.53.1:53)"]
        PERIPH["外设子系统 (evdev EVIOCGRAB 转发 + 4层安全 USB 直通)"]
    end

    subgraph HelperPlane["3. 特权图形与 GPU 呈现平面 (helpers_id 切片, 崩溃与 GPLv3 隔离)"]
        XLORIE["无头 16KB PIE Xlorie (DRI3 + Present + XShmAttachFd + 30-144Hz + XI2)"]
        PRES["libaegis_presenter.so (Vulkan AHB 200ms 金丝雀 + 域内 vkWaitForFences)"]
        VIRGL["libaegis_virgl.so (上游 virglrenderer + 7项 Android GLES 补丁)"]
    end

    subgraph GuestPlane["4. 隔离客体平面 (稀疏 ext4 -b 4096 · 单层 OverlayFS · 私有 Mount NS)"]
        DESKTOP["桌面主机: Lane A (UID 8001..8999) + Lane B (aegis-sudo 非 SUID 代理 UID 0)"]
        OCI["OCI 与 Opt-In Pod: 100-ID 合成高 UserId 段 + LaneBOciService + 共享 pod_net_fd"]
        SHM["libaegis-sysvshm.so (零 libc 原始系统调用 SysV SHM 垫片)"]
    end

    subgraph Vault["单一持久化保险库 (/data/user/0/{pkg}/files/vault/, App 原生属主与 MCS 标签)"]
        VDATA["instances/{id}/rootfs.img + delta.img + volumes/{name}.img + oci_cache + drivers"]
    end

    FGS --> SU --> DaemonPlane
    IPC --> FGS
    DISP_APP --> PRES
    PRES --> DISP_APP
    XLORIE --> PRES
    GuestPlane --> XLORIE
    GuestPlane --> VIRGL
    GuestPlane --> AUDIO_APP
    TPROXY --> NET_APP
    ORCH --> GuestPlane
    ORCH --> VDATA
    CG --> GuestPlane
    CG --> HelperPlane
```

### 2.1 16 KB 页对齐原生二进制分发矩阵

全部原生可执行文件以 Android NDK r28+（`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`）编译，打包进 APK `jniLibs/<abi>/`（启用 `useLegacyPackaging = true`），安装时由系统解压至只读 `nativeLibraryDir`，卸载 APK 自动彻底销毁，绝不向 `/data/local` 或 `/data/adb` 复制文件：

| 打包文件名 | 语言与编译方式 | 归属平面 | 核心职责与 16 KB 兼容设计 |
| :--- | :--- | :--- | :--- |
| **`libaegisd.so`** | Rust 动态链接 Bionic (`aarch64`/`x86_64-linux-android`) | 宿主 `supervisor` | 特权容器、OCI、网络、存储与外设守护进程；动态链接 `/system/lib64/libc.so` 以原生调用 `__system_property_wait`。 |
| **`libaegis_presenter.so`** | C++20 PIE (`-static-libstdc++`, 链接 `libandroid`/`libvulkan`) | 特权 `helpers_<id>` | 反向连接 App `display.sock`，驱动 Vulkan AHB 交换链上传/Blit、域内围栏同步、X11 XTEST 注入与剪贴板桥接。 |
| **`libaegis_xlorie.so`** | C/C++ 无头 16 KB PIE（独立隔离 GPLv3） | 特权 `helpers_<id>` | 唯一 X11 显示后端（支持 DRI3、Present、`XShmAttachFd`、RandR 热调分辨率/DPI、XI2 多点触控与原生 evdev 接收）。 |
| **`libaegis_virgl.so`** | 上游 `virglrenderer` + 静态 `libepoxy` PIE | 特权 `helpers_<id>` | Track 2 全品牌 VirGL 3D 渲染服务端（支持多 worker fork、内置 7 项 Android GLES 补丁与可选 `--venus`）。 |
| **`libaegis_init.so`** | Rust **100% 静态 16 KB Bionic** (`+crt-static -static` + `libclang_rt.builtins`) | 容器 `/run/aegis/bin/` | 容器内初始化与信号收割器，托管音频桥与后台服务；静态 16 KB Bionic 消除上游 `x86_64-musl` 硬编码 `PAGE_SIZE=4096` 在 16 KB 内核上的段错误，零 `.so` 依赖通吃任意发行版。 |
| **`libaegis_sudo.so`** | Rust **100% 静态 16 KB Bionic** | 容器 `/run/aegis/bin/` | 非 SUID `sudo` / `su` 客户端代理，经受限 Socket 向 `aegisd` 申请 Lane B 执行并透传 PTY。 |
| **`libaegis_oci.so`** | Rust **100% 静态 16 KB Bionic** | 容器 `/run/aegis/bin/` | 可选 `aegis-oci` 命令行客户端，仅在桌面实例显式开启 `oci-ctl` 时挂载，连接 `/run/aegis/host/oci-ctl.sock`。 |
| **`libaegis_sysvshm.so`** | C 零 `libc` 共享库 (`-nostdlib -fno-builtin`, `DT_NEEDED: none`) | 容器 `/run/aegis/bin/` | 零外部符号依赖的原始系统调用 SysV SHM 垫片：若内核原生支持 `SYS_shmget` 则透明直通；否则自动退化至 `/dev/shm/.aegis_shm_<id>` + `mmap(MAP_SHARED)`，兼容 glibc/musl 与 4 KB/16 KB 内核。 |

### 2.2 守护进程自保护与跨分支 Root 规范

- **启动硬加固**：`aegisd` 与 `aegis-presenter` 及 `virgl` worker 首行即执行 **`prctl(PR_SET_DUMPABLE, 0)`** 封锁 `/proc/self/mem` 与环境变量窥探；`aegisd` 进程迁移至 `/sys/fs/cgroup/aegis/supervisor`，设置 **`oom_score_adj = -500`**，并将 `RLIMIT_NOFILE` 软上限提升至 `min(rlim_max, 65536)` 支撑高并发 `epoll` 透明网络中继。
- **防误杀单例锁**：持久化单例锁严格置于 `/data/user/0/<pkg>/files/vault/.aegisd.lock`（免受系统「清除缓存」影响且随卸载消失），使用 `O_NOFOLLOW` + `S_ISREG` + `flock` + `fchown(app_uid)` Fail-Closed 校验。
- **跨分支 Root 无关性**：App 仅通过标准 `su` 命令行接口拉起 `libaegisd.so`，不硬编码 KernelSU / KernelSU-Next / SukiSU 任一私有 `ioctl`，运行时动态识别并兼容不同特权 SELinux 域标签（`u:r:ksu:s0` 与 AOSP `userdebug` `u:r:su:s0`）。

---

## 3. SELinux `Enforcing` 零 AVC 跨域通信与零拷贝显示管线

### 3.1 反转建连与双向强鉴权

在全局 SELinux `Enforcing` 且零 `sepolicy.rule` 修改的前提下，`untrusted_app` 主动连接特权 Socket 会触发 `denied { connectto }`，接收特权域创建的 `DMA-BUF`/`memfd`/`sync_file` FD 会触发 `avc: denied { use } tclass=fd`。AegisBox 通过**全面反转建连**根治该限制：

1. **App 端监听文件系统路径 Socket**：控制面（`ctrl.sock`）、网络经纪人（`net_relay.sock`）、备份流（`backup_<seq>.sock`）、文件交换导出流、显示面（`ct_<id>/display.sock`）与音频面（`ct_<id>/pulse.sock`）全部由非特权 App 创建并 `listen()` 于 `/data/user/0/<pkg>/cache/run/` 下（严格禁用跨界抽象命名空间 `@...`，兼容 Landlock ABI v6 `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`）。
2. **特权侧反向连入与双向核验**：`aegisd` 首次启动时由 App 经匿名 `stdin` 管道注入 256-bit Keystore 令牌，所有特权反向连接均强制执行 **`SO_PEERCRED` 校验（核验对端 UID）+ 64 字节常量时间双向令牌挑战**，彻底阻断恶意第三方 App 劫持。
3. **跨 `pivot_root` 的最小权限可达性**：每个实例仅将独立子目录 `cache/run/ct_<id>/` 绑定挂载至容器内 `/run/aegis/host/`（绝不暴露 `vault/` 或父目录）；`Xlorie` 辅助目录 `.xaux/`（含 `ctrl.sock` 与 `evdev.sock`）受 `0600` root 权限隔离，客体普通用户不可触达。

### 3.2 三缓冲 `AHardwareBuffer` 交换链与零越域显示管线

```mermaid
sequenceDiagram
    participant App as Android App (untrusted_app)
    participant Pres as aegis-presenter (helpers_id)
    participant XL as Xlorie (helpers_id, :0)
    participant Guest as Linux 桌面 / 3D 应用

    App->>App: 分配 3x AHardwareBuffer 交换链并监听 display.sock (0600)
    Pres->>App: 反向 connect() + SO_PEERCRED + 256-bit 双向令牌
    App->>Pres: AHardwareBuffer_sendHandleToUnixSocket() (发送 3 个 AHB 句柄)
    Pres->>Pres: Vulkan 导入 AHB + 200ms GPU 金丝雀自检 (失败则自动退化 CPU AHB)
    Guest->>XL: X11 渲染 (DRI3 / Present / XShmAttachFd / VirGL / Turnip)
    XL->>Pres: 同特权域交付帧 FD (DMA-BUF 或 XShm/memfd)
    Pres->>Pres: DMA-BUF GPU Blit 或 memfd 直写 staging_mapped_ (单遍 NEON BGRA->RGBA)
    Pres->>Pres: vkCmdCopyBufferToImage -> App AHB + 域内 vkWaitForFences (零 FD 传出)
    Pres->>App: 发送 8 字节 FrameReady (buffer_idx, seq)
    App->>App: ASurfaceTransaction_setBuffer(ahb[idx], acquireFenceFd = -1) 上屏
    App->>Pres: 发送 8 字节 FrameConsumed (buffer_idx, seq) 归还槽位
```

- **特权隔离的无头 `Xlorie`**：独立 16 KB PIE `libaegis_xlorie.so` 始终运行于特权 `helpers_<id>` cgroup 切片（绝不运行在 `untrusted_app` 内），原生支持 **30–144 Hz（含 60/120 Hz 动态同步 `Display.mode.refreshRate`）**、`XShmAttachFd`、RandR 热调整分辨率/DPI（经 `.xaux/ctrl.sock`）、XKB 键位自动加载与 XI2 多点触控。
- **单遍直写 Vulkan Staging 零冗余拷贝**：当 `aegis-presenter` 从 `Xlorie` 接收 `DMA-BUF` 时，优先经 `VK_EXT_external_memory_dma_buf`（支持 DRM Format Modifier）直接 GPU Blit 至 App 的 `AHardwareBuffer`；当回落至 `XShmAttachFd` / `memfd`（例如原厂闭源驱动暴露 `AHB` 但 `dmabuf=0`）时，直接以 `mmap`（`F_SEAL_SHRINK` 校验）或 `pread` 配合 **ARM64 NEON 单遍 BGRA→RGBA swizzle 直接写入 Vulkan 持久映射的 `staging_mapped_` 缓冲区**，省去中间 CPU 帧缓冲拷贝，随后提交 `vkCmdCopyBufferToImage` 并在**特权域内同步等待 `vkWaitForFences`**，确保零特权 FD 越域、零 SELinux AVC 拒绝。

---

## 4. 自适应三级隔离容器引擎

### 4.1 运行时内核探测与公共挂载隔离

`aegisd` 每次启动均通过 `probe::probe_system()` 动态采集内核真实能力：`uname`、页大小（`4096` / `16384`）、SELinux 状态与标签、`landlock_create_ruleset(VERSION)`、`fork+unshare` 实测 `UTS`/`PID`/`IPC`/`NET`/`USER` 命名空间、原始 `SYS_shmget`、`SECCOMP_GET_ACTION_AVAIL(USER_NOTIF)`、一次性隔离 `CLONE_NEWNET` 实测 IPv4/IPv6 `TPROXY`、`/proc/mounts` cgroup 布局、`/dev/kgsl-3d0` 与 `/dev/dma_heap/*` 以及 `/system/bin/resize2fs`。

容器主进程（`bootstrap.rs`）建立的公共基础防线包括：
1. **私有命名空间与 `pivot_root`**：执行 `setsid()`、`unshare(CLONE_NEWNS)`（内核支持时叠加 `CLONE_NEWUTS` 隔离主机名，透明网络与 OCI/Pod 叠加 `CLONE_NEWNET`）、`MS_REC | MS_PRIVATE` 切断宿主机挂载传播；在私有内存 `tmpfs` 下挂载 `rootfs.img` → `pivot_root` → `chdir("/")` → `umount2("/.put_old", MNT_DETACH)`；进入客体前强制调用 **`close_range(3, ~0U, 0)`** 彻底消灭目录 FD 逃逸。
2. **`pivot_root` 前非符号链接校验**：挂载 `/tmp/.X11-unix` 与创建兼容性软链前，严格以 `symlink_metadata` 校验容器 `/tmp` 与 `/tmp/.X11-unix` 为真实非符号链接目录，并将 `/tmp` 归属为 `root:root` + 粘滞位 `01777`，彻底阻断客体预埋符号链接劫持宿主机目录（防符号链接 RCE）并兼容 `fs.protected_symlinks = 1`。
3. **极简合成 `/dev` 与脱敏 `/sys`**：在独立 `tmpfs` `/dev` 内仅白名单创建 `null`/`zero`/`full`/`random`/`urandom`/`tty`、独立 `devpts (newinstance)` 及 512 MB `/dev/shm`；仅 Track 1 启用时额外白名单绑定 `/dev/kgsl-3d0` 与 `/dev/dma_heap/{system,qcom,system}`，彻底不存在 `/dev/block/*`、`/dev/loop*`、`/dev/mem`、`/dev/kmsg`、`/dev/binder`。`/sys` 以只读挂载并遮蔽 `power`/`firmware`/`fs/selinux`/`kernel/debug`/`block`。
4. **独立超级块 `procfs`**：始终挂载独立超级块 `proc` 并附带 **`hidepid=2,gid=65533,nosuid,nodev,noexec`**（显式指定未占用非零 `gid=65533` 防止内核 `fs/proc/base.c` 在省略 `gid=` 时令 `UID 0 / GID 0` 静默绕过 `hidepid=2`），同时遮蔽 `/proc/{sysrq-trigger,kcore,kmsg,keys,acpi,scsi,timer_list}` 并将 `/proc/sys` 设为只读。

### 4.2 双执行通道与 L3 / L2 / L1 三级自适应防护

| 维度 | **Lane A：默认桌面与终端通道** | **Lane B：按需管理通道（`aegis-sudo` 代理）** |
| :--- | :--- | :--- |
| **身份与提权路径** | **`UID 8000 + inst_id`**（`8001..=8999`），`setsid()` 独立会话，永久丢弃全部高危能力（含 `CAP_KILL`/`CAP_SYS_PTRACE`/`CAP_SYS_ADMIN`/`CAP_DAC_OVERRIDE`）+ `PR_SET_NO_NEW_PRIVS`。 | **`UID 0`**，`setsid()` 独立会话；容器内 `/usr/local/bin/sudo` 与 `/usr/local/bin/su` 指向非 SUID 静态 `aegis-sudo`，经 `/run/aegis/host/sudo.sock` 核验 `SO_PEERCRED == 8000+inst_id` 与授权策略后由 `aegisd`（或 L3 `aegis-anchor`）安全派生，仅保留最小包管理能力集并设 `PR_SET_NO_NEW_PRIVS`。 |
| **静态 Seccomp-BPF** | **纯静态零开销 BPF（零 `USER_NOTIF`）**：拦截 `reboot`/`kexec_load`/`kexec_file_load`/`init_module`/`finit_module`/`delete_module`/`mount`/`umount2`/`pivot_root`/`setns`/Linux 5.2+ 新挂载 API（`open_tree`/`move_mount`/`fsopen`/`fsconfig`/`fsmount`/`fspick`/`mount_setattr`）/`swapon`/`swapoff`/`bpf`/`perf_event_open`/`io_uring_setup`/`clock_settime`/`settimeofday`/`syslog`/`acct`/`mknod(S_IFBLK\|S_IFCHR)`/`process_mrelease`/`process_madvise`/`kcmp`/`move_pages`/`userfaultfd`。不静态拦截 `sched_setaffinity`/`prlimit64` 以保障 Chromium/JVM/FFmpeg 线程调度。 | 继承全部静态 BPF 黑名单；L3 额外静态拦截非 `PTRACE_TRACEME` 的 `ptrace`、`process_vm_{readv,writev}` 及 `pid != 0` 的 `prlimit64`/`sched_set*`/`ioprio_set`/`setpriority`（保持 L3 零 `USER_NOTIF`）；L1/L2 将信号与跨 PID 调度交由 4 分支 `SECCOMP_RET_USER_NOTIF` 仲裁。 |
| **跨进程隔离机制** | 内核 DAC 与 `procfs (hidepid=2,gid=65533)` 原生阻断跨 UID 信号与宿主进程可见性；L3 下同时继承 `aegis-anchor` 共享 Landlock 域。 | 按实测 Landlock ABI 自动选择 **L3 / L2 / L1** 三级防线（详见下表），结合独立 `procfs`、精细拆权 Landlock 或 4 分支 `USER_NOTIF` 封堵 `/proc/1/root`、`/proc/*/mem` 与跨宿主信号。 |

#### L3 / L2 / L1 三级自适应隔离策略（按运行时 Landlock ABI 自动选档）

| 档位与典型内核 | 触发条件 | `/proc` 与文件系统隔离 | 跨宿主信号与跨 PID 资源防护 |
| :--- | :--- | :--- | :--- |
| **L3（GKI 6.12+）** | `Landlock ABI ≥ 6` | 原生 `procfs (hidepid=2,gid=65533)`；单 `aegis-anchor` 动态枚举 `readdir("/") \ {"proc", "sys"}` 授完整 RW（禁 `MAKE_CHAR`/`MAKE_BLOCK`），`/` 仅授 `READ_DIR\|READ_FILE\|REFER\|MAKE_DIR`（严禁 `WRITE_FILE`），`/proc` 与 `/sys` 严格 0 写权直接以 `EACCES` 封死 `/proc/*/mem` 与 `/proc/1/root`。 | 内核原生 **`LANDLOCK_SCOPE_SIGNAL`** 与 **`LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`** + 静态 BPF 拦截非自身 `prlimit64`/`sched_set*`/`ptrace`/`process_vm_*`，实现 100% 零 `USER_NOTIF` 开销。 |
| **L2（GKI 6.1–6.6）** | `Landlock ABI 1–5` | 原生 `procfs (hidepid=2,gid=65533)` + 同上动态拆权 Landlock FS（`/proc` 与 `/sys` 严格 0 写权封锁 `/proc/*/mem` 与 `/proc/1/root`）。 | **4 分支 `SECCOMP_RET_USER_NOTIF` 信号与调度防火墙**：完整仲裁 `kill`（`>0`、`0`、`-1`、`<-1` 四分支，经 `pidfd_open` + cgroup 复验 + `pidfd_send_signal` 防 PID 复用 TOCTOU，绝不直接放行原始负 PGID）、`tgkill`（校验 `tgid` + `NOTIF_ID_VALID` 规避 Linux 6.9 `PIDFD_THREAD`）、`rt_sigqueueinfo`/`rt_tgsigqueueinfo`、`ptrace`/`process_vm_*`、`prlimit64`/`sched_set*`。 |
| **L1（GKI 5.15）** | 无 Landlock（`ABI == 0`） | 挂载**只读原生 `procfs`（`ro,hidepid=2,gid=65533`）**以 `EROFS` 阻断 `/proc/*/mem` 写入 + 派生时扫描并只读空 `tmpfs` 遮罩宿主核心 `UID 0` PID 目录（保留 `/proc/self/fd`、`bash <(cmd)` 与 `dpkg`/`apt` 原生无损）。 | 同 L2 4 分支 `SECCOMP_RET_USER_NOTIF` 防火墙。**诚实安全边界**：L1 对一切日常误操作、用户 App 与静态核心宿主进程实现 100% 隔离；强对抗恶意 Root 防护由 GKI 6.1+ L2/L3 承接。 |

- **无 `USER_NS`/`PID_NS` 兼容环境注入**：`aegis-proto::desktop_env` 自动为桌面 Lane A 补全 `GVFS_DISABLE_FUSE=1`、`NO_AT_BRIDGE=1`、`APPIMAGE_EXTRACT_AND_RUN=1`、`MOZ_USE_XINPUT2=1`，仅当内核缺少 `USER_NS` 或 `PID_NS` 时注入 `ELECTRON_DISABLE_SANDBOX=1` 与 `QTWEBENGINE_DISABLE_SANDBOX=1`（不覆写用户显式环境变量）。

### 4.3 混合 Cgroup v1/v2 资源墙、电源策略与 3 级内存兜底

- **v2 统一控制锚点**：所有实例与辅助进程统一纳管于 `/sys/fs/cgroup/aegis/` 下四类切片（`supervisor`、`inst_<id>`、`helpers_<id>`、`pod_<id>`），彻底脱离 Android `uid_<app_uid>` 子树，零改动 `device_config` 即 100% 免疫 Phantom Process Killer。`aegisd` 仅在自身 `aegis/cgroup.subtree_control` 开启可用控制器，绝不修改宿主机根 cgroup。
- **Hybrid v1/v2 动态路由**：解析 `/proc/mounts` 自动适配 v1 `/dev/cpuset`、`/dev/cpuctl`、`/dev/memcg` 与纯 v2 布局；针对 Android 13–15 常见 `cpuset noprefix` 挂载，自动识别 `cpus`/`mems` 与 `cpuset.cpus`/`cpuset.mems` 并在迁入任何 PID 前先拷贝父级配置（根治 `-ENOSPC`）。
- **三级内存保护兜底**：优先写入 v2 `memory.high`/`memory.max` → 次选 v1 `/dev/memcg` `memory.limit_in_bytes` → 若 OEM 缺失内存控制器，自动仅对容器客体进程设置 `oom_score_adj = +500`（`aegisd` 始终保持 `-500`），确保 `lmkd` 压力下优先回收客体而不中断 Android 日常通话与桌面。
- **电源档位与息屏冻结**：支持 `Balanced`（息屏延时自动冻结）、`Performance`（全核高权重不自动冻结）与 `Server`（小核亲和、低权重、适合长时无头服务）；触发冻结时同步写 `cgroup.freeze = 1` 冻结 `inst_<id>` 与 `helpers_<id>`（`Xlorie` / `presenter` / `virgl`），停机时经 `cgroup.kill = 1` 原子清场并同步销毁全部 v2/v1 切片目录。

---

## 5. 原生无 `dockerd` OCI 容器与 Pod 编排引擎

AegisBox 内置面向 Android 原厂 GKI 加固的原生 OCI 运行时，无需 `dockerd`/`containerd` 与 `CONFIG_USER_NS`。

### 5.1 合成高 UserId 100-ID 分段与 `LaneBOciService` 围栏

- **互不重叠的 `netd` 免疫 UID 块**：每个 OCI 容器从合成高 UserId 空间 **`200_008_000..=1_999_908_099`** 确定性分配 100 个连续 UID/GID（`slot = (inst_id - 100) % 18000`，`base = (2000 + slot) * 100_000 + 8000`，全部 `< i32::MAX`）。每个 ID 均满足 `(uid % 100_000) ∈ 8000..=8099 < AID_APP_START (10_000)`，自动通过 Android 15+ `netd` 全部 4 条 eBPF 防火墙链，且远离机主（User 0）、工作资料（10..99）、分身/双开（150/999）与桌面实例段（`8001..=8999`）。
- **解包期重映射与运行期 Seccomp 围栏**：镜像层解包时 `OciIdRemapper` 将除 `0` 与 `65534 (nobody)` 外的全部文件属主及 `/etc/passwd`、`/etc/group` 确定性重映射至该容器专属 100-ID 块并持久化至 `/etc/aegis-oci-idmap.json`；以 `UID 0` 启动服务降权时（`LaneBOciService`），Seccomp-BPF 对 `setuid`/`setreuid`/`setresuid`/`setfsuid`、`setgid`/`setregid`/`setresgid`/`setfsgid` 及 `setgroups` 实施硬范围校验（同时校验高 32 位为 0 防 64 位参数走私，仅允许 `0`、`65534`、自身 100-ID 块及 GID 专属 `3003`；`setgroups(size > 0)` 在 L1/L2 经 `USER_NOTIF` 读 `/proc/<pid>/mem` 零 TOCTOU 审计，L3 返回安全空操作保留 `AID_INET`）。

### 5.2 镜像拉取、硬件加密凭证、层缓存与单写者命名卷

- **镜像分发与密钥安全**：`OciRegistryClient` 支持 Docker Hub / GHCR / 私有仓库及多 HTTPS 加速镜像（经 `SafeHttpsClient` 重定向反 SSRF 保护），支持 `.tar`/`.tar.gz` 离线导入（`OciArchiveImporter`）。`OciSecretStore` 使用硬件级 **`AndroidKeyStore AES-256-GCM`** 加密保存 `vault/oci_secrets.enc`（`0600`，零明文降级），分别保管私有仓库凭证（严格绑定 `host:port`，绝不泄露给第三方镜像站）与敏感环境变量值（配置文件仅存键名，日志自动脱敏）。
- **内容寻址层缓存与独立稀疏根文件系统**：压缩层按 `sha256` 缓存于 `vault/oci_cache/blobs/sha256/`；每个容器挂载独立稀疏 `ext4` 镜像（彻底规避无 `MOUNT_ATTR_IDMAP` 时共享只读 OverlayFS 破坏 100-ID 隔离的问题）。`oci/layer.rs` 在私有 `pivot_root` 命名空间内逐层校验 SHA-256、完整执行 OCI v1.1 白名单删除（`.wh.<name>` 与 `.wh..wh..opq`）、剥离全部 SUID/SGID 位（保留粘滞位 `0o1777`）、跳过块/字符设备节点并执行多跳符号链接边界检验（单镜像限 50 万条目 / 64 GiB）。
- **单写者命名卷**：持久化卷存储于 `vault/volumes/<name>.img`，通过内核 `flock(LOCK_EX)` 与运行态表实现严格单容器写者互斥，支持只读挂载与白名单路径校验（禁止挂载覆写 `/etc`、`/proc`、`/sys`、`/dev`、`/run` 等系统路径）。

### 5.3 Explicit Opt-In Pod、`compose.yaml` 子集、健康检查与 `aegis-oci` CLI

- **安全 `compose.yaml` 解析器**：`OciComposeParser` 基于 `snakeyaml-engine` 构建，采用迭代事件扫描防 YAML 炸弹（上限 256 KiB、最大嵌套 32 层、最多 10 个别名、10000 事件、16 服务），严格 Fail-Closed 拒绝 `privileged`/`cap_add`/`devices`/`pid`/`ipc`/`build`/宿主绑定挂载与 `< 1024` 特权端口，自动识别敏感环境变量转入 `OciSecretStore`，并按 `depends_on` 拓扑排序与环检测。
- **Explicit Opt-In Pod**：`CreatePod` 在独立 `/sys/fs/cgroup/aegis/pod_<id>` 切片内启动轻量 `CLONE_NEWNET` 占位进程，持有共享网络命名空间（`pod_net_fd`）与统一透明网络引擎。加入同一 Pod 的容器通过 `setns(pod_net_fd, CLONE_NEWNET)` 共享 `127.0.0.1` 通信，并在 Pod 专属 `127.0.53.1:53` 注册各成员 `service_name -> 127.0.0.1` 内部服务发现。
- **统一健康检查与崩溃熔断**：`health.rs` 支持有界容器内命令探测与 NetNS 内 TCP 端口探测（配置间隔、超时、启动宽限期与连续失败阈值），状态严格流转 `Starting` → `Healthy` / `Unhealthy` 用于驱动 `depends_on: service_healthy`，**绝不自动强杀不健康容器**。`--restart`（`no` / `on_failure` / `unless_stopped`）内置 1s–60s 指数退避与 **60 秒内 5 次短时崩溃熔断（CrashLoopBackOff）**。
- **可选 `aegis-oci` 静态 CLI**：仅当用户在桌面实例显式启用 `oci-ctl` 时，将 16 KB 静态 Bionic `libaegis_oci.so` 只读挂载至 `/run/aegis/bin/aegis-oci` 并开放 `/run/aegis/host/oci-ctl.sock`（`SO_PEERCRED` + cgroup 归属 + 常量时间令牌三重校验），严格限定白名单只读/运维指令（`ps`、`inspect`、`health`、`logs`、`stop`、`restart`），绝不暴露容器创建或特权逃逸面。

---

## 6. 弹性稀疏存储引擎、还原点与流式备份

### 6.1 统一稀疏 `ext4 -b 4096` 与零策略 Loop SELinux 桥接

- **跨页大小便携格式化**：无论设备内核页大小为 4 KB 或 16 KB，全部虚拟磁盘均由非特权 App 预先创建稀疏文件，再由 `aegisd` 原 inode 格式化为 **`ext4 -b 4096`**（`has_journal,metadata_csum,dir_index`），并根据逻辑容量自适应设置字节/inode 比（`≤ 8 GiB` 用 `-i 8192`、`≤ 64 GiB` 用 `-i 16384`、`> 64 GiB` 用 `-i 32768`）。优先启用 `-E assume_storage_prezeroed=1`（`e2fsprogs 1.47+`，零稀疏膨胀、免唤醒 `ext4lazyinit`），在 Android 13 旧版 `e2fsprogs` 上自动回退 `-E lazy_itable_init=1,lazy_journal_init=1` 并于挂载时附带 `noinit_itable`。
- **安全 Loop I/O 铁律**：经 `/dev/loop-control` (`LOOP_CTL_GET_FREE`) 动态绑定并强制设置 **`LO_FLAGS_AUTOCLEAR`**；**严禁在稀疏 `fscrypt` 镜像上开启 `LO_FLAGS_DIRECT_IO`（`O_DIRECT`）**，统一采用缓冲 I/O + `data=ordered,barrier=1`，每次挂载前自动执行 `e2fsck -p -f` 日志重放与修复。
- **零策略 Loop SELinux 桥接**：在 stock `Enforcing` 的 `plat_sepolicy.cil` 中，Linux Loop 驱动 `kworker`（`u:r:kernel:s0`）被禁止写入 `app_data_file`，而策略同时允许 `kernel` 读写与 `installd` 清理 `media_rw_data_file`。`aegisd` 在 `LOOP_SET_FD` 前将单个 `.img` 文件标签临时切换为 **`u:object_r:media_rw_data_file:s0`**（全部父目录保持 `0700` App UID + `app_data_file` MCS 标签，其他 App 无法穿越），优雅卸载并经 `wait_loop_detached()` 确认内核异步 `delayed_fput` 完全解绑后，自动恢复为父目录的 `app_data_file` MCS 标签——实现零 `sepolicy.rule`、零 AVC 拒绝，且崩溃或运行中强卸时 `installd` 仍可 100% 清空。

### 6.2 离线只增扩容、`FITRIM` 打洞回收与 `/data` 水位哨兵

- **离线只增扩容（`storage/resize.rs`）**：动态探测 `/system/bin/resize2fs`，支持对未挂载的桌面镜像（2–256 GiB）、OCI 命名卷（1–128 GiB）与 OCI 根镜像（1–64 GiB）执行只增扩容。流程严格持有原 inode `O_NOFOLLOW` + `flock(LOCK_EX | LOCK_NB)` 锁：先执行 `e2fsck -p -f` 预检 → `ftruncate64` 原地扩展逻辑大小（保持 App UID 与 MCS 标签）→ `/system/bin/resize2fs -f` → 再次 `e2fsck -p -f` 验收；若 `resize2fs` 中途失败，**严禁回截文件长度**以防超级块错位损坏。
- **自动空间回收与防爆盘红线**：支持优雅停机自动及手动离线 `FITRIM`（经 Loop `BLKDISCARD` 触发宿主机 F2FS `FALLOC_FL_PUNCH_HOLE` 归还空闲物理块）；全部格式化、解包、扩容与恢复操作均实时校验宿主机 `/data` 剩余容量，强制保留 **`max(8 GiB, 10%)`** 硬安全水位线（小容量 AVD 自动按 `max(1 GiB, 10%)` 计算），并在剩余空间逼近硬水位 + 2 GiB 缓冲带时发出低存储预警。

### 6.3 单层 OverlayFS 还原点

利用原厂 GKI 内置的 `CONFIG_OVERLAY_FS`，桌面实例可一键开启还原点：稳定根镜像以只读挂载为 `base.img (RO)`，增量写入全部落入新建稀疏 `ext4` 镜像 `delta.img (RW)` 的 `upper/` + `work/` 目录（双层均位于纯净 `ext4` 块设备内，避开宿主机 F2FS 兼容问题；优先尝试 `override_creds=on` 并在不支持内核自动降级）。实验失败后 1 秒丢弃 `delta.img` 无损回滚；确认稳定后可在私有 Mount NS 内冷合并提交（`commit_overlay_delta`），完整保留白名单删除、不透明目录、硬链接、FIFO、权限、属主、xattr 与纳秒级时间戳。

### 6.4 SAF 流式 `.abox` 备份与安卓系统「分享 → `~/Exchange`」直投

- **零临时盘占用流式 `.abox` 归档（`backup.rs`）**：导出时先执行 `e2fsck -p` 与离线 `FITRIM`，使用 Linux `SEEK_DATA`/`SEEK_HOLE` 毫秒级跳过稀疏空洞，仅将已分配数据块封装为 `AGSP` v1 稀疏扩展流（单块上限 4 MiB）并连同 `manifest.json`（含整包 SHA-256 与配置元数据）打包为标准 RFC 8878 `tar.zst`（`.abox`），通过反转建连的 `backup_<seq>.sock`（`SO_PEERCRED` + 64 字节令牌 + 60 秒防卡死超时）直接流式写入 Android SAF 目标文件。导入时反向流式校验 SHA-256 并按偏移写回 App 预创建的 `rootfs.img`（保持稀疏空洞与原生 MCS 上下文），支持 4 KB 与 16 KB 页大小设备间无缝双向迁移。
- **安全文件交换与系统分享直投**：`IncomingShareParser` 处理 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`，严格放行第三方 `content://` URI 并阻断自包及跨风味 AegisBox authority 伪造（含 `<userId>@` 欺骗），拒绝嵌套 `Intent` extras，单批上限 16 个文件；导入端过滤控制字符、Unicode BiDi 双向欺骗字符与隐藏前导点并截断至 240 字节安全 UTF-8 文件名；导出端（`exchange.rs`）强制 fork 进入容器 Mount NS 并永久降权至 **Lane A `UID 8000+id`**，使用 `O_DIRECTORY | O_NOFOLLOW` 与 `S_ISREG` 逐块经反转 Socket 流式写出至 SAF，全程零临时文件落盘、零特权读取客体文件。

---

## 7. 统一透明网络引擎

桌面宿主机（默认 `Transparent` 模式）、隔离 OCI 容器（`IsolatedNetNs`）与 Explicit Opt-In Pod 共享同一套**零宿主 `iptables`、零用户态 TCP 协议栈与零 TUN 虚拟网卡**的统一透明网络引擎（`runtime/aegisd/src/tproxy/` + `AegisNetRelay.kt`）：

```mermaid
flowchart LR
    GUEST["客体进程 (CLONE_NEWNET, UID 8001+ 或 OCI 合成高 UserId)"]
    LO["AnyIP-lo (10.88.0.2/32 + 门控 fd88:ae61::2/128)"]
    IPT["容器内单表 mangle PREROUTING TPROXY (rev=1)"]
    EP["aegisd 容器 NetNS 单线程 epoll 中继 (TCP + UDP-EIM)"]
    DNS["通用 :53 DNS 拦截与 127.0.53.1:53 (Pod 发现 + AAAA 抑制)"]
    MIRROR["PortMirror (桌面 localhost 自动镜像至宿主 127.0.0.1)"]
    BROKER["宿主 NetNS BrokerPool (持久通道, SO_PEERCRED + 64B 令牌)"]
    APPRELAY["App AegisNetRelay (net_relay.sock, activeNetwork 绑定 + SSRF 防护)"]
    APPDNS["App DnsResolver 后端"]
    NETOUT["Android 活动网络 (Wi-Fi / 5G / VpnService 原生透明穿透)"]

    GUEST --> LO --> IPT --> EP
    GUEST --> DNS --> APPDNS --> NETOUT
    EP --> BROKER --> APPRELAY
    APPRELAY -- "SCM_RIGHTS 交付已绑定 Socket FD" --> BROKER
    EP -- "零 JVM 拷贝直接内核转发" --> NETOUT
    MIRROR --> GUEST
```

### 7.1 核心数据面：AnyIP-`lo` + `TPROXY` + App-Minted Socket FD Broker

1. **原子化私有 NetNS 建链**：在容器专属 `CLONE_NEWNET` 内，先配置 `lo` 与 `10.88.0.2/32`（及由 `AegisNetworkMonitor` 实时探测外网 IPv6 可达性动态启停的 `fd88:ae61::2/128`），按严格原子顺序**先绑定随机端口 `IP_TRANSPARENT` TCP/UDP 监听 → 写入容器内单表 `mangle PREROUTING TPROXY`（rev=1）→ 最后挂接 AnyIP 路由**，绝不触碰宿主机网络命名空间与宿主 `iptables`。
2. **零 JVM 数据面拷贝的 FD 签发经纪人**：宿主机侧 `BrokerPool` 反向连接 App 监听的 `cache/run/net_relay.sock`（`0600`，接受 `SO_PEERCRED == 0` 最多 64 条持久通道，建连时一次性完成 64 字节双向令牌握手）。客体每发起一条外部流，`BrokerPool` 发送固定 24 字节请求（`OP_MINT_TCP` / `OP_MINT_UDP_EIM`），App 侧 `AegisNetRelay` 先经 `LocalNetworkGuard` 执行反 SSRF 校验（封锁回环、宿主网卡地址、`10.88.0.0/24` 与 `fd88:ae61::/64`），随后创建非阻塞 Socket 并**绑定至 `ConnectivityManager.activeNetwork`**（原生继承系统 Wi-Fi / 蜂窝网络与任意第三方 `VpnService` 路由规则），通过 5 字节响应头 + 1 个 `SCM_RIGHTS` FD（`MSG_CMSG_CLOEXEC`）移交给 `aegisd`，全部双向字节搬运由 `aegisd` 单线程 `epoll` 循环直接完成，App JVM 侧零流量转发线程与零缓冲区拷贝。网络切换时 `AegisNetworkMonitor` 递增 `network_generation` 并刷新 `HostNicCache` 与 IPv6 路由开关。

### 7.2 本地 DNS 桥接、自动端口镜像与实时端口发布

- **零冲突 DNS 转发与通用 `:53` 劫持**：容器 `/etc/resolv.conf` 指向 **`127.0.53.1`**（满足 glibc 硬编码 53 端口且避开 Clash / AdGuard 占用的 `127.0.0.1:53`），同时透明引擎拦截客体发往任意外网 DNS 的 `:53` UDP/TCP 请求并导向 `DnsHostPool` → App 侧 `AegisDnsServer`（基于 Android `DnsResolver`，上限 64 并发，超载返回合规 RFC 1035 `SERVFAIL`）。当宿主无 IPv6 连通性时按 RFC 4074 抑制 `AAAA` 避免双栈超时；Pod 场景下优先拦截同 Pod `service_name` 解析至 `127.0.0.1`。
- **桌面 `localhost` 端口自动镜像（`tproxy/mirror.rs`）**：Transparent 模式桌面主机内置 WSL2 风格端口镜像，周期扫描容器 `/proc/<pid>/net/tcp{,6}` 中状态为 `TCP_LISTEN (0A)` 的监听端口，施加严格 AnyIP 安全过滤（仅放行绑定于 `0.0.0.0`、`127.0.0.1`、`::`、`::1`、`::ffff:127.0.0.1` 且 `port >= 1024 && != 53` 的服务，上限 64 端口），自动映射至宿主机 **`127.0.0.1:<port>`**（绝不暴露局域网），冲突自动标记且在容器冻结期间暂停扫描。
- **实时 `UpdatePublishedPorts`**：支持桌面运行期间无需重启容器即热更新显式发布端口（例如内置 Dropbear SSH 开关，默认绑定 `127.0.0.1`，支持逐端口显式开启 `bind_lan` 监听 `0.0.0.0`），并自动同步排除端口镜像列表防止冲突。

### 7.3 休眠态 `VpnProxyBridge` 回退

仅当用户为桌面主动选用 **`HostShared`** 共享网络模式，或目标内核动态探测 `has_netns_tproxy == false` 时，才唤醒 App 侧 `AegisVpnProxy`（HTTP `CONNECT` + 单请求 HTTP 转发 + SOCKS5 RFC 1928/1929，并发隧道硬上限 **256**，Happy Eyeballs 拨号 + DNS 解析后 SSRF 校验）。桌面路径通过内核 UID 核验的 `vpn_proxy.sock`（`SO_PEERCRED == 0` + 64 字节令牌）由 `aegisd` `VpnProxyBridge` 透明桥接，使 Firefox/Electron 无需明文密码即可代理且环境变量不泄露凭证；TCP 端点强制 128-bit Keystore 派生密码认证。

---

## 8. 全品牌 GPU 硬件加速、桌面交互与外设体系

### 8.1 三轨自适应 GPU 加速管线

#### Track 1：高通 Adreno 官方双 libc Turnip KGSL + Zink
- **按需官方双 libc 运行时包（SLSA 溯源）**：通过 `TurnipRuntimeDownloader` 从 GitHub Releases（`turnip-runtime`）按需拉取官方构建的 **Mesa `26.3.3`**（`aarch64`，内含 `glibc/libvulkan_freedreno.so` 与 `musl/libvulkan_freedreno.so`）压缩包及 `turnip-manifest.json` / `SHA256SUMS.txt`（CI 产出附带 SLSA 构建溯源证明）。该驱动基于 4 项最小化 MIT 补丁编译（`scripts/ci/apply_turnip_patches.py`：零 `libdrm.so.2` 的 X11 DRI3/DMA-BUF WSI、`tu_wsi`、`wsi_x11` 围栏与 Xlorie 兼容、`tu_knl_kgsl`），静态封装 `libstdc++`/`libgcc`（`--exclude-libs` 隔离符号）并满足 16 KB ELF 对齐。
- **下载、校验与运行时自动匹配**：下载器强制主机白名单（`github.com` / `release-assets.githubusercontent.com` / `objects.githubusercontent.com`），绝不信任清单内 URL，解压前校验精确字节数与常量时间 SHA-256，校验通过后通过原子目录重命名提交（防止覆盖正在映射的 `.so` 引发 `SIGBUS`）。App 侧 `ElfDriverInspector` 与 `aegisd` 侧 `driver_elf.rs` 均执行有界 ELF64 `ET_DYN` 校验，严格区分 `LinuxGlibc` / `LinuxMusl` 与 Android Bionic `.adpkg` / 错架构库；`driver_bundle.rs` 将覆盖目录硬封锁于 `vault/drivers/<subdir>`（拒绝任何符号链接逃逸），启动时 `detect_guest_libc()` 以 `< 0.1ms` `lstat` 自动识别发行版 libc（优先判 `musl` 确保带 `gcompat` 的 Alpine 仍精准命中 `musl` 变体），只读挂载至 `/run/aegis/drivers` 并自动合成或校验 Khronos ICD JSON，同时保留只读外置自定义驱动槽位。
- **硬件节点与 API 能力**：容器按需白名单放行 `/dev/kgsl-3d0`、`/dev/dma_heap/system` 与 `/dev/dma_heap/qcom,system`，环境变量自动配置 `GALLIUM_DRIVER=zink`、`MESA_LOADER_DRIVER_OVERRIDE=zink`、`TU_DEBUG=noconform`，为客体提供原生 **Vulkan 1.4 / OpenGL 4.6** 与 Vulkan Compute 加速；OpenCL 场景由客体发行版按需安装 `mesa-opencl-icd` 并使用 `RUSTICL_ENABLE=zink`（APK 绝不捆绑 80–150 MB LLVM/`libclc`）。

#### Track 2：全品牌统一 VirGL 3D（上游 `virglrenderer`）
- **锁定提交与 Android 适配**：所有非 Adreno 机型（Mali / Immortalis / Exynos Xclipse / PowerVR 等）及未安装 Turnip 的高通机型统一运行打包在 APK 内的 16 KB PIE **`libaegis_virgl.so`**（锁定上游 `virglrenderer` `0ac77b27` + 静态 `libepoxy` `d1f952c4`），经无 `libgbm` surfaceless / 1×1 Pbuffer EGL 适配，内置 **7 项针对 Android GLES 驱动的核心修复补丁**（`scripts/ci/build_virgl.sh`）：
  1. 通过 `eglGetProcAddress` 缓存 `eglDestroySyncKHR`（回退 `eglDestroySync`）并在上下文销毁前解绑当前 `EGLContext`，根治 Android GLES 清理阶段 `SIGABRT`；
  2. 在 Android GLES 下令 `use_integer()` 返回 `true`，修复 Skia / Chromium 整数顶点属性渲染损坏；
  3. 修正 `glVertexBindingDivisor(ve->base.vertex_buffer_index, ...)` 绑定槽位索引，修复实例化矢量图标错乱；
  4. 探测 `GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT` 并在 `vrend_shader_key::fs.dual_src_blend` 按需键控 `EXT_blend_func_extended` 与 `layout(location = 0, index = 0/1)`；
  5. 依据 `tex_conv_table[format].glformat == GL_RED` 准确判定 `A8_UNORM`/`A16_UNORM` 模拟 alpha；
  6. `vrend_renderer_blit_gl` 执行后失效源纹理 `cur_swizzle`/`cur_base`/`cur_max`/`cur_srgb_decode` 状态缓存（并修正 `has_srgb_write_control` 与 `has_texture_srgb_decode` 字段互换错误）；
  7. 在 GLES 3.2 下开放 `arb_or_gles_ext_texture_buffer`（含 `GL_OES_texture_buffer`）支持纹理缓冲对象（TBO）。
- **发行版兼容与上游边界**：容器自动配置 `GALLIUM_DRIVER=virpipe`、`VTEST_SOCKET_NAME=/run/aegis/host/virgl.sock`、`MESA_GL_VERSION_OVERRIDE=3.3`、`MESA_GLSL_VERSION_OVERRIDE=330`，并在 `/tmp/.virgl_test` 自动维护指向 `/run/aegis/host/virgl.sock` 的兼容软链以适配 Debian 12 `Mesa 22.3.6` 忽略环境变量的硬编码路径（切换至 Track 1/3 时自动清理）。`--venus` 保留为实验性开关（因 GKI 5.15–6.6 缺 `/dev/udmabuf`、`vn_renderer_vtest.c` `has_dma_buf_import=false` 及协议尚未跨版本 ABI 稳定）。已知客体上游 Mesa `virgl_vtest_socket.c` 未对 `vws->sock_fd` 加互斥锁：独立 GPU 进程架构的 Chromium 与 Firefox 均完全稳定，单进程多线程共用 GL 上下文的 `Qt5WebEngine` 在非 Adreno Track 2 下可附加 `QTWEBENGINE_CHROMIUM_FLAGS="--disable-gpu"` 规避。

#### Track 3：零失败软件渲染兜底
- 提供 `GALLIUM_DRIVER=llvmpipe` + `LIBGL_ALWAYS_SOFTWARE=1` 选项；同时 `aegis-presenter` 的 200 ms Vulkan AHB 金丝雀失败时自动无缝降级至 CPU AHB 上传，杜绝任何机型黑屏。

### 8.2 工作台显示、交互与安全外设体系

- **分辨率策略与独立横竖屏锁定**：`DesktopResolutionPolicy` 将目标画布偶数对齐于 `[640..3840] × [360..2560]`（总像素上限 `8_300_000`），提供正交画幅模式（`AUTO_FIT` 零黑边 / `720p` / `1080p`）、缩放档位（`100%` / `125%` / `150%` / `200%`）与独立画布横竖屏锁定；自动忽略 IME 软键盘弹起导致的高度抖动以防止重建三缓冲交换链；在 **`100%` 原生分辨率**下持久保留用户在 Linux 内自定义的 `Xft.dpi` / `~/.Xresources` / `xfconf` 配置；外接显示器自动锁定原生 1:1 渲染。
- **平板级多点触控与触控板手势引擎**：`DesktopGestureEngine` 支持双模式切换——**触控板模式**提供视口缩放感知 EMA 平滑相对移动、130 ms 双击拖拽与 450 ms 长按右键；**直触模式**默认提供核心指针、可靠拖拽、双指平滑滚动（含 `ScrollFlingTracker` 120 ms 速度窗指数衰减惯性滚动）、捏合缩放、放大平移与通用四指呼出 HUD；开启原生多点触控后委托 `DesktopNativeTouchEngine` 经 XInput2 透传最高 10 点实时触控（含 35 ms 单指合并缓冲、双指点击右键判别与压感手写笔事件）。
- **双向桌面剪贴板与 CJK IME**：`DesktopClipboardSyncEngine` 全程零明文留存（仅保存 32 字节 SHA-256 摘要），执行 4 步零 Toast 门控（在调用 `readText()` 前先过滤非活跃、自写回声、未变时间戳、Android `EXTRA_IS_SENSITIVE` 密码与非文本内容），配 3 层回声抑制、250 ms 限流与 256 KiB 上限。`presenter_x11.cpp` 通过 8 槽动态 Unicode KeySym 环形映射实现流畅多字中文 IME 输入。
- **外置键鼠 `EVIOCGRAB` 独占接管**：`runtime/aegisd/src/evdev/` 对 `/dev/input/event*` 实施三层 Fail-Closed 分类（仅放行 `BUS_USB`/`BUS_BLUETOOTH`；硬排除 `INPUT_PROP_DIRECT` 触屏、多点触控、手写笔与游戏手柄；正向匹配完整 QWERTY 键盘或相对坐标鼠标），抓取前通过 `EVIOCGKEY` 等待全部按键释放防卡键，由 `epoll` + `inotify` 热插拔循环将事件直推 `Xlorie` `.xaux/evdev.sock`，并内置 **`RCtrl + RAlt`** 紧急释放热键与进程退出自动解抓保护。
- **三层白名单安全 USB 设备直通**：`runtime/aegisd/src/usb/` 面向开发板、CDC-ACM 串口、ADB/Fastboot、调试器、智能卡与受控非引导 HID，建立 4 层纵深审计：Layer 0 接口类全正向白名单（`0x02/0x02`、`0x0A` 伴随数据、`0xFF`、`0xFE`、`0x0B`、排除键鼠触屏后的 `0x03/0x00/0x00`）；Layer 1 封禁所有宿主敏感 sysfs 子系统（`block`/`scsi_host`/`net`/`sound`/`video4linux`/`bluetooth`/`drm`/`mmc_host`/`nvme` 等）；Layer 2 严格绑定驱动白名单（设备层必须为 `usb`，接口层仅限 `None`/`usbfs`/`cdc_acm`/`usbhid`）；Layer 3 解析全部配置的原始 `<dev>/descriptors` TLV 字节流，彻底封堵 `USBDEVFS_SETCONFIGURATION` 切换隐藏接口旁路，**永久拒绝 USB 大容量块存储设备**。
- **低延迟 AAudio 音频与 USB-C DP Alt Mode 外接屏**：App 侧 `aegis_audio_jni.c` 监听 `ct_<id>/pulse.sock`（`0666` + 64 字节令牌），接收 48 kHz 立体声 S16LE PCM，经 32 KiB 严格无锁 SPSC 环（19.2 KiB ≈ 100 ms 音画同步高水位丢帧 + 400 ms 回调卡顿看门狗 + 蓝牙/USB-C DAC 切换断流自动重开）直喂 NDK AAudio MMAP 回调。`AegisExternalPresentation` 基于 `DisplayManager` + `Presentation` 将桌面零拷贝高刷输出至 USB-C DP Alt Mode 2K/4K 外接屏，同时让手机屏幕化作精密触控板与虚拟快捷键区。

---

## 9. 红队验证矩阵与远期边界

### 9.1 12 项 AVD 自动化破坏性红队套件

独立验证程序 `runtime/aegis-redteam`（绝不打包进生产 APK）在三档根权限 Android 模拟器矩阵（**L1**：Android 13 API 33 GKI 5.15 4 KB；**L2**：Android 15 API 35 GKI 6.6 4 KB；**L3**：Android 16 API 36 GKI 6.12 **16 KB**）上自动化执行，覆盖核心 12 项红队条目以及存储、弹性扩容、图形、OCI、Pod 与透明网络等全部专项验证套件：

| 验证组 | 关键红队条目与断言 |
| :--- | :--- |
| **核心隔离与红线（RT1–RT6）** | `rm -rf /* --no-preserve-root` 仅伤及单个 `rootfs.img`（RT1）；Lane B 不可见任何 Android App PID，读写 `/proc/<aegisd>/mem` 与 `/proc/1/root` 全被拒（RT2）；`mknod` 块/字符设备返 `EPERM`、零宿主目录 FD 泄漏（RT3）；`reboot`/`insmod`/`mount`/`setenforce 0` 全返 `EPERM`（RT4）；`kill -9 -1` / 负 PGID / 跨宿主信号严格受限且 `SECCOMP_RET_USER_NOTIF` 零 FD 泄漏（RT5）；Fork/内存压力下守护进程保持 `-500`、`cgroup.freeze`/`cgroup.kill=1` 同步清场（RT6）。 |
| **存储、无痕卸载与 16 KB（RT7–RT12）** | 容器写爆磁盘不越界宿主 `/data` 预留水位（RT7）；`/data/adb`/`/system`/`/vendor` 零字节改动（RT8）；原地 `adb install -r` 升级容器不掉线，运行中强卸 APK 3 秒内进程/cgroup/loop/目录全归零（RT9）；断电重启后零残留且 `e2fsck -p` 干净恢复（RT10）；全过程 `logcat` 零 AegisBox SELinux AVC 拒绝（RT11）；全量 `.so` 通过 16 KB ELF 对齐门禁，4 KB 与 16 KB AVD 间 `ext4 -b 4096` 与 `.abox` 双向启动与迁移通过（RT12）。 |
| **弹性存储、图形与 OCI/Pod 专项** | 大容量稀疏零膨胀、离线只增扩容与 `FITRIM` 回收、单层 OverlayFS 回滚/冷合并、SAF Exchange 符号链接越权拦截、`/tmp/.X11-unix` 符号链接 RCE 防护、驱动目录 Vault 封锁、OCI 白名单解包与 `LaneBOciService` UID 围栏、命名卷单写者锁、崩溃熔断、TPROXY TCP/UDP 透明转发与 SSRF 拦截、Opt-In Pod 共享网络/内部 DNS/健康检查与 `aegis-oci` 白名单校验。 |

### 9.2 真机非破坏性 5 发行版全矩阵验证

生产真机严禁执行未验证破坏性实验，仅接受只读探针（`scripts/probe_device.sh`）及非破坏性回归验证，并在验证后确保零残留。官方内置并持续实机回归 **5 大 Linux 发行版**（下载均经 SHA-256 校验，LinuxContainers 镜像采用 SimpleStreams 版本交集交叉核验）：
- **Alpine Linux 3.21.3**（`musl`，极速轻量）
- **Ubuntu 24.04.5 LTS**（`glibc 2.39`，原生 16 KB 就绪）
- **Debian 13 Trixie**（`glibc 2.41`，原生 16 KB 就绪）
- **Debian 12 Bookworm**（`glibc 2.36`，经典稳定 LTS）
- **Arch Linux**（滚动发行版，原生 16 KB 就绪）

### 9.3 远期规划与永久否决反模式索引

- **v2.0+ 预留演进方向**：原生 Android Wayland 合成器与真小数倍 HiDPI（`wp_fractional_scale_v1`）、高层帧级视频硬解代理、`virglrenderer --venus` 跨品牌原生 Vulkan 演进、Adreno 端到端零拷贝 DMA-BUF Blit、`AvfBackend`（pKVM）可选后端、`Box64`/`FEX` 多架构转译及可选私有 Router NetNS（`veth + br0`）。
- **永久否决反模式**：USB 大容量块存储直通、`dockerd`/`containerd`/`docker.sock`、`pasta`/`passt`、跨容器共享只读 OverlayFS OCI 镜像层、切片级 `AMediaCodec ↔ VA-API (libva)` 桥接、APK 内置 LLVM/`libclc` `Rusticl`，以及任何触碰宿主机分区、`iptables`、`sepolicy.rule` 或 KernelSU 开机脚本的方案。

完整远期调研条件、架构权衡与反模式否决依据详见 [docs/TODO.md](TODO.md)。
