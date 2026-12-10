/**
 * ============================================================
 * TaskManager 应用入口
 * ============================================================
 *
 * 职责（只有这四件事，不要再往里加第五件）：
 * 1. 启动快速读取：只取"默认起始页 + 是否置顶"两个值（SettingsStore.loadStartup），
 *    取不到就用默认值（进程页 / 不置顶），不等 UIService；
 * 2. 启动服务：只启动 UIService。AndroidService / LinuxService 由 UIService 自己拉起与回收；
 * 3. 初始化两条权限通道：ShizukuManager（Shizuku、ADB Shell 身份）、RootManager（Root 身份）；
 * 4. 用设置里的"默认起始页"决定首屏，再用 Jetpack Compose 搭界面：
 *    宽屏（>= 600dp）左侧可折叠导航栏 + 内容区；窄屏抽屉导航 + 顶栏。
 *
 * [OVERLAY-v1] 实验分支：设置要求"置于顶层"且已有悬浮窗权限时，本 Activity 不画界面，
 * 而是让 UIService 把同一批页面画进一个近乎全屏的浮窗里，自己立刻结束。
 * 回退方式：删掉本文件里所有带 [OVERLAY-v1] 的段落即可，其余逻辑不受影响。
 *
 * 数据来源约定：
 * - 页面要数据找 UIService（IUIServiceApi / IPageDataApi），不要自己去调上游服务；
 * - 页面改设置走 onSettingChanged 回调，落盘统一由 UIService 负责；
 * - 权限细节不暴露给页面，统一由 ShizukuManager / RootManager 提供。
 */
package com.android.taskmanager

import com.android.taskmanager.AppStrings
import com.android.taskmanager.R
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SupervisorAccount
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.lang.ref.WeakReference
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

import com.android.taskmanager.data.ProcessScope
import com.android.taskmanager.service.A11yTopWindow
import com.android.taskmanager.service.SettingsStore
import com.android.taskmanager.service.UIService
import com.android.taskmanager.service.ShizukuManager
import com.android.taskmanager.service.RootManager
import com.android.taskmanager.manager.DebugManager
import com.android.taskmanager.manager.rememberDebugEntryAvailable
import com.android.taskmanager.manager.PageManagers
import com.android.taskmanager.manager.StartupAppToolbarAction

// ============================================================
// Full-screen Chart Summary
// ============================================================
//
// 图形摘要视图的开关不在本文件：它是性能页的页面状态，由性能页管理器持有
// （manager/PerformanceManager.kt 的 summaryActive）。本文件只读它来决定
// 导航栏 / 页名行 / 顶栏让不让位，写它的是性能页自己（双击进入、双击退出）。

// ============================================================
// Performance Overflow Menu
// ============================================================

/**
 * 性能页右上角的溢出菜单（DropdownMenu，点按钮从按钮下方展开）。
 *
 * 两项之间一条分隔线：
 *   复制图表 —— 调页面自己的复制函数，把当前选中设备那份文本写进剪贴板；
 *   资源监视器 —— 管理器里只有空接口，Android 目前没有这个系统组件，点了不做事。
 *
 * 为什么写在宿主而不是性能页：按钮位置由宿主的通用操作栏决定，
 * 复制与资源监视器都由性能页管理器转发，页面侧不再留第二份实现。
 *
 * 图标本身是竖排三点，旋转 90° 变成横排三点，和顶栏其它动作的视觉方向一致。
 */
@Composable
internal fun PerformanceOverflowMenu(
    onCopyChart: () -> Unit,
    onOpenResourceMonitor: () -> Unit,
    modifier: Modifier = Modifier
) {

    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {

        IconButton(
            onClick = { expanded = true }
        ) {

            Icon(
                imageVector = Icons.Default.MoreVert,

                contentDescription = AppStrings.s(R.string.main_perf_menu),

                modifier = Modifier.rotate(90f)
            )
        }

        DropdownMenu(
            expanded = expanded,

            onDismissRequest = { expanded = false }
        ) {

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.main_copy_chart)) },

                onClick = {
                    expanded = false
                    onCopyChart()
                }
            )

            HorizontalDivider()

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.main_resource_monitor)) },

                onClick = {
                    expanded = false
                    onOpenResourceMonitor()
                }
            )
        }
    }
}

// ============================================================
// App History Overflow Menu
// ============================================================

/**
 * 应用历史记录页右上角的溢出菜单（和性能页同一个按钮位置与外观）。
 *
 * 只有一项「打开应用」：拉起表格中当前选中包的活动页，效果与长按行里的
 * 「切换到(T)」完全一致。刚进入页面还没有选中行时，这一项禁用。
 */
@Composable
internal fun AppHistoryOverflowMenu(
    hasSelection: Boolean,
    onOpenApp: () -> Unit,
    modifier: Modifier = Modifier
) {

    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {

        IconButton(
            onClick = { expanded = true }
        ) {

            Icon(
                imageVector = Icons.Default.MoreVert,

                contentDescription = AppStrings.s(R.string.main_app_history_menu),

                modifier = Modifier.rotate(90f)
            )
        }

        DropdownMenu(
            expanded = expanded,

            onDismissRequest = { expanded = false }
        ) {

            DropdownMenuItem(
                text = { Text(AppStrings.s(R.string.app_history_open_app)) },

                enabled = hasSelection,

                onClick = {
                    expanded = false
                    onOpenApp()
                }
            )
        }
    }
}

// ============================================================
// Device Detail Entry (性能页专用)
// ============================================================

/**
 * 性能页动作区里的「设备详细信息」入口（单个图标按钮，不是下拉菜单）。
 *
 * 位置：主界面横竖屏仍画在性能页标题栏的动作区，和原来一样；
 * 浮窗没有标题栏，由浮窗自己的 PageActionBar 摆放，且浮窗没有详细信息
 * 整页路由，所以那一侧不出现。
 * 点一下直接打开设备详细信息页。
 *
 * 为什么入口只放这一处：这一页是性能数据的补充视图，别处没有语义上的入口；
 * 页面自己不做第二个回跳入口，返回就靠页面标题栏那颗箭头。
 */
@Composable
internal fun PerformanceDetailEntry(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier
) {

    IconButton(onClick = onOpen, modifier = modifier) {

        Icon(
            imageVector = Icons.Default.Info,

            contentDescription = AppStrings.s(R.string.devdetail_title)
        )
    }
}

/**
 * 设备详细信息页的入口：整页本体在 ui/DeviceDetailScreen.kt（[DeviceDetailPage]）。
 *
 * 这里只留入口按钮与调度，界面代码不再往 MainActivity 里堆 ——
 * 本文件已经有 1200 多行，再塞一整页内容会很难按页定位。
 */

// ============================================================
// Activity Entry
// ============================================================

/**
 * 应用唯一的 Activity。
 *
 * 采用"单 Activity + Compose 多页面"结构：切页只改变 Compose 状态，
 * 不新建 Activity，避免权限通道（Shizuku/Root）与 Service 被重复初始化。
 */
class MainActivity : ComponentActivity() {

