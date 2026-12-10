package com.android.taskmanager.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 开机自启动入口。
 *
 * 只做一件事：收到 BOOT_COMPLETED 后直接拉起 [UIService]，**不启动 MainActivity**。
 * UIService 自己会读取上次保存的身份、自动请求上次的 Shizuku / Root 权限，并在身份链
 * 有结论后拉起 AndroidService / LinuxService 开始采集；整个过程没有界面。
 *
 * 注意：不要在这里 startActivity，否则开机后会弹出主界面，违背“后台启动”的约定。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        // 自启动是用户选项，默认关闭。关闭时连服务都不拉起：
        // 这样不会出现"通知闪一下又退出"的痕迹，也真正符合"只在用户打开界面时运行"。
        val enabled = SettingsStore.load(context).values.autoStart

        if (!enabled) {
            Log.i(TAG, "BOOT_COMPLETED：开机自启动已关闭，直接结束进程（不启动服务）")

            // 接收器返回后系统仍可能把这个进程短暂缓存；这里显式杀掉自己，
            // 比只 return 更彻底，也符合"关闭时完全不占后台"的约定。
            // 开机广播时本进程只承载这个 receiver，没有界面或服务可被误杀。
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }

        val serviceIntent = Intent(context, UIService::class.java)
            .setAction(UIService.ACTION_BACKGROUND_START)

        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(TAG, "BOOT_COMPLETED：已在后台拉起 UIService（不启动界面）")
        } catch (t: Throwable) {
            // 个别系统会拦截开机拉起前台服务；这里只记录，不拉起界面兜底。
            Log.e(TAG, "BOOT_COMPLETED：后台拉起 UIService 失败", t)
        }
    }

    private companion object {
        const val TAG = "TMBoot"
    }
}
