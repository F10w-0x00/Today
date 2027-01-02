package io.github.f10w.today.ui

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.collector.BatteryCollector
import io.github.f10w.today.collector.PrivilegeManager
import io.github.f10w.today.collector.SyncCoordinator
import io.github.f10w.today.data.BatteryConst
import io.github.f10w.today.data.BatteryCycle
import io.github.f10w.today.data.BatteryEtaEstimate
import io.github.f10w.today.data.BatteryEtaMode
import io.github.f10w.today.data.BatterySample
import io.github.f10w.today.data.CalibrationConfidence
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
    private var appliedMonetEnabled: Boolean = true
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
        appliedMonetEnabled = app.repository.isMonetEnabled()
        TodayApp.applyActivityTheme(this, appliedThemeMode, appliedMonetEnabled)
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

        val primaryColor = resolvePrimaryColor()
        binding.swipeRefresh.setColorSchemeColors(primaryColor)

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
        val desiredMonet = app.repository.isMonetEnabled()
        if (desiredTheme != appliedThemeMode || desiredMonet != appliedMonetEnabled) {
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

        styleTab(binding.bgTabTodo, binding.ivTabTodo, binding.tvTabTodo, tab == TAB_TODO)
        styleTab(binding.bgTabUsage, binding.ivTabUsage, binding.tvTabUsage, tab == TAB_USAGE)
        styleTab(binding.bgTabBattery, binding.ivTabBattery, binding.tvTabBattery, tab == TAB_BATTERY)
    }

    private fun styleTab(pill: View, icon: ImageView, label: TextView, selected: Boolean) {
        val color = if (selected) {
            resolvePrimaryColor()
        } else {
            resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
        }
        pill.setBackgroundResource(if (selected) R.drawable.bg_tab_pill else 0)
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(color))
        label.setTextColor(color)
        label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        val alpha = if (selected) 1.0f else 0.58f
        icon.alpha = alpha
        label.alpha = alpha
    }

    private fun resolvePrimaryColor(): Int =
        MaterialColors.getColor(
            this,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(this, R.color.seed_primary)
        )

    private fun resolveAttrColor(attr: Int, fallback: Int): Int =
        MaterialColors.getColor(this, attr, fallback)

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

        binding.cardBatteryEta.setOnClickListener {
            lastDashboard?.batteryEta?.let { showEtaCalibrationDialog(it) }
        }
    }

    private fun showEtaCalibrationDialog(eta: BatteryEtaEstimate) {
        val lines = ArrayList<String>()
        when (eta.mode) {
            BatteryEtaMode.CHARGE_TO_100 -> {
                val rem = eta.remainingMs?.let { Formatters.formatEtaDuration(it) } ?: "--"
                val clock = eta.estimatedAtMs?.let { Formatters.formatEtaClock(it) } ?: "--"
                lines.add("当前目标：充至 100%（约 $rem，预计 $clock）")
                eta.secPerPct?.let {
                    lines.add(String.format(Locale.US, "综合充电速率：约 %.1f 分钟/1%%", it / 60.0))
                }
            }
            BatteryEtaMode.DISCHARGE_TO_20 -> {
                val rem = eta.remainingMs?.let { Formatters.formatEtaDuration(it) } ?: "--"
                val clock = eta.estimatedAtMs?.let { Formatters.formatEtaClock(it) } ?: "--"
                lines.add("当前目标：降至 20%（约 $rem，预计 $clock）")
                eta.ratePerHourPct?.let {
                    lines.add(String.format(Locale.US, "综合耗电速率：约 %.1f%%/小时", it))
                }
            }
            BatteryEtaMode.ALREADY_FULL -> lines.add("当前状态：已充满 (100%)")
            BatteryEtaMode.BELOW_20 -> lines.add("当前状态：已低于 20% (${eta.currentLevel}%)")
        }

        val statusText = when (eta.confidence) {
            CalibrationConfidence.CALIBRATED -> "已校准"
            CalibrationConfidence.CALIBRATING -> "持续校准中"
            CalibrationConfidence.LEARNING -> "样本积累中"
        }
        val accText = eta.accuracyPct?.let { " · 准度 $it%" } ?: ""
        lines.add("校准状态：$statusText$accText")
        lines.add(
            String.format(
                Locale.US,
                "已学习分段：%d · 闭环回验：%d 次 · 修正系数 ×%.2f",
                eta.learnedSamples,
                eta.verifiedPredictions,
                eta.biasFactor
            )
        )
        lines.add("估算有效容量：约 ${eta.effectiveCapacityMah} mAh")

        val drainDetails = ArrayList<String>(2)
        eta.screenOnDrainPctPerHour?.let {
            drainDetails.add(String.format(Locale.US, "亮屏 %.1f%%/时", it))
        }
        eta.standbyDrainPctPerHour?.let {
            drainDetails.add(String.format(Locale.US, "待机 %.1f%%/时", it))
        }
        if (drainDetails.isNotEmpty()) {
            lines.add("历史耗电画像：${drainDetails.joinToString(" · ")}")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.eta_dialog_title)
            .setMessage(lines.joinToString("\n"))
            .setNeutralButton(R.string.eta_reset_btn) { _, _ ->
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        app.repository.resetBatteryEtaCalibration()
                        app.repository.bootstrapBatteryEtaIfNeeded()
                    }
                    Toast.makeText(this@MainActivity, R.string.eta_reset_done, Toast.LENGTH_SHORT).show()
                    loadSelectedDayOnly()
                }
            }
            .setPositiveButton(R.string.eta_ok_btn, null)
            .show()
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
                val eta = if (selectedDayKey == DayKey.today()) {
                    app.repository.computeAndTrackBatteryEta(bat, recordSnapshot = true)
                } else {
                    null
                }
                dash.copy(batteryEta = eta) to bat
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
                val eta = if (selectedDayKey == DayKey.today()) {
                    app.repository.computeAndTrackBatteryEta(bat, recordSnapshot = false)
                } else {
                    null
                }
                dash.copy(batteryEta = eta) to bat
            }
            lastLiveBattery = liveBat
            renderDashboard(data, liveBat)
        }
    }

    private fun renderDashboard(data: DayDashboardData, liveBat: BatterySample?) {
        lastDashboard = data
        val today = DayKey.today()
        val isToday = data.dayKey == today
        val primaryColor = resolvePrimaryColor()
        val greenColor = ContextCompat.getColor(this, R.color.accent_green)
        val greenSoft = ContextCompat.getColor(this, R.color.accent_green_soft)
        val coralColor = ContextCompat.getColor(this, R.color.accent_coral)
        val coralSoft = ContextCompat.getColor(this, R.color.accent_coral_soft)
        val defaultBadgeBg = resolveAttrColor(R.attr.todayIconBadgeBg, ContextCompat.getColor(this, R.color.icon_badge_bg))

        binding.tvDateLabel.text = DayKey.formatDisplay(data.dayKey)
        binding.btnNextDay.isEnabled = data.dayKey < today
        binding.btnNextDay.alpha = if (data.dayKey < today) 1.0f else 0.30f
        binding.btnJumpToday.visibility = if (isToday) View.GONE else View.VISIBLE

        // ---- Page 1: Daily Todo + Polished 2-Column Quick Bento ----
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
        binding.tvQuickUnlocks.text = "解锁 ${data.summary.unlockCount}次"

        if (isToday && liveBat != null) {
            val isCharging = BatteryConst.isChargingLike(liveBat.status)
            val isLow = !isCharging && liveBat.level <= 20

            val iconRes = if (isCharging) R.drawable.ic_battery_charging else R.drawable.ic_battery
            val iconTint = when {
                isCharging -> greenColor
                isLow -> coralColor
                else -> primaryColor
            }
            val badgeBg = when {
                isCharging -> greenSoft
                isLow -> coralSoft
                else -> defaultBadgeBg
            }
            binding.ivQuickBattery.setImageResource(iconRes)
            ImageViewCompat.setImageTintList(binding.ivQuickBattery, ColorStateList.valueOf(iconTint))
            ViewCompat.setBackgroundTintList(binding.badgeQuickBattery, ColorStateList.valueOf(badgeBg))

            binding.tvQuickBattery.text = "${liveBat.level}%"

            val wattage = liveBat.powerMw?.takeIf { kotlin.math.abs(it) >= 100 }?.let { Formatters.formatPowerW(it) }
            if (wattage != null) {
                binding.tvQuickBatteryMeta.visibility = View.VISIBLE
                binding.tvQuickBatteryMeta.text = wattage
                binding.tvQuickBatteryMeta.setTextColor(
                    if (isCharging) greenColor
                    else resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
                )
            } else {
                binding.tvQuickBatteryMeta.visibility = View.GONE
            }

            val eta = data.batteryEta
            binding.tvQuickPower.text = when (eta?.mode) {
                BatteryEtaMode.CHARGE_TO_100 ->
                    eta.remainingMs?.let { "约 ${Formatters.formatEtaDurationShort(it)} 充满" } ?: "充电中"
                BatteryEtaMode.DISCHARGE_TO_20 ->
                    eta.remainingMs?.let { "至20% 约 ${Formatters.formatEtaDurationShort(it)}" } ?: "使用中"
                BatteryEtaMode.ALREADY_FULL -> {
                    val temp = liveBat.tempDc?.let { " · ${Formatters.formatTempC(it)}" } ?: ""
                    "已充满$temp"
                }
                BatteryEtaMode.BELOW_20 -> {
                    val temp = liveBat.tempDc?.let { " · ${Formatters.formatTempC(it)}" } ?: ""
                    "电量偏低$temp"
                }
                null -> {
                    val subParts = ArrayList<String>(2)
                    liveBat.powerMw?.let { Formatters.formatPowerFriendly(it) }?.let { subParts.add(it) }
                    liveBat.tempDc?.let { Formatters.formatTempC(it) }?.let { subParts.add(it) }
                    subParts.joinToString(" · ").ifEmpty { "--" }
                }
            }
        } else {
            binding.ivQuickBattery.setImageResource(R.drawable.ic_battery)
            ImageViewCompat.setImageTintList(binding.ivQuickBattery, ColorStateList.valueOf(primaryColor))
            ViewCompat.setBackgroundTintList(binding.badgeQuickBattery, ColorStateList.valueOf(defaultBadgeBg))
            binding.tvQuickBatteryMeta.visibility = View.GONE
            binding.tvQuickBattery.text = when {
                data.summary.totalDrainedPct > 0 -> "-${data.summary.totalDrainedPct}%"
                data.dayBatterySamples.size >= 2 ->
                    "${data.dayBatterySamples.first().level}%→${data.dayBatterySamples.last().level}%"
                else -> "--"
            }
            binding.tvQuickPower.text = if (data.summary.totalChargedPct > 0) {
                "充电 +${data.summary.totalChargedPct}%"
            } else {
                "历史电量"
            }
        }

        // ---- Page 2: App Usage (Scene Ring + Bars + 24h + Ranking) ----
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

        // ---- Page 3: Battery Ring + Telemetry + Self-Calibrating ETA Card + Curve ----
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
            binding.ivBatRow1.setImageResource(if (isCharging) R.drawable.ic_battery_charging else R.drawable.ic_bolt)
            ImageViewCompat.setImageTintList(binding.ivBatRow1, ColorStateList.valueOf(ringColor))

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

            renderBatteryEtaCard(data.batteryEta, primaryColor, greenColor, greenSoft, coralColor, coralSoft, defaultBadgeBg)
        } else {
            val drained = data.summary.totalDrainedPct
            val charged = data.summary.totalChargedPct
            binding.ringBattery.setState(
                progress = (drained / 100f).coerceIn(0f, 1f),
                centerText = if (drained > 0) "-${drained}%" else "--",
                subText = getString(R.string.metric_battery_past),
                arcColor = primaryColor
            )
            binding.ivBatRow1.setImageResource(R.drawable.ic_bolt)
            ImageViewCompat.setImageTintList(binding.ivBatRow1, ColorStateList.valueOf(primaryColor))
            binding.tvBatRow1.text = if (drained > 0) "耗电 ${drained}%" else "--"
            binding.tvBatRow2.text = if (charged > 0) "充电 +${charged}%" else "--"
            binding.ivBatRow3.setImageResource(R.drawable.ic_cycle)
            binding.tvBatRow3.text = "${data.recentCycles.size} 次循环"
            binding.cardBatteryEta.visibility = View.GONE
        }

        renderBatteryCard(data)
    }

    private fun renderBatteryEtaCard(
        eta: BatteryEtaEstimate?,
        primaryColor: Int,
        greenColor: Int,
        greenSoft: Int,
        coralColor: Int,
        coralSoft: Int,
        defaultBadgeBg: Int
    ) {
        if (eta == null) {
            binding.cardBatteryEta.visibility = View.GONE
            return
        }
        binding.cardBatteryEta.visibility = View.VISIBLE

        when (eta.mode) {
            BatteryEtaMode.CHARGE_TO_100 -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_battery_charging)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(greenColor))
                ViewCompat.setBackgroundTintList(binding.badgeBatEta, ColorStateList.valueOf(greenSoft))

                val dur = eta.remainingMs?.let { Formatters.formatEtaDuration(it) } ?: "--"
                binding.tvBatEtaTitle.text = "充至 100% · 约 $dur"
                val subParts = ArrayList<String>(2)
                eta.estimatedAtMs?.let { subParts.add("预计 ${Formatters.formatEtaClock(it)}") }
                eta.secPerPct?.let { subParts.add(String.format(Locale.US, "约 %.1f分/1%%", it / 60.0)) }
                binding.tvBatEtaSub.text = subParts.joinToString(" · ")
            }
            BatteryEtaMode.DISCHARGE_TO_20 -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_eta_clock)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(primaryColor))
                ViewCompat.setBackgroundTintList(binding.badgeBatEta, ColorStateList.valueOf(defaultBadgeBg))

                val dur = eta.remainingMs?.let { Formatters.formatEtaDuration(it) } ?: "--"
                binding.tvBatEtaTitle.text = "降至 20% · 约 $dur"
                val subParts = ArrayList<String>(2)
                eta.estimatedAtMs?.let { subParts.add("预计 ${Formatters.formatEtaClock(it)}") }
                eta.ratePerHourPct?.let { subParts.add(String.format(Locale.US, "约 %.1f%%/时", it)) }
                binding.tvBatEtaSub.text = subParts.joinToString(" · ")
            }
            BatteryEtaMode.ALREADY_FULL -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_battery_charging)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(greenColor))
                ViewCompat.setBackgroundTintList(binding.badgeBatEta, ColorStateList.valueOf(greenSoft))

                binding.tvBatEtaTitle.text = "已充满 · 100%"
                binding.tvBatEtaSub.text = "估算容量约 ${eta.effectiveCapacityMah} mAh"
            }
            BatteryEtaMode.BELOW_20 -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_battery)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(coralColor))
                ViewCompat.setBackgroundTintList(binding.badgeBatEta, ColorStateList.valueOf(coralSoft))

                binding.tvBatEtaTitle.text = "已低于 20% · 建议充电"
                binding.tvBatEtaSub.text = "当前 ${eta.currentLevel}% · 估算容量约 ${eta.effectiveCapacityMah} mAh"
            }
        }

        binding.tvBatEtaBadge.text = when {
            eta.accuracyPct != null && eta.confidence == CalibrationConfidence.CALIBRATED -> "准度 ${eta.accuracyPct}%"
            eta.confidence == CalibrationConfidence.CALIBRATED -> getString(R.string.eta_badge_calibrated)
            eta.confidence == CalibrationConfidence.CALIBRATING -> getString(R.string.eta_badge_calibrating)
            else -> getString(R.string.eta_badge_learning)
        }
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
            val eta = if (data.dayKey == DayKey.today()) data.batteryEta else null
            val forecastTs = eta?.estimatedAtMs
            val forecastLvl = if (forecastTs != null) eta.targetLevel else null
            binding.batteryCurve.setData(
                points = data.dayBatterySamples,
                startMs = start,
                endMs = end,
                overlayMetric = currentOverlay,
                forecastEndTsMs = forecastTs,
                forecastEndLevel = forecastLvl
            )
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
            sample.status == BatteryConst.STATUS_CHARGING -> "充电 ${sample.level}%"
            sample.status == BatteryConst.STATUS_FULL -> "已满 ${sample.level}%"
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
