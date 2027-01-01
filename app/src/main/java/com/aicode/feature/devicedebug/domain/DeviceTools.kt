package com.aicode.feature.devicedebug.domain

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import com.aicode.R
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

class DeviceTools @Inject constructor(
    @param:ApplicationContext private val app: Context,
    private val sessions: DeviceSessionManager,
    private val packages: DevicePackages,
    private val bridge: DeviceUiBridge,
    private val installs: DeviceInstallManager,
    private val host: DeviceHostRunner,
    private val policy: ToolPermissionPolicyEngine,
) {
    val tools: List<AgentTool> = deviceDescriptions.map { (name, description) -> Tool(name, description) }

    private inner class Tool(override val name: String, override val description: String) : AgentTool() {
        override val parameters = deviceParameters(name)
        override val capabilities = when (name) {
            in DeviceToolsCatalog.hostCommands -> setOf(ToolCapability.EXECUTE_COMMANDS)
            "deviceInstall" -> setOf(ToolCapability.READ_WORKSPACE, ToolCapability.USER_INTERACTION)
            else -> setOf(ToolCapability.USER_INTERACTION)
        }
        override suspend fun execute(args: DeviceArgs): ToolResult = error("DEVICE_CONTEXT_REQUIRED")

        override suspend fun executeWithContext(args: DeviceArgs, context: AgentContext): ToolResult = withContext(Dispatchers.IO) {
            try {
                if (args.keys.any { it !in parameters } || parameters.values.any { it.required && it.name !in args }) throw DeviceFailure("INVALID_ARGUMENTS")
                val execution = coroutineContext[WorkspaceExecutionContext] ?: throw DeviceFailure("DEVICE_CONTEXT_REQUIRED")
                val sourceCheck = {
                    coroutineContext.ensureActive()
                    try { sessions.requireSource(execution) } catch (failure: Exception) {
                        sessions.invalidateSource(context, execution)
                        throw failure
                    }
                }
                sourceCheck()
                if (context.sessionId.isNullOrBlank()) throw DeviceFailure("DEVICE_SESSION_REQUIRED")
                val verdict = policy.evaluate(name, args, context.sessionId, execution)
                if (verdict.verdict == ToolPermissionPolicyEngine.Verdict.DENY) return@withContext error("SYSTEM_DENIED")
                if (name == "deviceLogcat") args.number("limit", 100, 1..200)
                if (name == "deviceInfo") return@withContext ToolResult.Success(info())
                if (name == "deviceApps") return@withContext ToolResult.Success(packages.describe(args.text("packageName")))
                if (name == "deviceSession" && args.text("action") == "stop") {
                    if ("packageName" in args) throw DeviceFailure("INVALID_ARGUMENTS")
                    sessions.stop(context)
                    return@withContext ToolResult.Success(buildJsonObject { put("state", "stopped") })
                }
                sessions.operations.withLock {
                    sourceCheck()
                    if (name == "deviceInstall") return@withLock when (args.text("action")) {
                        "prepare" -> {
                            if ("installId" in args) throw DeviceFailure("INVALID_ARGUMENTS")
                            ToolResult.Success(installs.prepare(args.text("path"), context, execution, sourceCheck))
                        }
                        "install" -> {
                            if ("path" in args) throw DeviceFailure("INVALID_ARGUMENTS")
                            ToolResult.Success(installs.install(args.text("installId"), context, execution, sourceCheck))
                        }
                        "status" -> {
                            if ("path" in args) throw DeviceFailure("INVALID_ARGUMENTS")
                            ToolResult.Success(installs.status(args.text("installId"), context, execution))
                        }
                        else -> throw DeviceFailure("INVALID_ARGUMENTS")
                    }
                    if (name == "deviceSession") return@withLock when (args.text("action")) {
                        "bind" -> ToolResult.Success(leaseJson(sessions.bind(args.text("packageName"), context, execution)))
                        "status" -> {
                            if ("packageName" in args) throw DeviceFailure("INVALID_ARGUMENTS")
                            ToolResult.Success(leaseJson(sessions.current(context, execution)))
                        }
                        else -> throw DeviceFailure("INVALID_ARGUMENTS")
                    }
                    val lease = sessions.current(context, execution)
                    if (name in DeviceToolsCatalog.hostCommands && lease.shizukuIdentity == null) throw DeviceFailure("DEVICE_SHIZUKU_REBIND_REQUIRED")
                    val check = { coroutineContext.ensureActive(); sessions.check(lease, execution) }
                    val result = when (name) {
                        "deviceUiTree" -> ToolResult.Success(Json.encodeToJsonElement(bridge.observe(lease.target, check)))
                        "deviceScreenshot" -> screenshot(lease, check)
                        "deviceAction" -> {
                            val action = args.text("action")
                            if (action !in setOf("click", "scrollForward", "scrollBackward", "setText", "back") ||
                                (action == "setText") != ("text" in args) || (action == "back" && "nodeId" in args) ||
                                (action == "setText" && args.text("text").length > 2048)) throw DeviceFailure("INVALID_ARGUMENTS")
                            ToolResult.Success(Json.encodeToJsonElement(bridge.perform(lease.target, args.text("observationId"),
                                if (action == "back") null else args.text("nodeId"), action, args.optional("text"), check)))
                        }
                        "deviceWait" -> ToolResult.Success(Json.encodeToJsonElement(waitFor(lease, args, check)))
                        "deviceLaunch" -> ToolResult.Success(launch(lease, check))
                        "deviceLogcat", "deviceCrashTrace" -> {
                            val raw = host.run("/system/bin/logcat -d -b main -b crash --uid=${lease.target.uid} -v epoch,uid -t 1000", context, check)
                            ToolResult.Success(if (name == "deviceLogcat") DeviceDiagnostics.logs(raw, lease.target.uid, lease.startedMillis,
                                args.number("limit", 100, 1..200)) else DeviceDiagnostics.crash(raw, lease.target.uid, lease.startedMillis))
                        }
                        "devicePerformance" -> {
                            val memory = host.run("/system/bin/dumpsys meminfo ${lease.target.packageName}", context, check)
                            val frames = host.run("/system/bin/dumpsys gfxinfo ${lease.target.packageName} framestats", context, check)
                            ToolResult.Success(buildJsonObject {
                                put("packageName", lease.target.packageName); put("collectedAtMillis", System.currentTimeMillis())
                                put("memory", DeviceDiagnostics.memory(memory, lease.target.packageName))
                                put("frames", DeviceDiagnostics.frames(frames, lease.startedNanos))
                                put("launch", lease.launch ?: JsonNull)
                            })
                        }
                        "deviceVisualDiff" -> {
                            val (before, after) = sessions.images(lease, args.text("beforeId"), args.text("afterId"))
                            val diff = DeviceVisualDiff.compare(before, after, args.number("channelThreshold", 16, 0..255))
                            ToolResult.Success(diff.data, listOf(image(diff.png)))
                        }
                        "deviceUiTest" -> uiTest(lease, deviceTestSteps(args, lease.target.packageName), check)
                        else -> throw DeviceFailure("INVALID_ARGUMENTS")
                    }
                    check()
                    result
                }
            } catch (failure: CancellationException) { throw failure
            } catch (failure: ExecutionSourceChangedException) { throw failure
            } catch (failure: DeviceUserRejected) { throw failure
            } catch (failure: DeviceFailure) { error(failure.code)
            } catch (_: Exception) { error("DEVICE_OPERATION_FAILED") }
        }
    }

    private fun error(code: String) = ToolResult.Error(app.getString(R.string.device_debug_error, code), code)
    private fun image(png: ByteArray) = AgentImage("image/png", Base64.encodeToString(png, Base64.NO_WRAP))
    private fun leaseJson(lease: DeviceLease) = buildJsonObject {
        put("device", "current_phone"); put("state", "bound"); put("sessionId", lease.id)
        put("target", Json.encodeToJsonElement(lease.target)); put("startedAtMillis", lease.startedMillis)
    }

    @Suppress("DEPRECATION")
    private fun info(): JsonObject {
        val memory = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val display = app.resources.displayMetrics
        return buildJsonObject {
            put("device", "current_phone"); put("manufacturer", Build.MANUFACTURER); put("model", Build.MODEL)
            put("android", Build.VERSION.RELEASE); put("sdk", Build.VERSION.SDK_INT)
            put("abi", JsonArray(Build.SUPPORTED_ABIS.map(::JsonPrimitive)))
            put("widthPixels", display.widthPixels); put("heightPixels", display.heightPixels); put("densityDpi", display.densityDpi)
            put("availableMemoryBytes", memory.availMem); put("totalMemoryBytes", memory.totalMem)
            put("accessibilityConnected", bridge.connected)
            put("windowScreenshotSupported", Build.VERSION.SDK_INT >= 34)
            put("testSessionRequired", true)
        }
    }

    private suspend fun screenshot(lease: DeviceLease, check: () -> Unit): ToolResult.Success {
        val captured = bridge.capture(lease.target, check)
        check()
        val id = sessions.screenshot(lease, captured)
        return ToolResult.Success(buildJsonObject {
            put("screenshotId", id); put("packageName", lease.target.packageName); put("windowId", captured.windowId)
            put("width", captured.width); put("height", captured.height); put("rotation", captured.rotation)
            put("elapsedRealtime", captured.elapsedRealtime)
        }, listOf(image(captured.png)))
    }

    private fun matches(observation: DeviceObservation, resourceId: String, condition: String): Boolean {
        requireDeviceResource(resourceId, observation.packageName)
        val found = observation.nodes.filter { it.resourceId == resourceId }
        if (observation.truncated) throw DeviceFailure("DEVICE_TREE_INCOMPLETE")
        return when (condition) {
            "present" -> found.isNotEmpty()
            "absent" -> found.isEmpty()
            "enabled" -> found.any { it.enabled }
            "checked" -> found.any { it.checked == true }
            else -> throw DeviceFailure("INVALID_ARGUMENTS")
        }
    }

    private suspend fun waitFor(lease: DeviceLease, args: DeviceArgs, check: () -> Unit): DeviceObservation {
        val id = args.text("resourceId")
        val condition = args.optional("condition") ?: "present"
        val duration = args.number("timeoutMs", 5000, 100..30000)
        requireDeviceResource(id, lease.target.packageName)
        if (condition !in setOf("present", "absent", "enabled", "checked")) throw DeviceFailure("INVALID_ARGUMENTS")
        val deadline = SystemClock.elapsedRealtime() + duration
        while (true) {
            check()
            if (SystemClock.elapsedRealtime() >= deadline) throw DeviceFailure("DEVICE_WAIT_TIMEOUT")
            val observation = bridge.observe(lease.target, check)
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) throw DeviceFailure("DEVICE_WAIT_TIMEOUT")
            if (matches(observation, id, condition)) return observation
            delay(minOf(150L, remaining))
        }
    }

    private suspend fun launch(lease: DeviceLease, check: () -> Unit): JsonObject {
        check()
        val intent = app.packageManager.getLaunchIntentForPackage(lease.target.packageName) ?: throw DeviceFailure("DEVICE_LAUNCHER_UNAVAILABLE")
        val component = intent.component ?: throw DeviceFailure("DEVICE_LAUNCHER_UNAVAILABLE")
        if (component.packageName != lease.target.packageName) throw DeviceFailure("DEVICE_LAUNCHER_UNAVAILABLE")
        val started = SystemClock.elapsedRealtime()
        withContext(Dispatchers.Main.immediate) { check(); app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        var visible: DeviceObservation? = null
        while (SystemClock.elapsedRealtime() - started < 5000) {
            check()
            try { visible = bridge.observe(lease.target, check) } catch (failure: DeviceFailure) {
                if (failure.code !in setOf("TARGET_NOT_VISIBLE", "WINDOW_UNAVAILABLE", "UI_TREE_UNAVAILABLE", "OBSERVATION_STALE")) break
            }
            if (visible != null) break
            delay(150)
        }
        val result = buildJsonObject {
            put("packageName", lease.target.packageName); put("dispatched", true); put("targetVisible", visible != null)
            put("windowObservationLatencyMs", if (visible != null) SystemClock.elapsedRealtime() - started else null)
            put("measurement", "request_to_first_accessibility_observation_not_cold_start")
            visible?.let { put("observation", Json.encodeToJsonElement(it)) }
        }
        lease.launch = result
        return result
    }

    private suspend fun uiTest(lease: DeviceLease, steps: List<JsonObject>, check: () -> Unit): ToolResult {
        val evidence = mutableListOf<JsonElement>()
        val images = mutableListOf<AgentImage>()
        var observation: DeviceObservation? = null
        for ((index, step) in steps.withIndex()) {
            check()
            val action = step.text("action")
            try {
                val result: JsonElement = when (action) {
                    "launch" -> launch(lease, check).also {
                        if (it["targetVisible"] != JsonPrimitive(true)) throw DeviceFailure("DEVICE_TARGET_NOT_VISIBLE")
                        observation = bridge.observe(lease.target, check)
                    }
                    "observe" -> Json.encodeToJsonElement(bridge.observe(lease.target, check).also { observation = it })
                    "wait" -> Json.encodeToJsonElement(waitFor(lease, step, check).also { observation = it })
                    "assert" -> {
                        val current = bridge.observe(lease.target, check).also { observation = it }
                        if (!matches(current, step.text("resourceId"), step.optional("condition") ?: "present")) throw DeviceFailure("DEVICE_ASSERTION_FAILED")
                        buildJsonObject { put("matched", true) }
                    }
                    "screenshot" -> {
                        if (images.size >= 2) throw DeviceFailure("DEVICE_IMAGE_LIMIT")
                        val capture = screenshot(lease, check)
                        images.addAll(capture.images)
                        observation = bridge.observe(lease.target, check)
                        capture.data
                    }
                    else -> {
                        val current = observation ?: throw DeviceFailure("DEVICE_OBSERVATION_REQUIRED")
                        val node = if (action == "back") null else (current.nodes.singleOrNull { it.resourceId == step.text("resourceId") }
                            ?: throw DeviceFailure("DEVICE_NODE_AMBIGUOUS"))
                        val outcome = bridge.perform(lease.target, current.id, node?.id, action, step.optional("text"), check)
                        observation = outcome.observation
                        if (!outcome.dispatched || outcome.accepted != true || !outcome.targetVisible) throw DeviceFailure("DEVICE_ACTION_RESULT_UNCONFIRMED")
                        Json.encodeToJsonElement(outcome)
                    }
                }
                evidence.add(buildJsonObject { put("step", index + 1); put("action", action); put("state", "completed"); put("result", result) })
            } catch (failure: DeviceFailure) {
                evidence.add(buildJsonObject { put("step", index + 1); put("action", action); put("state", "failed"); put("code", failure.code) })
                return ToolResult.Success(buildJsonObject { put("passed", false); put("completedSteps", index); put("totalSteps", steps.size); put("steps", JsonArray(evidence)) }, images)
            }
        }
        return ToolResult.Success(buildJsonObject { put("passed", true); put("completedSteps", steps.size); put("totalSteps", steps.size); put("steps", JsonArray(evidence)) }, images)
    }
}
