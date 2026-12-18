package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.domain.command.SlashCommandContext
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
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
class AgentRunRequestAcceptanceTest {
    private val dispatcher = StandardTestDispatcher()
    private val starts = Channel<Turn>(Channel.UNLIMITED)
    private val executions = mutableListOf<String>()
    private val persisted = mutableListOf<String>()
    private val touched = mutableListOf<String>()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var ledger: RecoveryDaoFixture
    private var beforeEnqueue: Gate? = null
    private var afterEnqueue: Gate? = null
    private var beforeClaim: Gate? = null
    private var afterClaim: Gate? = null
    private var beforePersist: Gate? = null
    private var afterPersist: Gate? = null
    private var beforeTouch: Gate? = null
    private var afterTouch: Gate? = null
    private var finalCapture: Gate? = null
    private var rejectEnqueue = false
    private var rejectClaim = false
    private var rejectPersist = false
    private var queueRejectionDiagnostic: QueueRejectionDiagnostic? = null
    private val manager get() = fixture.manager

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        ledger = RecoveryDaoFixture()
        val gatedDao = object : AgentRecoveryDao by ledger.dao {
            override suspend fun enqueueRequest(request: RecoveryRequestEntity): RecoveryRequestEntity? {
                val diagnostic = queueRejectionDiagnostic?.takeIf { payload(request).request == it.request }
                diagnostic?.let {
                    it.enqueueJob = requireNotNull(currentCoroutineContext()[Job]).also { job ->
                        job.invokeOnCompletion { failure ->
                            it.record("enqueue.completion:${failure?.javaClass?.simpleName}:${failure?.message}")
                        }
                    }
                }
                beforeEnqueue?.awaitRelease()
                val accepted = if (rejectEnqueue) null else ledger.dao.enqueueRequest(request)
                diagnostic?.record(queueDiagnosticSnapshot("enqueue.committed"))
                afterEnqueue?.awaitRelease()
                diagnostic?.record(queueDiagnosticSnapshot("enqueue.gateReturned"))
                return accepted
            }

            override suspend fun finishRecoveryRun(runId: String, ownerFence: String, status: String, holdReason: String?, now: Long): Boolean {
                val result = ledger.dao.finishRecoveryRun(runId, ownerFence, status, holdReason, now)
                queueRejectionDiagnostic?.let {
                    it.record("finish:$runId:$status:$holdReason:$result")
                    if (result && holdReason == "PLAN_REJECTED") {
                        it.record(queueDiagnosticSnapshot("rejection.committed"))
                        it.rejectionCommitted.complete(Unit)
                    }
                }
                return result
            }

            override suspend fun awaitRecoveryConfirmation(requestId: String, now: Long): Boolean {
                queueRejectionDiagnostic?.record("confirmation.before:$requestId")
                return ledger.dao.awaitRecoveryConfirmation(requestId, now).also {
                    queueRejectionDiagnostic?.record("confirmation.after:$requestId:$it")
                }
            }

            override suspend fun abandonRecoveryRequest(requestId: String, now: Long): Boolean {
                queueRejectionDiagnostic?.record("abandon.before:$requestId")
                return ledger.dao.abandonRecoveryRequest(requestId, now).also {
                    queueRejectionDiagnostic?.record("abandon.after:$requestId:$it")
                }
            }

            override suspend fun claimRequest(
                requestId: String,
                environment: String,
                confirmed: Boolean,
                runId: String,
                ownerFence: String,
                now: Long
            ): RecoveryRunEntity? {
                beforeClaim?.awaitRelease()
                val run = if (rejectClaim) null else ledger.dao.claimRequest(requestId, environment, confirmed, runId, ownerFence, now)
                afterClaim?.awaitRelease()
                return run
            }
        }
        val repository = RecoveryRepository(gatedDao)
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>(), recovery = repository,
            configureBeforeStart = {
                sessionRows.values.forEach(ledger::putSession)
                coEvery { sessions.initColdStartCleanup() } coAnswers { repository.initialize() }
                coEvery { sessions.getFirstSessionOfWorkspace(WORKSPACE) } coAnswers { sessionRows[PARENT] }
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
            executions += turn.request
            flow {
                starts.send(turn)
                for (event in turn.events) emit(event)
            }
        }
        coEvery {
            fixture.persistence.persist(any(), MessageRole.USER, any(), id = any(), requireSession = any(), recoveryRunId = any())
        } coAnswers {
            beforePersist?.awaitRelease()
            if (rejectPersist) throw IllegalStateException("Input persistence rejected")
            persisted += arg<String>(2)
            afterPersist?.awaitRelease()
        }
        coEvery { fixture.sessions.touch(any(), any()) } coAnswers {
            beforeTouch?.awaitRelease()
            val sessionId = firstArg<String>()
            if (sessionId in fixture.sessionRows) touched += sessionId
            afterTouch?.awaitRelease()
        }
        fixture.viewModel.setWorkspace(WORKSPACE)
        dispatcher.scheduler.runCurrent()
        fixture.viewModel.selectSession(PARENT)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        try {
            listOf(beforeEnqueue, afterEnqueue, beforeClaim, afterClaim, beforePersist, afterPersist, beforeTouch, afterTouch, finalCapture)
                .forEach { it?.release?.complete(Unit) }
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun busyQueueAcknowledgesOnlyAfterDurableEnqueueAndMemoryPublication() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val uncommitted = Gate().also { beforeEnqueue = it }
        val committed = Gate().also { afterEnqueue = it }
        val receipt = Receipt()
        val published = mutableListOf<List<String>>()
        manager.enqueueAgentRequest("queued", projectRoot = WORKSPACE, targetSessionId = PARENT, onAcceptance = {
            published += queue().map { entry -> entry.request }
            receipt.callback(it)
        })
        assertTrue(receipt.values.isEmpty())
        uncommitted.entered.await()
        assertTrue(receipt.values.isEmpty())
        assertTrue(queue().isEmpty())
        assertEquals(listOf("current"), ledger.requests.values.map { payload(it).request })
        uncommitted.release.complete(Unit)
        committed.entered.await()
        assertEquals("QUEUED", request("queued").status)
        assertTrue(queue().isEmpty())
        assertTrue(receipt.values.isEmpty())
        committed.release.complete(Unit)
        assertEquals(PARENT, receipt.first.await())
        runCurrent()
        assertEquals(listOf(listOf("queued")), published)
        assertEquals(listOf(PARENT), receipt.values)
        assertTrue(current.job.isActive)
        finish(current)
        val queued = starts.receive()
        assertEquals("queued", queued.request)
        finish(queued)
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("COMPLETED", request("queued").status)
    }

