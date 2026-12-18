package com.aicode.feature.agent.data.local.dao

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryDraftEntity
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.recovery.RecoveryToolCall
import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ThinkingSignatureRecoveryRoomTest {
    private lateinit var database: AgentDatabase
    private lateinit var repository: RecoveryRepository
    private lateinit var runId: String
    private lateinit var step: RecoveryStep
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val transactionExecutor = Executors.newSingleThreadExecutor()
    private val beforeSnapshotUpdate = AtomicReference<(() -> Unit)?>(null)
    private val dao get() = database.agentRecoveryDao()
    private val messages get() = database.agentMessageDao()
    private val sessions get() = database.chatSessionDao()
    private val target = snapshot("assistant")
    private val second = snapshot("second").copy(
        isError = true, isCompacted = true, isContextSummary = true, isCompactionMarker = true,
        isContextExcluded = true, compactedBySummaryId = "existing-summary"
    )
    private val initialRows = listOf(
        target, second, snapshot("untargeted"), snapshot("foreign").copy(sessionId = "other"),
        snapshot("user").copy(role = "USER"), snapshot("lowercase-role").copy(role = "assistant"),
        snapshot("tool_result").copy(role = "TOOL", content = "Original tool result", toolCallsJson = null,
            toolCallId = "result", toolName = "readFile", toolArgs = "{}", isError = true,
            toolActionTitle = "Read original file", toolStartedAtMs = 10, toolDurationMs = 20)
    )

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AgentDatabase::class.java
        ).allowMainThreadQueries()
            .setQueryExecutor(queryExecutor)
            .setTransactionExecutor(transactionExecutor)
            .setQueryCallback(object : RoomDatabase.QueryCallback {
                override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                    if (sqlQuery.contains("UPDATE agent_messages SET signature = NULL, thinkingBlocksJson = NULL")) {
                        beforeSnapshotUpdate.getAndSet(null)?.invoke()
                    }
                }
            }, Executor { it.run() })
            .build()
        sessions.upsertAll(listOf(session("session"), session("other")))
        repository = RecoveryRepository(dao)
        val request = repository.enqueue("session", RecoveryRequestPayload("Synthetic request", "/synthetic/workspace"),
            "local", "request", "input")
        runId = checkNotNull(repository.claim(request.id, "local")).id
        step = checkNotNull(repository.beginStep(runId))
        messages.insertAll(initialRows)
    }

    @After
    fun tearDown() {
        beforeSnapshotUpdate.set(null)
        try {
            if (::database.isInitialized) database.close()
        } finally {
            queryExecutor.shutdownNow()
            transactionExecutor.shutdownNow()
        }
    }

    @Test
    fun competingContinuationReservationsCannotDoubleChargeOrPublishOldResponse() = runBlocking {
        val input = AgentMessageEntity("input", "session", "USER", "Synthetic request", 100)
        assertTrue(repository.commitInput(runId, input))
        val snapshot = """{"content":"Synthetic request"}"""
        assertEquals(snapshot, repository.freezeInputSnapshot(runId, snapshot))
        assertTrue(repository.saveDraft(runId, step, "saved", force = true))
        val contenders = List(2) {
            async(Dispatchers.Default) {
                repository.reserveStreamContinuation(runId, step, "input", "saved", emptySet(), 3, 4)
            }
        }
        val reserved = contenders.mapNotNull { it.await() }.single()
        assertEquals(1, repository.request("request")?.continuationCount)
        assertEquals(reserved.revision, dao.draftRow(runId)?.revision)
        val fragment = AgentMessageEntity("fragment", "session", "ASSISTANT", "saved", 200)
        assertFalse(repository.commitAssistant(runId, step, fragment))
        assertTrue(repository.commitAssistant(runId, reserved, fragment))
        assertNull(dao.draftRow(runId))
        assertNull(dao.runRow(runId)?.confirmedFinalMessageId())
        assertEquals(step.step + 1, repository.beginStep(runId)?.step)
    }

    @Test
    fun childActiveGoalAndPluginWorkflowCannotReserveStreamContinuation() = runBlocking {
        val input = AgentMessageEntity("input", "session", "USER", "Synthetic request", 100)
        assertTrue(repository.commitInput(runId, input))
        repository.freezeInputSnapshot(runId, """{"content":"Synthetic request"}""")
        assertTrue(repository.saveDraft(runId, step, "saved", force = true))
        val main = session("session")
        for (changed in listOf(main.copy(parentId = "other"), main.copy(goalStatus = "ACTIVE"),
            main.copy(workflowId = "external"))) {
            sessions.upsertAll(listOf(changed))
            assertNull(repository.reserveStreamContinuation(runId, step, "input", "saved", emptySet(), 3, 4))
        }
        assertEquals(0, repository.request("request")?.continuationCount)
        assertEquals("saved", dao.draftRow(runId)?.text)
    }

    @Test
    fun successfulRepairChangesOnlyTwoSnapshotFieldsAndLeavesAllLedgerRowsUntouched() = runBlocking {
        val before = allMessages()
        val ledger = ledger()
        val ids = listOf(target.id, second.id)

        assertTrue(repository.clearThinkingSnapshots(runId, "session", step, ids))

        assertEquals(cleared(before, ids), allMessages())
        assertEquals(ledger, ledger())
        assertEquals(74, AgentDatabase.SCHEMA_VERSION)
    }

    @Test
    fun updateSqlRequiresTheSessionAssistantRoleAndExplicitIdsEvenWhenCalledDirectly() = runBlocking {
        val before = allMessages()
        val ledger = ledger()

        assertEquals(1, dao.clearRecoveryThinkingSnapshotRows("session",
            listOf(target.id, "foreign", "user", "tool_result", "lowercase-role", "missing")))

        assertEquals(cleared(before, listOf(target.id)), allMessages())
        assertEquals(ledger, ledger())
        assertEquals(1, dao.clearRecoveryThinkingSnapshotRows("session", listOf(target.id)))
        assertEquals(0, dao.clearRecoveryThinkingSnapshotRows("other", listOf(target.id)))
        assertEquals(cleared(before, listOf(target.id)), allMessages())
    }

    @Test
    fun ownedRunningSqlRejectsWrongOwnersActiveRunsStatusesGenerationsAndHolds() = runBlocking {
        val run = checkNotNull(dao.runRow(runId))
        val request = checkNotNull(dao.requestRow("request"))
        val session = checkNotNull(sessions.getById("session"))
        assertRejected(owner = "stale-owner")
        assertRejected(selectedRunId = "missing-run")
        assertRejected(sessionId = "other")

        for (changed in listOf(
            request.copy(activeRunId = "replacement"), request.copy(activeRunId = null),
            request.copy(status = "INTERRUPTED"), request.copy(generation = request.generation + 1),
            request.copy(sessionId = "other")
        )) {
            dao.updateRequestRow(changed)
            assertRejected()
            dao.updateRequestRow(request)
        }
        for (changed in listOf(
            run.copy(ownerFence = "replacement-owner"), run.copy(status = "INTERRUPTED"),
            run.copy(generation = run.generation + 1), run.copy(sessionId = "other"),
            run.copy(requestId = "missing-request")
        )) {
            dao.updateRunRow(changed)
            assertRejected(owner = run.ownerFence)
            dao.updateRunRow(run)
        }
        for (changed in listOf(
            session.copy(executionGeneration = session.executionGeneration + 1),
            session.copy(autoDispatchBlockedReason = "PLAN_REJECTED")
        )) {
            sessions.upsert(changed)
            assertRejected()
            sessions.upsert(session)
        }
        assertEquals(initialRows.associateBy { it.id }, allMessages())
    }

    @Test
    fun invalidListsAndForeignNonAssistantOrMissingTargetsNeverPartiallyClearValidPrefixes() = runBlocking {
        val invalid = listOf(
            emptyList(), listOf(target.id, ""), listOf(target.id, " \t\n"),
            listOf(target.id, second.id, target.id), listOf(target.id, second.id, "foreign"),
            listOf(target.id, second.id, "user"), listOf(target.id, second.id, "tool_result"),
            listOf(target.id, second.id, "lowercase-role"), listOf(target.id, second.id, "missing")
        )
        for (ids in invalid) assertRejected(ids = ids)
    }

    @Test
    fun mismatchedStepsRevisionsAndAlreadyCommittedStepsLeaveSnapshotsUntouched() = runBlocking {
        assertRejected(marker = step.copy(step = step.step + 1))
        assertRejected(marker = step.copy(revision = step.revision + 1))
        val old = step
        step = checkNotNull(repository.restartStream(runId, step))
        assertRejected(marker = old)
        val committed = snapshot("committed").copy(toolCallsJson = null)
        assertTrue(repository.commitAssistant(runId, step, committed))
        assertRejected()
        val run = checkNotNull(dao.runRow(runId))
        dao.updateRunRow(run.copy(committedStep = step.step + 1))
        assertRejected()
    }

    @Test
    fun aCurrentStepToolDeclarationPreventsRepairWithoutMutatingMessagesOrLedger() = runBlocking {
        assertTrue(repository.declareTools(runId, step, listOf(RecoveryToolCall("declared", "readFile"))))
        assertRejected()
    }

    @Test
    fun nonemptyCurrentRevisionDraftsIncludingWhitespacePreventRepairWithoutWrites() = runBlocking {
        for (text in listOf("Already visible response", " \n")) {
            assertTrue(repository.saveDraft(runId, step, text, force = true))
            assertRejected()
        }
    }

    @Test
    fun emptyOrStaleDraftsDoNotPreventRepairAndRemainUnchanged() = runBlocking {
        for (draft in listOf(
            RecoveryDraftEntity(runId, step.step, step.revision, "", 1),
            RecoveryDraftEntity(runId, step.step - 1, step.revision, "Earlier step text", 2),
            RecoveryDraftEntity(runId, step.step, step.revision + 1, "Another revision", 3)
        )) {
            dao.storeDraftRow(draft)
            val before = allMessages()
            val ledger = ledger()

            assertTrue(repository.clearThinkingSnapshots(runId, "session", step, listOf(target.id)))

            assertEquals(cleared(before, listOf(target.id)), allMessages())
            assertEquals(ledger, ledger())
            assertEquals(draft, dao.draftRow(runId))
        }
    }

    @Test
    fun completedPreviousStepToolsAllowNextStepRepairWithoutChangingResultsOrLedger() = runBlocking {
        val call = ToolCall("previous-call", "readFile", emptyMap())
        val assistant = snapshot("previous-assistant").copy(toolCallsJson = Json.encodeToString(listOf(call)))
        assertTrue(repository.commitAssistant(runId, step, assistant))
        assertTrue(repository.markToolStarted(runId, call.id))
        val result = AgentMessageEntity("tool_${call.id}", "session", "TOOL", "Complete earlier result", 2,
            toolCallId = call.id, toolName = call.name, toolArgs = "{}", toolActionTitle = "Read earlier file",
            toolStartedAtMs = 10, toolDurationMs = 17)
        assertTrue(repository.commitToolResult(runId, result))
        val first = step
        step = checkNotNull(repository.beginStep(runId))
        val before = allMessages()
        val ledger = ledger()

        assertTrue(repository.clearThinkingSnapshots(runId, "session", step, listOf(assistant.id, target.id)))

        assertEquals(first.step + 1, step.step)
        assertEquals(cleared(before, listOf(assistant.id, target.id)), allMessages())
        assertEquals(result, dao.messageRow(result.id))
        assertEquals(ledger, ledger())
        assertEquals("FINISHED", dao.toolRow(runId, call.id)?.status)
    }

    @Test
    fun realSqliteRepairsMoreThanTwoBatchesWithoutOmittingTargetsOrTouchingOtherRows() = runBlocking {
        val rows = bulkRows(1_803)
        val before = allMessages()
        val ledger = ledger()
        val ids = rows.map { it.id }

        assertTrue(repository.clearThinkingSnapshots(runId, "session", step, ids))

        assertEquals(cleared(before, ids), allMessages())
        assertEquals(ledger, ledger())
        assertEquals(1_803, allMessages().values.count { it.id.startsWith("bulk-") && it.signature == null && it.thinkingBlocksJson == null })
    }

    @Test
    fun missingIdAfterTheFirstBatchBoundaryRejectsBeforeAnyRealSqlUpdate() = runBlocking {
        val rows = bulkRows(901)
        assertRejected(ids = rows.map { it.id } + "missing-at-end")
    }

    @Test
    fun sqliteFailureInTheSecondBatchRollsBackTheFirstBatchAndPropagatesTheNativeError() = runBlocking {
        val rows = bulkRows(901)
        val before = allMessages()
        val ledger = ledger()
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER fail_thinking_snapshot BEFORE UPDATE OF signature, thinkingBlocksJson ON agent_messages
            WHEN OLD.id = 'bulk-0900'
            BEGIN SELECT RAISE(ABORT, 'forced thinking snapshot failure'); END
        """.trimIndent())

        try {
            repository.clearThinkingSnapshots(runId, "session", step, rows.map { it.id })
            fail("A second-batch SQLite failure must propagate")
        } catch (error: SQLiteException) {
            assertTrue(error.message.orEmpty().contains("forced thinking snapshot failure"))
        }

        assertEquals(before, allMessages())
        assertEquals(ledger, ledger())
        assertEquals(target, dao.messageRow(target.id))
    }

    @Test
    fun affectedCountMismatchInTheSecondBatchRollsBackEveryEarlierSnapshotUpdate() = runBlocking {
        val rows = bulkRows(901)
        val before = allMessages()
        val ledger = ledger()
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER skip_thinking_snapshot BEFORE UPDATE OF signature, thinkingBlocksJson ON agent_messages
            WHEN OLD.id = 'bulk-0900'
            BEGIN SELECT RAISE(IGNORE); END
        """.trimIndent())

        try {
            repository.clearThinkingSnapshots(runId, "session", step, rows.map { it.id })
            fail("An affected-count mismatch must abort the complete repair transaction")
        } catch (error: IllegalStateException) {
            assertEquals("Thinking snapshot ownership changed", error.message)
        }

        assertEquals(before, allMessages())
        assertEquals(ledger, ledger())
    }

    @Test
    fun aConcurrentHoldWaitsForAllRepairBatchesAndObservesTheirCommittedSnapshots() = runBlocking {
        val rows = bulkRows(901)
        val ids = rows.map { it.id }
        val expected = cleared(allMessages(), ids)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        beforeSnapshotUpdate.set {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "Snapshot update was not released" }
        }

        try {
            withTimeout(20_000) {
                coroutineScope {
                    val repair = async(Dispatchers.Default) {
                        repository.clearThinkingSnapshots(runId, "session", step, ids)
                    }
                    withTimeout(10_000) { entered.await() }
                    val hold = async(start = CoroutineStart.UNDISPATCHED) {
                        database.withTransaction {
                            assertEquals(expected, allMessages())
                            repository.holdSession("session", "synthetic_hold")
                        }
                    }
                    assertFalse(hold.isCompleted)
                    release.countDown()
                    assertTrue(repair.await())
                    assertTrue(hold.await())
                }
            }
        } finally {
            release.countDown()
            beforeSnapshotUpdate.set(null)
        }

        assertEquals(expected, allMessages())
        assertEquals("synthetic_hold", dao.sessionGate("session")?.autoDispatchBlockedReason)
        assertEquals("INTERRUPTED", dao.runRow(runId)?.status)
        assertNull(dao.ownedRunning(runId, checkNotNull(dao.runRow(runId)).ownerFence))
    }

    @Test
    fun repairQueuedBehindAConcurrentHoldRejectsAfterTheHoldCommitsWithoutClearingAnything() = runBlocking {
        val before = allMessages()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        try {
            withTimeout(20_000) {
                coroutineScope {
                    val hold = async(Dispatchers.Default) {
                        database.withTransaction {
                            assertTrue(repository.holdSession("session", "synthetic_hold"))
                            entered.complete(Unit)
                            release.await()
                        }
                    }
                    withTimeout(10_000) { entered.await() }
                    val repair = async(start = CoroutineStart.UNDISPATCHED) {
                        repository.clearThinkingSnapshots(runId, "session", step, listOf(target.id, second.id))
                    }
                    assertFalse(repair.isCompleted)
                    release.complete(Unit)
                    hold.await()
                    assertFalse(repair.await())
                }
            }
        } finally {
            release.complete(Unit)
        }

        assertEquals(before, allMessages())
        assertEquals("synthetic_hold", dao.sessionGate("session")?.autoDispatchBlockedReason)
        assertEquals("INTERRUPTED", dao.runRow(runId)?.status)
        assertEquals("INTERRUPTED", dao.requestRow("request")?.status)
    }

    private suspend fun assertRejected(
        owner: String? = null,
        selectedRunId: String = runId,
        sessionId: String = "session",
        marker: RecoveryStep = step,
        ids: List<String> = listOf(target.id, second.id)
    ) {
        val before = allMessages()
        val ledger = ledger()

        val fence = owner ?: checkNotNull(dao.runRow(runId)).ownerFence
        assertFalse(dao.clearRecoveryThinkingSnapshots(selectedRunId, fence, sessionId, marker, ids))

        assertEquals(before, allMessages())
        assertEquals(ledger, ledger())
    }

    private suspend fun bulkRows(count: Int): List<AgentMessageEntity> = (0 until count).map {
        snapshot("bulk-${it.toString().padStart(4, '0')}")
    }.also { messages.insertAll(it) }

    private suspend fun allMessages(): Map<String, AgentMessageEntity> =
        (messages.getMessagesBySessionOnce("session") + messages.getMessagesBySessionOnce("other")).associateBy { it.id }

    private suspend fun ledger(): List<Any?> = listOf(
        sessions.getById("session"), sessions.getById("other"), dao.requestRow("request"),
        dao.runRow(runId), dao.runsForRequest("request"), dao.toolsForRequest("request"),
        dao.toolsForRun(runId), dao.draftRow(runId)
    )

    private fun cleared(
        before: Map<String, AgentMessageEntity>,
        ids: List<String>
    ): Map<String, AgentMessageEntity> {
        val selected = ids.toSet()
        return before.mapValues { (id, message) ->
            if (id in selected) message.copy(signature = null, thinkingBlocksJson = null) else message
        }
    }

    private fun session(id: String) = ChatSessionEntity(
        id, "Synthetic session $id", 1, 1, workspacePath = "/synthetic/workspace", executionGeneration = 7
    )

    private fun snapshot(id: String) = AgentMessageEntity(
        id, "session", "ASSISTANT", "Public content $id", 1,
        toolCallsJson = Json.encodeToString(listOf(ToolCall("history-$id", "readFile", emptyMap()))),
        reasoning = "Visible reasoning $id", signature = "Synthetic signature $id",
        thinkingBlocksJson = """[{"type":"thinking","thinking":"Visible reasoning $id","signature":"Synthetic signature $id"},{"type":"redacted_thinking","data":"synthetic"}]""",
        attachmentsJson = "[]", inputTokens = 123, outputTokens = 45, cachedInputTokens = 67,
        contextInputTokens = 234, contextInputBudget = 4_096, contextEstimated = false,
        contextBreakdownJson = "{}", turnDurationMs = 90, modelInputSnapshotJson = "{}",
        continuationOfMessageId = "earlier-$id", continuationDraft = "Earlier visible text"
    )
}
