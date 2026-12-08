package com.android.taskmanager

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ManageAccounts
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PersonOff
import androidx.compose.material.icons.filled.SupervisorAccount
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.taskmanager.data.ProcessIconCache
import com.android.taskmanager.SettingsCatalog
import com.android.taskmanager.manager.PageDataCache
import com.android.taskmanager.manager.PageDataKey
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.manager.UsersToolbarAction
import com.android.taskmanager.manager.UsersToolbarState
import com.android.taskmanager.service.UIService
import com.android.taskmanager.tableHeatColor
import com.android.taskmanager.service.UsersViewStore
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 用户页已实现（Android 用户视图）。 */
val UsersPageState: PageState = PageState.IMPLEMENTED

/**
 * 「实时更新速度 = 已暂停」以及服务未就绪时的空闲心跳。
 *
 * 自动刷新的真实间隔统一由 UIService.uiRefreshIntervalMs() 按设置页下发，
 * 页面不再自己写死 1 秒。
 */
private const val USERS_IDLE_POLL_MS = 1000L

/**
 * 用户页的列。默认只开 Windows 用户页原有的「状态 / CPU / 内存 / 磁盘 / 网络」，
 * ID、会话、客户端名称、GPU、GPU 引擎先作为可勾选列，Android 没有对应数据时留空。
 */
private enum class UsersColumn(
    val defaultWidthDp: Int,
    val defaultVisible: Boolean,
    val labelRes: Int
) {
    USER(232, true, R.string.users_col_user),
    ID(88, false, R.string.users_col_id),
    SESSION(100, false, R.string.users_col_session),
    CLIENT_NAME(140, false, R.string.users_col_client_name),
    STATUS(92, true, R.string.users_col_status),
    CPU(112, true, R.string.users_col_cpu),
    MEMORY(128, true, R.string.users_col_memory),
    DISK(128, true, R.string.users_col_disk),
    NETWORK(128, true, R.string.users_col_network),
    GPU(100, false, R.string.users_col_gpu),
    GPU_ENGINE(126, false, R.string.users_col_gpu_engine)
}

private const val USERS_COLUMN_MIN_WIDTH_DP = 60
private const val USERS_COLUMN_MAX_WIDTH_DP = 420
private const val USERS_COLUMN_RESIZE_TOUCH_DP = 18

/** 允许点击表头排序的列；会话 / 客户端 / GPU 引擎没有可比数据，不参与排序。 */
private val USERS_SORTABLE_COLUMNS = setOf(
    UsersColumn.USER,
    UsersColumn.ID,
    UsersColumn.STATUS,
    UsersColumn.CPU,
    UsersColumn.MEMORY,
    UsersColumn.DISK,
    UsersColumn.NETWORK,
    UsersColumn.GPU
)

private fun compareUserText(a: String, b: String, ascending: Boolean): Int {
    val result = a.lowercase().compareTo(b.lowercase())
    return if (ascending) result else -result
}

private fun compareUserLong(a: Long, b: Long, ascending: Boolean): Int =
    if (ascending) a.compareTo(b) else b.compareTo(a)

private fun compareUserDouble(a: Double, b: Double, ascending: Boolean): Int =
    if (ascending) a.compareTo(b) else b.compareTo(a)

/** 空值永远排最后，不随升降序翻到前面。 */
private fun compareUserNullableLong(a: Long?, b: Long?, ascending: Boolean): Int {
    if (a == null && b == null) return 0
    if (a == null) return 1
    if (b == null) return -1
    return compareUserLong(a, b, ascending)
}

private fun compareUserNullableDouble(a: Double?, b: Double?, ascending: Boolean): Int {
    if (a == null && b == null) return 0
    if (a == null) return 1
    if (b == null) return -1
    return compareUserDouble(a, b, ascending)
}

/** 用户行排序；同值时用用户 id 兜底，刷新后顺序不会乱跳。 */
private fun androidUserComparator(
    column: UsersColumn,
    ascending: Boolean
): Comparator<AndroidUserSummary> = Comparator { a, b ->

    val primary = when (column) {
        UsersColumn.USER -> compareUserText(a.label, b.label, ascending)
        UsersColumn.ID -> compareUserLong(a.userId.toLong(), b.userId.toLong(), ascending)
        UsersColumn.STATUS -> compareUserText(a.status, b.status, ascending)
        UsersColumn.CPU -> compareUserDouble(a.cpuPercent, b.cpuPercent, ascending)
        UsersColumn.MEMORY -> compareUserLong(a.memoryBytes, b.memoryBytes, ascending)
        UsersColumn.DISK -> compareUserLong(a.diskBytesPerSecond, b.diskBytesPerSecond, ascending)
        UsersColumn.NETWORK -> compareUserNullableLong(
            a.networkBytesPerSecond,
            b.networkBytesPerSecond,
            ascending
        )
        UsersColumn.GPU -> compareUserNullableDouble(a.gpuPercent, b.gpuPercent, ascending)
        else -> 0
    }

    val tieBreak = compareUserText(a.label, b.label, true)

    when {
        primary != 0 -> primary
        tieBreak != 0 -> tieBreak
        else -> a.userId.compareTo(b.userId)
    }
}

/** 展开后的进程行按同一列排序；名称默认也按名称升序。 */
private fun userProcessComparator(
    column: UsersColumn,
    ascending: Boolean
): Comparator<UserProcessRow> = Comparator { a, b ->

    val primary = when (column) {
        UsersColumn.USER -> compareUserText(a.name, b.name, ascending)
        UsersColumn.ID -> compareUserLong(a.pid.toLong(), b.pid.toLong(), ascending)
        UsersColumn.STATUS -> compareUserText(a.state, b.state, ascending)
        UsersColumn.CPU -> compareUserDouble(a.cpuPercent, b.cpuPercent, ascending)
        UsersColumn.MEMORY -> compareUserLong(a.memoryBytes, b.memoryBytes, ascending)
        UsersColumn.DISK -> compareUserLong(a.diskBytesPerSecond, b.diskBytesPerSecond, ascending)
        UsersColumn.NETWORK -> compareUserNullableLong(
            a.networkBytesPerSecond,
            b.networkBytesPerSecond,
            ascending
        )
        UsersColumn.GPU -> compareUserNullableDouble(a.gpuPercent, b.gpuPercent, ascending)
        else -> 0
    }

    val tieBreak = compareUserText(a.name, b.name, true)

    when {
        primary != 0 -> primary
        tieBreak != 0 -> tieBreak
        else -> a.pid.compareTo(b.pid)
    }
}

/**
 * 只改显示顺序，不改数值：用户行按列重排，展开的进程行按同一列重排。
 * 分组本身不显示为一行，但组内进程会平铺出来，所以每组都要排。
 */
private fun sortUsersForColumns(
    users: List<AndroidUserSummary>,
    column: UsersColumn,
    ascending: Boolean
): List<AndroidUserSummary> {

    val processComparator = userProcessComparator(column, ascending)

    return users
        .sortedWith(androidUserComparator(column, ascending))
        .map { user ->
            user.copy(
                groups = user.groups.map { group ->
                    group.copy(processes = group.processes.sortedWith(processComparator))
                }
            )
        }
}

/**
 * 按进程关键字筛这个用户，返回只保留命中进程的副本。
 *
 * 匹配口径：进程名 / PID / 包名（packageName 或 PACKAGE_NAME 显示值）。
 * **不匹配 userId、label**：搜索是跨用户的进程搜索，不是按用户号过滤。
 * 一个用户下没有任何进程命中时返回 null，这个用户整行不显示。
 */
private fun AndroidUserSummary.filterByProcessQuery(query: String): AndroidUserSummary? {

    if (query.isEmpty()) return this

    val matchingGroups = groups.mapNotNull { group ->

        val matchingProcesses = group.processes.filter { process ->
            SearchMatcher.matches(
                query,
                process.name,
                process.pid.toString(),
                process.packageName,
                process.packageDisplayName
            )
        }

        if (matchingProcesses.isEmpty()) {
            null
        } else {
            group.copy(
                processes = matchingProcesses,
                cpuPercent = matchingProcesses.sumOf { it.cpuPercent },
                memoryBytes = matchingProcesses.sumOf { it.memoryBytes },
                diskBytesPerSecond = matchingProcesses.sumOf { it.diskBytesPerSecond },
                // 网络只有 uid 级累计值，过滤子进程时无法拆开，保留原组值
                gpuPercent = matchingProcesses
                    .mapNotNull { it.gpuPercent }
                    .takeIf { it.isNotEmpty() }
                    ?.sum()
            )
        }
    }

    if (matchingGroups.isEmpty()) return null

    val processes = matchingGroups.flatMap { it.processes }

    return copy(
        groups = matchingGroups,
        cpuPercent = processes.sumOf { it.cpuPercent },
        memoryBytes = processes.sumOf { it.memoryBytes },
        diskBytesPerSecond = processes.sumOf { it.diskBytesPerSecond },
        networkBytesPerSecond = matchingGroups
            .mapNotNull { it.networkBytesPerSecond }
            .takeIf { it.isNotEmpty() }
            ?.sum(),
        gpuPercent = processes
            .mapNotNull { it.gpuPercent }
            .takeIf { it.isNotEmpty() }
            ?.sum()
    )
}

/** 「资源值」子菜单控制的三个指标。 */
private enum class UsersResourceKind {
    MEMORY,
    DISK,
    NETWORK
}

/** 每个指标显示原始值还是百分比。 */
private enum class UsersResourceMode {
    PERCENT,
    VALUE
}

