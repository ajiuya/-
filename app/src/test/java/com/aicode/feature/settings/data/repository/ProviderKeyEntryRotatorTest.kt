package com.aicode.feature.settings.data.repository

import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class ProviderKeyEntryRotatorTest {
    private val first = ProviderKey("synthetic-shared-token", baseUrl = "https://first.example.test/")
    private val second = first.copy(baseUrl = "https://second.example.test/")
    private val third = first.copy(baseUrl = "https://third.example.test/")
    private val rotator = ProviderKeyRotator()

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
    }

    @After
    fun tearDown() = unmockkObject(FileLogger)

    private fun config(
        entries: List<ProviderKey> = listOf(first, second),
        strategy: KeyRotationStrategy = KeyRotationStrategy.SEQUENTIAL,
        cooldown: Int = 60
    ) = AIProviderConfig(
        id = "entry-rotator", name = "Entry rotator", type = ProviderType.OPENAI,
        apiKey = "synthetic-single", baseUrl = "https://default.example.test/", defaultModel = "fixture-model",
        multiKeyEnabled = true, apiKeys = entries, keyRotationStrategy = strategy, keyCooldownMinutes = cooldown
    )

    @Test
    fun sameValueRelaysSwitchAndCoolIndependentlyAcrossProviders() {
        val config = config()
        val other = config.copy(id = "other-provider")
        assertEquals(first, rotator.activeEntry(config, "session"))
        assertEquals(first, rotator.activeEntry(other, "session"))

        val switched = rotator.reportEntryFailure(config.id, "session", first.id, setOf(first.id))!!

        assertEquals(second, switched.newEntry)
        assertEquals(first.value, switched.newKey)
        assertEquals(2, switched.newIndex)
        assertEquals(2, switched.total)
        assertEquals(second, rotator.activeEntry(config, "session"))
        assertEquals(second, rotator.activeEntry(config, "new-session"))
        assertEquals(second, rotator.currentEntry(config))
        assertEquals(first, rotator.activeEntry(other, "session"))
        assertEquals(first, rotator.activeEntry(other, "new-session"))
    }

    @Test
    fun exhaustedEntryIdsNeverCoolTheLastAvailableRelay() {
        val config = config()
        rotator.activeEntry(config, "session")
        rotator.reportEntryFailure(config.id, "session", first.id, setOf(first.id))

        assertNull(rotator.reportEntryFailure(config.id, "session", second.id, setOf(first.id, second.id)))
        assertEquals(second, rotator.activeEntry(config, "next-session"))
        assertEquals(second, rotator.currentEntry(config))
    }

    @Test
    fun weightedRoundRobinCountsSameValueRelaysSeparately() {
        val low = first.copy(weight = 1)
        val high = second.copy(weight = 3)
        val config = config(listOf(low, high), KeyRotationStrategy.ROUND_ROBIN)
        val selected = (1..40).map { rotator.activeEntry(config, "session-$it")!!.id }

        assertEquals(mapOf(low.id to 10, high.id to 30), selected.groupingBy { it }.eachCount())
        assertEquals(high, rotator.activeEntry(config, "session-1"))
    }

    @Test
    fun currentReadsAndStickyLookupsDoNotAdvanceWeightedSelectionOrReplaceLastSelection() {
        val config = config(strategy = KeyRotationStrategy.ROUND_ROBIN)
        repeat(3) {
            assertEquals(first, rotator.currentEntry(config))
            assertEquals(first.value, rotator.currentKey(config))
        }
        assertEquals(first, rotator.activeEntry(config, "first-session"))
        repeat(3) { assertEquals(first, rotator.currentEntry(config)) }
        assertEquals(second, rotator.activeEntry(config, "second-session"))
        assertEquals(first, rotator.activeEntry(config, "first-session"))
        assertEquals(second, rotator.currentEntry(config))
        assertEquals(first, rotator.activeEntry(config, "third-session"))
    }

    @Test
    fun reorderAndWeightEditsKeepBindingButReturnLatestEntry() {
        val original = config(cooldown = 0)
        assertEquals(first, rotator.activeEntry(original, "session"))
        val reweighted = first.copy(weight = 9, baseUrl = " ${first.baseUrl} ")
        val reordered = original.copy(apiKeys = listOf(second, reweighted))

        assertSame(reweighted, rotator.currentEntry(reordered))
        assertSame(reweighted, rotator.activeEntry(reordered, "session"))
        val switched = rotator.reportEntryFailure(reordered.id, "session", reweighted.id)!!
        assertEquals(second, switched.newEntry)
        assertEquals(1, switched.newIndex)
    }

    @Test
    fun urlEditsAndDeletionDiscardObsoleteBindingsWithoutReusingTheirIdentity() {
        val original = config(cooldown = 0)
        rotator.activeEntry(original, "session")
        val edited = original.copy(apiKeys = listOf(second, third))
        assertEquals(second, rotator.activeEntry(edited, "session"))
        assertNull(rotator.reportEntryFailure(edited.id, "session", first.id))
        val removed = edited.copy(apiKeys = listOf(third))
        assertEquals(third, rotator.currentEntry(removed))
        assertEquals(third, rotator.activeEntry(removed, "session"))
        assertNull(rotator.reportEntryFailure(removed.id, "session", second.id))
    }

    @Test
    fun zeroWeightIsExcludedFromNewSelectionsAndFailoverButExistingBindingIsPreserved() {
        val original = config(cooldown = 0)
        rotator.activeEntry(original, "sticky")
        val disabled = first.copy(weight = 0)
        val edited = original.copy(apiKeys = listOf(disabled, second, third))

        assertSame(disabled, rotator.activeEntry(edited, "sticky"))
        assertEquals(second, rotator.activeEntry(edited, "new-session"))
        assertEquals(third, rotator.reportEntryFailure(edited.id, "new-session", second.id)?.newEntry)
        assertNull(rotator.activeEntry(config(listOf(disabled, second.copy(weight = 0))), "unbound"))
    }

    @Test
    fun zeroCooldownLeavesFailedRelayAvailableForAnotherSession() {
        val config = config(cooldown = 0)
        rotator.activeEntry(config, "session")
        assertEquals(second, rotator.reportEntryFailure(config.id, "session", first.id)?.newEntry)
        assertEquals(first, rotator.activeEntry(config, "new-session"))
        assertEquals(second, rotator.activeEntry(config, "session"))
    }

    @Test
    fun legacyFailureRejectsAmbiguousFailedOrTriedValuesWithoutChangingState() {
        val unique = ProviderKey("synthetic-unique", baseUrl = "https://unique.example.test/")
        val config = config(listOf(unique, first, second))
        assertEquals(unique.value, rotator.activeKey(config, "session"))

        assertNull(rotator.reportFailure(config.id, "session", first.value))
        assertNull(rotator.reportFailure(config.id, "session", unique.value, setOf(unique.value, first.value)))
        assertNull(rotator.reportFailure(config.id, "session", unique.value, setOf("unknown")))
        assertEquals(unique, rotator.activeEntry(config, "session"))
        assertEquals(unique, rotator.currentEntry(config))
        assertEquals(first, rotator.reportEntryFailure(config.id, "session", unique.id)?.newEntry)
    }

    @Test
    fun legacyStringWrappersResolveUniqueValuesAndExcludeTriedEntries() {
        val entries = listOf(ProviderKey("synthetic-a"), ProviderKey("synthetic-b"), ProviderKey("synthetic-c"))
        val config = config(entries)
        assertEquals(entries[0].value, rotator.activeKey(config, "session"))
        assertEquals(entries[0].value, rotator.currentKey(config))
        val result = rotator.reportFailure(config.id, "session", entries[0].value,
            setOf(entries[0].value, entries[1].value))!!
        assertEquals(entries[2], result.newEntry)
        assertEquals(entries[2].value, result.newKey)
        assertEquals(3, result.newIndex)
        assertEquals(entries[2].value, rotator.activeKey(config, "session"))
        assertEquals(entries[2].value, rotator.currentKey(config))
    }

    @Test
    fun unknownEntriesAndMissingSnapshotsDoNotCreateCooldownOrBindings() {
        val config = config()
        assertNull(rotator.reportEntryFailure(config.id, "session", first.id))
        assertNull(rotator.reportFailure(config.id, "session", first.value))
        assertEquals(first, rotator.activeEntry(config, "session"))
        assertNull(rotator.reportEntryFailure(config.id, "session", "unknown"))
        assertEquals(first, rotator.activeEntry(config, "new-session"))
        assertNull(rotator.activeEntry(config.copy(apiKey = "", apiKeys = emptyList()), "empty"))
        assertNull(rotator.currentEntry(config.copy(apiKey = "", apiKeys = emptyList())))
    }

    @Test
    fun sessionLruKeepsRecentlyReadBindingsAndEvictsOnlyTheEldest() {
        val original = config()
        val reversed = original.copy(apiKeys = original.apiKeys.reversed())
        assertEquals(first, rotator.activeEntry(original, "session-0"))
        for (index in 1..199) assertEquals(second, rotator.activeEntry(reversed, "session-$index"))
        assertEquals(first, rotator.activeEntry(reversed, "session-0"))
        assertEquals(second, rotator.activeEntry(reversed, "session-200"))
        assertEquals(first, rotator.activeEntry(reversed, "session-0"))
        assertEquals(second, rotator.activeEntry(original, "session-199"))
        assertEquals(first, rotator.activeEntry(original, "session-1"))
    }
}
