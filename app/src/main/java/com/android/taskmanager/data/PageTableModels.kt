/**
 * 页面表格模型合集。
 *
 * 这里只放“一页一张表”的数据模型：
 * - 应用历史记录页：AppHistoryRow / AppHistoryTable；
 * - 启动应用页：StartupAppRow / StartupTrigger / StartupImpact / StartupAppTable；
 * - 服务页：ServiceControlAction / ServiceRow / ServicesTable。
 *
 * 进程页、性能页等更核心的模型仍留在各自文件；本文件不承担采集或解析。
 */
package com.android.taskmanager.data

// ============================================================
// 应用历史记录页
// ============================================================

/**
 * 「应用历史记录」页：一行一个已安装应用；系统应用是否显示由
 * `showAllProcessHistory` 设置决定。
 *
 * 口径（来自用户）：
 * - CPU 时间：同一软件包名下所有进程自本页开账以来的 CPU 增量之和（不是进程存活时长）；
 * - 按流量计费网络 = 移动网络下载 / 上载；不按流量计费网络 = Wi-Fi 下载 / 上载；
 * - 网络统计起点 = 本页开账（IPageDataApi.appHistoryBegin）。
 *
 * @param cpuTimeMillis 自开账以来该包全部进程的 CPU 增量累计（毫秒）；
 *                      [AppHistoryTable.cpuAvailable] 为 false 时不参与显示
 * @param mobileRxBytes 移动网络下载累计；null = 网络通道不可用（显示「—」）
 * @param mobileTxBytes 移动网络上载累计；null = 网络通道不可用
 * @param wifiRxBytes   Wi-Fi 下载累计；null = 网络通道不可用
 * @param wifiTxBytes   Wi-Fi 上载累计；null = 网络通道不可用
 * @param notificationCount 历史通知计数；Android 没有系统级历史通知计数器，
 *                      目前恒为 null（界面显示「—」，不伪造 0，也不为此加监听服务）
 * @param systemApp     是否系统应用（PackageManager 的 FLAG_SYSTEM）
 * @param running       当前是否有该包的进程在跑（仅用于排序提示，不影响数值）
 */
data class AppHistoryRow(
    val packageName: String,
    val label: String,
    val cpuTimeMillis: Long = 0L,
    val mobileRxBytes: Long? = null,
    val mobileTxBytes: Long? = null,
    val wifiRxBytes: Long? = null,
    val wifiTxBytes: Long? = null,
    val notificationCount: Long? = null,
    val systemApp: Boolean = false,
    val running: Boolean = false
)

/**
 * 「应用历史记录」页整张表。
 *
 * @param cpuAvailable      CPU 采集通道（Linux 后端）是否可用；false 时所有 CPU 格显示「—」
 * @param networkAvailable  网络计数通道（NetworkStatsManager，走提权 appop）是否可用；
 *                          false 时网络格全部显示「—」
 * @param networkSource     网络计数来源的一句话说明（调试 / 提示用）；空串 = 不显示
 * @param beginMs           本页开账时刻（wall clock ms）；顶部「自 … 以来」文案取这个时刻
 */
data class AppHistoryTable(
    val rows: List<AppHistoryRow> = emptyList(),
    val cpuAvailable: Boolean = false,
    val networkAvailable: Boolean = false,
    val networkSource: String = "",
    val refreshIntervalMs: Long = 0L,
    val beginMs: Long = 0L
)

// ============================================================
// 启动应用页
// ============================================================

/**
 * 启动应用页的一行：一个声明了开机广播接收器的包。
 *
 * @param packageName    包名（行身份）
 * @param label          应用显示名
 * @param publisher      签名证书 Subject 里的 O（组织）；没有 O 用 OU；再没有用 CN；都没有就是 "-"
 * @param enabled        这个包的启动接收器是否至少有一个处于启用状态
 * @param receiverCount  该包声明的 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED 接收器数量
 * @param systemApp      是否系统应用
 * @param impact         启动影响；Android 没有系统级启动耗时统计，启用时只能是"未计量"
 * @param triggers       这个包由哪些开机广播触发（BOOT / LOCKED_BOOT）
 * @param disabledAtMs   用户在本应用里禁用它的时刻；外部禁用或未知为 null
 * @param commandLine    当前正在运行的进程命令行（取自只含 CMDLINE 的进程快照）
 * @param running        当前是否有可识别的进程在运行；快照没取到为 null
 * @param uid            应用 uid；用于把进程快照里的进程归到这个包
 */
