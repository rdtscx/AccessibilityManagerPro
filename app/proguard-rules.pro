# 无障碍管理器 Pro · R8 混淆规则
# 本应用无反射/动态加载，规则以"保留清单组件与系统绑定服务"为主

# 无障碍服务 / 通知监听服务 / 前台服务：Manifest 组件默认保留，此处显式声明兜底
-keep class com.acsmanager.pro.selfguard.SelfAccessService { *; }
-keep class com.acsmanager.pro.selfguard.SelfGuardService { *; }
-keep class com.acsmanager.pro.notif.NotifGateService { *; }
-keep class com.acsmanager.pro.watchdog.WatchdogService { *; }

# Shizuku UserService：由 Shizuku 服务端按类名反射实例化，类名/构造函数/Binder 事务
# 与方法名都不能被混淆或移除，否则 bindUserService 会失败（用户服务起不来）
-keep class com.acsmanager.pro.shizuku.CommandService { *; }
# ShizukuProvider / Shizuku API 由 Manifest 与 binder 事务动态调用，整包保留
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# 保留通过反射/系统回调访问的成员
-keepclassmembers class * {
    void onCheckedChanged(android.widget.CompoundButton, boolean);
}
