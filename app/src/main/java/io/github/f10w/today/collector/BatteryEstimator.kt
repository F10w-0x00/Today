package io.github.f10w.today.collector

import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatteryEtaEstimate
import io.github.f10w.today.data.BatteryEtaMode
import io.github.f10w.today.data.BatteryEtaSnapshot
import io.github.f10w.today.data.BatteryRateBucket
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.CalibrationConfidence
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure-Kotlin, 100% offline, self-calibrating battery ETA engine built into Today.
 *
 * Capabilities:
 * 1. Learns per-10%-SOC charging curves (capturing real Li-ion CC-CV tapering near 80–100%).
 * 2. Learns mixed, screen-on, standby, and per-SOC discharging curves.
 * 3. Learns device-specific effective battery energy (mWh) from real power * dt / dSOC segments
 *    so instantaneous charger wattage immediately scales to accurate ETA even on new chargers.
 * 4. Runs closed-loop prediction verification: compares recorded past predictions against actual
 *    arrival at 100% / 20% (or significant partial progress >= 5%) and continuously adjusts
 *    charging & discharging bias correction factors and observed accuracy.
 */
object BatteryEstimator {

    const val MODE_CHARGE_BAND = 1
    const val MODE_DISCHARGE = 2
    const val MODE_CALIBRATION = 3

    const val SNAP_MODE_CHARGE_100 = 1
    const val SNAP_MODE_DISCHARGE_20 = 2

    const val DISCHARGE_BUCKET_MIXED = 0
    const val DISCHARGE_BUCKET_SCREEN_ON = 1
    const val DISCHARGE_BUCKET_STANDBY = 2
    const val DISCHARGE_SOC_OFFSET = 10 // 10..19 -> 0-9% .. 90-99%

    const val CAL_BUCKET_ENERGY_MWH = 0
    const val CAL_BUCKET_CHARGE_BIAS = 1
    const val CAL_BUCKET_DISCHARGE_BIAS = 2
    const val CAL_BUCKET_SCREEN_DUTY = 3

    const val TARGET_CHARGE_LEVEL = 100
    const val TARGET_DISCHARGE_LEVEL = 20

    private const val DEFAULT_ENERGY_MWH = 18_500.0 // ~4800-5000 mAh @ 3.85V
    private const val NOMINAL_CELL_V = 3.85
    private const val CHARGE_EFFICIENCY = 0.88
    private const val DEFAULT_SCREEN_DUTY = 0.30

    // Default CC-CV prior seconds per +1% charge across 10% SOC bands (0-9% .. 90-99%)
    // Represents a typical ~20W fast charger (~55 min 0->100%) before device-specific learning.
    private val DEFAULT_CHARGE_SEC_PER_PCT = doubleArrayOf(
        42.0, // 0-9%
        40.0, // 10-19%
        40.0, // 20-29%
        42.0, // 30-39%
        45.0, // 40-49%
        48.0, // 50-59%
        55.0, // 60-69%
        68.0, // 70-79%
        95.0, // 80-89%
        165.0 // 90-99% (CV trickle)
    )

    // Relative CC-CV taper multiplier relative to mid-SOC constant-current speed
    private val CHARGE_TAPER_SHAPE = doubleArrayOf(
        1.00, 0.96, 0.96, 0.98, 1.00, 1.04, 1.12, 1.32, 1.75, 2.85
    )

    private const val DEFAULT_DISCHARGE_MIXED_SEC_PER_PCT = 540.0   // ~6.7%/h mixed (~12h 100->20)
    private const val DEFAULT_DISCHARGE_SCREEN_ON_SEC_PER_PCT = 320.0 // ~11.2%/h active screen-on
    private const val DEFAULT_DISCHARGE_STANDBY_SEC_PER_PCT = 2700.0  // ~1.3%/h standby

    private const val MAX_CHARGE_GAP_MS = 45L * 60L * 1000L
    private const val MAX_DISCHARGE_GAP_MS = 6L * 3600L * 1000L

    data class CalibrationOutput(
        val updatedBuckets: List<BatteryRateBucket>,
        val resolvedSnapshots: List<BatteryEtaSnapshot>
    )

    private data class LevelSegment(
        val isCharging: Boolean,
        val startLevel: Int,
        val endLevel: Int,
        val startMs: Long,
        val endMs: Long,
        val avgAbsPowerMw: Double?,
        val screenOnFraction: Double
    )

    /**
     * Ingests chronologically ordered [samples], updates EWMA per-SOC rate buckets & effective
     * battery energy, and verifies open [openSnapshots] to calibrate bias correction factors.
     */
    fun learnAndCalibrate(
        existingBuckets: List<BatteryRateBucket>,
        samples: List<BatterySample>,
        openSnapshots: List<BatteryEtaSnapshot>,
        nowMs: Long = System.currentTimeMillis()
    ): CalibrationOutput {
        val bucketMap = HashMap<Pair<Int, Int>, BatteryRateBucket>(existingBuckets.size + 24)
        for (b in existingBuckets) {
            bucketMap[b.mode to b.bucket] = b
        }

        val sorted = samples.sortedBy { it.tsMs }
        if (sorted.size >= 2) {
            val segments = extractLevelSegments(sorted)
            for (seg in segments) {
                applySegmentToModel(bucketMap, seg)
            }
        }

        val resolved = ArrayList<BatteryEtaSnapshot>()
        if (openSnapshots.isNotEmpty() && sorted.isNotEmpty()) {
            val hitsByMode = HashMap<Int, Int>(2)
            for (snap in openSnapshots) {
                val priorHits = hitsByMode[snap.mode] ?: 0
                val damp = 1.0 / (priorHits + 1.0)
                val evaluated = evaluateSnapshot(snap, sorted, bucketMap, nowMs, damp)
                if (evaluated != null) {
                    resolved.add(evaluated)
                    if (evaluated.resolved == 1) {
                        hitsByMode[snap.mode] = priorHits + 1
                    }
                }
            }
        }

        return CalibrationOutput(
            updatedBuckets = bucketMap.values.sortedWith(compareBy({ it.mode }, { it.bucket })),
            resolvedSnapshots = resolved
        )
    }

