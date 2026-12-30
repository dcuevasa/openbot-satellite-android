package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import ai.openbot.satellite.feature.ambient.AmbientUiDefaults
import ai.openbot.satellite.feature.kiosk.AdminPinCodec
import ai.openbot.satellite.feature.kiosk.AdminPinGuard
import ai.openbot.satellite.feature.kiosk.AndroidKioskController
import ai.openbot.satellite.feature.kiosk.AppliancePowerThermalMonitor
import ai.openbot.satellite.feature.kiosk.OemGuidanceResolver
import ai.openbot.satellite.feature.kiosk.PinVerifyResult
import ai.openbot.satellite.feature.kiosk.TapSequenceDetector
import ai.openbot.satellite.feature.kiosk.ThermalMitigationDecision
import ai.openbot.satellite.feature.kiosk.VoiceServiceStartDecision
import ai.openbot.satellite.feature.kiosk.VoiceServiceStartPolicy
import ai.openbot.satellite.feature.kiosk.VoiceServiceStartTrigger
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * Milestone 1 OLED-first kiosk host (`minSdk 29`).
 *
 * Uses classic Android Views (zero Compose/WebView/Flutter runtime overhead) so
 * idle surfaces stay at 0 Hz event-driven redraws on dedicated 24/7 plugged-in mounts.
 */
class MainActivity : Activity() {

    private lateinit var kioskController: AndroidKioskController
    private lateinit var powerThermalMonitor: AppliancePowerThermalMonitor
    private lateinit var contentContainer: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var telemetryView: TextView
    private lateinit var onboardingContainer: LinearLayout
    private lateinit var grantMicButton: Button

    private val tapDetector = TapSequenceDetector(requiredTaps = 5, windowMs = 2_500L)
    private val adminPinGuard = AdminPinGuard(maxFailedAttempts = 5, cooldownMs = 30_000L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val longPressEscapeRunnable = Runnable { openAdminEscapeHatch() }

    private val baseTier: PerformanceTier = PerformanceTier.TIER_1_BALANCED
    private var currentDecision: ThermalMitigationDecision? = null
    private var isActivityResumed = false
    private var permissionsRequestedThisSession = false
    private var lastBootReason: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        kioskController = AndroidKioskController(
            context = this,
            homeAliasComponent = ComponentName(this, KIOSK_HOME_LAUNCHER_ALIAS),
            deviceAdminComponent = ComponentName(this, KioskDeviceAdminReceiver::class.java)
        )
        powerThermalMonitor = AppliancePowerThermalMonitor(
            context = this,
            baseTierProvider = { baseTier },
            onDecision = { decision -> handleThermalAndPowerUpdate(decision) }
        )

        configureOledWindow()
        setContentView(buildRootLayout())
        applyImmersiveMode()
        renderStaticStatus()
    }

