package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderDashboardState
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.presentation.FetchState
import com.aicode.feature.settings.presentation.SettingsViewModel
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
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w900dp-h1600dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ProviderConcurrencyEditorTest {
    @Test
    fun parserAcceptsOnlyEmptyOrNonnegativeIntsWithoutAnArbitraryCap() {
        for ((text, expected) in listOf("" to 0, "0" to 0, "0001" to 1, "128" to 128,
            "1000001" to 1_000_001, "2147483647" to Int.MAX_VALUE)) {
            assertEquals(text, expected, parseProviderMaxConcurrentRequests(text))
        }
        for (text in listOf("-1", "+1", " ", " 1", "1 ", "1.5", "1e3", "abc", "2147483648", "999999999999999999999")) {
            assertNull(text, parseProviderMaxConcurrentRequests(text))
        }
    }

    @Test(timeout = 90_000)
    fun newProviderStartsUnlimitedAndUntouchedEmptyFormCanLeaveWithoutSaving() = render(initial = null) {
        assertField(R.string.provider_max_concurrent_requests, "0")
        back()
        assertEquals(1, exits)
        assertTrue(writes.isEmpty())
        assertNull(persisted)
    }

    @Test(timeout = 90_000)
    fun largestIntSavesExactlyAndSurvivesReopeningWithOtherFields() = render {
        setField(R.string.common_name, "Edited fixture")
        setField(R.string.provider_max_concurrent_requests, "1000001")
        assertFalse(field(R.string.provider_max_concurrent_requests).config.contains(SemanticsProperties.Error))
        setField(R.string.provider_max_concurrent_requests, Int.MAX_VALUE.toString())
        back()
        assertEquals(1, exits)
        assertEquals(listOf(initial!!.copy(name = "Edited fixture", maxConcurrentRequests = Int.MAX_VALUE)), writes)
        reopen()
        assertField(R.string.provider_max_concurrent_requests, Int.MAX_VALUE.toString())
        toolbarBack()
        assertEquals(1, writes.size)
    }

    @Test(timeout = 90_000)
    fun emptyValueSavesUnlimitedInsteadOfKeepingThePreviousPositiveValue() = render {
        setField(R.string.provider_max_concurrent_requests, "")
        assertFalse(field(R.string.provider_max_concurrent_requests).config.contains(SemanticsProperties.Error))
        toolbarBack()
        assertEquals(0, persisted!!.maxConcurrentRequests)
        assertEquals(1, writes.size)
        reopen()
        assertField(R.string.provider_max_concurrent_requests, "0")
    }

    @Test(timeout = 90_000)
    fun invalidAndOverflowingDraftsBlockSystemAndToolbarBackUntilCorrected() = render {
        setField(R.string.common_name, "Keep unsaved draft")
        for (invalid in listOf("-1", "+1", "1.5", "abc", " ", "2147483648", "999999999999999999999")) {
            setField(R.string.provider_max_concurrent_requests, invalid)
            assertTrue(field(R.string.provider_max_concurrent_requests).config.contains(SemanticsProperties.Error))
            assertTrue(hasText(R.string.provider_max_concurrent_requests_error))
            back()
            toolbarBack()
            assertEquals(0, exits)
            assertTrue(writes.isEmpty())
            assertEquals(initial, persisted)
            assertField(R.string.provider_max_concurrent_requests, invalid)
            assertEquals(label(R.string.provider_max_concurrent_requests_error), ShadowToast.getTextOfLatestToast())
        }
        setField(R.string.provider_max_concurrent_requests, "7")
        assertFalse(hasText(R.string.provider_max_concurrent_requests_error))
        back()
        assertEquals(1, exits)
        assertEquals(initial!!.copy(name = "Keep unsaved draft", maxConcurrentRequests = 7), persisted)
    }

    @Config(qualifiers = "zh-rCN-w900dp-h1600dp")
    @Test(timeout = 90_000)
    fun invalidInputUsesLocalizedErrorAndDoesNotLoseTheDraft() = render {
        setField(R.string.provider_max_concurrent_requests, "2147483648")
        toolbarBack()
        assertEquals(label(R.string.provider_max_concurrent_requests_error), ShadowToast.getTextOfLatestToast())
        assertTrue(hasText(R.string.provider_max_concurrent_requests_error))
        assertEquals(0, exits)
        assertTrue(writes.isEmpty())
        assertField(R.string.provider_max_concurrent_requests, "2147483648")
    }

    @Test(timeout = 90_000)
    fun metadataSaveCannotBypassInvalidLimitAndCancelKeepsProviderDraft() = render {
        setField(R.string.provider_max_concurrent_requests, "2147483648")
        openModel()
        setField(R.string.provider_model_name, "fixture-model")
        clickText(R.string.common_add)
        assertTrue(metadataWrites.isEmpty())
        assertTrue(writes.isEmpty())
        assertEquals(initial, persisted)
        assertEquals(label(R.string.provider_max_concurrent_requests_error), ShadowToast.getTextOfLatestToast())
        cancelModel()
        assertField(R.string.provider_max_concurrent_requests, "2147483648")
        setField(R.string.provider_max_concurrent_requests, "7")
        openModel()
        setField(R.string.provider_model_name, "cancelled-model")
        cancelModel()
        assertTrue(metadataWrites.isEmpty())
        assertTrue(writes.isEmpty())
        openModel()
        setField(R.string.provider_model_name, "fixture-model")
        clickText(R.string.common_add)
        assertEquals(listOf(initial!!.copy(models = listOf("fixture-model"), maxConcurrentRequests = 7)), metadataWrites)
        assertEquals(7, persisted!!.maxConcurrentRequests)
        assertTrue(writes.isEmpty())
        back()
        assertEquals(1, exits)
        assertTrue(writes.isEmpty())
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        val initial: AIProviderConfig?,
        private val advance: (Int) -> Unit
    ) {
        private var visible by mutableStateOf(true)
        private var session by mutableStateOf(0)
        var persisted = initial
            private set
        var exits = 0
            private set
        val writes = mutableListOf<AIProviderConfig>()
        val metadataWrites = mutableListOf<AIProviderConfig>()
        private val viewModel = mockk<SettingsViewModel>(relaxed = true) {
            every { fetchState } returns MutableStateFlow<FetchState>(FetchState.Idle)
            every { autoRemoveStaleModels } returns MutableStateFlow(false)
            every { testResults } returns MutableStateFlow(emptyMap())
            every { testing } returns MutableStateFlow(emptySet())
            every { proxyTestState } returns MutableStateFlow<SettingsViewModel.ProxyTestUiState>(SettingsViewModel.ProxyTestUiState.Idle)
            every { dashboardTestState } returns MutableStateFlow<ProviderDashboardState>(ProviderDashboardState.Idle)
            every { dashboardScripts } returns MutableStateFlow(emptyList())
            every { modelMetadata } returns MutableStateFlow<Map<String, ModelMetadata>>(emptyMap())
            coEvery { customModelMetadata() } returns emptyMap()
            coEvery { resolveAutoModelMetadata(any(), any()) } answers { ModelMetadata(id = secondArg(), contextTokens = 0) }
            coEvery { replaceCustomModelMetadata(any(), any(), any(), any()) } answers {
                val config = firstArg<AIProviderConfig>()
                metadataWrites += config
                persisted = config
                arg<ModelMetadata>(3)
            }
        }

        @Composable
        fun Content() {
            if (visible) key(session) {
                ProviderEditorScreen(
                    viewModel = viewModel, initialProvider = persisted,
                    onNavigateBack = { exits++; visible = false },
                    onSave = { writes += it; persisted = it }
                )
            }
        }

        fun pump(count: Int = 24) = advance(count)
        fun label(resource: Int): String = activity.getString(resource)
        private fun nodes(): List<SemanticsNode> = (listOfNotNull(findRoot(view)) + windowViews().mapNotNull(::findRoot))
            .distinctBy { it.view }.filter { it.view.isAttachedToWindow }
            .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
        fun hasText(resource: Int) = nodes().any { containsText(it, label(resource)) }

        fun field(resource: Int): SemanticsNode {
            val label = nodes().single { containsText(it, label(resource)) }
            val candidates = nodes().filter { it.config.contains(SemanticsProperties.EditableText) }
            return requireNotNull(generateSequence(label.layoutInfo) { it.parentInfo }.firstNotNullOfOrNull { ancestor ->
                candidates.singleOrNull { candidate -> generateSequence(candidate.layoutInfo) { it.parentInfo }.any { it === ancestor } }
            })
        }

        fun setField(resource: Int, value: String) {
            val target = field(resource)
            reveal(target)
            assertTrue(requireNotNull(target.config[SemanticsActions.SetText].action).invoke(AnnotatedString(value)))
            pump()
            assertField(resource, value)
        }

        fun assertField(resource: Int, value: String) {
            assertEquals(label(resource), value, field(resource).config[SemanticsProperties.EditableText].text)
        }

        private fun reveal(target: SemanticsNode) {
            for (ancestor in generateSequence(target.parent) { it.parent }) {
                val scroll = ancestor.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: continue
                if (!ancestor.config.contains(SemanticsProperties.VerticalScrollAxisRange)) continue
                val bounds = target.boundsInRoot
                val viewport = ancestor.boundsInRoot
                val delta = if (bounds.top < viewport.top) bounds.top - viewport.top else (bounds.bottom - viewport.bottom).coerceAtLeast(0f)
                if (delta != 0f) { scroll.invoke(0f, delta); pump() }
            }
        }

        private fun click(target: SemanticsNode) {
            val action = generateSequence(target) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }
            reveal(action)
            assertFalse(action.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(action.config[SemanticsActions.OnClick].action).invoke())
            pump()
        }

        fun clickText(resource: Int) = click(nodes().single { containsText(it, label(resource)) })
        private fun clickDescription(resource: Int) = click(nodes().single {
            label(resource) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        })
        fun toolbarBack() = clickDescription(R.string.common_back)
        fun openModel() = clickDescription(R.string.provider_add_model)
        fun cancelModel() {
            (ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            pump(40)
        }
        fun back() { activity.onBackPressedDispatcher.onBackPressed(); pump() }
        fun reopen() { assertFalse(visible); session++; visible = true; pump() }
    }

    private fun render(initial: AIProviderConfig? = fixture(), inspect: Ui.() -> Unit) = runTest(timeout = 60.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
        var frame = 0L
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view, initial) { count -> repeat(count) {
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
                CompositionLocalProvider(LocalDensity provides Density(1f)) { AIEditorTheme(darkTheme = false) { ui.Content() } }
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
        private fun fixture() = AIProviderConfig(
            id = "provider", name = "Fixture", type = ProviderType.OPENAI, apiKey = "fixture-key",
            baseUrl = "https://fixture.test", defaultModel = "", selectedModel = "", maxConcurrentRequests = 4
        )
        private fun containsText(node: SemanticsNode, text: String) = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
        private fun windowViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val names = type.getMethod("getViewRootNames").invoke(manager) as Array<*>
            val getRoot = type.getMethod("getRootView", String::class.java)
            val roots = names.mapNotNull { getRoot.invoke(manager, it as String) as? View }
            return (roots + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }).distinct()
        }
    }
}
