package io.github.f10w.today.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.collector.BatteryCollector
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.ui.Formatters
import io.github.f10w.today.ui.MainActivity

/**
 * Ultra-lightweight native RemoteViews AppWidget (runs in launcher process, 0 MB resident RAM).
 */
class TodayWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val app = context.applicationContext as? TodayApp ?: return
        when (intent.action) {
            ACTION_TOGGLE_TODO -> {
                val todoId = intent.getLongExtra(EXTRA_TODO_ID, -1L)
                if (todoId > 0L) {
                    app.repository.toggleTodo(todoId)
                    requestUpdate(context)
                }
            }
            ACTION_REFRESH -> {
                BatteryCollector.recordInstantSnapshot(app, app.repository)
                requestUpdate(context)
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_TODO = "io.github.f10w.today.widget.ACTION_TOGGLE_TODO"
        const val ACTION_REFRESH = "io.github.f10w.today.widget.ACTION_REFRESH"
        const val EXTRA_TODO_ID = "extra_todo_id"

        fun requestUpdate(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val cn = ComponentName(context, TodayWidgetProvider::class.java)
            val ids = mgr.getAppWidgetIds(cn)
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, mgr, id)
            }
            mgr.notifyAppWidgetViewDataChanged(ids, R.id.widget_todo_list)
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val app = context.applicationContext as? TodayApp ?: return
            val repo = app.repository
            val today = DayKey.today()
            repo.applyTodoRolloverIfNeeded(today)
            val dash = repo.loadDashboard(today)
            val liveBat = BatteryCollector.captureSnapshot(context) ?: repo.getLatestBatterySample()

            val views = RemoteViews(context.packageName, R.layout.widget_today)

            val screenText = Formatters.formatDuration(dash.summary.screenOnMs)
            val batText = if (liveBat != null) {
                val bolt = if (BatteryConst.isChargingLike(liveBat.status)) "⚡" else ""
                "$bolt${liveBat.level}%"
            } else {
                "--%"
            }
            val activeTodos = dash.todos.filter { it.rolledOutToDay == null }
            val doneCount = activeTodos.count { it.isDone }

            views.setTextViewText(R.id.widget_screen_time, "亮屏 $screenText")
            views.setTextViewText(R.id.widget_battery, batText)
            views.setTextViewText(R.id.widget_todo_count, "Todo $doneCount/${activeTodos.size}")

            // Header click -> open MainActivity
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_header, openPi)

            // Refresh click
            val refreshIntent = Intent(context, TodayWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPi = PendingIntent.getBroadcast(
                context, 1, refreshIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshPi)

            // RemoteViewsService for scrollable Todo list
            val svcIntent = Intent(context, TodayWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            views.setRemoteAdapter(R.id.widget_todo_list, svcIntent)
            views.setEmptyView(R.id.widget_todo_list, R.id.widget_empty)

            // Click template for individual Todo checkboxes
            val toggleTemplate = Intent(context, TodayWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_TODO
            }
            val togglePi = PendingIntent.getBroadcast(
                context,
                2,
                toggleTemplate,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            views.setPendingIntentTemplate(R.id.widget_todo_list, togglePi)

            mgr.updateAppWidget(widgetId, views)
        }
    }
}
