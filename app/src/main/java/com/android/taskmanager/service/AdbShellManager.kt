package com.android.taskmanager.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.android.taskmanager.service.AdbShellServer.OP_DESTROY
import com.android.taskmanager.service.AdbShellServer.OP_EXIT_VALUE
import com.android.taskmanager.service.AdbShellServer.OP_OPEN
import com.android.taskmanager.service.AdbShellServer.OP_PING
import com.android.taskmanager.service.AdbShellServer.OP_READ
import com.android.taskmanager.service.AdbShellServer.OP_STOP
import com.android.taskmanager.service.AdbShellServer.OP_WAIT
import com.android.taskmanager.service.AdbShellServer.OP_WRITE
import com.android.taskmanager.service.AdbShellServer.PORT
import com.android.taskmanager.service.AdbShellServer.STATUS_AUTH_FAILED
import com.android.taskmanager.service.AdbShellServer.STATUS_CHALLENGE
import com.android.taskmanager.service.AdbShellServer.STATUS_EOF
import com.android.taskmanager.service.AdbShellServer.STATUS_ERROR
import com.android.taskmanager.service.AdbShellServer.STATUS_OK
import com.android.taskmanager.service.AdbShellServer.STATUS_TIMEOUT
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 当前 ADB Shell 通道的状态。
 *
 * [uid] 由服务端自己上报：普通 adb = 2000，`adb root` = 0。
 * [root] 就是 uid == 0 的便捷标记；界面仍然建议把它显示成 ADB(Shell)，
 * 而不是单独叫 root，因为用户选择的是"由 ADB 拉起的 shell 通道"。
 */
data class AdbShellStatus(
    val available: Boolean = false,
    val uid: Int = -1,
    val root: Boolean = false,
    val device: String = ""
)

/**
 * ADB Shell 通道客户端。
 *
 * 它只做两件事：
 * - 检查"用户是否已经通过 adb 把本应用自己的服务端拉起来"；
 * - 把需要提权的进程交给那个服务端启动，并代理 stdin / stdout / stderr。
 *
 * 服务端见 [AdbShellServer]。主应用本身仍然是普通应用 UID；只有服务端和它启动的
 * 子进程是 uid 2000 / 0。这与 Shizuku 的"远程进程"语义一致，但不再依赖任何外部管理器。
 */
object AdbShellManager {

    private const val PREFS = "adb_shell_bridge"
    private const val KEY_TOKEN = "token"

    private const val CONNECT_TIMEOUT_MS = 1_500
    private const val HANDSHAKE_TIMEOUT_MS = 3_000
    private const val RESPONSE_TIMEOUT_MS = 3_000
    private const val STATUS_TTL_MS = 2_000L

    private const val NONCE_BYTES = 16
    private const val HMAC_BYTES = 32
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private val SERVER_DOMAIN = "TM-ADB-SERVER".toByteArray(StandardCharsets.UTF_8)
    private val CLIENT_DOMAIN = "TM-ADB-CLIENT".toByteArray(StandardCharsets.UTF_8)

    private val lock = Any()

    @Volatile
    private var token: String = ""

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var lastStatusAt: Long = 0L

    private val refreshing = AtomicBoolean(false)

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val _status = MutableStateFlow(AdbShellStatus())

    /** 界面只读的缓存状态；真正的探测走 [refreshStatus] / [refreshStatusAsync]。 */
    val status: StateFlow<AdbShellStatus> = _status

    /** 在 UIService 创建时调用一次：读取（或生成）本机握手 token。 */
    fun initialize(context: Context) {

        if (initialized) return

        synchronized(lock) {

            if (initialized) return

            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            token = prefs.getString(KEY_TOKEN, null)
                ?.takeIf { it.isNotBlank() }
                ?: generateToken().also {
                    prefs.edit().putString(KEY_TOKEN, it).apply()
                }

            initialized = true
        }
    }

    /** 当前缓存状态，不发起网络请求。 */
    fun cachedStatus(): AdbShellStatus = _status.value

    /**
     * 同步探测一次；只应在后台线程调用。
     *
     * @param force false 时复用 [STATUS_TTL_MS] 内的结果，避免设置页 400ms 轮询打爆本地端口。
     */
    fun refreshStatus(force: Boolean = true): AdbShellStatus {

        val now = SystemClock.elapsedRealtime()

        if (!force && now - lastStatusAt < STATUS_TTL_MS) {
            return _status.value
        }

        val result = ping()

        _status.value = result
        lastStatusAt = SystemClock.elapsedRealtime()

        return result
    }

