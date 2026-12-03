package com.aicode.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.AgentNotificationEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.CheckpointEntity
import com.aicode.feature.agent.data.local.entity.CheckpointFileSnapshotEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class SessionManagementRoomTest {
    private lateinit var database: AgentDatabase
    private lateinit var useCase: SessionUseCase
    private val sessions get() = database.chatSessionDao()
    private val messages get() = database.agentMessageDao()
    private val recovery get() = database.agentRecoveryDao()
    private val original = listOf(
        session("root").copy(isPinned = true, totalInputTokens = 71, totalOutputTokens = 29, lastInputTokens = 13,
            goal = "keep", goalStatus = "PAUSED", goalTurnCount = 4, goalStartInputTokens = 7),
        session("child", "root"), session("grandchild", "child"), session("other")
    )

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java)
            .allowMainThreadQueries().build()
        sessions.upsertAll(original)
        useCase = SessionUseCase(sessions, messages, database.subAgentInteractionDao(), managementDatabase = database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun movePreservesRecursiveTreeAuditAndMessagesAndOnlyDropsCheckpointMetadata() = runBlocking {
        val audit = AgentMessageEntity("audit", "child", "TOOL", "result", 45, toolCallId = "call",
            toolName = "editFile", toolActionTitle = "Change file", toolStartedAtMs = 41, toolDurationMs = 4)
        messages.insert(audit)
        val checkpoint = CheckpointEntity("checkpoint", "child", "input", "request", 11)
        database.checkpointDao().insertCheckpoint(checkpoint)
        database.checkpointDao().insertFileSnapshot(CheckpointFileSnapshotEntity(
            id = "snapshot", checkpointId = checkpoint.id, filePath = "/source/keep.kt", changeType = "EDIT",
            snapshotRelativePath = "child/backup", fingerprint = "hash"
        ))
        val snapshot = useCase.managementSnapshot(setOf("root"))
        assertEquals(setOf("root", "child", "grandchild"), snapshot.ids)
        var validated = 0
        useCase.moveForManagement(snapshot, "/target") { validated++ }
        assertEquals(2, validated)
        val moved = useCase.managementSnapshot(setOf("root"))
        for (row in snapshot.sessions) {
            assertEquals(row.copy(workspacePath = "/target", executionGeneration = row.executionGeneration + 1,
                autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), sessions.getById(row.id))
        }
        assertEquals(original.last(), sessions.getById("other"))
        assertEquals(audit, messages.getMessageById(audit.id))
        assertTrue(database.checkpointDao().getCheckpointsForSession("child").isEmpty())
        assertTrue(database.checkpointDao().getFileSnapshotsForCheckpoint(checkpoint.id).isEmpty())
        useCase.finishMoveForManagement(moved)
        for (row in snapshot.sessions) {
            assertEquals(row.copy(workspacePath = "/target", executionGeneration = row.executionGeneration + 1), sessions.getById(row.id))
        }
    }

    @Test
    fun cancellationAfterUpdatesRollsBackEveryRootAndDescendant() = runBlocking {
        val snapshot = useCase.managementSnapshot(setOf("root", "other"))
        var validations = 0
        try {
            useCase.moveForManagement(snapshot, "/target") {
                if (++validations == 2) throw CancellationException("cancel transaction")
            }
            error("Move must be cancelled")
        } catch (_: CancellationException) {
            assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        }
    }

    @Test
    fun newDescendantOrChangedGenerationInvalidatesTheWholeSnapshot() = runBlocking {
        val snapshot = useCase.managementSnapshot(setOf("root", "other"))
        sessions.upsert(session("late-child", "grandchild"))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.moveForManagement(snapshot, "/target") {} }
        assertEquals(original.first(), sessions.getById("root"))
        assertEquals(original.last(), sessions.getById("other"))
        sessions.delete("late-child")
        sessions.upsert(original[1].copy(executionGeneration = 8))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.moveForManagement(snapshot, "/target") {} }
        assertEquals(original.first(), sessions.getById("root"))
    }

    @Test
    fun changedParentOrWorkspaceCannotDetachDescendantsFromTheirRoot() = runBlocking {
        val snapshot = useCase.managementSnapshot(setOf("root"))
        sessions.upsert(original[1].copy(workspacePath = "/foreign"))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.moveForManagement(snapshot, "/target") {} }
        sessions.upsert(original[1])
        sessions.upsert(original.first().copy(parentId = "other"))
        expectFailure(SessionManagementFailure.ROOT_REQUIRED) { useCase.moveForManagement(snapshot, "/target") {} }
        assertEquals("/source", sessions.getById("grandchild")?.workspacePath)
    }

    @Test
    fun allUnfinishedCurrentGenerationRequestStatusesBlockBothMoveAndDelete() = runBlocking {
        for (status in listOf("QUEUED", "RUNNING", "AWAITING_CONFIRMATION", "INTERRUPTED", "FAILED")) {
            recovery.insertRequestRow(request(status, "grandchild", status))
            val snapshot = useCase.managementSnapshot(setOf("root", "other"))
            expectFailure(SessionManagementFailure.BUSY) { useCase.moveForManagement(snapshot, "/target") {} }
            expectFailure(SessionManagementFailure.BUSY) { useCase.deleteForManagement(snapshot) {} }
            assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
            recovery.deleteSessionRequestRows("grandchild")
        }
    }

    @Test
    fun orphanRunningRunAndConfirmationNotificationAlsoBlockManagement() = runBlocking {
        recovery.insertRunRow(RecoveryRunEntity("run", "missing-request", "child", 3, "owner", "RUNNING",
            0, 0, 0, 1, 1, null))
        var snapshot = useCase.managementSnapshot(setOf("root"))
        expectFailure(SessionManagementFailure.BUSY) { useCase.moveForManagement(snapshot, "/target") {} }
        recovery.deleteSessionRunRows("child")
        database.agentNotificationDao().insertIgnore(AgentNotificationEntity(sessionId = "child", generation = 3,
            eventKey = "pending", payloadJson = "{}", createdAt = 1, requiresConfirmation = true))
        snapshot = useCase.managementSnapshot(setOf("root"))
        expectFailure(SessionManagementFailure.BUSY) { useCase.deleteForManagement(snapshot) {} }
        assertEquals(original.first(), sessions.getById("root"))
    }

    @Test
    fun moveHoldSurvivesExplicitSendRecoveryClaimAndOtherHoldRequests() = runBlocking {
        val held = original.first().copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING)
        sessions.upsert(held)
        recovery.insertRequestRow(request("pending", "root", "AWAITING_CONFIRMATION"))
        val repository = RecoveryRepository(recovery)
        assertFalse(repository.clearExplicitHold("root"))
        assertFalse(repository.holdSession("root", "PLAN_REJECTED"))
        assertNull(repository.claimPending(RecoveryScope("root", "/source", 3),
            PendingRecoveryTarget("pending", "root", 3, null, emptySet()), "local", true))
        assertNull(recovery.enqueueRequest(request("late", "root", "QUEUED")))
        assertEquals(held, sessions.getById("root"))
        assertTrue(recovery.runsForRequest("pending").isEmpty())
    }

    @Test
    fun anotherHoldIsNotOverwrittenAndCompletionRequiresTheExactMovedTree() = runBlocking {
        sessions.upsert(original[1].copy(autoDispatchBlockedReason = "PLAN_REJECTED"))
        val blocked = useCase.managementSnapshot(setOf("root"))
        expectFailure(SessionManagementFailure.BUSY) { useCase.moveForManagement(blocked, "/target") {} }
        assertEquals("PLAN_REJECTED", sessions.getById("child")?.autoDispatchBlockedReason)
        sessions.upsert(original[1])
        useCase.moveForManagement(useCase.managementSnapshot(setOf("root")), "/target") {}
        val pending = useCase.managementSnapshot(setOf("root"))
        sessions.upsert(checkNotNull(sessions.getById("grandchild")).copy(executionGeneration = 99))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.finishMoveForManagement(pending) }
        assertEquals(WORKSPACE_MOVE_PENDING, sessions.getById("root")?.autoDispatchBlockedReason)
        assertEquals(WORKSPACE_MOVE_PENDING, sessions.getById("child")?.autoDispatchBlockedReason)
    }

    @Test
    fun deletingMultipleRootsRollsBackAllRecordsWhenFinalValidationFails() = runBlocking {
        val input = AgentMessageEntity("input", "child", "USER", "keep", 77)
        messages.insert(input)
        recovery.insertRequestRow(request("complete", "child", "COMPLETED"))
        val snapshot = useCase.managementSnapshot(setOf("root", "other"))
        var validations = 0
        expectFailure(SessionManagementFailure.CHANGED) {
            useCase.deleteForManagement(snapshot) {
                if (++validations == 2) throw SessionManagementException(SessionManagementFailure.CHANGED)
            }
        }
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        assertEquals(input, messages.getMessageById("input"))
        assertEquals("COMPLETED", recovery.requestRow("complete")?.status)
        useCase.deleteForManagement(useCase.managementSnapshot(setOf("root"))) {}
        assertEquals(listOf(original.last()), sessions.getAllOnce())
        assertNull(messages.getMessageById("input"))
        assertNull(recovery.requestRow("complete"))
    }

    @Test
    fun globalSearchEscapesWildcardsUsesStableOrderAndClampsLimits() = runBlocking {
        sessions.upsert(original.last().copy(workspacePath = "/elsewhere"))
        val rows = listOf(
            AgentMessageEntity("a", "root", "USER", "literal !%_", 10),
            AgentMessageEntity("z", "other", "ASSISTANT", "literal !%_", 10),
            AgentMessageEntity("noise", "other", "USER", "literal xabc", 11),
            AgentMessageEntity("tool", "root", "TOOL", "literal !%_", 12),
            AgentMessageEntity("summary", "root", "ASSISTANT", "literal !%_", 13, isContextSummary = true),
            AgentMessageEntity("compacted", "root", "ASSISTANT", "literal !%_", 14, isCompacted = true)
        )
        messages.insertAll(rows)
        val found = messages.searchAllWorkspaces("!!!%!_", 100)
        assertEquals(listOf("z", "a"), found.map { it.messageId })
        assertEquals(listOf("/elsewhere", "/source"), found.map { it.workspacePath })
        assertTrue(messages.searchAllWorkspaces("literal", -1).isEmpty())
        assertEquals(listOf("z"), messages.searchAllWorkspaces("!!!%!_", 1).map { it.messageId })
        messages.insertAll((1..510).map { AgentMessageEntity("many-$it", "root", "USER", "match", it.toLong()) })
        assertEquals(500, messages.searchAllWorkspaces("match", Int.MAX_VALUE).size)
        val counts = messages.getSessionMessageCountsFlow().first().associate { it.sessionId to it.messageCount }
        assertEquals(514, counts["root"])
        assertEquals(2, counts["other"])
        assertEquals(setOf("root", "child", "grandchild", "other"), useCase.getAllSessionsFlow().first().map { it.id }.toSet())
    }

    private suspend fun expectFailure(failure: SessionManagementFailure, block: suspend () -> Unit) {
        try {
            block()
            error("Expected $failure")
        } catch (error: SessionManagementException) {
            assertEquals(failure, error.failure)
        }
    }

    private fun request(id: String, sessionId: String, status: String) = RecoveryRequestEntity(
        id, sessionId, 3, "local", "input-$id", 1, "{}", status, null, 0, 0, 0, 1, 1
    )

    companion object {
        private fun session(id: String, parent: String? = null) = ChatSessionEntity(
            id, id, 2, 9, "/source", providerId = "provider", model = "model", parentId = parent, executionGeneration = 3
        )
    }
}
