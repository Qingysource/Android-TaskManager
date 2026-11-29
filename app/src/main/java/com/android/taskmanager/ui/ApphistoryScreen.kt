/**
 * ============================================================
 * 应用历史记录页（Windows 任务管理器 App history 风格）
 * ============================================================
 *
 * 口径（来自用户）：
 * - 列表：本机安装的全部应用，含系统应用（PackageManager.getInstalledApplications，
 *   AndroidManifest 已声明 QUERY_ALL_PACKAGES）；
 * - CPU 时间：同一软件包名下所有进程自本页开账以来的 CPU 增量之和
 *   （C 后端 /proc/<pid>/stat 的 utime+stime 累计值采增量，pid+startTicks 认进程，
 *   进程退出后保留已累加值，不每秒把累计值直接相加）；
 * - 网络语义（按该行 uid 统计，取不到对应分量显示「—」，不拿 0 冒充）：
 *     网络       = 移动(rx+tx) + Wi-Fi(rx+tx)
 *     按流量计费 = 移动(rx+tx)
 *     不按流量计费 = Wi-Fi(rx+tx)
 *     下载       = 移动 rx + Wi-Fi rx
 *     上载       = 移动 tx + Wi-Fi tx
 *   数据源是 NetworkStatsManager.queryDetailsForUid（按 uid），前提是 appop
 *   GET_USAGE_STATS 已授予（进页面时由提权通道 `appops set ... allow` 自动授予）。
 * - 通知：Android 没有系统级历史通知计数，模型里 [AppHistoryRow.notificationCount]
 *   恒为 null，界面显示「—」；不为此列新增权限或通知监听服务。
 * - 性能：只在页面可见时轮询，离开页面即停（LaunchedEffect 随组合结束取消），
 *   不常驻高频采样线程。
 *
 * 列顺序（表头单行）：名称 | CPU 时间 | 网络 | 按流量计费的网络 | 通知
 * | 不按流量计费的网络 | 下载 | 上载。名称固定不可隐藏；其余 7 项默认只开
 * CPU 时间 / 网络 / 通知，用户可在「选择列」里勾选其他列。选择结果持久化在
 * 页面专属存档 files/config/AppHistory.json（[AppHistoryViewStore]），
 * 表头 / 行 / 总宽度按可见列动态计算。存档不存在或损坏时写回默认三列。
 *
 * 取数入口：UIService.appHistoryTable()（IPageDataApi），页面不自己调上游。
 */
package com.android.taskmanager

import android.content.Context
import android.content.Intent
import android.provider.Settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import com.android.taskmanager.data.AppHistoryRow
import com.android.taskmanager.data.AppHistoryTable
import com.android.taskmanager.data.ProcessIconCache
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.service.AppHistoryViewStore
import com.android.taskmanager.SettingsCatalog
import com.android.taskmanager.service.UIService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页面实现状态：MainActivity 的路由据此决定渲染还是占位。 */
val ApphistoryPageState: PageState = PageState.IMPLEMENTED

/** 本页轮询间隔：只在页面可见时跑；离开组合即停。 */
/**
 * 「实时更新速度 = 已暂停」以及服务未就绪时的空闲心跳。
 *
 * 自动刷新的真实间隔不写死在这里，统一由 UIService.uiRefreshIntervalMs() 按设置页下发；
 * 这个常量只负责让暂停状态下的循环继续转，换档后能自动恢复。
 */
private const val APP_HISTORY_IDLE_POLL_MS = 1_000L

/** 应用历史记录页的默认可见列：名称固定，其余默认只开 CPU 时间 / 网络 / 通知。 */
private val APP_HISTORY_DEFAULT_VISIBLE_COLUMNS = setOf(
    AppHistoryColumn.NAME,
    AppHistoryColumn.CPU,
    AppHistoryColumn.NETWORK,
    AppHistoryColumn.NOTIFICATION
)

/**
 * 本页的列定义，枚举顺序就是表头 / 对话框里的展示顺序。
 *
 * @param fixed true = 固定显示、不出现在「选择列」里（只有名称列）
 * @param widthDp 这一列的显示宽度；表头 / 行 / 总宽度都按可见列的宽度现算
 */
