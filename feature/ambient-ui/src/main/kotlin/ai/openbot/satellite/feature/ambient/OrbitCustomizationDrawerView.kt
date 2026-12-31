package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.ActionControl
import ai.openbot.satellite.core.contracts.CustomizationSectionDescriptor
import ai.openbot.satellite.core.contracts.CustomizationSectionProvider
import ai.openbot.satellite.core.contracts.DisplayPanelType
import ai.openbot.satellite.core.contracts.InfoBannerControl
import ai.openbot.satellite.core.contracts.InfoTone
import ai.openbot.satellite.core.contracts.IntStepperControl
import ai.openbot.satellite.core.contracts.MultiSelectControl
import ai.openbot.satellite.core.contracts.PerformanceTier
import ai.openbot.satellite.core.contracts.SelectOption
import ai.openbot.satellite.core.contracts.SelectPresentation
import ai.openbot.satellite.core.contracts.SettingControlDescriptor
import ai.openbot.satellite.core.contracts.SettingVisibilityRule
import ai.openbot.satellite.core.contracts.SingleSelectControl
import ai.openbot.satellite.core.contracts.TextControl
import ai.openbot.satellite.core.contracts.ToggleControl
import ai.openbot.satellite.core.contracts.VisualTuningConfig
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Right-aligned live-preview Modular Customization Drawer.
 *
 * Combines:
 * 1. An open `Deck` builder backed by [AmbientWidgetRegistry] (Widget Catalog,
 *    multi-instance add/duplicate/remove, card width `1c..4c`, per-card schema tuning).
 * 2. A generic declarative control renderer supporting all 7 [SettingControlDescriptor]
 *    types with conditional [SettingVisibilityRule] evaluation.
 * 3. Pluggable [CustomizationSectionProvider] tabs inside a horizontally scrollable
 *    tab bar so `:app` and future M3/M4/M5 modules add sections without editing UI code.
 *
 * Auto-closes after 45 s of inactivity to prevent OLED burn-in on unattended menus.
 */
