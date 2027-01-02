# AegisBox 远期规划与待调研备忘（`docs/TODO.md`）

> **用途**：集中沉淀「**确实有长期产品价值，但受限于当前内核/生态条件或架构优先级，暂不适合立即落地、需后续前置调研或等待上游成熟**」的方向，避免遗忘，也避免重复踩坑。  
> **红线前提**：本清单所有候选方向在真正立项前，必须先通过三道不可妥协红线审校（① 零内核侵袭 / 绝不砖机 / 全局 SELinux `Enforcing` 零 AVC；② 绝不碰用户数据 / 不干扰手机日常使用；③ 100% 无痕卸载）。

---

## 一、下一代大架构演进（v2.0+ 预留 / 需前置实证）

### 1. Wayland 原生合成器与真正小数倍 HiDPI（`wp_fractional_scale_v1`）
- **痛点与价值**：当前 X11（`Xlorie`）在手机高 PPI 屏幕（如 `2480×1116` @ 120Hz）上采用「降逻辑分辨率 + HWC 硬件拉伸」实现 10ms 热切换与全软件等比缩放，但在 `150%–200%` 档文字边缘有可见双线性软化。
- **暂缓原因（委员会 3/3 共识）**：
  - X11 协议不支持逐窗口独立缩放与环境变量热重载；手机黄金档是 `125%–150%` 小数倍，但 GTK3 `GDK_SCALE` 仅支持整数，且 `/Gdk/WindowScalingFactor=2` + `Xft.dpi=192` 易触发 4× 双重放大；
  - 4 大发行版存在 Qt5（Ubuntu 24.04 LXQt）与 Qt6（Debian 13 / Alpine / Arch LXQt）分裂，且 Openbox 完全无视 GTK/Qt 缩放变量；
  - 进程启动级环境变量导致切缩放需重启整个桌面，且插入外接 1080p/4K 显示器时会永久卡在 2×。
- **当前缓解**：已允许 `100%` 原生分辨率下持久保留用户在 Linux 内自定义的 `Xft.dpi` / `~/.Xresources` / `xfconf` 设置，并通过 Vulkan 零冗余拷贝直写 staging 降低 25% 内存总线负载。
- **启动条件**：规划 **v2.0+ Wayland 合成器**时同步引入 `wp_fractional_scale_v1` + `wp_viewporter` + XWayland 逐窗口独立缩放，一举兼顾小数倍锐利渲染、10ms 热切与外接显示器无缝切换。

### 2. 帧级视频硬解代理（Frame-Level Video Decode Proxy）
- **痛点与价值**：在 Linux 桌面内播放高码率 1080p/4K 视频或使用浏览器视频会议时，借助手机硬件解码器降低 CPU 占用与发热。
- **暂缓原因**：前期实证确认 `AMediaCodec ↔ VA-API (libva)` 存在六重结构性错配（解析后切片 vs 完整比特流、容器内无 `/dev/dri/renderD128`、缺少 `DRM_PRIME_2` DMA-BUF、glibc/musl `libva` ABI 漂移、SELinux `tclass=fd` 与 `media.codec` 攻击面、UBWC 解砖带宽悬崖）。
- **后续调研方向**：仅探索**高层帧级/比特流级代理**（如 FFmpeg / GStreamer / Chromium 侧解码插件经私有协议对接宿主机 `AMediaCodec`），**永久排除**底层切片级 `libva` 桥接。

### 3. 跨品牌原生 Vulkan 加速（`virglrenderer --venus` 演进）
- **痛点与价值**：让非高通 Adreno 机型（Mali / Immortalis / PowerVR / Xclipse）在容器内也能获得原生 Vulkan 图形与计算加速，而不仅限于 VirGL OpenGL/GLES。
- **暂缓原因**：当前 GKI 5.15–6.6 普遍缺少 `/dev/udmabuf`，上游 `vn_renderer_vtest.c` 存在 `has_dma_buf_import=false` 限制，且 `VK_MESA_venus_protocol` 尚未跨版本 ABI 稳定。
- **启动条件**：持续跟踪上游 Mesa Venus + `virglrenderer` 协议稳定化与 GKI 6.12+ 机型覆盖率；待跨版本 ABI 与 AHB 零拷贝路径成熟后再评估转正（当前仅保留 `--venus` 实验开关）。

