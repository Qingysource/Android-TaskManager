/**
 * ============================================================
 * 跨模块接口总表（项目内唯一的契约文件）
 * ============================================================
 *
 * 为什么单独一个文件，而不是塞进 MainActivity：
 * - MainActivity 只负责"装配"（启动服务、初始化权限通道、设置 Compose 内容），
 *   再把跨模块约定放进去，入口就同时承担导航与契约两种职责，谁调用谁更看不清；
 * - 契约集中在这里后，"一个模块能给另一个模块什么"一眼可查；
 * - 各模块文件只保留数据模型 + 实现，不再各自声明对外接口，
 *   也就不会出现"看起来像在改别人内部参数"的写法。
 *
 * 命名规范（强制）：
 *   接口名 = I + 归属模块（PascalCase） + 能力后缀
 *   - 归属模块取自"谁实现它"，与实现文件名对应（见下方对照）；
 *   - 缩写保持大写，例：IUI...；
 *   - 成员名不加前缀，保持动词开头（getX / isX / onX / submitX / toX / fromX）。
 *
 * 前缀对照（接口 -> 实现文件）：
 *   ISettingsApi          -> SettingsScreen.kt
 *   ISettingsChangeSink   -> UIService.kt
 *   IUIServiceApi         -> UIService.kt
 *   IShizukuApi           -> ShizukuManager.kt
 *   IRootApi              -> RootManager.kt
 *   ILinuxServiceApi      -> LinuxService.kt
 *   IUserCredentialApi    -> UIService.kt
 *
 * 非接口的自报表（页面 -> 状态）：
 *   PageState             -> 各 ui 页面文件自报（XxxPageState），MainActivity.kt 汇总路由
 *
 * 豁免（按约定不做 I 前缀改造，也不纳入上表）：
 * - UIService 调用 AndroidService / LinuxService 的两个特殊数据接口
 *   （GetDataFromAndroidF / GetDataFromLinux）。它们属于"外部服务主动提供"的口子，
 *   接入真实数据时整体替换，保持原名，避免和规范化后的接口混在一起。
 *
 * 新增接口的步骤：
 * 1. 在本文件声明 interface（I + 模块前缀 + 能力），注释写清用谁、谁实现、边界；
 * 2. 在归属模块文件里让实现类 `: 接口名`，被实现的成员加 override（不要再写默认参数）；
 * 3. 调用方只引用接口或实现对象，不要伸手进对方的内部字段。
 */
package com.android.taskmanager

import android.content.Context
import android.content.Intent
import com.android.taskmanager.service.ShizukuPermissionResult
import com.android.taskmanager.service.ShizukuStatus
import com.android.taskmanager.data.AppHistoryRow
import com.android.taskmanager.data.AppHistoryTable
import com.android.taskmanager.data.LinuxControlCode
import com.android.taskmanager.data.LinuxField
import com.android.taskmanager.data.LinuxPacket
import com.android.taskmanager.data.LinuxProtocol
import com.android.taskmanager.data.PerformanceSnapshot
import com.android.taskmanager.data.ProcessOverviewTable
import com.android.taskmanager.data.LinuxRequestType
import com.android.taskmanager.data.ProcessScope
import com.android.taskmanager.data.StartupAppTable
import com.android.taskmanager.data.ServiceControlAction
import com.android.taskmanager.data.ServicesTable
import kotlinx.coroutines.flow.StateFlow

// ============================================================
// 设置模块（实现：SettingsScreen.kt）
// ============================================================

/**
 * 设置模块对外的只读能力。
 *
 * 谁在调用：UIService（取默认值、按 key 保存、把已保存的值回填给设置页）。
 *
 * 边界：
 * - 只提供默认值、键名与序列化规则；
 * - 不读写磁盘（持久化在 UIService），不持有运行时状态（当前值在设置页）。
 */
interface ISettingsApi {

    /** 全部设置项的默认值快照。 */
    val defaultValues: SettingsValues

    /** 全部键名，按声明顺序。 */
    val keys: List<SettingKey>

    /** 查询单项默认值：String 型返 String，Boolean 型返 Boolean。 */
    fun defaultValueOf(key: SettingKey): Any

    /** 快照 -> "存储键 -> 值"，供持久化。 */
    fun toMap(values: SettingsValues): Map<String, Any>

    /** "存储键 -> 值" -> 快照，缺项 / 类型不符自动回落默认值。 */
    fun fromMap(saved: Map<String, Any?>): SettingsValues
}

/**
 * 设置变更的接收方。
 *
 * 谁实现：UIService（收到页面变更后落盘、并同步给其他使用该设置的页面）。
 *
 * 约定：设置页的 updateXxx() 统一调用本接口，不要绕过它直接改存储。
 * 状态：已由 UIService 实现；设置页的 updateXxx() 已统一接到 onSettingChanged。
 */
interface ISettingsChangeSink {

    /**
     * 单项设置发生变化。
     *
     * @param key 发生变化的设置项
     * @param value 新值（String 或 Boolean，按 [SettingKey] 对应类型取用）
     */
    fun onSettingChanged(key: SettingKey, value: Any)
}

// ============================================================
// UI 辅助服务（实现：UIService.kt）
// ============================================================

/**
 * 调试页「通知测试」的结果。
 *
 * 与普通业务结果一样只回文本：调试页不需要知道内部走了 root 还是 Shizuku，
 * 只需要看到最终是否入队、NMS 返回了什么、以及实际投递参数。
 */
data class UserNotificationTestResult(
    val ok: Boolean,
    val output: String
)

/**
 * UI 辅助服务对外能力。
 *
 * 谁在调用：设置页（反馈上报）、进程页 / 性能页（刷新调度）、全局设置生效逻辑。
 *
 * 状态：主体已由 UIService 实现（轮询、页面切换、设置生效等）；
 * submitFeedback() 仍是占位，固定返回 false，尚未接入真实上报通道。
 */
interface IUIServiceApi {

    /** 提交用户反馈，成功返回 true。 */
    fun submitFeedback(content: String): Boolean

    /** 启动定时刷新，进程页与性能页共用同一调度。 */
    fun startPolling(intervalMs: Long)

    /** 停止定时刷新。 */
    fun stopPolling()

    /**
     * 上报"当前前台是哪一页"（页名与 [SettingsCatalog.PAGES] 同一套文案）。
     *
     * 刷新调度只看这一页：只有前台页且它登记了 Linux 需求时，定时器才会真的去采快照；
     * 页切走之后即使定时器还在跑，也不会替后台页拉数据。
     * 主界面切页与浮窗切页签都要上报，否则服务侧无从知道谁在前台。
     */
    fun setActivePage(page: String)

    /**
     * 当前选中的是不是性能页。
     *
     * 只看页名，不卡界面是否在前台：后台只要停在性能页，图表量程就照常升降档。
     * 供性能管理器决定量程策略：选中时按历史峰值正常升降档；没选中时冻结量程、
     * 清掉升档标志，点照常入队但不换刻度。
     */
    fun performancePageSelected(): Boolean

    /**
     * 上报"主界面这个 Activity 是不是在前台"（MainActivity 的 onResume / onPause 调用）。
     *
     * 定时刷新驱动页面内容要同时满足两个条件：**在前台（或浮窗可见）** 且 **是被选中的那一页**。
     * 少了这一位，用户把应用退到后台、屏幕还亮着，定时器照样会替一个看不见的页拉数据。
     * 性能页是唯一豁免：它不受这两条约束（见 UIService.refreshActivePage 里的说明）。
     *
     * 名字**不能**叫 setForeground：android.app.Service 里有一个同签名的 final 方法
     * （API 34 起），重名会让 UIService 在类加载时直接 LinkageError，应用一启动就崩。
     */
    fun setAppForeground(foreground: Boolean)

    /** 运行时切换主题（"使用系统设置 / 浅色 / 深色"）。 */
    fun applyTheme(theme: String)

    // —— 设置中心：UIService 持有真值，页面按需读取 ——

    /** 设置是否已从磁盘加载并校验完成；true 时 [settings] 一定是有效值。 */
    val isSettingsReady: Boolean

    /** 当前生效的设置快照（未 ready 时返回默认值，永远不会返回 null）。 */
    fun settings(): SettingsValues

    /** 按 key 读单项当前值：String 型返 String，Boolean 型返 Boolean。 */
    fun settingOf(key: SettingKey): Any

    /** 已持久化的默认起始页名称（MainActivity 用它决定首屏）。 */
    fun startPage(): String

    // —— Linux 后端（ELF）通道：页面只能从这里间接用 ——
    //
    // 页面 / MainActivity 都不要再自己 ProcessBuilder 起进程：
    // 进程归 LinuxService 持有，本服务做转发，页面只读结果。
    // 约定：sendXxx 返回 false 表示"进程没在跑 / 管道已断"，页面据此提示而不是自行重试起进程。

    /** 启动 ELF 后端（幂等）。true = 进程已在跑。 */
    fun startLinuxBackend(): Boolean

    /** 停止 ELF 后端：走 v2 的 SHUTDOWN 控制包，超时再 destroy。 */
    fun stopLinuxBackend()

    /**
     * 给后端发一次 v2 心跳（`REQ <seq> 4 0x0`），确认"进程还在、管道没断"。
     *
     * 通道上只有 REQ / PKG 两种行，没有"自由发一条命令"的入口：
     * 页面想取什么数据，都必须先有协议里的 typeCode，
     * 否则就会绕开 seq 配对，把应答和别人的请求串在一起。
     *
     * @return true = 后端回了 OK 一个心跳包
     */
    fun pingLinuxSvc(): Boolean

    /** 后端的最近输出（命令回显 + 应答），未启动时返回状态文案而不是 null。 */
    fun linuxBackendOutput(): String

    /** 后端是否在跑。 */
    val isLinuxBackendRunning: Boolean

    /**
     * 后端是不是以提权身份在跑（Shizuku 或 root 都算）。
     *
     * false 也可能是"没运行"，配合 [isLinuxBackendRunning] 判断。
     */
    val isLinuxShellBackend: Boolean

    /** 后端身份说明文案（"shell（Shizuku）" / "root（su）" / "应用自身 UID" / "未启动"）。 */
    fun linuxBackendIdentity(): String

    /**
     * 重启 AndroidService（只这一条通道，不动 LinuxService）。
     *
     * 用途：切换用户身份后，AndroidService 里缓存的身份/自检结果是旧的，
     * 调试页要观察"换身份后它到底以什么在跑"就得把它按当前身份重新拉一遍。
     *
     * 实现约定：先从当前身份算出 privilegedMode，再 stop -> start（带同一参数）；
     * 异步执行，调用方不需要等结果，看上游输出框即可。
     */
    fun restartAndroidService()

    /**
     * 调试页：以 root 身份调用 NMS 的 enqueueNotificationWithTag，
     * 把通知投递到指定 Android 用户。
     *
     * 参数与 AOSP API 对齐：
     * - sourcePackage：通知归属包名（NMS 侧 pkg）
     * - title / content：通知标题与正文
     * - userId：目标 Android 用户（不是 Binder 调用者 UID）
     * - channelId：目标包在目标用户下的通知渠道；空串时自动探测第一个可用渠道
     *
     * 实现会在应用进程构造 Notification（Android 15 的 Notification 构造函数依赖
     * Application/DeviceConfig，root 的 app_process 里没有这些），再把 Parcel 字节
     * 交给 root helper 只做 Binder transact。
     */
    fun sendTestNotification(
        sourcePackage: String,
        title: String,
        content: String,
        userId: Int,
        channelId: String
    ): UserNotificationTestResult

    /**
     * [调试页专用] 在目标包 / 目标用户下强行创建通知渠道。
     *
     * - sourcePackage：渠道归属的目标包
     * - userId：目标 Android 用户
     * - channelId：渠道 ID（必填）
     * - channelName：渠道显示名称；空串时用“任务消息”
     *
     * 走 NMS 的 createNotificationChannelsForPackage(pkg, uid, channels)，
     * 调用者是 root（uid 0），因此能通过 enforceSystemOrSystemUI()，
     * 且渠道会建在目标包 / 目标用户的 uid 下。
     */
    fun createTestNotificationChannel(
        sourcePackage: String,
        userId: Int,
        channelId: String,
        channelName: String
    ): UserNotificationTestResult
}

// ============================================================
// Shizuku 权限通道（实现：ShizukuManager.kt）
// ============================================================