private data class UsersResourceModes(
    val memory: UsersResourceMode = UsersResourceMode.VALUE,
    val disk: UsersResourceMode = UsersResourceMode.VALUE,
    val network: UsersResourceMode = UsersResourceMode.VALUE
) {

    fun modeOf(kind: UsersResourceKind): UsersResourceMode = when (kind) {
        UsersResourceKind.MEMORY -> memory
        UsersResourceKind.DISK -> disk
        UsersResourceKind.NETWORK -> network
    }

    fun with(kind: UsersResourceKind, mode: UsersResourceMode): UsersResourceModes = when (kind) {
        UsersResourceKind.MEMORY -> copy(memory = mode)
        UsersResourceKind.DISK -> copy(disk = mode)
        UsersResourceKind.NETWORK -> copy(network = mode)
    }
}

/**
 * 「用户」页：只贴 Android 的用户机制。
 *
 * 页面结构参考 Windows 任务管理器「用户」选项卡：
 * 表头是汇总（CPU / 内存 / 磁盘 / 网络），下面每个用户一行；
 * 展开后直接是进程行，不再套 Linux uid 分组。
 *
 * 长按用户 → 用户账户菜单；长按进程 → 进程菜单（字母与分隔线都按截图保留）。
 */
@Composable
fun UsersScreen(
    showFullAccountName: Boolean = SettingsDefaults.showFullAccountName,
    onOpenDetails: (pid: Int, startTicks: Long, name: String?) -> Unit = { _, _, _ -> }
) {

    val context = LocalContext.current

    val scope = rememberCoroutineScope()

    // 性能页还没出帧时的兜底；正常路径用 table.memoryCapacityBytes（设备实际内存上限）。
    val activityTotalMemoryBytes = remember { readTotalMemoryBytes(context) }

    // 转屏 / 浮窗 / 切页回来时先画上一帧；没有缓存才走首屏 spinner。
    val cachedUsers = remember {
        PageDataCache.get<AndroidUsersTable>(PageDataKey.USERS)
    }

    var table by remember { mutableStateOf(cachedUsers ?: AndroidUsersTable()) }

    val totalMemoryBytes = table.memoryCapacityBytes
        ?.takeIf { it > 0L }
        ?: activityTotalMemoryBytes

    var loaded by remember { mutableStateOf(cachedUsers != null) }

    var refreshKey by remember { mutableStateOf(0) }

    val expanded = remember { mutableStateMapOf<Int, Boolean>() }

    // 行选择：整表单选。用户行 key=user-<id>，进程行 key=process-<pid>-<startTicks>
    var selectedRowKey by remember { mutableStateOf<String?>(null) }

    var userMenuTarget by remember { mutableStateOf<AndroidUserSummary?>(null) }

    // 「发送消息」编辑框的目标用户（长按选中的那一行）。菜单关闭后再弹编辑框，避免两个对话框叠在一起。
    var messageTarget by remember { mutableStateOf<AndroidUserSummary?>(null) }

    var processMenuTarget by remember { mutableStateOf<UserProcessRow?>(null) }

    // 壳进程的「打开文件所在的位置」二选一：壳文件本身，或所属应用 APK
    var locationTarget by remember { mutableStateOf<UserProcessRow?>(null) }

    var resourceMenuVisible by remember { mutableStateOf(false) }

    var columnMenuVisible by remember { mutableStateOf(false) }

    var resourceModeKind by remember { mutableStateOf<UsersResourceKind?>(null) }

    // 页面专属存档：Users.json（可见列 / 列宽 / 资源值模式）
    val initialUsersView = remember { loadUsersView(context) }

    var resourceModes by remember { mutableStateOf(initialUsersView.resourceModes) }

    var propertyTarget by remember { mutableStateOf<UserProcessRow?>(null) }

    var killTarget by remember { mutableStateOf<UserProcessRow?>(null) }

    var dumpResult by remember { mutableStateOf<ProcessDumpResult?>(null) }

    var failure by remember { mutableStateOf<String?>(null) }

    // 顶部三个图标的通道。图标由宿主画，选中行与动作仍由本页判断。
    val usersManager = remember { PageManagers.users() }

    var userActionBusy by remember { mutableStateOf(false) }

    // 顶部「断开连接」的确认框只记用户 id；按 id 从最新表里重查，避免拿到旧对象。
    var disconnectConfirmUserId by remember { mutableStateOf<Int?>(null) }

    // 顶部图标只认当前表里的行。selectedRowKey 是字符串，刷新后按 key 重查最新数据。
    val selectedUser = remember(table, selectedRowKey) {

        val key = selectedRowKey

        if (key == null || !key.startsWith("user-")) {
            null
        } else {
            table.users.firstOrNull { "user-${it.userId}" == key }
        }
    }

    val selectedProcess = remember(table, selectedRowKey) {

        val key = selectedRowKey

        if (key == null || !key.startsWith("process-")) {
            null
        } else {
            table.users
                .asSequence()
                .flatMap { it.groups.asSequence() }
                .flatMap { it.processes.asSequence() }
                .firstOrNull { "process-${it.pid}-${it.startTicks}" == key }
        }
    }

    /** 用户账户动作统一入口：顶部断开与长按菜单共用同一段执行 / 失败提示。 */
    fun performUserAction(userId: Int, action: AndroidUserAction) {

        if (userActionBusy) return

        userActionBusy = true

        scope.launch {

            try {

                val result = withContext(Dispatchers.IO) {
                    runUserAction(userId, action)
                }

                if (result.ok) {
                    refreshKey += 1
                } else {
                    failure = result.reason.ifBlank {
                        AppStrings.s(R.string.details_operation_failed)
                    }
                }
            } finally {
                userActionBusy = false
            }
        }
    }

    // 宿主图标点击时读最新的选中行，不能捕获第一次组合时的 null。
    val activeSelectedUser by rememberUpdatedState(selectedUser)
    val activeSelectedProcess by rememberUpdatedState(selectedProcess)

    DisposableEffect(usersManager) {

        usersManager.bind { action ->

            when (action) {

                UsersToolbarAction.DISCONNECT -> {
                    // 顶部入口必须先确认；用户行长按菜单走自己的 onStop，不经过这里。
                    activeSelectedUser?.let { disconnectConfirmUserId = it.userId }
                }

                UsersToolbarAction.MANAGE_ACCOUNTS -> openUserSettings(context)

                UsersToolbarAction.OPEN_LOCATION -> {
                    // 只对进程行生效；用户行 / 未选中时什么也不做。
                    activeSelectedProcess?.let { process ->
                        if (hasUserProcessExecutablePath(process)) {
                            if (isAppProcessExecutable(process.exePath.orEmpty())) {
                                locationTarget = process
                            } else {
                                openProcessLocation(context, process)
                            }
                        }
                    }
                }

                UsersToolbarAction.SEARCH_ONLINE -> {
                    // 用户行允许点击但不产生动作；进程行搜图标后面那个进程名称。
                    activeSelectedProcess?.let { process ->
                        openWebSearch(context, process.name)
                    }
                }
            }
        }

        onDispose {
            usersManager.unbind()
            usersManager.publish(UsersToolbarState())
        }
    }

    LaunchedEffect(
        selectedRowKey,
        selectedUser?.userId,
        selectedProcess?.pid,
        selectedProcess?.startTicks,
        selectedProcess?.exePath,
        userActionBusy
    ) {

        usersManager.publish(
            UsersToolbarState(
                hasSelection = selectedUser != null || selectedProcess != null,
                selectedProcessCanOpenLocation = selectedProcess != null &&
                    hasUserProcessExecutablePath(selectedProcess),
                hasSelectedUser = selectedUser != null,
                hasSelectedProcess = selectedProcess != null,
                busy = userActionBusy
            )
        )
    }

    LaunchedEffect(refreshKey) {

        // 只有第一次进页面、且没有缓存时才显示首屏 spinner。
        // 结束进程 / 注销用户触发的 refreshKey 变化不能把已显示的表格清掉，
        // 否则会像以前那样整页闪一下再重新加载。这里保持旧表，后台取到新表再替换，
        // 就是详细信息页那种“原位刷新”。
        var firstRefreshDone = false

        while (true) {

            val service = UIService.instanceOrNull()

            val allowed = service != null && service.isUiRefreshAllowed()

            // 冷启动就是「已暂停」时，本次启动里这一页第一次进来放行两帧；
            // 两帧用完 interval 回到 0，之后仍然不自动刷新。
            val warmup = service != null &&
                service.isUiRefreshAllowed() &&
                service.consumeStartupWarmupFrame(SettingsCatalog.PAGE_USERS)

            val interval = if (warmup) {
                UIService.PAUSED_STARTUP_WARMUP_INTERVAL_MS
            } else {
                service?.uiRefreshIntervalMs() ?: 0L
            }

            if (service != null && allowed) {

                if (!firstRefreshDone || interval > 0L) {

                    val next = withContext(Dispatchers.IO) {
                        service.androidUsersTable()
                    }

                    // 采集接口保证返回一整张表（失败时是空表），直接原地替换旧表。
                    table = next

                    PageDataCache.put(PageDataKey.USERS, next)

                    loaded = true

                    firstRefreshDone = true
                }
            }

            delay(if (interval > 0L) interval else USERS_IDLE_POLL_MS)
        }
    }

    val serviceAvailable = loaded

    if (!serviceAvailable) {

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }

        return
    }

    if (table.users.isEmpty()) {

        Box(Modifier.fillMaxSize())

        return
    }

    // 页标题搜索框的关键字：跨所有用户，按进程名 / PID / 包名（发布者）筛进程。
    // 用户 ID、用户名只是分组抬头，不参与匹配；否则输入 "1" 就只会剩下 1 号用户。
    val searchQuery = UIService.instanceOrNull()
        ?.pageSearchQuery(PageSearchKeys.USERS)
        .orEmpty()
        .trim()

    val displayUsers = remember(table.users, searchQuery) {

        if (searchQuery.isEmpty()) {
            table.users
        } else {
            table.users.mapNotNull { user -> user.filterByProcessQuery(searchQuery) }
        }
    }

    if (displayUsers.isEmpty()) {

        SearchNoResultsState(
            hint = AppStrings.s(R.string.search_hint_user),
            onReset = { resetPageSearch(PageSearchKeys.USERS) },
            modifier = Modifier.fillMaxSize()
        )

        return
    }

    // 行内热度用「本页全部用户合计」作分母：磁盘/网络每一行的份额加起来才是 100%。
    val diskTotalRate = table.totalDiskBytesPerSecond

    val networkTotalRate = table.totalNetworkBytesPerSecond ?: 0L

    var widths by remember { mutableStateOf(initialUsersView.columnWidths) }

    var visibleColumns by remember { mutableStateOf(initialUsersView.visibleColumns) }

    val columns = UsersColumn.values().filter { it in visibleColumns }

    // 默认按名称升序；默认状态不画箭头，用户点过表头才画。
    // 不持久化：关掉软件再回来，仍是名称升序且无箭头。
    var sortColumn by remember { mutableStateOf(UsersColumn.USER) }
    var sortAscending by remember { mutableStateOf(true) }
    var sortArrowVisible by remember { mutableStateOf(false) }

    val sortedDisplayUsers = remember(displayUsers, sortColumn, sortAscending) {
        sortUsersForColumns(displayUsers, sortColumn, sortAscending)
    }

    val horizontalState = rememberScrollState()

    val totalWidth = columns.sumOf { widths[it] ?: it.defaultWidthDp }.dp

    // 横向滚动放在最外层：表头与所有行共用同一个 scrollState，拖表头时列和行一起动。
    // 表头放在 LazyColumn 外面，所以只滚不随下翻上移；LazyColumn 只负责行和纵向滚动。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .horizontalScroll(horizontalState)
    ) {

        Column(
            modifier = Modifier
                .width(totalWidth)
                .fillMaxHeight()
        ) {

            UsersHeader(
                columns = columns,
                widths = widths,
                cpuPercent = table.totalCpuPercent,
                memoryPercent = table.systemMemoryPercent?.toDouble(),
                diskRate = table.totalDiskBytesPerSecond,
                networkRate = table.totalNetworkBytesPerSecond,
                gpuPercent = table.totalGpuPercent,
                sortColumn = sortColumn,
                sortAscending = sortAscending,
                showSortArrow = sortArrowVisible,
                onSort = { column ->
                    if (column in USERS_SORTABLE_COLUMNS) {
                        sortArrowVisible = true
                        if (sortColumn == column) {
                            sortAscending = !sortAscending
                        } else {
                            sortColumn = column
                            // 名称 / 状态 / ID 首次点击按升序，数值列首次按降序
                            sortAscending = column == UsersColumn.USER ||
                                column == UsersColumn.STATUS ||
                                column == UsersColumn.ID
                        }
                    }
                },
                onColumnMenu = { columnMenuVisible = true },
                onColumnWidthChange = { column, widthDp ->
                    widths = widths + (column to widthDp)
                },
                onColumnWidthCommit = { column, widthDp ->
                    val nextWidths = widths + (column to widthDp)
                    widths = nextWidths
                    saveUsersView(context, visibleColumns, nextWidths, resourceModes)
                }
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.Top
            ) {

                sortedDisplayUsers.forEach { user ->

                    // 搜索时强制展开：命中的进程直接露出来，不用再点一次用户行。
                    val isExpanded = searchQuery.isNotEmpty() || expanded[user.userId] == true

                    item(key = "user-${user.userId}") {

                        UsersUserRow(
                            user = user,
                            showFullAccountName = showFullAccountName,
                            expanded = isExpanded,
                            selected = selectedRowKey == "user-${user.userId}",
                            columns = columns,
                            widths = widths,
                            totalMemoryBytes = totalMemoryBytes,
                            diskTotalRate = diskTotalRate,
                            networkTotalRate = networkTotalRate,
                            resourceModes = resourceModes,
                            onToggle = {
                                // 读 map 里的当前值，而不是捕获本轮 isExpanded：
                                // pointerInput 的 key 不变时不会重启协程，捕获旧值会导致第二次点击无效
                                expanded[user.userId] = !(expanded[user.userId] == true)
                            },
                            onSelect = {
                                // 再次单击同一行保持选中，不取消；点另一行才替换。
                                selectedRowKey = "user-${user.userId}"
                            },
                            onLongPress = { userMenuTarget = user }
                        )
                    }

                    if (isExpanded) {

                        val processes = user.groups
                            .flatMap { it.processes }
                            .sortedWith(userProcessComparator(sortColumn, sortAscending))

                        if (processes.isEmpty()) {

                            item(key = "user-${user.userId}-empty") {
                                Text(
                                    text = AppStrings.s(R.string.users_android_no_apps),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .width((widths[UsersColumn.USER] ?: 232).dp)
                                        .padding(start = 40.dp, top = 4.dp, bottom = 8.dp)
                                )
                            }
                        }

                        items(
                            items = processes,
                            key = { process -> "user-${user.userId}-p-${process.pid}-${process.startTicks}" }
                        ) { process ->

                            val processKey = "process-${process.pid}-${process.startTicks}"

                            UsersProcessRow(
                                process = process,
                                userId = user.userId,
                                selected = selectedRowKey == processKey,
                                columns = columns,
                                widths = widths,
                                totalMemoryBytes = totalMemoryBytes,
                                diskTotalRate = diskTotalRate,
                                networkTotalRate = networkTotalRate,
                                resourceModes = resourceModes,
                                onSelect = {
                                    // 再次单击同一行保持选中，不取消；点另一行才替换。
                                    selectedRowKey = processKey
                                },
                                onLongPress = { processMenuTarget = process }
                            )
                        }
                    }
                }

                item(key = "users-bottom-space") {
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    userMenuTarget?.let { user ->

        UsersActionDialog(
            onDismiss = { userMenuTarget = null },
            isCurrentUser = user.isCurrent,
            expanded = expanded[user.userId] == true,
            onToggle = {
                expanded[user.userId] = !(expanded[user.userId] == true)
                userMenuTarget = null
            },
            onConnect = {
                userMenuTarget = null
                performUserAction(user.userId, AndroidUserAction.CONNECT)
            },
            onStop = {
                // 长按菜单入口不弹确认，保持原行为；确认框只挂在顶部断开图标上。
                userMenuTarget = null
                performUserAction(user.userId, AndroidUserAction.STOP)
            },
            onSendMessage = {
                userMenuTarget = null
                // 目标用户就是长按选中的这一行；标题里的用户名另取当前用户（消息来源）。
                messageTarget = user
            },
            onSwitch = {
                userMenuTarget = null
                performUserAction(user.userId, AndroidUserAction.SWITCH)
            },
            onManage = {
                userMenuTarget = null
                openUserSettings(context)
            }
        )
    }

    messageTarget?.let { target ->

        UsersSendMessageDialog(
            // 标题里的「来自 X」是当前用户（发送者），不是被投递的目标用户。
            senderLabel = table.users.firstOrNull { it.isCurrent }?.label
                ?.takeIf { it.isNotBlank() }
                ?: target.label,
            targetUserId = target.userId,
            onDismiss = { messageTarget = null },
            onSend = { title, body ->

                // 点确定就关框，发送在后台继续；成功不提示，失败才弹泡泡。
                messageTarget = null

                scope.launch {

                    val result = withContext(Dispatchers.IO) {
                        UIService.instanceOrNull()?.sendTestNotification(
                            sourcePackage = "com.android.systemui",
                            title = title,
                            content = body,
                            userId = target.userId,
                            channelId = "ALR"
                        )
                    }

                    if (result == null || !result.ok) {

                        // 失败时把真实原因带出来（例如 Shell 权限被 NMS 拒绝），不吞掉。
                        val reason = result?.output
                            ?.lineSequence()
                            ?.map { it.trim() }
                            ?.firstOrNull { line ->
                                line.isNotEmpty() &&
                                    !line.startsWith("pkg=") &&
                                    !line.startsWith("tag=") &&
                                    !line.startsWith("caller=")
                            }
                            ?.take(120)

                        Toast.makeText(
                            context,
                            if (reason == null) {
                                AppStrings.s(R.string.users_send_message_failed)
                            } else {
                                AppStrings.s(R.string.users_send_message_failed_reason, reason)
                            },
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }

    disconnectConfirmUserId?.let { userId ->

        AppAlertDialog(
            onDismissRequest = { disconnectConfirmUserId = null },
            title = {
                Text(AppStrings.s(R.string.users_disconnect_title))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        disconnectConfirmUserId = null
                        performUserAction(userId, AndroidUserAction.STOP)
                    }
                ) {
                    Text(AppStrings.s(R.string.users_disconnect_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { disconnectConfirmUserId = null }) {
                    Text(AppStrings.s(R.string.common_cancel))
                }
            }
        )
    }

    processMenuTarget?.let { process ->

        UsersProcessMenuDialog(
            onDismiss = { processMenuTarget = null },
            locationEnabled = hasUserProcessExecutablePath(process),
            onEndTask = {
                processMenuTarget = null
                killTarget = process
            },
            onResourceValues = {
                processMenuTarget = null
                resourceMenuVisible = true
            },
            onFeedback = {
                processMenuTarget = null
                openFeedback(context)
            },
            onGotoDetails = {
                processMenuTarget = null
                // 选中动作交给宿主统一入口：先切「全部进程」，再按 pid / startTicks / 进程名选中。
                // "—" 是名称缺失时的占位，不能当进程名传过去，否则详情页永远匹配不上。
                val processName = process.name.trim().takeIf { it.isNotEmpty() && !it.startsWith("—") }
                onOpenDetails(process.pid, process.startTicks, processName)
            },
            onOpenLocation = {
                processMenuTarget = null
                // 与详细页一致：原生进程直接打开；壳进程先二选一
                if (isAppProcessExecutable(process.exePath.orEmpty())) {
                    locationTarget = process
                } else {
                    openProcessLocation(context, process)
                }
            },
            onSearch = {
                processMenuTarget = null
                openWebSearch(context, process.name)
            },
            onProperties = {
                processMenuTarget = null
                propertyTarget = process
            },
            onDump = {
                processMenuTarget = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        UIService.instanceOrNull()
                            ?.dumpDetailProcessMemory(process.pid, process.startTicks, process.name)
                    }

                    if (result == null) {
                        failure = AppStrings.s(R.string.details_service_not_ready)
                    } else if (!result.ok) {
                        failure = result.reason.ifBlank {
                            AppStrings.s(R.string.details_operation_failed)
                        }
                    } else {
                        dumpResult = result
                    }
                }
            }
        )
    }

    // 壳进程打开位置：二选一，与详细信息页完全一致
    locationTarget?.let { target ->

        val apkPath = remember(target.pid, target.startTicks, target.packageName, target.packageDisplayName) {
            resolveUserProcessApk(context, target)
        }

        UsersLocationDialog(
            packageEnabled = apkPath != null,
            onDismiss = { locationTarget = null },
            onOpenFile = {
                locationTarget = null
                openUserProcessExecutable(context, target)
            },
            onOpenPackage = {
                locationTarget = null
                apkPath?.let { openFilePath(context, it) }
            }
        )
    }

    if (columnMenuVisible) {

        UsersColumnsDialog(
            visibleColumns = visibleColumns,
            onDismiss = { columnMenuVisible = false },
            onToggle = { column ->
                val next = if (column in visibleColumns) {
                    visibleColumns - column
                } else {
                    visibleColumns + column
                } + UsersColumn.USER

                visibleColumns = next
                saveVisibleUsersColumns(context, next, widths, resourceModes)
                columnMenuVisible = false
            },
            onResourceValues = {
                columnMenuVisible = false
                resourceMenuVisible = true
            }
        )
    }

    if (resourceMenuVisible) {

        UsersResourceMenuDialog(
            onDismiss = { resourceMenuVisible = false },
            onPick = { kind ->
                resourceMenuVisible = false
                resourceModeKind = kind
            }
        )
    }

    resourceModeKind?.let { kind ->

        UsersResourceModeDialog(
            kind = kind,
            current = resourceModes.modeOf(kind),
            onDismiss = { resourceModeKind = null },
            onSelect = { mode ->
                val nextModes = resourceModes.with(kind, mode)
                resourceModes = nextModes
                saveUsersResourceMode(context, visibleColumns, widths, nextModes)
                resourceModeKind = null
            }
        )
    }

    propertyTarget?.let { process ->

        UsersPropertiesDialog(
            process = process,
            onDismiss = { propertyTarget = null }
        )
    }

    killTarget?.let { process ->

        AppAlertDialog(
            onDismissRequest = { killTarget = null },
            title = {
                Text(
                    text = AppStrings.s(R.string.details_end_confirm, process.name),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = AppStrings.s(R.string.details_end_warning_app) +
                        AppStrings.s(R.string.details_end_warning_system),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        killTarget = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                UIService.instanceOrNull()
                                    ?.killDetailProcess(process.pid, process.startTicks)
                            }
                            if (result?.ok == true) {
                                refreshKey += 1
                            } else {
                                failure = result?.reason
                                    ?.takeIf { it.isNotBlank() }
                                    ?: AppStrings.s(R.string.details_service_not_ready)
                            }
                        }
                    }
                ) {
                    Text(AppStrings.s(R.string.details_end_process))
                }
            },
            dismissButton = {
                TextButton(onClick = { killTarget = null }) {
                    Text(AppStrings.s(R.string.common_cancel))
                }
            }
        )
    }

    dumpResult?.let { result ->

        AppAlertDialog(
            onDismissRequest = { dumpResult = null },
            title = { Text(AppStrings.s(R.string.details_dump_title)) },
            text = {
                Text(
                    if (result.ok) {
                        AppStrings.s(
                            R.string.details_dump_done,
                            result.path,
                            formatBytes(result.bytes),
                            result.segments
                        )
                    } else {
                        AppStrings.s(R.string.details_dump_failed, result.reason)
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { dumpResult = null }) {
                    Text(AppStrings.s(R.string.common_ok))
                }
            }
        )
    }

    failure?.let { message ->

        UsersFailureDialog(
            message = message,
            onDismiss = { failure = null }
        )
    }
}

/**
 * 用户页顶部的三个图标，顺序与 Windows 任务管理器一致：
 * 断开连接 / 管理用户账户 / 更多。不提供「运行新任务」。
 *
 * 点击只发动作，是否成立由 [UsersToolbarState] 和页面当前选中行决定。
 */
@Composable
internal fun UsersToolbarIcons(
    state: UsersToolbarState,
    onAction: (UsersToolbarAction) -> Unit,
    modifier: Modifier = Modifier
) {

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {

        UsersToolbarIcon(
            image = Icons.Default.PersonOff,
            contentDescription = AppStrings.s(R.string.users_toolbar_disconnect),
            enabled = state.canDisconnect,
            onClick = { onAction(UsersToolbarAction.DISCONNECT) }
        )

        UsersToolbarIcon(
            image = Icons.Default.ManageAccounts,
            contentDescription = AppStrings.s(R.string.users_toolbar_manage),
            enabled = !state.busy,
            onClick = { onAction(UsersToolbarAction.MANAGE_ACCOUNTS) }
        )

        UsersOverflowMenu(
            state = state,
            onAction = onAction
        )
    }
}

@Composable
private fun UsersToolbarIcon(
    image: ImageVector,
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

/**
 * 「更多」：与其它页同样从按钮下方展开，只有两项。
 *
 * 打开文件位置只对进程行可用；在线搜索在用户行上仍可点击（Windows 也是可点但无动作），
 * 真正的空操作由页面的动作处理函数保证，这里只决定可用态。
 */
@Composable
private fun UsersOverflowMenu(
    state: UsersToolbarState,
    onAction: (UsersToolbarAction) -> Unit
) {

    var expanded by remember { mutableStateOf(false) }

    Box {

        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(17.dp))
                .clickable(enabled = !state.busy) { expanded = true },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.MoreHoriz,
                contentDescription = AppStrings.s(R.string.users_toolbar_more),
                modifier = Modifier.size(20.dp),
                tint = if (state.busy) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.users_toolbar_open_location)) },
                enabled = state.canOpenLocation,
                onClick = {
                    expanded = false
                    onAction(UsersToolbarAction.OPEN_LOCATION)
                }
            )

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.users_toolbar_search_online)) },
                enabled = state.canSearchOnline,
                onClick = {
                    expanded = false
                    onAction(UsersToolbarAction.SEARCH_ONLINE)
                }
            )
        }
    }
}

