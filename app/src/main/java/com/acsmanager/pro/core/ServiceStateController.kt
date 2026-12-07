package com.acsmanager.pro.core

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log
import com.acsmanager.pro.watchdog.EventLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 无障碍服务启停控制器。
 *
 * 原理：维护 enabled_accessibility_services（冒号分隔的组件串）并同步 accessibility_enabled，
 * 通过当前最佳授权通道（ADB 授予的 WRITE_SECURE_SETTINGS / Root / Shizuku）写入。
 *
 * 7.0.6 重构（针对"点亮小锁后偶尔不拉起"）：
 *  - 恢复改为 **批量一次写入**：逐个服务做"读-改-写"时，后一次写入会覆盖前一次的结果，
 *    多个服务同时丢失时只有最后一个能真正恢复；
 *  - 写入后 **等待系统处理再复核**：Settings 写入是同步的，但无障碍服务由系统
 *    AccessibilityManagerService 异步消费，紧接着回读可能还是旧值（旧实现据此判失败），
 *    系统也可能在处理过程中把列表回滚成它自己的版本。现在按 350ms/800ms 复核，
 *    发现被回滚就再写一遍；
 *  - 组件名统一用 [AccessServiceRepo.canonical] 归一化，避免 `pkg/.Cls` 与
 *    `pkg/pkg.Cls` 两种写法互相判成"未启用"，并顺手去重。
 */
object ServiceStateController {

    private const val TAG = "AcsStateCtrl"
    private const val KEY_SERVICES = "enabled_accessibility_services"
    private const val KEY_ENABLED = "accessibility_enabled"

    /** 复核等待：第一次短、第二次长，给系统处理设置变更留时间。 */
    private val VERIFY_DELAYS_MS = longArrayOf(350L, 800L, 1500L)

    data class Result(val ok: Boolean, val channel: Privilege.Channel, val message: String)

    /** 启用或停用单个服务。 */
    suspend fun setEnabled(ctx: Context, component: ComponentName, enabled: Boolean, log: Boolean = true): Result =
        withContext(Dispatchers.IO) {
            val target = AccessServiceRepo.canonical(component.flattenToString())
            if (enabled) {
                val r = restoreBatch(ctx, listOf(target))
                if (r.ok && log) {
                    EventLog.record(ctx, EventLog.TYPE_ENABLE, component.packageName, target)
                }
                return@withContext r
            }

            val current = AccessServiceRepo.enabledStrings(ctx).toMutableList()
            val before = current.size
            current.removeAll { AccessServiceRepo.canonical(it) == target }
            if (current.size == before) {
                return@withContext Result(true, Privilege.bestChannel(ctx), "no_change")
            }
            val result = writeServices(ctx, current)
            if (result.ok && log) {
                EventLog.record(ctx, EventLog.TYPE_DISABLE, component.packageName, target)
            }
            result
        }

    /** 恢复丢失的多个服务（看门狗 / 安全网 / 自监控统一入口）。 */
    suspend fun restoreAll(ctx: Context, missingFlatten: List<String>): Result =
        restoreBatch(ctx, missingFlatten)

    /**
     * 恢复单个丢失的无障碍服务。
     * 内部走批量接口，保证与批量恢复共用同一套复核逻辑。
     */
    suspend fun restoreOne(ctx: Context, flatten: String): Result =
        restoreBatch(ctx, listOf(flatten))

