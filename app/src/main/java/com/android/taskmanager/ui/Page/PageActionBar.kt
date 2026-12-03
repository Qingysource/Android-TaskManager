/**
 * 页面操作栏（宿主级）。
 *
 * 这里只负责"把页面发布出来的动作按页面顺序摆出来"：
 * - 页面管理器提供可用态与动作枚举；
 * - 页面自己提供图标组合与动作处理函数；
 * - 宿主只决定这一条画在哪。
 *
 * 目前只有浮窗用它：浮窗没有输入法，不画搜索框，但结束任务、效率模式、
 * 服务启停、用户管理等按钮仍然要保留。主界面横竖屏仍由 MainActivity
 * 把按钮放在原来的标题栏位置，不受这里影响。
 */
package com.android.taskmanager

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.manager.StartupAppToolbarAction

/** 操作栏的宿主：主界面和浮窗只在"有没有详细信息路由"这类能力上不同。 */
internal enum class PageActionBarHost {
    MAIN,
    OVERLAY
}

/**
 * 这一页有没有操作栏。
 *
 * 设置 / 调试没有需要宿主摆放的按钮，返回 false，宿主不画空条；
 * 其余页面的按钮都由对应页面管理器发布。
 */
internal fun pageHasActionBar(pageKey: String): Boolean = when (pageKey) {
    SettingsCatalog.PAGE_PROCESSES,
    SettingsCatalog.PAGE_PERFORMANCE,
    SettingsCatalog.PAGE_APP_HISTORY,
    SettingsCatalog.PAGE_STARTUP,
    SettingsCatalog.PAGE_USERS,
    SettingsCatalog.PAGE_DETAILS,
    SettingsCatalog.PAGE_SERVICES -> true

    else -> false
}

/**
 * 通用操作栏。
 *
 * 没有操作栏的页面直接不占高度；有操作栏时固定 44dp，下面补一条分隔线，
 * 这样主界面和浮窗都不用再各自处理"这一页要不要画线"。
 */
@Composable
internal fun PageActionBar(
    pageKey: String,
    host: PageActionBarHost,
    onOpenDeviceDetail: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    if (!pageHasActionBar(pageKey)) return

    val context = LocalContext.current

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column {

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (pageKey) {

                    SettingsCatalog.PAGE_STARTUP -> {
                        val manager = remember { PageManagers.startup() }
                        val state by manager.toolbar.collectAsState()

                        state.bootUptimeMs?.let { uptime ->
                            Text(
                                text = AppStrings.s(
                                    R.string.startup_uptime,
                                    formatBootUptime(uptime)
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )

                            Spacer(Modifier.width(8.dp))
                        } ?: Spacer(Modifier.weight(1f))

                        StartupAppToolbarIcons(
                            state = state,
                            onAction = manager::requestAction
                        )

                        Spacer(Modifier.width(4.dp))

                        StartupOverflowMenu(
                            hasSelection = state.canSearchOnline,
                            onSearchOnline = {
                                manager.requestAction(StartupAppToolbarAction.ONLINE_SEARCH)
                            }
                        )
                    }

                    SettingsCatalog.PAGE_SERVICES -> {
                        val manager = remember { PageManagers.services() }
                        val state by manager.toolbar.collectAsState()

                        Spacer(Modifier.weight(1f))

                        ServiceToolbarIcons(
                            state = state,
                            onAction = manager::requestAction,
                            showGotoDetails = host == PageActionBarHost.MAIN
                        )
                    }

                    SettingsCatalog.PAGE_USERS -> {
                        val manager = remember { PageManagers.users() }
                        val state by manager.toolbar.collectAsState()

                        Spacer(Modifier.weight(1f))

                        UsersToolbarIcons(
                            state = state,
                            onAction = manager::requestAction
                        )
                    }

                    SettingsCatalog.PAGE_DETAILS -> {
                        val manager = remember { PageManagers.details() }
                        val state by manager.toolbar.collectAsState()

                        Spacer(Modifier.weight(1f))

                        DetailsToolbarIcons(
                            state = state,
                            onAction = manager::requestAction
                        )
                    }

                    SettingsCatalog.PAGE_PROCESSES -> {
                        Spacer(Modifier.weight(1f))

                        // 进程页的按钮自己读全局选中态，宿主不复制它的判断。
                        ProcessToolbarIcons()
                    }

                    SettingsCatalog.PAGE_PERFORMANCE -> {
                        val manager = remember { PageManagers.performance(context) }

                        Spacer(Modifier.weight(1f))

                        // 浮窗没有设备详细信息整页路由，这一颗只在主界面出现。
                        if (onOpenDeviceDetail != null) {
                            PerformanceDetailEntry(onOpen = onOpenDeviceDetail)
                        }

                        PerformanceOverflowMenu(
                            onCopyChart = { manager.requestCopyChart() },
                            onOpenResourceMonitor = { manager.openResourceMonitor() }
                        )
                    }

                    SettingsCatalog.PAGE_APP_HISTORY -> {
                        val manager = remember { PageManagers.appHistory(context) }
                        val selectedPackage by manager.selectedPackage.collectAsState()

                        Spacer(Modifier.weight(1f))

                        AppHistoryOverflowMenu(
                            hasSelection = selectedPackage != null,
                            onOpenApp = { manager.openSelectedApp() }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}