    /**
     * Produces a real-time ETA to 100% (when charging) or 20% (when discharging), fusing:
     * - Persistent learned per-SOC curves + effective energy Wh + closed-loop bias factor
     * - Current cycle's real observed velocity (if >= 2% moved)
     * - Instantaneous power sensor reading (if available)
     */
    fun estimate(
        liveSample: BatterySample,
        currentCycleSamples: List<BatterySample>,
        buckets: List<BatteryRateBucket>,
        nowMs: Long = liveSample.tsMs
    ): BatteryEtaEstimate {
        val map = buckets.associateBy { it.mode to it.bucket }

        val energyMwh = getEnergyMwh(map)
        val effMah = (energyMwh / NOMINAL_CELL_V).roundToInt().coerceIn(1500, 12000)

        val screenOnBucket = map[MODE_DISCHARGE to DISCHARGE_BUCKET_SCREEN_ON]
        val standbyBucket = map[MODE_DISCHARGE to DISCHARGE_BUCKET_STANDBY]
        val screenOnRate = screenOnBucket?.takeIf { it.weight >= 1.0 }?.let { 3600.0 / it.secPerPct }
        val standbyRate = standbyBucket?.takeIf { it.weight >= 1.0 }?.let { 3600.0 / it.secPerPct }

        val isCharging = BatteryConst.isChargingLike(liveSample.status)
        val calKey = if (isCharging) CAL_BUCKET_CHARGE_BIAS else CAL_BUCKET_DISCHARGE_BIAS
        val calBucket = map[MODE_CALIBRATION to calKey]
        val biasFactor = (calBucket?.secPerPct ?: 1.0).coerceIn(0.55, 1.85)
        val verifiedCount = (calBucket?.weight ?: 0.0).roundToInt().coerceAtLeast(0)
        val accuracyPct = if (verifiedCount >= 1) {
            val relErr = (calBucket?.avgPowerMw ?: 0.15).coerceIn(0.01, 0.60)
            ((1.0 - relErr) * 100.0).roundToInt().coerceIn(45, 99)
        } else {
            null
        }

        val learnedSamples = countLearnedSamples(map, isCharging)
        val confidence = when {
            verifiedCount >= 3 || learnedSamples >= 18 -> CalibrationConfidence.CALIBRATED
            verifiedCount >= 1 || learnedSamples >= 5 -> CalibrationConfidence.CALIBRATING
            else -> CalibrationConfidence.LEARNING
        }

        // Terminal states
        if (isCharging && (liveSample.level >= TARGET_CHARGE_LEVEL || liveSample.status == BatteryConst.STATUS_FULL)) {
            return BatteryEtaEstimate(
                mode = BatteryEtaMode.ALREADY_FULL,
                currentLevel = liveSample.level,
                targetLevel = TARGET_CHARGE_LEVEL,
                remainingMs = null,
                estimatedAtMs = null,
                ratePerHourPct = null,
                secPerPct = null,
                learnedSamples = learnedSamples,
                verifiedPredictions = verifiedCount,
                accuracyPct = accuracyPct,
                biasFactor = biasFactor,
                effectiveCapacityMah = effMah,
                screenOnDrainPctPerHour = screenOnRate,
                standbyDrainPctPerHour = standbyRate,
                confidence = confidence
            )
        }

        if (!isCharging && liveSample.level <= TARGET_DISCHARGE_LEVEL) {
            return BatteryEtaEstimate(
                mode = BatteryEtaMode.BELOW_20,
                currentLevel = liveSample.level,
                targetLevel = TARGET_DISCHARGE_LEVEL,
                remainingMs = null,
                estimatedAtMs = null,
                ratePerHourPct = null,
                secPerPct = null,
                learnedSamples = learnedSamples,
                verifiedPredictions = verifiedCount,
                accuracyPct = accuracyPct,
                biasFactor = biasFactor,
                effectiveCapacityMah = effMah,
                screenOnDrainPctPerHour = screenOnRate,
                standbyDrainPctPerHour = standbyRate,
                confidence = confidence
            )
        }

        if (isCharging) {
            val remSec = estimateChargeRemainingSec(
                liveSample = liveSample,
                cycleSamples = currentCycleSamples,
                map = map,
                energyMwh = energyMwh,
                biasFactor = biasFactor
            )
            val clampedMs = (remSec * 1000.0).roundToLong().coerceIn(60_000L, 12L * 3600L * 1000L)
            val pctToGo = (TARGET_CHARGE_LEVEL - liveSample.level).coerceAtLeast(1)
            val avgSecPerPct = (clampedMs / 1000.0) / pctToGo
            val pctPerHour = 3600.0 / avgSecPerPct
            return BatteryEtaEstimate(
                mode = BatteryEtaMode.CHARGE_TO_100,
                currentLevel = liveSample.level,
                targetLevel = TARGET_CHARGE_LEVEL,
                remainingMs = clampedMs,
                estimatedAtMs = nowMs + clampedMs,
                ratePerHourPct = pctPerHour,
                secPerPct = avgSecPerPct,
                learnedSamples = learnedSamples,
                verifiedPredictions = verifiedCount,
                accuracyPct = accuracyPct,
                biasFactor = biasFactor,
                effectiveCapacityMah = effMah,
                screenOnDrainPctPerHour = screenOnRate,
                standbyDrainPctPerHour = standbyRate,
                confidence = confidence
            )
        } else {
            val remSec = estimateDischargeRemainingSec(
                liveSample = liveSample,
                cycleSamples = currentCycleSamples,
                map = map,
                energyMwh = energyMwh,
                biasFactor = biasFactor
            )
            val clampedMs = (remSec * 1000.0).roundToLong().coerceIn(5L * 60_000L, 72L * 3600L * 1000L)
            val pctToGo = (liveSample.level - TARGET_DISCHARGE_LEVEL).coerceAtLeast(1)
            val avgSecPerPct = (clampedMs / 1000.0) / pctToGo
            val pctPerHour = 3600.0 / avgSecPerPct
            return BatteryEtaEstimate(
                mode = BatteryEtaMode.DISCHARGE_TO_20,
                currentLevel = liveSample.level,
                targetLevel = TARGET_DISCHARGE_LEVEL,
                remainingMs = clampedMs,
                estimatedAtMs = nowMs + clampedMs,
                ratePerHourPct = pctPerHour,
                secPerPct = avgSecPerPct,
                learnedSamples = learnedSamples,
                verifiedPredictions = verifiedCount,
                accuracyPct = accuracyPct,
                biasFactor = biasFactor,
                effectiveCapacityMah = effMah,
                screenOnDrainPctPerHour = screenOnRate,
                standbyDrainPctPerHour = standbyRate,
                confidence = confidence
            )
        }
    }

