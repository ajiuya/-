package com.aicode.feature.agent.domain.analysis

import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.FileEntry
import com.aicode.feature.workspace.domain.RootRead
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ProjectQueriesTest {
    private val home = "~/workspace"
    private val files = linkedMapOf<String, String>()
    private val access = mockk<FileAccessProvider>()
    private val root = mockk<RootRead>()

    init {
        every { access.resolvePath(any(), true) } answers { firstArg() }
        every { access.isDirectory(any()) } answers { firstArg<String>() !in files }
        every { access.listFiles(any()) } answers {
            val dir = firstArg<String>() + "/"
            files.keys.filter { it.startsWith(dir) }.map {
                val tail = it.removePrefix(dir)
                FileEntry(tail.substringBefore('/'), '/' in tail, 0, 0)
            }.distinctBy { it.name }
        }
        every { root.withScan<JsonObject>(access, any()) } answers {
            secondArg<(FileAccessProvider, RootRead) -> JsonObject>()(access, root)
        }
        every { root.size(any()) } answers { files.getValue(firstArg()).toByteArray().size.toLong() }
        every { root.openRead(any(), any()) } answers { files.getValue(firstArg()).byteInputStream() }
    }

    private fun analyze(tool: ProjectTool, input: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val parsed = requireNotNull(ProjectQuery.parse(tool, buildJsonObject(input)))
        return parsed.sources(access, root) {}
    }
    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.valuesOf(key: String) = rows().map { it.getValue(key).jsonPrimitive.content }

    @Test fun mapShowsModulesVariantsAndAndroidLauncherWithoutRunningScripts() {
        files["$home/settings.gradle.kts"] = "// include(\":fake\")\ninclude(\n \":app\", \":ui:menu\"\n)"
        files["$home/app/build.gradle"] = "plugins {}"
        files["$home/app/src/main/AndroidManifest.xml"] = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:name=".App">
             <activity android:name=".Home"><intent-filter><action android:name="android.intent.action.MAIN"/>
             <category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity>
             <activity android:name=".Other"><intent-filter><action android:name="android.intent.action.MAIN"/></intent-filter>
             <intent-filter><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity>
            </application></manifest>
        """.trimIndent()
        files["$home/app/src/test/java/Check.java"] = "class Check { public static void main(String[] args) {} }"
        files["$home/app/src/main/kotlin/Main.kt"] = "fun main() { println(1) }"
        files["$home/build/Generated.kt"] = "fun main() = Unit"
        val map = analyze(ProjectTool.MAP)
        assertTrue(map.valuesOf("kind").containsAll(listOf("settings", "build", "module", "manifest", "sourceRoot", "testRoot", "mainCandidate", "launcher")))
        assertTrue(map.valuesOf("name").containsAll(listOf(":app", ":ui:menu", ".App", ".Home")))
        for (item in listOf(":fake", ".Other", "Generated.kt", "Check.java")) assertFalse(map.toString().contains(item))
    }

    @Test fun contextPinsOneDeclarationButRetainsCandidateReferencesAndRedactsValues() {
        files["$home/App.kt"] = "fun read() = 1\nfun read(i: Int) {\n  val password = \"do-not-echo\"\n  send(i)\n}"
        files["$home/Call.java"] = "class Call { void use() { read(3); } }"
        val result = analyze(ProjectTool.CONTEXT) {
            put("symbol", "read"); put("target", "$home/App.kt"); put("line", 2)
        }
        assertEquals(listOf("declaration", "call"), result.valuesOf("kind"))
        assertEquals(JsonPrimitive(1), result["declarations"])
        val first = result.rows().first()
        assertEquals(JsonPrimitive(2), first.getValue("editScope").jsonObject["functionLine"])
        assertEquals(JsonPrimitive(5), first["endLine"])
        assertTrue(result.toString().contains("send(i)"))
        assertFalse(result.toString().contains("do-not-echo"))
        assertEquals(JsonPrimitive("use"), result.rows().last()["caller"])
    }

    @Test fun contextRedactsValuesThatStartOnTheNextLine() {
        files["$home/Code.kt"] = "fun configure() {\n  val password =\n    \"hidden-value\"\n}"
        val result = analyze(ProjectTool.CONTEXT) { put("symbol", "configure") }
        assertTrue(result.toString().contains("[redacted]"))
        assertFalse(result.toString().contains("hidden-value"))
    }

    @Test fun graphTracksActualCallSitesInBothDirectionsAndStopsCycles() {
        files["$home/App.kt"] = "fun start() { load<Int>(); /* helper() */ }\nfun load() = helper()\nfun helper() { start() }"
        val incoming = analyze(ProjectTool.CALLS) { put("symbol", "start"); put("depth", 4) }
        assertEquals(listOf("helper", "load", "start"), incoming.valuesOf("caller"))
        assertEquals(listOf("3", "2", "1"), incoming.valuesOf("line"))
        val outgoing = analyze(ProjectTool.CALLS) { put("symbol", "start"); put("direction", "callees"); put("depth", 2) }
        assertEquals(listOf("load", "helper"), outgoing.valuesOf("callee"))
        assertEquals(listOf("1", "2"), outgoing.valuesOf("depth"))
    }

    @Test fun expressionBodyOwnsBothBranchesButNotTheNextDeclaration() {
        files["$home/App.kt"] = "fun pick(ok: Boolean) = if (ok) left()\n    else right()\nfun next() = other()"
        val context = analyze(ProjectTool.CONTEXT) { put("symbol", "pick") }
        assertEquals(JsonPrimitive(2), context.rows().single()["endLine"])
        val calls = analyze(ProjectTool.CALLS) { put("symbol", "pick"); put("direction", "callees") }
        assertEquals(listOf("left", "right"), calls.valuesOf("callee"))
    }

    @Test fun impactSeparatesTestsAndIncludesReferencesAndIndirectCallers() {
        files["$home/Logic.kt"] = "fun load() {}\nfun launch() { load(); load() }"
        files["$home/src/test/kotlin/Suite.kt"] = "fun verify() { launch() }"
        files["$home/Other.kt"] = "val ref = ::load"
        val impact = analyze(ProjectTool.IMPACT) { put("symbol", "load") }
        assertEquals(JsonPrimitive(3), impact["affectedFiles"])
        assertEquals(JsonPrimitive(1), impact["testFiles"])
        assertEquals(listOf("call", "call", "reference", "call"), impact.valuesOf("kind"))
        assertEquals(JsonPrimitive(2), impact.rows().last()["depth"])
        assertEquals(JsonPrimitive(true), impact.rows().last()["test"])
    }

    @Test fun similarityRanksRenamedBodiesAndRequiresAnUnambiguousTarget() {
        files["$home/A.kt"] = "fun load() { val a = fetch(); send(a) }\nfun copy() { val b = query(); show(b) }"
        files["$home/B.kt"] = "fun load() { if (valid) return }"
        val result = analyze(ProjectTool.SIMILAR) { put("symbol", "load") }
        assertEquals(JsonPrimitive("ambiguous"), result["targetStatus"])
        assertEquals(0, result.rows().size)
        val selected = analyze(ProjectTool.SIMILAR) { put("symbol", "load"); put("target", "$home/A.kt") }
        assertEquals("copy", selected.valuesOf("name").first())
        assertEquals(JsonPrimitive(100), selected.rows().first()["similarityPercent"])
        assertTrue("comparison" in selected)
    }

    @Test fun gradleReportsSelectedVersionsOnlyFromExistingDependencyTree() {
        files["$home/gradle/libs.versions.toml"] = """
            [versions]
            ui = "1.5"
            [libraries]
            ui-core = { module = "test:ui", version.ref = "ui" }
        """.trimIndent()
        files["$home/app/build.gradle.kts"] = """
            dependencies {
                // implementation("ignored:ignored:9")
                implementation(libs.ui.core)
                testImplementation("test:ui:2.0")
                implementation(project(":core"))
            }
        """.trimIndent()
        val result = analyze(ProjectTool.GRADLE) { put("query", "test:ui") }
        assertEquals(listOf("declared", "declared", "catalog"), result.valuesOf("kind"))
        assertEquals(listOf("test:ui:1.5", "test:ui:2.0", "test:ui:1.5"), result.valuesOf("requested"))
        assertEquals(JsonPrimitive(1), result["potentialVersionConflicts"])
        assertTrue(result.rows().none { "selected" in it })
        assertEquals(JsonPrimitive(false), result["executedGradle"])
        files["$home/tree.log"] = "runtime - dependencies\n+--- test:ui:1.5 -> 2.0\n|    \\--- test:other:1.0 FAILED"
        val tree = analyze(ProjectTool.GRADLE) { put("path", "$home/tree.log") }
        assertEquals(JsonPrimitive("test:ui:2.0"), tree.rows().first()["selected"])
        assertEquals(JsonPrimitive("test:ui:2.0"), tree.rows().last()["parent"])
        assertEquals(JsonPrimitive(true), tree.rows().last()["unresolved"])
        assertFalse("selected" in tree.rows().last())
    }

    @Test fun richVersionConstraintsPreserveRequestsAndDoNotInventVersions() {
        files["$home/deps.txt"] = """
            +--- org.example:lib:{strictly 2.0} -> 2.0 (c)
            +--- org.example:lib:2.0
            \--- org.example:lib:{strictly 2.0
        """.trimIndent()
        val report = analyze(ProjectTool.GRADLE) { put("path", "$home/deps.txt") }
        assertEquals(JsonPrimitive("org.example:lib:{strictly 2.0}"), report.rows().first()["requested"])
        assertEquals(JsonPrimitive("org.example:lib:2.0"), report.rows().first()["selected"])
        assertEquals(JsonPrimitive(0), report["potentialVersionConflicts"])
        assertEquals(JsonPrimitive(1), report["unresolved"])
        assertFalse("selected" in report.rows().last())
    }

    @Test fun dynamicAndVersionlessDependenciesStayDistinctFromSelectedVersions() {
        files["$home/build.gradle.kts"] = "dependencies { implementation(\"group:lib:\${v}\"); api(\"group:other:2\") }"
        val script = analyze(ProjectTool.GRADLE)
        assertEquals(JsonPrimitive(1), script["unresolved"])
        assertEquals(listOf("group:lib:\${v}", "group:other:2"), script.valuesOf("requested"))
        files["$home/deps.txt"] = "+--- group:lib -> 1.0"
        val report = analyze(ProjectTool.GRADLE) { put("path", "$home/deps.txt") }
        assertEquals(listOf("group:lib:1.0"), report.valuesOf("selected"))
    }

    @Test fun resourceTraceSeparatesDefinitionsAndUsesAcrossQualifiers() {
        files["$home/res/values/strings.xml"] = "<resources><string name=\"label\">hello</string></resources>"
        files["$home/res/values-fr/strings.xml"] = "<resources><item type=\"string\" name=\"label\">salut</item></resources>"
        files["$home/res/layout-land/home.xml"] = "<View text=\"@string/label\" id=\"@+id/home\" other=\"@string/label_alt\"/>"
        files["$home/AndroidManifest.xml"] = "<manifest label=\"@string/label\"/>"
        files["$home/A.kt"] = "val a = R.string.label; val b = android.R.string.label; /* R.string.label */ val s = \"R.string.label\""
        val strings = analyze(ProjectTool.RESOURCE) { put("resource", "string/label") }
        assertEquals(JsonPrimitive(2), strings["definitions"])
        assertEquals(JsonPrimitive(3), strings["references"])
        assertTrue(strings.toString().contains("values-fr"))
        for (resource in listOf("layout/home", "id/home")) {
            val result = analyze(ProjectTool.RESOURCE) { put("resource", resource); put("path", "$home/res/layout-land/home.xml") }
            assertEquals(resource, JsonPrimitive(1), result["definitions"])
        }
    }

    @Test fun binaryResourceDefinitionsMatchForSingleFileAndDirectory() {
        val path = "$home/res/drawable-xhdpi/logo.9.png"
        files[path] = "\u0000"
        val direct = analyze(ProjectTool.RESOURCE) { put("resource", "drawable/logo"); put("path", path) }
        val directory = analyze(ProjectTool.RESOURCE) { put("resource", "drawable/logo") }
        assertEquals(listOf(path), direct.valuesOf("path"))
        assertEquals(directory.rows(), direct.rows())
    }

    @Test fun limitsMarkIncompleteEvenWhenThereAreNoMatches() {
        files["$home/Big.kt"] = " ".repeat(FILE_LIMIT.toInt() + 1)
        val result = analyze(ProjectTool.CONTEXT) { put("symbol", "test") }
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive(true), result["budgetReached"])
        assertEquals(JsonPrimitive(1), result["skippedByLimit"])
        assertEquals(JsonPrimitive(0), result["matched"])
    }

    @Test fun junitResultsAreFailureFirstAndIgnoreSystemOutputAndInvalidDocuments() {
        files["$home/results/TEST-A.xml"] = """
            <testsuites><testsuite name="A" tests="4">
             <testcase name="fine"/><testcase name="later"><skipped/></testcase>
             <testcase name="oops"><error message="password=do-not-echo"/></testcase>
             <testcase name="broken" classname="Example"><failure message="bad">at Example.check(Example.kt:27)</failure></testcase>
             <system-out>do-not-echo</system-out>
            </testsuite></testsuites>
        """.trimIndent()
        files["$home/results/TEST-B.xml"] = "<testsuite><testcase name=\"partial\"/>"
        files["$home/results/TEST-C.xml"] = "<invalid/>"
        val result = analyze(ProjectTool.TEST) { put("path", "$home/results") }
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive(2), result["filesSkipped"])
        assertEquals(JsonPrimitive(1), result["skipped"])
        assertEquals(JsonPrimitive(1), result["reports"])
        assertEquals(JsonPrimitive(4), result["tests"])
        assertEquals(listOf("failed", "error", "skipped", "passed"), result.valuesOf("status"))
        assertEquals(JsonPrimitive("Example.kt:27"), result.rows().first()["location"])
        assertFalse(result.toString().contains("do-not-echo"))
        assertFalse(result.toString().contains("partial"))
    }

    @Test fun junitSuiteCountsAreCheckedWithoutCountingNestedSuitesTwice() {
        files["$home/results/first.xml"] = """<testsuites tests="1"><testsuite tests="1"><testcase name="ok"/></testsuite></testsuites>"""
        val first = analyze(ProjectTool.TEST) { put("path", "$home/results") }
        assertEquals(JsonPrimitive(true), first["complete"])
        assertEquals(JsonPrimitive(1), first["passed"])
        files["$home/results/second.xml"] = """<testsuite tests="3" failures="2"/>"""
        val missing = analyze(ProjectTool.TEST) { put("path", "$home/results") }
        assertEquals(JsonPrimitive(false), missing["complete"])
        assertEquals(JsonPrimitive(1), missing["inconsistentReports"])
        assertEquals(JsonPrimitive(1), missing["tests"])
    }

    @Test fun rejectsDocumentTypesAndInvalidOrOutOfScopeFilters() {
        files["$home/report.xml"] = "<!DOCTYPE testsuite [<!ENTITY data SYSTEM 'file:///unavailable'>]><testsuite/>"
        assertThrows(AnalysisInput::class.java) { analyze(ProjectTool.TEST) { put("path", "$home/report.xml") } }
        assertNull(ProjectQuery.parse(ProjectTool.TEST, emptyMap()))
        assertNull(ProjectQuery.parse(ProjectTool.CONTEXT, buildJsonObject { put("symbol", "foo"); put("path", "$home/app"); put("target", "$home/other.kt") }))
        assertNull(ProjectQuery.parse(ProjectTool.CALLS, buildJsonObject { put("symbol", "Symbol"); put("depth", 5) }))
        assertNull(ProjectQuery.parse(ProjectTool.IMPACT, buildJsonObject { put("symbol", "foo"); put("direction", "callees") }))
        assertNull(ProjectQuery.parse(ProjectTool.RESOURCE, buildJsonObject { put("resource", "string/../a") }))
        assertNull(ProjectQuery.parse(ProjectTool.GRADLE, buildJsonObject { put("query", " ") }))
    }

    @Test fun paginationRejectsChangedInputsAndCancellationStopsWork() {
        files["$home/A.kt"] = "fun load() { call(); call() }"
        val result = analyze(ProjectTool.CALLS) { put("symbol", "call"); put("limit", 1) }
        assertEquals(JsonPrimitive(1), result["nextOffset"])
        files["$home/A.kt"] = "fun load() { call() }"
        assertThrows(AnalysisChanged::class.java) {
            analyze(ProjectTool.CALLS) { put("symbol", "call"); put("offset", 1); put("expectedSha256", result.getValue("sha256")) }
        }
        val request = requireNotNull(ProjectQuery.parse(ProjectTool.MAP, emptyMap()))
        assertThrows(CancellationException::class.java) { request.sources(access, root) { throw CancellationException() } }
    }
}
