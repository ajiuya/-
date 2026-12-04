package com.aicode.feature.plugin.runtime

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPluginProfileResolutionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val owners = mutableListOf<Job>()

    @After fun closeStores() = runBlocking<Unit> {
        owners.forEach { it.cancelAndJoin() }
    }

    private inner class Fixture {
        val owner = SupervisorJob().also { owners += it }
        val settings = ContainerSettingsRepository(PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            File(temporary.newFolder(), "container.preferences_pb")
        })
        val backends = LocalServiceBackendFixture()
        val installer = mockk<ContainerInstaller>()
        val engine = mockk<LinuxContainerEngine>()
        val commands = mockk<LocalRuntimeCommands>()
        val root = temporary.newFolder()
        var installed = true
        val factory = LocalPluginProcessFactory(installer, engine, settings, commands, backends.registry)

        init {
            every { installer.isInstalledFor(any()) } answers { installed }
            every { installer.rootfsDirFor(any()) } answers {
                File(root, firstArg<ContainerProfile>().id).apply {
                    if (!exists()) {
                        mkdir()
                        File(this, ".installed").writeText("installed")
                        File(this, ".installed_custom").writeText("installed")
                    }
                }
            }
            every { engine.notReadyHintFor(any()) } returns null
        }

        suspend fun configure(): Pair<ContainerProfile, ContainerProfile> {
            val selected = local("selected")
            val default = local("default")
            settings.upsertCustomProfile(default)
            settings.upsertCustomProfile(selected)
            settings.setActiveProfile(selected.id)
            settings.setDefaultContainerId(default.id)
            return selected to default
        }
    }

    @Test fun realProcessProfileAndDependencyTargetFollowTheSameActualBackendCapabilities() = runBlocking<Unit> {
        val fixture = Fixture()
        val (selected, default) = fixture.configure()
        assertEquals(selected, fixture.factory.captureProfile())
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
        fixture.backends.select(fixture.backends.plugin(remote = true))
        assertEquals(default, fixture.factory.captureProfile())
        val remoteTarget = fixture.factory.captureDependencyTarget()
        assertEquals(default, remoteTarget.profile)
        fixture.backends.select(fixture.backends.plugin(remote = false, localId = "device"))
        assertThrows(CancellationException::class.java) { remoteTarget.checkCurrent() }
        assertEquals(selected, fixture.factory.captureProfile())
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
    }

    @Test fun deletedDefaultsFallBackToTheFirstNativeLocalWithoutInitializingAnything() = runBlocking<Unit> {
        val fixture = Fixture()
        val first = local("first")
        val ssh = local("ssh").copy(mode = ExecutionMode.REMOTE_SSH, rootfsSource = RootfsSource.RemoteSsh("channel", "/remote"))
        fixture.settings.upsertCustomProfile(first)
        fixture.settings.upsertCustomProfile(ssh)
        fixture.settings.setActiveProfile(ssh.id)
        fixture.settings.setDefaultContainerId("deleted")
        fixture.backends.select(fixture.backends.ssh)
        assertEquals(first, fixture.factory.captureProfile())
        assertEquals(first, fixture.factory.captureDependencyTarget().profile)
        fixture.installed = false
        assertTrue(runCatching { fixture.factory.captureProfile() }.exceptionOrNull() is ContainerNotInitializedException)
        assertTrue(runCatching { fixture.factory.captureDependencyTarget() }.exceptionOrNull() is ContainerNotInitializedException)
        verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.commands.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun frozenDependencyTargetsRejectConfigurationChangesEvenWhenTheResolvedProfileIsTheSame() = runBlocking<Unit> {
        val fixture = Fixture()
        val (selected, default) = fixture.configure()
        val before = fixture.factory.captureDependencyTarget()
        fixture.settings.setDefaultContainerId("deleted")
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
        assertThrows(CancellationException::class.java) { before.checkCurrent() }
        val changed = fixture.factory.captureDependencyTarget()
        fixture.settings.setDefaultContainerId(default.id)
        assertThrows(CancellationException::class.java) { changed.checkCurrent() }
        val current = fixture.factory.captureDependencyTarget()
        File(fixture.installer.rootfsDirFor(selected), ".installed_custom").writeText("reinstalled")
        val failure = assertThrows(PluginProcessException::class.java) { current.checkCurrent() }
        assertEquals("PLUGIN_DEPENDENCY_TARGET_CHANGED", failure.code)
    }

    @Test fun chrootDependencyTargetsRejectMissingOwnersOtherInstancesProfilesAndConfigurationRevisions() = runBlocking<Unit> {
        val fixture = Fixture()
        val instance = ChrootInstance("phone", 1L, 2L, 3L)
        val profile = local("chroot").copy(localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
        fixture.settings.upsertCustomProfile(profile)
        fixture.settings.setActiveProfile(profile.id)
        val revision = fixture.settings.profileConfigurationRevision
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "dependency-source")
        fun capture(kind: RuntimeOwnerKind = RuntimeOwnerKind.PLUGIN, id: String = profile.id,
            sourceInstance: ChrootInstance = instance, configuration: Long = revision, sourceProfile: ContainerProfile = profile) =
            LocalRuntimeCapture(if (kind == RuntimeOwnerKind.PLUGIN) owner else RuntimeOwner(kind, "other-source"),
                id, configuration, sourceInstance, "/native/projects", "/root", "digest", Any(), sourceProfile) {}
        assertEquals("PLUGIN_CONTEXT_REQUIRED", (runCatching { fixture.factory.captureDependencyTarget() }.exceptionOrNull() as PluginProcessException).code)
        val mismatches = listOf(capture(kind = RuntimeOwnerKind.AGENT), capture(id = "other"),
            capture(sourceInstance = instance.copy(installGeneration = 4L)), capture(configuration = revision + 1),
            capture(sourceProfile = profile.copy(env = mapOf("CHANGED" to "true"))))
        for (mismatch in mismatches) {
            val failure = runCatching { fixture.factory.captureDependencyTarget(profile, mismatch) }.exceptionOrNull()
            assertEquals("PLUGIN_CAPTURE_MISMATCH", (failure as PluginProcessException).code)
        }
        val target = fixture.factory.captureDependencyTarget(profile, capture())
        assertEquals(profile, target.profile)
        target.checkCurrent()
        fixture.settings.upsertCustomProfile(profile.copy(chrootInstance = instance.copy(installGeneration = 4L)))
        assertThrows(CancellationException::class.java) { target.checkCurrent() }
        verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.commands.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun realDependencyConfirmationKeepsTheDescribedTargetFrozenAcrossConfigurationChanges() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.configure()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val runtime = PluginRuntimeManager(plugin.manager, fixture.factory, Dispatchers.IO)
        try {
            val preparer = PluginDependencyPreparer(plugin.manager, runtime)
            val capture = plugin.install()
            val request = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(request)
            fixture.settings.setDefaultContainerId("deleted")
            assertTrue(runCatching { preparer.prepareDependencies(capture, token, request.inputDigest) }.exceptionOrNull() is CancellationException)
            val reused = preparer.prepareDependencies(capture, token, request.inputDigest) as PluginDependencyResult.Failed
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", reused.code)
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        } finally {
            runtime.close()
            runtime.awaitClosed()
            plugin.close()
        }
    }

    @Test fun aConfigurationChangeDuringRealTargetPreparationClosesTheProcessWithoutPublishingDependencies() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.configure()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val runtime = PluginRuntimeManager(plugin.manager, fixture.factory, Dispatchers.IO)
        val process = DependencyFakeProcess(initiallyAlive = true)
        try {
            every { fixture.installer.aicodeDir } returns plugin.registryFile.parentFile
            every { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) } returns process
            coEvery { fixture.installer.withInstalledRootfs(any(), any(), any()) } coAnswers {
                secondArg<() -> Unit>()()
                thirdArg<suspend () -> Unit>()()
                secondArg<() -> Unit>()()
                true
            }
            val preparer = PluginDependencyPreparer(plugin.manager, runtime)
            val capture = plugin.install()
            val request = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(request)
            val preparing = async(Dispatchers.IO) { runCatching { preparer.prepareDependencies(capture, token, request.inputDigest) }.exceptionOrNull() }
            assertTrue(withContext(Dispatchers.IO) { process.waiting.await(5, TimeUnit.SECONDS) })
            fixture.settings.setDefaultContainerId("deleted")
            assertTrue(withTimeout(10_000) { preparing.await() } is CancellationException)
            assertFalse(process.isAlive)
            assertTrue(process.inputClosed.get())
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            verify(exactly = 1) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        } finally {
            process.destroy()
            runtime.close()
            runtime.awaitClosed()
            plugin.close()
        }
    }

    private fun local(id: String) = ContainerProfile.BUILTIN_ALPINE.copy(id = id, name = id, isBuiltin = false,
        rootfsSource = RootfsSource.LocalFile("content://images/$id"), createdAt = 1L)
}
