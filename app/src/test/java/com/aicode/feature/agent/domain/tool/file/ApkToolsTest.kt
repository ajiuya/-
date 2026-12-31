package com.aicode.feature.agent.domain.tool.file

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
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
        val required = mapOf<String, Map<String, String>>(
            "apkInfo" to emptyMap(), "apkResources" to emptyMap(), "apkDex" to emptyMap(),
            "apkDecompile" to code, "apkSmali" to code, "apkXref" to mapOf("className" to "demo.Home"),
            "apkXml" to emptyMap(), "apkResourceRef" to mapOf("resourceId" to "0x7f010000"),
            "apkDiff" to mapOf("basePath" to "~/workspace/old.apk"),
            "apkMethodDiff" to mapOf("basePath" to "~/workspace/old.apk"),
        )
        assertEquals(required.keys, tools.keys)
        for (tool in tools.values) {
            val options = required.getValue(tool.name)
            assertEquals(setOf(ToolCapability.READ_WORKSPACE), tool.capabilities)
            assertEquals(listOf("tool_title", "path") + options.keys, tool.toModelJsonSchema()["required"])
            assertEquals(tool.name == "apkDex" || tool.name == "apkSmali", "methodIndex" in tool.parameters)
            val input = args + options.mapValues { JsonPrimitive(it.value) }
            val error = runBlocking { tool.executeWithContext(input, agent) } as ToolResult.Error
            assertEquals("APK_WORKSPACE_UNAVAILABLE", error.code)
        }
        every { workspaces.currentWorkspaceRef() } returns WorkspaceRef.nativeLocal("other", folder.root.absolutePath)
        val result = runBlocking(execution) { tools.getValue("apkInfo").executeWithContext(args, agent) }
        assertEquals("APK_WORKSPACE_UNAVAILABLE", (result as ToolResult.Error).code)
        verify(exactly = 0) { paths.resolveFile(any(), any()) }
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
        for (name in listOf("apkDiff", "apkMethodDiff")) {
            val result = runBlocking(execution) {
                tools.getValue(name).executeWithContext(args + ("basePath" to JsonPrimitive(basePath)), agent)
            }
            assertEquals("APK_READ_FAILED", (result as ToolResult.Error).code)
        }
        assertTrue(cache.listFiles()!!.isEmpty())
        verify(exactly = 0) { app.packageManager }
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

    @Test fun returnsOnlyFromTheCapturedSourceAndCleansSnapshots() {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
            zip.closeEntry()
        }
        val tool = tools.getValue("apkResources")
        val result = runBlocking(execution) { tool.executeWithContext(args, agent) } as ToolResult.Success
        assertEquals(1, result.data.jsonObject.getValue("items").jsonArray.size)
        assertTrue(cache.listFiles()!!.isEmpty())
        every { app.cacheDir } answers { valid = false; cache }
        assertThrows(CancellationException::class.java) {
            runBlocking(execution) { tool.executeWithContext(args, agent) }
        }
        assertTrue(cache.listFiles()!!.isEmpty())
        assertTrue(file.isFile)
    }
}
