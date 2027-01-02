package io.github.f10w.today.ui

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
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
    private var activeTabId: Int = R.id.nav_todo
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

        if (savedInstanceState != null) {
            selectedDayKey = savedInstanceState.getInt(STATE_DAY_KEY, DayKey.today())
            activeTabId = savedInstanceState.getInt(STATE_TAB_ID, R.id.nav_todo)
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Prevent BottomNavigationView from double-applying bottom system bar insets.
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { _, insets -> insets }

        SystemBars.applyEdgeToEdge(
            activity = this,
            themeMode = appliedThemeMode,
            rootView = binding.rootContainer,
            topInsetTarget = binding.topBar,
            bottomInsetTarget = binding.swipeRefresh,
            bottomNavContainer = binding.bottomNavContainer
        )

        setupHeader()
        setupBottomNav()
        setupTodoSection()
        setupUsageSection()
        setupBatterySection()

        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            activeScrollView().canScrollVertically(-1)
        }
        binding.swipeRefresh.setOnRefreshListener {
            syncAndReload(forceDeep = true)
        }
        binding.btnGrantUsage.setOnClickListener {
            PrivilegeManager.openUsageAccessSettings(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_DAY_KEY, selectedDayKey)
        outState.putInt(STATE_TAB_ID, activeTabId)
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

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            selectTab(item.itemId)
            true
        }
        binding.bottomNav.selectedItemId = activeTabId
        selectTab(activeTabId)
    }

    private fun selectTab(tabId: Int) {
        activeTabId = tabId
        if (tabId != R.id.nav_todo) {
            hideKeyboard()
        }
        binding.scrollTodo.visibility = if (tabId == R.id.nav_todo) View.VISIBLE else View.GONE
        binding.scrollUsage.visibility = if (tabId == R.id.nav_usage) View.VISIBLE else View.GONE
        binding.scrollBattery.visibility = if (tabId == R.id.nav_battery) View.VISIBLE else View.GONE
    }

    private fun activeScrollView(): NestedScrollView = when (activeTabId) {
        R.id.nav_usage -> binding.scrollUsage
        R.id.nav_battery -> binding.scrollBattery
        else -> binding.scrollTodo
    }

    private fun hideKeyboard() {
        currentFocus?.let { v ->
            v.clearFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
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
                    Snackbar.make(binding.pageContainer, R.string.todo_deleted, Snackbar.LENGTH_SHORT)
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

    private fun setupUsageSection() {
        appAdapter = AppUsageAdapter(this)
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = appAdapter
        binding.rvApps.isNestedScrollingEnabled = false

        binding.hourlyChart.onHourSelected = { hour, durMs ->
            binding.tvHourlyReadout.visibility = View.VISIBLE
            binding.tvHourlyReadout.text = String.format(
                Locale.getDefault(),
                "%02d:00 · %s",
                hour,
                Formatters.formatDuration(durMs)
            )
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
            showBatteryReadout(sample)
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

        // Page 1: Daily Todo
        val activeTodos = data.todos.filter { it.rolledOutToDay == null }
        val doneTodos = activeTodos.count { it.isDone }
        if (activeTodos.isEmpty()) {
            binding.tvTodoProgress.visibility = View.GONE
        } else {
            binding.tvTodoProgress.visibility = View.VISIBLE
            binding.tvTodoProgress.text = if (doneTodos == activeTodos.size) {
                getString(R.string.todo_all_done, doneTodos, activeTodos.size)
            } else {
                getString(R.string.todo_progress_fmt, doneTodos, activeTodos.size)
            }
        }
        todoAdapter.submit(data.todos)
        binding.tvTodoEmpty.visibility = if (data.todos.isEmpty()) View.VISIBLE else View.GONE

        // Page 2: App Usage
        binding.tvMetricScreenTime.text = Formatters.formatDuration(data.summary.screenOnMs)
        binding.tvMetricUnlocks.text = "${data.summary.unlockCount}次"
        binding.hourlyChart.setData(data.hourlyUsageMs)
        binding.tvHourlyReadout.visibility = View.GONE

        appAdapter.submitData(
            items = data.topApps,
            sessions = data.sessionsByPackage,
            totalMs = data.summary.screenOnMs,
            labels = data.cachedAppLabels
        )
        binding.tvAppsCount.visibility = if (data.topApps.isNotEmpty()) View.VISIBLE else View.GONE
        binding.tvAppsCount.text = "${data.topApps.size}"
        binding.tvAppsEmpty.visibility = if (data.topApps.isEmpty()) View.VISIBLE else View.GONE
        binding.btnToggleAllApps.visibility = if (appAdapter.hasMoreThanCollapsed()) View.VISIBLE else View.GONE

        // Page 3: Battery Summary + Curve
        if (isToday) {
            binding.tvMetricBatteryLabel.setText(R.string.metric_battery_now)
            binding.tvMetricBattery.text = if (liveBat != null) {
                if (liveBat.status == BatteryConst.STATUS_CHARGING) "⚡ ${liveBat.level}%" else "${liveBat.level}%"
            } else {
                "--%"
            }
            binding.tvMetricPowerLabel.setText(R.string.metric_power_now)
            binding.tvMetricPower.text = liveBat?.powerMw?.let { Formatters.formatPowerFriendly(it) }
                ?: liveBat?.tempDc?.let { Formatters.formatTempC(it) }
                ?: if (data.summary.totalDrainedPct > 0) "耗电 ${data.summary.totalDrainedPct}%" else "--"
        } else {
            binding.tvMetricBatteryLabel.setText(R.string.metric_battery_past)
            binding.tvMetricBattery.text = when {
                data.summary.totalDrainedPct > 0 -> "-${data.summary.totalDrainedPct}%"
                data.dayBatterySamples.size >= 2 ->
                    "${data.dayBatterySamples.first().level}%→${data.dayBatterySamples.last().level}%"
                data.dayBatterySamples.size == 1 -> "${data.dayBatterySamples.first().level}%"
                else -> "--"
            }
            binding.tvMetricPowerLabel.setText(R.string.metric_battery_charged)
            binding.tvMetricPower.text = if (data.summary.totalChargedPct > 0) {
                "+${data.summary.totalChargedPct}%"
            } else {
                "--"
            }
        }
        renderBatteryCard(data)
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
            showBatteryReadout(fallbackSample)
        } else {
            val cycles = data.recentCycles
            binding.rvCycles.visibility = if (cycles.isEmpty()) View.GONE else View.VISIBLE
            binding.tvCycleSummary.visibility = View.VISIBLE
            if (cycles.isEmpty()) {
                binding.tvCycleSummary.text = getString(R.string.no_cycles_yet)
                binding.batteryCurve.setData(emptyList(), DayKey.startOfDayMs(data.dayKey), DayKey.endOfDayMs(data.dayKey), currentOverlay)
                showBatteryReadout(null)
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
            val parts = ArrayList<String>()
            parts.add("${cycle.startLevel}% → $endLvl%")
            parts.add(Formatters.formatDuration(durMs))
            if (cycle.isCharging) {
                cycle.avgPowerMw?.let { parts.add(Formatters.formatPowerW(it)) }
            } else {
                parts.add("亮屏 ${Formatters.formatDuration(cycle.screenOnMs)}")
                val offMs = (durMs - cycle.screenOnMs).coerceAtLeast(0L)
                val drop = (cycle.startLevel - endLvl).coerceAtLeast(0)
                if (offMs >= 30L * 60L * 1000L && drop > 0) {
                    val ratePerHour = drop.toDouble() / (durMs / 3_600_000.0)
                    parts.add(String.format(Locale.US, "%.1f%%/时", ratePerHour))
                }
            }
            cycle.peakTempDc?.let { parts.add(Formatters.formatTempC(it)) }
            binding.tvCycleSummary.text = parts.joinToString(" · ")
            showBatteryReadout(pts.lastOrNull())
        }
    }

    private fun showBatteryReadout(sample: BatterySample?) {
        if (sample == null) {
            binding.tvBatteryReadout.visibility = View.GONE
            return
        }
        val parts = ArrayList<String>(4)
        parts.add(Formatters.formatTimeHm(sample.tsMs))
        val levelText = when {
            sample.status == BatteryConst.STATUS_CHARGING -> "⚡ ${sample.level}%"
            sample.status == BatteryConst.STATUS_FULL -> "✓ ${sample.level}%"
            else -> "${sample.level}%"
        }
        parts.add(levelText)
        val powerText = sample.powerMw?.let { Formatters.formatPowerFriendly(it) }
            ?: sample.currentUa?.let { Formatters.formatCurrentFriendly(it) }
        if (powerText != null) parts.add(powerText)
        sample.tempDc?.let { parts.add(Formatters.formatTempC(it)) }
        binding.tvBatteryReadout.text = parts.joinToString(" · ")
        binding.tvBatteryReadout.visibility = View.VISIBLE
    }

    companion object {
        private const val STATE_DAY_KEY = "state_day_key"
        private const val STATE_TAB_ID = "state_tab_id"
    }
}
