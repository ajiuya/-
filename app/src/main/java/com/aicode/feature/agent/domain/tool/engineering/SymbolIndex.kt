package com.aicode.feature.agent.domain.tool.engineering

import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.ProjectQuery
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.analysis.SourceStructure
import com.aicode.feature.agent.domain.analysis.parseSource
import com.aicode.feature.agent.domain.analysis.scanFiles
import com.aicode.feature.agent.domain.analysis.workspaceFile
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.sha256Fingerprint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun EngineeringSession.scan(path: String, visitor: (String, String, ByteArray) -> Unit): JsonObject {
    require(path == HOME || workspaceFile(path))
    return ProjectQuery(ProjectTool.DEFINITION, path, null, null, null, 0, 1, null)
        .scanFiles(files, root, checkpoint, visitor)
}

internal fun SourceStructure.packageName(): String {
    val start = tokens.indexOfFirst { it.text == "package" }
    if (start == -1) return ""
    var end = start + 1
    while (end < tokens.size && tokens[end].line == tokens[start].line && (tokens[end].identifier || word(end) == ".")) end++
    return tokens.subList(start + 1, end).joinToString("") { it.name }
}

private data class IndexedSymbol(val name: String, val line: Int, val column: Int, val kind: String, val owner: String?)
private data class Composable(val path: String, val name: String, val line: Int, val calls: Set<String>)
private data class IndexedFile(
    val sha: String, val pkg: String, val declarations: List<IndexedSymbol>, val composables: List<Composable>,
    val room: List<JsonObject>, val references: Set<String>?, val testClass: String?, val complete: Boolean,
) {
    val weight = declarations.size + composables.sumOf { it.calls.size + 1 } + room.size * 10 + (references?.size ?: 0) + 1
}

private val androidTestPath = Regex("""(?:^|/)androidTest(?:[A-Z0-9_]\w*)?/""")
private val testPath = Regex("""(?:^|/)(?:tests?|commonTest|jvmTest|test[A-Z]\w*)/|(?:Tests?|Spec)\.(kt|java)$""")
private val testClassName = Regex("""(?:Tests?|Spec)$""")
private val annotations = setOf("Test", "Composable", "Entity", "Dao", "Database", "Query", "Insert", "Update", "Upsert", "Delete", "Transaction", "PrimaryKey", "ColumnInfo", "Ignore", "Embedded")
private fun SourceStructure.annotationsBefore(start: Int, name: Int): Map<String, Int> {
    val result = mutableMapOf<String, Int>()
    var j = name - 1
    var depth = 0
    while (j >= 0 && start - j < 1024) {
        val word = word(j)
        when {
            word == ")" -> depth++
            word == "(" -> if (depth == 0) break else depth--
            depth != 0 -> Unit
            word in annotations -> {
                var previous = j - 1
                while (word(previous) == "." && previous >= 2) previous -= 2
                if (word(previous) == "@") result[word] = j
            }
            j < start && (word in setOf("{", "}", ";", "=", ",", "fun", "class", "interface", "object", "val", "var") || j in declarations) -> break
        }
        j--
    }
    return result
}

private fun SourceStructure.annotationArgument(at: Int?, key: String, text: String): String? {
    if (at == null || word(at + 1) != "(") return null
    var depth = 1
    for (i in at + 2 until minOf(tokens.size - 2, at + 1024)) {
        if (word(i) == "(") depth++
        if (word(i) == ")" && --depth == 0) break
        if (depth == 1 && word(i) == key && word(i + 1) == "=") {
            val atValue = tokens[i + 2].offset
            return Regex("""(?:"([A-Za-z_][\w.-]{0,127})"|([A-Za-z0-9_.]{1,128}))""")
                .matchAt(text, atValue)?.value?.removeSurrounding("\"")
        }
    }
    return null
}

