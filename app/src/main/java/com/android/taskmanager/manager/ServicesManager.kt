package com.android.taskmanager.manager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 服务页顶部工具栏动作：三枚启停按钮 + 「更多」菜单。 */
enum class ServiceToolbarAction {
    START,
    STOP,
    RESTART,
    SEARCH_ONLINE,
    GOTO_DETAILS
}

/**
 * 服务页顶部工具栏要用的状态。
 *
 * 是否有选中行、选中行的运行态 / 是否启用 / 有没有 PID 由页面发布；宿主不复制业务判断。
 */
data class ServiceToolbarState(
    val hasSelection: Boolean = false,
    val selectedHasPid: Boolean = false,
    val selectedRunning: Boolean? = null,
    val selectedEnabled: Boolean = false,
    val busy: Boolean = false
) {

    /** 开始：有选中、服务未被禁用、当前不在运行（未知也按可尝试处理，与长按菜单一致）。 */
    val canStart: Boolean
        get() = hasSelection && selectedEnabled && selectedRunning != true && !busy

    /** 停止 / 重启：只有确认正在运行才可用。 */
    val canStop: Boolean
        get() = hasSelection && selectedRunning == true && !busy

    val canRestart: Boolean
        get() = hasSelection && selectedRunning == true && !busy

    /** 在线搜索只要求有选中服务，不需要它正在运行。 */
    val canSearchOnline: Boolean
        get() = hasSelection

    /** 转到详细信息需要拿到选中服务的承载进程 PID，且不能在启停命令执行中切页。 */
    val canGotoDetails: Boolean
        get() = hasSelection && selectedHasPid && !busy
}

/**
 * 服务页管理器。
 *
 * 只保存页面发布的状态、把宿主的点击转交给页面注册的处理函数；
 * 启停 / 重启 / 在线搜索 / 跳转详细信息的业务实现仍留在服务页，宿主不持有业务逻辑。
 */
class ServicesManager {

    private val _toolbar = MutableStateFlow(ServiceToolbarState())

    val toolbar: StateFlow<ServiceToolbarState> = _toolbar.asStateFlow()

    @Volatile
    private var actionHandler: ((ServiceToolbarAction) -> Unit)? = null

    fun requestAction(action: ServiceToolbarAction) {
        actionHandler?.invoke(action)
    }

    internal fun publish(state: ServiceToolbarState) {
        _toolbar.value = state
    }

    internal fun bind(handler: (ServiceToolbarAction) -> Unit) {
        actionHandler = handler
    }

    internal fun unbind() {
        actionHandler = null
    }
}
