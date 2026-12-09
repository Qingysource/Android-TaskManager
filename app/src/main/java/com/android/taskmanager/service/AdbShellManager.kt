package com.android.taskmanager.service

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.android.taskmanager.service.AdbShellProtocol.BINDER_AUTHORITY_SUFFIX
import com.android.taskmanager.service.AdbShellProtocol.KEY_CLIENT_PROOF
import com.android.taskmanager.service.AdbShellProtocol.KEY_DEVICE
import com.android.taskmanager.service.AdbShellProtocol.KEY_OK
import com.android.taskmanager.service.AdbShellProtocol.KEY_SERVER_PROOF
import com.android.taskmanager.service.AdbShellProtocol.KEY_SERVER_UID
import com.android.taskmanager.service.AdbShellProtocol.MAX_WRITE_BYTES
import com.android.taskmanager.service.AdbShellProtocol.OP_DESTROY
import com.android.taskmanager.service.AdbShellProtocol.OP_EXIT_VALUE
import com.android.taskmanager.service.AdbShellProtocol.OP_OPEN
import com.android.taskmanager.service.AdbShellProtocol.OP_PING
import com.android.taskmanager.service.AdbShellProtocol.OP_READ
import com.android.taskmanager.service.AdbShellProtocol.OP_STOP
import com.android.taskmanager.service.AdbShellProtocol.OP_WAIT
import com.android.taskmanager.service.AdbShellProtocol.OP_WRITE
import com.android.taskmanager.service.AdbShellProtocol.STATUS_AUTH_FAILED
import com.android.taskmanager.service.AdbShellProtocol.STATUS_EOF
import com.android.taskmanager.service.AdbShellProtocol.STATUS_ERROR
import com.android.taskmanager.service.AdbShellProtocol.STATUS_OK
import com.android.taskmanager.service.AdbShellProtocol.STATUS_TIMEOUT
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
 * 服务端不再是一个监听端口的 native ELF，而是 App 自己 `classes.dex` 里的 Java 类，
 * 由 adb shell 通过 app_process 加载 `base.apk` 拉起。服务端把自己的 Binder 通过本应用的
 * AdbShellProvider 送进来，之后所有命令都走 Binder transaction：
 *
 * - 没有 TCP / Unix socket，没有固定端口；
 * - 调用方 UID 由 `Binder.getCallingUid()` 在服务端侧校验；
 * - 服务端到 App 的 Binder 交付仍然保留 token + HMAC 双向握手。
 */
object AdbShellManager {

    private const val TAG = "AdbShellManager"

    private const val PREFS = "adb_shell_bridge"
    private const val KEY_TOKEN = "token"

    private const val NONCE_BYTES = 16
    private const val HMAC_BYTES = 32
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private val SERVER_DOMAIN = "TM-ADB-SERVER".toByteArray(StandardCharsets.UTF_8)
    private val CLIENT_DOMAIN = "TM-ADB-CLIENT".toByteArray(StandardCharsets.UTF_8)

    private const val STATUS_TTL_MS = 2_000L

    private val lock = Any()

    @Volatile
    private var token: String = ""

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var serverUid: Int = -1

    @Volatile
    private var serverDevice: String = ""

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

    /** 当前缓存状态，不发起 Binder 调用。 */
    fun cachedStatus(): AdbShellStatus = _status.value

    /**
     * 同步探测一次；只应在后台线程调用。
     *
     * @param force false 时复用 [STATUS_TTL_MS] 内的结果，避免设置页 400ms 轮询打爆 Binder。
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

        val target = binder ?: return null

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            data.writeInt(command.size)
            command.forEach { data.writeString(it) }
            data.writeString("")

            if (!target.transact(OP_OPEN, data, reply, 0)) return null

            if (reply.readInt() != STATUS_OK) return null

            val handle = reply.readInt()

            return RemoteShellProcess(this, handle)

        } catch (e: Throwable) {
            Log.w(TAG, "newShellProcess failed: $e")
            return null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 停止用户手动拉起的服务端。 */
    fun stopCommand(): String =
        "adb shell pkill -f 'com.android.taskmanager.service.AdbShellServer'"

    /**
     * 应用内直接请求服务端退出。
     *
     * 服务端会在回包之后收掉子进程并退出；这里成功后立刻把 Binder 引用清掉，
     * 设置页下一次轮询就会从“停止”变回“查看操作”。
     *
     * @return true = 服务端确认收到停止请求；false = 没有 Binder / 服务端拒绝
     */
    fun stopServer(): Boolean {

        val target = binder ?: return false

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        val acknowledged = try {

            if (!target.transact(OP_STOP, data, reply, 0)) {
                false
            } else {
                reply.readInt() == STATUS_OK
            }

        } catch (e: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }

        if (acknowledged) {
            detachBinder()
        }

        return acknowledged
    }

