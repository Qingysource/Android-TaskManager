package com.android.taskmanager.manager

/**
 * 页面数据快照缓存 —— 只保存"最后一帧列表数据"，不保存排序草稿 / 对话框 / 滚动位置。
 *
 * 为什么要放在进程级：
 * - 横竖屏切换会重建 Activity 和整棵 Compose 树，页面里的 `remember` 全部归零；
 * - 浮窗切回主界面、切页再回来也会把当前组合销毁；
 * - 但这些都是同一个应用进程，进程级对象能活下来。
 *
 * 页面首帧先从 [get] 取上一帧直接画出来，再照原节奏向 UIService 要新数据；
 * 新数据到了就用 [put] 覆盖。这样不会出现"转屏 / 切浮窗回来先白屏 spinner"。
 *
 * 只存内存，不落盘：列表数据变化快，写盘既慢又容易让用户看到过期几分钟的行。
 * 进程被杀后缓存清空，下一次冷启动重新采，这是预期行为。
 */
object PageDataCache {

    private val values = HashMap<String, Any>()

    @Synchronized
    fun <T : Any> get(key: String): T? = values[key] as? T

    @Synchronized
    fun put(key: String, value: Any?) {

        if (value == null) {
            values.remove(key)
        } else {
            values[key] = value
        }
    }

    @Synchronized
    fun clear(key: String) {
        values.remove(key)
    }
}

/** 缓存键；一个页面一个，避免不同页面的表格类型互相覆盖。 */
object PageDataKey {

    const val SERVICES = "page.services"

    const val APP_HISTORY = "page.app_history"

    const val STARTUP = "page.startup"

    const val USERS = "page.users"

    const val DETAILS = "page.details"

    const val DEVICE_DETAIL = "page.device_detail"

    /** 进程页的轻量分组快照（ProcessOverviewTable）。 */
    const val PROCESS = "page.process"
}
