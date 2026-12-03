package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PluginWorkspaceRegistryTest {
    private fun backend(localId: String = "remote") = NativeExecutionBackend("sample.plugin:$localId",
        WorkspaceRef.pluginBackendId("sample.plugin", localId), "Remote", BackendCapabilities(), mockk(), mockk(), null)
    private fun workspace(id: String, backendId: String = "remote"): Workspace {
        val ref = WorkspaceRef.plugin("sample.plugin", backendId, id)
        return Workspace(id, "/logical/$id", WorkspaceType.PLUGIN, id = id, backendId = "sample.plugin:$backendId", instanceId = ref.backendInstanceId, ref = ref)
    }

    @Test fun updatesAreBoundToPublicationAndNewOwnerCannotBeRevokedByOldOne() {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val first = backends.publish(backend(), Any()) {}
        backends.setActiveBackend(first.backend.id)
        val old = registry.open(first, "source") {}
        registry.set(old, listOf(workspace("old")))
        val freshPublication = backends.publish(backend(), Any()) {}
        val fresh = registry.open(freshPublication, "source") {}
        registry.set(fresh, listOf(workspace("fresh")))
        registry.revoke(first)
        assertThrows(CancellationException::class.java) { registry.upsert(old, listOf(workspace("late"))) }
        assertEquals(listOf("fresh"), registry.workspacesFor(first.backend.id).map { it.id })
    }

    @Test fun selectionRoundTripRejectsLateUpdatesEvenWithIdenticalBackendAndPath() {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val a = backends.publish(backend(), Any()) {}
        val b = backends.publish(backend("second"), Any()) {}
        backends.setActiveBackend(a.backend.id)
        val old = registry.open(a, "source") {}
        registry.set(old, listOf(workspace("same")))
        backends.setActiveBackend(b.backend.id)
        backends.setActiveBackend(a.backend.id)
        assertThrows(CancellationException::class.java) { registry.upsert(old, listOf(workspace("late"))) }
        val current = registry.open(a, "source") {}
        registry.set(current, listOf(workspace("fresh")))
        assertEquals(listOf("fresh"), registry.workspacesFor(a.backend.id).map { it.id })
    }

    @Test fun revokedPushAuthorityDisappearsWithoutGrantingAnotherSource() {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val publication = backends.publish(backend(), Any()) {}
        var active = true
        val registration = registry.open(publication, "first") { if (!active) throw CancellationException("revoked") }
        registry.set(registration, listOf(workspace("one")))
        active = false
        assertTrue(registry.workspacesFor(publication.backend.id).isEmpty())
        assertThrows(CancellationException::class.java) { registry.remove(registration, listOf("one")) }
        val other = registry.open(publication, "other") {}
        assertTrue(registry.workspacesFor(publication.backend.id).isEmpty())
        registry.set(other, listOf(workspace("two")))
        assertEquals("two", registry.workspacesFor(publication.backend.id).single().id)
    }

    @Test fun completedScanCanBeDisplayedAfterDiscoveryLeaseClosesWithoutRevivingTheLease() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val adapter = mockk<PluginExecutionBackendAdapter> {
            every { id } returns "sample.plugin:remote"
            every { instanceId } returns WorkspaceRef.pluginBackendId("sample.plugin", "remote")
        }
        val publication = backends.publish(adapter, Any()) {}
        var live = true
        val context = mockk<PluginInvocationContext> {
            every { sourceIdentity } returns "discovery"
            every { checkCurrent() } answers { if (!live) throw CancellationException("closed") }
        }
        coEvery { adapter.scan(context) } returns listOf(workspace("scan"))
        assertEquals(listOf("scan"), registry.scan(adapter, context).map { it.id })
        live = false
        assertEquals(listOf("scan"), registry.workspacesFor(adapter.id).map { it.id })
        registry.revoke(publication)
        assertTrue(registry.workspacesFor(adapter.id).isEmpty())
    }

    @Test fun hybridScanDoesNotInvalidateOrReplaceTheLivePushLease() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val adapter = mockk<PluginExecutionBackendAdapter> {
            every { id } returns "sample.plugin:remote"
            every { instanceId } returns WorkspaceRef.pluginBackendId("sample.plugin", "remote")
        }
        val publication = backends.publish(adapter, Any()) {}
        val push = registry.open(publication, "push") {}
        registry.set(push, listOf(workspace("same").copy(name = "push")))
        val context = mockk<PluginInvocationContext>(relaxed = true) { every { sourceIdentity } returns "scan" }
        coEvery { adapter.scan(context) } returns listOf(workspace("same").copy(name = "scan"), workspace("scanned"))
        registry.scan(adapter, context)
        assertEquals("push", registry.workspacesFor(adapter.id).first().name)
        registry.upsert(push, listOf(workspace("extra")))
        assertEquals(listOf("same", "scanned", "extra"), registry.workspacesFor(adapter.id).map { it.id })
    }

    @Test fun laterScanTokenRejectsAnEarlierResultWithoutReplacingTheNewSnapshot() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val adapter = mockk<PluginExecutionBackendAdapter> {
            every { id } returns "sample.plugin:remote"
            every { instanceId } returns WorkspaceRef.pluginBackendId("sample.plugin", "remote")
        }
        backends.publish(adapter, Any()) {}
        val context = mockk<PluginInvocationContext>(relaxed = true) { every { sourceIdentity } returns "same-source" }
        val started = CompletableDeferred<Unit>()
        val oldResult = CompletableDeferred<List<Workspace>>()
        var first = true
        coEvery { adapter.scan(context) } coAnswers {
            if (first) { first = false; started.complete(Unit); oldResult.await() } else listOf(workspace("fresh"))
        }
        val late = async { runCatching { registry.scan(adapter, context) } }
        started.await()
        registry.scan(adapter, context)
        oldResult.complete(listOf(workspace("stale")))
        assertTrue(late.await().exceptionOrNull() is CancellationException)
        assertEquals(listOf("fresh"), registry.workspacesFor(adapter.id).map { it.id })
    }

    @Test fun sourceRevocationUpdatesThePublishedFlowWithoutAReadAndKeepsTheCompletedScan() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val adapter = mockk<PluginExecutionBackendAdapter> {
            every { id } returns "sample.plugin:remote"
            every { instanceId } returns WorkspaceRef.pluginBackendId("sample.plugin", "remote")
        }
        val publication = backends.publish(adapter, Any()) {}
        val discovery = mockk<PluginInvocationContext>(relaxed = true) { every { sourceIdentity } returns "scan" }
        coEvery { adapter.scan(discovery) } returns listOf(workspace("scanned"))
        registry.scan(adapter, discovery)
        val live = MutableStateFlow(true)
        val push = mockk<PluginInvocationContext>(relaxed = true) {
            every { sourceIdentity } returns "push"
            every { changes } returns live.map { Unit }
            every { checkCurrent() } answers { if (!live.value) throw CancellationException("source closed") }
        }
        registry.preparePush(publication, push, "workspaces.set", listOf(workspace("pushed")), emptyList()).invoke()
        assertEquals(listOf("scanned", "pushed"), registry.workspacesByBackend.value[adapter.id]?.map { it.id })
        live.value = false
        val metadata = withTimeout(5_000) {
            registry.workspacesByBackend.first { it[adapter.id]?.map { item -> item.id } == listOf("scanned") }
        }
        assertEquals(listOf("scanned"), metadata[adapter.id]?.map { it.id })
        assertThrows(CancellationException::class.java) {
            registry.preparePush(publication, push, "workspaces.upsert", listOf(workspace("late")), emptyList())
        }
    }

    @Test fun oldPushRevocationAndLateApprovedResultsCannotRemoveTheReplacementProjection() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val publication = backends.publish(backend(), Any()) {}
        val oldLive = MutableStateFlow(true)
        val old = mockk<PluginInvocationContext>(relaxed = true) {
            every { sourceIdentity } returns "old"
            every { changes } returns oldLive.map { Unit }
            every { checkCurrent() } answers { if (!oldLive.value) throw CancellationException("revoked") }
        }
        registry.preparePush(publication, old, "workspaces.set", listOf(workspace("old")), emptyList()).invoke()
        val late = registry.preparePush(publication, old, "workspaces.set", listOf(workspace("late")), emptyList())
        val freshLive = MutableStateFlow(true)
        val fresh = mockk<PluginInvocationContext>(relaxed = true) {
            every { sourceIdentity } returns "fresh"
            every { changes } returns freshLive.map { Unit }
        }
        registry.preparePush(publication, fresh, "workspaces.set", listOf(workspace("fresh")), emptyList()).invoke()
        assertThrows(CancellationException::class.java) { late() }
        oldLive.value = false
        assertEquals(listOf("fresh"), registry.workspacesByBackend.value[publication.backend.id]?.map { it.id })
        backends.revoke(publication)
        val metadata = withTimeout(5_000) { registry.workspacesByBackend.first { publication.backend.id !in it } }
        assertTrue(metadata.isEmpty())
    }

    @Test fun republishingTheSelectedBackendObjectWithdrawsThePreviousMetadataWithoutARead() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val backend = backend()
        val publication = backends.publish(backend, Any()) {}
        backends.setActiveBackend(backend.id)
        val registration = registry.open(publication, "source") {}
        registry.set(registration, listOf(workspace("old")))
        assertEquals(listOf("old"), registry.workspacesByBackend.value[backend.id]?.map { it.id })
        backends.publish(backend, Any()) {}
        withTimeout(5_000) { registry.workspacesByBackend.first { backend.id !in it } }
        assertThrows(CancellationException::class.java) { registry.upsert(registration, listOf(workspace("late"))) }
    }

    @Test fun aRejectedMergedLimitNeverInstallsTheIncomingPushOrChangesThePreviousLease() = runBlocking<Unit> {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val adapter = mockk<PluginExecutionBackendAdapter> {
            every { id } returns "sample.plugin:remote"
            every { instanceId } returns WorkspaceRef.pluginBackendId("sample.plugin", "remote")
        }
        val publication = backends.publish(adapter, Any()) {}
        val discovery = mockk<PluginInvocationContext>(relaxed = true) { every { sourceIdentity } returns "scan" }
        coEvery { adapter.scan(discovery) } returns (0 until 500).map { workspace("id$it") }
        registry.scan(adapter, discovery)
        val previous = registry.open(publication, "old") {}
        registry.set(previous, listOf(workspace("id0").copy(name = "Old")))
        val snapshot = registry.workspacesByBackend.value
        val incoming = mockk<PluginInvocationContext>(relaxed = true) { every { sourceIdentity } returns "other" }
        val commit = registry.preparePush(publication, incoming, "workspaces.set", listOf(workspace("overflow")), emptyList())
        assertThrows(IllegalArgumentException::class.java) { commit() }
        assertSame(snapshot, registry.workspacesByBackend.value)
        previous.checkCurrent()
        registry.upsert(previous, listOf(workspace("id0").copy(name = "Still owned")))
        assertEquals("Still owned", registry.workspacesByBackend.value[adapter.id]?.first()?.name)
        assertEquals(500, registry.workspacesByBackend.value[adapter.id]?.size)
    }

    @Test fun foreignWorkspaceReferencesAndAccumulatedLimitsAreRejectedBeforePublishing() {
        val backends = ExecutionBackendRegistry()
        val registry = PluginWorkspaceRegistry(backends)
        val publication = backends.publish(backend(), Any()) {}
        val registration = registry.open(publication, "source") {}
        registry.set(registration, listOf(workspace("one")))
        assertThrows(IllegalArgumentException::class.java) { registry.upsert(registration, listOf(workspace("other", "foreign"))) }
        assertEquals(listOf("one"), registry.workspacesFor(publication.backend.id).map { it.id })
        registry.set(registration, (0 until 500).map { workspace("id$it") })
        assertThrows(IllegalArgumentException::class.java) { registry.upsert(registration, listOf(workspace("overflow"))) }
        assertEquals(500, registry.workspacesFor(publication.backend.id).size)
    }
}
