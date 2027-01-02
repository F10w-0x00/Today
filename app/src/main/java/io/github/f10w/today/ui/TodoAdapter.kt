package io.github.f10w.today.ui

import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.f10w.today.R
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodoItem
import io.github.f10w.today.databinding.ItemTodoBinding
import java.util.Collections

/**
 * Things 3 / Apple Reminders inspired calm Todo list:
 * - Circular vector check rings with subtle haptic tick
 * - Zero resting icon clutter (tap title to edit/delete, swipe to delete with Undo, long-press to drag)
 */
class TodoAdapter(
    private val onToggle: (TodoItem) -> Unit,
    private val onEdit: (TodoItem) -> Unit,
    private val onOrderCommitted: (List<Long>) -> Unit
) : RecyclerView.Adapter<TodoAdapter.VH>() {

    private val items = ArrayList<TodoItem>()

    fun submit(list: List<TodoItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun getItemAt(position: Int): TodoItem? = items.getOrNull(position)

    fun onItemMove(fromPos: Int, toPos: Int): Boolean {
        if (fromPos !in 0 until items.size || toPos !in 0 until items.size) return false
        if (items[fromPos].rolledOutToDay != null || items[toPos].rolledOutToDay != null) return false
        Collections.swap(items, fromPos, toPos)
        notifyItemMoved(fromPos, toPos)
        return true
    }

    fun commitCurrentOrder() {
        val activeIds = items.filter { it.rolledOutToDay == null }.map { it.id }
        if (activeIds.isNotEmpty()) onOrderCommitted(activeIds)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTodoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val isRolledOut = item.rolledOutToDay != null

        b.ivCheck.setImageResource(
            if (item.isDone) R.drawable.ic_todo_check_on else R.drawable.ic_todo_check_off
        )
        b.ivCheck.alpha = if (isRolledOut) 0.35f else 1.0f

        b.btnCheckZone.isEnabled = !isRolledOut
        b.btnCheckZone.setOnClickListener { v ->
            if (!isRolledOut) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggle(item)
            }
        }

        b.tvTitle.text = item.title
        b.tvTitle.alpha = if (item.isDone || isRolledOut) 0.44f else 1.0f
        b.tvTitle.paintFlags = if (item.isDone) {
            b.tvTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            b.tvTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        }

        val badgeText = when {
            isRolledOut -> "已顺延"
            item.originDay < item.targetDay -> "源自${DayKey.formatShort(item.originDay)}"
            item.isDone && item.completedMs != null -> Formatters.formatTimeHm(item.completedMs)
            else -> null
        }
        if (badgeText != null) {
            b.tvBadge.visibility = View.VISIBLE
            b.tvBadge.text = badgeText
        } else {
            b.tvBadge.visibility = View.GONE
        }

        b.viewDivider.visibility = if (position == itemCount - 1) View.GONE else View.VISIBLE

        b.tvTitle.setOnClickListener {
            if (!isRolledOut) onEdit(item)
        }
    }

    class VH(val binding: ItemTodoBinding) : RecyclerView.ViewHolder(binding.root)
}