/**
 * Shizuku 提权通道的对外能力。
 *
 * 谁在调用：各功能页（判断能否读取受保护数据）、RootManager 的互补判断。
 *
 * 注意：页面不得绕过本接口直接调用 Shizuku 原始 API。
 */
interface IShizukuApi {

    /** UI 层订阅此状态即可获得最新 Shizuku 信息。 */
    val status: StateFlow<ShizukuStatus>

    /** 初始化：注册 Binder / 权限监听。 */
    fun initialize(context: Context)

    /** 主动刷新并返回当前状态。 */
    fun refreshStatus(): ShizukuStatus

    /** 检查自身授权状态。 */
    fun checkPermission(): ShizukuPermissionResult

    /**
     * 申请授权。返回 REQUESTED 仅代表请求已提交，
     * 真正的结果通过 callback 异步返回。
     */
    fun requestPermission(
        callback: ((ShizukuPermissionResult) -> Unit)? = null
    ): ShizukuPermissionResult

    /** 是否建议向用户展示权限申请说明（例如之前拒绝过）。 */
    fun shouldShowPermissionRationale(): Boolean

    /** Shizuku 服务 UID：0 = Root，2000 = Shell，-1 = 无法获取。 */
    fun getServerUid(): Int

    /** 当前 Shizuku 服务是否以 Root 身份运行。 */
    fun isRoot(): Boolean

    /** 当前 Shizuku 服务是否以 Shell 身份运行。 */
    fun isShell(): Boolean

    /**
     * 把 Shizuku 管理器应用拉到前台，让用户自己去"启动服务"。
     *
     * 为什么需要它：Shizuku 的服务端进程（shizuku_server）只能由用户在 Shizuku 应用里
     * （或通过 adb / 无线调试）启动，本应用**没有能力**替它启动。
     * 所以"没启动"这件事只能这样处理：检测到未运行 -> 打开 Shizuku -> 用户点启动 ->
     * 回来再请求权限。直接回一句"不可以"并不合格。
     *
     * @return true = 已经把 Shizuku 应用拉起来了；false = 没装 / 打不开
     */
    fun launchManagerApp(context: Context): Boolean

    /** 注销监听器（单例级释放，不要放进 Activity.onDestroy）。 */
    fun release()

    /**
     * 以 Shizuku 的身份（shell / root）启动一个外部进程。
     *
     * 为什么需要它：Linux ELF 后端要读别的应用的 /proc、cgroup 等，
     * 以应用自身 UID 起进程权限不够，必须让后端跑在 uid 2000（shell）或 0（root）下。
     *
     * 实现说明：Shizuku 13.x 把"起进程"收进了服务内部的 AIDL，公开的 Shizuku 类里
     * 只剩申请授权；本方法通过官方 aidl 构件里的 IShizukuService.newProcess 取远程进程，
     * 并以一个普通 [Process] 的形态返回（stdin / stdout / stderr / destroy 都可用）。
     *
     * @param command 完整命令行（第一个元素是可执行文件绝对路径，不经过 shell 解析）
     * @return null = 不可用（未授权 / 服务未运行 / 版本不匹配 / 服务拒绝）
     */
    fun newShellProcess(command: List<String>): Process?
}

// ============================================================
// Root 权限通道（实现：RootManager.kt）
// ============================================================

/**
 * Root 提权通道的对外能力。
 *
 * 与 [IShizukuApi] 是"二选一可用"的关系：
 * Root 可用 -> 用 Root；否则 Shizuku 已授权 -> 用 Shizuku；都不可用则禁用依赖页面。
 */
interface IRootApi {

    /** 初始化 Root 通道（检测 su、校验授权、缓存状态）。 */
    fun initialize(context: Context)

    /** 设备当前是否具备可用的 Root 权限。 */
    val isAvailable: Boolean

    /**
     * 申请 / 校验 Root 权限。
     *
     * 实现约定：探测 su 可能被系统弹窗拦住并一直等待，所以必须在后台线程做、
     * 超时就销毁进程按"无权限"处理；结果统一切回主线程后通过 callback 回传。
     *
     * @param onResult true = 确实拿到了 root（id 输出 uid=0）
     */
    fun requestRoot(onResult: (Boolean) -> Unit)

    /**
     * 以 root 身份启动一个外部进程（通过 `su -c`，stdio 正常转发）。
     *
     * 与 [IShizukuApi.newShellProcess] 是并列的两条提权通路：
     * Shizuku 不可用但有 Root 时，Linux 后端就走这一条，以 uid 0 运行。
     *
     * @return null = 没有 root 或 su 起不来；调用方据此降级为应用自身 UID
     */
    fun newRootProcess(command: List<String>): Process?
}

// ============================================================
// Linux 后端通道（实现：LinuxService.kt）
// ============================================================
/**
 * ELF 后端的启动 / 停止 / 收发能力。
 *
 * 谁在调用：只有 UIService（它负责生命周期，并把这些能力转发给页面）。
 * 页面请不要直接拿 LinuxService —— 那等于绕过数据中枢去摸上游实现。
 *
 * 边界：
 * - 本接口只管"进程 + 管道"，不解析数据内容（解析留给 UIService 的页面数据区）；
 * - Process 对象是本实现内部状态，不出现在接口上，外部无法（也不需要）拿到；
 * - 协议是纯文本、一行一条，见 cpp/Backend/main.c 的注释。
 */
interface ILinuxServiceApi {

    /** 后端是否在跑（进程还活着）。 */
    val isBackendRunning: Boolean

    /**
     * 当前后端进程是以谁的权限在跑。
     *
     * true  = 由 Shizuku（shell / root）或 root（su）起的，能读别人的 /proc；
     * false = 应用自身 UID 起的（权限受限）。
     * 具体是哪一种看 [backendIdentity]。
     */
    val isShellBackend: Boolean

    /**
     * 当前后端身份的说明文案，直接给页面显示。
     *
     * "shell（Shizuku）" / "root（su）" / "应用自身 UID" / "未启动"。
     * 为什么给字符串而不给枚举：身份来自两条完全不同的通路（Shizuku binder / su），
     * 页面只需要"是谁在跑"这一句话，不必为此在接口上再铺一层枚举。
     */
    fun backendIdentity(): String

    /** 启动 ELF 后端（幂等）。true = 进程已在跑。 */
    fun startBackend(): Boolean

    /** 停止后端：先发 v2 SHUTDOWN 控制包，超时再 destroy。 */
    fun stopBackend()

    /** 最近的输出快照（命令回显 + 应答）。 */
    fun recentOutput(): String

    // ---------- v2 请求包（见 data/LinuxService.kt 的 ① 协议契约段） ----------

    /**
     * 发一个"查询类"请求包并**等应答**。
     *
     * @param typeCode [LinuxRequestType.QUERY_PROCESS] / [LinuxRequestType.QUERY_INFO]
     * @param mask     要哪些字段（[LinuxField] 位或；QUERY_INFO 时传 0）
     * @param timeoutMs 等应答的上限，超时返回 null（不阻塞调用方的线程池）
     * @return 配对成功的应答包；进程没跑 / 发送失败 / 超时 / 后端先退出 → null
     */
    fun requestPackage(typeCode: Int, mask: Long, timeoutMs: Long): LinuxPacket?

    /**
     * 发一个"控制类"请求包并等回执。
     *
     * @param code    [LinuxControlCode]
     * @param argument 参数（例如 KILL_PROCESS 的 pid）
     * @return 服务回执包；没有后端或超时 → null
     */
    fun controlPackage(code: Int, argument: String, timeoutMs: Long): LinuxPacket?
}

/**
 * Linux 数据面（实现：UIService.kt）。
 *
 * 定位：这是"页面 / 调试页"能看到的唯一 Linux 数据入口，
 * 它背后是 [ILinuxServiceApi] 的请求包收发 + [LinuxProtocol] 的编解码。
 *
 * 为什么要有"需求登记"（[publishLinuxDemand] / [mergedLinuxDemand]）：
 * 各页面要的字段并不相同（进程页要名称与 CPU，详细信息页要几十列，性能页只要汇总），
 * 如果每页各自发请求，同一份 /proc 会被反复扫很多遍。
 * 所以页面只**声明**自己要哪些列，UISvc 取并集后一次请求，
 * 结果缓存在 [cachedLinuxSnapshot] 里，同一轮刷新内所有页读同一份快照。
 *
 * 调用边界：
 * - 页面（含浮窗里的页面）→ 只调本接口，不要直接碰 LinuxService；
 * - LinuxService → 不认识"页面"，它只按 mask 采集，不知道谁要的；
 * - AndroidService 暂不参与本协议（见用户口径：先把 Linux 这条做扎实）。
 */
interface ILinuxDataApi {

    /**
     * 取一次进程快照（**同步等应答**，调用方必须在 IO 线程）。
     *
     * @param mask 要哪些字段，用 [LinuxField] 位或拼，例如
     *             `LinuxField.NAME or LinuxField.PID or LinuxField.RSS`
     * @return 应答包；没有后端 / 超时 / 失败 → null（页面按"暂无数据"显示，不要报错）
     */
    fun GetDataFromLinuxSvc(mask: Long): LinuxPacket?

    /**
     * 让 Linux 服务做一件事（原始控制码版，主要留给调试页）。
     *
     * @param code     [LinuxControlCode]
     * @param argument 参数（KILL_PROCESS 传 "pid startTicks"，其余传空串）
     * @return true = 服务回了成功回执；false = 没后端 / 超时 / 服务侧拒绝
     */
    fun ControlLinuxSvc(code: Int, argument: String): Boolean

    /**
     * 语义化命令入口：调用方不用记控制码，也不用自己拼参数字符串。
     *
     * 与 [ControlLinuxSvc] 的分工：那个是"控制码 + 一个字符串参数"，给调试页照原样发；
     * 业务/页面调用走本方法，参数是带类型的，底层如何组包由 LinuxService 负责。
     *
     * @param command    [LinuxCommand]
     * @param pid        仅 [LinuxCommand.PROCESS_TERMINATE] 用
     * @param startTicks 仅 [LinuxCommand.PROCESS_TERMINATE] 用；0 是合法值（init 就是 0），
     *                   -1 = 没有这个信息。与 pid 一起确认"还是同一个进程"，
     *                   PID 被复用时报失败而不是杀错人
     * @return true = 服务回了 OK 或 ACCEPTED
     */
    fun CommandToLinuxSvc(
        command: LinuxCommand,
        pid: Int = 0,
        startTicks: Long = -1L,
        timeoutMs: Long = 4_000L
    ): Boolean

    /**
     * 登记"这一页需要哪些字段"（覆盖式，同一页重复调用以最后一次为准）。
     *
     * 页面进入时调一次、切列时再调一次即可，不必每帧调。
     * 传 [LinuxField.NONE] 表示"这页当前不需要 Linux 数据"（离场时用它撤销）。
     */
    fun publishLinuxDemand(page: String, mask: Long)

    /** 当前所有页面需求的并集（UISvc 内部刷新时用这个掩码去请求）。 */
    fun mergedLinuxDemand(): Long

    /** 最近一次成功取到的快照（同一轮刷新内各页共读，避免重复请求）。 */
    fun cachedLinuxSnapshot(): LinuxPacket?

    /** 服务能力自述（协议版本、字段数、支持的掩码、自身 uid 等）。 */
    fun linuxCapabilities(): LinuxPacket?

    /** 设备快照的原始包：调试页用它把 D 行设备与 F 行字段原样摊开。 */
    fun linuxDeviceSnapshot(): LinuxPacket?
}

/**
 * 语义化控制命令（[ILinuxDataApi.CommandToLinuxSvc] 用）。
 *
 * 为什么是枚举而不是位标志：这些是互斥动作，一次只做一件；
 * 位标志会引出 `PROCESS_TERMINATE or REINIT` 这种没有意义的组合，
 * 还得在每个调用点解释"这个位到底代表什么"。枚举值本身就是文档。
 */
enum class LinuxCommand {

    /** 结束进程：必须同时给 pid 与 startTicks（防 PID 复用认错人）。 */
    PROCESS_TERMINATE,

    /** 丢掉采样基准，下一轮快照重新建立。 */
    REINIT,

    /** 打印后端内部状态。 */
    DUMP_STATE,

    /** 让后端优雅退出。 */
    SHUTDOWN
}

