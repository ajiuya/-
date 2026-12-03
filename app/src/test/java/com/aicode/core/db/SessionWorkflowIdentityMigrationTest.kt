package com.aicode.core.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.aicode.feature.agent.data.local.database.AgentDatabase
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
class SessionWorkflowIdentityMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AgentDatabase::class.java)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "batch16-session-workflow-migration.db"
    private val migrationName = "73_add_session_workflow_identity.sql"
    private val additions = listOf("workflowId", "workflowState", "backendInstanceId", "workspaceId")

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun migrationHasExactlyFourNullableTextColumnsAndOneCompositeIndex() {
        val expected = additions.map { "ALTER TABLE chat_sessions ADD COLUMN $it TEXT" } +
            "CREATE INDEX IF NOT EXISTS index_chat_sessions_backendInstanceId_workspaceId ON chat_sessions (backendInstanceId, workspaceId)"
        assertEquals(expected, SqlScriptSplitter.split(File("src/main/assets/migrations/$migrationName").readText()))
        val migration = MigrationLoader.loadMigrations(context).filterIsInstance<FileMigration>().single { it.version == 73 }
        assertEquals(72, migration.startVersion)
        assertEquals(73, migration.endVersion)
        assertEquals(migrationName, migration.scriptName)
        assertEquals(expected, migration.sqlStatements)
        assertEquals(74, AgentDatabase.SCHEMA_VERSION)
    }

    @Test
    fun roomMigrationPreservesLegacyRowsTreeTokensHoldsRecoveryOwnershipAndOtherTables() = runBlocking {
        lateinit var sessionBefore: Map<String, String?>
        lateinit var childBefore: Map<String, String?>
        lateinit var requestBefore: Map<String, String?>
        lateinit var runBefore: Map<String, String?>
        lateinit var notificationBefore: Map<String, String?>
        lateinit var messageBefore: Map<String, String?>
        lateinit var schemaBefore: Map<String, String?>
        helper.createDatabase(databaseName, 72).apply {
            insertSession("root", null, "PLAN_REJECTED")
            insertSession("child", "root", null)
            insertRow("agent_recovery_requests", linkedMapOf(
                "id" to "request", "sessionId" to "root", "generation" to 7, "environment" to "queue-owner",
                "inputMessageId" to "input", "queueOrder" to 41, "payloadJson" to "{}", "status" to "AWAITING_CONFIRMATION",
                "activeRunId" to "run", "continuationCount" to 2, "continuationOutputTokens" to 3, "continuationChars" to 4, "createdAt" to 11, "updatedAt" to 12
            ))
            insertRow("agent_recovery_runs", linkedMapOf(
                "id" to "run", "requestId" to "request", "sessionId" to "root", "generation" to 7,
                "ownerFence" to "run-owner", "status" to "INTERRUPTED", "step" to 3, "revision" to 4, "committedStep" to 2,
                "createdAt" to 11, "updatedAt" to 12, "endedAt" to null, "resumeSnapshotJson" to "{\"frozen\":true}"
            ))
            insertRow("agent_notification_outbox", linkedMapOf(
                "seq" to 1, "sessionId" to "root", "generation" to 7, "eventKey" to "event", "payloadJson" to "{}",
                "createdAt" to 13, "requiresConfirmation" to 1, "deliveredAt" to null, "retiredAt" to null
            ))
            insertRow("agent_messages", linkedMapOf(
                "id" to "message", "sessionId" to "child", "role" to "ASSISTANT", "content" to "Keep body", "timestamp" to 51,
                "isError" to 0, "isCompacted" to 1, "isContextSummary" to 0, "isCompactionMarker" to 0,
                "inputTokens" to 71, "outputTokens" to 29, "cachedInputTokens" to 13, "compactedBySummaryId" to "summary",
                "toolActionTitle" to "Saved action", "toolStartedAtMs" to 10, "toolDurationMs" to 20,
                "turnDurationMs" to 30, "modelInputSnapshotJson" to "{\"input\":\"frozen\"}",
                "ttfbMillis" to 123, "generationWindowMillis" to 456
            ))
            sessionBefore = readRow("chat_sessions", "root")
            childBefore = readRow("chat_sessions", "child")
            requestBefore = readRow("agent_recovery_requests", "request")
            runBefore = readRow("agent_recovery_runs", "run")
            notificationBefore = readRow("agent_notification_outbox", "1", "seq")
            messageBefore = readRow("agent_messages", "message")
            schemaBefore = unchangedSchema()
        }.close()
        val migrated = helper.runMigrationsAndValidate(databaseName, 73, false,
            *MigrationLoader.loadMigrations(context).filter { it.endVersion <= 73 }.toTypedArray())
        try {
            val sqlite = migrated
            assertEquals(73, sqlite.version)
            val nullFields = additions.associateWith { null as String? }
            assertEquals(sessionBefore + nullFields, sqlite.readRow("chat_sessions", "root"))
            assertEquals(childBefore + nullFields, sqlite.readRow("chat_sessions", "child"))
            assertEquals(sessionBefore.keys.toList() + additions, sqlite.readRow("chat_sessions", "root").keys.toList())
            assertEquals(requestBefore, sqlite.readRow("agent_recovery_requests", "request"))
            assertEquals(runBefore, sqlite.readRow("agent_recovery_runs", "run"))
            assertEquals(notificationBefore, sqlite.readRow("agent_notification_outbox", "1", "seq"))
            assertEquals(messageBefore, sqlite.readRow("agent_messages", "message"))
            assertEquals(schemaBefore, sqlite.unchangedSchema())
            assertIdentitySchema(sqlite)
            sqlite.query("SELECT script_name FROM migration_history WHERE version = 73").use {
                assertTrue(it.moveToFirst())
                assertEquals(migrationName, it.getString(0))
                assertFalse(it.moveToNext())
            }
        } finally {
            migrated.close()
        }
        val database = Room.databaseBuilder(context, AgentDatabase::class.java, databaseName)
            .addMigrations(*MigrationLoader.loadMigrations(context)).allowMainThreadQueries().build()
        try {
            val root = database.chatSessionDao().getRootSessionsByWorkspaceOnce("/legacy/path").single()
            assertEquals("root", root.id)
            assertNull(root.workspaceRef)
            assertNull(root.workflowId)
            assertNull(root.workflowState)
            assertEquals(7L, root.executionGeneration)
            assertEquals("PLAN_REJECTED", root.autoDispatchBlockedReason)
            assertEquals(listOf("child"), database.chatSessionDao().getSubSessionsByParentOnce(root.id).map { it.id })
        } finally {
            database.close()
        }
    }

    @Test
    fun freshRoomDatabaseHasTheSameNullableDefaultsAndCompositeIndex() {
        val database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        try {
            assertIdentitySchema(database.openHelper.writableDatabase)
        } finally {
            database.close()
        }
    }

    private fun assertIdentitySchema(database: SupportSQLiteDatabase) {
        val fields = linkedMapOf<String, List<String?>>()
        database.query("PRAGMA table_info(chat_sessions)").use { cursor ->
            while (cursor.moveToNext()) fields[cursor.getString(1)] = listOf(
                cursor.getString(2), cursor.getInt(3).toString(), if (cursor.isNull(4)) null else cursor.getString(4)
            )
        }
        additions.forEach { assertEquals(listOf("TEXT", "0", null), fields[it]) }
        val indexColumns = arrayListOf<String>()
        database.query("PRAGMA index_info(index_chat_sessions_backendInstanceId_workspaceId)").use { cursor ->
            while (cursor.moveToNext()) indexColumns += cursor.getString(2)
        }
        assertEquals(listOf("backendInstanceId", "workspaceId"), indexColumns)
        database.query("PRAGMA index_list(chat_sessions)").use { cursor ->
            val indexes = linkedMapOf<String, Int>()
            while (cursor.moveToNext()) indexes[cursor.getString(1)] = cursor.getInt(2)
            assertEquals(0, indexes["index_chat_sessions_backendInstanceId_workspaceId"])
            assertEquals(0, indexes["index_chat_sessions_workspacePath"])
        }
    }

    private fun SupportSQLiteDatabase.insertSession(id: String, parent: String?, hold: String?) = insertRow("chat_sessions", linkedMapOf(
        "id" to id, "title" to "Keep $id", "createdAt" to 11, "updatedAt" to 12, "workspacePath" to "/legacy/path",
        "goal" to "keep goal", "goalStatus" to "PAUSED", "goalTurnCount" to 4, "goalStartInputTokens" to 7,
        "goalStartOutputTokens" to 9, "reasoningEffort" to "HIGH", "providerId" to "provider", "model" to "model",
        "totalInputTokens" to 71, "totalOutputTokens" to 29, "lastInputTokens" to 13, "isPinned" to 1,
        "parentId" to parent, "subagentType" to if (parent == null) null else "coder", "executionGeneration" to 7,
        "autoDispatchBlockedReason" to hold
    ))

    private fun SupportSQLiteDatabase.insertRow(table: String, values: Map<String, Any?>) {
        val columns = values.keys.joinToString(", ") { "`$it`" }
        execSQL("INSERT INTO `$table` ($columns) VALUES (${values.keys.joinToString(", ") { "?" }})", values.values.toTypedArray())
    }

    private fun SupportSQLiteDatabase.readRow(table: String, id: String, key: String = "id"): Map<String, String?> =
        query("SELECT * FROM `$table` WHERE `$key` = ?", arrayOf(id)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.columnNames.associateWith { name ->
                val index = cursor.getColumnIndexOrThrow(name)
                if (cursor.isNull(index)) null else cursor.getString(index)
            }.also { assertFalse(cursor.moveToNext()) }
        }

    private fun SupportSQLiteDatabase.unchangedSchema(): Map<String, String?> =
        linkedMapOf<String, String?>().apply {
            query("SELECT name, sql FROM sqlite_master WHERE type IN ('table', 'index') AND tbl_name NOT IN " +
                "('chat_sessions', 'room_master_table', 'migration_history') ORDER BY name").use { cursor ->
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
            }
        }
}
