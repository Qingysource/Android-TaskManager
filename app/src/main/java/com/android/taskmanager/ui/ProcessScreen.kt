/**
 * ============================================================
 * 进程页 —— 四类分组进程列表
 * ============================================================
 *
 * 数据：UIService.processOverviewTable()（IPageDataApi）。
 * 上游是专用的 typeCode=7 进程快照（名称 / 状态 / CPU / 内存 / 磁盘 / 网络，
 * 以及命令行 / GPU / 隔离等扩展列），分类、包归属、速率都在 UIService 里结算，
 * 本页只画表、列选择与展开/收起。
 *
 * 四段：
 *   应用       当前处于前台 / 可见状态的包：普通用户应用，以及临时提升上来的
 *              前台系统应用（设置 / 系统 UI 等）；优先由 UsageEvents 的
 *              ACTIVITY_RESUMED / ACTIVITY_STOPPED 还原（支持分屏多前台），
 *              拿不到使用情况访问时退回 oom_score_adj <= 200 兜底，按包聚合
 *   后台进程   有普通用户应用包、但没有前台/可见状态的包，同样按包聚合
 *   Android 进程 系统应用与 Framework 托管进程；能落到具体包的按包聚合，
 *              显示应用名 / 图标，只有拿不到包的框架进程才一进程一行；
 *              其中当前确实在前台的系统应用会临时提升到“应用”段，退到后台后仍回这里
 *   Android 进程  Framework 托管、但不是普通应用包的进程
 *   Linux 进程    非 Android 托管进程与内核线程
 *
 * 表头列顺序对齐 Windows 任务管理器；长按表头弹出列选择（无「选择列」标题），
 * 勾选立即写 files/config/Process.json，下次进页恢复。
 */
@file:OptIn(ExperimentalFoundationApi::class)

package com.android.taskmanager

import android.content.ActivityNotFoundException
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Eco
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.taskmanager.data.AndroidService
import com.android.taskmanager.data.ProcessIconCache
import com.android.taskmanager.data.ProcessKind
import com.android.taskmanager.data.ProcessOverviewGroup
import com.android.taskmanager.data.ProcessOverviewProcess
import com.android.taskmanager.data.ProcessOverviewTable
import com.android.taskmanager.data.processResourcePercent
import com.android.taskmanager.manager.PageDataCache
import com.android.taskmanager.manager.PageDataKey
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.service.ProcessViewStore
import com.android.taskmanager.service.UIService
import com.android.taskmanager.tableHeatColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** 页面实现状态：由页面自己上报，MainActivity 的路由据此决定"渲染页面"还是"显示不支持"。 */
val ProcessPageState: PageState = PageState.IMPLEMENTED

/** 设置为"已暂停"时页面仍用这个空闲间隔读表（只读缓存，不触发采集）。 */
private const val PROCESS_IDLE_POLL_MS = 1200L

/**
 * 进程表的列定义。
 *
 * 顺序与 Windows 任务管理器「选择列」菜单一致；`名称` 是固定列，不出现在列选择里。
 * `defaultVisible` 按参考图里打勾的五项（状态 / CPU / 内存 / 磁盘 / 网络），加上固定的名称。
 *
 * 列宽是 560dp 表宽下的基准：名称 197 + 状态 58 + CPU 63 + 内存 82 + 磁盘 80 + 网络 80 = 560。
 * 列多时表格按宽度总和横向滚动；宽屏多出来的空间按同一权重比例分配。
 */
private enum class ProcessColumn(
    val labelRes: Int,
    val widthDp: Int,
    val defaultVisible: Boolean,
    val sortColumn: ProcessSortColumn? = null
) {
    NAME(R.string.process_col_name, 197, true, ProcessSortColumn.NAME),
    TYPE(R.string.process_col_type, 76, false),
    STATUS(R.string.process_col_status, 58, true, ProcessSortColumn.STATE),
    PUBLISHER(R.string.process_col_publisher, 116, false),
    PID(R.string.process_col_pid, 58, false),
    PROCESS_NAME(R.string.process_col_process_name, 130, false),
    COMMAND_LINE(R.string.process_col_command_line, 260, false),
    CPU(R.string.process_col_cpu, 63, true, ProcessSortColumn.CPU),
    MEMORY(R.string.process_col_memory, 82, true, ProcessSortColumn.MEMORY),
    DISK(R.string.process_col_disk, 80, true, ProcessSortColumn.DISK),
    NETWORK(R.string.process_col_network, 80, true, ProcessSortColumn.NETWORK),
    GPU(R.string.process_col_gpu, 60, false),
    GPU_ENGINE(R.string.process_col_gpu_engine, 90, false),
    POWER_USAGE(R.string.process_col_power_usage, 96, false),
    POWER_USAGE_TREND(R.string.process_col_power_usage_trend, 104, false),
    ISOLATION(R.string.process_col_isolation, 76, false)
}

/**
 * 表格内容最小宽度：手机竖屏放不下默认六列，所以表头和数据行放进同一个横向滚动容器。
 * 宽屏上按视口宽度铺满，不再无意义地留白。
 */
private const val PROCESS_TABLE_MIN_WIDTH_DP = 560

/**
 * 进程页当前选中的一行。
 *
 * 两种语义必须分开：
 * - [isPackage] = true：选中的是应用包行（含只有一个进程的包），结束任务 =
 *   `am force-stop` → `am kill` → 同包进程逐个 `kill`，以 kill 结果定成败；
 * - [isPackage] = false：选中的是某个具体进程（多进程包里的子进程 / Android /
 *   Linux），结束任务 = 只对该 PID 发 kill，绝不替代成整包关闭。
 *
 * 分类标题（应用 / 后台进程 / Android 进程 / Linux 进程）不是可选对象，页面根本不生成它们的选择项。
 */
internal data class ProcessSelection(
    val key: String,
    val title: String,
    val isPackage: Boolean,
    val packageName: String?,
    val userId: Int,
    val pid: Int,
    val startTicks: Long,
    /** 包选择时带上该包当前全部进程；进程选择时只放这一个。 */
    val processes: List<ProcessOverviewProcess> = emptyList()
)

/**
 * 页面与顶部工具栏之间的桥。
 *
 * 工具栏在 MainActivity 的 TopAppBar 里，选中状态却在 ProcessScreen 里产生；
 * 两边都需要读同一个选中项，所以放在页面级单例里。所有读写都在主线程。
 */
internal object ProcessSelectionState {

    var selected by mutableStateOf<ProcessSelection?>(null)

    /** 正在等结束任务回执：防止连点发多条命令。 */
    var busy by mutableStateOf(false)

    /** 非空 = 显示「无法完成该操作。」对话框（与详细信息页同一套口径）。 */
    var failure by mutableStateOf<String?>(null)

    /** 工具栏点一次加一，ProcessScreen 的 LaunchedEffect 据此取走目标。 */
    var endRequestId by mutableStateOf(0L)
        private set

    private var pendingTarget: ProcessSelection? = null

    /**
     * 请求结束任务。默认取工具栏当前选中项；长按菜单会显式传入菜单目标，
     * 避免菜单打开后选中项被刷新改掉，结果结束错对象。
     */
    fun requestEnd(target: ProcessSelection? = selected) {
        if (target == null || busy) return
        selected = target
        pendingTarget = target
        endRequestId += 1
    }

    fun takeEndRequest(): ProcessSelection? {
        val target = pendingTarget
        pendingTarget = null
        return target
    }

    fun clearSelection() {
        selected = null
    }
}

/**
 * 进程页「视图」菜单与页面之间的桥。
 *
 * 菜单在 MainActivity 顶部工具栏里，分组 / 展开状态在 ProcessScreen 里；
 * 通过请求计数让页面消费「全部展开 / 全部折叠」，避免把页面状态搬进工具栏。
 */
internal object ProcessViewMenuState {

    /** 默认按类型分组（应用 / 后台 / Android / Linux 四个分区）。 */
    var groupByType by mutableStateOf(true)

    var expandAllRequestId by mutableStateOf(0L)
        private set

    var collapseAllRequestId by mutableStateOf(0L)
        private set

    fun toggleGroupByType() {
        groupByType = !groupByType
    }

    fun requestExpandAll() {
        expandAllRequestId += 1
    }

    fun requestCollapseAll() {
        collapseAllRequestId += 1
    }
}

/** 应用包长按菜单的目标：带上是展开还是收起，菜单第一项要跟着变。 */
private data class PackageMenuTarget(
    val group: ProcessOverviewGroup,
    val expanded: Boolean
)

/**
 * 进程长按菜单的目标。
 *
 * 多数情况下 endSelection 就是这个进程自己（kill 单 PID）；
 * 但应用包只剩一个进程时，菜单借用这个进程的功能，结束任务仍按包处理
 * （force-stop + am kill + 同包进程 kill），这样与右上角结束按钮、shell 的包关闭流程一致。
 */
private data class ProcessMenuTarget(
    val process: ProcessOverviewProcess,
    val endSelection: ProcessSelection
)

/** 「资源值」子菜单的三个指标。 */
private enum class ProcessResourceKind {
    MEMORY,
    DISK,
    NETWORK
}

/** 每个指标显示原始值还是百分比。 */
private enum class ProcessResourceMode {
    PERCENT,
    VALUE
}

/** 表格当前的排序列。默认名称升序；点其他列首次降序，再点切换升降序。 */
private enum class ProcessSortColumn {
    NAME,
    STATE,
    CPU,
    MEMORY,
    DISK,
    NETWORK
}

private data class ProcessResourceModes(
    val memory: ProcessResourceMode = ProcessResourceMode.VALUE,
    val disk: ProcessResourceMode = ProcessResourceMode.VALUE,
    val network: ProcessResourceMode = ProcessResourceMode.VALUE
) {

    fun modeOf(kind: ProcessResourceKind): ProcessResourceMode = when (kind) {
        ProcessResourceKind.MEMORY -> memory
        ProcessResourceKind.DISK -> disk
        ProcessResourceKind.NETWORK -> network
    }

    fun with(kind: ProcessResourceKind, mode: ProcessResourceMode): ProcessResourceModes =
        when (kind) {
            ProcessResourceKind.MEMORY -> copy(memory = mode)
            ProcessResourceKind.DISK -> copy(disk = mode)
            ProcessResourceKind.NETWORK -> copy(network = mode)
        }
}

/** uid 转 Android 用户 id；低于 10000 的系统 uid 统一按 0 处理。 */
private fun userIdOf(uid: Int?): Int {
    val value = uid ?: 0
    return if (value >= 10000) value / 100000 else 0
}

