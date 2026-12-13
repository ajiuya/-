package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PluginRuntimeOwnerContractTest {
    @get:org.junit.Rule val temporary = org.junit.rules.TemporaryFolder()

    private fun ipcIdentity(file: java.io.File) = PluginIpcFileIdentity(1L, file.absolutePath.hashCode().toLong(), 10001, 10001, 16832)

    private fun ipc(root: java.io.File) = PluginIpcConfig.create(root, readIdentity = ::ipcIdentity) { socket ->
        "/root/.aicode/plugins/.ipc/${socket.parentFile.name}/s"
    }

    @Test fun ipcGenerationsUseOnlyTheMappedPluginsDirectoryAndPrivatePermissions() {
        val root = temporary.newFolder("plugins")
        val first = ipc(root)
        val second = ipc(root)
        try {
            assertNotEquals(first.containerSocketPath, second.containerSocketPath)
            assertTrue(first.containerSocketPath.matches(Regex("/root/\\.aicode/plugins/\\.ipc/[a-f0-9]{12}/s")))
            assertTrue(first.containerSocketPath.toByteArray().size < 108)
            assertTrue(first.token.matches(Regex("[a-f0-9]{64}")))
            assertNotEquals(first.token, second.token)
            val parent = java.io.File(root, ".ipc")
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"), java.nio.file.Files.getPosixFilePermissions(parent.toPath()))
            assertEquals(2, parent.listFiles()!!.size)
            parent.listFiles()!!.forEach { directory ->
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"), java.nio.file.Files.getPosixFilePermissions(directory.toPath()))
            }
            assertTrue(first.cleanup())
            assertEquals(1, parent.listFiles()!!.size)
        } finally { second.cleanup() }
    }

    @Test fun ipcRejectsSymlinkedParentAndNeverWritesToItsTarget() {
        val root = temporary.newFolder("plugins")
        val outside = temporary.newFolder("outside")
        java.nio.file.Files.createSymbolicLink(java.io.File(root, ".ipc").toPath(), outside.toPath())
        assertThrows(Exception::class.java) { ipc(root) }
        assertTrue(outside.listFiles()!!.isEmpty())
    }

    @Test fun ipcCleanupRefusesAReplacedGenerationAndLeavesOtherGenerationsAlone() {
        val root = temporary.newFolder("plugins")
        val config = ipc(root)
        val directory = java.io.File(java.io.File(root, ".ipc"), config.containerSocketPath.split('/').dropLast(1).last())
        val old = java.io.File(directory.parentFile, "retained-original")
        java.nio.file.Files.move(directory.toPath(), old.toPath())
        directory.mkdir()
        val sentinel = java.io.File(directory, "other-owner").apply { writeText("preserve") }
        assertFalse(config.cleanup())
        assertEquals("preserve", sentinel.readText())
        assertTrue(old.isDirectory)
    }

    @Test fun ipcPathLengthAndDirectoryPermissionsAreValidatedWithoutNewMounts() {
        val root = temporary.newFolder("plugins")
        assertThrows(PluginProcessException::class.java) {
            PluginIpcConfig.create(root, readIdentity = ::ipcIdentity) { "/root/.aicode/plugins/.ipc/" + "x".repeat(100) + "/s" }
        }
        val parent = java.io.File(root, ".ipc")
        assertTrue(parent.listFiles()!!.isEmpty())
        java.nio.file.Files.setPosixFilePermissions(parent.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        assertThrows(PluginProcessException::class.java) { ipc(root) }
        assertTrue(parent.listFiles()!!.isEmpty())
    }

    @Test fun ipcRejectsTheWrongSocketOwnerGroupAndModeBeforeOpeningAnAndroidSocket() = runTest {
        for ((uid, gid, mode) in listOf(Triple(0, 10001, 49536), Triple(10001, 0, 49536), Triple(10001, 10001, 49590))) {
            val root = temporary.newFolder()
            val config = PluginIpcConfig.create(root, readIdentity = { file ->
                if (file.name == "s") PluginIpcFileIdentity(1, 20, uid, gid, mode) else ipcIdentity(file)
            }) { socket -> "/root/.aicode/plugins/.ipc/${socket.parentFile.name}/s" }
            try {
                config.connector.connect()
                fail("Expected a socket ownership failure before LocalSocket is constructed")
            } catch (error: PluginProcessException) {
                assertEquals("PLUGIN_IPC_PATH_INVALID", error.code)
            } finally { assertTrue(config.cleanup()) }
        }
    }

    private val instance = ChrootInstance("instance", 1, 2, 3)
    private val profile = ContainerProfile.BUILTIN_ALPINE.copy(id = "phone", localRuntime = LocalContainerRuntime.CHROOT,
        chrootInstance = instance)
    private val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "plugin:installation:hash:activation:source")
    private fun capture(owner: RuntimeOwner = this.owner) = LocalRuntimeCapture(owner, profile.id, 4L, instance,
        "/work", "/root", "digest", Any()) {}

    @Test fun guardedAndBackgroundRuntimeCopiesKeepSourceOwnerAndOpaqueCapture() {
        val source = Any()
        val capture = capture()
        val authority = Any()
        val original = PluginRuntimeContext("/work", "session", "invocation") {}
            .withExecutionSource(source, owner, capture, profile).withBackgroundAuthority(authority)
        val guarded = original.guarded {}.withIdleCallbacks()
        assertSame(authority, guarded.authorityIdentity)
        assertSame(source, guarded.sourceIdentity)
        assertEquals(owner, guarded.runtimeOwner)
        assertSame(capture, guarded.localRuntimeCapture)
        assertEquals(profile, guarded.runtimeProfile)
        assertTrue(guarded.allowIdleCallbacks)
        assertNotSame(source, guarded.authorityIdentity)
    }

    @Test(timeout = 15_000) fun launcherConfirmsCommandBeforeRpcWithoutUsingItsExitCode() {
        val factory = LocalPluginProcessFactory(mockk(), mockk(), mockk(), mockk(), LocalServiceBackendFixture().registry)
        fun checkLaunch(command: List<String>, exit: Int, code: String?, tool: String? = null, directory: String = temporary.root.path) {
            val launch = PluginLocalLaunch(ContainerProfile.BUILTIN_ALPINE, directory, command, emptyMap(), dependencyTool = tool)
            val process = ProcessBuilder(listOf("/bin/sh") + launch.launcherArguments()).apply {
                environment()["PATH"] = temporary.root.path
            }.start()
            try {
                assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(exit, process.exitValue())
                val stdout = process.inputStream
                if (code == null) factory.verifyLauncher(stdout) else {
                    assertEquals(code, assertThrows(PluginProcessException::class.java) { factory.verifyLauncher(stdout) }.code)
                }
                assertEquals(if (code == null) "M" else "", stdout.bufferedReader().readText())
            } finally { process.destroy() }
        }
        checkLaunch(listOf("missing-fixture-command"), 127, "PLUGIN_RUNTIME_MISSING")
        checkLaunch(listOf("/bin/sh", "-c", "printf M; exit 127"), 127, null)
        checkLaunch(listOf("/bin/sh"), 127, "PLUGIN_RUNTIME_MISSING", tool = "npm")
        checkLaunch(listOf("/bin/sh"), 1, "PLUGIN_DEPENDENCY_TOOL", tool = "pip")
        checkLaunch(listOf("/bin/sh"), 1, "PLUGIN_START_FAILED", directory = temporary.root.resolve("absent").path)
    }

    @Test fun localChrootFactoryConsumesOnlyTheExplicitPluginCapture() = runTest {
        val commands = mockk<LocalRuntimeCommands>()
        val engine = mockk<LinuxContainerEngine>()
        val factory = LocalPluginProcessFactory(mockk(), engine, mockk(), commands, LocalServiceBackendFixture().registry)
        val capture = capture()
        val launch = PluginLocalLaunch(profile, "/root/.aicode/plugins/sample", listOf("node", "main.js"),
            mapOf("AICODE_PLUGIN_ID" to "sample"), owner, capture)
        val process = mockk<com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess>()
        coEvery { commands.startStdio(capture, "/bin/sh", launch.launcherArguments(), null, launch.environment, 0L) } returns process
        assertSame(process, factory.start(launch))
        coVerify(exactly = 1) { commands.startStdio(capture, "/bin/sh", launch.launcherArguments(), null, launch.environment, 0L) }
        verify(exactly = 0) { engine.startStdioProcess(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { commands.revokeOwner(any()) }
    }

    @Test fun absentOrChatOwnedCaptureCannotFallBackToTheEngine() = runTest {
        val commands = mockk<LocalRuntimeCommands>()
        val engine = mockk<LinuxContainerEngine>()
        val factory = LocalPluginProcessFactory(mockk(), engine, mockk(), commands, LocalServiceBackendFixture().registry)
        val missing = PluginLocalLaunch(profile, "/root/.aicode/plugins/sample", listOf("node"), emptyMap(), owner)
        try { factory.start(missing); fail("Expected missing plugin capture") }
        catch (failure: PluginProcessException) { assertEquals("PLUGIN_CONTEXT_REQUIRED", failure.code) }
        val chat = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat")
        val wrong = missing.copy(runtimeOwner = chat, localRuntimeCapture = capture(chat))
        try { factory.start(wrong); fail("Expected independent plugin owner") }
        catch (failure: PluginProcessException) { assertEquals("PLUGIN_CAPTURE_MISMATCH", failure.code) }
        coVerify(exactly = 0) { commands.startStdio(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { engine.startStdioProcess(any(), any(), any(), any(), any()) }
    }
}
