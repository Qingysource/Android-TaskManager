package com.android.taskmanager

import android.os.Process
import java.io.File

/**
 * 本应用主进程的身份记录。
 *
 * 为什么需要它：Linux 后端以 shell（uid 2000）运行时，对应用自身 uid 的进程
 * 发 SIGKILL 会被内核以 EPERM 拒绝。遇到“结束的是自己”这种情况，不能只给
 * 用户报一句权限不足，而要认出目标就是本进程，改走应用内主动退出。
 *
 * PID 在进程存活期间不会复用，但 [startTicks] 仍然一起记录：结束请求本来就带
 * pid + 启动时刻双确认，这里用同一口径判断，避免理论上把旧记录当成新进程。
 */
object SelfProcessIdentity {

    /** 本应用主进程 PID（整个应用只有一个进程，服务也在这里）。 */
    val pid: Int = Process.myPid()

    /** 本进程的 /proc/self/stat 第 22 列（开机后的时钟滴答数）；读不到为 -1。 */
    val startTicks: Long = readStartTicks()

    /**
     * 结束目标是不是本进程。
     *
     * startTicks 缺失（-1）时只按 PID 判断：目标 PID 等于当前存活进程的 PID，
     * 就已经足够确定是自己；启动时刻只用来加一道防“旧 PID”的保险。
     */
    fun isSelf(targetPid: Int, targetStartTicks: Long): Boolean {

        if (targetPid != pid) return false

        val recorded = startTicks

        if (targetStartTicks < 0L || recorded < 0L) return true

        return targetStartTicks == recorded
    }

    private fun readStartTicks(): Long = runCatching {

        val stat = File("/proc/self/stat").readText()

        // comm 字段可能带空格和括号，必须从最后一个 ')' 之后切；
        // 之后第 1 项是 state（总第 3 列），starttime 是总第 22 列。
        val close = stat.lastIndexOf(')')

        if (close < 0) return@runCatching -1L

        val afterComm = stat.substring(close + 1).trim()
        val fields = afterComm.split(Regex("\\s+"))

        fields[19].toLong()
    }.getOrDefault(-1L)
}
