package com.android.taskmanager.manager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 用户页顶部三个图标分别对应的动作；页面自己决定动作在当前选中行上是否成立。 */
enum class UsersToolbarAction {
    DISCONNECT,
    MANAGE_ACCOUNTS,
    OPEN_LOCATION,
    SEARCH_ONLINE
}

/**
 * 用户页顶栏图标要用的状态。
 *
 * 和启动应用页 / 服务页一样：图标由宿主画在搜索框右边，页面只发布“当前选中了什么”。
 * 断开连接只认用户行；打开文件位置只认进程行；在线搜索允许在用户行上点击，
 * 但页面收到动作后会因为不是进程而直接返回，不做任何事。
 */
data class UsersToolbarState(
    val hasSelection: Boolean = false,
    val hasSelectedUser: Boolean = false,
    val hasSelectedProcess: Boolean = false,
    val selectedProcessCanOpenLocation: Boolean = false,
    val busy: Boolean = false
) {

    val canDisconnect: Boolean
        get() = hasSelectedUser && !busy

    val canOpenLocation: Boolean
        get() = hasSelectedProcess && selectedProcessCanOpenLocation && !busy

    /** 用户行也允许点，以便与 Windows 的“可点击但无动作”一致；无选中时置灰。 */
    val canSearchOnline: Boolean
        get() = hasSelection && !busy
}

/**
 * 用户页管理器：页面发布选中行状态，宿主把图标点击转回页面。
 *
 * 不把“怎么断开 / 怎么打开位置”搬进宿主：用户行和进程行的判断、二选一位置对话框、
 * 外部搜索都仍需页面里的现有实现。
 */
class UsersManager {

    private val _toolbar = MutableStateFlow(UsersToolbarState())

    val toolbar: StateFlow<UsersToolbarState> = _toolbar.asStateFlow()

    @Volatile
    private var actionHandler: ((UsersToolbarAction) -> Unit)? = null

    fun requestAction(action: UsersToolbarAction) {
        actionHandler?.invoke(action)
    }

    internal fun publish(state: UsersToolbarState) {
        _toolbar.value = state
    }

    internal fun bind(handler: (UsersToolbarAction) -> Unit) {
        actionHandler = handler
    }

    internal fun unbind() {
        actionHandler = null
    }
}
