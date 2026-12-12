package com.aicode.feature.plugin.presentation

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.R
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginPage
import com.aicode.feature.plugin.domain.SemVer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.time.Duration
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class PluginPageSessionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val sessions = mutableListOf<PluginPageSession>()
    private val errors = mutableListOf<Int>()
    private val guard = mockk<ScriptHandler>(relaxed = true)

    @Before fun setup() {
        mockkStatic(WebViewFeature::class, WebViewCompat::class)
        every { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) } returns true
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns true
        every { WebViewCompat.addWebMessageListener(any(), any(), any(), any()) } returns Unit
        every { WebViewCompat.removeWebMessageListener(any(), any()) } returns Unit
        every { WebViewCompat.addDocumentStartJavaScript(any(), any(), any()) } returns guard
    }

    @After fun cleanup() {
        sessions.forEach { it.close() }
        unmockkStatic(WebViewFeature::class, WebViewCompat::class)
    }

    @Test fun unsupportedSecureListenerFailsClosedWithoutAnyJavascriptInterfaceFallback() {
        every { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) } returns false
        val session = session()
        session.start()
        assertEquals(listOf(R.string.plugin_page_unsupported), errors)
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertNull(shadowOf(session.webView).lastLoadedUrl)
        assertNull(shadowOf(session.webView).getJavascriptInterface("__aicodeBridge"))
        assertTrue(shadowOf(session.webView).wasDestroyCalled())
        verify(exactly = 0) { WebViewCompat.addWebMessageListener(any(), any(), any(), any()) }
    }

    @Test fun listenerRegistrationFailureDoesNotEnableJavascriptOrLoadHtml() {
        every { WebViewCompat.addWebMessageListener(any(), any(), any(), any()) } throws IllegalStateException("Unsupported")
        val session = session()
        session.start()
        assertEquals(listOf(R.string.plugin_page_unsupported), errors)
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertNull(shadowOf(session.webView).lastLoadedUrl)
        assertNull(shadowOf(session.webView).getJavascriptInterface("__aicodeBridge"))
    }

    @Test fun exactIndependentOriginIsRegisteredBeforeEnablingJavascriptAndLoadingContent() {
        val session = session()
        var registered = false
        every { WebViewCompat.addWebMessageListener(session.webView, "__aicodeBridge", setOf(session.assets.origin), any()) } answers {
            assertFalse(session.webView.settings.javaScriptEnabled)
            assertNull(shadowOf(session.webView).lastLoadedUrl)
            registered = true
        }
        session.start()
        assertTrue(registered)
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertEquals(session.assets.entryUrl, shadowOf(session.webView).lastLoadedUrl)
        session.close()
        session.close()
        verify(exactly = 1) { WebViewCompat.removeWebMessageListener(session.webView, "__aicodeBridge") }
        verify(exactly = 1) { guard.remove() }
        assertTrue(shadowOf(session.webView).wasDestroyCalled())
    }

    @Test fun settingsDisableFilesystemWindowsStorageAndMixedContentAccess() {
        val session = session()
        with(session.webView.settings) {
            assertFalse(allowFileAccess)
            assertFalse(allowContentAccess)
            assertFalse(allowFileAccessFromFileURLs)
            assertFalse(allowUniversalAccessFromFileURLs)
            assertFalse(domStorageEnabled)
            assertFalse(databaseEnabled)
            assertFalse(javaScriptCanOpenWindowsAutomatically)
            assertTrue(supportMultipleWindows())
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, mixedContentMode)
            assertEquals(WebSettings.LOAD_NO_CACHE, cacheMode)
            assertTrue(mediaPlaybackRequiresUserGesture)
        }
        assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(session.webView))
        assertTrue(shadowOf(session.webView).createdPorts.isEmpty())
        for (name in listOf("searchBoxJavaBridge_", "accessibility", "accessibilityTraversal", "__aicodeBridge")) {
            assertNull(shadowOf(session.webView).getJavascriptInterface(name))
        }
    }

    @Test fun fileEventsWaitOneFrameAndShareOneOrderedJavascriptCall() {
        val session = session()
        session.start()
        val view = shadowOf(session.webView)
        val looper = shadowOf(Looper.getMainLooper())
        val before = view.lastEvaluatedJavascript
        repeat(4) { session.postEvent("fs.changed", JsonPrimitive("change-$it")) }
        looper.idleFor(Duration.ofMillis(15))
        assertEquals(before, view.lastEvaluatedJavascript)
        looper.idleFor(Duration.ofMillis(1))
        val script = requireNotNull(view.lastEvaluatedJavascript)
        assertEquals((0..3).map { "change-$it" }, Regex("change-\\d+").findAll(script).map { it.value }.toList())
    }

    @Test fun queuedFileEventCannotReachAClosedPage() {
        val session = session()
        session.start()
        val view = shadowOf(session.webView)
        val before = view.lastEvaluatedJavascript
        session.postEvent("fs.changed", JsonPrimitive("closed"))
        session.close()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        assertEquals(before, view.lastEvaluatedJavascript)
    }

    @Test fun batchBudgetsAndStandaloneRepliesKeepAllEventsInOrder() {
        val scripts = mutableListOf<String>()
        val queue = PluginPageScripts(Handler(Looper.getMainLooper())) { scripts += it }
        val looper = shadowOf(Looper.getMainLooper())
        repeat(65) { queue.event("event-$it", JsonPrimitive(it)) }
        looper.idle()
        assertTrue(scripts.isEmpty())
        looper.idleFor(Duration.ofMillis(16))
        val event = Regex("event-\\d+")
        assertEquals(listOf(32, 32, 1), scripts.map { event.findAll(it).count() })
        assertEquals((0..64).map { "event-$it" }, scripts.flatMap { event.findAll(it).map { m -> m.value } })
        scripts.clear()
        repeat(2) { queue.event("large-$it", JsonPrimitive("x".repeat(40_000))) }
        queue.event("single", JsonPrimitive("y".repeat(70_000)))
        queue.event("before", JsonPrimitive("\u2028\u2029"))
        queue.immediate("reply")
        queue.event("after", JsonPrimitive(true))
        assertEquals(5, scripts.size)
        assertTrue(scripts[0].contains("large-0") && scripts[1].contains("large-1"))
        assertTrue(scripts[2].contains("single") && scripts[2].contains("y".repeat(70_000)))
        assertTrue(scripts[3].contains("before") && '\u2028' !in scripts[3] && '\u2029' !in scripts[3])
        assertEquals("reply", scripts.last())
        looper.idleFor(Duration.ofMillis(16))
        assertEquals(6, scripts.size)
        assertTrue(scripts.last().contains("after"))
        queue.close()
    }

    @Test fun revokedSubscriptionsAndOldWorkspacesAreCheckedAgainAtDispatch() {
        var active = true
        var subscribed = true
        val session = session(checkContext = { check(active) })
        session.start()
        val view = shadowOf(session.webView)
        val looper = shadowOf(Looper.getMainLooper())
        session.postEvent("fs.changed", JsonPrimitive("revoked")) { subscribed }
        session.postEvent("fs.changed", JsonPrimitive("valid"))
        subscribed = false
        looper.idleFor(Duration.ofMillis(16))
        val delivered = requireNotNull(view.lastEvaluatedJavascript)
        assertTrue(delivered.contains("valid"))
        assertFalse(delivered.contains("revoked"))
        session.postEvent("fs.changed", JsonPrimitive("old-workspace"))
        active = false
        looper.idleFor(Duration.ofMillis(16))
        assertTrue(view.wasDestroyCalled())
        assertEquals(listOf(R.string.plugin_page_reopen), errors)
        assertFalse(view.lastEvaluatedJavascript.orEmpty().contains("old-workspace"))
    }

    @Test fun firstResumeRequiresViewportAndPauseStopsWatchingBeforeStopWithoutReloading() {
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        val shell = object : WebView(context) {
            var pauses = 0
            var resumes = 0
            var loads = 0
            override fun onPause() { pauses++; super.onPause() }
            override fun onResume() { resumes++; super.onResume() }
            override fun loadUrl(url: String) { loads++; super.loadUrl(url) }
        }
        val session = session(warmView = shell)
        assertSame(shell, session.webView)
        val visibility = mutableListOf<Boolean>()
        var opens = 0
        val observer = session.observePage(owner.lifecycle, "live-key", visibility::add) { opens++ }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(0, opens)
        assertFalse(shell.settings.javaScriptEnabled)
        setViewport(shell, 200, 300)
        assertEquals(0, opens)
        assertEquals(1, shell.loads)
        assertEquals(listOf(false, true), visibility)
        val view = shadowOf(shell)
        view.webViewClient.onPageFinished(shell, session.assets.entryUrl)
        assertEquals(1, opens)
        assertTrue(view.lastEvaluatedJavascript.contains("shown"))
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(1, shell.pauses)
        assertEquals(false, visibility.last())
        assertTrue(view.lastEvaluatedJavascript.contains("hidden"))
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertEquals(1, shell.pauses)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(false, visibility.last())
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(2, shell.resumes)
        assertEquals(1, shell.loads)
        assertEquals(1, opens)
        assertEquals(listOf(false, true, false, true), visibility)
        assertTrue(view.lastEvaluatedJavascript.contains("live-key"))
        assertTrue(view.lastEvaluatedJavascript.contains("shown"))
        observer.close()
        assertEquals(2, shell.pauses)
        session.close()
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        assertTrue(view.wasDestroyCalled())
        assertEquals(2, shell.pauses)
    }

    @Test fun onlySuccessfulVisibleDocumentsCanBecomeTheRecentSettingsPage() {
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        var opens = 0
        for (reason in listOf("failed", "closed", "background")) {
            val page = session()
            val web = page.webView
            setViewport(web, 200, 300)
            val observer = page.observePage(owner.lifecycle, "key", {}) { opens++ }
            val client = shadowOf(web).webViewClient
            when (reason) {
                "failed" -> page.fail(R.string.plugin_page_failed)
                "closed" -> page.close()
                else -> owner.lifecycle.currentState = Lifecycle.State.STARTED
            }
            client.onPageFinished(web, page.assets.entryUrl)
            assertEquals(0, opens)
            if (reason == "background") {
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                assertEquals(1, opens)
                client.onPageFinished(web, page.assets.entryUrl)
                assertEquals(1, opens)
            }
            observer.close()
            page.close()
        }
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun rendererExitDropsPendingEventsAndNewPageHasAnIndependentBridge() {
        val old = session()
        old.start()
        val view = shadowOf(old.webView)
        old.postEvent("fs.changed", JsonPrimitive("old-event"))
        val client = view.webViewClient
        assertTrue(client.onRenderProcessGone(old.webView, mockk<RenderProcessGoneDetail>()))
        assertTrue(view.wasDestroyCalled())
        val fresh = session()
        fresh.start()
        old.postEvent("fs.changed", JsonPrimitive("late-event"))
        client.onPageFinished(old.webView, old.assets.entryUrl)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        assertFalse(old.assets.origin == fresh.assets.origin)
        assertFalse(shadowOf(fresh.webView).wasDestroyCalled())
        assertNull(shadowOf(fresh.webView).lastEvaluatedJavascript)
        assertNull(view.lastEvaluatedJavascript)
        assertEquals(listOf(R.string.plugin_page_failed), errors)
        verify(exactly = 1) { WebViewCompat.removeWebMessageListener(old.webView, PluginPageSession.BRIDGE_NAME) }
    }

    @Test fun pendingBackCannotCloseAReopenedOrRevokedPage() {
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        var back: ValueCallback<String>? = null
        val shell = object : WebView(context) {
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                if (resultCallback != null) back = resultCallback
                else super.evaluateJavascript(script, null)
            }
        }
        var active = true
        val session = session(checkContext = { check(active) }, warmView = shell)
        setViewport(shell, 160, 230)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        var closes = 0
        val observer = session.observePage(owner.lifecycle, "key", {}, {})
        shadowOf(shell).webViewClient.onPageFinished(shell, session.assets.entryUrl)
        session.dispatchBack { closes++ }
        val pending = requireNotNull(back)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        pending.onReceiveValue("false")
        assertEquals(0, closes)
        session.dispatchBack { closes++ }
        requireNotNull(back).onReceiveValue("false")
        assertEquals(1, closes)
        session.dispatchBack { closes++ }
        active = false
        requireNotNull(back).onReceiveValue("false")
        assertEquals(1, closes)
        assertEquals(listOf(R.string.plugin_page_reopen), errors)
        assertTrue(shadowOf(shell).wasDestroyCalled())
        observer.close()
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun lifecycleVisibilityEventsCarryTheOwningContextKey() {
        val session = session()
        session.start()
        shadowOf(session.webView).webViewClient.onPageFinished(session.webView, session.assets.entryUrl)

        session.lifecycleChanged(true, "shown", "page-context-1")
        val shown = requireNotNull(shadowOf(session.webView).lastEvaluatedJavascript)
        assertTrue(shown.contains("ui.lifecycle"))
        assertTrue(shown.contains("shown"))
        assertTrue(shown.contains("page-context-1"))
        assertTrue(shown.contains("visible"))

        session.lifecycleChanged(false, "hidden", "page-context-1")
        val hidden = requireNotNull(shadowOf(session.webView).lastEvaluatedJavascript)
        assertTrue(hidden.contains("ui.lifecycle"))
        assertTrue(hidden.contains("hidden"))
        assertTrue(hidden.contains("page-context-1"))
    }

    @Test fun navigationAndEveryNonPackageRequestAreExplicitlyRejected() {
        val session = session()
        val client = shadowOf(session.webView).webViewClient
        assertTrue(client.shouldOverrideUrlLoading(session.webView, request(session.assets.entryUrl)))
        assertTrue(client.shouldOverrideUrlLoading(session.webView, request("https://example.invalid/page")))
        val denied = client.shouldInterceptRequest(session.webView, request("https://example.invalid/remote.js"))
        assertEquals(403, denied?.statusCode)
        assertEquals(403, client.shouldInterceptRequest(session.webView, request("content://storage/item"))?.statusCode)
        assertEquals(403, client.shouldInterceptRequest(session.webView, request("file:///etc/passwd"))?.statusCode)
    }

    private fun setViewport(view: WebView, width: Int, height: Int) {
        // Robolectric 的 WebViewProvider 代理不落实 setFrame，ShadowView 也只登记布局监听器。
        val oldRight = view.right
        val oldBottom = view.bottom
        view.right = width
        view.bottom = height
        assertEquals(width, view.width)
        assertEquals(height, view.height)
        shadowOf(view).onLayoutChangeListeners.toList().forEach {
            it.onLayoutChange(view, 0, 0, width, height, 0, 0, oldRight, oldBottom)
        }
    }

    private fun request(url: String): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = true
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private fun session(checkContext: () -> Unit = {}, warmView: WebView? = null): PluginPageSession {
        val root = temporary.newFolder()
        File(root, "page.html").writeText("<html>Package</html>")
        val hashes = PluginFiles.hashTree(root)
        val hash = PluginFiles.contentHash(hashes)
        val record = PluginRecord("sample.plugin", "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
            installRevision = "revision-one", contentHash = hash, fileHashes = hashes, trustHash = hash)
        val manifest = PluginManifest(1, record.id, LocalizedText.single("Sample"), SemVer(1, 0, 0), "test", "", LocalizedText.single(""), "MIT", "1.0.0")
        val page = PluginPage(record.id, "page", LocalizedText.single("Page"), null, "page.html", "book", root, "1.0.0")
        val capture = PluginCapture(record, manifest, PluginContent(configPage = page), root, {}, {})
        return PluginPageSession(context, capture, page, false, checkContext, { _, _ -> JsonPrimitive("ok") },
            errors::add, warmView = warmView).also { sessions += it }
    }
}