    companion object {

        /**
         * 主界面当前是否可见（onResume 置 true，onPause 置 false）。
         *
         * 为什么不只靠上报 UIService：首次启动时 onResume 常常跑在 Service.onCreate 之前，
         * 那一刻 [UIService.instanceOrNull] 还是 null，`setAppForeground(true)` 直接丢掉，
         * 之后也没有任何时机再补一次。结果就是服务一直以为界面在后台，
         * [UIService.isUiRefreshAllowed] 恒为 false —— 详细信息页读不到表，
         * 屏幕上就只剩一句"暂无可见列"。
         *
         * 把状态放在 Activity 的静态字段里，服务改成**拉**这个值，就不再依赖"上报有没有赶上车"。
         */
        @Volatile
        var isResumed: Boolean = false
            private set

        /**
         * 主界面当前停在哪一页（与 [MainActivity.onPageChanged] 同步）。
         *
         * 与 [isResumed] 同样的理由：`setActivePage()` 也可能因为服务实例还没创建而丢，
         * 那服务就会一直按"进程"页算，详细信息页永远没人替它采数据。
         * 服务可以在这里**拉**到真实页名，不再依赖那一次上报是否成功。
         */
        @Volatile
        var currentPage: String = SettingsCatalog.PAGE_PROCESSES
            private set

        /**
         * 通知「置于顶层(A)」在没有悬浮窗权限、自动授权也失败时，用它把界面直接拉到设置页：
         * 用户只需要操作那里的「置于顶层」开关，不用自己找入口。
         */
        const val EXTRA_OPEN_SETTINGS = "open_settings"

        /**
         * 常驻通知点击时带上这一项：让界面回到用户离开的那一页。
         *
         * 只在通知这条入口使用；启动器图标仍然按“默认起始页”走，
         * 不能让一次通知点击把用户设置的启动页永久改掉。
         */
        const val EXTRA_RESUME_LAST_PAGE = "resume_last_page"

        private const val UI_STATE_PREFS = "ui_state"
        private const val KEY_LAST_ACTIVE_PAGE = "last_active_page"

        /**
         * 当前 Activity 的弱引用。
         *
         * 应用只有一个 Activity；「结束自身」需要先把界面任务移出最近任务列表，
         * 再由 UIService 杀掉进程。弱引用避免静态字段反向持有界面。
         */
        @Volatile
        private var currentActivity: WeakReference<MainActivity>? = null

        /**
         * 主动退出前结束界面任务。
         *
         * 只 finish() 会在最近任务里留一张空卡片；这里用 finishAndRemoveTask()，
         * 让「结束自己」看起来和任务管理器结束其他应用一样干净。
         */
        internal fun finishForAppShutdown() {

            val activity = currentActivity?.get() ?: return

            if (!activity.isDestroyed) {
                runCatching { activity.finishAndRemoveTask() }
            }
        }
    }

    /**
     * 当前界面停留在哪一页（稳定 page key，不是界面标题）。
     *
     * 用途：打开"置于顶层"时把这一页记成一次性记录（last_page），
     * 让重启后的浮窗直接停在同一页，而不是跳回默认起始页。
     * 由 MainPage 通过 onPageChanged 持续上报。
     */
    private var currentPageName: String = SettingsCatalog.PAGE_PROCESSES

    /**
     * 普通界面的“离开页”存档，只用于通知点击回原位。
     *
     * 和 [SettingKey.LAST_PAGE] 分开：后者服务于“开/关置于顶层”的一次性回原位，
     * 启动时会被消费清空；如果把普通切页也写进去，会把浮窗的落点搞脏。
     */
    private val uiStatePrefs by lazy {
        getSharedPreferences(UI_STATE_PREFS, Context.MODE_PRIVATE)
    }

    /**
     * 前台状态上报：定时刷新驱动页面内容要求"主界面在前台 或 浮窗可见"。
     *
     * 用 onResume/onPause 而不是 onStart/onStop：分屏、被半透明弹窗盖住这些
     * "还看得见但没焦点"的情况仍算前台，页面该继续更新。
     */
    override fun onResume() {
        super.onResume()

        isResumed = true

        UIService.instanceOrNull()?.setAppForeground(true)

        // 从后台 / 锁屏回来时再对齐一次：系统可能已经把那两条栏恢复出来了
        applyLandscapeImmersive()

        // 旋转过程中 onResume 可能早于窗口尺寸/系统栏状态落定：
        // 再等一帧、以及 300ms 后再确认一次，避免竖屏时还沿用横屏的隐藏状态。
        window.decorView.post { applyLandscapeImmersive() }
        window.decorView.postDelayed({ applyLandscapeImmersive() }, 300L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        // 窗口真正拿到焦点时系统栏才可被可靠地显示/隐藏；
        // 这是“横屏转竖屏后状态栏没回来”的最后一道兜底。
        if (hasFocus) applyLandscapeImmersive()
    }

    /**
     * 旋转由本 Activity 自己消化，而不是销毁重建窗口。
     *
     * 横屏时状态栏正处于 hide 的 insets 动画中；如果此时 Activity 被销毁，
     * SystemUI 侧的动画 leash 会挂在旧窗口上，竖屏新窗口的 show() 只能把
     * “请求可见”改成 true，却收不回旧动画留下的 alpha=0，状态栏图标就永久不出现。
     * 因此这里不让系统重建 Activity，而是复用同一个窗口，在配置落定后再 show 一次。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        window.decorView.post {
            applyLandscapeImmersive()
            window.decorView.postDelayed({ applyLandscapeImmersive() }, 300L)
        }
    }

    /**
     * 横屏时把状态栏、导航栏一起藏起来（沉浸式），竖屏时恢复。
     *
     * 为什么放在 Activity 里而不是 Compose 里：
     * - 旋转会重建 Activity，这里在 onCreate 里、setContent 之前就执行，
     *   系统栏在新界面的第一帧之前就已经隐藏，不会出现“先亮一下再消失”的闪动；
     * - 从后台或锁屏回来时 onResume 再来一遍，防止系统把栏恢复后一直留在屏幕上。
     *
     * 为什么用 BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE：栏不是被锁死的，
     * 用户从屏幕上边缘或手势条往里滑，栏临时出现，松手几秒后自动收回。
     * 看图表的页面平时只剩下内容，需要时还能摸到通知栏与返回手势。
     *
     * 全程静默：不弹提示、不申请权限、不弹任何确认对话框。
     */
    // 记录上一次实际应用过的方向。旋转时根视图会先完成一次 layout，
    // 此时 onResume 可能已经跑完、方向却还没更新；靠 layout 变化再确认一次，
    // 就不会把竖屏误判成横屏、又把状态栏藏回去。
    private var lastAppliedLandscape: Boolean? = null

    private fun applyLandscapeImmersive() {

        if (isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed)) {
            return
        }

        val landscape = isLandscapeNow()

        lastAppliedLandscape = landscape

        val controller = WindowCompat.getInsetsController(window, window.decorView)

        if (landscape) {

            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            // 状态栏与导航栏一起藏（systemBars 就是这两条）
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {

            // 竖屏：栏是正常版式的一部分，一直藏着会让页面上下各少一处可读边距。
            // 这里不再改 systemBarsBehavior：它只作用于“栏被隐藏后如何临时唤出”，
            // 竖屏只要把栏 show 出来即可，改行为反而会在部分 ROM 上留下沉浸态。

            // 清掉旧窗口可能残留的全屏标志；某些 ROM 在 Activity 重建后会把
            // FLAG_FULLSCREEN 带到新窗口，导致 show() 不生效。
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

            // 分开恢复两条：部分 ROM 对 systemBars() 组合调用只恢复导航栏，
            // 状态栏会一直留在隐藏状态（就是这次问题的现象）。
            controller.show(WindowInsetsCompat.Type.statusBars())
            controller.show(WindowInsetsCompat.Type.navigationBars())

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
            }

            // 让 Compose 的 WindowInsets 重新取值，TopAppBar / 页面重新避开状态栏。
            window.decorView.requestApplyInsets()
        }
    }

