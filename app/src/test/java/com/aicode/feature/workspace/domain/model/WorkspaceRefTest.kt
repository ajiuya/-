package com.aicode.feature.workspace.domain.model

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WorkspaceRefTest {
    @Test fun nativeEndpointsAndProfilesAreSeparatedWithoutChangingRoots() {
        val local = WorkspaceRef.nativeLocal("alpine", "/work/one/../project/")
        assertEquals("/work/project", local.workspaceId)
        assertEquals(WorkspaceRef.BackendKind.NATIVE_LOCAL, local.backendKind)
        assertEquals("alpine", local.profileId)
        assertNotEquals(local, WorkspaceRef.nativeLocal("debian", "/work/project"))
        val ssh = WorkspaceRef.nativeSsh("HOST.example", 22, "alice", "/work/project")
        assertEquals(ssh, WorkspaceRef.nativeSsh("host.example", 22, "alice", "/work/project/"))
        assertNotEquals(ssh, WorkspaceRef.nativeSsh("host.example", 22, "bob", "/work/project"))
        assertNotEquals(ssh, WorkspaceRef.nativeSsh("host.example", 2222, "alice", "/work/project"))
        assertNotEquals(ssh, local)
    }

    @Test fun pluginReferencesPreserveOpaqueWorkspaceIdsAndDecodeOwners() {
        val ref = WorkspaceRef.plugin("sample.plugin", "remote", "space:with:/separators")
        assertEquals(WorkspaceRef.BackendKind.PLUGIN, ref.backendKind)
        assertEquals("sample.plugin", ref.pluginId)
        assertEquals("remote", ref.backendLocalId)
        assertEquals("space:with:/separators", ref.workspaceId)
        assertEquals(ref, Json.decodeFromString(WorkspaceRef.serializer(), Json.encodeToString(WorkspaceRef.serializer(), ref)))
        assertNotEquals(ref, WorkspaceRef.plugin("sample.plugin", "other", ref.workspaceId))
        assertNotEquals(ref.stableKey, WorkspaceRef.plugin("another.plugin", "remote", ref.workspaceId).stableKey)
    }

    @Test fun malformedKindsLengthFieldsCredentialsAndNonCanonicalPortsAreRejected() {
        for (id in listOf("builtin:local-proot", "v2:PLUGIN:1:a1:b", "v1:PLUGIN:1:a1:b", "v1:NATIVE_LOCAL:01:a", "v1:NATIVE_LOCAL:9:a", "v1:NATIVE_SSH:4:host3:0224:user")) {
            assertThrows(IllegalArgumentException::class.java) { WorkspaceRef(id, "/work") }
        }
        assertThrows(IllegalArgumentException::class.java) { WorkspaceRef.nativeSsh("user@host", 22, "alice", "/work") }
        assertThrows(IllegalArgumentException::class.java) { WorkspaceRef.nativeSsh("host", 22, "alice:secret", "/work") }
        assertThrows(IllegalArgumentException::class.java) { WorkspaceRef.nativeLocal("local", "/../other") }
        assertThrows(IllegalArgumentException::class.java) { WorkspaceRef.plugin("sample.plugin", "remote", "bad\nvalue") }
    }

    @Test fun nativeWorkspaceDefaultsDoNotInventPersistenceIdentity() {
        val workspace = Workspace("same", "/work")
        assertNull(workspace.ref)
        assertNull(workspace.backendId)
        assertNull(workspace.instanceId)
        assertEquals(WorkspaceType.INTERNAL, workspace.type)
        assertTrue(workspace.canGit)
    }
}
