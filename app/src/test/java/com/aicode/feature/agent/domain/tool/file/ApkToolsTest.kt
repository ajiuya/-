package com.aicode.feature.agent.domain.tool.file

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress
import com.aicode.feature.apkanalysis.domain.DexCodeFixture
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.RootRead
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.aicode.feature.workspace.domain.chroot.ChrootFileTransportException
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkToolsTest {
    @get:Rule val folder = TemporaryFolder()
    private val app = mockk<Context>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val paths = mockk<WorkspacePathMapper>()
    private val tools = ApkTools(app, workspaces, WorkspaceRootRead(paths, mockk())).tools.associateBy { it.name }
    private val agent = AgentContext(null, null, "~/workspace", null)
    private val path = "~/workspace/test.apk"
    private val args = mapOf("path" to JsonPrimitive(path))
    private lateinit var file: File
    private lateinit var cache: File
    private lateinit var execution: WorkspaceExecutionContext
    private var valid = true

    @Before fun prepare() {
        val root = folder.newFolder("workspace")
        cache = folder.newFolder("cache")
        file = File(root, "test.apk")
        val ref = WorkspaceRef.nativeLocal("unit", root.absolutePath)
        execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "unit", mockk(), mockk(), null,
            workspaceRef = ref) {
            if (!valid) throw CancellationException("Source changed")
        }
        every { app.getString(any<Int>()) } returns "unavailable"
        every { app.cacheDir } returns cache
        every { workspaces.currentWorkspaceRef() } returns ref
        every { paths.resolveFile("~/workspace") } returns root
        every { paths.resolveFile(path) } returns file
    }

    @Test fun exposesDistinctReadOnlySchemasAndRequiresACapturedWorkspace() {
        val code = mapOf("dex" to "classes.dex", "className" to "demo.Home")
        val method = code + mapOf("methodIndex" to "0", "expectedSha256" to "a".repeat(64))
        val base = mapOf("basePath" to "~/workspace/old.apk")
        val required = mapOf<String, Map<String, String>>(
            "apkInfo" to emptyMap(), "apkResources" to emptyMap(), "apkDex" to emptyMap(),
            "apkDecompile" to code, "apkSmali" to code, "apkXref" to mapOf("className" to "demo.Home"),
            "apkXml" to emptyMap(), "apkResourceRef" to mapOf("resourceId" to "0x7f010000"),
            "apkDiff" to base, "apkMethodDiff" to base, "apkSizeDiff" to base,
            "apkStrings" to mapOf("query" to "welcome"), "apkFind" to mapOf("query" to "Home"),
            "apkCallGraph" to mapOf("className" to "demo.Home", "memberName" to "onCreate"),
            "apkClassTree" to mapOf("className" to "demo.Home"), "apkNative" to emptyMap(),
            "apkControlFlow" to method, "apkDataFlow" to method,
            "apkUiTrace" to emptyMap(), "apkComponentGraph" to emptyMap(), "apkDependencyGraph" to emptyMap(),
            "apkCrashTrace" to mapOf("stackTrace" to "at demo.Home.run(Home.kt:42)"),
            "apkAssetPreview" to mapOf("entry" to "res/layout/home.xml"), "apkReport" to emptyMap(),
            "apkRetrace" to emptyMap(), "apkResourceValues" to emptyMap(), "apkSdkDetect" to emptyMap(),
            "apkVerify" to emptyMap(), "apkSplit" to emptyMap(),
            "apkValueTrace" to mapOf("className" to "demo.Home", "memberName" to "run"),
            "apkAsyncTrace" to emptyMap(), "apkKotlin" to emptyMap(), "apkComposeTree" to emptyMap(),
            "apkNavigation" to emptyMap(), "apkRoomSchema" to emptyMap(), "apkApiCompat" to emptyMap(),
            "apkStartup" to emptyMap(), "apkResourceResolve" to emptyMap(),
            "apkSourceLink" to mapOf("className" to "demo.Home", "sourcePaths" to "~/workspace/Home.kt"),
            "apkNativeCrash" to mapOf("entry" to "lib/arm64-v8a/libdemo.so", "symbolsPath" to "~/workspace/libdemo.so",
                "stackTrace" to "#00 pc 00000100 libdemo.so"),
            "apkSplitView" to mapOf("splitPaths" to "~/workspace/feature.apk"),
            "apkAnrTrace" to mapOf("logPath" to "~/workspace/anr.txt"),
            "apkThreadGraph" to mapOf("logPath" to "~/workspace/threads.txt"),
            "apkLifecycle" to emptyMap(), "apkArchitecture" to emptyMap(), "apkModuleMap" to emptyMap(),
            "apkDeadCode" to emptyMap(), "apkUnusedResources" to emptyMap(), "apkDuplicate" to emptyMap(),
            "apkMemoryProfile" to mapOf("logPath" to "~/workspace/memory.txt"),
            "apkPerformanceTrace" to mapOf("logPath" to "~/workspace/profile.pftrace"),
            "apkRegressionTrace" to (mapOf("stackTrace" to "at demo.Home.run(Home.kt:42)") + base),
            "apkBundle" to emptyMap(),
        )
        assertEquals(53, tools.size)
        assertEquals(required.keys, tools.keys)
        for (tool in tools.values) {
            val options = required.getValue(tool.name)
            assertEquals(setOf(ToolCapability.READ_WORKSPACE), tool.capabilities)
            val requiredFields = if (tool.name == "apkSourceLink") listOf("sourcePaths") else options.keys
            assertEquals(listOf("tool_title", "path") + requiredFields, tool.toModelJsonSchema()["required"])
            assertEquals(tool.name in setOf("apkDex", "apkSmali", "apkControlFlow", "apkDataFlow", "apkDecompile"), "methodIndex" in tool.parameters)
            val input = when (tool.name) {
                "apkRetrace" -> mapOf("path" to JsonPrimitive("~/workspace/mapping.txt"), "className" to JsonPrimitive("a"))
                "apkBundle" -> mapOf("path" to JsonPrimitive("~/workspace/demo.aab"))
                "apkResourceValues", "apkUiTrace", "apkResourceResolve" -> args + ("query" to JsonPrimitive("string/app_name"))
                else -> args + options.mapValues { (key, value) -> when (key) {
                    "methodIndex" -> JsonPrimitive(value.toInt())
                    "sourcePaths", "splitPaths" -> JsonArray(listOf(JsonPrimitive(value)))
                    else -> JsonPrimitive(value)
                } }
            }
            val error = runBlocking { tool.executeWithContext(input, agent) } as ToolResult.Error
            assertEquals("APK_WORKSPACE_UNAVAILABLE", error.code)
        }
        every { workspaces.currentWorkspaceRef() } returns WorkspaceRef.nativeLocal("other", folder.root.absolutePath)
        val result = runBlocking(execution) { tools.getValue("apkInfo").executeWithContext(args, agent) }
        assertEquals("APK_WORKSPACE_UNAVAILABLE", (result as ToolResult.Error).code)
        verify(exactly = 0) { paths.resolveFile(any(), any()) }
    }

    @Test fun analysisSchemasExposeSectionChoicesAndOnlySupportedContinuationFields() {
        val sections = mapOf(
            "apkDecompile" to listOf("java", "related", "paired"),
            "apkDataFlow" to listOf("definitions", "uses"),
            "apkUiTrace" to listOf("all", "xml", "dex"),
            "apkComponentGraph" to listOf("all", "manifest", "navigation"),
            "apkDependencyGraph" to listOf("packages", "inheritance", "native"),
            "apkCrashTrace" to listOf("stack"),
            "apkSizeDiff" to listOf("summary", "categories", "abi", "files", "libraries"),
            "apkAssetPreview" to listOf("preview", "structure"),
            "apkReport" to listOf("html"),
        )
        for ((name, choices) in sections) {
            val fields = tools.getValue(name).parameters
            assertEquals(name, choices, fields.getValue("section").enum)
            assertEquals(name, ParameterType.STRING, fields.getValue("expectedSha256").type)
            for (key in listOf("offset", "limit")) {
                assertEquals(name, if (name == "apkReport") null else ParameterType.INTEGER, fields[key]?.type)
            }
            val resumable = name in setOf("apkUiTrace", "apkComponentGraph", "apkDependencyGraph", "apkCrashTrace")
            assertEquals(name, if (resumable) ParameterType.INTEGER else null, fields["startDex"]?.type)
            assertEquals(name, name in setOf("apkUiTrace", "apkComponentGraph", "apkDependencyGraph", "apkSizeDiff"), "query" in fields)
        }
        for (key in listOf("register", "address")) {
            assertEquals(ParameterType.INTEGER, tools.getValue("apkDataFlow").parameters.getValue(key).type)
        }
        for (key in listOf("stackTrace", "mappingPath", "expectedMappingSha256")) {
            assertEquals(ParameterType.STRING, tools.getValue("apkCrashTrace").parameters.getValue(key).type)
        }
        assertEquals(ParameterType.STRING, tools.getValue("apkUiTrace").parameters.getValue("resourceId").type)
        for (name in listOf("apkKotlin", "apkAsyncTrace", "apkComposeTree")) {
            val fields = tools.getValue(name).parameters
            for (key in listOf("mappingPath", "expectedMappingSha256", "expectedSetSha256")) {
                assertEquals(ParameterType.STRING, fields.getValue(key).type)
            }
            for (key in listOf("startDex", "dexLimit")) assertEquals(ParameterType.INTEGER, fields.getValue(key).type)
            assertEquals(name == "apkAsyncTrace", "startCandidate" in fields)
        }
        val link = tools.getValue("apkSourceLink").parameters
        assertEquals(listOf("source", "compiled"), link.getValue("section").enum)
        for (key in listOf("sourceLine", "sourceColumn")) assertEquals(ParameterType.INTEGER, link.getValue(key).type)
        assertEquals(tools.getValue("apkDiff").parameters.keys, tools.getValue("apkSizeDiff").parameters.keys)
        assertEquals(setOf("path", "section", "expectedSha256"), tools.getValue("apkReport").parameters.keys)
    }

    @Test fun rejectsResolvedTargetsOutsideTheWorkspace() {
        every { paths.resolveFile(path) } returns folder.newFile("outside.apk")
        val result = runBlocking(execution) { tools.getValue("apkDex").executeWithContext(args, agent) }
        assertEquals("APK_READ_FAILED", (result as ToolResult.Error).code)
        verify(exactly = 0) { app.packageManager }
    }

    @Test fun comparisonAlsoChecksTheBaseAgainstTheCapturedRoot() {
        file.createNewFile()
        val basePath = "~/workspace/old.apk"
        every { paths.resolveFile(basePath) } returns folder.newFile("outside.apk")
        for (name in listOf("apkDiff", "apkMethodDiff", "apkSizeDiff")) {
            val result = runBlocking(execution) {
                tools.getValue(name).executeWithContext(args + ("basePath" to JsonPrimitive(basePath)), agent)
            }
            assertEquals("APK_READ_FAILED", (result as ToolResult.Error).code)
        }
        assertTrue(cache.listFiles()!!.isEmpty())
        verify(exactly = 0) { app.packageManager }
    }

    @Test fun crashTraceChecksTheMappingAgainstTheCapturedRootBeforeReadingThePackage() {
        file.writeBytes(ByteArray(8))
        val mappingPath = "~/workspace/mapping.txt"
        every { paths.resolveFile(mappingPath) } returns folder.newFile("outside.txt")
        val input = args + mapOf(
            "stackTrace" to JsonPrimitive("at demo.PrivateFrame.run(App.kt:42)"),
            "mappingPath" to JsonPrimitive(mappingPath),
        )
        val result = runBlocking(execution) { tools.getValue("apkCrashTrace").executeWithContext(input, agent) } as ToolResult.Error
        assertEquals("APK_READ_FAILED", result.code)
        assertFalse(result.toString().contains("PrivateFrame"))
        assertFalse(result.toString().contains(mappingPath))
        assertTrue(cache.listFiles()!!.isEmpty())
        verify(exactly = 0) { app.cacheDir }
    }

    @Test fun rejectsEveryAuxiliaryInputOutsideTheCapturedRootBeforeTakingSnapshots() {
        file.writeBytes(ByteArray(8))
        for ((tool, options) in mapOf(
            "apkSourceLink" to mapOf("className" to JsonPrimitive("demo.Home"), "sourcePaths" to JsonArray(listOf(JsonPrimitive("~/workspace/Home.kt")))),
            "apkPerformanceTrace" to mapOf("logPath" to JsonPrimitive("~/workspace/demo.pftrace")),
            "apkApiCompat" to mapOf("apiPath" to JsonPrimitive("~/workspace/api-versions.xml")),
            "apkSplitView" to mapOf("splitPaths" to JsonArray(listOf(JsonPrimitive("~/workspace/part.apk")))),
            "apkNativeCrash" to mapOf("symbolsPath" to JsonPrimitive("~/workspace/demo.elf"),
                "entry" to JsonPrimitive("lib/arm64-v8a/libdemo.so"), "stackTrace" to JsonPrimitive("#00 pc 02 libdemo.so"))
        )) {
            val outside = folder.newFile(tool)
            every { paths.resolveFile(match { it != path && it != "~/workspace" }) } returns outside
            val result = runBlocking(execution) { tools.getValue(tool).executeWithContext(args + options, agent) }
            assertEquals(tool, "APK_READ_FAILED", (result as ToolResult.Error).code)
        }
        verify(exactly = 0) { app.cacheDir }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun checksEverySplitAgainstTheCapturedRoot() {
        file.writeBytes(ByteArray(8))
        val path = "~/workspace/outside.apk"
        every { paths.resolveFile(path) } returns folder.newFile("outside.apk")
        val parts = kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(path)))
        val result = runBlocking(execution) {
            tools.getValue("apkSplit").executeWithContext(args + ("splitPaths" to parts), agent)
        }
        assertEquals("APK_READ_FAILED", (result as ToolResult.Error).code)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun distinguishesChannelFailuresFromCacheFailuresWithoutExposingPaths() {
        file.createNewFile()
        val tool = tools.getValue("apkInfo")
        for ((failure, code) in listOf(
            ChrootFileTransportException(timedOut = true) to "APK_READ_TIMEOUT",
            ChrootFileTransportException(timedOut = false) to "APK_CHANNEL_CLOSED",
            java.net.SocketTimeoutException("private path") to "APK_READ_TIMEOUT",
        )) {
            every { paths.resolveFile(path) } throws failure
            val result = runBlocking(execution) { tool.executeWithContext(args, agent) } as ToolResult.Error
            assertEquals(code, result.code)
            assertFalse(result.toString().contains("private path"))
        }
        every { paths.resolveFile(path) } returns file
        every { app.cacheDir } returns file
        val result = runBlocking(execution) { tool.executeWithContext(args, agent) } as ToolResult.Error
        assertEquals("APK_CACHE_FAILED", result.code)
        assertTrue(file.isFile)
        assertTrue(cache.listFiles()!!.isEmpty())
        verify(exactly = 0) { app.packageManager }
    }

    @Test fun reusesOnlyVerifiedSlicesForTheSameWorkspaceSource() {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(DexCodeFixture.dexCode(insns = intArrayOf(0x000e), owner = "Ldemo/Screen;").bytes)
        }
        val tool = tools.getValue("apkFind")
        val options = args + mapOf("query" to JsonPrimitive("Screen"), "section" to JsonPrimitive("class"))
        fun search(source: WorkspaceExecutionContext) = runBlocking(source) {
            (tool.executeWithContext(options, agent) as ToolResult.Success).data.jsonObject
        }
        val first = search(execution)
        assertEquals(JsonPrimitive(0), first["indexHits"])
        assertEquals(1, first.getValue("items").jsonArray.size)
        assertEquals(JsonPrimitive(1), search(execution)["indexHits"])
        val other = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "new-source", mockk(), mockk(), null,
            workspaceRef = execution.workspaceRef) {}
        assertEquals(JsonPrimitive(0), search(other)["indexHits"])
        assertTrue(cache.listFiles()!!.all { it.name == "apk-index" })
        valid = false
        assertThrows(CancellationException::class.java) { search(execution) }
    }

    private fun writeResourcesApk() {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
            zip.closeEntry()
        }
    }

    @Test fun progressCoversSizeAndFinalRootCheckAndResetsOnFailureOrCancellation() {
        writeResourcesApk()
        val reader = mockk<WorkspaceRootRead>()
        val root = mockk<RootRead>()
        val tool = ApkTools(app, workspaces, reader).tools.single { it.name == "apkResources" }
        fun assertAnalyzing() {
            assertTrue(ApkAnalysisProgress.gate.isLocked)
            assertEquals(ApkAnalysisProgress.Stage.Analyzing, ApkAnalysisProgress.state.value)
        }
        every { reader.capture(WorkspacePathMapper.CONTAINER_ROOT, execution, any(), false) } answers {
            assertAnalyzing()
            root
        }
        every { root.size(path) } answers {
            assertAnalyzing()
            throw java.net.SocketTimeoutException()
        }
        val failure = runBlocking(execution) { tool.executeWithContext(args, agent) } as ToolResult.Error
        assertEquals("APK_READ_TIMEOUT", failure.code)
        assertNull(ApkAnalysisProgress.state.value)
        assertFalse(ApkAnalysisProgress.gate.isLocked)

        every { root.size(path) } returns file.length()
        every { root.openRead(path, any(), forSnapshot = true) } answers { file.inputStream() }
        every { root.checkCurrent() } answers {
            assertAnalyzing()
            throw CancellationException("Source changed")
        }
        assertThrows(CancellationException::class.java) {
            runBlocking(execution) { tool.executeWithContext(args, agent) }
        }
        verify(exactly = 1) { root.checkCurrent() }
        assertNull(ApkAnalysisProgress.state.value)
        assertFalse(ApkAnalysisProgress.gate.isLocked)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun returnsOnlyFromTheCapturedSourceAndCleansSnapshots() {
        writeResourcesApk()
        val tool = tools.getValue("apkResources")
        val result = runBlocking(execution) { tool.executeWithContext(args, agent) } as ToolResult.Success
        assertEquals(1, result.data.jsonObject.getValue("items").jsonArray.size)
        assertNull(ApkAnalysisProgress.state.value)
        assertFalse(ApkAnalysisProgress.gate.isLocked)
        assertTrue(cache.listFiles()!!.isEmpty())
        every { app.cacheDir } answers { valid = false; cache }
        assertThrows(CancellationException::class.java) {
            runBlocking(execution) { tool.executeWithContext(args, agent) }
        }
        assertTrue(cache.listFiles()!!.isEmpty())
        assertTrue(file.isFile)
    }
}
