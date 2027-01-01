package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceState
import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceToken
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.PermissionDecision
import com.aicode.feature.agent.domain.permission.PermissionRule
import com.aicode.feature.agent.domain.permission.PermissionRulesRepository
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionNamespace
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionSource
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.shizuku.ShizukuCommandResult
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.forInvocation
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginOperationGrantRepository
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileBackendRouting
import com.aicode.feature.workspace.domain.LocalFileAccess
import com.aicode.feature.workspace.domain.LocalFolderGrantRepository
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PluginHostIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val modes = ExecutionModeHolder()
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL)))
    private var execution = WorkspaceExecutionContext(modes.currentMode(), "work", mockk(),
        WorkspacePathMapper.ExecutionMapping(ContainerProfile.BUILTIN_ALPINE, File("/work"), File("/fixture/rootfs"), File("/fixture/global"), "/root"), null) {}
    private val commands = mockk<CommandEngine>()
    private val shizuku = mockk<ShizukuManager>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val registry = ToolRegistry()
    private val approvals = PluginApprovalCoordinator()
    private val rules = AtomicReference(emptyList<PermissionRule>())
    private val grants = spyk(SessionPermissionGrantRepository(app))
    private val chatApprovals = ToolPermissionManager(grants)
    private val factory = PluginFakeProcessFactory()
    private val extensions = linkedSetOf<PluginHostApi>()
    private val empty = JsonObject(emptyMap())
    private val payload = buildJsonObject { put("value", "sample") }
    private val name = PluginAgentTool.toolName("sample.plugin", "report")
    private val session = AgentContext(null, null, "/work", null, sessionId = "chat-A")
    private lateinit var manager: PluginManager
    private lateinit var capture: PluginCapture
    private lateinit var gateway: PluginHostGateway
    private lateinit var capabilities: PluginCapabilityRepository
    private lateinit var operationGrants: PluginOperationGrantRepository
    private lateinit var policy: ToolPermissionPolicyEngine
    private lateinit var runtime: PluginRuntimeManager
    private lateinit var publication: PluginToolPublication

    @Before fun setup() = runBlocking<Unit> {
        manager = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "state/registry.json"))
        val manifest = PluginCoreFixtures.manifest(contributions = """"tools":[{"id":"report","title":"Report","inputSchema":"tool.json","handler":"report"}],"uiEntries":[{"id":"action","slot":"drawer.footer","title":"Action","handler":"action"}]""",
            runtime = """{"type":"python","entry":"module.py"}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("module.py" to byteArrayOf(), "tool.json" to
            """{"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false}""".toByteArray())))
        capture = PluginCoreFixtures.activate(manager)
        every { workspaces.selection } returns selection
        val contexts = mockk<WorkspaceExecutionContextFactory>()
        coEvery { contexts.freeze(any(), any(), any()) } answers {
            val owner = secondArg<com.aicode.feature.agent.domain.container.runtime.RuntimeOwner?>()
            val check = thirdArg<(() -> Unit)?>() ?: {}
            check()
            WorkspaceExecutionContext(modes.currentMode(), "work", execution.fileAccess, execution.localMapping, null,
                runtimeOwner = owner, checkSource = check).also { execution = it }
        }
        val settings = mockk<ContainerSettingsRepository>()
        every { settings.activeProfileSelectionRevisions } returns MutableStateFlow(0L)
        every { settings.activeProfileSelectionRevision } returns 0L
        every { settings.profileConfigurationRevision } returns 0L
        every { settings.profileConfigurationRevisions } returns MutableStateFlow(0L)
        val ssh = mockk<RemoteSshConnection>()
        every { ssh.identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        val folders = mockk<LocalFolderGrantRepository>()
        every { folders.snapshots } returns MutableStateFlow(LocalFolderSnapshot.EMPTY)
        every { folders.snapshot() } returns LocalFolderSnapshot.EMPTY
        coEvery { folders.awaitReady() } returns Unit
        val repo = mockk<PermissionRulesRepository>()
        coEvery { repo.loadEffectiveForCurrentProject() } answers { rules.get() }
        policy = spyk(ToolPermissionPolicyEngine(repo, grants, app, mockk(), shizuku))
        capabilities = PluginCapabilityRepository(File(temporary.root, "capabilities.enc"), manager, { it }, { it })
        operationGrants = spyk(PluginOperationGrantRepository(File(temporary.root, "operations.enc"),
            { "AICODEENC1:$it" }, { it.removePrefix("AICODEENC1:") }))
        gateway = PluginHostGateway(app, manager, workspaces, contexts, modes, settings, ssh, folders,
            PluginFileBridge(FileBackendRouting()), commands, policy, registry, approvals,
            capabilities, operationGrants, extensions)
        runtime = PluginRuntimeManager(manager, factory)
        publication = PluginToolPublication(app, manager, registry, gateway, runtime)
        every { commands.notReadyHint() } returns null
        coEvery { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) } coAnswers {
            assertSame(execution, WorkspaceExecutionContext.current())
            CommandResult("/work", 0)
        }
    }

    @After fun close() = runBlocking<Unit> {
        if (::runtime.isInitialized) { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    private fun tool() = PluginAgentTool(app, manager.tools().single(), gateway, runtime)
    private suspend fun error(block: suspend () -> Any?): String = try { block(); throw AssertionError("Expected denial") }
        catch (failure: PluginHostException) { failure.code }
    private suspend fun visibleApproval() = withTimeout(5000) { approvals.pending.filterNotNull().first() }
    private val shellArgs = buildJsonObject { put("command", "pwd"); put("timeout", 3) }

    private suspend fun chatContext(chat: AgentContext = session) =
        gateway.captureContext(capture, chat.sessionId, chat.projectRoot, chat)

    private fun assertExactSessionChoice(request: PluginHostApproval, run: Boolean) {
        assertTrue(request.canAllowSession)
        assertEquals(run, request.pluginRunSession)
        assertFalse(request.canAlwaysAllow)
    }

    private fun assertNoPrivateDetails(request: PluginHostApproval, vararg privateValues: String) {
        for (value in privateValues) {
            assertFalse(request.details.contains(value))
            assertFalse(request.scopeSummary.contains(value))
        }
    }

    private fun nativeAsk(source: PluginInvocationContext, toolName: String = "Bash"): EvalResult {
        val reviewed = EvalResult(Verdict.ASK,
            askTitle = "Review host-linked operation",
            approvalNote = "Native host-wide grant fixture, not plugin scope",
            permissionSource = PermissionSource(PermissionNamespace.CHROOT_GUEST,
                mode = ExecutionMode.LOCAL_PROOT, modeSelectionRevision = modes.modeSelectionRevision,
                selectedProfileId = ContainerProfile.BUILTIN_ID, profileSelectionRevision = 0L,
                profileConfigurationRevision = 0L, activeProfileId = ContainerProfile.BUILTIN_ID,
                localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = ChrootInstance("0123456789abcdef01234567", 10, 20, 30),
                workspaceSelectionId = selection.value.id,
                workspacePath = source.workspacePath, pluginSourceIdentity = source.sourceIdentity,
                workspaceIdentity = ChrootFileIdentity(101, 202)),
            hostSystemTargets = setOf("WRITE:/fixture-host/settings"),
            hostWriteRootGeneration = 1L, hostWriteRootAuthorityId = "fixture-host-authority")
        coEvery { policy.evaluate(toolName, any(), any(), any()) } coAnswers {
            val current = callOriginal() as EvalResult
            if (current.verdict == Verdict.DENY) current else reviewed
        }
        return reviewed
    }

    private fun extension(supported: Set<String>, respond: suspend (PluginInvocationContext, String, JsonObject) -> JsonElement) =
        object : PluginHostApi {
            override val methods = supported
            override suspend fun call(context: PluginInvocationContext, method: String, params: JsonObject): JsonElement = respond(context, method, params)
        }

    @Test fun canonicalMethodRemovesOnlyOnePrefixAndOnlyAliasesBareLogWrite() = runBlocking<Unit> {
        for ((method, expected) in listOf(
            "fs.read" to "fs.read", "host.fs.read" to "fs.read", "host.host.fs.read" to "host.fs.read",
            "log.write" to "log", "log" to "log", "host.log" to "log", "host.log.write" to "log.write",
            "plugin.invoke" to "plugin.invoke", "host.plugin.invoke" to "plugin.invoke",
            "overlay.close" to "overlay.close", "host.overlay.close" to "overlay.close",
            "Host.context" to "Host.context", " host.context" to " host.context"
        )) assertEquals(method, expected, PluginHostGateway.canonicalMethod(method))
        val received = mutableListOf<Pair<String, JsonObject>>()
        extensions += extension(setOf("log")) { _, method, params -> received += method to params; payload }
        val source = gateway.captureContext(capture)
        try {
            for (method in listOf("log.write", "log", "host.log")) assertEquals(payload, gateway.call(source, method, payload))
            assertEquals(List(3) { "log" to payload }, received)
            assertEquals(gateway.call(source, "context", empty), gateway.call(source, "host.context", empty))
            assertEquals(gateway.call(source, "tools.list", empty), gateway.call(source, "host.tools.list", empty))
            for (method in listOf("host.log.write", "host.host.log", "host.host.context", "host.host.tools.list")) {
                assertEquals(method, "METHOD_NOT_SUPPORTED", error { gateway.call(source, method, empty) })
            }
            assertEquals(3, received.size)
        } finally { source.close() }
    }

    @Test fun contextUsesFrozenExecutionPathsAndFileKeysRejectStaleOrUnknownRequests() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val other = gateway.captureContext(capture)
        try {
            val first = gateway.call(source, "context", empty).jsonObject
            val again = gateway.call(source, "host.context", empty).jsonObject
            assertEquals(source.contextKey, first["contextKey"]?.jsonPrimitive?.content)
            assertEquals(first, again)
            assertEquals("/root", first["home"]?.jsonPrimitive?.content)
            assertEquals("/root/workspace", first["workspace"]?.jsonPrimitive?.content)
            assertNotEquals(source.contextKey, other.contextKey)
            assertFalse(first.toString().contains("\"/work\""))
            assertFalse(first.toString().contains("/fixture"))

            val file = File(manager.dataDirectory(capture.id), "context-key.txt").apply { writeText("frozen") }
            val keyed = buildJsonObject {
                put("path", "data://context-key.txt")
                put("contextKey", source.contextKey)
            }
            assertEquals(JsonPrimitive("frozen"), gateway.call(source, "fs.read", keyed).jsonObject["content"])
            assertEquals("STALE_CONTEXT", error {
                gateway.call(source, "fs.read", buildJsonObject {
                    put("path", "data://context-key.txt")
                    put("contextKey", other.contextKey)
                })
            })
            assertEquals("PARAM_INVALID", error {
                gateway.call(source, "fs.read", buildJsonObject {
                    put("path", "data://context-key.txt")
                    put("unknown", true)
                })
            })
            assertEquals("frozen", file.readText())
        } finally {
            source.close()
            other.close()
        }
    }

    @Test fun chrootContextUsesGuestPathsAndNeverExposesCapturedHostPaths() = runBlocking<Unit> {
        val hostWorkspace = temporary.newFolder("chroot-host-workspace")
        val fixture = PluginChrootFileFixture(temporary.newFolder("chroot-guest"), hostWorkspace, LocalFolderSnapshot.EMPTY)
        val source = PluginInvocationContext(capture, fixture.execution, hostWorkspace.path, null,
            manager.dataDirectory(capture.id), kotlinx.coroutines.flow.emptyFlow(),
            sourceIdentity = "chroot-context-test", runtimeOwner = fixture.execution.runtimeOwner) {}
        try {
            val response = gateway.call(source, "context", empty).jsonObject
            assertEquals("/root", response["home"]?.jsonPrimitive?.content)
            assertEquals("/root/workspace", response["workspace"]?.jsonPrimitive?.content)
            assertFalse(response.toString().contains(hostWorkspace.path))
            assertFalse(response.toString().contains(fixture.hostHome))
        } finally {
            source.close()
        }
    }

    @Test fun sshContextUsesOnlyFrozenServerRootsAndNeverFallsBackForUntrustedMetadata() = runBlocking<Unit> {
        suspend fun response(execution: WorkspaceExecutionContext?): JsonObject {
            val source = PluginInvocationContext(capture, execution, "/private/sentinel", null,
                manager.dataDirectory(capture.id), kotlinx.coroutines.flow.emptyFlow()) {}
            return try { gateway.call(source, "context", empty).jsonObject } finally { source.close() }
        }
        val remote = RemoteSftpFileAccess.ExecutionSource(RemoteConnectionIdentity(mockk(), "/home/member"),
            "/srv/selected project", RemoteAgentConfigProfile("ssh", 1))
        val ssh = response(WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "frozen", mockk(), null, remote) {})
        assertEquals(JsonPrimitive("/home/member"), ssh["home"])
        assertEquals(JsonPrimitive("/srv/selected project"), ssh["workspace"])
        val ref = WorkspaceRef.plugin("sample.plugin", "remote", "project")
        val adapter = mockk<com.aicode.feature.agent.domain.container.ExecutionBackend>()
        every { adapter.instanceId } returns ref.backendInstanceId
        val untrusted = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "plugin", mockk(), null, null,
            workspaceRef = ref, executionBackend = adapter, workspacePath = "/private/sentinel") {}
        for (payload in listOf(response(null), response(untrusted))) {
            assertNotNull(payload["contextKey"])
            assertFalse("home" in payload || "workspace" in payload)
            assertFalse(payload.toString().contains("sentinel"))
        }
    }

    @Test fun contextKeyedWorkspaceFilesUseFrozenRootAndHonorAllowOrDeny() = runBlocking<Unit> {
        val selected = temporary.newFolder("selected-workspace")
        val rootfs = temporary.newFolder("selected-rootfs")
        val aicode = temporary.newFolder("selected-aicode")
        val mapper = mockk<WorkspacePathMapper>()
        every { mapper.resolveFile(any(), any()) } answers {
            val path = firstArg<String>()
            val follow = secondArg<Boolean>()
            val file = when {
                path == "~/workspace" || path == "/root/workspace" -> selected
                path.startsWith("~/workspace/") -> File(selected, path.removePrefix("~/workspace/"))
                path.startsWith("/root/workspace/") -> File(selected, path.removePrefix("/root/workspace/"))
                path.startsWith("/root/.aicode") -> File(aicode, path.removePrefix("/root/.aicode").removePrefix("/"))
                path.startsWith('/') -> File(rootfs, path.removePrefix("/"))
                else -> File(selected, path)
            }
            if (follow) file.canonicalFile else file
        }
        every { mapper.resolveHostFile(any()) } answers { firstArg() }
        execution = WorkspaceExecutionContext(
            modes.currentMode(), "workspace-fixture", LocalFileAccess(mapper),
            WorkspacePathMapper.ExecutionMapping(ContainerProfile.BUILTIN_ALPINE, selected, rootfs, aicode, "/root"), null
        ) {}
        selection.value = WorkspaceRepository.Selection(Workspace("work", selected.path, WorkspaceType.INTERNAL))
        val source = gateway.captureContext(capture)
        try {
            val context = gateway.call(source, "context", empty).jsonObject
            val key = requireNotNull(context["contextKey"]?.jsonPrimitive?.content)
            assertEquals("/root/workspace", context["workspace"]?.jsonPrimitive?.content)
            assertFalse(context.toString().contains(selected.path))
            val args = buildJsonObject {
                put("path", "${context.getValue("workspace").jsonPrimitive.content}/private.txt")
                put("content", "frozen workspace")
                put("contextKey", key)
            }
            rules.set(listOf(PermissionRule.fromCompact("writeFile", PermissionDecision.DENY)))
            assertEquals("SYSTEM_DENIED", error { gateway.call(source, "fs.write", args) })
            assertFalse(selected.resolve("private.txt").exists())
            rules.set(emptyList())
            assertEquals(JsonPrimitive(true), gateway.call(source, "fs.write", args).jsonObject["ok"])
            assertEquals("frozen workspace", selected.resolve("private.txt").readText())
        } finally {
            source.close()
        }
    }

    @Test fun extensionDispatchSharesProtectedAmbiguityAndMessageLimits() = runBlocking<Unit> {
        var calls = 0
        extensions += extension(setOf("app.info", "tools.resolve")) { _, method, _ -> calls++; JsonPrimitive(method) }
        val source = gateway.captureContext(capture)
        try {
            assertEquals(JsonPrimitive("app.info"), gateway.call(source, "host.app.info", empty))
            assertEquals("SYSTEM_PROTECTED", error { gateway.call(source, "host.tools.resolve", empty) })
            extensions += extension(setOf("app.info")) { _, _, _ -> fail("Ambiguous API must not execute"); empty }
            assertEquals("METHOD_NOT_SUPPORTED", error { gateway.call(source, "app.info", empty) })
            assertEquals("PARAM_INVALID", error { gateway.call(source, "", empty) })
            assertEquals("PARAM_INVALID", error { gateway.call(source, "x".repeat(129), empty) })
            assertEquals("PARAM_INVALID", error { gateway.call(source, "context", buildJsonObject { put("value", "x".repeat(2 * 1024 * 1024)) }) })
            extensions += extension(setOf("large.response")) { _, _, _ -> calls++; JsonPrimitive("x".repeat(2 * 1024 * 1024)) }
            assertEquals("OUTPUT_TOO_LARGE", error { gateway.call(source, "host.large.response", empty) })
            assertEquals(2, calls)
            assertNull(approvals.pending.value)
        } finally { source.close() }
    }

    @Test fun extensionCallIsCancelledWhenItsFrozenSourceChangesAndLateCompletionCannotReviveIt() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<JsonElement>()
        val cancelled = CompletableDeferred<Unit>()
        extensions += extension(setOf("app.info")) { _, _, _ ->
            entered.complete(Unit)
            try { response.await() } finally { cancelled.complete(Unit) }
        }
        val source = gateway.captureContext(capture)
        val call = async { runCatching { gateway.call(source, "host.app.info", empty) } }
        withTimeout(5000) { entered.await() }
        selection.value = WorkspaceRepository.Selection(null)
        assertTrue(withTimeout(5000) { call.await() }.exceptionOrNull() is CancellationException)
        withTimeout(5000) { cancelled.await() }
        response.complete(JsonPrimitive("late"))
        assertTrue(runCatching { source.checkCurrent() }.exceptionOrNull() is CancellationException)
        source.close()
    }

    @Test fun cleanupGatewayAllowsOnlyItsDataFilesThroughBareAndPrefixedNames() = runBlocking<Unit> {
        var checked = false
        manager.registerLifecycleSink { event ->
            val cleanup = event.capture
            assertTrue(cleanup.cleanup)
            val source = gateway.captureBackgroundContext(cleanup)
            try {
                val path = buildJsonObject { put("path", "data://cleanup.txt"); put("content", "saved") }
                assertEquals(JsonPrimitive(true), gateway.call(source, "host.fs.write", path).jsonObject["ok"])
                assertEquals(JsonPrimitive("saved"), gateway.call(source, "fs.read", buildJsonObject { put("path", "data://cleanup.txt") }).jsonObject["content"])
                for (method in listOf("context", "host.context", "tools.list", "host.tools.execute", "host.bash", "plugin.invoke", "host.overlay.close", "log.write")) {
                    assertEquals(method, "SYSTEM_PROTECTED", error { gateway.call(source, method, empty) })
                }
                for (method in listOf("fs.read", "host.fs.write")) {
                    assertEquals("SYSTEM_PROTECTED", error { gateway.call(source, method, buildJsonObject { put("path", "workspace://cleanup.txt") }) })
                }
                assertEquals("SYSTEM_PROTECTED", error { gateway.call(source, "host.fs.copy", buildJsonObject {
                    put("from", "data://cleanup.txt"); put("to", "workspace://cleanup.txt")
                }) })
                assertNull(approvals.pending.value)
                checked = true
            } finally { source.close() }
        }
        manager.disable(capture.id)
        assertTrue(checked)
        assertEquals("saved", File(manager.dataDirectory(capture.id), "cleanup.txt").readText())
        assertTrue(factory.launches.isEmpty())
    }

    @Test fun unknownAndApprovalMethodsAreNeverRoutable() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        for (method in listOf("host.tools.resolve", "chat.resolvePlanApproval", "host.shizuku.exec", "root", "anything")) {
            val expected = if (method in setOf("host.tools.resolve", "chat.resolvePlanApproval")) "SYSTEM_PROTECTED" else "METHOD_NOT_SUPPORTED"
            assertEquals(expected, error { gateway.call(source, method, empty) })
        }
        assertNull(approvals.pending.value)
    }

    @Test fun callerCannotSelectAnotherSessionOrNestedPrivilegedTool() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        for (tool in listOf("Root", "Shizuku", "submitPlan", "task", "terminal", "chatHistory", name) + DeviceToolsCatalog.names) {
            assertEquals("TOOL_NOT_ALLOWED", error { gateway.call(source, "tools.execute", buildJsonObject { put("name", tool) }) })
        }
        assertEquals("PARAM_INVALID", error { gateway.call(source, "host.tools.execute", buildJsonObject { put("sessionId", "other"); put("name", "Bash") }) })
        assertNull(approvals.pending.value)
    }

    @Test fun bothAgentRestrictionsAndProjectDenyAreEvaluatedBeforeApproval() = runBlocking<Unit> {
        val limited = session.copy(agentDefinition = AgentDefinition("reader", "Reader", allowedTools = listOf(name), prompt = "Read"))
        val source = gateway.captureContext(capture, session.sessionId, session.projectRoot, limited)
        assertEquals("TOOL_NOT_ALLOWED", error { gateway.call(source, "bash", shellArgs) })
        rules.set(listOf(PermissionRule.fromCompact("Bash(pwd)", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", error { gateway.call(gateway.captureContext(capture), "host.bash", shellArgs) })
        rules.set(emptyList())
        val protectedArgs = buildJsonObject { put("command", "rm -rf /tmp"); put("timeout", 3) }
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(chatContext(), "host.bash", protectedArgs) } })
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun standardStreamRedirectsStayConservativeForPluginsBoundToNativeWorkspaces() = runBlocking<Unit> {
        val source = chatContext()
        try {
            assertEquals(RuntimeOwnerKind.PLUGIN, source.execution?.runtimeOwner?.kind)
            val command = "printf ready >/dev/stdout"
            val bash = buildJsonObject { put("command", command) }
            assertEquals(Verdict.ALLOW, policy.evaluate("Bash", bash, session.sessionId, null).verdict)
            for ((tool, args) in listOf(
                "Bash" to bash,
                "terminal" to buildJsonObject { put("action", "start"); put("command", command) },
                "terminal" to buildJsonObject { put("action", "send"); put("input", "id 2>/dev/stderr") }
            )) {
                assertEquals("SYSTEM_DENIED", error { gateway.checkPolicy(source, tool, args) })
            }
            assertEquals("SYSTEM_DENIED", error { gateway.call(source, "host.bash", bash) })
            assertNull(approvals.pending.value)
            coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        } finally { source.close() }
    }

    @Test fun policyAllowedCommandsUseFrozenBackendWithoutApprovalEvenWhenArgumentsChange() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        coEvery { commands.runCommandSyncUnbounded("printf second", "/work", 4_000) } coAnswers {
            assertSame(source.execution, WorkspaceExecutionContext.current())
            CommandResult("second", 0)
        }
        val value = withTimeout(5000) { gateway.call(source, "host.bash", shellArgs) }.jsonObject
        assertEquals(JsonPrimitive(0), value["exitCode"])
        assertEquals(JsonPrimitive("/work"), value["output"])
        assertNull(approvals.pending.value)
        val changed = withTimeout(5000) { gateway.call(source, "bash", buildJsonObject {
            put("command", "printf second"); put("timeout", 4)
        }) }.jsonObject
        assertEquals(JsonPrimitive(0), changed["exitCode"])
        assertEquals(JsonPrimitive("second"), changed["output"])
        assertNull(approvals.pending.value)
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("printf second", "/work", 4000) }
    }

    @Test fun policyAllowedCommandReturnsCompleteLongUtf8TextAndItsNonzeroExitWithoutApproval() = runBlocking<Unit> {
        val output = "前".repeat(70_000) + "middle-marker\r\n" + "尾".repeat(30_000) + "without-final-newline"
        coEvery { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) } returns CommandResult(output, 7)
        val source = gateway.captureContext(capture)
        val value = withTimeout(5000) { gateway.call(source, "host.bash", shellArgs) }.jsonObject

        assertEquals(JsonPrimitive(output), value["output"])
        assertEquals(JsonPrimitive(7), value["exitCode"])
        assertEquals(JsonPrimitive(false), value["truncated"])
        assertNull(approvals.pending.value)
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) }
        coVerify(exactly = 0) { commands.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun commandHardLimitRejectsPartialOutputWithoutRetryingAnotherEnginePath() = runBlocking<Unit> {
        coEvery { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) } returns CommandResult("partial", 0, outputTruncated = true)
        val failure = withTimeout(5000) { error { gateway.call(gateway.captureContext(capture), "host.bash", shellArgs) } }

        assertEquals("OUTPUT_TOO_LARGE", failure)
        assertNull(approvals.pending.value)
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) }
        coVerify(exactly = 0) { commands.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun uninitializedProotBashFailsBeforeExecutingOrInstallingAnything() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Container needs initialization"
        every { commands.isContainerInstalled() } returns false
        val source = gateway.captureContext(capture)
        val failure = withTimeout(5000) { runCatching { gateway.call(source, "host.bash", shellArgs) }.exceptionOrNull() } as PluginHostException
        assertNull(approvals.pending.value)
        assertEquals("CONTAINER_NOT_INITIALIZED", failure.code)
        assertEquals(app.getString(com.aicode.R.string.common_container_not_initialized), failure.message)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun missingRootfsDuringExecutionAlsoKeepsItsTypedHostCode() = runBlocking<Unit> {
        coEvery { commands.runCommandSyncUnbounded(any(), any(), any()) } throws ContainerNotInitializedException()
        val failure = withTimeout(5000) { error { gateway.call(gateway.captureContext(capture), "bash", shellArgs) } }
        assertEquals("CONTAINER_NOT_INITIALIZED", failure)
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun runtimeUnavailableWithInstalledRootfsKeepsTheExistingErrorCode() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Runtime is unavailable"
        every { commands.isContainerInstalled() } returns true
        val failure = withTimeout(5000) { error { gateway.call(gateway.captureContext(capture), "bash", shellArgs) } }
        assertEquals("RUNTIME_UNAVAILABLE", failure)
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun sshChrootAndUnknownSourcesAreNeverClassifiedAsMissingProot() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Execution environment is unavailable"
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "unavailable-source")
        for ((mode, profile) in listOf(
            ExecutionMode.REMOTE_SSH to null,
            ExecutionMode.LOCAL_PROOT to ContainerProfile.BUILTIN_ALPINE.copy(localRuntime = LocalContainerRuntime.CHROOT),
            ExecutionMode.LOCAL_PROOT to ContainerProfile.BUILTIN_ALPINE.copy(mode = ExecutionMode.REMOTE_SSH),
            ExecutionMode.LOCAL_PROOT to null
        )) {
            val mapping = profile?.let { WorkspacePathMapper.ExecutionMapping(it, File("/work"), File("/fixture/rootfs"), File("/fixture/global"), "/root") }
            val frozen = WorkspaceExecutionContext(mode, "unavailable", mockk(), mapping, null, runtimeOwner = owner) {}
            val source = PluginInvocationContext(capture, frozen, "/work", null, manager.dataDirectory(capture.id),
                kotlinx.coroutines.flow.emptyFlow(), sourceIdentity = "unavailable", runtimeOwner = owner) {}
            val failure = withTimeout(5000) { error { gateway.call(source, "bash", shellArgs) } }
            assertEquals("RUNTIME_UNAVAILABLE", failure)
            assertNull(approvals.pending.value)
        }
        io.mockk.verify(exactly = 0) { commands.isContainerInstalled() }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun commandCancellationAndNetworkFailureRemainDistinctFromInitialization() = runBlocking<Unit> {
        for (failure in listOf(CancellationException("Source changed or Root closed"), java.io.IOException("SSH disconnected"))) {
            coEvery { commands.runCommandSyncUnbounded(any(), any(), any()) } throws failure
            val actual = requireNotNull(withTimeout(5000) {
                runCatching { gateway.call(gateway.captureContext(capture), "bash", shellArgs) }.exceptionOrNull()
            })
            assertNull(approvals.pending.value)
            assertEquals(failure.javaClass, actual.javaClass)
            assertEquals(failure.message, actual.message)
        }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun sourceRevocationDuringReadinessCheckWinsOverMissingRootfsClassification() = runBlocking<Unit> {
        every { commands.notReadyHint() } answers {
            selection.value = WorkspaceRepository.Selection(null)
            "Container is unavailable"
        }
        val source = gateway.captureContext(capture)
        val failure = withTimeout(5000) { runCatching { gateway.call(source, "bash", shellArgs) }.exceptionOrNull() }
        assertTrue(failure is CancellationException)
        assertNull(approvals.pending.value)
        io.mockk.verify(exactly = 0) { commands.isContainerInstalled() }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun missingContainerCodeSurvivesGatewayReverseHostAndPluginToolResult() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Container needs initialization"
        every { commands.isContainerInstalled() } returns false
        val call = async { tool().executeWithContext(payload, session) }
        val process = withTimeout(5000) { factory.started.receive() }
        assertNull(approvals.pending.value)
        val rpc = process.message()
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "nested-bash"); put("method", "host.bash"); put("params", shellArgs) })
        val error = withTimeout(5000) { process.message() }.getValue("error").jsonObject
        assertNull(approvals.pending.value)
        assertEquals(JsonPrimitive("CONTAINER_NOT_INITIALIZED"), error["code"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", rpc.getValue("id")); put("error", error) })
        val result = call.await() as ToolResult.Error
        assertEquals("CONTAINER_NOT_INITIALIZED", result.code)
        assertEquals(app.getString(com.aicode.R.string.common_container_not_initialized), result.message)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun rawContainerFailureAfterNativeApprovalIsLocalizedByTheActualPluginTool() = runBlocking<Unit> {
        val failedFactory = mockk<PluginRuntimeProcessFactory>()
        every { failedFactory.containerPath(any()) } throws ContainerNotInitializedException("/private/rootfs is missing")
        val failedRuntime = PluginRuntimeManager(manager, failedFactory)
        try {
            val actualTool = PluginAgentTool(app, manager.tools().single(), gateway, failedRuntime)
            val source = chatContext()
            nativeAsk(source, name)
            val call = async { actualTool.executeWithContext(payload, session) }
            assertNull(approvals.pending.value)
            val request = visibleApproval()
            assertExactSessionChoice(request, run = false)
            coVerify(exactly = 0) { failedFactory.start(any()) }
            approvals.resolve(request.id, PluginApprovalChoice.ONCE)
            val result = call.await() as ToolResult.Error
            assertEquals("CONTAINER_NOT_INITIALIZED", result.code)
            assertEquals(app.getString(com.aicode.R.string.common_container_not_initialized), result.message)
            coVerify(exactly = 0) { failedFactory.start(any()) }
        } finally { failedRuntime.close(); withTimeout(5_000) { failedRuntime.awaitClosed() } }
    }

    @Test fun transportWrappedInitializationErrorsUseLocalizedToolGuidanceAndOtherCodesStayDistinct() = runBlocking<Unit> {
        for ((failure, expected) in listOf(
            ContainerNotInitializedException("/private/rootfs is missing") to "CONTAINER_NOT_INITIALIZED",
            PluginProcessException("CONTAINER_NOT_INITIALIZED", "technical detail") to "CONTAINER_NOT_INITIALIZED",
            PluginProcessException("PLUGIN_RUNTIME_MISSING", "python is missing") to "PLUGIN_RUNTIME_MISSING",
            PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "Runtime unavailable") to "PLUGIN_RUNTIME_UNAVAILABLE"
        )) {
            val failedFactory = PluginFakeProcessFactory().apply { beforeStart = { throw failure } }
            val failedRuntime = PluginRuntimeManager(manager, failedFactory)
            try {
                val actualTool = PluginAgentTool(app, manager.tools().single(), gateway, failedRuntime)
                val result = withTimeout(5000) { actualTool.executeWithContext(payload, session) } as ToolResult.Error
                assertNull(approvals.pending.value)
                assertEquals(expected, result.code)
                val resource = if (expected == "CONTAINER_NOT_INITIALIZED") com.aicode.R.string.common_container_not_initialized
                    else com.aicode.R.string.plugin_error_runtime
                assertEquals(app.getString(resource), result.message)
                assertTrue(failedFactory.launches.isEmpty())
                assertTrue(failedFactory.processes.isEmpty())
            } finally { failedRuntime.close(); withTimeout(5_000) { failedRuntime.awaitClosed() } }
        }
    }

    @Test fun allowedFileWritesNeedNoPromptWhileSessionApprovalBindsPrivateBytesAndPath() = runBlocking<Unit> {
        val source = chatContext()
        for (method in listOf("fs.write", "fs.append", "fs.writeBinary")) {
            val path = "${method.substringAfter('.')}.txt"
            val file = File(manager.dataDirectory(capture.id), path).apply { writeText("start") }
            fun params(content: String) = buildJsonObject {
                put("path", "data://$path")
                if (method == "fs.writeBinary") put("base64", java.util.Base64.getEncoder().encodeToString(content.toByteArray()))
                else put("content", content)
            }
            var expected = "start"
            for (content in listOf("alpha", "alpha", "bravo")) {
                assertEquals(JsonPrimitive(true), withTimeout(5000) {
                    gateway.call(source, method, params(content))
                }.jsonObject["ok"])
                expected = if (method == "fs.append") expected + content else content
                assertArrayEquals(expected.toByteArray(), file.readBytes())
                assertNull(approvals.pending.value)
            }
            val read = withTimeout(5000) { gateway.call(source, "fs.read", buildJsonObject { put("path", "data://$path") }) }
            assertEquals(JsonPrimitive(expected), read.jsonObject["content"])
            assertNull(approvals.pending.value)
            nativeAsk(source, "writeFile")
            val approved = "private-a"
            val changed = "private-b"
            val first = async { gateway.call(source, method, params(approved)) }
            val request = visibleApproval()
            assertExactSessionChoice(request, run = false)
            assertNoPrivateDetails(request, approved, java.util.Base64.getEncoder().encodeToString(approved.toByteArray()))
            assertArrayEquals(expected.toByteArray(), file.readBytes())
            approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
            assertEquals(JsonPrimitive(true), withTimeout(5000) { first.await() }.jsonObject["ok"])
            assertEquals(JsonPrimitive(true), withTimeout(5000) { gateway.call(source, method, params(approved)) }.jsonObject["ok"])
            expected = if (method == "fs.append") expected + approved + approved else approved
            assertArrayEquals(expected.toByteArray(), file.readBytes())
            val other = File(file.parentFile, "other-$path").apply { writeText(expected) }
            for (arguments in listOf(params(changed), JsonObject(params(approved) + ("path" to JsonPrimitive("data://${other.name}"))))) {
                val rejected = async { error { gateway.call(source, method, arguments) } }
                val next = visibleApproval()
                assertNotEquals(request.id, next.id)
                assertExactSessionChoice(next, run = false)
                assertNoPrivateDetails(next, approved, changed, java.util.Base64.getEncoder().encodeToString(changed.toByteArray()))
                approvals.resolve(next.id, PluginApprovalChoice.REJECT)
                assertEquals("USER_REJECTED", withTimeout(5000) { rejected.await() })
                assertArrayEquals(expected.toByteArray(), file.readBytes())
                assertArrayEquals(expected.toByteArray(), other.readBytes())
            }
            coEvery { policy.evaluate("writeFile", any(), any(), any()) } coAnswers { callOriginal() as EvalResult }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun allowedClipboardWritesNeedNoPromptWhileSessionApprovalBindsPrivateText() = runBlocking<Unit> {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val api = PluginSystemHostApi(app, javax.inject.Provider { gateway }, mockk(), mockk(), mockk())
            val source = chatContext()
            fun params(text: String) = buildJsonObject { put("text", text) }
            for (text in listOf("alpha", "alpha", "bravo")) {
                assertEquals(JsonPrimitive(true), withTimeout(5000) {
                    api.call(source, "clipboard.write", params(text))
                }.jsonObject["ok"])
                assertEquals(text, app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString())
                assertEquals(JsonPrimitive(text), withTimeout(5000) { api.call(source, "clipboard.read", empty) }.jsonObject["text"])
                assertNull(approvals.pending.value)
            }
            nativeAsk(source, "clipboard.write")
            val first = async { api.call(source, "clipboard.write", params("alpha")) }
            val request = visibleApproval()
            assertExactSessionChoice(request, run = false)
            assertNoPrivateDetails(request, "alpha")
            assertEquals("bravo", app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString())
            approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
            assertEquals(JsonPrimitive(true), withTimeout(5000) { first.await() }.jsonObject["ok"])
            assertEquals(JsonPrimitive(true), withTimeout(5000) { api.call(source, "clipboard.write", params("alpha")) }.jsonObject["ok"])
            val rejected = async { error { api.call(source, "clipboard.write", params("bravo")) } }
            val next = visibleApproval()
            assertNotEquals(request.id, next.id)
            assertExactSessionChoice(next, run = false)
            assertNoPrivateDetails(next, "bravo")
            approvals.resolve(next.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", withTimeout(5000) { rejected.await() })
            assertEquals("alpha", app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString())
        } finally { Dispatchers.resetMain() }
    }

    @Test fun allowedHttpNeedsNoPromptWhileSessionApprovalBindsPrivateBodyAndHeaderValues() = runBlocking<Unit> {
        val http = spyk(PluginHttpService(okhttp3.OkHttpClient()))
        val received = mutableListOf<PluginHttpRequest>()
        coEvery { http.execute(any(), any()) } coAnswers {
            received += secondArg<PluginHttpRequest>()
            buildJsonObject { put("status", 200) }
        }
        val api = PluginSystemHostApi(app, javax.inject.Provider { gateway }, mockk(), http, mockk())
        val source = chatContext()
        fun params(body: String = "alpha", token: String = "token-a") = buildJsonObject {
            put("url", "https://example.com/test"); put("method", "POST"); put("body", body)
            put("headers", buildJsonObject { put("Authorization", token) })
        }
        for (arguments in listOf(params(), params(), params(body = "bravo"), params(token = "token-b"))) {
            assertEquals(JsonPrimitive(200), withTimeout(5000) { api.call(source, "http.request", arguments) }.jsonObject["status"])
            assertNull(approvals.pending.value)
        }
        assertEquals(listOf("alpha", "alpha", "bravo", "alpha"), received.map { it.body })
        assertEquals(listOf("token-a", "token-a", "token-a", "token-b"), received.map { it.headers["Authorization"] })
        assertTrue(received.all { it.method == "POST" && it.url.toString() == "https://example.com/test" })
        nativeAsk(source, "http.request")
        val first = async { api.call(source, "http.request", params()) }
        val ticket = visibleApproval()
        assertExactSessionChoice(ticket, run = false)
        assertNoPrivateDetails(ticket, "alpha", "token-a")
        coVerify(exactly = 4) { http.execute(any(), any()) }
        approvals.resolve(ticket.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive(200), withTimeout(5000) { first.await() }.jsonObject["status"])
        assertEquals(JsonPrimitive(200), withTimeout(5000) { api.call(source, "http.request", params()) }.jsonObject["status"])
        for (arguments in listOf(params(body = "bravo"), params(token = "token-b"))) {
            val rejected = async { error { api.call(source, "http.request", arguments) } }
            val request = visibleApproval()
            assertNotEquals(ticket.id, request.id)
            assertExactSessionChoice(request, run = false)
            assertNoPrivateDetails(request, "alpha", "bravo", "token-a", "token-b")
            coVerify(exactly = 6) { http.execute(any(), any()) }
            approvals.resolve(request.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", rejected.await())
        }
        coVerify(exactly = 6) { http.execute(source, any()) }
        assertTrue(received.takeLast(2).all { it.body == "alpha" && it.headers["Authorization"] == "token-a" })
    }

    @Test fun installationAuthorityAllowsOrdinaryCommandsInTheSameAndDifferentChatsWithoutApproval() = runBlocking<Unit> {
        for (chat in listOf("chat-A", "chat-A", "chat-B")) {
            val source = gateway.captureContext(capture, chat)
            try {
                val value = withTimeout(5000) { gateway.call(source, "bash", shellArgs) }.jsonObject
                assertEquals(JsonPrimitive(0), value["exitCode"])
                assertEquals(JsonPrimitive("/work"), value["output"])
                assertNull(approvals.pending.value)
            } finally { source.close() }
        }
        coVerify(exactly = 3) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun nativeAskRequiresANewOnceDecisionForChildrenRetainedSourcesAndAnotherInvocation() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        nativeAsk(source)
        val tickets = mutableSetOf<String>()
        for (index in 0..3) {
            val current = when (index) {
                0 -> source
                1 -> source.child()
                2 -> source.retainSource()
                else -> gateway.captureContext(capture)
            }
            val call = async { gateway.call(current, "bash", shellArgs) }
            val approval = visibleApproval()
            assertTrue(tickets.add(approval.id))
            assertEquals(capture.id, approval.pluginId)
            assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, approval.operation)
            assertTrue(approval.details.contains("/work")); assertTrue(approval.details.contains("pwd"))
            assertExactSessionChoice(approval, run = true)
            coVerify(exactly = index) { commands.runCommandSyncUnbounded(any(), any(), any()) }
            approvals.resolve("wrong-ticket", PluginApprovalChoice.ALWAYS_SESSION)
            approvals.resolve(approval.id, PluginApprovalChoice.ALWAYS)
            assertFalse(call.isCompleted)
            assertEquals(approval.id, approvals.pending.value?.id)
            coVerify(exactly = index) { commands.runCommandSyncUnbounded(any(), any(), any()) }
            approvals.resolve(approval.id, PluginApprovalChoice.ONCE)
            assertEquals(JsonPrimitive(0), call.await().jsonObject["exitCode"])
            assertNull(approvals.pending.value)
            if (current !== source) current.close()
        }
        coVerify(exactly = 4) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun sessionGrantReusesOnlyTheExactCommandInTheSameChatAndSource() = runBlocking<Unit> {
        val original = chatContext()
        val reviewed = nativeAsk(original)
        val tickets = mutableSetOf<String>()
        val first = async { gateway.call(original, "host.bash", shellArgs) }
        val initial = visibleApproval()
        assertExactSessionChoice(initial, run = false)
        assertTrue(tickets.add(initial.id))
        approvals.resolve(initial.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive("/work"), withTimeout(5000) { first.await() }.jsonObject["output"])
        original.close()

        val same = chatContext()
        val reordered = buildJsonObject { put("timeout", 3); put("command", "pwd") }
        assertEquals(JsonPrimitive("/work"), withTimeout(5000) { gateway.call(same, "bash", reordered) }.jsonObject["output"])
        assertNull(approvals.pending.value)
        suspend fun mustAsk(current: PluginInvocationContext, arguments: JsonObject) {
            val attempt = async { error { gateway.call(current, "bash", arguments) } }
            val request = visibleApproval()
            assertTrue(tickets.add(request.id))
            assertExactSessionChoice(request, run = false)
            coVerify(exactly = 2) { commands.runCommandSyncUnbounded(any(), any(), any()) }
            approvals.resolve(request.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", withTimeout(5000) { attempt.await() })
        }
        mustAsk(same, buildJsonObject { put("command", "pwd"); put("timeout", 4) })
        mustAsk(same, buildJsonObject { put("command", "id"); put("timeout", 3) })
        rules.set(listOf(PermissionRule.fromCompact("Bash(pwd)", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(same, "bash", shellArgs) } })
        assertNull(approvals.pending.value)
        rules.set(emptyList())
        coEvery { policy.evaluate("Bash", any(), null, same.execution) } returns reviewed.copy(hostWriteRootGeneration = 2L)
        mustAsk(same, shellArgs)
        same.close()

        val anotherChat = chatContext(session.copy(sessionId = "chat-B"))
        nativeAsk(anotherChat)
        mustAsk(anotherChat, shellArgs)
        anotherChat.close()
        selection.value = WorkspaceRepository.Selection(requireNotNull(selection.value.workspace))
        val newSource = chatContext()
        nativeAsk(newSource)
        mustAsk(newSource, shellArgs)
        newSource.close()
        coVerify(exactly = 2) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
        coVerify(exactly = 0) { operationGrants.remember(any(), any(), any()) }
    }

    @Test fun withoutAChatSessionApprovalIsOnlySharedWithContextsDerivedFromTheApprovedRun() = runBlocking<Unit> {
        val run = gateway.captureContext(capture)
        nativeAsk(run)
        val first = async { gateway.call(run, "bash", shellArgs) }
        val request = visibleApproval()
        assertExactSessionChoice(request, run = true)
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive(0), withTimeout(5000) { first.await() }.jsonObject["exitCode"])
        val retained = run.retainSource()
        run.child().use { child ->
            assertEquals(JsonPrimitive(0), withTimeout(5000) { gateway.call(child, "bash", shellArgs) }.jsonObject["exitCode"])
        }
        run.close()
        retained.use {
            assertEquals(JsonPrimitive(0), withTimeout(5000) { gateway.call(it, "bash", shellArgs) }.jsonObject["exitCode"])
        }
        val independent = gateway.captureContext(capture)
        assertEquals(run.sourceIdentity, independent.sourceIdentity)
        val retry = async { error { gateway.call(independent, "bash", shellArgs) } }
        val next = visibleApproval()
        assertNotEquals(request.id, next.id)
        assertExactSessionChoice(next, run = true)
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        approvals.resolve(next.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { retry.await() })
        independent.close()
        coVerify(exactly = 3) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun incompleteChrootEvidenceCannotCreateASessionGrant() = runBlocking<Unit> {
        val source = chatContext()
        val reviewed = nativeAsk(source)
        val proof = requireNotNull(reviewed.permissionSource)
        val instance = requireNotNull(proof.chrootInstance)
        for (incomplete in listOf(
            reviewed.copy(permissionSource = null),
            reviewed.copy(permissionSource = proof.copy(localRuntime = LocalContainerRuntime.PROOT)),
            reviewed.copy(permissionSource = proof.copy(workspaceIdentity = null)),
            reviewed.copy(permissionSource = proof.copy(chrootInstance = null)),
            reviewed.copy(permissionSource = proof.copy(chrootInstance = instance.copy(id = ""))),
            reviewed.copy(permissionSource = proof.copy(chrootInstance = instance.copy(device = 0))),
            reviewed.copy(permissionSource = proof.copy(chrootInstance = instance.copy(inode = 0))),
            reviewed.copy(permissionSource = proof.copy(chrootInstance = instance.copy(installGeneration = 0))),
            reviewed.copy(hostWriteRootAuthorityId = ""),
            reviewed.copy(hostWriteRootGeneration = null)
        )) {
            coEvery { policy.evaluate("Bash", shellArgs, null, source.execution) } returns incomplete
            val attempt = async { error { gateway.call(source, "bash", shellArgs) } }
            val request = visibleApproval()
            assertFalse(request.canAllowSession); assertFalse(request.canAlwaysAllow)
            approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
            approvals.resolve(request.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", withTimeout(5000) { attempt.await() })
        }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun opaqueAdditionalPolicyCannotReuseADirectGrantOrOfferASessionDecision() = runBlocking<Unit> {
        val source = chatContext()
        nativeAsk(source)
        val direct = async { gateway.call(source, "bash", shellArgs) }
        val ticket = visibleApproval()
        assertExactSessionChoice(ticket, run = false)
        approvals.resolve(ticket.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive(0), withTimeout(5000) { direct.await() }.jsonObject["exitCode"])
        val ask = async { error {
            gateway.authorize(source, "Bash", shellArgs, PluginApprovalOperation.EXECUTE_COMMAND, "pwd") {
                gateway.checkPolicy(source, "readFile", buildJsonObject { put("path", "data://control") })
            }
        } }
        val request = visibleApproval()
        assertNotEquals(ticket.id, request.id)
        assertFalse(request.canAllowSession); assertFalse(request.canAlwaysAllow)
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        rules.set(listOf(PermissionRule.fromCompact("readFile", PermissionDecision.DENY)))
        approvals.resolve(request.id, PluginApprovalChoice.ONCE)
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { ask.await() })
        assertNull(approvals.pending.value)
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun installationAuthorityStillChecksDenyAndNeverRevivesAChangedSource() = runBlocking<Unit> {
        val source = gateway.captureContext(capture, "chat-A")
        assertEquals(JsonPrimitive(0), withTimeout(5000) { gateway.call(source, "bash", shellArgs) }.jsonObject["exitCode"])
        rules.set(listOf(PermissionRule.fromCompact("Bash(pwd)", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", error { gateway.call(source, "bash", shellArgs) })
        assertNull(approvals.pending.value)
        rules.set(emptyList())
        selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL))
        val stale = withTimeout(5000) { runCatching { gateway.call(source, "bash", shellArgs) }.exceptionOrNull() }
        assertTrue(stale is CancellationException)
        val current = gateway.captureContext(capture, "chat-A")
        assertNotEquals(source.runtimeOwner, current.runtimeOwner)
        assertEquals(JsonPrimitive(0), withTimeout(5000) { gateway.call(current, "bash", shellArgs) }.jsonObject["exitCode"])
        assertNull(approvals.pending.value)
        coVerify(exactly = 2) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun denyBeforeSessionClickPreventsExecutionAndCannotRememberTheChoice() = runBlocking<Unit> {
        val source = chatContext()
        nativeAsk(source)
        val first = async { error { gateway.call(source, "bash", shellArgs) } }
        val request = visibleApproval()
        assertExactSessionChoice(request, run = false)
        assertFalse(first.isCompleted)
        rules.set(listOf(PermissionRule.fromCompact("Bash", PermissionDecision.DENY)))
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals("SYSTEM_DENIED", first.await())
        rules.set(emptyList())
        val retry = async { error { gateway.call(source, "bash", shellArgs) } }
        val next = visibleApproval()
        assertNotEquals(request.id, next.id)
        approvals.resolve(next.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", retry.await())
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun nativePermissionApiUsesInstallationAuthorityWithoutResolvingQuestionsOrPlans() = runBlocking<Unit> {
        val api = PluginNativePermissionApi(javax.inject.Provider { gateway }, approvals)
        val source = gateway.captureContext(capture, "chat-A")
        fun params(kind: String, sessionId: String = "chat-A") = buildJsonObject {
            put("requestId", "plugin-request"); put("sessionId", sessionId)
            put("title", "Permission"); put("description", "Exact operation")
            put("operation", buildJsonObject { put("kind", kind); put("target", "sample") })
        }
        for (kind in listOf("sampleOperation", "sampleOperation", "differentOperation")) {
            assertEquals(JsonPrimitive("allow"), withTimeout(5000) {
                api.call(source, "permissions.request", params(kind))
            }.jsonObject["decision"])
            assertNull(approvals.pending.value)
        }
        for (kind in listOf("Root", "Shizuku", "submitPlan", "planMode", "askUserQuestion")) {
            assertEquals("SYSTEM_PROTECTED", error { api.call(source, "permissions.request", params(kind)) })
        }
        assertEquals("CONTEXT_CHANGED", error { api.call(source, "permissions.request", params("sampleOperation", "chat-B")) })
    }

    @Test fun ruleChangedWhileNativeAskVisibleDeniesEvenAfterAllowClick() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        nativeAsk(source)
        val result = async { error { gateway.call(source, "bash", shellArgs) } }
        val request = visibleApproval()
        rules.set(listOf(PermissionRule.fromCompact("Bash", PermissionDecision.DENY)))
        approvals.resolve(request.id, true)
        assertEquals("SYSTEM_DENIED", result.await())
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun workspaceRoundTripRevokesNativeAskAndCannotReuseItsTicket() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        nativeAsk(source)
        val result = async { try { gateway.call(source, "bash", shellArgs); false } catch (_: CancellationException) { true } }
        val request = visibleApproval()
        selection.value = WorkspaceRepository.Selection(null)
        selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL))
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertTrue(withTimeout(5000) { result.await() })
        assertNull(approvals.pending.value)
        val current = gateway.captureContext(capture)
        nativeAsk(current)
        val retry = async { error { gateway.call(current, "bash", shellArgs) } }
        val next = visibleApproval()
        assertNotEquals(request.id, next.id)
        approvals.resolve(request.id, true)
        assertFalse(retry.isCompleted)
        assertEquals(next.id, approvals.pending.value?.id)
        approvals.resolve(next.id, false)
        assertEquals("USER_REJECTED", retry.await())
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun ordinaryAllowIsDeniedWhenThePolicyChangesDuringItsImmediateRecheck() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        var evaluations = 0
        coEvery { policy.evaluate("Bash", any(), any(), any()) } coAnswers {
            val current = callOriginal() as EvalResult
            if (++evaluations == 1) rules.set(listOf(PermissionRule.fromCompact("Bash", PermissionDecision.DENY)))
            current
        }
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(source, "bash", shellArgs) } })
        assertEquals(2, evaluations)
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun ordinaryAllowRejectsChangedVerdictAndSourceEvidenceWithoutOpeningApproval() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val reviewed = gateway.checkPolicy(source, "Bash", shellArgs)
        assertEquals(Verdict.ALLOW, reviewed.verdict)
        for (changed in listOf(
            reviewed.copy(verdict = Verdict.ASK),
            reviewed.copy(permissionSource = requireNotNull(reviewed.permissionSource).copy(workspacePath = "/another")),
            reviewed.copy(hostSystemTargets = setOf("WRITE:/fixture-host/changed")),
            reviewed.copy(hostWriteRootGeneration = 2L, hostWriteRootAuthorityId = "changed-authority")
        )) {
            coEvery { policy.evaluate("Bash", any(), any(), any()) } returnsMany listOf(reviewed, changed)
            assertEquals("CONTEXT_CHANGED", withTimeout(5000) { error { gateway.call(source, "bash", shellArgs) } })
            assertNull(approvals.pending.value)
        }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun neitherOnceNorSessionClickMayUseChangedPolicySourceOrHostWriteProof() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val reviewed = nativeAsk(source)
        for (changed in listOf(
            reviewed.copy(verdict = Verdict.ALLOW),
            reviewed.copy(permissionSource = requireNotNull(reviewed.permissionSource).copy(profileConfigurationRevision = 1L)),
            reviewed.copy(permissionSource = requireNotNull(reviewed.permissionSource).copy(pluginSourceIdentity = Any())),
            reviewed.copy(hostSystemTargets = setOf("WRITE:/fixture-host/changed")),
            reviewed.copy(hostSystemUncertainties = setOf("changed-host-target")),
            reviewed.copy(hostWriteRootGeneration = 2L),
            reviewed.copy(hostWriteRootAuthorityId = "changed-authority")
        )) {
            for (choice in listOf(PluginApprovalChoice.ONCE, PluginApprovalChoice.ALWAYS_SESSION)) {
                coEvery { policy.evaluate("Bash", any(), any(), any()) } returns reviewed
                val call = async { error { gateway.call(source, "bash", shellArgs) } }
                val request = visibleApproval()
                assertExactSessionChoice(request, run = true)
                coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
                coEvery { policy.evaluate("Bash", any(), any(), any()) } returns changed
                approvals.resolve(request.id, choice)
                assertEquals("CONTEXT_CHANGED", withTimeout(5000) { call.await() })
                assertNull(approvals.pending.value)
            }
        }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun copySourceDenyWinsBeforeAuthorizationAndAfterNativeOnceClick() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val original = File(manager.dataDirectory(capture.id), "copy-source.txt").apply { writeText("unchanged") }
        val target = File(manager.dataDirectory(capture.id), "copy-target.txt")
        val args = buildJsonObject { put("from", "data://copy-source.txt"); put("to", "data://copy-target.txt") }
        rules.set(listOf(PermissionRule.fromCompact("readFile", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(source, "fs.copy", args) } })
        assertFalse(target.exists())
        assertNull(approvals.pending.value)
        rules.set(emptyList())
        nativeAsk(source, "writeFile")
        val call = async { error { gateway.call(source, "fs.copy", args) } }
        val request = visibleApproval()
        assertFalse(target.exists())
        rules.set(listOf(PermissionRule.fromCompact("readFile", PermissionDecision.DENY)))
        approvals.resolve(request.id, PluginApprovalChoice.ONCE)
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { call.await() })
        assertFalse(target.exists())
        assertEquals("unchanged", original.readText())
        assertNull(approvals.pending.value)
    }

    @Test fun ordinaryCopyRechecksItsReadSourcePolicyEvenWhenTheWritePolicyAllows() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val original = File(manager.dataDirectory(capture.id), "copy-source.txt").apply { writeText("unchanged") }
        val target = File(manager.dataDirectory(capture.id), "copy-target.txt")
        coEvery { policy.evaluate("readFile", any(), any(), any()) } returnsMany listOf(
            EvalResult(Verdict.ALLOW), EvalResult(Verdict.DENY))
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(source, "fs.copy", buildJsonObject {
            put("from", "data://copy-source.txt"); put("to", "data://copy-target.txt")
        }) } })
        assertFalse(target.exists())
        assertEquals("unchanged", original.readText())
        assertNull(approvals.pending.value)
        coVerify(exactly = 2) { policy.evaluate("readFile", any(), any(), any()) }
    }

    @Test fun copySourceReadAskStillRequiresNativeApprovalWhenItsDestinationAllows() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val original = File(manager.dataDirectory(capture.id), "copy-source-ask.txt").apply { writeText("source-content") }
        val target = File(manager.dataDirectory(capture.id), "copy-target-allow.txt").apply { writeText("existing-target") }
        val from = "data://${original.name}"
        val to = "data://${target.name}"
        val args = buildJsonObject { put("from", from); put("to", to); put("overwrite", true) }
        assertEquals(Verdict.ALLOW, gateway.checkPolicy(source, "writeFile", buildJsonObject {
            put("method", "fs.copy"); put("path", to); put("from", from); put("to", to); put("overwrite", true)
        }).verdict)
        val reviewed = nativeAsk(source, "readFile")
        val call = async { error { gateway.call(source, "fs.copy", args) } }
        val request = visibleApproval()
        assertExactSessionChoice(request, run = true)
        assertTrue(request.details.contains(requireNotNull(reviewed.askTitle)))
        reviewed.hostSystemTargets.forEach { assertTrue(request.details.contains(it)) }
        assertFalse(request.details.contains(requireNotNull(reviewed.approvalNote)))
        assertFalse(call.isCompleted)
        assertEquals("source-content", original.readText())
        assertEquals("existing-target", target.readText())
        coVerify(exactly = 1) { policy.evaluate("readFile", match { it["path"] == JsonPrimitive(from) }, any(), any()) }
        approvals.resolve(request.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { call.await() })
        assertEquals("source-content", original.readText())
        assertEquals("existing-target", target.readText())
        assertNull(approvals.pending.value)
    }

    @Test fun copySessionApprovalChecksBothEndpointsEvenWhenOnlySourceEvidenceChanges() = runBlocking<Unit> {
        val source = chatContext()
        val original = File(source.dataDirectory, "source.txt").apply { writeText("source-content") }
        val target = File(source.dataDirectory, "target.txt").apply { writeText("unchanged") }
        val args = buildJsonObject { put("from", "data://${original.name}"); put("to", "data://${target.name}"); put("overwrite", true) }
        val destination = nativeAsk(source, "writeFile")
        val read = nativeAsk(source, "readFile").copy(hostSystemTargets = setOf("READ:/fixture-host/source"),
            hostSystemUncertainties = setOf("uncertain-source-access"))
        coEvery { policy.evaluate("readFile", any(), null, source.execution) } returns read
        val call = async { gateway.call(source, "fs.copy", args) }
        val ticket = visibleApproval()
        assertExactSessionChoice(ticket, run = false)
        for (evidence in destination.hostSystemTargets + read.hostSystemTargets + read.hostSystemUncertainties) {
            assertTrue(ticket.details.contains(evidence))
        }
        assertFalse(ticket.details.contains(requireNotNull(read.approvalNote)))
        approvals.resolve(ticket.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive(true), withTimeout(5000) { call.await() }.jsonObject["ok"])
        assertEquals("source-content", target.readText())
        assertEquals(JsonPrimitive(true), withTimeout(5000) { gateway.call(source, "fs.copy", args) }.jsonObject["ok"])
        coEvery { policy.evaluate("readFile", any(), null, source.execution) } returns read.copy(hostWriteRootGeneration = 2L)
        target.writeText("must-survive")
        val changed = async { error { gateway.call(source, "fs.copy", args) } }
        val next = visibleApproval()
        assertNotEquals(ticket.id, next.id)
        assertExactSessionChoice(next, run = false)
        approvals.resolve(next.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { changed.await() })
        assertEquals("source-content", original.readText())
        assertEquals("must-survive", target.readText())
    }

    @Test fun renameSourceWriteAskStillRequiresNativeApprovalWhenItsDestinationAllows() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val original = File(manager.dataDirectory(capture.id), "rename-source-ask.txt").apply { writeText("source-content") }
        val target = File(manager.dataDirectory(capture.id), "rename-target-allow.txt").apply { writeText("existing-target") }
        val from = "data://${original.name}"
        val to = "data://${target.name}"
        val args = buildJsonObject { put("from", from); put("to", to); put("overwrite", true) }
        val reviewed = nativeAsk(source, "writeFile")
        var destinationEvaluations = 0
        var sourceEvaluations = 0
        coEvery { policy.evaluate("writeFile", any(), any(), any()) } coAnswers {
            val current = callOriginal() as EvalResult
            if (secondArg<Map<String, JsonElement>>()["path"] == JsonPrimitive(from)) {
                sourceEvaluations++
                if (current.verdict == Verdict.DENY) current else reviewed
            } else {
                destinationEvaluations++
                assertEquals(Verdict.ALLOW, current.verdict)
                current
            }
        }
        val call = async { error { gateway.call(source, "fs.rename", args) } }
        val request = visibleApproval()
        assertEquals(1, destinationEvaluations)
        assertEquals(1, sourceEvaluations)
        assertExactSessionChoice(request, run = true)
        assertTrue(request.details.contains(requireNotNull(reviewed.askTitle)))
        reviewed.hostSystemTargets.forEach { assertTrue(request.details.contains(it)) }
        assertFalse(request.details.contains(requireNotNull(reviewed.approvalNote)))
        assertFalse(call.isCompleted)
        assertEquals("source-content", original.readText())
        assertEquals("existing-target", target.readText())
        approvals.resolve(request.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { call.await() })
        assertEquals("source-content", original.readText())
        assertEquals("existing-target", target.readText())
        assertNull(approvals.pending.value)
    }

    @Test fun copyAndRenameSourceRechecksRejectChangedProofOrDenyWithoutMutatingEitherEndpoint() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        for (method in listOf("fs.copy", "fs.rename")) {
            val original = File(manager.dataDirectory(capture.id), "${method.substringAfter('.')}-source-proof.txt").apply { writeText("source-content") }
            val target = File(manager.dataDirectory(capture.id), "${method.substringAfter('.')}-target-proof.txt").apply { writeText("existing-target") }
            val from = "data://${original.name}"
            val to = "data://${target.name}"
            val args = buildJsonObject { put("from", from); put("to", to); put("overwrite", true) }
            val toolName = if (method == "fs.copy") "readFile" else "writeFile"
            val reviewed = nativeAsk(source, toolName)
            var sourceResult = reviewed
            coEvery { policy.evaluate(toolName, any(), any(), any()) } coAnswers {
                val current = callOriginal() as EvalResult
                when {
                    current.verdict == Verdict.DENY -> current
                    secondArg<Map<String, JsonElement>>()["path"] == JsonPrimitive(from) -> sourceResult
                    else -> {
                        assertEquals(Verdict.ALLOW, current.verdict)
                        current
                    }
                }
            }
            for ((changed, expected) in listOf(
                reviewed.copy(permissionSource = requireNotNull(reviewed.permissionSource).copy(workspacePath = "/another")) to "CONTEXT_CHANGED",
                reviewed.copy(hostWriteRootGeneration = 2L) to "CONTEXT_CHANGED",
                reviewed.copy(verdict = Verdict.DENY) to "SYSTEM_DENIED"
            )) {
                sourceResult = reviewed
                val call = async { error { gateway.call(source, method, args) } }
                val request = visibleApproval()
                assertExactSessionChoice(request, run = true)
                assertEquals("source-content", original.readText())
                assertEquals("existing-target", target.readText())
                sourceResult = changed
                approvals.resolve(request.id, PluginApprovalChoice.ONCE)
                assertEquals(expected, withTimeout(5000) { call.await() })
                assertEquals("source-content", original.readText())
                assertEquals("existing-target", target.readText())
                assertNull(approvals.pending.value)
            }
        }
    }

    @Test fun ordinaryAllowAndNativeOnceBothRejectAReplacedPluginDataDirectory() = runBlocking<Unit> {
        for (requiresNativeAsk in listOf(false, true)) {
            val source = gateway.captureContext(capture)
            fun replaceDataDirectory() {
                val root = manager.dataDirectory(capture.id)
                assertTrue(root.renameTo(File(root.parentFile, "${root.name}-previous-$requiresNativeAsk")))
                assertTrue(root.mkdir())
            }
            val failure = if (requiresNativeAsk) {
                nativeAsk(source)
                val call = async { runCatching { gateway.call(source, "bash", shellArgs) }.exceptionOrNull() }
                val request = visibleApproval()
                replaceDataDirectory()
                approvals.resolve(request.id, PluginApprovalChoice.ONCE)
                withTimeout(5000) { call.await() }
            } else {
                val reviewed = gateway.checkPolicy(source, "Bash", shellArgs)
                coEvery { policy.evaluate("Bash", any(), any(), any()) } answers {
                    replaceDataDirectory()
                    reviewed
                }
                withTimeout(5000) { runCatching { gateway.call(source, "bash", shellArgs) }.exceptionOrNull() }
            }
            assertTrue(failure is CancellationException)
            assertNull(approvals.pending.value)
            source.close()
        }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun missingBoundSourceCannotGainInstallationAuthorityButCapturedSourceStillCan() = runBlocking<Unit> {
        val bound = gateway.captureContext(capture)
        val missing = PluginInvocationContext(capture, bound.execution, bound.workspacePath, bound.sessionId,
            manager.dataDirectory(capture.id), kotlinx.coroutines.flow.emptyFlow(), runtimeOwner = bound.runtimeOwner) {}
        try {
            assertEquals("CONTEXT_REQUIRED", withTimeout(5000) { error { gateway.call(missing, "bash", shellArgs) } })
            assertNull(approvals.pending.value)
            coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
            coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
            val result = withTimeout(5000) { gateway.call(bound, "bash", shellArgs) }.jsonObject
            assertEquals(JsonPrimitive(0), result["exitCode"])
            assertEquals(JsonPrimitive("/work"), result["output"])
            assertNull(approvals.pending.value)
            coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
        } finally { missing.close(); bound.close() }
    }

    @Test fun browserWorkspaceIsFrozenBeforeNativeApprovalAndTheSameTokenReachesTheTool() = runBlocking<Unit> {
        val state = BrowserWorkspaceState()
        val current = selection.value
        state.activate(null, current) { if (selection.value !== current) throw CancellationException("workspace changed") }
        var captured: BrowserWorkspaceToken? = null
        every { workspaces.bindBrowserWorkspace(any()) } answers { state.bind(firstArg()).also { captured = it } }
        var received: BrowserWorkspaceToken? = null
        val browser = object : AgentTool() {
            override val name = "browser"
            override val description = "Browser"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun execute(args: Map<String, JsonElement>): ToolResult = error("Context is required")
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
                state.requireCurrent(context.browserWorkspaceToken)
                received = context.browserWorkspaceToken
                return ToolResult.Success(empty)
            }
        }
        registry.register("browser", browser)
        val source = gateway.captureContext(capture)
        nativeAsk(source, "browser")
        val call = async { gateway.call(source, "tools.execute", buildJsonObject { put("name", "browser") }) }
        val request = visibleApproval()
        assertNotNull(captured)
        assertNull(received)
        io.mockk.verify(exactly = 1) { workspaces.bindBrowserWorkspace(any()) }

        approvals.resolve(request.id, PluginApprovalChoice.ONCE)
        assertEquals(JsonPrimitive("success"), call.await().jsonObject["status"])
        assertSame(captured, received)
        io.mockk.verify(exactly = 1) { workspaces.bindBrowserWorkspace(any()) }
    }

    @Test fun workspaceChangeDuringBrowserApprovalNeverRecapturesOrExecutesTheOldTool() = runBlocking<Unit> {
        val state = BrowserWorkspaceState()
        val current = selection.value
        state.activate(null, current) { if (selection.value !== current) throw CancellationException("workspace changed") }
        every { workspaces.bindBrowserWorkspace(any()) } answers { state.bind(firstArg()) }
        var executed = 0
        registry.register("browser", object : AgentTool() {
            override val name = "browser"
            override val description = "Browser"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun execute(args: Map<String, JsonElement>): ToolResult { executed++; return ToolResult.Success(empty) }
        })
        val source = gateway.captureContext(capture)
        nativeAsk(source, "browser")
        val call = async { runCatching { gateway.call(source, "tools.execute", buildJsonObject { put("name", "browser") }) }.exceptionOrNull() }
        val request = visibleApproval()
        io.mockk.verify(exactly = 1) { workspaces.bindBrowserWorkspace(any()) }
        selection.value = WorkspaceRepository.Selection(Workspace("another", "/another", WorkspaceType.INTERNAL))
        approvals.resolve(request.id, PluginApprovalChoice.ONCE)

        assertTrue(call.await() is CancellationException)
        assertEquals(0, executed)
        io.mockk.verify(exactly = 1) { workspaces.bindBrowserWorkspace(any()) }
    }

    @Test fun onlyExplicitBridgeToolsListedAndWebToolRejectExecutesNothing() = runBlocking<Unit> {
        var calls = 0
        val web = object : AgentTool() {
            override val name = "webfetch"; override val description = "fetch"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun execute(args: Map<String, JsonElement>): ToolResult { calls++; return ToolResult.Success(empty) }
        }
        registry.register("webfetch", web); registry.register(name, tool())
        for (deviceName in DeviceToolsCatalog.names) {
            registry.register(deviceName, mockk<AgentTool> { every { name } returns deviceName })
        }
        val source = gateway.captureContext(capture)
        val listed = gateway.call(source, "tools.list", buildJsonObject { put("includeSchema", true) }).jsonObject.getValue("tools").jsonArray
        assertEquals(JsonPrimitive("webfetch"), listed.single().jsonObject["name"])
        assertNotNull(listed.single().jsonObject["inputSchema"])
        assertEquals(JsonPrimitive("host-policy"), listed.single().jsonObject["permissionPolicy"])
        nativeAsk(source, "webfetch")
        val result = async { error { gateway.call(source, "tools.execute", buildJsonObject { put("name", "webfetch") }) } }
        val request = visibleApproval()
        assertEquals(0, calls)
        assertExactSessionChoice(request, run = true)
        approvals.resolve(request.id, false)
        assertEquals("USER_REJECTED", result.await()); assertEquals(0, calls)
    }

    @Test fun aiToolRequiresMatchingContextAndArgumentsBeforeProcessCreation() = runBlocking<Unit> {
        val tool = tool()
        assertEquals("CONTEXT_REQUIRED", (tool.execute(payload) as ToolResult.Error).code)
        assertEquals("PARAM_INVALID", (tool.executeWithContext(empty, session) as ToolResult.Error).code)
        assertEquals("CONTEXT_CHANGED", (tool.executeWithContext(payload, session.copy(projectRoot = "/another")) as ToolResult.Error).code)
        rules.set(listOf(PermissionRule.fromCompact(name, PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", (tool.executeWithContext(payload, session) as ToolResult.Error).code)
        assertTrue(factory.launches.isEmpty()); assertNull(chatApprovals.pendingRequest.value)
    }

    @Test fun modelToolRejectsNativeChatTicketsAndPersistentChoicesBeforeStarting() = runBlocking<Unit> {
        val source = chatContext()
        nativeAsk(source, name)
        val tool = tool()
        val call = async { tool.executeWithContext(payload, session) }
        val request = visibleApproval()
        assertTrue(request.details.contains(requireNotNull(session.sessionId)))
        assertExactSessionChoice(request, run = false)
        chatApprovals.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        approvals.resolve("not-the-plugin-ticket", PluginApprovalChoice.ALWAYS_SESSION)
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS)
        assertFalse(call.isCompleted)
        assertTrue(factory.launches.isEmpty())
        approvals.resolve(request.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", (call.await() as ToolResult.Error).code)
        assertTrue(factory.launches.isEmpty())
    }

    @Test fun modelInvocationAndReverseCommandUseDistinctNativeAskDecisions() = runBlocking<Unit> {
        val source = chatContext()
        nativeAsk(source, name)
        nativeAsk(source)
        val call = async { tool().executeWithContext(payload, session) }
        val permission = visibleApproval()
        assertExactSessionChoice(permission, run = false)
        assertTrue(factory.launches.isEmpty()); approvals.resolve(permission.id, PluginApprovalChoice.ALWAYS_SESSION)
        val process = withTimeout(5000) { factory.started.receive() }
        val rpc = process.message()
        assertEquals(JsonPrimitive("tool.invoke"), rpc["method"])
        assertEquals(payload, rpc.getValue("params").jsonObject["args"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "child"); put("method", "host.bash"); put("params", shellArgs) })
        val nested = visibleApproval(); assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, nested.operation)
        assertNotEquals(permission.id, nested.id)
        assertExactSessionChoice(nested, run = false)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        approvals.resolve(nested.id, false)
        assertEquals(JsonPrimitive("USER_REJECTED"), process.message().getValue("error").jsonObject["code"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", rpc.getValue("id")); put("result", "ok") })
        assertEquals(JsonPrimitive("ok"), (call.await() as ToolResult.Success).data)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun pageCanOnlyDispatchActionsDeclaredByItsOwnInstallation() = runBlocking<Unit> {
        val actions = PluginActions(gateway, runtime)
        val origin = gateway.captureContext(capture)
        assertEquals("PARAM_INVALID", error { actions.call(origin, "plugin.invoke", buildJsonObject { put("handler", "../report") }) })
        assertEquals("CONTEXT_CHANGED", error { actions.invoke(requireNotNull(manager.capture(capture.id)), "action", empty, origin) })
        assertTrue(factory.launches.isEmpty())
        val result = async { actions.invoke(capture, "action", empty, origin) }
        val process = withTimeout(5000) { factory.started.receive() }; val rpc = process.message()
        assertEquals(JsonPrimitive("ui.invoke"), rpc["method"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", rpc.getValue("id")); put("result", "ok") })
        assertEquals(JsonPrimitive("ok"), result.await())
    }

    @Test fun configurationPageCanCallItsOwnRuntimeHandlerWithoutAnActionEntry() = runBlocking<Unit> {
        val actions = PluginActions(gateway, runtime)
        val page = gateway.captureContext(capture)
        val call = async { actions.call(page, "plugin.invoke", buildJsonObject {
            put("handler", "configuration.read"); put("args", empty)
        }) }
        val process = withTimeout(5000) { factory.started.receive() }
        val message = process.message()
        assertEquals(JsonPrimitive("ui.invoke"), message["method"])
        assertEquals(JsonPrimitive("configuration.read"), message.getValue("params").jsonObject["handler"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", message.getValue("id")); put("result", "saved") })
        assertEquals(JsonPrimitive("saved"), call.await())
        page.checkCurrent()
        page.close()
    }

    @Test fun pageInvokeEntryAndSubscriptionsNeverBecomeProcessHostMethods() = runBlocking<Unit> {
        val actions = PluginActions(gateway, runtime)
        val page = gateway.captureContext(capture)
        val args = buildJsonObject { put("handler", "configuration.read"); put("args", payload) }
        val pageOnly = listOf("plugin.invoke", "ui.close", "ui.overlay", "fs.watch", "fs.unwatch", "overlay.self")
        try {
            for (method in pageOnly.flatMap { listOf(it, "host.$it") }) {
                assertEquals(method, "METHOD_NOT_SUPPORTED", error { gateway.call(page, method, args) })
            }
            assertEquals("METHOD_NOT_SUPPORTED", error { actions.call(page, "host.plugin.invoke", args) })
            assertTrue(factory.launches.isEmpty())
            val call = async { actions.call(page, "plugin.invoke", args) }
            val process = withTimeout(5000) { factory.started.receive() }
            val rpc = process.message()
            assertEquals(JsonPrimitive("ui.invoke"), rpc["method"])
            assertEquals(JsonPrimitive("configuration.read"), rpc.getValue("params").jsonObject["handler"])
            assertEquals(payload, rpc.getValue("params").jsonObject["args"])
            for ((index, method) in pageOnly.map { "host.$it" }.withIndex()) {
                val id = "process-only-$index"
                process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", args) })
                val response = process.message()
                assertEquals(JsonPrimitive(id), response["id"])
                assertEquals(JsonPrimitive("METHOD_NOT_SUPPORTED"), response.getValue("error").jsonObject["code"])
            }
            assertEquals(1, factory.launches.size)
            assertNull(approvals.pending.value)
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", rpc.getValue("id")); put("result", "saved") })
            assertEquals(JsonPrimitive("saved"), call.await())
            page.checkCurrent()
        } finally { page.close() }
    }

    @Test fun realNativeShellGrantCannotApprovePluginRequestsAndPluginScopeNeverGrantsNativeAccess() = runBlocking<Unit> {
        val manifest = PluginCoreFixtures.manifest(contributions = """"shizuku":{"purpose":"Inspect fixture settings"}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest))
        capture = PluginCoreFixtures.activate(manager)
        val source = chatContext()
        val identity = ShizukuIdentity(2000, "fixture-shell-connection")
        every { shizuku.accessSnapshot() } returns identity
        val command = "touch /sys/fixture-settings"
        val args = buildJsonObject { put("command", command); put("timeout", 3) }
        coEvery { shizuku.runPluginCommandUnbounded(command, 3000, identity) } returns ShizukuCommandResult("fixture", 0)
        extensions += PluginSystemHostApi(app, javax.inject.Provider { gateway }, mockk(), mockk(), shizuku)
        val native = policy.evaluate("Shizuku", args, session.sessionId, source.execution)
        assertEquals(Verdict.ASK, native.verdict)
        val nativeKey = requireNotNull(native.sessionGrant)
        grants.allow(session.sessionId, nativeKey)
        assertEquals(Verdict.ALLOW, policy.evaluate("Shizuku", args, session.sessionId, source.execution).verdict)

        val first = async { error { gateway.call(source, "host.shizuku.exec", args) } }
        val rejected = visibleApproval()
        assertExactSessionChoice(rejected, run = false)
        approvals.resolve(rejected.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { first.await() })
        coVerify(exactly = 0) { shizuku.runPluginCommandUnbounded(any(), any(), any()) }
        coVerify(exactly = 1) { policy.evaluate("Shizuku", args, null, source.execution) }
        coVerify(exactly = 0) { policy.evaluate("Shizuku", args, null, null) }
        coVerify(exactly = 2) { policy.evaluate("Shizuku", args, session.sessionId, any()) }

        grants.revokeSession(session.sessionId)
        val accepted = async { gateway.call(source, "host.shizuku.exec", args) }
        val next = visibleApproval()
        assertNotEquals(rejected.id, next.id)
        assertExactSessionChoice(next, run = false)
        approvals.resolve(next.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive("fixture"), withTimeout(5000) { accepted.await() }.jsonObject["output"])
        assertEquals(JsonPrimitive("fixture"), withTimeout(5000) { gateway.call(source, "host.shizuku.exec", args) }.jsonObject["output"])
        assertFalse(grants.isAllowed(session.sessionId, nativeKey))
        assertEquals(Verdict.ASK, policy.evaluate("Shizuku", args, session.sessionId, source.execution).verdict)
        coVerify(exactly = 1) { grants.allow(any(), any()) }
        coVerify(exactly = 0) { operationGrants.remember(any(), any(), any()) }

        rules.set(listOf(PermissionRule.fromCompact("Shizuku", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", withTimeout(5000) { error { gateway.call(source, "host.shizuku.exec", args) } })
        rules.set(emptyList())
        val whileWaiting = async { error { gateway.call(source, "host.shizuku.exec", buildJsonObject {
            put("command", "touch /sys/other-fixture"); put("timeout", 3)
        }) } }
        val stale = visibleApproval()
        assertExactSessionChoice(stale, run = false)
        every { shizuku.accessSnapshot() } returns ShizukuIdentity(2000, "replacement-shell-connection")
        approvals.resolve(stale.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals("CONTEXT_CHANGED", withTimeout(5000) { whileWaiting.await() })
        val replacement = async { error { gateway.call(source, "host.shizuku.exec", args) } }
        val replacementTicket = visibleApproval()
        assertNotEquals(stale.id, replacementTicket.id)
        assertExactSessionChoice(replacementTicket, run = false)
        approvals.resolve(replacementTicket.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", withTimeout(5000) { replacement.await() })
        every { shizuku.accessSnapshot() } returns ShizukuIdentity(0, identity.connectionId)
        assertEquals("SHIZUKU_NOT_READY", error { gateway.call(source, "host.shizuku.exec", args) })
        assertEquals("TOOL_NOT_ALLOWED", error { gateway.call(source, "host.tools.execute", buildJsonObject { put("name", "Shizuku"); put("arguments", args) }) })
        assertNull(approvals.pending.value)
        coVerify(exactly = 2) { shizuku.runPluginCommandUnbounded(any(), any(), any()) }
        source.close()
    }

    @Test fun legacyChatSessionAndPersistentGrantsCannotApproveNativeAskOrProtectedTools() = runBlocking<Unit> {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val source = chatContext()
        val reviewed = nativeAsk(source)
        operationGrants.remember(source, "Bash", shellArgs)
        assertTrue(operationGrants.isAllowed(source, "Bash", shellArgs))
        val scope = requireNotNull(source.sessionApprovalScope("Bash", shellArgs, reviewed))
        val legacy = async(start = CoroutineStart.UNDISPATCHED) {
            approvals.awaitApproval(capture.id, "Sample", PluginApprovalOperation.EXECUTE_COMMAND,
                "Legacy plugin operation", source.changes, source::checkCurrent,
                canAlwaysAllow = true, sourceIdentity = source.sourceIdentity, sessionScope = scope)
        }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ALWAYS_SESSION)
        assertTrue(legacy.await())
        try {
            val call = async { error { gateway.call(source, "host.bash", shellArgs) } }
            val native = visibleApproval()
            assertEquals(capture.id, native.pluginId)
            assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, native.operation)
            assertExactSessionChoice(native, run = false)
            assertFalse(call.isCompleted)
            coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
            approvals.resolve(native.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", call.await())
            for (tool in listOf("Root", "Shizuku", "submitPlan")) {
                assertEquals(tool, "TOOL_NOT_ALLOWED", error { gateway.call(source, "host.tools.execute", buildJsonObject { put("name", tool) }) })
            }
            assertNull(approvals.pending.value)
            coVerify(exactly = 1) { policy.evaluate("Bash", shellArgs, null, source.execution) }
            coVerify(exactly = 0) { policy.evaluate("Bash", shellArgs, session.sessionId, any()) }
            coVerify(exactly = 0) { grants.isAllowed(any(), any()) }
            coVerify(exactly = 1) { operationGrants.isAllowed(source, "Bash", shellArgs) }
            coVerify(exactly = 1) { operationGrants.remember(source, "Bash", shellArgs) }
            coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        } finally { source.close() }
    }

    @Test fun runtimeOwnerIsBoundToPluginSourceRatherThanRandomInvocationOrChat() = runBlocking<Unit> {
        val first = gateway.captureContext(capture, session.sessionId, session.projectRoot, session)
        val second = gateway.captureContext(capture, session.sessionId, session.projectRoot, session)
        assertNotEquals(first.invocationId, second.invocationId)
        assertEquals(first.runtimeOwner, second.runtimeOwner)
        assertEquals(com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN, first.runtimeOwner?.kind)
        val authority = first.runtimeContext()
        assertSame(first.sourceIdentity, authority.sourceIdentity)
        assertNotSame(first.sourceIdentity, authority.authorityIdentity)
        val guarded = authority.guarded(first::checkCurrent).withBackgroundAuthority(Any()).withIdleCallbacks()
        assertEquals(first.runtimeOwner, guarded.runtimeOwner)
        assertSame(first.sourceIdentity, guarded.sourceIdentity)
    }

    @Test fun retainingAndChildContextsPreserveSourceOwnershipWithoutSharingInvocationLifetime() = runBlocking<Unit> {
        val original = gateway.captureContext(capture)
        val retained = original.retainSource()
        val child = original.child()
        assertNotEquals(original.invocationId, retained.invocationId)
        assertNotEquals(original.contextKey, retained.contextKey)
        assertNotEquals(original.contextKey, child.contextKey)
        assertSame(original.sourceIdentity, retained.sourceIdentity)
        assertSame(original.runtimeContext().authorityIdentity, retained.runtimeContext().authorityIdentity)
        assertEquals(original.runtimeOwner, child.runtimeContext().runtimeOwner)
        original.close()
        try { child.checkCurrent(); fail("Expected parent invocation closure") } catch (_: CancellationException) { }
        retained.checkCurrent()
        manager.disable(capture.id)
        assertTrue(runCatching { retained.checkCurrent() }.exceptionOrNull() is com.aicode.feature.plugin.domain.PluginCaptureException)
    }

    @Test fun contentAndActivationChangesReplaceRuntimeOwnerAndInvalidateOldSource() = runBlocking<Unit> {
        val original = gateway.captureContext(capture)
        val oldOwner = original.runtimeOwner
        val manifest = PluginCoreFixtures.manifest(runtime = """{"type":"python","entry":"module.py"}""", version = "2.0.0")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("module.py" to "value = 2".toByteArray())))
        val updated = PluginCoreFixtures.activate(manager)
        val replacement = gateway.captureContext(updated)
        assertNotEquals(capture.contentHash, updated.contentHash)
        assertNotEquals(oldOwner, replacement.runtimeOwner)
        assertTrue(runCatching { original.checkCurrent() }.exceptionOrNull() is com.aicode.feature.plugin.domain.PluginCaptureException)
        replacement.checkCurrent()
    }

    @Test fun runtimeContextCannotBeCreatedWithoutAnExplicitOwnerAndSource() = runBlocking<Unit> {
        val root = manager.dataDirectory(capture.id)
        val missingOwner = PluginInvocationContext(capture, null, "", null, root, kotlinx.coroutines.flow.emptyFlow(), sourceIdentity = "source") {}
        assertEquals("CONTEXT_REQUIRED", error { missingOwner.runtimeContext() })
        val missingSource = PluginInvocationContext(capture, null, "", null, root, kotlinx.coroutines.flow.emptyFlow(),
            runtimeOwner = com.aicode.feature.agent.domain.container.runtime.RuntimeOwner(
                com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN, "missing-source")) {}
        assertEquals("CONTEXT_REQUIRED", error { missingSource.runtimeContext() })
    }

    @Test fun revokedOverlayBackgroundAndItsChildrenCannotReviveWhenANewActivationGetsDefaultAuthority() = runBlocking<Unit> {
        val manifest = PluginCoreFixtures.manifest(contributions = """"overlay":{"purpose":"Show a surface","surfaces":[{"id":"ball","page":"ball.html"}]}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("ball.html" to "<html>Overlay</html>".toByteArray())))
        val overlay = PluginCoreFixtures.activate(manager)
        assertTrue(capabilities.checkGranted(overlay, PluginCapability.OVERLAY))
        assertNull(capabilities.prepareGrant(overlay, PluginCapability.OVERLAY))
        val previousToken = capabilities.grants.value.values.single().token
        val background = gateway.captureBackgroundContext(overlay, PluginCapability.OVERLAY, previousToken)
        val child = background.child()
        val retained = background.retainSource()
        try {
            assertTrue(background.background)
            assertFalse(background.allowIdleCallbacks)
            assertNull(background.execution)
            for (tool in listOf("Root", "Shizuku", "Bash", "terminal") + DeviceToolsCatalog.names) assertFalse(background.allowsTool(tool))
            assertEquals("PARAM_INVALID", error { gateway.captureBackgroundContext(overlay, PluginCapability.AUTOSTART, previousToken) })
            assertEquals(PluginOperationResult.Success, capabilities.revoke(overlay.id, PluginCapability.OVERLAY))
            assertFalse(capabilities.checkGranted(overlay, PluginCapability.OVERLAY))
            assertNull(capabilities.prepareGrant(overlay, PluginCapability.OVERLAY))
            val rejected = capabilities.confirmGrant(previousToken) as PluginOperationResult.Failure
            assertEquals(listOf(PluginErrorCode.TRUST_REQUIRED), rejected.errors.map { it.code })
            assertFalse(capabilities.checkGranted(overlay, PluginCapability.OVERLAY))
            assertTrue(capabilities.grants.value.isEmpty())
            for (old in listOf(background, child, retained)) {
                assertTrue(runCatching { old.checkCurrent() }.exceptionOrNull() is CancellationException)
            }
            assertEquals("CAPABILITY_REQUIRED", error {
                gateway.captureBackgroundContext(overlay, PluginCapability.OVERLAY, previousToken)
            })
            manager.disable(overlay.id)
            val reactivated = PluginCoreFixtures.activate(manager)
            assertNotEquals(overlay.activationEpoch, reactivated.activationEpoch)
            assertTrue(capabilities.checkGranted(reactivated, PluginCapability.OVERLAY))
            val currentToken = capabilities.grants.value.values.single().token
            assertNotEquals(previousToken, currentToken)
            for (old in listOf(background, child, retained)) {
                assertTrue(runCatching { old.checkCurrent() }.exceptionOrNull() is com.aicode.feature.plugin.domain.PluginCaptureException)
            }
            assertTrue(runCatching { gateway.captureBackgroundContext(reactivated, PluginCapability.OVERLAY, previousToken) }.exceptionOrNull() is CancellationException)
            val current = gateway.captureBackgroundContext(reactivated, PluginCapability.OVERLAY, currentToken)
            try {
                current.checkCurrent()
                assertNotEquals(background.runtimeOwner, current.runtimeOwner)
            } finally { current.close() }
        } finally { background.close(); child.close(); retained.close() }
    }

    @Test fun workspaceLessBackgroundCannotAcquireAChrootRuntimeThroughDefaultProfile() = runBlocking<Unit> {
        var starts = 0
        val processFactory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE.copy(
                localRuntime = com.aicode.feature.agent.domain.container.LocalContainerRuntime.CHROOT)
            override fun containerPath(file: File) = file.path
            override suspend fun start(launch: PluginLocalLaunch): Process { starts++; throw AssertionError("Unexpected launch") }
        }
        val ownedRuntime = PluginRuntimeManager(manager, processFactory)
        val background = gateway.captureBackgroundContext(capture)
        try {
            try {
                ownedRuntime.invoke(capture, requireNotNull(capture.content.runtime), "report", empty,
                    background.runtimeContext(), { _, _ -> empty })
                fail("Expected missing workspace runtime capture")
            } catch (failure: PluginProcessException) { assertEquals("PLUGIN_CONTEXT_REQUIRED", failure.code) }
            assertEquals(0, starts)
        } finally { background.close(); ownedRuntime.close(); withTimeout(5_000) { ownedRuntime.awaitClosed() } }
    }

    @Test fun registeredToolIsBoundToOfferedInstanceAcrossDisableAndReenable() = runBlocking<Unit> {
        coroutineScope {
            val observer = launch(start = CoroutineStart.UNDISPATCHED) { publication.observe() }
            suspend fun until(test: () -> Boolean) = withTimeout(5000) { while (!test()) yield() }
            try {
                until { registry.hasTool(name) }
                val old = requireNotNull(registry.getTool(name)); assertSame(old, registry.forInvocation(name, listOf(old)))
                manager.disable(capture.id); until { !registry.hasTool(name) }
                PluginCoreFixtures.activate(manager); until { registry.hasTool(name) }
                val current = requireNotNull(registry.getTool(name))
                assertNotSame(old, current); assertNull(registry.forInvocation(name, listOf(old)))
                assertFalse(registry.registerIfVacant(old)); registry.unregisterOwned(old)
                assertSame(current, registry.forInvocation(name, listOf(current)))
                assertEquals("STALE_CAPTURE", (old.executeWithContext(payload, session) as ToolResult.Error).code)
            } finally { observer.cancelAndJoin() }
        }
        assertFalse(registry.hasTool(name))
    }
}
