package com.aicode.feature.agent.domain.memory

import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.remote.RemoteAuth
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ProjectMemoryIdentityResolverTest {
    private val holder = ExecutionModeHolder()
    private val profiles = MutableStateFlow("profile-one")
    private val settings = mockk<ContainerSettingsRepository> { every { activeProfileIdFlow } returns profiles }
    private val remote = mockk<RemoteSshConnection>()
    private val resolver = ProjectMemoryIdentityResolver(holder, settings, remote)

    private fun transport(): RemoteConnectionIdentity = mockk {
        every { generation } returns UUID.randomUUID()
    }

    private suspend fun cancelled(block: suspend () -> Unit) {
        try { block(); fail("Stale capture must be cancelled") } catch (_: CancellationException) { }
    }

    @Test fun localCaptureFreezesProfileAndChecksItBeforeLaterIo() = runTest {
        val capture = resolver.capture("/workspace/demo")!!
        assertEquals("profile-one", capture.identity.profileId)
        assertNull(capture.channelGeneration)
        profiles.value = "profile-two"
        cancelled { capture.assertCurrent() }
        verify(exactly = 0) { remote.captureIdentity() }
    }

    @Test fun localCaptureCannotContinueAfterExecutionModeSwitch() = runTest {
        val capture = resolver.capture("/workspace/demo")!!
        holder.setMode(ExecutionMode.REMOTE_SSH)
        cancelled { capture.assertCurrent() }
    }

    @Test fun sameHostReconnectKeepsPersistentScopeButInvalidatesOldRuntimeCapture() = runTest {
        holder.setMode(ExecutionMode.REMOTE_SSH)
        val first = transport()
        val second = transport()
        var current = first
        every { remote.config } returns RemoteConnectionConfig("FIXTURE.INVALID", 22, "alice", RemoteAuth.Password("not-used"), "/work")
        every { remote.captureIdentity() } answers { current }
        every { remote.checkIdentity(any()) } answers { if (firstArg<RemoteConnectionIdentity>() !== current) throw CancellationException("changed") }
        val old = resolver.capture("/work/./demo/")!!
        current = second
        val next = resolver.capture("/work/demo", expected = old.identity)!!
        assertEquals(old.identity, next.identity)
        assertNotEquals(old.channelGeneration, next.channelGeneration)
        cancelled { old.assertCurrent() }
        next.assertCurrent()
        assertFalse(kotlinx.serialization.json.Json.encodeToString(ProjectMemoryIdentity.serializer(), next.identity).contains(next.channelGeneration!!))
    }

    @Test fun headlessRemoteRequiresPersistedEndpointAndNeverOpensAConnection() = runTest {
        holder.setMode(ExecutionMode.REMOTE_SSH)
        assertNull(resolver.capture("/work/demo", headless = true))
        verify(exactly = 0) { remote.captureIdentity() }
    }

    @Test fun candidatesRequireModeProfileHostAccountPortAndDirectoryBoundary() {
        val local = ProjectMemoryIdentity("local_proot", projectRoot = "/work", profileId = "one")
        val child = ProjectMemoryProject("id", "Child", identity = local.copy(projectRoot = "/work/child"))
        assertEquals(listOf(child), resolver.candidates(local, listOf(child)))
        assertTrue(resolver.candidates(local, listOf(child.copy(identity = child.identity.copy(profileId = "two")))).isEmpty())
        assertTrue(resolver.candidates(local, listOf(child.copy(identity = child.identity.copy(projectRoot = "/workspace/child")))).isEmpty())
        val ssh = ProjectMemoryIdentity("remote_ssh", "fixture.invalid", 22, "alice", "/work")
        assertFalse(ProjectMemoryIdentityResolver.sameEndpoint(ssh, ssh.copy(username = "bob")))
        assertFalse(ProjectMemoryIdentityResolver.sameEndpoint(ssh, ssh.copy(port = 2222)))
        assertFalse(ProjectMemoryIdentityResolver.sameEndpoint(ssh, ssh.copy(host = "other.invalid")))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun environmentChangesDoNotCollapseDifferentTransitionsIntoOneUnitValue() = runTest {
        val state = MutableStateFlow(ConnectionState.DISCONNECTED)
        every { remote.connectionState } returns state
        val events = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { resolver.environmentChanges.collect { events.add(it) } }
        runCurrent()
        profiles.value = "profile-two"
        runCurrent()
        holder.setMode(ExecutionMode.REMOTE_SSH)
        runCurrent()
        state.value = ConnectionState.CONNECTED
        runCurrent()
        assertEquals(3, events.size)
        job.cancel()
    }

    private class PluginFixture {
        val registry = ExecutionBackendRegistry()
        val selections = MutableStateFlow(WorkspaceRepository.Selection(null))
        val workspaces = mockk<WorkspaceRepository> { every { selection } returns selections }

        fun publish(ref: WorkspaceRef, checkCurrent: () -> Unit = {}): ExecutionBackendRegistry.Publication {
            val backend = mockk<ExecutionBackend> {
                every { id } returns "${ref.pluginId}:${ref.backendLocalId}"
                every { instanceId } returns ref.backendInstanceId
            }
            return registry.publish(backend, Any(), checkCurrent).also { registry.setActiveBackend(backend.id) }
        }

        fun select(ref: WorkspaceRef, path: String = "/work/demo") {
            selections.value = WorkspaceRepository.Selection(Workspace("Demo", path, WorkspaceType.PLUGIN, ref = ref))
        }
    }

    private fun pluginResolver(fixture: PluginFixture) = ProjectMemoryIdentityResolver(
        holder, settings, remote, Provider { fixture.workspaces }, Provider { fixture.registry }
    )

    @Test fun samePathPluginProvidersAndWorkspaceIdsHaveSeparatePersistentScopes() = runTest {
        val fixture = PluginFixture()
        val firstRef = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        fixture.publish(firstRef)
        fixture.select(firstRef, "/work/./demo/")
        val resolver = pluginResolver(fixture)
        val first = resolver.capture("/work/demo")!!
        val firstProject = ProjectMemoryProject("first", "First", identity = first.identity)
        val secondRef = WorkspaceRef.plugin("fixture.second", "backend", "workspace")
        fixture.publish(secondRef)
        fixture.select(secondRef)
        val second = resolver.capture("/work/demo")!!
        assertEquals("plugin", first.identity.mode)
        assertEquals(first.identity.projectRoot, second.identity.projectRoot)
        assertEquals(firstRef.backendInstanceId, first.identity.backendInstanceId)
        assertEquals(firstRef.workspaceId, first.identity.workspaceId)
        assertNull(first.channelGeneration)
        assertNotEquals(first.identity, second.identity)
        assertTrue(resolver.candidates(second.identity, listOf(firstProject)).isEmpty())
        fixture.select(secondRef.copy(workspaceId = "another-workspace"))
        val another = resolver.capture("/work/demo")!!
        assertFalse(ProjectMemoryIdentityResolver.sameEndpoint(second.identity, another.identity))
        cancelled { first.assertCurrent() }
        verify(exactly = 0) { remote.captureIdentity() }
        verify(exactly = 0) { settings.activeProfileIdFlow }
    }

    @Test fun pluginSelectionRoundTripDoesNotRestoreTheFirstCapture() = runTest {
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        fixture.publish(ref)
        fixture.select(ref)
        val resolver = pluginResolver(fixture)
        val first = resolver.capture("/work/demo")!!
        fixture.select(ref.copy(workspaceId = "second"))
        fixture.select(ref)
        cancelled { first.assertCurrent() }
        val next = resolver.capture("/work/demo", expected = first.identity)!!
        assertEquals(first.identity, next.identity)
        next.assertCurrent()
    }

    @Test fun pluginBackendRoundTripAndPublicationReplacementInvalidateCaptures() = runTest {
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        val firstPublication = fixture.publish(ref)
        fixture.select(ref)
        val resolver = pluginResolver(fixture)
        val first = resolver.capture("/work/demo")!!
        val other = fixture.publish(WorkspaceRef.plugin("fixture.second", "backend", "workspace"))
        fixture.registry.setActiveBackend(firstPublication.backend.id)
        cancelled { first.assertCurrent() }
        val beforeReplacement = resolver.capture("/work/demo")!!
        val replacement = fixture.publish(ref)
        cancelled { beforeReplacement.assertCurrent() }
        val next = resolver.capture("/work/demo", expected = beforeReplacement.identity)!!
        assertEquals(beforeReplacement.identity, next.identity)
        assertNotSame(firstPublication, replacement)
        fixture.registry.revoke(other)
        next.assertCurrent()
    }

    @Test fun pluginPublicationRetainsItsOriginalActivationCheck() = runTest {
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        var active = true
        fixture.publish(ref) { if (!active) throw CancellationException("Plugin disabled") }
        fixture.select(ref)
        val capture = pluginResolver(fixture).capture("/work/demo")!!
        active = false
        cancelled { capture.assertCurrent() }
    }

    @Test fun invalidPluginSelectionsAndExpectedIdentityNeverFallBackToNative() = runTest {
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        fixture.publish(ref)
        val resolver = pluginResolver(fixture)
        fixture.select(ref)
        val identity = resolver.capture("/work/demo")!!.identity
        suspend fun rejectedCapture() {
            try { resolver.capture("/work/demo"); fail("Invalid plugin selection was accepted") }
            catch (_: IllegalArgumentException) { }
            catch (_: IllegalStateException) { }
        }
        fixture.selections.value = WorkspaceRepository.Selection(Workspace("Demo", "/work/demo", WorkspaceType.PLUGIN))
        rejectedCapture()
        fixture.selections.value = WorkspaceRepository.Selection(Workspace("Demo", "/work/demo", ref = ref))
        rejectedCapture()
        fixture.select(ref, "/different/path")
        rejectedCapture()
        fixture.selections.value = WorkspaceRepository.Selection(null)
        rejectedCapture()
        try { resolver.capture("/work/demo", expected = identity); fail("Missing plugin source was accepted") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
        verify(exactly = 0) { settings.activeProfileIdFlow }
        verify(exactly = 0) { remote.captureIdentity() }
    }

    @Test fun halfPluginIdentityAndNativePluginFieldsAreRejected() {
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        val identity = ProjectMemoryIdentity("plugin", projectRoot = "/work/demo",
            backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        assertEquals(identity, ProjectMemoryIdentityResolver.normalize(identity))
        listOf(
            identity.copy(backendInstanceId = null), identity.copy(workspaceId = null),
            identity.copy(backendInstanceId = "plugin:first"), identity.copy(workspaceId = ""),
            identity.copy(backendInstanceId = WorkspaceRef.nativeLocal("one", "/work/demo").backendInstanceId),
            identity.copy(host = "fixture.invalid"), identity.copy(port = 22), identity.copy(username = "alice"),
            identity.copy(profileId = "one"), identity.copy(mode = "local_proot", profileId = "one"),
            identity.copy(mode = "remote_ssh", host = "fixture.invalid", port = 22, username = "alice")
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { ProjectMemoryIdentityResolver.normalize(invalid) }
        }
    }

    @Test fun headlessPluginRequiresExpectedIdentityAndChecksIt() = runTest {
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        fixture.publish(ref)
        fixture.select(ref)
        val resolver = pluginResolver(fixture)
        assertNull(resolver.capture("/work/demo", headless = true))
        val identity = resolver.capture("/work/demo")!!.identity
        assertEquals(identity, resolver.capture("/work/demo", expected = identity, headless = true)!!.identity)
        try {
            resolver.capture("/work/demo", expected = identity.copy(workspaceId = "another"), headless = true)
            fail("Expected workspace identity was not checked")
        } catch (_: IllegalStateException) { }
    }

    @Test fun headlessLocalRequiresExpectedIdentityWithoutResolvingAProfile() = runTest {
        assertNull(resolver.capture("/work/demo", headless = true))
        verify(exactly = 0) { settings.activeProfileIdFlow }
    }

    @Test fun dependenciesRemainDeferredUntilCaptureOrChangeCollection() {
        val workspaces = mockk<Provider<WorkspaceRepository>>()
        val registry = mockk<Provider<ExecutionBackendRegistry>>()
        val resolver = ProjectMemoryIdentityResolver(holder, settings, remote, workspaces, registry)
        resolver.environmentChanges
        verify(exactly = 0) { workspaces.get() }
        verify(exactly = 0) { registry.get() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun pluginEnvironmentChangesIncludeSelectionAndPublicationWithoutNativeSelectionNoise() = runTest {
        val state = MutableStateFlow(ConnectionState.DISCONNECTED)
        every { remote.connectionState } returns state
        val fixture = PluginFixture()
        val ref = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
        fixture.publish(ref)
        fixture.select(ref)
        val events = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { pluginResolver(fixture).environmentChanges.collect { events.add(it) } }
        runCurrent()
        fixture.select(ref.copy(workspaceId = "second"))
        runCurrent()
        fixture.publish(ref)
        runCurrent()
        fixture.selections.value = WorkspaceRepository.Selection(Workspace("Native", "/native"))
        runCurrent()
        fixture.selections.value = WorkspaceRepository.Selection(Workspace("Other", "/other"))
        runCurrent()
        assertEquals(3, events.size)
        job.cancel()
    }

    @Test fun rootsRejectRelativeControlTraversalAndCredentialShapedEndpoints() {
        assertThrows(IllegalArgumentException::class.java) { ProjectMemoryIdentityResolver.normalizeRoot("relative") }
        assertThrows(IllegalArgumentException::class.java) { ProjectMemoryIdentityResolver.normalizeRoot("/../work") }
        assertThrows(IllegalArgumentException::class.java) { ProjectMemoryIdentityResolver.normalizeRoot("/work\nother") }
        assertThrows(IllegalArgumentException::class.java) {
            ProjectMemoryIdentityResolver.normalize(ProjectMemoryIdentity("remote_ssh", "alice:password@fixture.invalid", 22, "alice", "/work"))
        }
    }
}
