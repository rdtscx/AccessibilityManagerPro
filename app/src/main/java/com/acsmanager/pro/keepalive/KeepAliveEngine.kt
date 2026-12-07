package com.acsmanager.pro.keepalive

import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.acsmanager.pro.R
import com.acsmanager.pro.core.Privilege
import com.acsmanager.pro.selfguard.SelfAccessService
import com.acsmanager.pro.util.Prefs
import com.acsmanager.pro.watchdog.EventLog
import java.util.concurrent.ConcurrentHashMap

/**
 * 应用保活引擎（事件驱动 + 低频巡检，后台无感拉起）。
 *
 * 掉线判定（"检测到被保活的指定应用失去服务或者被杀后台"）分级：
 *  1. 当前前台 → 存活；
 *  2. 有"使用情况访问"：近 interval×2 窗口内最后一次活动是 RESUME 且未被 STOP → 存活；
 *  3. 无使用情况访问：
 *     - API ≤ 30：ActivityManager 进程列表兜底；
 *     - 全部版本：有 Root/Shizuku 通道时用 `pidof` 精准判定；
 *     - 仍无法判定：以无障碍窗口事件时间戳（近 60 秒有窗口事件 = 存活）为参考；
 *     - 都不可用：视为掉线并尝试拉起（配合"拉起后返回上一应用"保证无感）。
 *
 * 拉起策略（用户要求）：
 *  - 检测到掉线立即拉起（不再要求熄屏/闲置 3 分钟）；
 *  - 拉起后 100ms 按用户选择的"返回方案"处理（prev=切回上一应用 / stay=停留 / home=回桌面）；
 *  - 黑屏（熄屏）时是否也保活由 [Prefs.keepAliveBlackScreen] 控制（默认开）；
 *  - 低电量暂停与单应用冷却可配；
 *  - 保留 10 秒前台切换硬约束：用户最近 10 秒内切换过前台时不拉（避免刚切换的瞬间闪烁）。
 */
object KeepAliveEngine {

    private const val TAG = "AcsKeepAlive"

    private class Target(
        /** 所属包名（存活判定用）。 */
        val pkg: String,
        /** 单独保活的组件名（ComponentName.flattenToString()）；整包保活为 null。 */
        val component: String? = null
    ) {
        var lastForegroundMs = 0L
        var lastWindowMs = 0L
        var lastCheckMs = 0L
        var lastRelaunchMs = 0L
        var relaunchCount = 0
        /** 连续拉起次数（回到前台即清零），用于指数退避，避免反复闪屏/耗电。 */
        var consecutiveRelaunch = 0
    }

    /** targets 的 key：整包保活用包名；组件保活用 "pkg/cls"。 */
    private fun targetKey(pkg: String, component: String?): String =
        if (component == null) pkg else "$pkg/$component"

    private val targets = ConcurrentHashMap<String, Target>()
    private val handler = Handler(Looper.getMainLooper())

    /** 存活判定缓存（10 秒），避免列表滚动/巡检时反复查询 UsageStats（省电、防卡顿）。
     *  带 128 条上限，超过时清理过期条目，防止长期运行内存泄漏。 */
    private val aliveCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()
    private const val ALIVE_CACHE_MAX = 128

    /** 使用情况访问权限检测结果缓存（权限状态运行中几乎不变，缓存 60s，避免每轮巡检重复查询）。 */
    @Volatile
    private var usageAccessCached: Pair<Long, Boolean>? = null
    private const val USAGE_ACCESS_CACHE_MS = 60_000L

    /** pidof shell 判定结果独立缓存（20s），避免多目标巡检时反复 fork su/Shizuku 进程耗电。 */
    private val pidofCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()
    private const val PIDOF_CACHE_MS = 20_000L

    @Volatile
    private var service: SelfAccessService? = null

    @Volatile
    private var lastForegroundPkg: String? = null

    /**
     * 用户真正在用的应用（有启动入口、不是系统 UI / 输入法）。
     * 拉起目标应用后要切回的就是它——直接用 lastForegroundPkg 会因为systemui/输入法窗口
     * 覆盖而切不回去，这是"拉起后不会自动回退"的主因。
     */
    @Volatile
    private var lastUserPkg: String? = null

    private var lastForegroundChangeMs = 0L
    private var lastBatteryPct = -1

    /** 包名是否有启动入口（缓存，避免每个窗口事件都查 PackageManager）。 */
    private val launchableCache = ConcurrentHashMap<String, Boolean>()

    /** 正在执行"拉起 → 切回"，期间不再发起新的拉起，避免连锁闪屏。 */
    @Volatile
    private var busyRelaunch = false

