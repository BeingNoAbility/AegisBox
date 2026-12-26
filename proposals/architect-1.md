# 架构设计方案：LinBox —— 面向 KernelSU 时代的零内核侵袭、硬件加速 Android 原生 Linux 主机平台

- **提案架构师**：`architect-1`（第 1 阶段独立盲设计方案）
- **适用设备基线**：出厂 Android 13（Linux GKI 5.15，例如红魔 8S Pro / 骁龙 8 Gen 2）至 Android 16/17（Linux GKI 6.12+，截至 2026 年最新主流版本），已通过 KernelSU（含 KernelSU-Next / SukiSU 等 LKM 或 GKI 模式）获取 Root 权限的主流品牌手机。
- **核心定位**：在不修改原厂内核、不改动系统分区、不安装高危内核模块的前提下，以原生硬件速度、完整 GPU 加速桌面、铁壁级隔离与 100% 无痕卸载，重塑新时代的「Android 随身高性能 Linux 主机」。

---

## 1. 核心技术路线抉择（带实证否决矩阵）

在确定架构前，首先结合 2025–2026 年 Android 生态、GKI 内核与移动芯片实证信息，对五大候选路线进行严格评估：

| 候选路线 | 核心原理 | 实证可行性与性能/安全评估 | 结论 |
| :--- | :--- | :--- | :--- |
| **路线 A：虚拟机（AVF / pKVM / QEMU）** | 借助 Android 16+ AVF Linux Terminal 或 KVM/QEMU 运行完整 Guest 内核 | **不可作为通用主引擎**：<br>1. **芯片与系统硬门槛**：实证表明，骁龙 8 Gen 2（红魔 8S Pro）在 EL2 运行高通私有 **Gunyah** Hypervisor（`/dev/gunyah`），原厂不暴露 `/dev/kvm`，仅支持签名受保护的 Microdroid pVM，无法运行非保护通用 Linux VM；且 Android 13 根本不存在 AVF Terminal。即便在 2025–2026 年的 Android 16/17 上，非 Pixel 品牌（三星、红魔、部分国产 ROM 与联发科平台）对非保护 AVF VM 的开放依然高度碎片化。<br>2. **软件模拟不可接受**：无 KVM 时的 QEMU TCG 存在 5×–15× CPU 性能折损，违背高性能目标。<br>3. **内存双重开销**：VM 需静态预留大块内存且 GPU 虚拟化开销高。 | **否决为主引擎**<br>（仅保留未来架构接口，供少数支持 AVF 的新机可选扩展） |
| **路线 B：用户态 PRoot（Termux `proot-distro` 模式）** | 基于 `ptrace` 拦截并改写系统调用模拟 rootfs | 无需 Root，但每次文件/进程系统调用均触发多次上下文切换，编译、包管理与浏览器 I/O 开销巨大；无法发挥 KernelSU 能力，难以支撑“高性能主机”定位。 | **否决** |
| **路线 C：强制定制 GKI 内核或加载外部 `.ko` 模块（如 `lkm4ctr` / `droidspaces-lkm`）** | 重编内核开启 `PID_NS`/`SYSVIPC` 或动态 `insmod` 注入容器子系统 | **直接触犯红线一（绝不砖机）与通用性**：<br>1. 实证表明，原厂 GKI（`android13-5.15` ~ `android16-6.12`）冻结了 KMI/kABI；修改 `gki_defconfig` 开启 `CONFIG_SYSVIPC`/`CONFIG_PID_NS` 会改变 `task_struct` 布局，破坏原厂 `vendor_dlkm` 模块导致内核崩溃/无限重启，且破坏 OEM 相机/快充特性与无缝 OTA。<br>2. 动态加载外部 `.ko` 模块强依赖具体 KMI 签名，每次月度安全补丁或大版本 OTA 都可能引发 KMI 失配或 Kernel Panic。<br>3. 主流 KernelSU 用户广泛采用 **LKM 模式**（仅修补 `init_boot.img`，保留 100% 原厂 OEM GKI 内核）。 | **否决为强制依赖**<br>（绝不要求用户刷第三方内核或加载高危 `.ko`） |
| **路线 D：传统裸 `chroot`（Linux Deploy 模式）** | 在全局挂载命名空间直接 `chroot` 并 bind-mount 宿主 `/dev`、`/proc`、`/sdcard` | **直接触犯红线一与红线二**：容器内 `rm -rf /` 可直接抹除 `/sdcard` 个人照片；暴露 `/dev/block/*` 可写坏字库变砖；共享宿主机全局挂载树导致退出时 `umount: target is busy` 残留挂载点，甚至拖垮 Android。 | **否决** |
| **路线 E（选定）：零内核侵袭、原厂 Stock-GKI 原生硬化容器架构（双层自适应引擎）** | 基于 100% 原厂 GKI 必带原语（Mount NS + `pivot_root` + Cgroup v2 + CapDrop + `SECCOMP_RET_USER_NOTIF` + 单文件稀疏镜像），并在内核支持完整 NS 时自动无感升级 | **唯一同时满分满足全部产品目标与三条红线的路线**：<br>- **100% 通用**：无需换内核、无需任何 KernelSU 开机模块，覆盖 Android 13（红魔 8S Pro）至 Android 17 全品牌原厂 GKI。<br>- **近裸机性能**：零 `ptrace` 拦截、零虚拟化 CPU 税、原生内存共享与双轨 GPU 硬件加速。<br>- **铁壁隔离 & 零砖机 & 卸载无痕**：所有持久化数据收口于单一应用私有目录，运行时态全在 RAM 私有命名空间。 | **最终选定核心架构** |

---

## 2. 全局系统架构与核心分层

系统采用**「单 App 集成控制呈现 + 静态原生特权守护进程 + 镜像化硬化容器」**三层解耦架构，彻底告别旧时代需要用户串联 Termux、Termux-X11、VNC、PulseAudio 与十几个手动脚本的碎片化体验。

