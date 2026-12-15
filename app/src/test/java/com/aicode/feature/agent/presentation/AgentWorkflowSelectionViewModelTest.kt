package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.session.belongsToChatWorkspace
import com.aicode.feature.agent.domain.session.chatKey
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AgentWorkflowSelectionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val local = WorkspaceRef.nativeLocal("local-profile", "/work")
    private val other = WorkspaceRef.nativeLocal("other-profile", "/work")
    private val plugin = WorkspaceRef.plugin("test.sample", "backend", "workspace")

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>()) {
            sessionRows[BOUND] = row(BOUND, local)
            sessionRows[FOREIGN] = row(FOREIGN, other)
            sessionRows[PLUGIN] = row(PLUGIN, plugin)
            sessionRows[INVALID] = row(INVALID).copy(backendInstanceId = "broken", workspaceId = "workspace")
            every { chatSessions.getRootSessionsByWorkspace(any<String>()) } answers {
                flowOf(sessionRows.values.filter { it.workspacePath == firstArg<String>() && it.backendInstanceId == null && it.workspaceId == null && it.parentId == null })
            }
            coEvery { sessions.getMostRecentSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
                val ref = firstArg<WorkspaceRef>()
                sessionRows.values.firstOrNull { it.belongsToChatWorkspace(ref) && it.parentId == null }
            }
            coEvery { sessions.getEmptySessionOfWorkspace(any<WorkspaceRef>()) } returns null
            coEvery { sessions.getFirstSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
                val ref = firstArg<WorkspaceRef>()
                sessionRows.values.firstOrNull { it.belongsToChatWorkspace(ref) && it.parentId == null }
            }
            every { sessions.newSessionEntity(any<WorkspaceRef>(), any<String>(), any(), any(), any(), any(), any()) } answers {
                row(CREATED, firstArg<WorkspaceRef>())
            }
            coEvery { sessions.upsertSession(any()) } coAnswers {
                val row = firstArg<ChatSessionEntity>()
                sessionRows[row.id] = row
            }
        }
        vm.setWorkspace("/work", "selection")
        dispatcher.scheduler.runCurrent()
    }

    @After fun cleanup() {
        try {
            fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test fun emptyLegacySessionRequiresAnExplicitAssociationAndCancelKeepsItUnchanged() = runTest(dispatcher) {
        assertEquals(PARENT, vm.currentSessionId.value)
        assertNull(vm.legacyAssociationPending.value)
        vm.requestLegacySessionAssociation()
        assertEquals(PARENT, vm.legacyAssociationPending.value?.id)
        assertNull(fixture.sessionRows[PARENT]?.workspaceRef)
        coVerify(exactly = 0) { fixture.sessions.associateLegacySessions(any(), any(), any(), any()) }
        vm.cancelLegacySessionAssociation()
        assertNull(vm.legacyAssociationPending.value)
        assertNull(fixture.sessionRows[PARENT]?.workspaceRef)
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test fun sendingFromAnEmptyLegacySessionRequestsAssociationWithoutEnqueuingOrReplaying() = runTest(dispatcher) {
        vm.setWorkspace("/work", "bound-selection", local); runCurrent()
        vm.selectSession(PARENT); runCurrent()
        var accepted = "unanswered"
        vm.enqueueAgentRequest("keep this request", onAcceptance = { accepted = it ?: "rejected" })
        runCurrent()
        assertEquals("rejected", accepted)
        assertEquals(PARENT, vm.legacyAssociationPending.value?.id)
        assertNull(fixture.sessionRows[PARENT]?.workspaceRef)
        assertTrue(fixture.manager.queuedRequests.value.values.all { it.isEmpty() })
        assertTrue(fixture.jobs.isEmpty())
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.sessions.associateLegacySessions(any(), any(), any(), any()) }
    }

    @Test fun sourceChangeDismissesLegacyConfirmationAndCannotConfirmThePreviousSource() = runTest(dispatcher) {
        vm.requestLegacySessionAssociation()
        vm.setWorkspace("/work", "another-selection")
        vm.confirmLegacySessionAssociation()
        runCurrent()
        assertNull(vm.legacyAssociationPending.value)
        coVerify(exactly = 0) { fixture.sessions.associateLegacySessions(any(), any(), any(), any()) }
        assertTrue(fixture.jobs.isEmpty())
    }

    @Test fun unavailableWorkflowNeverCallsTheMutationOrFallsBack() = runTest(dispatcher) {
        vm.setWorkspace("/work", "bound-selection", local); runCurrent()
        assertEquals(BOUND, vm.currentSessionId.value)
        vm.selectSessionWorkflow("test.removed:workflow"); runCurrent()
        assertEquals(R.string.chat_workflow_unavailable, vm.workflowProblem.value)
        assertNull(fixture.sessionRows[BOUND]?.workflowId)
        coVerify(exactly = 0) { fixture.sessions.updateWorkflow(any(), any(), any(), any(), any()) }
        assertFalse(vm.workflowBusy.value)
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test fun nativeListSharesBothProfilesAndKeepsTheSelectedChatWhenSwitching() = runTest(dispatcher) {
        fixture.sessionRows[CHILD] = row(CHILD, other).copy(parentId = FOREIGN)
        vm.setWorkspace("/work", "local-selection", local); runCurrent()
        assertEquals(setOf(PARENT, BOUND, FOREIGN), vm.sessions.value.mapTo(hashSetOf()) { it.id })
        assertEquals(BOUND, vm.currentSessionId.value)
        assertEquals(listOf(CHILD), vm.subSessionsByParent.value[FOREIGN]?.map { it.id })
        assertTrue(vm.openManagedSession(FOREIGN, "/work", "local-selection") {})
        runCurrent()
        assertEquals(FOREIGN, fixture.savedSelections["workspace-ref:${local.chatKey}"])
        vm.setWorkspace("", "switching"); runCurrent()
        vm.setWorkspace("/work", "other-selection", other); runCurrent()
        assertEquals(FOREIGN, vm.currentSessionId.value)
        assertEquals(setOf(PARENT, BOUND, FOREIGN), vm.sessions.value.mapTo(hashSetOf()) { it.id })
        vm.setWorkspace("/work", "returned", local); runCurrent()
        assertEquals(FOREIGN, vm.currentSessionId.value)
        assertEquals(other, fixture.sessionRows.getValue(FOREIGN).workspaceRef)
        assertFalse(vm.openManagedSession(PLUGIN, "/work", "returned") {})
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
    }

    @Test fun sharedDirectoryDoesNotAuthorizeAnUnrelatedChildFromAnotherProfile() = runTest(dispatcher) {
        fixture.sessionRows[CHILD] = row(CHILD, other).copy(parentId = BOUND)
        vm.setWorkspace("/work", "local-selection", local)
        runCurrent()
        assertTrue(vm.subSessionsByParent.value[BOUND].isNullOrEmpty())
        vm.openSubAgentSession(BOUND, CHILD)
        runCurrent()
        assertEquals(BOUND, vm.currentSessionId.value)
    }

    @Test fun samePathPluginSwitchShowsOnlyTheExactReference() = runTest(dispatcher) {
        vm.setWorkspace("/work", "local-selection", local); runCurrent()
        vm.setWorkspace("/work", "plugin-selection", plugin); runCurrent()
        assertEquals(listOf(PLUGIN), vm.sessions.value.map { it.id })
        assertEquals(PLUGIN, vm.currentSessionId.value)
        assertEquals(PLUGIN, fixture.savedSelections["workspace-ref:${plugin.stableKey}"])
        assertEquals(BOUND, fixture.savedSelections["workspace-ref:${local.chatKey}"])
    }

    @Test fun newBoundSessionDoesNotReuseAnEmptyLegacySessionAtTheSamePath() = runTest(dispatcher) {
        vm.setWorkspace("/work", "local-selection", local); runCurrent()
        vm.selectSession(PARENT); runCurrent()
        vm.newSession().join(); runCurrent()
        assertEquals(CREATED, vm.currentSessionId.value)
        assertEquals(local, fixture.sessionRows[CREATED]?.workspaceRef)
        assertNull(fixture.sessionRows[PARENT]?.workspaceRef)
        coVerify(exactly = 1) { fixture.sessions.upsertSession(match { it.id == CREATED && it.workspaceRef == local }) }
    }

    @Test fun malformedIdentityIsReadOnlyAndCannotBeTreatedAsLegacy() = runTest(dispatcher) {
        vm.selectSession(INVALID); runCurrent()
        assertTrue(vm.currentSessionState.value?.hasInvalidWorkspaceIdentity == true)
        vm.requestLegacySessionAssociation()
        assertNull(vm.legacyAssociationPending.value)
        assertEquals(R.string.chat_workspace_identity_invalid, vm.workflowProblem.value)
        coVerify(exactly = 0) { fixture.sessions.associateLegacySessions(any(), any(), any(), any()) }
    }

    @Test fun workspaceMatchingSharesOnlyValidLocalReferencesAtTheSameRoot() {
        val legacy = fixture.sessionRows.getValue(PARENT)
        assertTrue(sessionMatchesWorkspace(legacy, "/work", local))
        assertFalse(sessionMatchesWorkspace(legacy, "/work", local, allowLegacy = false))
        assertFalse(sessionMatchesWorkspace(legacy, "/work", plugin))
        val shared = fixture.sessionRows.getValue(FOREIGN)
        assertTrue(sessionMatchesWorkspace(shared, "/work", local, allowLegacy = false))
        assertFalse(sessionMatchesWorkspace(shared, "/other", local))
        assertFalse(sessionMatchesWorkspace(shared, "/work", WorkspaceRef.nativeSsh("host", 22, "user", "/work")))
        assertFalse(sessionMatchesWorkspace(shared, "/work", plugin))
        assertFalse(sessionMatchesWorkspace(shared.copy(workspacePath = "/other"), "/work", local))
        assertFalse(sessionMatchesWorkspace(fixture.sessionRows.getValue(INVALID), "/work", local))
        assertFalse(sessionMatchesWorkspace(fixture.sessionRows.getValue(BOUND), "/work", null))
    }

    private fun row(id: String, ref: WorkspaceRef? = null) = ChatSessionEntity(
        id, id, 1, 1, workspacePath = "/work", providerId = "provider", model = "model",
        backendInstanceId = ref?.backendInstanceId, workspaceId = ref?.workspaceId
    )

    companion object {
        private const val BOUND = "bound"
        private const val FOREIGN = "foreign"
        private const val PLUGIN = "plugin"
        private const val INVALID = "invalid"
        private const val CREATED = "created"
    }
}
