package io.github.f10w.today.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.collector.BatteryCollector
import io.github.f10w.today.collector.UsageCollector
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatteryEtaMode
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.notification.TodoStatusBarNotifier
import io.github.f10w.today.ui.Formatters
import io.github.f10w.today.ui.MainActivity
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Full-Width Editorial Bento AppWidget (runs in launcher process, 0 MB resident RAM).
 * - Top strip: Editorial day number + month/weekday + progress pill + refresh & 1-tap '+' quick-add.
 * - Center hero: Full-width interactive circular-checkbox Todo checklist (never squeezed by a side rail).
 * - Bottom twin Monet capsules: Left 24h micro-sparkline + screen time | Right battery + live ETA.
 */
class TodayWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        updateWidget(context, appWidgetManager, appWidgetId)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val app = context.applicationContext as? TodayApp ?: return
        when (intent.action) {
            ACTION_TOGGLE_TODO -> {
                val todoId = intent.getLongExtra(EXTRA_TODO_ID, -1L)
                if (todoId > 0L) {
                    app.repository.toggleTodo(todoId)
                    TodoStatusBarNotifier.sync(app, app.repository)
                    requestUpdate(context)
                }
            }
            ACTION_REFRESH -> {
                UsageCollector.sync(app, app.repository)
                val snap = BatteryCollector.captureSnapshot(app)
                if (snap != null) {
                    app.repository.saveBatterySamples(listOf(snap))
                    app.repository.computeAndTrackBatteryEta(snap, recordSnapshot = true)
                }
                TodoStatusBarNotifier.sync(app, app.repository)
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
            val eta = repo.computeAndTrackBatteryEta(liveBat, recordSnapshot = false)

            val opts = mgr.getAppWidgetOptions(widgetId)
            val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 280)
            val compactWidth = minW in 1..215

            val views = RemoteViews(context.packageName, R.layout.widget_today)

            // 1. Top Editorial Date Anchor
            val localDate = LocalDate.now()
            val locale = Locale.getDefault()
            val dayStr = String.format(Locale.US, "%02d", localDate.dayOfMonth)
            val monthWeekStr = if (locale.language == "zh") {
                localDate.format(DateTimeFormatter.ofPattern("M月 · E", locale))
            } else {
                localDate.format(DateTimeFormatter.ofPattern("MMM · EEE", locale))
            }
            views.setTextViewText(R.id.widget_day_num, dayStr)
            views.setTextViewText(R.id.widget_month_week, monthWeekStr)

            // 2. Todo Progress Pill
            val activeTodos = dash.todos.filter { it.rolledOutToDay == null }
            val doneCount = activeTodos.count { it.isDone }
            val allDone = activeTodos.isNotEmpty() && doneCount == activeTodos.size
            val badgeText = if (allDone) "✓ $doneCount/${activeTodos.size}" else "$doneCount/${activeTodos.size}"
            views.setTextViewText(R.id.widget_todo_count, badgeText)
            views.setTextColor(
                R.id.widget_todo_count,
                ContextCompat.getColor(
                    context,
                    if (allDone) R.color.widget_green else R.color.widget_text_accent
                )
            )

            // 3. Bottom Left Capsule: 24h Rhythm Micro-Sparkline + Screen Time
            if (compactWidth) {
                views.setViewVisibility(R.id.widget_sparkline, View.GONE)
            } else {
                views.setViewVisibility(R.id.widget_sparkline, View.VISIBLE)
                val accentColor = ContextCompat.getColor(context, R.color.widget_text_accent)
                val idleColor = (ContextCompat.getColor(context, R.color.widget_text_secondary) and 0x00FFFFFF) or 0x33000000
                val sparkBmp = renderSparklineBitmap(
                    hourlyMs = dash.hourlyUsageMs,
                    activeBucket = LocalTime.now().hour / 2,
                    barColor = accentColor,
                    idleColor = idleColor
                )
                views.setImageViewBitmap(R.id.widget_sparkline, sparkBmp)
            }
            views.setTextViewText(R.id.widget_screen_time, Formatters.formatDurationShort(dash.summary.screenOnMs))

            // 4. Bottom Right Capsule: Battery Vector Icon + % + Compact Live ETA
            val isCharging = liveBat != null && BatteryConst.isChargingLike(liveBat.status)
            val batText = liveBat?.let { "${it.level}%" } ?: "--%"
            val batIconRes = if (isCharging) R.drawable.ic_widget_battery_charging else R.drawable.ic_widget_battery
            val batColor = when {
                liveBat == null -> ContextCompat.getColor(context, R.color.widget_text_secondary)
                isCharging -> ContextCompat.getColor(context, R.color.widget_green)
                liveBat.level <= 20 -> ContextCompat.getColor(context, R.color.widget_coral)
                else -> ContextCompat.getColor(context, R.color.widget_text_primary)
            }
            views.setImageViewResource(R.id.widget_battery_icon, batIconRes)
            views.setTextViewText(R.id.widget_battery, batText)
            views.setTextColor(R.id.widget_battery, batColor)

            val compactEta = if (compactWidth) {
                null
            } else {
                when (eta?.mode) {
                    BatteryEtaMode.CHARGE_TO_100 ->
                        eta.remainingMs?.let { "· ${Formatters.formatEtaDurationShort(it)}满" }
                    BatteryEtaMode.DISCHARGE_TO_20 ->
                        eta.remainingMs?.let { "· 余${Formatters.formatEtaDurationShort(it)}" }
                    BatteryEtaMode.ALREADY_FULL -> "· 已满"
                    BatteryEtaMode.BELOW_20 -> "· 偏低"
                    null -> null
                }
            }
            if (compactEta != null) {
                views.setViewVisibility(R.id.widget_battery_eta, View.VISIBLE)
                views.setTextViewText(R.id.widget_battery_eta, compactEta)
            } else {
                views.setViewVisibility(R.id.widget_battery_eta, View.GONE)
            }

            // 5. Targeted Click Actions
            val openTodoIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_TODO)
            }
            val openTodoPi = PendingIntent.getActivity(
                context, 10, openTodoIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_header, openTodoPi)

            val openUsageIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_USAGE)
            }
            val openUsagePi = PendingIntent.getActivity(
                context, 11, openUsageIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_pill_usage, openUsagePi)

            val openBatIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_BATTERY)
            }
            val openBatPi = PendingIntent.getActivity(
                context, 15, openBatIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_pill_battery, openBatPi)

            val quickAddIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_TODO)
                putExtra(MainActivity.EXTRA_FOCUS_ADD_TODO, true)
            }
            val quickAddPi = PendingIntent.getActivity(
                context, 12, quickAddIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_add, quickAddPi)
            views.setOnClickPendingIntent(R.id.widget_empty, quickAddPi)

            val refreshIntent = Intent(context, TodayWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPi = PendingIntent.getBroadcast(
                context, 13, refreshIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshPi)

            // RemoteViewsService for full-width scrollable Todo list
            val svcIntent = Intent(context, TodayWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            views.setRemoteAdapter(R.id.widget_todo_list, svcIntent)
            views.setEmptyView(R.id.widget_todo_list, R.id.widget_empty)

            val toggleTemplate = Intent(context, TodayWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_TODO
            }
            val togglePi = PendingIntent.getBroadcast(
                context,
                14,
                toggleTemplate,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            views.setPendingIntentTemplate(R.id.widget_todo_list, togglePi)

            mgr.updateAppWidget(widgetId, views)
        }

        /**
         * Renders a crisp 12-bar (2-hour bucket) micro-sparkline showing today's usage rhythm.
         * Tiny transient bitmap (~12 KB), zero resident memory overhead.
         */
        private fun renderSparklineBitmap(
            hourlyMs: LongArray,
            activeBucket: Int,
            barColor: Int,
            idleColor: Int
        ): Bitmap {
            val w = 120
            val h = 36
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)

            val buckets = LongArray(12)
            for (i in 0 until minOf(24, hourlyMs.size)) {
                buckets[i / 2] += hourlyMs[i]
            }
            val maxVal = maxOf(buckets.maxOrNull() ?: 0L, 15L * 60L * 1000L)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val slotW = w / 12f
            val barW = slotW * 0.56f
            val radius = barW / 2f
            val rect = RectF()

            for (i in 0 until 12) {
                val frac = (buckets[i].toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                val barH = if (buckets[i] > 0L) {
                    maxOf(8f, frac * (h - 4f))
                } else {
                    5f
                }
                val cx = i * slotW + slotW / 2f
                rect.set(cx - barW / 2f, h - barH, cx + barW / 2f, h.toFloat())
                paint.color = when {
                    buckets[i] <= 0L -> idleColor
                    i == activeBucket -> barColor
                    else -> (barColor and 0x00FFFFFF) or 0x99000000.toInt()
                }
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            return bmp
        }
    }
}