    // -------------------------------------------------------------------------
    // Core Physics + Learned Curve Fusion
    // -------------------------------------------------------------------------

    private fun estimateChargeRemainingSec(
        liveSample: BatterySample,
        cycleSamples: List<BatterySample>,
        map: Map<Pair<Int, Int>, BatteryRateBucket>,
        energyMwh: Double,
        biasFactor: Double
    ): Double {
        val curLvl = liveSample.level.coerceIn(0, 99)

        // 1. Historical CC-CV curve total from curLvl -> 100
        var curveTotalSec = 0.0
        for (p in curLvl until TARGET_CHARGE_LEVEL) {
            curveTotalSec += learnedChargeSecForPct(map, p)
        }

        // 2. Live charging session scaling (handles different chargers: 67W fast vs 5W slow USB)
        val sameChargeRun = tailSameStateRun(cycleSamples, charging = true)
        var sessionAdaptedSec: Double? = null
        var sessionConfidence = 0.0
        if (sameChargeRun.size >= 2) {
            val first = sameChargeRun.first()
            val last = sameChargeRun.last()
            val gained = last.level - first.level
            val elapsedSec = (last.tsMs - first.tsMs) / 1000.0
            if (gained >= 2 && elapsedSec >= 90.0) {
                var expectedGainedSec = 0.0
                for (p in first.level until last.level.coerceAtMost(100)) {
                    expectedGainedSec += learnedChargeSecForPct(map, p)
                }
                if (expectedGainedSec > 10.0) {
                    val speedScale = (elapsedSec / expectedGainedSec).coerceIn(0.25, 4.5)
                    sessionAdaptedSec = curveTotalSec * speedScale
                    // Weight climbs smoothly from 0.45 (at +2%) to 0.78 (at +8% or more)
                    sessionConfidence = (0.35 + (gained.coerceAtMost(10) / 10.0) * 0.43).coerceIn(0.35, 0.78)
                }
            }
        }

        // 3. Instantaneous power physics estimate (crucial right after plugging in or in CV trickle)
        val livePowerMw = liveSample.powerMw?.takeIf { it > 400 }?.toDouble()
            ?: sameChargeRun.takeLast(3).mapNotNull { it.powerMw?.takeIf { p -> p > 400 }?.toDouble() }
                .takeIf { it.isNotEmpty() }?.average()

        var physicsSec: Double? = null
        if (livePowerMw != null && livePowerMw >= 500.0) {
            val curBand = (curLvl / 10).coerceIn(0, 9)
            val baseTaper = CHARGE_TAPER_SHAPE[curBand]
            // Seconds per 1% at current instantaneous charging power
            val secPerPctNow = ((energyMwh * 0.01) / (livePowerMw * CHARGE_EFFICIENCY) * 3600.0)
                .coerceIn(10.0, 900.0)
            var sum = 0.0
            for (p in curLvl until TARGET_CHARGE_LEVEL) {
                val b = (p / 10).coerceIn(0, 9)
                // Only apply additional tapering upward when moving into higher SOC bands
                val relTaper = (CHARGE_TAPER_SHAPE[b] / baseTaper).coerceAtLeast(1.0)
                sum += secPerPctNow * relTaper
            }
            physicsSec = sum
        }

        // 4. Fuse sources cleanly
        val fusedRaw = when {
            sessionAdaptedSec != null && physicsSec != null -> {
                // Both session trend & instantaneous power available
                val wSession = sessionConfidence * 0.70
                val wPhysics = 0.30
                val wPrior = (1.0 - wSession - wPhysics).coerceAtLeast(0.08)
                val wSum = wSession + wPhysics + wPrior
                (sessionAdaptedSec * wSession + physicsSec * wPhysics + curveTotalSec * wPrior) / wSum
            }
            sessionAdaptedSec != null -> {
                sessionAdaptedSec * sessionConfidence + curveTotalSec * (1.0 - sessionConfidence)
            }
            physicsSec != null -> {
                val learnedWeight = chargePriorMaturity(map)
                val wPhys = (0.72 - learnedWeight * 0.27).coerceIn(0.45, 0.72)
                physicsSec * wPhys + curveTotalSec * (1.0 - wPhys)
            }
            else -> curveTotalSec
        }

        return fusedRaw * biasFactor
    }

