package com.aicode.feature.workspace.domain

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class AgentConfigParseCacheTest {
    private val snapshot = AgentConfigSnapshot("Aa", "Aa", mapOf("/root/Aa.md" to "Aa"))

    private fun assertLru(capacity: Int, parsedBytes: Long) {
        val cache = AgentConfigParseCache<Int> { parsedBytes }
        var parses = 0
        fun read(index: Int) = cache.get("/root/$index", snapshot) { listOf(++parses) }.single()

        repeat(capacity) { assertEquals(it + 1, read(it)) }
        assertEquals(1, read(0))
        assertEquals(capacity + 1, read(capacity))
        assertEquals(1, read(0))
        assertEquals(capacity + 2, read(1))
    }

    @Test fun leastRecentlyUsedDirectoryIsEvictedAtEitherLimit() {
        assertLru(capacity = 16, parsedBytes = 4L)
        assertLru(capacity = 2, parsedBytes = 6L * 1024 * 1024)
    }

    @Test fun retainedPathsAndBodiesCountAlongsideParsedBytesAndOversizedValuesDoNotDisplaceOthers() {
        val cache = AgentConfigParseCache<Int> { 16L * 1024 * 1024 - 12L * 1024 }
        val large = snapshot.copy(files = mapOf("p".repeat(4096) to "t".repeat(4096)))
        var parses = 0
        fun read(root: String, input: AgentConfigSnapshot) = cache.get(root, input) { listOf(++parses) }.single()

        assertEquals(1, read("small", snapshot))
        assertEquals(2, read("large", large))
        assertEquals(3, read("large", large))
        assertEquals(1, read("small", snapshot))
    }

    @Test fun sameRevisionStillComparesCompletePathsAndBodiesEvenWhenHashesCollide() {
        val cache = AgentConfigParseCache<Int> { 4L }
        val files = snapshot.files.toMutableMap()
        val input = snapshot.copy(files = files)
        var parses = 0
        fun read(value: AgentConfigSnapshot) = cache.get("/root", value) { listOf(++parses) }.single()

        assertEquals(1, read(input))
        assertEquals(1, read(snapshot))
        files["/root/Aa.md"] = "BB"
        assertEquals(2, read(input))
        files.clear()
        files["/root/BB.md"] = "BB"
        assertEquals(3, read(input))
        val revised = input.copy(revision = "BB")
        assertEquals(4, read(revised))
        assertEquals(5, read(revised.copy(identity = "BB")))
    }

    @Test fun mutableInputAndParserOutputCannotChangeTheCachedResult() {
        val cache = AgentConfigParseCache<String> { 2L * it.length }
        val files = snapshot.files.toMutableMap()
        val output = mutableListOf("one", "two")
        val first = cache.get("/root", snapshot.copy(files = files)) { captured ->
            files.clear()
            assertEquals(snapshot.files, captured)
            assertThrows(UnsupportedOperationException::class.java) { (captured as MutableMap<*, *>).clear() }
            output
        }
        output.clear()
        assertThrows(UnsupportedOperationException::class.java) { (first as MutableList<*>).clear() }
        val hit = cache.get("/root", snapshot) { error("Original file mapping should still hit") }
        assertEquals(listOf("one", "two"), hit)
    }

    @Test fun failedOrCancelledParsingDoesNotServeOldValuesOrPoisonRetries() {
        val cache = AgentConfigParseCache<String> { 2L * it.length }
        cache.get("/root", snapshot) { listOf("old") }
        val changed = snapshot.copy(files = mapOf("/root/Aa.md" to "new"))
        val failure = IOException("parse failed")
        assertSame(failure, assertThrows(IOException::class.java) { cache.get("/root", changed) { throw failure } })
        assertThrows(CancellationException::class.java) {
            cache.get("/root", changed) { throw CancellationException("cancelled") }
        }
        assertEquals(listOf("new"), cache.get("/root", changed) { it.values.toList() })
    }

    @Test fun concurrentReadsOfOneDirectoryParseOnlyOnce() {
        val cache = AgentConfigParseCache<Int> { 4L }
        val parses = AtomicInteger()
        val readers = 6
        val ready = CountDownLatch(readers)
        val workers = Executors.newFixedThreadPool(readers)
        try {
            val results = List(readers) {
                workers.submit<Int> {
                    ready.countDown()
                    cache.get("/root", snapshot) {
                        val count = parses.incrementAndGet()
                        assertTrue(ready.await(10, TimeUnit.SECONDS))
                        listOf(count)
                    }.single()
                }
            }
            results.forEach { assertEquals(1, it.get(10, TimeUnit.SECONDS)) }
            assertEquals(1, parses.get())
        } finally {
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}
