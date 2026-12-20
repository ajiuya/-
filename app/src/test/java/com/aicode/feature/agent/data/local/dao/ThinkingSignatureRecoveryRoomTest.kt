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
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.domain.model.ModelInputSnapshot
import com.aicode.feature.agent.domain.recovery.ChildStreamBinding
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.recovery.RecoveryToolCall
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.workspace.domain.model.WorkspaceRef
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
    private val interactions get() = database.subAgentInteractionDao()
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
    fun ordinaryChildReservesOnceAndRequiresItsOriginalInputAndSnapshotBeforeSending() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        assertNull(repository.reserveStreamContinuation(runId, step, "child-input", "saved", emptySet(), 3, 4))
        assertChildRejected(child.copy(startId = "missing"))
        assertChildRejected(child.copy(spawnId = "unexpected"))
        val reserved = assertChildReserved(child)

        val input = checkNotNull(dao.messageRow("child-input"))
        for (changed in listOf(
            input.copy(content = "Changed request"), input.copy(modelInputSnapshotJson = null),
            input.copy(modelInputSnapshotJson = Json.encodeToString(ModelInputSnapshot(input.content)))
        )) {
            dao.storeMessageRow(changed)
            assertChildRejected(child, reserved)
        }
        messages.deleteMessageById(input.id)
        assertChildRejected(child, reserved)
    }

    @Test
    fun firstDispatchRequiresItsExactParentSpawnAndCannotCarryNotificationSequences() = runBlocking {
        val child = startChildStream(RecoveryOrigin.NOTIFICATION)
        assertChildRejected(child.copy(spawnId = null))
        assertChildRejected(child.copy(spawnId = "missing"))
        val request = checkNotNull(dao.requestRow("child-request"))
        val payload = checkNotNull(repository.payload(request.id))
        dao.updateRequestRow(request.copy(payloadJson = Json.encodeToString(payload.copy(notificationSeqs = listOf(9L)))))
        assertChildRejected(child)
        dao.updateRequestRow(request)
        val reserved = assertChildReserved(child)

        val start = checkNotNull(interactions.getById(child.startId))
        val spawn = checkNotNull(interactions.getById(checkNotNull(child.spawnId)))
        for (changed in listOf(
            spawn.copy(origin = "USER"), spawn.copy(kind = "MESSAGE_FROM_PARENT"),
            spawn.copy(content = "Different dispatch"), spawn.copy(timestamp = start.timestamp + 1)
        )) {
            replaceChildInteractions(start, changed)
            assertChildRejected(child, reserved)
        }
    }

    @Test
    fun cardRequiresTheAcceptedUserInstructionBoundToBothPayloadAndStart() = runBlocking {
        val child = startChildStream(RecoveryOrigin.CARD)
        val start = checkNotNull(interactions.getById(child.startId))
        val instruction = checkNotNull(interactions.getById(checkNotNull(start.instructionId)))
        replaceChildInteractions(start.copy(instructionId = "another-instruction"), instruction)
        assertChildRejected(child)
        replaceChildInteractions(start, instruction)
        val reserved = assertChildReserved(child)

        for (changed in listOf(
            instruction.copy(id = "unbound"), instruction.copy(origin = "PARENT"),
            instruction.copy(content = "Different instruction"), instruction.copy(kind = "MESSAGE_FROM_SUB")
        )) {
            replaceChildInteractions(start, changed)
            assertChildRejected(child, reserved)
        }
    }

    @Test
    fun childStartMustBeTheSystemEventForThisRunGenerationAndInstruction() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        val start = checkNotNull(interactions.getById(child.startId))
        assertTrue(repository.isChildStreamCurrent(runId, child))
        for (changed in listOf(
            start.copy(runId = "another-run"), start.copy(origin = "USER"), start.copy(kind = "SPAWNED"),
            start.copy(generation = checkNotNull(start.generation) + 1), start.copy(instructionId = "unexpected")
        )) {
            replaceChildInteractions(changed)
            assertChildRejected(child)
        }
    }

    @Test
    fun reservedChildRechecksParentGenerationWorkspaceAndSessionGatesBeforeSending() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        val reserved = assertChildReserved(child)
        val parent = checkNotNull(sessions.getById("session"))
        val sub = checkNotNull(sessions.getById("child"))
        val other = WorkspaceRef.nativeLocal("another-profile", parent.workspacePath)
        for (changed in listOf(
            parent.copy(executionGeneration = parent.executionGeneration + 1),
            parent.copy(backendInstanceId = other.backendInstanceId), parent.copy(workspaceId = "/another/workspace"),
            parent.copy(workspacePath = "/another/workspace"), parent.copy(autoDispatchBlockedReason = "USER_STOPPED"),
            sub.copy(goalStatus = "ACTIVE"), sub.copy(workflowId = "external")
        )) {
            sessions.upsert(changed)
            assertChildRejected(child, reserved)
            sessions.upsert(if (changed.id == parent.id) parent else sub)
        }
        assertTrue(repository.isChildStreamCurrent(runId, child))
    }

    @Test
    fun childCannotSendAfterCompletedToolEvidenceIsLost() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        val call = ToolCall("child-call", "readFile", emptyMap())
        val assistant = AgentMessageEntity("child-assistant", "child", "ASSISTANT", "", 1,
            toolCallsJson = Json.encodeToString(listOf(call)))
        val ids = setOf(call.id)
        assertTrue(repository.commitAssistant(runId, step, assistant))
        assertTrue(repository.markToolStarted(runId, call.id))
        assertFalse(repository.isChildStreamCurrent(runId, child, ids))
        val result = AgentMessageEntity("tool_${call.id}", "child", "TOOL", "result", 2,
            toolCallId = call.id, toolName = call.name)
        assertTrue(repository.commitToolResult(runId, result))
        step = checkNotNull(repository.beginStep(runId))
        checkNotNull(repository.reserveStreamContinuation(runId, step, "child-input", "", ids, 3, 1, child))
        assertTrue(repository.isChildStreamCurrent(runId, child, ids))
        assertFalse(repository.isChildStreamCurrent(runId, child, emptySet()))
        dao.storeMessageRow(result.copy(isContextExcluded = true))
        assertFalse(repository.isChildStreamCurrent(runId, child, ids))
        dao.storeMessageRow(result)
        messages.deleteMessageById(assistant.id)
        assertFalse(repository.isChildStreamCurrent(runId, child, ids))
    }

    @Test
    fun deletionBeforeSessionRemovalBlocksContinuationEvenWithoutARunId() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        val start = checkNotNull(interactions.getById(child.startId))
        val deleted = start.copy(id = "deletion", kind = "DELETED", origin = "PARENT", runId = null,
            timestamp = start.timestamp + 1)
        replaceChildInteractions(start, deleted)
        assertTrue(repository.isCurrent(runId))
        assertChildRejected(child)
        replaceChildInteractions(start, deleted.copy(generation = checkNotNull(start.generation) - 1))
        val reserved = assertChildReserved(child)
        replaceChildInteractions(start, deleted)
        assertChildRejected(child, reserved)
    }

    @Test
    fun sameRunTerminalEventsOrAStoppedChildBlockSendingAndFurtherReservations() = runBlocking {
        val child = startChildStream(RecoveryOrigin.USER)
        val start = checkNotNull(interactions.getById(child.startId))
        val stop = start.copy(id = "stop", kind = "STOPPED", origin = "PARENT", timestamp = start.timestamp + 1)
        assertTrue(interactions.insertIgnore(stop.copy(runId = "previous-run")) != -1L)
        val reserved = assertChildReserved(child)

        for (terminal in listOf(
            stop, stop.copy(kind = "FAILED", origin = "SUB"), stop.copy(kind = "COMPLETED", origin = "SUB"),
            stop.copy(kind = "INTERRUPTED", origin = "SYSTEM")
        )) {
            replaceChildInteractions(start, terminal)
            assertTrue(repository.isCurrent(runId))
            assertChildRejected(child, reserved)
        }
        replaceChildInteractions(start)
        assertTrue(repository.isChildStreamCurrent(runId, child))
        assertTrue(repository.holdSession(start.subSessionId, "USER_STOPPED"))
        assertFalse(repository.isCurrent(runId))
        assertChildRejected(child, reserved)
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

    private suspend fun startChildStream(origin: RecoveryOrigin): ChildStreamBinding {
        val workspace = WorkspaceRef.nativeLocal("profile", "/synthetic/workspace")
        val parent = session("session").copy(workspacePath = workspace.workspaceId,
            backendInstanceId = workspace.backendInstanceId, workspaceId = workspace.workspaceId)
        val sub = parent.copy(id = "child", parentId = parent.id, subagentType = "tester", executionGeneration = 3)
        sessions.upsertAll(listOf(parent, sub))
        val binding = ChildStreamBinding("start", "spawn".takeIf { origin == RecoveryOrigin.NOTIFICATION })
        val payload = RecoveryRequestPayload("Child request", sub.workspacePath,
            modelRequest = if (origin == RecoveryOrigin.USER) "Child request\n\nSelected code" else "Child request",
            origin = origin, subAgentInstructionId = "instruction".takeIf { origin == RecoveryOrigin.CARD })
        val request = repository.enqueue(sub.id, payload, "local", "child-request", "child-input")
        val run = checkNotNull(repository.claim(request.id, request.environment))
        runId = run.id
        val start = SubAgentInteractionEntity(binding.startId, parent.id, sub.id, "STARTED", "", run.createdAt,
            instructionId = payload.subAgentInstructionId, generation = run.generation,
            parentGeneration = parent.executionGeneration, runId = runId)
        val sourceId = binding.spawnId ?: payload.subAgentInstructionId
        if (sourceId != null) {
            val spawn = binding.spawnId != null
            val source = start.copy(id = sourceId, kind = if (spawn) "SPAWNED" else "MESSAGE_FROM_PARENT",
                content = payload.request, timestamp = start.timestamp - 1, origin = if (spawn) "PARENT" else "USER",
                instructionId = null, runId = null)
            assertTrue(interactions.insertIgnore(source) != -1L)
        }
        assertTrue(interactions.insertIgnore(start) != -1L)
        val input = AgentMessageEntity(request.inputMessageId, sub.id, "USER", payload.request, run.createdAt)
        assertTrue(repository.commitInput(runId, input))
        val snapshot = Json.encodeToString(ModelInputSnapshot(payload.modelRequest))
        assertEquals(snapshot, repository.freezeInputSnapshot(runId, snapshot))
        step = checkNotNull(repository.beginStep(runId))
        assertTrue(repository.saveDraft(runId, step, "saved", force = true))
        return binding
    }

    private suspend fun replaceChildInteractions(vararg rows: SubAgentInteractionEntity) {
        interactions.deleteByParent("session")
        assertTrue(interactions.insertAllIgnore(rows.toList()).none { it == -1L })
    }

    private suspend fun assertChildReserved(child: ChildStreamBinding): RecoveryStep {
        assertTrue(repository.isChildStreamCurrent(runId, child))
        assertNull(repository.reserveStreamContinuation(runId, step, "child-input", "changed", emptySet(), 3, 4, child))
        val reserved = checkNotNull(repository.reserveStreamContinuation(runId, step, "child-input", "saved", emptySet(), 3, 4, child))
        assertEquals(step.copy(revision = step.revision + 1), reserved)
        assertNull(repository.reserveStreamContinuation(runId, step, "child-input", "saved", emptySet(), 3, 4, child))
        assertTrue(repository.isChildStreamCurrent(runId, child))
        val request = checkNotNull(dao.requestRow("child-request"))
        assertEquals(1, request.continuationCount)
        assertEquals(4L, request.continuationOutputTokens)
        assertEquals(5L, request.continuationChars)
        val draft = checkNotNull(dao.draftRow(runId))
        assertEquals("saved", draft.text)
        assertEquals(reserved.revision, draft.revision)
        return reserved
    }

    private suspend fun assertChildRejected(child: ChildStreamBinding, marker: RecoveryStep = step) {
        val run = checkNotNull(dao.runRow(runId))
        val request = checkNotNull(dao.requestRow(run.requestId))
        val draft = checkNotNull(dao.draftRow(runId))
        assertEquals(marker, RecoveryStep(run.step, run.revision))
        assertFalse(repository.isChildStreamCurrent(runId, child))
        assertNull(repository.reserveStreamContinuation(runId, marker, "child-input", "saved", emptySet(), 3, 4, child))
        assertEquals(request, dao.requestRow(run.requestId))
        assertEquals(run, dao.runRow(runId))
        assertEquals(draft, dao.draftRow(runId))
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
