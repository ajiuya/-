package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.domain.PluginCapture
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDependencyImageTest {
    @get:Rule val temp = TemporaryFolder()
    private val fixture by lazy { PluginDependencyTestFixture(temp.root) }
    @After fun close() = runBlocking<Unit> { fixture.close() }
    private fun tree(root: File): Map<String, List<Byte>> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes().toList() }
    private fun directory(capture: PluginCapture) = fixture.manager.dependencyDirectory(capture)
    private fun marker(capture: PluginCapture) = File(directory(capture), "prepared-input.sha256")
    private fun generation(capture: PluginCapture) = fixture.selection(capture).python.parentFile
    private fun image(capture: PluginCapture) = fixture.selection(capture).image

    @Test fun enlargedPackagesPrepareImagesWithMoreThan1024DirectoryNodesAndOldByteLimits() = runBlocking<Unit> {
        val payload = "x".repeat(4 * 1024 * 1024 + 1)
        val extra = (0 until 600).associate { index -> "assets/d$index/a/b/c/d/e/file.bin" to "x" } +
            (0 until 8).associate { index -> "payload/$index.bin" to payload }
        val capture = fixture.install(extra = extra)
        assertTrue(capture.record.fileHashes.size > 512)
        assertTrue(capture.installDir.walkTopDown().count() > 1024)
        val result = fixture.prepare(capture)
        assertTrue("Large dependency image must prepare: $result", result is PluginDependencyResult.Ready)
        assertTrue(fixture.manager.areDependenciesPrepared(capture))
        val image = PluginDependencyImage.verify(capture, directory(capture))
        assertEquals(4L * 1024 * 1024 + 1, File(image, "payload/0.bin").length())
        assertTrue(image.walkTopDown().filter { it.isFile }.sumOf { it.length() } > 32L * 1024 * 1024)
        PluginDependencyImage.checkFiles(capture, image, allowNpmOutput = false)
        File(image, "undeclared.bin").writeText("must not be accepted")
        val changed = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.checkFiles(capture, image) }
        assertEquals("PLUGIN_IMAGE_CHANGED", changed.code)
    }

    @Test fun dependencyLockInputKeeps4MiBLimitEvenWhenTheBundleCanHoldALargerFile() = runBlocking<Unit> {
        val capture = fixture.install(lock = true, extra = mapOf("package-lock.json" to " ".repeat(4 * 1024 * 1024 + 1)))
        val failure = assertThrows(java.io.IOException::class.java) { PluginDependencyImage.inputs(capture) }
        assertEquals("read limit", failure.message)
        assertTrue(fixture.launches.isEmpty())
    }

    @Test fun npmCopiesBothCommonJsAndEsModulesIntoThePrivateExecutionImage() = runBlocking<Unit> {
        val capture = fixture.install()
        val before = tree(capture.installDir)
        fixture.onStart = { launch ->
            File(launch.workingDirectory, "node_modules/fixture-dep/index.js").apply {
                parentFile.mkdirs(); writeText("module.exports = 1;")
            }
            DependencyFakeProcess()
        }
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val image = PluginDependencyImage.verify(capture, directory(capture))
        assertEquals(File(generation(capture), "images/${capture.contentHash}"), image)
        assertEquals(before.getValue("src/main.cjs"), File(image, "src/main.cjs").readBytes().toList())
        assertEquals(before.getValue("src/main.mjs"), File(image, "src/main.mjs").readBytes().toList())
        assertTrue(File(generation(capture), "node_modules/fixture-dep/index.js").isFile)
        assertEquals(generation(capture).path, fixture.launches.single().workingDirectory)
        assertEquals(before, tree(capture.installDir))
        assertFalse(File(capture.installDir, "node_modules").exists())
    }

    @Test fun esmEntryUsesTheSamePackageRootImageAndRootNodeModules() = runBlocking<Unit> {
        val capture = fixture.install(entry = "src/main.mjs")
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val image = PluginDependencyImage.verify(capture, directory(capture))
        assertEquals("src/main.mjs", capture.content.runtime!!.command.last())
        assertTrue(File(image, "package.json").isFile)
        assertTrue(File(image.parentFile.parentFile, "node_modules").isDirectory)
        assertTrue(File(image, "src/main.mjs").isFile)
    }

    @Test fun npmWithoutALockUsesInstallAndNeverWritesALockIntoTheBundle() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val command = fixture.launches.single().command
        assertTrue(command.contains("install"))
        assertTrue(command.contains("--package-lock=false"))
        assertFalse(command.contains("ci"))
        assertFalse(File(capture.installDir, "package-lock.json").exists())
    }

    @Test fun aRootPackageLockIsCopiedUnchangedAndSelectsNpmCi() = runBlocking<Unit> {
        val capture = fixture.install(lock = true)
        val original = File(capture.installDir, "package-lock.json").readText()
        assertTrue(PluginDependencyImage.inputs(capture).hasLock)
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val image = PluginDependencyImage.verify(capture, directory(capture))
        assertEquals(original, File(image, "package-lock.json").readText())
        assertEquals(original, File(capture.installDir, "package-lock.json").readText())
        assertTrue(fixture.launches.single().command.contains("ci"))
        assertFalse(fixture.launches.single().command.contains("--package-lock=false"))
    }

    @Test fun pipUsesAPrivateSiblingTargetAndLeavesTheWholeBundleUntouched() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip")
        val before = tree(capture.installDir)
        fixture.onStart = { launch ->
            File(File(launch.command[launch.command.indexOf("--target") + 1]), "fixture_dep/__init__.py").apply {
                parentFile.mkdirs(); writeText("value = 1\n")
            }
            DependencyFakeProcess()
        }
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val launch = fixture.launches.single()
        val target = launch.command.indexOf("--target")
        assertTrue(target >= 0)
        assertEquals(fixture.selection(capture).python.path, launch.command[target + 1])
        assertEquals("requirements.txt", launch.command.last())
        assertTrue(File(fixture.selection(capture).python, "fixture_dep/__init__.py").isFile)
        assertEquals(File(generation(capture), "images/${capture.contentHash}"), PluginDependencyImage.verify(capture, directory(capture)))
        assertEquals(before, tree(capture.installDir))
        assertFalse(File(capture.installDir, "python").exists())
    }

    @Test fun nestedNpmPackageJsonIsRejectedBeforeAnyProcessStarts() = runBlocking<Unit> {
        val capture = fixture.install(input = "nested/package.json")
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.inputs(capture) }
        assertEquals("PLUGIN_DEPENDENCY_INPUT", failure.code)
        assertTrue(fixture.launches.isEmpty())
    }

    @Test fun changingThePreparedInputMarkerRejectsTheImage() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        marker(capture).writeText("0".repeat(64))
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, directory(capture)) }
        assertEquals("PLUGIN_IMAGE_CHANGED", failure.code)
    }

    @Test fun changingOneCopiedModuleRejectsTheWholeImage() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        File(image(capture), "src/main.mjs").appendText("\nchanged")
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, directory(capture)) }
        assertEquals("PLUGIN_IMAGE_CHANGED", failure.code)
    }

    @Test fun anUndeclaredRootFileCannotBeAddedToTheExecutionImage() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        File(image(capture), "injected.js").writeText("module.exports = 1;")
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, directory(capture)) }
        assertEquals("PLUGIN_IMAGE_CHANGED", failure.code)
    }

    @Test fun theNpmOutputRootCannotBeASymlinkToAnotherDirectory() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val dir = directory(capture)
        val output = File(generation(capture), "node_modules")
        Files.delete(output.toPath())
        val outside = temp.newFolder("outside-npm")
        Files.createSymbolicLink(output.toPath(), outside.toPath())
        assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, dir) }
        assertTrue(outside.isDirectory)
    }

    @Test fun thePipOutputRootCannotBeASymlinkToAnotherDirectory() = runBlocking<Unit> {
        val capture = fixture.install(tool = "pip")
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val dir = directory(capture)
        val output = fixture.selection(capture).python
        Files.delete(output.toPath())
        val outside = temp.newFolder("outside-python")
        Files.createSymbolicLink(output.toPath(), outside.toPath())
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, dir) }
        assertEquals("PLUGIN_IMAGE_CHANGED", failure.code)
        assertTrue(outside.isDirectory)
    }

    @Test fun aCopiedBundleWithoutDependencyOutputIsNotConsideredPrepared() = runBlocking<Unit> {
        val capture = fixture.install()
        assertTrue(fixture.prepare(capture) is PluginDependencyResult.Ready)
        val dir = directory(capture)
        Files.delete(File(generation(capture), "node_modules").toPath())
        val failure = assertThrows(PluginProcessException::class.java) { PluginDependencyImage.verify(capture, dir) }
        assertEquals("PLUGIN_IMAGE_CHANGED", failure.code)
    }

    @Test fun replacingOrRemovingALockChangesTheBoundInputDigest() = runBlocking<Unit> {
        val withLock = fixture.install(lock = true)
        val previous = PluginDependencyImage.inputs(withLock).digest
        val withoutLock = fixture.install(version = "1.1.0")
        assertFalse(PluginDependencyImage.inputs(withoutLock).hasLock)
        assertNotEquals(previous, PluginDependencyImage.inputs(withoutLock).digest)
    }
}
