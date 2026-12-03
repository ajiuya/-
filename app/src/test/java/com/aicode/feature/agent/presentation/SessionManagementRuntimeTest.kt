package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentNotificationEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.terminal.domain.TerminalSessionProvider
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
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
class SessionManagementRuntimeTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var database: AgentDatabase
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var data: SessionUseCase
    private lateinit var grants: SessionPermissionGrantRepository
    private val root = mockk<RootCommandManager>(relaxed = true)
    private val shizuku = mockk<ShizukuManager>(relaxed = true)
    private val executions = mutableListOf<String>()
    private var releaseTransaction: CountDownLatch? = null
    private val manager get() = fixture.manager
    private val original = listOf(
        ChatSessionEntity(PARENT, "Parent", 1, 7, "/work", providerId = "provider", model = "model",
            totalInputTokens = 41, totalOutputTokens = 23, lastInputTokens = 11, isPinned = true),
        ChatSessionEntity(CHILD, "Child", 2, 8, "/work", parentId = PARENT, providerId = "provider", model = "model"),
        ChatSessionEntity("grandchild", "Nested", 3, 9, "/work", parentId = CHILD, providerId = "provider", model = "model"),
        ChatSessionEntity(OTHER, "Other", 4, 10, "/work", providerId = "provider", model = "model")
    )

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        database.chatSessionDao().upsertAll(original)
        val recovery = RecoveryRepository(database.agentRecoveryDao())
        grants = SessionPermissionGrantRepository(context)
        data = SessionUseCase(database.chatSessionDao(), database.agentMessageDao(), database.subAgentInteractionDao(),
            recoveryRepository = recovery, managementDatabase = database, sessionGrants = grants, rootCommands = root, shizukuCommands = shizuku)
        fixture = SubAgentViewModelQueueFixture(context, recovery = recovery, runtimeContext = dispatcher, configureBeforeStart = {
            sessionRows.clear()
            original.forEach { sessionRows[it.id] = it }
            coEvery { sessions.initColdStartCleanup() } coAnswers { recovery.initialize() }
            coEvery { sessions.getSessionById(any()) } coAnswers { data.getSessionById(firstArg()) }
            coEvery { chatSessions.getById(any()) } coAnswers { data.getSessionById(firstArg()) }
            coEvery { sessions.managementSnapshot(any()) } coAnswers { data.managementSnapshot(firstArg()) }
            coEvery { sessions.checkManagementReady(any(), any()) } coAnswers { data.checkManagementReady(firstArg(), secondArg()) }
            coEvery { sessions.moveForManagement(any(), any(), any()) } coAnswers { data.moveForManagement(firstArg(), secondArg(), thirdArg()) }
            coEvery { sessions.finishMoveForManagement(any()) } coAnswers { data.finishMoveForManagement(firstArg()) }
            coEvery { sessions.deleteForManagement(any(), any()) } coAnswers { data.deleteForManagement(firstArg(), secondArg()) }
            coEvery { sessions.revokeManagementPermissions(any()) } coAnswers { data.revokeManagementPermissions(firstArg()) }
            coEvery { projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
                ProjectMemoryCapture(projectIdentity.copy(projectRoot = firstArg())) {}
            }
            every { workflow.executeEvents(any(), any(), any()) } answers {
                executions += firstArg<String>()
                flowOf(AgentEvent.Completed)
            }
        })
    }

    @After
    fun tearDown() {
        releaseTransaction?.countDown()
        if (::fixture.isInitialized) fixture.close()
        dispatcher.scheduler.runCurrent()
        if (::database.isInitialized) database.close()
        unmockkObject(TaskKeepaliveController)
        Dispatchers.resetMain()
    }

    @Test
    fun transactionReservationRejectsNewSendingCommandsCompactionAndRecoveryWithoutCancellingOtherSession() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1).also { releaseTransaction = it }
        val validations = AtomicInteger()
        val moving = async {
            manager.moveSessionsForManagement(setOf(PARENT), "/target") {
                if (validations.incrementAndGet() == 3) {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        entered.await()
        val accepted = mutableListOf<String?>()
        manager.enqueueAgentRequest("must-not-enter", projectRoot = "/work", targetSessionId = PARENT, onAcceptance = { accepted += it })
        val direct = manager.executeAgentRequestStream("direct", projectRoot = "/work", targetSessionId = CHILD)
        val local = manager.showUsage(PARENT, "/work")
        assertTrue(direct.isCancelled)
        assertTrue(local.isCancelled)
        assertNull(manager.compactSession(CHILD, "/work"))
        manager.continueRecovery(RecoveryScope(PARENT, "/work", 0),
            listOf(PendingRecoveryTarget("not-current", CHILD, 0, null, emptySet())))
        val other = manager.executeAgentRequestStream("unrelated", projectRoot = "/work", targetSessionId = OTHER)
        runCurrent()
        assertEquals(listOf<String?>(null), accepted)
        assertFalse(other.isCancelled)
        assertTrue(manager.recoveryBusySessions.value.isEmpty())
        release.countDown()
        assertEquals(setOf(PARENT, CHILD, "grandchild"), moving.await())
        other.join()
        assertTrue("unrelated" in executions)
        assertFalse("direct" in executions)
        assertFalse("must-not-enter" in executions)
        assertEquals(original.last(), database.chatSessionDao().getById(OTHER))
        original.take(3).forEach { row ->
            assertEquals(row.copy(workspacePath = "/target", executionGeneration = 1), database.chatSessionDao().getById(row.id))
        }
        assertFalse(manager.deletedSessions.value.contains(PARENT))
    }

    @Test
    fun callerCancellationInsideTransactionRollsBackAndReleasesOnlyTheSelectedReservation() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1).also { releaseTransaction = it }
        val validations = AtomicInteger()
        val moving = async {
            manager.moveSessionsForManagement(setOf(PARENT, OTHER), "/target") {
                if (validations.incrementAndGet() == 3) {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        entered.await()
        moving.cancel()
        release.countDown()
        moving.join()
        assertTrue(moving.isCancelled)
        assertEquals(original.associateBy { it.id }, database.chatSessionDao().getAllOnce().associateBy { it.id })
        manager.executeAgentRequestStream("after-cancel", projectRoot = "/work", targetSessionId = PARENT).join()
        assertTrue("after-cancel" in executions)
        verify(exactly = 0) { root.revokeSessionPermits(any()) }
    }

    @Test
    fun unknownTerminalAndPendingApprovalRejectTheWholeBatchBeforeDeletingAnything() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        every { fixture.dependencies.terminalSessionProvider.listAllOwnedTabs(any()) } answers {
            val owner = firstArg<com.aicode.feature.agent.domain.container.runtime.RuntimeOwner>()
            if (owner.scopeId == CHILD) listOf(TabInfo("unknown", "Task", true, false, "build", runtimeOwner = owner,
                taskStatus = "UNKNOWN", exitKnown = false)) else emptyList()
        }
        expectFailure(SessionManagementFailure.BUSY) { manager.deleteSessionsForManagement(setOf(PARENT, OTHER)) }
        expectFailure(SessionManagementFailure.BUSY) { manager.moveSessionsForManagement(setOf(PARENT), "/target") {} }
        assertEquals(original.associateBy { it.id }, database.chatSessionDao().getAllOnce().associateBy { it.id })
        every { fixture.dependencies.terminalSessionProvider.listAllOwnedTabs(any()) } returns emptyList()
        val approval = launch { fixture.plans.awaitApproval(PendingPlanApproval(id = "approval", sessionId = CHILD, title = "Review", plan = "Plan")) }
        runCurrent()
        expectFailure(SessionManagementFailure.BUSY) { manager.deleteSessionsForManagement(setOf(PARENT, OTHER)) }
        assertEquals(original.associateBy { it.id }, database.chatSessionDao().getAllOnce().associateBy { it.id })
        approval.cancelAndJoin()
        verify(exactly = 0) { root.revokeSessionPermits(any()) }
    }

    @Test
    fun confirmationNotificationPreventsMovingBeforeAnyPermissionsAreRevoked() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        database.agentNotificationDao().insertIgnore(AgentNotificationEntity(sessionId = CHILD, generation = 0,
            eventKey = "undelivered", payloadJson = "{}", createdAt = 1, requiresConfirmation = true))
        expectFailure(SessionManagementFailure.BUSY) { manager.moveSessionsForManagement(setOf(PARENT), "/target") {} }
        assertEquals(original.first(), database.chatSessionDao().getById(PARENT))
        verify(exactly = 0) { root.revokeSessionPermits(any()) }
    }

    @Test
    fun journalFailureKeepsEveryHoldAndExplicitRetryFinishesCleanupWithoutAnotherGenerationBump() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        grants.allow(PARENT, "host-write")
        grants.allow(OTHER, "host-write")
        var reject = true
        every { fixture.projectJournal.clearSession(CHILD) } answers {
            if (reject) throw java.io.IOException("journal write unavailable")
        }
        expectFailure(SessionManagementFailure.CLEANUP_PENDING) { manager.moveSessionsForManagement(setOf(PARENT), "/target") {} }
        for (row in original.take(3)) {
            assertEquals(row.copy(workspacePath = "/target", executionGeneration = 1, autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING),
                database.chatSessionDao().getById(row.id))
        }
        assertFalse(grants.isAllowed(PARENT, "host-write"))
        assertTrue(grants.isAllowed(OTHER, "host-write"))
        manager.executeAgentRequestStream("blocked-by-hold", projectRoot = "/target", targetSessionId = PARENT).join()
        assertFalse("blocked-by-hold" in executions)
        assertFalse(fixture.recoveryRepository.clearExplicitHold(PARENT))
        reject = false
        assertEquals(setOf(PARENT, CHILD, "grandchild"), manager.retryPendingWorkspaceMoveForManagement(setOf(PARENT)))
        original.take(3).forEach { row ->
            assertEquals(row.copy(workspacePath = "/target", executionGeneration = 1), database.chatSessionDao().getById(row.id))
            verify(atLeast = 1) { root.revokeSessionPermits(row.id) }
            verify(atLeast = 1) { shizuku.revokeSessionPermits(row.id) }
        }
        verify(exactly = 0) { root.revokeSessionPermits(OTHER) }
        verify(exactly = 0) { shizuku.revokeSessionPermits(OTHER) }
        coVerify(exactly = 0) { root.setEnabled(any()) }
    }

    @Test
    fun staleTerminalEventsCannotCreateNotificationOrRestartMovedSession() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        manager.moveSessionsForManagement(setOf(PARENT), "/target") {}
        fixture.terminalEvents.emit(TabFinishedEvent("old", "Old", "build", 0, PARENT, executionGeneration = 0))
        fixture.terminalEvents.emit(TabFinishedEvent("legacy", "Legacy", "build", 0, PARENT))
        runCurrent()
        assertTrue(fixture.notifications.peek(PARENT).isEmpty())
        assertTrue(executions.isEmpty())
        assertEquals(1L, database.chatSessionDao().getById(PARENT)?.executionGeneration)
    }

    @Test
    fun invalidTargetAtFinalTransactionValidationRollsBackTheWholeBatch() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        val validations = AtomicInteger()
        expectFailure(SessionManagementFailure.INVALID_TARGET) {
            manager.moveSessionsForManagement(setOf(PARENT, OTHER), "/target") {
                if (validations.incrementAndGet() == 3) throw CancellationException("target changed")
            }
        }
        assertEquals(original.associateBy { it.id }, database.chatSessionDao().getAllOnce().associateBy { it.id })
    }

    @Test
    fun managementDeleteRemovesWholeTreeAndNeverMarksUnrelatedSessionsDeleted() = runTest(dispatcher, timeout = 20.seconds) {
        manager.awaitReady()
        assertEquals(setOf(PARENT, CHILD, "grandchild"), manager.deleteSessionsForManagement(setOf(PARENT)))
        assertEquals(listOf(original.last()), database.chatSessionDao().getAllOnce())
        assertEquals(setOf(PARENT, CHILD, "grandchild"), manager.deletedSessions.value)
        manager.executeAgentRequestStream("other-after-delete", projectRoot = "/work", targetSessionId = OTHER).join()
        assertTrue("other-after-delete" in executions)
        verify(exactly = 0) { root.revokeSessionPermits(OTHER) }
    }

    @Test
    fun startupCachedAndRepeatedLiveTerminalEventShareOneDurableOutboxRowBeforeAcknowledgement() = runTest(dispatcher, timeout = 20.seconds) {
        val cached = TabFinishedEvent("term-1", "Build", "build", 0, PARENT,
            tailOutput = "built", sourceMode = "LOCAL_PROOT", executionGeneration = 0)
        val notifications = roomNotificationRuntime(listOf(cached))
        try {
            assertTrue(notifications.runtime.awaitReady())
            val startupAck = notifications.awaitAck()
            assertSame(cached, startupAck.event)
            assertEquals(0L, startupAck.row.generation)
            assertEquals(cached.deliveryId, startupAck.row.payload.eventId)
            assertTrue(notifications.cached.isEmpty())
            assertEquals(listOf(startupAck.row), storedNotifications(PARENT))

            notifications.events.emit(cached)
            val duplicateAck = notifications.awaitAck()
            assertSame(cached, duplicateAck.event)
            assertEquals(startupAck.row.seq, duplicateAck.row.seq)
            assertEquals(listOf(startupAck.row), storedNotifications(PARENT))

            val nextCompletion = cached.copy(tailOutput = "built again")
            assertNotEquals(cached.deliveryId, nextCompletion.deliveryId)
            notifications.events.emit(nextCompletion)
            val nextAck = notifications.awaitAck()
            assertSame(nextCompletion, nextAck.event)
            assertNotEquals(startupAck.row.seq, nextAck.row.seq)
            assertEquals(listOf(startupAck.row, nextAck.row), storedNotifications(PARENT))
            assertEquals(listOf(cached.deliveryId, nextCompletion.deliveryId),
                storedNotifications(PARENT).map { it.payload.eventId })
            verify(exactly = 2) { notifications.provider.acknowledgeFinishedEvent(cached) }
            verify(exactly = 1) { notifications.provider.acknowledgeFinishedEvent(nextCompletion) }
        } finally {
            notifications.runtime.closeForTest()
            notifications.acknowledgements.close()
        }
    }

    @Test
    fun currentGenerationTerminalEventAfterMoveIsPersistedAndAcknowledged() = runTest(dispatcher, timeout = 20.seconds) {
        val notifications = roomNotificationRuntime()
        try {
            assertTrue(notifications.runtime.awaitReady())
            assertEquals(setOf(PARENT, CHILD, "grandchild"),
                notifications.runtime.moveSessionsForManagement(setOf(PARENT), "/target") {})
            assertEquals(1L, database.chatSessionDao().getById(PARENT)?.executionGeneration)
            assertTrue(storedNotifications(PARENT).isEmpty())
            val current = TabFinishedEvent("term-1", "New build", "build current", 0, PARENT,
                tailOutput = "current workspace result", sourceMode = "LOCAL_PROOT", executionGeneration = 1)
            notifications.events.emit(current)
            val ack = notifications.awaitAck()
            assertSame(current, ack.event)
            assertEquals(1L, ack.row.generation)
            assertEquals(AgentNotificationKind.BACKGROUND_TASK, ack.row.payload.kind)
            assertEquals(NotificationOutcome.COMPLETED, ack.row.payload.outcome)
            assertEquals(current.tabId, ack.row.payload.sourceId)
            assertEquals(current.title, ack.row.payload.title)
            assertEquals(current.command, ack.row.payload.command)
            assertEquals(current.exitCode, ack.row.payload.exitCode)
            assertEquals(current.tailOutput, ack.row.payload.tailOutput)
            assertEquals(current.deliveryId, ack.row.payload.eventId)
            assertEquals(listOf(ack.row), storedNotifications(PARENT))
            assertTrue(storedNotifications(OTHER).isEmpty())
            verify(exactly = 1) { notifications.provider.acknowledgeFinishedEvent(current) }
        } finally {
            notifications.runtime.closeForTest()
            notifications.acknowledgements.close()
        }
    }

    private fun roomNotificationRuntime(initial: List<TabFinishedEvent> = emptyList()): RoomNotificationRuntime {
        val center = AgentNotificationCenter(database.agentNotificationDao())
        val provider = mockk<TerminalSessionProvider>(relaxed = true)
        val events = MutableSharedFlow<TabFinishedEvent>()
        val cached = initial.toMutableList()
        val acknowledgements = Channel<DurableTerminalAck>(Channel.UNLIMITED)
        every { provider.tabFinishedEvents } returns events
        every { provider.pendingFinishedEvents() } answers { cached.toList() }
        every { provider.acknowledgeFinishedEvent(any()) } answers {
            val event = firstArg<TabFinishedEvent>()
            val rows = storedNotifications(requireNotNull(event.sourceSessionId))
                .filter { it.payload.eventId == event.deliveryId }
            assertEquals("Terminal ACK must follow durable outbox insertion", 1, rows.size)
            val row = rows.single()
            assertTrue(row.seq > 0)
            assertEquals(event.executionGeneration, row.generation)
            assertEquals(event.command, row.payload.command)
            assertEquals(event.tailOutput, row.payload.tailOutput)
            cached.removeAll { it.deliveryId == event.deliveryId }
            check(acknowledgements.trySend(DurableTerminalAck(event, row)).isSuccess)
        }
        val dependencies = spyk(fixture.dependencies)
        every { dependencies.agentNotificationCenter } returns center
        every { dependencies.terminalSessionProvider } returns provider
        return RoomNotificationRuntime(AgentRunManager(dependencies, dispatcher, dispatcher), provider, events, cached, acknowledgements)
    }

    private fun storedNotifications(sessionId: String): List<DurableNotification> =
        database.openHelper.readableDatabase.query(
            "SELECT seq, generation, payloadJson FROM agent_notification_outbox WHERE sessionId = ? ORDER BY seq",
            arrayOf(sessionId)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(DurableNotification(cursor.getLong(0), cursor.getLong(1), Json.decodeFromString(cursor.getString(2))))
                }
            }
        }

    private data class DurableNotification(val seq: Long, val generation: Long, val payload: PendingNotification)
    private data class DurableTerminalAck(val event: TabFinishedEvent, val row: DurableNotification)
    private data class RoomNotificationRuntime(
        val runtime: AgentRunManager,
        val provider: TerminalSessionProvider,
        val events: MutableSharedFlow<TabFinishedEvent>,
        val cached: MutableList<TabFinishedEvent>,
        val acknowledgements: Channel<DurableTerminalAck>
    ) {
        suspend fun awaitAck(): DurableTerminalAck = withContext(Dispatchers.Default) {
            withTimeout(10_000L) { acknowledgements.receive() }
        }
    }

    private suspend fun expectFailure(failure: SessionManagementFailure, block: suspend () -> Unit) {
        try {
            block()
            error("Expected $failure")
        } catch (error: SessionManagementException) {
            assertEquals(failure, error.failure)
        }
    }

    companion object {
        private const val OTHER = "other"
    }
}
