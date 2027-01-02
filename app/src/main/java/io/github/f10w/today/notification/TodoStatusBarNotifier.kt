package io.github.f10w.today.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.f10w.today.R
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodayRepository
import io.github.f10w.today.ui.MainActivity

/**
 * Zero-resident status bar & notification shade Todo board.
 * Uses silent IMPORTANCE_LOW NotificationManager posting (NO foreground service -> 0 MB idle RAM)
 * and standard Android InboxStyle template for flawless HyperOS & Android 10–15 rendering.
 */
object TodoStatusBarNotifier {

    const val CHANNEL_ID = "today_status_bar_todo"
    const val NOTIF_ID = 7101

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_todo_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notif_channel_todo_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(ch)
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        nm.cancel(NOTIF_ID)
    }

    fun sync(context: Context, repo: TodayRepository) {
        val appCtx = context.applicationContext
        if (!repo.isStatusBarTodoEnabled() || !hasNotificationPermission(appCtx)) {
            cancel(appCtx)
            return
        }

        ensureChannel(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val today = DayKey.today()
        repo.applyTodoRolloverIfNeeded(today)
        val active = repo.getTodosForDay(today).filter { it.rolledOutToDay == null }
        val pending = active.filter { !it.isDone }
        val doneCount = active.size - pending.size

        val openTodoIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_TODO)
        }
        val openTodoPi = PendingIntent.getActivity(
            appCtx,
            30,
            openTodoIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val addTodoIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_INITIAL_TAB, MainActivity.TAB_TODO)
            putExtra(MainActivity.EXTRA_FOCUS_ADD_TODO, true)
        }
        val addTodoPi = PendingIntent.getActivity(
            appCtx,
            31,
            addTodoIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_todo)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openTodoPi)

        when {
            active.isEmpty() -> {
                builder
                    .setContentTitle(appCtx.getString(R.string.notif_todo_empty_title))
                    .setContentText(appCtx.getString(R.string.notif_todo_empty_sub))
                    .addAction(0, appCtx.getString(R.string.notif_action_add), addTodoPi)
            }
            pending.isEmpty() -> {
                builder
                    .setContentTitle(appCtx.getString(R.string.notif_todo_all_done_title))
                    .setContentText(appCtx.getString(R.string.notif_todo_all_done_sub, doneCount, active.size))
                    .addAction(0, appCtx.getString(R.string.notif_action_add), addTodoPi)
            }
            else -> {
                val top = pending.first()
                val title = top.title
                val sub = when {
                    pending.size == 1 && doneCount == 0 -> appCtx.getString(R.string.notif_todo_only_one)
                    pending.size == 1 -> appCtx.getString(R.string.notif_todo_one_left, doneCount, active.size)
                    doneCount == 0 -> appCtx.getString(R.string.notif_todo_more_only, pending.size - 1)
                    else -> appCtx.getString(R.string.notif_todo_more_left, pending.size - 1, doneCount, active.size)
                }

                val inboxTitle = if (doneCount > 0) {
                    appCtx.getString(R.string.notif_todo_big_title, doneCount, active.size)
                } else {
                    appCtx.getString(R.string.notif_todo_big_title_pending, pending.size)
                }
                val inbox = NotificationCompat.InboxStyle()
                    .setBigContentTitle(inboxTitle)
                for (item in pending.take(6)) {
                    inbox.addLine("○ ${item.title}")
                }
                if (pending.size > 6) {
                    inbox.setSummaryText(appCtx.getString(R.string.notif_todo_overflow, pending.size - 6))
                } else {
                    inbox.setSummaryText(appCtx.getString(R.string.app_name))
                }

                val completeIntent = Intent(appCtx, TodoNotificationReceiver::class.java).apply {
                    action = TodoNotificationReceiver.ACTION_COMPLETE_TOP_TODO
                    putExtra(TodoNotificationReceiver.EXTRA_TODO_ID, top.id)
                }
                val completePi = PendingIntent.getBroadcast(
                    appCtx,
                    32,
                    completeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                builder
                    .setContentTitle(title)
                    .setContentText(sub)
                    .setStyle(inbox)
                    .addAction(0, appCtx.getString(R.string.notif_action_done_top), completePi)
                    .addAction(0, appCtx.getString(R.string.notif_action_add), addTodoPi)
            }
        }

        try {
            nm.notify(NOTIF_ID, builder.build())
        } catch (_: SecurityException) {
        }
    }
}