// ============================================================
// 用户凭据（实现：UIService.kt）
// ============================================================

/**
 * 一次"用户身份"选择的判定结果。
 *
 * 为什么要有这个枚举而不是一个 Boolean：
 * 设置页被拒绝后要告诉用户"缺的是哪一条权限"，只给 false 只能弹一句干巴巴的"不行"，
 * 用户还得自己猜去点 Shizuku 还是 Root。
 */
enum class CredentialDecision {

    /** 这个身份当前可用，UIService 已把它记成"本次运行的身份"。 */
    ALLOWED,

    /** 不可用：需要先获得 Shizuku 授权（服务以 shell / adb 身份运行）。 */
    MISSING_SHIZUKU,

    /** 不可用：需要先通过 ADB 拉起本应用自己的 ADB Shell 服务端。 */
    MISSING_ADB_SHELL,

    /**
     * 不可用：Shizuku 已授权，但它的服务端是以 root（uid 0）运行的。
     *
     * 这种情况下 Shizuku 给本应用的是 root 能力，拿不到 uid 2000 的 shell 身份，
     * 所以「Shell(adb)」这个选项按"未授权"处理：点它就弹失败框，
     * 用户应该改用「root」（此时 Root 一栏会显示已授权）或「普通权限」。
     */
    SHELL_UNAVAILABLE,

    /** 不可用：需要先获得 Root 权限。 */
    MISSING_ROOT,

    /** 参数非法（不是 [SettingsCatalog.CREDENTIAL_IDENTITIES] 里的任何一个值）。 */
    INVALID
}

/**
 * 用户凭据的当前快照：一个身份 + 两条提权通道的授权状态。
 *
 * 数字段都是"UIService 说了算"，设置页只读不写：
 * - [identity] 当前生效身份（UIService 从 [CredentialRecord] 恢复，改动即时落盘）；
 * - [shizukuGranted] / [rootGranted] 直接决定两个按钮显示"请求权限"还是灰掉的"已授权"。
 */
data class UserCredentialSnapshot(
    val identity: String = SettingsCatalog.CREDENTIAL_NORMAL,
    val shizukuGranted: Boolean = false,
    /**
     * 本应用自己的 ADB Shell 服务端是否已经由用户通过 adb 拉起。
     *
     * 这是与 Shizuku 完全独立的第四条身份通道：服务端进程的 UID 由 adb shell 决定，
     * 普通 adb 是 2000，`adb root` 是 0；主应用仍然以自身 UID 运行。
     */
    val adbShellAvailable: Boolean = false,
    /** ADB Shell 服务端上报的 UID：2000 = shell，0 = root，-1 = 未连接。 */
    val adbShellUid: Int = -1,
    /** ADB Shell 服务端是否以 root 身份运行（等价于 uid == 0）。 */
    val adbShellRoot: Boolean = false,
    /**
     * Shizuku 服务端是不是以 root（uid 0）运行。
     *
     * 真机实测：Shizuku 可以跑成 root，这时它给本应用的进程身份就是 root，
     * 而不是 uid 2000 的 shell —— 界面要据此把「Shell(adb)」说清楚。
     */
    val shizukuRoot: Boolean = false,
    /**
     * Root 身份是否可用：真 Root（su），或 Shizuku 以 root 运行时为 true。
     *
     * 语义是"能不能以 uid 0 起进程"，不区分是 su 还是 Shizuku 给的。
     */
    val rootGranted: Boolean = false,
    /**
     * Shell(adb) 身份是否真的可用：Shizuku 已授权 **且** 服务端是 uid 2000。
     *
     * 注意它和 [shizukuGranted] 不是一回事：Shizuku 以 root 运行时 shizukuGranted=true，
     * 但 shellAvailable=false —— 这就是"Shizuku 不写 adb 的原因"。
     */
    val shellAvailable: Boolean = false,
    /**
     * Shizuku 管理器应用是否已安装。
     *
     * 用来区分两种"用不了"：没装（去装） vs 装了但服务没启动（去启动服务），
     * 界面上的按钮文案和失败框引导都靠它决定。
     */
    val shizukuInstalled: Boolean = false,
    /** Shizuku 服务端是否正在运行（Binder 是否连通）。装了不等于在跑。 */
    val shizukuRunning: Boolean = false
)

/**
 * 上游服务"优先用哪个身份起进程"的模式。
 *
 * 由 UIService 按"上次恢复的身份"下发给 AndroidService / LinuxService：
 * - [AUTO]：能力优先（Shizuku → root → 应用自身），也是默认行为；
 * - [SHELL]：只走 Shizuku 的 uid 2000；
 * - [ADB_SHELL]：只走本应用自己的 ADB Shell 服务端（uid 2000，adb root 时为 0）；
 * - [ROOT]：只走 su 的 uid 0。
 *
 * 为什么不让服务自己按能力瞎挑：用户明确选了「root」时，
 * 即使 Shizuku 也授权了，也不该悄悄用 shell 身份起来 —— 那和用户的选择不符。
 */
object UpstreamIdentityMode {

    const val AUTO = "auto"

    const val SHELL = "shell"

    const val ADB_SHELL = "adb_shell"

    const val ROOT = "root"
}

/**
 * 凭据存档：跨"进程重启"保留"上次以什么身份在跑、两条提权通道拿到过什么"。
 *
 * 为什么单独存档、不塞进 SettingsValues：
 * - 它记录的是**能力事实**（上次真的拿到过 root / Shizuku），不是用户偏好；
 * - "重置设置"不应该顺手抹掉它（抹掉只会导致下次启动又要重新授权）；
 * - 设置文件损坏时它也能独立兜底，不影响设置页的修复逻辑。
 *
 * 存档只用于"启动时恢复现场"，不用于判定可不可用：
 * 真正的可用性每次启动都要重新问 Shizuku / su（授权可能被用户收回）。
 */
data class CredentialRecord(
    /** 上次退出时正在使用的身份（[SettingsCatalog.CREDENTIAL_IDENTITIES] 之一）。 */
    val identity: String = SettingsCatalog.CREDENTIAL_NORMAL,
    /**
     * 用户希望下次恢复的身份。正常与 [identity] 相同；
     * ADB(Shell) 服务端临时没启动时，[identity] 会降级普通权限，但这里仍保留 ADB(Shell)。
     */
    val preferredIdentity: String? = null,
    /** 上次 Shizuku 是否已授权（用于启动时先尝试静默复用，避免每次弹窗）。 */
    val shizukuGranted: Boolean = false,
    /** 上次是否拿到过 Root 能力（su 或 Shizuku 以 root 运行）。 */
    val rootGranted: Boolean = false,
    /** 上次 Shizuku 服务端是否以 root 运行（决定上次的 shell/root 语义）。 */
    val shizukuRoot: Boolean = false
)

/**
 * 凭据存档的读写接口（实现见 SettingsStore.kt 里的 CredentialStore）。
 *
 * 约定：
 * - load 永不抛异常：文件缺失 / 损坏 / 字段类型不对，一律返回默认值（普通权限 + 未授权）；
 * - save 失败只返回 false，不影响内存里的身份（凭据是"可用性优先"）；
 * - 本接口只负责读写，不判定可用性 —— 判定是 UIService 的事。
 */
interface ICredentialStoreApi {

    fun load(context: android.content.Context): CredentialRecord

    fun save(context: android.content.Context, record: CredentialRecord): Boolean
}

/**
 * 一次"提权请求"的结果，三个入口（Shizuku / Root / 悬浮窗）共用同一套 UI 反馈。
 *
 * 设置页只区分两件事：拿到了（按钮变灰 / 勾上开关）、没拿到（弹"权限请求失败"）。
 */
enum class PermissionRequestResult {

    /** 本次申请成功，权限已经到手。 */
    GRANTED,

    /** 本来就有权限，无需再申请（按钮应当已经是灰的）。 */
    ALREADY_GRANTED,

    /** 被拒绝 / 用户取消 / 服务不在 / 出错 —— 一律按"没拿到"处理。 */
    DENIED
}

/**
 * 用户凭据能力：设置页的"用户凭据"分组与 UIService 之间的唯一通道。
 *
 * 这个接口和别的接口不一样，它是**双向实时**的：
 * - 设置页 -> UIService：[onUserIdentitySelected] 报"用户选了哪个身份"，
 *   UIService 立刻判可用性并把结论回调回来（不可用时设置页弹框、并把选项回退）；
 * - UIService -> 设置页：[credentialSnapshot] 每次调用都会把最新授权状态推给界面，
 *   所以将来 UIService 一旦发现 Shizuku / Root 拿到了权限，
 *   两个按钮会自己从"请求权限"变成灰掉的"已授权"，不需要设置页重新打开。
 *
 * 边界（谁别越界）：
 * - 身份**会落盘**（[CredentialRecord]，见 CredentialStore）：重启后先恢复上次身份，
 *   但恢复前必须重新校验能力，能力没了就自动降级回"普通权限"并写回存档；
 * - 设置页不得自己判断权限（它拿不到 Shizuku / Root 的真实状态），一律问本接口；
 * - 本接口不碰 SettingsStore，也不进 SettingKey / SettingsValues。
 */
/**
 * 设置页两个"特殊权限"的静默授权入口。
 *
 * 只作为便捷通道：当前凭据是 Shell(adb) 或 root 时，直接调用 Android 的
 * `appops` / `settings` 命令把权限授予本应用；普通权限、通道不可用、命令被拒或
 * 校验未通过，一律返回 false，由设置页回到原有的系统页引导 / 说明对话框。
 *
 * 约束：
 * - 严格使用当前凭据，不在 Shell 失败后改用 root；
 * - 不向界面返回错误文案，失败就是 false；
 * - 回调统一切回主线程，设置页可以直接改 Compose 状态。
 */
interface IPermissionAutoGrantApi {

    /**
     * 尝试静默授予「显示在其他应用上层」。
     *
     * 实现方式：`cmd appops set --user <当前用户> <包名> SYSTEM_ALERT_WINDOW allow`，
     * 命令返回后再用 [android.provider.Settings.canDrawOverlays] 复核真实结果。
     *
     * @param onResult true = 已拿到权限；false = 没拿到 / 当前凭据不允许，调用方走原流程
     */
    fun tryAutoGrantOverlayPermission(onResult: (Boolean) -> Unit)

    /**
     * 尝试静默启用本应用的无障碍服务。
     *
     * 实现方式：把本应用组件追加进 `enabled_accessibility_services`（保留已有服务），
     * 再打开 `accessibility_enabled`，最后用 A11yTopWindow.isEnabled 复核。
     *
     * @param onResult true = 服务已启用；false = 没拿到 / 当前凭据不允许，调用方走原流程
     */
    fun tryAutoGrantAccessibility(onResult: (Boolean) -> Unit)
}

/**
 * SELinux 的三种运行模式（协议里的稳定标识，不随界面语言变化）。
 *
 * 中文显示按 Red Hat 官方译法：强制（Enforcing）/ 宽容（Permissive）/ 禁用（Disabled）。
 */
enum class SelinuxMode(val wire: String) {

    ENFORCING("enforcing"),

    PERMISSIVE("permissive"),

    DISABLED("disabled");

    companion object {

        fun fromWire(value: String?): SelinuxMode? {
            val text = value?.trim()

            return values().firstOrNull { it.wire == text }
        }
    }
}

/**
 * 一次 SELinux 读取 / 切换的结果。
 *
 * @param ok      切换是否成功；读取（get）时只要后端回了包就为 true，mode=null 表示未知
 * @param mode    后端复核后的当前模式；null = 读不到
 */
data class SelinuxControlResult(
    val ok: Boolean,
    val mode: SelinuxMode? = null
)

/**
 * SELinux 控制入口（实现：UIService）。
 *
 * 页面只调这里，真正的读写由 Linux ELF 后端直接操作 selinuxfs：
 * - 读：/sys/fs/selinux/enforce + /sys/fs/selinux/disable
 * - 写：enforcing/permissive 写 enforce；disabled 写 disable
 *
 * 不用 setenforce / getenforce：Android 镜像不保证有这些命令，
 * 后端自己就是 ELF，直接打开文件系统节点即可，少一层依赖。
 */
interface ISelinuxControlApi {

    /** 读取当前 SELinux 模式；回调已切回主线程。 */
    fun readSelinuxMode(onResult: (SelinuxControlResult) -> Unit)

