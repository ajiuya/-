package com.aicode.feature.agent.domain.analysis

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

internal fun stripGradleComments(text: String, checkpoint: () -> Unit): String {
    val result = text.toCharArray()
    var quote: Char? = null
    var block = 0
    var line = false
    var i = 0
    while (i < result.size) {
        if (i % 4096 == 0) checkpoint()
        val c = text[i]
        when {
            c == '\n' -> line = false
            line -> result[i] = ' '
            quote != null -> if (c == '\\') i++ else if (c == quote) quote = null
            text.startsWith("/*", i) -> { block++; result[i] = ' '; result[++i] = ' ' }
            block > 0 && text.startsWith("*/", i) -> { block--; result[i] = ' '; result[++i] = ' ' }
            block > 0 -> result[i] = ' '
            text.startsWith("//", i) -> { line = true; result[i] = ' ' }
            c == '\'' || c == '"' -> quote = c
        }
        i++
    }
    return String(result)
}

private data class Dependency(
    val path: String, val line: Int, val kind: String, val configuration: String, val notation: String,
    val selected: String? = null, val parent: String? = null, val failed: Boolean = false,
)
private val declaration = Regex("""(?i)(?:^|[;{])\s*([a-z0-9_]*(?:implementation|compileOnly|runtimeOnly|api|annotationProcessor|classpath|ksp|kapt|coreLibraryDesugaring))\b\s*(?:\(\s*)?(?:(?:enforcedPlatform|platform|project)\s*\(\s*)?(?:["']([^"']{1,300})["']|(libs\.[\w.]+))""")
private val dependencyLine = Regex("""^([| ]*)(?:\+---|\\---)\s+(?:project )?(.+)""")
private val richRequest = Regex("""([\w.-]+:[\w.-]+):\{(?:strictly|prefer|require|reject)\s+[^{}]+\}""")
private val projectPath = Regex(""":[\w.:-]+""")
private val selectedVersion = Regex("""[\w.+-]+""")
private val assignment = Regex("""^([\w.-]+)\s*=\s*(.+)""")
private val quotedValue = Regex("""^["']([^"']+)["']""")
private val field = Regex("""\b(module|group|name|version(?:\.ref)?)\s*=\s*["']([^"']{1,300})["']""")
private val coordinate = Regex("""([\w.-]+:[\w.-]+)(?::([^:\s{}]+))?(?::[^\s{}]+)?""")
private fun catalogKey(value: String) = value.replace('-', '.').replace('_', '.')

