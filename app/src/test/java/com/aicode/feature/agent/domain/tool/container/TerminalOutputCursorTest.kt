package com.aicode.feature.agent.domain.tool.container

import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ExecutionMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalOutputCursorTest {
    private val scope = TerminalOutputScope(
        RuntimeOwner(RuntimeOwnerKind.AGENT, "chat-1"),
        ExecutionMode.LOCAL_PROOT,
        "profile-1:revision-1"
    )
    private val tabId = "term-1"
    private val cursor = TerminalOutputCursor()

    @Test
    fun firstReadReturnsAllOutputWithoutConsumingIt() {
        val first = cursor.prepare(scope, tabId, "first output")
        assertEquals("first output", first.output)
        assertEquals("first output", cursor.prepare(scope, tabId, "first output").output)
        assertEquals("first output plus", cursor.prepare(scope, tabId, "first output plus").output)

        assertTrue(cursor.commit(first))
        assertEquals(" plus", cursor.prepare(scope, tabId, "first output plus").output)
    }

    @Test
    fun preparingAnIncrementDoesNotConsumeItBeforeCommit() {
        accept(cursor, "prefix")
        val pending = cursor.prepare(scope, tabId, "prefix-new")
        assertEquals("-new", pending.output)
        assertEquals("-new", cursor.prepare(scope, tabId, "prefix-new").output)
        assertEquals("-newer", cursor.prepare(scope, tabId, "prefix-newer").output)

        assertTrue(cursor.commit(pending))
        assertEquals("er", cursor.prepare(scope, tabId, "prefix-newer").output)
    }

    @Test
    fun committedUnchangedReadReturnsEmptyAndInvalidatesOlderPendingVersions() {
        accept(cursor, "prefix")
        val pending = cursor.prepare(scope, tabId, "prefix-new")
        val unchanged = cursor.prepare(scope, tabId, "prefix")
        assertEquals("", unchanged.output)
        assertTrue(cursor.commit(unchanged))

        assertFalse(cursor.commit(pending))
        assertEquals("-new", cursor.prepare(scope, tabId, "prefix-new").output)
    }

    @Test
    fun fullReadBypassesDeltaAndCommitsTheDeliveredSnapshot() {
        accept(cursor, "old")
        val full = cursor.prepare(scope, tabId, "old-new", full = true)
        assertEquals("old-new", full.output)
        assertEquals("-new", cursor.prepare(scope, tabId, "old-new").output)

        assertTrue(cursor.commit(full))
        assertEquals("!", cursor.prepare(scope, tabId, "old-new!").output)
        assertEquals("old-new!", cursor.prepare(scope, tabId, "old-new!", full = true).output)
    }

    @Test
    fun emptyReadsNeverEraseSnapshotsOrInvalidateNonEmptyPendingReads() {
        for (full in listOf(false, true)) {
            val local = TerminalOutputCursor()
            accept(local, "previous")
            val pending = local.prepare(scope, tabId, "previous-new")
            val empty = local.prepare(scope, tabId, "", full)
            assertEquals("", empty.output)
            assertFalse(local.commit(empty))
            assertEquals("-new", local.prepare(scope, tabId, "previous-new").output)

            assertTrue(local.commit(pending))
            assertEquals("!", local.prepare(scope, tabId, "previous-new!").output)
        }
    }

    @Test
    fun initiallyEmptyReadDoesNotConsumeOrInvalidateFirstRealOutput() {
        val empty = cursor.prepare(scope, tabId, "")
        val first = cursor.prepare(scope, tabId, "first")
        assertFalse(cursor.commit(empty))
        assertTrue(cursor.commit(first))
        assertFalse(cursor.commit(empty))
        assertEquals("-next", cursor.prepare(scope, tabId, "first-next").output)
    }

    @Test
    fun sameTabIsIsolatedAcrossEveryOwnerModeAndSourceDimension() {
        accept(cursor, "private")
        val isolatedScopes = listOf(
            scope.copy(owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "chat-2")),
            scope.copy(owner = RuntimeOwner(RuntimeOwnerKind.TERMINAL, "chat-1")),
            scope.copy(mode = ExecutionMode.REMOTE_SSH),
            scope.copy(mode = null),
            scope.copy(sourceIdentity = "profile-1:revision-2"),
            scope.copy(sourceIdentity = null),
            scope.copy(sourceIdentity = "")
        )
        for (isolated in isolatedScopes) {
            val read = cursor.prepare(isolated, tabId, "private-next")
            assertEquals("private-next", read.output)
            assertTrue(cursor.commit(read))
        }
        assertEquals("-next", cursor.prepare(scope, tabId, "private-next").output)
        for (isolated in isolatedScopes) {
            assertEquals("!", cursor.prepare(isolated, tabId, "private-next!").output)
        }
    }

    @Test
    fun equalScopeValuesReuseTheSnapshot() {
        accept(cursor, "prefix")
        val equivalent = TerminalOutputScope(
            RuntimeOwner(RuntimeOwnerKind.AGENT, "chat-1"),
            ExecutionMode.LOCAL_PROOT,
            "profile-1:revision-1"
        )
        assertEquals("-next", cursor.prepare(equivalent, tabId, "prefix-next").output)
    }

    @Test
    fun differentTabIdsHaveIndependentSnapshots() {
        accept(cursor, "prefix")
        assertEquals("prefix-next", cursor.prepare(scope, "term-2", "prefix-next").output)
        assertEquals("-next", cursor.prepare(scope, tabId, "prefix-next").output)
    }

    @Test
    fun sourceAndTabStringsCannotAliasByConcatenation() {
        val first = scope.copy(sourceIdentity = "source:part")
        val second = scope.copy(sourceIdentity = "source")
        accept(cursor, "prefix", first, "tab")
        assertEquals("prefix-next", cursor.prepare(second, "part:tab", "prefix-next").output)
    }

    @Test
    fun clearInvalidatesOnlyTheSpecifiedScopeAndTab() {
        val other = scope.copy(mode = ExecutionMode.REMOTE_SSH)
        accept(cursor, "prefix")
        accept(cursor, "prefix", other)
        accept(cursor, "prefix", scope, "term-2")
        val pending = cursor.prepare(scope, tabId, "prefix-next")

        cursor.clear(scope, tabId)

        assertFalse(cursor.commit(pending))
        assertEquals("prefix-next", cursor.prepare(scope, tabId, "prefix-next").output)
        assertEquals("-next", cursor.prepare(other, tabId, "prefix-next").output)
        assertEquals("-next", cursor.prepare(scope, "term-2", "prefix-next").output)
    }

    @Test
    fun retainingTabsPrunesOnlyThatScopeAndInvalidatesRemovedPendingReads() {
        val other = scope.copy(sourceIdentity = "other")
        accept(cursor, "prefix")
        accept(cursor, "prefix", scope, "keep")
        accept(cursor, "prefix", other)
        val removed = cursor.prepare(scope, tabId, "prefix-next")
        val kept = cursor.prepare(scope, "keep", "prefix-next")

        cursor.retainOnly(scope, setOf("keep"))

        assertFalse(cursor.commit(removed))
        assertTrue(cursor.commit(kept))
        assertEquals("prefix-next", cursor.prepare(scope, tabId, "prefix-next").output)
        assertEquals("!", cursor.prepare(scope, "keep", "prefix-next!").output)
        assertEquals("-next", cursor.prepare(other, tabId, "prefix-next").output)
    }

    @Test
    fun retainingAnEmptySetRemovesCommittedAndPlaceholderEntriesOnlyInThatScope() {
        val other = scope.copy(owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "other"))
        accept(cursor, "prefix")
        accept(cursor, "prefix", other)
        val placeholder = cursor.prepare(scope, "first-read", "first")

        cursor.retainOnly(scope, emptySet())

        assertFalse(cursor.commit(placeholder))
        assertEquals("prefix-next", cursor.prepare(scope, tabId, "prefix-next").output)
        assertEquals("-next", cursor.prepare(other, tabId, "prefix-next").output)
    }

    @Test
    fun clearingAFirstPreparedReadCannotResurrectItAfterTheTabIsPreparedAgain() {
        val stale = cursor.prepare(scope, tabId, "old")
        cursor.clear(scope, tabId)
        val fresh = cursor.prepare(scope, tabId, "new")

        assertFalse(cursor.commit(stale))
        assertTrue(cursor.commit(fresh))
        assertFalse(cursor.commit(stale))
        assertEquals("-next", cursor.prepare(scope, tabId, "new-next").output)
    }

    @Test
    fun clearingAFirstPreparedReadCannotRecreateAMissingEntry() {
        val stale = cursor.prepare(scope, tabId, "old")
        cursor.clear(scope, tabId)

        assertFalse(cursor.commit(stale))
        assertEquals("old-next", cursor.prepare(scope, tabId, "old-next").output)
    }

    @Test
    fun pruningAFirstPreparedReadCannotResurrectItAfterRecreation() {
        val stale = cursor.prepare(scope, tabId, "old")
        cursor.retainOnly(scope, emptySet())
        val fresh = cursor.prepare(scope, tabId, "fresh")

        assertFalse(cursor.commit(stale))
        assertTrue(cursor.commit(fresh))
        assertEquals("-next", cursor.prepare(scope, tabId, "fresh-next").output)
    }

    @Test
    fun aLaterSuccessfulCommitRejectsAnEarlierTokenWithoutRollingBackOutput() {
        val earlier = cursor.prepare(scope, tabId, "prefix")
        val later = cursor.prepare(scope, tabId, "prefix-next")
        assertTrue(cursor.commit(later))
        assertFalse(cursor.commit(earlier))
        assertEquals("!", cursor.prepare(scope, tabId, "prefix-next!").output)
    }

    @Test
    fun aTokenCanCommitOnlyOnce() {
        val read = cursor.prepare(scope, tabId, "prefix")
        assertTrue(cursor.commit(read))
        assertFalse(cursor.commit(read))
        assertEquals("-next", cursor.prepare(scope, tabId, "prefix-next").output)
    }

    @Test
    fun aTokenCannotCommitThroughAnotherCursorInstance() {
        val other = TerminalOutputCursor()
        val read = cursor.prepare(scope, tabId, "prefix")

        assertFalse(other.commit(read))
        assertTrue(cursor.commit(read))
        assertEquals("prefix-next", other.prepare(scope, tabId, "prefix-next").output)
    }

    @Test(timeout = 10_000)
    fun aConcurrentLateCommitCannotReplaceTheNewerCommittedSnapshot() {
        val executor = Executors.newSingleThreadExecutor()
        val prepared = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val late = executor.submit<Boolean> {
                val read = cursor.prepare(scope, tabId, "prefix")
                prepared.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                cursor.commit(read)
            }
            assertTrue(prepared.await(5, TimeUnit.SECONDS))
            accept(cursor, "prefix-new")
            release.countDown()

            assertFalse(late.get(5, TimeUnit.SECONDS))
            assertEquals("!", cursor.prepare(scope, tabId, "prefix-new!").output)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 10_000)
    fun concurrentCommitsFromOneVersionHaveExactlyOneSuccessfulCompareAndSet() {
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val snapshots = listOf("prefix-A", "prefix-B")
        val reads = snapshots.map { cursor.prepare(scope, tabId, it) }
        try {
            val commits = reads.map { read ->
                executor.submit<Boolean> {
                    ready.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    cursor.commit(read)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            release.countDown()
            val results = commits.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
            val winner = snapshots[results.indexOf(true)]
            assertEquals("!", cursor.prepare(scope, tabId, "$winner!").output)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun entryLimitEvictsTheLeastRecentlyPreparedTab() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        accept(local, "A", tab = "a")
        accept(local, "B", tab = "b")
        assertEquals("!", local.prepare(scope, "a", "A!").output)
        accept(local, "C", tab = "c")

        assertEquals("!", local.prepare(scope, "a", "A!").output)
        assertEquals("!", local.prepare(scope, "c", "C!").output)
        assertEquals("B!", local.prepare(scope, "b", "B!").output)
    }

    @Test
    fun successfulCommitRefreshesRecencyAfterAnotherTabWasPrepared() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        accept(local, "A", tab = "a")
        accept(local, "B", tab = "b")
        val pending = local.prepare(scope, "a", "A!")
        local.prepare(scope, "b", "B")
        assertTrue(local.commit(pending))
        accept(local, "C", tab = "c")

        assertEquals("?", local.prepare(scope, "a", "A!?").output)
        assertEquals("!", local.prepare(scope, "c", "C!").output)
        assertEquals("B!", local.prepare(scope, "b", "B!").output)
    }

    @Test
    fun rejectedStaleCommitCannotRefreshTheCurrentEntryRecency() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        accept(local, "A", tab = "a")
        val stale = local.prepare(scope, "a", "A-old")
        accept(local, "A-new", tab = "a")
        accept(local, "B", tab = "b")

        assertFalse(local.commit(stale))
        accept(local, "C", tab = "c")

        assertEquals("!", local.prepare(scope, "b", "B!").output)
        assertEquals("!", local.prepare(scope, "c", "C!").output)
        assertEquals("A-new!", local.prepare(scope, "a", "A-new!").output)
    }

    @Test
    fun placeholdersCountTowardTheEntryLimitAndEvictedFirstTokensCannotCommit() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        val first = local.prepare(scope, "a", "A")
        val second = local.prepare(scope, "b", "B")
        val third = local.prepare(scope, "c", "C")

        assertFalse(local.commit(first))
        assertTrue(local.commit(second))
        assertTrue(local.commit(third))
        assertFalse(local.commit(first))
    }

    @Test
    fun abandonedPlaceholdersCanOnlyCauseConservativeRereads() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        accept(local, "prefix")
        local.prepare(scope, "abandoned-1", "unreturned")
        local.prepare(scope, "abandoned-2", "unreturned")

        val reread = local.prepare(scope, tabId, "prefix-new")
        assertEquals("prefix-new", reread.output)
        assertTrue(local.commit(reread))
        assertEquals("!", local.prepare(scope, tabId, "prefix-new!").output)
    }

    @Test
    fun defaultEntryLimitIsSixtyFourIncludingUncommittedReads() {
        val reads = (0..64).map { cursor.prepare(scope, "tab-$it", "output-$it") }
        assertFalse(cursor.commit(reads.first()))
        assertTrue(cursor.commit(reads[1]))
        assertTrue(cursor.commit(reads.last()))
    }

    @Test
    fun byteBudgetUsesUtf16LengthAndAllowsAnExactFitWithoutTruncatingDelivery() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 6)
        val exact = "🙂a"
        accept(local, exact)
        val oversized = local.prepare(scope, tabId, "${exact}b")
        assertEquals("b", oversized.output)
        assertTrue(local.commit(oversized))

        assertEquals("${exact}b", local.prepare(scope, tabId, "${exact}b").output)
    }

    @Test
    fun aSingleBmpCharacterFitsTheUtf16BudgetWithoutUtf8Weighting() {
        val local = TerminalOutputCursor(maxEntries = 1, maxBytes = 2)
        accept(local, "中")

        assertEquals("!", local.prepare(scope, tabId, "中!").output)
    }

    @Test
    fun oversizedPreparationDoesNotDropTheCachedSnapshotBeforeCommit() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 6)
        accept(local, "abc")
        val oversized = local.prepare(scope, tabId, "abc-oversized")
        assertEquals("-oversized", oversized.output)
        assertEquals("!", local.prepare(scope, tabId, "abc!").output)

        assertTrue(local.commit(oversized))
        assertEquals("abc-oversized!", local.prepare(scope, tabId, "abc-oversized!").output)
    }

    @Test
    fun oversizedFirstReadIsReturnedWholeAndDoesNotEvictOtherWarmSnapshots() {
        val local = TerminalOutputCursor(maxEntries = 4, maxBytes = 8)
        accept(local, "ok", tab = "warm")
        val oversized = local.prepare(scope, tabId, "larger than the cache")
        assertEquals("larger than the cache", oversized.output)
        assertTrue(local.commit(oversized))

        assertEquals("!", local.prepare(scope, "warm", "ok!").output)
        assertEquals("larger than the cache", local.prepare(scope, tabId, "larger than the cache").output)
    }

    @Test
    fun oversizedCommitInvalidatesSiblingTokensBeforeANewEntryIsCreated() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 6)
        accept(local, "abc")
        val stale = local.prepare(scope, tabId, "ab")
        val oversized = local.prepare(scope, tabId, "abc-too-large")
        assertTrue(local.commit(oversized))
        val fresh = local.prepare(scope, tabId, "new")

        assertFalse(local.commit(stale))
        assertTrue(local.commit(fresh))
        assertFalse(local.commit(oversized))
        assertEquals("!", local.prepare(scope, tabId, "new!").output)
    }

    @Test
    fun defaultTextBudgetIsFourMebibytes() {
        val exact = "x".repeat(2 * 1024 * 1024)
        accept(cursor, exact)
        val oversized = cursor.prepare(scope, tabId, "${exact}!")
        assertEquals("!", oversized.output)
        assertTrue(cursor.commit(oversized))

        assertEquals("${exact}!", cursor.prepare(scope, tabId, "${exact}!").output)
    }

    @Test
    fun totalTextBudgetEvictsLeastRecentlyUsedSnapshotsAcrossEntries() {
        val local = TerminalOutputCursor(maxEntries = 4, maxBytes = 12)
        accept(local, "aaa", tab = "a")
        accept(local, "bbb", tab = "b")
        local.prepare(scope, "a", "aaa")
        accept(local, "cc", tab = "c")

        assertEquals("!", local.prepare(scope, "a", "aaa!").output)
        assertEquals("!", local.prepare(scope, "c", "cc!").output)
        assertEquals("bbb!", local.prepare(scope, "b", "bbb!").output)
    }

    @Test
    fun oneCommitCanEvictSeveralOlderSnapshotsToSatisfyTheTextBudget() {
        val local = TerminalOutputCursor(maxEntries = 5, maxBytes = 12)
        accept(local, "aa", tab = "a")
        accept(local, "bb", tab = "b")
        accept(local, "cc", tab = "c")
        accept(local, "dddd", tab = "d")

        assertEquals("!", local.prepare(scope, "c", "cc!").output)
        assertEquals("!", local.prepare(scope, "d", "dddd!").output)
        assertEquals("aa!", local.prepare(scope, "a", "aa!").output)
        assertEquals("bb!", local.prepare(scope, "b", "bb!").output)
    }

    @Test
    fun replacingASnapshotReleasesItsPreviousByteWeight() {
        val local = TerminalOutputCursor(maxEntries = 3, maxBytes = 12)
        accept(local, "abcdef", tab = "a")
        accept(local, "uv", tab = "a")
        accept(local, "wxyz", tab = "b")

        assertEquals("!", local.prepare(scope, "a", "uv!").output)
        assertEquals("!", local.prepare(scope, "b", "wxyz!").output)
    }

    @Test
    fun clearingReleasesTheRemovedSnapshotByteWeight() {
        val local = TerminalOutputCursor(maxEntries = 3, maxBytes = 8)
        accept(local, "aaaa", tab = "a")
        local.clear(scope, "a")
        accept(local, "bb", tab = "b")
        accept(local, "cc", tab = "c")

        assertEquals("!", local.prepare(scope, "b", "bb!").output)
        assertEquals("!", local.prepare(scope, "c", "cc!").output)
    }

    @Test
    fun pruningReleasesByteWeightWithoutEvictingAnotherScope() {
        val local = TerminalOutputCursor(maxEntries = 5, maxBytes = 12)
        val other = scope.copy(sourceIdentity = "other")
        accept(local, "aa", tab = "a")
        accept(local, "bb", tab = "b")
        accept(local, "zz", other, "z")
        local.retainOnly(scope, emptySet())
        accept(local, "cc", tab = "c")
        accept(local, "dd", tab = "d")

        assertEquals("!", local.prepare(other, "z", "zz!").output)
        assertEquals("!", local.prepare(scope, "c", "cc!").output)
        assertEquals("!", local.prepare(scope, "d", "dd!").output)
    }

    @Test
    fun capacityIsGlobalWhileSnapshotsRemainScoped() {
        val local = TerminalOutputCursor(maxEntries = 2, maxBytes = 100)
        val second = scope.copy(sourceIdentity = "second")
        val third = scope.copy(mode = ExecutionMode.REMOTE_SSH)
        accept(local, "prefix")
        accept(local, "prefix", second)
        local.prepare(scope, tabId, "prefix")
        accept(local, "prefix", third)

        assertEquals("!", local.prepare(scope, tabId, "prefix!").output)
        assertEquals("!", local.prepare(third, tabId, "prefix!").output)
        assertEquals("prefix!", local.prepare(second, tabId, "prefix!").output)
    }

    @Test
    fun entryEvictionAndRecreationRejectAnOldCommittedEntryToken() {
        val local = TerminalOutputCursor(maxEntries = 1, maxBytes = 100)
        accept(local, "prefix")
        val stale = local.prepare(scope, tabId, "prefix-old")
        local.prepare(scope, "evicting-placeholder", "other")
        val fresh = local.prepare(scope, tabId, "prefix-new")

        assertEquals("prefix-new", fresh.output)
        assertFalse(local.commit(stale))
        assertTrue(local.commit(fresh))
        assertEquals("!", local.prepare(scope, tabId, "prefix-new!").output)
    }

    @Test
    fun byteEvictionAndRecreationRejectAnOldToken() {
        val local = TerminalOutputCursor(maxEntries = 3, maxBytes = 8)
        accept(local, "aaa")
        val stale = local.prepare(scope, tabId, "aaab")
        accept(local, "bb", tab = "b")
        val fresh = local.prepare(scope, tabId, "new")

        assertFalse(local.commit(stale))
        assertTrue(local.commit(fresh))
        assertEquals("!", local.prepare(scope, tabId, "new!").output)
    }

    @Test
    fun aNewCursorAlwaysStartsColdEvenWithIdenticalScopeAndTab() {
        accept(cursor, "prefix")
        val restarted = TerminalOutputCursor()
        assertEquals("prefix-new", restarted.prepare(scope, tabId, "prefix-new").output)
        accept(restarted, "prefix-new")
        assertEquals("-new", cursor.prepare(scope, tabId, "prefix-new").output)
        assertEquals("!", restarted.prepare(scope, tabId, "prefix-new!").output)
    }

    @Test
    fun rollingAndReplacedScreensCommitTheirWholeCurrentSnapshot() {
        accept(cursor, "one\ntwo\n")
        val rolled = cursor.prepare(scope, tabId, "two\nthree\n")
        assertEquals("three\n", rolled.output)
        assertTrue(cursor.commit(rolled))
        val replaced = cursor.prepare(scope, tabId, "fresh screen\n")
        assertEquals("fresh screen\n", replaced.output)
        assertTrue(cursor.commit(replaced))
        assertEquals("more\n", cursor.prepare(scope, tabId, "fresh screen\nmore\n").output)
    }

    @Test
    fun deltaPreservesAllEightExistingCases() {
        val cases = listOf(
            Triple("previous output", "", ""),
            Triple("", "", ""),
            Triple("", "first output", "first output"),
            Triple("same output", "same output", ""),
            Triple("abc", "abcXYZ", "XYZ"),
            Triple("start:abc", "abcXYZ", "XYZ"),
            Triple("ababa", "abac", "c"),
            Triple("abc", "XYZ", "XYZ")
        )
        for ((previous, current, expected) in cases) {
            assertEquals(expected, outputDelta(previous, current))
        }
    }

    @Test
    fun deltaPreservesUnicodeControlCharactersAndCompleteOverlap() {
        assertEquals("🧪尾", outputDelta("header:猫🙂\n", "猫🙂\n🧪尾"))
        assertEquals("\u001b[2J", outputDelta("a\u0000b", "\u0000b\u001b[2J"))
        assertEquals("", outputDelta("discard:猫🙂", "猫🙂"))
        assertEquals("🙂", outputDelta("before\r\n", "before\r\n🙂"))
        assertEquals("progress 20%\r", outputDelta("progress 10%\r", "progress 20%\r"))
        assertEquals("\uDE00tail", outputDelta("prefix\uD83D", "\uD83D\uDE00tail"))
    }

    @Test(timeout = 10_000)
    fun longRepeatedTextFindsTheLongestOverlapWithoutQuadraticScanning() {
        val half = 125_000
        val previous = "a".repeat(half * 2)
        val tail = "b" + "a".repeat(half - 1)
        val current = "a".repeat(half) + tail
        assertEquals(tail, outputDelta(previous, current))
    }

    @Test(timeout = 10_000)
    fun longRepeatedTextWithNoOverlapReturnsTheEntireCurrentScreen() {
        val repeated = "a".repeat(160_000)
        val current = "${repeated}b"
        assertEquals(current, outputDelta("${repeated}c", current))
    }

    @Test
    fun randomizedDeltasMatchAnIndependentSmallReference() {
        val random = Random(42)
        repeat(2_000) { case ->
            val previous = randomText(random)
            val current = when (random.nextInt(5)) {
                0 -> randomText(random)
                1 -> previous + randomText(random)
                2 -> previous.takeLast(random.nextInt(previous.length + 1)) + randomText(random)
                3 -> previous.take(random.nextInt(previous.length + 1))
                else -> previous
            }
            assertEquals("case=$case", referenceDelta(previous, current), outputDelta(previous, current))
        }
    }

    @Test
    fun randomizedAbandonedAndEmptyReadsPreserveTheLastCommittedSnapshot() {
        val random = Random(142)
        var deliveredSnapshot = ""
        repeat(500) { case ->
            val current = when (random.nextInt(4)) {
                0 -> ""
                1 -> randomText(random)
                2 -> deliveredSnapshot.takeLast(12) + randomText(random)
                else -> deliveredSnapshot
            }
            val full = random.nextBoolean()
            val abandoned = cursor.prepare(scope, tabId, current, full)
            assertEquals(
                "abandoned case=$case",
                if (full) current else referenceDelta(deliveredSnapshot, current),
                abandoned.output
            )
            val pending = cursor.prepare(scope, tabId, current)
            assertEquals("case=$case", referenceDelta(deliveredSnapshot, current), pending.output)
            assertEquals(current.isNotEmpty(), cursor.commit(pending))
            if (current.isNotEmpty()) deliveredSnapshot = current
        }
    }

    private fun accept(
        target: TerminalOutputCursor,
        current: String,
        targetScope: TerminalOutputScope = scope,
        tab: String = tabId
    ) {
        assertTrue(target.commit(target.prepare(targetScope, tab, current)))
    }

    private fun randomText(random: Random): String {
        val alphabet = listOf("a", "b", "c", "🙂", "中", "\n", "\r", "\u0000")
        return buildString {
            repeat(random.nextInt(24)) { append(alphabet[random.nextInt(alphabet.size)]) }
        }
    }

    private fun referenceDelta(previous: String, current: String): String {
        val overlap = (0..minOf(previous.length, current.length)).last { length ->
            previous.takeLast(length) == current.take(length)
        }
        return current.drop(overlap)
    }
}
