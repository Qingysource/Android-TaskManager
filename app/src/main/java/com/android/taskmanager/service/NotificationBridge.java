package com.android.taskmanager.service;

import android.os.IBinder;
import android.os.Parcel;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;

/**
 * Root 侧的 NMS Binder 桥。
 *
 * 为什么要有这个类：
 * Android 15 的 Notification 构造函数 / writeToParcel 会读 DeviceConfig，
 * 而 app_process 以 root 身份启动时没有注册 Application，构造 Notification 会直接抛
 * "Cannot read value from namespace systemui from DeviceConfig"。
 *
 * 所以应用进程负责构造 Notification / 渠道列表并写成 Parcel 字节；这个桥只负责：
 * - enqueue：把 Notification 字节原样拼进 enqueueNotificationWithTag 的 data Parcel；
 * - channel：把 ParceledListSlice 字节拼进 createNotificationChannelsForPackage。
 * 最后用 root 进程直接 transact 到 notification 服务。
 *
 * 这个类不引用任何 Kotlin / Compose / App 代码，确保 app_process 加载时不会拉起应用依赖。
 */
public final class NotificationBridge {

    private static final String DESCRIPTOR = "android.app.INotificationManager";

    public static void main(String[] args) {
        try {
            if (args.length < 1) {
                System.out.println("USAGE: NotificationBridge <enqueue|channel> ...");
                System.exit(2);
            }
            String mode = args[0];
            if ("enqueue".equals(mode)) {
                enqueue(args);
            } else if ("channel".equals(mode)) {
                createChannels(args);
            } else {
                System.out.println("FAILED unknown mode " + mode);
                System.exit(2);
            }
        } catch (Throwable error) {
            Throwable cause = unwrap(error);
            System.out.println("FAILED " + cause.getClass().getName() + ": " + cause.getMessage());
            cause.printStackTrace(System.out);
            System.exit(1);
        }
    }

    /**
     * args: enqueue <notification-parcel> <targetPkg> <callerPkg> <tag> <id> <userId>
     */
    private static void enqueue(String[] args) throws Exception {
        if (args.length < 7) {
            System.out.println("USAGE: NotificationBridge enqueue <parcel-file> <targetPkg> <callerPkg> <tag> <id> <userId>");
            System.exit(2);
        }

        String parcelPath = args[1];
        String targetPkg = args[2];
        String callerPkg = args[3];
        String tag = args[4];
        int id = Integer.parseInt(args[5]);
        int userId = Integer.parseInt(args[6]);

        byte[] notificationBytes = readAll(parcelPath);
        if (notificationBytes.length == 0) {
            System.out.println("FAILED empty notification parcel");
            System.exit(3);
        }

        Parcel notificationParcel = Parcel.obtain();
        notificationParcel.unmarshall(notificationBytes, 0, notificationBytes.length);
        notificationParcel.setDataPosition(0);

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(targetPkg);
            data.writeString(callerPkg);
            data.writeString(tag);
            data.writeInt(id);
            data.appendFrom(notificationParcel, 0, notificationParcel.dataSize());
            data.writeInt(userId);

            IBinder binder = notificationService();
            if (binder == null) {
                System.out.println("FAILED notification service not found");
                System.exit(4);
            }

            binder.transact(transactionCode("TRANSACTION_enqueueNotificationWithTag"), data, reply, 0);
            reply.readException();
            System.out.println("ENQUEUED pkg=" + targetPkg + " caller=" + callerPkg
                    + " userId=" + userId + " tag=" + tag + " id=" + id);
        } finally {
            reply.recycle();
            data.recycle();
            notificationParcel.recycle();
        }
    }

    /**
     * args: channel <channels-parcel> <targetPkg> <targetUid>
     *
     * channels-parcel 是应用进程按 Parcel.writeTypedObject(ParceledListSlice, 0) 的格式写好的：
     * writeInt(1) + ParceledListSlice.writeToParcel()。
     */
    private static void createChannels(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.println("USAGE: NotificationBridge channel <channels-parcel> <targetPkg> <targetUid>");
            System.exit(2);
        }

        String parcelPath = args[1];
        String targetPkg = args[2];
        int targetUid = Integer.parseInt(args[3]);

        byte[] channelsBytes = readAll(parcelPath);
        if (channelsBytes.length == 0) {
            System.out.println("FAILED empty channels parcel");
            System.exit(3);
        }

        Parcel channelsParcel = Parcel.obtain();
        channelsParcel.unmarshall(channelsBytes, 0, channelsBytes.length);
        channelsParcel.setDataPosition(0);

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(targetPkg);
            data.writeInt(targetUid);
            data.appendFrom(channelsParcel, 0, channelsParcel.dataSize());

            IBinder binder = notificationService();
            if (binder == null) {
                System.out.println("FAILED notification service not found");
                System.exit(4);
            }

            binder.transact(transactionCode("TRANSACTION_createNotificationChannelsForPackage"), data, reply, 0);
            reply.readException();
            System.out.println("CHANNEL_CREATED pkg=" + targetPkg + " uid=" + targetUid);
        } finally {
            reply.recycle();
            data.recycle();
            channelsParcel.recycle();
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return current;
    }

    private static byte[] readAll(String path) throws Exception {
        File file = new File(path);
        byte[] bytes = new byte[(int) file.length()];
        FileInputStream input = new FileInputStream(file);
        try {
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read <= 0) break;
                offset += read;
            }
            if (offset == bytes.length) return bytes;
            byte[] shorter = new byte[offset];
            System.arraycopy(bytes, 0, shorter, 0, offset);
            return shorter;
        } finally {
            input.close();
        }
    }

    private static IBinder notificationService() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        return (IBinder) serviceManager.getMethod("getService", String.class)
                .invoke(null, "notification");
    }

    private static int transactionCode(String fieldName) throws Exception {
        Class<?> stub = Class.forName("android.app.INotificationManager$Stub");
        Field field = stub.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.getInt(null);
    }
}
