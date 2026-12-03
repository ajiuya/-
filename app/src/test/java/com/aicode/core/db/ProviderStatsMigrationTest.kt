package com.aicode.core.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProviderStatsMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AgentDatabase::class.java)

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "batch12-provider-stats-migration-test.db"
    private val migrationName = "72_add_provider_limits_and_generation_timing.sql"

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun migrationParsesExactlyTheThreeSpecifiedAdditions() {
        assertEquals(74, AgentDatabase.SCHEMA_VERSION)
        val expected = listOf(
            "ALTER TABLE ai_providers ADD COLUMN maxConcurrentRequests INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE agent_messages ADD COLUMN ttfbMillis INTEGER",
            "ALTER TABLE agent_messages ADD COLUMN generationWindowMillis INTEGER"
        )
        assertEquals(expected, SqlScriptSplitter.split(File("src/main/assets/migrations/$migrationName").readText()))
        val migration = MigrationLoader.loadMigrations(context).filterIsInstance<FileMigration>().single { it.version == 72 }
        assertEquals(71, migration.startVersion)
        assertEquals(72, migration.endVersion)
        assertEquals(migrationName, migration.scriptName)
        assertEquals(expected, migration.sqlStatements)
    }

    @Test
    fun newRoomDatabaseUsesMatchingDefaultsAndPersistsStatsWithoutInventingTiming() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sqlite = database.openHelper.writableDatabase
            assertStatsSchema(sqlite)
            val provider = AIProviderEntity("provider", "Fixture", "OPENAI", "", baseUrl = "https://fixture.test", defaultModel = "model")
            val message = AgentMessageEntity("message", "session", "ASSISTANT", "Reply", 1)
            database.aiProviderDao().insertProvider(provider)
            database.agentMessageDao().insert(message)
            assertEquals(provider, database.aiProviderDao().getProviderById(provider.id))
            assertEquals(message, database.agentMessageDao().getMessageById(message.id))
            assertNull(message.toUIMessage().ttfbMillis)
            assertNull(message.toUIMessage().generationWindowMillis)

            for ((index, timing) in listOf(null to null, 0 to 0, 123 to 456, Int.MAX_VALUE to Int.MAX_VALUE).withIndex()) {
                val timed = message.copy(id = "timed-$index", ttfbMillis = timing.first, generationWindowMillis = timing.second,
                    inputTokens = 321, outputTokens = 54, cachedInputTokens = 123)
                database.agentMessageDao().insert(timed)
                assertEquals(timed, database.agentMessageDao().getMessageById(timed.id))
                val ui = timed.toUIMessage()
                assertEquals(timing.first, ui.ttfbMillis)
                assertEquals(timing.second, ui.generationWindowMillis)
                assertEquals(321, ui.inputTokens)
                assertEquals(54, ui.outputTokens)
                assertEquals(123, ui.cachedInputTokens)
            }
            val limited = provider.copy(maxConcurrentRequests = Int.MAX_VALUE)
            database.aiProviderDao().insertProvider(limited)
            assertEquals(limited, database.aiProviderDao().getProviderById(provider.id))
        } finally {
            database.close()
        }
    }

    @Test
    fun migrationFrom71PreservesEveryOldValueAndOnlyAddsTheSpecifiedColumns() {
        lateinit var providerBefore: Map<String, String?>
        lateinit var messageBefore: Map<String, String?>
        lateinit var runBefore: Map<String, String?>
        lateinit var schemaBefore: Map<String, String?>
        helper.createDatabase(databaseName, 71).apply {
            insertRow("ai_providers", linkedMapOf(
                "id" to "provider", "name" to "Keep provider", "type" to "OPENAI", "apiKey" to "fixture-key",
                "multiKeyEnabled" to 1, "apiKeys" to "fixture-key|7", "keyRotationStrategy" to "ROUND_ROBIN",
                "keyFailoverThreshold" to 4, "keyCooldownMinutes" to 9, "keySwitchStatusCodes" to "429,503",
                "baseUrl" to "https://fixture.test/custom", "defaultModel" to "first", "models" to "first\nsecond",
                "selectedModel" to "second", "isEnabled" to 1, "useFullUrl" to 1, "useResponseApi" to 1,
                "anthropicCacheBreakpoints" to 0, "openaiChatCacheKey" to 1, "balanceScriptPath" to "panel.py",
                "balanceRefreshInterval" to 11, "userAgent" to "Keep legacy UA", "customHeaders" to "{\"X-Fixture\":\"value\"}",
                "sortOrder" to 7, "proxyEnabled" to 1, "proxyType" to "HTTP", "proxyHost" to "localhost",
                "proxyPort" to 8080, "proxyUsername" to "fixture-user", "proxyPassword" to "fixture-password",
                "scriptParams" to "{\"fixture\":\"keep\"}"
            ))
            insertRow("agent_messages", linkedMapOf(
                "id" to "message", "sessionId" to "session", "role" to "ASSISTANT", "content" to "Keep reply", "timestamp" to 123,
                "toolCallsJson" to "[]", "toolCallId" to "call", "toolName" to "readFile", "toolArgs" to "{}", "isError" to 1,
                "reasoning" to "Keep reasoning", "signature" to "Keep signature", "attachmentsJson" to "[]", "isCompacted" to 1,
                "isContextSummary" to 0, "isCompactionMarker" to 0, "inputTokens" to 321, "outputTokens" to 54,
                "thinkingBlocksJson" to "[{\"type\":\"redacted_thinking\",\"data\":\"fixture\"}]", "cachedInputTokens" to 123,
                "isContextExcluded" to 1, "compactedBySummaryId" to "summary", "contextInputTokens" to 456,
                "contextInputBudget" to 4096, "contextEstimated" to 0, "contextBreakdownJson" to "{\"chatTokens\":456}",
                "toolActionTitle" to "Keep action", "toolStartedAtMs" to 10, "toolDurationMs" to 20, "turnDurationMs" to 30,
                "modelInputSnapshotJson" to "{\"fixture\":\"input\"}", "continuationOfMessageId" to "earlier", "continuationDraft" to "Keep draft"
            ))
            insertRow("agent_recovery_runs", linkedMapOf(
                "id" to "run", "requestId" to "request", "sessionId" to "session", "generation" to 7,
                "ownerFence" to "owner", "status" to "INTERRUPTED", "step" to 2, "revision" to 3, "committedStep" to 1,
                "createdAt" to 1, "updatedAt" to 2, "endedAt" to null, "resumeSnapshotJson" to "{\"fixture\":\"resume\"}"
            ))
            providerBefore = readRow("ai_providers", "provider")
            messageBefore = readRow("agent_messages", "message")
            runBefore = readRow("agent_recovery_runs", "run")
            schemaBefore = unchangedSchema()
        }.close()

        val database = helper.runMigrationsAndValidate(databaseName, 72, false,
            *MigrationLoader.loadMigrations(context).filter { it.endVersion <= 72 }.toTypedArray())
        try {
            val sqlite = database
            assertEquals(72, sqlite.version)
            assertStatsSchema(sqlite)
            assertEquals(providerBefore + ("maxConcurrentRequests" to "0"), sqlite.readRow("ai_providers", "provider"))
            assertEquals(messageBefore + mapOf("ttfbMillis" to null, "generationWindowMillis" to null), sqlite.readRow("agent_messages", "message"))
            assertEquals(providerBefore.keys.toList() + "maxConcurrentRequests", columns(sqlite, "ai_providers").keys.toList())
            assertEquals(messageBefore.keys.toList() + listOf("ttfbMillis", "generationWindowMillis"), columns(sqlite, "agent_messages").keys.toList())
            assertEquals(runBefore, sqlite.readRow("agent_recovery_runs", "run"))
            assertEquals(schemaBefore, sqlite.unchangedSchema())
            sqlite.query("SELECT script_name FROM migration_history WHERE version = 72").use {
                assertTrue(it.moveToFirst())
                assertEquals(migrationName, it.getString(0))
                assertFalse(it.moveToNext())
            }
            val providerColumns = providerBefore.keys.joinToString(", ") { "`$it`" }
            val providerValues = providerBefore.keys.joinToString(", ") { if (it == "id") "'provider-new'" else "`$it`" }
            sqlite.execSQL("INSERT INTO ai_providers ($providerColumns) SELECT $providerValues FROM ai_providers WHERE id = 'provider'")
            assertEquals(providerBefore + mapOf("id" to "provider-new", "maxConcurrentRequests" to "0"), sqlite.readRow("ai_providers", "provider-new"))
            sqlite.execSQL("UPDATE agent_messages SET ttfbMillis = 0, generationWindowMillis = 2147483647 WHERE id = 'message'")
            assertEquals(messageBefore + mapOf("ttfbMillis" to "0", "generationWindowMillis" to "2147483647"), sqlite.readRow("agent_messages", "message"))
        } finally {
            database.close()
        }
    }

    private fun assertStatsSchema(database: SupportSQLiteDatabase) {
        assertEquals(listOf("INTEGER", "1", "0"), columns(database, "ai_providers")["maxConcurrentRequests"])
        val messageColumns = columns(database, "agent_messages")
        assertEquals(listOf("INTEGER", "0", null), messageColumns["ttfbMillis"])
        assertEquals(listOf("INTEGER", "0", null), messageColumns["generationWindowMillis"])
    }

    private fun columns(database: SupportSQLiteDatabase, table: String): Map<String, List<String?>> =
        linkedMapOf<String, List<String?>>().apply {
            database.query("PRAGMA table_info(`$table`)").use { cursor ->
                while (cursor.moveToNext()) put(cursor.getString(1), listOf(cursor.getString(2), cursor.getInt(3).toString(), cursor.getString(4)))
            }
        }

    private fun SupportSQLiteDatabase.insertRow(table: String, values: Map<String, Any?>) {
        val columns = values.keys.joinToString(", ") { "`$it`" }
        execSQL("INSERT INTO `$table` ($columns) VALUES (${values.keys.joinToString(", ") { "?" }})", values.values.toTypedArray())
    }

    private fun SupportSQLiteDatabase.readRow(table: String, id: String): Map<String, String?> =
        query("SELECT * FROM `$table` WHERE id = ?", arrayOf(id)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.columnNames.associateWith { column ->
                val index = cursor.getColumnIndexOrThrow(column)
                if (cursor.isNull(index)) null else cursor.getString(index)
            }.also { assertFalse(cursor.moveToNext()) }
        }

    private fun SupportSQLiteDatabase.unchangedSchema(): Map<String, String?> =
        linkedMapOf<String, String?>().apply {
            query("SELECT name, sql FROM sqlite_master WHERE type IN ('table', 'index') AND tbl_name NOT IN " +
                "('ai_providers', 'agent_messages', 'room_master_table', 'migration_history') ORDER BY name").use { cursor ->
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
            }
        }
}
