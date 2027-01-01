package ai.openbot.satellite

import ai.openbot.satellite.core.contracts.ActionControl
import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.CleartextPolicy
import ai.openbot.satellite.core.contracts.CustomizationSectionDescriptor
import ai.openbot.satellite.core.contracts.CustomizationSectionProvider
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.core.contracts.GatewayPinboardPayload
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.InfoBannerControl
import ai.openbot.satellite.core.contracts.InfoTone
import ai.openbot.satellite.core.contracts.SelectOption
import ai.openbot.satellite.core.contracts.SelectPresentation
import ai.openbot.satellite.core.contracts.SettingVisibilityRule
import ai.openbot.satellite.core.contracts.SingleSelectControl
import ai.openbot.satellite.core.contracts.TextControl
import ai.openbot.satellite.core.contracts.ToggleControl
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import ai.openbot.satellite.core.contracts.WakeWordPolicy
import ai.openbot.satellite.feature.voice.LocalTier0ActionKind
import ai.openbot.satellite.feature.voice.LocalTurnOutcome
import ai.openbot.satellite.feature.ambient.AgendaItemFeed
import ai.openbot.satellite.feature.ambient.AmbientPreferencesStore
import ai.openbot.satellite.feature.ambient.AmbientUiDefaults
import ai.openbot.satellite.feature.ambient.AmbientUiPreferences
import ai.openbot.satellite.feature.ambient.ApplianceHealthFeed
import ai.openbot.satellite.feature.ambient.BurnInMitigationEngine
import ai.openbot.satellite.feature.ambient.NightDimPolicy
import ai.openbot.satellite.feature.ambient.OrbitAmbientCallbacks
import ai.openbot.satellite.feature.ambient.OrbitAmbientHostView
import ai.openbot.satellite.feature.ambient.SetupReadinessFeed
import ai.openbot.satellite.feature.ambient.WeatherFeed
import ai.openbot.satellite.feature.ha.HaIntegrationSettings
import ai.openbot.satellite.feature.ha.HaSettingKeys
import ai.openbot.satellite.feature.openbot.cleartextEndpointLabels
import ai.openbot.satellite.feature.openbot.HubBackendMode
import ai.openbot.satellite.feature.openbot.HubBackendSettings
import ai.openbot.satellite.feature.openbot.HubSettingKeys
import ai.openbot.satellite.feature.openbot.SecretKeys
import ai.openbot.satellite.feature.openbot.StageOverrideChoice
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
import ai.openbot.satellite.feature.openbot.AndroidKeystoreSecretStore
import ai.openbot.satellite.feature.openbot.PairingConfig
import ai.openbot.satellite.feature.openbot.PairingConfigParser
import ai.openbot.satellite.feature.openbot.PairingError
import ai.openbot.satellite.feature.openbot.PairingStore
import ai.openbot.satellite.feature.openbot.SecretVault
import ai.openbot.satellite.onboarding.GatewayStatus
import ai.openbot.satellite.onboarding.OnboardingHost
import ai.openbot.satellite.onboarding.OnboardingProgress
import ai.openbot.satellite.onboarding.OnboardingStep
import ai.openbot.satellite.onboarding.OnboardingView
import ai.openbot.satellite.onboarding.readConfigOnce
import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Milestone 2 landscape OLED-first kiosk host (`minSdk 29`).
 *
 * Bridges Milestone 1 kiosk/thermal/FGS safety into the classic-Views
 * [OrbitAmbientHostView] while keeping the top-left 120×120 dp 5-tap admin
 * escape hotspot permanently anchored at root window coordinates.
 */
private const val REQUEST_CODE_WIZARD_MIC = 4101
private const val REQUEST_CODE_WIZARD_CAMERA = 4102

private val ENDPOINT_URL_KEYS = setOf(
    HubSettingKeys.GATEWAY_WS_URL,
    HubSettingKeys.OPENAI_BASE_URL,
    HubSettingKeys.STT_BASE_URL_OVERRIDE,
    HubSettingKeys.LLM_BASE_URL_OVERRIDE,
    HubSettingKeys.TTS_BASE_URL_OVERRIDE
)

class MainActivity : ComponentActivity(), OrbitAmbientCallbacks {

