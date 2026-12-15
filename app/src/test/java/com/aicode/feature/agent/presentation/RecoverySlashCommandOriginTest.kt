package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.CheckpointEntity
import com.aicode.feature.agent.data.local.entity.CheckpointFileSnapshotEntity
import com.aicode.feature.agent.domain.command.ActionCommandHandler
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequest
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStage
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.belongsToChatWorkspace
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class RecoverySlashCommandOriginTest {
    private val dispatcher = StandardTestDispatcher()
    private val ref = WorkspaceRef.nativeLocal("test", "/work")
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("Recovery", "/work", ref = ref)))
    private val environmentChanges = MutableSharedFlow<Unit>(replay = 1)
    private val handled = Channel<Unit>(Channel.UNLIMITED)
    private val workflows = Channel<WorkflowCall>(Channel.UNLIMITED)
    private val handler = mockk<ActionCommandHandler>(relaxed = true)
    private var beforeInput: CompletableDeferred<String>? = null
    private lateinit var database: AgentDatabase
    private lateinit var repository: RecoveryRepository
    private lateinit var persistence: MessagePersistenceUseCase
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val dao get() = database.agentRecoveryDao()

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        val storage = dao
        repository = RecoveryRepository(object : AgentRecoveryDao by storage {
            override suspend fun commitRecoveryInput(runId: String, ownerFence: String, message: AgentMessageEntity, notificationSeqs: List<Long>): Boolean {
                beforeInput?.let { gate -> beforeInput = null; gate.complete(runId); awaitCancellation() }
                return storage.commitRecoveryInput(runId, ownerFence, message, notificationSeqs)
            }
        })
        persistence = spyk(MessagePersistenceUseCase(database.agentMessageDao(), database, repository))
        val workspaces = mockk<WorkspaceRepository>()
        every { workspaces.selection } returns selection
        every { workspaces.browserWorkspaceToken } returns MutableStateFlow(null)
        every { workspaces.currentWorkspaceRef() } answers { selection.value.workspace?.ref }
        every { handler.name } returns "usage"
        every { handler.descriptionRes } returns R.string.slash_command_usage_desc
        every { handler.execute(any(), any()) } answers { handled.trySend(Unit).getOrThrow() }
        fixture = SubAgentViewModelQueueFixture(context, recovery = repository, dependencyOverrides = { original ->
            spyk(original).also {
                every { it.workspaceRepository } returns workspaces
                every { it.agentMessageDao } returns database.agentMessageDao()
                every { it.chatSessionDao } returns database.chatSessionDao()
                every { it.checkpointDao } returns database.checkpointDao()
                every { it.messagePersistenceUseCase } returns persistence
                every { it.todoItemDao } returns database.todoItemDao()
            }
        }, configureBeforeStart = {
            sessionRows.replaceAll { _, row -> row.copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId) }
            every { projectIdentityResolver.environmentChanges } returns environmentChanges
            every { chatSessions.getByIdFlow(any()) } answers { database.chatSessionDao().getByIdFlow(firstArg()) }
            coEvery { chatSessions.getById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
            every { chatSessions.getRootSessionsByWorkspaceRef(any(), any()) } answers {
                database.chatSessionDao().getRootSessionsByWorkspaceRef(firstArg(), secondArg())
            }
            coEvery { sessions.getSessionById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
            coEvery { sessions.getSessionById(any(), any<WorkspaceRef>()) } coAnswers {
                database.chatSessionDao().getById(firstArg())?.takeIf { it.belongsToChatWorkspace(secondArg()) }
            }
            coEvery { sessions.getMostRecentSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers { database.chatSessionDao().getById(PARENT) }
            val registry = SlashCommandRegistry(setOf(handler), mockk(relaxed = true), context, executionFactory)
            every { commands.resolve(any()) } answers { registry.resolve(firstArg()) }
            every { workflow.executeEvents(any(), any(), any()) } answers {
                val call = WorkflowCall(firstArg(), secondArg(), jobs.getValue(requireNotNull(secondArg<AgentContext>().sessionId)))
                flow { workflows.send(call); call.release.await(); emit(AgentEvent.Completed) }
            }
        })
        database.chatSessionDao().upsertAll(fixture.sessionRows.values.toList())
        vm.setWorkspace("/work", selection.value.id, ref)
        dispatcher.scheduler.runCurrent()
        vm.selectSession(PARENT)
    }

    @After
    fun tearDown() = runTest(dispatcher, timeout = 15.seconds) {
        try {
            if (::fixture.isInitialized) { fixture.closeUi(); fixture.closeProcessOwner().join() }
            dispatcher.scheduler.runCurrent()
            if (::database.isInitialized) database.close()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun explicitLocalTurnsKeepRoomHistoryAcrossProfileSwitchAndReturn() = runTest(dispatcher, timeout = 25.seconds) {
        var last: ProjectMemoryIdentity? = null
        every { fixture.projectJournal.sessionIdentity(PARENT) } answers { last }
        every { fixture.projectJournal.rememberSessionIdentity(PARENT, any()) } answers { last = secondArg() }
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
            val selected = selection.value
            val identity = fixture.projectIdentity.copy(profileId = requireNotNull(selected.workspace?.ref?.profileId))
            check(secondArg<ProjectMemoryIdentity?>()?.let { it == identity } != false)
            ProjectMemoryCapture(identity) { check(selection.value === selected) }
        }
        val inputs = mutableListOf<String>()
        for ((index, profile) in listOf("test", "chroot", "test").withIndex()) {
            val active = WorkspaceRef.nativeLocal(profile, "/work")
            selection.value = WorkspaceRepository.Selection(Workspace("Recovery", "/work", ref = active))
            vm.setWorkspace("/work", selection.value.id, active)
            vm.selectSession(PARENT)
            val input = "turn-$index"
            fixture.manager.executeAgentRequestStream(input, projectRoot = "/work", targetSessionId = PARENT, skipTitleUpdate = true)
            val call = workflows.receive()
            assertEquals(profile, call.context.projectMemoryIdentity?.profileId)
            assertEquals(PARENT, call.context.sessionId)
            assertEquals(inputs, call.context.history.filterIsInstance<AgentMessage.UserMessage>().map { it.content })
            assertEquals(index > 0, call.context.requireFreshFileRead)
            complete(call)
            inputs.add(input)
            assertEquals(inputs, database.agentMessageDao().getMessagesBySessionOnce(PARENT).filter { it.role == "USER" }.map { it.content })
            assertEquals(ref, database.chatSessionDao().getById(PARENT)?.workspaceRef)
        }
        assertEquals(3, dao.requestsForSession(PARENT).count { it.status == "COMPLETED" })
    }

    @Test
    fun sharedChatRejectsForeignFileRestoreBeforeInvalidatingHistoryButAllowsConversationRewind() = runTest(dispatcher, timeout = 20.seconds) {
        fixture.manager.executeAgentRequestStream("before switch", projectRoot = "/work", targetSessionId = PARENT, skipTitleUpdate = true)
        val first = workflows.receive()
        complete(first)
        val input = first.context.inputMessageId
        val original = requireNotNull(database.chatSessionDao().getById(PARENT))
        database.checkpointDao().insertCheckpoint(CheckpointEntity("cp", PARENT, input, "before switch", 1))
        database.checkpointDao().insertFileSnapshot(CheckpointFileSnapshotEntity("file", "cp", "/work/file", "snapshot", "MODIFY"))
        val other = WorkspaceRef.nativeLocal("chroot", "/work")
        selection.value = WorkspaceRepository.Selection(Workspace("Recovery", "/work", ref = other))
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns
            ProjectMemoryCapture(fixture.projectIdentity.copy(profileId = "chroot")) {}
        for (option in listOf(RewindOption.RESTORE_CODE_AND_CONVERSATION, RewindOption.RESTORE_CODE)) {
            assertEquals(null, fixture.manager.rewind(PARENT, input, option))
            assertEquals(original, database.chatSessionDao().getById(PARENT))
            assertEquals("before switch", database.agentMessageDao().getMessageById(input)?.content)
        }
        assertEquals("before switch", fixture.manager.rewind(PARENT, input, RewindOption.RESTORE_CONVERSATION)?.fillPrompt)
        val checkpoints = fixture.dependencies.checkpointManager
        coVerify(exactly = 0) { checkpoints.restoreCodeToCheckpoint(any(), any()) }
    }

    @Test
    fun unstartedManualCommandIncludingLegacyWhitespaceReusesRequestRunAndInputExactlyOnce() = runTest(dispatcher, timeout = 15.seconds) {
        for ((index, origin) in listOf(RecoveryOrigin.USER, RecoveryOrigin.COMMAND).withIndex()) {
            val payload = RecoveryRequestPayload(" \t/usage", "/work", origin = origin)
            val request = pending("manual-$index", payload)
            val bubble = snapshot(request)
            assertTrue(dao.runsForRequest(request.id).isEmpty())
            verify(exactly = index) { handler.execute(any(), any()) }
            vm.continueRecovery(bubble)
            vm.continueRecovery(bubble)
            handled.receive()
            fixture.manager.runningCommandSessions.first { PARENT !in it }
            fixture.manager.recoveryBusySessions.first { it.isEmpty() }
            vm.continueRecovery(bubble)
            fixture.manager.recoveryBusySessions.first { it.isEmpty() }
            val run = dao.runsForRequest(request.id).single()
            assertEquals("COMPLETED", run.status)
            assertEquals(request.id, run.requestId)
            assertEquals(run.id, repository.request(request.id)?.activeRunId)
            assertEquals(request.inputMessageId, repository.request(request.id)?.inputMessageId)
            assertEquals(payload.request, database.agentMessageDao().getMessageById(request.inputMessageId)?.content)
            assertEquals(index + 1, database.agentMessageDao().getMessagesBySessionOnce(PARENT).size)
            verify(exactly = index + 1) { handler.execute(any(), "") }
        }
        verify(exactly = 2) { fixture.commands.resolve(" \t/usage") }
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun originalAutoGoalNotificationAndTransientInputsStayWorkflowBodiesAfterConfirmationResetsLifecycleFlags() = runTest(dispatcher, timeout = 15.seconds) {
        val base = RecoveryRequestPayload("/usage", "/work")
        val payloads = listOf(base.copy(isAutoTrigger = true), base.copy(origin = RecoveryOrigin.GOAL),
            base.copy(origin = RecoveryOrigin.NOTIFICATION), base.copy(origin = RecoveryOrigin.COMMAND, persistUserMessage = false),
            base.copy(origin = RecoveryOrigin.GOAL, isAutoTrigger = true, persistUserMessage = false),
            base.copy(origin = RecoveryOrigin.NOTIFICATION, isAutoTrigger = true))
        payloads.forEachIndexed { index, payload -> assertBody(pending("automatic-$index", payload), payload) }
        verify(exactly = payloads.size) { fixture.workflow.executeEvents("/usage", any(), any()) }
        verify(exactly = 0) { fixture.commands.resolve(any()) }
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun cardInstructionAndNotificationSequencesCannotBecomeCommandsWithManualLifecycleFlags() = runTest(dispatcher, timeout = 15.seconds) {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val body = "Saved notification body"
        val seq = notifications.enqueue(PARENT, PendingNotification(
            AgentNotificationKind.USER_MESSAGE, "source-notification", "", NotificationOutcome.COMPLETED, message = body
        ), requiresConfirmation = true)
        assertTrue(seq > 0)
        val base = RecoveryRequestPayload("/usage", "/work", origin = RecoveryOrigin.COMMAND)
        val payloads = listOf(base.copy(origin = RecoveryOrigin.CARD), base.copy(subAgentInstructionId = "original-instruction"),
            base.copy(notificationSeqs = listOf(seq), modelRequest = body))
        payloads.forEachIndexed { index, payload -> assertBody(pending("source-$index", payload), payload) }
        assertEquals(0, notifications.pendingCount(PARENT))
        verify(exactly = 3) { fixture.workflow.executeEvents(any(), any(), any()) }
        verify(exactly = 0) { fixture.commands.resolve(any()) }
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun startedCommandUsesResumeInputAndOriginalContinuationWithoutResolvingOrReplayingIt() = runTest(dispatcher, timeout = 15.seconds) {
        val payload = RecoveryRequestPayload("/usage", "/work", origin = RecoveryOrigin.COMMAND)
        val request = repository.enqueue(PARENT, payload, Json.encodeToString(fixture.projectIdentity), "started", "input-started")
        val old = requireNotNull(repository.claim(request.id, request.environment))
        val original = AgentMessageEntity(request.inputMessageId, PARENT, MessageRole.USER.name, payload.request, 123)
        assertTrue(repository.commitInput(old.id, original))
        assertTrue(repository.finish(old.id, RecoveryStatus.INTERRUPTED))
        vm.continueRecovery(snapshot(request))
        val call = workflows.receive()
        val runId = requireNotNull(call.context.recoveryRunId)
        assertNotEquals(old.id, runId)
        assertEquals(old.id, repository.run(runId)?.resumeSnapshot?.sourceRunId)
        assertEquals("resume_$runId", call.context.inputMessageId)
        assertEquals(request.inputMessageId, database.agentMessageDao().getMessageById("resume_$runId")?.continuationOfMessageId)
        assertEquals(original, database.agentMessageDao().getMessageById(request.inputMessageId))
        assertTrue(call.context.history.filterIsInstance<AgentMessage.UserMessage>().any { it.id == original.id && it.content == original.content })
        assertTrue(call.context.requireFreshFileRead)
        assertTrue(call.request.contains("Do not replay previous tool calls or restore previous approvals"))
        assertFalse(call.request.contains("/usage"))
        complete(call)
        assertEquals(2, dao.runsForRequest(request.id).size)
        assertEquals(setOf(original.id, "resume_$runId"), database.agentMessageDao().getMessagesBySessionOnce(PARENT).map { it.id }.toSet())
        verify(exactly = 0) { fixture.commands.resolve(any()) }
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun childRecoveryStartedAllowsOriginalCommandWhileBackgroundSpawnedKeepsSlashBody() = runTest(dispatcher, timeout = 15.seconds) {
        val request = pending("child-command", RecoveryRequestPayload("/usage", "/work", origin = RecoveryOrigin.COMMAND), CHILD)
        val bubble = snapshot(request)
        assertEquals(RecoveryScope(PARENT, "/work", 0), bubble.scope)
        vm.continueRecovery(bubble)
        handled.receive()
        fixture.manager.runningCommandSessions.first { CHILD !in it }
        fixture.manager.recoveryBusySessions.first { it.isEmpty() }
        assertEquals("COMPLETED", dao.runsForRequest(request.id).single().status)
        assertEquals(CHILD, database.agentMessageDao().getMessageById(request.inputMessageId)?.sessionId)
        assertTrue(repository.holdSession(PARENT, "process_interrupted"))
        val inputBlocked = CompletableDeferred<String>().also { beforeInput = it }
        fixture.events.emit(SubAgentEvent(CHILD, PARENT, SubAgentEventType.SPAWNED, "/usage", generation = 0, parentGeneration = 0))
        val interruptedRun = requireNotNull(repository.run(inputBlocked.await()))
        val spawnedRequest = requireNotNull(repository.request(interruptedRun.requestId))
        val savedPayload = requireNotNull(repository.payload(spawnedRequest.id))
        assertEquals(RecoveryOrigin.NOTIFICATION, savedPayload.origin)
        assertEquals("/usage", savedPayload.request)
        assertFalse(savedPayload.isAutoTrigger)
        assertTrue(savedPayload.persistUserMessage)
        assertTrue(database.agentMessageDao().getMessageById(spawnedRequest.inputMessageId) == null)
        fixture.jobs.getValue(CHILD).cancelAndJoin()
        assertEquals("INTERRUPTED", dao.runRow(interruptedRun.id)?.status)
        assertEquals(RecoveryStage.NOT_STARTED, repository.observePending(CHILD).first().single().stage)
        vm.continueRecovery(snapshot(spawnedRequest))
        val resumed = workflows.receive()
        assertEquals("/usage", resumed.request)
        assertEquals(CHILD, resumed.context.sessionId)
        assertEquals(spawnedRequest.inputMessageId, resumed.context.inputMessageId)
        complete(resumed)
        assertEquals(2, dao.runsForRequest(spawnedRequest.id).size)
        assertEquals("process_interrupted", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        verify(exactly = 1) { fixture.commands.resolve("/usage") }
        verify(exactly = 1) { handler.execute(any(), any()) }
        verify(exactly = 1) { fixture.workflow.executeEvents("/usage", any(), any()) }
    }

    @Test
    fun profileMismatchAndSourceChangeDuringPreparationDoNotDispatchOrLosePersistentHold() = runTest(dispatcher, timeout = 15.seconds) {
        backgroundScope.launch { vm.recoveryBubble.collect {} }
        val release = CompletableDeferred<Unit>()
        try {
            val request = pending("guarded", RecoveryRequestPayload("/usage", "/work"))
            assertTrue(repository.holdSession(PARENT, "process_interrupted"))
            val stale = awaitPhase("initial recovery snapshot") { snapshot(request) }
            coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns
                ProjectMemoryCapture(fixture.projectIdentity.copy(profileId = "different-profile")) {}
            environmentChanges.emit(Unit)
            val mismatched = awaitPhase("profile mismatch snapshot") {
                vm.recoveryBubble.first { bubble ->
                    bubble.scope == stale.scope && !bubble.busy &&
                        bubble.items.singleOrNull()?.let { it.target == stale.items.single().target && !it.environmentMatches } == true
                }
            }
            assertTrue(mismatched.continueTargets.isEmpty())
            vm.continueRecovery(mismatched)
            vm.continueRecovery(stale)
            awaitPhase("profile mismatch confirmation settled") { fixture.manager.recoveryBusySessions.first { it.isEmpty() } }
            assertTrue(dao.runsForRequest(request.id).isEmpty())
            assertEquals("process_interrupted", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
            coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns fixture.projectCapture
            environmentChanges.emit(Unit)
            val restored = awaitPhase("restored profile idle snapshot") {
                vm.recoveryBubble.first { bubble ->
                    bubble.scope == stale.scope && !bubble.busy &&
                        bubble.items.singleOrNull()?.let { it.target == stale.items.single().target && it.environmentMatches } == true
                }
            }
            val entered = CompletableDeferred<Unit>()
            coEvery { persistence.loadAttachmentImages(any()) } coAnswers { entered.complete(Unit); release.await(); emptyList() }
            vm.continueRecovery(restored)
            awaitPhase("source preparation entered") { entered.await() }
            selection.value = WorkspaceRepository.Selection(Workspace("Other", "/other", ref = WorkspaceRef.nativeLocal("test", "/other")))
            release.complete(Unit)
            awaitPhase("changed source preparation settled") { fixture.manager.recoveryBusySessions.first { it.isEmpty() } }
            assertEquals("INTERRUPTED", dao.runsForRequest(request.id).single().status)
            assertEquals("process_interrupted", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
            assertTrue(database.agentMessageDao().getMessagesBySessionOnce(PARENT).isEmpty())
            verify(exactly = 0) { fixture.commands.resolve(any()) }
            verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun staleParentGenerationCannotConfirmStillPendingChildCommand() = runTest(dispatcher, timeout = 15.seconds) {
        val request = pending("stale-child", RecoveryRequestPayload("/usage", "/work", origin = RecoveryOrigin.COMMAND), CHILD)
        val stale = snapshot(request)
        assertTrue(repository.invalidateSession(PARENT, "restore"))
        vm.recoveryBubble.first { it.scope == RecoveryScope(PARENT, "/work", 1) && it.items.singleOrNull()?.target?.requestId == request.id }
        vm.continueRecovery(stale)
        fixture.manager.recoveryBusySessions.first { it.isEmpty() }
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, repository.request(request.id)?.status)
        assertTrue(dao.runsForRequest(request.id).isEmpty())
        assertEquals("restore", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        verify(exactly = 0) { fixture.commands.resolve(any()) }
        verify(exactly = 0) { handler.execute(any(), any()) }
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    private suspend fun <T> awaitPhase(phase: String, action: suspend () -> T): T {
        println("RecoverySlashCommandOriginTest: $phase")
        return action()
    }

    private suspend fun pending(id: String, payload: RecoveryRequestPayload, sessionId: String = PARENT): RecoveryRequest {
        val request = repository.enqueue(sessionId, payload, Json.encodeToString(fixture.projectIdentity), id, "input-$id")
        assertTrue(repository.awaitConfirmation(request.id))
        return request
    }

    private suspend fun snapshot(request: RecoveryRequest): RecoveryBubbleUi {
        vm.currentSessionState.first { it?.id == PARENT && it.workspaceRef == ref }
        return vm.recoveryBubble.first {
            it.scope?.sessionId == PARENT && it.items.singleOrNull()?.let { item -> item.target.requestId == request.id && item.environmentMatches } == true
        }.also {
            assertEquals(request.generation, it.items.single().target.generation)
            assertEquals(listOf(it.items.single().target), it.continueTargets)
        }
    }

    private suspend fun assertBody(request: RecoveryRequest, payload: RecoveryRequestPayload) {
        val bubble = snapshot(request)
        vm.continueRecovery(bubble)
        vm.continueRecovery(bubble)
        val call = workflows.receive()
        assertEquals(payload.modelRequest, call.request)
        assertEquals(request.inputMessageId, call.context.inputMessageId)
        assertFalse(call.context.transientInput)
        assertTrue(call.context.persistInputSnapshot)
        val run = dao.runsForRequest(request.id).single()
        assertEquals(run.id, call.context.recoveryRunId)
        assertEquals(request.id, run.requestId)
        assertEquals(if (payload.notificationSeqs.isEmpty()) payload.request else payload.modelRequest,
            database.agentMessageDao().getMessageById(request.inputMessageId)?.content)
        complete(call)
        vm.continueRecovery(bubble)
        fixture.manager.recoveryBusySessions.first { it.isEmpty() }
        assertEquals("COMPLETED", dao.runsForRequest(request.id).single().status)
        assertEquals(payload, repository.payload(request.id))
    }

    private suspend fun complete(call: WorkflowCall) {
        call.release.complete(Unit)
        call.owner.join()
        fixture.manager.recoveryBusySessions.first { it.isEmpty() }
    }

    private data class WorkflowCall(val request: String, val context: AgentContext, val owner: Job,
        val release: CompletableDeferred<Unit> = CompletableDeferred())
}