```mermaid
flowchart TB
    subgraph AndroidHost["Android 宿主空间 (Android 13 ~ 17 / 原厂 GKI 5.15 ~ 6.12+)"]
        subgraph AppUI["LinBox Android App (普通应用 UID，零存储权限，allowBackup=false)"]
            UI["管理控制台 & 终端 UI (Compose)"]
            Display["内置统一显示引擎\nLorie X11 (DRI3+AHB) / Wayland 桥\n+ USB-C DP 外接屏支持"]
            Audio["内置低延迟音频服务\n(AAudio Native Server)"]
            NetBridge["VPN-Aware 网络辅助\nAndroid DnsResolver 转发器\n+ 可选本地代理"]
            GpuHost["Bionic 原生 GPU 宿主机服务\n(Venus/Vortek Vulkan 代理 / VirGL+ANGLE)"]
            SAF["受控文件交换与备份\n(Android SAF + 本地 SFTP/WebDAV)"]
        end

        subgraph KSU["KernelSU 授权层 (仅 App Profile，零系统分区改动，默认零开机模块)"]
            AppProf["KernelSU App Profile\n(按需提权启动守护进程)"]
        end

        subgraph Daemon["linboxd 特权监管守护进程 (Rust/C 静态编译，脱离 App Cgroup)"]
            Mgr["实例生命周期管理器 & inotify 卸载哨兵"]
            SeccompSup["Seccomp USER_NOTIF 实时裁决器\n(PID/信号边界 + 危险调用拦截)"]
            CgroupCtrl["Cgroup v2 控制器\n(/sys/fs/cgroup/linbox/inst_X)"]
            MountCtrl["私有 Mount NS + Loop(AUTOCLEAR)\n+ pivot_root 构建器"]
        end

        subgraph Vault["单一持久化保险库 (/data/user/0/app.linbox/files/vault/)"]
            Img1["debian-13/rootfs.img (稀疏 ext4)"]
            Img2["arch-dev/base.erofs + delta.img"]
        end
    end

    subgraph Guest["硬化 Linux 容器实例 (RAM 私有 Mount NS + Cgroup v2 切片)"]
        Init["轻量级容器 Supervisor (Tier 1)\n或原生 systemd (Tier 2 自动升级)"]
        UserEnv["桌面与开发环境 (UID 60000 + GID 3003)\nXFCE / KDE / Wayland / Chromium / Firefox / VS Code"]
        GpuGuest["容器内图形驱动栈\nFast Path: Mesa Turnip + Zink (/dev/kgsl-3d0)\nUniversal Path: Venus/Vortek ICD + Zink / VirGL"]
        Shmem["/dev/shm (tmpfs) + memfd 版 libandroid-shmem"]
    end

    UI <-->|"加密本地 Unix Socket / Protobuf"| Mgr
    AppProf -.->|"按需拉起"| Daemon
    MountCtrl -->|"loop 挂载 (只驻留私有 Mount NS)"| Vault
    MountCtrl --> Guest
    CgroupCtrl -->|"freeze / kill / memory.max / cpuset"| Guest
    SeccompSup <-->|"仅拦截极低频危险 Syscall"| Guest
    Display <-->|"Unix Socket + DMA-BUF/memfd"| UserEnv
    Audio <-->|"本地认证 Socket (Pulse/PipeWire 协议)"| UserEnv
    NetBridge <-->|"本地 DNS/代理 Socket"| UserEnv
    GpuGuest <-->|"路径 B 跨 libc 零拷贝环"| GpuHost
```

### 核心设计原则摘要
1. **默认零 KernelSU 模块（Zero-Module-By-Default）**：不向 `/data/adb/modules/` 写入任何文件，不使用 `post-fs-data.sh` / `service.sh`，不依赖 KernelSU Metamodule 或 OverlayFS，不向磁盘写入 `sepolicy.rule`。仅通过 KernelSU 原生的 **App Profile** 授予主 App 提权能力。
2. **单一持久化保险库（Single-Vault Containment）**：应用的所有磁盘持久化数据（Linux 镜像、快照、配置）100% 严格存放于 `/data/user/0/<pkg>/files/vault/`；所有运行时挂载点、Cgroup 目录、Socket 均只存在于内存态（RAM `tmpfs` / `cgroupfs` / 私有 Mount NS），重启自动归零。
3. **热路径零开销，危路径强裁决**：常规计算、内存、文件读写、图形提交 100% 走原生内核路径（零 `ptrace` 损耗）；仅对极低频的系统破坏类调用实施内核态能力剥离与 Seccomp-BPF 裁决。

---

## 3. 原厂 GKI 深度隔离与双层自适应引擎（攻克红线一与核心兼容性）

### 3.1 实证原厂 GKI 内核能力基线（Android 13–17）

根据对 AOSP `android.googlesource.com/kernel/common`（`android13-5.15`、`android14-6.1`、`android15-6.6`、`android16-6.12`）`arch/arm64/configs/gki_defconfig` 的查证，原厂 GKI 内核的真实能力边界如下：

| 内核能力项 | 原厂 Stock GKI 状态（5.15 ~ 6.12） | 对架构的直接决定意义 |
| :--- | :--- | :--- |
| `CONFIG_NAMESPACES=y`（含 **Mount NS `CLONE_NEWNS`**） | **全部原生启用** | 可以构建完全隔离的私有挂载树并使用 `pivot_root` 彻底卸载宿主根目录 |
| `CONFIG_CGROUPS=y` + **Cgroup v2**（含 Linux 5.14+ **`cgroup.kill`** / **`cgroup.freeze`** / `CONFIG_MEMCG` / `CONFIG_CPUSETS`） | **全部原生启用**（GKI 5.15 起已全部涵盖 5.14+ 特性） | 即使没有 `PID_NS`，也能**原子级无竞争彻底杀光容器进程树**、支持毫秒级挂起/恢复与内存上限约束 |
| `CONFIG_SECCOMP_FILTER=y` + **`SECCOMP_RET_USER_NOTIF`**（Linux 5.0+） | **全部原生启用**（Android 沙盒强制依赖） | 可在不修改内核的前提下，用 JIT BPF + 低频用户态裁决彻底封死跨进程 `kill`/提权/挂载逃逸 |
| `CONFIG_BLK_DEV_LOOP=y` / `CONFIG_EXT4_FS=y` / `CONFIG_OVERLAY_FS=y` / `CONFIG_EROFS_FS=y` / `memfd_create` | **全部原生启用** | 支持单文件稀疏 ext4 镜像、镜像间 OverlayFS 快照与现代 `memfd` 共享内存 |
| `CONFIG_PID_NS` / `CONFIG_IPC_NS` / `CONFIG_UTS_NS` / `CONFIG_NET_NS` / `CONFIG_USER_NS` | **原厂 GKI 默认未开启（`is not set`）** | **绝不能把 `PID_NS`/`NET_NS`/`systemd` 当作运行前提！** 必须将无完整 NS 的原厂环境设计为一等公民 |
| `CONFIG_SYSVIPC`（System V `shmget`/`semget`） | **原厂 GKI 默认未开启**（Android 5.18+ 同时移除了 `ashmem`，全面转向 `memfd`） | 必须内置基于 `memfd_create` 的 SysV SHM 兼容层，并优先引导浏览器与桌面走 Wayland / `memfd` |

### 3.2 Tier 1（默认通用模式 —— 100% 原厂 GKI）六重纵深防御

针对占绝对主流的原厂 GKI + KernelSU LKM 设备，`linboxd` 构建以下六层相互独立、无法从容器内绕过的纵深隔离防线：

1. **私有 Mount Namespace + `pivot_root` 物理断链**
   - `linboxd` 启动容器子进程前调用 `unshare(CLONE_NEWNS)` 并将根挂载传播属性设为 `mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL)`，彻底阻断挂载事件向 Android 宿主传播（也不会受 Android 侧挂载变化干扰，且彻底避开 SuSFS 挂载冲突问题）。
   - 在内存态 `tmpfs` 中挂载容器的 `rootfs.img`，随后执行 **`pivot_root(new_root, put_old)` + `umount2(put_old, MNT_DETACH)`**。
   - **安全证明**：与传统 `chroot`（仍保留宿主 `/` 挂载引用、易被逃逸）不同，`pivot_root` 后容器挂载树中**根本不存在** Android 的 `/system`、`/vendor`、`/data`、`/sdcard`，彻底从内核 VFS 层面物理隔离。

