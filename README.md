# 📱 Android TaskManager

[English](#english-version) | [简体中文](#简体中文版)

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.10-7F52FF?logo=kotlin&logoColor=white)](#)
[![Compose](https://img.shields.io/badge/Compose-BOM%202026.02.01-4285F4?logo=jetpackcompose&logoColor=white)](#)

---

## 简体中文版

> 一个把「Windows 任务管理器」的思路搬上 Android 的硬核设备监控与进程管理应用。
> 界面是 **Jetpack Compose (Material 3)**，数据来自**自研的 C 后端**，直接读 `/proc`、`/sys`、`/proc/iomem` 这些真实内核数据，而不是 ActivityManager 之类的二手摘要。

### 它和普通任务管理器有什么不同

普通任务管理器看到的是 `ActivityManager.getRunningAppProcesses()` 给的进程列表——没有线程数、没有内核时间、没有 OOM 分数、没有逐核频率，很多字段本身就是系统 API 的裁剪结果。

这个应用选择绕开那一层：

- **43 列进程属性**：PID / PPID、UID、状态、CPU 占用、内存（PSS/USS/交换）、线程数、句柄数、命令行、OOM 分数、启动时刻……
- **CPU**：总利用率、内核时间、逐逻辑核利用率与内核时间（两条堆叠曲线）、型号名、插槽 / 核心 / 逻辑核、L1 / L2 / L3 缓存、当前频率、虚拟化与 AVF 组件状态
- **内存**：物理 / 可用 / 已用 / 缓存 / 交换，以及**「为硬件保留的内存」**——在 C 侧用 `/proc/iomem` + DT `reserved-memory` + 标称容量与 `MemTotal` 的差额算好再上报，不是 UI 猜的
- **磁盘**：多实例（`磁盘 0 (sda)` 这种标题），活动时间占比、读写吞吐、平均响应时间，各自独立量程
- **网络**：WLAN、手机网络、以太网 / VPN，速率曲线 + 累计流量
- **GPU**：多厂商发现（高通 kgsl → 联发科 Mali misc/platform → 通用 DRM），3D 利用率、专用 / 共享显存、温度、驱动版本与日期、Vulkan / OpenGL 分开上报、PCI 位置

代价是**需要特权**。没有 Root 也没有 Shizuku 时应用照样能装能开，但只能看到应用自身 UID 可见的数据，多数字段会显示 `-` 或 `不支持`。

### 为什么 `libtask_backend.so` 不是 JNI 库

文件名叫 `.so`，但它不是被 `System.loadLibrary()` 加载的动态库，而是**被 `/system/bin/linker64` 当作普通可执行文件拉起的常驻进程**，和 Kotlin 侧用一套很小的行协议通信：

```text
P 行   进程快照（每行一个进程，字段用 空白 / '=' 分隔）
I 行   设备信息 / 快照结果
D 行   设备明细（曲线、逐核数据等）
```

这样做的理由很直接：**读 `/proc`、`/sys` 时的权限取决于进程 uid**。JNI 代码永远跑在应用自己的 uid 里，而独立进程可以由 `su`（uid 0）或 Shizuku（shell，uid 2000）启动——同一份 C 代码，换个身份运行，Kotlin 侧完全不用关心权限是从哪条通道来的。

几条贯穿全局的约定：

- **后端只陈述事实**：读到了什么、为什么读不到。命名、过滤、合并、排序都在 Kotlin 的 manager 层，UI 只负责渲染。
- **数据缺失必须有语义**：字段前缀 `!` 携带状态（`UNSUPPORTED` / `ACCESS_DENIED` / `NOT_AVAILABLE` / `READ_FAILED` / `NO_BASELINE` / `TRUNCATED`）。UI 据此区分「有这东西但这次没读到（多半是权限，显示 `-`）」和「平台确实没有 / 算不出（显示 `不支持`）」。
- **协议带字段掩码**：页面只显示 8 列时，C 侧就只回 8 列，不把 43 列全推过来。

### 功能

| 页面 | 状态 | 说明 |
|---|---|---|
| **性能** | ✅ | 左侧设备列表 + 右侧统计 / 曲线 / 明细；CPU、内存、磁盘、WLAN、手机网络、以太网(VPN)、GPU |
| **详细信息** | ✅ | 43 列进程属性二维表：列显隐可自选、点表头按该统计值降序、点格选中整行、长按格打开测试对话框；顶栏「结束任务」/「属性」作用在当前选中进程上（结束任务按 pid + 启动时刻双重确认） |
| **应用历史** | ✅ | 按应用列出历史记录；单击选中，右上角「打开应用」、长按「切换到」；支持按应用统计网络流量 |
| **启动应用** | ✅ | 开机启动项 / 组件的启用与禁用、属性、在线搜索；禁用成功后本地覆盖一层状态，避开 `PackageManager` 的旧缓存 |
| **用户** | ✅ | 系统用户与各自进程；断开连接、管理账户、打开文件所在位置、在线搜索 |
| **服务** | ✅ | 系统服务列表；启动 / 停止 / 重启、在线搜索、跳转到承载进程的详细信息页 |
| **设置** | ✅ | 外观（主题 / 动态取色）、常规（默认起始页、实时更新速度、利用率精确度、窗口管理、置顶浮窗）、高级（内存转储、用户身份、Shizuku / Root 状态）、重置、反馈；含「退出后不再后台统计」的省电选项 |
| **调试** | ✅ | 整包设备快照字段转储（可滚动、可复制）、注入空设备验证版式 |
| **进程** | 🚧 骨架 | UI 壳已就位，数据未接入，路由会显示占位。计划：PID / PPID / 名称 / UID / CPU / 内存 / 状态，支持排序、搜索、结束进程 |

**置顶能力**有两条实现路径，界面完全一致：

1. **悬浮窗**：`SYSTEM_ALERT_WINDOW`，普通应用权限，需要用户去系统设置里手动开；
2. **无障碍置顶**：`TYPE_ACCESSIBILITY_OVERLAY`，在设置页引导用户启用无障碍服务。

`UIService` 是常驻前台服务——界面只是它的视图，服务本身不跟随 Activity 生死，被系统回收后会自动重建。这也是浮窗能一直挂着的原因。

### 架构

```mermaid
flowchart TB
  A["UI 层<br/>MainActivity / ui/*.kt<br/>只绘制：不取数、不计时、不排序"]
  B["页面管理器<br/>PageManagers（性能 / 详细信息 / 应用历史 / 启动应用 / 用户 / 服务）<br/>选中行、列布局、菜单状态"]
  C["UIService<br/>常驻前台数据中枢<br/>轮询节拍 + 快照发布 + 浮窗"]
  D["data 层<br/>LinuxService 起进程收 P/I/D 行<br/>PerformanceSnapshot 解析字段"]
  E{"特权通道"}
  F["Root<br/>uid 0"]
  G["Shizuku<br/>uid 2000"]
  H["应用自身 uid<br/>沙盒视图"]
  I["libtask_backend.so<br/>独立 ELF 进程<br/>请求-应答循环"]

  A --> B --> C --> D --> E
  E --> F
  E --> G
  E --> H
  F --> I
  G --> I
  H --> I
  I -->|"P / I / D 行"| D
```

几条设计约定：

- **依赖方向单向**：`Screen -> Manager -> UIService`，反过来不存在。管理器是**进程级**的，数据能活过横竖屏切换、浮窗、切页，甚至活过 `UIService` 重建。
- **请求类型**：`QUERY_PROCESS`(1) / `QUERY_INFO`(2) / `CONTROL`(3) / `PING`(4) / `DEVICE_SNAPSHOT`(5) / `DEVICE_EXTENDED_SNAPSHOT`(6)。
- **单 Activity + Compose 导航**：宽屏用侧栏，窄屏用 `TopAppBar`；每个页面自己上报 `PageState`，未实现的页面由 `MainActivity` 统一渲染「此页面不受支持」占位。

### 权限说明

| 权限 | 用途 |
|---|---|
| `moe.shizuku.manager.permission.API_V23` | 走 Shizuku 通道（配合 `ShizukuProvider`，缺一不可） |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗置顶 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 数据中枢常驻前台（targetSdk 34+ 必须声明类型） |
| `POST_NOTIFICATIONS` | 前台服务通知（Android 13+，拒绝也不影响服务本身） |
| `QUERY_ALL_PACKAGES` | 应用历史页要列出全部已安装应用（含系统应用） |
| `PACKAGE_USAGE_STATS` | 应用历史页按 uid 统计网络流量，由 root / shell 用 `appops set ... GET_USAGE_STATS allow` 授予 |
| `MANAGE_EXTERNAL_STORAGE` | 内存转储写 `/storage/emulated/<用户 id>/dump/`；仅在后端写入被拒（EACCES）时才引导授权 |

### 前置要求与使用

1. Android 7.0（API 24）及以上，`arm64-v8a` 或 `x86_64`。
2. 想看到全量数据，至少满足其一：
   - **Root**：Magisk / KernelSU 等，应用探测 `su -c id` 成功后以 uid 0 执行后端；
   - **Shizuku**：安装 [Shizuku](https://shizuku.rikka.app/)，通过无线调试或 Root 启动服务，再在应用设置页授予权限。
3. 两者都没有也能装、能开，但只能读应用自身可见的数据。
4. 打开应用 → 设置页确认 Shizuku / Root 状态 → 进入「性能」或「详细信息」。

### 构建

```bash
# 克隆（注意仓库名是 Qingysource，不是 Qingsource）
git clone https://github.com/Qingysource/Android-TaskManager.git
cd Android-TaskManager

# 命令行构建（--offline 需要本地已有依赖缓存）
gradlew.bat :app:assembleDebug --offline      # Windows
./gradlew    :app:assembleDebug --offline     # macOS / Linux

# 产物
# app/build/outputs/apk/debug/app-debug.apk

# 命令行构建完务必收尾，否则下次 Android Studio 点 Build 会起不来子进程
gradlew.bat --stop
```

运行单元测试（协议解析等）：

```bash
gradlew.bat :app:testDebugUnitTest
```

> ⚠️ **改 C 代码时必读**：CMake 直接把 ELF 输出到 `src/main/jniLibs/<abi>/`，而 AGP 的 `merge*JniLibFolders` 在构建早期按「上次构建结束时的内容」做快照。所以只改 C 的构建，APK 里仍是旧 ELF。
> 做法：**连续构建两次**，或先删 `app/build/intermediates/{merged_native_libs,stripped_native_libs,merged_jni_libs}` 再构建；验证方式是比对 APK 内 `lib/<abi>/libtask_backend.so` 与 `jniLibs` 下同名文件的哈希。

> ⚠️ **Android Studio「一键构建」2~3 秒即 BUILD FAILED** 的两个根因（都已在 `app/build.gradle.kts` 里修掉，勿回退）：
> 1. `generate<Variant>ComposePreviewRunfiles` 在配置阶段就要求变体带单元测试组件——靠 `android.onlyEnableUnitTestForTheTestedBuildType=false` + `unitTests.isIncludeAndroidResources = true` 解决；
> 2. AAPT2 / ninja「启动即退出」其实是 Gradle daemon 吃满提交内存，命令行构建后执行 `gradlew.bat --stop` 即可。

### 目录

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt                # 输出 libtask_backend.so 到 jniLibs；只编 C
│   └── Backend/
│       ├── main.c                    # 服务入口 / 消息循环 / 命令分发
│       ├── Protocol.c/.h             # 协议层：P/I/D 行、状态映射、应答包
│       ├── Common.c/.h               # 文本与数字工具
│       ├── ProcessSnapshot.c/.h      # 进程快照采集与增量结算（43 字段）
│       ├── ProcessControl.c/.h       # 结束任务等控制命令
│       ├── DeviceSnapshot.c/.h       # 设备注册表 + 各类设备装配
│       ├── DeviceExtendedSnapshot.c/.h  # 扩展快照（按集群 / 逐核）
│       ├── CPUDevice.c / CPUExtended.c / MemoryDevice.c
│       ├── Disk.c / GPUDevice.c / NetworkDevice.c / SystemDevice.c
│       └── Header.h                  # 公共结构与模块组织说明
├── java/com/android/taskmanager/
│   ├── MainActivity.kt               # 单 Activity、导航、响应式布局、页面路由
│   ├── Interfaces.kt                 # IShizukuApi / IRootApi / IPageDataApi / IOverlayApi
│   ├── AppStrings.kt                 # 非 Composable 层的字符串入口
│   ├── data/                         # LinuxService、PerformanceSnapshot、AndroidService、图标缓存
│   ├── manager/                      # PageManagers 及各页 Manager（选中行 / 菜单状态）
│   ├── service/                      # UIService、Shizuku / Root、浮窗、无障碍置顶、设置存储
│   └── ui/                           # 各页面 + Theme + PageShell + 表格列宽拖动
├── jniLibs/                          # CMake 产物 libtask_backend.so（构建产物，勿手改）
└── assets/CPUNAME.txt                # CPU 型号名映射表
```

### 技术栈

| 项 | 版本 / 说明 |
|---|---|
| 语言 | Kotlin 2.2.10 + C11 |
| UI | Jetpack Compose（BOM 2026.02.01）、Material 3、Material Icons Extended |
| 构建 | AGP 9.5.1，compileSdk / targetSdk 37，minSdk 24 |
| ABI | `arm64-v8a` + `x86_64`（两种 native 库都会打进 APK） |
| 后端 | CMake 3.22，`-Os -g0 -Wl,--gc-sections`，arm64 下约 104 KB ELF，零第三方依赖 |
| 特权 | Root（`su -c id` 探测，带超时）+ Shizuku 13.1.5（`api` / `provider` / `aidl`） |
| 发布 | R8 全量优化开启（注意：不要设置 `packageScope`，会触发实验性的 gradual shrinking） |

### 路线图

- [ ] **进程页**接入 `/proc` 数据源（唯一的骨架页）
- [ ] 详细信息页大进程数下的虚拟化渲染（`LazyColumn` + 稳定行模型）
- [ ] 应用历史 / 启动应用的网络与耗电统计细化
- [ ] 更多设备类型（传感器、电池、温控）

### 界面预览

> 📷 截图待补充：把截图放进 `docs/screenshots/` 后，取消下面这段注释即可。
>
> ```markdown
> | 性能 | 详细信息 | 设置 |
> |---|---|---|
> | ![](docs/screenshots/performance.png) | ![](docs/screenshots/details.png) | ![](docs/screenshots/settings.png) |
> ```

### 许可

MIT License，见 [LICENSE](LICENSE)。

---

## English Version

> An Android device monitor and process manager built the way Windows Task Manager is built.
> The UI is **Jetpack Compose (Material 3)**; the data comes from a **hand-written C backend** that reads `/proc`, `/sys` and `/proc/iomem` directly — not the sanitized summaries the Android framework hands out.

### Why it is different

A regular task manager sees what `ActivityManager.getRunningAppProcesses()` is willing to show: no thread counts, no kernel time, no OOM score, no per-core frequencies. This app bypasses that layer:

- **43 process properties**: PID / PPID, UID, state, CPU%, memory (PSS/USS/swap), threads, file descriptors, cmdline, OOM score, start time…
- **CPU**: total utilization, kernel time, per-logical-core utilization and kernel time (stacked charts), model name, sockets / cores / logical cores, L1 / L2 / L3 caches, current frequency, virtualization and AVF component status
- **Memory**: total / available / used / cached / swap, plus **memory reserved for hardware**, computed in C from `/proc/iomem`, the DT `reserved-memory` nodes and the gap between nominal DRAM size and `MemTotal` — not guessed in the UI
- **Disk**: multiple instances (`磁盘 0 (sda)` style titles), activity-time ratio, read/write throughput, average response time, each with its own scale
- **Network**: WLAN, mobile data, Ethernet / VPN — rate curves and cumulative traffic
- **GPU**: multi-vendor discovery (Qualcomm kgsl → MediaTek Mali misc/platform → generic DRM), 3D utilization, dedicated/shared memory, temperature, driver version and date, Vulkan and OpenGL reported separately, PCI location

The price is privilege. Without Root or Shizuku the app still installs and runs, but only sees data visible to its own UID; most fields then read `-` or "not supported".

### Why `libtask_backend.so` is not a JNI library

The name looks like a JNI library, but it is **a long-running executable started through `/system/bin/linker64`**, talking to Kotlin over a tiny line protocol:

```text
P lines   process snapshot (one process per line, fields split on whitespace / '=')
I lines   device information / snapshot results
D lines   device detail (curves, per-core data, …)
```

The reason is simple: **what you can read from `/proc` and `/sys` depends on the process UID**. JNI code always runs as the app itself; a standalone process can be launched by `su` (uid 0) or Shizuku (shell, uid 2000). Same C code, different identity, and the Kotlin side never needs to know which channel granted the privilege.

Conventions that run through the whole codebase:

- **The backend states facts** — what it read, and why it could not. Naming, filtering, merging and sorting belong to the manager layer; the UI only renders.
- **Missing data always carries a reason** — fields prefixed with `!` carry `UNSUPPORTED` / `ACCESS_DENIED` / `NOT_AVAILABLE` / `READ_FAILED` / `NO_BASELINE` / `TRUNCATED`. The UI distinguishes "exists but not readable now (usually permission) → `-`" from "this platform has no such value → not supported".
- **The protocol is field-masked** — show 8 columns and the C side sends 8, not all 43.

### Features

| Page | Status | Notes |
|---|---|---|
| **Performance** | ✅ | Device list on the left, stats / charts / details on the right; CPU, memory, disk, WLAN, mobile data, Ethernet/VPN, GPU |
| **Details** | ✅ | 43-column process table: show/hide columns, tap a header to sort, tap a cell to select the row, long-press for the test dialog; toolbar actions End task / Properties act on the selected process (end task requires matching both PID and start time) |
| **App History** | ✅ | Per-app history; select a row, then "Open app" from the toolbar or "Switch to" on long-press; per-app network traffic |
| **Startup Apps** | ✅ | Enable / disable boot components, properties, online search; successful changes are overlaid locally to dodge `PackageManager`'s stale cache |
| **Users** | ✅ | System users and their processes; disconnect, manage accounts, open file location, online search |
| **Services** | ✅ | System services; start / stop / restart, online search, jump to the hosting process in Details |
| **Settings** | ✅ | Appearance (theme / dynamic color), general (start page, live update interval, precision, window management, always-on-top overlay), advanced (memory dump, identity, Shizuku / Root status), reset, feedback; includes a battery-saving "stop collecting in background" switch |
| **Debug** | ✅ | Full device-snapshot field dump (scrollable, copyable) and injected empty devices for layout testing |
| **Processes** | 🚧 Skeleton | UI shell only, data not wired up; the route renders a placeholder. Planned: PID / PPID / name / UID / CPU / memory / state with sorting, search and kill |

**Always-on-top** has two implementations with identical UI:

1. **Overlay window** — `SYSTEM_ALERT_WINDOW`, a special app permission the user must grant in system settings;
2. **Accessibility overlay** — `TYPE_ACCESSIBILITY_OVERLAY`, enabled by turning on the accessibility service from Settings.

`UIService` is a foreground data hub: the UI is just a view of it. The service survives the activity, is recreated if killed, and keeps the overlay alive.

### Architecture

```mermaid
flowchart TB
  A["UI layer<br/>MainActivity / ui/*.kt<br/>draws only"]
  B["Page managers<br/>PageManagers (performance / details / history / startup / users / services)<br/>selection, column layout, menu state"]
  C["UIService<br/>foreground data hub<br/>polling tick + snapshot publishing + overlay"]
  D["data layer<br/>LinuxService spawns the process, reads P/I/D lines<br/>PerformanceSnapshot parses fields"]
  E{"Privilege channels"}
  F["Root<br/>uid 0"]
  G["Shizuku<br/>uid 2000"]
  H["App UID<br/>sandboxed view"]
  I["libtask_backend.so<br/>standalone ELF process<br/>request/response loop"]

  A --> B --> C --> D --> E
  E --> F
  E --> G
  E --> H
  F --> I
  G --> I
  H --> I
  I -->|"P / I / D lines"| D
```

- **One-way dependencies**: `Screen -> Manager -> UIService`, never the reverse. Managers are process-level, so their state survives rotation, overlays, page switches and even a `UIService` restart.
- **Request types**: `QUERY_PROCESS`(1) / `QUERY_INFO`(2) / `CONTROL`(3) / `PING`(4) / `DEVICE_SNAPSHOT`(5) / `DEVICE_EXTENDED_SNAPSHOT`(6).
- **Single activity + Compose navigation**: navigation rail on wide screens, `TopAppBar` on compact ones. Each page reports its own `PageState`; unimplemented pages are replaced by a shared "unsupported" placeholder.

### Permissions

| Permission | Purpose |
|---|---|
| `moe.shizuku.manager.permission.API_V23` | Shizuku channel (together with the `ShizukuProvider` declaration) |
| `SYSTEM_ALERT_WINDOW` | Always-on-top overlay window |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | The data hub runs in the foreground (type required on targetSdk 34+) |
| `POST_NOTIFICATIONS` | Foreground-service notification (Android 13+; denying it does not stop the service) |
| `QUERY_ALL_PACKAGES` | App History lists every installed package, including system apps |
| `PACKAGE_USAGE_STATS` | Per-UID network traffic in App History, granted by root/shell via `appops set ... GET_USAGE_STATS allow` |
| `MANAGE_EXTERNAL_STORAGE` | Memory dumps to `/storage/emulated/<user id>/dump/`; only requested when the backend hits `EACCES` |

### Prerequisites & usage

1. Android 7.0 (API 24) or newer, `arm64-v8a` or `x86_64`.
2. For the full dataset, have at least one of:
   - **Root** (Magisk / KernelSU etc.) — the app probes `su -c id` and runs the backend as uid 0;
   - **Shizuku** — install [Shizuku](https://shizuku.rikka.app/), start it via wireless debugging or Root, then grant permission in the app's Settings.
3. Without either, the app still runs but only sees data visible to its own UID.
4. Open the app → check Shizuku / Root status in Settings → go to Performance or Details.

### Build

```bash
# Clone (the owner is Qingysource, not Qingsource)
git clone https://github.com/Qingysource/Android-TaskManager.git
cd Android-TaskManager

# CLI build (--offline requires a warm dependency cache)
gradlew.bat :app:assembleDebug --offline      # Windows
./gradlew    :app:assembleDebug --offline     # macOS / Linux

# Output
# app/build/outputs/apk/debug/app-debug.apk

# Always stop the daemon after a CLI build, or the next Android Studio build may fail to spawn tools
gradlew.bat --stop
```

Run the unit tests (protocol parsing and friends):

```bash
gradlew.bat :app:testDebugUnitTest
```

> ⚠️ **If you touch C code**: CMake writes the ELF straight into `src/main/jniLibs/<abi>/`, while AGP's `merge*JniLibFolders` snapshots that folder early in a build. A C-only change therefore ships the *previous* ELF.
> Build **twice** in a row, or delete `app/build/intermediates/{merged_native_libs,stripped_native_libs,merged_jni_libs}` first. Verify by comparing the hash of `lib/<abi>/libtask_backend.so` inside the APK with the file under `jniLibs`.

> ⚠️ **Android Studio "Build" failing after 2–3 seconds** has two root causes, both already fixed in `app/build.gradle.kts` (do not revert):
> 1. `generate<Variant>ComposePreviewRunfiles` needs a unit-test component at configuration time — solved with `android.onlyEnableUnitTestForTheTestedBuildType=false` plus `unitTests.isIncludeAndroidResources = true`;
> 2. AAPT2 / ninja "started and exited immediately" is really the Gradle daemon eating all commit memory — run `gradlew.bat --stop` after CLI builds.

### Layout

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt                # emits libtask_backend.so into jniLibs; C only
│   └── Backend/
│       ├── main.c                    # entry, message loop, command dispatch
│       ├── Protocol.c/.h             # P/I/D lines, status mapping, reply packets
│       ├── Common.c/.h               # text and number helpers
│       ├── ProcessSnapshot.c/.h      # process snapshots and delta accounting (43 fields)
│       ├── ProcessControl.c/.h       # control commands such as end-task
│       ├── DeviceSnapshot.c/.h       # registry + device assembly
│       ├── DeviceExtendedSnapshot.c/.h  # extended snapshot (clusters / per-core)
│       ├── CPUDevice.c / CPUExtended.c / MemoryDevice.c
│       ├── Disk.c / GPUDevice.c / NetworkDevice.c / SystemDevice.c
│       └── Header.h                  # shared structures and module layout notes
├── java/com/android/taskmanager/
│   ├── MainActivity.kt               # single activity, navigation, responsive layout, routing
│   ├── Interfaces.kt                 # IShizukuApi / IRootApi / IPageDataApi / IOverlayApi
│   ├── AppStrings.kt                 # string access outside composables
│   ├── data/                         # LinuxService, PerformanceSnapshot, AndroidService, icon cache
│   ├── manager/                      # PageManagers and per-page managers
│   ├── service/                      # UIService, Shizuku / Root, overlay, accessibility top window, settings
│   └── ui/                           # screens + Theme + PageShell + column resizing
├── jniLibs/                          # CMake output, libtask_backend.so (build artifact, do not edit)
└── assets/CPUNAME.txt                # CPU model-name table
```

### Tech stack

| Item | Version / notes |
|---|---|
| Languages | Kotlin 2.2.10 + C11 |
| UI | Jetpack Compose (BOM 2026.02.01), Material 3, Material Icons Extended |
| Build | AGP 9.5.1, compileSdk / targetSdk 37, minSdk 24 |
| ABIs | `arm64-v8a` + `x86_64` (both native libraries ship in the APK) |
| Backend | CMake 3.22, `-Os -g0 -Wl,--gc-sections`, ~104 KB ELF on arm64, no third-party dependencies |
| Privilege | Root (`su -c id` probe with timeout) + Shizuku 13.1.5 (`api` / `provider` / `aidl`) |
| Release | R8 full optimization enabled (do not set `packageScope`; it enables experimental gradual shrinking) |

### Roadmap

- [ ] Wire the Processes page to the `/proc` data source (the last skeleton page)
- [ ] Virtualized rendering for the Details table with large process counts (`LazyColumn` + stable rows)
- [ ] Richer network and power statistics for App History / Startup Apps
- [ ] More device kinds (sensors, battery, thermal)

### Screenshots

> 📷 Placeholder: drop screenshots into `docs/screenshots/` and uncomment the block below.
>
> ```markdown
> | Performance | Details | Settings |
> |---|---|---|
> | ![](docs/screenshots/performance.png) | ![](docs/screenshots/details.png) | ![](docs/screenshots/settings.png) |
> ```

### License

MIT License — see [LICENSE](LICENSE).

---

## ⭐ Support

If you find this project helpful, please give it a star!

MIT License — see [LICENSE](LICENSE).

## ⭐ Support

If you find this project helpful, please give it a star!