/** 包组行 -> 页面选择项；没有可用进程时返回 null。 */
private fun selectionOfGroup(group: ProcessOverviewGroup): ProcessSelection? {

    if (
        group.packageName != null &&
        (group.kind == ProcessKind.APPLICATION ||
            group.kind == ProcessKind.BACKGROUND ||
            group.kind == ProcessKind.ANDROID)
    ) {
        return ProcessSelection(
            key = group.key,
            title = group.title,
            isPackage = true,
            packageName = group.packageName,
            userId = userIdOf(group.uid),
            pid = 0,
            startTicks = -1L,
            processes = group.processes
        )
    }

    val first = group.processes.firstOrNull() ?: return null

    return ProcessSelection(
        key = processRowKey(first.pid, first.startTicks),
        title = first.name,
        isPackage = false,
        packageName = first.packageName,
        userId = userIdOf(first.uid),
        pid = first.pid,
        startTicks = first.startTicks
    )
}

/**
 * 组行对应的选择 key。
 *
 * 应用 / 后台 / 能落到包的 Android 包组用 group.key；Android 无包单进程组
 * 和 Linux 单进程组的选择项落在进程上，key 必须和 selectionOfGroup() 返回的
 * proc key 一致，否则组行永远不会显示选中底色。
 */
private fun selectionKeyOfGroup(group: ProcessOverviewGroup): String? {

    if (
        group.packageName != null &&
        (group.kind == ProcessKind.APPLICATION ||
            group.kind == ProcessKind.BACKGROUND ||
            group.kind == ProcessKind.ANDROID)
    ) {
        return group.key
    }

    val first = group.processes.firstOrNull() ?: return null

    return processRowKey(first.pid, first.startTicks)
}

/** 具体进程 -> 页面选择项。 */
private fun selectionOfProcess(process: ProcessOverviewProcess): ProcessSelection =
    ProcessSelection(
        key = processRowKey(process.pid, process.startTicks),
        title = process.name,
        isPackage = false,
        packageName = process.packageName,
        userId = userIdOf(process.uid),
        pid = process.pid,
        startTicks = process.startTicks,
        processes = listOf(process)
    )

/** 行 key：包行直接用 group.key；具体进程用 pid + 启动时刻，PID 被复用也不会选错。 */
private fun processRowKey(pid: Int, startTicks: Long): String = "proc:$pid:$startTicks"

/**
 * 进程页搜索过滤。
 *
 * 口径与其它页一致：空白不滤；多词按「与」；忽略大小写。
 * - 包名 / 应用名命中 -> 整包保留（方便继续展开看子进程）；
 * - 只有子进程命中 -> 只保留命中的子进程，组行仍显示包名，搜索态自动展开。
 */
private fun ProcessOverviewTable.filteredForSearch(query: String): ProcessOverviewTable {

    if (query.isBlank()) return this

    val filteredGroups = groups.mapNotNull { group ->

        val groupMatches = SearchMatcher.matches(
            query,
            group.title,
            group.packageName,
            group.key
        )

        val matchingProcesses = if (groupMatches) {
            group.processes
        } else {
            group.processes.filter { process ->
                SearchMatcher.matches(
                    query,
                    process.name,
                    process.pid.toString(),
                    process.packageName,
                    process.state
                )
            }
        }

        if (matchingProcesses.isEmpty()) return@mapNotNull null

        if (groupMatches) {
            group
        } else {
            val cpuTotal = matchingProcesses.mapNotNull { it.cpuPercent }
                .takeIf { it.isNotEmpty() }?.sum()

            val memoryTotal = matchingProcesses.mapNotNull { it.memoryBytes }
                .takeIf { it.isNotEmpty() }?.sum()

            val diskTotal = matchingProcesses.mapNotNull { it.diskBytesPerSecond }
                .takeIf { it.isNotEmpty() }?.sum()

            group.copy(
                processes = matchingProcesses,
                totalCpuPercent = cpuTotal,
                totalMemoryBytes = memoryTotal,
                totalDiskBytesPerSecond = diskTotal,
                // 网络只有 uid 级累计值，组行保留原值；子进程行本来就是 —
                totalNetworkBytesPerSecond = group.totalNetworkBytesPerSecond,
                // 分母仍是整机 / 整帧总量；搜索只缩小分子，不能沿用过滤前的百分比
                totalMemoryPercent = processResourcePercent(memoryTotal, systemUsedMemoryBytes),
                totalDiskPercent = processResourcePercent(diskTotal, totalDiskBytesPerSecond),
                totalNetworkPercent = group.totalNetworkPercent
            )
        }
    }

    return copy(groups = filteredGroups)
}

/** 数值列取组行汇总值；CPU 是 Float，统一转 Double 比较。 */
private fun processGroupSortValue(
    group: ProcessOverviewGroup,
    column: ProcessSortColumn
): Double? = when (column) {
    ProcessSortColumn.CPU -> group.totalCpuPercent?.toDouble()
    ProcessSortColumn.MEMORY -> group.totalMemoryBytes?.toDouble()
    ProcessSortColumn.DISK -> group.totalDiskBytesPerSecond?.toDouble()
    ProcessSortColumn.NETWORK -> group.totalNetworkBytesPerSecond?.toDouble()
    ProcessSortColumn.NAME, ProcessSortColumn.STATE -> null
}

/**
 * 组行排序：名称/状态是文字，其余列是数值。
 * 数值空值恒排最后；同值按名称、再按 group.key 兜底，保证刷新不换位。
 *
 * 有包归属的组永远排在没有包归属的孤立进程前面，这是分组语义，不是字母序：
 * 包组之间、孤立进程之间再按当前列各自排序。因此按名称时是
 * “包 A、包 B、包 C、进程 A、进程 B”，不会因为字母序把孤立的 `A` 插到包组中间。
 */
private fun processGroupComparator(
    column: ProcessSortColumn,
    ascending: Boolean
): Comparator<ProcessOverviewGroup> {

    // false（有包）< true（无包）：包组天然在前，且不随升降序翻转。
    val packageFirst = compareBy<ProcessOverviewGroup> {
        it.packageName.isNullOrBlank()
    }

    val byName = compareBy<ProcessOverviewGroup> {
        it.title.lowercase(Locale.US)
    }.thenBy { it.key }

    if (column == ProcessSortColumn.NAME) {
        val nameOrder = if (ascending) byName else byName.reversed()
        return packageFirst.then(nameOrder)
    }

    if (column == ProcessSortColumn.STATE) {
        val byState = compareBy<ProcessOverviewGroup> {
            it.processes.firstOrNull()?.state.orEmpty().lowercase(Locale.US)
        }.then(byName)
        val stateOrder = if (ascending) byState else byState.reversed()
        return packageFirst.then(stateOrder)
    }

    val value: (ProcessOverviewGroup) -> Double? = { processGroupSortValue(it, column) }
    val nullsLast = compareBy<ProcessOverviewGroup> { value(it) == null }
    val numeric = if (ascending) {
        compareBy(value)
    } else {
        compareByDescending(value)
    }

    return packageFirst.then(nullsLast).then(numeric).then(byName)
}

/** 数值列取进程自己的值；网络在子进程行没有数据，全部走名称兜底。 */
private fun processSortValue(
    process: ProcessOverviewProcess,
    column: ProcessSortColumn
): Double? = when (column) {
    ProcessSortColumn.CPU -> process.cpuPercent?.toDouble()
    ProcessSortColumn.MEMORY -> process.memoryBytes?.toDouble()
    ProcessSortColumn.DISK -> process.diskBytesPerSecond?.toDouble()
    ProcessSortColumn.NETWORK -> null
    ProcessSortColumn.NAME, ProcessSortColumn.STATE -> null
}

/** 包内子进程排序，规则与组行一致，同值按名称和 PID 兜底。 */
private fun sortProcessesOfGroup(
    processes: List<ProcessOverviewProcess>,
    column: ProcessSortColumn,
    ascending: Boolean
): List<ProcessOverviewProcess> {

    val byName = compareBy<ProcessOverviewProcess> {
        it.name.lowercase(Locale.US)
    }.thenBy { it.pid }

    if (column == ProcessSortColumn.NAME) {
        return if (ascending) processes.sortedWith(byName) else processes.sortedWith(byName.reversed())
    }

    if (column == ProcessSortColumn.STATE) {
        val byState = compareBy<ProcessOverviewProcess> {
            it.state.orEmpty().lowercase(Locale.US)
        }.then(byName)
        return if (ascending) processes.sortedWith(byState) else processes.sortedWith(byState.reversed())
    }

    val value: (ProcessOverviewProcess) -> Double? = { processSortValue(it, column) }
    val nullsLast = compareBy<ProcessOverviewProcess> { value(it) == null }
    val numeric = if (ascending) {
        compareBy(value)
    } else {
        compareByDescending(value)
    }

    return processes.sortedWith(nullsLast.then(numeric).then(byName))
}

