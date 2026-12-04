package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTerminalExecutionRetentionTest {
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "terminal-origin")
    private val profile = ContainerProfile.BUILTIN_ALPINE.copy(
        id = "retained-chroot", localRuntime = LocalContainerRuntime.CHROOT,
        chrootInstance = ChrootInstance("a".repeat(24), 1, 2, 1)
    )

    private fun execution(
        caller: Job,
        checkRuntime: () -> Unit = {},
        checkSource: () -> Unit = {}
    ): WorkspaceExecutionContext {
        val runtime = LocalRuntimeCapture(owner, profile.id, 3, requireNotNull(profile.chrootInstance),
            "/fixture/workspace", "/root", "runtime-digest", Any(), checkRuntime)
        val snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 2, 3, Any())
        return WorkspaceExecutionContext(
            mode = ExecutionMode.LOCAL_PROOT,
            fileCacheIdentity = "retained-source",
            fileAccess = mockk(),
            localMapping = null,
            remoteSource = null,
            localFolderSnapshot = LocalFolderSnapshot.EMPTY,
            runtimeOwner = owner,
            localRuntimeCapture = runtime,
            profileSnapshot = snapshot,
            cancellationJob = caller,
            workspaceRef = WorkspaceRef.nativeLocal(profile.id, "/fixture/workspace"),
            workspacePath = "/fixture/workspace",
            checkSource = checkSource
        )
    }

    @Test
    fun terminalDerivedCaptureKeepsFrozenFieldsAndOriginalCancelledCaptureStillRejectsSyncReads() = runTest {
        val caller = Job()
        val original = execution(caller)
        val retained = original.retainedForTerminal()
        assertNotSame(original, retained)
        assertEquals(original.mode, retained.mode)
        assertEquals(original.fileCacheIdentity, retained.fileCacheIdentity)
        assertSame(original.fileAccess, retained.fileAccess)
        assertSame(original.localMapping, retained.localMapping)
        assertSame(original.remoteSource, retained.remoteSource)
        assertSame(original.localFolderSnapshot, retained.localFolderSnapshot)
        assertSame(original.runtimeOwner, retained.runtimeOwner)
        assertSame(original.localRuntimeCapture, retained.localRuntimeCapture)
        assertSame(original.profileSnapshot, retained.profileSnapshot)
        assertSame(original.runtimeWorkspaceSource, retained.runtimeWorkspaceSource)
        assertSame(original.workspaceRef, retained.workspaceRef)
        assertSame(original.executionBackend, retained.executionBackend)
        assertEquals(original.workspacePath, retained.workspacePath)
        caller.cancel()
        assertTrue(runCatching { original.checkCurrent() }.exceptionOrNull() is CancellationException)
        var read = false
        val failure = runCatching { original.useCaptured { read = true; original.fileAccess.readFile("/fixture/file") } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(read)
        retained.checkCurrent()
    }

    @Test
    fun derivedTerminalStillRejectsStableSourceAndRuntimeAuthorityRevocationAfterCallerCancellation() = runTest {
        val caller = Job()
        var sourceCurrent = true
        var runtimeCurrent = true
        val original = execution(caller,
            checkRuntime = { if (!runtimeCurrent) throw CancellationException("Root or owner revoked") },
            checkSource = { if (!sourceCurrent) throw CancellationException("profile or workspace source revoked") }
        )
        val retained = original.retainedForTerminal()
        caller.cancel()
        retained.checkCurrent()
        sourceCurrent = false
        assertTrue(runCatching { retained.checkCurrent() }.exceptionOrNull() is CancellationException)
        sourceCurrent = true
        runtimeCurrent = false
        assertTrue(runCatching { retained.checkCurrent() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun nonChrootCaptureCannotUseTerminalRetentionToBypassCommandOrFileCancellation() = runTest {
        val caller = Job()
        val original = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "proot", mockk(), null, null,
            runtimeOwner = owner, cancellationJob = caller) {}
        assertTrue(runCatching { original.retainedForTerminal() }.exceptionOrNull() is IllegalArgumentException)
        caller.cancel()
        assertTrue(runCatching { original.checkCurrent() }.exceptionOrNull() is CancellationException)
    }
}
