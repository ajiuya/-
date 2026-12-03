package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.MessageDigest
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectAicodeRootTest {
    @get:Rule val temporary = TemporaryFolder()
    private val holder = ExecutionModeHolder()
    private val selections = MutableStateFlow(WorkspaceRepository.Selection(null))
    private val workspaces = mockk<WorkspaceRepository> { every { selection } returns selections }
    private val remote = mockk<RemoteSshConnection>()
    private val registry = ExecutionBackendRegistry()

    private fun roots(aicode: File) = ProjectAicodeRoot(
        workspaces, holder, mockk<ContainerInstaller> { every { aicodeDir } returns aicode }, remote, Provider { registry }
    )

    private fun publish(ref: WorkspaceRef, checkCurrent: () -> Unit = {}): ExecutionBackendRegistry.Publication {
        val backend = mockk<ExecutionBackend> {
            every { id } returns "${ref.pluginId}:${ref.backendLocalId}"
            every { instanceId } returns ref.backendInstanceId
        }
        return registry.publish(backend, Any(), checkCurrent).also { registry.setActiveBackend(backend.id) }
    }

    private fun select(ref: WorkspaceRef, path: String = "/work/demo") {
        selections.value = WorkspaceRepository.Selection(Workspace("Demo", path, WorkspaceType.PLUGIN, ref = ref))
    }

    @Test fun nativeConfigurationDirectoriesAndSshKeysKeepTheirPreviousSemantics() {
        val aicode = temporary.newFolder("aicode")
        val root = roots(aicode)
        assertNull(root.workspaceRefForPath("/work/./demo/"))
        assertEquals(File("/work/./demo/", ".aicode"), root.forPath("/work/./demo/"))
        holder.setMode(ExecutionMode.REMOTE_SSH)
        val config = mockk<RemoteConnectionConfig> {
            every { host } returns "192.0.2.10"
            every { port } returns 2222
        }
        every { remote.config } returns config
        val path = "/home/test/demo/"
        val hash = BigInteger(1, MessageDigest.getInstance("MD5")
            .digest("192.0.2.10:2222:$path".toByteArray(Charsets.UTF_8)))
            .toString(16).padStart(32, '0').take(8)
        assertEquals("demo-$hash", root.projectKey(path))
        assertEquals(File(aicode, "projects/demo-$hash"), root.forPath(path))
    }

    @Test fun pluginKeysIncludeStableProviderWorkspaceAndNormalizedTargetRoot() {
        val root = roots(temporary.newFolder("aicode"))
        val first = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        val key = root.pluginProjectKey(first, "/work/./demo/")
        assertTrue(Regex("plugin-[0-9a-f]{64}").matches(key))
        assertEquals(key, root.pluginProjectKey(first, "/work/demo"))
        assertNotEquals(key, root.pluginProjectKey(first.copy(workspaceId = "another"), "/work/demo"))
        assertNotEquals(key, root.pluginProjectKey(WorkspaceRef.plugin("fixture.second", "backend", "workspace"), "/work/demo"))
        assertNotEquals(key, root.pluginProjectKey(first, "/work/demo-other"))
        assertThrows(IllegalArgumentException::class.java) {
            root.pluginProjectKey(WorkspaceRef.nativeLocal("one", "/work/demo"), "/work/demo")
        }
        verify(exactly = 0) { remote.config }
    }

    @Test fun pluginConfigurationCaptureRejectsPublicationAndActivationChanges() {
        val root = roots(temporary.newFolder("aicode"))
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        var active = true
        publish(ref) { if (!active) throw CancellationException("Disabled") }
        select(ref)
        val first = root.capturePluginSource("/work/demo", ref)
        active = false
        assertThrows(CancellationException::class.java) { first() }
        active = true
        val beforeReplacement = root.capturePluginSource("/work/demo", ref)
        publish(ref)
        assertThrows(CancellationException::class.java) { beforeReplacement() }
        assertEquals(ref, root.workspaceRefForPath("/work/demo"))
    }

    @Test fun pluginConfigurationRefusesMissingHalfSelectedAndMismatchedTargets() {
        val root = roots(temporary.newFolder("aicode"))
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(ref)
        assertThrows(IllegalArgumentException::class.java) { root.forPath("/work/demo") }
        selections.value = WorkspaceRepository.Selection(Workspace("Demo", "/work/demo", ref = ref))
        assertThrows(IllegalArgumentException::class.java) { root.forPath("/work/demo") }
        selections.value = WorkspaceRepository.Selection(Workspace("Demo", "/work/demo", WorkspaceType.PLUGIN))
        assertThrows(IllegalArgumentException::class.java) { root.forPath("/work/demo") }
        select(ref)
        assertThrows(CancellationException::class.java) { root.forPath("/other/demo") }
        val key = root.projectKey("/work/demo")
        publish(ref)
        assertEquals(key, root.projectKey("/work/demo"))
    }

    @Test fun pluginConfigurationUsesTheTrustedAppAliasAndRejectsLinksBelowIt() {
        val app = temporary.newFolder("app")
        val aicode = File(app, "aicode").apply { mkdir() }
        val alias = File(temporary.root, "app-alias")
        Files.createSymbolicLink(alias.toPath(), app.toPath())
        val root = roots(File(alias, "aicode"))
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(ref)
        select(ref)
        val key = root.pluginProjectKey(ref, "/work/demo")
        assertEquals(File(aicode, "projects/$key"), root.forPath("/work/demo"))
        val outside = temporary.newFolder("outside")
        Files.createSymbolicLink(File(aicode, "projects").toPath(), outside.toPath())
        assertThrows(java.io.IOException::class.java) { root.forPath("/work/demo") }
        assertFalse(File(outside, key).exists())
    }
}
