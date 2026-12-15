package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.DelegatingAgentWorkflow
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginContribution
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.plugin.domain.PluginWorkflowCapabilitiesRef
import com.aicode.feature.plugin.domain.PluginWorkflowDefinition
import com.aicode.feature.plugin.domain.PluginWorkflowHandlersRef
import com.aicode.feature.plugin.runtime.BinaryStreamChunk
import com.aicode.feature.plugin.runtime.PluginAgentWorkflowAdapter
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginRuntimeManager
import com.aicode.feature.plugin.runtime.PluginWorkflowEventBus
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.aicode.feature.credentials.domain.repository.CredentialRepository
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
class PluginWorkflowRunManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private lateinit var database: AgentDatabase
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var sessions: SessionUseCase
    private lateinit var recovery: RecoveryRepository
    private lateinit var repository: WorkspaceRepository
    private lateinit var selected: Workspace
    private lateinit var capture: PluginCapture
    private lateinit var definition: PluginWorkflowDefinition
    private lateinit var publication: ExecutionBackendRegistry.Publication
    private lateinit var grants: SessionPermissionGrantRepository
    private val backends = ExecutionBackendRegistry()
    private val workflows = AgentWorkflowRegistry()
    private val workflowOwner = Any()
    private val plugins = mockk<PluginManager>()
    private val gateway = mockk<PluginHostGateway>()
    private val runtime = mockk<PluginRuntimeManager>()
    private val files = mockk<FileAccessProvider>(relaxed = true)
    private val nativeTool = mockk<AgentTool>(relaxed = true)
    private val rootCommands = mockk<RootCommandManager>()
    private val shizukuCommands = mockk<ShizukuManager>()
    private val invocations = mutableListOf<PluginInvocationContext>()
    private val capturedTurns = mutableListOf<WorkflowTurnContext>()
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val mode = ExecutionModeHolder()
    private var peerScript: suspend FlowCollector<BinaryStreamChunk>.(JsonObject) -> Unit = { args ->
        emit(event(args, 0, "completed"))
    }
    private val manager get() = fixture.manager
    private val ref get() = requireNotNull(selected.ref)
    private val root get() = selected.path

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        recovery = RecoveryRepository(database.agentRecoveryDao())
        grants = SessionPermissionGrantRepository(context)
        every { rootCommands.revokeSessionPermits(any()) } just Runs
        every { shizukuCommands.revokeSessionPermits(any()) } just Runs
        sessions = SessionUseCase(database.chatSessionDao(), database.agentMessageDao(), database.subAgentInteractionDao(),
            recoveryRepository = recovery, managementDatabase = database, sessionGrants = grants,
            rootCommands = rootCommands, shizukuCommands = shizukuCommands)
        val workspaceContext = mockk<Context>(relaxed = true)
        val workspaceFiles = temporary.newFolder("files")
        File(workspaceFiles, "projects/one").mkdirs()
        every { workspaceContext.applicationContext } returns workspaceContext
        every { workspaceContext.filesDir } returns workspaceFiles
        val profile = ContainerProfile.BUILTIN_ALPINE
        val snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 0L, 0L, Any())
        val settings = mockk<ContainerSettingsRepository>(relaxed = true)
        every { settings.activeProfileFlow } returns MutableStateFlow(profile)
        every { settings.activeProfileSelectionRevisions } returns MutableStateFlow(0L)
        every { settings.profileConfigurationRevisions } returns MutableStateFlow(0L)
        coEvery { settings.captureProfileSnapshot() } returns snapshot
        every { settings.checkProfileSnapshot(snapshot) } just Runs
        val connection = mockk<RemoteSshConnection>(relaxed = true)
        every { connection.identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        every { connection.connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
        val general = mockk<GeneralSettingsRepository>(relaxed = true)
        every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
        val backend = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
            WorkspaceRef.nativeLocal(profile.id, "/").backendInstanceId, "Local", BackendCapabilities(), mockk(), files, null)
        publication = backends.publish(backend, Any()) {}
        backends.setActiveBackend(backend.id)
        repository = WorkspaceRepository(workspaceContext, mode, connection, PathHomeResolver(mode, connection), sessions,
            general, mockk(), mockk(), settings, Provider { backends })
        repository.initialize()
        selected = requireNotNull(repository.current.value)
        val pluginDirectory = temporary.newFolder("plugin")
        val pluginRuntime = PluginRuntime(PLUGIN, "python", pluginDirectory, File(pluginDirectory, "unused.py"), emptyList())
        definition = PluginWorkflowDefinition(PLUGIN, "flow", LocalizedText.single("Flow"), LocalizedText.single(""),
            PluginWorkflowCapabilitiesRef(), PluginWorkflowHandlersRef("workflow.start", "workflow.cancel"), pluginRuntime, "1.0.0")
        val manifest = PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest(id = PLUGIN))
        val record = PluginRecord(PLUGIN, "1.0.0", true, 1L, archiveSha256 = "archive", manifestSha256 = "manifest",
            installRevision = "install", contentHash = "hash", fileHashes = emptyMap(), activationEpoch = 1L)
        capture = PluginCapture(record, manifest, PluginContent(workflows = listOf(definition)), pluginDirectory, {}, {})
        every { plugins.workflows() } returns listOf(PluginContribution(capture, definition))
        val adapter = PluginAgentWorkflowAdapter(capture, definition, runtime, PluginWorkflowEventBus(), Provider { gateway }) {
            capture.checkActive()
        }
        workflows.syncPluginWorkflows(PLUGIN, listOf(WorkflowDescriptor(definition.key, "Flow", PLUGIN) to adapter), workflowOwner) {}
        coEvery { gateway.captureContext(any(), any(), any(), any()) } coAnswers {
            val sessionId = secondArg<String>()
            val path = thirdArg<String>()
            val source = repository.selection.value
            val backendPublication = publication
            PluginInvocationContext(firstArg(), execution(RuntimeOwner(RuntimeOwnerKind.PLUGIN, sessionId)), path, sessionId,
                temporary.newFolder(), changes, sourceIdentity = source, runtimeOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, sessionId),
                workspaceRef = source.workspace?.ref) {
                backendPublication.checkCurrent()
                if (repository.selection.value !== source) throw CancellationException("Workspace selection changed")
            }.also { invocations += it }
        }
        every { runtime.invokeStream(any(), any(), "workflow.start", any(), any(), any(), "workflow.invoke", any(), any()) } answers {
            val args = arg<JsonObject>(3)
            flow { peerScript(args) }
        }
        fixture = SubAgentViewModelQueueFixture(context, recovery = recovery, runtimeContext = dispatcher,
            dependencyOverrides = { original ->
                spyk(original).also { injected ->
                    every { injected.sessionUseCase } returns sessions
                    every { injected.chatSessionDao } returns database.chatSessionDao()
                    every { injected.agentMessageDao } returns database.agentMessageDao()
                    every { injected.messagePersistenceUseCase } returns MessagePersistenceUseCase(database.agentMessageDao(), database, recovery)
                    every { injected.workspaceRepository } returns repository
                    every { injected.workflowRegistry } returns workflows
                    every { injected.backendRegistry } returns backends
                    every { injected.pluginManager } returns Provider { plugins }
                    every { injected.pluginGateway } returns Provider { gateway }
                    every { injected.agentWorkflow } returns DelegatingAgentWorkflow(original.agentWorkflow, workflows)
                }
            }, configureBeforeStart = {
                val actual = ProjectMemoryIdentity("local_proot", projectRoot = selected.path, profileId = profile.id)
                coEvery { projectIdentityResolver.capture(any(), any(), any()) } coAnswers {
                    check(firstArg<String>() == actual.projectRoot)
                    check(secondArg<ProjectMemoryIdentity?>()?.let { it == actual } != false)
                    ProjectMemoryCapture(actual) {}
                }
                coEvery { executionFactory.freeze(any(), any(), any()) } coAnswers {
                    firstArg<ProjectMemoryCapture?>()?.assertCurrent()
                    execution(secondArg(), thirdArg())
                }
                every { nativeTool.name } returns "Root"
                every { tools.getAvailableTools() } returns listOf(nativeTool)
            })
        database.chatSessionDao().upsert(bound(ROOT))
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) fixture.close()
        dispatcher.scheduler.runCurrent()
        invocations.forEach { it.close() }
        if (::database.isInitialized) database.close()
        unmockkObject(TaskKeepaliveController)
        Dispatchers.resetMain()
    }

    @Test
    fun localChatContinuesInSelectedProfileWithStoredHistoryAndFreshWorkflowState() = runTest(dispatcher, timeout = 20.seconds) {
        val original = WorkspaceRef.nativeLocal("chroot", root)
        val previous = ProjectMemoryIdentity("local_proot", projectRoot = root, profileId = "chroot")
        val current = previous.copy(profileId = requireNotNull(ref.profileId))
        every { fixture.projectJournal.sessionIdentity(ROOT) } returns previous
        val chat = bound(ROOT).copy(backendInstanceId = original.backendInstanceId)
        database.chatSessionDao().upsert(chat)
        database.agentMessageDao().insert(AgentMessageEntity(
            "old-input", ROOT, "USER", "previous conversation", 1
        ))
        peerScript = { args ->
            assertFalse(args["workflowState"] == JsonPrimitive("old-state"))
            emit(event(args, 0, "assistant.delta") { put("text", "continued") })
            emit(event(args, 1, "completed") { put("workflowState", "new-state") })
        }
        runRequest()
        val request = database.agentRecoveryDao().requestsForSession(ROOT).single()
        assertEquals("COMPLETED", request.status)
        assertEquals(current, Json.decodeFromString<ProjectMemoryIdentity>(request.environment))
        assertEquals(ref, invocations.single().workspaceRef)
        assertEquals(original, database.chatSessionDao().getById(ROOT)?.workspaceRef)
        assertEquals(JsonPrimitive("new-state").toString(), database.chatSessionDao().getById(ROOT)?.workflowState)
        val messages = database.agentMessageDao().getAllOnce()
        assertEquals(setOf(ROOT), messages.map { it.sessionId }.toSet())
        assertEquals(setOf("previous conversation", "request", "continued"), messages.map { it.content }.toSet())
        verify { fixture.projectJournal.rememberSessionIdentity(ROOT, current) }
        assertTrue(manager.setSessionWorkflow(ROOT, null))
        assertNull(database.chatSessionDao().getById(ROOT)?.workflowId)
    }

    @Test
    fun deltaThenCompletedCommitsRealRoomStepMessagesAndExactWorkflowState() = runTest(dispatcher, timeout = 20.seconds) {
        peerScript = { args ->
            emit(event(args, 0, "assistant.delta") { put("text", "Hello ") })
            emit(event(args, 1, "assistant.delta") { put("text", "Room") })
            emit(event(args, 2, "completed") { put("workflowState", "next-state") })
        }
        runRequest()
        val request = database.agentRecoveryDao().requestsForSession(ROOT).single()
        val run = requireNotNull(database.agentRecoveryDao().runRow(requireNotNull(request.activeRunId)))
        assertEquals("COMPLETED", request.status)
        assertEquals("COMPLETED", run.status)
        assertEquals(1, run.step)
        assertEquals(1, run.committedStep)
        assertNull(database.agentRecoveryDao().draftRow(run.id))
        val rows = database.agentMessageDao().getAllOnce().sortedBy { it.timestamp }
        assertEquals(listOf("USER", "ASSISTANT"), rows.map { it.role })
        assertEquals(request.inputMessageId, rows.first().id)
        assertEquals("Hello Room", rows.last().content)
        assertTrue(rows.last().id.startsWith("plugin-final-"))
        val pending = manager.assistantSnapshots.value.getValue(ROOT).single()
        assertTrue(pending.persisted)
        assertFalse(pending.live)
        assertEquals(rows.last().id, pending.messageId)
        assertEquals(rows.last().content, pending.content)
        assertTrue(pending.committedBy >= rows.last().timestamp && pending.committedBy < Long.MAX_VALUE)
        assertNull(manager.streamingTexts.value[ROOT])
        manager.acknowledgeRendered(pending.copy())
        assertSame(pending, manager.assistantSnapshots.value.getValue(ROOT).single())
        manager.acknowledgeRendered(pending)
        assertFalse(ROOT in manager.assistantSnapshots.value)
        assertEquals(0, rows.last().inputTokens)
        assertEquals(0, rows.last().outputTokens)
        val row = requireNotNull(database.chatSessionDao().getById(ROOT))
        assertEquals(ref, row.workspaceRef)
        assertEquals(definition.key, row.workflowId)
        assertEquals(JsonPrimitive("next-state").toString(), row.workflowState)
        val invocation = invocations.single()
        assertEquals(ROOT, invocation.sessionId)
        assertEquals(ref, invocation.workspaceRef)
        assertEquals(root, invocation.workspacePath)
        verify(exactly = 1) { runtime.invokeStream(capture, definition.runtime, "workflow.start", match {
            it["workflowState"].toString() == "\"old-state\"" && it["providerId"].toString() == "\"provider\"" &&
                it["model"].toString() == "\"model\"" && it["sessionId"].toString() == "\"$ROOT\""
        }, any(), any(), "workflow.invoke", any(), any()) }
        assertNoNativeExecution()
        assertFalse(fixture.jobs.containsKey(ROOT))
    }

    @Test
    fun toolReportWithoutAssistantDeclaresCallBeforePlaceholderStartedAndFinishedCommits() = runTest(dispatcher, timeout = 20.seconds) {
        installAudit()
        peerScript = { args ->
            emit(event(args, 0, "tool.started") {
                put("callId", "reported"); put("toolName", "Root")
                put("arguments", buildJsonObject { put("command", "never-executed") })
            })
            emit(event(args, 1, "tool.finished") { put("callId", "reported"); put("result", "peer report") })
            emit(event(args, 2, "completed"))
        }
        runRequest()
        val request = database.agentRecoveryDao().requestsForSession(ROOT).single()
        val run = requireNotNull(database.agentRecoveryDao().runRow(requireNotNull(request.activeRunId)))
        val tool = database.agentRecoveryDao().toolsForRun(run.id).single()
        assertEquals("COMPLETED", run.status)
        assertEquals("FINISHED", tool.status)
        assertEquals("reported", tool.toolCallId)
        assertEquals("tool_reported", tool.resultMessageId)
        val declaration = requireNotNull(database.agentMessageDao().getMessageById(requireNotNull(tool.assistantMessageId)))
        assertEquals("workflow_call_${run.id}_reported", declaration.id)
        assertEquals("ASSISTANT", declaration.role)
        val calls = Json.decodeFromString<List<ToolCall>>(requireNotNull(declaration.toolCallsJson))
        assertEquals(listOf("reported"), calls.map { it.id })
        assertEquals("Root", calls.single().name)
        val result = requireNotNull(database.agentMessageDao().getMessageById("tool_reported"))
        assertEquals("reported", result.toolCallId)
        assertEquals("peer report", result.content)
        assertFalse(result.isError)
        assertNotNull(result.toolStartedAtMs)
        assertTrue(declaration.timestamp < result.timestamp)
        val audit = auditRows()
        val declared = audit.indexOf("tool:DECLARED")
        val assistant = audit.indexOf("message:${declaration.id}")
        val placeholder = audit.indexOf("placeholder:tool_reported")
        val started = audit.indexOf("tool:STARTED")
        val finished = audit.indexOf("tool:FINISHED")
        assertTrue("Real commits must declare before starting: $audit", declared >= 0 && declared < assistant &&
            assistant < placeholder && placeholder < started && started < finished)
        assertTrue(fixture.manager.runningTools.value[ROOT].isNullOrEmpty())
        assertNoNativeExecution()
    }

    @Test
    fun samePathWorkspaceSelectionAbaRevokesCapturedStateSink() = runTest(dispatcher, timeout = 20.seconds) {
        val turn = capturePausedTurn()
        val other = File(root).parentFile.resolve("two").apply { mkdirs() }
        repository.refreshAvailability()
        repository.selectWorkspace(other.name)
        repository.selectWorkspace(selected.name)
        assertEquals(ref, repository.currentWorkspaceRef())
        assertTrue(runCatching { turn.persistence.persistWorkflowState("stale-state") }.exceptionOrNull() is CancellationException)
        assertEquals("old-state", database.chatSessionDao().getById(ROOT)?.workflowState)
        releasePausedTurn()
        assertNoNativeExecution()
    }

    @Test
    fun retirementAlsoJoinsTitleGenerationThatOutlivedTheTurn() = runTest(dispatcher, timeout = 20.seconds) {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val adapter = PluginAgentWorkflowAdapter(capture, definition, runtime, PluginWorkflowEventBus(), Provider { gateway }) {}
        val workflow = object : com.aicode.feature.agent.domain.workflow.AgentWorkflow by adapter {
            override suspend fun generateTitle(context: com.aicode.feature.agent.domain.model.AgentContext, request: String): String? {
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        workflows.syncPluginWorkflows(PLUGIN, listOf(WorkflowDescriptor(definition.key, "Flow", PLUGIN) to workflow), workflowOwner) {}
        assertTrue(manager.awaitReady())
        val turn = manager.executeAgentRequestStream("title request", projectRoot = root, targetSessionId = ROOT)
        withContext(Dispatchers.Default) { withTimeout(10_000) { turn.join(); entered.await() } }
        assertFalse(stopped.isCompleted)
        manager.retireBackend(publication) {
            assertTrue(stopped.isCompleted)
            assertEquals(2, invocations.size)
            assertTrue(runCatching { invocations.last().checkCurrent() }.isFailure)
        }
        assertNoNativeExecution()
    }

    @Test
    fun retirementJoinsTheActualWorkflowAndRefusesNewRunsUntilCleanupReturns() = runTest(dispatcher, timeout = 20.seconds) {
        val turn = capturePausedTurn()
        val running = requireNotNull(pausedJob)
        val accepted = mutableListOf<String?>()
        try {
            manager.retireBackend(publication) {
                assertTrue(running.isCompleted)
                assertTrue(running.isCancelled)
                assertFalse(fixture.jobs.containsKey(ROOT))
                assertTrue(runCatching { turn.requireCurrent() }.isFailure)
                for (sid in listOf(ROOT, null)) {
                    val job = manager.executeAgentRequestStream("blocked", projectRoot = root, targetSessionId = sid,
                        onAcceptance = { accepted += it })
                    assertTrue(job.isCancelled)
                    assertTrue(manager.showUsage(sid, root).isCancelled)
                }
                assertNull(manager.compactSession(ROOT, root))
                assertEquals(listOf<String?>(null, null), accepted)
            }
            assertEquals(1, invocations.size)
            assertEquals("old-state", database.chatSessionDao().getById(ROOT)?.workflowState)
            assertNoNativeExecution()
        } finally { releasePausedTurn() }
    }

    @Test
    fun replacingBackendPublicationRevokesTurnEvenWithSameIdRefAndPath() = runTest(dispatcher, timeout = 20.seconds) {
        val turn = capturePausedTurn()
        val old = publication
        publication = backends.publish(old.backend, Any()) {}
        assertEquals(ref, repository.currentWorkspaceRef())
        assertEquals(old.backend.id, backends.activeBackendId.value)
        assertTrue(runCatching { turn.persistence.persistWorkflowState("stale-publication") }.exceptionOrNull() is CancellationException)
        assertEquals("old-state", database.chatSessionDao().getById(ROOT)?.workflowState)
        releasePausedTurn()
        assertNoNativeExecution()
    }

    @Test
    fun changedGenerationAndWorkflowRejectCasAndMissingWorkflowNeverFallsBack() = runTest(dispatcher, timeout = 20.seconds) {
        val turn = capturePausedTurn()
        val original = requireNotNull(database.chatSessionDao().getById(ROOT))
        database.chatSessionDao().upsert(original.copy(executionGeneration = original.executionGeneration + 1))
        assertTrue(runCatching { turn.persistence.persistWorkflowState("stale-generation") }.exceptionOrNull() is CancellationException)
        database.chatSessionDao().upsert(original.copy(workflowId = "$PLUGIN:replacement"))
        assertTrue(runCatching { turn.persistence.persistWorkflowState("stale-workflow") }.exceptionOrNull() is CancellationException)
        assertEquals("old-state", database.chatSessionDao().getById(ROOT)?.workflowState)
        releasePausedTurn()
        database.chatSessionDao().upsert(bound("missing"))
        workflows.unregisterPlugin(PLUGIN, workflowOwner)
        val count = invocations.size
        runRequest("missing")
        assertEquals(count, invocations.size)
        assertTrue(fixture.manager.agentStates.value["missing"] is AgentUIState.Error)
        assertTrue(database.agentMessageDao().getAllOnce().none { it.sessionId == "missing" && it.role == "ASSISTANT" })
        assertNoNativeExecution()
    }

    @Test
    fun legacyAndHalfIdentityRemainReadableButRejectExecutionWithoutLeavingBusyJobs() = runTest(dispatcher, timeout = 20.seconds) {
        val legacy = bound("legacy").copy(backendInstanceId = null, workspaceId = null)
        val half = bound("half").copy(workspaceId = null)
        database.chatSessionDao().upsertAll(listOf(legacy, half))
        val messages = listOf(AgentMessageEntity("legacy-history", legacy.id, "USER", "readable legacy", 1),
            AgentMessageEntity("half-history", half.id, "USER", "readable half", 1))
        database.agentMessageDao().insertAll(messages)
        for (row in listOf(legacy, half)) {
            runRequest(row.id)
            assertEquals(row, database.chatSessionDao().getById(row.id))
            assertFalse("Rejected identity must release its job", fixture.jobs.containsKey(row.id))
            assertTrue(database.agentRecoveryDao().requestsForSession(row.id).isEmpty())
        }
        assertEquals(messages.toSet(), database.agentMessageDao().getAllOnce().toSet())
        assertTrue(invocations.isEmpty())
        assertNoNativeExecution()
    }

    @Test
    fun explicitAssociationRequiresIdleWholeLegacyTreeAndPersistentRecoveryGate() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val original = legacyTree()
        database.chatSessionDao().upsertAll(original)
        fixture.jobs["grandchild"] = Job()
        expectFailure(SessionManagementFailure.BUSY) { manager.associateLegacySession("legacy") }
        fixture.jobs.remove("grandchild")?.cancel()
        val approval = launch { fixture.plans.awaitApproval(PendingPlanApproval("plan", "grandchild", "Review", "Plan")) }
        runCurrent()
        expectFailure(SessionManagementFailure.BUSY) { manager.associateLegacySession("legacy") }
        approval.cancelAndJoin()
        val pending = RecoveryRequestEntity("pending", "grandchild", 0, "environment", "pending-input", 1, "{}",
            "AWAITING_CONFIRMATION", null, 0, 0, 0, 1, 1)
        database.agentRecoveryDao().insertRequestRow(pending)
        expectFailure(SessionManagementFailure.BUSY) { manager.associateLegacySession("legacy") }
        assertEquals(original.toSet(), database.chatSessionDao().getAllOnce().filter { it.id != ROOT }.toSet())
        verify(exactly = 0) { rootCommands.revokeSessionPermits(any()); shizukuCommands.revokeSessionPermits(any()) }
        database.agentRecoveryDao().deleteSessionRequestRows("grandchild")
        grants.allow("legacy", "host-write")
        assertTrue(manager.associateLegacySession("legacy"))
        original.forEach { row ->
            assertEquals(row.copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId,
                executionGeneration = 1), database.chatSessionDao().getById(row.id))
        }
        assertFalse(grants.isAllowed("legacy", "host-write"))
        assertFalse(manager.associateLegacySession("legacy"))
        original.forEach { row ->
            verify(exactly = 1) { rootCommands.revokeSessionPermits(row.id); shizukuCommands.revokeSessionPermits(row.id) }
        }
        verify(exactly = 0) { rootCommands.revokeSessionPermits(ROOT); shizukuCommands.revokeSessionPermits(ROOT) }
        assertTrue(invocations.isEmpty())
        assertNoNativeExecution()
    }

    @Test
    fun sameLocalDirectoryInAnotherProfileIsNotAMoveTarget() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val original = database.chatSessionDao().getById(ROOT)
        val target = WorkspaceRef.nativeLocal("different-profile", root)
        expectFailure(SessionManagementFailure.INVALID_TARGET) {
            manager.moveSessionsForManagement(setOf(ROOT), root, target) {}
        }
        assertEquals(original, database.chatSessionDao().getById(ROOT))
        verify(exactly = 0) { rootCommands.revokeSessionPermits(any()); shizukuCommands.revokeSessionPermits(any()) }
    }

    @Test
    fun samePathDifferentRefMoveKeepsTreeHeldUntilUnknownRuntimeCleanupIsRetried() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val original = listOf(bound(ROOT), bound("child", ROOT), bound("grandchild", "child"))
        database.chatSessionDao().upsertAll(original)
        val target = WorkspaceRef.nativeSsh("host.invalid", 22, "user", root)
        val terminals = fixture.dependencies.terminalSessionProvider
        val journal = fixture.dependencies.projectMemoryJournal
        val managerTerminals = AgentRunManager::class.java.getDeclaredField("terminalSessionProvider").run {
            isAccessible = true
            get(manager)
        }
        val managerJournal = AgentRunManager::class.java.getDeclaredField("projectMemoryJournal").run {
            isAccessible = true
            get(manager)
        }
        assertSame(terminals, managerTerminals)
        assertSame(journal, managerJournal)
        assertSame(fixture.projectJournal, journal)
        val unknown = AtomicBoolean(false)
        every { journal.clearSession("child") } answers { unknown.set(true) }
        every { terminals.listAllOwnedTabs(any()) } answers {
            val owner = firstArg<RuntimeOwner>()
            if (unknown.get() && owner.scopeId == "child") listOf(TabInfo("unknown", "Old runtime", true, false, "reported",
                runtimeOwner = owner, taskStatus = "UNKNOWN", exitKnown = false)) else emptyList()
        }
        expectFailure(SessionManagementFailure.CLEANUP_PENDING) {
            manager.moveSessionsForManagement(setOf(ROOT), root, target) {}
        }
        assertTrue("Cleanup must reach the journal callback that exposes UNKNOWN", unknown.get())
        original.forEach { row ->
            assertEquals(row.copy(backendInstanceId = target.backendInstanceId, workspaceId = target.workspaceId,
                executionGeneration = 1, autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), database.chatSessionDao().getById(row.id))
        }
        assertFalse(recovery.clearExplicitHold(ROOT))
        expectFailure(SessionManagementFailure.BUSY) { manager.retryPendingWorkspaceMoveForManagement(setOf(ROOT)) }
        original.forEach { row ->
            assertEquals(row.copy(backendInstanceId = target.backendInstanceId, workspaceId = target.workspaceId,
                executionGeneration = 1, autoDispatchBlockedReason = WORKSPACE_MOVE_PENDING), database.chatSessionDao().getById(row.id))
            verify(exactly = 1) { rootCommands.revokeSessionPermits(row.id); shizukuCommands.revokeSessionPermits(row.id) }
        }
        unknown.set(false)
        every { journal.clearSession("child") } just Runs
        assertEquals(setOf(ROOT, "child", "grandchild"), manager.retryPendingWorkspaceMoveForManagement(setOf(ROOT)))
        original.forEach { row ->
            assertEquals(row.copy(backendInstanceId = target.backendInstanceId, workspaceId = target.workspaceId,
                executionGeneration = 1), database.chatSessionDao().getById(row.id))
            verify(exactly = 2) { rootCommands.revokeSessionPermits(row.id); shizukuCommands.revokeSessionPermits(row.id) }
        }
        assertNoNativeExecution()
    }

    @Test
    fun exactRefMoveRejectsApprovalAndRecoveryWhileLegacyThreeArgumentMoveStillWorks() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val target = WorkspaceRef.nativeSsh("host.invalid", 22, "user", root)
        val approval = launch { fixture.plans.awaitApproval(PendingPlanApproval("plan", ROOT, "Review", "Plan")) }
        runCurrent()
        expectFailure(SessionManagementFailure.BUSY) { manager.moveSessionsForManagement(setOf(ROOT), root, target) {} }
        approval.cancelAndJoin()
        database.agentRecoveryDao().insertRequestRow(RecoveryRequestEntity("pending", ROOT, 0, "environment", "input", 1,
            "{}", "INTERRUPTED", null, 0, 0, 0, 1, 1))
        expectFailure(SessionManagementFailure.BUSY) { manager.moveSessionsForManagement(setOf(ROOT), root, target) {} }
        assertEquals(ref, database.chatSessionDao().getById(ROOT)?.workspaceRef)
        verify(exactly = 0) { rootCommands.revokeSessionPermits(any()); shizukuCommands.revokeSessionPermits(any()) }
        database.agentRecoveryDao().deleteSessionRequestRows(ROOT)
        val legacy = bound("legacy").copy(backendInstanceId = null, workspaceId = null)
        database.chatSessionDao().upsert(legacy)
        assertEquals(setOf("legacy"), manager.moveSessionsForManagement(setOf("legacy"), "$root/moved") {})
        assertEquals(legacy.copy(workspacePath = "$root/moved", executionGeneration = 1), database.chatSessionDao().getById("legacy"))
        verify(exactly = 1) { rootCommands.revokeSessionPermits("legacy"); shizukuCommands.revokeSessionPermits("legacy") }
        verify(exactly = 0) { rootCommands.revokeSessionPermits(ROOT); shizukuCommands.revokeSessionPermits(ROOT) }
        assertNoNativeExecution()
    }

    @Test
    fun suspendedSessionLookupCannotCreateOrResolveIntoAReplacementRefAtTheSamePath() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        database.chatSessionDao().delete(ROOT)
        val raceMode = ExecutionModeHolder()
        val raceSettings = mockk<ContainerSettingsRepository>(relaxed = true)
        val profiles = MutableStateFlow(ContainerProfile.BUILTIN_ALPINE)
        val revisions = MutableStateFlow(0L)
        every { raceSettings.activeProfileFlow } returns profiles
        every { raceSettings.activeProfileSelectionRevision } answers { revisions.value }
        every { raceSettings.activeProfileSelectionRevisions } returns revisions
        every { raceSettings.profileConfigurationRevisions } returns MutableStateFlow(0L)
        coEvery { raceSettings.captureProfileSnapshot() } coAnswers {
            val profile = profiles.value
            ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), revisions.value, 0L, Any())
        }
        every { raceSettings.checkProfileSnapshot(any()) } answers {
            val snapshot = firstArg<ContainerProfileSnapshot>()
            if (snapshot.selectionRevision != revisions.value || snapshot.activeProfile != profiles.value) {
                throw CancellationException("Profile changed")
            }
        }
        val connection = mockk<RemoteSshConnection>(relaxed = true)
        every { connection.identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        every { connection.connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
        val general = mockk<GeneralSettingsRepository>(relaxed = true)
        every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
        val raceContext = mockk<Context>(relaxed = true)
        val raceFiles = temporary.newFolder("race-files")
        val raceRoot = File(raceFiles, "projects/one").apply { mkdirs() }.canonicalPath
        every { raceContext.applicationContext } returns raceContext
        every { raceContext.filesDir } returns raceFiles
        val raceRepository = WorkspaceRepository(raceContext, raceMode, connection, PathHomeResolver(raceMode, connection), sessions,
            general, mockk<CredentialInjectSettingsRepository>(), mockk<CredentialRepository>(), raceSettings)
        raceRepository.initialize()
        val originalRef = requireNotNull(raceRepository.currentWorkspaceRef())
        val entered = CompletableDeferred<WorkspaceRef>()
        val release = CompletableDeferred<Unit>()
        val lookup = spyk(sessions)
        coEvery { lookup.getFirstSessionOfWorkspace(any<WorkspaceRef>()) } coAnswers {
            val requested = firstArg<WorkspaceRef>()
            entered.complete(requested)
            release.await()
            sessions.getFirstSessionOfWorkspace(requested)
        }
        val dependencies = spyk(fixture.dependencies)
        every { dependencies.sessionUseCase } returns lookup
        every { dependencies.workspaceRepository } returns raceRepository
        every { dependencies.executionModeHolder } returns raceMode
        every { dependencies.containerSettingsRepository } returns raceSettings
        every { dependencies.backendRegistry } returns null
        val raceManager = AgentRunManager(dependencies, backgroundScope.coroutineContext, dispatcher)
        assertTrue(raceManager.awaitReady())
        val accepted = mutableListOf<String?>()
        val job = raceManager.executeAgentRequestStream("new session", projectRoot = raceRoot, targetSessionId = null,
            onAcceptance = { accepted += it })
        try {
            assertEquals(originalRef, withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } })
            profiles.value = profiles.value.copy(id = "replacement-profile")
            revisions.value++
            raceRepository.initialize()
            val replacementRef = requireNotNull(raceRepository.currentWorkspaceRef())
            assertEquals(raceRoot, raceRepository.current.value?.path)
            assertTrue(originalRef != replacementRef)
            release.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(10_000) { job.join() } }
            assertTrue(job.isCancelled)
            assertEquals(listOf<String?>(null), accepted)
            assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
            assertTrue(database.agentMessageDao().getAllOnce().isEmpty())
            assertTrue(raceManager.resolvedSessions.value.isEmpty())
            coVerify(exactly = 1) { lookup.getFirstSessionOfWorkspace(originalRef) }
            coVerify(exactly = 0) { lookup.getFirstSessionOfWorkspace(replacementRef); lookup.upsertSession(any()) }
            assertNoNativeExecution()
        } finally {
            release.complete(Unit)
            job.cancelAndJoin()
            raceManager.closeForTest()
        }
    }

    @Test
    fun slashAndLocalCommandsRejectLegacyHalfAndForeignRefsBeforeWritingMessagesOrGoals() = runTest(dispatcher, timeout = 20.seconds) {
        assertTrue(manager.awaitReady())
        val foreign = WorkspaceRef.nativeSsh("host", 22, "user", root)
        val other = WorkspaceRef.nativeLocal("foreign-profile", "$root/other")
        val original = listOf(
            bound("legacy").copy(backendInstanceId = null, workspaceId = null),
            bound("half").copy(workspaceId = null),
            bound("other").copy(backendInstanceId = other.backendInstanceId, workspaceId = other.workspaceId),
            bound("foreign").copy(backendInstanceId = foreign.backendInstanceId, workspaceId = foreign.workspaceId)
        ).map { it.copy(goal = "keep goal", goalStatus = "PAUSED") }
        database.chatSessionDao().upsertAll(original)
        val handler = fixture.installCommand("/guarded")
        every { handler.name } returns "guarded"
        val accepted = mutableListOf<String?>()
        for (row in original) {
            val slash = manager.executeAgentRequestStream("/guarded", projectRoot = root, targetSessionId = row.id,
                onAcceptance = { accepted += it })
            withContext(Dispatchers.Default) { withTimeout(10_000) { slash.join() } }
            assertTrue(slash.isCancelled)
            val usage = manager.showUsage(row.id, root)
            withContext(Dispatchers.Default) { withTimeout(10_000) { usage.join() } }
            assertTrue(usage.isCancelled)
            val goal = manager.setSessionGoal(row.id, "must not replace goal")
            withContext(Dispatchers.Default) { withTimeout(10_000) { goal.join() } }
            assertTrue(goal.isCancelled)
            assertEquals(row, database.chatSessionDao().getById(row.id))
            assertTrue(database.agentRecoveryDao().requestsForSession(row.id).isEmpty())
            assertFalse(manager.isSessionRunning(row.id))
            assertFalse(row.id in manager.runningCommandSessions.value)
        }
        assertEquals(List<String?>(original.size) { null }, accepted)
        assertTrue(database.agentMessageDao().getAllOnce().isEmpty())
        verify(exactly = 0) { handler.execute(any(), any()) }
        coVerify(exactly = 0) { gateway.captureContext(any(), any(), any(), any()) }
        assertTrue(invocations.isEmpty())
        assertNoNativeExecution()
    }

    private var pausedJob: Job? = null
    private var continuePeer: CompletableDeferred<Unit>? = null

    private suspend fun capturePausedTurn(): WorkflowTurnContext {
        val entered = CompletableDeferred<WorkflowTurnContext>()
        val release = CompletableDeferred<Unit>()
        continuePeer = release
        workflows.syncPluginWorkflows(PLUGIN, listOf(WorkflowDescriptor(definition.key, "Flow", PLUGIN) to
            object : com.aicode.feature.agent.domain.workflow.AgentWorkflow {
                private val adapter = PluginAgentWorkflowAdapter(capture, definition, runtime, PluginWorkflowEventBus(), Provider { gateway }) {}
                override fun executeEvents(userRequest: String, context: com.aicode.feature.agent.domain.model.AgentContext,
                    tools: List<AgentTool>) = flow {
                    val turn = requireNotNull(context.turn)
                    capturedTurns += turn
                    entered.complete(turn)
                    release.await()
                    turn.requireCurrent()
                    adapter.executeEvents(userRequest, context, tools).collect { emit(it) }
                }
                override suspend fun compactSession(sessionId: String, context: com.aicode.feature.agent.domain.model.AgentContext,
                    tools: List<AgentTool>, onEvent: suspend (com.aicode.feature.agent.domain.workflow.AgentEvent) -> Unit) = false
                override suspend fun generateTitle(sessionId: String, request: String): String? = null
                override suspend fun generateCommitMessage(diff: String): String? = null
            }), workflowOwner) {}
        pausedJob = manager.executeAgentRequestStream("paused", projectRoot = root, targetSessionId = ROOT, skipTitleUpdate = true)
        val turn = withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } }
        assertEquals(SessionRef.Room(ROOT), turn.sessionRef)
        assertEquals(ref, turn.targetBackendCapture?.workspaceRef)
        assertSame(invocations.last(), turn.pluginContext)
        return turn
    }

    private suspend fun releasePausedTurn() {
        continuePeer?.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(10_000) { pausedJob?.join() } }
        assertFalse(fixture.jobs.containsKey(ROOT))
    }

    private suspend fun runRequest(id: String = ROOT) {
        assertTrue(manager.awaitReady())
        val job = manager.executeAgentRequestStream("request", projectRoot = root, targetSessionId = id, skipTitleUpdate = true)
        withContext(Dispatchers.Default) { withTimeout(10_000) { job.join() } }
    }

    private fun execution(owner: RuntimeOwner?, check: (() -> Unit)? = null): WorkspaceExecutionContext {
        val source = repository.selection.value
        val backend = publication
        return WorkspaceExecutionContext(mode.currentMode(), "room-plugin-workflow", files, null, null,
            runtimeOwner = owner, workspaceRef = source.workspace?.ref, workspacePath = source.workspace?.path) {
            check?.invoke()
            backend.checkCurrent()
            if (repository.selection.value !== source) throw CancellationException("Workspace source changed")
        }
    }

    private fun bound(id: String, parent: String? = null) = ChatSessionEntity(id, id, 1, 1, root,
        providerId = "provider", model = "model", parentId = parent, backendInstanceId = ref.backendInstanceId,
        workspaceId = ref.workspaceId, workflowId = definition.key, workflowState = "old-state")

    private fun legacyTree() = listOf(bound("legacy"), bound("child", "legacy"), bound("grandchild", "child")).map {
        it.copy(backendInstanceId = null, workspaceId = null)
    }

    private fun event(args: JsonObject, sequence: Long, type: String, body: JsonObjectBuilder.() -> Unit = {}) = BinaryStreamChunk(
        buildJsonObject {
            put("turnId", requireNotNull(args["turnId"])); put("sessionId", requireNotNull(args["sessionId"]))
            put("sequence", sequence); put("event", buildJsonObject { put("type", type); body() })
        }, ByteArray(0), false)

    private fun assertNoNativeExecution() {
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
        coVerify(exactly = 0) { nativeTool.executeWithContext(any(), any()); gateway.call(any(), any(), any()) }
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            rootCommands.execute(any(), any(), any(), any())
            rootCommands.setEnabled(any())
            shizukuCommands.runCommand(any(), any())
        }
    }

    private suspend fun expectFailure(expected: SessionManagementFailure, action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected $expected, got $failure", failure is SessionManagementException)
        assertEquals(expected, (failure as SessionManagementException).failure)
    }

    private fun installAudit() {
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TABLE workflow_test_audit (seq INTEGER PRIMARY KEY AUTOINCREMENT, event TEXT NOT NULL)")
        sql.execSQL("""CREATE TRIGGER workflow_tool_insert AFTER INSERT ON agent_recovery_tools
            BEGIN INSERT INTO workflow_test_audit(event) VALUES ('tool:' || NEW.status); END""")
        sql.execSQL("""CREATE TRIGGER workflow_tool_update AFTER UPDATE OF status ON agent_recovery_tools
            WHEN OLD.status != NEW.status
            BEGIN INSERT INTO workflow_test_audit(event) VALUES ('tool:' || NEW.status); END""")
        sql.execSQL("""CREATE TRIGGER workflow_message_insert AFTER INSERT ON agent_messages
            BEGIN INSERT INTO workflow_test_audit(event) VALUES (
                CASE WHEN NEW.role = 'TOOL' AND NEW.content LIKE '[running]%' THEN 'placeholder:' ELSE 'message:' END || NEW.id);
            END""")
    }

    private fun auditRows(): List<String> = database.openHelper.readableDatabase
        .query("SELECT event FROM workflow_test_audit ORDER BY seq").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private companion object {
        const val PLUGIN = "workflow.fixture"
        const val ROOT = "room-root"
    }
}
