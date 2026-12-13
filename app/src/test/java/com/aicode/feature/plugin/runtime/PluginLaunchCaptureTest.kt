package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.chroot.ChrootAppIdentity
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.chroot.ChrootIoMode
import com.aicode.feature.agent.domain.container.chroot.ChrootLaunch
import com.aicode.feature.agent.domain.container.chroot.ChrootMount
import com.aicode.feature.agent.domain.container.chroot.ChrootMountKind
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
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
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginLaunchCaptureTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun plugin(id: String, revision: String = "install-$id", check: () -> Unit = {}): PluginCapture {
        val manifest = PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest(id = id))
        val record = PluginRecord(id, "1.0.0", true, 1L, archiveSha256 = "archive", manifestSha256 = "manifest",
            installRevision = revision, contentHash = "hash-$id", fileHashes = emptyMap(), activationEpoch = 7L)
        return PluginCapture(record, manifest, PluginContent(), temporary.newFolder(), { check() }, { check() })
    }

    private inner class Fixture {
        val settings = mockk<ContainerSettingsRepository>()
        val repository = mockk<WorkspaceRepository>()
        val installer = mockk<ContainerInstaller>()
        val runtime = mockk<LocalRuntimeCommands>()
        val root = temporary.newFolder().resolve("projects").apply { check(mkdir()) }.canonicalFile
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
            every { repository.pluginLaunchProjects } returns root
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

        fun useChroot(): ContainerProfile {
            val instance = ChrootInstance("0123456789abcdef01234567", 1L, 2L, 3L)
            val chroot = profile.copy(id = "phone", localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
            snapshot = ContainerProfileSnapshot(chroot.id, chroot.id, listOf(chroot), 1L, 2L, identity)
            coEvery { runtime.capture(chroot, 2L, any(), any(), any(), any()) } answers {
                val owner = arg<RuntimeOwner>(3)
                val path = arg<String>(2)
                val relative = File(path).relativeTo(requireNotNull(root.parentFile)).invariantSeparatorsPath
                freezeWorkspace("/data/user/0/com.ajiu.debug/files/$relative", owner)
                LocalRuntimeCapture(owner, chroot.id, 2L, instance, path, "/root", "digest", Any(), arg(5))
            }
            return chroot
        }
    }

    private fun freezeWorkspace(path: String, owner: RuntimeOwner) = ChrootLaunch.freeze(
        "0123456789abcdef01234567", "89abcdef0123456789abcdef", owner.identity, ByteArray(32) { 1 },
        ChrootFileIdentity(1, 2), ChrootAppIdentity(10445, 10445, listOf(3003)), ChrootIoMode.STDIO,
        15_000, 0, "/root/workspace", listOf("/bin/sh"), emptyList(),
        listOf(ChrootMount(ChrootMountKind.DIRECTORY, false, path, "/root/workspace", ChrootFileIdentity(1, 3)))
    )

    @Test fun nativeLaunchRootAndInstalledLocalProfileAreIndependentOfTheSelectedSshTarget() = runBlocking {
        val fixture = Fixture()
        val ssh = fixture.profile.copy(id = "ssh", mode = ExecutionMode.REMOTE_SSH)
        fixture.snapshot = ContainerProfileSnapshot(ssh.id, fixture.profile.id, listOf(ssh, fixture.profile), 1L, 2L, fixture.identity)
        fixture.backends.select(fixture.backends.ssh)
        val capture = plugin("workflow.alpha")
        val launch = fixture.factory.capture(capture, "plugin-target:backendB:/virtual/root") {}
        assertEquals(fixture.root.canonicalPath, launch.nativeLaunchRoot)
        assertTrue(fixture.root.list()!!.isEmpty())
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
        val chroot = fixture.useChroot()
        val alpha = plugin("workflow.alpha", "same-revision")
        val launch = fixture.factory.capture(alpha, "background") {}
        val directory = File(launch.nativeLaunchRoot)
        assertTrue(directory.isDirectory)
        assertEquals(fixture.root, requireNotNull(directory.parentFile).parentFile)
        assertTrue(directory.name.matches(Regex("[0-9a-f]{64}")))
        val runtime = requireNotNull(launch.localRuntimeCapture)
        assertEquals(launch.nativeLaunchRoot, runtime.workspacePath)
        assertEquals(RuntimeOwnerKind.PLUGIN, launch.runtimeOwner.kind)
        assertSame(launch.runtimeOwner, runtime.owner)
        assertThrows(IllegalArgumentException::class.java) {
            freezeWorkspace("/data/user/0/com.ajiu.debug/files/projects", launch.runtimeOwner)
        }
        val beta = fixture.factory.capture(plugin("workflow.beta", "same-revision"), "background") {}
        val update = fixture.factory.capture(plugin("workflow.alpha", "new-revision"), "background") {}
        assertEquals(3, setOf(launch.nativeLaunchRoot, beta.nativeLaunchRoot, update.nativeLaunchRoot).size)
        launch.checkCurrent()
        fixture.backends.select(fixture.backends.ssh)
        assertThrows(CancellationException::class.java) { launch.checkCurrent() }
        val ssh = fixture.factory.capture(alpha, "remote-target") {}
        assertEquals(directory.path, ssh.nativeLaunchRoot)
        fixture.backends.select(fixture.backends.plugin(remote = true))
        assertThrows(CancellationException::class.java) { ssh.checkCurrent() }
        val virtual = fixture.factory.capture(alpha, "virtual-target") {}
        assertEquals(directory.path, virtual.nativeLaunchRoot)
        assertNotEquals(ssh.runtimeOwner, virtual.runtimeOwner)
        verify(exactly = 0) { fixture.installer.isInstalledFor(chroot); fixture.repository.currentPath(); fixture.repository.pluginLaunchRoot() }
    }

    @Test fun aReplacedOrLinkedWorkspaceCannotBeRecreatedOrAdoptedByAnotherCapture() = runBlocking {
        val fixture = Fixture()
        fixture.useChroot()
        val alpha = plugin("workflow.alpha")
        val launch = fixture.factory.capture(alpha, "background") {}
        val directory = File(launch.nativeLaunchRoot)
        val moved = temporary.root.resolve("old")
        Files.move(directory.toPath(), moved.toPath())
        assertThrows(CancellationException::class.java) { launch.checkCurrent() }
        assertFalse(directory.exists())
        assertTrue(directory.mkdir())
        val userFile = directory.resolve("keep").apply { writeText("user file") }
        assertThrows(CancellationException::class.java) { launch.checkCurrent() }
        suspend fun rejected() {
            val error = runCatching { fixture.factory.capture(alpha, "background") {} }.exceptionOrNull()
            assertEquals("PLUGIN_RUNTIME_UNAVAILABLE", (error as PluginHostException).code)
        }
        rejected()
        assertEquals("user file", userFile.readText())
        Files.move(directory.toPath(), temporary.root.resolve("user").toPath())
        Files.createSymbolicLink(directory.toPath(), moved.toPath())
        rejected()
        assertThrows(CancellationException::class.java) { launch.checkCurrent() }
        assertTrue(moved.list()!!.isEmpty())
        coVerify(exactly = 1) { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun chrootReadinessErrorsAreUnavailableAndCancellationIsNotReclassified() = runBlocking {
        val fixture = Fixture()
        fixture.useChroot()
        val alpha = plugin("workflow.alpha")
        coEvery { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) } throws IOException("not ready")
        val unavailable = runCatching { fixture.factory.capture(alpha, "background") {} }.exceptionOrNull()
        assertEquals("PLUGIN_RUNTIME_UNAVAILABLE", (unavailable as PluginHostException).code)
        val revoked = CancellationException("revoked")
        coEvery { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) } throws revoked
        assertSame(revoked, runCatching { fixture.factory.capture(alpha, "background") {} }.exceptionOrNull())
        val stale = PluginCaptureException(PluginError(PluginErrorCode.STALE_CAPTURE))
        coEvery { fixture.runtime.capture(any(), any(), any(), any(), any(), any()) } throws stale
        assertSame(stale, runCatching { fixture.factory.capture(alpha, "background") {} }.exceptionOrNull())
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
