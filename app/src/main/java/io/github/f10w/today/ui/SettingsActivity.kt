package io.github.f10w.today.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import io.github.f10w.today.BuildConfig
import io.github.f10w.today.R
import io.github.f10w.today.TodayApp
import io.github.f10w.today.collector.PrivilegeManager
import io.github.f10w.today.collector.PrivilegeSnapshot
import io.github.f10w.today.collector.PrivilegeTier
import io.github.f10w.today.data.BackupManager
import io.github.f10w.today.data.DayKey
import io.github.f10w.today.databinding.ActivitySettingsBinding
import io.github.f10w.today.notification.TodoStatusBarNotifier
import io.github.f10w.today.privileged.RootShell
import io.github.f10w.today.widget.TodayWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var app: TodayApp
    private lateinit var backupManager: BackupManager
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appliedThemeMode: String = TodayApp.THEME_SYSTEM
    private var appliedMonetEnabled: Boolean = true
    private var lastPriv: PrivilegeSnapshot? = null

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == PrivilegeManager.SHIZUKU_REQUEST_CODE) {
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            toast(if (ok) "Shizuku 已连接" else "未授权")
            refreshPrivilegeStatus()
        }
    }

    private val exportDbLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-sqlite3")) { uri ->
        if (uri != null) runBackupOp("已备份") { backupManager.exportSqlite(uri) }
    }
    private val importDbLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runBackupOp("已恢复") { backupManager.importSqlite(uri) }
    }
    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runBackupOp("已导出 JSON") { backupManager.exportJson(uri) }
    }
    private val exportCsvLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) runBackupOp("已导出 CSV") { backupManager.exportCsv(uri) }
    }
    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            app.repository.setStatusBarTodoEnabled(true)
            binding.switchStatusBarTodo.isChecked = true
            uiScope.launch(Dispatchers.IO) {
                TodoStatusBarNotifier.sync(this@SettingsActivity, app.repository)
            }
            toast("已开启状态栏待办")
        } else {
            app.repository.setStatusBarTodoEnabled(false)
            binding.switchStatusBarTodo.isChecked = false
            toast("未授予通知权限")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as TodayApp
        appliedThemeMode = app.repository.getThemeMode()
        appliedMonetEnabled = app.repository.isMonetEnabled()
        TodayApp.applyActivityTheme(this, appliedThemeMode, appliedMonetEnabled)
        super.onCreate(savedInstanceState)

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        SystemBars.applyEdgeToEdge(
            activity = this,
            themeMode = appliedThemeMode,
            rootView = binding.rootSettings,
            topInsetTarget = binding.toolbar,
            bottomInsetTarget = binding.scrollSettings
        )

        backupManager = BackupManager(this, app.dbHelper)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.tvVersionInfo.text = "Today v${BuildConfig.VERSION_NAME}"

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
        }

        setupPrivilegeActions()
        setupAppearanceAndBehavior()
        setupBackupActions()
    }

    override fun onResume() {
        super.onResume()
        refreshPrivilegeStatus(forceFreshRoot = true)
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
        }
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupPrivilegeActions() {
        binding.btnOpenUsageSettings.setOnClickListener {
            PrivilegeManager.openUsageAccessSettings(this)
        }
        binding.btnRequestShizuku.setOnClickListener {
            if (!PrivilegeManager.isShizukuRunning()) {
                toast("请先启动 Shizuku")
            } else {
                PrivilegeManager.requestShizukuPermission()
            }
        }
        binding.btnCopyAdbCmd.setOnClickListener {
            val cmd = "adb shell pm grant ${packageName} android.permission.DUMP && adb shell pm grant ${packageName} android.permission.BATTERY_STATS"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ADB", cmd))
            toast("已复制 ADB 命令")
        }
        binding.btnRequestRoot.setOnClickListener {
            binding.btnRequestRoot.isEnabled = false
            uiScope.launch {
                val probe = withContext(Dispatchers.IO) {
                    RootShell.probeRoot(forceFresh = true, timeoutSec = 20L)
                }
                when (probe.status) {
                    RootShell.RootStatus.GRANTED -> toast("已获取 Root 权限")
                    RootShell.RootStatus.TIMEOUT -> toast("等待 Root 授权超时，请重试")
                    RootShell.RootStatus.DENIED -> toast("Root 被拒绝，请在 Root 管理器中允许 Today")
                    RootShell.RootStatus.NO_SU_FOUND -> toast("未检测到 su，如使用 KernelSU / APatch 请先在管理器中授权 Today")
                }
                binding.btnRequestRoot.isEnabled = true
                refreshPrivilegeStatus(forceFreshRoot = false)
            }
        }
        binding.switchTodayd.setOnCheckedChangeListener { btn, isChecked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            uiScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    if (isChecked) RootShell.startTodayd(this@SettingsActivity)
                    else RootShell.stopTodayd()
                }
                if (!ok) toast(if (isChecked) "启动失败，请检查 Root 权限" else "停止失败")
                refreshPrivilegeStatus(forceFreshRoot = false)
            }
        }
        binding.switchBootScript.setOnCheckedChangeListener { btn, isChecked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            uiScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    if (isChecked) RootShell.installBootScript(this@SettingsActivity)
                    else RootShell.removeBootScript()
                }
                if (!ok) toast("设置失败")
                refreshPrivilegeStatus()
            }
        }
    }

    private fun setupAppearanceAndBehavior() {
        val currentTheme = app.repository.getThemeMode()
        val checkedThemeId = when (currentTheme) {
            TodayApp.THEME_LIGHT -> R.id.btnThemeLight
            TodayApp.THEME_DARK -> R.id.btnThemeDark
            TodayApp.THEME_AMOLED -> R.id.btnThemeAmoled
            else -> R.id.btnThemeSystem
        }
        binding.toggleTheme.check(checkedThemeId)
        binding.toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnThemeLight -> TodayApp.THEME_LIGHT
                R.id.btnThemeDark -> TodayApp.THEME_DARK
                R.id.btnThemeAmoled -> TodayApp.THEME_AMOLED
                else -> TodayApp.THEME_SYSTEM
            }
            if (mode != app.repository.getThemeMode()) {
                app.repository.setThemeMode(mode)
                TodayApp.applyThemeMode(mode)
                recreate()
            }
        }

        if (TodayApp.isMonetSupported()) {
            binding.switchMonet.visibility = View.VISIBLE
            binding.switchMonet.isChecked = app.repository.isMonetEnabled()
            binding.switchMonet.setOnCheckedChangeListener { btn, isChecked ->
                if (!btn.isPressed) return@setOnCheckedChangeListener
                if (isChecked != app.repository.isMonetEnabled()) {
                    app.repository.setMonetEnabled(isChecked)
                    TodayWidgetProvider.requestUpdate(this)
                    recreate()
                }
            }
        } else {
            binding.switchMonet.visibility = View.GONE
        }

        val statusBarReady = app.repository.isStatusBarTodoEnabled() &&
            TodoStatusBarNotifier.hasNotificationPermission(this)
        binding.switchStatusBarTodo.isChecked = statusBarReady
        binding.switchStatusBarTodo.setOnCheckedChangeListener { btn, isChecked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !TodoStatusBarNotifier.hasNotificationPermission(this)
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    app.repository.setStatusBarTodoEnabled(true)
                    uiScope.launch(Dispatchers.IO) {
                        TodoStatusBarNotifier.sync(this@SettingsActivity, app.repository)
                    }
                    toast("已开启状态栏待办")
                }
            } else {
                app.repository.setStatusBarTodoEnabled(false)
                TodoStatusBarNotifier.cancel(this)
            }
        }

        binding.switchTodoRollover.isChecked = app.repository.isTodoRolloverEnabled()
        binding.switchTodoRollover.setOnCheckedChangeListener { _, isChecked ->
            app.repository.setTodoRolloverEnabled(isChecked)
        }

        val ret = app.repository.getRetentionDays()
        binding.chipGroupRetention.check(
            when (ret) {
                30 -> R.id.chipRet30
                365 -> R.id.chipRet365
                0 -> R.id.chipRetForever
                else -> R.id.chipRet90
            }
        )
        binding.chipGroupRetention.setOnCheckedStateChangeListener { _, ids ->
            val days = when (ids.firstOrNull()) {
                R.id.chipRet30 -> 30
                R.id.chipRet365 -> 365
                R.id.chipRetForever -> 0
                else -> 90
            }
            app.repository.setRetentionDays(days)
        }
    }

    private fun setupBackupActions() {
        val stamp = DayKey.today().toString()
        binding.btnExportDb.setOnClickListener { exportDbLauncher.launch("today_backup_$stamp.db") }
        binding.btnImportDb.setOnClickListener { importDbLauncher.launch(arrayOf("*/*")) }
        binding.btnExportJson.setOnClickListener { exportJsonLauncher.launch("today_export_$stamp.json") }
        binding.btnExportCsv.setOnClickListener { exportCsvLauncher.launch("today_export_$stamp.csv") }
    }

    private fun refreshPrivilegeStatus(forceFreshRoot: Boolean = false) {
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) {
                PrivilegeManager.inspect(
                    context = this@SettingsActivity,
                    probeRoot = true,
                    forceFreshRoot = forceFreshRoot,
                    rootTimeoutSec = 10L
                )
            }
            lastPriv = snap

            binding.tvModeBadge.text = when (snap.activeTier) {
                PrivilegeTier.ROOT -> if (snap.todaydRunning) {
                    val rss = snap.todaydRssKb?.let { Formatters.formatRssKb(it) } ?: "~1 MB"
                    "Root · $rss"
                } else {
                    "Root"
                }
                PrivilegeTier.SHIZUKU_OR_ADB -> "增强 · 0 MB"
                PrivilegeTier.STANDARD -> "标准 · 0 MB"
            }

            binding.btnOpenUsageSettings.text = if (snap.hasUsageAccess) "✓ 已开启" else getString(R.string.action_enable)

            val shizukuOrAdbOk = snap.shizukuGranted || snap.hasAdbDumpPermission
            binding.btnRequestShizuku.text = if (shizukuOrAdbOk) "✓ 已开启" else getString(R.string.action_connect)
            binding.btnRequestShizuku.isEnabled = !shizukuOrAdbOk

            val hasBin = RootShell.hasTodaydBinary(this@SettingsActivity)
            if (snap.rootGranted) {
                binding.btnRequestRoot.visibility = View.GONE
                binding.switchTodayd.visibility = View.VISIBLE
                binding.switchTodayd.isEnabled = hasBin
                binding.switchTodayd.isChecked = snap.todaydRunning
                binding.tvTodaydMeta.text = when {
                    snap.todaydRunning -> snap.todaydRssKb?.let { Formatters.formatRssKb(it) } ?: "~1 MB"
                    !hasBin -> "无原生组件"
                    else -> ""
                }
            } else {
                binding.switchTodayd.visibility = View.GONE
                binding.btnRequestRoot.visibility = View.VISIBLE
                binding.btnRequestRoot.isEnabled = true
                binding.tvTodaydMeta.text = ""
            }

            binding.rowBootScript.visibility = if (snap.rootGranted) View.VISIBLE else View.GONE
            binding.switchBootScript.isEnabled = snap.rootGranted
            binding.switchBootScript.isChecked = snap.bootScriptInstalled
        }
    }

    private fun runBackupOp(successMsg: String, block: () -> Boolean) {
        uiScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrDefault(false)
            }
            toast(if (ok) successMsg else "操作失败")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
