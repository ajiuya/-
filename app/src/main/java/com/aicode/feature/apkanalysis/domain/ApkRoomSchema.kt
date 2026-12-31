package com.aicode.feature.apkanalysis.domain

import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val roomDelegates = setOf("androidx.room.RoomOpenDelegate", "androidx.room.RoomOpenHelper\$Delegate", "android.arch.persistence.room.RoomOpenHelper\$Delegate")
private val roomMigrations = setOf("androidx.room.migration.Migration", "android.arch.persistence.room.migration.Migration")
private val roomConnections = setOf("(Landroidx/sqlite/db/SupportSQLiteDatabase;)V", "(Landroidx/sqlite/SQLiteConnection;)V",
    "(Landroid/arch/persistence/db/SupportSQLiteDatabase;)V")
private val roomBuilders = setOf("androidx.room.RoomDatabase\$Builder", "androidx.room.RoomDatabase\$MigrationContainer",
    "android.arch.persistence.room.RoomDatabase\$Builder", "android.arch.persistence.room.RoomDatabase\$MigrationContainer")
private val migrationActions = setOf("addMigrations", "addMigration", "fallbackToDestructiveMigration", "fallbackToDestructiveMigrationFrom",
    "fallbackToDestructiveMigrationOnDowngrade")
private val migrationOwners = (roomBuilders + roomMigrations).mapTo(hashSetOf()) { it.hashCode() }
private const val MAX_ROOM_TEXT = 4_000_000
private const val MAX_ROOM_COLUMNS = 48
private class RoomMethod(val key: MethodKey, val migration: Boolean, val evidence: String)
private class RoomVersions(val from: Int, val to: Int, val evidence: String)
private class RoomColumn(val name: String, val type: String, val notNull: Boolean, val primaryKey: Boolean, val hasDefault: Boolean)
private class RoomStatement(
    val operation: String, val table: String, val columns: List<RoomColumn> = emptyList(), val primary: List<String> = emptyList(),
    val index: String? = null, val indexed: List<String> = emptyList(), val unique: Boolean = false,
    val column: String? = null, val renamed: String? = null,
) {
    fun matches(query: String) = table.contains(query, true) || operation.contains(query, true) ||
        columns.any { it.name.contains(query, true) } || index?.contains(query, true) == true ||
        indexed.any { it.contains(query, true) } || column?.contains(query, true) == true || renamed?.contains(query, true) == true
}

private fun String.versionHint(): RoomVersions? {
    val suffix = when {
        "_AutoMigration_" in this -> substringAfterLast("_AutoMigration_").removeSuffix("_Impl")
        "MIGRATION_" in this -> substringAfterLast("MIGRATION_").substringBefore('$')
        else -> return null
    }
    val from = suffix.substringBefore('_').toIntOrNull() ?: return null
    val to = suffix.substringAfter('_', "").toIntOrNull() ?: return null
    return if (from > 0 && to > 0 && from != to) RoomVersions(from, to, "generated_name_candidate") else null
}

private fun DexCodeItem.migrationVersions(address: Int, version: String): RoomVersions? {
    if (tries != 0 || ins == 0 || registers > 128 || address !in 0..96 || address + 3 > size) return null
    val values = arrayOfNulls<Int>(registers)
    var pc = 0
    while (pc < address) {
        val insn = word(pc)
        val width = dexItemWidth(pc, size, version, insn, ::word)
        if (width == 0 || pc + width > address) return null
        val top = insn ushr 8
        val target = when (insn and 255) {
            0x12, 0x01 -> top and 15
            0x13, 0x14, 0x02 -> top
            else -> return null
        }
        if (target !in values.indices || target == registers - ins) return null
        values[target] = when (insn and 255) {
            0x01 -> values.getOrNull(top ushr 4)
            0x02 -> values.getOrNull(word(pc + 1))
            0x12 -> top.toByte().toInt() shr 4
            0x13 -> word(pc + 1).toShort().toInt()
            else -> word(pc + 1) or (word(pc + 2) shl 16)
        }
        pc += width
    }
    val invoke = word(address)
    val args = word(address + 2)
    val first = when (invoke and 255) {
        0x70 -> if (invoke ushr 12 == 3 && args and 15 == registers - ins) (args ushr 4) and 15 else return null
        0x76 -> if (invoke ushr 8 == 3 && args == registers - ins) args + 1 else return null
        else -> return null
    }
    val second = if (invoke and 255 == 0x70) (args ushr 8) and 15 else args + 2
    val from = values.getOrNull(first) ?: return null
    val to = values.getOrNull(second) ?: return null
    return if (from > 0 && to > 0 && from != to) RoomVersions(from, to, "migration_constructor_constants") else null
}

