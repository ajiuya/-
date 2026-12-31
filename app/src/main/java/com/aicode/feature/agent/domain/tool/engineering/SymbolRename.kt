package com.aicode.feature.agent.domain.tool.engineering

import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.SourceStructure
import com.aicode.feature.agent.domain.analysis.parseSource
import com.aicode.feature.agent.domain.analysis.sourceLanguage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class RenamePlan(val scopeHash: String, val changes: List<Change>, val problem: JsonObject?)
private val identifier = Regex("[a-zA-Z_][a-zA-Z_0-9]{0,127}")
private val reserved = ("_ as break class continue do else false for fun if in interface is null object package return super this throw true try typealias typeof val var when while " +
    "abstract assert boolean byte case catch char const default double enum extends final finally float goto implements import instanceof int long native new private protected public short static strictfp switch synchronized throws transient void volatile record yield sealed").split(' ').toSet()

private fun SourceStructure.qualifier(index: Int): String {
    var i = index
    while (i >= 2 && word(i - 1) == "." && tokens[i - 2].identifier) i -= 2
    return tokens.subList(i, index).joinToString("") { it.text }.removeSuffix(".")
}

internal fun EngineeringSession.renamePlan(args: Args): RenamePlan {
    val path = args.string("path")
    val line = args.number("line", 0, 1..Int.MAX_VALUE)
    val old = args.string("symbol")
    val new = args.string("newName")
    val language = requireNotNull(sourceLanguage(path))
    require(identifier.matches(old) && identifier.matches(new) && old != new && new !in reserved)
    if (language == "kotlin") require(new.any { it != '_' })
    val original = read(path)
    val target = parseSource(path, original, checkpoint)
    val at = target.declarations.keys.singleOrNull { target.tokens[it].line == line && target.word(it) == old }
    val decl = at?.let { target.declarations[it] }
    val pkg = target.packageName()
    val local = decl?.kind == "variable"
    val block = if (local) target.declarations.values.filter { it.callable && it.end < at && (it.bodyEnd ?: 0) > at }
        .maxByOrNull { it.end } else null
    val candidates = mutableListOf<JsonObject>()
    var problems = 0
    fun reject(file: String, position: Int, reason: String) {
        problems++
        if (candidates.size < 24) candidates.add(buildJsonObject {
            put("path", file.take(512)); put("line", position); put("reason", reason)
        })
    }
    when {
        decl == null -> reject(path, line, "declaration_not_unique")
        local -> {
            if (block == null || target.word(block.end) != "{") reject(path, line, "unknown_scope")
            else {
                val before = target.tokens.subList(block.end + 1, at)
                if (before.count { it.text == "{" } != before.count { it.text == "}" } ||
                    before.count { it.text == "(" } != before.count { it.text == ")" }) reject(path, line, "nested_local_scope")
            }
        }
        decl.owner != null || !path.endsWith(".kt") || decl.kind !in setOf("class", "interface", "object", "function", "typealias") -> reject(path, line, "unsupported_scope")
        decl.kind == "function" && target.word(at - 1) != "fun" -> reject(path, line, "generic_or_extension")
    }
    val changes = mutableListOf<Change>()
    var bytes = 0L
    val metadata = scan(if (local) path else HOME) { file, text, raw ->
        if (file == path && original != text) reject(file, line, "target_changed")
        if (file.endsWith(".java") && "\\u" in text) reject(file, 1, "unicode_escape")
        if (old !in text && new !in text) return@scan
        val src = if (file == path) target else parseSource(file, text, checkpoint)
        if (!src.complete) reject(file, 1, "incomplete_parse")
        val samePackage = src.packageName() == pkg
        val qualified = if (pkg.isEmpty()) old else "$pkg.$old"
        val imports = src.tokens.indices.filter { src.word(it) == "import" }.map { idx ->
            val end = (idx + 1 until src.tokens.size).firstOrNull { src.tokens[it].line != src.tokens[idx].line || src.word(it) == ";" } ?: src.tokens.size
            src.tokens.subList(idx + 1, end).joinToString("") { it.text }
        }
        val referenced = qualified in imports
        val conflictingImport = imports.any { it.endsWith(".$old") && it != qualified || it.endsWith(".*") && !referenced }
        val positions = mutableListOf<Int>()
        val checkImplicitIt = (old == "it" || new == "it") && sourceLanguage(file) == "kotlin"
        var nestedBraces = 0
        var inInitializer = false
        var initializerDepth = 0
        var pendingElse = 0
        for ((i, token) in src.tokens.withIndex()) {
            if (i % 512 == 0) checkpoint()
            if (block != null && i !in block.start..requireNotNull(block.bodyEnd)) continue
            if (checkImplicitIt && (block == null || i > block.end)) {
                // The lexer cannot tell whether a nested block introduces an implicit lambda parameter.
                when (token.text) {
                    "{" -> nestedBraces++
                    "}" -> nestedBraces--
                }
            }
            if (local && i == at) inInitializer = true
            else if (inInitializer) {
                // A name used in its own Kotlin initializer can still refer to an outer property.
                if (initializerDepth == 0 && (token.text == ";" || language == "kotlin" && pendingElse == 0 &&
                        token.line > src.tokens[i - 1].line && token.text != "else" &&
                        src.word(i - 1) !in setOf("=", "by", ",", "+", "-", "*", "/", ":", "?", "else", ">", "&", "|"))) {
                    inInitializer = false
                }
                when (token.text) {
                    "if" -> if (initializerDepth == 0) pendingElse++
                    "else" -> if (initializerDepth == 0 && pendingElse > 0) pendingElse--
                    "(", "[", "{" -> initializerDepth++
                    ")", "]", "}" -> initializerDepth--
                }
            }
            if (!token.identifier || token.name != old && token.name != new) continue
            val declaration = src.declarations[i]
            val selected = file == path && i == at
            val prefix = src.qualifier(i)
            val previous = src.word(i - 1)
            val next = src.word(i + 1)
            val importSite = src.word(if (prefix.isEmpty()) i - 1 else i - 3 - prefix.count { it == '.' } * 2) == "import"
            val reason = when {
                token.name == new -> if (samePackage || referenced || file == path || prefix == pkg) "name_collision" else continue
                token.text != old -> "escaped_identifier"
                selected -> null
                nestedBraces > 0 -> "possible_implicit_lambda_parameter"
                declaration != null -> "same_name_declaration"
                previous == "@" || next == "@" || next == ":" || next == "-" && src.word(i + 2) == ">" -> "label_or_binding"
                local -> when {
                    inInitializer || i <= requireNotNull(at) || previous == "." || previous == ":" || next in setOf("(", "{") ||
                        language == "kotlin" && next == "," && previous == "{" ||
                        language == "kotlin" && next == "<" && src.tokens[i + 1].offset == token.offset + token.text.length ||
                        next == "=" && previous in setOf("(", ",") -> "uncertain_local_reference"
                    else -> null
                }
                next == "as" || previous == "as" || previous == ":" && src.word(i - 2) == ":" -> "alias_or_callable_reference"
                previous == "." && (pkg.isEmpty() || prefix != pkg) -> "unknown_receiver"
                previous != "." && !samePackage && !referenced -> "unresolved_import"
                previous != "." && conflictingImport -> "ambiguous_import"
                previous == "package" || previous == "import" && next == "." -> "package_segment"
                decl?.kind == "function" && !importSite && next != "(" && next != "{" -> "uncertain_call"
                else -> null
            }
            if (reason != null) reject(file, token.line, reason) else positions.add(token.offset)
        }
        if (positions.isNotEmpty() && problems == 0) {
            bytes += raw.size
            if (bytes > 4 * 1024 * 1024 || changes.size >= 32) throw AnalysisLimit()
            val updated = buildString {
                var cursor = 0
                for (offset in positions) {
                    append(text, cursor, offset); append(new); cursor = offset + old.length
                    if (length > 1024 * 1024) throw AnalysisLimit()
                }
                append(text, cursor, text.length)
            }
            changes.add(Change(file, text, updated))
        }
    }
    if (metadata["complete"] != JsonPrimitive(true)) reject(path, line, "incomplete_scan")
    if (changes.none { it.path == path } && problems == 0) reject(path, line, "missing_target")
    val problem = if (problems == 0) null else buildJsonObject {
        put("applied", false); put("candidates", JsonArray(candidates)); put("unresolved", problems)
        put("complete", metadata.getValue("complete"))
    }
    return RenamePlan(metadata.getValue("sha256").jsonPrimitive.content, changes, problem)
}
