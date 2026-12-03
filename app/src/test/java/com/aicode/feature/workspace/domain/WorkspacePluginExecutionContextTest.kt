package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandEvent
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.DelegatingCommandEngine
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.RemoteSshEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.plugin.runtime.PluginBackendExecutionFactory
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class WorkspacePluginExecutionContextTest {
    private class Fixture(capabilities: BackendCapabilities = BackendCapabilities(terminal = true)) {
        val ref = WorkspaceRef.plugin("sample.plugin", "cloud", "project-a")
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat-a")
        val mode = ExecutionModeHolder().also { it.setMode(ExecutionMode.REMOTE_SSH) }
        val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("project", "/virtual/project", WorkspaceType.PLUGIN, ref = ref)))
        val repository = mockk<WorkspaceRepository>()
        val local = mockk<LocalFileAccess>()
        val remote = mockk<RemoteSftpFileAccess>()
        val settings = mockk<ContainerSettingsRepository>()
        val runtime = mockk<LocalRuntimeCommands>()
        val grants = mockk<LocalFolderGrantRepository>(relaxed = true) { every { snapshot() } returns LocalFolderSnapshot.EMPTY }
        val registry = ExecutionBackendRegistry()
        val files = mockk<FileAccessProvider>()
        val commands = mockk<CommandEngine>()
        val metadata: ExecutionBackend = NativeExecutionBackend("sample.plugin:cloud", ref.backendInstanceId, "Cloud", capabilities, mockk(), mockk(), null)
        val captured: ExecutionBackend = NativeExecutionBackend(metadata.id, ref.backendInstanceId, "Captured cloud", capabilities, commands, files, null)
        val backendFactory = mockk<PluginBackendExecutionFactory>()
        val publication = registry.publish(metadata, Any()) {}
        val factory: WorkspaceExecutionContextFactory
        var current = true

        init {
            every { repository.selection } returns selection
            every { files.cacheIdentity() } returns "captured-plugin-files"
            registry.setActiveBackend(metadata.id)
            coEvery { backendFactory.capture(ref, "/virtual/project", any(), any()) } answers {
                arg<() -> Unit>(3).invoke()
                if (!current) throw CancellationException("Backend owner revoked")
                captured
            }
            factory = WorkspaceExecutionContextFactory(files, mode, local, remote, settings, grants, runtime,
                repository, registry, backendFactory)
        }

        suspend fun freeze(): WorkspaceExecutionContext = factory.freeze(runtimeOwner = owner, checkSource = {
            if (!current) throw CancellationException("Target source revoked")
        })
    }

    @Test fun pluginFreezeCarriesExactReferenceWithoutNativePathOrProfileCapture() = runBlocking {
        val fixture = Fixture()
        val execution = fixture.freeze()
        assertEquals(fixture.ref, execution.workspaceRef)
        assertEquals("/virtual/project", execution.workspacePath)
        assertSame(fixture.captured, execution.executionBackend)
        assertEquals(fixture.owner, execution.runtimeOwner)
        assertNull(execution.localRuntimeCapture)
        assertNull(execution.localMapping)
        assertNull(execution.remoteSource)
        assertNull(execution.profileSnapshot)
        withContext(execution) { assertSame(execution, fixture.factory.freeze()) }
        verify(exactly = 0) { fixture.local.captureWorkspaceSource(); fixture.local.captureExecutionMapping(any()); fixture.remote.captureExecutionSource() }
        coVerify(exactly = 0) { fixture.settings.captureProfileSnapshot(); fixture.runtime.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun selectedReferenceAndPublicationMustMatchAndAbaDoesNotRestoreAuthority() = runBlocking {
        val fixture = Fixture()
        val first = fixture.freeze()
        val original = fixture.selection.value
        fixture.selection.value = WorkspaceRepository.Selection(original.workspace!!.copy(ref = WorkspaceRef.plugin("sample.plugin", "cloud", "project-b")))
        assertTrue(runCatching { fixture.factory.freezePluginTarget(fixture.ref) }.exceptionOrNull() is CancellationException)
        fixture.selection.value = WorkspaceRepository.Selection(original.workspace)
        assertThrows(CancellationException::class.java) { first.checkCurrent() }
        val second = fixture.freeze()
        fixture.registry.publish(fixture.metadata, Any()) {}
        assertThrows(CancellationException::class.java) { second.checkCurrent() }
        Unit
    }

    @Test fun unknownOrUnselectedBackendDoesNotInvokeAnotherBackend() = runBlocking {
        val fixture = Fixture()
        fixture.registry.revoke(fixture.publication)
        assertTrue(runCatching { fixture.freeze() }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { fixture.backendFactory.capture(any(), any(), any(), any()) }
        verify(exactly = 0) { fixture.local.captureExecutionMapping(any()); fixture.remote.captureExecutionSource() }
    }

    @Test fun delegatedCommandsAndReturnedFlowCheckCapturedSourceBeforeReturning() = runBlocking {
        val fixture = Fixture()
        val local = mockk<LinuxContainerEngine>()
        val remote = mockk<RemoteSshEngine>()
        val delegate = DelegatingCommandEngine(fixture.mode, local, remote, fixture.registry)
        val execution = fixture.freeze()
        coEvery { fixture.commands.runCommandSync(any(), any(), any()) } answers { fixture.current = false; "stale-result" }
        assertTrue(runCatching { withContext(execution) { delegate.runCommandSync("pwd", null, 1000) } }.exceptionOrNull() is CancellationException)
        fixture.current = true
        every { fixture.commands.runCommandStream(any(), any(), any()) } returns flow {
            emit(CommandEvent.Line("first"))
            fixture.current = false
            emit(CommandEvent.Exit(0))
        }
        val events = ArrayList<CommandEvent>()
        assertTrue(runCatching { withContext(execution) { delegate.runCommandStream("pwd", null, 1000).collect { events += it } } }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(CommandEvent.Line("first")), events)
        coVerify(exactly = 0) { local.runCommandSync(any(), any(), any()); remote.runCommandSync(any(), any(), any()) }
        fixture.current = true
        val pending = withContext(execution) { delegate.runCommandStream("late", null, 1000) }
        fixture.registry.revoke(fixture.publication)
        assertTrue(runCatching { pending.toList() }.exceptionOrNull() is CancellationException)
    }

    @Test fun delegatedFilesRejectStaleReturnsAndProtectReturnedSequencesAndStreams() = runBlocking {
        val fixture = Fixture()
        val access = DelegatingFileAccess(fixture.mode, fixture.local, fixture.remote, fixture.grants, fixture.registry)
        val execution = fixture.freeze()
        every { fixture.files.readFile("/virtual/project/file") } answers { fixture.current = false; "stale-file" }
        assertTrue(runCatching { withContext(execution) { access.readFile("/virtual/project/file") } }.exceptionOrNull() is CancellationException)
        fixture.current = true
        every { fixture.files.readLines(any()) } returns sequenceOf("first", "second")
        val lines = withContext(execution) { access.readLines("/virtual/project/file") }.iterator()
        assertEquals("first", lines.next())
        fixture.current = false
        assertThrows(CancellationException::class.java) { lines.hasNext() }
        fixture.current = true
        var closed = false
        every { fixture.files.openRead(any(), any()) } returns object : ByteArrayInputStream(byteArrayOf(1, 2)) {
            override fun close() { closed = true; super.close() }
        }
        val stream = withContext(execution) { access.openRead("/virtual/project/file") }
        fixture.current = false
        assertThrows(CancellationException::class.java) { stream.read() }
        assertTrue(closed)
    }

    @Test fun pluginCapabilitiesAndNativeOnlyPathsFailWithoutFallback() = runBlocking<Unit> {
        val fixture = Fixture(BackendCapabilities(filesystem = false, command = false))
        val execution = fixture.freeze()
        val commands = DelegatingCommandEngine(fixture.mode, mockk(), mockk(), fixture.registry)
        val access = DelegatingFileAccess(fixture.mode, fixture.local, fixture.remote, fixture.grants, fixture.registry)
        withContext(execution) {
            assertThrows(UnsupportedOperationException::class.java) { commands.isContainerInstalled() }
            assertThrows(UnsupportedOperationException::class.java) { access.readFile("/virtual/project/file") }
            assertThrows(UnsupportedOperationException::class.java) { execution.requireMode(ExecutionMode.REMOTE_SSH) }
            assertThrows(IOException::class.java) { access.move("/virtual/project/file", "/mnt/.aicode-local-fs/device/epoch/file", false) }
        }
        assertThrows(CancellationException::class.java) { commands.defaultShell() }
        assertThrows(CancellationException::class.java) { access.readFile("/virtual/project/file") }
    }

    @Test fun changingBackendRevokesNativeCaptureEvenWhenExecutionModeDoesNotChange() = runBlocking {
        val fixture = Fixture()
        val mode = ExecutionModeHolder()
        val registry = ExecutionBackendRegistry()
        val profile = ContainerProfile.BUILTIN_ALPINE
        val nativeRef = WorkspaceRef.nativeLocal(profile.id, "/app/work")
        val native = NativeExecutionBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, nativeRef.backendInstanceId,
            "Local", BackendCapabilities(), mockk(), fixture.files, null)
        registry.publish(native, Any()) {}
        registry.setActiveBackend(native.id)
        val snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 0L, 0L, Any())
        coEvery { fixture.settings.captureProfileSnapshot() } returns snapshot
        every { fixture.settings.checkProfileSnapshot(snapshot) } returns Unit
        every { fixture.local.captureExecutionMapping(snapshot) } returns WorkspacePathMapper.ExecutionMapping(
            profile, File("/app/work"), File("/rootfs"), File("/aicode"), "/root")
        every { fixture.local.checkExecutionMapping(any()) } returns Unit
        every { fixture.local.cacheIdentity() } returns "captured-plugin-files"
        val factory = WorkspaceExecutionContextFactory(fixture.files, mode, fixture.local, fixture.remote, fixture.settings,
            fixture.grants, backendRegistry = registry)
        val nativeCapture = factory.freeze()
        registry.publish(fixture.metadata, Any()) {}
        registry.setActiveBackend(fixture.metadata.id)
        assertEquals(ExecutionMode.LOCAL_PROOT, mode.currentMode())
        assertThrows(CancellationException::class.java) { nativeCapture.checkCurrent() }
        registry.setActiveBackend(native.id)
        assertThrows(CancellationException::class.java) { nativeCapture.checkCurrent() }
        Unit
    }

    @Test fun pluginProjectIdentityAndFileNamespaceIncludeTheFullReference() = runBlocking {
        val fixture = Fixture()
        val project = ProjectMemoryCapture(ProjectMemoryIdentity("plugin", projectRoot = "/virtual/project",
            backendInstanceId = fixture.ref.backendInstanceId, workspaceId = fixture.ref.workspaceId)) {}
        val execution = fixture.factory.freeze(project, fixture.owner)
        val route = FileBackendRouting().capture(execution, listOf("/virtual/project/file"))
        assertEquals("plugin:${fixture.ref.backendInstanceId}", route.endpoint("/virtual/project/file").physicalNamespace)
        val other = ProjectMemoryCapture(project.identity.copy(workspaceId = "same-path-different-workspace")) {}
        assertTrue(runCatching { fixture.factory.freeze(other, fixture.owner) }.exceptionOrNull() is CancellationException)
    }
}
