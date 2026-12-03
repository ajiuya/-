package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.settings.data.repository.decodeProviderKeys
import com.aicode.feature.settings.data.repository.encodeProviderKeys
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderDashboardState
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.presentation.FetchState
import com.aicode.feature.settings.presentation.SettingsViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w900dp-h1600dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ProviderKeysEditorTest {
    @Test(timeout = 90_000)
    fun editingKeepsStableFieldsAndSavesCompletePairsAcrossReopening() = render {
        openKeys()
        expandKey(1)
        val inputId = field(R.string.provider_multi_key_base_url, 1).id
        setField(R.string.provider_multi_key_base_url, " https://edited.test/v3?route=a%7Cb ", 1)
        setField(R.string.provider_api_key, "edited-fixture", 1)
        setField(R.string.provider_multi_key_weight, "9", 1)
        assertEquals(inputId, field(R.string.provider_multi_key_base_url, 1).id)
        back()
        back()
        assertEquals(1, exits)
        assertEquals(1, writes.size)
        assertEquals(listOf(
            ProviderKey("edited-fixture", 9, "https://edited.test/v3?route=a%7Cb"), initial.apiKeys[1]
        ), persisted.apiKeys)
        reopen()
        openKeys()
        expandKey(1)
        assertField(R.string.provider_api_key, "edited-fixture", 1)
        assertField(R.string.provider_multi_key_base_url, "https://edited.test/v3?route=a%7Cb", 1)
        assertField(R.string.provider_multi_key_weight, "9", 1)
        back()
        back()
        assertEquals(1, writes.size)
    }

    @Test(timeout = 90_000)
    fun invalidUrlsKeepTheDraftAndBlockSystemBackFromSavingOrLeaving() = render {
        openKeys()
        expandKey(1)
        for (invalid in listOf("https://edited.test/a b", "https://edited.test/a|b", "ftp://edited.test/v1",
            "https://user:password@edited.test", "https://edited.test/#fragment")) {
            setField(R.string.provider_multi_key_base_url, invalid, 1)
            assertTrue(hasText(R.string.provider_multi_key_base_url_error))
            assertTrue(field(R.string.provider_multi_key_base_url, 1).config.contains(SemanticsProperties.Error))
            back()
            back()
            assertEquals(0, exits)
            assertTrue(writes.isEmpty())
            assertEquals(initial, persisted)
            assertField(R.string.provider_multi_key_base_url, invalid, 1)
            assertEquals(label(R.string.provider_multi_key_base_url_save_error, 1), ShadowToast.getTextOfLatestToast())
        }
        setField(R.string.provider_multi_key_base_url, "https://corrected.test/v1", 1)
        assertFalse(hasText(R.string.provider_multi_key_base_url_error))
        back()
        back()
        assertEquals(1, exits)
        assertEquals("https://corrected.test/v1", persisted.apiKeys[0].baseUrl)
        assertEquals(initial.apiKeys[1], persisted.apiKeys[1])
    }

    @Config(qualifiers = "zh-rCN-w900dp-h1600dp")
    @Test(timeout = 90_000)
    fun invalidUrlAlsoBlocksToolbarBackAndRetainsOtherEditedFields() = render {
        openKeys()
        expandKey(1)
        setField(R.string.provider_api_key, "draft-fixture", 1)
        setField(R.string.provider_multi_key_base_url, "https://edited.test/a|b", 1)
        toolbarBack()
        toolbarBack()
        assertEquals(0, exits)
        assertTrue(writes.isEmpty())
        assertEquals(initial, persisted)
        assertField(R.string.provider_api_key, "draft-fixture", 1)
        assertField(R.string.provider_multi_key_base_url, "https://edited.test/a|b", 1)
        assertTrue(hasText(R.string.provider_multi_key_base_url_error))
        setField(R.string.provider_multi_key_base_url, "", 1)
        toolbarBack()
        toolbarBack()
        assertEquals(1, exits)
        assertEquals("draft-fixture", persisted.apiKeys[0].value)
        assertEquals("", persisted.apiKeys[0].baseUrl)
        assertEquals(initial.baseUrl, persisted.effectiveBaseUrl("draft-fixture"))
    }

    @Test(timeout = 90_000)
    fun emptyOverrideUsesProviderUrlAndKeepsProviderProtocolOptions() = render(initial = fixture().copy(
        useFullUrl = true, useResponseApi = true
    )) {
        openKeys()
        expandKey(1)
        setField(R.string.provider_multi_key_base_url, "", 1)
        back()
        back()
        assertEquals("", persisted.apiKeys[0].baseUrl)
        assertEquals(initial.baseUrl, persisted.effectiveBaseUrl("fixture-first"))
        assertTrue(persisted.useFullUrl)
        assertTrue(persisted.useResponseApi)
        assertEquals(initial.apiKeys[1], persisted.apiKeys[1])
    }

    @Test(timeout = 90_000)
    fun responseWebSocketStartsDisabledAndKeepsItsSelectionWhenResponsesIsOff() = render {
        assertFalse(hasText(R.string.provider_response_api_websocket))
        clickSwitch(R.string.provider_response_api)
        assertSwitch(R.string.provider_response_api_websocket, false)
        clickSwitch(R.string.provider_response_api_websocket)
        assertSwitch(R.string.provider_response_api_websocket, true)
        clickSwitch(R.string.provider_response_api)
        assertFalse(hasText(R.string.provider_response_api_websocket))
        back()
        assertEquals(listOf(initial.copy(useResponseWebSocket = true)), writes)
        assertFalse(persisted.useResponseApi)
        assertTrue(persisted.useResponseWebSocket)
        reopen()
        assertFalse(hasText(R.string.provider_response_api_websocket))
        clickSwitch(R.string.provider_response_api)
        assertSwitch(R.string.provider_response_api_websocket, true)
        back()
        assertTrue(persisted.useResponseApi)
        assertTrue(persisted.useResponseWebSocket)
    }

    @Test(timeout = 90_000)
    fun savedResponseWebSocketLoadsAndCanBeDisabledAcrossReopening() = render(initial = fixture().copy(
        useResponseApi = true, useResponseWebSocket = true
    )) {
        assertSwitch(R.string.provider_response_api_websocket, true)
        clickSwitch(R.string.provider_response_api_websocket)
        toolbarBack()
        assertEquals(listOf(initial.copy(useResponseWebSocket = false)), writes)
        reopen()
        assertSwitch(R.string.provider_response_api_websocket, false)
        back()
        assertEquals(1, writes.size)
    }

    @Test(timeout = 90_000)
    fun geminiInteractionsDoesNotExposeTheResponseWebSocketSwitch() = render(initial = fixture().copy(
        type = ProviderType.GEMINI, useResponseApi = true
    )) {
        assertSwitch(R.string.provider_interactions_api, true)
        assertFalse(hasText(R.string.provider_response_api_websocket))
        clickSwitch(R.string.provider_interactions_api)
        assertFalse(hasText(R.string.provider_response_api_websocket))
        clickSwitch(R.string.provider_interactions_api)
        assertFalse(hasText(R.string.provider_response_api_websocket))
        back()
        assertTrue(writes.isEmpty())
        assertEquals(initial, persisted)
    }

    @Test(timeout = 90_000)
    fun disablingMultiKeyKeepsSavedOverridesWithoutApplyingThem() = render {
        clickSwitch(R.string.provider_multi_key_title)
        back()
        assertFalse(persisted.multiKeyEnabled)
        assertEquals(initial.apiKeys, persisted.apiKeys)
        assertEquals(initial.baseUrl, persisted.effectiveBaseUrl("fixture-first"))
        reopen()
        clickSwitch(R.string.provider_multi_key_title)
        openKeys()
        expandKey(1)
        assertField(R.string.provider_multi_key_base_url, initial.apiKeys[0].baseUrl, 1)
        back()
        back()
        assertTrue(persisted.multiKeyEnabled)
        assertEquals(initial.apiKeys[0].baseUrl, persisted.effectiveBaseUrl("fixture-first"))
    }

    @Test(timeout = 90_000)
    fun addingAndDeletingRowsKeepTheRemainingKeyUrlAndWeightTogether() = render(pageOnly = true) {
        clickDescription(R.string.provider_multi_key_add)
        setField(R.string.provider_api_key, "fixture-third", 3)
        setField(R.string.provider_multi_key_base_url, "https://third.test/v3", 3)
        setField(R.string.provider_multi_key_weight, "7", 3)
        assertEquals(ProviderKey("fixture-third", 7, "https://third.test/v3"), keys[2])
        deleteKey(1)
        assertEquals(listOf(initial.apiKeys[1], ProviderKey("fixture-third", 7, "https://third.test/v3")), keys.toList())
        assertField(R.string.provider_api_key, "fixture-third", 2)
        assertField(R.string.provider_multi_key_base_url, "https://third.test/v3", 2)
        assertField(R.string.provider_multi_key_weight, "7", 2)
    }

    @Test(timeout = 90_000)
    fun existingLongPressDragMovesWholeEntriesAndTheirStableRowIdentity() = render(pageOnly = true) {
        val firstId = row(1).id
        dragFirstBelowSecond()
        assertEquals(initial.apiKeys.reversed(), keys.toList())
        assertEquals(firstId, row(2).id)
        expandKey(2)
        assertField(R.string.provider_api_key, initial.apiKeys[0].value, 2)
        assertField(R.string.provider_multi_key_base_url, initial.apiKeys[0].baseUrl, 2)
        assertField(R.string.provider_multi_key_weight, initial.apiKeys[0].weight.toString(), 2)
    }

    @Test(timeout = 90_000)
    fun invalidSavedOverrideIsShownForCorrectionWithoutOverwritingIt() = render(initial = fixture().copy(
        apiKeys = listOf(ProviderKey("fixture-first", 2, "https://first.test/a|b"))
    )) {
        back()
        assertEquals(0, exits)
        assertTrue(writes.isEmpty())
        assertEquals(initial, persisted)
        assertField(R.string.provider_multi_key_base_url, "https://first.test/a|b", 1)
        setField(R.string.provider_multi_key_base_url, "https://first.test/correct", 1)
        back()
        back()
        assertEquals("https://first.test/correct", persisted.apiKeys.single().baseUrl)
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        val initial: AIProviderConfig,
        private val pageOnly: Boolean,
        private val advance: (Int) -> Unit
    ) {
        val keys = mutableStateListOf<ProviderKey>().apply { addAll(initial.apiKeys) }
        private var visible by mutableStateOf(true)
        private var session by mutableStateOf(0)
        private var strategy by mutableStateOf(initial.keyRotationStrategy)
        private var cooldown by mutableStateOf(initial.keyCooldownMinutes)
        private var statusCodes by mutableStateOf("")
        var persisted = initial
            private set
        val writes = mutableListOf<AIProviderConfig>()
        var exits = 0
            private set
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
        }

        @Composable
        fun Content() {
            if (!visible) return
            if (pageOnly) {
                ProviderKeysPage(
                    keys = keys, strategy = strategy, cooldownMinutes = cooldown, switchStatusCodes = statusCodes,
                    onBack = { visible = false }, onSetStrategy = { strategy = it },
                    onSetCooldownMinutes = { cooldown = it }, onSetSwitchStatusCodes = { statusCodes = it }
                )
            } else {
                key(session) {
                    ProviderEditorScreen(
                        viewModel = viewModel, initialProvider = persisted,
                        onNavigateBack = { exits++; visible = false },
                        onSave = { config ->
                            writes += config
                            persisted = config.copy(apiKeys = decodeProviderKeys(encodeProviderKeys(config.apiKeys)))
                        }
                    )
                }
            }
        }

        fun pump(count: Int = 24) = advance(count)
        fun label(resource: Int, vararg args: Any) = activity.getString(resource, *args)
        fun nodes(): List<SemanticsNode> = requireNotNull(findRoot(view)).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun hasText(resource: Int): Boolean = nodes().any { hasText(it, label(resource)) }
        fun row(index: Int): SemanticsNode = nodes().single { hasText(it, label(R.string.provider_multi_key_item, index)) }

        private fun relatedControl(anchor: SemanticsNode, matches: (SemanticsNode) -> Boolean): SemanticsNode {
            val candidates = nodes().filter(matches)
            return requireNotNull(generateSequence(anchor.layoutInfo) { it.parentInfo }.firstNotNullOfOrNull { ancestor ->
                candidates.singleOrNull { candidate ->
                    generateSequence(candidate.layoutInfo) { it.parentInfo }.any { it === ancestor }
                }
            }) { "No unique related control for node ${anchor.id}; candidates=${candidates.map { it.config }}" }
        }

        fun field(resource: Int, index: Int): SemanticsNode {
            val anchor = relatedControl(row(index)) { hasText(it, label(resource)) }
            return relatedControl(anchor) { it.config.contains(SemanticsProperties.EditableText) }
        }

        fun assertField(resource: Int, value: String, index: Int) {
            if (resource == R.string.provider_api_key) showKeyValue(index)
            assertEquals(label(resource), value, field(resource, index).config[SemanticsProperties.EditableText].text)
        }

        fun setField(resource: Int, value: String, index: Int) {
            if (resource == R.string.provider_api_key) showKeyValue(index)
            val target = field(resource, index)
            reveal(target)
            assertTrue(requireNotNull(target.config[SemanticsActions.SetText].action).invoke(AnnotatedString(value)))
            pump()
            assertField(resource, value, index)
        }

        private fun click(target: SemanticsNode) {
            val action = generateSequence(target) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }
            reveal(action)
            assertFalse(action.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(action.config[SemanticsActions.OnClick].action).invoke())
            pump()
        }

        private fun reveal(target: SemanticsNode) {
            for (ancestor in generateSequence(target.parent) { it.parent }) {
                val scroll = ancestor.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: continue
                if (!ancestor.config.contains(SemanticsProperties.VerticalScrollAxisRange)) continue
                val bounds = target.boundsInRoot
                val viewport = ancestor.boundsInRoot
                val delta = if (bounds.top < viewport.top) bounds.top - viewport.top
                    else (bounds.bottom - viewport.bottom).coerceAtLeast(0f)
                if (delta != 0f) { scroll.invoke(0f, delta); pump() }
            }
        }

        fun clickDescription(resource: Int) = click(nodes().last {
            label(resource) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        })

        fun clickSwitch(resource: Int) {
            val anchor = nodes().single { hasText(it, label(resource)) }
            click(relatedControl(anchor) { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch })
        }

        fun assertSwitch(resource: Int, checked: Boolean) {
            val anchor = nodes().single { hasText(it, label(resource)) }
            val control = relatedControl(anchor) { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
            assertEquals(label(resource), if (checked) ToggleableState.On else ToggleableState.Off,
                control.config[SemanticsProperties.ToggleableState])
        }

        fun openKeys() = click(nodes().single { hasText(it, label(R.string.provider_multi_key_manage)) })

        private fun showKeyValue(index: Int) {
            val show = label(R.string.provider_show_api_key)
            val hide = label(R.string.provider_hide_api_key)
            val control = relatedControl(row(index)) {
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { description -> description == show || description == hide }
            }
            if (show in control.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()) click(control)
        }

        fun expandKey(index: Int) {
            click(row(index))
            showKeyValue(index)
        }

        fun toolbarBack() = clickDescription(R.string.common_back)

        fun back() {
            activity.onBackPressedDispatcher.onBackPressed()
            pump()
        }

        fun reopen() {
            assertFalse(visible)
            session++
            visible = true
            pump()
        }

        private fun touch(action: Int, x: Float, y: Float, downTime: Long) {
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val position = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                arrayOf(position), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                val delivered = view.dispatchTouchEvent(event)
                if (action == MotionEvent.ACTION_DOWN) assertTrue(delivered)
            } finally {
                event.recycle()
            }
        }

        private fun header(index: Int): Rect = relatedControl(row(index)) {
            label(R.string.provider_sort_long_press) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }.boundsInRoot

        fun deleteKey(index: Int) {
            val bounds = header(index)
            val x = bounds.right - 24f
            val y = bounds.center.y
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, x, y, down)
            for (distance in listOf(24f, 48f, 80f, 112f, 140f)) {
                touch(MotionEvent.ACTION_MOVE, x - distance, y, down)
                pump(2)
            }
            touch(MotionEvent.ACTION_UP, x - 140f, y, down)
            pump(32)
            val delete = relatedControl(row(index)) {
                label(R.string.common_delete) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
            click(delete)
        }

        fun dragFirstBelowSecond() {
            val from = header(1)
            val to = header(2)
            val down = SystemClock.uptimeMillis()
            val x = from.center.x
            touch(MotionEvent.ACTION_DOWN, x, from.center.y, down)
            pump(40)
            val destination = to.center.y + to.height / 4f
            for (step in 1..8) {
                touch(MotionEvent.ACTION_MOVE, x, from.center.y + (destination - from.center.y) * step / 8f, down)
                pump(3)
            }
            touch(MotionEvent.ACTION_UP, x, destination, down)
            pump(32)
        }
    }

    private fun render(initial: AIProviderConfig = fixture(), pageOnly: Boolean = false, inspect: Ui.() -> Unit) =
        runTest(timeout = 60.seconds) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            val activity = controller.get()
            val view = ComposeView(activity)
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext + clock)
            val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
            var frame = 0L
            fun layout() {
                view.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                findRoot(view)?.measureAndLayoutForTest()
            }
            val ui = Ui(activity, view, initial, pageOnly) { count -> repeat(count) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                testScheduler.advanceTimeBy(16)
                Snapshot.sendApplyNotifications()
                runCurrent()
                layout()
                if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
                runCurrent()
            } }
            try {
                view.setParentCompositionContext(recomposer)
                view.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        AIEditorTheme(darkTheme = false) { ui.Content() }
                    }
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

    companion object {
        private fun hasText(node: SemanticsNode, value: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }

        private fun fixture() = AIProviderConfig(
            id = "fixture-provider", name = "Fixture", type = ProviderType.OPENAI, apiKey = "fixture-single",
            multiKeyEnabled = true,
            apiKeys = listOf(ProviderKey("fixture-first", 2, "https://first.test/v1"),
                ProviderKey("fixture-second", 3, "https://second.test/v2")),
            baseUrl = "https://provider.test/v1", defaultModel = "", selectedModel = ""
        )
    }
}