internal class GradleDependencies(
    private val query: String?, private val page: AnalysisPage, private val checkpoint: () -> Unit,
) {
    private val entries = mutableListOf<Dependency>()
    private val aliases = mutableMapOf<String, MutableSet<String>>()
    private var conflicts = 0
    private var unresolved = 0

    fun accept(path: String, text: String) {
        val catalog = path.endsWith(".toml")
        val report = path.endsWith(".txt") || path.endsWith(".log")
        val contents = if (report || catalog) text else stripGradleComments(text, checkpoint)
        val parents = mutableListOf<String>()
        val versions = mutableMapOf<String, String>()
        var section = ""
        var configuration = ""
        for ((i, raw) in contents.lineSequence().withIndex()) {
            if (i % 128 == 0) checkpoint()
            if (entries.size >= 24_000 || versions.size >= 10_000) { page.incomplete = true; break }
            if (raw.length > 4096) { page.incomplete = true; continue }
            val line = raw.trim()
            when {
                catalog -> {
                    if (line.startsWith('[')) { section = line.substringAfter('[').substringBefore(']'); continue }
                    val match = assignment.find(line) ?: continue
                    val (key, value) = match.destructured
                    val literal = quotedValue.find(value)?.groupValues?.get(1)?.take(300)
                    if (section == "versions" && literal != null) versions[key] = literal
                    if (section != "libraries") continue
                    val fields = field.findAll(value).associate { it.groupValues[1] to it.groupValues[2] }
                    val module = fields["module"] ?: fields["group"]?.let { group -> fields["name"]?.let { "$group:$it" } }
                    val version = fields["version"] ?: fields["version.ref"]?.let { versions[it] ?: "<unresolved>" }
                    val notation = literal ?: module?.let { if (version == null) it else "$it:$version" } ?: "<unresolved>"
                    val alias = "libs." + catalogKey(key.take(200))
                    aliases.getOrPut(alias) { mutableSetOf() }.add(notation)
                    entries.add(Dependency(path, i + 1, "catalog", alias, notation))
                }
                report -> {
                    val match = dependencyLine.find(raw)
                    if (match == null) {
                        if (" - " in line) { configuration = line.substringBefore(" - ").take(160); parents.clear() }
                        continue
                    }
                    val (indent, body) = match.destructured
                    val level = indent.length / 5
                    while (parents.size > level) parents.removeAt(parents.lastIndex)
                    val parent = parents.getOrNull(level - 1)
                    val spec = body.trimEnd().removeSuffix(" (*)").removeSuffix(" (c)").removeSuffix(" (n)").removeSuffix(" FAILED")
                    val requested = spec.substringBefore(" -> ").trim()
                    val selected = spec.substringAfter(" -> ", "").trim().removePrefix("project ")
                    val plain = coordinate.matchEntire(requested)
                    val module = (plain ?: richRequest.matchEntire(requested))?.groupValues?.get(1)
                    val resolved = when {
                        " FAILED" in line || " (n)" in line -> null
                        module == null && !projectPath.matches(requested) -> null
                        selected.isEmpty() -> requested.takeIf { plain != null || projectPath.matches(it) }
                        coordinate.matches(selected) || projectPath.matches(selected) -> selected
                        module != null && selectedVersion.matches(selected) -> "$module:$selected"
                        else -> null
                    }
                    if (parents.size == level) parents.add(resolved ?: requested)
                    entries.add(Dependency(path, i + 1, "report", configuration, requested, resolved, parent, resolved == null))
                }
                else -> {
                    for (match in declaration.findAll(line)) {
                        val (config, literal, alias) = match.destructured
                        entries.add(Dependency(path, i + 1, "declared", config, literal.ifEmpty { alias }))
                    }
                }
            }
        }
    }

    private fun notation(dep: Dependency): String = if (dep.kind == "declared" && dep.notation.startsWith("libs.")) {
        aliases[dep.notation]?.singleOrNull() ?: dep.notation
    } else dep.notation

    fun finish() {
        val versions = mutableMapOf<String, MutableSet<String>>()
        for ((i, entry) in entries.withIndex()) {
            if (i % 128 == 0) checkpoint()
            val match = coordinate.matchEntire(notation(entry)) ?: continue
            val (module, version) = match.destructured
            if (version.isNotBlank() && '$' !in version && version != "<unresolved>") {
                versions.getOrPut(module) { mutableSetOf() }.add(version)
            }
        }
        val divergent = mutableSetOf<String>()
        for ((i, dep) in entries.withIndex()) {
            if (i % 128 == 0) checkpoint()
            val value = notation(dep)
            if (query != null && listOf(value, dep.notation, dep.configuration, dep.selected.orEmpty()).none { it.contains(query, true) }) continue
            val module = coordinate.matchEntire(value)?.groupValues?.get(1)
            val different = module != null && (versions[module]?.size ?: 0) > 1
            if (different) divergent.add(requireNotNull(module))
            val unknown = dep.failed || '$' in value || "<unresolved>" in value || value.startsWith("libs.")
            if (unknown) unresolved++
            page.add {
                put("path", dep.path)
                put("line", dep.line)
                put("kind", dep.kind)
                put("configuration", dep.configuration.summary())
                put("requested", value.summary())
                if (value != dep.notation) put("alias", dep.notation.summary())
                dep.selected?.let { put("selected", it.summary()) }
                dep.parent?.let { put("parent", it.summary()) }
                put("multipleRequestedVersions", different)
                put("unresolved", unknown)
            }
        }
        conflicts = divergent.size
    }

    fun metadata(out: JsonObjectBuilder) = with(out) {
        put("potentialVersionConflicts", conflicts)
        put("unresolved", unresolved)
        put("executedGradle", false)
    }
}
