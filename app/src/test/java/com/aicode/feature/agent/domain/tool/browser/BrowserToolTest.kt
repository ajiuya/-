package com.aicode.feature.agent.domain.tool.browser

import android.content.Context
import android.util.Base64
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.R
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.testutil.TestFileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class BrowserToolTest {

    private lateinit var browserManager: BrowserManager
    private lateinit var tool: BrowserTool
    private val globalFiles = mockk<FileAccessProvider>()
    private val token = mockk<BrowserWorkspaceToken>()
    private val agentContext = AgentContext(null, null, "/work", null, browserWorkspaceToken = token)

    private val args = mapOf(
        "action" to JsonPrimitive("evaluate"),
        "script" to JsonPrimitive("1 + 1")
    )

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        browserManager = mockk()
        every { browserManager.bindWorkspace(token) } returns token
        coEvery { browserManager.withAutomation<ToolResult>(any(), any()) } coAnswers {
            secondArg<suspend () -> ToolResult>().invoke()
        }
        val context: Context = mockk()
        every { context.getString(R.string.tool_browser_workspace_changed) } returns "Workspace changed"
        tool = BrowserTool(browserManager, globalFiles, context)
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun contextFreeOrMissingTokenCallsCannotCaptureFreshAuthority() = runTest {
        val stale = ToolResult.Error("Workspace changed", "BROWSER_WORKSPACE_CHANGED")
        assertEquals(stale, tool.execute(args))
        assertEquals(stale, tool.executeWithContext(args, AgentContext(null, null, "/work", null)))
        coVerify(exactly = 0) { browserManager.withAutomation<ToolResult>(any(), any()) }
    }

    @Test
    fun screenshotRejectsStaleBoundExecutionAfterOneWriteWithoutReplay() = runTest {
        val temporary = TemporaryFolder().apply { create() }
        try {
            val target = File(temporary.root, "capture.jpg")
            val state = BrowserWorkspaceState()
            val ref = WorkspaceRef.nativeLocal("local", temporary.root.absolutePath)
            state.activate(ref, Any())
            val oldFiles = mockk<FileAccessProvider>()
            val newFiles = mockk<FileAccessProvider>()
            val currentFiles = AtomicReference(oldFiles)
            fun execution(files: FileAccessProvider) = WorkspaceExecutionContext(
                ExecutionMode.LOCAL_PROOT, "local", files, null, null, workspaceRef = ref
            ) {
                if (currentFiles.get() !== files) throw CancellationException("Execution replaced")
            }
            val bound = requireNotNull(state.bind(execution(oldFiles)))
            val replacement = execution(newFiles)
            every { browserManager.bindWorkspace(bound) } answers { state.bind(bound, requireNotNull(bound.execution)) }
            every { browserManager.requireWorkspace(any()) } answers { state.requireCurrent(firstArg()) }
            val tabId = "tab-1"
            val bytes = byteArrayOf(1, 2, 3)
            coEvery { browserManager.screenshot(tabId) } returns AgentImage("image/jpeg", "AQID")
            every { oldFiles.writeBytes(target.path, any(), true) } answers {
                TestFileAccessProvider().writeBytes(firstArg(), secondArg(), thirdArg())
                currentFiles.set(newFiles)
            }

            mockkStatic(Base64::class)
            val result = try {
                every { Base64.decode(any<String>(), Base64.DEFAULT) } answers {
                    java.util.Base64.getDecoder().decode(firstArg<String>())
                }
                tool.executeWithContext(
                    mapOf("action" to JsonPrimitive("screenshot"), "tabId" to JsonPrimitive(tabId), "path" to JsonPrimitive(target.path)),
                    agentContext.copy(projectRoot = temporary.root.absolutePath, browserWorkspaceToken = bound)
                )
            } finally {
                unmockkStatic(Base64::class)
            }

            assertEquals(ToolResult.Error("Workspace changed", "BROWSER_WORKSPACE_CHANGED"), result)
            assertArrayEquals(bytes, target.readBytes())
            coVerify(exactly = 1) { browserManager.screenshot(any()) }
            verify(exactly = 1) { oldFiles.writeBytes(any(), any(), any()) }
            verify(exactly = 0) { newFiles.writeBytes(any(), any(), any()) }
            verify(exactly = 0) { globalFiles.writeBytes(any(), any(), any()) }
            coVerify(exactly = 0) { browserManager.getViewportInfo(any()) }
            assertTrue(state.isCurrent(requireNotNull(state.bind(replacement))))
        } finally {
            temporary.delete()
        }
    }

    @Test
    fun modelSchemaDecoratesBrowserOverrideWithoutLosingActionsOrParameters() {
        val original = tool.toJsonSchema()
        val model = tool.toModelJsonSchema()
        val originalProperties = original["properties"] as Map<*, *>
        val properties = model["properties"] as Map<*, *>

        assertEquals(listOf("tool_title") + originalProperties.keys, properties.keys.toList())
        assertEquals(listOf("tool_title", "action"), model["required"])
        assertSame(originalProperties["action"], properties["action"])
        assertEquals(originalProperties, properties - "tool_title")
        assertEquals(listOf("action"), original["required"])
    }

    @Test
    fun execute_timeout_returnsTimeout() = runTest {
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } coAnswers {
            withTimeout(1L) { awaitCancellation() }
        }

        val result = tool.executeWithContext(args, agentContext)

        assertEquals(ToolResult.Error("操作超时：evaluate", "TIMEOUT"), result)
    }

    @Test
    fun execute_cancellation_rethrowsSameException() = runTest {
        val cancellation = CancellationException("Cancelled")
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } throws cancellation

        try {
            tool.executeWithContext(args, agentContext)
            fail("CancellationException should propagate")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
    }

    @Test
    fun execute_illegalState_returnsBrowserNotReady() = runTest {
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } throws
            IllegalStateException("Browser not initialized")

        val result = tool.executeWithContext(args, agentContext)

        assertEquals(ToolResult.Error("Browser not initialized", "BROWSER_NOT_READY"), result)
    }

    @Test
    fun execute_illegalArgument_returnsInvalidArgument() = runTest {
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } throws
            IllegalArgumentException("Invalid script")

        val result = tool.executeWithContext(args, agentContext)

        assertEquals(ToolResult.Error("Invalid script", "INVALID_ARGUMENT"), result)
    }

    @Test
    fun executeRendererFailureHasADistinctErrorCode() = runTest {
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } throws
            BrowserRenderProcessGoneException("synthetic renderer exit")

        assertEquals(
            ToolResult.Error("synthetic renderer exit", "BROWSER_RENDER_PROCESS_GONE"),
            tool.executeWithContext(args, agentContext)
        )
        coVerify(exactly = 1) { browserManager.withAutomation<ToolResult>(any(), any()) }
    }

    @Test
    fun actionValidationRunsInsideAutomationButMissingActionDoesNotAcquireIt() = runTest {
        assertEquals(ToolResult.Error("缺少必需参数：action", "MISSING_ACTION"), tool.executeWithContext(emptyMap(), agentContext))
        coVerify(exactly = 0) { browserManager.withAutomation<ToolResult>(any(), any()) }
        assertEquals(
            ToolResult.Error("click 缺少必需参数：selector", "MISSING_SELECTOR"),
            tool.executeWithContext(mapOf("action" to JsonPrimitive("click")), agentContext)
        )
        coVerify(exactly = 1) { browserManager.withAutomation<ToolResult>(any(), any()) }
    }

    @Test
    fun execute_exception_returnsBrowserError() = runTest {
        coEvery { browserManager.evaluateJavaScript("1 + 1", null) } throws
            Exception("Script failed")

        val result = tool.executeWithContext(args, agentContext)

        assertEquals(ToolResult.Error("操作失败：Script failed", "BROWSER_ERROR"), result)
    }
}
