package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.command.SlashCommandContext
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.subagent.SubAgentInteractionJournal
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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
class AgentRunAdmissionConcurrencyTest {
    private val dispatcher = StandardTestDispatcher()
    private val starts = Channel<Turn>(Channel.UNLIMITED)
    private val running = AtomicInteger()
    private val maximumRunning = AtomicInteger()
    private val executions = ConcurrentLinkedQueue<String>()
    private val settledRuns = ConcurrentLinkedQueue<String>()
    private val gates = mutableListOf<CompletableDeferred<Unit>>()
    private lateinit var database: AgentDatabase
    private lateinit var repository: RecoveryRepository
    private lateinit var notifications: AgentNotificationCenter
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private var beforeTerminalCommit: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
    private var beforeStopAllHold: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
    private val manager get() = fixture.manager
    private val dao get() = database.agentRecoveryDao()
    private var afterPendingClaim: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null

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
            override suspend fun claimPendingRecovery(scope: RecoveryScope, target: PendingRecoveryTarget, environment: String,
                unknownToolsVerified: Boolean, runId: String, ownerFence: String, now: Long) =
                storage.claimPendingRecovery(scope, target, environment, unknownToolsVerified, runId, ownerFence, now).also {
                    if (it != null) afterPendingClaim?.let { (entered, release) ->
                        entered.complete(Unit)
                        release.await()
                    }
                }

            override suspend fun holdRecoverySession(sessionId: String, reason: String, now: Long): Boolean {
                if (sessionId == PARENT && reason == "USER_STOPPED") beforeStopAllHold?.let { (entered, release) ->
                    entered.complete(Unit)
                    release.await()
                }
                return storage.holdRecoverySession(sessionId, reason, now)
            }

