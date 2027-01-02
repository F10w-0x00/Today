package io.github.f10w.today.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

object Formatters {

    private val HM_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val MD_HM_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "0 分钟"
        val totalSec = ms / 1000L
        if (totalSec < 60L) return "${totalSec}秒"
        val totalMin = totalSec / 60L
        val h = totalMin / 60L
        val m = totalMin % 60L
        return when {
            h > 0L && m > 0L -> "${h}小时${m}分"
            h > 0L -> "${h}小时"
            else -> "${m}分钟"
        }
    }

    fun formatDurationShort(ms: Long): String {
        if (ms <= 0L) return "0分"
        val totalSec = ms / 1000L
        if (totalSec < 60L) return "${totalSec}秒"
        val totalMin = totalSec / 60L
        val h = totalMin / 60L
        val m = totalMin % 60L
        return when {
            h > 0L && m > 0L -> "${h}时${m}分"
            h > 0L -> "${h}小时"
            else -> "${m}分"
        }
    }

    fun formatEtaDuration(ms: Long): String {
        val totalMin = (ms.coerceAtLeast(60_000L) / 60_000.0).roundToLong().coerceAtLeast(1L)
        val h = totalMin / 60L
        val m = totalMin % 60L
        return when {
            h >= 24L -> "${h}小时"
            h > 0L && m > 0L -> "${h}小时${m}分"
            h > 0L -> "${h}小时"
            else -> "${m}分钟"
        }
    }

    fun formatEtaDurationShort(ms: Long): String {
        val totalMin = (ms.coerceAtLeast(60_000L) / 60_000.0).roundToLong().coerceAtLeast(1L)
        val h = totalMin / 60L
        val m = totalMin % 60L
        return when {
            h >= 24L -> "${h}时"
            h > 0L && m > 0L -> "${h}时${m}分"
            h > 0L -> "${h}小时"
            else -> "${m}分"
        }
    }

    fun formatEtaClock(targetEpochMs: Long, nowEpochMs: Long = System.currentTimeMillis()): String {
        val zone = ZoneId.systemDefault()
        val nowDate = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val targetZdt = Instant.ofEpochMilli(targetEpochMs).atZone(zone)
        val hm = targetZdt.format(HM_FMT)
        return when {
            targetZdt.toLocalDate() == nowDate -> hm
            targetZdt.toLocalDate() == nowDate.plusDays(1) -> "次日 $hm"
            else -> targetZdt.format(MD_HM_FMT)
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatTimeHm(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(HM_FMT)

    fun formatDateTimeShort(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(MD_HM_FMT)

    fun formatPowerW(mw: Int): String =
        String.format(Locale.US, "%.1fW", abs(mw) / 1000.0)

    fun formatPowerFriendly(mw: Int): String? {
        if (abs(mw) < 100) return null
        val w = String.format(Locale.US, "%.1fW", abs(mw) / 1000.0)
        return if (mw > 0) "充电 $w" else "耗电 $w"
    }

    fun formatTempC(dc: Int): String =
        String.format(Locale.US, "%.1f℃", dc / 10.0)

    fun formatCurrentFriendly(ua: Int): String? {
        if (abs(ua) < 10_000) return null
        val ma = abs(ua) / 1000
        return if (ua > 0) "充电电流 $ma mA" else "放电电流 $ma mA"
    }

    fun formatRssKb(kb: Long): String =
        if (kb >= 1024L) String.format(Locale.US, "%.2f MB", kb / 1024.0) else "$kb KB"
}
