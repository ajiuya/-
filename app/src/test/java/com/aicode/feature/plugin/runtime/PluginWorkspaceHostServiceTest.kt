package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginExecutionBackendCapabilitiesRef
import com.aicode.feature.plugin.domain.PluginExecutionBackendDefinition
import com.aicode.feature.plugin.domain.PluginExecutionBackendHandlersRef
import com.aicode.feature.plugin.domain.PluginRuntime
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class PluginWorkspaceHostServiceTest {
    private val backends = ExecutionBackendRegistry()
    private val workspaces = PluginWorkspaceRegistry(backends)
    private val gateway = mockk<PluginHostGateway>(relaxed = true)
    private fun capture(epoch: Long) = mockk<PluginCapture>(relaxed = true) {
        every { id } returns "sample.plugin"
        every { installRevision } returns "install"
        every { contentHash } returns "hash"
        every { activationEpoch } returns epoch
    }
    private val original = capture(1L)
    private val runtime = PluginRuntime("sample.plugin", "javascript", File("/plugin"), File("/plugin/main.js"), listOf("node", "main.js"))
    private val definition = PluginExecutionBackendDefinition("sample.plugin", "remote", LocalizedText.single("Remote"), LocalizedText.single(""),
        PluginExecutionBackendCapabilitiesRef(workspaceDiscovery = "register"), PluginExecutionBackendHandlersRef(fs = "fs", exec = "exec"), runtime, "1.0.0")
    private val adapter = PluginExecutionBackendAdapter(definition, original, mockk(), Provider { gateway }, {})
    private val publication = backends.publish(adapter, Any()) {}
    private val service = PluginWorkspaceHostService(backends, workspaces, Provider { gateway })
    private fun params(text: String) = Json.parseToJsonElement(text) as JsonObject
    private val items = params("""{"backendId":"sample.plugin:remote","workspaces":[{"id":"one","name":"One","path":"/logical/one","capabilities":{"git":false}}]}""")
    private fun context(capture: PluginCapture = original, source: Any = "same-source") = mockk<PluginInvocationContext>(relaxed = true) {
        every { this@mockk.capture } returns capture
        every { sourceIdentity } returns source
        every { changes } returns emptyFlow()
    }

    @Test fun ownedRegistrationUsesNativeAuthorizationAndPreservesCapabilities() = runBlocking<Unit> {
        val context = context()
        service.call(context, "workspaces.set", items)
        assertFalse(workspaces.workspacesFor(adapter.id).single().canGit)
        coVerify(exactly = 1) { gateway.authorize(context, "workspaces.set", items, PluginApprovalOperation.EXECUTE_TOOL, items.toString(), any()) }
    }

    @Test fun oldActivationCannotRegisterIntoTheReplacementPublication() = runBlocking<Unit> {
        val failure = runCatching { service.call(context(capture(0L)), "workspaces.upsert", items) }.exceptionOrNull() as PluginHostException
        assertEquals("FORBIDDEN", failure.code)
        assertTrue(workspaces.workspacesFor(adapter.id).isEmpty())
        coVerify(exactly = 0) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun deniedOrRevokedApprovalCannotPublishOrRunAHandler() = runBlocking<Unit> {
        val context = context()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } throws PluginHostException("USER_REJECTED", "rejected")
        assertTrue(runCatching { service.call(context, "workspaces.set", items) }.exceptionOrNull() is PluginHostException)
        assertTrue(workspaces.workspacesFor(adapter.id).isEmpty())
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } coAnswers { backends.revoke(publication); Unit }
        assertTrue(runCatching { service.call(context, "workspaces.set", items) }.exceptionOrNull() is CancellationException)
        assertTrue(backends.backends.value.isEmpty())
    }

    @Test fun deniedAndMalformedRequestsFromAnotherSourcePreserveTheExistingLeaseAndProjection() = runBlocking<Unit> {
        val lease = workspaces.open(publication, "original") {}
        val previous = adapter.parseWorkspaces(items["workspaces"])
        workspaces.set(lease, previous)
        val snapshot = workspaces.workspacesByBackend.value
        val other = context(source = "other")
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } throws PluginHostException("USER_REJECTED", "rejected")
        assertTrue(runCatching { service.call(other, "workspaces.set", items) }.exceptionOrNull() is PluginHostException)
        assertSame(snapshot, workspaces.workspacesByBackend.value)
        lease.checkCurrent()
        val malformed = params("""{"backendId":"sample.plugin:remote","workspaces":[{"name":"Missing identity"}]}""")
        assertTrue(runCatching { service.call(other, "workspaces.set", malformed) }.exceptionOrNull() is PluginHostException)
        assertSame(snapshot, workspaces.workspacesByBackend.value)
        workspaces.upsert(lease, previous.map { it.copy(name = "Still owned") })
        assertEquals("Still owned", workspaces.workspacesByBackend.value[adapter.id]?.single()?.name)
        coVerify(exactly = 1) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun sourceRevokedDuringApprovalDoesNotReplaceThePreviousRegistration() = runBlocking<Unit> {
        val lease = workspaces.open(publication, "original") {}
        val previous = adapter.parseWorkspaces(items["workspaces"])
        workspaces.set(lease, previous)
        val snapshot = workspaces.workspacesByBackend.value
        val other = context(source = "other")
        var live = true
        every { other.checkCurrent() } answers { if (!live) throw CancellationException("source changed") }
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } coAnswers { live = false }
        assertTrue(runCatching { service.call(other, "workspaces.set", items) }.exceptionOrNull() is CancellationException)
        assertSame(snapshot, workspaces.workspacesByBackend.value)
        workspaces.upsert(lease, previous.map { it.copy(name = "Still owned") })
        assertEquals("Still owned", workspaces.workspacesByBackend.value[adapter.id]?.single()?.name)
    }

    @Test fun aNewerApprovedSourceCannotBeOverwrittenByAnOlderApprovalResult() = runBlocking<Unit> {
        val originalLease = workspaces.open(publication, "original") {}
        workspaces.set(originalLease, adapter.parseWorkspaces(items["workspaces"]))
        val incoming = context(source = "incoming")
        val freshLease = workspaces.open(publication, "fresh") {}
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } coAnswers {
            workspaces.upsert(freshLease, adapter.parseWorkspaces(items["workspaces"]).map { it.copy(name = "Fresh") })
            workspaces.open(publication, "newest") {}.let {
                workspaces.set(it, adapter.parseWorkspaces(items["workspaces"]).map { workspace -> workspace.copy(name = "Newest") })
            }
        }
        assertTrue(runCatching { service.call(incoming, "workspaces.set", items) }.exceptionOrNull() is CancellationException)
        assertEquals("Newest", workspaces.workspacesByBackend.value[adapter.id]?.single()?.name)
    }

    @Test fun successfulApprovalPublishesTheReplacementWithoutAnIntermediateEmptySnapshot() = runBlocking<Unit> {
        val lease = workspaces.open(publication, "original") {}
        workspaces.set(lease, adapter.parseWorkspaces(items["workspaces"]))
        val snapshots = mutableListOf<List<String>>()
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            workspaces.workspacesByBackend.collect { snapshots += it[adapter.id].orEmpty().map { workspace -> workspace.id } }
        }
        try {
            val replacement = params("""{"backendId":"sample.plugin:remote","workspaces":[{"id":"two","name":"Two","path":"/logical/two"}]}""")
            service.call(context(source = "other"), "workspaces.set", replacement)
            assertEquals(listOf(listOf("one"), listOf("two")), snapshots)
            assertThrows(CancellationException::class.java) { lease.checkCurrent() }
        } finally { observer.cancel() }
    }

    @Test fun aliasesAndMalformedCapabilityTypesAreRejectedBeforeApproval() = runBlocking<Unit> {
        val bad = listOf(
            """{"backendId":"sample.plugin:remote","ids":["one"]}""" to "workspaces.remove",
            """{"backendId":"sample.plugin:remote","workspaces":[{"name":"One","path":"/one"}]}""" to "workspaces.set",
            """{"backendId":"sample.plugin:remote","workspaces":[{"id":"one","name":"One","path":"/one","capabilities":{"git":"false"}}]}""" to "workspaces.set"
        )
        for ((raw, method) in bad) assertTrue(runCatching { service.call(context(), method, params(raw)) }.exceptionOrNull() is PluginHostException)
        coVerify(exactly = 0) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
    }
}
