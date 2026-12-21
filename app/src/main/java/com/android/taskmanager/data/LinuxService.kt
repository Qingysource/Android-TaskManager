/**
 * ============================================================
 * Linux 通道：协议契约 + 数据服务（合并在同一文件）
 * ============================================================
 *
 * 为什么把原先独立的协议文件并进来：
 * 这两半本来就是一件事的两面——协议描述"一行文本长什么样"，本服务负责"把这一行
 * 写进管道、再把读回来的一行还原成结构"。拆成两个文件时，改协议要跳到另一个文件，
 * 改收发又要回来对照；字段表 / 转义规则 / 状态码这三处只要有一边漏同步，
 * 表现就是"表格少一行""某个值变成 0""状态码对不上"，而这类错误在真机上极难定位。
 * 现在契约与收发同处一个文件：改协议必然看见收发，改收发必然看见协议。
 * 唯一的"另一半"是 cpp/Backend/main.c，那边的字段表与掩码位序必须与这里逐位一致。
 *
 * 文件结构（两段，别再拆开）：
 *   ① 协议契约：字段位掩码 / 状态码 / 字段状态 / 请求类型 / 控制码 /
 *      进程记录 / 应答包 / 编解码（LinuxProtocol 对象，纯函数，方便单测）
 *   ② LinuxService：ELF 后端的持有者——起停进程、读写管道、pending 配对、
 *      READY 门槛、输出缓存
 *
 * 对外可见的东西没变：类型名、object 名、方法名与语义都与合并前一致，
 * 只是包名随本服务落在 com.android.taskmanager.data。
 */

package com.android.taskmanager.data

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log

import com.android.taskmanager.AppStrings
import com.android.taskmanager.R
import com.android.taskmanager.DetailColumnId
import com.android.taskmanager.ILinuxServiceApi
import com.android.taskmanager.UpstreamIdentityMode
import com.android.taskmanager.service.AdbShellManager
import com.android.taskmanager.service.RootManager
import com.android.taskmanager.service.ShizukuManager

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// ============================================================
// ① 协议契约（TM-PROTO v2）
// ============================================================

// ============================================================

/**
 * Linux 侧字段掩码。
 *
 * 用法（UISvc 构造需求时就是这样拼）：
 * ```
 * val mask = LinuxField.NAME or LinuxField.PID or LinuxField.RSS
 * GetDataFromLinuxSvc(mask)
 * ```
 *
 * 位序与 [DetailColumnId] 的声明顺序**一一对应**（bit0 = name ... bit42 = isolation），
 * 这样"页面要哪几列"能直接翻译成掩码，不需要额外维护一张映射表。
 */
object LinuxField {

    const val NONE = 0L

    const val NAME = 1L shl 0
    const val PACKAGE_NAME = 1L shl 1
    const val PID = 1L shl 2
    const val STATE = 1L shl 3
    const val USER = 1L shl 4
    const val SESSION = 1L shl 5
    const val PGID = 1L shl 6
    const val CGROUP = 1L shl 7
    const val CPU_USAGE = 1L shl 8
    const val CPU_TIME = 1L shl 9
    const val CPU_CYCLES = 1L shl 10
    const val RSS = 1L shl 11
    const val PEAK_RSS = 1L shl 12
    const val RSS_DELTA = 1L shl 13
    const val ACTIVE_PRIVATE_RSS = 1L shl 14
    const val PRIVATE_RSS = 1L shl 15
    const val SHARED_RSS = 1L shl 16
    const val VSS = 1L shl 17
    const val PAGE_FAULTS = 1L shl 18
    const val PAGE_FAULTS_DELTA = 1L shl 19
    const val NICE = 1L shl 20
    const val ANDROID_PRIORITY = 1L shl 21
    const val FD_COUNT = 1L shl 22
    const val THREAD_COUNT = 1L shl 23
    const val IO_READ_COUNT = 1L shl 24
    const val IO_WRITE_COUNT = 1L shl 25
    const val IO_READ_BYTES = 1L shl 26
    const val IO_WRITE_BYTES = 1L shl 27
    const val EXE_PATH = 1L shl 28
    const val CMDLINE = 1L shl 29
    const val SELINUX = 1L shl 30
    const val TARGET_SDK = 1L shl 31
    const val PLATFORM = 1L shl 32
    const val ARCH = 1L shl 33
    const val IS_ADMIN = 1L shl 34
    const val DESCRIPTION = 1L shl 35
    const val NX_PROTECT = 1L shl 36
    const val GPU_USAGE = 1L shl 37
    const val GPU_ENGINE = 1L shl 38
    const val GPU_DEDICATED_MEM = 1L shl 39
    const val GPU_SHARED_MEM = 1L shl 40
    const val CET_PROTECT = 1L shl 41
    const val ISOLATION = 1L shl 42

    /** 全部 43 项（bit0..bit42 全置位）。 */
    const val ALL: Long = (1L shl 43) - 1

    /**
     * 进程页专用掩码：采表格要显示的字段，不拉整份 43 列。
     *
     * pid / start_ticks / uid 是 P 行元数据，不进掩码；
     * Android 的发布者 / 包名 / 应用名由 AndroidService 在本机内存里补。
     * EXE_PATH 是「打开文件位置」的判据：原生进程按它打开真实文件，
     * app_process / 转译壳再据此换成所属应用的 APK；不采它整项只能置灰。
     * GPU / 隔离即使后端暂时回答 UNSUPPORTED，也要把它们带上，
     * 这样以后后端补实现时页面不需要再改请求。
     */
    const val PROCESS_OVERVIEW_MASK: Long =
        NAME + STATE + CPU_USAGE + RSS +
            ANDROID_PRIORITY + IO_READ_BYTES + IO_WRITE_BYTES +
            EXE_PATH + CMDLINE + GPU_USAGE + GPU_ENGINE + ISOLATION

    /** 有效位宽：掩码不能越过这一位（越过就是"另一版协议"，按参数错处理）。 */
    const val BITS = 43

    /**
     * 位序 -> 字段键名（与 [DetailColumnId] 的字符串值完全相同）。
     *
     * 为什么留这张表：解析应答时要反过来查"第 N 位叫什么"；
     * 页面显示、调试页打印也都用它，避免两处各写一份字符串。
     */
    val KEYS: List<String> = listOf(
        DetailColumnId.NAME,
        DetailColumnId.PACKAGE_NAME,
        DetailColumnId.PID,
        DetailColumnId.STATE,
        DetailColumnId.USER,
        DetailColumnId.SESSION,
        DetailColumnId.PGID,
        DetailColumnId.CGROUP,
        DetailColumnId.CPU_USAGE,
        DetailColumnId.CPU_TIME,
        DetailColumnId.CPU_CYCLES,
        DetailColumnId.RSS,
        DetailColumnId.PEAK_RSS,
        DetailColumnId.RSS_DELTA,
        DetailColumnId.ACTIVE_PRIVATE_RSS,
        DetailColumnId.PRIVATE_RSS,
        DetailColumnId.SHARED_RSS,
        DetailColumnId.VSS,
        DetailColumnId.PAGE_FAULTS,
        DetailColumnId.PAGE_FAULTS_DELTA,
        DetailColumnId.NICE,
        DetailColumnId.ANDROID_PRIORITY,
        DetailColumnId.FD_COUNT,
        DetailColumnId.THREAD_COUNT,
        DetailColumnId.IO_READ_COUNT,
        DetailColumnId.IO_WRITE_COUNT,
        DetailColumnId.IO_READ_BYTES,
        DetailColumnId.IO_WRITE_BYTES,
        DetailColumnId.EXE_PATH,
        DetailColumnId.CMDLINE,
        DetailColumnId.SELINUX,
        DetailColumnId.TARGET_SDK,
        DetailColumnId.PLATFORM,
        DetailColumnId.ARCH,
        DetailColumnId.IS_ADMIN,
        DetailColumnId.DESCRIPTION,
        DetailColumnId.NX_PROTECT,
        DetailColumnId.GPU_USAGE,
        DetailColumnId.GPU_ENGINE,
        DetailColumnId.GPU_DEDICATED_MEM,
        DetailColumnId.GPU_SHARED_MEM,
        DetailColumnId.CET_PROTECT,
        DetailColumnId.ISOLATION
    )

    /** 把掩码翻成 `name|pid|rss` 这样的可读串（日志 / 调试页用）。 */
    fun describe(mask: Long): String {
        if (mask == NONE) return "none"
        if (mask == ALL) return "all"

        return KEYS.filterIndexed { bit, _ -> (mask and (1L shl bit)) != 0L }
            .joinToString("|")
    }

    /** 位序 -> 列 id；越界返回 null（解析时遇到服务端多给的位，宁可忽略也不崩）。 */
    fun keyOfBit(bit: Int): String? = KEYS.getOrNull(bit)

    /**
     * 把一列集合（页面要显示的列）翻成掩码。
     *
     * `DetailColumnId` 的字符串与 [KEYS] 同源，所以这里按名字查位序即可。
     */
    fun maskOf(columnIds: Collection<String>): Long {
        var mask = 0L

        for (id in columnIds) {
            val bit = KEYS.indexOf(id)

            if (bit >= 0) mask = mask or (1L shl bit)
        }

        return mask
    }

    /** 这个掩码是否只用了 43 个有效位（多了就是非法参数，服务端与客户端都要拦）。 */
    fun isValid(mask: Long): Boolean = (mask and ALL.inv()) == 0L
}

// ============================================================
// 状态码（应答级 + 字段级）
// ============================================================

/**
 * 应答包头里的 status。
 *
 * 为什么要区分 [ACCEPTED] 与 [OK]：
 * "我收到了、但我还没真做" 和 "已经做完了" 是两件事。
 * 控制类请求只回 [ACCEPTED] 时，界面绝不能显示"操作成功"——那是假回执（见 F-14）。
 * KILL_PROCESS 现在会真发 SIGKILL：成功回 [OK]，信号发不出去回 [INTERNAL]，
 * 具体原因在 `I errno=<n>` 行里。
 */
object LinuxPacketStatus {

    /** 请求已执行且成功。 */
    const val OK = 0

    /** 服务不支持这种请求 / 这个控制码。 */
    const val UNSUPPORTED = 1

    /** 参数错（seq / mask / 控制码 / pid 不合法）。 */
    const val BAD_ARGUMENT = 2

    /** 服务内部错误（采集失败、内存不足等）。 */
    const val INTERNAL = 3

    /** 请求已受理，但动作尚未执行（异步排队 / 当前构建只是回执）。 */
    const val ACCEPTED = 4

    /** 目标进程在动作执行前就已不存在。 */
    const val PROCESS_EXITED = 5

    fun nameOf(status: Int): String = when (status) {
        OK -> "OK"
        UNSUPPORTED -> "UNSUPPORTED"
        BAD_ARGUMENT -> "BAD_ARGUMENT"
        INTERNAL -> "INTERNAL"
        ACCEPTED -> "ACCEPTED"
        PROCESS_EXITED -> "PROCESS_EXITED"
        else -> "UNKNOWN($status)"
    }

    /** 解析出这个 status 是否合法（0..5）。非法值说明包头被写坏了，整包要丢。 */
    fun isValid(status: Int): Boolean = status in OK..PROCESS_EXITED
}

/**
 * 字段级状态：一个统计值"为什么没有数值"。
 *
 * 这些状态不是错误码的另一种写法，它们回答的是"这一格该显示什么"：
 * [UNSUPPORTED] 显示"—（不支持）"，[ACCESS_DENIED] 显示"—（无权限）"，
 * 而真正的 0 才显示 0。把两者混起来（拿 0 顶替）会让用户以为进程真的不用 GPU。
 */
object LinuxFieldStatus {

    /** 取到了有效数值（正常情况，不会出现在 `!` 标记里）。 */
    const val SUCCESS = "SUCCESS"

    /** 当前平台 / 内核 / 驱动没有这个指标（例如没有 perf_event 时的 CPU 周期数）。 */
    const val UNSUPPORTED = "UNSUPPORTED"

    /** 有指标但读不了（SELinux 拦截、非本 uid 的 /proc/[pid]/io 等）。 */
    const val ACCESS_DENIED = "ACCESS_DENIED"


    /** 读失败（解析不了、文件截断）。 */
    const val READ_FAILED = "READ_FAILED"

    /** 只有一次采样，算不出增量 / 比率（CPU 使用率、RSS 增量、缺页增量）。 */
    const val NO_BASELINE = "NO_BASELINE"

    /** 值太长被截断（真实实现里 cmdline / 路径可能超长）。 */
    const val TRUNCATED = "TRUNCATED"

    /** 给界面看的一行说明；未知状态原样返回，便于排查谁加了新状态没登记。 */
    fun describe(status: String): String = when (status) {
        SUCCESS -> AppStrings.s(R.string.health_ok)
        UNSUPPORTED -> AppStrings.s(R.string.data_unsupported)
        ACCESS_DENIED -> AppStrings.s(R.string.health_access_denied)
        READ_FAILED -> AppStrings.s(R.string.health_read_failed)
        NO_BASELINE -> AppStrings.s(R.string.health_no_baseline)
        TRUNCATED -> AppStrings.s(R.string.health_truncated)
        else -> status
    }
}

// ============================================================
// 请求类型 / 控制码
// ============================================================

/**
 * 请求包里 typeCode 的取值（十进制，不是掩码位）。
 *
 * 为什么"查询"与"控制"要分成不同 typeCode：
 * 它们要服务做的是两类事——查询是"把数据读出来"（用 [LinuxField] 掩码描述要哪些），
 * 控制是"让服务做动作"（用 [LinuxControlCode] 描述做什么）。
 * 若都塞进掩码，就会出现"第 30 位既表示 selinux 又表示杀进程"这种混乱。
 */
/**
 * 进程范围筛选（详细信息页左下角那三档）。
 *
 * 筛选在**后端做**：请求里带上范围，应答包只含范围内的行 ——
 * 这样省的不只是渲染，而是"第二轮按需读文件"和"发包本身"两段开销。
 *
 * 判定口径（与 ps / Android Task Manager 一致）：Android 给每个应用分配的 uid
 * 从 10000 起，因此 uid >= 10000 = 用户进程，其余（root / system / daemon）= 系统进程。
 * 服务端只用 stat("/proc/<pid>") 取属主，不读一整页 status。
 */
