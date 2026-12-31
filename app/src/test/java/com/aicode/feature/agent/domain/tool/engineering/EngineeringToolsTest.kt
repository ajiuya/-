package com.aicode.feature.agent.domain.tool.engineering

import com.aicode.feature.agent.domain.analysis.AnalysisChanged
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.agent.domain.tool.engineeringReads
import com.aicode.feature.agent.domain.tool.engineeringWrites
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.testutil.TestFileAccessProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineeringToolsTest {
    @get:Rule val folder = TemporaryFolder()
    private fun file(name: String) = File(folder.root, name.removePrefix(HOME).trimStart('/'))
    private fun create(name: String, text: String): String {
        val path = "$HOME/$name"
        file(path).apply { parentFile.mkdirs(); writeText(text) }
        return path
    }
    private val versions = FileVersionRegistry()
    private val snapshots = mutableListOf<String>()
    private val writer = ChangeWriter(WorkspaceFileLock(), versions) { _, path -> snapshots.add(path) }
    private val testFiles = TestFileAccessProvider()
    private var onWrite: (String) -> Unit = {}
    private var checkSource: () -> Unit = {}
    private val access = object : FileAccessProvider by testFiles {
        override fun resolvePath(path: String, followFinalLink: Boolean) = file(path).canonicalPath
        override fun isDirectory(path: String) = file(path).isDirectory
        override fun isFile(path: String) = file(path).isFile
        override fun lastModified(path: String) = file(path).lastModified()
        override fun listFiles(path: String) = testFiles.listFiles(file(path).path)
        override fun fingerprint(path: String) = testFiles.fingerprint(file(path).path)
        override fun toDisplayPath(path: String) = path
        override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) {
            onWrite(path)
            file(path).writeText(content, encoding)
        }
    }
    private fun session(block: suspend EngineeringSession.() -> Unit) {
        val ref = WorkspaceRef.nativeLocal("local", folder.root.path)
        val context = AgentContext(null, null, HOME, null, sessionId = "test")
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "local", access, mockk(), null, workspaceRef = ref) { checkSource() }
        val mapper = mockk<WorkspacePathMapper>()
        every { mapper.resolveFile(any(), true) } answers { file(firstArg()) }
        runBlocking(execution) {
            val root = WorkspaceRootRead(mapper, mockk()).capture(HOME, execution, coroutineContext)
            try { EngineeringSession(access, root, context, ref, "local", { checkSource() }).block() }
            finally { root.closePreviewDirectory() }
        }
    }
    private fun proof(result: ToolResult) = mapOf("apply" to JsonPrimitive(true), "previewSha256" to (result as ToolResult.Success).data.jsonObject.getValue("previewSha256"))
    private fun readVersions(vararg paths: String) = paths.forEach { versions.recordRead("test", it, requireNotNull(access.fingerprint(it))) }
    private fun batch(vararg paths: String) = mapOf("edits" to JsonArray(paths.map { path -> buildJsonObject {
        put("path", path); put("old_string", "first\nsecond"); put("new_string", "after\nsecond")
    } }))
    private fun JsonObject.items() = getValue("items").jsonArray

    @Test fun allEngineeringToolsAreRegisteredOnce() {
        assertEquals(12, descriptions.size)
        assertEquals(engineeringReads + engineeringWrites + "runTests", descriptions.keys)
    }

    @Test fun batchChecksAllVersionsAndSnapshotsBeforeWriting() = session {
        val a = create("a.txt", "first\r\nsecond")
        val b = create("b.txt", "first\nsecond")
        val args = batch(a, b)
        val apply = args + proof(writer.execute(this, "batchEdit", args))
        readVersions(a)
        assertTrue(writer.execute(this, "batchEdit", apply) is ToolResult.Error)
        assertTrue(snapshots.isEmpty())
        readVersions(b)
        onWrite = { assertEquals(listOf(a, b), snapshots) }
        assertTrue(writer.execute(this, "batchEdit", apply) is ToolResult.Success)
        assertEquals("after\r\nsecond", file(a).readText())
        assertEquals("after\nsecond", file(b).readText())
        assertEquals(access.fingerprint(a), versions.get("test", a))
    }

    @Test fun lostAuthorizationStopsEvenRestorationAndInvalidatesReadProofs() = session {
        val a = create("a.txt", "first\nsecond")
        val b = create("b.txt", "first\nsecond")
        readVersions(a, b)
        val args = batch(a, b)
        val apply = args + proof(writer.execute(this, "batchEdit", args))
        val attempted = mutableListOf<String>()
        onWrite = { attempted.add(it); if (it == b) throw LocalRuntimeAuthorizationRequired() }
        try { writer.execute(this, "batchEdit", apply); fail() } catch (_: LocalRuntimeAuthorizationRequired) { }
        assertEquals(listOf(a, b), attempted)
        assertNull(versions.get("test", a)); assertNull(versions.get("test", b))
    }

    @Test fun partialFailureRestoresOnlyKnownWrites() = session {
        val a = create("a.txt", "first\nsecond")
        val b = create("b.txt", "first\nsecond")
        val c = create("c.txt", "first\nsecond")
        readVersions(a, b, c)
        val args = batch(a, b, c)
        val apply = args + proof(writer.execute(this, "batchEdit", args))
        onWrite = { if (it == c) { file(b).writeText("external"); throw IOException() } }
        val state = (writer.execute(this, "batchEdit", apply) as ToolResult.Partial).data.jsonObject.getValue("files").jsonObject
        assertEquals(JsonPrimitive("restored"), state[a])
        assertEquals(JsonPrimitive("conflict"), state[b])
        assertEquals("first\nsecond", file(a).readText())
        assertEquals("external", file(b).readText())
        assertNull(versions.get("test", b))
    }

    @Test fun jsonEditPreservesOtherFieldsAndChecksScalarTypes() {
        val padding = "x".repeat(512 * 1024)
        val body = "{\"other\":\"$padding\",\"items\":[{\"key\":\"old\"}]}"
        val fields = listOf("items", "0", "key")
        assertEquals(body.replace("old", "new\\nvalue"), updateField("a.json", body, fields, "new\nvalue"))
        assertThrows(IllegalArgumentException::class.java) { updateField("a.json", "{\"n\":1.5}", listOf("n"), "2") }
        assertThrows(IllegalArgumentException::class.java) { updateField("a.json", "{\"n\":1,\"a\":{\"x\":1,\"x\":2}}", listOf("n"), "2") }
    }

    @Test fun structuredEditsPreserveFormattingAndRejectAmbiguity() {
        assertEquals("{\"key\": [1,3]}", updateField("a.json", "{\"key\": [1,2]}", listOf("key", "1"), "3"))
        assertEquals("key: \"two\" # saved\r\n", updateField("a.yml", "key: one # saved\r\n", listOf("key"), "two"))
        assertEquals("[lib]\nurl = \"x\" # saved", updateField("a.toml", "[lib]\nurl = \"y\" # saved", listOf("lib", "url"), "x"))
        val xml = "<r><s name='one'>a</s><s name='two'>b</s></r>"
        assertEquals(xml.replace(">b<", ">&amp;<"), updateField("a.xml", xml, listOf("r", "s[name=two]"), "&"))
        assertEquals(xml.replace("'two'", "'new'"), updateField("a.xml", xml, listOf("r", "s[name=two]", "@name"), "new"))
        assertThrows(IllegalArgumentException::class.java) { updateField("a.xml", xml, listOf("r", "s"), "x") }
        assertThrows(IllegalArgumentException::class.java) { updateField("a.json", "{\"a\":1,\"a\":2}", listOf("a"), "4") }
        assertThrows(IllegalArgumentException::class.java) { updateField("a.toml", "a=true\na=false", listOf("a"), "false") }
        assertThrows(IllegalArgumentException::class.java) { updateField("a.xml", "<!DOCTYPE x><x/>", listOf("x"), "text") }
    }

    @Test fun previewChangesWithContentAndCannotBypassRead() = session {
        val path = create("a.json", "{\"key\":123}")
        val args = mapOf("path" to JsonPrimitive(path), "fields" to JsonArray(listOf(JsonPrimitive("key"))), "value" to JsonPrimitive("42"))
        val apply = args + proof(writer.execute(this, "structuredEdit", args))
        assertTrue(writer.execute(this, "structuredEdit", apply) is ToolResult.Error)
        file(path).writeText("{\"key\":567}")
        readVersions(path)
        try { writer.execute(this, "structuredEdit", apply); fail() } catch (_: AnalysisChanged) { }
        assertEquals("{\"key\":567}", file(path).readText())
    }

    @Test fun indexRefreshesAndReportsAmbiguityAndStaticCandidates() = session {
        val src = create("Screen.kt", "package demo\n@Composable fun Screen() { Part() }\n@Composable fun Part() {}")
        create("src/test/ScreenTest.kt", "package demo\nclass ScreenTest { fun check() { Screen() } }")
        val index = SymbolIndex()
        val first = index.query(this, "symbolIndex", mapOf("limit" to JsonPrimitive(1)))
        assertEquals(JsonPrimitive(1), first["nextOffset"])
        val graph = index.query(this, "composeTree", mapOf("symbol" to JsonPrimitive("Screen")))
        assertEquals(JsonPrimitive(2), graph["reused"])
        assertEquals(2, graph.items().size)
        assertEquals(JsonPrimitive("Part"), graph.items()[1].jsonObject["symbol"])
        val tests = index.query(this, "testSelector", mapOf("paths" to JsonArray(listOf(JsonPrimitive(src)))))
        assertEquals(JsonPrimitive("demo.ScreenTest"), tests.items().single().jsonObject["selector"])
        file(src).writeText("package demo\nclass Changed")
        assertEquals(JsonPrimitive(1), index.query(this, "symbolIndex", emptyMap())["reused"])
        assertThrows(AnalysisChanged::class.java) { index.query(this, "symbolIndex", mapOf("offset" to JsonPrimitive(1), "expectedSha256" to first.getValue("sha256"))) }
        checkSource = { throw CancellationException() }
        assertThrows(CancellationException::class.java) { index.query(this, "symbolIndex", emptyMap()) }
    }

    @Test fun extractsRoomCandidatesAndOmitsQueryText() = session {
        create("Data.kt", """@Entity(tableName = "users") data class User(@PrimaryKey val id: Long, @ColumnInfo(name = "nick") val name: String)
            |@Dao interface UserDao { @Query("secret") fun get(): User }
            |@Database(entities = [User::class], version = 5) abstract class Db
            |val m = Migration(4, 5)
        """.trimMargin())
        val result = SymbolIndex().query(this, "roomSchema", emptyMap()).items().toString()
        listOf("users", "nick", "primaryKey\":true", "daoMethod", "migration", "version\":\"5").forEach { assertTrue("$it in $result", result.contains(it)) }
        assertFalse(result.contains("secret"))
    }

    @Test fun renameChecksImportsAndRefusesIncompleteOrShadowedChanges() = session {
        val a = create("A.kt", "package demo\nfun hello() = 1 // hello")
        val b = create("B.kt", "package other\nimport demo.hello\nfun use() = hello()\nval x = \"hello\"")
        val args = buildJsonObject { put("path", a); put("symbol", "hello"); put("line", 2); put("newName", "greet") }
        val apply = args + proof(writer.execute(this, "renameSymbol", args))
        readVersions(a, b)
        assertTrue(writer.execute(this, "renameSymbol", apply) is ToolResult.Success)
        assertTrue(file(a).readText().contains("greet() = 1 // hello"))
        assertTrue(file(b).readText().contains("import demo.greet\nfun use() = greet()\nval x = \"hello\""))
        val second = args + mapOf("symbol" to JsonPrimitive("greet"), "newName" to JsonPrimitive("swap"))
        create("C.kt", "package demo\nfun greet(i: Int) = 2")
        assertTrue(writer.execute(this, "renameSymbol", second) is ToolResult.Partial)
        create("C.kt", " ".repeat(1024 * 1024 + 1))
        assertTrue(writer.execute(this, "renameSymbol", second) is ToolResult.Partial)
    }

    @Test fun localRenameDoesNotRewriteOtherFunctionsOrNestedBindings() = session {
        val path = create("Local.kt", "fun first() { val old = 1; println(old) }\nfun second() { val old = 2; println(old) }")
        val args = buildJsonObject { put("path", path); put("symbol", "old"); put("line", 1); put("newName", "fresh") }
        val preview = renamePlan(args)
        assertNull(preview.problem)
        assertEquals("fun first() { val fresh = 1; println(fresh) }\nfun second() { val old = 2; println(old) }", preview.changes.single().after)
        create("Local.kt", "fun first() { if (true) { val old = 1 }; println(old) }")
        assertNotNull(renamePlan(args).problem)
    }

    @Test fun kotlinRenameRejectsImplicitLambdaBindingsAndUnderscoreOnlyNames() = session {
        val path = create("Local.kt", "fun f(): List<Int> { val value = 42; return listOf(1).map { value + 1 } }")
        fun args(old: String, new: String) = buildJsonObject {
            put("path", path); put("line", 1); put("symbol", old); put("newName", new)
        }
        assertTrue(writer.execute(this, "renameSymbol", args("value", "it")) is ToolResult.Partial)
        assertNull(renamePlan(args("value", "fresh")).problem)
        for (name in listOf("_", "__", "___")) {
            assertThrows(IllegalArgumentException::class.java) { renamePlan(args("value", name)) }
        }
        create("Local.kt", "fun f(): List<Int> { val it = 42; return listOf(1).map { it + 1 } }")
        assertTrue(writer.execute(this, "renameSymbol", args("it", "value")) is ToolResult.Partial)
        assertTrue(snapshots.isEmpty())
        create("Local.kt", "fun f(): Int { val value = 42; return value }")
        assertEquals("fun f(): Int { val it = 42; return it }", renamePlan(args("value", "it")).changes.single().after)
    }

    @Test fun indexDoesNotReuseOtherWorkspaceOrRuntimeResults() = session {
        create("One.kt", "class Example")
        val index = SymbolIndex()
        index.query(this, "symbolIndex", emptyMap())
        val other = EngineeringSession(files, root, context, ref, "other", checkpoint)
        assertEquals(JsonPrimitive(0), index.query(other, "symbolIndex", emptyMap())["reused"])
        assertEquals(JsonPrimitive(0), index.query(this, "symbolIndex", emptyMap())["reused"])
    }

    @Test fun commandsSeparateStatusDiffAndTestSelectors() {
        val task = mapOf("task" to JsonPrimitive(":app:testUniversalDebugUnitTest"), "tests" to JsonArray(listOf(JsonPrimitive("demo.A.test"))))
        assertEquals("./gradlew :app:testUniversalDebugUnitTest --tests demo.A.test --console=plain", engineeringCommand("runTests", task))
        listOf(":app:clean", ":a:test;exit", ":a:test --init-script bad", ":..:test").forEach {
            assertThrows(IllegalArgumentException::class.java) { engineeringCommand("runTests", mapOf("task" to JsonPrimitive(it))) }
        }
        assertThrows(IllegalArgumentException::class.java) { engineeringCommand("runTests", task + ("tests" to JsonArray(listOf(JsonPrimitive("demo.A;exit"))))) }
        val status = gitOutput("gitStatus", emptyMap(), CommandResult("## demo\nMM src.kt\n?? new.kt", 0)) { }
        assertEquals(JsonPrimitive("M"), status.items()[0].jsonObject["index"])
        assertEquals(JsonPrimitive(true), status.items()[1].jsonObject["untracked"])
        val patch = "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1 +1 @@\n-old\n+password=hidden"
        val diff = gitOutput("gitDiff", emptyMap(), CommandResult(patch, 0, true)) { }
        assertEquals(JsonPrimitive(1), diff.items().last().jsonObject["newLine"])
        assertEquals(JsonPrimitive(false), diff["complete"])
        assertFalse(diff.toString().contains("hidden"))
    }

    @Test fun testExitAndCancellationAreNotInferredFromLogs() = session {
        create("gradlew", "")
        create("app/build.gradle.kts", "")
        val args = mapOf("task" to JsonPrimitive(":app:testDebugUnitTest"))
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returnsMany listOf(
            CommandResult("BUILD SUCCESSFUL", null), CommandResult("BUILD SUCCESSFUL", 2), CommandResult("ok", 0, true))
        val unknown = command("runTests", args, engine, HOME) as ToolResult.Partial
        assertEquals("unknown", unknown.data.jsonObject.getValue("outcome").jsonPrimitive.content)
        assertTrue(command("runTests", args, engine, HOME) is ToolResult.Partial)
        assertEquals(JsonPrimitive(true), (command("runTests", args, engine, HOME) as ToolResult.Success).data.jsonObject["truncated"])
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } throws IOException("interrupted")
        val lost = command("runTests", args, engine, HOME) as ToolResult.Partial
        assertEquals(JsonPrimitive("unknown"), lost.data.jsonObject["outcome"])
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()
        try { command("runTests", args, engine, HOME); fail() } catch (_: LocalRuntimeAuthorizationRequired) { }
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } throws CancellationException()
        try { command("runTests", args, engine, HOME); fail() } catch (_: CancellationException) { }
    }

    @Test fun verificationSeparatesSkippedCasesFromSkippedFiles() = session {
        val changed = create("A.kt", "class A")
        assertTrue(file(changed).setLastModified(System.currentTimeMillis() - 60_000))
        for ((extra, expected) in listOf(
            "" to "reported_cases_passed",
            "<testcase name='later'><skipped/></testcase>" to "some_skipped",
            "<testcase name='broken'><failure/></testcase>" to "failures_recorded",
            "<testsuite tests='1'/>" to "incomplete",
        )) {
            val report = create("TEST-A.xml", "<testsuite><testcase name='ok'/>$extra</testsuite>")
            val args = mapOf("paths" to JsonArray(listOf(JsonPrimitive(changed))), "testReport" to JsonPrimitive(report))
            val result = (verify(args) as ToolResult.Success).data.jsonObject
            val evidence = result.getValue("evidence").jsonObject.getValue("testReport").jsonObject
            assertEquals(JsonPrimitive(expected), evidence["assessment"])
            val summary = evidence.getValue("summary").jsonObject
            assertEquals(JsonPrimitive(0), summary["filesSkipped"])
            assertEquals(JsonPrimitive(if (expected == "some_skipped") 1 else 0), summary["skipped"])
        }
    }

    @Test fun environmentReadsInlineAndroidSettingsAndIgnoresCommentedLines() = session {
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("", 0)
        for (setting in listOf("compileSdk = 36", "compileSdkVersion(36)", "compileSdkVersion 36")) {
            create("app/build.gradle.kts", "// android { compileSdk = 29 }\nandroid { $setting }\nandroid { ndkVersion = \"27.2\" }")
            val result = (command("androidEnv", emptyMap(), engine, HOME) as ToolResult.Success).data.jsonObject
            assertEquals(JsonPrimitive("36"), result["requiredSdk"])
            assertEquals(JsonPrimitive("27.2"), result["requiredNdk"])
        }
    }

    @Test fun environmentAndVerificationOnlyReturnAvailableEvidence() = session {
        create("app/build.gradle.kts", "compileSdk = 36\nndkVersion = \"27.2\"")
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncWithExit(any(), any(), any()) } returns CommandResult("javac 17\nsdk-directory\nplatform=android-35\nsecret=value", 0)
        val env = (command("androidEnv", emptyMap(), engine, HOME) as ToolResult.Success).data.toString()
        assertTrue(env.contains("android-36")); assertFalse(env.contains("secret"))
        val changed = create("a.kt", "class A")
        val report = create("test.xml", "<testsuite tests='1'><testcase name='ok'/></testsuite>")
        file(report).setLastModified(file(changed).lastModified() - 10000)
        val result = verify(mapOf("paths" to JsonArray(listOf(JsonPrimitive(changed))), "testReport" to JsonPrimitive(report))) as ToolResult.Success
        assertTrue(result.data.toString().contains("stale")); assertTrue(result.data.toString().contains("missing"))
    }
}