### 4. Adreno 端到端零拷贝 DMA-BUF 呈现优化
- **痛点与价值**：在红魔 8S Pro（Adreno 740）等高通机型上，当前受限于原厂闭源 `vulkan.adreno.so` 暴露 `AHB` 但 `dmabuf=0`，`Xlorie` 仍需走 `memfd` 兼容通道并经 CPU 做一次 BGRA→RGBA 转换。
- **后续调研方向**：评估 `aegis-presenter` 动态加载/隔离使用 Turnip Vulkan（同时支持 `VK_EXT_external_memory_dma_buf` 与 `VK_ANDROID_external_memory_android_hardware_buffer`）完成纯 GPU `DMA-BUF → App AHB` Blit，彻底省去 CPU 像素转换并压低 120Hz `100%` 原生分辨率功耗。

### 5. Android Virtualization Framework（`AvfBackend` / pKVM 后端）
- **痛点与价值**：为未来支持原生非受保护 pKVM / AVF 的 Android 15/16+ 新机型提供免 Root、硬件级虚拟化的可选后端（`RuntimeBackend` Tier 3）。
- **暂缓原因**：当前大量零售高通/OEM 机型（含红魔 8S Pro / SM8550）由 EL2 Gunyah 封锁 non-pVM，`/dev/kvm` 不可用，无法作为通用主引擎。
- **启动条件**：待主流零售安卓机型普遍开放 AVF Linux VM 能力后，复用现有 Vault 与 UI 抽象层增量接入。

### 6. 多架构指令转译支持（`Box64` / `FEX`）
- **痛点与价值**：在 ARM64 Linux 主机内运行 x86_64 Linux 二进制程序（闭源 CLI 工具、老旧开发软件等）。
- **现状与需调研点**：已实证 GKI 5.15+ 默认启用 `CONFIG_BINFMT_MISC=y`；需重点调研在 **16 KB 页大小内核（Android 15/16+）**、`PR_SET_NO_NEW_PRIVS`、Landlock 及现行静态 Seccomp 规则下 `Box64` / `FEX` 的稳定性与零侵袭打包方式（优先以容器内用户态安装指引形式支持，不膨胀 APK）。

---

## 二、中短期高价值增强与上游跟踪（M5b / v1.4.x+ 候选）

### 7. `M5b` 可选私有 Router NetNS（`veth + br0` 多容器自定义子网）与 `RO+RO` 镜像持有
- **背景**：当前 M5a 的统一透明网络引擎（`AnyIP-lo + TPROXY + App FD Broker`）与 Opt-In Pod（共享 `pod_net_fd`）已能覆盖绝大多数多服务编排场景；若未来用户有「同一子网下多独立 IP 容器互访 / 自定义服务发现」的进阶需求，可在**纯私有子 NetNS 内**通过 `veth + br0` 实现（严禁触碰宿主机网络栈与 `iptables`）。

### 8. 内置终端上游 `termlib` 升级跟踪（窄屏重排与选区手柄）
- **背景**：`v1.3.0` 增量黑盒测试记录了两项上游 `org.connectbot:termlib:0.5.1` 限制：
  1. 极窄屏大字号下软键盘收起/底部面板弹起时 `libvterm` 折行重排偶发字符错位（`D2-T1-03`）；
  2. 选区水滴拖动手柄尺寸偏大且内置浮动 `Copy`/`⋮` FAB 无法通过 API 关闭（`D2-T1-04`）。
- **触发条件**：关注 `org.connectbot:termlib` 后续版本更新，若上游修复 `libvterm` reflow 或暴露选区手柄/菜单定制参数即跟进升级。

