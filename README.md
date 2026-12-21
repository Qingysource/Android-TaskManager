# Task Manager For Android

[English](#english-version) | [简体中文](#简体中文版)

[![Latest release](https://img.shields.io/github/v/release/Qingysource/Android-TaskManager?label=release&color=2ea44f)](https://github.com/Qingysource/Android-TaskManager/releases/latest)

Android 7.0（API 24）及以上的设备监控与进程管理应用。界面使用 Jetpack Compose（Material 3），数据由独立的 C 后端读取 `/proc`、`/sys`、`/proc/iomem` 等内核接口，而不是只依赖 `ActivityManager` 的摘要数据。

应用支持 Root、Shizuku、ADB Shell 三种提权通道；没有提权条件时仍可运行，但只能看到应用自身 UID 可见的数据。

应用无需访问互联网，也不申请 `INTERNET` 权限。ADB Shell 只使用设备内的 Binder/ContentProvider 通道，不监听网络端口，数据不会离开设备。

## About

Android TaskManager is an independent Android system monitoring and process management application, inspired by the design philosophy, functionality, and user experience of Windows Task Manager.

It brings a familiar desktop-style task management experience to Android, implemented independently using native Android technologies and APIs.

This project is not affiliated with, endorsed by, or sponsored by Microsoft Corporation.

Windows is a product and trademark of Microsoft Corporation. Windows Task Manager is an application included in Microsoft's Windows product, not the product this project directly discusses or provides.

## 简体中文版

当前正式版本：**v1.0.0**。安装包与更新说明见 [Releases](https://github.com/Qingysource/Android-TaskManager/releases/latest)。

### v1.0.0 更新摘要

- 完善 MediaTek 平台适配：补充 CPU 型号映射，优化 CPU 厂商与型号识别、MediaTek DRAM 容量兜底读取、ARM Mali GPU 型号校验与 Imagination PowerVR 回退命名。
- 修复多网卡环境中速率采样共享基线导致的数值串扰，统一使用每个网卡通道自己的采样基线；完善全球 IPv6 地址等网络明细。
- 减少 Kotlin/C 边界与性能页面的重复字符串分配，优化刷新路径中的临时对象开销。
- 修复原生库增量构建的合并竞态：Gradle 现在会等待对应变体的 CMake 构建完成，再合并 JNI 库，不再需要连续构建两次。
- 移除会触发 USB 调试授权弹窗的 TCP 直连实验通道；ADB Shell 保留原有的 Binder/ContentProvider 实现。
- 发布包为正式签名的 release 构建（`debuggable=false`，R8 全量优化）。调试版与发布版签名不同，切换安装前请先备份需要保留的数据。
- 已在 MediaTek Dimensity 8400 / ARM Mali-G720 MC7 / Android 17 设备上完成实机验证：调试版覆盖 CPU/GPU/内存/网络页面与后端的增量联调；签名 release 包已通过安装、启动、Shizuku 后端拉起及性能页数据渲染验证。

### 功能状态

当前导航中的页面均已接入数据，没有占位页。

| 页面 | 状态 | 当前能力 |
|---|---|---|
| 性能 | 已实现 | CPU、内存、磁盘、WLAN、手机网络、以太网/VPN、GPU 的统计、曲线与明细；设备按实际实例列出，磁盘/网卡/GPU 支持多实例 |
| 进程 | 已实现 | 名称、状态、CPU、内存、读写字节的轻量快照；搜索、排序、按 PID 或整包结束任务；选中 `kthreadd` 可创建实时内核内存转储 |
| 详细信息 | 已实现 | 43 列进程属性表；列显隐、按列排序、行选中、结束任务、属性查看、等待链与内存转储入口；`kthreadd` 提供实时内核转储子菜单 |
| 应用历史 | 已实现 | 按应用查看历史记录；打开应用、切换应用；按 UID 统计网络流量 |
| 启动应用 | 已实现 | 开机组件启用/禁用、属性查看、在线搜索；禁用结果在本地覆盖，避免 `PackageManager` 缓存回显旧状态 |
| 用户 | 已实现 | 系统用户与进程聚合；切换、断开、管理账户、打开文件位置 |
| 服务 | 已实现 | 系统服务列表；启动、停止、重启、跳转到承载进程 |
| 设置 | 已实现 | 主题、动态取色、默认起始页、刷新频率、利用率精度、窗口与置顶、内存转储（含实时内核转储选项）、身份与提权通道、SELinux 模式、重置 |
| 调试 | 已实现 | 设备快照字段转储、复制、注入空设备用于版式验证 |

置顶窗口有两条路径，界面一致：

1. 悬浮窗：使用 `SYSTEM_ALERT_WINDOW`，由用户在系统设置中授权；
2. 无障碍置顶：使用 `TYPE_ACCESSIBILITY_OVERLAY`，在设置页启用无障碍服务。

`UIService` 是常驻前台服务。界面只是它的视图；服务不随 Activity 销毁，被系统回收后会重建，浮窗也由它维护。

开机自启动由 `BootReceiver` 接收 `BOOT_COMPLETED`，直接以 `startForegroundService` 拉起 `UIService`，不启动 `MainActivity`。该功能默认关闭，可在设置页「后台统计」下方打开「开机自启动」；关闭时开机广播不会拉起服务，接收器记录日志并正常返回，随后延迟检查：若用户已打开主界面或服务已启动则跳过，否则结束这个空闲进程，避免进程被系统缓存占用。不能在 `onReceive` 里立即杀进程：广播未标记为 delivered 时杀进程会让系统反复重投递，用户在之后点图标启动时，待投递的开机广播会把刚启动的进程再次杀掉，表现为灰屏循环。服务启动后从存档恢复上次身份、自动请求上次的 Shizuku / Root 权限，再拉起 `AndroidService` / `LinuxService` 开始采集。后台启动期间不会自动补建无障碍置顶窗口；用户真正打开界面后才恢复置顶行为。

### 原理

#### 为什么后端不是 JNI 库

`libtask_backend.so` 文件名像动态库，但它不是通过 `System.loadLibrary()` 加载的，而是由 `/system/bin/linker64` 作为普通 ELF 进程启动：

```text
Kotlin LinuxService  --stdin/stdout-->  libtask_backend.so
```

这样做的原因是可读范围由进程 UID 决定。JNI 代码始终运行在应用 UID 内；独立进程可以按用户选择以 uid 0（Root）、uid 2000（Shell）或应用自身 UID 启动。C 代码不关心权限来自哪条通道，只负责按当前 UID 读取和报告。

#### 协议

Kotlin 侧写入一行请求，C 侧逐行返回：

```text
REQ <seq> <typeCode> <mask> [arg]
PKG <seq> <typeCode> <mask> <status> <count>
P <pid> <字段...>          进程行
I <key=value...>           设备信息 / 结果
D <id=... type=...>        设备头
F <key=value>              设备字段
```

当前请求类型：

| typeCode | 名称 | 用途 |
|---|---|---|
| 1 | `QUERY_PROCESS` | 按字段掩码查询进程快照 |
| 2 | `QUERY_INFO` | 协议版本、字段数、支持掩码、自身 uid 等能力 |
| 3 | `CONTROL` | 结束进程、结束进程树、优先级、亲和性、等待链、进程/内核内存转储、SELinux 模式等 |
| 4 | `PING` | 心跳 |
| 5 | `DEVICE_SNAPSHOT` | 整机设备快照（CPU/内存/磁盘/网卡/GPU） |
| 6 | `DEVICE_EXTENDED_SNAPSHOT` | CPU 逐集群/逐核扩展数据 |
| 7 | `PROCESS_OVERVIEW` | 进程页轻量快照，只采名称/状态/CPU/内存/读写字节 |
| 8 | `DEVICE_NETWORK_DETAIL` | 网络页补充频段与无线协商速率；与基础快照共用同一份后台缓存 |

协议版本为 3，后端实现版本为 9。字段缺失时 C 侧返回状态标记（`UNSUPPORTED`、`ACCESS_DENIED`、`NOT_AVAILABLE`、`READ_FAILED`、`NO_BASELINE`、`TRUNCATED`），Kotlin 侧再决定显示 `-` 还是“不支持”，不会把读取失败伪装成 0。

无线慢字段（SSID、802.11 代际、信号、频段、协商速率）由 `NetworkDevice.c` 内部的后台线程轮询并缓存；基础快照与网络详情快照都只读这份缓存，外部命令不进入设备快照请求路径。缓存未就绪或超过 5 秒未更新时，字段返回 `NO_BASELINE`。磁盘读写速率由 `DiskDevice.c` 的后台线程每 250 ms 采样，快照同样只查缓存。

无线查询现在走 `Backend/iw.c` 的内置 nl80211 实现，不再 `popen("iw ...")`：`NL80211_CMD_GET_INTERFACE` 取 SSID / 频点 / 接口类型，`NL80211_CMD_GET_STATION` 的 dump 取信号 dBm 与 tx/rx 协商速率；`NL80211_RATE_INFO` 的 `EHT / HE / VHT / HT` 属性直接映射到 802.11be / ax / ac / n，不再解析 iw 的英文文本。实现对照 AOSP `external/iw`（`https://android.googlesource.com/platform/external/iw/`）的 `link.c`、`station.c`、`interface.c` 和 `parse_bitrate()`，只移植只读查询；`scan`、`connect`、`disconnect`、mesh 和厂商私有命令没有搬。普通应用身份下内核仍可能对 `GET_STATION` 返回 `EPERM`，这时保留 `cmd wifi status` 与 `/proc/net/wireless` 两级兜底。信号强度由独立缓存每 250 ms 刷新一次，慢字段仍是 1 秒。

#### 设备字段

设备快照按“设备实例”建模，而不是把同类设备平铺成全局字段。每个实例有稳定 id（`cpu0`、`disk1`、`network0` 等），同类型多实例通过 id 区分。CPU、内存、磁盘、网卡、GPU 的实例序号字段与 D 行 id 后缀保持一致。

#### 实时内核内存转储

只有内核线程 `kthreadd`（PID 2，列表里按 `ps` 习惯显示为 `[kthreadd]`）会提供这个入口。进程页长按或详细信息页右键该行，菜单里的「创建内存转储文件(L)」会变成带箭头的「创建实时内核内存转储文件(L)」，子菜单与 Windows 任务管理器一致：

- **完整实时内核内存转储(F)**：打开 `/proc/kcore`，校验 ELF64 头与程序头，按 PT_LOAD 段把内核内存重新写成一份紧凑的 ELF core。输出仍可用 `gdb` / `crash` / `readelf` 按 `p_vaddr` 还原，不会把 kcore 那种几十 TB 的文件偏移直接落盘。默认跳过用户地址范围的低段；设置里的「捕获用户页面」打开后，后端会保留这些段（内核实际是否暴露仍取决于 kcore）。
- **内核堆栈内存转储(K)**：遍历全机 `/proc/<pid>/task/<tid>/stack`，把可读的内核线程栈和 `comm` 写成带标题的文本。体积小，适合快速看“谁在等什么”，上限为 64 MiB / 65536 个线程。
- **更改内存转储设置(S)**：跳到设置页的「实时内核内存转储选项」分组并展开。当前只有两项：「如果内存不足, 则中止」和「捕获用户页面」。

内核转储不写共享存储，固定输出到：

```text
/data/local/tmp/LiveKernelDumps/livedump.DMP
```

同名已存在时，后端按 Windows 习惯生成 `livedump (2).DMP`、`livedump (3).DMP`，文件权限为 `0600`。普通进程转储仍写到共享存储的 `dump/<进程名>.DMP`，同名直接覆盖。

完整模式会先检查 `MemAvailable` 与目标分区剩余空间；「如果内存不足, 则中止」开启时，可用内存低于 256 MB 会拒绝开始。内核没有开放 `/proc/kcore`、ELF 头不合法、权限不足或一段都读不出来时，界面统一提示「当前内核不支持内核实时转储」，不会拿 errno 冒充成功。

能否真正完成取决于设备内核与当前身份：`/proc/kcore` 通常需要 Root，部分内核还会被 SELinux 或内核配置限制；ADB Shell（uid 2000）未获授权时同样会失败。这个能力只做只读采集，不修改内核内存。

### 架构与模块分工

```mermaid
flowchart TB
  UI["UI 层<br/>MainActivity / ui/*<br/>只负责绘制与交互"]
  MGR["页面管理器<br/>manager/*<br/>选中项、列布局、过滤、排序、缓存"]
  HUB["UIService<br/>常驻前台数据中枢<br/>轮询节拍、快照发布、浮窗"]
  DATA["数据层<br/>LinuxService / AndroidService<br/>进程管理、协议解析、系统数据"]
  CH{"提权通道"}
  ROOT["Root<br/>uid 0"]
  SHIZUKU["Shizuku<br/>uid 2000 或 0"]
  ADB["ADB Shell 服务端<br/>uid 2000 或 0"]
  APP["应用自身 UID<br/>受限视图"]
  ELF["libtask_backend.so<br/>独立 ELF 进程<br/>请求-应答循环"]

  UI --> MGR --> HUB --> DATA --> CH
  CH --> ROOT
  CH --> SHIZUKU
  CH --> ADB
  CH --> APP
  ROOT --> ELF
  SHIZUKU --> ELF
  ADB --> ELF
  APP --> ELF
  ELF -->|"P / I / D / F 行"| DATA
```

各层职责：

- **UI 层**：Compose 页面与通用表格组件，只渲染传入的数据，不直接启动后端、不直接读 `/proc`。
- **页面管理器**：把 `UIService` 的原始快照整理成页面需要的行、列、排序和选择状态；页面切换、横竖屏和浮窗切换不会丢状态。
- **UIService**：应用级数据中枢。负责轮询节拍、快照发布、身份状态、前台通知、悬浮窗和无障碍置顶窗口；`exported=false`。
- **data 层**：`LinuxService` 持有 ELF 进程与协议解析；`AndroidService` 负责包归属、使用统计、用户与系统服务等 Android 侧数据。
- **service 层**：Shizuku、Root、ADB Shell 三条凭据通道，设置持久化，浮窗与无障碍窗口，通知桥接。
- **cpp/Backend**：按设备类型拆分采集模块。`ProcessSnapshot` 负责进程与增量结算，`ProcessControl` 负责控制动作，`DeviceSnapshot` 负责设备注册与装配，`NetworkDetailSnapshot` 负责网络扩展快照。
- **app/src/main/java/com/android/taskmanager/service/AdbShellServer.java**：ADB Shell 控制面，编进 App 自己的 `classes.dex`，由 `adb shell` 通过 `app_process` 加载 `base.apk` 拉起，负责 Binder 交付、HMAC 握手、UID 校验和子进程代理；不链接 `Backend`。

### 通信与安全边界

这一节说明当前代码实际使用的通信方式，以及哪些边界是刻意设计的。

#### 网络行为

- 应用不访问互联网，不连接任何远程服务器，不包含广告、统计、遥测、崩溃上报、远程配置或在线检查更新。
- 应用不发起任何网络请求。ADB Shell 通道由 `adb shell` 拉起的 Java 服务端通过 Binder 把控制接口交给应用，只在本机 Binder 内转发，不使用 TCP、Unix socket 或固定端口，数据不离开设备。
- 进程、设备、设置等数据全部在本地采集和处理；应用不会上传、同步或分享这些数据。
- Manifest 不申请 `INTERNET` 权限。应用不使用网络套接字，也没有网络能力或外网通信。

#### Kotlin 与 C 后端

- `LinuxService` 启动 ELF 后，只通过进程的 `stdin` / `stdout` 收发文本行；这条数据面没有 TCP、UDP、Unix 域套接字，也没有 Binder/AIDL 接口。
- `LinuxService` 在 Manifest 中 `exported=false`。其他应用不能绑定它，也不能向它发送请求；管道只存在于本应用与它的子进程之间。
- ELF 位于应用私有 `nativeLibraryDir`。其他应用无法读取或执行它；即使复制出去，也只会在对方自己的 UID 下运行，不会继承本应用的 Root/Shizuku 身份。

#### ADB Shell 通道

ADB Shell 是一条由用户主动通过 `adb` 拉起的本地通道：

```text
PC adb shell
  └─ app_process <base.apk> com.android.taskmanager.service.AdbShellServer <token>
       ├─ 以 uid 2000 / 0 启动 Java 服务端
       ├─ am start <packageName>/.MainActivity
       └─ getContentProviderExternal(<packageName>.adb_shell) → IContentProvider.call("sendBinder")
应用进程 ──AdbShellProvider──> 保存 Binder ──IBinder.transact──> Java 服务端 ──ProcessBuilder──> 目标命令
```

启动命令只负责把服务端拉起来；服务端拿到应用 Provider 后，用 HMAC 双向证明把 Binder 交给应用，之后命令全部走 Binder transaction。服务端是 App 自己 `classes.dex` 里的类，`app_process` 直接加载 `base.apk`，不再依赖独立 `server.dex`、native ELF、LocalSocket 或固定端口。覆盖安装不会替换已经在跑的服务端进程，更新服务端逻辑后需要先在设置页停止旧服务端，再执行新命令（新命令会指向新的 `base.apk` 路径）。

它是本项目中唯一的高权限本地 IPC 入口，因此做了以下限制：

1. **不经过网络**：只使用 Binder 和 ContentProvider，不监听 TCP/UDP，不需要 `INTERNET` 权限，也不会被局域网或公网访问。
2. **Provider 受权限保护**：`AdbShellProvider` 导出但要求 `android.permission.INTERACT_ACROSS_USERS_FULL`；普通应用没有该权限，只有 shell/root 这类系统身份能调用。
3. **服务端校验调用方 UID**：服务端先从 `CLASSPATH` 指向的 APK 清单解析包名，再用 `PackageManager` 查应用 UID；Binder 的 `onTransact` 检查 `Binder.getCallingUid()` 是否等于该 UID，不等就回 `STATUS_AUTH_FAILED`；即使 Binder 被别的进程拿到也无法使用。
4. **HMAC-SHA256 双向握手**：服务端先发随机 nonce 和自己的 HMAC，Provider 验证服务端持有 token 后才回自己的 HMAC，并把 Binder 交给应用。Provider 被其他身份调用时，没有 token 也算不出证明。
5. **token 不是唯一门槛**：token 为 192 位随机值，保存在应用私有 `SharedPreferences`；启动命令中会带 token，shell 进程可从 argv 读到，但 UID 不符仍然会被 Binder 拒绝。

需要明确的残余风险：

- `AdbShellProvider` 是导出组件；虽然要求 `INTERACT_ACROSS_USERS_FULL`，但失去该权限或系统被改机后，暴露面会变大。HMAC 和 UID 校验是第二道边界。
- 如果应用自身 UID 已被攻破，或设备本身已被 Root/植入，以上边界不再成立；这时应视为整机失守。
- 启动命令只包含 token。不要把命令、截图或日志发到公开渠道；不用时在设置页停止服务端。
- `backup_rules.xml`（Android 11 及以下）和 `data_extraction_rules.xml`（Android 12+）已把 `shared_prefs/adb_shell_bridge.xml` 排除在云备份之外；发布构建仍建议关闭 `allowBackup` 或继续保持该排除项，避免凭据随备份带出。
- **debug 构建不构成安全边界**：`debug` 变体 `android:debuggable=true`，本地 adb shell 可用 `run-as com.android.taskmanager` 切到本应用 UID（已实测 uid=10431），从而满足服务端的 UID 校验，并可读取应用私有目录里的 token。debug APK 仅用于开发，不能作为发布包分发；发布必须使用 `debuggable=false` 的 release 构建，并限制 adb 访问。

#### Manifest 暴露面

| 组件 | exported | 保护 |
|---|---|---|
| `MainActivity` | true | 唯一 launcher 入口；只处理导航类 extras（起始页、强制普通窗口、打开设置），不执行提权命令 |
| `UIService` | false | 仅本应用可启动/绑定 |
| `BootReceiver` | true | 只监听系统 `BOOT_COMPLETED`（受系统保护）；仅在「开机自启动」开启时后台拉起 `UIService`，不启动界面 |
| `AndroidService` | false | 仅本应用可绑定 |
| `LinuxService` | false | 仅本应用可绑定 |
| `A11yTopWindowService` | true | 受 `BIND_ACCESSIBILITY_SERVICE` 保护，只有系统能绑定；`canRetrieveWindowContent=false` |
| `ShizukuProvider` | true | 受 `INTERACT_ACROSS_USERS_FULL` 保护，普通应用无权访问 |
| `FileProvider` | false | 仅对单次 Intent 拿到读权限的应用开放，不做全局可读 |

没有导出广播接收器、命令 Provider 或深层链接入口。

#### Root 能力边界

应用取得 Root 后可以执行的操作包括：

- 读取 `/proc`、`/sys`、`/proc/iomem`、`/proc/kcore` 等内核数据；
- 结束进程或进程树、调整 nice/CPU 亲和性；
- 读取调度状态、等待链；
- 把普通进程内存转储到共享存储的 `dump/<进程名>.DMP`；
- 把内核内存转储到 `/data/local/tmp/LiveKernelDumps/livedump.DMP`（完整 ELF core 或内核栈文本，重名自动编号，权限 `0600`）；
- 切换 SELinux 运行时模式；
- 通过 `appops` / `settings` 修改应用相关配置。

当前代码不包含分区、格式化、刷写系统镜像或写入永久系统分区的行为。普通进程转储写到 `/storage/emulated/<用户 id>/dump/`；内核转储刻意放在 `/data/local/tmp` 而不是共享存储，因为整机内核内存比单进程内存敏感得多，且文件权限为 `0600`。SELinux 模式切换是运行时操作，通常重启后恢复；部分 `appops` / `settings` 修改可能持久化。正常使用不会破坏系统，但 Root 本身是高权限能力，安全性取决于设备环境、授权对象和安装包来源，不能把它当成普通应用权限。

> **SELinux 警告**：禁用或宽容模式会放宽系统访问控制。完成调试或临时切换的操作后，应立即切回“强制”模式；若无法立即切换，至少重启设备。不要在日常使用中让设备长期停留在禁用/宽容模式，否则设备可能处于危险或不安全的环境。

建议：只安装自己构建或可信来源的包；不需要时撤销 Root/Shizuku 授权；ADB Shell 服务端用完即停；不要在不可信设备上长期保留高权限通道。

### 权限

| 权限 | 用途 |
|---|---|
| `SYSTEM_ALERT_WINDOW` | 普通悬浮窗置顶 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | `UIService` 常驻前台（targetSdk 34+ 要求声明类型） |
| `POST_NOTIFICATIONS` | 前台服务通知；Android 13+ 拒绝通知不影响服务本身 |
| `RECEIVE_BOOT_COMPLETED` | 开机后后台拉起 `UIService`，不启动界面 |
| `QUERY_ALL_PACKAGES` | 应用历史页列出全部已安装应用（含系统应用） |
| `PACKAGE_USAGE_STATS` | 应用历史页按 UID 统计网络流量，需通过 `appops` 授予 |
| `MANAGE_EXTERNAL_STORAGE` | 普通进程内存转储写入共享存储 `dump/`；只在普通权限后端写入被拒时引导授权。内核转储不走共享存储，不需要这个权限 |
| `moe.shizuku.manager.permission.API_V23` | Shizuku 通道，与 `ShizukuProvider` 配合使用 |

应用不申请 `INTERNET`；ADB Shell 使用本机 Binder/ContentProvider，不需要网络权限。

### 前置条件与使用

1. Android 7.0（API 24）及以上，`arm64-v8a` 或 `x86_64`。
2. 需要全量数据时，至少满足以下一条：
   - **Root**：设备已 Root，并允许本应用提权；应用通过 `su -c id` 探测，后端以 uid 0 运行；
   - **Shizuku**：安装 Shizuku，启动服务并在应用设置页授权；后端以 uid 2000 或 Shizuku 的 root 身份运行；
   - **ADB Shell**：在设置页打开「ADB Shell → 查看操作」，把启动服务端的命令复制到电脑执行。服务端是 App 自己 `classes.dex` 里的 Java 类，由 `adb shell` 通过 `app_process` 加载 `base.apk` 拉起，身份为 uid 2000；如果 adb 本身是 root，则为 uid 0。服务端通过 Binder 把控制接口交给应用并自己打开应用。
3. 三条都没有时，应用仍可运行，但只能读取应用自身 UID 可见的数据，多数字段显示 `-` 或“不支持”。
4. 打开应用后，在设置页确认身份状态，再进入性能、进程或详细信息页。

### 启用调试页

调试页默认隐藏，入口由应用外部私有目录里的一个标记文件控制：

1. 用任意文件管理器打开 `/storage/emulated/0/Android/data/com.android.taskmanager/files/`；
2. 在该目录下新建一个**文件名正好是 `Debug`、没有扩展名**的普通文件（区分大小写，不能写成 `Debug.txt`），内容留空即可；
3. 回到应用，导航中会出现“调试”入口；删除这个文件后入口消失，已停在调试页的界面会退回进程页。

Android 11 及以上的系统文件选择器可能限制浏览 `Android/data`。如果文件管理器看不到该目录，可以用 adb 完成同样的操作：

```bash
adb shell mkdir -p /storage/emulated/0/Android/data/com.android.taskmanager/files
adb shell touch /storage/emulated/0/Android/data/com.android.taskmanager/files/Debug
```

工作资料、多用户或外置存储的路径可能不同，以应用实际的外部私有目录为准。这个文件只是开关，不读取内容；不要把它当成配置文件。

### 构建

```bash
# 克隆（仓库所有者是 Qingysource，不是 Qingsource）
git clone https://github.com/Qingysource/Android-TaskManager.git
cd Android-TaskManager

# 命令行构建（--offline 需要本地已有依赖缓存）
gradlew.bat :app:assembleDebug --offline      # Windows
./gradlew    :app:assembleDebug --offline     # macOS / Linux

# 产物
# app/build/outputs/apk/debug/app-debug.apk

# 命令行构建完建议停止 daemon，避免下一次 Android Studio 构建无法启动子进程
gradlew.bat --stop
```

运行单元测试：

```bash
gradlew.bat :app:testDebugUnitTest
```

正式发布版（release）：

- `app/build.gradle.kts` 里有独立的 `release` 构建类型：`debuggable=false`、R8 全量优化；`app/proguard-rules.pro` 保留了 `app_process` 入口和 Shizuku 反射调用所需的类名。
- 签名材料不提交到仓库。在工程根目录放 `keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=release.jks
storePassword=你的密码
keyAlias=你的别名
keyPassword=你的密码
```

```bash
gradlew.bat :app:assembleRelease --offline
# 有 keystore.properties：app/build/outputs/apk/release/app-release.apk
# 没有签名文件：app-release-unsigned.apk（只能构建，不能直接安装/上架）
```

每次对外发布前请同步修改 `versionCode` 和 `versionName`；Android 不允许同一个 `versionCode` 重复上架。

修改 C 代码时的构建注意事项：

- CMake 直接把 ELF 输出到 `src/main/jniLibs/<abi>/`。`app/build.gradle.kts` 已把对应变体的 `buildCMake*` 注册为 `merge*JniLibFolders` 的前置任务，修复了此前 AGP 在构建早期快照旧目录、导致只改 C 时 APK 仍打入旧 ELF 的竞态。
- 直接使用 Gradle 正常构建即可，不再需要连续构建两次或手工删除 `app/build/intermediates/` 下的中间目录。
- 验证方式：比较 APK 内 `lib/<abi>/libtask_backend.so` 与 `jniLibs` 下同名文件的哈希。

如果 Android Studio 一键构建在 2–3 秒内失败，通常是 Gradle daemon 占用内存或 Compose 预览任务在配置阶段要求单元测试组件；相关配置已在 `app/build.gradle.kts` 中处理，命令行构建后执行 `gradlew.bat --stop` 即可。

### 目录

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt
│   └── Backend/
│       ├── main.c / Protocol.c/.h        # 入口、消息循环、协议编解码
│       ├── ProcessSnapshot.c/.h          # 进程快照与增量结算
│       ├── ProcessControl.c/.h           # 结束进程、优先级、亲和性、等待链、进程/内核转储
│       ├── DeviceSnapshot.c/.h           # 设备注册表与装配
│       ├── DeviceExtendedSnapshot.c/.h   # CPU 逐集群/逐核扩展
│       ├── NetworkDetailSnapshot.c/.h    # 网络扩展快照
│       ├── CPUDevice.c / CPUExtended.c / MemoryDevice.c
│       ├── DiskDevice.c / GPUDevice.c / NetworkDevice.c / SystemDevice.c
│       ├── SelinuxControl.c/.h
│       └── Header.h
├── java/com/android/taskmanager/
│   ├── MainActivity.kt                   # 单 Activity、导航、响应式布局、路由
│   ├── Interfaces.kt                     # 服务与页面接口定义
│   ├── AppStrings.kt                     # 非 Composable 层字符串入口
│   ├── data/                             # LinuxService、AndroidService、快照模型、协议解析
│   ├── manager/                          # PageManagers、DebugManager、各页状态
│   ├── service/                          # UIService、AdbShell、Shizuku、Root、设置、浮窗
│   └── ui/                               # Page / Table / Theme 与各页面
├── jniLibs/                              # CMake 产物 libtask_backend.so（构建产物，勿手改）
└── assets/CPUNAME.txt                    # CPU 型号名映射表
```

### 技术栈

| 项 | 版本 / 说明 |
|---|---|
| 语言 | Kotlin 2.2.10 + C11 |
| UI | Jetpack Compose（BOM 2026.02.01）、Material 3、Material Icons Extended |
| 构建 | AGP 9.5.1，compileSdk / targetSdk 37，minSdk 24 |
| ABI | `arm64-v8a` + `x86_64` |
| 后端 | CMake 3.22，`-Os -g0 -Wl,--gc-sections`，零第三方依赖 |
| 提权 | Root（`su -c id` 探测，带超时）、Shizuku 13.1.5、ADB Shell 本机 Binder/ContentProvider 通道 |
| 发布 | R8 全量优化开启；签名通过可选的 `keystore.properties` 配置；不要设置 `packageScope`，它会启用实验性的 gradual shrinking |

### 后续工作

- 详细信息表在大进程数下的虚拟化渲染（`LazyColumn` + 稳定行模型）。
- 应用历史与启动应用的网络、耗电统计细化。
- 更多设备类型（传感器、电池、温控）。
- 进程页与网络详情页的刷新开销继续收敛。

---

## English Version

Android 7.0 (API 24) and above device monitor and process manager. The UI is Jetpack Compose (Material 3); data comes from a standalone C backend that reads `/proc`, `/sys`, `/proc/iomem` and related kernel interfaces instead of relying only on `ActivityManager` summaries.

The app supports three privilege channels: Root, Shizuku and ADB Shell. Without any of them it still runs, but only sees data visible to its own UID.

The app does not request the `INTERNET` permission. ADB Shell uses only an on-device Binder/ContentProvider channel, with no listening network sockets, and data never leaves the device.

Current stable release: **v1.0.0**. See [Releases](https://github.com/Qingysource/Android-TaskManager/releases/latest) for downloads and release notes.

#### v1.0.0 highlights

- Expanded MediaTek support: additional CPU model mappings, more robust CPU vendor and model detection, a MediaTek DRAM capacity fallback, validation of ARM Mali GPU model strings and consistent Imagination PowerVR fallback naming.
- Fixed cross-talk in network throughput caused by a shared baseline: every network channel now keeps its own sampling baseline. Global IPv6 address details are also handled correctly.
- Reduced repeated string allocation across the Kotlin/C boundary and on performance screens, and trimmed temporary-object overhead in refresh paths.
- Fixed the native-library race in incremental builds: Gradle now waits for the matching CMake variant build before merging JNI libraries, so building twice is no longer necessary.
- Removed the experimental TCP direct channel that triggered USB debugging authorization prompts. ADB Shell keeps its original Binder/ContentProvider implementation.
- Published as a properly signed release build (`debuggable=false`, full R8 optimization). Debug and release builds use different signing keys; back up any app data before switching.
- Verified on a MediaTek Dimensity 8400 / ARM Mali-G720 MC7 / Android 17 device. Debug builds covered the CPU, GPU, memory and network screens with live backend checks; the signed release APK was installed and checked for launch, Shizuku backend startup and live performance-screen rendering.

### Feature status

All navigation pages are wired to data; there are no placeholder pages.

| Page | Status | Current capabilities |
|---|---|---|
| Performance | Implemented | CPU, memory, disk, WLAN, mobile data, Ethernet/VPN and GPU stats, charts and details; multiple instances for disks, NICs and GPUs |
| Processes | Implemented | Lightweight snapshot of name, state, CPU, memory and I/O bytes; search, sort, end a PID or a whole package; selecting `kthreadd` creates a live kernel memory dump |
| Details | Implemented | 43-column process table; column visibility, sorting, row selection, end task, properties, wait chain and memory dump entry points; `kthreadd` gets the live kernel dump submenu |
| App History | Implemented | Per-app history, open/switch app, per-UID network traffic |
| Startup Apps | Implemented | Enable/disable boot components, properties, online search; local overlay avoids stale `PackageManager` cache |
| Users | Implemented | System users and their processes; switch, disconnect, manage accounts, open file location |
| Services | Implemented | System service list; start, stop, restart, jump to hosting process |
| Settings | Implemented | Theme, dynamic color, start page, refresh rate, utilization precision, window/always-on-top, memory dump (including live kernel dump options), identity channels, SELinux mode, reset |
| Debug | Implemented | Full device snapshot dump, copy, injected empty devices for layout testing |

Always-on-top has two paths with the same UI:

1. Overlay window using `SYSTEM_ALERT_WINDOW`, granted in system settings;
2. Accessibility overlay using `TYPE_ACCESSIBILITY_OVERLAY`, enabled from Settings.

`UIService` is a foreground data hub. The UI is a view of it; the service survives the activity, is recreated if killed, and owns the overlay.

On boot, `BootReceiver` receives `BOOT_COMPLETED` and starts `UIService` with `startForegroundService`; it never starts `MainActivity`. This is off by default and can be enabled under “Boot autostart” below “Background statistics” in Settings; when off, the boot broadcast does not start the service; the receiver logs and returns normally, then checks again after a short delay: if the user has opened the UI or the service is already running it leaves the process alone, otherwise it ends the idle process so it cannot linger in the background. Do not kill the process inside `onReceive`: the broadcast has not been marked delivered yet, so the system retries it; a later icon launch can then have the pending boot broadcast kill the freshly started process, producing a gray-screen loop. Once started, the service restores the last identity, requests Shizuku / Root again, then starts `AndroidService` / `LinuxService` and begins sampling. It does not recreate the accessibility overlay while running headless; overlay behavior resumes after the user opens the UI.

### How it works

#### Why the backend is not a JNI library

`libtask_backend.so` looks like a shared library, but it is started as a normal ELF process by `/system/bin/linker64`, not loaded with `System.loadLibrary()`:

```text
Kotlin LinuxService  --stdin/stdout-->  libtask_backend.so
```

The reason is that readable data depends on the process UID. JNI code always runs as the app UID; a standalone process can run as uid 0 (Root), uid 2000 (Shell), or the app UID, depending on the user's channel. The C code does not need to know where the privilege came from.

#### Protocol

Kotlin writes one request line; C replies line by line:

```text
REQ <seq> <typeCode> <mask> [arg]
PKG <seq> <typeCode> <mask> <status> <count>
P <pid> <fields...>        process row
I <key=value...>           device info / result
D <id=... type=...>        device header
F <key=value>              device field
```

Request types:

| typeCode | Name | Purpose |
|---|---|---|
| 1 | `QUERY_PROCESS` | Process snapshot by field mask |
| 2 | `QUERY_INFO` | Protocol version, field count, supported masks, own uid |
| 3 | `CONTROL` | Kill process/tree, priority, affinity, wait chain, process/kernel memory dump, SELinux mode |
| 4 | `PING` | Heartbeat |
| 5 | `DEVICE_SNAPSHOT` | Whole-device snapshot (CPU/memory/disk/NIC/GPU) |
| 6 | `DEVICE_EXTENDED_SNAPSHOT` | CPU per-cluster/per-core extended data |
| 7 | `PROCESS_OVERVIEW` | Lightweight process page snapshot |
| 8 | `DEVICE_NETWORK_DETAIL` | Frequency band and negotiated rate for the network page; shares the same background cache as the base snapshot |

Protocol version is 3; backend implementation version is 9. Missing fields carry a status (`UNSUPPORTED`, `ACCESS_DENIED`, `NOT_AVAILABLE`, `READ_FAILED`, `NO_BASELINE`, `TRUNCATED`); Kotlin decides whether to show `-` or "not supported" and never turns a read failure into 0.

Wireless slow fields (SSID, 802.11 generation, signal, frequency band, negotiated rate) are polled by a background thread inside `NetworkDevice.c`; both the base snapshot and the network-detail snapshot read the same cache, and external commands never run on the device-snapshot request path. If the cache is not ready or has not been updated for five seconds, the field returns `NO_BASELINE`. Disk read/write rates are sampled every 250 ms by a background thread in `DiskDevice.c`, and snapshots only query the cache.

Wireless queries now use the in-process nl80211 implementation in `Backend/iw.c` instead of `popen("iw ...")`: `NL80211_CMD_GET_INTERFACE` supplies SSID / frequency / interface type, while a `NL80211_CMD_GET_STATION` dump supplies signal dBm and tx/rx negotiated rates. The `EHT / HE / VHT / HT` attributes under `NL80211_RATE_INFO` map directly to 802.11be / ax / ac / n, so no English iw output is parsed. The implementation follows the read-only paths in AOSP `external/iw` (`https://android.googlesource.com/platform/external/iw/`: `link.c`, `station.c`, `interface.c`, `parse_bitrate()`); `scan`, `connect`, `disconnect`, mesh and vendor-private commands are not ported. Under a normal app identity the kernel may still return `EPERM` for `GET_STATION`; in that case `cmd wifi status` and `/proc/net/wireless` remain as two fallbacks. Signal strength has its own 250 ms cache; slow fields still refresh once per second.

#### Device model

Device snapshots are modeled per instance, not as flat global fields. Each instance has a stable id (`cpu0`, `disk1`, `network0`); multiple instances of the same type are distinguished by id. The per-type instance index fields match the D-line id suffix.

#### Live kernel memory dump

This entry exists only for the kernel thread `kthreadd` (PID 2, displayed as `[kthreadd]` following the `ps` convention). Long-pressing that row on the Processes page, or opening its menu on Details, turns “Create memory dump file (L)” into an arrowed “Create live kernel memory dump file (L)”. The submenu mirrors Windows Task Manager:

- **Complete live kernel memory dump (F)**: opens `/proc/kcore`, validates the ELF64 header and program headers, and rewrites the kernel memory into a compact ELF core by PT_LOAD segment. The result is still readable by `gdb` / `crash` / `readelf` through `p_vaddr`, without writing kcore's multi-terabyte file offsets to disk. User-address low segments are skipped by default; enabling “Capture user pages” in Settings keeps them when the kernel actually exposes them.
- **Kernel stack memory dump (K)**: walks `/proc/<pid>/task/<tid>/stack` for the whole machine and writes readable kernel thread stacks plus `comm` as titled text. It is small and answers “who is waiting for what”; limits are 64 MiB and 65,536 threads.
- **Change memory dump settings (S)**: jumps to the “Live kernel memory dump options” group in Settings and expands it. It currently has two switches: “Abort if memory is insufficient” and “Capture user pages”.

Kernel dumps never go to shared storage. The fixed output path is:

```text
/data/local/tmp/LiveKernelDumps/livedump.DMP
```

If the name already exists, the backend follows the Windows convention and creates `livedump (2).DMP`, `livedump (3).DMP`, with mode `0600`. Normal process dumps still go to `dump/<process name>.DMP` on shared storage and overwrite a same-named file.

Full mode checks `MemAvailable` and free space on the target filesystem first; with “Abort if memory is insufficient” enabled, less than 256 MB available refuses to start. If the kernel does not expose `/proc/kcore`, the ELF header is invalid, permission is denied, or no segment can be read, the UI reports “The current kernel does not support live kernel memory dumps” instead of turning an errno into a fake success.

Whether it completes depends on the kernel and the current identity: `/proc/kcore` usually needs Root, and some kernels restrict it through SELinux or build configuration; an unauthorized ADB Shell (uid 2000) fails as well. The feature is read-only and does not modify kernel memory.

### Architecture and module responsibilities

```mermaid
flowchart TB
  UI["UI layer<br/>MainActivity / ui/*<br/>rendering and interaction only"]
  MGR["Page managers<br/>manager/*<br/>selection, columns, filtering, sorting, caches"]
  HUB["UIService<br/>foreground data hub<br/>polling, snapshot publishing, overlay"]
  DATA["Data layer<br/>LinuxService / AndroidService<br/>process management, protocol parsing, system data"]
  CH{"Privilege channel"}
  ROOT["Root<br/>uid 0"]
  SHIZUKU["Shizuku<br/>uid 2000 or 0"]
  ADB["ADB Shell server<br/>uid 2000 or 0"]
  APP["App UID<br/>restricted view"]
  ELF["libtask_backend.so<br/>standalone ELF process<br/>request/response loop"]

  UI --> MGR --> HUB --> DATA --> CH
  CH --> ROOT
  CH --> SHIZUKU
  CH --> ADB
  CH --> APP
  ROOT --> ELF
  SHIZUKU --> ELF
  ADB --> ELF
  APP --> ELF
  ELF -->|"P / I / D / F lines"| DATA
```

- **UI layer**: Compose pages and shared table components; it renders data and does not spawn the backend or read `/proc` directly.
- **Page managers**: turn raw `UIService` snapshots into rows, columns, sort order and selection; state survives rotation, overlays and page switches.
- **UIService**: app-level data hub; polling cadence, snapshot publishing, identity state, foreground notification, overlay and accessibility overlay. `exported=false`.
- **data layer**: `LinuxService` owns the ELF process and protocol; `AndroidService` handles package attribution, usage stats, users and system services.
- **service layer**: Shizuku/Root/ADB Shell credential channels, settings persistence, overlay/accessibility window, notification bridge.
- **cpp/Backend**: collection modules by device type. `ProcessSnapshot` handles process snapshots and delta accounting, `ProcessControl` handles control actions, `DeviceSnapshot` handles device registration/assembly, `NetworkDetailSnapshot` handles the network extended snapshot.
- **app/src/main/java/com/android/taskmanager/service/AdbShellServer.java**: ADB Shell control plane compiled into the app's own `classes.dex`, started by `adb shell` through `app_process` loading `base.apk`; handles Binder delivery, HMAC handshake, UID checks and child-process proxying. It does not link against `Backend`.

### Communication and security boundaries

#### Network behavior

- The app does not access the internet, connect to any remote server, or include ads, analytics, telemetry, crash reporting, remote configuration or online update checks.
- The app makes no network requests. The ADB Shell channel runs over local Binder; the Java service started by `adb shell` hands its Binder to the app through a ContentProvider, with no TCP, Unix socket or fixed port, and traffic never leaves the device.
- Process, device and settings data are collected and processed locally; the app does not upload, sync or share them.
- The manifest does not request the `INTERNET` permission. The app has no network capability and performs no external communication.

#### Kotlin and the C backend

- `LinuxService` starts the ELF and communicates only through the process `stdin` / `stdout`; this data plane has no TCP, UDP, Unix domain socket, Binder or AIDL interface.
- `LinuxService` is `exported=false`. Other apps cannot bind it or send requests; the pipes exist only between this app and its child process.
- The ELF lives in the app-private `nativeLibraryDir`. Other apps cannot read or execute it; even if copied, it runs under their own UID and does not inherit this app's Root/Shizuku identity.

#### ADB Shell channel

ADB Shell is a local channel explicitly started by the user through `adb`:

```text
PC adb shell
  └─ app_process <base.apk> com.android.taskmanager.service.AdbShellServer <token>
       ├─ starts the Java service as uid 2000 / 0
       ├─ am start <packageName>/.MainActivity
       └─ getContentProviderExternal(<packageName>.adb_shell) → IContentProvider.call("sendBinder")
App process ──AdbShellProvider──> stores Binder ──IBinder.transact──> Java service ──ProcessBuilder──> target command
```

The start command only brings up the service. The service then proves possession of the token with HMAC in both directions and hands its Binder to the app; after that every operation is a Binder transaction. The service is a class in the app's own `classes.dex`; `app_process` loads `base.apk` directly, with no separate `server.dex`, native ELF, LocalSocket or fixed port. Reinstalling the app does not replace an already-running server process; after changing server logic, stop the old server in Settings before running the new command, whose `base.apk` path will point at the new install.

It is the only privileged local IPC entry in the project and is constrained as follows:

1. **No network path**: only Binder and a ContentProvider are used; nothing listens on TCP/UDP and no `INTERNET` permission is needed. It cannot be reached from the LAN or the public network.
2. **Permission-protected provider**: `AdbShellProvider` is exported but requires `android.permission.INTERACT_ACROSS_USERS_FULL`; ordinary apps lack it, so only shell/root system identities can call it.
3. **Caller UID check**: the service resolves the package name from the manifest of the APK named by `CLASSPATH`, then looks up the app UID through `PackageManager`; `onTransact` compares `Binder.getCallingUid()` with that UID and returns `STATUS_AUTH_FAILED` on mismatch. A Binder leaked to another process is therefore unusable.
4. **HMAC-SHA256 handshake**: the service sends a random nonce and its HMAC; the provider verifies the server holds the token before returning its own HMAC and attaching the Binder.
5. **Token is not the only gate**: the 192-bit token lives in app-private `SharedPreferences`. It is visible in the start command's argv, but a mismatched UID is still rejected by the Binder.

Residual risks:

- `AdbShellProvider` is an exported component. Although it requires `INTERACT_ACROSS_USERS_FULL`, losing that permission or running on a modified system widens the exposure. HMAC and the UID check are the second boundary.
- If the app's own UID is compromised, or the device is already rooted/tampered with, these boundaries no longer hold; treat the device as compromised.
- The start command contains only the token. Do not publish commands, screenshots or logs; stop the server from Settings when not needed.
- `backup_rules.xml` (Android 11 and below) and `data_extraction_rules.xml` (Android 12+) now exclude `shared_prefs/adb_shell_bridge.xml` from cloud backup. Release builds should still disable `allowBackup` or keep that exclusion so the credential cannot leave through backup.
- **Debug builds are not a security boundary**: the `debug` variant is `android:debuggable=true`, and a local adb shell can use `run-as com.android.taskmanager` to switch to the app UID (measured uid=10431), satisfying the server's UID check and reading the app-private token. Debug APKs are for development only and must not be distributed; releases must be non-debuggable and adb access should be restricted.

#### Manifest surface

| Component | exported | Protection |
|---|---|---|
| `MainActivity` | true | Only launcher entry; handles navigation extras (start page, force-normal window, open settings), never executes privileged commands |
| `UIService` | false | Only this app can start/bind |
| `BootReceiver` | true | Only receives the system `BOOT_COMPLETED` broadcast; starts `UIService` headlessly only when “Boot autostart” is enabled |
| `AndroidService` | false | Only this app can bind |
| `LinuxService` | false | Only this app can bind |
| `A11yTopWindowService` | true | Protected by `BIND_ACCESSIBILITY_SERVICE`; only the system can bind; `canRetrieveWindowContent=false` |
| `ShizukuProvider` | true | Protected by `INTERACT_ACROSS_USERS_FULL`; normal apps have no access |
| `FileProvider` | false | Grants read access per Intent only, not global readability |

There are no exported broadcast receivers, command providers or deep-link entry points.

#### Root capability boundary

With Root, the app can:

- read `/proc`, `/sys`, `/proc/iomem`, `/proc/kcore` and related kernel data;
- kill processes or process trees, adjust nice/CPU affinity;
- read scheduler state and wait chains;
- dump normal process memory to `dump/<process name>.DMP` on shared storage;
- dump kernel memory to `/data/local/tmp/LiveKernelDumps/livedump.DMP` (a full ELF core or kernel-stack text, automatically numbered on collision, mode `0600`);
- switch the SELinux runtime mode;
- modify app-related configuration through `appops` / `settings`.

The current code does not partition, format, flash system images, or write to permanent system partitions. Normal process dumps go to `/storage/emulated/<user id>/dump/`; kernel dumps deliberately live in `/data/local/tmp` rather than shared storage, because whole-kernel memory is far more sensitive than one process, and the file mode is `0600`. SELinux mode changes are runtime operations and normally reset after reboot; some `appops` / `settings` changes may persist. Normal use does not damage the system, but Root is inherently a high-privilege capability. Safety depends on the device environment, what is authorized, and where the APK came from; it is not equivalent to a normal app permission.

> **SELinux warning**: Disabled or permissive mode weakens system access control. After finishing the debug or temporary operation, switch back to enforced mode immediately; if that is not possible, reboot the device. Do not leave the device in disabled/permissive mode during normal use, or it may be in a dangerous or insecure state.

Recommendations: install only your own build or a trusted source; revoke Root/Shizuku grants when not needed; stop the ADB Shell server after use; do not keep privileged channels on untrusted devices.

### Permissions

| Permission | Purpose |
|---|---|
| `SYSTEM_ALERT_WINDOW` | Normal overlay window |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | `UIService` foreground hub (type required on targetSdk 34+) |
| `POST_NOTIFICATIONS` | Foreground-service notification; denial does not stop the service |
| `RECEIVE_BOOT_COMPLETED` | Starts `UIService` headlessly after boot |
| `QUERY_ALL_PACKAGES` | App History lists every installed package, including system apps |
| `PACKAGE_USAGE_STATS` | Per-UID network traffic in App History, granted through `appops` |
| `MANAGE_EXTERNAL_STORAGE` | Normal process dumps to shared-storage `dump/`; requested only when the normal-privilege backend gets `EACCES`. Kernel dumps do not use shared storage and do not need it |
| `moe.shizuku.manager.permission.API_V23` | Shizuku channel, together with `ShizukuProvider` |

The app does not request `INTERNET`; ADB Shell uses local Binder and needs no network permission.

### Prerequisites and usage

1. Android 7.0 (API 24) or newer, `arm64-v8a` or `x86_64`.
2. For the full dataset, at least one of:
   - **Root**: device rooted and the app allowed to elevate; the app probes `su -c id` and runs the backend as uid 0;
   - **Shizuku**: install Shizuku, start its service, then grant permission in Settings; the backend runs as uid 2000 or Shizuku's root identity;
   - **ADB Shell**: open Settings → ADB Shell → View steps, copy the service start command and run it on a computer. The server is a Java class in the app's own `classes.dex`, started by `adb shell` through `app_process` loading `base.apk` as uid 2000, or uid 0 if adb itself is root. The service hands its Binder to the app and opens the app itself.
3. Without any channel the app still runs, but only sees data visible to its own UID; most fields show `-` or "not supported".
4. Open the app, confirm the identity state in Settings, then use Performance, Processes or Details.

### Enabling the Debug page

The Debug page is hidden by default; its entry is controlled by a marker file in the app's external private directory:

1. Open `/storage/emulated/0/Android/data/com.android.taskmanager/files/` with any file manager;
2. Create a normal file named exactly `Debug`, with no extension (case-sensitive; not `Debug.txt`). Empty content is fine;
3. Return to the app; a Debug entry appears in navigation. Delete the file and the entry disappears; an open Debug page falls back to Processes.

Android 11+ system file pickers may restrict browsing `Android/data`. If the file manager cannot see that directory, use adb:

```bash
adb shell mkdir -p /storage/emulated/0/Android/data/com.android.taskmanager/files
adb shell touch /storage/emulated/0/Android/data/com.android.taskmanager/files/Debug
```

Work profiles, multi-user devices or different external-storage mounts may use another path; use the app's actual external private directory. The file is only a switch, not a configuration file.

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

# Stop the daemon after a CLI build to avoid the next Android Studio build failing to spawn tools
gradlew.bat --stop
```

Run unit tests:

```bash
gradlew.bat :app:testDebugUnitTest
```

Release build:

- `app/build.gradle.kts` defines a separate `release` build type: `debuggable=false` and full R8 optimization. `app/proguard-rules.pro` keeps the `app_process` entry classes and the Shizuku classes reached through reflection.
- Signing material is never committed. Put `keystore.properties` in the project root (already ignored by `.gitignore`):

```properties
storeFile=release.jks
storePassword=your-password
keyAlias=your-alias
keyPassword=your-password
```

```bash
gradlew.bat :app:assembleRelease --offline
# With keystore.properties: app/build/outputs/apk/release/app-release.apk
# Without it: app-release-unsigned.apk (builds, but cannot be installed or published)
```

Bump `versionCode` and `versionName` before every public release; the same `versionCode` cannot be uploaded twice.

Notes for C changes:

- CMake writes the ELF directly into `src/main/jniLibs/<abi>/`. `app/build.gradle.kts` registers the matching `buildCMake*` task as a prerequisite of `merge*JniLibFolders`, fixing the race where AGP snapshotted the folder before CMake refreshed it and a C-only change shipped the previous ELF.
- A normal Gradle build (including incremental builds) is sufficient; building twice or deleting intermediate directories under `app/build/intermediates/` is no longer required.
- Verify by comparing the hash of `lib/<abi>/libtask_backend.so` inside the APK with the file under `jniLibs`.

If Android Studio's Build fails after 2–3 seconds, the usual causes are the Gradle daemon consuming memory or the Compose preview task requiring a unit-test component at configuration time. The relevant settings are already handled in `app/build.gradle.kts`; run `gradlew.bat --stop` after CLI builds.

### Layout

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt
│   └── Backend/
│       ├── main.c / Protocol.c/.h        # entry, message loop, protocol codec
│       ├── ProcessSnapshot.c/.h          # process snapshot and delta accounting
│       ├── ProcessControl.c/.h           # kill, priority, affinity, wait chain, process/kernel dump
│       ├── DeviceSnapshot.c/.h           # device registry and assembly
│       ├── DeviceExtendedSnapshot.c/.h   # CPU per-cluster/per-core
│       ├── NetworkDetailSnapshot.c/.h    # network extended snapshot
│       ├── CPUDevice.c / CPUExtended.c / MemoryDevice.c
│       ├── DiskDevice.c / GPUDevice.c / NetworkDevice.c / SystemDevice.c
│       ├── SelinuxControl.c/.h
│       └── Header.h
├── java/com/android/taskmanager/
│   ├── MainActivity.kt                   # single activity, navigation, responsive layout, routing
│   ├── Interfaces.kt                     # service and page interfaces
│   ├── AppStrings.kt                     # string access outside composables
│   ├── data/                             # LinuxService, AndroidService, snapshot models, protocol parsing
│   ├── manager/                          # PageManagers, DebugManager, page state
│   ├── service/                          # UIService, AdbShell, Shizuku, Root, settings, overlay
│   └── ui/                               # Page / Table / Theme and screens
├── jniLibs/                              # CMake output libtask_backend.so (build artifact, do not edit)
└── assets/CPUNAME.txt                    # CPU model-name table
```

### Tech stack

| Item | Version / notes |
|---|---|
| Languages | Kotlin 2.2.10 + C11 |
| UI | Jetpack Compose (BOM 2026.02.01), Material 3, Material Icons Extended |
| Build | AGP 9.5.1, compileSdk / targetSdk 37, minSdk 24 |
| ABIs | `arm64-v8a` + `x86_64` |
| Backend | CMake 3.22, `-Os -g0 -Wl,--gc-sections`, no third-party dependencies |
| Privilege | Root (`su -c id` probe with timeout), Shizuku 13.1.5, ADB Shell on-device Binder/ContentProvider channel |
| Release | R8 full optimization; optional signing via `keystore.properties`. Do not set `packageScope`, which enables experimental gradual shrinking |

### Roadmap

- Virtualized rendering for the Details table with large process counts (`LazyColumn` + stable rows).
- Richer network and power statistics for App History / Startup Apps.
- More device kinds (sensors, battery, thermal).
- Further reduce refresh overhead in Processes and network detail.

## 引用与开源许可 / References and open-source licenses

本项目使用或参考了以下开源项目。它们分别提供了运行时库、系统接口说明或开发资料；标注为运行时库的项目会随 APK 分发，AOSP 与 Linux 内核只作为接口和平台行为参考，JUnit/AndroidX Test 仅用于测试。

| 项目 | 用途 | 许可 |
|---|---|---|
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API)（`dev.rikka.shizuku:api/provider/aidl` 13.1.5） | 通过 Shizuku 服务启动远程进程、申请权限；本项目 Shizuku 通道的关键支持 | MIT |
| [Shizuku](https://github.com/RikkaApps/Shizuku)（可选外部应用，不随包分发） | 用户自行安装的提权服务；本项目仅通过其公开 API/Provider 调用，不重新分发其 APK 或资源 | Apache-2.0 |
| [AndroidX / Jetpack Compose](https://developer.android.com/jetpack/androidx)（Activity Compose、Compose UI、Material 3、Material Icons、Lifecycle） | 应用界面、生命周期与 Compose 运行时 | Apache-2.0 |
| [Kotlin](https://github.com/JetBrains/kotlin) 2.2.10 / [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) | 应用语言、协程与并发运行时 | Apache-2.0 |
| [Android Open Source Project](https://source.android.com/) | `app_process`、`ActivityManager`、`PackageManager`、`/proc` 访问方式等平台行为参考 | Apache-2.0（个别组件另有许可） |
| [Linux kernel](https://www.kernel.org/) | 运行时使用 `/proc`、`/sys` 等内核接口；不打包或分发内核代码 | GPL-2.0 |
| [JUnit 4](https://junit.org/junit4/) / [AndroidX Test](https://developer.android.com/training/testing) | 单元测试与仪器测试，仅测试使用，不进入发布 APK | EPL-1.0 / Apache-2.0 |

以上版权归各项目作者所有；完整许可文本、版权声明和 NOTICE 以其仓库为准，本表只用于归属说明。分发 APK 或修改版时，请保留对应的版权、许可与 NOTICE；本项目自身以 MIT 许可发布。

Root 通道不集成、也不依赖任何特定的 root 管理器。它只调用设备环境中已有的标准 `su` 命令获取 Linux root 身份；`su` 是否可用、如何授权由设备本身决定，本项目不随包分发 root 管理器。

除上表项目外，C 后端 `libtask_backend.so` 没有链接第三方库，只链接 Android 平台自带的 `libdl`；其余采集、协议、UI 和进程控制逻辑为本项目实现。Shizuku 是独立应用，需要用户自行安装；本项目只集成其客户端 API。

感谢上述项目的作者与维护者，特别是 Shizuku 作者 Rikka 对 Android 远程进程与权限通道的公开实现，以及 AndroidX、Kotlin 和 AOSP 社区提供的文档与运行时支持。

### 项目参与

本项目由项目参与者发起并维护。豆包（Doubao）作为 AI 协作开发者，参与了项目的架构设计、C 后端与 Kotlin/Compose 界面实现、调试排障、性能优化和文档编写。

### 维护与发布

- 小问题、细节修正和实现分歧：欢迎自行拉分支修复，或直接提交 Issue / 讨论提问，无需事先征得同意。
- 常规版本按年度节奏更新；日常小修不单独发版。
- 安全问题不受年度节奏限制，会优先修复并尽快发布安全更新。

### References and acknowledgements (English)

The project uses or references the open-source projects above. Shizuku API (MIT) provides the Shizuku remote-process and permission path; the optional Shizuku app itself is Apache-2.0 and is installed by the user, not redistributed with this project. AndroidX/Compose (Apache-2.0), Kotlin and kotlinx.coroutines (Apache-2.0) provide the UI and runtime; AOSP (Apache-2.0, with some components under other licenses) and the Linux kernel (GPL-2.0) are references for platform and `/proc` behavior, not bundled kernel code. JUnit 4 and AndroidX Test are test-only.

Copyrights remain with their respective authors; the full license texts, copyright notices and NOTICE files are in each upstream repository, and the table above is attribution only. When distributing the APK or a modified version, retain the corresponding copyright, license and NOTICE material. This project itself is released under MIT.

The Root channel does not integrate or depend on any specific root manager. It invokes the device's existing standard `su` to obtain Linux root identity; whether `su` exists and how it is authorized is determined by the device. No root manager is distributed with this project. Apart from the libraries listed above, the C backend `libtask_backend.so` links no third-party libraries; it only links the platform-provided `libdl`.

### Project participation

This project was initiated and maintained by the project participants. Doubao, as an AI collaborative developer, was involved in the project's architecture design, C backend and Kotlin/Compose interface implementation, debugging and troubleshooting, performance optimization, and documentation.
### Maintenance and releases

- For small issues, detail fixes and implementation disagreements, contributors are welcome to fork and fix them directly, or open an issue/discussion, without prior approval.
- Regular releases follow a yearly cadence; routine minor fixes are not necessarily released separately.
- Security issues are exempt from the yearly cadence and will be prioritized for fixing and security releases.

## License

MIT License — see [LICENSE](LICENSE).

---

## 商标与声明 / Trademarks and Disclaimer

本软件参考 Windows 任务管理器（Windows Task Manager）的设计理念与交互方式，但它是独立开发的开源项目，不是微软的软件，也不代表微软，与 Microsoft Corporation 没有隶属、背书或赞助关系。

Windows 是 Microsoft Corporation 的产品，也是其商标；Windows 任务管理器是 Microsoft 的 Windows 产品中的应用组件，不是本项目直接讨论或提供的产品。文中提及 Windows Task Manager 仅用于说明功能与设计参考；所有产品名称和商标归各自权利人所有。

This software is inspired by the design philosophy and interaction of Windows Task Manager, but it is an independent open-source project. It is not a Microsoft product, does not represent Microsoft, and is not affiliated with, endorsed by, or sponsored by Microsoft Corporation.

Windows is a product and trademark of Microsoft Corporation. Windows Task Manager is an application included in Microsoft's Windows product, not the product this project directly discusses or provides. References to Windows Task Manager are made solely to describe general functionality and design inspiration. All product names and trademarks belong to their respective owners.
