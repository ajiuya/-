package com.aicode.feature.plugin.data

import com.aicode.feature.plugin.domain.PluginCoreFixtures
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDevPackageBuilderTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun customLimitsAcceptTheExactFileAndTotalBudgetsAndMatchTheReader() = runBlocking {
        val source = temporary.newFolder("bounded-source")
        File(source, "plugin.json").writeText("{}")
        File(source, "a.bin").writeBytes(ByteArray(32))
        File(source, "b.bin").writeBytes(ByteArray(32))
        val target = File(temporary.root, "bounded.zip")
        val limits = PluginPackageReader.Limits(maxArchiveBytes = 4096, maxEntries = 3, maxEntryBytes = 32, maxTotalBytes = 66)
        PluginDevPackageBuilder.zip(source, target, limits)
        val archiveBytes = target.length()
        val extracted = target.inputStream().use {
            PluginPackageReader(limits).read(it, File(temporary.root, "bounded-package"))
        } as PackageReadResult.Ok
        assertEquals(PluginFiles.hashTree(source, limits), extracted.pkg.fileHashes)
        for (rejectedLimit in listOf(limits.copy(maxEntries = 2), limits.copy(maxEntryBytes = 31),
            limits.copy(maxTotalBytes = 65), limits.copy(maxArchiveBytes = archiveBytes - 1))) {
            val failure = runCatching { PluginDevPackageBuilder.zip(source, target, rejectedLimit) }.exceptionOrNull()
            assertTrue("Limit must reject directory package: $rejectedLimit", failure is IllegalArgumentException)
            assertFalse("Rejected archive must be removed", target.exists())
        }
    }
    @Test fun defaultDirectoryPackagesAboveOldFileEntryAndTotalBudgetsLoadUnchanged() = runBlocking {
        val source = temporary.newFolder("large-source")
        File(source, "plugin.json").writeText(PluginCoreFixtures.manifest(contributions = ""))
        repeat(8) { index -> PluginPackageLimitFixtures.sizedFile(File(source, "payload/$index.bin"), 4L * 1024 * 1024 + 1) }
        repeat(592) { index -> File(source, "payload/small$index.bin").writeBytes(byteArrayOf(1)) }
        val target = File(temporary.root, "large.zip")
        PluginDevPackageBuilder.zip(source, target)
        val result = target.inputStream().use { PluginPackageReader().read(it, File(temporary.root, "large-package")) }
        assertTrue("Directory package must be accepted unchanged: $result", result is PackageReadResult.Ok)
        val extracted = (result as PackageReadResult.Ok).pkg
        assertEquals(601, extracted.fileHashes.size)
        assertEquals(4L * 1024 * 1024 + 1, File(extracted.dir, "payload/0.bin").length())
        assertTrue(extracted.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } > 32L * 1024 * 1024)
        assertEquals(PluginFiles.hashTree(source), extracted.fileHashes)
    }
    @Test fun compressedArchiveLimitRejectsPayloadAndRemovesThePartialArchive() = runBlocking {
        val source = temporary.newFolder("archive-limit-source")
        File(source, "plugin.json").writeText("{}")
        File(source, "payload.bin").writeBytes(ByteArray(16 * 1024).also { Random(7).nextBytes(it) })
        val target = File(temporary.root, "archive-limit.zip")
        val limits = PluginPackageReader.Limits(
            maxArchiveBytes = 1024,
            maxEntries = 2,
            maxEntryBytes = 16 * 1024,
            maxTotalBytes = 16 * 1024 + 2
        )
        val failure = runCatching { PluginDevPackageBuilder.zip(source, target, limits) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("development archive limit", failure?.message)
        assertFalse(target.exists())
    }
    @Test fun directorySingleFileLimitUsesTheBytesActuallyReadAndRemovesTheArchive() = runBlocking {
        val source = temporary.newFolder("oversized-source")
        File(source, "plugin.json").writeText("{}")
        PluginPackageLimitFixtures.sizedFile(File(source, "large.bin"), 32L * 1024 * 1024 + 1)
        val target = File(temporary.root, "oversized.zip")
        val failure = runCatching { PluginDevPackageBuilder.zip(source, target) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("development entry byte limit", failure?.message)
        assertFalse(target.exists())
    }
    @Test fun developmentDirectoryUsesTheRealPackageLayoutAndSkipsBuildDependencies() = runBlocking {
        val source = temporary.newFolder("source")
        File(source, "plugin.json").writeText("{}")
        File(source, "pages").mkdir()
        File(source, "pages/index.html").writeText("<html>test</html>")
        File(source, "node_modules").mkdir()
        File(source, "node_modules/ignored.js").writeText("ignored")
        val target = temporary.newFile("package.zip")
        PluginDevPackageBuilder.zip(source, target)
        ZipFile(target).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertEquals(listOf("pages/index.html", "plugin.json"), names)
            assertFalse(names.any { it.contains("node_modules") })
            assertEquals("<html>test</html>", zip.getInputStream(zip.getEntry("pages/index.html")).bufferedReader().readText())
        }
    }
    @Test fun developmentSymlinksCannotLeakFilesOutsideTheDirectory() = runBlocking {
        val source = temporary.newFolder("links")
        val outside = temporary.newFile("outside.txt").apply { writeText("private") }
        Files.createSymbolicLink(File(source, "leak.txt").toPath(), outside.toPath())
        val target = temporary.newFile("links.zip")
        var rejected = false
        try { PluginDevPackageBuilder.zip(source, target) } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertFalse(target.exists())
        assertEquals("private", outside.readText())
    }
    @Test fun symlinkTargetsAndTargetsInsideTheSourceAreNotOpenedOrDeleted() = runBlocking {
        val source = temporary.newFolder("target-source")
        File(source, "plugin.json").writeText("{}")
        val outside = temporary.newFile("target-outside").apply { writeText("keep") }
        val target = File(temporary.root, "target-link.zip")
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        assertTrue(runCatching { PluginDevPackageBuilder.zip(source, target) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals("keep", outside.readText())
        val inside = File(source, "inside.zip").apply { writeText("user-owned") }
        assertTrue(runCatching { PluginDevPackageBuilder.zip(source, inside) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("user-owned", inside.readText())
    }
    @Test fun targetOutsideSourceDoesNotBecomeAPackageEntry() = runBlocking {
        val source = temporary.newFolder("clean")
        File(source, "plugin.json").writeText("{}")
        val target = temporary.newFile("external.zip")
        PluginDevPackageBuilder.zip(source, target)
        ZipFile(target).use { assertEquals(listOf("plugin.json"), it.entries().asSequence().map { entry -> entry.name }.toList()) }
    }
    @Test fun rejectsNonDirectorySourceBeforeWritingAnyEntries() = runBlocking {
        val source = temporary.newFile("not-directory")
        var rejected = false
        try { PluginDevPackageBuilder.zip(source, temporary.newFile("rejected.zip")) } catch (_: IllegalStateException) { rejected = true } catch (_: IllegalArgumentException) { rejected = true } catch (_: java.io.IOException) { rejected = true }
        assertTrue(rejected)
    }
}
