package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import ai.openbot.satellite.feature.ambient.AmbientUiDefaults
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * M0 true-black OLED scaffold host.
 *
 * Uses classic Android Views (zero Compose/WebView/Flutter runtime overhead)
 * so idle surfaces stay at 0 Hz redraws on older 1–2 GB RAM devices.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val tuning = VisualTuningConfig.forTier(
            tier = PerformanceTier.TIER_1_BALANCED,
            panelType = DisplayPanelType.OLED
        )
        val widgetSummary = AmbientUiDefaults.defaultSlots()
            .joinToString(" • ") { it.kind.name.lowercase() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(if (tuning.trueBlackBackground) Color.BLACK else Color.DKGRAY)
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "OpenBot Orbit"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 30f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "M0 scaffold • ${tuning.tier.name} • idle ${tuning.idleFrameRateHz} Hz • active ${tuning.activeAnimationFps} fps\nWidgets: $widgetSummary"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        setContentView(root)
        applyImmersiveMode()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }
}
