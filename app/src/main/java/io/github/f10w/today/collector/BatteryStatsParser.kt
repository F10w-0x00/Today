package io.github.f10w.today.collector

import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.privileged.TodayShellService
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BatteryStatsResult(
    val samples: List<BatterySample>,
    val wakeupsByPkg: Map<String, Int>,
    val powerMahByPkg: Map<String, Double>
)

/**
 * Pure JVM parser for `dumpsys batterystats` (--checkin + --history) output.
 * Powers Tier 2 (Shizuku / ADB DUMP) with 0 MB resident RAM and enriches Tier 3 (Root)
 * with OS-level per-app wakeups and mAh power attribution.
 */
object BatteryStatsParser {

    private val RESET_TIME_REGEX =
        Regex("""RESET:TIME:\s*(\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-\d{2})""")
    private val DELTA_REGEX =
        Regex("""^\+?(?:(\d+)d)?(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?(?:(\d+)ms)?$""")
    private val VOLT_REGEX = Regex("""volt=(\d+)""")
    private val TEMP_REGEX = Regex("""temp=(\d+)""")

    private val RESET_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss")

    fun parseCombined(raw: String, zone: ZoneId = ZoneId.systemDefault()): BatteryStatsResult {
        val parts = raw.split(TodayShellService.HISTORY_SEPARATOR, limit = 2)
        val checkinText = parts.getOrElse(0) { "" }
        val historyText = parts.getOrElse(1) { "" }

        val (wakeups, powerMah) = parseCheckin(checkinText)
        val samples = parseHistory(historyText, zone)
        return BatteryStatsResult(samples, wakeups, powerMah)
    }

    fun parseCheckin(text: String): Pair<Map<String, Int>, Map<String, Double>> {
        val uidToPkg = HashMap<Int, String>()
        val wakeupsByUid = HashMap<Int, Int>()
        val powerByUid = HashMap<Int, Double>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val cols = line.split(',')
            if (cols.size < 5) continue
            val uid = cols[1].toIntOrNull() ?: continue
            if (uid < 10_000) continue

            when (cols[3]) {
                "uid" -> {
                    // 9,<uid>,l,uid,<uid_again>,<package_name>  OR  9,<uid>,l,uid,<package_name>
                    val pkg = cols.lastOrNull()?.trim().orEmpty()
                    if (pkg.contains('.')) {
                        uidToPkg.putIfAbsent(uid, pkg)
                    }
                }
                "pwi" -> {
                    // 9,<uid>,l,pwi,uid,<mah>
                    if (cols.size >= 6 && cols[4] == "uid") {
                        val mah = cols[5].toDoubleOrNull() ?: 0.0
                        if (mah > 0.0) {
                            powerByUid[uid] = maxOf(powerByUid[uid] ?: 0.0, mah)
                        }
                    }
                }
                "wua" -> {
                    // 9,<uid>,l,wua,<alarm_name>,<count>
                    val count = cols.lastOrNull()?.toIntOrNull() ?: 0
                    if (count > 0) {
                        wakeupsByUid[uid] = (wakeupsByUid[uid] ?: 0) + count
                    }
                }
                "wl" -> {
                    // 9,<uid>,l,wl,<name>,<full_time>,f,<full_cnt>,<part_time>,p,<part_cnt>,...
                    val pIdx = cols.indexOf("p")
                    if (pIdx in 5 until cols.lastIndex) {
                        val partCnt = cols[pIdx + 1].toIntOrNull() ?: 0
                        if (partCnt > 0) {
                            wakeupsByUid[uid] = (wakeupsByUid[uid] ?: 0) + partCnt
                        }
                    }
                }
            }
        }

