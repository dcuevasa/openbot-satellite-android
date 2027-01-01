package ai.openbot.satellite.onboarding

import ai.openbot.satellite.MainActivity
import ai.openbot.satellite.feature.openbot.AndroidKeystoreSecretStore
import ai.openbot.satellite.feature.openbot.SecretKeys
import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the wizard on a device or emulator with an injected QR image and a local mock Gateway. */
@RunWith(AndroidJUnit4::class)
class OnboardingInstrumentedTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    )

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vault = AndroidKeystoreSecretStore(context)
    private val server = MockWebServer()

    @Volatile
    private var acceptedToken = "good-token"

    @Volatile
    private var serverOnline = true

    @Volatile
    private var holdGatewayAuth = false

    @Before
    fun setUp() {
        OnboardingProgress(context).reset()
        vault.clearAll()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (!serverOnline) {
                    MockResponse().setResponseCode(503)
                } else if (request.getHeader("Authorization") != "Bearer $acceptedToken") {
                    MockResponse().setResponseCode(401)
                } else {
                    MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (!holdGatewayAuth) webSocket.send("""{"type":"auth.ok"}""")
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                }
        }
        server.start()
    }

    @After
    fun tearDown() {
        vault.clearAll()
        OnboardingProgress(context).reset()
        runCatching { server.shutdown() }
    }

    private fun qr(text: String): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 480, 480)
        return Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 480) for (y in 0 until 480) {
                setPixel(x, y, if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
    }

    private fun ActivityScenario<MainActivity>.wizard(block: (OnboardingView) -> Unit) = onActivity { activity ->
        block(find(activity.window.decorView) { it is OnboardingView } as OnboardingView)
    }

    private fun find(view: View, match: (View) -> Boolean): View? {
        if (match(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), match)?.let { return it }
        return null
    }

    private fun ActivityScenario<MainActivity>.click(tag: String) {
        await("view tagged $tag") { it.findViewWithTag<View>(tag) != null }
        wizard {
            val target = it.findViewWithTag<View>(tag)
                ?: throw AssertionError("Missing view tagged $tag at ${it.step}")
            target.performClick()
        }
    }

    private fun ActivityScenario<MainActivity>.await(what: String, condition: (OnboardingView) -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        var met = false
        while (!met && System.currentTimeMillis() < deadline) {
            wizard { met = condition(it) }
            if (!met) Thread.sleep(100)
        }
        assertTrue(what, met)
    }

    private fun OnboardingView.textOf(tag: String) = findViewWithTag<TextView>(tag)?.text?.toString().orEmpty()

    private fun ActivityScenario<MainActivity>.trust() {
        await("trust is asked before the token") { it.findViewWithTag<View>("trust") != null }
        wizard { assertNull(it.findViewWithTag<View>("token")) }
        click("trust")
    }

    private fun ActivityScenario<MainActivity>.enterToken(token: String) {
        wizard { it.findViewWithTag<EditText>("token").setText(token) }
        click("save_test")
    }

    @Test
    fun appDoesNotRegisterExternalPairingOrShareIntents() {
        val intents = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("rebootassistant://pair")),
            Intent(Intent.ACTION_SEND).setType("text/plain")
        )
        intents.forEach { intent ->
            val ownHandlers = context.packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY
            ).filter { it.activityInfo.packageName == context.packageName }
            assertTrue("Unexpected exported pairing handler for $intent", ownHandlers.isEmpty())
        }
    }

    @Test
    fun injectedQrPairsTestsAndStoresTheTokenOnlyInKeystore() {
        val payload = """{"format":"reboot.assistant.pair","version":1,"name":"Bench","endpoints":[""" +
            """{"kind":"gateway","url":"ws://127.0.0.1:${server.port}/ws/satellite"}]}"""
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            app.click("continue") // microphone already granted
            app.click("wake_Hey Jarvis")
            app.click("continue")

            app.click("scan")
            lateinit var scanner: QrScannerView
            app.await("scanner opens") { it.findViewWithTag<View>("qr_scanner") != null }
            app.wizard { scanner = it.findViewWithTag("qr_scanner") as QrScannerView }
            app.wizard { it.onHostPause() }
            assertEquals(Lifecycle.State.DESTROYED, scanner.lifecycle.currentState)

            app.wizard { it.onQrImage(qr("not a Reboot Assistant code")) }
            app.await("bad code is reported") { it.textOf("error").startsWith("This isn't a valid Reboot Assistant setup code") }

            app.wizard { it.onQrImage(qr(payload)) }
            app.trust()
            assertEquals(0, server.requestCount)
            app.onActivity { assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }

            // Accessibility never hears the value, even while it is shown.
            app.wizard {
                val token = it.findViewWithTag<EditText>("token")
                token.setText("typed-secret")
                assertTrue(token.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
                if (Build.VERSION.SDK_INT >= 30) {
                    assertEquals(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO, token.importantForContentCapture)
                }
            }
            app.onActivity {
                assertEquals(0, it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            }
            app.click("show_token")
            app.wizard {
                val node = it.findViewWithTag<EditText>("token").createAccessibilityNodeInfo()
                assertEquals("Token entered", node.text.toString())
                assertTrue(node.isPassword)
            }

            app.wizard { it.onHostWindowFocusLost() }
            app.await("window focus loss clears the token") {
                it.findViewWithTag<EditText>("token") == null && it.findViewWithTag<View>("trust") != null
            }
            app.click("trust")
            app.wizard { it.findViewWithTag<EditText>("token").setText("typed-secret") }

            // Leaving the app drops what was typed.
            app.moveToState(Lifecycle.State.CREATED)
            app.moveToState(Lifecycle.State.RESUMED)
            app.wizard {
                assertNull(it.findViewWithTag<EditText>("token"))
                assertTrue(it.findViewWithTag<View>("trust") != null)
            }
            assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))

            app.click("trust")
            app.enterToken("two words")
            app.wizard { assertTrue(it.findViewWithTag<EditText>("token").error != null) }

            app.enterToken("stale-token")
            app.await("candidate probe result is displayed") { it.findViewWithTag<View>("error") != null }
            app.wizard {
                assertTrue("Gateway request count=${server.requestCount}: ${it.textOf("error")}",
                    it.textOf("error").startsWith("This bearer token was not accepted"))
            }
            assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))

            // A probe that has not received auth.ok must be cancelled if the app loses focus.
            holdGatewayAuth = true
            val requestCount = server.requestCount
            app.enterToken("paused-candidate")
            app.await("candidate probe starts") {
                server.requestCount > requestCount && it.step == OnboardingStep.TEST &&
                    it.textOf("test_status").contains("Connecting")
            }
            app.wizard { it.onHostWindowFocusLost() }
            app.await("focus loss cancels the candidate") {
                it.step == OnboardingStep.PAIR && it.findViewWithTag<View>("trust") != null
            }
            assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))
            holdGatewayAuth = false

            // Nobody answers: the candidate and proposed settings are discarded.
            serverOnline = false
            app.enterToken("unverified-token")
            app.await("unreachable candidate is discarded") {
                it.textOf("error").contains("previous settings were left unchanged")
            }
            assertNull(vault.getSecret(SecretKeys.GATEWAY_TOKEN))
            serverOnline = true

            app.enterToken("good-token")
            app.await("connected") { it.textOf("test_status").startsWith("Gateway connected") }
            assertEquals("good-token", vault.getSecret(SecretKeys.GATEWAY_TOKEN))

            app.recreate()
            app.await("progress survives recreation") { it.step == OnboardingStep.TEST }
            app.click("continue")
            app.click("not_now")
            app.await("summary") { it.textOf("done_status") == "Gateway: Connected" }
            app.click("open")
        }
        assertTrue(OnboardingProgress(context).dismissed)
        val stored = context.filesDir.parentFile!!.walkTopDown() + context.createDeviceProtectedStorageContext().filesDir.parentFile!!.walkTopDown()
        val leaked = stored.filter { it.isFile && it.length() < 1_000_000 }.filter { "good-token" in it.readText() }.toList()
        assertTrue("plaintext token in $leaked", leaked.isEmpty())
        assertFalse(vault.getSecret(SecretKeys.GATEWAY_TOKEN).isNullOrBlank())
    }
}