private enum class AppHistoryColumn(
    val labelRes: Int,
    val widthDp: Int,
    val fixed: Boolean = false
) {
    NAME(R.string.app_history_col_name, 220, fixed = true),
    CPU(R.string.app_history_col_cpu, 90),
    NETWORK(R.string.app_history_col_network, 90),
    METERED(R.string.app_history_col_metered, 130),
    NOTIFICATION(R.string.app_history_col_notification, 90),
    UNMETERED(R.string.app_history_col_unmetered, 150),
    DOWNLOAD(R.string.app_history_col_download, 90),
    UPLOAD(R.string.app_history_col_upload, 90)
}

/** 应用历史记录页面入口，由 MainActivity 的 PageContent() 调用。 */
@Composable
fun ApphistoryScreen() {

    val context = LocalContext.current

    val scope = rememberCoroutineScope()

    // 行选择由进程级管理器持有：MainActivity 右上角菜单也要看同一份选中包名。
    val appHistoryManager = remember { PageManagers.appHistory(context) }

    val selectedPackage by appHistoryManager.selectedPackage.collectAsState()

    // 离开页面就清空：下次刚切进来时没有任何选中项，菜单里的“打开应用”默认禁用。
    DisposableEffect(appHistoryManager) {
        onDispose { appHistoryManager.clearSelection() }
    }

    var table by remember { mutableStateOf<AppHistoryTable?>(null) }

    val initialView = remember { loadAppHistoryView(context) }

    var visibleColumns by remember { mutableStateOf(initialView.visibleColumns) }

    var columnWidths by remember { mutableStateOf(initialView.columnWidths) }

    var columnMenuVisible by remember { mutableStateOf(false) }

    // 长按某一行弹出的「切换到」菜单目标
    var switchTarget by remember { mutableStateOf<AppHistoryRow?>(null) }

    val listState = rememberLazyListState()

    val horizontalState = rememberScrollState()

    // 默认按名称升序；点其他列首次降序、再点升序，空值恒排最后。
    // sortTouched 只负责「表头箭头」：默认名称排序属于隐式状态，名称列上不画箭头，
    // 用户真的点过表头之后才显示当前排序列和升降序。
    var sortColumn by remember { mutableStateOf(AppHistoryColumn.NAME) }
    var sortAscending by remember { mutableStateOf(true) }
    var sortTouched by remember { mutableStateOf(false) }

    // 每次进页面都从表格左上角开始，不沿用上次横向滚动位置
    LaunchedEffect(Unit) { horizontalState.scrollTo(0) }

    // 改排序后回到第一行；刷新数据不重置，避免用户看列表时被强制拉回顶部
    LaunchedEffect(sortColumn, sortAscending) { listState.scrollToItem(0) }

    val columns = AppHistoryColumn.values().filter { it in visibleColumns }

    val totalWidth = columns.sumOf { columnWidths[it] ?: it.widthDp }.dp

    // 进入页面开账 + 轮询；离开组合（切走页面）协程自动取消，采样随之停止。
    // 刷新节奏跟设置页的「实时更新速度」：高 0.5s / 常规 1s / 低 4s / 已暂停不自动取数。
    LaunchedEffect(Unit) {

        var begunService: UIService? = null

        var firstRefreshDone = false

        while (true) {

            val service = UIService.instanceOrNull()

            val allowed = service != null && service.isUiRefreshAllowed()

            // 冷启动就是「已暂停」时，这一页本次启动第一次进来放行两帧；
            // 两帧后回到 0 间隔，仍然不自动刷新。
            val warmup = service != null &&
                service.isUiRefreshAllowed() &&
                service.consumeStartupWarmupFrame(SettingsCatalog.PAGE_APP_HISTORY)

            val interval = if (warmup) {
                UIService.PAUSED_STARTUP_WARMUP_INTERVAL_MS
            } else {
                service?.uiRefreshIntervalMs() ?: 0L
            }

            if (service != null && allowed) {

                // 服务重建后要重新开账；同一次页面停留只开一次，避免清空累计。
                if (begunService !== service) {

                    service.appHistoryBegin()

                    begunService = service

                    firstRefreshDone = false
                }

                // 首次进页面先取一帧；「已暂停」时仅这一帧，之后不自动更新。
                if (!firstRefreshDone || interval > 0L) {

                    table = withContext(Dispatchers.IO) {
                        service.appHistoryTable()
                    }

                    firstRefreshDone = true
                }
            }

            delay(if (interval > 0L) interval else APP_HISTORY_IDLE_POLL_MS)
        }
    }

    // 长按表头打开的「选择列」：点一项立即切换并关闭
    if (columnMenuVisible) {

        AppHistoryColumnsDialog(
            visibleColumns = visibleColumns,
            onDismiss = { columnMenuVisible = false },
            onToggle = { column ->

                val next = if (column in visibleColumns) {
                    visibleColumns - column
                } else {
                    visibleColumns + column
                } + AppHistoryColumn.NAME

                visibleColumns = next
                saveAppHistoryView(context, next, columnWidths)
                columnMenuVisible = false
            }
        )
    }

    // 长按行：无标题对话框，上面只有一行「切换到(T)」，下面只有「取消」。
    // 点「切换到」直接拉起该包的活动页；没有活动页的系统服务包也照样走启动流程，
    // 启动失败静默吞掉，不弹错误。
    switchTarget?.let { target ->

        AlertDialog(
            onDismissRequest = { switchTarget = null },

            title = null,

            text = {
                Text(
                    text = AppStrings.s(R.string.app_history_switch_to),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            switchTarget = null
                            appHistoryManager.openApp(target.packageName)
                        }
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },

            confirmButton = {
                TextButton(onClick = { switchTarget = null }) {
                    Text(AppStrings.s(R.string.common_cancel))
                }
            },

            dismissButton = null
        )
    }

    /** 删除使用情况历史记录：清空 CPU / 网络累计、重新开账（时间随之刷新）并刷新界面。 */
    val onDeleteHistory: () -> Unit = {
        scope.launch {
            withContext(Dispatchers.IO) {
                UIService.instanceOrNull()?.appHistoryBegin()
                table = UIService.instanceOrNull()?.appHistoryTable() ?: table
            }
        }
    }

    // 表格要像用户页那样贴住内容区左上角，所以页面骨架不留下左右/顶部内边距；
    // 顶部时间文案和警告条各自单独缩进，表格本身从 x=0 开始。
    PageShell(
        scrollable = false,
        horizontalPadding = 0.dp,
        topPadding = 0.dp,
        bottomPadding = 0.dp
    ) {

        val snapshot = table

        // 页标题搜索框的关键字：按应用名 / 包名（发布者）筛选，忽略大小写。
        val searchQuery = UIService.instanceOrNull()
            ?.pageSearchQuery(PageSearchKeys.APP_HISTORY)
            .orEmpty()
            .trim()

        val filteredRows = remember(snapshot?.rows, searchQuery) {

            val rows = snapshot?.rows.orEmpty()

            if (searchQuery.isEmpty()) {
                rows
            } else {
                rows.filter { row ->
                    SearchMatcher.matches(searchQuery, row.label, row.packageName)
                }
            }
        }

        val displayRows = remember(
            filteredRows,
            sortColumn,
            sortAscending,
            snapshot?.cpuAvailable
        ) {
            sortHistoryRows(
                rows = filteredRows,
                column = sortColumn,
                ascending = sortAscending,
                cpuAvailable = snapshot?.cpuAvailable == true
            )
        }

        // 顶部两段：开账时刻文案 + 可点击的「删除使用情况历史记录」
        if (snapshot != null) {

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp)
            ) {

                Text(
                    text = AppStrings.s(
                        R.string.app_history_since,
                        formatHistoryTime(snapshot.beginMs)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                TextButton(
                    onClick = onDeleteHistory,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 0.dp,
                        end = 8.dp,
                        top = 2.dp,
                        bottom = 8.dp
                    )
                ) {
                    Text(
                        text = AppStrings.s(R.string.app_history_clear_history),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // 通道不可用提示（红底叹号样式，与用户页失败提示一致）
        snapshot?.let { current ->
            val missing = buildList {
                if (!current.cpuAvailable) add(AppStrings.s(R.string.app_history_cpu_unavailable))
                if (!current.networkAvailable) add(AppStrings.s(R.string.app_history_net_unavailable))
            }
            if (missing.isNotEmpty()) {
                Box(Modifier.padding(horizontal = 24.dp)) {
                    AppHistoryWarningBanner(
                        message = missing.joinToString(" "),
                        actionLabel = if (!current.networkAvailable) {
                            AppStrings.s(R.string.app_history_open_usage_settings)
                        } else {
                            null
                        },
                        onAction = { openUsageAccessSettings(context) }
                    )
                }
            }
        }

        when {

            snapshot == null -> {

                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }

            snapshot.rows.isEmpty() -> {

                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = AppStrings.s(R.string.app_history_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }

            displayRows.isEmpty() -> {

                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = AppStrings.s(R.string.search_no_match, searchQuery),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }

            else -> {

                // 表头 + 行：横向滚动；纵向滚动由 LazyColumn 自己管
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(horizontalState)
                ) {

                    Column(Modifier.width(totalWidth)) {

                        AppHistoryHeader(
                            columns = columns,
                            widths = columnWidths,
                            totalWidth = totalWidth,
                            sortColumn = sortColumn,
                            sortAscending = sortAscending,
                            sortIndicatorVisible = sortTouched,
                            onSort = { column ->
                                sortTouched = true
                                if (sortColumn == column) {
                                    sortAscending = !sortAscending
                                } else {
                                    sortColumn = column
                                    sortAscending = false
                                }
                            },
                            onLongPress = { columnMenuVisible = true },
                            onColumnWidthChange = { column, widthDp ->
                                columnWidths = columnWidths + (column to widthDp)
                            },
                            onColumnWidthCommit = { column, widthDp ->
                                val nextWidths = columnWidths + (column to widthDp)
                                columnWidths = nextWidths
                                saveAppHistoryView(context, visibleColumns, nextWidths)
                            }
                        )

                        LazyColumn(
                            modifier = Modifier.fillMaxHeight(),
                            state = listState
                        ) {

                            items(
                                items = displayRows,
                                key = { row -> row.packageName }
                            ) { row ->

                                AppHistoryDataRow(
                                    row = row,
                                    columns = columns,
                                    widths = columnWidths,
                                    totalWidth = totalWidth,
                                    cpuAvailable = snapshot.cpuAvailable,
                                    selected = row.packageName == selectedPackage,
                                    onToggleSelect = {
                                        // 再次单击同一行保持选中，不取消；点另一行才替换。
                                        appHistoryManager.select(row.packageName)
                                    },
                                    onLongPress = {
                                        appHistoryManager.select(row.packageName)
                                        switchTarget = row
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 表头：与用户页同高（27dp 顶部空行 + 26dp 列名行），列名落在第二行。
 * 这样两页表格表头等高，切换页面时不会一高一低。
 * 点列头 = 按该列排序；长按翻开「选择列」。
 */
@Composable
private fun AppHistoryHeader(
    columns: List<AppHistoryColumn>,
    widths: Map<AppHistoryColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    sortColumn: AppHistoryColumn,
    sortAscending: Boolean,
    sortIndicatorVisible: Boolean,
    onSort: (AppHistoryColumn) -> Unit,
    onLongPress: () -> Unit,
    onColumnWidthChange: (AppHistoryColumn, Int) -> Unit,
    onColumnWidthCommit: (AppHistoryColumn, Int) -> Unit
) {

    Column(
        Modifier
            .width(totalWidth)
            .height(53.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .tableColumnDividers(columns.map { widths[it] ?: it.widthDp })
            .tableColumnResize(
                widthsDp = columns.map { widths[it] ?: it.widthDp },
                onWidthChange = { index, widthDp ->
                    columns.getOrNull(index)?.let { onColumnWidthChange(it, widthDp) }
                },
                onWidthCommit = { index, widthDp ->
                    columns.getOrNull(index)?.let { onColumnWidthCommit(it, widthDp) }
                }
            )
    ) {

        // 顶部空行：对齐用户页表头的汇总行高度（用户页这里有 27dp 的汇总数值）
        Row(
            Modifier
                .fillMaxWidth()
                .height(27.dp)
                .pointerInput(Unit) {
                    detectTapGestures(onLongPress = { onLongPress() })
                }
        ) {}

        Row(
            Modifier
                .width(totalWidth)
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val active = sortIndicatorVisible && column == sortColumn

                AppHistoryHeaderCell(
                    column = column,
                    widthDp = widths[column] ?: column.widthDp,
                    active = active,
                    ascending = sortAscending,
                    onTap = { onSort(column) },
                    onLongPress = onLongPress
                )
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
}

@Composable
private fun AppHistoryHeaderCell(
    column: AppHistoryColumn,
    widthDp: Int,
    active: Boolean,
    ascending: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit
) {

    Row(
        Modifier
            .width(widthDp.dp)
            .fillMaxHeight()
            .padding(start = 8.dp, end = 6.dp)
            .pointerInput(column) {
                detectTapGestures(
                    onTap = { onTap() },
                    onLongPress = { onLongPress() }
                )
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {

        Text(
            text = AppStrings.s(column.labelRes),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (active) {
            Text(
                text = if (ascending) "↑" else "↓",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 一行数据：紧凑单行（图标 + 应用名，不显示第二行包名）；点击切换选中，整行高亮。 */
@Composable
private fun AppHistoryDataRow(
    row: AppHistoryRow,
    columns: List<AppHistoryColumn>,
    widths: Map<AppHistoryColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    cpuAvailable: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onLongPress: () -> Unit
) {

    val background = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        androidx.compose.ui.graphics.Color.Transparent
    }

    Row(
        Modifier
            .width(totalWidth)
            .height(34.dp)
            .background(background)
            .pointerInput(row.packageName) {
                detectTapGestures(
                    onTap = { onToggleSelect() },
                    onLongPress = { onLongPress() }
                )
            },
        verticalAlignment = Alignment.CenterVertically
    ) {

        columns.forEach { column ->

            val widthDp = widths[column] ?: column.widthDp

            when (column) {

                AppHistoryColumn.NAME -> AppHistoryNameCell(row, widthDp)

                else -> AppHistoryCell(
                    text = historyCellText(row, column, cpuAvailable),
                    widthDp = widthDp
                )
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
}

/** 名称格：图标 + 应用名（单行，不显示包名）。 */
@Composable
private fun AppHistoryNameCell(row: AppHistoryRow, widthDp: Int) {

    Row(
        Modifier
            .width(widthDp.dp)
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        AppHistoryIcon(row.packageName)

        Text(
            text = row.label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AppHistoryCell(text: String, widthDp: Int) {

    Box(
        Modifier
            .width(widthDp.dp)
            .fillMaxHeight()
            .padding(start = 8.dp, end = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {

        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 某一行某一列的展示文本。取不到对应分量显示「—」，不拿 0 冒充。
 *
 * 网络语义：
 *  - 网络 = 移动(rx+tx) + Wi-Fi(rx+tx)
 *  - 按流量计费 = 移动(rx+tx)；不按流量计费 = Wi-Fi(rx+tx)
 *  - 下载 = 移动 rx + Wi-Fi rx；上载 = 移动 tx + Wi-Fi tx
 */
private fun historyCellText(
    row: AppHistoryRow,
    column: AppHistoryColumn,
    cpuAvailable: Boolean
): String = when (column) {

    AppHistoryColumn.CPU ->
        if (cpuAvailable) formatCpuMillis(row.cpuTimeMillis) else "—"

    AppHistoryColumn.NETWORK ->
        netCell(nullableSum(row.mobileRxBytes, row.mobileTxBytes, row.wifiRxBytes, row.wifiTxBytes))

    AppHistoryColumn.METERED ->
        netCell(nullableSum(row.mobileRxBytes, row.mobileTxBytes))

    AppHistoryColumn.NOTIFICATION ->
        row.notificationCount?.toString() ?: "—"

    AppHistoryColumn.UNMETERED ->
        netCell(nullableSum(row.wifiRxBytes, row.wifiTxBytes))

    AppHistoryColumn.DOWNLOAD ->
        netCell(nullableSum(row.mobileRxBytes, row.wifiRxBytes))

    AppHistoryColumn.UPLOAD ->
        netCell(nullableSum(row.mobileTxBytes, row.wifiTxBytes))

    AppHistoryColumn.NAME -> row.label
}

/** 几个可空分量求和：全为 null 返回 null（该格「—」）；否则只累加非 null 分量。 */
private fun nullableSum(vararg parts: Long?): Long? {
    if (parts.all { it == null }) return null
    return parts.filterNotNull().sum()
}

/** 网络单格：通道取不到（null）显示「—」，不拿 0 冒充。 */
private fun netCell(bytes: Long?): String =
    if (bytes == null) "—" else formatBytes(bytes)

// ---------- 排序 ----------

/** 某行在某数值列上的取值；null = 空值（「—」），排序时恒排最后。 */
private fun historyNumericValue(
    row: AppHistoryRow,
    column: AppHistoryColumn,
    cpuAvailable: Boolean
): Long? = when (column) {

    AppHistoryColumn.CPU -> if (cpuAvailable) row.cpuTimeMillis else null

    AppHistoryColumn.NETWORK ->
        nullableSum(row.mobileRxBytes, row.mobileTxBytes, row.wifiRxBytes, row.wifiTxBytes)

    AppHistoryColumn.METERED ->
        nullableSum(row.mobileRxBytes, row.mobileTxBytes)

    AppHistoryColumn.NOTIFICATION -> row.notificationCount

    AppHistoryColumn.UNMETERED ->
        nullableSum(row.wifiRxBytes, row.wifiTxBytes)

    AppHistoryColumn.DOWNLOAD ->
        nullableSum(row.mobileRxBytes, row.wifiRxBytes)

    AppHistoryColumn.UPLOAD ->
        nullableSum(row.mobileTxBytes, row.wifiTxBytes)

    AppHistoryColumn.NAME -> null
}

private fun sortHistoryRows(
    rows: List<AppHistoryRow>,
    column: AppHistoryColumn,
    ascending: Boolean,
    cpuAvailable: Boolean
): List<AppHistoryRow> {

    // 名称列按字母排序；其余列按数值大小，空值（null）恒排最后
    if (column == AppHistoryColumn.NAME) {

        val byLabel = compareBy<AppHistoryRow> { it.label.lowercase(Locale.US) }

        return if (ascending) rows.sortedWith(byLabel) else rows.sortedWith(byLabel.reversed())
    }

    val value: (AppHistoryRow) -> Long? = { historyNumericValue(it, column, cpuAvailable) }

    val nullsLast = compareBy<AppHistoryRow> { value(it) == null }

    val numeric = if (ascending) compareBy(value) else compareByDescending(value)

    return rows.sortedWith(nullsLast then numeric)
}

/**
 * 顶部警告条：红底叹号 + 原因（与用户页失败提示的叹号一致，只是改成行内横幅）。
 *
 * [actionLabel] 非空时末尾给一个 TextButton（无提权通道、需要用户手动授权使用情况访问时用）。
 */
@Composable
private fun AppHistoryWarningBanner(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .background(
                MaterialTheme.colorScheme.errorContainer,
                RoundedCornerShape(6.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        Box(
            modifier = Modifier
                .size(22.dp)
                .background(MaterialTheme.colorScheme.error, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "!",
                color = MaterialTheme.colorScheme.onError,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
        }

        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )

        if (actionLabel != null && onAction != null) {

            TextButton(onClick = onAction) {

                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

/**
 * 打开「使用情况访问」系统设置页（GET_USAGE_STATS 的手动授权入口）；
 * 个别 ROM 没有这个入口时静默失败，不弹窗。
 */
private fun openUsageAccessSettings(context: Context) {

    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    runCatching { context.startActivity(intent) }
}

/**
 * 长按表头：勾选要显示的列（名称固定显示，所以不列出来）。
 * 对话框内按枚举顺序排列；点击任意项立即切换显示并关闭对话框——与用户页的「选择列」一致。
 */
@Composable
private fun AppHistoryColumnsDialog(
    visibleColumns: Set<AppHistoryColumn>,
    onDismiss: () -> Unit,
    onToggle: (AppHistoryColumn) -> Unit
) {

    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                AppHistoryColumn.values()
                    .filter { !it.fixed }
                    .forEach { column ->

                        AppHistoryMenuItem(
                            label = AppStrings.s(column.labelRes),
                            checked = column in visibleColumns,
                            onClick = { onToggle(column) }
                        )
                    }
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/** 对话框里的勾选行：已启用项左侧一个 ✓（与用户页选择列同款）。 */
@Composable
private fun ColumnScope.AppHistoryMenuItem(
    label: String,
    checked: Boolean,
    onClick: () -> Unit
) {

    TextButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
    ) {

        Box(
            Modifier.width(20.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // TextButton 默认拿 primary（蓝），这里跟其他页的菜单一样用正文黑
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 应用图标：缓存命中直接画，未命中去 IO 线程解码；没有图标用 Apps 兜底。 */
@Composable
private fun AppHistoryIcon(packageName: String) {

    var icon by remember(packageName) {
        mutableStateOf(ProcessIconCache.cached(packageName))
    }

    LaunchedEffect(packageName) {

        if (!ProcessIconCache.isKnown(packageName)) {

            icon = withContext(Dispatchers.IO) { ProcessIconCache.load(packageName) }
        }
    }

    if (icon != null) {

        Image(
            bitmap = icon as ImageBitmap,
            contentDescription = null,
            modifier = Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(4.dp))
        )

        return
    }

    Box(
        Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.Apps,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary
        )
    }
}

// ---------- 选择列 / 列宽持久化 ----------

private data class AppHistoryView(
    val visibleColumns: Set<AppHistoryColumn>,
    val columnWidths: Map<AppHistoryColumn, Int>
)

private fun loadAppHistoryView(context: Context): AppHistoryView {

    val state = AppHistoryViewStore.load(
        context = context,
        knownColumns = AppHistoryColumn.values().map { it.name }.toSet(),
        defaultVisible = APP_HISTORY_DEFAULT_VISIBLE_COLUMNS.map { it.name }.toSet(),
        defaultWidths = AppHistoryColumn.values().associate { it.name to it.widthDp },
        minWidth = TABLE_COLUMN_MIN_WIDTH_DP,
        maxWidth = TABLE_COLUMN_MAX_WIDTH_DP
    )

    val visible = state.visibleColumns.mapNotNull { name ->
        runCatching { AppHistoryColumn.valueOf(name) }.getOrNull()
    }.toSet() + AppHistoryColumn.NAME

    val widths = AppHistoryColumn.values().associateWith { column ->
        state.columnWidths[column.name] ?: column.widthDp
    }

    return AppHistoryView(visible, widths)
}

private fun saveAppHistoryView(
    context: Context,
    columns: Set<AppHistoryColumn>,
    widths: Map<AppHistoryColumn, Int>
) {

    AppHistoryViewStore.save(
        context = context,
        visibleColumns = (columns + AppHistoryColumn.NAME).map { it.name }.toSet(),
        columnWidths = AppHistoryColumn.values().associate { column ->
            column.name to (widths[column] ?: column.widthDp)
        }
    )
}

// ---------- 格式化 ----------

/** 开账时刻 → yyyy/MM/dd HH:mm。 */
private fun formatHistoryTime(beginMs: Long): String {

    if (beginMs <= 0L) return "—"

    return SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(Date(beginMs))
}

/** CPU 毫秒 → mm:ss（满 1 小时转 h:mm:ss）。 */
private fun formatCpuMillis(millis: Long): String {

    val totalSec = millis / 1000L

    val hours = totalSec / 3600L

    val minutes = (totalSec % 3600L) / 60L

    val secs = totalSec % 60L

    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, secs)
    }
}

/** 字节数 → B / KB / MB / GB（两位以内小数）。 */
private fun formatBytes(bytes: Long): String = when {

    bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))

    bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)

    else -> String.format(Locale.US, "%d B", bytes)
}
