/**
 * 启动应用页 —— 对齐 Windows 任务管理器「启动应用」页的表格样式。
 *
 * 数据：一行一个声明了 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED 的包。
 * 列：名称 / 发布者 / 状态 / 启动影响 / 启动类型 / 启动时的磁盘 I/O /
 *     启动时的 CPU / 立即运行 / 禁用时间 / 命令行；长按表头打开「选择列」，
 *     可见列写入 files/config/Startup.json（规则同应用历史记录页）。
 * 操作：选中行后用图标启用 / 禁用该包的启动接收器（走 root / Shizuku 的 pm 通道）；
 *     「属性」不再弹页内对话框，而是打开系统设置里该包的应用管理页。
 *     主界面的三个图标由 MainActivity 画在搜索框右边；浮窗没有那条标题栏，
 *     由页面顶部补一份同样的图标。
 *
 * 说明：Android 没有系统级启动耗时统计，所以「启动影响」「启动时的磁盘 I/O」
 * 「启动时的 CPU」只显示「未计量 / 无」，不伪造高 / 中 / 低或 0。
 * 命令行来自只请求 CMDLINE 的进程快照；包没有可识别的运行进程时留空。
 */
package com.android.taskmanager

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import com.android.taskmanager.data.ProcessIconCache
import com.android.taskmanager.data.StartupAppRow
import com.android.taskmanager.data.StartupAppTable
import com.android.taskmanager.data.StartupImpact
import com.android.taskmanager.data.StartupTrigger
import com.android.taskmanager.manager.PageDataCache
import com.android.taskmanager.manager.PageDataKey
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.manager.StartupAppToolbarAction
import com.android.taskmanager.manager.StartupAppToolbarState
import com.android.taskmanager.service.StartupViewStore
import com.android.taskmanager.service.UIService

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页面实现状态：由页面自己上报，MainActivity 的路由据此决定"渲染页面"还是"显示不支持"。 */
val StartupAppPageState: PageState = PageState.IMPLEMENTED

/** 默认可见列：名称固定，其余默认只开发布者 / 状态 / 启动影响（与参考页的勾选一致）。 */
private val STARTUP_DEFAULT_VISIBLE_COLUMNS = setOf(
    StartupColumn.NAME,
    StartupColumn.PUBLISHER,
    StartupColumn.STATUS,
    StartupColumn.IMPACT
)

/** 启动应用页列定义；枚举顺序 = 表头 / 选择列对话框顺序。 */
private enum class StartupColumn(
    val labelRes: Int,
    val widthDp: Int,
    val fixed: Boolean = false
) {
    NAME(R.string.startup_col_name, 220, fixed = true),
    PUBLISHER(R.string.startup_col_publisher, 180),
    STATUS(R.string.startup_col_status, 100),
    IMPACT(R.string.startup_col_impact, 110),
    STARTUP_TYPE(R.string.startup_col_type, 130),
    DISK_IO(R.string.startup_col_disk_io, 160),
    CPU_AT_START(R.string.startup_col_cpu, 150),
    RUNNING(R.string.startup_col_running, 100),
    DISABLED_TIME(R.string.startup_col_disabled_time, 180),
    COMMAND_LINE(R.string.startup_col_command_line, 280)
}

