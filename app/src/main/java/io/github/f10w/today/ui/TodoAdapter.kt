package io.github.f10w.today.ui

import android.graphics.Paint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodoItem
import io.github.f10w.today.databinding.ItemTodoBinding
import java.util.Collections

class TodoAdapter(
    private val onToggle: (TodoItem) -> Unit,
    private val onEdit: (TodoItem) -> Unit,
    private val onDelete: (TodoItem) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
    private val onOrderCommitted: (List<Long>) -> Unit
) : RecyclerView.Adapter<TodoAdapter.VH>() {

    private val allItems = ArrayList<TodoItem>()
    private var showAll: Boolean = false

    fun submit(list: List<TodoItem>) {
        allItems.clear()
        allItems.addAll(list)
        if (allItems.size <= COLLAPSED_LIMIT) {
            showAll = false
        }
        notifyDataSetChanged()
    }

    fun setShowAll(expand: Boolean) {
        if (showAll != expand) {
            showAll = expand
            notifyDataSetChanged()
        }
    }

    fun toggleShowAll(): Boolean {
        showAll = !showAll
        notifyDataSetChanged()
        return showAll
    }

    fun isShowingAll(): Boolean = showAll

    fun totalCount(): Int = allItems.size

    fun hasMoreThanCollapsed(): Boolean = allItems.size > COLLAPSED_LIMIT

    fun hiddenCount(): Int = (allItems.size - COLLAPSED_LIMIT).coerceAtLeast(0)

    fun onItemMove(fromPos: Int, toPos: Int): Boolean {
        val visible = itemCount
        if (fromPos !in 0 until visible || toPos !in 0 until visible) return false
        if (allItems[fromPos].rolledOutToDay != null || allItems[toPos].rolledOutToDay != null) return false
        Collections.swap(allItems, fromPos, toPos)
        notifyItemMoved(fromPos, toPos)
        return true
    }

    fun commitCurrentOrder() {
        val activeIds = allItems.filter { it.rolledOutToDay == null }.map { it.id }
        if (activeIds.isNotEmpty()) onOrderCommitted(activeIds)
    }

    override fun getItemCount(): Int =
        if (showAll) allItems.size else minOf(allItems.size, COLLAPSED_LIMIT)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTodoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = allItems[position]
        val b = holder.binding
        val isRolledOut = item.rolledOutToDay != null

        b.cbDone.setOnCheckedChangeListener(null)
        b.cbDone.isChecked = item.isDone
        b.cbDone.isEnabled = !isRolledOut
        b.cbDone.setOnCheckedChangeListener { _, _ ->
            if (!isRolledOut) onToggle(item)
        }

        b.tvTitle.text = item.title
        b.tvTitle.alpha = if (item.isDone || isRolledOut) 0.48f else 1.0f
        b.tvTitle.paintFlags = if (item.isDone) {
            b.tvTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            b.tvTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        }

        // Compact inline metadata on the same single line so every todo row stays crisp and uniform.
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

        b.btnDelete.visibility = if (isRolledOut) View.GONE else View.VISIBLE
        b.ivDragHandle.visibility = if (isRolledOut) View.INVISIBLE else View.VISIBLE
        b.viewDivider.visibility = if (position == itemCount - 1) View.GONE else View.VISIBLE

        b.tvTitle.setOnClickListener { if (!isRolledOut) onEdit(item) }
        b.btnDelete.setOnClickListener { if (!isRolledOut) onDelete(item) }
        b.ivDragHandle.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !isRolledOut) {
                onStartDrag(holder)
                v.performClick()
            }
            false
        }
    }

    class VH(val binding: ItemTodoBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        const val COLLAPSED_LIMIT = 6
    }
}