    /** 后台探测，结果切回主线程回调；2 秒内复用缓存，重复调用会合并成一次。 */
    fun refreshStatusAsync(onResult: ((AdbShellStatus) -> Unit)? = null) {

        if (!refreshing.compareAndSet(false, true)) {

            onResult?.let { mainHandler.post { it(_status.value) } }

            return
        }

        Thread {

            val result = try {
                // 设置页 400ms 轮询一次：这里必须尊重 TTL，否则会持续 ping 本地端口
                refreshStatus(force = false)
            } catch (e: Throwable) {
                AdbShellStatus()
            } finally {
                refreshing.set(false)
            }

            onResult?.let { mainHandler.post { it(result) } }

        }.apply {
            isDaemon = true
            name = "TMAdbShellProbe"
            start()
        }
    }

    /**
     * 以服务端身份启动一个进程。
     *
     * 返回的对象实现标准 [Process] 接口，因此 LinuxService / AndroidService 现有的
     * stdin / stdout / waitFor / destroy 逻辑不需要另写一套。
     */
    fun newShellProcess(command: List<String>): Process? {

        if (command.isEmpty()) return null

        return try {

            openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                output.writeInt(OP_OPEN)
                output.writeInt(command.size)

                command.forEach { output.writeUTF(it) }

                output.writeUTF("")
                output.flush()

                val status = input.readInt()

                if (status != STATUS_OK) return null

                val handle = input.readInt()

                RemoteShellProcess(this, handle)
            }

        } catch (e: Throwable) {
            null
        }
    }

    /** 停止用户手动拉起的服务端。 */
    fun stopCommand(): String =
        "adb shell pkill -f '${AdbShellServer::class.java.name}'"

    /**
     * 应用内直接请求服务端退出。
     *
     * 服务端会在回包之后收掉子进程并关闭监听端口；这里成功后立刻把缓存状态清零，
     * 设置页下一次轮询就会从“停止”变回“查看操作”。
     *
     * @return true = 服务端确认收到停止请求；false = 连不上 / 服务端拒绝
     */
    fun stopServer(): Boolean {

        val acknowledged = try {

            openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                output.writeInt(OP_STOP)
                output.flush()

                input.readInt() == STATUS_OK
            }

        } catch (e: Throwable) {
            false
        }

        // 服务端可能已经收掉监听端口并退出，客户端晚一步没读到应答。
        // 这时再 ping 一次：确认真的连不上，就按“已停止”处理，而不是弹操作指引让用户重复操作。
        var stillRunning = if (acknowledged) {
            false
        } else {
            runCatching { refreshStatus(force = true).available }.getOrDefault(true)
        }

        // 覆盖安装不会替换已经在跑的服务端进程；旧进程不认识 OP_STOP 时，上面的请求会失败。
        // 这里再借它本来就支持的 OP_OPEN 通道，让服务端自己拉起一个子 shell 杀掉父进程，
        // 这样用户点“停止”时不会因为服务端是旧版本而被弹回手动命令弹窗。
        if (!acknowledged && stillRunning) {

            forceStopLegacyServer()

            for (attempt in 0 until 6) {

                Thread.sleep(250L)

                stillRunning = runCatching { refreshStatus(force = true).available }
                    .getOrDefault(true)

                if (!stillRunning) break
            }
        }

        if (!stillRunning) {
            _status.value = AdbShellStatus()
            lastStatusAt = SystemClock.elapsedRealtime()
        }

        return !stillRunning
    }

    /**
     * 兼容旧版服务端：旧进程没有 OP_STOP，但一定有 OP_OPEN。
     *
     * 让服务端启动 `/system/bin/sh -c "kill -9 $PPID"`；这个 shell 的父进程就是服务端，
     * 因此即使服务端是 uid 0、主应用无权直接 kill，也能由它自己的子进程结束它。
     *
     * 服务端可能在回包前就被杀掉，所以读应答失败不算异常；最终是否停止以随后的 ping 为准。
     */
    private fun forceStopLegacyServer(): Boolean {

        return try {

            openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                output.writeInt(OP_OPEN)
                output.writeInt(3)
                output.writeUTF("/system/bin/sh")
                output.writeUTF("-c")
                output.writeUTF("kill -9 \$PPID")
                output.writeUTF("")
                output.flush()

                runCatching { input.readInt() }

                true
            }

        } catch (e: Throwable) {
            false
        }
    }

    /**
     * 生成给用户复制的启动命令。
     *
     * 先切到 adb shell，再赋值 CLASSPATH，避免 `$(pm path ...)` 被电脑侧 shell 抢先展开。
     * `nohup` + `&` 让服务端在 adb 会话退出后继续活着；如果设备没有 nohup，
     * 去掉 nohup 只留 `&` 也能启动，但更容易被会话退出带走。
     */
    fun startCommand(context: Context): String {

        initialize(context)

        val currentToken = token

        val appUid = android.os.Process.myUid()

        val className = AdbShellServer::class.java.name

        return buildString {

            appendLine("adb shell")
            appendLine(
                "CLASSPATH=\$(pm path ${context.packageName} | head -n1 | sed 's/^package://') " +
                    "nohup app_process /system/bin $className $currentToken $appUid >/dev/null 2>&1 &"
            )
            // 服务端起好后再把主界面带到前台，用户执行完命令就能直接在手机上看到应用。
            appendLine(
                "am start -n ${context.packageName}/.MainActivity >/dev/null 2>&1"
            )
            append("exit")
        }
    }

    /** 内部：读一段数据；null 表示 EOF。 */
    internal fun read(handle: Int, stream: Int, maxBytes: Int): ByteArray? {

        return openSocket(0).use { socket ->

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            output.writeInt(OP_READ)
            output.writeInt(handle)
            output.writeInt(stream)
            output.writeInt(maxBytes)
            output.flush()

            when (val status = input.readInt()) {

                STATUS_EOF -> null

                STATUS_OK -> {
                    val length = input.readInt()

                    if (length <= 0) {
                        ByteArray(0)
                    } else {
                        ByteArray(length).also { input.readFully(it) }
                    }
                }

                STATUS_ERROR -> throw IOException(readError(input))

                else -> throw IOException("ADB Shell read 失败：status=$status")
            }
        }
    }

    /** 内部：写一段 stdin；失败抛 IOException。 */
    internal fun write(handle: Int, bytes: ByteArray) {

        openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            output.writeInt(OP_WRITE)
            output.writeInt(handle)
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()

            val status = input.readInt()

            if (status != STATUS_OK) throw IOException(readError(input))
        }
    }

    /** 内部：等待进程退出；timeoutMs <= 0 表示无限等待。null = 超时。 */
    internal fun waitFor(handle: Int, timeoutMs: Long): Int? {

        openSocket(0).use { socket ->

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            output.writeInt(OP_WAIT)
            output.writeInt(handle)
            output.writeLong(timeoutMs)
            output.flush()

            return when (val status = input.readInt()) {

                STATUS_OK -> input.readInt()

                STATUS_TIMEOUT -> null

                STATUS_ERROR -> throw IOException(readError(input))

                else -> throw IOException("ADB Shell wait 失败：status=$status")
            }
        }
    }

    /** 内部：非阻塞读取退出码；进程还在跑时抛 IllegalThreadStateException。 */
    internal fun exitValue(handle: Int): Int {

        openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            output.writeInt(OP_EXIT_VALUE)
            output.writeInt(handle)
            output.flush()

            val status = input.readInt()

            if (status != STATUS_OK) {
                throw IllegalThreadStateException("process hasn't exited")
            }

            return input.readInt()
        }
    }

    /** 内部：销毁远程子进程。 */
    internal fun destroy(handle: Int) {

        runCatching {

            openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

                val output = DataOutputStream(socket.getOutputStream())

                output.writeInt(OP_DESTROY)
                output.writeInt(handle)
                output.flush()

                DataInputStream(socket.getInputStream()).readInt()
            }
        }
    }

    // ========================================================
    // 底层协议
    // ========================================================

    private fun ping(): AdbShellStatus {

        return try {

            openSocket(RESPONSE_TIMEOUT_MS).use { socket ->

                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                output.writeInt(OP_PING)
                output.flush()

                val status = input.readInt()

                if (status == STATUS_AUTH_FAILED) return AdbShellStatus()
                if (status != STATUS_OK) return AdbShellStatus()

                val uid = input.readInt()
                val root = input.readBoolean()
                val device = input.readUTF()

                AdbShellStatus(
                    available = true,
                    uid = uid,
                    root = root,
                    device = device
                )
            }

        } catch (e: Throwable) {
            AdbShellStatus()
        }
    }

    /**
     * 连接并完成双向握手，返回已经认证的 socket。
     *
     * 服务端先发 nonce + HMAC；客户端验证通过后才回自己的 HMAC。这样固定端口被别的
     * 应用抢先监听时，对方拿不到 token（它没有 token，算不出服务端证明）。
     */
    private fun openSocket(readTimeoutMs: Int): Socket {

        val currentToken = tokenOrNull()
            ?: throw IOException("ADB Shell token 未初始化")

        val socket = Socket()

        try {

            socket.tcpNoDelay = true
            socket.connect(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT),
                CONNECT_TIMEOUT_MS
            )

            socket.soTimeout = HANDSHAKE_TIMEOUT_MS

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            val status = input.readInt()

            if (status != STATUS_CHALLENGE) {
                throw IOException("ADB Shell 握手失败：status=$status")
            }

            val nonce = ByteArray(NONCE_BYTES)
            input.readFully(nonce)

            val serverProof = ByteArray(HMAC_BYTES)
            input.readFully(serverProof)

            val expectedServerProof = hmac(currentToken, SERVER_DOMAIN, nonce)

            if (!MessageDigest.isEqual(serverProof, expectedServerProof)) {
                throw IOException("ADB Shell 服务端身份校验失败")
            }

            output.write(hmac(currentToken, CLIENT_DOMAIN, nonce))
            output.flush()

            if (input.readInt() != STATUS_OK) {
                throw IOException("ADB Shell 客户端认证失败")
            }

            socket.soTimeout = readTimeoutMs

            return socket

        } catch (e: Throwable) {

            runCatching { socket.close() }

            throw e
        }
    }

    private fun hmac(token: String, domain: ByteArray, nonce: ByteArray): ByteArray {

        val mac = Mac.getInstance(HMAC_ALGORITHM)

        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM))

        mac.update(domain)
        mac.update(0.toByte())
        mac.update(nonce)

        return mac.doFinal()
    }

    private fun tokenOrNull(): String? {

        val current = token

        return current.takeIf { it.isNotBlank() }
    }

    private fun readError(input: DataInputStream): String =
        runCatching { input.readUTF() }.getOrDefault("unknown error")

    private fun generateToken(): String {

        val bytes = ByteArray(24)

        SecureRandom().nextBytes(bytes)

        return bytes.joinToString(separator = "") { "%02x".format(it) }
    }
}