    /**
     * 切换 SELinux 模式；回调已切回主线程。
     *
     * 只有后端复核后的真实模式等于 [mode] 才算成功；否则页面保持原选项并弹操作失败。
     */
    fun setSelinuxMode(mode: SelinuxMode, onResult: (SelinuxControlResult) -> Unit)
}

interface IUserCredentialApi {

    /**
     * 取当前凭据快照，并把同一份状态推给界面（设置页据此刷新两个按钮）。
     *
     * 实现约定：每次调用都必须重新读一次真实授权状态，不能返回缓存旧值，
     * 否则"授权成功但按钮还是请求权限"这种错会一直挂着。
     */
    fun credentialSnapshot(): UserCredentialSnapshot

    /**
     * 用户把"用户身份"改成了 [identity]：请求判定是否可用。
     *
     * @param identity 必须是 [SettingsCatalog.CREDENTIAL_IDENTITIES] 里的值
     * @param onDecision 判定结论。**可能同步也可能稍后回调**（实现方要去查权限），
     *        设置页必须等这个回调再决定"保留新值"还是"回退旧值"。
     */
    fun onUserIdentitySelected(identity: String, onDecision: (CredentialDecision) -> Unit)

    /**
     * 用户点了 Shizuku 一栏的"请求权限"：立刻向 Shizuku 发起一次真实授权。
     *
     * 实现约定：
     * - 请求是异步的（授权弹窗由 Shizuku 自己画），结果一定通过 [onResult] 回传；
     * - 回调已切回主线程，设置页可以直接改 Compose 状态；
     * - 拿到权限后由 UIService 负责刷新快照，并按 shell 身份重建上游服务
     *   （AndroidService / LinuxService 的进程身份随之一并升级）。
     *
     * @param onResult GRANTED / ALREADY_GRANTED = 拿到了；DENIED = 没拿到，界面弹失败框
     */
    fun requestShizukuPermission(onResult: (PermissionRequestResult) -> Unit)

    /**
     * 用户点了 Root 一栏的"请求权限"。
     *
     * Root 没有"请求授权"的系统弹窗（授权由 su 管理器决定），这里的做法是
     * 后台探测一次 `su -c id`（带超时），探到了就算拿到，然后把按钮变灰。
     *
     * @param onResult 同上；同步语义也一致（回调一定在主线程）
     */
    fun requestRootPermission(onResult: (PermissionRequestResult) -> Unit)

    /**
     * 把 Shizuku 管理器应用打开，让用户自己去"启动服务"再回来授权。
     *
     * 为什么需要它：Shizuku 的 shizuku_server 只能由用户（或 adb）启动，本应用做不到。
     * 所以"服务没在跑"这件事不能只说"不可以"，得给一个可操作的出口 ——
     * 这就是参考工程里"检测到未启动就引导去打开"的做法。
     *
     * @return true = 已经拉起 Shizuku（用户启动服务后再回来点"请求权限"即可）；
     *         false = 没装 / 打不开
     */
    fun openShizukuManager(): Boolean

    /**
     * 生成“ADB Shell 查看操作”弹窗里要展示的启动命令。
     *
     * 命令由本应用生成，包含一次性的握手 token；用户把整段粘到 adb shell 里执行即可。
     * 命令只拉起 Java 服务端；服务端通过 Binder 把控制通道交给应用后，会自己打开应用，
     * 不再单独执行 am start。
     * 页面不自己拼命令，避免 UI 与协议细节（token / 类名 / socket 名）脱节。
     */
    fun adbShellStartCommand(): String

    /** “ADB Shell 查看操作”里附带的重启命令：先停止旧服务端。 */
    fun adbShellStopCommand(): String

    /**
     * 应用内停止 ADB Shell 服务端。
     *
     * 通过 Binder 的 OP_STOP 通知服务端退出；成功后设置页的按钮会从“停止”变回“查看操作”，
     * 如果当前身份正是 ADB(Shell)，UIService 会把身份退回普通权限并重建上游。
     */
    fun stopAdbShellServer(onResult: (Boolean) -> Unit)
}

// ============================================================
// 契约数据模型
// ============================================================

/**
 * 各设置项的合法取值白名单。
 *
 * 三个地方共用这一份，改选项只改这里：
 * 1. 设置页的下拉选项（SettingsScreen.kt）；
 * 2. 存储层的加载校验（SettingsStore.kt：文件被手改成非法值 -> 回落默认）；
 * 3. UIService 交给其他页面的设置快照。
 */
object SettingsCatalog {

    /** 应用主题的可选值（内部持久化标识，显示走 [optionLabel]）。 */
    const val THEME_SYSTEM: String = "system"
    const val THEME_LIGHT: String = "light"
    const val THEME_DARK: String = "dark"

    val THEMES: List<String> = listOf(THEME_SYSTEM, THEME_LIGHT, THEME_DARK)

    /**
     * 应用强调色（内部持久化标识，显示走 [optionLabel]）。
     *
     * system = 跟随系统：Android 12+ 用壁纸动态取色；低版本回落项目默认 M3 色板。
     * 其余值都是固定色板，与深浅模式相互独立。
     * 顺序就是设置页颜色选择器的顺序，也是存储校验白名单。
     */
    const val COLOR_SYSTEM: String = "system"
    const val COLOR_TEAL: String = "teal"
    const val COLOR_BLUE: String = "blue"
    const val COLOR_PURPLE: String = "purple"
    const val COLOR_AMBER: String = "amber"
    const val COLOR_GREEN: String = "green"
    const val COLOR_CYAN: String = "cyan"
    const val COLOR_ROSE: String = "rose"
    const val COLOR_ORANGE: String = "orange"
    const val COLOR_SLATE: String = "slate"

    val COLORS: List<String> = listOf(
        COLOR_SYSTEM,
        COLOR_TEAL,
        COLOR_BLUE,
        COLOR_PURPLE,
        COLOR_AMBER,
        COLOR_GREEN,
        COLOR_CYAN,
        COLOR_ROSE,
        COLOR_ORANGE,
        COLOR_SLATE
    )

    /**
     * 默认起始页的可选值（顺序与 MainActivity 的 TaskPage 声明顺序一致）。
     *
     * 刻意不含 debug / settings：这两页是"看一眼就走"的辅助页，
     * 拿来当启动首屏没有意义，还会让人以为应用一打开就坏了。
     * 这份列表同时是**存储校验白名单**（SettingsStore.allowedValues 引用它），
     * 所以手改 config 把起始页写成这两页也会被判为非法：回落 processes，并整份回写纠正。
     */
    /**
     * 页面名的内部标识。
     *
     * 这些英文串**不是界面文案**，是持久化标识（settings.json 里的起始页、last_page 便条、
     * UIService 的搜索词表都以它们为 key）。值必须与 [PageSearchKeys] 保持一致；
     * 界面显示一律走 [optionLabel]，否则切一次语言，存储里的旧值就和界面上的新文案对不上，
     * 起始页、回原位、搜索状态全部错位。
     */
    const val PAGE_PROCESSES: String = "processes"
    const val PAGE_PERFORMANCE: String = "performance"
    const val PAGE_APP_HISTORY: String = "app_history"
    const val PAGE_STARTUP: String = "startup_apps"
    const val PAGE_USERS: String = "users"
    const val PAGE_DETAILS: String = "details"
    const val PAGE_SERVICES: String = "services"
    const val PAGE_DEBUG: String = "debug"
    const val PAGE_SETTINGS: String = "settings"

    val START_PAGES: List<String> = listOf(
        PAGE_PROCESSES, PAGE_PERFORMANCE, PAGE_APP_HISTORY, PAGE_STARTUP,
        PAGE_USERS, PAGE_DETAILS, PAGE_SERVICES
    )

    /**
     * 实时更新速度的可选值（顺序就是设置页下拉里的顺序）。
     *
     * 四档对应 UIService.pollIntervalMs：high 0.5s / normal 1s / low 4s / paused（0，不自动刷新）。
     * 页面只认这份内部 code，不认毫秒——毫秒只在 UIService 里翻译一次。
     */
    const val SPEED_HIGH: String = "high"
    const val SPEED_NORMAL: String = "normal"
    const val SPEED_LOW: String = "low"
    const val SPEED_PAUSED: String = "paused"

    val UPDATE_SPEEDS: List<String> = listOf(SPEED_HIGH, SPEED_NORMAL, SPEED_LOW, SPEED_PAUSED)

    /**
     * 利用率精确度的可选值（顺序就是设置页下拉里的顺序）。
     *
     * default / one_decimal / two_decimals —— 对应显示时保留 0 / 1 / 2 位小数。
     * 底层数据本来就有 0.01% 的精度（ELF 侧按两位小数上报），这里只决定显示几位：
     * 默认不保留小数是给"扫一眼看个大概"用的，两位是给"盯着某一行看"用的。
     */
    const val PRECISION_DEFAULT: String = "default"
    const val PRECISION_ONE: String = "one_decimal"
    const val PRECISION_TWO: String = "two_decimals"

    val CPU_USAGE_PRECISIONS: List<String> = listOf(PRECISION_DEFAULT, PRECISION_ONE, PRECISION_TWO)

    /**
     * 精度 code -> 显示的小数位数（0 / 1 / 2）。
     *
     * 认不出的值按 0 处理：显示层宁可少画几位，也不要因为一个坏值把整行撑爆。
     * 设置页下拉、存储校验、显示格式化三处共用这一份换算。
     */
    fun cpuUsageDecimals(precision: String): Int = when (precision) {
        PRECISION_ONE -> 1
        PRECISION_TWO -> 2
        else -> 0
    }

    /**
     * "用户凭据"里"用户身份"的可选值。
     *
     * 这些值会写进 credential.json（[CredentialRecord]），用于下次启动恢复用户的选择；
     * 但"能不能用"每次启动都要重新探测，不能只信存档。
     *
     * 顺序就是设置页下拉里的顺序：普通权限 / ADB(Shell) / Shizuku / root。
     * ADB(Shell) 排在 Shizuku 之前，因为它是本应用自己的通道，不依赖外部管理器。
     */
    val CREDENTIAL_IDENTITIES: List<String> = listOf(
        CREDENTIAL_NORMAL,
        CREDENTIAL_ADB_SHELL,
        CREDENTIAL_SHELL,
        CREDENTIAL_ROOT
    )

    /** 普通权限：只用应用自身权限，不需要任何提权（恒可用）。 */
    const val CREDENTIAL_NORMAL: String = "normal"

    /** ADB Shell 身份：需要用户通过 adb 拉起本应用自己的 native 服务端。 */
    const val CREDENTIAL_ADB_SHELL: String = "adb_shell"

    /** Shizuku 身份：需要 Shizuku 已授权（服务以 adb / shell 身份运行）。 */
    const val CREDENTIAL_SHELL: String = "shell"

    /** Root 身份：需要设备具备 Root（或 Shizuku 服务以 root 身份运行）。 */
    const val CREDENTIAL_ROOT: String = "root"

    /**
     * 全部页面的名称（顺序与 MainActivity 的 TaskPage 声明顺序一致）。
     *
     * 与 START_PAGES 的区别：这里是"所有能停留的页"，包含"调试""设置"。
     * 只给 last_page（一次性"回原位"记录）做校验用——它记录的是用户真实停留过的页，
     * 必须允许这两页；而"默认起始页"仍然只能用 START_PAGES，那条硬规则不变。
     * 这份列表同时是 SettingsStore.allowedValues 的存储校验白名单。
     */
    val PAGES: List<String> = listOf(
        PAGE_PROCESSES, PAGE_PERFORMANCE, PAGE_APP_HISTORY, PAGE_STARTUP,
        PAGE_USERS, PAGE_DETAILS, PAGE_SERVICES, PAGE_DEBUG, PAGE_SETTINGS
    )