    private fun estimateDischargeRemainingSec(
        liveSample: BatterySample,
        cycleSamples: List<BatterySample>,
        map: Map<Pair<Int, Int>, BatteryRateBucket>,
        energyMwh: Double,
        biasFactor: Double
    ): Double {
        val curLvl = liveSample.level.coerceIn(21, 100)

        // 1. Learned mixed daily discharge rate (combining mixed bucket + screen-on/standby duty mix)
        val mixedSecPerPct = learnedMixedDischargeSecPerPct(map)
        var curveTotalSec = 0.0
        for (p in TARGET_DISCHARGE_LEVEL until curLvl) {
            val bandKey = MODE_DISCHARGE to (DISCHARGE_SOC_OFFSET + (p / 10).coerceIn(0, 9))
            val band = map[bandKey]
            val pctSec = if (band != null && band.weight >= 2.0) {
                val w = (band.weight / (band.weight + 4.0)).coerceIn(0.20, 0.65)
                band.secPerPct * w + mixedSecPerPct * (1.0 - w)
            } else {
                mixedSecPerPct
            }
            curveTotalSec += pctSec
        }

        // 2. Current discharge cycle observed velocity (adapts automatically to heavy vs light days)
        val sameDischargeRun = tailSameStateRun(cycleSamples, charging = false)
        var sessionAdaptedSec: Double? = null
        var sessionConfidence = 0.0
        if (sameDischargeRun.size >= 2) {
            val first = sameDischargeRun.first()
            val last = sameDischargeRun.last()
            val dropped = first.level - last.level
            val elapsedSec = (last.tsMs - first.tsMs) / 1000.0
            if (dropped >= 2 && elapsedSec >= 10.0 * 60.0) {
                val observedSecPerPct = (elapsedSec / dropped).coerceIn(90.0, 9000.0)
                val ratio = (observedSecPerPct / mixedSecPerPct).coerceIn(0.30, 3.2)
                sessionAdaptedSec = curveTotalSec * ratio
                // Weight grows smoothly with both drop % and elapsed hours
                val dropFactor = (dropped.coerceAtMost(15) / 15.0)
                val timeFactor = (elapsedSec / 7200.0).coerceIn(0.2, 1.0)
                sessionConfidence = (0.20 + 0.45 * dropFactor * timeFactor).coerceIn(0.20, 0.65)
            }
        }

        // 3. Mild live-power hint only if no cycle trend yet and user has valid discharge wattage
        val liveDrainMw = liveSample.powerMw?.takeIf { it < -200 }?.let { abs(it).toDouble() }
        var physicsMixedSec: Double? = null
        if (liveDrainMw != null && sessionAdaptedSec == null) {
            // Instantaneous power while looking at screen represents active draw; blend with standby duty
            val duty = getScreenDuty(map)
            val standbyMw = (energyMwh * 0.01) / (learnedStandbySecPerPct(map) / 3600.0)
            val blendedMw = (liveDrainMw * duty + standbyMw * (1.0 - duty)).coerceAtLeast(180.0)
            val secPerPct = ((energyMwh * 0.01) / blendedMw * 3600.0).coerceIn(120.0, 7200.0)
            physicsMixedSec = secPerPct * (curLvl - TARGET_DISCHARGE_LEVEL)
        }

        val fusedRaw = when {
            sessionAdaptedSec != null -> {
                sessionAdaptedSec * sessionConfidence + curveTotalSec * (1.0 - sessionConfidence)
            }
            physicsMixedSec != null -> {
                val maturity = dischargePriorMaturity(map)
                val wPhys = (0.40 - maturity * 0.22).coerceIn(0.18, 0.40)
                physicsMixedSec * wPhys + curveTotalSec * (1.0 - wPhys)
            }
            else -> curveTotalSec
        }

        return fusedRaw * biasFactor
    }

    // -------------------------------------------------------------------------
    // Segment Extraction & EWMA Learning
    // -------------------------------------------------------------------------

