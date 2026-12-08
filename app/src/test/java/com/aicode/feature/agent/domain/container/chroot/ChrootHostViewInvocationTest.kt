package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootHostViewInvocationTest {
    private val sessionId = "session-one"
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId)
    private val instance = ChrootInstance("0123456789abcdef01234567", 5L, 19L, 1L)

    private fun capture(
        owner: RuntimeOwner = this.owner,
        binding: Any = Any(),
        checkCurrent: () -> Unit = {}
    ) = LocalRuntimeCapture(owner, "profile", 1L, instance, "/root/workspace", "/root", "a".repeat(64), binding, checkCurrent)

    @Test
    fun invocationIsAvailableUnderItsCoroutineContextKey() {
        val invocation = ChrootHostViewInvocation.forCall(capture(), sessionId) {}
        val context = EmptyCoroutineContext + invocation
        assertSame(invocation, context[ChrootHostViewInvocation])
        assertEquals(EmptyCoroutineContext, context.minusKey(ChrootHostViewInvocation))
    }

    @Test
    fun onlyOneConsumeSucceedsForTheCapturedObject() {
        val capture = capture()
        val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) {}
        assertTrue(invocation.consume(capture))
        assertFalse(invocation.consume(capture))
        assertFalse(invocation.consume(capture))
    }

    @Test
    fun concurrentConsumesAllowExactlyOneCall() {
        val capture = capture()
        val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) {}
        val release = CountDownLatch(1)
        val attempts = List(8) {
            CompletableFuture.supplyAsync {
                check(release.await(5L, TimeUnit.SECONDS))
                invocation.consume(capture)
            }
        }
        release.countDown()
        assertEquals(1, attempts.count { it.get(5L, TimeUnit.SECONDS) })
        assertFalse(invocation.consume(capture))
    }

    @Test
    fun differentCaptureIsRejectedEvenWithTheSameOwnerAndBinding() {
        val capture = capture()
        val lookalike = this.capture(binding = capture.binding)
        assertEquals(capture.owner, lookalike.owner)
        assertSame(capture.binding, lookalike.binding)
        assertNotSame(capture, lookalike)
        val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) {}
        assertThrows(IllegalArgumentException::class.java) { invocation.consume(lookalike) }
        assertTrue(invocation.consume(capture))
        assertThrows(IllegalArgumentException::class.java) { invocation.consume(lookalike) }
        assertFalse(invocation.consume(capture))
    }

    @Test
    fun foreignOwnerCaptureCannotConsumeTheInvocation() {
        val capture = capture()
        val foreign = this.capture(owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "other-session"), binding = capture.binding)
        val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) {}
        assertThrows(IllegalArgumentException::class.java) { invocation.consume(foreign) }
        assertTrue(invocation.consume(capture))
    }

    @Test
    fun forCallRequiresAnAgentOwnerFromTheExactSession() {
        for (kind in RuntimeOwnerKind.entries.filter { it != RuntimeOwnerKind.AGENT }) {
            val capture = capture(owner = RuntimeOwner(kind, sessionId))
            assertThrows(IllegalArgumentException::class.java) {
                ChrootHostViewInvocation.forCall(capture, sessionId) {}
            }
        }
        val capture = capture()
        for (otherSession in listOf("other-session", "", "$sessionId:call")) {
            assertThrows(IllegalArgumentException::class.java) {
                ChrootHostViewInvocation.forCall(capture, otherSession) {}
            }
        }
    }

    @Test
    fun forCallChecksBothCaptureAndInvocationLiveness() {
        val checks = mutableListOf<String>()
        val capture = capture { checks.add("capture") }
        val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) { checks.add("invocation") }
        assertEquals(listOf("capture", "invocation"), checks)
        checks.clear()
        assertTrue(invocation.consume(capture))
        assertEquals(listOf("invocation", "capture"), checks)
    }

    @Test
    fun forCallRejectsRevokedCaptureOrInvocation() {
        val revoked = IllegalStateException("Source is no longer current")
        val revokedCapture = capture { throw revoked }
        assertSame(revoked, assertThrows(IllegalStateException::class.java) {
            ChrootHostViewInvocation.forCall(revokedCapture, sessionId) {}
        })
        assertSame(revoked, assertThrows(IllegalStateException::class.java) {
            ChrootHostViewInvocation.forCall(capture(), sessionId) { throw revoked }
        })
    }

    @Test
    fun consumeRechecksRevocationEvenAfterAnEarlierConsume() {
        for (revokeCapture in listOf(false, true)) {
            for (alreadyConsumed in listOf(false, true)) {
                var captureCurrent = true
                var invocationCurrent = true
                val capture = capture { check(captureCurrent) }
                val invocation = ChrootHostViewInvocation.forCall(capture, sessionId) { check(invocationCurrent) }
                if (alreadyConsumed) assertTrue(invocation.consume(capture))
                if (revokeCapture) captureCurrent = false else invocationCurrent = false
                assertThrows(IllegalStateException::class.java) { invocation.consume(capture) }
                assertThrows(IllegalStateException::class.java) { invocation.consume(capture) }
            }
        }
    }
}
