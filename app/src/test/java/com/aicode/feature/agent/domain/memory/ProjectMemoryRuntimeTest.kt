package com.aicode.feature.agent.domain.memory

import com.aicode.feature.workspace.domain.model.WorkspaceRef
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ProjectMemoryRuntimeTest {
    @Test fun nativeIdentityDefaultsPreserveThePreviousJsonAndWorkspacePartition() {
        val json = Json { encodeDefaults = true }
        val localText = """{"mode":"local_proot","host":"","port":0,"username":"","projectRoot":"/work/demo","profileId":"one"}"""
        val sshText = """{"mode":"remote_ssh","host":"fixture.invalid","port":22,"username":"alice","projectRoot":"/work/demo","profileId":""}"""
        val local = ProjectMemoryIdentity("local_proot", projectRoot = "/work/demo", profileId = "one")
        val ssh = ProjectMemoryIdentity("remote_ssh", "fixture.invalid", 22, "alice", "/work/demo")
        for ((identity, oldText) in listOf(local to localText, ssh to sshText)) {
            val decoded = json.decodeFromString<ProjectMemoryIdentity>(oldText)
            assertEquals(identity, decoded)
            assertNull(decoded.backendInstanceId)
            assertNull(decoded.workspaceId)
            assertEquals(identity, ProjectMemoryIdentityResolver.normalize(decoded))
            val encoded = json.encodeToString(identity)
            assertEquals(oldText, encoded)
            fun partition(text: String): String = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(partition(oldText), partition(encoded))
        }
    }

    @Test fun pluginIdentityPersistsOnlyItsStableBackendAndWorkspaceReference() {
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        val identity = ProjectMemoryIdentity("plugin", projectRoot = "/work/demo",
            backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(identity)
        assertEquals(identity, json.decodeFromString<ProjectMemoryIdentity>(encoded))
        assertTrue(encoded.contains("\"backendInstanceId\""))
        assertTrue(encoded.contains("\"workspaceId\""))
        assertFalse(encoded.contains("generation"))
        assertFalse(encoded.contains("activationEpoch"))
        assertFalse(encoded.contains("contentHash"))
    }

    @Test fun explicitNullTurnOverrideIsDifferentFromNoSelection() {
        val turnOverride = ProjectMemoryTurnOverride("session", "turn")
        assertNull(turnOverride.get())
        turnOverride.bind(null) { }
        assertNotNull(turnOverride.get())
        assertNull(turnOverride.get()!!.projectId)
        assertSame(turnOverride, turnOverride.forTurn("session", "turn"))
        assertNull(turnOverride.forTurn("session", "next").get())
        assertNull(turnOverride.forTurn("other", "turn").get())
    }

    @Test fun failedPersistenceDoesNotPublishATurnOverride() {
        val turnOverride = ProjectMemoryTurnOverride("session", "turn")
        assertThrows(IllegalStateException::class.java) { turnOverride.bind("project") { error("conflict") } }
        assertNull(turnOverride.get())
    }

    @Test fun invocationBindingsStaySessionOwnedAndReleaseDoesNotAffectOtherSessions() {
        val bindings = ProjectMemoryRuntimeBindings()
        val first = ProjectMemoryIdentity("local_proot", projectRoot = "/work/one", profileId = "one")
        val second = first.copy(projectRoot = "/work/two")
        bindings.remember("one", first, "first context", "first-project")
        bindings.remember("two", second, "second context", "second-project")
        bindings.release("one")
        assertNull(bindings.get("one"))
        assertEquals(second, bindings.get("two")!!.identity)
        assertEquals("second context", bindings.get("two")!!.context)
    }
}
