<div align="center">
  <img src="docs/assets/aegisbox-logo.svg" alt="AegisBox Logo" width="96" height="96" />
  <h1>AegisBox</h1>
  <p><strong>在 KernelSU Root 的 Android 设备上运行原生 Linux 桌面与 OCI 容器，应用内独立沙盒化管理。</strong></p>

  <p>
    <a href="README.md">English</a> · <strong>简体中文</strong>
  </p>

  <p>
    <a href="https://github.com/BeingNoAbility/AegisBox/actions/workflows/ci.yml"><img src="https://github.com/BeingNoAbility/AegisBox/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
    <a href="https://github.com/BeingNoAbility/AegisBox/releases"><img src="https://img.shields.io/github/v/release/BeingNoAbility/AegisBox?sort=semver&label=release&color=2C5B8A" alt="Release" /></a>
    <img src="https://img.shields.io/badge/Android-13%E2%80%9316%2B%20(GKI%205.15%E2%80%936.12%2B)-2C5B8A" alt="Android 13-16+" />
    <img src="https://img.shields.io/badge/16KB%20Page%20Size-Ready-2E7D5B" alt="16KB Ready" />
    <img src="https://img.shields.io/badge/SELinux-Enforcing-2E7D5B" alt="SELinux Enforcing" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-2C5B8A" alt="License: GPLv3" /></a>
    <a href="#赞助支持"><img src="https://img.shields.io/badge/赞助支持-Ko--fi%20%7C%20爱发电-2C5B8A" alt="赞助支持" /></a>
  </p>
</div>

---

## 为什么做 AegisBox？

在 Android 设备上运行 Linux 通常面临取舍：免 Root 的 `proot` 存在系统调用开销与工具链兼容限制，而传统 Root `chroot` 方案往往需要手动维护挂载、刷入 Root 模块或开放大范围存储权限。

**AegisBox** 面向 KernelSU Root 的 Android 设备，以自包含应用的形式提供原生 Linux 发行版、OCI / Docker 容器、内置终端与硬件加速桌面——兼顾接近原生的性能体验与清晰的沙盒化生命周期管理，适合主力机日常使用。

### 设计原则

1. **系统分区洁净** — 作为常规 APK 运行，仅在需要时通过标准 `su` 配合系统原生 `Enforcing` SELinux 启动后台服务；不修改 `/system`、`/vendor`、`/boot`，无需刷入 Root 模块、内核模块或开机脚本。
2. **按需文件交换** — Linux 磁盘镜像、容器卷与缓存均存放在应用私有沙盒内，不申请全盘存储或媒体权限（`MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_*`、`READ_EXTERNAL_STORAGE`）。需要传文件时可通过 Android 系统文件选择器按需导入到 `~/Exchange`，同时保持系统全局设置、`iptables` 与 `/etc/hosts` 原状。
3. **完整生命周期管理** — 所有磁盘镜像与挂载均隔离在私有挂载命名空间中并随停机自动回收。停止或卸载 AegisBox 时会自动终止运行中的宿主机、卸载镜像并清理资源组与沙盒数据；常规覆盖升级 APK 则会保持正在运行的宿主机不断开。

---

## 界面预览

<p align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/assets/screenshots/linux-light.png" width="210" alt="Linux 宿主机（浅色）" /><br /><sub><b>Linux 宿主机 · 浅色</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/linux-dark.png" width="210" alt="Linux 宿主机（深色）" /><br /><sub><b>Linux 宿主机 · 深色</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/containers-light.png" width="210" alt="OCI 容器与 Compose" /><br /><sub><b>容器与 Compose</b></sub></td>
      <td align="center"><img src="docs/assets/screenshots/settings-light.png" width="210" alt="设置" /><br /><sub><b>系统设置</b></sub></td>
    </tr>
  </table>
</p>

---

## 核心功能

