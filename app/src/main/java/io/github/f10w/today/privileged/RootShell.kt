package io.github.f10w.today.privileged

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Minimal zero-dependency `su` bridge for Tier 3 Root mode and the pure Rust `trackerd` daemon.
 */
object RootShell {

    const val DATA_DIR = "/data/adb/today-tracker"
    const val LOG_PATH = "$DATA_DIR/events.bin"
    const val SNAP_PATH = "$DATA_DIR/events.snap"
    const val PID_PATH = "$DATA_DIR/trackerd.pid"
    const val BOOT_SCRIPT_PATH = "/data/adb/service.d/99-today-trackerd.sh"

    data class CmdResult(val exitCode: Int, val stdout: String, val stderr: String)

    fun exec(command: String, timeoutSec: Long = 8L): CmdResult {
        return try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val tOut = Thread { proc.inputStream.copyTo(out) }.apply { start() }
            val tErr = Thread { proc.errorStream.copyTo(err) }.apply { start() }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return CmdResult(-1, "", "timeout")
            }
            tOut.join(1000)
            tErr.join(1000)
            CmdResult(
                exitCode = proc.exitValue(),
                stdout = out.toString(Charsets.UTF_8.name()).trim(),
                stderr = err.toString(Charsets.UTF_8.name()).trim()
            )
        } catch (e: Throwable) {
            CmdResult(-1, "", e.message ?: "su failed")
        }
    }

    fun execBytes(command: String, timeoutSec: Long = 8L): ByteArray? {
        return try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val out = ByteArrayOutputStream()
            val tOut = Thread { proc.inputStream.copyTo(out) }.apply { start() }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            tOut.join(1500)
            if (proc.exitValue() == 0) out.toByteArray() else null
        } catch (_: Throwable) {
            null
        }
    }

    fun isRootAvailable(): Boolean {
        val r = exec("id -u", timeoutSec = 4L)
        return r.exitCode == 0 && r.stdout.trim() == "0"
    }

    fun trackerdBinaryPath(context: Context): String =
        File(context.applicationInfo.nativeLibraryDir, "libtrackerd.so").absolutePath

    fun hasTrackerdBinary(context: Context): Boolean =
        File(trackerdBinaryPath(context)).exists()

    fun getTrackerdPid(): Int? {
        val r = exec("if [ -f $PID_PATH ]; then p=\$(cat $PID_PATH); if [ -n \"\$p\" ] && [ -d /proc/\$p ] && grep -qa trackerd /proc/\$p/cmdline 2>/dev/null; then echo \$p; fi; fi")
        return if (r.exitCode == 0) r.stdout.trim().toIntOrNull() else null
    }

    fun isTrackerdRunning(): Boolean = getTrackerdPid() != null

    /** Reads actual live VmRSS in KB from /proc/<pid>/status so user can verify ~1 MB footprint. */
    fun getTrackerdRssKb(): Long? {
        val pid = getTrackerdPid() ?: return null
        val r = exec("grep -m1 '^VmRSS:' /proc/$pid/status 2>/dev/null")
        if (r.exitCode != 0) return null
        val match = Regex("(\\d+)").find(r.stdout) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    fun startTrackerd(context: Context): Boolean {
        val bin = trackerdBinaryPath(context)
        if (!File(bin).exists()) return false
        val cmd = """
            mkdir -p $DATA_DIR && chmod 755 $DATA_DIR
            if [ -f $PID_PATH ]; then
                OLD=${'$'}(cat $PID_PATH)
                [ -n "${'$'}OLD" ] && kill "${'$'}OLD" 2>/dev/null || true
            fi
            nohup "$bin" --log $LOG_PATH --pid $PID_PATH --charge-interval 15 >/dev/null 2>&1 &
            sleep 0.2
            [ -f $PID_PATH ] && cat $PID_PATH
        """.trimIndent()
        val res = exec(cmd)
        return res.exitCode == 0 && res.stdout.trim().toIntOrNull() != null
    }

    fun stopTrackerd(): Boolean {
        val r = exec("if [ -f $PID_PATH ]; then kill \$(cat $PID_PATH) 2>/dev/null; rm -f $PID_PATH; fi; echo ok")
        return r.exitCode == 0
    }

    /**
     * Atomically moves `events.bin` -> `events.snap`, streams its bytes, and removes `events.snap`.
     * Because `trackerd` uses short O_APPEND opens per event, zero records are ever lost during rotation.
     */
    fun consumeTrackerdLogBytes(): ByteArray? {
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
        return r.exitCode == 0 && r.stdout.trim() == "yes"
    }

    /**
     * Installs a Magisk / KernelSU / APatch service.d boot script that dynamically resolves
     * Today's current APK native library path (survives app updates!).
     */
    fun installBootScript(context: Context): Boolean {
        val pkg = context.packageName
        val script = """
            #!/system/bin/sh
            # Auto-start Today ultra-low-memory Rust battery daemon (trackerd)
            until [ "${'$'}(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
            APK_PATH=${'$'}(pm path $pkg 2>/dev/null | head -n1 | cut -d: -f2)
            [ -z "${'$'}APK_PATH" ] && exit 0
            APP_DIR=${'$'}(dirname "${'$'}APK_PATH")
            BIN=${'$'}(find "${'$'}APP_DIR/lib" -name libtrackerd.so 2>/dev/null | head -n1)
            [ ! -x "${'$'}BIN" ] && exit 0
            mkdir -p $DATA_DIR && chmod 755 $DATA_DIR
            nohup "${'$'}BIN" --log $LOG_PATH --pid $PID_PATH --charge-interval 15 >/dev/null 2>&1 &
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
