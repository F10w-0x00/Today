# Keep Shizuku UserService and AIDL interfaces intact under R8 full mode.
-keep class io.github.f10w.today.privileged.TodayShellService { *; }
-keep class io.github.f10w.today.privileged.ITodayShellService { *; }
-keep class io.github.f10w.today.privileged.ITodayShellService$Stub { *; }
-keep class rikka.shizuku.** { *; }

# Keep JobService constructor
-keep class io.github.f10w.today.collector.SyncJobService { *; }