    /**
     * 当前窗口是不是横向。
     *
     * 不用 resources.configuration.orientation：旋转后的极短时间里它可能还是旧值，
     * 横屏→竖屏时会让这里误判成横屏、再次把状态栏藏起来。
     * API 30+ 直接看窗口实际宽高；更早版本看 DisplayMetrics，二者都反映窗口已经落定的方向。
     */
    private fun isLandscapeNow(): Boolean {

        val width: Int
        val height: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {

            val bounds = windowManager.currentWindowMetrics.bounds

            width = bounds.width()
            height = bounds.height()
        } else {

            width = resources.displayMetrics.widthPixels
            height = resources.displayMetrics.heightPixels
        }

        if (width != height) return width > height

        // 正方形窗口（极少见）才回退到 resource 方向
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    override fun onPause() {
        isResumed = false

        UIService.instanceOrNull()?.setAppForeground(false)

        super.onPause()
    }

    /**
     * Android 13+ 的通知权限请求器。
     *
     * 前台服务本身不依赖这条权限也能跑，但没有它，常驻通知（CPU / 内存 / 磁盘 / GPU 那条）
     * 在通知栏里看不见，只剩系统“后台运行”的提示。启动时问一次，用户拒绝就保持拒绝，
     * 不再反复弹：系统会在再次 launch 时自行决定是否展示。
     */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // 授予后立即补一次 notify：通知对象在启动时已经建好，但可能因为没权限没显示；
        // 这里强刷一次，保证用户点“允许”后马上看到当前指标。拒绝也不影响服务本身。
        if (granted) {
            UIService.instanceOrNull()?.refreshServiceNotificationAfterPermissionChange()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentActivity = WeakReference(this)

        // ① 启动快速读取：只要三个值（默认起始页 / 是否置顶 / 一次性"回原位"记录），
        //    读不到就回落默认（进程页、不置顶）。不等 UIService：
        //    Service 是异步创建的，等它只会把首屏往后拖。
        val startup = SettingsStore.loadStartup(this)

        // ①-补 主题：把设置里的"应用主题"先落进进程级共享状态（ThemeState），
        //    这样第一帧 setContent 就已经是对的颜色，不会出现"先白一下再变黑"。
        //    走到浮窗分支也好用：浮窗里的 ComposeView 读的是同一个状态，不用再读盘。
        ThemeState.mode.value = normalizeThemeMode(startup.appTheme)
        ThemeState.color.value = normalizeThemeColor(startup.appColor)
        ThemeState.tableAccentColor.value = startup.tableAccentColor

        // ② [OVERLAY-v1] 顶层窗口模式判定：设置要求置顶，且至少有一条通路能建窗，
        //    且这次不是"建窗失败后的兜底启动"（force_normal）。
        //    两条通路（与 UIService.showOverlay 的判据完全一致）：
        //    - 有悬浮窗权限 -> 普通悬浮窗；
        //    - 「使用无障碍权限置顶」开着且无障碍权限在 -> 无障碍置顶窗口（层级更高，不需要悬浮窗权限）。
        //    少任何一条都退回普通界面——绝不因为权限缺失或建窗异常把启动卡住。
        val forceNormal = intent?.getBooleanExtra(UIService.EXTRA_FORCE_NORMAL, false) ?: false

        val a11yTopReady = startup.a11yTopWindow && A11yTopWindow.isEnabled(this)

        val overlayMode = startup.alwaysOnTop &&
            (a11yTopReady || Settings.canDrawOverlays(this)) &&
            !forceNormal

        // ③ 首屏：优先用"一次性回原位"记录（last_page），没有才用默认起始页。
        //    last_page 是"开 / 关置于顶层"那一刻记下的页面，启动时消费一次就清空，
        //    所以它不会变成第二个"默认页"；"默认起始页不准选调试 / 设置"那条规则照旧。
        val pendingPage = startup.lastPage

        // 通知「置于顶层(A)」在没有权限时把界面直接拉到设置页；
        // 这是一次性导航要求，不写盘、不改变默认起始页。
        val openSettingsRequested = intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) ?: false

        // 常驻通知点击：只在这条入口恢复“离开页”，启动器启动仍按默认起始页。
        // 界面被系统回收后重建时，Compose 的页面状态已经不在了，所以必须从存档里取。
        val resumeLastPageRequested =
            intent?.getBooleanExtra(EXTRA_RESUME_LAST_PAGE, false) ?: false
        val lastActivePage = if (resumeLastPageRequested) {
            uiStatePrefs.getString(KEY_LAST_ACTIVE_PAGE, null).orEmpty()
        } else {
            ""
        }

        val requestedPageName = when {
            openSettingsRequested -> SettingsCatalog.PAGE_SETTINGS
            pendingPage.isNotBlank() -> pendingPage
            resumeLastPageRequested && lastActivePage.isNotBlank() -> lastActivePage
            else -> startup.startPage
        }

        // 调试页默认不出现在导航里；启动这一刻先看外部私有目录有没有 `files/Debug`。
        // 这一步必须在解析首屏之前做：如果上次浮窗停在调试页，而文件已经被删掉，
        // 首屏不能还落到一个入口已经消失的页面上。
        val debugEntryAvailable = DebugManager.isAvailable(this)

        val startPage = resolveStartPage(
            name = requestedPageName,
            allowAuxiliaryPages = pendingPage.isNotBlank() || openSettingsRequested ||
                resumeLastPageRequested,
            debugEntryAvailable = debugEntryAvailable
        )

        // 最终定下来的页 key：浮窗接管时要传的是它，而不是原始配置值，也不是本地化标题。
        val startPageName = pageSearchKey(startPage)

        // 消费时机分两种，别在这里一刀切：
        // - 普通界面：现在就消费（首屏已经定下来了，记录没用了）；
        // - 浮窗接管：留给 UIService 在"窗口真的挂上"之后再清——
        //   否则建窗失败走兜底启动时记录已经没了，普通界面就会落到默认页（进程）。
        if (pendingPage.isNotBlank() && !overlayMode) {
            SettingsStore.update(this, SettingKey.LAST_PAGE, "")
        }

        // ④ 启动 UIService：它是数据中枢，AndroidService / LinuxService 由它拉起与回收。
        //    浮窗模式下把"请把界面画到浮窗上"的请求一起发过去，
        //    这样不用等 Service 起来后再补一次调用，也不会和 onCreate 抢时序。
        //
        //    用 startForegroundService（ContextCompat 会在 API < 26 上退化为 startService）：
        //    本服务是常驻前台服务，界面关掉后它要继续采集数据、维持上游服务与身份，
        //    普通 startService 起来的是"后台服务"，退到后台一分钟左右就会被系统回收。
        val serviceIntent = Intent(this, UIService::class.java)

        if (overlayMode) {
            serviceIntent.action = UIService.ACTION_SHOW_OVERLAY

            serviceIntent.putExtra(UIService.EXTRA_OVERLAY_PAGE, startPageName)
        } else {
            // 明确告诉服务"这次是用户打开界面"，解除开机后台启动留下的
            // "不自动建窗"状态；否则从开机后台运行后再进主界面，无障碍
            // 置顶窗口可能被服务误判为不需要补建。
            serviceIntent.action = UIService.ACTION_FOREGROUND_START
        }

        ContextCompat.startForegroundService(this, serviceIntent)

        // ⑤ 初始化两条权限通道：Shizuku（ADB / Shell 身份）、Root（uid 0 身份）。
        //    浮窗模式下本 Activity 马上要结束，所以传 applicationContext，
        //    免得管理器长期持有即将销毁的界面 Context。
        val channelContext = if (overlayMode) applicationContext else this

        ShizukuManager.initialize(channelContext)
        RootManager.initialize(channelContext)

        // ⑥ [OVERLAY-v1] 浮窗接管：窗口由 UIService 创建，本 Activity 不画界面。
        //    必须把自己结束掉，否则浮窗后面还压着一份同样的界面，返回时会看到两份。
        if (overlayMode) {
            // 这一支里本 Activity 只是过渡壳：onCreate 不 setContent，
            // 窗口里不会画任何东西，默认主题底色在深色主题下就是"一整片黑"。
            // 万一浮窗建得慢（或建失败），用户看到的就是"黑屏、什么都没有"。
            // 所以先把窗口底色刷成透明：哪怕这层壳多留了一两帧，也不会有黑底。
            //
            // 仍然用 finish() 而不是 finishAndRemoveTask()：后者会把任务一起摘掉。
            // 现在 UIService 是常驻前台服务（startForegroundService 拉起、onCreate 里立即
            // startForeground），本来就不依赖这个任务存活，所以这里只结束过渡壳即可。
            window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))

            finish()

