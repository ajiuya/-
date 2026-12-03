package com.aicode.core.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ProviderWebSocketMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AgentDatabase::class.java)

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "batch17-provider-websocket-migration.db"
    private val migrationName = "74_add_provider_response_websocket.sql"

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun migrationHasOneDefaultFalseColumnAndAUnique73To74File() {
        assertEquals(74, AgentDatabase.SCHEMA_VERSION)
        val expected = listOf("ALTER TABLE ai_providers ADD COLUMN useResponseWebSocket INTEGER NOT NULL DEFAULT 0")
        val directory = File("src/main/assets/migrations")
        assertEquals(listOf(migrationName), directory.listFiles()!!.filter { it.name.startsWith("74_") }.map { it.name })
        assertEquals(expected, SqlScriptSplitter.split(File(directory, migrationName).readText()))
        val migration = MigrationLoader.loadMigrations(context).filterIsInstance<FileMigration>().single { it.version == 74 }
        assertEquals(73, migration.startVersion)
        assertEquals(74, migration.endVersion)
        assertEquals(migrationName, migration.scriptName)
        assertEquals(expected, migration.sqlStatements)
    }

    @Test
    fun migrationPreservesAllExistingColumnsRowsAndOtherTablesAndDefaultsWebSocketToFalseForBothResponseModes() {
        lateinit var providersBefore: List<Map<String, String?>>
        lateinit var columnsBefore: Map<String, List<String?>>
        lateinit var otherRowsBefore: Map<String, List<Map<String, String?>>>
        lateinit var schemaBefore: Map<String, String?>
        helper.createDatabase(databaseName, 73).apply {
            for (responseApi in listOf(0, 1)) {
                insertRow("ai_providers", providerValues("provider-$responseApi", responseApi))
            }
            insertRow("chat_sessions", linkedMapOf(
                "id" to "session", "title" to "Keep chat", "createdAt" to 11, "updatedAt" to 12,
                "workspacePath" to "/legacy/path", "goal" to "Keep goal", "goalStatus" to "PAUSED",
                "goalTurnCount" to 4, "goalStartInputTokens" to 7, "goalStartOutputTokens" to 9,
                "reasoningEffort" to "HIGH", "providerId" to "provider-1", "model" to "model",
                "totalInputTokens" to 71, "totalOutputTokens" to 29, "lastInputTokens" to 13, "isPinned" to 1,
                "executionGeneration" to 7, "autoDispatchBlockedReason" to "PLAN_REJECTED",
                "workflowId" to "workflow", "workflowState" to "{\"saved\":true}",
                "backendInstanceId" to "plugin:fixture:backend", "workspaceId" to "opaque-workspace"
            ))
            insertRow("agent_messages", linkedMapOf(
                "id" to "message", "sessionId" to "session", "role" to "ASSISTANT", "content" to "Keep reply", "timestamp" to 51,
                "isError" to 0, "isCompacted" to 1, "isContextSummary" to 0, "isCompactionMarker" to 0,
                "inputTokens" to 71, "outputTokens" to 29, "cachedInputTokens" to 13, "signature" to "Keep signature",
                "thinkingBlocksJson" to "[{\"type\":\"redacted_thinking\",\"data\":\"fixture\"}]",
                "toolActionTitle" to "Keep action", "modelInputSnapshotJson" to "{\"saved\":true}",
                "ttfbMillis" to 123, "generationWindowMillis" to 456
            ))
            insertRow("agent_recovery_runs", linkedMapOf(
                "id" to "run", "requestId" to "request", "sessionId" to "session", "generation" to 7,
                "ownerFence" to "run-owner", "status" to "INTERRUPTED", "step" to 3, "revision" to 4, "committedStep" to 2,
                "createdAt" to 11, "updatedAt" to 12, "resumeSnapshotJson" to "{\"saved\":true}"
            ))
            providersBefore = rows("ai_providers")
            columnsBefore = columns("ai_providers")
            otherRowsBefore = otherRows()
            schemaBefore = unchangedSchema()
        }.close()

        val database = helper.runMigrationsAndValidate(databaseName, 74, false,
            *MigrationLoader.loadMigrations(context).filter { it.endVersion <= 74 }.toTypedArray())
        try {
            assertEquals(74, database.version)
            val columns = database.columns("ai_providers")
            assertEquals(columnsBefore.keys.toList() + "useResponseWebSocket", columns.keys.toList())
            assertEquals(columnsBefore + ("useResponseWebSocket" to listOf("INTEGER", "1", "0")), columns)
            assertEquals(providersBefore.map { it + ("useResponseWebSocket" to "0") }, database.rows("ai_providers"))
            assertEquals(otherRowsBefore, database.otherRows())
            assertEquals(schemaBefore, database.unchangedSchema())
            database.query("SELECT script_name FROM migration_history WHERE version = 74").use {
                assertTrue(it.moveToFirst())
                assertEquals(migrationName, it.getString(0))
                assertFalse(it.moveToNext())
            }
            val providerBefore = providersBefore.first()
            val names = providerBefore.keys.joinToString(", ") { "`$it`" }
            val values = providerBefore.keys.joinToString(", ") { if (it == "id") "'provider-new'" else "`$it`" }
            database.execSQL("INSERT INTO ai_providers ($names) SELECT $values FROM ai_providers WHERE id = 'provider-0'")
            val newProvider = providerBefore + mapOf("id" to "provider-new", "useResponseWebSocket" to "0")
            assertEquals(newProvider, database.rows("ai_providers").single { it["id"] == "provider-new" })
            database.execSQL("UPDATE ai_providers SET useResponseWebSocket = 1 WHERE id = 'provider-new'")
            assertEquals(newProvider + ("useResponseWebSocket" to "1"), database.rows("ai_providers").single { it["id"] == "provider-new" })
        } finally {
            database.close()
        }
    }

    @Test
    fun freshRoomDatabaseHasTheSameColumnDefaultAndPersistsBothBooleanValues() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        try {
            assertEquals(listOf("INTEGER", "1", "0"), database.openHelper.writableDatabase.columns("ai_providers")["useResponseWebSocket"])
            val initial = AIProviderEntity("provider", "Fixture", "OPENAI", "", baseUrl = "https://fixture.test", defaultModel = "model")
            assertFalse(initial.useResponseWebSocket)
            for (responseApi in listOf(false, true)) {
                for (webSocket in listOf(false, true)) {
                    val provider = initial.copy(useResponseApi = responseApi, useResponseWebSocket = webSocket)
                    database.aiProviderDao().insertProvider(provider)
                    assertEquals(provider, database.aiProviderDao().getProviderById(provider.id))
                }
            }
        } finally {
            database.close()
        }
    }

    private fun providerValues(id: String, responseApi: Int): Map<String, Any?> = linkedMapOf(
        "id" to id, "name" to "Keep provider", "type" to "OPENAI", "apiKey" to "fixture-key",
        "multiKeyEnabled" to 1, "apiKeys" to "fixture-key|7", "keyRotationStrategy" to "ROUND_ROBIN",
        "keyFailoverThreshold" to 4, "keyCooldownMinutes" to 9, "keySwitchStatusCodes" to "429,503",
        "baseUrl" to "https://fixture.test/custom", "defaultModel" to "first", "models" to "first\nsecond",
        "selectedModel" to "second", "isEnabled" to 1, "useFullUrl" to 1, "useResponseApi" to responseApi,
        "anthropicCacheBreakpoints" to 0, "openaiChatCacheKey" to 1, "balanceScriptPath" to "panel.py",
        "balanceRefreshInterval" to 11, "userAgent" to "Keep legacy UA", "customHeaders" to "{\"X-Fixture\":\"value\"}",
        "sortOrder" to 7, "proxyEnabled" to 1, "proxyType" to "HTTP", "proxyHost" to "localhost",
        "proxyPort" to 8080, "proxyUsername" to "fixture-user", "proxyPassword" to "fixture-password",
        "scriptParams" to "{\"fixture\":\"keep\"}", "maxConcurrentRequests" to 17
    )

    private fun SupportSQLiteDatabase.insertRow(table: String, values: Map<String, Any?>) {
        val names = values.keys.joinToString(", ") { "`$it`" }
        execSQL("INSERT INTO `$table` ($names) VALUES (${values.keys.joinToString(", ") { "?" }})", values.values.toTypedArray())
    }

    private fun SupportSQLiteDatabase.columns(table: String): Map<String, List<String?>> = linkedMapOf<String, List<String?>>().apply {
        query("PRAGMA table_info(`$table`)").use { cursor ->
            while (cursor.moveToNext()) put(cursor.getString(1), listOf(cursor.getString(2), cursor.getInt(3).toString(),
                if (cursor.isNull(4)) null else cursor.getString(4)))
        }
    }

    private fun SupportSQLiteDatabase.rows(table: String): List<Map<String, String?>> = query("SELECT * FROM `$table` ORDER BY rowid").use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.columnNames.associateWith { name ->
                val index = cursor.getColumnIndexOrThrow(name)
                if (cursor.isNull(index)) null else cursor.getString(index)
            })
        }
    }

    private fun SupportSQLiteDatabase.otherRows(): Map<String, List<Map<String, String?>>> =
        linkedMapOf<String, List<Map<String, String?>>>().apply {
            query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT IN " +
                "('ai_providers', 'room_master_table', 'migration_history', 'android_metadata', 'sqlite_sequence') ORDER BY name").use { cursor ->
                while (cursor.moveToNext()) {
                    val table = cursor.getString(0)
                    put(table, rows(table))
                }
            }
        }

    private fun SupportSQLiteDatabase.unchangedSchema(): Map<String, String?> = linkedMapOf<String, String?>().apply {
        query("SELECT name, sql FROM sqlite_master WHERE type IN ('table', 'index') AND tbl_name NOT IN " +
            "('ai_providers', 'room_master_table', 'migration_history') ORDER BY name").use { cursor ->
            while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
        }
    }
}
