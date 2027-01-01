package ai.openbot.satellite.onboarding

import ai.openbot.satellite.core.contracts.CleartextPolicy
import ai.openbot.satellite.feature.openbot.PairingConfig
import ai.openbot.satellite.feature.openbot.PairingConfigParser
import ai.openbot.satellite.feature.openbot.PairingError
import ai.openbot.satellite.feature.openbot.PairingProbe
import ai.openbot.satellite.feature.openbot.PairingProbeResult
import ai.openbot.satellite.feature.openbot.PairingResult
import ai.openbot.satellite.feature.openbot.PairingStore
import ai.openbot.satellite.feature.openbot.SecretVault
import ai.openbot.satellite.feature.voice.LocalOfflineTurnHandler
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** What the wizard needs from the activity. */
interface OnboardingHost {
    val vault: SecretVault
    fun hasMicPermission(): Boolean
    fun isMicPermanentlyDenied(): Boolean
    fun requestMicPermission()
    fun hasCameraPermission(): Boolean
    fun requestCameraPermission()
    fun openAppSettings()
    fun pickConfigFile()
    fun wakePhrase(): String
    fun setWakePhrase(phrase: String)
    fun currentApiUrl(): String
    /** Endpoints already in settings, so a recreated or reopened wizard still knows them. */
    fun savedPairing(): PairingConfig?
    /** Applies saved settings; the token is already in [vault]. */
    fun applyPairing(settings: Map<String, String>, token: String)
    fun requestHomeRole()
    fun isHomeRoleHeld(): Boolean
    fun openAdminEscapeHatch()
    fun onWizardClosed()
}