2. **极简白名单 `/dev` 与脱敏 `/proc`、`/sys`**
   - **严禁 bind-mount 宿主 `/dev`**！在容器内创建全新的私有 `tmpfs` 挂载于 `/dev`（带 `nosuid,strictatime,mode=755`），仅由 `linboxd` 在降权前精确创建白名单设备节点：
     - 基础安全节点：`null`、`zero`、`full`、`random`、`urandom`、`tty`、`ptmx`（指向独立 `devpts` `newinstance`）、`/dev/shm`（独立 `tmpfs`）。
     - 按需 GPU 节点：仅当启用高通 Turnip 快路径时，单独映射 `/dev/kgsl-3d0` 与 `/dev/dma_heap/system`；**绝对禁止出现 `/dev/block/*`、`/dev/mem`、`/dev/kmsg`、`/dev/binder`、`/dev/hwbinder`、`/dev/input/*`、`/dev/mtd*`、`/dev/ufs*`**。
   - `/sys` 以只读模式挂载并覆盖屏蔽敏感路径（`/sys/power`、`/sys/firmware`、`/sys/fs/selinux`、`/sys/kernel/uevent_helper`、`/sys/class/leds`），防止容器探测或触发宿主机电源/SELinux 节点。
   - `/proc` 挂载独立实例并遮罩 `/proc/sysrq-trigger`、`/proc/kcore`、`/proc/kmsg`、`/proc/sys/kernel`、`/proc/keys`、`/proc/acpi`；对普通 Linux 用户（UID 60000）结合 `hidepid=2` 隐藏宿主 Android 进程视图。

3. **严格 Capability 边界剥离（`PR_CAPBSET_DROP` + `PR_SET_NO_NEW_PRIVS`）**
   - 在移交控制权给容器内 init 之前，永久从 Bounding Set 剥离所有可危及宿主机的内核能力：
     - 剥离 `CAP_SYS_BOOT`：容器内执行 `reboot` / `shutdown` / `kexec_load` 永远返回 `EPERM`，绝不影响手机开关机；
     - 剥离 `CAP_MKNOD` & `CAP_SYS_RAWIO`：彻底杜绝容器内 root 通过 `mknod /tmp/sda b 8 0` 伪造块设备重写 UFS 字库；
     - 剥离 `CAP_SYS_MODULE`：彻底禁止加载/卸载任何内核模块；
     - 剥离 `CAP_SYS_ADMIN`：阻断容器内 `mount` 宿主分区、`swapon`、`setns` 逃逸；
     - 剥离 `CAP_NET_ADMIN`：阻断容器篡改 Android `netd` 路由表、`iptables` 与 VPN 规则；
     - 剥离 `CAP_SYS_TIME`、`CAP_MAC_ADMIN`、`CAP_MAC_OVERRIDE`、`CAP_SYSLOG`：防止篡改系统时钟（破坏 TLS 证书）或触碰 SELinux。
   - 保留 `CAP_CHOWN`、`CAP_DAC_OVERRIDE`、`CAP_FOWNER`、`CAP_SETUID`、`CAP_SETGID`、`CAP_NET_BIND_SERVICE`、`CAP_KILL`（受下方 Seccomp 严格约束）等包管理与服务运行所需的最小能力集，确保 `apt`/`dpkg`/`pacman`/`sshd`/`nginx` 100% 正常工作。

4. **基于 `SECCOMP_RET_USER_NOTIF` 的“软 PID 边界”与危险调用封堵（关键创新）**
   - **解决痛点**：原厂 GKI 没有 `CONFIG_PID_NS`，若容器内 root 进程（如执行 `apt` 时）误执行 `kill -9 -1` 或 `kill -9 <android_pid>`，或恶意程序 `ptrace` 宿主机 UID 0 进程（`init`/`zygote`/`netd`/`lmkd`），将导致 Android 崩溃重启。
   - **工程解法**：利用 GKI 5.15+ 全系内置的 `CONFIG_SECCOMP_FILTER` 与 `SECCOMP_RET_USER_NOTIF`（Linux 5.0 引入）：
     - **硬封堵黑名单（BPF 直接返回 `-EPERM`）**：`reboot`、`kexec_load`、`kexec_file_load`、`init_module`、`finit_module`、`delete_module`、`mknod`、`mknodat`、`mount`、`umount2`、`pivot_root`、`swapon`、`swapoff`、`bpf`、`perf_event_open`、`settimeofday`、`clock_settime`、`syslog`、`acct`、`io_uring_setup`（防内核面攻击）。
     - **信号与调试边界裁决（`SECCOMP_RET_USER_NOTIF` 交由 `linboxd` 校验）**：仅拦截 `kill`、`tkill`、`tgkill`、`pidfd_open`、`pidfd_send_signal`、`rt_sigqueueinfo`、`ptrace`、`process_vm_readv`、`process_vm_writev`：
       - `linboxd` 查询当前容器专属 Cgroup（`/sys/fs/cgroup/linbox/inst_<id>/cgroup.procs`）维护的内存态 PID 集合（微秒级 O(1) 哈希校验，并通过 `SECCOMP_IOCTL_NOTIF_ID_VALID` 防 PID 复用竞态）。
       - 目标 PID 属于本容器 → 放行；
       - 目标 PID 属于宿主 Android 或其他容器 → 直接返回 `-ESRCH`（令宿主机进程在逻辑上“彻底不可见、不可触达”）；
       - 若为广播信号 `kill(-1, sig)` → 由 `linboxd` 仅向本容器 Cgroup 内进程安全投递，绝不波及宿主机！
     - **性能实证**：`read`/`write`/`openat`/`mmap`/`ioctl`/`futex`/`epoll`/`clone`/`execve` 全部走 BPF `SECCOMP_RET_ALLOW` 快路径（arm64 JIT 耗时约十余纳秒），对编译、渲染、浏览器、数据库性能影响趋近于 **0%**。

5. **Android UID 零碰撞映射（实证 `android_filesystem_config.h`）**
   - 经查证 AOSP `android_filesystem_config.h`，Android 系统中 **`UID 1000` 是 `AID_SYSTEM`（即 `system_server` 核心系统服务！）**，`10000–19999` 为普通 App，`20000–59999` 为 SDK Sandbox 与共享/缓存 GID，`90000–99999` 为 Isolated 进程，`100000+` 为多用户偏移；**`60000–89999` 区间完全未被 Android AOSP 分配**。
   - 传统 chroot 工具直接创建 Linux 默认首用户 `UID 1000`，导致桌面进程与 Android `system_server` 发生危险的 UID 重叠。
   - **LinBox 规范**：预置普通桌面用户固定分配至 **`UID 60000 / GID 60000`（多实例依次递增 60001、60002...）**，并附加 **`GID 3003 (aid_inet)`**；彻底消除与 Android 系统服务和所有用户 App 的 UID 碰撞！

