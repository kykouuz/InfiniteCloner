package com.infinitecloner.manager

import android.app.Activity
import android.graphics.Color
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

object SystemBarInsetsHelper {

    fun applyLightEdgeToEdge(
        activity: Activity,
        topInsetTarget: View,
        bottomInsetTargets: List<View> = emptyList(),
    ) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true

        val initialTopPadding = topInsetTarget.paddingTop
        val initialBottomPaddings = bottomInsetTargets.map { it.paddingBottom }

        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, windowInsets ->
            val topInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val navInsets = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())

            topInsetTarget.setPadding(
                topInsetTarget.paddingLeft,
                initialTopPadding + topInsets.top,
                topInsetTarget.paddingRight,
                topInsetTarget.paddingBottom,
            )

            bottomInsetTargets.forEachIndexed { index, target ->
                target.setPadding(
                    target.paddingLeft,
                    target.paddingTop,
                    target.paddingRight,
                    initialBottomPaddings[index] + navInsets.bottom,
                )
            }
            windowInsets
        }
        ViewCompat.requestApplyInsets(window.decorView)
    }
}
