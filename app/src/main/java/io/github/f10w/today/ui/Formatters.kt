package io.github.f10w.today.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

object Formatters {

    private val HM_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val MD_HM_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "0m"
        val totalSec = ms / 1000L
        if (totalSec < 60L) return "${totalSec}s"
        val totalMin = totalSec / 60L
        val h = totalMin / 60L
        val m = totalMin % 60L
        return if (h > 0L) "${h}h ${m}m" else "${m}m"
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

    fun formatSignedPowerW(mw: Int): String =
        String.format(Locale.US, "%+.1fW", mw / 1000.0)

    fun formatTempC(dc: Int): String =
        String.format(Locale.US, "%.1f°C", dc / 10.0)

    fun formatCurrentMa(ua: Int): String =
        String.format(Locale.US, "%+d mA", ua / 1000)

    fun formatRssKb(kb: Long): String =
        if (kb >= 1024L) String.format(Locale.US, "%.2f MB", kb / 1024.0) else "$kb KB"
}