/**
 * 表头：第一行是汇总数值（8.0% / 91.2% / 0.0 MB/s / 0.00 Mbps），第二行才是列名。
 * 汇总值不是 0 占位：没有网络统计时显示「—」。
 *
 * 表头固定在 LazyColumn 顶部；横向跟表格一起滚。
 * 按住任意列的右边界左右拖 = 改这一列的宽度；点击任意列 = 按这一列排序。
 */
@Composable
private fun UsersHeader(
    columns: List<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    cpuPercent: Double,
    memoryPercent: Double?,
    diskRate: Long,
    networkRate: Long?,
    gpuPercent: Double?,
    sortColumn: UsersColumn,
    sortAscending: Boolean,
    showSortArrow: Boolean,
    onSort: (UsersColumn) -> Unit,
    onColumnMenu: () -> Unit,
    onColumnWidthChange: (UsersColumn, Int) -> Unit,
    onColumnWidthCommit: (UsersColumn, Int) -> Unit
) {

    val density = LocalDensity.current

    val latestColumns by rememberUpdatedState(columns)

    val totalWidth = columns.sumOf { widths[it] ?: it.defaultWidthDp }.dp

    val latestWidths by rememberUpdatedState(widths)

    // 拖动协程常驻，回调必须取最新一版，否则连续拖两列时第二列会拿第一次组合的 widths 覆盖回去
    val currentWidthChange by rememberUpdatedState(onColumnWidthChange)
    val currentWidthCommit by rememberUpdatedState(onColumnWidthCommit)
    val currentColumnMenu by rememberUpdatedState(onColumnMenu)
    val currentSort by rememberUpdatedState(onSort)

    val resizeTouchPx = with(density) { USERS_COLUMN_RESIZE_TOUCH_DP.dp.toPx() }

    // 点表头任意一行都能排序；offset 落在哪一列按当前列宽累加判断。
    fun columnAt(x: Float): UsersColumn? {
        var edge = 0f
        for (column in latestColumns) {
            edge += with(density) {
                (latestWidths[column] ?: column.defaultWidthDp).dp.toPx()
            }
            if (x < edge) return column
        }
        return null
    }

    val dividerColor = MaterialTheme.colorScheme.outlineVariant

    Column(
        Modifier
            .width(totalWidth)
            .background(MaterialTheme.colorScheme.surfaceVariant)

            // 列边界线：既分开两列，也提示"竖线就是拖宽把手"
            .drawBehind {

                val stroke = 1.dp.toPx()

                var edge = 0f

                latestColumns.forEachIndexed { index, column ->

                    edge += (latestWidths[column] ?: column.defaultWidthDp).dp.toPx()

                    if (index != latestColumns.lastIndex && edge <= size.width) {

                        drawLine(
                            color = dividerColor,
                            start = Offset(edge - stroke / 2f, 0f),
                            end = Offset(edge - stroke / 2f, size.height),
                            strokeWidth = stroke
                        )
                    }
                }
            }

            // 拖宽：按下点落在某列右边界 ±18dp 才接管；没过触摸阈值不消费，横向滚动照常
            .pointerInput(Unit) {

                awaitEachGesture {

                    val down = awaitFirstDown(requireUnconsumed = false)

                    var hitColumn: UsersColumn? = null
                    var hitStartWidth = 0
                    var boundary = 0f

                    for (column in latestColumns) {

                        val widthDp = latestWidths[column] ?: column.defaultWidthDp

                        boundary += widthDp.dp.toPx()

                        if (abs(down.position.x - boundary) <= resizeTouchPx) {
                            hitColumn = column
                            hitStartWidth = widthDp
                            break
                        }
                    }

                    val column = hitColumn ?: return@awaitEachGesture

                    var accumulatedDx = 0f
                    var dragging = false
                    var width = hitStartWidth

                    while (true) {

                        val event = awaitPointerEvent()

                        val change = event.changes.firstOrNull { it.id == down.id } ?: break

                        if (change.changedToUpIgnoreConsumed()) break

                        accumulatedDx += change.positionChange().x

                        if (!dragging && abs(accumulatedDx) > viewConfiguration.touchSlop) {
                            dragging = true
                        }

                        if (dragging) {

                            width = (hitStartWidth + accumulatedDx / density.density)
                                .toInt()
                                .coerceIn(USERS_COLUMN_MIN_WIDTH_DP, USERS_COLUMN_MAX_WIDTH_DP)

                            currentWidthChange(column, width)

                            change.consume()
                        }
                    }

                    if (dragging) currentWidthCommit(column, width)
                }
            }
    ) {

        Row(
            Modifier
                .width(totalWidth)
                .height(27.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            columnAt(offset.x)?.let { column ->
                                if (column in USERS_SORTABLE_COLUMNS) currentSort(column)
                            }
                        }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val widthDp = widths[column] ?: column.defaultWidthDp

                when (column) {
                    UsersColumn.CPU -> UsersHeaderValueSummary(
                        value = String.format(Locale.US, "%.1f%%", cpuPercent),
                        widthDp = widthDp
                    )

                    UsersColumn.MEMORY -> UsersHeaderValueSummary(
                        value = memoryPercent?.let {
                            String.format(Locale.US, "%.1f%%", it)
                        } ?: AppStrings.s(R.string.users_no_value),
                        widthDp = widthDp
                    )

                    UsersColumn.DISK -> UsersHeaderValueSummary(
                        value = formatRatePerSecond(diskRate),
                        widthDp = widthDp
                    )

                    UsersColumn.NETWORK -> UsersHeaderValueSummary(
                        value = networkRate?.let { formatBitsPerSecond(it) }
                            ?: AppStrings.s(R.string.users_no_value),
                        widthDp = widthDp
                    )

                    UsersColumn.GPU -> UsersHeaderValueSummary(
                        value = gpuPercent?.let {
                            String.format(Locale.US, "%.1f%%", it)
                        } ?: AppStrings.s(R.string.users_no_value),
                        widthDp = widthDp
                    )

                    else -> Spacer(Modifier.width(widthDp.dp))
                }
            }
        }

        // 点列名 = 按这一列排序；长按打开「选择列」。拖列宽仍由外层 pointerInput 处理。
        Row(
            Modifier
                .width(totalWidth)
                .height(26.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            columnAt(offset.x)?.let { column ->
                                if (column in USERS_SORTABLE_COLUMNS) currentSort(column)
                            }
                        },
                        onLongPress = { currentColumnMenu() }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val active = showSortArrow && sortColumn == column

                UsersHeaderLabel(
                    text = AppStrings.s(column.labelRes) + if (active) {
                        if (sortAscending) " ↑" else " ↓"
                    } else "",
                    widthDp = widths[column] ?: column.defaultWidthDp
                )
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
private fun UsersHeaderLabel(
    text: String,
    widthDp: Int
) {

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
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun UsersHeaderValueSummary(
    value: String,
    widthDp: Int
) {

    Box(
        Modifier
            .width(widthDp.dp)
            .fillMaxHeight()
            .padding(start = 8.dp, end = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {

        Text(
            text = value,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 用户行：chevron + 用户图标 + 名称/进程数 + 状态 + 四项指标。
 * 左侧箭头只负责展开 / 收起；点该行其它区域只做选中；长按弹账户菜单。
 */
@Composable
private fun UsersUserRow(
    user: AndroidUserSummary,
    showFullAccountName: Boolean,
    expanded: Boolean,
    selected: Boolean,
    columns: List<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    totalMemoryBytes: Long,
    diskTotalRate: Long,
    networkTotalRate: Long,
    resourceModes: UsersResourceModes,
    onToggle: () -> Unit,
    onSelect: () -> Unit,
    onLongPress: () -> Unit
) {

    val totalWidth = columns.sumOf { widths[it] ?: it.defaultWidthDp }.dp

    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "usersUserArrow"
    )

    val background by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 180),
        label = "usersUserSelection"
    )

    // pointerInput 只在 key 变化时重启；用 rememberUpdatedState 保证点击时调用的是最新回调，
    // 否则行展开后仍会调用第一次组合时捕获的旧 onToggle，表现为“只能展开、关不上”。
    val currentToggle by rememberUpdatedState(onToggle)
    val currentSelect by rememberUpdatedState(onSelect)
    val currentLongPress by rememberUpdatedState(onLongPress)

    val userWidth = widths[UsersColumn.USER] ?: UsersColumn.USER.defaultWidthDp

    // 主标题：设置「显示完整用户名」开启时显示「用户名(用户 N)」；
    // 关闭时只显示用户 ID（如「用户N」），不再拼账户名。
    // 读不到账户名时 label 本身就是「用户 N」，不再重复追加。
    val idName = AppStrings.s(R.string.users_android_title, user.userId)

    val displayName = when {

        // uid 为 -1 的「未知用户」没有真实用户 ID，保留标签，不拼「用户 -1」。
        user.userId < 0 -> user.label

        !showFullAccountName -> idName

        user.label.isBlank() || user.label == idName -> idName

        else -> AppStrings.s(R.string.users_user_name, user.label, user.userId)
    }

    Row(
        modifier = Modifier
            .width(totalWidth)
            .height(40.dp)
            .background(background),
        verticalAlignment = Alignment.CenterVertically
    ) {

        // 左侧箭头：只负责展开 / 收起，点它不触发选中；长按仍弹账户菜单
        Box(
            Modifier
                .width(28.dp)
                .fillMaxHeight()
                .pointerInput(user.userId) {
                    detectTapGestures(
                        onTap = { currentToggle() },
                        onLongPress = { currentLongPress() }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(arrowRotation),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 箭头以外的区域：点击选择，长按弹账户菜单
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(user.userId) {
                    detectTapGestures(
                        onTap = { currentSelect() },
                        onLongPress = { currentLongPress() }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {

            Row(
                Modifier
                    .width((userWidth - 28).dp)
                    .fillMaxHeight()
                    .padding(start = 6.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {

                Box(
                    Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    UsersUserAvatar(userId = user.userId)
                }

                Spacer(Modifier.width(6.dp))

                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Text(
                        text = displayName,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )

                    Spacer(Modifier.width(4.dp))

                    Text(
                        text = AppStrings.s(R.string.users_processes_count, user.processCount),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            columns.forEach { column ->

                if (column == UsersColumn.USER) return@forEach

                UsersUserDataCell(
                    column = column,
                    user = user,
                    widthDp = widths[column] ?: column.defaultWidthDp,
                    totalMemoryBytes = totalMemoryBytes,
                    diskTotalRate = diskTotalRate,
                    networkTotalRate = networkTotalRate,
                    resourceModes = resourceModes
                )
            }
        }
    }
}

/**
 * 用户行头像：后端按 root 文件、普通应用 UserManager、OEM PackageManager、
 * shell UserManager 的顺序尝试；全部读不到时退回通用账户图标。
 */
@Composable
private fun UsersUserAvatar(userId: Int) {

    var avatar by remember(userId) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(userId) {
        avatar = loadAndroidUserAvatar(userId)
    }

    val bitmap = avatar

    if (bitmap != null) {

        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
        )

        return
    }

    Icon(
        imageVector = Icons.Default.SupervisorAccount,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/**
 * 读某个 Android 用户的头像：交给后端按 root / UserManager / PackageManager /
 * shell 多通路尝试，全部失败返回 null，由界面显示通用图标。
 */
private suspend fun loadAndroidUserAvatar(userId: Int): ImageBitmap? =
    withContext(Dispatchers.IO) {

        val raw = runCatching {
            UIService.instanceOrNull()?.androidUserAvatar(userId)
        }.getOrNull()

        if (raw == null || raw.isEmpty()) return@withContext null

        runCatching {
            BitmapFactory.decodeByteArray(raw, 0, raw.size)?.asImageBitmap()
        }.getOrNull()
    }

/**
 * 进程行：缩进 + 应用图标 + 进程名 + 数值。
 * 状态列留空（和 Windows 一样只对用户标记已连接/运行中）；点击选中，长按弹进程菜单。
 */
@Composable
private fun UsersProcessRow(
    process: UserProcessRow,
    userId: Int,
    selected: Boolean,
    columns: List<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    totalMemoryBytes: Long,
    diskTotalRate: Long,
    networkTotalRate: Long,
    resourceModes: UsersResourceModes,
    onSelect: () -> Unit,
    onLongPress: () -> Unit
) {

    val totalWidth = columns.sumOf { widths[it] ?: it.defaultWidthDp }.dp

    val background by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 180),
        label = "usersProcessSelection"
    )

    // 同一进程 key 不变时 pointerInput 不会重启，长按必须取最新快照，否则菜单里是旧数值
    val currentSelect by rememberUpdatedState(onSelect)
    val currentLongPress by rememberUpdatedState(onLongPress)

    Row(
        modifier = Modifier
            .width(totalWidth)
            .height(34.dp)
            .background(background)
            .pointerInput(process.pid, process.startTicks) {
                detectTapGestures(
                    onTap = { currentSelect() },
                    onLongPress = { currentLongPress() }
                )
            },
        verticalAlignment = Alignment.CenterVertically
    ) {

        Row(
            Modifier
                .width((widths[UsersColumn.USER] ?: UsersColumn.USER.defaultWidthDp).dp)
                .fillMaxHeight()
                .padding(start = 34.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            UsersProcessIcon(process.packageName, userId)

            Spacer(Modifier.width(8.dp))

            Text(
                text = process.name,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )

            Spacer(Modifier.width(5.dp))

            Text(
                text = process.pid.toString(),
                fontSize = 9.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }

        columns.forEach { column ->

            if (column == UsersColumn.USER) return@forEach

            UsersProcessDataCell(
                column = column,
                process = process,
                widthDp = widths[column] ?: column.defaultWidthDp,
                totalMemoryBytes = totalMemoryBytes,
                diskTotalRate = diskTotalRate,
                networkTotalRate = networkTotalRate,
                resourceModes = resourceModes
            )
        }
    }
}

/** 用户行里除「用户」身份列以外的单元格。 */
@Composable
private fun UsersUserDataCell(
    column: UsersColumn,
    user: AndroidUserSummary,
    widthDp: Int,
    totalMemoryBytes: Long,
    diskTotalRate: Long,
    networkTotalRate: Long,
    resourceModes: UsersResourceModes
) {

    when (column) {
        UsersColumn.ID -> UsersValueCell(
            text = if (user.userId >= 0) user.userId.toString() else "",
            fraction = null,
            widthDp = widthDp,
            emphasize = true
        )

        UsersColumn.STATUS -> UsersStatusCell(
            text = user.status,
            widthDp = widthDp
        )

        UsersColumn.CPU -> UsersValueCell(
            text = String.format(Locale.getDefault(), "%.1f%%", user.cpuPercent),
            fraction = (user.cpuPercent / 100.0).coerceIn(0.0, 1.0),
            widthDp = widthDp,
            emphasize = true
        )

        UsersColumn.MEMORY -> UsersValueCell(
            text = if (resourceModes.memory == UsersResourceMode.PERCENT) {
                resourcePercentText(user.memoryBytes, totalMemoryBytes)
            } else {
                formatMemory(user.memoryBytes)
            },
            fraction = fraction(user.memoryBytes, totalMemoryBytes),
            widthDp = widthDp,
            emphasize = true
        )

        UsersColumn.DISK -> UsersValueCell(
            text = if (resourceModes.disk == UsersResourceMode.PERCENT) {
                resourcePercentText(user.diskBytesPerSecond, diskTotalRate)
            } else {
                formatRatePerSecond(user.diskBytesPerSecond)
            },
            fraction = fraction(user.diskBytesPerSecond, diskTotalRate),
            widthDp = widthDp,
            emphasize = true
        )

        UsersColumn.NETWORK -> UsersValueCell(
            text = when {
                user.networkBytesPerSecond == null -> AppStrings.s(R.string.users_no_value)
                resourceModes.network == UsersResourceMode.PERCENT ->
                    resourcePercentText(user.networkBytesPerSecond, networkTotalRate)
                else -> formatBitsPerSecond(user.networkBytesPerSecond)
            },
            fraction = user.networkBytesPerSecond
                ?.let { fraction(it, networkTotalRate) },
            widthDp = widthDp,
            emphasize = true
        )

        UsersColumn.GPU -> UsersValueCell(
            text = user.gpuPercent?.let {
                String.format(Locale.US, "%.1f%%", it)
            } ?: AppStrings.s(R.string.users_no_value),
            fraction = user.gpuPercent?.div(100.0)?.coerceIn(0.0, 1.0),
            widthDp = widthDp,
            emphasize = true
        )

        // Android 没有对应概念，列可以显示，但格子留空
        UsersColumn.SESSION,
        UsersColumn.CLIENT_NAME,
        UsersColumn.GPU_ENGINE -> Spacer(Modifier.width(widthDp.dp))

        UsersColumn.USER -> Unit
    }
}

/** 进程行里除「用户」身份列以外的单元格。 */
@Composable
private fun UsersProcessDataCell(
    column: UsersColumn,
    process: UserProcessRow,
    widthDp: Int,
    totalMemoryBytes: Long,
    diskTotalRate: Long,
    networkTotalRate: Long,
    resourceModes: UsersResourceModes
) {

    when (column) {
        UsersColumn.ID -> UsersValueCell(
            text = process.pid.toString(),
            fraction = null,
            widthDp = widthDp
        )

        UsersColumn.STATUS -> UsersStatusCell(
            text = process.state,
            widthDp = widthDp
        )

        UsersColumn.CPU -> UsersValueCell(
            text = String.format(Locale.getDefault(), "%.1f%%", process.cpuPercent),
            fraction = (process.cpuPercent / 100.0).coerceIn(0.0, 1.0),
            widthDp = widthDp
        )

        UsersColumn.MEMORY -> UsersValueCell(
            text = if (resourceModes.memory == UsersResourceMode.PERCENT) {
                resourcePercentText(process.memoryBytes, totalMemoryBytes)
            } else {
                formatMemory(process.memoryBytes)
            },
            fraction = fraction(process.memoryBytes, totalMemoryBytes),
            widthDp = widthDp
        )

        UsersColumn.DISK -> UsersValueCell(
            text = if (resourceModes.disk == UsersResourceMode.PERCENT) {
                resourcePercentText(process.diskBytesPerSecond, diskTotalRate)
            } else {
                formatRatePerSecond(process.diskBytesPerSecond)
            },
            fraction = fraction(process.diskBytesPerSecond, diskTotalRate),
            widthDp = widthDp
        )

        UsersColumn.NETWORK -> UsersValueCell(
            text = when {
                process.networkBytesPerSecond == null -> AppStrings.s(R.string.users_no_value)
                resourceModes.network == UsersResourceMode.PERCENT ->
                    resourcePercentText(process.networkBytesPerSecond, networkTotalRate)
                else -> formatBitsPerSecond(process.networkBytesPerSecond)
            },
            fraction = process.networkBytesPerSecond
                ?.let { fraction(it, networkTotalRate) },
            widthDp = widthDp
        )

        UsersColumn.GPU -> UsersValueCell(
            text = process.gpuPercent?.let {
                String.format(Locale.US, "%.1f%%", it)
            } ?: AppStrings.s(R.string.users_no_value),
            fraction = process.gpuPercent?.div(100.0)?.coerceIn(0.0, 1.0),
            widthDp = widthDp
        )

        UsersColumn.SESSION,
        UsersColumn.CLIENT_NAME,
        UsersColumn.GPU_ENGINE -> Spacer(Modifier.width(widthDp.dp))

        UsersColumn.USER -> Unit
    }
}

@Composable
private fun UsersStatusCell(
    text: String,
    widthDp: Int
) {

    Box(
        Modifier
            .width(widthDp.dp)
            .fillMaxHeight()
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {

        Text(
            text = text,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 进程图标：Android 包进程按「包名 + Android 用户」取图标（走 [ProcessIconCache] 缓存）。
 *
 * 别的 Android 用户里装的包，在当前用户的 PackageManager 里是查不到的；
 * 必须带上 userId 让缓存层按那个用户的 APK 路径解析。
 */
@Composable
private fun UsersProcessIcon(packageName: String?, userId: Int) {

    var icon by remember(packageName, userId) {
        mutableStateOf(packageName?.let { ProcessIconCache.cached(it, userId) })
    }

    LaunchedEffect(packageName, userId) {

        if (packageName != null && !ProcessIconCache.isKnown(packageName, userId)) {
            icon = withContext(Dispatchers.IO) {
                ProcessIconCache.load(packageName, userId)
            }
        }
    }

    if (icon != null) {

        Image(
            bitmap = icon as ImageBitmap,
            contentDescription = null,
            modifier = Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(4.dp))
        )

        return
    }

    Box(
        Modifier
            .size(18.dp)
            .clip(RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.Apps,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * 一个数值格：文字压在按数值比例着色的底上。
 *
 * 和进程页统一口径：整格浅蓝底色，颜色深浅只由 fraction 决定；
 * null = 没有数据（`—`）不画底色，0 是真实值，给最浅一档。
 */
@Composable
private fun UsersValueCell(
    text: String,
    fraction: Double?,
    widthDp: Int,
    emphasize: Boolean = false
) {

    val safeFraction = fraction?.toFloat()?.coerceIn(0.0f, 1.0f)

    // 默认跟随设置页强调色；打开「表格强调颜色」后退回旧版用户页那支固定醒目蓝。
    val heat = tableHeatColor(safeFraction)

    // 和进程页同一种画法：底色铺满整格，文字靠右，0 也给最浅一档，null 不画。
    Box(
        Modifier
            .width(widthDp.dp)
            .fillMaxHeight()
            .background(heat)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterEnd
    ) {

        Text(
            text = text,
            fontSize = 11.sp,
            color = if (emphasize) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 「发送消息」编辑框：标题默认「来自 <当前用户名> 的消息」，正文空白。
 *
 * 确认后由调用方走 SystemUI 的 ALR 渠道投递到长按选中的目标用户，不在 UI 层拼 Notification。
 */
@Composable
private fun UsersSendMessageDialog(
    senderLabel: String,
    targetUserId: Int,
    onDismiss: () -> Unit,
    onSend: (title: String, body: String) -> Unit
) {

    var title by remember(targetUserId) {
        mutableStateOf(
            AppStrings.s(
                R.string.users_send_message_default_title,
                senderLabel
            )
        )
    }

    var body by remember(targetUserId) { mutableStateOf("") }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(AppStrings.s(R.string.users_send_message_title))
        },
        text = {
            Column {

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = {
                        Text(AppStrings.s(R.string.users_send_message_title_label))
                    },
                    minLines = 1,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = {
                        Text(AppStrings.s(R.string.users_send_message_body_label))
                    },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(title.trim(), body) },
                enabled = title.isNotBlank()
            ) {
                Text(AppStrings.s(R.string.common_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppStrings.s(R.string.common_cancel))
            }
        }
    )
}

/**
 * 用户长按菜单。
 *
 * 当前运行账户只给三项：展开(P) / 断开连接 / 管理用户账户(M)。
 * 非当前账户才给完整功能：展开(P) / 连接(C) / 注销(I) / 发送消息(S) / 切换用户账户(W) / 管理用户账户(M)。
 *
 * 发送消息打开标题/正文编辑框，确认后用 SystemUI 的 ALR 渠道投递到长按选中的用户。
 * 切账户与管账户之间那条线必须保留。
 */
@Composable
private fun UsersActionDialog(
    onDismiss: () -> Unit,
    isCurrentUser: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onConnect: () -> Unit,
    onStop: () -> Unit,
    onSendMessage: () -> Unit,
    onSwitch: () -> Unit,
    onManage: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                UsersMenuItem(
                    label = AppStrings.s(
                        if (expanded) R.string.users_menu_collapse else R.string.users_menu_expand
                    ),
                    onClick = onToggle
                )

                if (isCurrentUser) {

                    // 当前账户只保留断开连接；连接/注销/发消息/切账户都没意义
                    UsersMenuItem(
                        label = AppStrings.s(R.string.users_toolbar_disconnect),
                        onClick = onStop
                    )

                } else {

                    UsersMenuItem(
                        label = AppStrings.s(R.string.users_menu_connect),
                        onClick = onConnect
                    )

                    UsersMenuItem(
                        label = AppStrings.s(R.string.users_menu_stop),
                        onClick = onStop
                    )

                    // 发送消息：打开标题/正文编辑框，确认后走 SystemUI 的 ALR 渠道投递
                    UsersMenuItem(
                        label = AppStrings.s(R.string.users_menu_send_message),
                        onClick = onSendMessage
                    )

                    UsersMenuItem(
                        label = AppStrings.s(R.string.users_menu_switch),
                        onClick = onSwitch
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_menu_manage),
                    onClick = onManage
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/**
 * 进程长按菜单：
 * 结束任务(E) / 资源值(V) > / 提供反馈(B) / ─ / 效能模式(M)灰 / 调试(D)灰 /
 * 创建内存转储文件(C) / ─ / 转到详细信息(G) / 打开文件所在的位置(O) / 在线搜索(S) / 属性(I)
 */
@Composable
private fun UsersProcessMenuDialog(
    onDismiss: () -> Unit,
    locationEnabled: Boolean,
    onEndTask: () -> Unit,
    onResourceValues: () -> Unit,
    onFeedback: () -> Unit,
    onGotoDetails: () -> Unit,
    onOpenLocation: () -> Unit,
    onSearch: () -> Unit,
    onProperties: () -> Unit,
    onDump: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_end_task),
                    onClick = onEndTask
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_proc_resource),
                    arrow = true,
                    onClick = onResourceValues
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_feedback),
                    onClick = onFeedback
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // 效能模式 / 调试：按用户要求先置灰，不做假动作
                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_efficiency),
                    enabled = false,
                    onClick = {}
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_debug),
                    enabled = false,
                    onClick = {}
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_dump),
                    onClick = onDump
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_proc_details),
                    onClick = onGotoDetails
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.details_menu_open_location),
                    enabled = locationEnabled,
                    onClick = onOpenLocation
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_proc_search),
                    onClick = onSearch
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_proc_properties),
                    onClick = onProperties
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

@Composable
private fun ColumnScope.UsersMenuItem(
    label: String,
    enabled: Boolean = true,
    arrow: Boolean = false,
    checked: Boolean = false,
    checkable: Boolean = false,
    onClick: () -> Unit
) {

    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
    ) {

        if (checkable) {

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
        }

        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // TextButton 默认拿 primary（蓝），这里跟其他页的菜单一样用正文黑
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            }
        )

        if (arrow) {

            Icon(
                imageVector = Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }
            )
        }
    }
}

/** 失败提示：与详细信息页一致，红底叹号 + 原因 + 一个「确定」。 */
@Composable
private fun UsersFailureDialog(
    message: String,
    onDismiss: () -> Unit
) {

    AppAlertDialog(
        // 结果通知：只有点「确定」才关，点空白 / 返回键不消失
        onDismissRequest = { },
        title = {
            Text(
                text = AppStrings.s(R.string.details_operation_failed),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            OperationFailureBody(message)
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(AppStrings.s(R.string.common_ok))
            }
        }
    )
}

/** 长按列头：勾选要显示的列，最后一项进入「资源值」。 */
@Composable
private fun UsersColumnsDialog(
    visibleColumns: Set<UsersColumn>,
    onDismiss: () -> Unit,
    onToggle: (UsersColumn) -> Unit,
    onResourceValues: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {

                UsersColumn.values()
                    .filter { it != UsersColumn.USER }
                    .forEach { column ->

                        UsersMenuItem(
                            label = AppStrings.s(column.labelRes),
                            checked = column in visibleColumns,
                            checkable = true,
                            onClick = { onToggle(column) }
                        )
                    }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_proc_resource),
                    arrow = true,
                    onClick = onResourceValues
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/** 资源值第一层：内存(M) / 磁盘(K) / 网络(N)，每一项再打开百分比 / 值。 */
@Composable
private fun UsersResourceMenuDialog(
    onDismiss: () -> Unit,
    onPick: (UsersResourceKind) -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppStrings.s(R.string.users_proc_resource_title)) },
        text = {
            Column {

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_resource_memory),
                    arrow = true,
                    onClick = { onPick(UsersResourceKind.MEMORY) }
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_resource_disk),
                    arrow = true,
                    onClick = { onPick(UsersResourceKind.DISK) }
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_resource_network),
                    arrow = true,
                    onClick = { onPick(UsersResourceKind.NETWORK) }
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/** 资源值第二层：只保留百分比 / 值两项，点哪一项立即确认并关闭。 */
@Composable
private fun UsersResourceModeDialog(
    kind: UsersResourceKind,
    current: UsersResourceMode,
    onDismiss: () -> Unit,
    onSelect: (UsersResourceMode) -> Unit
) {

    val title = when (kind) {
        UsersResourceKind.MEMORY -> AppStrings.s(R.string.users_resource_memory)
        UsersResourceKind.DISK -> AppStrings.s(R.string.users_resource_disk)
        UsersResourceKind.NETWORK -> AppStrings.s(R.string.users_resource_network)
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_resource_percent),
                    checked = current == UsersResourceMode.PERCENT,
                    checkable = true,
                    onClick = { onSelect(UsersResourceMode.PERCENT) }
                )

                UsersMenuItem(
                    label = AppStrings.s(R.string.users_resource_value),
                    checked = current == UsersResourceMode.VALUE,
                    checkable = true,
                    onClick = { onSelect(UsersResourceMode.VALUE) }
                )
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

/** 属性：当前行已有的字段；没有的写「—」，不拿 0 或空串冒充。 */
@Composable
private fun UsersPropertiesDialog(
    process: UserProcessRow,
    onDismiss: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppStrings.s(R.string.users_proc_properties_title)) },
        text = {
            // 整段包在 SelectionContainer 里：长按任意一项即可选中并复制。
            SelectionContainer {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {

                UsersPropertyLine(AppStrings.s(R.string.dcol_name), process.name)

                UsersPropertyLine("PID", process.pid.toString())

                UsersPropertyLine(
                    AppStrings.s(R.string.users_col_status),
                    process.state.ifBlank { AppStrings.s(R.string.users_no_value) }
                )

                UsersPropertyLine(
                    AppStrings.s(R.string.dcol_path),
                    process.exePath?.takeIf { it.isNotBlank() }
                        ?: AppStrings.s(R.string.users_no_value)
                )

                UsersPropertyLine(
                    AppStrings.s(R.string.users_col_cpu),
                    String.format(Locale.getDefault(), "%.1f%%", process.cpuPercent)
                )

                UsersPropertyLine(
                    AppStrings.s(R.string.users_col_memory),
                    formatMemory(process.memoryBytes)
                )

                UsersPropertyLine(
                    AppStrings.s(R.string.users_col_disk),
                    formatRatePerSecond(process.diskBytesPerSecond)
                )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(AppStrings.s(R.string.common_ok))
            }
        }
    )
}

@Composable
private fun UsersPropertyLine(label: String, value: String) {

    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {

        Text(
            text = label,
            modifier = Modifier.width(92.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

/** 连接 / 注销 / 切换：拿不到服务也要给失败原因，不能静默。 */
private fun runUserAction(userId: Int, action: AndroidUserAction): ProcessActionResult {

    val service = UIService.instanceOrNull()
        ?: return ProcessActionResult(
            ok = false,
            reason = AppStrings.s(R.string.users_action_no_service)
        )

    return service.androidUserAction(action, userId)
}

/** 管理用户账户：交给系统自己的多用户设置页，不在应用里做一套假的账户管理。 */
private fun openUserSettings(context: Context) {

    val candidates = listOf(
        Intent("android.settings.USER_SETTINGS")
    )

    candidates.forEach { intent ->

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            context.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // 试下一个
        } catch (_: SecurityException) {
            // 试下一个
        }
    }
}

private fun openFeedback(context: Context) {

    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SETTINGS_FEEDBACK_URL))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // 没有浏览器就静默，不弹假提示
    } catch (_: SecurityException) {
        // 同上
    }
}

private fun openWebSearch(context: Context, query: String) {

    val intent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("https://www.bing.com/search?q=" + Uri.encode(query))
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // 无浏览器就放弃
    } catch (_: SecurityException) {
        // 同上
    }
}

/**
 * 打开文件所在的位置：与详细信息页同一套解析口径。
 *
 * - 以进程自己报出的 EXE_PATH 为准，不拿进程显示名去猜包；
 * - 原生进程直接打开该可执行文件；
 * - `app_process*` / `tango_translator` / `zygote_tango` 这类壳进程，
 *   改为打开该进程所属包的 base.apk（包名取后端归好的 [UserProcessRow.packageName]）；
 * - 没有 EXE_PATH，或壳进程定不出所属包时，什么都不打开，不用壳路径顶替。
 */
private fun openProcessLocation(context: Context, process: UserProcessRow) {

    openFilePath(context, resolveUserProcessFile(context, process))
}

/** 只打开进程自己报出来的可执行文件（壳进程二选一时的第一项）。 */
private fun openUserProcessExecutable(context: Context, process: UserProcessRow) {

    openFilePath(context, process.exePath?.trim().orEmpty())
}

/**
 * 壳进程的「打开位置」二选一：打开壳文件本身，还是打开所属应用的 APK。
 * 与详细信息页的 DetailLocationDialog 保持同一交互与置灰规则。
 */
@Composable
private fun UsersLocationDialog(
    packageEnabled: Boolean,
    onDismiss: () -> Unit,
    onOpenFile: () -> Unit,
    onOpenPackage: () -> Unit
) {

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppStrings.s(R.string.details_location_choice_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOpenFile,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(AppStrings.s(R.string.details_location_choice_file))
                }

                OutlinedButton(
                    onClick = onOpenPackage,
                    enabled = packageEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(AppStrings.s(R.string.details_location_choice_package))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(AppStrings.s(R.string.common_cancel))
            }
        }
    )
}

/** 这一行用户页进程应该打开哪个文件；规则与详细信息页的 resolveProcessFile 一致。 */
private fun resolveUserProcessFile(context: Context, process: UserProcessRow): String {

    val exe = process.exePath?.trim().orEmpty()

    if (exe.isEmpty()) return ""

    // 原生 Linux 进程：进程说在哪就在哪
    if (!isAppProcessExecutable(exe)) return exe

    // Android / 转译层进程：壳只是入口，实际落点是所属包的 base.apk
    return resolveUserProcessApk(context, process).orEmpty()
}

/** 壳进程所属应用的 base.apk；没有包名 / 包不可见 / 文件不存在时返回 null。 */
private fun resolveUserProcessApk(context: Context, process: UserProcessRow): String? {

    // 与详细页相同：优先用归好的原始包名，缺失时退回 PACKAGE_NAME 显示值并去掉括号后缀
    val pkg = process.packageName
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: process.packageDisplayName
            ?.substringBefore('（')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        ?: return null

    return try {

        val info = context.packageManager.getApplicationInfo(pkg, 0)

        info.sourceDir?.trim()
            ?.takeIf { path -> path.isNotEmpty() && java.io.File(path).exists() }

    } catch (_: Exception) {
        // 包被卸载 / 不可见：找不到对应 APK
        null
    }
}

/**
 * Android 运行时与 OEM ARM32 转译层的壳程序。
 *
 * 用可执行路径判断，不用进程显示名：显示名可能是应用标签或包名，
 * 拿它判断会把普通应用进程误判成壳进程。
 */
private fun isAppProcessExecutable(path: String): Boolean {

    val name = path.substringAfterLast('/')

    if (name.startsWith("app_process")) return true

    return name == "tango_translator" || name == "zygote_tango"
}

/** 进程有没有报出可执行路径：没有路径时「打开文件所在的位置」整项置灰。 */
private fun hasUserProcessExecutablePath(process: UserProcessRow): Boolean =
    process.exePath?.isNotBlank() == true

/**
 * 把一个确定的文件路径交给系统打开，交互与详细信息页一致：
 * 路径不存在 / 空路径静默返回；APK 用安装包 MIME，其余用二进制流，
 * 经 FileProvider + chooser 交给文件管理器或安装器。
 */
private fun openFilePath(context: Context, path: String) {

    if (path.isBlank()) return

    val file = java.io.File(path)

    if (!file.exists()) return

    val mime = if (path.endsWith(".apk", ignoreCase = true)) {
        "application/vnd.android.package-archive"
    } else {
        "application/octet-stream"
    }

    try {

        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.processfiles",
            file
        )

        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        // chooser 会把子 Intent 的授权转给最终被选中的应用；
        // 再挂一份 ClipData 是为了个别 ROM 上 chooser 只认真实数据 URI 的情况。
        view.clipData = android.content.ClipData.newRawUri("", uri)

        context.startActivity(
            Intent.createChooser(view, AppStrings.s(R.string.details_location_open_with))
        )

    } catch (_: Exception) {
        // 没有应用能接、或 provider 拒绝：静默不打开，不提示
    }
}

private fun guessMimeType(path: String): String {

    val extension = path.substringAfterLast('.', "").lowercase()

    return when (extension) {
        "apk" -> "application/vnd.android.package-archive"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "txt", "log" -> "text/plain"
        "so" -> "application/octet-stream"
        else -> "application/octet-stream"
    }
}

private fun readTotalMemoryBytes(context: Context): Long {

    val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    val info = ActivityManager.MemoryInfo()

    activity?.getMemoryInfo(info)

    return info.totalMem
}

/**
 * 用户页的整份视图存档：可见列 + 列宽 + 三个资源值模式。
 * 存在 files/config/Users.json；没存档 / 存档坏了时 loadUsersView 会写回默认值。
 */
private data class UsersViewSnapshot(
    val visibleColumns: Set<UsersColumn>,
    val columnWidths: Map<UsersColumn, Int>,
    val resourceModes: UsersResourceModes
)

private fun loadUsersView(context: Context): UsersViewSnapshot {

    val defaultWidths = UsersColumn.values().associate { it.name to it.defaultWidthDp }

    val defaultModes = mapOf(
        "memory" to "value",
        "disk" to "value",
        "network" to "value"
    )

    val state = UsersViewStore.load(
        context = context,
        knownColumns = UsersColumn.values().map { it.name }.toSet(),
        defaultVisible = UsersColumn.values()
            .filter { it.defaultVisible }
            .map { it.name }
            .toSet(),
        defaultWidths = defaultWidths,
        defaultResourceModes = defaultModes,
        minWidth = USERS_COLUMN_MIN_WIDTH_DP,
        maxWidth = USERS_COLUMN_MAX_WIDTH_DP
    )

    val visible = state.visibleColumns.mapNotNull { name ->
        runCatching { UsersColumn.valueOf(name) }.getOrNull()
    }.toSet() + UsersColumn.USER

    val widths = UsersColumn.values().associateWith { column ->
        state.columnWidths[column.name] ?: column.defaultWidthDp
    }

    val modes = UsersResourceModes(
        memory = readUsersResourceMode(state.resourceModes["memory"]),
        disk = readUsersResourceMode(state.resourceModes["disk"]),
        network = readUsersResourceMode(state.resourceModes["network"])
    )

    return UsersViewSnapshot(visible, widths, modes)
}

private fun saveUsersView(
    context: Context,
    visibleColumns: Set<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    resourceModes: UsersResourceModes
) {

    UsersViewStore.save(
        context = context,
        visibleColumns = (visibleColumns + UsersColumn.USER).map { it.name }.toSet(),
        columnWidths = UsersColumn.values().associate { column ->
            column.name to (widths[column] ?: column.defaultWidthDp)
        },
        resourceModes = mapOf(
            "memory" to if (resourceModes.memory == UsersResourceMode.PERCENT) "percent" else "value",
            "disk" to if (resourceModes.disk == UsersResourceMode.PERCENT) "percent" else "value",
            "network" to if (resourceModes.network == UsersResourceMode.PERCENT) "percent" else "value"
        )
    )
}

private fun saveVisibleUsersColumns(
    context: Context,
    columns: Set<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    resourceModes: UsersResourceModes
) {
    saveUsersView(context, columns, widths, resourceModes)
}

private fun saveUsersResourceMode(
    context: Context,
    columns: Set<UsersColumn>,
    widths: Map<UsersColumn, Int>,
    resourceModes: UsersResourceModes
) {
    saveUsersView(context, columns, widths, resourceModes)
}

private fun readUsersResourceMode(value: String?): UsersResourceMode {

    return if (value == "percent") UsersResourceMode.PERCENT else UsersResourceMode.VALUE
}

private fun resourcePercentText(value: Long, base: Long): String {

    if (base <= 0L) return AppStrings.s(R.string.users_no_value)

    val percent = (value.toDouble() / base.toDouble() * 100.0).coerceIn(0.0, 100.0)

    return String.format(Locale.US, "%.1f%%", percent)
}

private fun fraction(value: Long, max: Long): Double {

    if (max <= 0L) return 0.0

    return (value.toDouble() / max.toDouble()).coerceIn(0.0, 1.0)
}

private fun formatMemory(bytes: Long): String {

    return when {
        bytes >= 1_073_741_824L -> AppStrings.s(
            R.string.users_memory_gb,
            String.format(Locale.getDefault(), "%.1f", bytes / 1_073_741_824.0)
        )

        else -> AppStrings.s(
            R.string.users_memory_mb,
            String.format(Locale.getDefault(), "%.1f", bytes / 1_048_576.0)
        )
    }
}

private fun formatRatePerSecond(bytesPerSecond: Long): String {

    return AppStrings.s(
        R.string.users_disk_rate,
        String.format(Locale.getDefault(), "%.1f", bytesPerSecond / 1_048_576.0)
    )
}

private fun formatBitsPerSecond(bytesPerSecond: Long): String {

    return AppStrings.s(
        R.string.users_network_rate,
        String.format(Locale.getDefault(), "%.2f", bytesPerSecond * 8.0 / 1_000_000.0)
    )
}

private fun formatBytes(bytes: Long): String {

    return when {
        bytes >= 1_073_741_824L -> String.format(
            Locale.getDefault(),
            "%.2f GB",
            bytes / 1_073_741_824.0
        )

        bytes >= 1_048_576L -> String.format(
            Locale.getDefault(),
            "%.1f MB",
            bytes / 1_048_576.0
        )

        else -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1024.0)
    }
}

