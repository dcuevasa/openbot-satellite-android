package ai.openbot.satellite.onboarding

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingProgressTest {
    private class MemoryPrefs : SharedPreferences, SharedPreferences.Editor {
        private val values = HashMap<String, Any?>()

        override fun getAll() = values
        override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
        override fun contains(key: String) = key in values
        override fun edit() = this
        override fun putString(key: String, value: String?) = apply { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
        override fun clear() = apply { values.clear() }
        override fun remove(key: String) = apply { values.remove(key) }
        override fun apply() = Unit
        override fun commit() = true

        override fun getStringSet(key: String, defValues: MutableSet<String>?) = error("unused")
        override fun getInt(key: String, defValue: Int) = error("unused")
        override fun getLong(key: String, defValue: Long) = error("unused")
        override fun getFloat(key: String, defValue: Float) = error("unused")
        override fun putStringSet(key: String, values: MutableSet<String>?) = error("unused")
        override fun putInt(key: String, value: Int) = error("unused")
        override fun putLong(key: String, value: Long) = error("unused")
        override fun putFloat(key: String, value: Float) = error("unused")
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun unfinishedSetupResumesEvenAfterTheGatewayWasSaved() {
        val progress = OnboardingProgress(MemoryPrefs())
        assertTrue(progress.shouldRunFirstTime(hasConfiguredGateway = false))
        progress.step = OnboardingStep.TEST
        assertTrue(progress.shouldRunFirstTime(hasConfiguredGateway = true))
        assertEquals(OnboardingStep.TEST, progress.step)
        progress.dismissed = true
        assertFalse(progress.shouldRunFirstTime(hasConfiguredGateway = true))
    }

    @Test
    fun alreadyConfiguredDeviceIsNotSentThroughSetup() {
        assertFalse(OnboardingProgress(MemoryPrefs()).shouldRunFirstTime(hasConfiguredGateway = true))
    }
}
