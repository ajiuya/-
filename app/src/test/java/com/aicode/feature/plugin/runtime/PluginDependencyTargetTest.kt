package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDependencyTargetTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun directoryIdentityRemainsStableWhileChildrenAndTimestampsChange() {
        val directory = temp.newFolder("mutable-directory")
        val original = PluginDependencyTarget.directoryIdentity(directory)
        val modified = Files.getLastModifiedTime(directory.toPath()).toMillis()
        val image = File(directory, "images").apply { mkdir() }
        File(image, "module.js").writeText("module.exports = 1;")
        Files.setLastModifiedTime(directory.toPath(), FileTime.fromMillis(modified + 10_000))
        assertEquals(original, PluginDependencyTarget.directoryIdentity(directory))
    }

    @Test fun changingOnlyTheRootfsDirectoryOrMarkerIdentityInvalidatesTheFingerprint() {
        val rootfs = temp.newFolder("rootfs")
        val marker = File(rootfs, ".installed").apply { writeText("same-version") }
        val original = PluginDependencyTarget.rootfsIdentity(rootfs, marker.name)
        Files.move(marker.toPath(), File(rootfs, "retained-marker").toPath())
        marker.writeText("same-version")
        val newMarker = PluginDependencyTarget.rootfsIdentity(rootfs, marker.name)
        assertNotEquals(original, newMarker)
        Files.move(rootfs.toPath(), File(temp.root, "retained-rootfs").toPath())
        rootfs.mkdir()
        File(rootfs, marker.name).writeText("same-version")
        assertNotEquals(newMarker, PluginDependencyTarget.rootfsIdentity(rootfs, marker.name))
    }

    @Test fun neitherARootfsSymlinkNorAnInstalledMarkerSymlinkIsAValidIdentity() {
        val outside = temp.newFolder("outside")
        File(outside, ".installed").writeText("version")
        val alias = File(temp.root, "rootfs-link")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())
        assertThrows(Exception::class.java) { PluginDependencyTarget.rootfsIdentity(alias, ".installed") }
        val rootfs = temp.newFolder("rootfs")
        Files.createSymbolicLink(File(rootfs, ".installed").toPath(), File(outside, ".installed").toPath())
        assertThrows(Exception::class.java) { PluginDependencyTarget.rootfsIdentity(rootfs, ".installed") }
        assertEquals("version", File(outside, ".installed").readText())
    }

    @Test fun theTargetFingerprintIncludesTheWholeProfileWithStableEnvironmentOrdering() {
        val base = ContainerProfile.BUILTIN_ALPINE
        fun fingerprint(profile: ContainerProfile) = PluginDependencyTarget(profile, "rootfs-generation") {}.fingerprint
        assertNotEquals(fingerprint(base), fingerprint(base.copy(shellPath = "/bin/bash")))
        assertNotEquals(fingerprint(base), fingerprint(base.copy(extraBindings = listOf("/one:/two"))))
        assertNotEquals(fingerprint(base), fingerprint(base.copy(extraArgs = listOf("--kill-on-exit"))))
        assertNotEquals(fingerprint(base), fingerprint(base.copy(env = mapOf("KEY" to "value"))))
        assertNotEquals(fingerprint(base), fingerprint(base.copy(createdAt = 5)))
        assertEquals(fingerprint(base.copy(env = linkedMapOf("B" to "2", "A" to "1"))),
            fingerprint(base.copy(env = linkedMapOf("A" to "1", "B" to "2"))))
    }

    @Test fun theInstallationLockRechecksSourceBeforeSpawningAgainstTheRootfs() = runBlocking<Unit> {
        val installer = mockk<ContainerInstaller>()
        val engine = mockk<LinuxContainerEngine>()
        val settings = mockk<ContainerSettingsRepository>()
        val commands = mockk<LocalRuntimeCommands>()
        val factory = LocalPluginProcessFactory(installer, engine, settings, commands, LocalServiceBackendFixture().registry)
        val profile = ContainerProfile.BUILTIN_ALPINE
        var sourceCurrent = true
        val launch = PluginLocalLaunch(profile, "/plugin/image", listOf("node", "main.js"), emptyMap()) {
            if (!sourceCurrent) throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "rootfs replaced before lock acquisition")
        }
        coEvery { installer.withInstalledRootfs(eq(profile), any(), any()) } coAnswers {
            sourceCurrent = false
            secondArg<() -> Unit>().invoke()
            thirdArg<suspend () -> Unit>().invoke()
            true
        }
        try {
            factory.start(launch)
            fail("a replaced rootfs cannot spawn an old generation")
        } catch (error: PluginProcessException) { assertEquals("PLUGIN_DEPENDENCY_TARGET_CHANGED", error.code) }
        verify(exactly = 0) { engine.startStdioProcess(any(), any(), any(), any(), any()) }
    }

    @Test fun aFailedPostSpawnSourceRecheckDisposesTheProcessReturnedInsideTheLock() = runBlocking<Unit> {
        val installer = mockk<ContainerInstaller>()
        val engine = mockk<LinuxContainerEngine>()
        val settings = mockk<ContainerSettingsRepository>()
        val commands = mockk<LocalRuntimeCommands>()
        val factory = LocalPluginProcessFactory(installer, engine, settings, commands, LocalServiceBackendFixture().registry)
        val process = DependencyFakeProcess(initiallyAlive = true)
        val profile = ContainerProfile.BUILTIN_ALPINE
        var sourceCurrent = true
        val launch = PluginLocalLaunch(profile, "/plugin/image", listOf("node", "main.js"), emptyMap()) {
            if (!sourceCurrent) throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "rootfs replaced after process acquisition")
        }
        every { engine.startStdioProcess(any(), any(), any(), any(), eq(profile)) } returns process
        coEvery { installer.withInstalledRootfs(eq(profile), any(), any()) } coAnswers {
            secondArg<() -> Unit>().invoke()
            thirdArg<suspend () -> Unit>().invoke()
            sourceCurrent = false
            secondArg<() -> Unit>().invoke()
            true
        }
        try {
            factory.start(launch)
            fail("expected post-spawn target change")
        } catch (error: PluginProcessException) { assertEquals("PLUGIN_DEPENDENCY_TARGET_CHANGED", error.code) }
        assertFalse(process.isAlive)
        assertTrue(process.inputClosed.get())
        verify(exactly = 1) { engine.startStdioProcess(any(), any(), any(), any(), eq(profile)) }
    }

    @Test fun anUninstalledRootfsReturnsTheTypedInitializationFailureWithoutSpawning() = runBlocking<Unit> {
        val installer = mockk<ContainerInstaller>()
        val engine = mockk<LinuxContainerEngine>()
        val settings = mockk<ContainerSettingsRepository>()
        val commands = mockk<LocalRuntimeCommands>()
        val factory = LocalPluginProcessFactory(installer, engine, settings, commands, LocalServiceBackendFixture().registry)
        coEvery { installer.withInstalledRootfs(any(), any(), any()) } returns false
        try {
            factory.start(PluginLocalLaunch(ContainerProfile.BUILTIN_ALPINE, "/plugin/image", listOf("node", "main.js"), emptyMap()))
            fail("expected initialization failure")
        } catch (error: ContainerNotInitializedException) { assertEquals("CONTAINER_NOT_INITIALIZED", ContainerNotInitializedException.CODE) }
        verify(exactly = 0) { engine.startStdioProcess(any(), any(), any(), any(), any()) }
    }
}