            return
        }

        // ⑦ 页面问"当前设置"时，向 UIService 要（它持有真值）；
        //    服务还没起来就现读一次存储——命中的是同一份缓存，不会重复解析
        val settingsProvider: () -> SettingsValues = {
            UIService.instanceOrNull()?.settings() ?: SettingsStore.load(this).values
        }

        // ⑧-补 现在能不能真的建出顶层窗口（两条通路任一）。
        //
        // 判据必须与 UIService.showOverlay 和上面的启动判定一致，否则会出现
        // "记了 last_page、结果窗口根本没建"的脏便条。
        // 读的是存储缓存（load 命中缓存，不重复 IO）。
        fun topWindowBuildable(): Boolean {
            val values = SettingsStore.load(this).values

            return Settings.canDrawOverlays(this) ||
                (values.a11yTopWindow && A11yTopWindow.isEnabled(this))
        }

        // ⑧ 设置变更统一交给 UIService 落盘；
        //    服务还没起来（首次启动的极短窗口）时退化为直接写文件，保证这次修改不丢
        val changeSink: (SettingKey, Any) -> Unit = { key, value ->
            // [THEME] 主题先本地生效，再交给服务落盘：
            // 改主题是"立刻看得见"的操作，不该等 Service 起来、也不该等一次写盘。
            // 写的是同一个进程级状态（ThemeState），浮窗里的界面会跟着一起变。
            if (key == SettingKey.APP_THEME) {
                ThemeState.mode.value = normalizeThemeMode(value as? String)
            }

            if (key == SettingKey.APP_COLOR) {
                ThemeState.color.value = normalizeThemeColor(value as? String)
            }

            if (key == SettingKey.TABLE_ACCENT_COLOR) {
                ThemeState.tableAccentColor.value = value as? Boolean ?: false
            }

            // [OVERLAY-v1] 打开"置于顶层"的那一刻，先把用户所在页记下来：
            // 软重启后浮窗就用这一页当首屏（一次性记录，见 SettingKey.LAST_PAGE）。
            // 只在 true 时记：取消勾选 / 关闭置顶不写，免得留下无用记录。
            //
            // 而且必须"真能建出顶层窗口"才记：两条通路都不满足时这次勾选不会生效
            // （存储层会把置顶改回 false），此时再留一条 last_page 就变成脏便条，
            // 下次普通启动会莫名其妙停在这一页。
            if (key == SettingKey.WINDOW_ALWAYS_ON_TOP && value == true && topWindowBuildable()) {
                SettingsStore.update(this, SettingKey.LAST_PAGE, currentPageName)
            }

            val service = UIService.instanceOrNull()

            if (service != null) {
                service.onSettingChanged(key, value)
            } else {
                SettingsStore.update(this, key, value)
            }
        }

        // ⑨ 装配 Compose 界面：TaskManagerTheme 负责配色（跟随系统 / 动态取色），
        //    其下承载 MainPage()，内部自行分发各页面。
        //    主题状态是进程级共享的（ThemeState），设置页改主题时这里会自动重组，
        //    不需要重启应用，浮窗那侧也同步变色。
        //
        // 在这之前先按当前方向摆好系统栏：本 Activity 没声明 configChanges，
        // 旋转会重建它，所以这条在 onCreate 里执行一次就覆盖了每次进横屏的场景，
        // 而且早于 setContent，栏在首帧前已经藏好。
        applyLandscapeImmersive()

        // 首帧前已经摆好；窗口尺寸落定后再确认一次，覆盖旋转重建的边界情况
        window.decorView.post { applyLandscapeImmersive() }

        // 旋转后根视图一定会有一次 layout：用它兜住"onResume 比配置更新更早"的时机差。
        // 只在方向真的发生变化时重做一次，避免 show/hide 引起的 layout 反复触发。
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->

            val landscapeNow = isLandscapeNow()

            if (landscapeNow != lastAppliedLandscape) {
                window.decorView.post { applyLandscapeImmersive() }
            }
        }

        setContent {
            TaskManagerTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainPage(
                        initialPage = startPage,
                        settingsProvider = settingsProvider,
                        onSettingChanged = changeSink,
                        onPageChanged = { page ->
                            currentPageName = page

                            // 静态字段先在本地记下，服务没起来也不会丢（服务会来"拉"）
                            currentPage = page

                            // 普通界面的离开页存档：通知点击重建 Activity 时用它回到原位。
                            // 与 LAST_PAGE 分开，不参与浮窗的一次性回原位逻辑。
                            uiStatePrefs.edit()
                                .putString(KEY_LAST_ACTIVE_PAGE, page)
                                .apply()

                            // 刷新调度只服务前台页：切页要立刻告诉服务，否则它会继续替上一页拉数据
                            UIService.instanceOrNull()?.setActivePage(page)
                        }
                    )
                }
            }
        }

        // ⑩ Android 13+ 通知权限：界面已经上屏后再问，避免首帧被系统弹窗打断。
        //    前台服务不靠这条权限活着，用户拒绝也只是通知栏里看不到常驻指标。
        requestNotificationPermissionIfNeeded()
    }

    /**
     * 只在 Android 13+ 且尚未授权时请求一次 POST_NOTIFICATIONS。
     *
     * 已授权 / 用户此前选过“不再询问”时系统会直接返回，不会反复骚扰；
     * 这里不解释、不阻断，也不把结果写进设置——权限的最终状态永远由系统决定。
     */
    private fun requestNotificationPermissionIfNeeded() {

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

// ============================================================
// Navigation Definition
// ============================================================

/**
 * 任务管理器的全部功能页面。
 *
 * 新增页面时必须同步修改下面四处，否则页面无法显示：
 * 1. navigationTitle() —— 页面标题
 * 2. XxxPageState      —— 页面自报的实现状态（写在该页的文件顶部）
 * 3. isPageSupported() —— 设备能力判定
 * 4. PageContent()     —— 页面分发
 */
private enum class TaskPage {
    Processes,
    Performance,
    AppHistory,
    StartupApps,
    Users,
    Details,
    Services,
    Debug,
    Settings
}

/** 导航中的一项：目标页面、标题、副标题与图标。 */
private data class NavigationItem(
    val page: TaskPage,
    val title: String,
    val description: String,
    val icon: ImageVector
)

/** 主功能页面列表（设置页单独定义，固定放在导航栏底部）。 */
private val primaryNavigationItems = listOf(
    NavigationItem(
        TaskPage.Processes,
        AppStrings.s(R.string.main_processes),
        AppStrings.s(R.string.main_view_processes),
        Icons.Default.Apps
    ),
    NavigationItem(
        TaskPage.Performance,
        AppStrings.s(R.string.main_performance),
        AppStrings.s(R.string.main_perf_desc),
        Icons.Default.BarChart
    ),
    NavigationItem(
        TaskPage.AppHistory,
        AppStrings.s(R.string.main_app_history),
        AppStrings.s(R.string.main_app_history_desc),
        Icons.Default.History
    ),
    NavigationItem(
        TaskPage.StartupApps,
        AppStrings.s(R.string.main_startup),
        AppStrings.s(R.string.main_startup_desc),
        Icons.Default.PlayArrow
    ),
    NavigationItem(
        TaskPage.Users,
        AppStrings.s(R.string.main_users),
        AppStrings.s(R.string.main_users_desc),
        Icons.Default.SupervisorAccount
    ),
    NavigationItem(
        TaskPage.Details,
        AppStrings.s(R.string.details_title),
        AppStrings.s(R.string.main_details_desc),
        Icons.Default.Info
    ),
    NavigationItem(
        TaskPage.Services,
        AppStrings.s(R.string.main_services),
        AppStrings.s(R.string.main_services_desc),
        Icons.Default.Storage
    ),
    NavigationItem(
        TaskPage.Debug,
        AppStrings.s(R.string.main_debug),
        AppStrings.s(R.string.main_debug_desc),
        Icons.Default.BugReport
    )
)

private val settingsNavigationItem = NavigationItem(
    TaskPage.Settings,
    AppStrings.s(R.string.main_settings),
    AppStrings.s(R.string.main_settings_desc),
    Icons.Default.Settings
)

// ============================================================
// Start Page Resolution
// ============================================================

/**
 * 把设置里的"默认起始页"解析成导航枚举。
 *
 * 比较用的是 [SettingsCatalog] 里的**内部标识**（PAGE_PERFORMANCE 等），不是界面文案：
 * 起始页是持久化数据，存的一直是标识；界面文案跟着系统语言变，拿它来比会在英文设备上全部落空。
 *
 * 未知名称（配置文件被手改坏）一律回落进程页——一条设置绝不能把应用卡在空白首屏。
 * "调试""设置"作为默认起始页同样非法（存储层 SettingsStore 也会把它修正回进程页并回写文件，
 * 这里是第二道闸，防止有别的调用方绕开存储层传进来一个裸字符串）。
 *
 * @param allowAuxiliaryPages 是否允许"调试""设置"当首屏。
 *        只有"一次性回原位"（last_page）这条路会传 true——那是有明确来处的落点，
 *        用户上一刻就停在那两页里；默认起始页永远传 false。
 * @param debugEntryAvailable 调试入口文件是否存在。调试页作为落点还必须同时满足这一条，
 *        否则文件删了、入口藏了，首屏却还停在调试页。
 */
private fun resolveStartPage(
    name: String,
    allowAuxiliaryPages: Boolean = false,
    debugEntryAvailable: Boolean = false
): TaskPage {
    return when (name) {
        SettingsCatalog.PAGE_PERFORMANCE -> TaskPage.Performance
        SettingsCatalog.PAGE_APP_HISTORY -> TaskPage.AppHistory
        SettingsCatalog.PAGE_STARTUP -> TaskPage.StartupApps
        SettingsCatalog.PAGE_USERS -> TaskPage.Users
        SettingsCatalog.PAGE_DETAILS -> TaskPage.Details
        SettingsCatalog.PAGE_SERVICES -> TaskPage.Services

        // 调试：作为默认起始页一律非法；"回原位"时还要入口文件仍在，
        // 否则跳回进程页（不能把用户留在一个已经不可见的页面）。
        SettingsCatalog.PAGE_DEBUG ->
            if (allowAuxiliaryPages && debugEntryAvailable) TaskPage.Debug else TaskPage.Processes

        SettingsCatalog.PAGE_SETTINGS ->
            if (allowAuxiliaryPages) TaskPage.Settings else TaskPage.Processes

        else -> TaskPage.Processes
    }
}

// ============================================================
// Page Availability
// ============================================================

/**
 * 汇总每个页面自报的实现状态（页面 -> 状态的一张表）。
 *
 * 状态不在这里判死：真正的值写在各自的页面文件顶部
 * （ProcessPageState / PerformancePageState / …），这里只是把 9 个入口接起来。
 * 这样"某页写完了"只需要改它自己文件里那一行，不用回来动主活动。
 *
 * 新增页面时：TaskPage 加一项 + 这里加一条 + navigationTitle() 加一条，三处对齐。
 */
private fun declaredPageState(page: TaskPage): PageState {
    return when (page) {
        TaskPage.Processes -> ProcessPageState
        TaskPage.Performance -> PerformancePageState
        TaskPage.AppHistory -> ApphistoryPageState
        TaskPage.StartupApps -> StartupAppPageState
        TaskPage.Users -> UsersPageState
        TaskPage.Details -> DetailsPageState
        TaskPage.Services -> ServicesPageState
        TaskPage.Debug -> DebugPageState
        TaskPage.Settings -> SettingsPageState
    }
}

/**
 * 一个页面这一刻到底是什么状态：先看"写没写"，再看"能不能用"。
 *
 * 顺序不能反：
 * 1) 页面自己说 NOT_IMPLEMENTED → 直接就是"不受支持"，不再去做能力探测
 *    （未实现的页谈"缺权限"没有意义，只会误导用户去开权限）；
 * 2) 页面说已实现，但设备能力不足 → UNAVAILABLE（提示与权限有关，文案不同）。
 */
private fun pageStateOf(page: TaskPage): PageState {
    val declared = declaredPageState(page)

    if (declared != PageState.IMPLEMENTED) {
        return declared
    }

    return if (isPageSupported(page)) PageState.IMPLEMENTED else PageState.UNAVAILABLE
}

/**
 * 判断当前设备或系统环境是否支持某个页面（**只管能力，不管实现进度**）。
 *
 * 预留实现接口：
 * 目前所有页面都返回 true，这里后续应改成真实的能力探测，例如：
 * - 进程页 / 服务页 / 用户页：需要 Root 或 Shizuku 已授权（读 ShizukuManager.status）；
 * - 性能页 / 内核内存转储相关：需要读取 /proc 的权限；
 * - 返回 false 时由 PageContent() 渲染 PageUnavailableScreen() 兜底（"页面不可用"）。
 *
 * 注意：一个页面先要"已实现"（PageState.IMPLEMENTED）才会走到这里，
 * 所以这里写 false 的效果是"这页写了，但这台设备用不了"，不是"这页没写"。
 */
private fun isPageSupported(page: TaskPage): Boolean {
    return when (page) {
        TaskPage.Processes,
        TaskPage.Performance,
        TaskPage.AppHistory,
        TaskPage.StartupApps,
        TaskPage.Users,
        TaskPage.Details,
        TaskPage.Services,
        TaskPage.Debug,
        TaskPage.Settings -> true
    }
}

// ============================================================
// Main Window / Navigation Controller
// ============================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
/**
 * 主窗口：按屏幕宽度选择导航形态，并把当前选中的页面交给 PageContent() 渲染。
 *
 * - 宽屏（>= 600dp）：常驻左侧导航栏，可在展开态与图标态之间切换；
 * - 窄屏：抽屉导航 + TopAppBar，抽屉开合由 DrawerState 控制。
 *
 * @param initialPage 首屏页面：MainActivity 按设置里的"默认起始页"解析后传入
 * @param settingsProvider 取"当前设置"的方式：每次进设置页都现取，
 *        保证切页回来看到的不是启动时的旧快照
 * @param onSettingChanged 设置变更回调，MainActivity 已把它接到 UIService 的落盘入口
 */
private fun MainPage(
    initialPage: TaskPage = TaskPage.Processes,
    settingsProvider: () -> SettingsValues = { SettingsApi.defaultValues },
    onSettingChanged: (SettingKey, Any) -> Unit = { _, _ -> },

    /**
     * 当前页变化时上报（参数是稳定 page key，不是界面标题）。
     *
     * 供 MainActivity 记录"切浮窗 / 回普通界面"的落点；默认空实现，
     * 测试或默认调用不受影响。
     */
    onPageChanged: (String) -> Unit = {}
) {
    var selectedPage by rememberSaveable { mutableStateOf(initialPage) }

    // kthreadd 菜单点了「更改内存转储设置」：切到设置页并把「实时内核内存转储」滚到可见处。
    // 一次性标记，设置页滚完就回调清掉，避免下次进设置页又被强行滚动。
    var settingsFocusKernelDump by remember { mutableStateOf(false) }

    val openKernelDumpSettings: () -> Unit = {
        settingsFocusKernelDump = true
        selectedPage = TaskPage.Settings
    }

    val context = LocalContext.current

    // 主界面标题栏里的页面按钮仍然由宿主摆放；状态由各页管理器发布。
    val startupManager = remember { PageManagers.startup() }
    val startupToolbar by startupManager.toolbar.collectAsState()
    val usersManager = remember { PageManagers.users() }
    val usersToolbar by usersManager.toolbar.collectAsState()
    val detailsManager = remember { PageManagers.details() }
    val detailsToolbar by detailsManager.toolbar.collectAsState()
    val servicesManager = remember { PageManagers.services() }
    val servicesToolbar by servicesManager.toolbar.collectAsState()
    val appHistoryManager = remember { PageManagers.appHistory(context) }
    val appHistorySelection by appHistoryManager.selectedPackage.collectAsState()
    val performanceManager = remember { PageManagers.performance(context) }

    // 调试页入口：外部私有目录里的 `files/Debug` 在，才把这一项加进导航。
    // 这是"入口可见性"的唯一判据；页面的数据能力、权限都没有放宽。
    val debugEntryAvailable = rememberDebugEntryAvailable()

    val navigationItems = if (debugEntryAvailable) {
        primaryNavigationItems
    } else {
        primaryNavigationItems.filterNot { it.page == TaskPage.Debug }
    }

    // 文件在应用运行中被删掉时，当前正停在调试页也不能继续留着：
    // 入口已经消失，退回进程页；下次文件出现时入口会自己回来。
    LaunchedEffect(debugEntryAvailable) {

        if (!debugEntryAvailable && selectedPage == TaskPage.Debug) {
            selectedPage = TaskPage.Processes
        }
    }

    // 页标题右侧的搜索框：输入内容随手报到 UIService，页面自己去取（页面不需要知道这个框在哪）。
    // 换页清空：搜索是"当前这一页的过滤条件"，带到另一页上没有意义。
    var searchQuery by rememberSaveable { mutableStateOf("") }

    // 把当前页持续上报给 Activity（首帧也会报一次）。上报的是稳定 page key，不是界面标题：
    // 标题会随系统语言变，UIService 的页名、last_page 存档和搜索词表都用 key。
    LaunchedEffect(selectedPage) {
        onPageChanged(pageSearchKey(selectedPage))

        searchQuery = ""

        UIService.instanceOrNull()?.setPageSearchQuery(pageSearchKey(selectedPage), "")
    }

    // 离开这一页时把它的搜索词清掉；否则回到该页时输入框是空的，页面却还按旧词过滤。
    DisposableEffect(selectedPage) {
        onDispose {
            UIService.instanceOrNull()?.setPageSearchQuery(pageSearchKey(selectedPage), "")
        }
    }

    // MainActivity 的搜索栏清空接口：页面点了「重置筛选器」后，除了清 UIService 里的
    // 过滤词，还要把这里输入框自己的状态清掉，否则页面恢复全量、框里却还留着旧关键字。
    LaunchedEffect(Unit) {
        PageSearchClearBus.clearRequests.collect { pageKey ->
            if (pageKey == pageSearchKey(selectedPage)) {
                searchQuery = ""
                UIService.instanceOrNull()?.setPageSearchQuery(pageKey, "")
            }
        }
    }

    var railExpanded by rememberSaveable { mutableStateOf(false) }

    // 设备详细信息页的开关：只有性能页动作区那一个按钮会把它置 true，
    // 页面自己那颗返回箭头置回 false。它是一整页，不是弹窗。
    var deviceDetailVisible by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // 响应式断点：宽度 >= 600dp 视为宽屏（平板、折叠屏展开、桌面模式）
        val isWide = maxWidth >= 600.dp

        // 图形摘要视图：性能页要求整页只剩图表，导航栏 / 页名行 / 顶栏全部让位。
        // 用 if / else if 而不是在页面内部藏，是因为这三块都在本函数里画，
        // 页面没有能力也不该去动别人的导航。
        val chartSummary = PageManagers.performance(LocalContext.current).summaryActive &&
            selectedPage == TaskPage.Performance

        if (deviceDetailVisible) {

            // 设备详细信息页：整页独显，导航栏 / 页名行 / 顶栏一起让位。
            //
            // 这一支不在 Scaffold 里，拿不到 TopAppBar 那份 inset 边距：targetSdk 已经是
            // edge-to-edge，不自己让位的话标题行会顶到状态栏（用户看到的就是"第一排跑进通知栏"）。
            // 所以整页按 safeDrawing 让开状态栏 / 导航栏 / 刘海。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {

                DeviceDetailPage(
                    onBack = { deviceDetailVisible = false }
                )
            }

        } else if (chartSummary) {

            PageContent(
                selectedPage,
                settingsProvider,
                onSettingChanged,
                onNavigate = { selectedPage = it }
            )

        } else if (isWide) {
            Row(Modifier.fillMaxSize()) {
                WideTaskNavigation(
                    items = navigationItems,
                    selectedPage = selectedPage,
                    expanded = railExpanded,
                    onToggleExpanded = { railExpanded = !railExpanded },
                    onSelectPage = { selectedPage = it }
                )

                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    // 横屏专用的"当前页"指示。
                    //
                    // 为什么只有这里需要：竖屏有 TopAppBar 显示页名，浮窗有自己的标题栏，
                    // 而宽屏这一支既没有标题栏、折叠态的边栏又只留图标，光看图标分不清在哪一页。
                    //
                    // 为什么放在内容区顶部：边栏是同一行里的兄弟元素（不是浮在内容上），
                    // 展开时内容区会被自动挤到右边，所以这行文字永远不会被边栏盖住；
                    // 也不去动边栏本身，它展开后的图标 + 标题保持原样。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = navigationTitle(selectedPage),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        // 搜索框占"页名右边剩下的全部空间"（weight 就是这个意思）
                        if (pageHasSearch(selectedPage)) {
                            Spacer(Modifier.width(12.dp))

                            PageSearchField(
                                query = searchQuery,

                                onQueryChange = { text ->
                                    searchQuery = text

                                    UIService.instanceOrNull()
                                        ?.setPageSearchQuery(pageSearchKey(selectedPage), text)
                                },

                                modifier = Modifier.weight(1f)
                            )

                            if (selectedPage == TaskPage.StartupApps) {

                                Spacer(Modifier.width(4.dp))

                                StartupAppToolbarIcons(
                                    state = startupToolbar,
                                    onAction = startupManager::requestAction
                                )

                                Spacer(Modifier.width(4.dp))

                                StartupOverflowMenu(
                                    hasSelection = startupToolbar.canSearchOnline,

                                    onSearchOnline = {
                                        startupManager.requestAction(
                                            StartupAppToolbarAction.ONLINE_SEARCH
                                        )
                                    }
                                )
                            }

                            if (selectedPage == TaskPage.Services) {

                                Spacer(Modifier.width(4.dp))

                                ServiceToolbarIcons(
                                    state = servicesToolbar,
                                    onAction = servicesManager::requestAction
                                )
                            }

                            if (selectedPage == TaskPage.Users) {

                                Spacer(Modifier.width(4.dp))

                                UsersToolbarIcons(
                                    state = usersToolbar,
                                    onAction = usersManager::requestAction
                                )
                            }

                            if (selectedPage == TaskPage.Details) {

                                Spacer(Modifier.width(4.dp))

                                DetailsToolbarIcons(
                                    state = detailsToolbar,
                                    onAction = detailsManager::requestAction
                                )
                            }

                            if (selectedPage == TaskPage.AppHistory) {

                                Spacer(Modifier.width(4.dp))

                                AppHistoryOverflowMenu(
                                    hasSelection = appHistorySelection != null,

                                    onOpenApp = { appHistoryManager.openSelectedApp() }
                                )
                            }
                        }

                        if (selectedPage == TaskPage.Processes) {

                            Spacer(Modifier.width(8.dp))

                            ProcessToolbarIcons()
                        }

                        if (selectedPage == TaskPage.Performance) {
                            Spacer(Modifier.weight(1f))

                            PerformanceDetailEntry(
                                onOpen = { deviceDetailVisible = true }
                            )

                            PerformanceOverflowMenu(
                                onCopyChart = { performanceManager.requestCopyChart() },

                                onOpenResourceMonitor = { performanceManager.openResourceMonitor() }
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        PageContent(
                            selectedPage,
                            settingsProvider,
                            onSettingChanged,
                            onNavigate = { selectedPage = it },
                            onOpenKernelDumpSettings = openKernelDumpSettings,
                            settingsFocusKernelDump = settingsFocusKernelDump,
                            onKernelDumpFocusConsumed = { settingsFocusKernelDump = false }
                        )
                    }
                }
            }
        } else {
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()

            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ModalDrawerSheet(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(280.dp)
                    ) {
                        CompactTaskNavigation(
                            items = navigationItems,
                            selectedPage = selectedPage,
                            onSelectPage = { page ->
                                selectedPage = page
                                scope.launch { drawerState.close() }
                            }
                        )
                    }
                }
            ) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = navigationTitle(selectedPage),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )

                                    if (pageHasSearch(selectedPage)) {
                                        Spacer(Modifier.width(8.dp))

                                        PageSearchField(
                                            query = searchQuery,

                                            onQueryChange = { text ->
                                                searchQuery = text

                                                UIService.instanceOrNull()
                                                    ?.setPageSearchQuery(pageSearchKey(selectedPage), text)
                                            },

                                            modifier = Modifier.weight(1f)
                                        )

                                        if (selectedPage == TaskPage.StartupApps) {

                                            Spacer(Modifier.width(2.dp))

                                            StartupAppToolbarIcons(
                                                state = startupToolbar,
                                                onAction = startupManager::requestAction
                                            )
                                        }

                                        if (selectedPage == TaskPage.Services) {

                                            Spacer(Modifier.width(2.dp))

                                            ServiceToolbarIcons(
                                                state = servicesToolbar,
                                                onAction = servicesManager::requestAction
                                            )
                                        }

                                        if (selectedPage == TaskPage.Users) {

                                            Spacer(Modifier.width(2.dp))

                                            UsersToolbarIcons(
                                                state = usersToolbar,
                                                onAction = usersManager::requestAction
                                            )
                                        }

                                        if (selectedPage == TaskPage.Details) {

                                            Spacer(Modifier.width(2.dp))

                                            DetailsToolbarIcons(
                                                state = detailsToolbar,
                                                onAction = detailsManager::requestAction
                                            )
                                        }
                                    }
                                }
                            },
                            navigationIcon = {
                                IconButton(
                                    onClick = {
                                        scope.launch { drawerState.open() }
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Menu,
                                        contentDescription = AppStrings.s(R.string.main_open_menu)
                                    )
                                }
                            },
                            actions = {
                                if (selectedPage == TaskPage.Processes) {
                                    ProcessToolbarIcons()
                                }

                                if (selectedPage == TaskPage.Performance) {

                                    PerformanceDetailEntry(
                                        onOpen = { deviceDetailVisible = true }
                                    )

                                    PerformanceOverflowMenu(
                                        onCopyChart = { performanceManager.requestCopyChart() },

                                        onOpenResourceMonitor = { performanceManager.openResourceMonitor() }
                                    )
                                }

                                if (selectedPage == TaskPage.AppHistory) {

                                    AppHistoryOverflowMenu(
                                        hasSelection = appHistorySelection != null,

                                        onOpenApp = { appHistoryManager.openSelectedApp() }
                                    )
                                }

                                if (selectedPage == TaskPage.StartupApps) {

                                    StartupOverflowMenu(
                                        hasSelection = startupToolbar.canSearchOnline,

                                        onSearchOnline = {
                                            startupManager.requestAction(
                                                StartupAppToolbarAction.ONLINE_SEARCH
                                            )
                                        }
                                    )
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        PageContent(
                            selectedPage,
                            settingsProvider,
                            onSettingChanged,
                            onNavigate = { selectedPage = it },
                            onOpenKernelDumpSettings = openKernelDumpSettings,
                            settingsFocusKernelDump = settingsFocusKernelDump,
                            onKernelDumpFocusConsumed = { settingsFocusKernelDump = false }
                        )
                    }
                }
            }
        }
    }
}

