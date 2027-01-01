package io.github.f10w.today.ui

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.collector.PrivilegeManager
import io.github.f10w.today.collector.SyncCoordinator
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatteryCycle
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.DayDashboardData
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.data.TodoItem
import io.github.f10w.today.databinding.ActivityMainBinding
import io.github.f10w.today.ui.view.BatteryCurveView
import io.github.f10w.today.widget.TodayWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: TodayApp
    private lateinit var appAdapter: AppUsageAdapter
    private lateinit var cycleAdapter: CycleChipAdapter
    private lateinit var todoAdapter: TodoAdapter
    private lateinit var todoTouchHelper: ItemTouchHelper

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appliedThemeMode: String = TodayApp.THEME_SYSTEM
    private var selectedDayKey: Int = DayKey.today()
    private var batteryCycleMode: Boolean = false
    private var selectedCycleId: Long? = null
    private var currentOverlay = BatteryCurveView.OverlayMetric.NONE
    private var lastDashboard: DayDashboardData? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as TodayApp
        appliedThemeMode = app.repository.getThemeMode()
        if (appliedThemeMode == TodayApp.THEME_AMOLED) {
            setTheme(R.style.Theme_Today_Amoled)
        }
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupHeader()
        setupUsageSection()
        setupBatterySection()
        setupTodoSection()

        binding.swipeRefresh.setOnRefreshListener {
            syncAndReload(forceDeep = true)
        }
        binding.btnGrantUsage.setOnClickListener {
            PrivilegeManager.openUsageAccessSettings(this)
        }
    }

    override fun onResume() {
        super.onResume()
        val desiredTheme = app.repository.getThemeMode()
        if (desiredTheme != appliedThemeMode) {
            recreate()
            return
        }
        updatePermissionBanner()
        syncAndReload(forceDeep = false)
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Setup Sections
    // -------------------------------------------------------------------------

    private fun setupHeader() {
        binding.btnPrevDay.setOnClickListener {
            selectedDayKey = DayKey.shiftDays(selectedDayKey, -1)
            loadSelectedDayOnly()
        }
        binding.btnNextDay.setOnClickListener {
            val today = DayKey.today()
            if (selectedDayKey < today) {
                selectedDayKey = DayKey.shiftDays(selectedDayKey, 1)
                loadSelectedDayOnly()
            }
        }
        binding.btnJumpToday.setOnClickListener {
            selectedDayKey = DayKey.today()
            loadSelectedDayOnly()
        }
        binding.btnDatePicker.setOnClickListener {
            val d = DayKey.toLocalDate(selectedDayKey)
            val dlg = DatePickerDialog(
                this,
                { _, year, month, dayOfMonth ->
                    val picked = year * 10000 + (month + 1) * 100 + dayOfMonth
                    selectedDayKey = minOf(picked, DayKey.today())
                    loadSelectedDayOnly()
                },
                d.year,
                d.monthValue - 1,
                d.dayOfMonth
            )
            dlg.datePicker.maxDate = System.currentTimeMillis()
            dlg.show()
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun setupUsageSection() {
        appAdapter = AppUsageAdapter(this)
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = appAdapter
        binding.rvApps.isNestedScrollingEnabled = false

        binding.hourlyChart.onHourSelected = { hour, durMs ->
            binding.tvHourlyReadout.text =
                String.format(Locale.getDefault(), "%02d:00–%02d:59 使用 %s", hour, hour, Formatters.formatDuration(durMs))
        }

        binding.btnToggleAllApps.setOnClickListener {
            val expanded = appAdapter.toggleShowAll()
            binding.btnToggleAllApps.text = if (expanded) getString(R.string.collapse_apps) else getString(R.string.expand_all_apps)
        }
    }

    private fun setupBatterySection() {
        cycleAdapter = CycleChipAdapter { cycle ->
            selectedCycleId = cycle.id
            renderSelectedCycle(cycle)
        }
        binding.rvCycles.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvCycles.adapter = cycleAdapter

        binding.toggleBatteryMode.check(R.id.btnModeDaily)
        binding.toggleBatteryMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            batteryCycleMode = checkedId == R.id.btnModeCycle
            renderBatteryCard(lastDashboard)
        }

        binding.chipGroupOverlay.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: R.id.chipOverlayNone
            currentOverlay = when (id) {
                R.id.chipOverlayPower -> BatteryCurveView.OverlayMetric.POWER_W
                R.id.chipOverlayCurrent -> BatteryCurveView.OverlayMetric.CURRENT_MA
                R.id.chipOverlayTemp -> BatteryCurveView.OverlayMetric.TEMP_C
                else -> BatteryCurveView.OverlayMetric.NONE
            }
            binding.batteryCurve.setOverlayMetric(currentOverlay)
        }

        binding.batteryCurve.onSampleSelected = { sample ->
            binding.tvBatteryReadout.text = formatSampleReadout(sample)
        }
    }

    private fun setupTodoSection() {
        todoAdapter = TodoAdapter(
            onToggle = { item ->
                uiScope.launch {
                    withContext(Dispatchers.IO) { app.repository.toggleTodo(item.id) }
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                    loadSelectedDayOnly()
                }
            },
            onEdit = { item -> showEditTodoDialog(item) },
            onDelete = { item ->
                uiScope.launch {
                    withContext(Dispatchers.IO) { app.repository.deleteTodo(item.id) }
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                    loadSelectedDayOnly()
                    Snackbar.make(binding.root, R.string.todo_deleted, Snackbar.LENGTH_SHORT)
                        .setAction(R.string.undo) {
                            uiScope.launch {
                                withContext(Dispatchers.IO) {
                                    app.repository.addTodo(item.targetDay, item.title)
                                }
                                TodayWidgetProvider.requestUpdate(this@MainActivity)
                                loadSelectedDayOnly()
                            }
                        }
                        .show()
                }
            },
            onStartDrag = { vh -> todoTouchHelper.startDrag(vh) },
            onOrderCommitted = { ids ->
                uiScope.launch(Dispatchers.IO) {
                    app.repository.reorderTodos(ids)
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                }
            }
        )
        binding.rvTodos.layoutManager = LinearLayoutManager(this)
        binding.rvTodos.adapter = todoAdapter
        binding.rvTodos.isNestedScrollingEnabled = false

        todoTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = todoAdapter.onItemMove(vh.bindingAdapterPosition, target.bindingAdapterPosition)

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                todoAdapter.commitCurrentOrder()
            }

            override fun isLongPressDragEnabled(): Boolean = true
        })
        todoTouchHelper.attachToRecyclerView(binding.rvTodos)

        val submitNewTodo = {
            val text = binding.etNewTodo.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                binding.etNewTodo.setText("")
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        app.repository.addTodo(selectedDayKey, text)
                    }
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                    loadSelectedDayOnly()
                }
            }
        }

        binding.btnAddTodo.setOnClickListener { submitNewTodo() }
        binding.etNewTodo.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitNewTodo()
                true
            } else {
                false
            }
        }
    }

    private fun showEditTodoDialog(item: TodoItem) {
        val input = EditText(this).apply {
            setText(item.title)
            setSelection(item.title.length)
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.edit_todo)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val updated = input.text?.toString()?.trim().orEmpty()
                if (updated.isNotEmpty()) {
                    uiScope.launch {
                        withContext(Dispatchers.IO) {
                            app.repository.updateTodoTitle(item.id, updated)
                        }
                        TodayWidgetProvider.requestUpdate(this@MainActivity)
                        loadSelectedDayOnly()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Data Sync & Render
    // -------------------------------------------------------------------------

    private fun updatePermissionBanner() {
        val hasUsage = PrivilegeManager.hasUsageAccess(this)
        binding.cardPermissionBanner.visibility = if (hasUsage) View.GONE else View.VISIBLE
    }

    private fun syncAndReload(forceDeep: Boolean) {
        uiScope.launch {
            val data = withContext(Dispatchers.IO) {
                SyncCoordinator.syncAll(this@MainActivity, app.repository, forceDeepTelemetry = forceDeep)
                app.repository.loadDashboard(selectedDayKey)
            }
            binding.swipeRefresh.isRefreshing = false
            renderDashboard(data)
        }
    }

    private fun loadSelectedDayOnly() {
        uiScope.launch {
            val data = withContext(Dispatchers.IO) {
                app.repository.loadDashboard(selectedDayKey)
            }
            renderDashboard(data)
        }
    }

    private fun renderDashboard(data: DayDashboardData) {
        lastDashboard = data
        val today = DayKey.today()
        binding.btnDatePicker.text = DayKey.formatDisplay(data.dayKey)
        binding.btnNextDay.isEnabled = data.dayKey < today
        binding.btnNextDay.alpha = if (data.dayKey < today) 1.0f else 0.35f
        binding.btnJumpToday.visibility = if (data.dayKey == today) View.GONE else View.VISIBLE

        // 1. Overview 4 metrics
        binding.tvMetricScreenTime.text = Formatters.formatDuration(data.summary.screenOnMs)
        binding.tvMetricUnlocks.text = "${data.summary.unlockCount}"
        binding.tvMetricBattery.text = "+${data.summary.totalChargedPct}% / -${data.summary.totalDrainedPct}%"
        val activeTodos = data.todos.filter { it.rolledOutToDay == null }
        val doneTodos = activeTodos.count { it.isDone }
        binding.tvMetricTodos.text = "$doneTodos/${activeTodos.size}"

        // 2. Hourly Usage & Top Apps
        binding.hourlyChart.setData(data.hourlyUsageMs)
        binding.tvHourlyReadout.text = getString(R.string.hourly_chart_hint)

        appAdapter.submitData(data.topApps, data.sessionsByPackage, data.summary.screenOnMs)
        binding.tvAppsEmpty.visibility = if (data.topApps.isEmpty()) View.VISIBLE else View.GONE
        binding.btnToggleAllApps.visibility = if (appAdapter.hasMoreThanCollapsed()) View.VISIBLE else View.GONE

        // 3. Battery Curve (Daily 24h or Per-Cycle)
        renderBatteryCard(data)

        // 4. Daily Todo list
        binding.tvTodoProgress.text = getString(R.string.todo_progress_fmt, doneTodos, activeTodos.size)
        todoAdapter.submit(data.todos)
        binding.tvTodoEmpty.visibility = if (data.todos.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderBatteryCard(data: DayDashboardData?) {
        if (data == null) return
        if (!batteryCycleMode) {
            binding.rvCycles.visibility = View.GONE
            binding.tvCycleSummary.visibility = View.GONE
            val start = DayKey.startOfDayMs(data.dayKey)
            val end = DayKey.endOfDayMs(data.dayKey)
            binding.batteryCurve.setData(data.dayBatterySamples, start, end, currentOverlay)
            binding.tvBatteryReadout.text = formatSampleReadout(data.dayBatterySamples.lastOrNull())
        } else {
            val cycles = data.recentCycles
            binding.rvCycles.visibility = if (cycles.isEmpty()) View.GONE else View.VISIBLE
            binding.tvCycleSummary.visibility = View.VISIBLE
            if (cycles.isEmpty()) {
                binding.tvCycleSummary.text = getString(R.string.no_cycles_yet)
                binding.batteryCurve.setData(emptyList(), DayKey.startOfDayMs(data.dayKey), DayKey.endOfDayMs(data.dayKey), currentOverlay)
                return
            }
            val activeCycle = cycles.firstOrNull { it.id == selectedCycleId } ?: cycles.first()
            selectedCycleId = activeCycle.id
            cycleAdapter.submit(cycles, activeCycle.id)
            renderSelectedCycle(activeCycle)
        }
    }

    private fun renderSelectedCycle(cycle: BatteryCycle) {
        uiScope.launch {
            val pts = withContext(Dispatchers.IO) {
                app.repository.getCycleSamples(cycle.id)
            }
            val endMs = cycle.endMs ?: maxOf(System.currentTimeMillis(), pts.lastOrNull()?.tsMs ?: cycle.startMs)
            binding.batteryCurve.setData(pts, cycle.startMs, endMs, currentOverlay)

            val durMs = (endMs - cycle.startMs).coerceAtLeast(1L)
            val endLvl = cycle.endLevel ?: pts.lastOrNull()?.level ?: cycle.startLevel
            val summaryParts = ArrayList<String>()
            summaryParts.add(if (cycle.isCharging) "充电 ${cycle.startLevel}%→$endLvl%" else "放电 ${cycle.startLevel}%→$endLvl%")
            summaryParts.add("耗时 ${Formatters.formatDuration(durMs)}")
            if (!cycle.isCharging) {
                summaryParts.add("亮屏 ${Formatters.formatDuration(cycle.screenOnMs)}")
                val offMs = (durMs - cycle.screenOnMs).coerceAtLeast(0L)
                val drop = (cycle.startLevel - endLvl).coerceAtLeast(0)
                if (offMs >= 30L * 60L * 1000L && drop > 0) {
                    val ratePerHour = drop.toDouble() / (durMs / 3_600_000.0)
                    summaryParts.add(String.format(Locale.US, "综合 %.1f%%/h", ratePerHour))
                }
            }
            cycle.avgPowerMw?.let { summaryParts.add("均功率 ${Formatters.formatPowerW(it)}") }
            cycle.peakTempDc?.let { summaryParts.add("峰值 ${Formatters.formatTempC(it)}") }
            binding.tvCycleSummary.text = summaryParts.joinToString(" · ")
            binding.tvBatteryReadout.text = formatSampleReadout(pts.lastOrNull())
        }
    }

    private fun formatSampleReadout(sample: BatterySample?): String {
        if (sample == null) return getString(R.string.battery_scrub_hint)
        val parts = ArrayList<String>(5)
        parts.add(Formatters.formatTimeHm(sample.tsMs))
        parts.add("${sample.level}%")
        val stateLabel = when {
            BatteryConst.isChargingLike(sample.status) -> "充电"
            sample.screenOn -> "亮屏"
            else -> "息屏"
        }
        parts.add(stateLabel)
        sample.powerMw?.let { parts.add(Formatters.formatSignedPowerW(it)) }
            ?: sample.currentUa?.let { parts.add(Formatters.formatCurrentMa(it)) }
        sample.tempDc?.let { parts.add(Formatters.formatTempC(it)) }
        return parts.joinToString(" · ")
    }
}
