package io.github.f10w.today

import android.app.Activity
import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import io.github.f10w.today.collector.SyncJobService
import io.github.f10w.today.data.TodayDbHelper
import io.github.f10w.today.data.TodayRepository

class TodayApp : Application() {

    lateinit var dbHelper: TodayDbHelper
        private set
    lateinit var repository: TodayRepository
        private set

    override fun onCreate() {
        super.onCreate()
        dbHelper = TodayDbHelper(this)
        repository = TodayRepository(dbHelper)

        applyThemeMode(repository.getThemeMode())

        // Schedule lightweight zero-resident periodic JobScheduler sync.
        SyncJobService.ensureScheduled(this)
    }

    companion object {
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
        const val THEME_AMOLED = "amoled"

        fun isMonetSupported(): Boolean = DynamicColors.isDynamicColorAvailable()

        fun applyThemeMode(mode: String) {
            val nightMode = when (mode) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK, THEME_AMOLED -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }

        /**
         * Applies Material You (Monet) wallpaper-adaptive palette on Android 12+ when enabled,
         * while keeping crisp Scene-style card contrast and optional true-black AMOLED canvas.
         */
        fun applyActivityTheme(activity: Activity, themeMode: String, monetEnabled: Boolean) {
            if (monetEnabled && isMonetSupported()) {
                DynamicColors.applyToActivityIfAvailable(activity)
                activity.theme.applyStyle(R.style.ThemeOverlay_Today_Monet, true)
            }
            if (themeMode == THEME_AMOLED) {
                activity.theme.applyStyle(R.style.ThemeOverlay_Today_Amoled, true)
            }
        }
    }
}
