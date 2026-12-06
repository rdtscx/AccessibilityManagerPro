package com.acsmanager.pro.ui

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import com.acsmanager.pro.R
import com.acsmanager.pro.core.AccessServiceRepo
import com.acsmanager.pro.core.Privilege
import com.acsmanager.pro.core.ServiceStateController
import com.acsmanager.pro.databinding.ActivityMainBinding
import com.acsmanager.pro.selfguard.SelfAccessService
import com.acsmanager.pro.selfguard.SelfGuardService
import com.acsmanager.pro.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    /** Android 13+ 通知权限申请器：没有该权限时前台服务通知不显示，用户会误以为保活失效。 */
    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i("MainActivity", "POST_NOTIFICATIONS granted=$granted")
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        applyStatusBar()

        if (savedInstanceState == null) {
            showFragment(HomeFragment(), addToBack = false)
        } else {
            // 7.0.4 修复：重建（旋转/深色切换）后 Fragment 会被恢复，但底部导航会回到默认首页，
            // 导致"页面是实验页、Tab 高亮却在首页"。这里按当前 Fragment 反向对齐选中态。
            syncNavSelection()
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            // 7.0.4：选中的 Tab 图标弹入（tariff 指示条 spring 曲线）
            UiMotion.popIn(binding.bottomNav.findViewById(item.itemId))
            val fragment: Fragment = when (item.itemId) {
                R.id.nav_home -> HomeFragment()
                R.id.nav_keepalive -> KeepAliveFragment()
                R.id.nav_notif -> NotifFragment()
                R.id.nav_dev -> DevFragment()
                R.id.nav_exp -> ExpFragment()
                else -> return@setOnItemSelectedListener false
            }
            showFragment(fragment, addToBack = false)
            true
        }

        requestNotificationPermissionIfNeeded()
        selfProtectOnStartup()
        applyHideFromRecents()

        // 首次启动：自动弹出授权引导页（用户可按返回键跳过）
        if (!Prefs.firstGuideDone(this)) {
            startActivity(Intent(this, GuideActivity::class.java))
        }

        // 使用 OnBackPressedDispatcher 替代已废弃的 onBackPressed（API 33+）
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (supportFragmentManager.backStackEntryCount > 0) {
                    supportFragmentManager.popBackStack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    /**
     * Android 13（API 33）起 POST_NOTIFICATIONS 变为运行时权限。
     * 拒绝后前台服务仍在运行，但常驻通知不可见，且 isRunning() 依赖的
     * activeNotifications 判定会失败；本方法在启动时补申请，避免功能"看起来失效"。
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        try {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (t: Throwable) {
            Log.w("MainActivity", "request POST_NOTIFICATIONS failed", t)
        }
    }

    /**
     * 启动自保活：应用自身启动时，若拥有 Root / Shizuku / ADB（WRITE_SECURE_SETTINGS）能力，
     * 检测本应用无障碍是否被关闭；被关闭则经授权通道无感写回拉起（不弹窗、不跳转）。
     */
    private fun selfProtectOnStartup() {
        scope.launch {
            val ctx = applicationContext
            withContext(Dispatchers.IO) {
                val channel = Privilege.bestChannel(ctx)
                if (channel == Privilege.Channel.NONE) return@withContext
                val comp = ComponentName(ctx, SelfAccessService::class.java)
                if (comp.flattenToString() in AccessServiceRepo.enabledStrings(ctx)) return@withContext
                ServiceStateController.setEnabled(ctx, comp, true, log = false)
            }
        }
    }

    /**
     * 应用"从最近应用列表隐藏"设置。
     * 通过 ActivityManager.AppTask.setExcludeFromRecents 动态控制当前任务是否出现在最近任务列表中。
     * 开启后用户无法从最近任务划走本应用，避免后台服务被杀。
     */
    fun applyHideFromRecents() {
        try {
            val hide = Prefs.hideFromRecents(this)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            for (task in am.appTasks) {
                task.setExcludeFromRecents(hide)
            }
            Log.i("MainActivity", "applyHideFromRecents: $hide")
        } catch (t: Throwable) {
            Log.w("MainActivity", "applyHideFromRecents failed", t)
        }
    }

    /**
     * 从首页快捷入口打开子页面（服务管理 / 事件监控 / 通用设置），可返回首页。
     * 注意：不得重置 bottomNav.selectedItemId——若当前恰为 nav_home，设置相同值会触发
     * 选中监听并把刚打开的 fragment 立即替换回首页（用户感知为"点不进去/闪退"）。
     */
    fun openFragment(fragment: Fragment) {
        showFragment(fragment, addToBack = true)
    }

    private fun showFragment(fragment: Fragment, addToBack: Boolean) {
        val t = supportFragmentManager.beginTransaction()
            // 7.0.4：页面切换统一淡入上移（tariff 进场动效）
            .setCustomAnimations(R.anim.frag_enter, R.anim.frag_exit)
            .replace(R.id.container, fragment)
        if (addToBack) t.addToBackStack(null)
        t.commit()
    }

    /** 重建后按当前 Fragment 反向对齐底部导航选中态（不触发切换）。 */
    private fun syncNavSelection() {
        val current = supportFragmentManager.findFragmentById(R.id.container) ?: return
        val itemId = when (current) {
            is KeepAliveFragment -> R.id.nav_keepalive
            is NotifFragment -> R.id.nav_notif
            is DevFragment -> R.id.nav_dev
            is ExpFragment -> R.id.nav_exp
            is HomeFragment -> R.id.nav_home
            else -> return
        }
        // 直接改 menu 的 checked 状态，避免走监听器再次 replace Fragment
        binding.bottomNav.menu.findItem(itemId).isChecked = true
    }

    /**
     * 状态栏颜色跟随主题：浅色主题用浅色背景+深色图标，深色主题用深色背景+浅色图标。
     * 避免状态栏与主界面颜色突兀。
     */
    private fun applyStatusBar() {
        // 7.0.4：只跟随系统明暗，应用内已移除"外观主题"设置
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        // Context.getColor 需 API 23，minSdk 21 必须走 ContextCompat，否则 5.x 直接崩
        window.statusBarColor = ContextCompat.getColor(
            this,
            if (isDark) R.color.status_bar_dark else R.color.status_bar_light
        )
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isDark
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyStatusBar()
    }

    override fun onResume() {
        super.onResume()
        applyStatusBar()
        // 7.0.1：应用在前台时补启动此前被系统拒绝的后台启动请求（开机广播/冷启动场景）
        try {
            SelfGuardService.startIfPending(this)
        } catch (t: Throwable) {
            Log.w("MainActivity", "startIfPending failed", t)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