enum class ProcessScope(val wire: String) {

    ALL("0"),
    USER("1"),
    SYSTEM("2");

    /**
     * 界面上显示的名字。刻意写成现取的属性而不是构造参数：
     * 构造参数会在枚举类首次加载时就把某一种语言的文案定死，之后切语言不会变。
     */
    val label: String
        get() = when (this) {
            ALL -> AppStrings.s(R.string.scope_all_processes)
            USER -> AppStrings.s(R.string.scope_user_processes)
            SYSTEM -> AppStrings.s(R.string.scope_system_processes)
        }

    companion object {

        /** 协议里的十进制数字 -> 范围；不认识的值按"全部"处理（宁可多回，不可少回）。 */
        fun ofWire(text: String?): ProcessScope = when (text?.trim()) {
            USER.wire -> USER
            SYSTEM.wire -> SYSTEM
            else -> ALL
        }
    }
}

object LinuxRequestType {

    /** 查询进程快照：按 mask 描述要哪些字段。 */
    const val QUERY_PROCESS = 1

    /** 查询服务能力：协议版本、字段数、支持的掩码、自身 uid 等，一次性拿全。 */
    const val QUERY_INFO = 2

    /** 控制类：让服务做动作（重启采集、结束某个 pid、优雅退出……）。 */
    const val CONTROL = 3

    /** 心跳：只确认"进程活着、管道没断"。 */
    const val PING = 4

    /**
     * 设备快照：一次抓齐性能页要显示的整机设备（CPU / 内存 / 磁盘 / 网卡 / GPU，
     * 按系统实际存在的类型下发，不是固定几台）。
     *
     * 请求 `REQ <seq> 5 0x0`，没有附加参数。应答里**没有 P 行、全是 I 行**，
     * 所以包头 count 记的是 I 行条数（不是 0）—— 收满 count 条 I 行才算一个完整包。
     */
    const val DEVICE_SNAPSHOT = 5

    /**
     * 设备扩展快照：逐集群 / 逐核心的细粒度数据（当前只有 CPU 这一组）。
     *
     * 与 [DEVICE_SNAPSHOT] 并列，不是它的扩展字段：5 的字段集合与设备实例
     * 已经被性能页锁定，扩展信息要按集群、按核各发一台设备，塞进 5 会改动
     * 既有解析。请求 `REQ <seq> 6 0x0`，应答全是 D/F 行，包头 count 记 D+F 总条数。
     */
    const val DEVICE_EXTENDED_SNAPSHOT = 6

    /**
     * 进程页轻量快照：固定只采 名称 / 状态 / CPU / 内存 / 读写字节 六项。
     *
     * 与 [QUERY_PROCESS] 的区别只在掩码：服务端复用同一套采集与发包，
     * 客户端请求时带 [LinuxField.PROCESS_OVERVIEW_MASK]，不采 43 列完整属性。
     */
    const val PROCESS_OVERVIEW = 7

    /**
     * 网络扩展快照：SSID / 802.11 代际 / 信号 / 无线协商速率等慢字段。
     *
     * 与 [DEVICE_SNAPSHOT] 并列，不参与每帧轮询；只在网络页或网络详细信息页
     * 打开时请求，客户端短期缓存。请求 `REQ <seq> 8 0x0`，应答全是 D/F 行。
     */
    const val DEVICE_NETWORK_DETAIL = 8

    /** 合法范围（解析时用来拒绝未知 typeCode 的脏包）。 */
    val VALID: IntRange = QUERY_PROCESS..DEVICE_NETWORK_DETAIL

    fun nameOf(typeCode: Int): String = when (typeCode) {
        QUERY_PROCESS -> "QUERY_PROCESS"
        QUERY_INFO -> "QUERY_INFO"
        CONTROL -> "CONTROL"
        PING -> "PING"
        DEVICE_SNAPSHOT -> "DEVICE_SNAPSHOT"
        DEVICE_EXTENDED_SNAPSHOT -> "DEVICE_EXTENDED_SNAPSHOT"
        PROCESS_OVERVIEW -> "PROCESS_OVERVIEW"
        DEVICE_NETWORK_DETAIL -> "DEVICE_NETWORK_DETAIL"
        else -> "UNKNOWN($typeCode)"
    }
}

/**
 * 控制类的动作码（`REQ <seq> 3 0x0 <code> [arg]`）。
 *
 * 命名口径：这里用的是"动作"，不是字段，所以不复用 [LinuxField] 的位。
 * 用户最初设想的 `ControlLinuxSvc(PROCESS_TERMINAL | XXX)` 会把两类语义混在
 * 同一个数字里，参数（进程号）也没地方放；这里改成"动作码 + 参数"两个字段。
 */
object LinuxControlCode {

    /** 结束某个进程：arg = pid（预留给"结束进程"功能）。 */
    const val KILL_PROCESS = 1

    /** 重建采集上下文：丢弃缓存、重新探一遍 /proc 能力（arg 为空）。 */
    const val REINIT = 2

    /** 让服务把内部状态吐出来（调试用，arg 为空）。 */
    const val DUMP_STATE = 3

    /** 让服务优雅退出：后端收包后回执，再自己收循环。 */
    const val SHUTDOWN = 4

    /** 结束一整棵进程树：arg = pid, start_ticks（服务端按 ppid 关系自下而上杀）。 */
    const val KILL_TREE = 5

    /** 设置 nice 值：arg = pid, start_ticks, nice（-20..19，需要 CAP_SYS_NICE 才能调高）。 */
    const val SET_PRIORITY = 6

    /** 设置 CPU 亲和性：arg = pid, start_ticks, 掩码（十六进制，第 n 位 = CPU n）。 */
    const val SET_AFFINITY = 7

    /** 读调度状态：arg = pid（nice / 调度策略 / 亲和性 / 线程数）。 */
    const val SCHED_INFO = 8

    /** 读等待链：arg = pid（逐线程 state / wchan / syscall）。 */
    const val WAIT_CHAIN = 9

    /** 写一份精简 native 内存转储：arg = pid, start_ticks, 输出路径。 */
    const val MEM_DUMP = 10

    /** SELinux 模式：arg = get / enforcing / permissive / disabled。 */
    const val SELINUX_MODE = 11

    /** 实时内核转储：arg = mode（1 完整 / 2 内核栈）, 输出路径, flags（bit0 低内存中止 / bit1 捕获用户页面）。 */
    const val KERNEL_DUMP = 12

    /** 合法范围。 */
    val VALID: IntRange = KILL_PROCESS..KERNEL_DUMP

    fun nameOf(code: Int): String = when (code) {
        KILL_PROCESS -> "KILL_PROCESS"
        REINIT -> "REINIT"
        DUMP_STATE -> "DUMP_STATE"
        SHUTDOWN -> "SHUTDOWN"
        KILL_TREE -> "KILL_TREE"
        SET_PRIORITY -> "SET_PRIORITY"
        SET_AFFINITY -> "SET_AFFINITY"
        SCHED_INFO -> "SCHED_INFO"
        WAIT_CHAIN -> "WAIT_CHAIN"
        MEM_DUMP -> "MEM_DUMP"
        SELINUX_MODE -> "SELINUX_MODE"
        KERNEL_DUMP -> "KERNEL_DUMP"
        else -> "UNKNOWN($code)"
    }
}

// ============================================================
// 包结构（服务侧组包 / 客户端解析的共同形状）
// ============================================================

/**
 * 一个进程在包里的样子。
 *
 * @param pid      行首那个 pid（**始终存在**，哪怕请求掩码里没点 PID —— 它是行标识，
 *                 不然"没有 pid 的行"没法归位；这与"PID 列是否显示"是两件事）。
 *                 注意：PID 会被系统复用，同一个 pid 在两次采集之间可能已经是另一个进程，
 *                 所以协议允许 P 行额外带 `start_ticks`（放在 [fields] 里，不占 43 列中的位）。
 * @param fields   字段键 -> 字段值（已解码；键名同 [DetailColumnId]，也可能含协议扩展键）
 * @param statuses 字段键 -> 字段级状态（[LinuxFieldStatus]）；
 *                 出现这个键就说明**这一格没有数值**，界面应显示状态而不是 0
 */
data class LinuxProcessRecord(
    val pid: Int,
    val fields: Map<String, String>,
    val statuses: Map<String, String> = emptyMap()
) {
    /** 有数值才返回；返回 null 表示"没值"（不要拿 0 顶替，见 [statusOf]）。 */
    fun fieldOf(key: String): String? = fields[key]

    /** 这一格为什么没值；null = 正常有值。 */
    fun statusOf(key: String): String? = statuses[key]

    /**
     * 给界面直接显示的一格文本：有值给值，没值给"—（原因）"。
     *
     * 表格里所有"取值"都应走这里，别再用 `fields[key] ?: "0"`——
     * 那正是"把读失败伪装成 0"的来源。
     *
     * 有值时也过一次 [BackendDisplayText]：后端发的是英文状态码（state=R / platform=64 /
     * is_admin=1），本地文案在这里落地，页面永远不直接显示协议码。
     */
    fun displayOf(key: String): String {
        val value = fields[key]

        if (value != null) return BackendDisplayText.processColumnText(key, value)

        val status = statuses[key] ?: return "—"

        return "—（${LinuxFieldStatus.describe(status)}）"
    }

    /**
     * 进程启动时刻（/proc/<pid>/stat 第 22 字段，单位 clock ticks）。
     *
     * PID 会被系统复用，`pid + startTicks` 才是一个进程的稳定身份：
     * 选中、结束进程、与上一轮快照比对都必须带上它。没采到时为 null。
     */
    val startTicks: Long?
        get() = fields[LinuxProtocol.PROC_KEY_START_TICKS]?.toLongOrNull()

    /**
     * 进程属主 uid（P 行的 uid 扩展键，不进 43 列）。
     *
     * 用途是让 Android 侧把进程映射回应用（包名 / targetSdk / 应用描述）。
     * 后端没带上来时为 null —— 这时 Android 侧无法定位应用，只能保留"暂无数据"。
     */
    val uid: Int?
        get() = fields[LinuxProtocol.PROC_KEY_UID]?.toIntOrNull()
}

/**
 * 一台设备在应答包里的样子（typeCode=5：一行 D 头 + 若干 F 字段）。
 *
 * 为什么要按设备建模：一台机器可能有多块磁盘、多个网卡、双路处理器，
 * 平铺成全局字段就没法表达第几块。设备 id 是稳定标识（cpu0 / disk1 …），
 * 同类型多实例靠它区分。
 *
 * @param id       设备标识（与 D 行里的 id 一致）
 * @param type     设备类型（[LinuxProtocol.DEVICE_TYPE_CPU] 等）
 * @param fields   字段键 -> 字段值（已解码，不含状态标记）
 * @param statuses 字段键 -> 字段级状态；出现这个键就说明这一格没有数值
 */
data class LinuxDevice(
    val id: String,
    val type: String,
    val fields: Map<String, String>,
    val statuses: Map<String, String> = emptyMap()
) {
    /** 有数值才返回；null = 这一格没有值（不要拿 0 顶替）。 */
    fun fieldOf(key: String): String? = fields[key]

    /** 这一格为什么没值；null = 正常有值。 */
    fun statusOf(key: String): String? = statuses[key]
}

/**
 * 一个完整应答包。
 *
 * @param seq       请求序号（与发出去的 REQ 对上）
 * @param isFromSvc true = 服务发出的包
 * @param typeCode  [LinuxRequestType]
 * @param mask      本次实际请求的字段掩码（服务原样回带，便于客户端确认"我要的和它是同一份"）
 * @param status    [LinuxPacketStatus]
 * @param processes 进程记录（查询类才有，可能是空列表）
 * @param info      附加信息行（能力、说明、错误原因）
 * @param raw       原始行（排错用，调试页可以整段贴出来）
 * @param complete  这个包是否完整：count 条 P 行全部收到才 true。
 *                  超时 / 管道中断导致的半包一定为 false —— 半包**不能**当成快照使用，
 *                  否则表格会少几行、或者混进上一个包的残行（F-06/F-17）。
 */
data class LinuxPacket(
    val seq: Long,
    val isFromSvc: Boolean,
    val typeCode: Int,
    val mask: Long,
    val status: Int,
    val processes: List<LinuxProcessRecord> = emptyList(),
    val info: Map<String, String> = emptyMap(),
    val devices: List<LinuxDevice> = emptyList(),
    val raw: List<String> = emptyList(),
    val complete: Boolean = true
) {
    /** 只有"完整 + 成功"才是可用的数据包。 */
    val isOk: Boolean get() = status == LinuxPacketStatus.OK && isFromSvc && complete

    /** 已受理但没执行（不要当成成功）。 */
    val isAccepted: Boolean get() = status == LinuxPacketStatus.ACCEPTED

    /** 失败 / 不完整时的一句话原因，直接可以显示。 */
    val failureReason: String?
        get() = when {
            !complete -> AppStrings.s(R.string.lsvc_packet_incomplete)
            status != LinuxPacketStatus.OK -> LinuxPacketStatus.nameOf(status)
            !isFromSvc -> AppStrings.s(R.string.lsvc_not_from_service)
            else -> null
        }

    fun infoOf(key: String): String? = info[key]

    /**
     * 后端实现版本：查询能力（typeCode=2）返回的 `backendVersion`。
     *
     * 这是 ELF 采集逻辑的版本，不是协议版本；老后端没有这个键时为 null。
     */
    val backendVersion: Int?
        get() = info["backendVersion"]?.toIntOrNull()

    /**
     * 某一类型的全部设备。
     *
     * 空表就是这台机器没有该类型的实例（后端约定：没有的设备不发 D 行，
     * 所以不会出现 present=false 的占位设备）。
     */
    fun devicesOf(type: String): List<LinuxDevice> = devices.filter { it.type == type }

    /** 某一类型的第一台设备；UI 还没做多实例切换时先取它。没有返回 null。 */
    fun deviceOf(type: String): LinuxDevice? = devices.firstOrNull { it.type == type }

    /** 一句话摘要（日志 / 调试页用）：`#3 QUERY_PROCESS ok P=1 mask=name|pid` */
    fun summary(): String {
        val statusText = if (status == LinuxPacketStatus.OK) "ok" else LinuxPacketStatus.nameOf(status)
        val completeText = if (complete) "" else " incomplete"
        val maskText = LinuxField.describe(mask)

        return "#$seq ${LinuxRequestType.nameOf(typeCode)} $statusText$completeText " +
            "P=${processes.size} D=${devices.size} mask=$maskText"
    }
}