    /**
     * 内部标识 -> 界面文案。
     *
     * 存储、路由、比较一律用标识本身；只有真正画到屏幕上时才过这一层。
     * 认不出的值原样返回：那说明是脏数据，宁可显示原值让人看见，也不要悄悄换成别的东西。
     */
    fun optionLabel(code: String): String = when (code) {
        THEME_SYSTEM -> AppStrings.s(R.string.theme_system)
        THEME_LIGHT -> AppStrings.s(R.string.theme_light)
        THEME_DARK -> AppStrings.s(R.string.theme_dark)

        COLOR_SYSTEM -> AppStrings.s(R.string.setting_color_system)
        COLOR_TEAL -> AppStrings.s(R.string.setting_color_teal)
        COLOR_BLUE -> AppStrings.s(R.string.setting_color_blue)
        COLOR_PURPLE -> AppStrings.s(R.string.setting_color_purple)
        COLOR_AMBER -> AppStrings.s(R.string.setting_color_amber)
        COLOR_GREEN -> AppStrings.s(R.string.setting_color_green)
        COLOR_CYAN -> AppStrings.s(R.string.setting_color_cyan)
        COLOR_ROSE -> AppStrings.s(R.string.setting_color_rose)
        COLOR_ORANGE -> AppStrings.s(R.string.setting_color_orange)
        COLOR_SLATE -> AppStrings.s(R.string.setting_color_slate)

        PAGE_PROCESSES -> AppStrings.s(R.string.main_processes)
        PAGE_PERFORMANCE -> AppStrings.s(R.string.main_performance)
        PAGE_APP_HISTORY -> AppStrings.s(R.string.main_app_history)
        PAGE_STARTUP -> AppStrings.s(R.string.main_startup)
        PAGE_USERS -> AppStrings.s(R.string.main_users)
        PAGE_DETAILS -> AppStrings.s(R.string.main_details)
        PAGE_SERVICES -> AppStrings.s(R.string.main_services)
        PAGE_DEBUG -> AppStrings.s(R.string.main_debug)
        PAGE_SETTINGS -> AppStrings.s(R.string.main_settings)

        SPEED_HIGH -> AppStrings.s(R.string.setting_option_speed_high)
        SPEED_NORMAL -> AppStrings.s(R.string.setting_option_speed_normal)
        SPEED_LOW -> AppStrings.s(R.string.setting_option_speed_low)
        SPEED_PAUSED -> AppStrings.s(R.string.setting_option_speed_paused)

        PRECISION_DEFAULT -> AppStrings.s(R.string.setting_option_precision_default)
        PRECISION_ONE -> AppStrings.s(R.string.setting_option_precision_one)
        PRECISION_TWO -> AppStrings.s(R.string.setting_option_precision_two)

        CREDENTIAL_NORMAL -> AppStrings.s(R.string.setting_option_identity_normal)
        CREDENTIAL_ADB_SHELL -> AppStrings.s(R.string.setting_option_identity_adb_shell)
        CREDENTIAL_SHELL -> AppStrings.s(R.string.setting_option_identity_shell)
        CREDENTIAL_ROOT -> AppStrings.s(R.string.setting_option_identity_root)

        else -> code
    }
}

/**
 * 上游数据通道的健康状态（调试页、首次进入时的可用性提示用）。
 */
data class ChannelHealth(

    /** Android Framework 通道返回的原始文本；null = 未就绪。 */
    val androidChannel: String?,

    /** Linux 接口通道返回的原始文本；null = 未就绪。 */
    val linuxChannel: String?,

    /** 两个上游服务是否已由 UIService 拉起。 */
    val upstreamStarted: Boolean,

    /** 设置的加载来源，见 SettingsStore.Source。 */
    val settingsSource: String
)

// ============================================================
// 页面取数（实现：UIService.kt）
// ============================================================

/**
 * 页标题右侧的搜索框（MainActivity 画，内容存 UIService）。
 *
 * 为什么走 UIService 而不是让页面自己攒一份：
 * - 同一个页面可能由两个宿主承载（普通 Activity 界面、悬浮窗里自绘的界面），
 *   输入框只有一个，谁的页面都要能读到同一份关键字；
 * - 页面将来做服务端过滤（把关键字变成快照请求条件）时，只需要读这一个值。
 *
 * 页面侧的用法（示例，详细信息页）：
 * ```
 * val query = UIService.instanceOrNull()?.pageSearchQuery(PageSearchKeys.DETAILS).orEmpty()
 * ```
 * page 参数一律用 [PageSearchKeys] 的稳定 key，不要用会随语言变化的界面标题。
 */
interface IPageSearchApi {

    /**
     * 这一页要不要显示搜索框。
     *
     * 只对真正有行、且页面自己做了过滤的列表开放：
     * 应用历史 / 启动应用 / 用户 / 详细信息 / 服务 / 进程。性能页是曲线，
     * 设置页与调试页没有可搜的进程数据，都不显示搜索框。
     */
    fun pageSupportsSearch(page: String): Boolean

    /**
     * 搜索框内容变了（MainActivity 调用）。空串 = 清空。
     *
     * @param page 页名，取 [PageSearchKeys] 里的稳定 key，不用本地化标题
     */
    fun setPageSearchQuery(page: String, query: String)

    /**
     * 取这一页当前的搜索关键字。没输入过就是空串（不会返回 null）。
     */
    fun pageSearchQuery(page: String): String
}

/**
 * 各功能页的取数入口。
 *
 * 定位：UIService 是"各页唯一的数据来源"，页面不直接碰 AndroidService / LinuxService。
 *
 * 现状：先只暴露通道健康状态这一个真接口（能立刻验证链路，也给调试页用）；
 * 其余页面（进程 / 性能 / 应用历史 / 启动应用 / 用户 / 详细信息 / 服务）的取数方法
 * 按 UIService.kt 里"页面数据区"的分区逐页补——每补一页，在这里加一个方法并写清
 * 返回模型，绝不要在页面里自己去调上游服务。
 */
interface IPageDataApi {

    /** 两个上游数据通道的当前状态。 */
    fun channelHealth(): ChannelHealth

    /**
     * 两个上游服务各自最近的输出（调试页第二项用）。
     *
     * 为什么合并成一个方法：调试页要"一帧一帧"对比两条通道的时序，
     * 分开两次 IPC 反而会读到不同时刻的快照，看起来像丢行。
     *
     * 实现约定：服务没就绪时返回明确的说明文案，不返回 null。
     */
    fun upstreamOutput(): UpstreamOutput

    // ---------- 性能页：整机快照 ----------
    //
    // 数据链：ELF 的设备快照应答（typeCode=5，全是 I 行）
    //        -> LinuxService.deviceSnapshot()
    //        -> UIService 清洗成 PerformanceSnapshot
    //        -> 这里 -> 性能页。
    //
    // 什么时候采：UIService 的定时器，间隔就是设置页的"实时更新速度"
    //            （高 0.5s / 常规 1s / 低 4s；"已暂停"一次都不采）。
    // 帧怎么交给界面：UIService 只负责广播（addPerformanceFrameListener），
    // 历史队列、当前帧、图表偏好这些页面私有数据都由性能页管理器持有，
    // 所以这里不再有"取快照 / 取历史"的方法。

    /**
     * 图表窗口的**状态码**（不是给人看的文案）：`PAUSED` / `30` / `60` / `240`，单位秒。
     *
     * 为什么发码不发句子：窗口文案要跟着系统语言走，句子必须在 UI 层用资源拼；
     * 服务层只说明"这一档覆盖多少秒"，界面据此取 R.string 里的整句与短标签。
     *
     * **只在切进性能页时调一次**：用户要改实时更新速度必须回设置页，
     * 回来时这次调用自然就把新档位取到了，不需要每帧都重新问设置。
     */
    fun performanceChartWindowLabel(): String

    /**
     * 立刻采一帧（切进性能页时调，避免空等一个周期）。
     *
     * @return true = 已排进采集队列（或已有一轮在跑，跑完就有新帧）；
     *         false = 没有 Linux 后端可用，或处于"已暂停"（暂停不偷偷采）
     */
    fun refreshPerformanceNow(): Boolean

    // ---------- 详细信息页：进程属性表 ----------
    //
    // 这张表的职责划分（设计结论，页面与 UIService 都按它来）：
    // - **列**（表头）由 UIService 定义与决定显不显示：多少列 = 表有多宽；
    // - **行**（进程）由上游填充：填几行 = 表有多高，一行就是一个进程；
    // - **排序**由 UIService 负责：页面只上报"用户点了表头哪一列"，
    //   真正重排在 UIService 下一次刷新时完成（页面只管把新快照画出来）；
    // - **刷新**由 UIService 的定时器负责（间隔 = 设置页的"实时更新速度"），
    //   页面按 detailTable() 轮询拿快照，不自己计时、不自己算排序。

    /**
     * 取整张表的当前快照（已按当前排序列排好、已过滤掉隐藏列）。
     *
     * 页面每次刷新只调这一个方法：列、行、排序、选中、刷新间隔全部在里面。
     */
    fun detailTable(): DetailTable

    // ---------- 进程页：四类分组 + 轻量快照 ----------

    /**
     * 取进程页当前这一帧。
     *
     * 数据来自专用快照 typeCode=7（只采 名称/状态/CPU/内存/读写字节 六项），
     * 由 UIService 完成包归属、前台/后台判定、按包聚合与速率结算；页面只读结果。
     */
    fun processOverviewTable(): ProcessOverviewTable

    /**
     * 让进程页立刻采一帧（页面首次进入 / 设置"已暂停"时补首帧用）。
     *
     * @return true = 已排进采集队列；false = 没有 Linux 后端可用
     */
    fun refreshProcessOverviewNow(): Boolean

    /**
     * 按包关闭整个 Android 应用。
     *
     * 执行顺序固定：
     * 1. `am force-stop`（结果忽略）；
     * 2. `am kill` 同一个包（结果忽略）；
     * 3. 对页面传下来的同包进程逐个走 Linux 后端 `kill(SIGKILL)`。
     *
     * 成败只看第 3 步：全部进程返回「已杀」或「进程已不存在」才算成功；
     * 任意一个进程拒绝访问 / 无法执行，都返回失败，页面照实弹
     * 「无法完成该操作。拒绝访问。」，不能把部分关闭说成整包已关闭。
     *
     * @param packageName 目标包名（非空）
     * @param userId Android 用户 id（工作资料 / 多用户不能写死 0）
     * @param processes 页面当前已知的同包进程（pid + startTicks）
     */
    fun closePackageProcesses(
        packageName: String,
        userId: Int,
        processes: List<ProcessKillTarget>
    ): ProcessActionResult

    /**
     * 填入一行进程（一行 = 一个进程）。
     *
     * "一次填充一排"就是调一次本方法；同一 PID 重复填入按"更新这一行"处理，
     * 不会在表里长出重复行。字段 key 见 [DetailColumnId]，缺的列按空串显示。
     *
     * @return true = 已接收；false = 行非法（PID <= 0）或 UIService 尚未就绪
     */
    fun appendProcessRow(row: ProcessRow): Boolean

    /** 整表替换（适合"一次拿到全部进程"的数据源）；传空列表等于清空表格。 */
    fun replaceProcessRows(rows: List<ProcessRow>)

    /**
     * [调试页专用] 一次加入 Test0 ~ Test10 共 11 行测试进程。
     *
     * 内容约定：名称 TestN，除名称外的**所有统计值都填 N**（N = 0..10）。
     * 用途是压一下"43 列 × 11 行"的表：排序、选中、列显隐、横向滚动都能立刻看到差异。
     *
     * 注意行标识与显示值是两回事：
     * - `ProcessRow.pid`（行标识）用 9000 + N：必须为正且唯一，才能选中/长按/去重；
     * - "PID"这一列的**显示值**按约定填 N，看起来就是 TestN 的编号。
     *
     * 为什么放在调试页而不是启动时自动铺：表里有多少行应该等于真实数据（或用户主动加的），
     * 启动时自动塞假数据会让人分不清"这是真进程还是测试数据"。
     *
     * @return 实际新加入的行数（重复点按钮时已存在的行只会被刷新，不重复计数）
     */
    fun appendDetailTestRows(): Int

    /**
     * 页面报告"表格当前需要哪些列的统计信息"（也就是勾选了哪些列）。
     *
     * 语义是 **UI 的期望集合**，而不是"页面向 UIService 申请权限"：
     * - [DetailTable.columns] 之后只包含这里给的列；
     * - UIService 只需要为这些列做采样 / 计算 / 刷新，其余列可以不算 —— 这是省性能的地方；
     * - 列集合在设计期就固定（43 项，见 [DetailColumnId] 与 UIService 的列定义），
     *   **不支持动态加列**：要加统计信息就改设计、改常量表，而不是运行时扩表。
     * - 「名称」（[DetailColumnId.NAME]）是**必备列**：即使这里没给，UIService 也会补上；
     *   它也不出现在"选择列"对话框的清单里，用户关不掉它。
     *
     * 行定位与列显示无关：选中 / 长按 / 排序去重都靠 [ProcessRow.pid]（行标识），
     * 所以隐藏「PID」这一列，表格也照样知道"选中的是哪个进程"。
     *
     * 整体替换而不是增量：重复调用以最后一次为准。传空集合 = 只剩「名称」列
     * （页面会自己画"暂无可见列"，不会崩）。
     */
    fun setDetailVisibleColumns(columnIds: Set<String>)

