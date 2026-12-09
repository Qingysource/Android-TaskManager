package com.android.taskmanager.service;

import android.content.AttributionSource;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ADB Shell 的 Java 服务端。
 *
 * 这个类不跑在 App 进程里，而是由 adb shell 通过 app_process 拉起：
 *
 *   CLASSPATH=&lt;base.apk&gt; \
 *   app_process /system/bin --nice-name=adb_shell_server \
 *   com.android.taskmanager.service.AdbShellServer &lt;token&gt;
 *
 * 它的职责和原来的 native 服务端一一对应：
 * - 以 shell/root 身份启动子进程，代理 stdin/stdout/stderr；
 * - 用 HMAC 双向握手把 Binder 交给 App 的 AdbShellProvider；
 * - Binder transaction 里用 Binder.getCallingUid() 校验调用方是本应用。
 *
 * 与 native 版的区别只有一个：不再监听 TCP / Unix socket，传输层是 Binder。
 */
public final class AdbShellServer {

    private static final String TAG = "AdbShellServer";

    private static final int NONCE_BYTES = 16;
    private static final int HMAC_BYTES = 32;
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String SERVER_DOMAIN = "TM-ADB-SERVER";
    private static final String CLIENT_DOMAIN = "TM-ADB-CLIENT";
    private static final int MAX_READ_BYTES = AdbShellProtocol.MAX_READ_BYTES;
    private static final int MAX_WRITE_BYTES = AdbShellProtocol.MAX_WRITE_BYTES;
    private static final int MAX_OPEN_ARGS = AdbShellProtocol.MAX_OPEN_ARGS;

    private static String token = "";
    private static int expectedAppUid = -1;
    private static String packageName = "";
    private static String deviceName = "";

    private static final Map<Integer, Child> CHILDREN = new HashMap<>();
    private static final Object CHILDREN_LOCK = new Object();
    private static final AtomicInteger NEXT_HANDLE = new AtomicInteger(1);

    private static volatile boolean stopping = false;
    private static volatile AdbShellBinder binder;

    private AdbShellServer() {
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("usage: AdbShellServer <token>");
            System.exit(2);
            return;
        }

        token = args[0] == null ? "" : args[0];
        deviceName = Build.MODEL == null ? "" : Build.MODEL;

        if (token.isEmpty()) {
            System.err.println("empty token");
            System.exit(2);
            return;
        }

        Looper.prepareMainLooper();

        // ActivityThread.systemMain() 会在当前线程创建 Handler，必须在主线程调用。
        Context systemContext = getSystemContext();

        // 包名从 CLASSPATH 指向的 APK 清单里读，命令里不再传。
        packageName = resolvePackageName(systemContext);
        if (packageName.isEmpty()) {
            System.exit(2);
            return;
        }

        // 应用 UID 由服务端自己按包名查；App 升级/重装换 UID 时也不会用旧值。
        expectedAppUid = resolveAppUid(systemContext, packageName);
        if (expectedAppUid < 0) {
            System.exit(2);
            return;
        }

        binder = new AdbShellBinder();

        Log.i(TAG, "ready uid=" + Process.myUid()
                + " appUid=" + expectedAppUid
                + " pkg=" + packageName
                + " device=" + deviceName);

        Thread delivery = new Thread(new Runnable() {
            @Override
            public void run() {
                deliverBinderForever(systemContext);
            }
        }, "AdbShellBinderDelivery");
        delivery.setDaemon(true);
        delivery.start();

