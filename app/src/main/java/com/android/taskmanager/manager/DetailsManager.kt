package com.android.taskmanager.manager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 详细信息页顶部两枚图标对应的动作。 */
enum class DetailsToolbarAction {
    END_TASK,
    PROPERTIES
}

/**
 * 详细信息页顶栏图标要用的状态。
 *
 * 结束任务沿用页面原有的 pid + 启动时刻双重确认口径；属性只要求当前有选中行。
 * 两者都只作用于当前选中的进程，宿主不自行复制选中逻辑。
 */
data class DetailsToolbarState(
    val hasSelectedProcess: Boolean = false,
    val canEndTask: Boolean = false
) {

    val canProperties: Boolean
        get() = hasSelectedProcess
}

/** 详细信息页管理器：宿主画图标，页面发布选中行并执行结束 / 属性动作。 */
class DetailsManager {

    private val _toolbar = MutableStateFlow(DetailsToolbarState())

    val toolbar: StateFlow<DetailsToolbarState> = _toolbar.asStateFlow()

    @Volatile
    private var actionHandler: ((DetailsToolbarAction) -> Unit)? = null

    fun requestAction(action: DetailsToolbarAction) {
        actionHandler?.invoke(action)
    }

    internal fun publish(state: DetailsToolbarState) {
        _toolbar.value = state
    }

    internal fun bind(handler: (DetailsToolbarAction) -> Unit) {
        actionHandler = handler
    }

    internal fun unbind() {
        actionHandler = null
    }
}