@Composable
fun StartupAppScreen(
    /**
     * 浮窗没有 MainActivity 的标题行，拿不到宿主画的三个图标；
     * 只有浮窗传入 true，在页面顶部补一份同样的图标工具条。
     */
    showToolbar: Boolean = false
) {

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val startupManager = remember { PageManagers.startup() }
    val toolbarState by startupManager.toolbar.collectAsState()
    val enabledOverrides by startupManager.enabledOverrides.collectAsState()

    // 首帧先画缓存，再走原来的取数流程；转屏 / 浮窗回来不会先空表。
    var table by remember {
        mutableStateOf(PageDataCache.get<StartupAppTable>(PageDataKey.STARTUP))
    }
    var loading by remember { mutableStateOf(table == null) }

    val initialView = remember { loadStartupView(context) }

    var visibleColumns by remember {
        mutableStateOf(initialView.visibleColumns)
    }

    var columnWidths by remember { mutableStateOf(initialView.columnWidths) }

    var selectedPackage by remember { mutableStateOf<String?>(null) }
    var columnMenuVisible by remember { mutableStateOf(false) }

    // 长按的是哪一行（只存包名）。菜单每次打开时都从最新 displayRows 里重新取行，
    // 不用长按回调里被 LazyColumn 复用的旧 row，否则启用/禁用后菜单文案会停在旧状态。
    var rowMenuPackage by remember { mutableStateOf<String?>(null) }

    var errorMessage by remember { mutableStateOf<String?>(null) }
    var actionBusy by remember { mutableStateOf(false) }

    // 默认按名称升序；箭头只在用户点过表头之后显示，默认隐式排序不占表头位置
    var sortColumn by remember { mutableStateOf(StartupColumn.NAME) }
    var sortAscending by remember { mutableStateOf(true) }
    var sortTouched by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val horizontalState = rememberScrollState()

    suspend fun loadTable(): StartupAppTable? = withContext(Dispatchers.IO) {
        UIService.instanceOrNull()?.startupAppsTable()
    }

    LaunchedEffect(Unit) {
        loading = table == null

        val next = loadTable()

        if (next != null) {
            table = next
            PageDataCache.put(PageDataKey.STARTUP, next)
        }

        loading = false
    }

    LaunchedEffect(sortColumn, sortAscending) {
        listState.scrollToItem(0)
    }

    val columns = StartupColumn.values().filter { it in visibleColumns }
    val totalWidth = columns.sumOf { columnWidths[it] ?: it.widthDp }.dp

    val selectedRow = table?.rows?.firstOrNull { it.packageName == selectedPackage }

    // 页标题搜索框的关键字：按应用名 / 包名 / 发布者筛选。
    // 启动应用行没有独立 PID；uid 是用户身份，命令行也不是“名称/PID/发布者”口径，都不参与。
    val searchQuery = UIService.instanceOrNull()
        ?.pageSearchQuery(PageSearchKeys.STARTUP)
        .orEmpty()
        .trim()

    val filteredRows = remember(table?.rows, searchQuery, enabledOverrides) {

        val rows = table?.rows.orEmpty().map { row ->

            val override = enabledOverrides[row.packageName] ?: return@map row

            row.copy(
                enabled = override.enabled,
                impact = if (override.enabled) {
                    StartupImpact.UNMEASURED
                } else {
                    StartupImpact.NONE
                },
                disabledAtMs = if (override.enabled) null else override.atMs
            )
        }

        if (searchQuery.isEmpty()) {
            rows
        } else {
            rows.filter { row ->
                SearchMatcher.matches(
                    searchQuery,
                    row.label,
                    row.packageName,
                    row.publisher
                )
            }
        }
    }

    val displayRows = remember(filteredRows, sortColumn, sortAscending) {
        sortStartupRows(filteredRows, sortColumn, sortAscending)
    }

    fun applyStartupEnabled(target: StartupAppRow, enabled: Boolean) {

        if (actionBusy) return

        scope.launch {

            actionBusy = true

            val result = withContext(Dispatchers.IO) {
                UIService.instanceOrNull()?.setStartupAppEnabled(target.packageName, enabled)
                    ?: ProcessActionResult(false, AppStrings.s(R.string.startup_toggle_failed))
            }

            if (result.ok) {

                // 命令已经由 root/Shizuku 真实执行并用回读确认过。这里直接记下目标状态，
                // 不再等 PackageManager 缓存：它在当前进程里会一直返回旧值，越等越错。
                startupManager.recordEnabled(
                    target.packageName,
                    enabled,
                    System.currentTimeMillis()
                )

                val next = loadTable()

                if (next != null) {
                    table = next
                    PageDataCache.put(PageDataKey.STARTUP, next)
                }
            } else {
                errorMessage = result.reason
            }

            actionBusy = false
        }
    }

    fun toggleSelected(enabled: Boolean) {
        val target = selectedRow ?: return
        applyStartupEnabled(target, enabled)
    }

    // 属性不再弹页面内对话框：直接打开系统设置里这个包的应用管理页。
    // 宿主和浮窗共用同一个入口，页面只负责“选中的是哪个包”。
    fun openAppSettings(target: StartupAppRow) {

        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", target.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            errorMessage = AppStrings.s(R.string.startup_open_settings_failed)
        }
    }

    // 在线搜索的查询词：进程名 + 空格 + 表格里显示的应用名。
    // 进程名取命令行首段（去掉 /system/bin 这类目录），没有运行进程时用包名兜底；
    // 这样 app_process64 + 显示名“123”会搜 “app_process64 123”。
    fun searchSelectedOnline(target: StartupAppRow) {
        openStartupWebSearch(context, target)
    }

    // 宿主图标只发动作，页面用这里注册的处理器执行现有逻辑。
    // rememberUpdatedState 保证处理器里读到的是最新选中行 / 最新忙碌状态。
    val currentSelectedRow by rememberUpdatedState(selectedRow)
    val currentToggleSelected by rememberUpdatedState<(Boolean) -> Unit> { enabled ->
        toggleSelected(enabled)
    }
    val currentOpenAppSettings by rememberUpdatedState<(StartupAppRow) -> Unit> { row ->
        openAppSettings(row)
    }

    DisposableEffect(startupManager) {

        startupManager.bind { action ->

            val target = currentSelectedRow

            if (target != null) {
                when (action) {
                    StartupAppToolbarAction.ENABLE -> currentToggleSelected(true)
                    StartupAppToolbarAction.DISABLE -> currentToggleSelected(false)
                    StartupAppToolbarAction.PROPERTIES -> currentOpenAppSettings(target)
                    StartupAppToolbarAction.ONLINE_SEARCH -> searchSelectedOnline(target)
                }
            }
        }

        onDispose {
            startupManager.unbind()
            startupManager.publish(StartupAppToolbarState())
        }
    }

    LaunchedEffect(selectedRow, actionBusy) {
        startupManager.publish(
            StartupAppToolbarState(
                hasSelection = selectedRow != null,
                selectedEnabled = selectedRow?.enabled == true,
                busy = actionBusy
            )
        )
    }

    // 长按表头：选择列。名称固定，所以对话框里只列其余三列。
    if (columnMenuVisible) {

        StartupColumnsDialog(
            visibleColumns = visibleColumns,
            onDismiss = { columnMenuVisible = false },
            onToggle = { column ->

                val next = if (column in visibleColumns) {
                    visibleColumns - column
                } else {
                    visibleColumns + column
                } + StartupColumn.NAME

                visibleColumns = next
                saveStartupView(context, next, columnWidths)
                columnMenuVisible = false
            }
        )
    }

    errorMessage?.let { reason ->

        AlertDialog(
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

    Box(Modifier.fillMaxSize()) {

        PageShell(
            scrollable = false,
            horizontalPadding = 0.dp,
            topPadding = 0.dp,
            bottomPadding = 0.dp
        ) {

        Column(Modifier.fillMaxSize()) {

            // 主界面由 MainActivity 把三个图标画在搜索框右边；浮窗没有那一条，
            // 才在这里补工具条，避免浮窗里的启动应用页失去启用 / 禁用入口。
            if (showToolbar) {

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    StartupAppToolbarIcons(
                        state = toolbarState,
                        onAction = startupManager::requestAction
                    )

                    Spacer(Modifier.weight(1f))

                    table?.let { snapshot ->
                        Text(
                            text = AppStrings.s(
                                R.string.startup_uptime,
                                formatBootUptime(snapshot.bootUptimeMs)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }

                    Spacer(Modifier.width(4.dp))

                    // 浮窗顶部这一条也要有右上角菜单，和宿主页名行同一套。
                    StartupOverflowMenu(
                        hasSelection = selectedRow != null,

                        onSearchOnline = {
                            selectedRow?.let { searchSelectedOnline(it) }
                        }
                    )
                }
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

                    if (table?.rows.orEmpty().isEmpty()) {
                        Box(Modifier.fillMaxSize())
                    } else {
                        SearchNoResultsState(
                            hint = AppStrings.s(R.string.search_hint_app),
                            onReset = { resetPageSearch(PageSearchKeys.STARTUP) },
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

                            StartupHeader(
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
                                    saveStartupView(context, visibleColumns, nextWidths)
                                }
                            )

                            LazyColumn(
                                modifier = Modifier.fillMaxHeight(),
                                state = listState
                            ) {

                                items(
                                    items = displayRows,
                                    key = { it.packageName }
                                ) { row ->

                                    StartupDataRow(
                                        row = row,
                                        columns = columns,
                                        widths = columnWidths,
                                        totalWidth = totalWidth,
                                        selected = row.packageName == selectedPackage,
                                        onClick = {
                                            // 再次单击同一行保持选中，不取消；点另一行才替换。
                                            selectedPackage = row.packageName
                                        },
                                        onLongPress = {
                                            // 正在启用/禁用时表格还没换新，这时长按会拿到旧行，先不放菜单。
                                            if (!actionBusy) {
                                                selectedPackage = row.packageName
                                                rowMenuPackage = row.packageName
                                            }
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

        // 长按行弹出的菜单：覆盖在页面内画，浮窗模式和主界面都能显示。
        // 每次都用当前 displayRows 里最新的一行，避免长按回调拿到被 LazyColumn 复用的旧 row。
        val rowMenuTarget = rowMenuPackage?.let { pkg ->
            displayRows.firstOrNull { it.packageName == pkg }
        }

        rowMenuTarget?.let { target ->

            StartupRowContextMenu(
                row = target,

                busy = actionBusy,

                onDismiss = { rowMenuPackage = null },

                onToggle = {
                    // 点完先关菜单；表格在后台重载，下次长按同一行时读到的已经是新状态。
                    rowMenuPackage = null
                    applyStartupEnabled(target, !target.enabled)
                },

                onSearchOnline = {
                    rowMenuPackage = null
                    searchSelectedOnline(target)
                },

                onProperties = {
                    rowMenuPackage = null
                    openAppSettings(target)
                }
            )
        }
    }
}

@Composable
internal fun StartupAppToolbarIcons(
    state: StartupAppToolbarState,
    onAction: (StartupAppToolbarAction) -> Unit,
    modifier: Modifier = Modifier
) {

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {

        StartupToolbarIcon(
            image = Icons.Default.PlayArrow,
            contentDescription = AppStrings.s(R.string.startup_enable),
            enabled = state.canEnable,
            onClick = { onAction(StartupAppToolbarAction.ENABLE) }
        )

        StartupToolbarIcon(
            image = Icons.Default.Block,
            contentDescription = AppStrings.s(R.string.startup_disable),
            enabled = state.canDisable,
            onClick = { onAction(StartupAppToolbarAction.DISABLE) }
        )

        StartupToolbarIcon(
            image = Icons.Default.Info,
            contentDescription = AppStrings.s(R.string.startup_properties),
            enabled = state.canOpenProperties,
            onClick = { onAction(StartupAppToolbarAction.PROPERTIES) }
        )
    }
}

/**
 * 启动应用页右上角的溢出菜单，和性能页 / 应用历史记录页同一个位置与外观。
 *
 * 「打开文件位置」当前固定禁用：Android 侧还没有可打开的“应用启动文件”目录。
 * 「在线搜索」只有在表格选中一行后才可用；点下去由页面拼查询词并交给系统搜索。
 */
@Composable
internal fun StartupOverflowMenu(
    hasSelection: Boolean,
    onSearchOnline: () -> Unit,
    modifier: Modifier = Modifier
) {

    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {

        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(17.dp))
                .clickable { expanded = true },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = AppStrings.s(R.string.main_startup_menu),
                modifier = Modifier
                    .size(20.dp)
                    .rotate(90f),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.startup_menu_open_location)) },
                enabled = false,
                onClick = {}
            )

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.startup_menu_online_search)) },
                enabled = hasSelection,
                onClick = {
                    expanded = false
                    onSearchOnline()
                }
            )
        }
    }
}

