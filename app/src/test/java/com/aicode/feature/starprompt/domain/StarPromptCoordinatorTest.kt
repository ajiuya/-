package com.aicode.feature.starprompt.domain

import com.aicode.feature.starprompt.data.StarPromptRecord
import com.aicode.feature.starprompt.data.StarPromptRepository
import com.aicode.feature.starprompt.data.StarPromptStatus
import com.aicode.feature.starprompt.data.StarPromptStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StarPromptCoordinatorTest {
    private class FakeStore(initial: StarPromptRecord = StarPromptRecord()) : StarPromptStore {
        val state = MutableStateFlow(initial)
        override val recordFlow: Flow<StarPromptRecord> = state
        val durations = mutableListOf<Long>()
        var actionStarted = 0
        var actionBarrier: CompletableDeferred<Unit>? = null
        var deferPublication = false
        var unpublished: StarPromptRecord? = null
        var cancelAction = false
        var durationBarrier: CompletableDeferred<Unit>? = null

        override suspend fun addForegroundDuration(deltaMs: Long) {
            durationBarrier?.await()
            durations += deltaMs
            state.update {
                if (it.status != StarPromptStatus.TRACKING) it else it.copy(
                    accumulatedForegroundMs = (it.accumulatedForegroundMs + deltaMs)
                        .coerceAtMost(StarPromptRepository.TRIGGER_FOREGROUND_MS)
                )
            }
        }

        private suspend fun write(transform: (StarPromptRecord) -> StarPromptRecord) {
            actionStarted++
            actionBarrier?.await()
            if (cancelAction) throw CancellationException("Cancelled test write")
            val next = transform(state.value)
            if (deferPublication) unpublished = next else state.value = next
        }

        override suspend fun markSnoozed(nowMs: Long) = write {
            if (it.status == StarPromptStatus.STARRED || it.status == StarPromptStatus.DISMISSED) it else it.copy(
                status = StarPromptStatus.SNOOZED,
                snoozeCount = it.snoozeCount + 1,
                nextPromptAtMs = nowMs + StarPromptRepository.snoozeDelayMsFor(it.snoozeCount)
            )
        }

        override suspend fun markStarred() = write { it.copy(status = StarPromptStatus.STARRED) }
        override suspend fun markDismissed() = write { it.copy(status = StarPromptStatus.DISMISSED) }
    }

    private fun readyRecord() = StarPromptRecord(
        accumulatedForegroundMs = StarPromptRepository.TRIGGER_FOREGROUND_MS
    )

    private fun gate() = StarPromptUiGate(
        agreementAccepted = true,
        onboardingActive = false,
        currentRoute = StarPromptUiGate.CHAT_ROUTE,
        activityResumed = true
    )

    private fun TestScope.create(
        store: FakeStore,
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(true),
        busy: Flow<Boolean> = MutableStateFlow(false),
        wallClock: () -> Long = { 1_700_000_000_000L + testScheduler.currentTime }
    ) = StarPromptCoordinator(
        store = store,
        aiBusyFlow = busy,
        isForegroundFlow = foreground,
        scope = backgroundScope,
        elapsedRealtimeMs = { testScheduler.currentTime },
        wallClockMs = wallClock
    ).also { it.updateUiGate(gate()) }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `foreground accumulates across sessions and excludes background time`() = runTest {
        val store = FakeStore()
        val foreground = MutableStateFlow(true)
        val coordinator = create(store, foreground)
        runCurrent()
        advance(2L * 60 * 60 * 1_000)
        foreground.value = false
        runCurrent()
        assertEquals(2L * 60 * 60 * 1_000, store.state.value.accumulatedForegroundMs)
        advance(5L * StarPromptRepository.DAY_MS)
        assertFalse(coordinator.dialogVisible.value)
        assertEquals(2L * 60 * 60 * 1_000, store.state.value.accumulatedForegroundMs)
        foreground.value = true
        runCurrent()
        advance(60L * 60 * 1_000 - 1)
        assertFalse(coordinator.dialogVisible.value)
        advance(1)
        assertFalse(coordinator.dialogVisible.value)
        advance(1_499)
        assertFalse(coordinator.dialogVisible.value)
        advance(1)
        assertTrue(coordinator.dialogVisible.value)
    }

    @Test
    fun `persists every 30 seconds and flushes the remainder on background`() = runTest {
        val store = FakeStore()
        val foreground = MutableStateFlow(true)
        create(store, foreground)
        runCurrent()
        advance(29_999)
        assertTrue(store.durations.isEmpty())
        advance(1)
        assertEquals(listOf(30_000L), store.durations)
        advance(12_345)
        foreground.value = false
        runCurrent()
        assertEquals(listOf(30_000L, 12_345L), store.durations)
        advance(120_000)
        assertEquals(42_345L, store.state.value.accumulatedForegroundMs)
        foreground.value = true
        runCurrent()
        advance(30_000)
        assertEquals(72_345L, store.state.value.accumulatedForegroundMs)
    }

    @Test
    fun `pending foreground writes survive background without double counting`() = runTest {
        val store = FakeStore().apply { durationBarrier = CompletableDeferred() }
        val foreground = MutableStateFlow(true)
        create(store, foreground)
        runCurrent()
        advance(45_000)
        foreground.value = false
        runCurrent()
        advance(120_000)
        assertEquals(0L, store.state.value.accumulatedForegroundMs)
        store.durationBarrier!!.complete(Unit)
        runCurrent()
        assertEquals(45_000L, store.state.value.accumulatedForegroundMs)
        assertEquals(listOf(30_000L, 15_000L), store.durations)
    }

    @Test
    fun `automatic prompt requires fresh foreground settle and continuous idle debounce`() = runTest {
        val store = FakeStore(readyRecord())
        val foreground = MutableStateFlow(true)
        val busy = MutableStateFlow(false)
        val coordinator = create(store, foreground, busy)
        runCurrent()
        advance(29_999)
        assertFalse(coordinator.dialogVisible.value)
        advance(1)
        advance(1_000)
        busy.value = true
        runCurrent()
        advance(1_000)
        assertFalse(coordinator.dialogVisible.value)
        busy.value = false
        runCurrent()
        advance(1_499)
        assertFalse(coordinator.dialogVisible.value)
        advance(1)
        assertTrue(coordinator.dialogVisible.value)
        foreground.value = false
        runCurrent()
        assertFalse(coordinator.dialogVisible.value)
        foreground.value = true
        runCurrent()
        advance(31_499)
        assertFalse(coordinator.dialogVisible.value)
        advance(1)
        assertTrue(coordinator.dialogVisible.value)
        assertEquals(0, store.actionStarted)
    }

    @Test
    fun `visible automatic prompt is revoked for new busy without snoozing`() = runTest {
        val store = FakeStore(readyRecord())
        val busy = MutableStateFlow(false)
        val coordinator = create(store, busy = busy)
        runCurrent()
        advance(31_500)
        assertTrue(coordinator.dialogVisible.value)
        busy.value = true
        runCurrent()
        assertFalse(coordinator.dialogVisible.value)
        coordinator.onSnooze()
        runCurrent()
        assertEquals(0, store.actionStarted)
        assertEquals(StarPromptStatus.TRACKING, store.state.value.status)
        busy.value = false
        runCurrent()
        advance(1_500)
        assertTrue(coordinator.dialogVisible.value)
    }

    @Test
    fun `snooze follows 3 7 14 days then repeats 14 days across reattachment`() = runTest {
        var now = 1_700_000_000_000L
        val store = FakeStore(readyRecord())
        val coordinator = create(store, wallClock = { now })
        runCurrent()
        advance(31_500)
        listOf(3L, 7L, 14L, 14L, 14L).forEachIndexed { index, days ->
            assertTrue(coordinator.dialogVisible.value)
            coordinator.onSnooze()
            runCurrent()
            assertFalse(coordinator.dialogVisible.value)
            val expectedDeadline = now + days * StarPromptRepository.DAY_MS
            assertEquals(index + 1, store.state.value.snoozeCount)
            assertEquals(expectedDeadline, store.state.value.nextPromptAtMs)
            now = expectedDeadline - 1
            coordinator.updateUiGate(gate().copy(currentRoute = "settings"))
            coordinator.updateUiGate(gate())
            runCurrent()
            advance(1_500)
            assertFalse(coordinator.dialogVisible.value)
            now = expectedDeadline
            advance(30_000)
            advance(1_500)
        }
    }

    @Test
    fun `starred and dismissed remain automatically quiet in a new coordinator`() = runTest {
        listOf(StarPromptStatus.STARRED, StarPromptStatus.DISMISSED).forEach { status ->
            val store = FakeStore(readyRecord())
            val coordinator = create(store)
            runCurrent()
            advance(31_500)
            if (status == StarPromptStatus.STARRED) coordinator.onGoToStar() else coordinator.onDismissForever()
            runCurrent()
            assertEquals(status, store.state.value.status)
            assertFalse(coordinator.dialogVisible.value)
            val next = create(store, wallClock = { Long.MAX_VALUE / 2 })
            runCurrent()
            advance(60_000)
            assertFalse(next.dialogVisible.value)
            next.updateUiGate(gate().copy(currentRoute = "settings"))
            next.showManual()
            assertTrue(next.dialogVisible.value)
            next.onSnooze()
            runCurrent()
            assertEquals(status, store.state.value.status)
        }
    }

    @Test
    fun `manual bypasses usage cooldown and route but dismissal preserves record`() = runTest {
        val records = listOf(
            StarPromptRecord(accumulatedForegroundMs = 1_000),
            StarPromptRecord(status = StarPromptStatus.SNOOZED, snoozeCount = 2, nextPromptAtMs = Long.MAX_VALUE)
        )
        records.forEach { initial ->
            val store = FakeStore(initial)
            val coordinator = create(store)
            coordinator.updateUiGate(gate().copy(currentRoute = "settings"))
            runCurrent()
            coordinator.showManual()
            assertTrue(coordinator.dialogVisible.value)
            assertTrue(coordinator.isManualPrompt.value)
            coordinator.onSnooze()
            runCurrent()
            assertFalse(coordinator.dialogVisible.value)
            assertFalse(coordinator.isManualPrompt.value)
            assertEquals(initial, store.state.value)
            assertEquals(0, store.actionStarted)
        }
    }

    @Test
    fun `manual fails closed until first busy snapshot and discards blocked requests`() = runTest {
        val busy = MutableSharedFlow<Boolean>(replay = 1)
        val foreground = MutableStateFlow(true)
        val coordinator = create(FakeStore(readyRecord()), foreground, busy)
        runCurrent()
        advance(40_000)
        assertFalse(coordinator.dialogVisible.value)
        coordinator.updateUiGate(gate().copy(currentRoute = "settings"))
        coordinator.showManual()
        assertFalse(coordinator.dialogVisible.value)
        busy.emit(false)
        runCurrent()
        assertFalse(coordinator.dialogVisible.value)
        foreground.value = false
        runCurrent()
        coordinator.showManual()
        assertFalse(coordinator.dialogVisible.value)
        foreground.value = true
        runCurrent()
        coordinator.showManual()
        assertTrue(coordinator.dialogVisible.value)
        busy.emit(true)
        runCurrent()
        assertFalse(coordinator.dialogVisible.value)
        busy.emit(false)
        runCurrent()
        assertFalse(coordinator.dialogVisible.value)
    }

    @Test
    fun `every important UI interaction blocks and revokes both manual and automatic`() = runTest {
        val blocked = listOf(
            gate().copy(agreementAccepted = false), gate().copy(onboardingActive = true),
            gate().copy(updateDialogVisible = true), gate().copy(pluginActionPending = true),
            gate().copy(activeSlotPageOpen = true), gate().copy(drawerOpen = true),
            gate().copy(activityResumed = false), gate().copy(interactionInProgress = true)
        )
        val store = FakeStore(readyRecord())
        val coordinator = create(store)
        runCurrent()
        blocked.forEach { candidate ->
            assertFalse(candidate.allowsPrompt())
            assertFalse(candidate.allowsPrompt(manual = true))
            coordinator.updateUiGate(candidate)
            coordinator.showManual()
            advance(35_000)
            assertFalse(coordinator.dialogVisible.value)
            coordinator.updateUiGate(gate())
            coordinator.showManual()
            assertTrue(coordinator.dialogVisible.value)
            coordinator.updateUiGate(candidate)
            assertFalse(coordinator.dialogVisible.value)
            coordinator.updateUiGate(gate())
            runCurrent()
            advance(1_500)
            assertTrue(coordinator.dialogVisible.value)
            coordinator.updateUiGate(candidate)
            assertFalse(coordinator.dialogVisible.value)
        }
        assertEquals(0, store.actionStarted)
        coordinator.updateUiGate(gate().copy(currentRoute = "terminal"))
        advance(35_000)
        assertFalse(coordinator.dialogVisible.value)
        coordinator.showManual()
        assertTrue(coordinator.dialogVisible.value)
    }

    @Test
    fun `old host disposal cannot clear a newer equal gate and reattachment recovers`() = runTest {
        val coordinator = create(FakeStore(readyRecord()))
        val oldHost = gate()
        val newHost = oldHost.copy()
        coordinator.updateUiGate(oldHost)
        runCurrent()
        advance(31_500)
        coordinator.updateUiGate(newHost)
        coordinator.clearUiGate(oldHost)
        assertTrue(coordinator.dialogVisible.value)
        coordinator.clearUiGate(newHost)
        assertFalse(coordinator.dialogVisible.value)
        coordinator.showManual()
        assertFalse(coordinator.dialogVisible.value)
        coordinator.updateUiGate(gate())
        runCurrent()
        advance(1_500)
        assertTrue(coordinator.dialogVisible.value)
    }

    @Test
    fun `slow close writes and delayed snapshots cannot reopen either prompt`() = runTest {
        for (action in 0..2) {
            val barrier = CompletableDeferred<Unit>()
            val store = FakeStore(readyRecord()).apply {
                actionBarrier = barrier
                deferPublication = true
            }
            val coordinator = create(store)
            runCurrent()
            advance(31_500)
            when (action) {
                0 -> coordinator.onSnooze()
                1 -> coordinator.onGoToStar()
                2 -> coordinator.onDismissForever()
            }
            assertFalse(coordinator.dialogVisible.value)
            coordinator.onSnooze()
            runCurrent()
            advance(60_000)
            coordinator.showManual()
            assertFalse(coordinator.dialogVisible.value)
            assertEquals(1, store.actionStarted)
            barrier.complete(Unit)
            runCurrent()
            advance(60_000)
            coordinator.showManual()
            assertFalse(coordinator.dialogVisible.value)
            store.state.value = store.unpublished!!
            runCurrent()
            advance(3_000)
            assertFalse(coordinator.dialogVisible.value)
            coordinator.showManual()
            assertTrue(coordinator.dialogVisible.value)
            coordinator.onSnooze()
            runCurrent()
        }
    }

    @Test
    fun `cancelled close remains quiet through gate and foreground changes`() = runTest {
        val store = FakeStore(readyRecord()).apply { cancelAction = true }
        val foreground = MutableStateFlow(true)
        val coordinator = create(store, foreground)
        runCurrent()
        advance(31_500)
        coordinator.onSnooze()
        runCurrent()
        coordinator.updateUiGate(gate().copy(currentRoute = "settings"))
        coordinator.showManual()
        foreground.value = false
        runCurrent()
        foreground.value = true
        coordinator.updateUiGate(gate())
        runCurrent()
        advance(60_000)
        assertFalse(coordinator.dialogVisible.value)
        assertEquals(1, store.actionStarted)
        assertEquals(StarPromptStatus.TRACKING, store.state.value.status)
    }
}
