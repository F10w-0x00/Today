package io.github.f10w.today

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
        DynamicColors.applyToActivitiesIfAvailable(this)

        // Schedule lightweight zero-resident periodic JobScheduler sync.
        SyncJobService.ensureScheduled(this)
    }

    companion object {
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
        const val THEME_AMOLED = "amoled"

        fun applyThemeMode(mode: String) {
            val nightMode = when (mode) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK, THEME_AMOLED -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }
}
