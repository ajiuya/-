package com.aicode.feature.agent.domain.memory

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ProjectAicodeRoot
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectMemorySourceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val holder = ExecutionModeHolder()
    private val remote = mockk<RemoteSshConnection>()
    private val registry = ExecutionBackendRegistry()
    private val selections = MutableStateFlow(WorkspaceRepository.Selection(null))
    private val workspaces = mockk<WorkspaceRepository> { every { selection } returns selections }

    private fun publish(ref: WorkspaceRef, checkCurrent: () -> Unit = {}): ExecutionBackendRegistry.Publication {
        val backend = mockk<ExecutionBackend> {
            every { id } returns "${ref.pluginId}:${ref.backendLocalId}"
            every { instanceId } returns ref.backendInstanceId
        }
        return registry.publish(backend, Any(), checkCurrent).also { registry.setActiveBackend(backend.id) }
    }

    private fun select(ref: WorkspaceRef, path: String) {
        selections.value = WorkspaceRepository.Selection(Workspace("Demo", path, WorkspaceType.PLUGIN, ref = ref))
    }

    private fun roots(installer: ContainerInstaller) =
        ProjectAicodeRoot(workspaces, holder, installer, remote, Provider { registry })

    private fun installer(aicode: File) = mockk<ContainerInstaller> { every { aicodeDir } returns aicode }

    @Test fun pluginMemoryUsesPrivateStableNamespacesForTwoProvidersAtTheSameHostPath() {
        val aicode = temporary.newFolder("aicode")
        val nativePath = temporary.newFolder("native-project")
        val installer = installer(aicode)
        val roots = roots(installer)
        val firstRef = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(firstRef)
        select(firstRef, nativePath.path)
        val first = ProjectMemorySource(nativePath.path, holder, installer, roots)
        assertTrue(first.saveMemory("entry", "", "first provider"))
        val firstKey = roots.pluginProjectKey(firstRef, nativePath.path)
        assertEquals(File(aicode, "memory/projects/$firstKey"), first.rootDirectory)
        assertEquals(File(aicode, "projects/$firstKey"), roots.forPath(nativePath.path))
        val secondRef = WorkspaceRef.plugin("fixture.second", "backend", "workspace")
        publish(secondRef)
        select(secondRef, nativePath.path)
        val second = ProjectMemorySource(nativePath.path, holder, installer, roots)
        assertTrue(second.saveMemory("entry", "", "second provider"))
        assertNotEquals(first.rootDirectory, second.rootDirectory)
        assertEquals("second provider", second.loadContent("entry"))
        assertEquals("first provider", MemoryFileStore(first.rootDirectory, MemoryScope.PROJECT).loadContent("entry"))
        assertFalse(File(nativePath, ".aicode").exists())
        verify(exactly = 0) { remote.config }
    }

    @Test fun oldPluginSourceRejectsEveryStoreOperationAfterSelectionRoundTrip() {
        val aicode = temporary.newFolder("aicode")
        val installer = installer(aicode)
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(ref)
        select(ref, "/work/demo")
        val source = ProjectMemorySource("/work/demo", holder, installer, roots(installer))
        assertTrue(source.saveMemory("entry", "", "old body"))
        val bytes = File(source.rootDirectory, "entry.md").readBytes()
        select(ref.copy(workspaceId = "second"), "/work/demo")
        select(ref, "/work/demo")
        val operations: List<() -> Any?> = listOf(
            { source.listMemories() }, { source.loadContent("entry") },
            { source.saveMemory("entry", "", "changed") }, { source.editMemory("entry", emptyList()) },
            { source.deleteMemory("entry") }
        )
        operations.forEach { operation -> assertThrows(CancellationException::class.java) { operation() } }
        assertArrayEquals(bytes, File(source.rootDirectory, "entry.md").readBytes())
    }

    @Test fun oldPluginManagementTargetRejectsSelectionAndPublicationChanges() {
        val aicode = temporary.newFolder("aicode")
        val installer = installer(aicode)
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(ref)
        select(ref, "/work/demo")
        val repository = MemoryRepository(GlobalMemorySource(installer), holder, installer, roots(installer))
        val target = repository.captureStorageTarget("/work/demo")
        assertTrue(repository.createOnly(target, MemoryScope.PROJECT, "entry", "", "old body") is MemoryManagementResult.Success)
        val listed = repository.listEntries(target)
        check(listed is MemoryManagementResult.Success)
        val entry = listed.value.single()
        val original = File(requireNotNull(target.projectRoot), "entry.md").readBytes()
        select(ref.copy(workspaceId = "second"), "/work/demo")
        select(ref, "/work/demo")
        val operations: List<() -> Any?> = listOf(
            { repository.listEntries(target) }, { repository.readEntry(target, entry) },
            { repository.createOnly(target, MemoryScope.PROJECT, "new", "", "new body") },
            { repository.deleteEntry(target, entry) }
        )
        operations.forEach { operation -> assertThrows(CancellationException::class.java) { operation() } }
        val beforeReplacement = repository.captureStorageTarget("/work/demo")
        publish(ref)
        assertThrows(CancellationException::class.java) { repository.listEntries(beforeReplacement) }
        assertThrows(CancellationException::class.java) { repository.deleteEntry(beforeReplacement, entry) }
        assertArrayEquals(original, File(requireNotNull(target.projectRoot), "entry.md").readBytes())
        assertTrue(repository.listEntries(repository.captureStorageTarget("/work/demo")) is MemoryManagementResult.Success)
    }

    @Test fun pluginManagementChecksTheFrozenSourceAgainAfterIo() {
        val root = temporary.newFolder("memories")
        val installer = installer(temporary.newFolder("aicode"))
        val repository = MemoryRepository(GlobalMemorySource(installer), holder, installer, roots(installer))
        var checks = 0
        val target = MemoryStorageTarget(root, null) {
            checks++
            if (checks == 2) throw CancellationException("Source changed during read")
        }
        assertThrows(CancellationException::class.java) { repository.listEntries(target) }
        assertEquals(2, checks)
    }

    @Test fun frozenPluginExecutionUsesItsOwnRefAndRootWithoutReadingMutableSelection() {
        val aicode = temporary.newFolder("aicode")
        val installer = installer(aicode)
        val roots = roots(installer)
        val frozenRef = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        val backend = publish(frozenRef).backend
        val selectedRef = WorkspaceRef.plugin("fixture.second", "backend", "workspace")
        select(selectedRef, "/work/other")
        var current = true
        val execution = WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "plugin-capture", mockk(), null, null,
            workspaceRef = frozenRef, executionBackend = backend, workspacePath = "/work/demo"
        ) { if (!current) throw CancellationException("Frozen plugin changed") }
        val source = execution.useCaptured {
            assertEquals(frozenRef, roots.workspaceRefForPath("/work/./demo/"))
            assertEquals(roots.forPath("/work/demo"), roots.current())
            assertThrows(CancellationException::class.java) { roots.forPath("/work/other") }
            ProjectMemorySource("/work/demo", holder, installer, roots)
        }
        assertTrue(source.saveMemory("entry", "", "frozen body"))
        current = false
        assertThrows(CancellationException::class.java) { source.saveMemory("entry", "", "changed body") }
        verify(exactly = 0) { workspaces.selection }
        verify(exactly = 0) { remote.config }
    }

    @Test fun invalidPluginSelectionCannotWriteTheNativePathAndPrivateSymlinksAreRejected() {
        val aicode = temporary.newFolder("aicode")
        val nativePath = temporary.newFolder("native-project")
        val outside = temporary.newFolder("outside")
        val installer = installer(aicode)
        val roots = roots(installer)
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        publish(ref)
        selections.value = WorkspaceRepository.Selection(Workspace("Demo", nativePath.path, WorkspaceType.PLUGIN))
        assertThrows(IllegalArgumentException::class.java) { ProjectMemorySource(nativePath.path, holder, installer, roots) }
        select(ref, nativePath.path)
        val source = ProjectMemorySource(nativePath.path, holder, installer, roots)
        Files.createSymbolicLink(File(aicode, "memory").toPath(), outside.toPath())
        assertFalse(source.saveMemory("entry", "", "unsafe"))
        assertFalse(File(nativePath, ".aicode").exists())
        assertFalse(File(outside, "projects").exists())
    }
}
