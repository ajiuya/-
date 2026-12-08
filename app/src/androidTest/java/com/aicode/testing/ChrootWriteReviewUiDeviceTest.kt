package com.aicode.testing

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import com.aicode.R
import com.aicode.feature.agent.domain.container.chroot.ChrootPendingWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteOp
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReviews
import com.aicode.feature.agent.presentation.ChatNavigationScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.Result
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener

class ChrootWriteReviewUiDeviceTest {
    private lateinit var instrumentation: ChrootWriteReviewUiInstrumentation
    private lateinit var reviews: ChrootWriteReviews
    private val scope = ChatNavigationScope("review-ui-workspace", "review-ui-selection", "review-ui-chat", 1)
    private val requests = mutableListOf<Ticket>()
    private val pages = mutableListOf<ChrootWriteReviewVerificationActivity>()

    @Before
    fun prepare() {
        instrumentation = ChrootWriteReviewUiInstrumentation.requireActive()
        reviews = ChrootWriteReviews()
    }

    @After
    fun close() {
        if (!::instrumentation.isInitialized) return
        try {
            onMain { pages.asReversed().forEach { it.finish() } }
            awaitMainCondition("verification activities destroyed") { pages.all { it.isDestroyed } }
        } finally {
            onMain { ChrootWriteReviewVerificationActivity.clearPendingEnvironment() }
            requests.forEach { reviews.withdraw(it.pending) }
        }
    }

    @Test
    fun denyShowsCompleteChinesePathAndByteRangeForCurrentChatOnly() {
        val other = open("other-chat", "other-launch", path = "/synthetic/另一会话/不可批准.txt")
        val shown = open(scope.sessionId, "deny-launch", path = "/synthetic/中文目录/完整 文件名-审批验证.txt")
        launch()
        val dialog = awaitDialog(shown)
        val context = instrumentation.targetContext
        assertTrue(dialog.texts.contains(context.getString(
            R.string.chat_chroot_write_review_pwrite, shown.pending.review.offset, shown.pending.review.size,
        )))
        assertTrue(dialog.texts.contains(context.getString(R.string.chat_chroot_write_review_target)))
        assertFalse(dialog.texts.contains(other.pending.review.path))
        assertWaitingState(other, shown)

        touch(dialog.button(context.getString(R.string.chat_perm_deny)))
        assertFalse(choice(shown))
        awaitDialogAbsent()
        assertWaitingState(other)
    }

    @Test
    fun allowOnceCannotReplayAfterRemovalOrApproveAnIdenticalNextLaunch() {
        val other = open("other-chat", "other-launch")
        val shown = open(scope.sessionId, "allow-launch")
        launch()
        val allowBounds = awaitDialog(shown).button(instrumentation.targetContext.getString(R.string.chat_perm_allow_once))
        touch(allowBounds)
        assertTrue(choice(shown))
        awaitDialogAbsent()
        assertWaitingState(other)

        touch(allowBounds)
        assertStillWaiting(other)
        assertTrue(choice(shown))
        val next = open(scope.sessionId, "next-launch", review = shown.pending.review)
        val dialog = awaitDialog(next)
        assertStillWaiting(other, next)
        touch(dialog.button(instrumentation.targetContext.getString(R.string.chat_perm_deny)))
        assertFalse(choice(next))
        awaitDialogAbsent()
        assertTrue(choice(shown))
        assertWaitingState(other)
    }

    @Test
    fun backDismissAndLateAllowTouchBothDenyWithoutDecidingAnotherChat() {
        val other = open("other-chat", "other-launch")
        val dismissed = open(scope.sessionId, "dismiss-launch")
        val page = launch()
        awaitDialog(dismissed)
        pressBack()
        assertFalse(choice(dismissed))
        awaitDialogAbsent()
        assertWaitingState(other)

        val late = open(scope.sessionId, "late-launch")
        val allowBounds = awaitDialog(late).button(instrumentation.targetContext.getString(R.string.chat_perm_allow_once))
        assertStillWaiting(other, late)
        onMain { page.invalidateNavigationScope() }
        touch(allowBounds)
        assertFalse(choice(late))
        awaitDialogAbsent()
        assertWaitingState(other)
    }

