/**
 * 页面搜索统一入口。
 *
 * 包含：
 * - [PageSearchKeys]：各页在搜索接口里的稳定 key；
 * - [PageSearchClearBus]：页面请求宿主清空标题栏搜索框的事件；
 * - [SearchMatcher]：所有页面共用的多词“与”匹配规则。
 *
 * 三者本来是一套搜索协议：页面按 key 存取搜索词，用 matcher 过滤，
 * 点重置时通过 bus 通知宿主清输入框。
 */
package com.android.taskmanager

import java.util.Locale
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

// ============================================================
// 页面搜索 key
// ============================================================

/**
 * 各页在搜索接口里的稳定 key。
 *
 * 不能用界面标题做 key：标题会随语言变，切语言后搜索词会"丢"，
 * 页面按一个 key 读、MainActivity 按另一个 key 写，也就永远搜不出来。
 *
 * 这些值与 [SettingsCatalog.PAGE_*] 共用同一套英文 code，不显示给用户；
 * 改一处等于改存储、路由与搜索，三处不会再错位。
 */
object PageSearchKeys {

    const val PROCESSES = SettingsCatalog.PAGE_PROCESSES
    const val PERFORMANCE = SettingsCatalog.PAGE_PERFORMANCE
    const val APP_HISTORY = SettingsCatalog.PAGE_APP_HISTORY
    const val STARTUP = SettingsCatalog.PAGE_STARTUP
    const val USERS = SettingsCatalog.PAGE_USERS
    const val DETAILS = SettingsCatalog.PAGE_DETAILS
    const val SERVICES = SettingsCatalog.PAGE_SERVICES
    const val DEBUG = SettingsCatalog.PAGE_DEBUG
    const val SETTINGS = SettingsCatalog.PAGE_SETTINGS
}

// ============================================================
// 搜索框清空事件
// ============================================================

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

// ============================================================
// 搜索匹配规则
// ============================================================

/**
 * 页面搜索的统一匹配口径。
 *
 * 所有页面的搜索框都走这里，避免每页各写一套：
 * - 字段：进程名 / PID / 发布者（包名）等，由调用方传进来；
 * - 关键字按空白拆成多个词，所有词都要在某个字段里出现（多词是"与"关系）；
 * - 忽略大小写；空关键字视为不过滤。
 *
 * 注意：不要把「用户 ID」「用户名」这类分组字段传给这里。用户页搜 "1" 时
 * 应该匹配所有用户下 PID / 名称 / 包名含 1 的进程，而不是只留下 uid=1。
 */
object SearchMatcher {

    fun matches(query: String, vararg fields: String?): Boolean {

        val tokens = query
            .trim()
            .lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        if (tokens.isEmpty()) return true

        val haystacks = fields.mapNotNull { field ->
            val lower = field?.lowercase(Locale.ROOT)
            if (lower.isNullOrEmpty()) null else lower
        }

        return tokens.all { token -> haystacks.any { it.contains(token) } }
    }
}
