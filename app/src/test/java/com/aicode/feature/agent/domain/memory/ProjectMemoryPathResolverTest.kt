package com.aicode.feature.agent.domain.memory

import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectMemoryPathResolverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val resolver = ProjectMemoryPathResolver()
    private fun local(root: File) = ProjectMemoryIdentity("local_proot", projectRoot = root.canonicalPath, profileId = "local")

    @Test fun frozenLocalRootHandlesRelativeWorkspaceAliasAndCanonicalAbsolutePaths() {
        val root = temporary.newFolder("workspace")
        val frozen = resolver.freeze(local(root))
        val expected = File(root, "src/Main.kt").canonicalPath
        assertEquals(expected, frozen("src/Main.kt"))
        assertEquals(expected, frozen("~/workspace/src/Main.kt"))
        assertEquals(expected, frozen("/root/workspace/src/Main.kt"))
        assertEquals(expected, frozen(expected))
        assertNull(frozen("/etc/passwd"))
    }

    @Test fun localSymlinkEscapeAndSiblingPrefixAreRejected() {
        val root = temporary.newFolder("workspace")
        val outside = temporary.newFolder("workspace-other")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val frozen = resolver.freeze(local(root))
        assertNull(frozen("escape/file.txt"))
        assertNull(frozen(File(outside, "file.txt").path))
        assertNull(frozen("../workspace-other/file.txt"))
    }

    @Test fun inRootSymlinkResolvesToTheCanonicalProjectPath() {
        val root = temporary.newFolder("workspace")
        val inside = File(root, "inside").apply { mkdir() }
        Files.createSymbolicLink(File(root, "link").toPath(), inside.toPath())
        assertEquals(File(inside, "file.txt").path, resolver.resolve(local(root), "link/file.txt"))
    }

    @Test fun remotePathsUseLexicalAttributionWithoutClaimingSymlinkIsolation() {
        val remote = ProjectMemoryIdentity("remote_ssh", "fixture.invalid", 22, "alice", "/work/demo")
        val frozen = resolver.freeze(remote)
        assertEquals("/work/demo/src/Main.kt", frozen("src/./Main.kt"))
        assertEquals("/work/demo/src/Main.kt", frozen("~/workspace/src/Main.kt"))
        assertNull(frozen("/work/demo-other/file"))
        assertNull(frozen("../other/file"))
        assertNull(frozen("~other/file"))
    }

    private fun plugin(root: String, pluginId: String = "fixture.first"): ProjectMemoryIdentity {
        val ref = WorkspaceRef.plugin(pluginId, "backend", "workspace")
        return ProjectMemoryIdentity("plugin", projectRoot = root,
            backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
    }

    @Test fun pluginPathsKeepBackendLexicalRootsAndDoNotResolveNativeSymlinks() {
        val root = temporary.newFolder("workspace")
        val outside = temporary.newFolder("outside")
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        val frozen = resolver.freeze(plugin(root.path))
        assertEquals("${root.path}/src/Main.kt", frozen("src/./Main.kt"))
        assertEquals("${root.path}/src/Main.kt", frozen("~/workspace/src/Main.kt"))
        assertEquals("${root.path}/src/Main.kt", frozen("${root.path}/src/Main.kt"))
        assertEquals("${root.path}/link/file.txt", frozen("link/file.txt"))
        assertNull(frozen("/root/workspace/file.txt"))
        assertNull(frozen("${root.path}-other/file.txt"))
        assertNull(frozen("../outside/file.txt"))
        assertNull(frozen("~other/file.txt"))
        assertEquals(frozen("src/Main.kt"), resolver.freeze(plugin(root.path, "fixture.second"))("src/Main.kt"))
    }

    @Test fun pluginRootAndAliasAreNotReboundToTheNativeWorkspaceAlias() {
        val frozen = resolver.freeze(plugin("/root/workspace"))
        assertEquals("/root/workspace/src/Main.kt", frozen("~/workspace/src/Main.kt"))
        assertEquals("/root/workspace/src/Main.kt", frozen("/root/workspace/src/Main.kt"))
        assertNull(frozen("/work/demo/src/Main.kt"))
    }

    @Test fun pluginPathsUseTheExactFrozenExecutionRefAndTargetRoot() {
        val identity = plugin("/work/demo")
        val ref = WorkspaceRef(requireNotNull(identity.backendInstanceId), requireNotNull(identity.workspaceId))
        val backend = mockk<ExecutionBackend> { every { instanceId } returns ref.backendInstanceId }
        var current = true
        val execution = WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "plugin-path", mockk(), null, null,
            workspaceRef = ref, executionBackend = backend, workspacePath = "/work/demo"
        ) { if (!current) throw CancellationException("Plugin source changed") }
        val frozen = execution.useCaptured {
            assertThrows(CancellationException::class.java) { resolver.freeze(identity.copy(workspaceId = "another")) }
            assertThrows(CancellationException::class.java) { resolver.freeze(identity.copy(projectRoot = "/work/other")) }
            resolver.freeze(identity)
        }
        assertEquals("/work/demo/file.txt", frozen("~/workspace/file.txt"))
        current = false
        assertThrows(CancellationException::class.java) { frozen("file.txt") }
    }

    @Test fun malformedPluginIdentitiesCannotUseLocalFileFallback() {
        val identity = plugin("/work/demo")
        listOf(identity.copy(workspaceId = null), identity.copy(backendInstanceId = null),
            identity.copy(mode = "unknown"), identity.copy(mode = "local_proot", profileId = "one"))
            .forEach { invalid ->
                assertThrows(IllegalArgumentException::class.java) { resolver.freeze(invalid) }
            }
    }

    @Test fun invalidPathsAndRootUnderflowAreRejected() {
        val root = temporary.newFolder("workspace")
        val frozen = resolver.freeze(local(root))
        listOf("", "\u0000", "file\nother", "x".repeat(4097), "src\\file").forEach { assertNull(frozen(it)) }
        val ssh = ProjectMemoryIdentity("remote_ssh", "fixture.invalid", 22, "alice", "/work")
        assertNull(resolver.freeze(ssh)("/../../work/file"))
    }
}
