package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.AmbientWidgetController
import ai.openbot.satellite.core.contracts.AssistantSessionState
import ai.openbot.satellite.core.contracts.CustomizationSectionProvider
import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.GatewayLinkState
import ai.openbot.satellite.core.contracts.GatewayPinboardPayload
import ai.openbot.satellite.core.contracts.HaEntityTileState
import ai.openbot.satellite.core.contracts.HaIntegrationLinkState
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import ai.openbot.satellite.core.contracts.WidgetSlotConfig
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Calendar
import kotlin.math.max

interface OrbitAmbientCallbacks {
    fun onGrantMicRequested()
    fun onRequestHomeRole()
    fun onArmKioskRequested()
    fun onBatteryOptimizationRequested()
    fun onOpenAdminEscapeHatch()
    fun onPreferencesPersisted(prefs: AmbientUiPreferences)
    fun onWakePhraseToggled()
    fun onCancelActiveVoiceTurn() {}
    fun onHaEntityTileTapped(entityId: String, currentIsOn: Boolean) {}
}

/**
 * Landscape OLED-first ambient hub host implementing [AmbientSurfaceHost] and
 * [AmbientWidgetController].
 *
 * Strictly `0 Hz` event-driven idle rendering:
 * - Zero Choreographer or animation loops at rest
 * - Discrete `ACTION_TIME_TICK` updates every card polymorphically via [BaseOrbitCardView.onMinuteTick]
 * - Discrete Lissajous pixel drift + 4-quadrant macro shift on OLED panels
 * - Tier-scaled scrolling pagination indicator (`Minimal Snap` / `Liquid Worm` / `Plasma Flare`)
 * - Modular [AmbientWidgetRegistry] + declarative [CustomizationSectionProvider] drawer
 */
