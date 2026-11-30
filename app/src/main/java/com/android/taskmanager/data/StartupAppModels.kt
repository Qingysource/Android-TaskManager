package com.android.taskmanager.data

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