/**
 * 启动应用行长按菜单（Windows 右键菜单样式）。
 *
 * 顺序固定：第一项按当前状态显示启用(E)或禁用(D)，下面一条横线；
 * 之后依次是打开文件所在的位置(O)、在线搜索(S)、属性(I)。这三项之间不再画横线。
 * 打开文件位置当前一律禁用；整块菜单画在页面内的覆盖层里，浮窗模式同样能显示。
 * 点击空白处关闭。
 */
@Composable
private fun StartupRowContextMenu(
    row: StartupAppRow,
    busy: Boolean,
    onDismiss: () -> Unit,
    onToggle: () -> Unit,
    onSearchOnline: () -> Unit,
    onProperties: () -> Unit
) {

    Box(modifier = Modifier.fillMaxSize()) {

        // 后面的遮罩：点空白处关闭菜单。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.38f))
                .clickable { onDismiss() }
        )

        Card(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(min = 260.dp, max = 360.dp)
                // 吃掉卡片内部的空白点击，避免点到后面的遮罩把菜单关掉（和详细信息页同一做法）。
                .clickable(
                    interactionSource = null,
                    indication = null
                ) { }
        ) {

            Column(Modifier.padding(vertical = 4.dp)) {

                StartupRowMenuItem(
                    label = AppStrings.s(
                        if (row.enabled) {
                            R.string.startup_menu_disable_accel
                        } else {
                            R.string.startup_menu_enable_accel
                        }
                    ),

                    enabled = !busy,

                    onClick = onToggle
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 2.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                StartupRowMenuItem(
                    label = AppStrings.s(R.string.startup_menu_open_location_accel),
                    enabled = false,
                    onClick = {}
                )

                StartupRowMenuItem(
                    label = AppStrings.s(R.string.startup_menu_online_search_accel),
                    enabled = true,
                    onClick = onSearchOnline
                )

                StartupRowMenuItem(
                    label = AppStrings.s(R.string.startup_menu_properties_accel),
                    enabled = true,
                    onClick = onProperties
                )
            }
        }
    }
}

