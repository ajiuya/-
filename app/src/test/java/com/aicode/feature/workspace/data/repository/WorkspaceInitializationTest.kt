package com.aicode.feature.workspace.data.repository

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.aicode.feature.credentials.domain.repository.CredentialRepository
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.remote.RemoteAuth
import com.aicode.feature.workspace.presentation.WorkspaceViewModel
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WorkspaceInitializationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mode = ExecutionModeHolder()
    private val connection = mockk<RemoteSshConnection>()
    private val credentials = mockk<CredentialInjectSettingsRepository>()
    private val credentialRepository = mockk<CredentialRepository>()
    private val connectionState = MutableStateFlow(ConnectionState.CONNECTED)
    private val identityState = MutableStateFlow<RemoteConnectionIdentity?>(null)
    private var remoteConfig = config()
    private var remoteIdentity = RemoteConnectionIdentity(mockk(), "/home/fixture")
    private var remoteListing = "remote\n"
    private lateinit var context: Context
    private lateinit var settings: ContainerSettingsRepository
    private lateinit var repository: WorkspaceRepository
    private lateinit var files: File
    private lateinit var settingsOwner: Job
    private val actualConnections = mutableListOf<RemoteSshConnection>()

    private fun newConnection(): RemoteSshConnection {
        val general = mockk<GeneralSettingsRepository>()
        every { general.sftpChannelLimitFlow } returns flowOf(3)
        return RemoteSshConnection(mockk(), mockk(), mockk(), mockk(), general).also { actualConnections += it }
    }

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        files = temporary.newFolder("files")
        context = mockk()
        every { context.applicationContext } returns context
        every { context.filesDir } returns files
        every { context.getString(any()) } returns "initialization failed"
        every { context.getString(any(), any(), any()) } returns "unavailable workspace fallback"
        settingsOwner = SupervisorJob()
        settings = ContainerSettingsRepository(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + settingsOwner),
            produceFile = { File(files, "profiles.preferences_pb") }
        ))
        identityState.value = remoteIdentity
        every { connection.config } answers { remoteConfig }
        every { connection.remoteHome } answers { remoteIdentity.home }
        every { connection.connectionState } returns connectionState
        every { connection.identityState } returns identityState
        every { connection.isConnected() } answers { connectionState.value == ConnectionState.CONNECTED }
        every { connection.captureIdentity() } answers { remoteIdentity }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== remoteIdentity || connectionState.value != ConnectionState.CONNECTED) {
                throw CancellationException("changed connection")
            }
        }
        every { connection.startExecSession(any(), any(), any()) } answers {
            val captured = secondArg<RemoteConnectionIdentity>()
            thirdArg<() -> Unit>().invoke()
            connection.checkIdentity(captured)
            command(if (firstArg<String>().startsWith("cd ")) remoteListing else "")
        }
        coEvery { connection.updateWorkspaceSymlink(any(), any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            connection.checkIdentity(secondArg())
        }
        every { credentials.serverKey(any(), any()) } returns "fixture-server"
        every { credentials.isAutoInjectEnabled(any()) } returns false
        val general = mockk<GeneralSettingsRepository>()
        every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
        repository = WorkspaceRepository(context, mode, connection, PathHomeResolver(mode, connection),
            mockk<SessionUseCase>(), general, credentials, credentialRepository, settings)
    }

    @After
    fun tearDown() = runBlocking {
        try {
            for (actual in actualConnections) {
                val scope = RemoteSshConnection::class.java.getDeclaredField("sftpScope")
                    .apply { isAccessible = true }.get(actual) as CoroutineScope
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            settingsOwner.cancelAndJoin()
        } finally { unmockkObject(FileLogger) }
    }

    @Test
    fun concurrentPluginLaunchesStayOutOfLocalSelectionAndBothWorkspaceInventories() = runBlocking {
        val projects = repository.pluginLaunchProjects
        val launches = (1..12).map { index ->
            async(Dispatchers.IO) { PluginLaunchDirectory.prepare(projects, "sample.${index % 2}", "v1") }
        }.awaitAll()
        assertEquals(2, launches.map { it.directory }.distinct().size)
        val base = requireNotNull(launches.first().directory.parentFile)
        assertTrue(PluginLaunchDirectory.isReserved(projects, base.name))
        launches.forEach { it.checkCurrent() }
        repository.initialize()
        assertEquals("default", repository.current.value?.name)
        repository.selectWorkspace(base.name)
        assertEquals("default", repository.current.value?.name)
        localDirectory(".ordinary")
        localDirectory("${base.name}-other")
        repository.refreshAvailability()
        val expected = setOf("default", ".ordinary", "${base.name}-other")
        assertEquals(expected, repository.workspaces.value.map { it.name }.toSet())
        assertEquals(expected, repository.captureBackupLocalWorkspaces().map { it.workspace.name }.toSet())
        assertNull(repository.createWorkspace(base.name))
        repository.deleteWorkspace(base.name)
        launches.forEach { it.checkCurrent() }
    }

    @Test
    fun aUserDirectoryWithTheLaunchNameIsNotClaimedHiddenOrModified() = runBlocking {
        val user = localDirectory(".ajiu-plugin-launch")
        val sentinel = File(user, "keep.txt").apply { writeText("existing project") }
        assertThrows(IOException::class.java) {
            PluginLaunchDirectory.prepare(repository.pluginLaunchProjects, "sample.plugin", "v1")
        }
        repository.initialize()
        assertEquals(user.path, repository.current.value?.path)
        assertEquals(user.path, repository.workspaces.value.single().path)
        assertEquals(user.path, repository.captureBackupLocalWorkspaces().single().workspace.path)
        assertEquals(listOf(sentinel), user.listFiles()!!.toList())
        assertEquals("existing project", sentinel.readText())
    }

    @Test
    fun recheckRejectsReplacedParentEvenWhenTheOriginalLaunchLeafWasMovedBack() {
        val projects = repository.pluginLaunchProjects
        val launch = PluginLaunchDirectory.prepare(projects, "sample.plugin", "v1")
        val base = requireNotNull(launch.directory.parentFile)
        val moved = temporary.root.resolve("moved")
        Files.move(base.toPath(), moved.toPath())
        assertThrows(IOException::class.java) { launch.checkCurrent() }
        assertFalse(base.exists())
        assertTrue(base.mkdir())
        Files.move(moved.resolve(launch.directory.name).toPath(), launch.directory.toPath())
        assertThrows(IOException::class.java) { launch.checkCurrent() }
        assertFalse(PluginLaunchDirectory.isReserved(projects, base.name))
        assertThrows(IOException::class.java) { PluginLaunchDirectory.prepare(projects, "sample.plugin", "v1") }
    }

    @Test
    fun linkedProjectsOrServiceParentCannotReceiveLaunchFiles() {
        val projects = repository.pluginLaunchProjects
        val target = temporary.newFolder("elsewhere")
        Files.createSymbolicLink(projects.toPath(), target.toPath())
        assertThrows(IOException::class.java) { PluginLaunchDirectory.prepare(projects, "sample.plugin", "v1") }
        Files.delete(projects.toPath())
        assertTrue(projects.mkdir())
        Files.createSymbolicLink(projects.resolve(".ajiu-plugin-launch").toPath(), target.toPath())
        assertThrows(IOException::class.java) { PluginLaunchDirectory.prepare(projects, "sample.plugin", "v1") }
        assertTrue(target.list()!!.isEmpty())
    }

    @Test
    fun repeatedAndConcurrentInitializationPreservesSelectionObjectWithoutNullEmission() = runBlocking {
        localDirectory("one")
        repository.initialize()
        val first = repository.selection.value
        val emissions = Collections.synchronizedList(mutableListOf<Workspace?>())
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repository.current.collect { emissions.add(it) }
        }
        try {
            (1..6).map { async(Dispatchers.Default) { repository.initialize() } }.awaitAll()
            assertSame(first, repository.selection.value)
            assertEquals(listOf(first.workspace), emissions.toList())
            assertTrue(repository.initialized.value)
            assertFalse(repository.initializing.value)
        } finally { collector.cancelAndJoin() }
    }

    @Test
    fun repeatInitializationDoesNotRescanButExplicitAvailabilityRefreshDoes() = runBlocking {
        localDirectory("one")
        repository.initialize()
        val selected = repository.selection.value
        localDirectory("two")
        repository.initialize()
        assertEquals(listOf("one"), repository.workspaces.value.map { it.name })
        repository.refreshAvailability()
        assertEquals(listOf("one", "two"), repository.workspaces.value.map { it.name })
        assertSame(selected, repository.selection.value)
    }

    @Test
    fun explicitRefreshFallsBackWhenSelectedDirectoryDisappears() = runBlocking {
        val one = localDirectory("one")
        localDirectory("two")
        repository.initialize()
        val selected = repository.selection.value
        assertEquals("one", selected.workspace?.name)
        assertTrue(one.delete())
        repository.refreshAvailability()
        assertEquals("two", repository.current.value?.name)
        assertNotSame(selected, repository.selection.value)
        assertNotNull(repository.initError.value)
        assertTrue(repository.initialized.value)
        repository.consumeInitError()
        assertNull(repository.initError.value)
    }

    @Test
    fun refreshFallbackPreparationCannotOverwriteUsersNewSelectionOrSavedChoice() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        remoteListing = "alpha\nbeta\nselected\n"
        coEvery { connection.updateWorkspaceSymlink(any()) } returns Unit
        repository.initialize()
        repository.selectWorkspace("selected")
        remoteListing = "alpha\nbeta\n"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { connection.updateWorkspaceSymlink("/remote/alpha", any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            thirdArg<() -> Unit>().invoke()
        }
        val refresh = async(Dispatchers.Default) { repository.refreshAvailability() }
        try {
            withTimeout(3_000) { entered.await() }
            val selection = async(start = CoroutineStart.UNDISPATCHED) { repository.selectWorkspace("beta") }
            assertFalse(selection.isCompleted)
            release.complete(Unit)
            withTimeout(3_000) { selection.await() }
            val userSelection = repository.selection.value
            withTimeout(3_000) { refresh.await() }
            assertSame(userSelection, repository.selection.value)
            assertEquals("beta", repository.current.value?.name)
            assertEquals(listOf("alpha", "beta"), repository.workspaces.value.map { it.name })
            assertTrue(repository.initialized.value)
            assertFalse(repository.initializing.value)
            assertNull(repository.initError.value)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
            val general = mockk<GeneralSettingsRepository>()
            every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
            val reopened = WorkspaceRepository(context, mode, connection, PathHomeResolver(mode, connection),
                mockk<SessionUseCase>(), general, credentials, credentialRepository, settings)
            reopened.initialize()
            assertEquals("beta", reopened.current.value?.name)
        } finally {
            release.complete(Unit)
            refresh.cancelAndJoin()
        }
    }

    @Test
    fun lateOldSymlinkIsReconciledToFinalUserSelectionBeforeReady() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        remoteListing = "alpha\nbeta\nselected\n"
        val linked = AtomicReference<String>()
        coEvery { connection.updateWorkspaceSymlink(any()) } coAnswers { linked.set(firstArg()) }
        coEvery { connection.updateWorkspaceSymlink(any(), any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            linked.set(firstArg())
        }
        repository.initialize()
        repository.selectWorkspace("selected")
        remoteListing = "alpha\nbeta\n"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { connection.updateWorkspaceSymlink("/remote/alpha", any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            entered.complete(Unit)
            release.await()
            linked.set(firstArg())
            thirdArg<() -> Unit>().invoke()
        }
        val refresh = async(Dispatchers.Default) { repository.refreshAvailability() }
        try {
            withTimeout(3_000) { entered.await() }
            val selection = async(start = CoroutineStart.UNDISPATCHED) { repository.selectWorkspace("beta") }
            assertFalse(selection.isCompleted)
            release.complete(Unit)
            withTimeout(3_000) { selection.await() }
            val userSelection = repository.selection.value
            assertEquals("/remote/beta", linked.get())
            withTimeout(3_000) { refresh.await() }
            assertEquals("/remote/beta", linked.get())
            assertSame(userSelection, repository.selection.value)
            assertEquals("beta", repository.current.value?.name)
            assertTrue(repository.initialized.value)
            assertFalse(repository.initializing.value)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/alpha", any(), any()) }
            coVerify(exactly = 1) { connection.updateWorkspaceSymlink("/remote/beta", any(), any()) }
        } finally {
            release.complete(Unit)
            refresh.cancelAndJoin()
        }
    }

    @Test
    fun modeAToBToAWithoutInitializingMiddleModeStillCreatesNewAuthority() = runBlocking {
        localDirectory("one")
        repository.initialize()
        val first = repository.selection.value
        mode.setMode(ExecutionMode.REMOTE_SSH)
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        repository.initialize()
        assertEquals(first.workspace, repository.current.value)
        assertNotSame(first, repository.selection.value)
    }

    @Test
    fun profileAToBToAAndSameIdConfigurationEditsCreateNewAuthority() = runBlocking {
        localDirectory("one")
        settings.setActiveProfile("a")
        repository.initialize()
        val original = repository.selection.value
        val originalWorkspace = requireNotNull(original.workspace)
        assertEquals(WorkspaceRef.nativeLocal(ContainerProfile.BUILTIN_ID, originalWorkspace.path), originalWorkspace.ref)
        settings.setActiveProfile("b")
        settings.setActiveProfile("a")
        repository.initialize()
        val afterSelection = repository.selection.value
        assertNotSame(original, afterSelection)
        assertNotEquals(original.id, afterSelection.id)
        assertEquals(originalWorkspace, afterSelection.workspace)
        assertEquals(originalWorkspace.ref, afterSelection.workspace?.ref)
        settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(id = "a", env = mapOf("EDITOR" to "vim")))
        repository.initialize()
        assertNotSame(afterSelection, repository.selection.value)
        assertNotEquals(afterSelection.id, repository.selection.value.id)
        assertEquals(
            originalWorkspace.copy(ref = WorkspaceRef.nativeLocal("a", originalWorkspace.path)),
            repository.current.value
        )
    }

    @Test
    fun changedEffectiveFallbackProfileInvalidatesReadySourceAndOldSnapshot() = runBlocking {
        localDirectory("one")
        listOf("a", "b", "c").forEachIndexed { index, id ->
            settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(id = id, createdAt = index + 1L))
        }
        settings.reorderCustomProfiles(listOf("a", "b", "c"))
        settings.setActiveProfile("a")
        settings.deleteCustomProfile("a")
        settings.setActiveProfile("missing")
        assertEquals("b", settings.captureProfileSnapshot().activeProfile.id)
        repository.initialize()
        val selected = repository.selection.value
        val revision = settings.profileConfigurationRevision
        val selectionRevision = settings.activeProfileSelectionRevision
        val originalSnapshot = settings.captureProfileSnapshot()
        assertEquals("missing", originalSnapshot.selectedProfileId)
        settings.reorderCustomProfiles(listOf("c", "b"))
        assertEquals("c", settings.captureProfileSnapshot().activeProfile.id)
        assertEquals(revision + 1, settings.profileConfigurationRevision)
        assertEquals(selectionRevision, settings.activeProfileSelectionRevision)
        assertTrue(runCatching { settings.checkProfileSnapshot(originalSnapshot) }.exceptionOrNull() is CancellationException)
        localDirectory("two")
        repository.initialize()
        assertNotSame(selected, repository.selection.value)
        assertEquals(listOf("one", "two"), repository.workspaces.value.map { it.name })
        val middleSelection = repository.selection.value
        settings.reorderCustomProfiles(listOf("b", "c"))
        assertEquals("b", settings.captureProfileSnapshot().activeProfile.id)
        assertEquals(revision + 2, settings.profileConfigurationRevision)
        assertTrue(runCatching { settings.checkProfileSnapshot(originalSnapshot) }.exceptionOrNull() is CancellationException)
        repository.initialize()
        assertNotSame(selected, repository.selection.value)
        assertNotSame(middleSelection, repository.selection.value)
    }

    @Test
    fun firstDisplayOrderMigrationInvalidatesChangedFallbackOnlyOnce() = runBlocking {
        localDirectory("one")
        settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(id = "b", createdAt = 1L))
        settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(id = "c", createdAt = 2L))
        settings.setActiveProfile("missing")
        settings.reorderCustomProfiles(listOf("b", "c"))
        val original = settings.captureProfileSnapshot()
        assertEquals("b", original.activeProfile.id)
        repository.initialize()
        val selected = repository.selection.value
        settings.ensureProfileDisplayOrder()
        assertEquals("c", settings.captureProfileSnapshot().activeProfile.id)
        assertEquals(original.configurationRevision + 1, settings.profileConfigurationRevision)
        assertTrue(runCatching { settings.checkProfileSnapshot(original) }.exceptionOrNull() is CancellationException)
        repository.initialize()
        val migrated = repository.selection.value
        assertNotSame(selected, migrated)
        settings.ensureProfileDisplayOrder()
        assertEquals(original.configurationRevision + 1, settings.profileConfigurationRevision)
        repository.initialize()
        assertSame(migrated, repository.selection.value)
    }

    @Test
    fun displayReorderWithValidActiveProfilePreservesAuthorityAndDoesNotRescan() = runBlocking {
        localDirectory("one")
        listOf("a", "b", "c").forEachIndexed { index, id ->
            settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(id = id, createdAt = index + 1L))
        }
        settings.setActiveProfile("a")
        repository.initialize()
        val selected = repository.selection.value
        val snapshot = settings.captureProfileSnapshot()
        localDirectory("two")
        settings.reorderCustomProfiles(listOf("c", "b", "a"))
        settings.ensureProfileDisplayOrder()
        settings.checkProfileSnapshot(snapshot)
        assertEquals(snapshot.configurationRevision, settings.profileConfigurationRevision)
        repository.initialize()
        assertSame(selected, repository.selection.value)
        assertEquals(listOf("one"), repository.workspaces.value.map { it.name })
    }

    @Test
    fun concurrentInitializersWaitingForOneConnectionReuseTheResultAndSelection() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        connectionState.value = ConnectionState.CONNECTING
        identityState.value = null
        val waitingCaptures = CountDownLatch(2)
        val observedIdentity = mockk<StateFlow<RemoteConnectionIdentity?>>()
        every { observedIdentity.value } answers {
            val captured = identityState.value
            waitingCaptures.countDown()
            captured
        }
        every { connection.identityState } returns observedIdentity
        val observed = Collections.synchronizedList(mutableListOf<Workspace?>())
        val selections = Collections.synchronizedList(mutableListOf<WorkspaceRepository.Selection>())
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repository.selection.collect { value ->
                observed.add(value.workspace)
                if (value.workspace != null) selections.add(value)
            }
        }
        try {
            val first = async(Dispatchers.Default) { repository.initialize() }
            val second = async(Dispatchers.Default) { repository.initialize() }
            assertTrue(withContext(Dispatchers.IO) { waitingCaptures.await(3, TimeUnit.SECONDS) })
            identityState.value = remoteIdentity
            connectionState.value = ConnectionState.CONNECTED
            withTimeout(5_000) { awaitAll(first, second) }
            assertEquals(1, selections.size)
            val firstReadyIndex = observed.indexOfFirst { it != null }
            assertTrue(observed.drop(firstReadyIndex).none { it == null })
            assertSame(selections.single(), repository.selection.value)
            val token = requireNotNull(repository.browserWorkspaceToken.value)
            repository.initialize()
            assertSame(token, repository.browserWorkspaceToken.value)
            coVerify(exactly = 1) { connection.updateWorkspaceSymlink(any(), any(), any()) }
        } finally {
            connectionState.value = ConnectionState.FAILED
            collector.cancelAndJoin()
        }
    }

    @Test
    fun remoteReconnectToSameConfigurationDoesNotReuseOldAuthorityOrRepeatSameSourcePreparation() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        repository.initialize()
        val first = repository.selection.value
        repository.initialize()
        assertSame(first, repository.selection.value)
        coVerify(exactly = 1) { connection.updateWorkspaceSymlink(any(), any(), any()) }
        reconnect()
        val second = reconnect()
        repository.initialize()
        assertNotSame(first, repository.selection.value)
        coVerify(exactly = 1) { connection.updateWorkspaceSymlink("/remote/remote", second, any()) }
        verify(exactly = 0) { connection.startExecSession(any()) }
    }

    @Test
    fun remoteConfigurationChangesIncludingRootAndUsernameInvalidateReadyInitialization() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        repository.initialize()
        val first = repository.selection.value
        remoteConfig = remoteConfig.copy(username = "other", remoteWorkspacePath = "/new-root")
        repository.initialize()
        assertNotSame(first, repository.selection.value)
        assertEquals("/new-root/remote", repository.current.value?.path)
        remoteConfig = config()
        repository.initialize()
        assertNotSame(first, repository.selection.value)
        assertEquals("/remote/remote", repository.current.value?.path)
    }

    @Test
    fun queuedOldRemoteRequestCannotClearNewSourcesReadySelection() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val original = remoteIdentity
        val firstRead = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observedIdentity = mockk<StateFlow<RemoteConnectionIdentity?>>()
        every { observedIdentity.value } answers {
            if (firstRead.getAndSet(false)) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS)) { "old capture was not released" }
                original
            } else remoteIdentity
        }
        every { connection.identityState } returns observedIdentity
        val old = async(Dispatchers.Default) { runCatching { repository.initialize() }.exceptionOrNull() }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            remoteConfig = remoteConfig.copy(host = "new-source.invalid")
            reconnect()
            repository.initialize()
            val newSelection = repository.selection.value
            val newBrowserToken = requireNotNull(repository.browserWorkspaceToken.value)
            assertTrue(repository.initialized.value)
            release.countDown()
            assertTrue(withTimeout(3_000) { old.await() } is CancellationException)
            assertSame(newSelection, repository.selection.value)
            assertSame(newBrowserToken, repository.browserWorkspaceToken.value)
            assertTrue(repository.initialized.value)
            assertFalse(repository.initializing.value)
            assertNull(repository.initError.value)
            coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), original, any()) }
        } finally {
            release.countDown()
            old.cancelAndJoin()
        }
    }

    @Test
    fun lateRemoteListCannotPublishIntoNewModeAndNewModeCanInitializeAfterIt() = runBlocking {
        localDirectory("local")
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers {
            blockingCommand(entered, release)
        }
        val observed = Collections.synchronizedList(mutableListOf<Workspace?>())
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repository.current.collect { observed.add(it) }
        }
        try {
            val old = async(Dispatchers.Default) { runCatching { repository.initialize() }.exceptionOrNull() }
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            mode.setMode(ExecutionMode.LOCAL_PROOT)
            val current = async(Dispatchers.Default) { repository.initialize() }
            release.countDown()
            assertTrue(withTimeout(5_000) { old.await() } is CancellationException)
            withTimeout(5_000) { current.await() }
            assertEquals("local", repository.current.value?.name)
            assertTrue(observed.none { it?.path == "/remote/stale" })
            coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), any(), any()) }
            assertTrue(repository.initialized.value)
        } finally {
            release.countDown()
            collector.cancelAndJoin()
        }
    }

    @Test
    fun lateRemoteListAfterReconnectCannotUpdateSymlinkOrReadyState() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers {
            blockingCommand(entered, release)
        }
        try {
            val old = async(Dispatchers.Default) { runCatching { repository.initialize() }.exceptionOrNull() }
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            reconnect()
            release.countDown()
            assertTrue(withTimeout(5_000) { old.await() } is CancellationException)
            assertNull(repository.current.value)
            assertFalse(repository.initialized.value)
            assertFalse(repository.initializing.value)
            coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), any(), any()) }
        } finally { release.countDown() }
    }

    @Test
    fun lateRemoteListCannotPublishAfterProfileConfigurationChanges() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers {
            blockingCommand(entered, release)
        }
        try {
            val old = async(Dispatchers.Default) { runCatching { repository.initialize() }.exceptionOrNull() }
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(env = mapOf("EDITOR" to "vim")))
            release.countDown()
            assertTrue(withTimeout(5_000) { old.await() } is CancellationException)
            assertNull(repository.current.value)
            assertFalse(repository.initialized.value)
            coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), any(), any()) }
        } finally { release.countDown() }
    }

    @Test
    fun cancelledInitializationClosesBlockedCommandAndCanRetry() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = blockingCommand(entered, release)
        every { blocked.close() } answers { release.countDown() }
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } returns blocked
        val pending = async(Dispatchers.Default) { repository.initialize() }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            withTimeout(5_000) { pending.cancelAndJoin() }
            assertFalse(repository.initialized.value)
            assertFalse(repository.initializing.value)
            assertNull(repository.current.value)
            verify(atLeast = 1) { blocked.close() }
            every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers { command(remoteListing) }
            repository.initialize()
            assertTrue(repository.initialized.value)
        } finally {
            release.countDown()
            pending.cancelAndJoin()
        }
    }

    @Test
    fun connectionWaitTimesOutWithRetryableErrorInsteadOfEndlessLoading() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        connectionState.value = ConnectionState.CONNECTING
        identityState.value = null
        val failure = withTimeout(7_000) { runCatching { repository.initialize() }.exceptionOrNull() }
        assertTrue(failure is IOException)
        assertFalse(repository.initializing.value)
        assertFalse(repository.initialized.value)
        assertNotNull(repository.initError.value)
        verify(exactly = 0) { connection.startExecSession(any(), any(), any()) }
    }

    @Test
    fun failedInitializationDoesNotBecomeReadyAndRetryCanSucceed() = runBlocking {
        val blocker = File(files, "projects").apply { writeText("blocked") }
        val failure = runCatching { repository.initialize() }.exceptionOrNull()
        assertNotNull(failure)
        assertFalse(repository.initialized.value)
        assertFalse(repository.initializing.value)
        assertNotNull(repository.initError.value)
        repository.consumeInitError()
        assertNotNull(repository.initError.value)
        assertTrue(blocker.delete())
        localDirectory("repaired")
        repository.initialize()
        assertTrue(repository.initialized.value)
        assertFalse(repository.initializing.value)
        assertNull(repository.initError.value)
        assertEquals("repaired", repository.current.value?.name)
    }

    @Test
    fun failedRemoteListIsNotTreatedAsAnEmptyWorkspaceToCreateDefault() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } throws IOException("list failed")
        assertTrue(runCatching { repository.initialize() }.exceptionOrNull() is IOException)
        assertFalse(repository.initialized.value)
        assertFalse(repository.initializing.value)
        assertNull(repository.current.value)
        verify(exactly = 0) { connection.startExecSession(match { it.contains("/remote/default") }, any(), any()) }
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers { command(remoteListing) }
        repository.initialize()
        assertEquals("remote", repository.current.value?.name)
        assertTrue(repository.initialized.value)
    }

    @Test
    fun connectionFailureEndsLoadingAndRetryCanUseNewConnection() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        connectionState.value = ConnectionState.FAILED
        identityState.value = null
        assertTrue(runCatching { repository.initialize() }.exceptionOrNull() is IOException)
        assertFalse(repository.initializing.value)
        assertFalse(repository.initialized.value)
        assertNotNull(repository.initError.value)
        connectionState.value = ConnectionState.CONNECTED
        reconnect()
        repository.initialize()
        assertTrue(repository.initialized.value)
        assertNull(repository.initError.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun viewModelReinitializesFailedNewConfigurationEvenWhenIdentityRemainsNull() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        mode.setMode(ExecutionMode.REMOTE_SSH)
        identityState.value = null
        connectionState.value = ConnectionState.DISCONNECTED
        val firstSelection = repository.selection.value
        val store = ViewModelStore()
        try {
            val viewModel = WorkspaceViewModel(repository, mode)
            store.put("workspace", viewModel)
            withTimeout(3_000) { repository.selection.first { it !== firstSelection } }
            remoteConfig = remoteConfig.copy(host = "failed-new.invalid")
            connectionState.value = ConnectionState.CONNECTING
            connectionState.value = ConnectionState.FAILED
            withTimeout(3_000) { viewModel.initError.first { it != null } }
            withTimeout(3_000) { viewModel.initializing.first { !it } }
            assertNull(viewModel.current.value)
            assertFalse(viewModel.initialized.value)
            assertNotNull(viewModel.initError.value)
            verify(exactly = 0) { connection.startExecSession(any(), any(), any()) }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun credentialPreparationUsesSameFrozenIdentityAndDoesNotRecaptureAfterDaoLoad() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        every { credentials.isAutoInjectEnabled(any()) } returns true
        val captured = remoteIdentity
        every { credentialRepository.getAll() } returns flowOf(emptyList())
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } returns true
        repository.initialize()
        coVerify(exactly = 1) { connection.uploadGitCredentialConfig(emptyList(), "/remote/remote", captured, any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any()) }
    }

    @Test
    fun symlinkPreparationTimeoutClosesActualBlockedCommandAndRetryCanInitialize() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val actual = newConnection()
        val owner = mockk<SSHClient>()
        val session = mockk<Session>(relaxed = true)
        remoteIdentity = installConnection(actual, owner)
        identityState.value = remoteIdentity
        val closed = CountDownLatch(1)
        val blocked = command("")
        every { owner.startSession() } returns session
        every { session.exec(any()) } returns blocked
        every { blocked.outputStream } returns ByteArrayOutputStream()
        every { blocked.close() } answers { closed.countDown() }
        every { blocked.inputStream } returns object : InputStream() {
            override fun read(): Int {
                check(closed.await(12, TimeUnit.SECONDS)) { "timeout did not close symlink command" }
                throw IOException("closed")
            }
        }
        coEvery { connection.updateWorkspaceSymlink(any(), any(), any()) } coAnswers {
            actual.updateWorkspaceSymlink(firstArg(), secondArg(), thirdArg())
        }
        val failure = withTimeout(13_000) { runCatching { repository.initialize() }.exceptionOrNull() }
        assertTrue(failure is IOException)
        assertEquals(0L, closed.count)
        assertFalse(repository.initialized.value)
        assertFalse(repository.initializing.value)
        assertNotNull(repository.initError.value)
        every { session.exec(any()) } answers { command("done\n").also { every { it.outputStream } returns ByteArrayOutputStream() } }
        repository.initialize()
        assertTrue(repository.initialized.value)
        assertNull(repository.initError.value)
    }

    @Test
    fun credentialPreparationTimeoutClosesActualBlockedChannelAndLeavesRetryableFailure() = runBlocking {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val actual = newConnection()
        val owner = mockk<SSHClient>()
        remoteIdentity = installConnection(actual, owner)
        identityState.value = remoteIdentity
        val channel = mockk<SFTPClient>(relaxed = true)
        every { owner.newSFTPClient() } returns channel
        every { channel.getSFTPEngine().getSubsystem().isOpen } returns true
        val closed = CountDownLatch(1)
        every { channel.close() } answers { closed.countDown() }
        every { channel.mkdirs(any()) } answers {
            check(closed.await(12, TimeUnit.SECONDS)) { "timeout did not close credential channel" }
            throw IOException("closed")
        }
        every { credentials.isAutoInjectEnabled(any()) } returns true
        every { credentialRepository.getAll() } returns flowOf(emptyList())
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers {
            actual.uploadGitCredentialConfig(firstArg(), secondArg(), thirdArg(), arg(3))
        }
        val failure = withTimeout(13_000) { runCatching { repository.initialize() }.exceptionOrNull() }
        assertTrue(failure is IOException)
        assertEquals(0L, closed.count)
        assertFalse(repository.initialized.value)
        assertFalse(repository.initializing.value)
        assertNotNull(repository.initError.value)
        verify(exactly = 0) { channel.open(any<String>(), any<Set<net.schmizz.sshj.sftp.OpenMode>>()) }
    }

    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun symlinkChildBudgetExpiryDuringSessionOpenClosesSessionWithoutDispatchingExec() = runBlocking {
        val actual = newConnection()
        val owner = mockk<SSHClient>()
        val session = mockk<Session>(relaxed = true)
        val captured = installConnection(actual, owner)
        val entered = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { owner.startSession() } answers {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS)) { "session open was not released" }
            session
        }
        val pending = async(Dispatchers.Default) {
            withTimeoutOrNull(1_000) {
                val budget = currentCoroutineContext()[Job]!!
                val hook = budget.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                    if (cause != null) expired.countDown()
                }
                try { actual.updateWorkspaceSymlink("/captured/project", captured) {} } finally { hook.dispose() }
            }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            assertTrue(withContext(Dispatchers.IO) { expired.await(3, TimeUnit.SECONDS) })
            release.countDown()
            assertNull(withTimeout(3_000) { pending.await() })
            verify(exactly = 0) { session.exec(any()) }
            verify(exactly = 1) { session.close() }
        } finally {
            release.countDown()
            pending.cancelAndJoin()
        }
    }

    @Test
    fun realFrozenExecRejectsReconnectDuringStartAndClosesOriginalSessionBeforeExec() {
        val actual = newConnection()
        val originalOwner = mockk<SSHClient>()
        val replacementOwner = mockk<SSHClient>()
        val session = mockk<Session>(relaxed = true)
        val original = installConnection(actual, originalOwner)
        every { originalOwner.startSession() } answers {
            installConnection(actual, replacementOwner)
            session
        }
        assertTrue(runCatching { actual.startExecSession("must not run", original) {} }.exceptionOrNull() is CancellationException)
        verify(exactly = 1) { session.close() }
        verify(exactly = 0) { session.exec(any()) }
        verify(exactly = 0) { replacementOwner.startSession() }
    }

    @Test
    fun realFrozenExecClosesCommandIfReconnectOccursDuringExecAndNeverUsesNewOwner() {
        val actual = newConnection()
        val originalOwner = mockk<SSHClient>()
        val replacementOwner = mockk<SSHClient>()
        val session = mockk<Session>(relaxed = true)
        val result = command("")
        every { result.outputStream } returns ByteArrayOutputStream()
        val original = installConnection(actual, originalOwner)
        every { originalOwner.startSession() } returns session
        every { session.exec(any()) } answers {
            installConnection(actual, replacementOwner)
            result
        }
        assertTrue(runCatching { actual.startExecSession("captured", original) {} }.exceptionOrNull() is CancellationException)
        verify(exactly = 1) { result.close() }
        verify(exactly = 1) { session.close() }
        verify(exactly = 0) { replacementOwner.startSession() }
    }

    @Test
    fun realFrozenSymlinkAndCredentialsRejectStaleIdentityBeforeOpeningNewTransport() = runBlocking {
        val actual = newConnection()
        val original = installConnection(actual, mockk())
        val replacementOwner = mockk<SSHClient>()
        installConnection(actual, replacementOwner)
        assertTrue(runCatching { actual.updateWorkspaceSymlink("/captured/project", original) {} }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { actual.uploadGitCredentialConfig(emptyList(), "/captured/project", original) {} }.exceptionOrNull() is CancellationException)
        verify(exactly = 0) { replacementOwner.startSession() }
        verify(exactly = 0) { replacementOwner.newSFTPClient() }
    }

    @Test
    fun realFrozenExecChecksFullSourceAgainAfterSessionOpen() {
        val actual = newConnection()
        val owner = mockk<SSHClient>()
        val session = mockk<Session>(relaxed = true)
        val captured = installConnection(actual, owner)
        val sourceCurrent = AtomicBoolean(true)
        every { owner.startSession() } answers { sourceCurrent.set(false); session }
        val failure = runCatching {
            actual.startExecSession("must not run", captured) {
                if (!sourceCurrent.get()) throw CancellationException("mode/profile changed")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        verify(exactly = 0) { session.exec(any()) }
        verify(exactly = 1) { session.close() }
    }

    @Test
    fun realQueuedCredentialPreparationChecksFullSourceAfterTakingMutex() = runBlocking {
        val actual = newConnection()
        val owner = mockk<SSHClient>()
        val captured = installConnection(actual, owner)
        val mutex = RemoteSshConnection::class.java.getDeclaredField("credentialSyncMutex").run {
            isAccessible = true
            get(actual) as Mutex
        }
        val entered = CompletableDeferred<Unit>()
        val sourceCurrent = AtomicBoolean(true)
        mutex.lock()
        try {
            val pending = async(Dispatchers.Default) {
                runCatching {
                    actual.uploadGitCredentialConfig(emptyList(), "/captured/project", captured) {
                        entered.complete(Unit)
                        if (!sourceCurrent.get()) throw CancellationException("mode/profile changed")
                    }
                }.exceptionOrNull()
            }
            withTimeout(3_000) { entered.await() }
            sourceCurrent.set(false)
            mutex.unlock()
            assertTrue(withTimeout(3_000) { pending.await() } is CancellationException)
            verify(exactly = 0) { owner.newSFTPClient() }
        } finally {
            if (mutex.isLocked) mutex.unlock()
        }
    }

    private fun installConnection(actual: RemoteSshConnection, owner: SSHClient): RemoteConnectionIdentity {
        every { owner.isConnected } returns true
        every { owner.isAuthenticated } returns true
        val identity = RemoteConnectionIdentity(owner, "/home/fixture")
        mapOf("sshClient" to owner, "activeIdentity" to identity, "remoteHome" to identity.home,
            "sftpSshClient" to owner, "sftpIdentity" to identity).forEach { (name, value) ->
            RemoteSshConnection::class.java.getDeclaredField(name).apply { isAccessible = true }.set(actual, value)
        }
        return identity
    }

    private fun localDirectory(name: String) = File(files, "projects/$name").apply { check(mkdirs()) }

    private fun reconnect(): RemoteConnectionIdentity {
        identityState.value = null
        remoteIdentity = RemoteConnectionIdentity(mockk(), "/home/fixture")
        identityState.value = remoteIdentity
        return remoteIdentity
    }

    private fun blockingCommand(entered: CountDownLatch, release: CountDownLatch): Session.Command = command("").also { result ->
        every { result.inputStream } returns object : InputStream() {
            private val output = ByteArrayInputStream("stale\n".toByteArray())
            override fun read(): Int {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS)) { "list was not released" }
                return output.read()
            }
        }
    }

    private fun command(output: String): Session.Command = mockk(relaxed = true) {
        every { inputStream } returns ByteArrayInputStream(output.toByteArray())
        every { exitStatus } returns 0
    }

    private fun config() = RemoteConnectionConfig("fixture.invalid", username = "fixture", auth = RemoteAuth.Password("test-only"),
        remoteWorkspacePath = "/remote")
}
