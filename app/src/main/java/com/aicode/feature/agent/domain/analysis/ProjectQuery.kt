package com.aicode.feature.agent.domain.analysis

import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class ProjectTool(val id: String) {
    OUTLINE("codeOutline"), DEFINITION("findDefinition"), REFERENCES("findReferences"),
    BUILD("buildDiagnostics"), CRASH("androidCrash"),
    MAP("projectMap"), CONTEXT("codeContext"), CALLS("callHierarchy"), IMPACT("changeImpact"),
    SIMILAR("findSimilarCode"), GRADLE("gradleInsight"), RESOURCE("resourceTrace"), TEST("testReport");

    val graph get() = this == CALLS || this == IMPACT
    val selection get() = this == CONTEXT || this == SIMILAR
    val lookup get() = this == DEFINITION || this == REFERENCES || graph || selection
    val source get() = lookup || this == OUTLINE
    val acceptsDirectory get() = lookup || this == MAP || this == GRADLE || this == RESOURCE || this == TEST
    val defaultRoot get() = acceptsDirectory && this != TEST

    companion object {
        val ids = entries.map { it.id }.toSet()
        val lowercaseIds = ids.map { it.lowercase() }.toSet()
    }
}

internal class AnalysisLimit : IOException()
internal class AnalysisChanged : IOException()
internal class AnalysisInput : IOException()
internal class HistoryUnavailable : IOException()

internal data class ProjectQuery(
    val tool: ProjectTool,
    val path: String?,
    val historyId: String?,
    val symbol: String?,
    val language: String?,
    val offset: Int,
    val limit: Int,
    val expectedSha256: String?,
    val line: Int? = null,
    val target: String? = null,
    val depth: Int = 1,
    val direction: String = "callers",
    val resource: String? = null,
    val query: String? = null,
) {
    companion object {
        private val keys = setOf("path", "history_id", "symbol", "language", "offset", "limit", "expectedSha256",
            "line", "target", "depth", "direction", "resource", "query")
        private val resourceName = Regex("[a-z][a-z0-9_]*/[A-Za-z_][A-Za-z0-9_.]{0,159}")
        private val hash = Regex("[a-fA-F0-9]{64}")

        fun parse(tool: ProjectTool, args: Map<String, JsonElement>): ProjectQuery? {
            if (args.keys.any { it !in keys }) return null
            fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun integer(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            val history = if ("history_id" in args) {
                if (tool != ProjectTool.BUILD || "path" in args) return null
                text("history_id")?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
            } else null
            val path = when {
                history != null -> null
                tool.defaultRoot && "path" !in args -> "~/workspace"
                else -> text("path")?.removeSuffix("/")?.takeIf {
                    workspaceFile(it) || tool.acceptsDirectory && it == "~/workspace"
                } ?: return null
            }
            if (tool == ProjectTool.OUTLINE && sourceLanguage(requireNotNull(path)) == null) return null
            if (!tool.lookup && ("symbol" in args || "language" in args)) return null
            val symbol = if (tool.lookup) text("symbol")?.takeIf {
                it.isNotBlank() && it.length <= 160 && it.none { c -> c.isISOControl() || c in "./\\`" }
            } ?: return null else null
            val language = if ("language" in args) text("language")?.takeIf { it == "kotlin" || it == "java" } ?: return null else null
            val offset = if ("offset" in args) integer("offset") ?: return null else 0
            val limit = if ("limit" in args) integer("limit") ?: return null else 20
            val expected = if ("expectedSha256" in args) text("expectedSha256")?.takeIf(hash::matches)?.lowercase() ?: return null else null
            if (offset < 0 || limit !in 1..20 || offset > 0 && expected == null) return null
            if (!tool.selection && ("target" in args || "line" in args)) return null
            val line = if ("line" in args) integer("line")?.takeIf { it > 0 } ?: return null else null
            val target = if ("target" in args) text("target")?.takeIf {
                workspaceFile(it) && sourceLanguage(it) != null && (it == path || it.startsWith("$path/")) &&
                    (language == null || language == sourceLanguage(it))
            } ?: return null else null
            val depth = if ("depth" in args) integer("depth")?.takeIf { tool.graph && it in 1..4 } ?: return null
                else if (tool == ProjectTool.IMPACT) 2 else 1
            val direction = if ("direction" in args) text("direction")?.takeIf {
                tool == ProjectTool.CALLS && (it == "callers" || it == "callees")
            } ?: return null else "callers"
            val resource = if (tool == ProjectTool.RESOURCE) text("resource")?.takeIf {
                it.length <= 200 && resourceName.matches(it)
            } ?: return null else null
            if (tool != ProjectTool.RESOURCE && "resource" in args) return null
            val query = if ("query" in args) text("query")?.takeIf {
                tool == ProjectTool.GRADLE && it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl)
            } ?: return null else null
            return ProjectQuery(tool, path, history, symbol, language, offset, limit, expected, line, target, depth, direction, resource, query)
        }
    }
}

internal fun workspaceFile(path: String) = path.length <= 4096 && path.startsWith("~/workspace/") &&
    path.none { it.isISOControl() || it == '\\' } && path.split('/').none { it.isBlank() || it == "." || it == ".." }

internal fun sourceLanguage(path: String): String? = when (path.substringAfterLast('.', "")) {
    "kt", "kts" -> "kotlin"
    "java" -> "java"
    else -> null
}

internal class AnalysisPage(private val query: ProjectQuery) {
    private val items = mutableListOf<JsonObject>()
    private var count = 0
    private var bytesLeft = 48 * 1024
    var incomplete = false

    fun add(row: JsonObjectBuilder.() -> Unit) {
        if (count++ < query.offset || items.size >= query.limit || bytesLeft <= 0) return
        val item = buildJsonObject(row)
        bytesLeft -= item.toString().toByteArray().size
        if (bytesLeft >= 0) items.add(item) else if (items.isEmpty()) throw AnalysisLimit()
    }

    fun result(digest: MessageDigest, metadata: JsonObjectBuilder.() -> Unit): JsonObject {
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (query.expectedSha256 != null && query.expectedSha256 != sha256) throw AnalysisChanged()
        return buildJsonObject {
            put("sha256", sha256)
            put("matched", count)
            put("complete", !incomplete)
            put("offset", query.offset)
            put("nextOffset", (query.offset + items.size).takeIf { it < count })
            put("items", JsonArray(items))
            metadata()
        }.also { if (it.toString().toByteArray().size > 64 * 1024) throw AnalysisLimit() }
    }
}
