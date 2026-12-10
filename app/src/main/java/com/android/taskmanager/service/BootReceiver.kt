package com.android.taskmanager.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

import com.android.taskmanager.MainActivity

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
            Log.i(TAG, "BOOT_COMPLETED：开机自启动已关闭，不启动服务；稍后结束空闲进程")

            // 不能在 onReceive 里立刻 killProcess：
            // 广播还没标记为 delivered，进程一死，系统会认为投递失败并反复重投，
            // 下一次用户点图标启动 MainActivity 时，这个待投递的 BOOT_COMPLETED
            // 又会进来把刚启动的进程杀掉——表现就是灰屏、反复重启。
            //
            // 先让 onReceive 正常返回（广播完成），再延迟检查：
            // - 用户已经打开主界面，或者 UIService 已经起来 -> 不杀；
            // - 仍然是纯开机拉起的空闲进程 -> 杀掉，避免系统缓存占用。
            Handler(Looper.getMainLooper()).postDelayed({
                if (MainActivity.isResumed || UIService.instanceOrNull() != null) {
                    Log.i(TAG, "开机自启动关闭：检测到界面/服务已启动，跳过结束进程")
                    return@postDelayed
                }

                Log.i(TAG, "开机自启动关闭：结束空闲进程")
                android.os.Process.killProcess(android.os.Process.myPid())
            }, 3000L)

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