private fun extract(path: String, text: String, sha: String, checkpoint: () -> Unit): IndexedFile {
    val src = parseSource(path, text, checkpoint)
    val declarations = mutableListOf<IndexedSymbol>()
    val compose = mutableListOf<Composable>()
    val room = mutableListOf<JsonObject>()
    val entities = mutableSetOf<String>()
    val daos = mutableSetOf<String>()
    val testFile = androidTestPath.containsMatchIn(path) || testPath.containsMatchIn(path)
    val testOwners = mutableSetOf<String>()
    val hasAnnotations = '@' in text
    var edges = 0
    for ((i, decl) in src.declarations.toSortedMap()) {
        if (decl.kind in setOf("variable", "parameter")) continue
        val token = src.tokens[i]
        val name = token.name
        if (name.length > 256 || declarations.size >= 12000) throw AnalysisLimit()
        declarations.add(IndexedSymbol(name, token.line, token.column, decl.kind, decl.owner))
        val javaMember = decl.kind == "field" || decl.kind == "method"
        val tags = if (hasAnnotations) src.annotationsBefore(decl.start, if (javaMember) i else decl.start) else emptyMap()
        if (testFile && decl.callable && "Test" in tags) decl.owner?.let(testOwners::add)
        if (decl.callable && "Composable" in tags) {
            val calls = mutableSetOf<String>()
            for (j in decl.end + 1..(decl.bodyEnd ?: decl.end)) {
                if (++edges > 150000) throw AnalysisLimit()
                if (src.tokens[j].identifier && src.word(j + 1) in setOf("(", "{") && src.word(j - 1) != "fun") calls.add(src.tokens[j].name)
            }
            compose.add(Composable(path, name, token.line, calls))
        }
        val kind = when {
            "Entity" in tags -> { entities.add(name); "entity" }
            "Database" in tags -> "database"
            "Dao" in tags -> { daos.add(name); "dao" }
            decl.owner in entities && decl.kind in setOf("property", "field") && "Ignore" !in tags -> "column"
            decl.owner in daos && decl.callable -> "daoMethod"
            else -> continue
        }
        room.add(buildJsonObject {
            put("kind", kind); put("symbol", name); put("path", path); put("line", token.line); put("owner", decl.owner)
            when (kind) {
                "entity" -> put("table", src.annotationArgument(tags["Entity"], "tableName", text) ?: name)
                "column" -> {
                    put("column", src.annotationArgument(tags["ColumnInfo"], "name", text) ?: name)
                    put("primaryKey", "PrimaryKey" in tags); put("embedded", "Embedded" in tags)
                }
                "database" -> put("version", src.annotationArgument(tags["Database"], "version", text))
                "daoMethod" -> put("operations", JsonArray(tags.keys.map(::JsonPrimitive)))
            }
        })
    }
    if ("Migration" in text) src.tokens.forEachIndexed { i, token ->
        if (token.text == "Migration" && src.word(i + 1) == "(") {
            val bounds = Regex("""Migration\s*\(\s*(\d{1,9})\s*,\s*(\d{1,9})\s*\)""").matchAt(text, token.offset)?.groupValues ?: return@forEachIndexed
            room.add(buildJsonObject {
                put("kind", "migration"); put("path", path); put("line", token.line); put("from", bounds[1]); put("to", bounds[2])
            })
        }
    }
    val refs = if (testFile) src.tokens.asSequence().filter { it.identifier }.map { it.name }.toSet() else null
    val testClass = if (testFile) {
        val simple = path.substringAfterLast('/').substringBeforeLast('.')
        val classes = declarations.filter { it.kind == "class" && it.owner == null }
        val candidates = classes.filter { it.name in testOwners }.ifEmpty { classes.filter { testClassName.containsMatchIn(it.name) } }
        candidates.singleOrNull { it.name == simple } ?: candidates.singleOrNull()
    } else null
    return IndexedFile(sha, src.packageName(), declarations, compose, room, refs, testClass?.name, src.complete)
}

internal class SymbolIndex {
    private val cache = LinkedHashMap<String, IndexedFile>(128, 0.75f, true)
    private var source: Pair<WorkspaceRef, String>? = null
    private var weight = 0

