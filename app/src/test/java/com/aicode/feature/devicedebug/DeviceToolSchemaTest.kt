package com.aicode.feature.devicedebug

import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.devicedebug.domain.deviceArgumentsForDisplay
import com.aicode.feature.devicedebug.domain.deviceDescriptions
import com.aicode.feature.devicedebug.domain.deviceParameters
import com.aicode.feature.devicedebug.domain.deviceTestSteps
import com.aicode.feature.devicedebug.domain.number
import com.aicode.feature.devicedebug.domain.optional
import com.aicode.feature.devicedebug.domain.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolSchemaTest {
    private val resource = JsonPrimitive("com.example.debug:id/save")

    @Test
    fun catalogContainsExactlyTheFourteenPublicTools() {
        val expected = setOf(
            "deviceSession", "deviceInfo", "deviceApps", "deviceScreenshot", "deviceUiTree",
            "deviceAction", "deviceWait", "deviceInstall", "deviceLaunch", "deviceLogcat",
            "deviceCrashTrace", "devicePerformance", "deviceUiTest", "deviceVisualDiff",
        )
        assertEquals(14, DeviceToolsCatalog.names.size)
        assertEquals(expected, DeviceToolsCatalog.names)
        assertEquals(expected, deviceDescriptions.keys)
        assertEquals(setOf("deviceLogcat", "deviceCrashTrace", "devicePerformance"), DeviceToolsCatalog.hostCommands)
        assertTrue(DeviceToolsCatalog.controls.intersect(DeviceToolsCatalog.reads).isEmpty())
        assertEquals(expected, DeviceToolsCatalog.controls + DeviceToolsCatalog.reads)
    }

    @Test
    fun requiredParametersAndTypesMatchThePublicContract() {
        val required = mapOf(
            "deviceSession" to setOf("action"),
            "deviceApps" to setOf("packageName"),
            "deviceAction" to setOf("observationId", "action"),
            "deviceWait" to setOf("resourceId"),
            "deviceInstall" to setOf("action"),
            "deviceVisualDiff" to setOf("beforeId", "afterId"),
            "deviceUiTest" to setOf("steps"),
        )
        DeviceToolsCatalog.names.forEach { name ->
            val parameters = deviceParameters(name)
            assertEquals(name, required[name].orEmpty(), parameters.filterValues { it.required }.keys)
            parameters.forEach { (key, value) ->
                assertEquals(key, value.name)
                assertTrue(value.description.isNotBlank())
                assertEquals(
                    when (key) {
                        "steps" -> ParameterType.ARRAY
                        "timeoutMs", "limit", "channelThreshold" -> ParameterType.INTEGER
                        else -> ParameterType.STRING
                    },
                    value.type,
                )
            }
        }
        assertEquals(listOf("bind", "status", "stop"), deviceParameters("deviceSession").getValue("action").enum)
        assertEquals(listOf("prepare", "install", "status"), deviceParameters("deviceInstall").getValue("action").enum)
        assertEquals(
            setOf("click", "scrollForward", "scrollBackward", "setText", "back"),
            deviceParameters("deviceAction").getValue("action").enum?.toSet(),
        )
        val itemSchema = requireNotNull(deviceParameters("deviceUiTest").getValue("steps").itemsSchema)
        assertEquals("object", itemSchema["type"])
        assertEquals(false, itemSchema["additionalProperties"])
        assertEquals(listOf("action"), itemSchema["required"])
    }

    @Test
    fun textRequiresANonemptyBoundedStringWithoutNul() {
        assertEquals("test data", mapOf("text" to JsonPrimitive("test data")).text("text"))
        assertEquals(4096, mapOf("text" to JsonPrimitive("x".repeat(4096))).text("text").length)
        assertNull(emptyMap<String, JsonElement>().optional("text"))
        val invalidValues = listOf(
            JsonPrimitive(""), JsonPrimitive("x".repeat(4097)), JsonPrimitive("a\u0000b"),
            JsonPrimitive(7), JsonPrimitive(true), JsonNull, JsonArray(emptyList()), JsonObject(emptyMap()),
        )
        invalidValues.forEach { value -> invalid { mapOf("text" to value).text("text") } }
        invalid { emptyMap<String, JsonElement>().text("text") }
        invalid { mapOf("text" to JsonNull).optional("text") }
    }

    @Test
    fun numbersNeverCoerceStringsBooleansFractionsOrOutOfRangeValues() {
        assertEquals(5000, emptyMap<String, JsonElement>().number("timeoutMs", 5000, 100..30000))
        assertEquals(100, mapOf("timeoutMs" to JsonPrimitive(100)).number("timeoutMs", 5000, 100..30000))
        assertEquals(30000, mapOf("timeoutMs" to JsonPrimitive(30000)).number("timeoutMs", 5000, 100..30000))
        listOf(
            JsonPrimitive("100"), JsonPrimitive(true), JsonPrimitive(100.5), JsonPrimitive(99),
            JsonPrimitive(30001), JsonPrimitive(Long.MAX_VALUE), JsonNull, JsonArray(emptyList()),
        ).forEach { value -> invalid { mapOf("timeoutMs" to value).number("timeoutMs", 5000, 100..30000) } }
    }

    @Test
    fun everySupportedStepCanBeParsedWithoutAddingScriptOrIntentCapabilities() {
        val steps = listOf(
            step("launch"), step("observe"), step("click", "resourceId" to resource),
            step("scrollForward", "resourceId" to resource), step("scrollBackward", "resourceId" to resource),
            step("setText", "resourceId" to resource, "text" to JsonPrimitive("synthetic fixture")),
            step("back"), step("wait", "resourceId" to resource),
            step("assert", "resourceId" to resource), step("screenshot"),
        )
        assertEquals(steps, parse(steps))
        val schema = deviceParameters("deviceUiTest").getValue("steps").itemsSchema
        val properties = schema?.get("properties") as Map<*, *>
        assertFalse(properties.containsKey("command"))
        assertFalse(properties.containsKey("script"))
        assertFalse(properties.containsKey("intent"))
    }

    @Test
    fun stepsRequireAnArrayOfObjectsAndAnExplicitStringAction() {
        listOf<JsonElement>(JsonNull, JsonPrimitive("observe"), JsonObject(emptyMap())).forEach { value ->
            invalid { deviceTestSteps(mapOf("steps" to value)) }
        }
        listOf<JsonElement>(JsonNull, JsonPrimitive(1), JsonArray(emptyList()), JsonObject(emptyMap())).forEach { value ->
            invalid { deviceTestSteps(mapOf("steps" to JsonArray(listOf(value)))) }
        }
        invalid { deviceTestSteps(emptyMap()) }
        invalid { parse(listOf(JsonObject(emptyMap()))) }
        invalid { parse(listOf(JsonObject(mapOf("action" to JsonPrimitive(true))))) }
    }

    @Test
    fun stepCountIsBoundedFromOneThroughTwenty() {
        invalid { parse(emptyList()) }
        assertEquals(1, parse(listOf(step("observe"))).size)
        assertEquals(20, parse(List(20) { step("observe") }).size)
        invalid { parse(List(21) { step("observe") }) }
    }

    @Test
    fun nodeActionsWaitAndAssertRequireAStringResourceId() {
        listOf("click", "scrollForward", "scrollBackward", "setText", "wait", "assert").forEach { action ->
            val extra = if (action == "setText") arrayOf("text" to JsonPrimitive("fixture")) else emptyArray()
            invalid { parse(listOf(step(action, *extra))) }
            listOf<JsonElement>(JsonPrimitive(42), JsonNull, JsonObject(emptyMap())).forEach { value ->
                invalid { parse(listOf(step(action, "resourceId" to value, *extra))) }
            }
        }
    }

    @Test
    fun textIsRequiredForSetTextAndForbiddenForEveryOtherStep() {
        invalid { parse(listOf(step("setText", "resourceId" to resource))) }
        invalid { parse(listOf(step("setText", "resourceId" to resource, "text" to JsonPrimitive(42)))) }
        listOf("launch", "observe", "click", "scrollForward", "scrollBackward", "back", "wait", "assert", "screenshot").forEach { action ->
            invalid { parse(listOf(step(action, "resourceId" to resource, "text" to JsonPrimitive("not allowed")))) }
        }
    }

    @Test
    fun unknownFieldsAndShellScriptSystemOrIntentActionsAreRejected() {
        listOf("shell", "script", "intent", "systemIntent", "tap", "home", "openSettings", "startActivity").forEach { action ->
            invalid { parse(listOf(step(action))) }
        }
        listOf("command", "script", "intent", "packageName", "nodeId", "x", "y", "component", "extras").forEach { field ->
            invalid { parse(listOf(step("observe", field to JsonPrimitive("untrusted")))) }
        }
    }

    @Test
    fun fieldsForOtherActionsAreNotSilentlyIgnored() {
        listOf("launch", "observe", "back", "screenshot").forEach { action ->
            invalid { parse(listOf(step(action, "resourceId" to resource))) }
        }
        listOf("observe", "click", "back", "screenshot").forEach { action ->
            invalid { parse(listOf(step(action, "resourceId" to resource, "condition" to JsonPrimitive("present")))) }
        }
        listOf("launch", "observe", "click", "assert", "back", "screenshot").forEach { action ->
            invalid { parse(listOf(step(action, "resourceId" to resource, "timeoutMs" to JsonPrimitive(100)))) }
        }
    }

    @Test
    fun conditionsAcceptOnlyTheFourNamedStringStates() {
        listOf("wait", "assert").forEach { action ->
            listOf("present", "absent", "enabled", "checked").forEach { condition ->
                assertEquals(1, parse(listOf(step(action, "resourceId" to resource, "condition" to JsonPrimitive(condition)))).size)
            }
            listOf<JsonElement>(JsonPrimitive("visible"), JsonPrimitive(true), JsonPrimitive(1), JsonNull, JsonArray(emptyList())).forEach { value ->
                invalid { parse(listOf(step(action, "resourceId" to resource, "condition" to value))) }
            }
        }
    }

    @Test
    fun individualWaitTimeoutsAreStrictIntegersBetweenOneHundredAndThirtyThousand() {
        listOf(100, 30000).forEach { timeout ->
            assertEquals(1, parse(listOf(step("wait", "resourceId" to resource, "timeoutMs" to JsonPrimitive(timeout)))).size)
        }
        listOf<JsonElement>(JsonPrimitive(99), JsonPrimitive(30001), JsonPrimitive(100.5), JsonPrimitive("100"), JsonPrimitive(false), JsonNull).forEach { value ->
            invalid { parse(listOf(step("wait", "resourceId" to resource, "timeoutMs" to value))) }
        }
    }

    @Test
    fun cumulativeWaitBudgetIncludesDefaultsAndAllowsExactlySixtySeconds() {
        fun wait(timeout: Int) = step("wait", "resourceId" to resource, "timeoutMs" to JsonPrimitive(timeout))
        assertEquals(2, parse(listOf(wait(30000), wait(30000))).size)
        invalid("DEVICE_TEST_BUDGET") { parse(listOf(wait(30000), wait(30000), wait(100))) }
        assertEquals(12, parse(List(12) { step("wait", "resourceId" to resource) }).size)
        invalid("DEVICE_TEST_BUDGET") { parse(List(13) { step("wait", "resourceId" to resource) }) }
        invalid("DEVICE_TEST_BUDGET") { parse(listOf(wait(30000), wait(26000), step("wait", "resourceId" to resource))) }
    }

    @Test
    fun setTextAndScreenshotBudgetsAreCheckedBeforeExecutingAnyStep() {
        assertEquals(1, parse(listOf(step("setText", "resourceId" to resource, "text" to JsonPrimitive("x".repeat(2048))))).size)
        invalid { parse(listOf(step("setText", "resourceId" to resource, "text" to JsonPrimitive("x".repeat(2049))))) }
        assertEquals(2, parse(List(2) { step("screenshot") }).size)
        invalid("DEVICE_IMAGE_LIMIT") { parse(List(3) { step("screenshot") }) }
    }

    @Test
    fun resourceIdsMustBeCompleteAndBelongToTheBoundPackageWhenSpecified() {
        listOf("com.example.debug:id/", "com.example.debug", "com.example.debug:id/save;id", "com.example.debug:id/save/child").forEach { value ->
            invalid { parse(listOf(step("assert", "resourceId" to JsonPrimitive(value)))) }
        }
        val args = mapOf("steps" to JsonArray(listOf(step("click", "resourceId" to resource))))
        assertEquals(1, deviceTestSteps(args, "com.example.debug").size)
        invalid { deviceTestSteps(args, "com.other.debug") }
    }

    @Test
    fun uiTestDisplayProjectionIsIdempotentAndKeepsOnlyTheStepCount() {
        val privateText = "PRIVATE_SYNTHETIC_INPUT"
        val original = mapOf("steps" to JsonArray(listOf(
            step("setText", "resourceId" to resource, "text" to JsonPrimitive(privateText)), step("screenshot"),
        )), "tool_title" to JsonPrimitive("检查测试步骤"))
        val once = deviceArgumentsForDisplay("deviceUiTest", original)
        assertEquals(JsonPrimitive(2), once["steps"])
        assertEquals(once, deviceArgumentsForDisplay("deviceUiTest", once))
        assertFalse(once.toString().contains(privateText))
        assertFalse(once.toString().contains("resourceId"))
        listOf(0, 2, 20).forEach { count ->
            val projected = mapOf("steps" to JsonPrimitive(count))
            assertEquals(projected, deviceArgumentsForDisplay("deviceUiTest", projected))
        }
        assertTrue(original["steps"] is JsonArray)
    }

    @Test
    fun malformedUiTestDisplayStepsAreRemovedWithoutLeakingTheirOriginalValue() {
        val privateText = "PRIVATE_SYNTHETIC_INVALID_STEPS"
        listOf<JsonElement>(JsonPrimitive(privateText), JsonPrimitive("2"), JsonPrimitive(-1), JsonPrimitive(1.5),
            JsonPrimitive(true), JsonNull, JsonObject(mapOf("private" to JsonPrimitive(privateText)))).forEach { value ->
            val once = deviceArgumentsForDisplay("deviceUiTest", mapOf("steps" to value))
            assertFalse(once.containsKey("steps"))
            assertFalse(once.toString().contains(privateText))
            assertEquals(once, deviceArgumentsForDisplay("deviceUiTest", once))
        }
        assertTrue(deviceArgumentsForDisplay("deviceUiTest", emptyMap()).isEmpty())
    }

    @Test
    fun actionDisplayNeverRetainsTextAndRepeatedProjectionDoesNotRestoreIt() {
        val original = mapOf("action" to JsonPrimitive("setText"), "text" to JsonPrimitive("PRIVATE_SYNTHETIC_TEXT"))
        val once = deviceArgumentsForDisplay("deviceAction", original)
        assertEquals(mapOf("action" to JsonPrimitive("setText")), once)
        assertEquals(once, deviceArgumentsForDisplay("deviceAction", once))
        assertEquals(JsonPrimitive("PRIVATE_SYNTHETIC_TEXT"), original["text"])
    }

    private fun step(action: String, vararg fields: Pair<String, JsonElement>): JsonObject =
        JsonObject(linkedMapOf<String, JsonElement>("action" to JsonPrimitive(action)).apply { putAll(fields) })

    private fun parse(steps: List<JsonObject>): List<JsonObject> =
        deviceTestSteps(mapOf("steps" to JsonArray(steps)))

    private fun invalid(code: String = "INVALID_ARGUMENTS", block: () -> Unit) {
        assertEquals(code, assertThrows(DeviceFailure::class.java, block).code)
    }
}
