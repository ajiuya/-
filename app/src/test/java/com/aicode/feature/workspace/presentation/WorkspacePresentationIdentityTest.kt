package com.aicode.feature.workspace.presentation

import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePresentationIdentityTest {
    @Test fun sameNameAndPathAcrossPluginBackendsRemainDistinct() {
        val first = Workspace("shared", "/work", WorkspaceType.PLUGIN, ref = WorkspaceRef.plugin("test.first", "backend", "workspace"))
        val second = first.copy(ref = WorkspaceRef.plugin("test.second", "backend", "workspace"))
        assertNotEquals(first.presentationKey, second.presentationKey)
        assertFalse(sameWorkspace(first, second))
        assertTrue(sameWorkspace(first, first.copy(name = "Renamed", available = false)))
    }

    @Test fun nativeProfilesAndSshConnectionsWithTheSameRootCannotShareSelection() {
        val local = Workspace("shared", "/work", ref = WorkspaceRef.nativeLocal("profile-one", "/work"))
        val otherProfile = local.copy(ref = WorkspaceRef.nativeLocal("profile-two", "/work"))
        val ssh = local.copy(type = WorkspaceType.REMOTE, ref = WorkspaceRef.nativeSsh("server", 22, "user", "/work"))
        assertFalse(sameWorkspace(local, otherProfile))
        assertFalse(sameWorkspace(local, ssh))
        assertEquals(3, listOf(local, otherProfile, ssh).map { it.presentationKey }.distinct().size)
    }

    @Test fun missingLegacyReferencesUseCompleteFallbackIdentityWithoutDisappearing() {
        val first = Workspace("shared", "/one/shared")
        val second = Workspace("shared", "/two/shared")
        val backend = first.copy(type = WorkspaceType.PLUGIN, backendId = "test.plugin:backend", instanceId = "instance", id = "remote-id")
        assertEquals(3, listOf(first, second, backend).map { it.presentationKey }.distinct().size)
        assertFalse(sameWorkspace(first, second))
        assertTrue(sameWorkspace(first, first.copy()))
        assertFalse(sameWorkspace(null, first))
    }
}
