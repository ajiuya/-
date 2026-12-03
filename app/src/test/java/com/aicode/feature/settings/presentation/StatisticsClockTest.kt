package com.aicode.feature.settings.presentation

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatisticsClockTest {
    @Test
    fun clockEmitsAtLocalMidnightAndForSameDateZoneChangesWithoutRepeatingMinuteTicks() = runTest {
        var zone = ZoneId.of("America/New_York")
        val firstDate = LocalDate.of(2026, 12, 1)
        val base = firstDate.atTime(23, 59, 50).atZone(zone).toInstant().toEpochMilli()
        var reads = 0
        val dates = mutableListOf<TokenStatsDate>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            tokenStatsDates(
                nowMillis = { reads++; base + testScheduler.currentTime }, zone = { zone },
                dispatcher = UnconfinedTestDispatcher(testScheduler)
            )
                .collect { dates += it }
        }
        runCurrent()
        assertEquals(listOf(TokenStatsDate(firstDate, zone)), dates)
        advanceTimeBy(9_999)
        runCurrent()
        assertEquals(1, dates.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(TokenStatsDate(firstDate.plusDays(1), zone), dates.last())
        assertEquals(2, dates.size)
        advanceTimeBy(180_000)
        runCurrent()
        assertEquals(2, dates.size)
        zone = ZoneId.of("America/Toronto")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(TokenStatsDate(firstDate.plusDays(1), zone), dates.last())
        assertEquals(3, dates.size)
        job.cancelAndJoin()
        val readsAtCancellation = reads
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals(readsAtCancellation, reads)
    }

    @Test
    fun clockRecomputesTheLocalDateWhenTheSystemZoneMovesAcrossTheDateBoundary() = runTest {
        var zone = ZoneId.of("UTC")
        val date = LocalDate.of(2026, 12, 1)
        val base = date.atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
        val dates = mutableListOf<TokenStatsDate>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            tokenStatsDates({ base + testScheduler.currentTime }, { zone }, UnconfinedTestDispatcher(testScheduler)).collect { dates += it }
        }
        runCurrent()
        zone = ZoneId.of("America/Los_Angeles")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(TokenStatsDate(date.minusDays(1), zone), dates.last())
        zone = ZoneId.of("Asia/Tokyo")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(TokenStatsDate(date, zone), dates.last())
        assertEquals(3, dates.size)
        job.cancelAndJoin()
    }

    @Test
    fun unchangedFiltersRebuildAndCancelTheirQueriesAtMidnightForEveryBoundedPeriod() = runTest {
        val zone = ZoneId.of("Asia/Shanghai")
        val date = LocalDate.of(2026, 12, 1)
        for ((period, size) in listOf(
            TokenStatsPeriod.TODAY to 24,
            TokenStatsPeriod.LAST_7_DAYS to 7,
            TokenStatsPeriod.LAST_30_DAYS to 30,
            TokenStatsPeriod.ALL to 52
        )) {
            val base = date.atTime(23, 59, 50).atZone(zone).toInstant().toEpochMilli() - testScheduler.currentTime
            val selections = MutableStateFlow(TokenStatsSelection(
                filters = TokenStatsFilters(period, "provider-a", "model-a", "chat", "success"),
                revision = 7, callsPage = 2
            ))
            val requests = mutableListOf<TokenStatsQuery>()
            val results = mutableListOf<TokenStatsQuery>()
            var cancelledQueries = 0
            val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                tokenStatsQueries(selections, tokenStatsDates({ base + testScheduler.currentTime }, { zone }, UnconfinedTestDispatcher(testScheduler)))
                    .flatMapLatest { query ->
                        requests += query
                        flow {
                            try {
                                emit(query)
                                awaitCancellation()
                            } finally {
                                cancelledQueries++
                            }
                        }
                    }.collect { results += it }
            }
            runCurrent()
            assertEquals(1, requests.size)
            val old = requests.single()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, requests.size)
            assertEquals(1, cancelledQueries)
            val current = requests.last()
            assertEquals(current, results.last())
            assertEquals(old.filters, current.filters)
            assertEquals(7L, current.revision)
            assertEquals(size, current.window.bucketKeys.size)
            assertEquals(date.plusDays(1), current.localDate.date)
            assertEquals(date.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli(), current.window.endMillis)
            val newRecordTime = old.window.endMillis + 1
            assertFalse(newRecordTime < old.window.endMillis)
            assertTrue(newRecordTime >= current.window.startMillis && newRecordTime < current.window.endMillis)
            assertEquals(if (period == TokenStatsPeriod.ALL) 0L else current.window.startMillis, current.startMillis)
            selections.value = selections.value.copy(callsPage = 3)
            runCurrent()
            assertEquals(2, requests.size)
            selections.value = selections.value.select(selections.value.filters.copy(callStatus = "cancelled"))
            runCurrent()
            assertEquals(3, requests.size)
            assertEquals(8L, requests.last().revision)
            assertEquals("cancelled", requests.last().filters.callStatus)
            assertEquals(current.window, requests.last().window)
            job.cancelAndJoin()
        }
    }

    @Test
    fun sameDateZoneChangesRebuildWindowsWithoutAFilterRevisionOrPageChange() = runTest {
        var zone = ZoneId.of("UTC")
        val date = LocalDate.of(2026, 12, 1)
        val base = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val selections = MutableStateFlow(TokenStatsSelection(revision = 4, callsPage = 2))
        val queries = mutableListOf<TokenStatsQuery>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            tokenStatsQueries(selections, tokenStatsDates({ base + testScheduler.currentTime }, { zone }, UnconfinedTestDispatcher(testScheduler)))
                .collect { queries += it }
        }
        runCurrent()
        zone = ZoneId.of("Europe/Paris")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, queries.size)
        assertEquals(queries.first().filters, queries.last().filters)
        assertEquals(queries.first().localDate.date, queries.last().localDate.date)
        assertEquals(4L, queries.last().revision)
        assertEquals(2, selections.value.callsPage)
        assertEquals(queries.first().window.startMillis - 3_600_000, queries.last().window.startMillis)
        assertEquals(queries.first().window.endMillis - 3_600_000, queries.last().window.endMillis)
        job.cancelAndJoin()
    }
}
