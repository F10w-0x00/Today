package io.github.f10w.today.widget

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.content.ContextCompat
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodoItem

class TodayWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        TodoRemoteViewsFactory(applicationContext)
}

private class TodoRemoteViewsFactory(
    private val context: Context
) : RemoteViewsService.RemoteViewsFactory {

    private var todos: List<TodoItem> = emptyList()

    override fun onCreate() {}

    override fun onDataSetChanged() {
        val app = context.applicationContext as? TodayApp ?: return
        val today = DayKey.today()
        app.repository.applyTodoRolloverIfNeeded(today)
        todos = app.repository.getTodosForDay(today).filter { it.rolledOutToDay == null }
    }

    override fun onDestroy() {
        todos = emptyList()
    }

    override fun getCount(): Int = todos.size

    override fun getViewAt(position: Int): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.widget_todo_item)
        val item = todos.getOrNull(position) ?: return rv

        rv.setImageViewResource(
            R.id.widget_item_check,
            if (item.isDone) R.drawable.ic_widget_check_on else R.drawable.ic_widget_check_off
        )
        rv.setTextViewText(R.id.widget_item_title, item.title)
        rv.setTextColor(
            R.id.widget_item_title,
            ContextCompat.getColor(
                context,
                if (item.isDone) R.color.widget_text_secondary else R.color.widget_text_primary
            )
        )
        rv.setInt(
            R.id.widget_item_title,
            "setPaintFlags",
            if (item.isDone) Paint.STRIKE_THRU_TEXT_FLAG or Paint.ANTI_ALIAS_FLAG else Paint.ANTI_ALIAS_FLAG
        )

        val fillIn = Intent().apply {
            putExtra(TodayWidgetProvider.EXTRA_TODO_ID, item.id)
        }
        rv.setOnClickFillInIntent(R.id.widget_item_root, fillIn)
        return rv
    }

    override fun getLoadingView(): RemoteViews? = null
    override fun getViewTypeCount(): Int = 1
    override fun getItemId(position: Int): Long = todos.getOrNull(position)?.id ?: position.toLong()
    override fun hasStableIds(): Boolean = true
}