class OrbitCustomizationDrawerView(
    context: Context
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoCloseRunnable = Runnable { close() }

    private val sheetPanel = LinearLayout(context)
    private val tabScroll = HorizontalScrollView(context)
    private val tabBar = LinearLayout(context)
    private val contentScroll = ScrollView(context)
    private val contentContainer = LinearLayout(context)

    private val sectionProviders = LinkedHashMap<String, CustomizationSectionProvider>()
    private var activeTabId: String = TAB_DECK
    private var expandedSlotId: String? = null
    private var isCatalogOpen: Boolean = false

    private var prefs: AmbientUiPreferences = AmbientUiPreferences()
    private var healthFeed: ApplianceHealthFeed = ApplianceHealthFeed()
    private var driftOffset: BurnInOffsetPx = BurnInOffsetPx(0, 0, 0, 0)
    private var tuning: VisualTuningConfig = VisualTuningConfig.forTier(PerformanceTier.TIER_1_BALANCED)

    var onPreferencesChanged: ((AmbientUiPreferences) -> Unit)? = null
    var onSlotAddedAndFocusRequested: ((slotId: String) -> Unit)? = null
    var onStepDriftNow: (() -> Unit)? = null
    var onOpenKioskAdmin: (() -> Unit)? = null
    var onDrawerVisibilityChanged: ((isOpen: Boolean) -> Unit)? = null
    var onSoundCue: ((OrbitSoundCue) -> Unit)? = null
    var onPreviewSoundPack: ((OrbitSoundTheme?) -> Unit)? = null

    private var sheetRightInsetPx: Int = 0

    init {
        visibility = View.GONE
        isClickable = true
        setBackgroundColor(AmbientColors.SCRIM_DRAWER)
        setOnClickListener { close(fromUser = true) }

        registerBuiltInProviders()

        sheetPanel.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = LayerDrawable(
                arrayOf(
                    GradientDrawable().apply { setColor(AmbientColors.BORDER_HAIRLINE_DRAWER) },
                    GradientDrawable().apply { setColor(AmbientColors.SURFACE_DRAWER) }
                )
            ).apply {
                setLayerInset(1, max(1, dp(1)), 0, 0, 0)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        header.addView(
            TextView(context).apply {
                text = "Customize Orbit"
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_HERO_IDLE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        header.addView(makePill("Done") { close(fromUser = true) }.apply { contentDescription = "Close customization drawer" })

        tabBar.apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        tabScroll.apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(tabBar)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }

        contentContainer.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        contentScroll.apply {
            isVerticalScrollBarEnabled = true
            addView(contentContainer)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        sheetPanel.addView(header)
        sheetPanel.addView(tabScroll)
        sheetPanel.addView(contentScroll)

        addView(sheetPanel, LayoutParams(dp(360), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
    }

    fun registerSectionProvider(provider: CustomizationSectionProvider) {
        sectionProviders[provider.sectionId] = provider
        if (visibility == View.VISIBLE) {
            render()
        }
    }

    fun unregisterSectionProvider(sectionId: String) {
        sectionProviders.remove(sectionId)
        if (activeTabId == sectionId) {
            activeTabId = TAB_DECK
        }
        if (visibility == View.VISIBLE) {
            render()
        }
    }

    fun registeredSectionIds(): Set<String> = sectionProviders.keys.toSet()

    fun applySafeInsets(insets: SafeInsetsPx) {
        sheetRightInsetPx = insets.right
        sheetPanel.setPadding(
            dp(16),
            max(dp(14), insets.top),
            max(dp(16), insets.right),
            max(dp(14), insets.bottom)
        )
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalW = MeasureSpec.getSize(widthMeasureSpec)
        val desiredSheetW = min(dp(384) + sheetRightInsetPx, (totalW * 0.48f).toInt()).coerceAtLeast(dp(260))
        val lp = sheetPanel.layoutParams as LayoutParams
        if (lp.width != desiredSheetW) {
            lp.width = desiredSheetW
            sheetPanel.layoutParams = lp
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (visibility == View.VISIBLE) {
            resetAutoCloseTimer()
        }
        return super.dispatchTouchEvent(ev)
    }

    fun open(initialTabId: String? = null) {
        if (initialTabId != null && (initialTabId == TAB_DECK || sectionProviders.containsKey(initialTabId))) {
            activeTabId = initialTabId
        }
        visibility = View.VISIBLE
        render()
        resetAutoCloseTimer()
        onDrawerVisibilityChanged?.invoke(true)
    }

    fun close() = close(fromUser = false)

    fun close(fromUser: Boolean) {
        mainHandler.removeCallbacks(autoCloseRunnable)
        if (visibility != View.GONE) {
            visibility = View.GONE
            isCatalogOpen = false
            if (fromUser) {
                onSoundCue?.invoke(OrbitSoundCue.DRAWER_CLOSE)
            }
            onDrawerVisibilityChanged?.invoke(false)
        }
    }

    fun isOpen(): Boolean = visibility == View.VISIBLE

    fun bindState(
        prefs: AmbientUiPreferences,
        healthFeed: ApplianceHealthFeed,
        driftOffset: BurnInOffsetPx,
        tuning: VisualTuningConfig
    ) {
        this.prefs = prefs
        this.healthFeed = healthFeed
        this.driftOffset = driftOffset
        this.tuning = tuning
        if (visibility == View.VISIBLE) {
            render()
        }
    }

    private fun resetAutoCloseTimer() {
        mainHandler.removeCallbacks(autoCloseRunnable)
        mainHandler.postDelayed(autoCloseRunnable, AUTO_CLOSE_MS)
    }

    private fun emitUpdate(next: AmbientUiPreferences) {
        prefs = next.normalized()
        onPreferencesChanged?.invoke(prefs)
        render()
    }

    private fun registerBuiltInProviders() {
        registerSectionProvider(
            object : CustomizationSectionProvider {
                override val sectionId: String = "appearance"

                override fun buildSection(currentValues: Map<String, String>): CustomizationSectionDescriptor =
                    CustomizationSectionDescriptor(
                        sectionId = sectionId,
                        tabLabel = "Appearance",
                        headerTitle = "OLED Style & Motion",
                        order = 10,
                        controls = listOf(
                            SingleSelectControl(
                                key = "accentPreset",
                                title = "Accent Preset",
                                options = AccentPreset.entries.map {
                                    SelectOption(it.id, it.displayName, swatchArgb = it.primaryArgb)
                                },
                                defaultOptionId = AccentPreset.DEFAULT.id,
                                presentation = SelectPresentation.SWATCHES
                            ),
                            SingleSelectControl(
                                key = "paginationStyle",
                                title = "Carousel Dots Animation",
                                subtitle = "Active only while scrolling (0 Hz at rest)",
                                options = PaginationMotionStyle.entries.map { SelectOption(it.id, it.label) },
                                defaultOptionId = PaginationMotionStyle.AUTO_BY_TIER.id,
                                presentation = SelectPresentation.CHIPS
                            ),
                            SingleSelectControl(
                                key = "panelType",
                                title = "Display Panel Mode",
                                options = listOf(
                                    SelectOption(DisplayPanelType.OLED.name, "OLED (#000000)"),
                                    SelectOption(DisplayPanelType.LCD.name, "LCD Floor")
                                ),
                                defaultOptionId = DisplayPanelType.OLED.name,
                                presentation = SelectPresentation.CHIPS
                            ),
                            SingleSelectControl(
                                key = "nightDimPolicy",
                                title = "Night Dimming",
                                options = listOf(
                                    SelectOption(NightDimPolicy.AUTO.id, "Auto"),
                                    SelectOption(NightDimPolicy.ALWAYS_DIM.id, "Always Dim"),
                                    SelectOption(NightDimPolicy.OFF.id, "Off")
                                ),
                                defaultOptionId = NightDimPolicy.AUTO.id,
                                presentation = SelectPresentation.CHIPS
                            ),
                            ToggleControl(
                                key = "warmAmberNightNumerals",
                                title = "Warm Amber Night Numerals",
                                defaultValue = false,
                                visibilityRule = SettingVisibilityRule("nightDimPolicy", notEqualsValue = NightDimPolicy.OFF.id)
                            ),
                            MultiSelectControl(
                                key = "visibleTopRailItems",
                                title = "Top Rail Elements",
                                options = listOf(
                                    SelectOption("wake", "Wake Phrase"),
                                    SelectOption("hub", "Hub Status"),
                                    SelectOption("simulate", "Simulate Pill"),
                                    SelectOption("alerts", "Alerts")
                                ),
                                defaultSelectedIds = AmbientUiPreferences.DEFAULT_TOP_RAIL_ITEMS,
                                minSelected = 1
                            )
                        )
                    )

                override fun onSettingChanged(key: String, newValue: String) {
                    emitUpdate(prefs.withControlValue(key, newValue))
                }
            }
        )

        registerSectionProvider(
            object : CustomizationSectionProvider {
                override val sectionId: String = "sound"

                override fun buildSection(currentValues: Map<String, String>): CustomizationSectionDescriptor =
                    CustomizationSectionDescriptor(
                        sectionId = sectionId,
                        tabLabel = "Sound",
                        headerTitle = "Optional Sound & Earcons",
                        order = 15,
                        controls = listOf(
                            ToggleControl(
                                key = "soundEffectsEnabled",
                                title = "Sound Effects",
                                subtitle = "Kenney CC0 studio UI pack & optional synth earcons (0 Hz idle)",
                                defaultValue = true
                            ),
                            SingleSelectControl(
                                key = "soundTheme",
                                title = "Sound Profile",
                                options = OrbitSoundTheme.entries.map {
                                    SelectOption(it.id, it.displayName, it.subtitle)
                                },
                                defaultOptionId = OrbitSoundTheme.DEFAULT.id,
                                presentation = SelectPresentation.CARDS,
                                visibilityRule = SettingVisibilityRule("soundEffectsEnabled", equalsValue = "true")
                            ),
                            InfoBannerControl(
                                key = "sound_pack_license_info",
                                title = "Pack Attribution",
                                body = "Kenney Interface Sounds 1.0 • CC0 1.0 Public Domain (kenney.nl)",
                                tone = InfoTone.NORMAL,
                                visibilityRule = SettingVisibilityRule("soundTheme", equalsValue = OrbitSoundTheme.KENNEY_INTERFACE.id)
                            ),
                            IntStepperControl(
                                key = "soundVolumePercent",
                                title = "Effect Volume",
                                subtitle = "Routes via Assistant stream (works on Silent ringer)",
                                min = 10,
                                max = 100,
                                step = 10,
                                unitSuffix = "%",
                                defaultValue = 60,
                                visibilityRule = SettingVisibilityRule("soundEffectsEnabled", equalsValue = "true")
                            ),
                            MultiSelectControl(
                                key = "soundCategories",
                                title = "Active Sound Categories",
                                options = OrbitSoundCategory.entries.map { SelectOption(it.id, it.label) },
                                defaultSelectedIds = AmbientUiPreferences.DEFAULT_SOUND_CATEGORIES,
                                minSelected = 1,
                                visibilityRule = SettingVisibilityRule("soundEffectsEnabled", equalsValue = "true")
                            ),
                            SingleSelectControl(
                                key = "nightSoundPolicy",
                                title = "Night Dim Audio",
                                subtitle = "Behavior when Night Dim is active",
                                options = NightSoundPolicy.entries.map { SelectOption(it.id, it.label) },
                                defaultOptionId = NightSoundPolicy.ATTENUATE.id,
                                presentation = SelectPresentation.CHIPS,
                                visibilityRule = SettingVisibilityRule("soundEffectsEnabled", equalsValue = "true")
                            ),
                            ActionControl(
                                key = "preview_sound_pack",
                                title = "Preview Sound Profile",
                                subtitle = "Plays wake shimmer & tactile chime",
                                buttonLabel = "▶ Preview",
                                actionId = "preview_sound_pack",
                                visibilityRule = SettingVisibilityRule("soundEffectsEnabled", equalsValue = "true")
                            )
                        )
                    )

                override fun onSettingChanged(key: String, newValue: String) {
                    emitUpdate(prefs.withControlValue(key, newValue))
                    when (key) {
                        "soundEffectsEnabled" -> if (newValue.toBooleanStrictOrNull() == true) {
                            onSoundCue?.invoke(OrbitSoundCue.TOGGLE_ON)
                        }
                        "soundTheme" -> onPreviewSoundPack?.invoke(OrbitSoundTheme.fromId(newValue))
                        else -> Unit
                    }
                }

                override fun onActionTriggered(actionId: String) {
                    if (actionId == "preview_sound_pack") {
                        onPreviewSoundPack?.invoke(null)
                    }
                }
            }
        )

        registerSectionProvider(
            object : CustomizationSectionProvider {
                override val sectionId: String = "performance"

                override fun buildSection(currentValues: Map<String, String>): CustomizationSectionDescriptor {
                    val controls = mutableListOf<SettingControlDescriptor>()
                    if (healthFeed.isThermallyThrottled) {
                        controls.add(
                            InfoBannerControl(
                                key = "thermal_banner",
                                title = "Thermal Protection Active",
                                body = "Stepped down to Tier ${healthFeed.effectiveTier.ordinal} (${String.format(Locale.US, "%.1f°C", healthFeed.batteryTempCelsius)}) — resumes automatically when cool.",
                                tone = InfoTone.WARNING
                            )
                        )
                    }
                    controls.add(
                        SingleSelectControl(
                            key = "preferredTier",
                            title = "Visual Performance Tier",
                            options = listOf(
                                SelectOption(PerformanceTier.TIER_0_ULTRA_LIGHT.name, "Tier 0 • Ultra Light", "15 fps • Minimal snap • No glow"),
                                SelectOption(PerformanceTier.TIER_1_BALANCED.name, "Tier 1 • Balanced", "30 fps • Liquid worm • Hairlines"),
                                SelectOption(PerformanceTier.TIER_2_HIGH_CRAFT.name, "Tier 2 • High Craft", "60 fps • Plasma flare • Aura & particles")
                            ),
                            defaultOptionId = PerformanceTier.TIER_1_BALANCED.name,
                            presentation = SelectPresentation.CARDS
                        )
                    )
                    controls.add(
                        ToggleControl(
                            key = "burnInDriftEnabled",
                            title = "Lissajous OLED Pixel Drift",
                            subtitle = "Shifts static glyphs cleanly every minute",
                            defaultValue = true,
                            visibilityRule = SettingVisibilityRule("panelType", equalsValue = DisplayPanelType.OLED.name)
                        )
                    )
                    controls.add(
                        IntStepperControl(
                            key = "driftAmplitudeOverridePx",
                            title = "Drift Amplitude Override",
                            subtitle = "0 uses tier default (${VisualTuningConfig.forTier(prefs.preferredTier, prefs.panelType).pixelShiftAmplitudePx} px)",
                            min = 0,
                            max = 12,
                            step = 2,
                            unitSuffix = " px",
                            zeroLabel = "Auto",
                            defaultValue = 0,
                            visibilityRule = SettingVisibilityRule("burnInDriftEnabled", equalsValue = "true")
                        )
                    )
                    val effAmp = if (prefs.panelType == DisplayPanelType.OLED && prefs.burnInDriftEnabled && prefs.driftAmplitudeOverridePx > 0) {
                        prefs.driftAmplitudeOverridePx
                    } else {
                        tuning.pixelShiftAmplitudePx
                    }
                    controls.add(
                        InfoBannerControl(
                            key = "drift_diag",
                            title = "Burn-In & Refresh Telemetry",
                            body = "0 Hz idle • $effAmp px drift / ${tuning.pixelShiftIntervalSec}s • ${tuning.quadrantShiftIntervalMin}m quadrant\nOffset: (${driftOffset.dx}, ${driftOffset.dy}) px • Q${driftOffset.quadrantIndex}",
                            tone = InfoTone.NORMAL
                        )
                    )
                    controls.add(
                        ActionControl(
                            key = "step_drift_now",
                            title = "Test Pixel Drift Step",
                            buttonLabel = "Step Now",
                            actionId = "step_drift_now"
                        )
                    )
                    return CustomizationSectionDescriptor(
                        sectionId = sectionId,
                        tabLabel = "Performance",
                        headerTitle = "Tier & OLED Safety",
                        order = 20,
                        controls = controls
                    )
                }

                override fun onSettingChanged(key: String, newValue: String) {
                    emitUpdate(prefs.withControlValue(key, newValue))
                }

                override fun onActionTriggered(actionId: String) {
                    if (actionId == "step_drift_now") {
                        onStepDriftNow?.invoke()
                        onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
                    }
                }
            }
        )
    }

    private fun render() {
        val valueMap = prefs.toControlValueMap()
        val orderedSections = sectionProviders.values
            .map { provider -> provider to provider.buildSection(valueMap) }
            .sortedBy { it.second.order }

        if (activeTabId != TAB_DECK && orderedSections.none { it.second.sectionId == activeTabId }) {
            activeTabId = TAB_DECK
        }

        tabBar.removeAllViews()
        tabBar.addView(
            makeTabChip("Deck", activeTabId == TAB_DECK) {
                if (activeTabId != TAB_DECK) onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
                activeTabId = TAB_DECK
                render()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        )
        orderedSections.forEachIndexed { idx, (_, desc) ->
            tabBar.addView(
                makeTabChip(desc.tabLabel, activeTabId == desc.sectionId) {
                    if (activeTabId != desc.sectionId) onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
                    activeTabId = desc.sectionId
                    render()
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < orderedSections.lastIndex) marginEnd = dp(6)
                }
            )
        }

        contentContainer.removeAllViews()
        if (activeTabId == TAB_DECK) {
            renderDeckTab()
        } else {
            val match = orderedSections.firstOrNull { it.second.sectionId == activeTabId }
            if (match != null) {
                val (provider, desc) = match
                contentContainer.addView(makeSectionLabel(desc.headerTitle.uppercase(Locale.US)))
                renderDeclarativeControls(
                    container = contentContainer,
                    controls = desc.controls,
                    currentValues = valueMap,
                    onValueChanged = { k, v ->
                        provider.onSettingChanged(k, v)
                        if (k != "soundEffectsEnabled" && k != "soundTheme") {
                            val isToggle = desc.controls.any { it is ToggleControl && it.key == k }
                            if (!isToggle) onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
                        }
                    },
                    onAction = { id -> provider.onActionTriggered(id) }
                )
            }
        }
    }

    private fun renderDeckTab() {
        val normalized = prefs.normalized()
        val items = normalized.deckItems
        val enabledCount = items.count { it.enabled }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        topRow.addView(
            TextView(context).apply {
                text = "$enabledCount active • ${items.size} total"
                textSize = 11.5f
                setTextColor(AmbientColors.TEXT_SECONDARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        topRow.addView(
            makeToggleChip(if (isCatalogOpen) "Hide Catalog" else "+ Add Widget", isCatalogOpen) {
                isCatalogOpen = !isCatalogOpen
                render()
            }
        )
        contentContainer.addView(topRow)

        if (isCatalogOpen) {
            renderWidgetCatalog(items)
        }

        items.forEachIndexed { index, item ->
            val bp = AmbientWidgetRegistry.resolveBlueprint(item.slot)
            val isExpanded = expandedSlotId == item.slot.slotId

            val cardBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(7), dp(6), dp(7))
                background = roundedBox(
                    AmbientColors.SURFACE_CHIP,
                    if (isExpanded) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                    12f
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(7)
                }
            }

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val toggle = TextView(context).apply {
                text = if (item.enabled) "ON" else "OFF"
                textSize = 10f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (item.enabled) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_MUTED)
                minWidth = dp(38)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = roundedBox(
                    if (item.enabled) prefs.accentPreset.surfaceTintArgb else 0xFF0A0D13.toInt(),
                    if (item.enabled) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                    8f
                )
                setOnClickListener {
                    val nextEnabled = !item.enabled
                    emitUpdate(prefs.setSlotEnabled(item.slot.slotId, nextEnabled))
                    onSoundCue?.invoke(if (nextEnabled) OrbitSoundCue.TOGGLE_ON else OrbitSoundCue.TOGGLE_OFF)
                }
            }

            val labelCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, dp(4), 0)
                isClickable = true
                setOnClickListener {
                    expandedSlotId = if (isExpanded) null else item.slot.slotId
                    render()
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            labelCol.addView(TextView(context).apply {
                text = AmbientWidgetRegistry.displayTitle(item.slot)
                textSize = 12.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (item.enabled) AmbientColors.TEXT_PRIMARY else AmbientColors.TEXT_MUTED)
            })
            labelCol.addView(TextView(context).apply {
                text = bp.summarizeConfig(item.slot, prefs)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(AmbientColors.TEXT_MUTED)
            })

            val tuneBtn = TextView(context).apply {
                text = if (isExpanded) "Hide ▴" else "Tune ▾"
                textSize = 10.5f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (isExpanded) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_SECONDARY)
                setPadding(dp(7), dp(5), dp(7), dp(5))
                background = roundedBox(
                    if (isExpanded) prefs.accentPreset.surfaceTintArgb else 0xFF0A0D13.toInt(),
                    if (isExpanded) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                    8f
                )
                setOnClickListener {
                    expandedSlotId = if (isExpanded) null else item.slot.slotId
                    render()
                }
            }

            val upBtn = makeIconBtn("↑", index > 0) {
                emitUpdate(prefs.moveSlot(item.slot.slotId, -1))
                onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
            }
            val downBtn = makeIconBtn("↓", index < items.lastIndex) {
                emitUpdate(prefs.moveSlot(item.slot.slotId, 1))
                onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
            }

            row.addView(toggle)
            row.addView(labelCol)
            row.addView(tuneBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
            row.addView(upBtn, LinearLayout.LayoutParams(dp(28), dp(30)).apply { marginEnd = dp(3) })
            row.addView(downBtn, LinearLayout.LayoutParams(dp(28), dp(30)))
            cardBox.addView(row)

            if (isExpanded) {
                cardBox.addView(buildSlotInspectorPanel(item, bp, items))
            }

            contentContainer.addView(cardBox)
        }

        contentContainer.addView(
            makePill("Reset Default Deck") {
                expandedSlotId = null
                isCatalogOpen = false
                emitUpdate(prefs.copy(deckItems = AmbientUiDefaults.defaultDeckItems(), explicitDeckCustomized = false))
            }.apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            }
        )
    }

    private fun renderWidgetCatalog(existingItems: List<DeckItemState>) {
        val catalogBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBox(0xFF0A0F18.toInt(), ColorMath.withAlphaFraction(prefs.accentPreset.primaryArgb, 0.45f), 12f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        catalogBox.addView(makeSectionLabel("WIDGET CATALOG"))

        AmbientWidgetRegistry.allBlueprints().forEach { bp ->
            val existingMatch = existingItems.firstOrNull { AmbientWidgetRegistry.resolveBlueprintId(it.slot) == bp.blueprintId }
            val canAddMore = bp.allowMultipleInstances || existingMatch == null
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val metaCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val badgeSuffix = when {
                bp.availabilityBadge != null -> " • ${bp.availabilityBadge}"
                bp.allowMultipleInstances -> " • Multi"
                else -> ""
            }
            metaCol.addView(TextView(context).apply {
                text = "${bp.displayName}$badgeSuffix"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(AmbientColors.TEXT_PRIMARY)
            })
            metaCol.addView(TextView(context).apply {
                text = bp.description
                textSize = 10.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(AmbientColors.TEXT_MUTED)
            })

            val actionLabel = when {
                canAddMore -> "+ Add"
                existingMatch?.enabled == false -> "Enable"
                else -> "Added"
            }
            val actionBtn = makeToggleChip(actionLabel, canAddMore || existingMatch?.enabled == false) {
                val (updated, targetId) = prefs.addSlotInstance(bp)
                isCatalogOpen = false
                expandedSlotId = targetId
                emitUpdate(updated)
                onSoundCue?.invoke(OrbitSoundCue.TOGGLE_ON)
                onSlotAddedAndFocusRequested?.invoke(targetId)
            }
            actionBtn.isEnabled = canAddMore || existingMatch?.enabled == false

            row.addView(metaCol)
            row.addView(actionBtn)
            catalogBox.addView(row)
        }
        contentContainer.addView(catalogBox)
    }

    private fun buildSlotInspectorPanel(
        item: DeckItemState,
        bp: AmbientWidgetBlueprint,
        allItems: List<DeckItemState>
    ): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(2))
        }
        panel.addView(View(context).apply {
            setBackgroundColor(AmbientColors.DIVIDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { bottomMargin = dp(8) }
        })

        // Card Width Span (`1c..4c`).
        panel.addView(makeSectionLabel("CARD WIDTH"))
        val spanRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val spans = bp.supportedSpans.toList()
        spans.forEachIndexed { idx, span ->
            spanRow.addView(
                makeToggleChip("${span}c", item.slot.columnSpan == span) {
                    emitUpdate(prefs.updateSlotColumnSpan(item.slot.slotId, span))
                    onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < spans.lastIndex) marginEnd = dp(5)
                }
            )
        }
        panel.addView(spanRow)

        val currentCfg = SlotConfigMap.fromJson(item.slot.configJson).asMap().toMutableMap()
        if (bp.blueprintId == AmbientWidgetBlueprint.BLUEPRINT_CLOCK && item.slot.slotId == AmbientUiDefaults.SLOT_CLOCK) {
            currentCfg.putIfAbsent("use24h", prefs.use24HourClock.toString())
            currentCfg.putIfAbsent("clockStyle", prefs.clockStyle.id)
        }
        if (bp.blueprintId == AmbientWidgetBlueprint.BLUEPRINT_LAST_ANSWER && item.slot.slotId == AmbientUiDefaults.SLOT_LAST_ANSWER) {
            currentCfg.putIfAbsent("ttlSec", prefs.lastAnswerTtlSec.toString())
        }

        renderDeclarativeControls(
            container = panel,
            controls = bp.settingsSchema,
            currentValues = currentCfg,
            onValueChanged = { key, value ->
                emitUpdate(prefs.updateSlotConfig(item.slot.slotId, key, value))
                val isToggle = bp.settingsSchema.any { it is ToggleControl && it.key == key }
                if (!isToggle) onSoundCue?.invoke(OrbitSoundCue.TAP_SOFT)
            },
            onAction = { actionId ->
                if (actionId == "open_customize") {
                    activeTabId = "appearance"
                    render()
                }
            }
        )

        val canRemove = allItems.size > 1 && (!item.enabled || allItems.count { it.enabled } > 1)
        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        if (bp.allowMultipleInstances) {
            footerRow.addView(
                makePill("+ Duplicate") {
                    val (updated, createdId) = prefs.duplicateSlotInstance(item.slot.slotId)
                    if (createdId != null) {
                        expandedSlotId = createdId
                        emitUpdate(updated)
                        onSlotAddedAndFocusRequested?.invoke(createdId)
                    }
                }.apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) }
            )
        }
        footerRow.addView(
            makePill("Reset") { emitUpdate(prefs.resetSlotConfig(item.slot.slotId)) }.apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply {
                if (canRemove) marginEnd = dp(5)
            }
        )
        if (canRemove) {
            footerRow.addView(
                makePill("Remove", borderArgb = ColorMath.withAlphaFraction(AmbientColors.STATE_CRITICAL, 0.65f), textColor = AmbientColors.STATE_CRITICAL) {
                    expandedSlotId = null
                    emitUpdate(prefs.removeSlotInstance(item.slot.slotId))
                }.apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f)
            )
        }
        panel.addView(footerRow)
        return panel
    }

    private fun renderDeclarativeControls(
        container: LinearLayout,
        controls: List<SettingControlDescriptor>,
        currentValues: Map<String, String>,
        onValueChanged: (key: String, value: String) -> Unit,
        onAction: (actionId: String) -> Unit
    ) {
        val resolvedValues = LinkedHashMap(currentValues)
        controls.forEach { ctrl ->
            if (!resolvedValues.containsKey(ctrl.key)) {
                when (ctrl) {
                    is ToggleControl -> resolvedValues[ctrl.key] = ctrl.defaultValue.toString()
                    is SingleSelectControl -> resolvedValues[ctrl.key] = ctrl.defaultOptionId
                    is IntStepperControl -> resolvedValues[ctrl.key] = ctrl.defaultValue.toString()
                    is TextControl -> if (!ctrl.isSecret) resolvedValues[ctrl.key] = ctrl.defaultValue
                    else -> Unit
                }
            }
        }
        controls.forEach { control ->
            val rule = control.visibilityRule
            if (rule != null && !rule.isSatisfied(resolvedValues)) {
                return@forEach
            }
            when (control) {
                is ToggleControl -> renderToggleControl(container, control, resolvedValues, onValueChanged)
                is SingleSelectControl -> renderSingleSelectControl(container, control, resolvedValues, onValueChanged)
                is MultiSelectControl -> renderMultiSelectControl(container, control, resolvedValues, onValueChanged)
                is IntStepperControl -> renderIntStepperControl(container, control, resolvedValues, onValueChanged)
                is TextControl -> renderTextControl(container, control, resolvedValues, onValueChanged)
                is InfoBannerControl -> renderInfoBannerControl(container, control)
                is ActionControl -> renderActionControl(container, control, onAction)
            }
        }
    }

    private fun renderToggleControl(
        container: LinearLayout,
        control: ToggleControl,
        currentValues: Map<String, String>,
        onValueChanged: (String, String) -> Unit
    ) {
        val checked = currentValues[control.key]?.toBooleanStrictOrNull() ?: control.defaultValue
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBox(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, 10f)
            isClickable = true
            setOnClickListener {
                onValueChanged(control.key, (!checked).toString())
                if (control.key != "soundEffectsEnabled") {
                    onSoundCue?.invoke(if (!checked) OrbitSoundCue.TOGGLE_ON else OrbitSoundCue.TOGGLE_OFF)
                }
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        textCol.addView(TextView(context).apply {
            text = control.title
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_PRIMARY)
        })
        if (!control.subtitle.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = control.subtitle
                textSize = 10.5f
                setTextColor(AmbientColors.TEXT_MUTED)
            })
        }
        val stateBadge = TextView(context).apply {
            text = if (checked) "ON" else "OFF"
            textSize = 10.5f
            gravity = Gravity.CENTER
            minWidth = dp(40)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (checked) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_MUTED)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = roundedBox(
                if (checked) prefs.accentPreset.surfaceTintArgb else 0xFF0A0D13.toInt(),
                if (checked) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                8f
            )
        }
        row.addView(textCol)
        row.addView(stateBadge)
        container.addView(row)
    }

    private fun renderSingleSelectControl(
        container: LinearLayout,
        control: SingleSelectControl,
        currentValues: Map<String, String>,
        onValueChanged: (String, String) -> Unit
    ) {
        val selectedId = currentValues[control.key] ?: control.defaultOptionId
        container.addView(makeSectionLabel(control.title.uppercase(Locale.US)))
        if (!control.subtitle.isNullOrBlank()) {
            container.addView(TextView(context).apply {
                text = control.subtitle
                textSize = 10.5f
                setTextColor(AmbientColors.TEXT_MUTED)
                setPadding(0, 0, 0, dp(4))
            })
        }

        when (control.presentation) {
            SelectPresentation.SWATCHES -> {
                val swatchRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(4)
                    }
                }
                control.options.forEachIndexed { idx, opt ->
                    val selected = opt.id == selectedId
                    val circle = View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(opt.swatchArgb ?: prefs.accentPreset.primaryArgb)
                            if (selected) setStroke(dp(2), AmbientColors.TEXT_ACTIVE_PEAK)
                        }
                        contentDescription = opt.label
                        setOnClickListener { onValueChanged(control.key, opt.id) }
                    }
                    swatchRow.addView(circle, LinearLayout.LayoutParams(dp(34), dp(34)).apply { if (idx > 0) marginStart = dp(10) })
                }
                container.addView(swatchRow)
                val activeLabel = control.options.firstOrNull { it.id == selectedId }?.label.orEmpty()
                container.addView(TextView(context).apply {
                    text = activeLabel
                    textSize = 11.5f
                    setTextColor(AmbientColors.TEXT_SECONDARY)
                    setPadding(0, 0, 0, dp(6))
                })
            }

            SelectPresentation.CARDS -> {
                control.options.forEach { opt ->
                    val selected = opt.id == selectedId
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), dp(8), dp(11), dp(8))
                        background = roundedBox(
                            if (selected) prefs.accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
                            if (selected) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                            10f
                        )
                        isClickable = true
                        setOnClickListener { onValueChanged(control.key, opt.id) }
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(5)
                        }
                    }
                    card.addView(TextView(context).apply {
                        text = opt.label
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(if (selected) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_PRIMARY)
                    })
                    if (!opt.subtitle.isNullOrBlank()) {
                        card.addView(TextView(context).apply {
                            text = opt.subtitle
                            textSize = 10.5f
                            setTextColor(AmbientColors.TEXT_SECONDARY)
                        })
                    }
                    container.addView(card)
                }
            }

            SelectPresentation.CHIPS -> {
                val perRow = if (control.options.size <= 3) control.options.size else 2
                var idx = 0
                while (idx < control.options.size) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(5)
                        }
                    }
                    for (c in 0 until perRow) {
                        if (idx + c >= control.options.size) break
                        val opt = control.options[idx + c]
                        row.addView(
                            makeToggleChip(opt.label, opt.id == selectedId) { onValueChanged(control.key, opt.id) },
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (c < perRow - 1 && idx + c + 1 < control.options.size) marginEnd = dp(5)
                            }
                        )
                    }
                    container.addView(row)
                    idx += perRow
                }
            }
        }
    }

    private fun renderMultiSelectControl(
        container: LinearLayout,
        control: MultiSelectControl,
        currentValues: Map<String, String>,
        onValueChanged: (String, String) -> Unit
    ) {
        val raw = currentValues[control.key]
        val selected = if (raw != null) {
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        } else {
            control.defaultSelectedIds.toMutableSet()
        }
        container.addView(makeSectionLabel(control.title.uppercase(Locale.US)))
        val perRow = 2
        var idx = 0
        while (idx < control.options.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(5)
                }
            }
            for (c in 0 until perRow) {
                if (idx + c >= control.options.size) break
                val opt = control.options[idx + c]
                val isOn = opt.id in selected
                row.addView(
                    makeToggleChip(if (isOn) "✓ ${opt.label}" else opt.label, isOn) {
                        val next = selected.toMutableSet()
                        if (isOn) {
                            if (next.size > control.minSelected) next.remove(opt.id)
                        } else {
                            next.add(opt.id)
                        }
                        onValueChanged(control.key, next.joinToString(","))
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (c < perRow - 1 && idx + c + 1 < control.options.size) marginEnd = dp(5)
                    }
                )
            }
            container.addView(row)
            idx += perRow
        }
    }

    private fun renderIntStepperControl(
        container: LinearLayout,
        control: IntStepperControl,
        currentValues: Map<String, String>,
        onValueChanged: (String, String) -> Unit
    ) {
        val current = (currentValues[control.key]?.toIntOrNull() ?: control.defaultValue).coerceIn(control.min, control.max)
        val displayValue = if (current == 0 && control.zeroLabel != null) control.zeroLabel else "$current${control.unitSuffix}"

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            background = roundedBox(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, 10f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        }
        textCol.addView(TextView(context).apply {
            text = control.title
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_PRIMARY)
        })
        if (!control.subtitle.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = control.subtitle
                textSize = 10f
                setTextColor(AmbientColors.TEXT_MUTED)
            })
        }

        val minusBtn = makeIconBtn("−", current > control.min) {
            onValueChanged(control.key, (current - control.step).coerceIn(control.min, control.max).toString())
        }
        val valView = TextView(context).apply {
            text = displayValue
            textSize = 12f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minWidth = dp(52)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AmbientColors.TEXT_ACTIVE_PEAK)
        }
        val plusBtn = makeIconBtn("+", current < control.max) {
            onValueChanged(control.key, (current + control.step).coerceIn(control.min, control.max).toString())
        }

        row.addView(textCol)
        row.addView(minusBtn, LinearLayout.LayoutParams(dp(30), dp(30)))
        row.addView(valView)
        row.addView(plusBtn, LinearLayout.LayoutParams(dp(30), dp(30)))
        container.addView(row)
    }

    private fun renderTextControl(
        container: LinearLayout,
        control: TextControl,
        currentValues: Map<String, String>,
        onValueChanged: (String, String) -> Unit
    ) {
        val current = if (control.isSecret) control.defaultValue else (currentValues[control.key] ?: control.defaultValue)
        container.addView(makeSectionLabel(control.title.uppercase(Locale.US)))

        val valueRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(6), dp(7))
            background = roundedBox(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, 10f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(5)
            }
        }
        val displayText = if (control.isSecret) {
            current.ifBlank { "(Not set in Keystore)" }
        } else {
            current.ifBlank { control.placeholder.ifBlank { "(Default)" } }
        }
        valueRow.addView(TextView(context).apply {
            text = displayText
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(if (current.isBlank()) AmbientColors.TEXT_MUTED else AmbientColors.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        valueRow.addView(
            makePill(if (control.isSecret) "🔐 Set…" else "✎ Custom…") { showTextEditDialog(control, current, onValueChanged) }
        )
        container.addView(valueRow)

        if (control.quickPresets.isNotEmpty()) {
            val presetScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
            }
            val presetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            control.quickPresets.forEachIndexed { idx, preset ->
                presetRow.addView(
                    makeToggleChip(preset, current == preset) { onValueChanged(control.key, preset) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) marginStart = dp(5)
                    }
                )
            }
            presetScroll.addView(presetRow)
            container.addView(presetScroll)
        }
    }

    private fun renderInfoBannerControl(container: LinearLayout, control: InfoBannerControl) {
        val (bg, stroke, textCol) = when (control.tone) {
            InfoTone.ACCENT -> Triple(prefs.accentPreset.surfaceTintArgb, prefs.accentPreset.primaryArgb, AmbientColors.TEXT_PRIMARY)
            InfoTone.WARNING -> Triple(0x22FBBF24, AmbientColors.STATE_WARNING, AmbientColors.STATE_WARNING)
            InfoTone.CRITICAL -> Triple(0x26F87171, AmbientColors.STATE_CRITICAL, AmbientColors.STATE_CRITICAL)
            InfoTone.NORMAL -> Triple(AmbientColors.SURFACE_CHIP, AmbientColors.BORDER_HAIRLINE_BASE, AmbientColors.TEXT_SECONDARY)
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBox(bg, stroke, 10f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        box.addView(TextView(context).apply {
            text = control.title
            textSize = 11f
            letterSpacing = 0.04f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textCol)
        })
        box.addView(TextView(context).apply {
            text = control.body
            fontFeatureSettings = "tnum"
            textSize = 11.5f
            setTextColor(if (control.tone == InfoTone.NORMAL) AmbientColors.TEXT_SECONDARY else textCol)
            setPadding(0, dp(2), 0, 0)
        })
        container.addView(box)
    }

    private fun renderActionControl(
        container: LinearLayout,
        control: ActionControl,
        onAction: (String) -> Unit
    ) {
        val borderColor = if (control.isDestructive) ColorMath.withAlphaFraction(AmbientColors.STATE_CRITICAL, 0.7f) else AmbientColors.BORDER_HAIRLINE_BASE
        val textColor = if (control.isDestructive) AmbientColors.STATE_CRITICAL else AmbientColors.TEXT_PRIMARY
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(6), dp(7))
            background = roundedBox(AmbientColors.SURFACE_CHIP, borderColor, 10f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        col.addView(TextView(context).apply {
            text = control.title
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textColor)
        })
        if (!control.subtitle.isNullOrBlank()) {
            col.addView(TextView(context).apply {
                text = control.subtitle
                textSize = 10.5f
                setTextColor(AmbientColors.TEXT_MUTED)
            })
        }
        row.addView(col)
        row.addView(makePill(control.buttonLabel, borderArgb = borderColor, textColor = textColor) { onAction(control.actionId) })
        container.addView(row)
    }

    private fun showTextEditDialog(
        control: TextControl,
        currentValue: String,
        onValueChanged: (String, String) -> Unit
    ) {
        val input = EditText(context).apply {
            if (control.isSecret) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("")
                hint = control.placeholder.ifBlank { "Enter secret (stored in Keystore)" }
            } else {
                setText(currentValue)
                hint = control.placeholder
            }
            filters = arrayOf(InputFilter.LengthFilter(control.maxLength))
            setSelection(text.length)
        }
        val builder = AlertDialog.Builder(context)
            .setTitle(control.title)
            .setView(input)
            .setPositiveButton(if (control.isSecret) "Save to Keystore" else "Apply") { _, _ ->
                val entered = input.text.toString().trim()
                if (!control.isSecret || entered.isNotEmpty()) {
                    onValueChanged(control.key, entered)
                }
            }
            .setNegativeButton("Cancel", null)
        if (control.isSecret && currentValue.isNotBlank()) {
            builder.setNeutralButton("Clear") { _, _ ->
                onValueChanged(control.key, "")
            }
        }
        builder.show()
    }

    private fun makeTabChip(label: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (selected) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_SECONDARY)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBox(
                if (selected) prefs.accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
                if (selected) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
                10f
            )
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun makeSectionLabel(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 10.5f
        letterSpacing = 0.08f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(AmbientColors.TEXT_MUTED)
        setPadding(0, dp(6), 0, dp(5))
    }

    private fun makeToggleChip(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 11.5f
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (selected) AmbientColors.TEXT_ACTIVE_PEAK else AmbientColors.TEXT_SECONDARY)
        minHeight = dp(34)
        setPadding(dp(9), dp(6), dp(9), dp(6))
        background = roundedBox(
            if (selected) prefs.accentPreset.surfaceTintArgb else AmbientColors.SURFACE_CHIP,
            if (selected) prefs.accentPreset.primaryArgb else AmbientColors.BORDER_HAIRLINE_BASE,
            9f
        )
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun makePill(
        label: String,
        borderArgb: Int = AmbientColors.BORDER_HAIRLINE_BASE,
        textColor: Int = AmbientColors.TEXT_PRIMARY,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 11.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(textColor)
        setPadding(dp(11), dp(6), dp(11), dp(6))
        background = roundedBox(AmbientColors.SURFACE_CHIP, borderArgb, 999f)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun makeIconBtn(symbol: String, enabled: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = symbol
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(if (enabled) AmbientColors.TEXT_PRIMARY else AmbientColors.TEXT_MUTED)
        background = roundedBox(0xFF0A0D13.toInt(), AmbientColors.BORDER_HAIRLINE_BASE, 7f)
        isEnabled = enabled
        isClickable = enabled
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fillArgb: Int, strokeArgb: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillArgb)
            setStroke(max(1, (density * 0.85f).toInt()), strokeArgb)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(autoCloseRunnable)
        super.onDetachedFromWindow()
    }

    companion object {
        const val TAB_DECK = "deck"
        private const val AUTO_CLOSE_MS = 45_000L
    }
}
