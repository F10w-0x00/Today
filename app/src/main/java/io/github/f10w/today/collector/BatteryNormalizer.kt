package io.github.f10w.today.collector

import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.DayKey
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Pure JVM cross-OEM battery telemetry normalizer + decoder for the Rust `trackerd`
 * 32-byte Little-Endian binary log format.
 */
object BatteryNormalizer {

    const val RECORD_SIZE = 32
    private const val MAGIC_0: Byte = 0x54 // 'T'
    private const val MAGIC_1: Byte = 0x44 // 'D'
    private const val VERSION: Byte = 1
    private const val TEMP_UNAVAILABLE: Short = Short.MIN_VALUE
    private const val CURRENT_UNAVAILABLE: Int = Int.MIN_VALUE

    /**
     * Normalizes raw OEM current (either µA or mA, either sign convention) into
     * signed µA where positive = charging and negative = discharging.
     */
    fun normalizeCurrentUa(raw: Long, status: Int): Int {
        val absRaw = abs(raw)
        val uaMag = if (absRaw in 1L..15_000L) absRaw * 1_000L else absRaw
        val clamped = uaMag.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return when (status) {
            BatteryConst.STATUS_CHARGING -> clamped
            BatteryConst.STATUS_DISCHARGING -> -clamped
            else -> if (raw < 0L) -clamped else clamped
        }
    }

    fun normalizeVoltageMv(raw: Long): Int? {
        if (raw <= 0L) return null
        val mv = if (raw > 100_000L) raw / 1000L else raw
        return mv.coerceIn(0L, 30_000L).toInt()
    }

    fun normalizeTempDc(raw: Long): Int {
        val dc = if (abs(raw) > 1_500L) raw / 100L else raw
        return dc.coerceIn(-400L, 1_200L).toInt()
    }

    fun fnv1a32(data: ByteArray, offset: Int, length: Int): Int {
        var hash = 0x811c9dc5.toInt()
        for (i in offset until (offset + length)) {
            hash = hash xor (data[i].toInt() and 0xFF)
            hash *= 0x01000193
        }
        return hash
    }

    /**
     * Decodes concatenated 32-byte records produced by `trackerd`.
     * Corrupt or partial trailing frames are safely ignored via magic + FNV-1a checksum.
     */
    fun decodeTrackerdLog(bytes: ByteArray): List<BatterySample> {
        val count = bytes.size / RECORD_SIZE
        if (count <= 0) return emptyList()

        val result = ArrayList<BatterySample>(count)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until count) {
            val base = i * RECORD_SIZE
            if (bytes[base] != MAGIC_0 || bytes[base + 1] != MAGIC_1 || bytes[base + 2] != VERSION) {
                continue
            }
            val storedCrc = buf.getInt(base + 28)
            val computedCrc = fnv1a32(bytes, base, 28)
            if (storedCrc != computedCrc) continue

            val flags = bytes[base + 3].toInt() and 0xFF
            val screenOn = (flags and 0x01) != 0
            val status = (flags ushr 1) and 0x07
            val tsMs = buf.getLong(base + 4)
            val level = (bytes[base + 12].toInt() and 0xFF).coerceIn(0, 100)
            val tempRaw = buf.getShort(base + 14)
            val currentRaw = buf.getInt(base + 16)
            val voltageRaw = buf.getInt(base + 20)

            if (tsMs <= 0L) continue
            result.add(
                BatterySample(
                    tsMs = tsMs,
                    dayKey = DayKey.fromEpochMs(tsMs),
                    level = level,
                    status = status,
                    screenOn = screenOn,
                    currentUa = if (currentRaw == CURRENT_UNAVAILABLE) null else currentRaw,
                    voltageMv = if (voltageRaw < 0) null else voltageRaw,
                    tempDc = if (tempRaw == TEMP_UNAVAILABLE) null else tempRaw.toInt(),
                    source = BatteryConst.SOURCE_RUST_DAEMON
                )
            )
        }
        return result
    }
}
