package com.acsmanager.pro.selfguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.acsmanager.pro.R
import com.acsmanager.pro.core.AccessServiceRepo
import com.acsmanager.pro.core.Privilege
import com.acsmanager.pro.core.ServiceStateController
import com.acsmanager.pro.keepalive.AdaptiveHeartbeatManager
import com.acsmanager.pro.keepalive.KeepAliveEngine
import com.acsmanager.pro.keepalive.ResourceMonitor
import com.acsmanager.pro.security.AuditLogger
import com.acsmanager.pro.ui.MainActivity
import com.acsmanager.pro.util.Prefs
import com.acsmanager.pro.watchdog.EventLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 无障碍自监控前台服务（低耗电核心）。
 *
 * 原理：注册 [ContentObserver] 监听 Settings.Secure 数据库变更 —— 数据库只在真正变化时
 * 回调，零轮询、零常驻 CPU 开销（对比周期轮询的看门狗，这是"降低耗电"的关键实现）。
 *
 * 行为：当本应用的无障碍服务（[SelfAccessService]）被用户/系统关闭时：
 *  1. ContentObserver 立即收到变更回调；
 *  2. 延迟 [Prefs.selfGuardDelayMs]（默认 1000ms = 需求中的"延迟一秒"）；
 *  3. 通过当前最佳授权通道（ADB 授予的 WRITE_SECURE_SETTINGS / Root / Shizuku）
 *     把本组件写回 enabled_accessibility_services 并置 accessibility_enabled=1，立即拉起；
 *  4. 无任何授权通道时：发通知提醒 + 打开系统无障碍设置页（系统限制，无法静默自启）。
 */
class SelfGuardService : Service() {