    private lateinit var kioskController: AndroidKioskController
    private lateinit var powerThermalMonitor: AppliancePowerThermalMonitor
    private lateinit var preferencesStore: AmbientPreferencesStore
    private lateinit var ambientHostView: OrbitAmbientHostView
    private val configImportScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var configImportJob: Job? = null
    private val configFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importConfigFile(uri)
    }

    private val tapDetector = TapSequenceDetector(requiredTaps = 5, windowMs = 2_500L)
    private val adminPinGuard = AdminPinGuard(maxFailedAttempts = 5, cooldownMs = 30_000L)

    private var currentDecision: ThermalMitigationDecision? = null
    private var isActivityResumed = false
    private var permissionsRequestedThisSession = false
    private var lastBootReason: String? = null
    private var wizard: OnboardingView? = null
    private lateinit var onboardingProgress: OnboardingProgress
    private val secretStore by lazy { AndroidKeystoreSecretStore(this) }

    private val fgsStateListener: (ServiceRuntimeState) -> Unit = { _ ->
        runOnUiThread { pushFeedsToAmbientUi() }
    }

    private val voiceEventListener = object : VoiceServiceEventListener {
        override fun onSessionStateChanged(state: AssistantSessionState, displayText: String?) {
            runOnUiThread {
                if (state == AssistantSessionState.WAKE_DETECTED) {
                    ambientHostView.closeCustomizationDrawer()
                }
                ambientHostView.updateSessionState(state, displayText)
            }
        }

        override fun onLiveRmsChanged(rms: Float) {
            runOnUiThread {
                ambientHostView.setLiveVoiceRms(rms)
            }
        }

        override fun onTurnCompleted(outcome: LocalTurnOutcome) {
            runOnUiThread {
                wizard?.onSpokenReply(outcome.replyText)
                ambientHostView.recordVoiceTurnAnswer(
                    prompt = outcome.promptSummary,
                    answer = outcome.replyText,
                    sourceLabel = outcome.sourceLabel
                )
            }
        }

        override fun onTelemetryChanged(telemetry: VoicePipelineTelemetry) {
            runOnUiThread {
                if (telemetry.hubLinkState == GatewayLinkState.OFFLINE_DEGRADED) {
                    ambientHostView.markFeedsCachedOnOffline()
                }
                pushFeedsToAmbientUi()
            }
        }

        override fun onWeatherWidgetPushed(feed: WeatherFeed) {
            runOnUiThread { ambientHostView.updateWeatherFeed(feed) }
        }

        override fun onAgendaWidgetPushed(items: List<AgendaItemFeed>) {
            runOnUiThread { ambientHostView.updateAgendaFeed(items) }
        }

        override fun onPinboardWidgetPushed(payload: GatewayPinboardPayload) {
            runOnUiThread { ambientHostView.updatePinboardFeed(payload) }
        }

        override fun onTier0ActionRequested(outcome: LocalTurnOutcome) {
            runOnUiThread {
                when (outcome.actionKind) {
                    LocalTier0ActionKind.MUTE_MIC -> ambientHostView.updatePreferenceFromExtension("isMicMuted", "true")
                    LocalTier0ActionKind.DIM_SCREEN -> ambientHostView.updatePreferenceFromExtension("nightDimPolicy", NightDimPolicy.ALWAYS_DIM.id)
                    LocalTier0ActionKind.SET_TIMER -> outcome.timerDurationSec?.let { ambientHostView.triggerTier0Timer(it) }
                    LocalTier0ActionKind.CANCEL_TIMER -> ambientHostView.cancelTier0Timer()
                    else -> Unit
                }
            }
        }

        override fun onHaEntitiesChanged(
            linkState: HaIntegrationLinkState,
            entities: Map<String, HaEntityTileState>
        ) {
            runOnUiThread {
                ambientHostView.updateHaEntitiesFeed(linkState, entities)
            }
        }

        override fun onHaMicMuteCommand(muted: Boolean) {
            runOnUiThread {
                ambientHostView.updatePreferenceFromExtension("isMicMuted", muted.toString())
            }
        }

        override fun onHaNightDimCommand(dimmed: Boolean) {
            runOnUiThread {
                ambientHostView.updatePreferenceFromExtension(
                    "nightDimPolicy",
                    if (dimmed) NightDimPolicy.ALWAYS_DIM.id else NightDimPolicy.AUTO.id
                )
            }
        }

        override fun onHaWakeWordCommand(wakeWordId: String) {
            runOnUiThread {
                val phrase = if (wakeWordId.contains("jarvis", ignoreCase = true)) {
                    WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE.displayPhrase
                } else {
                    WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase
                }
                ambientHostView.updateWakePhrase(phrase)
            }
        }

        override fun onExternalPreferencesReloadRequested() {
            runOnUiThread {
                ambientHostView.reloadPreferencesFromStore()
                pushFeedsToAmbientUi()
                ambientHostView.refreshCustomizationDrawer()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        kioskController = AndroidKioskController(
            context = this,
            homeAliasComponent = ComponentName(this, KIOSK_HOME_LAUNCHER_ALIAS),
            deviceAdminComponent = ComponentName(this, KioskDeviceAdminReceiver::class.java)
        )
        preferencesStore = AmbientPreferencesStore(this)
        powerThermalMonitor = AppliancePowerThermalMonitor(
            context = this,
            baseTierProvider = { ambientHostView.currentPreferences().preferredTier },
            onDecision = { decision -> handleThermalAndPowerUpdate(decision) }
        )

        configureOledWindow()
        setContentView(buildRootLayout())
        applyImmersiveMode()
        pushFeedsToAmbientUi()
        handleDebugInjectIntent(intent)

        onboardingProgress = OnboardingProgress(this)
        val gatewayUrl = HubBackendSettings.fromModuleSettings(preferencesStore.load().moduleSettings).gatewayWsUrl
        if (onboardingProgress.shouldRunFirstTime(hasConfiguredGateway = gatewayUrl.isNotBlank())) {
            openWizard(onboardingProgress.step, reentry = false)
        }
    }

    override fun onDestroy() {
        configImportJob?.cancel()
        configImportScope.cancel()
        wizard?.release()
        wizard = null
        super.onDestroy()
    }

    private fun openWizard(step: OnboardingStep, reentry: Boolean) {
        closeWizard()
        ambientHostView.closeCustomizationDrawer()
        val view = OnboardingView(this, onboardingHost, onboardingProgress, reentry, step)
        wizard = view
        addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.requestApplyInsets()
    }

    private fun closeWizard() {
        val view = wizard ?: return
        wizard = null
        view.release()
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private val onboardingHost = object : OnboardingHost {
        override val vault: SecretVault get() = secretStore

        override fun hasMicPermission() =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        override fun isMicPermanentlyDenied() = micAsked && !hasMicPermission() &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)

        private var micAsked = false

        override fun requestMicPermission() {
            micAsked = true
            permissionsRequestedThisSession = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_CODE_WIZARD_MIC)
        }

        override fun hasCameraPermission() =
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        override fun requestCameraPermission() =
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CODE_WIZARD_CAMERA)

        override fun openAppSettings() {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }

        override fun pickConfigFile() {
            try {
                configFilePicker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@MainActivity, "No file picker available.", Toast.LENGTH_SHORT).show()
            }
        }

        override fun wakePhrase() = ambientHostView.currentPreferences().activeWakePhrase

        override fun setWakePhrase(phrase: String) = ambientHostView.updateWakePhrase(phrase)

        override fun currentApiUrl() =
            HubBackendSettings.fromModuleSettings(ambientHostView.currentPreferences().moduleSettings).openAiBaseUrl

        override fun savedPairing(): PairingConfig? {
            val saved = HubBackendSettings.fromModuleSettings(ambientHostView.currentPreferences().moduleSettings)
            return saved.gatewayWsUrl.takeIf { it.isNotBlank() }
                ?.let { PairingConfig(null, it, saved.openAiBaseUrl.ifBlank { null }) }
        }

        override fun applyPairing(settings: Map<String, String>) {
            ambientHostView.updatePreferencesFromExtension(settings)
            // Reconnects a running voice service with whatever the vault now holds.
            VoiceSatelliteService.saveSecret(
                SecretKeys.GATEWAY_TOKEN,
                secretStore.getSecret(SecretKeys.GATEWAY_TOKEN).orEmpty(),
                ambientHostView.currentPreferences()
            )
        }

        override fun requestHomeRole() = this@MainActivity.requestHomeRole()

        override fun isHomeRoleHeld() = kioskController.isHomeRoleHeld()

        override fun openAdminEscapeHatch() = this@MainActivity.openAdminEscapeHatch()

        override fun onWizardClosed() {
            closeWizard()
            applyImmersiveMode()
            ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.ACTIVITY_ON_RESUME)
            pushFeedsToAmbientUi()
        }
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(this)
            .setTitle("Disconnect Gateway?")
            .setMessage("Removes the Gateway address and its token from this device.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Disconnect") { _, _ ->
                PairingStore.forgetGatewayCredentials(secretStore)
                VoiceSatelliteService.saveSecret(SecretKeys.GATEWAY_TOKEN, "", ambientHostView.currentPreferences())
                ambientHostView.updatePreferencesFromExtension(
                    mapOf(
                        HubSettingKeys.GATEWAY_WS_URL to "",
                        HubSettingKeys.BACKEND_MODE to HubBackendMode.OFFLINE_LOCAL.id
                    )
                )
                onboardingProgress.status = GatewayStatus.NOT_PAIRED
                ambientHostView.refreshCustomizationDrawer()
            }
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugInjectIntent(intent)
    }

    private fun handleDebugInjectIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent == null) return
        when (intent.action) {
            VoiceSatelliteService.ACTION_DEBUG_INJECT_WAV -> {
                val wavPath = intent.getStringExtra(VoiceSatelliteService.EXTRA_WAV_PATH) ?: return
                runCatching {
                    startService(
                        Intent(this, VoiceSatelliteService::class.java).apply {
                            action = VoiceSatelliteService.ACTION_DEBUG_INJECT_WAV
                            putExtra(VoiceSatelliteService.EXTRA_WAV_PATH, wavPath)
                        }
                    )
                }
            }
            VoiceSatelliteService.ACTION_DEBUG_APPLY_JSON_CONFIG -> {
                val cfgPath = intent.getStringExtra(VoiceSatelliteService.EXTRA_CONFIG_PATH) ?: return
                runCatching {
                    startService(
                        Intent(this, VoiceSatelliteService::class.java).apply {
                            action = VoiceSatelliteService.ACTION_DEBUG_APPLY_JSON_CONFIG
                            putExtra(VoiceSatelliteService.EXTRA_CONFIG_PATH, cfgPath)
                        }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        VoiceSatelliteService.addStateListener(fgsStateListener)
        VoiceSatelliteService.addVoiceEventListener(voiceEventListener)
        powerThermalMonitor.start()
        ambientHostView.onHostStart()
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
        pushFeedsToAmbientUi()
    }

    override fun onPause() {
        wizard?.onHostPause()
        isActivityResumed = false
        super.onPause()
    }

    override fun onStop() {
        wizard?.onHostStop()
        ambientHostView.onHostStop()
        powerThermalMonitor.stop()
        VoiceSatelliteService.removeVoiceEventListener(voiceEventListener)
        VoiceSatelliteService.removeStateListener(fgsStateListener)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        } else {
            window.decorView.postDelayed({
                val imeVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
                if (!window.decorView.hasWindowFocus() && !imeVisible) wizard?.onHostWindowFocusLost()
            }, 250L)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            wizard != null -> wizard?.onBack()
            ambientHostView.isDrawerOpen() -> ambientHostView.closeCustomizationDrawer(fromUser = true)
            ambientHostView.isAssistantOverlayVisible() -> ambientHostView.dismissAssistantOverlayFromUser()
            else -> super.onBackPressed()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_WIZARD_MIC) {
            wizard?.onMicPermissionResult()
            ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.PERMISSION_GRANTED_CALLBACK)
        }
        if (requestCode == REQUEST_CODE_WIZARD_CAMERA) wizard?.onCameraPermissionResult()
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            ensurePermissionsAndStartVoiceService(VoiceServiceStartTrigger.PERMISSION_GRANTED_CALLBACK)
            pushFeedsToAmbientUi()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_HOME_ROLE) {
            wizard?.onHomeRoleResult()
            if (!kioskController.isHomeRoleHeld()) {
                Toast.makeText(
                    this,
                    "Default Home role not granted. Use Admin > Open Default Home Settings if needed.",
                    Toast.LENGTH_LONG
                ).show()
            }
            pushFeedsToAmbientUi()
        }
    }

    private fun importConfigFile(uri: Uri) {
        if (uri.scheme != "content") {
            wizard?.onConfigReadFailure()
            return
        }
        configImportJob?.cancel()
        configImportJob = configImportScope.launch {
            try {
                val bytes = readConfigOnce { contentResolver.openInputStream(uri) }
                wizard?.onConfigFile(bytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.FileNotFoundException) {
                wizard?.onConfigReadFailure()
            } catch (_: SecurityException) {
                wizard?.onConfigReadFailure()
            } catch (_: java.io.IOException) {
                wizard?.onConfigReadFailure()
            }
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
        val density = resources.displayMetrics.density
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        ambientHostView = OrbitAmbientHostView(
            context = this,
            preferencesStore = preferencesStore,
            callbacks = this
        )
        ambientHostView.registerCustomizationSection(buildHubExtensionsSectionProvider())

        // M1 safety hotspot anchored permanently at physical (0, 0) above all views.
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
            ambientHostView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(escapeHotspot)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val cutout = insets.displayCutout
            val safeInsets = BurnInMitigationEngine.computeSafeInsets(
                cutoutLeftPx = cutout?.safeInsetLeft ?: 0,
                cutoutTopPx = cutout?.safeInsetTop ?: 0,
                cutoutRightPx = cutout?.safeInsetRight ?: 0,
                cutoutBottomPx = cutout?.safeInsetBottom ?: 0,
                density = density
            )
            ambientHostView.applySafeInsets(safeInsets)
            insets
        }

        return root
    }

    private fun handleThermalAndPowerUpdate(decision: ThermalMitigationDecision) {
        currentDecision = decision
        applyBrightnessPolicy()
        pushFeedsToAmbientUi()
    }

    private fun applyBrightnessPolicy() {
        val thermalCap = currentDecision?.screenBrightnessCap
        val ambientCap = ambientHostView.recommendedBrightnessCap()
        val combinedCap = when {
            thermalCap != null && ambientCap != null -> minOf(thermalCap, ambientCap)
            thermalCap != null -> thermalCap
            else -> ambientCap
        }
        val target = combinedCap ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val params = window.attributes
        if (params.screenBrightness != target) {
            params.screenBrightness = target
            window.attributes = params
        }
    }

    private fun pushFeedsToAmbientUi() {
        val status = kioskController.currentStatus(isKeepScreenOnActive = true)
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        ambientHostView.updateSetupReadiness(
            SetupReadinessFeed(
                hasMicPermission = hasMic,
                isHomeRoleHeld = status.isHomeRoleHeld,
                isKioskArmed = status.isKioskArmed,
                isMaintenancePaused = status.isMaintenancePaused,
                isBatteryOptimizationIgnored = status.isBatteryOptimizationIgnored,
                isDeviceOwner = status.isDeviceOwner
            )
        )

        val prefs = ambientHostView.currentPreferences()
        val decision = currentDecision
        val effectiveTier = if (decision != null && decision.effectiveTier.ordinal < prefs.preferredTier.ordinal) {
            decision.effectiveTier
        } else {
            prefs.preferredTier
        }

        val linkSuffix = lastBootReason?.let { "Boot:$it" } ?: "Standalone"
        val voiceTelemetry = VoiceSatelliteService.telemetry
        val voiceSummary = when {
            prefs.isMicMuted || voiceTelemetry.isMicMuted -> "Mic Muted (OS Capture Off)"
            voiceTelemetry.isAudioRecordActive && voiceTelemetry.isEngineLoaded ->
                "Wake Live • ${voiceTelemetry.activeWakeWord.displayPhrase}"
            voiceTelemetry.serviceState == ServiceRuntimeState.RUNNING_FOREGROUND ->
                "FGS Live • Initializing"
            else -> "${voiceTelemetry.serviceState.name} • $linkSuffix"
        }

        val healthFeed = if (decision != null) {
            val snap = decision.snapshot
            ApplianceHealthFeed(
                powerSourceLabel = snap.powerSource.name,
                isPluggedIn = snap.isPluggedIn,
                isCharging = snap.isCharging,
                batteryPercent = snap.batteryPercent,
                batteryTempCelsius = snap.batteryTempCelsius,
                thermalSeverityLabel = snap.effectiveThermalSeverity.name,
                baseTier = prefs.preferredTier,
                effectiveTier = effectiveTier,
                activeAlerts = decision.activeAlerts.map { it.name },
                voiceFgsStatus = VoiceSatelliteService.runtimeState.name,
                linkStatus = linkSuffix,
                voiceRuntimeSummary = voiceSummary,
                gatewayLinkState = voiceTelemetry.hubLinkState,
                gatewayStatusLabel = voiceTelemetry.hubStatusLabel,
                unencryptedWarning = unencryptedWarning(prefs.moduleSettings)
            )
        } else {
            ApplianceHealthFeed(
                baseTier = prefs.preferredTier,
                effectiveTier = effectiveTier,
                voiceFgsStatus = VoiceSatelliteService.runtimeState.name,
                linkStatus = linkSuffix,
                voiceRuntimeSummary = voiceSummary,
                gatewayLinkState = voiceTelemetry.hubLinkState,
                gatewayStatusLabel = voiceTelemetry.hubStatusLabel,
                unencryptedWarning = unencryptedWarning(prefs.moduleSettings)
            )
        }

        ambientHostView.applyVisualTuning(
            VisualTuningConfig.forTier(tier = effectiveTier, panelType = prefs.panelType)
        )
        ambientHostView.updateApplianceHealth(healthFeed)
    }

    private fun unencryptedWarning(moduleSettings: Map<String, String>): String {
        val ha = HaIntegrationSettings.fromModuleSettings(moduleSettings)
        val names = HubBackendSettings.fromModuleSettings(moduleSettings).cleartextEndpointLabels() +
            listOfNotNull("Home Assistant".takeIf {
                ha.enabled && ha.allowInsecureLocal && CleartextPolicy.isCleartext(ha.wsUrl)
            })
        return if (names.isEmpty()) "" else "${CleartextPolicy.WARNING}: ${names.joinToString(", ")}"
    }

    /** Refuses cleartext URLs that leave the LAN; host names are resolved off the main thread. */
    private fun saveEndpointUrl(key: String, typed: String) {
        val schemes = if (key == HubSettingKeys.GATEWAY_WS_URL) listOf("ws", "wss") else listOf("http", "https")
        val url = if (typed.isBlank()) "" else PairingConfigParser.normalizeUrl(typed.trim(), schemes)
        if (url == null) {
            Toast.makeText(this, "Not saved. ${PairingError.INVALID_URL.message}", Toast.LENGTH_LONG).show()
            ambientHostView.refreshCustomizationDrawer()
            return
        }
        if (!CleartextPolicy.isCleartext(url)) {
            applyEndpointUrl(key, url)
            return
        }
        Thread {
            val error = CleartextPolicy.errorFor(url)
            runOnUiThread {
                if (error == null) {
                    applyEndpointUrl(key, url)
                } else {
                    Toast.makeText(this, "Not saved. $error", Toast.LENGTH_LONG).show()
                }
                ambientHostView.refreshCustomizationDrawer()
            }
        }.start()
    }

    private fun applyEndpointUrl(key: String, url: String) {
        val previous = ambientHostView.currentPreferences().moduleSettings[key].orEmpty()
        val previousOrigin = endpointOriginForComparison(previous)
        val nextOrigin = endpointOriginForComparison(url)
        if (previousOrigin != nextOrigin) {
            if (key == HubSettingKeys.GATEWAY_WS_URL) {
                PairingStore.forgetGatewayCredentials(secretStore)
                VoiceSatelliteService.saveSecret(SecretKeys.GATEWAY_TOKEN, "", ambientHostView.currentPreferences())
                Toast.makeText(this, "Gateway address changed: enter its token again.", Toast.LENGTH_LONG).show()
            } else {
                PairingStore.forgetApiCredentialsForEndpoint(key, secretStore)
                Toast.makeText(this, "Endpoint address changed: enter its API credentials again.", Toast.LENGTH_LONG).show()
            }
        }
        ambientHostView.updatePreferenceFromExtension(key, url)
    }

    private fun endpointOriginForComparison(url: String): String? =
        if (url.isBlank()) null else PairingConfigParser.origin(url) ?: "invalid:$url"

    // OrbitAmbientCallbacks
    override fun onGrantMicRequested() = requestMicrophonePermissionExplicitly()
    override fun onRequestHomeRole() = requestHomeRole()
    override fun onArmKioskRequested() = armKiosk()
    override fun onBatteryOptimizationRequested() = requestIgnoreBatteryOptimizations()
    override fun onOpenAdminEscapeHatch() = openAdminEscapeHatch()

    private fun buildHubExtensionsSectionProvider(): CustomizationSectionProvider =
        object : CustomizationSectionProvider {
            override val sectionId: String = "hub_extensions"

            override fun buildSection(currentValues: Map<String, String>): CustomizationSectionDescriptor {
                val t = VoiceSatelliteService.telemetry
                val effectiveValues = currentValues.toMutableMap().apply {
                    putIfAbsent(HubSettingKeys.BACKEND_MODE, HubBackendMode.DEFAULT.id)
                    putIfAbsent(HaSettingKeys.ENABLED, "false")
                    // Never a partial preview of the Gateway token.
                    put(
                        SecretKeys.GATEWAY_TOKEN,
                        if (secretStore.getSecret(SecretKeys.GATEWAY_TOKEN) != null) "Stored in Keystore" else ""
                    )
                    put(SecretKeys.OPENAI_API_KEY, VoiceSatelliteService.maskedSecret(SecretKeys.OPENAI_API_KEY))
                    put(SecretKeys.STT_API_KEY, VoiceSatelliteService.maskedSecret(SecretKeys.STT_API_KEY))
                    put(SecretKeys.LLM_API_KEY, VoiceSatelliteService.maskedSecret(SecretKeys.LLM_API_KEY))
                    put(SecretKeys.TTS_API_KEY, VoiceSatelliteService.maskedSecret(SecretKeys.TTS_API_KEY))
                    put(SecretKeys.HA_ACCESS_TOKEN, VoiceSatelliteService.maskedSecret(SecretKeys.HA_ACCESS_TOKEN))
                    put(SecretKeys.HA_NOISE_PSK, VoiceSatelliteService.maskedSecret(SecretKeys.HA_NOISE_PSK))
                    put(SecretKeys.HA_WYOMING_TOKEN, VoiceSatelliteService.maskedSecret(SecretKeys.HA_WYOMING_TOKEN))
                }
                val captureLabel = when {
                    t.isMicMuted -> "Muted (AudioRecord released)"
                    t.isAudioRecordActive -> "Active (16 kHz PCM16 • AEC ${if (t.isAecActive) "ON" else "OFF"})"
                    else -> "Standby (${t.serviceState.name})"
                }
                val engineLabel = if (t.isEngineLoaded) {
                    "${t.activeWakeWord.modelId}.tflite + ${if (t.isVadLoaded) "vad.tflite" else "no VAD"}"
                } else {
                    "Loading (${t.lastError ?: "pending"})"
                }
                val ttsLabel = if (t.isSystemTtsReady) "Android TTS ready" else "Offline caption/tone fallback"
                val cleartext = unencryptedWarning(ambientHostView.currentPreferences().moduleSettings)
                val statusTone = if (cleartext.isNotEmpty()) InfoTone.WARNING else when (t.hubLinkState) {
                    GatewayLinkState.AUTH_ERROR -> InfoTone.CRITICAL
                    GatewayLinkState.OFFLINE_DEGRADED, GatewayLinkState.RECONNECTING_BACKOFF -> InfoTone.WARNING
                    else -> if (t.isMicMuted) InfoTone.WARNING else InfoTone.ACCENT
                }
                val statusBody = buildString {
                    if (cleartext.isNotEmpty()) append("⚠ $cleartext\n")
                    append("• Hub Link: ${t.hubStatusLabel}")
                    if (!t.hubDetail.isNullOrBlank()) append(" (${t.hubDetail})")
                    append("\n• Routing: ${t.hubBackendSummary}")
                    append("\n• Home Assistant (M5): ${t.haLinkState.defaultLabel} • ${t.haStatusSummary}")
                    if (!t.hubLastTestSummary.isNullOrBlank()) {
                        append("\n• Last Probe: ${t.hubLastTestSummary}")
                    }
                    append("\n• Capture: $captureLabel")
                    append("\n• Wake Engine: $engineLabel")
                    append("\n• Offline TTS: $ttsLabel")
                    append("\n• Detections: ${t.wakeDetectionsCount} • Last Prob: ${String.format(java.util.Locale.US, "%.2f", t.lastWakeProbability)}")
                }

                val stageOptions = StageOverrideChoice.entries.map { SelectOption(it.id, it.label) }
                val notOfflineRule = SettingVisibilityRule(HubSettingKeys.BACKEND_MODE, notEqualsValue = HubBackendMode.OFFLINE_LOCAL.id)
                val overridesOnRule = SettingVisibilityRule(HubSettingKeys.PER_STAGE_OVERRIDES_ENABLED, equalsValue = "true")
                val haEnabledRule = SettingVisibilityRule(HaSettingKeys.ENABLED, equalsValue = "true")

                return CustomizationSectionDescriptor(
                    sectionId = sectionId,
                    tabLabel = "Hub & Voice",
                    headerTitle = "Hub, Voice & OpenBot Gateway",
                    order = 30,
                    controls = listOf(
                        ActionControl(
                            key = "setup_gateway",
                            title = "Gateway connection",
                            subtitle = "Scan, import or paste a setup config",
                            buttonLabel = "Edit",
                            actionId = "setup_gateway"
                        ),
                        ActionControl(
                            key = "setup_wake",
                            title = "Wake phrase",
                            subtitle = "Okay Nabu or Hey Jarvis",
                            buttonLabel = "Change",
                            actionId = "setup_wake"
                        ),
                        ActionControl(
                            key = "setup_mic",
                            title = "Microphone",
                            subtitle = "Permission for voice wake",
                            buttonLabel = "Review",
                            actionId = "setup_mic"
                        ),
                        ActionControl(
                            key = "disconnect_gateway",
                            title = "Disconnect",
                            subtitle = "Forget the Gateway and its token",
                            buttonLabel = "Disconnect",
                            actionId = "disconnect_gateway",
                            isDestructive = true
                        ),
                        InfoBannerControl(
                            key = "module_pipeline_slots",
                            title = "Live Hub & Voice Runtime",
                            body = statusBody,
                            tone = statusTone
                        ),
                        ActionControl(
                            key = "test_hub_connection",
                            title = "Test Connection",
                            subtitle = "Probes Gateway WS & OpenAI /v1/models (scrubbed)",
                            buttonLabel = "⚡ Test",
                            actionId = "test_hub_connection"
                        ),
                        SingleSelectControl(
                            key = HubSettingKeys.BACKEND_MODE,
                            title = "Primary Backend Mode",
                            subtitle = "M4 standalone OpenBot Gateway or OpenAI-compatible API",
                            options = HubBackendMode.entries.map { SelectOption(it.id, it.label) },
                            defaultOptionId = HubBackendMode.DEFAULT.id,
                            presentation = SelectPresentation.CHIPS
                        ),
                        TextControl(
                            key = HubSettingKeys.GATEWAY_WS_URL,
                            title = "OpenBot Gateway WebSocket URL",
                            defaultValue = "",
                            placeholder = "wss://openbot.tailnet.ts.net/ws/satellite",
                            maxLength = 160,
                            visibilityRule = SettingVisibilityRule(HubSettingKeys.BACKEND_MODE, equalsValue = HubBackendMode.OPENBOT_GATEWAY.id)
                        ),
                        TextControl(
                            key = SecretKeys.GATEWAY_TOKEN,
                            title = "Gateway Auth Token (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.GATEWAY_TOKEN),
                            placeholder = "Bearer token (AES-256-GCM)",
                            maxLength = 256,
                            isSecret = true,
                            visibilityRule = SettingVisibilityRule(HubSettingKeys.BACKEND_MODE, equalsValue = HubBackendMode.OPENBOT_GATEWAY.id)
                        ),
                        TextControl(
                            key = HubSettingKeys.DEVICE_ID,
                            title = "Satellite Device ID",
                            defaultValue = HubBackendSettings.DEFAULT_DEVICE_ID,
                            placeholder = "kitchen-oled",
                            maxLength = 64,
                            visibilityRule = SettingVisibilityRule(HubSettingKeys.BACKEND_MODE, equalsValue = HubBackendMode.OPENBOT_GATEWAY.id)
                        ),
                        TextControl(
                            key = HubSettingKeys.OPENAI_BASE_URL,
                            title = "OpenAI-Compatible Base URL",
                            defaultValue = "",
                            placeholder = "https://api.openai.com/v1",
                            maxLength = 160,
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = SecretKeys.OPENAI_API_KEY,
                            title = "OpenAI API Key (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.OPENAI_API_KEY),
                            placeholder = "API key (AES-256-GCM)",
                            maxLength = 256,
                            isSecret = true,
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = HubSettingKeys.LLM_MODEL,
                            title = "LLM Model",
                            defaultValue = HubBackendSettings.DEFAULT_LLM_MODEL,
                            placeholder = "gpt-4o-mini",
                            maxLength = 80,
                            quickPresets = listOf("gpt-4o-mini", "gpt-4.1-mini", "gpt-4o"),
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = HubSettingKeys.SYSTEM_PROMPT,
                            title = "System Prompt",
                            defaultValue = HubBackendSettings.DEFAULT_SYSTEM_PROMPT,
                            placeholder = "Concise voice assistant prompt",
                            maxLength = 240,
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = HubSettingKeys.STT_MODEL,
                            title = "STT Model",
                            defaultValue = HubBackendSettings.DEFAULT_STT_MODEL,
                            placeholder = "whisper-1",
                            maxLength = 64,
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = HubSettingKeys.TTS_MODEL,
                            title = "TTS Model",
                            defaultValue = HubBackendSettings.DEFAULT_TTS_MODEL,
                            placeholder = "tts-1",
                            maxLength = 64,
                            visibilityRule = notOfflineRule
                        ),
                        TextControl(
                            key = HubSettingKeys.TTS_VOICE,
                            title = "TTS Voice",
                            defaultValue = HubBackendSettings.DEFAULT_TTS_VOICE,
                            placeholder = "alloy",
                            maxLength = 40,
                            quickPresets = listOf("alloy", "nova", "verse", "echo"),
                            visibilityRule = notOfflineRule
                        ),
                        ToggleControl(
                            key = HubSettingKeys.PER_STAGE_OVERRIDES_ENABLED,
                            title = "Per-Stage Endpoint Overrides",
                            subtitle = "Configure STT, LLM, and TTS backends independently",
                            defaultValue = false
                        ),
                        SingleSelectControl(
                            key = HubSettingKeys.STT_STAGE,
                            title = "STT Stage Route",
                            options = stageOptions,
                            defaultOptionId = StageOverrideChoice.AUTO.id,
                            presentation = SelectPresentation.CHIPS,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = HubSettingKeys.STT_BASE_URL_OVERRIDE,
                            title = "STT Base URL Override",
                            defaultValue = "",
                            placeholder = "Optional /v1 base URL",
                            maxLength = 160,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = SecretKeys.STT_API_KEY,
                            title = "STT API Key Override (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.STT_API_KEY),
                            placeholder = "Optional override key",
                            maxLength = 256,
                            isSecret = true,
                            visibilityRule = overridesOnRule
                        ),
                        SingleSelectControl(
                            key = HubSettingKeys.LLM_STAGE,
                            title = "LLM Stage Route",
                            options = stageOptions,
                            defaultOptionId = StageOverrideChoice.AUTO.id,
                            presentation = SelectPresentation.CHIPS,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = HubSettingKeys.LLM_BASE_URL_OVERRIDE,
                            title = "LLM Base URL Override",
                            defaultValue = "",
                            placeholder = "Optional /v1 base URL",
                            maxLength = 160,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = SecretKeys.LLM_API_KEY,
                            title = "LLM API Key Override (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.LLM_API_KEY),
                            placeholder = "Optional override key",
                            maxLength = 256,
                            isSecret = true,
                            visibilityRule = overridesOnRule
                        ),
                        SingleSelectControl(
                            key = HubSettingKeys.TTS_STAGE,
                            title = "TTS Stage Route",
                            options = stageOptions,
                            defaultOptionId = StageOverrideChoice.AUTO.id,
                            presentation = SelectPresentation.CHIPS,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = HubSettingKeys.TTS_BASE_URL_OVERRIDE,
                            title = "TTS Base URL Override",
                            defaultValue = "",
                            placeholder = "Optional /v1 base URL",
                            maxLength = 160,
                            visibilityRule = overridesOnRule
                        ),
                        TextControl(
                            key = SecretKeys.TTS_API_KEY,
                            title = "TTS API Key Override (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.TTS_API_KEY),
                            placeholder = "Optional override key",
                            maxLength = 256,
                            isSecret = true,
                            visibilityRule = overridesOnRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.ENABLED,
                            title = "Home Assistant & Wyoming (M5)",
                            subtitle = "Optional & disabled by default (0 sockets / 0 mDNS)",
                            defaultValue = false
                        ),
                        ActionControl(
                            key = "test_ha_connection",
                            title = "Test HA / ESPHome / Wyoming",
                            subtitle = "Probes HA WS auth, TCP listeners, Noise PSK & Wyoming",
                            buttonLabel = "⚡ Test HA",
                            actionId = "test_hub_connection",
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.SHOW_ENTITY_TILES,
                            title = "Show Smart Home Tiles Card",
                            subtitle = "Displays live HA_ENTITY_TILES card in the carousel",
                            defaultValue = false,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = HaSettingKeys.WS_URL,
                            title = "Home Assistant URL",
                            defaultValue = "",
                            placeholder = "https://homeassistant.local:8123",
                            maxLength = 160,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.ALLOW_INSECURE_LOCAL,
                            title = "Allow Unencrypted HA (Warning)",
                            subtitle = "Sends your token over http:// — only to this device or a Tailscale VPN address",
                            defaultValue = false,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = SecretKeys.HA_ACCESS_TOKEN,
                            title = "HA Long-Lived Access Token (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.HA_ACCESS_TOKEN),
                            placeholder = "Long-lived token (AES-256-GCM)",
                            maxLength = 512,
                            isSecret = true,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.ASSIST_FAST_PATH_ENABLED,
                            title = "HA Assist Tier-1 Fast Path",
                            subtitle = "Runs HA Assist ahead of OpenBot; escalates unmatched queries",
                            defaultValue = true,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.VOICE_STREAMING_ENABLED,
                            title = "Send Voice to Home Assistant",
                            subtitle = "Streams the mic live after the wake word when HA is connected",
                            defaultValue = false,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.ESPHOME_ENABLED,
                            title = "ESPHome Native API (TCP 6053)",
                            subtitle = "Satellite server for HA auto-discovery & announcements",
                            defaultValue = true,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.REQUIRE_NOISE_PSK,
                            title = "Require Noise NNpsk0 Encryption",
                            subtitle = "Rejects plaintext TCP 6053 connections",
                            defaultValue = true,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = SecretKeys.HA_NOISE_PSK,
                            title = "ESPHome Noise PSK (Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.HA_NOISE_PSK),
                            placeholder = "Base64 32-byte PSK (AES-256-GCM)",
                            maxLength = 128,
                            isSecret = true,
                            visibilityRule = haEnabledRule
                        ),
                        ActionControl(
                            key = "generate_ha_noise_psk",
                            title = "Generate Noise NNpsk0 Key",
                            subtitle = "Creates a random 32-byte PSK inside Keystore vault",
                            buttonLabel = "Generate",
                            actionId = "generate_ha_noise_psk",
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.WYOMING_SATELLITE_ENABLED,
                            title = "Wyoming Satellite (TCP 10700)",
                            subtitle = "Exposes describe/info, PCM stream & synthesize/TTS",
                            defaultValue = false,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = HaSettingKeys.WYOMING_ALLOWED_CLIENTS,
                            title = "Wyoming Allowed Clients",
                            defaultValue = "",
                            placeholder = "Blank = Home Assistant URL host",
                            maxLength = 160,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = SecretKeys.HA_WYOMING_TOKEN,
                            title = "Wyoming Token (Optional, Keystore)",
                            defaultValue = VoiceSatelliteService.maskedSecret(SecretKeys.HA_WYOMING_TOKEN),
                            placeholder = "Stock Home Assistant cannot send one",
                            maxLength = 128,
                            isSecret = true,
                            visibilityRule = haEnabledRule
                        ),
                        ToggleControl(
                            key = HaSettingKeys.MDNS_ENABLED,
                            title = "mDNS Discovery Advertising",
                            subtitle = "Advertises ESPHome (_esphomelib._tcp) on the local network",
                            defaultValue = false,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = HaSettingKeys.WYOMING_STT_ENDPOINT,
                            title = "Wyoming STT Endpoint (Optional)",
                            defaultValue = "",
                            placeholder = "host:10300",
                            maxLength = 120,
                            visibilityRule = haEnabledRule
                        ),
                        TextControl(
                            key = HaSettingKeys.WYOMING_TTS_ENDPOINT,
                            title = "Wyoming TTS Endpoint (Optional)",
                            defaultValue = "",
                            placeholder = "host:10200",
                            maxLength = 120,
                            visibilityRule = haEnabledRule
                        ),
                        SingleSelectControl(
                            key = "activeWakePhrase",
                            title = "Wake Phrase",
                            subtitle = "Hot-reloads microWakeWord v2 model live",
                            options = listOf(
                                SelectOption(
                                    WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase,
                                    WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase
                                ),
                                SelectOption(
                                    WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE.displayPhrase,
                                    WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE.displayPhrase
                                )
                            ),
                            defaultOptionId = WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase,
                            presentation = SelectPresentation.CHIPS
                        ),
                        ToggleControl(
                            key = "isMicMuted",
                            title = "Microphone Mute",
                            subtitle = "Halts AudioRecord capture at the OS level",
                            defaultValue = false
                        ),
                        SingleSelectControl(
                            key = "wakeSensitivity",
                            title = "Wake Sensitivity",
                            subtitle = "Cutoff paired with vad.tflite speech gate",
                            options = listOf(
                                SelectOption("strict", "Strict (0.98)"),
                                SelectOption("balanced", "Balanced (0.97)"),
                                SelectOption("high", "High (0.93)")
                            ),
                            defaultOptionId = "balanced",
                            presentation = SelectPresentation.CHIPS
                        ),
                        TextControl(
                            key = "roomLabel",
                            title = "Default Hub Room Name",
                            defaultValue = "ASSISTANT",
                            placeholder = "Desk, Kitchen, Living...",
                            quickPresets = listOf("ASSISTANT", "DESK HUB", "LIVING", "BEDROOM")
                        ),
                        ActionControl(
                            key = "test_offline_tts",
                            title = "Test Offline Voice Reply",
                            subtitle = "Speaks local status (tap screen to interrupt)",
                            buttonLabel = "▶ Speak",
                            actionId = "test_offline_tts"
                        ),
                        ActionControl(
                            key = "open_kiosk_admin",
                            title = "Kiosk & Device Controls",
                            subtitle = "HOME role, PIN, battery & charge guide",
                            buttonLabel = "Open Admin",
                            actionId = "open_kiosk_admin"
                        ),
                        ActionControl(
                            key = "reset_all_customizations",
                            title = "Reset All Customizations",
                            subtitle = "Restores default deck, theme, and clears Keystore secrets",
                            buttonLabel = "Reset All",
                            actionId = "reset_all_customizations",
                            isDestructive = true
                        )
                    )
                )
            }

            override fun onSettingChanged(key: String, newValue: String) {
                if (key in SecretKeys.ALL) {
                    VoiceSatelliteService.saveSecret(key, newValue, ambientHostView.currentPreferences())
                    Toast.makeText(
                        this@MainActivity,
                        if (newValue.isBlank()) "Secret removed from Keystore." else "Secret encrypted in Keystore.",
                        Toast.LENGTH_SHORT
                    ).show()
                    ambientHostView.refreshCustomizationDrawer()
                    return
                }
                if (key == HaSettingKeys.SHOW_ENTITY_TILES) {
                    ambientHostView.setSlotEnabledFromExtension(
                        AmbientUiDefaults.SLOT_SMART_HOME,
                        newValue.toBooleanStrictOrNull() ?: false
                    )
                }
                if (key == HaSettingKeys.ENABLED && newValue.toBooleanStrictOrNull() == false) {
                    ambientHostView.setSlotEnabledFromExtension(AmbientUiDefaults.SLOT_SMART_HOME, false)
                }
                if (key in ENDPOINT_URL_KEYS) {
                    saveEndpointUrl(key, newValue)
                    return
                }
                ambientHostView.updatePreferenceFromExtension(key, newValue)
            }

            override fun onActionTriggered(actionId: String) {
                when (actionId) {
                    "generate_ha_noise_psk" -> {
                        val masked = VoiceSatelliteService.generateHaNoisePsk(ambientHostView.currentPreferences())
                        Toast.makeText(
                            this@MainActivity,
                            if (masked.isNotEmpty()) "Noise PSK generated ($masked)." else "Voice service not ready.",
                            Toast.LENGTH_SHORT
                        ).show()
                        ambientHostView.refreshCustomizationDrawer()
                    }
                    "setup_gateway" -> openWizard(OnboardingStep.PAIR, reentry = true)
                    "setup_wake" -> openWizard(OnboardingStep.WAKE, reentry = true)
                    "setup_mic" -> openWizard(OnboardingStep.WELCOME, reentry = true)
                    "disconnect_gateway" -> confirmDisconnect()
                    "test_hub_connection" -> {
                        Toast.makeText(this@MainActivity, "Testing connection…", Toast.LENGTH_SHORT).show()
                        VoiceSatelliteService.testHubConnection(ambientHostView.currentPreferences()) { report ->
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, report.summary, Toast.LENGTH_LONG).show()
                                pushFeedsToAmbientUi()
                                ambientHostView.refreshCustomizationDrawer()
                            }
                        }
                    }
                    "test_offline_tts" -> {
                        ambientHostView.closeCustomizationDrawer()
                        VoiceSatelliteService.triggerOfflineTtsTest(ambientHostView.currentPreferences().roomLabel)
                    }
                    "open_kiosk_admin" -> {
                        ambientHostView.closeCustomizationDrawer()
                        openAdminEscapeHatch()
                    }
                    "reset_all_customizations" -> {
                        VoiceSatelliteService.clearAllSecrets()
                        ambientHostView.resetAllCustomizations()
                        Toast.makeText(this@MainActivity, "Customizations and secrets reset.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    override fun onPreferencesPersisted(prefs: AmbientUiPreferences) {
        VoiceSatelliteService.setActiveWakePhrase(prefs.activeWakePhrase)
        VoiceSatelliteService.setMicMuted(prefs.isMicMuted)
        VoiceSatelliteService.setWakeSensitivity(prefs.moduleSettings["wakeSensitivity"])
        VoiceSatelliteService.applyHubPreferences(prefs)
        applyBrightnessPolicy()
        pushFeedsToAmbientUi()
    }

    override fun onWakePhraseToggled() {
        val current = ambientHostView.currentPreferences().activeWakePhrase
        val next = if (current == WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase) {
            WakeWordPolicy.GOOGLE_HOME_SAFE_ALTERNATIVE.displayPhrase
        } else {
            WakeWordPolicy.DEFAULT_WAKE_WORD.displayPhrase
        }
        ambientHostView.updateWakePhrase(next)
    }

    override fun onCancelActiveVoiceTurn() {
        VoiceSatelliteService.cancelActiveTurn()
    }

    override fun onHaEntityTileTapped(entityId: String, currentIsOn: Boolean) {
        VoiceSatelliteService.toggleHaEntity(entityId, currentIsOn)
    }

    private fun ensurePermissionsAndStartVoiceService(trigger: VoiceServiceStartTrigger) {
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val isKeyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        // Setup explains the microphone before asking, so no automatic prompt while it is due.
        val setupDue = !this::onboardingProgress.isInitialized || wizard != null
        if (!hasMic && !isKeyguardLocked && !permissionsRequestedThisSession && !setupDue) {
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
            window.decorView.post { pushFeedsToAmbientUi() }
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
            Toast.makeText(this, "Reboot Assistant already holds Default Home.", Toast.LENGTH_SHORT).show()
            pushFeedsToAmbientUi()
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
        pushFeedsToAmbientUi()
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
            .setTitle("Reboot Assistant Admin")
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
                        pushFeedsToAmbientUi()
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
        pushFeedsToAmbientUi()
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
                pushFeedsToAmbientUi()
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
    }
}
