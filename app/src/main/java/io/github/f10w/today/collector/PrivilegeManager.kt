package io.github.f10w.today.collector

import android.Manifest
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import io.github.f10w.today.BuildConfig
import io.github.f10w.today.privileged.ITodayShellService
import io.github.f10w.today.privileged.RootShell
import io.github.f10w.today.privileged.TodayShellService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

enum class PrivilegeTier {
    STANDARD,
    SHIZUKU_OR_ADB,
    ROOT
}

data class PrivilegeSnapshot(
    val activeTier: PrivilegeTier,
    val hasUsageAccess: Boolean,
    val hasAdbDumpPermission: Boolean,
    val shizukuRunning: Boolean,
    val shizukuGranted: Boolean,
    val rootGranted: Boolean,
    val rootStatus: RootShell.RootStatus,
    val todaydRunning: Boolean,
    val todaydRssKb: Long?,
    val bootScriptInstalled: Boolean
)

object PrivilegeManager {

    const val SHIZUKU_REQUEST_CODE = 10042

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun hasAdbDumpPermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.DUMP) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isShizukuGranted(): Boolean = try {
        isShizukuRunning() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun openUsageAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun requestShizukuPermission() {
        try {
            if (isShizukuRunning() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
            ) {
                Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
            }
        } catch (_: Throwable) {
        }
    }

    fun inspect(
        context: Context,
        probeRoot: Boolean = true,
        forceFreshRoot: Boolean = false,
        rootTimeoutSec: Long = 10L
    ): PrivilegeSnapshot {
        val usage = hasUsageAccess(context)
        val adbDump = hasAdbDumpPermission(context)
        val shizukuAlive = isShizukuRunning()
        val shizukuOk = shizukuAlive && isShizukuGranted()
        val rootProbe = if (probeRoot) {
            RootShell.probeRoot(forceFresh = forceFreshRoot, timeoutSec = rootTimeoutSec)
        } else {
            RootShell.RootProbeResult(RootShell.RootStatus.NO_SU_FOUND)
        }
        val rootOk = rootProbe.granted
        val daemonRunning = if (rootOk) RootShell.isTodaydRunning() else false
        val rssKb = if (daemonRunning) RootShell.getTodaydRssKb() else null
        val bootScript = if (rootOk) RootShell.isBootScriptInstalled() else false

        val tier = when {
            rootOk -> PrivilegeTier.ROOT
            shizukuOk || adbDump -> PrivilegeTier.SHIZUKU_OR_ADB
            else -> PrivilegeTier.STANDARD
        }

        return PrivilegeSnapshot(
            activeTier = tier,
            hasUsageAccess = usage,
            hasAdbDumpPermission = adbDump,
            shizukuRunning = shizukuAlive,
            shizukuGranted = shizukuOk,
            rootGranted = rootOk,
            rootStatus = rootProbe.status,
            todaydRunning = daemonRunning,
            todaydRssKb = rssKb,
            bootScriptInstalled = bootScript
        )
    }

    /**
     * Pulls `dumpsys batterystats` via whichever privileged channel is available:
     * Tier 3 (Root `su`) -> Tier 2a (Shizuku ephemeral UserService) -> Tier 2b (ADB `DUMP`).
     */
    suspend fun fetchBatteryStatsDump(context: Context, rootGranted: Boolean): String? {
        if (rootGranted) {
            RootShell.dumpBatteryStats()?.let { return it }
        }
        if (isShizukuGranted()) {
            dumpViaShizuku(context)?.let { return it }
        }
        if (hasAdbDumpPermission(context)) {
            return dumpViaLocalProcess()
        }
        return null
    }

    private suspend fun dumpViaShizuku(context: Context): String? {
        return withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine { cont ->
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, TodayShellService::class.java.name)
                )
                    .daemon(false)
                    .processNameSuffix("today_shizuku")
                    .debuggable(BuildConfig.DEBUG)
                    .version(BuildConfig.VERSION_CODE)

                var settled = false
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        if (settled) return
                        settled = true
                        var output: String? = null
                        try {
                            if (binder != null && binder.pingBinder()) {
                                val svc = ITodayShellService.Stub.asInterface(binder)
                                output = svc.dumpBatteryStats(false)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            try {
                                Shizuku.unbindUserService(args, this, true)
                            } catch (_: Throwable) {
                            }
                        }
                        if (cont.isActive) cont.resume(output)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (!settled) {
                            settled = true
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }

                cont.invokeOnCancellation {
                    try {
                        Shizuku.unbindUserService(args, conn, true)
                    } catch (_: Throwable) {
                    }
                }

                try {
                    Shizuku.bindUserService(args, conn)
                } catch (_: Throwable) {
                    if (!settled) {
                        settled = true
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
    }

    private fun dumpViaLocalProcess(): String? {
        return try {
            val sb = StringBuilder(64 * 1024)
            runLocal(arrayOf("dumpsys", "batterystats", "--checkin")) { line ->
                val parts = line.split(',', limit = 5)
                if (parts.size >= 4 && parts[3] in setOf("uid", "pwi", "wl", "wua", "al")) {
                    sb.append(line).append('\n')
                }
            }
            sb.append(TodayShellService.HISTORY_SEPARATOR).append('\n')
            val history = ArrayDeque<String>(2000)
            runLocal(arrayOf("dumpsys", "batterystats", "--history")) { line ->
                val t = line.trim()
                if (t.contains("RESET:TIME:") || t.startsWith("0 ") || t.startsWith("+")) {
                    if (history.size >= 2000) history.removeFirst()
                    history.addLast(t)
                }
            }
            for (h in history) sb.append(h).append('\n')
            if (sb.isNotEmpty()) sb.toString() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun runLocal(cmd: Array<String>, onLine: (String) -> Unit) {
        val p = Runtime.getRuntime().exec(cmd)
        try {
            p.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
            p.waitFor()
        } finally {
            p.destroy()
        }
    }
}
