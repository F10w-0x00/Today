package io.github.f10w.today.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.f10w.today.TodayApp
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

class TodayRepository(private val dbHelper: TodayDbHelper) {

    // -------------------------------------------------------------------------
    // Metadata / Settings (stored in meta_kv)
    // -------------------------------------------------------------------------

    fun getMeta(key: String, default: String = ""): String {
        val db = dbHelper.readableDatabase
        db.rawQuery("SELECT v FROM meta_kv WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else default
        }
    }

    fun setMeta(key: String, value: String) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues(2).apply {
            put("k", key)
            put("v", value)
        }
        db.insertWithOnConflict("meta_kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getThemeMode(): String = getMeta(KEY_THEME_MODE, TodayApp.THEME_SYSTEM)
    fun setThemeMode(mode: String) = setMeta(KEY_THEME_MODE, mode)

    /** Retention days for raw app_sessions & battery_samples. 0 means keep forever. */
    fun getRetentionDays(): Int = getMeta(KEY_RETENTION_DAYS, "90").toIntOrNull() ?: 90
    fun setRetentionDays(days: Int) = setMeta(KEY_RETENTION_DAYS, days.toString())

    fun isTodoRolloverEnabled(): Boolean = getMeta(KEY_TODO_ROLLOVER, "1") != "0"
    fun setTodoRolloverEnabled(enabled: Boolean) =
        setMeta(KEY_TODO_ROLLOVER, if (enabled) "1" else "0")

    fun getLastUsageSyncMs(): Long = getMeta(KEY_LAST_USAGE_SYNC, "0").toLongOrNull() ?: 0L
    fun setLastUsageSyncMs(ms: Long) = setMeta(KEY_LAST_USAGE_SYNC, ms.toString())

    // -------------------------------------------------------------------------
    // App Usage Sessions & Daily Rollups
    // -------------------------------------------------------------------------

    fun saveAppLabels(labels: Map<String, String>) {
        if (labels.isEmpty()) return
        val db = dbHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "INSERT OR REPLACE INTO app_labels (package_name, label) VALUES (?, ?)"
            )
            for ((pkg, label) in labels) {
                if (pkg.isBlank() || label.isBlank()) continue
                stmt.clearBindings()
                stmt.bindString(1, pkg)
                stmt.bindString(2, label)
                stmt.executeInsert()
            }
            stmt.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readAppLabelsLocked(db: SQLiteDatabase, packages: Collection<String>): Map<String, String> {
        if (packages.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(packages.size)
        for (chunk in packages.distinct().chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT package_name, label FROM app_labels WHERE package_name IN ($placeholders)",
                chunk.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    result[c.getString(0)] = c.getString(1)
                }
            }
        }
        return result
    }

