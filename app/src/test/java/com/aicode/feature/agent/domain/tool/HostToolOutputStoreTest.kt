package com.aicode.feature.agent.domain.tool

import android.content.Context
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HostToolOutputStoreTest {
    private val installer = mockk<ContainerInstaller>()
    private val files = mockk<FileAccessProvider>()
    private val home = mockk<PathHomeResolver>()
    private val context = mockk<Context>()
    private val store = ToolOutputStore(installer, files, home, context)

    @Test
    fun hostRootAndShizukuLargeTextNeverUsesTheWorkspaceStorageBackend() {
        for (name in listOf("Root", "Shizuku")) {
            val original = ToolResult.Success(JsonPrimitive("private-host-output".repeat(4_000)))
            assertSame(original, store.process(name, "call", original))
        }
        verify(exactly = 0) { installer.aicodeDir }
        confirmVerified(installer, files, home, context)
    }

    @Test
    fun hostStructuredPartialAndErrorResultsNeverArchiveToAnSshWorkspace() {
        for (name in listOf("Root", "Shizuku")) {
            val payload = buildJsonObject { put("output", "private-host-output".repeat(4_000)) }
            val results = listOf(
                ToolResult.Success(payload),
                ToolResult.Partial(payload, "partial"),
                ToolResult.Error("private-host-output".repeat(4_000), "HOST_FAILED")
            )
            for (original in results) assertSame(original, store.process(name, "call", original))
        }
        confirmVerified(installer, files, home, context)
    }

    @Test
    fun deviceResultsAndTextNeverUseTheSshOutputDirectory() {
        every { home.aicodeRoot() } returns "/home/ssh-user/.aicode"
        val text = "private-host-output".repeat(4_000)
        for (name in DeviceToolsCatalog.names) {
            val payload = buildJsonObject { put("output", text); put("dispatched", false); put("targetVisible", JsonNull) }
            val partial = store.process(name, "call", ToolResult.Partial(payload, "partial")) as ToolResult.Partial
            assertEquals(JsonPrimitive(false), partial.data.jsonObject["dispatched"])
            assertEquals(JsonNull, partial.data.jsonObject["targetVisible"])
            assertEquals(JsonPrimitive(true), partial.data.jsonObject["output_truncated"])
            assertNull(partial.data.jsonObject["output_path"])
            assertTrue(partial.toTransportString().length < 40_000)
            val bounded = store.boundText(name, "call", text)
            assertTrue(bounded.truncated)
            assertNull(bounded.outputPath)
            assertTrue(bounded.preview.length < 40_000)
        }
        verify(exactly = 0) { files.writeFile(any(), any(), any(), any()) }
        confirmVerified(installer, files, home, context)
    }

    @Test
    fun oversizedUiTestRetainsFailedStepActionsAndScreenshotIdsWithoutBase64() {
        every { home.aicodeRoot() } returns "/home/ssh-user/.aicode"
        val observation = buildJsonObject {
            put("id", "obs-7"); put("truncated", false)
            put("nodes", JsonArray(List(300) { buildJsonObject { put("id", "node-$it"); put("text", "x".repeat(200)) } }))
        }
        val action = buildJsonObject { put("observation", observation); put("dispatched", true); put("accepted", true); put("targetVisible", true) }
        val outcome = (store.process("deviceAction", "action", ToolResult.Success(action)) as ToolResult.Success).data.jsonObject
        assertEquals(JsonPrimitive(true), outcome["dispatched"])
        assertEquals(JsonPrimitive(true), outcome["targetVisible"])
        val tree = outcome.getValue("observation").jsonObject
        assertEquals(JsonPrimitive("obs-7"), tree["id"])
        assertEquals(JsonPrimitive(true), tree["truncated"])
        assertTrue(tree.getValue("nodes").jsonArray.size in 1..299)
        val data = buildJsonObject {
            put("steps", JsonArray(listOf(
                buildJsonObject { put("step", 1); put("result", action) },
                buildJsonObject { put("step", 2); put("result", buildJsonObject { put("screenshotId", "shot-7") }) },
                buildJsonObject { put("step", 3); put("state", "failed"); put("code", "DEVICE_ASSERTION_FAILED") },
            )))
            put("passed", false); put("completedSteps", 2); put("totalSteps", 3)
        }
        val image = AgentImage("image/png", "BASE64".repeat(10_000))
        val result = store.process("deviceUiTest", "test", ToolResult.Success(data, listOf(image))) as ToolResult.Success
        val summary = result.data.jsonObject
        assertTrue(result.toTransportString().length < 40_000)
        assertFalse(result.toTransportString().contains("BASE64"))
        assertEquals(JsonPrimitive(false), summary["passed"])
        assertEquals(JsonPrimitive(2), summary["completedSteps"])
        assertEquals(JsonPrimitive(3), summary["totalSteps"])
        val steps = summary.getValue("steps").jsonArray
        assertEquals(JsonPrimitive(true), steps[0].jsonObject.getValue("result").jsonObject["dispatched"])
        assertEquals(JsonPrimitive(true), steps[0].jsonObject.getValue("result").jsonObject["accepted"])
        assertEquals(JsonPrimitive("shot-7"), steps[1].jsonObject.getValue("result").jsonObject["screenshotId"])
        assertEquals(JsonPrimitive("DEVICE_ASSERTION_FAILED"), steps[2].jsonObject["code"])
        assertNull(summary["output_path"])
        verify(exactly = 0) { files.writeFile(any(), any(), any(), any()) }
        confirmVerified(installer, files, home, context)
    }

    @Test
    fun oversizedActionSummaryNeverInfersAcceptanceFromDispatch() {
        for (accepted in listOf(JsonPrimitive(true), JsonPrimitive(false), JsonNull)) {
            val data = buildJsonObject {
                repeat(50) { put("field$it", "x".repeat(900)) }
                put("dispatched", true); put("accepted", accepted); put("targetVisible", false)
            }
            val result = store.process("deviceAction", "call", ToolResult.Success(data)) as ToolResult.Success
            assertEquals(JsonPrimitive(true), result.data.jsonObject["dispatched"])
            assertEquals(accepted, result.data.jsonObject["accepted"])
            assertEquals(JsonPrimitive(false), result.data.jsonObject["targetVisible"])
            assertEquals(JsonPrimitive(false), result.data.jsonObject["absenceIsEvidence"])
            assertTrue(result.toTransportString().length < 40_000)
        }
        confirmVerified(installer, files, home, context)
    }

    @Test
    fun ordinarySmallWorkspaceToolResultsRemainInline() {
        val text = JsonPrimitive("workspace output")
        val result = store.process("Bash", "call", ToolResult.Success(text)) as ToolResult.Success
        assertSame(text, result.data)
        confirmVerified(installer, files, home, context)
    }
}