// ============================================================
// 编解码（纯函数，方便单测与复用）
// ============================================================

/**
 * 协议编解码。
 *
 * 这里只做"字符串 <-> 结构"的转换，**不碰管道、不碰线程**：
 * 真正的收发在 LinuxService（它持有 Process 与读线程）。
 * 分开的好处是：协议出错时只看这一个文件，通信出错时只看 LinuxService。
 */
object LinuxProtocol {

    /** 协议版本。 */
    const val VERSION = 3

    /** 请求前缀 / 应答前缀（C 侧同名宏，见 main.c）。 */
    const val REQ_PREFIX = "REQ"
    const val PKG_PREFIX = "PKG"
    const val PROC_PREFIX = "P"
    const val INFO_PREFIX = "I"

    /**
     * 设备快照的行前缀（typeCode=5）。
     *
     * D 行开一台设备（`D id=cpu0 type=CPU`），随后每行 F 是该设备的一个字段
     * （`F usage_percent=12.34`），直到下一个 D 行。包头的 count 记的是
     * D 行与 F 行的总条数。
     */
    const val DEVICE_PREFIX = "D"
    const val DEVICE_FIELD_PREFIX = "F"

    /** 设备类型（与 C 侧 TM_DEV_TYPE_* 逐项一致）。 */
    const val DEVICE_TYPE_CPU = "CPU"
    const val DEVICE_TYPE_MEMORY = "MEMORY"
    const val DEVICE_TYPE_DISK = "DISK"
    const val DEVICE_TYPE_NETWORK = "NETWORK"
    const val DEVICE_TYPE_GPU = "GPU"
    const val DEVICE_TYPE_SYSTEM = "SYSTEM"

    /**
     * 设备扩展快照（typeCode=6）的两种设备类型。
     *
     * CPU_CLUSTER 是分区标签（一个调频域 / 拓扑簇一台），CPU_CORE 是一颗逻辑核一台。
     * 与 5 里的 "CPU" 区分开：那是"整颗处理器合并成一台"，这里是逐核粒度，
     * 页面靠 type 分辨"这是分区还是核心"。
     */
    const val DEVICE_TYPE_CPU_CLUSTER = "CPU_CLUSTER"
    const val DEVICE_TYPE_CPU_CORE = "CPU_CORE"

    /** 后端就绪通知（进程起来、可以收请求）。它不属于任何包，单独一行。 */
    const val READY_LINE = "READY"

    /** 单行长度上限：超过它的行按"坏行"丢弃，不让一行超大文本拖垮解析（F-02）。 */
    const val MAX_LINE_LENGTH = 8192

    /**
     * P 行恒带的身份键：进程启动时刻。
     *
     * 它不占 43 位掩码（掩码是"表格要显示哪几列"，而身份是每行都需要的元数据），
     * 所以服务端无条件输出它；客户端拿 [LinuxProcessRecord.startTicks] 直接读。
     */
    const val PROC_KEY_START_TICKS = "start_ticks"

    /**
     * P 行恒带的属主 uid 键。
     *
     * 与 [PROC_KEY_START_TICKS] 一样不占 43 位掩码：它是行元数据，
     * 不是"表格要显示哪一列"。Android 侧靠它把进程换算成"哪个应用"的
     * 包名 / targetSdk / 应用描述，所以后端采集相位就顺带 stat 一次属主并带上来。
     *
     * 取不到（目录刚消失、被 SELinux 挡住）时这个键整个不出现，
     * 客户端按"这条行没有 uid"处理（[LinuxProcessRecord.uid] 为 null），绝不拿 0 顶替。
     */
    const val PROC_KEY_UID = "uid"

    /** 应答头解析结果（P 行还没到齐时先存着）。 */
    data class PacketHeader(
        val seq: Long,
        val isFromSvc: Boolean,
        val typeCode: Int,
        val mask: Long,
        val status: Int,
        val count: Int
    )

    /**
     * 组一个查询请求（不带换行，发送方负责补）。
     *
     * @param mask 要哪些字段（[LinuxField] 位或）
     * @param extra 附加条件（当前协议未使用，留空）
     */
    fun buildQuery(seq: Long, typeCode: Int, mask: Long, extra: String = ""): String {

        val body = "$REQ_PREFIX $seq $typeCode 0x${java.lang.Long.toHexString(mask)}"

        return if (extra.isBlank()) body else "$body $extra"
    }

    /**
     * 组一个设备快照请求：`REQ <seq> 5 0x0 [键=值 ...]`。
     *
     * 第四段之后是本帧的设备模型上下文（SoC 型号 / 厂商 / 名称库路径），
     * 由上层用 [LinuxService] 侧的 CpuNameDatabase 组装；值里不能有空格，
     * 特殊字符按 %XX 编码，服务端 decode_request_value 解回来。
     *
     * 不带参数也是合法请求：服务端沿用上一次的上下文。
     */
    fun buildDeviceSnapshot(seq: Long, arguments: List<String> = emptyList()): String {

        val body = "$REQ_PREFIX $seq ${LinuxRequestType.DEVICE_SNAPSHOT} 0x0"

        return if (arguments.isEmpty()) body else "$body ${arguments.joinToString(" ")}"
    }

    /**
     * 组一个设备扩展快照请求：`REQ <seq> 6 0x0`。
     *
     * 不带附加参数：CPU 名称库那套上下文是设备快照（5）的东西，
     * 扩展页不使用它，也不需要服务端为它刷新缓存。
     */
    fun buildDeviceExtendedSnapshot(seq: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.DEVICE_EXTENDED_SNAPSHOT} 0x0"

    /**
     * 组一个网络扩展快照请求：`REQ <seq> 8 0x0`。
     *
     * 与设备扩展快照同一套“按需取、不带参数”的通道；只有网络页打开时才发。
     */
    fun buildDeviceNetworkDetail(seq: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.DEVICE_NETWORK_DETAIL} 0x0"

    /**
     * 组一个控制请求：`REQ <seq> 3 0x0 <code> [arg]`
     *
     * 掩码位固定 0x0：控制类不看字段集合，避免"掩码里有垃圾位"被判成参数错。
     */
    fun buildControl(seq: Long, code: Int, argument: String = ""): String {

        val body = "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 $code"

        return if (argument.isBlank()) body else "$body $argument"
    }

    /** 组一个心跳请求：`REQ <seq> 4 0x0`。 */
    fun buildPing(seq: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.PING} 0x0"

    /**
     * 组一个"结束进程"控制请求：`REQ <seq> 3 0x0 1 <pid> <start_ticks>`。
     *
     * 必须同时带 pid 与启动时刻：只给 pid 时，如果目标进程已经退出、PID 被新进程占用，
     * 服务端会杀掉**另一个**进程。服务端用 pid+start_ticks 不匹配时回 PROCESS_EXITED。
     */
    fun buildKill(seq: Long, pid: Int, startTicks: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.KILL_PROCESS} $pid $startTicks"

    /**
     * 组一个"结束进程树"控制请求：`REQ <seq> 3 0x0 5 <pid> <start_ticks>`。
     *
     * 服务端按 /proc 里的 ppid 关系自下而上杀，只动目标这棵子树。
     */
    fun buildKillTree(seq: Long, pid: Int, startTicks: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.KILL_TREE} $pid $startTicks"

    /** 组一个"设置 nice"控制请求：`REQ <seq> 3 0x0 6 <pid> <start_ticks> <nice>`。 */
    fun buildSetPriority(seq: Long, pid: Int, startTicks: Long, nice: Int): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.SET_PRIORITY} $pid $startTicks $nice"

    /** 组一个"设置亲和性"控制请求：第三段是十六进制掩码。 */
    fun buildSetAffinity(seq: Long, pid: Int, startTicks: Long, mask: Long): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.SET_AFFINITY} $pid $startTicks 0x" +
            java.lang.Long.toHexString(mask)

    /** 组一个"读调度状态"控制请求：`REQ <seq> 3 0x0 8 <pid>`。 */
    fun buildSchedInfo(seq: Long, pid: Int): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 ${LinuxControlCode.SCHED_INFO} $pid"

    /** 组一个"读等待链"控制请求：`REQ <seq> 3 0x0 9 <pid>`。 */
    fun buildWaitChain(seq: Long, pid: Int): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 ${LinuxControlCode.WAIT_CHAIN} $pid"

    /**
     * 组一个"内存转储"控制请求：`REQ <seq> 3 0x0 10 <pid> <start_ticks> <path>`。
     *
     * 路径里不能有空格（协议按空格切字段），调用方传应用私有目录下的绝对路径。
     */
    fun buildMemoryDump(seq: Long, pid: Int, startTicks: Long, path: String): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.MEM_DUMP} $pid $startTicks $path"

    /**
     * 组一个"实时内核转储"控制请求：
     * `REQ <seq> 3 0x0 12 <mode> <path> <flags>`。
     *
     * mode = 1 完整 / 2 内核栈；flags 的 bit0 = 低内存时中止，bit1 = 捕获用户页面。
     * 路径里不能有空格（协议按空格切字段），由 UIService 传共享存储下的绝对路径。
     */
    fun buildKernelDump(seq: Long, mode: Int, path: String, flags: Int): String =
        "$REQ_PREFIX $seq ${LinuxRequestType.CONTROL} 0x0 " +
            "${LinuxControlCode.KERNEL_DUMP} $mode $path $flags"

    /**
     * 解析应答头：`PKG <seq> <isFromSvc> <typeCode> <maskHex> <status> <count>`。
     *
     * 严格策略（F-01 / F-07）：任何一项不合法都返回 null，整行当"不是协议行"，
     * 调用方把它留在原始日志里。宁可丢一个坏包，也不能把坏数据喂进表格。
     *
     * 具体校验：
     * - 字段数必须正好 ≥ 7（多出来的当扩展字段，忽略）；
     * - seq > 0；isFromSvc 必须为 1；typeCode ∈ 1..6；status ∈ 0..5；count ≥ 0；
     * - mask 只能占 43 位以内。
     */
    fun parseHeader(line: String): PacketHeader? {

        if (!line.startsWith("$PKG_PREFIX ")) return null

        val parts = line.trim().split(Regex("\\s+"))

        if (parts.size < 7) return null

        val seq = parts[1].toLongOrNull() ?: return null

        if (seq <= 0L) return null

        val isFromSvc = parts[2].toIntOrNull() ?: return null

        // 这条通道上服务才会发 PKG；收到 0（或别的值）说明包头被写坏，丢弃
        if (isFromSvc != 1) return null

        val typeCode = parts[3].toIntOrNull() ?: return null

        if (typeCode !in LinuxRequestType.VALID) return null

        val mask = parseHexLong(parts[4]) ?: return null

        if (!LinuxField.isValid(mask)) return null

        val status = parts[5].toIntOrNull() ?: return null

        if (!LinuxPacketStatus.isValid(status)) return null

        val count = parts[6].toIntOrNull() ?: return null

        if (count < 0) return null

        return PacketHeader(
            seq = seq,
            isFromSvc = true,
            typeCode = typeCode,
            mask = mask,
            status = status,
            count = count
        )
    }

    /**
     * 解析进程行：`P <pid> <key>=<value> <key>=<value> ...`
     *
     * 值里不会再有空格（后端已按百分号编码，见文件头的"值的编码"），
     * 所以这里可以放心按空白切分——比"猜下一个 `k=` 在哪"可靠得多。
     *
     * 未知键（协议扩展出来的，如 `start_ticks`）照原样保留进 [LinuxProcessRecord.fields]；
     * 键名不合法（含非 `[A-Za-z0-9_]` 字符）才当脏数据丢掉。
     */
    fun parseProcessLine(line: String): LinuxProcessRecord? {

        if (!line.startsWith("$PROC_PREFIX ")) return null

        val tokens = line.substring(PROC_PREFIX.length).trim().split(Regex("\\s+"))

        if (tokens.isEmpty()) return null

        val pid = tokens[0].toIntOrNull() ?: return null

        if (pid <= 0) return null

        val fields = LinkedHashMap<String, String>()
        val statuses = LinkedHashMap<String, String>()

        for (token in tokens.drop(1)) {

            val equals = token.indexOf('=')

            if (equals <= 0) continue

            val key = token.substring(0, equals)

            if (!isValidKey(key)) continue

            val raw = token.substring(equals + 1)

            // `!状态码` = 这一格没有数值（不是 0），见 LinuxFieldStatus
            if (raw.startsWith("!")) {
                statuses[key] = raw.substring(1)

                continue
            }

            fields[key] = unescapeValue(raw)
        }

        return LinuxProcessRecord(pid, fields, statuses)
    }

    /** 解析信息行：`I <key>=<value>`（值可能被百分号编码，这里一并解码）。 */
    fun parseInfoLine(line: String): Pair<String, String>? {

        if (!line.startsWith("$INFO_PREFIX ")) return null

        val token = line.substring(INFO_PREFIX.length).trim().split(Regex("\\s+")).firstOrNull()
            ?: return null

        val equals = token.indexOf('=')

        if (equals <= 0) return null

        val key = token.substring(0, equals)

        if (!isValidKey(key)) return null

        return key to unescapeValue(token.substring(equals + 1))
    }

    /**
     * 解析设备头：`D id=cpu0 type=CPU`
     *
     * id 与 type 缺一不可：没有 id 就没法把后面的 F 行归到某台设备上，
     * 没有 type 客户端就不知道该按哪套字段表读。
     *
     * @return id to type；格式不对返回 null（整行丢弃，不影响后续行）
     */
    fun parseDeviceLine(line: String): Pair<String, String>? {

        if (!line.startsWith("$DEVICE_PREFIX ")) return null

        var id: String? = null
        var type: String? = null

        for (token in line.substring(DEVICE_PREFIX.length).trim().split(Regex("\\s+"))) {

            val equals = token.indexOf('=')

            if (equals <= 0) continue

            val key = token.substring(0, equals)

            val value = unescapeValue(token.substring(equals + 1))

            when (key) {
                "id" -> id = value
                "type" -> type = value
            }
        }

        val deviceId = id?.takeIf { it.isNotBlank() } ?: return null
        val deviceType = type?.takeIf { it.isNotBlank() } ?: return null

        return deviceId to deviceType
    }

    /**
     * 解析设备字段：`F <key>=<value>`
     *
     * 与信息行同一套取值规则；值可以带感叹号状态标记，由调用方把它们分流到
     * 设备的 statuses（不要让感叹号状态混进数值里）。
     */
    fun parseDeviceFieldLine(line: String): Pair<String, String>? {

        if (!line.startsWith("$DEVICE_FIELD_PREFIX ")) return null

        val token = line.substring(DEVICE_FIELD_PREFIX.length).trim()
            .split(Regex("\\s+")).firstOrNull() ?: return null

        val equals = token.indexOf('=')

        if (equals <= 0) return null

        val key = token.substring(0, equals)

        if (!isValidKey(key)) return null

        return key to unescapeValue(token.substring(equals + 1))
    }

    /** 键名合法性：只用 ASCII 的 `[A-Za-z0-9_]`，其余一律当脏数据（F-07）。 */
    fun isValidKey(key: String): Boolean {
        if (key.isEmpty()) return false

        return key.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
    }

    /**
     * 值 -> 一行安全的 token（百分号编码）。
     *
     * 与 C 侧 `tm_escape_value()` 必须逐项一致；改了这边也要改那边。
     * 不编码的字符：字母、数字、以及 `/ : . - + _ ( ) [ ] < > , @ #` 这类常见符号。
     */
    fun escapeValue(value: String): String {

        val builder = StringBuilder(value.length + 8)

        for (ch in value) {
            when (ch) {
                ' ' -> builder.append("%20")
                '\n' -> builder.append("%0A")
                '\r' -> builder.append("%0D")
                '\t' -> builder.append("%09")
                '%' -> builder.append("%25")
                '=' -> builder.append("%3D")
                '!' -> builder.append("%21")
                else -> builder.append(ch)
            }
        }

        return builder.toString()
    }

    /** [escapeValue] 的逆运算（宽容：不认识的 `%XX` 原样保留，坏数据不抛异常）。 */
    fun unescapeValue(value: String): String {

        if (value.indexOf('%') < 0) return value

        val builder = StringBuilder(value.length)

        var index = 0

        while (index < value.length) {

            val ch = value[index]

            if (ch == '%' && index + 2 < value.length) {

                val code = value.substring(index + 1, index + 3).toIntOrNull(16)

                if (code != null) {
                    builder.append(code.toInt().toChar())

                    index += 3

                    continue
                }
            }

            builder.append(ch)

            index++
        }

        return builder.toString()
    }

    /** 解析 `0x...` 或纯十六进制。C 侧用 `%llx` 打出来带 0x，这里两种都吃。 */
    fun parseHexLong(text: String): Long? {

        val clean = text.trim().removePrefix("0x").removePrefix("0X")

        if (clean.isEmpty()) return null

        return clean.toLongOrNull(16)
    }
}