internal fun ApkStudy.roomSchema() {
    checkpoint()
    val query = request.query
    val migrations = request.section != "tables"
    val tables = request.section != "migrations"
    var textLeft = MAX_ROOM_TEXT
    var methodsLeft = 8192
    var candidatesLeft = 32_768
    var handlers = 10_000
    ZipFile(file).use { zip ->
        for (part in parts) {
            checkpoint()
            if (!part.classesComplete) page.skip(part.dex, "partial_classes")
            if (!part.stringsComplete) page.skip(part.dex, "partial_literals")
            if (migrations) page.dynamicCalls += part.dynamicCalls
            val delegates = hashSetOf<String>()
            val migrationTypes = hashSetOf<String>()
            val generated = hashSetOf<String>()
            val owners = hashSetOf<Int>()
            if (migrations) owners.addAll(migrationOwners)
            part.relations { owner, parent, iface ->
                if (iface) return@relations
                val group = when {
                    tables && parent in roomDelegates -> delegates
                    migrations && (parent in roomMigrations || "_AutoMigration_" in owner || "MIGRATION_" in owner) -> migrationTypes
                    tables && (owner.endsWith("_Impl") || "_Impl\$" in owner) -> generated
                    else -> return@relations
                }
                if (owners.size >= 8192) page.skip(part.dex, "room_class_limit")
                else {
                    group.add(owner)
                    owners.add(owner.hashCode())
                }
            }
            val selected = linkedMapOf<Int, RoomMethod>()
            val versions = hashMapOf<String, RoomVersions>()
            val ambiguous = hashSetOf<String>()
            val operations = hashMapOf<Int, MethodKey>()
            part.methods(owners) { id, key, flags ->
                if (migrations && (key.owner in roomMigrations && key.name == "<init>" && key.descriptor == "(II)V" ||
                        key.owner in roomBuilders && key.name in migrationActions)) operations[id] = key
                if (flags == -1 || flags and 0x408 != 0) return@methods
                val migration = key.owner in migrationTypes && key.name == "migrate" && key.descriptor in roomConnections
                val create = (key.owner in delegates || key.owner in generated) &&
                    (key.name == "createAllTables" || key.name == "createOpenDelegate" || key.name == "createOpenHelper")
                if (!create && !migration) return@methods
                if (--methodsLeft < 0) return@methods
                val evidence = when {
                    migration -> "room_migration_method"
                    key.owner in delegates -> "room_open_delegate"
                    else -> "generated_impl_candidate"
                }
                selected[id] = RoomMethod(key, migration, evidence)
            }
            val table by lazy {
                val entry = archive.dex.first { it.file.path == part.dex }
                val buffer = zip.entryBuffer(entry.file, requireNotNull(file.parentFile), checkpoint)
                DexMethodTable.open(buffer, DexMethodBudget(), checkpoint) ?: throw InvalidApk()
            }
            if (migrations) {
                if (operations.isNotEmpty()) part.sites(strings = false) { caller, address, op, target, _ ->
                    if (candidatesLeft < 0) return@sites
                    val call = operations[target] ?: return@sites
                    if (--candidatesLeft < 0) return@sites
                    val key = part.method(caller)
                    if (call.name == "<init>") {
                        if (key.name != "<init>" || key.owner !in migrationTypes || op != 0x70 && op != 0x76) return@sites
                        val body = table.codeItem(part.codeOffset(caller), checkpoint) { handlers -= it; handlers >= 0 }
                        if (handlers < 0) page.skip(part.dex, "room_constructor_limit")
                        val numbers = body?.migrationVersions(address, table.header.version)
                        val previous = versions[key.owner]
                        if (numbers == null || previous != null && (previous.from != numbers.from || previous.to != numbers.to)) {
                            ambiguous.add(key.owner)
                            page.skip(part.dex, "unresolved_migration_versions")
                        } else versions[key.owner] = numbers
                    } else if (key.owner.contains(query, true) || key.name.contains(query, true) || call.name.contains(query, true)) page.add {
                        put("kind", "migration_call")
                        put("evidence", "room_builder_invoke")
                        put("dex", part.dex)
                        put("methodIndex", caller)
                        methodFields(key)
                        put("address", address)
                        put("calleeClass", call.owner)
                        put("calleeName", call.name)
                    }
                }
                for ((id, source) in selected) {
                    if (!source.migration) continue
                    checkpoint()
                    val key = source.key
                    val v = if (key.owner in ambiguous) null else versions[key.owner] ?: key.owner.versionHint()
                    if (key.owner.contains(query, true) || key.name.contains(query, true) || v?.from?.toString() == query || v?.to?.toString() == query) page.add {
                        put("kind", "migration")
                        put("evidence", source.evidence)
                        put("dex", part.dex)
                        put("methodIndex", id)
                        methodFields(key)
                        put("startVersion", v?.from)
                        put("endVersion", v?.to)
                        if (v != null) put("versionEvidence", v.evidence)
                    }
                }
            }
            if (selected.isNotEmpty()) part.sites(strings = true) { caller, address, _, _, text ->
                val source = selected[caller] ?: return@sites
                if (text == null || textLeft < 0 || candidatesLeft < 0) return@sites
                textLeft -= text.length
                if (textLeft < 0 || --candidatesLeft < 0) return@sites
                if (text.length > 65_536) {
                    page.skip(part.dex, "room_statement_limit")
                    return@sites
                }
                val sql = text.trimStart()
                if (!sql.startsWith("CREATE", true) && !(source.migration && (sql.startsWith("ALTER", true) || sql.startsWith("DROP", true)))) return@sites
                val ddl = try { RoomDdl(sql, checkpoint).statement() } catch (_: RoomDdlLimit) {
                    page.skip(part.dex, "room_ddl_limit")
                    return@sites
                }
                if (ddl == null) {
                    page.skip(part.dex, "unsupported_room_ddl")
                    return@sites
                }
                if (ddl.table.equals("room_master_table", true) || ddl.table.equals("android_metadata", true)) return@sites
                if (!source.key.owner.contains(query, true) && !source.key.name.contains(query, true) && !ddl.matches(query)) return@sites
                val version = if (source.migration && source.key.owner !in ambiguous) versions[source.key.owner] ?: source.key.owner.versionHint() else null
                for (offset in 0 until maxOf(1, ddl.columns.size) step MAX_ROOM_COLUMNS) {
                    checkpoint()
                    page.add {
                        put("kind", if (source.migration) "migration_ddl" else if (ddl.index != null) "index" else "table")
                        put("evidence", source.evidence)
                        put("dex", part.dex)
                        put("methodIndex", caller)
                        methodFields(source.key)
                        put("address", address)
                        put("operation", ddl.operation)
                        put("table", ddl.table)
                        if (version != null) {
                            put("startVersion", version.from)
                            put("endVersion", version.to)
                            put("versionEvidence", version.evidence)
                        }
                        if (ddl.index != null) {
                            put("indexName", ddl.index)
                            put("unique", ddl.unique)
                            put("indexedColumns", JsonArray(ddl.indexed.map(::JsonPrimitive)))
                        }
                        if (ddl.column != null) put("column", ddl.column)
                        if (ddl.renamed != null) put("renamedTo", ddl.renamed)
                        if (ddl.columns.isNotEmpty()) {
                            put("columnCount", ddl.columns.size)
                            put("columnOffset", offset)
                            put("primaryKey", JsonArray(ddl.primary.map(::JsonPrimitive)))
                            val slice = ddl.columns.subList(offset, minOf(offset + MAX_ROOM_COLUMNS, ddl.columns.size))
                            put("columns", JsonArray(slice.map { col -> buildJsonObject {
                                put("name", col.name)
                                put("type", col.type)
                                put("notNull", col.notNull)
                                put("primaryKey", col.primaryKey || col.name in ddl.primary)
                                put("hasDefault", col.hasDefault)
                            } }))
                        }
                    }
                }
            }
            if (textLeft < 0 || methodsLeft < 0 || candidatesLeft < 0) {
                page.skip(part.dex, "room_scan_limit")
                return
            }
        }
    }
}