    /**
     * 生成给用户复制的启动命令。
     *
     * 服务端类在 App 自己的 classes.dex 里，所以 CLASSPATH 直接指向 base.apk；
     * 路径在设备上用 `pm path` 现查，命令里只保留 token，包名和 UID 都由服务端
     * 从 CLASSPATH 指向的 APK 自己解析。
     *
     * `nohup` + `&` 让服务端在 adb 会话退出后继续活着。服务端拿到 Binder 后
     * 会通过本应用的 AdbShellProvider 把 Binder 送回来；App 不需要主动连接端口。
     */
    fun startCommand(context: Context): String {

        initialize(context)

        val currentToken = token
        val packageName = context.packageName

        return buildString {
            append("adb shell '")
            append("CLASSPATH=\$(pm path $packageName|grep base.apk|cut -d: -f2) ")
            append("nohup app_process /system/bin ")
            append("com.android.taskmanager.service.AdbShellServer $currentToken ")
            append(">/dev/null 2>&1 &'")
        }
    }

    // ========================================================
    // Provider -> Manager 的 Binder 交付
    // ========================================================

    /**
     * AdbShellProvider 验证服务端 HMAC 后调用。
     *
     * 这里只负责保存 Binder、挂死亡回调；真正的 UID 校验在服务端侧
     * 的 `Binder.getCallingUid()` 里完成。
     */
    internal fun attachBinder(target: IBinder, uid: Int, device: String) {

        synchronized(lock) {

            detachBinderLocked()

            val recipient = IBinder.DeathRecipient {

                synchronized(lock) {
                    if (binder === target) {
                        binder = null
                        deathRecipient = null
                        serverUid = -1
                        serverDevice = ""
                    }
                }

                _status.value = AdbShellStatus()
            }

            this.binder = target
            this.deathRecipient = recipient
            this.serverUid = uid
            this.serverDevice = device

            try {
                target.linkToDeath(recipient, 0)
            } catch (e: RemoteException) {
                this.binder = null
                this.deathRecipient = null
                this.serverUid = -1
                this.serverDevice = ""
            }
        }

        _status.value = AdbShellStatus(
            available = binder != null,
            uid = serverUid,
            root = serverUid == 0,
            device = serverDevice
        )
        lastStatusAt = SystemClock.elapsedRealtime()

        Log.i(TAG, "binder attached uid=$serverUid device=$serverDevice")
    }

    internal fun detachBinder() {

        synchronized(lock) {
            detachBinderLocked()
        }

        _status.value = AdbShellStatus()
    }

    private fun detachBinderLocked() {

        val current = binder
        val recipient = deathRecipient

        binder = null
        deathRecipient = null
        serverUid = -1
        serverDevice = ""

        if (current != null && recipient != null) {
            runCatching { current.unlinkToDeath(recipient, 0) }
        }
    }

    internal fun verifyServerProof(nonce: ByteArray, proof: ByteArray): Boolean {

        val current = tokenOrNull() ?: return false

        return MessageDigest.isEqual(
            proof,
            hmac(current, SERVER_DOMAIN, nonce)
        )
    }

    internal fun clientProof(nonce: ByteArray): ByteArray? {

        val current = tokenOrNull() ?: return null

        return hmac(current, CLIENT_DOMAIN, nonce)
    }

    // ========================================================
    // Binder 操作
    // ========================================================

