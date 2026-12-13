package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.DelegatingCommandEngine
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteSshEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.mention.FileMentionRepository
import com.aicode.feature.agent.domain.mention.FileMentionState
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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
class FileMentionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val local = mockk<LinuxContainerEngine>()
    private val remote = mockk<RemoteSshEngine>()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>()) {
            fileMentionRepository = FileMentionRepository(DelegatingCommandEngine(executionModeHolder, local, remote))
            every { sessions.getSessionsOfWorkspace(any<WorkspaceRef>()) } returns flowOf(emptyList())
            every { chatSessions.getAllSessionsByWorkspaceRef(any(), any()) } returns flowOf(emptyList())
            coEvery { sessions.getMostRecentSessionOfWorkspace(any<WorkspaceRef>()) } returns sessionRows.getValue(PARENT)
        }
    }

    @After fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun awaitResult() = withContext(Dispatchers.Default) {
        withTimeout(5_000) { vm.fileMentionState.first { it != FileMentionState.Loading } }
    }

    private suspend fun switchToSshAndAwaitInvalidation() {
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { vm.fileMentionState.first { it == FileMentionState.Idle } }
        }
    }

    @Test fun chrootUsesFrozenFileOwnerAndOnlyLoadsOncePerMenu() = runTest(dispatcher) {
        val instance = ChrootInstance("a".repeat(24), 1, 2, 1)
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(id = "test", isBuiltin = false,
            localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
        val ref = WorkspaceRef.nativeLocal(profile.id, "/work")
        coEvery { fixture.executionFactory.freeze(null, any(), any()) } coAnswers {
            val owner = checkNotNull(secondArg<RuntimeOwner?>())
            val checkSource = checkNotNull(thirdArg<(() -> Unit)?>())
            val runtime = LocalRuntimeCapture(owner, profile.id, 0, instance, "/work", "/root", "guest", Any(), profile, checkSource)
            WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "guest", fixture.browseFileAccess, null, null,
                runtimeOwner = owner, localRuntimeCapture = runtime, workspaceRef = ref, checkSource = checkSource)
        }
        coEvery { local.runCommandSyncIfReady(any(), "/work", any()) } coAnswers {
            val source = WorkspaceExecutionContext.current() ?: throw LocalRuntimeAuthorizationRequired()
            assertSame(source, currentCoroutineContext()[WorkspaceExecutionContext])
            assertEquals(RuntimeOwnerKind.FILE, source.runtimeOwner?.kind)
            assertSame(profile, source.localRuntimeCapture?.profile)
            assertEquals(source.runtimeOwner, source.localRuntimeCapture?.owner)
            CommandResult("src/Guest.kt\n", 0)
        }
        vm.setWorkspace("/work", "first", ref)
        vm.requestFileMention()
        vm.requestFileMention()
        assertEquals(FileMentionState.Ready(listOf("src/Guest.kt")), awaitResult())
        vm.requestFileMention()
        assertEquals(listOf("src/Guest.kt"), vm.matchFileMentions("gst"))
        coVerify(exactly = 1) { local.runCommandSyncIfReady(any(), "/work", any()) }
        vm.setWorkspace("/work", "second", ref)
        assertEquals(FileMentionState.Idle, vm.fileMentionState.value)
        assertTrue(vm.matchFileMentions("").isEmpty())
    }

    @Test fun samePathModeChangeDropsReadyFilesAndRoutesToSsh() = runTest(dispatcher) {
        coEvery { local.runCommandSyncIfReady(any(), "/work", any()) } returns CommandResult("local.kt", 0)
        coEvery { remote.runCommandSyncIfReady(any(), "/work", any()) } coAnswers {
            assertEquals(ExecutionMode.REMOTE_SSH, WorkspaceExecutionContext.current()?.mode)
            CommandResult("remote.kt", 0)
        }
        vm.setWorkspace("/work")
        vm.requestFileMention()
        assertEquals(FileMentionState.Ready(listOf("local.kt")), awaitResult())
        switchToSshAndAwaitInvalidation()
        assertTrue(vm.matchFileMentions("").isEmpty())
        vm.requestFileMention()
        assertEquals(FileMentionState.Ready(listOf("remote.kt")), awaitResult())
    }

    @Test fun staleLocalReferenceCannotRouteThroughAnotherProfileOrRemoteMode() = runTest(dispatcher) {
        val ref = WorkspaceRef.nativeLocal("original", "/work")
        vm.setWorkspace("/work", "selection", ref)
        coEvery { fixture.executionFactory.freeze(null, any(), any()) } coAnswers {
            val owner = checkNotNull(secondArg<RuntimeOwner?>())
            val mode = fixture.executionModeHolder.currentMode()
            val runtime = if (mode == ExecutionMode.LOCAL_PROOT) LocalRuntimeCapture(owner, "other", 0,
                ChrootInstance("b".repeat(24), 1, 2, 1), "/work", "/root", "guest", Any()) {} else null
            WorkspaceExecutionContext(mode, "changed", fixture.browseFileAccess, null, null, runtimeOwner = owner,
                localRuntimeCapture = runtime, workspaceRef = ref, checkSource = thirdArg())
        }
        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            fixture.executionModeHolder.setMode(mode)
            vm.requestFileMention()
            assertEquals(FileMentionState.Unavailable, awaitResult())
        }
        coVerify(exactly = 0) { local.runCommandSyncIfReady(any(), any(), any()); remote.runCommandSyncIfReady(any(), any(), any()) }
    }

    @Test fun pluginUsesOnlyItsCapturedBackendAndRejectsAnotherReferenceAtTheSamePath() = runTest(dispatcher) {
        val ref = WorkspaceRef.plugin("sample.test", "cloud", "first")
        val commands = mockk<CommandEngine>()
        val backend = NativeExecutionBackend("sample.test:cloud", ref.backendInstanceId, "Test", BackendCapabilities(),
            commands, fixture.browseFileAccess, null)
        coEvery { fixture.executionFactory.freeze(null, any(), any()) } coAnswers {
            WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "plugin", fixture.browseFileAccess, null, null,
                runtimeOwner = secondArg(), workspaceRef = ref, workspacePath = "/work", executionBackend = backend,
                checkSource = thirdArg())
        }
        coEvery { commands.runCommandSyncIfReady(any(), "/work", any()) } returns CommandResult("plugin.kt", 0)
        vm.setWorkspace("/work", "a", ref)
        vm.requestFileMention()
        assertEquals(FileMentionState.Ready(listOf("plugin.kt")), awaitResult())
        vm.setWorkspace("/work", "b", WorkspaceRef.plugin("sample.test", "cloud", "second"))
        vm.requestFileMention()
        assertEquals(FileMentionState.Unavailable, awaitResult())
        coVerify(exactly = 1) { commands.runCommandSyncIfReady(any(), any(), any()) }
        coVerify(exactly = 0) { local.runCommandSyncIfReady(any(), any(), any()); remote.runCommandSyncIfReady(any(), any(), any()) }
    }

    @Test fun captureFailuresDoNotCallUnboundCommandsOrLeaveMenuLoading() = runTest(dispatcher) {
        vm.setWorkspace("/work")
        for (failure in listOf(LocalRuntimeAuthorizationRequired(), CancellationException("not ready"), IOException("unavailable"))) {
            coEvery { fixture.executionFactory.freeze(null, any(), any()) } throws failure
            vm.requestFileMention()
            assertEquals(FileMentionState.Unavailable, awaitResult())
        }
        coVerify(exactly = 0) { local.runCommandSyncIfReady(any(), any(), any()) }
    }

    @Test fun lateCommandCannotRepopulateDismissedMenuOrOverwriteReopenedSelection() = runTest(dispatcher) {
        vm.setWorkspace("/work", "a")
        for (action in listOf("dismiss", "switchWorkspace", "switchMode")) {
            val started = CompletableDeferred<Job>()
            val release = CompletableDeferred<Unit>()
            coEvery { local.runCommandSyncIfReady(any(), "/work", any()) } coAnswers {
                if (started.complete(currentCoroutineContext().job)) {
                    withContext(NonCancellable) { release.await() }
                    CommandResult("old.kt", 0)
                } else CommandResult("new.kt", 0)
            }
            try {
                vm.requestFileMention()
                val old = withContext(Dispatchers.Default) { withTimeout(5_000) { started.await() } }
                when (action) {
                    "switchWorkspace" -> {
                        vm.setWorkspace("/work", "b")
                        vm.setWorkspace("/work", "a")
                        vm.requestFileMention()
                        assertEquals(FileMentionState.Ready(listOf("new.kt")), awaitResult())
                    }
                    "switchMode" -> switchToSshAndAwaitInvalidation()
                    else -> vm.dismissFileMention()
                }
                assertTrue(old.isCancelled)
                release.complete(Unit)
                withContext(Dispatchers.Default) { withTimeout(5_000) { old.join() } }
                runCurrent()
                val expected = if (action == "switchWorkspace") FileMentionState.Ready(listOf("new.kt")) else FileMentionState.Idle
                assertEquals(expected, vm.fileMentionState.value)
            } finally {
                release.complete(Unit)
                vm.dismissFileMention()
            }
        }
    }
}