// ============================================================
// ② 数据服务（ELF 后端的唯一持有者）
// ============================================================

/**
 * ============================================================
 * Linux 侧数据服务（ELF 后端的唯一持有者）
 * ============================================================
 *
 * 定位：Linux 接口（/proc、/sys、自定义 ELF 后端）的数据来源，与 AndroidService 互补。
 * Android 公开 API 取不到的信息（完整进程与线程列表、cgroup、内核内存、
 * 受保护进程的 cmdline/maps 等）必须走 Linux 接口，通常要求 Root 或 Shizuku（Shell 身份）。
 *
 * 职责：进程的启动 / 停止 / 收发全部收在本服务，页面不碰 ProcessBuilder：
 *
 *     UIService（生命周期 + 对外接口）
 *         └── LinuxService（起停进程、读写管道、缓存输出）
 *               └── libtask_backend.so（ELF，常驻的请求-应答循环，见 cpp/Backend/main.c）
 *
 * 数据通道（v2 请求包，协议见本文件 ① 段）：
 * - 启动：两种身份
 *     ① 应用自身 UID：ProcessBuilder("/system/bin/linker64", nativeLibraryDir/libtask_backend.so)
 *     ② shell / root：走 ShizukuManager.newShellProcess(...)，
 *        UIService 授权成功后通过 EXTRA_PRIVILEGED_MODE 让本服务用这条身份起进程
 * - 发送：往进程 stdin 写一行 `REQ <seq> <typeCode> <mask> [arg]`（只有这一种行）
 * - 接收：后台线程逐行读 stdout；`READY` 是就绪通知，`PKG` / `P` / `I` 是应答包
 * - 配对：每个请求分配自增 seq，应答回带同一 seq（见 consumeProtocolLine）
 * - 取值：recentOutput() 给调试页看原始文本；结构化数据走 requestPackage() / controlPackage()
 * 页面与 MainActivity 都不要在本类之外持有 Process——那是本服务的私有实现细节。
 *
 * 命名约定：本类的数据接口按 Interfaces.kt 的豁免条款保留原名（recentOutput），
 * 其余管理接口走 ILinuxServiceApi（Interfaces.kt）。
 *
 * 可靠性约定（对应协议审查清单里的 F-02 / F-06 / F-12 / F-13）：
 * - 未收到 READY 之前不接受正式请求（后端可能还没进读取循环）；
 * - 一行超过 [LinuxProtocol.MAX_LINE_LENGTH] 直接丢弃，不让坏行污染解析；
 * - 包只在"收满 count 条 P 行"时才标记 complete；半包不会被当成快照。
 *  *
 * 预留实现接口（建议在本类中补齐）：
 * - readProcFile(path: String): String?          读取 /proc 下的文本（status、cmdline 等）
 * - listProcesses(): List<ProcessInfo>           遍历 /proc/<pid> 组装进程列表
 * - getMemInfo(): Map<String, Long>              解析 /proc/meminfo
 * - getThreads(pid: Int): List<ThreadInfo>       遍历 /proc/<pid>/task
 * - execute(command: String): ExecResult         需要提权时转交 RootManager / ShizukuManager
 * - 增量快照（Full / Delta）：等完整快照稳定后再做，别现在上
 *
 * 权限口径（用户明确要求，别再改回去）：
 * 本服务**不维护权限来源模型**，不认识"这是 Shizuku 还是面具 su"这套东西。
 * 它只认两件事：本进程最终跑成 uid 0、uid 2000，还是应用自身 uid；
 * "用户上次选了什么身份、Shizuku 是否以 root 运行、按钮该不该灰"全部由 UIService 决定并下发
 * （EXTRA_PRIVILEGED_MODE + EXTRA_IDENTITY_MODE 只是"要不要提权、目标 uid 大概是多少"的通信参数）。
 * 页面更不该来找本服务问权限 —— 那属于 UIService 与设置页的事。
 */

class LinuxService : Service(), ILinuxServiceApi {

    // ============================================================
    // 实例登记（同进程调用用）
    //
    // UIService 负责本服务的启动与回收，也是唯一调用方：
    // UIService 通过 instanceOrNull() 直接调用本类的方法，
    // 同进程内不需要 Binder。
    // ============================================================

    companion object {

        /** 打进 APK 的 ELF 名字（见 cpp/CMakeLists.txt 的 OUTPUT_NAME/SUFFIX）。 */
        private const val ELF_NAME = "libtask_backend.so"

        /** 用 linker64 直接拉起 ELF，绕过 zygote。 */
        private const val LINKER = "/system/bin/linker64"

        /** 输出环形缓冲保留多少行（页面只看最近这些，避免无限增长）。 */
        private const val KEEP_LINES = 40

        /** 日志标签：adb logcat -s TMLinux 只看 Linux 后端相关。 */
        private const val TAG = "TMLinux"

        /** 友好接口的默认等待上限：一次 /proc 遍历在真机上是毫秒级，这里只是留缓冲。 */
        const val DEFAULT_REQUEST_TIMEOUT_MS = 4_000L

        /**
         * 内存转储的等待上限：要逐页读 /proc/pid/mem 再写盘，几百 MB 的进程
         * 会明显超过普通请求的 4 秒，单独给一个更宽的上限。
         */
        const val MEMORY_DUMP_TIMEOUT_MS = 30_000L

        /**
         * 实时内核转储的等待上限：完整模式要按 /proc/kcore 的程序头逐段读内核内存，
         * 几个 GB 的写入可能持续几分钟；内核栈模式要遍历整机线程，也给同样上限。
         */
        const val KERNEL_DUMP_TIMEOUT_MS = 300_000L

        /** 启动参数：true = 允许本服务用提权通道（Shizuku / root）拉起后端。 */
        const val EXTRA_PRIVILEGED_MODE = "linux_service_privileged_mode"

        /**
         * 启动参数：优先用哪个身份起后端（[UpstreamIdentityMode] 的取值）。
         *
         * 和 [EXTRA_PRIVILEGED_MODE] 的分工：那个是"允不允许提权"，这个是"优先走哪条"，
         * 由 UIService 按"上次恢复的用户身份"给出（用户选了 root 就别悄悄用 shell）。
         */
        const val EXTRA_IDENTITY_MODE = "linux_service_identity_mode"

        /** 当前运行的实例；未启动 / 已销毁时为 null。 */
        @Volatile
        private var running: LinuxService? = null

        /** 由本类在 onCreate / onDestroy 维护，外部只读。 */
        fun instanceOrNull(): LinuxService? = running
    }

    // ============================================================
    // 运行时状态
    // ============================================================

    /** 后端进程；null = 没起过，或被 stopBackend() 收掉了。 */
    @Volatile
    private var backend: Process? = null

    /** 读 stdout 的后台线程（进程退出时会自己结束）。 */
    @Volatile
    private var reader: Thread? = null

    /** 最近若干行输出（命令回显 + 后端应答），加锁保护。 */
    private val lines = ArrayDeque<String>()

    private val lineLock = Any()

    /**
     * 是否允许用提权身份起后端（由 UIService 通过 [EXTRA_PRIVILEGED_MODE] 指定）。
     *
     * 具体走 Shizuku 还是 root 由本服务按当时能力自己挑（见 startBackend）。
     * 只在"启动这一件事"上生效：进程起来之后身份就固定了，
     * 所以 UIService 在授权成功后必须重启本服务（连带重启后端）。
     */
    @Volatile
    private var privilegedMode: Boolean = false

    /**
     * 优先走哪条提权通路（[UpstreamIdentityMode]：auto / shell / root）。
     *
     * 由 UIService 下发，反映"用户上次选的身份"；见 startBackend 里的通路顺序。
     */
    @Volatile
    private var identityMode: String = UpstreamIdentityMode.AUTO

    /** 当前后端进程实际是不是以提权身份起的。 */
    @Volatile
    private var backendPrivileged: Boolean = false

    /**
     * 后端进程自己的 PID。
     *
     * 来源是后端启动时打印的 `I pid=<getpid()>`，不是任何一次 kill 回执里的目标 pid。
     * 用来区分"结束的是任务管理器主进程"和"结束的是 Linux 后端服务"：
     * 前者失败要退出整个应用，后者失败只发 SHUTDOWN 让服务自己退出。
     */
    @Volatile
    private var backendPidValue: Int = -1

    /** 当前后端身份的说明文案（写进输出首行，页面直接展示）。 */
    @Volatile
    private var backendIdentityText: String = AppStrings.s(R.string.svc_not_started)

    /**
     * 后端是否已经打过 `READY`（就绪握手，F-12）。
     *
     * 为什么必须有这道门槛：进程"起来了"不等于"能收请求"。
     * ELF 的启动段要先打印标识与身份、再进读取循环；这之前写进去的字节虽然会被管道缓冲住，
     * 但如果启动段就失败退出，请求会永远等不到应答，看起来像"服务不返回数据"。
     * 所以：没 READY 时不发正式请求，只在心跳里试探。
     */
    @Volatile
    private var backendReady: Boolean = false

    /**
     * 服务正在销毁。
     *
     * 用来堵一个竞态：自动启动走后台线程（起进程要等 IPC / 授权框），
     * 而 stopUpstreamServices 会先 stopBackend 再 stopService。
     * 如果后台线程恰好在 stopBackend 之后、onDestroy 之前把进程起来，就会留下孤儿进程。
     * 所以自动启动线程收尾时要再看一眼这个标志，必要时把刚起的后端立刻收掉。
     */
    @Volatile
    private var shuttingDown: Boolean = false

    // ============================================================
    // v2 请求包：在途请求登记（请求 - 应答配对）
    //
    // 背景：管道是双向异步的，服务端可能晚一点才回，也可能同时有多个请求在路上
    // （进程页刷新的同时调试页点了一下查询）。所以每个请求分配一个自增 seq，
    // 并登记到 pending；读线程收到带同一 seq 的 PKG 头时，才把结果交给等它的那个线程。
    // ============================================================

    /** 一个在途请求的接收槽：头部一到就记下来，P/I/D/F 行往里追加，收满 count 后放行。 */
    private class PendingRequest {

        /**
         * 正在接收的设备：D 行开一台，后续 F 行填进它的字段表，
         * 下一个 D 行到来时才把它提交进 [devices]（这样最后一段也能在收尾时补上）。
         */
        class DeviceBuilder(val id: String, val type: String) {
            val fields = LinkedHashMap<String, String>()
            val statuses = LinkedHashMap<String, String>()

            fun build(): LinuxDevice = LinuxDevice(id, type, fields.toMap(), statuses.toMap())
        }

        /** 头部还没到时占位用（也用于日志）。 */
        val typeCode: Int

        /** 本次要的字段，只用于日志。 */
        val mask: Long

