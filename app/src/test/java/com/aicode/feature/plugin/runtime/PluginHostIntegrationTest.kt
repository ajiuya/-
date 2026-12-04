package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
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
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.forInvocation
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginOperationGrantRepository
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileBackendRouting
import com.aicode.feature.workspace.domain.LocalFolderGrantRepository
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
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
    private val workspaces = mockk<WorkspaceRepository>()
    private val registry = ToolRegistry()
    private val approvals = PluginApprovalCoordinator()
    private val rules = AtomicReference(emptyList<PermissionRule>())
    private val grants = mockk<SessionPermissionGrantRepository>()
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
            WorkspaceExecutionContext(modes.currentMode(), "work", mockk(), execution.localMapping, null,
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
        val policy = ToolPermissionPolicyEngine(repo, grants, app, mockk(), mockk())
        capabilities = PluginCapabilityRepository(File(temporary.root, "capabilities.enc"), manager, { it }, { it })
        gateway = PluginHostGateway(app, manager, workspaces, contexts, modes, settings, ssh, folders,
            PluginFileBridge(FileBackendRouting()), commands, policy, registry, approvals,
            capabilities,
            PluginOperationGrantRepository(File(temporary.root, "operations.enc"), { "AICODEENC1:$it" }, { it.removePrefix("AICODEENC1:") }), extensions)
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
    private suspend fun chatApproval() = withTimeout(5000) { chatApprovals.pendingRequest.filterNotNull().first() }
    private val shellArgs = buildJsonObject { put("command", "pwd"); put("timeout", 3) }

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
        for (tool in listOf("Root", "Shizuku", "submitPlan", "task", "terminal", name)) {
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
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun commandRequiresNativeOnceDespitePolicyAllowAndUsesFrozenBackend() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val result = async { gateway.call(source, "host.bash", shellArgs) }
        val request = visibleApproval()
        assertEquals(capture.id, request.pluginId)
        assertTrue(request.details.contains("/work")); assertTrue(request.details.contains("pwd"))
        approvals.resolve("wrong-ticket", true)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        approvals.resolve(request.id, true)
        val value = result.await().jsonObject
        assertEquals(JsonPrimitive(0), value["exitCode"])
        assertEquals(JsonPrimitive("/work"), value["output"])
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun commandReturnsCompleteLongUtf8TextAndItsNonzeroExitAfterApproval() = runBlocking<Unit> {
        val output = "前".repeat(70_000) + "middle-marker\r\n" + "尾".repeat(30_000) + "without-final-newline"
        coEvery { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) } returns CommandResult(output, 7)
        val source = gateway.captureContext(capture)
        val call = async { gateway.call(source, "host.bash", shellArgs) }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)

        val value = call.await().jsonObject

        assertEquals(JsonPrimitive(output), value["output"])
        assertEquals(JsonPrimitive(7), value["exitCode"])
        assertEquals(JsonPrimitive(false), value["truncated"])
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) }
        coVerify(exactly = 0) { commands.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun commandHardLimitRejectsPartialOutputWithoutRetryingAnotherEnginePath() = runBlocking<Unit> {
        coEvery { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) } returns CommandResult("partial", 0, outputTruncated = true)
        val call = async { error { gateway.call(gateway.captureContext(capture), "host.bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)

        assertEquals("OUTPUT_TOO_LARGE", call.await())
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3_000) }
        coVerify(exactly = 0) { commands.runCommandSyncWithExit(any(), any(), any()) }
    }

    @Test fun uninitializedProotBashFailsBeforeExecutingOrInstallingAnything() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Container needs initialization"
        every { commands.isContainerInstalled() } returns false
        val source = gateway.captureContext(capture)
        val call = async { runCatching { gateway.call(source, "host.bash", shellArgs) }.exceptionOrNull() }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        val failure = call.await() as PluginHostException
        assertEquals("CONTAINER_NOT_INITIALIZED", failure.code)
        assertEquals(app.getString(com.aicode.R.string.common_container_not_initialized), failure.message)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun missingRootfsDuringExecutionAlsoKeepsItsTypedHostCode() = runBlocking<Unit> {
        coEvery { commands.runCommandSyncUnbounded(any(), any(), any()) } throws ContainerNotInitializedException()
        val call = async { error { gateway.call(gateway.captureContext(capture), "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        assertEquals("CONTAINER_NOT_INITIALIZED", call.await())
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun runtimeUnavailableWithInstalledRootfsKeepsTheExistingErrorCode() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Runtime is unavailable"
        every { commands.isContainerInstalled() } returns true
        val call = async { error { gateway.call(gateway.captureContext(capture), "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        assertEquals("RUNTIME_UNAVAILABLE", call.await())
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
            val call = async { error { gateway.call(source, "bash", shellArgs) } }
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
            assertEquals("RUNTIME_UNAVAILABLE", call.await())
        }
        io.mockk.verify(exactly = 0) { commands.isContainerInstalled() }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
        coVerify(exactly = 0) { commands.ensureInstalled() }
    }

    @Test fun commandCancellationAndNetworkFailureRemainDistinctFromInitialization() = runBlocking<Unit> {
        for (failure in listOf(CancellationException("Source changed or Root closed"), java.io.IOException("SSH disconnected"))) {
            coEvery { commands.runCommandSyncUnbounded(any(), any(), any()) } throws failure
            val call = async { runCatching { gateway.call(gateway.captureContext(capture), "bash", shellArgs) }.exceptionOrNull() }
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
            val actual = requireNotNull(call.await())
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
        val call = async { runCatching { gateway.call(source, "bash", shellArgs) }.exceptionOrNull() }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        assertTrue(call.await() is CancellationException)
        io.mockk.verify(exactly = 0) { commands.isContainerInstalled() }
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun missingContainerCodeSurvivesGatewayReverseHostAndPluginToolResult() = runBlocking<Unit> {
        every { commands.notReadyHint() } returns "Container needs initialization"
        every { commands.isContainerInstalled() } returns false
        val call = async { tool().executeWithContext(payload, session) }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        val process = withTimeout(5000) { factory.started.receive() }
        val rpc = process.message()
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "nested-bash"); put("method", "host.bash"); put("params", shellArgs) })
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
        val error = process.message().getValue("error").jsonObject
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
            val call = async { actualTool.executeWithContext(payload, session) }
            assertNull(approvals.pending.value)
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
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
                val call = async { actualTool.executeWithContext(payload, session) }
                approvals.resolve(visibleApproval().id, PluginApprovalChoice.ONCE)
                val result = call.await() as ToolResult.Error
                assertEquals(expected, result.code)
                val resource = if (expected == "CONTAINER_NOT_INITIALIZED") com.aicode.R.string.common_container_not_initialized
                    else com.aicode.R.string.plugin_error_runtime
                assertEquals(app.getString(resource), result.message)
                assertTrue(failedFactory.launches.isEmpty())
                assertTrue(failedFactory.processes.isEmpty())
            } finally { failedRuntime.close(); withTimeout(5_000) { failedRuntime.awaitClosed() } }
        }
    }

    @Test fun sessionFileApprovalIncludesActualTextBinaryAndAppendContents() = runBlocking<Unit> {
        val source = gateway.captureContext(capture, "chat-A")
        for (method in listOf("fs.write", "fs.append", "fs.writeBinary")) {
            val path = "${method.substringAfter('.')}.txt"
            val file = File(manager.dataDirectory(capture.id), path).apply { writeText("start") }
            fun params(content: String) = buildJsonObject {
                put("path", "data://$path")
                if (method == "fs.writeBinary") put("base64", java.util.Base64.getEncoder().encodeToString(content.toByteArray()))
                else put("content", content)
            }
            val first = async { gateway.call(source, method, params("alpha")) }
            val request = visibleApproval()
            assertFalse(request.details.contains("alpha"))
            approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
            first.await()
            withTimeout(5000) { gateway.call(source, method, params("alpha")) }
            val before = file.readBytes()
            val changed = async { error { gateway.call(source, method, params("bravo")) } }
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", changed.await())
            assertArrayEquals(before, file.readBytes())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun clipboardSessionApprovalNeverMatchesDifferentTextWithTheSameLength() = runBlocking<Unit> {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val api = PluginSystemHostApi(app, javax.inject.Provider { gateway }, mockk(), mockk(), mockk())
            val source = gateway.captureContext(capture, "chat-A")
            fun params(text: String) = buildJsonObject { put("text", text) }
            val first = async { api.call(source, "clipboard.write", params("alpha")) }
            val request = visibleApproval()
            assertFalse(request.details.contains("alpha"))
            approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
            first.await()
            withTimeout(5000) { api.call(source, "clipboard.write", params("alpha")) }
            val changed = async { error { api.call(source, "clipboard.write", params("bravo")) } }
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", changed.await())
            assertEquals("alpha", app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString())
        } finally { Dispatchers.resetMain() }
    }

    @Test fun httpSessionApprovalIncludesBodyAndHeaderValuesWithoutDisplayingThem() = runBlocking<Unit> {
        val http = spyk(PluginHttpService(okhttp3.OkHttpClient()))
        coEvery { http.execute(any(), any()) } returns buildJsonObject { put("status", 200) }
        val api = PluginSystemHostApi(app, javax.inject.Provider { gateway }, mockk(), http, mockk())
        val source = gateway.captureContext(capture, "chat-A")
        fun params(body: String = "alpha", token: String = "token-a") = buildJsonObject {
            put("url", "https://example.com/test"); put("method", "POST"); put("body", body)
            put("headers", buildJsonObject { put("Authorization", token) })
        }
        val first = async { api.call(source, "http.request", params()) }
        val request = visibleApproval()
        assertFalse(request.details.contains("alpha")); assertFalse(request.details.contains("token-a"))
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        first.await()
        withTimeout(5000) { api.call(source, "http.request", params()) }
        for (changedParams in listOf(params(body = "bravo"), params(token = "token-b"))) {
            val changed = async { error { api.call(source, "http.request", changedParams) } }
            approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", changed.await())
        }
        coVerify(exactly = 2) { http.execute(any(), any()) }
    }

    @Test fun nativeSessionChoiceReusesSameChatSourceButNeverAnotherChat() = runBlocking<Unit> {
        val source = gateway.captureContext(capture, "chat-A")
        val first = async { gateway.call(source, "bash", shellArgs) }
        val approval = visibleApproval()
        assertTrue(approval.canAllowSession)
        assertFalse(approval.pluginRunSession)
        approvals.resolve(approval.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive(0), first.await().jsonObject["exitCode"])
        val same = withTimeout(5000) { gateway.call(gateway.captureContext(capture, "chat-A"), "bash", shellArgs) }
        assertEquals(JsonPrimitive(0), same.jsonObject["exitCode"])
        assertNull(approvals.pending.value)
        val other = async { error { gateway.call(gateway.captureContext(capture, "chat-B"), "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", other.await())
        coVerify(exactly = 2) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun nativeRunChoiceIsSharedByChildrenButNotByAnotherInvocation() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val first = async { gateway.call(source, "bash", shellArgs) }
        val approval = visibleApproval()
        assertTrue(approval.canAllowSession)
        assertTrue(approval.pluginRunSession)
        approvals.resolve(approval.id, PluginApprovalChoice.ALWAYS_SESSION)
        first.await()
        withTimeout(5000) { gateway.call(source.child(), "bash", shellArgs) }
        assertNull(approvals.pending.value)
        val nextRun = async { error { gateway.call(gateway.captureContext(capture), "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", nextRun.await())
        coVerify(exactly = 2) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun rememberedPluginSessionStillChecksDenyAndChangedSource() = runBlocking<Unit> {
        val source = gateway.captureContext(capture, "chat-A")
        val first = async { gateway.call(source, "bash", shellArgs) }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.ALWAYS_SESSION)
        first.await()
        rules.set(listOf(PermissionRule.fromCompact("Bash(pwd)", PermissionDecision.DENY)))
        assertEquals("SYSTEM_DENIED", error { gateway.call(source, "bash", shellArgs) })
        assertNull(approvals.pending.value)
        rules.set(emptyList())
        selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL))
        val changed = async { error { gateway.call(gateway.captureContext(capture, "chat-A"), "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", changed.await())
        coVerify(exactly = 1) { commands.runCommandSyncUnbounded("pwd", "/work", 3000) }
    }

    @Test fun denyArrivingBeforeSessionChoicePreventsRememberingIt() = runBlocking<Unit> {
        val source = gateway.captureContext(capture, "chat-A")
        val first = async { error { gateway.call(source, "bash", shellArgs) } }
        val request = visibleApproval()
        rules.set(listOf(PermissionRule.fromCompact("Bash", PermissionDecision.DENY)))
        approvals.resolve(request.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals("SYSTEM_DENIED", first.await())
        rules.set(emptyList())
        val retry = async { error { gateway.call(source, "bash", shellArgs) } }
        approvals.resolve(visibleApproval().id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", retry.await())
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun nativePermissionApiHasSessionChoiceWithoutResolvingQuestionsOrPlans() = runBlocking<Unit> {
        val api = PluginNativePermissionApi(javax.inject.Provider { gateway }, approvals)
        val source = gateway.captureContext(capture, "chat-A")
        fun params(kind: String, sessionId: String = "chat-A") = buildJsonObject {
            put("requestId", "plugin-request"); put("sessionId", sessionId)
            put("title", "Permission"); put("description", "Exact operation")
            put("operation", buildJsonObject { put("kind", kind); put("target", "sample") })
        }
        val first = async { api.call(source, "permissions.request", params("sampleOperation")) }
        val approval = visibleApproval()
        assertTrue(approval.canAllowSession)
        approvals.resolve(approval.id, PluginApprovalChoice.ALWAYS_SESSION)
        assertEquals(JsonPrimitive("allow"), first.await().jsonObject["decision"])
        assertEquals(JsonPrimitive("allow"), withTimeout(5000) {
            api.call(source, "permissions.request", params("sampleOperation"))
        }.jsonObject["decision"])
        assertNull(approvals.pending.value)
        for (kind in listOf("Root", "Shizuku", "submitPlan", "planMode", "askUserQuestion")) {
            assertEquals("SYSTEM_PROTECTED", error { api.call(source, "permissions.request", params(kind)) })
        }
        assertEquals("CONTEXT_CHANGED", error { api.call(source, "permissions.request", params("sampleOperation", "chat-B")) })
    }

    @Test fun ruleChangedWhileApprovalVisibleDeniesEvenAfterAllowClick() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val result = async { error { gateway.call(source, "bash", shellArgs) } }
        val request = visibleApproval()
        rules.set(listOf(PermissionRule.fromCompact("Bash", PermissionDecision.DENY)))
        approvals.resolve(request.id, true)
        assertEquals("SYSTEM_DENIED", result.await())
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test fun workspaceRoundTripRevokesQueuedApprovalAndCannotReuseIt() = runBlocking<Unit> {
        val source = gateway.captureContext(capture)
        val result = async { try { gateway.call(source, "bash", shellArgs); false } catch (_: CancellationException) { true } }
        val request = visibleApproval()
        selection.value = WorkspaceRepository.Selection(null)
        selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL))
        approvals.resolve(request.id, true)
        assertTrue(withTimeout(5000) { result.await() })
        assertNull(approvals.pending.value)
        coVerify(exactly = 0) { commands.runCommandSyncUnbounded(any(), any(), any()) }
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
        val source = gateway.captureContext(capture)
        val listed = gateway.call(source, "tools.list", buildJsonObject { put("includeSchema", true) }).jsonObject.getValue("tools").jsonArray
        assertEquals(JsonPrimitive("webfetch"), listed.single().jsonObject["name"])
        assertNotNull(listed.single().jsonObject["inputSchema"])
        val result = async { error { gateway.call(source, "tools.execute", buildJsonObject { put("name", "webfetch") }) } }
        approvals.resolve(visibleApproval().id, false)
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

    @Test fun modelToolApprovalIsOneShotAndCannotUseSessionGrant() = runBlocking<Unit> {
        val tool = tool()
        val call = async { tool.executeWithContext(payload, session) }
        val request = visibleApproval()
        assertTrue(request.details.contains(requireNotNull(session.sessionId)))
        assertTrue(request.canAlwaysAllow)
        chatApprovals.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertFalse(call.isCompleted)
        approvals.resolve(request.id, PluginApprovalChoice.REJECT)
        assertEquals("USER_REJECTED", (call.await() as ToolResult.Error).code)
        assertTrue(factory.launches.isEmpty())
    }

    @Test fun modelInvocationAndReverseCommandUseDistinctNativeDecisions() = runBlocking<Unit> {
        val call = async { tool().executeWithContext(payload, session) }
        val permission = visibleApproval()
        assertTrue(factory.launches.isEmpty()); approvals.resolve(permission.id, PluginApprovalChoice.ONCE)
        val process = withTimeout(5000) { factory.started.receive() }
        val rpc = process.message()
        assertEquals(JsonPrimitive("tool.invoke"), rpc["method"])
        assertEquals(payload, rpc.getValue("params").jsonObject["args"])
        process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "child"); put("method", "host.bash"); put("params", shellArgs) })
        val nested = visibleApproval(); assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, nested.operation)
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

    @Test fun chatSessionGrantsCannotApprovePluginOperationsOrProtectedTools() = runBlocking<Unit> {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val source = gateway.captureContext(capture, "chat-A")
        try {
            val call = async { error { gateway.call(source, "host.bash", shellArgs) } }
            val native = visibleApproval()
            assertEquals(capture.id, native.pluginId)
            assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, native.operation)
            approvals.resolve(native.id, PluginApprovalChoice.REJECT)
            assertEquals("USER_REJECTED", call.await())
            for (tool in listOf("Root", "Shizuku", "submitPlan")) {
                assertEquals(tool, "TOOL_NOT_ALLOWED", error { gateway.call(source, "host.tools.execute", buildJsonObject { put("name", tool) }) })
            }
            assertNull(approvals.pending.value)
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

    @Test fun overlayBackgroundAndItsChildrenCannotReviveAfterFastRegrant() = runBlocking<Unit> {
        val manifest = PluginCoreFixtures.manifest(contributions = """"overlay":{"purpose":"Show a surface","surfaces":[{"id":"ball","page":"ball.html"}]}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("ball.html" to "<html>Overlay</html>".toByteArray())))
        val overlay = PluginCoreFixtures.activate(manager)
        suspend fun grant(): String {
            val challenge = requireNotNull(capabilities.prepareGrant(overlay, PluginCapability.OVERLAY))
            assertEquals(PluginOperationResult.Success, capabilities.confirmGrant(challenge.nativeToken))
            return capabilities.grants.value.values.single().token
        }
        val previousToken = grant()
        val background = gateway.captureBackgroundContext(overlay, PluginCapability.OVERLAY, previousToken)
        val child = background.child()
        val retained = background.retainSource()
        try {
            assertTrue(background.background)
            assertFalse(background.allowIdleCallbacks)
            assertNull(background.execution)
            for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) assertFalse(background.allowsTool(tool))
            assertEquals("PARAM_INVALID", error { gateway.captureBackgroundContext(overlay, PluginCapability.AUTOSTART, previousToken) })
            assertEquals(PluginOperationResult.Success, capabilities.revoke(overlay.id, PluginCapability.OVERLAY))
            val currentToken = grant()
            assertNotEquals(previousToken, currentToken)
            for (old in listOf(background, child, retained)) {
                assertTrue(runCatching { old.checkCurrent() }.exceptionOrNull() is CancellationException)
            }
            assertTrue(runCatching { gateway.captureBackgroundContext(overlay, PluginCapability.OVERLAY, previousToken) }.exceptionOrNull() is CancellationException)
            val current = gateway.captureBackgroundContext(overlay, PluginCapability.OVERLAY, currentToken)
            try { current.checkCurrent() } finally { current.close() }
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
