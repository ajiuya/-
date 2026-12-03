package com.aicode.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.AgentNotificationEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.workspace.domain.model.WorkspaceRef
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
class SessionWorkspaceIdentityRoomTest {
    private lateinit var database: AgentDatabase
    private lateinit var useCase: SessionUseCase
    private val sessions get() = database.chatSessionDao()
    private val messages get() = database.agentMessageDao()
    private val recovery get() = database.agentRecoveryDao()
    private val first = WorkspaceRef.plugin("fixture.first", "backend", "same-workspace")
    private val second = WorkspaceRef.plugin("fixture.second", "backend", "same-workspace")

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java)
            .allowMainThreadQueries().build()
        useCase = SessionUseCase(sessions, messages, database.subAgentInteractionDao(), managementDatabase = database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun samePathAndWorkspaceIdRemainIsolatedAcrossBackendsAndLegacyQueries() = runBlocking {
        val a = bound("a", first).copy(isPinned = true)
        val aChild = bound("a-child", first, "a")
        val b = bound("b", second)
        val third = bound("third", WorkspaceRef(first.backendInstanceId, "different-workspace"))
        val legacy = session("legacy")
        val corrupt = session("corrupt").copy(backendInstanceId = first.backendInstanceId)
        sessions.upsertAll(listOf(a, aChild, b, third, legacy, corrupt))

        assertEquals(listOf(a), useCase.getSessionsOfWorkspace(first).first())
        assertEquals(setOf(a, aChild), sessions.getAllSessionsByWorkspaceRefOnce(first.backendInstanceId, first.workspaceId).toSet())
        assertEquals(listOf(b), useCase.getSessionsOfWorkspace(second).first())
        assertEquals(listOf(legacy), sessions.getRootSessionsByWorkspaceOnce("/same/path"))
        assertEquals(listOf(legacy), sessions.getAllSessionsByWorkspaceOnce("/same/path"))
        assertEquals(a, useCase.getSessionById(a.id, first))
        assertNull(useCase.getSessionById(a.id, second))
        assertNull(useCase.getSessionById(corrupt.id, first))
        assertNull(corrupt.workspaceRef)
        assertTrue(corrupt.hasInvalidWorkspaceIdentity)
        assertNull(corrupt.copy(workspaceId = "workspace", backendInstanceId = "malformed").workspaceRef)
        assertTrue(corrupt.copy(workspaceId = "workspace", backendInstanceId = "malformed").hasInvalidWorkspaceIdentity)
        assertFalse(legacy.hasInvalidWorkspaceIdentity)
        assertEquals(a, useCase.getFirstSessionOfWorkspace(first))
        assertEquals(a, useCase.getMostRecentSessionOfWorkspace(first))
        assertEquals(a, useCase.getEmptySessionOfWorkspace(first))
        assertEquals(legacy, useCase.getEmptySessionOfWorkspace("/same/path"))
    }

    @Test
    fun exactRefDeletionKeepsOtherBackendLegacyAndTheirMessages() = runBlocking {
        val rows = listOf(bound("a", first), bound("child", first, "a"), bound("b", second), session("legacy"))
        sessions.upsertAll(rows)
        rows.forEach { messages.insert(AgentMessageEntity("message-${it.id}", it.id, "USER", it.id, 1)) }

        assertTrue(useCase.deleteSession("a", second).isEmpty())
        assertEquals(listOf("a", "child"), useCase.deleteSession("a", first))
        assertEquals(setOf("b", "legacy"), sessions.getAllOnce().map { it.id }.toSet())
        assertEquals(setOf("message-b", "message-legacy"), messages.getAllOnce().map { it.id }.toSet())
        assertEquals(1, useCase.deleteSessionsByWorkspace(second))
        assertEquals(listOf(rows.last()), sessions.getAllOnce())
        assertEquals(listOf("message-legacy"), messages.getAllOnce().map { it.id })
    }

    @Test
    fun scopedDeletionRejectsAMixedIdentitySubtreeWithoutDetachingOrDeletingAnyMember() = runBlocking {
        val original = listOf(bound("root", first), bound("foreign-child", second, "root"))
        sessions.upsertAll(original)
        val input = AgentMessageEntity("input", "root", "USER", "keep", 1)
        messages.insert(input)

        expectFailure(SessionManagementFailure.CHANGED) { useCase.deleteSession("root", first) }
        expectFailure(SessionManagementFailure.CHANGED) { useCase.deleteSessionsByWorkspace(first) }

        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        assertEquals(input, messages.getMessageById(input.id))
    }

    @Test
    fun nativePathDeletionDoesNotRemoveAnyRefBoundRowsAtTheSamePath() = runBlocking {
        val plugin = bound("plugin", first)
        val legacy = session("legacy")
        sessions.upsertAll(listOf(plugin, legacy))
        messages.insertAll(listOf(
            AgentMessageEntity("plugin-input", plugin.id, "USER", "keep", 1),
            AgentMessageEntity("legacy-input", legacy.id, "USER", "delete", 1)
        ))

        assertEquals(1, useCase.deleteSessionsByWorkspace("/same/path"))

        assertEquals(listOf(plugin), sessions.getAllOnce())
        assertEquals(listOf("plugin-input"), messages.getAllOnce().map { it.id })
    }

    @Test
    fun domainAndFactoriesPreserveIdentityWorkflowAndExistingSessionFields() {
        val parent = bound("parent", first).copy(
            workflowId = "workflow", workflowState = "{\"step\":2}", executionGeneration = 91,
            autoDispatchBlockedReason = "PLAN_REJECTED", goal = "keep", goalStatus = "PAUSED",
            goalTurnCount = 5, totalInputTokens = 51, totalOutputTokens = 23, lastInputTokens = 17,
            providerId = "provider", model = "parent-model", reasoningEffort = "HIGH", isPinned = true
        )
        assertEquals(parent, ChatSessionEntity.fromDomain(parent.toDomain()))
        val root = useCase.newSessionEntity(first, "/same/path", workflowId = "workflow", workflowState = "state")
        assertEquals(first, root.workspaceRef)
        assertEquals("workflow", root.workflowId)
        assertEquals("state", root.workflowState)
        val child = useCase.newSubSessionEntity("Child", parent.id, parent, "coder", model = "override")
        assertEquals(first, child.workspaceRef)
        assertEquals(parent.workflowId, child.workflowId)
        assertEquals(parent.workflowState, child.workflowState)
        assertEquals(parent.id, child.parentId)
        assertEquals("coder", child.subagentType)
        assertEquals(parent.providerId, child.providerId)
        assertEquals("override", child.model)
        assertEquals("HIGH", child.reasoningEffort)
        assertEquals(0L, child.executionGeneration)
        assertNull(child.autoDispatchBlockedReason)
        val native = useCase.newSessionEntity("/same/path")
        assertNull(native.workspaceRef)
        assertNull(native.workflowId)
        assertNull(native.workflowState)
        assertFalse(native.toDomain().hasInvalidWorkspaceIdentity)
        for (invalid in listOf(
            parent.copy(workspaceId = null),
            parent.copy(backendInstanceId = "malformed"),
            parent.copy(workspaceId = " ")
        )) {
            val domain = invalid.toDomain()
            assertNull(domain.workspaceRef)
            assertTrue(domain.hasInvalidWorkspaceIdentity)
            assertTrue(runCatching { ChatSessionEntity.fromDomain(domain) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun workflowUpdatesRequireExactRefGenerationWorkflowAndNoPersistentHold() = runBlocking {
        val row = bound("a", first).copy(workflowId = "workflow", workflowState = "original", totalInputTokens = 71)
        sessions.upsert(row)
        assertFalse(useCase.updateWorkflowState(row.id, second, 3, "workflow", "wrong-source"))
        assertFalse(useCase.updateWorkflowState(row.id, first, 2, "workflow", "stale"))
        assertFalse(useCase.updateWorkflowState(row.id, first, 3, "other-workflow", "wrong-workflow"))
        assertEquals(row, sessions.getById(row.id))
        assertTrue(useCase.updateWorkflowState(row.id, first, 3, "workflow", "next"))
        assertEquals(row.copy(workflowState = "next"), sessions.getById(row.id))
        sessions.upsert(row.copy(autoDispatchBlockedReason = "PLAN_REJECTED"))
        assertFalse(useCase.updateWorkflow(row.id, first, 3, "replacement", "state"))
        assertFalse(useCase.updateWorkflowState(row.id, first, 3, "workflow", "state"))
        assertEquals(row.copy(autoDispatchBlockedReason = "PLAN_REJECTED"), sessions.getById(row.id))
        sessions.upsert(row)
        assertFalse(useCase.updateWorkflow(row.id, first, 4, null, null))
        assertTrue(useCase.updateWorkflow(row.id, first, 3, "replacement", "bound"))
        assertEquals(row.copy(workflowId = "replacement", workflowState = "bound"), sessions.getById(row.id))
    }

    @Test
    fun associationRequiresTheWholeLegacySubtreeAndPreservesAllOtherValues() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original + session("unselected"))
        val input = AgentMessageEntity("input", "child", "USER", "keep", 77, modelInputSnapshotJson = "{\"frozen\":1}")
        messages.insert(input)

        assertEquals(listOf("root", "child", "grandchild"), associate(original))

        original.forEach {
            assertEquals(it.copy(backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId,
                executionGeneration = it.executionGeneration + 1), sessions.getById(it.id))
        }
        assertEquals(session("unselected"), sessions.getById("unselected"))
        assertEquals(input, messages.getMessageById(input.id))
        expectFailure(SessionManagementFailure.CHANGED) { associate(original) }
    }

    @Test
    fun associationRejectsIncompleteStaleOrChangedTreesWithoutPartialWrites() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val expected = original.associate { it.id to it.executionGeneration }
        for (invalid in listOf(expected - "grandchild", expected + ("extra" to 3L), expected + ("child" to 2L))) {
            expectFailure(SessionManagementFailure.CHANGED) {
                useCase.associateLegacySessions(setOf("root"), "/same/path", invalid, first)
            }
            assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        }
        sessions.upsert(session("late", "grandchild"))
        expectFailure(SessionManagementFailure.CHANGED) { associate(original) }
        sessions.delete("late")
        expectFailure(SessionManagementFailure.CHANGED) {
            useCase.associateLegacySessions(setOf("root"), "/wrong/path", expected, first)
        }
        sessions.upsert(original[1].copy(workspacePath = "/other/path"))
        expectFailure(SessionManagementFailure.CHANGED) { associate(original) }
        sessions.upsert(original[1].copy(backendInstanceId = second.backendInstanceId, workspaceId = second.workspaceId))
        expectFailure(SessionManagementFailure.CHANGED) { associate(original) }
        sessions.upsert(original[1])
        expectFailure(SessionManagementFailure.ROOT_REQUIRED) {
            useCase.associateLegacySessions(setOf("child"), "/same/path", expected, first)
        }
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
    }

    @Test
    fun associationRefusesHoldsPendingRequestsRunningRunsAndUndeliveredNotifications() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        sessions.upsert(original[1].copy(autoDispatchBlockedReason = "PLAN_REJECTED"))
        expectFailure(SessionManagementFailure.BUSY) { associate(original) }
        assertEquals("PLAN_REJECTED", sessions.getById("child")?.autoDispatchBlockedReason)
        sessions.upsert(original[1])
        for (status in listOf("QUEUED", "RUNNING", "AWAITING_CONFIRMATION", "INTERRUPTED", "FAILED")) {
            recovery.insertRequestRow(RecoveryRequestEntity(status, "grandchild", 3, "queue-owner", "input-$status", 1,
                "{}", status, null, 0, 0, 0, 1, 1))
            expectFailure(SessionManagementFailure.BUSY) { associate(original) }
            recovery.deleteSessionRequestRows("grandchild")
        }
        recovery.insertRunRow(RecoveryRunEntity("run", "orphan-request", "child", 3, "owner", "RUNNING", 0, 0, 0, 1, 1, null))
        expectFailure(SessionManagementFailure.BUSY) { associate(original) }
        recovery.deleteSessionRunRows("child")
        database.agentNotificationDao().insertIgnore(AgentNotificationEntity(sessionId = "child", generation = 3,
            eventKey = "pending", payloadJson = "{}", createdAt = 1, requiresConfirmation = true))
        expectFailure(SessionManagementFailure.BUSY) { associate(original) }
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
    }

    @Test
    fun associationOverflowOrLateSqlFailureRollsBackTheWholeTree() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val overflow = original.map { if (it.id == "grandchild") it.copy(executionGeneration = Long.MAX_VALUE) else it }
        sessions.upsertAll(overflow)
        expectFailure(SessionManagementFailure.CHANGED) { associate(overflow) }
        assertEquals(overflow.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        sessions.upsertAll(original)
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_association BEFORE UPDATE OF backendInstanceId ON chat_sessions
            WHEN NEW.id = 'grandchild'
            BEGIN SELECT RAISE(ABORT, 'forced association failure'); END
        """.trimIndent())

        val failure = runCatching { associate(original) }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("forced association failure"))
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
    }

    @Test
    fun movingBoundSessionsRequiresBothRefsAndHoldsTheEntireTreeUntilExactCompletion() = runBlocking {
        val original = legacyTree().map { it.copy(backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId,
            workflowId = "workflow", workflowState = "state") }
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("root"))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.moveForManagement(snapshot, "/target") {} }
        expectFailure(SessionManagementFailure.CHANGED) { useCase.moveForManagement(snapshot, "/target", second, second) {} }
        expectFailure(SessionManagementFailure.INVALID_TARGET) { useCase.moveForManagement(snapshot, "/target", first, null) {} }
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })

        useCase.moveForManagement(snapshot, "/target", first, second) {}

        original.forEach {
            assertEquals(it.copy(workspacePath = "/target", backendInstanceId = second.backendInstanceId,
                workspaceId = second.workspaceId, executionGeneration = 4, autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), sessions.getById(it.id))
        }
        val pending = useCase.managementSnapshot(setOf("root"))
        assertFalse(useCase.updateWorkflowState("root", second, 4, "workflow", "cannot-progress"))
        useCase.finishMoveForManagement(pending)
        original.forEach {
            assertEquals(it.copy(workspacePath = "/target", backendInstanceId = second.backendInstanceId,
                workspaceId = second.workspaceId, executionGeneration = 4), sessions.getById(it.id))
        }
        assertTrue(useCase.getSessionsOfWorkspace(first).first().isEmpty())
        assertEquals(listOf("root"), useCase.getSessionsOfWorkspace(second).first().map { it.id })
    }

    @Test
    fun multipleRootsFromDifferentRefsAndLegacyAtTheSamePathMoveToOneExactTargetAtomically() = runBlocking {
        val original = listOf(bound("first-root", first), bound("first-child", first, "first-root"),
            bound("second-root", second), bound("second-child", second, "second-root"), session("legacy-root"))
        val target = WorkspaceRef.plugin("fixture.target", "backend", "target-workspace")
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("first-root", "second-root", "legacy-root"))

        useCase.moveForManagement(snapshot, "/target", target) {}

        original.forEach {
            assertEquals(it.copy(workspacePath = "/target", backendInstanceId = target.backendInstanceId,
                workspaceId = target.workspaceId, executionGeneration = 4, autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), sessions.getById(it.id))
        }
        assertTrue(useCase.getSessionsOfWorkspace(first).first().isEmpty())
        assertTrue(useCase.getSessionsOfWorkspace(second).first().isEmpty())
        assertTrue(sessions.getRootSessionsByWorkspaceOnce("/same/path").isEmpty())
        assertEquals(setOf("first-root", "second-root", "legacy-root"), useCase.getSessionsOfWorkspace(target).first().map { it.id }.toSet())
    }

    @Test
    fun mixedSourceMoveFailureRollsBackAllRootsChildrenAndGenerations() = runBlocking {
        val original = listOf(bound("first-root", first), bound("first-child", first, "first-root"),
            bound("second-root", second), bound("second-child", second, "second-root"))
        val target = WorkspaceRef.plugin("fixture.target", "backend", "target-workspace")
        sessions.upsertAll(original)
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_mixed_move BEFORE UPDATE OF workspaceId ON chat_sessions
            WHEN NEW.id = 'second-child'
            BEGIN SELECT RAISE(ABORT, 'forced mixed move failure'); END
        """.trimIndent())
        val snapshot = useCase.managementSnapshot(setOf("first-root", "second-root"))

        val failure = runCatching { useCase.moveForManagement(snapshot, "/target", target) {} }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("forced mixed move failure"))
        assertEquals(original.associateBy { it.id }, sessions.getAllOnce().associateBy { it.id })
        assertTrue(useCase.getSessionsOfWorkspace(target).first().isEmpty())
    }

    @Test
    fun providerPropagationDoesNotCrossAChildWithTheSamePathButDifferentRef() = runBlocking {
        val parent = bound("parent", first)
        val same = bound("same", first, parent.id)
        val foreign = bound("foreign", second, parent.id)
        sessions.upsertAll(listOf(parent, same, foreign))

        assertEquals(setOf("parent", "same"), useCase.updateProviderModelWithDirectChildren(parent.id, "new-provider", "new-model").toSet())

        assertEquals(parent.copy(providerId = "new-provider", model = "new-model"), sessions.getById(parent.id))
        assertEquals(same.copy(providerId = "new-provider", model = "new-model"), sessions.getById(same.id))
        assertEquals(foreign, sessions.getById(foreign.id))
    }

    @Test
    fun scopedSearchKeepsLiteralEscapingStableOrderAndLimitsWithoutLeakingSamePathSources() = runBlocking {
        sessions.upsertAll(listOf(bound("a", first), bound("b", second), session("legacy"),
            bound("other-workspace", WorkspaceRef(first.backendInstanceId, "other-workspace"))))
        messages.insertAll(listOf(
            AgentMessageEntity("a-old", "a", "USER", "literal !%_", 9),
            AgentMessageEntity("a-a", "a", "USER", "literal !%_", 10),
            AgentMessageEntity("a-z", "a", "ASSISTANT", "literal !%_", 10),
            AgentMessageEntity("b", "b", "ASSISTANT", "literal !%_", 11),
            AgentMessageEntity("legacy", "legacy", "USER", "literal !%_", 12),
            AgentMessageEntity("other-workspace", "other-workspace", "USER", "literal !%_", 13),
            AgentMessageEntity("compacted", "a", "USER", "literal !%_", 14, isCompacted = true),
            AgentMessageEntity("summary", "a", "ASSISTANT", "literal !%_", 15, isContextSummary = true),
            AgentMessageEntity("marker", "a", "ASSISTANT", "literal !%_", 16, isCompactionMarker = true),
            AgentMessageEntity("tool", "a", "TOOL", "literal !%_", 17),
            AgentMessageEntity("wildcards", "a", "USER", "literal abc", 18)
        ))

        val exact = messages.searchInWorkspaceRef(first.backendInstanceId, first.workspaceId, "!!!%!_", 100)

        assertEquals(listOf("a-z", "a-a", "a-old"), exact.map { it.messageId })
        assertTrue(exact.all { it.workspacePath == "/same/path" && it.sessionId == "a" })
        assertEquals(listOf("b"), messages.searchInWorkspaceRef(second.backendInstanceId, second.workspaceId, "!!!%!_", 100).map { it.messageId })
        assertEquals(listOf("legacy"), messages.searchInWorkspace("/same/path", "!!!%!_", 100).map { it.messageId })
        assertEquals(listOf("a-z"), messages.searchInWorkspaceRef(first.backendInstanceId, first.workspaceId, "!!!%!_", 1).map { it.messageId })
        assertTrue(messages.searchInWorkspaceRef(first.backendInstanceId, first.workspaceId, "literal", -1).isEmpty())
        messages.insertAll((1..501).map { AgentMessageEntity("many-$it", "a", "USER", "many", it.toLong()) })
        assertEquals(500, messages.searchInWorkspaceRef(first.backendInstanceId, first.workspaceId, "many", Int.MAX_VALUE).size)
    }

    private suspend fun associate(rows: List<ChatSessionEntity>) = useCase.associateLegacySessions(
        setOf("root"), "/same/path", rows.associate { it.id to it.executionGeneration }, first
    )

    private suspend fun expectFailure(expected: SessionManagementFailure, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected $expected, got $error", error is SessionManagementException)
        assertEquals(expected, (error as SessionManagementException).failure)
    }

    private fun legacyTree() = listOf(session("root"), session("child", "root"), session("grandchild", "child"))
    private fun bound(id: String, ref: WorkspaceRef, parent: String? = null) = session(id, parent).copy(
        backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId
    )
    private fun session(id: String, parent: String? = null) = ChatSessionEntity(
        id, id, 1, 2, "/same/path", parentId = parent, executionGeneration = 3
    )
}