    companion object {
        private const val TAG = "AcsSelfGuard"
        private const val CHANNEL_ID = "self_guard"
        private const val NOTIF_ID = 102
        const val ACTION_START = "com.acsmanager.pro.action.SELFGUARD_START"
        const val ACTION_STOP = "com.acsmanager.pro.action.SELFGUARD_STOP"

        /** 主线程 Handler（供静态方法在主线程启动服务 / 回调 UI）。 */
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        /** 本应用自身正在执行开关操作的服务集合（冷却期内忽略 ContentObserver 回调，避免误报丢失）。 */
        private val selfOperating: MutableSet<String> =
            java.util.Collections.synchronizedSet(mutableSetOf<String>())
        private const val SELF_OP_COOLDOWN_MS = 3000L
        private val selfOpHandler = android.os.Handler(android.os.Looper.getMainLooper())
        /** 每个服务对应的冷却期结束 Runnable，用于精确移除旧回调（修复 removeCallbacksAndMessages 无法匹配无 token Runnable 的问题）。 */
        private val selfOpRunnables = java.util.Collections.synchronizedMap(mutableMapOf<String, Runnable>())

        /** 标记本应用正在操作某个服务（开启/关闭），操作后冷却期内不触发丢失检测。 */
        fun markSelfOperating(flatten: String) {
            selfOperating.add(flatten)
            // 先移除该服务上一次的冷却期回调，避免旧回调提前清除状态
            selfOpRunnables.remove(flatten)?.let { selfOpHandler.removeCallbacks(it) }
            val r = Runnable {
                selfOperating.remove(flatten)
                selfOpRunnables.remove(flatten)
            }
            selfOpRunnables[flatten] = r
            selfOpHandler.postDelayed(r, SELF_OP_COOLDOWN_MS)
        }

        /** 查询服务是否在本应用自身操作的冷却期内。 */
        fun isSelfOperating(flatten: String): Boolean = flatten in selfOperating

        fun start(ctx: Context) {
            val i = Intent(ctx, SelfGuardService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
                Prefs.setSelfGuardStartPending(ctx, false)
            } catch (t: Throwable) {
                // Android 12+ 后台启动前台服务受限（开机广播 / 冷启动）：记录待启动，
                // 由下一次进入前台时补起，避免"开关显示开启但服务没跑"的假象
                Log.w(TAG, "startForegroundService blocked, mark pending", t)
                try {
                    Prefs.setSelfGuardStartPending(ctx, Prefs.isSelfGuardEnabled(ctx))
                } catch (t2: Throwable) {
                }
            }
        }

        /** 7.0.1：应用在前台时补启动此前被系统拒绝的后台启动请求。 */
        fun startIfPending(ctx: Context) {
            if (!Prefs.isSelfGuardStartPending(ctx)) return
            if (!Prefs.isSelfGuardEnabled(ctx)) {
                Prefs.setSelfGuardStartPending(ctx, false)
                return
            }
            Log.i(TAG, "retry pending self guard start in foreground")
            start(ctx)
        }

        /**
         * 授权通道联动（V5.2.2）：检测到任一授权通道（ADB 授予 / Root / Shizuku）可用，
         * 且自监控未开启、用户也未手动关闭过时，自动开启"无障碍自监控（低耗电）"并拉起服务。
         *
         * 设计要点：
         *  - 幂等：自监控已开启时直接返回，不重复启动；
         *  - 尊重用户：用户在界面手动关闭过自监控（isAutoSelfGuardDisabledByUser=true）
         *    后不再自动开启，避免与用户操作意图冲突；
         *  - 无感：自动开启不弹 Toast、不申请通知权限，纯后台静默完成；
         *  - 无通道时不开启：自监控的自动拉起依赖授权通道，无通道时开启只会徒增
         *    常驻通知与无意义的"请手动开启"引导，故仅在通道就绪后联动。
         *
         * 异步化（V6.0.0）：Root 探测会 fork su 进程（最坏阻塞数秒），若在主线程执行
         * 会导致应用卡死甚至 ANR 闪退。现改为后台线程探测通道、主线程启动服务，
         * 调用方不阻塞；[onDone] 在主线程回调（可为 null），便于 UI 刷新同步开关状态。
         */
        fun enableIfChannelReady(ctx: Context, onDone: (() -> Unit)? = null) {
            try {
                // 已开启则直接回调（幂等，避免无谓的后台探测）
                if (Prefs.isSelfGuardEnabled(ctx)) {
                    onDone?.invoke()
                    return
                }
                // 用户手动关闭过：不再自动开启，直接回调
                if (Prefs.isAutoSelfGuardDisabledByUser(ctx)) {
                    onDone?.invoke()
                    return
                }
                Thread {
                    try {
                        // 通道探测（含 Root su 探测，可能耗时数秒）放后台线程
                        val channel = Privilege.bestChannel(ctx)
                        if (channel == Privilege.Channel.NONE) {
                            mainHandler.post { onDone?.invoke() }
                            return@Thread
                        }
                        Log.i(TAG, "auto enable self guard: channel=$channel")
                        Prefs.setAutoSelfGuardDisabledByUser(ctx, false)
                        Prefs.setSelfGuardEnabled(ctx, true)
                        EventLog.record(ctx, EventLog.TYPE_RESTORED, ctx.packageName, "auto enabled self guard via $channel")
                        mainHandler.post {
                            start(ctx)
                            onDone?.invoke()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "auto enable self guard failed", t)
                        mainHandler.post { onDone?.invoke() }
                    }
                }.apply {
                    isDaemon = true
                    name = "acs-channel-enabler"
                }.start()
            } catch (t: Throwable) {
                Log.w(TAG, "auto enable self guard failed", t)
                onDone?.invoke()
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SelfGuardService::class.java))
        }

        /** 进程内服务是否存活（onStartCommand 置 true，onDestroy 置 false）。 */
        @Volatile
        var alive = false
            private set

