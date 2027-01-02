package io.github.f10w.today.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.f10w.today.R
import io.github.f10w.today.data.BatteryCycle
import io.github.f10w.today.databinding.ItemCycleChipBinding

class CycleChipAdapter(
    private val onSelect: (BatteryCycle) -> Unit
) : RecyclerView.Adapter<CycleChipAdapter.VH>() {

    private var cycles: List<BatteryCycle> = emptyList()
    private var selectedId: Long = -1L

    fun submit(list: List<BatteryCycle>, activeId: Long?) {
        cycles = list
        selectedId = activeId ?: list.firstOrNull()?.id ?: -1L
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = cycles.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemCycleChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = cycles[position]
        val chip = holder.binding.chipCycle
        val endLvl = c.endLevel ?: c.startLevel
        val startHm = Formatters.formatTimeHm(c.startMs)
        chip.isChipIconVisible = c.isCharging
        if (c.isCharging) {
            chip.setChipIconResource(R.drawable.ic_battery_charging)
        }
        chip.text = "${c.startLevel}%→$endLvl% · $startHm"
        chip.isChecked = c.id == selectedId
        chip.setOnClickListener {
            selectedId = c.id
            notifyDataSetChanged()
            onSelect(c)
        }
    }

    class VH(val binding: ItemCycleChipBinding) : RecyclerView.ViewHolder(binding.root)
}