    @Test
    fun realPauseAndFinishDenyOnlyTheirShownRequestAndIgnoreBackgroundTouch() {
        val other = open("other-chat", "other-launch")
        val shown = open(scope.sessionId, "pause-launch", path = "/synthetic/生命周期/暂停.txt")
        val next = open(scope.sessionId, "finish-launch", path = "/synthetic/生命周期/结束.txt")
        val page = launch()
        val oldAllowBounds = awaitDialog(shown).button(instrumentation.targetContext.getString(R.string.chat_perm_allow_once))
        assertWaitingState(other, shown, next)

        val cover = launch(ChrootWriteReviews())
        awaitMainCondition("original activity paused by foreground activity") {
            cover.lifecycle.currentState == Lifecycle.State.RESUMED &&
                page.lifecycle.currentState != Lifecycle.State.RESUMED
        }
        assertFalse(choice(shown))
        awaitDialogAbsent()
        touch(oldAllowBounds)
        assertStillWaiting(other, next)

        onMain { cover.finish() }
        awaitMainCondition("original activity resumed") { page.lifecycle.currentState == Lifecycle.State.RESUMED }
        awaitDialog(next)
        assertStillWaiting(other, next)
        onMain { page.finish() }
        assertFalse(choice(next))
        awaitMainCondition("original activity finished") { page.isDestroyed }
        assertWaitingState(other)
    }

    private class Ticket(val pending: ChrootPendingWriteReview, val choice: Deferred<Boolean>)

    private fun open(
        sessionId: String,
        launchId: String,
        path: String = "/synthetic/中文目录/单次修改.txt",
        review: ChrootWriteReview = ChrootWriteReview(7, ChrootWriteOp.PWRITE, 4_294_967_311L, 17, path),
    ): Ticket {
        val pending = ChrootPendingWriteReview(sessionId, launchId, review)
        return Ticket(pending, checkNotNull(reviews.open(pending))).also { requests += it }
    }

    private fun choice(ticket: Ticket): Boolean = runBlocking {
        withTimeout(TIMEOUT_MS) { ticket.choice.await() }
    }

    private fun assertWaitingState(vararg expected: Ticket) {
        assertEquals(expected.map { it.pending }, reviews.pending.value)
        expected.forEach { assertFalse("Unexpected decision for ${it.pending.launchId}", it.choice.isCompleted) }
    }

    private fun assertStillWaiting(vararg expected: Ticket) {
        var frames = 0
        awaitMainCondition("input and recomposition frames") { ++frames >= 3 }
        assertWaitingState(*expected)
    }

    private fun launch(source: ChrootWriteReviews = reviews): ChrootWriteReviewVerificationActivity {
        onMain { ChrootWriteReviewVerificationActivity.prepare(source, scope) }
        val intent = Intent().setComponent(ComponentName(
            instrumentation.targetContext.packageName, ChrootWriteReviewVerificationActivity::class.java.name,
        )).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val page = instrumentation.startActivitySync(intent) as ChrootWriteReviewVerificationActivity
        pages += page
        awaitMainCondition("activity resumed") { page.lifecycle.currentState == Lifecycle.State.RESUMED }
        return page
    }

    private data class Node(val text: String, val tapBounds: Rect?)
    private data class WindowSnapshot(val texts: List<String>, val nodes: List<Node>) {
        fun button(label: String): Rect = checkNotNull(nodes.firstOrNull { it.text == label && it.tapBounds != null }?.tapBounds) {
            "Visible, enabled button missing: $label"
        }
    }

