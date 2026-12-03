package com.aicode.core.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyedDeferredCacheTest {
    @Test
    fun oneConsumerCancellationNeverCancelsTheOtherConsumersSharedResult() = runTest {
        val cache = KeyedDeferredCache<String, Any>(backgroundScope, 2)
        val result = Any()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        var cancelled = 0
        val first = async { cache.get("same") { loads++; try { gate.await(); result } finally { cancelled++ } } }
        val second = async { cache.get("same") { error("duplicate work") } }
        runCurrent()
        assertEquals(1, loads)
        assertEquals(2, cache.stats().consumers)
        first.cancelAndJoin()
        assertEquals(0, cancelled)
        assertEquals(1, cache.stats().consumers)
        gate.complete(Unit)
        assertSame(result, second.await())
        assertSame(result, cache.peek("same"))
        assertEquals(1, cancelled)
        assertEquals(0, cache.stats().inFlight)
    }

    @Test
    fun lastDepartingConsumerCancelsWorkAndAllowsAFreshFlight() = runTest {
        val cache = KeyedDeferredCache<String, String>(backgroundScope, 2)
        var stops = 0
        val first = async { cache.get("key") { try { awaitCancellation() } finally { stops++ } } }
        val second = async { cache.get("key") { error("duplicate work") } }
        runCurrent()
        first.cancelAndJoin()
        second.cancelAndJoin()
        runCurrent()
        assertEquals(1, stops)
        assertEquals(0, cache.stats().inFlight)
        assertNull(cache.peek("key"))
        val retry = async { cache.get("key") { "fresh" } }
        runCurrent()
        assertEquals("fresh", retry.await())
    }

    @Test
    fun distinctKeysKeepTheirParallelismAndInflightTasksAreNotLruVictims() = runTest {
        val cache = KeyedDeferredCache<Int, Int>(backgroundScope, 1, maxWeight = 1L)
        val gate = CompletableDeferred<Unit>()
        var started = 0
        val tasks = (0 until 12).map { key -> async { cache.get(key) { started++; gate.await(); key } } }
        runCurrent()
        assertEquals(12, started)
        assertEquals(12, cache.stats().inFlight)
        gate.complete(Unit)
        runCurrent()
        assertEquals((0 until 12).toList(), tasks.map { it.await() })
        assertEquals(1, cache.stats().entries)
        assertEquals(1L, cache.stats().completedWeight)
    }

    @Test
    fun oversizeIsDeliveredWholeToEveryConsumerButNeverRetained() = runTest {
        val cache = KeyedDeferredCache<String, String>(backgroundScope, 3, maxWeight = 8L,
            weigh = { _, value -> value.length.toLong() })
        val warm = async { cache.get("warm") { "warm" } }
        runCurrent()
        warm.await()
        val gate = CompletableDeferred<Unit>()
        val value = "x".repeat(100)
        val first = async { cache.get("large") { gate.await(); value } }
        val second = async { cache.get("large") { error("duplicate work") } }
        runCurrent()
        gate.complete(Unit)
        assertSame(value, first.await())
        assertSame(value, second.await())
        assertNull(cache.peek("large"))
        assertEquals("warm", cache.peek("warm"))
        assertEquals(4L, cache.stats().completedWeight)
    }

    @Test
    fun lateUninterruptibleResultCannotReplaceTheNewFlightOrBecomeRetained() = runTest {
        val cache = KeyedDeferredCache<String, String>(backgroundScope, 2)
        val gate = CompletableDeferred<Unit>()
        val first = async { cache.get("key") { withContext(NonCancellable) { gate.await() }; "obsolete" } }
        runCurrent()
        first.cancelAndJoin()
        val fresh = async { cache.get("key") { "current" } }
        runCurrent()
        assertEquals("current", fresh.await())
        gate.complete(Unit)
        runCurrent()
        assertEquals("current", cache.peek("key"))
    }

    @Test
    fun failedAndNonRetainedResultsCanBeRetried() = runTest {
        val workerScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val cache = KeyedDeferredCache<String, String?>(workerScope, 2, retain = { it != null })
        val first = async { runCatching { cache.get("key") { throw IllegalArgumentException("invalid source") } } }
        runCurrent()
        assertTrue(first.await().exceptionOrNull() is IllegalArgumentException)
        val missing = async { cache.get("key") { null } }
        runCurrent()
        assertNull(missing.await())
        assertEquals(0, cache.stats().entries)
        val fresh = async { cache.get("key") { "available" } }
        runCurrent()
        assertEquals("available", fresh.await())
    }

    @Test
    fun halfTrimUsesCompletedWeightAndRecentAccessWithoutMutatingDeliveredValues() = runTest {
        val cache = KeyedDeferredCache<String, StringBuilder>(backgroundScope, 8, maxWeight = 30L,
            weigh = { _, value -> value.length.toLong() })
        val heavy = cache.get("heavy") { StringBuilder("heavy!") }
        val small = cache.get("small") { StringBuilder("s") }
        val medium = cache.get("medium") { StringBuilder("mm") }
        val large = cache.get("large") { StringBuilder("lll") }
        assertEquals(12L, cache.stats().completedWeight)
        assertSame(heavy, cache.peek("heavy"))

        cache.trim(clearAll = false)

        assertEquals(1, cache.stats().entries)
        assertEquals(6L, cache.stats().completedWeight)
        assertSame(heavy, cache.peek("heavy"))
        assertNull(cache.peek("small"))
        assertNull(cache.peek("medium"))
        assertNull(cache.peek("large"))
        assertEquals("heavy!", heavy.toString())
        assertEquals("s", small.toString())
        assertEquals("mm", medium.toString())
        assertEquals("lll", large.toString())
        assertEquals(0, cache.stats().inFlight)
        assertEquals(0, cache.stats().consumers)
    }

    @Test
    fun fullTrimDeliversOldFlightToExistingAndJoiningConsumersWithoutRefillingCache() = runTest {
        val cache = KeyedDeferredCache<String, StringBuilder>(backgroundScope, 8, maxWeight = 30L,
            weigh = { _, value -> value.length.toLong() })
        val warm = cache.get("warm") { StringBuilder("warm") }
        val gate = CompletableDeferred<Unit>()
        val delivered = StringBuilder("shared")
        var loads = 0
        var stops = 0
        val first = async {
            cache.get("old") {
                loads++
                try { gate.await(); delivered } finally { stops++ }
            }
        }
        val second = async { cache.get("old") { error("duplicate work") } }
        runCurrent()
        assertEquals(1, loads)
        assertEquals(2, cache.stats().consumers)

        cache.trim(clearAll = true)

        assertEquals(0, stops)
        assertTrue(first.isActive)
        assertTrue(second.isActive)
        assertNull(cache.peek("warm"))
        assertEquals(0, cache.stats().entries)
        assertEquals(0L, cache.stats().completedWeight)
        assertEquals(1, cache.stats().inFlight)
        assertEquals(2, cache.stats().consumers)
        val joining = async { cache.get("old") { error("trim started duplicate work") } }
        runCurrent()
        assertEquals(1, loads)
        assertEquals(3, cache.stats().consumers)
        gate.complete(Unit)
        assertSame(delivered, first.await())
        assertSame(delivered, second.await())
        assertSame(delivered, joining.await())
        assertEquals(1, stops)
        assertEquals("shared", delivered.toString())
        assertEquals("warm", warm.toString())
        assertNull(cache.peek("old"))
        assertEquals(0, cache.stats().entries)
        assertEquals(0L, cache.stats().completedWeight)
        assertEquals(0, cache.stats().inFlight)
        assertEquals(0, cache.stats().consumers)
    }

    @Test
    fun halfTrimAlsoInvalidatesOldFlightWhilePreservingItsConsumersAndWarmSurvivor() = runTest {
        val cache = KeyedDeferredCache<String, StringBuilder>(backgroundScope, 8, maxWeight = 30L,
            weigh = { _, value -> value.length.toLong() })
        val evicted = cache.get("evicted") { StringBuilder("12345") }
        val survivor = cache.get("survivor") { StringBuilder("123") }
        val gate = CompletableDeferred<Unit>()
        val delivered = StringBuilder("obsolete")
        var loads = 0
        var stops = 0
        val first = async {
            cache.get("old") {
                loads++
                try { gate.await(); delivered } finally { stops++ }
            }
        }
        val second = async { cache.get("old") { error("duplicate work") } }
        runCurrent()
        assertEquals(8L, cache.stats().completedWeight)
        assertEquals(1, loads)
        assertEquals(2, cache.stats().consumers)

        cache.trim(clearAll = false)

        assertEquals(0, stops)
        assertTrue(first.isActive)
        assertTrue(second.isActive)
        assertNull(cache.peek("evicted"))
        assertSame(survivor, cache.peek("survivor"))
        assertEquals(1, cache.stats().entries)
        assertEquals(3L, cache.stats().completedWeight)
        assertEquals(1, cache.stats().inFlight)
        assertEquals(2, cache.stats().consumers)
        gate.complete(Unit)
        assertSame(delivered, first.await())
        assertSame(delivered, second.await())
        assertEquals(1, stops)
        assertEquals("obsolete", delivered.toString())
        assertEquals("12345", evicted.toString())
        assertEquals("123", survivor.toString())
        assertNull(cache.peek("old"))
        assertSame(survivor, cache.peek("survivor"))
        assertEquals(1, cache.stats().entries)
        assertEquals(3L, cache.stats().completedWeight)
        assertEquals(0, cache.stats().inFlight)
        assertEquals(0, cache.stats().consumers)
    }

    @Test
    fun trimsKeepLastConsumerCancellationAndFreshFlightRetentionWorking() = runTest {
        for (clearAll in listOf(false, true)) {
            val cache = KeyedDeferredCache<String, Any>(backgroundScope, 2)
            val gate = CompletableDeferred<Unit>()
            var stops = 0
            val first = async {
                cache.get("key") {
                    try { gate.await(); error("cancelled flight resumed") } finally { stops++ }
                }
            }
            val second = async { cache.get("key") { error("duplicate work") } }
            runCurrent()
            assertEquals(2, cache.stats().consumers)

            cache.trim(clearAll)

            assertEquals(0, stops)
            assertEquals(1, cache.stats().inFlight)
            assertEquals(2, cache.stats().consumers)
            first.cancelAndJoin()
            assertEquals(0, stops)
            assertEquals(1, cache.stats().consumers)
            assertTrue(second.isActive)
            second.cancelAndJoin()
            runCurrent()
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
            assertEquals(1, stops)
            assertNull(cache.peek("key"))
            assertEquals(0, cache.stats().entries)
            assertEquals(0L, cache.stats().completedWeight)
            assertEquals(0, cache.stats().inFlight)
            assertEquals(0, cache.stats().consumers)
            val fresh = Any()
            assertSame(fresh, cache.get("key") { fresh })
            assertSame(fresh, cache.peek("key"))
            assertEquals(1, cache.stats().entries)
            assertEquals(1L, cache.stats().completedWeight)
        }
    }

    @Test
    fun newKeyStartedAfterEitherTrimIsRetainedEvenWhenAnOldFlightFinishesLater() = runTest {
        for (clearAll in listOf(false, true)) {
            val cache = KeyedDeferredCache<String, StringBuilder>(backgroundScope, 4, maxWeight = 30L,
                weigh = { _, value -> value.length.toLong() })
            val gate = CompletableDeferred<Unit>()
            val obsolete = StringBuilder("obsolete")
            var oldLoads = 0
            val first = async { cache.get("old") { oldLoads++; gate.await(); obsolete } }
            val second = async { cache.get("old") { error("duplicate work") } }
            runCurrent()
            assertEquals(1, oldLoads)
            assertEquals(2, cache.stats().consumers)

            cache.trim(clearAll)

            val fresh = StringBuilder("fresh")
            assertSame(fresh, cache.get("new") { fresh })
            assertSame(fresh, cache.peek("new"))
            assertEquals(1, cache.stats().entries)
            assertEquals(5L, cache.stats().completedWeight)
            assertEquals(1, cache.stats().inFlight)
            assertEquals(2, cache.stats().consumers)
            gate.complete(Unit)
            assertSame(obsolete, first.await())
            assertSame(obsolete, second.await())
            assertNull(cache.peek("old"))
            assertSame(fresh, cache.get("new") { error("new generation was not retained") })
            assertEquals("obsolete", obsolete.toString())
            assertEquals("fresh", fresh.toString())
            assertEquals(1, cache.stats().entries)
            assertEquals(5L, cache.stats().completedWeight)
            assertEquals(0, cache.stats().inFlight)
            assertEquals(0, cache.stats().consumers)
        }
    }
}