    private fun extractLevelSegments(sorted: List<BatterySample>): List<LevelSegment> {
        val out = ArrayList<LevelSegment>()
        if (sorted.size < 2) return out

        var anchor = sorted[0]
        var anchorCharging = BatteryConst.isChargingLike(anchor.status)
        var lastPt = anchor
        var powerSum = 0.0
        var powerCnt = 0
        var screenOnMs = 0L
        var totalDtMs = 0L

        fun resetAnchor(pt: BatterySample, charging: Boolean) {
            anchor = pt
            anchorCharging = charging
            lastPt = pt
            powerSum = 0.0
            powerCnt = 0
            screenOnMs = 0L
            totalDtMs = 0L
            pt.powerMw?.let { mw ->
                if (abs(mw) >= 150) {
                    powerSum += abs(mw).toDouble()
                    powerCnt++
                }
            }
        }
        resetAnchor(anchor, anchorCharging)

        for (i in 1 until sorted.size) {
            val pt = sorted[i]
            val ptCharging = if (pt.status == BatteryConst.STATUS_UNKNOWN) {
                anchorCharging
            } else {
                BatteryConst.isChargingLike(pt.status)
            }
            val stepDt = pt.tsMs - lastPt.tsMs
            val maxGap = if (anchorCharging) MAX_CHARGE_GAP_MS else MAX_DISCHARGE_GAP_MS

            if (stepDt <= 0L || stepDt > maxGap || ptCharging != anchorCharging) {
                resetAnchor(pt, ptCharging)
                continue
            }

            totalDtMs += stepDt
            if (lastPt.screenOn && pt.screenOn) {
                screenOnMs += stepDt
            } else if (lastPt.screenOn || pt.screenOn) {
                screenOnMs += stepDt / 2L
            }
            pt.powerMw?.let { mw ->
                if (abs(mw) >= 150) {
                    powerSum += abs(mw).toDouble()
                    powerCnt++
                }
            }

            val levelDiff = pt.level - anchor.level
            val validMove = if (anchorCharging) levelDiff > 0 else levelDiff < 0
            val oppositeMove = if (anchorCharging) levelDiff < 0 else levelDiff > 0

            if (validMove) {
                val avgPwr = if (powerCnt > 0) powerSum / powerCnt else null
                val onFrac = if (totalDtMs > 0L) (screenOnMs.toDouble() / totalDtMs.toDouble()).coerceIn(0.0, 1.0) else 0.5
                out.add(
                    LevelSegment(
                        isCharging = anchorCharging,
                        startLevel = anchor.level,
                        endLevel = pt.level,
                        startMs = anchor.tsMs,
                        endMs = pt.tsMs,
                        avgAbsPowerMw = avgPwr,
                        screenOnFraction = onFrac
                    )
                )
                resetAnchor(pt, ptCharging)
            } else if (oppositeMove) {
                // E.g. phone discharging slightly while on weak USB charger -> reset cleanly
                resetAnchor(pt, ptCharging)
            } else {
                lastPt = pt
            }
        }
        return out
    }

    private fun applySegmentToModel(
        map: MutableMap<Pair<Int, Int>, BatteryRateBucket>,
        seg: LevelSegment
    ) {
        val dtSec = (seg.endMs - seg.startMs) / 1000.0
        val delta = abs(seg.endLevel - seg.startLevel)
        if (delta <= 0 || dtSec <= 5.0) return
        val secPerPct = dtSec / delta

        if (seg.isCharging) {
            if (secPerPct !in 8.0..900.0) return
            // Update each 10% SOC band traversed by this charging segment
            val lo = seg.startLevel.coerceIn(0, 99)
            val hi = (seg.endLevel - 1).coerceIn(lo, 99)
            val bandCounts = IntArray(10)
            for (p in lo..hi) {
                bandCounts[p / 10]++
            }
            for (b in 0..9) {
                if (bandCounts[b] <= 0) continue
                val key = MODE_CHARGE_BAND to b
                val prev = map[key]
                val wPrev = prev?.weight ?: 0.0
                val stepWeight = (bandCounts[b].toDouble() / delta.toDouble()).coerceIn(0.25, 1.0)
                val alpha = (0.12 + 0.30 / (wPrev + 1.0)).coerceIn(0.12, 0.42) * stepWeight
                val prevSec = prev?.secPerPct ?: DEFAULT_CHARGE_SEC_PER_PCT[b]
                val newSec = prevSec * (1.0 - alpha) + secPerPct * alpha
                val newPwr = if (seg.avgAbsPowerMw != null) {
                    val prevPwr = prev?.avgPowerMw?.takeIf { it > 0.0 } ?: seg.avgAbsPowerMw
                    prevPwr * (1.0 - alpha) + seg.avgAbsPowerMw * alpha
                } else {
                    prev?.avgPowerMw ?: 0.0
                }
                map[key] = BatteryRateBucket(
                    mode = MODE_CHARGE_BAND,
                    bucket = b,
                    secPerPct = newSec,
                    avgPowerMw = newPwr,
                    weight = (wPrev + stepWeight).coerceAtMost(200.0),
                    updatedMs = seg.endMs
                )
            }

            // Learn effective battery energy (mWh) when charging wattage is clean
            if (seg.avgAbsPowerMw != null && seg.avgAbsPowerMw >= 1500.0 && (delta >= 2 || dtSec >= 25.0)) {
                val impliedMwh = (seg.avgAbsPowerMw * CHARGE_EFFICIENCY) * (dtSec / 3600.0) / (delta / 100.0)
                updateEnergyEstimate(map, impliedMwh, seg.endMs, alphaMax = 0.14)
            }
        } else {
            if (secPerPct !in 35.0..18_000.0) return

            // 1. Mixed overall discharge rate
            updateDischargeBucket(map, DISCHARGE_BUCKET_MIXED, secPerPct, seg.avgAbsPowerMw, seg.endMs, DEFAULT_DISCHARGE_MIXED_SEC_PER_PCT)

            // 2. Active screen-on vs standby separation
            if (seg.screenOnFraction >= 0.75) {
                updateDischargeBucket(map, DISCHARGE_BUCKET_SCREEN_ON, secPerPct, seg.avgAbsPowerMw, seg.endMs, DEFAULT_DISCHARGE_SCREEN_ON_SEC_PER_PCT)
            } else if (seg.screenOnFraction <= 0.20) {
                updateDischargeBucket(map, DISCHARGE_BUCKET_STANDBY, secPerPct, seg.avgAbsPowerMw, seg.endMs, DEFAULT_DISCHARGE_STANDBY_SEC_PER_PCT)
            }

            // 3. Per-SOC discharge band
            val hi = (seg.startLevel - 1).coerceIn(0, 99)
            val lo = seg.endLevel.coerceIn(0, hi)
            val midBand = (((lo + hi) / 2) / 10).coerceIn(0, 9)
            updateDischargeBucket(
                map,
                DISCHARGE_SOC_OFFSET + midBand,
                secPerPct,
                seg.avgAbsPowerMw,
                seg.endMs,
                DEFAULT_DISCHARGE_MIXED_SEC_PER_PCT
            )

            // 4. User screen-on duty fraction
            val dutyKey = MODE_CALIBRATION to CAL_BUCKET_SCREEN_DUTY
            val prevDuty = map[dutyKey]
            val wDuty = prevDuty?.weight ?: 0.0
            val alphaDuty = (0.08 + 0.18 / (wDuty + 1.0)).coerceIn(0.08, 0.26)
            val newDuty = ((prevDuty?.secPerPct ?: DEFAULT_SCREEN_DUTY) * (1.0 - alphaDuty) + seg.screenOnFraction * alphaDuty)
                .coerceIn(0.08, 0.85)
            map[dutyKey] = BatteryRateBucket(
                mode = MODE_CALIBRATION,
                bucket = CAL_BUCKET_SCREEN_DUTY,
                secPerPct = newDuty,
                avgPowerMw = 0.0,
                weight = (wDuty + 1.0).coerceAtMost(200.0),
                updatedMs = seg.endMs
            )

            // 5. Learn effective battery energy (mWh) from clean discharge wattage
            if (seg.avgAbsPowerMw != null && seg.avgAbsPowerMw >= 350.0 && delta >= 2) {
                val impliedMwh = seg.avgAbsPowerMw * (dtSec / 3600.0) / (delta / 100.0)
                updateEnergyEstimate(map, impliedMwh, seg.endMs, alphaMax = 0.10)
            }
        }
    }

