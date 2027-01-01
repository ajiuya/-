package com.aicode.feature.devicedebug.domain

import kotlinx.serialization.Serializable

class DeviceFailure(val code: String) : RuntimeException(code)

@Serializable
data class DeviceTarget(
    val packageName: String,
    val uid: Int,
    val versionCode: Long,
    val signers: Set<String>,
)

@Serializable
data class DeviceRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

@Serializable
data class DeviceNode(
    val id: String,
    val path: List<Int>,
    val resourceId: String?,
    val text: String?,
    val description: String?,
    val className: String,
    val bounds: DeviceRect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val checked: Boolean?,
    val selected: Boolean,
)

@Serializable
data class DeviceObservation(
    val id: String,
    val packageName: String,
    val windowId: Int,
    val generation: Long,
    val elapsedRealtime: Long,
    val nodes: List<DeviceNode>,
    val truncated: Boolean,
)

@Serializable
data class DeviceActionOutcome(
    val dispatched: Boolean,
    val targetVisible: Boolean,
    val observation: DeviceObservation? = null,
    val accepted: Boolean? = null,
)

data class DeviceCapturedImage(
    val png: ByteArray,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val windowId: Int,
    val generation: Long,
    val elapsedRealtime: Long,
)

object DeviceToolsCatalog {
    val names = linkedSetOf(
        "deviceSession", "deviceInfo", "deviceApps", "deviceScreenshot", "deviceUiTree",
        "deviceAction", "deviceWait", "deviceInstall", "deviceLaunch", "deviceLogcat",
        "deviceCrashTrace", "devicePerformance", "deviceUiTest", "deviceVisualDiff",
    )
    val hostCommands = setOf("deviceLogcat", "deviceCrashTrace", "devicePerformance")
    val controls = setOf("deviceSession", "deviceAction", "deviceInstall", "deviceLaunch", "deviceUiTest")
    val reads = names - controls
}
