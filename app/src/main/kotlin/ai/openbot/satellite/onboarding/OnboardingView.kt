package ai.openbot.satellite.onboarding

import ai.openbot.satellite.core.contracts.CleartextPolicy
import ai.openbot.satellite.feature.openbot.PairingConfig
import ai.openbot.satellite.feature.openbot.PairingConfigParser
import ai.openbot.satellite.feature.openbot.PairingError
import ai.openbot.satellite.feature.openbot.PairingProbe
import ai.openbot.satellite.feature.openbot.PairingProbeResult
import ai.openbot.satellite.feature.openbot.PairingResult
import ai.openbot.satellite.feature.openbot.PairingStore
import ai.openbot.satellite.feature.openbot.SecretKeys
import ai.openbot.satellite.feature.openbot.SecretVault
import ai.openbot.satellite.feature.voice.LocalOfflineTurnHandler
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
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
    /** Applies saved settings; [vault] already holds whatever may be stored. */
    fun applyPairing(settings: Map<String, String>)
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
    private var trusted = false
    private var tokenField: EditText? = null
    private var secureWindowActive = false
    private var probing = false
    private var testMessage: String? = null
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

    fun onConfigReadFailure() = fail("Couldn't read that config file. Choose a readable .rebootconfig or .json file.")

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

    /** The activity lost focus: stop the camera and discard any unverified token. */
    fun onHostPause() {
        val hadScanner = scanner != null
        stopScanner()
        if (hadScanner && pairPage == PairPage.SCAN) pairPage = PairPage.CHOOSE
        if (discardToken("The token was cleared when the app left the screen. Enter it again.")) render()
        else if (hadScanner) render()
    }

    fun onHostWindowFocusLost() {
        val hadScanner = scanner != null
        stopScanner()
        if (hadScanner && pairPage == PairPage.SCAN) pairPage = PairPage.CHOOSE
        if (discardToken("The token was cleared when the app lost focus. Enter it again.") || hadScanner) render()
    }

    /** The activity left the screen: drop the typed token and any unverified candidate. */
    fun onHostStop() {
        if (discardToken("The test was interrupted and the token was discarded. Enter it again.")) render()
    }

    private fun discardToken(message: String): Boolean {
        val hadToken = tokenField != null || probing
        val hadEntry = tokenField != null
        val wasProbing = probing
        tokenField?.text?.clear()
        (tokenField as? SecretEditText)?.hide()
        tokenField = null
        if (wasProbing) {
            work?.cancel()
            work = null
            probing = false
            step = OnboardingStep.PAIR
            pairPage = PairPage.REVIEW
            pendingError = message
        } else if (hadEntry) {
            pendingError = message
        }
        if (hadEntry || wasProbing) trusted = false
        return hadToken
    }

    fun release() {
        tokenField?.text?.clear()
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
                        trusted = false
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
        if (secureWindowActive == secure) return
        secureWindowActive = secure
        if (secure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activity.setShowWhenLocked(!secure)
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
    }

    // Rendering.

    private fun render() {
        stopScanner()
        hideKeyboard()
        tokenField?.text?.clear()
        tokenField = null
        secureWindow((step == OnboardingStep.PAIR && pairPage == PairPage.REVIEW) || probing)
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
        title("Make this phone your Reboot Assistant")
        say("Reboot Assistant listens on-device for your wake phrase. After wake, your request may be sent to the endpoint you choose.")
        if (host.hasMicPermission()) {
            say("Microphone access is on.")
            button("Continue", primary = true, tag = "continue") { advance() }
            return
        }
        say("Android will ask for the microphone so Reboot Assistant can hear the wake phrase.")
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
        say("Scan a setup QR or import/paste a Reboot Assistant config. You'll enter the bearer token separately.")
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
        val view = QrScannerView(activity) { onQrText(it) }.apply { tag = "qr_scanner" }
        scanner = view
        body.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, dp(220)))
        view.start { fail("The camera couldn't start. Import or paste a config instead.") }
        button("Toggle torch", tag = "torch") { view.toggleTorch() }
        button("Import config instead", tag = "import") { host.pickConfigFile() }
    }

    private fun paste() {
        title("Paste config")
        val field = field("Reboot Assistant config JSON", "paste_field").apply {
            filters = arrayOf(InputFilter.LengthFilter(PairingConfigParser.MAX_FILE_BYTES + 1))
            isSaveEnabled = false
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
        title("Check this address")
        if (current.isExpired()) {
            trusted = false
            pendingError = PairingError.EXPIRED.message
            error(PairingError.EXPIRED.message)
            button("Replace config", primary = true, tag = "replace") {
                config = null
                pairPage = PairPage.CHOOSE
                render()
            }
            return
        }
        say("This config is not verified. Continue only if you recognise the address below.", WARN)
        current.name?.let { say("Name given by the config (unverified): $it", MUTED) }
        endpoint("Gateway", current.gatewayUrl)
        current.apiUrl?.let { endpoint("API", it) }
        say(
            current.expiresAt?.let {
                "The source's unsigned expiry is $it (freshness only; it does not prevent replay)."
            }
                ?: "No expiry - verify source.",
            MUTED
        )
        if (current.cleartext) say("\u26a0 ${CleartextPolicy.WARNING}", WARN)
        if (PairingStore.replacesApiOrigin(host.currentApiUrl(), current)) {
            say("Saved API keys for the previous API address will be removed.", WARN)
        }
        pendingError?.let { error(it) }
        if (!trusted) {
            button("I trust this address", primary = true, tag = "trust") {
                if (current.isExpired()) {
                    pendingError = PairingError.EXPIRED.message
                    render()
                    return@button
                }
                trusted = true
                pendingError = null
                render()
            }
        } else {
            tokenEntry(current)
        }
        button("Replace config", tag = "replace") {
            config = null
            pairPage = PairPage.CHOOSE
            render()
        }
    }

    private fun endpoint(role: String, url: String) {
        val origin = PairingConfigParser.origin(url) ?: url
        val hostName = PairingConfigParser.httpUrl(url)?.host.orEmpty()
        say("$role address: $origin", Color.WHITE).apply {
            tag = "origin_$role"
            textSize = 19f
        }
        say("Host (ASCII): $hostName\n${security(url)}\nFull URL: $url")
        if (hostName.split('.').any { it.startsWith("xn--") }) {
            say("This host uses international characters that can imitate other names.", WARN)
        }
    }

    private fun tokenEntry(current: PairingConfig) {
        val token = SecretEditText(context).apply {
            hint = "Bearer token"
            tag = "token"
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(MUTED)
            background = rounded(CHIP, 10f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minHeight = dp(48)
        }
        tokenField = token
        add(token)
        button("Show token", tag = "show_token") { view ->
            (view as Button).text = if (token.toggleVisibility()) "Hide token" else "Show token"
        }
        button("Save & test", primary = true, tag = "save_test") {
            val clean = PairingStore.cleanToken(token.text.toString())
            if (clean == null) {
                token.error = PairingError.INVALID_TOKEN.message
                token.requestFocus()
            } else {
                token.text.clear()
                testThenSave(current, clean)
            }
        }
    }

    private fun security(url: String) =
        if (CleartextPolicy.isCleartext(url)) "Not encrypted" else "Encrypted (TLS)"

    /** The candidate stays in memory until the Gateway accepts it. */
    private fun testThenSave(current: PairingConfig, token: String) {
        val previousGatewayUrl = host.savedPairing()?.gatewayUrl
        pendingError = null
        step = OnboardingStep.TEST
        testMessage = "Connecting\u2026"
        probing = true
        render()
        work?.cancel()
        work = scope.launch {
            var candidate: String? = token
            try {
                if (current.isExpired()) {
                    expired()
                    return@launch
                }
                val error = withContext(Dispatchers.IO) { PairingConfigParser.cleartextError(current) }
                if (error != null) {
                    probing = false
                    step = OnboardingStep.PAIR
                    fail(error.message)
                    return@launch
                }
                if (current.isExpired()) {
                    expired()
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    PairingProbe.probe(httpClient, current, candidate ?: return@withContext null)
                }
                if (result == null) {
                    expired()
                    return@launch
                }
                probing = false
                if (current.isExpired()) {
                    expired()
                    return@launch
                }
                if (result != PairingProbeResult.CONNECTED) {
                    if (result == PairingProbeResult.TOKEN_REJECTED) {
                        PairingStore.forgetRejectedGatewayToken(
                            candidate ?: return@launch,
                            current.gatewayUrl,
                            previousGatewayUrl,
                            host.vault
                        )
                    }
                    rejected(result)
                    return@launch
                }
                val settings = PairingStore.commit(
                    current, result, candidate ?: return@launch, host.currentApiUrl(), host.vault
                )
                if (settings == null) {
                    if (current.isExpired()) expired() else rejected(PairingProbeResult.TOKEN_REJECTED)
                    return@launch
                }
                progress.status = GatewayStatus.CONNECTED
                host.applyPairing(settings)
                if (!reentry) progress.step = OnboardingStep.TEST
                testMessage = outcome(result)
                render()
            } finally {
                candidate = null
                probing = false
            }
        }
    }

    private fun expired() {
        probing = false
        step = OnboardingStep.PAIR
        if (!reentry) progress.step = step
        pairPage = PairPage.REVIEW
        pendingError = PairingError.EXPIRED.message
        render()
    }

    private fun rejected(result: PairingProbeResult) {
        probing = false
        step = OnboardingStep.PAIR
        if (!reentry) progress.step = step
        pairPage = PairPage.REVIEW
        pendingError = if (result == PairingProbeResult.TOKEN_REJECTED) {
            "This bearer token was not accepted. Enter a current token and try again."
        } else {
            "Reboot Assistant couldn't reach this endpoint. The token and previous settings were left unchanged."
        }
        render()
    }

    private fun outcome(result: PairingProbeResult) = when (result) {
        PairingProbeResult.CONNECTED -> "Gateway connected. Your endpoint is ready."
        else -> "Reboot Assistant couldn't reach this endpoint. Check the address and network, or continue in Offline mode." +
            if (host.vault.hasSecret(SecretKeys.GATEWAY_TOKEN)) ""
            else " Saved \u2022 Offline. The token was not stored; enter it again when the endpoint is reachable."
    }

    private var testStatus: TextView? = null

    private fun test() {
        title("Test Reboot Assistant")
        testStatus = say(testMessage ?: "Not tested yet.").apply {
            tag = "test_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (probing) return
        button("Run connection test", primary = true, tag = "run_test") { runTest() }
        if (host.hasMicPermission()) {
            say("Spoken test: say \"${host.wakePhrase()}\", then \"Confirm Reboot Assistant is connected.\"", MUTED)
            spokenTestResult = say("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        }
        val typed = field("Type a test: Confirm Reboot Assistant is connected.", "typed_test")
        add(typed)
        val typedResult = say("").apply { tag = "typed_result" }
        button("Run local test", tag = "local_test") {
            val words = typed.text.toString().trim().ifEmpty { "Confirm Reboot Assistant is connected." }
            val reply = LocalOfflineTurnHandler.evaluateTier0Command(words)?.replyText
                ?: "Only on-device commands work without the Gateway."
            val label = if (progress.status == GatewayStatus.CONNECTED) "Local test - not sent to the Gateway"
            else "Local test - Gateway still offline"
            typedResult.text = "$label\nOFFLINE_DEGRADED: $reply"
        }
        button("Edit endpoint", tag = "edit") { show(OnboardingStep.PAIR) }
        button("Continue", tag = "continue") { advance() }
    }

    /** Re-tests with the stored token; there is none unless the Gateway accepted it before. */
    private fun runTest() {
        val status = testStatus ?: return
        val current = config
        val token = host.vault.getSecret(SecretKeys.GATEWAY_TOKEN)
        val previousGatewayUrl = host.savedPairing()?.gatewayUrl
        if (current == null || token == null) {
            status.text = "No accepted token is stored. Choose Edit endpoint and enter it again."
            return
        }
        if (current.isExpired()) {
            status.text = PairingError.EXPIRED.message
            return
        }
        status.text = "Connecting\u2026"
        work?.cancel()
        work = scope.launch {
            if (current.isExpired()) {
                status.text = PairingError.EXPIRED.message
                return@launch
            }
            val result = withContext(Dispatchers.IO) { PairingProbe.probe(httpClient, current, token) }
            if (result == null || current.isExpired()) {
                status.text = PairingError.EXPIRED.message
                return@launch
            }
            if (result == PairingProbeResult.TOKEN_REJECTED) {
                PairingStore.forgetRejectedGatewayToken(token, current.gatewayUrl, previousGatewayUrl, host.vault)
                status.text = "The stored token was not accepted. Your saved pairing was left unchanged."
                return@launch
            }
            progress.status = if (result == PairingProbeResult.CONNECTED) GatewayStatus.CONNECTED
            else GatewayStatus.SAVED_OFFLINE
            testMessage = outcome(result)
            status.text = testMessage
        }
    }

    private fun home() {
        title("Use Reboot Assistant as the home screen?")
        say("Optional. You can keep your current launcher and change this later.")
        if (host.isHomeRoleHeld()) {
            say("Reboot Assistant is your home screen.")
            button("Continue", primary = true, tag = "continue") { advance() }
            return
        }
        button("Set Reboot Assistant as home app", primary = true, tag = "set_home") { host.requestHomeRole() }
        button("Not now", tag = "not_now") { advance() }
    }

    private fun done() {
        title("Reboot Assistant is ready")
        say("Wake phrase: ${host.wakePhrase()}")
        say("Microphone: ${if (host.hasMicPermission()) "On" else "Off (voice wake disabled)"}")
        say("Gateway: ${progress.status.label}").tag = "done_status"
        if (config?.cleartext == true) say("\u26a0 ${CleartextPolicy.WARNING}", WARN)
        say("Change these later under Customize \u2192 Hub & Voice.", MUTED)
        button("Open Reboot Assistant", primary = true, tag = "open") {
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
