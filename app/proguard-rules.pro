# R8 正式版规则。
#
# 本项目有几类“运行时按字符串找类/方法”的入口，R8 看不到引用，
# 全量优化时会把它们删掉或改名；Debug 不跑 R8，所以只有正式版会坏。

# 1) app_process 入口：类名是拼在 shell 命令里的，代码里只有 Class.name。
#    被删/改名后，root、Shizuku 侧起进程会直接 ClassNotFoundException。
#    ADB Shell 服务端已并回 App 的 classes.dex，必须保留主类和内部类。
-keep class com.android.taskmanager.service.AdbShellServer { *; }
-keep class com.android.taskmanager.service.AdbShellServer$* { *; }
-keep class com.android.taskmanager.service.AdbShellProtocol { *; }
-keep class com.android.taskmanager.data.UserIconShell { *; }
-keep class com.android.taskmanager.service.NotificationBridge { *; }
-keep class com.android.taskmanager.service.NotificationBridge$* { *; }

# 2) Shizuku API：ShizukuManager 通过 Class.forName("rikka.shizuku.Shizuku")
#    和 getDeclaredMethod 调用 newProcess，类名和方法名都不能被混淆。
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }
