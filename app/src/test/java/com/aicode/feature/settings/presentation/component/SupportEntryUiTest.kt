package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.settings.data.repository.UpdateChannel
import com.aicode.feature.starprompt.presentation.StarPromptDialog
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
@Config(sdk = [28], qualifiers = "en-rUS-w900dp-h1600dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class SupportEntryUiTest {
    @Test(timeout = 60_000)
    fun englishAboutEntryCallsOnlyThePromptAndKeepsExistingLinks() = render { checkAboutEntry() }

    @Config(qualifiers = "zh-rCN-w900dp-h1600dp")
    @Test(timeout = 60_000)
    fun chineseAboutEntryCallsOnlyThePromptAndKeepsExistingLinks() = render { checkAboutEntry() }

    @Test(timeout = 60_000)
    fun eachPromptButtonCallsOnlyItsOwnCallbackOnce() {
        listOf(R.string.star_prompt_action_star to "star", R.string.star_prompt_action_later to "snooze",
            R.string.star_prompt_action_dismiss to "forever").forEach { (resource, expected) ->
            render(dialogOnly = true) {
                checkPrompt()
                click(resource)
                assertClosedWith(expected)
            }
        }
    }

    @Config(qualifiers = "zh-rCN-w900dp-h1600dp")
    @Test(timeout = 60_000)
    fun backAndOutsideDismissEachSnoozeWithoutStarringOrOptingOut() {
        for (back in listOf(true, false)) render(dialogOnly = true) {
            checkPrompt()
            if (back) {
                (dialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            } else {
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, -1f, -1f, 0)
                val up = MotionEvent.obtain(downTime, downTime + 1L, MotionEvent.ACTION_UP, -1f, -1f, 0)
                try {
                    assertTrue(dialog().onTouchEvent(down))
                    assertTrue(dialog().onTouchEvent(up))
                } finally {
                    down.recycle()
                    up.recycle()
                }
            }
            pump()
            assertClosedWith("snooze", if (back) "back" else "outside")
        }
    }

    private class Ui(val activity: ComponentActivity, private val view: ComposeView,
        private val dialogOnly: Boolean, private val advance: () -> Unit) {
        private var visible by mutableStateOf(true)
        private val calls = mutableListOf<String>()
        private fun close(event: String) { calls += event; visible = false }
        @Composable
        fun Content() {
            if (dialogOnly) {
                if (visible) StarPromptDialog(
                    onGoToStar = { close("star") }, onSnooze = { close("snooze") },
                    onDismissForever = { close("forever") }
                )
            } else AboutSection(
                updateCheckEnabled = true, updateCheckChannel = UpdateChannel.STABLE, updateCheckMirror = "",
                onToggleUpdateCheck = { calls += "toggle" }, onSelectChannel = { calls += "channel" },
                onSelectMirror = { calls += "mirror" }, onCheckUpdate = { calls += "update" },
                onShowStarPrompt = { calls += "show" }
            )
        }
        fun pump() = advance()
        fun dialog() = requireNotNull(ShadowDialog.getLatestDialog()).also { assertTrue(it.isShowing) }
        private fun nodes() = requireNotNull(findRoot(if (dialogOnly) requireNotNull(dialog().window).decorView else view))
            .semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        private fun node(resource: Int): SemanticsNode = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == activity.getString(resource) } == true
        }
        private fun visible(resource: Int) {
            val bounds = node(resource).boundsInRoot
            assertTrue(activity.getString(resource), bounds.width > 0 && bounds.height > 0 &&
                bounds.left >= 0 && bounds.top >= 0 && bounds.right <= 900 && bounds.bottom <= 1600)
        }
        fun click(resource: Int) {
            visible(resource)
            val target = generateSequence(node(resource)) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }
            assertFalse(target.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(target.config[SemanticsActions.OnClick].action).invoke())
            pump()
        }
        fun checkAboutEntry() {
            val links = listOf(R.string.about_github_repo, R.string.about_license,
                R.string.agreement_terms, R.string.agreement_privacy)
            links.forEach(::visible)
            visible(R.string.about_star_prompt_desc)
            assertTrue(calls.isEmpty())
            click(R.string.about_star_prompt_title)
            assertEquals(listOf("show"), calls)
            links.forEach(::visible)
        }
        fun checkPrompt() {
            listOf(R.string.star_prompt_title, R.string.star_prompt_message, R.string.star_prompt_action_star,
                R.string.star_prompt_action_later, R.string.star_prompt_action_dismiss).forEach(::visible)
            assertTrue(calls.isEmpty())
        }
        fun assertClosedWith(expected: String, trigger: String = expected) {
            assertEquals(trigger, listOf(expected), calls)
            assertFalse(trigger, requireNotNull(ShadowDialog.getLatestDialog()).isShowing)
        }
    }

    private fun render(dialogOnly: Boolean = false, inspect: Ui.() -> Unit) = runTest(timeout = 20.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
        val looper = shadowOf(Looper.getMainLooper())
        var frame = 0L
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view, dialogOnly) { repeat(24) {
            looper.idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view)
            if (dialogOnly) ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::layout)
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
            if (dialogOnly) ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.dismiss()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
            looper.idle()
        }
    }

    companion object {
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
