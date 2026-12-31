package com.aicode.feature.agent.domain.analysis

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.xml.sax.Attributes

private val buildNames = setOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
private val projectMarkers = mapOf("package.json" to "Node.js", "pyproject.toml" to "Python", "Cargo.toml" to "Rust",
    "go.mod" to "Go", "pom.xml" to "Maven", "pubspec.yaml" to "Dart", "CMakeLists.txt" to "CMake")
private val sourceRoot = Regex("/src/([^/]+)/(java|kotlin|res|cpp|aidl)$")
private val testSourceSet = Regex("/src/[^/]*test[^/]*/", RegexOption.IGNORE_CASE)
private val includeModules = Regex("""(?m)^[ \t]*include\b[ \t]*(?:\(([^)]{1,8192})\)|([^\n]{1,2048}))""")
private val moduleName = Regex("""["'](:?[a-zA-Z0-9_.:-]+)["']""")

internal class ProjectFiles(
    private val request: ProjectQuery, private val page: AnalysisPage, private val checkpoint: () -> Unit,
) {
    private val kinds = linkedSetOf<String>()
    private val gradle = if (request.tool == ProjectTool.GRADLE) GradleDependencies(request.query, page, checkpoint) else null
    private val tests = if (request.tool == ProjectTool.TEST) TestReports(page, checkpoint) else null
    private val trace = request.resource?.let { ResourceTrace(it, page, checkpoint) }

    fun accepts(path: String, directory: Boolean): Boolean {
        val name = path.substringAfterLast('/')
        return when (request.tool) {
            ProjectTool.MAP -> name in buildNames || name in projectMarkers || name == "AndroidManifest.xml" ||
                sourceLanguage(path) != null && (!directory || !testSourceSet.containsMatchIn(path))
            ProjectTool.GRADLE -> name.endsWith(".gradle") || name.endsWith(".gradle.kts") || name.endsWith(".versions.toml") ||
                (!directory && (name.endsWith(".txt") || name.endsWith(".log")))
            ProjectTool.RESOURCE -> sourceLanguage(path) != null || name == "AndroidManifest.xml" ||
                name.endsWith(".xml") && "/res/" in path || trace?.definesResource(path) == true
            ProjectTool.TEST -> name.endsWith(".xml", true)
            else -> false
        }
    }

    fun metadataOnly(path: String) = trace != null && sourceLanguage(path) == null && !path.endsWith(".xml")

    fun directory(path: String): Boolean {
        if (request.tool != ProjectTool.MAP) return false
        val match = sourceRoot.find(path) ?: return false
        val variant = match.groupValues[1]
        val kind = when {
            testSourceSet.containsMatchIn(path) -> "testRoot"
            match.groupValues[2] == "res" -> "resourceRoot"
            else -> "sourceRoot"
        }
        entry(path, kind, variant)
        return true
    }

    private fun entry(path: String, kind: String, name: String, line: Int? = null) = page.add {
        put("path", path)
        put("kind", kind)
        put("name", name.summary())
        if (line != null) put("line", line)
    }

    fun accept(path: String, text: String) {
        if (gradle != null) return gradle.accept(path, text)
        if (tests != null) return tests.accept(path, text)
        if (trace != null) return trace.accept(path, text)
        val name = path.substringAfterLast('/')
        when {
            name in buildNames -> {
                kinds.add("Gradle")
                val settings = name.startsWith("settings.")
                entry(path, if (settings) "settings" else "build", path.substringBeforeLast('/').substringAfterLast('/'))
                if (settings) {
                    val script = stripGradleComments(text, checkpoint)
                    for (include in includeModules.findAll(script)) {
                        checkpoint()
                        for (match in moduleName.findAll(include.value)) entry(path, "module", match.groupValues[1])
                    }
                }
            }
            name == "AndroidManifest.xml" -> {
                kinds.add("Android")
                entry(path, "manifest", name)
                parseProjectXml(text, checkpoint, object : ProjectXmlHandler() {
                    var activity: String? = null
                    var launcher = false
                    var main = false
                    var startLine = 0
                    override fun start(tag: String, attrs: Attributes) {
                        val component = attrs.getValue("android:name") ?: attrs.getValue("name")
                        when (tag) {
                            "application" -> if (component != null) entry(path, "application", component, line)
                            "activity", "activity-alias" -> { activity = component; startLine = line }
                            "intent-filter" -> { launcher = false; main = false }
                            "action" -> if (component == "android.intent.action.MAIN") main = true
                            "category" -> if (component == "android.intent.category.LAUNCHER") launcher = true
                        }
                    }
                    override fun end(tag: String) {
                        if (tag == "intent-filter" && main && launcher) activity?.let { entry(path, "launcher", it, startLine) }
                        if (tag == "activity" || tag == "activity-alias") activity = null
                    }
                })
            }
            name in projectMarkers -> {
                val kind = projectMarkers.getValue(name)
                kinds.add(kind)
                entry(path, "project", kind)
            }
            else -> {
                kinds.add(if (path.endsWith(".java")) "Java" else "Kotlin")
                if ("main" !in text) return
                val source = parseSource(path, text, checkpoint)
                if (!source.complete) page.incomplete = true
                for ((i, declaration) in source.declarations) {
                    if (!declaration.callable || source.tokens[i].name != "main") continue
                    if (declaration.kind == "method" && "static" !in source.signature(declaration)) continue
                    entry(path, "mainCandidate", declaration.owner?.let { "$it.main" } ?: "main", source.tokens[i].line)
                }
            }
        }
    }

    fun finish() {
        gradle?.finish()
        tests?.finish()
    }

    fun metadata(out: JsonObjectBuilder) {
        if (request.tool == ProjectTool.MAP) out.put("projectTypes", buildJsonArray { kinds.forEach { add(it) } })
        gradle?.metadata(out)
        tests?.metadata(out)
        trace?.metadata(out)
    }
}
