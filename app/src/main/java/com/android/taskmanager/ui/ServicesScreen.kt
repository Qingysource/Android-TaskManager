/**
 * 服务页 —— 对齐 Windows 任务管理器「服务」页的表格样式。
 *
 * 数据：一行一个当前 Android 用户下已安装应用声明的 Service 组件；AMS 的运行记录
 * 补齐 PID、进程、前台 / Started / Bound。未运行的服务也保留在表里，和 Windows
 * 服务页同时显示已停止项的行为一致。
 *
 * 列：默认名称 / PID / 描述 / 状态 / 组；长按表头打开「选择列」，可见列写入
 * files/config/Services.json。名称列固定，其余列可开关。
 *
 * 操作：顶部只有一个「更多」菜单，里面是「转到详细信息 / 在线搜索」；
 * 启停 / 重启仍放在行级长按菜单里。两项都只作用于当前选中的服务。
 *
 * 说明：Android Service 不是 Windows 服务进程，停止某个 Service 也不等于结束
 * 应用进程。运行态读不到时状态显示「未知」，不把 false 当「已停止」。
 */
package com.android.taskmanager

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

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
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import com.android.taskmanager.data.ProcessIconCache
import com.android.taskmanager.data.ServiceControlAction
import com.android.taskmanager.data.ServiceRow
import com.android.taskmanager.data.ServicesTable
import com.android.taskmanager.manager.PageDataCache
import com.android.taskmanager.manager.PageDataKey
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.manager.ServiceToolbarAction
import com.android.taskmanager.manager.ServiceToolbarState
import com.android.taskmanager.service.ServicesViewStore
import com.android.taskmanager.service.UIService

import java.util.Locale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页面实现状态：由页面自己上报，MainActivity 的路由据此决定"渲染页面"还是"显示不支持"。 */
val ServicesPageState: PageState = PageState.IMPLEMENTED

/** 默认可见列：名称固定，其余按 Windows 服务页的默认五列。 */
private val SERVICES_DEFAULT_VISIBLE_COLUMNS = setOf(
    ServiceColumn.NAME,
    ServiceColumn.PID,
    ServiceColumn.DESCRIPTION,
    ServiceColumn.STATUS,
    ServiceColumn.GROUP
)

private const val SERVICES_POLL_MS = 5_000L

/** 列定义；枚举顺序 = 表头 / 选择列对话框顺序。 */
private enum class ServiceColumn(
    val labelRes: Int,
    val widthDp: Int,
    val fixed: Boolean = false
) {
    NAME(R.string.services_col_name, 220, fixed = true),
    PID(R.string.services_col_pid, 80),
    DESCRIPTION(R.string.services_col_description, 280),
    STATUS(R.string.services_col_status, 100),
    GROUP(R.string.services_col_group, 190),
    PROCESS(R.string.services_col_process, 180),
    UID(R.string.services_col_uid, 75),
    FOREGROUND(R.string.services_col_foreground, 90),
    STARTED(R.string.services_col_started, 90),
    BOUND(R.string.services_col_bound, 80),
    ISOLATED(R.string.services_col_isolated, 90),
    EXPORTED(R.string.services_col_exported, 90),
    ENABLED(R.string.services_col_enabled, 80)
}

