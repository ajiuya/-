package com.aicode.feature.agent.domain.container

import com.aicode.feature.agent.presentation.runtime.ExecutionBackendJobFence
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionBackendSwitchTest {
    @Test
    fun capturedSwitchCommitsToThePublishedTarget() {
        val registry = ExecutionBackendRegistry()
        val source = backend("source")
        val target = backend("target")
        registry.publish(source, Any()) {}
        val publication = registry.publish(target, Any()) {}
        assertTrue(registry.setActiveBackend(source.id))
        val sourceRevision = registry.selectionRevision

        val switch = registry.captureSwitch(publication, registry.captureSelection())
        switch.checkCurrent()
        assertSame(source, registry.activeBackend.value)
        switch.commit()

        assertSame(target, registry.activeBackend.value)
        assertEquals(target.id, registry.activeBackendId.value)
        assertEquals(sourceRevision + 1, registry.selectionRevision)
    }

    @Test
    fun replacingTargetPublicationMakesCapturedSwitchFailClosed() {
        val registry = ExecutionBackendRegistry()
        val source = backend("source")
        val target = backend("target")
        registry.publish(source, Any()) {}
        val publication = registry.publish(target, Any()) {}
        assertTrue(registry.setActiveBackend(source.id))
        val switch = registry.captureSwitch(publication, registry.captureSelection())
        val replacement = backend("target")
        registry.publish(replacement, Any()) {}

        assertThrows(CancellationException::class.java) { switch.commit() }
        assertSame(source, registry.activeBackend.value)
        assertSame(replacement, registry.find(target.id))
    }

    @Test
    fun republishingTheSameUnselectedTargetRejectsBothOldConfirmationAndPendingCommit() {
        val registry = ExecutionBackendRegistry()
        val source = registry.publish(backend("source"), Any()) {}
        val target = registry.publish(backend("target"), Any()) {}
        assertTrue(registry.setActiveBackend(source.backend.id))
        val selection = registry.captureSelection()
        val switch = registry.captureSwitch(target, selection)

        val fresh = registry.publish(target.backend, target.owner) {}

        assertEquals(selection, registry.captureSelection())
        assertThrows(CancellationException::class.java) { registry.captureSwitch(target, selection) }
        assertThrows(CancellationException::class.java) { switch.commit() }
        assertEquals(selection, registry.captureSelection())
        registry.captureSwitch(fresh, selection).commit()
        assertSame(fresh, registry.captureSelection().publication)
    }

    @Test
    fun changingSourceSelectionRevisionMakesCapturedSwitchFailClosed() {
        val registry = ExecutionBackendRegistry()
        val source = backend("source")
        val target = backend("target")
        val intermediate = backend("intermediate")
        registry.publish(source, Any()) {}
        val publication = registry.publish(target, Any()) {}
        registry.publish(intermediate, Any()) {}
        assertTrue(registry.setActiveBackend(source.id))
        val switch = registry.captureSwitch(publication, registry.captureSelection())

        assertTrue(registry.setActiveBackend(intermediate.id))
        assertTrue(registry.setActiveBackend(source.id))
        assertSame(source, registry.activeBackend.value)

        assertThrows(CancellationException::class.java) { switch.commit() }
        assertSame(source, registry.activeBackend.value)
        assertEquals(source.id, registry.activeBackendId.value)
    }

    @Test
    fun retirementRejectsNewJobsCancelsTrackedJobAndWaitsForItsCleanup() = runBlocking {
        val fence = ExecutionBackendJobFence()
        val backend = ExecutionBackendRegistry().publish(backend("retiring"), Any()) {}
        val entered = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val cleanupRelease = CompletableDeferred<Unit>()
        val cleanupFinished = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.LAZY) {
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                cleanupStarted.complete(Unit)
                withContext(NonCancellable) { cleanupRelease.await() }
                cleanupFinished.complete(Unit)
            }
        }
        assertTrue(fence.track(job, backend))
        job.start()
        withTimeout(5_000) { entered.await() }
        val actionStarted = CompletableDeferred<Unit>()
        val retiring = async {
            fence.retire(backend) { actionStarted.complete(Unit) }
        }

        try {
            withTimeout(5_000) { cleanupStarted.await() }
            assertTrue(fence.isRetiring(backend))
            assertFalse(actionStarted.isCompleted)
            assertFalse(retiring.isCompleted)
            val rejected = Job()
            assertFalse(fence.track(rejected, backend))
            rejected.cancel()
        } finally {
            cleanupRelease.complete(Unit)
        }

        withTimeout(5_000) { retiring.await() }
        assertTrue(cleanupFinished.isCompleted)
        assertTrue(job.isCancelled)
        assertTrue(actionStarted.isCompleted)
        assertFalse(fence.isRetiring(backend))

        val acceptedAfterRetirement = Job()
        assertTrue(fence.track(acceptedAfterRetirement, backend))
        acceptedAfterRetirement.cancelAndJoin()
    }

    @Test
    fun throwingRetireActionReleasesRetiringGate() = runBlocking {
        val fence = ExecutionBackendJobFence()
        val backend = ExecutionBackendRegistry().publish(backend("exception"), Any()) {}
        val expected = IllegalStateException("retire action failed")
        val actual = try {
            fence.retire(backend) { throw expected }
            null
        } catch (failure: IllegalStateException) {
            failure
        }

        assertSame(expected, actual)
        assertFalse(fence.isRetiring(backend))
        val accepted = Job()
        assertTrue(fence.track(accepted, backend))
        accepted.cancelAndJoin()
    }

    @Test
    fun cancellingRetireActionReleasesRetiringGate() = runBlocking {
        val fence = ExecutionBackendJobFence()
        val backend = ExecutionBackendRegistry().publish(backend("cancelled"), Any()) {}
        val actionStarted = CompletableDeferred<Unit>()
        val retiring = launch {
            fence.retire(backend) {
                actionStarted.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(5_000) { actionStarted.await() }
        assertTrue(fence.isRetiring(backend))

        withTimeout(5_000) { retiring.cancelAndJoin() }

        assertFalse(fence.isRetiring(backend))
        val accepted = Job()
        assertTrue(fence.track(accepted, backend))
        accepted.cancelAndJoin()
    }

    @Test
    fun sameBackendObjectRepublishedDoesNotRetireReplacementJobs() = runBlocking {
        val registry = ExecutionBackendRegistry()
        val shared = backend("republished")
        val first = registry.publish(shared, Any()) {}
        val fence = ExecutionBackendJobFence()
        val oldJob = Job()
        assertTrue(fence.track(oldJob, first))
        val second = registry.publish(shared, Any()) {}
        val newJob = Job()
        assertTrue(fence.track(newJob, second))

        fence.retire(first) {
            assertTrue(oldJob.isCancelled)
            assertTrue(newJob.isActive)
        }
        assertTrue(newJob.isActive)
        newJob.cancelAndJoin()
    }

    private fun backend(localId: String): FakeExecutionBackend {
        val pluginId = "sample.switch"
        return FakeExecutionBackend(
            id = "$pluginId:$localId",
            instanceId = WorkspaceRef.pluginBackendId(pluginId, localId)
        )
    }

    private class FakeExecutionBackend(
        override val id: String,
        override val instanceId: String
    ) : ExecutionBackend {
        override val displayName: String = id
        override val capabilities = BackendCapabilities()
        override val commandEngine: CommandEngine get() = error("Not used by these tests")
        override val fileAccess: FileAccessProvider get() = error("Not used by these tests")
        override val terminalSessionProvider: TerminalSessionProvider? = null
    }
}
