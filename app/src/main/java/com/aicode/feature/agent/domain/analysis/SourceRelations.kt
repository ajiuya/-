package com.aicode.feature.agent.domain.analysis

import com.aicode.feature.workspace.domain.sha256Fingerprint
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val nonCalls = setOf("if", "for", "while", "when", "switch", "catch", "return", "throw", "try", "else", "finally",
    "do", "synchronized", "fun", "class", "interface", "object", "super", "this", "constructor", "init", "new", "assert")
private val shapeKeywords = nonCalls + setOf("val", "var", "break", "continue", "true", "false", "null", "in", "is", "as")
private val testPath = Regex("/(?:test|tests|androidTest|testFixtures|commonTest|[a-zA-Z]+UnitTest)/|(?:Test|Tests|Spec)\\.(?:java|kts?)$")
private data class Site(val path: String, val line: Int, val column: Int, val caller: String?, val call: String, val kind: String)
private data class Shape(val path: String, val name: String, val owner: String?, val line: Int, val features: IntArray)

private fun SourceStructure.callAt(i: Int, kotlin: Boolean): Boolean {
    if (word(i) in nonCalls || word(i - 1) == "@") return false
    var j = i + 1
    if (word(j) == "<") {
        var level = 0
        do {
            when (word(j)) {
                "<" -> level++
                ">" -> level--
                "{", "}", ";", "=", "" -> return false
            }
            j++
        } while (level > 0 && j - i < 48)
    }
    return word(j) == "(" || kotlin && word(j) == "{" && tokens[i].line == tokens[j].line
}

private fun SourceStructure.features(decl: Declaration, checkpoint: () -> Unit): IntArray? {
    val end = decl.bodyEnd ?: return null
    val start = decl.end + 1
    val last = if (word(decl.end) == "{") end - 1 else end
    if (last - start < 2) return null
    val hashes = IntArray(minOf(last - start - 1, 1024))
    var a = 0
    var b = 0
    for (k in start..minOf(last, start + hashes.size + 1)) {
        if (k % 512 == 0) checkpoint()
        val token = tokens[k]
        val c = when {
            token.identifier && token.text !in shapeKeywords -> if (word(k + 1) == "(") 1 else 2
            token.text.firstOrNull()?.isDigit() == true -> 3
            else -> token.text.hashCode()
        }
        if (k >= start + 2) hashes[k - start - 2] = (a * 1009 + b) * 1009 + c
        a = b
        b = c
    }
    hashes.sort()
    return hashes
}

private fun similarity(a: IntArray, b: IntArray): Int {
    var i = 0
    var j = 0
    var common = 0
    while (i < a.size && j < b.size) {
        when {
            a[i] < b[j] -> i++
            a[i] > b[j] -> j++
            else -> { i++; j++; common++ }
        }
    }
    return common * 200 / (a.size + b.size)
}

