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
import com.aicode.feature.agent.data.local.entity.RecoveryDraftEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.data.local.entity.RecoveryToolEntity
import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.subagent.SubAgentInteractionJournal
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    private val local = ProjectMemoryIdentity("local_proot", projectRoot = "/same/path", profileId = "profile")
    private val localRef = WorkspaceRef.nativeLocal(local.profileId, local.projectRoot)
    private val chrootRef = WorkspaceRef.nativeLocal("chroot-profile", local.projectRoot)
    private val sshRef = WorkspaceRef.nativeSsh("example.invalid", 22, "user", local.projectRoot)
    private val pluginPathRef = first.copy(workspaceId = local.projectRoot)
    private val otherPathRef = localRef.copy(workspaceId = "/other/path")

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
        assertEquals(setOf(a, aChild), useCase.getSessionsOfWorkspace(first, rootsOnly = false).first().toSet())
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
    fun localProfilesShareOrderedRootAndChildHistoryButKeepExactStoredRefs() = runBlocking {
        val pinned = bound("proot", localRef).copy(isPinned = true, updatedAt = 10)
        val recent = bound("chroot", chrootRef).copy(updatedAt = 20)
        val child = bound("child", chrootRef, recent.id).copy(updatedAt = 30)
        val isolated = outsideLocalHistory()
        sessions.upsertAll(listOf(recent, pinned, child) + isolated)

        val freshRef = WorkspaceRef.nativeLocal("fresh-profile", local.projectRoot)
        for (ref in listOf(localRef, chrootRef, freshRef)) {
            assertEquals(listOf(pinned, recent), useCase.getSessionsOfWorkspace(ref).first())
            assertEquals(listOf(pinned, child, recent), useCase.getSessionsOfWorkspace(ref, rootsOnly = false).first())
            assertEquals(pinned, useCase.getFirstSessionOfWorkspace(ref))
            assertEquals(recent, useCase.getMostRecentSessionOfWorkspace(ref))
        }
        assertEquals(pinned, useCase.getSessionById(pinned.id, chrootRef))
        assertEquals(recent, useCase.getSessionById(recent.id, localRef))
        assertEquals(child, useCase.getSessionById(child.id, localRef))
        isolated.forEach { assertNull(it.id, useCase.getSessionById(it.id, localRef)) }

        assertEquals(listOf(recent), sessions.getRootSessionsByWorkspaceRefOnce(chrootRef.backendInstanceId, chrootRef.workspaceId))
        assertEquals(listOf(child, recent), sessions.getAllSessionsByWorkspaceRefOnce(chrootRef.backendInstanceId, chrootRef.workspaceId))
        assertEquals(listOf("ssh"), useCase.getSessionsOfWorkspace(sshRef).first().map { it.id })
        assertEquals(listOf("plugin"), useCase.getSessionsOfWorkspace(pluginPathRef).first().map { it.id })
        assertEquals(listOf("other-path"), useCase.getSessionsOfWorkspace(otherPathRef).first().map { it.id })
        assertEquals(listOf("legacy"), sessions.getAllSessionsByWorkspaceOnce(local.projectRoot).map { it.id })
    }

    @Test
    fun localSearchFiltersNewerForeignHitsBeforeApplyingOneLimitAcrossProfiles() = runBlocking {
        val isolated = outsideLocalHistory()
        sessions.upsertAll(listOf(bound("proot", localRef), bound("chroot", chrootRef)) + isolated)
        messages.insertAll(isolated.map { AgentMessageEntity(it.id, it.id, "USER", "needle", 1000) })
        messages.insertAll((1..501).map {
            val sessionId = if (it % 2 == 0) "proot" else "chroot"
            AgentMessageEntity("hit-$it", sessionId, "USER", "needle", it.toLong())
        })

        suspend fun hits(ref: WorkspaceRef, limit: Int) =
            messages.searchInWorkspaceRef(ref.backendInstanceId, ref.workspaceId, "needle", limit).map { it.messageId }

        assertEquals(listOf("hit-501", "hit-500"), hits(localRef, 2))
        assertEquals((501 downTo 2).map { "hit-$it" }, hits(chrootRef, Int.MAX_VALUE))
        assertTrue(hits(localRef, -1).isEmpty())
        assertEquals(listOf("ssh"), hits(sshRef, 10))
        assertEquals(listOf("plugin"), hits(pluginPathRef, 10))
        assertEquals(listOf("other-path"), hits(otherPathRef, 10))
    }

    @Test
    fun localEmptyRootsAreReusedAndRecycledAcrossProfilesWithTheirStoredRefs() = runBlocking {
        val keep = bound("keep", chrootRef).copy(isPinned = true)
        val spare = listOf(bound("spare-proot", localRef).copy(updatedAt = 20), bound("spare-chroot", chrootRef))
        val retained = listOf(
            bound("history", chrootRef), bound("child", chrootRef, "history"),
            bound("child-only", chrootRef), bound("active-child", chrootRef, "child-only"),
            bound("held", chrootRef).copy(autoDispatchBlockedReason = "PLAN_REJECTED"),
            bound("pending", localRef)
        ).map { it.copy(isPinned = true, updatedAt = 30) } + outsideLocalHistory()
        sessions.upsertAll(retained + spare + keep)
        val input = AgentMessageEntity("input", "history", "USER", "keep", 1)
        messages.insert(input)
        messages.insert(input.copy(id = "child-input", sessionId = "active-child"))
        val request = pending("pending")
        recovery.insertRequestRow(request)

        assertFalse(useCase.isSessionEmpty("child-only"))
        assertEquals(keep, useCase.getEmptySessionOfWorkspace(localRef))
        assertEquals(2, useCase.recycleEmptySessions(localRef, keepId = keep.id))
        assertEquals((retained + keep).toSet(), sessions.getAllOnce().toSet())
        assertEquals(1, useCase.recycleEmptySessions(localRef))
        assertNull(useCase.getEmptySessionOfWorkspace(chrootRef))
        assertEquals(retained.toSet(), sessions.getAllOnce().toSet())
        assertEquals(input, messages.getMessageById(input.id))
        assertEquals(request, recovery.requestRow(request.id))
    }

    @Test
    fun childNotificationsKeepTheRunProfileRatherThanTheParentRowsStorageProfile() = runBlocking {
        sessions.upsertAll(listOf(bound("root", localRef), bound("child", localRef, "root")))
        val notices = AgentNotificationCenter(database.agentNotificationDao())
        val journal = SubAgentInteractionJournal(database, notices)
        val repo = RecoveryRepository(database)
        val execution = Json.encodeToString(local.copy(profileId = "chroot-profile"))
        val request = repo.enqueue("child", RecoveryRequestPayload("task", local.projectRoot), execution)
        val run = requireNotNull(repo.claim(request.id, execution))
        journal.record(SubAgentEvent("child", "root", SubAgentEventType.MESSAGE_FROM_SUB, detail = "working"))
        journal.record(SubAgentEvent("child", "root", SubAgentEventType.COMPLETED, detail = "done", runId = run.id))
        val events = notices.peek("root")
        assertEquals(2, events.size)
        assertTrue(events.all { it.matchesProfile(chrootRef.profileId, localRef.profileId) })
        assertTrue(events.none { it.matchesProfile(localRef.profileId, localRef.profileId) })
        repo.discardUnboundNotifications("root", notices, localRef.profileId, localRef.profileId)
        assertEquals(events, notices.peek("root"))
        repo.discardUnboundNotifications("root", notices, chrootRef.profileId, localRef.profileId)
        assertTrue(notices.peek("root").isEmpty())
    }

    @Test
    fun restoreChecksEverySnapshotInRangeAcrossLocalContainerChanges() = runBlocking {
        sessions.upsert(bound("root", localRef))
        val checkpoints = database.checkpointDao()
        val environments = listOf(local, local.copy(profileId = "chroot-profile")).map { Json.encodeToString(it) }
        environments.forEachIndexed { index, environment ->
            val request = pending("root").copy(id = "request-$index", inputMessageId = "input-$index", environment = environment,
                queueOrder = index.toLong() + 1)
            recovery.insertRequestRow(request)
            val checkpoint = CheckpointEntity("cp-$index", "root", request.inputMessageId, "prompt", index.toLong())
            checkpoints.insertCheckpoint(checkpoint)
            checkpoints.insertFileSnapshot(CheckpointFileSnapshotEntity("file-$index", checkpoint.id, "/file", "copy", "MODIFY"))
        }
        assertEquals(environments.toSet(), checkpoints.restoreEnvironments("root", "input-0").toSet())
        assertEquals(listOf(environments.last()), checkpoints.restoreEnvironments("root", "input-1"))
        assertTrue(checkpoints.restoreEnvironments("root", "unrelated").isEmpty())
    }

    @Test
    fun deletingASharedChatByIdRemovesOnlyItsOriginalTreeFromBothProfiles() = runBlocking {
        val first = bound("root", localRef)
        val child = bound("child", localRef, first.id)
        val second = bound("other", chrootRef)
        val rows = listOf(first, child, second)
        sessions.upsertAll(rows)
        messages.insertAll(rows.map { AgentMessageEntity("message-${it.id}", it.id, "USER", it.id, 1) })
        val shared = requireNotNull(useCase.getSessionById(first.id, chrootRef))
        assertEquals(listOf(first.id, child.id), useCase.deleteSession(shared.id))
        for (ref in listOf(localRef, chrootRef)) {
            assertEquals(listOf(second), useCase.getSessionsOfWorkspace(ref, rootsOnly = false).first())
        }
        assertEquals(listOf(second.id), messages.getAllOnce().map { it.sessionId })
    }

    @Test
    fun localWorkspaceDeletionRemovesBothProfileTreesAndOnlyTheirMessages() = runBlocking {
        val shared = listOf(bound("proot", localRef), bound("proot-child", localRef, "proot"),
            bound("chroot", chrootRef), bound("chroot-child", chrootRef, "chroot"))
        val isolated = outsideLocalHistory()
        val rows = shared + isolated
        sessions.upsertAll(rows)
        messages.insertAll(rows.map { AgentMessageEntity("message-${it.id}", it.id, "USER", it.id, 1) })

        assertTrue(useCase.deleteSession("chroot", localRef).isEmpty())
        assertEquals(shared.size, useCase.deleteSessionsByWorkspace(localRef))
        assertEquals(isolated.toSet(), sessions.getAllOnce().toSet())
        assertEquals(isolated.map { "message-${it.id}" }.toSet(), messages.getAllOnce().map { it.id }.toSet())
        assertEquals(0, useCase.deleteSessionsByWorkspace(chrootRef))
    }

    @Test
    fun localWorkspaceDeletionStillRejectsAParentAndChildWithDifferentStoredProfiles() = runBlocking {
        val rows = listOf(bound("root", localRef), bound("child", chrootRef, "root"))
        sessions.upsertAll(rows)

        assertEquals(0, useCase.recycleEmptySessions(localRef))
        expectFailure(SessionManagementFailure.CHANGED) { useCase.deleteSessionsByWorkspace(localRef) }
        expectFailure(SessionManagementFailure.CHANGED) { useCase.deleteSession("root") }
        val notices = AgentNotificationCenter(database.agentNotificationDao())
        val journal = SubAgentInteractionJournal(database, notices)
        val event = SubAgentEvent("child", "root", SubAgentEventType.MESSAGE_FROM_SUB, detail = "unrelated")
        assertTrue(runCatching { journal.record(event) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(notices.peek("root").isEmpty())
        assertEquals(rows.toSet(), sessions.getAllOnce().toSet())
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
    fun explicitAssociationCarriesOnlyVerifiedPendingWorkAndFencesTheOldTree() = runBlocking {
        val original = legacyTree().map { if (it.id == "child") it.copy(executionGeneration = 9) else it }
        sessions.upsertAll(original)
        val request = pending("child").copy(generation = 9, status = "INTERRUPTED", activeRunId = "run")
        val run = RecoveryRunEntity("run", request.id, "child", 9, "old-owner", "INTERRUPTED", 2, 1, 1, 1, 2, 2)
        val draft = RecoveryDraftEntity(run.id, 2, 1, "partial response", 2)
        val tool = RecoveryToolEntity(run.id, "call", "editFile", 1, 0, "UNKNOWN", "assistant", null, 2)
        val waiting = pending("root")
        val later = waiting.copy(id = "later", inputMessageId = "later-input", queueOrder = 2)
        val finished = pending("grandchild").copy(status = "ABANDONED")
        listOf(request, waiting, later, finished).forEach { recovery.insertRequestRow(it) }
        recovery.insertRunRow(run)
        recovery.storeDraftRow(draft)
        recovery.insertToolRows(listOf(tool))
        val snapshot = useCase.managementSnapshot(setOf("root"))
        expectFailure(SessionManagementFailure.BUSY) { associate(original) }
        expectFailure(SessionManagementFailure.BUSY) { useCase.checkManagementReady(snapshot) }
        expectFailure(SessionManagementFailure.BUSY) { useCase.moveForManagement(snapshot, "/other") {} }
        expectFailure(SessionManagementFailure.BUSY) { useCase.deleteForManagement(snapshot) {} }

        assertEquals(original.map { it.id }, associateExplicitly(snapshot))

        original.forEach {
            assertEquals(it.copy(backendInstanceId = localRef.backendInstanceId, workspaceId = localRef.workspaceId,
                executionGeneration = it.executionGeneration + 1), sessions.getById(it.id))
        }
        assertEquals(waiting.copy(generation = 4), recovery.requestRow(waiting.id))
        assertEquals(later.copy(generation = 4), recovery.requestRow(later.id))
        assertEquals(request.copy(generation = 10), recovery.requestRow(request.id))
        assertEquals(finished, recovery.requestRow(finished.id))
        assertEquals(listOf(run.copy(generation = 10)), recovery.runsForRequest(request.id))
        assertNull(recovery.ownedRunning(run.id, run.ownerFence))
        assertNull(recovery.claimRequest(waiting.id, waiting.environment, false, "auto", "new-owner", 3))
        val repository = RecoveryRepository(recovery)
        val scope = RecoveryScope("root", local.projectRoot, 4)
        val item = repository.observePending(scope).first().single { it.request.id == request.id }
        assertEquals(draft.text, item.draft?.text)
        assertEquals(tool.toolCallId, item.unknownTools.single().toolCallId)
        val target = item.pendingTarget()
        assertEquals(10L, target.generation)
        assertNull(repository.claimPending(scope, target.copy(generation = 9), request.environment, true))
        assertNull(repository.claimPending(scope, target, request.environment, false))
        expectFailure(SessionManagementFailure.BUSY) { useCase.checkManagementReady(useCase.managementSnapshot(setOf("root"))) }
        val confirmed = requireNotNull(repository.claimPending(scope, target, request.environment, true))
        assertEquals(draft.text, confirmed.resumeSnapshot?.draftText)
        assertFalse(run.ownerFence == confirmed.ownerFence)
        assertNull(recovery.ownedRunning(run.id, run.ownerFence))
    }

    @Test
    fun explicitAssociationKeepsTheUnstartedCardLinkedToItsExactChild() = runBlocking {
        sessions.upsertAll(legacyTree())
        val interactions = database.subAgentInteractionDao()
        val accepted = SubAgentInteractionEntity("instruction", "root", "child", "MESSAGE_FROM_PARENT", "review", 1,
            origin = "USER", generation = 3, parentGeneration = 3)
        interactions.insertIgnore(accepted)
        val other = accepted.copy(id = "older")
        interactions.insertIgnore(other)
        val payload = RecoveryRequestPayload(accepted.content, local.projectRoot, origin = RecoveryOrigin.CARD,
            subAgentInstructionId = accepted.id)
        recovery.insertRequestRow(pending("child").copy(payloadJson = Json.encodeToString(payload)))
        associateExplicitly(useCase.managementSnapshot(setOf("root")))
        assertEquals(accepted.copy(generation = 4, parentGeneration = 4), interactions.getById(accepted.id))
        assertEquals(other, interactions.getById(other.id))
        val repository = RecoveryRepository(database)
        val scope = RecoveryScope("root", local.projectRoot, 4)
        val item = repository.observePending(scope).first().single()
        assertTrue(repository.abandonPending(scope, item.pendingTarget(), AgentNotificationCenter(database.agentNotificationDao())))
        assertTrue(interactions.hasInstructionResolution("root", "child", accepted.id))
        assertFalse(interactions.hasInstructionResolution("root", "child", other.id))
    }

    @Test
    fun explicitAssociationRejectsMissingDifferentOrIncompleteFrozenIdentityAndInvalidPayload() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("root"))
        val request = pending("grandchild")
        val sibling = pending("root")
        recovery.insertRequestRow(sibling)
        recovery.insertRequestRow(request)
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, capture = null) }
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, WorkspaceRef.nativeLocal("other", local.projectRoot)) }
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, first) }
        for (identity in listOf(local.copy(profileId = ""), local.copy(mode = "unknown"), local.copy(projectRoot = "/different"))) {
            recovery.updateRequestRow(request.copy(environment = Json.encodeToString(identity)))
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, capture = ProjectMemoryCapture(identity) {}) }
        }
        for (invalid in listOf(
            request.copy(environment = "/same/path"), request.copy(environment = "{}"),
            request.copy(environment = Json.encodeToString(local.copy(profileId = "other"))),
            request.copy(payloadJson = "{}"), request.copy(payloadJson = Json.encodeToString(RecoveryRequestPayload("request", "/other"))),
            request.copy(payloadJson = Json.encodeToString(RecoveryRequestPayload("request", local.projectRoot,
                origin = RecoveryOrigin.CARD, subAgentInstructionId = "missing"))),
            request.copy(generation = 2), request.copy(generation = 4), request.copy(status = "QUEUED"),
            request.copy(status = "RUNNING"), request.copy(status = "UNRECOGNIZED"), request.copy(activeRunId = "missing")
        )) {
            recovery.updateRequestRow(invalid)
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
            assertEquals(invalid, recovery.requestRow(request.id))
            assertEquals(sibling, recovery.requestRow(sibling.id))
        }
        val failed = request.copy(status = "FAILED", activeRunId = "run")
        val run = RecoveryRunEntity("run", request.id, request.sessionId, 3, "owner", "FAILED", 0, 0, 0, 1, 2, 2)
        recovery.updateRequestRow(failed)
        recovery.insertRunRow(run)
        for (invalid in listOf(run.copy(generation = 2), run.copy(sessionId = "other"), run.copy(endedAt = null))) {
            recovery.updateRunRow(invalid)
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
            assertEquals(invalid, recovery.runRow(run.id))
            assertEquals(sibling, recovery.requestRow(sibling.id))
        }
        assertEquals(original.toSet(), sessions.getAllOnce().toSet())
        recovery.updateRunRow(run)
        assertEquals(snapshot.ids, associateExplicitly(snapshot).toSet())
        assertEquals(failed.copy(generation = 4), recovery.requestRow(failed.id))
    }

    @Test
    fun idleAssociationNeedsNoCaptureButPendingPluginIdentityIncludesBothReferenceFields() = runBlocking {
        sessions.upsertAll(legacyTree() + session("empty"))
        assertEquals(listOf("empty"), associateExplicitly(useCase.managementSnapshot(setOf("empty")), first, null))
        val snapshot = useCase.managementSnapshot(setOf("root"))
        val plugin = ProjectMemoryIdentity("plugin", projectRoot = local.projectRoot,
            backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId)
        val capture = ProjectMemoryCapture(plugin) {}
        val request = pending("root").copy(environment = Json.encodeToString(plugin))
        recovery.insertRequestRow(request)
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, second, capture) }
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, first.copy(workspaceId = "other"), capture) }
        messages.insert(AgentMessageEntity(request.inputMessageId, "empty", "USER", "foreign", 1))
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, first, capture) }
        messages.deleteMessageById(request.inputMessageId)
        assertEquals(snapshot.ids, associateExplicitly(snapshot, first, capture).toSet())
        assertEquals(request.copy(generation = 4), recovery.requestRow(request.id))
    }

    @Test
    fun remoteAssociationNeedsExactEndpointAndFrozenSourceUntilCommit() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("root"))
        val remote = ProjectMemoryIdentity("remote_ssh", "example.invalid", 2200, "user", local.projectRoot)
        val ref = WorkspaceRef.nativeSsh(remote.host, remote.port, remote.username, remote.projectRoot)
        val request = pending("root").copy(environment = Json.encodeToString(remote))
        recovery.insertRequestRow(request)
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, ref, ProjectMemoryCapture(remote) {}) }
        val wrong = WorkspaceRef.nativeSsh(remote.host, 22, remote.username, remote.projectRoot)
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot, wrong, ProjectMemoryCapture(remote, "7") {}) }
        var validations = 0
        val stale = ProjectMemoryCapture(remote, "7") {
            if (++validations == 2) throw CancellationException("connection changed")
        }
        assertTrue(runCatching { associateExplicitly(snapshot, ref, stale) }.exceptionOrNull() is CancellationException)
        assertEquals(original.toSet(), sessions.getAllOnce().toSet())
        assertEquals(request, recovery.requestRow(request.id))
        assertEquals(snapshot.ids, associateExplicitly(snapshot, ref, ProjectMemoryCapture(remote, "8") {}).toSet())
        assertEquals(ref, sessions.getById("root")?.workspaceRef)
    }

    @Test
    fun explicitAssociationRejectsHeldOrActiveDescendantsAndStaleSnapshots() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("root"))
        recovery.insertRequestRow(pending("root"))
        for (hold in listOf("PLAN_REJECTED", WORKSPACE_MOVE_PENDING, "USER_STOPPED", "other")) {
            val held = original.last().copy(autoDispatchBlockedReason = hold)
            sessions.upsert(held)
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(useCase.managementSnapshot(setOf("root"))) }
            assertEquals(held, sessions.getById(held.id))
        }
        sessions.upsert(original.last())
        recovery.insertRunRow(RecoveryRunEntity("live", "missing", "child", 3, "owner", "RUNNING", 0, 0, 0, 1, 1, null))
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
        recovery.deleteSessionRunRows("child")
        sessions.upsert(session("late", "grandchild"))
        expectFailure(SessionManagementFailure.CHANGED) { associateExplicitly(snapshot) }
        assertEquals(original.first(), sessions.getById("root"))
        assertEquals(pending("root"), recovery.requestRow("request-root"))
    }

    @Test
    fun descendantPendingWorkProtectsAnOtherwiseEmptyRootBeforeAndAfterAssociation() = runBlocking {
        sessions.upsertAll(legacyTree())
        val request = pending("grandchild")
        recovery.insertRequestRow(request)
        assertFalse(useCase.isSessionEmpty("root"))
        assertNull(useCase.getEmptySessionOfWorkspace(local.projectRoot))
        assertEquals(0, useCase.recycleEmptySessions(local.projectRoot))
        associateExplicitly(useCase.managementSnapshot(setOf("root")))
        assertFalse(useCase.isSessionEmpty("root"))
        assertNull(useCase.getEmptySessionOfWorkspace(localRef))
        assertEquals(0, useCase.recycleEmptySessions(localRef))
        assertEquals(request.copy(generation = 4), recovery.requestRow(request.id))
        assertTrue(recovery.abandonPendingRecoveryRequest(request.id, request.sessionId, 5))
        assertEquals("root", useCase.getEmptySessionOfWorkspace(localRef)?.id)
    }

    @Test
    fun onlyExplicitlyBoundSameGenerationConfirmationNotificationsCanFollowARequest() = runBlocking {
        sessions.upsertAll(legacyTree())
        val snapshot = useCase.managementSnapshot(setOf("root"))
        val notices = AgentNotificationCenter(database.agentNotificationDao())
        val event = PendingNotification(AgentNotificationKind.SUBAGENT, "child", "Task", NotificationOutcome.STOPPED,
            eventId = "interrupted:child")
        val seq = notices.enqueue("root", event, generation = 3, requiresConfirmation = true)
        val bound = RecoveryRequestPayload("Review", local.projectRoot, modelRequest = AgentNotificationFormatter.buildMessage(listOf(event)),
            origin = RecoveryOrigin.NOTIFICATION, notificationSeqs = listOf(seq))
        val request = pending("root")
        recovery.insertRequestRow(request)
        for (payload in listOf(bound.copy(notificationSeqs = emptyList()), bound.copy(notificationSeqs = listOf(seq + 1)),
            bound.copy(notificationSeqs = listOf(seq, seq)), bound.copy(origin = RecoveryOrigin.USER))) {
            recovery.updateRequestRow(request.copy(payloadJson = Json.encodeToString(payload)))
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
        }
        recovery.updateRequestRow(request.copy(payloadJson = Json.encodeToString(bound)))
        val extra = notices.enqueue("root", event.copy(eventId = "unbound"), requiresConfirmation = true)
        expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
        notices.discard("root", listOf(extra))
        assertEquals(snapshot.ids, associateExplicitly(snapshot).toSet())
        assertTrue(notices.peek("root").isEmpty())
        assertEquals(listOf(event.copy(seq = seq)), notices.pendingForConfirmation("root"))
        assertEquals(seq, notices.enqueue("root", event, generation = 4, requiresConfirmation = true))
        assertTrue(recovery.runsForRequest(request.id).isEmpty())
    }

    @Test
    fun explicitlyReferencedButUnverifiableNotificationsAreNeverPromoted() = runBlocking {
        val original = legacyTree()
        sessions.upsertAll(original)
        val snapshot = useCase.managementSnapshot(setOf("root"))
        val notices = AgentNotificationCenter(database.agentNotificationDao())
        val event = PendingNotification(AgentNotificationKind.SUBAGENT, "child", "Task", NotificationOutcome.STOPPED,
            eventId = "interrupted:child")
        val malformed = database.agentNotificationDao().insertIgnore(AgentNotificationEntity(sessionId = "root", generation = 3,
            eventKey = "4:root:3:malformed", payloadJson = "{}", createdAt = 1, requiresConfirmation = true))
        val request = pending("root")
        recovery.insertRequestRow(request)
        suspend fun rejectSeq(seq: Long) {
            val payload = RecoveryRequestPayload("Review", local.projectRoot, origin = RecoveryOrigin.NOTIFICATION,
                notificationSeqs = listOf(seq))
            recovery.updateRequestRow(request.copy(payloadJson = Json.encodeToString(payload)))
            expectFailure(SessionManagementFailure.BUSY) { associateExplicitly(snapshot) }
            assertEquals(original.toSet(), sessions.getAllOnce().toSet())
            notices.discard("root", listOf(seq))
        }
        rejectSeq(malformed)
        rejectSeq(notices.enqueue("root", event.copy(sourceId = "foreign"), requiresConfirmation = true))
        rejectSeq(notices.enqueue("root", event.copy(eventId = "live"), requiresConfirmation = false))
        rejectSeq(notices.enqueue("child", event.copy(sourceId = "grandchild"), requiresConfirmation = true))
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

    private fun pending(id: String) = RecoveryRequestEntity("request-$id", id, 3, Json.encodeToString(local),
        "input-$id", 1, Json.encodeToString(RecoveryRequestPayload("request", local.projectRoot)),
        "AWAITING_CONFIRMATION", null, 1, 2, 3, 1, 2)

    private suspend fun associateExplicitly(
        snapshot: SessionManagementSnapshot,
        ref: WorkspaceRef = localRef,
        capture: ProjectMemoryCapture? = ProjectMemoryCapture(local) {}
    ) = useCase.associateLegacySessionsForManagement(snapshot, ref, capture) {}

    private suspend fun associate(rows: List<ChatSessionEntity>) = useCase.associateLegacySessions(
        setOf("root"), "/same/path", rows.associate { it.id to it.executionGeneration }, first
    )

    private suspend fun expectFailure(expected: SessionManagementFailure, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected $expected, got $error", error is SessionManagementException)
        assertEquals(expected, (error as SessionManagementException).failure)
    }

    private fun outsideLocalHistory() = listOf(
        bound("ssh", sshRef),
        bound("other-ssh", WorkspaceRef.nativeSsh("example.invalid", 2200, "user", local.projectRoot)),
        bound("plugin", pluginPathRef),
        session("legacy"),
        session("backend-only").copy(backendInstanceId = localRef.backendInstanceId),
        session("workspace-only").copy(workspaceId = localRef.workspaceId),
        bound("malformed", localRef).copy(backendInstanceId = "v1:NATIVE_LOCAL:9:a"),
        bound("other-path", otherPathRef).copy(workspacePath = otherPathRef.workspaceId),
        bound("wrong-workspace-id", otherPathRef),
        bound("wrong-path", localRef).copy(workspacePath = otherPathRef.workspaceId)
    ).map { it.copy(isPinned = true, updatedAt = 100) }

    private fun legacyTree() = listOf(session("root"), session("child", "root"), session("grandchild", "child"))
    private fun bound(id: String, ref: WorkspaceRef, parent: String? = null) = session(id, parent).copy(
        backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId
    )
    private fun session(id: String, parent: String? = null) = ChatSessionEntity(
        id, id, 1, 2, "/same/path", parentId = parent, executionGeneration = 3
    )
}
