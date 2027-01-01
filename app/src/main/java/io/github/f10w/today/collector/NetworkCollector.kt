package io.github.f10w.today.collector

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodayRepository

/**
 * Low-frequency per-app network traffic snapshot using Android's system NetworkStatsManager.
 * Uses only PACKAGE_USAGE_STATS (no INTERNET permission required).
 */
object NetworkCollector {

    @Suppress("DEPRECATION")
    fun syncToday(context: Context, repo: TodayRepository) {
        if (!PrivilegeManager.hasUsageAccess(context)) return
        val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
            ?: return

        val todayKey = DayKey.today()
        val startMs = DayKey.startOfDayMs(todayKey)
        val nowMs = System.currentTimeMillis()
        if (nowMs <= startMs) return

        val byUid = HashMap<Int, LongArray>() // [rx, tx]

        fun queryTransport(networkType: Int) {
            try {
                val stats = nsm.querySummary(networkType, null, startMs, nowMs)
                val bucket = NetworkStats.Bucket()
                stats.use {
                    while (it.hasNextBucket()) {
                        it.getNextBucket(bucket)
                        val uid = bucket.uid
                        if (uid < 10_000) continue
                        val arr = byUid.getOrPut(uid) { LongArray(2) }
                        arr[0] += bucket.rxBytes
                        arr[1] += bucket.txBytes
                    }
                }
            } catch (_: Throwable) {
                // Some OEM ROMs restrict mobile subscriber queries; gracefully keep Wi-Fi/available stats.
            }
        }

        queryTransport(ConnectivityManager.TYPE_WIFI)
        queryTransport(ConnectivityManager.TYPE_MOBILE)

        if (byUid.isEmpty()) return
        val pm = context.packageManager
        val byPkg = HashMap<String, Pair<Long, Long>>()
        for ((uid, arr) in byUid) {
            val pkgs = pm.getPackagesForUid(uid) ?: continue
            val primaryPkg = pkgs.firstOrNull() ?: continue
            val prev = byPkg[primaryPkg]
            byPkg[primaryPkg] = if (prev == null) {
                arr[0] to arr[1]
            } else {
                (prev.first + arr[0]) to (prev.second + arr[1])
            }
        }
        repo.updateNetworkSnapshot(todayKey, byPkg)
    }
}
