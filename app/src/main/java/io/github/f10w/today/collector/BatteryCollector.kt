package io.github.f10w.today.collector

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodayRepository
import io.github.f10w.today.privileged.RootShell

object BatteryCollector {

    /**
     * Captures a single zero-overhead battery point using Android's sticky ACTION_BATTERY_CHANGED
     * intent + BatteryManager current_now property. Works on ALL tiers including Non-Root.
     */
    fun captureSnapshot(context: Context): BatterySample? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null

        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (rawLevel < 0) return null
        val level = ((rawLevel * 100) / scale).coerceIn(0, 100)

        val status = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> BatteryConst.STATUS_CHARGING
            BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryConst.STATUS_DISCHARGING
            BatteryManager.BATTERY_STATUS_FULL -> BatteryConst.STATUS_FULL
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryConst.STATUS_NOT_CHARGING
            else -> BatteryConst.STATUS_UNKNOWN
        }

        val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).let {
            if (it > 0) BatteryNormalizer.normalizeVoltageMv(it.toLong()) else null
        }
        val tempDc = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).let {
            if (it != Int.MIN_VALUE) BatteryNormalizer.normalizeTempDc(it.toLong()) else null
        }

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val currentUa = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.let { raw ->
            if (raw != Int.MIN_VALUE && raw != 0) {
                BatteryNormalizer.normalizeCurrentUa(raw.toLong(), status)
            } else {
                null
            }
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = pm?.isInteractive ?: true
        val now = System.currentTimeMillis()

        return BatterySample(
            tsMs = now,
            dayKey = DayKey.fromEpochMs(now),
            level = level,
            status = status,
            screenOn = screenOn,
            currentUa = currentUa,
            voltageMv = voltageMv,
            tempDc = tempDc,
            source = BatteryConst.SOURCE_STANDARD
        )
    }

    fun recordInstantSnapshot(context: Context, repo: TodayRepository) {
        val sample = captureSnapshot(context) ?: return
        repo.saveBatterySamples(listOf(sample))
    }

    /**
     * Tier 3 (Root): Atomically consumes binary records written by the Rust `trackerd` daemon
     * and persists them into SQLite.
     */
    fun ingestRustDaemonLog(repo: TodayRepository): Int {
        val raw = RootShell.consumeTrackerdLogBytes() ?: return 0
        val decoded = BatteryNormalizer.decodeTrackerdLog(raw)
        if (decoded.isEmpty()) return 0
        repo.saveBatterySamples(decoded)
        return decoded.size
    }
}