// ============================================================
// Wide Navigation Rail
// ============================================================

@Composable
/** 宽屏侧边导航栏：在 240dp 展开态与 80dp 图标态之间做宽度动画切换。 */
private fun WideTaskNavigation(
    items: List<NavigationItem>,
    selectedPage: TaskPage,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelectPage: (TaskPage) -> Unit
) {
    val railWidth by animateDpAsState(
        targetValue = if (expanded) 240.dp else 80.dp,
        label = "navigationRailWidth"
    )

    Surface(
        modifier = Modifier
            .fillMaxHeight()
            .width(railWidth)
            .animateContentSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (expanded) 12.dp else 8.dp),
            horizontalAlignment = if (expanded) {
                Alignment.Start
            } else {
                Alignment.CenterHorizontally
            }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (expanded) {
                    Arrangement.Start
                } else {
                    Arrangement.Center
                }
            ) {
                IconButton(onClick = onToggleExpanded) {
                    Icon(
                        imageVector = Icons.Default.Menu,
                        contentDescription = if (expanded) AppStrings.s(R.string.main_collapse_menu) else AppStrings.s(R.string.main_expand_menu)
                    )
                }

                if (expanded) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = AppStrings.s(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = if (expanded) {
                    Alignment.Start
                } else {
                    Alignment.CenterHorizontally
                }
            ) {
                items.forEach { item ->
                    RailDestination(
                        item = item,
                        selected = selectedPage == item.page,
                        expanded = expanded,
                        onClick = { onSelectPage(item.page) }
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )

            RailDestination(
                item = settingsNavigationItem,
                selected = selectedPage == TaskPage.Settings,
                expanded = expanded,
                onClick = { onSelectPage(TaskPage.Settings) }
            )

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
/** 单个导航目的地：展开态渲染带文字的抽屉项，折叠态渲染纯图标项。 */
private fun RailDestination(
    item: NavigationItem,
    selected: Boolean,
    expanded: Boolean,
    onClick: () -> Unit
) {
    if (expanded) {
        NavigationDrawerItem(
            selected = selected,
            onClick = onClick,
            icon = {
                Icon(
                    imageVector = item.icon,
                    contentDescription = null
                )
            },
            label = {
                Text(
                    text = item.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
        )
    } else {
        NavigationRailItem(
            selected = selected,
            onClick = onClick,
            icon = {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.title
                )
            },
            label = null,
            alwaysShowLabel = false
        )
    }
}

// ============================================================
// Compact Navigation Drawer
// ============================================================

@Composable
/** 窄屏抽屉内的导航列表（导航项与宽屏共用同一份列表，保证两套布局一致）。 */
private fun CompactTaskNavigation(
    items: List<NavigationItem>,
    selectedPage: TaskPage,
    onSelectPage: (TaskPage) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp)
    ) {
        Text(
            text = AppStrings.s(R.string.app_name),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(
                start = 16.dp,
                top = 28.dp,
                bottom = 20.dp
            )
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            items.forEach { item ->
                NavigationDrawerItem(
                    selected = selectedPage == item.page,
                    onClick = { onSelectPage(item.page) },
                    icon = {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null
                        )
                    },
                    label = { Text(item.title) },
                    modifier = Modifier.padding(vertical = 2.dp)
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant
        )

        NavigationDrawerItem(
            selected = selectedPage == TaskPage.Settings,
            onClick = { onSelectPage(TaskPage.Settings) },
            icon = {
                Icon(
                    imageVector = settingsNavigationItem.icon,
                    contentDescription = null
                )
            },
            label = { Text(settingsNavigationItem.title) },
            modifier = Modifier.padding(vertical = 2.dp)
        )

        Spacer(Modifier.height(12.dp))
    }
}

/** 页面 -> 顶部标题栏文案的映射。 */
private fun navigationTitle(page: TaskPage): String {
    return when (page) {
        TaskPage.Processes -> AppStrings.s(R.string.main_processes)
        TaskPage.Performance -> AppStrings.s(R.string.main_performance)
        TaskPage.AppHistory -> AppStrings.s(R.string.main_app_history)
        TaskPage.StartupApps -> AppStrings.s(R.string.main_startup)
        TaskPage.Users -> AppStrings.s(R.string.main_users)
        TaskPage.Details -> AppStrings.s(R.string.details_title)
        TaskPage.Services -> AppStrings.s(R.string.main_services)
        TaskPage.Debug -> AppStrings.s(R.string.main_debug)
        TaskPage.Settings -> AppStrings.s(R.string.main_settings)
    }
}

private fun pageSearchKey(page: TaskPage): String = when (page) {
    TaskPage.Processes -> PageSearchKeys.PROCESSES
    TaskPage.Performance -> PageSearchKeys.PERFORMANCE
    TaskPage.AppHistory -> PageSearchKeys.APP_HISTORY
    TaskPage.StartupApps -> PageSearchKeys.STARTUP
    TaskPage.Users -> PageSearchKeys.USERS
    TaskPage.Details -> PageSearchKeys.DETAILS
    TaskPage.Services -> PageSearchKeys.SERVICES
    TaskPage.Debug -> PageSearchKeys.DEBUG
    TaskPage.Settings -> PageSearchKeys.SETTINGS
}

/**
 * 这一页要不要显示标题右侧的搜索框。
 *
 * 只给真正做了过滤的列表页：进程 / 应用历史 / 启动应用 / 用户 / 详细信息 / 服务。
 * 设置、调试页不是可搜的进程数据；给它们画一个搜不出东西的框只会让人以为坏了。
 */
private fun pageHasSearch(page: TaskPage): Boolean = page == TaskPage.Processes ||
    page == TaskPage.AppHistory ||
    page == TaskPage.StartupApps ||
    page == TaskPage.Users ||
    page == TaskPage.Details ||
    page == TaskPage.Services

/**
 * 页标题右侧的搜索框（36dp 高的一条，不占一整行）。
 *
 * 只负责"收字 + 报字"：输入内容通过 [UIService.setPageSearchQuery] 交给服务，
 * 页面自己去取（[IPageSearchApi.pageSearchQuery]），这里不碰任何过滤逻辑。
 *
 * 空的时候把提示文本画在输入层下面（不是输入内容，点进去就消失）。
 */
@Composable
private fun PageSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.height(36.dp),

        shape = RoundedCornerShape(18.dp),

        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),

            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Search,

                contentDescription = null,

                modifier = Modifier.size(18.dp),

                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.width(6.dp))

            Box(
                modifier = Modifier.weight(1f)
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = AppStrings.s(R.string.main_search_hint),

                        style = MaterialTheme.typography.bodySmall,

                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),

                        maxLines = 1,

                        overflow = TextOverflow.Ellipsis
                    )
                }

                BasicTextField(
                    value = query,

                    onValueChange = onQueryChange,

                    singleLine = true,

                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),

                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),

                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 有内容才给"清空"，空着的时候不占位置
            if (query.isNotEmpty()) {
                Spacer(Modifier.width(4.dp))

                Icon(
                    imageVector = Icons.Default.Clear,

                    contentDescription = AppStrings.s(R.string.main_clear_search),

                    modifier = Modifier
                        .size(18.dp)
                        .clickable { onQueryChange("") },

                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ============================================================
// Page Dispatcher
// ============================================================

@Composable
/**
 * 页面分发器：把当前选中的 TaskPage 渲染成对应的 Composable。
 *
 * 说明：这里只做路由，不取数据。页面要数据找 UIService（IUIServiceApi / IPageDataApi），
 * 不要在这里、也不要在页面里直接碰 AndroidService / LinuxService。
 *
 * 入口先过一道"状态闸"（pageStateOf）：
 * - NOT_IMPLEMENTED → 只画AppStrings.s(R.string.main_page_unsupported)占位，**不进入页面**（页面体不会被组合）；
 * - UNAVAILABLE     → 画"页面不可用"（这台设备 / 权限环境用不了）；
 * - IMPLEMENTED     → 才会进下面的 when。
 *
 * @param settingsProvider 取当前设置的方式（目前只有设置页用，作为 initialValues）
 * @param onSettingChanged 设置变更回调（透传给设置页）
 */
private fun PageContent(
    page: TaskPage,
    settingsProvider: () -> SettingsValues,
    onSettingChanged: (SettingKey, Any) -> Unit,
    onNavigate: (TaskPage) -> Unit,
    onOpenKernelDumpSettings: () -> Unit = {},
    settingsFocusKernelDump: Boolean = false,
    onKernelDumpFocusConsumed: () -> Unit = {}
) {
    when (pageStateOf(page)) {
        PageState.NOT_IMPLEMENTED -> {
            UnsupportedPageScreen()

            return
        }

        PageState.UNAVAILABLE -> {
            PageUnavailableScreen(
                title = navigationTitle(page),
                description = AppStrings.s(R.string.main_page_unsupported_desc)
            )

            return
        }

        // 已实现：继续往下渲染真实页面
        PageState.IMPLEMENTED -> Unit
    }

    // 从别的页跳详细信息页的统一入口：
    // 先清掉详细页上次留下的搜索过滤，再把范围切到「全部进程」，
    // 然后记录 pid / startTicks / 进程名，最后请求一次刷新。
    // 顺序不能反：搜索过滤或旧范围（系统进程/用户进程）都可能让目标行根本不在表里。
    val openDetailsFromOtherPage: (Int, Long, String?) -> Unit = { pid, startTicks, name ->

        UIService.instanceOrNull()?.let { api ->

            // 搜索过滤在 UIService 里，换页虽然也会清，但这里先清一次，
            // 保证详情页首帧就按"无过滤"渲染，不会短暂找不到目标。
            api.setPageSearchQuery(pageSearchKey(TaskPage.Details), "")

            api.setDetailProcessScope(ProcessScope.ALL)

            api.selectDetailRow(pid, startTicks, name)

            api.refreshDetailNow()
        }

        onNavigate(TaskPage.Details)
    }

    when (page) {
        TaskPage.Processes -> ProcessScreen(
            minimizeWhenInUse = settingsProvider().minimizeWhenInUse,
            onOpenDetails = openDetailsFromOtherPage,
            onOpenKernelDumpSettings = onOpenKernelDumpSettings
        )
        TaskPage.Performance -> PerformanceScreen()
        TaskPage.AppHistory -> ApphistoryScreen(
            showAllProcessHistory = settingsProvider().showAllProcessHistory
        )
        TaskPage.StartupApps -> StartupAppScreen()
        TaskPage.Users -> UsersScreen(
            showFullAccountName = settingsProvider().showFullAccountName,
            onOpenDetails = openDetailsFromOtherPage
        )
        TaskPage.Details -> DetailsScreen(
            onOpenKernelDumpSettings = onOpenKernelDumpSettings
        )
        TaskPage.Services -> ServicesScreen(
            onOpenDetails = openDetailsFromOtherPage
        )
        TaskPage.Debug -> DebugScreen()
        TaskPage.Settings -> SettingsScreen(
            initialValues = settingsProvider(),
            onSettingChanged = onSettingChanged,
            focusKernelDump = settingsFocusKernelDump,
            onFocusKernelDumpConsumed = onKernelDumpFocusConsumed
        )
    }
}

// ============================================================
// Page Placeholders（不支持 / 不可用）
// ============================================================

/**
 * AppStrings.s(R.string.main_page_unsupported)占位（页面还没写）。
 *
 * 版式按需求定死：**报错图标在上、横向居中，文字在图标下面**，不加标题、不加副标题——
 * 用户切到没写完的页时，只需要看到一件事：这一页现在用不了，不是坏了。
 *
 * 与 PageUnavailableScreen 的区别：
 * - 本页 = 功能还没做（写代码就能解决）；
 * - PageUnavailableScreen = 功能做了但这台设备缺权限（用户能解决）。
 */
@Composable
private fun UnsupportedPageScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),

        verticalArrangement = Arrangement.Center,

        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Icon(
            imageVector = Icons.Default.Error,

            contentDescription = null,

            modifier = Modifier.size(64.dp),

            tint = MaterialTheme.colorScheme.error
        )

        Spacer(
            modifier = Modifier.height(16.dp)
        )

        Text(
            text = AppStrings.s(R.string.main_page_unsupported),

            style = MaterialTheme.typography.titleMedium,

            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
/** 能力不足时的兜底页面（例如缺少 Root / Shizuku 权限，或系统接口不可用）。 */
private fun PageUnavailableScreen(
    title: String,
    description: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.outline
        )

        Spacer(Modifier.height(16.dp))

        Text(
            text = AppStrings.s(R.string.main_page_unavailable, title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