    /**
     * 批量恢复：一次写入 + 复核 + 被回滚时重写。
     *
     * @return ok=true 表示所有目标最终都出现在 enabled_accessibility_services 中。
     */
    suspend fun restoreBatch(ctx: Context, targets: List<String>): Result =
        withContext(Dispatchers.IO) {
            val wanted = targets.map { AccessServiceRepo.canonical(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            if (wanted.isEmpty()) {
                return@withContext Result(true, Privilege.bestChannel(ctx), "no_target")
            }

            var channel = Privilege.bestChannel(ctx)
            if (channel == Privilege.Channel.NONE) {
                return@withContext Result(false, channel, "no_privilege")
            }

            var missing = wanted
            for (round in VERIFY_DELAYS_MS.indices) {
                // 写入前重读当前列表：期间系统/其他流程可能已改动，必须基于最新值追加
                val raw = AccessServiceRepo.enabledStrings(ctx)
                val present = raw.map { AccessServiceRepo.canonical(it) }.toHashSet()
                val toAdd = missing.filter { it !in present }
                if (toAdd.isEmpty()) {
                    return@withContext Result(true, channel, "already_enabled")
                }

                // 去重并统一成规范写法，随后一次写入
                val merged = LinkedHashSet<String>()
                for (r in raw) merged.add(AccessServiceRepo.canonical(r))
                merged.addAll(toAdd)

                val write = writeServices(ctx, merged.toList())
                channel = write.channel
                if (!write.ok) {
                    Log.w(TAG, "restore write failed (round $round): ${write.message}")
                    // 通道写失败立即重试意义不大（多半是没权限），但仍给下一轮机会
                    Thread.sleep(VERIFY_DELAYS_MS[round])
                    continue
                }
                writeAccessibilityEnabled(ctx, "1")

                // 等系统消费设置变更后再复核，避免刚写完的旧值/被回滚的误判
                Thread.sleep(VERIFY_DELAYS_MS[round])
                val after = AccessServiceRepo.enabledSet(ctx)
                missing = missing.filter { it !in after }
                if (missing.isEmpty()) {
                    return@withContext Result(true, channel, "ok")
                }
                Log.w(TAG, "restore verify failed (round $round), still missing: $missing")
            }

            Result(false, channel, "verify failed: $missing")
        }

    /** 一键停用全部无障碍服务。 */
    suspend fun disableAll(ctx: Context): Result = withContext(Dispatchers.IO) {
        val result = writeServices(ctx, emptyList())
        if (result.ok) {
            execSecureSetting(ctx, KEY_ENABLED, "0")
            EventLog.record(ctx, EventLog.TYPE_DISABLE, "system", "all services disabled")
        }
        result
    }

    private fun writeServices(ctx: Context, components: List<String>): Result {
        val value = components.joinToString(":")
        return when (val channel = Privilege.bestChannel(ctx)) {
            Privilege.Channel.APP_GRANTED -> {
                val ok = try {
                    Settings.Secure.putString(ctx.contentResolver, KEY_SERVICES, value)
                    // putString 返回 Boolean 只代表请求是否成功，真正是否被系统接受由后续复核判断
                    true
                } catch (t: Throwable) {
                    Log.e(TAG, "direct write failed", t)
                    false
                }
                Result(ok, channel, if (ok) "ok" else "write failed")
            }
            // Root / Shizuku 统一走 execShell（内部对参数做 shell 转义，杜绝特殊字符解析错误）
            Privilege.Channel.ROOT, Privilege.Channel.SHIZUKU -> {
                val out = Privilege.execShell(ctx, "settings", "put", "secure", KEY_SERVICES, value)
                Result(isExecOk(out), channel, out ?: "exec failed")
            }
            else -> Result(false, channel, "no_privilege")
        }
    }

    /** shell 命令成功判定：输出为空 = 成功；含错误标记 = 失败。 */
    private fun isExecOk(out: String?): Boolean {
        if (out == null) return false
        val t = out.trim()
        if (t.isEmpty()) return true
        if (t.contains("error", ignoreCase = true)) return false
        if (t.startsWith("Exception") || t.startsWith("SecurityException")) return false
        return true
    }

    /** 经当前通道写 accessibility_enabled 全局开关（APP_GRANTED 直写，Root/Shizuku 走 shell）。 */
    private fun writeAccessibilityEnabled(ctx: Context, value: String = "1") {
        execSecureSetting(ctx, KEY_ENABLED, value)
    }

    private fun execSecureSetting(ctx: Context, key: String, value: String) {
        try {
            when (Privilege.bestChannel(ctx)) {
                Privilege.Channel.APP_GRANTED ->
                    Settings.Secure.putString(ctx.contentResolver, key, value)
                Privilege.Channel.ROOT, Privilege.Channel.SHIZUKU ->
                    Privilege.execShell(ctx, "settings", "put", "secure", key, value)
                else -> Unit
            }
        } catch (t: Throwable) {
            Log.w(TAG, "write $key failed", t)
        }
    }
}