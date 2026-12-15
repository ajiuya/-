package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.command.SlashCommandContext
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.model.ModelInputSnapshot
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequest
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryRun
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.recovery.RecoveryToolCall
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.belongsToChatWorkspace
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
class RecoveryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ledger = RecoveryDaoFixture()
    private val backendRuns = Channel<BackendRun>(Channel.UNLIMITED)
    private val backendCalls = CopyOnWriteArrayList<BackendRun>()
    private val environmentChanges = MutableSharedFlow<Unit>(replay = 1)
    private val associatedWorkspaceRef = WorkspaceRef.nativeLocal("test", WORKSPACE)
    private val workspaceSelection = MutableStateFlow(WorkspaceRepository.Selection(null))
    private val remoteTransport = MutableStateFlow<RemoteConnectionIdentity?>(null)
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var repository: RecoveryRepository
    private lateinit var context: Context
    private val vm get() = fixture.viewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        context = ApplicationProvider.getApplicationContext()
        openViewModel()
    }

    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun restartedRunningRequestShowsDraftCardWithoutStartingWorkflowOrRewritingMessages() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("interrupted", draft = "Unverified partial response")
        val original = ledger.messages.toMap()

        val bubble = snapshot(interrupted.request.id)
        val detail = repository.observePending(PARENT).first().single()
        runCurrent()

        assertEquals("Request interrupted", detail.payload.request)
        assertEquals("Unverified partial response", detail.draft?.text)
        assertTrue(bubble.items.single().environmentMatches)
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals("INTERRUPTED", ledger.runs.getValue(interrupted.run.id).status)
        assertEquals(original, ledger.messages)
        assertEquals(setOf(interrupted.run.id), ledger.runs.keys)
        assertTrue(fixture.jobs.isEmpty())
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertTrue(backendCalls.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun restartedQueuedRequestStaysInCardUntilExplicitConfirmation() = runTest(dispatcher, timeout = 15.seconds) {
        val request = seedQueued("queued")

        val bubble = snapshot(request.id)
        assertTrue(bubble.items.single().environmentMatches)
        runCurrent()
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(request.id).status)
        assertTrue(ledger.runs.isEmpty())
        assertTrue(ledger.messages.isEmpty())
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertTrue(backendCalls.isEmpty())

        vm.continueRecovery(bubble)
        val run = backendRuns.receive()
        assertEquals(request.inputMessageId, run.context.inputMessageId)
        assertEquals("Request queued", ledger.messages.getValue(request.inputMessageId).content)
        assertEquals(setOf(request.inputMessageId), ledger.messages.keys)
        assertNotNull(run.context.recoveryRunId)
        val hidden = vm.recoveryBubble.first { it.scope == bubble.scope && it.items.isEmpty() }
        assertTrue(hidden.batch.isEmpty())
        assertTrue(hidden.continueTargets.isEmpty())
        assertFalse(hidden.busy)
        assertEquals("RUNNING", ledger.requests.getValue(request.id).status)
        assertTrue(run.owner.isActive)
        complete(run)
        assertEquals("COMPLETED", ledger.requests.getValue(request.id).status)
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun killedAutonomousTurnWithoutAUserRowResumesItsDraftInsteadOfDispatchingAgain() = runTest(dispatcher, timeout = 15.seconds) {
        val previous = RecoveryRepository(ledger.dao)
        val request = previous.enqueue(PARENT, RecoveryRequestPayload("Continue the goal", WORKSPACE,
            origin = com.aicode.feature.agent.domain.recovery.RecoveryOrigin.GOAL,
            isAutoTrigger = true, persistUserMessage = false), Json.encodeToString(fixture.projectIdentity))
        val old = checkNotNull(previous.claim(request.id, request.environment))
        val step = checkNotNull(previous.beginStep(old.id))
        assertTrue(previous.saveDraft(old.id, step, "First half of the answer", force = true))
        val bubble = snapshot(request.id)
        assertTrue(backendCalls.isEmpty())
        vm.continueRecovery(bubble)
        val resumed = backendRuns.receive()
        assertTrue(resumed.context.requireFreshFileRead)
        assertTrue(resumed.request.contains("First half of the answer"))
        assertTrue(resumed.request.contains("Continue the goal"))
        assertTrue(resumed.context.inputMessageId.startsWith("resume_"))
        assertFalse(request.inputMessageId in ledger.messages)
        complete(resumed)
    }

    @Test
    fun notificationBodySurvivesAcknowledgedInputBeforeModelSnapshotIsFrozen() = runTest(dispatcher, timeout = 15.seconds) {
        val notificationText = "[Saved task notification] child interrupted; inspect current files"
        val previous = RecoveryRepository(ledger.dao)
        val request = previous.enqueue(PARENT, RecoveryRequestPayload("Handle saved notifications", WORKSPACE,
            modelRequest = notificationText, origin = com.aicode.feature.agent.domain.recovery.RecoveryOrigin.NOTIFICATION,
            notificationSeqs = listOf(7)), Json.encodeToString(fixture.projectIdentity), requestId = "notice", inputMessageId = "notice-input")
        assertTrue(previous.awaitConfirmation(request.id))
        vm.continueRecovery(snapshot(request.id))
        val first = backendRuns.receive()
        assertEquals(notificationText, ledger.messages.getValue(request.inputMessageId).content)
        assertNull(ledger.messages.getValue(request.inputMessageId).modelInputSnapshotJson)
        assertTrue(7L in ledger.deliveredNotificationSeqs)
        first.owner.cancel()
        first.owner.join()
        fixture.closeUi()
        fixture.closeProcessOwner().join()
        openViewModel()
        vm.continueRecovery(snapshot(request.id))
        val resumed = backendRuns.receive()
        assertTrue(resumed.context.history.filterIsInstance<AgentMessage.UserMessage>().any {
            it.id == request.inputMessageId && it.content == notificationText
        })
        assertFalse(resumed.request.contains("Handle saved notifications"))
        complete(resumed)
    }

    @Test
    fun staleRecoveryCardAbandonDoesNotStopTheConfirmedWorkflow() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("late-abandon")
        val bubble = snapshot(interrupted.request.id)
        vm.continueRecovery(bubble)
        val run = backendRuns.receive()
        val runId = requireNotNull(run.context.recoveryRunId)
        val writes = ledger.writes.toList()

        vm.abandonRecovery(bubble)
        runCurrent()

        assertEquals(writes, ledger.writes)
        assertTrue(repository.isCurrent(runId))
        assertSame(run.owner, fixture.jobs[PARENT])
        assertEquals(1, backendCalls.size)
        complete(run)
        assertEquals("COMPLETED", ledger.requests.getValue(interrupted.request.id).status)
    }

    @Test
    fun pendingCardAbandonIsSessionScopedAndDoesNotExecuteAnything() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("abandon")
        val bubble = snapshot(interrupted.request.id)
        vm.selectSession(OTHER)
        vm.abandonRecovery(bubble)
        runCurrent()
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        vm.selectSession(PARENT)
        vm.abandonRecovery(snapshot(interrupted.request.id))
        runCurrent()

        assertEquals("ABANDONED", ledger.requests.getValue(interrupted.request.id).status)
        assertTrue(fixture.jobs.isEmpty())
        assertTrue(backendCalls.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun confirmationInDifferentProfileRefusesWorkflowAndDoesNotClearPersistentHold() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("profile")
        assertTrue(repository.holdSession(PARENT, "process_interrupted"))
        val matching = snapshot(interrupted.request.id)
        assertTrue(matching.items.single().environmentMatches)
        val otherProfile = fixture.projectIdentity.copy(profileId = "different-profile")
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns ProjectMemoryCapture(otherProfile) {}
        environmentChanges.emit(Unit)
        val before = ledger.messages.toMap()
        val mismatched = vm.recoveryBubble.first { bubble ->
            bubble.scope == matching.scope && bubble.items.singleOrNull()?.environmentMatches == false
        }
        assertEquals(matching.items.single().target, mismatched.items.single().target)

        vm.continueRecovery(mismatched)
        vm.continueRecovery(matching)
        runCurrent()
        vm.recovering.first { !it }

        assertEquals("process_interrupted", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals(setOf(interrupted.run.id), ledger.runs.keys)
        assertEquals(before, ledger.messages)
        assertTrue(backendCalls.isEmpty())
        assertTrue(fixture.jobs.isEmpty())
        assertFalse(vm.recovering.value)
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun explicitInputAfterProfileSwitchLeavesOlderRecoveryBoundToItsOriginalContainer() = runTest(dispatcher, timeout = 20.seconds) {
        val pending = requireNotNull(repository.request(seedPending("old-request").id))
        val oldBubble = snapshot(pending.id)
        val newRef = WorkspaceRef.nativeLocal("new-profile", WORKSPACE)
        val current = fixture.projectIdentity.copy(profileId = "new-profile")
        every { fixture.projectJournal.sessionIdentity(PARENT) } returns fixture.projectIdentity
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
            check(secondArg<ProjectMemoryIdentity?>()?.let { it == current } != false)
            ProjectMemoryCapture(current) {}
        }
        workspaceSelection.value = WorkspaceRepository.Selection(Workspace("Recovery", WORKSPACE, ref = newRef))
        vm.setWorkspace(WORKSPACE, workspaceSelection.value.id, newRef)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        vm.continueRecovery(oldBubble)
        runCurrent()
        vm.recovering.first { !it }
        assertTrue(backendCalls.isEmpty())
        vm.enqueueAgentRequest("Start a new task", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val turn = backendRuns.receive()
        assertEquals(current, turn.context.projectMemoryIdentity)
        assertTrue(turn.context.requireFreshFileRead)
        complete(turn)
        assertEquals(pending, repository.request(pending.id))
        assertEquals(1, backendCalls.size)
        assertEquals(associatedWorkspaceRef, fixture.sessionRows.getValue(PARENT).workspaceRef)
    }

    @Test
    fun newLocalInputDoesNotRestartAnotherProfilesActiveGoal() = runTest(dispatcher, timeout = 15.seconds) {
        activateGoal()
        every { fixture.projectJournal.sessionIdentity(PARENT) } returns fixture.projectIdentity.copy(profileId = "old-profile")
        vm.enqueueAgentRequest("New task", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val request = backendRuns.receive()
        assertEquals(fixture.projectIdentity, request.context.projectMemoryIdentity)
        assertEquals(GoalStatus.PAUSED, request.context.goalStatus)
        assertTrue(request.context.requireFreshFileRead)
        complete(request)
        assertEquals(1, backendCalls.size)
        assertTrue(vm.queuedRequests.value.isEmpty())
    }

    @Test
    fun sharedChatOnlyDispatchesNotificationsFromTheActiveProfile() = runTest(dispatcher, timeout = 20.seconds) {
        val original = WorkspaceRef.nativeLocal("old-profile", WORKSPACE)
        putSession(associatedSession(fixture.sessionRows.getValue(PARENT), original))
        every { fixture.projectJournal.sessionIdentity(PARENT) } returns fixture.projectIdentity
        val previous = fixture.notifications.enqueue(PARENT, PendingNotification(AgentNotificationKind.BACKGROUND_TASK,
            "old", "Old tab", NotificationOutcome.COMPLETED, localProfileId = original.profileId))
        val late = TabFinishedEvent("late", "Late tab", "old command", 0, PARENT, localProfileId = original.profileId)
        fixture.terminalEvents.emit(late)
        fixture.terminalEvents.emit(late.copy(localProfileId = null))
        runCurrent()
        assertTrue(backendCalls.isEmpty())
        assertEquals(listOf(previous), fixture.notifications.peek(PARENT).map { it.seq })
        fixture.terminalEvents.emit(TabFinishedEvent("current", "Current tab", "current command", 0, PARENT,
            localProfileId = associatedWorkspaceRef.profileId))
        val run = backendRuns.receive()
        assertTrue(run.request.contains("current command"))
        assertFalse(run.request.contains("Old tab") || run.request.contains("old command"))
        assertEquals(fixture.projectIdentity, run.context.projectMemoryIdentity)
        complete(run)
        assertFalse(previous in ledger.deliveredNotificationSeqs)
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun repeatedConfirmationsCreateOnlyOneNewRunAcrossPreparationExecutionAndCompletion() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("duplicate")
        val bubble = snapshot(interrupted.request.id)
        val loadingAttachments = CompletableDeferred<Unit>()
        val releaseAttachments = CompletableDeferred<Unit>()
        coEvery { fixture.persistence.loadAttachmentImages(any()) } coAnswers {
            loadingAttachments.complete(Unit)
            releaseAttachments.await()
            emptyList()
        }

        vm.continueRecovery(bubble)
        vm.continueRecovery(bubble)
        loadingAttachments.await()
        runCurrent()
        assertTrue(vm.recovering.value)
        val preparing = vm.recoveryBubble.first { it.scope == bubble.scope && it.items.isEmpty() }
        assertTrue(preparing.continueTargets.isEmpty())
        assertFalse(preparing.busy)
        vm.abandonRecovery(preparing)
        vm.continueRecovery(bubble)
        runCurrent()
        assertEquals(2, ledger.runs.size)
        assertTrue(backendCalls.isEmpty())

        releaseAttachments.complete(Unit)
        val run = backendRuns.receive()
        val runId = requireNotNull(run.context.recoveryRunId)
        assertNotEquals(interrupted.run.id, runId)
        assertEquals(interrupted.request.id, ledger.runs.getValue(runId).requestId)
        assertSame(run.owner, fixture.jobs[PARENT])
        vm.continueRecovery(bubble)
        runCurrent()
        assertEquals(2, ledger.runs.size)
        assertEquals(1, backendCalls.size)
        complete(run)
        vm.continueRecovery(bubble)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals(2, ledger.runs.size)
        assertEquals(1, backendCalls.size)
        assertFalse(vm.recovering.value)
        verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun loadingAndStreamingHideOnlyTheirSessionWithoutDisablingIdleChildDuringPreparation() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = seedPending("preparing-parent")
        val parentLater = seedPending("preparing-parent-later")
        val initial = snapshot(parent.id, parentLater.id)
        val loadingAttachments = CompletableDeferred<Unit>()
        val releaseAttachments = CompletableDeferred<Unit>()
        coEvery { fixture.persistence.loadAttachmentImages(any()) } coAnswers {
            loadingAttachments.complete(Unit)
            releaseAttachments.await()
            emptyList()
        }
        vm.continueRecovery(initial)
        loadingAttachments.await()
        val child = seedPending("idle-child", CHILD)
        val preparing = snapshot(parentLater.id, child.id)
        assertTrue(preparing.busy)
        assertTrue(vm.recovering.value)
        val stored = ledger.requests.toMap()
        val writes = ledger.writes.toList()

        for (state in listOf(AgentUIState.Loading, AgentUIState.Streaming)) {
            fixture.agentStates.value += PARENT to state
            runCurrent()
            val visible = vm.recoveryBubble.first { bubble ->
                bubble.scope == initial.scope && bubble.items.map { it.target.requestId } == listOf(child.id)
            }
            assertEquals(1, visible.items.size)
            assertEquals(listOf(child.id), visible.batch.map { it.target.requestId })
            assertEquals(visible.batch.map { it.target }, visible.continueTargets)
            assertEquals(setOf(PARENT), visible.runningSessions)
            assertFalse(visible.busy)
            assertTrue(vm.recovering.value)
            assertEquals(stored, ledger.requests)
            assertEquals(writes, ledger.writes)
        }

        fixture.agentStates.value += PARENT to AgentUIState.Error("Preparation is still pending")
        runCurrent()
        val visibleAgain = vm.recoveryBubble.first { bubble ->
            bubble.scope == initial.scope && bubble.items == preparing.items
        }
        assertTrue(visibleAgain.busy)
        assertTrue(visibleAgain.runningSessions.isEmpty())
        releaseAttachments.complete(Unit)
        val run = backendRuns.receive()
        assertRecoveryRun(parent, run)
        val childOnly = snapshot(child.id)
        assertFalse(childOnly.busy)
        assertEquals(childOnly.batch.map { it.target }, childOnly.continueTargets)
        complete(run)
        val idle = snapshot(parentLater.id, child.id)
        assertFalse(idle.busy)
        assertTrue(idle.runningSessions.isEmpty())
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parentLater.id).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(child.id).status)
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun failedPreparationRestoresTheClaimedRequestAndItsLaterPendingItem() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("handoff-failed")
        val later = seedPending("handoff-later")
        val bubble = snapshot(interrupted.request.id, later.id)
        val loadingAttachments = CompletableDeferred<Unit>()
        val releaseAttachments = CompletableDeferred<Unit>()
        coEvery { fixture.persistence.loadAttachmentImages(any()) } coAnswers {
            loadingAttachments.complete(Unit)
            releaseAttachments.await()
            throw IllegalStateException("Attachment unavailable")
        }

        vm.continueRecovery(bubble)
        loadingAttachments.await()
        val claimed = requireNotNull(ledger.requests.getValue(interrupted.request.id).activeRunId)
        assertNotEquals(interrupted.run.id, claimed)
        val preparing = vm.recoveryBubble.first {
            it.scope == bubble.scope && it.busy && it.items.map { item -> item.target.requestId } == listOf(later.id)
        }
        assertEquals(listOf(later.id), preparing.continueTargets.map { it.requestId })
        assertTrue(backendCalls.isEmpty())
        val pendingOnly = snapshot(later.id)
        assertTrue(pendingOnly.busy)
        assertEquals("RUNNING", ledger.requests.getValue(interrupted.request.id).status)

        releaseAttachments.complete(Unit)
        vm.recovering.first { !it }
        ledger.refreshPendingScopeRows()
        val restored = vm.recoveryBubble.first { current ->
            current.scope == bubble.scope && !current.busy &&
                current.items.map { it.target.requestId } == listOf(interrupted.request.id, later.id) &&
                current.items.first().target.activeRunId == claimed
        }
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals("INTERRUPTED", ledger.runs.getValue(claimed).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(later.id).status)
        assertEquals(listOf(interrupted.request.id), restored.batch.map { it.target.requestId })
        assertEquals(restored.batch.map { it.target }, restored.continueTargets)
        assertTrue(restored.runningSessions.isEmpty())
        assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
        assertTrue(fixture.jobs.isEmpty())
        assertTrue(backendCalls.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun failedConfirmedRunRestoresItsPendingItemsWithoutStartingTheLaterRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("failed-confirmed")
        val later = seedPending("after-failure")
        vm.continueRecovery(snapshot(interrupted.request.id, later.id))
        val run = backendRuns.receive()
        val activeRunId = requireNotNull(run.context.recoveryRunId)
        val hidden = snapshot()
        assertEquals(setOf(PARENT), hidden.runningSessions)
        assertEquals("RUNNING", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(later.id).status)

        run.send(AgentEvent.Failed("Network unavailable"))
        run.events.close()
        run.owner.join()
        runCurrent()
        val restored = snapshot(interrupted.request.id, later.id)
        assertFalse(restored.busy)
        assertTrue(restored.runningSessions.isEmpty())
        assertEquals(activeRunId, restored.items.first().target.activeRunId)
        assertEquals(listOf(interrupted.request.id), restored.batch.map { it.target.requestId })
        assertEquals(restored.batch.map { it.target }, restored.continueTargets)
        assertEquals("FAILED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(later.id).status)
        assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
        assertEquals(1, backendCalls.size)
        assertTrue(fixture.jobs.isEmpty())
    }

    @Test
    fun confirmedRunPreservesOriginalUserIdContentTimestampAndFrozenInputSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("stable-input", freezeInput = true)
        val original = ledger.messages.getValue(interrupted.request.inputMessageId)
        val originalWrites = ledger.writes.count { it == "message:${original.id}" }

        vm.continueRecovery(snapshot(interrupted.request.id))
        val run = backendRuns.receive()
        val runId = requireNotNull(run.context.recoveryRunId)
        val resumeId = "resume_$runId"

        assertEquals(original, ledger.messages[original.id])
        assertEquals(originalWrites, ledger.writes.count { it == "message:${original.id}" })
        assertEquals(original.id, repository.request(interrupted.request.id)?.inputMessageId)
        assertEquals(resumeId, run.context.inputMessageId)
        assertEquals(PARENT, ledger.messages.getValue(resumeId).sessionId)
        assertEquals(MessageRole.USER.name, ledger.messages.getValue(resumeId).role)
        assertNotNull(original.modelInputSnapshotJson)
        assertTrue(run.context.persistInputSnapshot)
        assertFalse(run.context.transientInput)
        assertTrue(run.request.contains("Do not replay previous tool calls"))
        assertFalse(run.request.contains("Request stable-input"))
        assertTrue(run.context.requireFreshFileRead)
        assertTrue(run.request.contains("Current Todo state"))
        assertEquals(original.id, ledger.messages.getValue(resumeId).continuationOfMessageId)
        complete(run)
        assertEquals(original, ledger.messages[original.id])
        assertEquals(setOf(original.id, resumeId), ledger.messages.keys)
    }

    @Test
    fun interruptedRunWithoutCommittedUserReusesStableInputIdInsteadOfCreatingResumeInput() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("before-input", commitInput = false)

        vm.continueRecovery(snapshot(interrupted.request.id))
        val run = backendRuns.receive()

        assertEquals(interrupted.request.inputMessageId, run.context.inputMessageId)
        assertEquals("Request before-input", run.request)
        assertEquals(setOf(interrupted.request.inputMessageId), ledger.messages.keys)
        assertEquals("Request before-input", ledger.messages.getValue(interrupted.request.inputMessageId).content)
        assertNotEquals(interrupted.run.id, run.context.recoveryRunId)
        complete(run)
        assertEquals(1, ledger.writes.count { it == "message:${interrupted.request.inputMessageId}" })
    }

    @Test
    fun unknownAndUnexecutedCallsGetPairedErrorResultsBeforeWorkflowWithoutReexecutingTools() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("tools", toolCalls = true)
        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "Bash"
        every { fixture.tools.getAvailableTools() } returns listOf(tool)

        val bubble = snapshot(interrupted.request.id)
        assertEquals(setOf(RecoveryToolCall("unknown-call", "Bash")), bubble.items.single().target.unknownTools)
        val writes = ledger.writes.toList()
        vm.continueRecovery(bubble, unknownToolsVerified = false)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals(writes, ledger.writes)
        assertTrue(backendCalls.isEmpty())
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }

        vm.continueRecovery(bubble, unknownToolsVerified = true)
        val run = backendRuns.receive()
        val expected = mapOf("unknown-call" to "RESULT_UNKNOWN", "waiting-call" to "NOT_EXECUTED", "declared-call" to "NOT_EXECUTED")
        assertEquals(listOf(tool), run.tools)

        expected.forEach { (callId, code) ->
            val result = ledger.messages.getValue("tool_$callId")
            assertEquals(PARENT, result.sessionId)
            assertEquals(MessageRole.TOOL.name, result.role)
            assertEquals(callId, result.toolCallId)
            assertEquals("Bash", result.toolName)
            assertTrue(result.isError)
            val transport = Json.parseToJsonElement(result.content).jsonObject
            assertEquals("error", transport.getValue("status").jsonPrimitive.content)
            assertEquals(code, transport.getValue("code").jsonPrimitive.content)
            val savedTool = ledger.tools.getValue(interrupted.run.id to callId)
            assertEquals("FINISHED", savedTool.status)
            assertEquals(result.id, savedTool.resultMessageId)
            assertEquals("assistant-tools", savedTool.assistantMessageId)
        }
        val paired = run.context.history.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(expected.keys, paired.map { it.id }.toSet())
        assertEquals(expected.keys, run.context.history.filterIsInstance<AgentMessage.AssistantMessage>()
            .single().toolCalls.map { it.id }.toSet())
        coVerify(exactly = 0) { tool.execute(any()) }
        verify(exactly = 0) { fixture.tools.getTool(any()) }
        complete(run)
        assertEquals("COMPLETED", ledger.requests.getValue(interrupted.request.id).status)
        coVerify(exactly = 0) { tool.execute(any()) }
    }

    @Test
    fun stoppingActiveGoalRunPersistsInterruptionAndCannotStartGoalContinuation() = runTest(dispatcher, timeout = 15.seconds) {
        activateGoal()
        val owner = vm.executeAgentRequestStream("Stop this goal run", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val run = backendRuns.receive()
        assertSame(owner, run.owner)
        assertNotNull(run.context.recoveryRunId)
        assertEquals(GoalStatus.ACTIVE, run.context.goalStatus)

        vm.stopAgentSession(PARENT)
        owner.join()
        runCurrent()

        assertTrue(owner.isCancelled)
        assertEquals("INTERRUPTED", ledger.runs.getValue(requireNotNull(run.context.recoveryRunId)).status)
        assertEquals(GoalStatus.PAUSED.name, fixture.sessionRows.getValue(PARENT).goalStatus)
        assertFalse(PARENT in vm.completedSessions.value)
        assertEquals(1, ledger.requests.size)
        assertEquals(1, backendCalls.size)
        assertTrue(fixture.jobs.isEmpty())
        coVerify(exactly = 1) { fixture.sessions.updateGoalStatus(PARENT, GoalStatus.PAUSED) }
        verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun recoveryBubbleRegression_stopDuringHistoryPausesActiveGoalWithoutAutomaticContinuation() = runTest(dispatcher, timeout = 15.seconds) {
        activateGoal()
        coEvery { fixture.generalSettings.goalMaxTurns() } returns 10
        coEvery { fixture.generalSettings.goalMaxTokens() } returns 100_000
        val interrupted = seedInterrupted("early-goal-stop")

        stopRecoveryDuringHistory(interrupted)
        assertEquals(GoalStatus.PAUSED.name, fixture.sessionRows.getValue(PARENT).goalStatus)
        assertEquals(setOf(interrupted.request.id), ledger.requests.keys)

        vm.enqueueAgentRequest("Explicit follow-up", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val followUp = backendRuns.receive()
        assertEquals("Explicit follow-up", followUp.request)
        assertEquals(GoalStatus.PAUSED, followUp.context.goalStatus)
        complete(followUp)

        assertEquals("COMPLETED", ledger.runs.getValue(requireNotNull(followUp.context.recoveryRunId)).status)
        assertEquals(GoalStatus.PAUSED.name, fixture.sessionRows.getValue(PARENT).goalStatus)
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals(2, ledger.requests.size)
        assertEquals(1, backendCalls.size)
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertTrue(fixture.jobs.isEmpty())
        coVerify(exactly = 0) { fixture.sessions.incrementGoalTurn(PARENT) }
    }

    @Test
    fun recoveryBubbleRegression_stopDuringHistoryLeavesOrdinaryRequestExplicitlyRecoverable() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("early-ordinary-stop")
        val request = interrupted.request
        val stoppedId = stopRecoveryDuringHistory(interrupted)
        assertNull(fixture.sessionRows.getValue(PARENT).goalStatus)
        ledger.refreshPendingScopeRows()
        val retry = vm.recoveryBubble.first { bubble ->
            !bubble.busy && bubble.items.singleOrNull()?.target?.activeRunId == stoppedId
        }
        assertEquals(request.id, retry.continueTargets.single().requestId)

        vm.continueRecovery(retry)
        val resumed = backendRuns.receive()
        val resumedId = requireNotNull(resumed.context.recoveryRunId)
        assertNotEquals(stoppedId, resumedId)
        assertEquals(request.id, ledger.runs.getValue(resumedId).requestId)
        assertTrue(resumed.context.history.filterIsInstance<AgentMessage.UserMessage>().any { it.id == request.inputMessageId })
        complete(resumed)

        assertEquals("COMPLETED", ledger.requests.getValue(request.id).status)
        assertEquals("INTERRUPTED", ledger.runs.getValue(stoppedId).status)
        assertEquals(setOf(request.id), ledger.requests.keys)
        assertEquals(1, backendCalls.size)
        assertNull(fixture.sessionRows.getValue(PARENT).goalStatus)
    }

    @Test
    fun failedGoalRunDoesNotContinueEvenIfCompletedArrivesAfterFailure() = runTest(dispatcher, timeout = 15.seconds) {
        activateGoal()
        vm.executeAgentRequestStream("Fail this goal run", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val run = backendRuns.receive()
        run.send(AgentEvent.Failed("Network unavailable"))
        run.send(AgentEvent.Completed)
        run.events.close()
        run.owner.join()
        runCurrent()

        assertEquals("FAILED", ledger.requests.values.single().status)
        assertEquals("FAILED", ledger.runs.getValue(requireNotNull(run.context.recoveryRunId)).status)
        assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
        assertEquals(GoalStatus.BLOCKED.name, fixture.sessionRows.getValue(PARENT).goalStatus)
        coVerify(exactly = 1) { fixture.sessions.updateGoalStatus(PARENT, GoalStatus.BLOCKED) }
        assertFalse(PARENT in vm.completedSessions.value)
        assertEquals(1, backendCalls.size)
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun rejectedPlanKeepsPersistentHoldAcrossRestartAndCardConfirmationCannotRestoreDispatch() = runTest(dispatcher, timeout = 15.seconds) {
        activateGoal()
        vm.executeAgentRequestStream("Plan this task", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val rejected = backendRuns.receive()
        vm.enqueueAgentRequest("Request queued before rejection", projectRoot = WORKSPACE, targetSessionId = PARENT)
        runCurrent()
        val queuedId = vm.queuedRequests.value.single().recoveryRequestId!!
        rejected.send(AgentEvent.PlanRejected)
        rejected.events.close()
        rejected.owner.join()
        runCurrent()

        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals(listOf(queuedId), vm.queuedRequests.value.map { it.recoveryRequestId })
        assertEquals(1, backendCalls.size)
        fixture.closeUi()
        fixture.closeProcessOwner().join()
        openViewModel()

        val bubble = snapshot(queuedId)
        assertEquals("PLAN_REJECTED", repository.observePending(PARENT).first().single { it.request.id == queuedId }.holdReason)
        assertFalse(bubble.items.single().environmentMatches)
        vm.continueRecovery(bubble)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals(1, backendCalls.size)
        assertEquals(1, ledger.runs.size)
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun recoveryBubbleRegression_stopAllAfterPlanRejectionCannotClaimAnOlderPendingRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val historical = seedPending("before-rejected-plan")
        val stale = snapshot(historical.id)
        val target = stale.continueTargets.single()
        vm.executeAgentRequestStream("Plan a new task", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val rejected = backendRuns.receive()
        rejected.send(AgentEvent.PlanRejected)
        rejected.events.close()
        rejected.owner.join()
        runCurrent()
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals("ABANDONED", ledger.runs.getValue(requireNotNull(rejected.context.recoveryRunId)).status)
        val seq = fixture.notifications.enqueue(PARENT, PendingNotification(AgentNotificationKind.BACKGROUND_TASK,
            "after-rejection", "Pending task", NotificationOutcome.COMPLETED, eventId = "after-rejection"))
        assertEquals(seq, fixture.notifications.peek(PARENT).single().seq)

        vm.stopAllAgents()
        runCurrent()
        assertEquals(0, fixture.notifications.pendingCount(PARENT))
        assertEquals("PLAN_REJECTED", repository.observePending(PARENT).first().single().holdReason)
        ledger.refreshPendingScopeRows()
        val held = vm.recoveryBubble.first { bubble ->
            bubble.scope == stale.scope && bubble.items.singleOrNull()?.let { it.target == target && !it.environmentMatches } == true
        }
        assertFalse(held.busy)
        assertTrue(held.continueTargets.isEmpty())

        vm.continueRecovery(held)
        vm.continueRecovery(stale)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals("PLAN_REJECTED", ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(historical.id).status)
        assertNull(ledger.requests.getValue(historical.id).activeRunId)
        assertNull(ledger.messages[historical.inputMessageId])
        assertEquals(1, ledger.runs.size)
        assertEquals(1, backendCalls.size)
        assertTrue(fixture.jobs.isEmpty())
    }

    @Test
    fun recoveryBubbleRegression_stopAllPreservesBoundNotificationsAndOtherRefsAtTheSamePath() = runTest(dispatcher, timeout = 30.seconds) {
        fixture.closeUi()
        fixture.closeProcessOwner().join()
        val database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        try {
            openViewModel(database)
            val otherRef = WorkspaceRef.nativeLocal("other-profile", WORKSPACE)
            fixture.sessionRows[OTHER] = associatedSession(fixture.sessionRows.getValue(OTHER), otherRef)
            database.chatSessionDao().upsertAll(fixture.sessionRows.values.toList())
            coEvery { fixture.sessions.getSessionById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
            val dao = database.agentRecoveryDao()
            val notifications = fixture.dependencies.agentNotificationCenter
            suspend fun enqueue(sessionId: String, eventId: String): Long = notifications.enqueue(sessionId,
                PendingNotification(AgentNotificationKind.BACKGROUND_TASK, eventId, "Task $eventId",
                    NotificationOutcome.COMPLETED, eventId = eventId))
            val boundSeq = enqueue(PARENT, "already-bound")
            val payload = checkNotNull(AgentNotificationFormatter.buildBoundedPayload(notifications.peek(PARENT), WORKSPACE))
            assertEquals(listOf(boundSeq), payload.notificationSeqs)
            val bound = repository.enqueue(PARENT, payload, Json.encodeToString(fixture.projectIdentity))
            assertTrue(repository.awaitConfirmation(bound.id))
            vm.executeAgentRequestStream("Stop with pending notifications", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val running = backendRuns.receive()
            val unboundSeq = enqueue(PARENT, "unbound-current")
            val foreignSeq = enqueue(OTHER, "unbound-foreign")
            val foreign = database.agentNotificationDao().pending(OTHER, false)
            assertEquals(foreignSeq, foreign.single().seq)
            assertEquals(listOf(boundSeq, unboundSeq), notifications.peek(PARENT).map { it.seq })
            assertEquals(WORKSPACE, database.chatSessionDao().getById(OTHER)?.workspacePath)
            assertNotEquals(associatedWorkspaceRef, otherRef)

            vm.stopAllAgents()
            assertTrue(PARENT in fixture.manager.stoppingSessions.value)
            fixture.manager.stoppingSessions.first { PARENT !in it }
            assertTrue(running.owner.isCancelled)
            assertEquals("USER_STOPPED", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
            assertEquals(listOf(boundSeq), notifications.peek(PARENT).map { it.seq })
            assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, repository.request(bound.id)?.status)
            assertNull(dao.messageRow(bound.inputMessageId))
            assertNull(dao.sessionGate(OTHER)?.autoDispatchBlockedReason)
            assertEquals(foreign, database.agentNotificationDao().pending(OTHER, false))
            assertEquals(1, backendCalls.size)

            val bubble = vm.recoveryBubble.first { it.continueTargets.singleOrNull()?.requestId == bound.id && !it.busy }
            vm.continueRecovery(bubble)
            val confirmed = backendRuns.receive()
            assertEquals(bound.inputMessageId, confirmed.context.inputMessageId)
            assertEquals(payload.modelRequest, confirmed.request)
            complete(confirmed)
            assertEquals(RecoveryStatus.COMPLETED, repository.request(bound.id)?.status)
            assertEquals(payload.modelRequest, dao.messageRow(bound.inputMessageId)?.content)
            val delivered = database.agentNotificationDao().observeTimeline(PARENT).first().single()
            assertEquals(boundSeq, delivered.seq)
            assertNotNull(delivered.deliveredAt)
            assertEquals(foreign, database.agentNotificationDao().pending(OTHER, false))
            assertEquals(2, backendCalls.size)
        } finally {
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
            database.close()
        }
    }

    @Test
    fun abandoningHeldQueueEntryRemovesItsQueueProjection() = runTest(dispatcher, timeout = 15.seconds) {
        vm.executeAgentRequestStream("Plan", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val turn = backendRuns.receive()
        vm.enqueueAgentRequest("Later", projectRoot = WORKSPACE, targetSessionId = PARENT)
        runCurrent()
        val queued = vm.queuedRequests.value.single()
        turn.send(AgentEvent.PlanRejected)
        turn.events.close()
        turn.owner.join()
        val id = requireNotNull(queued.recoveryRequestId)
        vm.abandonRecovery(snapshot(id))
        runCurrent()
        assertEquals("ABANDONED", ledger.requests.getValue(id).status)
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun queuedRequestHeldByRejectedPlanCannotLeaveStreamingAfterNewExplicitTurnCompletes() = runTest(dispatcher, timeout = 15.seconds) {
        vm.executeAgentRequestStream("Plan this task", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val rejected = backendRuns.receive()
        vm.enqueueAgentRequest("Queued before rejection", projectRoot = WORKSPACE, targetSessionId = PARENT)
        runCurrent()
        val queuedId = vm.queuedRequests.value.single().recoveryRequestId!!
        rejected.send(AgentEvent.PlanRejected)
        rejected.events.close()
        rejected.owner.join()
        runCurrent()
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(queuedId).status)

        vm.enqueueAgentRequest("New explicit scope", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val explicit = backendRuns.receive()
        complete(explicit)
        fixture.jobs[PARENT]?.join()
        runCurrent()

        assertEquals(2, backendCalls.size)
        assertEquals("New explicit scope", explicit.request)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(queuedId).status)
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertTrue(fixture.jobs.isEmpty())
        assertEquals(AgentUIState.Idle, vm.agentStates.value[PARENT])
        assertTrue(snapshot(queuedId).items.single().environmentMatches)
        assertFalse(vm.recovering.value)
        assertNull(ledger.messages[ledger.requests.getValue(queuedId).inputMessageId])
        verify(exactly = 2) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun newExplicitRequestClearsPersistentPlanHoldWithoutResumingHistoricalRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("held")
        assertTrue(repository.holdSession(PARENT, "PLAN_REJECTED"))
        val original = ledger.messages.getValue(interrupted.request.inputMessageId)
        assertFalse(snapshot(interrupted.request.id).items.single().environmentMatches)

        vm.enqueueAgentRequest("New explicit scope", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val run = backendRuns.receive()
        val newRun = ledger.runs.getValue(requireNotNull(run.context.recoveryRunId))

        assertNull(ledger.sessions.getValue(PARENT).autoDispatchBlockedReason)
        assertNotEquals(interrupted.request.id, newRun.requestId)
        assertEquals("New explicit scope", run.request)
        assertEquals(original, ledger.messages[original.id])
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals(1, backendCalls.size)
        complete(run)
        assertEquals("COMPLETED", ledger.requests.getValue(newRun.requestId).status)
        assertEquals("INTERRUPTED", ledger.requests.getValue(interrupted.request.id).status)
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun sessionSwitchAndRemoteEnvironmentCannotResumeAnotherSessionsLocalRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val local = seedInterrupted("local")
        val remoteIdentity = ProjectMemoryIdentity("remote_ssh", "example.invalid", 22, "tester", WORKSPACE)
        bindSessionWorkspace(OTHER, remoteIdentity)
        val remote = seedInterrupted("remote", sessionId = OTHER, identity = remoteIdentity)
        val originalLocal = ledger.messages.getValue(local.request.inputMessageId)
        val localBubble = snapshot(local.request.id)
        assertTrue(localBubble.items.single().environmentMatches)
        selectAssociatedSource(OTHER, remoteIdentity)
        vm.selectSession(OTHER)
        val mismatched = snapshot(remote.request.id, scopeId = OTHER)
        assertFalse(mismatched.items.single().environmentMatches)
        vm.continueRecovery(localBubble)
        vm.continueRecovery(mismatched)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals(2, ledger.runs.size)
        assertTrue(backendCalls.isEmpty())
        assertNull(fixture.projectBindings.get(PARENT))
        assertNull(fixture.projectBindings.get(OTHER))

        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns
            ProjectMemoryCapture(remoteIdentity, "ssh-generation") {}
        environmentChanges.emit(Unit)
        val remoteBubble = vm.recoveryBubble.first { bubble ->
            bubble.scope == mismatched.scope && bubble.items.singleOrNull()?.environmentMatches == true
        }
        assertEquals(mismatched.items.single().target, remoteBubble.items.single().target)
        vm.continueRecovery(remoteBubble)
        val run = backendRuns.receive()
        val owned = ledger.runs.getValue(requireNotNull(run.context.recoveryRunId))

        assertEquals(OTHER, run.context.sessionId)
        assertEquals(remote.request.id, owned.requestId)
        assertEquals(remoteIdentity, run.context.projectMemoryIdentity)
        assertTrue(run.context.history.filterIsInstance<AgentMessage.UserMessage>().all { it.id != local.request.inputMessageId })
        assertEquals(originalLocal, ledger.messages[originalLocal.id])
        assertEquals("INTERRUPTED", ledger.requests.getValue(local.request.id).status)
        assertNull(fixture.projectBindings.get(PARENT))
        assertEquals(remoteIdentity, fixture.projectBindings.get(OTHER)?.identity)
        complete(run)
        assertEquals("COMPLETED", ledger.requests.getValue(remote.request.id).status)
        assertEquals("INTERRUPTED", ledger.requests.getValue(local.request.id).status)
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun oneConfirmationContinuesParentAndChildWithoutStartingTheirLaterRequests() = runTest(dispatcher, timeout = 15.seconds) {
        val digestEntered = CompletableDeferred<Unit>()
        val releaseDigest = CompletableDeferred<Unit>()
        try {
            val childFirst = seedPending("z-child-first", CHILD)
            val parentFirst = seedPending("z-parent-first")
            val childLater = seedPending("a-child-later", CHILD)
            val parentLater = seedPending("a-parent-later")
            val childLaterRow = ledger.requests.getValue(childLater.id)
            val originalRequests = setOf(parentFirst.id, parentLater.id, childFirst.id, childLater.id)
            val confirmedRequests = setOf(parentFirst.id, parentLater.id, childFirst.id)
            fun assertChildLaterUntouched() {
                assertEquals(childLaterRow, ledger.requests.getValue(childLater.id))
                assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(childLater.id).status)
                assertTrue(ledger.runs.values.none { it.requestId == childLater.id })
                assertNull(ledger.messages[childLater.inputMessageId])
            }
            coEvery { fixture.messages.getMessagesBySessionOnce(CHILD) } coAnswers {
                withContext(Dispatchers.Main) {
                    // Initial history must load normally; only the completion digest waits for the test.
                    if (ledger.requests.getValue(childFirst.id).status == "COMPLETED") {
                        digestEntered.complete(Unit)
                        releaseDigest.await()
                    }
                    ledger.messages.values.filter { it.sessionId == CHILD }.sortedBy { it.timestamp }
                }
            }
            val bubble = snapshot(parentFirst.id, parentLater.id, childFirst.id, childLater.id)
            assertTrue(bubble.items.all { it.environmentMatches })

            vm.continueRecovery(bubble)
            val started = List(2) { backendRuns.receive() }.associateBy { it.context.sessionId }
            val parentRun = started.getValue(PARENT)
            val childRun = started.getValue(CHILD)
            val childRunId = requireNotNull(childRun.context.recoveryRunId)
            assertRecoveryRun(parentFirst, parentRun)
            assertRecoveryRun(childFirst, childRun)
            assertTrue(parentRun.owner.isActive)
            assertTrue(childRun.owner.isActive)
            vm.recovering.first { !it }
            assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parentLater.id).status)
            assertChildLaterUntouched()
            assertEquals(setOf(parentFirst.id, childFirst.id), ledger.runs.values.map { it.requestId }.toSet())
            assertEquals(2, backendCalls.size)
            val hidden = snapshot()
            assertTrue(hidden.items.isEmpty())
            assertTrue(hidden.batch.isEmpty())
            assertTrue(hidden.continueTargets.isEmpty())
            assertEquals(setOf(PARENT, CHILD), hidden.runningSessions)
            assertFalse(hidden.busy)

            complete(parentRun)
            val next = snapshot(parentLater.id)
            assertEquals(1, next.items.size)
            assertEquals(listOf(parentLater.id), next.batch.map { it.target.requestId })
            assertEquals(next.batch.map { it.target }, next.continueTargets)
            assertEquals(setOf(CHILD), next.runningSessions)
            assertChildLaterUntouched()
            assertEquals(2, backendCalls.size)
            vm.continueRecovery(next)
            val secondParentRun = backendRuns.receive()
            assertRecoveryRun(parentLater, secondParentRun)
            complete(secondParentRun)
            assertEquals("COMPLETED", ledger.requests.getValue(parentFirst.id).status)
            assertEquals("COMPLETED", ledger.requests.getValue(parentLater.id).status)
            assertEquals("RUNNING", ledger.requests.getValue(childFirst.id).status)
            assertChildLaterUntouched()
            assertEquals(3, backendCalls.size)

            complete(childRun)
            digestEntered.await()
            val remaining = snapshot(childLater.id)
            assertEquals(listOf(childLater.id), remaining.batch.map { it.target.requestId })
            assertEquals(remaining.batch.map { it.target }, remaining.continueTargets)
            assertTrue(remaining.runningSessions.isEmpty())
            assertFalse(remaining.busy)
            assertEquals("COMPLETED", ledger.requests.getValue(childFirst.id).status)
            assertChildLaterUntouched()
            assertEquals(originalRequests, ledger.requests.keys.toSet())
            assertEquals(confirmedRequests, ledger.runs.values.map { it.requestId }.toSet())
            assertEquals(3, ledger.runs.size)
            assertEquals(3, backendCalls.size)

            releaseDigest.complete(Unit)
            val notice = backendRuns.receive()
            val noticeRun = ledger.runs.getValue(requireNotNull(notice.context.recoveryRunId))
            val noticeRequest = requireNotNull(repository.request(noticeRun.requestId))
            val payload = requireNotNull(repository.payload(noticeRequest.id))
            assertEquals(PARENT, notice.context.sessionId)
            assertEquals(PARENT, noticeRun.sessionId)
            assertEquals(PARENT, noticeRequest.sessionId)
            assertFalse(noticeRequest.id in originalRequests)
            assertEquals(com.aicode.feature.agent.domain.recovery.RecoveryOrigin.NOTIFICATION, payload.origin)
            assertEquals(1, payload.notificationSeqs.size)
            val seq = payload.notificationSeqs.single()
            val notification = fixture.notifications.peek(PARENT).single()
            assertEquals(seq, notification.seq)
            assertEquals(com.aicode.feature.agent.domain.notification.AgentNotificationKind.SUBAGENT, notification.kind)
            assertEquals(com.aicode.feature.agent.domain.notification.NotificationOutcome.COMPLETED, notification.outcome)
            assertEquals(CHILD, notification.sourceId)
            assertEquals("terminal-$childRunId", notification.eventId)
            assertEquals(payload.modelRequest, notice.request)
            assertEquals(noticeRequest.inputMessageId, notice.context.inputMessageId)
            assertEquals(payload.modelRequest, ledger.messages.getValue(noticeRequest.inputMessageId).content)
            assertEquals(noticeRequest.id, repository.notificationRequest(PARENT, seq)?.id)
            assertTrue(seq in ledger.deliveredNotificationSeqs)
            assertEquals(RecoveryStatus.RUNNING, noticeRequest.status)
            assertEquals(originalRequests + noticeRequest.id, ledger.requests.keys.toSet())
            assertEquals(confirmedRequests + noticeRequest.id, ledger.runs.values.map { it.requestId }.toSet())
            assertEquals(4, ledger.runs.size)
            assertEquals(4, backendCalls.size)
            assertChildLaterUntouched()

            complete(notice)
            val afterNotice = snapshot(childLater.id)
            assertEquals(remaining.items, afterNotice.items)
            assertEquals(remaining.continueTargets, afterNotice.continueTargets)
            assertEquals("COMPLETED", ledger.requests.getValue(noticeRequest.id).status)
            assertEquals(noticeRequest.id, repository.notificationRequest(PARENT, seq)?.id)
            assertTrue(seq in ledger.deliveredNotificationSeqs)
            assertEquals(originalRequests + noticeRequest.id, ledger.requests.keys.toSet())
            assertEquals(confirmedRequests + noticeRequest.id, ledger.runs.values.map { it.requestId }.toSet())
            assertEquals(4, ledger.runs.size)
            assertTrue(ledger.runs.values.all { it.status == "COMPLETED" })
            assertEquals(4, backendCalls.size)
            assertTrue(backendRuns.tryReceive().isFailure)
            assertTrue(fixture.jobs.isEmpty())
            assertChildLaterUntouched()
            verify(exactly = 4) { fixture.workflow.executeEvents(any(), any(), any()) }
        } finally {
            releaseDigest.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun manualCompactionTemporarilyHidesOnlyItsSessionsPendingItems() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = seedPending("compacting-parent")
        val stale = snapshot(parent.id)
        val child = seedPending("compacting-child", CHILD)
        val initial = snapshot(parent.id, child.id)
        val compacting = CompletableDeferred<Unit>()
        val releaseCompaction = CompletableDeferred<Unit>()
        coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            compacting.complete(Unit)
            releaseCompaction.await()
            true
        }
        val stored = ledger.requests.toMap()

        vm.compactCurrentSession()
        compacting.await()
        val owner = fixture.jobs.getValue(PARENT)
        val visible = snapshot(child.id)
        assertEquals(listOf(child.id), visible.batch.map { it.target.requestId })
        assertEquals(visible.batch.map { it.target }, visible.continueTargets)
        assertEquals(setOf(PARENT), visible.runningSessions)
        assertFalse(visible.busy)
        assertFalse(vm.agentStates.value[PARENT] == AgentUIState.Loading)
        assertFalse(vm.agentStates.value[PARENT] == AgentUIState.Streaming)
        assertEquals(stored, ledger.requests)
        assertTrue(backendCalls.isEmpty())
        val writes = ledger.writes.toList()
        vm.abandonRecovery(stale)
        runCurrent()
        assertEquals(writes, ledger.writes)
        assertEquals(stored, ledger.requests)
        assertTrue(owner.isActive)

        releaseCompaction.complete(Unit)
        owner.join()
        runCurrent()
        val restored = snapshot(parent.id, child.id)
        assertEquals(initial.items, restored.items)
        assertEquals(initial.continueTargets, restored.continueTargets)
        assertTrue(restored.runningSessions.isEmpty())
        assertFalse(restored.busy)
        assertEquals(stored, ledger.requests)
        assertTrue(fixture.jobs.isEmpty())
    }

    @Test
    fun runningCommandHidesItsPendingItemsAndAbandonTargetsOnlyTheVisibleChild() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = seedPending("command-parent")
        val stale = snapshot(parent.id)
        val child = seedPending("command-child", CHILD)
        snapshot(parent.id, child.id)
        val loadingUsage = CompletableDeferred<Unit>()
        val releaseUsage = CompletableDeferred<Unit>()
        every { fixture.dependencies.llmCallRecordDao.getSummary(any()) } returns flow {
            loadingUsage.complete(Unit)
            releaseUsage.await()
            emit(CallSummary(0, 0, 0, 0, 0, 0, null, null))
        }
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }

        val command = vm.executeAgentRequestStream("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
        loadingUsage.await()
        val visible = snapshot(child.id)
        assertEquals(listOf(child.id), visible.batch.map { it.target.requestId })
        assertEquals(visible.batch.map { it.target }, visible.continueTargets)
        assertEquals(setOf(PARENT), visible.runningSessions)
        assertFalse(visible.busy)
        assertFalse(vm.agentStates.value[PARENT] == AgentUIState.Loading)
        assertFalse(vm.agentStates.value[PARENT] == AgentUIState.Streaming)
        val writes = ledger.writes.toList()
        vm.abandonRecovery(stale)
        runCurrent()
        assertEquals(writes, ledger.writes)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parent.id).status)
        vm.abandonRecovery(visible)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals("ABANDONED", ledger.requests.getValue(child.id).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parent.id).status)
        assertTrue(command.isActive)
        assertTrue(backendCalls.isEmpty())

        releaseUsage.complete(Unit)
        command.join()
        runCurrent()
        val restored = snapshot(parent.id)
        assertEquals(listOf(parent.id), restored.batch.map { it.target.requestId })
        assertEquals(restored.batch.map { it.target }, restored.continueTargets)
        assertTrue(restored.runningSessions.isEmpty())
        assertFalse(restored.busy)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parent.id).status)
    }

    @Test
    fun recoveryBubbleRegression_queuedUsageCompletesItsRequestBeforeLaterSend() = runTest(dispatcher, timeout = 15.seconds) {
        val usageEntered = CompletableDeferred<Unit>()
        val releaseUsage = CompletableDeferred<Unit>()
        every { fixture.dependencies.llmCallRecordDao.getSummary(any()) } returns flow {
            usageEntered.complete(Unit)
            releaseUsage.await()
            emit(CallSummary(0, 0, 0, 0, 0, 0, null, null))
        }
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }
        coEvery { fixture.messages.insert(any()) } answers {
            val message = firstArg<AgentMessageEntity>()
            ledger.messages[message.id] = message
            Unit
        }

        try {
            vm.enqueueAgentRequest("Run before queued usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            val accepted = ledger.requests.getValue(commandId)
            assertEquals("QUEUED", accepted.status)

            complete(first)
            usageEntered.await()
            assertTrue(PARENT in fixture.manager.runningCommandSessions.value)
            releaseUsage.complete(Unit)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()

            assertEquals("A completed queued command must settle its own recovery request",
                "COMPLETED", ledger.requests.getValue(commandId).status)
            assertEquals(listOf(accepted.inputMessageId), ledger.messages.values.filter {
                it.sessionId == PARENT && it.role == MessageRole.USER.name && it.content == "/usage"
            }.map { it.id })
            val commandRun = ledger.runs.values.single { it.requestId == commandId }
            assertEquals("COMPLETED", commandRun.status)
            assertEquals(commandRun.id, ledger.requests.getValue(commandId).activeRunId)
            verify(exactly = 1) { handler.execute(any(), "") }
            assertEquals(1, backendCalls.size)

            vm.enqueueAgentRequest("Ordinary request after usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val later = backendRuns.receive()
            assertEquals("Ordinary request after usage", later.request)
            val laterRun = ledger.runs.getValue(requireNotNull(later.context.recoveryRunId))
            assertNotEquals(commandId, laterRun.requestId)
            assertEquals("RUNNING", ledger.requests.getValue(laterRun.requestId).status)
            assertFalse(ledger.requests.values.any { it.status == "AWAITING_CONFIRMATION" })
            complete(later)
            assertEquals(3, ledger.requests.size)
            assertTrue(ledger.requests.values.all { it.status == "COMPLETED" })
            assertEquals(2, backendCalls.size)
            assertTrue(snapshot().items.isEmpty())
            verify(exactly = 2) { fixture.workflow.executeEvents(any(), any(), any()) }
        } finally {
            releaseUsage.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_completedClaimCannotReappearFromOldSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val observed = mutableListOf<RecoveryBubbleUi>()
        val collector = backgroundScope.launch { vm.recoveryBubble.collect { observed += it } }
        try {
            val request = seedPending("stale-completed")
            val later = seedPending("independent-pending")
            val initial = snapshot(request.id, later.id)
            val consumedTarget = initial.items.first().target
            val laterRow = ledger.requests.getValue(later.id)

            vm.continueRecovery(initial)
            val run = backendRuns.receive()
            val runId = requireNotNull(run.context.recoveryRunId)
            assertNotEquals(consumedTarget.activeRunId, runId)
            vm.recoveryBubble.first {
                it.scope == initial.scope && it.items.isEmpty() && PARENT in it.runningSessions && !it.busy
            }
            runCurrent()
            val beforeCompletion = observed.size

            // Keep the original scopeRows emission in flight: do not call snapshot(), which refreshes it.
            complete(run)
            assertEquals("COMPLETED", ledger.requests.getValue(request.id).status)
            assertEquals("COMPLETED", ledger.runs.getValue(runId).status)
            val settled = vm.recoveryBubble.first {
                it.scope == initial.scope && !it.busy && PARENT !in it.runningSessions &&
                    it.items.any { item -> item.target.requestId == later.id }
            }
            runCurrent()
            assertEquals("The consumed target must stay absent while an unrelated pending request remains visible",
                listOf(later.id), settled.items.map { it.target.requestId })
            assertFalse("No completed target may reappear before the delayed database emission arrives",
                observed.drop(beforeCompletion).any { bubble -> bubble.items.any { it.target == consumedTarget } })
            assertEquals(laterRow, ledger.requests.getValue(later.id))
            assertEquals(1, backendCalls.size)
            assertTrue(fixture.jobs.isEmpty())

            ledger.refreshPendingScopeRows()
            val refreshed = vm.recoveryBubble.first {
                it.scope == initial.scope && it.items.map { item -> item.target.requestId } == listOf(later.id)
            }
            assertEquals(settled.items, refreshed.items)
            assertEquals(listOf(later.id), refreshed.continueTargets.map { it.requestId })
        } finally {
            withContext(NonCancellable) {
                collector.cancelAndJoin()
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_newFailureRemainsVisibleAfterClaimedTargetChanges() = runTest(dispatcher, timeout = 15.seconds) {
        val collector = backgroundScope.launch { vm.recoveryBubble.collect {} }
        try {
            val request = seedPending("retry-fails-again")
            val later = seedPending("pending-after-retry")
            val initial = snapshot(request.id, later.id)
            val oldTarget = initial.items.first().target
            val laterRow = ledger.requests.getValue(later.id)

            vm.continueRecovery(initial)
            val run = backendRuns.receive()
            val runId = requireNotNull(run.context.recoveryRunId)
            assertNotEquals(oldTarget.activeRunId, runId)
            vm.recoveryBubble.first {
                it.scope == initial.scope && it.items.isEmpty() && PARENT in it.runningSessions && !it.busy
            }
            run.send(AgentEvent.Failed("Synthetic local persistence failure"))
            run.events.close()
            run.owner.join()
            runCurrent()
            assertEquals("FAILED", ledger.requests.getValue(request.id).status)
            assertEquals("FAILED", ledger.runs.getValue(runId).status)

            ledger.refreshPendingScopeRows()
            val failed = vm.recoveryBubble.first {
                it.scope == initial.scope && !it.busy &&
                    it.items.firstOrNull()?.target?.activeRunId == runId
            }
            assertEquals(listOf(request.id, later.id), failed.items.map { it.target.requestId })
            assertNotEquals(oldTarget, failed.items.first().target)
            assertEquals(runId, failed.continueTargets.single().activeRunId)
            assertEquals(laterRow, ledger.requests.getValue(later.id))
            assertTrue(failed.runningSessions.isEmpty())
            assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
            assertTrue(fixture.jobs.isEmpty())
            assertEquals(1, backendCalls.size)
            verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
        } finally {
            withContext(NonCancellable) {
                collector.cancelAndJoin()
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_queuedUsageFailureStaysRecoverable() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { fixture.dependencies.llmCallRecordDao.getSummary(any()) } returns flow {
            entered.complete(Unit)
            release.await()
            throw IllegalStateException("Synthetic usage query failure")
        }
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }
        try {
            vm.enqueueAgentRequest("Before failing command", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)
            assertEquals("RUNNING", ledger.requests.getValue(commandId).status)
            release.complete(Unit)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()

            assertEquals("FAILED", ledger.requests.getValue(commandId).status)
            assertEquals("FAILED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:FAILED" })
            val bubble = snapshot(commandId)
            assertEquals(runId, bubble.continueTargets.single().activeRunId)
            assertTrue(vm.agentStates.value[PARENT] is AgentUIState.Error)
            assertEquals(1, backendCalls.size)
            verify(exactly = 1) { handler.execute(any(), "") }
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_stoppedQueuedUsageStaysInterrupted() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val queryCancelled = CompletableDeferred<Unit>()
        every { fixture.dependencies.llmCallRecordDao.getSummary(any()) } returns flow {
            entered.complete(Unit)
            try {
                release.await()
                emit(CallSummary(0, 0, 0, 0, 0, 0, null, null))
            } finally {
                queryCancelled.complete(Unit)
            }
        }
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }
        try {
            vm.enqueueAgentRequest("Before stopped command", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)

            vm.stopAgentSession(PARENT)
            queryCancelled.await()
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()
            assertEquals("INTERRUPTED", ledger.requests.getValue(commandId).status)
            assertEquals("INTERRUPTED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:INTERRUPTED" })
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertEquals(1, backendCalls.size)
            assertTrue(fixture.jobs.isEmpty())
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_queuedInitReusesRunAndPreservesDelegateFailure() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers {
            firstArg<SlashCommandContext>().initProject("Synthetic delegated initialization")
        }
        try {
            vm.enqueueAgentRequest("Before delegated command", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/init", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            val accepted = ledger.requests.getValue(commandId)
            complete(first)
            val delegated = backendRuns.receive()
            val runId = requireNotNull(delegated.context.recoveryRunId)
            assertEquals("Synthetic delegated initialization", delegated.request)
            assertEquals(commandId, ledger.runs.getValue(runId).requestId)
            assertEquals(accepted.inputMessageId, delegated.context.inputMessageId)
            assertEquals("/init", ledger.messages.getValue(accepted.inputMessageId).content)
            assertEquals(2, ledger.requests.size)
            assertEquals(1, ledger.runs.values.count { it.requestId == commandId })

            delegated.send(AgentEvent.Failed("Synthetic delegated failure"))
            delegated.events.close()
            delegated.owner.join()
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()
            assertEquals("FAILED", ledger.requests.getValue(commandId).status)
            assertEquals("FAILED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:FAILED" })
            assertFalse(ledger.writes.contains("request:$commandId:INTERRUPTED"))
            assertFalse(ledger.writes.contains("request:$commandId:COMPLETED"))
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertEquals(2, backendCalls.size)
            verify(exactly = 1) { handler.execute(any(), "") }
        } finally {
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_stoppedQueuedInitCancelsItsDelegatedRun() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers {
            firstArg<SlashCommandContext>().initProject("Synthetic cancellable initialization")
        }
        try {
            vm.enqueueAgentRequest("Before cancelled delegation", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/init", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            val delegated = backendRuns.receive()
            val runId = requireNotNull(delegated.context.recoveryRunId)
            assertEquals(commandId, ledger.runs.getValue(runId).requestId)

            vm.stopAgentSession(PARENT)
            delegated.owner.join()
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()
            assertTrue(delegated.owner.isCancelled)
            assertEquals("INTERRUPTED", ledger.requests.getValue(commandId).status)
            assertEquals("INTERRUPTED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:INTERRUPTED" })
            assertEquals(1, ledger.runs.values.count { it.requestId == commandId })
            assertEquals(2, ledger.requests.size)
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertTrue(fixture.jobs.isEmpty())
            assertEquals(2, backendCalls.size)
        } finally {
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_abandonedTargetCannotReappearFromOldSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val collector = backgroundScope.launch { vm.recoveryBubble.collect {} }
        try {
            val request = seedPending("abandon-stale-target")
            val later = seedPending("keep-after-abandon")
            val initial = snapshot(request.id, later.id)
            val laterRow = ledger.requests.getValue(later.id)
            vm.abandonRecovery(initial)
            val current = vm.recoveryBubble.first {
                it.scope == initial.scope && !it.busy &&
                    ledger.requests.getValue(request.id).status == "ABANDONED"
            }
            assertEquals(listOf(later.id), current.items.map { it.target.requestId })
            assertEquals(laterRow, ledger.requests.getValue(later.id))
            assertTrue(ledger.runs.isEmpty())
            assertTrue(backendCalls.isEmpty())
            ledger.refreshPendingScopeRows()
            assertEquals(current.items, snapshot(later.id).items)
        } finally {
            withContext(NonCancellable) {
                collector.cancelAndJoin()
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_queuedUsageSourceChangeCannotCompleteItsRun() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { fixture.dependencies.llmCallRecordDao.getSummary(any()) } returns flow {
            entered.complete(Unit)
            release.await()
            emit(CallSummary(0, 0, 0, 0, 0, 0, null, null))
        }
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }
        try {
            vm.enqueueAgentRequest("Before source change", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)

            fixture.executionModeHolder.setMode(com.aicode.feature.settings.data.repository.ExecutionMode.REMOTE_SSH)
            fixture.executionModeHolder.setMode(com.aicode.feature.settings.data.repository.ExecutionMode.LOCAL_PROOT)
            release.complete(Unit)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()
            assertEquals("INTERRUPTED", ledger.requests.getValue(commandId).status)
            assertEquals("INTERRUPTED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:INTERRUPTED" })
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertEquals(1, backendCalls.size)
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_changedQueuedEnvironmentRequiresConfirmationWithoutExecution() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/usage")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().showUsage() }
        try {
            vm.enqueueAgentRequest("Before changed environment", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/usage", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            val accepted = ledger.requests.getValue(commandId)
            coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns
                ProjectMemoryCapture(fixture.projectIdentity.copy(profileId = "changed-command-profile")) {}
            complete(first)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()

            assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(commandId).status)
            assertNull(ledger.requests.getValue(commandId).activeRunId)
            assertTrue(ledger.runs.values.none { it.requestId == commandId })
            assertNull(ledger.messages[accepted.inputMessageId])
            val pending = snapshot(commandId)
            assertFalse(pending.items.single().environmentMatches)
            assertTrue(pending.continueTargets.isEmpty())
            assertEquals(1, backendCalls.size)
            verify(exactly = 0) { handler.execute(any(), any()) }
        } finally {
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_queuedCompactionFailureCannotBeRecordedAsCompleted() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().compactCurrentSession() }
        coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            val emit = arg<suspend (AgentEvent) -> Unit>(3)
            emit(AgentEvent.CompactionStarted(18_000, "queued-compaction"))
            entered.complete(Unit)
            release.await()
            emit(AgentEvent.CompactionFailed("compaction_no_final", "queued-compaction"))
            false
        }
        try {
            vm.enqueueAgentRequest("Before failed compaction", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/compress", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)
            assertEquals("RUNNING", ledger.requests.getValue(commandId).status)
            release.complete(Unit)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()

            assertEquals("FAILED", ledger.requests.getValue(commandId).status)
            assertEquals("FAILED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:FAILED" })
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertTrue(fixture.jobs.isEmpty())
            assertEquals(1, backendCalls.size)
            coVerify(exactly = 1) { fixture.workflow.compactSession(any(), any(), any(), any()) }
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_queuedCompactionSuccessSettlesOwnedRun() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().compactCurrentSession() }
        coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            true
        }
        try {
            vm.enqueueAgentRequest("Before successful compaction", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/compress", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            val accepted = ledger.requests.getValue(commandId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)
            assertEquals("RUNNING", ledger.requests.getValue(commandId).status)
            release.complete(Unit)
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()

            assertEquals("COMPLETED", ledger.requests.getValue(commandId).status)
            assertEquals("COMPLETED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:COMPLETED" })
            assertEquals("/compress", ledger.messages.getValue(accepted.inputMessageId).content)
            assertTrue(snapshot().items.isEmpty())
            assertTrue(fixture.jobs.isEmpty())
            assertEquals(1, backendCalls.size)
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun recoveryBubbleRegression_stoppedQueuedCompactionStaysInterrupted() = runTest(dispatcher, timeout = 15.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().compactCurrentSession() }
        coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            try {
                release.await()
                true
            } finally {
                cancelled.complete(Unit)
            }
        }
        try {
            vm.enqueueAgentRequest("Before stopped compaction", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val first = backendRuns.receive()
            vm.enqueueAgentRequest("/compress", projectRoot = WORKSPACE, targetSessionId = PARENT)
            runCurrent()
            val commandId = requireNotNull(vm.queuedRequests.value.single().recoveryRequestId)
            complete(first)
            entered.await()
            val runId = requireNotNull(ledger.requests.getValue(commandId).activeRunId)

            vm.stopAgentSession(PARENT)
            cancelled.await()
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            runCurrent()
            assertEquals("INTERRUPTED", ledger.requests.getValue(commandId).status)
            assertEquals("INTERRUPTED", ledger.runs.getValue(runId).status)
            assertEquals(1, ledger.writes.count { it == "request:$commandId:INTERRUPTED" })
            assertEquals(runId, snapshot(commandId).continueTargets.single().activeRunId)
            assertTrue(fixture.jobs.isEmpty())
            assertEquals(1, backendCalls.size)
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
        }
    }

    @Test
    fun parentBubbleCanContinueOnlyItsChildWithoutStartingParent() = runTest(dispatcher, timeout = 15.seconds) {
        val child = seedPending("child-only", CHILD)
        val bubble = snapshot(child.id)
        assertEquals(PARENT, bubble.scope?.sessionId)
        assertEquals(CHILD, bubble.items.single().target.sessionId)
        assertTrue(bubble.items.single().environmentMatches)

        vm.continueRecovery(bubble)
        val run = backendRuns.receive()
        assertRecoveryRun(child, run)
        vm.recovering.first { !it }
        assertEquals(setOf(CHILD), fixture.jobs.keys)
        assertEquals(setOf(child.id), ledger.requests.keys)
        assertEquals(1, ledger.runs.size)
        assertEquals(1, backendCalls.size)
        run.owner.cancelAndJoin()
    }

    @Test
    fun abandonAffectsOnlyDisplayedParentAndChildHeadsAndPreservesRunningAndOutOfScopeRequests() = runTest(dispatcher, timeout = 15.seconds) {
        val root = fixture.sessionRows.getValue(PARENT)
        val grandchild = root.copy(id = "grandchild", parentId = CHILD)
        val foreignChild = root.copy(id = "foreign-child", parentId = PARENT, workspacePath = "/elsewhere")
        putSession(grandchild)
        putSession(foreignChild)
        vm.executeAgentRequestStream("Already running", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val running = backendRuns.receive()
        val runId = requireNotNull(running.context.recoveryRunId)
        val runningRequest = ledger.runs.getValue(runId).requestId
        val parent = seedPending("keep-pending-parent")
        val parentLater = seedPending("keep-later-parent")
        val child = seedPending("abandon-child", CHILD, fixture.projectIdentity.copy(profileId = "different-profile"))
        val childLater = seedPending("keep-later-child", CHILD)
        val other = seedPending("keep-other", OTHER)
        val nested = seedPending("keep-grandchild", grandchild.id)
        val foreign = seedPending("keep-foreign", foreignChild.id)
        val bubble = snapshot(child.id, childLater.id)
        assertEquals(2, bubble.items.size)
        assertEquals(listOf(child.id), bubble.batch.map { it.target.requestId })
        assertTrue(bubble.continueTargets.isEmpty())
        assertEquals(setOf(PARENT), bubble.runningSessions)
        assertFalse(bubble.busy)
        assertFalse(bubble.items.single { it.target.requestId == child.id }.environmentMatches)
        val unaffected = listOf(runningRequest, parent.id, parentLater.id, childLater.id, other.id, nested.id, foreign.id)
            .associateWith { ledger.requests.getValue(it) }
        val messages = ledger.messages.toMap()

        vm.abandonRecovery(bubble)
        runCurrent()
        vm.recovering.first { !it }

        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parent.id).status)
        assertEquals("ABANDONED", ledger.requests.getValue(child.id).status)
        assertEquals(unaffected, unaffected.keys.associateWith { ledger.requests.getValue(it) })
        assertEquals("RUNNING", ledger.runs.getValue(runId).status)
        assertTrue(repository.isCurrent(runId))
        assertSame(running.owner, fixture.jobs[PARENT])
        assertEquals(messages, ledger.messages)
        verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
        complete(running)
        val restored = snapshot(parent.id, parentLater.id, childLater.id)
        assertEquals(3, restored.items.size)
        assertEquals(listOf(parent.id, childLater.id), restored.batch.map { it.target.requestId })
        assertEquals(restored.batch.map { it.target }, restored.continueTargets)
        assertFalse(restored.busy)
    }

    @Test
    fun recoveryBubbleRegression_queueSaveHidesOnlyItsSessionUntilTheQueuedTurnFinishes() = runTest(dispatcher, timeout = 15.seconds) {
        val historical = seedPending("historical-parent")
        val stale = snapshot(historical.id)
        val child = seedPending("idle-child-during-save", CHILD)
        val initial = snapshot(historical.id, child.id)
        val childItem = initial.items.single { it.target.sessionId == CHILD }
        assertEquals(historical.id, stale.continueTargets.single().requestId)
        assertEquals(listOf(historical.id, child.id), initial.continueTargets.map { it.requestId })
        val pendingRow = ledger.requests.getValue(historical.id)
        val observed = mutableListOf<RecoveryBubbleUi>()
        val collector = backgroundScope.launch { vm.recoveryBubble.collect { observed += it } }
        val saving = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        try {
            vm.enqueueAgentRequest("Running X", projectRoot = WORKSPACE, targetSessionId = PARENT)
            val running = backendRuns.receive()
            assertEquals("Running X", running.request)
            assertEquals(listOf(childItem), snapshot(child.id).items)
            val nextOrder = ledger.dao.nextQueueOrder(PARENT, historical.generation)
            coEvery { ledger.dao.nextQueueOrder(PARENT, historical.generation) } coAnswers {
                saving.complete(Unit)
                releaseSave.await()
                nextOrder
            }
            vm.enqueueAgentRequest("Queued C", projectRoot = WORKSPACE, targetSessionId = PARENT)
            saving.await()
            runCurrent()
            val beforeFinish = observed.size
            complete(running)

            assertEquals("COMPLETED", ledger.runs.getValue(requireNotNull(running.context.recoveryRunId)).status)
            assertNull(fixture.jobs[PARENT])
            assertEquals(AgentUIState.Idle, vm.agentStates.value[PARENT])
            assertTrue(vm.queuedRequests.value.isEmpty())
            val duringSave = vm.recoveryBubble.value
            assertEquals(listOf(childItem), duringSave.items)
            assertEquals(listOf(childItem.target), duringSave.continueTargets)
            assertFalse(duringSave.busy)
            vm.continueRecovery(stale)
            runCurrent()
            assertEquals(pendingRow, ledger.requests.getValue(historical.id))
            assertEquals(1, ledger.runs.size)
            assertEquals(1, backendCalls.size)

            releaseSave.complete(Unit)
            val queued = backendRuns.receive()
            assertEquals("Queued C", queued.request)
            assertEquals(PARENT, queued.context.sessionId)
            runCurrent()
            assertEquals(listOf(childItem.target), vm.recoveryBubble.value.continueTargets)
            assertFalse(observed.drop(beforeFinish).any { bubble -> bubble.items.any { it.target.sessionId == PARENT } })
            complete(queued)

            val restored = vm.recoveryBubble.value
            assertEquals(initial.items, restored.items)
            assertEquals(initial.continueTargets, restored.continueTargets)
            assertTrue(restored.runningSessions.isEmpty())
            assertFalse(restored.busy)
            assertEquals(pendingRow, ledger.requests.getValue(historical.id))
            assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(child.id).status)
            assertEquals("COMPLETED", ledger.runs.getValue(requireNotNull(queued.context.recoveryRunId)).status)
            assertEquals(listOf("Running X", "Queued C"), backendCalls.map { it.request })
        } finally {
            releaseSave.complete(Unit)
            collector.cancelAndJoin()
        }
    }

    @Test
    fun staleAbandonCannotConsumeAPendingHeadHiddenByANewExplicitRun() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = seedPending("stale-pending-parent")
        val parentLater = seedPending("stale-pending-parent-later")
        val stale = snapshot(parent.id, parentLater.id)
        vm.executeAgentRequestStream("New explicit request", projectRoot = WORKSPACE, targetSessionId = PARENT)
        val running = backendRuns.receive()
        val runId = requireNotNull(running.context.recoveryRunId)
        val hidden = snapshot()
        assertEquals(setOf(PARENT), hidden.runningSessions)
        val writes = ledger.writes.toList()

        vm.abandonRecovery(stale)
        runCurrent()

        assertEquals(writes, ledger.writes)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parent.id).status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(parentLater.id).status)
        assertTrue(repository.isCurrent(runId))
        assertSame(running.owner, fixture.jobs[PARENT])
        assertEquals(1, backendCalls.size)
        complete(running)
        val restored = snapshot(parent.id, parentLater.id)
        assertEquals(stale.items, restored.items)
        assertEquals(stale.continueTargets, restored.continueTargets)
        assertTrue(restored.runningSessions.isEmpty())
        assertEquals(1, backendCalls.size)
    }

    @Test
    fun oldParentGenerationCannotContinueOrAbandonAStillPendingChild() = runTest(dispatcher, timeout = 15.seconds) {
        val parentRows = MutableStateFlow(fixture.sessionRows.getValue(PARENT))
        every { fixture.chatSessions.getByIdFlow(PARENT) } returns parentRows
        val child = seedPending("parent-generation-changed", CHILD)
        val stale = snapshot(child.id)

        assertTrue(repository.invalidateSession(PARENT, "restore"))
        val newParent = parentRows.value.copy(executionGeneration = ledger.sessions.getValue(PARENT).executionGeneration)
        fixture.sessionRows[PARENT] = newParent
        parentRows.value = newParent
        val current = snapshot(child.id)
        assertEquals(RecoveryScope(PARENT, WORKSPACE, 0), stale.scope)
        assertEquals(RecoveryScope(PARENT, WORKSPACE, 1), current.scope)
        assertEquals(stale.items, current.items)
        val writes = ledger.writes.toList()

        vm.continueRecovery(stale)
        runCurrent()
        vm.recovering.first { !it }
        vm.abandonRecovery(stale)
        runCurrent()
        vm.recovering.first { !it }

        assertEquals(writes, ledger.writes)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(child.id).status)
        assertTrue(ledger.runs.isEmpty())
        assertTrue(ledger.messages.isEmpty())
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        vm.continueRecovery(current)
        val run = backendRuns.receive()
        assertRecoveryRun(child, run)
        run.owner.cancelAndJoin()
    }

    @Test
    fun verificationForAnOldRunCannotContinueOrAbandonANewerInterruptionOfTheSameRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val interrupted = seedInterrupted("new-active-run", toolCalls = true)
        val request = interrupted.request
        val stale = snapshot(request.id)
        val staleTarget = stale.items.single().target
        val replacement = checkNotNull(repository.claimPending(requireNotNull(stale.scope), staleTarget, request.environment,
            unknownToolsVerified = true))
        assertTrue(repository.finish(replacement.id, RecoveryStatus.INTERRUPTED))
        ledger.refreshPendingScopeRows()
        val current = vm.recoveryBubble.first { bubble ->
            bubble.scope == stale.scope && bubble.items.singleOrNull()?.target?.activeRunId == replacement.id
        }
        assertEquals(interrupted.run.id, staleTarget.activeRunId)
        assertEquals(staleTarget.copy(activeRunId = replacement.id), current.items.single().target)
        assertEquals(setOf(RecoveryToolCall("unknown-call", "Bash")), staleTarget.unknownTools)
        val writes = ledger.writes.toList()

        vm.continueRecovery(stale, unknownToolsVerified = true)
        runCurrent()
        vm.recovering.first { !it }
        vm.abandonRecovery(stale)
        runCurrent()
        vm.recovering.first { !it }

        assertEquals(writes, ledger.writes)
        assertEquals("INTERRUPTED", ledger.requests.getValue(request.id).status)
        assertEquals(replacement.id, ledger.requests.getValue(request.id).activeRunId)
        assertEquals(setOf(interrupted.run.id, replacement.id), ledger.runs.keys)
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        vm.abandonRecovery(current)
        runCurrent()
        vm.recovering.first { !it }
        assertEquals("ABANDONED", ledger.requests.getValue(request.id).status)
    }

    private fun openViewModel(database: AgentDatabase? = null) {
        repository = if (database == null) RecoveryRepository(ledger.dao) else RecoveryRepository(database)
        workspaceSelection.value = WorkspaceRepository.Selection(Workspace("Recovery", WORKSPACE, ref = associatedWorkspaceRef))
        remoteTransport.value = null
        val workspaces = mockk<WorkspaceRepository>()
        every { workspaces.selection } returns workspaceSelection
        every { workspaces.browserWorkspaceToken } returns MutableStateFlow(null)
        every { workspaces.currentWorkspaceRef() } answers { workspaceSelection.value.workspace?.ref }
        every { workspaces.currentWorkspacePath() } answers { checkNotNull(workspaceSelection.value.workspace).path }
        val connection = mockk<RemoteSshConnection>()
        every { connection.identityState } returns remoteTransport
        every { connection.captureIdentity() } answers {
            remoteTransport.value ?: throw CancellationException("No remote source is selected")
        }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== remoteTransport.value ||
                fixture.executionModeHolder.currentMode() != ExecutionMode.REMOTE_SSH) {
                throw CancellationException("Remote recovery source changed")
            }
        }
        fixture = SubAgentViewModelQueueFixture(context, recovery = repository,
            dependencyOverrides = { original ->
                spyk(original).also { injected ->
                    every { injected.workspaceRepository } returns workspaces
                    every { injected.remoteSshConnection } returns connection
                    if (database != null) {
                        every { injected.agentNotificationCenter } returns AgentNotificationCenter(database.agentNotificationDao())
                        every { injected.chatSessionDao } returns database.chatSessionDao()
                        every { injected.agentMessageDao } returns database.agentMessageDao()
                        every { injected.messagePersistenceUseCase } returns MessagePersistenceUseCase(database.agentMessageDao(), database, repository)
                    }
                }
            }, configureBeforeStart = {
                sessionRows.keys.toList().forEach { id -> sessionRows[id] = associatedSession(sessionRows.getValue(id)) }
                sessionRows[OTHER] = associatedSession(sessionRows.getValue(PARENT).copy(id = OTHER, title = "Other"))
                fun rows(ref: WorkspaceRef, rootsOnly: Boolean = false): List<ChatSessionEntity> = sessionRows.values
                    .filter { it.belongsToChatWorkspace(ref) && (!rootsOnly || it.parentId == null) }
                    .sortedWith(compareByDescending<ChatSessionEntity> { it.isPinned }.thenByDescending { it.updatedAt })
                every { chatSessions.getRootSessionsByWorkspace(any<String>()) } answers {
                    val path = firstArg<String>()
                    flow { emit(sessionRows.values.filter {
                        it.workspacePath == path && it.backendInstanceId == null && it.workspaceId == null && it.parentId == null
                    }) }
                }
                every { chatSessions.getAllSessionsByWorkspace(any<String>()) } answers {
                    val path = firstArg<String>()
                    flow { emit(sessionRows.values.filter {
                        it.workspacePath == path && it.backendInstanceId == null && it.workspaceId == null
                    }) }
                }
                every { chatSessions.getRootSessionsByWorkspaceRef(any(), any()) } answers {
                    val ref = WorkspaceRef(firstArg(), secondArg())
                    flow { emit(rows(ref, rootsOnly = true)) }
                }
                every { sessions.getSessionsOfWorkspace(any<WorkspaceRef>(), any()) } answers {
                    val ref = firstArg<WorkspaceRef>()
                    val rootsOnly = secondArg<Boolean>()
                    flow { emit(rows(ref, rootsOnly)) }
                }
                coEvery { sessions.getSessionById(any(), any<WorkspaceRef>()) } coAnswers {
                    sessionRows[firstArg<String>()]?.takeIf { it.belongsToChatWorkspace(secondArg()) }
                }
                coEvery { sessions.getFirstSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
                    rows(firstArg(), rootsOnly = true).firstOrNull()
                }
                coEvery { sessions.getMostRecentSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
                    rows(firstArg(), rootsOnly = true).maxByOrNull { it.updatedAt }
                }
                coEvery { sessions.getEmptySessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
                    rows(firstArg(), rootsOnly = true).firstOrNull { row ->
                        row.autoDispatchBlockedReason == null && ledger.messages.values.none { it.sessionId == row.id } &&
                            ledger.requests.values.none { it.sessionId == row.id && it.generation == row.executionGeneration &&
                                it.status !in setOf("COMPLETED", "ABANDONED") }
                    }
                }
                coEvery { executionFactory.freeze(any(), any(), any()) } coAnswers {
                    firstArg<ProjectMemoryCapture?>()?.assertCurrent()
                    val owner = secondArg<RuntimeOwner?>()
                    val checkSource = thirdArg<(() -> Unit)?>()
                    val selected = workspaceSelection.value
                    val mode = executionModeHolder.currentMode()
                    val revision = executionModeHolder.modeSelectionRevision
                    checkSource?.invoke()
                    WorkspaceExecutionContext(mode, "recovery-fixture", browseFileAccess, null, null, runtimeOwner = owner,
                        workspaceRef = selected.workspace?.ref, workspacePath = selected.workspace?.path) {
                        checkSource?.invoke()
                        if (workspaceSelection.value !== selected || executionModeHolder.currentMode() != mode ||
                            executionModeHolder.modeSelectionRevision != revision) {
                            throw CancellationException("Recovery execution source changed")
                        }
                    }
                }
            })
        fixture.sessionRows.values.forEach(ledger::putSession)
        every { fixture.projectIdentityResolver.environmentChanges } returns environmentChanges
        coEvery { fixture.sessions.isSessionEmpty(any()) } returns true
        coEvery { fixture.sessions.updateGoalStatus(any(), any()) } answers {
            val sessionId = firstArg<String>()
            val status = secondArg<GoalStatus>()
            fixture.sessionRows[sessionId] = fixture.sessionRows.getValue(sessionId).copy(goalStatus = status.name)
        }
        coEvery { fixture.messages.getMessageById(any()) } answers { ledger.messages[firstArg<String>()] }
        coEvery { fixture.messages.getMessagesBySessionOnce(any()) } coAnswers {
            val sessionId = firstArg<String>()
            withContext(Dispatchers.Main) {
                ledger.messages.values.filter { it.sessionId == sessionId }.sortedBy { it.timestamp }
            }
        }
        val persistence = MessagePersistenceUseCase(fixture.messages, mockk<AgentDatabase>(relaxed = true), repository)
        coEvery { fixture.persistence.buildHistory(any(), any()) } coAnswers {
            persistence.buildHistory(firstArg(), secondArg())
        }
        every { fixture.persistence.nextTimestamp() } answers { persistence.nextTimestamp() }
        every { fixture.persistence.invalidateHistory(any()) } answers { persistence.invalidateHistory(firstArg()) }
        coEvery { fixture.persistence.loadAttachmentImages(any()) } coAnswers { persistence.loadAttachmentImages(firstArg()) }
        coEvery {
            fixture.persistence.persist(
                sessionId = any(), role = any(), content = any(), id = any(), toolCalls = any(),
                toolCallId = any(), toolName = any(), toolArgs = any(), isError = any(), reasoning = any(),
                signature = any(), thinkingBlocksJson = any(), attachments = any(), inputTokens = any(),
                outputTokens = any(), cachedInputTokens = any(), isCompacted = any(), isContextExcluded = any(),
                contextInputTokens = any(), contextInputBudget = any(), contextEstimated = any(), contextBreakdown = any(),
                toolActionTitle = any(), toolStartedAtMs = any(), toolDurationMs = any(), turnDurationMs = any(),
                requireSession = any(), recoveryRunId = any(), recoveryStep = any(), recoveryPlaceholder = any(), recoverySupplemental = any(),
                continuationOfMessageId = any(), notificationSeqs = any(), ttfbMillis = any(), generationWindowMillis = any(),
                finalAnswer = any()
            )
        } coAnswers {
            persistence.persist(
                sessionId = arg(0), role = arg(1), content = arg(2), id = arg(3), toolCalls = arg(4),
                toolCallId = arg(5), toolName = arg(6), toolArgs = arg(7), isError = arg(8), reasoning = arg(9),
                signature = arg(10), thinkingBlocksJson = arg(11), attachments = arg(12), inputTokens = arg(13),
                outputTokens = arg(14), cachedInputTokens = arg(15), isCompacted = arg(16), isContextExcluded = arg(17),
                contextInputTokens = arg(18), contextInputBudget = arg(19), contextEstimated = arg(20), contextBreakdown = arg(21),
                toolActionTitle = arg(22), toolStartedAtMs = arg(23), toolDurationMs = arg(24), turnDurationMs = arg(25),
                requireSession = arg(26), recoveryRunId = arg(27), recoveryStep = arg(28), recoveryPlaceholder = arg(29), recoverySupplemental = arg(30),
                continuationOfMessageId = arg(31), notificationSeqs = arg(32), ttfbMillis = arg(33), generationWindowMillis = arg(34),
                finalAnswer = arg(35)
            )
        }
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val request = firstArg<String>()
            val snapshot = secondArg<AgentContext>()
            val tools = thirdArg<List<AgentTool>>()
            val owner = fixture.jobs.getValue(requireNotNull(snapshot.sessionId))
            flow {
                val run = BackendRun(request, snapshot, tools, owner)
                backendCalls += run
                backendRuns.send(run)
                for (delivery in run.events) {
                    emit(delivery.event)
                    delivery.consumed.complete(Unit)
                }
            }
        }
        vm.setWorkspace(WORKSPACE, workspaceSelection.value.id, associatedWorkspaceRef)
        dispatcher.scheduler.runCurrent()
        vm.selectSession(PARENT)
        dispatcher.scheduler.runCurrent()
    }

    private fun associatedSession(
        session: ChatSessionEntity,
        ref: WorkspaceRef = WorkspaceRef(session.backendInstanceId ?: associatedWorkspaceRef.backendInstanceId, session.workspacePath)
    ): ChatSessionEntity {
        val gate = ledger.sessions[session.id]
        return session.copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId,
            executionGeneration = gate?.executionGeneration ?: session.executionGeneration,
            autoDispatchBlockedReason = if (gate == null) session.autoDispatchBlockedReason else gate.autoDispatchBlockedReason)
    }

    private fun bindSessionWorkspace(sessionId: String, identity: ProjectMemoryIdentity) {
        val session = fixture.sessionRows.getValue(sessionId)
        val ref = WorkspaceRef.nativeSsh(identity.host, identity.port, identity.username, session.workspacePath)
        val bound = associatedSession(session, ref)
        fixture.sessionRows[sessionId] = bound
        ledger.putSession(bound)
    }

    private fun selectAssociatedSource(sessionId: String, identity: ProjectMemoryIdentity) {
        val session = fixture.sessionRows.getValue(sessionId)
        val ref = WorkspaceRef.nativeSsh(identity.host, identity.port, identity.username, session.workspacePath)
        check(session.workspaceRef == ref)
        remoteTransport.value = RemoteConnectionIdentity(mockk(), "/home/${identity.username}")
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        workspaceSelection.value = WorkspaceRepository.Selection(Workspace("Recovery SSH", session.workspacePath, WorkspaceType.REMOTE, ref = ref))
        vm.setWorkspace(session.workspacePath, workspaceSelection.value.id, ref)
        dispatcher.scheduler.runCurrent()
    }

    private fun putSession(session: ChatSessionEntity) {
        val associated = associatedSession(session)
        fixture.sessionRows[session.id] = associated
        ledger.putSession(associated)
    }

    private suspend fun seedPending(
        id: String,
        sessionId: String = PARENT,
        identity: ProjectMemoryIdentity = fixture.projectIdentity
    ): RecoveryRequest {
        val workspace = fixture.sessionRows.getValue(sessionId).workspacePath
        val request = repository.enqueue(sessionId, RecoveryRequestPayload("Request $id", workspace), Json.encodeToString(identity),
            requestId = id, inputMessageId = "input-$id")
        assertTrue(repository.awaitConfirmation(request.id))
        return request
    }

    private fun assertRecoveryRun(request: RecoveryRequest, run: BackendRun) {
        val stored = ledger.runs.getValue(requireNotNull(run.context.recoveryRunId))
        assertEquals(request.id, stored.requestId)
        assertEquals(request.sessionId, stored.sessionId)
        assertEquals(request.sessionId, run.context.sessionId)
        assertEquals(request.inputMessageId, run.context.inputMessageId)
        assertEquals(request.sessionId, ledger.messages.getValue(request.inputMessageId).sessionId)
        assertEquals("Request ${request.id}", run.request)
        assertSame(run.owner, fixture.jobs[request.sessionId])
    }

    private suspend fun seedQueued(id: String): RecoveryRequest = RecoveryRepository(ledger.dao).enqueue(
        PARENT, RecoveryRequestPayload("Request $id", WORKSPACE), Json.encodeToString(fixture.projectIdentity),
        requestId = id, inputMessageId = "input-$id"
    )

    private suspend fun seedInterrupted(
        id: String,
        sessionId: String = PARENT,
        identity: ProjectMemoryIdentity = fixture.projectIdentity,
        draft: String? = null,
        commitInput: Boolean = true,
        freezeInput: Boolean = false,
        toolCalls: Boolean = false
    ): Interrupted {
        val previous = RecoveryRepository(ledger.dao)
        val request = previous.enqueue(sessionId, RecoveryRequestPayload("Request $id", WORKSPACE), Json.encodeToString(identity),
            requestId = id, inputMessageId = "input-$id")
        val run = checkNotNull(previous.claim(request.id, request.environment))
        if (commitInput) {
            assertTrue(previous.commitInput(run.id, AgentMessageEntity(request.inputMessageId, sessionId, MessageRole.USER.name,
                "Request $id", 123)))
        }
        if (freezeInput) {
            val snapshotContext = AgentContext(null, null, WORKSPACE, null, sessionId = sessionId, inputMessageId = request.inputMessageId)
            val snapshot = Json.encodeToString(ModelInputSnapshot.prepare(snapshotContext, "Request $id"))
            assertEquals(snapshot, previous.freezeInputSnapshot(run.id, snapshot))
        }
        if (draft != null || toolCalls) {
            val step = checkNotNull(previous.beginStep(run.id))
            if (draft != null) assertTrue(previous.saveDraft(run.id, step, draft, force = true))
            if (toolCalls) {
                val calls = listOf("unknown-call", "waiting-call", "declared-call").map { ToolCall(it, "Bash", emptyMap()) }
                assertTrue(previous.commitAssistant(run.id, step, AgentMessageEntity(
                    "assistant-tools", sessionId, MessageRole.ASSISTANT.name, "Proposed calls", 124,
                    toolCallsJson = Json.encodeToString(calls)
                )))
                assertTrue(previous.markToolStarted(run.id, "unknown-call"))
                assertTrue(previous.markToolWaitingApproval(run.id, "waiting-call"))
            }
        }
        return Interrupted(request, run)
    }

    private suspend fun snapshot(vararg requestIds: String, scopeId: String = PARENT): RecoveryBubbleUi {
        val scope = RecoveryScope(scopeId, WORKSPACE, fixture.sessionRows.getValue(scopeId).executionGeneration)
        ledger.refreshPendingScopeRows()
        return vm.recoveryBubble.first { bubble ->
            bubble.scope == scope && bubble.items.map { it.target.requestId } == requestIds.toList()
        }
    }

    private suspend fun stopRecoveryDuringHistory(interrupted: Interrupted): String {
        val requestId = interrupted.request.id
        val bubble = snapshot(requestId)
        val original = ledger.messages.toMap()
        val historyStarted = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        coEvery { fixture.messages.getMessagesBySessionOnce(PARENT) } coAnswers {
            historyStarted.complete(Unit)
            releaseHistory.await()
            withContext(Dispatchers.Main) {
                ledger.messages.values.filter { it.sessionId == PARENT }.sortedBy { it.timestamp }
            }
        }

        vm.continueRecovery(bubble)
        historyStarted.await()
        val owner = fixture.jobs.getValue(PARENT)
        val runId = requireNotNull(ledger.requests.getValue(requestId).activeRunId)
        try {
            assertNotEquals(interrupted.run.id, runId)
            assertTrue(repository.isCurrent(runId))
            vm.stopAgentSession(PARENT)
        } finally {
            releaseHistory.complete(Unit)
        }
        owner.join()
        fixture.manager.stoppingSessions.first { PARENT !in it }
        dispatcher.scheduler.runCurrent()

        assertTrue(owner.isCancelled)
        assertEquals("INTERRUPTED", ledger.requests.getValue(requestId).status)
        assertEquals("INTERRUPTED", ledger.runs.getValue(runId).status)
        assertEquals(original, ledger.messages)
        assertTrue(fixture.jobs.isEmpty())
        assertTrue(vm.queuedRequests.value.isEmpty())
        assertTrue(backendCalls.isEmpty())
        coVerify(exactly = 1) { fixture.persistence.buildHistory(PARENT, any()) }
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        return runId
    }

    private suspend fun complete(run: BackendRun) {
        run.send(AgentEvent.Completed)
        run.events.close()
        run.owner.join()
        dispatcher.scheduler.runCurrent()
    }

    private fun activateGoal() {
        fixture.sessionRows[PARENT] = fixture.sessionRows.getValue(PARENT).copy(goal = "Finish recovery tests", goalStatus = GoalStatus.ACTIVE.name)
    }

    private data class Interrupted(val request: RecoveryRequest, val run: RecoveryRun)
    private data class Delivery(val event: AgentEvent, val consumed: CompletableDeferred<Unit>)

    private class BackendRun(val request: String, val context: AgentContext, val tools: List<AgentTool>, val owner: Job) {
        val events = Channel<Delivery>(Channel.UNLIMITED)

        suspend fun send(event: AgentEvent) {
            val consumed = CompletableDeferred<Unit>()
            events.send(Delivery(event, consumed))
            consumed.await()
        }
    }

    companion object {
        private const val WORKSPACE = "/work"
        private const val OTHER = "other"
    }
}