internal class SourceRelations(
    private val request: ProjectQuery, private val page: AnalysisPage, private val checkpoint: () -> Unit,
) {
    private val symbol = requireNotNull(request.symbol)
    private val outgoing = request.direction == "callees"
    private val sites = mutableMapOf<String, MutableList<Site>>()
    private val shapes = mutableListOf<Shape>()
    private val impacted = mutableSetOf<String>()
    private var featuresLeft = 3_000_000
    private var siteCount = 0
    private var declarations = 0
    private var seed: Shape? = null

    fun accept(path: String, text: String, bytes: ByteArray) {
        if (request.tool == ProjectTool.CONTEXT && symbol !in text) return
        val source = parseSource(path, text, checkpoint)
        if (!source.complete) page.incomplete = true
        val kotlin = sourceLanguage(path) == "kotlin"
        val fileHash by lazy { sha256Fingerprint(bytes).removePrefix("sha256:") }
        val selectedFile = request.target == null || request.target == path
        if (request.tool == ProjectTool.SIMILAR) {
            for ((index, decl) in source.declarations) {
                if (!decl.callable || decl.bodyEnd == null) continue
                if (shapes.size >= 32_768 || featuresLeft <= 0) { page.incomplete = true; break }
                val token = source.tokens[index]
                val features = source.features(decl, checkpoint) ?: continue
                featuresLeft -= features.size
                val shape = Shape(path, token.name.take(160), decl.owner, token.line, features)
                if (selectedFile && token.name == symbol && (request.line == null || token.line == request.line)) {
                    declarations++
                    seed = shape
                }
                shapes.add(shape)
            }
            return
        }
        source.visit(checkpoint) { i, token, decl, scopes ->
            if (decl != null) {
                if (token.name != symbol || !selectedFile || request.line != null && token.line != request.line) return@visit
                declarations++
                if (request.tool == ProjectTool.CONTEXT) page.add {
                    put("kind", "declaration")
                    put("path", path)
                    put("name", token.name)
                    put("owner", decl.owner)
                    put("signature", source.signature(decl))
                    put("line", token.line)
                    put("column", token.column)
                    val first = source.tokens[decl.start].line
                    put("startLine", first)
                    put("endLine", decl.endLine)
                    put("fileSha256", fileHash)
                    if (decl.callable && source.uniqueBlock(symbol, token.line) != null) {
                        put("editScope", buildJsonObject {
                            put("functionName", symbol)
                            put("functionLine", token.line)
                            put("expectedSha256", fileHash)
                        })
                    }
                    val count = minOf(12, decl.endLine - first + 1)
                    var clipped = count < decl.endLine - first + 1
                    put("snippet", buildJsonArray {
                        var hideContinuation = false
                        text.lineSequence().drop(first - 1).take(count).forEachIndexed { n, line ->
                            val summary = line.summary()
                            val value = if (hideContinuation) "[redacted]" else line.takeWhile { it == ' ' || it == '\t' }.take(80) + summary
                            if (line.length > 512) clipped = true
                            add(buildJsonObject { put("line", first + n); put("text", value) })
                            if (summary.endsWith("[redacted]") && (line.trimEnd().endsWith('=') || "\"\"\"" in line || "-----BEGIN " in line)) {
                                hideContinuation = true
                            }
                        }
                    })
                    put("snippetTruncated", clipped)
                }
                return@visit
            }
            if (siteCount >= 120_000) { page.incomplete = true; return@visit }
            val target = token.name
            val direct = target == symbol
            if (!request.tool.graph && !direct || target.length > 160) return@visit
            val call = source.callAt(i, kotlin)
            if (!call && (!direct || request.tool == ProjectTool.CALLS)) return@visit
            val caller = scopes.lastOrNull { it.kind == "function" || it.kind == "method" || it.kind == "constructor" }?.name
            val key = if (outgoing) caller ?: return@visit else target
            if (request.depth == 1 && key != symbol) return@visit
            sites.getOrPut(key) { mutableListOf() }.add(Site(path, token.line, token.column, caller, target, if (call) "call" else "reference"))
            siteCount++
        }
    }

    fun finish() {
        if (request.tool == ProjectTool.SIMILAR) {
            val target = seed ?: return
            if (declarations != 1) return
            val matches = shapes.asSequence().filter { it !== target }.map {
                checkpoint()
                it to similarity(target.features, it.features)
            }.filter { it.second >= 50 }.sortedByDescending { it.second }
            for ((shape, score) in matches) page.add {
                put("path", shape.path)
                put("line", shape.line)
                put("name", shape.name)
                put("owner", shape.owner)
                put("similarityPercent", score)
                put("normalizedTriples", shape.features.size)
            }
            return
        }
        val queue = ArrayDeque<Pair<String, Int>>()
        val seen = mutableSetOf(symbol)
        queue.add(symbol to 1)
        while (queue.isNotEmpty()) {
            val (name, level) = queue.removeFirst()
            for (site in sites[name].orEmpty()) {
                checkpoint()
                val next = if (outgoing) site.call else site.caller
                if (level < request.depth && next != null && seen.add(next)) queue.add(next to level + 1)
                if (request.tool == ProjectTool.IMPACT) impacted.add(site.path)
                page.add {
                    put("kind", site.kind)
                    put("path", site.path)
                    put("line", site.line)
                    put("column", site.column)
                    put("caller", site.caller)
                    put(if (site.kind == "call") "callee" else "name", site.call)
                    put("depth", level)
                    if (request.tool == ProjectTool.IMPACT) put("test", testPath.containsMatchIn(site.path))
                }
            }
        }
    }

    fun metadata(out: JsonObjectBuilder) = with(out) {
        put("symbol", symbol)
        put("candidatesOnly", true)
        put("declarations", declarations)
        when (request.tool) {
            ProjectTool.CALLS -> put("direction", request.direction)
            ProjectTool.IMPACT -> {
                put("affectedFiles", impacted.size)
                put("testFiles", impacted.count { testPath.containsMatchIn(it) })
            }
            ProjectTool.SIMILAR -> {
                put("comparison", "Dice similarity of normalized token triples, first 1024 triples per body, minimum 50%")
                put("targetStatus", when (declarations) { 0 -> "missing_or_too_short"; 1 -> "selected"; else -> "ambiguous" })
            }
            else -> Unit
        }
    }
}
