package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
        fixture.reopenUi(handle).setWorkspace(WORKSPACE, "new-source")
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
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
