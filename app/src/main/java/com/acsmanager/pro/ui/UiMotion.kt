package com.acsmanager.pro.ui

import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import androidx.core.view.animation.PathInterpolatorCompat

/**
 * 7.0.4 动效层：从 tariff 站（中国移动资费监控）抽取的动效语言，统一在这里实现，
 * 页面只调用语义方法，不各写一套时长与曲线。
 *
 * 对应关系：
 *  - 页面进场 fade + 上移 14dp（tariff `.view.on` → vin，cubic-bezier(.22,1,.36,1)）
 *  - 列表项错峰浮现（tariff 卡片 cin / 条目 oin，配 stagger 延迟）
 *  - 数字滚动 1100ms 三次缓出（tariff countUp）
 *  - 按压回弹（tariff 卡片 :active 缩放 + 弹性回位）
 *  - 底部 Tab 选中图标弹入（tariff 指示条 spring cubic-bezier(.34,1.4,.4,1)）
 *
 * 所有动效都尊重系统"移除动画"设置：关闭动画时直接落到终态。
 */
object UiMotion {

    const val ENTER_MS = 340L
    const val STAGGER_MS = 55L
    const val COUNT_MS = 900L

    /** 主进场曲线：cubic-bezier(.22,1,.36,1) */
    private val easeOut = PathInterpolatorCompat.create(0.22f, 1f, 0.36f, 1f)

    /** 回弹曲线：cubic-bezier(.34,1.4,.4,1) */
    private val spring = PathInterpolatorCompat.create(0.34f, 1.4f, 0.4f, 1f)

    private fun animationsEnabled(v: View): Boolean {
        val systemOn = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }
        return systemOn && v.isShown
    }

    private fun dp(v: View, value: Float): Float = value * v.resources.displayMetrics.density

    /**
     * 容器内子视图错峰浮现。
     * @param step 每个子视图之间的延迟（ms）
     * @param maxItems 参与动画的最大子视图数量，超出的直接显示，避免长页面整体变慢
     */
    fun staggerIn(container: ViewGroup?, step: Long = STAGGER_MS, maxItems: Int = 12) {
        container ?: return
        if (!animationsEnabled(container)) return
        for (i in 0 until minOf(container.childCount, maxItems)) {
            val child = container.getChildAt(i) ?: continue
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = dp(child, 12f)
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(i * step)
                .setDuration(ENTER_MS)
                .setInterpolator(easeOut)
                .start()
        }
    }

    /** 单个视图进场：淡入 + 上移。 */
    fun enter(view: View?, delay: Long = 0L) {
        view ?: return
        if (!animationsEnabled(view)) {
            view.alpha = 1f
            return
        }
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = dp(view, 14f)
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(delay)
            .setDuration(ENTER_MS)
            .setInterpolator(easeOut)
            .start()
    }

    /** 按压回弹：按下轻微收缩，抬起弹性回位（不拦截点击）。 */
    fun pressFeedback(vararg views: View?) {
        views.forEach { v ->
            v ?: return@forEach
            v.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        view.animate().scaleX(0.985f).scaleY(0.985f)
                            .setDuration(90L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.animate().scaleX(1f).scaleY(1f)
                            .setDuration(200L).setInterpolator(spring).start()
                }
                false
            }
        }
    }

    /**
     * 数字滚动：从当前显示值滚到目标值（tariff 的 countUp，三次缓出）。
     * 用 tag 记录上一次目标值，重复刷新时从上一次的值继续，避免每次都从 0 跳。
     */
    fun countUp(tv: TextView?, target: Int, duration: Long = COUNT_MS) {
        tv ?: return
        val from = (tv.tag as? Int) ?: 0
        tv.tag = target
        if (from == target) {
            tv.text = target.toString()
            return
        }
        if (!animationsEnabled(tv)) {
            tv.text = target.toString()
            return
        }
        val animator = ValueAnimator.ofInt(from, target)
        animator.duration = duration
        animator.interpolator = DecelerateInterpolator(1.8f)
        animator.addUpdateListener { tv.text = it.animatedValue.toString() }
        animator.start()
    }

    /** Tab 选中图标弹入。 */
    fun popIn(view: View?) {
        view ?: return
        if (!animationsEnabled(view)) return
        view.scaleX = 0.86f
        view.scaleY = 0.86f
        view.animate().scaleX(1f).scaleY(1f)
            .setDuration(260L)
            .setInterpolator(OvershootInterpolator(2.4f))
            .start()
    }
}