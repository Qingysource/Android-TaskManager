package com.android.taskmanager.service;

import android.os.Build;
import android.os.Process;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 由 ADB 拉起的常驻 Shell/Root 服务端。
 *
 * <p>启动方式（用户从设置页“查看操作”里复制命令执行）：
 *
 * <pre>
 * adb shell
 * CLASSPATH=$(pm path com.android.taskmanager | head -n1 | sed 's/^package://') \
 *   nohup app_process /system/bin com.android.taskmanager.service.AdbShellServer &lt;token&gt; \
 *   &gt;/dev/null 2&gt;&amp;1 &amp;
 * am start -n com.android.taskmanager/.MainActivity &gt;/dev/null 2&gt;&amp;1
 * exit
 * </pre>
 *
 * <p>为什么不是 Shizuku：本进程的 UID 由 adb shell 决定。普通 adb 是 uid 2000（shell），
 * `adb root` 后是 uid 0。主应用仍然以自身 UID 运行，但所有需要提权的命令都通过本服务执行。
 *
 * <p>通信：只绑定 127.0.0.1，使用一个随机 token 做双向握手。协议是长度明确的小型二进制协议，
 * 不依赖 AIDL / Binder，也不要求 shell 进程向 servicemanager 注册服务。
 *
 * <p>安全边界：端口在回环上，任何应用都能连；因此接受连接后先读
 * {@code /proc/net/tcp} 核对对端 socket 的 UID，只允许本应用 UID 继续。握手由服务端
 * 先发 nonce 和 HMAC，客户端验证服务端确实持有 token 后才回自己的 HMAC——避免固定端口
 * 被其他应用抢占时把 token 骗走。token 仍在启动参数里，但 shell 进程即使读到也因 UID
 * 不符而无法连接；token 只作为第二道因子，不是唯一门槛。
 */
public final class AdbShellServer {

    /** 与客户端 AdbShellManager 保持一致。 */
    public static final int PORT = 38901;

    /** 握手阶段最长阻塞时间；未认证连接不能长期占线程。 */
    private static final int AUTH_TIMEOUT_MS = 3_000;

    /** 最多同时处理多少条连接；超出的直接关闭，避免本地端口被无成本刷满。 */
    private static final int MAX_CONNECTIONS = 16;

    private static final AtomicInteger ACTIVE_CONNECTIONS = new AtomicInteger(0);

    public static final int OP_PING = 1;
    public static final int OP_OPEN = 2;
    public static final int OP_READ = 3;
    public static final int OP_WRITE = 4;
    public static final int OP_WAIT = 5;
    public static final int OP_DESTROY = 6;
    public static final int OP_EXIT_VALUE = 7;
    public static final int OP_STOP = 8;

    public static final int STATUS_OK = 0;
    public static final int STATUS_EOF = 1;
    public static final int STATUS_TIMEOUT = 2;
    public static final int STATUS_ERROR = 3;
    public static final int STATUS_AUTH_FAILED = 4;
    public static final int STATUS_CHALLENGE = 5;

    private static final int NONCE_BYTES = 16;
    private static final int HMAC_BYTES = 32;
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final byte[] SERVER_DOMAIN = "TM-ADB-SERVER".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CLIENT_DOMAIN = "TM-ADB-CLIENT".getBytes(StandardCharsets.UTF_8);

    private static final Map<Integer, Child> CHILDREN = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_HANDLE = new AtomicInteger(1);

    private static volatile ServerSocket SERVER;

    private AdbShellServer() {
    }

