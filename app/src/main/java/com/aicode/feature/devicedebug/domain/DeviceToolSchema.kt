package com.aicode.feature.devicedebug.domain

import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal typealias DeviceArgs = Map<String, JsonElement>
internal fun requireDeviceResource(resourceId: String, packageName: String? = null) {
    if (resourceId.length > 512 || !Regex("[A-Za-z_][A-Za-z0-9_.]*:id/[A-Za-z_][A-Za-z0-9_]*").matches(resourceId) ||
        (packageName != null && !resourceId.startsWith("$packageName:id/"))) throw DeviceFailure("INVALID_ARGUMENTS")
}
internal fun DeviceArgs.text(name: String): String = (get(name) as? JsonPrimitive)
    ?.takeIf { it.isString && it.content.length in 1..4096 && '\u0000' !in it.content }?.content
    ?: throw DeviceFailure("INVALID_ARGUMENTS")
internal fun DeviceArgs.optional(name: String): String? = if (name in this) text(name) else null
internal fun DeviceArgs.number(name: String, default: Int, range: IntRange): Int = if (name !in this) default else
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in range } ?: throw DeviceFailure("INVALID_ARGUMENTS")

internal val deviceDescriptions = linkedMapOf(
    "deviceSession" to "Bind, inspect or stop a current-phone test session for a non-system app, including release builds. Native confirmation offers once or current-chat approval for the exact target and live source. Stopping, identity or connection changes, and restarts revoke approval.",
    "deviceInfo" to "Read current-phone model, Android/API, ABI, display, memory and debug capability status. No account or hardware identifiers.",
    "deviceApps" to "Query one explicit current-phone package's installation, version and test eligibility. Does not list unrelated apps.",
    "deviceUiTree" to "Read a bounded accessibility tree of the authorized foreground test window. Returns fresh observation and node IDs; sensitive or ambiguous windows are refused.",
    "deviceScreenshot" to "Capture only the authorized test window on Android 14/API 34+. Never falls back to a full-screen screenshot. Returns a session-owned screenshot ID.",
    "deviceAction" to "Dispatch one node action using a fresh observation. Only test data, click, node scrolling and back. Dispatched does not prove business success. Never retry an unknown result.",
    "deviceWait" to "Wait for one target node state within a bounded timeout. Scope changes cancel the operation; timeout is not success.",
    "deviceInstall" to "Prepare one signed workspace APK, including a release build, request separately confirmed system installation, or check its installed identity. Installation always needs separate one-time approval; no silent install, downgrade, uninstall or data clearing.",
    "deviceLaunch" to "Request the authorized test application's launcher entry and observe its window. No arbitrary Intent or force-stop. Reports dispatch separately from visible UI.",
    "deviceLogcat" to "Read bounded current-phone logs for the authorized test UID since session start via the existing Shizuku channel. No whole-device log fallback or buffer clearing.",
    "deviceCrashTrace" to "Analyze attributable crashes in bounded test-UID logs. Missing evidence cannot establish that no crash occurred.",
    "devicePerformance" to "Collect target memory and session-filtered gfx frame timing via Shizuku. Missing metrics stay unknown; cumulative frame data is not live FPS.",
    "deviceUiTest" to "Run up to 20 authorized launch, observe, node-action, wait, assert or screenshot steps serially. Stops at the first failure; never retries side effects.",
    "deviceVisualDiff" to "Compare two screenshots owned by this test session. Reports pixel differences, not a semantic acceptance verdict.",
)

