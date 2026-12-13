package com.aicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryItem
import com.aicode.feature.agent.domain.recovery.RecoveryNotificationCoordinator
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AgentRecoveryPendingRoomTest {
    private lateinit var database: AgentDatabase
    private lateinit var repository: RecoveryRepository
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val transactionExecutor = Executors.newSingleThreadExecutor()
    private val dao get() = database.agentRecoveryDao()
    private val sessions get() = database.chatSessionDao()
    private val scope = RecoveryScope("parent", "/synthetic/workspace", 3)

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AgentDatabase::class.java
        ).allowMainThreadQueries()
            .setQueryExecutor(queryExecutor)
            .setTransactionExecutor(transactionExecutor)
            .build()
        sessions.upsert(session(scope.sessionId))
        repository = RecoveryRepository(database)
        repository.initialize()
    }

    @After
    fun tearDown() {
        try {
            if (::database.isInitialized) database.close()
        } finally {
            queryExecutor.shutdownNow()
            transactionExecutor.shutdownNow()
        }
    }

    @Test
    fun commandOutcomeRollsBackWithItsMessageAndSurvivesRestartAfterCommit() = runBlocking {
        val request = repository.enqueue(scope.sessionId, RecoveryRequestPayload("/usage", scope.workspacePath,
            origin = RecoveryOrigin.COMMAND), "local")
        val run = checkNotNull(repository.claim(request.id, "local"))
        val result = AgentMessageEntity("usage-result", scope.sessionId, "ASSISTANT", "stats", 2, isContextExcluded = true)
        val failure = runCatching {
            repository.commitCommandResult(run.id, scope.sessionId) {
                dao.storeMessageRow(result)
                error("interrupted write")
            }
        }.exceptionOrNull()
        assertEquals("interrupted write", failure?.message)
        assertNull(dao.messageRow(result.id))
        assertTrue(repository.isCurrent(run.id))
        repository.commitCommandResult(run.id, scope.sessionId) { dao.storeMessageRow(result) }
        assertFalse(repository.finish(run.id, RecoveryStatus.INTERRUPTED))
        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals(result, dao.messageRow(result.id))
        assertEquals(RecoveryStatus.COMPLETED, reopened.request(request.id)?.status)
        assertTrue(reopened.observePending(scope).first().isEmpty())
    }

    @Test
    fun fileBackedReopensKeepTheDraftUntilAnExplicitFinalAnswerIsDurable() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val name = "recovery-${java.util.UUID.randomUUID()}.db"
        suspend fun reopen(block: suspend (AgentDatabase) -> Unit) {
            val db = Room.databaseBuilder(app, AgentDatabase::class.java, name).allowMainThreadQueries()
                .setQueryExecutor(queryExecutor).setTransactionExecutor(transactionExecutor).build()
            try { block(db) } finally { db.close() }
        }
        try {
            reopen { db ->
                db.chatSessionDao().upsert(session(scope.sessionId))
                val owner = RecoveryRepository(db)
                val original = owner.enqueue(scope.sessionId, RecoveryRequestPayload("first", scope.workspacePath), "local")
                val run = checkNotNull(owner.claim(original.id, "local"))
                assertTrue(owner.commitInput(run.id, AgentMessageEntity(original.inputMessageId, scope.sessionId, "USER", "first", 1)))
                val step = checkNotNull(owner.beginStep(run.id))
                assertTrue(owner.saveDraft(run.id, step, "unfinished"))
                owner.enqueue(scope.sessionId, RecoveryRequestPayload("later", scope.workspacePath), "local")
            }
            repeat(2) { index ->
                reopen { db ->
                    val owner = RecoveryRepository(db)
                    val items = owner.observePending(scope).first()
                    assertEquals(listOf("first", "later"), items.map { it.payload.request })
                    assertEquals("unfinished", items.first().draft?.text)
                    assertFalse(db.agentRecoveryDao().hasRunning(scope.sessionId, scope.generation))
                    val resumed = checkNotNull(owner.claimPending(scope, items.first().pendingTarget(), "local", false))
                    if (index == 1) {
                        val step = checkNotNull(owner.beginStep(resumed.id))
                        val answer = AgentMessageEntity("answer", scope.sessionId, "ASSISTANT", "finished", 2)
                        assertTrue(owner.commitAssistant(resumed.id, step, answer, finalAnswer = true))
                    }
                }
            }
            reopen { db ->
                val items = RecoveryRepository(db).observePending(scope).first()
                assertEquals("later", items.single().payload.request)
                assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, items.single().request.status)
                assertEquals(listOf("first", "finished"), db.agentMessageDao().getMessagesBySessionOnce(scope.sessionId).map { it.content })
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    @Test
    fun failedNotificationInsertRollsBackInterjectionAndRemainsRecoverableAfterRestart() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val input = repository.enqueue(scope.sessionId, RecoveryRequestPayload("later", scope.workspacePath), "local")
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_outbox BEFORE INSERT ON agent_notification_outbox
            BEGIN SELECT RAISE(ABORT, 'outbox unavailable'); END
        """.trimIndent())
        val failure = runCatching { repository.interject(input.id, scope.sessionId, scope.generation, notifications) }
        assertTrue(failure.isFailure)
        assertEquals("QUEUED", dao.requestRow(input.id)?.status)
        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals(input.id, reopened.observePending(scope).first().single().request.id)
        assertEquals(0, notifications.pendingCount(scope.sessionId))
    }

    @Test
    fun notificationDeliveryIsAllOrNothingAndCannotBeBoundTwice() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val queued = repository.enqueue(scope.sessionId, RecoveryRequestPayload("insert", scope.workspacePath), "local")
        val seq = repository.interject(queued.id, scope.sessionId, scope.generation, notifications)
        val payload = RecoveryRequestPayload("notice", scope.workspacePath, notificationSeqs = listOf(seq, seq + 1))
        val bound = repository.enqueue(scope.sessionId, payload, "local")
        assertTrue(runCatching { repository.enqueue(scope.sessionId, payload, "local") }.isFailure)
        val run = checkNotNull(repository.claim(bound.id, "local"))
        val input = AgentMessageEntity(bound.inputMessageId, scope.sessionId, "USER", "notice", 1)
        val rejected = runCatching { repository.commitInput(run.id, input, payload.notificationSeqs) }
        assertTrue(rejected.isFailure)
        assertNull(dao.messageRow(input.id))
        assertEquals(listOf(seq), notifications.peek(scope.sessionId).map { it.seq })
    }

    @Test
    fun interruptedBoundNotificationIsNotAnUnrelatedToolResultAndAbandonRetiresBothRows() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val input = repository.enqueue(scope.sessionId, RecoveryRequestPayload("later", scope.workspacePath), "local")
        val seq = repository.interject(input.id, scope.sessionId, scope.generation, notifications)
        val pending = notifications.peek(scope.sessionId)
        assertEquals(listOf(seq), pending.map { it.seq })
        val bound = repository.enqueue(scope.sessionId, RecoveryRequestPayload("notice", scope.workspacePath,
            notificationSeqs = listOf(seq)), "local")
        val run = checkNotNull(repository.claim(bound.id, "local"))
        assertTrue(repository.finish(run.id, RecoveryStatus.INTERRUPTED))
        assertTrue(repository.unboundNotifications(scope.sessionId, pending).isEmpty())
        val reopened = RecoveryRepository(database)
        val target = reopened.observePending(scope).first().single().pendingTarget()
        assertTrue(reopened.abandonPending(scope, target, notifications))
        assertEquals(0, notifications.pendingCount(scope.sessionId))
        assertTrue(RecoveryRepository(database).observePending(scope).first().isEmpty())
    }

    @Test
    fun userStopCannotDowngradePersistentPlanRejectionAndClaimAnOlderPendingRequest() = runBlocking {
        val historical = repository.enqueue(scope.sessionId, RecoveryRequestPayload("earlier", scope.workspacePath), "local")
        assertTrue(repository.awaitConfirmation(historical.id))
        val target = repository.observePending(scope).first().single().pendingTarget()
        assertTrue(repository.holdSession(scope.sessionId, "PLAN_REJECTED"))

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals("PLAN_REJECTED", dao.sessionGate(scope.sessionId)?.autoDispatchBlockedReason)
        reopened.holdSession(scope.sessionId, "USER_STOPPED")
        assertNull(reopened.claimPending(scope, target, "local", false))
        assertEquals("PLAN_REJECTED", dao.sessionGate(scope.sessionId)?.autoDispatchBlockedReason)
        val pending = reopened.observePending(scope).first().single()
        assertEquals(target, pending.pendingTarget())
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, pending.request.status)
        assertTrue(dao.runsForRequest(historical.id).isEmpty())
    }

    @Test
    fun coldStartAbandonsRetiredNotificationWithoutDroppingLaterRequestsOrLiveNotifications() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val retired = notifications.enqueueNotice("retired")
        val stale = repository.enqueue(scope.sessionId, retired, "local")
        assertTrue(repository.awaitConfirmation(stale.id))
        val later = repository.enqueue(scope.sessionId, RecoveryRequestPayload("later", scope.workspacePath), "local")
        assertTrue(repository.awaitConfirmation(later.id))
        val live = notifications.enqueueNotice("live")
        val valid = repository.enqueue(scope.sessionId, live, "local")
        assertTrue(repository.awaitConfirmation(valid.id))
        notifications.discard(scope.sessionId, retired.notificationSeqs)
        assertEquals("AWAITING_CONFIRMATION", dao.requestRow(stale.id)?.status)
        assertNull(dao.messageRow(stale.inputMessageId))
        assertEquals(stale.id, dao.firstPendingRequestId(scope.sessionId, scope.generation))

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals(RecoveryStatus.ABANDONED, reopened.request(stale.id)?.status)
        val pending = reopened.observePending(scope).first()
        assertEquals(listOf(later.id, valid.id), pending.map { it.request.id })
        assertEquals(live, pending.last().payload)
        assertEquals(live.notificationSeqs, notifications.pendingForConfirmation(scope.sessionId).map { it.seq })
        val run = checkNotNull(reopened.claimPending(scope, pending.first().pendingTarget(), "local", false))
        assertEquals(later.id, run.requestId)
    }

    @Test
    fun coldStartReleasesLiveNotificationsFromAnExpiredBatchForSeparateConfirmation() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val sid = scope.sessionId
        val identity = ProjectMemoryIdentity("local_proot", projectRoot = scope.workspacePath, profileId = "test")
        val environment = Json.encodeToString(identity)
        notifications.enqueueNotice("live-first")
        val expired = notifications.enqueueNotice("expired-middle")
        notifications.enqueueNotice("live-last")
        val batch = notifications.pendingForConfirmation(sid)
        val live = batch.filterNot { it.seq in expired.notificationSeqs }
        assertEquals(2, live.size)
        val payload = checkNotNull(AgentNotificationFormatter.buildBoundedPayload(batch, scope.workspacePath))
        assertEquals(batch.map { it.seq }, payload.notificationSeqs)
        val old = repository.enqueue(sid, payload, environment)
        assertTrue(repository.awaitConfirmation(old.id))
        val later = repository.enqueue(sid, RecoveryRequestPayload("later", scope.workspacePath), environment)
        assertTrue(repository.awaitConfirmation(later.id))
        notifications.discard(sid, expired.notificationSeqs)
        assertEquals(old.id, dao.firstPendingRequestId(sid, scope.generation))
        assertNull(dao.messageRow(old.inputMessageId))

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals(RecoveryStatus.ABANDONED, reopened.request(old.id)?.status)
        assertEquals(later.id, dao.firstPendingRequestId(sid, scope.generation))
        assertEquals(live, notifications.pendingForConfirmation(sid))
        for (item in live) assertNull(reopened.notificationRequest(sid, item.seq))

        val journal = mockk<ProjectMemoryJournal>()
        every { journal.sessionIdentity(sid) } returns identity
        val coordinator = RecoveryNotificationCoordinator(notifications, reopened, sessions, database.subAgentInteractionDao(),
            journal, ApplicationProvider.getApplicationContext(), database)
        repeat(2) { coordinator.prepareConfirmationRequests() }
        val pending = reopened.observePending(scope).first()
        assertEquals(later.id, pending.first().request.id)
        assertEquals(live.map { listOf(it.seq) }, pending.drop(1).map { it.payload.notificationSeqs })
        assertTrue(pending.all { it.request.status == RecoveryStatus.AWAITING_CONFIRMATION && it.run == null })
        assertEquals(live, notifications.pendingForConfirmation(sid))
        val next = checkNotNull(reopened.claimPending(scope, pending.first().pendingTarget(), environment, false))
        assertTrue(reopened.finish(next.id, RecoveryStatus.COMPLETED))
        for ((index, item) in live.withIndex()) {
            val confirmation = pending[index + 1]
            assertEquals(AgentNotificationFormatter.buildMessage(listOf(item)), confirmation.payload.modelRequest)
            val run = checkNotNull(reopened.claimPending(scope, confirmation.pendingTarget(), environment, false))
            val input = AgentMessageEntity(confirmation.request.inputMessageId, sid, "USER", confirmation.payload.modelRequest, index + 1L)
            assertTrue(reopened.commitInput(run.id, input, confirmation.payload.notificationSeqs))
            assertTrue(reopened.finish(run.id, RecoveryStatus.COMPLETED))
            assertEquals(live.drop(index + 1), notifications.pendingForConfirmation(sid))
        }
        assertTrue(reopened.observePending(scope).first().isEmpty())
        assertTrue(dao.runsForRequest(old.id).isEmpty())
    }

    @Test
    fun coldStartAbandonsMissingNotificationWithoutInputSoTheNextNotificationCanBeClaimed() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val live = notifications.enqueueNotice("live")
        val missing = live.copy(notificationSeqs = listOf(live.notificationSeqs.single() + 1))
        val stale = request("missing-notification").copy(payloadJson = Json.encodeToString(missing))
        dao.insertRequestRow(stale)
        val valid = repository.enqueue(scope.sessionId, live, "local")
        assertTrue(repository.awaitConfirmation(valid.id))
        assertNull(dao.messageRow(stale.inputMessageId))
        assertEquals(stale.id, dao.firstPendingRequestId(scope.sessionId, scope.generation))

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        assertEquals(RecoveryStatus.ABANDONED, reopened.request(stale.id)?.status)
        val pending = reopened.observePending(scope).first().single()
        assertEquals(valid.id, pending.request.id)
        val run = checkNotNull(reopened.claimPending(scope, pending.pendingTarget(), "local", false))
        assertEquals(valid.id, run.requestId)
    }

    @Test
    fun coldStartPreservesInterruptedNotificationWithAcknowledgedOriginalInput() = runBlocking {
        val notifications = AgentNotificationCenter(database.agentNotificationDao())
        val payload = notifications.enqueueNotice("delivered")
        val bound = repository.enqueue(scope.sessionId, payload, "local")
        assertTrue(repository.awaitConfirmation(bound.id))
        val target = repository.observePending(scope).first().single().pendingTarget()
        val run = checkNotNull(repository.claimPending(scope, target, "local", false))
        val original = AgentMessageEntity(bound.inputMessageId, scope.sessionId, "USER", payload.modelRequest, 1)
        assertTrue(repository.commitInput(run.id, original, payload.notificationSeqs))
        val delivered = database.agentNotificationDao().observeTimeline(scope.sessionId).first().single()
        assertEquals(payload.notificationSeqs.single(), delivered.seq)
        assertNotNull(delivered.deliveredAt)
        assertTrue(repository.finish(run.id, RecoveryStatus.INTERRUPTED))

        val reopened = RecoveryRepository(database)
        reopened.initialize()
        val pending = reopened.observePending(scope).first().single()
        assertEquals(bound.id, pending.request.id)
        assertEquals(RecoveryStatus.INTERRUPTED, pending.request.status)
        val resumed = checkNotNull(reopened.claimPending(scope, pending.pendingTarget(), "local", false))
        assertEquals(run.id, resumed.resumeSnapshot?.sourceRunId)
        assertTrue(resumed.resumeSnapshot?.inputMessageExists == true)
        assertEquals(original, dao.messageRow(bound.inputMessageId))
    }

    @Test
    fun continuousCollectorRemovesClaimedItemAndRestoresItAfterFailure() = runBlocking {
        assertClaimLifecycle(RecoveryStatus.FAILED)
    }

    @Test
    fun continuousCollectorRemovesClaimedItemAndRestoresItAfterInterruption() = runBlocking {
        assertClaimLifecycle(RecoveryStatus.INTERRUPTED)
    }

    @Test
    fun claimingQueueHeadPreservesLaterPendingRowsAndRejectsOutOfOrderClaims() = runBlocking {
        val first = request("z-first", queueOrder = 1)
        val second = request("a-second", queueOrder = 2)
        val third = request("m-third", queueOrder = 3)
        for (row in listOf(third, second, first)) dao.insertRequestRow(row)

        withPendingCollector { emissions ->
            val initial = emissions.awaitPending(first.id, second.id, third.id)
            val secondTarget = initial[1].pendingTarget()
            val thirdTarget = initial[2].pendingTarget()
            assertNull(repository.claimPending(scope, secondTarget, "local", false))
            assertNull(repository.claimPending(scope, thirdTarget, "local", false))
            assertTrue(dao.runsForRequest(second.id).isEmpty())
            assertTrue(dao.runsForRequest(third.id).isEmpty())

            val firstRun = checkNotNull(repository.claimPending(scope, initial.first().pendingTarget(), "local", false))
            val later = emissions.awaitPending(second.id, third.id)
            assertEquals(listOf(RecoveryStatus.AWAITING_CONFIRMATION, RecoveryStatus.AWAITING_CONFIRMATION),
                later.map { it.request.status })
            assertEquals(second, dao.requestRow(second.id))
            assertEquals(third, dao.requestRow(third.id))
            assertEquals("RUNNING", dao.requestRow(first.id)?.status)
            assertEquals(second.id, dao.firstPendingRequestId(scope.sessionId, scope.generation))
            assertNull(repository.claimPending(scope, secondTarget, "local", false))
            assertTrue(dao.runsForRequest(second.id).isEmpty())

            assertTrue(repository.finish(firstRun.id, RecoveryStatus.INTERRUPTED))
            val interrupted = emissions.awaitPending(first.id, second.id, third.id)
            assertEquals(RecoveryStatus.INTERRUPTED, interrupted.first().request.status)
            assertEquals(first.id, dao.firstPendingRequestId(scope.sessionId, scope.generation))
            assertNull(repository.claimPending(scope, secondTarget, "local", false))
            assertEquals(second, dao.requestRow(second.id))
            assertEquals(third, dao.requestRow(third.id))

            val resumed = checkNotNull(repository.claimPending(scope, interrupted.first().pendingTarget(), "local", false))
            emissions.awaitPending(second.id, third.id)
            assertTrue(repository.finish(resumed.id, RecoveryStatus.COMPLETED))

            val secondRun = checkNotNull(repository.claimPending(scope, secondTarget, "local", false))
            emissions.awaitPending(third.id)
            assertEquals("COMPLETED", dao.requestRow(first.id)?.status)
            assertEquals("RUNNING", dao.requestRow(second.id)?.status)
            assertEquals(third, dao.requestRow(third.id))
            assertNull(repository.claimPending(scope, thirdTarget, "local", false))
            assertTrue(dao.runsForRequest(third.id).isEmpty())

            assertTrue(repository.finish(secondRun.id, RecoveryStatus.COMPLETED))
            val thirdRun = checkNotNull(repository.claimPending(scope, thirdTarget, "local", false))
            emissions.awaitPending()
            assertEquals(RecoveryStatus.RUNNING, thirdRun.status)
            assertEquals(mapOf(first.id to "COMPLETED", second.id to "COMPLETED", third.id to "RUNNING"),
                dao.requestsForSession(scope.sessionId).associate { it.id to it.status })
            assertEquals(2, dao.runsForRequest(first.id).size)
            assertEquals(1, dao.runsForRequest(second.id).size)
            assertEquals(1, dao.runsForRequest(third.id).size)
        }
    }

    @Test
    fun continuousScopeCollectorExcludesGrandchildrenForeignWorkspacesAndStaleGenerations() = runBlocking {
        val child = session("child", parentId = scope.sessionId, generation = 7)
        val grandchild = session("grandchild", parentId = child.id, generation = 11)
        val foreign = session("foreign-child", parentId = scope.sessionId, workspacePath = "/synthetic/other", generation = 5)
        val unrelated = session("unrelated")
        sessions.upsertAll(listOf(child, grandchild, foreign, unrelated))
        val parentRequest = request("parent-request", queueOrder = 10)
        val childRequest = request("child-request", sessionId = child.id, generation = child.executionGeneration)
        val excluded = listOf(
            request("grandchild-request", sessionId = grandchild.id, generation = grandchild.executionGeneration),
            request("foreign-request", sessionId = foreign.id, generation = foreign.executionGeneration),
            request("unrelated-request", sessionId = unrelated.id),
            request("stale-child-request", sessionId = child.id, generation = child.executionGeneration - 1),
            request("stale-parent-request", generation = scope.generation - 1)
        )
        val stored = excluded + childRequest + parentRequest
        for (row in stored) dao.insertRequestRow(row)

        withPendingCollector { emissions ->
            val initial = emissions.awaitPending(parentRequest.id, childRequest.id)
            val parentTarget = initial[0].pendingTarget()
            val childTarget = initial[1].pendingTarget()
            assertTrue(repository.isInScope(scope, parentTarget))
            assertTrue(repository.isInScope(scope, childTarget))
            for (row in excluded) {
                assertFalse(repository.isInScope(scope, row.pendingTarget()))
                assertNull(repository.claimPending(scope, row.pendingTarget(), "local", false))
                assertEquals(row, dao.requestRow(row.id))
                assertTrue(dao.runsForRequest(row.id).isEmpty())
            }

            sessions.upsert(child.copy(workspacePath = foreign.workspacePath))
            emissions.awaitPending(parentRequest.id)
            assertFalse(repository.isInScope(scope, childTarget))
            assertNull(repository.claimPending(scope, childTarget, "local", false))
            assertEquals(childRequest, dao.requestRow(childRequest.id))

            sessions.upsert(child)
            emissions.awaitPending(parentRequest.id, childRequest.id)
            sessions.upsert(child.copy(executionGeneration = child.executionGeneration + 1))
            emissions.awaitPending(parentRequest.id)
            assertFalse(repository.isInScope(scope, childTarget))
            assertNull(repository.claimPending(scope, childTarget, "local", false))
            assertEquals(childRequest, dao.requestRow(childRequest.id))

            sessions.upsert(session(scope.sessionId, generation = scope.generation + 1))
            emissions.awaitPending()
            assertFalse(repository.isInScope(scope, parentTarget))
            assertNull(repository.claimPending(scope, parentTarget, "local", false))
            for (row in stored) assertEquals(row, dao.requestRow(row.id))
            assertTrue(dao.runsForRequest(parentRequest.id).isEmpty())
            assertTrue(dao.runsForRequest(childRequest.id).isEmpty())
        }
    }

    private suspend fun AgentNotificationCenter.enqueueNotice(id: String): RecoveryRequestPayload {
        val event = PendingNotification(AgentNotificationKind.BACKGROUND_TASK, id, "Task $id", NotificationOutcome.COMPLETED,
            eventId = id)
        val seq = enqueue(scope.sessionId, event, scope.generation, requiresConfirmation = true)
        assertTrue(seq > 0)
        return RecoveryRequestPayload(AgentNotificationFormatter.buildMessage(listOf(event.copy(seq = seq))),
            scope.workspacePath, origin = RecoveryOrigin.NOTIFICATION, notificationSeqs = listOf(seq))
    }

    private suspend fun assertClaimLifecycle(finishStatus: RecoveryStatus) {
        val original = request("request")
        dao.insertRequestRow(original)

        withPendingCollector { emissions ->
            val pending = emissions.awaitPending(original.id).single()
            assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, pending.request.status)
            assertNull(pending.run)
            val target = pending.pendingTarget()

            val run = checkNotNull(repository.claimPending(scope, target, "local", false))
            emissions.awaitPending()
            assertEquals(original.id, run.requestId)
            assertEquals(RecoveryStatus.RUNNING, run.status)
            assertEquals("RUNNING", dao.requestRow(original.id)?.status)
            assertEquals(run.id, dao.requestRow(original.id)?.activeRunId)
            assertTrue(repository.isCurrent(run.id))
            assertNull(repository.claimPending(scope, target, "local", false))
            assertEquals(1, dao.runsForRequest(original.id).size)

            assertTrue(repository.finish(run.id, finishStatus))
            val restored = emissions.awaitPending(original.id).single()
            assertEquals(finishStatus, restored.request.status)
            assertEquals(finishStatus, restored.run?.status)
            assertEquals(run.id, restored.request.activeRunId)
            assertEquals(run.id, restored.run?.id)
            assertEquals(original.inputMessageId, restored.request.inputMessageId)
            assertEquals(original.queueOrder, restored.request.queueOrder)
            assertEquals(pending.payload, restored.payload)
            assertFalse(repository.isCurrent(run.id))

            val retry = checkNotNull(repository.claimPending(scope, restored.pendingTarget(), "local", false))
            emissions.awaitPending()
            assertNotEquals(run.id, retry.id)
            assertEquals(run.id, retry.resumeSnapshot?.sourceRunId)
            assertEquals(retry.id, dao.requestRow(original.id)?.activeRunId)
            assertTrue(repository.isCurrent(retry.id))
            assertEquals(mapOf(run.id to finishStatus.name, retry.id to "RUNNING"),
                dao.runsForRequest(original.id).associate { it.id to it.status })
        }
    }

    private suspend fun withPendingCollector(
        block: suspend (ReceiveChannel<List<RecoveryItem>>) -> Unit
    ) = coroutineScope {
        val emissions = Channel<List<RecoveryItem>>(Channel.UNLIMITED)
        val collector = launch {
            repository.observePending(scope).distinctUntilChanged().collect { emissions.send(it) }
        }
        try {
            block(emissions)
        } finally {
            withContext(NonCancellable) {
                collector.cancelAndJoin()
                emissions.cancel()
            }
        }
    }

    private suspend fun ReceiveChannel<List<RecoveryItem>>.awaitPending(vararg requestIds: String): List<RecoveryItem> {
        val items = withTimeout(10_000) { receive() }
        assertEquals("Pending request order from the existing collector", requestIds.toList(), items.map { it.request.id })
        return items
    }

    private fun request(
        id: String,
        sessionId: String = scope.sessionId,
        generation: Long = scope.generation,
        queueOrder: Long = 1
    ) = RecoveryRequestEntity(
        id = id,
        sessionId = sessionId,
        generation = generation,
        environment = "local",
        inputMessageId = "input-$id",
        queueOrder = queueOrder,
        payloadJson = Json.encodeToString(RecoveryRequestPayload("Synthetic request $id", scope.workspacePath)),
        status = "AWAITING_CONFIRMATION",
        activeRunId = null,
        continuationCount = 0,
        continuationOutputTokens = 0,
        continuationChars = 0,
        createdAt = 1,
        updatedAt = 1
    )

    private fun session(
        id: String,
        parentId: String? = null,
        workspacePath: String = scope.workspacePath,
        generation: Long = scope.generation
    ) = ChatSessionEntity(
        id = id,
        title = "Synthetic session $id",
        createdAt = 1,
        updatedAt = 1,
        workspacePath = workspacePath,
        parentId = parentId,
        executionGeneration = generation
    )

    private fun RecoveryRequestEntity.pendingTarget() = PendingRecoveryTarget(
        id, sessionId, generation, activeRunId, emptySet()
    )
}
