package io.github.f10w.today.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.f10w.today.TodayApp
import io.github.f10w.today.privileged.RootShell
import io.github.f10w.today.widget.TodayWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Zero-resident event receiver:
 * - Captures exact plug/unplug transitions for every charging & discharging cycle even without Root.
 * - Re-schedules periodic JobScheduler on boot/package upgrade.
 */
class PowerEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext as? TodayApp ?: return
        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    Intent.ACTION_POWER_CONNECTED,
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        BatteryCollector.recordInstantSnapshot(app, app.repository)
                        TodayWidgetProvider.requestUpdate(app)
                    }
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        SyncJobService.ensureScheduled(app)
                        BatteryCollector.recordInstantSnapshot(app, app.repository)
                        // If user enabled boot auto-start & su is available, verify trackerd is alive
                        if (RootShell.isRootAvailable() &&
                            RootShell.hasTrackerdBinary(app) &&
                            !RootShell.isTrackerdRunning() &&
                            RootShell.isBootScriptInstalled()
                        ) {
                            RootShell.startTrackerd(app)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }
    }
}