    private fun awaitDialog(ticket: Ticket): WindowSnapshot {
        val context = instrumentation.targetContext
        return awaitWindow("production review dialog") { window ->
            window.texts.contains(context.getString(R.string.chat_chroot_write_review_title)) &&
                window.texts.contains(ticket.pending.review.path) &&
                listOf(R.string.chat_perm_deny, R.string.chat_perm_allow_once).all { id ->
                    window.nodes.any { it.text == context.getString(id) && it.tapBounds != null }
                }
        }
    }

    private fun awaitDialogAbsent() {
        val title = instrumentation.targetContext.getString(R.string.chat_chroot_write_review_title)
        awaitWindow("review dialog removed") { title !in it.texts }
    }

    private fun awaitWindow(label: String, condition: (WindowSnapshot) -> Boolean): WindowSnapshot {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            windowSnapshot()?.let { if (condition(it)) return it }
            val remaining = deadline - SystemClock.uptimeMillis()
            check(remaining > 0) { "Timed out waiting for $label" }
            awaitMainCondition(label, remaining) { true }
        }
        error("Timed out waiting for $label")
    }

    @Suppress("DEPRECATION")
    private fun windowSnapshot(): WindowSnapshot? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        try {
            if (root.packageName?.toString() != instrumentation.targetContext.packageName) return null
            val nodes = mutableListOf<Node>()
            fun visit(node: AccessibilityNodeInfo, parentButton: Rect?) {
                val bounds = Rect().also(node::getBoundsInScreen)
                val button = if (node.isVisibleToUser && node.isEnabled && node.isClickable && !bounds.isEmpty) bounds else parentButton
                if (node.isVisibleToUser) nodes += Node(node.text?.toString().orEmpty(), button)
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { visit(child, button) } finally { child.recycle() }
                }
            }
            visit(root, null)
            return WindowSnapshot(nodes.map { it.text }, nodes)
        } finally {
            root.recycle()
        }
    }

    private fun touch(bounds: Rect) {
        check(!bounds.isEmpty)
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0,
            ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Device rejected touchscreen input injection" }
            } finally {
                event.recycle()
            }
        }
        instrumentation.recordTouch()
    }

    private fun pressBack() {
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            check(instrumentation.uiAutomation.injectInputEvent(
                KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0), true,
            )) { "Device rejected back-key input injection" }
        }
    }

    private fun awaitMainCondition(label: String, timeout: Long = TIMEOUT_MS, condition: () -> Boolean) {
        val completed = CountDownLatch(1)
        val stopped = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>()
        val choreographer = AtomicReference<Choreographer>()
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (stopped.get()) return
                try {
                    if (condition()) {
                        completed.countDown()
                    } else {
                        choreographer.get().postFrameCallback(this)
                    }
                } catch (problem: Throwable) {
                    failure.set(problem)
                    completed.countDown()
                }
            }
        }
        onMain {
            choreographer.set(Choreographer.getInstance())
            choreographer.get().postFrameCallback(callback)
        }
        try {
            check(completed.await(timeout, TimeUnit.MILLISECONDS)) {
                val diagnostics = AtomicReference<String>()
                onMain {
                    diagnostics.set(pages.mapIndexed { index, page ->
                        "page[$index]{${page.verificationState()}," +
                            "sameActivityClass=${page.javaClass === ChrootWriteReviewVerificationActivity::class.java}}"
                    }.joinToString(";"))
                }
                "Timed out waiting for $label; ${diagnostics.get()}"
            }
            failure.get()?.let { throw it }
        } finally {
            stopped.set(true)
            onMain { choreographer.get().removeFrameCallback(callback) }
        }
    }

    private fun onMain(action: () -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val failure = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync { try { action() } catch (problem: Throwable) { failure.set(problem) } }
        failure.get()?.let { throw it }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
    }
}

