package io.github.f10w.today.ui

import android.content.Context
import android.content.pm.PackageManager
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

    private data class AppMeta(
        val label: String,
        val icon: Drawable?,
        val isUninstalled: Boolean
    )

    private val pm = context.packageManager
    private val uninstalledIcon = ContextCompat.getDrawable(context, R.drawable.ic_app_uninstalled)
    private val metaCache = LruCache<String, AppMeta>(96)

    private var allItems: List<DailyAppStat> = emptyList()
    private var sessionsByPkg: Map<String, List<AppSession>> = emptyMap()
    private var cachedLabels: Map<String, String> = emptyMap()
    private var totalScreenMs: Long = 1L
    private var expandedPkg: String? = null
    private var showAll: Boolean = false

    fun submitData(
        items: List<DailyAppStat>,
        sessions: Map<String, List<AppSession>>,
        totalMs: Long,
        labels: Map<String, String> = emptyMap(),
        expandAll: Boolean = showAll
    ) {
        allItems = items
        sessionsByPkg = sessions
        if (labels != cachedLabels) {
            cachedLabels = labels
            metaCache.evictAll()
        }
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

        if (meta.icon != null) {
            b.ivIcon.setImageDrawable(meta.icon)
            b.ivIcon.alpha = 1.0f
        } else {
            b.ivIcon.setImageDrawable(uninstalledIcon)
            b.ivIcon.alpha = 0.85f
        }
        b.tvAppName.text = meta.label
        b.tvAppName.alpha = if (meta.isUninstalled) 0.72f else 1.0f
        b.tvDuration.text = Formatters.formatDuration(item.foregroundMs)

        val share = ((item.foregroundMs * 100L) / totalScreenMs).toInt().coerceIn(0, 100)
        val subParts = ArrayList<String>(5)
        if (meta.isUninstalled) subParts.add("已卸载")
        if (item.launchCount > 0) subParts.add("${item.launchCount}次")
        if (share > 0) subParts.add("$share%")
        val traffic = item.rxBytes + item.txBytes
        if (traffic >= 1024L * 1024L) subParts.add(Formatters.formatBytes(traffic))
        if (item.estPowerMah >= 5.0) subParts.add(String.format(Locale.US, "%.0f mAh", item.estPowerMah))
        b.tvSubMeta.text = subParts.joinToString(" · ")
        b.tvSubMeta.visibility = if (subParts.isEmpty()) View.GONE else View.VISIBLE

        val maxAppMs = (allItems.firstOrNull()?.foregroundMs ?: 1L).coerceAtLeast(1L)
        b.progressBar.max = 1000
        b.progressBar.progress = ((item.foregroundMs * 1000L) / maxAppMs).toInt().coerceIn(8, 1000)

        val isExpanded = expandedPkg == item.packageName
        b.layoutDetails.visibility = if (isExpanded) View.VISIBLE else View.GONE
        if (isExpanded) {
            val detailLines = ArrayList<String>()
            if (meta.isUninstalled) {
                detailLines.add(item.packageName)
            }
            val totalTraffic = item.rxBytes + item.txBytes
            if (totalTraffic > 0L) {
                detailLines.add("↓ ${Formatters.formatBytes(item.rxBytes)}  ↑ ${Formatters.formatBytes(item.txBytes)}")
            }
            if (item.estPowerMah >= 0.5 || item.wakeupCount > 0) {
                val extra = ArrayList<String>()
                if (item.estPowerMah >= 0.5) {
                    extra.add(String.format(Locale.US, "%.1f mAh", item.estPowerMah))
                }
                if (item.wakeupCount > 0) {
                    extra.add("唤醒 ${item.wakeupCount}次")
                }
                detailLines.add(extra.joinToString(" · "))
            }

            val sessions = sessionsByPkg[item.packageName].orEmpty()
            if (sessions.isNotEmpty()) {
                val timeline = sessions.takeLast(8).joinToString("、") { s ->
                    "${Formatters.formatTimeHm(s.startMs)}–${Formatters.formatTimeHm(s.endMs)}"
                }
                detailLines.add(timeline)
            }
            if (detailLines.isEmpty()) {
                detailLines.add(Formatters.formatDuration(item.foregroundMs))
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
                label = pm.getApplicationLabel(ai)?.toString() ?: fallbackPackageLabel(pkg),
                icon = pm.getApplicationIcon(ai),
                isUninstalled = false
            )
        } catch (_: Throwable) {
            // Try MATCH_UNINSTALLED_PACKAGES for archived/kept-data apps before marking gone
            val archived = runCatching {
                @Suppress("DEPRECATION")
                val ai = pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                AppMeta(
                    label = pm.getApplicationLabel(ai)?.toString()
                        ?: cachedLabels[pkg]
                        ?: fallbackPackageLabel(pkg),
                    icon = if (ai.icon != 0) runCatching { pm.getApplicationIcon(ai) }.getOrNull() else null,
                    isUninstalled = true
                )
            }.getOrNull()

            archived ?: AppMeta(
                label = cachedLabels[pkg] ?: fallbackPackageLabel(pkg),
                icon = null,
                isUninstalled = true
            )
        }
        metaCache.put(pkg, meta)
        return meta
    }

    class VH(val binding: ItemAppUsageBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val COLLAPSED_LIMIT = 8
        private val GENERIC_SEGMENTS = setOf("app", "android", "mobile", "client", "main", "release", "free", "pro", "lite", "cn", "global")

        fun fallbackPackageLabel(pkg: String): String {
            val parts = pkg.split('.').filter { it.isNotBlank() }
            if (parts.isEmpty()) return pkg
            val last = parts.last()
            if (parts.size >= 2 && last.lowercase(Locale.US) in GENERIC_SEGMENTS) {
                return parts[parts.size - 2]
            }
            return last
        }
    }
}