@Composable
fun ProcessScreen(
    hostedInOverlay: Boolean = false,
    minimizeWhenInUse: Boolean = SettingsDefaults.minimizeWhenInUse,
    onOpenDetails: (Int, Long, String?) -> Unit = { _, _, _ -> },
    onOpenKernelDumpSettings: () -> Unit = {}
) {

    val context = LocalContext.current

    val appHistoryManager = remember(context) { PageManagers.appHistory(context) }

    /**
     * 进程页专用的“切换到”：
     *
     * - 应用历史页仍直接调 [AppHistoryManager.openApp]，不受本设置影响；
     * - 这里先拉起目标应用，成功后再隐藏本应用窗口；
     * - 普通界面把当前任务移到后台，悬浮窗 / 无障碍置顶窗则收起顶层窗口。
     *
     * 先启动再收窗：如果先收窗，UIService 可能已经不在“可见”状态，
     * Android 的后台启动限制会让目标应用拉不起来。
     */
    fun switchToPackage(packageName: String?) {

        if (packageName == null) return

        val launched = appHistoryManager.openApp(packageName)

        if (!launched || !minimizeWhenInUse) return

        if (hostedInOverlay) {
            UIService.instanceOrNull()?.hideOverlay()
            return
        }

        // 切到本应用自己时，目标仍是同一个任务，moveTaskToBack 会把刚拉起的界面
        // 一起藏掉；这种边界不做“最小化”。
        if (packageName == context.packageName) return

        val activity = context.findHostActivity()

        if (activity != null) {
            activity.moveTaskToBack(true)

            // 普通界面也要顺手收掉可能同时存在的悬浮窗 / 无障碍置顶窗，
            // 否则目标应用虽然起来了，窗口还会盖在它上面。
            UIService.instanceOrNull()?.hideOverlay()
        } else {
            // 宿主不是 Activity 但仍未标 hostedInOverlay（例如某些窗口宿主），
            // 按顶层窗口处理，保证悬浮窗不会继续盖在目标应用上。
            UIService.instanceOrNull()?.hideOverlay()
        }
    }

    val scope = rememberCoroutineScope()

    var table by remember {
        mutableStateOf(
            PageDataCache.get<ProcessOverviewTable>(PageDataKey.PROCESS)
                ?: ProcessOverviewTable()
        )
    }

    // 哪些包 / 进程组被展开。按 group.key 存，刷新换了一帧也保留用户的选择。
    val expandedKeys = remember { mutableStateMapOf<String, Boolean>() }

    // 长按菜单的目标。包行和具体进程分开存，菜单里的动作只对打开菜单的那一行生效。
    var packageMenuTarget by remember { mutableStateOf<PackageMenuTarget?>(null) }

    var processMenuTarget by remember { mutableStateOf<ProcessMenuTarget?>(null) }

    // kthreadd 的子菜单：完整内核转储 / 内核栈转储 / 去设置页。
    var kernelMenuTarget by remember { mutableStateOf<ProcessMenuTarget?>(null) }

    // 壳进程（app_process / 转译层）的“打开位置”二选一：壳文件本身，还是应用 APK。
    var locationTarget by remember { mutableStateOf<ProcessMenuTarget?>(null) }

    // 进程页视图存档：可见列 + 内存 / 磁盘 / 网络的显示方式（files/config/Process.json）。
    val initialProcessView = remember(context) { loadProcessView(context) }

    var visibleColumns by remember { mutableStateOf(initialProcessView.visibleColumns) }

    // 资源值显示方式：内存 / 磁盘 / 网络各自在「值」和「百分比」之间切换。
    var resourceModes by remember { mutableStateOf(initialProcessView.resourceModes) }

    // 长按表头打开的列选择。勾选立即生效并写盘，不是点「确定」才保存。
    var columnMenuVisible by remember { mutableStateOf(false) }

    // 排序列。默认按名称升序：后端每帧都按 CPU 重排，UI 必须自己再排一次，
    // 否则行会随 1.2s 刷新跳动。
    var sortColumn by remember { mutableStateOf(ProcessSortColumn.NAME) }
    var sortAscending by remember { mutableStateOf(true) }

    // 默认按名称升序时表头不显示箭头；只有用户显式点过表头才显示。
    // 状态不持久化，重启回到默认名称排序，箭头也回到不显示。
    var sortArrowVisible by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val horizontalState = rememberScrollState()

    // 改排序后回到第一行；数据刷新不重置，避免看着列表时被拉回顶部。
    LaunchedEffect(sortColumn, sortAscending) { listState.scrollToItem(0) }

    // 切换「按类型分组」会改变分区标题，回到顶部避免停在旧索引。
    LaunchedEffect(ProcessViewMenuState.groupByType) { listState.scrollToItem(0) }

    var resourceMenuVisible by remember { mutableStateOf(false) }

    var resourceModeKind by remember { mutableStateOf<ProcessResourceKind?>(null) }

    var propertiesTarget by remember { mutableStateOf<ProcessOverviewProcess?>(null) }

    var dumpResult by remember { mutableStateOf<ProcessDumpResult?>(null) }

    // 搜索框的词由 MainActivity 写进 UIService，这里按稳定 key 读
    val searchQuery = UIService.instanceOrNull()
        ?.pageSearchQuery(PageSearchKeys.PROCESSES)
        .orEmpty()

    // 页面只画过滤后的表；缓存里始终保留整帧，清空搜索能立刻恢复
    val visibleTable = remember(table, searchQuery) {
        table.filteredForSearch(searchQuery)
    }

    // 排序只在 UI 层做：以稳定名称/数值为键，数值相同再用名称和 key 兜底，
    // 保证每帧刷新后顺序不变。包内子进程也按同一列重排。
    val sortedTable = remember(visibleTable, sortColumn, sortAscending) {
        visibleTable.copy(
            groups = visibleTable.groups
                .map { group ->
                    group.copy(
                        processes = sortProcessesOfGroup(
                            processes = group.processes,
                            column = sortColumn,
                            ascending = sortAscending
                        )
                    )
                }
                .sortedWith(processGroupComparator(sortColumn, sortAscending))
        )
    }

    // 列的枚举顺序就是表头顺序；可见集合只负责过滤，不决定顺序。
    val columns = remember(visibleColumns) {
        ProcessColumn.values().filter { it in visibleColumns }
    }

    // 页面第一次组合时先对齐当前请求编号，避免重新进页时把旧请求再执行一遍。
    var handledExpandAllId by remember {
        mutableStateOf(ProcessViewMenuState.expandAllRequestId)
    }
    var handledCollapseAllId by remember {
        mutableStateOf(ProcessViewMenuState.collapseAllRequestId)
    }

    LaunchedEffect(ProcessViewMenuState.expandAllRequestId) {

        val requestId = ProcessViewMenuState.expandAllRequestId

        if (requestId != handledExpandAllId) {
            handledExpandAllId = requestId
            expandedKeys.clear()
            sortedTable.groups
                .filter { it.isExpandable }
                .forEach { expandedKeys[it.key] = true }
        }
    }

    LaunchedEffect(ProcessViewMenuState.collapseAllRequestId) {

        val requestId = ProcessViewMenuState.collapseAllRequestId

        if (requestId != handledCollapseAllId) {
            handledCollapseAllId = requestId
            expandedKeys.clear()
        }
    }

    // 表头汇总：CPU 取所有组之和；内存用整机使用率（性能页同一帧的已用 / 总量）；
    // 磁盘 / 网络直接用后端算好的全表分母，和行内百分比同一口径。
    val headerCpuPercent = table.groups
        .mapNotNull { it.totalCpuPercent }
        .takeIf { it.isNotEmpty() }
        ?.sum()

    val headerMemoryPercent = table.systemMemoryPercent

    LaunchedEffect(Unit) {

        // 进入页面至少连采两帧：第一帧只有累计值，第二帧才有磁盘 / 网络速率。
        // 暂停刷新时也允许这两帧预热，之后不再主动采。
        var warmupRemaining = 2

        while (true) {

            val api = UIService.instanceOrNull()

            if (api != null && api.isUiRefreshAllowed()) {

                val periodicRefresh = table.refreshIntervalMs > 0L

                if (warmupRemaining > 0 || periodicRefresh) {

                    val accepted = api.refreshProcessOverviewNow()

                    if (accepted && warmupRemaining > 0) {
                        warmupRemaining -= 1
                    }
                }

                val next = api.processOverviewTable()

                // 失败时保留旧表，不要把用户正在看的列表清空
                if (next.groups.isNotEmpty() || table.groups.isEmpty()) {
                    table = next
                    PageDataCache.put(PageDataKey.PROCESS, next)
                }
            }

            val interval = if (table.refreshIntervalMs > 0L) {
                table.refreshIntervalMs
            } else {
                PROCESS_IDLE_POLL_MS
            }

            delay(interval)
        }
    }

    // 用户点一次顶部「结束任务」：取走目标、执行对应语义。
    // 包行（含单进程包）-> force-stop + am kill + 同包进程逐个 kill；
    // 具体进程 -> 只 kill 这一个 PID，多进程包不扩大到整包。
    LaunchedEffect(ProcessSelectionState.endRequestId) {

        val target = ProcessSelectionState.takeEndRequest() ?: return@LaunchedEffect

        ProcessSelectionState.busy = true

        try {

            val result = withContext(Dispatchers.IO) {

            val service = UIService.instanceOrNull()

            if (target.isPackage) {

                val packageName = target.packageName

                if (service == null || packageName.isNullOrBlank()) {
                    ProcessActionResult(false, AppStrings.s(R.string.svc_access_denied))
                } else {
                    // 包行（含单进程包）：force-stop -> am kill -> 同包进程逐个 kill。
                    // 进程列表由页面传下去，服务层不再猜一帧可能已经过期的快照。
                    service.closePackageProcesses(
                        packageName = packageName,
                        userId = target.userId,
                        processes = target.processes.map {
                            ProcessKillTarget(pid = it.pid, startTicks = it.startTicks)
                        }
                    )
                }

            } else {

                if (service == null) {
                    ProcessActionResult(false, AppStrings.s(R.string.svc_linux_not_ready))
                } else {
                    // 多进程包里的子进程 / Android 无包进程 / Linux 进程：只杀选中 PID。
                    // 多进程包不能为了「更彻底」去 force-stop，否则会误关同包其他进程。
                    // 已经不存在（ESRCH / PROCESS_EXITED）说明目标提前退出或已被 am kill
                    // 收走，按成功处理，不再弹「进程已不存在」。
                    service.killDetailProcess(
                        pid = target.pid,
                        startTicks = target.startTicks,
                        treatExitedAsSuccess = true
                    )
                }
            }
            }

            if (result.ok) {

                if (ProcessSelectionState.selected?.key == target.key) {
                    ProcessSelectionState.clearSelection()
                }

                // 信号 / force-stop 生效要一点时间：隔 1 秒再补一帧，别立刻把刚死的行读回来
                delay(1000L)
                UIService.instanceOrNull()?.refreshProcessOverviewNow()

            } else {

                val reason = result.reason.ifBlank {
                    AppStrings.s(R.string.svc_access_denied)
                }

                // 包级关闭失败时补一句系统进程保护说明：force-stop / am kill 被 ROM
                // 拒绝或同包进程仍受保护时，只显示「拒绝访问」用户不知道下一步该看什么。
                ProcessSelectionState.failure = if (target.isPackage) {
                    reason + "\n\n" + AppStrings.s(R.string.process_force_stop_system_hint)
                } else {
                    reason
                }
            }

        } finally {
            // 页面中途切走会取消协程，但 busy 必须复位，否则工具栏永远点不动
            ProcessSelectionState.busy = false
        }
    }

    // 选中项跟着可见行走：进程退出、包被停止，或搜索把行滤掉后都自动取消选中，
    // 避免工具栏对着看不见的行操作。
    LaunchedEffect(visibleTable) {

        val current = ProcessSelectionState.selected ?: return@LaunchedEffect

        val exists = visibleTable.groups.any { group ->
            if (current.isPackage) {
                group.key == current.key
            } else {
                group.processes.any {
                    processRowKey(it.pid, it.startTicks) == current.key
                }
            }
        }

        if (!exists) ProcessSelectionState.clearSelection()
    }

    // 读一次选中 key，选中变化时整页重组（行底色 + 工具栏可用态都靠它）
    val selectedKey = ProcessSelectionState.selected?.key

    val onSelectGroup: (ProcessOverviewGroup) -> Unit = { group ->
        selectionOfGroup(group)?.let { ProcessSelectionState.selected = it }
    }

    val onSelectProcess: (ProcessOverviewProcess) -> Unit = { process ->
        // 包内子进程：只杀这个 PID；即使它属于应用包，也绝不替代成 force-stop
        ProcessSelectionState.selected = selectionOfProcess(process)
    }

    // 长按组行：先像单击一样选中，再决定打开哪套菜单。
    // - 多进程的包（含 Android 里能落到包的系统应用）：右侧包菜单
    //   （展开/折叠 + 切换到 + 结束任务）；
    // - 只有一个进程的包：借这个进程的左侧进程菜单，但结束任务仍按包关闭；
    // - Android 无包 / Linux 单进程组：左侧进程菜单，结束任务 kill 这个 PID。
    val onLongPressGroup: (ProcessOverviewGroup, Boolean) -> Unit = { group, expanded ->

        val selection = selectionOfGroup(group)

        if (selection != null) {

            ProcessSelectionState.selected = selection

            val onlyProcess = group.processes.singleOrNull()

            if (selection.isPackage && onlyProcess == null) {
                packageMenuTarget = PackageMenuTarget(group, expanded)
            } else if (onlyProcess != null) {
                processMenuTarget = ProcessMenuTarget(onlyProcess, selection)
            }
        }
    }

    val onLongPressProcess: (ProcessOverviewProcess) -> Unit = { process ->
        // 长按子进程只选中该 PID，菜单里的「结束任务」仍然只 kill 这一条进程
        val selection = selectionOfProcess(process)
        ProcessSelectionState.selected = selection
        processMenuTarget = ProcessMenuTarget(process, selection)
    }

    Box(modifier = Modifier.fillMaxSize()) {

        PageShell(
            // 表格自己占满内容区：不要默认 24dp 边距，否则表头离开左上角
            scrollable = false,
            horizontalPadding = 0.dp,
            topPadding = 0.dp,
            bottomPadding = 0.dp
        ) {

        // 表头和数据行放进同一个横向滚动容器：列多时整张表一起左右滑，
        // 列宽不会错位，也不会把最右侧的网络列裁掉。
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
        ) {

            val tableWidth = maxOf(
                maxWidth,
                PROCESS_TABLE_MIN_WIDTH_DP.dp,
                columns.sumOf { it.widthDp }.dp
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(horizontalState)
            ) {

                Column(
                    modifier = Modifier
                        .width(tableWidth)
                        .fillMaxHeight()
                ) {

                    ProcessTableHeader(
                        columns = columns,
                        cpuPercent = headerCpuPercent,
                        memoryPercent = headerMemoryPercent,
                        diskRate = table.totalDiskBytesPerSecond,
                        networkRate = table.totalNetworkBytesPerSecond,
                        sortColumn = sortColumn,
                        sortAscending = sortAscending,
                        showSortArrow = sortArrowVisible,
                        onColumnMenu = { columnMenuVisible = true },
                        onSort = { column ->
                            sortArrowVisible = true
                            if (sortColumn == column) {
                                sortAscending = !sortAscending
                            } else {
                                sortColumn = column
                                // 名称 / 状态首次点击按升序；CPU / 内存这类大值优先按降序
                                sortAscending = column == ProcessSortColumn.NAME ||
                                    column == ProcessSortColumn.STATE
                            }
                        }
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    if (sortedTable.groups.isEmpty()) {

                        // 空状态不能画在固定宽度的表格列里：整张表比屏幕宽时，
                        // 它会跑到横向滚动的中间，看着不像“页面中心”。这里只占位，
                        // 真正的 0 / 无筛选结果画在滚动容器外层。
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        )

                    } else {

                        val searchActive = searchQuery.isNotBlank()

                        val groupByType = ProcessViewMenuState.groupByType

                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            state = listState
                        ) {

                            if (groupByType) {

                                ProcessSection(
                                    title = AppStrings.s(R.string.process_section_apps),
                                    groups = sortedTable.groupsOf(ProcessKind.APPLICATION),
                                    columns = columns,
                                    expandedKeys = expandedKeys,
                                    searchActive = searchActive,
                                    resourceModes = resourceModes,
                                    selectedKey = selectedKey,
                                    onSelectGroup = onSelectGroup,
                                    onSelectProcess = onSelectProcess,
                                    onLongPressGroup = onLongPressGroup,
                                    onLongPressProcess = onLongPressProcess
                                )

                                ProcessSection(
                                    title = AppStrings.s(R.string.process_section_background),
                                    groups = sortedTable.groupsOf(ProcessKind.BACKGROUND),
                                    columns = columns,
                                    expandedKeys = expandedKeys,
                                    searchActive = searchActive,
                                    resourceModes = resourceModes,
                                    selectedKey = selectedKey,
                                    onSelectGroup = onSelectGroup,
                                    onSelectProcess = onSelectProcess,
                                    onLongPressGroup = onLongPressGroup,
                                    onLongPressProcess = onLongPressProcess
                                )

                                ProcessSection(
                                    title = AppStrings.s(R.string.process_section_android),
                                    groups = sortedTable.groupsOf(ProcessKind.ANDROID),
                                    columns = columns,
                                    expandedKeys = expandedKeys,
                                    searchActive = searchActive,
                                    resourceModes = resourceModes,
                                    selectedKey = selectedKey,
                                    onSelectGroup = onSelectGroup,
                                    onSelectProcess = onSelectProcess,
                                    onLongPressGroup = onLongPressGroup,
                                    onLongPressProcess = onLongPressProcess
                                )

                                ProcessSection(
                                    title = AppStrings.s(R.string.process_section_linux),
                                    groups = sortedTable.groupsOf(ProcessKind.LINUX),
                                    columns = columns,
                                    expandedKeys = expandedKeys,
                                    searchActive = searchActive,
                                    resourceModes = resourceModes,
                                    selectedKey = selectedKey,
                                    onSelectGroup = onSelectGroup,
                                    onSelectProcess = onSelectProcess,
                                    onLongPressGroup = onLongPressGroup,
                                    onLongPressProcess = onLongPressProcess
                                )
                            } else {

                                ProcessFlatList(
                                    groups = sortedTable.groups,
                                    columns = columns,
                                    expandedKeys = expandedKeys,
                                    searchActive = searchActive,
                                    resourceModes = resourceModes,
                                    selectedKey = selectedKey,
                                    onSelectGroup = onSelectGroup,
                                    onSelectProcess = onSelectProcess,
                                    onLongPressGroup = onLongPressGroup,
                                    onLongPressProcess = onLongPressProcess
                                )
                            }
                        }
                    }
                }
            }

            // 空状态画在横向滚动容器外层：按可视区居中，而不是按整张表的宽度居中。
            if (sortedTable.groups.isEmpty()) {
                if (table.groups.isEmpty()) {
                    Box(Modifier.fillMaxSize())
                } else {
                    SearchNoResultsState(
                        hint = AppStrings.s(R.string.search_hint_process),
                        onReset = { resetPageSearch(PageSearchKeys.PROCESSES) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
        }

        // 结束任务失败：与详细信息页同一套「无法完成该操作。」+ 红底叹号 + 原因。
        ProcessSelectionState.failure?.let { reason ->
            DetailActionDialog(
                hostedInOverlay = hostedInOverlay,
                // 结果通知：只有点「确定」才关，点空白 / 返回键不消失
                onDismissRequest = { },
                title = AppStrings.s(R.string.details_operation_failed),
                body = {
                    OperationFailureBody(reason)
                },
                confirmText = AppStrings.s(R.string.common_ok),
                onConfirm = { ProcessSelectionState.failure = null },
                dismissText = null,
                onDismiss = {}
            )
        }

        // 应用包长按：展开/折叠 + 切换到 + 结束任务。
        packageMenuTarget?.let { target ->

            val group = target.group

            ProcessPackageMenuDialog(
                expanded = target.expanded,
                expandable = group.isExpandable,
                canEndTask = !ProcessSelectionState.busy,
                onDismiss = { packageMenuTarget = null },
                onToggleExpanded = {
                    packageMenuTarget = null
                    expandedKeys[group.key] = !target.expanded
                },
                onSwitchTo = {
                    packageMenuTarget = null
                    switchToPackage(group.packageName)
                },
                onEndTask = {
                    packageMenuTarget = null
                    selectionOfGroup(group)?.let { ProcessSelectionState.requestEnd(it) }
                }
            )
        }

        // 具体进程长按：左侧那套菜单，去掉「展开(P)」，其余条目保留。
        // 包只剩一个进程时也从这里打开；结束任务使用 target.endSelection，
        // 因而单进程包仍按包关闭（force-stop + am kill + kill），而不是只杀单 PID。
        processMenuTarget?.let { target ->

            val process = target.process
            val switchPackage = resolveProcessPackage(context, process)
            val executablePath = resolveProcessExecutable(process)
            val packagePath = resolveProcessApk(context, process)

            // 与用户页 / 详细信息页一致：菜单只保留一个「打开文件位置」入口，
            // 点进去以后再问要开 Linux 进程自己的文件，还是所属应用的 APK。
            // 不再按进程类型直接替用户选：壳进程和原生进程都先弹二选一。
            val locationEnabled = executablePath.isNotBlank() || packagePath != null

            ProcessActionMenuDialog(
                switchEnabled = switchPackage != null,
                endEnabled = !ProcessSelectionState.busy,
                locationEnabled = locationEnabled,
                // 内核线程的名称列带方括号（[kthreadd]），判据里剥掉再比
                kernelDump = process.pid == 2 && isKernelThreadName(process.name),
                onDismiss = { processMenuTarget = null },
                onSwitchTo = {
                    processMenuTarget = null
                    switchToPackage(switchPackage)
                },
                onEndTask = {
                    processMenuTarget = null
                    ProcessSelectionState.requestEnd(target.endSelection)
                },
                onResourceValues = {
                    processMenuTarget = null
                    resourceMenuVisible = true
                },
                onFeedback = {
                    processMenuTarget = null
                    openExternalUrl(context, SETTINGS_FEEDBACK_URL)
                },
                onDump = {
                    processMenuTarget = null
                    scope.launch {

                        val result = withContext(Dispatchers.IO) {
                            UIService.instanceOrNull()
                                ?.dumpDetailProcessMemory(process.pid, process.startTicks, process.name)
                        }

                        if (result == null) {
                            ProcessSelectionState.failure =
                                AppStrings.s(R.string.details_service_not_ready)
                        } else if (!result.ok) {
                            ProcessSelectionState.failure = result.reason.ifBlank {
                                AppStrings.s(R.string.details_operation_failed)
                            }
                        } else {
                            dumpResult = result
                        }
                    }
                },
                onKernelDump = {
                    processMenuTarget = null
                    kernelMenuTarget = target
                },
                onGotoDetails = {
                    processMenuTarget = null
                    val name = process.name.trim()
                        .takeIf { it.isNotEmpty() && it != AppStrings.s(R.string.process_value_unknown) }
                    onOpenDetails(process.pid, process.startTicks, name)
                },
                onOpenLocation = {
                    processMenuTarget = null
                    // 永远先记录目标，由下面的二选一弹窗决定开哪个路径。
                    locationTarget = target
                },
                onSearch = {
                    processMenuTarget = null
                    openWebSearch(context, switchPackage ?: process.name)
                },
                onProperties = {
                    processMenuTarget = null
                    propertiesTarget = process
                }
            )
        }

        // kthreadd 的「创建实时内核内存转储文件」子菜单：
        // 完整 / 内核栈 / 更改设置。只对 kthreadd 打开，其他进程仍是原来的单进程转储。
        kernelMenuTarget?.let { target ->

            ProcessKernelDumpMenuDialog(
                onDismiss = { kernelMenuTarget = null },
                onDump = { mode ->
                    kernelMenuTarget = null
                    scope.launch {

                        val result = withContext(Dispatchers.IO) {
                            UIService.instanceOrNull()?.dumpKernelMemory(mode)
                        }

                        if (result == null) {
                            ProcessSelectionState.failure =
                                AppStrings.s(R.string.details_service_not_ready)
                        } else if (!result.ok) {
                            ProcessSelectionState.failure = result.reason.ifBlank {
                                AppStrings.s(R.string.details_operation_failed)
                            }
                        } else {
                            dumpResult = result
                        }
                    }
                },
                onChangeSettings = {
                    kernelMenuTarget = null
                    onOpenKernelDumpSettings()
                }
            )
        }

        // 壳进程“打开位置”二选一：壳文件本身 / 所属应用的 APK。
        // 与详细信息页 / 用户页相同：第二项定不出 APK 时置灰但仍摆出来，
        // 第一项定不出 exe 时同样置灰；不偷偷拿另一个路径顶替。
        locationTarget?.let { target ->

            val executablePath = resolveProcessExecutable(target.process)
            val packagePath = resolveProcessApk(context, target.process)

            ProcessLocationDialog(
                fileEnabled = executablePath.isNotBlank(),
                packageEnabled = packagePath != null,
                onDismiss = { locationTarget = null },
                onOpenFile = {
                    locationTarget = null
                    openFilePath(context, executablePath)
                },
                onOpenPackage = {
                    locationTarget = null
                    packagePath?.let { openFilePath(context, it) }
                }
            )
        }

        // 长按表头：列选择。没有标题；点选一项立即生效、写盘并收起。和用户页 / 应用历史页一致。
        if (columnMenuVisible) {

            ProcessColumnMenuDialog(
                visibleColumns = visibleColumns,
                onDismiss = { columnMenuVisible = false },
                onToggle = { column ->

                    val next = if (column in visibleColumns) {
                        visibleColumns - column
                    } else {
                        visibleColumns + column
                    } + ProcessColumn.NAME

                    visibleColumns = next
                    saveProcessView(context, next, resourceModes)
                    columnMenuVisible = false
                },
                onResourceValues = {
                    columnMenuVisible = false
                    resourceMenuVisible = true
                }
            )
        }

        // 「资源值」第一层：内存 / 磁盘 / 网络。
        if (resourceMenuVisible) {

            ProcessResourceMenuDialog(
                onDismiss = { resourceMenuVisible = false },
                onPick = { kind ->
                    resourceMenuVisible = false
                    resourceModeKind = kind
                }
            )
        }

        // 「资源值」第二层：百分比 / 值，点哪一项立即生效并关闭。
        resourceModeKind?.let { kind ->

            ProcessResourceModeDialog(
                kind = kind,
                current = resourceModes.modeOf(kind),
                onDismiss = { resourceModeKind = null },
                onSelect = { mode ->
                    resourceModes = resourceModes.with(kind, mode)
                    saveProcessView(context, visibleColumns, resourceModes)
                    resourceModeKind = null
                }
            )
        }

        // 属性：只列进程页确实有的字段，没有的写「—」。
        propertiesTarget?.let { process ->

            ProcessPropertiesDialog(
                process = process,
                onDismiss = { propertiesTarget = null }
            )
        }

        // 内存转储成功：与详细信息页共用同一个提示（标题 / 正文 / 两个按钮都一致）。
        dumpResult?.let { result ->

            DumpSuccessDialog(
                hostedInOverlay = hostedInOverlay,
                kernelMode = result.kernelMode,
                path = result.path,
                onDismiss = { dumpResult = null }
            )
        }
        }
    }

/**
 * 一段分类：一个标题行 + 该段全部组。
 *
 * 没有进程的分类也画标题（数量写 0），四段的位置固定，用户不会因为某段为空而找不到它。
 */
private fun androidx.compose.foundation.lazy.LazyListScope.ProcessSection(
    title: String,
    groups: List<ProcessOverviewGroup>,
    columns: List<ProcessColumn>,
    expandedKeys: MutableMap<String, Boolean>,
    searchActive: Boolean,
    resourceModes: ProcessResourceModes,
    selectedKey: String?,
    onSelectGroup: (ProcessOverviewGroup) -> Unit,
    onSelectProcess: (ProcessOverviewProcess) -> Unit,
    onLongPressGroup: (ProcessOverviewGroup, Boolean) -> Unit,
    onLongPressProcess: (ProcessOverviewProcess) -> Unit
) {

    item(key = "section:$title") {
        ProcessSectionHeader(title = title, count = groups.size)
    }

    ProcessGroupItems(
        groups = groups,
        columns = columns,
        expandedKeys = expandedKeys,
        searchActive = searchActive,
        resourceModes = resourceModes,
        selectedKey = selectedKey,
        onSelectGroup = onSelectGroup,
        onSelectProcess = onSelectProcess,
        onLongPressGroup = onLongPressGroup,
        onLongPressProcess = onLongPressProcess
    )
}

/** 不按类型分组时：没有分区标题，直接按当前排序铺全部组。 */
private fun androidx.compose.foundation.lazy.LazyListScope.ProcessFlatList(
    groups: List<ProcessOverviewGroup>,
    columns: List<ProcessColumn>,
    expandedKeys: MutableMap<String, Boolean>,
    searchActive: Boolean,
    resourceModes: ProcessResourceModes,
    selectedKey: String?,
    onSelectGroup: (ProcessOverviewGroup) -> Unit,
    onSelectProcess: (ProcessOverviewProcess) -> Unit,
    onLongPressGroup: (ProcessOverviewGroup, Boolean) -> Unit,
    onLongPressProcess: (ProcessOverviewProcess) -> Unit
) {

    ProcessGroupItems(
        groups = groups,
        columns = columns,
        expandedKeys = expandedKeys,
        searchActive = searchActive,
        resourceModes = resourceModes,
        selectedKey = selectedKey,
        onSelectGroup = onSelectGroup,
        onSelectProcess = onSelectProcess,
        onLongPressGroup = onLongPressGroup,
        onLongPressProcess = onLongPressProcess
    )
}

/** 组行 + 展开后的子进程；分区标题由调用方决定是否画。 */
private fun androidx.compose.foundation.lazy.LazyListScope.ProcessGroupItems(
    groups: List<ProcessOverviewGroup>,
    columns: List<ProcessColumn>,
    expandedKeys: MutableMap<String, Boolean>,
    searchActive: Boolean,
    resourceModes: ProcessResourceModes,
    selectedKey: String?,
    onSelectGroup: (ProcessOverviewGroup) -> Unit,
    onSelectProcess: (ProcessOverviewProcess) -> Unit,
    onLongPressGroup: (ProcessOverviewGroup, Boolean) -> Unit,
    onLongPressProcess: (ProcessOverviewProcess) -> Unit
) {

    items(
        items = groups,
        key = { it.key }
    ) { group ->

        // 搜索只剩一个子进程时，组行本身不可能"展开"（isExpandable=false），
        // 直接把命中的子进程画在组行下面，否则用户只看到包名、看不到搜到的那一行。
        val forceChild = searchActive && group.packageName != null && group.processes.size == 1

        val expanded = forceChild || expandedKeys[group.key] == true
        val groupSelectionKey = selectionKeyOfGroup(group)

        ProcessGroupRow(
            group = group,
            columns = columns,
            expanded = expanded,
            selected = groupSelectionKey != null && selectedKey == groupSelectionKey,
            resourceModes = resourceModes,
            onSelect = { onSelectGroup(group) },
            onLongPress = { onLongPressGroup(group, expanded) },
            onToggle = {
                expandedKeys[group.key] = !expanded
            }
        )

        if (expanded && (group.isExpandable || forceChild)) {

            group.processes.forEach { process ->
                ProcessChildRow(
                    process = process,
                    kind = group.kind,
                    columns = columns,
                    selected = selectedKey == processRowKey(process.pid, process.startTicks),
                    resourceModes = resourceModes,
                    onSelect = { onSelectProcess(process) },
                    onLongPress = { onLongPressProcess(process) }
                )
            }
        }
    }
}

@Composable
private fun ProcessTableHeader(
    columns: List<ProcessColumn>,
    cpuPercent: Float?,
    memoryPercent: Float?,
    diskRate: Long?,
    networkRate: Long?,
    sortColumn: ProcessSortColumn,
    sortAscending: Boolean,
    showSortArrow: Boolean,
    onColumnMenu: () -> Unit,
    onSort: (ProcessSortColumn) -> Unit
) {

    // pointerInput 的协程只按 columns 重启；回调要取最新一版，否则第二次点表头会拿旧排序状态。
    val currentSort by rememberUpdatedState(onSort)
    val currentColumnMenu by rememberUpdatedState(onColumnMenu)

    val totalWeight = columns.sumOf { it.widthDp }.toFloat().coerceAtLeast(1f)

    // 行按列宽权重铺满实际宽度，命中列也要按同一比例换算，不能拿 dp 当 px。
    fun columnAt(x: Float, totalPx: Float): ProcessColumn? {

        var edgeWeight = 0f

        for (column in columns) {
            edgeWeight += column.widthDp
            if (x < totalPx * (edgeWeight / totalWeight)) return column
        }

        return null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {

        // 第一行汇总值，和用户页表头同一套高度与字号。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(27.dp)
                .pointerInput(columns) {
                    detectTapGestures(
                        onTap = { offset ->
                            columnAt(offset.x, size.width.toFloat())?.sortColumn?.let(currentSort)
                        },
                        onLongPress = { currentColumnMenu() }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val weight = column.widthDp.toFloat()

                when (column) {
                    ProcessColumn.CPU -> HeaderSummaryCell(formatCpu(cpuPercent), weight)
                    ProcessColumn.MEMORY -> HeaderSummaryCell(
                        formatResourcePercent(memoryPercent),
                        weight
                    )

                    ProcessColumn.DISK -> HeaderSummaryCell(formatRate(diskRate), weight)
                    ProcessColumn.NETWORK -> HeaderSummaryCell(formatNetwork(networkRate), weight)
                    else -> Spacer(Modifier.weight(weight))
                }
            }
        }

        // 第二行列名。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .pointerInput(columns) {
                    detectTapGestures(
                        onTap = { offset ->
                            columnAt(offset.x, size.width.toFloat())?.sortColumn?.let(currentSort)
                        },
                        onLongPress = { currentColumnMenu() }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {

            columns.forEach { column ->

                val active = showSortArrow && column.sortColumn == sortColumn

                HeaderCell(
                    text = AppStrings.s(column.labelRes) + if (active) {
                        if (sortAscending) " ↑" else " ↓"
                    } else {
                        ""
                    },
                    weight = column.widthDp.toFloat()
                )
            }
        }
    }
}

/** 表头汇总格：与用户页一样 11sp、左对齐。 */
@Composable
private fun RowScope.HeaderSummaryCell(
    text: String,
    weight: Float
) {

    Box(
        modifier = Modifier
            .weight(weight)
            .fillMaxHeight()
            .padding(start = 8.dp, end = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {

        Text(
            text = text,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 表头列：点击与长按由整行的 pointerInput 统一处理，列本身不再各自吞事件。 */
@Composable
private fun RowScope.HeaderCell(
    text: String,
    weight: Float
) {

    Box(
        modifier = Modifier
            .weight(weight)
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
private fun ProcessSectionHeader(title: String, count: Int) {

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )

        Spacer(Modifier.width(6.dp))

        Text(
            text = AppStrings.s(R.string.process_group_count, count),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ProcessGroupRow(
    group: ProcessOverviewGroup,
    columns: List<ProcessColumn>,
    expanded: Boolean,
    selected: Boolean,
    resourceModes: ProcessResourceModes,
    onSelect: () -> Unit,
    onLongPress: () -> Unit,
    onToggle: () -> Unit
) {

    // 包级行只有单进程时才能回答 PID / 进程名 / 命令行这些"具体进程"的列。
    // 多进程包在 Windows 任务管理器里也是留空，这里统一画 `—`。
    val single = group.processes.singleOrNull()

    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "processGroupArrow"
    )

    val rowBackground by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 180),
        label = "processGroupSelection"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(rowBackground)
            .combinedClickable(onClick = onSelect, onLongClick = onLongPress)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        columns.forEach { column ->

            val weight = column.widthDp.toFloat()

            when (column) {

                ProcessColumn.NAME -> {

                    // 名称：箭头 + 图标 + 应用名 + 进程数
                    Row(
                        modifier = Modifier
                            .weight(weight)
                            .fillMaxHeight()
                            .padding(start = 2.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {

                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clickable(enabled = group.isExpandable, onClick = onToggle),
                            contentAlignment = Alignment.Center
                        ) {
                            if (group.isExpandable) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .rotate(arrowRotation),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (group.packageName != null) {
                            PackageIcon(
                                packageName = group.packageName,
                                uid = group.uid
                            )
                            Spacer(Modifier.width(6.dp))
                        }

                        Text(
                            text = group.title,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        if (group.processes.size > 1) {
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = AppStrings.s(R.string.process_group_count, group.processes.size),
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                ProcessColumn.TYPE -> ProcessTextCell(
                    text = processKindLabel(group.kind),
                    weight = weight
                )

                ProcessColumn.STATUS -> ValueCell(
                    text = if (group.kind == ProcessKind.ANDROID || group.kind == ProcessKind.LINUX) {
                        group.processes.firstOrNull()?.state.orEmpty()
                    } else {
                        ""
                    },
                    weight = weight,
                    heat = Color.Transparent
                )

                ProcessColumn.PUBLISHER -> ProcessTextCell(
                    text = single?.publisher.orUnknown(),
                    weight = weight
                )

                ProcessColumn.PID -> ProcessTextCell(
                    text = single?.pid?.toString().orUnknown(),
                    weight = weight
                )

                ProcessColumn.PROCESS_NAME -> ProcessTextCell(
                    text = single?.name.orUnknown(),
                    weight = weight
                )

                ProcessColumn.COMMAND_LINE -> ProcessTextCell(
                    text = single?.commandLine.orUnknown(),
                    weight = weight
                )

                ProcessColumn.CPU -> ValueCell(
                    text = formatCpu(group.totalCpuPercent),
                    weight = weight,
                    heat = heatColor(group.totalCpuPercent?.div(100f))
                )

                ProcessColumn.MEMORY -> ValueCell(
                    text = if (resourceModes.memory == ProcessResourceMode.PERCENT) {
                        formatResourcePercent(group.totalMemoryPercent)
                    } else {
                        formatMemory(group.totalMemoryBytes)
                    },
                    weight = weight,
                    heat = heatColor(group.totalMemoryPercent?.div(100f))
                )

                ProcessColumn.DISK -> ValueCell(
                    text = if (resourceModes.disk == ProcessResourceMode.PERCENT) {
                        formatResourcePercent(group.totalDiskPercent)
                    } else {
                        formatRate(group.totalDiskBytesPerSecond)
                    },
                    weight = weight,
                    heat = heatColor(group.totalDiskPercent?.div(100f))
                )

                ProcessColumn.NETWORK -> ValueCell(
                    text = if (resourceModes.network == ProcessResourceMode.PERCENT) {
                        formatResourcePercent(group.totalNetworkPercent)
                    } else {
                        formatNetwork(group.totalNetworkBytesPerSecond)
                    },
                    weight = weight,
                    heat = heatColor(group.totalNetworkPercent?.div(100f))
                )

                ProcessColumn.GPU -> ProcessTextCell(
                    text = single?.gpuUsage.orUnknown(),
                    weight = weight
                )

                ProcessColumn.GPU_ENGINE -> ProcessTextCell(
                    text = single?.gpuEngine.orUnknown(),
                    weight = weight
                )

                ProcessColumn.POWER_USAGE -> ProcessTextCell(
                    text = single?.powerUsage.orUnknown(),
                    weight = weight
                )

                ProcessColumn.POWER_USAGE_TREND -> ProcessTextCell(
                    text = single?.powerUsageTrend.orUnknown(),
                    weight = weight
                )

                ProcessColumn.ISOLATION -> ProcessTextCell(
                    text = single?.isolation.orUnknown(),
                    weight = weight
                )
            }
        }
    }
}

@Composable
private fun ProcessChildRow(
    process: ProcessOverviewProcess,
    kind: ProcessKind,
    columns: List<ProcessColumn>,
    selected: Boolean,
    resourceModes: ProcessResourceModes,
    onSelect: () -> Unit,
    onLongPress: () -> Unit
) {

    val rowBackground by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 180),
        label = "processChildSelection"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .background(rowBackground)
            .combinedClickable(onClick = onSelect, onLongClick = onLongPress)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        columns.forEach { column ->

            val weight = column.widthDp.toFloat()

            when (column) {

                ProcessColumn.NAME -> {

                    Row(
                        modifier = Modifier
                            .weight(weight)
                            .fillMaxHeight()
                            .padding(start = 22.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {

                        Box(
                            modifier = Modifier
                                .size(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                        )

                        Spacer(Modifier.width(7.dp))

                        Text(
                            text = process.name,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        // PID 列没显示时，名称格里带一个淡色 PID（旧版行为）；
                        // 用户把 PID 列打开后就不再重复。
                        if (ProcessColumn.PID !in columns) {
                            Spacer(Modifier.width(5.dp))

                            Text(
                                text = process.pid.toString(),
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }
                }

                ProcessColumn.TYPE -> ProcessTextCell(
                    text = processKindLabel(kind),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.STATUS -> ValueCell(
                    text = process.state,
                    weight = weight,
                    heat = Color.Transparent,
                    muted = true
                )

                ProcessColumn.PUBLISHER -> ProcessTextCell(
                    text = process.publisher.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.PID -> ProcessTextCell(
                    text = process.pid.toString(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.PROCESS_NAME -> ProcessTextCell(
                    text = process.name,
                    weight = weight,
                    muted = true
                )

                ProcessColumn.COMMAND_LINE -> ProcessTextCell(
                    text = process.commandLine.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.CPU -> ValueCell(
                    text = formatCpu(process.cpuPercent),
                    weight = weight,
                    heat = heatColor(process.cpuPercent?.div(100f)),
                    muted = true
                )

                ProcessColumn.MEMORY -> ValueCell(
                    text = if (resourceModes.memory == ProcessResourceMode.PERCENT) {
                        formatResourcePercent(process.memoryPercent)
                    } else {
                        formatMemory(process.memoryBytes)
                    },
                    weight = weight,
                    heat = heatColor(process.memoryPercent?.div(100f)),
                    muted = true
                )

                ProcessColumn.DISK -> ValueCell(
                    text = if (resourceModes.disk == ProcessResourceMode.PERCENT) {
                        formatResourcePercent(process.diskPercent)
                    } else {
                        formatRate(process.diskBytesPerSecond)
                    },
                    weight = weight,
                    heat = heatColor(process.diskPercent?.div(100f)),
                    muted = true
                )

                // 网络只有 uid 级累计值，不能拆给同包每个进程；这里诚实显示占位
                ProcessColumn.NETWORK -> ValueCell(
                    text = AppStrings.s(R.string.process_value_unknown),
                    weight = weight,
                    heat = Color.Transparent,
                    muted = true
                )

                ProcessColumn.GPU -> ProcessTextCell(
                    text = process.gpuUsage.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.GPU_ENGINE -> ProcessTextCell(
                    text = process.gpuEngine.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.POWER_USAGE -> ProcessTextCell(
                    text = process.powerUsage.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.POWER_USAGE_TREND -> ProcessTextCell(
                    text = process.powerUsageTrend.orUnknown(),
                    weight = weight,
                    muted = true
                )

                ProcessColumn.ISOLATION -> ProcessTextCell(
                    text = process.isolation.orUnknown(),
                    weight = weight,
                    muted = true
                )
            }
        }
    }
}

/** 类型列：沿用四个分区标题，不另造一套文案。 */
private fun processKindLabel(kind: ProcessKind): String = when (kind) {
    ProcessKind.APPLICATION -> AppStrings.s(R.string.process_section_apps)
    ProcessKind.BACKGROUND -> AppStrings.s(R.string.process_section_background)
    ProcessKind.ANDROID -> AppStrings.s(R.string.process_section_android)
    ProcessKind.LINUX -> AppStrings.s(R.string.process_section_linux)
}

/** 扩展列里缺失值统一画 `—`。 */
private fun String?.orUnknown(): String =
    this?.takeIf { it.isNotBlank() } ?: AppStrings.s(R.string.process_value_unknown)

/** 文本列：左对齐；数值列仍走 [ValueCell] 的右对齐 + 填色。 */
@Composable
private fun RowScope.ProcessTextCell(
    text: String,
    weight: Float,
    muted: Boolean = false
) {

    Box(
        modifier = Modifier
            .weight(weight)
            .fillMaxHeight()
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 长按菜单的容器。
 *
 * 不用 AlertDialog：它会给一个很高的最小高度，三项菜单下面会空出一大片。
 * 这里用页面内的遮罩 + 贴内容高度的 Card，尺寸更接近参考图里的上下文菜单，
 * 同时浮窗模式下也不会弹出到宿主窗口之外。
 */
@Composable
private fun ProcessMenuSurface(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(
                interactionSource = null,
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {

        Card(
            modifier = Modifier
                .widthIn(min = 220.dp, max = 300.dp)
                .padding(16.dp)
                .clickable(
                    interactionSource = null,
                    indication = null
                ) {
                    // 吃掉卡片内的点击，避免穿透到遮罩
                }
        ) {

            Column(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                content = content
            )
        }
    }
}

/**
 * 应用包长按菜单。
 *
 * 视觉对齐用户页：无标题、整行可点、选中项蓝底、组间细分割线。
 * 内容按右侧参考图收敛成实际可执行的三项：展开/折叠、切换到、结束任务。
 */
@Composable
private fun ProcessPackageMenuDialog(
    expanded: Boolean,
    expandable: Boolean,
    canEndTask: Boolean,
    onDismiss: () -> Unit,
    onToggleExpanded: () -> Unit,
    onSwitchTo: () -> Unit,
    onEndTask: () -> Unit
) {

    ProcessMenuSurface(onDismiss = onDismiss) {

        if (expandable) {

            ProcessMenuItem(
                label = AppStrings.s(
                    if (expanded) R.string.users_menu_collapse
                    else R.string.users_menu_expand
                ),
                onClick = onToggleExpanded
            )
        }

        ProcessMenuItem(
            label = AppStrings.s(R.string.app_history_switch_to),
            onClick = onSwitchTo
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.details_menu_end_task),
            enabled = canEndTask,
            onClick = onEndTask
        )
    }
}

/**
 * 「打开文件位置」二选一：Linux 进程自己的文件，还是所属应用的 Android 包。
 *
 * 视觉和用户页 / 详细信息页保持一致：标题 + 两枚竖排整宽按钮 + 右下角「取消」。
 * 定不出对应路径时只置灰那一项，另一项仍然可选；不再按进程类型直接替用户打开。
 */
@Composable
private fun ProcessLocationDialog(
    fileEnabled: Boolean,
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
                    enabled = fileEnabled,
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

/**
 * 具体进程长按菜单。
 *
 * 按左侧参考图保留 切换到 / 结束任务 / 资源值 / 提供反馈 /
 * 效能模式(灰) / 调试(灰) / 创建内存转储文件 /
 * 转到详细信息 / 打开文件所在的位置 / 在线搜索 / 属性；
 * 按用户要求不提供「展开(P)」。
 */
@Composable
private fun ProcessActionMenuDialog(
    switchEnabled: Boolean,
    endEnabled: Boolean,
    locationEnabled: Boolean,
    /** kthreadd 才把「创建内存转储文件」换成带箭头的实时内核转储子菜单。 */
    kernelDump: Boolean,
    onDismiss: () -> Unit,
    onSwitchTo: () -> Unit,
    onEndTask: () -> Unit,
    onResourceValues: () -> Unit,
    onFeedback: () -> Unit,
    onDump: () -> Unit,
    onKernelDump: () -> Unit,
    onGotoDetails: () -> Unit,
    onOpenLocation: () -> Unit,
    onSearch: () -> Unit,
    onProperties: () -> Unit
) {

    ProcessMenuSurface(onDismiss = onDismiss) {

        Column(
            Modifier
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
        ) {

            ProcessMenuItem(
                label = AppStrings.s(R.string.app_history_switch_to),
                enabled = switchEnabled,
                onClick = onSwitchTo
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.details_menu_end_task),
                enabled = endEnabled,
                onClick = onEndTask
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.users_proc_resource),
                arrow = true,
                onClick = onResourceValues
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.details_menu_feedback),
                onClick = onFeedback
            )

            ProcessMenuDivider()

            // 默认存在，但明确不可选：不弹说明、不做假动作。
            ProcessMenuItem(
                label = AppStrings.s(R.string.details_menu_efficiency),
                enabled = false,
                onClick = {}
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.details_menu_debug),
                enabled = false,
                onClick = {}
            )

            ProcessMenuItem(
                label = AppStrings.s(
                    if (kernelDump) {
                        R.string.details_menu_kernel_dump
                    } else {
                        R.string.details_menu_dump
                    }
                ),
                arrow = kernelDump,
                onClick = if (kernelDump) onKernelDump else onDump
            )

            ProcessMenuDivider()

            ProcessMenuItem(
                label = AppStrings.s(R.string.users_proc_details),
                onClick = onGotoDetails
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.details_menu_open_location),
                enabled = locationEnabled,
                onClick = onOpenLocation
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.users_proc_search),
                onClick = onSearch
            )

            ProcessMenuItem(
                label = AppStrings.s(R.string.users_proc_properties),
                onClick = onProperties
            )
        }
    }
}

/**
 * kthreadd 的实时内核转储子菜单。
 *
 * 条目顺序按参考图：完整实时内核内存转储 / 内核堆栈内存转储 / 更改内存转储设置，
 * 前两项之间不画线，设置项前画一条分割线。
 */
@Composable
private fun ProcessKernelDumpMenuDialog(
    onDismiss: () -> Unit,
    onDump: (KernelDumpMode) -> Unit,
    onChangeSettings: () -> Unit
) {

    ProcessMenuSurface(onDismiss = onDismiss) {

        ProcessMenuItem(
            label = AppStrings.s(R.string.kernel_dump_full),
            onClick = { onDump(KernelDumpMode.FULL) }
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.kernel_dump_stack),
            onClick = { onDump(KernelDumpMode.STACK) }
        )

        ProcessMenuDivider()

        ProcessMenuItem(
            label = AppStrings.s(R.string.kernel_dump_change_settings),
            onClick = onChangeSettings
        )
    }
}

/** 菜单里的一行：和用户页同一套尺寸与颜色，灰项不吃点击。 */
@Composable
private fun ProcessMenuItem(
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
            textAlign = TextAlign.Start,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            }
        )

        if (arrow) {

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }
            )
        }
    }
}

@Composable
private fun ProcessMenuDivider() {

    HorizontalDivider(
        modifier = Modifier.padding(vertical = 4.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

/**
 * 长按表头的列选择。
 *
 * 参考用户页：不写「选择列」标题，直接列菜单；名称是固定列，不出现在这里。
 * 与用户页 / 应用历史页一致：点选一项立即生效、写盘并收起，避免菜单一直挂着挡住表格。
 */
@Composable
private fun ProcessColumnMenuDialog(
    visibleColumns: Set<ProcessColumn>,
    onDismiss: () -> Unit,
    onToggle: (ProcessColumn) -> Unit,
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

                ProcessColumn.values()
                    .filter { it != ProcessColumn.NAME }
                    .forEach { column ->

                        ProcessMenuItem(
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

                ProcessMenuItem(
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

/** 资源值第一层：内存 / 磁盘 / 网络。 */
@Composable
private fun ProcessResourceMenuDialog(
    onDismiss: () -> Unit,
    onPick: (ProcessResourceKind) -> Unit
) {

    ProcessMenuSurface(onDismiss = onDismiss) {

        Text(
            text = AppStrings.s(R.string.users_proc_resource_title),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.users_resource_memory),
            arrow = true,
            onClick = { onPick(ProcessResourceKind.MEMORY) }
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.users_resource_disk),
            arrow = true,
            onClick = { onPick(ProcessResourceKind.DISK) }
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.users_resource_network),
            arrow = true,
            onClick = { onPick(ProcessResourceKind.NETWORK) }
        )
    }
}

/** 资源值第二层：百分比 / 值，点哪一项立即生效。 */
@Composable
private fun ProcessResourceModeDialog(
    kind: ProcessResourceKind,
    current: ProcessResourceMode,
    onDismiss: () -> Unit,
    onSelect: (ProcessResourceMode) -> Unit
) {

    val title = when (kind) {
        ProcessResourceKind.MEMORY -> AppStrings.s(R.string.users_resource_memory)
        ProcessResourceKind.DISK -> AppStrings.s(R.string.users_resource_disk)
        ProcessResourceKind.NETWORK -> AppStrings.s(R.string.users_resource_network)
    }

    ProcessMenuSurface(onDismiss = onDismiss) {

        Text(
            text = title,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.users_resource_percent),
            checked = current == ProcessResourceMode.PERCENT,
            checkable = true,
            onClick = { onSelect(ProcessResourceMode.PERCENT) }
        )

        ProcessMenuItem(
            label = AppStrings.s(R.string.users_resource_value),
            checked = current == ProcessResourceMode.VALUE,
            checkable = true,
            onClick = { onSelect(ProcessResourceMode.VALUE) }
        )
    }
}

/** 属性：进程页有的字段就写值，没有的写「—」。 */
@Composable
private fun ProcessPropertiesDialog(
    process: ProcessOverviewProcess,
    onDismiss: () -> Unit
) {

    val unknown = AppStrings.s(R.string.process_value_unknown)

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

                ProcessPropertyLine(AppStrings.s(R.string.dcol_name), process.name)

                ProcessPropertyLine("PID", process.pid.toString())

                ProcessPropertyLine(
                    AppStrings.s(R.string.dcol_package),
                    process.packageName?.takeIf { it.isNotBlank() } ?: unknown
                )

                ProcessPropertyLine(
                    AppStrings.s(R.string.services_col_uid),
                    process.uid?.toString() ?: unknown
                )

                ProcessPropertyLine(
                    AppStrings.s(R.string.users_col_status),
                    process.state.ifBlank { unknown }
                )

                ProcessPropertyLine(AppStrings.s(R.string.users_col_cpu), formatCpu(process.cpuPercent))

                ProcessPropertyLine(
                    AppStrings.s(R.string.users_col_memory),
                    formatMemory(process.memoryBytes)
                )

                ProcessPropertyLine(
                    AppStrings.s(R.string.process_col_disk),
                    formatRate(process.diskBytesPerSecond)
                )

                ProcessPropertyLine(
                    AppStrings.s(R.string.process_col_network),
                    formatNetwork(process.networkBytesPerSecond)
                )

                ProcessPropertyLine(
                    AppStrings.s(R.string.process_oom_score),
                    process.oomScoreAdj?.toString() ?: unknown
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
private fun ProcessPropertyLine(label: String, value: String) {

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {

        Text(
            text = label,
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 进程自己报出的可执行路径；没有就返回空串。 */
private fun resolveProcessExecutable(process: ProcessOverviewProcess): String =
    process.executablePath?.trim().orEmpty()

/**
 * Android 运行时与 OEM ARM32 转译层的壳程序。与详细信息页同一套判断：
 * 这些路径只是进程入口，真正的“应用文件”是所属包的 APK，不能拿壳路径顶替。
 */
private fun isAppProcessExecutable(path: String): Boolean {

    if (path.isBlank()) return false

    val name = path.substringAfterLast('/')

    if (name.startsWith("app_process")) return true

    return name == "tango_translator" || name == "zygote_tango"
}

/**
 * 解析进程能归属到的包；没有包（内核线程 / 原生 daemon）返回 null。
 *
 * UID 只有在唯一对应一个包时才是归属证据。UID 1000 下几十个系统包和 vendor
 * daemon 混跑，`getPackagesForUid(...).firstOrNull()` 会把原生进程错认成
 * 屏幕录制之类的应用，进而打开错误的 APK、显示错误的“切换到”。
 */
private fun resolveProcessPackage(context: Context, process: ProcessOverviewProcess): String? {

    process.packageName?.takeIf { it.isNotBlank() }?.let { return it }

    val uid = process.uid ?: return null

    return runCatching {
        context.packageManager.getPackagesForUid(uid)?.singleOrNull()
    }.getOrNull()
}

/**
 * 进程所属应用的 base.apk；包不可见 / 已卸载 / 文件不存在时返回 null。
 *
 * 先查当前用户的 PackageManager；副用户里的包按该进程的 userId 走 AndroidService
 * 的 `pm path --user`，与详细信息页同一个口径。
 */
private fun resolveProcessApk(context: Context, process: ProcessOverviewProcess): String? {

    val pkg = resolveProcessPackage(context, process) ?: return null

    val localPath = runCatching {
        context.packageManager.getApplicationInfo(pkg, 0).sourceDir
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() && java.io.File(it).exists() }

    if (localPath != null) return localPath

    val userId = (process.uid ?: 0) / 100000

    return AndroidService.instanceOrNull()
        ?.applicationApkPath(pkg, userId)
        ?.takeIf { it.isNotEmpty() && java.io.File(it).exists() }
}

/** 把一个确定的文件路径交给系统打开。 */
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

        view.clipData = android.content.ClipData.newRawUri("", uri)

        context.startActivity(
            Intent.createChooser(view, AppStrings.s(R.string.details_location_open_with))
        )

    } catch (_: Exception) {
        // 没有应用能接、或 provider 拒绝：静默不打开，不提示
    }
}

/** 从 Compose 的 ContextThemeWrapper 里找到承载页面的 Activity；浮窗宿主返回 null。 */
private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

/** 打开外部链接；没有浏览器就什么都不做。 */
private fun openExternalUrl(context: Context, url: String) {

    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: ActivityNotFoundException) {
        // 设备上没有能处理这个链接的应用
    }
}

/** 在线搜索：优先系统搜索意图，退化到浏览器搜索页。 */
private fun openWebSearch(context: Context, query: String) {

    try {

        context.startActivity(
            Intent(Intent.ACTION_WEB_SEARCH)
                .putExtra("query", query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )

    } catch (_: ActivityNotFoundException) {

        try {
            context.startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: ActivityNotFoundException) {
            // 两者都没有：什么都不做
        }
    }
}

@Composable
private fun RowScope.ValueCell(
    text: String,
    weight: Float,
    heat: Color,
    muted: Boolean = false
) {

    Box(
        modifier = Modifier
            .weight(weight)
            .fillMaxHeight()
            .background(heat)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun PackageIcon(packageName: String, uid: Int?) {

    val userId = (uid ?: 0) / 100000

    var icon by remember(packageName, userId) {
        mutableStateOf<ImageBitmap?>(ProcessIconCache.cached(packageName, userId))
    }

    LaunchedEffect(packageName, userId) {

        if (!ProcessIconCache.isKnown(packageName, userId)) {
            icon = withContext(Dispatchers.IO) {
                ProcessIconCache.load(packageName, userId)
            }
        }
    }

    if (icon != null) {
        androidx.compose.foundation.Image(
            bitmap = icon!!,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(4.dp))
        )
    } else {
        Icon(
            imageVector = Icons.Default.Apps,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        )
    }
}

/**
 * 右上角三个按钮：结束任务 / 效能模式 / 菜单。
 *
 * 结束任务已接到 ProcessSelectionState.requestEnd()；效能模式仍是置灰占位；
 * 溢出菜单的「视图」子菜单已经接上按类型分组、全部展开、全部折叠。
 */
@Composable
internal fun ProcessToolbarIcons(modifier: Modifier = Modifier) {

    val hasSelection = ProcessSelectionState.selected != null
    val canEndTask = hasSelection && !ProcessSelectionState.busy

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {

        IconButton(
            onClick = { ProcessSelectionState.requestEnd() },
            enabled = canEndTask
        ) {
            Icon(
                imageVector = Icons.Default.Block,
                contentDescription = AppStrings.s(R.string.process_toolbar_end_task),
                modifier = Modifier.size(20.dp),
                tint = if (canEndTask) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }
            )
        }

        IconButton(
            onClick = { /* 仅视觉：效能模式暂不执行 */ },
            enabled = false
        ) {
            Icon(
                imageVector = Icons.Default.Eco,
                contentDescription = AppStrings.s(R.string.process_toolbar_efficiency),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            )
        }

        ProcessOverflowMenu()
    }
}

@Composable
private fun ProcessOverflowMenu() {

    var expanded by remember { mutableStateOf(false) }
    var viewExpanded by remember { mutableStateOf(false) }

    Box {

        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = AppStrings.s(R.string.process_toolbar_menu),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.process_menu_view)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Apps,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                trailingIcon = {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                onClick = {
                    expanded = false
                    viewExpanded = true
                }
            )
        }

        // 视图子菜单：按类型分组 / 全部展开 / 全部折叠。
        DropdownMenu(
            expanded = viewExpanded,
            onDismissRequest = { viewExpanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.process_menu_group_by_type)) },
                leadingIcon = {
                    if (ProcessViewMenuState.groupByType) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Spacer(Modifier.size(18.dp))
                    }
                },
                onClick = {
                    ProcessViewMenuState.toggleGroupByType()
                    viewExpanded = false
                }
            )

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.process_menu_expand_all)) },
                leadingIcon = {
                    // 与「按类型分组」的勾选位同宽，保证三条文字左端对齐。
                    Spacer(Modifier.size(18.dp))
                },
                onClick = {
                    ProcessViewMenuState.requestExpandAll()
                    viewExpanded = false
                }
            )

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.process_menu_collapse_all)) },
                leadingIcon = {
                    Spacer(Modifier.size(18.dp))
                },
                onClick = {
                    ProcessViewMenuState.requestCollapseAll()
                    viewExpanded = false
                }
            )
        }
    }
}

// ============================================================
// 显示格式与热力色
// ============================================================

/**
 * 统计列共用的资源色。
 *
 * 具体取色交给 [tableHeatColor]：默认跟随设置页主题；
 * 打开「表格强调颜色」后，退回旧版进程页那支固定醒目蓝。
 * 0 也保留最浅一档，这样「有值」和「没值（—）」一眼能分开。
 */
@Composable
private fun heatColor(fraction: Float?): Color = tableHeatColor(fraction)

/**
 * 资源值的百分比模式：百分比在 UIService 就算好，这里只做格式化。
 * null 表示没有值或没有分母（如性能帧还没到），显示 `—`。
 */
private fun formatResourcePercent(value: Float?): String {

    if (value == null) return AppStrings.s(R.string.process_value_unknown)

    return String.format(Locale.US, "%.1f%%", value)
}

private fun formatCpu(value: Float?): String =
    if (value == null) AppStrings.s(R.string.process_value_unknown)
    else String.format(Locale.US, "%.1f%%", value)

private fun formatMemory(bytes: Long?): String {

    if (bytes == null) return AppStrings.s(R.string.process_value_unknown)

    return when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

private fun formatRate(bytesPerSecond: Long?): String {

    if (bytesPerSecond == null) return AppStrings.s(R.string.process_value_unknown)

    val bytes = bytesPerSecond.coerceAtLeast(0L)

    return when {
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB/s", bytes / (1024.0 * 1024.0))
        bytes >= 1L shl 10 -> String.format(Locale.US, "%.0f KB/s", bytes / 1024.0)
        else -> "$bytes B/s"
    }
}

private fun formatNetwork(bytesPerSecond: Long?): String {

    if (bytesPerSecond == null) return AppStrings.s(R.string.process_value_unknown)

    val bits = bytesPerSecond.coerceAtLeast(0L) * 8.0

    return when {
        bits >= 1_000_000.0 -> String.format(Locale.US, "%.2f Mbps", bits / 1_000_000.0)
        bits >= 1_000.0 -> String.format(Locale.US, "%.0f Kbps", bits / 1_000.0)
        else -> String.format(Locale.US, "%.0f bps", bits)
    }
}

// ============================================================
// 视图存档（可见列 + 资源值模式）
// ============================================================

private data class ProcessViewSnapshot(
    val visibleColumns: Set<ProcessColumn>,
    val resourceModes: ProcessResourceModes
)

private fun loadProcessView(context: Context): ProcessViewSnapshot {

    val state = ProcessViewStore.load(
        context = context,
        knownColumns = ProcessColumn.values().map { it.name }.toSet(),
        defaultVisible = ProcessColumn.values()
            .filter { it.defaultVisible }
            .map { it.name }
            .toSet(),
        defaultResourceModes = mapOf(
            "memory" to "value",
            "disk" to "value",
            "network" to "value"
        )
    )

    val visible = state.visibleColumns.mapNotNull { name ->
        runCatching { ProcessColumn.valueOf(name) }.getOrNull()
    }.toSet() + ProcessColumn.NAME

    val modes = ProcessResourceModes(
        memory = readProcessResourceMode(state.resourceModes["memory"]),
        disk = readProcessResourceMode(state.resourceModes["disk"]),
        network = readProcessResourceMode(state.resourceModes["network"])
    )

    return ProcessViewSnapshot(visible, modes)
}

private fun saveProcessView(
    context: Context,
    visibleColumns: Set<ProcessColumn>,
    resourceModes: ProcessResourceModes
) {

    ProcessViewStore.save(
        context = context,
        visibleColumns = (visibleColumns + ProcessColumn.NAME).map { it.name }.toSet(),
        resourceModes = mapOf(
            "memory" to if (resourceModes.memory == ProcessResourceMode.PERCENT) "percent" else "value",
            "disk" to if (resourceModes.disk == ProcessResourceMode.PERCENT) "percent" else "value",
            "network" to if (resourceModes.network == ProcessResourceMode.PERCENT) "percent" else "value"
        )
    )
}

private fun readProcessResourceMode(value: String?): ProcessResourceMode =
    if (value == "percent") ProcessResourceMode.PERCENT else ProcessResourceMode.VALUE