/**
 * 通过 [AdbShellManager] 代理的远程进程。
 *
 * 只实现 Process 的基本契约；LinuxService 只需要 stdin / stdout / waitFor / destroy。
 */
private class RemoteShellProcess(
    private val client: AdbShellManager,
    private val handle: Int
) : Process() {

    @Volatile
    private var cachedExit: Int? = null

    private val stdin = object : OutputStream() {

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()))
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val data = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
            client.write(handle, data)
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    private val stdout = RemoteInputStream(client, handle, 0)

    private val stderr = RemoteInputStream(client, handle, 1)

    override fun getOutputStream(): OutputStream = stdin

    override fun getInputStream(): InputStream = stdout

    override fun getErrorStream(): InputStream = stderr

    override fun waitFor(): Int {

        cachedExit?.let { return it }

        val code = client.waitFor(handle, 0L)
            ?: throw IOException("ADB Shell process wait interrupted")

        cachedExit = code

        return code
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {

        cachedExit?.let { return true }

        val code = client.waitFor(handle, unit.toMillis(timeout)) ?: return false

        cachedExit = code

        return true
    }

    override fun exitValue(): Int {

        cachedExit?.let { return it }

        val code = client.exitValue(handle)

        cachedExit = code

        return code
    }

    override fun destroy() {
        client.destroy(handle)
    }

    override fun destroyForcibly(): Process {
        destroy()
        return this
    }

    override fun isAlive(): Boolean = cachedExit == null
}

private class RemoteInputStream(
    private val client: AdbShellManager,
    private val handle: Int,
    private val stream: Int
) : InputStream() {

    override fun read(): Int {

        val data = readChunk(1) ?: return -1

        return if (data.isEmpty()) -1 else data[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {

        if (len == 0) return 0

        val data = readChunk(len) ?: return -1

        if (data.isEmpty()) return -1

        System.arraycopy(data, 0, b, off, data.size)

        return data.size
    }

    private fun readChunk(maxBytes: Int): ByteArray? =
        client.read(handle, stream, maxBytes)

    override fun available(): Int = 0

    override fun close() = Unit
}
