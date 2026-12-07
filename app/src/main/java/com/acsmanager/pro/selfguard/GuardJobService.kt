package com.acsmanager.pro.selfguard

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.acsmanager.pro.core.AccessServiceRepo
import com.acsmanager.pro.core.Privilege
import com.acsmanager.pro.core.ServiceStateController
import com.acsmanager.pro.util.Prefs
import com.acsmanager.pro.watchdog.EventLog
import kotlinx.coroutines.runBlocking

/**
 * 保护安全网（7.0.6 新增）。
 *
 * 为什么需要：小锁保护完全依赖常驻的 [SelfGuardService]。但前台服务在国产 ROM 上仍可能
 * 被清理（一键加速、后台限制、电池优化），一旦服务被杀且系统不允许后台重启，
 * ContentObserver 也就不存在了 —— 此时用户点过的小锁会"永久失效"，直到下次手动打开 App。
 *
 * 本任务由 JobScheduler 托管，**进程被杀死也会按周期重新拉起进程执行**，因此作为最后一道兜底：
 *  1. 有保护名单但自监控没在跑 → 重新拉起自监控前台服务；
 *  2. 扫一遍保护名单（锁定 / 看门狗 / 开机保活），发现被关闭的立刻写回。
 *
 * 周期 15 分钟（JobScheduler 允许的最小周期），带 setPersisted 可在重启后继续生效。
 */
class GuardJobService : JobService() {

    companion object {
        private const val TAG = "AcsGuardJob"
        private const val JOB_ID = 7311
        private const val PERIOD_MS = 15 * 60_000L

        /** 幂等排期：已排过则系统会忽略重复请求。 */
        fun ensureScheduled(ctx: Context) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, GuardJobService::class.java))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
            } catch (t: Throwable) {
                Log.w(TAG, "schedule guard job failed", t)
            }
        }

        fun cancel(ctx: Context) {
            try {
                (ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler)
                    ?.cancel(JOB_ID)
            } catch (t: Throwable) {
                Log.w(TAG, "cancel guard job failed", t)
            }
        }

        /** 保护名单（锁定 + 看门狗 + 开机保活），已归一化去重，不含本应用自身。 */
        fun protectedTargets(ctx: Context): List<String> {
            val self = AccessServiceRepo.canonical(SelfGuardService.selfComponent(ctx).flattenToString())
            return (Prefs.lockedAccessibilityServices(ctx) +
                Prefs.protectedServices(ctx) +
                Prefs.bootAccessibilityServices(ctx))
                .map { AccessServiceRepo.canonical(it) }
                .filter { it.isNotEmpty() && it != self }
                .distinct()
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        Thread {
            var needsReschedule = false
            try {
                runPass(ctx)
            } catch (t: Throwable) {
                Log.w(TAG, "guard pass failed", t)
                needsReschedule = true
            } finally {
                try {
                    jobFinished(params, needsReschedule)
                } catch (t: Throwable) {
                }
            }
        }.apply {
            isDaemon = true
            name = "acs-guard-job"
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    private fun runPass(ctx: Context) {
        // 0. 名单空且自监控关闭：撤掉周期任务，别为无事可做白唤醒
        if (protectedTargets(ctx).isEmpty() && !Prefs.isSelfGuardEnabled(ctx)) {
            Log.i(TAG, "nothing to protect, cancel guard job")
            cancel(ctx)
            return
        }

        // 1. 自监控没在跑就拉起来（有锁或自监控开关打开时才有意义）
        val hasTargets = protectedTargets(ctx).isNotEmpty()
        if ((hasTargets || Prefs.isSelfGuardEnabled(ctx)) && !SelfGuardService.isRunning(ctx)) {
            Log.i(TAG, "self guard not running, restart")
            Prefs.setSelfGuardEnabled(ctx, true)
            SelfGuardService.start(ctx)
        }

        // 2. 没有授权通道时写不进去，直接结束（无通道时自监控只能引导用户手动开启）
        if (Privilege.bestChannel(ctx) == Privilege.Channel.NONE) return

        val targets = protectedTargets(ctx)
        if (targets.isEmpty()) return

        val enabled = AccessServiceRepo.enabledSet(ctx)
        val missing = targets.filter { it !in enabled }
        if (missing.isEmpty()) return

        Log.i(TAG, "guard pass restoring: $missing")
        for (flat in missing) {
            EventLog.record(ctx, EventLog.TYPE_LOST, flat.substringBefore('/'), "guard job: off $flat", EventLog.LEVEL_WARN)
        }
        val r = runBlocking { ServiceStateController.restoreBatch(ctx, missing) }
        val after = AccessServiceRepo.enabledSet(ctx)
        for (flat in missing) {
            val ok = flat in after
            EventLog.record(
                ctx,
                if (ok) EventLog.TYPE_RESTORED else EventLog.TYPE_WARN,
                flat.substringBefore('/'),
                if (ok) "guard job restored" else "guard job failed: ${r.message}"
            )
            if (ok) Prefs.bumpTotalPull(ctx)
        }
    }
}