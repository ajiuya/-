package com.aicode.feature.agent.domain.tool.browser

import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.WebViewFeature
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonPrimitive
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserLifecycleTest {
    private lateinit var manager: BrowserManager
    private val workspace = BrowserWorkspaceState().apply { activate(null, Any()) }
    private lateinit var context: Context
    private lateinit var files: FileAccessProvider
    private lateinit var scope: CoroutineScope
    private val parents = IdentityHashMap<View, ViewGroup>()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun prepare() {
        assertSame(Looper.getMainLooper(), Looper.myLooper())
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        mockkStatic(WebViewFeature::class)
        every { WebViewFeature.isFeatureSupported(any()) } returns false
        context = ApplicationProvider.getApplicationContext()
        files = mockk(relaxed = true)
        manager = BrowserManager(context, mockk(), workspace)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @After
    fun cleanup() {
        scope.cancel()
        main.idle()
        manager.destroy()
        main.idle()
        unmockkStatic(WebViewFeature::class)
        unmockkObject(FileLogger)
    }

    @Test
    @Config(shadows = [ConstructionRaceWebView::class])
    fun revocationInsideWebViewConstructionDisposesTheUnpublishedViewWithoutBreakingPanelAttach() {
        assertConstructionRace(attachBeforeActivation = false)
    }

    @Test
    @Config(shadows = [ConstructionRaceWebView::class])
    fun revocationInsideAutomaticBlankTabConstructionKeepsTheTokenObserverAliveForTheNextGeneration() {
        assertConstructionRace(attachBeforeActivation = true)
    }

    private fun assertConstructionRace(attachBeforeActivation: Boolean) {
        val container = FrameLayout(context)
        if (attachBeforeActivation) {
            workspace.invalidate()
            scope.async { workspace.drainAndClear() }
            main.idle()
            manager.attachContainerView(container)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = mutableListOf<WebView>()
        ConstructionRaceWebView.onConstruct = { view ->
            created += view
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val revocation = Thread {
            try {
                check(entered.await(5, TimeUnit.SECONDS))
                workspace.invalidate()
            } finally { release.countDown() }
        }.apply { start() }
        try {
            if (attachBeforeActivation) {
                val activation = Thread { workspace.activate(null, Any()) }.apply { start() }
                activation.join(5_000)
                assertFalse(activation.isAlive)
                main.idle()
            } else {
                manager.attachContainerView(container)
            }
            revocation.join(5_000)
            assertFalse(revocation.isAlive)
            main.idle()
            assertEquals(1, created.size)
            assertTrue(shadowOf(created.single()).wasDestroyCalled())
            assertSame(container, field("containerView"))
            assertTrue(holders().isEmpty())
            assertTrue(manager.state.value.tabs.isEmpty())
            val next = scope.async {
                workspace.drainAndClear()
                workspace.activate(null, Any())
            }
            main.idle()
            assertTrue(next.isCompleted)
            assertEquals(1, manager.state.value.tabs.size)
            assertEquals(1, container.childCount)
            assertFalse(shadowOf(container.getChildAt(0) as WebView).wasDestroyCalled())
        } finally {
            ConstructionRaceWebView.onConstruct = null
            release.countDown()
            revocation.join(5_000)
        }
    }

    @Implements(WebView::class)
    class ConstructionRaceWebView : ShadowWebView() {
        @RealObject lateinit var view: WebView

        @Implementation
        override fun ensureProviderCreated() {
            super.ensureProviderCreated()
            val callback = onConstruct
            onConstruct = null
            callback?.invoke(view)
        }

        companion object {
            var onConstruct: ((WebView) -> Unit)? = null
        }
    }

    @Test
    fun mountedTabsAreReplacedAfterSameNameRoundTripAndDelayedNightModeClicksCannotToggleTheReplacement() {
        val first = WorkspaceRef.nativeLocal("local", "/first/same")
        val second = WorkspaceRef.nativeLocal("local", "/second/same")
        val panel = FrameLayout(context)
        fun switchTo(ref: WorkspaceRef) {
            val switch = scope.async {
                workspace.invalidate()
                workspace.drainAndClear()
                workspace.activate(ref, Any())
            }
            main.idle()
            switch.getCompleted()
        }
        switchTo(first)
        manager.attachContainerView(panel)
        val original = manager.state.value
        val originalView = panel.getChildAt(0)
        val configured = scope.async {
            manager.withWorkspace(original.workspaceToken) {
                manager.setUserAgent(BrowserUserAgentPreset.DESKTOP_PC, reloadCurrent = false)
                manager.toggleNightMode()
            }
        }
        main.idle()
        configured.getCompleted()
        assertTrue(manager.state.value.nightMode)
        switchTo(second)
        switchTo(first)
        val replacement = manager.state.value
        assertEquals(first, replacement.workspaceToken?.workspaceRef)
        assertNotSame(original.workspaceToken, replacement.workspaceToken)
        assertNotSame(originalView, panel.getChildAt(0))
        assertEquals(1, replacement.tabs.size)
        assertEquals("", replacement.url)
        assertTrue(replacement.nightMode)
        assertEquals(BrowserUserAgentPreset.DESKTOP_PC, replacement.userAgentPreset)
        val delayed = scope.async {
            runCatching { manager.withWorkspace(original.workspaceToken) { manager.toggleNightMode() } }
        }
        val unbound = scope.async { runCatching { manager.toggleNightMode() } }
        main.idle()
        assertTrue(delayed.getCompleted().exceptionOrNull() is StaleBrowserWorkspaceException)
        assertTrue(unbound.getCompleted().exceptionOrNull() is StaleBrowserWorkspaceException)
        assertEquals(replacement, manager.state.value)
    }

    @Test
    fun automationCreatedTabOutlivesItsOperationButNeitherTheOldExecutionNorARevokedGenerationCanReuseIt() {
        val panel = FrameLayout(context)
        manager.attachContainerView(panel)
        val published = requireNotNull(workspace.token.value)
        val owner = Job()
        val bound = workspace.bind(published, WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "automation", files, null, null, cancellationJob = owner) {})
        val created = scope.async { manager.withAutomation(bound) { manager.newTab() } }
        main.idle()
        val id = created.getCompleted()
        val view = panel.getChildAt(0) as WebView
        val current = holders().single { holderField(it, "id") == id }
        assertSame(published, holderField(current, "workspaceToken"))
        val pending = scope.async { manager.withAutomation(bound) { manager.navigate("https://example.invalid/agent", id) } }
        main.idle()
        assertTrue(pending.isActive)
        assertEquals("https://example.invalid/agent", shadowOf(view).lastLoadedUrl)
        owner.cancel()
        main.idle()
        assertTrue(pending.isCancelled)
        assertNull(holderField(current, "loadDeferred"))
        assertEquals(0, field("activeAutomationCount"))
        assertFalse(workspace.isCurrent(bound))
        assertTrue(workspace.isCurrent(published))
        val rejected = scope.async {
            runCatching { manager.withAutomation(bound) { manager.closeTab(id) } }
        }
        val loading = scope.async { manager.withWorkspace(published) { manager.navigate("https://example.invalid/ui", id) } }
        main.idle()
        assertTrue(rejected.getCompleted().exceptionOrNull() is StaleBrowserWorkspaceException)
        assertEquals("https://example.invalid/ui", shadowOf(view).lastLoadedUrl)
        assertTrue(loading.isActive)
        assertEquals(id, manager.state.value.activeTabId)
        val cleanup = scope.async {
            workspace.invalidate()
            workspace.drainAndClear()
            workspace.activate(null, Any())
        }
        main.idle()
        cleanup.getCompleted()
        assertTrue(loading.isCancelled)
        assertTrue(shadowOf(view).wasDestroyCalled())
        assertNotSame(view, panel.getChildAt(0))
        assertEquals(1, manager.state.value.tabs.size)
        assertFalse(manager.state.value.tabs.any { it.id == id })
        assertEquals("", manager.state.value.url)
    }

    @Test
    fun sameTextPromptReplacementRejectsTheOldResponseAndTimeoutWithoutConsumingTheNewPrompt() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val panel = trackHost(mockk<FrameLayout>(relaxed = true))
        every { panel.context } returns context
        manager.attachContainerView(panel)
        val first = mockk<JsPromptResult>(relaxed = true)
        val second = mockk<JsPromptResult>(relaxed = true)
        assertTrue(tab.chrome.onJsPrompt(tab.view, "about:blank", "same", "default", first))
        val rendered = manager.state.value
        val old = requireNotNull(rendered.pendingDialog)
        val timeout = tab.field("dialogTimeout") as Runnable
        val release = CompletableDeferred<Unit>()
        val delayed = scope.async {
            manager.withWorkspace(rendered.workspaceToken) {
                release.await()
                manager.resolveDialogFromUi(true, "old reply", rendered.activeTabId, old)
            }
        }
        assertTrue(tab.chrome.onJsPrompt(tab.view, "about:blank", "same", "default", second))
        val current = requireNotNull(manager.state.value.pendingDialog)
        assertNotSame(old, current)
        assertSame(tab.field("pendingDialog"), current)
        val currentTimeout = tab.field("dialogTimeout")
        timeout.run()
        release.complete(Unit)
        main.idle()
        assertEquals("""{"handled":false,"reason":"no-dialog"}""", delayed.getCompleted())
        assertSame(currentTimeout, tab.field("dialogTimeout"))
        assertSame(current, manager.state.value.pendingDialog)
        verify(exactly = 0) { second.cancel(); second.confirm(any<String>()) }
        val accepted = scope.async {
            manager.withWorkspace(rendered.workspaceToken) {
                manager.resolveDialogFromUi(true, "new reply", rendered.activeTabId, current)
            }
        }
        main.idle()
        assertTrue(accepted.getCompleted().contains("\"handled\":true"))
        verify(exactly = 1) { second.confirm("new reply") }
        assertNull(manager.state.value.pendingDialog)
        assertNull(tab.field("dialogTimeout"))
    }

    @Test
    fun tabSwitchNeverRedirectsUiReplyAndAutomationStillDefersToTheVisiblePanel() {
        val original = addTab("first")
        val other = addTab("second")
        field("activeTabId", original.id)
        val panel = trackHost(mockk<FrameLayout>(relaxed = true))
        every { panel.context } returns context
        manager.attachContainerView(panel)
        val firstResult = mockk<JsResult>(relaxed = true)
        val otherResult = mockk<JsResult>(relaxed = true)
        original.chrome.onJsConfirm(original.view, "about:blank", "same", firstResult)
        val rendered = manager.state.value
        val dialog = requireNotNull(rendered.pendingDialog)
        other.chrome.onJsConfirm(other.view, "about:blank", "same", otherResult)
        val switched = scope.async { manager.selectTab(other.id) }
        val reply = scope.async {
            manager.withWorkspace(rendered.workspaceToken) {
                manager.resolveDialogFromUi(true, null, rendered.activeTabId, dialog)
            }
        }
        main.idle()
        assertTrue(switched.getCompleted())
        assertTrue(reply.getCompleted().contains("\"handled\":true"))
        assertNull(original.field("pendingDialog"))
        assertSame(other.field("pendingDialog"), requireNotNull(manager.state.value.pendingDialog))
        assertEquals(other.id, manager.state.value.activeTabId)
        val automation = scope.async { manager.resolveDialog(false, null, other.id) }
        main.idle()
        assertEquals("""{"handled":false,"reason":"awaiting-ui"}""", automation.getCompleted())
        verify(exactly = 1) { firstResult.confirm() }
        verify(exactly = 0) { otherResult.cancel(); otherResult.confirm() }
        manager.detachContainerView(panel)
        val hidden = scope.async { manager.resolveDialog(false, null, other.id) }
        main.idle()
        assertTrue(hidden.getCompleted().contains("\"handled\":true"))
        verify(exactly = 1) { otherResult.cancel() }
    }

    @Test
    fun backgroundPauseWaitsFiveSecondsAndForegroundKeepsOnlyTheCurrentTabAwake() {
        val current = addTab("current")
        val other = addTab("other")
        field("activeTabId", current.id)
        val host = host()
        manager.attachHiddenHost(host)
        assertSame(host, parents[current.view])
        assertTrue(other.field("paused") as Boolean)
        clearMocks(current.view, other.view, answers = false)

        manager.setAppForeground(false, host)
        main.idleFor(4_999, TimeUnit.MILLISECONDS)
        verify(exactly = 0) { current.view.onPause() }
        assertSame(host, parents[current.view])
        main.idleFor(1, TimeUnit.MILLISECONDS)
        assertNull(parents[current.view])
        verify(exactly = 1) { current.view.onPause(); current.view.setLayerType(View.LAYER_TYPE_NONE, null) }

        manager.setAppForeground(true, host)
        assertSame(host, parents[current.view])
        verify(exactly = 1) { current.view.onResume(); current.view.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        verify(exactly = 0) { other.view.onResume() }
        assertEquals(0, field("activeAutomationCount"))
    }

    @Test
    fun anAttachedBrowserContainerPausesAfterHomeAndReattachesOnForegroundWhileActionsStayAwake() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val host = host()
        val container = trackHost(mockk<FrameLayout>(relaxed = true))
        every { container.context } returns context
        manager.attachHiddenHost(host)
        manager.attachContainerView(container)
        assertSame(container, parents[tab.view])
        clearMocks(tab.view, answers = false)
        manager.setAppForeground(false, host)
        main.idleFor(4_999, TimeUnit.MILLISECONDS)
        verify(exactly = 0) { tab.view.onPause() }
        main.idleFor(1, TimeUnit.MILLISECONDS)
        assertNull(parents[tab.view])
        verify(exactly = 1) { tab.view.onPause(); tab.view.setLayerType(View.LAYER_TYPE_NONE, null) }
        manager.setAppForeground(true, host)
        assertSame(container, parents[tab.view])
        verify(exactly = 1) { tab.view.onResume(); tab.view.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        manager.setAppForeground(false, host)
        val action = scope.async { manager.withAutomation { awaitCancellation() } }
        main.idle()
        main.idleFor(5_001, TimeUnit.MILLISECONDS)
        assertSame(container, parents[tab.view])
        verify(exactly = 1) { tab.view.onPause() }
        action.cancel()
        main.idle()
        main.idleFor(5_000, TimeUnit.MILLISECONDS)
        assertNull(parents[tab.view])
        verify(exactly = 2) { tab.view.onPause() }
        manager.setAppForeground(true, host)
        assertSame(container, parents[tab.view])
    }

    @Test
    fun overlappingActionsKeepAnExplicitNonActiveTabAwakeUntilBothFinishOrCancel() {
        val current = addTab("current")
        val target = addTab("target")
        val unrelated = addTab("unrelated")
        field("activeTabId", current.id)
        val host = host()
        manager.attachHiddenHost(host)
        manager.setAppForeground(false, host)
        main.idleFor(5_000, TimeUnit.MILLISECONDS)
        val stalePause = field("pendingOffscreenPause")
        assertNull(stalePause)
        clearMocks(current.view, target.view, unrelated.view, answers = false)

        val first = scope.async { manager.withAutomation { manager.wait("domStable", 30_000, target.id) } }
        main.idle()
        val firstId = target.lifetime.pendingJsCalls.keys.single()
        val second = scope.async { manager.withAutomation { manager.wait("domStable", 30_000, target.id) } }
        main.idle()
        assertEquals(2, field("activeAutomationCount"))
        assertEquals(2, targetCount(target))
        assertEquals(current.id, field("activeTabId"))
        assertSame(host, parents[current.view])
        assertSame(host, parents[target.view])
        main.idleFor(5_001, TimeUnit.MILLISECONDS)
        verify(exactly = 0) { target.view.onPause(); unrelated.view.onResume() }
        target.bridge.resolve(firstId, "true")
        main.idle()
        assertTrue(first.getCompleted())
        assertEquals(1, field("activeAutomationCount"))
        assertEquals(1, targetCount(target))
        manager.attachHiddenHost(host)
        assertSame(host, parents[target.view])
        verify(exactly = 0) { target.view.onPause() }
        second.cancel()
        main.idle()
        assertTrue(second.isCancelled)
        assertEquals(0, field("activeAutomationCount"))
        assertEquals(0, targetCount(target))
        assertTrue(target.lifetime.pendingJsCalls.isEmpty())
        main.idleFor(4_999, TimeUnit.MILLISECONDS)
        verify(exactly = 0) { target.view.onPause() }
        main.idleFor(1, TimeUnit.MILLISECONDS)
        verify(exactly = 1) { target.view.onPause() }
    }

    @Test
    fun aNewActionFailureAndCancellationReleaseTheCountAndRevokeTheOldPauseRunnable() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val host = host()
        manager.attachHiddenHost(host)
        manager.setAppForeground(false, host)
        val oldPause = field("pendingOffscreenPause") as Runnable
        val action = scope.async {
            manager.withAutomation {
                assertEquals(1, field("activeAutomationCount"))
                awaitCancellation()
            }
        }
        main.idle()
        oldPause.run()
        assertFalse(tab.field("paused") as Boolean)
        action.cancel()
        main.idle()
        assertEquals(0, field("activeAutomationCount"))
        assertNotSame(oldPause, field("pendingOffscreenPause"))
        val failed = scope.async {
            runCatching { manager.withAutomation<Unit> { throw IllegalArgumentException("synthetic action failure") } }
        }
        main.idle()
        assertEquals("synthetic action failure", failed.getCompleted().exceptionOrNull()?.message)
        assertEquals(0, field("activeAutomationCount"))
        main.idleFor(5_000, TimeUnit.MILLISECONDS)
        assertTrue(tab.field("paused") as Boolean)
    }

    @Test
    fun oldActivityForegroundAndDetachCallbacksCannotChangeTheReplacementHost() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val old = host()
        manager.attachHiddenHost(old)
        manager.setAppForeground(false, old)
        val oldPause = field("pendingOffscreenPause") as Runnable
        val fresh = host()
        manager.attachHiddenHost(fresh)
        manager.setAppForeground(true, fresh)
        manager.setAppForeground(false, old)
        manager.detachHiddenHost(old)
        oldPause.run()
        main.idleFor(5_001, TimeUnit.MILLISECONDS)
        assertSame(fresh, field("hiddenHost"))
        assertSame(fresh, parents[tab.view])
        assertEquals(true, field("appForeground"))
        assertNull(field("pendingOffscreenPause"))
        manager.detachHiddenHost(fresh)
        assertNull(field("hiddenHost"))
        assertNull(parents[tab.view])
    }

    @Test
    fun destroyRevokesScheduledPausesAndActiveActionFinallyDoesNotLeaveAPauseOrCount() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val host = host()
        manager.attachHiddenHost(host)
        manager.setAppForeground(false, host)
        val oldPause = field("pendingOffscreenPause") as Runnable
        val action = scope.async { manager.withAutomation { manager.wait("domStable", 30_000, tab.id) } }
        main.idle()
        manager.destroy()
        main.idle()
        oldPause.run()
        assertTrue(action.isCancelled)
        assertEquals(0, field("activeAutomationCount"))
        assertNull(field("pendingOffscreenPause"))
        assertNull(field("hiddenHost"))
        verify(exactly = 0) { tab.view.onPause() }
        verify(exactly = 1) { tab.view.destroy() }
    }

    @Test
    fun formalToolWithoutAHostIsNotReadyAndDoesNotCreateATabOrReportSuccess() {
        val tool = BrowserTool(manager, files, context)
        val execution = com.aicode.feature.workspace.domain.WorkspaceExecutionContext(
            com.aicode.feature.settings.data.repository.ExecutionMode.LOCAL_PROOT, "lifecycle", files, null, null) {}
        val token = workspace.bind(execution)
        val result = scope.async { tool.executeWithContext(mapOf("action" to JsonPrimitive("listTabs")),
            com.aicode.feature.agent.domain.model.AgentContext(null, null, "/work", null, browserWorkspaceToken = token)) }
        main.idle()
        assertEquals(ToolResult.Error("Browser host is not ready", "BROWSER_NOT_READY"), result.getCompleted())
        assertEquals(0, field("activeAutomationCount"))
        assertTrue(holders().isEmpty())
        assertNull(field("pendingOffscreenPause"))
        verify(exactly = 0) { files.writeBytes(any(), any(), any()) }
    }

    @Test
    fun detachingTheOnlyHostBeforeAnActionReturnsCannotProduceSuccess() {
        val tab = addTab("current")
        field("activeTabId", tab.id)
        val host = host()
        manager.attachHiddenHost(host)
        val result = scope.async {
            runCatching { manager.withAutomation { manager.detachHiddenHost(host); "unexpected success" } }
        }
        main.idle()
        val failure = result.getCompleted().exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Browser host is not ready", failure?.message)
        assertEquals(0, field("activeAutomationCount"))
    }

    @Test
    fun rendererExitCancelsOldWorkAndCreatesANewLifetimeBridgeAndViewWithoutReplaying() {
        val old = addTab("current")
        old.field("url", "about:blank#restore")
        field("activeTabId", old.id)
        val reload = scope.async { runCatching { manager.reload(old.id) } }
        main.idle()
        val wait = scope.async { runCatching { manager.wait("domStable", 30_000, old.id) } }
        val js = scope.async { runCatching { manager.evaluateJavaScript("Promise.resolve(1)", old.id) } }
        val callback = scope.async { runCatching { manager.getViewportInfo(old.id) } }
        val screenshot = scope.async { runCatching { manager.screenshot(old.id) } }
        main.idle()
        val lateCallback = old.callbacks.single()
        val result = mockk<JsResult>(relaxed = true)
        old.chrome.onJsConfirm(old.view, "about:blank", "synthetic dialog", result)
        val collision = CompletableDeferred<String>()
        old.lifetime.pendingJsCalls["same-call"] = collision
        val pendingDialog = old.field("dialogTimeout") as Runnable

        assertTrue(old.client.onRenderProcessGone(old.view, null))
        main.idle()
        assertRendererFailure(reload)
        assertRendererFailure(wait)
        assertRendererFailure(js)
        assertRendererFailure(callback)
        assertRendererFailure(screenshot)
        assertTrue(collision.isCancelled)
        assertTrue(old.lifetime.destroyed)
        assertTrue(old.lifetime.pendingJsCalls.isEmpty())
        assertNull(old.field("dialogTimeout"))
        assertNull(old.field("loadDeferred"))
        assertTrue((old.field("domWaits") as Set<*>).isEmpty())
        verify(exactly = 1) { old.view.destroy(); old.view.removeJavascriptInterface("__browserBridge__"); result.cancel() }

        val fresh = holders().single()
        val view = holderField(fresh, "webView") as WebView
        val lifetime = holderField(fresh, "lifetime") as BrowserDocumentLifetime
        val bridge = shadowOf(view).getJavascriptInterface("__browserBridge__") as BrowserManager.BrowserJsBridge
        assertNotSame(old.holder, fresh)
        assertNotSame(old.view, view)
        assertNotSame(old.lifetime, lifetime)
        assertNotSame(old.bridge, bridge)
        assertEquals("about:blank#restore", manager.getUrl(old.id))
        assertFalse(lifetime.destroyed)
        assertNull(shadowOf(view).lastLoadedUrl)
        val freshCall = CompletableDeferred<String>()
        lifetime.pendingJsCalls["same-call"] = freshCall
        old.bridge.resolve("same-call", "stale")
        old.bridge.reject("same-call", "stale rejection")
        lateCallback.onReceiveValue("stale callback")
        old.client.onPageStarted(old.view, "about:blank#stale", null)
        old.client.onRenderProcessGone(old.view, null)
        pendingDialog.run()
        main.idle()
        assertSame(fresh, holders().single())
        assertFalse(freshCall.isCompleted)
        assertFalse(lifetime.destroyed)
        assertEquals("about:blank#restore", manager.getUrl(old.id))
        bridge.resolve("same-call", "fresh")
        main.idle()
        assertEquals("fresh", freshCall.getCompleted())
        verify(exactly = 1) { old.view.destroy(); result.cancel() }

        val refresh = scope.async { manager.reload(old.id) }
        main.idle()
        assertEquals("about:blank#restore", shadowOf(view).lastLoadedUrl)
        refresh.cancel()
        main.idle()
    }

    @Test
    fun anActionCannotContinueOnTheReplacementOrReturnSuccessAfterItsRendererExited() {
        val old = addTab("current")
        field("activeTabId", old.id)
        val host = host()
        manager.attachHiddenHost(host)
        val action = scope.async {
            runCatching {
                manager.withAutomation {
                    manager.getConsoleLogs(null, false, old.id)
                    old.client.onRenderProcessGone(old.view, null)
                    try {
                        manager.evaluateJavaScript("'old tool script'", old.id)
                        org.junit.Assert.fail("An old action must not execute on the replacement")
                    } catch (_: BrowserRenderProcessGoneException) {
                        assertEquals(1, field("activeAutomationCount"))
                    }
                    "unexpected success"
                }
            }
        }
        main.idle()
        assertRendererFailure(action)
        val lifetime = holderField(holders().single(), "lifetime") as BrowserDocumentLifetime
        assertTrue(lifetime.pendingJsCalls.isEmpty())
        assertEquals(0, field("activeAutomationCount"))
        verify(exactly = 0) { old.view.evaluateJavascript(any(), any()) }
    }

    @Test
    fun rendererExitBeforePageStartPreservesTheRequestedTargetWithoutLoadingItAgain() {
        val old = addTab("current")
        field("activeTabId", old.id)
        val request = "synthetic.example.test/requested"
        val target = "https://$request"
        val navigation = scope.async { runCatching { manager.navigate(request, old.id) } }
        main.idle()
        verify(exactly = 1) { old.view.loadUrl(target) }
        old.client.onRenderProcessGone(old.view, null)
        main.idle()
        assertRendererFailure(navigation)
        verify(exactly = 0) { old.view.loadUrl("http://$request") }
        assertEquals(target, manager.getUrl(old.id))
        val freshView = holderField(holders().single(), "webView") as WebView
        assertNull(shadowOf(freshView).lastLoadedUrl)
        old.client.onPageStarted(old.view, "about:blank#late", null)
        assertEquals(target, manager.getUrl(old.id))
    }

    @Test
    fun manualSameDocumentHistorySurvivesRendererExitUntilAnExplicitReload() {
        val old = addTab("current")
        field("activeTabId", old.id)
        val generation = old.lifetime.generation
        val pending = CompletableDeferred<String>()
        old.lifetime.pendingJsCalls["history-call"] = pending
        val route = "about:blank#manual-spa"
        old.client.doUpdateVisitedHistory(old.view, route, false)
        assertEquals(route, manager.getUrl(old.id))
        assertEquals(generation, old.lifetime.generation)
        assertFalse(pending.isCompleted)
        verify(exactly = 0) { old.view.loadUrl(any<String>()); old.view.evaluateJavascript(any(), any()) }
        old.client.onRenderProcessGone(old.view, null)
        main.idle()
        val view = holderField(holders().single(), "webView") as WebView
        assertTrue(pending.isCancelled)
        assertEquals(route, manager.getUrl(old.id))
        assertNull(shadowOf(view).lastLoadedUrl)
        old.client.doUpdateVisitedHistory(old.view, "about:blank#stale-history", false)
        assertEquals(route, manager.getUrl(old.id))
        val reload = scope.async { manager.reload(old.id) }
        main.idle()
        assertEquals(route, shadowOf(view).lastLoadedUrl)
        reload.cancel()
        main.idle()
    }

    private fun assertRendererFailure(result: Deferred<out Result<*>>) {
        assertTrue(result.getCompleted().exceptionOrNull() is BrowserRenderProcessGoneException)
    }

    private fun host(): ViewGroup = trackHost(mockk<ViewGroup>(relaxed = true))

    private fun <T : ViewGroup> trackHost(host: T): T = host.also { host ->
        every { host.addView(any<View>(), any<ViewGroup.LayoutParams>()) } answers {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            parents[firstArg()] = host
        }
        every { host.removeView(any()) } answers {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            parents.remove(firstArg())
            Unit
        }
        every { host.removeAllViews() } answers {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            parents.entries.removeAll { it.value === host }
            Unit
        }
    }

    private fun addTab(id: String): FakeTab {
        val view = mockk<WebView>(relaxed = true) {
            every { width } returns 412
            every { height } returns 915
            every { progress } returns 100
            every { url } returns "about:blank"
            every { layerType } returns View.LAYER_TYPE_HARDWARE
            every { settings } returns mockk(relaxed = true) {
                every { userAgentString } returns "synthetic-lifecycle-test"
            }
        }
        every { view.parent } answers { parents[view] }
        every { view.onResume() } answers { assertSame(Looper.getMainLooper(), Looper.myLooper()) }
        every { view.onPause() } answers { assertSame(Looper.getMainLooper(), Looper.myLooper()) }
        val type = BrowserManager::class.java.declaredClasses.single { it.simpleName == "TabHolder" }
        val holder = type.declaredConstructors.single { it.parameterCount == 16 }.apply { isAccessible = true }
            .newInstance(id, view, mockk<ContextThemeWrapper>(relaxed = true), mockk<MutableContextWrapper>(relaxed = true), requireNotNull(workspace.token.value),
                "about:blank", "", false, null, false, ArrayDeque<BrowserConsoleEntry>(), null, null, null,
                ConcurrentHashMap<String, CompletableDeferred<String>>(), null)
        holders().add(holder)
        val client = slot<WebViewClient>()
        val chrome = slot<WebChromeClient>()
        val bridge = slot<BrowserManager.BrowserJsBridge>()
        every { view.webViewClient = capture(client) } returns Unit
        every { view.webChromeClient = capture(chrome) } returns Unit
        every { view.addJavascriptInterface(capture(bridge), "__browserBridge__") } returns Unit
        val fake = FakeTab(id, view, holder)
        every { view.evaluateJavascript(any(), any()) } answers {
            secondArg<ValueCallback<String>?>()?.let(fake.callbacks::add)
        }
        BrowserManager::class.java.getDeclaredMethod("configureWebView", type).apply { isAccessible = true }.invoke(manager, holder)
        fake.client = client.captured
        fake.chrome = chrome.captured
        fake.bridge = bridge.captured
        clearMocks(view, answers = false)
        return fake
    }

    @Suppress("UNCHECKED_CAST")
    private fun holders(): MutableList<Any> = field("tabs") as MutableList<Any>

    @Suppress("UNCHECKED_CAST")
    private fun targetCount(tab: FakeTab): Int = (field("automationTabs") as Map<Any, Int>)[tab.holder] ?: 0

    private fun field(name: String): Any? = BrowserManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(manager)

    private fun field(name: String, value: Any?) {
        BrowserManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(manager, value)
    }

    private fun holderField(holder: Any, name: String): Any? = holder.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(holder)

    private class FakeTab(val id: String, val view: WebView, val holder: Any) {
        lateinit var client: WebViewClient
        lateinit var chrome: WebChromeClient
        lateinit var bridge: BrowserManager.BrowserJsBridge
        val callbacks = mutableListOf<ValueCallback<String>>()
        val lifetime get() = field("lifetime") as BrowserDocumentLifetime
        fun field(name: String): Any? = holder.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(holder)
        fun field(name: String, value: Any?) {
            holder.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(holder, value)
        }
    }
}
