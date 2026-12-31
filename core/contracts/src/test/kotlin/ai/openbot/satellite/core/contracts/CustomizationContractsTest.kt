package ai.openbot.satellite.core.contracts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomizationContractsTest {

    @Test
    fun visibilityRuleEvaluatesEqualsAndNotEquals() {
        val eqRule = SettingVisibilityRule(dependsOnKey = "panelType", equalsValue = "OLED")
        assertTrue(eqRule.isSatisfied(mapOf("panelType" to "OLED")))
        assertFalse(eqRule.isSatisfied(mapOf("panelType" to "LCD")))
        assertFalse(eqRule.isSatisfied(emptyMap()))

        val neqRule = SettingVisibilityRule(dependsOnKey = "nightDimPolicy", notEqualsValue = "off")
        assertTrue(neqRule.isSatisfied(mapOf("nightDimPolicy" to "auto")))
        assertTrue(neqRule.isSatisfied(mapOf("nightDimPolicy" to "always_dim")))
        assertFalse(neqRule.isSatisfied(mapOf("nightDimPolicy" to "off")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun intStepperRejectsInvertedRange() {
        IntStepperControl(
            key = "bad",
            title = "Bad Range",
            min = 10,
            max = 5,
            step = 1,
            defaultValue = 5
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun intStepperRejectsZeroStep() {
        IntStepperControl(
            key = "bad_step",
            title = "Bad Step",
            min = 0,
            max = 10,
            step = 0,
            defaultValue = 0
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun multiSelectRejectsEmptyOptions() {
        MultiSelectControl(
            key = "empty_multi",
            title = "Empty",
            options = emptyList(),
            defaultSelectedIds = emptySet()
        )
    }

    @Test
    fun sectionDescriptorAcceptsAllControlTypes() {
        val section = CustomizationSectionDescriptor(
            sectionId = "demo_ext",
            tabLabel = "Extensions",
            headerTitle = "Module Controls",
            order = 40,
            controls = listOf(
                ToggleControl(key = "enabled", title = "Enabled", defaultValue = true),
                SingleSelectControl(
                    key = "mode",
                    title = "Mode",
                    options = listOf(SelectOption("a", "Alpha"), SelectOption("b", "Beta")),
                    defaultOptionId = "a",
                    presentation = SelectPresentation.CARDS
                ),
                MultiSelectControl(
                    key = "tiles",
                    title = "Tiles",
                    options = listOf(SelectOption("x", "X"), SelectOption("y", "Y")),
                    defaultSelectedIds = setOf("x"),
                    minSelected = 1
                ),
                IntStepperControl(
                    key = "ttl",
                    title = "TTL",
                    min = 0,
                    max = 300,
                    step = 30,
                    unitSuffix = "s",
                    zeroLabel = "Off",
                    defaultValue = 90
                ),
                TextControl(
                    key = "label",
                    title = "Label",
                    defaultValue = "Hub",
                    quickPresets = listOf("Hub", "Desk")
                ),
                InfoBannerControl(
                    key = "status",
                    title = "Status",
                    body = "Ready",
                    tone = InfoTone.ACCENT
                ),
                ActionControl(
                    key = "reset",
                    title = "Reset",
                    buttonLabel = "Reset",
                    actionId = "reset_all",
                    isDestructive = true
                )
            )
        )

        assertEquals("demo_ext", section.sectionId)
        assertEquals(7, section.controls.size)
        assertEquals(40, section.order)
    }
}