/** First-run setup and the re-entry editor, drawn with classic views over the hub. */
class OnboardingView(
    private val activity: Activity,
    private val host: OnboardingHost,
    private val progress: OnboardingProgress,
    private val reentry: Boolean,
    startAt: OnboardingStep,
    private val httpClient: OkHttpClient = OkHttpClient()
) : FrameLayout(activity) {
    var step: OnboardingStep = startAt
        private set

    private enum class PairPage { CHOOSE, SCAN, PASTE, REVIEW }

    private var pairPage = PairPage.CHOOSE
    private var config: PairingConfig? = host.savedPairing()
    private var pendingError: String? = null
    private var micDenied = false
    private var cameraDenied = false
    private var scanner: QrScannerView? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var spokenTestResult: TextView? = null

    private val rail = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val header = text("", 13f, MUTED)
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(16), dp(24), dp(24))
    }
    private val scroll = ScrollView(activity).apply { addView(body) }

    private val adminTaps = ArrayDeque<Long>()

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        val wide = resources.configuration.screenWidthDp >= 720
        val columns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        if (wide) columns.addView(rail, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.28f).apply { marginEnd = dp(16) })
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(PANEL, 18f)
            if (!wide) addView(header.apply { setPadding(dp(24), dp(12), dp(24), 0) })
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        columns.addView(panel, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.72f))
        addView(columns, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // Keep every control inside the system bar and camera cutout safe area.
        setOnApplyWindowInsetsListener { _, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            setPadding(safe.left + dp(24), safe.top + dp(24), safe.right + dp(24), safe.bottom + dp(24))
            insets
        }
        show(startAt)
    }

    // The five-tap top-left admin escape keeps working while setup covers the hub.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.x < dp(96) && event.y < dp(96)) {
            adminTaps.addLast(event.eventTime)
            while (adminTaps.isNotEmpty() && event.eventTime - adminTaps.first() > 2_500L) adminTaps.removeFirst()
            if (adminTaps.size >= 5) {
                adminTaps.clear()
                host.openAdminEscapeHatch()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    fun show(next: OnboardingStep) {
        step = next
        if (!reentry) progress.step = next
        if (next == OnboardingStep.PAIR) pairPage = if (config == null) PairPage.CHOOSE else PairPage.REVIEW
        render()
    }

    // Events from the activity.

    fun onMicPermissionResult() {
        micDenied = !host.hasMicPermission()
        if (step == OnboardingStep.WELCOME && !micDenied) advance() else render()
    }

    fun onCameraPermissionResult() {
        cameraDenied = !host.hasCameraPermission()
        pairPage = if (cameraDenied) PairPage.CHOOSE else PairPage.SCAN
        pendingError = if (cameraDenied) {
            "Camera access is off. Import or paste a config instead, or enable camera access in app settings."
        } else null
        render()
    }

    fun onConfigFile(bytes: ByteArray?) = accept(bytes ?: ByteArray(0), PairingConfigParser.MAX_FILE_BYTES)

    fun onQrText(text: String) = accept(text.toByteArray(), PairingConfigParser.MAX_QR_BYTES)

    fun onQrImage(bitmap: Bitmap) = onQrText(QrDecoder.decode(bitmap).orEmpty())

    fun onHomeRoleResult() {
        if (step == OnboardingStep.HOME) render()
    }

    fun onSpokenReply(reply: String) {
        spokenTestResult?.text = "Reply: $reply"
    }

    fun onBack(): Boolean {
        when {
            step == OnboardingStep.PAIR && pairPage != PairPage.CHOOSE -> {
                pairPage = PairPage.CHOOSE
                render()
            }
            reentry || step == OnboardingStep.WELCOME -> close()
            else -> show(step.previous())
        }
        return true
    }

    fun release() {
        stopScanner()
        scope.cancel()
        secureWindow(false)
    }

    private fun close() {
        release()
        host.onWizardClosed()
    }

    private fun advance() {
        if (reentry) close() else show(step.next())
    }

    private fun accept(bytes: ByteArray, limit: Int) {
        stopScanner()
        when (val result = PairingConfigParser.parse(bytes, limit)) {
            is PairingResult.Rejected -> fail(result.error.message)
            is PairingResult.Valid -> {
                work?.cancel()
                work = scope.launch {
                    val error = withContext(Dispatchers.IO) { PairingConfigParser.cleartextError(result.config) }
                    if (error != null) {
                        fail(error.message)
                    } else {
                        config = result.config
                        pendingError = null
                        pairPage = PairPage.REVIEW
                        render()
                    }
                }
            }
        }
    }

    private fun fail(message: String) {
        pairPage = PairPage.CHOOSE
        pendingError = message
        render()
    }

    private fun stopScanner() {
        scanner?.stop()
        scanner = null
    }

    private fun secureWindow(secure: Boolean) {
        if (secure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
    }

    // Rendering.

    private fun render() {
        stopScanner()
        hideKeyboard()
        secureWindow(step == OnboardingStep.PAIR && pairPage == PairPage.REVIEW)
        spokenTestResult = null
        body.removeAllViews()
        renderRail()
        when (step) {
            OnboardingStep.WELCOME -> welcome()
            OnboardingStep.WAKE -> wake()
            OnboardingStep.PAIR -> when (pairPage) {
                PairPage.CHOOSE -> choose()
                PairPage.SCAN -> scan()
                PairPage.PASTE -> paste()
                PairPage.REVIEW -> review()
            }
            OnboardingStep.TEST -> test()
            OnboardingStep.HOME -> home()
            OnboardingStep.DONE -> done()
        }
        if (reentry) button("Close", tag = "close") { close() }
        else {
            if (step != OnboardingStep.WELCOME) button("Back", tag = "back") { onBack() }
            button("Exit setup", tag = "exit") {
                progress.dismissed = true
                close()
            }
        }
        scroll.scrollTo(0, 0)
    }

    private fun renderRail() {
        header.text = "Step ${step.ordinal + 1} of ${OnboardingStep.entries.size}"
        rail.removeAllViews()
        OnboardingStep.entries.forEach { item ->
            rail.addView(
                text(
                    "${item.ordinal + 1}  ${item.title}", 15f,
                    if (item == step) Color.WHITE else MUTED
                ).apply {
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    if (item == step) {
                        setTypeface(typeface, Typeface.BOLD)
                        contentDescription = "Current step: ${item.title}"
                    }
                }
            )
        }
    }

    private fun welcome() {
        title("Make this phone your Orbit")
        say("Orbit listens on-device for your wake phrase. After wake, your request may be sent to the endpoint you choose.")
        if (host.hasMicPermission()) {
            say("Microphone access is on.")
            button("Continue", primary = true, tag = "continue") { advance() }
            return
        }
        say("Android will ask for the microphone so Orbit can hear the wake phrase.")
        if (micDenied) {
            say("Voice wake stays off. You can enable it later in Hub & Voice settings.", WARN)
        }
        if (host.isMicPermanentlyDenied()) {
            button("Open app settings", primary = true, tag = "app_settings") { host.openAppSettings() }
        } else {
            button("Allow microphone", primary = true, tag = "allow_mic") { host.requestMicPermission() }
        }
        button("Continue without microphone", tag = "skip_mic") { advance() }
    }

    private fun wake() {
        title("Choose a wake phrase")
        say("You can change this later in Hub & Voice.")
        val group = RadioGroup(activity).apply { orientation = RadioGroup.HORIZONTAL }
        listOf("Okay Nabu", "Hey Jarvis").forEach { phrase ->
            group.addView(RadioButton(activity).apply {
                id = View.generateViewId()
                text = phrase
                tag = "wake_$phrase"
                textSize = 18f
                setTextColor(Color.WHITE)
                buttonTintList = ColorStateList.valueOf(ACCENT)
                background = rounded(CHIP, 14f)
                setPadding(dp(12), dp(20), dp(20), dp(20))
                isChecked = host.wakePhrase().equals(phrase, ignoreCase = true)
                setOnClickListener { host.setWakePhrase(phrase) }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
        }
        add(group)
        if (!host.hasMicPermission()) say("Ready when microphone access is enabled.", WARN)
        button("Continue", primary = true, tag = "continue") { advance() }
    }

    private fun choose() {
        title("Connect your Gateway")
        say("Scan a setup QR or import/paste an Orbit config. You'll enter the bearer token separately.")
        say("The setup QR/config contains endpoint addresses only\u2014not your bearer token.", MUTED)
        pendingError?.let { error(it) }
        button("Scan QR code", primary = true, tag = "scan") {
            pendingError = null
            if (host.hasCameraPermission()) {
                pairPage = PairPage.SCAN
                render()
            } else {
                host.requestCameraPermission()
            }
        }
        if (cameraDenied) button("Open app settings", tag = "app_settings") { host.openAppSettings() }
        button("Import config file", tag = "import") { host.pickConfigFile() }
        button("Paste config", tag = "paste") {
            pendingError = null
            pairPage = PairPage.PASTE
            render()
        }
        if (!reentry) button("Skip for now", tag = "skip_pair") { show(OnboardingStep.HOME) }
    }

    private fun scan() {
        title("Scan the setup QR")
        say("The camera is used only on this screen, to read the code on-device.")
        val view = QrScannerView(activity) { onQrText(it) }
        scanner = view
        body.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, dp(220)))
        view.start { fail("The camera couldn't start. Import or paste a config instead.") }
        button("Toggle torch", tag = "torch") { view.toggleTorch() }
        button("Import config instead", tag = "import") { host.pickConfigFile() }
    }

    private fun paste() {
        title("Paste config")
        val field = field("Orbit config JSON", "paste_field").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            gravity = Gravity.TOP
        }
        add(field)
        button("Read config", primary = true, tag = "read_config") {
            accept(field.text.toString().toByteArray(), PairingConfigParser.MAX_FILE_BYTES)
        }
    }

    private fun review() {
        val current = config ?: return choose()
        title(current.name ?: "Review endpoint")
        say("Gateway: ${current.gatewayUrl.substringBefore('?')}\n${security(current.gatewayUrl)}")
        current.apiUrl?.let { say("API: ${it.substringBefore('?')}\n${security(it)}") }
        if (current.cleartext) say("\u26a0 ${CleartextPolicy.WARNING}", WARN)
        if (PairingStore.replacesApiHost(host.currentApiUrl(), current)) {
            say("Saved API keys for the previous API address will be removed.", WARN)
        }
        pendingError?.let { error(it) }
        val token = field("Bearer token", "token").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        add(token)
        var visible = false
        button("Show token", tag = "show_token") { view ->
            visible = !visible
            token.inputType = InputType.TYPE_CLASS_TEXT or
                if (visible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
            token.setSelection(token.text.length)
            (view as Button).text = if (visible) "Hide token" else "Show token"
        }
        button("Save & test", primary = true, tag = "save_test") {
            val clean = PairingStore.cleanToken(token.text.toString())
            if (clean == null) {
                token.error = PairingError.INVALID_TOKEN.message
                token.requestFocus()
            } else {
                token.text.clear()
                saveAndTest(current, clean)
            }
        }
        button("Replace config", tag = "replace") {
            config = null
            pairPage = PairPage.CHOOSE
            render()
        }
    }

    private fun security(url: String) =
        if (CleartextPolicy.isCleartext(url)) "Not encrypted" else "Encrypted (TLS)"

    private fun saveAndTest(current: PairingConfig, token: String) {
        val settings = PairingStore.save(current, token, host.currentApiUrl(), host.vault)
        progress.status = GatewayStatus.SAVED_OFFLINE
        host.applyPairing(settings, token)
        step = OnboardingStep.TEST
        if (!reentry) progress.step = step
        render()
        runTest()
    }

    private var testStatus: TextView? = null

    private fun test() {
        title("Test Orbit")
        testStatus = say("Not tested yet.").apply {
            tag = "test_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        button("Run connection test", primary = true, tag = "run_test") { runTest() }
        if (host.hasMicPermission()) {
            say("Spoken test: say \"${host.wakePhrase()}\", then \"Confirm Orbit is connected.\"", MUTED)
            spokenTestResult = say("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        }
        val typed = field("Type a test: Confirm Orbit is connected.", "typed_test")
        add(typed)
        val typedResult = say("").apply { tag = "typed_result" }
        button("Run local test", tag = "local_test") {
            val words = typed.text.toString().trim().ifEmpty { "Confirm Orbit is connected." }
            val reply = LocalOfflineTurnHandler.evaluateTier0Command(words)?.replyText
                ?: "Only on-device commands work without the Gateway."
            val label = if (progress.status == GatewayStatus.CONNECTED) "Local test - not sent to the Gateway"
            else "Local test - Gateway still offline"
            typedResult.text = "$label\nOFFLINE_DEGRADED: $reply"
        }
        button("Edit endpoint", tag = "edit") { show(OnboardingStep.PAIR) }
        button("Continue", tag = "continue") { advance() }
    }

    private fun runTest() {
        val status = testStatus ?: return
        val url = config?.gatewayUrl
        val token = host.vault.getSecret(ai.openbot.satellite.feature.openbot.SecretKeys.GATEWAY_TOKEN)
        if (url == null || token == null) {
            status.text = "Pair an endpoint first."
            return
        }
        status.text = "Connecting\u2026"
        work?.cancel()
        work = scope.launch {
            when (withContext(Dispatchers.IO) { PairingProbe.probe(httpClient, url, token) }) {
                PairingProbeResult.CONNECTED -> {
                    progress.status = GatewayStatus.CONNECTED
                    status.text = "Gateway connected. Your endpoint is ready."
                }
                PairingProbeResult.UNREACHABLE -> {
                    progress.status = GatewayStatus.SAVED_OFFLINE
                    status.text = "Orbit couldn't reach this endpoint. Check the address and network, " +
                        "or continue in Offline mode."
                }
                PairingProbeResult.TOKEN_REJECTED -> {
                    PairingStore.forget(token, host.vault)
                    progress.status = GatewayStatus.NOT_PAIRED
                    step = OnboardingStep.PAIR
                    if (!reentry) progress.step = step
                    pairPage = PairPage.REVIEW
                    pendingError = "This bearer token was not accepted. Enter a current token and try again."
                    render()
                }
            }
        }
    }

    private fun home() {
        title("Use Orbit as the home screen?")
        say("Optional. You can keep your current launcher and change this later.")
        if (host.isHomeRoleHeld()) {
            say("Orbit is your home screen.")
            button("Continue", primary = true, tag = "continue") { advance() }
            return
        }
        button("Set Orbit as home app", primary = true, tag = "set_home") { host.requestHomeRole() }
        button("Not now", tag = "not_now") { advance() }
    }

    private fun done() {
        title("Orbit is ready")
        say("Wake phrase: ${host.wakePhrase()}")
        say("Microphone: ${if (host.hasMicPermission()) "On" else "Off (voice wake disabled)"}")
        say("Gateway: ${progress.status.label}").tag = "done_status"
        if (config?.cleartext == true) say("\u26a0 ${CleartextPolicy.WARNING}", WARN)
        say("Change these later under Customize \u2192 Hub & Voice.", MUTED)
        button("Open Orbit", primary = true, tag = "open") {
            progress.dismissed = true
            close()
        }
    }

    // View helpers.

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius * resources.displayMetrics.density
    }

    private fun text(value: String, size: Float, color: Int) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun add(view: View) {
        body.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    private fun title(value: String) = add(text(value, 24f, Color.WHITE).apply {
        isAccessibilityHeading = true
        tag = "title"
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    })

    private fun say(value: String, color: Int = BODY): TextView = text(value, 15f, color).also(::add)

    private fun error(value: String) {
        add(text(value, 15f, ERROR).apply {
            tag = "error"
            isFocusableInTouchMode = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            post { requestFocus() }
        })
    }

    private fun field(hint: String, tagName: String) = EditText(context).apply {
        this.hint = hint
        tag = tagName
        textSize = 15f
        setTextColor(Color.WHITE)
        setHintTextColor(MUTED)
        background = rounded(CHIP, 10f)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minHeight = dp(48)
    }

    private fun button(label: String, primary: Boolean = false, tag: String, onClick: (View) -> Unit) {
        add(Button(context).apply {
            text = label
            this.tag = tag
            isAllCaps = false
            textSize = 15f
            setTextColor(if (primary) Color.BLACK else Color.WHITE)
            background = rounded(if (primary) ACCENT else CHIP, 24f)
            minHeight = dp(48)
            setOnClickListener(onClick)
        })
    }

    private companion object {
        val PANEL = 0xFF0B0D12.toInt()
        val CHIP = 0xFF1A1F29.toInt()
        val ACCENT = 0xFF4FC3F7.toInt()
        val BODY = 0xFFD0D5DD.toInt()
        val MUTED = 0xFF8A919E.toInt()
        val WARN = 0xFFFFC857.toInt()
        val ERROR = 0xFFFF7A7A.toInt()
    }
}
