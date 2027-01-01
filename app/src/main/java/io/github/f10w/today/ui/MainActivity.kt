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
import io.github.f10w.today.collector.BatteryCollector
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
    private var lastLiveBattery: BatterySample? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as TodayApp
        appliedThemeMode = app.repository.getThemeMode()
        if (appliedThemeMode == TodayApp.THEME_AMOLED) {
            setTheme(R.style.Theme_Today_Amoled)
        }
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        SystemBars.applyEdgeToEdge(
            activity = this,
            themeMode = appliedThemeMode,
            rootView = binding.rootContainer,
            topInsetTarget = binding.topBar,
            bottomInsetTarget = binding.scrollContent
        )

        setupHeader()
        setupTodoSection()
        setupUsageSection()
        setupBatterySection()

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
            todoAdapter.setShowAll(false)
            loadSelectedDayOnly()
        }
        binding.btnNextDay.setOnClickListener {
            val today = DayKey.today()
            if (selectedDayKey < today) {
                selectedDayKey = DayKey.shiftDays(selectedDayKey, 1)
                todoAdapter.setShowAll(false)
                loadSelectedDayOnly()
            }
        }
        binding.btnJumpToday.setOnClickListener {
            selectedDayKey = DayKey.today()
            todoAdapter.setShowAll(false)
            loadSelectedDayOnly()
        }
        binding.btnDatePicker.setOnClickListener {
            val d = DayKey.toLocalDate(selectedDayKey)
            val dlg = DatePickerDialog(
                this,
                { _, year, month, dayOfMonth ->
                    val picked = year * 10000 + (month + 1) * 100 + dayOfMonth
                    selectedDayKey = minOf(picked, DayKey.today())
                    todoAdapter.setShowAll(false)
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

        binding.btnToggleAllTodos.setOnClickListener {
            todoAdapter.toggleShowAll()
            updateTodoToggleButton()
        }

        val submitNewTodo = {
            val text = binding.etNewTodo.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                binding.etNewTodo.setText("")
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        app.repository.addTodo(selectedDayKey, text)
                    }
                    if (todoAdapter.totalCount() >= TodoAdapter.COLLAPSED_LIMIT) {
                        todoAdapter.setShowAll(true)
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

    private fun setupUsageSection() {
        appAdapter = AppUsageAdapter(this)
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = appAdapter
        binding.rvApps.isNestedScrollingEnabled = false

        binding.hourlyChart.onHourSelected = { hour, durMs ->
            binding.tvHourlyReadout.text = if (durMs > 0L) {
                String.format(Locale.getDefault(), "%02d:00–%02d:59 · 用了 %s", hour, hour, Formatters.formatDuration(durMs))
            } else {
                String.format(Locale.getDefault(), "%02d:00–%02d:59 · 未使用手机", hour, hour)
            }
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
            val (data, liveBat) = withContext(Dispatchers.IO) {
                SyncCoordinator.syncAll(this@MainActivity, app.repository, forceDeepTelemetry = forceDeep)
                val dash = app.repository.loadDashboard(selectedDayKey)
                val bat = BatteryCollector.captureSnapshot(this@MainActivity)
                    ?: dash.dayBatterySamples.lastOrNull()
                dash to bat
            }
            binding.swipeRefresh.isRefreshing = false
            lastLiveBattery = liveBat
            renderDashboard(data, liveBat)
        }
    }

    private fun loadSelectedDayOnly() {
        uiScope.launch {
            val (data, liveBat) = withContext(Dispatchers.IO) {
                val dash = app.repository.loadDashboard(selectedDayKey)
                val bat = if (selectedDayKey == DayKey.today()) {
                    BatteryCollector.captureSnapshot(this@MainActivity)
                        ?: dash.dayBatterySamples.lastOrNull()
                } else {
                    dash.dayBatterySamples.lastOrNull()
                }
                dash to bat
            }
            lastLiveBattery = liveBat
            renderDashboard(data, liveBat)
        }
    }

    private fun renderDashboard(data: DayDashboardData, liveBat: BatterySample?) {
        lastDashboard = data
        val today = DayKey.today()
        val isToday = data.dayKey == today

        binding.btnDatePicker.text = DayKey.formatDisplay(data.dayKey)
        binding.btnNextDay.isEnabled = data.dayKey < today
        binding.btnNextDay.alpha = if (data.dayKey < today) 1.0f else 0.35f
        binding.btnJumpToday.visibility = if (isToday) View.GONE else View.VISIBLE

        // 1. Glanceable 3-metric strip (friendly everyday labels)
        binding.tvMetricScreenTimeLabel.setText(if (isToday) R.string.metric_screen_time else R.string.metric_screen_time_past)
        binding.tvMetricScreenTime.text = Formatters.formatDuration(data.summary.screenOnMs)
        binding.tvMetricUnlocks.text = "${data.summary.unlockCount} 次"

        if (isToday) {
            binding.tvMetricBatteryLabel.setText(R.string.metric_battery_now)
            binding.tvMetricBattery.text = if (liveBat != null) {
                when (liveBat.status) {
                    BatteryConst.STATUS_CHARGING -> "⚡ ${liveBat.level}%"
                    BatteryConst.STATUS_FULL -> "${liveBat.level}% 已满"
                    else -> "${liveBat.level}%"
                }
            } else {
                "--%"
            }
        } else {
            binding.tvMetricBatteryLabel.setText(R.string.metric_battery_past)
            binding.tvMetricBattery.text = when {
                data.summary.totalDrainedPct > 0 -> "${data.summary.totalDrainedPct}%"
                data.dayBatterySamples.size >= 2 ->
                    "${data.dayBatterySamples.first().level}%→${data.dayBatterySamples.last().level}%"
                data.dayBatterySamples.size == 1 -> "${data.dayBatterySamples.first().level}%"
                else -> "暂无"
            }
        }

        // 2. Hero Center: Daily Todo (~6 single-line items front and center)
        binding.tvTodoSectionTitle.setText(if (isToday) R.string.section_daily_todo else R.string.section_daily_todo_past)
        val activeTodos = data.todos.filter { it.rolledOutToDay == null }
        val doneTodos = activeTodos.count { it.isDone }
        binding.tvTodoProgress.text = when {
            activeTodos.isEmpty() -> getString(R.string.todo_empty_badge)
            doneTodos == activeTodos.size -> getString(R.string.todo_all_done)
            else -> getString(R.string.todo_progress_fmt, doneTodos, activeTodos.size)
        }
        todoAdapter.submit(data.todos)
        binding.tvTodoEmpty.visibility = if (data.todos.isEmpty()) View.VISIBLE else View.GONE
        updateTodoToggleButton()

        // 3. Hourly Usage & Top Apps
        binding.hourlyChart.setData(data.hourlyUsageMs)
        binding.tvHourlyReadout.text = getString(R.string.hourly_chart_hint)

        appAdapter.submitData(data.topApps, data.sessionsByPackage, data.summary.screenOnMs)
        binding.tvAppsEmpty.visibility = if (data.topApps.isEmpty()) View.VISIBLE else View.GONE
        binding.btnToggleAllApps.visibility = if (appAdapter.hasMoreThanCollapsed()) View.VISIBLE else View.GONE

        // 4. Battery Curve (Daily 24h or Per-Cycle)
        renderBatteryCard(data)
    }

    private fun updateTodoToggleButton() {
        val hidden = todoAdapter.hiddenCount()
        if (todoAdapter.hasMoreThanCollapsed()) {
            binding.btnToggleAllTodos.visibility = View.VISIBLE
            binding.btnToggleAllTodos.text = if (todoAdapter.isShowingAll()) {
                getString(R.string.collapse_todos)
            } else {
                getString(R.string.expand_todos_fmt, hidden)
            }
        } else {
            binding.btnToggleAllTodos.visibility = View.GONE
        }
    }

    private fun renderBatteryCard(data: DayDashboardData?) {
        if (data == null) return
        if (!batteryCycleMode) {
            binding.rvCycles.visibility = View.GONE
            binding.tvCycleSummary.visibility = View.GONE
            val start = DayKey.startOfDayMs(data.dayKey)
            val end = DayKey.endOfDayMs(data.dayKey)
            binding.batteryCurve.setData(data.dayBatterySamples, start, end, currentOverlay)
            val fallbackSample = data.dayBatterySamples.lastOrNull()
                ?: if (data.dayKey == DayKey.today()) lastLiveBattery else null
            binding.tvBatteryReadout.text = formatSampleReadout(fallbackSample)
        } else {
            val cycles = data.recentCycles
            binding.rvCycles.visibility = if (cycles.isEmpty()) View.GONE else View.VISIBLE
            binding.tvCycleSummary.visibility = View.VISIBLE
            if (cycles.isEmpty()) {
                binding.tvCycleSummary.text = getString(R.string.no_cycles_yet)
                binding.batteryCurve.setData(emptyList(), DayKey.startOfDayMs(data.dayKey), DayKey.endOfDayMs(data.dayKey), currentOverlay)
                binding.tvBatteryReadout.text = getString(R.string.battery_scrub_hint)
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
            if (cycle.isCharging) {
                summaryParts.add("充电 ${cycle.startLevel}% → $endLvl%")
                summaryParts.add("用时 ${Formatters.formatDuration(durMs)}")
                cycle.avgPowerMw?.let { summaryParts.add("平均功率 ${Formatters.formatPowerW(it)}") }
                cycle.peakTempDc?.let { summaryParts.add("最高温 ${Formatters.formatTempC(it)}") }
            } else {
                summaryParts.add("从 ${cycle.startLevel}% 用到 $endLvl%")
                summaryParts.add("持续 ${Formatters.formatDuration(durMs)}（亮屏 ${Formatters.formatDuration(cycle.screenOnMs)}）")
                val offMs = (durMs - cycle.screenOnMs).coerceAtLeast(0L)
                val drop = (cycle.startLevel - endLvl).coerceAtLeast(0)
                if (offMs >= 30L * 60L * 1000L && drop > 0) {
                    val ratePerHour = drop.toDouble() / (durMs / 3_600_000.0)
                    summaryParts.add(String.format(Locale.US, "平均每小时耗电 %.1f%%", ratePerHour))
                }
                cycle.peakTempDc?.let { summaryParts.add("最高温 ${Formatters.formatTempC(it)}") }
            }
            binding.tvCycleSummary.text = summaryParts.joinToString(" · ")
            binding.tvBatteryReadout.text = formatSampleReadout(pts.lastOrNull())
        }
    }

    private fun formatSampleReadout(sample: BatterySample?): String {
        if (sample == null) return getString(R.string.battery_scrub_hint)
        val parts = ArrayList<String>(4)
        parts.add(Formatters.formatTimeHm(sample.tsMs))
        val stateLabel = when {
            sample.status == BatteryConst.STATUS_FULL -> "已充满"
            BatteryConst.isChargingLike(sample.status) -> "充电中"
            sample.screenOn -> "使用中"
            else -> "待机中"
        }
        parts.add("电量 ${sample.level}%（$stateLabel）")
        val powerText = sample.powerMw?.let { Formatters.formatPowerFriendly(it) }
            ?: sample.currentUa?.let { Formatters.formatCurrentFriendly(it) }
        if (powerText != null) parts.add(powerText)
        sample.tempDc?.let { parts.add(Formatters.formatTempC(it)) }
        return parts.joinToString(" · ")
    }
}
