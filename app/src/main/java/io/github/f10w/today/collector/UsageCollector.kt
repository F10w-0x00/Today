package io.github.f10w.today.collector

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import io.github.f10w.today.data.AppSession
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodayRepository
import java.time.ZoneId

data class RawUsageEvent(
    val packageName: String,
    val type: Int,
    val timestampMs: Long
)

data class UsageParseResult(
    val sessions: List<AppSession>,
    val unlocksByDay: Map<Int, Int>,
    val screenOnMsByDay: Map<Int, Long>
)

object UsageCollector {

    const val EV_RESUMED = 1          // UsageEvents.Event.ACTIVITY_RESUMED / MOVE_TO_FOREGROUND
    const val EV_PAUSED = 2           // UsageEvents.Event.ACTIVITY_PAUSED / MOVE_TO_BACKGROUND
    const val EV_SCREEN_ON = 15       // UsageEvents.Event.SCREEN_INTERACTIVE
    const val EV_SCREEN_OFF = 16      // UsageEvents.Event.SCREEN_NON_INTERACTIVE
    const val EV_KEYGUARD_HIDDEN = 18 // UsageEvents.Event.KEYGUARD_HIDDEN (unlock)
    const val EV_STOPPED = 23         // UsageEvents.Event.ACTIVITY_STOPPED

    private const val INITIAL_BACKFILL_MS = 7L * 24L * 3600L * 1000L
    private const val OVERLAP_WINDOW_MS = 24L * 3600L * 1000L

    fun sync(context: Context, repo: TodayRepository): Boolean {
        if (!PrivilegeManager.hasUsageAccess(context)) return false
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return false

        val now = System.currentTimeMillis()
        val lastSync = repo.getLastUsageSyncMs()
        val startMs = if (lastSync <= 0L) {
            now - INITIAL_BACKFILL_MS
        } else {
            // Re-scan at least back to start of today (or 24h overlap) so daily unlock/screen totals are complete
            minOf(DayKey.startOfDayMs(DayKey.today()), lastSync - OVERLAP_WINDOW_MS)
        }

        val rawEvents = ArrayList<RawUsageEvent>(1024)
        val events = usm.queryEvents(startMs, now) ?: return false
        val ev = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val t = ev.eventType
            if (t == EV_RESUMED || t == EV_PAUSED || t == EV_STOPPED ||
                t == EV_SCREEN_ON || t == EV_SCREEN_OFF || t == EV_KEYGUARD_HIDDEN
            ) {
                rawEvents.add(
                    RawUsageEvent(
                        packageName = ev.packageName ?: "",
                        type = t,
                        timestampMs = ev.timeStamp
                    )
                )
            }
        }