        Looper.loop();
    }

    // ============================================================
    // Binder 交付
    // ============================================================

    /**
     * 服务端起在 App 之前，App 也没有办法主动找到这个 Binder。
     * 所以这里反过来：先用 am start 把 App 拉起来，再通过 App 的
     * AdbShellProvider 把 Binder 送进去。
     *
     * 失败不退出：App 可能被用户杀掉、重启，或者刚安装还没启动。
     * 每 2 秒重试一次，直到服务端被 OP_STOP 停掉。
     */
    private static void deliverBinderForever(Context initialContext) {
        launchApp();

        Context context = initialContext;
        int attempt = 0;

        while (!stopping) {
            attempt++;

            if (context == null) {
                Log.w(TAG, "system context unavailable, retry " + attempt);
                sleepQuietly(2000);
                continue;
            }

            try {
                if (sendBinder(context)) {
                    Log.i(TAG, "binder delivered to " + packageName);
                    attempt = 0;
                    sleepQuietly(5000);
                } else {
                    Log.w(TAG, "binder delivery failed, retry " + attempt);
                    sleepQuietly(2000);
                }
            } catch (Throwable t) {
                Log.w(TAG, "binder delivery error: " + t);
                sleepQuietly(2000);
            }
        }
    }

    private static Context shellContextCache;

    private static Context getSystemContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method systemMain = activityThread.getDeclaredMethod("systemMain");
            systemMain.setAccessible(true);
            Object thread = systemMain.invoke(null);
            if (thread == null) {
                return null;
            }
            Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
            getSystemContext.setAccessible(true);
            Context context = (Context) getSystemContext.invoke(thread);
            return context;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            Log.w(TAG, "getSystemContext failed: " + cause, cause);
            return null;
        }
    }

    /**
     * 从启动命令的 CLASSPATH 解析 APK 路径，再读清单里的包名。
     *
     * 这样命令只需要 token；包名永远和实际加载的 base.apk 一致，
     * 不会出现“命令里写的包名和 APK 不是一个”的情况。
     */
    private static String resolvePackageName(Context context) {
        if (context == null) {
            Log.e(TAG, "resolvePackageName: system context is null");
            return "";
        }

        String classPath = System.getenv("CLASSPATH");
        if (classPath == null || classPath.isEmpty()) {
            classPath = System.getProperty("java.class.path");
        }
        if (classPath == null || classPath.isEmpty()) {
            Log.e(TAG, "resolvePackageName: empty CLASSPATH");
            return "";
        }

        // CLASSPATH 理论上可以是多个路径，用冒号分隔；服务端只加载一个 base.apk。
        String apkPath = classPath;
        int separator = apkPath.indexOf(':');
        if (separator > 0) {
            apkPath = apkPath.substring(0, separator);
        }

        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageArchiveInfo(apkPath, 0);
            if (info != null && info.packageName != null
                    && !info.packageName.isEmpty()) {
                return info.packageName;
            }
            Log.e(TAG, "resolvePackageName: no package in " + apkPath);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            Log.e(TAG, "resolvePackageName failed: " + cause, cause);
            System.err.println("resolve package failed: " + cause);
        }
        return "";
    }

    /**
     * 用系统 PackageManager 查目标包的 UID。
     *
     * 命令里只传包名，避免 App 重装后 UID 变化导致旧命令把新安装挡在门外；
     * 查到的 UID 只用于 Binder.onTransact 的调用方校验。
     */
    private static int resolveAppUid(Context context, String pkg) {
        if (context == null) {
            Log.e(TAG, "resolveAppUid: system context is null");
            return -1;
        }
        try {
            int uid = context.getPackageManager().getPackageUid(pkg, 0);
            if (uid < 0) {
                Log.e(TAG, "resolveAppUid: bad uid=" + uid + " pkg=" + pkg);
            }
            return uid;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            Log.e(TAG, "resolveAppUid failed pkg=" + pkg + ": " + cause, cause);
            System.err.println("resolve uid failed for " + pkg + ": " + cause);
            return -1;
        }
    }

    /**
     * system context 的 op package 是 "android"，但进程 uid 是 2000，
     * 直接拿它做 ContentResolver 调用会被 AMS 拒绝。
     * com.android.shell 的 uid 正好也是 2000，用它的包名去 acquire provider。
     */
    private static Context asShellContext(Context systemContext) throws Exception {
        if (shellContextCache != null) {
            return shellContextCache;
        }

        Context shellContext = systemContext.createPackageContext(
                "com.android.shell",
                Context.CONTEXT_IGNORE_SECURITY
        );
        shellContextCache = shellContext;
        return shellContext;
    }

    private static void launchApp() {
        try {
            List<String> command = new ArrayList<>();
            command.add("/system/bin/am");
            command.add("start");
            command.add("-n");
            command.add(packageName + "/.MainActivity");

            java.lang.Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            // am 只负责把 Activity 拉起来，正常几百毫秒内就返回。
            // 不用 waitFor(timeout) 是为了兼容较老的 Android。
            process.waitFor();
        } catch (Throwable t) {
            Log.w(TAG, "launchApp failed: " + t);
        }
    }

    private static boolean sendBinder(Context context) throws Exception {
        byte[] nonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);

        byte[] serverProof = hmac(token, SERVER_DOMAIN, nonce);

        Bundle extras = new Bundle();
        extras.putBinder(AdbShellProtocol.KEY_BINDER, binder);
        extras.putByteArray(AdbShellProtocol.KEY_NONCE, nonce);
        extras.putByteArray(AdbShellProtocol.KEY_SERVER_PROOF, serverProof);
        extras.putInt(AdbShellProtocol.KEY_SERVER_UID, Process.myUid());
        extras.putString(AdbShellProtocol.KEY_DEVICE, deviceName);

        Uri uri = Uri.parse("content://" + packageName
                + AdbShellProtocol.BINDER_AUTHORITY_SUFFIX);

        Bundle reply = callProvider(asShellContext(context), uri, extras);

        if (reply == null || !reply.getBoolean(AdbShellProtocol.KEY_OK, false)) {
            return false;
        }

        byte[] clientProof = reply.getByteArray(AdbShellProtocol.KEY_CLIENT_PROOF);
        byte[] expected = hmac(token, CLIENT_DOMAIN, nonce);

        return clientProof != null
                && clientProof.length == HMAC_BYTES
                && MessageDigest.isEqual(clientProof, expected);
    }

    /**
     * 不能直接用 ContentResolver.call()：system context 的 op package 是
     * "android"，uid 却是 2000，AMS 会报
     * "Given calling package android does not match caller's uid 2000"。
     * 这里拿到 IContentProvider 后自己 call，AttributionSource 的包名为 null，
     * 只带 uid 2000，和 Shizuku 的做法一致。
     */
    private static Bundle callProvider(Context context, Uri uri, Bundle extras)
            throws Exception {
        Object provider = getExternalProvider(uri.getAuthority(), 0);
        if (provider != null) {
            try {
                return callProviderCompat(
                        provider,
                        uri.getAuthority(),
                        AdbShellProtocol.BINDER_METHOD_SEND,
                        extras
                );
            } finally {
                removeExternalProvider(uri.getAuthority());
            }
        }

        ContentProviderClient client =
                context.getContentResolver().acquireContentProviderClient(uri);
        if (client == null) {
            throw new IllegalStateException("provider unavailable: " + uri);
        }

        try {
            Field providerField = ContentProviderClient.class
                    .getDeclaredField("mProvider");
            providerField.setAccessible(true);
            Object localProvider = providerField.get(client);
            if (localProvider == null) {
                throw new IllegalStateException("provider is null: " + uri);
            }

            return callProviderCompat(
                    localProvider,
                    uri.getAuthority(),
                    AdbShellProtocol.BINDER_METHOD_SEND,
                    extras
            );
        } finally {
            client.release();
        }
    }

    private static Object getExternalProvider(String authority, int userId)
            throws Exception {
        Object activityManager = getActivityManager();
        if (activityManager == null) {
            return null;
        }

        for (Method method : activityManager.getClass().getMethods()) {
            if (!"getContentProviderExternal".equals(method.getName())) {
                continue;
            }

            Class<?>[] types = method.getParameterTypes();
            if (types.length == 4
                    && types[0] == String.class
                    && types[1] == int.class
                    && types[2] == IBinder.class
                    && types[3] == String.class) {
                Object holder = method.invoke(
                        activityManager, authority, userId, null, "adb_shell_server");
                return extractProvider(holder, authority);
            }

            if (types.length == 5
                    && types[0] == String.class
                    && types[1] == int.class
                    && types[2] == IBinder.class
                    && types[3] == String.class
                    && types[4] == String.class) {
                Object holder = method.invoke(
                        activityManager, authority, userId, null, "adb_shell_server", null);
                return extractProvider(holder, authority);
            }
        }

        return null;
    }

    private static Object extractProvider(Object holder, String authority)
            throws Exception {
        if (holder == null) {
            return null;
        }

        Class<?> holderClass = holder.getClass();
        for (Field field : holderClass.getDeclaredFields()) {
            if (!"provider".equals(field.getName())) {
                continue;
            }
            field.setAccessible(true);
            Object provider = field.get(holder);
            if (provider != null) {
                return provider;
            }
        }

        throw new IllegalStateException("holder has no provider: " + authority);
    }

    private static void removeExternalProvider(String authority) {
        try {
            Object activityManager = getActivityManager();
            if (activityManager == null) {
                return;
            }
            for (Method method : activityManager.getClass().getMethods()) {
                if (!"removeContentProviderExternal".equals(method.getName())) {
                    continue;
                }
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 2
                        && types[0] == String.class
                        && types[1] == IBinder.class) {
                    method.invoke(activityManager, authority, null);
                    return;
                }
            }
        } catch (Throwable ignored) {
            // 清理失败不影响下一次投递。
        }
    }

    private static Object getActivityManager() throws Exception {
        Class<?> activityManagerClass = Class.forName("android.app.ActivityManager");
        Method getService = activityManagerClass.getDeclaredMethod("getService");
        getService.setAccessible(true);
        return getService.invoke(null);
    }

    private static Bundle callProviderCompat(
            Object provider,
            String authority,
            String method,
            Bundle extras
    ) throws Exception {
        Class<?> providerClass = Class.forName("android.content.IContentProvider");

        if (Build.VERSION.SDK_INT >= 31) {
            Method call = providerClass.getMethod(
                    "call",
                    AttributionSource.class,
                    String.class,
                    String.class,
                    String.class,
                    Bundle.class
            );
            return (Bundle) call.invoke(
                    provider,
                    AttributionSource.myAttributionSource(),
                    authority,
                    method,
                    null,
                    extras
            );
        }

        if (Build.VERSION.SDK_INT >= 30) {
            Method call = providerClass.getMethod(
                    "call",
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    Bundle.class
            );
            return (Bundle) call.invoke(
                    provider, null, null, authority, method, null, extras);
        }

        if (Build.VERSION.SDK_INT >= 29) {
            Method call = providerClass.getMethod(
                    "call",
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    Bundle.class
            );
            return (Bundle) call.invoke(
                    provider, null, authority, method, null, extras);
        }

        Method call = providerClass.getMethod(
                "call",
                String.class,
                String.class,
                String.class,
                Bundle.class
        );
        return (Bundle) call.invoke(provider, null, method, null, extras);
    }

    private static byte[] hmac(String key, String domain, byte[] nonce)
            throws Exception {
        Mac mac = Mac.getInstance(HMAC_ALGORITHM);
        mac.init(new SecretKeySpec(
                key.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
        mac.update(domain.getBytes(StandardCharsets.UTF_8));
        mac.update((byte) 0);
        mac.update(nonce);
        return mac.doFinal();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ============================================================
    // Binder transaction
    // ============================================================

    private static final class AdbShellBinder extends Binder {

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {

            if (code < AdbShellProtocol.OP_PING || code > AdbShellProtocol.OP_STOP) {
                return super.onTransact(code, data, reply, flags);
            }

            if (Binder.getCallingUid() != expectedAppUid) {
                reply.writeInt(AdbShellProtocol.STATUS_AUTH_FAILED);
                return true;
            }

            try {
                switch (code) {
                    case AdbShellProtocol.OP_PING:
                        handlePing(reply);
                        break;
                    case AdbShellProtocol.OP_OPEN:
                        handleOpen(data, reply);
                        break;
                    case AdbShellProtocol.OP_READ:
                        handleRead(data, reply);
                        break;
                    case AdbShellProtocol.OP_WRITE:
                        handleWrite(data, reply);
                        break;
                    case AdbShellProtocol.OP_WAIT:
                        handleWait(data, reply);
                        break;
                    case AdbShellProtocol.OP_DESTROY:
                        handleDestroy(data, reply);
                        break;
                    case AdbShellProtocol.OP_EXIT_VALUE:
                        handleExitValue(data, reply);
                        break;
                    case AdbShellProtocol.OP_STOP:
                        handleStop(reply);
                        break;
                    default:
                        writeError(reply, "unknown op " + code);
                        break;
                }
            } catch (Throwable t) {
                writeError(reply, t.getClass().getSimpleName() + ": " + t.getMessage());
            }

            return true;
        }
    }

    private static void handlePing(Parcel reply) {
        reply.writeInt(AdbShellProtocol.STATUS_OK);
        reply.writeInt(Process.myUid());
        reply.writeInt(Process.myUid() == 0 ? 1 : 0);
        reply.writeString(deviceName);
    }

    private static void handleOpen(Parcel data, Parcel reply) {
        int count = data.readInt();

        if (count <= 0 || count > MAX_OPEN_ARGS) {
            writeError(reply, "bad command length");
            return;
        }

        List<String> command = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String arg = data.readString();
            if (arg == null || arg.isEmpty()) {
                writeError(reply, "bad command argument");
                return;
            }
            command.add(arg);
        }

        String cwd = data.readString();
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(false);

        if (cwd != null && !cwd.isEmpty()) {
            builder.directory(new File(cwd));
        }

        java.lang.Process process;
        try {
            process = builder.start();
        } catch (Throwable t) {
            writeError(reply, "start failed: " + t.getMessage());
            return;
        }

        int handle = NEXT_HANDLE.getAndIncrement();
        Child child = new Child(process);

        synchronized (CHILDREN_LOCK) {
            CHILDREN.put(handle, child);
        }

        reply.writeInt(AdbShellProtocol.STATUS_OK);
        reply.writeInt(handle);
    }

    private static void handleRead(Parcel data, Parcel reply) {
        int handle = data.readInt();
        int stream = data.readInt();
        int requested = data.readInt();

        if (requested <= 0) {
            requested = 1;
        } else if (requested > MAX_READ_BYTES) {
            requested = MAX_READ_BYTES;
        }

        Child child = getChild(handle);
        if (child == null) {
            writeError(reply, "unknown handle");
            return;
        }

        try {
            byte[] bytes = child.read(stream, requested);
            if (bytes == null) {
                reply.writeInt(AdbShellProtocol.STATUS_EOF);
            } else {
                reply.writeInt(AdbShellProtocol.STATUS_OK);
                reply.writeByteArray(bytes);
            }
        } catch (Throwable t) {
            writeError(reply, t.getMessage() == null ? "read failed" : t.getMessage());
        }
    }

    private static void handleWrite(Parcel data, Parcel reply) {
        int handle = data.readInt();
        byte[] bytes = data.createByteArray();

        if (bytes == null) {
            writeError(reply, "missing write data");
            return;
        }
        if (bytes.length > MAX_WRITE_BYTES) {
            writeError(reply, "write too large");
            return;
        }

        Child child = getChild(handle);
        if (child == null) {
            writeError(reply, "unknown handle");
            return;
        }

        try {
            child.write(bytes);
            reply.writeInt(AdbShellProtocol.STATUS_OK);
        } catch (Throwable t) {
            writeError(reply, "write failed: " + t.getMessage());
        }
    }

    private static void handleWait(Parcel data, Parcel reply) {
        int handle = data.readInt();
        long timeoutMs = data.readLong();

        Child child = getChild(handle);
        if (child == null) {
            writeError(reply, "unknown handle");
            return;
        }

        try {
            int result = child.waitFor(timeoutMs);
            if (result == Child.WAIT_TIMEOUT) {
                reply.writeInt(AdbShellProtocol.STATUS_TIMEOUT);
            } else {
                reply.writeInt(AdbShellProtocol.STATUS_OK);
                reply.writeInt(result);
            }
        } catch (Throwable t) {
            writeError(reply, t.getMessage() == null ? "wait failed" : t.getMessage());
        }
    }

    private static void handleDestroy(Parcel data, Parcel reply) {
        int handle = data.readInt();

        Child child;
        synchronized (CHILDREN_LOCK) {
            child = CHILDREN.remove(handle);
        }

        if (child != null) {
            child.destroy();
        }

        reply.writeInt(AdbShellProtocol.STATUS_OK);
    }

    private static void handleExitValue(Parcel data, Parcel reply) {
        int handle = data.readInt();

        Child child = getChild(handle);
        if (child == null) {
            writeError(reply, "unknown handle");
            return;
        }

        if (!child.hasExited()) {
            writeError(reply, "process hasn't exited");
            return;
        }

        reply.writeInt(AdbShellProtocol.STATUS_OK);
        reply.writeInt(child.exitCode());
    }

    private static void handleStop(Parcel reply) {
        reply.writeInt(AdbShellProtocol.STATUS_OK);
        stopping = true;

        Thread stopper = new Thread(new Runnable() {
            @Override
            public void run() {
                sleepQuietly(150);
                stopServer();
            }
        }, "AdbShellStop");
        stopper.setDaemon(true);
        stopper.start();
    }

    private static Child getChild(int handle) {
        synchronized (CHILDREN_LOCK) {
            return CHILDREN.get(handle);
        }
    }

    private static void writeError(Parcel reply, String message) {
        reply.writeInt(AdbShellProtocol.STATUS_ERROR);
        reply.writeString(message == null ? "unknown error" : message);
    }

    private static void stopServer() {
        synchronized (CHILDREN_LOCK) {
            for (Child child : CHILDREN.values()) {
                child.destroy();
            }
            CHILDREN.clear();
        }

        Log.i(TAG, "stopped");
        System.exit(0);
    }

    // ============================================================
    // 子进程
    // ============================================================

    private static final class Child {

        static final int WAIT_TIMEOUT = Integer.MIN_VALUE;

        private final java.lang.Process process;
        private final OutputStream stdin;
        private final StreamBuffer stdout;
        private final StreamBuffer stderr;

        private volatile boolean exited = false;
        private volatile boolean destroyed = false;
        private volatile int exitCode = 0;
        private final Object exitLock = new Object();

        Child(java.lang.Process process) {
            this.process = process;
            this.stdin = process.getOutputStream();
            this.stdout = new StreamBuffer(process.getInputStream());
            this.stderr = new StreamBuffer(process.getErrorStream());

            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    int code;
                    try {
                        code = process.waitFor();
                    } catch (Throwable t) {
                        code = 127;
                    }

                    synchronized (exitLock) {
                        exitCode = code;
                        exited = true;
                        exitLock.notifyAll();
                    }
                }
            }, "AdbShellChildWaiter");
            waiter.setDaemon(true);
            waiter.start();
        }

        byte[] read(int stream, int maxBytes) throws IOException {
            if (destroyed) {
                throw new IOException("child destroyed");
            }

            StreamBuffer buffer = stream == 0 ? stdout : stderr;
            return buffer.read(maxBytes);
        }

        void write(byte[] bytes) throws IOException {
            if (destroyed) {
                throw new IOException("child destroyed");
            }

            stdin.write(bytes);
            stdin.flush();
        }

        int waitFor(long timeoutMs) throws IOException {
            synchronized (exitLock) {
                if (destroyed) {
                    throw new IOException("child destroyed");
                }

                if (timeoutMs <= 0) {
                    while (!exited && !destroyed) {
                        try {
                            exitLock.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("wait interrupted");
                        }
                    }
                } else {
                    long deadline = System.currentTimeMillis() + timeoutMs;
                    while (!exited && !destroyed) {
                        long remaining = deadline - System.currentTimeMillis();
                        if (remaining <= 0) {
                            return WAIT_TIMEOUT;
                        }
                        try {
                            exitLock.wait(remaining);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("wait interrupted");
                        }
                    }
                }

                if (destroyed) {
                    throw new IOException("child destroyed");
                }

                return exitCode;
            }
        }

        boolean hasExited() {
            synchronized (exitLock) {
                return exited && !destroyed;
            }
        }

        int exitCode() {
            synchronized (exitLock) {
                return exitCode;
            }
        }

        void destroy() {
            destroyed = true;

            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
                // 进程可能已经自己退出了。
            }

            closeQuietly(stdin);
            stdout.close();
            stderr.close();

            synchronized (exitLock) {
                exitLock.notifyAll();
            }
        }
    }

    /**
     * stdout / stderr 的缓冲。
     *
     * Binder 的 OP_READ 是同步调用，但子进程不一定马上有输出，所以用后台线程
     * 把数据读进队列，OP_READ 在队列上等待。这个语义和 native 服务端的
     * blocking read + poll 一致。
     */
    private static final class StreamBuffer {

        private final InputStream input;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private final Object lock = new Object();

        private boolean eof = false;
        private boolean closed = false;

        StreamBuffer(InputStream input) {
            this.input = input;

            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buffer = new byte[8192];

                    try {
                        while (!closed) {
                            int n = input.read(buffer);
                            if (n < 0) {
                                break;
                            }
                            if (n == 0) {
                                continue;
                            }

                            byte[] chunk = new byte[n];
                            System.arraycopy(buffer, 0, chunk, 0, n);

                            synchronized (lock) {
                                if (closed) {
                                    break;
                                }
                                chunks.addLast(chunk);
                                lock.notifyAll();
                            }
                        }
                    } catch (Throwable ignored) {
                        // 进程被 destroy 时 read 会抛异常，按 EOF 处理。
                    } finally {
                        synchronized (lock) {
                            eof = true;
                            lock.notifyAll();
                        }
                    }
                }
            }, "AdbShellStreamReader");
            reader.setDaemon(true);
            reader.start();
        }

        byte[] read(int maxBytes) throws IOException {
            synchronized (lock) {
                while (chunks.isEmpty() && !eof && !closed) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("read interrupted");
                    }
                }

                if (closed && chunks.isEmpty()) {
                    return null;
                }

                if (chunks.isEmpty()) {
                    return null;
                }

                byte[] first = chunks.removeFirst();
                if (first.length <= maxBytes) {
                    return first;
                }

                byte[] head = new byte[maxBytes];
                System.arraycopy(first, 0, head, 0, maxBytes);

                byte[] tail = new byte[first.length - maxBytes];
                System.arraycopy(first, maxBytes, tail, 0, tail.length);
                chunks.addFirst(tail);

                return head;
            }
        }

        void close() {
            closed = true;
            try {
                input.close();
            } catch (Throwable ignored) {
                // ignore
            }

            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    private static void closeQuietly(OutputStream stream) {
        try {
            stream.close();
        } catch (Throwable ignored) {
            // ignore
        }
    }
}
