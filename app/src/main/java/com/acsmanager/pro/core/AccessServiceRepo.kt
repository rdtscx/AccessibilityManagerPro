package com.acsmanager.pro.core

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * 设备上安装/启用的无障碍服务数据模型。
 */
data class AccessServiceItem(
    val component: ComponentName,
    val packageName: String,
    val label: String,
    val summary: String?,
    val description: String?,
    val enabled: Boolean,
    val capabilities: Int,
    val feedbackType: Int,
    val eventTypes: Int,
    val flags: Int,
    val settingsActivity: String?
) {
    val flatten: String get() = component.flattenToString()
}

/**
 * 读取设备真实的无障碍服务列表（已安装 + 已启用）。
 */
object AccessServiceRepo {

    fun loadServices(context: Context): List<AccessServiceItem> {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val installed = am.getInstalledAccessibilityServiceList().orEmpty()
        val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
        val enabledComponents = enabled.mapNotNull { info ->
            val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
            ComponentName(si.packageName, si.name)
        }.toSet()

        return installed.mapNotNull { info ->
            val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
            val cn = ComponentName(si.packageName, si.name)
            AccessServiceItem(
                component = cn,
                packageName = si.packageName,
                label = info.resolveInfo.loadLabel(context.packageManager).toString(),
                summary = if (android.os.Build.VERSION.SDK_INT >= 26) {
                    try {
                        info.loadSummary(context.packageManager)?.toString()
                    } catch (t: Throwable) {
                        null
                    }
                } else {
                    null
                },
                // API 30+ description 字段已废弃，改用 loadDescription() 加载
                description = try {
                    info.loadDescription(context.packageManager)?.toString()
                } catch (t: Throwable) {
                    null
                },
                enabled = cn in enabledComponents,
                capabilities = info.capabilities,
                feedbackType = info.feedbackType,
                eventTypes = info.eventTypes,
                flags = info.flags,
                settingsActivity = info.settingsActivityName
            )
        }.sortedWith(compareByDescending<AccessServiceItem> { it.enabled }.thenBy { it.label.lowercase() })
    }

    /** 当前 enabled_accessibility_services 中的组件串列表（原始写法，可能是短类名）。 */
    fun enabledStrings(context: Context): List<String> {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return emptyList()
        return raw.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * 组件串归一化（7.0.6）。
     *
     * 为什么要做：不同 ROM / 不同系统版本写入 enabled_accessibility_services 的写法并不统一。
     * 例如 MIUI、部分 ColorOS 会写成 `com.foo/.MyService`（类名以点开头），
     * 而 ComponentName.flattenToString() 永远产出 `com.foo/com.foo.MyService`。
     * 直接字符串比较会把"其实已经开启"的服务判成"已关闭"，于是：
     *  - 反复误判丢失 → 反复写入 → 列表里出现长短两份重复项；
     *  - 写入后立即回读又因写法不同而"验证失败" → 判为恢复失败、重试、最终放弃。
     * 这正好对应"有时候点了小锁却拉不起来"的现象，所以所有比较统一走本方法。
     */
    fun canonical(flat: String): String {
        val slash = flat.indexOf('/')
        if (slash <= 0 || slash == flat.length - 1) return flat.trim()
        val pkg = flat.substring(0, slash).trim()
        var cls = flat.substring(slash + 1).trim()
        cls = when {
            cls.startsWith(".") -> pkg + cls
            !cls.contains('.') -> "$pkg.$cls"
            else -> cls
        }
        return "$pkg/$cls"
    }

    /** 已启用集合（归一化后），用于包含判断。 */
    fun enabledSet(context: Context): Set<String> =
        enabledStrings(context).map { canonical(it) }.toSet()

    /** 某个组件是否已启用（写法差异不影响判断）。 */
    fun isEnabled(context: Context, flatten: String): Boolean =
        canonical(flatten) in enabledSet(context)

    fun isAccessibilityEnabled(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
}