    private fun updateDischargeBucket(
        map: MutableMap<Pair<Int, Int>, BatteryRateBucket>,
        bucket: Int,
        secPerPct: Double,
        avgPowerMw: Double?,
        tsMs: Long,
        defaultPrior: Double
    ) {
        val key = MODE_DISCHARGE to bucket
        val prev = map[key]
        val wPrev = prev?.weight ?: 0.0
        val alpha = (0.10 + 0.28 / (wPrev + 1.0)).coerceIn(0.10, 0.38)
        val prevSec = prev?.secPerPct ?: defaultPrior
        val newSec = prevSec * (1.0 - alpha) + secPerPct * alpha
        val newPwr = if (avgPowerMw != null) {
            val prevPwr = prev?.avgPowerMw?.takeIf { it > 0.0 } ?: avgPowerMw
            prevPwr * (1.0 - alpha) + avgPowerMw * alpha
        } else {
            prev?.avgPowerMw ?: 0.0
        }
        map[key] = BatteryRateBucket(
            mode = MODE_DISCHARGE,
            bucket = bucket,
            secPerPct = newSec,
            avgPowerMw = newPwr,
            weight = (wPrev + 1.0).coerceAtMost(200.0),
            updatedMs = tsMs
        )
    }

    private fun updateEnergyEstimate(
        map: MutableMap<Pair<Int, Int>, BatteryRateBucket>,
        impliedMwh: Double,
        tsMs: Long,
        alphaMax: Double
    ) {
        if (impliedMwh !in 5_000.0..45_000.0) return
        val key = MODE_CALIBRATION to CAL_BUCKET_ENERGY_MWH
        val prev = map[key]
        val wPrev = prev?.weight ?: 0.0
        val alpha = (0.06 + (alphaMax - 0.06) / (wPrev + 1.0)).coerceIn(0.06, alphaMax)
        val prevVal = prev?.secPerPct ?: DEFAULT_ENERGY_MWH
        val nextVal = (prevVal * (1.0 - alpha) + impliedMwh * alpha).coerceIn(6_000.0, 42_000.0)
        map[key] = BatteryRateBucket(
            mode = MODE_CALIBRATION,
            bucket = CAL_BUCKET_ENERGY_MWH,
            secPerPct = nextVal,
            avgPowerMw = 0.0,
            weight = (wPrev + 1.0).coerceAtMost(200.0),
            updatedMs = tsMs
        )
    }

    // -------------------------------------------------------------------------
    // Closed-Loop Prediction Verification & Self-Correction
    // -------------------------------------------------------------------------