    fun saveUsageBatch(
        sessions: List<AppSession>,
        unlockDeltaByDay: Map<Int, Int>,
        screenOnOverrideByDay: Map<Int, Long> = emptyMap()
    ) {
        if (sessions.isEmpty() && unlockDeltaByDay.isEmpty() && screenOnOverrideByDay.isEmpty()) return

        val db = dbHelper.writableDatabase
        val touchedDays = HashSet<Int>()
        db.beginTransactionNonExclusive()
        try {
            if (sessions.isNotEmpty()) {
                val stmt = db.compileStatement(
                    """
                    INSERT OR REPLACE INTO app_sessions
                    (package_name, start_ms, end_ms, day_key, source)
                    VALUES (?, ?, ?, ?, ?)
                    """.trimIndent()
                )
                for (s in sessions) {
                    if (s.endMs <= s.startMs) continue
                    stmt.clearBindings()
                    stmt.bindString(1, s.packageName)
                    stmt.bindLong(2, s.startMs)
                    stmt.bindLong(3, s.endMs)
                    stmt.bindLong(4, s.dayKey.toLong())
                    stmt.bindLong(5, s.source.toLong())
                    stmt.executeInsert()
                    touchedDays.add(s.dayKey)
                }
                stmt.close()
            }

            touchedDays.addAll(unlockDeltaByDay.keys)
            touchedDays.addAll(screenOnOverrideByDay.keys)

            for (dayKey in touchedDays) {
                recomputeDailyUsageLocked(
                    db = db,
                    dayKey = dayKey,
                    unlocks = unlockDeltaByDay[dayKey],
                    screenOnOverride = screenOnOverrideByDay[dayKey]
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun recomputeDailyUsageLocked(
        db: SQLiteDatabase,
        dayKey: Int,
        unlocks: Int?,
        screenOnOverride: Long?
    ) {
        // Recompute foreground_ms & launch_count per package from app_sessions,
        // preserving existing rx_bytes / tx_bytes / wakeup_count / est_power_mah.
        val agg = HashMap<String, Pair<Long, Int>>()
        var totalScreenMs = 0L
        db.rawQuery(
            "SELECT package_name, start_ms, end_ms FROM app_sessions WHERE day_key = ?",
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val pkg = c.getString(0)
                val dur = (c.getLong(2) - c.getLong(1)).coerceAtLeast(0L)
                totalScreenMs += dur
                val prev = agg[pkg]
                agg[pkg] = if (prev == null) dur to 1 else (prev.first + dur) to (prev.second + 1)
            }
        }

        // Preserve existing telemetry columns before upserting
        val existing = HashMap<String, DailyAppStat>()
        db.rawQuery(
            """
            SELECT package_name, rx_bytes, tx_bytes, wakeup_count, est_power_mah
            FROM daily_app_stats WHERE day_key = ?
            """.trimIndent(),
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val pkg = c.getString(0)
                existing[pkg] = DailyAppStat(
                    dayKey = dayKey,
                    packageName = pkg,
                    foregroundMs = 0L,
                    launchCount = 0,
                    rxBytes = c.getLong(1),
                    txBytes = c.getLong(2),
                    wakeupCount = c.getInt(3),
                    estPowerMah = c.getDouble(4)
                )
            }
        }

        val stmt = db.compileStatement(
            """
            INSERT OR REPLACE INTO daily_app_stats
            (day_key, package_name, foreground_ms, launch_count, rx_bytes, tx_bytes, wakeup_count, est_power_mah)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        )
        for ((pkg, pair) in agg) {
            val prev = existing[pkg]
            stmt.clearBindings()
            stmt.bindLong(1, dayKey.toLong())
            stmt.bindString(2, pkg)
            stmt.bindLong(3, pair.first)
            stmt.bindLong(4, pair.second.toLong())
            stmt.bindLong(5, prev?.rxBytes ?: 0L)
            stmt.bindLong(6, prev?.txBytes ?: 0L)
            stmt.bindLong(7, (prev?.wakeupCount ?: 0).toLong())
            stmt.bindDouble(8, prev?.estPowerMah ?: 0.0)
            stmt.executeInsert()
        }
        stmt.close()

        // Upsert daily_device_summary while preserving battery & existing unlocks
        val cur = readDeviceSummaryLocked(db, dayKey)
        val mergedScreen = maxOf(screenOnOverride ?: 0L, totalScreenMs, cur.screenOnMs)
        val mergedUnlocks = if (unlocks != null && unlocks > cur.unlockCount) unlocks else cur.unlockCount
        writeDeviceSummaryLocked(
            db,
            cur.copy(screenOnMs = mergedScreen, unlockCount = mergedUnlocks)
        )
    }

    fun updateNetworkSnapshot(dayKey: Int, trafficByPkg: Map<String, Pair<Long, Long>>) {
        if (trafficByPkg.isEmpty()) return
        val db = dbHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for ((pkg, pair) in trafficByPkg) {
                val (rx, tx) = pair
                if (rx <= 0L && tx <= 0L) continue
                val updated = db.compileStatement(
                    """
                    UPDATE daily_app_stats
                    SET rx_bytes = MAX(rx_bytes, ?), tx_bytes = MAX(tx_bytes, ?)
                    WHERE day_key = ? AND package_name = ?
                    """.trimIndent()
                ).use { st ->
                    st.bindLong(1, rx)
                    st.bindLong(2, tx)
                    st.bindLong(3, dayKey.toLong())
                    st.bindString(4, pkg)
                    st.executeUpdateDelete()
                }
                if (updated == 0) {
                    val cv = ContentValues(4).apply {
                        put("day_key", dayKey)
                        put("package_name", pkg)
                        put("rx_bytes", rx)
                        put("tx_bytes", tx)
                    }
                    db.insertWithOnConflict("daily_app_stats", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updatePowerAndWakeups(
        dayKey: Int,
        wakeupsByPkg: Map<String, Int>,
        powerMahByPkg: Map<String, Double>
    ) {
        val allPkgs = wakeupsByPkg.keys + powerMahByPkg.keys
        if (allPkgs.isEmpty()) return
        val db = dbHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (pkg in allPkgs) {
                val wakeups = wakeupsByPkg[pkg] ?: 0
                val mah = powerMahByPkg[pkg] ?: 0.0
                if (wakeups <= 0 && mah <= 0.0) continue
                val updated = db.compileStatement(
                    """
                    UPDATE daily_app_stats
                    SET wakeup_count = MAX(wakeup_count, ?), est_power_mah = MAX(est_power_mah, ?)
                    WHERE day_key = ? AND package_name = ?
                    """.trimIndent()
                ).use { st ->
                    st.bindLong(1, wakeups.toLong())
                    st.bindDouble(2, mah)
                    st.bindLong(3, dayKey.toLong())
                    st.bindString(4, pkg)
                    st.executeUpdateDelete()
                }
                if (updated == 0) {
                    val cv = ContentValues(4).apply {
                        put("day_key", dayKey)
                        put("package_name", pkg)
                        put("wakeup_count", wakeups)
                        put("est_power_mah", mah)
                    }
                    db.insertWithOnConflict("daily_app_stats", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // -------------------------------------------------------------------------
    // Battery Samples & Charge/Discharge Cycle Segmentation
    // -------------------------------------------------------------------------

    fun saveBatterySamples(samples: List<BatterySample>) {
        if (samples.isEmpty()) return
        val db = dbHelper.writableDatabase
        val touchedDays = HashSet<Int>()
        var minTs = Long.MAX_VALUE

        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO battery_samples
                (ts_ms, day_key, cycle_id, level, status, screen_on, current_ua, voltage_mv, temp_dc, source)
                VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            for (s in samples) {
                if (s.tsMs <= 0L) continue
                if (s.tsMs < minTs) minTs = s.tsMs
                touchedDays.add(s.dayKey)
                stmt.clearBindings()
                stmt.bindLong(1, s.tsMs)
                stmt.bindLong(2, s.dayKey.toLong())
                stmt.bindLong(3, s.level.coerceIn(0, 100).toLong())
                stmt.bindLong(4, s.status.toLong())
                stmt.bindLong(5, if (s.screenOn) 1L else 0L)
                if (s.currentUa != null) stmt.bindLong(6, s.currentUa.toLong()) else stmt.bindNull(6)
                if (s.voltageMv != null) stmt.bindLong(7, s.voltageMv.toLong()) else stmt.bindNull(7)
                if (s.tempDc != null) stmt.bindLong(8, s.tempDc.toLong()) else stmt.bindNull(8)
                stmt.bindLong(9, s.source.toLong())
                stmt.executeInsert()
            }
            stmt.close()

            rebuildCyclesFromLocked(db, minTs)
            for (dayKey in touchedDays) {
                recomputeDailyBatterySummaryLocked(db, dayKey)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Rebuilds charge/discharge cycle segments cleanly from the cycle preceding [fromTsMs]
     * so out-of-order backfills (e.g. dumpsys batterystats or todayd logs) never fragment cycles.
     */
    private fun rebuildCyclesFromLocked(db: SQLiteDatabase, fromTsMs: Long) {
        var anchorStartMs = 0L
        db.rawQuery(
            "SELECT start_ms FROM battery_cycles WHERE start_ms <= ? ORDER BY start_ms DESC LIMIT 1",
            arrayOf(fromTsMs.toString())
        ).use { c ->
            if (c.moveToFirst()) anchorStartMs = c.getLong(0)
        }

        // Delete affected cycles from anchorStartMs onward and recompute them from raw samples.
        db.delete("battery_cycles", "start_ms >= ?", arrayOf(anchorStartMs.toString()))

        val points = ArrayList<BatterySample>()
        db.rawQuery(
            """
            SELECT ts_ms, day_key, level, status, screen_on, current_ua, voltage_mv, temp_dc, source
            FROM battery_samples
            WHERE ts_ms >= ?
            ORDER BY ts_ms ASC
            """.trimIndent(),
            arrayOf(anchorStartMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                points.add(
                    BatterySample(
                        tsMs = c.getLong(0),
                        dayKey = c.getInt(1),
                        cycleId = null,
                        level = c.getInt(2),
                        status = c.getInt(3),
                        screenOn = c.getInt(4) == 1,
                        currentUa = if (c.isNull(5)) null else c.getInt(5),
                        voltageMv = if (c.isNull(6)) null else c.getInt(6),
                        tempDc = if (c.isNull(7)) null else c.getInt(7),
                        source = c.getInt(8)
                    )
                )
            }
        }
        if (points.isEmpty()) return

        // Segment contiguous charging vs discharging runs
        val runs = ArrayList<MutableList<BatterySample>>()
        var currentRun = mutableListOf(points[0])
        var currentCharging = BatteryConst.isChargingLike(points[0].status)
        for (i in 1 until points.size) {
            val pt = points[i]
            val ptCharging = if (pt.status == BatteryConst.STATUS_UNKNOWN) {
                currentCharging
            } else {
                BatteryConst.isChargingLike(pt.status)
            }
            // Start new cycle when charging state flips (or after >12h shutdown gap)
            val bigGap = (pt.tsMs - currentRun.last().tsMs) > 12L * 3600L * 1000L
            if (ptCharging != currentCharging || bigGap) {
                runs.add(currentRun)
                currentRun = mutableListOf(pt)
                currentCharging = ptCharging
            } else {
                currentRun.add(pt)
            }
        }
        runs.add(currentRun)

        val updateSampleStmt = db.compileStatement("UPDATE battery_samples SET cycle_id = ? WHERE ts_ms = ?")
        for ((idx, run) in runs.withIndex()) {
            val first = run.first()
            val last = run.last()
            val isLastRun = idx == runs.lastIndex
            val cycleType = if (BatteryConst.isChargingLike(first.status)) {
                BatteryConst.CYCLE_CHARGING
            } else {
                BatteryConst.CYCLE_DISCHARGING
            }

            var screenOnMs = 0L
            var powerSum = 0L
            var powerCount = 0
            var peakTemp: Int? = null

            for (i in run.indices) {
                val p = run[i]
                p.powerMw?.let { mw ->
                    powerSum += abs(mw).toLong()
                    powerCount++
                }
                p.tempDc?.let { t ->
                    if (peakTemp == null || t > peakTemp!!) peakTemp = t
                }
                if (i > 0) {
                    val prev = run[i - 1]
                    val dt = (p.tsMs - prev.tsMs).coerceIn(0L, 30L * 60L * 1000L)
                    if (prev.screenOn && p.screenOn) {
                        screenOnMs += dt
                    } else if (prev.screenOn || p.screenOn) {
                        screenOnMs += dt / 2L
                    }
                }
            }

            val cv = ContentValues(8).apply {
                put("cycle_type", cycleType)
                put("start_ms", first.tsMs)
                if (isLastRun) putNull("end_ms") else put("end_ms", last.tsMs)
                put("start_level", first.level)
                put("end_level", last.level)
                put("screen_on_ms", screenOnMs)
                if (powerCount > 0) put("avg_power_mw", (powerSum / powerCount).toInt()) else putNull("avg_power_mw")
                if (peakTemp != null) put("peak_temp_dc", peakTemp) else putNull("peak_temp_dc")
            }
            val cycleId = db.insert("battery_cycles", null, cv)
            for (p in run) {
                updateSampleStmt.clearBindings()
                updateSampleStmt.bindLong(1, cycleId)
                updateSampleStmt.bindLong(2, p.tsMs)
                updateSampleStmt.executeUpdateDelete()
            }
        }
        updateSampleStmt.close()
    }

    private fun recomputeDailyBatterySummaryLocked(db: SQLiteDatabase, dayKey: Int) {
        var charged = 0
        var drained = 0
        var prevLevel: Int? = null
        db.rawQuery(
            "SELECT level FROM battery_samples WHERE day_key = ? ORDER BY ts_ms ASC",
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val lvl = c.getInt(0)
                val p = prevLevel
                if (p != null) {
                    val diff = lvl - p
                    if (diff > 0) charged += diff
                    else if (diff < 0) drained += -diff
                }
                prevLevel = lvl
            }
        }
        val cur = readDeviceSummaryLocked(db, dayKey)
        writeDeviceSummaryLocked(
            db,
            cur.copy(totalChargedPct = charged, totalDrainedPct = drained)
        )
    }

    fun getCycleSamples(cycleId: Long): List<BatterySample> {
        val out = ArrayList<BatterySample>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT ts_ms, day_key, cycle_id, level, status, screen_on, current_ua, voltage_mv, temp_dc, source
            FROM battery_samples
            WHERE cycle_id = ?
            ORDER BY ts_ms ASC
            """.trimIndent(),
            arrayOf(cycleId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(readBatterySample(c))
        }
        return out
    }

    fun getLatestBatterySample(): BatterySample? {
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT ts_ms, day_key, cycle_id, level, status, screen_on, current_ua, voltage_mv, temp_dc, source
            FROM battery_samples
            ORDER BY ts_ms DESC LIMIT 1
            """.trimIndent(),
            null
        ).use { c ->
            return if (c.moveToFirst()) readBatterySample(c) else null
        }
    }

    // -------------------------------------------------------------------------
    // Daily Todo CRUD, Rollover & Drag-Reorder
    // -------------------------------------------------------------------------

    fun applyTodoRolloverIfNeeded(todayKey: Int = DayKey.today()) {
        if (!isTodoRolloverEnabled()) return
        val db = dbHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues(1).apply { put("target_day", todayKey) }
            db.update(
                "todos",
                cv,
                "is_done = 0 AND rollover_enabled = 1 AND target_day < ?",
                arrayOf(todayKey.toString())
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getTodosForDay(dayKey: Int): List<TodoItem> {
        val out = ArrayList<TodoItem>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT id, title, target_day, origin_day, is_done, sort_order, created_ms, completed_ms, rollover_enabled
            FROM todos
            WHERE target_day = ? OR (origin_day = ? AND target_day > ?)
            ORDER BY
                CASE WHEN target_day = ? THEN 0 ELSE 1 END ASC,
                is_done ASC,
                sort_order ASC,
                id ASC
            """.trimIndent(),
            arrayOf(dayKey.toString(), dayKey.toString(), dayKey.toString(), dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val targetDay = c.getInt(2)
                out.add(
                    TodoItem(
                        id = c.getLong(0),
                        title = c.getString(1),
                        targetDay = targetDay,
                        originDay = c.getInt(3),
                        isDone = c.getInt(4) == 1,
                        sortOrder = c.getInt(5),
                        createdMs = c.getLong(6),
                        completedMs = if (c.isNull(7)) null else c.getLong(7),
                        rolloverEnabled = c.getInt(8) == 1,
                        rolledOutToDay = if (targetDay > dayKey) targetDay else null
                    )
                )
            }
        }
        return out
    }

    fun addTodo(dayKey: Int, title: String): Long {
        val clean = title.trim()
        if (clean.isEmpty()) return -1L
        val db = dbHelper.writableDatabase
        var nextOrder = 0
        db.rawQuery(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM todos WHERE target_day = ?",
            arrayOf(dayKey.toString())
        ).use { c ->
            if (c.moveToFirst()) nextOrder = c.getInt(0)
        }
        val cv = ContentValues(8).apply {
            put("title", clean)
            put("target_day", dayKey)
            put("origin_day", dayKey)
            put("is_done", 0)
            put("sort_order", nextOrder)
            put("created_ms", System.currentTimeMillis())
            putNull("completed_ms")
            put("rollover_enabled", if (isTodoRolloverEnabled()) 1 else 0)
        }
        return db.insert("todos", null, cv)
    }

    fun toggleTodo(id: Long): Boolean {
        val db = dbHelper.writableDatabase
        var wasDone = false
        db.rawQuery("SELECT is_done FROM todos WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return false
            wasDone = c.getInt(0) == 1
        }
        val nowDone = !wasDone
        val cv = ContentValues(2).apply {
            put("is_done", if (nowDone) 1 else 0)
            if (nowDone) put("completed_ms", System.currentTimeMillis()) else putNull("completed_ms")
        }
        db.update("todos", cv, "id = ?", arrayOf(id.toString()))
        return nowDone
    }

    fun updateTodoTitle(id: Long, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        val cv = ContentValues(1).apply { put("title", clean) }
        dbHelper.writableDatabase.update("todos", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteTodo(id: Long) {
        dbHelper.writableDatabase.delete("todos", "id = ?", arrayOf(id.toString()))
    }

    fun reorderTodos(orderedIds: List<Long>) {
        if (orderedIds.isEmpty()) return
        val db = dbHelper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement("UPDATE todos SET sort_order = ? WHERE id = ?")
            orderedIds.forEachIndexed { idx, id ->
                stmt.clearBindings()
                stmt.bindLong(1, idx.toLong())
                stmt.bindLong(2, id)
                stmt.executeUpdateDelete()
            }
            stmt.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // -------------------------------------------------------------------------
    // Unified Date-Linked Home Dashboard Loader
    // -------------------------------------------------------------------------

    fun loadDashboard(dayKey: Int): DayDashboardData {
        if (dayKey == DayKey.today()) {
            applyTodoRolloverIfNeeded(dayKey)
        }
        val db = dbHelper.readableDatabase
        val summary = readDeviceSummaryLocked(db, dayKey)

        // Top apps for day
        val topApps = ArrayList<DailyAppStat>()
        db.rawQuery(
            """
            SELECT day_key, package_name, foreground_ms, launch_count, rx_bytes, tx_bytes, wakeup_count, est_power_mah
            FROM daily_app_stats
            WHERE day_key = ? AND (foreground_ms > 0 OR rx_bytes > 0 OR tx_bytes > 0 OR est_power_mah > 0)
            ORDER BY foreground_ms DESC, est_power_mah DESC
            """.trimIndent(),
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                topApps.add(
                    DailyAppStat(
                        dayKey = c.getInt(0),
                        packageName = c.getString(1),
                        foregroundMs = c.getLong(2),
                        launchCount = c.getInt(3),
                        rxBytes = c.getLong(4),
                        txBytes = c.getLong(5),
                        wakeupCount = c.getInt(6),
                        estPowerMah = c.getDouble(7)
                    )
                )
            }
        }

        // Sessions & 24-hour bucket distribution
        val hourly = LongArray(24)
        val sessionsByPkg = HashMap<String, MutableList<AppSession>>()
        val zone = ZoneId.systemDefault()
        val dayStart = DayKey.startOfDayMs(dayKey, zone)
        val dayEnd = DayKey.endOfDayMs(dayKey, zone)
        db.rawQuery(
            """
            SELECT package_name, start_ms, end_ms, day_key, source
            FROM app_sessions
            WHERE day_key = ?
            ORDER BY start_ms ASC
            """.trimIndent(),
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val s = AppSession(
                    packageName = c.getString(0),
                    startMs = c.getLong(1),
                    endMs = c.getLong(2),
                    dayKey = c.getInt(3),
                    source = c.getInt(4)
                )
                sessionsByPkg.getOrPut(s.packageName) { ArrayList() }.add(s)
                accumulateHourly(hourly, s.startMs.coerceAtLeast(dayStart), s.endMs.coerceAtMost(dayEnd), zone)
            }
        }

        // Daily battery samples (24h view)
        val batterySamples = ArrayList<BatterySample>()
        db.rawQuery(
            """
            SELECT ts_ms, day_key, cycle_id, level, status, screen_on, current_ua, voltage_mv, temp_dc, source
            FROM battery_samples
            WHERE day_key = ?
            ORDER BY ts_ms ASC
            """.trimIndent(),
            arrayOf(dayKey.toString())
        ).use { c ->
            while (c.moveToNext()) batterySamples.add(readBatterySample(c))
        }

        // Cycles intersecting the selected day (plus recent 12 cycles for seamless switching)
        val recentCycles = ArrayList<BatteryCycle>()
        db.rawQuery(
            """
            SELECT id, cycle_type, start_ms, end_ms, start_level, end_level, screen_on_ms, avg_power_mw, peak_temp_dc
            FROM battery_cycles
            WHERE start_ms <= ? AND (end_ms IS NULL OR end_ms >= ?)
            ORDER BY start_ms DESC
            LIMIT 16
            """.trimIndent(),
            arrayOf(dayEnd.toString(), (dayStart - 48L * 3600L * 1000L).toString())
        ).use { c ->
            while (c.moveToNext()) {
                recentCycles.add(
                    BatteryCycle(
                        id = c.getLong(0),
                        cycleType = c.getInt(1),
                        startMs = c.getLong(2),
                        endMs = if (c.isNull(3)) null else c.getLong(3),
                        startLevel = c.getInt(4),
                        endLevel = if (c.isNull(5)) null else c.getInt(5),
                        screenOnMs = c.getLong(6),
                        avgPowerMw = if (c.isNull(7)) null else c.getInt(7),
                        peakTempDc = if (c.isNull(8)) null else c.getInt(8)
                    )
                )
            }
        }

        val todos = getTodosForDay(dayKey)
        val cachedLabels = readAppLabelsLocked(db, topApps.map { it.packageName })
        return DayDashboardData(
            dayKey = dayKey,
            summary = summary,
            hourlyUsageMs = hourly,
            topApps = topApps,
            sessionsByPackage = sessionsByPkg,
            dayBatterySamples = batterySamples,
            recentCycles = recentCycles,
            todos = todos,
            cachedAppLabels = cachedLabels
        )
    }

    // -------------------------------------------------------------------------
    // Retention Pruning (once per day, never touches daily rollups or todos)
    // -------------------------------------------------------------------------

    fun pruneRawDataIfNeeded() {
        val todayKey = DayKey.today()
        val lastPrune = getMeta(KEY_LAST_PRUNE_DAY, "0").toIntOrNull() ?: 0
        if (lastPrune >= todayKey) return

        val days = getRetentionDays()
        if (days > 0) {
            val cutoffDay = DayKey.shiftDays(todayKey, -days.toLong())
            val db = dbHelper.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                db.delete("app_sessions", "day_key < ?", arrayOf(cutoffDay.toString()))
                db.delete("battery_samples", "day_key < ?", arrayOf(cutoffDay.toString()))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        setMeta(KEY_LAST_PRUNE_DAY, todayKey.toString())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun readDeviceSummaryLocked(db: SQLiteDatabase, dayKey: Int): DailyDeviceSummary {
        db.rawQuery(
            """
            SELECT screen_on_ms, unlock_count, total_charged_pct, total_drained_pct
            FROM daily_device_summary WHERE day_key = ?
            """.trimIndent(),
            arrayOf(dayKey.toString())
        ).use { c ->
            return if (c.moveToFirst()) {
                DailyDeviceSummary(
                    dayKey = dayKey,
                    screenOnMs = c.getLong(0),
                    unlockCount = c.getInt(1),
                    totalChargedPct = c.getInt(2),
                    totalDrainedPct = c.getInt(3)
                )
            } else {
                DailyDeviceSummary(dayKey = dayKey)
            }
        }
    }

    private fun writeDeviceSummaryLocked(db: SQLiteDatabase, s: DailyDeviceSummary) {
        val cv = ContentValues(5).apply {
            put("day_key", s.dayKey)
            put("screen_on_ms", s.screenOnMs)
            put("unlock_count", s.unlockCount)
            put("total_charged_pct", s.totalChargedPct)
            put("total_drained_pct", s.totalDrainedPct)
        }
        db.insertWithOnConflict("daily_device_summary", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun readBatterySample(c: Cursor): BatterySample = BatterySample(
        tsMs = c.getLong(0),
        dayKey = c.getInt(1),
        cycleId = if (c.isNull(2)) null else c.getLong(2),
        level = c.getInt(3),
        status = c.getInt(4),
        screenOn = c.getInt(5) == 1,
        currentUa = if (c.isNull(6)) null else c.getInt(6),
        voltageMv = if (c.isNull(7)) null else c.getInt(7),
        tempDc = if (c.isNull(8)) null else c.getInt(8),
        source = c.getInt(9)
    )

    companion object {
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_TODO_ROLLOVER = "todo_rollover"
        private const val KEY_LAST_USAGE_SYNC = "last_usage_sync_ms"
        private const val KEY_LAST_PRUNE_DAY = "last_prune_day"

        fun accumulateHourly(hourly: LongArray, startMs: Long, endMs: Long, zone: ZoneId) {
            if (endMs <= startMs) return
            var cursor = startMs
            while (cursor < endMs) {
                val zdt = Instant.ofEpochMilli(cursor).atZone(zone)
                val hour = zdt.hour.coerceIn(0, 23)
                val nextHourMs = zdt.withMinute(0).withSecond(0).withNano(0)
                    .plusHours(1).toInstant().toEpochMilli()
                val segEnd = minOf(endMs, nextHourMs)
                hourly[hour] += (segEnd - cursor).coerceAtLeast(0L)
                cursor = segEnd
            }
        }
    }
}
