package ai.openbot.satellite.onboarding

import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText

/**
 * Token input that keeps no copies: no saved state, Autofill, content capture, suggestions or
 * keyboard learning, and accessibility hears only whether something was entered, even while shown.
 */
class SecretEditText(context: Context) : EditText(context) {
    private var shown = false

    init {
        isSaveEnabled = false
        isSingleLine = true
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
        applyInputType()
    }

    /** Returns true when the token is now visible on screen. */
    fun toggleVisibility(): Boolean {
        shown = !shown
        applyInputType()
        setSelection(text.length)
        return shown
    }

    fun hide() {
        if (!shown) return
        shown = false
        applyInputType()
        setSelection(text.length)
    }

    private fun applyInputType() {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            if (shown) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private val spokenState: String get() = if (text.isNullOrEmpty()) "Token empty" else "Token entered"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.text = spokenState
        info.isPassword = true
    }

    override fun onPopulateAccessibilityEvent(event: AccessibilityEvent) {
        super.onPopulateAccessibilityEvent(event)
        event.text.clear()
        event.text.add(spokenState)
    }

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) {
        val carriesText = event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY
        if (!carriesText) super.sendAccessibilityEventUnchecked(event)
    }
}
