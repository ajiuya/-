package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginLaunchCaptureTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun plugin(id: String, check: () -> Unit = {}): PluginCapture {
        val manifest = PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest(id = id))
        val record = PluginRecord(id, "1.0.0", true, 1L, archiveSha256 = "archive", manifestSha256 = "manifest",
            installRevision = "install-$id", contentHash = "hash-$id", fileHashes = emptyMap(), activationEpoch = 7L)
        return PluginCapture(record, manifest, PluginContent(), temporary.newFolder(), { check() }, { check() })
    }

    private inner class Fixture {
        val settings = mockk<ContainerSettingsRepository>()
        val repository = mockk<WorkspaceRepository>()
        val installer = mockk<ContainerInstaller>()
        val runtime = mockk<LocalRuntimeCommands>()
        val root = temporary.newFolder("projects-${System.nanoTime()}")
        val config = temporary.newFolder("config-${System.nanoTime()}")
        val rootfs = temporary.newFolder("rootfs-${System.nanoTime()}").also { File(it, ".installed").writeText("installed") }
        val profile = ContainerProfile.BUILTIN_ALPINE
        val identity = Any()
        var selectionRevision = 1L
        var configurationRevision = 2L
        var installed = true
        var snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), selectionRevision, configurationRevision, identity)
        val backends = LocalServiceBackendFixture()
        val factory = PluginLaunchCaptureFactory(settings, repository, installer, runtime, backends.registry)

        init {
            every { repository.pluginLaunchRoot() } returns root.canonicalPath
            coEvery { settings.captureProfileSnapshot() } answers { snapshot }
            coEvery { settings.captureRuntimeProfileSnapshot(any()) } coAnswers { callOriginal() }
            every { settings.checkProfileSnapshot(any()) } answers {
                val value = firstArg<ContainerProfileSnapshot>()
                if (value.selectionRevision != selectionRevision || value.configurationRevision != configurationRevision) {
                    throw CancellationException("Local profile changed")
                }
            }
            every { installer.aicodeDir } returns config
            every { installer.rootfsDirFor(any()) } returns rootfs
            every { installer.isInstalledFor(any()) } answers { installed }
        }
    }

    @Test fun nativeLaunchRootAndInstalledLocalProfileAreIndependentOfTheSelectedSshTarget() = runBlocking {
        val fixture = Fixture()
        val ssh = fixture.profile.copy(id = "ssh", mode = ExecutionMode.REMOTE_SSH)
        fixture.snapshot = ContainerProfileSnapshot(ssh.id, fixture.profile.id, listOf(ssh, fixture.profile), 1L, 2L, fixture.identity)
        fixture.backends.select(fixture.backends.ssh)
        val capture = plugin("workflow.alpha")
        val launch = fixture.factory.capture(capture, "plugin-target:backendB:/virtual/root") {}
        assertEquals(fixture.root.canonicalPath, launch.nativeLaunchRoot)
        assertEquals(fixture.profile, launch.profile)
        assertEquals(RuntimeOwnerKind.PLUGIN, launch.runtimeOwner.kind)
        assertNull(launch.localRuntimeCapture)
        verify(exactly = 0) { fixture.repository.currentPath() }
        coVerify(exactly = 0) { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun aMissingLocalProfileFallsBackToTheBuiltinButStillRequiresAnInstalledRuntime() = runBlocking {
        val fixture = Fixture()
        val ssh = fixture.profile.copy(id = "ssh", mode = ExecutionMode.REMOTE_SSH)
        fixture.snapshot = ContainerProfileSnapshot(ssh.id, "missing-local", listOf(ssh), 1L, 2L, fixture.identity)
        fixture.installed = false
        assertTrue(runCatching { fixture.factory.capture(plugin("workflow.alpha"), "target") {} }.exceptionOrNull() is ContainerNotInitializedException)
        fixture.snapshot = ContainerProfileSnapshot(fixture.profile.id, fixture.profile.id, listOf(fixture.profile), 1L, 2L, fixture.identity)
        fixture.installed = false
        assertTrue(runCatching { fixture.factory.capture(plugin("workflow.alpha"), "target") {} }.exceptionOrNull() is ContainerNotInitializedException)
        coVerify(exactly = 0) { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun selectionProfileInstallationAndPluginRevocationInvalidateTheFrozenLaunch() = runBlocking {
        val fixture = Fixture()
        var current = true
        val capture = plugin("workflow.alpha") { if (!current) throw CancellationException("Plugin disabled") }
        val original = fixture.factory.capture(capture, "selection-1") {}
        fixture.selectionRevision += 2
        assertThrows(CancellationException::class.java) { original.checkCurrent() }
        fixture.snapshot = ContainerProfileSnapshot(fixture.profile.id, fixture.profile.id, listOf(fixture.profile), fixture.selectionRevision, 2L, fixture.identity)
        val changed = fixture.factory.capture(capture, "selection-3") {}
        assertNotEquals(original.sourceFingerprint, changed.sourceFingerprint)
        File(fixture.rootfs, ".installed").writeText("reinstalled")
        assertThrows(CancellationException::class.java) { changed.checkCurrent() }
        val reinstalled = fixture.factory.capture(capture, "selection-3") {}
        current = false
        assertThrows(CancellationException::class.java) { reinstalled.checkCurrent() }
        Unit
    }

    @Test fun chrootCaptureUsesTheIndependentPluginOwnerAndNativeLaunchRoot() = runBlocking {
        val fixture = Fixture()
        val instance = ChrootInstance("instance", 1L, 2L, 3L)
        val chroot = fixture.profile.copy(id = "phone", localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
        fixture.snapshot = ContainerProfileSnapshot(chroot.id, chroot.id, listOf(chroot), 1L, 2L, fixture.identity)
        var capturedOwner: RuntimeOwner? = null
        var capturedRoot: String? = null
        coEvery { fixture.runtime.capture(chroot, 2L, any(), any(), any(), any()) } answers {
            capturedRoot = arg(2)
            capturedOwner = arg(3)
            LocalRuntimeCapture(arg(3), chroot.id, 2L, instance, arg(2), "/root", "digest", Any(), arg(5))
        }
        val launch = fixture.factory.capture(plugin("workflow.alpha"), "virtual-target") {}
        assertEquals(fixture.root.canonicalPath, capturedRoot)
        assertEquals(launch.runtimeOwner, capturedOwner)
        assertEquals(RuntimeOwnerKind.PLUGIN, capturedOwner!!.kind)
        assertSame(launch.runtimeOwner, launch.localRuntimeCapture!!.owner)
        verify(exactly = 0) { fixture.installer.isInstalledFor(chroot); fixture.repository.currentPath() }
    }

    @Test fun localAndRemotePluginCapabilitiesChooseTheCurrentOrDefaultPhoneProfile() = runBlocking {
        val fixture = Fixture()
        val selected = fixture.profile.copy(id = "phone-selected")
        fixture.snapshot = ContainerProfileSnapshot(selected.id, fixture.profile.id, listOf(selected, fixture.profile), 1L, 2L, fixture.identity)
        val capture = plugin("workflow.alpha")
        fixture.backends.select(fixture.backends.plugin(remote = false, localId = "device"))
        val local = fixture.factory.capture(capture, "target") {}
        assertEquals(selected, local.profile)
        val remoteBackend = fixture.backends.plugin(remote = true)
        fixture.backends.select(remoteBackend)
        assertThrows(CancellationException::class.java) { local.checkCurrent() }
        val remote = fixture.factory.capture(capture, "target") {}
        assertEquals(fixture.profile, remote.profile)
        assertEquals(fixture.root.canonicalPath, remote.nativeLaunchRoot)
        assertNotEquals(local.sourceFingerprint, remote.sourceFingerprint)
        fixture.backends.select(fixture.backends.local)
        fixture.backends.select(remoteBackend)
        assertThrows(CancellationException::class.java) { remote.checkCurrent() }
        val afterRoundTrip = fixture.factory.capture(capture, "target") {}
        assertEquals(remote.profile, afterRoundTrip.profile)
        assertNotEquals(remote.sourceFingerprint, afterRoundTrip.sourceFingerprint)
    }

    @Test fun deletedDefaultsAndAnEmptyListNeverRecreateProfilesOrInitializeAContainer() = runBlocking {
        val fixture = Fixture()
        val selected = fixture.profile.copy(id = "ssh", mode = ExecutionMode.REMOTE_SSH)
        val first = fixture.profile.copy(id = "first-native")
        fixture.snapshot = ContainerProfileSnapshot(selected.id, "deleted", listOf(selected, first), 1L, 2L, fixture.identity)
        val capture = plugin("workflow.alpha")
        val fallback = fixture.factory.capture(capture, "target") {}
        assertEquals(first, fallback.profile)
        fixture.snapshot = ContainerProfileSnapshot("deleted", "deleted", emptyList(), 1L, 2L, fixture.identity)
        assertEquals(ContainerProfile.BUILTIN_ALPINE, fixture.factory.capture(capture, "target") {}.profile)
        assertTrue(fixture.snapshot.profiles.isEmpty())
        coVerify(exactly = 0) { fixture.settings.ensureBuiltinDefault() }
        coVerify(exactly = 0) { fixture.settings.upsertCustomProfile(any(), any()) }
        coVerify(exactly = 0) { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun aSameIdConfigurationEditInvalidatesTheIndependentLaunchSource() = runBlocking {
        val fixture = Fixture()
        val capture = plugin("workflow.alpha")
        val launch = fixture.factory.capture(capture, "target") {}
        fixture.configurationRevision++
        val edited = fixture.profile.copy(env = mapOf("EDITOR" to "vi"))
        fixture.snapshot = ContainerProfileSnapshot(edited.id, edited.id, listOf(edited), 1L, fixture.configurationRevision, fixture.identity)
        assertThrows(CancellationException::class.java) { launch.checkCurrent() }
        val changed = fixture.factory.capture(capture, "target") {}
        assertEquals(edited, changed.profile)
        assertNotEquals(launch.sourceFingerprint, changed.sourceFingerprint)
    }

    @Test fun aChrootCaptureForAnotherInstanceCannotBeUsedAsTheNativePluginLaunch() = runBlocking {
        val fixture = Fixture()
        val instance = ChrootInstance("instance", 1L, 2L, 3L)
        val chroot = fixture.profile.copy(id = "phone", localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
        fixture.snapshot = ContainerProfileSnapshot(chroot.id, chroot.id, listOf(chroot), 1L, 2L, fixture.identity)
        coEvery { fixture.runtime.capture(chroot, 2L, any(), any(), any(), any()) } answers {
            LocalRuntimeCapture(arg(3), chroot.id, 2L, instance.copy(installGeneration = 4L), arg(2), "/root", "digest", Any(), arg(5))
        }
        assertTrue(runCatching { fixture.factory.capture(plugin("workflow.alpha"), "target") {} }.exceptionOrNull() is IllegalArgumentException)
        coVerify(exactly = 0) { fixture.runtime.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun workflowAndBackendHaveSeparateCapturesAndRetainedContextsKeepBothSources() {
        var workflowCurrent = true
        var backendCurrent = true
        var launchCurrent = true
        val workflow = plugin("workflow.alpha") { if (!workflowCurrent) throw CancellationException("Workflow disabled") }
        val backendPlugin = plugin("backend.beta") { if (!backendCurrent) throw CancellationException("Backend disabled") }
        val ref = WorkspaceRef.plugin(backendPlugin.id, "cloud", "workspace")
        val backend = NativeExecutionBackend("backend.beta:cloud", ref.backendInstanceId, "Cloud", BackendCapabilities(), mockk(), mockk(), null)
        val target = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "target", backend.fileAccess, null, null,
            runtimeOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat"), workspaceRef = ref, executionBackend = backend,
            workspacePath = "/virtual/work") { backendPlugin.checkActive() }
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "workflow-launch")
        val launch = PluginLaunchCapture(ContainerProfile.BUILTIN_ALPINE, "/app/projects", owner, null, "launch-fingerprint") {
            if (!launchCurrent) throw CancellationException("Native launch revoked")
        }
        val context = PluginInvocationContext(workflow, target, "/virtual/work", "chat", temporary.newFolder(), emptyFlow(),
            sourceIdentity = "source-and-target", runtimeOwner = target.runtimeOwner, workspaceRef = ref, launchCapture = launch) {}
        val retained = context.retainSource()
        val child = context.child()
        assertSame(workflow, retained.capture)
        assertEquals(ref, retained.workspaceRef)
        assertSame(launch, retained.launchCapture)
        assertSame(target, retained.execution)
        val runtime = retained.runtimeContext()
        assertEquals("/virtual/work", runtime.workspacePath)
        assertEquals("/app/projects", runtime.nativeLaunchRoot)
        assertEquals(owner, runtime.runtimeOwner)
        assertEquals(ContainerProfile.BUILTIN_ALPINE, runtime.runtimeProfile)
        assertNull(runtime.localRuntimeCapture)
        backendCurrent = false
        assertThrows(CancellationException::class.java) { retained.checkCurrent() }
        backendCurrent = true
        launchCurrent = false
        assertThrows(CancellationException::class.java) { child.checkCurrent() }
        launchCurrent = true
        workflowCurrent = false
        assertThrows(CancellationException::class.java) { retained.checkCurrent() }
        context.close(); retained.close(); child.close()
    }
}
