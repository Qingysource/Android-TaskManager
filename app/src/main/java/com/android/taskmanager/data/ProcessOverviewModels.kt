/**
 * 进程页（ProcessScreen）的轻量快照模型。
 *
 * 与详细信息页的 [ProcessRow] 分开：进程页只保留表格要显示的字段。
 * Android 包的发布者由 AndroidService 补；命令行 / GPU / 隔离来自 Linux 快照。
 * 拿不到的字段保持 null，页面显示 `—`。
 */
package com.android.taskmanager.data

/** 进程页的四个分组。 */
enum class ProcessKind {
    /** 前台应用：普通用户应用 + 当前在前的系统应用；有 Activity RESUMED 且未 STOPPED。 */
    APPLICATION,

    /** 后台应用：有普通用户应用包归属，但当前没有前台 / 可见 Activity。 */
    BACKGROUND,

    /** Android Framework 托管的系统应用与框架进程；前台的系统应用临时提升到应用段。 */
    ANDROID,

    /** Linux 原生进程与内核线程。 */
    LINUX
}

/**
 * 进程页里的一行（单个进程）。
 *
 * 统计值用 null 表示"这一轮没有值"（首轮无基准 / 权限不够 / 字段没采），
 * 页面显示 `—`，绝不拿 0 冒充。
 *
 * 三个 percent 是 UIService 算好的真实占比，页面无论显示值还是百分比，
 * 填色都只认它们：
 * - [memoryPercent] 相对系统「已用内存」（性能页同一口径）。
 *   注意进程内存是 RSS，共享页会被每个进程各算一次，所以跨进程求和可能超过 100%；
 *   这是 RSS 的口径问题，不是分母用错。
 * - [diskPercent] 相对本帧全部进程的磁盘读写速率之和；
 * - [networkPercent] 相对本帧全部 UID 的网络速率之和；进程行没有网络值，通常为 null。
 */
data class ProcessOverviewProcess(
    val pid: Int,
    val startTicks: Long,
    val name: String,
    val state: String,
    val cpuPercent: Float?,
    val memoryBytes: Long?,
    val diskBytesPerSecond: Long?,
    /** 每进程没有独立网络计数；应用组这一层才有值，子进程这一格为 null。 */
    val networkBytesPerSecond: Long?,
    val oomScoreAdj: Int?,
    val packageName: String?,
    val uid: Int?,
    val memoryPercent: Float? = null,
    val diskPercent: Float? = null,
    val networkPercent: Float? = null,

    /** 应用签名证书里的发布者；纯 Linux 进程 / 读不到证书时为 null。 */
    val publisher: String? = null,

    /** `/proc/<pid>/cmdline` 的完整命令行；权限不够或内核线程为空时为 null。 */
    val commandLine: String? = null,

    /**
     * `/proc/<pid>/exe` 报出的可执行路径；内核线程、权限不够时为 null。
     *
     * 进程页的「打开文件位置」和详细信息页同一口径：原生进程打开这个路径，
     * `app_process*` / 转译壳则改开所属应用的 APK，不能把壳路径当成应用文件。
     */
    val executablePath: String? = null,

    /** 按进程 GPU 占用。当前后端没有这项数据，保留字段供以后接入。 */
    val gpuUsage: String? = null,

    /** GPU 引擎名（例如 `GPU 0 - 3D`）。没有按进程数据时为 null。 */
    val gpuEngine: String? = null,

    /** 电源使用情况。Android 没有按进程的功耗事实，通常为 null。 */
    val powerUsage: String? = null,

    /** 电源使用趋势。Android 没有按进程的功耗事实，通常为 null。 */
    val powerUsageTrend: String? = null,

    /** 隔离结论（例如 AndroidContainer）；未隔离或读不到时为 null。 */
    val isolation: String? = null
)

/**
 * 进程页的一组。
 *
 * 应用 / 后台进程 / Android 进程里能落到具体包的组都按**包**聚合，
 * [processes] 是同包全部进程；点组行展开的就是这份列表。
 * Android 里拿不到包归属的框架进程仍是一进程一组；Linux 始终不聚合。
 */
data class ProcessOverviewGroup(
    val key: String,
    val kind: ProcessKind,
    val title: String,
    val packageName: String?,
    val uid: Int?,
    val processes: List<ProcessOverviewProcess>,
    /** 组行显示的是整组合计；null 表示这一列本轮没有值。 */
    val totalCpuPercent: Float?,
    val totalMemoryBytes: Long?,
    val totalDiskBytesPerSecond: Long?,
    val totalNetworkBytesPerSecond: Long?,
    /** 与进程行同一套分母算出的组级占比，供显示与填色使用。 */
    val totalMemoryPercent: Float? = null,
    val totalDiskPercent: Float? = null,
    val totalNetworkPercent: Float? = null
) {
    val isExpandable: Boolean
        get() = processes.size > 1
}

/**
 * 进程页整张表的一帧。
 *
 * @param refreshIntervalMs UIService 建议的刷新间隔（0 = 设置里"已暂停"）
 * @param sampledAtMs 本帧采集时刻（elapsedRealtime），仅用于排查，不参与排序
 * @param systemUsedMemoryBytes 本帧采用的系统已用内存，单行 / 组行百分比的分母；null = 性能帧还没到
 * @param systemMemoryPercent 整机内存使用率（已用 / 总量，0..100），与性能页内存小图同一帧、同一口径；
 *        null = 性能帧缺已用或总量。表头“内存”汇总显示它，不再拿所有进程 RSS 相加。
 * @param totalDiskBytesPerSecond 本帧全部进程磁盘速率之和，磁盘百分比分母
 * @param totalNetworkBytesPerSecond 本帧全部 UID 网络速率之和，网络百分比分母
 */
data class ProcessOverviewTable(
    val groups: List<ProcessOverviewGroup> = emptyList(),
    val refreshIntervalMs: Long = 0L,
    val sampledAtMs: Long = 0L,
    val note: String = "",
    val systemUsedMemoryBytes: Long? = null,
    val systemMemoryPercent: Float? = null,
    val totalDiskBytesPerSecond: Long? = null,
    val totalNetworkBytesPerSecond: Long? = null
) {
    fun groupsOf(kind: ProcessKind): List<ProcessOverviewGroup> =
        groups.filter { it.kind == kind }
}

/**
 * 进程页数值 -> 百分比。
 *
 * 没有值、或分母本身缺失（性能帧还没到）返回 null，界面显示 `—`；
 * 分母是真实的 0（整列都没流量）时返回 0f，界面显示 `0.0%`。
 */
internal fun processResourcePercent(value: Long?, total: Long?): Float? {

    if (value == null || total == null) return null

    if (total <= 0L) return 0f

    return (value.toDouble() * 100.0 / total.toDouble()).toFloat()
}