    private fun evaluateSnapshot(
        snap: BatteryEtaSnapshot,
        sortedSamples: List<BatterySample>,
        map: MutableMap<Pair<Int, Int>, BatteryRateBucket>,
        nowMs: Long,
        batchDamp: Double = 1.0
    ): BatteryEtaSnapshot? {
        val expectCharging = snap.mode == SNAP_MODE_CHARGE_100
        val maxGap = if (expectCharging) MAX_CHARGE_GAP_MS else MAX_DISCHARGE_GAP_MS
        val after = sortedSamples.filter { it.tsMs > snap.tsMs }

        // Expire abandoned snapshots older than 72h
        if (nowMs - snap.tsMs > 72L * 3600L * 1000L && after.isEmpty()) {
            return snap.copy(resolved = 2)
        }
        if (after.isEmpty()) return null

        var lastValid: BatterySample? = null
        var prevTs = snap.tsMs

        for (pt in after) {
            val ptCharging = if (pt.status == BatteryConst.STATUS_UNKNOWN) {
                expectCharging
            } else {
                BatteryConst.isChargingLike(pt.status)
            }
            val gap = pt.tsMs - prevTs

            if (ptCharging != expectCharging || gap > maxGap) {
                // Continuous session ended before target was hit -> check if partial progress >= 5%
                val endPt = lastValid
                if (endPt != null) {
                    val moved = if (expectCharging) endPt.level - snap.startLevel else snap.startLevel - endPt.level
                    val totalGoal = abs(snap.targetLevel - snap.startLevel).coerceAtLeast(1)
                    val actualSubMs = endPt.tsMs - snap.tsMs
                    if (moved >= 5 && actualSubMs >= 3L * 60L * 1000L) {
                        val expectedSubFrac = computeSubJourneyFraction(
                            isCharging = expectCharging,
                            startLevel = snap.startLevel,
                            reachedLevel = endPt.level,
                            targetLevel = snap.targetLevel,
                            map = map
                        )
                        val expectedSubMs = (snap.predictedMs * expectedSubFrac).coerceAtLeast(60_000.0)
                        val ratio = (actualSubMs / expectedSubMs).coerceIn(0.45, 2.2)
                        applyBiasFeedback(
                            map = map,
                            isCharging = expectCharging,
                            ratio = ratio,
                            stepAlpha = 0.14 * batchDamp,
                            weightInc = 0.5 * batchDamp,
                            tsMs = endPt.tsMs
                        )
                        return snap.copy(
                            resolved = 1,
                            actualMs = actualSubMs,
                            errorRatio = ratio
                        )
                    }
                }
                return snap.copy(resolved = 2)
            }

            prevTs = pt.tsMs
            lastValid = pt

            // Check full target arrival!
            val reachedTarget = if (expectCharging) {
                pt.level >= snap.targetLevel || pt.status == BatteryConst.STATUS_FULL
            } else {
                pt.level <= snap.targetLevel
            }
            if (reachedTarget) {
                val actualMs = (pt.tsMs - snap.tsMs).coerceAtLeast(60_000L)
                val ratio = (actualMs.toDouble() / snap.predictedMs.coerceAtLeast(60_000L).toDouble())
                    .coerceIn(0.45, 2.2)
                applyBiasFeedback(
                    map = map,
                    isCharging = expectCharging,
                    ratio = ratio,
                    stepAlpha = 0.24 * batchDamp,
                    weightInc = 1.0 * batchDamp,
                    tsMs = pt.tsMs
                )
                return snap.copy(
                    resolved = 1,
                    actualMs = actualMs,
                    errorRatio = ratio
                )
            }
        }

        // Still in progress; expire only if impossibly stale (> 72h)
        return if (nowMs - snap.tsMs > 72L * 3600L * 1000L) snap.copy(resolved = 2) else null
    }

    private fun computeSubJourneyFraction(
        isCharging: Boolean,
        startLevel: Int,
        reachedLevel: Int,
        targetLevel: Int,
        map: Map<Pair<Int, Int>, BatteryRateBucket>
    ): Double {
        if (!isCharging) {
            val total = (startLevel - targetLevel).coerceAtLeast(1).toDouble()
            val done = (startLevel - reachedLevel).coerceIn(1, startLevel - targetLevel).toDouble()
            return (done / total).coerceIn(0.05, 1.0)
        }
        var totalCost = 0.0
        var subCost = 0.0
        val clampedReach = reachedLevel.coerceIn(startLevel + 1, targetLevel)
        for (p in startLevel until targetLevel) {
            val c = learnedChargeSecForPct(map, p)
            totalCost += c
            if (p < clampedReach) subCost += c
        }
        return if (totalCost > 0.0) (subCost / totalCost).coerceIn(0.05, 1.0) else 0.5
    }

