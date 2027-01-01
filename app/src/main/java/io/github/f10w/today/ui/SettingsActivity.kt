package io.github.f10w.today.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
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
import io.github.f10w.today.privileged.RootShell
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
    private var lastPriv: PrivilegeSnapshot? = null

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == PrivilegeManager.SHIZUKU_REQUEST_CODE) {
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            toast(if (ok) "Shizuku 已连接，已开启更细致的电量统计" else "未完成 Shizuku 授权")
            refreshPrivilegeStatus()
        }
    }

    private val exportDbLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-sqlite3")) { uri ->
        if (uri != null) runBackupOp("全部数据已备份") { backupManager.exportSqlite(uri) }
    }
    private val importDbLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runBackupOp("已从备份恢复数据") { backupManager.importSqlite(uri) }
    }
    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runBackupOp("JSON 文件已导出") { backupManager.exportJson(uri) }
    }
    private val exportCsvLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) runBackupOp("表格文件已导出") { backupManager.exportCsv(uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as TodayApp
        appliedThemeMode = app.repository.getThemeMode()
        if (appliedThemeMode == TodayApp.THEME_AMOLED) {
            setTheme(R.style.Theme_Today_Amoled)
        }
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
        binding.tvVersionInfo.text = "Today v${BuildConfig.VERSION_NAME} · 纯本地离线记录"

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
        refreshPrivilegeStatus()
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
                toast("请先在手机上启动 Shizuku，再回来点连接")
            } else {
                PrivilegeManager.requestShizukuPermission()
            }
        }
        binding.btnCopyAdbCmd.setOnClickListener {
            val cmd = "adb shell pm grant ${packageName} android.permission.DUMP && adb shell pm grant ${packageName} android.permission.BATTERY_STATS"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ADB Command", cmd))
            toast("已复制电脑授权命令，在电脑终端运行一次即可")
        }
        binding.btnToggleTrackerd.setOnClickListener {
            uiScope.launch {
                val snap = lastPriv
                val ok = withContext(Dispatchers.IO) {
                    if (snap?.trackerdRunning == true) {
                        RootShell.stopTrackerd()
                    } else {
                        RootShell.startTrackerd(this@SettingsActivity)
                    }
                }
                toast(
                    if (ok) {
                        if (snap?.trackerdRunning == true) "已停止高精度后台记录" else "已开启高精度后台记录"
                    } else {
                        "开启失败：需要已授权 Root 权限"
                    }
                )
                refreshPrivilegeStatus()
            }
        }
        binding.switchBootScript.setOnCheckedChangeListener { btn, isChecked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            uiScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    if (isChecked) RootShell.installBootScript(this@SettingsActivity)
                    else RootShell.removeBootScript()
                }
                toast(
                    if (ok) {
                        if (isChecked) "已设置开机自动开启高精度记录" else "已关闭开机自动开启"
                    } else {
                        "设置失败：需要 Magisk / KernelSU / APatch Root 权限"
                    }
                )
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

    private fun refreshPrivilegeStatus() {
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) {
                PrivilegeManager.inspect(this@SettingsActivity, probeRoot = true)
            }
            lastPriv = snap

            binding.tvTierTitle.text = when (snap.activeTier) {
                PrivilegeTier.ROOT -> "完整模式（已开启 Root 高精度记录）"
                PrivilegeTier.SHIZUKU_OR_ADB -> "增强模式（已开启细致电量统计）"
                PrivilegeTier.STANDARD -> "标准模式（免 Root · 轻量省电）"
            }
            binding.tvTierSubtitle.text = when (snap.activeTier) {
                PrivilegeTier.ROOT -> if (snap.trackerdRunning) {
                    val rss = snap.trackerdRssKb?.let { Formatters.formatRssKb(it) } ?: "约 1 MB"
                    "超轻量后台正在运行（仅占 $rss 内存），会完整记录每次充电与耗电曲线"
                } else {
                    "已检测到 Root 权限，点击下方开启高精度后台即可不漏记每次充放电变化"
                }
                PrivilegeTier.SHIZUKU_OR_ADB -> "无需常驻后台，打开应用时自动获取系统更细致的电量变化与耗电记录"
                PrivilegeTier.STANDARD -> "开箱即用、不常驻后台；如果想看更细的电量曲线，可在下方按需开启增强模式"
            }

            binding.tvUsageStatus.text = if (snap.hasUsageAccess) {
                "应用使用权限：已开启 ✓"
            } else {
                "应用使用权限：未开启（统计应用时长需要开启）"
            }
            binding.tvShizukuStatus.text = when {
                snap.shizukuGranted -> "免 Root 增强（Shizuku）：已连接 ✓"
                snap.hasAdbDumpPermission -> "免 Root 增强（电脑 ADB）：已授权 ✓"
                snap.shizukuRunning -> "免 Root 增强（Shizuku）：服务已运行，点下方连接即可"
                else -> "免 Root 增强（可选）：未开启，可获取更细电量历史"
            }
            binding.tvRootStatus.text = if (snap.rootGranted) {
                "Root 高精度记录（可选）：已授权 ✓"
            } else {
                "Root 高精度记录（可选）：未开启，仅限已 Root 手机"
            }

            val hasBin = RootShell.hasTrackerdBinary(this@SettingsActivity)
            binding.tvTrackerdStatus.text = when {
                snap.trackerdRunning -> {
                    val rss = snap.trackerdRssKb?.let { Formatters.formatRssKb(it) } ?: "约 1 MB"
                    "高精度后台服务：运行中 ✓（约占 $rss 内存）"
                }
                !hasBin -> "高精度后台服务：当前安装包不包含此机型组件"
                else -> "高精度后台服务：未开启"
            }
            binding.btnToggleTrackerd.isEnabled = snap.rootGranted && hasBin
            binding.btnToggleTrackerd.text = if (snap.trackerdRunning) "停止高精度后台" else "开启高精度后台"

            binding.switchBootScript.isEnabled = snap.rootGranted
            binding.switchBootScript.isChecked = snap.bootScriptInstalled
        }
    }

    private fun runBackupOp(successMsg: String, block: () -> Boolean) {
        uiScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrDefault(false)
            }
            toast(if (ok) successMsg else "操作失败，请检查文件权限或格式")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