    /** 内部：读一段数据；null 表示 EOF。 */
    internal fun read(handle: Int, stream: Int, maxBytes: Int): ByteArray? {

        val target = binder ?: throw IOException("ADB Shell 服务端未连接")

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            data.writeInt(handle)
            data.writeInt(stream)
            data.writeInt(maxBytes)

            if (!target.transact(OP_READ, data, reply, 0)) {
                throw IOException("ADB Shell read 失败：Binder transaction 被拒绝")
            }

            when (val status = reply.readInt()) {

                STATUS_EOF -> return null

                STATUS_OK -> return reply.createByteArray() ?: ByteArray(0)

                STATUS_ERROR -> throw IOException(readError(reply))

                else -> throw IOException("ADB Shell read 失败：status=$status")
            }

        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 内部：写一段 stdin；失败抛 IOException。 */
    internal fun write(handle: Int, bytes: ByteArray) {

        val target = binder ?: throw IOException("ADB Shell 服务端未连接")

        if (bytes.size > MAX_WRITE_BYTES) {
            throw IOException("ADB Shell write 单次超过 $MAX_WRITE_BYTES 字节")
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            data.writeInt(handle)
            data.writeByteArray(bytes)

            if (!target.transact(OP_WRITE, data, reply, 0)) {
                throw IOException("ADB Shell write 失败：Binder transaction 被拒绝")
            }

            if (reply.readInt() != STATUS_OK) {
                throw IOException(readError(reply))
            }

        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 内部：等待进程退出；timeoutMs <= 0 表示无限等待。null = 超时。 */
    internal fun waitFor(handle: Int, timeoutMs: Long): Int? {

        val target = binder ?: throw IOException("ADB Shell 服务端未连接")

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            data.writeInt(handle)
            data.writeLong(timeoutMs)

            if (!target.transact(OP_WAIT, data, reply, 0)) {
                throw IOException("ADB Shell wait 失败：Binder transaction 被拒绝")
            }

            return when (val status = reply.readInt()) {

                STATUS_OK -> reply.readInt()

                STATUS_TIMEOUT -> null

                STATUS_ERROR -> throw IOException(readError(reply))

                else -> throw IOException("ADB Shell wait 失败：status=$status")
            }

        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 内部：非阻塞读取退出码；进程还在跑时抛 IllegalThreadStateException。 */
    internal fun exitValue(handle: Int): Int {

        val target = binder ?: throw IllegalThreadStateException("ADB Shell 服务端未连接")

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            data.writeInt(handle)

            if (!target.transact(OP_EXIT_VALUE, data, reply, 0)) {
                throw IllegalThreadStateException("ADB Shell exitValue 失败")
            }

            val status = reply.readInt()

            if (status != STATUS_OK) {
                throw IllegalThreadStateException("process hasn't exited")
            }

            return reply.readInt()

        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 内部：销毁远程子进程。 */
    internal fun destroy(handle: Int) {

        val target = binder ?: return

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {
            data.writeInt(handle)
            target.transact(OP_DESTROY, data, reply, 0)
        } catch (e: Throwable) {
            // 服务端已经退出时不需要再报错。
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun ping(): AdbShellStatus {

        val target = binder ?: return AdbShellStatus()

        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {

            if (!target.transact(OP_PING, data, reply, 0)) {
                return AdbShellStatus()
            }

            when (val status = reply.readInt()) {

                STATUS_OK -> {

                    val uid = reply.readInt()
                    val root = reply.readInt() != 0
                    val device = reply.readString() ?: ""

                    return AdbShellStatus(
                        available = true,
                        uid = uid,
                        root = root,
                        device = device
                    )
                }

                STATUS_AUTH_FAILED -> {
                    detachBinder()
                    return AdbShellStatus()
                }

                else -> return AdbShellStatus()
            }

        } catch (e: Throwable) {
            return AdbShellStatus()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun readError(reply: Parcel): String =
        runCatching { reply.readString() }.getOrNull() ?: "unknown error"

    private fun tokenOrNull(): String? {

        val current = token

        return current.takeIf { it.isNotBlank() }
    }

    private fun hmac(token: String, domain: ByteArray, nonce: ByteArray): ByteArray {

        val mac = Mac.getInstance(HMAC_ALGORITHM)

        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM))

        mac.update(domain)
        mac.update(0.toByte())
        mac.update(nonce)

        return mac.doFinal()
    }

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

            var offset = off
            var remaining = len

            while (remaining > 0) {

                val size = minOf(remaining, MAX_WRITE_BYTES)

                val data = if (offset == 0 && size == b.size) {
                    b
                } else {
                    b.copyOfRange(offset, offset + size)
                }

                client.write(handle, data)

                offset += size
                remaining -= size
            }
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

/**
 * App 侧接收服务端 Binder 的 ContentProvider。
 *
 * 服务端以 shell/root 身份运行，它没有 App 的 Context，也没有办法主动找到
 * App 的 Binder；所以沿用 Shizuku 的做法：服务端先 am start 拉起 App，
 * 再通过 getContentProviderExternal / ContentResolver 调用本 Provider，
 * 把 `BINDER` 放进 Bundle 送进来。
 */
class AdbShellProvider : android.content.ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let { AdbShellManager.initialize(it) }
        return true
    }

    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {

        if (method != AdbShellProtocol.BINDER_METHOD_SEND) return null

        val ctx = context ?: return errorBundle("context unavailable")

        AdbShellManager.initialize(ctx)

        val binder = extras?.getBinder(AdbShellProtocol.KEY_BINDER)
            ?: return errorBundle("missing binder")

        val nonce = extras.getByteArray(AdbShellProtocol.KEY_NONCE)
            ?: return errorBundle("missing nonce")

        val serverProof = extras.getByteArray(AdbShellProtocol.KEY_SERVER_PROOF)
            ?: return errorBundle("missing server proof")

        if (!AdbShellManager.verifyServerProof(nonce, serverProof)) {
            return errorBundle("server proof mismatch")
        }

        val clientProof = AdbShellManager.clientProof(nonce)
            ?: return errorBundle("token unavailable")

        AdbShellManager.attachBinder(
            binder,
            extras.getInt(AdbShellProtocol.KEY_SERVER_UID, -1),
            extras.getString(AdbShellProtocol.KEY_DEVICE, "") ?: ""
        )

        return android.os.Bundle().apply {
            putBoolean(KEY_OK, true)
            putByteArray(KEY_CLIENT_PROOF, clientProof)
        }
    }

    private fun errorBundle(message: String): android.os.Bundle =
        android.os.Bundle().apply {
            putBoolean(KEY_OK, false)
            putString(AdbShellProtocol.KEY_ERROR, message)
        }

    override fun query(
        uri: android.net.Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): android.database.Cursor? = null

    override fun getType(uri: android.net.Uri): String? = null

    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? =
        throw UnsupportedOperationException("AdbShellProvider is Binder-only")

    override fun delete(
        uri: android.net.Uri,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("AdbShellProvider is Binder-only")

    override fun update(
        uri: android.net.Uri,
        values: android.content.ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("AdbShellProvider is Binder-only")
}
