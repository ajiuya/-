package com.aicode.feature.plugin.presentation

import android.app.Application
import android.content.ComponentCallbacks2
import android.view.ContextThemeWrapper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.runtime.BroadcastFrameClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginLoadState
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginPage
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.SemVer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE, shadows = [PluginPageWarmCacheTest.TrackingView::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("DEPRECATION")
class PluginPageWarmCacheTest {
    @Implements(WebView::class)
    class TrackingView : ShadowWebView() {
        @RealObject lateinit var web: WebView
        init { instances += this }
        companion object { val instances = mutableListOf<TrackingView>() }
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val clock = BroadcastFrameClock()
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    }
    private val hash = "a".repeat(64)
    private val dir = File("not-a-real-plugin")
    private val record = PluginRecord("warm.sample", "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
        installRevision = UUID.randomUUID().toString(), contentHash = hash, fileHashes = mapOf("page.html" to hash),
        trustHash = hash, activationEpoch = 10)
    private val manifest = PluginManifest(1, record.id, LocalizedText.single("Sample"), SemVer(1, 0, 0), "test", "",
        LocalizedText.single(""), "MIT", record.version, configPage = "page.html")
    private val page = PluginPage(record.id, "config", manifest.name, null, "page.html", "settings", dir, record.version)
    private val plugin = InstalledPlugin(record, PluginStatus.ENABLED, manifest, PluginContent(configPage = page))
    private val loaded = PluginSnapshot(plugins = listOf(plugin), loadState = PluginLoadState.LOADED)
    private val snapshots = MutableStateFlow(loaded)
    private val capture = capture(record)
    private val key = PluginPageWarmKey(record.id, page.localId, page.slot, page.pageFile, record.installRevision,
        record.contentHash, record.activationEpoch, false)
    private val views get() = TrackingView.instances
    private val caches = mutableListOf<PluginPageWarmCache>()

    @After fun cleanup() {
        caches.forEach { it.close() }
        views.filterNot { it.wasDestroyCalled() }.forEach { it.web.destroy() }
        views.clear()
    }

    @Test fun missesFailedLoadsAndUnknownPagesCannotSeedPrewarming() = runTest {
        val first = cache()
        assertNull(first.take(capture, page, false))
        first.opened(capture, page.copy(localId = "missing"), false)
        first.opened(capture, page.copy(pluginId = "other.plugin"), false)
        first.opened(capture(record.copy(activationEpoch = 9)), page, false)
        first.close()
        first.opened(capture, page, false)
        resume(cache())
        frameAndWait()
        assertTrue(views.isEmpty())
    }

    @Test fun waitsForLoadedSnapshotThenFirstFrameAndDelayAndCreatesOnlyOneInertView() = runTest {
        for (dark in listOf(false, true)) {
            val count = views.size
            cache().use { it.opened(capture, page, dark) }
            snapshots.value = PluginSnapshot()
            val host = cache()
            resume(host, dark)
            frameAndWait()
            assertEquals(count, views.size)
            snapshots.value = loaded
            advanceTimeBy(500)
            runCurrent()
            assertEquals(count, views.size)
            frameAndWait(199)
            assertEquals(count, views.size)
            advanceTimeBy(1)
            runCurrent()
            resume(host, dark)
            frameAndWait()
            assertEquals(count + 1, views.size)
            host.viewerEntered()
            assertNull(host.take(capture, page, !dark))
            val view = requireNotNull(host.take(capture, page, dark))
            assertSame(views.last().web, view)
            assertNull(host.take(capture, page, dark))
            assertNull(view.parent)
            val wrapper = view.context as ContextThemeWrapper
            assertSame(context, wrapper.baseContext)
            assertEquals(if (dark) R.style.Theme_AICode_WebView_Dark else R.style.Theme_AICode_WebView,
                shadowOf(wrapper).callGetThemeResId().toInt())
            assertFalse(view.settings.javaScriptEnabled)
            assertFalse(view.settings.allowFileAccess)
            assertFalse(view.settings.allowContentAccess)
            assertFalse(view.settings.domStorageEnabled)
            assertNull(shadowOf(view).lastLoadedUrl)
            assertNull(shadowOf(view).lastLoadDataWithBaseURL)
            assertNull(shadowOf(view).lastEvaluatedJavascript)
            assertNull(shadowOf(view).getJavascriptInterface("__aicodeBridge"))
            assertTrue(shadowOf(view).createdPorts.isEmpty())
            host.viewerLeft()
            host.close()
            assertFalse(shadowOf(view).wasDestroyCalled())
            view.destroy()
        }
    }

    @Test fun openingPausingPressureOrExitDuringWaitCancelsWithoutAutoRefill() = runTest {
        cache().use { it.opened(capture, page, false) }
        val host = cache()
        host.viewerEntered()
        host.viewerEntered()
        host.viewerLeft()
        resume(host)
        host.viewerLeft()
        frameAndWait()
        assertTrue(views.isEmpty())
        resume(host, dark = true)
        frameAndWait()
        assertTrue(views.isEmpty())
        val interrupts: List<(PluginPageWarmCache) -> Unit> = listOf(
            { it.viewerEntered(); it.viewerLeft() },
            { assertNull(it.take(capture, page, false)) },
            { it.pause() },
            { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) },
            { it.onLowMemory() },
            { it.close() }
        )
        interrupts.forEach { interrupt ->
            resume(host)
            assertTrue(clock.hasAwaiters)
            frameAndWait(100)
            interrupt(host)
            frameAndWait()
            assertTrue(views.isEmpty())
            host.pause()
        }
        resume(host)
        frameAndWait()
        assertTrue(views.isEmpty())
    }

    @Test fun firstFrameOverlapsTheNavigationTransitionAndNeverWarmsWhilePaused() = runTest {
        val host = cache()
        host.opened(capture, page, false)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        val observer = host.observe(owner.lifecycle, backgroundScope + clock) { false }
        try {
            frameAndWait(220)
            assertTrue(views.isEmpty())
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            runCurrent()
            assertEquals(1, views.size)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertTrue(views.single().wasDestroyCalled())
            frameAndWait(400)
            assertEquals(1, views.size)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            frameAndWait(199)
            assertEquals(1, views.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, views.size)
        } finally { observer.close() }
        assertTrue(views.last().wasDestroyCalled())
    }

    @Test fun delayedWarmupRejectsReinstallsContentChangesMissingPagesAndDisabledPlugins() = runTest {
        val changedHash = "b".repeat(64)
        val changes = listOf(
            loaded.copy(loadState = PluginLoadState.FAILED),
            loaded.copy(plugins = emptyList()),
            snapshot(plugin.copy(status = PluginStatus.DISABLED)),
            snapshot(plugin.copy(record = record.copy(enabled = false))),
            snapshot(plugin.copy(record = record.copy(trustHash = null))),
            snapshot(plugin.copy(record = record.copy(installRevision = "reinstalled"))),
            snapshot(plugin.copy(record = record.copy(contentHash = changedHash, trustHash = changedHash))),
            snapshot(plugin.copy(record = record.copy(activationEpoch = 11))),
            snapshot(plugin.copy(record = record.copy(fileHashes = emptyMap()))),
            snapshot(plugin.copy(content = PluginContent())),
            snapshot(plugin.copy(content = PluginContent(configPage = page.copy(pageFile = "other.html"))))
        )
        changes.forEach { changed ->
            snapshots.value = loaded
            val host = cache()
            host.opened(capture, page, false)
            resume(host)
            frameAndWait(100)
            snapshots.value = changed
            frameAndWait()
            assertTrue(views.isEmpty())
            host.close()
        }
    }

    @Test fun reenableNeedsANewSuccessfulOpenAndOldOwnersCannotReclaimTransferredViews() = runTest {
        val first = cache()
        first.opened(capture, page, false)
        resume(first)
        frameAndWait()
        val old = views.single()
        val updated = record.copy(activationEpoch = 12)
        snapshots.value = snapshot(plugin.copy(record = updated))
        assertNull(first.take(capture, page, false))
        runCurrent()
        assertTrue(old.wasDestroyCalled())
        first.opened(capture, page, false)
        first.close()
        val next = cache()
        resume(next)
        frameAndWait()
        assertEquals(1, views.size)
        val current = capture(updated)
        next.opened(current, page, false)
        next.close()
        val reopened = cache()
        resume(reopened)
        frameAndWait()
        reopened.viewerEntered()
        assertNull(reopened.take(capture, page, false))
        val taken = requireNotNull(reopened.take(current, page, false))
        assertNotSame(old.web, taken)
        reopened.opened(current, page, false)
        reopened.viewerLeft()
        frameAndWait()
        assertEquals(2, views.size)
        reopened.onLowMemory()
        reopened.close()
        assertFalse(shadowOf(taken).wasDestroyCalled())
        taken.destroy()
    }

    @Test fun memoryPressureAndExitDestroyOnlyIdleShells() = runTest {
        val host = cache()
        host.opened(capture, page, false)
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)) {
            resume(host)
            frameAndWait()
            val idle = views.last()
            host.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
            assertFalse(idle.wasDestroyCalled())
            host.onTrimMemory(level)
            assertTrue(idle.wasDestroyCalled())
        }
        resume(host)
        frameAndWait()
        host.onLowMemory()
        assertTrue(views.last().wasDestroyCalled())
        resume(host)
        frameAndWait()
        assertFalse(views.last().wasDestroyCalled())
        host.close()
        assertTrue(views.last().wasDestroyCalled())
    }

    @Test fun accessOrderBoundsShellsAndNeitherTakeNorTrimStealsAttachedViews() {
        val shells = PluginPageShells(context)
        val second = key.copy(localId = "second")
        val third = key.copy(localId = "third")
        shells.prepare(key)
        shells.prepare(second)
        shells.prepare(key)
        shells.prepare(third)
        assertEquals(3, views.size)
        assertTrue(views[1].wasDestroyCalled())
        assertNull(shells.take(second))
        val parent = FrameLayout(context)
        parent.addView(views[0].web)
        parent.addView(views[2].web)
        assertNull(shells.take(key))
        shells.clear()
        assertTrue(shells.isEmpty)
        assertSame(parent, views[0].web.parent)
        assertSame(parent, views[2].web.parent)
        assertFalse(views[0].wasDestroyCalled())
        assertFalse(views[2].wasDestroyCalled())
        parent.removeAllViews()
    }

    @Test fun rendererDeathDropsOnlyItsIdleInstanceAndALateCallbackCannotDestroyANewOwner() {
        val shells = PluginPageShells(context)
        val detail = object : RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
        }
        shells.prepare(key)
        val dead = views.single().web
        val deadClient = shadowOf(dead).webViewClient
        assertTrue(deadClient.onRenderProcessGone(dead, detail))
        assertTrue(shells.isEmpty)
        assertTrue(shadowOf(dead).wasDestroyCalled())
        shells.prepare(key)
        val transferred = requireNotNull(shells.take(key))
        val transferredClient = shadowOf(transferred).webViewClient
        shells.prepare(key)
        val replacement = views.last().web
        assertTrue(deadClient.onRenderProcessGone(dead, detail))
        assertTrue(transferredClient.onRenderProcessGone(transferred, detail))
        assertFalse(shadowOf(transferred).wasDestroyCalled())
        assertSame(replacement, shells.take(key))
        assertFalse(shadowOf(replacement).wasDestroyCalled())
    }

    private fun cache() = PluginPageWarmCache(context, snapshots).also { caches += it }

    private fun capture(record: PluginRecord) = PluginCapture(record, manifest, plugin.content, dir,
        { error("No disk access during prewarming") }, { error("No permission acquisition during prewarming") })

    private fun snapshot(plugin: InstalledPlugin) = loaded.copy(plugins = listOf(plugin))

    private fun TestScope.resume(cache: PluginPageWarmCache, dark: Boolean = false) {
        cache.resume(backgroundScope + clock, dark, owner.lifecycle)
        runCurrent()
    }

    private fun TestScope.frameAndWait(millis: Long = 200) {
        runCurrent()
        clock.sendFrame(testScheduler.currentTime * 1_000_000)
        runCurrent()
        advanceTimeBy(millis)
        runCurrent()
    }
}
