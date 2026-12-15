package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class AgentRunQueueMutationTest {
    private val dispatcher = StandardTestDispatcher()
    private val starts = Channel<Turn>(Channel.UNLIMITED)
    private val executions = mutableListOf<Pair<String, String>>()
    private val edits = mutableListOf<String>()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var ledger: RecoveryDaoFixture
    private var reorderGate: Gate? = null
    private var editGate: Gate? = null
    private var abandonGate: Gate? = null
    private var enqueueGate: Gate? = null
    private var confirmationGate: Gate? = null
    private var rejectedPlanCommit: CompletableDeferred<Unit>? = null
    private var rejectReorder = false
    private val manager get() = fixture.manager

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        ledger = RecoveryDaoFixture()
        val gatedDao = object : AgentRecoveryDao by ledger.dao {
            override suspend fun finishRecoveryRun(runId: String, ownerFence: String, status: String, holdReason: String?, now: Long): Boolean {
                val result = ledger.dao.finishRecoveryRun(runId, ownerFence, status, holdReason, now)
                if (result && holdReason == "PLAN_REJECTED") rejectedPlanCommit?.complete(Unit)
                return result
            }

            override suspend fun enqueueRequest(request: RecoveryRequestEntity): RecoveryRequestEntity? {
                val gate = enqueueGate
                gate?.beforeCommit()
                val result = ledger.dao.enqueueRequest(request)
                gate?.afterCommit()
                return result
            }

            override suspend fun awaitRecoveryConfirmation(requestId: String, now: Long): Boolean {
                val gate = confirmationGate
                gate?.beforeCommit()
                val result = ledger.dao.awaitRecoveryConfirmation(requestId, now)
                gate?.afterCommit()
                return result
            }

            override suspend fun reorderQueuedRequests(sessionId: String, requestIds: List<String>, now: Long): Boolean {
                val gate = reorderGate
                gate?.beforeCommit()
                val result = !rejectReorder && ledger.dao.reorderQueuedRequests(sessionId, requestIds, now)
                gate?.afterCommit()
                return result
            }

            override suspend fun updateQueuedRequest(requestId: String, payloadJson: String, now: Long): Boolean {
                val gate = editGate
                gate?.beforeCommit()
                edits += Json.decodeFromString<RecoveryRequestPayload>(payloadJson).request
                val result = ledger.dao.updateQueuedRequest(requestId, payloadJson, now)
                gate?.afterCommit()
                return result
            }

            override suspend fun abandonRecoveryRequest(requestId: String, now: Long): Boolean {
                val gate = abandonGate
                gate?.beforeCommit()
                val result = ledger.dao.abandonRecoveryRequest(requestId, now)
                gate?.afterCommit()
                return result
            }
        }
        val repository = RecoveryRepository(gatedDao)
        val ref = WorkspaceRef.nativeLocal("test", WORKSPACE)
        val selection = WorkspaceRepository.Selection(Workspace("Queue", WORKSPACE, ref = ref))
        val workspaces = mockk<WorkspaceRepository>()
        every { workspaces.selection } returns MutableStateFlow(selection)
        every { workspaces.currentWorkspaceRef() } returns ref
        every { workspaces.currentWorkspacePath() } returns WORKSPACE
        every { workspaces.browserWorkspaceToken } returns MutableStateFlow(null)
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>(), recovery = repository,
            dependencyOverrides = { original -> spyk(original).also { every { it.workspaceRepository } returns workspaces } },
            configureBeforeStart = {
                sessionRows.replaceAll { _, row -> row.copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId) }
                sessionRows[OTHER] = sessionRows.getValue(PARENT).copy(id = OTHER, title = "Other")
                sessionRows.values.forEach(ledger::putSession)
                fun currentSession(id: String) = ledger.sessions[id]?.let { gate ->
                    sessionRows[id]?.copy(executionGeneration = gate.executionGeneration,
                        autoDispatchBlockedReason = gate.autoDispatchBlockedReason)
                }
                coEvery { chatSessions.getById(any()) } coAnswers { currentSession(firstArg()) }
                coEvery { sessions.getSessionById(any()) } coAnswers { currentSession(firstArg()) }
                coEvery { sessions.getSessionById(any(), ref) } coAnswers { currentSession(firstArg()) }
                coEvery { sessions.getMostRecentSessionOfWorkspace(ref) } coAnswers { currentSession(PARENT) }
                coEvery { sessions.initColdStartCleanup() } coAnswers { repository.initialize() }
                coEvery { sessions.deleteSession(any()) } coAnswers {
                    val id = firstArg<String>()
                    repository.deleteSession(id)
                    ledger.sessions.remove(id)
                    sessionRows.remove(id)
                    listOf(id)
                }
            })
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val turn = Turn(firstArg(), secondArg())
            executions += requireNotNull(turn.context.sessionId) to turn.request
            flow {
                starts.send(turn)
                for (event in turn.events) emit(event)
            }
        }
        fixture.viewModel.setWorkspace(WORKSPACE, selection.id, ref)
        dispatcher.scheduler.runCurrent()
        fixture.viewModel.selectSession(PARENT)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        try {
            reorderGate?.release?.complete(Unit)
            editGate?.release?.complete(Unit)
            abandonGate?.release?.complete(Unit)
            enqueueGate?.release?.complete(Unit)
            confirmationGate?.release?.complete(Unit)
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun reorderSerializesAppendRemovalAndTwoEditsBeforeDrainingTheCommittedOrder() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("alpha", modelRequest = "alpha\n\nmanifest")
        enqueue("beta")
        enqueue("gamma")
        runCurrent()
        val alpha = queue().first()
        val beta = queue()[1]
        val gate = Gate(afterCommit = false)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 2, 0)
        gate.entered.await()
        enqueue("delta")
        val remove = manager.removeQueuedRequest(PARENT, beta.id)
        val firstEdit = manager.updateQueuedRequest(PARENT, alpha.id, "first edit")
        val lastEdit = manager.updateQueuedRequest(PARENT, alpha.id, "latest edit")
        runCurrent()
        assertQueue(PARENT, "alpha", "beta", "gamma")
        assertTrue(edits.isEmpty())
        finish(current)
        assertEquals(listOf(PARENT to "current"), executions)
        assertNull(fixture.jobs[PARENT])

        gate.release.complete(Unit)
        reorder.join()
        remove.join()
        firstEdit.join()
        lastEdit.join()
        val gamma = starts.receive()
        assertEquals("gamma", gamma.request)
        assertQueue(PARENT, "latest edit", "delta")
        assertEquals("latest edit\n\nmanifest", queue().first().modelRequest)
        assertEquals(listOf("first edit", "latest edit"), edits)
        assertEquals("ABANDONED", ledger.requests.getValue(beta.id).status)
        finish(gamma)
        val edited = starts.receive()
        assertEquals("latest edit\n\nmanifest", edited.request)
        finish(edited)
        val delta = starts.receive()
        assertEquals("delta", delta.request)
        finish(delta)
        runCurrent()

        assertQueue(PARENT)
        assertEquals(listOf("current", "gamma", "latest edit\n\nmanifest", "delta"), executions.map { it.second })
        assertCompletedOrder(PARENT, "current", "gamma", "latest edit\n\nmanifest", "delta")
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun committedReorderCannotDispatchTheOldHeadBeforeMainPublishesOrLoseAnIdleAppend() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val original = queue()
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        assertEquals(listOf(original[1].id, original[0].id), persistedQueue(PARENT).map { it.id })
        assertEquals(original, queue())
        finish(current)
        enqueue("idle append")
        runCurrent()
        assertEquals(1, executions.size)
        assertEquals(3, ledger.requests.size)
        assertNull(fixture.jobs[PARENT])

        gate.release.complete(Unit)
        reorder.join()
        val second = starts.receive()
        assertEquals("second", second.request)
        assertQueue(PARENT, "first", "idle append")
        finish(second)
        val first = starts.receive()
        assertEquals("first", first.request)
        finish(first)
        val appended = starts.receive()
        assertEquals("idle append", appended.request)
        finish(appended)
        runCurrent()

        assertQueue(PARENT)
        assertCompletedOrder(PARENT, "current", "second", "first", "idle append")
        assertEquals(4, executions.size)
    }

    @Test
    fun failedReorderReleasesTheGateAndDrainsTheUnchangedDurableHead() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val gate = Gate(afterCommit = false)
        reorderGate = gate
        rejectReorder = true
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        finish(current)
        assertEquals(1, executions.size)
        gate.release.complete(Unit)
        reorder.join()
        val first = starts.receive()
        assertEquals("first", first.request)
        assertQueue(PARENT, "second")
        finish(first)
        val second = starts.receive()
        assertEquals("second", second.request)
        finish(second)
        assertQueue(PARENT)
        assertCompletedOrder(PARENT, "current", "first", "second")
    }

    @Test
    fun sameIdEditsCommitInAcceptanceOrderAndOnlyTheLatestTextIsDispatched() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("original", modelRequest = "original\n\nmanifest")
        runCurrent()
        val id = queue().single().id
        val gate = Gate(afterCommit = true)
        editGate = gate
        val firstEdit = manager.updateQueuedRequest(PARENT, id, "first edit")
        gate.entered.await()
        val lastEdit = manager.updateQueuedRequest(PARENT, id, "last edit")
        finish(current)
        runCurrent()
        assertEquals(listOf("first edit"), edits)
        assertEquals("original", queue().single().request)
        assertEquals(1, executions.size)
        gate.release.complete(Unit)
        firstEdit.join()
        lastEdit.join()
        val edited = starts.receive()
        assertEquals("last edit\n\nmanifest", edited.request)
        assertEquals(listOf("first edit", "last edit"), edits)
        assertEquals("last edit", payload(ledger.requests.getValue(id)).request)
        finish(edited)
        assertQueue(PARENT)
        assertCompletedOrder(PARENT, "current", "last edit\n\nmanifest")
    }

    @Test
    fun removalWaitsForAnInFlightEditAndCannotBeResurrectedOrDispatchedByIt() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("remove me")
        runCurrent()
        val id = queue().single().id
        val gate = Gate(afterCommit = false)
        editGate = gate
        val edit = manager.updateQueuedRequest(PARENT, id, "edited before removal")
        gate.entered.await()
        val removal = manager.removeQueuedRequest(PARENT, id)
        finish(current)
        runCurrent()
        assertEquals(1, executions.size)
        gate.release.complete(Unit)
        edit.join()
        removal.join()
        runCurrent()

        assertQueue(PARENT)
        assertEquals("ABANDONED", ledger.requests.getValue(id).status)
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun interjectSerializesAppendAndDuplicateInterjectWithoutLosingOrRepeatingRequestsOrNotifications() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("interject me")
        enqueue("next")
        runCurrent()
        val id = queue().first().id
        val gate = Gate(afterCommit = false)
        abandonGate = gate
        val interject = manager.interjectQueuedRequest(PARENT, id)
        gate.entered.await()
        enqueue("appended")
        val duplicate = manager.interjectQueuedRequest(PARENT, id)
        runCurrent()
        assertQueue(PARENT, "interject me", "next")
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        gate.release.complete(Unit)
        interject.join()
        duplicate.join()
        runCurrent()

        assertQueue(PARENT, "next", "appended")
        val pending = fixture.notifications.peek(PARENT).single()
        assertEquals(AgentNotificationKind.USER_MESSAGE, pending.kind)
        assertEquals(fixture.projectIdentity.profileId, pending.localProfileId)
        assertEquals(id, pending.eventId)
        assertEquals("interject me", pending.message)
        assertEquals("ABANDONED", ledger.requests.getValue(id).status)
        finish(current)
        val next = starts.receive()
        assertEquals("next", next.request)
        finish(next)
        val appended = starts.receive()
        assertEquals("appended", appended.request)
        finish(appended)
        val notification = starts.receive()
        assertTrue(notification.request.contains("interject me"))
        finish(notification)
        runCurrent()

        assertQueue(PARENT)
        assertEquals(4, executions.size)
        val notificationRequests = ledger.requests.values.filter { payload(it).notificationSeqs.isNotEmpty() }
        assertEquals(1, notificationRequests.size)
        assertEquals(listOf(pending.seq), payload(notificationRequests.single()).notificationSeqs)
        assertEquals(4, ledger.runs.size)
    }

    @Test
    fun explicitInterjectionAfterPlanRejectionDeliversOnlyTheSelectedQueueEntry() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("new instructions")
        runCurrent()
        val queued = queue().single()
        finish(current, AgentEvent.PlanRejected)
        runCurrent()
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        manager.interjectQueuedRequest(PARENT, queued.id).join()
        runCurrent()
        assertNull(ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals("ABANDONED", ledger.requests.getValue(queued.id).status)
        assertQueue(PARENT)
        val next = starts.receive()
        assertTrue(next.request.contains("new instructions"))
        finish(next)
        assertEquals(2, executions.size)
    }

    @Test
    fun rewindingAnotherSessionDuringInterjectKeepsOnePendingNotificationForTheBusyOwner() = runTest(dispatcher, timeout = 15.seconds) {
        coEvery { fixture.messages.getMessageById("other-target") } returns AgentMessageEntity(
            "other-target", OTHER, MessageRole.USER.name, "other prompt", 1)
        assertInterjectionSurvivesUnrelatedSessionChange {
            val rewind = manager.rewind(OTHER, "other-target", RewindOption.RESTORE_CONVERSATION)
            assertEquals("other prompt", rewind?.fillPrompt)
            assertEquals(1L, ledger.sessions.getValue(OTHER).executionGeneration)
        }
    }

    @Test
    fun deletingAnotherSessionDuringInterjectKeepsOnePendingNotificationForTheBusyOwner() = runTest(dispatcher, timeout = 15.seconds) {
        assertInterjectionSurvivesUnrelatedSessionChange {
            assertEquals(setOf(OTHER), manager.deleteSession(OTHER))
        }
    }

    @Test
    fun stopDuringCommittedInterjectRemovesOnlyTheAbandonedEntryAndCannotSendOrResumeAnything() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("interject me")
        enqueue("retained")
        runCurrent()
        val gate = Gate(afterCommit = true)
        abandonGate = gate
        val interject = manager.interjectQueuedRequest(PARENT, queue().first().id)
        gate.entered.await()
        manager.stopAgentSession(PARENT)
        assertTrue(current.job.isCancelled)
        current.job.join()
        runCurrent()
        assertFalse(PARENT in fixture.stopping)
        assertTrue(interject.isActive)
        gate.release.complete(Unit)
        interject.join()
        runCurrent()

        assertQueue(PARENT, "retained")
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
    }

    @Test
    fun stopDuringCommittedReorderConvergesSurvivingOrderWithoutRunningItOrClearingTheStop() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val original = queue()
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        val staleEdit = manager.updateQueuedRequest(PARENT, original.first().id, "stale edit")
        runCurrent()
        finish(current)
        manager.stopAgentSession(PARENT)
        current.job.join()
        runCurrent()
        assertTrue(reorder.isActive)
        assertFalse(PARENT in fixture.stopping)
        gate.release.complete(Unit)
        reorder.join()
        staleEdit.join()
        runCurrent()

        assertQueue(PARENT, "second", "first")
        assertTrue(edits.isEmpty())
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun planRejectionDuringCommittedReorderConvergesOrderButFencesWaitingEditsInterjectAndDrain() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val original = queue()
        val backgroundSeq = fixture.notifications.enqueue(PARENT, backgroundNotification())
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        val staleEdit = manager.updateQueuedRequest(PARENT, original.first().id, "stale edit")
        val staleInterject = manager.interjectQueuedRequest(PARENT, original.last().id)
        runCurrent()
        finish(current, AgentEvent.PlanRejected)
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        gate.release.complete(Unit)
        reorder.join()
        staleEdit.join()
        staleInterject.join()
        runCurrent()

        assertQueue(PARENT, "second", "first")
        assertTrue(edits.isEmpty())
        assertEquals(listOf(backgroundSeq), fixture.notifications.peek(PARENT).map { it.seq })
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        assertFalse(PARENT in manager.completedSessions.value)
    }

    @Test
    fun planRejectionDuringCommittedEditPublishesOnlyItsCommittedTextWithoutReplayingTheNextEdit() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("original", modelRequest = "original\n\nmanifest")
        runCurrent()
        val id = queue().single().id
        val gate = Gate(afterCommit = true)
        editGate = gate
        val committed = manager.updateQueuedRequest(PARENT, id, "committed edit")
        gate.entered.await()
        val stale = manager.updateQueuedRequest(PARENT, id, "uncommitted edit")
        runCurrent()
        finish(current, AgentEvent.PlanRejected)
        gate.release.complete(Unit)
        committed.join()
        stale.join()
        runCurrent()

        assertQueue(PARENT, "committed edit")
        assertEquals("committed edit\n\nmanifest", queue().single().modelRequest)
        assertEquals(listOf("committed edit"), edits)
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun rejectingThePendingPlanFencesInterjectBeforeTheWorkflowDeliversItsRejectionEvent() = runTest(dispatcher, timeout = 15.seconds) {
        val releaseRejectionEvent = CompletableDeferred<Unit>()
        val approval = PendingPlanApproval("queue-plan", PARENT, "Plan", "Inspect the queue")
        every { fixture.workflow.executeEvents("current", any(), any()) } answers {
            val turn = Turn(firstArg(), secondArg())
            executions += requireNotNull(turn.context.sessionId) to turn.request
            flow {
                starts.send(turn)
                val decision = fixture.plans.awaitApproval(approval)
                releaseRejectionEvent.await()
                assertFalse(decision.approved)
                emit(AgentEvent.PlanRejected)
            }
        }
        val current = startCurrent()
        fixture.plans.pendingPlan.first { it?.id == approval.id }
        enqueue("interject me")
        enqueue("retained")
        runCurrent()
        val original = queue()
        val gate = Gate(afterCommit = true)
        abandonGate = gate
        val interject = manager.interjectQueuedRequest(PARENT, original.first().id)
        gate.entered.await()
        val staleEdit = manager.updateQueuedRequest(PARENT, original.last().id, "stale edit")
        runCurrent()
        manager.resolvePlanApproval(approval.id, approved = false)
        assertNull(fixture.plans.pendingPlan.value)
        gate.release.complete(Unit)
        interject.join()
        staleEdit.join()
        runCurrent()

        assertTrue(current.job.isActive)
        assertQueue(PARENT, "retained")
        assertTrue(edits.isEmpty())
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        releaseRejectionEvent.complete(Unit)
        current.job.join()
        runCurrent()
        assertQueue(PARENT, "retained")
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
    }

    @Test
    fun deletionOvertakesCommittedInterjectAndWaitingEditsWithoutRecreatingTheDeletedQueueOrNotification() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("interject me")
        enqueue("also deleted")
        runCurrent()
        val original = queue()
        val gate = Gate(afterCommit = true)
        abandonGate = gate
        val interject = manager.interjectQueuedRequest(PARENT, original.first().id)
        gate.entered.await()
        val edit = manager.updateQueuedRequest(PARENT, original.last().id, "late edit")
        val deletion = backgroundScope.async { manager.deleteSession(PARENT) }
        assertEquals(setOf(PARENT), deletion.await())
        current.job.join()
        runCurrent()
        assertTrue(interject.isActive)
        assertFalse(PARENT in manager.queuedRequests.value)
        gate.release.complete(Unit)
        interject.join()
        edit.join()
        runCurrent()

        assertFalse(PARENT in manager.queuedRequests.value)
        assertTrue(ledger.requests.values.none { it.sessionId == PARENT })
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        assertTrue(edits.isEmpty())
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
    }

    @Test
    fun rewindOvertakesCommittedEditAndWaitingReorderWithoutRestoringThePreviousGeneration() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("original")
        enqueue("other queued")
        runCurrent()
        coEvery { fixture.messages.getMessageById("rewind-target") } returns AgentMessageEntity(
            "rewind-target", PARENT, MessageRole.USER.name, "restored prompt", 1)
        val gate = Gate(afterCommit = true)
        editGate = gate
        val edit = manager.updateQueuedRequest(PARENT, queue().first().id, "committed edit")
        gate.entered.await()
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        val rewind = backgroundScope.async { manager.rewind(PARENT, "rewind-target", RewindOption.RESTORE_CONVERSATION) }
        assertEquals("restored prompt", rewind.await()?.fillPrompt)
        current.job.join()
        runCurrent()
        assertTrue(edit.isActive)
        assertEquals(1L, ledger.sessions.getValue(PARENT).executionGeneration)
        assertTrue(queue().isEmpty())
        gate.release.complete(Unit)
        edit.join()
        reorder.join()
        runCurrent()

        assertQueue(PARENT)
        assertTrue(ledger.requests.values.all { it.status == "ABANDONED" || it.status == "COMPLETED" })
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
    }

    @Test
    fun stopAllOvertakesCommittedReorderAndOldEditsWhileANewExplicitRequestWaitsForPublication() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        val staleEdit = manager.updateQueuedRequest(PARENT, queue().first().id, "stale edit")
        runCurrent()
        manager.stopAllAgents()
        current.job.join()
        runCurrent()
        assertTrue(queue().isEmpty())
        enqueue("new explicit request")
        runCurrent()
        assertEquals(1, executions.size)
        gate.release.complete(Unit)
        reorder.join()
        staleEdit.join()
        val next = starts.receive()
        assertEquals("new explicit request", next.request)
        assertTrue(edits.isEmpty())
        finish(next)
        runCurrent()

        assertQueue(PARENT)
        assertEquals(listOf("current", "new explicit request"), executions.map { it.second })
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun changingTheSelectedSessionCannotRedirectSerializedEditsOrTheTwoSessionsDrainOrder() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = startCurrent()
        enqueue("parent first")
        enqueue("parent second")
        runCurrent()
        val other = startCurrent(OTHER)
        enqueue("other first", sessionId = OTHER)
        enqueue("other second", sessionId = OTHER)
        runCurrent()
        val otherId = queue(OTHER).first().id
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        fixture.viewModel.selectSession(OTHER)
        runCurrent()
        fixture.viewModel.updateQueuedRequest(otherId, "other edited")
        fixture.viewModel.selectSession(PARENT)
        runCurrent()
        finish(other)
        assertEquals(listOf(PARENT to "current", OTHER to "current"), executions)
        gate.release.complete(Unit)
        reorder.join()
        val otherEdited = starts.receive()
        assertEquals(OTHER, otherEdited.context.sessionId)
        assertEquals("other edited", otherEdited.request)
        assertQueue(PARENT, "parent second", "parent first")
        assertQueue(OTHER, "other second")
        finish(otherEdited)
        val otherSecond = starts.receive()
        assertEquals(OTHER, otherSecond.context.sessionId)
        assertEquals("other second", otherSecond.request)
        finish(otherSecond)
        finish(parent)
        val parentSecond = starts.receive()
        assertEquals(PARENT, parentSecond.context.sessionId)
        assertEquals("parent second", parentSecond.request)
        finish(parentSecond)
        val parentFirst = starts.receive()
        assertEquals(PARENT, parentFirst.context.sessionId)
        assertEquals("parent first", parentFirst.request)
        finish(parentFirst)
        runCurrent()

        assertQueue(PARENT)
        assertQueue(OTHER)
        assertCompletedOrder(PARENT, "current", "parent second", "parent first")
        assertCompletedOrder(OTHER, "current", "other edited", "other second")
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        assertTrue(fixture.notifications.peek(OTHER).isEmpty())
    }

    @Test
    fun deletingAnotherSessionCannotDiscardTheSurvivingQueuesCommittedReorder() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        assertEquals(setOf(OTHER), manager.deleteSession(OTHER))
        finish(current)
        runCurrent()
        assertTrue(reorder.isActive)
        assertEquals(listOf("first", "second"), queue().map { it.request })
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        gate.release.complete(Unit)
        reorder.join()
        val second = starts.receive()
        assertEquals("second", second.request)
        assertQueue(PARENT, "first")
        assertFalse(OTHER in manager.queuedRequests.value)
        finish(second)
        val first = starts.receive()
        assertEquals("first", first.request)
        finish(first)
        assertQueue(PARENT)
        assertCompletedOrder(PARENT, "current", "second", "first")
    }

    @Test
    fun aNewExplicitRequestAfterStopDrainsWhenAnOldEnqueuesConfirmationCleanupFinishesLast() = runTest(dispatcher, timeout = 15.seconds) {
        assertNewRequestSurvivesOlderCleanup(planRejected = false)
    }

    @Test
    fun aNewExplicitRequestAfterPlanRejectionDrainsWhenAnOldEnqueuesConfirmationCleanupFinishesLast() = runTest(dispatcher, timeout = 15.seconds) {
        assertNewRequestSurvivesOlderCleanup(planRejected = true)
    }

    @Test
    fun unavailableExecutionSourceCannotPreventLocalRemovalEditingOrReordering() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("remove me")
        enqueue("edit me")
        enqueue("move me")
        runCurrent()
        every { fixture.dependencies.remoteSshConnection.captureIdentity() } throws IllegalStateException("Remote source unavailable")
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        assertLocalMetadataRemainsEditable()
        assertTrue(current.job.isActive)
        assertEquals(1, executions.size)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun aSourceSelectionRoundTripCannotDisableLocalMetadataOrAuthorizeOldRequestsOnTheNewRevision() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        enqueue("remove me")
        enqueue("edit me")
        enqueue("move me")
        runCurrent()
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        fixture.executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
        assertLocalMetadataRemainsEditable()
        assertTrue(current.job.isActive)
        assertEquals(1, executions.size)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun aNewRequestAcceptedAfterSourceRoundTripWaitsForTheOldOwnerAndRunsOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        fixture.executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
        enqueue("new request after source round trip")
        runCurrent()
        assertQueue(PARENT, "new request after source round trip")
        assertTrue(current.job.isActive)
        assertEquals(listOf(PARENT to "current"), executions)
        current.events.send(AgentEvent.AssistantDelta("late event from the original source"))
        current.events.close()
        current.job.join()
        assertTrue(current.job.isCancelled)
        val next = starts.receive()
        assertEquals("new request after source round trip", next.request)
        finish(next)
        runCurrent()

        assertQueue(PARENT)
        assertEquals(listOf("current", "new request after source round trip"), executions.map { it.second })
        assertEquals(2, ledger.runs.size)
        assertEquals("INTERRUPTED", ledger.requests.values.single { payload(it).request == "current" }.status)
        assertEquals("COMPLETED", ledger.requests.values.single { payload(it).request == "new request after source round trip" }.status)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun profileChangesAfterEachMetadataCommitStillPublishOnlyTheCommittedSurvivingRows() = runTest(dispatcher, timeout = 15.seconds) {
        val profileRevision = MutableStateFlow(0L)
        every { fixture.dependencies.containerSettingsRepository.activeProfileSelectionRevision } answers { profileRevision.value }
        every { fixture.dependencies.containerSettingsRepository.activeProfileSelectionRevisions } returns profileRevision
        val current = startCurrent()
        enqueue("remove me")
        enqueue("edit me")
        enqueue("move me")
        runCurrent()
        val original = queue()
        val reorderCommit = Gate(afterCommit = true)
        reorderGate = reorderCommit
        val reorder = manager.moveQueuedRequest(PARENT, 2, 0)
        reorderCommit.entered.await()
        profileRevision.value++
        reorderCommit.release.complete(Unit)
        reorder.join()
        runCurrent()
        assertQueue(PARENT, "move me", "remove me", "edit me")
        assertEquals(queue(), fixture.viewModel.queuedRequests.value)

        val editCommit = Gate(afterCommit = true)
        editGate = editCommit
        val edit = manager.updateQueuedRequest(PARENT, original[1].id, "edited locally")
        editCommit.entered.await()
        profileRevision.value++
        editCommit.release.complete(Unit)
        edit.join()
        runCurrent()
        assertQueue(PARENT, "move me", "remove me", "edited locally")
        assertEquals(queue(), fixture.viewModel.queuedRequests.value)

        val removalCommit = Gate(afterCommit = true)
        abandonGate = removalCommit
        val removal = manager.removeQueuedRequest(PARENT, original.first().id)
        removalCommit.entered.await()
        profileRevision.value++
        removalCommit.release.complete(Unit)
        removal.join()
        runCurrent()
        assertQueue(PARENT, "move me", "edited locally")
        assertEquals(queue(), fixture.viewModel.queuedRequests.value)
        assertTrue(current.job.isActive)
        assertEquals(1, executions.size)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    @Test
    fun compactionCompletionDuringCommittedReorderSurvivesDeletionOfAnotherSession() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val releaseCompaction = CompletableDeferred<Unit>()
        coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            releaseCompaction.await()
            true
        }
        val compaction = requireNotNull(manager.compactSession(PARENT, WORKSPACE))
        entered.await()
        enqueue("first")
        enqueue("second")
        runCurrent()
        val gate = Gate(afterCommit = true)
        reorderGate = gate
        val reorder = manager.moveQueuedRequest(PARENT, 1, 0)
        gate.entered.await()
        assertEquals(setOf(OTHER), manager.deleteSession(OTHER))
        releaseCompaction.complete(Unit)
        compaction.join()
        runCurrent()
        assertTrue(reorder.isActive)
        assertNull(fixture.jobs[PARENT])
        assertTrue(executions.isEmpty())
        gate.release.complete(Unit)
        reorder.join()
        val second = starts.receive()
        assertEquals("second", second.request)
        assertQueue(PARENT, "first")
        finish(second)
        val first = starts.receive()
        assertEquals("first", first.request)
        finish(first)
        assertQueue(PARENT)
        assertCompletedOrder(PARENT, "second", "first")
    }

    @Test
    fun aParentRejectionEventCannotAbandonANewInputAcceptedAfterItsImmediateDecision() = runTest(dispatcher, timeout = 15.seconds) {
        assertInputAcceptedBetweenRejectionDecisionAndEventRemainsPending(PARENT)
    }

    @Test
    fun aChildRejectionEventAndItsOwnStopReceiptCannotAbandonANewInputAcceptedAfterItsImmediateDecision() = runTest(dispatcher, timeout = 15.seconds) {
        fixture.jobs[PARENT] = Job()
        assertInputAcceptedBetweenRejectionDecisionAndEventRemainsPending(CHILD)
    }

    private suspend fun TestScope.assertInterjectionSurvivesUnrelatedSessionChange(changeOther: suspend () -> Unit) {
        val current = startCurrent()
        enqueue("interject me")
        runCurrent()
        val queued = queue().single()
        val gate = Gate(afterCommit = true).also { abandonGate = it }
        val interject = manager.interjectQueuedRequest(PARENT, queued.id)
        gate.entered.await()
        assertEquals("ABANDONED", ledger.requests.getValue(queued.id).status)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        changeOther()
        runCurrent()
        assertTrue(interject.isActive)
        assertEquals(queued, queue().single())

        gate.release.complete(Unit)
        interject.join()
        runCurrent()
        assertFalse(interject.isCancelled)
        assertQueue(PARENT)
        assertEquals("ABANDONED", ledger.requests.getValue(queued.id).status)
        val pending = fixture.notifications.peek(PARENT).single()
        assertEquals(AgentNotificationKind.USER_MESSAGE, pending.kind)
        assertEquals(queued.id, pending.eventId)
        assertEquals(queued.request, pending.message)
        assertNull(fixture.recoveryRepository.notificationRequest(PARENT, pending.seq))
        assertTrue(fixture.notifications.peek(OTHER).isEmpty())
        assertTrue(current.job.isActive)
        assertEquals(listOf(PARENT to "current"), executions)
        assertEquals(1, ledger.runs.size)
    }

    private suspend fun TestScope.assertInputAcceptedBetweenRejectionDecisionAndEventRemainsPending(sessionId: String) {
        val releaseRejectionEvent = CompletableDeferred<Unit>()
        val releaseOldWorkflow = CompletableDeferred<Unit>()
        val rejectionCommitted = CompletableDeferred<Unit>()
        rejectedPlanCommit = rejectionCommitted
        val approval = PendingPlanApproval("input-plan-$sessionId", sessionId, "Plan", "Inspect the queue")
        every { fixture.workflow.executeEvents("current", any(), any()) } answers {
            val turn = Turn(firstArg(), secondArg())
            executions += requireNotNull(turn.context.sessionId) to turn.request
            flow {
                starts.send(turn)
                val decision = fixture.plans.awaitApproval(approval)
                assertFalse(decision.approved)
                releaseRejectionEvent.await()
                emit(AgentEvent.PlanRejected)
                releaseOldWorkflow.await()
            }
        }
        val current = startCurrent(sessionId)
        fixture.plans.pendingPlan.first { it?.id == approval.id }
        manager.resolvePlanApproval(approval.id, approved = false)
        val gate = Gate(afterCommit = true)
        enqueueGate = gate
        enqueue("new input after rejection", sessionId = sessionId)
        gate.entered.await()
        val accepted = ledger.requests.values.single { payload(it).request == "new input after rejection" }
        assertEquals("QUEUED", accepted.status)
        releaseRejectionEvent.complete(Unit)
        rejectionCommitted.await()
        if (sessionId != CHILD) releaseOldWorkflow.complete(Unit)
        current.job.join()
        runCurrent()
        assertTrue(gate.release.isCompleted.not())
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(accepted.id).status)
        gate.release.complete(Unit)
        runCurrent()
        assertQueue(sessionId, "new input after rejection")
        val pending = fixture.recoveryRepository.observePending(sessionId).first()
        assertEquals(listOf(accepted.id), pending.map { it.request.id })
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(accepted.id).status)
        assertEquals(listOf(sessionId to "current"), executions)
        assertNull(fixture.jobs[sessionId])
        assertTrue(fixture.notifications.peek(sessionId).isEmpty())
        if (sessionId == CHILD) assertEquals(1, fixture.notifications.peek(PARENT).count { it.kind == AgentNotificationKind.SUBAGENT })
        releaseOldWorkflow.complete(Unit)
    }

    private suspend fun TestScope.assertLocalMetadataRemainsEditable() {
        val original = queue()
        fixture.viewModel.removeQueuedRequest(original.first().id)
        fixture.viewModel.updateQueuedRequest(original[1].id, "edited locally")
        fixture.viewModel.moveQueuedRequest(1, 0)
        runCurrent()
        assertQueue(PARENT, "move me", "edited locally")
        assertEquals(queue(), fixture.viewModel.queuedRequests.value)
        assertEquals("ABANDONED", ledger.requests.getValue(original.first().id).status)
        assertEquals(1, ledger.requests.values.map { it.environment }.distinct().size)
    }

    private suspend fun TestScope.assertNewRequestSurvivesOlderCleanup(planRejected: Boolean) {
        val current = startCurrent()
        val accepted = Gate(afterCommit = true)
        val confirmation = Gate(afterCommit = false)
        enqueueGate = accepted
        confirmationGate = confirmation
        enqueue("stale enqueue")
        accepted.entered.await()
        if (planRejected) {
            finish(current, AgentEvent.PlanRejected)
        } else {
            manager.stopAgentSession(PARENT)
            current.job.join()
        }
        runCurrent()
        accepted.release.complete(Unit)
        confirmation.entered.await()
        enqueue("new explicit request")
        runCurrent()
        assertQueue(PARENT, "new explicit request")
        assertEquals(1, executions.size)
        assertNull(fixture.jobs[PARENT])
        confirmation.release.complete(Unit)
        val next = starts.receive()
        assertEquals("new explicit request", next.request)
        finish(next)
        runCurrent()

        assertQueue(PARENT)
        assertEquals(listOf("current", "new explicit request"), executions.map { it.second })
        assertEquals("ABANDONED", ledger.requests.values.single { payload(it).request == "stale enqueue" }.status)
        assertEquals("COMPLETED", ledger.requests.values.single { payload(it).request == "new explicit request" }.status)
        assertEquals(2, ledger.runs.size)
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
    }

    private fun enqueue(request: String, modelRequest: String = request, sessionId: String = PARENT) {
        manager.enqueueAgentRequest(request, modelRequest = modelRequest, projectRoot = WORKSPACE, targetSessionId = sessionId)
    }

    private suspend fun startCurrent(sessionId: String = PARENT): Turn {
        val job = manager.executeAgentRequestStream("current", projectRoot = WORKSPACE, targetSessionId = sessionId)
        return starts.receive().also { it.job = job }
    }

    private suspend fun finish(turn: Turn, event: AgentEvent = AgentEvent.Completed) {
        val job = fixture.jobs.getValue(requireNotNull(turn.context.sessionId))
        turn.events.send(event)
        turn.events.close()
        job.join()
    }

    private fun queue(sessionId: String = PARENT) = manager.queuedRequests.value[sessionId].orEmpty()

    private fun payload(request: RecoveryRequestEntity) = Json.decodeFromString<RecoveryRequestPayload>(request.payloadJson)

    private fun persistedQueue(sessionId: String) = ledger.requests.values.filter {
        it.sessionId == sessionId && it.generation == ledger.sessions[sessionId]?.executionGeneration &&
            it.status in setOf("QUEUED", "AWAITING_CONFIRMATION")
    }.sortedBy { it.queueOrder }

    private fun assertQueue(sessionId: String, vararg requests: String) {
        val memory = queue(sessionId)
        val stored = persistedQueue(sessionId)
        assertEquals(requests.toList(), memory.map { it.request })
        assertEquals(memory.map { it.id }, stored.map { it.id })
        assertEquals(memory.map { it.request }, stored.map { payload(it).request })
        assertEquals(memory.map { it.modelRequest }, stored.map { payload(it).modelRequest })
        assertEquals(memory.size, memory.map { it.id }.distinct().size)
    }

    private fun assertCompletedOrder(sessionId: String, vararg requests: String) {
        val completed = ledger.requests.values.filter { it.sessionId == sessionId && it.status == "COMPLETED" }.sortedBy { it.queueOrder }
        assertEquals(requests.toList(), completed.map { payload(it).modelRequest })
        assertEquals(requests.toList(), executions.filter { it.first == sessionId }.map { it.second })
        assertEquals(completed.map { it.id }.toSet(), ledger.runs.values.filter { it.sessionId == sessionId }.map { it.requestId }.toSet())
        assertEquals(completed.size, ledger.runs.values.count { it.sessionId == sessionId })
    }

    private fun backgroundNotification() = PendingNotification(
        AgentNotificationKind.BACKGROUND_TASK, "terminal", "Command finished", NotificationOutcome.COMPLETED)

    private class Gate(private val afterCommit: Boolean) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun beforeCommit() {
            if (!afterCommit) awaitRelease()
        }

        suspend fun afterCommit() {
            if (afterCommit) awaitRelease()
        }

        private suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }

    private class Turn(val request: String, val context: AgentContext) {
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        lateinit var job: Job
    }

    companion object {
        private const val WORKSPACE = "/work"
        private const val OTHER = "other-root"
    }
}
