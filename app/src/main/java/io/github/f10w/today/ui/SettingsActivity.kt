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

    private var lastPriv: PrivilegeSnapshot? = null

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == PrivilegeManager.SHIZUKU_REQUEST_CODE) {
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            toast(if (ok) "Shizuku 授权成功，已解锁 Tier 2 精确电池历史" else "Shizuku 未授权")
            refreshPrivilegeStatus()
        }
    }

    private val exportDbLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-sqlite3")) { uri ->
        if (uri != null) runBackupOp("SQLite 备份已导出") { backupManager.exportSqlite(uri) }
    }
    private val importDbLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runBackupOp("SQLite 备份已恢复") { backupManager.importSqlite(uri) }
    }
    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runBackupOp("JSON 已导出") { backupManager.exportJson(uri) }
    }
    private val exportCsvLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) runBackupOp("CSV 已导出") { backupManager.exportCsv(uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as TodayApp
        if (app.repository.getThemeMode() == TodayApp.THEME_AMOLED) {
            setTheme(R.style.Theme_Today_Amoled)
        }
        super.onCreate(savedInstanceState)

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        backupManager = BackupManager(this, app.dbHelper)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.tvVersionInfo.text = "Today v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})"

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
                toast("未检测到运行中的 Shizuku 服务，请先启动 Shizuku")
            } else {
                PrivilegeManager.requestShizukuPermission()
            }
        }
        binding.btnCopyAdbCmd.setOnClickListener {
            val cmd = "adb shell pm grant ${packageName} android.permission.DUMP && adb shell pm grant ${packageName} android.permission.BATTERY_STATS"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ADB Command", cmd))
            toast("已复制 ADB 一次性授权命令")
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
                        if (snap?.trackerdRunning == true) "trackerd 已停止" else "Rust trackerd 已启动"
                    } else {
                        "操作失败：请确认已授予 Root 权限且包含原生二进制"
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
                        if (isChecked) "已写入 /data/adb/service.d/ 开机自启脚本" else "已移除开机自启脚本"
                    } else {
                        "写入失败：需要 Magisk / KernelSU / APatch Root 权限"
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
                PrivilegeTier.ROOT -> "当前档位：Tier 3 · Root 满血模式"
                PrivilegeTier.SHIZUKU_OR_ADB -> "当前档位：Tier 2 · Shizuku / ADB 零常驻增强"
                PrivilegeTier.STANDARD -> "当前档位：Tier 1 · 标准无 Root（0 MB 后台常驻）"
            }
            binding.tvTierSubtitle.text = when (snap.activeTier) {
                PrivilegeTier.ROOT -> if (snap.trackerdRunning) {
                    val rss = snap.trackerdRssKb?.let { Formatters.formatRssKb(it) } ?: "~1 MB"
                    "纯 Rust 守护进程 trackerd 运行中（实测内存 $rss），零轮询记录每次充放电"
                } else {
                    "已获取 Root，点击下方一键启动纯 Rust trackerd 实现 100% 零漏采"
                }
                PrivilegeTier.SHIZUKU_OR_ADB -> "零后台常驻进程，按需直读系统 batterystats 获取 1% 精确电池历史与唤醒统计"
                PrivilegeTier.STANDARD -> "零后台常驻进程与通知栏；可通过 Shizuku/ADB 或 Root 解锁 1% 精确曲线与耗电归因"
            }

            binding.tvUsageStatus.text = if (snap.hasUsageAccess) "使用情况访问权：已授权 ✓" else "使用情况访问权：未授权（必选）"
            binding.tvShizukuStatus.text = when {
                snap.shizukuGranted -> "Shizuku：已授权 ✓"
                snap.hasAdbDumpPermission -> "ADB DUMP 权限：已授权 ✓"
                snap.shizukuRunning -> "Shizuku：运行中（待授权）"
                else -> "Shizuku / ADB：未开启（可选）"
            }
            binding.tvRootStatus.text = if (snap.rootGranted) "Root 权限：已授权 ✓" else "Root 权限：未检测/未授权（可选）"

            val hasBin = RootShell.hasTrackerdBinary(this@SettingsActivity)
            binding.tvTrackerdStatus.text = when {
                snap.trackerdRunning -> {
                    val rss = snap.trackerdRssKb?.let { Formatters.formatRssKb(it) } ?: "未知"
                    "Rust trackerd：运行中 ✓（实测 RSS: $rss）"
                }
                !hasBin -> "Rust trackerd：当前包未内置对应架构原生二进制"
                else -> "Rust trackerd：未运行"
            }
            binding.btnToggleTrackerd.isEnabled = snap.rootGranted && hasBin
            binding.btnToggleTrackerd.text = if (snap.trackerdRunning) "停止 trackerd" else "启动 trackerd"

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
