package com.aicode.core.ui

import org.junit.Assert.*
import org.junit.Test

class WeightedLruCacheTest {
    @Test
    fun removeKeysSubtractsWeightAndKeepsOtherEntries() {
        val cache = WeightedLruCache<String, String>(4, 100L) { _, value -> value.length.toLong() }
        cache.put("keep", "1234")
        cache.put("drop-a", "12345")
        cache.put("drop-b", "123")
        cache.removeKeys { it.startsWith("drop") }
        assertNull(cache["drop-a"])
        assertNull(cache["drop-b"])
        assertEquals("1234", cache["keep"])
        assertEquals(WeightedLruCache.Stats(1, 4L), cache.stats())
    }

    @Test
    fun entryAndByteLimitsApplyTogetherWithAccessOrder() {
        val cache = WeightedLruCache<String, String>(2, 9L) { _, value -> value.length.toLong() }
        cache.put("a", "aaa")
        cache.put("b", "bbb")
        assertEquals("aaa", cache["a"])
        cache.put("c", "ccc")
        assertNull(cache["b"])
        assertEquals(2, cache.stats().entries)
        cache.put("d", "ddddddd")
        assertNull(cache["a"])
        assertNull(cache["c"])
        assertEquals(7L, cache.stats().weight)
    }

    @Test
    fun oversizedValueDoesNotDisplaceWarmEntriesOrMutateDeliveredReferences() {
        val cache = WeightedLruCache<String, StringBuilder>(4, 8L) { _, value -> value.length.toLong() }
        val visible = StringBuilder("visible")
        cache.put("visible", visible)
        val oversized = StringBuilder("x".repeat(20))
        cache.put("oversized", oversized)
        assertNull(cache["oversized"])
        assertSame(visible, cache["visible"])
        assertEquals(20, oversized.length)
        cache.put("new", StringBuilder("new"))
        assertNull(cache["visible"])
        assertEquals("visible", visible.toString())
    }

    @Test
    fun replacementSubtractsOldWeightAndBestPrefixDoesNotCreateAnAliasEntry() {
        val cache = WeightedLruCache<String, String>(5, 20L) { key, value -> (key.length + value.length).toLong() }
        cache.put("a", "old")
        cache.put("a", "newer")
        cache.put("abc", "result")
        assertEquals(15L, cache.stats().weight)
        assertEquals("result", cache.best { if ("abcdef".startsWith(it)) it.length else -1 })
        assertNull(cache.best { -1 })
        assertEquals(2, cache.stats().entries)
    }

    @Test
    fun trimEvictsByAccumulatedWeightAndRecentAccessRatherThanEntryCount() {
        val cache = WeightedLruCache<String, StringBuilder>(8, 30L) { _, value -> value.length.toLong() }
        val heavy = StringBuilder("heavy!")
        val small = StringBuilder("s")
        val medium = StringBuilder("mm")
        val large = StringBuilder("lll")
        cache.put("heavy", heavy)
        cache.put("small", small)
        cache.put("medium", medium)
        cache.put("large", large)
        assertEquals(12L, cache.stats().weight)
        assertSame(heavy, cache["heavy"])

        cache.trimToWeight(6L)

        assertEquals(1, cache.stats().entries)
        assertEquals(6L, cache.stats().weight)
        assertSame(heavy, cache["heavy"])
        assertNull(cache["small"])
        assertNull(cache["medium"])
        assertNull(cache["large"])
        assertEquals("heavy!", heavy.toString())
        assertEquals("s", small.toString())
        assertEquals("mm", medium.toString())
        assertEquals("lll", large.toString())
    }

    @Test
    fun replacementWeightRemainsAccurateAcrossTrimsAndFurtherReplacements() {
        val cache = WeightedLruCache<String, StringBuilder>(8, 30L) { _, value -> value.length.toLong() }
        val original = StringBuilder("original")
        val replacement = StringBuilder("aa")
        val survivor = StringBuilder("cccc")
        cache.put("a", original)
        cache.put("a", replacement)
        cache.put("b", StringBuilder("bbb"))
        cache.put("c", survivor)
        assertEquals(3, cache.stats().entries)
        assertEquals(9L, cache.stats().weight)

        cache.trimToWeight(5L)

        assertEquals(1, cache.stats().entries)
        assertEquals(4L, cache.stats().weight)
        assertNull(cache["a"])
        assertNull(cache["b"])
        assertSame(survivor, cache["c"])
        cache.put("c", StringBuilder("c"))
        cache.put("d", StringBuilder("dddd"))
        assertEquals(5L, cache.stats().weight)
        cache.trimToWeight(4L)
        assertNull(cache["c"])
        assertEquals("dddd", cache["d"].toString())
        assertEquals(1, cache.stats().entries)
        assertEquals(4L, cache.stats().weight)
        assertEquals("original", original.toString())
        assertEquals("aa", replacement.toString())
        assertEquals("cccc", survivor.toString())
    }

    @Test
    fun fullTrimReleasesReferencesWithoutMutatingValuesAndAllowsRefillingTheBudget() {
        val cache = WeightedLruCache<String, StringBuilder>(2, 8L) { _, value -> value.length.toLong() }
        val delivered = StringBuilder("visible")
        cache.put("visible", delivered)
        assertSame(delivered, cache["visible"])

        cache.trimToWeight(0L)
        cache.trimToWeight(0L)

        assertEquals(0, cache.stats().entries)
        assertEquals(0L, cache.stats().weight)
        assertNull(cache["visible"])
        assertEquals("visible", delivered.toString())
        val fresh = StringBuilder("12345678")
        cache.put("fresh", fresh)
        assertSame(fresh, cache["fresh"])
        assertEquals(1, cache.stats().entries)
        assertEquals(8L, cache.stats().weight)
        assertEquals("visible", delivered.toString())
    }

    @Test
    fun targetsAtOrAboveCurrentWeightPreserveEntriesAndAccessOrder() {
        val cache = WeightedLruCache<String, String>(4, 20L) { _, value -> value.length.toLong() }
        cache.put("a", "aa")
        cache.put("b", "bbb")
        assertEquals("aa", cache["a"])

        cache.trimToWeight(20L)
        cache.trimToWeight(5L)

        assertEquals(2, cache.stats().entries)
        assertEquals(5L, cache.stats().weight)
        cache.trimToWeight(2L)
        assertNull(cache["b"])
        assertEquals("aa", cache["a"])
        assertEquals(1, cache.stats().entries)
        assertEquals(2L, cache.stats().weight)
    }
}