    /**
     * 切换进程范围（详细信息页左下角三档：全部 / 用户 / 系统）。
     *
     * 筛选由 Linux 后端做：请求带着范围，应答包只含范围内的行 ——
     * 少的是"第二轮按需读文件"和"发包"两段开销，不只是渲染。
     * 口径：uid >= 10000 为用户进程，其余为系统进程。
     *
     * 切换后 UIService 会立刻按新范围重采一次，并把选择写进存档
     * （独立文件 detail_view.json，不受设置页"重置所有设置"影响）。
     */
    fun setDetailProcessScope(scope: ProcessScope)

    /**
     * "忽略实时更新速度"开关（默认 true = 忽略，也就是页面不自动刷新）。
     *
     * true  ：详细信息页不跟着设置页的"实时更新速度"自动采，只有 [refreshDetailNow] 才采；
     * false ：回到定时自动刷新。
     *
     * 这个开关本身就是性能开关：开着页面不点刷新，一个请求也不发。
     */
    fun setDetailIgnoreUpdateSpeed(ignore: Boolean)

    /**
     * 立即更新一次（页面右下角「刷新」按钮）。
     *
     * 不管"忽略实时更新速度"开着还是关着都立刻采一次；采集在后台线程，
     * 页面只需在下一轮轮询里读到新表（通常 100ms 级完成一包）。
     *
     * @return true = 已排进采集队列；false = Linux 后端还没就绪，或当前已有一轮采集在跑
     *         （调用方可以下一轮再试；详细信息页首帧就是靠这一点决定要不要补采）
     */
    fun refreshDetailNow(): Boolean

    /**
     * 结束选中的进程（页面右下角红色「结束进程」按钮）。
     *
     * 身份必须由 **pid + 启动时刻** 双重确认：只给 pid 时，目标进程退出后 PID 会被复用，
     * 就会杀掉另一个进程。所以这里两个参数缺一不可，缺了直接拒绝，不做"猜一个"。
     *
     * 服务端（ELF）会：在最近一次快照里核对 pid + start_ticks → 发 SIGKILL → 回执。
     * 本方法同步等回执（几十毫秒级），**不要在主线程调**，页面应放到 IO 线程。
     *
     * @param pid        目标进程号（[ProcessRow.pid]，不是表格里的显示文字）
     * @param startTicks 选中行的启动时刻（[ProcessRow.startTicks]；0 是合法值，
     *                   -1 表示没有这个信息，此时不能结束进程）
     * @param treatExitedAsSuccess true = 进程已经不存在时算成功（进程页的 am kill
     *                   兜底语义）；false = 仍按「进程已不存在」失败处理
     * @return 结果；失败时 reason 已经是给用户看的文案，页面直接放进对话框
     */
    fun killDetailProcess(
        pid: Int,
        startTicks: Long,
        treatExitedAsSuccess: Boolean = false
    ): ProcessActionResult

    /**
     * 结束一整棵进程树（子孙自下而上先杀，最后杀目标本身）。
     *
     * 与 [killDetailProcess] 一样，pid + startTicks 都要对得上才动手。
     * 长按菜单里的「结束进程树」用它；结果里的 reason 已经是可以直接显示的一句话。
     */
    fun killDetailProcessTree(pid: Int, startTicks: Long): ProcessActionResult

    /**
     * 设置某个进程的 nice 值（-20 最高 … 19 最低）。
     *
     * 需要 CAP_SYS_NICE（root）才能把 nice 调小（提高优先级）；
     * 只有 shell 身份时通常只能往低处调，失败原因由后端 errno 翻成一句话。
     */
    fun setDetailProcessPriority(pid: Int, startTicks: Long, nice: Int): ProcessActionResult

    /**
     * 设置某个进程的 CPU 亲和性。
     *
     * @param mask 第 n 位 = 允许在 CPU n 上运行；0 视为无效（至少留一颗核）
     */
    fun setDetailProcessAffinity(pid: Int, startTicks: Long, mask: Long): ProcessActionResult

    /** 读某个进程当前的调度状态（nice / 策略 / 亲和性 / 线程数）。读不到时返回 null。 */
    fun detailProcessSchedInfo(pid: Int): ProcessSchedInfo?

    /**
     * 单独为**一行进程**做一次全字段查询（属性页专用）。
     *
     * 为什么要单独查：表格只按"当前勾选的可见列"发采集掩码，隐藏列的值根本不在行里，
     * 属性页却要展示全部列。这里走一次标准的快照流程（掩码 = 全部字段），
     * 让 UIService 照常合成 Android 侧字段，再从结果里挑出这一行，
     * 而不是把整张表渲染到 UI 上（那会卡死）。
     *
     * 阻塞（一次全量 /proc 采集 + 行转换），**调用方必须放后台线程**。
     *
     * @param startTicks 一起核对启动时刻（PID 会复用）；< 0 时只按 pid 匹配
     * @return 这一行的全字段快照；进程已退出 / 后端不在时返回 null
     */
    fun detailProcessFullRow(pid: Int, startTicks: Long): ProcessRow?

    // ---------- 用户页：按进程属主 uid 分组的账户视图 ----------

    /**
     * 取「用户」页当前快照：一行一个属主 uid，行内带该 uid 下的全部进程。
     *
     * 数据全部来自标准进程快照（名称 / 状态 / CPU / RSS / IO 累计），
     * 磁盘速率由相邻两次调用之间的 IO 字节增量算出来；网络只能按 uid 问
     * TrafficStats，取不到时对应字段为 null（界面显示「—」），不拿 0 冒充。
     *
     * 阻塞（一轮 /proc 采集），**调用方必须放后台线程**。
     */
    fun usersTable(): UsersTable

    // ---------- 用户页：Android 用户（多用户 / 工作资料）视图 ----------

    /**
     * 取「用户」页的 Android 视图：一行一个 Android 用户（userId），
     * 汇总该用户名下所有进程的 CPU / 内存 / 磁盘 / 网络，并带按 uid 分组的应用列表。
     *
     * Android 用户由 `uid / 100000` 推导（系统 uid 归 user 0）；用户名和运行状态
     * 尽量读 `UserManager.getUsers()` / `isUserRunning()`，读不到就退回「用户 N」。
     * 只列运行中的用户（当前用户 + 有进程在跑的用户 + 明确 running 的用户）。
     *
     * 阻塞（内部复用 [usersTable] 的一轮 /proc 采集），**调用方必须放后台线程**。
     */
    fun androidUsersTable(): AndroidUsersTable

    // ---------- 应用历史记录页：本机全部安装应用的 CPU / 累计网络 ----------

    /**
     * 进入应用历史记录页时调用一次：清零本页的 CPU 增量基线与网络累计，
     * 让"自任务管理器（本页）启动以来"的统计从这一刻起算。页面离开后不必调用，
     * 下次进入再调 [appHistoryBegin] 重新开账。
     */
    fun appHistoryBegin()

    /**
     * 取「应用历史记录」页当前快照：一行一个已安装应用（是否含系统应用由页面按设置过滤），
     * CPU 时间 = 该包名下全部进程自本页开账以来的 CPU 增量之和；
     * 网络 = 自本页开账以来按 uid 汇总的移动 / Wi-Fi 下载、上载字节。
     *
     * 阻塞（一轮 /proc 采集 + 一次提权通道读网络计数），**调用方必须放后台线程**。
     *
     * 取不到的字段一律为 null（界面显示「—」，不拿 0 冒充）：
     * CPU 通道（Linux 后端）不可用 → [AppHistoryTable.cpuAvailable] 为 false；
     * 网络统计（NetworkStatsManager，需 appop GET_USAGE_STATS）
     * 未授权 / 查询失败 → [AppHistoryTable.networkAvailable] 为 false。
     */
    fun appHistoryTable(): AppHistoryTable

    // ---------- 启动应用页：声明开机广播的包 ----------

    /**
     * 取「启动应用」页快照：一行一个声明了 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED
     * 的包；状态按启动接收器是否启用判定，启动影响 Android 没有实测值，
     * 启用时只能是「未计量」，禁用时是「无」。
     *
     * 阻塞（PackageManager 查询），**调用方必须放后台线程**。
     */
    fun startupAppsTable(): StartupAppTable

    /**
     * 启用 / 禁用某个包的启动接收器（只动开机广播组件，不动整个应用）。
     * 需要 root / Shizuku 的 `pm` 通道；失败原因原样带回界面。
     *
     * 阻塞（一次 shell / root 命令），**调用方必须放后台线程**。
     */
    fun setStartupAppEnabled(pkg: String, enabled: Boolean): ProcessActionResult

    // ---------- 服务页 ----------

    /**
     * 取「服务」页快照：PackageManager 枚举当前用户下所有已安装应用声明的
     * Service 组件（含未运行 / 已禁用组件），AMS 的运行记录补齐 PID 与运行态。
     *
     * [ServicesTable.runningAvailable] = false 表示运行状态不可读（缺 root /
     * Shizuku），所有行的 running 必须是 null，界面显示「未知」。
     *
     * 阻塞（PackageManager 查询 + 一次 dumpsys），**调用方必须放后台线程**。
     */
    fun servicesTable(): ServicesTable

    /**
     * 启动 / 停止 / 重启一个 Service。
     *
     * 走 `am startservice` / `am stopservice`；`exported=false`、permission、
     * 后台限制、仍有绑定都可能让请求失败或“停止但未销毁”。返回结果只表示
     * 命令是否被接受，调用方刷新后仍要以 AMS 运行状态为准。
     *
     * 阻塞（一次 shell 命令），**调用方必须放后台线程**。
     */
    fun controlService(
        packageName: String,
        serviceName: String,
        userId: Int,
        action: ServiceControlAction
    ): ProcessActionResult

    /**
     * 对一个 Android 用户做账户级动作（连接 / 注销 / 切换）。
     *
     * 走 `ActivityManager.startUserInBackground` / `stopUser` / `switchUser`，
     * 这些是 @SystemApi / 隐藏接口：普通应用会被 SecurityException 拒绝，
     * 调用方要把失败原因原样带到界面，不要假装成功。
     *
     * 阻塞（一次 Binder 调用），**调用方必须放后台线程**。
     */
    fun androidUserAction(action: AndroidUserAction, userId: Int): ProcessActionResult

    /** 读某个进程的等待链（逐线程 state / wchan / syscall）。读不到时返回空结果。 */
    fun detailProcessWaitChain(pid: Int): ProcessWaitChain?

    /**
     * 写一份精简 native 内存转储（ELF core，只含可读映射）到共享存储。
     *
     * 文件名按 Windows 任务管理器习惯用「进程名.DMP」；落盘目录由 UIService 决定，
     * 用户可以在对话框里看到路径与大小；没有 root 时通常会被 EACCES 拒绝。
     *
     * @param name 进程名，只用来拼文件名（内部会替换掉路径分隔符等非法字符）
     */
    fun dumpDetailProcessMemory(pid: Int, startTicks: Long, name: String): ProcessDumpResult

    /**
     * 创建实时内核内存转储。
     *
     * 只有 kthreadd（pid 2）的菜单才会调用；后端从 /proc/kcore 按 ELF 程序头
     * 取内核内存段，或遍历 /proc/<pid>/task/<tid>/stack 导出内核栈。
     * 内核没有开放 /proc/kcore 时返回 [ProcessDumpResult.unsupported]。
     */
    fun dumpKernelMemory(mode: KernelDumpMode): ProcessDumpResult

    /** 某个进程是否还有可用的启动时刻（没有就不能做任何"动手"的操作）。 */
    fun detailProcessIsActionable(pid: Int, startTicks: Long): Boolean

    /**
     * 查这个包在 Android 侧登记的服务记录（「转到服务」用）。
     *
     * 阻塞（要走 shell / root 通道跑一次 dumpsys），**调用方必须放在后台线程**。
     *
     * @return 原始文本；null = 通道不可用或包名不可查询
     */
    fun detailProcessServices(pkg: String): String?