    public static void main(String[] args) {

        if (args.length < 2 || args[0].isEmpty()) {
            System.err.println("AdbShellServer: missing token or expected uid");
            return;
        }

        String token = args[0];
        int expectedUid;

        try {
            expectedUid = Integer.parseInt(args[1]);
        } catch (Throwable t) {
            System.err.println("AdbShellServer: bad expected uid " + args[1]);
            return;
        }

        try {

            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 50);
            SERVER = server;

            // 这一行只在 adb shell 前台运行时看得到；正常后台启动会被 nohup 重定向。
            System.out.println("AdbShellServer ready uid=" + Process.myUid() + " appUid=" + expectedUid);

            while (true) {
                Socket socket = server.accept();

                // 未认证连接不能无限开线程：超过上限直接拒绝。
                if (ACTIVE_CONNECTIONS.incrementAndGet() > MAX_CONNECTIONS) {
                    ACTIVE_CONNECTIONS.decrementAndGet();
                    try {
                        socket.close();
                    } catch (Throwable ignored) {
                    }
                    continue;
                }

                Thread worker = new Thread(() -> {
                    try {
                        handle(socket, token, expectedUid);
                    } finally {
                        ACTIVE_CONNECTIONS.decrementAndGet();
                    }
                }, "AdbShellClient");
                worker.setDaemon(true);
                worker.start();
            }

        } catch (Throwable t) {
            System.err.println("AdbShellServer fatal: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void handle(Socket socket, String expectedToken, int expectedUid) {

        try (Socket s = socket) {

            s.setTcpNoDelay(true);
            s.setSoTimeout(AUTH_TIMEOUT_MS);

            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());

            // 先看对端 UID，再看 token。这样即使固定端口被其他应用抢先监听，
            // 或者 shell 进程从 /proc 读到了启动参数里的 token，也连不进来。
            if (findPeerUid(s.getLocalPort(), s.getPort()) != expectedUid) {
                out.writeInt(STATUS_AUTH_FAILED);
                out.flush();
                return;
            }

            byte[] nonce = new byte[NONCE_BYTES];
            new SecureRandom().nextBytes(nonce);

            byte[] serverProof = hmac(expectedToken, SERVER_DOMAIN, nonce);

            out.writeInt(STATUS_CHALLENGE);
            out.write(nonce);
            out.write(serverProof);
            out.flush();

            byte[] clientProof = new byte[HMAC_BYTES];
            in.readFully(clientProof);

            byte[] expectedClientProof = hmac(expectedToken, CLIENT_DOMAIN, nonce);

            if (!MessageDigest.isEqual(clientProof, expectedClientProof)) {
                out.writeInt(STATUS_AUTH_FAILED);
                out.flush();
                return;
            }

            out.writeInt(STATUS_OK);
            out.flush();

            int op = in.readInt();

            switch (op) {

                case OP_PING:
                    out.writeInt(STATUS_OK);
                    out.writeInt(Process.myUid());
                    out.writeBoolean(Process.myUid() == 0);
                    out.writeUTF(Build.VERSION.RELEASE + " / " + Build.MODEL);
                    out.flush();
                    return;

                case OP_OPEN:
                    handleOpen(in, out);
                    return;

                case OP_READ:
                    handleRead(in, out);
                    return;

                case OP_WRITE:
                    handleWrite(in, out);
                    return;

                case OP_WAIT:
                    handleWait(in, out);
                    return;

                case OP_DESTROY:
                    handleDestroy(in, out);
                    return;

                case OP_EXIT_VALUE:
                    handleExitValue(in, out);
                    return;

                case OP_STOP:
                    handleStop(out);
                    return;

                default:
                    out.writeInt(STATUS_ERROR);
                    out.writeUTF("unknown op " + op);
                    out.flush();
            }

        } catch (Throwable t) {

            // 客户端断开 / 子进程管道异常：只影响这一条连接，不影响常驻服务。
            try {
                DataOutputStream ignored = new DataOutputStream(socket.getOutputStream());
                ignored.writeInt(STATUS_ERROR);
                ignored.writeUTF(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
                ignored.flush();
            } catch (Throwable ignoredError) {
                // 对端已经没了
            }
        }
    }

    /**
     * 从 /proc/net/tcp 查出这条回环连接的客户端 socket 属于哪个 UID。
     *
     * <p>TCP 没有 SO_PEERCRED，但 /proc/net/tcp 的每一行都带 socket owner uid。
     * 客户端连接在本机的条目形如：
     * <pre>0100007F:&lt;clientPort&gt; 0100007F:&lt;serverPort&gt; 01 ... &lt;uid&gt; ...</pre>
     * 服务端是 shell/root，能读这张表；普通应用读不到，因此这个判断不可被应用侧伪造。
     */
    private static int findPeerUid(int serverPort, int clientPort) {

        for (int attempt = 0; attempt < 8; attempt++) {

            // Java 的 ServerSocket 在双栈设备上可能把 127.0.0.1 绑成 ::ffff:127.0.0.1，
            // 客户端连接也就落在 tcp6 表里；两张表都要查。
            int uid = findPeerUidIn("/proc/net/tcp", serverPort, clientPort);

            if (uid >= 0) return uid;

            uid = findPeerUidIn("/proc/net/tcp6", serverPort, clientPort);

            if (uid >= 0) return uid;

            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        return -1;
    }

    private static int findPeerUidIn(String table, int serverPort, int clientPort) {

        try (BufferedReader reader = new BufferedReader(new FileReader(table))) {

            String line;

            while ((line = reader.readLine()) != null) {

                String[] parts = line.trim().split("\\s+");

                // sl local_address rem_address st ... uid ...
                if (parts.length < 8 || !"01".equals(parts[3])) continue;

                int localPort = parsePort(parts[1]);
                int remotePort = parsePort(parts[2]);

                // 客户端 socket：本地端口是客户端的临时端口，远端端口是服务端监听端口。
                if (localPort == clientPort && remotePort == serverPort) {
                    return Integer.parseInt(parts[7]);
                }
            }

        } catch (Throwable ignored) {
            // 表可能正好在更新，交给外层重试
        }

        return -1;
    }

    private static int parsePort(String address) {

        int colon = address.lastIndexOf(':');

        if (colon < 0 || colon + 1 >= address.length()) return -1;

        return Integer.parseInt(address.substring(colon + 1), 16);
    }

    private static byte[] hmac(String token, byte[] domain, byte[] nonce) throws IOException {

        try {

            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));

            mac.update(domain);
            mac.update((byte) 0);
            mac.update(nonce);

            return mac.doFinal();

        } catch (Throwable t) {
            throw new IOException("HMAC unavailable: " + t.getMessage(), t);
        }
    }