6. **Cgroup v2 专属切片：原子启停、防资源枯竭与毫秒级冻结**
   - 每个容器运行在独立内存态 Cgroup v2 路径 `/sys/fs/cgroup/linbox/inst_<id>/`：
     - **防宿主 OOM（保护日常通话/微信）**：默认配置 `memory.high`（如物理内存 50%）与 `memory.max`（如 65%，用户可调），容器内内存泄漏只触发容器内部 OOM Killer，绝不拖死 Android `SystemUI` 或来电接听。
     - **防 Fork Bomb**：结合 `RLIMIT_NPROC`（默认 4096）与 `pids.max`（若内核支持 `CONFIG_CGROUP_PIDS`）。
     - **性能/省电大小核模式**：基于 GKI 内置 `CONFIG_CPUSETS`，支持一键切换“全核满血模式”（桌面/编译）与“后台小核节能模式”（仅绑小核运行 SSH/服务，手机不发烫）。
     - **零耗电瞬时暂停/恢复**：写入 `cgroup.freeze = 1` 即可毫秒级冻结整个 Linux 桌面（0% CPU 占用），切回时写入 `0` 瞬间恢复现场。
     - **无残留原子停机（攻克传统 Linux Deploy 痛点）**：停机流程为：`向容器 Supervisor 发 SIGTERM (等待 5s 优雅落盘) → 写 cgroup.freeze = 1 (锁死防新 fork) → 写 cgroup.kill = 1 (Linux 5.14+ 内核原子级全杀，零逃逸) → 等待 cgroup.events populated=0 → 退出私有 Mount NS（自动卸载所有挂载点 + LO_FLAGS_AUTOCLEAR 自动释放 loop 设备）`。**永远不会出现 `umount: target is busy`！**

### 3.3 Tier 2（自动无感升级）与无 `CONFIG_SYSVIPC` 的生态补全

- **自动能力探测与升级**：`linboxd` 启动时通过试探性 `unshare()` 动态检测内核能力。若用户设备本身运行支持完整 `PID_NS`/`UTS_NS`/`IPC_NS`/`SYSVIPC` 的内核（例如未来新版 GKI 或用户自选的合规容器内核），`linboxd` **自动无感升级至 Tier 2**，开启真 `PID_NS`、支持运行原生 `systemd` 作为 PID 1，并自动卸载冗余的 SysV SHM 垫片。
- **Tier 1 服务管理**：在原厂 GKI 下内置轻量级 **s6 / 嵌入式 Rust Supervisor** 管理后台服务（SSH、DBus、CUPS、PostgreSQL、Docker-free 开发栈），并提供兼容性 `systemctl` 轻量垫片映射常用服务启停命令。
- **无 `CONFIG_SYSVIPC` 下的浏览器与桌面完美运行**：
  - 实证表明，原厂 Android 内核缺少 `CONFIG_SYSVIPC`，且 5.18+ 已移除 `ashmem` 转向 `memfd_create`。
  - Tier 1 自动为容器注入：**① 大容量 `/dev/shm` `tmpfs`；② 现代化改造的 `memfd_create` 版 `libandroid-shmem.so`（通过 `/etc/ld.so.preload` 仅在缺少内核 `SYSVIPC` 时按需生效，基于匿名 `memfd` + `SCM_RIGHTS` 仿真 `shmget/shmat`）；③ 预置 Chromium / Firefox / VS Code 优化启动配置**（默认启用 Wayland 原生后端 `--ozone-platform=wayland` / `MOZ_ENABLE_WAYLAND=1` 绕开老旧 MIT-SHM，并在外层容器沙盒保障下自动传递 `--no-sandbox` 避免浏览器重复尝试已被禁用的 `CLONE_NEWUSER`）。

---

## 4. 图形显示与全芯片 GPU 硬件加速体系

要让“手机变成真正流畅的随身桌面主机”，图形子系统必须同时解决两大历史难题：**跨 libc（容器 glibc vs 宿主 Android Bionic）的 GPU 驱动鸿沟**，以及**全主流芯片（骁龙 Adreno + 天玑/Tensor Mali + 三星 Xclipse）的硬件加速通用性**。

### 4.1 统一内置双协议零拷贝显示引擎（集成于 LinBox App）

彻底摆脱外部 Termux:X11 与慢速 VNC，将显示服务器直接内置于 LinBox Android App（NDK C/C++ 核心）：

1. **双协议并行支持**：
   - **高兼容 X11 通道（基于 Lorie 架构深度集成）**：完整支持 **DRI3 + Present 扩展**，直接通过 `SCM_RIGHTS` 接收容器内 GPU 渲染产出的 `DMA-BUF` 句柄并导入 Android **`AHardwareBuffer` / EGLImage** 提交给 `SurfaceFlinger`（实现真正零拷贝上屏）；同时内置基于 `memfd` 的 MIT-SHM 2D 加速，完美兼容 XFCE4、LXQt、KDE Plasma X11、GIMP、LibreOffice 与各类传统 X11 软件。
   - **现代 Wayland 通道（借鉴 Anland 缓冲共享范式）**：在容器运行时目录暴露 `wayland-0` Unix Socket，通过 `wl_shm` (`memfd`) 与 `zwp_linux_dmabuf_v1` 将现代 Wayland 客户端（Chromium/Firefox Wayland、GTK4/Qt6、Sway/Labwc/KDE Wayland）直接桥接至 Android `SurfaceView` / `AHardwareBuffer`。Wayland 天然不依赖 SysV IPC，支持现代 HiDPI 分数缩放与高刷（120Hz/144Hz）无撕裂合成。
2. **输入体系与 USB-C DP Alt Mode 外接显示器**：
   - 完整支持蓝牙/USB 键鼠、`View.requestPointerCapture()` 原始相对鼠标（流畅操控 IDE、CAD、3D 视图）、多指触控板手势与直接触控模式切换、屏幕底部可折叠终端快捷键栏（Ctrl/Alt/Esc/Tab/Fn）。
   - **原生外接桌面模式**：对接 Android 13–17 的 `Presentation` API 与 Android 15/16/17 Desktop Mode，插上 USB-C DisplayPort Alt Mode 显示器（红魔 8S Pro 等旗舰均原生支持）即可在外屏以原生 2K/4K 独立分辨率全屏输出 Linux 桌面，手机屏幕自动变为无线触控板/副屏。

### 4.2 自适应双轨 GPU 硬件加速架构（全主流芯片覆盖）

`linboxd` 在启动时自动探测设备 GPU 型号（`/sys/class/kgsl/kgsl-3d0`、Android `Vulkan` 设备属性），智能选择最优加速轨，无需用户手动折腾环境变量或自己编译 Mesa：

```mermaid
flowchart LR
    App["Linux 图形应用\n(Chromium / Firefox / VS Code / Blender / DE)"]

    subgraph FastPath["快路径 A：高通骁龙 Adreno 6xx/7xx/8xx (如红魔 8S Pro Adreno 740)"]
        ZinkA["Mesa Zink (OpenGL 4.6 → Vulkan)"]
        Turnip["内置只读叠加层：Mesa Turnip Vulkan ICD"]
        KGSL["受控节点 /dev/kgsl-3d0 + /dev/dma_heap"]
    end

    subgraph UnivPath["通用路径 B：联发科 Mali/Immortalis · Tensor · Exynos Xclipse · Adreno 兜底"]
        ZinkB["Mesa Zink / 原生 Vulkan 客户端"]
        VkClient["容器内 glibc Vulkan IPC 客户端 ICD\n(Mesa Venus / Vortek-style RingBuffer)"]
        VkHost["LinBox App 内置 Bionic GPU 宿主服务\n(直连原厂 /vendor libvulkan.so + AHardwareBuffer)"]
        Fallback["二级兜底：VirGL + Android ANGLE (GLES→Vulkan)\n三级保底：LLVMpipe 软件渲染 (崩溃自动自愈)"]
    end

    SF["Android SurfaceFlinger (AHardwareBuffer 零拷贝上屏)"]

    App -->|"Adreno 且 Turnip 已验证"| ZinkA --> Turnip --> KGSL --> SF
    App -->|"Mali / Xclipse / 未知 GPU"| ZinkB --> VkClient <-->|"memfd 共享环 + Unix Socket\n(彻底跨过 glibc↔Bionic ABI 鸿沟)"| VkHost --> SF
    VkClient -.->|"驱动兼容异常时自动降级"| Fallback --> SF
```

