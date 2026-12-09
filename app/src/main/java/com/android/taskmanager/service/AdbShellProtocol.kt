package com.android.taskmanager.service

/**
 * ADB Shell 的 Binder 协议常量。
 *
 * 服务端是 App 自己的 `classes.dex` 里的一个类，由 adb shell 通过 app_process
 * 直接加载 `base.apk` 拉起；服务端和 App 共用这份常量，不再维护两份 Java 常量。
 *
 * 传输层是 Binder：
 * - 服务端把自己的 Binder 通过 ContentProvider 的 `sendBinder` 交给本应用；
 * - 之后每个 OP 都是一次 `IBinder.transact`，不再有 TCP / Unix socket / 端口。
 */
object AdbShellProtocol {

    /** App 的 AdbShellProvider authority 后缀，完整值是 `${applicationId}.adb_shell`。 */
    const val BINDER_AUTHORITY_SUFFIX = ".adb_shell"

    /** ContentProvider.call 的方法名。 */
    const val BINDER_METHOD_SEND = "sendBinder"

    const val KEY_BINDER = "binder"
    const val KEY_NONCE = "nonce"
    const val KEY_SERVER_PROOF = "server_proof"
    const val KEY_CLIENT_PROOF = "client_proof"
    const val KEY_SERVER_UID = "server_uid"
    const val KEY_DEVICE = "device"
    const val KEY_OK = "ok"
    const val KEY_ERROR = "error"

    const val OP_PING = 1
    const val OP_OPEN = 2
    const val OP_READ = 3
    const val OP_WRITE = 4
    const val OP_WAIT = 5
    const val OP_DESTROY = 6
    const val OP_EXIT_VALUE = 7
    const val OP_STOP = 8

    const val STATUS_OK = 0
    const val STATUS_EOF = 1
    const val STATUS_TIMEOUT = 2
    const val STATUS_ERROR = 3
    const val STATUS_AUTH_FAILED = 4
    const val STATUS_CHALLENGE = 5

    const val MAX_OPEN_ARGS = 64
    const val MAX_READ_BYTES = 64 * 1024
    const val MAX_WRITE_BYTES = 256 * 1024
}