    /**
     * 点了表头某一列：按它排序（同一列再点一次 -> 升降序翻转）。
     *
     * @param columnId null = 恢复原始顺序
     * @return true = 这一列存在且当前可见；false = 被忽略（隐藏列 / 不存在的列）
     */
    fun sortDetailTableBy(columnId: String?, descending: Boolean = true): Boolean

    /**
     * 用户拖表头列边界，改某一列的显示宽度（单位 dp）。
     *
     * 只改显示宽度：列集合、排序、采样需求都不动，所以不会触发一次重新采集。
     * 宽度会被夹到合理区间（太窄看不见字、太宽挤掉别的列都不行）；
     * 拖回出厂宽度等于恢复默认。改完写进 detail_view.json（和可见列同一个存档），下次打开照旧。
     *
     * @param columnId 列 id（见 [DetailColumnId]）；不存在的列直接返回 false
     * @return true = 已记录并入队落盘
     */
    fun setDetailColumnWidth(columnId: String, widthDp: Int): Boolean

    /**
     * 点了某一行：把它设为"当前选中的进程"（传 null 取消选中）。
     *
     * @param pid        行标识
     * @param startTicks 这一行的 start_ticks。PID 会被系统复用，只有 pid + 启动时刻
     *                   才能确认"还是同一个进程"；**0 是合法值**（init 这类开机瞬间起的进程），
     *                   **-1 = 这行没有启动时刻**。
     * @param name       进程名。跨页跳转（服务页 / 用户页）常常拿不到 startTicks，
     *                   这时用 pid + 进程名兜底，避免 PID 复用后选中另一个进程。
     *                   startTicks 已知时以 startTicks 为准。
     */
    fun selectDetailRow(pid: Int?, startTicks: Long = -1L, name: String? = null)

    /**
     * 长按了某一行（或某一格）：把"用户长按的是哪个进程"报给 UIService。
     *
     * 页面负责弹操作菜单，但**必须**先调本方法：
     * 菜单里的结束进程 / 查看属性 / 打开位置都从这里取 pid + startTicks，页面不该自己攒一份。
     */
    fun onDetailRowLongPressed(pid: Int, startTicks: Long = -1L)
}

/**
 * 详细信息页表格：一列（一个统计信息）的定义。
 *
 * 谁提供：[IPageDataApi.detailTable] 里由 UIService 组装；页面只按 [width] 画格子。
 *
 * @param id 稳定 key（排序 / 隐藏都用它；改显示文案不影响调用方），取值见 [DetailColumnId]
 * @param title 表头文字（用户看到的名字）
 * @param numeric 是否按数值排序：true 按 double 比大小，false 按字符串比
 * @param width 列宽（dp）。由 UIService 决定"这一列占多宽"，页面不猜
 */
data class DetailColumn(
    val id: String,
    val title: String,
    val numeric: Boolean = true,
    val width: Int = 96
)

/**
 * 详细信息页表格：一行（一个进程）。
 *
 * 一行 = 一个进程；[values] 的 key 是 [DetailColumn.id]，缺的列显示空串。
 *
 * @param pid 进程号：选中 / 长按 / 排序去重都用它，**不依赖"PID"那一列的文字**
 * @param name 进程短名（用于选中时的标题、对话框文案）
 * @param startTicks 进程启动时刻（start_ticks）。与 [pid] 一起构成行身份：
 *                   PID 会被系统复用，仅凭 pid 认人会认错成另一个进程。
 *                   **0 是合法值**（开机第 0 个 tick 起的进程就是这种，例如 init）；
 *                   **-1 = 未知**（后端没采到这个字段，这类行不能用来结束进程）。
 */
data class ProcessRow(
    val pid: Int,
    val name: String,
    val values: Map<String, String> = emptyMap(),
    val startTicks: Long = -1L,
    /**
     * 这一行所属应用的包名（Android 框架进程才有；Linux 原生进程为 null）。
     *
     * 与 [values] 里 `package_name` 那一格的区别：那一格是"给人看的显示值"（可能被置为
     * 暂无数据文案），这里是**原始包名**，专供图标查询 / 搜索匹配这类需要真值的地方用。
     */
    val packageName: String? = null,
    /** 进程属主 uid；用来推导 Android 用户 id，图标要按用户查。null = 后端没采到。 */
    val uid: Int? = null,
    /**
     * 应用名（`description` 那一格读到的可读名字）。拿不到时为 null，页面退回显示包名。
     *
     * 与 [values] 里 `description` 同源，但这里是原始字符串，方便按包名分组时直接当标题用。
     */
    val packageLabel: String? = null,
    /**
     * 这一行是不是 Android Framework 托管的进程（由 AndroidService.prepareRound 判定）。
     *
     * 进程页靠它区分 "应用/后台" 与 "Android 进程/Linux 进程"；
     * 详细信息页不读这个字段，保持原来的 43 列语义。
     */
    val isAndroidProcess: Boolean = false
) {
    /**
     * 行身份字符串：`pid/startTicks`（startTicks 未知时退化为 `pid`）。
     *
     * 选中高亮、跨轮刷新比对都用它，不要只比 pid。
     */
    fun identity(): String = if (startTicks >= 0L) "$pid/$startTicks" else "$pid"
}

/**
 * 这一行是不是内核线程 kthreadd。
 *
 * 只对 pid 2 + 名称 kthreadd 同时成立的行开放实时内核转储菜单：
 * 界面上其他进程仍是普通的「创建内存转储文件」，不能误把整机内核核心
 * 挂到任意进程的右键菜单里。
 */
/**
 * 名称是不是内核线程 kthreadd。
 *
 * 后端对内核线程走 ps 风格，名称列带方括号（`[kthreadd]`），
 * 所以这里必须把方括号剥掉再比，不能用裸 `kthreadd` 直接判。
 */
internal fun isKernelThreadName(raw: String?): Boolean {

    val name = raw?.trim()?.removeSurrounding("[", "]") ?: return false

    return name == "kthreadd"
}

fun ProcessRow.isKernelDumpTarget(): Boolean = pid == 2 && isKernelThreadName(name)

/**
 * 详细信息页表格的整张快照。
 *
 * 页面每轮刷新拿到一份新的，直接替换上一份即可。
 *
 * @param columns 只包含**当前可见**的列（勾选了哪些就是哪些，所以表宽由 UI 的选择决定）
 * @param allColumns 全部列定义（设计期固定 43 项，顺序也是固定的）。
 *                   给"选择列"对话框画复选框用：页面不需要另外维护一份列清单。
 *                   它不随可见性变化，所以在对话框里可以放心用来做"全量展示"。
 * @param rows 已按 [sortColumnId] 排好序的行（填多少行，表就多高）
 * @param sortColumnId 当前排序的列 id；null = 原始顺序
 * @param sortDescending true = 由高到低
 * @param selectedPid 当前选中的进程号（点行得到；null = 没选）
 * @param selectedStartTicks 选中行的启动时刻（与 selectedPid 一起确认"还是同一个进程"；
 *                           null = 这一行没有启动时刻）
 * @param selectedName 选中行的进程名。跨页跳转拿不到启动时刻时，用它和 pid 一起兜底。
 * @param refreshIntervalMs UIService 建议的刷新间隔（0 = 设置为"已暂停"，只响应操作不自动刷新）
 * @param processScope 当前进程范围（左下角三档的选中项；换档会重新采一次）
 * @param ignoreUpdateSpeed "忽略实时更新速度"是否生效（true = 不自动刷新，只有刷新按钮会采）
 * @param note 数据来源说明（例如"测试数据：仅一行 TEST"、降级原因），页面顶部展示
 */
data class DetailTable(
    val columns: List<DetailColumn> = emptyList(),
    val allColumns: List<DetailColumn> = emptyList(),
    val rows: List<ProcessRow> = emptyList(),
    val sortColumnId: String? = null,
    val sortDescending: Boolean = true,
    val selectedPid: Int? = null,
    val selectedStartTicks: Long? = null,
    val selectedName: String? = null,
    val refreshIntervalMs: Long = 0L,
    val processScope: ProcessScope = ProcessScope.ALL,
    val ignoreUpdateSpeed: Boolean = true,
    val note: String = ""
)

/**
 * 「结束进程」这类操作的执行结果。
 *
 * UI 只关心两件事：成没成、没成的话一句能直接显示的原因。
 * 成败不看"请求发出去了"，只看服务端的回执 status（fake 回执必须当失败处理）。
 *
 * @param ok       true = 服务端确认已执行
 * @param reason   失败原因（给"无法完成该操作。"下面那行用；成功时为空）
 * @param status   服务端回执的 status 原值（排错用，0 = OK）
 */
data class ProcessActionResult(
    val ok: Boolean,
    val reason: String = "",
    val status: Int = 0
)

/**
 * 包级关闭时由页面传下来的一个已知进程。
 *
 * [pid] 与 [startTicks] 必须成对使用：只按 PID 杀会在 PID 复用后误杀别的进程。
 */
data class ProcessKillTarget(
    val pid: Int,
    val startTicks: Long
)

/**
 * 一个进程当前的调度状态（优先级 / 亲和性对话框里显示"现在是什么"）。
 *
 * @param nice       nice 值（-20 最高 … 19 最低）
 * @param policy     Linux 调度策略号（0=OTHER 1=FIFO 2=RR 3=BATCH 5=IDLE 6=DEADLINE）
 * @param affinity   亲和性掩码：第 n 位 = 允许在 CPU n 上跑
 * @param threads    线程数（等待链、亲和性都需要知道规模）
 * @param cpuCount   系统逻辑 CPU 数（对话框据此列出可勾选的核心）
 */
data class ProcessSchedInfo(
    val nice: Int = 0,
    val policy: Int = 0,
    val affinity: Long = 0L,
    val threads: Int = 0,
    val cpuCount: Int = 0
)

/**
 * 等待链里的一条：一个线程正卡在哪里。
 *
 * @param tid    线程号
 * @param state  内核状态字符（R/S/D/Z/T…）
 * @param wchan  内核里正在等待的符号（读不到就是 "-"）
 * @param syscall 当前系统调用（格式 "号 参数…"，读不到是 "-"）
 * @param comm   线程名
 */
data class ProcessWaitEntry(
    val tid: Int,
    val state: Char,
    val wchan: String,
    val syscall: String,
    val comm: String
)

/** 一次等待链查询的结果（线程列表 + 是否被上限截断）。 */
data class ProcessWaitChain(
    val entries: List<ProcessWaitEntry> = emptyList(),
    val limit: Int = 0
) {
    val truncated: Boolean get() = limit > 0 && entries.size >= limit
}

/**
 * 「用户」页：一个进程在用户行下面展开时的一行。
 *
 * @param state 内核状态的中文文案（已挂起 / 正在运行 …）；用户行只在整体挂起时显示
 * @param networkBytesPerSecond null = 取不到（TrafficStats 不支持按 uid 统计）
 */
data class UserProcessRow(
    val pid: Int,
    val name: String,
    val state: String,
    val cpuPercent: Double,
    val memoryBytes: Long,
    val diskBytesPerSecond: Long,
    val networkBytesPerSecond: Long? = null,
    /** 启动时刻：进程操作（结束 / 转储 / 属性 / 转到详细信息）要拿它核对 PID 复用。 */
    val startTicks: Long = -1L,
    /** 进程自己报的 EXE_PATH；没有就为 null。 */
    val exePath: String? = null,
    /** Android 进程所属包名；Linux 原生进程为 null。用户页按它取应用图标。 */
    val packageName: String? = null,
    /**
     * PACKAGE_NAME 列的显示值。packageName 为空时按详细信息页同样的规则从这里兜底取包名
     * （去掉“包名（版本）”这种括号后缀）；没有这一列时为 null。
     */
    val packageDisplayName: String? = null,
    /** GPU 占用百分比；当前后端还没有按进程的 GPU 数据，留 null，接入后填 0..100。 */
    val gpuPercent: Double? = null
)

/**
 * 「用户」页：一行用户（按进程属主 uid 分组）及其全部进程。
 *
 * 分组口径与 Windows 任务管理器的「用户」页对齐：一行 = 一个账户（这里是 uid），
 * 展开后列出属于这个 uid 的进程；数值都是该 uid 下所有进程的和。
 *
 * @param userLabel  账户名，取自进程的「用户」列（`u0_a123 (10123)` 这类）；拿不到时退成 uid
 * @param status     整个用户的状态；空串 = 不显示（只有全部进程都挂起时才写「已挂起」）
 * @param networkBytesPerSecond null = 取不到
 */