    @Test
    fun rejectedQueuedEnqueueReportsNullOnceAndKeepsTheQueueEmpty() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val runningState = manager.agentStates.value[PARENT]
        rejectEnqueue = true
        val receipt = Receipt()
        enqueue("rejected", receipt)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(queue().isEmpty())
        assertEquals(listOf("current"), executions)
        assertEquals(1, ledger.requests.size)
        assertTrue(current.job.isActive)
        assertEquals(runningState, manager.agentStates.value[PARENT])
    }

    @Test
    fun queuedSourceChangeAfterCommitRejectsWithoutPublishingOrAcknowledgingAcceptance() = runTest(dispatcher, timeout = 15.seconds) {
        startCurrent()
        val gate = Gate().also { afterEnqueue = it }
        val receipt = Receipt()
        enqueue("stale source", receipt)
        gate.entered.await()
        sourceRoundTrip()
        gate.release.complete(Unit)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(queue().isEmpty())
        assertEquals("ABANDONED", request("stale source").status)
        assertEquals(listOf("current"), executions)
    }

    @Test
    fun stopBeforeQueuePublicationReportsNullInsteadOfAcceptingTheCommittedRow() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val gate = Gate().also { afterEnqueue = it }
        val receipt = Receipt()
        enqueue("stopped enqueue", receipt)
        gate.entered.await()
        manager.stopAgentSession(PARENT)
        current.job.join()
        gate.release.complete(Unit)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(queue().isEmpty())
        assertEquals("ABANDONED", request("stopped enqueue").status)
        assertEquals(listOf("current"), executions)
    }

    @Test
    fun deletionBeforeQueuePublicationReportsNullAndCannotRecreateTheQueue() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val gate = Gate().also { afterEnqueue = it }
        val receipt = Receipt()
        enqueue("deleted enqueue", receipt)
        gate.entered.await()
        assertEquals(setOf(PARENT), manager.deleteSession(PARENT))
        current.job.join()
        gate.release.complete(Unit)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertFalse(PARENT in manager.queuedRequests.value)
        assertTrue(ledger.requests.values.none { it.sessionId == PARENT })
        assertEquals(listOf("current"), executions)
    }

    @Test
    fun alreadyDeletedSessionRejectsSynchronouslyOnce() = runTest(dispatcher, timeout = 15.seconds) {
        manager.deleteSession(PARENT)
        val receipt = Receipt()
        enqueue("too late", receipt)
        assertEquals(listOf<String?>(null), receipt.values)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(executions.isEmpty())
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun idleEnqueueAcknowledgesBeforeInputPersistenceAndThePendingWorkflowFinish() = runTest(dispatcher, timeout = 15.seconds) {
        val gate = Gate().also { beforePersist = it }
        val receipt = Receipt()
        enqueue("idle", receipt)
        assertTrue(receipt.values.isEmpty())
        assertEquals(PARENT, receipt.first.await())
        gate.entered.await()
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("RUNNING", request("idle").status)
        assertTrue(fixture.jobs.getValue(PARENT).isActive)
        assertTrue(persisted.isEmpty())
        assertTrue(executions.isEmpty())
        gate.release.complete(Unit)
        val turn = starts.receive()
        assertEquals("idle", turn.request)
        assertTrue(fixture.jobs.getValue(PARENT).isActive)
        finish(turn)
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("COMPLETED", request("idle").status)
    }

    @Test
    fun directAcceptanceWaitsForClaimAndUsesTheActualResolvedSessionId() = runTest(dispatcher, timeout = 15.seconds) {
        val gate = Gate().also { beforeClaim = it }
        val receipt = Receipt()
        val job = manager.executeAgentRequestStream("resolved", projectRoot = WORKSPACE, targetSessionId = null,
            onAcceptance = receipt.callback)
        gate.entered.await()
        assertTrue(receipt.values.isEmpty())
        assertEquals("QUEUED", request("resolved").status)
        assertTrue(ledger.runs.isEmpty())
        gate.release.complete(Unit)
        assertEquals(PARENT, receipt.first.await())
        val turn = starts.receive()
        assertEquals(PARENT, turn.context.sessionId)
        assertTrue(job.isActive)
        assertEquals(listOf(PARENT), receipt.values)
        finish(turn)
        job.join()
        assertEquals(listOf(PARENT), receipt.values)
    }

    @Test
    fun rejectedClaimReportsNullWithoutStartingTheWorkflow() = runTest(dispatcher, timeout = 15.seconds) {
        rejectClaim = true
        val receipt = Receipt()
        val job = execute("claim refused", receipt)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals("AWAITING_CONFIRMATION", request("claim refused").status)
        assertTrue(executions.isEmpty())
        assertTrue(ledger.runs.isEmpty())
    }

    @Test
    fun claimThatLostItsRunBeforeCurrentCheckReportsNull() = runTest(dispatcher, timeout = 15.seconds) {
        val gate = Gate().also { afterClaim = it }
        val receipt = Receipt()
        val job = execute("lost run", receipt)
        gate.entered.await()
        val run = ledger.runs.values.single()
        ledger.runs[run.id] = run.copy(status = "INTERRUPTED")
        assertTrue(receipt.values.isEmpty())
        gate.release.complete(Unit)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(executions.isEmpty())
    }

    @Test
    fun directSourceChangeDuringClaimCannotAcknowledgeTheOldSource() = runTest(dispatcher, timeout = 15.seconds) {
        val gate = Gate().also { afterClaim = it }
        val receipt = Receipt()
        val job = execute("source changed during claim", receipt)
        gate.entered.await()
        sourceRoundTrip()
        gate.release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals("INTERRUPTED", request("source changed during claim").status)
        assertTrue(executions.isEmpty())
    }

    @Test
    fun cancelBeforeTheDispatchBodyReportsNullOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val receipt = Receipt()
        val job = execute("never dispatched", receipt)
        job.cancelAndJoin()
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
    }

    @Test
    fun cancelBeforeEnqueueCommitReportsNullOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val gate = Gate().also { beforeEnqueue = it }
        val receipt = Receipt()
        val job = execute("cancelled enqueue", receipt)
        gate.entered.await()
        job.cancelAndJoin()
        gate.release.complete(Unit)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
    }

    @Test
    fun processCancellationBeforeQueuedAcceptanceReportsNullOnce() = runTest(dispatcher, timeout = 15.seconds) {
        startCurrent()
        val gate = Gate().also { beforeEnqueue = it }
        val receipt = Receipt()
        enqueue("cancelled queued dispatch", receipt)
        gate.entered.await()
        fixture.closeProcessOwner().join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(queue().isEmpty())
        assertEquals(listOf("current"), executions)
    }

    @Test
    fun directCancellationAfterEnqueueCommitLeavesAVisibleRequestWithoutBlockingTheNextTurn() = runTest(dispatcher, timeout = 15.seconds) {
        assertCancelledCommittedEnqueueRemainsRecoverable(current = null)
    }

    @Test
    fun busyQueueCancellationAfterEnqueueCommitLeavesAVisibleRequestWithoutBlockingTheNextTurn() = runTest(dispatcher, timeout = 15.seconds) {
        assertCancelledCommittedEnqueueRemainsRecoverable(current = startCurrent())
    }

    @Test
    fun unavailableSourceAndMissingCaptureEachRejectWithoutAcceptance() = runTest(dispatcher, timeout = 15.seconds) {
        every { fixture.dependencies.remoteSshConnection.captureIdentity() } throws IllegalStateException("Source unavailable")
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        val unavailable = Receipt()
        execute("no source", unavailable).join()
        assertEquals(listOf<String?>(null), unavailable.values)
        fixture.executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns null
        val missing = Receipt()
        execute("no capture", missing).join()
        assertEquals(listOf<String?>(null), missing.values)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
    }

    @Test
    fun blankWorkspaceAndMissingSessionEarlyReturnsEachReportNullOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val blank = Receipt()
        manager.executeAgentRequestStream("blank", projectRoot = "", targetSessionId = null, onAcceptance = blank.callback).join()
        val missing = Receipt()
        manager.executeAgentRequestStream("missing", projectRoot = WORKSPACE, targetSessionId = "absent",
            onAcceptance = missing.callback).join()
        assertEquals(listOf<String?>(null), blank.values)
        assertEquals(listOf<String?>(null), missing.values)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
    }

    @Test
    fun unstartedOwnerIsRetainedAndTheLaterDispatchIsRejectedOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val old = Receipt()
        val replacement = Receipt()
        val oldJob = execute("first owner", old)
        val replacementJob = execute("replacement", replacement)
        replacementJob.join()
        assertTrue(replacementJob.isCancelled)
        assertSame(oldJob, fixture.jobs[PARENT])
        assertEquals(listOf<String?>(null), replacement.values)
        assertEquals(PARENT, old.first.await())
        val turn = starts.receive()
        assertEquals("first owner", turn.request)
        assertTrue(oldJob.isActive)
        finish(turn)
        assertEquals(listOf(PARENT), old.values)
        assertEquals(listOf<String?>(null), replacement.values)
        assertEquals(listOf("first owner"), executions)
        assertEquals(1, ledger.requests.size)
    }

    @Test
    fun resolvedBusyDirectDispatchRejectsOnceWithoutImplicitEnqueue() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val receipt = Receipt()
        val original = manager.executeAgentRequestStream("rerouted", projectRoot = WORKSPACE, targetSessionId = null,
            onAcceptance = receipt.callback)
        original.join()
        runCurrent()
        assertTrue(original.isCompleted)
        assertEquals(listOf<String?>(null), receipt.values)
        assertSame(current.job, fixture.jobs[PARENT])
        assertTrue(queue().isEmpty())
        finish(current)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals(listOf("current"), executions)
        assertEquals(1, ledger.runs.size)
    }

    @Test
    fun resolvedBusyDirectRejectionDoesNotAttemptAFailingDurableEnqueue() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val gate = Gate().also { beforeEnqueue = it }
        rejectEnqueue = true
        val receipt = Receipt()
        val original = manager.executeAgentRequestStream("refused reroute", projectRoot = WORKSPACE, targetSessionId = null,
            onAcceptance = receipt.callback)
        original.join()
        assertNull(receipt.first.await())
        runCurrent()
        assertFalse(gate.entered.isCompleted)
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(current.job.isActive)
        assertSame(current.job, fixture.jobs[PARENT])
        assertTrue(queue().isEmpty())
        assertEquals(1, ledger.requests.size)
    }

    @Test
    fun freshSlashWaitsForPersistenceTouchAndCaptureChecksBeforeAcknowledgingOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val input = "/local"
        val handler = fixture.installCommand(input)
        val persistence = Gate().also { beforePersist = it }
        val touch = Gate().also { beforeTouch = it }
        val receipt = Receipt()
        every { handler.execute(any(), any()) } answers {
            assertEquals(listOf(PARENT), receipt.values)
        }
        val job = execute(input, receipt)
        persistence.entered.await()
        assertTrue(receipt.values.isEmpty())
        assertTrue(persisted.isEmpty())
        persistence.release.complete(Unit)
        touch.entered.await()
        assertEquals(listOf(input), persisted)
        assertTrue(receipt.values.isEmpty())
        assertTrue(touched.isEmpty())
        touch.release.complete(Unit)
        job.join()
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals(listOf(PARENT), touched)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
        verify(exactly = 1) { handler.execute(any(), any()) }
    }

    @Test
    fun missingFreshCompressRejectsAfterARealConditionalPersistenceNoOpControl() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        val rows = useConditionalSlashPersistence()
        val missingId = "stale-missing-session"
        manager.executeAgentRequestStream("/compress", projectRoot = WORKSPACE, targetSessionId = missingId).join()
        assertTrue(rows.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        coVerify(exactly = 1) { fixture.messages.sessionExists(missingId) }
        verify(exactly = 1) { handler.execute(any(), any()) }

        val receipt = Receipt()
        manager.executeAgentRequestStream("/compress", projectRoot = WORKSPACE, targetSessionId = missingId,
            onAcceptance = receipt.callback).join()
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(rows.isEmpty())
        assertTrue(touched.isEmpty())
        assertFalse(missingId in manager.deletedSessions.value)
        assertTrue(ledger.requests.isEmpty())
        coVerify(exactly = 1) { fixture.messages.sessionExists(missingId) }
        verify(exactly = 1) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashInAnotherWorkspaceRejectsBeforePersistenceAndCommandDispatch() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        val rows = useConditionalSlashPersistence()
        val receipt = Receipt()
        manager.executeAgentRequestStream("/compress", projectRoot = "/another-workspace", targetSessionId = PARENT,
            onAcceptance = receipt.callback).join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(rows.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        coVerify(exactly = 0) { fixture.messages.sessionExists(any()) }
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashWithAMismatchedSessionIdRejectsBeforePersistence() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/wrong-session")
        fixture.sessionRows[PARENT] = fixture.sessionRows.getValue(PARENT).copy(id = "different-session")
        val receipt = Receipt()
        execute("/wrong-session", receipt).join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun deletingFreshSlashWhileConditionalPersistenceWaitsRejectsOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        val rows = useConditionalSlashPersistence()
        val gate = Gate().also { beforePersist = it }
        val receipt = Receipt()
        val job = execute("/compress", receipt)
        gate.entered.await()
        assertEquals(setOf(PARENT), manager.deleteSession(PARENT))
        job.join()
        gate.release.complete(Unit)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(rows.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshCompressLosingItsSessionDuringConditionalPersistenceRejectsTheNoOp() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        val rows = useConditionalSlashPersistence()
        val gate = Gate().also { beforePersist = it }
        val receipt = Receipt()
        val job = execute("/compress", receipt)
        gate.entered.await()
        fixture.sessionRows.remove(PARENT)
        gate.release.complete(Unit)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(rows.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        assertFalse(PARENT in manager.deletedSessions.value)
        coVerify(exactly = 1) { fixture.messages.sessionExists(PARENT) }
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashLosingItsSessionDuringTouchRejectsEvenWhenTouchReturnsNormally() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/compress")
        every { handler.name } returns "compress"
        val rows = useConditionalSlashPersistence()
        val gate = Gate().also { beforeTouch = it }
        val receipt = Receipt()
        val job = execute("/compress", receipt)
        gate.entered.await()
        assertEquals(listOf("/compress"), rows.map { it.content })
        assertTrue(rows.single().isContextExcluded)
        fixture.sessionRows.remove(PARENT)
        gate.release.complete(Unit)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(touched.isEmpty())
        assertFalse(PARENT in manager.deletedSessions.value)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashGenerationChangeAfterTouchRejectsTheOriginalSessionSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/generation")
        val gate = Gate().also { afterTouch = it }
        val receipt = Receipt()
        val job = execute("/generation", receipt)
        gate.entered.await()
        val session = fixture.sessionRows.getValue(PARENT)
        fixture.sessionRows[PARENT] = session.copy(executionGeneration = session.executionGeneration + 1)
        gate.release.complete(Unit)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals(listOf("/generation"), persisted)
        assertEquals(listOf(PARENT), touched)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashWorkspaceChangeAfterTouchRejectsTheOriginalSessionSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/workspace")
        val gate = Gate().also { afterTouch = it }
        val receipt = Receipt()
        val job = execute("/workspace", receipt)
        gate.entered.await()
        fixture.sessionRows[PARENT] = fixture.sessionRows.getValue(PARENT).copy(workspacePath = "/new-workspace")
        gate.release.complete(Unit)
        job.join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals(listOf("/workspace"), persisted)
        assertEquals(listOf(PARENT), touched)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun finalSlashCaptureRetainsItsOwnerAndRejectsTheCompetingCommandOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val oldHandler = fixture.installCommand("/old-capture")
        val replacementHandler = fixture.installCommand("/replacement-capture")
        val gate = gateFinalSlashCapture()
        val old = Receipt()
        val job = execute("/old-capture", old)
        gate.entered.await()
        assertTrue(old.values.isEmpty())
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns fixture.projectCapture
        val replacement = Receipt()
        execute("/replacement-capture", replacement).join()
        assertEquals(listOf<String?>(null), replacement.values)
        assertTrue(job.isActive)
        assertTrue(PARENT in manager.runningCommandSessions.value)
        gate.release.complete(Unit)
        job.join()
        assertFalse(job.isCancelled)
        assertEquals(listOf(PARENT), old.values)
        assertEquals(listOf<String?>(null), replacement.values)
        verify(exactly = 1) { oldHandler.execute(any(), any()) }
        verify(exactly = 0) { replacementHandler.execute(any(), any()) }
    }

    @Test
    fun stoppingDuringFinalSlashCaptureRejectsAfterANonCancellableCaptureReturns() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/stop-capture")
        val gate = gateFinalSlashCapture()
        val receipt = Receipt()
        val job = execute("/stop-capture", receipt)
        gate.entered.await()
        manager.stopAgentSession(PARENT)
        runCurrent()
        assertTrue(job.isCancelled)
        assertFalse(job.isCompleted)
        assertTrue(receipt.values.isEmpty())
        gate.release.complete(Unit)
        job.join()
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun sourceChangeDuringFinalSlashCaptureRejectsBeforeAcknowledgement() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/source-capture")
        val gate = gateFinalSlashCapture()
        val receipt = Receipt()
        val job = execute("/source-capture", receipt)
        gate.entered.await()
        sourceRoundTrip()
        gate.release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf<String?>(null), receipt.values)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun freshSlashSessionLookupRetainsItsOwnerAndRejectsTheCompetingCommandOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val oldHandler = fixture.installCommand("/session-lookup")
        val replacementHandler = fixture.installCommand("/lookup-replacement")
        val lookup = Gate()
        var gateLookup = true
        coEvery { fixture.sessions.getSessionById(PARENT) } coAnswers {
            if (gateLookup && touched.isNotEmpty()) lookup.awaitRelease()
            fixture.sessionRows[PARENT]
        }
        val old = Receipt()
        val job = execute("/session-lookup", old)
        lookup.entered.await()
        gateLookup = false
        val replacement = Receipt()
        execute("/lookup-replacement", replacement).join()
        lookup.release.complete(Unit)
        job.join()
        assertFalse(job.isCancelled)
        assertEquals(listOf(PARENT), old.values)
        assertEquals(listOf<String?>(null), replacement.values)
        verify(exactly = 1) { oldHandler.execute(any(), any()) }
        verify(exactly = 0) { replacementHandler.execute(any(), any()) }
    }

    @Test
    fun slashPersistenceFailureReportsNullAndNeverInvokesTheHandler() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/unsaved")
        rejectPersist = true
        val receipt = Receipt()
        execute("/unsaved", receipt).join()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(persisted.isEmpty())
        assertTrue(touched.isEmpty())
        assertTrue(ledger.requests.isEmpty())
        assertTrue(executions.isEmpty())
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun slashSourceChangeAfterPersistenceReportsNullBeforeInvokingTheHandler() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/stale")
        val gate = Gate().also { afterPersist = it }
        val receipt = Receipt()
        val job = execute("/stale", receipt)
        gate.entered.await()
        assertEquals(listOf("/stale"), persisted)
        assertTrue(receipt.values.isEmpty())
        sourceRoundTrip()
        gate.release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf<String?>(null), receipt.values)
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun resolvedSlashHandoffPropagatesCancellationAndRejectsOnceBeforePersistence() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/cancel")
        val gate = Gate().also { beforePersist = it }
        val receipt = Receipt()
        val original = manager.executeAgentRequestStream("/cancel", projectRoot = WORKSPACE, targetSessionId = null,
            onAcceptance = receipt.callback)
        gate.entered.await()
        original.cancelAndJoin()
        runCurrent()
        assertFalse(PARENT in manager.runningCommandSessions.value)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(persisted.isEmpty())
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun slashDelegationAcknowledgesBeforeTheModelFinishesAndDoesNotNotifyAgain() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/delegate")
        every { handler.execute(any(), any()) } answers {
            firstArg<SlashCommandContext>().initProject("delegated prompt")
        }
        val receipt = Receipt()
        val command = manager.executeAgentRequestStream("/delegate", projectRoot = WORKSPACE, targetSessionId = null,
            onAcceptance = receipt.callback)
        assertEquals(PARENT, receipt.first.await())
        val turn = starts.receive()
        assertEquals("delegated prompt", turn.request)
        assertTrue(command.isActive)
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals(1, ledger.requests.size)
        finish(turn)
        command.join()
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("COMPLETED", request("delegated prompt").status)
    }

    @Test
    fun anAlreadyOwnedRecoveryRunAcknowledgesOnceWithoutEnqueueingOrClaimingAgain() = runTest(dispatcher, timeout = 15.seconds) {
        val environment = Json.encodeToString(fixture.projectIdentity)
        val accepted = fixture.recoveryRepository.enqueue(PARENT, RecoveryRequestPayload("already owned", WORKSPACE), environment)
        val owned = requireNotNull(fixture.recoveryRepository.claim(accepted.id, environment))
        val receipt = Receipt()
        val job = manager.executeAgentRequestStream("already owned", projectRoot = WORKSPACE, targetSessionId = PARENT,
            acceptedRecoveryRun = owned, acceptedCapture = fixture.projectCapture, onAcceptance = receipt.callback)
        assertEquals(PARENT, receipt.first.await())
        val turn = starts.receive()
        assertTrue(job.isActive)
        assertEquals(1, ledger.requests.size)
        assertEquals(listOf(owned.id), ledger.runs.keys.toList())
        finish(turn)
        assertEquals(listOf(PARENT), receipt.values)
    }

    @Test
    fun throwingAcceptanceCallbackCannotFailAnAcceptedWorkflow() = runTest(dispatcher, timeout = 15.seconds) {
        val acceptedSessions = mutableListOf<String?>()
        val job = manager.executeAgentRequestStream("callback throws", projectRoot = WORKSPACE, targetSessionId = PARENT,
            onAcceptance = {
                acceptedSessions += it
                throw IllegalStateException("Observer failed")
            })
        val turn = starts.receive()
        assertTrue(job.isActive)
        assertEquals(listOf(PARENT), acceptedSessions)
        finish(turn)
        assertFalse(job.isCancelled)
        assertEquals("COMPLETED", request("callback throws").status)
        assertFalse(manager.agentStates.value[PARENT] is AgentUIState.Error)
        assertEquals(listOf(PARENT), acceptedSessions)
    }

    @Test
    fun throwingQueuedCallbackCannotUndoPublicationOrFailTheLaterWorkflow() = runTest(dispatcher, timeout = 15.seconds) {
        val current = startCurrent()
        val delivered = CompletableDeferred<Unit>()
        val acceptedSessions = mutableListOf<String?>()
        manager.enqueueAgentRequest("queued callback throws", projectRoot = WORKSPACE, targetSessionId = PARENT,
            onAcceptance = {
                acceptedSessions += it
                delivered.complete(Unit)
                throw IllegalStateException("Queued observer failed")
            })
        delivered.await()
        runCurrent()
        assertEquals(listOf("queued callback throws"), queue().map { it.request })
        assertEquals("QUEUED", request("queued callback throws").status)
        finish(current)
        val next = starts.receive()
        finish(next)
        assertEquals("COMPLETED", request("queued callback throws").status)
        assertEquals(listOf(PARENT), acceptedSessions)
        assertFalse(manager.agentStates.value[PARENT] is AgentUIState.Error)
    }

    @Test
    fun throwingSlashCallbackCannotPreventCommandDispatchOrDelegation() = runTest(dispatcher, timeout = 15.seconds) {
        val handler = fixture.installCommand("/throwing-observer")
        every { handler.execute(any(), any()) } answers {
            firstArg<SlashCommandContext>().initProject("after throwing observer")
        }
        val acceptedSessions = mutableListOf<String?>()
        val job = manager.executeAgentRequestStream("/throwing-observer", projectRoot = WORKSPACE, targetSessionId = PARENT,
            onAcceptance = {
                acceptedSessions += it
                throw IllegalStateException("Slash observer failed")
            })
        val turn = starts.receive()
        assertTrue(job.isActive)
        assertEquals(listOf(PARENT), acceptedSessions)
        finish(turn)
        job.join()
        assertFalse(job.isCancelled)
        assertEquals("COMPLETED", request("after throwing observer").status)
        assertEquals(listOf(PARENT), acceptedSessions)
        verify(exactly = 1) { handler.execute(any(), any()) }
    }

    @Test
    fun synchronousDispatchFailureReportsOneNullAndPreservesTheOriginalException() = runTest(dispatcher, timeout = 15.seconds) {
        val failure = IllegalStateException("Command lookup failed")
        every { fixture.commands.resolve("/broken") } throws failure
        val receipt = Receipt()
        val result = runCatching { enqueue("/broken", receipt) }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf<String?>(null), receipt.values)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun workflowFailureAfterAcceptanceCannotChangeSuccessIntoRejection() = runTest(dispatcher, timeout = 15.seconds) {
        val receipt = Receipt()
        val turn = startCurrent("accepted then failed", receipt)
        assertEquals(listOf(PARENT), receipt.values)
        finish(turn, AgentEvent.Failed("Workflow failed"))
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("FAILED", request("accepted then failed").status)
        assertTrue(manager.agentStates.value[PARENT] is AgentUIState.Error)
    }

    @Test
    fun stoppingAnAcceptedWorkflowCannotChangeSuccessIntoRejection() = runTest(dispatcher, timeout = 15.seconds) {
        val receipt = Receipt()
        val turn = startCurrent("accepted then stopped", receipt)
        assertEquals(listOf(PARENT), receipt.values)
        manager.stopAgentSession(PARENT)
        turn.job.join()
        runCurrent()
        assertEquals(listOf(PARENT), receipt.values)
        assertEquals("INTERRUPTED", request("accepted then stopped").status)
    }

    @Test
    fun nullCallbackParentRejectionKeepsThePostDecisionInputAtTheOriginalPublicationBoundary() = runTest(dispatcher, timeout = 15.seconds) {
        val diagnostic = QueueRejectionDiagnostic("new input after rejection").also { queueRejectionDiagnostic = it }
        val releaseRejectionEvent = CompletableDeferred<Unit>()
        val releaseOldWorkflow = CompletableDeferred<Unit>()
        val approval = PendingPlanApproval("input-plan-$PARENT", PARENT, "Plan", "Inspect the queue")
        every { fixture.workflow.executeEvents("current", any(), any()) } answers {
            val turn = Turn(firstArg(), secondArg())
            executions += turn.request
            flow {
                starts.send(turn)
                val decision = fixture.plans.awaitApproval(approval)
                assertFalse(decision.approved)
                releaseRejectionEvent.await()
                emit(AgentEvent.PlanRejected)
                releaseOldWorkflow.await()
            }
        }
        val current = startCurrent()
        fixture.plans.pendingPlan.first { it?.id == approval.id }
        manager.resolvePlanApproval(approval.id, approved = false)
        diagnostic.record(queueDiagnosticSnapshot("decision.resolved"))
        val gate = Gate().also { afterEnqueue = it }
        manager.enqueueAgentRequest(diagnostic.request, projectRoot = WORKSPACE, targetSessionId = PARENT)
        gate.entered.await()
        val accepted = request(diagnostic.request)
        assertEquals("QUEUED", accepted.status)
        releaseRejectionEvent.complete(Unit)
        diagnostic.rejectionCommitted.await()
        releaseOldWorkflow.complete(Unit)
        current.job.join()
        runCurrent()
        diagnostic.record(queueDiagnosticSnapshot("oldWorkflow.joined"))
        assertFalse(gate.release.isCompleted)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(accepted.id).status)
        gate.release.complete(Unit)
        runCurrent()
        val observedMemory = queue().map { it.request }
        val observedPending = ledger.requests.values.filter { it.sessionId == PARENT && it.status in setOf("QUEUED", "AWAITING_CONFIRMATION") }
            .sortedBy { it.queueOrder }.map { it.id to it.status }
        val observedExecutions = executions.toList()
        val observedNotifications = fixture.notifications.peek(PARENT).toList()
        diagnostic.record(queueDiagnosticSnapshot("gate.runCurrent"))
        requireNotNull(diagnostic.enqueueJob).join()
        diagnostic.record(queueDiagnosticSnapshot("enqueue.joined"))
        val pending = fixture.recoveryRepository.observePending(PARENT).first()
        val trace = diagnostic.events.joinToString("\n")
        println("NULL_CALLBACK_PARENT_REJECTION\n$trace")
        assertEquals(trace, listOf(diagnostic.request), observedMemory)
        assertEquals(trace, listOf(accepted.id to "AWAITING_CONFIRMATION"), observedPending)
        assertEquals(trace, listOf(diagnostic.request), queue().map { it.request })
        assertEquals(trace, listOf(accepted.id), pending.map { it.request.id })
        assertEquals(trace, "AWAITING_CONFIRMATION", ledger.requests.getValue(accepted.id).status)
        assertEquals(trace, listOf("current"), observedExecutions)
        assertEquals(trace, listOf("current"), executions)
        assertTrue(trace, observedNotifications.isEmpty())
        assertTrue(trace, fixture.notifications.peek(PARENT).isEmpty())
        assertNull(trace, fixture.jobs[PARENT])
    }

    private fun queueDiagnosticSnapshot(stage: String): String {
        fun state(name: String): Any? = runCatching {
            manager.javaClass.getDeclaredField(name).run {
                isAccessible = true
                get(manager)
            }
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
        fun limited(value: Any?): String = runCatching { value.toString().take(640) }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
        val job = queueRejectionDiagnostic?.enqueueJob
        return buildString {
            append(stage).append(" sid=").append(PARENT)
            append(" enqueueJob=").append(job?.let { "active=${it.isActive},completed=${it.isCompleted},cancelled=${it.isCancelled}" })
            listOf("acceptanceEpoch", "queueMutations", "queueMutationRevisions", "queueDrainFences", "deferredQueueDrains",
                "activeQueueDrainFences", "planRejectedSessions", "rejectedPlanRuns", "activeRecoveryRuns", "queuedSources",
                "stoppingSessions", "deletedSessionIds").forEach { append(' ').append(it).append('=').append(limited(state(it))) }
            append(" source=").append(fixture.executionModeHolder.currentMode()).append('/').append(fixture.executionModeHolder.modeSelectionRevision)
            append('/').append(fixture.dependencies.containerSettingsRepository.activeProfileSelectionRevision)
            append(" memory=").append(queue().map { it.id to it.request })
            append(" ledger=").append(ledger.requests.values.map { "${it.id}:${it.sessionId}:${it.generation}:${it.status}" })
            append(" runs=").append(ledger.runs.values.map { "${it.id}:${it.sessionId}:${it.status}" })
            append(" writes=").append(ledger.writes.takeLast(12))
            append(" state=").append(manager.agentStates.value[PARENT])
            append(" startupError=").append(manager.startupError.value)
            append(" events=").append(queueRejectionDiagnostic?.events?.size)
        }
    }

    private class QueueRejectionDiagnostic(val request: String) {
        val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val rejectionCommitted = CompletableDeferred<Unit>()
        var enqueueJob: Job? = null

        fun record(event: String) {
            events += event
        }
    }

    private suspend fun TestScope.assertCancelledCommittedEnqueueRemainsRecoverable(current: Turn?) {
        val gate = Gate().also { afterEnqueue = it }
        val receipt = Receipt()
        val input = "cancel after commit"
        if (current == null) execute(input, receipt) else enqueue(input, receipt)
        val submission = gate.entered.await()
        val committed = request(input)
        assertEquals("QUEUED", committed.status)
        assertTrue(receipt.values.isEmpty())
        assertTrue(queue().isEmpty())

        submission.cancelAndJoin()
        gate.release.complete(Unit)
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(committed.id).status)
        assertTrue(queue().isEmpty())
        if (current != null) {
            assertTrue(current.job.isActive)
            finish(current)
            runCurrent()
        }
        assertNull(fixture.jobs[PARENT])
        assertEquals(listOfNotNull(current?.request), executions)
        ledger.refreshPendingScopeRows()
        val bubble = fixture.viewModel.recoveryBubble.first { it.scope?.sessionId == PARENT }
        assertEquals(listOf(committed.id), bubble.continueTargets.map { it.requestId })
        assertNull(bubble.items.single().target.activeRunId)

        val next = Receipt()
        enqueue("next input", next)
        assertEquals(PARENT, next.first.await())
        val turn = starts.receive()
        assertEquals("next input", turn.request)
        finish(turn)
        runCurrent()
        assertEquals(listOfNotNull(current?.request, "next input"), executions)
        assertEquals("COMPLETED", request("next input").status)
        assertEquals("AWAITING_CONFIRMATION", ledger.requests.getValue(committed.id).status)
        assertTrue(ledger.runs.values.none { it.requestId == committed.id })
        assertEquals(listOf<String?>(null), receipt.values)
    }

    private fun enqueue(request: String, receipt: Receipt) {
        manager.enqueueAgentRequest(request, projectRoot = WORKSPACE, targetSessionId = PARENT, onAcceptance = receipt.callback)
    }

    private fun execute(request: String, receipt: Receipt): Job = manager.executeAgentRequestStream(
        request, projectRoot = WORKSPACE, targetSessionId = PARENT, onAcceptance = receipt.callback)

    private suspend fun startCurrent(request: String = "current", receipt: Receipt? = null): Turn {
        val job = manager.executeAgentRequestStream(request, projectRoot = WORKSPACE, targetSessionId = PARENT,
            onAcceptance = receipt?.callback)
        return starts.receive().also { it.job = job }
    }

    private suspend fun finish(turn: Turn, event: AgentEvent = AgentEvent.Completed) {
        val job = fixture.jobs.getValue(requireNotNull(turn.context.sessionId))
        turn.events.send(event)
        turn.events.close()
        job.join()
    }

    private fun useConditionalSlashPersistence(): List<AgentMessageEntity> {
        val rows = mutableListOf<AgentMessageEntity>()
        coEvery { fixture.messages.sessionExists(any()) } coAnswers { firstArg<String>() in fixture.sessionRows }
        coEvery { fixture.messages.getMessageById(any()) } coAnswers { rows.firstOrNull { it.id == firstArg<String>() } }
        coEvery { fixture.messages.insert(any()) } coAnswers {
            val message = firstArg<AgentMessageEntity>()
            rows += message
            persisted += message.content
        }
        val dao = object : AgentMessageDao by fixture.messages {
            override suspend fun insertMessageIfSessionExists(message: AgentMessageEntity) =
                super<AgentMessageDao>.insertMessageIfSessionExists(message)
        }
        val persistence = MessagePersistenceUseCase(dao, mockk<AgentDatabase>(relaxed = true))
        coEvery {
            fixture.persistence.persist(any(), MessageRole.USER, "/compress", id = any(),
                isContextExcluded = true, requireSession = true, recoveryRunId = null)
        } coAnswers {
            beforePersist?.awaitRelease()
            if (rejectPersist) throw IllegalStateException("Input persistence rejected")
            persistence.persist(firstArg(), MessageRole.USER, arg(2), id = arg(3), isContextExcluded = arg(17), requireSession = true)
            afterPersist?.awaitRelease()
        }
        return rows
    }

    private fun gateFinalSlashCapture(): Gate {
        val gate = Gate().also { finalCapture = it }
        val capture = ProjectMemoryCapture(fixture.projectIdentity) {
            if (persisted.isNotEmpty() && touched.isNotEmpty()) withContext(NonCancellable) { gate.awaitRelease() }
        }
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } returns capture
        return gate
    }

    private fun sourceRoundTrip() {
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        fixture.executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
    }

    private fun queue() = manager.queuedRequests.value[PARENT].orEmpty()

    private fun payload(request: RecoveryRequestEntity) = Json.decodeFromString<RecoveryRequestPayload>(request.payloadJson)

    private fun request(text: String) = ledger.requests.values.single { payload(it).request == text }

    private class Receipt {
        val values = mutableListOf<String?>()
        val first = CompletableDeferred<String?>()
        val callback: (String?) -> Unit = {
            values += it
            first.complete(it)
        }
    }

    private class Gate {
        val entered = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(requireNotNull(currentCoroutineContext()[Job]))
            release.await()
        }
    }

    private class Turn(val request: String, val context: AgentContext) {
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        lateinit var job: Job
    }

    companion object {
        private const val WORKSPACE = "/work"
    }
}
