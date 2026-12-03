package com.aicode.feature.credentials.presentation

import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.aicode.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.aicode.feature.credentials.domain.model.GitCredential
import com.aicode.feature.credentials.domain.repository.CredentialRepository
import com.aicode.feature.git.domain.GitRepository
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CredentialViewModelAutoInjectTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val modes = ExecutionModeHolder()
    private val connection = mockk<RemoteSshConnection>()
    private val workspace = mockk<WorkspaceRepository>()
    private val factory = mockk<WorkspaceExecutionContextFactory>()
    private val settings = mockk<CredentialInjectSettingsRepository>()
    private val credentials = mockk<CredentialRepository>()
    private val engine = mockk<CommandEngine>()
    private val profiles = mockk<ContainerSettingsRepository>()
    private val context = mockk<Context>()
    private val identityA = RemoteConnectionIdentity(mockk(), "/home/a")
    private val identityB = RemoteConnectionIdentity(mockk(), "/home/b")
    private val identities = MutableStateFlow<RemoteConnectionIdentity?>(identityA)
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL)))
    private val credentialFlow = MutableStateFlow(listOf(GitCredential("fixture", "fixture.invalid", "fixture-user", "test-only-token")))
    private var config = config("a.fixture.invalid", "/work/A")
    private val enabled = mutableMapOf<String, Boolean>()
    private val asked = mutableSetOf("a.fixture.invalid:22", "b.fixture.invalid:22")
    private val persisted = mutableListOf<Pair<String, Boolean>>()
    private val commands = mutableListOf<Pair<String, String?>>()
    private val executions = mutableListOf<WorkspaceExecutionContext>()
    private lateinit var viewModel: CredentialViewModel

    private fun config(host: String, root: String) = RemoteConnectionConfig(host, username = "fixture", auth = mockk(), remoteWorkspacePath = root)

    @Before
    fun prepare() {
        Dispatchers.setMain(dispatcher)
        modes.setMode(ExecutionMode.REMOTE_SSH)
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
        every { workspace.selection } returns selection
        every { workspace.currentPath() } answers { selection.value.workspace?.path.orEmpty() }
        every { connection.config } answers { config }
        every { connection.identityState } returns identities
        every { connection.checkIdentity(any()) } answers {
            if (firstArg<RemoteConnectionIdentity>() !== identities.value) throw CancellationException("Changed identity")
        }
        every { profiles.activeProfileSelectionRevision } returns 0L
        every { profiles.profileConfigurationRevision } returns 0L
        every { credentials.getAll() } returns credentialFlow
        coEvery { credentials.save(any()) } returns Unit
        coEvery { credentials.delete(any()) } returns Unit
        every { settings.serverKey(any(), any()) } answers { "${firstArg<String>()}:${secondArg<Int>()}" }
        every { settings.isAutoInjectEnabled(any()) } answers { enabled[firstArg()] ?: false }
        every { settings.hasAsked(any()) } answers { firstArg<String>() in asked }
        every { settings.markAsked(any()) } answers { asked += firstArg<String>(); Unit }
        every { settings.setAutoInject(any(), any()) } answers {
            val entry = firstArg<String>() to secondArg<Boolean>()
            persisted += entry
            enabled[entry.first] = entry.second
        }
        every { context.getString(R.string.credential_toast_auto_inject_failed) } returns "injection failed"
        every { context.getString(R.string.credential_toast_identity_saved) } returns "identity saved"
        every { context.getString(R.string.credential_toast_saved) } returns "credential saved"
        every { context.getString(R.string.credential_toast_deleted) } returns "credential deleted"
        coEvery { factory.freeze(any(), any(), any()) } answers {
            val owner = secondArg<RuntimeOwner?>()
            val check = thirdArg<(() -> Unit)?>() ?: {}
            check()
            val identity = requireNotNull(identities.value)
            WorkspaceExecutionContext(modes.currentMode(), "fixture", mockk(), null,
                RemoteSftpFileAccess.ExecutionSource(identity, selection.value.workspace?.path ?: config.remoteWorkspacePath,
                    RemoteAgentConfigProfile("fixture", 0)), runtimeOwner = owner, checkSource = check)
                .also { executions += it }
        }
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            val command = firstArg<String>()
            val path = secondArg<String?>()
            commands += command to path
            CommandResult(when {
                command.endsWith("--get user.name") -> "name-${path?.substringAfterLast('/')}"
                command.endsWith("--get user.email") -> "fixture@example.invalid"
                command.endsWith("--get remote.origin.url") -> "https://fixture.invalid/repo.git"
                else -> ""
            }, 0)
        }
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } returns true
        coEvery { connection.removeGitCredentialConfig(any(), any()) } returns true
        val repository = GitRepository(engine, workspace, modes, factory, profiles)
        viewModel = CredentialViewModel(credentials, repository, settings, connection, workspace,
            mockk<GitHubDeviceFlowClient>(), factory, modes, context)
        store.put("credentials", viewModel)
        dispatcher.scheduler.runCurrent()
        commands.clear()
        executions.clear()
    }

    @After
    fun release() {
        store.clear()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
        unmockkObject(FileLogger)
    }

    private fun switchToB() {
        config = config("b.fixture.invalid", "/work/B")
        identities.value = identityB
        selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
    }

    @Test fun enablingPersistsOnlyAfterSuccessfulUploadWithCapturedScope() = runTest(dispatcher) {
        val finish = CompletableDeferred<Boolean>()
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers {
            assertSame(identityA, arg(2))
            assertEquals("/work/A", secondArg<String>())
            assertEquals(1, firstArg<List<GitCredential>>().size)
            arg<() -> Unit>(3).invoke()
            finish.await()
        }
        viewModel.setAutoInject(true)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertFalse(viewModel.state.value.autoInjectEnabled)
        finish.complete(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to true), persisted)
        assertTrue(viewModel.state.value.autoInjectEnabled)
        assertNull(viewModel.state.value.toast)
    }

    @Test fun uploadFailureKeepsSwitchDisabledAndShowsFailure() = runTest(dispatcher) {
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } returns false
        viewModel.setAutoInject(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to false), persisted)
        assertFalse(viewModel.state.value.autoInjectEnabled)
        assertEquals("injection failed", viewModel.state.value.toast)
    }

    @Test fun uploadExceptionDoesNotPersistEnabledOrExposeFailureDetails() = runTest(dispatcher) {
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } throws IllegalStateException("synthetic upload failure")
        viewModel.setAutoInject(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to false), persisted)
        assertEquals("injection failed", viewModel.state.value.toast)
    }

    @Test fun promptFailureMarksOnlyCapturedServerAskedAndPersistsDisabled() = runTest(dispatcher) {
        asked.clear()
        viewModel.refreshAutoInjectState()
        runCurrent()
        assertTrue(viewModel.state.value.showAutoInjectPrompt)
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } returns false
        viewModel.dismissAutoInjectPrompt(true)
        runCurrent()
        assertEquals(setOf("a.fixture.invalid:22"), asked)
        assertFalse(viewModel.state.value.showAutoInjectPrompt)
        assertFalse(viewModel.state.value.autoInjectEnabled)
        assertEquals("injection failed", viewModel.state.value.toast)
    }

    @Test fun failedRemovalStillPersistsDisabledWithoutUploadingOrFreezing() = runTest(dispatcher) {
        enabled["a.fixture.invalid:22"] = true
        coEvery { connection.removeGitCredentialConfig(any(), any()) } returns false
        viewModel.setAutoInject(false)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to false), persisted)
        assertFalse(viewModel.state.value.autoInjectEnabled)
        assertNull(viewModel.state.value.toast)
        coVerify(exactly = 1) { connection.removeGitCredentialConfig(identityA, any()) }
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
        assertTrue(executions.isEmpty())
    }

    @Test fun lateUploadFromAAfterServerSwitchCannotWritePreferencesOrToastForB() = runTest(dispatcher) {
        val finish = CompletableDeferred<Boolean>()
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers { finish.await() }
        viewModel.setAutoInject(true)
        runCurrent()
        switchToB()
        runCurrent()
        finish.complete(false)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertFalse(viewModel.state.value.autoInjectEnabled)
        assertNull(viewModel.state.value.toast)
        assertEquals("name-B", viewModel.state.value.userName)
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), identityB, any()) }
    }

    @Test fun workspaceRoundTripInvalidatesPendingUploadEvenOnSameConnection() = runTest(dispatcher) {
        val finish = CompletableDeferred<Boolean>()
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers { finish.await() }
        viewModel.setAutoInject(true)
        runCurrent()
        selection.value = WorkspaceRepository.Selection(Workspace("other", "/work/other", WorkspaceType.INTERNAL))
        selection.value = WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL))
        finish.complete(true)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertFalse(viewModel.state.value.autoInjectEnabled)
    }

    @Test fun queuedActionCannotRetargetBIfSelectionChangesBeforeCoroutineStarts() = runTest(dispatcher) {
        viewModel.setAutoInject(true)
        switchToB()
        runCurrent()
        assertTrue(persisted.isEmpty())
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
        assertEquals("name-B", viewModel.state.value.userName)
    }

    @Test fun modeRoundTripInvalidatesQueuedActionAndLocalModeHidesRemoteSwitch() = runTest(dispatcher) {
        viewModel.setAutoInject(true)
        modes.setMode(ExecutionMode.LOCAL_PROOT)
        modes.setMode(ExecutionMode.REMOTE_SSH)
        runCurrent()
        assertTrue(persisted.isEmpty())
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
        modes.setMode(ExecutionMode.LOCAL_PROOT)
        runCurrent()
        viewModel.refreshAutoInjectState()
        viewModel.setAutoInject(true)
        runCurrent()
        assertFalse(viewModel.state.value.isRemote)
        assertTrue(persisted.isEmpty())
    }

    @Test fun reconnectGenerationInvalidatesUploadWithoutChangingServerKey() = runTest(dispatcher) {
        val finish = CompletableDeferred<Boolean>()
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers { finish.await() }
        viewModel.setAutoInject(true)
        runCurrent()
        identities.value = RemoteConnectionIdentity(mockk(), identityA.home)
        finish.complete(true)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertNull(viewModel.state.value.toast)
    }

    @Test fun connectionAndSelectionChangesRefreshServerPromptAndIdentity() = runTest(dispatcher) {
        asked.remove("b.fixture.invalid:22")
        enabled["b.fixture.invalid:22"] = true
        switchToB()
        runCurrent()
        assertTrue(viewModel.state.value.autoInjectEnabled)
        assertTrue(viewModel.state.value.showAutoInjectPrompt)
        assertEquals("name-B", viewModel.state.value.userName)
    }

    @Test fun cancelledUploadDoesNotConvertCancellationIntoFailureOrPersistState() = runTest(dispatcher) {
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } throws CancellationException("Cancelled upload")
        viewModel.setAutoInject(true)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertNull(viewModel.state.value.toast)
    }

    @Test fun rapidEnableThenDisableAppliesInOrderAndCannotLeaveEnabledAfterLateUpload() = runTest(dispatcher) {
        val finish = CompletableDeferred<Boolean>()
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } coAnswers { finish.await() }
        viewModel.setAutoInject(true)
        runCurrent()
        viewModel.setAutoInject(false)
        runCurrent()
        coVerify(exactly = 0) { connection.removeGitCredentialConfig(any(), any()) }
        finish.complete(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to true, "a.fixture.invalid:22" to false), persisted)
        assertFalse(viewModel.state.value.autoInjectEnabled)
        coVerify(exactly = 1) { connection.removeGitCredentialConfig(identityA, any()) }
    }

    @Test fun identitySaveAndRefreshShareOneFrozenExecutionAndRepository() = runTest(dispatcher) {
        viewModel.saveUserIdentity("saved name", "saved@example.invalid", "https://fixture.invalid/saved.git")
        runCurrent()
        assertEquals(1, executions.size)
        assertTrue(commands.size >= 7)
        assertTrue(commands.all { it.second == "/work/A" })
        assertEquals("identity saved", viewModel.state.value.toast)
        assertEquals("name-A", viewModel.state.value.userName)
        assertTrue(commands.any { it.first.contains("--local remote.origin.url") })
    }

    @Test fun switchingWorkspaceDuringIdentityWriteCannotContinueOrPublishSuccess() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { engine.runCommandSyncUnbounded(match { it.contains("--local user.name") }, any(), any()) } coAnswers {
            commands += firstArg<String>() to secondArg<String?>()
            finish.await()
            CommandResult("", 0)
        }
        viewModel.saveUserIdentity("saved name", "saved@example.invalid", "https://fixture.invalid/saved.git")
        runCurrent()
        switchToB()
        runCurrent()
        finish.complete(Unit)
        runCurrent()
        assertEquals("name-B", viewModel.state.value.userName)
        assertNull(viewModel.state.value.toast)
        assertFalse(commands.any { it.first.contains("--local user.email") || it.first.contains("--local remote.origin.url") })
    }

    @Test fun queuedIdentitySaveCannotUseAReconnectedTransportBeforeItsFirstGitCommand() = runTest(dispatcher) {
        viewModel.saveUserIdentity("saved name", "saved@example.invalid", "https://fixture.invalid/saved.git")
        identities.value = RemoteConnectionIdentity(mockk(), identityA.home)
        runCurrent()
        assertFalse(commands.any { it.first.contains("--local user.name") || it.first.contains("--global user.name") })
        assertFalse(commands.any { it.first.contains("--local remote.origin.url") })
        assertNull(viewModel.state.value.toast)
    }

    private fun TestScope.assertReconnectDuringIdentityFreezeIsRejected(save: Boolean) {
        val freezeEntered = CompletableDeferred<Unit>()
        val resumeFreeze = CompletableDeferred<Unit>()
        var firstFreeze = true
        var staleExecution: WorkspaceExecutionContext? = null
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            val owner = secondArg<RuntimeOwner?>()
            val check = thirdArg<(() -> Unit)?>() ?: {}
            val gated = firstFreeze
            if (gated) {
                firstFreeze = false
                freezeEntered.complete(Unit)
                resumeFreeze.await()
            }
            check()
            val identity = requireNotNull(identities.value)
            WorkspaceExecutionContext(modes.currentMode(), "fixture", mockk(), null,
                RemoteSftpFileAccess.ExecutionSource(identity, selection.value.workspace!!.path,
                    RemoteAgentConfigProfile("fixture", 0)), runtimeOwner = owner, checkSource = check)
                .also {
                    executions += it
                    if (gated) staleExecution = it
                }
        }
        if (save) viewModel.saveUserIdentity("saved name", "saved@example.invalid", "https://fixture.invalid/saved.git")
        else viewModel.refreshIdentity()
        runCurrent()
        assertTrue(freezeEntered.isCompleted)
        identities.value = identityB
        runCurrent()
        val freshCommands = commands.toList()
        val freshState = viewModel.state.value
        assertTrue(freshCommands.any { it.first.endsWith("--get user.name") })
        assertEquals("name-A", freshState.userName)
        resumeFreeze.complete(Unit)
        runCurrent()
        assertSame(identityB, requireNotNull(staleExecution).remoteSource?.identity)
        assertEquals(freshCommands, commands)
        assertEquals(freshState, viewModel.state.value)
        assertNull(viewModel.state.value.toast)
        for (key in listOf("user.name", "user.email", "remote.origin.url")) {
            assertFalse(commands.any { it.first.contains("--local $key") || it.first.contains("--global $key") })
        }
    }

    @Test fun reconnectDuringIdentitySaveFreezeCannotIssueAnyGitCommandOnNewTransport() = runTest(dispatcher) {
        assertReconnectDuringIdentityFreezeIsRejected(save = true)
    }

    @Test fun reconnectDuringIdentityRefreshFreezeCannotReadOrPublishTheNewTransportsIdentity() = runTest(dispatcher) {
        assertReconnectDuringIdentityFreezeIsRejected(save = false)
    }

    @Test fun disconnectedEnablePersistsDisabledAndShowsFailureWithoutUploading() = runTest(dispatcher) {
        identities.value = null
        runCurrent()
        viewModel.setAutoInject(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to false), persisted)
        assertFalse(viewModel.state.value.autoInjectEnabled)
        assertEquals("injection failed", viewModel.state.value.toast)
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
    }

    @Test fun emptyWorkspaceAndFallbackScopeCannotEnableInjection() = runTest(dispatcher) {
        selection.value = WorkspaceRepository.Selection(null)
        config = config("a.fixture.invalid", "")
        runCurrent()
        viewModel.setAutoInject(true)
        runCurrent()
        assertEquals(listOf("a.fixture.invalid:22" to false), persisted)
        assertEquals("injection failed", viewModel.state.value.toast)
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
    }

    @Test fun switchingWorkspaceDuringFactoryCaptureNeverUploadsToEitherWorkspace() = runTest(dispatcher) {
        val finish = CompletableDeferred<Unit>()
        coEvery { factory.freeze(any(), any(), any()) } coAnswers {
            val check = thirdArg<(() -> Unit)?>() ?: {}
            finish.await()
            check()
            error("Changed selection should have rejected capture")
        }
        viewModel.setAutoInject(true)
        runCurrent()
        selection.value = WorkspaceRepository.Selection(null)
        finish.complete(Unit)
        runCurrent()
        assertTrue(persisted.isEmpty())
        assertNull(viewModel.state.value.toast)
        coVerify(exactly = 0) { connection.uploadGitCredentialConfig(any(), any(), any(), any()) }
    }

    @Test fun credentialChangesResyncOnlyCapturedEnabledServerWithoutAlteringPreferences() = runTest(dispatcher) {
        enabled["a.fixture.invalid:22"] = true
        coEvery { connection.uploadGitCredentialConfig(any(), any(), any(), any()) } returns false
        viewModel.saveCredential(credentialFlow.value.single())
        runCurrent()
        coVerify(exactly = 1) { connection.uploadGitCredentialConfig(any(), "/work/A", identityA, any()) }
        assertTrue(persisted.isEmpty())
        assertTrue(enabled.getValue("a.fixture.invalid:22"))
        assertEquals("credential saved", viewModel.state.value.toast)
    }
}
