package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginRegistryStore
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginInstallOrigin
import com.aicode.feature.plugin.domain.PluginInstallOriginKind
import com.aicode.feature.plugin.domain.PluginOperationResult
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDependencyCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val fixture by lazy { PluginDependencyTestFixture(temp.root) }
    @After fun close() = runBlocking<Unit> { fixture.close() }
    private fun context(check: () -> Unit = {}) = PluginRuntimeContext("/workspace", "session", "invoke", check)
        .withExecutionSource("fixture-source", RuntimeOwner(RuntimeOwnerKind.PLUGIN, "fixture-source"), null, null)
    private suspend fun invoke(capture: PluginCapture, context: PluginRuntimeContext = context()) = fixture.runtime.invoke(
        capture, requireNotNull(capture.content.runtime), "run", JsonObject(emptyMap()), context, { _, _ -> JsonPrimitive("host") })
    private fun answer(process: PluginFakeProcess, request: JsonObject) = process.send(buildJsonObject {
        put("jsonrpc", "2.0"); put("id", requireNotNull(request["id"])); put("result", "done")
    })
    private fun binaryRuntime(pipe: PluginBinaryPipe, process: PluginFakeProcess) = PluginRuntimeManager(fixture.manager,
        object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = fixture.localProfile
            override suspend fun captureDependencyTarget(profile: ContainerProfile?, capture: LocalRuntimeCapture?) =
                fixture.runtime.captureDependencyTarget().also {
                    if (profile != null && profile != it.profile) throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "profile changed")
                    capture?.checkCurrent()
                }
            override fun containerPath(file: File) = file.path
            override fun createIpcConfig() = pipe.config()
            override suspend fun start(launch: PluginLocalLaunch): Process {
                fixture.launches += launch
                pipe.announce(process)
                return process
            }
        }, Dispatchers.IO)
    private fun cacheRoot(capture: PluginCapture) = fixture.manager.dependencyCacheDirectory(capture)
    private fun completeFiles(root: File) = root.walkTopDown().filter { it.name == "generation-complete.json" }.toList()
    private fun failed(result: PluginDependencyResult, code: String) {
        assertTrue(result.toString(), result is PluginDependencyResult.Failed)
        assertEquals(code, (result as PluginDependencyResult.Failed).code)
    }

    @Test fun codeOnlyUpgradeUsesOneInstallationAfterANewNativeConfirmation() = runBlocking<Unit> {
        val first = fixture.install()
        val digest = PluginDependencyImage.inputs(first).digest
        assertTrue(PluginDependencyImage.inputs(first).shared)
        assertTrue(fixture.prepare(first) is PluginDependencyResult.Ready)
        val old = fixture.selection(first)
        val complete = completeFiles(cacheRoot(first)).single()
        val completeBytes = complete.readBytes()
        val request = requireNotNull(fixture.preparer.describe(first))
        val oldToken = fixture.preparer.confirm(request)
        val upgraded = fixture.install(version = "1.1.0", entry = "src/main.mjs", extra = mapOf("src/main.mjs" to "import value from 'fixture-dep'; export default value + 1;"))
        assertNotEquals(first.contentHash, upgraded.contentHash)
        assertEquals(digest, PluginDependencyImage.inputs(upgraded).digest)
        assertFalse(fixture.manager.areDependenciesPrepared(upgraded))
        assertNull(fixture.manager.dependencyBindingHash(upgraded))
        failed(fixture.preparer.prepareDependencies(upgraded, oldToken, request.inputDigest), "PLUGIN_CONFIRMATION_REQUIRED")
        assertTrue(fixture.prepare(upgraded) is PluginDependencyResult.Ready)
        val current = fixture.selection(upgraded)
        assertEquals(1, fixture.launches.size)
        assertEquals(old.python, current.python)
        assertNotEquals(old.image, current.image)
        assertNotEquals(old.bindingHash, current.bindingHash)
        assertArrayEquals(completeBytes, complete.readBytes())
        assertEquals("import value from 'fixture-dep'; export default value + 1;", File(current.image, "src/main.mjs").readText())
        assertEquals(File(current.python.parentFile, "node_modules"), File(current.image.parentFile.parentFile, "node_modules"))
    }

    @Test fun pipUpgradeKeepsTheOriginalConsoleScriptPathAndDoesNotReinstall() = runBlocking<Unit> {
        fixture.onStart = { launch ->
            val target = launch.command[launch.command.indexOf("--target") + 1]
            File(target, "bin/fixture").apply { parentFile.mkdirs(); writeText("#!$target/bin/python3\n") }
            DependencyFakeProcess()
        }
        val first = fixture.install(tool = "pip")
        assertTrue(fixture.prepare(first) is PluginDependencyResult.Ready)
        val original = fixture.selection(first)
        val originalDigest = PluginDependencyImage.inputs(first).digest
        val script = File(original.python, "bin/fixture").readText()
        val upgraded = fixture.install(tool = "pip", version = "1.1.0", extra = mapOf("src/main.py" to "import fixture_dep\nvalue = 2\n"))
        assertEquals(originalDigest, PluginDependencyImage.inputs(upgraded).digest)
        assertTrue(fixture.prepare(upgraded) is PluginDependencyResult.Ready)
        val selected = fixture.selection(upgraded)
        assertEquals(1, fixture.launches.size)
        assertEquals(original.python, selected.python)
        assertEquals(script, File(selected.python, "bin/fixture").readText())
        assertTrue(script.contains(selected.python.path))
        assertNotEquals(original.image, selected.image)
    }

    @Test fun nestedOrdinaryPipRequirementsAreCopiedAtTheInstallerCwd() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip", input = "deps/runtime/requirements.txt")
        assertTrue(PluginDependencyImage.inputs(capture).shared)
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val launch = fixture.launches.single()
        assertEquals("deps/runtime/requirements.txt", launch.command.last())
        assertEquals("fixture-dep==1.0.0\n", File(launch.workingDirectory, launch.command.last()).readText())
        val output = launch.command[launch.command.indexOf("--target") + 1]
        assertEquals(fixture.selection(capture).python.path, output)
        assertEquals(File(launch.workingDirectory, "python"), File(output))
    }

    @Test fun packageLockAndPrimaryDeclarationEachInvalidateReuse() = runBlocking<Unit> {
        val original = fixture.install(lock = true)
        assertTrue(fixture.prepare(original) is PluginDependencyResult.Ready)
        val originalDigest = PluginDependencyImage.inputs(original).digest
        val lockChange = fixture.install(version = "1.1.0", lock = true, extra = mapOf("package-lock.json" to
            """{"name":"fixture-dependencies","version":"1.0.0","lockfileVersion":3,"packages":{},"fixture":2}"""))
        assertNotEquals(originalDigest, PluginDependencyImage.inputs(lockChange).digest)
        assertTrue(fixture.prepare(lockChange) is PluginDependencyResult.Ready)
        val lockDigest = PluginDependencyImage.inputs(lockChange).digest
        val inputChange = fixture.install(version = "1.2.0", lock = true, extra = mapOf("package.json" to
            """{"dependencies":{"fixture-dep":"2.0.0"}}"""))
        assertNotEquals(lockDigest, PluginDependencyImage.inputs(inputChange).digest)
        assertTrue(fixture.prepare(inputChange) is PluginDependencyResult.Ready)
        assertEquals(3, fixture.launches.size)
        assertEquals(3, completeFiles(cacheRoot(inputChange)).size)
    }

    @Test fun sameProfileIdWithChangedConfigurationCannotReuseTheOldTarget() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val original = fixture.selection(capture)
        fixture.localProfile = fixture.localProfile.copy(env = mapOf("CACHE_TEST" to "new"), extraArgs = listOf("--kill-on-exit"))
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val changed = fixture.selection(capture)
        assertNotEquals(original.target, changed.target)
        assertNotEquals(original.python.parentFile, changed.python.parentFile)
        assertEquals(2, fixture.launches.size)
        assertEquals(fixture.localProfile, fixture.launches.last().profile)
    }

    @Test fun replacingRootfsAtTheSamePathWithTheSameMarkerInvalidatesReuse() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val original = fixture.selection(capture)
        val marker = File(fixture.rootfs, ".installed").readText()
        Files.move(fixture.rootfs.toPath(), File(temp.root, "retained-old-rootfs").toPath())
        fixture.rootfs.mkdirs()
        File(fixture.rootfs, ".installed").writeText(marker)
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        assertNotEquals(original.target, fixture.selection(capture).target)
        assertNotEquals(original.python, fixture.selection(capture).python)
        assertEquals(2, fixture.launches.size)
    }

    @Test fun switchingAwayAndBackInvalidatesAnAlreadyConfirmedTarget() = runBlocking<Unit> {
        val capture = fixture.install()
        val request = requireNotNull(fixture.preparer.describe(capture))
        val token = fixture.preparer.confirm(request)
        val original = fixture.localProfile
        fixture.localProfile = original.copy(id = "another-container")
        fixture.localProfile = original
        failed(fixture.preparer.prepareDependencies(capture, token, request.inputDigest), "PLUGIN_DEPENDENCY_TARGET_CHANGED")
        assertTrue(fixture.launches.isEmpty())
        assertFalse(fixture.manager.areDependenciesPrepared(capture))
    }

    @Test fun rootfsMarkerReplacementAfterConfirmationCannotStartAnInstaller() = runBlocking<Unit> {
        val capture = fixture.install()
        val request = requireNotNull(fixture.preparer.describe(capture))
        val token = fixture.preparer.confirm(request)
        File(fixture.rootfs, ".installed").writeText("fixture-install-2")
        failed(fixture.preparer.prepareDependencies(capture, token, request.inputDigest), "PLUGIN_DEPENDENCY_TARGET_CHANGED")
        assertTrue(fixture.launches.isEmpty())
        assertTrue(completeFiles(cacheRoot(capture)).isEmpty())
    }

    @Test fun aDifferentInstallationSourceDoesNotReuseTheSamePluginIdsCache() = runBlocking<Unit> {
        val original = fixture.install(source = PluginInstallOrigin(PluginInstallOriginKind.DEVELOPMENT, sourceId = "source-one"))
        assertTrue(fixture.prepare(original) is PluginDependencyResult.Ready)
        val previous = fixture.selection(original).python
        val originalDigest = PluginDependencyImage.inputs(original).digest
        val other = fixture.install(version = "1.1.0", source = PluginInstallOrigin(PluginInstallOriginKind.DEVELOPMENT, sourceId = "source-two"))
        assertEquals(originalDigest, PluginDependencyImage.inputs(other).digest)
        assertTrue(fixture.prepare(other) is PluginDependencyResult.Ready)
        assertEquals(2, fixture.launches.size)
        assertNotEquals(previous, fixture.selection(other).python)
    }

    @Test fun localPackagesWithTheSameIdAndDependenciesButDifferentRepositoriesDoNotShareCache() = runBlocking<Unit> {
        val original = fixture.install(repository = "https://example.com/first/plugin")
        val digest = PluginDependencyImage.inputs(original).digest
        assertTrue(fixture.prepare(original) is PluginDependencyResult.Ready)
        val previous = fixture.selection(original).python
        val other = fixture.install(version = "1.1.0", repository = "https://example.com/second/plugin")
        assertEquals(digest, PluginDependencyImage.inputs(other).digest)
        assertEquals(original.id, other.id)
        assertEquals(original.manifest.publisher, other.manifest.publisher)
        assertNotEquals(original.manifest.repository, other.manifest.repository)
        assertTrue(fixture.prepare(other) is PluginDependencyResult.Ready)
        assertEquals(2, fixture.launches.size)
        assertNotEquals(previous, fixture.selection(other).python)
    }

    @Test fun nonordinaryNpmDeclarationsRetainImageCwdAndBindTheEntireContent() = runBlocking<Unit> {
        val declarations = listOf(
            """{"scripts":{"postinstall":"node src/main.cjs"},"dependencies":{"fixture-dep":"1.0.0"}}""",
            """{"workspaces":["packages/*"],"dependencies":{"fixture-dep":"1.0.0"}}""",
            """{"dependencies":{"fixture-dep":"file:local"}}""",
            """{"dependencies":{"fixture-dep":"link:local"}}""",
            """{"dependencies":{"fixture-dep":"git+https://example.test/repo.git"}}""",
            """{"overrides":{"fixture-dep":"file:local"}}"""
        )
        for (declaration in declarations) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val first = local.install(extra = mapOf("package.json" to declaration))
                val inputs = PluginDependencyImage.inputs(first)
                assertFalse(declaration, inputs.shared)
                assertTrue(local.prepare(first) is PluginDependencyResult.Ready)
                assertEquals(local.selection(first).image.path, local.launches.single().workingDirectory)
                assertTrue(File(local.selection(first).image, "node_modules").isDirectory)
                val second = local.install(version = "1.1.0", extra = mapOf("package.json" to declaration, "src/main.cjs" to "module.exports = 2;"))
                assertNotEquals(inputs.digest, PluginDependencyImage.inputs(second).digest)
                assertTrue(local.prepare(second) is PluginDependencyResult.Ready)
                assertEquals(2, local.launches.size)
            } finally { local.close() }
        }
    }

    @Test fun customCommandsAndPipIncludesOrLocalReferencesBindTheEntireContent() = runBlocking<Unit> {
        val cases = listOf("-r nested.txt\n", "-c constraints.txt\n", "./local-package\n", "fixture-dep @ file:///tmp/local.whl\n", "fixture.whl\n")
        for (declaration in cases) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val first = local.install(tool = "pip", extra = mapOf("requirements.txt" to declaration, "nested.txt" to "fixture-dep==1\n"))
                assertFalse(PluginDependencyImage.inputs(first).shared)
                val firstDigest = PluginDependencyImage.inputs(first).digest
                assertTrue(local.prepare(first) is PluginDependencyResult.Ready)
                assertEquals(local.selection(first).image.path, local.launches.single().workingDirectory)
                val next = local.install(tool = "pip", version = "1.1.0", extra = mapOf("requirements.txt" to declaration, "nested.txt" to "fixture-dep==2\n"))
                assertNotEquals(firstDigest, PluginDependencyImage.inputs(next).digest)
                assertTrue(local.prepare(next) is PluginDependencyResult.Ready)
                assertEquals(2, local.launches.size)
            } finally { local.close() }
        }
        val custom = fixture.install(command = listOf("node", "src/main.cjs", "--custom"))
        assertFalse(PluginDependencyImage.inputs(custom).shared)
        assertTrue(fixture.prepare(custom) is PluginDependencyResult.Ready)
        assertEquals(fixture.selection(custom).image.path, fixture.launches.single().workingDirectory)
    }

    @Test fun packagedPipWheelsArchivesAndBareDirectoriesRetainTheWholeInstallImage() = runBlocking<Unit> {
        for (reference in listOf("fixture_dep-1.0-py3-none-any.whl", "fixture_dep-1.0.tar.gz", "fixture_dep-1.0.tgz", "fixture_dep-1.0.tar.bz2", "local_package")) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val artifact = if (reference == "local_package") "$reference/setup.py" else reference
                val first = local.install(tool = "pip", extra = mapOf("requirements.txt" to "$reference\n", artifact to "local source"))
                val firstDigest = PluginDependencyImage.inputs(first).digest
                assertFalse(reference, PluginDependencyImage.inputs(first).shared)
                assertTrue(local.prepare(first) is PluginDependencyResult.Ready)
                val launch = local.launches.single()
                assertEquals(local.selection(first).image.path, launch.workingDirectory)
                assertEquals("local source", File(launch.workingDirectory, artifact).readText())
                val second = local.install(tool = "pip", version = "1.1.0", extra = mapOf("requirements.txt" to "$reference\n", artifact to "different local source"))
                assertNotEquals(firstDigest, PluginDependencyImage.inputs(second).digest)
                assertTrue(local.prepare(second) is PluginDependencyResult.Ready)
                assertEquals(2, local.launches.size)
            } finally { local.close() }
        }
    }

    @Test fun halfWrittenBindingWithMatchingInputCanResumeAfterANewNativeConfirmation() = runBlocking<Unit> {
        for (tamper in listOf(false, true)) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val capture = local.install()
                assertTrue(local.prepare(capture) is PluginDependencyResult.Ready)
                val old = local.selection(capture)
                val registryBytes = local.registryFile.readBytes()
                val complete = completeFiles(local.manager.dependencyCacheDirectory(capture)).single()
                val completeBytes = complete.readBytes()
                local.localProfile = local.localProfile.copy(env = mapOf("OTHER_TARGET" to "yes"))
                val target = local.runtime.captureDependencyTarget()
                val inputs = PluginDependencyImage.inputs(capture)
                val store = PluginDependencyStore(local.manager.dependencyCacheDirectory(capture))
                val generation = store.create(store.key(capture, inputs, target), inputs)
                store.prepareInstallInputs(capture, generation, inputs)
                store.complete(capture, generation, inputs, target)
                val half = store.bind(capture, generation, inputs, target)
                Files.delete(File(half.directory, "dependency-binding.json").toPath())
                if (tamper) File(half.directory, "prepared-input.sha256").writeText("0".repeat(64))
                assertEquals(old.bindingHash, local.manager.dependencyBindingHash(capture))
                assertArrayEquals(registryBytes, local.registryFile.readBytes())
                val result = local.prepare(capture)
                if (tamper) {
                    assertTrue(result is PluginDependencyResult.Failed)
                    assertEquals(old.bindingHash, local.manager.dependencyBindingHash(capture))
                    assertArrayEquals(registryBytes, local.registryFile.readBytes())
                    assertFalse(File(half.directory, "dependency-binding.json").exists())
                } else {
                    assertTrue(result is PluginDependencyResult.Ready)
                    assertEquals(half.bindingHash, local.manager.dependencyBindingHash(capture))
                    assertTrue(File(half.directory, "dependency-binding.json").isFile)
                }
                assertEquals(1, local.launches.size)
                assertArrayEquals(completeBytes, complete.readBytes())
                assertEquals(2, completeFiles(local.manager.dependencyCacheDirectory(capture)).size)
            } finally { local.close() }
        }
    }

    @Test fun cancelledReuseImageCopyLeavesNoPartialImageAndANewConfirmationCanRetry() = runBlocking<Unit> {
        val first = fixture.install()
        assertTrue(fixture.prepare(first) is PluginDependencyResult.Ready)
        val original = fixture.selection(first)
        val complete = completeFiles(cacheRoot(first)).single()
        val completeBytes = complete.readBytes()
        val upgraded = fixture.install(version = "1.1.0", extra = mapOf("src/main.cjs" to "module.exports = 2;"))
        val registryBytes = fixture.registryFile.readBytes()
        val store = PluginDependencyStore(cacheRoot(upgraded))
        val target = fixture.runtime.captureDependencyTarget()
        val inputs = PluginDependencyImage.inputs(upgraded)
        val reused = requireNotNull(store.find(store.key(upgraded, inputs, target), inputs, target))
        var files = 0
        val cancelled = PluginCapture(upgraded.record, upgraded.manifest, upgraded.content, upgraded.installDir,
            { upgraded.checkCurrent() }, {
                upgraded.checkActive()
                if (++files == 3) throw kotlinx.coroutines.CancellationException("source changed during image copy")
            })
        try {
            store.prepareImage(cancelled, reused)
            fail("expected cancelled image copy")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertFalse(reused.image(upgraded).exists())
        assertTrue(File(reused.directory, "images").listFiles()!!.none { it.name.startsWith(".image-") })
        assertArrayEquals(completeBytes, complete.readBytes())
        assertArrayEquals(registryBytes, fixture.registryFile.readBytes())
        assertNull(fixture.manager.dependencyBindingHash(upgraded))
        assertTrue(fixture.prepare(upgraded) is PluginDependencyResult.Ready)
        assertEquals(1, fixture.launches.size)
        assertEquals(original.python, fixture.selection(upgraded).python)
        assertTrue(reused.image(upgraded).isDirectory)
    }

    @Test fun closingTheRuntimeBeforeRegistrySelectionCannotPublishReady() = runBlocking<Unit> {
        val capture = fixture.install()
        val root = cacheRoot(capture)
        val closed = AtomicBoolean()
        fixture.onTargetCheck = {
            if (File(root, "bindings").listFiles()?.any { File(it, "dependency-binding.json").isFile } == true && closed.compareAndSet(false, true)) {
                fixture.runtime.close()
            }
        }
        failed(fixture.prepare(capture), "PLUGIN_CLOSED")
        assertTrue(closed.get())
        assertFalse(fixture.manager.areDependenciesPrepared(capture))
        assertNull(fixture.manager.dependencyBindingHash(capture))
        assertNull(PluginRegistryStore(fixture.registryFile).load().single().dependencyBindingHash)
        assertEquals(1, fixture.launches.size)
    }

    @Test fun failedNewTargetPreparationPreservesThePreviousCompleteSelection() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val old = fixture.selection(capture)
        val complete = completeFiles(cacheRoot(capture)).single()
        val completeBytes = complete.readBytes()
        fixture.localProfile = fixture.localProfile.copy(env = mapOf("NEW_TARGET" to "yes"))
        fixture.onStart = { DependencyFakeProcess(exitCode = 2) }
        failed(fixture.prepare(capture), "PLUGIN_DEPENDENCY_FAILED")
        assertEquals(old.bindingHash, fixture.manager.dependencyBindingHash(capture))
        assertEquals(old, fixture.selection(capture))
        assertArrayEquals(completeBytes, complete.readBytes())
        assertEquals(1, completeFiles(cacheRoot(capture)).size)
    }

    @Test fun sourceRevocationDuringInstallationClosesTheProcessWithoutPublishing() = runBlocking<Unit> {
        val capture = fixture.install()
        val root = cacheRoot(capture)
        val process = DependencyFakeProcess(initiallyAlive = true)
        fixture.onStart = { process }
        val preparation = async(Dispatchers.IO) { fixture.prepare(capture) }
        try {
            assertTrue(withContext(Dispatchers.IO) { process.waiting.await(5, TimeUnit.SECONDS) })
            fixture.manager.disable(capture.id)
            assertTrue(withTimeout(10_000) { preparation.await() } is PluginDependencyResult.Failed)
            assertFalse(process.isAlive)
            assertTrue(process.inputClosed.get())
            assertTrue(completeFiles(root).isEmpty())
            assertNull(fixture.manager.plugins.value.single().record.dependencyBindingHash)
        } finally { process.destroy() }
    }

    @Test fun aFailedFinalBindingRecheckRollsBackTheRegistrySelection() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val old = fixture.selection(capture)
        val bytes = fixture.registryFile.readBytes()
        fixture.localProfile = fixture.localProfile.copy(extraArgs = listOf("--new-configuration"))
        val target = fixture.runtime.captureDependencyTarget()
        val inputs = PluginDependencyImage.inputs(capture)
        val store = PluginDependencyStore(cacheRoot(capture))
        val generation = store.create(store.key(capture, inputs, target), inputs)
        store.prepareInstallInputs(capture, generation, inputs)
        store.complete(capture, generation, inputs, target)
        val next = store.bind(capture, generation, inputs, target)
        var checks = 0
        val result = fixture.manager.markDependenciesPrepared(capture, bindingHash = next.bindingHash) {
            if (++checks == 2) throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "changed at registry commit")
        }
        assertTrue(result is PluginOperationResult.Failure)
        assertEquals(2, checks)
        assertEquals(old.bindingHash, fixture.manager.dependencyBindingHash(capture))
        assertArrayEquals(bytes, fixture.registryFile.readBytes())
        assertEquals(old.bindingHash, PluginRegistryStore(fixture.registryFile).load().single().dependencyBindingHash)
    }

    @Test fun dependencyBindingAndCompletionTamperingAreRejectedWithoutReinstalling() = runBlocking<Unit> {
        for (name in listOf("dependency-binding.json", "generation-complete.json")) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val capture = local.install()
                assertTrue(local.prepare(capture) is PluginDependencyResult.Ready)
                val selected = local.selection(capture)
                val descriptor = if (name == "dependency-binding.json") File(selected.directory, name) else File(selected.python.parentFile, name)
                descriptor.appendText(" ")
                assertTrue(local.prepare(capture) is PluginDependencyResult.Failed)
                assertEquals(1, local.launches.size)
                assertEquals(selected.bindingHash, local.manager.dependencyBindingHash(capture))
            } finally { local.close() }
        }
    }

    @Test fun descriptorSymlinkAndGenerationRootSymlinkNeverFollowExternalTrees() = runBlocking<Unit> {
        for (rootLink in listOf(false, true)) {
            val local = PluginDependencyTestFixture(temp.newFolder())
            try {
                val capture = local.install()
                assertTrue(local.prepare(capture) is PluginDependencyResult.Ready)
                val selected = local.selection(capture)
                if (rootLink) {
                    val generation = selected.python.parentFile
                    val retained = File(generation.parentFile, "retained-generation")
                    Files.move(generation.toPath(), retained.toPath())
                    Files.createSymbolicLink(generation.toPath(), retained.toPath())
                } else {
                    val descriptor = File(selected.directory, "dependency-binding.json")
                    val outside = File(local.rootfs, "outside-descriptor").apply { writeBytes(descriptor.readBytes()) }
                    Files.delete(descriptor.toPath())
                    Files.createSymbolicLink(descriptor.toPath(), outside.toPath())
                }
                assertTrue(local.prepare(capture) is PluginDependencyResult.Failed)
                assertEquals(1, local.launches.size)
                assertEquals(selected.bindingHash, local.manager.dependencyBindingHash(capture))
            } finally { local.close() }
        }
    }

    @Test fun chrootWithoutACurrentCapturedSourceCannotEvenReadTheProotCache() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val binding = fixture.manager.dependencyBindingHash(capture)
        fixture.localProfile = fixture.localProfile.copy(localRuntime = LocalContainerRuntime.CHROOT)
        try {
            fixture.preparer.describe(capture)
            fail("a CHROOT source capture is required before cache lookup")
        } catch (error: PluginProcessException) { assertEquals("PLUGIN_CONTEXT_REQUIRED", error.code) }
        assertEquals(1, fixture.launches.size)
        assertEquals(binding, fixture.manager.dependencyBindingHash(capture))
    }

    @Test(timeout = 20_000) fun invocationWaitsUntilTheCompleteBindingHasBeenAtomicallySelected() = runBlocking<Unit> {
        val capture = fixture.install()
        val root = cacheRoot(capture)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hold = AtomicBoolean(true)
        val process = PluginFakeProcess()
        fixture.onTargetCheck = {
            if (File(root, "bindings").listFiles()?.any { File(it, "dependency-binding.json").isFile } == true && hold.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val preparation = async(Dispatchers.IO) { fixture.prepare(capture) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            assertFalse(fixture.manager.areDependenciesPrepared(capture))
            assertEquals(1, fixture.launches.size)
            fixture.onStart = { process }
            val invocation = async(start = CoroutineStart.UNDISPATCHED) { invoke(capture) }
            assertFalse(invocation.isCompleted)
            assertEquals(1, fixture.launches.size)
            release.countDown()
            assertTrue(withTimeout(10_000) { preparation.await() } is PluginDependencyResult.Ready)
            answer(process, process.message())
            assertEquals(JsonPrimitive("done"), withTimeout(5_000) { invocation.await() })
            assertEquals(2, fixture.launches.size)
            assertEquals(fixture.selection(capture).image.path, fixture.launches.last().workingDirectory)
        } finally { release.countDown(); process.destroy() }
    }

    @Test(timeout = 20_000) fun preparationWaitsForAnActiveInvocationBeforeRetiringItsProcess() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip")
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val process = PluginFakeProcess()
        val started = CompletableDeferred<Unit>()
        fixture.onStart = { started.complete(Unit); process }
        val invocation = async { invoke(capture) }
        try {
            withTimeout(5_000) { started.await() }
            val request = process.message()
            val preparation = async(start = CoroutineStart.UNDISPATCHED) { fixture.prepare(capture) }
            assertFalse(preparation.isCompleted)
            assertTrue(process.isAlive)
            assertEquals(fixture.selection(capture).python.path, fixture.launches.last().environment["PYTHONPATH"])
            answer(process, request)
            assertEquals(JsonPrimitive("done"), invocation.await())
            assertTrue(withTimeout(10_000) { preparation.await() } is PluginDependencyResult.Ready)
            assertEquals(2, fixture.launches.size)
            assertFalse(process.isAlive)
        } finally { process.destroy() }
    }

    @Test(timeout = 20_000) fun cancellingPreparationWhileWaitingLeavesThePendingInvocationAlive() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip")
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val target = fixture.runtime.captureDependencyTarget()
        val preparationEntered = CompletableDeferred<Unit>()
        val preparationRan = AtomicBoolean()
        val checkedTarget = PluginDependencyTarget(target.profile, target.rootIdentity) {
            target.checkCurrent()
            preparationEntered.complete(Unit)
        }
        val process = PluginFakeProcess()
        fixture.onStart = { process }
        val invocation = async { invoke(capture) }
        try {
            val request = process.message()
            withContext(Dispatchers.IO) {
                val preparation = async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.runtime.withDependencyPreparation(capture, checkedTarget) { preparationRan.set(true) }
                }
                withTimeout(5_000) { preparationEntered.await() }
                assertFalse(preparation.isCompleted)
                assertFalse(preparationRan.get())
                assertTrue(process.isAlive)
                withTimeout(5_000) { preparation.cancelAndJoin() }
                assertTrue(preparation.isCancelled)
                assertFalse(preparationRan.get())
                assertTrue(process.isAlive)
            }
            answer(process, request)
            assertEquals(JsonPrimitive("done"), withTimeout(5_000) { invocation.await() })
            assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
            assertEquals(2, fixture.launches.size)
            assertFalse(process.isAlive)
        } finally { process.destroy() }
    }

    @Test(timeout = 20_000) fun preparationAllowsStreamControlsAndWaitsUntilEveryInvocationFinishes() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip")
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val target = fixture.runtime.captureDependencyTarget()
        val preparationEntered = CompletableDeferred<Unit>()
        val preparationRan = AtomicBoolean()
        val checkedTarget = PluginDependencyTarget(target.profile, target.rootIdentity) {
            target.checkCurrent()
            preparationEntered.complete(Unit)
        }
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val runtime = binaryRuntime(pipe, process)
        val source = context()
        val runtimeSpec = requireNotNull(capture.content.runtime)
        val empty = JsonObject(emptyMap())
        try {
            withContext(Dispatchers.IO) {
                val stream = async { runtime.invokeStream(capture, runtimeSpec, "run", empty, source, { _, _ -> empty }, method = "tool.invoke").collect { } }
                withTimeout(5_000) { pipe.authenticate() }
                val long = withTimeout(5_000) { pipe.receive() }
                assertEquals(BinaryFrameType.REQ, long.type)
                val control = async { runtime.invoke(capture, runtimeSpec, "run", buildJsonObject { put("op", "status") }, source, { _, _ -> empty }) }
                val short = withTimeout(5_000) { pipe.receive() }
                assertEquals(BinaryFrameType.REQ, short.type)
                assertNotEquals(long.streamId, short.streamId)
                val preparation = async(start = CoroutineStart.UNDISPATCHED) {
                    runtime.withDependencyPreparation(capture, checkedTarget) { preparationRan.set(true) }
                }
                withTimeout(5_000) { preparationEntered.await() }
                assertFalse(preparation.isCompleted)
                assertFalse(preparationRan.get())
                assertTrue(process.isAlive)
                val stop = async { runtime.invoke(capture, runtimeSpec, "run", buildJsonObject { put("op", "stop") }, source, { _, _ -> empty }) }
                val stopping = withTimeout(5_000) { pipe.receive() }
                assertEquals(BinaryFrameType.REQ, stopping.type)
                assertNotEquals(long.streamId, stopping.streamId)
                assertNotEquals(short.streamId, stopping.streamId)
                val params = PluginBinaryCodec.decodeMeta(stopping.meta)["params"] as JsonObject
                assertEquals(JsonPrimitive("stop"), (params["args"] as JsonObject)["op"])
                pipe.send(BinaryFrameType.RESP, stopping.streamId, buildJsonObject { put("result", "stopped") })
                assertEquals(JsonPrimitive("stopped"), withTimeout(5_000) { stop.await() })
                pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "running") })
                assertEquals(JsonPrimitive("running"), withTimeout(5_000) { control.await() })
                assertFalse(stream.isCompleted)
                assertFalse(preparation.isCompleted)
                assertFalse(preparationRan.get())
                assertTrue(process.isAlive)
                pipe.send(BinaryFrameType.STREAM_END, long.streamId)
                withTimeout(5_000) { stream.await() }
                withTimeout(5_000) { preparation.await() }
                assertTrue(preparationRan.get())
                assertEquals(2, fixture.launches.size)
                assertFalse(process.isAlive)
            }
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close(); process.destroy() }
    }

    @Test(timeout = 20_000) fun preparationRejectsARunningCallbackAfterItsInvocationReturnsWithoutCancellingIt() = runBlocking<Unit> {
        val manifest = PluginCoreFixtures.manifest(runtime = """{"type":"javascript","entry":"main.js","resident":true}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(manifest, listOf("main.js" to "// fixture".toByteArray())))
        val capture = PluginCoreFixtures.activate(fixture.manager)
        val target = fixture.runtime.captureDependencyTarget()
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val runtime = binaryRuntime(pipe, process)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean()
        val preparationRan = AtomicBoolean()
        val empty = JsonObject(emptyMap())
        try {
            val invocation = async {
                runtime.invoke(capture, requireNotNull(capture.content.runtime), "run", empty, context(), { _, _ ->
                    entered.complete(Unit)
                    try { finish.await(); JsonPrimitive("original-source") }
                    finally { if (!finish.isCompleted) cancelled.set(true) }
                })
            }
            withTimeout(5_000) { pipe.authenticate() }
            val request = withTimeout(5_000) { pipe.receive() }
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info") })
            withTimeout(5_000) { entered.await() }
            pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("result", "done") })
            assertEquals(JsonPrimitive("done"), withTimeout(5_000) { invocation.await() })
            val error = runCatching {
                runtime.withDependencyPreparation(capture, target) { preparationRan.set(true) }
            }.exceptionOrNull()
            assertTrue(error is PluginProcessException)
            assertEquals("PLUGIN_BUSY", (error as PluginProcessException).code)
            assertFalse(preparationRan.get())
            assertTrue(process.isAlive)
            assertFalse(cancelled.get())
            finish.complete(Unit)
            val response = withTimeout(5_000) { pipe.receive() }
            assertEquals(BinaryFrameType.RESP, response.type)
            assertEquals(0x80000001u, response.streamId)
            assertEquals(JsonPrimitive("original-source"), PluginBinaryCodec.decodeMeta(response.meta)["result"])
            assertFalse(cancelled.get())
            assertTrue(process.isAlive)
            assertEquals(1, fixture.launches.size)
        } finally { finish.complete(Unit); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close(); process.destroy() }
    }

    @Test fun invocationRechecksTheRootfsIdentityEvenWhenTheProfileIdIsUnchanged() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        File(fixture.rootfs, ".installed").writeText("new-generation")
        try {
            invoke(capture)
            fail("the old target cannot execute a prepared generation")
        } catch (error: PluginProcessException) { assertEquals("PLUGIN_IMAGE_CHANGED", error.code) }
        assertEquals(1, fixture.launches.size)
    }
}