        val parsed = buildSessionsFromEvents(rawEvents, now, ZoneId.systemDefault())
        repo.saveUsageBatch(
            sessions = parsed.sessions,
            unlockDeltaByDay = parsed.unlocksByDay,
            screenOnOverrideByDay = parsed.screenOnMsByDay
        )
        cacheInstalledLabels(context, repo, parsed.sessions)
        repo.setLastUsageSyncMs(now)
        return true
    }

    private fun cacheInstalledLabels(
        context: Context,
        repo: TodayRepository,
        sessions: List<AppSession>
    ) {
        if (sessions.isEmpty()) return
        val pm = context.packageManager
        val labels = HashMap<String, String>()
        for (pkg in sessions.asSequence().map { it.packageName }.distinct()) {
            try {
                val ai = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(ai)?.toString()?.trim()
                if (!label.isNullOrEmpty() && label != pkg) {
                    labels[pkg] = label
                }
            } catch (_: Throwable) {
            }
        }
        if (labels.isNotEmpty()) {
            repo.saveAppLabels(labels)
        }
    }

    /**
     * Pure JVM event-stream session builder with midnight splitting,
     * screen-off truncation, and unlock counting.
     */
    fun buildSessionsFromEvents(
        events: List<RawUsageEvent>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): UsageParseResult {
        if (events.isEmpty()) {
            return UsageParseResult(emptyList(), emptyMap(), emptyMap())
        }
        val sorted = events.sortedBy { it.timestampMs }
        val sessions = ArrayList<AppSession>()
        val unlocksByDay = HashMap<Int, Int>()
        val screenOnByDay = HashMap<Int, Long>()

        var activePkg: String? = null
        var activeStartMs = 0L
        var screenOnStartMs: Long? = null

        fun closeApp(endMs: Long) {
            val pkg = activePkg ?: return
            if (endMs > activeStartMs && (endMs - activeStartMs) >= 500L) {
                splitByMidnight(pkg, activeStartMs, endMs, zone, sessions)
            }
            activePkg = null
            activeStartMs = 0L
        }

        fun closeScreen(endMs: Long) {
            val st = screenOnStartMs ?: return
            if (endMs > st) {
                accumulateScreenByMidnight(st, endMs, zone, screenOnByDay)
            }
            screenOnStartMs = null
        }

        for (e in sorted) {
            when (e.type) {
                EV_SCREEN_ON -> {
                    if (screenOnStartMs == null) screenOnStartMs = e.timestampMs
                }
                EV_SCREEN_OFF -> {
                    closeApp(e.timestampMs)
                    closeScreen(e.timestampMs)
                }
                EV_KEYGUARD_HIDDEN -> {
                    val day = DayKey.fromEpochMs(e.timestampMs, zone)
                    unlocksByDay[day] = (unlocksByDay[day] ?: 0) + 1
                    if (screenOnStartMs == null) screenOnStartMs = e.timestampMs
                }
                EV_RESUMED -> {
                    if (e.packageName.isNotEmpty()) {
                        if (activePkg != null && activePkg != e.packageName) {
                            closeApp(e.timestampMs)
                        }
                        if (activePkg == null) {
                            activePkg = e.packageName
                            activeStartMs = e.timestampMs
                        }
                    }
                }
                EV_PAUSED, EV_STOPPED -> {
                    if (activePkg == e.packageName) {
                        closeApp(e.timestampMs)
                    }
                }
            }
        }

        // Close currently foreground session up to nowMs (capped at 4h to avoid orphaned locks)
        if (activePkg != null && nowMs > activeStartMs && (nowMs - activeStartMs) <= 4L * 3600L * 1000L) {
            closeApp(nowMs)
        }
        if (screenOnStartMs != null && nowMs > screenOnStartMs!! && (nowMs - screenOnStartMs!!) <= 6L * 3600L * 1000L) {
            closeScreen(nowMs)
        }

        return UsageParseResult(sessions, unlocksByDay, screenOnByDay)
    }

    private fun splitByMidnight(
        pkg: String,
        startMs: Long,
        endMs: Long,
        zone: ZoneId,
        out: MutableList<AppSession>
    ) {
        var cursor = startMs
        while (cursor < endMs) {
            val day = DayKey.fromEpochMs(cursor, zone)
            val dayEnd = DayKey.endOfDayMs(day, zone)
            val segEnd = minOf(endMs, dayEnd)
            if (segEnd > cursor) {
                out.add(AppSession(pkg, cursor, segEnd, day, BatteryConst.SOURCE_STANDARD))
            }
            cursor = segEnd
        }
    }

    private fun accumulateScreenByMidnight(
        startMs: Long,
        endMs: Long,
        zone: ZoneId,
        out: MutableMap<Int, Long>
    ) {
        var cursor = startMs
        while (cursor < endMs) {
            val day = DayKey.fromEpochMs(cursor, zone)
            val dayEnd = DayKey.endOfDayMs(day, zone)
            val segEnd = minOf(endMs, dayEnd)
            if (segEnd > cursor) {
                out[day] = (out[day] ?: 0L) + (segEnd - cursor)
            }
            cursor = segEnd
        }
    }
}
