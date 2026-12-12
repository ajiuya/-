package com.aicode.feature.workspace.data.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.DelegatingCommandEngine
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RemoteSshEngine
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginExecutionBackendCapabilitiesRef
import com.aicode.feature.plugin.domain.PluginExecutionBackendDefinition
import com.aicode.feature.plugin.domain.PluginExecutionBackendHandlersRef
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.plugin.runtime.PluginApprovalOperation
import com.aicode.feature.plugin.runtime.PluginBackendExecutionFactory
import com.aicode.feature.plugin.runtime.PluginExecutionBackendAdapter
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginLaunchCapture
import com.aicode.feature.plugin.runtime.PluginRuntimeManager
import com.aicode.feature.plugin.runtime.PluginWorkspaceRegistry
import com.aicode.feature.plugin.runtime.PluginWorkspaceHostService
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.workspace.domain.DelegatingFileAccess
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.LocalFileAccess
import com.aicode.feature.workspace.domain.LocalFolderGrantRepository
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import dagger.Lazy
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
class PluginWorkspaceRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val backends = ExecutionBackendRegistry()
    private val directories = PluginWorkspaceRegistry(backends)
    private val gateway = mockk<PluginHostGateway>()
    private val runtime = mockk<PluginRuntimeManager>()
    private val mode = ExecutionModeHolder()
    private val connection = mockk<RemoteSshConnection>(relaxed = true)
    private val settings = mockk<ContainerSettingsRepository>(relaxed = true)
    private val sessions = mockk<SessionUseCase>(relaxed = true)
    private val localCommands = mockk<LinuxContainerEngine>(relaxed = true)
    private val remoteCommands = mockk<RemoteSshEngine>(relaxed = true)
    private val localFiles = mockk<LocalFileAccess>(relaxed = true)
    private val remoteFiles = mockk<RemoteSftpFileAccess>(relaxed = true)
    private val folders = mockk<LocalFolderGrantRepository>(relaxed = true)
    private val files = mockk<FileAccessProvider>(relaxed = true)
    private val contexts = mutableListOf<PluginInvocationContext>()
    private lateinit var context: Context
    private lateinit var capture: PluginCapture
    private lateinit var pluginRuntime: PluginRuntime
    private lateinit var repository: WorkspaceRepository
    private lateinit var adapter: PluginExecutionBackendAdapter
    private lateinit var publication: ExecutionBackendRegistry.Publication
    private lateinit var native: NativeExecutionBackend
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val backendId = "$PLUGIN:cloud"
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "workspace-test")

    @Before
    fun setUp() {
        val directory = temporary.newFolder("files")
        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        every { context.filesDir } returns directory
        val profile = ContainerProfile.BUILTIN_ALPINE
        val snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 0L, 0L, Any())
        every { settings.activeProfileFlow } returns MutableStateFlow(profile)
        every { settings.activeProfileSelectionRevisions } returns MutableStateFlow(0L)
        every { settings.profileConfigurationRevisions } returns MutableStateFlow(0L)
        coEvery { settings.captureProfileSnapshot() } returns snapshot
        every { settings.checkProfileSnapshot(snapshot) } just Runs
        every { connection.identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        every { connection.connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
        every { folders.snapshot() } returns LocalFolderSnapshot.EMPTY
        val general = mockk<GeneralSettingsRepository>(relaxed = true)
        every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
        repository = WorkspaceRepository(context, mode, connection, PathHomeResolver(mode, connection), sessions, general,
            mockk(), mockk(), settings, Provider { backends }, Provider { directories }, Provider { gateway })
        native = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
            WorkspaceRef.nativeLocal(profile.id, "/").backendInstanceId, "Local", BackendCapabilities(), localCommands, localFiles, null)
        backends.publish(native, Any()) {}
        val install = temporary.newFolder("plugin")
        pluginRuntime = PluginRuntime(PLUGIN, "python", install, File(install, "unused.py"), emptyList())
        val record = PluginRecord(PLUGIN, "1.0.0", true, 1L, archiveSha256 = "archive", manifestSha256 = "manifest",
            installRevision = "install", contentHash = "hash", fileHashes = emptyMap(), activationEpoch = 1L)
        capture = PluginCapture(record, PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest(id = PLUGIN)),
            PluginContent(), install, {}, {})
        coEvery { gateway.captureBackendDiscoveryContext(any(), any()) } coAnswers { invocation(null, "", secondArg()) }
        coEvery { gateway.captureBackendContext(any(), any(), any(), any(), any()) } coAnswers {
            invocation(secondArg(), thirdArg(), arg(4))
        }
    }

    @After
    fun tearDown() {
        contexts.forEach { it.close() }
    }

    @Test
    fun samePublicationGatedPluginRefreshKeepsTheBrowserGenerationAndItsOperationUntilCommit() = runBlocking {
        publish("scan")
        coEvery { runtime.invoke(capture, pluginRuntime, "workspace.list", any(), any(), any(), "backend.invoke", any()) } returns
            scanResult(item("one"))
        repository.initialize()
        val selection = repository.selection.value
        val state = backends.browserWorkspaceState
        val token = requireNotNull(repository.browserWorkspaceToken.value)
        val entered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val releaseOperation = CompletableDeferred<Unit>()
        var cleared = 0
        state.registerTabCleanup { cleared++ }
        coEvery { runtime.invoke(capture, pluginRuntime, "workspace.list", any(), any(), any(), "backend.invoke", any()) } coAnswers {
            entered.complete(Unit)
            releaseRefresh.await()
            scanResult(item("one"))
        }
        val operation = async(start = CoroutineStart.UNDISPATCHED) {
            state.withOperation(token) { releaseOperation.await(); "kept" }
        }
        val refresh = async { repository.refreshAvailability() }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(repository.initializing.value)
            assertTrue(repository.initialized.value)
            assertSame(token, repository.browserWorkspaceToken.value)
            assertTrue(state.isCurrent(token))
            assertFalse(operation.isCompleted)
            assertEquals(0, cleared)
            assertEquals("usable", state.withOperation(token) { "usable" })
            releaseRefresh.complete(Unit)
            withTimeout(5_000) { refresh.await() }
            assertSame(selection, repository.selection.value)
            assertSame(token, repository.browserWorkspaceToken.value)
            assertTrue(state.isCurrent(token))
            assertEquals(0, cleared)
            releaseOperation.complete(Unit)
            assertEquals("kept", withTimeout(5_000) { operation.await() })
        } finally {
            releaseRefresh.complete(Unit)
            releaseOperation.complete(Unit)
            operation.cancelAndJoin()
            refresh.cancelAndJoin()
        }
    }

    @Test
    fun pluginSelectionFailureRequiresReinitializationAndNeverRevivesTheOldBrowserToken() = runBlocking {
        publish("register")
        directories.set(directories.open(publication, "push") {}, listOf(workspace("one"), workspace("two")))
        repository.initialize()
        val selected = repository.selection.value
        val old = requireNotNull(repository.browserWorkspaceToken.value)
        coEvery { gateway.captureBackendContext(any(), any(), any(), any(), any()) } throws
            PluginHostException("SELECTION_FAILED", "Selection preparation failed")
        val failure = runCatching { repository.selectWorkspace(workspace("two")) }.exceptionOrNull()
        assertTrue(failure is PluginHostException)
        assertSame(selected, repository.selection.value)
        assertFalse(repository.initialized.value)
        assertNotNull(repository.initError.value)
        assertNull(repository.browserWorkspaceToken.value)
        assertFalse(backends.browserWorkspaceState.isCurrent(old))
        coEvery { gateway.captureBackendContext(any(), any(), any(), any(), any()) } coAnswers {
            invocation(secondArg(), thirdArg(), arg(4))
        }
        repository.initialize()
        val fresh = requireNotNull(repository.browserWorkspaceToken.value)
        assertSame(selected, repository.selection.value)
        assertTrue(repository.initialized.value)
        assertTrue(fresh !== old)
        assertTrue(backends.browserWorkspaceState.isCurrent(fresh))
        assertFalse(backends.browserWorkspaceState.isCurrent(old))
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertNoNativeIo()
    }

    @Test
    fun registerDiscoveryUsesPushedMetadataWithoutPeerScanOrExecutionApproval() = runBlocking {
        publish("register")
        val lease = directories.open(publication, "push") {}
        directories.set(lease, listOf(workspace("one")))
        repository.initialize()
        assertEquals(listOf(workspace("one")), repository.workspaces.value)
        assertEquals(workspace("one").ref, repository.currentWorkspaceRef())
        assertTrue(repository.initialized.value)
        assertEquals(backendId, backends.activeBackendId.value)
        verify(exactly = 0) { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any())
            gateway.captureBackendDiscoveryContext(any(), any())
            gateway.authorize(any(), any(), any(), any(), any(), any())
        }
        assertNoNativeIo()
    }

    @Test
    fun scanDiscoveryCallsOnlyTheSelectedPeerAndClosesItsLeaseAfterMetadataPublication() = runBlocking {
        publish("scan")
        coEvery { runtime.invoke(capture, pluginRuntime, "workspace.list", any(), any(), any(), "backend.invoke", any()) } returns
            scanResult(item("scan"))
        repository.initialize()
        assertEquals(listOf(workspace("scan")), repository.workspaces.value)
        assertEquals(workspace("scan").ref, repository.currentWorkspaceRef())
        assertTrue(repository.initialized.value)
        assertEquals(listOf("scan"), directories.workspacesFor(backendId).map { it.id })
        assertTrue(runCatching { contexts.single().checkCurrent() }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 1) { runtime.invoke(capture, pluginRuntime, "workspace.list", match {
            it["backendId"].toString() == "\"$backendId\""
        }, any(), any(), "backend.invoke", any()) }
        coVerify(exactly = 0) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
        assertNoNativeIo()
    }

    @Test
    fun hybridMergesScanWithLivePushAndWarmInitializeRetainsPushAuthority() = runBlocking {
        publish("hybrid")
        val lease = directories.open(publication, "push") {}
        directories.set(lease, listOf(workspace("same").copy(name = "Pushed"), workspace("pushed")))
        coEvery { runtime.invoke(capture, pluginRuntime, "workspace.list", any(), any(), any(), "backend.invoke", any()) } returns
            scanResult(item("same") { put("name", "Scanned") }, item("scanned"))
        repository.initialize()
        assertEquals(listOf("same", "scanned", "pushed"), repository.workspaces.value.map { it.id })
        assertEquals("Pushed", repository.workspaces.value.first().name)
        val selection = repository.selection.value
        directories.upsert(lease, listOf(workspace("late")))
        repository.initialize()
        assertEquals(listOf("same", "scanned", "pushed", "late"), repository.workspaces.value.map { it.id })
        assertSame(selection, repository.selection.value)
        coVerify(exactly = 1) { runtime.invoke(any(), any(), "workspace.list", any(), any(), any(), "backend.invoke", any()) }
        assertNoNativeIo()
    }

    @Test
    fun revokedPushLeaseEmitsMetadataRemovalAndKeepsSelectedBackendWithoutNativeFallback() = runBlocking {
        publish("register")
        val push = invocation(null, "") {}
        val host = PluginWorkspaceHostService(backends, directories, Provider { gateway })
        val metadata = buildJsonObject {
            put("backendId", backendId); put("workspaces", JsonArray(listOf(item("one"))))
        }
        coEvery { gateway.authorize(push, "workspaces.set", metadata, PluginApprovalOperation.EXECUTE_TOOL, metadata.toString(), any()) } returns Unit
        host.call(push, "workspaces.set", metadata)
        repository.initialize()
        assertEquals("one", repository.current.value?.id)
        push.close()
        withTimeout(3_000) { directories.workspacesByBackend.first { it[backendId].isNullOrEmpty() } }
        assertTrue(directories.workspacesFor(backendId).isEmpty())
        repository.initialize()
        assertEquals(backendId, backends.activeBackendId.value)
        assertSame(adapter, backends.activeBackend.value)
        assertEquals("one", repository.current.value?.id)
        assertFalse(requireNotNull(repository.current.value).available)
        assertTrue(repository.workspaces.value.isEmpty())
        coVerify(exactly = 1) { gateway.authorize(push, "workspaces.set", metadata, PluginApprovalOperation.EXECUTE_TOOL, metadata.toString(), any()) }
        assertNoNativeIo()
    }

    @Test
    fun unavailableSelectedBackendRetainsReferenceForReadingAndCannotFreezeOrRunNative() = runBlocking {
        publish("register")
        directories.set(directories.open(publication, "push") {}, listOf(workspace("one")))
        repository.initialize()
        val selected = requireNotNull(repository.current.value)
        val execution = executionFactory().freeze(runtimeOwner = owner)
        backends.revoke(publication)
        repository.initialize()
        assertEquals(backendId, backends.activeBackendId.value)
        assertNull(backends.activeBackend.value)
        assertEquals(selected.copy(available = false), repository.current.value)
        assertEquals(selected.ref, repository.currentWorkspaceRef())
        assertEquals("BACKEND_UNAVAILABLE", repository.initError.value)
        assertFalse(repository.initialized.value)
        assertThrows(IllegalStateException::class.java) { repository.currentWorkspacePath() }
        assertTrue(runCatching { executionFactory().freeze(runtimeOwner = owner) }.exceptionOrNull() is CancellationException)
        assertThrows(CancellationException::class.java) { execution.checkCurrent() }
        val commands = DelegatingCommandEngine(mode, localCommands, remoteCommands, backends, Lazy { repository })
        assertThrows(CancellationException::class.java) { commands.defaultShell() }
        assertNoNativeIo()
    }

    @Test
    fun metadataDoesNotGrantExecutionAndCapabilityOrApprovalDenialStopsBeforePeerAndNativeIo() = runBlocking {
        publish("register", command = false, filesystem = false)
        val metadata = workspace("one").copy(canCreateChild = false, canDelete = false)
        directories.set(directories.open(publication, "push") {}, listOf(metadata))
        repository.initialize()
        val commands = DelegatingCommandEngine(mode, localCommands, remoteCommands, backends, Lazy { repository })
        val access = DelegatingFileAccess(mode, localFiles, remoteFiles, folders, backends)
        val frozen = executionFactory().freeze(runtimeOwner = owner)
        assertTrue(runCatching { withContext(frozen) { commands.runCommandSync("reported", metadata.path, 1000) } }
            .exceptionOrNull() is UnsupportedOperationException)
        withContext(frozen) {
            assertThrows(UnsupportedOperationException::class.java) { access.readFile("${metadata.path}/file") }
        }
        assertTrue(runCatching { repository.createWorkspace("child") }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { repository.deleteWorkspace(metadata) }.exceptionOrNull() is IllegalStateException)
        coVerify(exactly = 0) {
            gateway.authorize(any(), any(), any(), any(), any(), any())
            gateway.authorizeOperations(any(), any(), any(), any(), matchNullable { true })
        }
        publish("register", command = true)
        directories.set(directories.open(publication, "new-push") {}, listOf(metadata))
        repository.initialize()
        val args = buildJsonObject {
            put("command", "reported"); put("projectPath", metadata.path); put("timeoutMs", 1000L); put("unbounded", false)
            put("backendId", backendId); put("workspaceId", metadata.id)
        }
        coEvery {
            gateway.authorizeOperations(match { it.workspaceRef == metadata.ref && it.workspacePath == metadata.path },
                listOf("Bash" to args), PluginApprovalOperation.EXECUTE_COMMAND, any(), any())
        } throws PluginHostException("USER_REJECTED", "Execution has no approval")
        val executable = executionFactory().freeze(runtimeOwner = owner)
        val failure = runCatching { withContext(executable) { commands.runCommandSync("reported", metadata.path, 1000) } }.exceptionOrNull()
        assertTrue(failure is PluginHostException)
        assertEquals("USER_REJECTED", (failure as PluginHostException).code)
        coVerify(exactly = 1) { gateway.authorizeOperations(any(), any(), any(), any(), matchNullable { true }) }
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        assertNoNativeIo()
    }

    @Test
    fun nativeCreateRefreshAndTypedDeletePreserveRefsAndForeignRoomSessionsAtTheSamePath() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val data = SessionUseCase(database.chatSessionDao(), database.agentMessageDao(), database.subAgentInteractionDao(),
                managementDatabase = database)
            coEvery { sessions.deleteSessionsByWorkspace(any<String>()) } coAnswers {
                data.deleteSessionsByWorkspace(firstArg<String>())
            }
            coEvery { sessions.deleteSessionsByWorkspace(any<WorkspaceRef>()) } coAnswers {
                data.deleteSessionsByWorkspace(firstArg<WorkspaceRef>())
            }
            assertTrue(backends.setActiveBackend(native.id))
            repository.initialize()
            val created = requireNotNull(repository.createWorkspace("created"))
            val expectedRef = WorkspaceRef.nativeLocal(ContainerProfile.BUILTIN_ALPINE.id, created.path)
            assertEquals(expectedRef, created.ref)
            assertEquals(created, repository.workspaces.value.single { it.name == created.name })
            repository.refreshAvailability()
            assertEquals(expectedRef, repository.workspaces.value.single { it.name == created.name }.ref)
            assertTrue(repository.workspaces.value.all { it.ref == WorkspaceRef.nativeLocal(ContainerProfile.BUILTIN_ALPINE.id, it.path) })
            val owned = ChatSessionEntity("owned", "Owned", 1, 1, created.path,
                backendInstanceId = expectedRef.backendInstanceId, workspaceId = expectedRef.workspaceId)
            val foreignRef = WorkspaceRef.plugin("foreign.fixture", "cloud", "same-path")
            val foreign = owned.copy(id = "foreign", title = "Foreign", backendInstanceId = foreignRef.backendInstanceId,
                workspaceId = foreignRef.workspaceId)
            val ownedInput = AgentMessageEntity("owned-input", owned.id, "USER", "owned", 1)
            val foreignInput = AgentMessageEntity("foreign-input", foreign.id, "USER", "keep foreign", 1)
            database.chatSessionDao().upsertAll(listOf(owned, foreign))
            database.agentMessageDao().insertAll(listOf(ownedInput, foreignInput))
            repository.deleteWorkspace(created)
            assertFalse(File(created.path).exists())
            assertEquals(listOf(foreign), database.chatSessionDao().getAllOnce())
            assertEquals(listOf(foreignInput), database.agentMessageDao().getAllOnce())
            coVerify(exactly = 1) { sessions.deleteSessionsByWorkspace(expectedRef) }
            val unlisted = File(context.filesDir, "projects/unlisted").apply { mkdirs() }
            val sentinel = File(unlisted, "keep.txt").apply { writeText("keep") }
            repository.deleteWorkspace("unlisted")
            assertEquals("keep", sentinel.readText())
            assertSame(native, backends.activeBackend.value)
            coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        } finally { database.close() }
    }

    @Test
    fun emptyAndUnavailablePluginSelectionRejectNativeCreateExternalAddAndNameDelete() = runBlocking {
        val nativeDirectory = File(context.filesDir, "projects/native-only").apply { mkdirs() }
        val sentinel = File(nativeDirectory, "keep.txt").apply { writeText("untouched") }
        publish("register")
        repository.initialize()
        assertTrue(repository.initialized.value)
        assertNull(repository.current.value)
        assertTrue(repository.workspaces.value.isEmpty())
        repeat(2) { attempt ->
            if (attempt == 1) {
                backends.revoke(publication)
                repository.initialize()
                assertFalse(repository.initialized.value)
            }
            assertTrue(runCatching { repository.createWorkspace("must-not-exist") }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { repository.addExternalWorkspace(Uri.fromFile(nativeDirectory)) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { repository.deleteWorkspace("native-only") }.exceptionOrNull() is IllegalStateException)
            assertEquals("untouched", sentinel.readText())
            assertFalse(File(context.filesDir, "projects/must-not-exist").exists())
            assertEquals(listOf("native-only"), File(context.filesDir, "projects").listFiles().orEmpty().map { it.name })
            assertEquals(backendId, backends.activeBackendId.value)
        }
        coVerify(exactly = 0) {
            gateway.captureBackendDiscoveryContext(any(), any())
            gateway.captureBackendContext(any(), any(), any(), any(), any())
            gateway.authorize(any(), any(), any(), any(), any(), any())
            runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertNoNativeIo()
    }

    private fun publish(discovery: String, command: Boolean = true, filesystem: Boolean = true) {
        val definition = PluginExecutionBackendDefinition(PLUGIN, "cloud", LocalizedText.single("Cloud"), LocalizedText.single(""),
            PluginExecutionBackendCapabilitiesRef(command = command, filesystem = filesystem, workspaceDiscovery = discovery),
            PluginExecutionBackendHandlersRef(fs = "files", exec = "exec", workspaceList = "workspace.list"), pluginRuntime, "1.0.0")
        adapter = PluginExecutionBackendAdapter(definition, capture, runtime, Provider { gateway }, {})
        publication = backends.publish(adapter, Any()) {}
        assertTrue(backends.setActiveBackend(adapter.id))
    }

    private fun invocation(ref: WorkspaceRef?, path: String, check: () -> Unit): PluginInvocationContext {
        val runtimeOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "native-launch")
        val launch = PluginLaunchCapture(ContainerProfile.BUILTIN_ALPINE, temporary.root.absolutePath, runtimeOwner, null, "native-source", check)
        return PluginInvocationContext(capture, null, path, null, temporary.newFolder(), changes,
            sourceIdentity = Any(), runtimeOwner = runtimeOwner, workspaceRef = ref, launchCapture = launch,
            hostExecutionAllowed = false, sourceCheck = check).also { contexts += it }
    }

    private fun executionFactory() = WorkspaceExecutionContextFactory(files, mode, localFiles, remoteFiles, settings, folders,
        workspaces = repository, backendRegistry = backends, pluginBackends = PluginBackendExecutionFactory(backends, Provider { gateway }))

    private fun workspace(id: String): Workspace {
        val ref = WorkspaceRef.plugin(PLUGIN, "cloud", id)
        return Workspace(id, "/logical/$id", WorkspaceType.PLUGIN, id = id, backendId = backendId,
            instanceId = ref.backendInstanceId, ref = ref)
    }

    private fun item(id: String, extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("id", id); put("name", id); put("path", "/logical/$id"); extra()
    }

    private fun scanResult(vararg items: JsonObject) = buildJsonObject { put("workspaces", JsonArray(items.toList())) }

    private fun assertNoNativeIo() {
        coVerify(exactly = 0) {
            localCommands.runCommandSync(any(), any(), any())
            localCommands.runCommandSyncWithExit(any(), any(), any())
            remoteCommands.runCommandSync(any(), any(), any())
            remoteCommands.runCommandSyncWithExit(any(), any(), any())
            connection.updateWorkspaceSymlink(any())
            sessions.deleteSessionsByWorkspace(any<String>())
            sessions.deleteSessionsByWorkspace(any<WorkspaceRef>())
        }
        verify(exactly = 0) { localFiles.readFile(any()); remoteFiles.readFile(any()) }
        assertTrue(backends.backends.value.any { it === native })
        assertTrue(backends.activeBackendId.value != native.id)
    }

    private companion object {
        const val PLUGIN = "workspace.fixture"
    }
}
