package io.github.f10w.today

import io.github.f10w.today.collector.BatteryEstimator
import io.github.f10w.today.collector.BatteryNormalizer
import io.github.f10w.today.collector.BatteryStatsParser
import io.github.f10w.today.collector.RawUsageEvent
import io.github.f10w.today.collector.UsageCollector
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatteryEtaMode
import io.github.f10w.today.data.BatteryEtaSnapshot
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.privileged.RootShell
import io.github.f10w.today.privileged.TodayShellService
import io.github.f10w.today.ui.AppUsageAdapter
import io.github.f10w.today.ui.Formatters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.ZoneOffset

class TodayCoreUnitTest {

    @Test
    fun batteryNormalizerHandlesOemQuirksAndRustBinaryLog() {
        assertEquals(3_250_000, BatteryNormalizer.normalizeCurrentUa(-3_250_000, BatteryConst.STATUS_CHARGING))
        assertEquals(-420_000, BatteryNormalizer.normalizeCurrentUa(420, BatteryConst.STATUS_DISCHARGING))
        assertEquals(4215, BatteryNormalizer.normalizeVoltageMv(4_215_000))
        assertEquals(365, BatteryNormalizer.normalizeTempDc(36_500))

        // Construct an exact 32-byte Rust `todayd` record and verify Kotlin decode matches bit-for-bit
        val raw = ByteArray(32)
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        raw[0] = 0x54 // 'T'
        raw[1] = 0x44 // 'D'
        raw[2] = 1    // version
        // flags: screen_on=1 (bit0), status=Charging(1 << 1), plugged_ac (bit4), screen_known (bit7)
        raw[3] = (0x01 or (1 shl 1) or (1 shl 4) or (1 shl 7)).toByte()
        buf.putLong(4, 1_798_812_345_678L)
        raw[12] = 83
        raw[13] = 3
        buf.putShort(14, 382)
        buf.putInt(16, 4_850_000)
        buf.putInt(20, 4312)
        buf.putInt(24, 3_920_000)
        val crc = BatteryNormalizer.fnv1a32(raw, 0, 28)
        buf.putInt(28, crc)

        val decoded = BatteryNormalizer.decodeTodaydLog(raw)
        assertEquals(1, decoded.size)
        val s = decoded[0]
        assertEquals(1_798_812_345_678L, s.tsMs)
        assertEquals(83, s.level)
        assertEquals(BatteryConst.STATUS_CHARGING, s.status)
        assertTrue(s.screenOn)
        assertEquals(4_850_000, s.currentUa)
        assertEquals(4312, s.voltageMv)
        assertEquals(382, s.tempDc)
        assertEquals(20_913, s.powerMw) // 4.85A * 4.312V = 20.913W

        // Corrupt 1 byte -> must be rejected cleanly
        raw[12] = 84
        assertTrue(BatteryNormalizer.decodeTodaydLog(raw).isEmpty())
    }

    @Test
    fun usageCollectorSplitsSessionsAcrossMidnightAndCountsUnlocks() {
        val zone = ZoneOffset.UTC
        val t1 = LocalDateTime.of(2027, 1, 1, 23, 50, 0).toInstant(zone).toEpochMilli()
        val t2 = LocalDateTime.of(2027, 1, 2, 0, 15, 0).toInstant(zone).toEpochMilli()

        val events = listOf(
            RawUsageEvent("", UsageCollector.EV_SCREEN_ON, t1),
            RawUsageEvent("", UsageCollector.EV_KEYGUARD_HIDDEN, t1 + 1000),
            RawUsageEvent("com.example.reader", UsageCollector.EV_RESUMED, t1),
            RawUsageEvent("com.example.reader", UsageCollector.EV_PAUSED, t2),
            RawUsageEvent("", UsageCollector.EV_SCREEN_OFF, t2)
        )

        val parsed = UsageCollector.buildSessionsFromEvents(events, t2 + 10_000, zone)
        assertEquals(2, parsed.sessions.size)
        assertEquals(20270101, parsed.sessions[0].dayKey)
        assertEquals(10 * 60 * 1000L, parsed.sessions[0].durationMs)
        assertEquals(20270102, parsed.sessions[1].dayKey)
        assertEquals(15 * 60 * 1000L, parsed.sessions[1].durationMs)
        assertEquals(1, parsed.unlocksByDay[20270101])
        assertEquals(10 * 60 * 1000L, parsed.screenOnMsByDay[20270101])
        assertEquals(15 * 60 * 1000L, parsed.screenOnMsByDay[20270102])
    }

