package com.acsmanager.pro.ui.adapter

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.acsmanager.pro.R
import com.acsmanager.pro.core.AccessServiceItem
import com.acsmanager.pro.databinding.ItemAccessPermBinding
import com.acsmanager.pro.keepalive.AppsRepository
import com.acsmanager.pro.ui.UiMotion

/**
 * 应用无障碍权限列表适配器（7.0.5：一行一个小锁）。
 *
 * 绑定约定：
 *  - 小锁实心 + 绿色 = 已保护（服务被关闭后自动无感拉起）
 *  - 小锁空心 + 灰色 = 未保护，点一下即开启
 *  - 整行与小锁是同一个动作，点击范围更大，不提供其他开关或二级菜单
 */
class AccessPermAdapter(
    private val onLock: (AccessServiceItem) -> Unit
) : RecyclerView.Adapter<AccessPermAdapter.Holder>() {

    private var items: List<AccessServiceItem> = emptyList()
    private var lockedSet: Set<String> = emptySet()

    /** 刚切换过小锁的行，绑定时做一次弹入反馈。 */
    private var pulseFlat: String? = null

    fun submit(list: List<AccessServiceItem>, locked: Set<String>) {
        items = list
        lockedSet = locked
        notifyDataSetChanged()
    }

    /** 切换后刷新单行并播放小锁弹入动画。 */
    fun pulse(flatten: String) {
        val index = items.indexOfFirst { it.flatten == flatten }
        if (index < 0) return
        pulseFlat = flatten
        notifyItemChanged(index)
    }

    inner class Holder(val binding: ItemAccessPermBinding) : RecyclerView.ViewHolder(binding.root) {
        private var item: AccessServiceItem? = null

        init {
            binding.btnLock.setOnClickListener {
                item?.let(onLock)
            }
            binding.root.setOnClickListener {
                item?.let(onLock)
            }
        }

        fun bind(it: AccessServiceItem) {
            item = it
            val ctx = binding.root.context
            binding.ivIcon.setImageDrawable(AppsRepository.icon(ctx, it.packageName))
            binding.tvLabel.text = it.label

            val desc = it.description?.takeIf { d -> d.isNotBlank() }
            binding.tvDesc.text = desc ?: ctx.getString(R.string.accperm_no_desc)

            val tag = if (it.packageName == ctx.packageName) ctx.getString(R.string.accperm_self_tag)
            else if (isSystemApp(ctx, it.packageName)) ctx.getString(R.string.accperm_system_tag)
            else ctx.getString(R.string.accperm_user_tag)
            binding.tvPkg.text = ctx.getString(R.string.accperm_pkg_tag, it.packageName, tag)

            val locked = it.flatten in lockedSet
            val tint = ContextCompat.getColor(
                ctx,
                if (locked) R.color.status_ok else R.color.status_muted
            )
            binding.btnLock.setImageResource(if (locked) R.drawable.ic_lock else R.drawable.ic_lock_outline)
            binding.btnLock.imageTintList = ColorStateList.valueOf(tint)
            binding.btnLock.contentDescription = ctx.getString(
                if (locked) R.string.accperm_unlock else R.string.accperm_lock
            )

            binding.tvLockHint.setTextColor(tint)
            binding.tvLockHint.text = ctx.getString(
                if (locked) R.string.accperm_locked_hint else R.string.accperm_lock_hint
            )

            // 已保护的行用浅蓝描边点一下状态，未保护保持默认灰边
            binding.root.strokeColor = ContextCompat.getColor(
                ctx,
                if (locked) R.color.accent_border else R.color.line
            )

            if (pulseFlat == it.flatten) {
                pulseFlat = null
                UiMotion.popIn(binding.btnLock)
            }
        }

        private fun isSystemApp(ctx: android.content.Context, pkg: String): Boolean = try {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (t: Throwable) {
            false
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemAccessPermBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size
}