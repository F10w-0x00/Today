package io.github.f10w.today.privileged

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Zero-dependency `su` bridge supporting Magisk, KernelSU / KernelSU Next, APatch, and SuperSU
 * for Tier 3 Root mode and the pure Rust `todayd` daemon.
 */
object RootShell {

    const val DATA_DIR = "/data/adb/todayd"
    const val DAEMON_BIN = "$DATA_DIR/todayd"
    const val LOG_PATH = "$DATA_DIR/events.bin"
    const val SNAP_PATH = "$DATA_DIR/events.snap"
    const val PID_PATH = "$DATA_DIR/todayd.pid"
    const val BOOT_SCRIPT_PATH = "/data/adb/service.d/99-todayd.sh"

    private const val NEGATIVE_CACHE_MS = 30_000L

    private val SU_CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/product/bin/su",
        "/odm/bin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/data/adb/magisk/su"
    )

    enum class ExecMode {
        STDIN,
        ARG_C
    }

    enum class RootStatus {
        GRANTED,
        DENIED,
        NO_SU_FOUND,
        TIMEOUT
    }

    data class SuStrategy(val path: String, val mode: ExecMode)

    data class RootProbeResult(
        val status: RootStatus,
        val suPath: String? = null,
        val detail: String = ""
    ) {
        val granted: Boolean get() = status == RootStatus.GRANTED
    }

    data class CmdResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val spawnFailed: Boolean = false
    )

    private val probeLock = Any()

    @Volatile
    private var activeStrategy: SuStrategy? = null

    @Volatile
    private var lastProbeMs: Long = 0L

    @Volatile
    private var lastProbeResult: RootProbeResult? = null

    /** Pure parser verified by JVM unit tests: accepts `uid=0(root)` or a bare `0` line even with extra warnings. */
    fun isRootIdentity(stdout: String): Boolean {
        if (stdout.isBlank()) return false
        if (stdout.contains("uid=0(") || Regex("""\buid=0\b""").containsMatchIn(stdout)) {
            return true
        }
        return stdout.lineSequence().any { it.trim() == "0" }
    }

    /**
     * Probes Root across all common `su` paths and invocation modes (`stdin` pipe and `-c`).
     * Synchronized so concurrent startup/Settings checks never race two simultaneous `su` prompts.
     */
    fun probeRoot(forceFresh: Boolean = false, timeoutSec: Long = 10L): RootProbeResult {
        synchronized(probeLock) {
            val now = System.currentTimeMillis()
            if (forceFresh) {
                activeStrategy = null
            } else {
                activeStrategy?.let { strat ->
                    val check = runStrategy(strat, "id; id -u", timeoutSec)
                    if (!check.timedOut && isRootIdentity(check.stdout)) {
                        val res = RootProbeResult(RootStatus.GRANTED, strat.path)
                        lastProbeResult = res
                        lastProbeMs = now
                        return res
                    }
                    activeStrategy = null
                }
                val cached = lastProbeResult
                if (cached != null && !cached.granted && (now - lastProbeMs) < NEGATIVE_CACHE_MS) {
                    return cached
                }
            }

            var sawSuBinary = false
            var lastErr = ""

            for (candidate in SU_CANDIDATES) {
                val modes = listOf(ExecMode.STDIN, ExecMode.ARG_C)
                var candidateExecuted = false
                for (mode in modes) {
                    val startMs = System.currentTimeMillis()
                    val r = runStrategy(SuStrategy(candidate, mode), "id; id -u", timeoutSec)
                    val elapsedMs = System.currentTimeMillis() - startMs

                    if (r.spawnFailed) {
                        // Executable missing or unreadable at this path; skip remaining mode for this candidate.
                        break
                    }
                    candidateExecuted = true
                    sawSuBinary = true

                    if (r.timedOut) {
                        val res = RootProbeResult(RootStatus.TIMEOUT, candidate, "timeout")
                        lastProbeResult = res
                        lastProbeMs = System.currentTimeMillis()
                        return res
                    }
                    if (isRootIdentity(r.stdout)) {
                        activeStrategy = SuStrategy(candidate, mode)
                        val res = RootProbeResult(RootStatus.GRANTED, candidate)
                        lastProbeResult = res
                        lastProbeMs = System.currentTimeMillis()
                        return res
                    }

                    lastErr = r.stderr.ifBlank { "exit=${r.exitCode}" }

                    // If user took >= 800ms (likely interacted with a Magisk prompt and tapped Deny),
                    // stop immediately instead of re-prompting with another path/mode.
                    if (elapsedMs >= 800L) {
                        val res = RootProbeResult(RootStatus.DENIED, candidate, lastErr)
                        lastProbeResult = res
                        lastProbeMs = System.currentTimeMillis()
                        return res
                    }
                }
                // Avoid redundant retries if PATH `su` already resolved to a denying superuser daemon
                if (candidateExecuted && lastErr.contains("denied", ignoreCase = true)) {
                    val res = RootProbeResult(RootStatus.DENIED, candidate, lastErr)
                    lastProbeResult = res
                    lastProbeMs = System.currentTimeMillis()
                    return res
                }
            }

            val finalRes = if (sawSuBinary) {
                RootProbeResult(RootStatus.DENIED, detail = lastErr)
            } else {
                RootProbeResult(RootStatus.NO_SU_FOUND, detail = lastErr)
            }
            lastProbeResult = finalRes
            lastProbeMs = System.currentTimeMillis()
            return finalRes
        }
    }

    fun isRootAvailable(forceFresh: Boolean = false, timeoutSec: Long = 10L): Boolean =
        probeRoot(forceFresh = forceFresh, timeoutSec = timeoutSec).granted

    fun exec(command: String, timeoutSec: Long = 8L): CmdResult {
        val strat = activeStrategy ?: run {
            probeRoot(forceFresh = false, timeoutSec = timeoutSec)
            activeStrategy
        } ?: return CmdResult(-1, "", "no root", spawnFailed = true)
        return runStrategy(strat, command, timeoutSec)
    }

    fun execBytes(command: String, timeoutSec: Long = 8L): ByteArray? {
        val strat = activeStrategy ?: run {
            probeRoot(forceFresh = false, timeoutSec = timeoutSec)
            activeStrategy
        } ?: return null

        return try {
            val proc = startProcess(strat, command)
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val tOut = Thread { runCatching { proc.inputStream.copyTo(out) } }.apply { start() }
            val tErr = Thread { runCatching { proc.errorStream.copyTo(err) } }.apply { start() }

            feedAndCloseStdin(proc, strat.mode, command)

            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            tOut.join(1500)
            tErr.join(1000)
            if (proc.exitValue() == 0) out.toByteArray() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun runStrategy(strategy: SuStrategy, command: String, timeoutSec: Long): CmdResult {
        val proc = try {
            startProcess(strategy, command)
        } catch (e: IOException) {
            return CmdResult(-1, "", e.message ?: "spawn failed", spawnFailed = true)
        } catch (e: Throwable) {
            return CmdResult(-1, "", e.message ?: "spawn failed", spawnFailed = true)
        }

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val tOut = Thread { runCatching { proc.inputStream.copyTo(out) } }.apply { start() }
        val tErr = Thread { runCatching { proc.errorStream.copyTo(err) } }.apply { start() }

        feedAndCloseStdin(proc, strategy.mode, command)

        val finished = try {
            proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            proc.destroyForcibly()
            return CmdResult(-1, "", "interrupted", timedOut = true)
        }
        if (!finished) {
            proc.destroyForcibly()
            return CmdResult(-1, "", "timeout", timedOut = true)
        }
        tOut.join(1000)
        tErr.join(1000)
        return CmdResult(
            exitCode = proc.exitValue(),
            stdout = out.toString(Charsets.UTF_8.name()).trim(),
            stderr = err.toString(Charsets.UTF_8.name()).trim()
        )
    }

    private fun startProcess(strategy: SuStrategy, command: String): Process {
        val pb = when (strategy.mode) {
            ExecMode.STDIN -> ProcessBuilder(strategy.path)
            ExecMode.ARG_C -> ProcessBuilder(strategy.path, "-c", command)
        }
        return pb.start()
    }

    private fun feedAndCloseStdin(proc: Process, mode: ExecMode, command: String) {
        try {
            if (mode == ExecMode.STDIN) {
                proc.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
                    w.write(command)
                    w.write("\nexit\n")
                    w.flush()
                }
            } else {
                proc.outputStream.close()
            }
        } catch (_: Throwable) {
            runCatching { proc.outputStream.close() }
        }
    }

    fun todaydBinaryPath(context: Context): String =
        File(context.applicationInfo.nativeLibraryDir, "libtodayd.so").absolutePath

    fun hasTodaydBinary(context: Context): Boolean =
        File(todaydBinaryPath(context)).exists()

    fun getTodaydPid(): Int? {
        val cmd = """
            if [ -f $PID_PATH ]; then
                p=${'$'}(cat $PID_PATH 2>/dev/null)
                if [ -n "${'$'}p" ] && [ -d "/proc/${'$'}p" ]; then
                    if tr '\0' ' ' < "/proc/${'$'}p/cmdline" 2>/dev/null | grep -q todayd; then
                        echo "${'$'}p"
                    fi
                fi
            fi
        """.trimIndent()
        val r = exec(cmd)
        return if (r.exitCode == 0) {
            r.stdout.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
                ?.toIntOrNull()
        } else {
            null
        }
    }

    fun isTodaydRunning(): Boolean = getTodaydPid() != null

    /** Reads actual live VmRSS in KB from /proc/<pid>/status so user can verify ~1 MB footprint. */
    fun getTodaydRssKb(): Long? {
        val pid = getTodaydPid() ?: return null
        val r = exec("grep -m1 '^VmRSS:' /proc/$pid/status 2>/dev/null")
        if (r.exitCode != 0) return null
        val match = Regex("(\\d+)").find(r.stdout) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    fun startTodayd(context: Context): Boolean {
        val bin = todaydBinaryPath(context)
        if (!File(bin).exists()) return false
        val cmd = """
            mkdir -p $DATA_DIR && chmod 755 $DATA_DIR
            if [ -f $PID_PATH ]; then
                OLD=${'$'}(cat $PID_PATH 2>/dev/null)
                [ -n "${'$'}OLD" ] && kill "${'$'}OLD" 2>/dev/null || true
                rm -f $PID_PATH
            fi
            RUN_BIN="$bin"
            if cp -f "$bin" "$DAEMON_BIN" 2>/dev/null && chmod 755 "$DAEMON_BIN" 2>/dev/null; then
                RUN_BIN="$DAEMON_BIN"
            fi
            "${'$'}RUN_BIN" --daemon --log $LOG_PATH --pid $PID_PATH --charge-interval 15 </dev/null >/dev/null 2>&1
            i=0
            while [ "${'$'}i" -lt 10 ]; do
                if [ -f $PID_PATH ]; then
                    p=${'$'}(cat $PID_PATH 2>/dev/null)
                    if [ -n "${'$'}p" ] && [ -d "/proc/${'$'}p" ]; then
                        echo "${'$'}p"
                        exit 0
                    fi
                fi
                sleep 0.15
                i=${'$'}((i + 1))
            done
            exit 1
        """.trimIndent()
        val res = exec(cmd, timeoutSec = 10L)
        val pidOk = res.stdout.lineSequence()
            .map { it.trim() }
            .any { it.isNotEmpty() && it.all(Char::isDigit) }
        return res.exitCode == 0 && (pidOk || getTodaydPid() != null)
    }

    fun stopTodayd(): Boolean {
        val r = exec("if [ -f $PID_PATH ]; then kill \$(cat $PID_PATH 2>/dev/null) 2>/dev/null; rm -f $PID_PATH; fi; echo ok")
        return r.exitCode == 0
    }

    /**
     * Atomically moves `events.bin` -> `events.snap`, streams its bytes, and removes `events.snap`.
     * Because `todayd` uses short O_APPEND opens per event, zero records are ever lost during rotation.
     */
    fun consumeTodaydLogBytes(): ByteArray? {
        val cmd = """
            if [ -f $LOG_PATH.old ]; then
                cat $LOG_PATH.old
                rm -f $LOG_PATH.old
            fi
            if [ -f $LOG_PATH ]; then
                mv $LOG_PATH $SNAP_PATH && cat $SNAP_PATH && rm -f $SNAP_PATH
            fi
        """.trimIndent()
        val bytes = execBytes(cmd) ?: return null
        return if (bytes.isEmpty()) null else bytes
    }

    fun dumpBatteryStats(): String? {
        val cmd = """
            dumpsys batterystats --checkin | grep -E '^9,[0-9]+,l,(uid|pwi|wl|wua|al),'
            echo '${TodayShellService.HISTORY_SEPARATOR}'
            dumpsys batterystats --history | grep -E '(RESET:TIME:|^[[:space:]]*(\+|0 ))' | tail -n 2000
        """.trimIndent()
        val res = exec(cmd, timeoutSec = 12L)
        return if (res.exitCode == 0 && res.stdout.isNotEmpty()) res.stdout else null
    }

    fun isBootScriptInstalled(): Boolean {
        val r = exec("[ -f $BOOT_SCRIPT_PATH ] && echo yes")
        return r.exitCode == 0 && r.stdout.lineSequence().any { it.trim() == "yes" }
    }

    /**
     * Installs a Magisk / KernelSU / APatch service.d boot script that keeps `todayd` updated
     * across app upgrades and launches it cleanly with `--daemon`.
     */
    fun installBootScript(context: Context): Boolean {
        val pkg = context.packageName
        val script = """
            #!/system/bin/sh
            # Auto-start Today ultra-low-memory Rust battery daemon (todayd)
            until [ "${'$'}(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
            mkdir -p $DATA_DIR && chmod 755 $DATA_DIR
            APK_PATH=${'$'}(pm path $pkg 2>/dev/null | head -n1 | cut -d: -f2)
            RUN_BIN="$DAEMON_BIN"
            if [ -n "${'$'}APK_PATH" ]; then
                APP_DIR=${'$'}(dirname "${'$'}APK_PATH")
                BIN=${'$'}(find "${'$'}APP_DIR/lib" -name libtodayd.so 2>/dev/null | head -n1)
                if [ -x "${'$'}BIN" ]; then
                    if cp -f "${'$'}BIN" "$DAEMON_BIN" 2>/dev/null && chmod 755 "$DAEMON_BIN" 2>/dev/null; then
                        RUN_BIN="$DAEMON_BIN"
                    else
                        RUN_BIN="${'$'}BIN"
                    fi
                fi
            fi
            [ ! -x "${'$'}RUN_BIN" ] && exit 0
            "${'$'}RUN_BIN" --daemon --log $LOG_PATH --pid $PID_PATH --charge-interval 15 </dev/null >/dev/null 2>&1
        """.trimIndent()
        val cmd = """
            mkdir -p /data/adb/service.d && cat << 'EOF' > $BOOT_SCRIPT_PATH
            $script
            EOF
            chmod 755 $BOOT_SCRIPT_PATH
        """.trimIndent()
        return exec(cmd).exitCode == 0
    }

    fun removeBootScript(): Boolean = exec("rm -f $BOOT_SCRIPT_PATH").exitCode == 0
}
