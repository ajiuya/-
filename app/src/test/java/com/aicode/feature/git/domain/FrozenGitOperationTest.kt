package com.aicode.feature.git.domain

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.git.domain.model.GraphCommit
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FrozenGitOperationTest {
    private class Fixture {
        val modes = ExecutionModeHolder()
        val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL)))
        val workspace = mockk<WorkspaceRepository>()
        val engine = mockk<CommandEngine>()
        val factory = mockk<WorkspaceExecutionContextFactory>()
        val settings = mockk<ContainerSettingsRepository>()
        var configurationRevision = 7L
        val contexts = mutableListOf<WorkspaceExecutionContext>()
        val commands = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val repo: GitRepository

        init {
            every { workspace.selection } returns selection
            every { workspace.currentPath() } answers { selection.value.workspace!!.path }
            every { settings.activeProfileSelectionRevision } returns 3L
            every { settings.profileConfigurationRevision } answers { configurationRevision }
            coEvery { factory.freeze(any(), any(), any()) } answers {
                val owner = secondArg<RuntimeOwner?>()
                val check = thirdArg<(() -> Unit)?>() ?: {}
                check()
                WorkspaceExecutionContext(modes.currentMode(), "source", mockk(), null, null,
                    runtimeOwner = owner, checkSource = check).also { contexts += it }
            }
            coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
                val execution = requireNotNull(WorkspaceExecutionContext.current())
                assertEquals(RuntimeOwnerKind.GIT, execution.runtimeOwner?.kind)
                commands += firstArg<String>() to secondArg<String?>()
                val output = when {
                    firstArg<String>().contains("@{upstream}") -> "fatal: no upstream"
                    firstArg<String>().endsWith(" remote") -> "origin"
                    firstArg<String>().contains("--abbrev-ref HEAD") -> "main"
                    firstArg<String>().contains("status") -> "## main"
                    else -> ""
                }
                CommandResult(output, 0)
            }
            repo = GitRepository(engine, workspace, modes, factory, settings)
        }
    }

    @Test fun pushAndPostActionSnapshotShareOneCapturedRepositoryAndOwner() = runTest {
        val f = Fixture()
        f.repo.setRepoPath("/work/A/repo")
        val operation = f.repo.captureOperation()
        f.repo.push(operation)
        coroutineScope {
            val status = async { f.repo.status(operation) }
            val refs = async { f.repo.loadAllRefs(operation) }
            status.await(); refs.await()
        }
        assertEquals(1, f.contexts.size)
        assertEquals(operation.owner, f.contexts.single().runtimeOwner)
        assertTrue(f.commands.size >= 6)
        assertTrue(f.commands.all { it.second == "/work/A/repo" })
    }

    @Test fun repositoryRoundTripDuringFirstCommandRejectsAllLaterPushCommands() = runTest {
        val f = Fixture()
        f.repo.setRepoPath("/work/A/repo")
        val operation = f.repo.captureOperation()
        coEvery { f.engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            f.commands += firstArg<String>() to secondArg<String?>()
            f.repo.setRepoPath("/work/A/other")
            f.repo.setRepoPath("/work/A/repo")
            CommandResult("fatal: no upstream", 0)
        }
        try { f.repo.push(operation); fail("Expected expired source") } catch (_: GitOperationExpiredException) { }
        assertEquals(1, f.commands.size)
        assertFalse(f.commands.single().first.contains("push"))
        assertNotEquals(operation.owner, f.repo.captureOperation().owner)
    }

    @Test fun workspaceRoundTripRejectsRefreshAndLaterDiffFromOldSnapshot() = runTest {
        val f = Fixture()
        val operation = f.repo.captureOperation()
        f.repo.status(operation)
        val count = f.commands.size
        f.selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
        f.selection.value = WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL))
        try { f.repo.loadAllRefs(operation); fail("Expected stale refresh") } catch (_: GitOperationExpiredException) { }
        try { f.repo.showFileContent("HEAD", "file.kt", operation); fail("Expected stale diff") } catch (_: GitOperationExpiredException) { }
        assertEquals(count, f.commands.size)
        assertNotEquals(operation.owner, f.repo.captureOperation().owner)
    }

    @Test fun profileAndModeChangesRejectEvenBeforeFirstCommand() = runTest {
        val f = Fixture()
        val operation = f.repo.captureOperation()
        f.configurationRevision++
        try { f.repo.stageAll(operation); fail("Expected stale profile") } catch (_: GitOperationExpiredException) { }
        val current = f.repo.captureOperation()
        f.modes.setMode(ExecutionMode.REMOTE_SSH)
        f.modes.setMode(ExecutionMode.LOCAL_PROOT)
        try { f.repo.status(current); fail("Expected stale mode") } catch (_: GitOperationExpiredException) { }
        assertTrue(f.commands.isEmpty())
    }

    @Test fun missingAuthorizationDoesNotTurnDiscoveryIntoNotARepositoryOrRetryInit() = runTest {
        val f = Fixture()
        coEvery { f.factory.freeze(any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()
        for (block in listOf<suspend () -> Any>({ f.repo.discoverRepos() }, { f.repo.initRepo() })) {
            try { block(); fail("Expected owner authorization") } catch (_: LocalRuntimeAuthorizationRequired) { }
        }
        coVerify(exactly = 0) { f.engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    private suspend fun Fixture.loadGraph(append: Boolean, operation: FrozenGitOperation) =
        if (append) repo.graphAppend(
            listOf(GraphCommit("head1111", "head1111", "Alice", "d", "head", parents = listOf("root1111"))),
            limit = 2,
            operation = operation
        ) else repo.graph(limit = 2, operation = operation)

    @Test fun graphAndAppendRejectRepositoryChangesBeforeDispatch() = runTest {
        for (append in listOf(false, true)) {
            val f = Fixture()
            f.repo.setRepoPath("/work/A/repo")
            val operation = f.repo.captureOperation()
            f.repo.setRepoPath("/work/A/other")

            val observed = runCatching { f.loadGraph(append, operation) }.exceptionOrNull()

            assertTrue(observed is GitOperationExpiredException)
            assertTrue(f.commands.isEmpty())
            coVerify(exactly = 0) { f.factory.freeze(any(), any(), any()) }
            coVerify(exactly = 0) { f.engine.runCommandSyncUnbounded(any(), any(), any()) }
        }
    }

    @Test fun graphAndAppendRejectWorkspaceChangesWhileFreezeIsSuspended() = runTest {
        for (append in listOf(false, true)) {
            val f = Fixture()
            val operation = f.repo.captureOperation()
            val freezeEntered = CompletableDeferred<Unit>()
            val resumeFreeze = CompletableDeferred<Unit>()
            coEvery { f.factory.freeze(any(), any(), any()) } coAnswers {
                val mode = f.modes.currentMode()
                val owner = secondArg<RuntimeOwner?>()
                val check = thirdArg<(() -> Unit)?>() ?: {}
                freezeEntered.complete(Unit)
                resumeFreeze.await()
                WorkspaceExecutionContext(mode, "old-source", mockk(), null, null,
                    runtimeOwner = owner, checkSource = check)
            }
            val pending = async { runCatching { f.loadGraph(append, operation) }.exceptionOrNull() }
            freezeEntered.await()
            f.selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
            resumeFreeze.complete(Unit)

            assertTrue(pending.await() is GitOperationExpiredException)
            assertTrue(f.commands.isEmpty())
            coVerify(exactly = 1) { f.factory.freeze(any(), any(), any()) }
            coVerify(exactly = 0) { f.engine.runCommandSyncUnbounded(any(), any(), any()) }
        }
    }

    @Test fun graphAndAppendRejectResultsAfterWorkspaceChangesDuringDispatch() = runTest {
        for (append in listOf(false, true)) {
            val f = Fixture()
            f.repo.setRepoPath("/work/A/repo")
            val operation = f.repo.captureOperation()
            val commandEntered = CompletableDeferred<Unit>()
            val resumeCommand = CompletableDeferred<Unit>()
            coEvery { f.engine.runCommandSyncUnbounded(any(), any(), any()) } coAnswers {
                val execution = requireNotNull(WorkspaceExecutionContext.current())
                assertEquals(operation.owner, execution.runtimeOwner)
                f.commands += firstArg<String>() to secondArg<String?>()
                commandEntered.complete(Unit)
                resumeCommand.await()
                CommandResult("root1111\u001froot1111\u001fAlice\u001fd\u001froot\u001f\u001f", 0)
            }
            val pending = async { runCatching { f.loadGraph(append, operation) }.exceptionOrNull() }
            commandEntered.await()
            f.selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
            resumeCommand.complete(Unit)

            assertTrue(pending.await() is GitOperationExpiredException)
            assertEquals(1, f.commands.size)
            assertEquals("/work/A/repo", f.commands.single().second)
            assertTrue(f.commands.single().first.contains("--topo-order"))
            coVerify(exactly = 1) { f.engine.runCommandSyncUnbounded(any(), "/work/A/repo", any()) }
            coVerify(exactly = 0) { f.engine.runCommandSyncUnbounded(any(), "/work/B", any()) }
        }
    }

    @Test fun graphAndAppendPropagateCancellationInsteadOfReturningAnEmptyGraph() = runTest {
        for (append in listOf(false, true)) {
            val f = Fixture()
            val operation = f.repo.captureOperation()
            val cancelled = CancellationException("Graph query cancelled")
            coEvery { f.engine.runCommandSyncUnbounded(any(), any(), any()) } throws cancelled

            val observed = runCatching { f.loadGraph(append, operation) }.exceptionOrNull()

            assertTrue(observed is CancellationException)
            assertSame(cancelled, generateSequence(observed) { it.cause }.lastOrNull())
            coVerify(exactly = 1) { f.engine.runCommandSyncUnbounded(any(), "/work/A", any()) }
        }
    }

    @Test fun graphAndAppendPreserveRuntimeAuthorizationFailures() = runTest {
        for (append in listOf(false, true)) {
            val f = Fixture()
            val operation = f.repo.captureOperation()
            coEvery { f.factory.freeze(any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()

            val observed = runCatching { f.loadGraph(append, operation) }.exceptionOrNull()

            assertTrue(observed is LocalRuntimeAuthorizationRequired)
            coVerify(exactly = 0) { f.engine.runCommandSyncUnbounded(any(), any(), any()) }
        }
    }

    @Test fun captureUsesOnlyAnExactOrDescendantRepositoryInTheSelectedWorkspace() {
        val f = Fixture()
        for (path in listOf("/work/A", "/work/A/", "/work/A/repo", "/work/A/repo/")) {
            f.repo.setRepoPath(path)
            assertEquals(path.trimEnd('/'), f.repo.captureOperation().repoRoot)
        }
        for (path in listOf("/work/A-other", "/work/B/repo", "/work", "/", "relative/repo", "/work/A/../B")) {
            f.repo.setRepoPath(path)
            assertEquals("/work/A", f.repo.captureOperation().repoRoot)
        }
    }

    @Test fun aRepositorySelectedForAnOldWorkspaceNeverBecomesTheNewWorkspaceRepository() {
        val f = Fixture()
        f.repo.setRepoPath("/work/A/repo")
        val operation = f.repo.captureOperation()
        f.selection.value = WorkspaceRepository.Selection(Workspace("B", "/work/B", WorkspaceType.INTERNAL))
        assertEquals("/work/B", f.repo.captureOperation().repoRoot)
        assertTrue(runCatching { operation.checkCurrent() }.exceptionOrNull() is GitOperationExpiredException)
        f.selection.value = WorkspaceRepository.Selection(Workspace("A", "/work/A", WorkspaceType.INTERNAL))
        assertEquals("/work/A", f.repo.captureOperation().repoRoot)
    }

    @Test fun trailingWorkspaceSlashAndDotSegmentsDoNotBroadenRepositoryScope() {
        val f = Fixture()
        f.selection.value = WorkspaceRepository.Selection(Workspace("A", "/work/A/", WorkspaceType.INTERNAL))
        f.repo.setRepoPath("/work/A/child/../repo")
        assertEquals("/work/A/repo", f.repo.captureOperation().repoRoot)
        f.repo.setRepoPath("/work/A/../B/repo")
        assertEquals("/work/A/", f.repo.captureOperation().repoRoot)
    }

    @Test fun missingWorkspaceCannotCreateAGitOwner() {
        val f = Fixture()
        f.selection.value = WorkspaceRepository.Selection(null)
        try { f.repo.captureOperation(); fail("Expected workspace requirement") } catch (_: IllegalStateException) { }
    }
}
