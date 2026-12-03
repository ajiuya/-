package com.aicode.feature.settings.presentation

import com.aicode.feature.agent.data.local.dao.DayCallStats
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.time.DayOfWeek
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal const val TOKEN_STATS_CALLS_PAGE_SIZE = 10
internal const val TOKEN_STATS_RANK_PAGE_SIZE = 5

internal data class TokenStatsFilters(
    val period: TokenStatsPeriod = TokenStatsPeriod.LAST_7_DAYS,
    val providerId: String? = null,
    val model: String? = null,
    val callKind: String? = null,
    val callStatus: String? = null
)

internal data class TokenStatsSelection(
    val filters: TokenStatsFilters = TokenStatsFilters(),
    val revision: Long = 0,
    val callsPage: Int = 0,
    val providersPage: Int = 0,
    val modelsPage: Int = 0
) {
    fun select(filters: TokenStatsFilters): TokenStatsSelection =
        if (this.filters == filters) this else TokenStatsSelection(filters, revision + 1)
}

internal data class TokenStatsDate(val date: LocalDate, val zone: ZoneId)

internal fun tokenStatsDates(
    nowMillis: () -> Long = System::currentTimeMillis,
    zone: () -> ZoneId = ZoneId::systemDefault,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<TokenStatsDate> = flow {
    while (true) {
        val currentZone = zone()
        val now = nowMillis()
        val date = Instant.ofEpochMilli(now).atZone(currentZone).toLocalDate()
        emit(TokenStatsDate(date, currentZone))
        val nextMidnight = date.plusDays(1).atStartOfDay(currentZone).toInstant().toEpochMilli()
        delay((nextMidnight - now).coerceIn(1L, 60_000L))
    }
}.distinctUntilChanged().flowOn(dispatcher)

internal data class TokenStatsQuery(
    val filters: TokenStatsFilters,
    val revision: Long,
    val localDate: TokenStatsDate,
    val startMillis: Long,
    val window: TokenStatsWindow
)

internal fun tokenStatsQueries(
    selections: Flow<TokenStatsSelection>,
    dates: Flow<TokenStatsDate> = tokenStatsDates()
): Flow<TokenStatsQuery> = combine(
    selections.map { it.filters to it.revision }.distinctUntilChanged(),
    dates.distinctUntilChanged()
) { (filters, revision), localDate ->
    val midnight = localDate.date.atStartOfDay(localDate.zone).toInstant().toEpochMilli()
    val window = tokenStatsWindow(filters.period, midnight, localDate.zone)
    TokenStatsQuery(filters, revision, localDate, if (filters.period == TokenStatsPeriod.ALL) 0L else window.startMillis, window)
}

internal fun tokenStatsPage(page: Int, total: Int, pageSize: Int): Int =
    page.coerceIn(0, (total.coerceAtLeast(1) - 1) / pageSize)

internal fun LlmCallRecordEntity.outputTokensAfterFirstTokenPerSecond(): Double? {
    val firstToken = ttfbMillis ?: return null
    val duration = durationMillis ?: return null
    if (kind != "chat" || status != "success" || outputTokens <= 0 || firstToken < 0 || firstToken >= duration) {
        return null
    }
    return outputTokens * 1000.0 / (duration.toLong() - firstToken)
}

internal fun tokenStatsSuccessRate(calls: Int, errors: Int, cancelled: Int): Double? {
    val completed = (calls - cancelled).coerceAtLeast(0)
    if (completed == 0) return null
    return ((completed - errors).toDouble() / completed).coerceIn(0.0, 1.0)
}

internal enum class TokenStatsHealth { EMPTY, CANCELLED, SUCCESS, WARNING, ERROR }

internal fun DayCallStats.health(): TokenStatsHealth = when {
    calls <= 0 -> TokenStatsHealth.EMPTY
    calls <= cancelled -> TokenStatsHealth.CANCELLED
    errors <= 0 -> TokenStatsHealth.SUCCESS
    errors >= calls - cancelled -> TokenStatsHealth.ERROR
    else -> TokenStatsHealth.WARNING
}

internal data class TokenStatsWindow(
    val startMillis: Long,
    val endMillis: Long,
    val bucketKeys: List<Long>
)

internal fun tokenStatsWindow(
    period: TokenStatsPeriod,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault()
): TokenStatsWindow {
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return when (period) {
        TokenStatsPeriod.TODAY -> TokenStatsWindow(
            today.atStartOfDay(zone).toInstant().toEpochMilli(), end,
            List(24) { today.toEpochDay() * 24 + it }
        )
        TokenStatsPeriod.LAST_7_DAYS, TokenStatsPeriod.LAST_30_DAYS -> {
            val days = if (period == TokenStatsPeriod.LAST_7_DAYS) 7 else 30
            val first = today.minusDays(days - 1L)
            TokenStatsWindow(
                first.atStartOfDay(zone).toInstant().toEpochMilli(), end,
                List(days) { first.toEpochDay() + it }
            )
        }
        TokenStatsPeriod.ALL -> {
            val lastWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val firstWeek = lastWeek.minusWeeks(51)
            TokenStatsWindow(
                firstWeek.atStartOfDay(zone).toInstant().toEpochMilli(), end,
                List(52) { firstWeek.plusWeeks(it.toLong()).toEpochDay() }
            )
        }
    }
}

internal fun padTokenStatsTrend(window: TokenStatsWindow, trend: List<DayCallStats>): List<DayCallStats> {
    val byBucket = trend.associateBy { it.day }
    return window.bucketKeys.map { key ->
        byBucket[key] ?: DayCallStats(key, 0, 0, 0, 0, 0, null, null)
    }
}

internal fun tokenStatsBucketDate(key: Long, period: TokenStatsPeriod): LocalDate =
    LocalDate.ofEpochDay(if (period == TokenStatsPeriod.TODAY) Math.floorDiv(key, 24L) else key)
