package com.aicode.feature.agent.domain.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderRequestConcurrencyLimiterTest {
    private val limiter = ProviderRequestConcurrencyLimiter()

    @Test fun sameProviderUsesFifoAndReportsActiveAndOlderWaiters() = runTest {
        val release = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { release.await() }
        }
        val order = mutableListOf<Int>()
        val ahead = mutableListOf<Int>()
        val jobs = (1..3).map { index ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                limiter.withPermit("p", 1, onQueued = { ahead += it }) { order += index }
            }
        }
        assertEquals(listOf(1, 2, 3), ahead)
        assertTrue(order.isEmpty())
        release.complete(Unit)
        holder.join()
        jobs.forEach { it.join() }
        assertEquals(listOf(1, 2, 3), order)
    }

    @Test fun providersDoNotBlockEachOther() = runTest {
        val release = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("first", 1) { release.await() }
        }
        var admitted = false
        limiter.withPermit("second", 1, onQueued = { throw AssertionError("Different provider queued") }) {
            admitted = true
        }
        assertTrue(admitted)
        holder.cancelAndJoin()
    }

    @Test fun zeroLimitAllowsAllAndCallsAdmissionBeforeEveryBlock() = runTest {
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val jobs = (1..4).map { index ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                limiter.withPermit("p", 0,
                    onQueued = { throw AssertionError("Unlimited request queued") },
                    onAdmitted = { events += "admit-$index" }) {
                    events += "block-$index"
                    release.await()
                }
            }
        }
        assertEquals((1..4).flatMap { listOf("admit-$it", "block-$it") }, events)
        release.complete(Unit)
        jobs.forEach { it.join() }
    }

    @Test fun blankProviderIgnoresLimitAndAlwaysCallsAdmission() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("", 1) { awaitCancellation() }
        }
        val events = mutableListOf<String>()
        limiter.withPermit("", 1, onQueued = { throw AssertionError("Blank id queued") },
            onAdmitted = { events += "admitted" }) { events += "block" }
        assertEquals(listOf("admitted", "block"), events)
        holder.cancelAndJoin()
    }

    @Test fun capacityNReservesEverySlotUntilItsBlockFinishes() = runTest {
        val release = List(4) { CompletableDeferred<Unit>() }
        val admitted = mutableListOf<Int>()
        var active = 0
        var peak = 0
        val jobs = (0..3).map { index ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                limiter.withPermit("p", 2, onAdmitted = { admitted += index }) {
                    active++
                    peak = maxOf(peak, active)
                    try { release[index].await() } finally { active-- }
                }
            }
        }
        assertEquals(listOf(0, 1), admitted)
        release[0].complete(Unit)
        runCurrent()
        assertEquals(listOf(0, 1, 2), admitted)
        release[1].complete(Unit)
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3), admitted)
        release.forEach { it.complete(Unit) }
        jobs.forEach { it.join() }
        assertEquals(2, peak)
        assertEquals(0, active)
    }

    @Test fun cancelledQueuedRequestIsRemovedWithoutLosingFollowingWaiter() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { awaitCancellation() }
        }
        var cancelledBlock = false
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { cancelledBlock = true }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 42 } }
        cancelled.cancelAndJoin()
        assertFalse(next.isCompleted)
        holder.cancelAndJoin()
        assertEquals(42, next.await())
        assertFalse(cancelledBlock)
    }

    @Test fun cancellationExactlyAfterGrantReleasesReservedSlot() = runTest {
        val release = CompletableDeferred<Unit>()
        lateinit var cancelled: Job
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { release.await() }
            cancelled.cancel()
        }
        var cancelledBlock = false
        cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { cancelledBlock = true }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 7 } }
        release.complete(Unit)
        holder.join()
        cancelled.join()
        assertEquals(7, next.await())
        assertFalse(cancelledBlock)
    }

    @Test fun cancellationWhileQueueCallbackIsSuspendedAfterGrantDoesNotLeak() = runTest {
        val callback = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { awaitCancellation() }
        }
        var blockRan = false
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1, onQueued = { callback.await() }) { blockRan = true }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 9 } }
        holder.cancelAndJoin()
        assertFalse(next.isCompleted)
        queued.cancelAndJoin()
        assertEquals(9, next.await())
        assertFalse(blockRan)
    }

    @Test fun queueCallbackFailureRemovesWaiterAndPreservesFifo() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { awaitCancellation() }
        }
        val failure = IllegalArgumentException("queue callback")
        val actual = runCatching {
            limiter.withPermit("p", 1, onQueued = { throw failure }) { error("Must not run") }
        }.exceptionOrNull()
        assertSame(failure, actual)
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 11 } }
        assertFalse(next.isCompleted)
        holder.cancelAndJoin()
        assertEquals(11, next.await())
    }

    @Test fun queueCallbackFailureAfterGrantReleasesExactlyOneSlot() = runTest {
        val callback = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { awaitCancellation() }
        }
        val failure = IllegalStateException("granted queue callback")
        val failed = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                limiter.withPermit("p", 1, onQueued = { callback.await(); throw failure }) { error("Must not run") }
            }.exceptionOrNull()
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 13 } }
        holder.cancelAndJoin()
        assertFalse(next.isCompleted)
        callback.complete(Unit)
        assertSame(failure, failed.await())
        assertEquals(13, next.await())
    }

    @Test fun admissionCallbackFailureReleasesImmediateQueuedUnlimitedAndBlankRequests() = runTest {
        for ((id, limit) in listOf("immediate" to 1, "unlimited" to 0, "" to 1)) {
            val failure = IllegalStateException("admit")
            assertSame(failure, runCatching {
                limiter.withPermit(id, limit, onAdmitted = { throw failure }) { error("Must not run") }
            }.exceptionOrNull())
            assertEquals(17, limiter.withPermit(id, limit) { 17 })
        }
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("queued", 1) { awaitCancellation() }
        }
        val failure = IllegalStateException("queued admission")
        val failed = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                limiter.withPermit("queued", 1, onAdmitted = { throw failure }) { error("Must not run") }
            }.exceptionOrNull()
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("queued", 1) { 19 } }
        holder.cancelAndJoin()
        assertSame(failure, failed.await())
        assertEquals(19, next.await())
    }

    @Test fun cancellationDuringAdmissionCallbackReleasesSlotBeforeBlock() = runTest {
        var blockRan = false
        val admitting = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1, onAdmitted = { awaitCancellation() }) { blockRan = true }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 21 } }
        assertFalse(next.isCompleted)
        admitting.cancelAndJoin()
        assertEquals(21, next.await())
        assertFalse(blockRan)
    }

    @Test fun blockFailureAndCancellationReleaseSlots() = runTest {
        val failure = IllegalStateException("network failure")
        assertSame(failure, runCatching { limiter.withPermit("p", 1) { throw failure } }.exceptionOrNull())
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { awaitCancellation() }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 23 } }
        assertFalse(next.isCompleted)
        holder.cancelAndJoin()
        assertEquals(23, next.await())
    }

    @Test fun increasingLimitDrainsExistingQueueBeforeNewCaller() = runTest {
        val admitted = mutableListOf<Int>()
        val release = List(4) { CompletableDeferred<Unit>() }
        fun request(index: Int, limit: Int) = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", limit) { admitted += index; release[index].await() }
        }
        val jobs = listOf(request(0, 1), request(1, 1), request(2, 1), request(3, 2))
        runCurrent()
        assertEquals(listOf(0, 1), admitted)
        release[0].complete(Unit)
        runCurrent()
        assertEquals(listOf(0, 1, 2), admitted)
        release[1].complete(Unit)
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3), admitted)
        release.forEach { it.complete(Unit) }
        jobs.forEach { it.join() }
    }

    @Test fun loweringLimitRetainsActiveRequestsAndDoesNotReplaceGate() = runTest {
        val release = List(3) { CompletableDeferred<Unit>() }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 2) { release[0].await() } }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 2) { release[1].await() } }
        var thirdStarted = false
        val third = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", 1) { thirdStarted = true; release[2].await() }
        }
        assertFalse(thirdStarted)
        release[0].complete(Unit)
        first.join()
        runCurrent()
        assertFalse(thirdStarted)
        assertTrue(second.isActive)
        release[1].complete(Unit)
        second.join()
        runCurrent()
        assertTrue(thirdStarted)
        val fourth = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 29 } }
        assertFalse(fourth.isCompleted)
        release[2].complete(Unit)
        third.join()
        assertEquals(29, fourth.await())
    }

    @Test fun switchingToUnlimitedAdmitsQueueAndLaterLimitCountsExistingActiveRequests() = runTest {
        val release = List(3) { CompletableDeferred<Unit>() }
        val admitted = mutableListOf<Int>()
        fun request(index: Int, limit: Int) = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("p", limit) { admitted += index; release[index].await() }
        }
        val jobs = listOf(request(0, 1), request(1, 1), request(2, 0))
        runCurrent()
        assertEquals(setOf(0, 1, 2), admitted.toSet())
        val limited = async(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit("p", 1) { 31 } }
        release[0].complete(Unit)
        release[1].complete(Unit)
        runCurrent()
        assertFalse(limited.isCompleted)
        release[2].complete(Unit)
        jobs.forEach { it.join() }
        assertEquals(31, limited.await())
    }
}
