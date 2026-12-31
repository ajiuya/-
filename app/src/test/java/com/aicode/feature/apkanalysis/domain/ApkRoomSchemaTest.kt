package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21s
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.aicode.feature.apkanalysis.domain.CallbackFixture.cls
import com.aicode.feature.apkanalysis.domain.CallbackFixture.dex
import com.aicode.feature.apkanalysis.domain.CallbackFixture.method
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkRoomSchemaTest {
    @get:Rule val cache = TemporaryFolder()
    private val db = "Lsample/Store_Impl\$1;"
    private val other = "Lsample/Other;"
    private val migration = "Lsample/Update;"
    private val connection = "Landroidx/sqlite/db/SupportSQLiteDatabase;"
    private val base = "Landroidx/room/migration/Migration;"
    private val delegate = "Landroidx/room/RoomOpenHelper\$Delegate;"
    private val create = """CREATE TABLE IF NOT EXISTS `messages` (
        `id` INTEGER NOT NULL, `display` TEXT DEFAULT 'excluded-value, ) NOT NULL ''ok',
        `weight` REAL DEFAULT (round(1.5, 1)), `owner` INTEGER NOT NULL,
        PRIMARY KEY(`id`, `owner`), FOREIGN KEY (`owner`) REFERENCES `people`(`id`) ON DELETE CASCADE)"""
    private fun literal(value: String) = ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference(value))
    private val exec = ImmutableInstruction35c(Opcode.INVOKE_INTERFACE, 2, 5, 0, 0, 0, 0,
        ImmutableMethodReference(connection, "execSQL", listOf("Ljava/lang/String;"), "V"))
    private fun database(vararg sql: String) = cls(db, delegate, method(db, "createAllTables", listOf(connection),
        code = sql.flatMap { listOf(literal(it), exec) }))
    private val code = dex(
        database(create, "CREATE UNIQUE INDEX IF NOT EXISTS `by_message` ON `messages` (`owner` ASC, `id` DESC)",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'excluded-hash')"),
        cls(other, "Ljava/lang/Object;", method(other, "createAllTables", listOf(connection),
            code = listOf(literal("CREATE TABLE unrelated (value TEXT)"), exec))),
        cls(migration, base,
            method(migration, "<init>", flags = 0x10001, code = listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 7), ImmutableInstruction21s(Opcode.CONST_16, 1, 8),
                ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 3, 5, 0, 1, 0, 0,
                    ImmutableMethodReference(base, "<init>", listOf("I", "I"), "V")),
            )),
            method(migration, "migrate", listOf(connection), code = listOf(
                literal("ALTER TABLE `messages` ADD COLUMN `status` TEXT NOT NULL DEFAULT 'excluded-status'"), exec,
                literal("ALTER TABLE [threads] RENAME COLUMN [prev] TO [current]"), exec,
                literal("UPDATE `threads` SET [current] = 'excluded-update'"), exec,
            )),
        ),
    )
    private val bytes = apk("classes.dex" to code)

    @Test fun extractsOnlyGeneratedTableColumnsCompositeKeysAndIndexesWithoutSqlOrDefaults() {
        val result = inspect(cache.root, ApkTool.ROOM_SCHEMA, bytes, "section" to "tables")
        assertEquals("true", result.value("complete"))
        assertEquals(listOf("table", "index"), result.rows().map { it.value("kind") })
        val table = result.rows().first()
        assertEquals("messages", table.value("table"))
        assertEquals("room_open_delegate", table.value("evidence"))
        assertEquals("4", table.value("columnCount"))
        assertEquals(listOf("id", "owner").map(::JsonPrimitive), table.getValue("primaryKey").jsonArray.toList())
        val columns = table.getValue("columns").jsonArray.map { it.jsonObject }
        assertEquals(listOf("INTEGER", "TEXT", "REAL", "INTEGER"), columns.map { it.value("type") })
        assertEquals(listOf("true", "false", "false", "true"), columns.map { it.value("primaryKey") })
        assertEquals("false", columns[1].value("notNull"))
        assertEquals("true", columns[1].value("hasDefault"))
        val index = result.rows().last()
        assertEquals("by_message", index.value("indexName"))
        assertEquals("true", index.value("unique"))
        assertEquals(listOf("owner", "id").map(::JsonPrimitive), index.getValue("indexedColumns").jsonArray.toList())
        assertEquals(listOf(table), inspect(cache.root, ApkTool.ROOM_SCHEMA, bytes, "query" to "DISPLAY").rows())
        for (word in listOf("excluded", "CREATE TABLE", "DEFAULT", "unrelated", "room_master_table", "round(")) {
            assertFalse(result.toString().contains(word))
        }
    }

    @Test fun readsMigrationConstructorRegistersAndShowsOperationsWithoutExposingValues() {
        val result = inspect(cache.root, ApkTool.ROOM_SCHEMA, bytes, "section" to "migrations")
        assertEquals(listOf("migration", "migration_ddl", "migration_ddl"), result.rows().map { it.value("kind") })
        assertEquals(listOf("add_column", "rename_column"), result.rows().drop(1).map { it.value("operation") })
        for (row in result.rows()) {
            assertEquals("7", row.value("startVersion"))
            assertEquals("8", row.value("endVersion"))
            assertEquals("migration_constructor_constants", row.value("versionEvidence"))
        }
        val added = result.rows()[1].getValue("columns").jsonArray.single().jsonObject
        assertEquals("status", added.value("name"))
        assertEquals("true", added.value("notNull"))
        assertEquals("true", added.value("hasDefault"))
        assertEquals("prev", result.rows().last().value("column"))
        assertEquals("current", result.rows().last().value("renamedTo"))
        assertFalse(result.toString().contains("ALTER TABLE"))
        assertFalse(result.toString().contains("excluded"))
        assertTrue(inspect(cache.root, ApkTool.ROOM_SCHEMA, bytes, "query" to "excluded-status").rows().isEmpty())
    }

    @Test fun doesNotGuessDynamicVersionsOrExposeMalformedAndOversizedStatements() {
        val dynamic = cls(migration, base, method(migration, "migrate", listOf(connection)))
        val large = "CREATE TABLE tall (" + (1..100).joinToString(",") { "`col$it` TEXT" } + ")"
        val data = apk("classes.dex" to dex(dynamic, database(large,
            "CREATE TABLE illegal (`id` INTEGER DEFAULT 'excluded-unclosed)",
            "CREATE TABLE huge (`a` TEXT DEFAULT '" + "z".repeat(70_000) + "')")))
        val result = inspect(cache.root, ApkTool.ROOM_SCHEMA, data)
        assertEquals("true", result.value("budgetReached"))
        assertEquals("false", result.value("complete"))
        val unknown = result.rows().single { it.value("kind") == "migration" }
        assertEquals("null", unknown.value("startVersion"))
        assertEquals("null", unknown.value("endVersion"))
        val table = result.rows().filter { it.value("kind") == "table" }
        assertEquals(listOf("0", "48", "96"), table.map { it.value("columnOffset") })
        assertEquals(100, table.sumOf { it.getValue("columns").jsonArray.size })
        assertFalse(result.toString().contains("excluded"))
        assertFalse(result.toString().contains("zzzz"))
        val query = ApkQuery.parse(ApkTool.ROOM_SCHEMA, mapOf("path" to JsonPrimitive("~/workspace/app.apk")))!!
        assertThrows(CancellationException::class.java) {
            ApkStudy(query, cache.root, "", "", emptyMap()) { throw CancellationException() }.roomSchema()
        }
    }
}