    fun query(session: EngineeringSession, name: String, args: Args): JsonObject {
        val identity = session.ref to session.identity
        if (source != identity) { cache.clear(); weight = 0; source = identity }
        val scope = args.optional("path")?.removeSuffix("/") ?: HOME
        val filter = args.optional("symbol")?.also { require(it.length in 1..256) }
        val depth = if (name == "composeTree") args.number("depth", 4, 1..8) else null
        val changed = if (name == "testSelector") args.paths().also { paths -> require(paths.all { it == scope || it.startsWith("$scope/") }) } else null
        val indexed = linkedMapOf<String, IndexedFile>()
        var reused = 0
        var size = 0
        val meta = session.scan(scope) { path, text, bytes ->
            val sha = sha256Fingerprint(bytes).substringAfter(':')
            val item = cache[path]?.takeIf { it.sha == sha }?.also { reused++ } ?: extract(path, text, sha, session.checkpoint).also { file ->
                weight -= cache.put(path, file)?.weight ?: 0
                weight += file.weight
                while (weight > 80000 || cache.size > 2048) {
                    val eldest = cache.entries.iterator()
                    weight -= eldest.next().value.weight
                    eldest.remove()
                }
            }
            size += item.weight
            if (size > 180000) throw AnalysisLimit()
            indexed[path] = item
        }
        val complete = meta["complete"] == JsonPrimitive(true) && indexed.values.all { it.complete }
        val rows = when (name) {
            "symbolIndex" -> sequence {
                for ((path, file) in indexed) {
                    session.checkpoint()
                    for (symbol in file.declarations) if (filter == null || symbol.name == filter) yield(buildJsonObject {
                        put("path", path); put("fileSha256", file.sha); put("package", file.pkg); put("symbol", symbol.name)
                        put("kind", symbol.kind); put("line", symbol.line); put("column", symbol.column); put("owner", symbol.owner)
                    })
                }
            }
            "composeTree" -> composeRows(indexed.values.flatMap { it.composables }, filter, requireNotNull(depth), session.checkpoint)
            "roomSchema" -> indexed.values.asSequence().flatMap { it.room }.filter { filter == null || it["symbol"] == JsonPrimitive(filter) || it["owner"] == JsonPrimitive(filter) }
            "testSelector" -> testRows(indexed, requireNotNull(changed))
            else -> throw IllegalArgumentException()
        }
        val filters = buildJsonObject {
            put("path", scope); put("symbol", filter); put("depth", depth)
            if (changed != null) put("paths", JsonArray(changed.map(::JsonPrimitive)))
        }
        return pageRows(session, name, args, meta.getValue("sha256").jsonPrimitive.content, filters, rows, complete) {
            put("scope", scope); put("analysis", "static_candidates"); put("reused", reused)
            for (key in listOf("filesScanned", "skipped", "budgetReached")) put(key, meta.getValue(key))
            if (changed != null) put("unindexed", JsonArray(changed.filterNot(indexed::containsKey).map(::JsonPrimitive)))
        }
    }
}

private fun composeRows(all: List<Composable>, symbol: String?, maximum: Int, checkpoint: () -> Unit) = sequence {
    val byName = all.groupBy { it.name }
    val queue = ArrayDeque<Pair<Composable, Int>>()
    val seen = mutableSetOf<Composable>()
    (if (symbol == null) all else byName[symbol].orEmpty()).forEach { queue.add(it to 0) }
    while (queue.isNotEmpty()) {
        checkpoint()
        val (node, depth) = queue.removeFirst()
        if (!seen.add(node)) continue
        val names = node.calls.filter { it in byName }
        yield(buildJsonObject {
            put("symbol", node.name); put("path", node.path); put("line", node.line); put("depth", depth)
            put("calls", JsonArray(names.take(100).map(::JsonPrimitive)))
            put("ambiguous", JsonArray(names.take(100).filter { byName.getValue(it).size > 1 }.map(::JsonPrimitive)))
            put("truncated", names.size > 100 || depth == maximum && names.isNotEmpty())
        })
        if (depth < maximum && symbol != null) for (call in names) {
            byName.getValue(call).singleOrNull()?.let { queue.add(it to depth + 1) }
        }
    }
}

private fun testRows(files: Map<String, IndexedFile>, changed: List<String>) = sequence {
    val symbols = changed.flatMap { path -> files[path]?.declarations.orEmpty().filter { it.owner == null }.map { it.name } + path.substringAfterLast('/').substringBeforeLast('.') }.toSet()
    for ((path, file) in files) {
        val refs = file.references ?: continue
        val simple = path.substringAfterLast('/').substringBeforeLast('.')
        val names = symbols.filter { simple == "${it}Test" || simple == "${it}Tests" || simple == "${it}Spec" }
        val used = refs.intersect(symbols)
        if (names.isEmpty() && used.isEmpty() && path !in changed) continue
        yield(buildJsonObject {
            put("path", path); put("changedTest", path in changed)
            put("nameMatches", JsonArray(names.take(12).map(::JsonPrimitive))); put("references", JsonArray(used.take(12).map(::JsonPrimitive)))
            val android = androidTestPath.containsMatchIn(path)
            put("instrumented", android)
            if (!android) file.testClass?.let {
                put("selector", listOf(file.pkg, it).filter(String::isNotEmpty).joinToString("."))
            }
        })
    }
}
