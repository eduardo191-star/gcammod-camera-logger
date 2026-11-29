# Shizuku user service classes are loaded reflectively by the privileged process.
-keep class com.gcammod.cameralogger.LogService { *; }
-keep interface com.gcammod.cameralogger.ILogService { *; }
-keep class rikka.shizuku.** { *; }