- **多发行版一键部署** — 内置官方 HTTPS 下载与 SHA-256 校验，支持 **Ubuntu 24.04.5 LTS**、**Debian 13 Trixie**、**Debian 12 Bookworm**、**Alpine Linux 3.21**、**Arch Linux**，并支持自定义 `.tar.*` 镜像导入、内置密钥认证 **Dropbear SSH**（支持实时端口发布）以及 `.abox` 整机流式备份与恢复。
- **一键还原点与快速回滚** — 调整软件包或系统配置前先创建 OverlayFS 还原点，出错可秒级无损回滚，满意后随时合并提交。
- **原生 OCI / Docker 容器（无需 `dockerd`）** — 支持从 Docker Hub、GHCR 或自定义镜像源直接拉取（亦支持导入 `docker save` / `oci-archive` 离线包），提供持久化 ext4 数据卷、TCP/UDP 端口映射、多服务 **`compose.yaml`** 独立 Pod 编排、健康检查与重启策略，镜像凭证与密钥由 Android Keystore 加密保管。
- **内置终端与硬件加速 Linux 桌面** — 集成多标签原生终端（`termlib`）与 60/120 Hz 零拷贝 X11 桌面，支持 **Openbox**、**XFCE**、**LXQt** 一键桌面预设（或自定义 `~/.xinitrc`）、分辨率/DPI 与触控键鼠自定义、双向桌面剪贴板同步，提供 Adreno Turnip + Zink / 通用 VirGL 3D / CPU 三轨渲染（及外置只读 Linux Vulkan 驱动槽位）、低延迟 AAudio 音频和 USB-C DP Alt Mode 外接显示器输出。
- **统一透明网络引擎** — 为 Linux 宿主机、OCI 容器与 Pod 提供统一的透明 TCP / UDP / IPv6 网络，自动跟随 Android 当前活动网络与 VPN（Clash / V2Ray / WireGuard 等）并兼容 Android 15/16 后台网络策略，内置 App 侧 DNS 转发、`localhost` 服务端口自动镜像，以及面向宿主机共享模式或旧内核的可选回环代理回退。
- **省电与调度控制** — 息屏自动 `cgroup.freeze` 冻结均衡模式 Linux 宿主机、亮屏即时恢复，并提供带崩溃熔断保护的可选开机自启。

---

## 环境要求与快速上手

### 环境要求

- **Android 13 – 16+**（官方原厂 GKI 内核 **5.15 – 6.12+**，全面兼容 4 KB 与 16 KB 内存页设备）。
- **KernelSU**（或其他提供标准 `su` 的 Root 方案，如 KernelSU、KernelSU-Next、SukiSU、APatch、Magisk）。
- **`arm64-v8a`** 设备（主流手机/平板推荐）或 **`x86_64`** 设备/模拟器。

### 三步开始使用

