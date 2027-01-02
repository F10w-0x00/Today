package io.github.f10w.today.ui

import android.Manifest
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import io.github.f10w.today.notification.TodoStatusBarNotifier
import io.github.f10w.today.ui.view.BatteryCurveView
import io.github.f10w.today.widget.TodayWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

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

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            app.repository.setStatusBarTodoEnabled(true)
            uiScope.launch(Dispatchers.IO) {
                TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
            }
            Toast.makeText(this, "已在状态栏显示今日待办", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "未授予通知权限，可在系统设置中开启", Toast.LENGTH_SHORT).show()
        }
        updateStatusBarPinHint()
    }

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

        binding.swipeRefresh.setColorSchemeColors(resolvePrimaryColor())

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
        updateStatusBarPinHint()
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
        binding.segTodo.setOnClickListener { selectTab(TAB_TODO) }
        binding.segUsage.setOnClickListener { selectTab(TAB_USAGE) }
        binding.segBattery.setOnClickListener { selectTab(TAB_BATTERY) }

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
        binding.dateHeaderBlock.setOnClickListener {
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

        binding.btnPinStatusBar.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !TodoStatusBarNotifier.hasNotificationPermission(this)
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                app.repository.setStatusBarTodoEnabled(true)
                uiScope.launch(Dispatchers.IO) {
                    TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
                }
                updateStatusBarPinHint()
            }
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

        styleSegment(binding.segTodo, tab == TAB_TODO)
        styleSegment(binding.segUsage, tab == TAB_USAGE)
        styleSegment(binding.segBattery, tab == TAB_BATTERY)
    }

    private fun styleSegment(tv: TextView, selected: Boolean) {
        val activeColor = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface, 0xFF1B202B.toInt())
        val mutedColor = resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
        tv.setBackgroundResource(if (selected) R.drawable.bg_segment_active else 0)
        tv.setTextColor(if (selected) activeColor else mutedColor)
        tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun updateStatusBarPinHint() {
        val needsPrompt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            app.repository.isStatusBarTodoEnabled() &&
            !TodoStatusBarNotifier.hasNotificationPermission(this)
        binding.btnPinStatusBar.visibility = if (needsPrompt) View.VISIBLE else View.GONE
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
                    withContext(Dispatchers.IO) {
                        app.repository.toggleTodo(item.id)
                        TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
                    }
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                    loadSelectedDayOnly()
                }
            },
            onEdit = { item -> showEditTodoDialog(item) },
            onOrderCommitted = { ids ->
                uiScope.launch(Dispatchers.IO) {
                    app.repository.reorderTodos(ids)
                    TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
                    TodayWidgetProvider.requestUpdate(this@MainActivity)
                }
            }
        )
        binding.rvTodos.layoutManager = LinearLayoutManager(this)
        binding.rvTodos.adapter = todoAdapter
        binding.rvTodos.isNestedScrollingEnabled = false

        todoTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.START or ItemTouchHelper.END
        ) {
            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val item = todoAdapter.getItemAt(vh.bindingAdapterPosition) ?: return 0
                return if (item.rolledOutToDay != null) 0 else super.getSwipeDirs(rv, vh)
            }

            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = todoAdapter.onItemMove(vh.bindingAdapterPosition, target.bindingAdapterPosition)

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val item = todoAdapter.getItemAt(vh.bindingAdapterPosition)
                if (item != null && item.rolledOutToDay == null) {
                    deleteTodoWithUndo(item)
                } else {
                    loadSelectedDayOnly()
                }
            }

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
                        TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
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

    private fun deleteTodoWithUndo(item: TodoItem) {
        uiScope.launch {
            withContext(Dispatchers.IO) {
                app.repository.deleteTodo(item.id)
                TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
            }
            TodayWidgetProvider.requestUpdate(this@MainActivity)
            loadSelectedDayOnly()
            Snackbar.make(binding.pageContainer, R.string.todo_deleted, Snackbar.LENGTH_SHORT)
                .setAction(R.string.undo) {
                    uiScope.launch {
                        withContext(Dispatchers.IO) {
                            app.repository.addTodo(item.targetDay, item.title)
                            TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
                        }
                        TodayWidgetProvider.requestUpdate(this@MainActivity)
                        loadSelectedDayOnly()
                    }
                }
                .show()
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

        binding.btnModeDaily.setOnClickListener {
            if (batteryCycleMode) {
                batteryCycleMode = false
                updateBatteryModePills()
                renderBatteryCard(lastDashboard)
            }
        }
        binding.btnModeCycle.setOnClickListener {
            if (!batteryCycleMode) {
                batteryCycleMode = true
                updateBatteryModePills()
                renderBatteryCard(lastDashboard)
            }
        }
        updateBatteryModePills()

        binding.pillOverlayNone.setOnClickListener { selectOverlay(BatteryCurveView.OverlayMetric.NONE) }
        binding.pillOverlayPower.setOnClickListener { selectOverlay(BatteryCurveView.OverlayMetric.POWER_W) }
        binding.pillOverlayCurrent.setOnClickListener { selectOverlay(BatteryCurveView.OverlayMetric.CURRENT_MA) }
        binding.pillOverlayTemp.setOnClickListener { selectOverlay(BatteryCurveView.OverlayMetric.TEMP_C) }
        updateOverlayPills()

        binding.batteryCurve.onSampleSelected = { sample ->
            showBatteryReadout(sample)
        }

        binding.panelBatteryEta.setOnClickListener {
            lastDashboard?.batteryEta?.let { showEtaCalibrationDialog(it) }
        }
    }

    private fun updateBatteryModePills() {
        styleSegment(binding.btnModeDaily, !batteryCycleMode)
        styleSegment(binding.btnModeCycle, batteryCycleMode)
    }

    private fun selectOverlay(metric: BatteryCurveView.OverlayMetric) {
        if (currentOverlay == metric) return
        currentOverlay = metric
        updateOverlayPills()
        binding.batteryCurve.setOverlayMetric(metric)
    }

    private fun updateOverlayPills() {
        val primary = resolvePrimaryColor()
        val muted = resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())
        fun stylePill(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_chip_active else R.drawable.bg_soft_pill)
            tv.setTextColor(if (selected) primary else muted)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        stylePill(binding.pillOverlayNone, currentOverlay == BatteryCurveView.OverlayMetric.NONE)
        stylePill(binding.pillOverlayPower, currentOverlay == BatteryCurveView.OverlayMetric.POWER_W)
        stylePill(binding.pillOverlayCurrent, currentOverlay == BatteryCurveView.OverlayMetric.CURRENT_MA)
        stylePill(binding.pillOverlayTemp, currentOverlay == BatteryCurveView.OverlayMetric.TEMP_C)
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
                            TodoStatusBarNotifier.sync(this@MainActivity, app.repository)
                        }
                        TodayWidgetProvider.requestUpdate(this@MainActivity)
                        loadSelectedDayOnly()
                    }
                }
            }
            .setNeutralButton(R.string.delete) { _, _ ->
                deleteTodoWithUndo(item)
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

    private fun renderEditorialDateHeader(dayKey: Int) {
        val date = DayKey.toLocalDate(dayKey)
        val today = LocalDate.now()
        val locale = Locale.getDefault()
        val isZh = locale.language == "zh"

        when (date) {
            today -> {
                binding.tvHeaderTitle.text = if (isZh) "今天" else "Today"
                val pattern = if (isZh) "M月d日 · E" else "MMM d · EEE"
                binding.tvHeaderSub.text = date.format(DateTimeFormatter.ofPattern(pattern, locale))
            }
            today.minusDays(1) -> {
                binding.tvHeaderTitle.text = if (isZh) "昨天" else "Yesterday"
                val pattern = if (isZh) "M月d日 · E" else "MMM d · EEE"
                binding.tvHeaderSub.text = date.format(DateTimeFormatter.ofPattern(pattern, locale))
            }
            else -> {
                val titlePat = if (isZh) "M月d日" else "MMM d"
                val subPat = if (isZh) "yyyy年 · E" else "yyyy · EEEE"
                binding.tvHeaderTitle.text = date.format(DateTimeFormatter.ofPattern(titlePat, locale))
                binding.tvHeaderSub.text = date.format(DateTimeFormatter.ofPattern(subPat, locale))
            }
        }
    }

    private fun renderDashboard(data: DayDashboardData, liveBat: BatterySample?) {
        lastDashboard = data
        val today = DayKey.today()
        val isToday = data.dayKey == today
        val primaryColor = resolvePrimaryColor()
        val greenColor = ContextCompat.getColor(this, R.color.accent_green)
        val greenSoft = ContextCompat.getColor(this, R.color.accent_green_soft)
        val amberColor = ContextCompat.getColor(this, R.color.accent_amber)
        val amberSoft = ContextCompat.getColor(this, R.color.accent_amber_soft)
        val coralColor = ContextCompat.getColor(this, R.color.accent_coral)
        val coralSoft = ContextCompat.getColor(this, R.color.accent_coral_soft)
        val pillBg = resolveAttrColor(R.attr.todayPillColor, ContextCompat.getColor(this, R.color.surface_pill))
        val mutedColor = resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6D788A.toInt())

        renderEditorialDateHeader(data.dayKey)
        binding.btnNextDay.isEnabled = data.dayKey < today
        binding.btnNextDay.alpha = if (data.dayKey < today) 1.0f else 0.28f
        binding.btnJumpToday.visibility = if (isToday) View.GONE else View.VISIBLE

        // ---- Page 1: Things 3 Calm Todo + Editorial Micro-Visual Bento ----
        val activeTodos = data.todos.filter { it.rolledOutToDay == null }
        val doneTodos = activeTodos.count { it.isDone }
        val pendingTodos = activeTodos.size - doneTodos

        binding.segTodo.text = if (pendingTodos > 0) {
            "${getString(R.string.nav_todo)} $pendingTodos"
        } else {
            getString(R.string.nav_todo)
        }

        if (activeTodos.isEmpty()) {
            binding.tvTodoProgress.visibility = View.GONE
            binding.pbTodoProgress.visibility = View.GONE
        } else {
            binding.tvTodoProgress.visibility = View.VISIBLE
            binding.pbTodoProgress.visibility = View.VISIBLE
            val pct = ((doneTodos * 100) / activeTodos.size).coerceIn(0, 100)
            binding.pbTodoProgress.progress = pct
            binding.tvTodoProgress.text = if (doneTodos == activeTodos.size) {
                getString(R.string.todo_all_done, doneTodos, activeTodos.size)
            } else {
                getString(R.string.todo_progress_fmt, doneTodos, activeTodos.size)
            }
            binding.tvTodoProgress.setTextColor(if (doneTodos == activeTodos.size) greenColor else primaryColor)
        }
        todoAdapter.submit(data.todos)
        binding.tvTodoEmpty.visibility = if (data.todos.isEmpty()) View.VISIBLE else View.GONE

        val screenStr = Formatters.formatDuration(data.summary.screenOnMs)
        binding.tvQuickScreenTime.text = screenStr
        binding.tvQuickUnlocks.text = "解锁 ${data.summary.unlockCount}次"
        binding.quickSparkline.setHourlyData(data.hourlyUsageMs, isToday)

        if (isToday && liveBat != null) {
            val isCharging = BatteryConst.isChargingLike(liveBat.status)
            val isLow = !isCharging && liveBat.level <= 20
            val accentColor = when {
                isCharging -> greenColor
                isLow -> coralColor
                else -> primaryColor
            }
            binding.tvQuickBatLabel.text = when {
                isCharging -> "充电中"
                isLow -> "电量偏低"
                else -> getString(R.string.nav_battery)
            }
            binding.tvQuickBatLabel.setTextColor(if (isCharging || isLow) accentColor else mutedColor)

            binding.ivQuickBattery.setImageResource(
                if (isCharging) R.drawable.ic_battery_charging else R.drawable.ic_battery
            )
            ImageViewCompat.setImageTintList(binding.ivQuickBattery, ColorStateList.valueOf(accentColor))

            binding.tvQuickBattery.text = "${liveBat.level}%"
            val wattage = liveBat.powerMw?.takeIf { abs(it) >= 100 }?.let { Formatters.formatPowerW(it) }
            if (wattage != null) {
                binding.tvQuickBatteryMeta.visibility = View.VISIBLE
                binding.tvQuickBatteryMeta.text = wattage
                binding.tvQuickBatteryMeta.setTextColor(if (isCharging) greenColor else mutedColor)
            } else {
                binding.tvQuickBatteryMeta.visibility = View.GONE
            }

            val eta = data.batteryEta
            binding.tvQuickPower.text = when (eta?.mode) {
                BatteryEtaMode.CHARGE_TO_100 ->
                    eta.remainingMs?.let { "约 ${Formatters.formatEtaDurationShort(it)} 充满" } ?: "正在充电"
                BatteryEtaMode.DISCHARGE_TO_20 ->
                    eta.remainingMs?.let { "至20% 约 ${Formatters.formatEtaDurationShort(it)}" } ?: "使用中"
                BatteryEtaMode.ALREADY_FULL -> {
                    val temp = liveBat.tempDc?.let { " · ${Formatters.formatTempC(it)}" } ?: ""
                    "已充满$temp"
                }
                BatteryEtaMode.BELOW_20 -> {
                    val temp = liveBat.tempDc?.let { " · ${Formatters.formatTempC(it)}" } ?: ""
                    "建议充电$temp"
                }
                null -> {
                    val subParts = ArrayList<String>(2)
                    liveBat.powerMw?.let { Formatters.formatPowerFriendly(it) }?.let { subParts.add(it) }
                    liveBat.tempDc?.let { Formatters.formatTempC(it) }?.let { subParts.add(it) }
                    subParts.joinToString(" · ").ifEmpty { "--" }
                }
            }
            binding.quickBatBar.setState(liveBat.level, accentColor, show20PctMarker = true)
        } else {
            binding.tvQuickBatLabel.text = getString(R.string.metric_battery_past)
            binding.tvQuickBatLabel.setTextColor(mutedColor)
            binding.ivQuickBattery.setImageResource(R.drawable.ic_battery)
            ImageViewCompat.setImageTintList(binding.ivQuickBattery, ColorStateList.valueOf(primaryColor))
            binding.tvQuickBatteryMeta.visibility = View.GONE
            val drained = data.summary.totalDrainedPct
            binding.tvQuickBattery.text = when {
                drained > 0 -> "-$drained%"
                data.dayBatterySamples.size >= 2 ->
                    "${data.dayBatterySamples.first().level}%→${data.dayBatterySamples.last().level}%"
                else -> "--"
            }
            binding.tvQuickPower.text = if (data.summary.totalChargedPct > 0) {
                "充电 +${data.summary.totalChargedPct}%"
            } else {
                "历史电量"
            }
            binding.quickBatBar.setState(drained.coerceIn(0, 100), primaryColor, show20PctMarker = false)
        }

        // ---- Page 2: Apple Screen Time + OffScreen Usage View ----
        binding.tvUsageHero.text = screenStr

        val yestMs = data.yesterdaySummary?.screenOnMs ?: 0L
        if (yestMs >= 5L * 60_000L && data.summary.screenOnMs > 0L) {
            val deltaMs = data.summary.screenOnMs - yestMs
            val absMin = abs(deltaMs) / 60_000L
            binding.tvUsageDelta.visibility = View.VISIBLE
            when {
                absMin < 1L -> {
                    binding.tvUsageDelta.text = "与昨日持平"
                    binding.tvUsageDelta.setTextColor(mutedColor)
                    ViewCompat.setBackgroundTintList(binding.tvUsageDelta, ColorStateList.valueOf(pillBg))
                }
                deltaMs < 0L -> {
                    binding.tvUsageDelta.text = "较昨日 -${Formatters.formatDurationShort(abs(deltaMs))}"
                    binding.tvUsageDelta.setTextColor(greenColor)
                    ViewCompat.setBackgroundTintList(binding.tvUsageDelta, ColorStateList.valueOf(greenSoft))
                }
                else -> {
                    binding.tvUsageDelta.text = "较昨日 +${Formatters.formatDurationShort(deltaMs)}"
                    binding.tvUsageDelta.setTextColor(amberColor)
                    ViewCompat.setBackgroundTintList(binding.tvUsageDelta, ColorStateList.valueOf(amberSoft))
                }
            }
        } else {
            binding.tvUsageDelta.visibility = View.GONE
        }

        binding.tvMetricUnlocks.text = "${data.summary.unlockCount}次"
        binding.tvMetricAppCount.text = "${data.topApps.size}个"
        var peakHour = -1
        var peakMs = 0L
        for (h in data.hourlyUsageMs.indices) {
            if (data.hourlyUsageMs[h] > peakMs) {
                peakMs = data.hourlyUsageMs[h]
                peakHour = h
            }
        }
        binding.tvMetricPeakHour.text = if (peakHour >= 0 && peakMs > 0L) {
            String.format(Locale.US, "%02d时", peakHour)
        } else {
            "--"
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

        // ---- Page 3: Apple Battery + Oura Telemetry + Self-Calibrating ETA ----
        if (isToday && liveBat != null) {
            val isCharging = BatteryConst.isChargingLike(liveBat.status)
            val isLow = !isCharging && liveBat.level <= 20
            val accentColor = when {
                isCharging -> greenColor
                isLow -> coralColor
                else -> primaryColor
            }
            val softBg = when {
                isCharging -> greenSoft
                isLow -> coralSoft
                else -> pillBg
            }

            binding.tvBatteryHero.text = "${liveBat.level}%"
            binding.tvBatteryStatusPill.text = liveBat.powerMw?.let { Formatters.formatPowerFriendly(it) }
                ?: liveBat.currentUa?.let { Formatters.formatCurrentFriendly(it) }
                ?: if (isCharging) "正在充电" else if (isLow) "电量偏低" else "放电中"
            binding.tvBatteryStatusPill.setTextColor(accentColor)
            ViewCompat.setBackgroundTintList(binding.tvBatteryStatusPill, ColorStateList.valueOf(softBg))

            binding.heroBatteryBar.setState(liveBat.level, accentColor, show20PctMarker = true)

            binding.tvBatStat1Lbl.text = getString(R.string.metric_temp)
            binding.tvBatStat1Val.text = liveBat.tempDc?.let { Formatters.formatTempC(it) } ?: "--"

            binding.tvBatStat2Lbl.text = getString(R.string.metric_voltage)
            binding.tvBatStat2Val.text = liveBat.voltageMv?.let {
                String.format(Locale.US, "%.2fV", it / 1000.0)
            } ?: "--"

            binding.tvBatStat3Lbl.text = getString(R.string.metric_day_flow)
            val flow = buildString {
                if (data.summary.totalChargedPct > 0) append("+${data.summary.totalChargedPct}%")
                if (data.summary.totalDrainedPct > 0) {
                    if (isNotEmpty()) append(" / ")
                    append("-${data.summary.totalDrainedPct}%")
                }
            }
            binding.tvBatStat3Val.text = flow.ifEmpty { "--" }

            renderBatteryEtaPanel(data.batteryEta, primaryColor, greenColor, coralColor)
        } else {
            val drained = data.summary.totalDrainedPct
            val charged = data.summary.totalChargedPct
            binding.tvBatteryHero.text = if (drained > 0) "-${drained}%" else "--"
            binding.tvBatteryStatusPill.text = getString(R.string.metric_battery_past)
            binding.tvBatteryStatusPill.setTextColor(primaryColor)
            ViewCompat.setBackgroundTintList(binding.tvBatteryStatusPill, ColorStateList.valueOf(pillBg))

            binding.heroBatteryBar.setState(drained.coerceIn(0, 100), primaryColor, show20PctMarker = false)
            binding.panelBatteryEta.visibility = View.GONE

            binding.tvBatStat1Lbl.text = getString(R.string.metric_day_charge)
            binding.tvBatStat1Val.text = if (charged > 0) "+${charged}%" else "--"

            binding.tvBatStat2Lbl.text = getString(R.string.metric_battery_past)
            binding.tvBatStat2Val.text = if (drained > 0) "-${drained}%" else "--"

            binding.tvBatStat3Lbl.text = getString(R.string.metric_cycles)
            binding.tvBatStat3Val.text = "${data.recentCycles.size}次"
        }

        renderBatteryCard(data)
    }

    private fun renderBatteryEtaPanel(
        eta: BatteryEtaEstimate?,
        primaryColor: Int,
        greenColor: Int,
        coralColor: Int
    ) {
        if (eta == null) {
            binding.panelBatteryEta.visibility = View.GONE
            return
        }
        binding.panelBatteryEta.visibility = View.VISIBLE

        when (eta.mode) {
            BatteryEtaMode.CHARGE_TO_100 -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_battery_charging)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(greenColor))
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
                binding.tvBatEtaTitle.text = "已充满 · 100%"
                binding.tvBatEtaSub.text = "估算容量约 ${eta.effectiveCapacityMah} mAh"
            }
            BatteryEtaMode.BELOW_20 -> {
                binding.ivBatEta.setImageResource(R.drawable.ic_battery)
                ImageViewCompat.setImageTintList(binding.ivBatEta, ColorStateList.valueOf(coralColor))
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