    private static void handleOpen(DataInputStream in, DataOutputStream out) throws IOException {

        int count = in.readInt();

        if (count <= 0 || count > 64) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("bad command length " + count);
            out.flush();
            return;
        }

        String[] command = new String[count];

        for (int i = 0; i < count; i++) {
            command[i] = in.readUTF();
        }

        String cwd = in.readUTF();

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(false);

        if (!cwd.isEmpty()) {
            builder.directory(new File(cwd));
        }

        try {

            java.lang.Process process = builder.start();

            int handle = NEXT_HANDLE.getAndIncrement();

            CHILDREN.put(handle, new Child(process));

            out.writeInt(STATUS_OK);
            out.writeInt(handle);
            out.flush();

        } catch (Throwable t) {

            out.writeInt(STATUS_ERROR);
            out.writeUTF(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
            out.flush();
        }
    }

    private static void handleRead(DataInputStream in, DataOutputStream out) throws IOException {

        int handle = in.readInt();
        int stream = in.readInt();
        int maxBytes = in.readInt();

        if (maxBytes <= 0) {
            maxBytes = 1;
        } else if (maxBytes > 65536) {
            maxBytes = 65536;
        }

        Child child = CHILDREN.get(handle);

        if (child == null) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("unknown handle " + handle);
            out.flush();
            return;
        }

        InputStream source = stream == 0 ? child.stdout : child.stderr;

        byte[] buffer = new byte[maxBytes];

