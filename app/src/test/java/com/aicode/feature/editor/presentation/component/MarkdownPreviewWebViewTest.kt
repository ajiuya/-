package com.aicode.feature.editor.presentation.component

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.editor.presentation.MarkdownPreviewViewModel
import com.aicode.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.FileNotFoundException
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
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
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], qualifiers = "w320dp-h640dp", application = Application::class, manifest = Config.NONE,
    shadows = [MarkdownPreviewWebViewTest.TrackingWebView::class]
)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class MarkdownPreviewWebViewTest {
    @Before
    fun setUp() {
        TrackingWebView.instances.clear()
        mockkObject(FileLogger)
        every { FileLogger.v(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test(timeout = 30_000)
    fun firstRendererFailureRebuildsTheSameDocumentAndSecondFailureExitsExactlyOnce() = render(initialDark = true) {
        val first = current()
        val oldClient = shadowOf(first).webViewClient
        assertDocument(first, text, path, dark)
        assertTrue(gone(oldClient, first, crashed = false))
        assertNull(first.parent)
        assertEquals(1, tracking(first).destroyCalls)
        assertTrue(tracking(first).parentsAtDestroy.all { it == null })
        assertTrue(gone(oldClient, first))
        back()
        assertEquals(0, exits)
        pump()

        val second = current()
        assertNotSame(first, second)
        assertDocument(second, text, path, dark)
        assertEquals(2, TrackingWebView.instances.size)
        assertEquals(1, tracking(first).destroyCalls)
        assertTrue(gone(oldClient, first))
        assertTrue(gone(oldClient, second))
        oldClient.onReceivedError(first, request("https://example.invalid/stale"), mockk<WebResourceError>(relaxed = true))
        pump()
        assertSame(second, current())
        assertEquals(0, exits)
        assertEquals(0, tracking(second).destroyCalls)
        assertEquals(0, shadowOf(second).reloadInvocations)
        assertEquals(0, shadowOf(second).goBackInvocations)
        assertNull(shadowOf(second).lastEvaluatedJavascript)

        var latestExits = 0
        onExit = { latestExits++ }
        pump()
        val newClient = shadowOf(second).webViewClient
        assertTrue(gone(newClient, second))
        assertNull(second.parent)
        assertEquals(1, latestExits)
        assertEquals(0, exits)
        assertTrue(gone(newClient, second))
        assertTrue(gone(oldClient, first))
        back()
        text = "Synthetic document after terminal failure"
        path = "~/workspace/other/README.md"
        dark = false
        pump()
        assertEquals(1, latestExits)
        assertEquals(2, TrackingWebView.instances.size)
        coVerify(exactly = 2) { model.buildHtml(any(), any()) }
        visible = false
        pump()
        TrackingWebView.instances.forEach {
            assertEquals(1, it.destroyCalls)
            assertTrue(it.parentsAtDestroy.all { parent -> parent == null })
            assertTrue(it.operationsAfterDestroy.isEmpty())
        }
    }

    @Test(timeout = 30_000)
    fun recoveryUsesLatestInputsAndNeverLoadsAnOldSuspendedBuildIntoEitherInstance() = render {
        val first = current()
        val client = shadowOf(first).webViewClient
        val pending = CompletableDeferred<String>()
        var started = false
        buildHtml = { value, isDark ->
            if (value == "pending synthetic document") {
                started = true
                withContext(NonCancellable) { pending.await() }
            } else html(value, isDark)
        }
        try {
            text = "pending synthetic document"
            path = "~/workspace/pending/README.md"
            pump()
            assertTrue(started)
            assertTrue(gone(client, first))
            text = "Latest synthetic document"
            path = "~/workspace/latest folder/README.md"
            dark = true
            back()
            pump()
            val second = current()
            assertNotSame(first, second)
            assertDocument(second, text, path, true)
            assertEquals(1, tracking(second).loadCalls)
            pending.complete("<html>stale synthetic result</html>")
            pump()
            assertDocument(second, text, path, true)
            assertEquals(1, tracking(first).loadCalls)
            assertEquals(1, tracking(second).loadCalls)
            assertEquals(0, exits)
            assertTrue(tracking(first).operationsAfterDestroy.isEmpty())
            assertEquals(1, tracking(first).destroyCalls)
            assertEquals(0, tracking(second).destroyCalls)
        } finally {
            pending.complete("<html>released synthetic result</html>")
        }
    }

    @Test(timeout = 30_000)
    fun healthyEffectsAndBackNavigationUseTheCurrentViewAndDisposeItOnce() = render {
        val view = current()
        text = "Updated synthetic document"
        path = "~/workspace/updated/README.md"
        dark = true
        pump()
        assertSame(view, current())
        assertDocument(view, text, path, true)
        assertEquals(2, tracking(view).loadCalls)
        assertEquals(0, tracking(view).destroyCalls)
        shadowOf(view).setCanGoBack(true)
        back()
        assertEquals(1, shadowOf(view).goBackInvocations)
        assertEquals(0, exits)
        shadowOf(view).setCanGoBack(false)
        var latestExits = 0
        onExit = { latestExits++ }
        pump()
        back()
        back()
        assertEquals(1, latestExits)
        assertEquals(0, exits)
        visible = false
        pump()
        assertEquals(1, tracking(view).destroyCalls)
        assertNull(view.parent)
        assertTrue(gone(shadowOf(view).webViewClient, view))
        pump()
        assertEquals(1, latestExits)
        assertEquals(1, TrackingWebView.instances.size)
        assertTrue(tracking(view).operationsAfterDestroy.isEmpty())
    }

    @Test(timeout = 30_000)
    fun normalDisposalIgnoresLateCallbacksAndANewPreviewGetsItsOwnRecoveryBudget() = render {
        val first = current()
        val oldClient = shadowOf(first).webViewClient
        visible = false
        pump()
        assertEquals(1, tracking(first).destroyCalls)
        assertNull(first.parent)
        assertTrue(gone(oldClient, first))
        assertEquals(0, exits)
        visible = true
        pump()
        val nextPreview = current()
        assertNotSame(first, nextPreview)
        assertTrue(gone(oldClient, first))
        oldClient.onReceivedError(first, request("https://example.invalid/late"), mockk<WebResourceError>(relaxed = true))
        pump()
        assertSame(nextPreview, current())
        assertEquals(0, exits)
        assertTrue(gone(shadowOf(nextPreview).webViewClient, nextPreview))
        pump()
        val recovered = current()
        assertNotSame(nextPreview, recovered)
        assertDocument(recovered, text, path, dark)
        assertEquals(0, exits)
        visible = false
        pump()
        assertEquals(3, TrackingWebView.instances.size)
        TrackingWebView.instances.forEach {
            assertEquals(1, it.destroyCalls)
            assertTrue(it.parentsAtDestroy.all { parent -> parent == null })
            assertTrue(it.operationsAfterDestroy.isEmpty())
        }
    }

    @Test(timeout = 30_000)
    fun recoveryPreservesLocalAssetSourcesNavigationInterceptionAndRestrictedSettings() = render {
        repeat(2) { attempt ->
            val view = current()
            val client = shadowOf(view).webViewClient
            with(view.settings) {
                assertTrue(javaScriptEnabled)
                assertFalse(allowFileAccess)
                assertFalse(allowContentAccess)
                assertFalse(domStorageEnabled)
                assertTrue(useWideViewPort)
                assertTrue(loadWithOverviewMode)
                assertTrue(builtInZoomControls)
                assertFalse(displayZoomControls)
            }
            val local = "https://appassets.androidplatform.net/local/docs/fixture.txt"
            shadowOf(view).pushEntryToHistory("https://appassets.androidplatform.net/local/docs/README.md")
            assertFalse(client.shouldOverrideUrlLoading(view, request(local)))
            assertFalse(client.shouldOverrideUrlLoading(view, request(view.url + "#synthetic-anchor")))
            listOf("https://example.invalid/away", "file:///synthetic.txt", "content://synthetic/file", "javascript:void(0)")
                .forEach { assertTrue(client.shouldOverrideUrlLoading(view, request(it))) }
            val response = requireNotNull(client.shouldInterceptRequest(view, request(local)))
            assertEquals("text/plain", response.mimeType)
            assertEquals("Synthetic workspace file", response.data.bufferedReader().use { it.readText() })
            val missing = requireNotNull(client.shouldInterceptRequest(view,
                request("https://appassets.androidplatform.net/local/docs/missing.txt")))
            assertEquals(404, missing.statusCode)
            listOf("Android", "Agent", "__browserBridge__").forEach {
                assertNull(shadowOf(view).getJavascriptInterface(it))
            }
            assertNull(shadowOf(activity).nextStartedActivity)
            if (attempt == 0) {
                assertTrue(gone(client, view))
                pump()
            }
        }
        verify(exactly = 2) { files.readBytes("~/workspace/docs/fixture.txt") }
        verify(exactly = 2) { files.readBytes("~/workspace/docs/missing.txt") }
        assertEquals(0, exits)
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        initialDark: Boolean,
        private val advance: () -> Unit
    ) {
        var text by mutableStateOf("# Synthetic preview")
        var path by mutableStateOf("~/workspace/docs/README.md")
        var dark by mutableStateOf(initialDark)
        var visible by mutableStateOf(true)
        var exits = 0
        var onExit by mutableStateOf<() -> Unit>({ exits++ })
        var buildHtml: suspend (String, Boolean) -> String = { value, isDark -> html(value, isDark) }
        val files = mockk<FileAccessProvider> {
            every { parentPath(any()) } answers { firstArg<String>().substringBeforeLast('/') }
            every { readBytes("~/workspace/docs/fixture.txt") } returns "Synthetic workspace file".toByteArray()
            every { readBytes("~/workspace/docs/missing.txt") } throws FileNotFoundException("Synthetic missing file")
        }
        private val source = MarkdownPreviewViewModel(activity.applicationContext, files)
        val model = mockk<MarkdownPreviewViewModel> {
            every { assetLoader } returns source.assetLoader
            every { baseUrl(any()) } answers { source.baseUrl(firstArg()) }
            every { containerPathForUrl(any()) } answers { source.containerPathForUrl(firstArg()) }
        }.also { model ->
            coEvery { model.buildHtml(any(), any()) } coAnswers { buildHtml(firstArg(), secondArg()) }
        }

        @Composable
        fun Content() {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                if (visible) MarkdownPreviewWebView(text, path, onExit, Modifier.fillMaxSize(), model)
            }
        }

        fun pump() = advance()
        fun current(): WebView = webViews(view).single()
        fun back() = activity.onBackPressedDispatcher.onBackPressed()

        fun assertDocument(view: WebView, text: String, path: String, dark: Boolean) {
            val load = requireNotNull(shadowOf(view).lastLoadDataWithBaseURL)
            assertEquals(source.baseUrl(path), load.baseUrl)
            assertEquals(html(text, dark), load.data)
            assertEquals("text/html", load.mimeType)
            assertEquals("utf-8", load.encoding)
            assertNull(load.historyUrl)
            assertEquals(if (dark) 0xFF0D1117.toInt() else 0xFFFFFFFF.toInt(), shadowOf(view).backgroundColor)
            val themedContext = view.context as ContextThemeWrapper
            assertEquals(
                if (dark) R.style.Theme_AICode_WebView_Dark else R.style.Theme_AICode_WebView,
                shadowOf(themedContext).callGetThemeResId().toInt()
            )
            val themeValue = TypedValue()
            val hasLightTheme = themedContext.theme.resolveAttribute(android.R.attr.isLightTheme, themeValue, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                assertTrue(hasLightTheme)
                assertEquals(if (dark) 0 else 1, themeValue.data)
            } else {
                assertFalse(hasLightTheme)
            }
        }
    }

    private fun render(initialDark: Boolean = false, inspect: Ui.() -> Unit) = runTest(timeout = 25.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        var frame = 0L
        val ui = Ui(activity, view, initialDark) {
            repeat(16) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                testScheduler.advanceTimeBy(16)
                Snapshot.sendApplyNotifications()
                runCurrent()
                view.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                findRoot(view)?.measureAndLayoutForTest()
                if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
                runCurrent()
            }
        }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) { ui.Content() }
            }
            activity.setContentView(view)
            ui.pump()
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    @Implements(WebView::class)
    class TrackingWebView : ShadowWebView() {
        @RealObject
        private lateinit var view: WebView
        var destroyCalls = 0
        var loadCalls = 0
        val parentsAtDestroy = mutableListOf<ViewParent?>()
        val operationsAfterDestroy = mutableListOf<String>()

        init { instances += this }

        private fun record(operation: String) {
            if (destroyCalls > 0) operationsAfterDestroy += operation
        }

        @Implementation
        public override fun destroy() {
            destroyCalls++
            parentsAtDestroy += view.parent
            super.destroy()
        }

        @Implementation
        public override fun loadDataWithBaseURL(baseUrl: String?, data: String?, mimeType: String?, encoding: String?, historyUrl: String?) {
            record("loadDataWithBaseURL")
            loadCalls++
            super.loadDataWithBaseURL(baseUrl, data, mimeType, encoding, historyUrl)
        }

        @Implementation
        public override fun setBackgroundColor(color: Int) {
            record("setBackgroundColor")
            super.setBackgroundColor(color)
        }

        @Implementation
        public override fun canGoBack(): Boolean {
            record("canGoBack")
            return super.canGoBack()
        }

        @Implementation
        public override fun goBack() {
            record("goBack")
            super.goBack()
        }

        companion object {
            val instances = mutableListOf<TrackingWebView>()
        }
    }

    companion object {
        private fun html(text: String, dark: Boolean) = "<html data-dark='$dark'><body>$text</body></html>"
        private fun tracking(view: WebView) = shadowOf(view) as TrackingWebView
        private fun gone(client: WebViewClient, view: WebView, crashed: Boolean = true) =
            client.onRenderProcessGone(view, object : RenderProcessGoneDetail() {
                override fun didCrash() = crashed
                override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
            })
        private fun request(url: String): WebResourceRequest = object : WebResourceRequest {
            override fun getUrl() = Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = mutableMapOf<String, String>()
        }
        private fun webViews(view: View): List<WebView> = when (view) {
            is WebView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { webViews(view.getChildAt(it)) }
            else -> emptyList()
        }
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