    @Test
    fun batteryStatsParserExtractsCheckinAndHistory() {
        val sampleDump = """
            9,10210,l,uid,10210,com.example.chat
            9,10210,l,pwi,uid,48.5
            9,10210,l,wua,com.example.chat.PING,12
            ${TodayShellService.HISTORY_SEPARATOR}
            0 (2) RESET:TIME: 2027-01-01-08-00-00
            0 (2) 090 status=discharging volt=4150 temp=310 +screen
            +10m0s0ms (1) 089 -screen
            +1h0m0s0ms (1) 088 status=charging volt=4250 temp=360
        """.trimIndent()

        val res = BatteryStatsParser.parseCombined(sampleDump, ZoneOffset.UTC)
        assertEquals(12, res.wakeupsByPkg["com.example.chat"])
        assertEquals(48.5, res.powerMahByPkg["com.example.chat"] ?: 0.0, 0.01)
        assertEquals(3, res.samples.size)
        assertEquals(90, res.samples[0].level)
        assertTrue(res.samples[0].screenOn)
        assertEquals(89, res.samples[1].level)
        assertEquals(false, res.samples[1].screenOn)
        assertEquals(BatteryConst.STATUS_CHARGING, res.samples[2].status)
        assertEquals(20270101, DayKey.fromEpochMs(res.samples[2].tsMs, ZoneOffset.UTC))
    }

    @Test
    fun formattersProduceEverydayReadableStrings() {
        assertEquals("0 分钟", Formatters.formatDuration(0L))
        assertEquals("45秒", Formatters.formatDuration(45_000L))
        assertEquals("46分钟", Formatters.formatDuration(46 * 60_000L))
        assertEquals("2小时", Formatters.formatDuration(120 * 60_000L))
        assertEquals("7小时22分", Formatters.formatDuration((7 * 60 + 22) * 60_000L))

        assertEquals("充电 28.4W", Formatters.formatPowerFriendly(28_400))
        assertEquals("耗电 1.9W", Formatters.formatPowerFriendly(-1_900))
        assertNull(Formatters.formatPowerFriendly(20))
        assertEquals("29.0℃", Formatters.formatTempC(290))
    }

    @Test
    fun rootIdentityAndUninstalledPackageFallbackWorkReliably() {
        assertTrue(RootShell.isRootIdentity("uid=0(root) gid=0(root) groups=0(root)"))
        assertTrue(RootShell.isRootIdentity("WARNING: linker notice\n0\n"))
        assertTrue(RootShell.isRootIdentity("0"))
        assertFalse(RootShell.isRootIdentity("uid=10248(u0_a248) gid=10248(u0_a248)"))
        assertFalse(RootShell.isRootIdentity("Permission denied"))
        assertFalse(RootShell.isRootIdentity(""))

        assertEquals("mygame", AppUsageAdapter.fallbackPackageLabel("com.studio.mygame.android"))
        assertEquals("reader", AppUsageAdapter.fallbackPackageLabel("org.example.reader.app"))
        assertEquals("telegram", AppUsageAdapter.fallbackPackageLabel("org.telegram"))
    }

