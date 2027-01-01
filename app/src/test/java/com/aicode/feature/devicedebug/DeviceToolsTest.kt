package com.aicode.feature.devicedebug

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.devicedebug.domain.DeviceActionOutcome
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.devicedebug.domain.DeviceCapturedImage
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceHostRunner
import com.aicode.feature.devicedebug.domain.DeviceInstallManager
import com.aicode.feature.devicedebug.domain.DeviceNode
import com.aicode.feature.devicedebug.domain.DeviceObservation
import com.aicode.feature.devicedebug.domain.DevicePackages
import com.aicode.feature.devicedebug.domain.DeviceRect
import com.aicode.feature.devicedebug.domain.DeviceSessionManager
import com.aicode.feature.devicedebug.domain.DeviceTarget
import com.aicode.feature.devicedebug.domain.DeviceTools
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceToolsTest {
    private val app = mockk<Context>()
    private val pm = mockk<PackageManager>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val packages = mockk<DevicePackages>()
    private val bridge = mockk<DeviceUiBridge>()
    private val approvals = mockk<DeviceApproval>()
    private val shizuku = mockk<ShizukuManager>()
    private val installs = mockk<DeviceInstallManager>()
    private val host = mockk<DeviceHostRunner>()
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val target = DeviceTarget("com.example.debug", 12001, 42, setOf("signer-a"))
    private val ref = WorkspaceRef.nativeLocal("profile", "/work/project")
    private val selected = MutableStateFlow(WorkspaceRepository.Selection(Workspace("project", "/work/project", ref = ref)))
    private val context = AgentContext(null, null, "/work/project", null, sessionId = "owner")
    private var sourceCurrent = true
    private var generation = 2L
    private lateinit var sessions: DeviceSessionManager
    private lateinit var tools: Map<String, AgentTool>
    private lateinit var execution: WorkspaceExecutionContext
    private val node = DeviceNode("node-1", emptyList(), "com.example.debug:id/save", "Fixture", null,
        "android.widget.Button", DeviceRect(0, 0, 20, 20), true, false, false, true, null, false)
    private val observation = DeviceObservation("observation-1", target.packageName, 10, 3, 100, listOf(node), false)

    @Before
    fun setUp() {
        every { app.getString(any<Int>()) } returns "Device error"
        every { app.getString(any<Int>(), *anyVararg()) } returns "Device error or review"
        every { app.packageManager } returns pm
        every { workspaces.selection } returns selected
        every { workspaces.currentWorkspaceRef() } answers { selected.value.workspace?.ref }
        every { packages.target(target.packageName) } returns target
        every { bridge.connected } returns true
        every { bridge.generation } answers { generation }
        every { bridge.activate(target, any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            ++generation
        }
        every { bridge.clear() } returns Unit
        every { shizuku.identity } returns MutableStateFlow<ShizukuIdentity?>(null)
        every { shizuku.identityGeneration } returns 0L
        every { shizuku.refreshState() } returns Unit
        coEvery { approvals.confirm(any(), any(), any(), any(), any()) } answers {
            arg<() -> Unit>(4).invoke()
            PermissionChoice.ONCE
        }
        coEvery { policy.evaluate(any(), any(), any(), any(), any()) } returns EvalResult(Verdict.ALLOW)
        coEvery { bridge.observe(any(), any()) } returns observation
        coEvery { bridge.capture(any(), any()) } answers { DeviceCapturedImage(byteArrayOf(1, 2, 3), 1, 1, 0, 10, generation, 100) }
        execution = execution()
        sessions = DeviceSessionManager(app, workspaces, packages, bridge, approvals, shizuku)
        val registered = DeviceTools(app, sessions, packages, bridge, installs, host, policy).tools
        tools = registered.associateBy { it.name }
        assertEquals(registered.size, tools.size)
    }

    @After
    fun tearDown() {
        sessions.stopAll()
    }

    @Test
    fun registeredToolsAreExactlyTheFourteenCatalogNamesWithNarrowCapabilities() {
        assertEquals(14, tools.size)
        assertEquals(DeviceToolsCatalog.names, tools.keys)
        tools.values.forEach { tool ->
            assertTrue(tool.description.isNotBlank())
            assertEquals(
                when (tool.name) {
                    in DeviceToolsCatalog.hostCommands -> setOf(ToolCapability.EXECUTE_COMMANDS)
                    "deviceInstall" -> setOf(ToolCapability.READ_WORKSPACE, ToolCapability.USER_INTERACTION)
                    else -> setOf(ToolCapability.USER_INTERACTION)
                },
                tool.capabilities,
            )
        }
    }

    @Test
    fun contextFreeExecuteAlwaysRejectsWithoutReadingOrDispatching() = runTest {
        tools.values.forEach { tool -> assertError("DEVICE_CONTEXT_REQUIRED", tool.execute(validArgs(tool.name))) }
        noDeviceOperations()
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any(), any()) }
    }

    @Test
    fun executeWithAgentContextStillRequiresACapturedWorkspaceExecution() = runTest {
        tools.values.forEach { tool ->
            assertError("DEVICE_CONTEXT_REQUIRED", tool.executeWithContext(validArgs(tool.name), context))
        }
        noDeviceOperations()
    }

    @Test
    fun missingRequiredArgumentsAndUnknownTopLevelFieldsAreRejected() = runTest {
        tools.values.forEach { tool ->
            tool.parameters.filterValues { it.required }.keys.forEach { key ->
                assertError("INVALID_ARGUMENTS", call(tool.name, validArgs(tool.name) - key))
            }
            listOf("command", "script", "intent", "systemIntent", "component", "unexpected").forEach { key ->
                assertError("INVALID_ARGUMENTS", call(tool.name, validArgs(tool.name) + (key to JsonPrimitive("untrusted"))))
            }
        }
        noDeviceOperations()
    }

    @Test
    fun missingSessionAndExplicitPolicyDenialPreventAnyDeviceOperation() = runTest {
        assertError("DEVICE_SESSION_REQUIRED", call("deviceScreenshot", agent = context.copy(sessionId = null)))
        coEvery { policy.evaluate(any(), any(), any(), any(), any()) } returns EvalResult(Verdict.DENY)
        tools.keys.forEach { name -> assertError("SYSTEM_DENIED", call(name)) }
        noDeviceOperations()
        coVerify(exactly = 0) { approvals.confirm(any(), any(), any(), any(), any()) }
    }

    @Test
    fun pluginWorkspaceCannotCollectLaunchOrPrepareAnInstall() = runTest {
        val plugin = WorkspaceRef.plugin("sample.plugin", "cloud", "project")
        val backend = mockk<ExecutionBackend>()
        every { backend.instanceId } returns plugin.backendInstanceId
        val pluginExecution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "plugin", mockk(), null, null,
            workspaceRef = plugin, executionBackend = backend, checkSource = {})
        tools.keys.forEach { name ->
            assertTrue(name, runCatching { call(name, source = pluginExecution) }.exceptionOrNull() is ExecutionSourceChangedException)
        }
        noDeviceOperations()
        coVerify(exactly = 0) { installs.prepare(any(), any(), any(), any()) }
    }

    @Test
    fun revokedOrMismatchedSourceCannotCollectOrLaunch() = runTest {
        sessions.bind(target.packageName, context, execution)
        val wrongRef = execution(ref = WorkspaceRef.nativeLocal("another-profile", "/work/project"))
        tools.keys.forEach { name ->
            assertTrue(name, runCatching { call(name, source = wrongRef) }.exceptionOrNull() is ExecutionSourceChangedException)
        }
        sourceCurrent = false
        tools.keys.forEach { name ->
            assertTrue(name, runCatching { call(name) }.exceptionOrNull() is ExecutionSourceChangedException)
        }
        noDeviceOperations()
    }

    @Test
    fun wrongOwnerCannotUseAnExistingLeaseToCollectOrLaunch() = runTest {
        sessions.bind(target.packageName, context, execution)
        val protected = tools.keys - setOf("deviceSession", "deviceInfo", "deviceApps", "deviceInstall")
        protected.forEach { name ->
            assertError("DEVICE_SESSION_REQUIRED", call(name, agent = context.copy(sessionId = "another-owner")))
        }
        noDeviceOperations()
    }

    @Test
    fun differentDelegationSourceCannotUseALeaseFromTheSameWorkspaceAndOwner() = runTest {
        sessions.bind(target.packageName, context, execution)
        assertError("DEVICE_SESSION_EXPIRED", call("deviceScreenshot", source = execution(identity = "delegation-b")))
        assertError("DEVICE_SESSION_REQUIRED", call("deviceLaunch"))
        noDeviceOperations()
    }

    @Test
    fun actionArgumentsRejectUnrelatedTextSystemActionsAndWrongConditionalTypes() = runTest {
        sessions.bind(target.packageName, context, execution)
        val base = validArgs("deviceAction")
        val invalid = listOf(
            base - "nodeId",
            base + ("action" to JsonPrimitive("setText")),
            base + ("text" to JsonPrimitive("text on click is forbidden")),
            base + ("action" to JsonPrimitive("back")),
            base + ("action" to JsonPrimitive("home")),
            base + ("action" to JsonPrimitive("shell")),
            base + ("action" to JsonPrimitive("systemIntent")),
            base + ("observationId" to JsonPrimitive(12)),
            base + ("nodeId" to JsonPrimitive(true)),
            base + ("action" to JsonPrimitive("setText")) + ("text" to JsonNull),
        )
        invalid.forEach { args -> assertError("INVALID_ARGUMENTS", call("deviceAction", args)) }
        coVerify(exactly = 0) { bridge.perform(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun backOmitsTheNodeAndSetTextPassesOnlyExplicitSyntheticText() = runTest {
        sessions.bind(target.packageName, context, execution)
        coEvery { bridge.perform(any(), any(), any(), any(), any(), any()) } returns DeviceActionOutcome(true, true, observation, accepted = true)
        assertTrue(call("deviceAction", validArgs("deviceAction") - "nodeId" + ("action" to JsonPrimitive("back"))) is ToolResult.Success)
        assertTrue(call("deviceAction", validArgs("deviceAction") + ("action" to JsonPrimitive("setText")) +
            ("text" to JsonPrimitive("synthetic test input"))) is ToolResult.Success)
        coVerify(exactly = 1) { bridge.perform(target, "observation-1", null, "back", null, any()) }
        coVerify(exactly = 1) { bridge.perform(target, "observation-1", "node-1", "setText", "synthetic test input", any()) }
    }

    @Test
    fun sessionAndInstallActionsRejectFieldsForAnotherAction() = runTest {
        sessions.bind(target.packageName, context, execution)
        listOf("status", "stop").forEach { action ->
            assertError("INVALID_ARGUMENTS", call("deviceSession", mapOf("action" to JsonPrimitive(action), "packageName" to JsonPrimitive(target.packageName))))
        }
        listOf("status", "install").forEach { action ->
            assertError("INVALID_ARGUMENTS", call("deviceInstall", mapOf("action" to JsonPrimitive(action), "path" to JsonPrimitive("~/workspace/app.apk"), "installId" to JsonPrimitive("id"))))
            assertError("INVALID_ARGUMENTS", call("deviceInstall", mapOf("action" to JsonPrimitive(action))))
        }
        assertError("INVALID_ARGUMENTS", call("deviceInstall", mapOf("action" to JsonPrimitive("prepare"), "path" to JsonPrimitive("~/workspace/app.apk"), "installId" to JsonPrimitive("id"))))
        assertError("INVALID_ARGUMENTS", call("deviceSession", mapOf("action" to JsonPrimitive("bind"))))
        coVerify(exactly = 0) { installs.prepare(any(), any(), any(), any()) }
        coVerify(exactly = 0) { installs.install(any(), any(), any(), any()) }
        verify(exactly = 0) { installs.status(any(), any(), any()) }
    }

    @Test
    fun waitsUseTypedConditionsTimeoutsAndOnlyTheBoundTargetsResourceIds() = runTest {
        sessions.bind(target.packageName, context, execution)
        val base = validArgs("deviceWait")
        listOf<JsonElement>(JsonPrimitive(true), JsonPrimitive(1), JsonNull, JsonPrimitive("visible")).forEach { value ->
            assertError("INVALID_ARGUMENTS", call("deviceWait", base + ("condition" to value)))
        }
        listOf<JsonElement>(JsonPrimitive("100"), JsonPrimitive(99), JsonPrimitive(30001), JsonPrimitive(100.5), JsonNull).forEach { value ->
            assertError("INVALID_ARGUMENTS", call("deviceWait", base + ("timeoutMs" to value)))
        }
        assertError("INVALID_ARGUMENTS", call("deviceWait", base + ("resourceId" to JsonPrimitive("com.android.settings:id/save"))))
        assertTrue(call("deviceWait", base + ("condition" to JsonPrimitive("enabled")) + ("timeoutMs" to JsonPrimitive(100))) is ToolResult.Success)
    }

    @Test
    fun uiTestRejectsTooManyStepsAndExcessiveWaitBudgetBeforeObserving() = runTest {
        sessions.bind(target.packageName, context, execution)
        assertError("INVALID_ARGUMENTS", call("deviceUiTest", mapOf("steps" to JsonArray(List(21) { step("observe") }))))
        val wait = step("wait", "resourceId" to JsonPrimitive(node.resourceId), "timeoutMs" to JsonPrimitive(30000))
        assertError("DEVICE_TEST_BUDGET", call("deviceUiTest", mapOf("steps" to JsonArray(listOf(wait, wait, wait)))))
        coVerify(exactly = 0) { bridge.observe(any(), any()) }
        coVerify(exactly = 0) { bridge.perform(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun uiTestStopsAtTheFirstFailedAssertionAndDoesNotTakeLaterScreenshots() = runTest {
        sessions.bind(target.packageName, context, execution)
        val result = call("deviceUiTest", mapOf("steps" to JsonArray(listOf(
            step("observe"), step("assert", "resourceId" to JsonPrimitive("com.example.debug:id/missing")), step("screenshot"),
        )))) as ToolResult.Success
        val data = result.data as JsonObject
        assertEquals(JsonPrimitive(false), data["passed"])
        assertEquals(JsonPrimitive(1), data["completedSteps"])
        assertEquals(JsonPrimitive(3), data["totalSteps"])
        val evidence = data["steps"] as JsonArray
        assertEquals(2, evidence.size)
        assertEquals(JsonPrimitive("DEVICE_ASSERTION_FAILED"), (evidence.last() as JsonObject)["code"])
        assertTrue(result.images.isEmpty())
        coVerify(exactly = 0) { bridge.capture(any(), any()) }
    }

    @Test
    fun uiTestDoesNotRetryAnUnconfirmedSideEffectOrReportItAsPassing() = runTest {
        sessions.bind(target.packageName, context, execution)
        coEvery { bridge.perform(any(), any(), any(), any(), any(), any()) } returns DeviceActionOutcome(false, false)
        val result = call("deviceUiTest", mapOf("steps" to JsonArray(listOf(
            step("observe"), step("click", "resourceId" to JsonPrimitive(node.resourceId)), step("screenshot"),
        )))) as ToolResult.Success
        val data = result.data as JsonObject
        assertEquals(JsonPrimitive(false), data["passed"])
        assertEquals(JsonPrimitive(1), data["completedSteps"])
        assertEquals(JsonPrimitive("DEVICE_ACTION_RESULT_UNCONFIRMED"), ((data["steps"] as JsonArray).last() as JsonObject)["code"])
        coVerify(exactly = 1) { bridge.perform(target, observation.id, node.id, "click", null, any()) }
        coVerify(exactly = 0) { bridge.capture(any(), any()) }
    }

    @Test
    fun captureWhoseSourceChangesBeforeReturnCannotPublishAnImageOrScreenshotId() = runTest {
        val lease = sessions.bind(target.packageName, context, execution)
        coEvery { bridge.capture(any(), any()) } answers {
            sourceCurrent = false
            DeviceCapturedImage(byteArrayOf(1), 1, 1, 0, 10, generation, 100)
        }
        assertTrue(runCatching { call("deviceScreenshot") }.exceptionOrNull() is ExecutionSourceChangedException)
        assertTrue(lease.screenshots.isEmpty())
    }

    @Test
    fun uiObservationWhoseSourceChangesBeforeReturnIsNotExposedAsSuccess() = runTest {
        sessions.bind(target.packageName, context, execution)
        coEvery { bridge.observe(any(), any()) } answers { sourceCurrent = false; observation }
        assertTrue(runCatching { call("deviceUiTree") }.exceptionOrNull() is ExecutionSourceChangedException)
    }

    @Test
    fun launcherComponentOutsideTheBoundPackageIsNeverStarted() = runTest {
        sessions.bind(target.packageName, context, execution)
        every { pm.getLaunchIntentForPackage(target.packageName) } returns Intent().setComponent(ComponentName("com.android.settings", "Settings"))
        assertError("DEVICE_LAUNCHER_UNAVAILABLE", call("deviceLaunch"))
        verify(exactly = 0) { app.startActivity(any()) }
    }

    @Test
    fun visualDiffCannotUseUnknownOrExternalScreenshotIds() = runTest {
        sessions.bind(target.packageName, context, execution)
        assertError("DEVICE_SCREENSHOT_UNKNOWN", call("deviceVisualDiff"))
        coVerify(exactly = 0) { bridge.capture(any(), any()) }
    }

    @Test
    fun entrySourceRevocationOnlyClearsTheMatchingOwnerAndSourceLease() = runTest {
        val lease = sessions.bind(target.packageName, context, execution)
        val id = sessions.screenshot(lease, DeviceCapturedImage(byteArrayOf(1), 1, 1, 0, 10, generation, 100))
        sourceCurrent = false
        assertTrue(runCatching { call("deviceScreenshot", agent = context.copy(sessionId = "other-owner")) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertEquals(target.packageName, sessions.activePackage.value)
        assertTrue(lease.screenshots.containsKey(id))
        assertTrue(runCatching { call("deviceScreenshot", source = execution(identity = "other-delegation")) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertTrue(lease.screenshots.containsKey(id))
        assertTrue(runCatching { call("deviceScreenshot") }.exceptionOrNull() is ExecutionSourceChangedException)
        assertEquals(null, sessions.activePackage.value)
        assertTrue(lease.screenshots.isEmpty())
        noDeviceOperations()
    }

    @Test
    fun observeScreenshotClickUsesTheNewObservationAndNodeIds() = runTest {
        sessions.bind(target.packageName, context, execution)
        val refreshedNode = node.copy(id = "node-after-capture")
        val refreshed = observation.copy(id = "observation-after-capture", nodes = listOf(refreshedNode))
        coEvery { bridge.observe(any(), any()) } returnsMany listOf(observation, refreshed)
        coEvery { bridge.perform(any(), any(), any(), any(), any(), any()) } returns DeviceActionOutcome(true, true, refreshed, accepted = true)
        val result = call("deviceUiTest", mapOf("steps" to JsonArray(listOf(
            step("observe"), step("screenshot"), step("click", "resourceId" to JsonPrimitive(node.resourceId)),
        )))) as ToolResult.Success
        assertEquals(JsonPrimitive(true), (result.data as JsonObject)["passed"])
        assertEquals(1, result.images.size)
        coVerify(exactly = 1) { bridge.perform(target, refreshed.id, refreshedNode.id, "click", null, any()) }
        coVerify(exactly = 0) { bridge.perform(target, observation.id, node.id, any(), any(), any()) }
    }

    @Test
    fun rejectedOrUnknownActionAcceptanceCannotPassAndIsNeverRetried() = runTest {
        sessions.bind(target.packageName, context, execution)
        listOf<Boolean?>(false, null).forEach { accepted ->
            coEvery { bridge.perform(any(), any(), any(), any(), any(), any()) } returns DeviceActionOutcome(true, true, observation, accepted)
            val result = call("deviceUiTest", mapOf("steps" to JsonArray(listOf(
                step("observe"), step("click", "resourceId" to JsonPrimitive(node.resourceId)), step("screenshot"),
            )))) as ToolResult.Success
            assertEquals(JsonPrimitive(false), (result.data as JsonObject)["passed"])
            assertEquals(JsonPrimitive(1), (result.data as JsonObject)["completedSteps"])
        }
        coVerify(exactly = 2) { bridge.perform(target, observation.id, node.id, "click", null, any()) }
        coVerify(exactly = 0) { bridge.capture(any(), any()) }
    }

    @Test
    fun launchRetriesOnlyTransientObservationAndStartsTheActivityExactlyOnce() = runTest {
        sessions.bind(target.packageName, context, execution)
        every { pm.getLaunchIntentForPackage(target.packageName) } returns Intent().setComponent(ComponentName(target.packageName, "MainActivity"))
        every { app.startActivity(any()) } returns Unit
        var observations = 0
        coEvery { bridge.observe(any(), any()) } answers {
            if (observations++ == 0) throw DeviceFailure("TARGET_NOT_VISIBLE")
            observation
        }
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val result = call("deviceLaunch") as ToolResult.Success
            val data = result.data as JsonObject
            assertEquals(JsonPrimitive(true), data["dispatched"])
            assertEquals(JsonPrimitive(true), data["targetVisible"])
            assertEquals(JsonPrimitive("request_to_first_accessibility_observation_not_cold_start"), data["measurement"])
            verify(exactly = 1) { app.startActivity(any()) }
            coVerify(exactly = 2) { bridge.observe(target, any()) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidLaterStepsAreRejectedBeforeEarlierLaunchesOrClicksCanRun() = runTest {
        sessions.bind(target.packageName, context, execution)
        val prefix = listOf(step("launch"), step("observe"), step("click", "resourceId" to JsonPrimitive(node.resourceId)))
        val invalidTails = listOf(
            listOf(step("setText", "resourceId" to JsonPrimitive(node.resourceId), "text" to JsonPrimitive("x".repeat(2049)))) to "INVALID_ARGUMENTS",
            listOf(step("click", "resourceId" to JsonPrimitive("com.android.settings:id/save"))) to "INVALID_ARGUMENTS",
            List(3) { step("screenshot") } to "DEVICE_IMAGE_LIMIT",
        )
        invalidTails.forEach { (tail, code) ->
            assertError(code, call("deviceUiTest", mapOf("steps" to JsonArray(prefix + tail))))
        }
        noDeviceOperations()
        verify(exactly = 0) { pm.getLaunchIntentForPackage(any()) }
    }

    @Test
    fun matchingObservationArrivingAfterTheWaitDeadlineIsNotSuccess() = runTest {
        sessions.bind(target.packageName, context, execution)
        coEvery { bridge.observe(any(), any()) } answers {
            ShadowSystemClock.advanceBy(Duration.ofMillis(101))
            observation
        }
        assertError("DEVICE_WAIT_TIMEOUT", call("deviceWait", validArgs("deviceWait") + ("timeoutMs" to JsonPrimitive(100))))
        coVerify(exactly = 1) { bridge.observe(target, any()) }
    }

    @Test
    fun malformedResourceIdCannotSatisfyAnAbsentWaitOrReadTheTree() = runTest {
        sessions.bind(target.packageName, context, execution)
        assertError("INVALID_ARGUMENTS", call("deviceWait", mapOf(
            "resourceId" to JsonPrimitive("com.example.debug:id/"), "condition" to JsonPrimitive("absent"),
        )))
        coVerify(exactly = 0) { bridge.observe(any(), any()) }
    }

    private suspend fun call(
        name: String,
        args: Map<String, JsonElement> = validArgs(name),
        agent: AgentContext = context,
        source: WorkspaceExecutionContext = execution,
    ): ToolResult = withContext(source) { tools.getValue(name).executeWithContext(args, agent) }

    private fun validArgs(name: String): Map<String, JsonElement> = when (name) {
        "deviceSession" -> mapOf("action" to JsonPrimitive("status"))
        "deviceApps" -> mapOf("packageName" to JsonPrimitive(target.packageName))
        "deviceAction" -> mapOf("action" to JsonPrimitive("click"), "observationId" to JsonPrimitive("observation-1"), "nodeId" to JsonPrimitive("node-1"))
        "deviceWait" -> mapOf("resourceId" to JsonPrimitive(node.resourceId))
        "deviceInstall" -> mapOf("action" to JsonPrimitive("prepare"), "path" to JsonPrimitive("~/workspace/app.apk"))
        "deviceVisualDiff" -> mapOf("beforeId" to JsonPrimitive("before"), "afterId" to JsonPrimitive("after"))
        "deviceUiTest" -> mapOf("steps" to JsonArray(listOf(step("observe"))))
        else -> emptyMap()
    }

    private fun step(action: String, vararg fields: Pair<String, JsonElement>) =
        JsonObject(mapOf<String, JsonElement>("action" to JsonPrimitive(action)) + fields)

    private fun execution(identity: String = "delegation-a", ref: WorkspaceRef = this.ref) = WorkspaceExecutionContext(
        ExecutionMode.LOCAL_PROOT, identity, mockk(), null, null, workspaceRef = ref,
        checkSource = { if (!sourceCurrent) throw ExecutionSourceChangedException() },
    )

    private fun assertError(code: String, result: ToolResult) {
        assertTrue("Expected $code but was $result", result is ToolResult.Error)
        assertEquals(code, (result as ToolResult.Error).code)
    }

    private fun noDeviceOperations() {
        coVerify(exactly = 0) { bridge.observe(any(), any()) }
        coVerify(exactly = 0) { bridge.capture(any(), any()) }
        coVerify(exactly = 0) { bridge.perform(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { host.run(any(), any(), any()) }
        verify(exactly = 0) { app.startActivity(any()) }
    }
}
