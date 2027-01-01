package com.aicode.feature.devicedebug.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

fun deviceArgumentsForDisplay(name: String, arguments: Map<String, JsonElement>): Map<String, JsonElement> = when (name) {
    "deviceAction" -> arguments - "text"
    "deviceUiTest" -> {
        val steps = when (val value = arguments["steps"]) {
            is JsonArray -> value.size
            is JsonPrimitive -> value.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
            else -> null
        }
        (arguments - "steps") + if (steps != null) mapOf("steps" to JsonPrimitive(steps)) else emptyMap()
    }
    else -> arguments
}