class OrbitAmbientHostView(
    context: Context,
    private val preferencesStore: AmbientPreferencesStore,
    private val callbacks: OrbitAmbientCallbacks
) : FrameLayout(context), AmbientSurfaceHost, AmbientWidgetController {

    override val controller: AmbientWidgetController
        get() = this

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    private var prefs: AmbientUiPreferences = preferencesStore.load()
    private val soundEngine = OrbitSoundEngine(context)
    private var currentTuning: VisualTuningConfig = VisualTuningConfig.forTier(prefs.preferredTier, prefs.panelType)
    private var setupFeed: SetupReadinessFeed = SetupReadinessFeed()
    private var healthFeed: ApplianceHealthFeed = ApplianceHealthFeed()
    private var weatherFeed: WeatherFeed = WeatherFeed()
    private var agendaFeed: List<AgendaItemFeed> = emptyList()
    private var hasLiveAgendaFeed: Boolean = false
    private var pinboardOverrides: LinkedHashMap<String, GatewayPinboardPayload> = LinkedHashMap()
    private var lastAnswerFeed: LastAnswerFeed = LastAnswerFeed()
    private var haLinkState: HaIntegrationLinkState = HaIntegrationLinkState.DISABLED
    private var haEntities: Map<String, HaEntityTileState> = emptyMap()

    private var currentState: OrbitAmbientState = OrbitAmbientState.IDLE
    private var lastSoundedState: OrbitAmbientState = OrbitAmbientState.IDLE
    private var lastFocusedIndexForSound: Int = -1
    private var safeInsets: SafeInsetsPx = BurnInMitigationEngine.computeSafeInsets(0, 0, 0, 0, density)
    private var driftStep: Int = 0
    private var quadrantStep: Int = 0
    private var currentDrift: BurnInOffsetPx = BurnInOffsetPx(0, 0, 0, 0)
    private var isSensorNightDim: Boolean = false
    private var activeTimerSummary: String = "No active timers"
    private var isReceiverRegistered: Boolean = false
    private var isLifecycleStarted: Boolean = false
    private var hasInitializedFocus: Boolean = false

    private val stageColumn = LinearLayout(context)
    private val topRail = TopAmbientRailView(context)
    private val carousel = OrbitCarouselView(context)
    private val paginationIndicator = OrbitPaginationIndicatorView(context)
    private val assistantOverlay = OrbitAssistantOverlayView(context)
    private val customizationDrawer = OrbitCustomizationDrawerView(context)

    private val activeCards = mutableListOf<BaseOrbitCardView>()
    private var lastDeckSignature: String = ""

    private val cardActions = OrbitCardActions(
        onGrantMic = { callbacks.onGrantMicRequested() },
        onRequestHomeRole = { callbacks.onRequestHomeRole() },
        onArmKiosk = { callbacks.onArmKioskRequested() },
        onBatteryOpt = { callbacks.onBatteryOptimizationRequested() },
        onOpenAdmin = { callbacks.onOpenAdminEscapeHatch() },
        onToggleMicMute = {
            prefs = prefs.copy(isMicMuted = !prefs.isMicMuted)
            persistAndRefresh()
        },
        onToggleNightDim = {
            val next = if (isNightDimActive()) NightDimPolicy.OFF else NightDimPolicy.ALWAYS_DIM
            prefs = prefs.copy(nightDimPolicy = next)
            persistAndRefresh()
        },
        onToggleSoundEffects = {
            prefs = prefs.copy(soundEffectsEnabled = !prefs.soundEffectsEnabled)
            persistAndRefresh()
        },
        onCycleTier = {
            val nextTier = when (prefs.preferredTier) {
                PerformanceTier.TIER_0_ULTRA_LIGHT -> PerformanceTier.TIER_1_BALANCED
                PerformanceTier.TIER_1_BALANCED -> PerformanceTier.TIER_2_HIGH_CRAFT
                PerformanceTier.TIER_2_HIGH_CRAFT -> PerformanceTier.TIER_0_ULTRA_LIGHT
            }
            prefs = prefs.copy(preferredTier = nextTier, autoTierEnabled = false)
            currentTuning = VisualTuningConfig.forTier(
                minTier(nextTier, healthFeed.effectiveTier),
                prefs.panelType
            )
            persistAndRefresh()
        },
        onSimulateWake = { startDemoTurn() },
        onSwapWakePhrase = { callbacks.onWakePhraseToggled() },
        onStepDriftNow = { stepPixelDrift(advanceQuadrant = false) },
        onOpenCustomize = {
            soundEngine.play(OrbitSoundCue.DRAWER_OPEN)
            customizationDrawer.open()
        },
        onTimerSummaryChanged = { summary ->
            activeTimerSummary = summary
            bindAllCardsRuntime()
        },
        onSoundCue = { cue -> soundEngine.play(cue) },
        onHaEntityTileTapped = { entityId, isOn -> callbacks.onHaEntityTileTapped(entityId, isOn) }
    )

    private val timeTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = System.currentTimeMillis()
            activeCards.forEach { it.onMinuteTick(now) }
            evaluateNightDimState()
        }
    }

    private val driftRunnable = object : Runnable {
        override fun run() {
            if (!isLifecycleStarted) return
            stepPixelDrift(advanceQuadrant = false)
            scheduleNextDriftTick()
        }
    }

    private val sensorLowLuxRunnable = Runnable {
        if (!isSensorNightDim) {
            isSensorNightDim = true
            applyVisualState()
        }
    }

    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (prefs.nightDimPolicy != NightDimPolicy.AUTO) return
            val lux = event.values.firstOrNull() ?: return
            if (lux < 8f) {
                if (!isSensorNightDim) {
                    mainHandler.removeCallbacks(sensorLowLuxRunnable)
                    mainHandler.postDelayed(sensorLowLuxRunnable, 6_000L)
                }
            } else if (lux > 18f) {
                mainHandler.removeCallbacks(sensorLowLuxRunnable)
                if (isSensorNightDim) {
                    isSensorNightDim = false
                    applyVisualState()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val lastAnswerReturnRunnable = Runnable {
        if (prefs.autoReturnToClock && currentState == OrbitAmbientState.IDLE) {
            carousel.scrollToSlot(AmbientUiDefaults.SLOT_CLOCK, animate = true)
        }
    }

    private var minuteTickCountForQuadrant = 0
    private val quadrantTickRunnable = object : Runnable {
        override fun run() {
            if (!isLifecycleStarted) return
            minuteTickCountForQuadrant++
            val targetMin = currentTuning.quadrantShiftIntervalMin.coerceAtLeast(1)
            if (minuteTickCountForQuadrant >= targetMin) {
                minuteTickCountForQuadrant = 0
                stepPixelDrift(advanceQuadrant = true)
            }
            mainHandler.postDelayed(this, 60_000L)
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        setBackgroundColor(panelBackgroundColor())

        stageColumn.apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        carousel.onFocusChanged = { index, count, _ ->
            if (carousel.isMoving() && index != lastFocusedIndexForSound) {
                soundEngine.playCarouselTick(index, count)
            }
            lastFocusedIndexForSound = index
            paginationIndicator.updateProgress(
                continuousPage = index.toFloat(),
                count = count,
                velocityPagesPerSec = 0f,
                isMoving = carousel.isMoving(),
                accentArgb = prefs.accentPreset.primaryArgb
            )
        }
        carousel.onScrollProgressChanged = { continuousPage, count, velocityPagesPerSec, isMoving ->
            paginationIndicator.updateProgress(
                continuousPage = continuousPage,
                count = count,
                velocityPagesPerSec = velocityPagesPerSec,
                isMoving = isMoving,
                accentArgb = prefs.accentPreset.primaryArgb
            )
        }
        carousel.onSnapSettled = { _ ->
            paginationIndicator.triggerSnapArrivalFlare()
            soundEngine.play(OrbitSoundCue.CAROUSEL_SETTLE)
        }
        paginationIndicator.onPageTappedOrScrubbed = { idx ->
            carousel.scrollToIndex(idx, animate = true)
        }

        stageColumn.addView(topRail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        stageColumn.addView(carousel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        stageColumn.addView(paginationIndicator, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))

        addView(stageColumn, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(assistantOverlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(customizationDrawer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        topRail.onSimulateClicked = { startDemoTurn() }
        topRail.onCustomizeClicked = {
            soundEngine.play(OrbitSoundCue.DRAWER_OPEN)
            customizationDrawer.open()
        }
        topRail.onWakePillClicked = {
            callbacks.onWakePhraseToggled()
            soundEngine.play(OrbitSoundCue.TAP_SOFT)
        }
        topRail.onHubStatusClicked = {
            soundEngine.play(OrbitSoundCue.DRAWER_OPEN)
            customizationDrawer.open("hub_extensions")
        }

        assistantOverlay.onStatePresented = { st, _ ->
            currentState = st
            soundForVoiceState(st)
            applyBackdropRecede(active = true)
        }
        assistantOverlay.onDemoTurnCompleted = { prompt, answer ->
            lastAnswerFeed = LastAnswerFeed(prompt, answer, "Demo", System.currentTimeMillis())
            bindAllCardsRuntime()
            carousel.scrollToSlot(AmbientUiDefaults.SLOT_LAST_ANSWER, animate = true)
            scheduleLastAnswerAutoReturn()
        }
        assistantOverlay.onUserDismissedOverlay = {
            soundEngine.play(OrbitSoundCue.VOICE_DISMISS)
            callbacks.onCancelActiveVoiceTurn()
        }
        assistantOverlay.onRequestDismissToIdle = {
            currentState = OrbitAmbientState.IDLE
            lastSoundedState = OrbitAmbientState.IDLE
            applyBackdropRecede(active = false)
            applyVisualState()
        }
        assistantOverlay.onManualStateSelected = { st ->
            currentState = st
            if (st == OrbitAmbientState.IDLE || st == OrbitAmbientState.OFFLINE_DEGRADED) {
                lastSoundedState = st
            }
            val active = st != OrbitAmbientState.IDLE && st != OrbitAmbientState.OFFLINE_DEGRADED
            applyBackdropRecede(active)
            topRail.bind(prefs, currentState, healthFeed)
        }

        customizationDrawer.onPreferencesChanged = { updated ->
            prefs = updated
            preferencesStore.save(prefs)
            callbacks.onPreferencesPersisted(prefs)
            currentTuning = VisualTuningConfig.forTier(
                tier = minTier(prefs.preferredTier, healthFeed.effectiveTier),
                panelType = prefs.panelType
            )
            rebuildDeckIfNeeded(preserveFocus = true)
            applyVisualState()
            scheduleNextDriftTick()
        }
        customizationDrawer.onSlotAddedAndFocusRequested = { slotId ->
            carousel.scrollToSlot(slotId, animate = true)
        }
        customizationDrawer.onStepDriftNow = {
            stepPixelDrift(advanceQuadrant = false)
        }
        customizationDrawer.onOpenKioskAdmin = {
            callbacks.onOpenAdminEscapeHatch()
        }
        customizationDrawer.onSoundCue = { cue -> soundEngine.play(cue) }
        customizationDrawer.onPreviewSoundPack = { theme -> soundEngine.previewTheme(theme) }

        rebuildDeckIfNeeded(preserveFocus = false)
        applySafeInsets(safeInsets)
        applyVisualState()
    }

    fun currentPreferences(): AmbientUiPreferences = prefs

    fun registerCustomizationSection(provider: CustomizationSectionProvider) {
        customizationDrawer.registerSectionProvider(provider)
    }

    fun unregisterCustomizationSection(sectionId: String) {
        customizationDrawer.unregisterSectionProvider(sectionId)
    }

    fun updatePreferenceFromExtension(key: String, value: String) {
        prefs = prefs.withControlValue(key, value)
        currentTuning = VisualTuningConfig.forTier(
            tier = minTier(prefs.preferredTier, healthFeed.effectiveTier),
            panelType = prefs.panelType
        )
        persistAndRefresh()
    }

    fun updatePreferencesFromExtension(values: Map<String, String>) {
        prefs = values.entries.fold(prefs) { current, (key, value) ->
            current.withControlValue(key, value)
        }
        currentTuning = VisualTuningConfig.forTier(
            tier = minTier(prefs.preferredTier, healthFeed.effectiveTier),
            panelType = prefs.panelType
        )
        persistAndRefresh()
    }

    fun resetAllCustomizations() {
        prefs = AmbientUiPreferences().normalized()
        currentTuning = VisualTuningConfig.forTier(prefs.preferredTier, prefs.panelType)
        driftStep = 0
        quadrantStep = 0
        currentDrift = BurnInOffsetPx(0, 0, 0, 0)
        stageColumn.translationX = 0f
        stageColumn.translationY = 0f
        persistAndRefresh()
    }

    fun onHostStart() {
        if (isLifecycleStarted) return
        isLifecycleStarted = true
        soundEngine.onHostStart()
        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            context.registerReceiver(timeTickReceiver, filter)
            isReceiverRegistered = true
        }
        if (lightSensor != null && prefs.nightDimPolicy == NightDimPolicy.AUTO) {
            sensorManager?.registerListener(lightListener, lightSensor, SensorManager.SENSOR_DELAY_NORMAL)
        }
        val now = System.currentTimeMillis()
        activeCards.forEach { it.onMinuteTick(now) }
        scheduleNextDriftTick()
        mainHandler.removeCallbacks(quadrantTickRunnable)
        mainHandler.postDelayed(quadrantTickRunnable, 60_000L)
    }

    fun onHostStop() {
        isLifecycleStarted = false
        soundEngine.onHostStop()
        mainHandler.removeCallbacks(driftRunnable)
        mainHandler.removeCallbacks(quadrantTickRunnable)
        mainHandler.removeCallbacks(sensorLowLuxRunnable)
        mainHandler.removeCallbacks(lastAnswerReturnRunnable)
        assistantOverlay.hideToIdle()
        applyBackdropRecede(active = false)
        if (isReceiverRegistered) {
            runCatching { context.unregisterReceiver(timeTickReceiver) }
            isReceiverRegistered = false
        }
        sensorManager?.unregisterListener(lightListener)
    }

    fun applySafeInsets(insets: SafeInsetsPx) {
        if (insets == safeInsets && stageColumn.paddingTop == insets.top) return
        safeInsets = insets
        topRail.setSafeMargins(insets.left + currentDrift.railInsetExtraPx, insets.right)
        paginationIndicator.setPadding(insets.left, 0, insets.right, 0)
        stageColumn.setPadding(0, insets.top, 0, insets.bottom)
        assistantOverlay.applySafeInsets(insets)
        customizationDrawer.applySafeInsets(insets)
    }

    fun updateSetupReadiness(feed: SetupReadinessFeed) {
        if (feed == setupFeed && lastDeckSignature.isNotEmpty()) return
        setupFeed = feed
        rebuildDeckIfNeeded(preserveFocus = hasInitializedFocus)
        bindAllCardsRuntime()
    }

    fun updateApplianceHealth(feed: ApplianceHealthFeed) {
        if (feed == healthFeed) return
        healthFeed = feed
        bindAllCardsRuntime()
        topRail.bind(prefs, currentState, healthFeed)
        customizationDrawer.bindState(prefs, healthFeed, currentDrift, effectiveDriftTuning())
    }

    fun updateWakePhrase(phrase: String) {
        if (prefs.activeWakePhrase != phrase) {
            prefs = prefs.copy(activeWakePhrase = phrase)
            persistAndRefresh()
        }
    }

    fun refreshCustomizationDrawer() {
        customizationDrawer.bindState(prefs, healthFeed, currentDrift, effectiveDriftTuning())
    }

    fun triggerTier0Timer(durationSec: Int) {
        activeCards.filterIsInstance<TimersAgendaCardView>().firstOrNull()?.startTimer(durationSec)
    }

    fun cancelTier0Timer() {
        activeCards.filterIsInstance<TimersAgendaCardView>().forEach { it.stopTimerFromExternal() }
    }

    fun updateWeatherFeed(feed: WeatherFeed) {
        weatherFeed = feed
        bindAllCardsRuntime()
    }

    fun updateAgendaFeed(items: List<AgendaItemFeed>) {
        agendaFeed = items
        hasLiveAgendaFeed = true
        bindAllCardsRuntime()
    }

    fun updatePinboardFeed(payload: GatewayPinboardPayload) {
        val targetKey = payload.slotId?.takeIf { it.isNotBlank() } ?: "*"
        pinboardOverrides[targetKey] = payload
        val hasActivePinboard = prefs.enabledSlots().any {
            AmbientWidgetRegistry.resolveBlueprintId(it) == AmbientWidgetBlueprint.BLUEPRINT_PINBOARD
        }
        if (!hasActivePinboard) {
            val bp = AmbientWidgetRegistry.getBlueprint(AmbientWidgetBlueprint.BLUEPRINT_PINBOARD)
            if (bp != null) {
                val (next, _) = prefs.addSlotInstance(
                    bp,
                    overrides = mapOf(
                        "title" to payload.title,
                        "badge" to payload.badge,
                        "body" to payload.body,
                        "accentBorder" to payload.accentBorder.toString()
                    )
                )
                prefs = next
                preferencesStore.save(prefs)
                rebuildDeckIfNeeded(preserveFocus = true)
            }
        }
        bindAllCardsRuntime()
    }

    fun updateHaEntitiesFeed(linkState: HaIntegrationLinkState, entities: Map<String, HaEntityTileState>) {
        if (linkState == haLinkState && entities == haEntities) return
        haLinkState = linkState
        haEntities = entities
        bindAllCardsRuntime()
    }

    fun setSlotEnabledFromExtension(slotId: String, enabled: Boolean) {
        val exists = prefs.deckItems.any { it.slot.slotId == slotId }
        val next = if (exists) {
            prefs.setSlotEnabled(slotId, enabled)
        } else if (enabled && slotId == AmbientUiDefaults.SLOT_SMART_HOME) {
            val bp = AmbientWidgetRegistry.getBlueprint(AmbientWidgetBlueprint.BLUEPRINT_SMART_HOME) ?: return
            prefs.addSlotInstance(bp).first
        } else {
            return
        }
        if (next != prefs) {
            prefs = next
            preferencesStore.save(prefs)
            rebuildDeckIfNeeded(preserveFocus = true)
            applyVisualState()
        }
    }

    fun reloadPreferencesFromStore() {
        prefs = preferencesStore.load()
        currentTuning = VisualTuningConfig.forTier(
            tier = minTier(prefs.preferredTier, healthFeed.effectiveTier),
            panelType = prefs.panelType
        )
        rebuildDeckIfNeeded(preserveFocus = true)
        applyVisualState()
        scheduleNextDriftTick()
    }

    fun markFeedsCachedOnOffline() {
        if (weatherFeed.currentTempCelsius != null && !weatherFeed.isCached) {
            weatherFeed = weatherFeed.copy(isCached = true, cacheAgeMinutes = max(1, weatherFeed.cacheAgeMinutes))
            bindAllCardsRuntime()
        }
    }

    fun isNightDimActive(): Boolean = when (prefs.nightDimPolicy) {
        NightDimPolicy.ALWAYS_DIM -> true
        NightDimPolicy.OFF -> false
        NightDimPolicy.AUTO -> isSensorNightDim || isScheduledNightHour()
    }

    fun recommendedBrightnessCap(): Float? = when {
        isNightDimActive() -> 0.06f
        prefs.panelType == DisplayPanelType.LCD -> currentTuning.lcdIdleBacklightFloor
        else -> null
    }

    fun startDemoTurn() {
        customizationDrawer.close()
        assistantOverlay.startDemoWalkthrough()
    }

    fun notifyTurnError(message: String) {
        assistantOverlay.showState(OrbitAmbientState.ERROR_TRANSIENT, message)
        mainHandler.postDelayed({ assistantOverlay.cancelAllAndReturnToIdle() }, 2_500L)
    }

    fun openCustomizationDrawer(initialTabId: String? = null) {
        customizationDrawer.open(initialTabId)
    }

    fun closeCustomizationDrawer(fromUser: Boolean = false) {
        customizationDrawer.close(fromUser = fromUser)
    }

    fun dismissAssistantOverlayFromUser() {
        assistantOverlay.cancelAllAndReturnToIdle(fromUser = true)
    }

    fun setLiveVoiceRms(rms: Float) {
        if (currentState == OrbitAmbientState.LISTENING) {
            assistantOverlay.setAudioRms(rms)
        }
    }

    fun recordVoiceTurnAnswer(prompt: String, answer: String, sourceLabel: String = "On-Device M3") {
        lastAnswerFeed = LastAnswerFeed(prompt, answer, sourceLabel, System.currentTimeMillis())
        bindAllCardsRuntime()
        carousel.scrollToSlot(AmbientUiDefaults.SLOT_LAST_ANSWER, animate = true)
        scheduleLastAnswerAutoReturn()
    }

    fun isDrawerOpen(): Boolean = customizationDrawer.isOpen()

    fun isAssistantOverlayVisible(): Boolean = assistantOverlay.isOverlayActive()

    override fun renderLayout(slots: List<WidgetSlotConfig>) {
        prefs = prefs.withOrderedSlots(slots)
        preferencesStore.save(prefs)
        rebuildDeckIfNeeded(preserveFocus = true)
        applyVisualState()
    }

    override fun updateSessionState(state: AssistantSessionState, displayText: String?) {
        val mapped = when (state) {
            AssistantSessionState.IDLE -> OrbitAmbientState.IDLE
            AssistantSessionState.WAKE_DETECTED -> OrbitAmbientState.WAKE_DETECTED
            AssistantSessionState.LISTENING -> OrbitAmbientState.LISTENING
            AssistantSessionState.THINKING -> OrbitAmbientState.THINKING
            AssistantSessionState.SPEAKING -> OrbitAmbientState.SPEAKING
            AssistantSessionState.ANNOUNCING -> OrbitAmbientState.ANNOUNCING
            AssistantSessionState.OFFLINE_DEGRADED -> OrbitAmbientState.OFFLINE_DEGRADED
        }
        currentState = mapped
        if (mapped == OrbitAmbientState.IDLE || mapped == OrbitAmbientState.OFFLINE_DEGRADED) {
            assistantOverlay.hideToIdle()
            applyBackdropRecede(active = false)
            if (mapped == OrbitAmbientState.IDLE && !displayText.isNullOrBlank()) {
                lastAnswerFeed = LastAnswerFeed(lastAnswerFeed.promptText, displayText, "Gateway", System.currentTimeMillis())
                bindAllCardsRuntime()
            }
            applyVisualState()
        } else {
            assistantOverlay.showState(mapped, displayText)
        }
    }

    override fun applyVisualTuning(config: VisualTuningConfig) {
        if (config == currentTuning) return
        currentTuning = config
        applyVisualState()
    }

    private fun persistAndRefresh() {
        preferencesStore.save(prefs)
        callbacks.onPreferencesPersisted(prefs)
        rebuildDeckIfNeeded(preserveFocus = true)
        applyVisualState()
        scheduleNextDriftTick()
    }

    private fun rebuildDeckIfNeeded(preserveFocus: Boolean) {
        val enabledSlots = prefs.enabledSlots()
        val showSetup = setupFeed.shouldShowCard
        val signature = buildString {
            if (showSetup) append("SETUP|")
            enabledSlots.forEachIndexed { i, slot ->
                if (i > 0) append(',')
                append(slot.slotId).append(':').append(slot.kind).append(':').append(slot.columnSpan)
            }
        }
        if (signature == lastDeckSignature) {
            bindAllCardsRuntime()
            return
        }
        lastDeckSignature = signature

        val previousFocusSlot = if (preserveFocus) carousel.currentFocusedSlotId() else null
        activeCards.clear()

        if (showSetup) {
            activeCards.add(
                SetupReadinessCardView(
                    context = context,
                    onGrantMic = cardActions.onGrantMic,
                    onRequestHomeRole = cardActions.onRequestHomeRole,
                    onArmKiosk = cardActions.onArmKiosk,
                    onBatteryOpt = cardActions.onBatteryOpt,
                    onOpenAdmin = cardActions.onOpenAdmin
                )
            )
        }

        for (slot in enabledSlots) {
            activeCards.add(OrbitCardFactory.createCard(context, slot, cardActions))
        }

        val targetSlot = previousFocusSlot ?: AmbientUiDefaults.SLOT_CLOCK
        hasInitializedFocus = true
        carousel.setCards(activeCards, initialFocusSlotId = targetSlot)
        bindAllCardsRuntime()
        paginationIndicator.configure(
            style = prefs.paginationStyle,
            tier = currentTuning.tier,
            accentArgb = prefs.accentPreset.primaryArgb,
            targetFps = currentTuning.activeAnimationFps
        )
        paginationIndicator.updateProgress(
            continuousPage = carousel.currentFocusedIndex().toFloat(),
            count = activeCards.size,
            velocityPagesPerSec = 0f,
            isMoving = false,
            accentArgb = prefs.accentPreset.primaryArgb
        )
    }

    private fun bindAllCardsRuntime() {
        val runtime = OrbitWidgetRuntimeSnapshot(
            prefs = prefs,
            setupFeed = setupFeed,
            healthFeed = healthFeed,
            weatherFeed = weatherFeed,
            agendaFeed = agendaFeed,
            hasLiveAgendaFeed = hasLiveAgendaFeed,
            pinboardOverrides = pinboardOverrides.toMap(),
            lastAnswerFeed = lastAnswerFeed,
            activeTimerSummary = activeTimerSummary,
            isNightDimActive = isNightDimActive(),
            nowMs = System.currentTimeMillis(),
            haLinkState = haLinkState,
            haEntities = haEntities
        )
        val slotsById = prefs.enabledSlots().associateBy { it.slotId }
        for (card in activeCards) {
            if (card.slotId == AmbientUiDefaults.SLOT_SETUP) {
                (card as? SetupReadinessCardView)?.bind(setupFeed)
            } else {
                val slot = slotsById[card.slotId] ?: continue
                card.bindSlotAndRuntime(slot, runtime)
            }
        }
    }

    private fun applyVisualState() {
        val nightDim = isNightDimActive()
        soundEngine.configure(prefs, nightDim)
        setBackgroundColor(panelBackgroundColor())
        carousel.applyVisualStyle(
            tier = currentTuning.tier,
            accent = prefs.accentPreset,
            nightDim = nightDim,
            enableTier2Glow = currentTuning.enableGlowAndParticles
        )
        bindAllCardsRuntime()
        topRail.bind(prefs, currentState, healthFeed)
        paginationIndicator.configure(
            style = prefs.paginationStyle,
            tier = currentTuning.tier,
            accentArgb = prefs.accentPreset.primaryArgb,
            targetFps = currentTuning.activeAnimationFps
        )
        paginationIndicator.updateProgress(
            continuousPage = carousel.currentFocusedIndex().toFloat(),
            count = carousel.childCount,
            velocityPagesPerSec = 0f,
            isMoving = carousel.isMoving(),
            accentArgb = prefs.accentPreset.primaryArgb
        )
        val driftTuning = effectiveDriftTuning()
        assistantOverlay.applyConfig(driftTuning, prefs.accentPreset, currentDrift)
        customizationDrawer.bindState(prefs, healthFeed, currentDrift, driftTuning)
    }

    private fun effectiveDriftTuning(): VisualTuningConfig =
        if (prefs.panelType == DisplayPanelType.OLED && prefs.driftAmplitudeOverridePx > 0) {
            currentTuning.copy(pixelShiftAmplitudePx = prefs.driftAmplitudeOverridePx)
        } else {
            currentTuning
        }

    private fun applyBackdropRecede(active: Boolean) {
        val railAlpha = if (active) 0f else 1f
        val carouselAlpha = if (active) 0.25f else 1f
        val dotsAlpha = if (active) 0f else 1f
        if (currentTuning.tier == PerformanceTier.TIER_0_ULTRA_LIGHT) {
            carousel.scaleX = 1f
            carousel.scaleY = 1f
            carousel.alpha = carouselAlpha
            topRail.alpha = railAlpha
            paginationIndicator.alpha = dotsAlpha
            return
        }
        val targetScale = if (active) 0.94f else 1.0f
        val dur = if (active) 180L else 220L
        carousel.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .alpha(carouselAlpha)
            .setDuration(dur)
            .start()
        topRail.animate().alpha(railAlpha).setDuration(dur).start()
        paginationIndicator.animate().alpha(dotsAlpha).setDuration(dur).start()
    }

    private fun stepPixelDrift(advanceQuadrant: Boolean) {
        if (advanceQuadrant) {
            quadrantStep = (quadrantStep + 1) % 4
        } else {
            driftStep++
        }
        val driftTuning = effectiveDriftTuning()
        currentDrift = BurnInMitigationEngine.computeDriftOffset(
            step = driftStep,
            quadrantStep = quadrantStep,
            tuning = driftTuning,
            burnInDriftEnabled = prefs.burnInDriftEnabled,
            density = density
        )
        stageColumn.translationX = currentDrift.dx.toFloat()
        stageColumn.translationY = currentDrift.dy.toFloat()
        topRail.setSafeMargins(safeInsets.left + currentDrift.railInsetExtraPx, safeInsets.right)
        assistantOverlay.applyConfig(driftTuning, prefs.accentPreset, currentDrift)
        customizationDrawer.bindState(prefs, healthFeed, currentDrift, driftTuning)
    }

    private fun scheduleNextDriftTick() {
        mainHandler.removeCallbacks(driftRunnable)
        if (!isLifecycleStarted || prefs.panelType == DisplayPanelType.LCD || !prefs.burnInDriftEnabled) {
            return
        }
        mainHandler.postDelayed(driftRunnable, currentTuning.pixelShiftIntervalSec * 1_000L)
    }

    private fun scheduleLastAnswerAutoReturn() {
        mainHandler.removeCallbacks(lastAnswerReturnRunnable)
        if (prefs.autoReturnToClock && prefs.lastAnswerTtlSec > 0) {
            mainHandler.postDelayed(lastAnswerReturnRunnable, prefs.lastAnswerTtlSec * 1_000L)
        }
    }

    private fun evaluateNightDimState() {
        if (prefs.nightDimPolicy == NightDimPolicy.AUTO) {
            applyVisualState()
        }
    }

    private fun isScheduledNightHour(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val min = Calendar.getInstance().get(Calendar.MINUTE)
        return hour >= 23 || hour < 6 || (hour == 6 && min < 30)
    }

    private fun panelBackgroundColor(): Int =
        if (prefs.panelType == DisplayPanelType.OLED) AmbientColors.CANVAS_TRUE_BLACK else AmbientColors.CANVAS_LCD_FLOOR

    private fun soundForVoiceState(state: OrbitAmbientState) {
        if (state == lastSoundedState) return
        val prev = lastSoundedState
        lastSoundedState = state
        when (state) {
            OrbitAmbientState.WAKE_DETECTED -> soundEngine.play(OrbitSoundCue.VOICE_WAKE)
            OrbitAmbientState.LISTENING -> {
                if (prev != OrbitAmbientState.WAKE_DETECTED && prev != OrbitAmbientState.LISTENING) {
                    soundEngine.play(OrbitSoundCue.VOICE_WAKE)
                }
            }
            OrbitAmbientState.THINKING -> soundEngine.play(OrbitSoundCue.VOICE_THINKING)
            OrbitAmbientState.SPEAKING, OrbitAmbientState.ANNOUNCING -> soundEngine.play(OrbitSoundCue.VOICE_SPEAKING)
            OrbitAmbientState.ERROR_TRANSIENT -> soundEngine.play(OrbitSoundCue.VOICE_ERROR)
            OrbitAmbientState.IDLE, OrbitAmbientState.OFFLINE_DEGRADED -> Unit
        }
    }

    override fun onDetachedFromWindow() {
        soundEngine.release()
        super.onDetachedFromWindow()
    }

    private fun minTier(a: PerformanceTier, b: PerformanceTier): PerformanceTier =
        if (a.ordinal <= b.ordinal) a else b

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    /**
     * Band 1: Top Ambient Rail (36 dp).
     */
    private class TopAmbientRailView(context: Context) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private val statusDot = View(context)
        private val wakePill = TextView(context)
        private val hubStatusPill = TextView(context)
        private val statusBadge = TextView(context)
        private val simulateBtn = TextView(context)
        private val customizeBtn = TextView(context)

        var onSimulateClicked: (() -> Unit)? = null
        var onCustomizeClicked: (() -> Unit)? = null
        var onWakePillClicked: (() -> Unit)? = null
        var onHubStatusClicked: (() -> Unit)? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL

            val leftGroup = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            statusDot.layoutParams = LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(8) }
            wakePill.apply {
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_SECONDARY)
                maxLines = 1
                setPadding(dp(6), dp(4), dp(8), dp(4))
                isClickable = true
                setOnClickListener { onWakePillClicked?.invoke() }
            }
            statusBadge.apply {
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                visibility = View.GONE
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                }
            }
            hubStatusPill.apply {
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                setPadding(dp(9), dp(3), dp(9), dp(3))
                isClickable = true
                contentDescription = "Open Hub and Voice settings"
                setOnClickListener { onHubStatusClicked?.invoke() }
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                }
            }
            leftGroup.addView(statusDot)
            leftGroup.addView(wakePill)
            leftGroup.addView(hubStatusPill)
            leftGroup.addView(statusBadge)

            simulateBtn.apply {
                text = "◈ Simulate"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_PRIMARY)
                contentDescription = "Simulate voice session"
                minHeight = dp(32)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(4), dp(12), dp(4))
                isClickable = true
                setOnClickListener { onSimulateClicked?.invoke() }
            }
            customizeBtn.apply {
                text = "⚙ Customize"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_PRIMARY)
                contentDescription = "Open customization drawer"
                minHeight = dp(32)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(4), dp(12), dp(4))
                isClickable = true
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                }
                setOnClickListener { onCustomizeClicked?.invoke() }
            }

            addView(leftGroup)
            addView(simulateBtn)
            addView(customizeBtn)
        }

        fun setSafeMargins(leftPx: Int, rightPx: Int) {
            setPadding(leftPx, 0, rightPx, 0)
        }

        fun bind(
            prefs: AmbientUiPreferences,
            state: OrbitAmbientState,
            health: ApplianceHealthFeed
        ) {
            val dotColor = when {
                prefs.isMicMuted || health.hasCriticalAlert -> AmbientColors.STATE_CRITICAL
                state == OrbitAmbientState.OFFLINE_DEGRADED || health.isThermallyThrottled -> AmbientColors.STATE_WARNING
                else -> prefs.accentPreset.primaryArgb
            }
            statusDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            val showWake = "wake" in prefs.visibleTopRailItems
            wakePill.visibility = if (showWake) View.VISIBLE else View.GONE
            if (prefs.isMicMuted) {
                wakePill.text = "Assistant • Muted"
                wakePill.setTextColor(AmbientColors.STATE_CRITICAL)
            } else {
                wakePill.text = "Assistant • “${prefs.activeWakePhrase}”"
                wakePill.setTextColor(AmbientColors.TEXT_SECONDARY)
            }

            val showHub = "hub" in prefs.visibleTopRailItems
            hubStatusPill.visibility = if (showHub) View.VISIBLE else View.GONE
            if (showHub) {
                val (prefix, color) = when (health.gatewayLinkState) {
                    GatewayLinkState.CONNECTED -> "●" to AmbientColors.STATE_SPEAKING
                    GatewayLinkState.CONNECTING, GatewayLinkState.RECONNECTING_BACKOFF -> "◌" to AmbientColors.STATE_WARNING
                    GatewayLinkState.AUTH_ERROR -> "⚠" to AmbientColors.STATE_CRITICAL
                    GatewayLinkState.OFFLINE_DEGRADED -> "●" to AmbientColors.STATE_WARNING
                    else -> "○" to AmbientColors.TEXT_MUTED
                }
                hubStatusPill.text = "$prefix ${health.gatewayStatusLabel}"
                hubStatusPill.setTextColor(color)
                hubStatusPill.background = pill(ColorMath.withAlphaFraction(color, 0.14f), ColorMath.withAlphaFraction(color, 0.45f))
            }

            val showAlerts = "alerts" in prefs.visibleTopRailItems
            val badgeMsg = if (showAlerts) {
                when {
                    prefs.isMicMuted -> "Mic Muted" to AmbientColors.STATE_CRITICAL
                    state == OrbitAmbientState.OFFLINE_DEGRADED -> "Offline • Local Mode" to AmbientColors.STATE_WARNING
                    health.hasCriticalAlert -> "Power Alert" to AmbientColors.STATE_CRITICAL
                    health.isThermallyThrottled -> "Thermal T${health.effectiveTier.ordinal}" to AmbientColors.STATE_WARNING
                    else -> null
                }
            } else {
                null
            }
            if (badgeMsg != null) {
                statusBadge.visibility = View.VISIBLE
                statusBadge.text = badgeMsg.first
                statusBadge.setTextColor(badgeMsg.second)
                statusBadge.background = pill(ColorMath.withAlphaFraction(badgeMsg.second, 0.14f), badgeMsg.second)
            } else {
                statusBadge.visibility = View.GONE
            }

            val showSim = prefs.showDemoTrigger && "simulate" in prefs.visibleTopRailItems
            simulateBtn.visibility = if (showSim) View.VISIBLE else View.GONE
            simulateBtn.background = pill(prefs.accentPreset.surfaceTintArgb, ColorMath.withAlphaFraction(prefs.accentPreset.primaryArgb, 0.45f))
            customizeBtn.background = pill(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE)
        }

        private fun pill(fillArgb: Int, strokeArgb: Int): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                setColor(fillArgb)
                setStroke(max(1, (density * 0.85f).toInt()), strokeArgb)
            }

        private fun dp(value: Int): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
    }
}