- **快路径 A（高通骁龙旗舰黄金路径 —— Adreno 740/750/830 等）**：
  - 实证表明，Mesa **Freedreno Turnip** 在 Adreno 740（骁龙 8 Gen 2 / 红魔 8S Pro）与 Adreno 750（骁龙 8 Gen 3）上已高度成熟稳定，对 Adreno 830（骁龙 8 Elite `A8xx`）也在持续快速迭代完善；配合 **Mesa Zink** 可提供完整的桌面 OpenGL 4.6 与原生 Vulkan 1.3+ 硬件加速。
  - **关键工程体验**：各 Linux 发行版自带的旧版 Mesa 往往不含最新 KGSL Turnip 补丁。LinBox 将预编译、按 GPU 代际验证过的 Turnip+Zink 动态库打包为独立只读库包，启动时以只读 bind-mount 注入容器专属驱动目录（通过 `VK_ICD_FILENAMES` / `LIBGL_DRIVERS_PATH` 生效），**不污染发行版 `apt`/`pacman` 包数据库**，且支持应用内一键切换/回滚驱动版本（例如针对 Adreno 830 在实验版 Turnip 与路径 B 原厂驱动间一键切换）。
- **通用路径 B（打破“只服务高通”的魔咒 —— 全面覆盖天玑 Mali / Tensor / Exynos / 全品牌）**：
  - 实证表明，ARM Mali/Immortalis 等芯片不开放类似 `/dev/kgsl` 的开源直连通道，且容器内 `glibc` 无法直接加载 Android `bionic` 专有驱动（`libhybris` 在新 Android 版本上极易崩溃）。
  - **LinBox Bionic GPU 代理服务**：由运行在 Android 宿主空间的 Bionic 原生进程直接加载手机原厂 `libvulkan.so`（天然完美适配所有品牌手机的 Mali、Immortalis、Xclipse、PowerVR 及新款 Adreno 原厂驱动！），向容器暴露两条成熟通道：
    - **B1 主通道（Vulkan IPC 透传 —— Mesa Venus / Vortek-style 共享内存环）**：容器内 glibc 客户端通过 `memfd` 环形缓冲区 + Unix Socket 将 Vulkan 指令批处理提交给 Android Bionic 宿主渲染器执行，并借助 `AHardwareBuffer` 零拷贝呈现；实证表明该模式（如 Winlator Vortek 与 Mesa Venus r32p0+）已成功打通 Mali/Xclipse 的高性能 Vulkan 与 Zink OpenGL 加速。
    - **B2 稳定兜底（VirGL + Android ANGLE）**：对驱动存在缺陷的老款/小众 Mali GPU，自动切换至 `virgl_test_server_android` 配合 Android **ANGLE**（OpenGL ES-on-Vulkan），确保至少拥有流畅的桌面合成与浏览器硬件加速。
    - **B3 故障隔离自愈**：GPU 渲染服务独立于容器与 Android UI 运行；即便驱动崩溃，显示端自动重连或降级为 LLVMpipe，**绝不导致手机花屏、死机或容器进程丢失**。

---

## 5. 存储引擎、零数据触碰与无痕卸载（红线二与红线三的闭环证明）

### 5.1 规避 Android F2FS + FBE 陷阱的虚拟磁盘架构

实证表明，Android 13–17 的 `/data` 分区普遍采用 **F2FS + 文件级加密（FBE / `fscrypt`）**：
- 直接把 Linux 文件散落解压到 `/data` 会面临 F2FS 大小写折叠（casefold）、SELinux 扩展属性冲突与删除缓慢问题；
- 直接在 F2FS/FBE 上叠放 `overlayfs` `upperdir` 在多款 OEM 机型上存在已知兼容故障；
- 对位于 F2FS/FBE 上的稀疏 loop 镜像强开 `O_DIRECT`（`losetup --direct-io=on`）在动态分配块时存在元数据同步落盘风险，意外断电易导致 ext4 损坏。

**LinBox 存储方案设计**：
1. **单文件稀疏 `ext4` 镜像（默认）**：每个 Linux 实例对应 `/data/user/0/<pkg>/files/vault/instances/<id>/rootfs.img`（支持多实例并存，例如一台手机同时装 Debian 办公 + Arch 开发）。虚拟上限可设 32GB–256GB，实际物理占用仅约 1.5GB 起步，按需动态增长。
2. **安全挂载与断电自愈**：
   - 始终通过内核 `LOOP_CONFIGURE` 附带 **`LO_FLAGS_AUTOCLEAR`** 挂载（进程退出或异常崩溃时，内核自动解绑 `/dev/block/loop*`，永不泄漏 loop 设备）。
   - **默认不强制开启 `O_DIRECT`**，走标准页缓存 + ext4 日志模式（`data=ordered,barrier=1`），消除 F2FS+FBE 稀疏写入断电损坏风险；每次启动挂载前自动执行快速 `e2fsck -p` 校验自愈。
3. **自动空间回收（杜绝镜像只涨不缩）**：
   - 利用 Linux loop 驱动将 `discard` 翻译为 `FALLOC_FL_PUNCH_HOLE` 的特性，在容器空闲或优雅关机前自动触发 `fstrim` 打洞回收，将容器内删除文件释放的块真正归还给 Android `/data` 分区。
4. **原生一键快照与安全回滚（零 F2FS 冲突）**：
   - 支持**双镜像只读基座模式（实验/沙盒模式）**：将系统底座打包为只读 `base.img`（EROFS/ext4），写入层放于独立 `delta.img`（ext4），在容器私有 Mount NS 内用内核 `overlayfs` 组合两者——因 `lowerdir` 与 `upperdir` 均位于纯净的 ext4/EROFS 块设备内，**100% 免疫 Android F2FS 兼容性问题**，一键即可清空 `delta.img` 瞬间重置系统！
   - 支持**冻结一致性备份与增量导出**：点击备份时，通过 `cgroup.freeze=1` 冻结容器 I/O + `sync`，随后以流式 `zstd` 稀疏归档（`.linbox.zst`）经 Android **SAF（Storage Access Framework）** 导出至用户指定的 USB-C 外接移动硬盘、SD 卡或云盘，还原时一键校验 SHA-256 并导入。

### 5.2 绝不碰用户数据的铁壁策略（红线二闭环）

