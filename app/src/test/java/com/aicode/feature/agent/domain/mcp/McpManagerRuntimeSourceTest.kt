package com.aicode.feature.agent.domain.mcp

import android.app.Application
import com.aicode.core.watch.FileChangeHub
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ProjectAicodeRoot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class McpManagerRuntimeSourceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val instance = ChrootInstance("instance", 1, 2, 3)
    private val profile = ContainerProfile.BUILTIN_ALPINE.copy(id = "phone", localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
    private val entries = MutableStateFlow(listOf(McpServerEntry(McpServerConfig("server", command = "node"), McpScope.GLOBAL, 1L, "global")))
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL)))
    private val owners = CopyOnWriteArrayList<RuntimeOwner>()
    private val sourceChecks = CopyOnWriteArrayList<() -> Unit>()
    private var authorized = true
    private var connects = 0
    private var beforeEntriesReturn: () -> Unit = {}
    private val config = mockk<McpConfigRepository>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val settings = mockk<ContainerSettingsRepository>()
    private val engine = mockk<LinuxContainerEngine>()
    private val commands = mockk<LocalRuntimeCommands>()
    private val backends = LocalServiceBackendFixture()
    private val tools = ToolRegistry()
    private lateinit var snapshot: ContainerProfileSnapshot
    private val capturePaths = CopyOnWriteArrayList<String>()
    private val localDirectories = CopyOnWriteArrayList<Pair<String, String>>()
    private lateinit var manager: McpManager

    @Before fun setup() {
        mockkConstructor(McpClient::class)
        coEvery { anyConstructed<McpClient>().connect() } answers { connects++; 1 }
        every { anyConstructed<McpClient>().tools } returns emptyList()
        every { anyConstructed<McpClient>().close() } returns Unit
        entries.value = entries.value.map { it.copy(workspacePath = selection.value.workspace?.path, workspaceSelectionId = selection.value.id) }
        coEvery { config.getEffectiveEntries() } answers {
            val captured = entries.value
            beforeEntriesReturn()
            captured
        }
        every { config.effectiveEntriesFlow } returns entries
        every { config.externalChanges } returns MutableSharedFlow<Unit>()
        every { config.serialize(any()) } answers { firstArg<List<McpServerConfig>>().toString() }
        every { config.checkEntryCurrent(any()) } answers {
            if (firstArg<McpServerEntry>() !in entries.value) throw CancellationException("Config source changed")
        }
        every { workspaces.selection } returns selection
        every { workspaces.current } returns MutableStateFlow(selection.value.workspace)
        every { workspaces.localMcpWorkspace(any()) } answers {
            val source = firstArg<String>()
            val directory = File(temporary.root, "phone-mcp/$source").apply { mkdirs() }.absolutePath
            localDirectories += source to directory
            directory
        }
        snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 2L, 3L, Any())
        coEvery { settings.captureProfileSnapshot() } answers { snapshot }
        coEvery { settings.captureRuntimeProfileSnapshot(any()) } coAnswers { callOriginal() }
        every { settings.checkProfileSnapshot(any()) } answers {
            if (firstArg<ContainerProfileSnapshot>() !== snapshot) throw CancellationException("Profile changed")
        }
        every { settings.activeProfileIdFlow } returns MutableStateFlow(profile.id)
        every { settings.activeProfileSelectionRevisions } returns MutableStateFlow(2L)
        every { settings.profileConfigurationRevisions } returns MutableStateFlow(3L)
        every { engine.notReadyHintFor(any()) } returns null
        coEvery { commands.capture(any(), any(), any(), any(), any(), any()) } answers {
            val owner = arg<RuntimeOwner>(3)
            val check = arg<() -> Unit>(5)
            check()
            owners += owner
            sourceChecks += check
            capturePaths += arg<String>(2)
            if (!authorized) throw LocalRuntimeAuthorizationRequired()
            LocalRuntimeCapture(owner, firstArg<ContainerProfile>().id, arg<Long>(1), instance, arg<String>(2), "/root", "digest", Any(), check)
        }
        val plugins = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "registry/state.json"))
        manager = McpManager(config, tools, mockk(), engine, workspaces, settings, mockk(), plugins, commands, backends.registry)
    }

    private val managerJob: Job
        get() = (McpManager::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(manager) as CoroutineScope)
            .coroutineContext.job

    private val backendRevisionSubscribers
        get() = (ExecutionBackendRegistry::class.java.getDeclaredField("mutableSelectionRevision").apply { isAccessible = true }
            .get(backends.registry) as MutableStateFlow<*>).subscriptionCount

    @After fun cleanup() = runBlocking<Unit> {
        try {
            if (::manager.isInitialized) withTimeout(5_000) { managerJob.cancelAndJoin() }
            selection.value = WorkspaceRepository.Selection(null)
        } finally {
            unmockkConstructor(McpClient::class)
        }
    }

    private fun tool(server: String) = tools.getTool(McpTool.buildNamespacedName(server, "inspect"))

    @Test fun projectAdditionRetiresTheOldGlobalToolsUntilTargetedReloadRecapturesOnlyPreviouslyConnectedStdio() = runBlocking<Unit> {
        val installer = mockk<ContainerInstaller>()
        val roots = mockk<ProjectAicodeRoot>()
        val hub = mockk<FileChangeHub>()
        every { installer.aicodeDir } returns temporary.newFolder("global")
        every { roots.forPath(any()) } returns temporary.newFolder("project")
        every { workspaces.currentPath() } returns "/work"
        every { hub.watchAicode() } returns emptyFlow()
        every { hub.watchWorkspace(any()) } returns emptyFlow()
        val repository = McpConfigRepository(installer, workspaces, roots, hub)
        coEvery { config.getEffectiveEntries() } coAnswers { repository.getEffectiveEntries() }
        every { config.effectiveEntriesFlow } returns repository.effectiveEntriesFlow
        every { config.checkEntryCurrent(any()) } answers { repository.checkEntryCurrent(firstArg()) }
        every { anyConstructed<McpClient>().tools } returns listOf(McpToolDescriptor("inspect"))
        repository.setGlobalServers(listOf(McpServerConfig("A", command = "a")))
        val original = repository.getEffectiveEntries().single()
        try {
            manager.start()
            withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.CONNECTED } }
            val oldTool = checkNotNull(tool("A"))
            val oldOwner = owners.single()
            repository.setProjectServers(listOf(McpServerConfig("B", command = "b"), McpServerConfig("deferred", command = "later")))
            val updated = repository.getEffectiveEntries().first { it.server.name == "A" }
            assertEquals(original.server, updated.server)
            assertEquals(original.configurationRevision, updated.configurationRevision)
            assertNotEquals(original.overlayRevision, updated.overlayRevision)
            withTimeout(5_000) { manager.statuses.first { it.none { status -> status.name == "A" } } }
            assertTrue(manager.getServerTools("A").isEmpty())
            assertTrue(tools.getToolNames().isEmpty())
            assertEquals(1, connects)
            manager.reloadServer("B")
            val restored = checkNotNull(tool("A"))
            assertNotSame(oldTool, restored)
            assertNotNull(tool("B"))
            assertNull(tool("deferred"))
            assertEquals(3, connects)
            assertFalse(oldOwner in owners.drop(1))
            assertThrows(CancellationException::class.java) { sourceChecks[0]() }
            sourceChecks.drop(1).forEach { it() }
            try { oldTool.execute(emptyMap()); fail("The old tool must reject its revoked configuration") }
            catch (_: CancellationException) { }
            coVerify(exactly = 0) { anyConstructed<McpClient>().callTool(any(), any()) }
            manager.reloadServer("B")
            assertSame(restored, tool("A"))
            assertEquals(4, connects)
            manager.reconnectUnconnected()
            assertSame(restored, tool("A"))
            assertNotNull(tool("deferred"))
            assertEquals(5, connects)
        } finally {
            manager.removeServers(listOf("A", "B", "deferred"))
        }
    }

    @Test fun newSessionRechecksStdioBeforeSkippingItAndPreservesCurrentProjectAndHttpClients() = runBlocking<Unit> {
        every { config.effectiveEntriesFlow } returns emptyFlow()
        every { anyConstructed<McpClient>().tools } returns listOf(McpToolDescriptor("inspect"))
        val a = entries.value.single().copy(overlaySourceIdentity = "project", overlayRevision = 2L)
        val b = a.copy(server = McpServerConfig("B", command = "b"), scope = McpScope.PROJECT,
            configurationRevision = 3L, sourceIdentity = "project", overlaySourceIdentity = null, overlayRevision = null)
        val http = a.copy(server = McpServerConfig("http", url = "https://example.invalid/mcp"))
        entries.value = listOf(a, http)
        manager.reloadServer("server")
        manager.reloadServer("http")
        val original = checkNotNull(tool("server"))
        val httpTool = checkNotNull(tool("http"))
        entries.value = listOf(a.copy(overlayRevision = 3L), http.copy(overlayRevision = 3L), b)
        manager.reconnectUnconnected()
        assertNotSame(original, checkNotNull(tool("server")))
        assertNotEquals(owners[0], owners[1])
        assertSame(httpTool, tool("http"))
        val project = checkNotNull(tool("B"))
        assertEquals(4, connects)
        entries.value = entries.value.map { if (it.scope == McpScope.GLOBAL) it.copy(configurationRevision = 4L) else it }
        manager.reconnectUnconnected()
        assertEquals(5, connects)
        assertSame(project, tool("B"))
        assertSame(httpTool, tool("http"))
        manager.reconnectUnconnected()
        assertEquals(5, connects)
        entries.value = listOf(a.copy(server = a.server.copy(enabled = false), overlayRevision = 5L), http)
        manager.reconnectUnconnected()
        assertEquals(5, connects)
        assertNull(tool("server"))
        assertNull(tool("B"))
        assertSame(httpTool, tool("http"))
        assertTrue(manager.getServerTools("B").isEmpty())
        manager.removeServers(listOf("server", "B", "http"))
        assertTrue(tools.getToolNames().isEmpty())
    }

    @Test fun revokedChrootCaptureCannotKeepAnOtherwiseCurrentClientConnected() = runBlocking<Unit> {
        every { anyConstructed<McpClient>().tools } returns listOf(McpToolDescriptor("inspect"))
        val revoked = CopyOnWriteArrayList<RuntimeOwner>()
        coEvery { commands.capture(any(), any(), any(), any(), any(), any()) } answers {
            val owner = arg<RuntimeOwner>(3)
            val check = arg<() -> Unit>(5)
            owners += owner
            LocalRuntimeCapture(owner, profile.id, arg(1), instance, arg(2), "/root", "digest", Any()) {
                check()
                if (owner in revoked) throw CancellationException("Capture revoked")
            }
        }
        manager.reloadServer("server")
        val old = checkNotNull(tool("server"))
        revoked += owners.single()
        manager.reconnectUnconnected()
        assertEquals(2, connects)
        assertNotEquals(owners.first(), owners.last())
        assertNotSame(old, checkNotNull(tool("server")))
        manager.removeServer("server")
        assertNull(tool("server"))
        coVerify(exactly = 0) { commands.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun lateCloseFromThePreviousGenerationCannotDetachTheReplacementOrSomeoneElsesTool() = runBlocking<Unit> {
        every { anyConstructed<McpClient>().tools } returns listOf(McpToolDescriptor("inspect"))
        val closes = Channel<() -> Unit>(Channel.UNLIMITED)
        every { anyConstructed<McpClient>().close() } answers {
            closes.trySend { callOriginal() }
            Unit
        }
        manager.reloadServer("server")
        val old = checkNotNull(tool("server"))
        manager.reloadServer("server")
        val replacement = checkNotNull(tool("server"))
        assertNotSame(old, replacement)
        withTimeout(5_000) { closes.receive() }.invoke()
        manager.reconnectUnconnected()
        assertSame(replacement, tool("server"))
        assertEquals(2, connects)
        assertEquals(1, manager.getServerTools("server").size)
        val foreign = mockk<com.aicode.feature.agent.domain.tool.AgentTool>()
        tools.register(replacement.name, foreign)
        manager.removeServer("server")
        withTimeout(5_000) { closes.receive() }.invoke()
        assertSame(foreign, tool("server"))
        assertTrue(manager.getServerTools("server").isEmpty())
        closes.close()
    }

    @Test fun staleFailureIsClearedButARefreshOfAnotherServerDoesNotRetryIt() = runBlocking<Unit> {
        every { anyConstructed<McpClient>().tools } returns listOf(McpToolDescriptor("inspect"))
        authorized = false
        manager.start()
        withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.FAILED } }
        val a = entries.value.single().copy(overlaySourceIdentity = "project", overlayRevision = 2L)
        val b = a.copy(server = McpServerConfig("B", command = "b"), scope = McpScope.PROJECT,
            sourceIdentity = "project", configurationRevision = 2L, overlaySourceIdentity = null, overlayRevision = null)
        entries.value = listOf(a, b)
        withTimeout(5_000) { manager.statuses.first { it.none { status -> status.name == "server" } } }
        authorized = true
        manager.reloadServer("B")
        assertEquals(1, connects)
        assertNull(tool("server"))
        assertNotNull(tool("B"))
        manager.reconnectUnconnected()
        assertNotNull(tool("server"))
        assertEquals(2, connects)
        assertNotEquals(owners.first(), owners.last())
        manager.removeServers(listOf("server", "B"))
    }

    @Test fun authorizationWaitRetryKeepsServerOwnerButScopeChangesReplaceIt() = runBlocking<Unit> {
        authorized = false
        manager.reloadServer("server")
        authorized = true
        manager.reloadServer("server")
        assertEquals(owners[0], owners[1])
        assertEquals(RuntimeOwnerKind.MCP, owners[0].kind)
        entries.value = listOf(entries.value.single().copy(scope = McpScope.PROJECT, sourceIdentity = "project", configurationRevision = 2L))
        manager.reloadServer("server")
        assertNotEquals(owners[1], owners[2])
        try { sourceChecks[0](); fail("Expected obsolete scope source") } catch (_: CancellationException) { }
        sourceChecks[2]()
    }

    @Test fun connectingInsideAChatStillCapturesAnIndependentMcpOwner() = runBlocking<Unit> {
        val chat = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat")
        val execution = WorkspaceExecutionContext(com.aicode.feature.settings.data.repository.ExecutionMode.LOCAL_PROOT,
            "chat", mockk(), null, null, runtimeOwner = chat) {}
        withContext(execution) { manager.reloadServer("server") }
        assertEquals(RuntimeOwnerKind.MCP, owners.single().kind)
        assertNotEquals(chat, owners.single())
    }

    @Test fun workspaceRoundTripRevokesOldConnectionSourceEvenAtSamePath() = runBlocking<Unit> {
        manager.reloadServer("server")
        val old = owners.single()
        selection.value = WorkspaceRepository.Selection(Workspace("other", "/other", WorkspaceType.INTERNAL))
        selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.INTERNAL))
        try { sourceChecks.single()(); fail("Expected old connection source") } catch (_: CancellationException) { }
        entries.value = entries.value.map { it.copy(workspacePath = selection.value.workspace?.path, workspaceSelectionId = selection.value.id) }
        manager.reloadServer("server")
        assertNotEquals(old, owners.last())
        sourceChecks[sourceChecks.lastIndex]()
    }

    private fun remote(default: ContainerProfile = profile) {
        backends.select(backends.ssh)
        val selected = ContainerProfile.BUILTIN_ALPINE.copy(id = "remote", mode = com.aicode.feature.settings.data.repository.ExecutionMode.REMOTE_SSH,
            rootfsSource = com.aicode.feature.agent.domain.container.RootfsSource.RemoteSsh("server-channel", "/remote/project"))
        snapshot = ContainerProfileSnapshot(selected.id, default.id, listOf(selected, default), 2L, 3L, Any())
    }

    @Test fun sshDefaultChrootUsesAnIndependentPhoneServiceDirectoryAcrossAuthorizationRetries() = runBlocking<Unit> {
        remote()
        val remotePath = File(temporary.root, "remote-project-with-same-local-name").apply { mkdirs() }.absolutePath
        File(remotePath, "phone-secret").writeText("not an MCP workspace")
        selection.value = WorkspaceRepository.Selection(Workspace("remote", remotePath, WorkspaceType.INTERNAL))
        entries.value = entries.value.map { it.copy(workspacePath = remotePath, workspaceSelectionId = selection.value.id) }
        authorized = false
        manager.reloadServer("server")
        manager.reloadServer("server")
        assertEquals(owners[0], owners[1])
        assertEquals(capturePaths[0], capturePaths[1])
        assertNotEquals(remotePath, capturePaths.first())
        assertTrue(capturePaths.all { it.startsWith(File(temporary.root, "phone-mcp").absolutePath + "/") && it != remotePath })
        assertEquals(1, localDirectories.map { it.first }.distinct().size)
        assertTrue(File(capturePaths.first()).list()!!.isEmpty())
        assertEquals("not an MCP workspace", File(remotePath, "phone-secret").readText())
        val old = owners.first()
        selection.value = WorkspaceRepository.Selection(Workspace("other", "/remote/other", WorkspaceType.INTERNAL))
        selection.value = WorkspaceRepository.Selection(Workspace("remote", remotePath, WorkspaceType.INTERNAL))
        try { sourceChecks[0](); fail("Expected remote selection generation revocation") } catch (_: CancellationException) { }
        entries.value = entries.value.map { it.copy(workspaceSelectionId = selection.value.id) }
        manager.reloadServer("server")
        assertNotEquals(old, owners.last())
        assertEquals(capturePaths.first(), capturePaths.last())
    }

    @Test fun sshDefaultProotRetainsExistingBehaviorAndHttpNeverCreatesALocalServiceWorkspace() = runBlocking<Unit> {
        remote(ContainerProfile.BUILTIN_ALPINE)
        manager.reloadServer("server")
        assertEquals(1, connects)
        assertTrue(capturePaths.isEmpty())
        verify(exactly = 1) { engine.notReadyHintFor(ContainerProfile.BUILTIN_ALPINE) }
        verify(exactly = 0) { workspaces.localMcpWorkspace(any()) }
        entries.value = entries.value.map { it.copy(server = McpServerConfig("server", url = "https://example.invalid/mcp")) }
        remote()
        manager.reloadServer("server")
        assertEquals(2, connects)
        assertTrue(capturePaths.isEmpty())
        verify(exactly = 0) { workspaces.localMcpWorkspace(any()) }
    }

    @Test fun entryReturnedForAnotherSelectionCannotCreateAChrootRequestOrConnectHttp() = runBlocking<Unit> {
        for (http in listOf(false, true)) {
            val captured = WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL))
            selection.value = captured
            entries.value = entries.value.map { it.copy(server = if (http) McpServerConfig("server", url = "https://example.invalid/mcp")
                else McpServerConfig("server", command = "node"), workspacePath = "/work/A", workspaceSelectionId = captured.id) }
            beforeEntriesReturn = { selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL)) }
            try { manager.reloadServer("server"); fail("Expected frozen entry selection rejection") } catch (_: CancellationException) { }
            beforeEntriesReturn = {
                selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
                selection.value = WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL))
            }
            try { manager.reloadServer("server"); fail("Expected A-B-A selection rejection") } catch (_: CancellationException) { }
        }
        assertEquals(0, connects)
        coVerify(exactly = 0) { commands.capture(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { commands.startStdio(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { workspaces.localMcpWorkspace(any()) }
    }

    @Test fun noSelectedWorkspaceAllowsGlobalHttpButCannotCreateAChrootStdioRequest() = runBlocking<Unit> {
        selection.value = WorkspaceRepository.Selection(null)
        entries.value = entries.value.map { it.copy(workspacePath = null, workspaceSelectionId = selection.value.id) }
        manager.reloadServer("server")
        assertEquals(0, connects)
        entries.value = entries.value.map { it.copy(server = McpServerConfig("server", url = "https://example.invalid/mcp")) }
        manager.reloadServer("server")
        assertEquals(1, connects)
        coVerify(exactly = 0) { commands.capture(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { workspaces.localMcpWorkspace(any()) }
    }

    @Test fun aRemotePluginBackendUsesThePhoneDefaultEvenWhenTheSelectedProfileIsLocal() = runBlocking<Unit> {
        val fallback = profile.copy(id = "phone-default")
        snapshot = ContainerProfileSnapshot(profile.id, fallback.id, listOf(profile, fallback), 2L, 3L, Any())
        val backend = backends.plugin(remote = true)
        backends.select(backend)
        manager.reloadServer("server")
        coVerify(exactly = 1) { commands.capture(fallback, 3L, any(), any(), any(), any()) }
        assertEquals(RuntimeOwnerKind.MCP, owners.single().kind)
        assertTrue(capturePaths.single().startsWith(File(temporary.root, "phone-mcp").absolutePath + "/"))
        assertNotEquals(selection.value.workspace!!.path, capturePaths.single())
        val oldCheck = sourceChecks.single()
        backends.select(backends.local)
        backends.select(backend)
        assertThrows(CancellationException::class.java) { oldCheck() }
    }

    @Test fun aSelectedSshProfileKeepsThePhoneServiceDirectoryDuringBackendSwitching() = runBlocking<Unit> {
        remote()
        backends.select(backends.local)
        manager.reloadServer("server")
        coVerify(exactly = 1) { commands.capture(profile, 3L, any(), any(), any(), any()) }
        assertTrue(capturePaths.single().startsWith(File(temporary.root, "phone-mcp").absolutePath + "/"))
        assertNotEquals(selection.value.workspace!!.path, capturePaths.single())
    }

    @Test fun aLocalPluginBackendFollowsTheSelectedNativeLocalProfile() = runBlocking<Unit> {
        val fallback = profile.copy(id = "phone-default")
        snapshot = ContainerProfileSnapshot(profile.id, fallback.id, listOf(profile, fallback), 2L, 3L, Any())
        backends.select(backends.plugin(remote = false))
        manager.reloadServer("server")
        coVerify(exactly = 1) { commands.capture(profile, 3L, "/work", any(), any(), any()) }
        verify(exactly = 0) { workspaces.localMcpWorkspace(any()) }
    }

    @Test fun aDeletedOrRemoteDefaultResolvesTheFirstNativeLocalContainer() = runBlocking<Unit> {
        remote()
        val ssh = snapshot.activeProfile
        for (defaultId in listOf("deleted", ssh.id)) {
            snapshot = ContainerProfileSnapshot(ssh.id, defaultId, listOf(ssh, profile), 2L, 3L, Any())
            manager.reloadServer("server")
        }
        coVerify(exactly = 2) { commands.capture(profile, 3L, any(), any(), any(), any()) }
        assertEquals(2, connects)
        assertTrue(capturePaths.all { it.startsWith(File(temporary.root, "phone-mcp").absolutePath + "/") })
        assertThrows(CancellationException::class.java) { sourceChecks[0]() }
    }

    @Test fun configurationChangesAfterConnectionRevokeTheCapturedRuntimeSource() = runBlocking<Unit> {
        manager.reloadServer("server")
        val previous = snapshot
        snapshot = ContainerProfileSnapshot(previous.selectedProfileId, "deleted", previous.profiles, 2L, 4L, Any())
        assertThrows(CancellationException::class.java) { sourceChecks.single()() }
        manager.reloadServer("server")
        assertNotEquals(owners.first(), owners.last())
        sourceChecks[sourceChecks.lastIndex]()
    }

    @Test fun anEmptyProfileListUsesTheBuiltinDescriptorWithoutRebuildingTheList() = runBlocking<Unit> {
        snapshot = ContainerProfileSnapshot("deleted", "deleted", emptyList(), 2L, 3L, Any())
        manager.reloadServer("server")
        assertEquals(1, connects)
        assertTrue(snapshot.profiles.isEmpty())
        verify(exactly = 1) { engine.notReadyHintFor(ContainerProfile.BUILTIN_ALPINE) }
        coVerify(exactly = 0) { settings.ensureBuiltinDefault() }
        coVerify(exactly = 0) { settings.upsertCustomProfile(any(), any()) }
        coVerify(exactly = 0) { commands.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun startedBackendSubscriptionSurvivesAStaleCaptureAndProcessesTheLatestAndNextSelection() = runBlocking<Unit> {
        val originalSelection = selection.value
        val backendB = backends.plugin(remote = true, localId = "B")
        val backendC = backends.plugin(remote = true, localId = "C")
        val backendD = backends.plugin(remote = true, localId = "D")
        val enteredB = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        val rejectedB = CompletableDeferred<CancellationException>()
        val attempted = CopyOnWriteArrayList<String>()
        val connected = Channel<String>(Channel.UNLIMITED)
        coEvery { commands.capture(any(), any(), any(), any(), any(), any()) } coAnswers {
            val backendId = backends.registry.currentBackend().id
            val check = arg<() -> Unit>(5)
            attempted += backendId
            check()
            if (backendId == backendB.id) {
                enteredB.complete(Unit)
                withContext(NonCancellable) { releaseB.await() }
                try {
                    check()
                    fail("A suspended capture must reject the obsolete backend source")
                } catch (failure: CancellationException) {
                    rejectedB.complete(failure)
                    throw failure
                }
            }
            check()
            LocalRuntimeCapture(arg(3), firstArg<ContainerProfile>().id, arg(1), instance, arg(2), "/root", "digest", Any(), check)
        }
        coEvery { anyConstructed<McpClient>().connect() } coAnswers {
            connected.send(backends.registry.currentBackend().id)
            1
        }
        try {
            manager.start()
            withTimeout(5_000) { backendRevisionSubscribers.first { it >= 2 } }
            assertEquals(backends.local.id, withTimeout(5_000) { connected.receive() })
            withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.CONNECTED } }
            backends.select(backendB)
            withTimeout(5_000) { enteredB.await() }
            backends.select(backendC)
            releaseB.complete(Unit)
            withTimeout(5_000) { rejectedB.await() }
            assertEquals(backendC.id, withTimeout(5_000) { connected.receive() })
            withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.CONNECTED } }
            backends.select(backendD)
            assertEquals(backendD.id, withTimeout(5_000) { connected.receive() })
            withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.CONNECTED } }
            assertEquals(listOf(backends.local.id, backendB.id, backendC.id, backendD.id), attempted.toList())
            assertSame(originalSelection, selection.value)
            assertTrue(managerJob.isActive)
            coVerify(exactly = 3) { anyConstructed<McpClient>().connect() }
            coVerify(exactly = 0) { commands.startStdio(any(), any(), any(), any(), any(), any()) }
        } finally {
            releaseB.complete(Unit)
            withTimeout(5_000) { managerJob.cancelAndJoin() }
            manager.removeServer("server")
            connected.close()
        }
    }

    @Test fun cancellingTheManagerJobStopsTheActualBackendSubscriptionAndSuspendedCapture() = runBlocking<Unit> {
        val backend = backends.plugin(remote = true)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val connected = Channel<Unit>(Channel.UNLIMITED)
        coEvery { commands.capture(any(), any(), any(), any(), any(), any()) } coAnswers {
            val check = arg<() -> Unit>(5)
            check()
            if (backends.registry.currentBackend().id == backend.id) {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            LocalRuntimeCapture(arg(3), firstArg<ContainerProfile>().id, arg(1), instance, arg(2), "/root", "digest", Any(), check)
        }
        coEvery { anyConstructed<McpClient>().connect() } coAnswers { connected.send(Unit); 1 }
        try {
            manager.start()
            withTimeout(5_000) { backendRevisionSubscribers.first { it >= 2 } }
            withTimeout(5_000) { connected.receive() }
            withTimeout(5_000) { manager.statuses.first { it.singleOrNull()?.state == McpServerStatus.State.CONNECTED } }
            backends.select(backend)
            withTimeout(5_000) { entered.await() }
            withTimeout(5_000) { managerJob.cancelAndJoin() }
            withTimeout(5_000) { cancelled.await() }
            assertTrue(managerJob.isCancelled)
            assertTrue(managerJob.children.none())
            backends.select(backends.local)
            coVerify(exactly = 1) { anyConstructed<McpClient>().connect() }
            coVerify(exactly = 2) { commands.capture(any(), any(), any(), any(), any(), any()) }
        } finally {
            withTimeout(5_000) { managerJob.cancelAndJoin() }
            manager.removeServer("server")
            connected.close()
        }
    }

    @Test fun aManuallyConstructedEntryWithoutASelectionIdNeverActsAsAWildcard() = runBlocking<Unit> {
        entries.value = entries.value.map { it.copy(workspaceSelectionId = "") }
        try { manager.reloadServer("server"); fail("Expected missing selection identity rejection") } catch (_: CancellationException) { }
        assertEquals(0, connects)
        coVerify(exactly = 0) { commands.capture(any(), any(), any(), any(), any(), any()) }
    }
}
