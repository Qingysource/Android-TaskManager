package com.android.taskmanager

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 页面 → MainActivity 的搜索栏清空接口。
 *
 * 为什么不能只清 UIService：页面过滤读的是 UIService 里的搜索词，但标题栏输入框
 * 还持有 MainActivity 自己的一份状态。只清前者会让页面恢复成全量列表，输入框却
 * 还显示着旧关键字。所以页面点「重置筛选器」时两边都要清：页面自己清 UIService，
 * 同时通过这里请求 MainActivity 把输入框清空。
 *
 * 浮窗（没有 MainActivity 宿主）也会发这个请求，只是没人接；UIService 那份仍然清了，
 * 浮窗里的列表照样会恢复。
 */
object PageSearchClearBus {

    private val requests = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** MainActivity 订阅；事件内容是发生清空请求的页面稳定 key。 */
    val clearRequests = requests.asSharedFlow()

    /** 页面调用：请求清空这一页的搜索栏。 */
    fun requestClear(pageKey: String) {
        requests.tryEmit(pageKey)
    }
}
