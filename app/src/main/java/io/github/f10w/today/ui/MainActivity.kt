package io.github.f10w.today.ui

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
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
    private var activeTab: Int = TAB_TODO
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
            activeTab = savedInstanceState.getInt(STATE_TAB, TAB_TODO)
        } else {
            activeTab = intent?.getIntExtra(EXTRA_INITIAL_TAB, TAB_TODO) ?: TAB_TODO
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        SystemBars.applyEdgeToEdge(
            activity = this,
            themeMode = appliedThemeMode,
            rootView = binding.rootContainer,
            topInsetTarget = binding.topBar,
            bottomInsetTarget = binding.swipeRefresh
        )

        setupHeaderAndTabs()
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

        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_DAY_KEY, selectedDayKey)
        outState.putInt(STATE_TAB, activeTab)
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

    private fun handleLaunchIntent(launchIntent: Intent?) {
        if (launchIntent == null) return
        if (launchIntent.hasExtra(EXTRA_INITIAL_TAB)) {
            selectTab(launchIntent.getIntExtra(EXTRA_INITIAL_TAB, TAB_TODO))
        }
        if (launchIntent.getBooleanExtra(EXTRA_FOCUS_ADD_TODO, false)) {
            selectedDayKey = DayKey.today()
            selectTab(TAB_TODO)
            binding.etNewTodo.post {
                binding.etNewTodo.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(binding.etNewTodo, InputMethodManager.SHOW_IMPLICIT)
            }
            launchIntent.removeExtra(EXTRA_FOCUS_ADD_TODO)
        }
    }

    private fun setupHeaderAndTabs() {
        binding.tabTodo.setOnClickListener { selectTab(TAB_TODO) }
        binding.tabUsage.setOnClickListener { selectTab(TAB_USAGE) }
        binding.tabBattery.setOnClickListener { selectTab(TAB_BATTERY) }

        binding.cardQuickUsage.setOnClickListener { selectTab(TAB_USAGE) }
        binding.cardQuickBattery.setOnClickListener { selectTab(TAB_BATTERY) }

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
        val openPicker = View.OnClickListener {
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
        binding.btnDatePicker.setOnClickListener(openPicker)
        binding.tvDateLabel.setOnClickListener(openPicker)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        selectTab(activeTab)
    }

    private fun selectTab(tab: Int) {
        activeTab = tab
        if (tab != TAB_TODO) {
            hideKeyboard()
        }
        binding.scrollTodo.visibility = if (tab == TAB_TODO) View.VISIBLE else View.GONE
        binding.scrollUsage.visibility = if (tab == TAB_USAGE) View.VISIBLE else View.GONE
        binding.scrollBattery.visibility = if (tab == TAB_BATTERY) View.VISIBLE else View.GONE

        styleTab(binding.ivTabTodo, binding.tvTabTodo, tab == TAB_TODO)
        styleTab(binding.ivTabUsage, binding.tvTabUsage, tab == TAB_USAGE)
        styleTab(binding.ivTabBattery, binding.tvTabBattery, tab == TAB_BATTERY)
    }

    private fun styleTab(icon: ImageView, label: TextView, selected: Boolean) {
        val color = if (selected) {
            resolveAttrColor(androidx.appcompat.R.attr.colorPrimary, ContextCompat.getColor(this, R.color.seed_primary))
        } else {
            resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
        }
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(color))
        label.setTextColor(color)
        label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        val alpha = if (selected) 1.0f else 0.55f
        icon.alpha = alpha
        label.alpha = alpha
    }

    private fun resolveAttrColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) tv.data else fallback
    }

    private fun activeScrollView(): NestedScrollView = when (activeTab) {
        TAB_USAGE -> binding.scrollUsage
        TAB_BATTERY -> binding.scrollBattery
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

        binding.tvDateLabel.text = DayKey.formatDisplay(data.dayKey)
        binding.btnNextDay.isEnabled = data.dayKey < today
        binding.btnNextDay.alpha = if (data.dayKey < today) 1.0f else 0.30f
        binding.btnJumpToday.visibility = if (isToday) View.GONE else View.VISIBLE

        // ---- Page 1: Daily Todo + Scene-style 2-Column Quick Bento ----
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

        val screenStr = Formatters.formatDuration(data.summary.screenOnMs)
        binding.tvQuickScreenTime.text = screenStr
        binding.tvQuickUnlocks.text = "${data.summary.unlockCount}次"

        if (isToday) {
            val batLine = if (liveBat != null) {
                val bolt = if (BatteryConst.isChargingLike(liveBat.status)) "⚡ " else ""
                val volt = liveBat.voltageMv?.let { String.format(Locale.US, "  %.2fV", it / 1000.0) } ?: ""
                "$bolt${liveBat.level}%$volt"
            } else {
                "--%"
            }
            binding.tvQuickBattery.text = batLine
            val subParts = ArrayList<String>(2)
            liveBat?.powerMw?.let { Formatters.formatPowerFriendly(it) }?.let { subParts.add(it) }
            liveBat?.tempDc?.let { Formatters.formatTempC(it) }?.let { subParts.add(it) }
            binding.tvQuickPower.text = if (subParts.isNotEmpty()) {
                subParts.joinToString(" · ")
            } else if (data.summary.totalDrainedPct > 0) {
                "耗电 ${data.summary.totalDrainedPct}%"
            } else {
                "--"
            }
        } else {
            binding.tvQuickBattery.text = when {
                data.summary.totalDrainedPct > 0 -> "耗电 ${data.summary.totalDrainedPct}%"
                data.dayBatterySamples.size >= 2 ->
                    "${data.dayBatterySamples.first().level}%→${data.dayBatterySamples.last().level}%"
                else -> "--"
            }
            binding.tvQuickPower.text = if (data.summary.totalChargedPct > 0) {
                "充电 +${data.summary.totalChargedPct}%"
            } else {
                "--"
            }
        }

        // ---- Page 2: App Usage (Scene Ring + Bars + 24h + Ranking) ----
        val primaryColor = ContextCompat.getColor(this, R.color.seed_primary)
        val screenProgress = (data.summary.screenOnMs.toFloat() / (8f * 3_600_000f)).coerceIn(0f, 1f)
        val unlockProgress = (data.summary.unlockCount.toFloat() / 120f).coerceIn(0f, 1f)

        binding.ringUsage.setState(
            progress = screenProgress,
            centerText = Formatters.formatDurationShort(data.summary.screenOnMs),
            subText = getString(R.string.metric_screen_time),
            arcColor = primaryColor
        )
        binding.tvMetricScreenTime.text = screenStr
        binding.pbScreenTime.progress = (screenProgress * 100).toInt().coerceIn(0, 100)
        binding.tvMetricUnlocks.text = "${data.summary.unlockCount}次"
        binding.pbUnlocks.progress = (unlockProgress * 100).toInt().coerceIn(0, 100)

        val topApp = data.topApps.firstOrNull()
        if (topApp != null && topApp.foregroundMs > 0L) {
            val topLabel = resolveQuickAppLabel(topApp.packageName, data.cachedAppLabels)
            val topShare = ((topApp.foregroundMs * 100L) / maxOf(data.summary.screenOnMs, topApp.foregroundMs, 1L)).toInt()
            binding.tvTopAppHint.visibility = View.VISIBLE
            binding.tvTopAppHint.text = "最多 · $topLabel ${Formatters.formatDurationShort(topApp.foregroundMs)} ($topShare%)"
        } else {
            binding.tvTopAppHint.visibility = View.GONE
        }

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

        // ---- Page 3: Battery Ring + Icon Telemetry + Curve ----
        val greenColor = ContextCompat.getColor(this, R.color.accent_green)
        val coralColor = ContextCompat.getColor(this, R.color.accent_coral)

        if (isToday && liveBat != null) {
            val isCharging = BatteryConst.isChargingLike(liveBat.status)
            val ringColor = when {
                isCharging -> greenColor
                liveBat.level <= 20 -> coralColor
                else -> primaryColor
            }
            binding.ringBattery.setState(
                progress = liveBat.level / 100f,
                centerText = "${liveBat.level}%",
                subText = if (isCharging) getString(R.string.legend_charge) else getString(R.string.metric_battery_now),
                arcColor = ringColor
            )
            binding.tvBatRow1.text = liveBat.powerMw?.let { Formatters.formatPowerFriendly(it) }
                ?: liveBat.currentUa?.let { Formatters.formatCurrentFriendly(it) }
                ?: if (isCharging) "正在充电" else "放电中"

            val voltStr = liveBat.voltageMv?.let { String.format(Locale.US, "%.2fV", it / 1000.0) }
            val dayFlow = buildString {
                if (data.summary.totalChargedPct > 0) append("+${data.summary.totalChargedPct}%")
                if (data.summary.totalDrainedPct > 0) {
                    if (isNotEmpty()) append(" / ")
                    append("-${data.summary.totalDrainedPct}%")
                }
            }
            binding.tvBatRow2.text = listOfNotNull(voltStr, dayFlow.ifEmpty { null })
                .joinToString(" · ")
                .ifEmpty { "${liveBat.level}%" }

            binding.ivBatRow3.setImageResource(R.drawable.ic_temp)
            binding.tvBatRow3.text = liveBat.tempDc?.let { Formatters.formatTempC(it) } ?: "--℃"
        } else {
            val drained = data.summary.totalDrainedPct
            val charged = data.summary.totalChargedPct
            binding.ringBattery.setState(
                progress = (drained / 100f).coerceIn(0f, 1f),
                centerText = if (drained > 0) "-${drained}%" else "--",
                subText = getString(R.string.metric_battery_past),
                arcColor = primaryColor
            )
            binding.tvBatRow1.text = if (drained > 0) "耗电 ${drained}%" else "--"
            binding.tvBatRow2.text = if (charged > 0) "充电 +${charged}%" else "--"
            binding.ivBatRow3.setImageResource(R.drawable.ic_cycle)
            binding.tvBatRow3.text = "${data.recentCycles.size} 次循环"
        }

        renderBatteryCard(data)
    }

    private fun resolveQuickAppLabel(pkg: String, cached: Map<String, String>): String {
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai)?.toString() ?: cached[pkg] ?: AppUsageAdapter.fallbackPackageLabel(pkg)
        } catch (_: Throwable) {
            cached[pkg] ?: AppUsageAdapter.fallbackPackageLabel(pkg)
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
        const val TAB_TODO = 0
        const val TAB_USAGE = 1
        const val TAB_BATTERY = 2

        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        const val EXTRA_FOCUS_ADD_TODO = "extra_focus_add_todo"

        private const val STATE_DAY_KEY = "state_day_key"
        private const val STATE_TAB = "state_tab"
    }
}