1. **零敏感存储权限**：LinBox Android App 在 `AndroidManifest.xml` 中**不声明** `MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_IMAGES`、`READ_MEDIA_VIDEO`、`READ_EXTERNAL_STORAGE` 等任何宽泛存储权限，从 Android 框架层面自证清白。
2. **容器内零宿主数据挂载**：容器私有 Mount NS 中**绝对不默认 bind-mount** `/sdcard`、`/storage/emulated/0`、`/data/media` 或任何 Android 用户目录。用户照片、聊天记录、网银与个人文件在 Linux 容器内物理不可见、不可达。
3. **安全可控的数据交换通道（显式授权、按需投递）**：
   - **推荐通道 — SAF 单向/双向投递盒 & 本地 SFTP/WebDAV**：用户在 Android 端用系统原生文件选择器（SAF）显式选中要传输的文件，复制到容器内部 `/home/linuser/Inbox/`；或通过本机回环 SFTP/WebDAV（如配合 Android 文件管理器）安全互传，容器全程不触碰宿主存储。
   - **高阶可选 — 单一空文件夹受控映射**：仅当用户主动开启并手选一个专属子目录（禁止选择 `/sdcard` 根目录及 `DCIM`/`Android` 等敏感目录）时，通过支持只读开关与回收站保护的受控用户态 FUSE 桥接暴露进容器。

### 5.3 100% 卸载无痕的双路径闭环证明（红线三闭环）

LinBox 杜绝在 `/system`、`/vendor`、`/product`、`/data/adb`、`/data/local`、`/sdcard` 留下哪怕 1 字节文件，并设置 `android:allowBackup="false"` 与 `dataExtractionRules` 排除镜像目录。无论用户采取哪种方式卸载，均实现彻底无痕：

- **路径 1：应用内“一键无痕卸载”向导（推荐）**
  1. 优雅停止全部运行中容器（`SIGTERM` → `cgroup.freeze` → `cgroup.kill`）并等待进程清零；
  2. 退出私有 Mount NS，验证无残留挂载点、无残留 loop 设备、删除内存态 `/sys/fs/cgroup/linbox`；
  3. 安全擦除 `/data/user/0/<pkg>/files/vault/` 并自检确认零外部残留，随即拉起 Android 系统卸载界面，同时提示用户可选在 KernelSU Manager 中清除该应用的 App Profile 记录。
- **路径 2：用户直接从手机桌面长按卸载（最严苛兜底场景）**
  - **关键机制（无 `EBUSY` 死锁设计）**：因为所有挂载点均位于 `linboxd` 私有 Mount NS 的内存 `tmpfs` 中，**而不是挂载在 `/data/user/0/<pkg>` 路径下**，即便用户在 Linux 运行途中直接从桌面强行卸载 App：
    1. Android `installd` 删除 `/data/user/0/<pkg>` 及内部 `rootfs.img` 目录项时**不会遭遇 `EBUSY`**，应用目录立即彻底清空；
    2. `linboxd` 对 `/data/user/0/<pkg>` 持有的 `inotify` 哨兵立刻捕获卸载事件（`IN_DELETE_SELF` / 定期包名核验双保险），立即执行 `cgroup.kill` 停机并退出守护进程；
    3. 随着 `linboxd` 退出，内核自动销毁私有 Mount NS、通过 `LO_FLAGS_AUTOCLEAR` 释放 loop 句柄并释放已 unlink 文件的底层 F2FS 物理块，删除内存态 `/sys/fs/cgroup/linbox`。
  - **最终系统状态**：磁盘残留 **0 字节**、系统分区改动 **0 处**、Android 全局设置（`settings`/`device_config`）改动 **0 处**、KernelSU 模块残留 **0 个**、后台残留进程 **0 个**。

---

## 6. 后台常驻稳态、网络/VPN 穿透、音频与 OTA 运维体验

### 6.1 免改系统全局设置攻克 Android 13–17 Phantom Process Killer

- **行业通病**：传统方案（如 Termux）因所有 Linux 子进程均孵化在 App UID（`uid_10xxx`）的 Cgroup 内，一旦子进程超过 32 个或退到后台即遭 Android `PhantomProcessList` 发送 `SIGKILL (Signal 9)`；社区通行做法是用 ADB/Root 修改全局 `settings put global settings_enable_monitor_phantom_procs false` 和 `device_config`，但这**篡改了 Android 全局系统配置**，既影响其他不良 App 的系统管控（违背红线二），卸载后也难以保证还原（违背红线三）。
- **LinBox 零污染原生解法**：
  - 经查证 AOSP `PhantomProcessList` 与 `libprocessgroup` 机制，虚幻进程杀手仅扫描 App UID 范围（`>= 10000`）对应的 `/sys/fs/cgroup/uid_<app_uid>/` 切片。
  - `linboxd` 由 KernelSU 拉起后立即双重 `fork` 脱离 App 进程树并迁入独立的内存态根级切片 **`/sys/fs/cgroup/linbox/`**（UID 0 监管，容器用户进程为 UID 60000），**完全不在任何 App UID Cgroup 监控视野内**，无需修改任何一条 `settings` 或 `device_config` 即可永久免疫 Phantom Process Killer！
  - 同时，LinBox Android App 持有合规的 Android **Foreground Service**（常驻状态栏通知展示当前运行实例、CPU/内存占用、暂停/停止快捷按钮）并引导用户将 App 电池策略设为“无限制”（纯标准 Android 用户级设置，卸载自动清除），确保显示/音频宿主端不被 HyperOS、ColorOS、OneUI、RedMagic OS 等 OEM 后台查杀误伤。

### 6.2 适应移动网络切换与 Android VPN 的无缝网络架构

实证表明，Android 13–17 的网络栈由 `netd` 结合策略路由（`fwmark`）与 `/dev/socket/dnsproxyd`（`com.android.resolv` APEX）主导，传统静态 `/etc/resolv.conf` 在切换 Wi-Fi/5G、IPv6-only 464XLAT 移动网络或开启 Clash/WireGuard/V2Ray VPN 时极易断网或 DNS 泄漏。

1. **自动 `AID_INET (3003)` 组注入**：容器内 root、默认桌面用户（UID 60000）以及 `_apt` 等受限系统账号在镜像初始化时自动加入 `GID 3003 (aid_inet)`，根治 `socket(): Permission denied`。
2. **VPN-Aware 本地 DNS 转发器（`linbox-dnsd`）**：
   - 运行在 LinBox Android App 进程内，监听仅本机可达的回环端口（`127.0.0.1:<ephemeral_port>`），内部直接调用 Android 官方 **`DnsResolver` / `ConnectivityManager` API** 发起解析；容器 `/etc/resolv.conf` 指向该本地地址。
   - **天然优势**：无需 root 篡改任何路由表，自动无缝跟随 Wi-Fi ↔ 5G 切换、Android Private DNS（DoT）以及任意 Android VPN 的分流规则！
3. **Android VPN 流量透传（解决 `fwmark` 绕过问题）**：
   - 容器内常规出站连接默认直连原厂网络栈（低延迟高性能）；当检测到用户开启 Android VPN 且需要容器流量走手机 VPN 隧道时，App 内提供一键开启的**本地轻量级透明/SOCKS5/HTTP 代理**（以 Android App UID 发起出站连接，由 `netd` 自动打上对应 VPN 的 `fwmark`），既不破坏 Android `ip rule`，又完美适配全品牌手机上的所有 VPN 软件。
4. **开机自启的零风险实现**：
   - 默认关闭开机自启；用户若主动开启“开机后自动拉起指定实例”，仅通过 Android 标准 `ACTION_BOOT_COMPLETED`（用户解锁手机后触发，FBE 已解密，桌面已完全启动）异步通知 App 调起容器，**绝不触碰 Android 早期启动阶段**，零开机卡死风险。

### 6.3 低延迟全场景音频子系统