data class UserGroupRow(
    val uid: Int,
    val userLabel: String,
    val status: String,
    val cpuPercent: Double,
    val memoryBytes: Long,
    val diskBytesPerSecond: Long,
    val networkBytesPerSecond: Long?,
    /** 该 uid 下所有进程的 GPU 占用之和；没有按进程 GPU 数据时为 null。 */
    val gpuPercent: Double? = null,
    val processes: List<UserProcessRow> = emptyList()
)

/**
 * 「用户」页整张表。
 *
 * @param totalNetworkBytesPerSecond null = 这台机器取不到按用户统计的网络速率
 * @param totalMemoryBytes 所有用户各自全部进程 RSS 之和
 * @param totalGpuPercent 所有用户 GPU 占用之和；全部没有数据时为 null
 * @param memoryCapacityBytes 设备实际内存上限（性能页同一口径）；null = 还没拿到
 */
data class UsersTable(
    val groups: List<UserGroupRow> = emptyList(),
    val totalCpuPercent: Double = 0.0,
    val totalMemoryBytes: Long = 0L,
    val totalDiskBytesPerSecond: Long = 0L,
    val totalNetworkBytesPerSecond: Long? = null,
    val totalGpuPercent: Double? = null,
    val memoryCapacityBytes: Long? = null,
    val refreshIntervalMs: Long = 0L,
    val note: String = ""
)

/**
 * 「用户」页的 Android 视图：一个 Android 用户（多用户 / 工作资料）的汇总。
 *
 * Android 的 uid 编码是 `userId * 100000 + appId`，所以拿进程属主 uid 除 100000
 * 就能把进程归到具体的 Android 用户；这里再按 uid 分组（[groups]）展开成应用。
 *
 * @param appUidCount 该用户名下有运行进程的 uid 个数（不是安装包数：共享 uid 会合并）
 * @param isCurrent   是不是本应用所在的用户（Process.myUid() 推导，不是猜的）
 */
data class AndroidUserSummary(
    val userId: Int,
    val label: String,
    val isCurrent: Boolean,
    val processCount: Int,
    val appUidCount: Int,
    val cpuPercent: Double,
    val memoryBytes: Long,
    val diskBytesPerSecond: Long,
    val networkBytesPerSecond: Long?,
    val groups: List<UserGroupRow> = emptyList(),
    /** 已连接 / 运行中；空串 = 不显示（未知 uid 不冒充状态）。 */
    val status: String = "",
    /** 这个用户是不是 in running 状态；用户页只列 true 的。 */
    val running: Boolean = true,
    /** 该 Android 用户下所有应用的 GPU 占用之和；没有按进程 GPU 数据时为 null。 */
    val gpuPercent: Double? = null
)

/** 用户页长按用户菜单里的账户动作（都走 ActivityManager / UserManager 的系统接口）。 */
enum class AndroidUserAction {
    /** 先 startUserInBackground，再 switchUser。 */
    CONNECT,

    /** stopUser。 */
    STOP,

    /** switchUser。 */
    SWITCH
}

/**
 * 「用户」页的 Android 视图整张表。
 *
 * @param totalNetworkBytesPerSecond null = 取不到按用户统计的网络速率
 * @param totalMemoryBytes 所有 Android 用户各自全部进程 RSS 之和
 * @param totalGpuPercent 所有 Android 用户 GPU 占用之和；全部没有数据时为 null
 * @param memoryCapacityBytes 设备实际内存上限（性能页同一口径）；null = 还没拿到
 * @param systemMemoryPercent 整机内存使用率（已用 / 总量，0..100），与性能页内存小图同一帧、同一口径；
 *        null = 性能帧缺已用或总量。表头“内存”汇总显示它，不再拿所有用户 RSS 相加。
 */
data class AndroidUsersTable(
    val users: List<AndroidUserSummary> = emptyList(),
    val totalUsers: Int = 0,
    val totalProcessCount: Int = 0,
    val totalCpuPercent: Double = 0.0,
    val totalMemoryBytes: Long = 0L,
    val totalDiskBytesPerSecond: Long = 0L,
    val totalNetworkBytesPerSecond: Long? = null,
    val totalGpuPercent: Double? = null,
    val memoryCapacityBytes: Long? = null,
    val systemMemoryPercent: Float? = null,
    val refreshIntervalMs: Long = 0L
)

/**
 * 实时内核转储的两种模式。数值就是后端协议里的 mode。
 *
 * - FULL  ：完整实时内核内存转储（/proc/kcore 的全部 PT_LOAD 段）
 * - STACK ：内核堆栈内存转储（逐线程导出 /proc/<pid>/task/<tid>/stack）
 */
enum class KernelDumpMode(val code: Int, val fileSuffix: String) {
    FULL(1, "core"),
    STACK(2, "stack.txt")
}

/**
 * 内存转储的结果。
 *
 * @param path       写到哪里（应用私有目录下的绝对路径）
 * @param bytes      实际写入的字节数
 * @param segments   写了几个内存段
 * @param permissionDenied 失败原因是存储权限不够（EACCES/EPERM）：
 *                   普通权限模式下可以据此再申请一次「所有文件访问」后重试
 * @param kernelMode 非空表示这是一次实时内核转储
 * @param unsupported 内核没有开放 /proc/kcore，或读不出任何内核内存段
 */
data class ProcessDumpResult(
    val ok: Boolean,
    val path: String = "",
    val bytes: Long = 0L,
    val segments: Int = 0,
    val reason: String = "",
    val permissionDenied: Boolean = false,
    val kernelMode: KernelDumpMode? = null,
    val unsupported: Boolean = false
)

/**
 * 详细信息页的列 id 常量表。
 *
 * 为什么单独放一份：字段名在 UI（表头文案）、UIService（组装）、上游（填值）三处都要写，
 * 手打字符串迟早拼错一个字母，然后表现为"某一列永远是空的"。
 * 这份常量只固定 key，**不固定显示文案**（文案在 UIService 的列定义里）。
 */
object DetailColumnId {

    const val NAME = "name"
    const val PACKAGE_NAME = "package_name"
    const val PID = "pid"
    const val STATE = "state"
    const val USER = "user"
    const val SESSION = "session"
    const val PGID = "pgid"
    const val CGROUP = "cgroup"
    const val CPU_USAGE = "cpu_usage"
    const val CPU_TIME = "cpu_time"
    const val CPU_CYCLES = "cpu_cycles"
    const val RSS = "rss"
    const val PEAK_RSS = "peak_rss"
    const val RSS_DELTA = "rss_delta"
    const val ACTIVE_PRIVATE_RSS = "active_private_rss"
    const val PRIVATE_RSS = "private_rss"
    const val SHARED_RSS = "shared_rss"
    const val VSS = "vss"
    const val PAGE_FAULTS = "page_faults"
    const val PAGE_FAULTS_DELTA = "page_faults_delta"
    const val NICE = "nice"
    const val ANDROID_PRIORITY = "android_priority"
    const val FD_COUNT = "fd_count"
    const val THREAD_COUNT = "thread_count"
    const val IO_READ_COUNT = "io_read_count"
    const val IO_WRITE_COUNT = "io_write_count"
    const val IO_READ_BYTES = "io_read_bytes"
    const val IO_WRITE_BYTES = "io_write_bytes"
    const val EXE_PATH = "exe_path"
    const val CMDLINE = "cmdline"
    const val SELINUX = "selinux"
    const val TARGET_SDK = "target_sdk"
    const val PLATFORM = "platform"
    const val ARCH = "arch"
    const val IS_ADMIN = "is_admin"
    const val DESCRIPTION = "description"
    const val NX_PROTECT = "nx_protect"
    const val GPU_USAGE = "gpu_usage"
    const val GPU_ENGINE = "gpu_engine"
    const val GPU_DEDICATED_MEM = "gpu_dedicated_mem"
    const val GPU_SHARED_MEM = "gpu_shared_mem"
    const val CET_PROTECT = "cet_protect"
    const val ISOLATION = "isolation"

    /**
     * Android 包的签名发布者（证书 Subject 的 O / OU / CN）。
     *
     * 这一格只由 AndroidService 在内存里补，不进 Linux 的 43 位掩码协议，
     * 也不参与详细信息页的固定列定义；进程页扩展列单独读它。
     */
    const val PUBLISHER = "publisher"
}

/**
 * 两个上游服务的输出快照。
 *
 * - [android] AndroidService 的输出：启动参数、身份探测结果、取数调用记录；
 * - [linux] LinuxService 的输出：ELF 后端的 READY / OK / DATA / ERR 协议应答。
 */
data class UpstreamOutput(
    val android: String = "",
    val linux: String = ""
)

// ============================================================
// 浮窗（实现：UIService.kt · OVERLAY v1 实验功能）
// ============================================================

/**
 * 浮窗能力：把现有页面搬到"其他应用上方"的窗口里。
 *
 * ！！这是可整体回退的实验功能：删掉本接口 + OverlayHost.kt + OverlayContent.kt
 * ！！+ UIService 的 ⑦ 分区即可（清单在 OverlayHost.kt 文件头）。
 *
 * 谁在调用：
 * - 设置页：判断有没有权限、跳系统权限页、提示重启；
 * - MainActivity：判断这次启动要不要走浮窗模式；
 * - UIService：自己维护窗口的显示与关闭。
 */
interface IOverlayApi {

    /**
     * 是否已被授予"显示在其他应用上层"权限（SYSTEM_ALERT_WINDOW）。
     *
     * 注意：这是"特殊应用权限"，没有运行时申请接口，只能引导用户去系统设置里开。
     */
    fun hasOverlayPermission(): Boolean

    /** 跳系统"悬浮窗管理"页的 Intent（带 package:，直达本应用那个开关）。 */
    fun overlayPermissionIntent(): Intent

    /**
     * 是否已被授予无障碍权限（本应用的无障碍服务在系统里被启用）。
     *
     * 注意：这个权限同样没有运行时申请接口，用户只能去系统无障碍设置页手动打开；
     * 判定统一走 [com.android.taskmanager.service.A11yTopWindow.isEnabled]。
     */
    fun hasAccessibilityPermission(): Boolean

    /** 跳系统无障碍设置页的 Intent（这个权限没有"直达本应用"的公开入口）。 */
    fun accessibilityPermissionIntent(): Intent

    /**
     * 显示浮窗。
     *
     * @param page 首屏页面名（"进程" / "性能" / …），空串则用设置里的默认起始页
     * @return 是否成功挂上窗口（没权限 / 系统拒绝时为 false）
     */
    fun showOverlay(page: String): Boolean

    /** 关闭浮窗（不改设置，下次启动仍会按设置重建）。 */
    fun hideOverlay()

    /** 浮窗当前是否正在显示。 */
    val isOverlayShowing: Boolean
}

// ============================================================
// 页面实现状态（实现：各 ui 页面文件自报 + MainActivity.kt 汇总）
// ============================================================

/**
 * 页面实现状态。
 *
 * 谁在用它：MainActivity 的 PageContent() 在进入页面之前先问一次状态，
 * 决定是渲染真实页面、还是渲染占位提示。**页面不清空、不抛异常，只是不被路由进去。**
 *
 * 怎么用：每个页面的文件顶部声明一个 `XxxPageState`，默认 NOT_IMPLEMENTED；
 * 这个页面写完那天，把它改成 IMPLEMENTED 一行即可，MainActivity 不用动。
 * （所以这里刻意不做"接口"，不做运行时反射：一眼能看到每个页的实现进度。）
 *
 * 为什么不合并成布尔：缺权限是"以后可能支持"，没写是"现在不可能支持"，
 * 两种情况的提示文案与后续动作不同，混成一个 false 会误导用户去折腾权限。
 */
enum class PageState {

    /** 已实现：正常渲染页面内容（仍会再过一次设备能力探测，见 isPageSupported）。 */
    IMPLEMENTED,

    /** 尚未实现：MainActivity 只渲染"此页面不受支持"占位，不进入页面。 */
    NOT_IMPLEMENTED,

    /** 已实现但当前设备 / 系统环境不具备能力（例如缺 Root / Shizuku 授权）。 */
    UNAVAILABLE
}