        /** 结果一到就 countDown，唤醒 requestPackage 里等应答的线程。 */
        val latch = CountDownLatch(1)

        /** 解析好的包（线程安全靠 latch 的 happens-before 保证）。 */
        @Volatile
        var packet: LinuxPacket? = null

        /** 是否已经收尾（防止"count=0 的包头"和"最后一条 P 行"重复触发）。 */
        @Volatile
        var finished: Boolean = false

        @Volatile
        var header: LinuxProtocol.PacketHeader? = null

        val processes = ArrayList<LinuxProcessRecord>()
        val info = LinkedHashMap<String, String>()

        /** 已提交的设备（不含正在接收的那一台）。 */
        val devices = ArrayList<LinuxDevice>()

        /** 正在接收的设备；null = 还没遇到 D 行（老后端的平铺格式）。 */
        var currentDevice: DeviceBuilder? = null

        /**
         * 已收到的数据行条数：P / I / D / F 都算。
         *
         * 设备快照的包头 count 记的是"后面数据行的总条数"，只数 I 行会把
         * 新格式的 D/F 行漏掉，导致包永远收不满（等满一个超时）。
         */
        var payloadLines = 0

        val raw = ArrayList<String>()

        constructor(typeCode: Int, mask: Long) {
            this.typeCode = typeCode
            this.mask = mask
        }
    }

    /** 保护 nextSeq / pending / activePending 三件套。 */
    private val requestLock = Any()

    /**
     * 请求串行锁：整条通道只有一个接收槽，两个请求并发会互相把对方的包打断。
     * 性能轮询与按需的网络扩展快照可能来自不同线程，必须在这里排队。
     */
    private val exchangeLock = Any()

    /** 请求序号，从 1 开始递增（0 保留给"无序号"的突发调试）。 */
    private var nextSeq = 0L

    /** seq -> 在途请求。 */
    private val pending = LinkedHashMap<Long, PendingRequest>()

    /**
     * 当前正在接收数据行的包。
     *
     * 服务端是"一条请求处理完再处理下一条"的顺序模型，所以同一时刻只会有一个包在收，
     * 用单槽即可；真出现并发（协议升级）再换成按 seq 的 Map。
     */
    private var activePending: PendingRequest? = null

    // ============================================================
    // 生命周期（由 UIService 驱动）
    // ============================================================

    override fun onCreate() {
        super.onCreate()

        shuttingDown = false

        running = this
    }

    override fun onDestroy() {
        shuttingDown = true

        // 服务被回收时一定把子进程带走，否则会留下一个没人管的 ELF
        stopBackend()

        // 只在"登记的还是自己"时才清空。
        // 为什么要判：授权成功后 UIService 会 stop -> start（换提权身份），
        // stopService 是异步的，旧实例的 onDestroy 可能晚于新实例的 onCreate 执行；
        // 无条件清空会把新实例的登记一起抹掉，之后 instanceOrNull() 永远是 null，
        // 表现就是调试页第二框永远"尚未就绪"、"服务没有返回任何参数"。
        if (running === this) {
            running = null
        }

        super.onDestroy()
    }

    // 预留：若以后需要跨进程访问，可在此返回 Binder / AIDL 实现；当前不提供绑定。
    override fun onBind(intent: Intent?): IBinder? {
        // 不暴露 Binder：同进程内直接调用方法即可（AndroidService 同样处理）
        return null
    }

    // 服务启动回调：读取身份模式；模式变了就把旧后端收掉，下次启动用新身份
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        val wantedPrivileged = intent?.getBooleanExtra(EXTRA_PRIVILEGED_MODE, false) ?: false

        // 优先身份：非法值收敛成 auto（能力优先），不因为一个参数写错就不起后端
        val wantedIdentityMode = (intent?.getStringExtra(EXTRA_IDENTITY_MODE) ?: UpstreamIdentityMode.AUTO)
            .takeIf {
                it == UpstreamIdentityMode.AUTO ||
                    it == UpstreamIdentityMode.SHELL ||
                    it == UpstreamIdentityMode.ADB_SHELL ||
                    it == UpstreamIdentityMode.ROOT
            } ?: UpstreamIdentityMode.AUTO

        // 这次下发的身份和上次不一样，说明"用户换身份了"
        val modeChanged = wantedPrivileged != privilegedMode || wantedIdentityMode != identityMode

        if (modeChanged) {

            privilegedMode = wantedPrivileged
            identityMode = wantedIdentityMode

            append(
                if (privilegedMode) AppStrings.s(R.string.lsvc_identity_mode_privileged, identityMode)
                else AppStrings.s(R.string.lsvc_identity_mode_app)
            )
        }

        // ------------------------------------------------------------
        // 初始化 / 身份切换后：自动保证"当前跑着一个后端"，不再需要调试页点按钮
        //
        // 顺序必须是"先杀旧再起新"：旧 ELF 是上一种身份起的，留着它，
        // 界面上就会出现"身份显示普通权限、进程其实还是 root"这种自相矛盾的状态。
        //
        // 必须放到后台线程：startBackend 里的 Shizuku newProcess / su 都是跨进程调用，
        // su 还可能挂着面具的授权框等用户点，主线程被它拖住就是 ANR。
        // ------------------------------------------------------------
        Thread {
            runCatching {

                if (modeChanged && isBackendRunning) {

                    append(AppStrings.s(R.string.lsvc_identity_mode_changed))

                    stopBackend()
                }

                // 幂等：已经在跑就直接返回；上一轮被杀/崩了的话这里会重新拉起
                if (!isBackendRunning) {
                    startBackend()
                }

                // 起进程期间服务可能已经被销毁（换身份时 UIService 会 stop -> start）：
                // 这种情况马上收掉，别把"旧身份"的后端留在后台
                if (shuttingDown) {
                    stopBackend()
                }
            }
        }.apply {

            isDaemon = true
            name = "TMLinux-AutoStart"
        }.start()

