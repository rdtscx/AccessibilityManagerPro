package com.acsmanager.pro

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import com.acsmanager.pro.util.Prefs
import java.util.Locale

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        applyThemeMode()
        initShizukuListeners()
        // V5.2.2：启动后检测授权通道（ADB 授予 / Root / Shizuku），任一可用即自动开启自监控低耗电。
        // 延迟 1s 执行，等进程初始化完成；检测内部含 Root 探测，成功后进程内永久缓存，成本极低。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                // 安全网任务与自监控开关无关，先排上（有保护名单时才会真正干活）
                com.acsmanager.pro.selfguard.GuardJobService.ensureScheduled(this)
                com.acsmanager.pro.selfguard.SelfGuardService.enableIfChannelReady(this)
            } catch (t: Throwable) {
                Log.w(TAG, "auto enable self guard on app start failed", t)
            }
        }, 1000L)
    }

    /**
     * 全局崩溃日志捕获（V6.0.0）。
     *
     * 为什么这么做：无障碍/保活类工具在后台常驻，闪退时用户难以描述复现步骤，
     * 之前只能靠猜测排查。现在把未捕获异常（含线程名、堆栈、设备信息）写入
     * 本地文件 crash_log.txt（应用私有目录，不联网、不采集），下次闪退后把该文件
     * 发出来即可精确定位崩溃点。
     *
     * 实现要点：
     *  - 链式代理默认 Handler：先写日志再走系统默认处理（进程照常崩溃，行为不变）；
     *  - 日志按时间戳追加，最多保留 5 条崩溃记录，防止无限增长；
     *  - 写盘放后台线程，不阻塞崩溃流程。
     */
    private fun installCrashLogger() {
        try {
            val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    writeCrashLog(thread, throwable)
                } catch (t: Throwable) {
                }
                defaultHandler?.uncaughtException(thread, throwable)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "install crash logger failed", t)
        }
    }

    private fun writeCrashLog(thread: Thread, throwable: Throwable) {
        Thread {
            try {
                val sb = StringBuilder()
                sb.append("=== Crash @ ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
                    .append(" | Thread: ").append(thread.name)
                    .append(" | Android ").append(android.os.Build.VERSION.RELEASE)
                    .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")")
                    .append(" | ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                    .append(" | ver ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
                val sw = java.io.StringWriter()
                throwable.printStackTrace(java.io.PrintWriter(sw))
                sb.append(sw.toString()).append('\n')
                val dir = filesDir
                val file = java.io.File(dir, "crash_log.txt")
                // 保留最近 5 条崩溃记录：旧日志中超过 5 条的头部丢弃，避免文件无限增长
                val kept = if (file.exists()) {
                    try {
                        val lines = file.readLines().toMutableList()
                        val sep = "=== Crash"
                        val indexes = mutableListOf<Int>()
                        for (i in lines.indices) {
                            if (lines[i].startsWith(sep)) indexes.add(i)
                        }
                        // 只保留最后 5 条记录起始位置之后的内容
                        val start = if (indexes.size > 5) indexes[indexes.size - 5] else 0
                        lines.subList(start, lines.size).joinToString("\n").let { if (it.isEmpty()) "" else it + "\n" }
                    } catch (t: Throwable) {
                        ""
                    }
                } else {
                    ""
                }
                file.writeText(kept + sb.toString())
            } catch (t: Throwable) {
            }
        }.apply {
            isDaemon = true
            name = "acs-crash-logger"
        }.start()
    }

    /**
     * 注册 Shizuku Binder 连接/断开监听器（按官方指南「Acquire the Binder」）。
     *
     * 关键点：
     *  - ShizukuProvider 在 Application.onCreate 之前就已初始化，binder 很可能已经送达；
     *    因此必须用 **addBinderReceivedListenerSticky**（sticky 版会立即回放已到达的 binder），
     *    否则 shizukuBinderAlive 永远为 false，状态判断只能退化到每次 pingBinder()；
     *  - 监听器在 Application.onCreate 中全局注册一次，避免重复注册；
     *  - binder 到达时预绑定 UserService，binder 断开时清理缓存；
     *  - API < 24 时 Shizuku 不可用，跳过注册。
     */
    private fun initShizukuListeners() {
        if (Build.VERSION.SDK_INT < 24) return
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            rikka.shizuku.Shizuku.addBinderDeadListener(binderDeadListener)
            shizukuListenersRegistered = true
            Log.i(TAG, "Shizuku listeners registered (sticky)")
        } catch (t: Throwable) {
            Log.w(TAG, "register Shizuku listeners failed", t)
        }
    }

    private val binderReceivedListener = rikka.shizuku.Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        shizukuBinderAlive = true
        // V5.2.2：Shizuku 通道就绪（用户授权/启动 Shizuku）时，自动开启自监控低耗电
        try {
            com.acsmanager.pro.selfguard.SelfGuardService.enableIfChannelReady(this)
        } catch (t: Throwable) {
            Log.w(TAG, "auto enable self guard on shizuku binder failed", t)
        }
        // 按官方指南预绑定 UserService（回调在主线程，此处不阻塞）
        try {
            com.acsmanager.pro.core.Privilege.prepareUserService()
        } catch (t: Throwable) {
            Log.w(TAG, "prepare Shizuku user service failed", t)
        }
    }

    private val binderDeadListener = rikka.shizuku.Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder dead")
        shizukuBinderAlive = false
        try {
            com.acsmanager.pro.core.Privilege.onUserServiceLost()
        } catch (t: Throwable) {
            Log.w(TAG, "clear Shizuku user service failed", t)
        }
    }

    /**
     * 语言切换：通过 createConfigurationContext 在上下文创建时注入语言配置，
     * 替代已废弃的 resources.updateConfiguration（API 25+ 不推荐）。
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(wrapLocale(base))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(wrapLocaleConfig(newConfig))
    }

    private fun wrapLocale(base: Context): Context {
        val lang = Prefs.language(base)
        if (lang != "zh" && lang != "en") return base
        return try {
            val locale = Locale(lang)
            Locale.setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            base.createConfigurationContext(config)
        } catch (t: Throwable) {
            Log.w(TAG, "wrapLocale failed", t)
            base
        }
    }

    private fun wrapLocaleConfig(config: Configuration): Configuration {
        val lang = Prefs.language(this)
        if (lang != "zh" && lang != "en") return config
        return try {
            val locale = Locale(lang)
            Locale.setDefault(locale)
            Configuration(config).apply { setLocale(locale) }
        } catch (t: Throwable) {
            config
        }
    }

    /**
     * 7.0.4：外观主题改为强制跟随系统。
     * 旧版本允许在实验页/设置页手动指定浅色/深色，现已移除入口；
     * 这里同时清掉历史遗留的 theme 偏好，避免老用户升级后仍被旧值锁在某个模式里。
     */
    private fun applyThemeMode() {
        Prefs.clearLegacyThemeMode(this)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    companion object {
        private const val TAG = "AcsProApp"

        /** Shizuku Binder 当前是否存活（由监听器维护），供 Privilege 模块快速判断。 */
        @Volatile
        var shizukuBinderAlive = false
            private set

        /** 监听器是否已注册（幂等保护）。 */
        @Volatile
        var shizukuListenersRegistered = false
            private set
    }
}
