package com.aicode.feature.agent.presentation.component

import com.aicode.feature.agent.domain.container.chroot.ChrootPendingWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteOp
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class ChrootWriteReviewHostTest {
    private val review = ChrootWriteReview(1, ChrootWriteOp.PWRITE, 8, 4, "/test/file")
    private val shown = ChrootPendingWriteReview("first-chat", "first-launch", review)

    @Test
    fun clickDismissAndDisposeSubmitOnlyTheFirstChoice() {
        for (firstChoice in listOf(true, false)) {
            val calls = mutableListOf<Boolean>()
            val decision = DisplayedWriteReview(shown.sessionId, shown, { true }) { sessionId, request, allow ->
                assertEquals(shown.sessionId, sessionId)
                assertSame(shown, request)
                calls.add(allow)
            }
            decision.decide(firstChoice)
            decision.decide(!firstChoice)
            decision.decide(false)
            assertEquals(listOf(firstChoice), calls)
        }
    }

    @Test
    fun lateClickChecksCurrentForegroundAndCannotBeReplayedOnReturn() {
        var foreground = true
        val calls = mutableListOf<Boolean>()
        val decision = DisplayedWriteReview(shown.sessionId, shown, { foreground }) { _, _, allow -> calls.add(allow) }
        foreground = false
        decision.decide(true)
        foreground = true
        decision.decide(true)
        assertEquals(listOf(false), calls)
    }

    @Test
    fun staleDialogNeverDecidesForAnotherLaunchOrChatWithIdenticalDetails() {
        val nextLaunch = ChrootPendingWriteReview(shown.sessionId, "second-launch", review)
        val otherChat = ChrootPendingWriteReview("second-chat", "third-launch", review)
        val waiting = mutableListOf(shown, nextLaunch, otherChat)
        var attempts = 0
        val decision = DisplayedWriteReview(shown.sessionId, shown, { false }) { sessionId, request, allow ->
            attempts++
            assertEquals(shown.sessionId, sessionId)
            assertSame(shown, request)
            assertFalse(allow)
            waiting.remove(request)
        }
        waiting.remove(shown)
        decision.decide(true)
        decision.decide(false)
        assertEquals(1, attempts)
        assertEquals(listOf(nextLaunch, otherChat), waiting)
    }
}
