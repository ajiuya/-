package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginOperationGrantRepository
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.LocalFolderGrantRepository
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginBackendContextTest {
    @get:Rule val temporary = TemporaryFolder()
    private val registry = ExecutionBackendRegistry()
    private val manager = mockk<PluginManager>()
    private val workspace = mockk<WorkspaceRepository>()
    private val executionFactory = mockk<WorkspaceExecutionContextFactory>()
    private val modes = ExecutionModeHolder()
    private val settings = mockk<ContainerSettingsRepository>()
    private val connection = mockk<RemoteSshConnection>()
    private val folders = mockk<LocalFolderGrantRepository>()
    private val launches = mockk<PluginLaunchCaptureFactory>()
    private val commands = mockk<CommandEngine>()
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val tools = ToolRegistry()
    private val workflow = mockk<PluginWorkflowEventBus>()
    private val sessions = mockk<PluginSessionHostService>()
    private val workspaces = mockk<PluginWorkspaceHostService>()
    private lateinit var capture: PluginCapture
    private lateinit var gateway: PluginHostGateway
    private var sourceCurrent = true
    private val ref = WorkspaceRef.plugin("backend.beta", "cloud", "work")

    @Before fun setup() {
        val manifest = PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest(id = "backend.beta"))
        val record = PluginRecord("backend.beta", "1.0.0", true, 1L, archiveSha256 = "archive", manifestSha256 = "manifest",
            installRevision = "install", contentHash = "hash", fileHashes = emptyMap(), activationEpoch = 7L)
        capture = PluginCapture(record, manifest, PluginContent(), temporary.newFolder(), {}, {})
        val backend = NativeExecutionBackend("backend.beta:cloud", ref.backendInstanceId, "Cloud", BackendCapabilities(), mockk(), mockk(), null)
        registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        every { manager.snapshot } returns MutableStateFlow(PluginSnapshot())
        val data = temporary.newFolder()
        every { manager.dataDirectory(capture.id) } returns data
        every { workspace.selection } returns MutableStateFlow(WorkspaceRepository.Selection(null))
        every { settings.activeProfileSelectionRevisions } returns MutableStateFlow(0L)
        every { settings.profileConfigurationRevisions } returns MutableStateFlow(0L)
        every { connection.identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        every { folders.snapshots } returns MutableStateFlow(LocalFolderSnapshot.EMPTY)
        coEvery { launches.capture(any(), any(), any()) } answers {
            val check = arg<() -> Unit>(2)
            check()
            PluginLaunchCapture(ContainerProfile.BUILTIN_ALPINE, "/app/projects",
                RuntimeOwner(RuntimeOwnerKind.PLUGIN, "backend-launch"), null, "native-source", check)
        }
        val capabilities = mockk<PluginCapabilityRepository>()
        every { capabilities.grants } returns MutableStateFlow(emptyMap())
        gateway = PluginHostGateway(mockk(), manager, workspace, executionFactory, modes, settings, connection,
            folders, mockk(), commands, policy, tools, mockk(), capabilities, mockk<PluginOperationGrantRepository>(), emptySet(),
            launches, registry, workflow, sessions, workspaces)
    }

    private suspend fun context(): PluginInvocationContext = gateway.captureBackendContext(capture, ref, "/virtual/work", "chat") {
        if (!sourceCurrent) throw CancellationException("Target changed")
    }

    @Test fun backendOwnerHasTargetMetadataAndIndependentLaunchButNoHostExecutionAuthority() = runBlocking {
        val context = context()
        assertSame(capture, context.capture)
        assertNull(context.execution)
        assertEquals(ref, context.workspaceRef)
        assertEquals("chat", context.sessionId)
        assertFalse(context.hostExecutionAllowed)
        val runtime = context.runtimeContext()
        assertEquals("/virtual/work", runtime.workspacePath)
        assertEquals("/app/projects", runtime.nativeLaunchRoot)
        val args = buildJsonObject { put("command", "pwd") }
        val failure = runCatching { gateway.call(context, "host.bash", args) }.exceptionOrNull() as PluginHostException
        assertEquals("TOOL_NOT_ALLOWED", failure.code)
        val execute = buildJsonObject { put("name", "readFile"); put("arguments", JsonObject(emptyMap())) }
        assertEquals("TOOL_NOT_ALLOWED", (runCatching { gateway.call(context, "host.tools.execute", execute) }.exceptionOrNull() as PluginHostException).code)
        assertEquals(JsonObject(mapOf("tools" to JsonArray(emptyList()))), gateway.call(context, "host.tools.list", JsonObject(emptyMap())))
        coVerify(exactly = 0) { executionFactory.freeze(any(), any(), any()); commands.runCommandSyncWithExit(any(), any(), any()) }
        context.close()
    }

    @Test fun discoveryHasNoInventedWorkspaceAndSourceOrSelectionChangesRevokeIt() = runBlocking {
        val context = gateway.captureBackendDiscoveryContext(capture) { if (!sourceCurrent) throw CancellationException("Discovery changed") }
        assertNull(context.workspaceRef)
        assertNull(context.execution)
        assertEquals("", context.workspacePath)
        assertFalse(context.hostExecutionAllowed)
        val retained = context.retainSource()
        sourceCurrent = false
        assertThrows(CancellationException::class.java) { retained.checkCurrent() }
        sourceCurrent = true
        registry.setActiveBackend("backend.beta:cloud")
        context.checkCurrent()
        registry.revokeOwner(registry.publication("backend.beta:cloud")!!.owner)
        assertThrows(CancellationException::class.java) { context.checkCurrent() }
        context.close(); retained.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun republishingAnUnselectedBackendCancelsItsSuspendedInvocationWithoutASelectionChange() = runTest {
        val backend = registry.findInstance(ref.backendInstanceId)!!
        val oldPublication = registry.publication(backend.id)!!
        val nativeRef = WorkspaceRef.nativeLocal(ContainerProfile.BUILTIN_ID, "/native")
        val active = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, nativeRef.backendInstanceId,
            "Local", BackendCapabilities(), mockk(), mockk(), null)
        registry.publish(active, Any()) {}
        registry.setActiveBackend(active.id)
        val context = context()
        val selectionRevision = registry.selectionRevision
        val entered = CompletableDeferred<Unit>()
        val operation = async {
            runCatching {
                context.whileCurrent {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }.exceptionOrNull()
        }
        try {
            runCurrent()
            assertTrue(entered.isCompleted)
            assertTrue(operation.isActive)
            registry.publish(backend, Any()) {}
            assertSame(active, registry.activeBackend.value)
            assertEquals(selectionRevision, registry.selectionRevision)
            assertThrows(CancellationException::class.java) { oldPublication.checkCurrent() }
            runCurrent()
            assertTrue(operation.isCompleted)
            assertTrue(operation.await() is CancellationException)
        } finally {
            operation.cancel()
            context.close()
        }
    }

    @Test fun policyUsesTheCapturedPluginReferenceAndGlobalDiscoveryDoesNotReadNativePolicy() = runBlocking {
        val context = context()
        val discovery = gateway.captureBackendDiscoveryContext(capture) {}
        val args = JsonObject(emptyMap())
        val evaluated = ArrayList<Pair<WorkspaceRef?, Boolean>>()
        coEvery { policy.evaluatePlugin(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            arg<() -> Unit>(5).invoke()
            evaluated += arg<WorkspaceRef?>(3) to arg<Boolean>(6)
            val expected = if (arg<Boolean>(6)) discovery else context
            assertSame(expected.sourceIdentity, arg<Any>(4))
            assertEquals(expected.workspacePath, arg<String?>(7))
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW)
        }
        gateway.checkPolicy(context, "Bash", args)
        gateway.checkPolicy(discovery, "workspaces.upsert", args)
        assertEquals(listOf(ref to false, null to true), evaluated)
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        context.close(); discovery.close()
    }

    @Test fun workflowSessionsAndWorkspacePushUseTheSingleGatewayRoutes() = runBlocking {
        val context = context()
        val params = JsonObject(emptyMap())
        val result = JsonPrimitive("handled")
        coEvery { workflow.emit(context, params) } returns result
        every { sessions.upsert(context, params) } returns result
        every { sessions.replaceAll(context, params) } returns result
        every { sessions.remove(context, params) } returns result
        every { sessions.setExternalLoading(context, params) } returns result
        every { sessions.setExternalError(context, params) } returns result
        every { sessions.setExternalThinking(context, params) } returns result
        coEvery { workspaces.call(context, any(), params) } returns result
        listOf("workflow.emit", "sessions.upsert", "sessions.replaceAll", "sessions.remove", "sessions.setLoading", "sessions.setError",
            "sessions.setThinking", "workspaces.upsert", "workspaces.remove", "workspaces.set").forEach { method ->
            assertEquals(result, gateway.call(context, "host.$method", params))
        }
        coVerify(exactly = 1) { workflow.emit(context, params) }
        verify(exactly = 1) { sessions.setExternalThinking(context, params) }
        coVerify(exactly = 3) { workspaces.call(context, any(), params) }
        context.close()
    }
}