class ChrootWriteReviewUiInstrumentation : Instrumentation() {
    private var arguments: Bundle? = null
    private var touchCount = 0

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)

    override fun onStart() {
        val counts = Counts()
        var result: Result? = null
        var infrastructure: Throwable? = null
        try {
            val args = checkNotNull(arguments)
            require(args.keySet() == setOf("class", "mode", "confirmedScope")) { "Only fixed UI verification arguments are allowed" }
            require(args.getString("class") == TEST_CLASS && args.getString("mode") == MODE &&
                args.getString("confirmedScope") == SCOPE) { "Fixed UI verification class, mode and scope are required" }
            check(targetContext.packageName == "com.moli.debug")
            check(targetContext.applicationContext.javaClass == Application::class.java)
            check(active == null)
            active = this
            result = JUnitCore().apply { addListener(counts) }.run(Request.aClass(ChrootWriteReviewUiDeviceTest::class.java))
            check(counts.runFinished && result.runCount == TEST_COUNT && counts.started == TEST_COUNT && counts.finished == TEST_COUNT)
        } catch (failure: Throwable) {
            infrastructure = failure
        } finally {
            active = null
            arguments = null
        }
        val completed = infrastructure == null && result != null && counts.runFinished
        val failureCount = counts.failed + if (infrastructure == null) 0 else 1
        val successful = completed && result?.wasSuccessful() == true && failureCount == 0 &&
            counts.ignored == 0 && counts.assumptions == 0 && touchCount > 0
        finish(if (successful) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putBoolean("completed", completed)
            putBoolean("successful", successful)
            putString("verificationMode", MODE)
            putInt("expectedTestCount", TEST_COUNT)
            putInt("runCount", result?.runCount ?: counts.started)
            putInt("startedCount", counts.started)
            putInt("finishedCount", counts.finished)
            putInt("failureCount", failureCount)
            putInt("junitFailureCount", counts.failed)
            putInt("ignoreCount", counts.ignored)
            putInt("assumptionFailureCount", counts.assumptions)
            putInt("touchCount", touchCount)
            putBoolean("infrastructureFailure", infrastructure != null)
            putBoolean("syntheticRequestsOnly", true)
            putBoolean("rootUsed", false)
            putBoolean("rootSettingsChanged", false)
            putBoolean("mountUsed", false)
            putBoolean("networkUsed", false)
            putBoolean("fileWritesUsed", false)
            putString("stream", buildString {
                appendLine("CHROOT review UI [$MODE] ${if (successful) "PASSED" else "FAILED"}")
                appendLine("run=${result?.runCount ?: counts.started} finished=${counts.finished} failures=$failureCount ignored=${counts.ignored} assumptions=${counts.assumptions} touches=$touchCount")
                counts.failures.forEach { appendLine(it) }
                infrastructure?.let { appendLine(it.stackTraceToString().take(4_096)) }
            })
        })
    }

    internal fun recordTouch() { touchCount++ }

    private class Counts : RunListener() {
        var started = 0
        var finished = 0
        var failed = 0
        var ignored = 0
        var assumptions = 0
        var runFinished = false
        val failures = mutableListOf<String>()
        override fun testStarted(description: Description) { started++ }
        override fun testFinished(description: Description) { finished++ }
        override fun testIgnored(description: Description) { ignored++ }
        override fun testFailure(failure: Failure) { failed++; record(failure) }
        override fun testAssumptionFailure(failure: Failure) { assumptions++; record(failure) }
        override fun testRunFinished(result: Result) { runFinished = true }
        private fun record(failure: Failure) {
            if (failures.size < TEST_COUNT * 2) failures += "${failure.description.displayName}\n${failure.trace.take(4_096)}"
        }
    }

    companion object {
        private const val TEST_CLASS = "com.aicode.testing.ChrootWriteReviewUiDeviceTest"
        private const val MODE = "review-ui-v1"
        private const val SCOPE = "chroot-review-ui"
        private const val TEST_COUNT = 4
        @Volatile private var active: ChrootWriteReviewUiInstrumentation? = null
        internal fun requireActive(): ChrootWriteReviewUiInstrumentation = checkNotNull(active) { "Fixed review UI instrumentation is required" }
    }
}
