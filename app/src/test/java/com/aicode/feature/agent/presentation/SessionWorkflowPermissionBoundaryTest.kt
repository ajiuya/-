package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.plugin.runtime.PluginApprovalChoice
import com.aicode.feature.plugin.runtime.PluginApprovalCoordinator
import com.aicode.feature.plugin.runtime.PluginApprovalOperation
import com.aicode.feature.plugin.runtime.PluginSessionApprovalScope
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class SessionWorkflowPermissionBoundaryTest {
    private val dispatcher = StandardTestDispatcher()
    private val workflowId = "test.boundary:review"
    private val ids = listOf(PARENT, CHILD, "other")

    @Test fun eachBusyReasonRejectsWorkflowChangeWithoutRevokingOrChangingAnySession() = runTest(dispatcher) {
        for (busy in listOf("pendingTool", "pendingPlan", "activeWorkflow", "queuedRequest")) withFixture(null) {
            val manager = runtime.manager
            val holds = mutableListOf<Job>()
            try {
                when (busy) {
                    "pendingTool" -> holds += launch {
                        runtime.permissions.awaitApproval(PendingToolPermission("tool", "Bash", "Review", "Summary", "Details", "{}", sessionId = PARENT))
                    }
                    "pendingPlan" -> holds += launch {
                        runtime.plans.awaitApproval(PendingPlanApproval(id = "plan", sessionId = PARENT, title = "Review", plan = "Plan"))
                    }
                    "activeWorkflow" -> {
                        val entered = CompletableDeferred<Unit>()
                        every { runtime.workflow.executeEvents(any(), any(), any()) } returns flow {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                        holds += manager.executeAgentRequestStream("running", projectRoot = "/work", targetSessionId = PARENT, skipTitleUpdate = true)
                        entered.await()
                    }
                    "queuedRequest" -> {
                        val placeholder = Job().also { holds += it; runtime.jobs[PARENT] = it }
                        val accepted = CompletableDeferred<String?>()
                        manager.enqueueAgentRequest("queued", projectRoot = "/work", targetSessionId = PARENT, onAcceptance = { accepted.complete(it) })
                        assertEquals(PARENT, accepted.await())
                        runCurrent()
                        runtime.jobs.remove(PARENT)
                        placeholder.cancelAndJoin()
                        assertEquals("queued", manager.queuedRequests.value[PARENT]?.single()?.request)
                        assertFalse(manager.isSessionRunning(PARENT))
                    }
                }
                runCurrent()
                val rows = database.chatSessionDao().getAllOnce().associateBy { it.id }
                val states = manager.agentStates.value
                val queued = manager.queuedRequests.value
                val jobs = runtime.jobs.toMap()
                val tool = runtime.permissions.pendingForSession(PARENT)
                val plan = runtime.plans.pendingForSession(PARENT)
                assertTrue(busy, when (busy) {
                    "pendingTool" -> tool != null; "pendingPlan" -> plan != null
                    "activeWorkflow" -> manager.isSessionRunning(PARENT); else -> queued[PARENT]?.size == 1
                })
                val failure = runCatching { manager.setSessionWorkflow(PARENT, workflowId) }.exceptionOrNull()
                assertTrue("$busy: $failure", failure is SessionManagementException)
                assertEquals(busy, SessionManagementFailure.BUSY, (failure as SessionManagementException).failure)
                assertEquals(setOf(PARENT), failure.sessionIds)
                coVerify(exactly = 0) { sessions.updateWorkflow(any(), any(), any(), any(), any()) }
                coVerify(exactly = 0) { sessions.revokeManagementPermissions(any()) }
                verify(exactly = 0) { root.revokeSessionPermits(any()); shizuku.revokeSessionPermits(any()) }
                verify(exactly = 0) { runtime.persistence.releaseSessionCache(any()) }
                assertEquals(rows, database.chatSessionDao().getAllOnce().associateBy { it.id })
                assertEquals(states, manager.agentStates.value)
                assertEquals(queued, manager.queuedRequests.value)
                assertEquals(jobs, runtime.jobs)
                assertEquals(tool, runtime.permissions.pendingForSession(PARENT))
                assertEquals(plan, runtime.plans.pendingForSession(PARENT))
                for (id in ids) {
                    assertTrue(grants.isAllowed(id, "session-grant"))
                    assertTrue(pluginApproval(pluginApprovals, id))
                    assertEquals("fingerprint-$id", runtime.dependencies.fileVersions.get(id, "/work/file"))
                }
            } finally {
                holds.forEach { it.cancelAndJoin() }
            }
        }
    }

    @Test fun idleWorkflowSelectionAndBuiltinReturnPersistAndRevokeTheManagedTreeOnly() = runTest(dispatcher) {
        for (selected in listOf(workflowId, AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID)) {
            withFixture(if (selected == workflowId) null else workflowId) {
                val before = database.chatSessionDao().getAllOnce().associateBy { it.id }
                val expected = selected.takeUnless { it == AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID }
                assertTrue(runtime.manager.setSessionWorkflow(PARENT, selected))
                coVerifyOrder {
                    sessions.checkManagementReady(any(), false)
                    sessions.updateWorkflow(PARENT, ref, 0L, expected, null)
                    sessions.revokeManagementPermissions(setOf(PARENT, CHILD))
                }
                assertEquals(before.getValue(PARENT).copy(workflowId = expected, workflowState = null), database.chatSessionDao().getById(PARENT))
                assertEquals(before.getValue(CHILD), database.chatSessionDao().getById(CHILD))
                for (id in listOf(PARENT, CHILD)) {
                    assertFalse(grants.isAllowed(id, "session-grant"))
                    assertFalse(pluginApproval(pluginApprovals, id, PluginApprovalChoice.REJECT))
                    verify(exactly = 1) { root.revokeSessionPermits(id); shizuku.revokeSessionPermits(id) }
                    verify(exactly = 1) { runtime.persistence.releaseSessionCache(id); runtime.workflow.discardCompactionCheckpoint(id) }
                    assertFalse(runtime.manager.agentStates.value.containsKey(id))
                    assertNull(runtime.dependencies.fileVersions.get(id, "/work/file"))
                }
                assertEquals(before.getValue("other"), database.chatSessionDao().getById("other"))
                assertTrue(grants.isAllowed("other", "session-grant"))
                assertTrue(pluginApproval(pluginApprovals, "other"))
                assertEquals(mapOf("other" to AgentUIState.Idle), runtime.manager.agentStates.value)
                assertEquals("fingerprint-other", runtime.dependencies.fileVersions.get("other", "/work/file"))
                verify(exactly = 0) { root.revokeSessionPermits("other"); shizuku.revokeSessionPermits("other") }
                verify(exactly = 0) { runtime.persistence.releaseSessionCache("other"); runtime.workflow.discardCompactionCheckpoint("other") }
                assertTrue(runtime.manager.deletedSessions.value.isEmpty())
            }
        }
    }

    private suspend fun pluginApproval(approvals: PluginApprovalCoordinator, id: String, choice: PluginApprovalChoice? = null) = coroutineScope {
        val scope = PluginSessionApprovalScope("test.boundary", "install", "content", 1, id, null, "source", "command", "policy")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            approvals.awaitApproval(scope.pluginId, "Review", PluginApprovalOperation.EXECUTE_COMMAND, "command", emptyFlow(), {}, sessionScope = scope)
        }
        if (choice == null) assertNull(approvals.pending.value) else approvals.resolve(requireNotNull(approvals.pending.value).id, choice)
        result.await()
    }

    private suspend fun withFixture(currentWorkflow: String?, check: suspend BoundaryFixture.() -> Unit) {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        var runtime: SubAgentViewModelQueueFixture? = null
        try {
            val profile = ContainerProfile.BUILTIN_ALPINE
            val ref = WorkspaceRef.nativeLocal(profile.id, "/work")
            val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("work", "/work", ref = ref)))
            val repository = mockk<WorkspaceRepository>()
            every { repository.selection } returns selection
            every { repository.browserWorkspaceToken } returns MutableStateFlow(null)
            every { repository.currentWorkspaceRef() } returns ref
            val backends = ExecutionBackendRegistry()
            val backend = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, ref.backendInstanceId,
                "Local", BackendCapabilities(), mockk(), mockk(relaxed = true), null)
            backends.publish(backend, Any()) {}
            assertTrue(backends.setActiveBackend(backend.id))
            val workflows = AgentWorkflowRegistry()
            val grants = SessionPermissionGrantRepository(context)
            val pluginApprovals = PluginApprovalCoordinator()
            val root = mockk<RootCommandManager>()
            val shizuku = mockk<ShizukuManager>()
            every { root.revokeSessionPermits(any()) } just Runs
            every { shizuku.revokeSessionPermits(any()) } just Runs
            val recovery = RecoveryRepository(database.agentRecoveryDao())
            val sessions = spyk(SessionUseCase(database.chatSessionDao(), database.agentMessageDao(), database.subAgentInteractionDao(),
                recoveryRepository = recovery, managementDatabase = database, sessionGrants = grants, rootCommands = root,
                shizukuCommands = shizuku, pluginApprovals = pluginApprovals))
            val rows = ids.map { id -> ChatSessionEntity(id, id, 1, 1, "/work", providerId = "provider", model = "model",
                parentId = PARENT.takeIf { id == CHILD }, backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId,
                workflowId = currentWorkflow, workflowState = "old-state") }
            database.chatSessionDao().upsertAll(rows)
            runtime = SubAgentViewModelQueueFixture(context, recovery, ToolPermissionManager(grants), dispatcher,
                dependencyOverrides = { original ->
                    val settings = original.containerSettingsRepository
                    every { settings.activeProfileFlow } returns MutableStateFlow(profile)
                    every { settings.activeProfileIdFlow } returns MutableStateFlow(profile.id)
                    spyk(original).also { injected ->
                        every { injected.containerSettingsRepository } returns settings
                        every { injected.sessionUseCase } returns sessions
                        every { injected.chatSessionDao } returns database.chatSessionDao()
                        every { injected.workflowRegistry } returns workflows
                        every { injected.workspaceRepository } returns repository
                        every { injected.backendRegistry } returns backends
                    }
                }, configureBeforeStart = {
                    sessionRows.clear()
                    rows.forEach { sessionRows[it.id] = it }
                    coEvery { projectIdentityResolver.capture(any(), any(), any()) } returns ProjectMemoryCapture(projectIdentity.copy(profileId = profile.id)) {}
                    workflows.syncPluginWorkflows("test.boundary", listOf(WorkflowDescriptor(workflowId, "Review", "test.boundary") to workflow), Any()) {}
                })
            assertTrue(runtime.manager.awaitReady())
            dispatcher.scheduler.runCurrent()
            runtime.agentStates.value = ids.associateWith { AgentUIState.Idle }
            for (id in ids) {
                grants.allow(id, "session-grant")
                assertTrue(pluginApproval(pluginApprovals, id, PluginApprovalChoice.ALWAYS_SESSION))
                runtime.dependencies.fileVersions.recordRead(id, "/work/file", "fingerprint-$id")
            }
            check(BoundaryFixture(runtime, database, sessions, grants, pluginApprovals, root, shizuku, ref))
        } finally {
            try {
                runtime?.closeUi()
                runtime?.manager?.closeForTest()
                runtime?.close()
                dispatcher.scheduler.runCurrent()
            } finally {
                database.close()
                unmockkObject(TaskKeepaliveController)
                Dispatchers.resetMain()
            }
        }
    }

    private data class BoundaryFixture(val runtime: SubAgentViewModelQueueFixture, val database: AgentDatabase,
        val sessions: SessionUseCase, val grants: SessionPermissionGrantRepository, val pluginApprovals: PluginApprovalCoordinator,
        val root: RootCommandManager, val shizuku: ShizukuManager, val ref: WorkspaceRef)
}
