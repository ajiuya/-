package com.aicode.feature.agent.domain.tool.explorer

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.agent.domain.tool.editor.EditFileTool
import com.aicode.feature.agent.domain.tool.file.ReadFileTool
import com.aicode.testutil.TestFileAccessProvider
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryFiles
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.terminal.domain.TerminalTaskRecord
import com.aicode.feature.terminal.domain.TerminalTaskScope
import com.aicode.feature.terminal.domain.TerminalTaskScopeResolver
import com.aicode.feature.terminal.domain.TerminalTaskStatus
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.FileEntry
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectAnalysisToolsTest {
    @get:Rule val folder = TemporaryFolder()
    private val app = mockk<Context>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val paths = mockk<WorkspacePathMapper>()
    private val files = mockk<FileAccessProvider>()
    private val resolver = mockk<TerminalTaskScopeResolver>()
    private val home = "~/workspace"
    private val agent = AgentContext(null, null, home, null, sessionId = "owner")
    private val id = UUID.randomUUID().toString()
    private val scope = TerminalTaskScope("local", "a".repeat(64), "/rootfs", "container", "/workspace", "project")
    private val history = TerminalTaskHistoryRepository(object : TerminalTaskHistoryFiles {
        override fun ids() = listOf(id)
        override fun read(historyId: String) = TerminalTaskRecord(
            id, "term-$id", "test", "owner", scope, 1, 2, status = TerminalTaskStatus.UNKNOWN,
            output = "e: Example.kt:8:2 failed\nBUILD SUCCESSFUL",
        )
        override fun write(record: TerminalTaskRecord): Unit = fail("Unexpected write")
        override fun delete(historyId: String): Unit = fail("Unexpected deletion")
    })
    private val tools = ProjectAnalysisTools(app, workspaces, WorkspaceRootRead(paths, mockk()), history, resolver)
        .tools.associateBy { it.name }
    private lateinit var root: File
    private lateinit var execution: WorkspaceExecutionContext
    private var valid = true

    @Before fun prepare() {
        root = folder.newFolder("workspace")
        val ref = WorkspaceRef.nativeLocal("local", root.absolutePath)
        execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "local", files, mockk(), null, workspaceRef = ref) {
            if (!valid) throw CancellationException("Source changed")
        }
        every { app.getString(any<Int>()) } returns "unavailable"
        every { workspaces.currentWorkspaceRef() } returns ref
        every { paths.resolveFile(home) } returns root
        every { files.resolvePath(any(), true) } answers { firstArg<String>().replace(home, root.absolutePath) }
        every { files.isDirectory(home) } returns true
        coEvery { resolver.capture(execution) } returns scope
    }

    private fun call(name: String, args: Map<String, JsonElement>, caller: AgentContext = agent) = runBlocking(execution) {
        tools.getValue(name).executeWithContext(args, caller)
    }

    @Test fun schemasRestrictMandatoryParametersAndCapabilities() {
        val required = mapOf("codeOutline" to listOf("path"), "findDefinition" to listOf("symbol"),
            "findReferences" to listOf("symbol"), "buildDiagnostics" to emptyList(), "androidCrash" to listOf("path"),
            "codeContext" to listOf("symbol"), "callHierarchy" to listOf("symbol"), "changeImpact" to listOf("symbol"),
            "findSimilarCode" to listOf("symbol"), "projectMap" to emptyList(), "gradleInsight" to emptyList(),
            "resourceTrace" to listOf("resource"), "testReport" to listOf("path"))
        assertEquals(required.keys, tools.keys)
        for ((name, tool) in tools) {
            assertEquals(setOf(ToolCapability.READ_WORKSPACE), tool.capabilities)
            assertEquals(listOf("tool_title") + required.getValue(name), tool.toModelJsonSchema()["required"])
            assertEquals(name == "buildDiagnostics", "history_id" in tool.parameters)
        }
    }

    private val versions = FileVersionRegistry()
    private val editor = EditFileTool(files, WorkspaceFileLock(), versions)
    private val reader = ReadFileTool(files, versions)

    private fun source(name: String, text: String): File {
        val path = "$home/$name"
        val file = File(root, name).apply { parentFile!!.mkdirs(); writeText(text) }
        val access = TestFileAccessProvider()
        every { paths.resolveFile(path) } returns file
        every { files.isDirectory(path) } returns false
        every { files.toDisplayPath(path) } returns path
        every { files.exists(path) } answers { file.exists() }
        every { files.fingerprint(path) } answers { access.fingerprint(file.path) }
        every { files.readBytes(path, any()) } answers { access.readBytes(file.path, secondArg()) }
        every { files.readLines(path) } answers { access.readLines(file.path) }
        every { files.writeFile(path, any(), true, any()) } answers { access.writeFile(file.path, secondArg(), true) }
        return file
    }

    private fun read(path: String) = runBlocking(execution) {
        assertTrue(reader.executeWithContext(mapOf("path" to JsonPrimitive(path)), agent) is ToolResult.Success)
    }

    private fun contextFor(path: String, name: String, line: Int): JsonObject {
        val result = call("codeContext", mapOf("path" to JsonPrimitive(path), "symbol" to JsonPrimitive(name), "line" to JsonPrimitive(line)))
        return (result as ToolResult.Success).data.jsonObject.getValue("items").jsonArray.first().jsonObject
    }

    private fun substitution(old: String, new: String, all: Boolean = false) = buildJsonObject {
        put("old_string", old)
        put("new_string", new)
        put("replace_all", all)
    }

    private fun edit(path: String, scope: Map<String, JsonElement>, vararg edits: JsonObject) = runBlocking(execution) {
        editor.executeWithContext(scope + mapOf("path" to JsonPrimitive(path), "edits" to JsonArray(edits.toList())), agent)
    }

    @Test fun editScopeIsOptionalAndKeepsTheExistingWritePolicy() {
        assertEquals(ToolPermissionPolicy.ASK, editor.permissionPolicy)
        assertEquals(setOf(ToolCapability.WRITE_WORKSPACE), editor.capabilities)
        assertEquals(listOf("tool_title", "path", "edits"), editor.toModelJsonSchema()["required"])
        assertTrue(editor.parameters.keys.containsAll(listOf("functionName", "functionLine", "expectedSha256")))
    }

    @Test fun editScopeFromContextRestrictsEvenReplaceAllToOneOverload() {
        val path = "$home/A.kt"
        val original = "fun load() { runTask() }\r\nfun load(n: Int) {\r\n    runTask(); runTask()\r\n}\r\nfun last() { runTask() }\r\n"
        val file = source("A.kt", original)
        val context = contextFor(path, "load", 2)
        val scope = context.getValue("editScope").jsonObject
        assertEquals(context["fileSha256"], scope["expectedSha256"])
        assertEquals(JsonPrimitive(4), context["endLine"])
        val change = substitution("runTask()", "start()\n    finish()", true)
        assertEquals("FUNCTION_READ_REQUIRED", (edit(path, scope, change) as ToolResult.Error).code)
        read(path)
        assertEquals("MULTIPLE_MATCHES", (edit(path, scope, substitution("runTask()", "start()")) as ToolResult.Error).code)
        assertEquals("NO_MATCH", (edit(path, scope, change, substitution("last()", "done()")) as ToolResult.Error).code)
        assertEquals(original, file.readText())
        val result = (edit(path, scope, change) as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive(2), result["replacements"])
        assertEquals(JsonPrimitive(3), result.getValue("hunks").jsonArray.single().jsonObject["start_line"])
        assertEquals(original.replace("runTask(); runTask()", "start()\r\n    finish(); start()\r\n    finish()"), file.readText())
        assertEquals("STALE_FILE", (edit(path, scope, change) as ToolResult.Error).code)
    }

    @Test fun scopeFailsClosedOnMalformedSelectionUnbalancedEditsAndStaleFiles() {
        val path = "$home/Test.java"
        val original = "class Test { void run() { /* } */ print(\"}\"); } void next() { print(1); } }"
        val file = source("Test.java", original)
        val scope = contextFor(path, "run", 1).getValue("editScope").jsonObject
        val change = substitution("print", "show")
        read(path)
        for (args in listOf(scope - "functionLine", scope - "functionName", scope - "expectedSha256",
            scope + ("functionLine" to JsonPrimitive(3)), mapOf("editScope" to scope))) {
            assertEquals("INVALID_FUNCTION_SCOPE", (edit(path, args, change) as ToolResult.Error).code)
        }
        assertEquals("INVALID_FUNCTION_SCOPE", (edit(path, scope, change, JsonObject(emptyMap())) as ToolResult.Error).code)
        assertEquals("INVALID_FUNCTION_SCOPE", (edit(path, scope, substitution("print", "} void extra() { print")) as ToolResult.Error).code)
        assertEquals("NO_MATCH", (edit(path, scope, substitution("print(1)", "changed()")) as ToolResult.Error).code)
        assertEquals(original, file.readText())
        assertTrue(edit(path, scope, change) is ToolResult.Success)
        assertEquals(original.replaceFirst("print", "show"), file.readText())
        file.appendText("\n")
        assertEquals("STALE_FILE", (edit(path, scope, change) as ToolResult.Error).code)
    }

    @Test fun ambiguousOrUnboundedDeclarationsNeverOfferAnEditScope() {
        val path = "$home/A.kt"
        for (text in listOf("fun a() { x() }; fun a(i: Int) { y() }", "fun a() = x()", "fun a() { x()")) {
            source("A.kt", text)
            assertFalse("editScope" in contextFor(path, "a", 1))
        }
    }

    @Test fun scopedEditsRejectOversizedChangesUnknownLexingAndExpiredReadEvidence() {
        val path = "$home/A.java"
        val original = "class A { void work() { call(); } }"
        val file = source("A.java", original)
        val scope = contextFor(path, "work", 1).getValue("editScope").jsonObject
        read(path)
        val limit = substitution("call()", "line\n".repeat(34_000))
        assertEquals("ANALYSIS_LIMIT", (edit(path, scope, limit) as ToolResult.Error).code)
        val escaped = substitution("call()", "\\u007d void second() \\u007b call()")
        assertEquals("INVALID_FUNCTION_SCOPE", (edit(path, scope, escaped) as ToolResult.Error).code)
        versions.beginRecovery("owner")
        val args = scope + mapOf("path" to JsonPrimitive(path), "edits" to JsonArray(listOf(substitution("call()", "newCall()"))))
        val recovered = AgentContext(null, null, home, null, sessionId = "owner", requireFreshFileRead = true)
        val denied = runBlocking(execution) { editor.executeWithContext(args, recovered) }
        assertEquals("RECOVERY_READ_REQUIRED", (denied as ToolResult.Error).code)
        assertEquals(original, file.readText())
    }

    @Test fun scopedEditsRequireCurrentExecutionAndStayUnderTheWorkspaceRoot() {
        val path = "$home/A.kt"
        val file = source("A.kt", "fun a() { x() }")
        val scope = contextFor(path, "a", 1).getValue("editScope").jsonObject
        read(path)
        val change = substitution("x()", "y()")
        val args = scope + mapOf("path" to JsonPrimitive(path), "edits" to JsonArray(listOf(change)))
        assertTrue(runBlocking { editor.execute(args) } is ToolResult.Error)
        assertTrue(runBlocking { editor.executeWithContext(args, agent) } is ToolResult.Error)
        assertEquals("INVALID_FUNCTION_SCOPE", (edit("$home/../A.kt", scope, change) as ToolResult.Error).code)
        every { files.resolvePath(path, true) } returns folder.newFile("outside.kt").path
        assertEquals("INVALID_FUNCTION_SCOPE", (edit(path, scope, change) as ToolResult.Error).code)
        valid = false
        assertThrows(CancellationException::class.java) { edit(path, scope, change) }
        assertEquals("fun a() { x() }", file.readText())
    }

    @Test fun historyRequiresBothSessionAndStableLocalScope() {
        val args = mapOf("history_id" to JsonPrimitive(id))
        fun rejected(caller: AgentContext = agent) {
            val failure = call("buildDiagnostics", args, caller) as ToolResult.Error
            assertEquals("ANALYSIS_HISTORY_UNAVAILABLE", failure.code)
        }
        val result = (call("buildDiagnostics", args) as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive("UNKNOWN"), result["taskStatus"])
        assertEquals(JsonNull, result["exitCode"])
        assertEquals(JsonPrimitive(1), result["errors"])
        rejected(agent.copy(sessionId = null))
        rejected(agent.copy(sessionId = "other"))
        val changed = scope.copy(workspaceIdentity = "different")
        coEvery { resolver.capture(execution) } returns changed
        rejected()
        coEvery { resolver.capture(execution) } returnsMany listOf(scope, changed)
        rejected()
        coEvery { resolver.capture(execution) } returns null
        rejected()
    }

    @Test fun directorySearchSortsAndPinsCandidatesAndSkipsUnreadableInputs() {
        val source = File(root, "A.kt").apply { writeText("fun load() = Unit") }
        val java = File(root, "B.java").apply { writeText("class B { void load() { load(); } }") }
        every { paths.resolveFile("$home/A.kt") } returns source
        every { paths.resolveFile("$home/B.java") } returns java
        every { paths.resolveFile("$home/Outside.kt") } returns folder.newFile("outside.kt")
        every { files.listFiles(home) } returns listOf(FileEntry("B.java", false, 0, 0), FileEntry("build", true, 0, 0),
            FileEntry("A.kt", false, 0, 0), FileEntry("Outside.kt", false, 0, 0))
        val args = mapOf("symbol" to JsonPrimitive("load"), "limit" to JsonPrimitive(1))
        val first = (call("findDefinition", args) as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive(2), first["matched"])
        assertEquals(JsonPrimitive(false), first["complete"])
        assertEquals(JsonPrimitive(1), first["skipped"])
        assertTrue(first.getValue("items").toString().contains("A.kt"))
        val next = args + mapOf("offset" to first.getValue("nextOffset"), "expectedSha256" to first.getValue("sha256"))
        assertTrue((call("findDefinition", next) as ToolResult.Success).data.toString().contains("B.java"))
        java.appendText(" ")
        assertEquals("ANALYSIS_SOURCE_CHANGED", (call("findDefinition", next) as ToolResult.Error).code)
        val references = call("findReferences", args + ("language" to JsonPrimitive("java"))) as ToolResult.Success
        assertEquals(JsonPrimitive(1), references.data.jsonObject["matched"])
        valid = false
        assertThrows(CancellationException::class.java) { call("findReferences", args) }
    }
}
