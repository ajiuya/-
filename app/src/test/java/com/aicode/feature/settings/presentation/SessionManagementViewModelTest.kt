package com.aicode.feature.settings.presentation

import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.dao.ChatSearchMatch
import com.aicode.feature.agent.data.local.dao.SessionMessageCount
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.backup.domain.BackupManager
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionManagementViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val local = Workspace("first", "/app/projects/first")
    private val target = Workspace("second", "/app/projects/second")
    private val root = ChatSessionEntity("root", "Root", 1L, 2L, workspacePath = local.path)
    private val child = root.copy(id = "child", parentId = root.id)
    private val sessions = MutableStateFlow(listOf(root, child))
    private val workspaces = MutableStateFlow(listOf(local, target))
    private val current = MutableStateFlow<Workspace?>(local)
    private val agentStates = MutableStateFlow<Map<String, AgentUIState>>(emptyMap())
    private val approvals = MutableStateFlow<Set<String>>(emptySet())
    private val counts = MutableStateFlow(listOf(SessionMessageCount(root.id, 2)))
    private val context = mockk<Context>()
    private val useCase = mockk<SessionUseCase>(relaxed = true)
    private val dao = mockk<AgentMessageDao>()
    private val workspace = mockk<WorkspaceRepository>()
    private val runtime = mockk<AgentRunManager>(relaxed = true)
    private val backup = mockk<BackupManager>()
    private val store = ViewModelStore()
    private val eventScope = CoroutineScope(dispatcher + SupervisorJob())
    private val events = mutableListOf<SessionManagementEvent>()
    private var targetValid = true
    private lateinit var vm: SessionManagementViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { context.filesDir } returns File("/app")
        every { useCase.getAllSessionsFlow() } returns sessions
        every { dao.getSessionMessageCountsFlow() } returns counts
        coEvery { dao.searchAllWorkspaces(any(), any()) } returns emptyList()
        coEvery { dao.getPageBySessionAfter(any(), any(), any(), any()) } returns emptyList()
        every { workspace.workspaces } returns workspaces
        every { workspace.current } returns current
        every { workspace.captureManagementTarget(any()) } answers {
            val captured = firstArg<Workspace>()
            val check: () -> Unit = {
                if (!targetValid || captured !in workspaces.value || !captured.available) throw CancellationException("changed")
            }
            check
        }
        every { runtime.agentStates } returns agentStates
        every { runtime.queuedRequests } returns MutableStateFlow(emptyMap())
        every { runtime.runningCommandSessions } returns MutableStateFlow(emptySet())
        every { runtime.compactingSessions } returns MutableStateFlow(emptyMap())
        every { runtime.runningTools } returns MutableStateFlow(emptyMap())
        every { runtime.preparingTools } returns MutableStateFlow(emptyMap())
        every { runtime.approvalSessionIds } returns approvals
        every { runtime.recoveryBusySessions } returns MutableStateFlow(emptySet())
        coEvery { runtime.deleteSessionsForManagement(any()) } returns setOf(root.id, child.id)
        coEvery { runtime.moveSessionsForManagement(any(), any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            setOf(root.id, child.id)
        }
        coEvery { runtime.retryPendingWorkspaceMoveForManagement(any()) } returns setOf(root.id, child.id)
        coEvery { useCase.getSessionById(any()) } answers { sessions.value.firstOrNull { it.id == firstArg<String>() } }
        vm = SessionManagementViewModel(context, useCase, dao, workspace, runtime, backup, dispatcher)
        store.put("sessions", vm)
        eventScope.launch { vm.events.collect { events += it } }
        vm.start(root.id)
        settle()
    }

    @After fun tearDown() {
        vm.stop()
        store.clear()
        eventScope.cancel()
        settle()
        Dispatchers.resetMain()
    }

    private fun settle() = dispatcher.scheduler.runCurrent()
    private fun debounce() { dispatcher.scheduler.advanceTimeBy(220L); settle() }
    private fun hit(query: String = "match") = ChatSearchMatch("message-$query", root.id, root.title, "USER", query, 10L, local.path)
    private fun capturedTarget() = vm.captureMoveTarget(vm.state.value.buckets.single { it.path == target.path })!!

    @Test fun searchDebouncesAndEscapesLiteralWildcards() {
        vm.setQuery("first")
        vm.setQuery("%_!")
        dispatcher.scheduler.advanceTimeBy(219L); settle()
        coVerify(exactly = 0) { dao.searchAllWorkspaces(any(), any()) }
        dispatcher.scheduler.advanceTimeBy(1L); settle()
        coVerify(exactly = 1) { dao.searchAllWorkspaces("!%!_!!", 81) }
        assertFalse(vm.state.value.searching)
    }

    @Test fun clearingQueryRejectsLateNonCancellableSearchResult() {
        val result = CompletableDeferred<Unit>()
        coEvery { dao.searchAllWorkspaces(any(), any()) } coAnswers {
            withContext(NonCancellable) { result.await() }
            listOf(hit())
        }
        vm.setQuery("match"); debounce()
        assertTrue(vm.state.value.searching)
        vm.setQuery("")
        result.complete(Unit); settle()
        assertTrue(vm.state.value.hits.isEmpty())
        assertFalse(vm.state.value.searching)
        assertNull(vm.state.value.error)
    }

    @Test fun lifecycleStopCancelsPendingSearchBeforeDaoInvocation() {
        vm.setQuery("match")
        vm.stop()
        debounce()
        coVerify(exactly = 0) { dao.searchAllWorkspaces(any(), any()) }
        assertFalse(vm.state.value.searching)
    }

    @Test fun cancelledDaoSearchIsNotReportedAsDataFailure() {
        coEvery { dao.searchAllWorkspaces(any(), any()) } throws CancellationException("cancelled query")
        vm.setQuery("match"); debounce()
        assertNull(vm.state.value.error)
        assertTrue(vm.state.value.hits.isEmpty())
    }

    @Test fun messagePagesUseTimestampAndIdWhenAllTimestampsAreEqual() {
        val messages = (0..60).map { n -> AgentMessageEntity("m${n.toString().padStart(3, '0')}", root.id, "USER", "body-$n", 10L) }
        coEvery { dao.getPageBySessionAfter(root.id, Long.MIN_VALUE, "", 61) } returns messages
        coEvery { dao.getPageBySessionAfter(root.id, 10L, "m059", 61) } returns listOf(messages.last())
        vm.openDetail(root.id); settle()
        assertEquals(60, vm.state.value.detail.messages.size)
        assertTrue(vm.state.value.detail.hasMore)
        vm.loadMoreMessages(); settle()
        assertEquals(61, vm.state.value.detail.messages.size)
        assertEquals(messages.map { it.id }, vm.state.value.detail.messages.map { it.id })
        assertFalse(vm.state.value.detail.hasMore)
    }

    @Test fun closingDetailRejectsLatePageAndDoesNotReadFullHistory() {
        val result = CompletableDeferred<Unit>()
        coEvery { dao.getPageBySessionAfter(any(), any(), any(), any()) } coAnswers {
            withContext(NonCancellable) { result.await() }
            listOf(AgentMessageEntity("old", root.id, "USER", "old", 1L))
        }
        vm.openDetail(root.id); settle()
        vm.closeDetail()
        result.complete(Unit); settle()
        assertNull(vm.state.value.detail.session)
        assertTrue(vm.state.value.detail.messages.isEmpty())
        coVerify(exactly = 0) { dao.getMessagesBySessionOnce(any()) }
    }

    @Test fun protectedChildPreventsRootDeletionBeforeRuntimeAndGateFailureHasNoSuccessEvent() {
        agentStates.value = mapOf(child.id to AgentUIState.Loading); settle()
        assertFalse(vm.canMutateTree(setOf(root.id)))
        vm.deleteSessions(setOf(root.id)); settle()
        coVerify(exactly = 0) { runtime.deleteSessionsForManagement(any()) }
        agentStates.value = emptyMap(); settle()
        coEvery { runtime.deleteSessionsForManagement(any()) } throws SessionManagementException(SessionManagementFailure.BUSY, setOf(root.id))
        vm.deleteSessions(setOf(root.id)); settle()
        assertEquals(SessionManagementError.PROTECTED, vm.state.value.error)
        assertTrue(events.none { it is SessionManagementEvent.Changed })
        coVerify(exactly = 0) { runtime.deleteSessions(any(), any()) }
        coVerify(exactly = 0) { useCase.deleteSession(any()) }
    }

    @Test fun approvalProtectsRootEvenWhenNoStreamingStateExists() {
        approvals.value = setOf(child.id); settle()
        assertTrue(root.id in vm.state.value.protectedIds)
        assertFalse(vm.canMutateTree(setOf(root.id)))
    }

    @Test fun targetChangedBeforeLaunchPreventsMoveAndFollow() {
        val captured = capturedTarget()
        vm.moveSessions(setOf(root.id), captured)
        targetValid = false
        settle()
        coVerify(exactly = 0) { runtime.moveSessionsForManagement(any(), any(), any()) }
        assertEquals(SessionManagementError.TARGET_CHANGED, vm.state.value.error)
        assertTrue(events.none { it is SessionManagementEvent.Open || it is SessionManagementEvent.Changed })
    }

    @Test fun movingSelectedRootReportsWholeTreeAndExplicitFollow() {
        vm.moveSessions(setOf(root.id), capturedTarget()); settle()
        assertEquals(setOf(root.id, child.id), events.filterIsInstance<SessionManagementEvent.Changed>().single().ids)
        val opened = events.filterIsInstance<SessionManagementEvent.Open>().single()
        assertEquals(root.id, opened.sessionId)
        assertEquals(target, opened.workspace)
    }

    @Test fun movingSelectedChildFollowsItsSelectedRoot() {
        vm.updateCurrentSession(child.id)
        vm.moveSessions(setOf(root.id), capturedTarget()); settle()
        assertEquals(root.id, events.filterIsInstance<SessionManagementEvent.Open>().single().sessionId)
    }

    @Test fun renameAndPinDoNotInvalidateChatDraftOrSelectionCaches() {
        vm.renameSession(root.id, "renamed"); settle()
        vm.togglePinned(root); settle()
        coVerify(exactly = 1) { useCase.updateTitle(root.id, "renamed") }
        coVerify(exactly = 1) { useCase.updatePinned(root.id, true) }
        assertTrue(events.none { it is SessionManagementEvent.Changed })
    }

    @Test fun externalCleanupAndResubscriptionRemoveOldPendingIds() {
        sessions.value = listOf(root.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), child.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING)); settle()
        assertEquals(setOf(root.id, child.id), vm.state.value.cleanupPendingIds)
        sessions.value = listOf(root, child); settle()
        assertTrue(vm.state.value.cleanupPendingIds.isEmpty())
        vm.stop(); vm.start(root.id); settle()
        assertTrue(vm.state.value.cleanupPendingIds.isEmpty())
    }

    @Test fun moveCommittedAfterTargetRevocationInvalidatesCachesWithoutFollowing() {
        coEvery { runtime.moveSessionsForManagement(any(), any(), any()) } coAnswers {
            targetValid = false
            setOf(root.id, child.id)
        }
        vm.moveSessions(setOf(root.id), capturedTarget()); settle()
        assertEquals(1, events.filterIsInstance<SessionManagementEvent.Changed>().size)
        assertTrue(events.none { it is SessionManagementEvent.Open })
    }

    @Test fun unknownRemoteHistoryCannotBeMutatedOrOpened() {
        val remote = Workspace("old", local.path, WorkspaceType.REMOTE)
        workspaces.value = listOf(remote); current.value = remote; settle()
        vm.deleteSessions(setOf(root.id))
        vm.renameSession(root.id, "changed")
        vm.requestOpen(root.id); settle()
        assertFalse(vm.canManage(root.id))
        coVerify(exactly = 0) { runtime.deleteSessionsForManagement(any()) }
        coVerify(exactly = 0) { useCase.updateTitle(any(), any()) }
        assertTrue(events.none { it is SessionManagementEvent.Open })
    }

    @Test fun cleanupFailurePreservesCommittedIdsAndOnlyExplicitRetryClearsTheHold() {
        coEvery { runtime.moveSessionsForManagement(any(), any(), any()) } throws
            SessionManagementException(SessionManagementFailure.CLEANUP_PENDING, setOf(root.id, child.id))
        vm.moveSessions(setOf(root.id), capturedTarget()); settle()
        assertEquals(SessionManagementError.CLEANUP_PENDING, vm.state.value.error)
        assertEquals(setOf(root.id, child.id), vm.state.value.cleanupPendingIds)
        assertTrue(events.none { it is SessionManagementEvent.Open })
        coVerify(exactly = 0) { runtime.retryPendingWorkspaceMoveForManagement(any()) }
        sessions.value = listOf(root.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), child.copy(autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING)); settle()
        vm.retryPendingMoveCleanup(); settle()
        coVerify(exactly = 1) { runtime.retryPendingWorkspaceMoveForManagement(setOf(root.id)) }
        assertTrue(vm.state.value.cleanupPendingIds.isEmpty())
    }

    private fun pluginWorkspaces(secondAvailable: Boolean = true): Pair<Workspace, Workspace> {
        val firstRef = WorkspaceRef.plugin("test.first", "backend", "workspace")
        val secondRef = WorkspaceRef.plugin("test.second", "backend", "workspace")
        val first = Workspace("shared", "/work", WorkspaceType.PLUGIN, ref = firstRef)
        val second = first.copy(ref = secondRef, available = secondAvailable)
        val firstRoot = root.copy(workspacePath = first.path, backendInstanceId = firstRef.backendInstanceId, workspaceId = firstRef.workspaceId)
        val secondRoot = firstRoot.copy(id = "other", backendInstanceId = secondRef.backendInstanceId, workspaceId = secondRef.workspaceId)
        sessions.value = listOf(firstRoot, firstRoot.copy(id = child.id, parentId = root.id), secondRoot,
            secondRoot.copy(id = "other-child", parentId = secondRoot.id))
        workspaces.value = listOf(first, second)
        current.value = first
        settle()
        return first to second
    }

    @Test fun localHistoryCanBeSearchedAndOpenedUsingTheCurrentProfileWithoutMovingIt() {
        val old = WorkspaceRef.nativeLocal("proot", local.path)
        val selected = local.copy(ref = WorkspaceRef.nativeLocal("chroot", local.path))
        val other = target.copy(ref = WorkspaceRef.nativeLocal("chroot", target.path))
        sessions.value = listOf(root, child).map { it.copy(backendInstanceId = old.backendInstanceId, workspaceId = old.workspaceId) }
        workspaces.value = listOf(selected, other)
        current.value = selected
        settle()
        assertTrue(vm.canMutateTree(setOf(root.id)))
        assertEquals(listOf(other), vm.moveTargets(setOf(root.id)).map { it.workspace })
        coEvery { dao.searchAllWorkspaces(any(), any()) } returns listOf(hit())
        vm.setFilter(SessionScopeFilter.CURRENT)
        vm.setQuery("match"); debounce()
        assertEquals(old, vm.state.value.hits.single().workspaceRef)
        assertEquals(selected.managementWorkspaceKey, vm.state.value.hits.single().bucketKey)
        vm.requestOpen(root.id); settle()
        val opened = events.filterIsInstance<SessionManagementEvent.Open>().single()
        assertEquals(selected, opened.workspace)
        opened.validate()
        coVerify(exactly = 0) { runtime.moveSessionsForManagement(any(), any(), any(), any()) }
        vm.setFilter(SessionScopeFilter.OFFLINE); debounce()
        assertTrue(vm.state.value.hits.isEmpty())
        coEvery { useCase.getSessionById(root.id) } returns sessions.value.first().copy(backendInstanceId = selected.ref!!.backendInstanceId)
        vm.requestOpen(root.id); settle()
        assertEquals(1, events.filterIsInstance<SessionManagementEvent.Open>().size)
    }

    @Test fun samePathTwoBackendBucketsNeverMergeTheirSessionsOrChildren() {
        val (first, second) = pluginWorkspaces()
        val buckets = vm.state.value.buckets
        assertEquals(2, buckets.size)
        assertEquals(listOf(root.id), buckets.single { it.workspaceRef == first.ref }.sessions.map { it.id })
        assertEquals(listOf("other"), buckets.single { it.workspaceRef == second.ref }.sessions.map { it.id })
        vm.openDetail(root.id); settle()
        assertEquals(listOf(child.id), vm.state.value.detail.children.map { it.id })
        assertTrue(vm.canManage(root.id))
    }

    @Test fun globalSearchUsesAllowedSessionIdentityWhenPathsAreTheSame() {
        pluginWorkspaces(secondAvailable = false)
        coEvery { dao.searchAllWorkspaces(any(), any()) } returns listOf(
            ChatSearchMatch("foreign-hit", "other", "Other", "USER", "match", 12, "/work"),
            ChatSearchMatch("allowed-hit", root.id, root.title, "USER", "match", 11, "/work"),
            ChatSearchMatch("allowed-child-hit", child.id, "Child", "USER", "match", 10, "/work")
        )
        vm.setFilter(SessionScopeFilter.CURRENT)
        vm.setQuery("match"); debounce()
        assertEquals(listOf("allowed-hit", "allowed-child-hit"), vm.state.value.hits.map { it.messageId })
        assertTrue(vm.state.value.hits.all { it.workspaceRef == workspaces.value.first().ref })
        vm.setFilter(SessionScopeFilter.OFFLINE); debounce()
        assertEquals(listOf("foreign-hit"), vm.state.value.hits.map { it.messageId })
    }

    @Test fun openingSamePathSessionCarriesOnlyItsExactWorkspaceReference() {
        val (_, second) = pluginWorkspaces()
        vm.requestOpen("other"); settle()
        val opened = events.filterIsInstance<SessionManagementEvent.Open>().single()
        assertEquals("other", opened.sessionId)
        assertEquals(second.ref, opened.workspace.ref)
        opened.validate()
    }

    @Test fun referenceChangeWhileOpenIsLoadingCannotOpenAnotherBackend() {
        pluginWorkspaces()
        val returned = CompletableDeferred<ChatSessionEntity?>()
        coEvery { useCase.getSessionById(root.id) } coAnswers { withContext(NonCancellable) { returned.await() } }
        vm.requestOpen(root.id); settle()
        val first = sessions.value.first { it.id == root.id }
        val otherRef = workspaces.value.last().ref!!
        sessions.value = sessions.value.map { if (it.id == root.id) it.copy(backendInstanceId = otherRef.backendInstanceId, workspaceId = otherRef.workspaceId) else it }
        settle()
        returned.complete(first); settle()
        assertTrue(events.none { it is SessionManagementEvent.Open })
    }

    @Test fun samePathMoveAcrossReferencesUsesTheFourArgumentRuntimeEntry() {
        val (first, second) = pluginWorkspaces()
        coEvery { runtime.moveSessionsForManagement(any(), any(), any(), any()) } coAnswers {
            arg<() -> Unit>(3).invoke()
            setOf(root.id, child.id)
        }
        val targets = vm.moveTargets(setOf(root.id))
        assertEquals(listOf(second.ref), targets.map { it.workspaceRef })
        assertFalse(targets.any { it.workspaceRef == first.ref })
        val captured = vm.captureMoveTarget(targets.single())!!
        vm.moveSessions(setOf(root.id), captured); settle()
        coVerify(exactly = 1) { runtime.moveSessionsForManagement(setOf(root.id), second.path, second.ref, any()) }
        coVerify(exactly = 0) { runtime.moveSessionsForManagement(any(), any(), any()) }
        assertEquals(second.ref, events.filterIsInstance<SessionManagementEvent.Open>().single().workspace.ref)
    }

    @Test fun targetRefReplacementBeforeMovePreventsMutationEvenAtTheSamePath() {
        val (_, second) = pluginWorkspaces()
        val captured = vm.captureMoveTarget(vm.moveTargets(setOf(root.id)).single())!!
        vm.moveSessions(setOf(root.id), captured)
        val replacement = WorkspaceRef.plugin("test.replaced", "backend", "workspace")
        workspaces.value = workspaces.value.map { if (it.ref == second.ref) it.copy(ref = replacement) else it }
        settle()
        assertEquals(SessionManagementError.TARGET_CHANGED, vm.state.value.error)
        coVerify(exactly = 0) { runtime.moveSessionsForManagement(any(), any(), any(), any()) }
        assertTrue(events.none { it is SessionManagementEvent.Changed || it is SessionManagementEvent.Open })
    }

    @Test fun lateDetailPageAfterReferenceChangeCannotReplaceTheNewDetail() {
        pluginWorkspaces()
        val late = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { dao.getPageBySessionAfter(root.id, any(), any(), any()) } coAnswers {
            if (reads++ == 0) {
                withContext(NonCancellable) { late.await() }
                listOf(AgentMessageEntity("old", root.id, "USER", "old backend", 1))
            } else listOf(AgentMessageEntity("new", root.id, "USER", "new backend", 1))
        }
        vm.openDetail(root.id); settle()
        val secondRef = workspaces.value.last().ref!!
        sessions.value = sessions.value.map { if (it.id == root.id) it.copy(backendInstanceId = secondRef.backendInstanceId, workspaceId = secondRef.workspaceId) else it }
        settle()
        late.complete(Unit); settle()
        assertEquals(secondRef, vm.state.value.detail.session?.workspaceRef)
        assertEquals(listOf("new"), vm.state.value.detail.messages.map { it.id })
        assertFalse(vm.state.value.detail.loading)
    }

    @Test fun invalidHalfReferenceIsVisibleReadOnlyAndCannotOpenOrMutate() {
        pluginWorkspaces()
        val invalid = root.copy(id = "invalid", workspacePath = "/work", backendInstanceId = "broken", workspaceId = null)
        sessions.value = sessions.value + invalid; settle()
        val bucket = vm.state.value.buckets.single { it.sessions.any { row -> row.id == invalid.id } }
        assertTrue(bucket.hasInvalidWorkspaceIdentity)
        assertTrue(bucket.isReadOnly)
        assertFalse(vm.canManage(invalid.id))
        vm.requestOpen(invalid.id)
        vm.deleteSessions(setOf(invalid.id)); settle()
        coVerify(exactly = 0) { runtime.deleteSessionsForManagement(any()) }
        assertTrue(events.none { it is SessionManagementEvent.Open })
    }

    @Test fun crossReferenceChildCannotBeMovedAsPartOfAnotherBackendTree() {
        pluginWorkspaces()
        val ref = workspaces.value.last().ref!!
        sessions.value = sessions.value.map { if (it.id == child.id) it.copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId) else it }
        settle()
        assertFalse(vm.canMutateTree(setOf(root.id)))
        vm.openDetail(root.id); settle()
        assertTrue(vm.state.value.detail.children.isEmpty())
        vm.deleteSessions(setOf(root.id)); settle()
        coVerify(exactly = 0) { runtime.deleteSessionsForManagement(any()) }
    }

    @Test fun exportUsesExistingStreamingBackupAndClosesOutputOnFailure() {
        var closed = false
        val output = object : ByteArrayOutputStream() { override fun close() { closed = true; super.close() } }
        coEvery { backup.exportSession(root.id, any()) } throws IllegalStateException("write failed")
        vm.exportSession(root.id) { output }; settle()
        assertTrue(closed)
        assertFalse(events.filterIsInstance<SessionManagementEvent.Exported>().single().success)
    }
}
