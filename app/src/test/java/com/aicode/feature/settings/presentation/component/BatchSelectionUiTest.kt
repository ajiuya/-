package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.core.ui.FloatingSelectionBar
import com.aicode.core.ui.ListSelectionState
import com.aicode.core.ui.SelectionActionButton
import com.aicode.core.ui.SelectionActionDangerButton
import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress
import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress.Stage
import com.aicode.feature.settings.data.remote.ModelTestResult
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderDashboardState
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.StorageCategory
import com.aicode.feature.settings.domain.model.StorageEntry
import com.aicode.feature.settings.presentation.FetchState
import com.aicode.feature.settings.presentation.SettingsViewModel
import com.aicode.feature.settings.presentation.StorageUiState
import com.aicode.feature.settings.presentation.StorageViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w320dp-h800dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class BatchSelectionUiTest {
    @Test(timeout = 90_000)
    fun narrowBottomBarKeepsCountFixedAndEveryActionReachableByHorizontalScroll() {
        val selection = ListSelectionState().apply { enterWith("a") }
        var deletes = 0
        render(content = {
            Box(Modifier.fillMaxSize()) {
                FloatingSelectionBar(
                    visible = selection.isActive,
                    selectedCount = selection.selectedCount,
                    allSelected = selection.selectedCount == 2,
                    onToggleSelectAll = { selection.replaceAll(listOf("a", "b")) },
                    onExit = { selection.exit() },
                    showCloseButton = true,
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    SelectionActionButton("Enable selected entries", {})
                    SelectionActionButton("Disable selected entries", {})
                    SelectionActionButton("Reconnect selected entries", {})
                    SelectionActionDangerButton("Delete selected entries", { deletes++ })
                }
            }
        }) {
            val count = text(label(R.string.common_selected_count, 1))
            val originalCountBounds = count.boundsInRoot
            assertTrue(originalCountBounds.top > 650f)
            val horizontal = nodes().single {
                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange)
            }
            val range = horizontal.config[SemanticsProperties.HorizontalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            val scroll = requireNotNull(horizontal.config[SemanticsActions.ScrollBy].action)
            assertTrue(scroll.invoke(10000f, 0f))
            pump()
            assertEquals(originalCountBounds, text(label(R.string.common_selected_count, 1)).boundsInRoot)
            val delete = text("Delete selected entries")
            assertTrue(delete.boundsInRoot.left >= horizontal.boundsInRoot.left)
            assertTrue(delete.boundsInRoot.right <= horizontal.boundsInRoot.right + 1f)
            click(delete)
            assertEquals(1, deletes)
            back()
            assertFalse(selection.isActive)
            assertTrue(selection.selectedKeys.isEmpty())
            assertFalse(hasText("Delete selected entries"))
        }
    }

    @Test(timeout = 90_000)
    fun modelTestingFeedbackOverridesOldResultEvenWhenSelectionCheckboxIsVisible() {
        var selectionMode by mutableStateOf(false)
        var testing by mutableStateOf(true)
        val old = ModelTestResult(false, 1, "HTTP 503 old attempt")
        render(content = {
            ProviderModelRow(
                model = "fixture-model", metadata = null, testing = testing, result = old,
                onTest = {}, onRemove = {}, selectionMode = selectionMode
            )
        }) {
            assertTrue(hasText(label(R.string.proxy_testing)))
            assertFalse(hasText("HTTP 503"))
            assertTrue(nodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
            selectionMode = true
            pump()
            assertTrue(hasText(label(R.string.proxy_testing)))
            assertFalse(hasText("HTTP 503"))
            assertTrue(nodes().any { it.config.contains(SemanticsProperties.ToggleableState) })
            assertTrue(nodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
            testing = false
            pump()
            assertFalse(hasText(label(R.string.proxy_testing)))
            assertTrue(hasText("HTTP 503"))
            assertFalse(nodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
        }
    }

    @Test(timeout = 90_000)
    fun modelEditorBatchTestSkipsRunningModelsShowsLoadingAndBackRestoresTabs() {
        val fixture = EditorFixture()
        fixture.testing.value = setOf("model-a")
        render(content = { fixture.Content() }) {
            clickDescription(R.string.provider_models_select)
            clickText(R.string.provider_models_select_all)
            clickText(R.string.provider_models_batch_test)
            assertEquals(listOf("model-b"), fixture.tests.map { it.second })
            assertEquals(listOf(fixture.initial), fixture.tests.map { it.first })
            clickText(R.string.provider_models_batch_test)
            assertEquals(1, fixture.tests.size)
            assertTrue(nodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
            assertEquals(1, nodes().count { containsText(it, label(R.string.provider_models_batch_test)) })
            assertFalse(hasText(label(R.string.provider_config)))
            back()
            assertEquals(0, fixture.exits)
            assertTrue(fixture.writes.isEmpty())
            assertTrue(hasText(label(R.string.provider_config)))
            assertFalse(hasText(label(R.string.provider_models_batch_test)))
        }
    }

    @Test(timeout = 90_000)
    fun modelBatchDeleteKeepsConfirmationAndExitsSelectionAfterConfirmedRemoval() {
        val fixture = EditorFixture()
        render(content = { fixture.Content() }) {
            clickDescription(R.string.provider_models_select)
            clickText(R.string.provider_models_select_all)
            clickText(R.string.provider_models_batch_delete)
            assertTrue(hasText(label(R.string.provider_models_batch_delete_confirm, 2)))
            assertTrue(fixture.writes.isEmpty())
            clickDialogText(R.string.common_cancel)
            assertTrue(fixture.writes.isEmpty())
            clickText(R.string.provider_models_batch_delete)
            clickDialogText(R.string.common_delete)
            assertEquals(listOf(fixture.initial.copy(models = emptyList())), fixture.writes)
            assertTrue(hasText(label(R.string.provider_no_models)))
            assertFalse(hasText(label(R.string.provider_models_batch_test)))
            assertTrue(hasText(label(R.string.provider_config)))
        }
    }

    @Test(timeout = 90_000)
    fun storageRefreshesIndexOnceOnRestartAfterBackgroundAnalysisAndOnceOnForegroundCompletion() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
        }
        val storage = MutableStateFlow(StorageUiState())
        val model = mockk<StorageViewModel>()
        var bytes = 1024L
        var reads = 0
        every { model.state } returns storage
        coEvery { model.refreshApkIndex() } coAnswers {
            reads++
            val entry = StorageEntry(StorageCategory.ApkIndex, bytes)
            storage.value = storage.value.copy(entries = mapOf(entry.category to entry))
        }
        render(content = {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { StorageSectionHost(model) }
        }) {
            fun analyze() {
                ApkAnalysisProgress.whileIdle {
                    try {
                        ApkAnalysisProgress.begin()
                        pump()
                        ApkAnalysisProgress.processingDex(1, 2)
                        pump()
                        ApkAnalysisProgress.processingDex(2, 2)
                        bytes += 1024L
                        pump()
                    } finally {
                        ApkAnalysisProgress.reset()
                    }
                }
                pump()
            }
            assertEquals(1, reads)
            assertTrue(hasText("1.0 KB"))
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            pump()
            analyze()
            assertEquals(1, reads)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            pump()
            assertEquals(2, reads)
            assertTrue(hasText("2.0 KB"))
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            storage.value = storage.value.copy(scanning = true)
            pump()
            assertEquals(2, reads)
            analyze()
            assertEquals(3, reads)
            assertTrue(hasText("3.0 KB"))
        }
    }

    @Test(timeout = 90_000)
    fun apkIndexCleanupRequiresSeparateConfirmationAndShowsLiveProgress() {
        val state = StorageUiState(entries = mapOf(
            StorageCategory.ApkIndex to StorageEntry(StorageCategory.ApkIndex, 2048),
            StorageCategory.Caches to StorageEntry(StorageCategory.Caches, 300)
        ))
        var stage by mutableStateOf<Stage?>(null)
        var cleanups = 0
        render(content = {
            StorageSection(
                state, apkStage = stage, onCleanApkIndex = { cleanups++ },
                onToggleExpand = {}, onToggleCleanup = {}, onClean = { error("Unexpected batch cleanup") }
            )
        }) {
            assertTrue(hasText(label(R.string.apk_cache_title)))
            assertTrue(hasText("2.0 KB"))
            assertTrue(hasText(label(R.string.storage_clean_selected, "300 B")))
            clickText(R.string.storage_clean)
            assertTrue(hasText(label(R.string.apk_cache_confirm, "2.0 KB")))
            assertEquals(0, cleanups)
            clickDialogText(R.string.common_cancel)
            assertEquals(0, cleanups)
            clickText(R.string.storage_clean)
            stage = Stage.Dex(2, 4)
            pump()
            assertFalse(hasText(label(R.string.apk_cache_confirm, "2.0 KB")))
            assertTrue(hasText(label(R.string.apk_cache_dex, 2, 4)))
            assertTrue(hasText(label(R.string.apk_cache_cancel_hint)))
            assertTrue(generateSequence(text(label(R.string.storage_clean))) { it.parent }.any {
                it.config.contains(SemanticsProperties.Disabled)
            })
            assertEquals(0, cleanups)
            stage = null
            pump()
            clickText(R.string.storage_clean)
            clickDialogText(R.string.storage_clean)
            assertEquals(1, cleanups)
        }
    }

    private class EditorFixture {
        val initial = AIProviderConfig(
            id = "fixture", name = "Fixture", type = ProviderType.OPENAI,
            apiKey = "fixture-key", baseUrl = "https://fixture.example.test", defaultModel = "",
            models = listOf("model-a", "model-b"), customHeaders = mapOf("X-Fixture" to "snapshot")
        )
        val testing = MutableStateFlow<Set<String>>(emptySet())
        val tests = mutableListOf<Pair<AIProviderConfig, String>>()
        val writes = mutableListOf<AIProviderConfig>()
        var exits = 0
        private val viewModel = mockk<SettingsViewModel>(relaxed = true) {
            every { fetchState } returns MutableStateFlow<FetchState>(FetchState.Idle)
            every { autoRemoveStaleModels } returns MutableStateFlow(false)
            every { testResults } returns MutableStateFlow(emptyMap())
            every { testing } returns this@EditorFixture.testing
            every { proxyTestState } returns MutableStateFlow<SettingsViewModel.ProxyTestUiState>(SettingsViewModel.ProxyTestUiState.Idle)
            every { dashboardTestState } returns MutableStateFlow<ProviderDashboardState>(ProviderDashboardState.Idle)
            every { dashboardScripts } returns MutableStateFlow(emptyList())
            every { modelMetadata } returns MutableStateFlow<Map<String, ModelMetadata>>(emptyMap())
            coEvery { customModelMetadata() } returns emptyMap()
            every { testModel(any(), any()) } answers {
                val model = secondArg<String>()
                tests += firstArg<AIProviderConfig>() to model
                this@EditorFixture.testing.value = this@EditorFixture.testing.value + model
            }
        }

        @Composable
        fun Content() {
            ProviderEditorScreen(
                viewModel = viewModel, initialProvider = initial, initialTab = 1,
                onNavigateBack = { exits++ }, onSave = { writes += it }
            )
        }
    }

    private class Ui(
        private val activity: ComponentActivity,
        private val view: ComposeView,
        private val advance: (Int) -> Unit
    ) {
        fun pump(count: Int = 32) = advance(count)
        fun label(resource: Int, vararg args: Any): String = activity.getString(resource, *args)
        fun nodes(): List<SemanticsNode> = (listOfNotNull(findRoot(view)) + windowViews().mapNotNull(::findRoot))
            .distinctBy { it.view }.filter { it.view.isAttachedToWindow }
            .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
        fun text(value: String) = nodes().single { containsText(it, value) }
        fun hasText(value: String) = nodes().any { containsText(it, value) }
        fun clickText(resource: Int) = click(text(label(resource)))
        fun clickDialogText(resource: Int) {
            val dialog = requireNotNull(ShadowDialog.getLatestDialog()?.takeIf { it.isShowing })
            val root = requireNotNull(dialog.window?.decorView?.let(::findRoot))
            click(root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).single {
                containsText(it, label(resource))
            })
        }
        fun clickDescription(resource: Int) = click(nodes().single {
            label(resource) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        })
        fun click(target: SemanticsNode) {
            val action = generateSequence(target) { it.parent }.first {
                it.config.getOrNull(SemanticsActions.OnClick)?.action != null
            }
            for (ancestor in generateSequence(action.parent) { it.parent }) {
                val scroll = ancestor.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: continue
                if (!ancestor.config.contains(SemanticsProperties.HorizontalScrollAxisRange)) continue
                val bounds = action.boundsInRoot
                val viewport = ancestor.boundsInRoot
                val delta = if (bounds.left < viewport.left) bounds.left - viewport.left
                    else (bounds.right - viewport.right).coerceAtLeast(0f)
                if (delta != 0f) { assertTrue(scroll.invoke(delta, 0f)); pump() }
            }
            assertFalse(action.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(action.config[SemanticsActions.OnClick].action).invoke())
            pump()
        }
        fun back() { activity.onBackPressedDispatcher.onBackPressed(); pump() }
    }

    private fun render(content: @Composable () -> Unit, inspect: Ui.() -> Unit) = runTest(timeout = 60.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        var frame = 0L
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view) { count -> repeat(count) {
            repeat(4) { shadowOf(Looper.getMainLooper()).runOneTask() }
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view)
            windowViews().forEach(::layout)
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
            Snapshot.sendApplyNotifications()
            windowViews().mapNotNull(::findRoot).forEach { it.measureAndLayoutForTest() }
        } }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    AIEditorTheme(darkTheme = false) { content() }
                }
            }
            activity.setContentView(view)
            ui.pump()
            ui.inspect()
        } finally {
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { it.dismiss() }
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    companion object {
        private fun containsText(node: SemanticsNode, value: String) =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index ->
                findRoot(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        private fun windowViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val names = type.getMethod("getViewRootNames").invoke(manager) as Array<*>
            val getRoot = type.getMethod("getRootView", String::class.java)
            return (names.mapNotNull { getRoot.invoke(manager, it as String) as? View } +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }).distinct()
        }
    }
}
