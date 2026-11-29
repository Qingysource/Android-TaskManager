/**
 * 服务页的数据模型。
 *
 * 一行 = 一个已经声明在 APK Manifest 里的 Service 组件（按当前 Android 用户）。
 * “是否正在运行”来自 AMS 的服务记录，缺失时用 [ServiceRow.running] = null 表示
 * “未知”，不能拿 false 冒充“已停止”；同理，运行期的前台 / Started / Bound
 * 状态取不到时也保持 null。
 */
package com.android.taskmanager.data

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
