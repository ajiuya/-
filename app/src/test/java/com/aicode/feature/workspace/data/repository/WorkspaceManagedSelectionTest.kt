package com.aicode.feature.workspace.data.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import android.content.MutableContextWrapper
import android.os.Looper
import android.view.ContextThemeWrapper
import android.webkit.WebView
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.tool.browser.BrowserManager
import com.aicode.feature.agent.domain.tool.browser.BrowserDocumentLifetime
import com.aicode.feature.agent.domain.tool.browser.BrowserConsoleEntry
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.FileAccessProvider
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Provider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.robolectric.Shadows.shadowOf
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
import com.aicode.feature.workspace.domain.UriPathResolver
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.remote.RemoteAuth
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class WorkspaceManagedSelectionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val mode = ExecutionModeHolder()
    private val connection = mockk<RemoteSshConnection>()
    private val credentialSettings = mockk<CredentialInjectSettingsRepository>()
    private val credentials = mockk<CredentialRepository>()
    private val sessions = mockk<SessionUseCase>()
    private val general = mockk<GeneralSettingsRepository>()
    private val connectionState = MutableStateFlow(ConnectionState.CONNECTED)
    private var identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
    private val identities = MutableStateFlow<RemoteConnectionIdentity?>(identity)
    private var remoteConfig = RemoteConnectionConfig(
        "fixture.invalid", username = "fixture", auth = RemoteAuth.Password("test-only"), remoteWorkspacePath = "/remote"
    )
    private var listing = "alpha\nbeta\ngamma\n"
    private val gates = mutableListOf<Gate>()
    private lateinit var context: Context
    private lateinit var files: File
    private lateinit var settingsOwner: Job
    private lateinit var settings: ContainerSettingsRepository
    private lateinit var repository: WorkspaceRepository

    @Before
    fun setUp() {
        mockkObject(FileLogger, UriPathResolver)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        files = temporary.newFolder("files")
        context = mockk()
        every { context.applicationContext } returns context
        every { context.filesDir } returns files
        every { context.getString(any()) } returns "workspace unavailable"
        every { context.getString(any(), any(), any()) } returns "workspace fallback"
        settingsOwner = SupervisorJob()
        settings = ContainerSettingsRepository(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + settingsOwner),
            produceFile = { File(files, "managed-profiles.preferences_pb") }
        ))
        every { connection.config } answers { remoteConfig }
        every { connection.remoteHome } answers { identity.home }
        every { connection.connectionState } returns connectionState
        every { connection.identityState } returns identities
        every { connection.isConnected() } answers { connectionState.value == ConnectionState.CONNECTED }
        every { connection.captureIdentity() } answers { identity }
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== identity || connectionState.value != ConnectionState.CONNECTED) {
                throw CancellationException("connection changed")
            }
        }
        every { connection.startExecSession(any(), any(), any()) } answers {
            val captured = secondArg<RemoteConnectionIdentity>()
            thirdArg<() -> Unit>().invoke()
            connection.checkIdentity(captured)
            command(if (firstArg<String>().startsWith("cd ")) listing else "")
        }
        coEvery { connection.updateWorkspaceSymlink(any(), any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            connection.checkIdentity(secondArg())
        }
        coEvery { connection.updateWorkspaceSymlink(any()) } returns Unit
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers {
            arg<() -> Unit>(3).invoke()
            connection.checkIdentity(arg(2))
            true
        }
        every { credentialSettings.serverKey(any(), any()) } returns "fixture-server"
        every { credentialSettings.isAutoInjectEnabled(any()) } returns false
        every { credentials.getAll() } returns flowOf(emptyList())
        every { general.deleteExternalWorkspaceSessionsFlow } returns flowOf(false)
        repository = newRepository()
    }

    @After
    fun tearDown() = runBlocking<Unit> {
        try {
            gates.forEach { it.release.complete(Unit) }
            if (::settingsOwner.isInitialized) settingsOwner.cancelAndJoin()
        } finally {
            unmockkObject(FileLogger, UriPathResolver)
        }
    }

    @Test
    fun sameSourceGatedRefreshPreservesTokenTabAndJavascriptCallbackUntilCommit() = runBlocking<Unit> {
        assertBrowserDuringNativeRefresh("success")
    }

    @Test
    fun sameSourceGatedRefreshFailureRevokesBrowserAndLeavesInitializationRetryable() = runBlocking<Unit> {
        assertBrowserDuringNativeRefresh("failure")
    }

    @Test
    fun realBackendRevocationDuringGatedRefreshStillRevokesTheOldBrowserImmediately() = runBlocking<Unit> {
        assertBrowserDuringNativeRefresh("revoked")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun CoroutineScope.assertBrowserDuringNativeRefresh(outcome: String) {
        val registry = ExecutionBackendRegistry()
        val ref = WorkspaceRef.nativeSsh(remoteConfig.host, remoteConfig.port, remoteConfig.username, "/remote/alpha")
        val backend = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID, ref.backendInstanceId,
            "Remote", BackendCapabilities(), mockk(), mockk(), null)
        val publication = registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        repository = newRepository(registry)
        initializeRemote()
        val selection = repository.selection.value
        val token = requireNotNull(repository.browserWorkspaceToken.value)
        val state = registry.browserWorkspaceState
        Dispatchers.setMain(Dispatchers.Unconfined)
        val browser = BrowserManager(ApplicationProvider.getApplicationContext<Context>(), mockk<FileAccessProvider>(),
            PathHomeResolver(mode, connection), state)
        val view = mockk<WebView>(relaxed = true)
        val type = BrowserManager::class.java.declaredClasses.single { it.simpleName == "TabHolder" }
        val holder = type.declaredConstructors.single { it.parameterCount == 16 }.apply { isAccessible = true }
            .newInstance("kept-tab", view, mockk<ContextThemeWrapper>(), mockk<MutableContextWrapper>(), token,
                "https://kept.invalid", "Kept", false, null, false, ArrayDeque<BrowserConsoleEntry>(), null, null, null,
                ConcurrentHashMap<String, CompletableDeferred<String>>(), null)
        @Suppress("UNCHECKED_CAST")
        val tabs = BrowserManager::class.java.getDeclaredField("tabs").apply { isAccessible = true }.get(browser) as MutableList<Any>
        tabs += holder
        BrowserManager::class.java.getDeclaredField("activeTabId").apply { isAccessible = true }.set(browser, "kept-tab")
        BrowserManager::class.java.getDeclaredMethod("publishState").apply { isAccessible = true }.invoke(browser)
        val lifetime = type.getDeclaredField("lifetime").apply { isAccessible = true }.get(holder) as BrowserDocumentLifetime
        val bridge = browser.BrowserJsBridge("kept-tab")
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { connection.startExecSession(match { it.startsWith("cd ") }, any(), any()) } answers {
            thirdArg<() -> Unit>().invoke()
            command(listing).also { query ->
                every { query.inputStream } answers {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    if (outcome == "failure") throw IOException("listing failed")
                    ByteArrayInputStream(listing.toByteArray())
                }
            }
        }
        val javascript = async(start = CoroutineStart.UNDISPATCHED) {
            browser.withWorkspace(token) { browser.evaluateJavaScript("new Promise(function(){})", "kept-tab") }
        }
        val refresh = async(Dispatchers.IO) { runCatching { repository.refreshAvailability() } }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(repository.initializing.value)
            assertTrue(repository.initialized.value)
            assertTrue(state.isCurrent(token))
            assertFalse(javascript.isCompleted)
            assertEquals("kept-tab", browser.withWorkspace(token) { browser.getActiveTabId() })
            assertEquals(listOf("kept-tab"), browser.state.value.tabs.map { it.id })
            bridge.resolve(lifetime.pendingJsCalls.keys.single(), "still-current")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("still-current", withTimeout(5_000) { javascript.await() })
            verify(exactly = 0) { view.destroy() }
            if (outcome == "revoked") {
                registry.revoke(publication)
                assertFalse(state.isCurrent(token))
                assertNull(repository.browserWorkspaceToken.value)
            }
            release.countDown()
            val result = withTimeout(5_000) { refresh.await() }
            assertSame(selection, repository.selection.value)
            if (outcome == "success") {
                result.getOrThrow()
                assertSame(token, repository.browserWorkspaceToken.value)
                assertTrue(state.isCurrent(token))
                assertEquals(listOf("kept-tab"), browser.state.value.tabs.map { it.id })
                verify(exactly = 0) { view.destroy() }
            } else {
                assertTrue(result.isFailure)
                assertFalse(repository.initialized.value)
                assertNull(repository.browserWorkspaceToken.value)
                assertFalse(state.isCurrent(token))
                verify(exactly = 1) { view.destroy() }
            }
        } finally {
            release.countDown()
            javascript.cancelAndJoin()
            refresh.cancelAndJoin()
            browser.destroy()
            shadowOf(Looper.getMainLooper()).idle()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun uninitializedRepositoryRejectsCaptureAndSelectionWithoutRemotePreparation() = runBlocking<Unit> {
        val target = Workspace("alpha", "/remote/alpha", WorkspaceType.REMOTE)
        val before = repository.selection.value
        assertThrows(IllegalStateException::class.java) { repository.captureManagementTarget(target) }
        assertTrue(runCatching { repository.selectManagedWorkspace(target, before.id) }.exceptionOrNull() is IllegalStateException)
        assertSame(before, repository.selection.value)
        assertNull(repository.current.value)
        assertFalse(repository.initialized.value)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), any(), any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
    }

    @Test
    fun targetMustMatchAnAvailableListEntryIncludingPathNameAndType() = runBlocking<Unit> {
        initializeLocal()
        val target = workspace("beta")
        val before = repository.selection.value
        val invalid = listOf(
            target.copy(path = target.path + "/different"),
            target.copy(name = "not-listed"),
            target.copy(type = WorkspaceType.REMOTE),
            target.copy(available = false),
            Workspace("missing", File(files, "projects/missing").absolutePath)
        )
        for (candidate in invalid) {
            assertThrows(IllegalStateException::class.java) { repository.captureManagementTarget(candidate) }
            assertTrue(runCatching { repository.selectManagedWorkspace(candidate, before.id) }.exceptionOrNull() is IllegalStateException)
            assertSame(before, repository.selection.value)
        }
        assertEquals("alpha", reopened().current.value?.name)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any(), any(), any()) }
    }

    @Test
    fun anUnavailableListedWorkspaceCannotBeCapturedOrSelected() = runBlocking<Unit> {
        initializeLocal()
        val external = externalWorkspace()
        assertTrue(File(external.path).delete())
        repository.refreshAvailability()
        val unavailable = repository.workspaces.value.single { it.path == external.path }
        assertFalse(unavailable.available)
        val before = repository.selection.value
        assertThrows(IllegalStateException::class.java) { repository.captureManagementTarget(unavailable) }
        assertTrue(runCatching { repository.selectManagedWorkspace(unavailable, before.id) }.exceptionOrNull() is IllegalStateException)
        assertSame(before, repository.selection.value)
        assertEquals("alpha", repository.current.value?.name)
    }

    @Test
    fun capturedTargetBecomesInvalidWhenAvailabilityChangesWithoutChangingSelection() = runBlocking<Unit> {
        initializeLocal()
        val external = externalWorkspace()
        val checkTarget = repository.captureManagementTarget(external)
        val before = repository.selection.value
        checkTarget()
        assertTrue(File(external.path).delete())
        repository.refreshAvailability()
        assertSame(before, repository.selection.value)
        assertThrows(IllegalStateException::class.java) { checkTarget() }
        assertEquals("alpha", repository.current.value?.name)
    }

    @Test
    fun workspaceSelectionRoundTripDoesNotRestoreACapturedTargetsAuthority() = runBlocking<Unit> {
        initializeLocal()
        val target = workspace("beta")
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(target)
        repository.selectWorkspace("beta")
        repository.selectWorkspace("alpha")
        assertEquals(before.workspace, repository.current.value)
        assertNotSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
        assertTrue(runCatching { repository.selectManagedWorkspace(target, before.id) }.exceptionOrNull() is CancellationException)
        repository.captureManagementTarget(target).invoke()
    }

    @Test
    fun capturedManagedSelectionCannotRegainAuthorityAfterASelectionRoundTrip() = runBlocking<Unit> {
        initializeLocal()
        val before = repository.selection.value
        val checkSelection = repository.captureManagedSelection(before)
        repository.selectWorkspace("beta")
        repository.selectWorkspace("alpha")
        assertEquals(before.workspace, repository.current.value)
        assertNotSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkSelection() }
        assertThrows(CancellationException::class.java) { repository.captureManagedSelection(before) }
        repository.captureManagedSelection(repository.selection.value).invoke()
    }

    @Test
    fun capturedManagedSelectionRejectsSourceRevisionChangesBeforeSelectionIsRepublished() = runBlocking<Unit> {
        initializeLocal()
        val before = repository.selection.value
        val checkSelection = repository.captureManagedSelection(before)
        mode.setMode(ExecutionMode.REMOTE_SSH)
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkSelection() }
        assertThrows(CancellationException::class.java) { repository.captureManagedSelection(before) }
    }

    @Test
    fun modeRoundTripInvalidatesCaptureEvenWhenPathAndSelectionAreUnchanged() = runBlocking<Unit> {
        initializeLocal()
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(workspace("beta"))
        mode.setMode(ExecutionMode.REMOTE_SSH)
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
    }

    @Test
    fun profileRoundTripInvalidatesCaptureEvenWhenPathAndSelectionAreUnchanged() = runBlocking<Unit> {
        initializeLocal()
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(workspace("beta"))
        settings.setActiveProfile("other-profile")
        settings.setActiveProfile(ContainerProfile.BUILTIN_ID)
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
    }

    @Test
    fun sameProfileConfigurationEditInvalidatesCaptureAndManagedSelection() = runBlocking<Unit> {
        initializeLocal()
        val target = workspace("beta")
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(target)
        settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE.copy(env = mapOf("EDITOR" to "vim")))
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
        assertTrue(runCatching { repository.selectManagedWorkspace(target, before.id) }.exceptionOrNull() is CancellationException)
        assertSame(before, repository.selection.value)
        assertEquals("alpha", reopened().current.value?.name)
    }

    @Test
    fun reconnectWithSameConfigAndPathInvalidatesCaptureBeforeReinitialization() = runBlocking<Unit> {
        initializeRemote()
        val target = workspace("beta")
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(target)
        reconnect()
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
        assertTrue(runCatching { repository.selectManagedWorkspace(target, before.id) }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(target.path, any(), any()) }
        repository.initialize()
        assertEquals(before.workspace, repository.current.value)
        assertNotSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
        repository.captureManagementTarget(target).invoke()
    }

    @Test
    fun anotherRemoteSourceWithSameWorkspaceNameAndPathCannotUseTheOldCapture() = runBlocking<Unit> {
        initializeRemote()
        val target = workspace("beta")
        assertEquals(WorkspaceRef.nativeSsh(remoteConfig.host, remoteConfig.port, remoteConfig.username, target.path), target.ref)
        val before = repository.selection.value
        val checkTarget = repository.captureManagementTarget(target)
        remoteConfig = remoteConfig.copy(host = "another-fixture.invalid", username = "another-user")
        assertSame(before, repository.selection.value)
        assertThrows(CancellationException::class.java) { checkTarget() }
        assertTrue(runCatching { repository.selectManagedWorkspace(target, before.id) }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(target.path, any(), any()) }
        repository.initialize()
        val refreshed = workspace("beta")
        val expectedRef = WorkspaceRef.nativeSsh(remoteConfig.host, remoteConfig.port, remoteConfig.username, target.path)
        assertEquals(target.copy(ref = expectedRef), refreshed)
        assertEquals(expectedRef, refreshed.ref)
        assertNotEquals(target.ref, refreshed.ref)
        assertNotSame(before, repository.selection.value)
        assertNotEquals(before.id, repository.selection.value.id)
        assertThrows(CancellationException::class.java) { checkTarget() }
    }

    @Test
    fun successfulManagedSelectionUsesFrozenRemotePreparationThenPersistsAndPublishes() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val captured = identity
        val target = workspace("beta")
        every { credentialSettings.isAutoInjectEnabled(any()) } returns true
        val selected = repository.selectManagedWorkspace(target, before.id)
        assertNotSame(before, selected)
        assertSame(selected, repository.selection.value)
        assertEquals(target, selected.workspace)
        assertEquals(target, repository.current.value)
        assertTrue(repository.initialized.value)
        coVerify(exactly = 1) { connection.updateWorkspaceSymlink(target.path, captured, any()) }
        coVerify(exactly = 1) { connection.uploadGitCredentialConfig(emptyList(), target.path, captured, any()) }
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any()) }
        verify(exactly = 0) { connection.startExecSession(any()) }
        assertEquals(target, reopened().current.value)
    }

    @Test
    fun staleExpectedSelectionIsRejectedBeforeAnyRemoteTargetPreparation() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val target = workspace("beta")
        val failure = runCatching { repository.selectManagedWorkspace(target, "stale-selection") }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertSame(before, repository.selection.value)
        assertEquals("alpha", reopened().current.value?.name)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(target.path, any(), any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), target.path, any(), any()) }
    }

    @Test
    fun navigationGuardCanRejectBeforeRemotePreparationOrSelectionPersistence() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val target = workspace("beta")
        val failure = runCatching {
            repository.selectManagedWorkspace(target, before.id) { throw CancellationException("page closed") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertSame(before, repository.selection.value)
        assertEquals("alpha", reopened().current.value?.name)
        coVerify(exactly = 0) { connection.updateWorkspaceSymlink(target.path, any(), any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), target.path, any(), any()) }
    }

    @Test
    fun navigationGuardIsCheckedAgainAfterRemotePreparationBeforeSavingTheTarget() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val oldToken = requireNotNull(repository.browserWorkspaceToken.value)
        var pageCurrent = true
        val pending = pendingSelection {
            if (!pageCurrent) throw CancellationException("page closed")
        }
        try {
            pageCurrent = false
            pending.gate.release.complete(Unit)
            assertTrue(withTimeout(5_000) { pending.result.await() }.exceptionOrNull() is CancellationException)
            assertSame(before, repository.selection.value)
            val restored = requireNotNull(repository.browserWorkspaceToken.value)
            assertNotSame(oldToken, restored)
            val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "restored", mockk(), null, null,
                workspaceRef = requireNotNull(before.workspace).ref) {}
            assertSame(restored.generation, requireNotNull(repository.bindBrowserWorkspace(execution)).generation)
            assertEquals("alpha", reopened().current.value?.name)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/beta", any(), any()) }
        } finally {
            pending.gate.release.complete(Unit)
            pending.result.cancelAndJoin()
        }
    }

    @Test
    fun userSelectionDuringRemotePreparationCannotBeOverwrittenOrPersistedByTheOlderRequest() = runBlocking<Unit> {
        initializeRemote()
        val pending = pendingSelection()
        try {
            val selection = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { repository.selectWorkspace("gamma") }
            assertFalse(selection.isCompleted)
            pending.gate.release.complete(Unit)
            withTimeout(5_000) { selection.await() }
            val userSelection = repository.selection.value
            assertTrue(withTimeout(5_000) { pending.result.await() }.exceptionOrNull() is CancellationException)
            assertSame(userSelection, repository.selection.value)
            assertEquals("gamma", reopened().current.value?.name)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/beta", any(), any()) }
        } finally {
            pending.gate.release.complete(Unit)
            pending.result.cancelAndJoin()
        }
    }

    @Test
    fun modeRoundTripDuringRemotePreparationCannotPublishOrSaveThePendingTarget() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val pending = pendingSelection()
        try {
            mode.setMode(ExecutionMode.LOCAL_PROOT)
            mode.setMode(ExecutionMode.REMOTE_SSH)
            pending.gate.release.complete(Unit)
            assertTrue(withTimeout(5_000) { pending.result.await() }.exceptionOrNull() is CancellationException)
            assertSame(before, repository.selection.value)
            assertEquals("alpha", reopened().current.value?.name)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/beta", any(), any()) }
        } finally {
            pending.gate.release.complete(Unit)
            pending.result.cancelAndJoin()
        }
    }

    @Test
    fun reconnectWhileCredentialsAreLoadingRejectsUploadPublicationAndPersistence() = runBlocking<Unit> {
        initializeRemote()
        every { credentialSettings.isAutoInjectEnabled(any()) } returns true
        val before = repository.selection.value
        val loading = gate()
        every { credentials.getAll() } returns flow {
            loading.awaitRelease()
            emit(emptyList())
        }
        val pending = async { runCatching { repository.selectManagedWorkspace(workspace("beta"), before.id) } }
        try {
            withTimeout(5_000) { loading.entered.await() }
            reconnect()
            loading.release.complete(Unit)
            assertTrue(withTimeout(5_000) { pending.await() }.exceptionOrNull() is CancellationException)
            assertSame(before, repository.selection.value)
            every { credentialSettings.isAutoInjectEnabled(any()) } returns false
            assertEquals("alpha", reopened().current.value?.name)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/beta", any(), any()) }
        } finally {
            loading.release.complete(Unit)
            pending.cancelAndJoin()
        }
    }

    @Test
    fun cancellingManagedSelectionDuringRemotePreparationKeepsTheSavedAndVisibleWorkspace() = runBlocking<Unit> {
        initializeRemote()
        val before = repository.selection.value
        val pending = pendingSelection()
        try {
            pending.result.cancelAndJoin()
            assertSame(before, repository.selection.value)
            assertEquals("alpha", reopened().current.value?.name)
            coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), "/remote/beta", any(), any()) }
        } finally {
            pending.gate.release.complete(Unit)
            pending.result.cancelAndJoin()
        }
    }

    private suspend fun initializeLocal() {
        listOf("alpha", "beta").forEach { name -> check(File(files, "projects/$name").mkdirs()) }
        repository.initialize()
        repository.selectWorkspace("alpha")
        assertEquals("alpha", repository.current.value?.name)
        clearMocks(connection, answers = false, childMocks = false, recordedCalls = true)
    }

    private suspend fun initializeRemote() {
        mode.setMode(ExecutionMode.REMOTE_SSH)
        repository.initialize()
        repository.selectWorkspace("alpha")
        assertEquals("alpha", repository.current.value?.name)
        clearMocks(connection, answers = false, childMocks = false, recordedCalls = true)
    }

    private suspend fun externalWorkspace(): Workspace {
        val directory = temporary.newFolder("external")
        val uri = Uri.parse("content://fixture/external")
        every { UriPathResolver.toFilePath(context, uri) } returns directory.absolutePath
        return requireNotNull(repository.addExternalWorkspace(uri))
    }

    private suspend fun CoroutineScope.pendingSelection(checkCurrent: () -> Unit = {}): PendingSelection {
        val gate = gate()
        val target = workspace("beta")
        val selectionId = repository.selection.value.id
        coEvery { connection.updateWorkspaceSymlink(target.path, any(), any()) } coAnswers {
            thirdArg<() -> Unit>().invoke()
            gate.awaitRelease()
            thirdArg<() -> Unit>().invoke()
        }
        val result = async { runCatching { repository.selectManagedWorkspace(target, selectionId, checkCurrent) } }
        withTimeout(5_000) { gate.entered.await() }
        return PendingSelection(gate, result)
    }

    private fun newRepository(registry: ExecutionBackendRegistry? = null) = WorkspaceRepository(
        context, mode, connection, PathHomeResolver(mode, connection), sessions, general, credentialSettings, credentials, settings,
        registry?.let { Provider { it } }
    )

    private suspend fun reopened() = newRepository().also { it.initialize() }

    private fun workspace(name: String) = repository.workspaces.value.single { it.name == name }

    private fun reconnect() {
        identities.value = null
        identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
        identities.value = identity
    }

    private fun gate() = Gate().also(gates::add)

    private fun command(output: String): Session.Command = mockk(relaxed = true) {
        every { inputStream } returns ByteArrayInputStream(output.toByteArray())
        every { exitStatus } returns 0
    }

    private data class PendingSelection(val gate: Gate, val result: Deferred<Result<WorkspaceRepository.Selection>>)

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }
}