    @Test
    fun batteryEstimatorPredictsAndSelfCalibratesChargeTo100AndDischargeTo20() {
        val t0 = 1_798_800_000_000L
        val day = 20270101

        // 1. Simulate charging samples from 70% -> 100% (slower CV taper near 90-100%)
        val chargeSamples = ArrayList<BatterySample>()
        var ts = t0
        for (lvl in 70..100) {
            val stepSec = when {
                lvl < 80 -> 60L
                lvl < 90 -> 90L
                else -> 180L
            }
            val currentUa = when {
                lvl < 80 -> 3_500_000
                lvl < 90 -> 2_200_000
                else -> 1_100_000
            }
            chargeSamples.add(
                BatterySample(
                    tsMs = ts,
                    dayKey = day,
                    level = lvl,
                    status = if (lvl == 100) BatteryConst.STATUS_FULL else BatteryConst.STATUS_CHARGING,
                    screenOn = false,
                    currentUa = currentUa,
                    voltageMv = 4350,
                    tempDc = 330
                )
            )
            ts += stepSec * 1000L
        }

        // First learn rates from real charging curve
        val learnedCharge = BatteryEstimator.learnAndCalibrate(
            existingBuckets = emptyList(),
            samples = chargeSamples,
            openSnapshots = emptyList(),
            nowMs = ts
        )
        assertTrue(learnedCharge.updatedBuckets.isNotEmpty())

        // Predict charging from 90% -> 100% at ~5.4W
        val live90 = BatterySample(
            tsMs = ts + 60_000L,
            dayKey = day,
            level = 90,
            status = BatteryConst.STATUS_CHARGING,
            screenOn = true,
            currentUa = 1_213_000,
            voltageMv = 4450,
            tempDc = 295
        )
        val estChargeBefore = BatteryEstimator.estimate(
            liveSample = live90,
            currentCycleSamples = listOf(live90),
            buckets = learnedCharge.updatedBuckets,
            nowMs = live90.tsMs
        )
        assertEquals(BatteryEtaMode.CHARGE_TO_100, estChargeBefore.mode)
        assertEquals(100, estChargeBefore.targetLevel)
        val predMsBefore = estChargeBefore.remainingMs ?: 0L
        assertTrue("Expected realistic charge ETA (10m..90m), got ${predMsBefore / 60000}m", predMsBefore in 10L * 60_000L..90L * 60_000L)

        // 2. Closed-loop bias self-calibration: actual arrival takes 1.4x longer than predicted
        val snapStartTs = live90.tsMs
        val snap = BatteryEtaSnapshot(
            id = 1L,
            tsMs = snapStartTs,
            mode = BatteryEstimator.SNAP_MODE_CHARGE_100,
            startLevel = 90,
            targetLevel = 100,
            predictedMs = predMsBefore,
            powerMw = live90.powerMw
        )
        val actualEndTs = snapStartTs + (predMsBefore * 1.40).toLong()
        val arrivalSamples = listOf(
            live90,
            live90.copy(tsMs = (snapStartTs + actualEndTs) / 2, level = 95),
            live90.copy(tsMs = actualEndTs, level = 100, status = BatteryConst.STATUS_FULL)
        )
        val calibrated = BatteryEstimator.learnAndCalibrate(
            existingBuckets = learnedCharge.updatedBuckets,
            samples = arrivalSamples,
            openSnapshots = listOf(snap),
            nowMs = actualEndTs
        )
        assertEquals(1, calibrated.resolvedSnapshots.size)
        assertEquals(1, calibrated.resolvedSnapshots[0].resolved)

        val estChargeAfter = BatteryEstimator.estimate(
            liveSample = live90,
            currentCycleSamples = listOf(live90),
            buckets = calibrated.updatedBuckets,
            nowMs = live90.tsMs
        )
        assertTrue("Bias factor should self-correct upward (> 1.0), got ${estChargeAfter.biasFactor}", estChargeAfter.biasFactor > 1.02)
        assertTrue("Verified count should increment", estChargeAfter.verifiedPredictions >= 1)
        assertTrue("Calibrated ETA should move upward toward actual duration", (estChargeAfter.remainingMs ?: 0L) > predMsBefore)

        // 3. Discharging to 20% + terminal checks
        val dischargeSamples = ArrayList<BatterySample>()
        var dTs = actualEndTs + 300_000L
        for (lvl in 80 downTo 60) {
            dischargeSamples.add(
                BatterySample(
                    tsMs = dTs,
                    dayKey = day,
                    level = lvl,
                    status = BatteryConst.STATUS_DISCHARGING,
                    screenOn = lvl % 3 != 0,
                    currentUa = -550_000,
                    voltageMv = 4000,
                    tempDc = 310
                )
            )
            dTs += 6L * 60_000L // 6 min per 1% (~10%/h)
        }
        val learnedDischarge = BatteryEstimator.learnAndCalibrate(
            existingBuckets = calibrated.updatedBuckets,
            samples = dischargeSamples,
            openSnapshots = emptyList(),
            nowMs = dTs
        )
        val live60 = dischargeSamples.last()
        val estDischarge = BatteryEstimator.estimate(
            liveSample = live60,
            currentCycleSamples = dischargeSamples,
            buckets = learnedDischarge.updatedBuckets,
            nowMs = live60.tsMs
        )
        assertEquals(BatteryEtaMode.DISCHARGE_TO_20, estDischarge.mode)
        assertEquals(20, estDischarge.targetLevel)
        // 40% remaining at ~6 min/% -> around 4 hours (allow generous 2h..8h band)
        val disMs = estDischarge.remainingMs ?: 0L
        assertTrue("Expected discharge ETA to 20% around 4h, got ${disMs / 60000}m", disMs in 120L * 60_000L..480L * 60_000L)

        // Terminal states: 100% full and <= 20% discharging
        val fullEst = BatteryEstimator.estimate(
            liveSample = live90.copy(level = 100, status = BatteryConst.STATUS_FULL),
            currentCycleSamples = emptyList(),
            buckets = learnedDischarge.updatedBuckets
        )
        assertEquals(BatteryEtaMode.ALREADY_FULL, fullEst.mode)
        assertNull(fullEst.remainingMs)

        val lowEst = BatteryEstimator.estimate(
            liveSample = live60.copy(level = 18),
            currentCycleSamples = emptyList(),
            buckets = learnedDischarge.updatedBuckets
        )
        assertEquals(BatteryEtaMode.BELOW_20, lowEst.mode)
        assertNull(lowEst.remainingMs)

        // Formatter ETA helpers
        assertEquals("28分钟", Formatters.formatEtaDuration(28L * 60_000L))
        assertEquals("4小时20分", Formatters.formatEtaDuration((4 * 60 + 20) * 60_000L))
        assertEquals("4时20分", Formatters.formatEtaDurationShort((4 * 60 + 20) * 60_000L))
    }
}