### 9. 细节体验打磨与上游跟踪 Backlog
- **更多安全 USB 外设白名单调研**：在严格维持 3 层 sysfs / 驱动白名单 / 多配置描述符审计与三道红线的前提下，视用户真实硬件需求评估其他用户态安全外设类型（如特定调试探针、音频/MIDI/智能卡接口等）。
- **上游 Mesa `virgl_vtest` 多线程无锁 `sock_fd` 竞态跟踪（Track 2 VirGL 下 Ubuntu 24.04 Qt5 `Falkon` / `QtWebEngine`）**：
  - **已实证根因**：已通过实机 `VTEST_SOCKET_NAME` 协议抓包、`ulimit -n`（`32768`）排除与 Mesa `25.2.8` / `main` 源码核查确认——宿主机 `libaegis_virgl.so` 协议包完全合法且零崩溃；根因位于客体上游 Mesa `src/gallium/winsys/virgl/vtest/virgl_vtest_socket.c`（全文件无互斥锁保护 `vws->sock_fd`，`virgl_vtest_winsys.c` 仅锁 `cache`）。`Qt5WebEngine`（`Falkon`）在单进程内让 Qt5 GUI 线程与内置 Chromium GPU 线程并发共用同一 `QOpenGLContext` / `vws->sock_fd`，导致 `read()` 与 `recvmsg(SCM_RIGHTS)` 互相交错丢弃 FD（`No headers available / failed to get fd` → 随机 `SIGSEGV` / `SIGBUS` / `ECONNRESET 104`），且上游无序列化开关（`mesa_glthread` 在 `virpipe` 上亦已硬编码关闭）。
  - **当前覆盖与缓解**：高通 Adreno 机型默认走官方 Turnip（`zink` 线程安全，不经 `virgl_vtest`），`Falkon` 以 `60 FPS` 100% 正常运行；非 Adreno 机型 Track 2 VirGL 下独立多进程浏览器 Chromium 136/156/159（GPU 线程位于独立单线程 `--type=gpu-process`）以 `91–95 FPS` 100% 正常运行，Firefox 亦正常；若非 Adreno 机型确需在 VirGL 下运行 `Qt5WebEngine` 应用，可附加 `QTWEBENGINE_CHROMIUM_FLAGS="--disable-gpu"`。持续跟踪上游 Mesa 为 `virgl_vtest_winsys` 补齐 `sock_fd` 互斥锁（拒绝高风险 `LD_PRELOAD` 拦截 hack）。

---

## 三、已明确否决的反模式（永久不纳入实施）

为防止后续重复调研或违背产品红线，以下经 3 位架构师委员会全票否决的方案永久排除：

| 方案 | 否决核心原因 | 安全替代方案 |
| :--- | :--- | :--- |
| **USB 大容量存储（Mass Storage）块设备直通** | AOSP `vold` `BLKRRPART` 自动挂载竞态与 `O_EXCL` 死锁；与机身内置 UFS 共享 `major 8`；热拔出易导致 `D` 态不可中断挂死；ring-0 宿主机内核文件系统解析攻击面。 | `~/Exchange` SAF 交换目录 + 容器内制作普通 `.img` 镜像文件 + EtchDroid 刷写。 |
| **X11 双模式原生 HiDPI / macOS 2× 超采降采样** | X11 无小数倍逐窗口缩放、12 宫格 DE/Qt5-Qt6 碎片化、热切失效、破坏外接显示器 1:1；2× 超采在 120Hz 下达 `18.9–27.2 GB/s` 且超 `MAX_WIDTH=3840`。 | 保持现行分辨率等比缩放 + 允许 `100%` 原生模式下自定义并保留 guest DPI；终极解留给 Wayland v2.0+。 |
| **`dockerd` / `containerd` / `docker.sock` 与 `pasta`/`passt`** | 需高危宿主权限或 `CONFIG_USER_NS=y`（原厂 GKI 关闭），且 `pasta` 绕过 Android `VpnService` `uidrange` 路由。 | 内置零守护进程 hardened OCI Runner + 统一透明 TPROXY 引擎 + `aegis-oci` CLI。 |
| **OCI 跨容器共享只读 OverlayFS 镜像层** | 无 `CONFIG_USER_NS=y` 时缺少 `MOUNT_ATTR_IDMAP`，会破坏各容器独立 100-ID UID 隔离块。 | 每容器独立稀疏 `ext4` + 内容寻址层缓存解压。 |
| **切片级 `AMediaCodec ↔ VA-API (libva)` 桥接** | 六重结构性错配与高危 SELinux `tclass=fd` / `media.codec` 攻击面。 | 见上方「帧级视频硬解代理」远期调研。 |
| **APK 内置 LLVM/`libclc` `Rusticl` 或宿主 `iptables`/`sepolicy.rule`/KSU 开机脚本** | 膨胀 APK 80–150 MB 且 Gallium `freedreno` 不支持 KGSL；后者直接违反三条不可妥协红线。 | 客体发行版按需安装 `mesa-opencl-icd`（`RUSTICL_ENABLE=zink`）；严守零宿主改动与零开机面。 |
