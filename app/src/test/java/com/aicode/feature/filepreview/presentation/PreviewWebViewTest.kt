package com.aicode.feature.filepreview.presentation

import android.app.Application
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.feature.filepreview.data.PreviewSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowWebView

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class PreviewWebViewTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val source = mockk<PreviewSource>(relaxed = true)
    private val localLinks = mutableListOf<String>()
    private val externalLinks = mutableListOf<String>()
    private val sessions = mutableListOf<PreviewWebSession>()
    private var errors = 0
    private val networkGuard = mockk<ScriptHandler>(relaxed = true)
    private val valid = MutableStateFlow(true)
    private val mainDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
    private val ioDispatcher = StandardTestDispatcher(TestCoroutineScheduler())

    @Before fun supportDocumentStart() {
        Dispatchers.setMain(mainDispatcher)
        mockkStatic(WebViewFeature::class, WebViewCompat::class)
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns true
        every { WebViewCompat.addDocumentStartJavaScript(any(), any(), any()) } returns networkGuard
    }

    private fun session(inline: Boolean = false): PreviewWebSession {
        every { source.entryPath } returns "/root/workspace/site/index.html"
        every { source.valid } returns valid
        every { source.resolve(any(), any()) } answers { "/root/workspace/site/${Uri.decode(firstArg<String>())}" }
        return PreviewWebSession(context, source, source.entryPath, false, false,
            onLocalLink = localLinks::add, onExternalLink = externalLinks::add, onError = { errors++ },
            ioDispatcher = ioDispatcher, inline = inline,
        ).also { sessions += it }
    }

    private fun request(url: String, gesture: Boolean = true, mainFrame: Boolean = true, method: String = "GET", redirect: Boolean = false): WebResourceRequest =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame(): Boolean = mainFrame
            override fun isRedirect(): Boolean = redirect
            override fun hasGesture(): Boolean = gesture
            override fun getMethod(): String = method
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }

    private fun previewLogs(vararg sensitive: String) = ShadowLog.getLogsForTag("HtmlPreview").map { item ->
        val message = requireNotNull(item.msg)
        assertNull(item.throwable)
        sensitive.forEach { assertFalse(it in message) }
        message.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    @After fun cleanup() {
        sessions.forEach { it.close() }
        mainDispatcher.scheduler.runCurrent()
        ioDispatcher.scheduler.runCurrent()
        mainDispatcher.scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        unmockkStatic(WebViewFeature::class, WebViewCompat::class)
        Dispatchers.resetMain()
    }

    @Test fun settingsEnableLocalJavascriptWithoutFilesystemStorageBridgeOrSharedCookies() {
        val session = session()
        session.start()
        val webView = session.webView
        with(webView.settings) {
            assertTrue(javaScriptEnabled)
            assertFalse(javaScriptCanOpenWindowsAutomatically)
            assertTrue(supportMultipleWindows())
            assertFalse(domStorageEnabled)
            assertFalse(databaseEnabled)
            assertFalse(allowFileAccess)
            assertFalse(allowContentAccess)
            assertFalse(allowFileAccessFromFileURLs)
            assertFalse(allowUniversalAccessFromFileURLs)
            assertFalse(blockNetworkLoads)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, mixedContentMode)
            assertEquals(WebSettings.LOAD_NO_CACHE, cacheMode)
            assertTrue(mediaPlaybackRequiresUserGesture)
            assertFalse(saveFormData)
        }
        assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(webView))
        listOf("searchBoxJavaBridge_", "accessibility", "accessibilityTraversal", "Android", "Agent").forEach {
            assertNull(shadowOf(webView).getJavascriptInterface(it))
        }
        assertTrue(shadowOf(webView).createdPorts.isEmpty())
        assertTrue(Uri.parse(session.assets.entryUrl).host!!.endsWith(".invalid"))
    }

    @Test fun documentStartNetworkGuardIsRegisteredBeforeJavascriptOrAnyPageLoads() {
        val session = session()
        val view = session.webView
        var registered = false
        every { WebViewCompat.addDocumentStartJavaScript(view, any(), setOf(session.assets.origin)) } answers {
            assertNull(shadowOf(view).lastLoadedUrl)
            assertFalse(view.settings.javaScriptEnabled)
            assertEquals(PreviewWebSession.NETWORK_GUARD, secondArg<String>())
            registered = true
            networkGuard
        }
        session.start()
        assertTrue(registered)
        assertTrue(view.settings.javaScriptEnabled)
        assertEquals(session.assets.entryUrl, shadowOf(view).lastLoadedUrl)
        session.close()
        verify(exactly = 1) { networkGuard.remove() }
        listOf("RTCPeerConnection", "webkitRTCPeerConnection", "mozRTCPeerConnection", "RTCDataChannel", "WebTransport").forEach {
            assertTrue(PreviewWebSession.NETWORK_GUARD.contains(it))
        }
        assertTrue(PreviewWebSession.NETWORK_GUARD.contains("writable: false, configurable: false"))
    }

    @Test fun mainDocumentLogsDistinguishInlineAndFullscreenSessionsWithoutExposingPaths() {
        every { source.openRead(any()) } answers { "<p>ok</p>".byteInputStream() }
        val ids = listOf("inline", "fullscreen").map { mode ->
            val page = session(inline = mode == "inline")
            val view = page.webView
            val client = shadowOf(view).webViewClient
            val url = page.assets.entryUrl
            page.start()
            client.onPageStarted(view, url, null)
            assertEquals(200, client.shouldInterceptRequest(view, request(url))!!.statusCode)
            val contentHeight = view.contentHeight
            client.onPageCommitVisible(view, url)
            client.onPageFinished(view, url)
            page.close()

            val logs = previewLogs(page.assets.origin, source.entryPath, "index.html").filter { it["mode"] == mode }
            val stages = logs.map { it["stage"] }
            assertTrue(stages.containsAll(listOf("start", "pageStarted", "commitVisible", "finished", "closed")))
            assertEquals("200", logs.single { it["stage"] == "response" }["status"])
            val visible = logs.single { it["stage"] == "commitVisible" }
            assertEquals("true", visible["entry"])
            assertEquals(MATCH_PARENT.toString(), visible["layoutHeight"])
            assertEquals(contentHeight.toString(), visible["contentHeight"])
            assertEquals("true", logs.single { it["stage"] == "finished" }["entry"])
            assertTrue(logs.all { it.getValue("elapsedMs").toLong() >= 0 })
            logs.map { it.getValue("id").toLong() }.distinct().single()
        }
        assertTrue(ids[1] > ids[0])
    }

    @Test fun documentReadFailureKeepsStatusWithoutExceptionText() {
        every { source.openRead(any()) } throws java.io.IOException("private-file-detail")
        val page = session()
        page.start()
        val view = page.webView
        val response = shadowOf(view).webViewClient.shouldInterceptRequest(view, request(page.assets.entryUrl))
        assertEquals(404, response!!.statusCode)
        val failure = previewLogs("private-file-detail", "index.html").single { it["stage"] == "failed" }
        assertEquals("assets", failure["reason"])
        assertEquals("404", failure["code"])
        assertEquals(1, errors)
    }

    @Test fun consoleErrorsAreCountedOnceWithoutPageTextOrLocation() {
        val page = session()
        page.start()
        val chrome = requireNotNull(shadowOf(page.webView).webChromeClient)
        repeat(3) {
            chrome.onConsoleMessage(ConsoleMessage("private-message", page.assets.entryUrl, 7, ConsoleMessage.MessageLevel.ERROR))
        }
        val logs = previewLogs("private-message", page.assets.origin, "index.html")
        assertEquals(1, logs.count { it["stage"] == "consoleError" })
        assertEquals(0, errors)
    }

    @Test fun onlyMainFrameHttpFailureIsLoggedOnceAndLateCompletionIsIgnored() {
        val page = session()
        val view = page.webView
        val client = shadowOf(view).webViewClient
        val url = page.assets.entryUrl + "?q=private-query"
        page.start()
        val subresource = request(url, mainFrame = false)
        val denied = requireNotNull(client.shouldInterceptRequest(view, subresource))
        assertEquals(403, denied.statusCode)
        client.onReceivedHttpError(view, subresource, denied)
        assertTrue(previewLogs().none { it["stage"] == "response" || it["stage"] == "failed" })

        repeat(2) { client.onReceivedHttpError(view, request(url), denied) }
        val logs = previewLogs(page.assets.origin, "private-query")
        val failure = logs.single { it["stage"] == "failed" }
        assertEquals("http", failure["reason"])
        assertEquals("403", failure["code"])
        assertTrue(logs.any { it["stage"] == "closed" })
        assertEquals(1, errors)
        client.onPageFinished(view, page.assets.entryUrl)
        assertTrue(previewLogs().none { it["stage"] == "finished" })
    }

    @Test fun unsupportedOrFailedDocumentStartGuardNeverEnablesJavascriptOrLoadsHtml() {
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns false
        val unsupported = session()
        unsupported.start()
        assertFalse(unsupported.webView.settings.javaScriptEnabled)
        assertNull(shadowOf(unsupported.webView).lastLoadedUrl)
        assertTrue(shadowOf(unsupported.webView).wasDestroyCalled())
        assertEquals(1, errors)
        assertEquals("guardUnsupported", previewLogs().single { it["stage"] == "failed" }["reason"])
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns true
        every { WebViewCompat.addDocumentStartJavaScript(any(), any(), any()) } throws IllegalStateException("Unavailable")
        val failed = session()
        failed.start()
        assertFalse(failed.webView.settings.javaScriptEnabled)
        assertNull(shadowOf(failed.webView).lastLoadedUrl)
        assertEquals(2, errors)
        val failures = previewLogs("Unavailable").filter { it["stage"] == "failed" }
        assertEquals(2, failures.size)
        assertEquals(setOf("guardUnsupported", "guardRegistration"), failures.map { it["reason"] }.toSet())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @OptIn(InternalComposeUiApi::class)
    fun fullscreenPageKeepsViewportHeightAfterComposeMountsIt() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val host = ComposeView(controller.get())
        val view = session().webView
        try {
            host.setContent { AndroidView(factory = { view }, modifier = Modifier.fillMaxSize()) }
            controller.get().setContentView(host)
            mainDispatcher.scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
            host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(620, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, 360, 620)
            (host.getChildAt(0) as ViewRootForTest).measureAndLayoutForTest()
            assertTrue(view.isAttachedToWindow)
            assertEquals(MATCH_PARENT, view.layoutParams.height)
            assertEquals(620, view.measuredHeight)
            assertEquals(620, (view.parent as View).height)
        } finally {
            host.disposeComposition()
            controller.pause().stop().destroy()
        }
    }

    @Test fun inlinePageKeepsItsOwnViewportAndFailsClosedWithoutDocumentStartSupport() {
        val page = session(inline = true)
        page.start()
        val view = page.webView
        assertEquals(MATCH_PARENT, view.layoutParams.height)
        assertFalse(view.settings.useWideViewPort)
        assertFalse(view.settings.allowFileAccess)
        assertFalse(view.settings.allowContentAccess)
        assertNull(shadowOf(view).getJavascriptInterface("Android"))
        assertEquals(page.assets.entryUrl, shadowOf(view).lastLoadedUrl)
        page.close()
        assertTrue(shadowOf(view).wasDestroyCalled())
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns false
        val unsupported = session(inline = true)
        unsupported.start()
        assertNull(shadowOf(unsupported.webView).lastLoadedUrl)
        assertFalse(unsupported.webView.settings.javaScriptEnabled)
        assertTrue(shadowOf(unsupported.webView).wasDestroyCalled())
        assertEquals(1, errors)
    }

    @Test
    @Config(sdk = [28, 35])
    fun removingInlinePageInLayoutDoesNotRestartRootFocusSearch() {
        val root = object : FrameLayout(context) {
            var focusSearches = 0
            override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?): Boolean {
                focusSearches++
                return super.requestFocus(direction, previouslyFocusedRect)
            }
        }
        val input = View(context).apply { isFocusableInTouchMode = true }
        val holder = FrameLayout(context)
        val page = session(inline = true).webView
        val child = View(context).apply { isFocusableInTouchMode = true }
        root.addView(input)
        root.addView(holder)
        holder.addView(page)
        page.addView(child)
        assertTrue(input.requestFocus())
        val pageFocused = page.requestFocus()
        val childFocused = child.requestFocus()
        val beforeRemoval = root.focusSearches

        root.removeViewInLayout(holder)

        assertEquals(beforeRemoval, root.focusSearches)
        assertFalse(pageFocused)
        assertFalse(childFocused)
        assertFalse(page.isFocusable)
        assertFalse(page.isFocusableInTouchMode)
        assertSame(input, root.findFocus())
    }

    @Test
    @Config(sdk = [28, 35])
    fun fullscreenPageStillAllowsNativeInputFocus() {
        val page = session().webView
        val child = View(context).apply { isFocusableInTouchMode = true }
        page.addView(child)
        assertTrue(child.requestFocus())
        assertTrue(child.isFocused)
        assertSame(child, page.focusedChild)
    }

    @Implements(WebView::class)
    class ScrollablePage : ShadowWebView() {
        var offset = 0
        @Implementation fun computeVerticalScrollOffset() = offset
        @Implementation fun computeVerticalScrollRange() = 500
        @Implementation fun computeVerticalScrollExtent() = 200
    }

    @Test
    @Config(shadows = [ScrollablePage::class])
    fun inlinePageHandsVerticalGesturesBackToChatAtBothEdges() {
        val parent = object : FrameLayout(context) {
            var retained: Boolean? = null
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                retained = disallowIntercept
            }
        }
        val view = session(inline = true).webView
        parent.addView(view)
        view.setOnTouchListener { _, _ -> true }
        val page = Shadow.extract<ScrollablePage>(view)
        fun touch(action: Int, y: Float, retained: Boolean) {
            parent.retained = null
            val event = MotionEvent.obtain(0, 10, action, 15f, y, 0)
            try {
                assertTrue(view.dispatchTouchEvent(event))
                assertEquals(retained, parent.retained)
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, 100f, true)
        touch(MotionEvent.ACTION_MOVE, 120f, false)
        touch(MotionEvent.ACTION_MOVE, 100f, true)
        page.offset = 300
        touch(MotionEvent.ACTION_MOVE, 80f, false)
        touch(MotionEvent.ACTION_MOVE, 100f, true)
        touch(MotionEvent.ACTION_UP, 100f, false)
    }

    @Test fun startingMoreThanOnceDoesNotReloadOrResetTheCurrentPage() {
        val session = session()
        session.start()
        val firstLoad = shadowOf(session.webView).lastLoadedUrl
        session.webView.loadUrl(session.assets.entryUrl + "#position")
        session.start()
        assertEquals(session.assets.entryUrl, firstLoad)
        assertEquals(session.assets.entryUrl + "#position", shadowOf(session.webView).lastLoadedUrl)
        session.close()
        assertTrue(shadowOf(session.webView).wasDestroyCalled())
        verify(exactly = 0) { source.close() }
    }

    @Test fun localAndExternalNavigationOnlyInvokeCallbacksForUserMainFrameGestures() {
        val session = session()
        val view = session.webView
        val client = shadowOf(view).webViewClient
        val local = session.assets.entryUrl.substringBeforeLast('/') + "/next.html"
        val external = "https://example.com/page"
        assertTrue(client.shouldOverrideUrlLoading(view, request(local, gesture = false)))
        assertTrue(client.shouldOverrideUrlLoading(view, request(external, gesture = false)))
        assertTrue(client.shouldOverrideUrlLoading(view, request(external, mainFrame = false)))
        assertTrue(client.shouldOverrideUrlLoading(view, request(local, mainFrame = false)))
        assertTrue(localLinks.isEmpty())
        assertTrue(externalLinks.isEmpty())
        assertTrue(client.shouldOverrideUrlLoading(view, request(local)))
        assertTrue(localLinks.isEmpty())
        verify(exactly = 0) { source.checkCurrent() }
        mainDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { source.checkCurrent() }
        ioDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
        mainDispatcher.scheduler.runCurrent()
        assertEquals(listOf("/root/workspace/site/next.html"), localLinks)
        assertTrue(client.shouldOverrideUrlLoading(view, request(external)))
        assertEquals(listOf(external), externalLinks)
        assertEquals(null, shadowOf(view).lastLoadedUrl)
    }

    @Test fun localNavigationIsDiscardedIfTheSessionClosesBeforeMainDelivery() {
        val session = session()
        val view = session.webView
        val local = session.assets.entryUrl.substringBeforeLast('/') + "/next.html"
        assertTrue(shadowOf(view).webViewClient.shouldOverrideUrlLoading(view, request(local)))
        mainDispatcher.scheduler.runCurrent()
        ioDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
        session.close()
        mainDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
        verify(exactly = 0) { source.close() }
    }

    @Test fun invalidatingSourceDiscardsValidatedLinksBeforeMainDelivery() {
        val session = session()
        val view = session.webView
        val local = session.assets.entryUrl.substringBeforeLast('/') + "/next.html"
        assertTrue(shadowOf(view).webViewClient.shouldOverrideUrlLoading(view, request(local)))
        mainDispatcher.scheduler.runCurrent()
        ioDispatcher.scheduler.runCurrent()
        valid.value = false
        mainDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
    }

    @Test fun newerUserNavigationSupersedesPendingValidatedLocalLinks() {
        val session = session()
        val view = session.webView
        val client = shadowOf(view).webViewClient
        val base = session.assets.entryUrl.substringBeforeLast('/') + "/"
        assertTrue(client.shouldOverrideUrlLoading(view, request(base + "first.html")))
        mainDispatcher.scheduler.runCurrent()
        ioDispatcher.scheduler.runCurrent()
        assertTrue(client.shouldOverrideUrlLoading(view, request(base + "second.html")))
        mainDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
        ioDispatcher.scheduler.runCurrent()
        mainDispatcher.scheduler.runCurrent()
        assertEquals(listOf("/root/workspace/site/second.html"), localLinks)
    }

    @Test fun redirectsCannotTriggerLocalOrExternalCallbacksEvenWithGestureFlag() {
        val session = session()
        val view = session.webView
        val client = shadowOf(view).webViewClient
        val local = session.assets.entryUrl.substringBeforeLast('/') + "/next.html"
        assertTrue(client.shouldOverrideUrlLoading(view, request(local, redirect = true)))
        assertTrue(client.shouldOverrideUrlLoading(view, request("https://example.com/page", redirect = true)))
        mainDispatcher.scheduler.runCurrent()
        ioDispatcher.scheduler.runCurrent()
        mainDispatcher.scheduler.runCurrent()
        assertTrue(localLinks.isEmpty())
        assertTrue(externalLinks.isEmpty())
        verify(exactly = 0) { source.checkCurrent() }
    }

    @Test fun anchorsStayLocalButSchemesTokensAndLegacyCallbacksCannotTriggerNavigation() {
        val session = session()
        val view = session.webView
        val client = shadowOf(view).webViewClient
        assertFalse(client.shouldOverrideUrlLoading(view, request(session.assets.entryUrl + "#section", gesture = false)))
        val another = session()
        listOf(
            "javascript:alert(1)", "intent://open#Intent;end", "data:text/html,hello",
            "file:///etc/passwd", "content://files/private", another.assets.entryUrl,
        ).forEach { assertTrue(client.shouldOverrideUrlLoading(view, request(it))) }
        @Suppress("DEPRECATION")
        assertTrue(client.shouldOverrideUrlLoading(view, "https://example.com/page"))
        assertTrue(localLinks.isEmpty())
        assertTrue(externalLinks.isEmpty())
    }

    @Test fun networkRequestsNeverFallBackToWebViewNetwork() {
        val session = session()
        val view = session.webView
        listOf("https://example.com/image.png", "http://example.com/logic.js", "https://localhost/api").forEach {
            val response = shadowOf(view).webViewClient.shouldInterceptRequest(view, request(it, mainFrame = false))
            assertNotNull(response)
            assertEquals(403, response!!.statusCode)
        }
        verify(exactly = 0) { source.openRead(any()) }
    }

    @Test fun windowsPermissionsGeolocationAndFileSelectionAreDenied() {
        val session = session()
        val view = session.webView
        val chrome = requireNotNull(shadowOf(view).webChromeClient)
        assertFalse(chrome.onCreateWindow(view, false, true, null))
        val permission = mockk<PermissionRequest>(relaxed = true)
        chrome.onPermissionRequest(permission)
        verify(exactly = 1) { permission.deny() }
        val location = mockk<GeolocationPermissions.Callback>(relaxed = true)
        chrome.onGeolocationPermissionsShowPrompt("https://example.com", location)
        verify { location.invoke("https://example.com", false, false) }
        val files = mockk<ValueCallback<Array<Uri>>>(relaxed = true)
        assertTrue(chrome.onShowFileChooser(view, files, null))
        verify { files.onReceiveValue(null) }
    }

    @Test fun rendererFailureDestroysItsOwnViewAndSignalsOneError() {
        val session = session()
        val view = session.webView
        val client = shadowOf(view).webViewClient
        val detail = mockk<RenderProcessGoneDetail> { every { didCrash() } returns true }
        assertTrue(client.onRenderProcessGone(view, detail))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors)
        assertTrue(shadowOf(view).wasDestroyCalled())
        session.fail()
        assertEquals(1, errors)
        val failure = previewLogs().single { it["stage"] == "failed" }
        assertEquals("rendererGone", failure["reason"])
        assertEquals("true", failure["crashed"])
        assertEquals(410, session.assets.intercept(session.assets.entryUrl, mainFrame = true).statusCode)
        verify(exactly = 0) { source.close() }
    }
}
