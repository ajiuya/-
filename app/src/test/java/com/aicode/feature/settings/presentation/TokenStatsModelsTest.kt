package com.aicode.feature.settings.presentation

import com.aicode.feature.agent.data.local.dao.DayCallStats
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenStatsModelsTest {
    private val valid = LlmCallRecordEntity(createdAt = 0, outputTokens = 120, ttfbMillis = 1000, durationMillis = 4000)

    @Test
    fun outputRateUsesTheSameAttemptsTimeAfterItsFirstToken() {
        assertEquals(40.0, valid.outputTokensAfterFirstTokenPerSecond()!!, 0.000001)
        assertEquals(120.0, valid.copy(ttfbMillis = 0, durationMillis = 1000).outputTokensAfterFirstTokenPerSecond()!!, 0.000001)
        assertEquals(0.5, valid.copy(outputTokens = 1, ttfbMillis = 0, durationMillis = 2000).outputTokensAfterFirstTokenPerSecond()!!, 0.000001)
        assertTrue(valid.copy(outputTokens = Int.MAX_VALUE, ttfbMillis = 0, durationMillis = 1)
            .outputTokensAfterFirstTokenPerSecond()!!.isFinite())
    }

    @Test
    fun outputRateRejectsUnknownLegacyAndInvalidAttemptTiming() {
        val excluded = listOf(
            valid.copy(kind = "compaction"), valid.copy(kind = "vision"), valid.copy(kind = "title"),
            valid.copy(status = "error"), valid.copy(status = "cancelled"),
            valid.copy(outputTokens = 0), valid.copy(outputTokens = -1),
            valid.copy(ttfbMillis = null), valid.copy(durationMillis = null),
            valid.copy(ttfbMillis = -1), valid.copy(durationMillis = -1),
            valid.copy(ttfbMillis = 4000), valid.copy(ttfbMillis = 4001),
            valid.copy(ttfbMillis = Int.MIN_VALUE, durationMillis = Int.MAX_VALUE)
        )
        excluded.forEach { assertNull(it.toString(), it.outputTokensAfterFirstTokenPerSecond()) }
    }

    @Test
    fun localWindowsAreBoundedAndUseNaturalDaysAcrossBothDstTransitions() {
        val zone = ZoneId.of("America/New_York")
        for (date in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            val now = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val today = tokenStatsWindow(TokenStatsPeriod.TODAY, now, zone)
            assertEquals(24, today.bucketKeys.size)
            assertEquals(date.toEpochDay() * 24, today.bucketKeys.first())
            assertEquals(date.toEpochDay() * 24 + 23, today.bucketKeys.last())
            val actualHours = (today.endMillis - today.startMillis) / 3_600_000
            assertEquals(if (date.monthValue == 3) 23L else 25L, actualHours)
            for ((period, days) in listOf(TokenStatsPeriod.LAST_7_DAYS to 7, TokenStatsPeriod.LAST_30_DAYS to 30)) {
                val window = tokenStatsWindow(period, now, zone)
                assertEquals(days, window.bucketKeys.size)
                assertEquals(date.minusDays(days - 1L).toEpochDay(), window.bucketKeys.first())
                assertEquals(date.toEpochDay(), window.bucketKeys.last())
                assertEquals(date.minusDays(days - 1L).atStartOfDay(zone).toInstant().toEpochMilli(), window.startMillis)
            }
        }
    }

    @Test
    fun allHistoryChartsContainOnly52LocalMondayWeeksEvenWithDecadesOfHistory() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDate.of(2026, 12, 1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val window = tokenStatsWindow(TokenStatsPeriod.ALL, now, zone)
        assertEquals(52, window.bucketKeys.size)
        assertEquals(LocalDate.of(2026, 11, 30).toEpochDay(), window.bucketKeys.last())
        assertTrue(window.bucketKeys.zipWithNext().all { (a, b) -> b - a == 7L })
        val current = point(window.bucketKeys.last(), calls = 2)
        val padded = padTokenStatsTrend(window, listOf(point(0, calls = 100), current))
        assertEquals(52, padded.size)
        assertEquals(current, padded.last())
        assertEquals(2, padded.sumOf { it.calls })
        assertEquals(51, padded.count { it.health() == TokenStatsHealth.EMPTY })
    }

    @Test
    fun cancellationsAreSeparateAndEmptyBucketsNeverBecomeHealthySuccesses() {
        assertNull(tokenStatsSuccessRate(0, 0, 0))
        assertNull(tokenStatsSuccessRate(3, 0, 3))
        assertEquals(0.5, tokenStatsSuccessRate(5, 1, 3)!!, 0.0)
        assertEquals(TokenStatsHealth.EMPTY, point(0).health())
        assertEquals(TokenStatsHealth.CANCELLED, point(0, calls = 3, cancelled = 3).health())
        assertEquals(TokenStatsHealth.ERROR, point(0, calls = 4, errors = 1, cancelled = 3).health())
        assertEquals(TokenStatsHealth.WARNING, point(0, calls = 5, errors = 1, cancelled = 3).health())
        assertEquals(TokenStatsHealth.SUCCESS, point(0, calls = 4, cancelled = 3).health())
    }

    @Test
    fun filterRevisionsResetAllPagesAtomicallyAndPageClampingKeepsTenRows() {
        val original = TokenStatsSelection(callsPage = 4, providersPage = 2, modelsPage = 1)
        val changed = original.select(original.filters.copy(callKind = "chat", callStatus = "cancelled"))
        assertEquals(1L, changed.revision)
        assertEquals(0, changed.callsPage)
        assertEquals(0, changed.providersPage)
        assertEquals(0, changed.modelsPage)
        assertEquals(changed, changed.select(changed.filters))
        assertEquals(0, tokenStatsPage(5, 0, TOKEN_STATS_CALLS_PAGE_SIZE))
        assertEquals(0, tokenStatsPage(5, 10, TOKEN_STATS_CALLS_PAGE_SIZE))
        assertEquals(1, tokenStatsPage(5, 11, TOKEN_STATS_CALLS_PAGE_SIZE))
        assertEquals(2, tokenStatsPage(5, 30, TOKEN_STATS_CALLS_PAGE_SIZE))
        assertEquals(0, tokenStatsPage(-1, 30, TOKEN_STATS_CALLS_PAGE_SIZE))
    }

    private fun point(day: Long, calls: Int = 0, errors: Int = 0, cancelled: Int = 0) =
        DayCallStats(day, 0, 0, 0, calls, errors, null, null, cancelled = cancelled)
}
