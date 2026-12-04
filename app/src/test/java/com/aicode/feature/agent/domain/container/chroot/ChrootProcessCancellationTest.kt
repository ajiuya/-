package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeStopReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootProcessCancellationTest {
    @Test
    fun parentCancellationBeforeHandoffClaimsStopAndCannotBeRetained() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        owner.cancel()
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
        assertTrue(runCatching { registration.retainForTerminal {} }.exceptionOrNull() is CancellationException)
        registration.stop(LocalRuntimeStopReason.TERMINAL_CLOSED)
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
    }

    @Test
    fun alreadyCancelledParentStopsDuringRegistrationWithoutPublishingAHandoff() = runTest {
        val owner = Job().apply { cancel() }
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
        assertTrue(runCatching { registration.retainForTerminal {} }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun parentCancellationAfterHandoffDoesNotStopButExplicitCloseStillStopsOnce() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        var checks = 0
        registration.retainForTerminal { checks++ }
        assertEquals(1, checks)
        owner.cancel()
        assertTrue(stops.isEmpty())
        registration.stop(LocalRuntimeStopReason.TERMINAL_CLOSED)
        registration.stop(LocalRuntimeStopReason.REQUESTED)
        assertEquals(listOf(LocalRuntimeStopReason.TERMINAL_CLOSED), stops)
    }

    @Test
    fun cancellationDuringHandoffValidationWinsWithoutRevivingTheStoppedTask() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        val failure = runCatching { registration.retainForTerminal { owner.cancel() } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
        assertTrue(runCatching { registration.retainForTerminal {} }.exceptionOrNull() is CancellationException)
    }

    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun concurrentCancellationDuringValidationCannotBeDisposedAsATerminalHandoff() = runTest {
        val owner = Job()
        val cancelling = CountDownLatch(1)
        val firstHook = owner.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cancelling.countDown() }
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        val executor = Executors.newSingleThreadExecutor()
        var cancellation: java.util.concurrent.Future<*>? = null
        try {
            val failure = runCatching {
                registration.retainForTerminal {
                    cancellation = executor.submit { owner.cancel() }
                    assertTrue(cancelling.await(5, TimeUnit.SECONDS))
                }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            requireNotNull(cancellation).get(5, TimeUnit.SECONDS)
            assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
            assertTrue(runCatching { registration.retainForTerminal {} }.exceptionOrNull() is CancellationException)
        } finally {
            firstHook.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun explicitCloseDuringHandoffValidationClaimsStopBeforeOwnershipCanChange() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        val failure = runCatching {
            registration.retainForTerminal { registration.stop(LocalRuntimeStopReason.TERMINAL_CLOSED) }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf(LocalRuntimeStopReason.TERMINAL_CLOSED), stops)
        owner.cancel()
        assertEquals(1, stops.size)
    }

    @Test
    fun rejectedSourceValidationKeepsCallerCancellationAttachedUntilCleanup() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        val failure = runCatching {
            registration.retainForTerminal { throw CancellationException("source revoked") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        owner.cancel()
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
    }

    @Test
    fun cancellationWithoutHandoffStillStopsStdioOrFileWorkerOwnership() = runTest {
        val owner = Job()
        val stops = mutableListOf<LocalRuntimeStopReason>()
        val registration = ChrootProcessCancellation(owner, stops::add)
        owner.cancel()
        assertEquals(listOf(LocalRuntimeStopReason.CALLER_CANCELLED), stops)
        registration.dispose()
    }
}