        fun isRunning(ctx: Context): Boolean {
            // 7.0.1：优先用进程内标记。Android 13 未授予 POST_NOTIFICATIONS 时前台通知不可见，
            // activeNotifications 恒为空，会导致 isRunning 误判为"未运行"，进而反复启停服务。
            if (alive) return true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
            return try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
                nm.activeNotifications.any { it.id == NOTIF_ID }
            } catch (t: Throwable) {
                false
            }
        }

        fun selfComponent(ctx: Context): ComponentName =
            ComponentName(ctx, SelfAccessService::class.java)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var observerRegistered = false
    private var screenReceiverRegistered = false

    /** 资源监控器（熔断机制） */
    private val resourceMonitor by lazy { ResourceMonitor(this) }

    /** 屏幕状态广播：熄屏进入休眠（暂停保活巡检），亮屏恢复。 */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> enterDoze()
                Intent.ACTION_SCREEN_ON -> exitDoze()
            }
        }
    }

    /** 熄屏休眠：暂停应用保活巡检，自监控兜底巡检降频至 15 分钟。 */
    private fun enterDoze() {
        if (!Prefs.dozeModeEnabled(this)) return
        Prefs.setDozeActive(true)
        KeepAliveEngine.pause()
        handler.removeCallbacks(fallbackRunnable)
        handler.postDelayed(fallbackRunnable, 15 * 60_000L)
        Log.i(TAG, "doze: screen off, keepalive paused, fallback 15min")
    }

    /** 亮屏恢复：恢复应用保活巡检，自监控兜底巡检恢复 5 分钟。 */
    private fun exitDoze() {
        if (!Prefs.isDozeActive()) return
        Prefs.setDozeActive(false)
        KeepAliveEngine.resume()
        handler.removeCallbacks(fallbackRunnable)
        handler.postDelayed(fallbackRunnable, 5 * 60_000L)
        Log.i(TAG, "doze: screen on, keepalive resumed, fallback 5min")
    }

    /** ContentObserver：Settings.Secure 数据库任何变更都会回调（低耗电关键）。 */
    private val secureObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            // 防抖：连续变更时合并为一次检测，避免用户操作开关期间频繁触发恢复造成竞态覆盖
            handler.removeCallbacks(debounceRunnable)
            handler.postDelayed(debounceRunnable, 500L)
        }
    }

    /** 防抖后的实际检测入口。 */
    private val debounceRunnable = Runnable { onSecureChanged() }

    /** 兜底慢检：ContentObserver 意外失效时的最后防线。
     *  V3.3：使用自适应心跳策略，根据设备状态动态调整间隔。
     *  - 熔断模式（低电量/过热）：完全暂停
     *  - 息屏低功耗：15 分钟
     *  - 亮屏标准：5 分钟
     *  - 充电高性能：2 分钟
     */
    private val fallbackRunnable = object : Runnable {
        override fun run() {
            // 熔断模式下跳过本次检测
            if (AdaptiveHeartbeatManager.isSuspended()) {
                Log.d(TAG, "circuit breaker active, skip fallback check")
                // 7.0.4 修复：熔断期间原先直接 return，兜底巡检此后永不再排期，
                // 一旦 ContentObserver 失效就彻底失去自愈能力。现改为 30 分钟后复查熔断状态。
                handler.postDelayed(this, 30 * 60_000L)
                return
            }
            onSecureChanged()
            val interval = getCurrentHeartbeatInterval()
            handler.postDelayed(this, interval)
        }
    }

    /**
     * 获取当前自适应心跳间隔（毫秒）。
     * 综合考虑：熔断状态、屏幕状态、充电状态、用户设置。
     */
    private fun getCurrentHeartbeatInterval(): Long {
        // 熔断模式：不应该走到这里，但兜底处理
        if (AdaptiveHeartbeatManager.isSuspended()) {
            return 30 * 60_000L // 30分钟后再检查熔断是否解除
        }

        // 优先使用自适应心跳管理器推荐的间隔
        val adaptiveInterval = AdaptiveHeartbeatManager.getRecommendedIntervalMs()
        if (adaptiveInterval > 0) {
            // 基础间隔：自适应模式推荐值
            return adaptiveInterval * 2 // ContentObserver 是事件驱动，兜底检查频率减半
        }

        // 兜底：原有息屏/亮屏逻辑
        return if (Prefs.isDozeActive()) 15 * 60_000L else 5 * 60_000L
    }

    private var restoringServices = mutableSetOf<String>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        if (!startAsForeground(buildNotification())) {
            alive = false
            stopSelf()
            return START_NOT_STICKY
        }
        alive = true

        // V3.3：注册自适应心跳管理器（监听充电、屏幕、电量、温度）
        AdaptiveHeartbeatManager.register(this)
        com.acsmanager.pro.health.HealthDashboardManager.onServiceStarted()

        if (!observerRegistered) {
            observerRegistered = true
            contentResolver.registerContentObserver(
                Settings.Secure.CONTENT_URI, true, secureObserver
            )
            handler.post(fallbackRunnable)
            Log.i(TAG, "ContentObserver registered on Settings.Secure")
        }
        // 注册屏幕状态监听（熄屏休眠 / 亮屏恢复）
        if (!screenReceiverRegistered) {
            screenReceiverRegistered = true
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            // Android 13+ (API 33+) 必须显式指定 RECEIVER_NOT_EXPORTED，否则 SecurityException 闪退
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenReceiver, filter)
            }
            Log.i(TAG, "Screen state receiver registered")
        }
        // 7.0.6：排期安全网任务——即使本服务之后被系统清掉，也能在 15 分钟内被重新拉起并补写名单
        GuardJobService.ensureScheduled(this)

        // 启动后立即检测一次：覆盖开机、服务重启、应用从后台恢复等场景，
        // 确保锁定/开机保活的服务在任何情况下被关闭后都能被拉起。
        handler.post { onSecureChanged() }
        return START_STICKY
    }

    /**
     * 前台服务启动兼容：
     *  - Android 14+（targetSdk 34）：必须显式传入与 manifest 匹配的服务类型，否则抛
     *    MissingForegroundServiceTypeException 导致应用闪退；
     *  - Android 13 及以下：两参重载即可（FOREGROUND_SERVICE_TYPE_NONE 已在 API 34 废弃）。
     */
    private fun startAsForeground(n: Notification): Boolean {
        // 7.0.1：startForegroundService 之后若 startForeground 抛异常而未被捕获，
        // 系统会在 5 秒后判"未及时转入前台" → ANR/闪退。所有分支统一捕获并降级。
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed, fallback to 2-arg", t)
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, n)
                true
            } catch (t2: Throwable) {
                Log.w(TAG, "startForeground fallback failed, stop self", t2)
                false
            }
        }
    }

    /**
     * 检测本应用无障碍 + 所有需要保护的无障碍服务是否被关闭：
     *  自身、锁定（锁按钮）、看门狗保护名单、开机启动保活集合。
     * 被关闭则延迟后通过通道立即拉起（无感保活）。
     *
     * 修复要点：
     *  - 丢失事件按服务逐条记录，pkg 字段写入被关闭服务的真实包名（而非本应用包名），
     *    便于事件监控页准确显示"哪个软件的无障碍被关闭"；
     *  - 本应用自身操作冷却期内的服务不判定为丢失，避免开关回写触发误报；
     *  - 非自身服务使用更短的恢复延迟（300ms），自身服务保持用户可配延迟。
     */
    private fun onSecureChanged() {
        // 7.0.6：通知监听恢复原先放在所有提前 return 之后，只要没有无障碍服务丢失就永远
        // 走不到这里（通知使用权被系统收回时无法自动恢复）。现提前到最前面，独立判断。
        restoreNotificationListenerIfNeeded()

        // 归一化后再比较：ROM 可能把组件写成 pkg/.Cls，直接字符串比会误判"已关闭"
        val enabled = AccessServiceRepo.enabledSet(this)
        val toRestore = mutableListOf<String>()

        // 检查 accessibility_enabled 全局开关：若有受保护服务但全局开关被关闭，先修复全局开关
        val protectedAll = mutableSetOf<String>().apply {
            add(selfComponent(this@SelfGuardService).flattenToString())
            addAll(Prefs.lockedAccessibilityServices(this@SelfGuardService))
            addAll(Prefs.protectedServices(this@SelfGuardService))
            addAll(Prefs.bootAccessibilityServices(this@SelfGuardService))
        }
        val hasProtectedEnabled = protectedAll.any { AccessServiceRepo.canonical(it) in enabled }
        if (hasProtectedEnabled && !AccessServiceRepo.isAccessibilityEnabled(this)) {
            Log.w(TAG, "accessibility_enabled=0 but protected services present, fixing...")
            EventLog.record(this, EventLog.TYPE_WARN, packageName, "accessibility_enabled=0, auto-fixing")
            scope.launch {
                val fixed = withContext(Dispatchers.IO) {
                    try {
                        // Root / Shizuku 统一走 execShell（带转义与结果判定）；APP_GRANTED 直写
                        when (Privilege.bestChannel(this@SelfGuardService)) {
                            Privilege.Channel.APP_GRANTED -> {
                                android.provider.Settings.Secure.putString(
                                    contentResolver, "accessibility_enabled", "1"
                                )
                                true
                            }
                            Privilege.Channel.ROOT, Privilege.Channel.SHIZUKU -> {
                                val out = Privilege.execShell(
                                    this@SelfGuardService,
                                    "settings", "put", "secure", "accessibility_enabled", "1"
                                )
                                // 空输出 = 成功；null/error = 失败
                                out != null && !out.contains("error", ignoreCase = true)
                            }
                            else -> false
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "fix accessibility_enabled failed", t)
                        false
                    }
                }
                if (fixed) {
                    EventLog.record(this@SelfGuardService, EventLog.TYPE_RESTORED, packageName, "accessibility_enabled restored to 1")
                }
            }
        }

        val self = AccessServiceRepo.canonical(selfComponent(this).flattenToString())
        if (self !in enabled) toRestore.add(self)
        // 锁定 + 看门狗保护 + 开机启动保活 合并去重
        val protected = mutableSetOf<String>()
        protected.addAll(Prefs.lockedAccessibilityServices(this))
        protected.addAll(Prefs.protectedServices(this))
        protected.addAll(Prefs.bootAccessibilityServices(this))
        for (raw in protected) {
            val flat = AccessServiceRepo.canonical(raw)
            if (flat !in enabled && flat != self && flat !in toRestore) {
                // 本应用自身正在操作的服务（冷却期内）不判定为丢失，避免误报
                if (isSelfOperating(flat)) continue
                // 用户主动关闭的服务在冷却期内不恢复，让用户能正常关闭
                if (Prefs.isUserDisabledCooldown(this, flat)) continue
                toRestore.add(flat)
            }
        }
        if (toRestore.isEmpty()) return

        val pending = mutableListOf<String>()
        for (flat in toRestore) {
            if (flat in restoringServices) continue
            restoringServices.add(flat)
            pending.add(flat)
        }
        if (pending.isEmpty()) return

        // 逐条记录丢失事件：pkg = 被关闭服务的包名，detail = 完整组件名
        for (flat in pending) {
            val pkg = flat.substringBefore('/')
            EventLog.record(this, EventLog.TYPE_LOST, pkg, "accessibility off: $flat", EventLog.LEVEL_WARN)
            // V3.3：统计今日被杀次数
            Prefs.bumpTodayKilled(this)
            // V3.3：审计日志记录服务丢失
            AuditLogger.log(
                this,
                AuditLogger.OP_SERVICE_RESTORE,
                targetPackage = pkg,
                purpose = "无障碍服务被关闭，触发自动恢复",
                success = false
            )
        }

        // 恢复延迟策略：自身服务用用户配置的延迟（默认1s，给系统处理时间）；
        // 其他被锁定/保活的服务用更短的 300ms，减少服务中断空窗期。
        val hasSelf = self in pending
        val delay = if (hasSelf && pending.size == 1) {
            Prefs.selfGuardDelayMs(this).coerceIn(100L, 30_000L)
        } else {
            Prefs.selfGuardDelayMs(this).coerceIn(100L, 30_000L).coerceAtMost(500L)
        }
        handler.postDelayed({ attemptRestore(pending, attempt = 1) }, delay)
    }

    /**
     * 检查并恢复通知监听服务（NotifGateService）。
     *
     * 触发条件：
     *  - 用户已配置过通知级别（Prefs.notifLevels 非空），说明在用通知功能；
     *  - 且 NotifGateService 当前未被授权（系统关闭了通知使用权）；
     *  - 且本应用具备写入 Settings.Secure 的通道（APP_GRANTED / ROOT / SHIZUKU）。
     *
     * 恢复动作：
     *  - 把本应用的通知监听组件加入 enabled_notification_listeners；
     *  - 把 notification_access_enabled 置 1（总开关）。
     */
    private fun restoreNotificationListenerIfNeeded() {
        // 快速判断：用户根本没配置过任何通知级别（或从未开启通知历史）→ 不需要恢复
        val hasNotifConfig = Prefs.notifLevels(this).isNotEmpty() || Prefs.notifHistoryEnabled(this)
        if (!hasNotifConfig) return

        // 通知监听服务已开启 → 无需恢复
        if (com.acsmanager.pro.notif.NotifGateService.isEnabled(this)) return

        Log.i(TAG, "notification listener disabled, checking channel...")

        scope.launch {
            val restored = withContext(Dispatchers.IO) {
                try {
                    // 通道探测可能 fork su，必须放 IO 线程（原实现放在主线程回调里）
                    val channel = Privilege.bestChannel(this@SelfGuardService)
                    if (channel == Privilege.Channel.NONE) return@withContext false
                    EventLog.record(
                        this@SelfGuardService, EventLog.TYPE_WARN, packageName,
                        "notification listener off, auto-restoring"
                    )
                    val notifComponent = "$packageName/com.acsmanager.pro.notif.NotifGateService"
                    // 1. 读取当前 enabled_notification_listeners，追加本组件
                    val current = android.provider.Settings.Secure.getString(
                        contentResolver, "enabled_notification_listeners"
                    ) ?: ""
                    val list = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                    // 组件已在列表里也不能提前返回：总开关可能还是关的，下面还要补 notification_access_enabled；
                    // 但也不能重复 append，否则列表会出现两条相同组件
                    if (notifComponent !in list) list.add(notifComponent)
                    val newVal = list.joinToString(":")

                    // 2. 写入 enabled_notification_listeners
                    val writeOk = when (channel) {
                        Privilege.Channel.APP_GRANTED -> {
                            android.provider.Settings.Secure.putString(
                                contentResolver, "enabled_notification_listeners", newVal
                            )
                            true
                        }
                        Privilege.Channel.ROOT, Privilege.Channel.SHIZUKU -> {
                            val out = Privilege.execShell(
                                this@SelfGuardService,
                                "settings", "put", "secure", "enabled_notification_listeners", newVal
                            )
                            out != null && !out.contains("error", ignoreCase = true)
                        }
                        else -> false
                    }
                    if (!writeOk) return@withContext false

                    // 3. 打开通知使用权总开关
                    val accessOk = when (channel) {
                        Privilege.Channel.APP_GRANTED -> {
                            android.provider.Settings.Secure.putInt(
                                contentResolver, "notification_access_enabled", 1
                            )
                            true
                        }
                        Privilege.Channel.ROOT, Privilege.Channel.SHIZUKU -> {
                            val out = Privilege.execShell(
                                this@SelfGuardService,
                                "settings", "put", "secure", "notification_access_enabled", "1"
                            )
                            out != null && !out.contains("error", ignoreCase = true)
                        }
                        else -> false
                    }
                    accessOk
                } catch (t: Throwable) {
                    Log.w(TAG, "restore notification listener failed", t)
                    false
                }
            }
            if (restored) {
                EventLog.record(this@SelfGuardService, EventLog.TYPE_RESTORED, packageName, "notification listener restored")
            } else {
                EventLog.record(this@SelfGuardService, EventLog.TYPE_WARN, packageName, "notification listener restore failed")
            }
        }
    }

    /**
     * 尝试恢复丢失的无障碍服务。
     *
     * 修复要点：
     *  - 写入后立即回读验证，确认服务真正出现在 enabled_accessibility_services 中；
     *  - 恢复失败时自动重试（最多 3 次，指数退避 500ms/1s/2s），应对系统瞬时拒绝；
     *  - 恢复事件按服务逐条记录，pkg = 被恢复服务的包名，detail 含恢复通道与结果；
     *  - 单个服务恢复失败不影响其他服务，逐条处理提高整体成功率。
     */
    private fun attemptRestore(comps: List<String>, attempt: Int = 1) {
        // 注意：不在此处从 restoringServices 移除服务——恢复是异步执行的，
        // 若提前移除，onSecureChanged 可能在恢复期间再次触发并重复加入 pending，
        // 导致重复恢复和重复事件记录。改为恢复完成（成功或最终失败）后再移除。
        val enabled = AccessServiceRepo.enabledSet(this)
        val missing = comps.map { AccessServiceRepo.canonical(it) }.distinct()
            .filter { it !in enabled }
        if (missing.isEmpty()) {
            // 服务已被其他流程恢复，从 restoringServices 移除
            for (c in comps) restoringServices.remove(c)
            return
        }

        val selfComp = AccessServiceRepo.canonical(selfComponent(this).flattenToString())

        scope.launch {
            // 通道探测可能执行 su 探测等耗时操作，放 IO 线程避免主线程 ANR
            val channel = withContext(Dispatchers.IO) {
                Privilege.bestChannel(this@SelfGuardService)
            }
            if (channel == Privilege.Channel.NONE) {
                // 无授权通道：自身被关闭时引导用户手动开启；锁定应用静默跳过
                if (selfComp in missing) {
                    notifyGuide()
                    openAccessibilitySettings()
                }
                for (flat in missing) {
                    val pkg = flat.substringBefore('/')
                    EventLog.record(
                        this@SelfGuardService, EventLog.TYPE_WARN, pkg,
                        "restore blocked: no privilege"
                    )
                }
                // 无通道时无法恢复，从 restoringServices 移除
                for (c in comps) restoringServices.remove(c)
                return@launch
            }

            // 7.0.6：批量一次写入 + 复核。原先逐个服务"读-改-写"，后一次写入会用
            // 写前读到的旧列表覆盖前一次的结果，同时丢失多个服务时只有最后一个能真正恢复。
            val batch = withContext(Dispatchers.IO) {
                ServiceStateController.restoreBatch(this@SelfGuardService, missing)
            }
            val after = AccessServiceRepo.enabledSet(this@SelfGuardService)
            val successList = missing.filter { it in after }.toMutableList()
            val failList = missing.filter { it !in after }
                .map { it to batch.message }

            // 逐条记录恢复结果事件
            for (flat in successList) {
                val pkg = flat.substringBefore('/')
                EventLog.record(
                    this@SelfGuardService, EventLog.TYPE_RESTORED, pkg,
                    "restored via $channel"
                )
            }
            for ((flat, msg) in failList) {
                val pkg = flat.substringBefore('/')
                EventLog.record(
                    this@SelfGuardService, EventLog.TYPE_WARN, pkg,
                    "restore failed (attempt $attempt/3): $msg"
                )
            }

            // 恢复成功通知
            if (successList.isNotEmpty()) {
                // 每个成功拉起的无障碍服务都计入累计拉起次数
                repeat(successList.size) { Prefs.bumpTotalPull(this@SelfGuardService) }
                repeat(successList.size) { Prefs.bumpTodayRestored(this@SelfGuardService) }

                // V3.3：审计日志记录服务自动恢复
                for (flat in successList) {
                    val pkg = flat.substringBefore('/')
                    AuditLogger.log(
                        this@SelfGuardService,
                        AuditLogger.OP_SERVICE_RESTORE,
                        targetPackage = pkg,
                        purpose = "无障碍服务自动恢复（通道：$channel）",
                        success = true
                    )
                }

                notifyRestored(successList.size)
            }

            // 记录失败的恢复次数
            if (failList.isNotEmpty()) {
                repeat(failList.size) { Prefs.bumpTodayRestoreFailed(this@SelfGuardService) }
            }

            // 成功的服务从 restoringServices 移除
            for (c in successList) restoringServices.remove(c)

            // 失败重试：最多 3 次，指数退避（restoreBatch 内部已做过 3 轮复核，
            // 这里是跨周期再补一次，覆盖系统长时间回滚的情况）
            if (failList.isNotEmpty() && attempt < 3) {
                val retryDelay = when (attempt) {
                    1 -> 1500L
                    2 -> 3000L
                    else -> 5000L
                }
                val retryComps = failList.map { it.first }
                // 重试的服务保持在 restoringServices 中，防止重复触发
                Log.w(TAG, "retry restore (attempt ${attempt + 1}) after ${retryDelay}ms: $retryComps")
                handler.postDelayed({ attemptRestore(retryComps, attempt + 1) }, retryDelay)
            } else {
                // 最终失败的服务从 restoringServices 移除
                for ((flat, _) in failList) restoringServices.remove(flat)
                if (failList.isNotEmpty() && selfComp in failList.map { it.first }) {
                    // 自身服务最终恢复失败时引导用户
                    notifyGuide()
                }
            }
        }
    }

    // ---------- 通知 ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_self_guard),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }
    }

    private fun buildNotification(contentText: String? = null): Notification {
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, SelfGuardService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 通知第二行动态显示累计拉起次数（无障碍 + 应用保活合计）
        val pullText = "已拉起 ${Prefs.totalPullCount(this)} 次"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_keepalive)
            .setContentTitle(getString(R.string.self_guard_notif_title))
            .setContentText(contentText ?: pullText)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                // int 图标构造兼容 API 16+；Icon 三参构造需要 API 23+，低版本会崩溃
                @Suppress("DEPRECATION")
                Notification.Action.Builder(
                    0,
                    getString(R.string.watchdog_notif_stop),
                    stopPi
                ).build()
            )
            .build()
    }

    private fun notifyGuide() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openPi = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(R.drawable.ic_keepalive)
            .setContentTitle(getString(R.string.self_guard_guide_title))
            .setContentText(getString(R.string.self_guard_guide_text))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID + 1, n)
    }

    /** 拉起成功后更新前台通知文字为最新累计次数。 */
    private fun notifyRestored(count: Int) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 不传 contentText，让 buildNotification 用默认的"已拉起 X 次"
            nm.notify(NOTIF_ID, buildNotification())
        } catch (t: Throwable) {
            Log.w(TAG, "notifyRestored failed", t)
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "open accessibility settings failed", t)
        }
    }

    /**
     * 用户从最近任务中移除应用时，重启自监控服务，确保持续运行。
     * 部分厂商系统会在移除任务时杀死服务，此方法作为兜底重启。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "task removed, restarting self guard")
        val restartIntent = Intent(this, SelfGuardService::class.java)
            .setAction(ACTION_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restartIntent)
            } else {
                startService(restartIntent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "restart on task removed failed", t)
        }
    }

    override fun onDestroy() {
        if (observerRegistered) {
            try {
                contentResolver.unregisterContentObserver(secureObserver)
            } catch (t: Throwable) {
            }
            observerRegistered = false
        }
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (t: Throwable) {
            }
            screenReceiverRegistered = false
        }
        alive = false
        Prefs.setDozeActive(false)
        AdaptiveHeartbeatManager.unregister(this)
        handler.removeCallbacks(fallbackRunnable)
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
