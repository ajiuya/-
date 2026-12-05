package com.aicode.feature.agent.domain.container

import com.aicode.feature.agent.domain.tool.browser.BrowserWorkspaceState
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class ExecutionBackendRegistryTest {
    private fun backend(plugin: String = "sample.plugin", local: String = "remote") = NativeExecutionBackend(
        "$plugin:$local", WorkspaceRef.pluginBackendId(plugin, local), "Remote", BackendCapabilities(), mockk(), mockk(), null)

    @Test fun capturedPublicationChecksWhileAnotherThreadHoldsTheWorkspaceLock() {
        val state = BrowserWorkspaceState()
        val registry = ExecutionBackendRegistry(state)
        var verifications = 0
        val captured = registry.publish(backend(), Any()) { verifications++ }
        val before = verifications
        val check = FutureTask<Unit> { captured.checkCurrent() }
        val reader = Thread(check, "captured-publication-check").apply { isDaemon = true }
        try {
            synchronized(state.lock) {
                reader.start()
                check.get(5, TimeUnit.SECONDS)
            }
        } finally {
            reader.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("Publication reader did not exit", reader.isAlive)
        }
        assertEquals(before + 1, verifications)
    }

    @Test fun sameObjectReplacementDuringVerificationRejectsTheCapturedPublication() {
        val registry = ExecutionBackendRegistry()
        val backend = backend()
        val owner = Any()
        var replace = false
        lateinit var replacement: ExecutionBackendRegistry.Publication
        val captured = registry.publish(backend, owner) {
            if (replace) replacement = registry.publish(backend, owner) {}
        }

        replace = true
        assertThrows(CancellationException::class.java) { captured.checkCurrent() }
        assertSame(replacement, registry.publication(backend.id))
    }

    @Test fun revocationDuringVerificationRejectsTheCapturedPublication() {
        val registry = ExecutionBackendRegistry()
        lateinit var captured: ExecutionBackendRegistry.Publication
        var revoke = false
        captured = registry.publish(backend(), Any()) {
            if (revoke) assertTrue(registry.revoke(captured))
        }

        revoke = true
        assertThrows(CancellationException::class.java) { captured.checkCurrent() }
        assertNull(registry.publication(captured.backend.id))
    }

    @Test fun unrelatedPublicationChangeDuringVerificationKeepsTheCaptureCurrent() {
        val registry = ExecutionBackendRegistry()
        val other = backend(local = "other")
        val original = registry.publish(other, Any()) {}
        var replaceOther = false
        val captured = registry.publish(backend(), Any()) {
            if (replaceOther) registry.publish(other, Any()) {}
        }

        replaceOther = true
        captured.checkCurrent()
        replaceOther = false
        assertThrows(CancellationException::class.java) { original.checkCurrent() }
        assertSame(other, registry.find(other.id))
        assertSame(captured, registry.publication(captured.backend.id))
    }

    @Test fun missingSelectionAndUnknownBackendNeverFallBackToNative() {
        val registry = ExecutionBackendRegistry()
        assertNull(registry.activeBackend.value)
        assertFalse(registry.setActiveBackend("missing"))
        assertThrows(IllegalStateException::class.java) { registry.currentBackend() }
        val backend = backend()
        registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        assertFalse(registry.setActiveBackend("missing"))
        assertSame(backend, registry.currentBackend())
    }

    @Test fun oldPublicationAndOwnerCannotRevokeAReplacementWithTheSameStableIdentity() {
        val registry = ExecutionBackendRegistry()
        val oldOwner = Any()
        val first = registry.publish(backend(), oldOwner) {}
        registry.setActiveBackend(first.backend.id)
        val replacement = registry.publish(backend(), Any()) {}
        assertThrows(CancellationException::class.java) { first.checkCurrent() }
        assertFalse(registry.revoke(first))
        registry.revokeOwner(oldOwner)
        assertSame(replacement.backend, registry.currentBackend())
        assertTrue(registry.revoke(replacement))
        assertNull(registry.activeBackend.value)
        assertEquals(first.backend.id, registry.activeBackendId.value)
        assertNull(registry.find(first.backend.id))
        assertThrows(IllegalStateException::class.java) { registry.currentBackend() }
    }

    @Test fun selectionRoundTripsAdvanceRevisionAndRevokedChecksCannotBeRevived() {
        val registry = ExecutionBackendRegistry()
        val a = registry.publish(backend(), Any()) {}
        val b = registry.publish(backend(local = "another"), Any()) {}
        registry.setActiveBackend(a.backend.id)
        val revision = registry.selectionRevision
        registry.setActiveBackend(b.backend.id)
        registry.setActiveBackend(a.backend.id)
        assertTrue(registry.selectionRevision > revision)
        registry.revoke(a)
        registry.publish(backend(), Any()) {}
        assertThrows(CancellationException::class.java) { a.checkCurrent() }
    }

    @Test fun restoredUnknownSelectionRemainsUnavailableUntilItsExactDefinitionIsPublished() {
        val registry = ExecutionBackendRegistry()
        registry.restoreSelection("sample.plugin:remote")
        val selectedRevision = registry.selectionRevision
        registry.publish(backend(local = "another"), Any()) {}
        assertEquals("sample.plugin:remote", registry.activeBackendId.value)
        assertNull(registry.activeBackend.value)
        assertThrows(IllegalStateException::class.java) { registry.currentBackend() }
        val exact = registry.publish(backend(), Any()) {}
        assertSame(exact.backend, registry.currentBackend())
        assertTrue(registry.selectionRevision > selectedRevision)
        registry.restoreSelection(null)
        assertNull(registry.activeBackendId.value)
        assertNull(registry.activeBackend.value)
    }

    @Test fun republishingTheSameSelectedObjectAdvancesItsPublicationAndSelectionExactlyOnce() {
        val registry = ExecutionBackendRegistry()
        val backend = backend()
        val first = registry.publish(backend, Any()) {}
        registry.setActiveBackend(backend.id)
        val selectedRevision = registry.selectionRevision
        val publicationRevision = registry.publicationRevisions.value
        val fresh = registry.publish(backend, Any()) {}
        assertThrows(CancellationException::class.java) { first.checkCurrent() }
        fresh.checkCurrent()
        assertSame(fresh, registry.publication(backend.id))
        assertSame(backend, registry.currentBackend())
        assertEquals(backend.id, registry.activeBackendId.value)
        assertEquals(selectedRevision + 1, registry.selectionRevision)
        assertEquals(publicationRevision + 1, registry.publicationRevisions.value)
        assertTrue(registry.setActiveBackend(backend.id))
        registry.restoreSelection(backend.id)
        assertEquals(selectedRevision + 1, registry.selectionRevision)
        assertEquals(publicationRevision + 1, registry.publicationRevisions.value)
    }

    @Test fun unselectedPublicationChangesNeverAdvanceSelectionAndNoopRevocationsDoNotEmit() {
        val registry = ExecutionBackendRegistry()
        val selected = registry.publish(backend(), Any()) {}
        registry.restoreSelection(selected.backend.id)
        val selectedRevision = registry.selectionRevision
        val publicationRevision = registry.publicationRevisions.value
        val owner = Any()
        val other = registry.publish(backend(local = "other"), owner) {}
        assertEquals(selectedRevision, registry.selectionRevision)
        assertEquals(publicationRevision + 1, registry.publicationRevisions.value)
        val fresh = registry.publish(other.backend, owner) {}
        assertEquals(selectedRevision, registry.selectionRevision)
        assertEquals(publicationRevision + 2, registry.publicationRevisions.value)
        assertFalse(registry.revoke(other))
        assertEquals(publicationRevision + 2, registry.publicationRevisions.value)
        assertTrue(registry.revoke(fresh))
        assertEquals(publicationRevision + 3, registry.publicationRevisions.value)
        registry.revokeOwner(owner)
        assertEquals(publicationRevision + 3, registry.publicationRevisions.value)
        registry.publish(backend(local = "other"), owner) {}
        registry.publish(backend(local = "third"), owner) {}
        registry.revokeOwner(owner)
        assertEquals(publicationRevision + 6, registry.publicationRevisions.value)
        assertEquals(selectedRevision, registry.selectionRevision)
        assertSame(selected.backend, registry.currentBackend())
    }

    @Test fun foreignNamespaceAndInvalidSourceCannotPublish() {
        val registry = ExecutionBackendRegistry()
        val forged = NativeExecutionBackend("builtin:local-proot", WorkspaceRef.pluginBackendId("sample.plugin", "remote"), "Spoof",
            BackendCapabilities(), mockk(), mockk(), null)
        assertThrows(IllegalArgumentException::class.java) { registry.publish(forged, Any()) {} }
        assertThrows(CancellationException::class.java) { registry.publish(backend(), Any()) { throw CancellationException("revoked") } }
        assertTrue(registry.backends.value.isEmpty())
    }
}
