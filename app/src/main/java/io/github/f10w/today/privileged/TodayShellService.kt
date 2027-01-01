package io.github.f10w.today.privileged

import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Short-lived Shizuku UserService (daemon = false, 0 MB background RAM).
 * Filters `dumpsys batterystats` inside the privileged process to stay well
 * under Android's 1 MB Binder IPC buffer limit.
 */
class TodayShellService : ITodayShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = android.os.Process.myUid()

    override fun dumpBatteryStats(checkinOnly: Boolean): String {
        val sb = StringBuilder(64 * 1024)
        try {
            // 1. Checkin stats for per-UID wakeups & estimated power (mAh)
            runCommand(arrayOf("dumpsys", "batterystats", "--checkin")) { line ->
                if (sb.length >= MAX_BINDER_CHARS) return@runCommand false
                if (isRelevantCheckinLine(line)) {
                    sb.append(line).append('\n')
                }
                true
            }

            // 2. Battery history stream for exact 1% level drops & screen transitions
            if (!checkinOnly && sb.length < MAX_BINDER_CHARS) {
                sb.append(HISTORY_SEPARATOR).append('\n')
                val historyLines = ArrayDeque<String>(MAX_HISTORY_LINES)
                runCommand(arrayOf("dumpsys", "batterystats", "--history")) { line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("Battery History") ||
                        trimmed.contains("RESET:TIME:") ||
                        trimmed.startsWith("0 ") ||
                        trimmed.startsWith("+")
                    ) {
                        if (historyLines.size >= MAX_HISTORY_LINES) {
                            historyLines.removeFirst()
                        }
                        historyLines.addLast(trimmed)
                    }
                    true
                }
                for (hl in historyLines) {
                    if (sb.length + hl.length + 1 >= MAX_BINDER_CHARS) break
                    sb.append(hl).append('\n')
                }
            }
        } catch (_: Throwable) {
            // Return whatever was gathered cleanly without crashing Binder.
        }
        return sb.toString()
    }

    private fun runCommand(cmd: Array<String>, onLine: (String) -> Boolean) {
        val proc = Runtime.getRuntime().exec(cmd)
        try {
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (!onLine(line!!)) break
                }
            }
            proc.waitFor()
        } finally {
            proc.destroy()
        }
    }

    private fun isRelevantCheckinLine(line: String): Boolean {
        // Format: <ver>,<uid>,<agg>,<section>,...
        val parts = line.split(',', limit = 5)
        if (parts.size < 4) return false
        return when (parts[3]) {
            "uid", "pwi", "wl", "wua", "al" -> true
            else -> false
        }
    }

    companion object {
        const val HISTORY_SEPARATOR = "===TODAY_HISTORY==="
        private const val MAX_BINDER_CHARS = 350_000
        private const val MAX_HISTORY_LINES = 2000
    }
}
