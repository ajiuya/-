package com.aicode.feature.terminal.domain

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class DelegatingPluginTerminalSessionProviderTest {
    private class Backend : TerminalSessionProvider {
        val events = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 8)
        override val tabFinishedEvents: SharedFlow<TabFinishedEvent> = events
        val pending = ArrayList<TabFinishedEvent>()
        val acknowledged = ArrayList<TabFinishedEvent>()
        val tabs = LinkedHashMap<String, TabInfo>()
        val writes = AtomicInteger()
        override suspend fun startBackgroundCommand(command: String, title: String?, notify: Boolean, sourceSessionId: String?): String {
            tabs["same-raw-id"] = TabInfo("same-raw-id", title ?: "task", true, true, command)
            return "same-raw-id"
        }
        override suspend fun startOwnedBackgroundCommand(command: String, title: String?, notify: Boolean, owner: RuntimeOwner): String {
            startBackgroundCommand(command, title, notify, owner.scopeId)
            tabs["same-raw-id"] = tabs.getValue("same-raw-id").copy(runtimeOwner = owner)
            return "same-raw-id"
        }
        override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean { writes.incrementAndGet(); return tabs[id] != null }
        override fun writeToTab(id: String, text: String): Boolean = sendInput(id, text, false)
        override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean = sendInput(id, "bytes", false)
        override fun getTabOutput(id: String): String? = tabs[id]?.let { "output" }
        override fun listTabs(): List<TabInfo> = tabs.values.toList()
        override fun closeTab(id: String): Boolean = tabs.remove(id) != null
        override fun pendingFinishedEvents(): List<TabFinishedEvent> = pending.toList()
        override fun acknowledgeFinishedEvent(event: TabFinishedEvent) { acknowledged += event; pending.remove(event) }
    }

    private fun execution(provider: TerminalSessionProvider, plugin: String, current: () -> Unit = {}): WorkspaceExecutionContext {
        val ref = WorkspaceRef.plugin(plugin, "cloud", "work")
        val backend = NativeExecutionBackend("$plugin:cloud", ref.backendInstanceId, plugin, BackendCapabilities(terminal = true), mockk(), mockk(), provider)
        return WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, ref.stableKey, backend.fileAccess, null, null,
            workspaceRef = ref, executionBackend = backend, workspacePath = "/work", checkSource = current)
    }

    private fun delegate(): DelegatingTerminalSessionProvider {
        val local = mockk<TerminalSessionManager> {
            every { tabFinishedEvents } returns MutableSharedFlow()
            every { listAllOwnedTabs(any()) } returns emptyList()
            every { pendingFinishedEvents() } returns emptyList()
        }
        val remote = mockk<RemoteTerminalSessionManager> {
            every { tabFinishedEvents } returns MutableSharedFlow()
            every { listAllOwnedTabs(any()) } returns emptyList()
            every { pendingFinishedEvents() } returns emptyList()
        }
        return DelegatingTerminalSessionProvider(ExecutionModeHolder(), local, remote)
    }

    @Test fun sameRawIdsAreBoundToExactCapturedBackendAndCannotBeSentToTheNewOne() = runBlocking {
        val delegate = delegate()
        val first = Backend()
        val second = Backend()
        val a = execution(first, "backend.alpha")
        val b = execution(second, "backend.beta")
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat")
        val idA = withContext(a) { delegate.startOwnedBackgroundCommand("a", null, true, owner) }
        val idB = withContext(b) { delegate.startOwnedBackgroundCommand("b", null, true, owner) }
        assertNotEquals(idA, idB)
        assertTrue(runCatching { withContext(b) { delegate.sendOwnedInput(idA, owner, "wrong", true) } }.exceptionOrNull() is CancellationException)
        assertEquals(0, first.writes.get())
        assertEquals(0, second.writes.get())
        withContext(a) { assertTrue(delegate.sendOwnedInput(idA, owner, "right", true)) }
        assertEquals(1, first.writes.get())
        assertEquals(0, second.writes.get())
        assertEquals(setOf(idA, idB), delegate.listAllOwnedTabs(owner).map { it.id }.toSet())
    }

    @Test fun pendingUnknownCompletionKeepsOldResourceAndAcknowledgesOnlyItsProvider() = runBlocking {
        val delegate = delegate()
        val first = Backend()
        val second = Backend()
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat")
        val a = execution(first, "backend.alpha")
        val b = execution(second, "backend.beta")
        val idA = withContext(a) { delegate.startOwnedBackgroundCommand("a", null, true, owner) }
        val idB = withContext(b) { delegate.startOwnedBackgroundCommand("b", null, true, owner) }
        val old = TabFinishedEvent("same-raw-id", "a", "a", -1, owner.scopeId, exitKnown = false)
        first.pending += old
        val exposed = delegate.pendingFinishedEvents().single()
        assertEquals(idA, exposed.tabId)
        assertNotEquals(idB, exposed.tabId)
        assertFalse(exposed.exitKnown)
        assertEquals(-1, exposed.exitCode)
        assertEquals(exposed.deliveryId, delegate.pendingFinishedEvents().single().deliveryId)
        delegate.acknowledgeFinishedEvent(exposed)
        assertEquals(listOf(old), first.acknowledged)
        assertTrue(second.acknowledged.isEmpty())
        assertTrue(delegate.pendingFinishedEvents().isEmpty())
    }

    @Test fun revokedCaptureCannotWriteAndAllOwnedTabsRetainUnknownSnapshot() = runBlocking {
        val delegate = delegate()
        val backend = Backend()
        var current = true
        val execution = execution(backend, "backend.alpha") { if (!current) throw CancellationException("Backend revoked") }
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat")
        val id = withContext(execution) { delegate.startOwnedBackgroundCommand("run", null, true, owner) }
        withContext(execution) { assertEquals(id, delegate.listOwnedTabs(owner).single().id) }
        current = false
        assertTrue(runCatching { withContext(execution) { delegate.sendOwnedInput(id, owner, "must not send", true) } }.exceptionOrNull() is CancellationException)
        assertEquals(0, backend.writes.get())
        val retained = delegate.listAllOwnedTabs(owner).single()
        assertEquals(id, retained.id)
        assertFalse(retained.exitKnown)
        assertEquals("UNKNOWN", retained.taskStatus)
    }

    @Test fun missingTerminalCapabilityNeverCallsANativeBackend() = runBlocking {
        val delegate = delegate()
        val ref = WorkspaceRef.plugin("backend.alpha", "files", "work")
        val backend = NativeExecutionBackend("backend.alpha:files", ref.backendInstanceId, "Files", BackendCapabilities(terminal = false), mockk(), mockk(), null)
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "files", backend.fileAccess, null, null,
            workspaceRef = ref, executionBackend = backend) {}
        assertTrue(runCatching { withContext(execution) { delegate.startBackgroundCommand("no", null, false, null) } }.exceptionOrNull() is UnsupportedOperationException)
    }
}
