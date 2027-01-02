package io.github.f10w.today.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import io.github.f10w.today.TodayApp
import kotlin.math.max

/**
 * Consistent Android 10–15 Edge-to-Edge insets and status/navigation bar icon contrast helper.
 * Supports both single-scroll activities and bottom-nav activities with clean IME keyboard handling.
 */
object SystemBars {

    fun applyEdgeToEdge(
        activity: Activity,
        themeMode: String,
        rootView: View,
        topInsetTarget: View,
        bottomInsetTarget: View,
        bottomNavContainer: View? = null
    ) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val nightUi = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (themeMode) {
            TodayApp.THEME_LIGHT -> false
            TodayApp.THEME_DARK, TodayApp.THEME_AMOLED -> true
            else -> nightUi
        }

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark

        val topBaseL = topInsetTarget.paddingLeft
        val topBaseT = topInsetTarget.paddingTop
        val topBaseR = topInsetTarget.paddingRight
        val topBaseB = topInsetTarget.paddingBottom

        val botBaseL = bottomInsetTarget.paddingLeft
        val botBaseT = bottomInsetTarget.paddingTop
        val botBaseR = bottomInsetTarget.paddingRight
        val botBaseB = bottomInsetTarget.paddingBottom

        val navBaseL = bottomNavContainer?.paddingLeft ?: 0
        val navBaseT = bottomNavContainer?.paddingTop ?: 0
        val navBaseR = bottomNavContainer?.paddingRight ?: 0
        val navBaseB = bottomNavContainer?.paddingBottom ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())

            topInsetTarget.setPadding(
                topBaseL + bars.left,
                topBaseT + bars.top,
                topBaseR + bars.right,
                topBaseB
            )

            if (bottomNavContainer != null) {
                val imeOpen = ime.bottom > bars.bottom
                if (imeOpen) {
                    bottomNavContainer.visibility = View.GONE
                    bottomInsetTarget.setPadding(
                        botBaseL + bars.left,
                        botBaseT,
                        botBaseR + bars.right,
                        botBaseB + ime.bottom
                    )
                } else {
                    bottomNavContainer.visibility = View.VISIBLE
                    bottomNavContainer.setPadding(
                        navBaseL + bars.left,
                        navBaseT,
                        navBaseR + bars.right,
                        navBaseB + bars.bottom
                    )
                    bottomInsetTarget.setPadding(
                        botBaseL + bars.left,
                        botBaseT,
                        botBaseR + bars.right,
                        botBaseB
                    )
                }
            } else {
                bottomInsetTarget.setPadding(
                    botBaseL + bars.left,
                    botBaseT,
                    botBaseR + bars.right,
                    botBaseB + max(bars.bottom, ime.bottom)
                )
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootView)
    }
}
