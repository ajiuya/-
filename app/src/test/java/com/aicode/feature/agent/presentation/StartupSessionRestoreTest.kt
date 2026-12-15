package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.recovery.RecoveryItem
import com.aicode.feature.agent.domain.recovery.RecoveryRequest
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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
import org.junit.Assert.assertNotNull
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
class StartupSessionRestoreTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>())
        fixture.sessionRows[OTHER] = row(OTHER)
        fixture.sessionRows[FOREIGN] = row(FOREIGN, "/other")
        coEvery { fixture.generalSettings.startupSessionMode() } returns StartupSessionMode.NEW_SESSION
        coEvery { fixture.sessions.getEmptySessionOfWorkspace(any<String>()) } returns null
    }

    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun sameProcessRecreationRestoresIdleSelectionDespiteNewPreferenceWithoutCleanupOrExecution() = runTest(dispatcher) {
        val initialCleanup = CompletableDeferred<Unit>()
        coEvery { fixture.sessions.recycleEmptySessions(WORKSPACE, any()) } coAnswers {
            initialCleanup.complete(Unit)
            0
        }
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        initialCleanup.await()
        val handle = saveRealSelection()
        assertEquals(setOf("chat_ui_process", "chat_ui_workspace", "chat_ui_selection", "chat_ui_session"), handle.keys())
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertFalse(vm.sessionsLoading.value)
        assertNull(vm.sessionsError.value)
        coVerify(exactly = 1) { fixture.sessions.recycleEmptySessions(WORKSPACE, any()) }
        assertNoNewExecution()
    }

    @Test
    fun coldProcessUsesNewPreferenceAndReusesExistingEmptySession() = runTest(dispatcher) {
        val handle = saveRealSelection().also { it["chat_ui_process"] = "previous-process" }
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
        assertNoNewExecution()
    }

    @Test
    fun coldProcessShowsSavedPendingSessionOnceWithoutClaimingOrSending() = runTest(dispatcher) {
        val handle = saveRealSelection().also { it["chat_ui_process"] = "previous-process" }
        fixture.closeUi()
        clearMocks(fixture.selectionStore, answers = false)
        fixture.sessionRows[OTHER] = row(OTHER).copy(executionGeneration = 7)
        val scope = RecoveryScope(OTHER, WORKSPACE, 7)
        every { fixture.recoveryRepository.observePending(scope) } returns flowOf(listOf(pending(OTHER, 7)))
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, "new-process-selection")
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        vm.retrySessionLoading()
        runCurrent()
        verify(exactly = 1) { fixture.recoveryRepository.observePending(scope) }
        coVerify(exactly = 1) { fixture.selectionStore.save(OTHER, WORKSPACE) }
        coVerify(exactly = 0) { fixture.selectionStore.save(PARENT, WORKSPACE) }
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
        assertNoNewExecution()
    }

    @Test
    fun recentSelectionSurvivesColdStartInAnotherProfileAtTheSameRoot() = runTest(dispatcher) {
        val stored = WorkspaceRef.nativeLocal("proot", WORKSPACE)
        val selected = WorkspaceRef.nativeLocal("chroot", WORKSPACE)
        val saved = row(OTHER).copy(backendInstanceId = stored.backendInstanceId, workspaceId = stored.workspaceId)
        val recent = row(PARENT).copy(backendInstanceId = selected.backendInstanceId, workspaceId = selected.workspaceId)
        fixture.sessionRows[OTHER] = saved
        fixture.sessionRows[PARENT] = recent
        fixture.savedSelections["workspace-ref:local:$WORKSPACE"] = OTHER
        fixture.savedSelections["workspace-ref:${selected.stableKey}"] = PARENT
        coEvery { fixture.generalSettings.startupSessionMode() } returns StartupSessionMode.RECENT_SESSION
        coEvery { fixture.sessions.getMostRecentSessionOfWorkspace(selected) } returns recent
        vm.setWorkspace(WORKSPACE, SOURCE, selected)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(stored, fixture.sessionRows.getValue(OTHER).workspaceRef)
        assertNoNewExecution()
    }

    @Test
    fun coldStartWithoutUiEnvelopeShowsBoundSavedParentForItsPendingDirectChild() = runTest(dispatcher) {
        val ref = WorkspaceRef.nativeLocal("profile", WORKSPACE)
        val key = "workspace-ref:${ref.stableKey}"
        val recent = row(PARENT).copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        val saved = recent.copy(id = OTHER, executionGeneration = 3)
        val child = saved.copy(id = CHILD, parentId = OTHER, executionGeneration = 6)
        listOf(recent, saved, child).forEach { fixture.sessionRows[it.id] = it }
        fixture.savedSelections[key] = OTHER
        every { fixture.sessions.getSessionsOfWorkspace(ref) } returns flowOf(listOf(recent, saved))
        every { fixture.sessions.getSessionsOfWorkspace(ref, rootsOnly = false) } returns
            flowOf(listOf(recent, saved, child))
        coEvery { fixture.sessions.getMostRecentSessionOfWorkspace(ref) } returns recent
        val environment = Json.encodeToString(ProjectMemoryIdentity("local_proot", projectRoot = WORKSPACE, profileId = "profile"))
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 3)) } returns
            flowOf(listOf(pending(CHILD, 6, environment)))
        vm.setWorkspace("", "initializing")
        runCurrent()
        vm.setWorkspace(WORKSPACE, SOURCE, ref)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(OTHER, fixture.savedSelections[key])
        coVerify(exactly = 0) { fixture.sessions.recycleEmptySessions(ref, any()) }
        assertNoNewExecution()
    }

    @Test
    fun pendingTurnUsesItsExecutionProfileRatherThanTheProfileThatCreatedTheChat() = runTest(dispatcher) {
        val original = WorkspaceRef.nativeLocal("proot", WORKSPACE)
        val selected = WorkspaceRef.nativeLocal("chroot", WORKSPACE)
        val saved = row(OTHER).copy(backendInstanceId = original.backendInstanceId, workspaceId = original.workspaceId)
        val recent = row(PARENT).copy(backendInstanceId = selected.backendInstanceId, workspaceId = selected.workspaceId)
        fixture.sessionRows[OTHER] = saved
        fixture.sessionRows[PARENT] = recent
        fixture.savedSelections["workspace-ref:local:$WORKSPACE"] = OTHER
        coEvery { fixture.sessions.getMostRecentSessionOfWorkspace(selected) } returns recent
        val environment = Json.encodeToString(ProjectMemoryIdentity("local_proot", projectRoot = WORKSPACE, profileId = "chroot"))
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 0)) } returns
            flowOf(listOf(pending(OTHER, environment = environment)))
        vm.setWorkspace(WORKSPACE, SOURCE, selected)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun staleGenerationForeignChildAndNonChildCannotOverrideNewSessionPreference() = runTest(dispatcher) {
        fixture.savedSelections[WORKSPACE] = OTHER
        val ref = WorkspaceRef.nativeLocal("foreign", WORKSPACE)
        fixture.sessionRows[CHILD] = row(CHILD).copy(parentId = OTHER,
            backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 0)) } returns
            flowOf(listOf(pending(OTHER, 1), pending(CHILD), pending(PARENT)))
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun generationChangeDuringPendingReadInvalidatesColdSelection() = runTest(dispatcher) {
        fixture.savedSelections[WORKSPACE] = OTHER
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 0)) } returns flow {
            fixture.sessionRows[OTHER] = row(OTHER).copy(executionGeneration = 1)
            emit(listOf(pending(OTHER)))
        }
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(1L, fixture.sessionRows.getValue(OTHER).executionGeneration)
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun explicitSelectionDuringColdPendingReadWinsWithoutReselection() = runTest(dispatcher) {
        val release = delayPendingRead()
        vm.selectSession(CHILD)
        release.complete(Unit)
        runCurrent()
        assertEquals(CHILD, vm.currentSessionId.value)
        coVerify(exactly = 1) { fixture.selectionStore.save(CHILD, WORKSPACE) }
        coVerify(exactly = 0) { fixture.selectionStore.save(OTHER, WORKSPACE) }
        assertNoNewExecution()
    }

    @Test
    fun switchingSourceAtSamePathDoesNotRestartColdPendingRead() = runTest(dispatcher) {
        val release = delayPendingRead()
        vm.setWorkspace(WORKSPACE, "new-source")
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        verify(exactly = 1) { fixture.recoveryRepository.observePending(any<RecoveryScope>()) }
        assertNoNewExecution()
    }

    @Test
    fun bubbleExcludesActualRequestUntilCleanupEndsEvenWithoutStreamingState() = runTest(dispatcher) {
        val scope = RecoveryScope(PARENT, WORKSPACE, 0)
        every { fixture.recoveryRepository.observePending(scope) } returns flowOf(listOf(pending(PARENT), pending(CHILD)))
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        val initial = vm.recoveryBubble.first { it.scope == scope && it.items.size == 2 }
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { fixture.sessions.getSessionById(CHILD) } coAnswers {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanup.complete(Unit)
                    release.await()
                }
            }
        }
        val owner = vm.executeAgentRequestStream("child", targetSessionId = CHILD)
        try {
            entered.await()
            val hidden = vm.recoveryBubble.first { it.scope == scope && CHILD in it.runningSessions }
            assertEquals(listOf(PARENT), hidden.items.map { it.target.sessionId })
            owner.cancel()
            cleanup.await()
            runCurrent()
            assertFalse(owner.isCompleted)
            assertEquals(hidden, vm.recoveryBubble.value)
        } finally {
            release.complete(Unit)
            owner.cancelAndJoin()
        }
        vm.recoveryBubble.first { it == initial }
        assertNoNewExecution()
    }

    @Test
    fun coldProcessUsesRecentPreferenceAndPathKeyedSelectionStore() = runTest(dispatcher) {
        val handle = saveRealSelection().also { it["chat_ui_process"] = "previous-process" }
        coEvery { fixture.generalSettings.startupSessionMode() } returns StartupSessionMode.RECENT_SESSION
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun restoredSessionMustStillExist() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.sessionRows.remove(OTHER)
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun restoredSessionMustBelongToCurrentWorkspace() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.sessionRows[OTHER] = row(OTHER, "/other")
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun samePathWithNewSelectionAuthorityRejectsUiEnvelope() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.closeUi()
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 0)) } returns flowOf(listOf(pending(OTHER)))
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, "new-source")
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        verify(exactly = 0) { fixture.recoveryRepository.observePending(any<RecoveryScope>()) }
        assertNoNewExecution()
    }

    @Test
    fun samePathAuthorityChangeReloadsSelectionInExistingViewModel() = runTest(dispatcher) {
        saveRealSelection()
        vm.setWorkspace(WORKSPACE, "new-source")
        assertNull(vm.currentSessionId.value)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun blankInitializationSelectionClearsUiWithoutConsumingRestorableIdentity() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace("", "initializing")
        runCurrent()
        assertNull(vm.currentSessionId.value)
        assertFalse(vm.sessionsLoading.value)
        assertEquals(OTHER, handle.get<String>("chat_ui_session"))
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertNoNewExecution()
    }

    @Test
    fun explicitSelectionBeforeRestorationCollectorWins() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        vm.selectSession(CHILD)
        runCurrent()
        assertEquals(CHILD, vm.currentSessionId.value)
        assertEquals(CHILD, fixture.savedSelections[WORKSPACE])
        coVerify(exactly = 1) { fixture.selectionStore.save(CHILD, WORKSPACE) }
        assertNoNewExecution()
    }

    @Test
    fun explicitSelectionDuringRestoreWinsAndIsSaved() = runTest(dispatcher) {
        val handle = saveRealSelection()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { fixture.selectionStore.load(WORKSPACE) } coAnswers {
            entered.complete(Unit)
            release.await()
            OTHER
        }
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        entered.await()
        assertTrue(vm.sessionsLoading.value)
        vm.selectSession(CHILD)
        release.complete(Unit)
        runCurrent()
        assertEquals(CHILD, vm.currentSessionId.value)
        assertEquals(CHILD, handle.get<String>("chat_ui_session"))
        assertNoNewExecution()
    }

    @Test
    fun switchingWorkspaceCancelsPendingUiRestore() = runTest(dispatcher) {
        val handle = saveRealSelection()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { fixture.selectionStore.load(WORKSPACE) } coAnswers {
            entered.complete(Unit)
            release.await()
            OTHER
        }
        coEvery { fixture.generalSettings.startupSessionMode() } returns StartupSessionMode.RECENT_SESSION
        fixture.savedSelections["/other"] = FOREIGN
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        entered.await()
        vm.setWorkspace("/other", "other-source")
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(FOREIGN, vm.currentSessionId.value)
        assertFalse(vm.sessionsLoading.value)
        coVerify(exactly = 0) { fixture.selectionStore.save(OTHER, "/other") }
        assertNoNewExecution()
    }

    @Test
    fun runningSavedSelectionRetainsPriorityOverIdleUiEnvelope() = runTest(dispatcher) {
        val handle = saveRealSelection()
        fixture.savedSelections[WORKSPACE] = PARENT
        val running = Job()
        fixture.jobs[PARENT] = running
        try {
            fixture.closeUi()
            fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
            runCurrent()
            assertEquals(PARENT, vm.currentSessionId.value)
            assertSame(running, fixture.jobs[PARENT])
            assertNoNewExecution()
        } finally {
            running.cancel()
        }
    }

    @Test
    fun selectionReadFailureEndsLoadingAndCanRetryRestorableIdentity() = runTest(dispatcher) {
        val handle = saveRealSelection()
        coEvery { fixture.selectionStore.load(WORKSPACE) } throws IllegalStateException("read failed")
        fixture.closeUi()
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertFalse(vm.sessionsLoading.value)
        assertNotNull(vm.sessionsError.value)
        assertNull(vm.currentSessionId.value)
        coEvery { fixture.selectionStore.load(WORKSPACE) } returns OTHER
        vm.retrySessionLoading()
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertFalse(vm.sessionsLoading.value)
        assertNull(vm.sessionsError.value)
        assertNoNewExecution()
    }

    @Test
    fun sessionListFailureIsNotRenderedAsSuccessfulEmptyListAndRetryLoadsIt() = runTest(dispatcher) {
        every { fixture.chatSessions.getRootSessionsByWorkspace(WORKSPACE) } returns flow {
            throw IllegalStateException("list failed")
        }
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertFalse(vm.sessionsLoading.value)
        assertNotNull(vm.sessionsError.value)
        every { fixture.chatSessions.getRootSessionsByWorkspace(WORKSPACE) } returns flow {
            emit(listOf(fixture.sessionRows.getValue(PARENT), fixture.sessionRows.getValue(OTHER)))
        }
        vm.retrySessionLoading()
        runCurrent()
        assertFalse(vm.sessionsLoading.value)
        assertNull(vm.sessionsError.value)
        assertEquals(setOf(PARENT, OTHER), vm.sessions.value.map { it.id }.toSet())
        assertNoNewExecution()
    }

    @Test
    fun restoredSelectionListRetryDoesNotReinitializeOrRecycleOtherEmptySessions() = runTest(dispatcher) {
        val initialCleanup = CompletableDeferred<Unit>()
        coEvery { fixture.sessions.recycleEmptySessions(WORKSPACE, any()) } coAnswers {
            initialCleanup.complete(Unit)
            0
        }
        vm.setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        initialCleanup.await()
        val handle = saveRealSelection()
        fixture.closeUi()
        coEvery { fixture.sessions.recycleEmptySessions(WORKSPACE, any()) } coAnswers {
            fixture.sessionRows.remove(PARENT)
            fixture.sessionRows.remove(CHILD)
            1
        }
        every { fixture.chatSessions.getRootSessionsByWorkspace(WORKSPACE) } returns flow {
            throw IllegalStateException("list failed")
        }
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, SOURCE)
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertNotNull(vm.sessionsError.value)
        coVerify(exactly = 1) { fixture.sessions.recycleEmptySessions(WORKSPACE, any()) }
        val retainedSessions = fixture.sessionRows.toMap()
        clearMocks(fixture.sessions, fixture.selectionStore, answers = false)
        every { fixture.chatSessions.getRootSessionsByWorkspace(WORKSPACE) } returns flow {
            emit(fixture.sessionRows.values.filter { it.workspacePath == WORKSPACE && it.parentId == null })
        }
        vm.retrySessionLoading()
        runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(retainedSessions, fixture.sessionRows)
        assertTrue(PARENT in fixture.sessionRows)
        assertTrue(CHILD in fixture.sessionRows)
        assertFalse(vm.sessionsLoading.value)
        assertNull(vm.sessionsError.value)
        coVerify(exactly = 0) { fixture.selectionStore.load(any()) }
        coVerify(exactly = 0) { fixture.sessions.getMostRecentSessionOfWorkspace(any<String>()) }
        coVerify(exactly = 0) { fixture.sessions.recycleEmptySessions(any<String>(), any()) }
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
        assertNoNewExecution()
    }

    private fun pending(id: String, generation: Long = 0, environment: String = "environment") = RecoveryItem(
        RecoveryRequest("request-$id", id, generation, environment, "input-$id", 0,
            RecoveryStatus.AWAITING_CONFIRMATION, null, 0, 0, 0, 1, 1),
        RecoveryRequestPayload("pending", WORKSPACE), null, null, emptyList(), emptyList(), null
    )

    private fun delayPendingRead(): CompletableDeferred<Unit> {
        fixture.savedSelections[WORKSPACE] = OTHER
        val release = CompletableDeferred<Unit>()
        every { fixture.recoveryRepository.observePending(RecoveryScope(OTHER, WORKSPACE, 0)) } returns flow {
            release.await()
            emit(listOf(pending(OTHER)))
        }
        vm.setWorkspace(WORKSPACE, SOURCE)
        dispatcher.scheduler.runCurrent()
        assertTrue(vm.sessionsLoading.value)
        assertNull(vm.currentSessionId.value)
        return release
    }

    private fun saveRealSelection(): SavedStateHandle {
        vm.setWorkspace(WORKSPACE, SOURCE)
        dispatcher.scheduler.runCurrent()
        vm.selectSession(OTHER)
        dispatcher.scheduler.runCurrent()
        assertEquals(OTHER, vm.currentSessionId.value)
        val state = fixture.savedStateHandle
        return SavedStateHandle(state.keys().associateWith { key -> state.get<Any?>(key) })
    }

    private fun assertNoNewExecution() {
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.claim(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.claimPending(any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.clearExplicitHold(any()) }
        assertNull(fixture.plans.pendingPlan.value)
        assertTrue(vm.queuedRequests.value.isEmpty())
    }

    private fun row(id: String, workspace: String = WORKSPACE) = ChatSessionEntity(
        id, id, 1, 2, workspacePath = workspace, providerId = "provider", model = "model"
    )

    private companion object {
        const val WORKSPACE = "/work"
        const val SOURCE = "workspace-selection"
        const val OTHER = "idle-selected"
        const val FOREIGN = "foreign"
    }
}
