package com.aicode.feature.agent.domain.container

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SftpChannelPoolTest {
    private class Fixture(initialLimit: Int = 3, idleTimeoutMillis: Long = 30_000) {
        class Channel {
            val client = mockk<SFTPClient>()
            var open = true
            var closes = 0
            var onClose: () -> Unit = {}

            init {
                every { client.close() } answers {
                    closes++
                    open = false
                    onClose()
                }
            }
        }

        val channels = mutableListOf<Channel>()
        var identity = RemoteConnectionIdentity(mockk<SSHClient>(), "/home/fixture")
        var now = 0L
        var opens = 0
        val opening = mutableListOf<RemoteConnectionIdentity>()
        var opener: suspend (RemoteConnectionIdentity) -> SFTPClient = { channel().client }
        var probe: (SFTPClient) -> Boolean = { client -> channels.single { it.client === client }.open }
        var identityCheck: (RemoteConnectionIdentity) -> Unit = { expected ->
            if (identity !== expected) throw CancellationException("fixture connection changed")
        }
        val pool = SftpChannelPool(
            openChannel = { expected ->
                opens++
                opening += expected
                opener(expected)
            },
            checkIdentity = { identityCheck(it) },
            isOpen = { probe(it) },
            nowMillis = { now },
            initialLimit = initialLimit,
            idleTimeoutMillis = idleTimeoutMillis
        )

        fun channel() = Channel().also { channels += it }
        fun closes(client: SFTPClient) = channels.single { it.client === client }.closes
    }

    @Test
    fun sequentialAcquireReusesTheSameClientAndIdentity() = runTest {
        val f = Fixture()
        val first = f.pool.acquire(f.identity)
        assertSame(f.identity, first.identity)
        first.close()
        val second = f.pool.acquire(f.identity)
        assertSame(first.client, second.client)
        assertEquals(1, f.opens)
        assertEquals(0, f.closes(first.client))
        second.close()
        f.pool.reset()
        assertEquals(1, f.closes(first.client))
    }

    @Test
    fun simultaneousBorrowersHaveDistinctClientsAndDefaultLimitIsThree() = runTest {
        val f = Fixture()
        val held = List(3) { f.pool.acquire(f.identity) }
        assertEquals(3, held.map { it.client }.toSet().size)
        val fourth = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertFalse(fourth.isCompleted)
        assertEquals(3, f.opens)
        held[1].close()
        val next = fourth.await()
        assertSame(held[1].client, next.client)
        next.close()
        held[0].close()
        held[2].close()
        f.pool.reset()
        assertTrue(f.channels.all { it.closes == 1 })
    }

    @Test
    fun queuedBorrowersReceiveReturnedChannelsInFifoOrder() = runTest {
        val f = Fixture(initialLimit = 1)
        val first = f.pool.acquire(f.identity)
        val order = mutableListOf<Int>()
        val second = async { f.pool.acquire(f.identity).also { order += 2 } }
        val third = async { f.pool.acquire(f.identity).also { order += 3 } }
        runCurrent()
        first.close()
        val secondLease = second.await()
        assertEquals(listOf(2), order)
        assertFalse(third.isCompleted)
        val fourth = async { f.pool.acquire(f.identity).also { order += 4 } }
        runCurrent()
        secondLease.close()
        val thirdLease = third.await()
        assertEquals(listOf(2, 3), order)
        assertFalse(fourth.isCompleted)
        thirdLease.close()
        val fourthLease = fourth.await()
        assertEquals(listOf(2, 3, 4), order)
        assertEquals(1, f.opens)
        fourthLease.close()
        f.pool.reset()
    }

    @Test
    fun queuedCancellationRemovesOnlyThatWaiter() = runTest {
        val f = Fixture(initialLimit = 1)
        val held = f.pool.acquire(f.identity)
        val cancelled = async { f.pool.acquire(f.identity) }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        assertTrue(cancelled.isCancelled)
        held.close()
        val lease = next.await()
        assertSame(held.client, lease.client)
        assertEquals(1, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun promptCancellationAfterHandoffReclaimsTheUnobservedEntry() = runTest {
        val f = Fixture(initialLimit = 1)
        val held = f.pool.acquire(f.identity)
        val cancelled = async { f.pool.acquire(f.identity) }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        held.close()
        cancelled.cancel()
        runCurrent()
        assertTrue(cancelled.isCancelled)
        val lease = next.await()
        assertSame(held.client, lease.client)
        assertEquals(0, f.closes(held.client))
        assertEquals(1, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun promptCancellationAfterReservationOfferDoesNotLeakCapacity() = runTest {
        val f = Fixture(initialLimit = 1)
        val gate = CompletableDeferred<Unit>()
        val failure = IOException("open rejected")
        var first = true
        f.opener = {
            if (first) {
                first = false
                gate.await()
                throw failure
            }
            f.channel().client
        }
        val failed = async { runCatching { f.pool.acquire(f.identity) }.exceptionOrNull() }
        val cancelled = async { f.pool.acquire(f.identity) }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        gate.complete(Unit)
        launch { cancelled.cancel() }
        runCurrent()
        assertSame(failure, failed.await())
        assertTrue(cancelled.isCancelled)
        val lease = next.await()
        assertEquals(2, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun factoryFailureRetainsItsCauseAndWakesTheNextWaiter() = runTest {
        val f = Fixture(initialLimit = 1)
        val gate = CompletableDeferred<Unit>()
        val failure = IOException("open rejected")
        var first = true
        f.opener = {
            if (first) {
                first = false
                gate.await()
                throw failure
            }
            f.channel().client
        }
        val failed = async { runCatching { f.pool.acquire(f.identity) }.exceptionOrNull() }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertFalse(next.isCompleted)
        assertEquals(1, f.opens)
        gate.complete(Unit)
        assertSame(failure, failed.await())
        val lease = next.await()
        assertEquals(2, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun factoryCancellationReleasesItsReservationAndWakesWaiters() = runTest {
        val f = Fixture(initialLimit = 1)
        val never = CompletableDeferred<SFTPClient>()
        var first = true
        f.opener = {
            if (first) {
                first = false
                never.await()
            } else f.channel().client
        }
        val cancelled = async { f.pool.acquire(f.identity) }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        assertTrue(cancelled.isCancelled)
        val lease = next.await()
        assertEquals(2, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun returnedFactoryClientIsClosedWhenCallerWasCancelledDuringOpen() = runTest {
        val f = Fixture(initialLimit = 1)
        val channel = f.channel()
        lateinit var cancelled: Job
        f.opener = {
            cancelled.cancel(CancellationException("cancel while opening"))
            channel.client
        }
        var delivered = false
        cancelled = launch(start = CoroutineStart.LAZY) {
            f.pool.acquire(f.identity)
            delivered = true
        }
        cancelled.start()
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertFalse(delivered)
        assertEquals(1, channel.closes)
        f.opener = { f.channel().client }
        val replacement = f.pool.acquire(f.identity)
        assertEquals(2, f.opens)
        replacement.close()
        f.pool.reset()
    }

    @Test
    fun nonCooperativeCancelledFactoryKeepsItsReservationUntilItReturns() = runTest {
        val f = Fixture(initialLimit = 1)
        val gate = CompletableDeferred<Unit>()
        val late = f.channel()
        var first = true
        f.opener = {
            if (first) {
                first = false
                withContext(NonCancellable) { gate.await() }
                late.client
            } else f.channel().client
        }
        val cancelled = async { f.pool.acquire(f.identity) }
        val next = async { f.pool.acquire(f.identity) }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        assertFalse(cancelled.isCompleted)
        assertFalse(next.isCompleted)
        assertEquals(1, f.opens)
        gate.complete(Unit)
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertEquals(1, late.closes)
        val lease = next.await()
        assertEquals(2, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun withContextFactoryProtectsHandleDiscardedByPromptCancellation() = runTest {
        val f = Fixture(initialLimit = 1)
        val channel = f.channel()
        val caller = StandardTestDispatcher(testScheduler)
        val opener = StandardTestDispatcher(testScheduler)
        val parent = Job()
        var delivered = false
        f.opener = {
            acquireSshResource(opener, close = { it: SFTPClient -> it.close() }) {
                launch(caller) { parent.cancel() }
                channel.client
            }
        }
        val cancelled = launch(caller + parent) {
            f.pool.acquire(f.identity)
            delivered = true
        }
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertFalse(delivered)
        assertEquals(1, channel.closes)
        f.opener = { f.channel().client }
        val replacement = f.pool.acquire(f.identity)
        replacement.close()
        f.pool.reset()
    }

    @Test
    fun resetClosesHeldEntriesAndRejectsQueuedRequests() = runTest {
        val f = Fixture(initialLimit = 2)
        val first = f.pool.acquire(f.identity)
        val second = f.pool.acquire(f.identity)
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.reset()
        runCurrent()
        assertEquals(1, f.closes(first.client))
        assertEquals(1, f.closes(second.client))
        assertTrue(queued.isCancelled)
        first.close()
        second.invalidate()
        assertTrue(f.channels.all { it.closes == 1 })
        val fresh = f.pool.acquire(f.identity)
        fresh.close()
        f.pool.reset()
        assertTrue(f.channels.all { it.closes == 1 })
    }

    @Test
    fun resetClosesIdleEntriesExactlyOnceAcrossRepeatedResets() = runTest {
        val f = Fixture()
        val held = List(3) { f.pool.acquire(f.identity) }
        held.forEach { it.close() }
        f.pool.reset()
        f.pool.reset()
        held.forEach { it.close(); it.invalidate() }
        assertTrue(f.channels.all { it.closes == 1 })
    }

    @Test
    fun resetDuringCreationRejectsLateClientWithoutTouchingNewEpoch() = runTest {
        val f = Fixture(initialLimit = 1)
        val gate = CompletableDeferred<Unit>()
        val late = f.channel()
        var first = true
        f.opener = {
            if (first) {
                first = false
                withContext(NonCancellable) { gate.await() }
                late.client
            } else f.channel().client
        }
        val old = async { f.pool.acquire(f.identity) }
        val oldQueued = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.reset()
        runCurrent()
        assertTrue(oldQueued.isCancelled)
        assertFalse(old.isCompleted)
        val fresh = f.pool.acquire(f.identity)
        val freshQueued = async { f.pool.acquire(f.identity) }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(1, late.closes)
        assertEquals(0, f.closes(fresh.client))
        assertFalse(freshQueued.isCompleted)
        assertEquals(2, f.opens)
        fresh.close()
        val reused = freshQueued.await()
        assertSame(fresh.client, reused.client)
        reused.close()
        f.pool.reset()
    }

    @Test
    fun resetAfterHandoffRejectsTheOfferedEntryBeforeDelivery() = runTest {
        val f = Fixture(initialLimit = 1)
        val held = f.pool.acquire(f.identity)
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        held.close()
        f.pool.reset()
        runCurrent()
        assertTrue(queued.isCancelled)
        assertEquals(1, f.closes(held.client))
        val fresh = f.pool.acquire(f.identity)
        assertFalse(fresh.client === held.client)
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun oldLeaseReleaseCannotReturnAResetChannelToTheNewPool() = runTest {
        val f = Fixture(initialLimit = 1)
        val old = f.pool.acquire(f.identity)
        f.pool.reset()
        val fresh = f.pool.acquire(f.identity)
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        old.close()
        runCurrent()
        assertFalse(queued.isCompleted)
        assertEquals(0, f.closes(fresh.client))
        fresh.close()
        val next = queued.await()
        assertSame(fresh.client, next.client)
        next.close()
        f.pool.reset()
        assertEquals(1, f.closes(old.client))
    }

    @Test
    fun identityAbaWithSameTransportHomeAndGenerationCannotReuseOldEntry() = runTest {
        val f = Fixture(initialLimit = 1)
        val owner = mockk<SSHClient>()
        val generation = UUID.randomUUID()
        val oldIdentity = RemoteConnectionIdentity(owner, "/same", generation)
        f.identity = oldIdentity
        val old = f.pool.acquire(oldIdentity)
        val queued = async { f.pool.acquire(oldIdentity) }
        runCurrent()
        f.identity = RemoteConnectionIdentity(owner, "/other")
        f.identity = RemoteConnectionIdentity(owner, "/same", generation)
        val fresh = f.pool.acquire(f.identity)
        runCurrent()
        assertTrue(queued.isCancelled)
        assertEquals(1, f.closes(old.client))
        assertFalse(old.client === fresh.client)
        assertTrue(runCatching { f.pool.acquire(oldIdentity) }.exceptionOrNull() is CancellationException)
        old.close()
        assertEquals(0, f.closes(fresh.client))
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun identityChangeDuringFactoryClosesOnlyTheLateOldClient() = runTest {
        val f = Fixture(initialLimit = 1)
        val oldIdentity = f.identity
        val gate = CompletableDeferred<Unit>()
        val late = f.channel()
        f.opener = { expected ->
            if (expected === oldIdentity) {
                withContext(NonCancellable) { gate.await() }
                late.client
            } else f.channel().client
        }
        val old = async { f.pool.acquire(oldIdentity) }
        runCurrent()
        f.identity = RemoteConnectionIdentity(oldIdentity.owner, oldIdentity.home, oldIdentity.generation)
        val fresh = f.pool.acquire(f.identity)
        gate.complete(Unit)
        runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(1, late.closes)
        assertEquals(0, f.closes(fresh.client))
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun identityCheckAfterProbePreventsDeliveryAndClosesTheStaleEntry() = runTest {
        val f = Fixture(initialLimit = 1)
        val oldIdentity = f.identity
        f.probe = {
            f.identity = RemoteConnectionIdentity(oldIdentity.owner, oldIdentity.home)
            true
        }
        val failure = runCatching { f.pool.acquire(oldIdentity) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, f.channels.single().closes)
        f.probe = { true }
        val fresh = f.pool.acquire(f.identity)
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun resetDuringProbeClosesTheOwnedEntryAndPreventsLeaseDelivery() = runTest {
        val f = Fixture(initialLimit = 1)
        f.probe = {
            f.pool.reset()
            true
        }
        val failure = runCatching { f.pool.acquire(f.identity) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, f.channels.single().closes)
        f.probe = { true }
        val fresh = f.pool.acquire(f.identity)
        assertEquals(2, f.opens)
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun staleQueuedIdentityIsRejectedWhenAChannelReturns() = runTest {
        val f = Fixture(initialLimit = 1)
        val oldIdentity = f.identity
        val held = f.pool.acquire(oldIdentity)
        val queued = async { f.pool.acquire(oldIdentity) }
        runCurrent()
        f.identity = RemoteConnectionIdentity(oldIdentity.owner, oldIdentity.home)
        held.close()
        runCurrent()
        assertTrue(queued.isCancelled)
        val fresh = f.pool.acquire(f.identity)
        assertEquals(1, f.closes(held.client))
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun increasingLimitOffersReservationsToQueuedRequestsWithoutPolling() = runTest {
        val f = Fixture(initialLimit = 1)
        val held = f.pool.acquire(f.identity)
        val second = async { f.pool.acquire(f.identity) }
        val third = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.updateLimit(2)
        runCurrent()
        val next = second.await()
        assertFalse(third.isCompleted)
        assertEquals(2, f.opens)
        held.close()
        val last = third.await()
        assertSame(held.client, last.client)
        next.close()
        last.close()
        f.pool.reset()
    }

    @Test
    fun decreasingLimitClosesExcessIdleEntriesImmediately() = runTest {
        val f = Fixture()
        val held = List(3) { f.pool.acquire(f.identity) }
        held.forEach { it.close() }
        f.pool.updateLimit(1)
        assertEquals(2, f.channels.count { it.closes == 1 })
        val remaining = f.pool.acquire(f.identity)
        assertEquals(3, f.opens)
        assertEquals(0, f.closes(remaining.client))
        remaining.close()
        f.pool.reset()
        assertTrue(f.channels.all { it.closes == 1 })
    }

    @Test
    fun decreasingLimitDefersBorrowedClosureUntilReturn() = runTest {
        val f = Fixture()
        val held = List(3) { f.pool.acquire(f.identity) }
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.updateLimit(1)
        assertTrue(f.channels.all { it.closes == 0 })
        held[0].close()
        runCurrent()
        assertEquals(1, f.closes(held[0].client))
        assertFalse(queued.isCompleted)
        held[1].close()
        runCurrent()
        assertEquals(1, f.closes(held[1].client))
        assertFalse(queued.isCompleted)
        held[2].close()
        val lease = queued.await()
        assertSame(held[2].client, lease.client)
        assertEquals(3, f.opens)
        lease.close()
        f.pool.reset()
    }

    @Test
    fun creatingReservationsCountTowardLimitAndShrinkWithoutNegativeBudget() = runTest {
        val f = Fixture(initialLimit = 2)
        val gates = List(2) { CompletableDeferred<Unit>() }
        val created = List(2) { f.channel() }
        var index = 0
        f.opener = {
            val current = index++
            if (current < 2) {
                gates[current].await()
                created[current].client
            } else f.channel().client
        }
        val first = async { f.pool.acquire(f.identity) }
        val second = async { f.pool.acquire(f.identity) }
        val third = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertEquals(2, f.opens)
        f.pool.updateLimit(1)
        gates[0].complete(Unit)
        val firstLease = first.await()
        firstLease.close()
        runCurrent()
        assertEquals(1, created[0].closes)
        assertFalse(third.isCompleted)
        assertEquals(2, f.opens)
        gates[1].complete(Unit)
        val secondLease = second.await()
        secondLease.close()
        val thirdLease = third.await()
        assertSame(created[1].client, thirdLease.client)
        assertEquals(2, f.opens)
        thirdLease.close()
        f.pool.reset()
    }

    @Test
    fun shrinkingThenIncreasingWhileCreatingWakesWaitersWithinTheNewLimit() = runTest {
        val f = Fixture(initialLimit = 1)
        val gate = CompletableDeferred<Unit>()
        var first = true
        f.opener = {
            if (first) {
                first = false
                gate.await()
            }
            f.channel().client
        }
        val creating = async { f.pool.acquire(f.identity) }
        val second = async { f.pool.acquire(f.identity) }
        val third = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.updateLimit(2)
        runCurrent()
        val secondLease = second.await()
        assertEquals(2, f.opens)
        f.pool.updateLimit(1)
        secondLease.close()
        runCurrent()
        assertFalse(third.isCompleted)
        f.pool.updateLimit(2)
        val thirdLease = third.await()
        assertEquals(3, f.opens)
        gate.complete(Unit)
        val firstLease = creating.await()
        thirdLease.close()
        firstLease.close()
        f.pool.reset()
    }

    @Test
    fun invalidationClosesOnlyThatLeaseAndMakesCapacityAvailable() = runTest {
        val f = Fixture(initialLimit = 2)
        val failed = f.pool.acquire(f.identity)
        val healthy = f.pool.acquire(f.identity)
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        failed.invalidate()
        val replacement = queued.await()
        assertEquals(1, f.closes(failed.client))
        assertEquals(0, f.closes(healthy.client))
        assertFalse(failed.client === replacement.client)
        assertFalse(healthy.client === replacement.client)
        assertEquals(3, f.opens)
        failed.close()
        failed.invalidate()
        assertEquals(1, f.closes(failed.client))
        healthy.close()
        replacement.close()
        f.pool.reset()
    }

    @Test
    fun releaseAndInvalidateAreIdempotentEvenAfterClientIsBorrowedAgain() = runTest {
        val f = Fixture(initialLimit = 1)
        val old = f.pool.acquire(f.identity)
        old.close()
        val current = f.pool.acquire(f.identity)
        old.close()
        old.invalidate()
        assertEquals(0, f.closes(current.client))
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertFalse(queued.isCompleted)
        current.close()
        val next = queued.await()
        next.invalidate()
        next.close()
        next.invalidate()
        assertEquals(1, f.closes(next.client))
        f.pool.reset()
    }

    @Test
    fun externallyClosedIdleClientIsReplacedBeforeDelivery() = runTest {
        val f = Fixture(initialLimit = 1)
        val old = f.pool.acquire(f.identity)
        old.close()
        f.channels.single().open = false
        val replacement = f.pool.acquire(f.identity)
        assertFalse(old.client === replacement.client)
        assertEquals(1, f.closes(old.client))
        assertEquals(2, f.opens)
        replacement.close()
        f.pool.reset()
    }

    @Test
    fun failedProbeRetainsItsCauseAndClosesOnlyTheFaultyChannel() = runTest {
        val f = Fixture(initialLimit = 1)
        val failure = IOException("channel probe failed")
        f.probe = { throw failure }
        assertSame(failure, runCatching { f.pool.acquire(f.identity) }.exceptionOrNull())
        assertEquals(1, f.channels.single().closes)
        f.probe = { true }
        val healthy = f.pool.acquire(f.identity)
        healthy.close()
        f.pool.reset()
    }

    @Test
    fun cancellingProbeIsPropagatedAndItsEntryIsClosed() = runTest {
        val f = Fixture(initialLimit = 1)
        val cancellation = CancellationException("probe cancelled")
        f.probe = { throw cancellation }
        assertSame(cancellation, runCatching { f.pool.acquire(f.identity) }.exceptionOrNull())
        assertEquals(1, f.channels.single().closes)
        f.probe = { true }
        val healthy = f.pool.acquire(f.identity)
        healthy.close()
        f.pool.reset()
    }

    @Test
    fun sweepClosesOneTimedOutIdleEntryPerCallAndRetainsOne() = runTest {
        val f = Fixture()
        val held = List(3) { f.pool.acquire(f.identity) }
        held.forEach { it.close() }
        f.now = 29_999
        f.pool.sweepIdle()
        assertTrue(f.channels.all { it.closes == 0 })
        f.now = 30_000
        f.pool.sweepIdle()
        assertEquals(1, f.channels.count { it.closes == 1 })
        f.pool.sweepIdle()
        assertEquals(2, f.channels.count { it.closes == 1 })
        repeat(5) { f.pool.sweepIdle() }
        assertEquals(2, f.channels.count { it.closes == 1 })
        val retained = f.pool.acquire(f.identity)
        assertEquals(3, f.opens)
        retained.close()
        f.pool.reset()
    }

    @Test
    fun idleTimeoutStartsOnReturnAndSweepDoesNotCloseBorrowedClients() = runTest {
        val f = Fixture(initialLimit = 2, idleTimeoutMillis = 10)
        val borrowed = f.pool.acquire(f.identity)
        val returned = f.pool.acquire(f.identity)
        f.now = 100
        returned.close()
        f.now = 109
        f.pool.sweepIdle()
        assertEquals(0, f.closes(returned.client))
        f.now = 110
        f.pool.sweepIdle()
        assertEquals(1, f.closes(returned.client))
        assertEquals(0, f.closes(borrowed.client))
        borrowed.close()
        f.now = 1_000
        f.pool.sweepIdle()
        assertEquals(0, f.closes(borrowed.client))
        f.pool.reset()
    }

    @Test
    fun invalidLimitsAreRejectedWithoutChangingTheActivePool() = runTest {
        assertTrue(runCatching { Fixture(initialLimit = 0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { Fixture(idleTimeoutMillis = -1) }.exceptionOrNull() is IllegalArgumentException)
        val f = Fixture(initialLimit = 1)
        val held = f.pool.acquire(f.identity)
        assertTrue(runCatching { f.pool.updateLimit(0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { f.pool.updateLimit(-1) }.exceptionOrNull() is IllegalArgumentException)
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertFalse(queued.isCompleted)
        held.close()
        queued.await().close()
        f.pool.reset()
    }

    @Test
    fun factoryProbeCloseAndUnconfinedHandoffRunOutsideTheStateLock() = runTest {
        val f = Fixture(initialLimit = 1)
        val lock = SftpChannelPool::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(f.pool)
        val checks = mutableListOf<Boolean>()
        f.opener = {
            checks += Thread.holdsLock(lock)
            f.channel().also { channel ->
                channel.onClose = { checks += Thread.holdsLock(lock) }
            }.client
        }
        f.probe = {
            checks += Thread.holdsLock(lock)
            true
        }
        val held = f.pool.acquire(f.identity)
        val handed = CompletableDeferred<Unit>()
        val waiter = launch(UnconfinedTestDispatcher(testScheduler)) {
            f.pool.acquire(f.identity).invalidate()
            handed.complete(Unit)
        }
        assertFalse(handed.isCompleted)
        held.close()
        handed.await()
        waiter.join()
        assertTrue(checks.isNotEmpty())
        assertTrue(checks.none { it })
        assertEquals(1, f.channels.single().closes)
        f.pool.reset()
    }

    @Test
    fun closingFailureDoesNotBlockResetCleanupOrQueuedCancellation() = runTest {
        val f = Fixture(initialLimit = 2)
        val first = f.pool.acquire(f.identity)
        val second = f.pool.acquire(f.identity)
        f.channels[0].onClose = { throw IOException("close failed") }
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        f.pool.reset()
        runCurrent()
        assertTrue(queued.isCancelled)
        assertEquals(1, f.closes(first.client))
        assertEquals(1, f.closes(second.client))
        val fresh = f.pool.acquire(f.identity)
        fresh.close()
        f.pool.reset()
    }

    @Test
    fun repeatedCloseCancellationStillClosesEveryEntryAndRejectsWaiters() = runTest {
        val f = Fixture(initialLimit = 2)
        val first = f.pool.acquire(f.identity)
        val second = f.pool.acquire(f.identity)
        val cancellation = CancellationException("shared close cancellation")
        f.channels.forEach { it.onClose = { throw cancellation } }
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertSame(cancellation, runCatching { f.pool.reset() }.exceptionOrNull())
        runCurrent()
        assertTrue(queued.isCancelled)
        assertEquals(1, f.closes(first.client))
        assertEquals(1, f.closes(second.client))
        f.pool.reset()
    }

    @Test
    fun cancellationFromCloseIsPropagatedAfterOtherResourcesAndWaitersAreHandled() = runTest {
        val f = Fixture(initialLimit = 2)
        val first = f.pool.acquire(f.identity)
        val second = f.pool.acquire(f.identity)
        val cancellation = CancellationException("close cancelled")
        f.channels[0].onClose = { throw cancellation }
        val queued = async { f.pool.acquire(f.identity) }
        runCurrent()
        assertSame(cancellation, runCatching { f.pool.reset() }.exceptionOrNull())
        runCurrent()
        assertTrue(queued.isCancelled)
        assertEquals(1, f.closes(first.client))
        assertEquals(1, f.closes(second.client))
        val fresh = f.pool.acquire(f.identity)
        fresh.close()
        f.pool.reset()
    }
}