    private fun applyBiasFeedback(
        map: MutableMap<Pair<Int, Int>, BatteryRateBucket>,
        isCharging: Boolean,
        ratio: Double,
        stepAlpha: Double,
        weightInc: Double,
        tsMs: Long
    ) {
        val bucketId = if (isCharging) CAL_BUCKET_CHARGE_BIAS else CAL_BUCKET_DISCHARGE_BIAS
        val key = MODE_CALIBRATION to bucketId
        val prev = map[key]
        val oldBias = (prev?.secPerPct ?: 1.0).coerceIn(0.55, 1.85)
        val idealBias = (oldBias * ratio).coerceIn(0.55, 1.85)
        val newBias = (oldBias * (1.0 - stepAlpha) + idealBias * stepAlpha).coerceIn(0.55, 1.85)

        val relErr = abs(1.0 - ratio).coerceIn(0.0, 1.0)
        val prevCount = prev?.weight ?: 0.0
        val newErr = if (prevCount <= 0.0) {
            relErr
        } else {
            val prevErr = prev?.avgPowerMw ?: relErr
            prevErr * 0.72 + relErr * 0.28
        }

        map[key] = BatteryRateBucket(
            mode = MODE_CALIBRATION,
            bucket = bucketId,
            secPerPct = newBias,
            avgPowerMw = newErr,
            weight = (prevCount + weightInc).coerceAtMost(500.0),
            updatedMs = tsMs
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun learnedChargeSecForPct(map: Map<Pair<Int, Int>, BatteryRateBucket>, level: Int): Double {
        val b = (level / 10).coerceIn(0, 9)
        val bucket = map[MODE_CHARGE_BAND to b]
        if (bucket != null && bucket.weight >= 0.5) {
            val w = (bucket.weight / (bucket.weight + 1.5)).coerceIn(0.25, 0.92)
            return bucket.secPerPct * w + DEFAULT_CHARGE_SEC_PER_PCT[b] * (1.0 - w)
        }
        // If this exact band hasn't been seen yet, scale default shape using any neighbor bands we DID learn
        var scaleNum = 0.0
        var scaleDen = 0.0
        for (other in 0..9) {
            val ob = map[MODE_CHARGE_BAND to other] ?: continue
            if (ob.weight < 0.5) continue
            scaleNum += (ob.secPerPct / DEFAULT_CHARGE_SEC_PER_PCT[other]) * ob.weight
            scaleDen += ob.weight
        }
        val inferredScale = if (scaleDen > 0.0) (scaleNum / scaleDen).coerceIn(0.35, 3.0) else 1.0
        return DEFAULT_CHARGE_SEC_PER_PCT[b] * inferredScale
    }

    private fun learnedStandbySecPerPct(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        val b = map[MODE_DISCHARGE to DISCHARGE_BUCKET_STANDBY]
        if (b == null || b.weight < 0.5) return DEFAULT_DISCHARGE_STANDBY_SEC_PER_PCT
        val w = (b.weight / (b.weight + 2.0)).coerceIn(0.25, 0.90)
        return b.secPerPct * w + DEFAULT_DISCHARGE_STANDBY_SEC_PER_PCT * (1.0 - w)
    }

    private fun learnedMixedDischargeSecPerPct(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        val mixed = map[MODE_DISCHARGE to DISCHARGE_BUCKET_MIXED]
        val onB = map[MODE_DISCHARGE to DISCHARGE_BUCKET_SCREEN_ON]
        val offB = map[MODE_DISCHARGE to DISCHARGE_BUCKET_STANDBY]
        val duty = getScreenDuty(map)

        // Composite rate from learned screen-on & standby drain when both exist
        val compositeSec = if (onB != null && offB != null && onB.weight >= 1.0 && offB.weight >= 1.0) {
            val pctPerSec = duty * (1.0 / onB.secPerPct) + (1.0 - duty) * (1.0 / offB.secPerPct)
            (1.0 / pctPerSec).coerceIn(90.0, 9000.0)
        } else {
            null
        }

        val directSec = if (mixed != null && mixed.weight >= 0.5) {
            val w = (mixed.weight / (mixed.weight + 2.5)).coerceIn(0.25, 0.92)
            mixed.secPerPct * w + DEFAULT_DISCHARGE_MIXED_SEC_PER_PCT * (1.0 - w)
        } else {
            DEFAULT_DISCHARGE_MIXED_SEC_PER_PCT
        }

        return if (compositeSec != null) {
            directSec * 0.65 + compositeSec * 0.35
        } else {
            directSec
        }
    }

    private fun getEnergyMwh(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        val b = map[MODE_CALIBRATION to CAL_BUCKET_ENERGY_MWH]
        return b?.secPerPct?.coerceIn(6_000.0, 42_000.0) ?: DEFAULT_ENERGY_MWH
    }

    private fun getScreenDuty(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        val b = map[MODE_CALIBRATION to CAL_BUCKET_SCREEN_DUTY]
        return b?.secPerPct?.coerceIn(0.08, 0.85) ?: DEFAULT_SCREEN_DUTY
    }

    private fun chargePriorMaturity(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        var total = 0.0
        for (b in 0..9) total += map[MODE_CHARGE_BAND to b]?.weight ?: 0.0
        return (total / 25.0).coerceIn(0.0, 1.0)
    }

    private fun dischargePriorMaturity(map: Map<Pair<Int, Int>, BatteryRateBucket>): Double {
        val w = map[MODE_DISCHARGE to DISCHARGE_BUCKET_MIXED]?.weight ?: 0.0
        return (w / 25.0).coerceIn(0.0, 1.0)
    }

    private fun countLearnedSamples(map: Map<Pair<Int, Int>, BatteryRateBucket>, isCharging: Boolean): Int {
        var total = 0.0
        if (isCharging) {
            for (b in 0..9) total += map[MODE_CHARGE_BAND to b]?.weight ?: 0.0
        } else {
            total += map[MODE_DISCHARGE to DISCHARGE_BUCKET_MIXED]?.weight ?: 0.0
        }
        return total.roundToInt().coerceAtLeast(0)
    }

    private fun tailSameStateRun(samples: List<BatterySample>, charging: Boolean): List<BatterySample> {
        if (samples.isEmpty()) return emptyList()
        val sorted = samples.sortedBy { it.tsMs }
        val maxGap = if (charging) MAX_CHARGE_GAP_MS else MAX_DISCHARGE_GAP_MS
        val run = ArrayList<BatterySample>()
        for (i in sorted.lastIndex downTo 0) {
            val pt = sorted[i]
            val ptCharging = BatteryConst.isChargingLike(pt.status)
            if (pt.status != BatteryConst.STATUS_UNKNOWN && ptCharging != charging) break
            if (run.isNotEmpty() && (run.last().tsMs - pt.tsMs) > maxGap) break
            run.add(pt)
        }
        run.reverse()
        return run
    }
}
