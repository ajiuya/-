package com.aicode.feature.terminal.presentation

import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.chroot.ChrootMobileBuildSyncException
import com.aicode.feature.agent.domain.container.runtime.MobileBuildRecovery
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.terminal.data.repository.TerminalSettings
import com.aicode.feature.terminal.data.repository.TerminalSettingsRepository
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.terminal.domain.RemoteTerminalSessionManager
import com.aicode.feature.terminal.domain.RunState
import com.aicode.feature.terminal.domain.TerminalSessionManager
import com.aicode.feature.terminal.domain.TerminalTab
import com.aicode.feature.terminal.domain.TerminalTaskScopeResolver
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val context = mockk<Context>()
    private val localManager = mockk<TerminalSessionManager>()
    private val remoteManager = mockk<RemoteTerminalSessionManager>()
    private val remoteConnection = mockk<RemoteSshConnection>()
    private val engine = mockk<LinuxContainerEngine>()
    private val terminalSettings = mockk<TerminalSettingsRepository>()
    private val historyRepository = mockk<TerminalTaskHistoryRepository>()
    private val historyResolver = mockk<TerminalTaskScopeResolver>()
    private val workspaceRepository = mockk<WorkspaceRepository>()
    private val containerSettings = mockk<ContainerSettingsRepository>()
    private val mode = ExecutionModeHolder()
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("first", "/first")))
    private val profileRevision = MutableStateFlow(0L)
    private val configurationRevision = MutableStateFlow(0L)
    private val connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val identity = MutableStateFlow<RemoteConnectionIdentity?>(null)
    private val localTabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    private val remoteTabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    private val localActiveTab = MutableStateFlow<String?>(null)
    private val remoteActiveTab = MutableStateFlow<String?>(null)
    private val lateResults = mutableListOf<LateResult<*>>()
    private val observations = mutableListOf<Job>()
    private lateinit var viewModel: TerminalViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(FileLogger)
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { context.getString(R.string.terminal_prepare_error_unknown) } returns "Unknown preparation error"
        every { context.getString(R.string.chat_remote_connect_failed) } returns "Remote connection failed"
        every { engine.initProgress } returns MutableStateFlow(ContainerInitState.Idle)
        every { terminalSettings.settingsFlow } returns MutableStateFlow(TerminalSettings())
        every { workspaceRepository.selection } returns selection
        every { containerSettings.activeProfileSelectionRevisions } returns profileRevision
        every { containerSettings.activeProfileSelectionRevision } answers { profileRevision.value }
        every { containerSettings.profileConfigurationRevisions } returns configurationRevision
        every { containerSettings.profileConfigurationRevision } answers { configurationRevision.value }
        every { remoteConnection.connectionState } returns connectionState
        every { remoteConnection.identityState } returns identity
        every { localManager.tabs } returns localTabs
        every { remoteManager.tabs } returns remoteTabs
        every { localManager.activeTabId } returns localActiveTab
        every { remoteManager.activeTabId } returns remoteActiveTab
        coEvery { localManager.ensureInitialTab() } returns Unit
        coEvery { remoteManager.ensureInitialTab() } returns Unit
        coEvery { localManager.createInteractiveTab() } returns "local-new"
        coEvery { remoteManager.createInteractiveTab() } returns "remote-new"
    }

    @After
    fun tearDown() {
        observations.forEach { it.cancel() }
        store.clear()
        lateResults.forEach { it.cancelIfPending() }
        settle()
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    @Test
    fun connectingWaitsAndConnectedPreparesExactlyOnce() {
        connectionState.value = ConnectionState.CONNECTING
        createViewModel(ExecutionMode.REMOTE_SSH)
        repeat(3) { viewModel.prepare(); viewModel.newTab() }
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
        coVerify(exactly = 0) { localManager.ensureInitialTab() }
        connect()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        repeat(3) { viewModel.prepare() }
        settle()
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
    }

    @Test
    fun connectedWithoutIdentityWaitsUntilIdentityIsPublished() {
        connectionState.value = ConnectionState.CONNECTED
        createViewModel(ExecutionMode.REMOTE_SSH)
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        identity.value = newIdentity()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
    }

    @Test
    fun disconnectAndReconnectAutomaticallyPrepareTheNewIdentity() {
        connect()
        val originalIdentity = identity.value!!
        createViewModel(ExecutionMode.REMOTE_SSH)
        disconnect()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Error("Remote connection failed"), viewModel.prepareState.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        connectionState.value = ConnectionState.CONNECTING
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        connect()
        settle()
        assertNotSame(originalIdentity, identity.value)
        assertEquals(originalIdentity.home, identity.value!!.home)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun failedConnectionWaitsForRecoveryWithoutAttemptingATab() {
        connectionState.value = ConnectionState.FAILED
        createViewModel(ExecutionMode.REMOTE_SSH)
        assertEquals(TerminalViewModel.PrepareState.Error("Remote connection failed"), viewModel.prepareState.value)
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        verify(exactly = 1) { context.getString(R.string.chat_remote_connect_failed) }
        viewModel.prepare()
        assertEquals(TerminalViewModel.PrepareState.Error("Remote connection failed"), viewModel.prepareState.value)
        connectionState.value = ConnectionState.CONNECTING
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        connect()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun initiallyDisconnectedShowsErrorAndRetryDoesNotConnectOrCreateATab() {
        createViewModel(ExecutionMode.REMOTE_SSH)
        val error = TerminalViewModel.PrepareState.Error("Remote connection failed")
        assertEquals(error, viewModel.prepareState.value)
        val states = observePreparation()
        repeat(3) { viewModel.prepare(); viewModel.newTab() }
        settle()
        assertEquals(listOf(error), states)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 0) { localManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 0) { localManager.createInteractiveTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
        coVerify(exactly = 0) { remoteConnection.connect() }
        coVerify(exactly = 0) { remoteConnection.connect(any()) }
        verify(exactly = 0) { localManager.closeTab(any()) }
        verify(exactly = 0) { remoteManager.closeTab(any()) }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun retryAfterAModeChangePreparesOnlyTheCurrentLocalSource() {
        val pending = CompletableDeferred<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { pending.await() }
        connectionState.value = ConnectionState.FAILED
        createViewModel(ExecutionMode.REMOTE_SSH)
        assertEquals(TerminalViewModel.PrepareState.Error("Remote connection failed"), viewModel.prepareState.value)
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        viewModel.prepare()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        connect()
        settle()
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        pending.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 0) { remoteConnection.connect() }
        coVerify(exactly = 0) { remoteConnection.connect(any()) }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun retryWithANewWorkspaceAndIdentityRejectsTheOldPrepareFailure() {
        val old = lateResult<Unit>()
        val current = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { remoteManager.ensureInitialTab() } coAnswers {
            if (++calls == 1) old.await() else current.await()
        }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        disconnect()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Error("Remote connection failed"), viewModel.prepareState.value)
        assertTrue(old.job!!.isCancelled)
        selection.value = WorkspaceRepository.Selection(Workspace("second", "/second"))
        connect()
        viewModel.prepare()
        viewModel.prepare()
        old.fail(IOException("old remote preparation"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 0) { localManager.ensureInitialTab() }
        current.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
        verify(exactly = 0) { remoteManager.closeTab(any()) }
    }

    @Test
    fun prepareAndNewTabDuringInitialPreparationDoNotCreateDuplicateRequests() {
        val pending = CompletableDeferred<Unit>()
        coEvery { remoteManager.ensureInitialTab() } coAnswers { pending.await() }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        repeat(4) { viewModel.prepare(); viewModel.newTab() }
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
        pending.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
    }

    @Test
    fun duplicateNewTabCallsAndPrepareShareTheInFlightCreateRequest() {
        val pending = CompletableDeferred<String>()
        coEvery { remoteManager.createInteractiveTab() } coAnswers { pending.await() }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        viewModel.newTab()
        assertTrue(viewModel.creatingTab.value)
        repeat(4) { viewModel.newTab(); viewModel.prepare() }
        settle()
        assertTrue(viewModel.creatingTab.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        coVerify(exactly = 1) { remoteManager.createInteractiveTab() }
        pending.complete("remote-new")
        settle()
        assertFalse(viewModel.creatingTab.value)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
    }

    @Test
    fun prepareCancellationDoesNotBecomeAnErrorAndCanBeRetried() {
        var preparationJob: Job? = null
        coEvery { localManager.ensureInitialTab() } coAnswers {
            preparationJob = currentCoroutineContext()[Job]
            throw CancellationException("source changed")
        }
        createViewModel()
        assertTrue(preparationJob!!.isCancelled)
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
        coEvery { localManager.ensureInitialTab() } returns Unit
        viewModel.prepare()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
    }

    @Test
    fun createCancellationDoesNotLogAnErrorAndAllowsAnotherRequest() {
        var creationJob: Job? = null
        coEvery { remoteManager.createInteractiveTab() } coAnswers {
            creationJob = currentCoroutineContext()[Job]
            throw CancellationException("channel changed")
        }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        viewModel.newTab()
        settle()
        assertFalse(viewModel.creatingTab.value)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertTrue(creationJob!!.isCancelled)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
        coEvery { remoteManager.createInteractiveTab() } returns "retry"
        viewModel.newTab()
        settle()
        coVerify(exactly = 2) { remoteManager.createInteractiveTab() }
        assertFalse(viewModel.creatingTab.value)
    }

    @Test
    fun currentPrepareFailureIsShownAndAnExplicitRetryRecovers() {
        coEvery { localManager.ensureInitialTab() } throws IOException("container unavailable")
        createViewModel()
        assertEquals(TerminalViewModel.PrepareState.Error("container unavailable"), viewModel.prepareState.value)
        verify(exactly = 1) { FileLogger.e(any(), any(), any()) }
        coEvery { localManager.ensureInitialTab() } returns Unit
        viewModel.prepare()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
    }

    @Test
    fun missingPrepareErrorMessageUsesTheExistingResource() {
        coEvery { localManager.ensureInitialTab() } throws IOException()
        createViewModel()
        assertEquals(TerminalViewModel.PrepareState.Error("Unknown preparation error"), viewModel.prepareState.value)
        verify(exactly = 1) { context.getString(R.string.terminal_prepare_error_unknown) }
    }

    @Test
    fun localPreparationIgnoresSshChangesWhileLoadingAndReady() {
        val pending = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { pending.await() }
        createViewModel()
        repeat(2) {
            connect()
            settle()
            disconnect()
            settle()
            connectionState.value = ConnectionState.FAILED
            settle()
        }
        assertFalse(pending.job!!.isCancelled)
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
        pending.complete(Unit)
        settle()
        connect()
        settle()
        disconnect()
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
    }

    @Test
    fun localNewTabIgnoresSshChangesWithoutResettingItsCreatingFlag() {
        val pending = lateResult<String>()
        coEvery { localManager.createInteractiveTab() } coAnswers { pending.await() }
        createViewModel()
        viewModel.newTab()
        settle()
        connect()
        settle()
        disconnect()
        settle()
        assertFalse(pending.job!!.isCancelled)
        assertTrue(viewModel.creatingTab.value)
        pending.complete("local-new")
        settle()
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 1) { localManager.createInteractiveTab() }
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
    }

    @Test
    fun modeSwitchCancelsTheOldPrepareAndRejectsItsLateFailure() {
        val old = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { old.await() }
        createViewModel()
        connect()
        mode.setMode(ExecutionMode.REMOTE_SSH)
        settle()
        assertTrue(old.job!!.isCancelled)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        old.fail(IOException("late local failure"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun modeAbaLateSuccessCannotReplaceTheNewPrepareError() {
        val old = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { old.await() }
        createViewModel()
        connect()
        mode.setMode(ExecutionMode.REMOTE_SSH)
        settle()
        coEvery { localManager.ensureInitialTab() } throws IOException("current failure")
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        settle()
        val current = TerminalViewModel.PrepareState.Error("current failure")
        assertEquals(current, viewModel.prepareState.value)
        old.complete(Unit)
        settle()
        assertEquals(current, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
        verify(exactly = 1) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun modeAbaBeforeTheCollectorRunsStillInvalidatesTheOldRequest() {
        val old = lateResult<Unit>()
        val current = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { localManager.ensureInitialTab() } coAnswers {
            if (++calls == 1) old.await() else current.await()
        }
        createViewModel()
        val states = observePreparation()
        old.complete(Unit)
        mode.setMode(ExecutionMode.REMOTE_SSH)
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        settle()
        assertEquals(listOf(TerminalViewModel.PrepareState.Loading), states)
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
        coVerify(exactly = 0) { remoteManager.ensureInitialTab() }
        current.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun identityAbaLateFailureCannotReplaceTheReconnectedReadyState() {
        val old = lateResult<Unit>()
        coEvery { remoteManager.ensureInitialTab() } coAnswers { old.await() }
        connect()
        val first = identity.value!!
        createViewModel(ExecutionMode.REMOTE_SSH)
        disconnect()
        settle()
        coEvery { remoteManager.ensureInitialTab() } returns Unit
        connect()
        settle()
        assertNotSame(first, identity.value)
        assertEquals(first.home, identity.value!!.home)
        assertTrue(old.job!!.isCancelled)
        old.fail(IOException("old connection failure"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun identityChangeWithoutAConnectionStateEmissionCancelsTheOldPrepare() {
        val old = lateResult<Unit>()
        val current = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { remoteManager.ensureInitialTab() } coAnswers {
            if (++calls == 1) old.await() else current.await()
        }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        identity.value = newIdentity()
        settle()
        assertTrue(old.job!!.isCancelled)
        old.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        current.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
    }

    @Test
    fun queuedSuccessFromTheOldIdentityCannotPublishReadyAfterIdentityAba() {
        val old = lateResult<Unit>()
        val current = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { remoteManager.ensureInitialTab() } coAnswers {
            if (++calls == 1) old.await() else current.await()
        }
        connect()
        val first = identity.value!!
        createViewModel(ExecutionMode.REMOTE_SSH)
        val states = observePreparation()
        old.complete(Unit)
        disconnect()
        connect()
        settle()
        assertNotSame(first, identity.value)
        assertEquals(first.home, identity.value!!.home)
        assertEquals(listOf(TerminalViewModel.PrepareState.Loading), states)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
        current.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun workspaceAbaDoesNotRestoreTheOldPrepareAuthority() {
        val old = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { old.await() }
        createViewModel()
        val first = selection.value.workspace
        selection.value = WorkspaceRepository.Selection(Workspace("second", "/second"))
        selection.value = WorkspaceRepository.Selection(first)
        coEvery { localManager.ensureInitialTab() } throws IOException("new workspace preparation")
        settle()
        assertTrue(old.job!!.isCancelled)
        old.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Error("new workspace preparation"), viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
        verify(exactly = 1) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun profileSelectionRevisionCancelsAnOldPrepareEvenAfterAnAbaSelection() {
        val old = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { old.await() }
        createViewModel()
        coEvery { localManager.ensureInitialTab() } returns Unit
        profileRevision.value += 2
        settle()
        assertTrue(old.job!!.isCancelled)
        old.fail(IOException("old profile failure"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun profileConfigurationRevisionCancelsTheOldLocalPrepare() {
        val old = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { old.await() }
        createViewModel()
        coEvery { localManager.ensureInitialTab() } returns Unit
        configurationRevision.value++
        settle()
        assertTrue(old.job!!.isCancelled)
        old.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
    }

    @Test
    fun localProfileRevisionsDoNotRestartRemotePreparation() {
        val pending = lateResult<Unit>()
        coEvery { remoteManager.ensureInitialTab() } coAnswers { pending.await() }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        profileRevision.value++
        configurationRevision.value++
        settle()
        assertFalse(pending.job!!.isCancelled)
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        pending.complete(Unit)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
    }

    @Test
    fun queuedCreateCannotBeRetargetedToTheNewModeBeforeItStarts() {
        createViewModel()
        viewModel.newTab()
        assertTrue(viewModel.creatingTab.value)
        connect()
        mode.setMode(ExecutionMode.REMOTE_SSH)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 0) { localManager.createInteractiveTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
        coVerify(exactly = 1) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun lateCreateFromTheOldModeCannotClearTheNewModesCreatingFlag() {
        val old = lateResult<String>()
        val current = CompletableDeferred<String>()
        coEvery { localManager.createInteractiveTab() } coAnswers { old.await() }
        coEvery { remoteManager.createInteractiveTab() } coAnswers { current.await() }
        createViewModel()
        viewModel.newTab()
        settle()
        connect()
        mode.setMode(ExecutionMode.REMOTE_SSH)
        settle()
        assertTrue(old.job!!.isCancelled)
        assertFalse(viewModel.creatingTab.value)
        viewModel.newTab()
        settle()
        assertTrue(viewModel.creatingTab.value)
        old.complete("late-local")
        settle()
        assertTrue(viewModel.creatingTab.value)
        current.complete("current-remote")
        settle()
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 1) { localManager.createInteractiveTab() }
        coVerify(exactly = 1) { remoteManager.createInteractiveTab() }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun reconnectCancelsCreateAndRejectsALateFailureWithoutClosingTabs() {
        val pending = lateResult<String>()
        coEvery { remoteManager.createInteractiveTab() } coAnswers { pending.await() }
        connect()
        createViewModel(ExecutionMode.REMOTE_SSH)
        viewModel.newTab()
        settle()
        disconnect()
        settle()
        assertTrue(pending.job!!.isCancelled)
        assertFalse(viewModel.creatingTab.value)
        connect()
        settle()
        pending.fail(IOException("old shell response"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertFalse(viewModel.creatingTab.value)
        coVerify(exactly = 2) { remoteManager.ensureInitialTab() }
        verify(exactly = 0) { remoteManager.closeTab(any()) }
        verify(exactly = 0) { localManager.closeTab(any()) }
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
    }

    @Test
    fun workspaceChangeCancelsCreateAndStartsPreparationForTheNewSelection() {
        val pending = lateResult<String>()
        coEvery { localManager.createInteractiveTab() } coAnswers { pending.await() }
        createViewModel()
        viewModel.newTab()
        settle()
        selection.value = WorkspaceRepository.Selection(Workspace("second", "/second"))
        settle()
        assertTrue(pending.job!!.isCancelled)
        assertFalse(viewModel.creatingTab.value)
        pending.complete("late-tab")
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 2) { localManager.ensureInitialTab() }
        verify(exactly = 0) { localManager.closeTab(any()) }
    }

    @Test
    fun chrootMobileBuildFailureIsShownWithoutReplacingExistingTerminalPreparationState() {
        val failure = ChrootMobileBuildSyncException("Mobile build conflict", IOException("custom init file"))
        coEvery { localManager.createInteractiveTab() } throws failure
        createViewModel()
        viewModel.newTab()
        settle()
        assertFalse(viewModel.creatingTab.value)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        val event = checkNotNull(viewModel.terminalStartupError.value)
        assertEquals("Mobile build conflict", event.message)
        verify(exactly = 1) { FileLogger.e(any(), any(), failure) }

        viewModel.newTab()
        settle()
        val next = checkNotNull(viewModel.terminalStartupError.value)
        assertNotSame(event, next)
        viewModel.clearTerminalStartupError(event)
        assertSame(next, viewModel.terminalStartupError.value)
        viewModel.clearTerminalStartupError(next)
        assertNull(viewModel.terminalStartupError.value)
    }

    @Test
    fun initialSyncFailureOffersExplicitRecoveryOnceWithoutReplayingTheInitialTab() {
        val recovery = MobileBuildRecovery()
        val failure = ChrootMobileBuildSyncException("Sync failed", IOException(), recovery)
        coEvery { localManager.ensureInitialTab() } throws failure
        coEvery { localManager.createMobileBuildRecoveryTab(recovery) } returns "term-1"
        createViewModel()
        assertEquals(TerminalViewModel.PrepareState.Error("Sync failed", recovery), viewModel.prepareState.value)
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        viewModel.openMobileBuildRecovery(MobileBuildRecovery())
        repeat(2) { viewModel.openMobileBuildRecovery(recovery) }
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
        coVerify(exactly = 1) { localManager.createMobileBuildRecoveryTab(recovery) }
        coVerify(exactly = 0) { localManager.createInteractiveTab() }
    }

    @Test
    fun closingAVisibleInitialErrorRetiresRecoveryWithoutRestartingAnyTab() {
        val recovery = MobileBuildRecovery()
        coEvery { localManager.ensureInitialTab() } throws ChrootMobileBuildSyncException("Sync failed", IOException(), recovery)
        createViewModel()
        assertSame(recovery, (viewModel.prepareState.value as TerminalViewModel.PrepareState.Error).recovery)
        viewModel.onTerminalScreenClosed()
        viewModel.onTerminalScreenOpened()
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { localManager.ensureInitialTab() }
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        coVerify(exactly = 0) { localManager.createInteractiveTab() }
        viewModel.newTab()
        settle()
        coVerify(exactly = 1) { localManager.createInteractiveTab() }
    }

    @Test
    fun closingBeforeInitialOrNewTabSyncFailureRetiresOnlyThatScreensPrompts() {
        val initial = lateResult<Unit>()
        val additional = lateResult<String>()
        val recovery = MobileBuildRecovery()
        coEvery { localManager.ensureInitialTab() } coAnswers { initial.await() }
        coEvery { localManager.createInteractiveTab() } coAnswers { additional.await() }
        createViewModel()
        viewModel.onTerminalScreenClosed()
        assertFalse(initial.job!!.isCancelled)
        viewModel.onTerminalScreenOpened()
        initial.fail(ChrootMobileBuildSyncException("Sync failed", IOException(), recovery))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        viewModel.openMobileBuildRecovery(recovery)
        viewModel.newTab()
        settle()
        viewModel.onTerminalScreenClosed()
        assertFalse(additional.job!!.isCancelled)
        viewModel.onTerminalScreenOpened()
        additional.fail(ChrootMobileBuildSyncException("Sync failed", IOException(), recovery))
        settle()
        assertNull(viewModel.terminalStartupError.value)
        assertFalse(viewModel.creatingTab.value)
        viewModel.openMobileBuildRecovery(recovery)
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        val next = MobileBuildRecovery()
        coEvery { localManager.createInteractiveTab() } throws ChrootMobileBuildSyncException("Sync failed", IOException(), next)
        viewModel.newTab()
        settle()
        assertSame(next, viewModel.terminalStartupError.value?.recovery)
    }

    @Test
    fun changingProfileWhileClosedCannotPublishRecoveryAndFailedRecoveryIsRetired() {
        createViewModel()
        viewModel.onTerminalScreenClosed()
        val recovery = MobileBuildRecovery()
        coEvery { localManager.ensureInitialTab() } throws ChrootMobileBuildSyncException("Sync failed", IOException(), recovery)
        profileRevision.value++
        settle()
        viewModel.onTerminalScreenOpened()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        profileRevision.value++
        settle()
        every { context.getString(R.string.mobile_build_recovery_failed) } returns "Recovery failed"
        coEvery { localManager.createMobileBuildRecoveryTab(recovery) } throws IOException("unavailable")
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        val failure = viewModel.prepareState.value as TerminalViewModel.PrepareState.Error
        assertEquals("Recovery failed", failure.message)
        assertNull(failure.recovery)
        viewModel.onTerminalScreenClosed()
        viewModel.onTerminalScreenOpened()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        coVerify(exactly = 1) { localManager.createMobileBuildRecoveryTab(any()) }
    }

    @Test
    fun recoveryOnlyUsesCurrentNewTabFailureAndCannotCrossProfileChanges() {
        val recovery = MobileBuildRecovery()
        coEvery { localManager.createInteractiveTab() } throws ChrootMobileBuildSyncException("Sync failed", IOException(), recovery)
        coEvery { localManager.createMobileBuildRecoveryTab(recovery) } returns "term-2"
        createViewModel()
        viewModel.newTab()
        settle()
        val event = checkNotNull(viewModel.terminalStartupError.value)
        assertSame(recovery, event.recovery)
        viewModel.clearTerminalStartupError(event)
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        viewModel.newTab()
        settle()
        profileRevision.value++
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        assertNull(viewModel.terminalStartupError.value)
        coVerify(exactly = 0) { localManager.createMobileBuildRecoveryTab(any()) }
        viewModel.newTab()
        settle()
        repeat(2) { viewModel.openMobileBuildRecovery(recovery) }
        settle()
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertNull(viewModel.terminalStartupError.value)
        coVerify(exactly = 1) { localManager.createMobileBuildRecoveryTab(recovery) }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
    }

    @Test
    fun failedRecoveryRequiresOrdinaryRetryAndDoesNotCloseExistingTabs() {
        val recovery = MobileBuildRecovery()
        every { context.getString(R.string.mobile_build_recovery_failed) } returns "Recovery failed"
        coEvery { localManager.createInteractiveTab() } throws ChrootMobileBuildSyncException("Sync failed", IOException(), recovery)
        coEvery { localManager.createMobileBuildRecoveryTab(recovery) } throws IOException("stale")
        createViewModel()
        viewModel.newTab()
        settle()
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        assertFalse(viewModel.creatingTab.value)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        val error = checkNotNull(viewModel.terminalStartupError.value)
        assertEquals("Recovery failed", error.message)
        assertNull(error.recovery)
        viewModel.openMobileBuildRecovery(recovery)
        settle()
        coVerify(exactly = 1) { localManager.createMobileBuildRecoveryTab(any()) }
        verify(exactly = 0) { localManager.closeTab(any()) }
    }

    @Test
    fun createFailureKeepsThePreparedStateAndReleasesTheCreatingFlag() {
        coEvery { localManager.createInteractiveTab() } throws IOException("PTY unavailable")
        createViewModel()
        viewModel.newTab()
        settle()
        assertFalse(viewModel.creatingTab.value)
        assertEquals(TerminalViewModel.PrepareState.Ready, viewModel.prepareState.value)
        assertNull(viewModel.terminalStartupError.value)
        verify(exactly = 1) { FileLogger.e(any(), any(), any()) }
        verify(exactly = 0) { localManager.closeTab(any()) }
    }

    @Test
    fun existingTabsAndOwnersSurviveModeChangesReconnectionAndViewModelClear() {
        val localOwner = RuntimeOwner(RuntimeOwnerKind.TERMINAL, "local-existing")
        val remoteOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, "agent-session")
        val local = tab("local-existing", localOwner)
        val remote = tab("remote-existing", remoteOwner)
        localTabs.value = listOf(local)
        remoteTabs.value = listOf(remote)
        localActiveTab.value = local.id
        remoteActiveTab.value = remote.id
        createViewModel()
        assertSame(local, viewModel.tabs.value.single())
        connect()
        mode.setMode(ExecutionMode.REMOTE_SSH)
        settle()
        assertSame(remote, viewModel.tabs.value.single())
        disconnect()
        settle()
        connect()
        settle()
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        settle()
        store.clear()
        settle()
        assertSame(local, localTabs.value.single())
        assertSame(remote, remoteTabs.value.single())
        assertSame(localOwner, local.runtimeOwner)
        assertSame(remoteOwner, remote.runtimeOwner)
        assertEquals(local.id, localActiveTab.value)
        assertEquals(remote.id, remoteActiveTab.value)
        coVerify(exactly = 0) { localManager.createInteractiveTab() }
        coVerify(exactly = 0) { remoteManager.createInteractiveTab() }
        verify(exactly = 0) { localManager.closeTab(any()) }
        verify(exactly = 0) { remoteManager.closeTab(any()) }
    }

    @Test
    fun clearingTheViewModelCancelsPreparationWithoutAnErrorOrClosingTabs() {
        val pending = lateResult<Unit>()
        coEvery { localManager.ensureInitialTab() } coAnswers { pending.await() }
        createViewModel()
        store.clear()
        settle()
        assertTrue(pending.job!!.isCancelled)
        pending.fail(IOException("late after clear"))
        settle()
        assertEquals(TerminalViewModel.PrepareState.Loading, viewModel.prepareState.value)
        verify(exactly = 0) { FileLogger.e(any(), any(), any()) }
        verify(exactly = 0) { localManager.closeTab(any()) }
        verify(exactly = 0) { remoteManager.closeTab(any()) }
    }

    private fun createViewModel(initialMode: ExecutionMode = ExecutionMode.LOCAL_PROOT) {
        mode.setMode(initialMode)
        viewModel = TerminalViewModel(
            context, localManager, remoteManager, mode, engine, terminalSettings,
            historyRepository, historyResolver, workspaceRepository, containerSettings, remoteConnection
        )
        store.put("terminal", viewModel)
        settle()
    }

    private fun connect() {
        identity.value = newIdentity()
        connectionState.value = ConnectionState.CONNECTED
    }

    private fun disconnect() {
        identity.value = null
        connectionState.value = ConnectionState.DISCONNECTED
    }

    private fun newIdentity() = RemoteConnectionIdentity(mockk(), "/home/test")

    private fun tab(id: String, owner: RuntimeOwner) = TerminalTab(
        id = id,
        title = id,
        session = mockk(),
        isBackground = owner.kind == RuntimeOwnerKind.AGENT,
        command = null,
        sourceSessionId = owner.scopeId.takeIf { owner.kind == RuntimeOwnerKind.AGENT },
        runState = RunState.Running,
        runtimeOwner = owner
    )

    private fun observePreparation(): List<TerminalViewModel.PrepareState> {
        val states = mutableListOf<TerminalViewModel.PrepareState>()
        observations += CoroutineScope(UnconfinedTestDispatcher(dispatcher.scheduler)).launch {
            viewModel.prepareState.collect { states += it }
        }
        return states
    }

    private fun settle() = dispatcher.scheduler.runCurrent()

    private fun <T> lateResult() = LateResult<T>().also { lateResults += it }

    private class LateResult<T> {
        var job: Job? = null
            private set
        private var continuation: Continuation<T>? = null

        suspend fun await(): T {
            job = currentCoroutineContext()[Job]
            return suspendCoroutine { continuation = it }
        }

        fun complete(value: T) {
            val pending = checkNotNull(continuation)
            continuation = null
            pending.resume(value)
        }

        fun fail(failure: Throwable) {
            val pending = checkNotNull(continuation)
            continuation = null
            pending.resumeWithException(failure)
        }

        fun cancelIfPending() {
            val pending = continuation ?: return
            continuation = null
            pending.resumeWithException(CancellationException("Test cleanup"))
        }
    }
}
