package com.aicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class LlmCallRecordStatsRoomTest {
    private lateinit var database: AgentDatabase
    private val executor = Executors.newSingleThreadExecutor()
    private val dao get() = database.llmCallRecordDao()
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2026, 12, 1)
    private val timestamp = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun prepare() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor(executor).setTransactionExecutor(executor).build()
    }

    @After
    fun release() {
        try {
            if (::database.isInitialized) database.close()
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun summaryWeightsOnlyValidSuccessfulChatAttemptPairsAndLeavesLegacyTimingUnknown() = runBlocking {
        val a = record(1).copy(outputTokens = 100, ttfbMillis = 100, durationMillis = 1100)
        val b = record(2).copy(outputTokens = 200, ttfbMillis = 300, durationMillis = 4300)
        val invalid = listOf(
            a.copy(id = 3, status = "error"), a.copy(id = 4, status = "cancelled"),
            a.copy(id = 5, kind = "compaction"), a.copy(id = 6, kind = "vision"), a.copy(id = 7, kind = "title"),
            a.copy(id = 8, outputTokens = 0), a.copy(id = 9, outputTokens = -1),
            a.copy(id = 10, ttfbMillis = null), a.copy(id = 11, durationMillis = null),
            a.copy(id = 12, ttfbMillis = -1), a.copy(id = 13, ttfbMillis = 1100),
            a.copy(id = 14, ttfbMillis = 1101), a.copy(id = 15, durationMillis = -1)
        )
        (listOf(a, b) + invalid).forEach { dao.insert(it) }
        val summary = dao.getSummary(0).first()
        assertEquals(15, summary.calls)
        assertEquals(1, summary.errors)
        assertEquals(1, summary.cancelled)
        assertEquals(60.0, summary.outputTokensPerSecond!!, 0.000001)
        assertEquals(200.0, summary.avgTtfbMillis!!, 0.0)
        dao.deleteAll()
        invalid.forEach { dao.insert(it) }
        assertNull(dao.getSummary(0).first().outputTokensPerSecond)
        assertNull(dao.getSummary(0).first().avgTtfbMillis)
        dao.deleteAll()
        dao.insert(a.copy(ttfbMillis = null, durationMillis = null))
        assertNull(dao.getSummary(0).first().outputTokensPerSecond)
        assertNull(dao.getRecentCalls(0, 10, 0).first().single().record.ttfbMillis)
    }

    @Test
    fun providerModelCostGroupsRetainIndependentRatesAndBothCacheTokenKinds() = runBlocking {
        val records = listOf(
            record(1).copy(providerId = "provider-a", model = "same-model", inputTokens = 100, cachedInputTokens = 25, outputTokens = 10, cacheCreationTokens = 5),
            record(2).copy(providerId = "provider-b", model = "same-model", inputTokens = 200, cachedInputTokens = 50, outputTokens = 20, cacheCreationTokens = 10),
            record(3).copy(providerId = "provider-a", model = "same-model", inputTokens = 300, cachedInputTokens = 75, outputTokens = 30, cacheCreationTokens = 15, status = "cancelled"),
            record(4).copy(providerId = "provider-a", model = "other-model", inputTokens = 400, outputTokens = 40, status = "error")
        )
        records.forEach { dao.insert(it) }
        val costs = dao.getModelProviderCostStats(0).first().associateBy { it.providerId to it.model }
        assertEquals(3, costs.size)
        assertEquals(ModelProviderCostStats("provider-a", "same-model", 400, 100, 40, 20), costs["provider-a" to "same-model"])
        assertEquals(ModelProviderCostStats("provider-b", "same-model", 200, 50, 20, 10), costs["provider-b" to "same-model"])
        assertEquals(listOf("provider-a"), dao.getProviderStats(0, providerId = "provider-a").first().map { it.providerId })
        assertEquals(1, dao.getProviderStats(0, providerId = "provider-a").first().single().cancelled)
        val models = dao.getModelStats(0, model = "same-model").first()
        assertEquals(3, models.single().calls)
        assertEquals(1, models.single().cancelled)
        assertEquals(600L, models.single().inputTokens)
        assertEquals(listOf(1L), dao.getRecentCalls(0, 10, 0, "provider-a", "same-model", "chat", "success").first().map { it.record.id })
        assertNull(dao.getRecentCalls(0, 10, 0, "provider-a").first().first().providerName)
    }

    @Test
    fun countAndTenRowPagesUseExactlyTheSameFiltersAndStableIdTieBreaking() = runBlocking {
        val rows = (1L..23L).map { record(it) } + listOf(
            record(24).copy(status = "cancelled"), record(25).copy(status = "error"),
            record(26).copy(kind = "compaction"), record(27).copy(kind = "title"), record(28).copy(kind = "vision"),
            record(29).copy(providerId = "other-provider"), record(30).copy(model = "other-model"),
            record(31).copy(createdAt = timestamp - 1)
        )
        rows.forEach { dao.insert(it) }
        val filters = listOf(
            listOf(null, null, null, null), listOf("provider", "model", "chat", "success"),
            listOf(null, null, "chat", "cancelled"), listOf(null, null, "chat", "error"),
            listOf(null, null, "compaction", null), listOf(null, null, "title", null),
            listOf(null, null, "vision", null), listOf("other-provider", null, null, null),
            listOf(null, "other-model", null, null), listOf("missing", "model", "chat", "success"),
            listOf("provider", "model", "compaction", "cancelled")
        )
        for ((provider, model, kind, status) in filters) {
            val expected = rows.filter {
                it.createdAt >= timestamp && (provider == null || provider == it.providerId) &&
                    (model == null || model == it.model) && (kind == null || kind == it.kind) &&
                    (status == null || status == it.status)
            }.sortedWith(compareByDescending<LlmCallRecordEntity> { it.createdAt }.thenByDescending { it.id })
            assertEquals(expected.size, dao.getCallsCount(timestamp, provider, model, kind, status).first())
            val actual = (0..expected.size / 10).flatMap { page ->
                val records = dao.getRecentCalls(timestamp, 10, page * 10, provider, model, kind, status).first()
                assertTrue(records.size <= 10)
                records.map { it.record.id }
            }
            assertEquals(expected.map { it.id }, actual)
            assertEquals(actual.size, actual.distinct().size)
        }
    }

    @Test
    fun dayHourAndBoundedLocalWeekQueriesCountCancelledSeparately() = runBlocking {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monday = date.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        listOf(
            record(1).copy(createdAt = start), record(2).copy(createdAt = start + 1000, status = "error"),
            record(3).copy(createdAt = start + 2000, status = "cancelled"),
            record(4).copy(createdAt = end - 1, status = "cancelled"),
            record(5).copy(createdAt = start - 1), record(6).copy(createdAt = end),
            record(7).copy(createdAt = monday - 1), record(8).copy(createdAt = start, providerId = "other")
        ).forEach { dao.insert(it) }
        val days = dao.getTrendStats(start, end, false, false, "provider", "model").first()
        assertEquals(1, days.size)
        assertEquals(date.toEpochDay(), days.single().day)
        assertEquals(4, days.single().calls)
        assertEquals(1, days.single().errors)
        assertEquals(2, days.single().cancelled)
        val hours = dao.getTrendStats(start, end, true, false, "provider", "model").first()
        assertEquals(listOf(date.toEpochDay() * 24, date.toEpochDay() * 24 + 23), hours.map { it.day })
        assertEquals(listOf(1, 1), hours.map { it.cancelled })
        val weeks = dao.getTrendStats(monday, end, false, true, "provider", "model").first()
        assertEquals(listOf(date.minusDays(1).toEpochDay()), weeks.map { it.day })
        assertEquals(5, weeks.single().calls)
        assertEquals(2, weeks.single().cancelled)
        val offset = TimeZone.getDefault().getOffset(start).toLong()
        assertEquals(2, dao.getDayStats(start, offset, "provider", "model").first().first().cancelled)
        assertEquals(1, dao.getHourStats(start, offset, "provider", "model").first().first().cancelled)
    }

    private fun record(id: Long) = LlmCallRecordEntity(
        id = id, providerId = "provider", model = "model", inputTokens = 1, createdAt = timestamp
    )
}