- LinBox App 内置原生 **Android AAudio** 音频桥（支持播放与可选麦克风录制权限），在本地回环建立带随机 Session Token 鉴权的 PulseAudio 兼容服务端；
- 容器内配置 `PULSE_SERVER`（同时兼容 PulseAudio 与 `pipewire-pulse` 客户端，默认禁用跨宿主 SHM 规避 `memfd`/SELinux 限制），所有浏览器视频、音乐、会议软件音频无缝接入 Android 音频路由（自动适配扬声器、蓝牙耳机、USB-C DAC 与系统音量键）。

### 6.4 无缝应对 Android OTA 系统更新

- 因本方案**零系统分区修改、零 KernelSU 启动模块、零外部 `.ko`、零 `sepolicy.rule`**，用户在收到手机官方 OTA 更新时，只需按 KernelSU 官方标准的 LKM 流程（下载 OTA → KernelSU Manager 点击“安装到未激活槽位” → 重启）即可无缝升级。
- 即便用户忘记提前保留 Root 导致 OTA 重启后暂时失去 KernelSU 权限，手机仍 100% 正常开机使用，Linux 镜像安然保存在应用私有加密保险库中，待重新补丁 `init_boot.img` 恢复 KernelSU 后点击启动即可满血回归。

---

## 7. 极端故障与三条红线对抗验证矩阵（Red-Team Audit）

| 序号 | 极端折腾 / 灾难场景 | 攻击/故障路径 | LinBox 确定性防护机制 | 宿主机 Android 与用户数据影响 |
| :--- | :--- | :--- | :--- | :--- |
| 1 | Linux 内 root 执行 `rm -rf /* --no-preserve-root` | 企图清空全盘 | 私有 Mount NS + `pivot_root` 下完全无 `/sdcard`、`/data`、`/system`；仅销毁 `rootfs.img` 内部内容 | **零影响**（用户可在 App 内一键还原快照或重建实例） |
| 2 | Linux 内执行 `reboot -f` / `poweroff` / `kexec` | 企图强制重启或破坏内核启动 | 永久剥离 `CAP_SYS_BOOT` + Seccomp-BPF 拦截 `reboot`/`kexec_load` 返回 `-EPERM` | **零影响**（指令被容器内安全拒绝，手机无感知） |
| 3 | Linux 内执行 `mknod /tmp/sda b 8 0` + `dd` 写爆字库 | 企图绕过 `/dev` 白名单破坏 UFS 分区 | 极简白名单 `/dev` 无块设备 + 剥离 `CAP_MKNOD`/`CAP_SYS_RAWIO`/`CAP_SYS_ADMIN` + Seccomp 封死 `mknod` | **零影响**（物理块设备彻底不可创建、不可打开） |
| 4 | Linux 内执行 `insmod evil.ko` 或修改 SELinux | 企图注入内核或破坏系统安全策略 | 剥离 `CAP_SYS_MODULE`/`CAP_MAC_ADMIN` + Seccomp 封死 `init_module`/`finit_module` + 屏蔽 `/sys/fs/selinux` | **零影响** |
| 5 | Linux 内 root 执行 `kill -9 -1` 或 `kill -9 <zygote_pid>` | 企图在无 `PID_NS` 的原厂 GKI 上杀掉 Android 进程 | `SECCOMP_RET_USER_NOTIF` 核验目标 PID 是否在本容器 Cgroup 内；宿主机 PID 一律返回 `-ESRCH`，`-1` 仅作用于本容器 | **零影响**（仅容器内进程退出，Android 纹丝不动） |
| 6 | Linux 内触发 Fork Bomb `:(){ :|:& };:` | 企图耗尽系统 PID 表拖死手机 | `RLIMIT_NPROC` + `pids.max`（可用时）截断进程爆炸；App 一键停机写 `cgroup.freeze=1` + `cgroup.kill=1` 瞬间全灭 | **零卡死**（宿主机可随时一键终止容器） |
| 7 | Linux 内 Chromium/编译任务爆内存 | 企图耗尽 RAM 触发全局 OOM | Cgroup v2 `memory.high` 节流 + `memory.max` 硬上限，先在容器切片内 OOM 清理 | **零影响**（手机来电、桌面、微信流畅如常） |
| 8 | 手机收到 Android 大版本 OTA（如 Android 13→15→16） | 担心内核/KMI 变更导致无限重启（变砖） | 零 `/system` 修改、零外部 `.ko`、零 KernelSU 开机脚本 | **绝对不砖机**（OTA 后镜像数据完好无损） |
| 9 | 容器满载运行时用户直接从桌面卸载 App | 担心留下几十 GB 垃圾或残留挂载/进程 | 挂载点仅在 RAM 私有 Mount NS（无 `EBUSY`）；`installd` 清空私有目录，`inotify` 哨兵触发 `linboxd` `cgroup.kill` 并自退，`AUTOCLEAR` 释放 loop | **100% 卸载无痕**（0 字节残留、0 残留进程/挂载） |
| 10 | 运行中强制长按电源断电/电池耗尽 | 担心镜像文件系统损坏或挂载残留 | RAM 私有命名空间与 Cgroup 重启自动消失；`ext4` 日志模式（无高危 `O_DIRECT`）+ 下次启动自动 `e2fsck -p` 修复 | **零宿主机影响**，容器镜像自动日志恢复 |

---

## 8. 工程落地路线图与关键技术风险缓解

### 8.1 分阶段里程碑
- **Phase 1 — 安全基座与极速终端（MVP）**：
  - 实现 `linboxd`（Rust 静态编译 arm64）：私有 Mount NS、`pivot_root`、极简 `/dev`、CapDrop、Cgroup v2（`freeze`/`kill`/`memory.max`/`cpuset`）、`SECCOMP_RET_USER_NOTIF` PID 边界、`LO_FLAGS_AUTOCLEAR` 稀疏 `ext4` 镜像、`inotify` 无痕自清理。
  - 实现内置 SSH/本地 PTY 终端、Debian 13 / Ubuntu 24.04–26.04 / Arch / Alpine 一键镜像拉取与 `AID_INET (3003)` + `linbox-dnsd` 联网、SAF 备份/还原。
- **Phase 2 — 零拷贝图形桌面与高通 Turnip 满血加速（Beta）**：
  - 集成内置显示引擎（Lorie X11 DRI3+AHB + Wayland `wayland-0` 通道）、输入体系（指针捕获/触控板/外接 DP 显示器）、AAudio 音频桥、`memfd` 版 `libandroid-shmem`。
  - 打通高通 Adreno（含红魔 8S Pro Adreno 740、Adreno 750、Adreno 830）只读驱动覆盖层（Mesa Turnip + Zink），一键预装 XFCE4 / KDE Plasma、Chromium、Firefox、VS Code 开箱即用模板。
- **Phase 3 — 全品牌 Mali/Xclipse GPU 加速与双层自适应（1.0 正式版）**：
  - 落地 Bionic 原生 Vulkan IPC 代理（Venus / Vortek-style 共享内存环）与 VirGL+ANGLE 自动降级引擎，覆盖联发科天玑、Google Tensor、三星 Exynos 等非高通机型。
  - 完善镜像间 `overlayfs` 瞬时快照回滚、Tier 2 全 Namespace / `systemd` 自动升级、性能监控仪表盘与多实例并发编排。