    override fun onStart() {
        super.onStart()
        powerThermalMonitor.start()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        applyImmersiveMode()
        BootRecoveryReceiver.cancelRecoveryNotification(this)

        kioskController.consumePendingBootRecoveryReason()?.let { reason ->
            lastBootReason = reason.substringAfterLast('.')
        }

        kioskController.applyLockTaskIfNeeded(this)
        ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.ACTIVITY_ON_RESUME)
        renderStaticStatus()
    }

    override fun onPause() {
        isActivityResumed = false
        mainHandler.removeCallbacks(longPressEscapeRunnable)
        super.onPause()
    }

    override fun onStop() {
        mainHandler.removeCallbacks(longPressEscapeRunnable)
        powerThermalMonitor.stop()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.PERMISSION_GRANTED_CALLBACK)
            renderStaticStatus()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_HOME_ROLE) {
            if (!kioskController.isHomeRoleHeld()) {
                Toast.makeText(
                    this,
                    "Default Home role not granted. Use Admin > Open Default Home Settings on MIUI/HyperOS.",
                    Toast.LENGTH_LONG
                ).show()
            }
            renderStaticStatus()
        }
    }

    private fun configureOledWindow() {
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.BLACK
        window.isNavigationBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        val params = window.attributes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                window.setDecorFitsSystemWindows(false)
            }
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.attributes = params
    }

    private fun buildRootLayout(): View {
        val basePad = dp(24)

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(basePad, basePad, basePad, basePad)
        }

        titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 30f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnTouchListener { _, event -> handleTitleEscapeTouch(event) }
        }

        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }

        telemetryView = TextView(this).apply {
            setTextColor(Color.parseColor("#6E7681"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }

        grantMicButton = buildActionButton("Grant Microphone Permission") {
            requestMicrophonePermissionExplicitly()
        }

        onboardingContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(24), 0, 0)
            addView(grantMicButton)
            addView(buildActionButton("Request Home Launcher Role") { requestHomeRole() })
            addView(buildActionButton("Arm 24/7 Kiosk") { armKiosk() })
            addView(buildActionButton("Battery Optimization") { requestIgnoreBatteryOptimizations() })
            addView(buildActionButton("Admin & Escape Hatch") { openAdminEscapeHatch() })
        }

        contentContainer.addView(titleView)
        contentContainer.addView(statusView)
        contentContainer.addView(telemetryView)
        contentContainer.addView(onboardingContainer)

        val escapeHotspot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(120), dp(120), Gravity.TOP or Gravity.START)
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            contentDescription = "Admin escape hatch hotspot"
            setOnClickListener {
                if (tapDetector.registerTap(SystemClock.elapsedRealtime())) {
                    openAdminEscapeHatch()
                }
            }
        }

        root.addView(
            contentContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(escapeHotspot)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val cutout = insets.displayCutout
            val safeLeft = cutout?.safeInsetLeft ?: 0
            val safeTop = cutout?.safeInsetTop ?: 0
            val safeRight = cutout?.safeInsetRight ?: 0
            val safeBottom = cutout?.safeInsetBottom ?: 0
            contentContainer.setPadding(
                basePad + safeLeft,
                basePad + safeTop,
                basePad + safeRight,
                basePad + safeBottom
            )
            insets
        }

        return root
    }

    private fun handleTitleEscapeTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mainHandler.removeCallbacks(longPressEscapeRunnable)
                mainHandler.postDelayed(longPressEscapeRunnable, ESCAPE_LONG_PRESS_MS)
                return true
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressEscapeRunnable)
                if (tapDetector.registerTap(SystemClock.elapsedRealtime())) {
                    openAdminEscapeHatch()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressEscapeRunnable)
                return true
            }
        }
        return false
    }

    private fun buildActionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            setBackgroundColor(Color.parseColor("#161B22"))
            layoutParams = LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun handleThermalAndPowerUpdate(decision: ThermalMitigationDecision) {
        currentDecision = decision
        val params = window.attributes
        val targetBrightness =
            decision.screenBrightnessCap ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (params.screenBrightness != targetBrightness) {
            params.screenBrightness = targetBrightness
            window.attributes = params
        }
        renderStaticStatus()
    }

    private fun renderStaticStatus() {
        val status = kioskController.currentStatus(isKeepScreenOnActive = true)
        val effectiveTier = currentDecision?.effectiveTier ?: baseTier
        val tuning = VisualTuningConfig.forTier(
            tier = effectiveTier,
            panelType = DisplayPanelType.OLED
        )
        val widgetSummary = AmbientUiDefaults.defaultSlots()
            .joinToString(" • ") { it.kind.name.lowercase(Locale.US) }

        val modeLabel = when {
            status.isMaintenancePaused -> "Maintenance Paused"
            status.isDeviceOwner -> "Device Owner LockTask (${status.lockTaskState.name})"
            status.isKioskArmed && (status.isHomeRoleHeld || status.isHomeLauncherAliasEnabled) ->
                "Soft Kiosk (ROLE_HOME)"
            status.isKioskArmed -> "Soft Kiosk (Set Home Role)"
            else -> "Setup Mode"
        }

        val wakeLabel = "${WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase} (1-tap: ${WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE.displayPhrase}) + v2 VAD"
        val bootSuffix = lastBootReason?.let { " • Last boot: $it" } ?: ""

        statusView.text = buildString {
            append("M1 • $modeLabel\n")
            append("Voice FGS: ${VoiceSatelliteService.runtimeState.name}$bootSuffix\n")
            append("OLED #000000 • ${tuning.tier.name} • idle ${tuning.idleFrameRateHz} Hz • active ${tuning.activeAnimationFps} fps\n")
            append("Wake: $wakeLabel\n")
            append("Primary: OpenBot Gateway • Widgets: $widgetSummary")
        }

        telemetryView.text = currentDecision?.let { decision ->
            val snap = decision.snapshot
            val tempText = String.format(Locale.US, "%.1f°C", snap.batteryTempCelsius)
            val alertsText = if (decision.activeAlerts.isEmpty()) {
                "Alerts: none"
            } else {
                "Alerts: ${decision.activeAlerts.joinToString(", ") { it.name }}"
            }
            "Power: ${snap.powerSource.name} (${snap.batteryPercent}%, $tempText) • Thermal: ${snap.effectiveThermalSeverity.name}\n" +
                "Tier: ${decision.baseTier.name} -> ${decision.effectiveTier.name} • $alertsText"
        } ?: "Power & thermal monitor initializing…"

        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        grantMicButton.visibility = if (hasMic) View.GONE else View.VISIBLE
        onboardingContainer.visibility =
            if (!status.isKioskArmed || status.isMaintenancePaused || !hasMic) View.VISIBLE else View.GONE
    }

    private fun ensurePermissionsAndStartVoiceService(trigger: VoiceServiceStartTrigger) {
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val isKeyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        if (!hasMic && !isKeyguardLocked && !permissionsRequestedThisSession) {
            permissionsRequestedThisSession = true
            requestRequiredPermissions()
            return
        }

        val status = kioskController.currentStatus(isKeepScreenOnActive = true)
        val decision = VoiceServiceStartPolicy.evaluate(
            trigger = trigger,
            isActivityResumedAndVisible = isActivityResumed,
            hasRecordAudioPermission = hasMic,
            isServiceAlreadyRunning = VoiceSatelliteService.isRunning(),
            isMaintenancePaused = status.isMaintenancePaused
        )
        if (decision == VoiceServiceStartDecision.START_ALLOWED) {
            runCatching {
                startForegroundService(Intent(this, VoiceSatelliteService::class.java))
            }
            window.decorView.post { renderStaticStatus() }
        }
    }

    private fun requestMicrophonePermissionExplicitly() {
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        if (keyguardManager?.isKeyguardLocked == true) {
            keyguardManager.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        permissionsRequestedThisSession = true
                        requestRequiredPermissions()
                    }
                }
            )
        } else {
            permissionsRequestedThisSession = true
            requestRequiredPermissions()
        }
    }

    private fun requestRequiredPermissions() {
        val missing = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_CODE_PERMISSIONS)
        }
    }

    private fun requestHomeRole() {
        val roleIntent = kioskController.prepareHomeRoleRequestIntent()
        if (roleIntent == null) {
            Toast.makeText(this, "OpenBot Orbit already holds Default Home.", Toast.LENGTH_SHORT).show()
            renderStaticStatus()
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(roleIntent, REQUEST_CODE_HOME_ROLE)
        }.onFailure {
            openDefaultHomeSettingsFallback()
        }
    }

    private fun openDefaultHomeSettingsFallback() {
        kioskController.setHomeLauncherEnabled(true)
        runCatching {
            startActivity(kioskController.createHomeSettingsFallbackIntent())
        }.onFailure {
            Toast.makeText(this, "Unable to open Default Home settings.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun armKiosk() {
        kioskController.armAndResumeKiosk()
        kioskController.applyLockTaskIfNeeded(this)
        applyImmersiveMode()
        ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.USER_MANUAL_ACTION)
        renderStaticStatus()
    }

    private fun requestIgnoreBatteryOptimizations() {
        val status = kioskController.currentStatus(isKeepScreenOnActive = true)
        if (status.isBatteryOptimizationIgnored) {
            Toast.makeText(this, "Battery optimization is already disabled.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun openAdminEscapeHatch() {
        if (!kioskController.isAdminPinConfigured()) {
            showAdminControlsDialog()
            return
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "4–8 digit Admin PIN"
        }

        AlertDialog.Builder(this)
            .setTitle("Admin Escape Hatch")
            .setMessage("Enter the kiosk Admin PIN to unlock controls.")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                val result = kioskController.verifyAdminPin(
                    candidatePin = input.text.toString(),
                    guard = adminPinGuard,
                    nowElapsedMs = SystemClock.elapsedRealtime()
                )
                when (result) {
                    PinVerifyResult.AllowedSetupMode,
                    PinVerifyResult.Verified -> showAdminControlsDialog()
                    is PinVerifyResult.InvalidPin -> Toast.makeText(
                        this,
                        "Incorrect PIN (${result.remainingAttempts} attempts left).",
                        Toast.LENGTH_SHORT
                    ).show()
                    is PinVerifyResult.LockedOut -> {
                        val secs = ((result.remainingCooldownMs + 999L) / 1000L).coerceAtLeast(1L)
                        Toast.makeText(
                            this,
                            "PIN locked. Retry in ${secs}s.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdminControlsDialog() {
        val pinConfigured = kioskController.isAdminPinConfigured()
        val options = buildList {
            add("Unlock & Exit Kiosk (Open Android Settings)")
            add("Arm / Resume 24/7 Kiosk")
            add("Request Default Home Role (ROLE_HOME)")
            add("Open Default Home Settings (MIUI/HyperOS fallback)")
            add(if (pinConfigured) "Change Admin PIN" else "Set Admin PIN")
            if (pinConfigured) add("Clear Admin PIN")
            add("Ignore Battery Optimizations")
            add("View OEM 24/7 & 80% Charge Guide")
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("OpenBot Orbit Admin")
            .setItems(options) { _, which ->
                when (options[which]) {
                    "Unlock & Exit Kiosk (Open Android Settings)" -> unlockAndOpenSettings()
                    "Arm / Resume 24/7 Kiosk" -> armKiosk()
                    "Request Default Home Role (ROLE_HOME)" -> requestHomeRole()
                    "Open Default Home Settings (MIUI/HyperOS fallback)" -> openDefaultHomeSettingsFallback()
                    "Set Admin PIN", "Change Admin PIN" -> showSetAdminPinDialog()
                    "Clear Admin PIN" -> {
                        kioskController.clearAdminPin()
                        Toast.makeText(this, "Admin PIN cleared.", Toast.LENGTH_SHORT).show()
                        renderStaticStatus()
                    }
                    "Ignore Battery Optimizations" -> requestIgnoreBatteryOptimizations()
                    "View OEM 24/7 & 80% Charge Guide" -> showOemChecklistDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun unlockAndOpenSettings() {
        kioskController.unlockAndExitKiosk(this)
        stopService(
            Intent(this, VoiceSatelliteService::class.java).apply {
                action = VoiceSatelliteService.ACTION_STOP_SATELLITE
            }
        )
        showSystemBars()
        renderStaticStatus()
        runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun showSetAdminPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "New 4–8 digit PIN"
        }

        AlertDialog.Builder(this)
            .setTitle("Set Admin PIN")
            .setMessage("Choose a 4 to 8 digit PIN to protect kiosk exit controls.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val pin = input.text.toString()
                if (!AdminPinCodec.isValidPinFormat(pin)) {
                    Toast.makeText(this, "PIN must be 4 to 8 numeric digits.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                kioskController.setAdminPin(pin)
                adminPinGuard.reset()
                Toast.makeText(this, "Admin PIN saved.", Toast.LENGTH_SHORT).show()
                renderStaticStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showOemChecklistDialog() {
        val items = OemGuidanceResolver.checklistForManufacturer(Build.MANUFACTURER)
        val body = items.joinToString("\n\n") { "• ${it.title}\n  ${it.instructions}" }
        val scroll = ScrollView(this).apply {
            val tv = TextView(this@MainActivity).apply {
                text = body
                textSize = 14f
                setPadding(dp(20), dp(12), dp(20), dp(12))
            }
            addView(tv)
        }
        AlertDialog.Builder(this)
            .setTitle("24/7 & 80% Charge Guide (${Build.MANUFACTURER})")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .show()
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

    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    companion object {
        const val KIOSK_HOME_LAUNCHER_ALIAS = "ai.openbot.satellite.KioskHomeLauncherAlias"
        private const val REQUEST_CODE_PERMISSIONS = 2001
        private const val REQUEST_CODE_HOME_ROLE = 2002
        private const val ESCAPE_LONG_PRESS_MS = 3_000L
    }
}
