<div align="center">
  <img src="docs/assets/aegisbox-logo.svg" alt="AegisBox Logo" width="96" height="96" />
  <h1>AegisBox</h1>
  <p><strong>在 KernelSU Root 的安卓手机上运行原生 Linux 桌面与 OCI 容器——彻底隔离、零内核侵入、卸载无痕。</strong></p>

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

市面上在手机上跑 Linux 的方案通常各有痛点：免 Root 的 `proot` 性能损耗大且经常破坏 Linux 工具链；传统的 Root `chroot` 工具则往往要刷侵入式模块、关闭或修改 SELinux、索要手机全盘存储权限，卸载后还常残留挂载点、僵尸进程或垃圾目录。

**AegisBox** 面向已通过 KernelSU 获取 Root 的主力手机，提供接近原生的 Linux 发行版与 Docker/OCI 容器体验、内置终端与硬件加速图形桌面，同时把“不折腾手机、不碰个人数据”当作不可逾越的底线。

### 三条绝不妥协的安全承诺

1. **彻底隔离，绝不砖机**
   - 零修改 `/system`、`/vendor`、`/boot` 分区。
   - 零 `/data/adb/modules` 模块文件、零开机自启 Root 脚本、零第三方内核模块（`.ko`）、零 `sepolicy.rule` 补丁。
   - 安卓全局 SELinux 始终保持 **`Enforcing`**，仅在点击连接时按需通过标准 `su` 启动后台服务。
2. **绝不触碰用户个人数据**
   - 应用声明**零**存储/媒体读取权限（不申请 `MANAGE_EXTERNAL_STORAGE`、`READ_MEDIA_*`、`READ_EXTERNAL_STORAGE`）。
   - 默认绝不把 `/sdcard` 或手机相册挂载进 Linux 容器；需要互传单个文件时，通过安卓系统文件选择器按需单向拷贝到容器内 `~/Exchange`。
   - 绝不篡改手机全局系统设置、`iptables` 或 `/etc/hosts`。
3. **100% 无痕卸载——哪怕正在运行中强行卸载**
   - 所有磁盘镜像、容器卷与缓存全部严格存放在 AegisBox 自身的私有应用沙盒内。
   - 所有 Linux 挂载仅存在于后台服务的私有内存挂载命名空间中，循环块设备自动回收。
   - 即使在 Linux 正在运行时直接卸载 App，后台也会在数秒内自动终止所有容器进程、卸载全部镜像并清空资源组，不留任何残留；而常规覆盖升级 APK 则不会中断正在运行的 Linux 宿主机。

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

- **多发行版一键部署** — 内置官方 HTTPS 下载与 SHA-256 校验，支持 **Ubuntu 24.04.5 LTS**、**Debian 13 Trixie**、**Debian 12 Bookworm**、**Alpine Linux 3.21**、**Arch Linux**，同时支持导入自定义 `.tar.*` 镜像包以及 `.abox` 整机流式备份与恢复。
- **一键还原点与 1 秒回滚** — 折腾环境前先建一个 OverlayFS 还原点，改坏了 1 秒无损回滚，满意后随时合并提交。
- **原生 OCI / Docker 容器引擎（无需 `dockerd`）** — 直接从 Docker Hub、GHCR 或自定义镜像源拉取镜像（亦支持导入 `docker save` / `oci-archive` 离线包），支持持久化 ext4 数据卷、TCP/UDP 端口映射、多服务 **`compose.yaml`** Pod 编排、健康检查与崩溃退避重启，凭证与密钥由安卓 Keystore 加密托管。
- **内置终端与硬件加速 Linux 桌面** — 集成多标签原生终端（`termlib`）与 60/120 Hz 零拷贝 X11 图形桌面（高通 Adreno Turnip + Zink、通用 VirGL 3D 加速、CPU 兜底三轨可选），支持独立只读外置 Linux Vulkan 驱动槽位、低延迟 AAudio 音频以及 USB-C DP Alt Mode 外接显示器输出。
- **原生兼容手机 VPN 与安卓 15/16 后台网络** — 内置 App 侧 DNS 转发桥与自动鉴权本地回环代理（无缝兼容 Clash/V2Ray/WireGuard 等 VPN 及安卓 15+ 后台网络限制），OCI 容器内置独立透明 TCP/UDP 联网栈。
- **省电可控** — 息屏自动 `cgroup.freeze` 冻结均衡模式 Linux 宿主机，亮屏秒恢复；可选带崩溃保护熔断的开机自启。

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
  - **Lane A（默认桌面/终端普通用户 `UID 60000 + inst_id`）**：`setsid()`、永久剥离高危 Capabilities（含 `CAP_KILL`、`CAP_SYS_PTRACE`、`CAP_SYS_ADMIN`、`CAP_DAC_OVERRIDE`）、`PR_SET_NO_NEW_PRIVS`、纯静态 Seccomp-BPF（零 `USER_NOTIF` 性能开销），彻底规避 Android `AID_SYSTEM (1000)` 冲突。
  - **Lane B（经非 SUID `aegis-sudo` 代理按需派生 `UID 0`）**：`setsid()`、`close_range(3, ~0U, 0)`、剥离宿主危及能力、`PR_SET_NO_NEW_PRIVS`，挂载独立超级块 `procfs`（`hidepid=2,gid=65533,nosuid,nodev,noexec`，显式非零 `gid` 防止 `GID 0` 静默绕过）。
  - **动态三级隔离降级**：
    - **L3（GKI 6.12+，Landlock ABI ≥ 6）**：由 `aegis-anchor` 动态施加 `readdir("/") \ {"proc", "sys"}` 读写规则（`/proc` 与 `/sys` 严格 0 写权封死 `/proc/*/mem`）+ `LANDLOCK_SCOPE_SIGNAL` + `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`。
    - **L2（GKI 6.1–6.6，Landlock ABI 1–5）**：动态 Landlock 文件系统规则 + 四分支 `SECCOMP_RET_USER_NOTIF` 跨宿主信号/调度拦截。
    - **L1（GKI 5.15 / 未开启 Landlock 的 GKI）**：只读原生 `procfs`（`ro,hidepid=2,gid=65533`）+ 核心宿主 `UID 0` PID 静态绑定遮罩 + 四分支 `SECCOMP_RET_USER_NOTIF`。
