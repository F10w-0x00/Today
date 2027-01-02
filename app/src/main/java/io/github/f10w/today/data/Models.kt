package io.github.f10w.today.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object DayKey {
    fun today(zone: ZoneId = ZoneId.systemDefault()): Int = fromLocalDate(LocalDate.now(zone))

    fun fromLocalDate(date: LocalDate): Int =
        date.year * 10000 + date.monthValue * 100 + date.dayOfMonth

    fun toLocalDate(dayKey: Int): LocalDate {
        val y = dayKey / 10000
        val m = (dayKey % 10000) / 100
        val d = dayKey % 100
        return LocalDate.of(y, m, d)
    }

    fun fromEpochMs(ms: Long, zone: ZoneId = ZoneId.systemDefault()): Int =
        fromLocalDate(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())

    fun startOfDayMs(dayKey: Int, zone: ZoneId = ZoneId.systemDefault()): Long =
        toLocalDate(dayKey).atStartOfDay(zone).toInstant().toEpochMilli()

    fun endOfDayMs(dayKey: Int, zone: ZoneId = ZoneId.systemDefault()): Long =
        toLocalDate(dayKey).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun shiftDays(dayKey: Int, deltaDays: Long): Int =
        fromLocalDate(toLocalDate(dayKey).plusDays(deltaDays))

    fun formatDisplay(dayKey: Int, locale: Locale = Locale.getDefault()): String {
        val date = toLocalDate(dayKey)
        val today = LocalDate.now()
        val pattern = if (locale.language == "zh") "M月d日 E" else "MMM d, EEE"
        val base = date.format(DateTimeFormatter.ofPattern(pattern, locale))
        return when (date) {
            today -> if (locale.language == "zh") "今天 · $base" else "Today · $base"
            today.minusDays(1) -> if (locale.language == "zh") "昨天 · $base" else "Yesterday · $base"
            else -> base
        }
    }

    fun formatShort(dayKey: Int): String {
        val date = toLocalDate(dayKey)
        return String.format(Locale.US, "%d月%d日", date.monthValue, date.dayOfMonth)
    }
}

object BatteryConst {
    const val STATUS_UNKNOWN = 0
    const val STATUS_CHARGING = 1
    const val STATUS_DISCHARGING = 2
    const val STATUS_FULL = 3
    const val STATUS_NOT_CHARGING = 4

    const val CYCLE_CHARGING = 1
    const val CYCLE_DISCHARGING = 2

    const val SOURCE_STANDARD = 1
    const val SOURCE_BATTERYSTATS = 2
    const val SOURCE_RUST_DAEMON = 3

    fun isChargingLike(status: Int): Boolean =
        status == STATUS_CHARGING || status == STATUS_FULL
}

data class AppSession(
    val packageName: String,
    val startMs: Long,
    val endMs: Long,
    val dayKey: Int,
    val source: Int = BatteryConst.SOURCE_STANDARD
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class DailyAppStat(
    val dayKey: Int,
    val packageName: String,
    val foregroundMs: Long,
    val launchCount: Int,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val wakeupCount: Int = 0,
    val estPowerMah: Double = 0.0
)

data class DailyDeviceSummary(
    val dayKey: Int,
    val screenOnMs: Long = 0L,
    val unlockCount: Int = 0,
    val totalChargedPct: Int = 0,
    val totalDrainedPct: Int = 0
)

data class BatteryCycle(
    val id: Long = 0L,
    val cycleType: Int, // 1=Charging, 2=Discharging
    val startMs: Long,
    val endMs: Long?,
    val startLevel: Int,
    val endLevel: Int?,
    val screenOnMs: Long = 0L,
    val avgPowerMw: Int? = null,
    val peakTempDc: Int? = null
) {
    val isCharging: Boolean get() = cycleType == BatteryConst.CYCLE_CHARGING
}

data class BatterySample(
    val tsMs: Long,
    val dayKey: Int,
    val cycleId: Long? = null,
    val level: Int,
    val status: Int,
    val screenOn: Boolean,
    val currentUa: Int? = null,
    val voltageMv: Int? = null,
    val tempDc: Int? = null,
    val source: Int = BatteryConst.SOURCE_STANDARD
) {
    /** Instantaneous power in milliwatts (mW), positive when charging, negative when discharging. */
    val powerMw: Int?
        get() {
            val i = currentUa ?: return null
            val v = voltageMv ?: return null
            if (v <= 0) return null
            return ((i.toLong() * v.toLong()) / 1_000_000L).toInt()
        }
}

data class BatteryRateBucket(
    val mode: Int,
    val bucket: Int,
    val secPerPct: Double,
    val avgPowerMw: Double = 0.0,
    val weight: Double = 0.0,
    val updatedMs: Long = 0L
)

data class BatteryEtaSnapshot(
    val id: Long = 0L,
    val tsMs: Long,
    val mode: Int, // 1=charge_to_100, 2=discharge_to_20
    val startLevel: Int,
    val targetLevel: Int,
    val predictedMs: Long,
    val powerMw: Int? = null,
    val resolved: Int = 0, // 0=open, 1=calibrated, 2=expired/discarded
    val actualMs: Long? = null,
    val errorRatio: Double? = null
)

enum class BatteryEtaMode {
    CHARGE_TO_100,
    DISCHARGE_TO_20,
    ALREADY_FULL,
    BELOW_20
}

enum class CalibrationConfidence {
    LEARNING,
    CALIBRATING,
    CALIBRATED
}

data class BatteryEtaEstimate(
    val mode: BatteryEtaMode,
    val currentLevel: Int,
    val targetLevel: Int,
    val remainingMs: Long?,
    val estimatedAtMs: Long?,
    val ratePerHourPct: Double?,
    val secPerPct: Double?,
    val learnedSamples: Int,
    val verifiedPredictions: Int,
    val accuracyPct: Int?,
    val biasFactor: Double,
    val effectiveCapacityMah: Int,
    val screenOnDrainPctPerHour: Double?,
    val standbyDrainPctPerHour: Double?,
    val confidence: CalibrationConfidence
)

data class TodoItem(
    val id: Long,
    val title: String,
    val targetDay: Int,
    val originDay: Int,
    val isDone: Boolean,
    val sortOrder: Int,
    val createdMs: Long,
    val completedMs: Long?,
    val rolloverEnabled: Boolean,
    val rolledOutToDay: Int? = null
)

data class DayDashboardData(
    val dayKey: Int,
    val summary: DailyDeviceSummary,
    val yesterdaySummary: DailyDeviceSummary? = null,
    val hourlyUsageMs: LongArray, // length 24
    val topApps: List<DailyAppStat>,
    val sessionsByPackage: Map<String, List<AppSession>>,
    val dayBatterySamples: List<BatterySample>,
    val recentCycles: List<BatteryCycle>,
    val todos: List<TodoItem>,
    val cachedAppLabels: Map<String, String> = emptyMap(),
    val batteryEta: BatteryEtaEstimate? = null
)
