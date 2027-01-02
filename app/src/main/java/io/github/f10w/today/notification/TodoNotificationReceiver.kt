package io.github.f10w.today.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.f10w.today.TodayApp
import io.github.f10w.today.widget.TodayWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Zero-resident BroadcastReceiver for direct status-bar notification actions
 * (completes the top pending Todo without launching the UI, refreshing notification & widget).
 */
class TodoNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_COMPLETE_TOP_TODO) return
        val todoId = intent.getLongExtra(EXTRA_TODO_ID, -1L)
        if (todoId <= 0L) return
        val app = context.applicationContext as? TodayApp ?: return
        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.repository.toggleTodo(todoId)
                TodoStatusBarNotifier.sync(app, app.repository)
                TodayWidgetProvider.requestUpdate(app)
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_COMPLETE_TOP_TODO = "io.github.f10w.today.notification.ACTION_COMPLETE_TOP_TODO"
        const val EXTRA_TODO_ID = "extra_todo_id"
    }
}
