package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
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
@Config(sdk = [28], qualifiers = "w720dp-h1000dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class MobileBuildSettingsUiTest {
    @Test(timeout = 90_000)
    fun permissionsPagePlacesAnIndependentDefaultOffGroupAfterTheRootRow(): Unit = render(permissions = true) {
        val rootTitle = hostText(R.string.settings_root_access)
        val mobileTitle = hostText(R.string.mobile_build_title)
        assertTrue(mobileTitle.positionInRoot.y > rootTitle.positionInRoot.y)
        assertEquals(3, hostNodes().count { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch })
        assertToggle(hostToggle(R.string.mobile_build_enable), false)
        assertTrue(label(R.string.mobile_build_summary,
            label(R.string.mobile_build_heap_3_gb), label(R.string.mobile_build_off), label(R.string.mobile_build_off),
            1, label(R.string.mobile_build_heap_3_gb), label(R.string.mobile_build_off), label(R.string.mobile_build_off), 1
        ) in hostTexts())
        assertTrue(label(R.string.mobile_build_scope_hint) in hostTexts())
        assertTrue(submitted.isEmpty())
        assertTrue(enabledChanges.isEmpty())
    }

    @Test(timeout = 90_000)
    fun allOptionsHaveTheExpectedDefaultsAndEditingWhileOffOnlyCommitsOnSave(): Unit = render {
        showPanel()
        assertDefaultOptions()
        assertTrue(panelTexts().none { text ->
            text.contains("Maximum Gradle JVM heap") ||
                text.contains("Maximum JVM heap for Gradle Test tasks") ||
                text.contains("仅为 Gradle JVM 最大堆") ||
                text.contains("限制 Gradle Test 任务 JVM")
        })
        assertEquals(6, panelNodes().count { it.config.contains(SemanticsProperties.Selected) })
        assertGradleHeapSlider(3f)
        assertTestHeapSlider(3f)
        selectDraft()
        assertEquals(defaultSettings(), settings)
        assertTrue(submitted.isEmpty())
        assertTrue(enabledChanges.isEmpty())
        clickPanelText(R.string.common_save)
        assertTrue(saving)
        assertEquals(listOf(draft()), submitted)
        assertEquals(defaultSettings(), settings)
        assertPanelOpen()
        finishSave(success = true)
        awaitPanelClosed()
        assertEquals(draft(), settings)
        assertFalse(settings.enabled)
        showPanel()
        assertDraftOptions()
    }

    @Test(timeout = 90_000)
    fun gradleHeapSliderSelectsAndSavesHalfGigabyteSteps(): Unit = render {
        showPanel()
        assertGradleHeapSlider(3f)
        setGradleHeap(4.5f)
        assertGradleHeapSlider(4.5f)
        assertTrue(submitted.isEmpty())

        clickPanelText(R.string.common_save)

        assertEquals(listOf(draftDefaults().copy(gradleHeapMb = 4608)), submitted)
        finishSave(success = true)
        awaitPanelClosed()
        assertEquals(4608, settings.gradleHeapMb)
    }

    @Test(timeout = 90_000)
    fun testHeapSliderSelectsAndSavesHalfGigabyteSteps(): Unit = render {
        showPanel()
        assertTestHeapSlider(3f)
        setTestHeap(4.5f)
        assertTestHeapSlider(4.5f)
        assertTrue(submitted.isEmpty())

        clickPanelText(R.string.common_save)

        assertEquals(listOf(draftDefaults().copy(testHeapMb = 4608)), submitted)
        finishSave(success = true)
        awaitPanelClosed()
        assertEquals(4608, settings.testHeapMb)
    }

    @Test(timeout = 90_000)
    fun cancelDiscardsTheDraftAndReopeningUsesThePersistedOptions(): Unit = render {
        showPanel()
        selectDraft()
        clickPanelText(R.string.common_cancel)
        awaitPanelClosed()
        assertEquals(defaultSettings(), settings)
        assertTrue(submitted.isEmpty())
        showPanel()
        assertDefaultOptions()
    }

    @Test(timeout = 90_000)
    fun dismissWithoutSavingDoesNotWriteAnything(): Unit = render {
        showPanel()
        setTestHeap(2f)
        dismissPanel()
        awaitPanelClosed()
        assertEquals(defaultSettings(), settings)
        assertTrue(submitted.isEmpty())
        showPanel()
        assertDefaultOptions()
    }

    @Test(timeout = 90_000)
    fun disablingAndReenablingKeepsEverySavedChoice(): Unit = render(initial = draft().copy(enabled = true)) {
        click(hostToggle(R.string.mobile_build_enable))
        assertEquals(listOf(false), enabledChanges)
        assertEquals(draft(), settings)
        showPanel()
        assertDraftOptions()
        clickPanelText(R.string.common_cancel)
        awaitPanelClosed()
        click(hostToggle(R.string.mobile_build_enable))
        assertEquals(listOf(false, true), enabledChanges)
        assertEquals(draft().copy(enabled = true), settings)
        showPanel()
        assertDraftOptions()
        assertTrue(submitted.isEmpty())
    }

    @Test(timeout = 90_000)
    fun pendingChrootSyncClosesTheSavedPanelAndShowsTheNoticeOnThePage(): Unit =
        render(initial = MobileBuildSettings(enabled = true)) {
            showPanel()
            setTestHeap(2.5f)
            clickPanelText(R.string.common_save)
            finishSave(success = true, pending = true)
            awaitPanelClosed()
            await("Pending CHROOT notice") { label(R.string.mobile_build_chroot_pending) in hostTexts() }
            assertTrue(settings.enabled)
            assertEquals(2560, settings.testHeapMb)
            showPanel()
            assertTestHeapSlider(2.5f)
            assertFalse(label(R.string.mobile_build_chroot_pending) in panelTexts())
            clickPanelText(R.string.common_cancel)
            awaitPanelClosed()
            assertFalse(label(R.string.mobile_build_chroot_pending) in hostTexts())
        }

    @Test(timeout = 90_000)
    fun resizingAcross600dpKeepsTheDraftThroughConflictRetryAndDiscardsCancelledEdits(): Unit =
        render(width = 599) {
            showPanel()
            selectDraft()
            resizePanel(600)
            assertDraftOptions()
            clickPanelText(R.string.common_save)
            finishSave(success = false, failure = R.string.mobile_build_init_conflict)
            assertTrue(label(R.string.mobile_build_init_conflict) in panelTexts())
            assertEquals(defaultSettings(), settings)
            assertDraftOptions()
            setTestHeap(4.5f)
            resizePanel(599)
            assertTestHeapSlider(4.5f)
            assertTrue(label(R.string.mobile_build_init_conflict) in panelTexts())
            clickPanelText(R.string.common_save)
            val retried = draft().copy(testHeapMb = 4608)
            assertEquals(listOf(draft(), retried), submitted)
            finishSave(success = true)
            awaitPanelClosed()
            assertEquals(retried, settings)
            showPanel()
            setGradleHeap(5f)
            resizePanel(600)
            assertGradleHeapSlider(5f)
            clickPanelText(R.string.common_cancel)
            awaitPanelClosed()
            showPanel()
            assertGradleHeapSlider(2.5f)
            assertTestHeapSlider(4.5f)
            assertEquals(listOf(draft(), retried), submitted)
        }

    @Test(timeout = 90_000)
    fun saveCompletedOutsideTheSectionDoesNotReopenThePanelOrRestoreAStaleDraft(): Unit = render {
        showPanel()
        setTestHeap(2.5f)
        clickPanelText(R.string.common_save)
        val previousDialog = ShadowDialog.getLatestDialog()
        leaveSection()
        finishSave(success = true, pending = true)
        returnToSection()
        awaitPanelClosed()
        assertSame(previousDialog, ShadowDialog.getLatestDialog())
        assertTrue(label(R.string.mobile_build_chroot_pending) in hostTexts())
        settings = settings.copy(testHeapMb = 4608)
        pump(8)
        showPanel()
        assertTestHeapSlider(4.5f)
        assertFalse(label(R.string.mobile_build_chroot_pending) in panelTexts())
        assertEquals(1, submitted.size)
    }

    @Test(timeout = 90_000)
    fun aRestoredSavingPanelKeepsItsDraftUntilTheRetainedOwnerReportsSuccess(): Unit = render {
        showPanel()
        selectDraft()
        clickPanelText(R.string.common_save)
        leaveSection()
        returnToSection()
        assertPanelOpen()
        assertDraftOptions()
        assertTrue(label(R.string.mobile_build_saving) in panelTexts())
        reportPendingBeforeVersion()
        assertFalse(label(R.string.mobile_build_chroot_pending) in panelTexts())
        finishSave(success = true, pending = true)
        awaitPanelClosed()
        assertTrue(label(R.string.mobile_build_chroot_pending) in hostTexts())
        assertEquals(listOf(draft()), submitted)
    }

    @Test(timeout = 90_000)
    fun anotherViewModelsVersionCannotDismissARestoredDraftAndItsFirstSaveStillCloses(): Unit = render {
        showPanel()
        setGradleHeap(4f)
        clickPanelText(R.string.common_save)
        leaveSection()
        replaceViewModel("second", version = 7L)
        returnToSection()
        assertPanelOpen()
        assertGradleHeapSlider(4f)
        setTestHeap(2f)
        clickPanelText(R.string.common_save)
        leaveSection()
        replaceViewModel("third", version = 0L)
        returnToSection()
        assertGradleHeapSlider(4f)
        assertTestHeapSlider(2f)
        clickPanelText(R.string.common_save)
        finishSave(success = true)
        awaitPanelClosed()
        assertEquals(defaultSettings().copy(gradleHeapMb = 4096, testHeapMb = 2048), settings)
    }

    @Test(timeout = 90_000)
    fun savingLocksControlsAndDismissWhileFailureKeepsTheDraftOpenForRetry(): Unit = render {
        showPanel()
        selectDraft()
        clickPanelText(R.string.common_save)
        await("Saving controls") { label(R.string.mobile_build_saving) in panelTexts() }
        val controls = panelNodes().filter { node ->
            node.config.contains(SemanticsProperties.Selected) ||
                node.config.getOrNull(SemanticsProperties.Role) == Role.Switch ||
                node.config.contains(SemanticsProperties.ProgressBarRangeInfo)
        }
        assertEquals(12, controls.size)
        assertTrue(controls.all { it.config.contains(SemanticsProperties.Disabled) })
        assertTrue(actionForText(panelNodes(), R.string.mobile_build_saving).config.contains(SemanticsProperties.Disabled))
        assertTrue(actionForText(panelNodes(), R.string.common_cancel).config.contains(SemanticsProperties.Disabled))
        assertTrue(hostToggle(R.string.mobile_build_enable).config.contains(SemanticsProperties.Disabled))
        dismissPanel()
        assertPanelOpen()
        assertEquals(1, submitted.size)
        finishSave(success = false)
        await("Localized save error") { label(R.string.mobile_build_save_failed) in panelTexts() }
        assertPanelOpen()
        assertDraftOptions()
        assertEquals(defaultSettings(), settings)
        assertFalse(actionForText(panelNodes(), R.string.common_save).config.contains(SemanticsProperties.Disabled))
        clickPanelText(R.string.common_save)
        assertEquals(listOf(draft(), draft()), submitted)
        finishSave(success = true)
        awaitPanelClosed()
        assertEquals(draft(), settings)
    }

    @Test(timeout = 90_000)
    fun pendingNoticeScrollsFullyIntoViewOnTheLongPermissionsPageWithoutTakingFocus(): Unit =
        render(permissions = true, width = 360, height = 480) {
            val scroller = hostNodes().single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            val range = scroller.config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            assertTrue(requireNotNull(scroller.config[SemanticsActions.ScrollBy].action)(0f, 100_000f))
            pump(40)
            val oldScroll = range.value()
            assertTrue(oldScroll > 0f)
            showPanel()
            clickPanelText(R.string.common_save)
            finishSave(success = true, pending = true)
            awaitPanelClosed()
            await("Fully visible CHROOT notice") {
                if (label(R.string.mobile_build_chroot_pending) !in hostTexts()) return@await false
                val notice = hostText(R.string.mobile_build_chroot_pending)
                notice.size.height > 0 && notice.boundsInRoot.height >= notice.size.height - 0.5f
            }
            val notice = hostText(R.string.mobile_build_chroot_pending)
            assertTrue(range.value() > oldScroll)
            assertTrue(notice.positionInRoot.y >= 0f)
            assertTrue(notice.positionInRoot.y + notice.size.height <= 480.5f)
            assertFalse(notice.config.contains(SemanticsProperties.Focused))
            assertEquals(textColor(hostText(R.string.mobile_build_scope_hint)), textColor(notice))
        }

    @Config(qualifiers = "w360dp-h640dp")
    @Test(timeout = 90_000)
    fun compactBottomSheetScrollsToTheSaveAndCancelActions(): Unit = render(width = 360, height = 640) {
        showPanel()
        await("Scrollable compact form") {
            panelNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke()?.let { it > 0f } == true
            }
        }
        val scroller = panelNodes().first { it.config.getOrNull(SemanticsActions.ScrollBy)?.action != null }
        assertTrue(requireNotNull(scroller.config.getOrNull(SemanticsActions.ScrollBy)?.action).invoke(0f, 100_000f))
        pump(40)
        val panelRoot = requireNotNull(panelRoot())
        listOf(R.string.common_save, R.string.common_cancel).forEach { resource ->
            val action = actionForText(panelNodes(), resource)
            assertTrue("Action must remain within the compact dialog", action.boundsInRoot.top >= 0f)
            assertTrue("Action must be reachable after scrolling", action.boundsInRoot.bottom <= panelRoot.view.height.toFloat())
        }
        clickPanelText(R.string.common_save)
        assertEquals(listOf(MobileBuildSettings()), submitted)
        finishSave(success = true)
        awaitPanelClosed()
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        initial: MobileBuildSettings,
        private val permissions: Boolean,
        private val windowWidth: MutableIntState,
        val pump: (Int) -> Unit
    ) {
        var settings by mutableStateOf(initial)
        var saving by mutableStateOf(false)
        private var error by mutableStateOf<Int?>(null)
        private var savedVersion by mutableStateOf(0L)
        private var saveOwnerId by mutableStateOf("first")
        private var sectionVisible by mutableStateOf(true)
        val submitted = mutableListOf<MobileBuildSettings>()
        val enabledChanges = mutableListOf<Boolean>()

        @Composable
        fun Content() {
            val sections = rememberSaveableStateHolder()
            if (sectionVisible) sections.SaveableStateProvider("AppPermissions") { Section() }
        }

        @Composable
        private fun Section() {
            val setEnabled: (Boolean) -> Unit = {
                enabledChanges += it
                settings = settings.copy(enabled = it)
            }
            val save: (MobileBuildSettings) -> Unit = {
                submitted += it
                saving = true
                error = null
            }
            if (permissions) {
                AppPermissionsSection(
                    shizukuState = ShizukuState.READY,
                    onRequestShizukuPermission = {},
                    onOpenShizuku = {},
                    onRefreshShizuku = {},
                    mobileBuildSettings = settings,
                    mobileBuildSaving = saving,
                    mobileBuildError = error,
                    mobileBuildOptionsSavedVersion = savedVersion,
                    mobileBuildOptionsSaveOwnerId = saveOwnerId,
                    onSetMobileBuildEnabled = setEnabled,
                    onSaveMobileBuildOptions = save,
                    onClearMobileBuildError = { error = null }
                )
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileBuildSettingsGroup(
                        settings = settings,
                        saving = saving,
                        error = error,
                        optionsSavedVersion = savedVersion,
                        optionsSaveOwnerId = saveOwnerId,
                        onSetEnabled = setEnabled,
                        onSaveOptions = save,
                        onClearError = { error = null }
                    )
                }
            }
        }

        fun label(resource: Int, vararg args: Any): String = activity.getString(resource, *args)

        fun hostNodes(): List<SemanticsNode> = nodes(findRoot(view))

        fun panelRoot(): ViewRootForTest? = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            ?.window?.decorView?.let(::findRoot)

        fun panelNodes(): List<SemanticsNode> = nodes(panelRoot())

        fun hostTexts(): List<String> = texts(hostNodes())

        fun panelTexts(): List<String> = texts(panelNodes())

        fun hostText(resource: Int): SemanticsNode = textNode(hostNodes(), resource)

        fun hostToggle(resource: Int): SemanticsNode = toggle(hostNodes(), resource)

        private fun panelToggle(resource: Int): SemanticsNode = toggle(panelNodes(), resource)

        private fun toggle(nodes: List<SemanticsNode>, resource: Int): SemanticsNode = nodes.single {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Switch &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label(resource)) == true
        }

        private fun textNode(nodes: List<SemanticsNode>, resource: Int): SemanticsNode = nodes.single { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label(resource) } == true
        }

        fun actionForText(nodes: List<SemanticsNode>, resource: Int): SemanticsNode =
            generateSequence(textNode(nodes, resource)) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }

        fun click(node: SemanticsNode) {
            assertFalse("Do not invoke a disabled control", node.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            pump(32)
        }

        fun clickPanelText(resource: Int) = click(actionForText(panelNodes(), resource))

        fun showPanel() {
            click(actionForText(hostNodes(), R.string.mobile_build_options))
            await("Options panel") { label(R.string.mobile_build_options_title) in panelTexts() }
            assertNotSame(findRoot(view), panelRoot())
        }

        fun resizePanel(width: Int) {
            val previous = requireNotNull(panelRoot())
            windowWidth.intValue = width
            await("Replaced adaptive panel at ${width}dp") {
                panelRoot() !== previous && label(R.string.mobile_build_options_title) in panelTexts()
            }
            pump(32)
            assertPanelOpen()
        }

        fun leaveSection() {
            sectionVisible = false
            await("Removed permissions section") { label(R.string.mobile_build_title) !in hostTexts() && panelRoot() == null }
        }

        fun returnToSection() {
            sectionVisible = true
            await("Restored permissions section") { label(R.string.mobile_build_title) in hostTexts() }
            pump(32)
        }

        fun replaceViewModel(ownerId: String, version: Long) {
            saveOwnerId = ownerId
            savedVersion = version
            saving = false
            error = null
        }

        fun reportPendingBeforeVersion() {
            assertTrue(saving)
            error = R.string.mobile_build_chroot_pending
            pump(8)
        }

        fun dismissPanel() {
            val dialog = requireNotNull(ShadowDialog.getLatestDialog()) as ComponentDialog
            dialog.onBackPressedDispatcher.onBackPressed()
            pump(32)
        }

        fun assertPanelOpen() {
            assertTrue(requireNotNull(ShadowDialog.getLatestDialog()).isShowing)
            assertTrue(label(R.string.mobile_build_options_title) in panelTexts())
        }

        fun awaitPanelClosed() = await("Options panel dismissal") { panelRoot() == null }

        fun finishSave(success: Boolean, pending: Boolean = false, failure: Int = R.string.mobile_build_save_failed) {
            assertTrue(saving)
            if (success) {
                settings = submitted.last().copy(enabled = settings.enabled)
                savedVersion++
                error = if (pending) R.string.mobile_build_chroot_pending else null
            } else {
                error = failure
            }
            saving = false
            pump(32)
        }

        private fun option(title: Int, value: String): SemanticsNode {
            val description = label(R.string.mobile_build_option_description, label(title), value)
            return panelNodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            }
        }

        fun selectOption(title: Int, value: Int) = click(option(title, label(R.string.mobile_build_worker_option, value)))

        fun gradleHeapSlider(): SemanticsNode = panelNodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label(R.string.mobile_build_gradle_heap)) == true &&
                it.config.contains(SemanticsProperties.ProgressBarRangeInfo)
        }

        fun setGradleHeap(value: Float) {
            assertTrue(requireNotNull(gradleHeapSlider().config.getOrNull(SemanticsActions.SetProgress)?.action).invoke(value))
            pump(8)
        }

        private fun testHeapSlider(): SemanticsNode = panelNodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label(R.string.mobile_build_test_heap)) == true &&
                it.config.contains(SemanticsProperties.ProgressBarRangeInfo)
        }

        fun setTestHeap(value: Float) {
            assertTrue(requireNotNull(testHeapSlider().config.getOrNull(SemanticsActions.SetProgress)?.action).invoke(value))
            pump(8)
        }

        fun assertGradleHeapSlider(value: Float) {
            val info = gradleHeapSlider().config[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(2f..5f, info.range)
            assertEquals(5, info.steps)
            assertEquals(value, info.current)
        }

        fun assertTestHeapSlider(value: Float) {
            val info = testHeapSlider().config[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(2f..5f, info.range)
            assertEquals(5, info.steps)
            assertEquals(value, info.current)
        }

        private fun assertOption(title: Int, value: Int) {
            assertEquals(true, option(title, label(R.string.mobile_build_worker_option, value))
                .config.getOrNull(SemanticsProperties.Selected))
        }

        private fun assertWorker(worker: Int) {
            assertEquals(true, option(R.string.mobile_build_workers, label(R.string.mobile_build_worker_option, worker))
                .config.getOrNull(SemanticsProperties.Selected))
        }

        fun assertDefaultOptions() {
            assertGradleHeapSlider(3f)
            assertTestHeapSlider(3f)
            (1..4).forEach { option(R.string.mobile_build_workers, label(R.string.mobile_build_worker_option, it)) }
            assertWorker(1)
            assertToggle(panelToggle(R.string.mobile_build_daemon), false)
            assertToggle(panelToggle(R.string.mobile_build_parallel), false)
            assertToggle(panelToggle(R.string.mobile_build_kotlin_incremental), false)
            assertToggle(panelToggle(R.string.mobile_build_configuration_cache), false)
            assertEquals(listOf(1, 2), MobileBuildSettings.TEST_FORK_OPTIONS)
            assertOption(R.string.mobile_build_test_forks, 1)
        }

        fun selectDraft() {
            setGradleHeap(2.5f)
            setTestHeap(4f)
            click(option(R.string.mobile_build_workers, label(R.string.mobile_build_worker_option, 3)))
            click(panelToggle(R.string.mobile_build_daemon))
            click(panelToggle(R.string.mobile_build_parallel))
            click(panelToggle(R.string.mobile_build_kotlin_incremental))
            click(panelToggle(R.string.mobile_build_configuration_cache))
            selectOption(R.string.mobile_build_test_forks, 2)
            assertDraftOptions()
        }

        fun assertDraftOptions() {
            assertGradleHeapSlider(2.5f)
            assertTestHeapSlider(4f)
            assertWorker(3)
            assertToggle(panelToggle(R.string.mobile_build_daemon), true)
            assertToggle(panelToggle(R.string.mobile_build_parallel), true)
            assertToggle(panelToggle(R.string.mobile_build_kotlin_incremental), true)
            assertToggle(panelToggle(R.string.mobile_build_configuration_cache), true)
            assertOption(R.string.mobile_build_test_forks, 2)
        }

        fun await(message: String, condition: () -> Boolean) {
            repeat(180) {
                pump(1)
                if (condition()) return
            }
            fail("$message did not complete within 180 controlled frames; host=${hostTexts()}, panel=${panelTexts()}")
        }
    }

    private fun render(
        initial: MobileBuildSettings = MobileBuildSettings(),
        permissions: Boolean = false,
        width: Int = 720,
        height: Int = 1000,
        inspect: Ui.() -> Unit
    ): Unit = runTest(timeout = 60.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        var frame = 0L
        val windowWidth = mutableIntStateOf(width)
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(windowWidth.intValue, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view, initial, permissions, windowWidth) { count -> repeat(count) {
            repeat(4) { shadowOf(Looper.getMainLooper()).runOneTask() }
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view)
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::layout)
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }
        try {
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = windowWidth.intValue
                    screenHeightDp = height
                }
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalConfiguration provides config) {
                    AIEditorTheme(darkTheme = false) { ui.Content() }
                }
            }
            activity.setContentView(view)
            ui.await("Initial settings layout") { ui.hostNodes().isNotEmpty() }
            ui.pump(32)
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
        private fun defaultSettings() = MobileBuildSettings(
            enabled = false,
            gradleHeapMb = 3072,
            daemonEnabled = false,
            parallelEnabled = false,
            maxWorkers = 1,
            testHeapMb = 3072,
            kotlinIncrementalEnabled = false,
            configurationCacheEnabled = false,
            testMaxParallelForks = 1
        )

        private fun draftDefaults() = defaultSettings()

        private fun draft() = MobileBuildSettings(
            enabled = false,
            gradleHeapMb = 2560,
            daemonEnabled = true,
            parallelEnabled = true,
            maxWorkers = 3,
            testHeapMb = 4096,
            kotlinIncrementalEnabled = true,
            configurationCacheEnabled = true,
            testMaxParallelForks = 2
        )

        private fun nodes(root: ViewRootForTest?): List<SemanticsNode> = root?.semanticsOwner
            ?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()

        private fun texts(nodes: List<SemanticsNode>): List<String> = nodes.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        }

        private fun textColor(node: SemanticsNode): androidx.compose.ui.graphics.Color {
            val results = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action)(results))
            return results.single().layoutInput.style.color
        }

        private fun assertToggle(node: SemanticsNode, checked: Boolean) {
            assertEquals(if (checked) ToggleableState.On else ToggleableState.Off,
                node.config.getOrNull(SemanticsProperties.ToggleableState))
        }

        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
