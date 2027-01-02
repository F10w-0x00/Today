package io.github.f10w.today.collector

import android.content.Context
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodayRepository
import io.github.f10w.today.notification.TodoStatusBarNotifier
import io.github.f10w.today.widget.TodayWidgetProvider

/**
 * Coordinates incremental zero-resident sync across all 3 privilege tiers.
 */
object SyncCoordinator {

    private const val KEY_LAST_BATTERYSTATS_MS = "last_batterystats_ms"
    private const val BATTERYSTATS_MIN_GAP_MS = 10L * 60L * 1000L

    suspend fun syncAll(
        context: Context,
        repo: TodayRepository,
        forceDeepTelemetry: Boolean = false
    ) {
        // 1. Standard Tier 1: Incremental app usage + low-frequency traffic + current battery point
        UsageCollector.sync(context, repo)
        NetworkCollector.syncToday(context, repo)
        BatteryCollector.recordInstantSnapshot(context, repo)

        // 2. Privilege check (only probe su if Root was seen or explicitly forced)
        val priv = PrivilegeManager.inspect(context, probeRoot = true)

        // 3. Tier 3: Ingest ultra-low-memory Rust `todayd` binary event log
        if (priv.rootGranted) {
            BatteryCollector.ingestRustDaemonLog(repo)
        }

        // 4. Tier 2 & 3: Low-frequency `dumpsys batterystats` (exact 1% history + wakeups + mAh)
        if (priv.activeTier != PrivilegeTier.STANDARD) {
            val now = System.currentTimeMillis()
            val lastDump = repo.getMeta(KEY_LAST_BATTERYSTATS_MS, "0").toLongOrNull() ?: 0L
            if (forceDeepTelemetry || (now - lastDump) >= BATTERYSTATS_MIN_GAP_MS) {
                val rawDump = PrivilegeManager.fetchBatteryStatsDump(context, priv.rootGranted)
                if (!rawDump.isNullOrBlank()) {
                    val parsed = BatteryStatsParser.parseCombined(rawDump)
                    if (parsed.samples.isNotEmpty()) {
                        repo.saveBatterySamples(parsed.samples)
                    }
                    if (parsed.wakeupsByPkg.isNotEmpty() || parsed.powerMahByPkg.isNotEmpty()) {
                        repo.updatePowerAndWakeups(
                            dayKey = DayKey.today(),
                            wakeupsByPkg = parsed.wakeupsByPkg,
                            powerMahByPkg = parsed.powerMahByPkg
                        )
                    }
                    repo.setMeta(KEY_LAST_BATTERYSTATS_MS, now.toString())
                }
            }
        }

        // 5. Self-calibrating battery ETA checkpoint + daily maintenance + status-bar Todo & widget refresh
        repo.computeAndTrackBatteryEta(BatteryCollector.captureSnapshot(context), recordSnapshot = true)
        repo.applyTodoRolloverIfNeeded(DayKey.today())
        repo.pruneRawDataIfNeeded()
        TodoStatusBarNotifier.sync(context, repo)
        TodayWidgetProvider.requestUpdate(context)
    }
}
