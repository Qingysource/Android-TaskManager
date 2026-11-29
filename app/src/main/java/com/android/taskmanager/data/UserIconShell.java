package com.android.taskmanager.data;

import android.graphics.Bitmap;
import android.os.IBinder;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;

/**
 * shell / root 身份的 UserManager.getUserIcon 取头像入口。
 *
 * 由 AndroidService 通过 app_process + APK CLASSPATH 启动：
 *     app_process /system/bin com.android.taskmanager.data.UserIconShell <userId>
 *
 * 只把 PNG 的 base64 打到 stdout；失败打 stderr 并退出。调用方只读 stdout，
 * 所以权限拒绝 / 隐藏 API 拦截都不会污染结果。
 */
public final class UserIconShell {

    private UserIconShell() {
    }

    public static void main(String[] args) {

        try {

            if (args.length < 1) {
                return;
            }

            int userId = Integer.parseInt(args[0]);

            Class<?> serviceManagerClass = Class.forName("android.os.ServiceManager");
            Method getService = serviceManagerClass.getDeclaredMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "user");

            if (binder == null) {
                return;
            }

            Class<?> stubClass = Class.forName("android.os.IUserManager$Stub");
            Method asInterface = stubClass.getDeclaredMethod("asInterface", IBinder.class);
            Object userManager = asInterface.invoke(null, binder);

            Class<?> userManagerInterface = Class.forName("android.os.IUserManager");
            Method getUserIcon = userManagerInterface.getMethod("getUserIcon", int.class);
            Bitmap bitmap = (Bitmap) getUserIcon.invoke(userManager, userId);

            if (bitmap == null) {
                return;
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);

            System.out.println(Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));

        } catch (Throwable t) {
            System.err.println("ERR:" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }
}