data class StartupAppRow(
    val packageName: String,
    val label: String,
    val publisher: String = "",
    val enabled: Boolean = true,
    val receiverCount: Int = 0,
    val systemApp: Boolean = false,
    val impact: StartupImpact = StartupImpact.UNMEASURED,
    val triggers: Set<StartupTrigger> = emptySet(),
    val disabledAtMs: Long? = null,
    val commandLine: String? = null,
    val running: Boolean? = null,
    val uid: Int = -1
)

/** 一个包声明开机接收器的广播类型。 */
enum class StartupTrigger {
    BOOT_COMPLETED,
    LOCKED_BOOT_COMPLETED
}

/** 启动影响。Android 没有可直接读取的启动耗时，所以不伪造高 / 中 / 低。 */
enum class StartupImpact {
    UNMEASURED,
    NONE
}

/**
 * 启动应用页整张表。
 *
 * @param bootUptimeMs 本次开机后已运行时长；页面右上角显示，系统不提供"上次 BIOS 用时"。
 */
data class StartupAppTable(
    val rows: List<StartupAppRow> = emptyList(),
    val bootUptimeMs: Long = 0L
)

// ============================================================
// 服务页
// ============================================================

/*
 * 服务页的数据模型。
 *
 * 一行 = 一个已经声明在 APK Manifest 里的 Service 组件（按当前 Android 用户）。
 * “是否正在运行”来自 AMS 的服务记录，缺失时用 ServiceRow.running = null 表示
 * “未知”，不能拿 false 冒充“已停止”；同理，运行期的前台 / Started / Bound
 * 状态取不到时也保持 null。
 */

/** 服务页顶栏动作。 */
enum class ServiceControlAction {
    START,
    STOP,
    RESTART
}

/**
 * 一个 Service 组件。
 *
 * @param serviceName 完整类名（`com.example/.DownloadService` 解析后的全名），启停命令用它。
 * @param displayName 表格“名称”列显示的服务短名。
 * @param appLabel    所属应用名；没有 service 描述时作为描述的兜底。
 * @param description 服务描述；没有声明描述时用 [appLabel]。
 * @param processName 声明/实际承载进程名。
 * @param pid         当前承载进程 PID；未运行 / 运行状态未知时为 null。
 * @param running     true = 正在运行，false = 已停止，null = 运行状态未知。
 * @param startRequested 是否被 startService() 启动；无运行记录时为 null。
 * @param bound       是否存在绑定；无运行记录时为 null。
 * @param foreground  是否前台服务；无运行记录时为 null。
 * @param isolated    是否声明为 isolatedProcess。
 * @param exported    是否允许其他应用调用。
 * @param enabled     组件（以及所属应用）是否启用。
 * @param systemApp   是否系统应用。
 * @param userId      Android 用户 ID。
 * @param uid         所属应用 uid。
 */
data class ServiceRow(
    val packageName: String,
    val serviceName: String,
    val displayName: String,
    val appLabel: String,
    val description: String,
    val userId: Int,
    val uid: Int,
    val processName: String,
    val pid: Int?,
    val running: Boolean?,
    val startRequested: Boolean?,
    val bound: Boolean?,
    val foreground: Boolean?,
    val isolated: Boolean,
    val exported: Boolean,
    val enabled: Boolean,
    val systemApp: Boolean,
    val permission: String?
) {

    /** 选择、排序、跨刷新比对用的稳定键。 */
    fun identity(): String = "$userId|$packageName|$serviceName"
}

/**
 * 服务页快照。
 *
 * @param rows              当前用户下所有声明的 Service。
 * @param runningAvailable  false = AMS 运行状态不可读，所有行的 running 都是 null。
 * @param inventoryAvailable false = PackageManager 都没读成功，rows 不作为“没有服务”解释。
 * @param currentUserId     当前 Android 用户。
 */
data class ServicesTable(
    val rows: List<ServiceRow> = emptyList(),
    val runningAvailable: Boolean = false,
    val inventoryAvailable: Boolean = true,
    val currentUserId: Int = 0
)