        val wakeupsByPkg = HashMap<String, Int>()
        val powerByPkg = HashMap<String, Double>()
        for ((uid, cnt) in wakeupsByUid) {
            val pkg = uidToPkg[uid] ?: continue
            wakeupsByPkg[pkg] = (wakeupsByPkg[pkg] ?: 0) + cnt
        }
        for ((uid, mah) in powerByUid) {
            val pkg = uidToPkg[uid] ?: continue
            powerByPkg[pkg] = (powerByPkg[pkg] ?: 0.0) + mah
        }
        return wakeupsByPkg to powerByPkg
    }

    /**
     * Parses `dumpsys batterystats --history` into chronological 1%-granular [BatterySample]s.
     */
    fun parseHistory(text: String, zone: ZoneId = ZoneId.systemDefault()): List<BatterySample> {
        if (text.isBlank()) return emptyList()

        val samples = ArrayList<BatterySample>()
        var anchorEpochMs: Long? = null
        var currentStatus = BatteryConst.STATUS_DISCHARGING
        var currentScreenOn = false
        var currentVoltMv: Int? = null
        var currentTempDc: Int? = null
        var lastEmittedLevel = -1
        var lastEmittedStatus = -1
        var lastEmittedScreen: Boolean? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // Check clock anchor: e.g., `0 (2) RESET:TIME: 2027-01-01-08-30-15`
            val resetMatch = RESET_TIME_REGEX.find(line)
            if (resetMatch != null) {
                runCatching {
                    val ldt = LocalDateTime.parse(resetMatch.groupValues[1], RESET_FMT)
                    anchorEpochMs = ldt.atZone(zone).toInstant().toEpochMilli()
                }
                continue
            }

            val baseMs = anchorEpochMs ?: continue
            val tokens = line.split(Regex("\\s+"))
            if (tokens.size < 3) continue

            val deltaMs = parseDeltaMs(tokens[0]) ?: continue
            val tsMs = baseMs + deltaMs

            // Find battery level token (e.g. `085` or `100` right after `(N)` or as 3rd token)
            val level = extractLevelToken(tokens) ?: continue

            // Update state flags from line tokens
            if (line.contains("status=charging")) currentStatus = BatteryConst.STATUS_CHARGING
            else if (line.contains("status=discharging")) currentStatus = BatteryConst.STATUS_DISCHARGING
            else if (line.contains("status=full")) currentStatus = BatteryConst.STATUS_FULL
            else if (line.contains("status=not-charging")) currentStatus = BatteryConst.STATUS_NOT_CHARGING

            if (line.contains("+screen")) currentScreenOn = true
            else if (line.contains("-screen")) currentScreenOn = false

            VOLT_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let {
                currentVoltMv = BatteryNormalizer.normalizeVoltageMv(it)
            }
            TEMP_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let {
                currentTempDc = BatteryNormalizer.normalizeTempDc(it)
            }

            val stateChanged = level != lastEmittedLevel ||
                currentStatus != lastEmittedStatus ||
                currentScreenOn != lastEmittedScreen

            if (stateChanged) {
                samples.add(
                    BatterySample(
                        tsMs = tsMs,
                        dayKey = DayKey.fromEpochMs(tsMs, zone),
                        level = level,
                        status = currentStatus,
                        screenOn = currentScreenOn,
                        currentUa = null,
                        voltageMv = currentVoltMv,
                        tempDc = currentTempDc,
                        source = BatteryConst.SOURCE_BATTERYSTATS
                    )
                )
                lastEmittedLevel = level
                lastEmittedStatus = currentStatus
                lastEmittedScreen = currentScreenOn
            }
        }
        return samples
    }

    fun parseDeltaMs(token: String): Long? {
        if (token == "0") return 0L
        if (!token.startsWith("+")) return null
        val m = DELTA_REGEX.matchEntire(token) ?: return null
        val d = m.groupValues[1].toLongOrNull() ?: 0L
        val h = m.groupValues[2].toLongOrNull() ?: 0L
        val min = m.groupValues[3].toLongOrNull() ?: 0L
        val s = m.groupValues[4].toLongOrNull() ?: 0L
        val ms = m.groupValues[5].toLongOrNull() ?: 0L
        return (((d * 24L + h) * 60L + min) * 60L + s) * 1000L + ms
    }

    private fun extractLevelToken(tokens: List<String>): Int? {
        // Typical format: `+12m34s567ms (1) 084 c0100020 ...` or `0 (2) 085 ...`
        for (i in 1..minOf(3, tokens.lastIndex)) {
            val t = tokens[i]
            if (t.length == 3 && t.all { it.isDigit() }) {
                val v = t.toIntOrNull() ?: continue
                if (v in 0..100) return v
            }
        }
        return null
    }
}
