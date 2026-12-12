package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ProviderQueueViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val starts = Channel<Turn>(Channel.UNLIMITED)
    private val jobs = mutableListOf<Job>()
    private val cleanupReleases = mutableListOf<CompletableDeferred<Unit>>()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val manager get() = fixture.manager

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>())
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val turn = Turn(firstArg(), secondArg())
            flow {
                starts.send(turn)
                for (event in turn.events) emit(event)
            }
        }
        vm.setWorkspace("/work")
        vm.selectSession(PARENT)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        try {
            cleanupReleases.forEach { it.complete(Unit) }
            jobs.forEach { it.cancel() }
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            starts.close()
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun queuedPositionsUpdateTheOwningSessionAndStartedClearsOnlyProviderWaiting() = runTest(dispatcher) {
        val running = startTurn("waiting")
        assertSame(AgentUIState.Streaming, manager.agentStates.value[PARENT])
        running.turn.events.send(AgentEvent.RequestQueued(3))
        assertEquals(RequestQueueState(3), vm.requestQueueState.first { it?.requestsAhead == 3 })
        assertEquals(mapOf(PARENT to RequestQueueState(3)), manager.requestQueueStates.value)
        running.turn.events.send(AgentEvent.RequestQueued(0))
        assertEquals(RequestQueueState(0), vm.requestQueueState.first { it?.requestsAhead == 0 })
        assertSame(AgentUIState.Streaming, manager.agentStates.value[PARENT])
        assertTrue(manager.queuedRequests.value.isEmpty())

        running.turn.events.send(AgentEvent.RequestStarted)
        vm.requestQueueState.first { it == null }

        assertTrue(manager.requestQueueStates.value.isEmpty())
        assertTrue(running.job.isActive)
        assertSame(AgentUIState.Streaming, manager.agentStates.value[PARENT])
        assertNull(vm.streamingText.value)
        assertNull(vm.generationSpeed.value)
        assertNoPersistedMessages()
        finish(running)
    }

    @Test
    fun managerTracksEachSessionWhileViewModelSelectionShowsOnlyThatSessionsQueue() = runTest(dispatcher) {
        val parent = startTurn("parent")
        val child = startTurn("child", CHILD)
        parent.turn.events.send(AgentEvent.RequestQueued(3))
        child.turn.events.send(AgentEvent.RequestQueued(1))
        manager.requestQueueStates.first { it[PARENT]?.requestsAhead == 3 && it[CHILD]?.requestsAhead == 1 }
        assertEquals(RequestQueueState(3), vm.requestQueueState.first { it?.requestsAhead == 3 })

        vm.selectSession(CHILD)
        assertEquals(RequestQueueState(1), vm.requestQueueState.first { it?.requestsAhead == 1 })
        vm.selectSession("no-provider-request")
        vm.requestQueueState.first { it == null }
        assertEquals(mapOf(PARENT to RequestQueueState(3), CHILD to RequestQueueState(1)), manager.requestQueueStates.value)
        vm.selectSession(PARENT)
        vm.requestQueueState.first { it?.requestsAhead == 3 }
        child.turn.events.send(AgentEvent.RequestStarted)
        manager.requestQueueStates.first { CHILD !in it }
        runCurrent()

        assertEquals(RequestQueueState(3), vm.requestQueueState.value)
        assertEquals(mapOf(PARENT to RequestQueueState(3)), manager.requestQueueStates.value)
        finish(child)
        assertEquals(RequestQueueState(3), vm.requestQueueState.value)
        finish(parent)
        assertTrue(manager.requestQueueStates.value.isEmpty())
    }

    @Test
    fun assistantTextPersistsItsTimingPairAfterQueueAdmissionWithoutPersistingQueueEvents() = runTest(dispatcher) {
        val running = startTurn("timed answer")
        running.turn.events.send(AgentEvent.RequestQueued(2))
        vm.requestQueueState.first { it?.requestsAhead == 2 }
        assertNoPersistedMessages()
        running.turn.events.send(AgentEvent.RequestStarted)
        vm.requestQueueState.first { it == null }
        assertNoPersistedMessages()
        val persisted = CompletableDeferred<Unit>()
        running.turn.events.send(AgentEvent.AssistantText(
            content = "body", messageId = "timed-answer", inputTokens = 12, outputTokens = 40,
            cachedInputTokens = 3, ttfbMillis = 100, generationWindowMillis = 400, persisted = persisted
        ))
        persisted.await()

        coVerify(exactly = 1) {
            fixture.persistence.persist(
                PARENT, MessageRole.ASSISTANT, "body", id = "timed-answer",
                inputTokens = 12, outputTokens = 40, cachedInputTokens = 3,
                recoveryRunId = running.turn.context.recoveryRunId, ttfbMillis = 100, generationWindowMillis = 400
            )
        }
        coVerify(exactly = 1) { fixture.chatSessions.addTokenUsage(PARENT, 12, 40) }
        assertTrue(manager.requestQueueStates.value.isEmpty())
        finish(running)
        assertTrue(PARENT in vm.completedSessions.value)
    }

    @Test
    fun completedEventClearsAQueuedRequestEvenWhenThereWasNoStartedEvent() = runTest(dispatcher) {
        val running = startTurn("completed while queued")
        running.turn.events.send(AgentEvent.RequestQueued(1))
        vm.requestQueueState.first { it?.requestsAhead == 1 }

        finish(running)

        assertTrue(manager.requestQueueStates.value.isEmpty())
        assertNull(vm.requestQueueState.value)
        assertTrue(PARENT in vm.completedSessions.value)
        assertNoPersistedMessages()
    }

    @Test
    fun failedEventClearsProviderWaitingAndKeepsTheFailureState() = runTest(dispatcher) {
        val running = startTurn("failed while queued")
        running.turn.events.send(AgentEvent.RequestQueued(2))
        vm.requestQueueState.first { it?.requestsAhead == 2 }
        running.turn.events.send(AgentEvent.Failed("synthetic provider failure"))
        running.turn.events.close()
        running.job.join()
        runCurrent()

        assertTrue(manager.requestQueueStates.value.isEmpty())
        assertNull(vm.requestQueueState.value)
        assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
        assertFalse(PARENT in vm.completedSessions.value)
        assertNoPersistedMessages()
    }

    @Test
    fun unexpectedWorkflowFailureClearsProviderWaitingInFinally() = runTest(dispatcher) {
        val running = startTurn("connection failed while queued")
        running.turn.events.send(AgentEvent.RequestQueued(2))
        vm.requestQueueState.first { it?.requestsAhead == 2 }

        running.turn.events.close(IOException("synthetic connection failure"))
        running.job.join()
        runCurrent()

        assertTrue(manager.requestQueueStates.value.isEmpty())
        assertNull(vm.requestQueueState.value)
        assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
    }

    @Test
    fun stoppingOneSessionClearsItsQueueImmediatelyAndPreservesTheOtherSession() = runTest(dispatcher) {
        val parent = startTurn("parent")
        val child = startTurn("child", CHILD)
        parent.turn.events.send(AgentEvent.RequestQueued(3))
        child.turn.events.send(AgentEvent.RequestQueued(1))
        manager.requestQueueStates.first { it.size == 2 }
        vm.selectSession(CHILD)
        vm.requestQueueState.first { it?.requestsAhead == 1 }

        vm.stopAgentSession(CHILD)

        assertEquals(mapOf(PARENT to RequestQueueState(3)), manager.requestQueueStates.value)
        child.job.join()
        runCurrent()
        assertNull(vm.requestQueueState.value)
        assertTrue(child.job.isCancelled)
        assertTrue(parent.job.isActive)
        vm.selectSession(PARENT)
        assertEquals(RequestQueueState(3), vm.requestQueueState.first { it?.requestsAhead == 3 })
        finish(parent)
    }

    @Test
    fun stoppingAllSessionsClearsProviderQueuesBeforeCancelledJobsReturn() = runTest(dispatcher) {
        val parent = startTurn("parent")
        val child = startTurn("child", CHILD)
        parent.turn.events.send(AgentEvent.RequestQueued(3))
        child.turn.events.send(AgentEvent.RequestQueued(1))
        manager.requestQueueStates.first { it.size == 2 }

        vm.stopAllAgents()

        assertTrue(manager.requestQueueStates.value.isEmpty())
        parent.job.join()
        child.job.join()
        runCurrent()
        assertTrue(parent.job.isCancelled)
        assertTrue(child.job.isCancelled)
        assertNull(vm.requestQueueState.value)
        vm.selectSession(CHILD)
        runCurrent()
        assertNull(vm.requestQueueState.value)
        assertTrue(manager.requestQueueStates.value.isEmpty())
    }

    @Test
    fun delayedCleanupRejectsReplacementAndCannotClearTheQueuedSuccessorsProviderQueue() = runTest(dispatcher) {
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val old = startTurn("old")
        val oldRunId = requireNotNull(old.turn.context.recoveryRunId)
        coEvery { fixture.recoveryRepository.finish(oldRunId, RecoveryStatus.INTERRUPTED, any()) } coAnswers {
            cleanupEntered.complete(Unit)
            releaseCleanup.await()
            true
        }
        old.turn.events.send(AgentEvent.RequestQueued(1))
        vm.requestQueueState.first { it?.requestsAhead == 1 }
        old.turn.events.close()
        cleanupEntered.await()
        assertFalse(old.job.isCompleted)

        val rejections = mutableListOf<String?>()
        val rejected = manager.executeAgentRequestStream("rejected replacement", projectRoot = "/work",
            targetSessionId = PARENT, persistUserMessage = false, onAcceptance = { rejections += it })
        rejected.join()
        assertTrue(rejected.isCancelled)
        assertEquals(listOf<String?>(null), rejections)
        assertSame(old.job, fixture.jobs[PARENT])
        val queued = CompletableDeferred<String?>()
        manager.enqueueAgentRequest("replacement", projectRoot = "/work", targetSessionId = PARENT,
            persistUserMessage = false, onAcceptance = { queued.complete(it) })
        assertEquals(PARENT, queued.await())
        assertEquals(listOf("replacement"), manager.queuedRequests.value[PARENT].orEmpty().map { it.request })
        assertTrue(starts.tryReceive().isFailure)
        try {
            releaseCleanup.complete(Unit)
            old.job.join()
            val replacement = RunningTurn(starts.receive(), fixture.jobs.getValue(PARENT)).also { jobs += it.job }
            assertEquals("replacement", replacement.turn.request)
            replacement.turn.events.send(AgentEvent.RequestQueued(7))
            vm.requestQueueState.first { it?.requestsAhead == 7 }
            assertSame(replacement.job, fixture.jobs[PARENT])
            runCurrent()

            assertSame(replacement.job, fixture.jobs[PARENT])
            assertTrue(replacement.job.isActive)
            assertEquals(mapOf(PARENT to RequestQueueState(7)), manager.requestQueueStates.value)
            assertEquals(RequestQueueState(7), vm.requestQueueState.value)
            assertSame(AgentUIState.Streaming, vm.agentStates.value[PARENT])
            assertTrue(old.job.isCompleted)
            assertTrue(manager.queuedRequests.value[PARENT].isNullOrEmpty())
            assertEquals(listOf<String?>(null), rejections)
            finish(replacement)
        } finally {
            releaseCleanup.complete(Unit)
        }
    }

    @Test
    fun stoppedOwnerRejectsReplacementAndItsLateProviderEventsCannotMutateTheQueuedSuccessor() = runTest(dispatcher) {
        val old = startTurn("old")
        old.turn.events.send(AgentEvent.RequestQueued(2))
        vm.requestQueueState.first { it?.requestsAhead == 2 }
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val oldRunId = requireNotNull(old.turn.context.recoveryRunId)
        coEvery { fixture.recoveryRepository.finish(oldRunId, RecoveryStatus.INTERRUPTED, any()) } coAnswers {
            cleanupEntered.complete(Unit)
            releaseCleanup.await()
            true
        }
        vm.stopAgentSession(PARENT)
        cleanupEntered.await()
        assertFalse(old.job.isCompleted)
        val rejections = mutableListOf<String?>()
        val rejected = manager.executeAgentRequestStream("rejected replacement", projectRoot = "/work",
            targetSessionId = PARENT, persistUserMessage = false, onAcceptance = { rejections += it })
        rejected.join()
        assertTrue(rejected.isCancelled)
        assertEquals(listOf<String?>(null), rejections)
        assertSame(old.job, fixture.jobs[PARENT])
        val queued = CompletableDeferred<String?>()
        manager.enqueueAgentRequest("replacement", projectRoot = "/work", targetSessionId = PARENT,
            persistUserMessage = false, onAcceptance = { queued.complete(it) })
        assertEquals(PARENT, queued.await())
        assertEquals(listOf("replacement"), manager.queuedRequests.value[PARENT].orEmpty().map { it.request })
        assertTrue(starts.tryReceive().isFailure)
        releaseCleanup.complete(Unit)
        old.job.join()
        val replacement = RunningTurn(starts.receive(), fixture.jobs.getValue(PARENT)).also { jobs += it.job }
        assertEquals("replacement", replacement.turn.request)
        replacement.turn.events.send(AgentEvent.RequestQueued(9))
        vm.requestQueueState.first { it?.requestsAhead == 9 }

        assertTrue(old.job.isCompleted)
        old.turn.events.send(AgentEvent.RequestQueued(0))
        old.turn.events.send(AgentEvent.RequestStarted)
        old.turn.events.send(AgentEvent.Completed)
        old.turn.events.close()
        old.job.join()
        runCurrent()
        assertEquals(AgentEvent.RequestQueued(0), old.turn.events.tryReceive().getOrThrow())
        assertSame(AgentEvent.RequestStarted, old.turn.events.tryReceive().getOrThrow())
        assertSame(AgentEvent.Completed, old.turn.events.tryReceive().getOrThrow())
        assertTrue(old.turn.events.tryReceive().isClosed)

        assertSame(replacement.job, fixture.jobs[PARENT])
        assertTrue(replacement.job.isActive)
        assertEquals(mapOf(PARENT to RequestQueueState(9)), manager.requestQueueStates.value)
        assertEquals(RequestQueueState(9), vm.requestQueueState.value)
        assertSame(AgentUIState.Streaming, vm.agentStates.value[PARENT])
        assertTrue(manager.queuedRequests.value[PARENT].isNullOrEmpty())
        assertEquals(listOf<String?>(null), rejections)
        finish(replacement)
    }

    @Test
    fun repeatedStopAgentDuringCleanupPreservesTheOtherSessionAndStartsNewInputExactlyOnce() = runTest(dispatcher) {
        val old = startTurn("old")
        val child = startTurn("child", CHILD)
        old.turn.events.send(AgentEvent.RequestQueued(2))
        child.turn.events.send(AgentEvent.RequestQueued(4))
        manager.requestQueueStates.first { it.size == 2 }
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val oldRunId = requireNotNull(old.turn.context.recoveryRunId)
        coEvery { fixture.recoveryRepository.finish(oldRunId, RecoveryStatus.INTERRUPTED, any()) } coAnswers {
            cleanupEntered.complete(Unit)
            releaseCleanup.await()
            true
        }

        vm.stopAgent()
        assertEquals(mapOf(CHILD to RequestQueueState(4)), manager.requestQueueStates.value)
        cleanupEntered.await()
        val accepted = CompletableDeferred<String?>()
        vm.enqueueAgentRequest("next input", onAcceptance = { accepted.complete(it) })
        vm.stopAgent()
        assertEquals(PARENT, accepted.await())
        runCurrent()
        val queued = vm.queuedRequests.value.single()
        assertEquals("next input", queued.request)
        val requestId = requireNotNull(queued.recoveryRequestId)

        vm.stopAgent()
        runCurrent()
        assertTrue(old.job.isCancelled)
        assertFalse(old.job.isCompleted)
        assertSame(old.job, fixture.jobs[PARENT])
        assertEquals(setOf(PARENT), manager.stoppingSessions.value)
        assertTrue(vm.isStopping.value)
        assertNull(vm.requestQueueState.value)
        assertEquals(listOf(queued), vm.queuedRequests.value)
        assertEquals(listOf(queued), manager.queuedRequests.value[PARENT])
        assertTrue(starts.tryReceive().isFailure)
        coVerify(exactly = 0) { fixture.recoveryRepository.claim(requestId, any(), any()) }
        assertTrue(child.job.isActive)
        assertEquals(mapOf(CHILD to RequestQueueState(4)), manager.requestQueueStates.value)
        child.turn.events.send(AgentEvent.RequestQueued(1))
        manager.requestQueueStates.first { it[CHILD]?.requestsAhead == 1 }

        releaseCleanup.complete(Unit)
        old.job.join()
        val next = RunningTurn(starts.receive(), fixture.jobs.getValue(PARENT)).also { jobs += it.job }
        runCurrent()
        assertEquals("next input", next.turn.request)
        assertEquals(PARENT, next.turn.context.sessionId)
        assertTrue(next.job.isActive)
        assertFalse(vm.isStopping.value)
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertSame(child.job, fixture.jobs[CHILD])
        assertTrue(child.job.isActive)
        assertEquals(mapOf(CHILD to RequestQueueState(1)), manager.requestQueueStates.value)
        finish(next)
        assertFalse(next.job.isCancelled)
        assertTrue(starts.tryReceive().isFailure)
        coVerify(exactly = 0) { fixture.recoveryRepository.abandon(requestId) }
        coVerify(exactly = 1) { fixture.recoveryRepository.claim(requestId, any(), any()) }
        verify(exactly = 1) { fixture.workflow.executeEvents("next input", any(), any()) }
        finish(child)
    }

    @Test
    fun providerQueueEventsDoNotChangeConversationQueueRunningStateApprovalsOrRecoveryBudget() = runTest(dispatcher) {
        val running = startTurn("current")
        vm.enqueueAgentRequest("next user input", targetSessionId = PARENT)
        val queued = manager.queuedRequests.first { !it[PARENT].isNullOrEmpty() }
        vm.queuedRequests.first { it.size == 1 }
        val pending = PendingPlanApproval("pending-plan", PARENT, "Synthetic plan", "Keep this pending")
        val approval = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { fixture.plans.awaitApproval(pending) }
        manager.approvalSessionIds.first { PARENT in it }
        val runId = requireNotNull(running.turn.context.recoveryRunId)
        val beforeRun = requireNotNull(fixture.recoveryRepository.run(runId))
        val beforeRequest = requireNotNull(fixture.recoveryRepository.request(beforeRun.requestId))
        val completed = manager.completedSessions.value
        try {
            running.turn.events.send(AgentEvent.RequestQueued(4))
            vm.requestQueueState.first { it?.requestsAhead == 4 }
            assertEquals(queued, manager.queuedRequests.value)
            assertEquals(queued.getValue(PARENT), vm.queuedRequests.value)
            assertEquals(pending, vm.pendingPlanApproval.value)
            assertEquals(setOf(PARENT), manager.approvalSessionIds.value)
            assertSame(AgentUIState.Streaming, manager.agentStates.value[PARENT])
            running.turn.events.send(AgentEvent.RequestStarted)
            vm.requestQueueState.first { it == null }

            assertEquals(queued, manager.queuedRequests.value)
            assertEquals(queued.getValue(PARENT), vm.queuedRequests.value)
            assertSame(running.job, fixture.jobs[PARENT])
            assertTrue(running.job.isActive)
            assertSame(AgentUIState.Streaming, manager.agentStates.value[PARENT])
            assertEquals(completed, manager.completedSessions.value)
            assertEquals(pending, fixture.plans.pendingForSession(PARENT))
            assertEquals(setOf(PARENT), manager.approvalSessionIds.value)
            assertEquals(beforeRun, fixture.recoveryRepository.run(runId))
            assertEquals(beforeRequest, fixture.recoveryRepository.request(beforeRun.requestId))
            assertNoPersistedMessages()
            coVerify(exactly = 0) { fixture.messages.insert(any()) }
            coVerify(exactly = 0) { fixture.messages.insertAll(any()) }
            coVerify(exactly = 0) { fixture.chatSessions.addTokenUsage(any(), any(), any()) }
            coVerify(exactly = 0) { fixture.recoveryRepository.beginStep(any()) }
            coVerify(exactly = 0) { fixture.recoveryRepository.incrementContinuationBudget(any(), any(), any()) }
            coVerify(exactly = 0) { fixture.recoveryRepository.markToolWaitingApproval(any(), any()) }
        } finally {
            approval.cancelAndJoin()
            vm.stopAllAgents()
            running.job.join()
        }
    }

    private suspend fun startTurn(request: String, sessionId: String = PARENT): RunningTurn {
        val job = vm.executeAgentRequestStream(request, targetSessionId = sessionId, persistUserMessage = false)
        jobs += job
        val turn = starts.receive()
        assertEquals(request, turn.request)
        assertEquals(sessionId, turn.context.sessionId)
        return RunningTurn(turn, job)
    }

    private suspend fun finish(running: RunningTurn) {
        running.turn.events.send(AgentEvent.Completed)
        running.turn.events.close()
        running.job.join()
        dispatcher.scheduler.runCurrent()
    }

    private fun assertNoPersistedMessages() {
        coVerify(exactly = 0) {
            fixture.persistence.persist(
                sessionId = any(), role = any(), content = any(), id = any(), toolCalls = any(),
                toolCallId = any(), toolName = any(), toolArgs = any(), isError = any(), reasoning = any(),
                signature = any(), thinkingBlocksJson = any(), attachments = any(), inputTokens = any(),
                outputTokens = any(), cachedInputTokens = any(), isCompacted = any(), isContextExcluded = any(),
                contextInputTokens = any(), contextInputBudget = any(), contextEstimated = any(), contextBreakdown = any(),
                toolActionTitle = any(), toolStartedAtMs = any(), toolDurationMs = any(), turnDurationMs = any(),
                requireSession = any(), recoveryRunId = any(), recoveryStep = any(), recoveryPlaceholder = any(),
                recoverySupplemental = any(), continuationOfMessageId = any(), notificationSeqs = any(),
                ttfbMillis = any(), generationWindowMillis = any()
            )
        }
    }

    private data class Turn(
        val request: String,
        val context: AgentContext,
        val events: Channel<AgentEvent> = Channel(Channel.UNLIMITED)
    )

    private data class RunningTurn(val turn: Turn, val job: Job)
}