        // 不粘连启动：进程被杀后不自动重建，避免后台服务被系统反复拉起
        return START_NOT_STICKY
    }

    // ============================================================
    // ILinuxServiceApi：ELF 后端的启动 / 停止 / 收发
    // ============================================================

    /** 后端是否在跑（进程还活着）。 */
    override val isBackendRunning: Boolean
        get() = isProcessAlive(backend)

    /**
     * 安全地问一句"这进程还活着吗"。
     *
     * 为什么不能直接写 process.isAlive：Process.isAlive() 靠"exitValue() 抛
     * IllegalThreadStateException"来判断存活，而有些实现（典型是 Shizuku 的
     * ShizukuRemoteProcess）在进程还活着时抛的是 IllegalArgumentException("process hasn't exited")，
     * 基类接不住这个异常 —— 它就一路炸到主线程，把整个应用带走（真机崩溃栈已实证）。
     * 这里统一兜住：任何异常都当作"拿不到存活状态"，宁可当它没在跑，也不能让界面崩。
     */
    private fun isProcessAlive(process: Process?): Boolean {

        return try {
            process?.isAlive == true
        } catch (e: Throwable) {
            Log.w(TAG, "存活判断失败：${e.javaClass.simpleName} ${e.message ?: ""}")
            false
        }
    }

    /**
     * 当前后端是不是"以提权身份"在跑（uid 0 / uid 2000 都算，false = 应用自身 UID）。
     *
     * 名字保留 isShellBackend 是为了不牵动已有的接口与页面代码，
     * 语义按"非应用身份"理解；具体 uid 由 [backendIdentity] 给出。
     */
    override val isShellBackend: Boolean
        get() = backendPrivileged && isBackendRunning

    /**
     * 当前 Linux 后端进程的 PID；后端没在跑时为 -1。
     *
     * 只用于区分结束目标，不对外承担权限判断。
     */
    val backendPid: Int
        get() = if (isBackendRunning) backendPidValue else -1

    /**
     * 目标是不是这个 Linux 后端进程自己。
     *
     * 进程还活着时 PID 不会复用；再加上 [isBackendRunning] 的存活判断，
     * 不会把已经退出后复用的 PID 认成后端。
     */
    fun isBackendProcess(pid: Int): Boolean =
        pid > 0 && isBackendRunning && pid == backendPidValue

    /**
     * 当前后端的身份标识，只报最终 uid（"uid=0" / "uid=2000" / "uid=<应用自身>"）。
     *
     * 口径（来自用户）：服务只负责"我是谁在跑"，不对外解释权限是从 Shizuku 还是 su 借来的 ——
     * 那套权限来源模型只留在 UIService（以及设置页 / 调试页的展示层）。
     */
    override fun backendIdentity(): String {

        return if (isBackendRunning) backendIdentityText else AppStrings.s(R.string.lsvc_identity_exited, backendIdentityText)
    }

    /**
     * 启动 ELF 后端（幂等：已经在跑就直接返回 true）。
     *
     * 提权模式下按"能力最强到最兜底"的顺序选身份：
     * ① Shizuku 已授权 -> ShizukuManager.newShellProcess，后端跑在 uid 2000 / 0；
     * ② 没有 Shizuku 但 Root 可用 -> RootManager.newRootProcess（`su -c`），后端跑在 uid 0；
     * ③ 两条都没有（或都起不来）-> ProcessBuilder，用应用自身 UID 起。
     *
     * 每一级失败都会把原因写进输出缓冲，调试页第二框能直接看到是谁在跑、为什么降级。
     *
     * @return true = 进程已成功拉起；false = 找不到 ELF 或启动失败（原因已记入输出缓冲）
     */
    @Synchronized
    override fun startBackend(): Boolean {
        val current = backend

        if (isProcessAlive(current)) {
            return true
        }

        // 上一次可能已经崩了：先清理残留，再重新起
        stopBackend()

        val elf = File(applicationInfo.nativeLibraryDir, ELF_NAME)

        if (!elf.exists()) {
            append(AppStrings.s(R.string.lsvc_elf_missing, elf.absolutePath))

            return false
        }

        // 启动命令只带 ELF 本体：SoC 型号 / 厂商 / 名称库路径这些设备事实
        // 改为随设备快照请求一起带（见 CpuNameDatabase.snapshotArguments），
        // 这样上层数据换了不用重启本进程，设备模型也只有一个维护入口。
        val command = listOf(LINKER, elf.absolutePath)

        // ---- 提权通路：只按"目标身份是 uid 0 还是 uid 2000"来选，不管权限从哪来 ----
        //
        // 本次迭代的重要口径（来自用户）：
        //   本服务不认识"Shizuku / 面具 su"这套权限模型，只知道"我要以 uid 0 还是 uid 2000 跑"。
        //   所以 ROOT 目标下，Shizuku（当它自己跑成 root 时）与 su 都是**合法的 root 通路**，
        //   两条都要试 —— 只试 su 就是之前"Shizuku 的 root 能起安卓服务、起不了 Linux 服务"的根因。
        //
        // shell：只接受 uid 2000，只能走 Shizuku；
        // root ：接受 uid 0，Shizuku(root) 与 su 都行（顺序：先用已授权的 Shizuku，再 su）；
        // auto ：能力优先，Shizuku（shell 或 root 都算）-> su -> 应用身份。
        if (privilegedMode) {

            // ADB Shell 通道：服务端是用户通过 adb 拉起的独立进程，UID 由 adb shell 决定。
            // 这条通道不能用 Shizuku / su 兜底，否则设置页写 ADB(Shell)、进程却是别的身份。
            if (identityMode == UpstreamIdentityMode.ADB_SHELL) {

                if (startWithAdbShell(command, elf)) return true

                append(AppStrings.s(R.string.lsvc_adb_shell_fallback))

                // 不 return：让下面统一的"应用自身 UID"兜底继续跑，至少保证后端能被拉起
            } else {

                when (identityMode) {

                    UpstreamIdentityMode.SHELL -> {

                        if (startWithShizuku(command, elf, requireRoot = false)) return true

                        append(AppStrings.s(R.string.lsvc_shizuku_uid2000_fallback))
                    }

                    UpstreamIdentityMode.ROOT -> {

                        if (startWithShizuku(command, elf, requireRoot = true)) return true

                        if (startWithRoot(command, elf)) return true

                        append(AppStrings.s(R.string.lsvc_shizuku_root_failed_fallback))
                    }

                    else -> {

                        if (startWithShizuku(command, elf, requireRoot = false)) return true

                        if (startWithRoot(command, elf)) return true
                    }
                }
            }
        }

        // ---- 兜底：应用自身 UID ----
        return try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()

            backend = process
            backendPrivileged = false
            backendIdentityText = "uid=${android.os.Process.myUid()}"

            append(AppStrings.s(R.string.lsvc_started, elf.absolutePath))

            startReader(process)

            Log.i(TAG, "Linux backend 已启动: ${elf.absolutePath}")

            true
        } catch (e: Exception) {
            append(AppStrings.s(R.string.lsvc_start_failed, e.message ?: ""))

            Log.e(TAG, "Linux backend 启动失败", e)

            false
        }
    }

    /**
     * 用本应用自己的 ADB Shell 服务端起后端。
     *
     * 服务端 UID 可能是 2000（普通 adb）或 0（adb root）；这里不挑身份，
     * 只把用户实际拉起的服务端身份原样报给调试页。
     *
     * @return true = 已起并开始读输出；false = 服务端没在跑 / 启动失败
     */
    private fun startWithAdbShell(command: List<String>, elf: File): Boolean {

        val status = AdbShellManager.refreshStatus(force = true)

        if (!status.available) {
            append(AppStrings.s(R.string.lsvc_adb_shell_unavailable))
            return false
        }

        val process = try {
            AdbShellManager.newShellProcess(command)
        } catch (e: Throwable) {
            append(
                AppStrings.s(
                    R.string.lsvc_adb_shell_spawn_failed,
                    "${e.javaClass.simpleName}: ${e.message ?: ""}"
                )
            )
            null
        } ?: return false

        backend = process
        backendPrivileged = true

        backendIdentityText = "uid=${status.uid}"

        append(AppStrings.s(R.string.lsvc_started_as_identity, backendIdentityText, elf.absolutePath))

        startReader(process)

        Log.i(TAG, "Linux backend 已以 ADB Shell 服务端的 ${backendIdentityText} 启动")

        return true
    }

    /**
     * 用 Shizuku 的进程身份起后端（uid 2000 = shell，或 Shizuku 跑成 root 时的 uid 0）。
     *
     * @param requireRoot true = 只接受 uid 0（Shizuku 自己跑成 root 时才满足）；
     *                    false = 接受 Shizuku 能给出的任何身份（shell 或 root）
     * @return true = 已起并开始读输出；false = 这条通路不可用（原因已写入输出缓冲）
     */
    private fun startWithShizuku(command: List<String>, elf: File, requireRoot: Boolean): Boolean {

        val status = try {
            ShizukuManager.status.value
        } catch (e: Throwable) {
            null
        }

        if (status?.isAuthorized != true) {
            append(AppStrings.s(R.string.lsvc_shizuku_not_granted))

            return false
        }

        // 目标 uid 0 但 Shizuku 自己是 shell：它给不出 root，这条通路不满足目标，跳过（不算失败原因）
        if (requireRoot && !status.isRoot) {
            append(AppStrings.s(R.string.lsvc_shizuku_uid_mismatch))

            return false
        }

        var failReason = ""

        val shellProcess = try {
            ShizukuManager.newShellProcess(command)
        } catch (e: Throwable) {
            failReason = "${e.javaClass.simpleName}: ${e.message ?: ""}"

            null
        }

        if (shellProcess == null) {
            // 把异常原文带上：root 身份起 ELF 时被 SELinux / 权限挡掉，就靠这一行定位
            append(
                AppStrings.s(R.string.lsvc_shizuku_spawn_failed) + if (failReason.isEmpty()) AppStrings.s(R.string.lsvc_returned_null) else AppStrings.s(R.string.lsvc_reason_paren, failReason)
            )

            return false
        }

        backend = shellProcess
        backendPrivileged = true

        // 这里只报最终 uid：调试页需要知道"进程是谁在跑"，不需要知道权限从哪条通道借来的
        backendIdentityText = if (status.isRoot) "uid=0" else "uid=2000"

        append(AppStrings.s(R.string.lsvc_started_as_identity, backendIdentityText, elf.absolutePath))

        startReader(shellProcess)

        Log.i(TAG, "Linux backend 已以 ${backendIdentityText} 启动")

        return true
    }

    /**
     * 用 su 的 root 身份起后端（`su -c exec ...`，uid 0）。
     *
     * @return true = 已起并开始读输出；false = 这条通路不可用（原因已写入输出缓冲）
     */
    private fun startWithRoot(command: List<String>, elf: File): Boolean {

        val rootAvailable = try {
            RootManager.isAvailable
        } catch (e: Throwable) {
            false
        }

        if (!rootAvailable) {
            append(AppStrings.s(R.string.lsvc_root_unavailable))

            return false
        }

        var failReason = ""

        val rootProcess = try {
            RootManager.newRootProcess(command)
        } catch (e: Throwable) {
            failReason = "${e.javaClass.simpleName}: ${e.message ?: ""}"

            null
        }

        if (rootProcess == null) {
            append(
                AppStrings.s(R.string.lsvc_root_spawn_failed) + if (failReason.isEmpty()) AppStrings.s(R.string.lsvc_returned_null) else AppStrings.s(R.string.lsvc_reason_paren, failReason)
            )

            return false
        }

        backend = rootProcess
        backendPrivileged = true

        // 只报 uid：本服务不区分"这是面具 su 还是别的"，调试页也只需要看到进程的 uid
        backendIdentityText = "uid=0"

        append(AppStrings.s(R.string.lsvc_started_as_root, elf.absolutePath))

        startReader(rootProcess)

        Log.i(TAG, "Linux backend 已以 uid=0 启动")

        return true
    }

    /**
     * 停止后端：先礼后兵——发一个 v2 SHUTDOWN 控制包让循环自己退出，超时再 destroy。
     *
     * 走包协议而不是直接 destroy 的好处：这次退出也会被回执，
     * 日志里能分清"按指令退出"与"被强杀"。
     * 这里**不等**回执（stopBackend 可能在主线程上被调用），发完就给 300ms 收尾。
     */
    @Synchronized
    override fun stopBackend() {
        val process = backend ?: return

        backend = null
        backendPidValue = -1

        backendReady = false

        runCatching {
            if (isProcessAlive(process)) {
                // seq 用一个本地临时号：这里不等应答，不和 pending 抢号
                val seq = synchronized(requestLock) { ++nextSeq }

                process.outputStream.write(
                    (LinuxProtocol.buildControl(seq, LinuxControlCode.SHUTDOWN) + "\n").toByteArray()
                )
                process.outputStream.flush()
            }
        }

        runCatching {
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                process.destroy()
            }
        }

        runCatching {
            if (isProcessAlive(process)) {
                process.destroyForcibly()
            }
        }

        reader?.interrupt()
        reader = null

        // 后端都已收掉，在途请求不可能再有应答了：立刻放行
        failAllPending(AppStrings.s(R.string.lsvc_backend_stopped))

        append(AppStrings.s(R.string.lsvc_stop_requested))
    }

    /**
     * 往后端 stdin 写一行协议文本（内部原语，只给本类的请求方法用）。
     *
     * 为什么收成 private：谁都能绕开 seq 配对往管道里塞一行，应答就分不清是谁的（F-04）。
     * 写管道这件事只发生在这里，对外只有 requestPackage / controlPackage / pingPackage。
     *
     * @param line 一整行协议文本（不要带换行，本方法会补）
     * @return true = 写成功；false = 进程没在跑 / 管道已断 / 写失败
     */
    @Synchronized
    private fun writeLine(line: String): Boolean {
        val process = backend ?: return false

        // 这里就是真机上崩掉的那一行：直接用 isAlive 会被 Shizuku 的异常实现带崩，必须走安全判断
        if (!isProcessAlive(process)) {
            return false
        }

        return try {
            process.outputStream.write((line + "\n").toByteArray())
            process.outputStream.flush()

            // 命令也记一份，页面看到的是"我说了什么 / 它回了什么"
            append("> $line")

            true
        } catch (e: Exception) {
            // 写失败（EPIPE / 管道已关闭 / 对端退出）：这一轮请求不可能有应答了
            append(AppStrings.s(R.string.lsvc_send_failed, e.message ?: ""))

            failAllPending(AppStrings.s(R.string.lsvc_pipe_write_failed))

            false
        }
    }

    /** 最近输出（含命令回显与后端应答），页面通过 UIService 转发读取。 */
    override fun recentOutput(): String = snapshot()

    // ============================================================
    // 数据接口（v2 请求包；协议细节见本文件 ① 段）
    // ============================================================

    /**
     * 发一个查询请求并等待应答（同步）。
     *
     * 流程：分配 seq -> 登记接收槽 -> 写一行 `REQ ...` -> 等读线程把包收满 -> 取出结果。
     * 超时 / 后端退出 / 发送失败都返回 null，**不抛异常**：
     * 页面拿不到数据只该显示"暂无数据"，不该因此崩掉。
     *
     * @param timeoutMs 建议 3000~5000ms：一次 /proc 遍历在真机上只有毫秒级，
     *                  留这么长只是为了容忍"刚好在重启后端"的瞬间。
     */
    override fun requestPackage(typeCode: Int, mask: Long, timeoutMs: Long): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_request))

            return null
        }

        val seq = nextSeqOf()

        return exchange(seq, LinuxProtocol.buildQuery(seq, typeCode, mask), typeCode, mask, timeoutMs)
    }

    /**
     * 发一个控制请求并等待回执（同步）。
     *
     * 与查询共用一条管道与同一套 seq 配对：服务端按到达顺序处理，
     * 控制命令会排在之前发出的查询之后执行，不会插队破坏数据一致性。
     */
    override fun controlPackage(code: Int, argument: String, timeoutMs: Long): LinuxPacket? {

        if (!isProcessAlive(backend)) {
            append(AppStrings.s(R.string.lsvc_control_failed_not_running, LinuxControlCode.nameOf(code)))

            return null
        }

        // 控制类不看 READY：SHUTDOWN / DUMP_STATE 在"半启动"状态下也有意义
        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildControl(seq, code, argument),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /**
     * 发心跳并等回执。
     *
     * 用途有两个：调试页的"通道是否还通"自检；以及 READY 迟迟不来时的存活探测。
     */
    fun pingPackage(timeoutMs: Long): LinuxPacket? {

        if (!isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildPing(seq),
            LinuxRequestType.PING,
            0L,
            timeoutMs
        )
    }

    // ---------- 友好接口：调用方（UIService）只用这一层，不碰协议细节 ----------

    /**
     * 下一帧设备快照是否要强制重算一次 CPU 名称。
     *
     * 进性能页那一下置位，用掉就清：名称本身开机不变，只在用户"刚看这一页"时
     * 值得重新探一次（名称库换过、上层给的 SoC 事实更新了，都能反映出来）。
     * 每帧都重算是浪费，所以做成一次性请求，不排队、不立即单独发请求。
     */
    @Volatile
    private var cpuNameRefreshPending = false

    /** 请求下一帧设备快照重算一次 CPU 名称（静默置位，下一帧自动带出去）。 */
    fun requestCpuNameRefreshOnce() {
        cpuNameRefreshPending = true
    }

    /**
     * 取一帧设备快照的原始包（调试页用）。
     *
     * 请求措辞：`REQ <seq> 5 0x0 [键=值 ...]`，第四段之后是本帧的设备模型上下文
     * （SoC 型号 / 厂商 / 名称库路径），由 [CpuNameDatabase.snapshotArguments] 组装。
     * 应答是 v3 设备集合：每台设备一条 D 行（id + type），紧跟若干 F 行
     * （`字段=值`，或 `字段=!状态`），没有 P 行，所以这里不需要掩码，也不做范围筛选。
     *
     * 为什么要单独留这个入口：性能页只要解析后的那几个字段，
     * 调试页要能看清"这次到底收到了哪些设备、每个设备有哪些字段"，
     * 所以原包不能在里面被吃掉。
     *
     * @return 完整包；后端没就绪 / 超时 → null。半包照样返回，由调用方决定怎么显示
     */
    fun deviceSnapshotPacket(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_device_snapshot))

            return null
        }

        val seq = nextSeqOf()

        // 上下文参数随每一帧带出去（设备模型只有一个维护入口）；
        // 进性能页时多加一个 refresh_names=1，让服务端只把名称缓存清一次。
        val arguments = CpuNameDatabase.snapshotArguments(this).toMutableList()

        if (cpuNameRefreshPending) {

            cpuNameRefreshPending = false

            arguments += "refresh_names=1"
        }

        val packet = exchange(
            seq,
            LinuxProtocol.buildDeviceSnapshot(seq, arguments),
            LinuxRequestType.DEVICE_SNAPSHOT,
            0L,
            timeoutMs
        )

        if (packet != null && !packet.isOk) {
            append(AppStrings.s(R.string.lsvc_device_snapshot_discarded, packet.failureReason ?: packet.summary()))
        }

        return packet
    }

    /**
     * 取一帧设备快照（性能页用：只留 UI 消费的那几个字段）。
     *
     * @return 帧数据；包不完整 / 后端回 UNSUPPORTED（老版本后端）→ null
     */
    fun deviceSnapshot(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): PerformanceSnapshot? =
        PerformanceSnapshot.from(deviceSnapshotPacket(timeoutMs))

    /**
     * 取一包设备扩展快照（typeCode=6，设备详细信息页用）。
     *
     * 请求措辞：`REQ <seq> 6 0x0`，没有附加参数。应答全是 D/F 行：
     * `D id=cluster0 type=CPU_CLUSTER` 与 `D id=cpu0 type=CPU_CORE`，
     * 包头 count = D 行 + F 行总条数。
     *
     * 为什么不让调用方自己拼请求：seq 配对、超时清理、收包归属都在这一个类里，
     * 页面只该拿到"解析好的一帧"。
     *
     * @return 完整包；后端没就绪 / 超时 / 老后端回 UNSUPPORTED → null
     */
    fun extendedDeviceSnapshotPacket(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_device_ext))

            return null
        }

        val seq = nextSeqOf()

        val packet = exchange(
            seq,
            LinuxProtocol.buildDeviceExtendedSnapshot(seq),
            LinuxRequestType.DEVICE_EXTENDED_SNAPSHOT,
            0L,
            timeoutMs
        )

        if (packet != null && !packet.isOk) {
            append(AppStrings.s(R.string.lsvc_device_ext_discarded, packet.failureReason ?: packet.summary()))
        }

        return packet
    }

    /**
     * 取一包网络扩展快照（typeCode=8，网络页 / 网络详细信息页按需用）。
     *
     * 请求 `REQ <seq> 8 0x0`，没有附加参数。应答全是 D/F 行，按接口节点
     * 给 SSID / 链路代际 / 信号 / 无线协商速率。这里只负责收发，
     * “什么时候取、缓存多久”由页面管理器决定。
     *
     * @return 完整包；后端没就绪 / 超时 / 老后端回 UNSUPPORTED → null
     */
    fun networkDetailSnapshotPacket(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_device_ext))

            return null
        }

        val seq = nextSeqOf()

        val packet = exchange(
            seq,
            LinuxProtocol.buildDeviceNetworkDetail(seq),
            LinuxRequestType.DEVICE_NETWORK_DETAIL,
            0L,
            timeoutMs
        )

        if (packet != null && !packet.isOk) {
            append(
                AppStrings.s(
                    R.string.lsvc_device_ext_discarded,
                    packet.failureReason ?: packet.summary()
                )
            )
        }

        return packet
    }

    /**
     * 清洗好的网络扩展数据：node → [NetworkDetailSnapshot]。
     *
     * 页面只需要这一张表，不直接拼请求、不解析 D/F 行。
     */
    fun networkDetailSnapshot(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): Map<String, NetworkDetailSnapshot>? =
        NetworkDetailSnapshot.from(networkDetailSnapshotPacket(timeoutMs))

    /**
     * 取一次进程快照。
     *
     * 请求措辞：`REQ <seq> 1 <maskHex> <scope>` —— 第 5 个字段是范围，
     * 服务端在 mini 阶段就按它过滤，所以包里**只有范围内的行**。
     *
     * @param mask  要哪些统计项（`LinuxField.NAME or LinuxField.PID or ...`）；
     *              传 [LinuxField.NONE] 表示全都要
     * @param scope 全部 / 用户 / 系统（见 [ProcessScope]）
     * @return 完整应答包；没有后端 / 超时 → null
     */
    fun snapshot(
        mask: Long,
        scope: ProcessScope = ProcessScope.ALL,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_request))

            return null
        }

        val effective = if (mask == LinuxField.NONE) LinuxField.ALL else mask

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildQuery(seq, LinuxRequestType.QUERY_PROCESS, effective, scope.wire),
            LinuxRequestType.QUERY_PROCESS,
            effective,
            timeoutMs
        )
    }

    /** 服务能力自述（协议版本 / 字段数 / 支持掩码 / 自身 uid），客户端自检用。 */
    fun capabilities(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? =
        requestPackage(LinuxRequestType.QUERY_INFO, LinuxField.NONE, timeoutMs)

    /**
     * 取一次进程页专用轻量快照（typeCode=7）。
     *
     * 请求固定带 [LinuxField.PROCESS_OVERVIEW_MASK]，服务端复用进程采集但只读页面
     * 需要的这些字段（含「打开文件位置」用的可执行路径）。
     * 不带范围参数：进程页要全机进程，前台/后台/Android/Linux 的分类在 UIService 做。
     */
    fun processOverview(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (!isBackendReady) {
            append(AppStrings.s(R.string.lsvc_defer_request))

            return null
        }

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildQuery(
                seq,
                LinuxRequestType.PROCESS_OVERVIEW,
                LinuxField.PROCESS_OVERVIEW_MASK
            ),
            LinuxRequestType.PROCESS_OVERVIEW,
            LinuxField.PROCESS_OVERVIEW_MASK,
            timeoutMs
        )
    }

    /** 通道存活探测：true = 后端回了一个 OK 心跳。 */
    fun ping(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): Boolean =
        pingPackage(timeoutMs)?.isOk == true

    /**
     * 结束进程。
     *
     * @param pid        目标进程号
     * @param startTicks 该进程的启动时刻（快照里的 start_ticks），用来确认"还是同一个进程"。
     *                   **0 是合法值**（开机第 0 个 tick 起的进程，如 init）；负数 = 没有这个信息
     * @return 回执包；参数不全 / 没有后端 → null
     */
    fun killProcess(pid: Int, startTicks: Long, timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (pid <= 0 || startTicks < 0L) {
            append(AppStrings.s(R.string.lsvc_kill_rejected, pid, startTicks))

            return null
        }

        if (!isProcessAlive(backend)) {
            append(AppStrings.s(R.string.lsvc_kill_failed_not_running, pid))

            return null
        }

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildKill(seq, pid, startTicks),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /**
     * 结束进程树：先杀子孙、最后杀目标本身。
     *
     * @param pid        目标进程
     * @param startTicks 启动时刻（身份校验，缺了或对不上都不动手）
     */
    fun killProcessTree(pid: Int, startTicks: Long, timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (pid <= 0 || startTicks < 0L) {

            append(AppStrings.s(R.string.lsvc_kill_rejected, pid, startTicks))

            return null
        }

        if (!isProcessAlive(backend)) {

            append(AppStrings.s(R.string.lsvc_kill_failed_not_running, pid))

            return null
        }

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildKillTree(seq, pid, startTicks),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /**
     * 设置 nice 值。
     *
     * 后端会先核对身份再 setpriority；调高优先级（让 nice 变小）需要 CAP_SYS_NICE，
     * 普通身份会被 EPERM 拒绝 —— 回执里带 errno，调用方据此说清原因。
     */
    fun setProcessPriority(
        pid: Int,
        startTicks: Long,
        nice: Int,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): LinuxPacket? {

        if (pid <= 0 || startTicks < 0L || nice !in -20..19) return null

        if (!isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildSetPriority(seq, pid, startTicks, nice),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /** 设置 CPU 亲和性：mask 第 n 位 = 允许在 CPU n 上运行（0 视为参数错误）。 */
    fun setProcessAffinity(
        pid: Int,
        startTicks: Long,
        mask: Long,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): LinuxPacket? {

        if (pid <= 0 || startTicks < 0L || mask == 0L) return null

        if (!isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildSetAffinity(seq, pid, startTicks, mask),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /** 读调度状态（nice / 策略 / 亲和性 / 线程数），对话框里显示"当前值"用。 */
    fun schedInfo(pid: Int, timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (pid <= 0 || !isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildSchedInfo(seq, pid),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /** 读等待链：每线程一行（tid / 状态 / wchan / syscall / 线程名）。 */
    fun waitChain(pid: Int, timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? {

        if (pid <= 0 || !isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildWaitChain(seq, pid),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /**
     * 写一份精简 native 内存转储（ELF core，只含可读映射）。
     *
     * @param path 输出文件绝对路径（不能含空格；由 UIService 放在应用私有目录下）
     */
    fun memoryDump(
        pid: Int,
        startTicks: Long,
        path: String,
        timeoutMs: Long = MEMORY_DUMP_TIMEOUT_MS
    ): LinuxPacket? {

        if (pid <= 0 || startTicks < 0L || path.isBlank()) return null

        if (!isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildMemoryDump(seq, pid, startTicks, path),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /**
     * 创建实时内核转储。
     *
     * @param mode  1 = 完整内核内存（/proc/kcore），2 = 内核栈
     * @param path  输出文件绝对路径（不能含空格）
     * @param flags bit0 = 低内存时中止，bit1 = 捕获用户页面
     */
    fun kernelDump(
        mode: Int,
        path: String,
        flags: Int,
        timeoutMs: Long = KERNEL_DUMP_TIMEOUT_MS
    ): LinuxPacket? {

        if (mode !in 1..2 || path.isBlank()) return null

        if (!isProcessAlive(backend)) return null

        val seq = nextSeqOf()

        return exchange(
            seq,
            LinuxProtocol.buildKernelDump(seq, mode, path, flags),
            LinuxRequestType.CONTROL,
            0L,
            timeoutMs
        )
    }

    /** 让后端丢掉采样基准，下一轮快照重新建立（增量字段会先回一轮 NO_BASELINE）。 */
    fun reinitialize(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? =
        controlPackage(LinuxControlCode.REINIT, "", timeoutMs)    /** 后端内部状态（已处理请求数、基准状态等）。 */
    fun dumpState(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? =
        controlPackage(LinuxControlCode.DUMP_STATE, "", timeoutMs)

    /** 请求后端优雅退出（回执后自己收循环）；调用方随后再 destroy 进程。 */
    fun requestShutdown(timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS): LinuxPacket? =
        controlPackage(LinuxControlCode.SHUTDOWN, "", timeoutMs)

    /** 后端是否已经进读取循环（收到 READY）。 */
    val isBackendReady: Boolean
        get() = isBackendRunning && backendReady

    /** 分配请求序号（seq 0 保留给"无序号"的意思，从 1 开始）。 */
    private fun nextSeqOf(): Long = synchronized(requestLock) { ++nextSeq }

    /**
     * 请求-应答的公共实现：登记槽 -> 写管道 -> 等 latch -> 收尾。
     *
     * 抽出来的原因：查询与控制原本是两份几乎一样的代码，改一处漏一处就会出现
     * "查询有超时清理、控制没有"这类泄漏（pending 表越用越大）。
     *
     * @param seq 本次请求序号（已由调用方分配并写进 [requestText]）
     * @return 配对成功的包；发送失败 / 超时 / 后端先退出 → null
     */
    private fun exchange(
        seq: Long,
        requestText: String,
        typeCode: Int,
        mask: Long,
        timeoutMs: Long
    ): LinuxPacket? = synchronized(exchangeLock) {

        exchangeLocked(seq, requestText, typeCode, mask, timeoutMs)
    }

    /**
     * [exchange] 的实际实现；调用方已持有 [exchangeLock]。
     */
    private fun exchangeLocked(
        seq: Long,
        requestText: String,
        typeCode: Int,
        mask: Long,
        timeoutMs: Long
    ): LinuxPacket? {

        if (!isProcessAlive(backend)) {
            append(AppStrings.s(R.string.lsvc_request_failed_not_running, LinuxRequestType.nameOf(typeCode)))

            return null
        }

        val slot = PendingRequest(typeCode, mask)

        synchronized(requestLock) { pending[seq] = slot }

        if (!writeLine(requestText)) {
            synchronized(requestLock) { pending.remove(seq) }

            return null
        }

        val answered = try {
            slot.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // 调用方线程被中断（例如页面退出、线程池关闭）：恢复中断标记并按"没拿到"返回
            Thread.currentThread().interrupt()

            false
        }

        synchronized(requestLock) {
            pending.remove(seq)

            if (activePending === slot) activePending = null
        }

        if (!answered) {
            append(
                AppStrings.s(R.string.lsvc_request_timeout, seq, LinuxRequestType.nameOf(typeCode), LinuxField.describe(mask))
            )

            return null
        }

        val packet = slot.packet

        append(AppStrings.s(R.string.lsvc_reply, packet?.summary() ?: AppStrings.s(R.string.lsvc_empty_packet, seq)))

        return packet
    }

    /**
     * 读线程每收到一行就调一次：认出 `READY` / `PKG` / `P` / `I`，喂给对应的接收槽。
     *
     * 不认识的行走原路——已经进了原始输出缓冲（调试页照旧可见），不影响协议。
     * 重要原则：**协议行只在"能确定归属"时才处理**，宁可丢一行脏数据，
     * 也不能把别人的 P 行塞进当前包（那会让表格混进别的进程，F-17）。
     */
    private fun consumeProtocolLine(line: String) {

        // 0) 就绪握手：`READY` 单独一行，表示后端已经进读取循环（F-12）
        if (line.trim() == LinuxProtocol.READY_LINE) {

            backendReady = true

            append(AppStrings.s(R.string.lsvc_backend_ready))

            return
        }

        // ① 包头：`PKG <seq> <isFromSvc> <type> <mask> <status> <count>`
        val header = LinuxProtocol.parseHeader(line)

        if (header != null) {

            val slot = synchronized(requestLock) { pending[header.seq] }

            if (slot == null) {
                // 没人等这个 seq：可能是超时后迟到的应答，记一笔就扔，别影响后续流程
                append(AppStrings.s(R.string.lsvc_orphan_reply, header.seq))

                return
            }

            // 上一个包还没收满就来了新包头：说明服务端少发了 P 行。
            // 这里必须先把它按"不完整"收尾，否则它的 P 行会被算到新包头名下。
            val interrupted = synchronized(requestLock) {
                val previous = activePending

                activePending = null

                previous
            }

            if (interrupted != null && !interrupted.finished) {

                append(
                    AppStrings.s(R.string.lsvc_interrupted_packet, interrupted.header?.seq ?: -1L, interrupted.payloadLines, interrupted.header?.count ?: -1)
                )

                finishSlot(interrupted)
            }

            synchronized(requestLock) {
                slot.header = header
                slot.raw.add(line)
                activePending = slot
            }

            // 设备快照例外：它的 count 记的是"后面数据行的条数"，见到包头只是开头；
            // 失败包（UNSUPPORTED 等）本来就没有数据行，见到包头就得收尾，
            // 否则要白等满一个超时。设备扩展快照（6）与 5 是同一套收包约定，
            // 必须一起放进来 —— 漏了它，count>0 的成功包会被当成"以包头收尾"的半包。
            if (header.typeCode == LinuxRequestType.DEVICE_SNAPSHOT ||
                header.typeCode == LinuxRequestType.DEVICE_EXTENDED_SNAPSHOT ||
                header.typeCode == LinuxRequestType.DEVICE_NETWORK_DETAIL
            ) {

                if (header.status != LinuxPacketStatus.OK || header.count <= 0) {
                    finishSlot(slot)
                }
            } else if (header.count <= 0) {
                finishSlot(slot)
            }

            return
        }

        // 后端启动时、READY 之前会打印一行 `I pid=<getpid()>`：这是后端自身的 PID。
        // 必须只在这个窗口里收：之后的控制回执也会打印 `I pid=<目标 pid>`（那是被杀者，
        // 不是后端自己），如果无条件覆盖，就会把“结束主进程”误判成“结束服务”。
        if (line.startsWith("${LinuxProtocol.INFO_PREFIX} ")) {

            val startupInfo = LinuxProtocol.parseInfoLine(line)

            if (startupInfo != null &&
                !backendReady &&
                backendPidValue <= 0 &&
                startupInfo.first == "pid"
            ) {
                startupInfo.second.trim().toIntOrNull()?.let { reported ->
                    if (reported > 0) backendPidValue = reported
                }
            }
        }

        val current = synchronized(requestLock) { activePending } ?: return

        // ② 进程行：`P <pid> k=v k=v ...`
        if (line.startsWith("${LinuxProtocol.PROC_PREFIX} ")) {

            val record = LinuxProtocol.parseProcessLine(line)

            if (record == null) {
                append(AppStrings.s(R.string.lsvc_process_line_parse_failed, line))

                return
            }

            val reached = synchronized(requestLock) {
                current.processes.add(record)
                current.raw.add(line)
                current.payloadLines++

                val count = current.header?.count ?: 0

                current.payloadLines >= count
            }

            if (reached) finishSlot(current)

            return
        }

        // ③ 信息行：`I k=v`
        if (line.startsWith("${LinuxProtocol.INFO_PREFIX} ")) {

            val pair = LinuxProtocol.parseInfoLine(line)

            if (pair == null) return

            var reached = false

            synchronized(requestLock) {
                current.info[pair.first] = pair.second
                current.raw.add(line)
                current.payloadLines++

                val header = current.header

                // 设备快照没有 P 行，靠数据行收满 count 判断收完（老后端是 I 行，新后端是 D/F 行）
                reached = header != null && current.payloadLines >= header.count
            }

            if (reached) finishSlot(current)

            return
        }

        // ④ 设备头：`D id=cpu0 type=CPU`
        if (line.startsWith("${LinuxProtocol.DEVICE_PREFIX} ")) {

            val pair = LinuxProtocol.parseDeviceLine(line)

            if (pair == null) {
                append(AppStrings.s(R.string.lsvc_device_header_parse_failed, line))

                return
            }

            var reached = false

            synchronized(requestLock) {
                // 上一台设备到此结束，提交进列表；这台先挂成正在接收的那一台
                current.currentDevice?.let { current.devices.add(it.build()) }

                current.currentDevice = PendingRequest.DeviceBuilder(pair.first, pair.second)

                current.raw.add(line)
                current.payloadLines++

                reached = current.header != null &&
                    current.payloadLines >= (current.header?.count ?: 0)
            }

            if (reached) finishSlot(current)

            return
        }

        // ⑤ 设备字段：`F key=value`
        if (line.startsWith("${LinuxProtocol.DEVICE_FIELD_PREFIX} ")) {

            val pair = LinuxProtocol.parseDeviceFieldLine(line)

            if (pair == null) return

            var reached = false

            synchronized(requestLock) {
                // 没有设备头的字段行无处可归：丢掉比塞给上一台设备更安全
                val builder = current.currentDevice ?: return@synchronized

                val value = pair.second

                if (value.startsWith("!")) {
                    builder.statuses[pair.first] = value.substring(1)
                } else {
                    builder.fields[pair.first] = value
                }

                current.raw.add(line)
                current.payloadLines++

                reached = current.header != null &&
                    current.payloadLines >= (current.header?.count ?: 0)
            }

            if (reached) finishSlot(current)

            return
        }

        // 其它行（启动标识、身份自检、错误提示……）只留在原始日志里
    }

    /**
     * 收尾一个接收槽：组装成 [LinuxPacket]、放行等待方。
     *
     * 幂等：包头（count=0）与最后一条 P 行可能都触发一次，只有第一次生效。
     * complete 的判据是"收满 count 条 P 行"：少一条就是半包，调用方必须知道（F-06）。
     */
    private fun finishSlot(slot: PendingRequest) {

        val header = slot.header ?: return

        val processes: List<LinuxProcessRecord>
        val info: Map<String, String>
        val devices: List<LinuxDevice>
        val payloadLines: Int
        val raw: List<String>

        synchronized(requestLock) {

            if (slot.finished) return

            slot.finished = true

            if (activePending === slot) activePending = null

            // 最后一段设备还没被下一个 D 行提交（包结束在设备中间）：收尾时补上
            slot.currentDevice?.let { slot.devices.add(it.build()) }

            slot.currentDevice = null

            processes = slot.processes.toList()
            info = slot.info.toMap()
            devices = slot.devices.toList()
            payloadLines = slot.payloadLines
            raw = slot.raw.toList()
        }

        // 完整判据：数据行条数够 count 才算完整（P / I / D / F 都计入）
        val complete = payloadLines >= header.count

        if (!complete) {

            append(
                AppStrings.s(R.string.lsvc_packet_incomplete_detail, header.seq, payloadLines, header.count)
            )
        }

        slot.packet = LinuxPacket(
            seq = header.seq,
            isFromSvc = header.isFromSvc,
            typeCode = header.typeCode,
            mask = header.mask,
            status = header.status,
            processes = processes,
            info = info,
            devices = devices,
            raw = raw,
            complete = complete
        )

        slot.latch.countDown()
    }

    /**
     * 后端没了 / 正在停：把所有在途请求立刻放行（返回 null），
     * 免得页面线程还要白等满一个超时。
     */
    private fun failAllPending(reason: String) {

        val slots = synchronized(requestLock) {

            val list = pending.values.toList()

            pending.clear()

            activePending = null

            list
        }

        if (slots.isEmpty()) return

        append(AppStrings.s(R.string.lsvc_fail_all, reason, slots.size))

        slots.forEach { it.latch.countDown() }
    }

    // ============================================================
    // 内部实现
    // ============================================================

    /** 把当前输出缓冲拼成给人看的文本；空缓冲时给出明确状态。 */
    private fun snapshot(): String {
        val recent = synchronized(lineLock) {
            lines.toList()
        }

        if (recent.isEmpty()) {
            return if (isBackendRunning) AppStrings.s(R.string.lsvc_backend_no_output) else AppStrings.s(R.string.lsvc_backend_not_started)
        }

        val header = when {

            !isBackendRunning -> AppStrings.s(R.string.lsvc_backend_exited, backendIdentityText)

            backendPrivileged -> AppStrings.s(R.string.lsvc_backend_running_identity, backendIdentityText)

            else -> AppStrings.s(R.string.lsvc_backend_running_app)
        }

        return (listOf(header) + recent).joinToString("\n")
    }

    /**
     * 后台读 stdout：一行一行往缓冲里追加，进程结束（EOF）时线程自然退出。
     *
     * 三个保护（对应 F-02 / F-10 / F-11）：
     * - 每起一次进程都把 ready 归零：上一轮进程的 READY 不能继承给新进程；
     * - 超长行直接丢弃：一行几 MB 的脏数据会把解析器和日志缓冲一起拖垮；
     * - 读到 EOF = 通道已断：立刻放行在途请求，别让页面白等一个超时。
     */
    private fun startReader(process: Process) {
        backendReady = false

        // 新进程必须重新等它自己的 `I pid`；上一轮后端的 PID 不能继承。
        backendPidValue = -1

        synchronized(requestLock) { activePending = null }

        val thread = Thread {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break

                        if (line.length > LinuxProtocol.MAX_LINE_LENGTH) {
                            append(
                                AppStrings.s(R.string.lsvc_line_too_long, line.length, LinuxProtocol.MAX_LINE_LENGTH)
                            )

                            continue
                        }

                        // 先进原始日志（调试页与排错用），再做协议解析（v2 请求包）
                        append(line)

                        consumeProtocolLine(line)
                    }
                }
            } catch (e: Exception) {
                append(AppStrings.s(R.string.lsvc_read_output_interrupted, e.message ?: ""))
            }

            // 管道读完 = 后端没了：把还在等应答的请求立刻放行，别让页面白等超时
            backendReady = false

            failAllPending(AppStrings.s(R.string.lsvc_output_pipe_closed))

            // 走到这里说明管道读完：要么后端按 SHUTDOWN 退出，要么被 destroy，要么崩了
            append(AppStrings.s(R.string.lsvc_backend_exited_code, runCatching { process.exitValue() }.getOrDefault(-1)))

            Log.i(TAG, "Linux backend 输出管道已关闭")
        }

        thread.name = "LinuxBackendReader"
        thread.isDaemon = true
        thread.start()

        reader = thread
    }

    /** 追加一行到环形缓冲（线程安全）。 */
    private fun append(line: String) {
        synchronized(lineLock) {
            lines.addLast(line)

            while (lines.size > KEEP_LINES) {
                lines.removeFirst()
            }
        }
    }
}

/**
 * CPU / SoC 名称库的安装与 SoC 事实读取。
 *
 * 为什么放在 Kotlin 侧：assets 只有 Framework 读得到，而查表由 ELF 侧的 C 代码做。
 * 这里负责两件事：把库文件刷到「ELF 也读得到」的目录，读出 SoC 型号与厂商，
 * 启动 ELF 时作为命令行参数一起传过去（见 main.c 的 parse_startup_arguments）。
 *
 * 目录选择：
 *   1. getExternalFilesDir(null)：/storage/emulated/0/Android/data/<包名>/files
 *      —— shell / root 身份起的 ELF 通常读得到，首选；
 *   2. 外部目录不可用（没挂载 / 被限制）时退到 filesDir：应用自身身份读得到，
 *      最差就是库用不上，名称回退成「厂商 + 大写型号」，不影响功能。
 *
 * 每次启动都覆盖一遍：APK 里的版本永远最新，不存在读到上次旧文件的问题。
 */
object CpuNameDatabase {

    /** APK 里放的位置（app/src/main/assets/CPUNAME.txt）。 */
    private const val ASSET_NAME = "CPUNAME.txt"

    /** 落盘后的文件名；ELF 只认传过去的路径，不关心名字。 */
    private const val FILE_NAME = "CPUNAME.txt"

    /** 请求键名（与 main.c 的 apply_device_context 逐个匹配）。 */
    private const val KEY_MODEL = "soc_model"

    private const val KEY_MANUFACTURER = "soc_manufacturer"

    /** 旧平台代号（ro.board.platform），ELF 只在 SoC 型号缺失时整串查表。 */
    private const val KEY_BOARD_PLATFORM = "board_platform"

    private const val KEY_DATABASE = "cpu_name_db"

    /**
     * 已落盘的路径。
     *
     * 库文件是 APK 自带的，运行期不会变，所以复制一次就复用；
     * 每帧快照都写两遍盘纯属浪费。库换过时调 [refresh] 清掉。
     */
    @Volatile
    private var installedPaths: List<String>? = null

    /** SoC 事实会被后台启动线程读，缓存一份就够。 */
    @Volatile
    private var cachedSocFacts: Pair<String, String>? = null

    @Volatile
    private var cachedBoardPlatform: String? = null

    /**
     * 把 assets 里的名称库复制到私有目录，外部目录与应用内部目录各放一份。
     *
     * 两份的作用不一样：
     *   外部私有目录（getExternalFilesDir）：shell / root 身份起的 ELF 读得到；
     *   应用内部 files 目录：应用自身身份起的 ELF 读得到。
     * 两个路径都传给 ELF，它按顺序试，换身份起进程也不需要换配置。
     *
     * 先写 .tmp 再 rename：ELF 不会读到半个文件。
     *
     * @return 成功落盘的路径列表；全部失败返回空列表（调用方就不传 --cpu-name-db）
     */
    fun install(context: Context): List<String> {

        installedPaths?.let { return it }

        val directories = buildList {

            context.getExternalFilesDir(null)?.let { add(it) }

            add(context.filesDir)
        }

        val paths = directories.distinct().mapNotNull { copyAsset(context, it) }

        if (paths.isNotEmpty()) {
            installedPaths = paths
        }

        return paths
    }

    /** 把单个文件刷到目标目录；失败返回 null。 */
    private fun copyAsset(context: Context, directory: File): String? = runCatching {

        val destination = File(directory, FILE_NAME)

        val temporary = File(directory, "$FILE_NAME.tmp")

        context.assets.open(ASSET_NAME).use { input ->

            temporary.outputStream().use { output ->

                input.copyTo(output)

                output.flush()
            }
        }

        if (destination.exists() && !destination.delete()) {

            temporary.delete()

            return@runCatching null
        }

        if (!temporary.renameTo(destination)) {

            temporary.delete()

            return@runCatching null
        }

        destination.absolutePath

    }.getOrNull()

    /**
     * SoC 型号与厂商的原始值：第一项 model，第二项 manufacturer。
     *
     * 优先 Build.SOC_MODEL / Build.SOC_MANUFACTURER（API 31 起的官方接口），
     * 读不到再退到 getprop 的同名属性 —— 官方接口本来就是读它们。
     * 厂商常见值是 QTI；厂商规范化由 ELF 侧做，这里只给事实。
     */
    fun socFacts(): Pair<String, String> {

        cachedSocFacts?.let { return it }

        val model = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""

        val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else ""

        return Pair(
            model.ifEmpty { readProperty("ro.soc.model") },
            manufacturer.ifEmpty { readProperty("ro.soc.manufacturer") }
        ).also { cachedSocFacts = it }
    }

    /** 旧平台代号；只传原始事实，不在这里推断任何商品名。 */
    private fun boardPlatform(): String {

        cachedBoardPlatform?.let { return it }

        return readProperty("ro.board.platform").also { cachedBoardPlatform = it }
    }

    /**
     * 一次设备快照请求要带的上下文参数（`键=值`，值已转义）。
     *
     * 走设备快照而不走进程启动参数，是为了让设备模型只有一个维护入口：
     * 上层数据变了，下一帧快照就带上新值，ELF 不必重启。
     * 目前含名称库路径、SoC 型号/厂商与旧平台代号，后续 Android 侧字段也加在这里。
     *
     * 缺哪项就不传哪项：ELF 按「这次没有这项信息」处理，少一个键也能出错快照。
     */
    fun snapshotArguments(context: Context): List<String> {

        val arguments = mutableListOf<String>()

        install(context).forEach { path -> arguments += "$KEY_DATABASE=${encodeWireValue(path)}" }

        val facts = socFacts()

        if (facts.first.isNotEmpty()) {
            arguments += "$KEY_MODEL=${encodeWireValue(facts.first)}"
        }

        if (facts.second.isNotEmpty()) {
            arguments += "$KEY_MANUFACTURER=${encodeWireValue(facts.second)}"
        }

        val boardPlatform = boardPlatform()

        if (boardPlatform.isNotEmpty()) {
            arguments += "$KEY_BOARD_PLATFORM=${encodeWireValue(boardPlatform)}"
        }

        return arguments
    }

    /** 丢弃已落盘路径的缓存，下次 [install] 重新复制（库文件换过时用）。 */
    fun refresh(context: Context): List<String> {

        installedPaths = null

        return install(context)
    }

    /**
     * 把值转成协议里能带的形式。
     *
     * 请求用空格分字段，所以空格、等号、百分号本身与控制字符都写成 %XX，
     * C 侧 decode_request_value 按同一套规则解回来。
     */
    private fun encodeWireValue(value: String): String {

        val builder = StringBuilder(value.length)

        for (character in value) {

            if (character == '%' || character == ' ' || character == '=' || character.code < 0x20
                || character.code > 0x7e) {

                val code = character.code.toString(16).uppercase().padStart(2, '0')

                builder.append('%').append(code)
            } else {

                builder.append(character)
            }
        }

        return builder.toString()
    }

    /** 读一条系统属性；getprop 不存在 / 被拦 / 读空都返回空串。 */
    private fun readProperty(name: String): String = runCatching {

        val process = Runtime.getRuntime().exec(arrayOf("getprop", name))

        val text = process.inputStream.bufferedReader().use { it.readText() }.trim()

        process.waitFor()

        text

    }.getOrDefault("")
}
