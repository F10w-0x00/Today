package io.github.f10w.today.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import io.github.f10w.today.R
import io.github.f10w.today.data.AppSession
import io.github.f10w.today.data.DailyAppStat
import io.github.f10w.today.databinding.ItemAppUsageBinding
import java.util.Locale

class AppUsageAdapter(context: Context) : RecyclerView.Adapter<AppUsageAdapter.VH>() {

    private data class AppMeta(val label: String, val icon: Drawable?)

    private val pm = context.packageManager
    private val defaultIcon = ContextCompat.getDrawable(context, R.drawable.ic_launcher_today)
    private val metaCache = LruCache<String, AppMeta>(64)

    private var allItems: List<DailyAppStat> = emptyList()
    private var sessionsByPkg: Map<String, List<AppSession>> = emptyMap()
    private var totalScreenMs: Long = 1L
    private var expandedPkg: String? = null
    private var showAll: Boolean = false

    fun submitData(
        items: List<DailyAppStat>,
        sessions: Map<String, List<AppSession>>,
        totalMs: Long,
        expandAll: Boolean = showAll
    ) {
        allItems = items
        sessionsByPkg = sessions
        totalScreenMs = maxOf(totalMs, items.maxOfOrNull { it.foregroundMs } ?: 1L, 1L)
        showAll = expandAll
        notifyDataSetChanged()
    }

    fun toggleShowAll(): Boolean {
        showAll = !showAll
        notifyDataSetChanged()
        return showAll
    }

    fun hasMoreThanCollapsed(): Boolean = allItems.size > COLLAPSED_LIMIT

    override fun getItemCount(): Int =
        if (showAll) allItems.size else minOf(allItems.size, COLLAPSED_LIMIT)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemAppUsageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = allItems[position]
        val meta = resolveMeta(item.packageName)
        val b = holder.binding

        b.ivIcon.setImageDrawable(meta.icon ?: defaultIcon)
        b.tvAppName.text = meta.label
        b.tvDuration.text = Formatters.formatDuration(item.foregroundMs)

        val share = ((item.foregroundMs * 100L) / totalScreenMs).toInt().coerceIn(0, 100)
        val subParts = ArrayList<String>(4)
        if (item.launchCount > 0) subParts.add("打开 ${item.launchCount} 次")
        if (share > 0) subParts.add("占 $share%")
        val traffic = item.rxBytes + item.txBytes
        if (traffic >= 1024L * 1024L) subParts.add("流量 ${Formatters.formatBytes(traffic)}")
        if (item.estPowerMah >= 5.0) subParts.add(String.format(Locale.US, "耗电约 %.0f mAh", item.estPowerMah))
        b.tvSubMeta.text = if (subParts.isNotEmpty()) subParts.joinToString(" · ") else "短暂使用"

        val maxAppMs = (allItems.firstOrNull()?.foregroundMs ?: 1L).coerceAtLeast(1L)
        b.progressBar.max = 1000
        b.progressBar.progress = ((item.foregroundMs * 1000L) / maxAppMs).toInt().coerceIn(8, 1000)

        val isExpanded = expandedPkg == item.packageName
        b.layoutDetails.visibility = if (isExpanded) View.VISIBLE else View.GONE
        if (isExpanded) {
            val detailLines = ArrayList<String>()
            val totalTraffic = item.rxBytes + item.txBytes
            if (totalTraffic > 0L) {
                detailLines.add("网络流量：下载 ${Formatters.formatBytes(item.rxBytes)} · 上传 ${Formatters.formatBytes(item.txBytes)}")
            }
            if (item.estPowerMah >= 0.5 || item.wakeupCount > 0) {
                val extra = ArrayList<String>()
                if (item.estPowerMah >= 0.5) {
                    extra.add(String.format(Locale.US, "预估耗电 %.1f mAh", item.estPowerMah))
                }
                if (item.wakeupCount > 0) {
                    extra.add("后台唤醒 ${item.wakeupCount} 次")
                }
                detailLines.add(extra.joinToString(" · "))
            }

            val sessions = sessionsByPkg[item.packageName].orEmpty()
            if (sessions.isNotEmpty()) {
                val timeline = sessions.takeLast(8).joinToString("、") { s ->
                    "${Formatters.formatTimeHm(s.startMs)}–${Formatters.formatTimeHm(s.endMs)}"
                }
                val prefix = if (sessions.size > 8) "最近使用（共 ${sessions.size} 次）：" else "使用时段："
                detailLines.add(prefix + timeline)
            }
            if (detailLines.isEmpty()) {
                detailLines.add("今日累计使用 ${Formatters.formatDuration(item.foregroundMs)}")
            }
            b.tvDetailText.text = detailLines.joinToString("\n")
        }

        b.root.setOnClickListener {
            val prev = expandedPkg
            expandedPkg = if (isExpanded) null else item.packageName
            notifyItemChanged(holder.bindingAdapterPosition)
            if (prev != null && prev != item.packageName) {
                val prevIdx = allItems.indexOfFirst { it.packageName == prev }
                if (prevIdx in 0 until itemCount) notifyItemChanged(prevIdx)
            }
        }
    }

    private fun resolveMeta(pkg: String): AppMeta {
        metaCache.get(pkg)?.let { return it }
        val meta = try {
            val ai = pm.getApplicationInfo(pkg, 0)
            AppMeta(
                label = pm.getApplicationLabel(ai)?.toString() ?: pkg,
                icon = pm.getApplicationIcon(ai)
            )
        } catch (_: Throwable) {
            AppMeta(label = pkg.substringAfterLast('.'), icon = null)
        }
        metaCache.put(pkg, meta)
        return meta
    }

    class VH(val binding: ItemAppUsageBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val COLLAPSED_LIMIT = 6
    }
}