@Composable
fun ServicesScreen(
    onOpenDetails: (pid: Int, startTicks: Long, name: String?) -> Unit = { _, _, _ -> }
) {

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val servicesManager = remember { PageManagers.services() }
    val toolbarState by servicesManager.toolbar.collectAsState()

    // 首帧先读进程级缓存：转屏 / 浮窗 / 切页回来时直接画上一帧，再按原节奏刷新。
    var table by remember { mutableStateOf(PageDataCache.get<ServicesTable>(PageDataKey.SERVICES)) }
    var loading by remember { mutableStateOf(table == null) }

    val initialView = remember { loadServiceView(context) }

    var visibleColumns by remember {
        mutableStateOf(initialView.visibleColumns)
    }

    var columnWidths by remember { mutableStateOf(initialView.columnWidths) }

    var selectedKey by remember { mutableStateOf<String?>(null) }
    var serviceMenuKey by remember { mutableStateOf<String?>(null) }
    var runningOverrides by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var columnMenuVisible by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var actionBusy by remember { mutableStateOf(false) }

    // 默认按名称升序；箭头只在用户点过表头之后显示
    var sortColumn by remember { mutableStateOf(ServiceColumn.NAME) }
    var sortAscending by remember { mutableStateOf(true) }
    var sortTouched by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val horizontalState = rememberScrollState()

    suspend fun loadTable(): ServicesTable? = withContext(Dispatchers.IO) {
        UIService.instanceOrNull()?.servicesTable()
    }

    /**
     * 服务启停命令成功后，页面临时记住“命令已确认的目标运行态”。
     *
     * `dumpsys activity services` 的刷新可能晚于 AMS 接受命令，或者页面在 900ms
     * 内还没拿到新快照；这段时间表格会继续给出旧 running。长按菜单如果直接吃
     * 旧表，就会出现“服务已经启动，菜单里的开始还亮着”。
     *
     * 覆盖只在“真实快照仍和命令目标不一致”时保留；一旦快照回读到目标值就删除。
     * 这样既不会让菜单滞后，也不会在服务后来被系统停掉后一直显示假运行态。
     */
    fun applyLoadedTable(loaded: ServicesTable) {

        table = loaded

        // 每拿到一帧就更新缓存；离开页面不需要再做一次 IO。
        PageDataCache.put(PageDataKey.SERVICES, loaded)

        runningOverrides = runningOverrides.filterNot { (key, expected) ->
            loaded.rows.firstOrNull { it.identity() == key }?.running == expected
        }
    }

    LaunchedEffect(Unit) {

        loading = true

        loadTable()?.let { applyLoadedTable(it) }

        loading = false

        // 服务状态变化频繁，页面在可见期间按固定周期刷新；离开页面时协程一起取消。
        while (true) {
            delay(SERVICES_POLL_MS)
            if (!actionBusy) {
                loadTable()?.let { applyLoadedTable(it) }
            }
        }
    }

    LaunchedEffect(sortColumn, sortAscending) {
        listState.scrollToItem(0)
    }

    val columns = ServiceColumn.values().filter { it in visibleColumns }
    val totalWidth = columns.sumOf { columnWidths[it] ?: it.widthDp }.dp

    val baseRows = table?.rows.orEmpty()

    val rows = remember(baseRows, runningOverrides) {

        baseRows.map { row ->
            val expectedRunning = runningOverrides[row.identity()] ?: return@map row
            row.copy(
                running = expectedRunning,
                pid = if (expectedRunning) row.pid else null
            )
        }
    }

    val selectedRow = rows.firstOrNull { it.identity() == selectedKey }

    // 菜单目标只记 identity；每次打开时都从当前（含临时运行态覆盖）的表格重新查，
    // 避免长按回调里的旧行对象把启动前的 running 一直带进菜单。
    val serviceMenuTarget = serviceMenuKey?.let { key ->
        rows.firstOrNull { it.identity() == key }
    }

    // 搜索口径：名称 / PID / 发布者（包名）；描述列启用时才把描述纳入索引。
    val searchQuery = UIService.instanceOrNull()
        ?.pageSearchQuery(PageSearchKeys.SERVICES)
        .orEmpty()
        .trim()

    val filteredRows = remember(rows, searchQuery, visibleColumns) {

        if (searchQuery.isEmpty()) {
            rows
        } else {
            rows.filter { row ->
                SearchMatcher.matches(
                    searchQuery,
                    row.displayName,
                    row.serviceName,
                    row.packageName,
                    row.pid?.toString(),
                    if (ServiceColumn.DESCRIPTION in visibleColumns) row.description else null
                )
            }
        }
    }

    val displayRows = remember(filteredRows, sortColumn, sortAscending) {
        // LazyColumn 的 key 直接用 identity，这里再兜一层：即使上游以后又把同一组件
        // 重复送来（例如新增了另一个数据源），也不能让表格因为重复 key 在滚动时崩溃。
        sortServiceRows(filteredRows, sortColumn, sortAscending)
            .distinctBy { it.identity() }
    }

    fun controlService(action: ServiceControlAction, target: ServiceRow? = selectedRow) {

        if (actionBusy) return

        val service = target ?: return

        scope.launch {

            actionBusy = true

            val result = withContext(Dispatchers.IO) {
                UIService.instanceOrNull()?.controlService(
                    service.packageName,
                    service.serviceName,
                    service.userId,
                    action
                ) ?: ProcessActionResult(
                    false,
                    AppStrings.s(R.string.services_operation_failed)
                )
            }

            if (result.ok) {

                val expectedRunning = when (action) {
                    ServiceControlAction.START,
                    ServiceControlAction.RESTART -> true

                    ServiceControlAction.STOP -> false
                }

                // 先立即把菜单/顶部工具条切到命令确认后的运行态，不等下一次轮询。
                runningOverrides = runningOverrides + (service.identity() to expectedRunning)

                // 命令被 AMS 接受不等于服务已经切换完成：留一点时间再让运行态重新取。
                delay(900)
                loadTable()?.let { applyLoadedTable(it) }
            } else {
                errorMessage = result.reason.takeIf { it.isNotBlank() }
                    ?: AppStrings.s(R.string.services_operation_failed)
            }

            actionBusy = false
        }
    }

    // 宿主菜单只发动作，页面用这里注册的处理器执行；rememberUpdatedState 保证
    // 处理器拿到最新选中行与最新回调。
    val currentSelectedRow by rememberUpdatedState(selectedRow)
    val currentOpenDetails by rememberUpdatedState(onOpenDetails)

    // 顶部三枚按钮和长按菜单共用同一套控制逻辑；rememberUpdatedState 保证闭包不是首帧的旧函数。
    val currentControlService by rememberUpdatedState(
        newValue = { action: ServiceControlAction, target: ServiceRow? ->
            controlService(action, target)
        }
    )

    // 长按菜单与顶部「转到详细信息」共用：把目标交给宿主统一入口。
    // 服务行没有 startTicks，带上进程名，避免 PID 复用后选中另一个进程。
    fun openServiceDetails(target: ServiceRow) {
        target.pid?.let { pid ->
            val processName = target.processName.trim().takeIf { it.isNotEmpty() }
            currentOpenDetails(pid, -1L, processName)
        }
    }

    DisposableEffect(servicesManager) {

        servicesManager.bind { action ->

            when (action) {

                ServiceToolbarAction.START -> {
                    currentSelectedRow?.let { row ->
                        currentControlService(ServiceControlAction.START, row)
                    }
                }

                ServiceToolbarAction.STOP -> {
                    currentSelectedRow?.let { row ->
                        currentControlService(ServiceControlAction.STOP, row)
                    }
                }

                ServiceToolbarAction.RESTART -> {
                    currentSelectedRow?.let { row ->
                        currentControlService(ServiceControlAction.RESTART, row)
                    }
                }

                ServiceToolbarAction.SEARCH_ONLINE -> {
                    currentSelectedRow?.let { row ->
                        openBrowserSearch(context, serviceSearchQuery(row))
                    }
                }

                ServiceToolbarAction.GOTO_DETAILS -> {
                    currentSelectedRow?.let { row ->
                        openServiceDetails(row)
                    }
                }
            }
        }

        onDispose {
            servicesManager.unbind()
            servicesManager.publish(ServiceToolbarState())
        }
    }

    LaunchedEffect(selectedRow, actionBusy) {
        servicesManager.publish(
            ServiceToolbarState(
                hasSelection = selectedRow != null,
                selectedHasPid = selectedRow?.pid?.let { it > 0 } == true,
                selectedRunning = selectedRow?.running,
                selectedEnabled = selectedRow?.enabled == true,
                busy = actionBusy
            )
        )
    }

    // 长按表头：选择列。名称固定。
    if (columnMenuVisible) {

        ServiceColumnsDialog(
            visibleColumns = visibleColumns,
            onDismiss = { columnMenuVisible = false },
            onToggle = { column ->

                val next = if (column in visibleColumns) {
                    visibleColumns - column
                } else {
                    visibleColumns + column
                } + ServiceColumn.NAME

                visibleColumns = next
                saveServiceView(context, next, columnWidths)
                columnMenuVisible = false
            }
        )
    }

    // 长按行：服务操作菜单（开始 / 停止 / 重新启动 / 打开服务（置灰）/ 在线搜索 / 转到详细信息）。
    serviceMenuTarget?.let { target ->

        ServiceMenuDialog(
            target = target,
            busy = actionBusy,
            onDismiss = { serviceMenuKey = null },

            onStart = {
                serviceMenuKey = null
                controlService(ServiceControlAction.START, target)
            },

            onStop = {
                serviceMenuKey = null
                controlService(ServiceControlAction.STOP, target)
            },

            onRestart = {
                serviceMenuKey = null
                controlService(ServiceControlAction.RESTART, target)
            },

            onSearch = {
                serviceMenuKey = null
                openBrowserSearch(context, serviceSearchQuery(target))
            },

            onGotoDetails = {
                serviceMenuKey = null
                openServiceDetails(target)
            }
        )
    }

    errorMessage?.let { reason ->

        AppAlertDialog(
            onDismissRequest = { errorMessage = null },
            title = { Text(AppStrings.s(R.string.details_operation_failed)) },
            text = { OperationFailureBody(reason) },
            confirmButton = {
                TextButton(onClick = { errorMessage = null }) {
                    Text(AppStrings.s(R.string.common_ok))
                }
            }
        )
    }

    PageShell(
        scrollable = false,
        horizontalPadding = 0.dp,
        topPadding = 0.dp,
        bottomPadding = 0.dp
    ) {

        Column(Modifier.fillMaxSize()) {

            // 运行态不可读时必须是「未知」，不能把所有行画成「已停止」。
            // 这一行只在状态缺失时出现；授权成功后下一轮刷新自动消失。
            if (table?.runningAvailable == false) {

                Text(
                    text = AppStrings.s(R.string.services_status_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            when {

                loading && table == null -> {

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }

                displayRows.isEmpty() -> {

                    if (rows.isEmpty()) {
                        Box(Modifier.fillMaxSize())
                    } else {
                        SearchNoResultsState(
                            hint = AppStrings.s(R.string.search_hint_service),
                            onReset = { resetPageSearch(PageSearchKeys.SERVICES) },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                else -> {

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(horizontalState)
                    ) {

                        Column(Modifier.width(totalWidth)) {

                            ServicesHeader(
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
                                        sortAscending = true
                                    }
                                },
                                onLongPress = { columnMenuVisible = true },
                                onColumnWidthChange = { column, widthDp ->
                                    columnWidths = columnWidths + (column to widthDp)
                                },
                                onColumnWidthCommit = { column, widthDp ->
                                    val nextWidths = columnWidths + (column to widthDp)
                                    columnWidths = nextWidths
                                    saveServiceView(context, visibleColumns, nextWidths)
                                }
                            )

                            LazyColumn(
                                modifier = Modifier.fillMaxHeight(),
                                state = listState
                            ) {

                                items(
                                    items = displayRows,
                                    key = { it.identity() }
                                ) { row ->

                                    ServiceDataRow(
                                        row = row,
                                        columns = columns,
                                        widths = columnWidths,
                                        totalWidth = totalWidth,
                                        selected = row.identity() == selectedKey,
                                        onClick = {
                                            // 再次单击同一行保持选中，不取消；点另一行才替换。
                                            selectedKey = row.identity()
                                        },
                                        onLongClick = {
                                            selectedKey = row.identity()
                                            serviceMenuKey = row.identity()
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
}

/**
 * 服务页顶部工具栏：开始 / 停止 / 重新启动 三枚按钮 + 「更多」菜单。
 *
 * 三枚按钮只作用于当前选中的服务；运行态未知时按长按菜单的老规则处理：
 * 未确认在运行就可以尝试开始，停止/重启必须确认在运行。
 * 「更多」里是转到详细信息 / 在线搜索。
 */
@Composable
internal fun ServiceToolbarIcons(
    state: ServiceToolbarState,
    onAction: (ServiceToolbarAction) -> Unit,
    modifier: Modifier = Modifier,

    /**
     * 浮窗宿主没有「详细信息」整页路由，传 false 时菜单里不画这一项，
     * 避免出现一个点了没反应的按钮；主界面保持 true。
     */
    showGotoDetails: Boolean = true
) {

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {

        ServiceToolbarIcon(
            icon = Icons.Default.PlayArrow,
            description = AppStrings.s(R.string.services_start),
            enabled = state.canStart,
            onClick = { onAction(ServiceToolbarAction.START) }
        )

        ServiceToolbarIcon(
            icon = Icons.Default.Stop,
            description = AppStrings.s(R.string.services_stop),
            enabled = state.canStop,
            onClick = { onAction(ServiceToolbarAction.STOP) }
        )

        ServiceToolbarIcon(
            icon = Icons.Default.RestartAlt,
            description = AppStrings.s(R.string.services_restart),
            enabled = state.canRestart,
            onClick = { onAction(ServiceToolbarAction.RESTART) }
        )

        ServiceToolbarOverflowMenu(
            state = state,
            onAction = onAction,
            showGotoDetails = showGotoDetails
        )
    }
}

@Composable
private fun ServiceToolbarIcon(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {

    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {

        Icon(
            imageVector = icon,
            contentDescription = description,
            modifier = Modifier.size(19.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(
                alpha = if (enabled) 1f else 0.38f
            )
        )
    }
}

@Composable
private fun ServiceToolbarOverflowMenu(
    state: ServiceToolbarState,
    onAction: (ServiceToolbarAction) -> Unit,
    showGotoDetails: Boolean
) {

    var expanded by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .clickable { expanded = true },
        contentAlignment = Alignment.Center
    ) {

        Icon(
            imageVector = Icons.Default.MoreHoriz,
            contentDescription = AppStrings.s(R.string.services_toolbar_more),
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurface
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {

            if (showGotoDetails) {
                DropdownMenuItem(
                    text = { Text(AppStrings.s(R.string.services_toolbar_details)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.List,
                            contentDescription = null
                        )
                    },
                    enabled = state.canGotoDetails,
                    onClick = {
                        expanded = false
                        onAction(ServiceToolbarAction.GOTO_DETAILS)
                    }
                )
            }

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.services_toolbar_search)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null
                    )
                },
                enabled = state.canSearchOnline,
                onClick = {
                    expanded = false
                    onAction(ServiceToolbarAction.SEARCH_ONLINE)
                }
            )
        }
    }
}

@Composable
private fun ServicesHeader(
    columns: List<ServiceColumn>,
    widths: Map<ServiceColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    sortColumn: ServiceColumn,
    sortAscending: Boolean,
    sortIndicatorVisible: Boolean,
    onSort: (ServiceColumn) -> Unit,
    onLongPress: () -> Unit,
    onColumnWidthChange: (ServiceColumn, Int) -> Unit,
    onColumnWidthCommit: (ServiceColumn, Int) -> Unit
) {

    Column(
        modifier = Modifier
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

        // 顶部空行：与启动应用页 / 用户页表头同高，切页时不跳。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(27.dp)
                .pointerInput(Unit) {
                    detectTapGestures(onLongPress = { onLongPress() })
                }
        ) {}

        Row(
            modifier = Modifier
                .width(totalWidth)
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val isSorted = sortIndicatorVisible && column == sortColumn

                Box(
                    modifier = Modifier
                        .width((widths[column] ?: column.widthDp).dp)
                        .fillMaxHeight()
                        .pointerInput(column) {
                            detectTapGestures(
                                onTap = { onSort(column) },
                                onLongPress = { onLongPress() }
                            )
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {

                    Text(
                        text = buildString {
                            append(AppStrings.s(column.labelRes))
                            if (isSorted) append(if (sortAscending) " ↑" else " ↓")
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSorted) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSorted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ServiceDataRow(
    row: ServiceRow,
    columns: List<ServiceColumn>,
    widths: Map<ServiceColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {

    // pointerInput 的 key 是 row.identity：同一行状态变化时 key 不变，pointerInput
    // 协程不会重启，直接闭包会一直抓住第一次组合时的 row/onLongClick。
    // 用 rememberUpdatedState 把回调换成最新引用，长按才会落到当前这一行。
    val latestOnClick by rememberUpdatedState(onClick)
    val latestOnLongClick by rememberUpdatedState(onLongClick)

    Row(
        modifier = Modifier
            .width(totalWidth)
            .height(34.dp)
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    Color.Transparent
                }
            )
            .pointerInput(row.identity()) {
                detectTapGestures(
                    onTap = { latestOnClick() },
                    onLongPress = { latestOnLongClick() }
                )
            },
        verticalAlignment = Alignment.CenterVertically
    ) {

        columns.forEach { column ->

            val widthDp = widths[column] ?: column.widthDp

            when (column) {

                ServiceColumn.NAME -> ServiceNameCell(row, widthDp)

                ServiceColumn.PID -> ServiceTextCell(
                    text = row.pid?.toString().orEmpty(),
                    widthDp = widthDp
                )

                ServiceColumn.DESCRIPTION -> ServiceTextCell(
                    text = row.description.takeIf { it.isNotBlank() } ?: "—",
                    widthDp = widthDp
                )

                ServiceColumn.STATUS -> ServiceTextCell(
                    text = AppStrings.s(serviceStatusRes(row)),
                    widthDp = widthDp
                )

                ServiceColumn.GROUP -> ServiceTextCell(
                    text = row.packageName,
                    widthDp = widthDp
                )

                ServiceColumn.PROCESS -> ServiceTextCell(
                    text = row.processName.takeIf { it.isNotBlank() } ?: "—",
                    widthDp = widthDp
                )

                ServiceColumn.UID -> ServiceTextCell(
                    text = row.uid.toString(),
                    widthDp = widthDp
                )

                ServiceColumn.FOREGROUND -> ServiceTextCell(
                    text = serviceBoolText(row.foreground),
                    widthDp = widthDp
                )

                ServiceColumn.STARTED -> ServiceTextCell(
                    text = serviceBoolText(row.startRequested),
                    widthDp = widthDp
                )

                ServiceColumn.BOUND -> ServiceTextCell(
                    text = serviceBoolText(row.bound),
                    widthDp = widthDp
                )

                ServiceColumn.ISOLATED -> ServiceTextCell(
                    text = serviceBoolText(row.isolated),
                    widthDp = widthDp
                )

                ServiceColumn.EXPORTED -> ServiceTextCell(
                    text = serviceBoolText(row.exported),
                    widthDp = widthDp
                )

                ServiceColumn.ENABLED -> ServiceTextCell(
                    text = serviceBoolText(row.enabled),
                    widthDp = widthDp
                )
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
}

@Composable
private fun ServiceNameCell(row: ServiceRow, widthDp: Int) {

    Row(
        modifier = Modifier
            .width(widthDp.dp)
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        ServiceIcon(row.packageName)

        Text(
            text = row.displayName,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ServiceIcon(packageName: String) {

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
            bitmap = icon!!,
            contentDescription = null,
            modifier = Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(4.dp))
        )
    } else {

        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surface)
        )
    }
}

@Composable
private fun ServiceTextCell(text: String, widthDp: Int) {

    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart
    ) {

        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 服务页长按菜单，条目与顺序对齐 Windows 任务管理器的「服务」页：
 * 开始(S) / 停止(T) / 重新启动(R) / ─ / 打开服务(M) / 在线搜索(O) / 转到详细信息(D)。
 *
 * 「打开服务」在 Android 上没有对应程序，按用户要求固定置灰；
 * 「转到详细信息」只有服务正在运行、拿得到 PID 时才可用。
 */
@Composable
private fun ServiceMenuDialog(
    target: ServiceRow,
    busy: Boolean,
    onDismiss: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onSearch: () -> Unit,
    onGotoDetails: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_start),
                    enabled = !busy && target.enabled && target.running != true,
                    onClick = onStart
                )

                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_stop),
                    enabled = !busy && target.running == true,
                    onClick = onStop
                )

                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_restart),
                    enabled = !busy && target.running == true,
                    onClick = onRestart
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Android 没有独立的「服务」管理程序，这一项固定不可用。
                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_open),
                    enabled = false,
                    onClick = {}
                )

                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_search),
                    enabled = true,
                    onClick = onSearch
                )

                ServiceMenuItem(
                    label = AppStrings.s(R.string.services_menu_details),
                    enabled = !busy && target.pid != null,
                    onClick = onGotoDetails
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

@Composable
private fun ColumnScope.ServiceMenuItem(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {

    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
    ) {

        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            }
        )
    }
}

/** 搜索词 = 服务名称 + 服务描述；描述为空时只搜名称。 */
private fun serviceSearchQuery(row: ServiceRow): String {

    val name = row.displayName.ifBlank {
        row.serviceName.substringAfterLast('.')
    }

    val description = row.description.trim()

    return if (description.isBlank() || description.equals(name, ignoreCase = true)) {
        name
    } else {
        "$name $description"
    }
}

/** 在线搜索走外部浏览器，不在应用内做检索。 */
private fun openBrowserSearch(context: Context, query: String) {

    try {
        context.startActivity(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.bing.com/search?q=" + Uri.encode(query))
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: ActivityNotFoundException) {
        // 设备上没有浏览器：静默失败，不弹假提示
    } catch (_: SecurityException) {
        // 同上
    }
}

@Composable
private fun ServiceColumnsDialog(
    visibleColumns: Set<ServiceColumn>,
    onDismiss: () -> Unit,
    onToggle: (ServiceColumn) -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                ServiceColumn.values()
                    .filter { !it.fixed }
                    .forEach { column ->

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp)
                                .clickable { onToggle(column) }
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {

                            Box(
                                modifier = Modifier.width(20.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (column in visibleColumns) {
                                    Text(
                                        text = "✓",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }

                            Text(
                                text = AppStrings.s(column.labelRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

private fun serviceStatusRes(row: ServiceRow): Int = when {
    row.running == true -> R.string.services_status_running
    !row.enabled -> R.string.services_status_disabled
    row.running == false -> R.string.services_status_stopped
    else -> R.string.services_status_unknown
}

private fun serviceBoolText(value: Boolean?): String = when (value) {
    true -> AppStrings.s(R.string.services_yes)
    false -> AppStrings.s(R.string.services_no)
    null -> AppStrings.s(R.string.services_unknown_value)
}

private fun sortServiceRows(
    rows: List<ServiceRow>,
    column: ServiceColumn,
    ascending: Boolean
): List<ServiceRow> {

    val comparator = when (column) {

        ServiceColumn.NAME -> compareBy<ServiceRow> {
            it.displayName.lowercase(Locale.ROOT)
        }.thenBy { it.packageName.lowercase(Locale.ROOT) }

        ServiceColumn.PID -> compareBy<ServiceRow> { it.pid == null }
            .thenBy { it.pid ?: Int.MAX_VALUE }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.DESCRIPTION -> compareBy<ServiceRow> {
            it.description.lowercase(Locale.ROOT)
        }.thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.STATUS -> compareBy<ServiceRow> { serviceStatusRank(it) }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.GROUP -> compareBy<ServiceRow> {
            it.packageName.lowercase(Locale.ROOT)
        }.thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.PROCESS -> compareBy<ServiceRow> {
            it.processName.lowercase(Locale.ROOT)
        }.thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.UID -> compareBy<ServiceRow> { it.uid }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.FOREGROUND -> compareBy<ServiceRow> { it.foreground != true }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.STARTED -> compareBy<ServiceRow> { it.startRequested != true }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.BOUND -> compareBy<ServiceRow> { it.bound != true }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.ISOLATED -> compareBy<ServiceRow> { it.isolated }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.EXPORTED -> compareBy<ServiceRow> { it.exported }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }

        ServiceColumn.ENABLED -> compareBy<ServiceRow> { it.enabled }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }
    }

    return if (ascending) rows.sortedWith(comparator) else rows.sortedWith(comparator.reversed())
}

private fun serviceStatusRank(row: ServiceRow): Int = when {
    row.running == true -> 0
    !row.enabled -> 2
    row.running == false -> 1
    else -> 3
}

private data class ServiceView(
    val visibleColumns: Set<ServiceColumn>,
    val columnWidths: Map<ServiceColumn, Int>
)

private fun loadServiceView(context: Context): ServiceView {

    val state = ServicesViewStore.load(
        context = context,
        knownColumns = ServiceColumn.values().map { it.name }.toSet(),
        defaultVisible = SERVICES_DEFAULT_VISIBLE_COLUMNS.map { it.name }.toSet(),
        defaultWidths = ServiceColumn.values().associate { it.name to it.widthDp },
        minWidth = TABLE_COLUMN_MIN_WIDTH_DP,
        maxWidth = TABLE_COLUMN_MAX_WIDTH_DP
    )

    val visible = state.visibleColumns.mapNotNull { name ->
        runCatching { ServiceColumn.valueOf(name) }.getOrNull()
    }.toSet() + ServiceColumn.NAME

    val widths = ServiceColumn.values().associateWith { column ->
        state.columnWidths[column.name] ?: column.widthDp
    }

    return ServiceView(visible, widths)
}

private fun saveServiceView(
    context: Context,
    columns: Set<ServiceColumn>,
    widths: Map<ServiceColumn, Int>
) {

    ServicesViewStore.save(
        context = context,
        visibleColumns = (columns + ServiceColumn.NAME).map { it.name }.toSet(),
        columnWidths = ServiceColumn.values().associate { column ->
            column.name to (widths[column] ?: column.widthDp)
        }
    )
}