private class RoomDdlLimit : RuntimeException()
private class DdlToken(val keyword: String, val identifier: String? = null)
private val columnTypes = setOf("INTEGER", "INT", "TEXT", "BLOB", "REAL", "NUMERIC", "FLOAT", "DOUBLE", "BOOLEAN", "VARCHAR")
private val constraintTypes = setOf("UNIQUE", "FOREIGN", "CONSTRAINT", "CHECK")

private class RoomDdl(private val sql: String, private val check: () -> Unit) {
    private val tokens = mutableListOf<DdlToken>()
    private var at = 0
    private fun word() = tokens.getOrNull(at)?.keyword
    private fun eat(expected: String): Boolean {
        if (word() != expected) return false
        at++
        return true
    }
    private fun name(): String? = tokens.getOrNull(at)?.identifier?.also { at++ }

    private fun tokenize(): Boolean {
        var i = 0
        while (i < sql.length) {
            if (tokens.size % 256 == 0) check()
            if (tokens.size >= 8192) throw RoomDdlLimit()
            val c = sql[i++]
            when {
                c.isWhitespace() -> continue
                c == '-' && sql.getOrNull(i) == '-' -> {
                    i = sql.indexOf('\n', i).takeIf { it >= 0 } ?: sql.length
                    continue
                }
                c == '/' && sql.getOrNull(i) == '*' -> {
                    val end = sql.indexOf("*/", i + 1)
                    if (end < 0) return false
                    i = end + 2
                    continue
                }
                c in "`\"'[" -> {
                    val end = if (c == '[') ']' else c
                    val start = i
                    var escaped = false
                    while (i < sql.length) {
                        if (sql[i] != end) i++
                        else if (end != ']' && sql.getOrNull(i + 1) == end) { escaped = true; i += 2 }
                        else break
                    }
                    if (i >= sql.length) return false
                    val identifier = if (c == '\'' || escaped || i - start !in 1..96) null else
                        sql.substring(start, i).takeIf { value -> value.all { it.isLetterOrDigit() || it in "_-$" } }
                    tokens.add(DdlToken("quoted", identifier))
                    i++
                }
                c.isLetterOrDigit() || c == '_' -> {
                    val start = i - 1
                    while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] in "_$")) i++
                    val text = sql.substring(start, i)
                    tokens.add(DdlToken(text.uppercase(), text.takeIf { !c.isDigit() && it.length <= 96 }))
                }
                else -> tokens.add(DdlToken(c.toString()))
            }
        }
        if (tokens.lastOrNull()?.keyword == ";") tokens.removeAt(tokens.lastIndex)
        return tokens.none { it.keyword == ";" }
    }

    fun statement(): RoomStatement? {
        if (!tokenize()) return null
        when {
            eat("CREATE") -> {
                val unique = eat("UNIQUE")
                val index = eat("INDEX")
                if (!index && (unique || !eat("TABLE"))) return null
                if (eat("IF") && (!eat("NOT") || !eat("EXISTS"))) return null
                val label = name() ?: return null
                if (!index) return table(label)
                if (!eat("ON")) return null
                val table = name() ?: return null
                val names = identifiers() ?: return null
                if (at != tokens.size) return null
                return RoomStatement("create_index", table, index = label, indexed = names, unique = unique)
            }
            eat("DROP") && eat("TABLE") -> {
                if (eat("IF") && !eat("EXISTS")) return null
                val table = name() ?: return null
                return RoomStatement("drop_table", table).takeIf { at == tokens.size }
            }
            eat("ALTER") && eat("TABLE") -> {
                val table = name() ?: return null
                val ddl = when {
                    eat("ADD") -> {
                        eat("COLUMN")
                        val column = column() ?: return null
                        RoomStatement("add_column", table, listOf(column))
                    }
                    eat("DROP") -> {
                        eat("COLUMN")
                        RoomStatement("drop_column", table, column = name() ?: return null)
                    }
                    eat("RENAME") -> {
                        if (eat("TO")) RoomStatement("rename_table", table, renamed = name() ?: return null)
                        else {
                            eat("COLUMN")
                            val old = name() ?: return null
                            if (!eat("TO")) return null
                            RoomStatement("rename_column", table, column = old, renamed = name() ?: return null)
                        }
                    }
                    else -> return null
                }
                return ddl.takeIf { at == tokens.size }
            }
            else -> return null
        }
    }

    private fun identifiers(): List<String>? {
        if (!eat("(")) return null
        val names = mutableListOf<String>()
        do {
            if (names.size >= MAX_ROOM_COLUMNS) throw RoomDdlLimit()
            names.add(name() ?: return null)
            if (!eat("ASC")) eat("DESC")
        } while (eat(","))
        return names.takeIf { eat(")") }
    }

    private fun table(name: String): RoomStatement? {
        if (!eat("(")) return null
        val columns = mutableListOf<RoomColumn>()
        val primary = mutableListOf<String>()
        do {
            when {
                eat("PRIMARY") -> {
                    if (!eat("KEY")) return null
                    primary.addAll(identifiers() ?: return null)
                }
                word() in constraintTypes -> if (!tail()) return null
                else -> {
                    val column = column() ?: return null
                    columns.add(column)
                    if (column.primaryKey) primary.add(column.name)
                }
            }
            if (primary.size > MAX_ROOM_COLUMNS || columns.size > 512) throw RoomDdlLimit()
        } while (eat(","))
        if (!eat(")") || at != tokens.size || columns.isEmpty()) return null
        return RoomStatement("create_table", name, columns, primary)
    }

    private fun column(): RoomColumn? {
        val name = name() ?: return null
        val type = word()?.takeIf { it in columnTypes } ?: return null
        at++
        var key = false
        var notNull = false
        var default = false
        if (!tail { current, next ->
            if (current == "PRIMARY" && next == "KEY") key = true
            if (current == "NOT" && next == "NULL") notNull = true
            if (current == "DEFAULT") default = true
        }) return null
        return RoomColumn(name, type, notNull, key, default)
    }

    private fun tail(token: (String, String?) -> Unit = { _, _ -> }): Boolean {
        var depth = 0
        while (at < tokens.size) {
            val current = tokens[at].keyword
            if (depth == 0 && (current == "," || current == ")")) break
            if (depth == 0) token(current, tokens.getOrNull(at + 1)?.keyword)
            if (current == "(") depth++ else if (current == ")") depth--
            at++
        }
        return depth == 0
    }
}
