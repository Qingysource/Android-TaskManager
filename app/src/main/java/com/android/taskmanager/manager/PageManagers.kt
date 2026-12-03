package com.android.taskmanager.manager

import android.content.Context

import com.android.taskmanager.service.UIService

/**
 * 页面管理器注册表 —— Screen 拿页面管理器的唯一入口。
 *
 * 生命周期：管理器是**进程级**的（不是跟随某个 Activity 的），因为它们的私有数据
 * （历史点、列布局、用户选择）必须活过横竖屏切换、浮窗、切页，甚至活过 UIService 重建。
 *
 * 谁创建：第一次有人要它时懒创建（Screen 或 UIService 都行），
 *        构造只依赖 applicationContext，不依赖服务是否已经起来。
 * 谁接服务：UIService.onCreate 调 [attach]，目前只有 PerformanceManager 订阅性能帧；
 *          其余管理器只保存页面交互状态，暂不订阅快照。UIService.onDestroy 调 [detach]，
 *          只摘订阅，数据留在管理器里。
 *
 * 这一层不持有任何 Compose 布局、不 import 任何 Screen 文件 ——
 * 依赖方向永远是 Screen -> Manager -> UIService，反过来不存在。
 */
object PageManagers {

    @Volatile
    private var performance: PerformanceManager? = null

    @Volatile
    private var startup: StartupAppManager? = null

    @Volatile
    private var services: ServicesManager? = null

    @Volatile
    private var appHistory: AppHistoryManager? = null

    @Volatile
    private var users: UsersManager? = null

    @Volatile
    private var details: DetailsManager? = null

    /** 性能页管理器（懒创建，幂等）。 */
    fun performance(context: Context): PerformanceManager =
        performance ?: synchronized(this) {

            performance ?: PerformanceManager(context.applicationContext).also { performance = it }
        }

    /** 启动应用页管理器：宿主图标与页面处理逻辑之间的唯一通道。 */
    fun startup(): StartupAppManager =
        startup ?: synchronized(this) {

            startup ?: StartupAppManager().also { startup = it }
        }

    /** 服务页管理器：启动 / 停止 / 重启三个图标与页面处理逻辑之间的通道。 */
    fun services(): ServicesManager =
        services ?: synchronized(this) {

            services ?: ServicesManager().also { services = it }
        }

    /**
     * 应用历史记录页管理器：页面选中行与宿主右上角“打开应用”菜单共用同一份状态。
     * 离开页面前由页面清空选中，所以重新进入时菜单项默认是禁用态。
     */
    fun appHistory(context: Context): AppHistoryManager =
        appHistory ?: synchronized(this) {

            appHistory ?: AppHistoryManager(context.applicationContext).also { appHistory = it }
        }

    /** 用户页管理器：断开连接 / 管理账户 / 更多菜单三项与页面选中行之间的通道。 */
    fun users(): UsersManager =
        users ?: synchronized(this) {

            users ?: UsersManager().also { users = it }
        }

    /** 详细信息页管理器：结束任务 / 更多菜单两项与当前选中进程之间的通道。 */
    fun details(): DetailsManager =
        details ?: synchronized(this) {

            details ?: DetailsManager().also { details = it }
        }

    /** UIService 创建时调用：把全局快照的订阅接上。 */
    internal fun attach(service: UIService) {
        performance(service).attach(service)

        // 目前只有 PerformanceManager 订阅性能帧；详细信息 / 进程 / 用户 / 启动应用
        // 等管理器只持有页面交互状态，没有私有快照要订阅，所以不建空壳对象。
        // 将来谁需要订阅，就在这里补自己的 attach。
    }

    /** UIService 销毁时调用：只摘订阅，不丢已经积累的数据。 */
    internal fun detach(service: UIService) {
        performance?.detach(service)
    }
}
