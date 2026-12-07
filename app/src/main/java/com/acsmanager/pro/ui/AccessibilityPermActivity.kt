package com.acsmanager.pro.ui

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.acsmanager.pro.R
import com.acsmanager.pro.core.AccessServiceItem
import com.acsmanager.pro.core.AccessServiceRepo
import com.acsmanager.pro.core.AccessibilitySettingsObserver
import com.acsmanager.pro.core.Privilege
import com.acsmanager.pro.core.ServiceStateController
import com.acsmanager.pro.databinding.ActivityAccessPermBinding
import com.acsmanager.pro.selfguard.GuardJobService
import com.acsmanager.pro.selfguard.SelfGuardService
import com.acsmanager.pro.ui.adapter.AccessPermAdapter
import com.acsmanager.pro.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用无障碍权限总控（7.0.5 简化版）。
 *
 * 交互只保留一个动作：点亮右侧小锁 = 开启保护，熄灭 = 取消保护。
 *  - 点亮：写入锁定名单 + 开机保活名单，并确保自监控服务在跑；
 *    该应用的无障碍服务被系统/用户关闭后由自监控自动无感拉起。
 *  - 熄灭：从两份名单移除，自监控不再恢复该服务（自监控本身仍保护本应用）。
 *
 * 说明：原先的启用开关与"锁定/开机/Toast/延迟/过滤/通知文字"勾选菜单已移除，
 * 相关全局能力保留默认值（延迟 1s、Toast 默认文案、显示全部服务）。
 */
class AccessibilityPermActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAccessPermBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var adapter: AccessPermAdapter

    /** 监听 Settings.Secure 变化：后台自监控拉起服务后自动刷新列表（修复"拉起生效但页面不刷新"bug）。 */
    private lateinit var settingsObserver: AccessibilitySettingsObserver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccessPermBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        settingsObserver = AccessibilitySettingsObserver(this) {
            // 系统设置变化（例如自监控把服务拉起）时重新读取真实状态
            refresh()
        }

        adapter = AccessPermAdapter(onLock = { item -> toggleLock(item) })
        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
        binding.tvCount.text = ""
        refresh()
    }

    override fun onStart() {
        super.onStart()
        settingsObserver.register()
    }

    override fun onStop() {
        super.onStop()
        settingsObserver.unregister()
    }

    override fun onResume() {
        super.onResume()
        // 回到页面时重新读取系统真实状态，避免 UI 与实际不一致
        refresh()
    }

    /** 通道探测可能 fork su，必须放 IO；列表与锁定名单一起在后台读。 */
    private fun refresh() {
        val ctx = applicationContext
        scope.launch {
            val data = withContext(Dispatchers.IO) {
                val ch = Privilege.bestChannel(ctx)
                val list = loadServices(ctx)
                val lk = Prefs.lockedAccessibilityServices(ctx)
                    .map { AccessServiceRepo.canonical(it) }.toSet()
                Triple(ch, list, lk)
            }
            val ch = data.first
            binding.tvBanner.text = when (ch) {
                Privilege.Channel.NONE -> getString(R.string.accperm_banner_none)
                Privilege.Channel.APP_GRANTED -> getString(R.string.accperm_banner_app, getString(ch.labelRes))
                else -> getString(R.string.accperm_banner_shell, getString(ch.labelRes))
            }
            adapter.submit(data.second, data.third)
            binding.tvCount.text = getString(R.string.accperm_count, data.second.size)
        }
    }

    private fun loadServices(ctx: Context): List<AccessServiceItem> {
        val all = AccessServiceRepo.loadServices(ctx)
        val userOnly = Prefs.accessPermUserOnly(ctx)
        // "只显示用户应用"过滤（本应用始终保留）
        val list = all.filter { item ->
            !userOnly || item.packageName == ctx.packageName || !isSystemApp(ctx, item.packageName)
        }
        return list.sortedWith(
            compareByDescending<AccessServiceItem> { it.packageName == ctx.packageName }
                .thenByDescending { it.enabled }
                .thenBy { it.packageName }
                .thenBy { it.component.className }
        )
    }

    private fun isSystemApp(ctx: Context, pkg: String): Boolean = try {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    } catch (t: Throwable) {
        false
    }

    /**
     * 小锁开关：点亮 = 保护，熄灭 = 取消保护。
     * 保护 = 锁定名单（被关闭自动拉起）+ 开机保活名单（重启后恢复）。
     * 点亮时必须保证自监控服务在跑，否则"消失后自动拉起"不会发生。
     */
    private fun toggleLock(item: AccessServiceItem) {
        // 统一用规范写法，避免同一服务因 `pkg/.Cls` 与 `pkg/pkg.Cls` 两种写法在名单里重复
        val flat = AccessServiceRepo.canonical(item.flatten)
        val cur = Prefs.lockedAccessibilityServices(this)
            .map { AccessServiceRepo.canonical(it) }.toMutableSet()
        val boot = Prefs.bootAccessibilityServices(this)
            .map { AccessServiceRepo.canonical(it) }.toMutableSet()
        val locked = flat !in cur

        if (locked) {
            cur.add(flat)
            boot.add(flat)
        } else {
            cur.remove(flat)
            boot.remove(flat)
        }
        Prefs.setLockedAccessibilityServices(this, cur)
        Prefs.setBootAccessibilityServices(this, boot)
        // 熄灭小锁 = 彻底取消保护：连"保护名单"里的同名项一并移除，
        // 否则用户在设置页加过保护后，熄灭小锁仍会被拉起。
        if (!locked) {
            val keep = Prefs.protectedServices(this)
                .filter { AccessServiceRepo.canonical(it) != flat }.toSet()
            Prefs.setProtectedServices(this, keep)
        }

        if (locked) {
            // 用户明确要求保护：清除"手动关闭过自监控"标记，并拉起自监控服务
            Prefs.setAutoSelfGuardDisabledByUser(this, false)
            if (!Prefs.isSelfGuardEnabled(this)) Prefs.setSelfGuardEnabled(this, true)
            SelfGuardService.start(this)
            // 7.0.6：同时排上安全网——自监控万一被系统清掉，15 分钟内仍会被拉起并补写名单
            GuardJobService.ensureScheduled(this)
        } else if (GuardJobService.protectedTargets(this).isEmpty()) {
            // 保护名单已空：撤掉周期任务，回到零常驻的开销
            GuardJobService.cancel(this)
        }

        Toast.makeText(
            this,
            getString(
                if (locked) R.string.accperm_locked else R.string.accperm_unlocked,
                item.label
            ),
            Toast.LENGTH_SHORT
        ).show()

        adapter.pulse(flat)

        // 点亮时如果服务当前是关闭状态，立刻尝试拉起一次，不必等巡检周期
        if (locked && !item.enabled) {
            scope.launch {
                val r = ServiceStateController.restoreOne(this@AccessibilityPermActivity, flat)
                if (!r.ok) {
                    Toast.makeText(
                        this@AccessibilityPermActivity,
                        R.string.accperm_restore_fail,
                        Toast.LENGTH_LONG
                    ).show()
                }
                refresh()
            }
        } else {
            refresh()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