    /**
     * 全局拉起冷却时间戳：上一次成功拉起任意保活应用的时间。
     * 优化（V3）：多个应用同时被杀时，避免连续拉起造成屏幕闪烁——
     * 全局冷却期内（默认 3 秒）只拉第一个，后续的等冷却结束再处理。
     */
    @Volatile
    private var lastGlobalRelaunchMs = 0L
    private const val GLOBAL_RELAUNCH_COOLDOWN_MS = 3_000L

    // ---------- 生命周期（由 SelfAccessService 驱动） ----------

    fun onAccessibilityConnected(svc: SelfAccessService) {
        service = svc
        reloadTargets(svc)
        handler.removeCallbacks(checkRunnable)
        if (targets.isNotEmpty()) {
            // 优化（V3）：服务重连后立即探测当前前台应用，恢复 lastForegroundPkg 状态。
            // 否则服务断开期间用户切换了前台，重连后我们不知道当前是谁，
            // 如果正好是保活目标在前台，会漏跟踪——下次它被切走时无法触发检测。
            handler.postDelayed({ detectCurrentForeground(svc) }, 1_000L)
            handler.postDelayed(checkRunnable, 5_000L)
            startScan(svc)
        }
    }

    /**
     * 服务重连后探测当前前台应用，恢复前台状态。
     * 优先用 UsageStatsManager（精准），无权限时降级为不处理（等下一个窗口事件自然纠正）。
     */
    private fun detectCurrentForeground(ctx: Context) {
        if (!hasUsageAccessCached(ctx)) return
        try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return
            val end = System.currentTimeMillis()
            val begin = end - 5_000L // 最近 5 秒的事件
            val events = usm.queryEvents(begin, end)
            val e = UsageEvents.Event()
            var latestPkg: String? = null
            var latestTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED && e.timeStamp > latestTs) {
                    latestTs = e.timeStamp
                    latestPkg = e.packageName
                }
            }
            if (latestPkg != null) {
                lastForegroundPkg = latestPkg
                if (isLaunchable(ctx, latestPkg)) lastUserPkg = latestPkg
                val now = SystemClock.elapsedRealtime()
                targets[latestPkg]?.let {
                    it.lastForegroundMs = now
                    it.lastWindowMs = now
                }
                Log.i(TAG, "detected current foreground after reconnect: $latestPkg")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "detect current foreground failed", t)
        }
    }

    fun onAccessibilityDisconnected() {
        service = null
        handler.removeCallbacks(checkRunnable)
        stopScan()
        busyRelaunch = false
        // 优化（V3）：服务断开时清理所有 pending 检查回调，避免重连后误触发
        for (r in pendingRunnables.values) handler.removeCallbacks(r)
        pendingRunnables.clear()
        pendingGonePkgs.clear()
    }

    /** 熄屏休眠：暂停保活巡检，降低耗电。 */
    fun pause() {
        handler.removeCallbacks(checkRunnable)
        stopScan()
        Log.d(TAG, "doze: keepalive paused")
    }

    /** 亮屏恢复：恢复保活巡检。 */
    fun resume() {
        val svc = service ?: return
        if (targets.isNotEmpty()) {
            handler.removeCallbacks(checkRunnable)
            handler.postDelayed(checkRunnable, 3_000L)
            startScan(svc)
        }
        Log.d(TAG, "doze: keepalive resumed")
    }

    // ---------- 自主巡检（不需要用户切应用也会检查） ----------

    /**
     * 定期检查被勾选的应用是否还在后台：不在就拉起一次并立刻切回用户正在用的软件。
     * 间隔取 [Prefs.keepAliveIntervalMs]（10~300 秒），只在有保活目标且无障碍服务在跑时工作。
     */
    /** 巡检在后台线程跑：判定可能 fork shell（pidof）或查询用量事件，放主线程会卡顿/ANR。 */
    private val scanExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "acs-keepalive-scan").apply { isDaemon = true }
    }

    private val scanRunnable = object : Runnable {
        override fun run() {
            val ctx = service
            if (ctx == null || targets.isEmpty()) return
            val interval = Prefs.keepAliveIntervalMs(ctx).coerceIn(10_000L, 300_000L)
            scanExecutor.execute {
                try {
                    runScan(ctx)
                } catch (t: Throwable) {
                    Log.w(TAG, "scan failed", t)
                }
            }
            handler.removeCallbacks(this)
            handler.postDelayed(this, interval)
        }
    }

    private fun startScan(ctx: Context) {
        handler.removeCallbacks(scanRunnable)
        if (targets.isEmpty()) return
        handler.postDelayed(scanRunnable, 3_000L)
    }

    private fun stopScan() {
        handler.removeCallbacks(scanRunnable)
    }

    /** 巡检一轮：只处理第一个掉线的目标，处理完立刻返回，避免连续拉起造成闪屏。 */
    private fun runScan(ctx: Context) {
        if (targets.isEmpty() || busyRelaunch) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = pm?.isInteractive ?: true
        // 熄屏且用户关掉了"黑屏保活" → 不处理
        if (!interactive && !Prefs.keepAliveBlackScreen(ctx)) return
        if (Prefs.keepAlivePauseLowBattery(ctx) && isLowBattery(ctx)) return
        // 用户只希望在熄屏时拉活（默认关闭）
        if (Prefs.keepAliveScreenOffOnly(ctx) && interactive) return
        // 没有任何判定通道时不要盲目拉起，否则会每轮都闪一次
        if (!canDetectAlive(ctx)) return

        for (t in targets.values) {
            if (busyRelaunch) return
            // 用户正在用这个应用，或它刚从后台被拉起，跳过
            if (t.pkg == lastForegroundPkg || t.pkg == lastUserPkg) continue
            val now = SystemClock.elapsedRealtime()
            if (now - t.lastRelaunchMs < scanBackoff(t)) continue
            if (processAlive(ctx, t.pkg)) {
                t.lastWindowMs = now
                continue
            }
            // 拉起要在主线程发起（Activity 启动 + 后续回调都排在主线程 handler）
            handler.post { relaunch(ctx, t) }
            return
        }
    }

    /** 事件触发（刚被切走）时的拉起退避：用用户配置的冷却时间，指数增长。 */
    private fun relaunchBackoff(ctx: Context, t: Target): Long =
        backoff(Prefs.keepAliveCooldownMs(ctx).coerceAtLeast(3_000L), t)

    /**
     * 巡检触发的拉起退避：基础 5 分钟。
     * 没有 Root/Shizuku 时无法精确判断"进程死没死"，只能靠"最近有没有活动"推断，
     * 若按秒级频率拉起存活的背景应用，会每隔一会儿闪一次屏——所以巡检给一个较长的基础间隔，
     * 既能持续把被系统清掉的应用拉回来，又不会打断用户。
     */
    private fun scanBackoff(t: Target): Long = backoff(300_000L, t)

    private fun backoff(base: Long, t: Target): Long {
        val shift = t.consecutiveRelaunch.coerceIn(0, 5)
        return minOf(base shl shift, 900_000L)
    }

    /** 是否具备可靠的"死没死"判定通道；都没有时巡检不拉起，避免误判反复闪屏。 */
    private fun canDetectAlive(ctx: Context): Boolean =
        Build.VERSION.SDK_INT <= 30 ||
            hasUsageAccessCached(ctx) ||
            Privilege.shellChannel(ctx) != Privilege.Channel.NONE

    /** 包名是否可启动（缓存）。系统 UI、输入法、悬浮窗没有启动入口 → 不算"用户应用"。 */
    private fun isLaunchable(ctx: Context, pkg: String): Boolean {
        launchableCache[pkg]?.let { return it }
        val v = try {
            ctx.packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (t: Throwable) {
            false
        }
        launchableCache[pkg] = v
        return v
    }

    /** 重新加载保活名单；名单变化后重启自主巡检。 */
    fun reloadTargets(ctx: Context) {
        val selectedPkgs = Prefs.keepAliveApps(ctx)
        val selectedComps = Prefs.keepAliveComponents(ctx)
        val wanted = HashSet<String>()
        for (pkg in selectedPkgs) {
            val key = targetKey(pkg, null)
            wanted.add(key)
            targets.getOrPut(key) { Target(pkg, null) }
        }
        for (flat in selectedComps) {
            val idx = flat.indexOf('/')
            if (idx <= 0 || idx >= flat.length - 1) continue
            val pkg = flat.substring(0, idx)
            val cls = flat.substring(idx + 1)
            val key = targetKey(pkg, cls)
            wanted.add(key)
            targets.getOrPut(key) { Target(pkg, cls) }
        }
        // 移除不再需要保活的目标
        targets.keys.removeAll { it !in wanted }
        // 优化（V3）：清理 pending 中已被移除的保活目标的检查回调
        val wantedPkgs = targets.values.map { it.pkg }.toSet()
        val gone = pendingGonePkgs.keys.filter { it !in wantedPkgs }
        for (pkg in gone) {
            pendingRunnables.remove(pkg)?.let { handler.removeCallbacks(it) }
            pendingGonePkgs.remove(pkg)
        }
        // 纯被动：不启动定时巡检，只等无障碍窗口事件
        handler.removeCallbacks(checkRunnable)
        // 7.0.6：名单变化后按新名单继续自主巡检
        startScan(ctx)

        // V3.3：同步通知无障碍服务刷新目标包名过滤列表（省电优化）
        (service as? SelfAccessService)?.reloadTargetPkgs()
    }

    /**
     * 纯被动方案：无障碍窗口事件驱动。
     *  - 目标 app 在前台 → 记录时间戳；
     *  - 目标 app 从前台被切走 → 延迟几秒后确认它没自己回来，没回来就拉起。
     * 不做定时巡检、不查 usage events、不查 pidof，零轮询开销。
     */
    /**
     * 被切走、待确认是否需要拉起的目标包名集合（纯被动：切走后延迟 8 秒再确认进程是否死了）。
     * 优化（V3）：从单变量改为 Map，支持多目标同时待确认——
     * 用户快速切换多个保活应用时，每个被切走的目标独立延迟检查，互不覆盖。
     */
    private val pendingGonePkgs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** 每个待确认包名对应的检查 Runnable（用于精确移除旧回调，避免多个包共用一个 Runnable 互相干扰）。 */
    private val pendingRunnables = java.util.concurrent.ConcurrentHashMap<String, Runnable>()

    fun onForeground(pkg: String, nowMs: Long) {
        val ctx = service ?: return
        val isTarget = targets.values.any { it.pkg == pkg }
        val launchable = isLaunchable(ctx, pkg)
        // 系统 UI、输入法、悬浮窗没有启动入口，不代表用户换了应用：直接忽略。
        // 旧逻辑会把它们当成"新前台"，既污染"上一个软件"的记录（导致拉起后切不回去），
        // 又每弹一次键盘就重置 10 秒切换约束，把保活窗口白白挡掉。
        if (!isTarget && !launchable) return

        val prev = lastForegroundPkg
        lastForegroundPkg = pkg
        if (launchable) lastUserPkg = pkg

        if (prev != null && prev != pkg) {
            lastForegroundChangeMs = nowMs
            // 上一个前台是保活目标 → 它被切走了，记录待确认
            val prevTarget = targets.values.firstOrNull { it.pkg == prev }
            if (prevTarget != null) {
                prevTarget.lastForegroundMs = nowMs
                scheduleGoneCheck(prev, nowMs)
            }
        }
        for (t in targets.values) {
            if (t.pkg != pkg) continue
            t.lastForegroundMs = nowMs
            t.lastWindowMs = nowMs
            // 回到前台说明它活得很好，退出退避状态
            t.consecutiveRelaunch = 0
        }
    }

    /**
     * 为某个被切走的保活目标调度延迟检查。
     * 优化（V3）：每个包名独立 Runnable，互不干扰；
     * 如果该包名之前已在 pending 中，先移除旧回调再重新计时（用户又切回来了）。
     */
    private fun scheduleGoneCheck(gonePkg: String, nowMs: Long) {
        // 先移除该包名上一次的检查回调，避免重复调度
        pendingRunnables.remove(gonePkg)?.let { handler.removeCallbacks(it) }
        pendingGonePkgs[gonePkg] = nowMs
        val r = Runnable {
            pendingGonePkgs.remove(gonePkg)
            pendingRunnables.remove(gonePkg)
            confirmGone(gonePkg)
        }
        pendingRunnables[gonePkg] = r
        handler.postDelayed(r, 8_000L)
    }

    /** 被动触发：确认被切走的目标进程是否死了，死了才拉起。 */
    private fun confirmGone(gonePkg: String, attempt: Int = 0) {
        val ctx = service ?: return
        // 存活判定可能 fork shell，放后台线程，避免卡住主线程
        scanExecutor.execute {
            try {
                confirmGoneBlocking(ctx, gonePkg, attempt)
            } catch (t: Throwable) {
                Log.w(TAG, "confirm gone failed", t)
            }
        }
    }

    private fun confirmGoneBlocking(ctx: Context, gonePkg: String, attempt: Int) {
        if (busyRelaunch) return
        val target = targets.values.firstOrNull { it.pkg == gonePkg } ?: return
        val now = SystemClock.elapsedRealtime()
        // 正在前台，不打扰
        if (target.pkg == lastForegroundPkg || target.pkg == lastUserPkg) return
        // 策略暂不允许（用户刚切走不到 10 秒、低电量、熄屏）→ 3 秒后重试，最多 4 次。
        // 旧逻辑在这里直接 return，用户切走后的这一轮检查就被永久丢弃，
        // 表现为"勾了保活却一直不拉起"。
        if (!policyAllows(ctx)) {
            if (attempt < 4) handler.postDelayed({ confirmGone(gonePkg, attempt + 1) }, 3_000L)
            return
        }
        // 冷却期内不拉
        if (now - target.lastRelaunchMs < relaunchBackoff(ctx, target)) return
        // 全局冷却：短时间内刚拉起过其他应用，跳过避免闪烁
        if (now - lastGlobalRelaunchMs < GLOBAL_RELAUNCH_COOLDOWN_MS) return
        // 这 8 秒内如果它又有窗口事件（自己弹回来），不拉
        if (now - target.lastWindowMs < 8_000L) return
        // 查一次进程是否还活着：活着就不拉，死了才拉
        if (processAlive(ctx, target.pkg)) return
        handler.post { relaunch(ctx, target) }
    }

    /** 轻量进程存活检查：root pidof 优先，否则 runningAppProcesses；查不到视为死了。
     *  5.2.1：API 31+ runningAppProcesses 只能看到本应用进程，补一条 UsageStats 判定——
     *  有使用情况访问且近一个周期内有 RESUME 事件则视为存活，避免把后台保活应用误判为已死而误拉起。 */
    private fun processAlive(ctx: Context, pkg: String): Boolean {
        // root / shizuku pidof
        // 7.0.6：只有 Root/Shizuku 才能跑 pidof；ADB 授权只给写设置权限，跑 shell 会白等
        if (Privilege.shellChannel(ctx) != Privilege.Channel.NONE) {
            val out = Privilege.execShell(ctx, "pidof", pkg) ?: ""
            if (out.isNotBlank() && !out.contains("error", ignoreCase = true)) return true
        }
        // runningAppProcesses（API ≤ 30 可看其他进程；31+ 只能看本应用，查不到就返回 false）
        if (android.os.Build.VERSION.SDK_INT <= 30) {
            return try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am?.runningAppProcesses?.any {
                    it.processName == pkg || it.processName.startsWith("$pkg:")
                } == true
            } catch (t: Throwable) { false }
        }
        // API 31+：有使用情况访问时，近 2 倍巡检窗口内有 RESUME 事件视为存活（精确、省电）
        if (hasUsageAccessCached(ctx)) {
            try {
                val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                    ?: return false
                val end = System.currentTimeMillis()
                val begin = end - aliveWindowMs(ctx)
                val events = usm.queryEvents(begin, end)
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    if (e.packageName == pkg && e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                        return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "processAlive usage query failed", t)
            }
        }
        return false
    }

    // 兼容旧接口：纯被动模式下不再用定时巡检，保留空实现避免其他调用点崩溃
    private val checkRunnable = object : Runnable {
        override fun run() { /* 纯被动：不循环 */ }
    }

    // ---------- 存活判定 ----------

    private fun isAlive(ctx: Context, pkg: String): Boolean {
        // 缓存 10 秒
        val cached = aliveCache[pkg]
        if (cached != null && SystemClock.elapsedRealtime() - cached.first < 10_000L) {
            return cached.second
        }
        // 缓存超上限时清理过期条目（防止内存泄漏）；若清理后仍超限，强制移除最旧的条目
        if (aliveCache.size > ALIVE_CACHE_MAX) {
            val now = SystemClock.elapsedRealtime()
            aliveCache.entries.removeAll { now - it.value.first >= 10_000L }
            if (aliveCache.size > ALIVE_CACHE_MAX) {
                // 所有条目都未过期（极端情况），按时间戳移除最旧的 1/4
                val toRemove = aliveCache.entries
                    .sortedBy { it.value.first }
                    .take(aliveCache.size / 4)
                    .map { it.key }
                for (k in toRemove) aliveCache.remove(k)
            }
        }
        val result = checkAlive(ctx, pkg)
        aliveCache[pkg] = SystemClock.elapsedRealtime() to result
        return result
    }

    private fun checkAlive(ctx: Context, pkg: String): Boolean {
        // 1. 当前前台
        if (pkg == lastForegroundPkg) return true

        // 2. 无障碍窗口事件快速判定：近 30 秒有窗口事件 = 存活（O(1)，无 IO，省电）
        val target = targets[pkg]
        if (target != null && SystemClock.elapsedRealtime() - target.lastWindowMs < 30_000L) {
            return true
        }

        // 3. 使用情况访问事件判定（主通道，精准）
        if (hasUsageAccessCached(ctx)) {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE)
                as? UsageStatsManager ?: return false
            val end = System.currentTimeMillis()
            val begin = end - 2 * Prefs.keepAliveIntervalMs(ctx).coerceAtLeast(30_000L)
            var lastResume = 0L
            var lastStop = 0L
            try {
                val events = usm.queryEvents(begin, end)
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    if (e.packageName != pkg) continue
                    when (e.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> lastResume = e.timeStamp
                        UsageEvents.Event.ACTIVITY_STOPPED,
                        UsageEvents.Event.ACTIVITY_PAUSED -> lastStop = e.timeStamp
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "usage query failed", t)
            }
            // 只确认"在前台"才放行；不因为有 STOP 事件就判死——后台有 service 的 app
            // 可能很久没有 RESUMED 事件，usage 判断会误杀。继续往下走让 pidof/进程列表兜底。
            if (lastResume > lastStop && lastResume > 0L) return true
        }

        // 4. 进程列表兜底（API ≤ 30；31+ 仅返回本应用进程，无意义但保留）
        if (android.os.Build.VERSION.SDK_INT <= 30) {
            val alive = try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val procs = am?.runningAppProcesses
                procs?.any { it.processName == pkg || it.processName.startsWith("$pkg:") } == true
            } catch (t: Throwable) {
                true
            }
            if (alive) return true
        }

        // 5. Root / Shizuku 通道精准判定（pidof，结果独立缓存 20s 降低进程 fork 频率）
        // 7.0.6：只有 Root/Shizuku 才能跑 pidof；ADB 授权只给写设置权限，跑 shell 会白等
        if (Privilege.shellChannel(ctx) != Privilege.Channel.NONE) {
            val nowMs = SystemClock.elapsedRealtime()
            val cachedPid = pidofCache[pkg]
            val pidAlive = if (cachedPid != null && nowMs - cachedPid.first < PIDOF_CACHE_MS) {
                cachedPid.second
            } else {
                val out = Privilege.execShell(ctx, "pidof", pkg) ?: ""
                val v = out.isNotBlank() && !out.contains("error", ignoreCase = true)
                pidofCache[pkg] = nowMs to v
                v
            }
            if (pidAlive) return true // 有 pid = 进程存活
        }

        // 6. 无障碍窗口事件参考：近 60 秒有窗口事件 = 存活
        if (target != null && SystemClock.elapsedRealtime() - target.lastWindowMs < 60_000L) {
            return true
        }

        // 7. 无法判定：宁可不拉也不误拉——视为存活（只有明确检测到无后台/无服务才拉起）
        return true
    }

    /**
     * 判定"最近还活着"的时间窗：至少 90 秒，且不小于 3 个巡检间隔。
     * 太短会把仍在后台存活的应用误判为已死、反复闪屏拉起，太长则掉线要等很久才处理。
     */
    private fun aliveWindowMs(ctx: Context): Long =
        (3 * Prefs.keepAliveIntervalMs(ctx)).coerceAtLeast(90_000L)

    /** 使用情况访问权限检测（结果缓存 60s，避免高频 queryEvents 带来的系统开销）。 */
    private fun hasUsageAccessCached(ctx: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        val c = usageAccessCached
        if (c != null && now - c.first < USAGE_ACCESS_CACHE_MS) return c.second
        val v = hasUsageAccess(ctx)
        usageAccessCached = now to v
        return v
    }

    private fun hasUsageAccess(ctx: Context): Boolean {
        return try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return false
            val end = System.currentTimeMillis()
            usm.queryEvents(end - 1000, end)
            true
        } catch (t: SecurityException) {
            false
        } catch (t: Throwable) {
            false
        }
    }

    // ---------- 无感策略（用户可配） ----------

    private fun policyAllows(ctx: Context): Boolean {
        // 低电量暂停
        if (Prefs.keepAlivePauseLowBattery(ctx) && isLowBattery(ctx)) return false
        // 黑屏时是否保活（默认开）：屏幕关闭且用户关闭了"黑屏保活" → 跳过
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive && !Prefs.keepAliveBlackScreen(ctx)) return false
        // 7.0.6：「仅屏幕关闭时拉活」原先只是一个存进偏好、没有任何代码读取的假开关，
        // 现在真正接入策略：亮屏时用户可能正在用手机，不主动把目标应用拽到前台。
        if (Prefs.keepAliveScreenOffOnly(ctx) && pm != null && pm.isInteractive) return false
        // 10 秒前台切换硬约束：用户刚切换过前台（可能在操作）→ 不拉，避免闪烁
        val now = SystemClock.elapsedRealtime()
        if (lastForegroundChangeMs > 0 && now - lastForegroundChangeMs < 10_000L) return false
        return true
    }

    private fun isLowBattery(ctx: Context): Boolean {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = try {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (t: Throwable) {
            -1
        }
        if (pct >= 0) lastBatteryPct = pct
        return lastBatteryPct in 0..Prefs.keepAliveBatteryThreshold(ctx)
    }

    // ---------- 拉起 + 返回上一应用 ----------

    /**
     * 统一用无障碍服务 Context 拉起（三授权渠道下都走无障碍能力，最稳）。
     * @return true 如果 startActivity 没抛异常
     */
    private fun startActivityViaAccessibility(
        ctx: Context,
        intent: Intent,
        resetTask: Boolean = true
    ): Boolean {
        return try {
            intent.addFlags(
                if (resetTask) {
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                } else {
                    Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
            val svc = service
            if (svc != null) svc.startActivity(intent) else ctx.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity failed", t)
            false
        }
    }

    private fun relaunch(ctx: Context, target: Target) {
        if (busyRelaunch) return
        // 记录"用户正在用的软件"（拉起前的前台），拉起后切回它用。
        // 优先 lastUserPkg：lastForegroundPkg 可能被系统 UI/输入法窗口污染。
        val prevForeground = (lastUserPkg ?: lastForegroundPkg)?.takeIf { it != target.pkg }
        busyRelaunch = true
        try {
            // 三授权渠道下全部用无障碍能力拉起（不再走 root/shizuku shell）
            val pkgIntent = AppsRepository.launchIntent(ctx, target.pkg)
            if (pkgIntent == null) {
                busyRelaunch = false
                EventLog.record(ctx, EventLog.TYPE_WARN, target.pkg, "relaunch: no launch intent")
                return
            }
            val ok = startActivityViaAccessibility(ctx, pkgIntent)
            if (!ok) {
                busyRelaunch = false
                EventLog.record(ctx, EventLog.TYPE_WARN, target.pkg, "relaunch: startActivity threw")
                return
            }
            target.lastRelaunchMs = SystemClock.elapsedRealtime()
            target.relaunchCount++
            target.consecutiveRelaunch++
            // 更新全局拉起时间戳（用于多应用同时被杀时的冷却控制）
            lastGlobalRelaunchMs = SystemClock.elapsedRealtime()
            Prefs.bumpRelaunch(ctx)
            Prefs.bumpTotalPull(ctx)
            refreshSelfGuardNotif(ctx)
            EventLog.record(
                ctx,
                EventLog.TYPE_RESTORED,
                target.pkg,
                ctx.getString(R.string.keepalive_log_relaunched, target.relaunchCount)
            )
            Log.i(TAG, "silently relaunched ${target.pkg}")

            // 实验选项：拉起时显示 Toast 提示（默认关闭）
            if (Prefs.relaunchToastEnabled(ctx)) {
                val label = AppsRepository.labelOf(ctx, target.pkg) ?: target.pkg
                val text = Prefs.relaunchToastText(ctx)?.takeIf { it.isNotBlank() }
                    ?: ctx.getString(R.string.keepalive_toast_default, label)
                try {
                    android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                }
            }

            // 启动判定：1s 后检查是否真的拉起到前台，没起来重试 1 次
            handler.postDelayed({
                verifyLaunch(ctx, target, prevForeground, retried = false)
            }, 1_000L)
        } catch (t: Throwable) {
            busyRelaunch = false
            Log.w(TAG, "relaunch ${target.pkg} failed", t)
            EventLog.record(ctx, EventLog.TYPE_WARN, target.pkg, "relaunch failed: ${t.message}")
        }
    }

    /**
     * 启动判定：检查 lastForegroundPkg 是否等于目标包。
     * 没起来 → 1s 后重试 1 次；再失败 → 计入监控二级页面（EventLog TYPE_WARN）。
     */
    private fun verifyLaunch(ctx: Context, target: Target, prevForeground: String?, retried: Boolean) {
        // 目标已到前台（lastForegroundPkg 或 lastUserPkg 命中都算成功）
        if (lastForegroundPkg == target.pkg || lastUserPkg == target.pkg) {
            // 启动成功 → 延迟用户配置时间后切回用户原来的应用
            handler.postDelayed({
                handleReturn(ctx, target.pkg, prevForeground)
            }, Prefs.keepAliveReturnDelayMs(ctx))
            return
        }
        if (!retried) {
            // 第一次没起来，重试 1 次
            Log.w(TAG, "launch verify failed for ${target.pkg}, retrying")
            handler.postDelayed({
                val intent = AppsRepository.launchIntent(ctx, target.pkg)
                if (intent == null) {
                    busyRelaunch = false
                    return@postDelayed
                }
                startActivityViaAccessibility(ctx, intent)
                handler.postDelayed({
                    verifyLaunch(ctx, target, prevForeground, retried = true)
                }, 1_000L)
            }, 1_000L)
        } else {
            // 重试后仍失败，计入监控二级页面
            busyRelaunch = false
            EventLog.record(ctx, EventLog.TYPE_WARN, target.pkg,
                "launch verify failed after retry (not brought to foreground)")
        }
    }

    /**
     * 切回上一个应用（唯一返回方案）。
     * 返回后 1s 判定是否切成功，没切成功重试 1 次，再失败计入监控。
     */
    private fun handleReturn(ctx: Context, relaunchedPkg: String, prevForeground: String?) {
        val mode = Prefs.keepAliveReturnMode(ctx)
        // stay：用户明确希望停留在被拉起的目标应用
        if (mode == "stay") {
            busyRelaunch = false
            return
        }
        // home：回到桌面
        if (mode == "home") {
            goHome(ctx)
            return
        }
        // 默认 prev：切回用户刚才正在用的应用
        val backTo = prevForeground
            ?: lastUserPkg
            ?: lastForegroundPkg
        if (backTo == null || backTo == relaunchedPkg) {
            // 实在不知道用户原来在哪 → 回桌面，至少不把人留在被拉起的目标应用里
            goHome(ctx)
            return
        }
        // prev 或本应用都直接切过去（用户原本在本应用里也算有效目标）
        doReturnTo(ctx, backTo, retried = false)
    }

    /** 用无障碍全局动作回桌面（不依赖任何额外权限）。 */
    private fun goHome(ctx: Context) {
        val ok = try {
            service?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) == true
        } catch (t: Throwable) {
            false
        }
        if (!ok) {
            try {
                startActivityViaAccessibility(
                    ctx,
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "go home failed", t)
            }
        }
        busyRelaunch = false
    }

    private fun doReturnTo(ctx: Context, prevPkg: String, retried: Boolean) {
        val intent = AppsRepository.launchIntent(ctx, prevPkg)
        if (intent == null) {
            // 取不到启动入口（被卸载/被禁用）→ 回桌面，避免停在目标应用
            if (!retried) {
                goHome(ctx)
            } else {
                busyRelaunch = false
            }
            return
        }
        // 关键：把该应用的任务带回前台；不清栈（resetTask=false），
        // 避免用户原本停在二级页面、切回来却回到首页。
        val ok = startActivityViaAccessibility(ctx, intent, resetTask = false)
        if (!ok && !retried) {
            // 启动失败，1s 后重试
            handler.postDelayed({ doReturnTo(ctx, prevPkg, retried = true) }, 1_000L)
            return
        }
        if (ok) {
            // 返回判定：1s 后检查是否真的切回了上一个应用
            handler.postDelayed({
                if (lastForegroundPkg == prevPkg || lastUserPkg == prevPkg) {
                    Log.i(TAG, "return verified: now on $prevPkg")
                    busyRelaunch = false
                } else if (!retried) {
                    Log.w(TAG, "return verify failed, retrying")
                    doReturnTo(ctx, prevPkg, retried = true)
                } else {
                    busyRelaunch = false
                    EventLog.record(ctx, EventLog.TYPE_WARN, prevPkg,
                        "return-to-prev failed after retry (not switched back)")
                }
            }, 1_000L)
        } else {
            busyRelaunch = false
        }
    }

    /**
     * 手动测试拉起（实验页 / 保活列表单点触发）。
     * 与正式保活的区别：拉起后等待用户配置的返回延迟，但**不切回上一个软件**，
     * 直接停在目标应用，方便用户验证拉起效果。
     */
    fun manualRelaunch(ctx: Context, pkg: String): Boolean {
        val intent = AppsRepository.launchIntent(ctx, pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            // 优先用无障碍服务 Context 拉起（与正式保活一致，后台启动更可靠）
            val svc = service
            if (svc != null) svc.startActivity(intent) else ctx.startActivity(intent)
            EventLog.record(ctx, EventLog.TYPE_SERVICE, pkg, "manual relaunch")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 前台软件包名（供 UI 展示"运行中/前台/已停止"）。 */
    fun lastForeground(): String? = lastForegroundPkg

    /**
     * 目标软件是否在运行（UI 状态点）。
     * 纯被动方案下只看窗口事件：近 60 秒有窗口事件 = 运行中，否则已停止。
     * 不查 usage/pidof（省电），也不沿用"无法判定视为存活"的保活判定逻辑。
     */
    fun isTargetAlive(ctx: Context, pkg: String): Boolean {
        if (pkg == lastForegroundPkg) return true
        val t = targets[pkg] ?: return false
        return SystemClock.elapsedRealtime() - t.lastWindowMs < 60_000L
    }

    fun protectedCount(): Int = targets.size

    /**
     * 应用保活拉起后，刷新自监控前台通知上的"已拉起 X 次"数字。
     * 直接复用 SelfGuardService 的通知 channel / ID，覆盖同一条通知，不另开通知。
     */
    private fun refreshSelfGuardNotif(ctx: Context) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                ?: return
            // 自监控未运行时 activeNotifications 里没有 ID=102 的通知，不重建
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val running = nm.activeNotifications.any { it.id == 102 }
                if (!running) return
            }
            val ch = "self_guard"
            val text = "已拉起 ${Prefs.totalPullCount(ctx)} 次"
            val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(ctx, ch)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(ctx)
            }
                .setSmallIcon(ctx.applicationInfo.icon)
                .setContentTitle(ctx.getString(com.acsmanager.pro.R.string.self_guard_notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(102, n)
        } catch (t: Throwable) {
            // 静默失败，不影响保活主流程
        }
    }
}