        try {

            int read = source.read(buffer, 0, maxBytes);

            if (read < 0) {
                out.writeInt(STATUS_EOF);
                out.flush();
                return;
            }

            out.writeInt(STATUS_OK);
            out.writeInt(read);
            out.write(buffer, 0, read);
            out.flush();

        } catch (Throwable t) {

            out.writeInt(STATUS_ERROR);
            out.writeUTF(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
            out.flush();
        }
    }

    private static void handleWrite(DataInputStream in, DataOutputStream out) throws IOException {

        int handle = in.readInt();
        int length = in.readInt();

        if (length < 0 || length > 1048576) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("bad write length " + length);
            out.flush();
            return;
        }

        byte[] data = new byte[length];
        in.readFully(data);

        Child child = CHILDREN.get(handle);

        if (child == null) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("unknown handle " + handle);
            out.flush();
            return;
        }

        try {

            child.stdin.write(data);
            child.stdin.flush();

            out.writeInt(STATUS_OK);
            out.flush();

        } catch (Throwable t) {

            out.writeInt(STATUS_ERROR);
            out.writeUTF(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
            out.flush();
        }
    }

    private static void handleWait(DataInputStream in, DataOutputStream out) throws IOException {

        int handle = in.readInt();
        long timeoutMs = in.readLong();

        Child child = CHILDREN.get(handle);

        if (child == null) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("unknown handle " + handle);
            out.flush();
            return;
        }

        try {

            if (timeoutMs <= 0L) {
                child.process.waitFor();
            } else if (!child.process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                out.writeInt(STATUS_TIMEOUT);
                out.flush();
                return;
            }

            out.writeInt(STATUS_OK);
            out.writeInt(child.process.exitValue());
            out.flush();

        } catch (Throwable t) {

            out.writeInt(STATUS_ERROR);
            out.writeUTF(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
            out.flush();
        }
    }

    private static void handleDestroy(DataInputStream in, DataOutputStream out) throws IOException {

        int handle = in.readInt();

        Child child = CHILDREN.remove(handle);

        if (child == null) {
            out.writeInt(STATUS_OK);
            out.flush();
            return;
        }

        try {
            child.process.destroy();
        } catch (Throwable ignored) {
        }

        out.writeInt(STATUS_OK);
        out.flush();
    }

    private static void handleExitValue(DataInputStream in, DataOutputStream out) throws IOException {

        int handle = in.readInt();

        Child child = CHILDREN.get(handle);

        if (child == null) {
            out.writeInt(STATUS_ERROR);
            out.writeUTF("unknown handle " + handle);
            out.flush();
            return;
        }

        try {

            out.writeInt(STATUS_OK);
            out.writeInt(child.process.exitValue());
            out.flush();

        } catch (Throwable t) {

            out.writeInt(STATUS_ERROR);
            out.writeUTF("process hasn't exited");
            out.flush();
        }
    }

    /**
     * 应用内“停止”：先回一个成功，再异步收掉所有子进程和监听端口，最后退出自身。
     *
     * <p>不能在这个连接线程里直接 System.exit：客户端还在等这个响应。
     */
    private static void handleStop(DataOutputStream out) throws IOException {

        out.writeInt(STATUS_OK);
        out.flush();

        Thread shutdown = new Thread(() -> {

            try {
                Thread.sleep(500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }

            for (Child child : CHILDREN.values()) {
                try {
                    child.process.destroy();
                } catch (Throwable ignored) {
                }
            }

            CHILDREN.clear();

            try {
                ServerSocket server = SERVER;
                if (server != null) server.close();
            } catch (Throwable ignored) {
            }

            System.exit(0);

        }, "AdbShellShutdown");

        shutdown.setDaemon(false);
        shutdown.start();
    }

    private static final class Child {

        final java.lang.Process process;
        final InputStream stdout;
        final InputStream stderr;
        final OutputStream stdin;

        Child(java.lang.Process process) {
            this.process = process;
            this.stdout = process.getInputStream();
            this.stderr = process.getErrorStream();
            this.stdin = process.getOutputStream();
        }
    }
}
