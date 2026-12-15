package com.aicode.feature.agent.domain.recovery

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.dao.SubAgentInteractionDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.FakeAgentNotificationDao
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.subagent.SubAgentJournalFixture
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecoveryNotificationCoordinatorTest {
    private val ledger = RecoveryDaoFixture()
    private val recovery = RecoveryRepository(ledger.dao)
    private val notifications = mockk<AgentNotificationCenter>()
    private val sessions = mockk<ChatSessionDao>()
    private val interactions = mockk<SubAgentInteractionDao>()
    private val journal = mockk<ProjectMemoryJournal>()
    private val context = mockk<Context>()
    private val identity = ProjectMemoryIdentity("REMOTE_SSH", "server", 22, "user", "/workspace")
    private val pending = PendingNotification(AgentNotificationKind.SUBAGENT, "child", "Task",
        NotificationOutcome.STOPPED, detail = "interrupted", seq = 7, eventId = "event")
    private val coordinator = RecoveryNotificationCoordinator(notifications, recovery, sessions, interactions, journal, context)

    @Before
    fun setUp() {
        coEvery { notifications.initialize() } returns Unit
        coEvery { notifications.pendingRecipientIds() } returns listOf("session")
        coEvery { notifications.pendingForConfirmation("session") } returns listOf(pending)
        coEvery { sessions.getById("session") } returns ChatSessionEntity("session", "Chat", 1, 1, workspacePath = "/workspace")
        every { journal.sessionIdentity("session") } returns identity
        every { context.getString(R.string.session_recovery_notification_request) } returns "Handle pending notifications"
    }

    @Test
    fun coldStartCreatesConfirmationCardUsingSavedEnvironmentWithoutStartingRunOrConnecting() = runTest {
        coordinator.prepareConfirmationRequests()
        val request = recovery.request("notification-recovery-7")!!
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, request.status)
        assertEquals(identity, Json.decodeFromString<ProjectMemoryIdentity>(request.environment))
        assertNull(request.activeRunId)
        assertTrue(ledger.runs.isEmpty())
        assertEquals(listOf(7L), recovery.payload(request.id)!!.notificationSeqs)
        coVerify(exactly = 0) { interactions.getById(any()) }
        coVerify(exactly = 0) { notifications.confirmPending(any(), any()) }
        coVerify(exactly = 0) { notifications.ack(any(), any()) }
    }

    private fun movedTree(ref: WorkspaceRef): SubAgentJournalFixture {
        val tree = SubAgentJournalFixture()
        for ((id, generation) in listOf("parent" to 8L, "child" to 4L)) {
            val session = tree.sessionRows.getValue(id).copy(workspacePath = "/workspace", executionGeneration = generation,
                backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
            tree.sessionRows[id] = session
            tree.notificationDao.generations[id] = generation
            ledger.putSession(session)
            every { journal.sessionIdentity(id) } returns null
        }
        coEvery { tree.sessions.legacyRecoveryNotification(any(), any(), any()) } coAnswers {
            tree.notificationDao.rows.singleOrNull {
                it.sessionId == firstArg<String>() && it.generation == secondArg<Long>() && it.seq == thirdArg<Long>()
            }
        }
        return tree
    }

    private suspend fun restart(tree: SubAgentJournalFixture, audit: SubAgentInteractionDao = tree.interactions) {
        RecoveryNotificationCoordinator(AgentNotificationCenter(tree.notificationDao), RecoveryRepository(ledger.dao),
            tree.sessions, audit, journal, context).prepareConfirmationRequests()
    }

    @Test
    fun movedChildRecoversOnlyAuditedParentMessageWithExactSshEndpointOnRestart() = runTest {
        val tree = movedTree(WorkspaceRef.nativeSsh("2001:DB8::1", 2202, "User", "/workspace"))
        tree.journal.record(SubAgentEvent("child", "parent", SubAgentEventType.MESSAGE_FROM_PARENT,
            detail = "review changes", eventId = "correction"))
        val item = tree.notifications.peek("child").single()
        tree.notifications.enqueue("child", item.copy(eventId = "orphan"))
        tree.notifications.enqueue("child", PendingNotification(AgentNotificationKind.USER_MESSAGE, "missing", "",
            NotificationOutcome.COMPLETED, message = item.message, eventId = "missing"))

        repeat(2) { restart(tree) }

        assertEquals(setOf("notification-recovery-${item.seq}"), ledger.requests.keys)
        val card = recovery.request(ledger.requests.keys.single())!!
        assertEquals("child", card.sessionId)
        assertEquals(4L, card.generation)
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, card.status)
        assertEquals(Json.encodeToString(ProjectMemoryIdentity("remote_ssh", "2001:db8::1", 2202, "User", "/workspace")),
            card.environment)
        assertNull(card.activeRunId)
        val payload = recovery.payload(card.id)!!
        assertEquals(RecoveryOrigin.NOTIFICATION, payload.origin)
        assertEquals(listOf(item.seq), payload.notificationSeqs)
        assertEquals("/workspace", payload.projectRoot)
        assertTrue(payload.modelRequest.contains("<message>review changes</message>"))
        assertTrue(ledger.runs.isEmpty())
        assertEquals(3, tree.notificationDao.rows.size)
        assertTrue(tree.notificationDao.rows.all { it.requiresConfirmation && it.retiredAt == null && it.deliveredAt == null })
    }

    @Test
    fun childMessageAndCompletionRecoverWithOpaquePluginWorkspaceAndMatchingSourceJournal() = runTest {
        val ref = WorkspaceRef.plugin("sample.plugin", "remote", "space:opaque/id")
        val tree = movedTree(ref)
        val expected = ProjectMemoryIdentity("plugin", projectRoot = "/workspace", backendInstanceId = ref.backendInstanceId,
            workspaceId = ref.workspaceId)
        every { journal.sessionIdentity("child") } returns expected
        tree.journal.record(SubAgentEvent("child", "parent", SubAgentEventType.MESSAGE_FROM_SUB, detail = "progress"))
        tree.journal.record(SubAgentEvent("child", "parent", SubAgentEventType.COMPLETED, detail = "result"))
        val items = tree.notifications.peek("parent")
        assertEquals(2, items.size)

        repeat(2) { restart(tree) }

        assertEquals(2, ledger.requests.size)
        for (item in items) {
            val card = recovery.request("notification-recovery-${item.seq}")!!
            assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, card.status)
            assertEquals("parent", card.sessionId)
            assertEquals(8L, card.generation)
            assertEquals(Json.encodeToString(expected), card.environment)
            assertEquals(listOf(item.seq), recovery.payload(card.id)!!.notificationSeqs)
        }
        assertTrue(ledger.runs.isEmpty())
    }

    @Test
    fun unboundParentMessageRequiresBothCurrentGenerationsExactRelationshipAndWorkspace() = runTest {
        val ref = WorkspaceRef.nativeLocal("profile", "/workspace")
        val tree = movedTree(ref)
        tree.journal.record(SubAgentEvent("child", "parent", SubAgentEventType.MESSAGE_FROM_PARENT, detail = "message"))
        val parent = tree.sessionRows.getValue("parent")
        val child = tree.sessionRows.getValue("child")
        val other = WorkspaceRef.nativeLocal("different", "/workspace")
        val expected = ProjectMemoryIdentity("local_proot", projectRoot = "/workspace", profileId = "profile")
        for ((sender, recipient) in listOf(
            parent.copy(executionGeneration = 7) to child,
            parent to child.copy(executionGeneration = 3),
            parent.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING) to child,
            parent to child.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING),
            parent.copy(parentId = "child") to child,
            parent to child.copy(parentId = "other-parent"),
            parent.copy(workspacePath = "/another") to child,
            parent.copy(workspacePath = "/another") to child.copy(workspacePath = "/another"),
            parent.copy(backendInstanceId = other.backendInstanceId) to child,
            parent to child.copy(workspaceId = null),
            parent to child.copy(backendInstanceId = "invalid"),
            parent.copy(backendInstanceId = null, workspaceId = null) to child.copy(backendInstanceId = null, workspaceId = null)
        )) {
            tree.sessionRows["parent"] = sender
            tree.sessionRows["child"] = recipient
            restart(tree)
            assertTrue(ledger.requests.isEmpty())
        }
        tree.sessionRows["parent"] = parent
        tree.sessionRows["child"] = child
        every { journal.sessionIdentity("parent") } returns expected.copy(profileId = "other")
        restart(tree)
        assertTrue(ledger.requests.isEmpty())
        every { journal.sessionIdentity("parent") } returns expected
        restart(tree)
        assertEquals(Json.encodeToString(expected), ledger.requests.values.single().environment)
        assertTrue(ledger.runs.isEmpty())
    }

    @Test
    fun unboundParentMessageRequiresMatchingOutboxKeyAndNonUserInteractionEvidence() = runTest {
        val tree = movedTree(WorkspaceRef.nativeLocal("profile", "/workspace"))
        val event = tree.journal.record(SubAgentEvent("child", "parent", SubAgentEventType.MESSAGE_FROM_PARENT, detail = "text"))
        val row = tree.notificationDao.rows.single()
        for (different in listOf(
            event.copy(id = "another"), event.copy(kind = "MESSAGE_FROM_SUB"), event.copy(origin = "USER"),
            event.copy(content = "changed"), event.copy(parentSessionId = "other-parent"), event.copy(subSessionId = "other-child"),
            event.copy(parentGeneration = null), event.copy(generation = null), event.copy(generation = 3),
            event.copy(parentGeneration = 9), event.copy(instructionId = "instruction")
        )) {
            coEvery { interactions.getById(event.id) } returns different
            restart(tree, interactions)
            assertTrue(ledger.requests.isEmpty())
        }
        tree.notificationDao.rows[0] = row.copy(eventKey = "5:child:3:${event.id}")
        restart(tree)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(tree.notificationDao.rows.single().requiresConfirmation)
        assertTrue(ledger.runs.isEmpty())
        tree.notificationDao.rows[0] = row
        restart(tree)
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, recovery.request("notification-recovery-${row.seq}")!!.status)
    }

    @Test
    fun sharedLocalChatRestoresEachNoticeInItsOriginatingProfileEvenAfterSwitchingAgain() = runTest {
        val tree = movedTree(WorkspaceRef.nativeLocal("proot", "/workspace"))
        val current = ProjectMemoryIdentity("local_proot", projectRoot = "/workspace", profileId = "chroot")
        every { journal.sessionIdentity("parent") } returns current
        val profiles = listOf(null, "proot", "chroot")
        val seqs = profiles.mapIndexed { index, profile ->
            tree.notifications.enqueue("parent", PendingNotification(AgentNotificationKind.BACKGROUND_TASK, "tab-$index", "Task",
                NotificationOutcome.COMPLETED, eventId = "task-$index", localProfileId = profile))
        }
        restart(tree)
        every { journal.sessionIdentity("parent") } returns current.copy(profileId = "proot")
        restart(tree)
        assertEquals(3, ledger.requests.size)
        seqs.forEachIndexed { index, seq ->
            val card = requireNotNull(recovery.request("notification-recovery-$seq"))
            assertEquals(Json.encodeToString(current.copy(profileId = profiles[index] ?: "proot")), card.environment)
            assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, card.status)
        }
        assertTrue(ledger.runs.isEmpty())
    }

    @Test
    fun unsupportedSourceStaysPendingUntilMatchingRecipientJournalOnLaterColdStart() = runTest {
        val tree = movedTree(WorkspaceRef.nativeSsh("server", 22, "user", "/workspace"))
        val seq = tree.notifications.enqueue("parent", PendingNotification(AgentNotificationKind.BACKGROUND_TASK, "tab", "Task",
            NotificationOutcome.COMPLETED, eventId = "task"))
        val bound = identity.copy(mode = "remote_ssh")
        for (untrusted in listOf(null, bound.copy(host = "other"), bound.copy(projectRoot = "/other"))) {
            every { journal.sessionIdentity("parent") } returns untrusted
            restart(tree)
            assertTrue(ledger.requests.isEmpty())
            val pendingRow = tree.notificationDao.rows.single()
            assertTrue(pendingRow.requiresConfirmation && pendingRow.deliveredAt == null && pendingRow.retiredAt == null)
        }
        every { journal.sessionIdentity("parent") } returns bound
        repeat(2) { restart(tree) }
        assertEquals(1, ledger.requests.size)
        val card = recovery.request("notification-recovery-$seq")!!
        assertEquals(Json.encodeToString(bound), card.environment)
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, card.status)
        assertTrue(ledger.runs.isEmpty())
    }

    @Test
    fun interjectionBeforeFirstJournalBindingRecoversOnlyItsOwnConfirmationOnRestart() = runTest {
        val ref = WorkspaceRef.nativeSsh("server", 22, "user", "/workspace")
        val session = ChatSessionEntity("session", "Chat", 1, 1, workspacePath = "/workspace", executionGeneration = 4,
            backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        ledger.putSession(session)
        coEvery { sessions.getById(session.id) } returns session
        every { journal.sessionIdentity(session.id) } returns null
        coEvery { interactions.getById(pending.eventId) } returns null
        val dao = FakeAgentNotificationDao().apply { generations[session.id] = session.executionGeneration }
        val producer = AgentNotificationCenter(dao)
        val input = RecoveryRequestPayload("queued text", session.workspacePath, modelRequest = "expanded text")
        val source = recovery.enqueue(session.id, input, Json.encodeToString(identity.copy(mode = "remote_ssh")))
        val seq = recovery.interject(source.id, session.id, session.executionGeneration, producer)
        assertTrue(seq > 0)
        producer.enqueue(session.id, pending)
        producer.enqueue(session.id, PendingNotification(AgentNotificationKind.USER_MESSAGE, "missing", "",
            NotificationOutcome.COMPLETED, message = input.request, eventId = "missing"))

        repeat(2) {
            val restarted = RecoveryRepository(ledger.dao)
            restarted.initialize()
            RecoveryNotificationCoordinator(AgentNotificationCenter(dao), restarted, sessions, interactions, journal, context)
                .prepareConfirmationRequests()
        }

        assertEquals(2, ledger.requests.size)
        assertEquals(RecoveryStatus.ABANDONED, recovery.request(source.id)!!.status)
        val card = recovery.request("notification-recovery-$seq")!!
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, card.status)
        assertEquals(source.generation, card.generation)
        assertEquals(source.environment, card.environment)
        assertNull(card.activeRunId)
        val payload = recovery.payload(card.id)!!
        assertEquals(RecoveryOrigin.NOTIFICATION, payload.origin)
        assertEquals(input.request, payload.modelRequest)
        assertEquals(listOf(seq), payload.notificationSeqs)
        assertTrue(ledger.runs.isEmpty())
        assertEquals(3, dao.rows.size)
        assertTrue(dao.rows.all { it.requiresConfirmation && it.retiredAt == null && it.deliveredAt == null })
    }

    private suspend fun unboundInterjection(): PendingNotification {
        every { journal.sessionIdentity("session") } returns null
        val producer = AgentNotificationCenter()
        val source = recovery.enqueue("session", RecoveryRequestPayload("queued text", "/workspace"),
            Json.encodeToString(identity.copy(mode = "remote_ssh")))
        assertTrue(recovery.interject(source.id, "session", source.generation, producer) > 0)
        val item = producer.peek("session").single()
        coEvery { notifications.pendingForConfirmation("session") } returns listOf(item)
        return item
    }

    @Test
    fun journalIdentityStillTakesPrecedenceForInterjections() = runTest {
        val item = unboundInterjection()
        val bound = identity.copy(mode = "remote_ssh", host = "journal-server")
        every { journal.sessionIdentity("session") } returns bound
        coordinator.prepareConfirmationRequests()
        assertEquals(Json.encodeToString(bound), recovery.request("notification-recovery-${item.seq}")!!.environment)
        coVerify(exactly = 0) { interactions.getById(any()) }
    }

    @Test
    fun unboundNotificationCannotBorrowAnAbandonedRequestsEnvironment() = runTest {
        val item = unboundInterjection()
        val mismatches = listOf(
            item.copy(kind = AgentNotificationKind.AGENT_MESSAGE),
            item.copy(kind = AgentNotificationKind.SUBAGENT),
            item.copy(sourceId = "other"),
            item.copy(eventId = "other"),
            item.copy(message = "different text"),
            item.copy(outcome = NotificationOutcome.FAILED)
        ).mapIndexed { index, notice -> notice.copy(seq = index + 1L) }
        coEvery { notifications.pendingForConfirmation("session") } returns mismatches
        coordinator.prepareConfirmationRequests()
        assertEquals(setOf(item.sourceId), ledger.requests.keys)
        coVerify(exactly = 0) { notifications.discard(any(), any()) }
        coVerify(exactly = 0) { notifications.ack(any(), any()) }
    }

    @Test
    fun interjectionRequiresSameSessionGenerationUnstartedAbandonmentAndMatchingInputAndEnvironment() = runTest {
        val item = unboundInterjection()
        val row = ledger.requests.getValue(item.sourceId)
        val input = recovery.payload(item.sourceId)!!
        val saved = Json.decodeFromString<ProjectMemoryIdentity>(row.environment)
        val mismatches = listOf(
            row.copy(sessionId = "other"), row.copy(generation = row.generation + 1),
            row.copy(status = "COMPLETED"), row.copy(status = "FAILED"), row.copy(status = "QUEUED"),
            row.copy(activeRunId = "started"), row.copy(environment = "not-json"), row.copy(payloadJson = "not-json"),
            row.copy(environment = Json.encodeToString(saved.copy(host = ""))),
            row.copy(environment = Json.encodeToString(saved.copy(projectRoot = "/other")))
        ) + listOf(
            input.copy(projectRoot = "/other"), input.copy(origin = RecoveryOrigin.NOTIFICATION),
            input.copy(subAgentInstructionId = "instruction"), input.copy(notificationSeqs = listOf(99L)),
            input.copy(isAutoTrigger = true), input.copy(persistUserMessage = false)
        ).map { row.copy(payloadJson = Json.encodeToString(it)) }
        for (different in mismatches) {
            ledger.requests[row.id] = different
            coordinator.prepareConfirmationRequests()
            assertEquals(setOf(row.id), ledger.requests.keys)
        }
        ledger.requests[row.id] = row
        val other = WorkspaceRef.nativeSsh("another-server", 22, "user", "/workspace")
        coEvery { sessions.getById("session") } returns ChatSessionEntity("session", "Chat", 1, 1,
            workspacePath = "/workspace", backendInstanceId = other.backendInstanceId, workspaceId = other.workspaceId)
        coordinator.prepareConfirmationRequests()
        assertEquals(setOf(row.id), ledger.requests.keys)
        coEvery { sessions.getById("session") } returns ChatSessionEntity("session", "Chat", 1, 1, workspacePath = "/workspace")
        coordinator.prepareConfirmationRequests()
        assertEquals(row.environment, recovery.request("notification-recovery-${item.seq}")!!.environment)
        coVerify(exactly = 0) { interactions.getById(any()) }
        coVerify(exactly = 0) { notifications.discard(any(), any()) }
        coVerify(exactly = 0) { notifications.confirmPending(any(), any()) }
    }

    @Test
    fun interjectionLookupPropagatesCancellationAndStorageFailure() = runTest {
        val item = unboundInterjection()
        val source = recovery.request(item.sourceId)!!
        val storage = mockk<RecoveryRepository>()
        coEvery { storage.initialize() } returns Unit
        coEvery { storage.request("notification-recovery-${item.seq}") } returns null
        coEvery { storage.notificationRequest("session", item.seq) } returns null
        coEvery { storage.request(item.sourceId) } returns source
        val restarted = RecoveryNotificationCoordinator(notifications, storage, sessions, interactions, journal, context)
        for (failure in listOf(CancellationException("cancelled"), IllegalStateException("storage unavailable"))) {
            coEvery { storage.payload(item.sourceId) } throws failure
            val thrown = runCatching { restarted.prepareConfirmationRequests() }.exceptionOrNull()
            assertEquals(failure, thrown)
        }
        coVerify(exactly = 0) { notifications.discard(any(), any()) }
    }

    @Test
    fun coldStartKeepsOneCardPerSequenceForCorruptAndOversizeRowsAndLaterSessions() = runTest {
        val dao = FakeAgentNotificationDao()
        val producer = AgentNotificationCenter(dao)
        for (id in listOf("s1", "s2")) {
            val session = ChatSessionEntity(id, "Chat", 1, 1, workspacePath = "/workspace")
            ledger.putSession(session)
            coEvery { sessions.getById(id) } returns session
            every { journal.sessionIdentity(id) } returns identity
        }
        val broken = producer.enqueue("s1", pending)
        val large = producer.enqueue("s1", pending.copy(eventId = "large"))
        val healthy = producer.enqueue("s2", pending)
        dao.rows[0] = dao.rows[0].copy(payloadJson = "{broken:must-not-run}")
        dao.rows[1] = dao.rows[1].copy(payloadJson = Json.encodeToString(pending.copy(
            kind = AgentNotificationKind.BACKGROUND_TASK, eventId = "large", tailOutput = "&".repeat(150_000) + "END")))
        repeat(2) {
            RecoveryNotificationCoordinator(AgentNotificationCenter(dao), recovery, sessions, interactions, journal, context)
                .prepareConfirmationRequests()
        }
        assertEquals(3, ledger.requests.size)
        assertTrue(ledger.requests.values.all { it.status == "AWAITING_CONFIRMATION" })
        assertTrue(ledger.runs.isEmpty())
        assertTrue(dao.rows.all { it.requiresConfirmation && it.retiredAt == null && it.deliveredAt == null })
        val fallback = recovery.payload("notification-recovery-$broken")!!
        assertEquals(listOf(broken), fallback.notificationSeqs)
        assertFalse(fallback.modelRequest.contains("must-not-run"))
        assertTrue(fallback.modelRequest.contains("省略"))
        assertTrue(recovery.payload("notification-recovery-$large")!!.modelRequest.contains("END</tail-output>"))
        assertEquals("s2", recovery.request("notification-recovery-$healthy")!!.sessionId)
    }

    @Test
    fun repeatedPreparationKeepsStableCardAndDoesNotReviveAbandonedRequest() = runTest {
        coEvery { notifications.discard("session", listOf(7L)) } returns Unit
        coordinator.prepareConfirmationRequests()
        assertTrue(recovery.abandonPending("notification-recovery-7", "session"))
        coordinator.prepareConfirmationRequests()
        assertEquals(1, ledger.requests.size)
        assertEquals(RecoveryStatus.ABANDONED, recovery.request("notification-recovery-7")!!.status)
        assertTrue(ledger.runs.isEmpty())
        coVerify(exactly = 1) { notifications.discard("session", listOf(7L)) }
    }

    @Test
    fun retryAfterCardInsertionCompletesConfirmationWithoutDuplicateRequests() = runTest {
        val existing = recovery.enqueue("session", RecoveryRequestPayload("Event", "/workspace",
            origin = RecoveryOrigin.NOTIFICATION, notificationSeqs = listOf(7L)), "environment",
            requestId = "notification-recovery-7")
        coEvery { notifications.pendingForConfirmation("session") } returns listOf(pending, pending.copy(seq = 8),
            pending.copy(seq = 8, title = "later duplicate"))
        coordinator.prepareConfirmationRequests()
        assertEquals(2, ledger.requests.size)
        assertEquals(RecoveryStatus.AWAITING_CONFIRMATION, recovery.request(existing.id)!!.status)
        assertFalse(recovery.payload("notification-recovery-8")!!.modelRequest.contains("later duplicate"))
    }

    @Test
    fun completedRuntimeBatchIsRetiredButFailedBatchStaysRecoverable() = runTest {
        coEvery { notifications.pendingForConfirmation("session") } returns listOf(pending, pending.copy(seq = 8))
        coEvery { notifications.discard("session", listOf(7L)) } returns Unit
        for ((seq, status) in listOf(7L to RecoveryStatus.COMPLETED, 8L to RecoveryStatus.FAILED)) {
            val request = recovery.enqueue("session", RecoveryRequestPayload("Batch", "/workspace",
                origin = RecoveryOrigin.NOTIFICATION, notificationSeqs = listOf(seq)), "saved environment")
            val run = recovery.claim(request.id, "saved environment")!!
            assertTrue(recovery.finish(run.id, status))
        }
        coordinator.prepareConfirmationRequests()
        coVerify(exactly = 1) { notifications.discard("session", listOf(7L)) }
        coVerify(exactly = 0) { notifications.discard("session", listOf(8L)) }
        assertEquals(2, ledger.requests.size)
    }

    @Test(expected = CancellationException::class)
    fun identityCancellationIsNotConvertedIntoAMissingEnvironment() = runTest {
        every { journal.sessionIdentity("session") } throws CancellationException("cancelled")
        coordinator.prepareConfirmationRequests()
    }

    @Test(expected = IllegalStateException::class)
    fun notificationStorageFailureStillEscapesBootstrap() = runTest {
        coEvery { notifications.pendingForConfirmation("session") } throws IllegalStateException("disk unavailable")
        coordinator.prepareConfirmationRequests()
    }

    @Test
    fun interruptedRuntimeNotificationRequestIsReusedAcrossColdStart() = runTest {
        val oldRequest = recovery.enqueue("session", RecoveryRequestPayload("Notification batch", "/workspace",
            origin = RecoveryOrigin.NOTIFICATION, notificationSeqs = listOf(7, 8)), "saved environment")
        val oldRun = recovery.claim(oldRequest.id, "saved environment")!!
        assertTrue(recovery.finish(oldRun.id, RecoveryStatus.INTERRUPTED))
        coordinator.prepareConfirmationRequests()
        assertEquals(1, ledger.requests.size)
        assertEquals(oldRequest.id, recovery.notificationRequest("session", 7)!!.id)
        assertNull(recovery.request("notification-recovery-7"))
        assertEquals(1, ledger.runs.size)
    }

    @Test
    fun deletedRecipientDoesNotCreateARecoveryRequest() = runTest {
        coEvery { sessions.getById("session") } returns null
        coordinator.prepareConfirmationRequests()
        assertTrue(ledger.requests.isEmpty())
        assertTrue(ledger.runs.isEmpty())
    }
}