            override suspend fun finishRecoveryRun(runId: String, ownerFence: String, status: String, holdReason: String?, now: Long): Boolean {
                beforeTerminalCommit?.let { (entered, release) ->
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                return storage.finishRecoveryRun(runId, ownerFence, status, holdReason, now).also {
                    if (it) settledRuns += runId
                }
            }
        })
        notifications = AgentNotificationCenter(database.agentNotificationDao())
        val persistence = MessagePersistenceUseCase(database.agentMessageDao(), database, repository)
        fixture = SubAgentViewModelQueueFixture(context, recovery = repository, runtimeContext = dispatcher,
            dependencyOverrides = { original ->
                spyk(original).also {
                    every { it.agentMessageDao } returns database.agentMessageDao()
                    every { it.chatSessionDao } returns database.chatSessionDao()
                    every { it.todoItemDao } returns database.todoItemDao()
                    every { it.messagePersistenceUseCase } returns persistence
                    every { it.agentNotificationCenter } returns notifications
                }
            }, configureBeforeStart = {
                coEvery { sessions.initColdStartCleanup() } coAnswers { repository.initialize() }
                coEvery { sessions.getSessionById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
                coEvery { sessions.getFirstSessionOfWorkspace("/work") } coAnswers { database.chatSessionDao().getById(PARENT) }
            })
        database.chatSessionDao().upsertAll(fixture.sessionRows.values.toList())
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val context = secondArg<AgentContext>()
            val turn = Turn(firstArg(), context, fixture.jobs.getValue(requireNotNull(context.sessionId)))
            executions += turn.request
            flow {
                val active = running.incrementAndGet()
                maximumRunning.updateAndGet { maxOf(it, active) }
                try {
                    starts.send(turn)
                    for (event in turn.events) emit(event)
                } finally {
                    running.decrementAndGet()
                }
            }
        }
        manager.start()
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() = runTest(dispatcher, timeout = 20.seconds) {
        try {
            gates.forEach { it.complete(Unit) }
            if (::fixture.isInitialized) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
            dispatcher.scheduler.runCurrent()
            if (::database.isInitialized) database.close()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun simultaneousEnqueueKeepsOneOwnerAndEveryDurableRequestRunsExactlyOnce() = runTest(dispatcher, timeout = 30.seconds) {
        val registrationEntered = gate()
        val releaseRegistration = gate()
        var holdFirstCapture = true
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
            if (holdFirstCapture) {
                holdFirstCapture = false
                registrationEntered.complete(Unit)
                releaseRegistration.await()
            }
            fixture.projectCapture
        }
        val receipts = (0 until 8).associate { "request-$it" to Receipt() }
        together(receipts.keys.toList()) { request -> enqueue(request, receipts.getValue(request)) }
        registrationEntered.await()
        runCurrent()
        assertTrue(dao.requestsForSession(PARENT).isEmpty())
        assertTrue(receipts.values.all { it.values.isEmpty() })
        releaseRegistration.complete(Unit)
        val first = starts.receive()
        receipts.values.forEach { assertEquals(PARENT, it.first.await()) }
        assertEquals(7, queue().size)
        assertEquals(8, dao.requestsForSession(PARENT).size)
        assertEquals(1, maximumRunning.get())
        var next = first
        repeat(8) { index ->
            finish(next)
            if (index < 7) next = starts.receive()
        }
        runCurrent()
        assertEquals(receipts.keys, executions.toSet())
        assertEquals(8, executions.size)
        assertTrue(queue().isEmpty())
        assertEquals(8, dao.requestsForSession(PARENT).count { it.status == "COMPLETED" })
        assertEquals(1, maximumRunning.get())
        receipts.values.forEach { assertEquals(listOf(PARENT), it.values) }
    }

    @Test
    fun simultaneousCommandAndRunAdmitOnlyOneAndSettleBothReceiptsOnce() = runTest(dispatcher, timeout = 20.seconds) {
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().initProject("delegated") }
        val receipts = mapOf("normal" to Receipt(), "/init" to Receipt())
        val jobs = ConcurrentLinkedQueue<Job>()
        together(receipts.keys.toList()) { request ->
            jobs += execute(request, receipts.getValue(request))
        }
        val turn = starts.receive()
        assertTrue(turn.request in setOf("normal", "delegated"))
        assertEquals(1, jobs.count { it.isCancelled })
        assertEquals(1, receipts.values.count { it.first.await() == PARENT })
        assertEquals(1, receipts.values.count { it.values == listOf<String?>(null) })
        assertTrue(queue().isEmpty())
        finish(turn)
        jobs.forEach { it.join() }
        runCurrent()
        assertEquals(1, executions.size)
        assertEquals(1, maximumRunning.get())
        assertTrue(receipts.values.all { it.values.size == 1 })
        verify(exactly = if (turn.request == "delegated") 1 else 0) { handler.execute(any(), any()) }
    }

    @Test
    fun notificationAndQueuedRequestCompeteWithoutDroppingOrDuplicatingEither() = runTest(dispatcher, timeout = 20.seconds) {
        val current = execute("current", Receipt())
        val first = starts.receive()
        val queued = Receipt()
        enqueue("queued", queued)
        assertEquals(PARENT, queued.first.await())
        val seq = notifications.enqueue(PARENT, notification())
        finish(first)
        current.join()
        val next = starts.receive()
        assertTrue(next.request == "queued" || repository.payload(requireNotNull(repository.run(requireNotNull(next.context.recoveryRunId))).requestId)?.notificationSeqs == listOf(seq))
        assertEquals(1, maximumRunning.get())
        if (next.request == "queued") {
            notifications.ack(PARENT, listOf(seq))
            finish(next)
        } else {
            assertTrue(notifications.peek(PARENT).isEmpty())
            assertEquals(listOf("queued"), queue().map { it.request })
            finish(next)
            val last = starts.receive()
            assertEquals("queued", last.request)
            finish(last)
        }
        runCurrent()
        assertTrue(notifications.peek(PARENT).isEmpty())
        assertTrue(queue().isEmpty())
        assertEquals(1, executions.count { it == "queued" })
        assertEquals(listOf(PARENT), queued.values)
        assertTrue(dao.requestsForSession(PARENT).all { it.status == "COMPLETED" })
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun notificationAlreadyDeliveredWhileItsStartupWaitsDoesNotCreateAnotherRun() = runTest(dispatcher, timeout = 20.seconds) {
        val seq = notifications.enqueue(PARENT, notification())
        val entered = gate()
        val release = gate()
        coEvery { fixture.sessions.getSessionById(PARENT) } coAnswers {
            entered.complete(Unit)
            release.await()
            database.chatSessionDao().getById(PARENT)
        }
        val receipt = Receipt()
        val dispatch = manager.executeAgentRequestStream("notification", projectRoot = "/work", targetSessionId = PARENT,
            notificationSeqs = listOf(seq), onAcceptance = receipt.callback)
        entered.await()
        notifications.ack(PARENT, listOf(seq))
        release.complete(Unit)
        dispatch.join()
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(executions.isEmpty())
        assertTrue(dao.requestsForSession(PARENT).isEmpty())
        assertFalse(manager.isSessionRunning(PARENT))
        val after = execute("after notification", Receipt())
        finish(starts.receive())
        after.join()
        assertEquals(listOf("after notification"), executions.toList())
    }

    @Test
    fun recoveryPreparationReservesBeforeClaimAndHandsItsRunToTheWorkflow() = runTest(dispatcher, timeout = 25.seconds) {
        val request = repository.enqueue(PARENT, RecoveryRequestPayload("recovered", "/work"), environment())
        assertTrue(repository.awaitConfirmation(request.id))
        val target = repository.observePending(PARENT).first().single().pendingTarget()
        val entered = gate()
        val release = gate()
        var prepare = true
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
            if (prepare) { entered.complete(Unit); release.await() }
            fixture.projectCapture
        }
        manager.continueRecovery(RecoveryScope(PARENT, "/work", 0), listOf(target))
        val rejected = Receipt()
        val normal = execute("normal", rejected)
        normal.join()
        entered.await()
        assertEquals(listOf<String?>(null), rejected.values)
        assertTrue(dao.runsForRequest(request.id).isEmpty())
        val queued = Receipt()
        enqueue("after recovery", queued)
        prepare = false
        release.complete(Unit)
        val recovered = starts.receive()
        assertEquals("recovered", recovered.request)
        assertEquals(request.id, repository.run(requireNotNull(recovered.context.recoveryRunId))?.requestId)
        assertEquals(PARENT, queued.first.await())
        assertEquals(listOf("after recovery"), queue().map { it.request })
        finish(recovered)
        val next = starts.receive()
        assertEquals("after recovery", next.request)
        finish(next)
        runCurrent()
        assertEquals(1, dao.runsForRequest(request.id).size)
        assertEquals("COMPLETED", repository.request(request.id)?.status?.name)
        assertEquals(listOf(PARENT), queued.values)
        assertEquals(1, settledRuns.count { it == recovered.context.recoveryRunId })
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun normalOwnerPreventsRecoveryClaimUntilTheUserRequestsItAgain() = runTest(dispatcher, timeout = 20.seconds) {
        val request = repository.enqueue(PARENT, RecoveryRequestPayload("recovery later", "/work"), environment())
        assertTrue(repository.awaitConfirmation(request.id))
        val target = repository.observePending(PARENT).first().single().pendingTarget()
        val normal = execute("normal first", Receipt())
        manager.continueRecovery(RecoveryScope(PARENT, "/work", 0), listOf(target))
        val turn = starts.receive()
        assertEquals("normal first", turn.request)
        assertTrue(dao.runsForRequest(request.id).isEmpty())
        finish(turn)
        normal.join()
        manager.continueRecovery(RecoveryScope(PARENT, "/work", 0), listOf(target))
        val recovery = starts.receive()
        assertEquals("recovery later", recovery.request)
        finish(recovery)
        assertEquals(1, dao.runsForRequest(request.id).size)
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun cancelledOwnerKeepsTheSlotUntilNonCancellableTerminalCommitEnds() = runTest(dispatcher, timeout = 25.seconds) {
        val first = execute("first", Receipt())
        val turn = starts.receive()
        val entered = gate()
        val release = gate()
        beforeTerminalCommit = entered to release
        first.cancel()
        entered.await()
        assertFalse(first.isActive)
        assertFalse(first.isCompleted)
        val rejected = Receipt()
        execute("replacement", rejected).join()
        val queued = Receipt()
        enqueue("after audit", queued)
        assertEquals(PARENT, queued.first.await())
        assertEquals(listOf<String?>(null), rejected.values)
        assertSame(first, fixture.jobs[PARENT])
        assertEquals(listOf("after audit"), queue().map { it.request })
        beforeTerminalCommit = null
        release.complete(Unit)
        first.join()
        val successor = starts.receive()
        assertNotSame(turn.owner, successor.owner)
        assertSame(successor.owner, fixture.jobs[PARENT])
        val tail = Receipt()
        enqueue("tail", tail)
        assertEquals(PARENT, tail.first.await())
        runCurrent()
        assertSame(successor.owner, fixture.jobs[PARENT])
        assertEquals(listOf("tail"), queue().map { it.request })
        finish(successor)
        finish(starts.receive())
        runCurrent()
        assertEquals(listOf("first", "after audit", "tail"), executions.toList())
        assertEquals(1, settledRuns.count { it == turn.context.recoveryRunId })
        assertEquals(listOf(PARENT), queued.values)
        assertEquals(listOf(PARENT), tail.values)
    }

    @Test
    fun completedRunStillRejectsAdmissionWhileItsSeparateStopAuditIsPending() = runTest(dispatcher, timeout = 25.seconds) {
        val first = execute("first", Receipt())
        val turn = starts.receive()
        val auditEntered = gate()
        val releaseAudit = gate()
        var holdAudit = true
        coEvery { fixture.sessions.getSessionById(PARENT) } coAnswers {
            if (holdAudit) {
                auditEntered.complete(Unit)
                releaseAudit.await()
            }
            database.chatSessionDao().getById(PARENT)
        }
        manager.stopAgentSession(PARENT)
        auditEntered.await()
        first.join()
        assertTrue(first.isCompleted)
        assertTrue(PARENT in fixture.stopping)
        val rejected = Receipt()
        execute("during stop audit", rejected).join()
        assertEquals(listOf<String?>(null), rejected.values)
        assertNull(fixture.jobs[PARENT])
        val queued = Receipt()
        enqueue("after stop audit", queued)
        holdAudit = false
        releaseAudit.complete(Unit)
        assertEquals(PARENT, queued.first.await())
        val successor = starts.receive()
        assertEquals("after stop audit", successor.request)
        assertNotSame(turn.owner, successor.owner)
        assertFalse(PARENT in fixture.stopping)
        finish(successor)
        runCurrent()
        assertEquals(listOf("first", "after stop audit"), executions.toList())
        assertEquals(listOf(PARENT), queued.values)
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun stopAllKeepsAdmissionClosedUntilItsPersistentHoldAndNotificationAuditEnds() = runTest(dispatcher, timeout = 25.seconds) {
        val first = execute("first", Receipt())
        starts.receive()
        val entered = gate()
        val release = gate()
        beforeStopAllHold = entered to release
        manager.stopAllAgents()
        entered.await()
        first.join()
        assertTrue(first.isCompleted)
        val rejected = Receipt()
        execute("during stop all", rejected).join()
        assertEquals(listOf<String?>(null), rejected.values)
        assertNull(fixture.jobs[PARENT])
        val queued = Receipt()
        enqueue("after stop all", queued)
        runCurrent()
        assertTrue(queued.values.isEmpty())
        beforeStopAllHold = null
        release.complete(Unit)
        assertEquals(PARENT, queued.first.await())
        val next = starts.receive()
        assertEquals("after stop all", next.request)
        finish(next)
        assertEquals(listOf("first", "after stop all"), executions.toList())
        assertEquals(listOf(PARENT), queued.values)
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun manuallyEnteredDelegatingCommandClearsRejectedPlanWithoutRunningOlderInput() = runTest(dispatcher, timeout = 20.seconds) {
        val earlier = repository.enqueue(PARENT, RecoveryRequestPayload("earlier input", "/work"), environment())
        assertTrue(repository.holdSession(PARENT, "PLAN_REJECTED"))
        assertEquals("PLAN_REJECTED", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().initProject("delegated input") }

        val command = execute("/init", Receipt())
        val delegated = starts.receive()
        assertEquals("delegated input", delegated.request)
        assertNull(dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        val run = checkNotNull(dao.runRow(requireNotNull(delegated.context.recoveryRunId)))
        assertTrue(run.requestId != earlier.id)
        finish(delegated)
        command.join()
        assertEquals("COMPLETED", dao.requestRow(run.requestId)?.status)
        assertEquals("AWAITING_CONFIRMATION", dao.requestRow(earlier.id)?.status)
        assertTrue(dao.runsForRequest(earlier.id).isEmpty())
        assertEquals(listOf("delegated input"), executions.toList())
        verify(exactly = 1) { handler.execute(any(), any()) }
    }

    @Test
    fun onlyTypedNotificationTextClearsPlanHoldNotAutomaticOrBoundDelivery() = runTest(dispatcher, timeout = 25.seconds) {
        assertTrue(repository.holdSession(PARENT, "PLAN_REJECTED"))
        val seq = notifications.enqueue(PARENT, notification())
        assertTrue(seq > 0)
        val text = AgentNotificationFormatter.buildMessage(notifications.peek(PARENT))
        assertTrue(text.startsWith(BACKGROUND_NOTIFICATION_PREFIX))
        val automatic = Receipt()
        val autoJob = manager.executeAgentRequestStream("automatic", projectRoot = "/work", targetSessionId = PARENT,
            isAutoTrigger = true, onAcceptance = automatic.callback)
        assertNull(automatic.first.await())
        autoJob.join()
        assertEquals("PLAN_REJECTED", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        val bound = Receipt()
        val boundJob = manager.executeAgentRequestStream(text, projectRoot = "/work", targetSessionId = PARENT,
            notificationSeqs = listOf(seq), onAcceptance = bound.callback)
        assertNull(bound.first.await())
        boundJob.join()
        assertEquals("PLAN_REJECTED", dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        val pending = repository.observePending(PARENT).first()
        assertEquals(listOf("automatic", text), pending.map { it.payload.request })
        assertTrue(pending.first().payload.isAutoTrigger)
        assertEquals(RecoveryOrigin.NOTIFICATION, pending.last().payload.origin)
        assertEquals(listOf(seq), pending.last().payload.notificationSeqs)
        assertTrue(pending.all { it.run == null })
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }

        val typed = Receipt()
        val userJob = execute(text, typed)
        assertEquals(PARENT, typed.first.await())
        val turn = starts.receive()
        assertEquals(text, turn.request)
        assertNull(dao.sessionGate(PARENT)?.autoDispatchBlockedReason)
        val run = checkNotNull(dao.runRow(requireNotNull(turn.context.recoveryRunId)))
        assertEquals(RecoveryOrigin.USER, repository.payload(run.requestId)?.origin)
        finish(turn)
        userJob.join()
        assertEquals("COMPLETED", dao.requestRow(run.requestId)?.status)
        assertEquals(listOf(text), executions.toList())
        assertEquals(pending.map { it.request.id }, repository.observePending(PARENT).first().map { it.request.id })
        assertEquals(listOf(seq), notifications.peek(PARENT).map { it.seq })
    }

    @Test
    fun recoveryCommandDelegatesOneRunAndStopWaitsForItsTerminalOwner() = runTest(dispatcher, timeout = 25.seconds) {
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().initProject("recovery delegate") }
        val request = repository.enqueue(PARENT, RecoveryRequestPayload("/init", "/work"), environment())
        assertTrue(repository.awaitConfirmation(request.id))
        val target = repository.observePending(PARENT).first().single().pendingTarget()
        manager.continueRecovery(RecoveryScope(PARENT, "/work", 0), listOf(target))
        val delegated = starts.receive()
        assertEquals("recovery delegate", delegated.request)
        assertEquals(request.id, repository.run(requireNotNull(delegated.context.recoveryRunId))?.requestId)
        assertTrue(PARENT in manager.runningCommandSessions.value)
        val rejected = Receipt()
        execute("intruder", rejected).join()
        assertEquals(listOf<String?>(null), rejected.values)
        val entered = gate()
        val release = gate()
        beforeTerminalCommit = entered to release
        manager.stopAgentSession(PARENT)
        entered.await()
        assertFalse(delegated.owner.isCompleted)
        assertTrue(PARENT in manager.runningCommandSessions.value)
        beforeTerminalCommit = null
        release.complete(Unit)
        delegated.owner.join()
        manager.runningCommandSessions.first { PARENT !in it }
        runCurrent()
        assertEquals("INTERRUPTED", repository.request(request.id)?.status?.name)
        assertEquals(1, dao.runsForRequest(request.id).size)
        assertEquals(1, settledRuns.count { it == delegated.context.recoveryRunId })
        verify(exactly = 1) { handler.execute(any(), any()) }
        assertEquals(listOf("recovery delegate"), executions.toList())
    }

    @Test
    fun usageAndGoalPauseDuringDelegationDoNotReplaceOrReleaseTheCommandOwner() = runTest(dispatcher, timeout = 25.seconds) {
        val row = requireNotNull(database.chatSessionDao().getById(PARENT))
        database.chatSessionDao().upsertAll(listOf(row.copy(goal = "inspect", goalStatus = "PAUSED")))
        val handler = fixture.installCommand("/init")
        every { handler.execute(any(), any()) } answers { firstArg<SlashCommandContext>().initProject("delegated") }
        val accepted = Receipt()
        val command = execute("/init", accepted)
        val delegated = starts.receive()
        manager.showUsage(PARENT, "/work").join()
        manager.setGoalPaused(PARENT, true).join()
        manager.setSessionGoal(PARENT, "").join()
        assertSame(delegated.owner, fixture.jobs[PARENT])
        assertTrue(command.isActive)
        assertTrue(PARENT in manager.runningCommandSessions.value)
        val rejected = Receipt()
        execute("intruder", rejected).join()
        assertEquals(listOf<String?>(null), rejected.values)
        val queued = Receipt()
        enqueue("after command", queued)
        assertEquals(PARENT, queued.first.await())
        assertEquals(listOf("after command"), queue().map { it.request })
        finish(delegated)
        command.join()
        val next = starts.receive()
        assertEquals("after command", next.request)
        finish(next)
        assertEquals(listOf(PARENT), accepted.values)
        assertEquals(listOf(PARENT), queued.values)
        verify(exactly = 1) { handler.execute(any(), any()) }
        assertEquals(listOf("delegated", "after command"), executions.toList())
        assertEquals(1, maximumRunning.get())
    }

    @Test
    fun unstartedCancellationAndEarlyReturnReleaseOnlyTheirOwnSlots() = runTest(dispatcher, timeout = 20.seconds) {
        val cancelled = Receipt()
        val first = execute("not started", cancelled)
        first.cancel()
        first.join()
        val handler = fixture.installCommand("/not-started")
        val commandReceipt = Receipt()
        val command = execute("/not-started", commandReceipt)
        command.cancel()
        command.join()
        assertFalse(PARENT in manager.runningCommandSessions.value)
        val missing = Receipt()
        manager.executeAgentRequestStream("missing", projectRoot = "/work", targetSessionId = "missing", onAcceptance = missing.callback).join()
        assertFalse(manager.isSessionRunning("missing"))
        val after = execute("after cleanup", Receipt())
        val turn = starts.receive()
        assertSame(after, fixture.jobs[PARENT])
        runCurrent()
        assertSame(after, fixture.jobs[PARENT])
        finish(turn)
        assertEquals(listOf<String?>(null), cancelled.values)
        assertEquals(listOf<String?>(null), commandReceipt.values)
        assertEquals(listOf<String?>(null), missing.values)
        assertEquals(listOf("after cleanup"), executions.toList())
        verify(exactly = 0) { handler.execute(any(), any()) }
    }

    @Test
    fun automaticGoalAndSpawnCannotReplaceExistingSessionOwners() = runTest(dispatcher, timeout = 20.seconds) {
        val parent = execute("parent", Receipt())
        val parentTurn = starts.receive()
        val goal = Receipt()
        manager.executeAgentRequestStream("goal continuation", projectRoot = "/work", targetSessionId = PARENT,
            isAutoTrigger = true, persistUserMessage = false, onAcceptance = goal.callback).join()
        val childReceipt = Receipt()
        val child = manager.executeAgentRequestStream("child", projectRoot = "/work", targetSessionId = CHILD, onAcceptance = childReceipt.callback)
        val childTurn = starts.receive()
        fixture.events.emit(SubAgentEvent(CHILD, PARENT, SubAgentEventType.SPAWNED, "duplicate child",
            generation = 0, parentGeneration = 0))
        runCurrent()
        assertSame(parent, fixture.jobs[PARENT])
        assertSame(child, fixture.jobs[CHILD])
        assertEquals(listOf<String?>(null), goal.values)
        assertEquals(setOf("parent", "child"), executions.toSet())
        finish(parentTurn)
        finish(childTurn)
        assertEquals(listOf(CHILD), childReceipt.values)
    }

    @Test
    fun parentStopDuringCommittedRecoveryClaimCannotHandOffToWorkflow() = runTest(dispatcher, timeout = 20.seconds) {
        useRoomJournal()
        val request = repository.enqueue(CHILD, RecoveryRequestPayload("retry", "/work"), environment())
        assertTrue(repository.awaitConfirmation(request.id))
        val scope = RecoveryScope(PARENT, "/work", request.generation)
        val target = repository.observePending(scope).first().single().pendingTarget()
        val committed = gate()
        val release = gate()
        afterPendingClaim = committed to release
        manager.continueRecovery(scope, listOf(target))
        committed.await()
        val runId = requireNotNull(dao.requestRow(request.id)?.activeRunId)
        val stop = SubAgentEvent(CHILD, PARENT, SubAgentEventType.STOPPED, origin = "PARENT")
        fixture.events.emit(stop)
        assertEquals(runId, database.subAgentInteractionDao().getById(stop.eventId)?.runId)
        release.complete(Unit)
        manager.recoveryBusySessions.first { CHILD !in it }
        manager.stoppingSessions.first { CHILD !in it }
        assertEquals("ABANDONED", dao.runRow(runId)?.status)
        assertTrue(RecoveryRepository(database).observePending(scope).first().isEmpty())
        assertNoParentDelivery()
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun stopAllWhileReadingSpawnDoesNotStartTheReleasedAdmission() = runTest(dispatcher, timeout = 20.seconds) {
        val reading = gate()
        val release = gate()
        val resumed = gate()
        coEvery { fixture.sessions.getSessionById(CHILD) } coAnswers {
            val row = database.chatSessionDao().getById(CHILD)
            if (reading.complete(Unit)) {
                release.await()
                resumed.complete(Unit)
            }
            row
        }
        assertTrue(fixture.events.tryReserveSlots(1))
        fixture.events.emit(SubAgentEvent(CHILD, PARENT, SubAgentEventType.SPAWNED, "interrupted before admission"))
        reading.await()
        assertTrue(CHILD in fixture.events.activeSubSessionIds.value)
        manager.stopAllAgents()
        runCurrent()
        assertEquals(0, fixture.events.activeCount)
        release.complete(Unit)
        resumed.await()
        runCurrent()
        assertFalse(manager.isSessionRunning(CHILD))
        assertTrue(dao.requestsForSession(CHILD).isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun parentStopWithoutRunIdAbandonsChildAndLateStopCannotCancelItsSuccessor() = runTest(dispatcher, timeout = 25.seconds) {
        useRoomJournal()
        val child = manager.executeAgentRequestStream("first child", projectRoot = "/work", targetSessionId = CHILD)
        val first = starts.receive()
        assertSame(child, first.owner)
        val oldRunId = requireNotNull(first.context.recoveryRunId)
        val stop = SubAgentEvent(CHILD, PARENT, SubAgentEventType.STOPPED, origin = "PARENT")
        fixture.events.emit(stop)
        assertParentStoppedChild(child, oldRunId)

        val successor = manager.executeAgentRequestStream("next child", projectRoot = "/work", targetSessionId = CHILD)
        val next = starts.receive()
        assertSame(successor, next.owner)
        assertEquals("next child", next.request)
        val newRunId = requireNotNull(next.context.recoveryRunId)
        assertTrue(oldRunId != newRunId)
        val late = SubAgentEvent(CHILD, PARENT, SubAgentEventType.STOPPED, origin = "PARENT", runId = oldRunId)
        for (event in listOf(stop, late)) {
            fixture.events.emit(event)
            runCurrent()
            assertSame(successor, fixture.jobs[CHILD])
            assertTrue(successor.isActive)
            assertTrue(CHILD in fixture.events.activeSubSessionIds.value)
            assertEquals("RUNNING", dao.runRow(newRunId)?.status)
            assertNoParentDelivery()
        }
        val recorded = database.subAgentInteractionDao().getAllOnce().single { it.kind == "STOPPED" }
        assertEquals(stop.eventId, recorded.id)
        assertEquals(oldRunId, recorded.runId)
        finish(next)
        assertEquals("COMPLETED", dao.runRow(newRunId)?.status)
        val afterCompletion = SubAgentEvent(CHILD, PARENT, SubAgentEventType.STOPPED, origin = "PARENT")
        fixture.events.emit(afterCompletion)
        assertNull(database.subAgentInteractionDao().getById(afterCompletion.eventId))
        val terminal = database.subAgentInteractionDao().getAllOnce().filter { it.runId == newRunId && it.kind != "STARTED" }
        assertEquals(listOf("COMPLETED"), terminal.map { it.kind })
    }

    @Test
    fun delayedParentStopDoesNotInvalidateTheNextChildSubmission() = runTest(dispatcher, timeout = 25.seconds) {
        useRoomJournal()
        val child = manager.executeAgentRequestStream("first", projectRoot = "/work", targetSessionId = CHILD)
        val first = starts.receive()
        val readingStop = gate()
        val deliverStop = gate()
        coEvery { fixture.sessions.getSessionById(CHILD) } coAnswers {
            if (readingStop.complete(Unit)) deliverStop.await()
            database.chatSessionDao().getById(CHILD)
        }
        fixture.events.emit(SubAgentEvent(CHILD, PARENT, SubAgentEventType.STOPPED, origin = "PARENT"))
        readingStop.await()
        val saving = gate()
        val save = gate()
        coEvery { fixture.projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
            if (saving.complete(Unit)) save.await()
            fixture.projectCapture
        }
        val next = Receipt()
        manager.enqueueAgentRequest("after stop", projectRoot = "/work", targetSessionId = CHILD, onAcceptance = next.callback)
        saving.await()
        deliverStop.complete(Unit)
        child.join()
        manager.stoppingSessions.first { CHILD !in it }
        assertEquals("ABANDONED", dao.runRow(requireNotNull(first.context.recoveryRunId))?.status)
        save.complete(Unit)
        assertEquals(CHILD, next.first.await())
        val turn = starts.receive()
        assertEquals("after stop", turn.request)
        finish(turn)
        assertEquals(listOf("first", "after stop"), executions.filter { it == "first" || it == "after stop" })
        assertEquals(listOf("ABANDONED", "COMPLETED"), dao.requestsForSession(CHILD).map { it.status })
    }

    @Test
    fun parentCardStopRecordsOnlyTheOwnedChildStopWithoutNotifyingParent() = runTest(dispatcher, timeout = 25.seconds) {
        useRoomJournal()
        val vm = fixture.viewModel
        vm.selectSession(PARENT)
        val child = manager.executeAgentRequestStream("child from card", projectRoot = "/work", targetSessionId = CHILD)
        val turn = starts.receive()
        assertSame(child, turn.owner)
        val runId = requireNotNull(turn.context.recoveryRunId)
        vm.stopOwnedSubAgent(PARENT, CHILD)
        assertParentStoppedChild(child, runId)
        val entries = database.subAgentInteractionDao().getAllOnce()
        assertEquals(listOf("STARTED", "STOPPED"), entries.map { it.kind })
        assertEquals("PARENT", entries.last().origin)
        assertEquals(runId, entries.last().runId)
        assertEquals(PARENT, vm.currentSessionId.value)
    }

    @Test
    fun parentStopBeforeStartedAbandonsTheClaimWithoutRunningTheWorkflow() = runTest(dispatcher, timeout = 25.seconds) {
        useRoomJournal()
        val vm = fixture.viewModel
        vm.setWorkspace("/work")
        runCurrent()
        vm.selectSession(PARENT)
        assertTrue(fixture.events.tryReserveSlots(SubAgentEventBus.MAX_RUNNING))
        try {
            assertTrue(vm.sendSubAgentInstruction(PARENT, CHILD, "waiting for slot").sent)
            manager.subAgentWaitingSlots.first { CHILD in it }
            val child = fixture.jobs.getValue(CHILD)
            val request = dao.requestsForSession(CHILD).single()
            assertEquals("RUNNING", request.status)
            val runId = requireNotNull(request.activeRunId)
            val instruction = database.subAgentInteractionDao().getAllOnce().single()
            assertEquals("MESSAGE_FROM_PARENT", instruction.kind)
            assertEquals("USER", instruction.origin)
            assertEquals(instruction.id, repository.payload(request.id)?.subAgentInstructionId)
            vm.stopOwnedSubAgent(PARENT, CHILD)
            assertParentStoppedChild(child, runId)
            assertFalse(CHILD in manager.subAgentWaitingSlots.value)
            assertNull(dao.messageRow(request.inputMessageId))
            val entries = database.subAgentInteractionDao().getAllOnce()
            assertEquals(3, entries.size)
            val cancellation = entries.single { it.kind == "INSTRUCTION_CANCELLED" }
            assertEquals(instruction.id, cancellation.instructionId)
            assertEquals("SYSTEM", cancellation.origin)
            assertEquals(PARENT, cancellation.parentSessionId)
            assertEquals(CHILD, cancellation.subSessionId)
            assertTrue(cancellation.timestamp > instruction.timestamp)
            val stop = entries.single { it.kind == "STOPPED" }
            assertEquals("STOPPED", stop.kind)
            assertEquals("PARENT", stop.origin)
            assertEquals(runId, stop.runId)
            verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        } finally {
            fixture.events.releaseSlots(SubAgentEventBus.MAX_RUNNING)
        }
    }

    @Test
    fun resolvingANewEmptySessionRegistersItsOwnerBeforeAnyCompetitorCanRun() = runTest(dispatcher, timeout = 20.seconds) {
        val created = fixture.sessionRows.getValue(PARENT).copy(id = "created")
        coEvery { fixture.sessions.getFirstSessionOfWorkspace("/work") } coAnswers { database.chatSessionDao().getById("created") }
        every { fixture.sessions.newSessionEntity("/work", any(), any(), any()) } returns created
        coEvery { fixture.sessions.upsertSession(any()) } coAnswers {
            database.chatSessionDao().upsertAll(listOf(firstArg<ChatSessionEntity>()))
        }
        val accepted = Receipt()
        val first = manager.executeAgentRequestStream("new session", projectRoot = "/work", targetSessionId = null, onAcceptance = accepted.callback)
        val turn = starts.receive()
        assertEquals("created", accepted.first.await())
        val rejected = Receipt()
        manager.executeAgentRequestStream("competing", projectRoot = "/work", targetSessionId = "created", onAcceptance = rejected.callback).join()
        assertSame(first, fixture.jobs["created"])
        assertEquals(listOf<String?>(null), rejected.values)
        val queued = Receipt()
        manager.enqueueAgentRequest("queued new session", projectRoot = "/work", targetSessionId = null, onAcceptance = queued.callback)
        assertEquals("created", queued.first.await())
        assertEquals(listOf("queued new session"), manager.queuedRequests.value["created"].orEmpty().map { it.request })
        finish(turn)
        val next = starts.receive()
        assertEquals("queued new session", next.request)
        finish(next)
        assertEquals(listOf("created"), accepted.values)
        assertEquals(listOf("created"), queued.values)
        assertEquals(listOf("new session", "queued new session"), executions.toList())
        assertEquals(2, dao.requestsForSession("created").size)
    }

    @Test
    fun unresolvedEnqueueCannotRecaptureAdmissionAfterStopAllDuringSessionLookup() = runTest(dispatcher, timeout = 20.seconds) {
        val lookupEntered = gate()
        val releaseLookup = gate()
        coEvery { fixture.sessions.getFirstSessionOfWorkspace("/work") } coAnswers {
            lookupEntered.complete(Unit)
            releaseLookup.await()
            database.chatSessionDao().getById(PARENT)
        }
        val receipt = Receipt()
        manager.enqueueAgentRequest("input before stop all", projectRoot = "/work", targetSessionId = null,
            onAcceptance = receipt.callback)
        lookupEntered.await()
        assertTrue(receipt.values.isEmpty())
        assertNull(fixture.jobs[PARENT])
        manager.stopAllAgents()
        runCurrent()
        releaseLookup.complete(Unit)
        assertNull(receipt.first.await())
        runCurrent()
        assertEquals(listOf<String?>(null), receipt.values)
        assertTrue(manager.queuedRequests.value.values.all { it.isEmpty() })
        assertTrue(dao.requestsForSession(PARENT).isEmpty())
        assertTrue(executions.isEmpty())
        assertFalse(manager.isSessionRunning(PARENT))
        assertFalse(PARENT in manager.runningCommandSessions.value)
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun simultaneousDrainsRemoveTheHeadBeforeAnImmediateCommandCompletes() = runTest(dispatcher, timeout = 20.seconds) {
        val current = execute("current", Receipt())
        val first = starts.receive()
        val handler = fixture.installCommand("/local")
        val receipt = Receipt()
        enqueue("/local", receipt)
        assertEquals(PARENT, receipt.first.await())
        val id = queue().single().id
        every { handler.execute(any(), any()) } answers {
            assertTrue(queue().isEmpty())
            signalDrain()
        }
        finish(first)
        current.join()
        together(listOf(1, 2)) { signalDrain() }
        manager.runningCommandSessions.first { PARENT !in it }
        runCurrent()
        assertTrue(queue().isEmpty())
        assertEquals("COMPLETED", repository.request(id)?.status?.name)
        assertEquals(1, dao.runsForRequest(id).size)
        assertEquals(listOf(PARENT), receipt.values)
        verify(exactly = 1) { handler.execute(any(), any()) }
        assertEquals(listOf("current"), executions.toList())
    }

    @Test
    fun synchronouslyCompletedCommandCannotDrainTheSameHeadAgainBeforeAdmissionReturns() = runTest(dispatcher, timeout = 20.seconds) {
        val immediate = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>(),
            runtimeContext = Dispatchers.Unconfined)
        try {
            immediate.manager.start()
            val holder = Job()
            immediate.jobs[PARENT] = holder
            val handler = immediate.installCommand("/local")
            val commandOwner = CompletableDeferred<Job>()
            coEvery { immediate.sessions.touch(PARENT, any()) } coAnswers {
                commandOwner.complete(requireNotNull(currentCoroutineContext()[Job]))
                Unit
            }
            every { handler.execute(any(), any()) } answers {
                assertTrue(immediate.manager.queuedRequests.value[PARENT].isNullOrEmpty())
                signalDrain(immediate.manager)
            }
            val receipt = Receipt()
            immediate.manager.enqueueAgentRequest("/local", projectRoot = "/work", targetSessionId = PARENT,
                onAcceptance = receipt.callback)
            assertEquals(PARENT, receipt.first.await())
            assertEquals(1, immediate.manager.queuedRequests.value[PARENT].orEmpty().size)
            holder.complete()
            signalDrain(immediate.manager)
            commandOwner.await().join()
            assertTrue(immediate.manager.queuedRequests.value[PARENT].isNullOrEmpty())
            assertFalse(PARENT in immediate.manager.runningCommandSessions.value)
            assertEquals(listOf(PARENT), receipt.values)
            verify(exactly = 1) { handler.execute(any(), any()) }
            verify(exactly = 0) { immediate.workflow.executeEvents(any(), any(), any()) }
        } finally {
            immediate.closeUi()
            immediate.closeProcessOwner().join()
        }
    }

    private fun useRoomJournal() {
        val journal = SubAgentInteractionJournal(database, notifications)
        coEvery { fixture.journal.record(any(), any()) } coAnswers { journal.record(firstArg(), secondArg()) }
        coEvery { fixture.journal.recordParentStopOnce(any()) } coAnswers { journal.recordParentStopOnce(firstArg()) }
        coEvery { fixture.journal.isCurrent(any()) } coAnswers { journal.isCurrent(firstArg()) }
    }

    private suspend fun assertParentStoppedChild(child: Job, runId: String) {
        child.join()
        manager.stoppingSessions.first { CHILD !in it }
        assertTrue(child.isCancelled)
        assertFalse(manager.isSessionRunning(CHILD))
        assertFalse(CHILD in fixture.events.activeSubSessionIds.value)
        val run = checkNotNull(dao.runRow(runId))
        assertEquals(CHILD, run.sessionId)
        assertEquals("ABANDONED", run.status)
        assertEquals("ABANDONED", dao.requestRow(run.requestId)?.status)
        assertNoParentDelivery()

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        val journal = SubAgentInteractionJournal(database, AgentNotificationCenter(database.agentNotificationDao()))
        assertTrue(journal.recoverInterrupted().isEmpty())
        assertEquals("ABANDONED", dao.requestRow(run.requestId)?.status)
        assertTrue(reopened.observePending(RecoveryScope(PARENT, "/work", 0)).first().isEmpty())
        assertNoParentDelivery()
    }

    private suspend fun assertNoParentDelivery() {
        database.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM agent_notification_outbox WHERE sessionId = ?", arrayOf(PARENT)
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        assertTrue(dao.requestsForSession(PARENT).isEmpty())
    }

    private fun execute(request: String, receipt: Receipt): Job = manager.executeAgentRequestStream(
        request, projectRoot = "/work", targetSessionId = PARENT, onAcceptance = receipt.callback)

    private fun enqueue(request: String, receipt: Receipt) = manager.enqueueAgentRequest(
        request, projectRoot = "/work", targetSessionId = PARENT, onAcceptance = receipt.callback)

    private fun queue() = manager.queuedRequests.value[PARENT].orEmpty()
    private fun environment() = Json.encodeToString(fixture.projectIdentity)
    private fun gate() = CompletableDeferred<Unit>().also { gates += it }
    private fun notification() = PendingNotification(AgentNotificationKind.BACKGROUND_TASK, "terminal", "Done", NotificationOutcome.COMPLETED)

    private suspend fun finish(turn: Turn) {
        turn.events.send(AgentEvent.Completed)
        turn.events.close()
        turn.owner.join()
    }

    private fun signalDrain(target: com.aicode.feature.agent.presentation.runtime.AgentRunManager = manager) {
        val fence = target.javaClass.declaredMethods.single { it.name == "queueDrainFence" }.run {
            isAccessible = true
            invoke(target, PARENT, null)
        }
        target.javaClass.declaredMethods.single { it.name == "processNextInQueue" }.run {
            isAccessible = true
            invoke(target, PARENT, fence)
        }
    }

    private fun <T> together(values: List<T>, action: (T) -> Unit) {
        val ready = CountDownLatch(values.size)
        val go = CountDownLatch(1)
        val errors = ConcurrentLinkedQueue<Throwable>()
        val workers = values.map { value -> thread {
            ready.countDown()
            try {
                check(go.await(5, TimeUnit.SECONDS))
                action(value)
            } catch (failure: Throwable) { errors += failure }
        } }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
        } finally { go.countDown() }
        workers.forEach { it.join(5_000); assertFalse(it.isAlive) }
        assertTrue(errors.joinToString(), errors.isEmpty())
    }

    private class Receipt {
        val first = CompletableDeferred<String?>()
        val callback: (String?) -> Unit = { session ->
            synchronized(this) { recorded += session }
            first.complete(session)
        }
        private val recorded = mutableListOf<String?>()
        val values: List<String?> get() = synchronized(this) { recorded.toList() }
    }

    private class Turn(val request: String, val context: AgentContext, val owner: Job) {
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
    }
}