@Composable
private fun StartupRowMenuItem(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {

    Text(
        text = label,

        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 20.dp, vertical = 11.dp),

        style = MaterialTheme.typography.bodyMedium,

        color = if (enabled) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        }
    )
}

@Composable
private fun StartupToolbarIcon(
    image: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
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
            imageVector = image,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp),
            tint = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            }
        )
    }
}

@Composable
private fun StartupHeader(
    columns: List<StartupColumn>,
    widths: Map<StartupColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    sortColumn: StartupColumn,
    sortAscending: Boolean,
    sortIndicatorVisible: Boolean,
    onSort: (StartupColumn) -> Unit,
    onLongPress: () -> Unit,
    onColumnWidthChange: (StartupColumn, Int) -> Unit,
    onColumnWidthCommit: (StartupColumn, Int) -> Unit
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

        // 顶部空行：与用户页 / 应用历史页表头同高，切页时不跳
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
private fun StartupDataRow(
    row: StartupAppRow,
    columns: List<StartupColumn>,
    widths: Map<StartupColumn, Int>,
    totalWidth: androidx.compose.ui.unit.Dp,
    selected: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit
) {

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
            .pointerInput(row.packageName) {
                detectTapGestures(
                    onTap = { onClick() },
                    onLongPress = { onLongPress() }
                )
            },
        verticalAlignment = Alignment.CenterVertically
    ) {

        columns.forEach { column ->

            val widthDp = widths[column] ?: column.widthDp

            when (column) {

                StartupColumn.NAME -> StartupNameCell(row, widthDp)

                StartupColumn.PUBLISHER -> StartupTextCell(
                    text = row.publisher.ifBlank {
                        AppStrings.s(R.string.startup_unknown_publisher)
                    },
                    widthDp = widthDp
                )

                StartupColumn.STATUS -> StartupTextCell(
                    text = AppStrings.s(
                        if (row.enabled) R.string.startup_enabled else R.string.startup_disabled
                    ),
                    widthDp = widthDp
                )

                StartupColumn.IMPACT -> StartupTextCell(
                    text = AppStrings.s(
                        when (row.impact) {
                            StartupImpact.UNMEASURED -> R.string.startup_impact_unmeasured
                            StartupImpact.NONE -> R.string.startup_impact_none
                        }
                    ),
                    widthDp = widthDp
                )

                StartupColumn.STARTUP_TYPE -> StartupTextCell(
                    text = startupTypeText(row.triggers),
                    widthDp = widthDp
                )

                // Android 没有系统级启动耗时采集：有启动项但没有实测值 -> 未计量，
                // 已禁用 -> 无。不拿 0 MB / 0 毫秒冒充实测。
                StartupColumn.DISK_IO, StartupColumn.CPU_AT_START -> StartupTextCell(
                    text = AppStrings.s(
                        if (row.enabled) {
                            R.string.startup_impact_unmeasured
                        } else {
                            R.string.startup_impact_none
                        }
                    ),
                    widthDp = widthDp
                )

                StartupColumn.RUNNING -> StartupTextCell(
                    text = if (row.running == true) {
                        AppStrings.s(R.string.startup_running)
                    } else {
                        ""
                    },
                    widthDp = widthDp
                )

                StartupColumn.DISABLED_TIME -> StartupTextCell(
                    text = if (row.enabled) {
                        ""
                    } else {
                        row.disabledAtMs?.let(::formatStartupTime) ?: "—"
                    },
                    widthDp = widthDp
                )

                StartupColumn.COMMAND_LINE -> StartupTextCell(
                    text = row.commandLine?.takeIf { it.isNotBlank() } ?: "—",
                    widthDp = widthDp
                )
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
}

@Composable
private fun StartupNameCell(row: StartupAppRow, widthDp: Int) {

    Row(
        modifier = Modifier
            .width(widthDp.dp)
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        StartupIcon(row.packageName)

        Text(
            text = row.label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 启动应用页「在线搜索」：查询词 = 进程名 + 空格 + 表格显示名。
 *
 * 进程名优先取命令行首段的可执行文件名（例如 /system/bin/app_process64 → app_process64）；
 * 包当前没有运行进程、命令行缺失时，用包名兜底（Android 框架进程通常就是包名）。
 * 系统没有网页搜索意图时退到 Google 搜索页；两种都失败就静默不做。
 */
private fun openStartupWebSearch(context: Context, row: StartupAppRow) {

    val processName = row.commandLine
        ?.trim()
        ?.substringBefore(' ')
        ?.substringAfterLast('/')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: row.packageName

    val query = listOf(processName, row.label)
        .filter { it.isNotBlank() }
        .joinToString(" ")

    if (query.isBlank()) return

    val launched = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_WEB_SEARCH)
                .putExtra("query", query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess

    if (launched) return

    runCatching {
        context.startActivity(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

@Composable
private fun StartupIcon(packageName: String) {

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
private fun StartupTextCell(text: String, widthDp: Int) {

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

@Composable
private fun StartupColumnsDialog(
    visibleColumns: Set<StartupColumn>,
    onDismiss: () -> Unit,
    onToggle: (StartupColumn) -> Unit
) {

    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                StartupColumn.values()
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

private fun sortStartupRows(
    rows: List<StartupAppRow>,
    column: StartupColumn,
    ascending: Boolean
): List<StartupAppRow> {

    val comparator = when (column) {

        StartupColumn.NAME -> compareBy<StartupAppRow> { it.label.lowercase(Locale.US) }

        StartupColumn.PUBLISHER -> compareBy<StartupAppRow> {
            it.publisher.ifBlank { "\uFFFF" }.lowercase(Locale.US)
        }

        StartupColumn.STATUS -> compareBy<StartupAppRow> { it.enabled }

        StartupColumn.IMPACT -> compareBy<StartupAppRow> { it.impact.ordinal }

        StartupColumn.STARTUP_TYPE -> compareBy<StartupAppRow> {
            startupTypeText(it.triggers)
        }

        // 启动 I/O / CPU 目前没有实测值；先按"有值与否"再按标签，
        // 同一状态内保持稳定顺序，不假装它们是 0。
        StartupColumn.DISK_IO,
        StartupColumn.CPU_AT_START -> compareBy<StartupAppRow> {
            if (it.enabled) 0 else 1
        }.thenBy { it.label.lowercase(Locale.US) }

        StartupColumn.RUNNING -> compareBy<StartupAppRow> { it.running != true }
            .thenBy { it.label.lowercase(Locale.US) }

        StartupColumn.DISABLED_TIME -> compareBy<StartupAppRow> {
            it.disabledAtMs == null
        }.thenBy { it.disabledAtMs ?: Long.MAX_VALUE }

        StartupColumn.COMMAND_LINE -> compareBy<StartupAppRow> {
            it.commandLine?.lowercase(Locale.US) ?: "\uFFFF"
        }
    }

    return if (ascending) {
        rows.sortedWith(comparator)
    } else {
        // 禁用时间：空值仍然垫底，有值部分倒序
        if (column == StartupColumn.DISABLED_TIME) {
            rows.sortedWith(
                compareBy<StartupAppRow> { it.disabledAtMs == null }
                    .thenByDescending { it.disabledAtMs ?: Long.MIN_VALUE }
            )
        } else {
            rows.sortedWith(comparator.reversed())
        }
    }
}

private fun formatBootUptime(ms: Long): String {

    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60

    return when {

        hours > 0 -> AppStrings.s(
            R.string.startup_uptime_hours,
            hours,
            minutes
        )

        minutes > 0 -> AppStrings.s(
            R.string.startup_uptime_minutes,
            minutes,
            seconds
        )

        else -> AppStrings.s(R.string.startup_uptime_seconds, seconds)
    }
}

private data class StartupView(
    val visibleColumns: Set<StartupColumn>,
    val columnWidths: Map<StartupColumn, Int>
)

private fun loadStartupView(context: Context): StartupView {

    val state = StartupViewStore.load(
        context = context,
        knownColumns = StartupColumn.values().map { it.name }.toSet(),
        defaultVisible = STARTUP_DEFAULT_VISIBLE_COLUMNS.map { it.name }.toSet(),
        defaultWidths = StartupColumn.values().associate { it.name to it.widthDp },
        minWidth = TABLE_COLUMN_MIN_WIDTH_DP,
        maxWidth = TABLE_COLUMN_MAX_WIDTH_DP
    )

    val visible = state.visibleColumns.mapNotNull { name ->
        runCatching { StartupColumn.valueOf(name) }.getOrNull()
    }.toSet() + StartupColumn.NAME

    val widths = StartupColumn.values().associateWith { column ->
        state.columnWidths[column.name] ?: column.widthDp
    }

    return StartupView(visible, widths)
}

private fun saveStartupView(
    context: Context,
    columns: Set<StartupColumn>,
    widths: Map<StartupColumn, Int>
) {

    StartupViewStore.save(
        context = context,
        visibleColumns = (columns + StartupColumn.NAME).map { it.name }.toSet(),
        columnWidths = StartupColumn.values().associate { column ->
            column.name to (widths[column] ?: column.widthDp)
        }
    )
}

private fun startupTypeText(triggers: Set<StartupTrigger>): String {

    val boot = StartupTrigger.BOOT_COMPLETED in triggers
    val locked = StartupTrigger.LOCKED_BOOT_COMPLETED in triggers

    return when {
        boot && locked -> AppStrings.s(R.string.startup_type_both)
        boot -> AppStrings.s(R.string.startup_type_boot)
        locked -> AppStrings.s(R.string.startup_type_locked_boot)
        else -> "—"
    }
}

private fun formatStartupTime(ms: Long): String =
    SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(Date(ms))
