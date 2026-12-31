package ai.openbot.satellite.core.contracts

/**
 * Presentation hint for [SingleSelectControl] inside modular customization UIs.
 */
enum class SelectPresentation {
    CHIPS,
    CARDS,
    SWATCHES
}

/**
 * Semantic tone hint for read-only [InfoBannerControl] items.
 */
enum class InfoTone {
    NORMAL,
    ACCENT,
    WARNING,
    CRITICAL
}

data class SelectOption(
    val id: String,
    val label: String,
    val subtitle: String? = null,
    val swatchArgb: Int? = null
) {
    init {
        require(id.isNotBlank()) { "SelectOption id cannot be blank." }
        require(label.isNotBlank()) { "SelectOption label cannot be blank." }
    }
}

/**
 * Declarative conditional visibility rule evaluated against active key/value settings.
 */
data class SettingVisibilityRule(
    val dependsOnKey: String,
    val equalsValue: String? = null,
    val notEqualsValue: String? = null
) {
    init {
        require(dependsOnKey.isNotBlank()) { "dependsOnKey cannot be blank." }
    }

    fun isSatisfied(values: Map<String, String>): Boolean {
        val current = values[dependsOnKey]
        if (equalsValue != null && current != equalsValue) return false
        if (notEqualsValue != null && current == notEqualsValue) return false
        return true
    }
}

/**
 * Pure-Kotlin declarative setting control descriptors so feature modules
 * (voice, OpenBot gateway, Home Assistant, ambient UI) plug customizable
 * settings into the host drawer without modifying renderer code.
 */
sealed interface SettingControlDescriptor {
    val key: String
    val title: String
    val subtitle: String?
    val visibilityRule: SettingVisibilityRule?
}

data class ToggleControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val defaultValue: Boolean,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor

data class SingleSelectControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val options: List<SelectOption>,
    val defaultOptionId: String,
    val presentation: SelectPresentation = SelectPresentation.CHIPS,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor {
    init {
        require(options.isNotEmpty()) { "SingleSelectControl options cannot be empty." }
    }
}

data class MultiSelectControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val options: List<SelectOption>,
    val defaultSelectedIds: Set<String>,
    val minSelected: Int = 1,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor {
    init {
        require(options.isNotEmpty()) { "MultiSelectControl options cannot be empty." }
        require(minSelected >= 0) { "MultiSelectControl minSelected cannot be negative." }
    }
}

data class IntStepperControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val min: Int,
    val max: Int,
    val step: Int = 1,
    val unitSuffix: String = "",
    val zeroLabel: String? = null,
    val defaultValue: Int,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor {
    init {
        require(min <= max) { "IntStepperControl min must be <= max." }
        require(step > 0) { "IntStepperControl step must be positive." }
    }
}

data class TextControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val defaultValue: String,
    val placeholder: String = "",
    val maxLength: Int = 40,
    val quickPresets: List<String> = emptyList(),
    override val visibilityRule: SettingVisibilityRule? = null,
    val isSecret: Boolean = false
) : SettingControlDescriptor {
    init {
        require(maxLength > 0) { "TextControl maxLength must be positive." }
    }
}

data class InfoBannerControl(
    override val key: String,
    override val title: String,
    val body: String,
    override val subtitle: String? = null,
    val tone: InfoTone = InfoTone.NORMAL,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor

data class ActionControl(
    override val key: String,
    override val title: String,
    override val subtitle: String? = null,
    val buttonLabel: String,
    val actionId: String,
    val isDestructive: Boolean = false,
    override val visibilityRule: SettingVisibilityRule? = null
) : SettingControlDescriptor

data class CustomizationSectionDescriptor(
    val sectionId: String,
    val tabLabel: String,
    val headerTitle: String,
    val order: Int = 100,
    val controls: List<SettingControlDescriptor>
) {
    init {
        require(sectionId.isNotBlank()) { "sectionId cannot be blank." }
        require(tabLabel.isNotBlank()) { "tabLabel cannot be blank." }
    }
}

/**
 * Extension point implemented by `:app` or future feature modules to surface
 * modular configuration sections inside the ambient Customization Drawer.
 */
interface CustomizationSectionProvider {
    val sectionId: String
    fun buildSection(currentValues: Map<String, String>): CustomizationSectionDescriptor
    fun onSettingChanged(key: String, newValue: String) {}
    fun onActionTriggered(actionId: String) {}
}
