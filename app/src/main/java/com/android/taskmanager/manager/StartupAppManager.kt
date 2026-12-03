package com.android.taskmanager.manager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 启动应用页动作。
 *
 * 图标由宿主的通用操作栏（MainActivity / 浮窗共用）画出，但“启用 / 禁用 / 打开应用设置”
 * 的具体处理必须留在启动应用页里 —— 宿主只发动作，不复制页面逻辑。
 */
enum class StartupAppToolbarAction {
    ENABLE,
    DISABLE,
    PROPERTIES,

    /**
     * 右上角溢出菜单里的「在线搜索」。
     *
     * 查询词只有页面能拼：它要拿选中行的命令行首段（进程名/可执行文件名）
     * 加上表格里显示的应用名。宿主只发这个动作。
     */
    ONLINE_SEARCH
}

/**
 * 顶栏三个图标要用的页面状态。
 *
 * 只有页面自己知道当前选中了哪一行、该行是启用还是禁用、是否正在执行操作，
 * 所以由页面发布，宿主只读。
 */
data class StartupAppToolbarState(
    val hasSelection: Boolean = false,
    val selectedEnabled: Boolean = false,
    val busy: Boolean = false,

    /**
     * 开机时长：浮窗以前画在页面自带的工具条上，现在工具条统一收到宿主动作栏，
     * 这一小段信息跟着状态一起走，页面仍然是唯一的数据来源。
     */
    val bootUptimeMs: Long? = null
) {

    val canEnable: Boolean
        get() = hasSelection && !selectedEnabled && !busy

    val canDisable: Boolean
        get() = hasSelection && selectedEnabled && !busy

    val canOpenProperties: Boolean
        get() = hasSelection

    /** 在线搜索只依赖“有没有选中行”，不受启用/禁用忙碌状态影响。 */
    val canSearchOnline: Boolean
        get() = hasSelection
}

/**
 * 启动应用页管理器。
 *
 * 它只做两件事：保存页面发布的状态、把宿主的点击转交给页面注册的处理函数。
 * 不持有 Context，也不碰数据采集；真正的启用 / 禁用仍走页面的现有逻辑。
 */
class StartupAppManager {

    private val _toolbar = MutableStateFlow(StartupAppToolbarState())

    val toolbar: StateFlow<StartupAppToolbarState> = _toolbar.asStateFlow()

    /**
     * 本进程内刚由页面改过的启动项状态。
     *
     * 系统在 `pm disable/enable` 之后不会立刻刷新调用方进程里的
     * PackageManager 组件缓存，重新查询仍会拿到旧值。这里记录“命令已经
     * 成功、真实状态就是目标值”的结果，页面用它覆盖旧表，保证下一次长按
     * 菜单读到新状态。进程重启后缓存自然重建，覆盖表为空。
     */
    private val _enabledOverrides =
        MutableStateFlow<Map<String, StartupEnabledOverride>>(emptyMap())

    val enabledOverrides: StateFlow<Map<String, StartupEnabledOverride>> =
        _enabledOverrides.asStateFlow()

    internal fun recordEnabled(packageName: String, enabled: Boolean, atMs: Long) {
        _enabledOverrides.value = _enabledOverrides.value +
            (packageName to StartupEnabledOverride(enabled, atMs))
    }

    @Volatile
    private var actionHandler: ((StartupAppToolbarAction) -> Unit)? = null

    /** 宿主点击图标时调用；页面不在组合中时静默忽略。 */
    fun requestAction(action: StartupAppToolbarAction) {
        actionHandler?.invoke(action)
    }

    internal fun publish(state: StartupAppToolbarState) {
        _toolbar.value = state
    }

    internal fun bind(handler: (StartupAppToolbarAction) -> Unit) {
        actionHandler = handler
    }

    internal fun unbind() {
        actionHandler = null
    }
}

/** 一条页面自己确认过的启动项状态；atMs 用于禁用时间列。 */
data class StartupEnabledOverride(
    val enabled: Boolean,
    val atMs: Long
)