- **OCI 合成高 UserId UID 分段**：每个 OCI 容器独占 100 个连续 UID（`200_008_000..=1_999_908_099`，即 `(2000 + slot) * 100_000 + 8000`，`appId` 落在未分配系统保留段 `8000..=8099 < 10_000`），在彻底隔离容器间权限的同时，天然豁免 Android 15+ `netd` eBPF `BACKGROUND_MATCH` 丢包，无需修改宿主任何 eBPF 或 `iptables`。
- **混合 Cgroup v1/v2 与双条件卸载哨兵**：使用 cgroup v2（`/sys/fs/cgroup/aegis/inst_<id>/`）实现原子 `cgroup.freeze` / `cgroup.kill` 及 Phantom Process Killer 免疫，并动态探测 v2/v1 `cpuset`（兼容 `noprefix`）、`cpu` 与三级内存兜底。卸载哨兵采用双条件 AND 判据（应用数据目录失效 **且** 确认包已卸载），叠加 Bionic `__system_property_wait("sys.shutdown.requested")` 关机监听。

完整架构规格详见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

</details>

<details>
<summary><strong>存储、网络与图形渲染管线</strong></summary>

- **弹性稀疏 `ext4` 存储与防爆盘哨兵**：全部宿主机（2–256 GB）、OCI 根文件系统（1–64 GB）与数据卷（1–128 GB）镜像统一以 `ext4 -b 4096 -i 32768` 格式化（天然跨 4 KB / 16 KB 内存页设备迁移，Linux 宿主 `-m 1` / OCI `-m 0`，`noinit_itable` 零元数据预占），以 `LO_FLAGS_AUTOCLEAR` 与缓冲 I/O（`data=ordered,barrier=1`，稀疏 `fscrypt` 镜像严禁 `O_DIRECT`）挂载。支持离线无损只增扩容（`e2fsck -p` + 同 inode `ftruncate64` + `resize2fs`）、优雅停机自动 `FITRIM` 打洞回收（以真实物理 `st_blocks` 计费）以及零空转唤醒的运行时 `/data` 防爆盘哨兵（`max(8 GB, 10%)` 预留红线、`reserve + 2 GB` 自动回收、低于红线毫秒级 `cgroup.freeze` 冻结）。
- **零策略补丁 SELinux Loop 桥接**：`aegisd` 在 `LOOP_SET_FD` 前将镜像文件标为 `u:object_r:media_rw_data_file:s0`（同时满足 `kernel` loop 线程写权限与 `installd` 卸载删除权限的最小交集），父目录保持 `0700` App-UID `app_data_file` MCS，正常卸载后自动恢复 MCS 标签，全程零 AVC 拒绝。
- **还原点与 `.abox` 备份**：单层 OverlayFS（只读 `rootfs.img` + 读写 `delta.img`）实现秒级回滚与冷合并；`.abox` 采用 `tar.zst` + `AGSP` 稀疏块映射 + SHA-256 校验，经安卓 SAF 流式读写，零临时副本膨胀。
- **网络架构**：
  - `aegisd` 监听 `127.0.53.1:53`（避开 Clash/AdGuard 占用的 `127.0.0.1:53`），将 DNS 转发至安卓非特权 `DnsResolver`。
  - 带随机令牌鉴权与 SSRF 防护的 App 侧本地代理（`127.0.0.1:<随机端口>`）让容器流量原生穿过安卓 `VpnService`。
  - OCI 容器运行在私有网络命名空间中（`aegis0` TUN + 有界纯 Rust `smoltcp` TCP/UDP 协议栈经 `0700` 反向 `AF_UNIX` 转发至 App），支持显式 Opt-In Pod 共享网络、Compose 内部服务解析与可选静态 `aegis-oci` 控制端。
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
│   ├── aegisd/               # 按需特权守护进程（cgroup、命名空间、Landlock/Seccomp、smoltcp TUN）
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
- **[`smoltcp`](https://github.com/smoltcp-rs/smoltcp)** — 0BSD，用于隔离 OCI TUN 联网的纯 Rust 用户态 TCP/IP 协议栈。

</details>

---

## 赞助支持

AegisBox 是一款完全免费、无广告、无遥测、无付费墙的独立开源项目。如果它能帮到你，欢迎随心请作者喝杯咖啡：

- **爱发电（Afdian）**：[afdian.com/a/BeingNoAbility](https://afdian.com/a/BeingNoAbility)
- **Ko-fi**：[ko-fi.com/beingnoability](https://ko-fi.com/beingnoability)

---

## 开源协议

AegisBox 基于 **GNU General Public License v3.0（GPLv3）** 开源发布，完整条款请参阅 [LICENSE](LICENSE)。
