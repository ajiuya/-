package com.aicode.feature.agent.presentation.runtime

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.terminal.domain.DelegatingTerminalSessionProvider
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionBackendSwitchCoordinatorTest {
    private val registry = ExecutionBackendRegistry()
    private val agents = mockk<AgentRunManager>()
    private val terminals = mockk<DelegatingTerminalSessionProvider>()
    private val modes = ExecutionModeHolder()
    private val writing = CompletableDeferred<Unit>()
    private val finishWrite = CompletableDeferred<Unit>()
    private val settings = ContainerSettingsRepository(object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            writing.complete(Unit)
            finishWrite.await()
            data.value = next
            return next
        }
    })
    private val coordinator = ExecutionBackendSwitchCoordinator(registry, agents, terminals, modes, settings)
    private val source = publish("sample.switch:source", WorkspaceRef.pluginBackendId("sample.switch", "source"))
    private val target = publish("sample.switch:target", WorkspaceRef.pluginBackendId("sample.switch", "target"))

    init {
        registry.setActiveBackend(source.backend.id)
        coEvery { agents.retireBackend(source, any()) } coAnswers { secondArg<suspend () -> Unit>()() }
    }

    private fun publish(id: String, instanceId: String) = registry.publish(
        NativeExecutionBackend(id, instanceId, id, BackendCapabilities(), mockk(), mockk(), null), Any()
    ) {}

    private suspend fun request() = coordinator.choices.first().targets.single { it.target === target }

    @Test fun commitsOnlyInsideBothGatesAndUnrelatedPublicationDoesNotInvalidateRequest() = runTest {
        val request = request()
        publish("sample.switch:other", WorkspaceRef.pluginBackendId("sample.switch", "other"))
        var retiring = false
        coEvery { agents.retireBackend(source, any()) } coAnswers {
            retiring = true
            secondArg<suspend () -> Unit>()()
            assertSame(target, registry.captureSelection().publication)
            retiring = false
        }
        coEvery { terminals.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            assertTrue(retiring)
            assertSame(request.source, firstArg<ExecutionBackendRegistry.Selection>())
            secondArg<() -> Unit>()()
            assertSame(source, registry.captureSelection().publication)
            thirdArg<suspend () -> Unit>()()
            assertSame(target, registry.captureSelection().publication)
        }
        coordinator.select(request)
        assertFalse(retiring)
        assertEquals(request.source.revision + 1, registry.selectionRevision)
    }

    @Test fun sameObjectRepublishedAfterClickCannotReachCleanup() = runTest {
        val request = request()
        val fresh = registry.publish(target.backend, target.owner) {}
        assertEquals(request.source, registry.captureSelection())
        assertFalse(request in coordinator.choices.first().targets)
        assertTrue(coordinator.choices.first().targets.any { it.target === fresh })
        assertTrue(runCatching { coordinator.select(request) }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { agents.retireBackend(any(), any()) }
        assertEquals(request.source, registry.captureSelection())
    }

    @Test fun departingPublicationReplacedWhileRetiringDoesNotCloseReplacementTerminals() = runTest {
        val request = request()
        coEvery { agents.retireBackend(source, any()) } coAnswers {
            registry.publish(source.backend, source.owner) {}
            secondArg<suspend () -> Unit>()()
        }
        assertTrue(runCatching { coordinator.select(request) }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { terminals.closeForBackendSwitch(any(), any(), any()) }
        assertSame(source.backend, registry.currentBackend())
        assertEquals(request.source.revision + 1, registry.selectionRevision)
    }

    @Test fun targetRevokedDuringTerminalCleanupCannotCommit() = runTest {
        val request = request()
        val cleaning = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { terminals.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            cleaning.complete(Unit)
            resume.await()
            thirdArg<suspend () -> Unit>()()
        }
        val result = async { runCatching { coordinator.select(request) } }
        cleaning.await()
        registry.revoke(target)
        resume.complete(Unit)
        assertTrue(result.await().exceptionOrNull() is CancellationException)
        assertEquals(request.source, registry.captureSelection())
    }

    @Test fun profileWritePendingBeforeRevisionChangesPreventsPluginToPluginCommit() = runTest {
        val request = request()
        val cleaning = CompletableDeferred<Unit>()
        coEvery { terminals.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            cleaning.complete(Unit)
            writing.await()
            assertEquals(request.profileRevision, settings.activeProfileSelectionRevision)
            thirdArg<suspend () -> Unit>()()
        }
        val result = async { runCatching { coordinator.select(request) } }
        cleaning.await()
        val writer = launch { settings.setActiveProfile("new-profile") }
        try {
            assertTrue(result.await().exceptionOrNull() is CancellationException)
            assertEquals(request.source, registry.captureSelection())
        } finally {
            finishWrite.complete(Unit)
            writer.join()
        }
    }

    @Test fun cancellationCannotBeHiddenByNonCancellableTerminalCleanup() = runTest {
        val request = request()
        val cleaning = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { terminals.closeForBackendSwitch(any(), any(), any()) } coAnswers {
            val commit = thirdArg<suspend () -> Unit>()
            withContext(NonCancellable) {
                cleaning.complete(Unit)
                resume.await()
                commit()
            }
        }
        val switching = launch { coordinator.select(request) }
        cleaning.await()
        switching.cancel()
        resume.complete(Unit)
        switching.join()
        assertTrue(switching.isCancelled)
        assertEquals(request.source, registry.captureSelection())
    }

    @Test fun unresponsiveAgentCleanupTimesOutWithoutCommitting() = runTest {
        val request = request()
        coEvery { agents.retireBackend(source, any()) } coAnswers { awaitCancellation() }
        assertTrue(runCatching { coordinator.select(request) }.exceptionOrNull() is TimeoutCancellationException)
        coVerify(exactly = 0) { terminals.closeForBackendSwitch(any(), any(), any()) }
        assertEquals(request.source, registry.captureSelection())
    }

    @Test fun cleanupReturningWithoutCommitIsNotSuccess() = runTest {
        val request = request()
        coEvery { terminals.closeForBackendSwitch(any(), any(), any()) } returns Unit
        assertTrue(runCatching { coordinator.select(request) }.exceptionOrNull() is IllegalStateException)
        assertEquals(request.source, registry.captureSelection())
    }

    @Test fun onlyCurrentNativeModeIsSelectableAndModeRoundTripInvalidatesConsent() = runTest {
        val local = publish(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, WorkspaceRef.nativeLocal("local", "/").backendInstanceId)
        val ssh = publish(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID, WorkspaceRef.nativeSsh("example.test", 22, "user", "/").backendInstanceId)
        val localChoices = coordinator.choices.first().targets
        val request = localChoices.single { it.target === local }
        assertFalse(localChoices.any { it.target === ssh })
        assertTrue(runCatching { coordinator.select(request.copy(target = ssh)) }.exceptionOrNull() is IllegalStateException)
        modes.setMode(ExecutionMode.REMOTE_SSH)
        val remoteChoices = coordinator.choices.first().targets
        assertTrue(remoteChoices.any { it.target === ssh })
        assertFalse(remoteChoices.any { it.target === local })
        modes.setMode(ExecutionMode.LOCAL_PROOT)
        assertTrue(runCatching { coordinator.select(request) }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { agents.retireBackend(any(), any()) }
        assertEquals(request.source, registry.captureSelection())
        assertFalse(writing.isCompleted)
    }
}
