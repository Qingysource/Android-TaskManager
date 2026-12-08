package com.android.taskmanager.manager

import android.content.Context
import android.content.Intent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 应用历史记录页的行选择状态与“打开应用”动作。
 *
 * 为什么放在进程级管理器：右上角菜单按钮画在 MainActivity 的页名行 / TopAppBar 里，
 * 而被选中的应用属于页面。宿主和页面必须看同一份选中包名，否则菜单里的
 * “打开应用”会不知道该启动谁。选中包名在离开页面时清空，重新进页时默认没有可选目标。
 *
 * 启动逻辑与长按行里的「切换到(T)」完全共用 [openApp]，保证两处行为一致。
 */
class AppHistoryManager(private val appContext: Context) {

    private val _selectedPackage = MutableStateFlow<String?>(null)

    val selectedPackage: StateFlow<String?> = _selectedPackage.asStateFlow()

    /** 单击行：只替换选中项；再次单击同一行不会取消选择。 */
    fun select(packageName: String) {
        _selectedPackage.value = packageName
    }

    fun clearSelection() {
        _selectedPackage.value = null
    }

    /** 菜单里的“打开应用”：没有选中行时什么也不做（菜单项本身应是禁用态）。 */
    fun openSelectedApp() {
        _selectedPackage.value?.let(::openApp)
    }

    /**
     * 与长按行「切换到(T)」同一个实现：直接拉起该包的活动页。
     *
     * @return 是否成功发出启动请求；进程页据此决定要不要执行「使用时最小化」，
     *         避免目标应用没拉起来却先把本应用藏了。
     */
    fun openApp(packageName: String): Boolean {

        val launchIntent = runCatching {
            appContext.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: runCatching {
            appContext.packageManager.getLeanbackLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return false

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )

        return runCatching { appContext.startActivity(launchIntent) }.isSuccess
    }
}
