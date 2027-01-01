package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress.Stage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkIndexCacheTest {
    @get:Rule val cache = TemporaryFolder()
    private val indexName = "a".repeat(64) + ".idx"

    @Test fun onlyOwnRegularFilesAreCountedAndDeleted() {
        assertEquals(0L, ApkIndexCache.bytes(cache.root))
        assertEquals(0L, ApkIndexCache.clear(cache.root))
        val dir = cache.newFolder("apk-index")
        val index = File(dir, indexName).apply { writeBytes(ByteArray(71)) }
        val partial = File.createTempFile("building-", ".tmp", dir).apply { writeBytes(ByteArray(24)) }
        val other = listOf(
            cache.newFile(indexName), cache.newFile("apk-analysis-1.apk"), cache.newFile("apk-entry-2.tmp"),
            File(dir, "other.idx"), File(dir, "notes.tmp"), File(cache.newFolder("apk-index", "nested"), indexName)
        ).onEach { it.writeText("keep") }
        val link = Files.createSymbolicLink(File(dir, "b".repeat(64) + ".idx").toPath(), other.first().toPath())
        assertEquals(95L, ApkIndexCache.bytes(cache.root))
        assertTrue(index.isFile && partial.isFile)
        assertEquals(95L, ApkIndexCache.clear(cache.root))
        assertEquals(0L, ApkIndexCache.bytes(cache.root))
        assertEquals(0L, ApkIndexCache.clear(cache.root))
        assertFalse(index.exists() || partial.exists())
        assertTrue(Files.isSymbolicLink(link))
        other.forEach { assertEquals("keep", it.readText()) }
    }

    @Test fun trimRemovesFreshOrphansBeforeBudgetingAndPreservesLinksAndWarmShards() {
        val apk = testApk()
        assertEquals(0, inspect(apk) {})
        val bytes = ApkIndexCache.bytes(cache.root)
        val dir = File(cache.root, "apk-index")
        val orphan = File.createTempFile("building-", ".tmp", dir)
        val budget = 128L * 1024 * 1024
        RandomAccessFile(orphan, "rw").use { it.setLength(budget) }
        val other = File(dir, "building-1.part").apply { writeText("keep") }
        val link = Files.createSymbolicLink(File(dir, "building-1.tmp").toPath(), other.toPath())
        assertTrue(ApkIndexCache.bytes(cache.root) > budget)

        assertEquals(2, inspect(apk) { assertFalse(orphan.exists()) })
        assertEquals(bytes, ApkIndexCache.bytes(cache.root))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("keep", other.readText())
    }

    @Test fun linkedIndexDirectoryIsNeverTraversed() {
        val outside = cache.newFolder("outside")
        val target = File(outside, indexName).apply { writeText("keep") }
        val link = Files.createSymbolicLink(File(cache.root, "apk-index").toPath(), outside.toPath())
        assertEquals(0L, ApkIndexCache.bytes(cache.root))
        assertEquals(0L, ApkIndexCache.clear(cache.root))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("keep", target.readText())
    }

    @Test fun busyOrCancelledCleanupDoesNotRunLaterOrHoldTheGate() {
        val index = File(cache.newFolder("apk-index"), indexName).apply { writeText("keep") }
        assertTrue(ApkAnalysisProgress.gate.tryLock())
        try {
            assertThrows(ApkAnalysisProgress.Busy::class.java) { ApkIndexCache.clear(cache.root) }
            assertTrue(ApkAnalysisProgress.gate.isLocked)
        } finally {
            ApkAnalysisProgress.gate.unlock()
        }
        assertThrows(CancellationException::class.java) {
            ApkIndexCache.clear(cache.root) { throw CancellationException() }
        }
        assertEquals("keep", index.readText())
        assertEquals(4L, ApkIndexCache.clear(cache.root))
    }

    @Test fun realShardsReportPositionsOnMissAndHitAndRebuildAfterClear() {
        val apk = testApk()
        val expected = listOf(Stage.Dex(1, 2), Stage.Dex(2, 2))
        fun inspect(): Int {
            val seen = linkedSetOf<Stage.Dex>()
            val hits = inspect(apk) { seen.add(it) }
            assertEquals(expected, seen.toList())
            assertNull(ApkAnalysisProgress.state.value)
            return hits
        }
        assertEquals(0, inspect())
        assertEquals(2, inspect())
        val bytes = ApkIndexCache.bytes(cache.root)
        assertTrue(bytes > 0)
        assertEquals(bytes, ApkIndexCache.clear(cache.root))
        assertEquals(0, inspect())
    }

    @Test fun cancellingAtSecondShardResetsProgressAndPreservesFirstShard() {
        val apk = testApk()
        assertThrows(CancellationException::class.java) {
            inspect(apk) { if (it.current == 2) throw CancellationException() }
        }
        assertNull(ApkAnalysisProgress.state.value)
        assertFalse(ApkAnalysisProgress.gate.isLocked)
        assertEquals(1, inspect(apk) {})
    }

    private fun inspect(apk: ByteArray, onDex: (Stage.Dex) -> Unit): Int = runBlocking {
        val query = requireNotNull(ApkQuery.parse(ApkTool.FIND, mapOf(
            "path" to JsonPrimitive("~/workspace/sample.apk"), "section" to JsonPrimitive("class"),
            "query" to JsonPrimitive("example")
        )))
        ApkAnalysisProgress.gate.withLock {
            try {
                ApkAnalysisProgress.begin()
                val result = query.inspect(cache.root, { apk.inputStream() }, checkpoint = {
                    (ApkAnalysisProgress.state.value as? Stage.Dex)?.let(onDex)
                }) { null }
                assertEquals(Stage.Analyzing, ApkAnalysisProgress.state.value)
                result.getValue("indexHits").toString().toInt()
            } finally {
                ApkAnalysisProgress.reset()
            }
        }
    }

    private fun testApk(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.closeEntry()
            for (suffix in listOf("", "2")) {
                zip.putNextEntry(ZipEntry("classes$suffix.dex"))
                zip.write(DexCodeFixture.dexCode(insns = intArrayOf(0x000e), owner = "Lcom/example/Owner$suffix;").bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