1. 前往 [GitHub Releases](https://github.com/BeingNoAbility/AegisBox/releases) 下载最新 **`AegisBox-v*-github-arm64-v8a.apk`**（或 `universal.apk`）并安装。
2. 打开 **KernelSU 管理器**，为 **AegisBox**（包名 `io.github.beingnoability.aegisbox.github`）授予超级用户权限（保持默认配置即可，无需刷入任何模块）。
3. 打开 **AegisBox**，点击 **连接**，再点击 **创建第一个 Linux 宿主机** 选择喜欢的发行版；或切换到 **容器** 页拉取 OCI 镜像 / 部署 `compose.yaml` 编排栈。

### 安装包渠道与包名说明

AegisBox 启用了 Product Flavor 与 `.debug` 构建后缀，正式版与测试版拥有完全独立的私有数据沙盒，可同机共存安装：

| 构建变体 | 包名 (`applicationId`) | 适用场景 |
| :--- | :--- | :--- |
| **`github` Release** | `io.github.beingnoability.aegisbox.github` | GitHub Releases 官方正式发行版（推荐） |
| **`standard` Release** | `io.github.beingnoability.aegisbox` | 基础分发渠道 |
| **`github` Debug** | `io.github.beingnoability.aegisbox.github.debug` | CI / 开发调试版（可与正式版共存） |
| **`standard` Debug** | `io.github.beingnoability.aegisbox.debug` | 本地调试版（可与正式版共存） |

---

## 技术细节

> 以下内容面向开发者与安全审计者，涵盖内核隔离架构、存储/网络/图形管线与源码编译方法，默认折叠，点击即可展开。
>
> **技术文档：** [架构规范](docs/ARCHITECTURE.md) · [自定义 Rootfs 与运行时兼容指南（EN）](docs/CUSTOM_ROOTFS.md) · [发版手册](docs/RELEASING.md)

<details>
<summary><strong>架构设计与内核安全隔离模型</strong></summary>

AegisBox 在运行时动态探测内核能力，绝不依赖 `Build.VERSION.SDK_INT` 猜测内核特性（原生兼容 GRF 机型，例如 Android 15 搭配 GKI 5.15 内核）。

- **按需特权守护进程（`aegisd`）**：以 16 KB 对齐 Android NDK PIE 形态随 APK 打包在只读 `nativeLibraryDir`（`libaegisd.so`），通过标准 `su` 拉起并立即施加 `PR_SET_DUMPABLE=0` 与 `oom_score_adj=-500`。单线程启动阶段主动 `setns("/proc/1/ns/mnt", CLONE_NEWNS)` 脱离 KernelSU/Zygote 的 `IsolateAppData` 应用隔离挂载命名空间，防止强卸时固定僵尸挂载；所有容器挂载严格限制在独立子级 `unshare(CLONE_NEWNS) + MS_PRIVATE` 命名空间中。
- **SELinux `Enforcing` 零 AVC 反转建连 IPC**：非特权安卓 App（`untrusted_app`）在 `/data/user/0/<pkg>/cache/run/` 下监听文件系统路径 Unix Socket（禁用抽象命名空间）。特权侧（`u:r:ksu:s0` / `u:r:su:s0`）反向连入，经 `SO_PEERCRED` 与 Android Keystore 派生 256-bit 令牌双向鉴权；绝不向 `untrusted_app` 传递特权域持有的 `DMA-BUF`、`memfd` 或 `sync_file` FD。
- **双执行通道与 `/proc` 加固**：
  - **Lane A（默认桌面/终端普通用户 `UID 8000 + inst_id`，即 `8001..=8999`）**：`setsid()`、永久剥离高危 Capabilities（含 `CAP_KILL`、`CAP_SYS_PTRACE`、`CAP_SYS_ADMIN`、`CAP_DAC_OVERRIDE`）、`PR_SET_NO_NEW_PRIVS`、纯静态 Seccomp-BPF（零 `USER_NOTIF` 性能开销）。UID 严格落在 AOSP 未分配段 `8000..=9996`（`< AID_APP_START 10_000`），天然通过全部 4 条 Android 15+ `netd` eBPF 防火墙链（`is_system_uid(uid)`），同时避免与 Android `AID_SYSTEM (1000)` 冲突。
  - **Lane B（经非 SUID `aegis-sudo` 代理按需派生 `UID 0`）**：`setsid()`、`close_range(3, ~0U, 0)`、剥离宿主危及能力、`PR_SET_NO_NEW_PRIVS`，挂载独立超级块 `procfs`（`hidepid=2,gid=65533,nosuid,nodev,noexec`，显式非零 `gid` 防止 `GID 0` 静默绕过）。
  - **动态三级隔离降级**：
    - **L3（GKI 6.12+，Landlock ABI ≥ 6）**：由 `aegis-anchor` 动态施加 `readdir("/") \ {"proc", "sys"}` 读写规则（`/proc` 与 `/sys` 严格 0 写权封死 `/proc/*/mem`）+ `LANDLOCK_SCOPE_SIGNAL` + `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`。
    - **L2（GKI 6.1–6.6，Landlock ABI 1–5）**：动态 Landlock 文件系统规则 + 四分支 `SECCOMP_RET_USER_NOTIF` 跨宿主信号/调度拦截。
    - **L1（GKI 5.15 / 未开启 Landlock 的 GKI）**：只读原生 `procfs`（`ro,hidepid=2,gid=65533`）+ 核心宿主 `UID 0` PID 静态绑定遮罩 + 四分支 `SECCOMP_RET_USER_NOTIF`。
- **OCI 合成高 UserId UID 分段**：每个 OCI 容器独占 100 个连续 UID（`200_008_000..=1_999_908_099`，即 `(2000 + slot) * 100_000 + 8000`，`appId` 落在未分配段 `8000..=8099 < 10_000`），在彻底隔离容器间权限的同时，天然豁免全部 4 条 Android 15+ `netd` eBPF 防火墙链（`is_system_uid(uid)`），无需修改宿主任何 BPF 或 `iptables`。
- **混合 Cgroup v1/v2 与双条件卸载哨兵**：使用 cgroup v2（`/sys/fs/cgroup/aegis/inst_<id>/`）实现原子 `cgroup.freeze` / `cgroup.kill` 及 Phantom Process Killer 免疫，并动态探测 v2/v1 `cpuset`（兼容 `noprefix`）、`cpu` 与三级内存兜底。卸载哨兵采用双条件 AND 判据（应用数据目录失效 **且** 确认包已卸载），叠加 Bionic `__system_property_wait("sys.shutdown.requested")` 关机监听。

完整架构规格详见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

</details>

<details>
<summary><strong>存储、网络与图形渲染管线</strong></summary>

- **弹性稀疏 `ext4` 存储与防爆盘哨兵**：全部宿主机（2–256 GB）、OCI 根文件系统（1–64 GB）与数据卷（1–128 GB）镜像统一以 `ext4 -b 4096 -i 32768` 格式化（天然跨 4 KB / 16 KB 内存页设备迁移，Linux 宿主 `-m 1` / OCI `-m 0`，`noinit_itable` 零元数据预占），以 `LO_FLAGS_AUTOCLEAR` 与缓冲 I/O（`data=ordered,barrier=1`，稀疏 `fscrypt` 镜像严禁 `O_DIRECT`）挂载。支持离线无损只增扩容（`e2fsck -p` + 同 inode `ftruncate64` + `resize2fs`）、优雅停机自动 `FITRIM` 打洞回收（以真实物理 `st_blocks` 计费）以及零空转唤醒的运行时 `/data` 防爆盘哨兵（`max(8 GB, 10%)` 预留红线、`reserve + 2 GB` 自动回收、低于红线毫秒级 `cgroup.freeze` 冻结）。
- **零策略补丁 SELinux Loop 桥接**：`aegisd` 在 `LOOP_SET_FD` 前将镜像文件标为 `u:object_r:media_rw_data_file:s0`（同时满足 `kernel` loop 线程写权限与 `installd` 卸载删除权限的最小交集），父目录保持 `0700` App-UID `app_data_file` MCS，正常卸载后自动恢复 MCS 标签，全程零 AVC 拒绝。
- **还原点与 `.abox` 备份**：单层 OverlayFS（只读 `rootfs.img` + 读写 `delta.img`）实现秒级回滚与冷合并；`.abox` 采用 `tar.zst` + `AGSP` 稀疏块映射 + SHA-256 校验，经安卓 SAF 流式读写，零临时副本膨胀。
- **统一透明网络引擎**：
  - **默认透明模式（Linux 宿主机、OCI 容器与 Opt-In Pod）**：运行在独立 `CLONE_NEWNET` 网络命名空间内，基于 AnyIP-`lo`（`10.88.0.2` 与由 `AegisNetworkMonitor` 动态门控的 `fd88:ae61::2` IPv6）与单表 `mangle PREROUTING TPROXY`（运行时动态探测 `has_netns_tproxy` / `has_netns_tproxy_v6`）。被接管的 TCP 与 UDP 流量由 `aegisd` 原生 `epoll` 中继转发，并通过持久化 `0600` 反向 `AF_UNIX` **App 侧 Socket FD 签发代理**（`net_relay.sock`，`SO_PEERCRED == 0` + 256-bit Keystore 令牌，内置 SSRF 防护并通过 `SCM_RIGHTS` 返回绑定到 `ConnectivityManager.activeNetwork` 的 App-UID Socket FD）直连外网，原生跟随 Android 活动网络与 `VpnService`，无需用户态 TCP 协议栈或 `/dev/tun` 虚拟网卡。
  - **DNS、本地端口镜像与实时发布**：`aegisd` 监听 `127.0.53.1:53`（避开 Clash/AdGuard 占用的 `127.0.0.1:53`），将查询转发至 Android 非特权 `DnsResolver`（Pod 内同时支持 Compose 服务名解析）。`Transparent` 模式 Linux 宿主机自动镜像容器内 `localhost` 监听端口，并支持运行时 `UpdatePublishedPorts` 实时端口发布（如 Dropbear SSH 及可选局域网监听），同时支持可选 `oci-ctl.sock`（静态 `aegis-oci` 命令行控制端）。
  - **按需回环代理回退**：带鉴权与 SSRF 防护的 App 侧 HTTP/HTTPS 本地代理（256 并发上限）默认休眠，仅在显式选择 `HostShared` 共享网络宿主机或内核不支持 `TPROXY` 时启用。
- **零拷贝图形显示与 GPU 加速**：
  - **显示服务**：独立无头 16 KB PIE `Xlorie`（`libaegis_xlorie.so`，隔离运行于 `helpers_<id>` 域，支持 DRI3 + Present + `XShmAttachFd` + 动态 60/120 Hz 刷新率）。
  - **呈现器**：独立特权进程 `aegis-presenter`（`libaegis_presenter.so`，C++20 PIE，`PR_SET_DUMPABLE=0`）接收 App 预分配的三缓冲 `AHardwareBuffer` 交换链，在特权域内完成 Vulkan 渲染与 `vkWaitForFences` 同步，仅回传 8 字节 `FrameReady` 通知，App 侧以 `acquireFenceFd = -1` 上屏，彻底消除跨域 FD SELinux AVC。
  - **三轨 GPU 与 SysV SHM 垫片**：Track 1（Adreno Turnip KGSL + Zink + Vulkan Compute，按需白名单放行 `/dev/kgsl-3d0` 与 `/dev/dma_heap/*`）、Track 2（跨品牌上游 `virglrenderer` `libaegis_virgl.so`）、Track 3（软件兜底）及只读外置驱动覆盖槽位；自带零 `libc`（`DT_NEEDED: none`，纯原始系统调用）`libaegis_sysvshm.so` 预加载垫片，兼容 stock `CONFIG_SYSVIPC=n` 内核。

</details>

<details>
<summary><strong>从源码构建与质量验证</strong></summary>

### 工具链要求

- **JDK 21**（`JAVA_HOME`）
- **Android SDK**（`compileSdk 37.1` / `targetSdk 35` / `minSdk 33`）、**CMake 3.31.6**、**Android NDK r28c (`28.2.13676358`)**（`ANDROID_NDK_HOME`）
- **Rust 工具链**（安装安卓目标）：
  ```bash
  rustup target add aarch64-linux-android x86_64-linux-android
  ```
- **Meson**、**Ninja**、**Python 3** 与 **`patch`**（用于交叉编译锁定提交的上游 `libepoxy`、`virglrenderer` 与无头 `Xlorie`）

### 编译命令

**Linux / macOS（GitHub Actions CI 同源脚本）：**
```bash
# 1. 交叉编译全部 16 KB 对齐的 Rust、C/C++20、virglrenderer 与 Xlorie 二进制
./scripts/ci/build_runtime.sh

# 2. 构建 APK（可选 githubDebug / standardDebug / githubRelease / standardRelease）
cd android && ./gradlew :app:assembleGithubDebug

# 3. 校验 16 KB ELF 对齐、零 libc 垫片、单元测试及红线/行数门禁
cd .. && ./scripts/ci/verify_16kb_elf.sh android/app/build/outputs/apk/github/debug/app-github-debug.apk
./scripts/ci/check_gate.sh --with-merged-manifests
```

**Windows（PowerShell）：**
```powershell
# 一键全量构建 + 16 KB ELF 校验 + Rust/Android 单元测试 + Lint + 红线与单文件行数门禁
.\scripts\check_gate.ps1

# 指定渠道与构建类型打包
.\scripts\build_m1.ps1 -Flavor github -BuildType release -Verify16KB
```

### 正式发版签名

Release 构建通过环境变量按需读取签名配置（`ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`），支持按 ABI 拆分产物（`-PaegisSplitApks=true`）及版本号参数覆盖（`-PaegisVersionName=1.0.0 -PaegisVersionCode=10000`）。完整维护者发版流程请参阅 [docs/RELEASING.md](docs/RELEASING.md)。

</details>

<details>
<summary><strong>目录结构与第三方开源致谢</strong></summary>

### 仓库目录

```text
.
├── android/                  # Jetpack Compose + Material 3 安卓应用与 JNI / C++20 原生层
│   └── app/src/main/
│       ├── cpp/              # aegis_presenter (Vulkan AHB+X11)、零 libc SysV SHM、JNI 桥接、Xlorie 入口
│       ├── kotlin/           # io.github.beingnoability.aegisbox（core、ui、theme）
│       └── res/              # 中英双语资源、L3+ 自适应/单色主题/状态栏矢量图标
├── runtime/                  # 16 KB 对齐 Rust 工作区
│   ├── aegis-proto/          # 跨语言 JSON-RPC 协议、PTY 帧协议与黄金契约测试
│   ├── aegisd/               # 按需特权守护进程（cgroup、命名空间、Landlock/Seccomp、TPROXY/epoll 透明网络）
│   ├── aegis-init/           # 静态 16 KB Bionic 容器初始化/进程回收器
│   ├── aegis-sudo/           # 静态 16 KB Bionic 非 SUID Lane A -> Lane B SCM_RIGHTS 代理
│   ├── aegis-oci/            # 静态 16 KB Bionic 容器内 OCI 控制命令行工具
│   └── aegis-redteam/        # AVD 自动化破坏性安全与隔离测试套件（绝不打包进 APK）
├── scripts/                  # 可复现 Windows（PowerShell）与 Linux CI（Bash）构建校验脚本
├── tests/                    # AVD 端到端红队编排脚本
├── docs/                     # 架构规范、黄金 RPC 契约、品牌视觉资产与发版文档
└── .github/workflows/        # GitHub Actions CI 与自动化 Release 流水线
```

### 核心上游组件与开源致谢

- **[Termux:X11 (`Xlorie`)](https://github.com/termux/termux-x11)** — GPLv3，基于锁定提交独立编译为无头进程隔离可执行文件（`libaegis_xlorie.so`），仅通过 Socket/缓冲区交互。
- **[virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer)** 与 **[libepoxy](https://github.com/anholt/libepoxy)** — MIT，基于锁定提交独立编译为可执行文件（`libaegis_virgl.so`）。
- **[ConnectBot `termlib`](https://github.com/connectbot/termlib)** — Apache-2.0，内置原生终端模拟器。
- **[SnakeYAML Engine](https://bitbucket.org/snakeyaml/snakeyaml-engine)** — Apache-2.0，用于 `compose.yaml` 的无反射安全 YAML 1.2 解析器。

</details>

---

## 赞助支持

AegisBox 是基于 GPLv3 的开源自由软件。如果它对你有帮助，欢迎随心赞助支持：

- **爱发电（Afdian）**：[afdian.com/a/BeingNoAbility](https://afdian.com/a/BeingNoAbility)
- **Ko-fi**：[ko-fi.com/beingnoability](https://ko-fi.com/beingnoability)

---

## 开源协议

AegisBox 基于 **GNU General Public License v3.0（GPLv3）** 开源发布，完整条款请参阅 [LICENSE](LICENSE)。