### 8.2 重点技术风险与缓解预案
1. **风险：`SECCOMP_RET_USER_NOTIF` 在极少数 OEM 魔改内核中行为异常或受 SELinux 拦截**
   - *缓解*：启动前执行内置自检探针（测试 `SECCOMP_FILTER_FLAG_NEW_LISTENER` 与 `NOTIF_ID_VALID`），并确认 `u:r:su:s0`/`u:r:ksu:s0` 域对容器目标 Cgroup 的只读权限；若目标内核处于 Tier 2（原生 `PID_NS=y`）则直接免除 PID 裁决；若遇到极特殊拦截，提供静态 Seccomp 严格阻断高危信号 + 强制非 root（UID 60000）沙盒运行模式，绝不静默降级为无保护状态。
2. **风险：不同 OEM 机型 Cgroup v2 挂载路径或控制器委派差异**
   - *缓解*：`linboxd` 启动时解析 `/proc/mounts` 动态定位 `cgroup2` 挂载点（而非硬编码单一路径），按探测结果优雅启用 `cgroup.kill`/`cgroup.freeze`/`memory.max`/`cpuset`，确保跨小米 HyperOS、OPPO ColorOS、vivo OriginOS、红魔 OS、三星 OneUI、Pixel 原生系统一致可用。
3. **风险：Adreno 830（骁龙 8 Elite）及未来新 GPU 架构的 Turnip 早期驱动兼容性波动**
   - *缓解*：通过云端/内置 GPU 兼容清单与一键驱动切换机制，对尚处实验期的最新 Adreno 架构提供“实验版 Turnip A8xx”与“路径 B 原厂 Bionic Vulkan 代理”双开关，保证任何新机到手即稳。

---

## 9. 实证查证依据索引（Empirical Verification Ledger）

本方案所有关键架构判断均经联网查证 2025–2026 年公开技术文档与上游源码依据支撑：

1. **Android 版本与 GKI 基线**：Android 16 稳定版发布于 2025 年 6 月（对应 `android16-6.12`），Android 17 稳定版发布于 2026 年 6 月；Android 13 对应 `android13-5.15`，Android 14 对应 `android14-6.1`，Android 15 对应 `android15-6.6`（AOSP GKI 发布与内核生命周期文档）。
2. **红魔 8S Pro / 骁龙 8 Gen 2 与 AVF/pKVM 限制**：红魔 8S Pro 搭载骁龙 8 Gen 2（Adreno 740）与 Android 13 / GKI 5.15；骁龙 8 Gen 2 在 EL2 运行高通私有 Gunyah Hypervisor（`/dev/gunyah`），不向通用用户态开放 `/dev/kvm`，仅限受保护 Microdroid VM，不支持 Android 15/16/17 的非保护 Linux Terminal VM；跨非 Pixel 品牌（如三星、红魔）的 AVF 非保护 VM 支持仍高度碎片化。
3. **AOSP `gki_defconfig` 实际配置边界**：经核查 AOSP `kernel/common` `arch/arm64/configs/gki_defconfig`，原厂 GKI 默认启用 `CONFIG_NAMESPACES=y`（含 Mount NS）、`CONFIG_CGROUPS=y`（含 Cgroup v2 / `CONFIG_MEMCG` / `CONFIG_CPUSETS`）、`CONFIG_SECCOMP_FILTER=y`（含 Linux 5.0+ `SECCOMP_RET_USER_NOTIF`）、`CONFIG_BLK_DEV_LOOP=y`、`CONFIG_OVERLAY_FS=y`、`CONFIG_EXT4_FS=y` 及 Linux 5.14+ `cgroup.kill`/`cgroup.freeze`；而 `CONFIG_PID_NS`、`CONFIG_IPC_NS`、`CONFIG_UTS_NS`、`CONFIG_NET_NS`、`CONFIG_USER_NS`、`CONFIG_SYSVIPC` 在原厂 GKI 中默认未开启，强行修改将破坏 kABI 导致 `vendor_dlkm` 加载失败与变砖；`lkm4ctr` / `droidspaces-lkm` 等外部 `.ko` 强依赖严格 KMI 匹配。
4. **KernelSU 现代机制**：KernelSU（及 KernelSU-Next）现已采用 **Metamodule 架构**替代内核硬编码 OverlayFS 挂载；提供 **App Profile / Root Profile**（无需在 `/data/adb/modules` 放置模块即可对指定 App 独立配置 UID/GID/Capabilities/SELinux 上下文）；LKM 模式通过修补 `init_boot.img` 保留 100% 原厂 OEM 内核与特性，并支持 OTA “安装到未激活槽位”；内置音量下键 Safe Mode 防模块变砖。
5. **GPU 加速生态（2025–2026）**：高通 Adreno 740（8 Gen 2）/ 750（8 Gen 3）上开源 **Mesa Turnip**（直连 `/dev/kgsl-3d0`）+ **Mesa Zink** 已高度成熟，Adreno 830（8 Elite）`A8xx` 分支正快速迭代；非高通 GPU（ARM Mali/Immortalis、三星 Xclipse 等）因无开源直连节点及 glibc↔Bionic 冲突，业界已验证通过 Bionic 宿主侧 Vulkan IPC 代理（如开源 **Vortek** 与 **Mesa Venus** `r32p0+` 共享内存环）或 **VirGL + Android ANGLE** 实现稳定硬件加速。
6. **显示与共享内存机制**：现代 Android 显示桥接已从 VNC 全面演进为基于 **`AHardwareBuffer` ↔ `DMA-BUF`** 零拷贝的 DRI3 X11（**Termux-X11 / Lorie**）与原生 Wayland 缓冲共享（**Anland** 等）；现代 Android 内核（5.18+）已弃用 `ashmem` 转向 `memfd_create`，在缺少 `CONFIG_SYSVIPC` 的原厂内核上运行 Chromium/Firefox/VS Code 需配合 `tmpfs /dev/shm`、基于 `memfd` 的 `libandroid-shmem` 或原生 Wayland 后端。
7. **Android 存储、网络、UID 与后台保活实证**：
   - **F2FS + FBE + Loop**：`/data` 分区为 F2FS + FBE；直接在 F2FS 上叠加 OverlayFS 存在兼容性问题，稀疏 loop 镜像在 F2FS/FBE 上强开 `O_DIRECT` 存在断电元数据同步风险，而通过 `fstrim` 经 loop 驱动触发 `FALLOC_FL_PUNCH_HOLE` 可有效收缩稀疏镜像。
   - **UID 区间**：AOSP `android_filesystem_config.h` 定义 `AID_SYSTEM=1000`、`AID_INET=3003`、`AID_APP_START=10000~19999`、`AID_ISOLATED_START=90000~99999`、`AID_USER_OFFSET=100000`，`60000~89999` 为零冲突空闲区间。
   - **网络与 VPN**：Android `netd` 通过 `fwmark` 策略路由与 `/dev/socket/dnsproxyd`（`com.android.resolv`）管理连接，且受 `AID_INET (3003)` 组权限约束。
   - **Phantom Process Killer**：AOSP `PhantomProcessList` 监控并限制 App UID Cgroup 下超过 32 个子进程，而脱离 App UID Cgroup 的独立根级切片不受该 App 虚幻进程计数约束，且配合 `lmkd` / `memory.max` 可兼顾保活与宿主机流畅性。