internal fun deviceParameters(name: String): Map<String, ToolParameter> = buildMap {
    fun text(key: String, help: String, required: Boolean = true, options: List<String>? = null) {
        put(key, ToolParameter(key, ParameterType.STRING, help, required, options))
    }
    fun number(key: String, help: String) { put(key, ToolParameter(key, ParameterType.INTEGER, help, false)) }
    when (name) {
        "deviceSession" -> {
            text("action", "bind requires packageName and user approval; status and stop are session scoped.", options = listOf("bind", "status", "stop"))
            text("packageName", "Explicit installed package to authorize for bind; release and debug builds are supported.", false)
        }
        "deviceApps" -> text("packageName", "One exact Android package name.")
        "deviceAction" -> {
            text("observationId", "Fresh ID returned by deviceUiTree or deviceWait.")
            text("nodeId", "Node in that observation. Omit only for back.", false)
            text("action", "Test-window node action.", options = listOf("click", "scrollForward", "scrollBackward", "setText", "back"))
            text("text", "Non-sensitive test text for setText only. Never passwords or real account data.", false)
        }
        "deviceWait" -> {
            text("resourceId", "Exact resource ID, such as com.example.debug:id/save.")
            text("condition", "Expected node state; default present.", false, listOf("present", "absent", "enabled", "checked"))
            number("timeoutMs", "100..30000 milliseconds, default 5000.")
        }
        "deviceInstall" -> {
            text("action", "prepare fixes the APK copy; install asks for confirmation; status checks exact installed identity.", options = listOf("prepare", "install", "status"))
            text("path", "Current workspace ~/workspace/... .apk for prepare.", false)
            text("installId", "ID returned by prepare for install/status.", false)
        }
        "deviceVisualDiff" -> {
            text("beforeId", "First screenshot ID from this session.")
            text("afterId", "Second screenshot ID from this session.")
            number("channelThreshold", "Per-channel pixel threshold, 0..255; default 16.")
        }
        "deviceLogcat" -> number("limit", "Returned filtered log entries, 1..200; default 100.")
        "deviceUiTest" -> put("steps", ToolParameter("steps", ParameterType.ARRAY,
            "1..20 steps. Each uses the latest observation. Select nodes by exact resourceId, never arbitrary script or system coordinates.", itemsSchema = mapOf(
                "type" to "object", "required" to listOf("action"), "additionalProperties" to false,
                "properties" to mapOf(
                    "action" to mapOf("type" to "string", "enum" to listOf("launch", "observe", "click", "scrollForward", "scrollBackward", "setText", "back", "wait", "assert", "screenshot")),
                    "resourceId" to mapOf("type" to "string"), "text" to mapOf("type" to "string"),
                    "condition" to mapOf("type" to "string", "enum" to listOf("present", "absent", "enabled", "checked")),
                    "timeoutMs" to mapOf("type" to "integer"),
                ),
            )))
    }
}

internal fun deviceTestSteps(args: DeviceArgs, packageName: String? = null): List<JsonObject> {
    val steps = args["steps"] as? JsonArray ?: throw DeviceFailure("INVALID_ARGUMENTS")
    if (steps.size !in 1..20) throw DeviceFailure("INVALID_ARGUMENTS")
    val actions = setOf("launch", "observe", "click", "scrollForward", "scrollBackward", "setText", "back", "wait", "assert", "screenshot")
    return steps.map {
        val step = it as? JsonObject ?: throw DeviceFailure("INVALID_ARGUMENTS")
        val action = step.text("action")
        if (action !in actions || step.keys.any { key -> key !in setOf("action", "resourceId", "text", "condition", "timeoutMs") }) throw DeviceFailure("INVALID_ARGUMENTS")
        if (action in setOf("click", "scrollForward", "scrollBackward", "setText", "wait", "assert")) {
            val resourceId = step.text("resourceId")
            requireDeviceResource(resourceId, packageName)
        } else if ("resourceId" in step) throw DeviceFailure("INVALID_ARGUMENTS")
        if (action == "setText") {
            if (step.text("text").length > 2048) throw DeviceFailure("INVALID_ARGUMENTS")
        }
        else if ("text" in step) throw DeviceFailure("INVALID_ARGUMENTS")
        if ("condition" in step && action !in setOf("wait", "assert")) throw DeviceFailure("INVALID_ARGUMENTS")
        if (step.optional("condition")?.let { value -> value !in setOf("present", "absent", "enabled", "checked") } == true) throw DeviceFailure("INVALID_ARGUMENTS")
        step.number("timeoutMs", 5000, 100..30000)
        if ("timeoutMs" in step && action != "wait") throw DeviceFailure("INVALID_ARGUMENTS")
        step
    }.also { list ->
        if (list.filter { it.text("action") == "wait" }.sumOf { it.number("timeoutMs", 5000, 100..30000) } > 60000) throw DeviceFailure("DEVICE_TEST_BUDGET")
        if (list.count { it.text("action") == "screenshot" } > 2) throw DeviceFailure("DEVICE_IMAGE_LIMIT")
    }
}
