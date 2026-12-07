/**
 * 调试页入口开关。
 *
 * 默认不显示调试页：只有应用外部私有目录下存在一个**文件名正好是 `Debug`、
 * 没有扩展名**的普通文件时，调试页入口才出现。
 *
 * 完整路径：
 * `/storage/emulated/0/Android/data/com.android.taskmanager/files/Debug`
 *
 * 用 getExternalFilesDir(null) 而不是硬编码 /storage/emulated/0：多用户、工作资料
 * 或外置存储挂载点不同的时候，应用自己的外部私有目录仍然能被正确解析。
 *
 * 文件只看“存在且是普通文件”，不看内容、不看大小——它的作用只是把入口放出来，
 * 不是存配置。删除这个文件，入口随即消失；已经停在调试页的界面会退回进程页。
 *
 * 这个开关被 MainActivity 与浮窗两处入口共用，属于应用级访问控制，不属于
 * DebugScreen 的界面状态，因此放在 manager 层；DebugScreen 只负责页面内容。
 */
package com.android.taskmanager.manager

import android.content.Context

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

import androidx.compose.ui.platform.LocalContext

import kotlinx.coroutines.delay

import java.io.File

object DebugManager {

    /** 入口文件：必须是这个名字，且没有后缀。 */
    const val FILE_NAME: String = "Debug"

    /**
     * 调试页入口这一刻能不能显示。
     *
     * 外部存储没挂载（getExternalFilesDir 返回 null）时一律当作不可用，
     * 不能让“拿不到目录”变成“入口默认放出来”。
     */
    fun isAvailable(context: Context): Boolean {

        val filesDir = context.getExternalFilesDir(null) ?: return false

        return File(filesDir, FILE_NAME).isFile
    }
}

/**
 * 界面用的可观察开关：进入页面时先同步算一次，之后每秒复查。
 *
 * 为什么不用一次性 remember：调试文件是外部用 adb 之类放进去 / 删掉的，
 * 应用这边没有收到任何生命周期回调也应当跟着变；一秒一次 stat 很轻，
 * 而且只在界面还活着的时候跑。
 */
@Composable
fun rememberDebugEntryAvailable(): Boolean {

    val context = LocalContext.current

    var available by remember(context) {
        mutableStateOf(DebugManager.isAvailable(context))
    }

    LaunchedEffect(context) {

        while (true) {

            available = DebugManager.isAvailable(context)

            delay(1000)
        }
    }

    return available
}
