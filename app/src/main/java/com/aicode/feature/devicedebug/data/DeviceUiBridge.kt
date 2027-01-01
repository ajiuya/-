package com.aicode.feature.devicedebug.data

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.aicode.feature.devicedebug.domain.DeviceActionOutcome
import com.aicode.feature.devicedebug.domain.DeviceCapturedImage
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceNode
import com.aicode.feature.devicedebug.domain.DeviceObservation
import com.aicode.feature.devicedebug.domain.DeviceRect
import com.aicode.feature.devicedebug.domain.DeviceTarget
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@Singleton
@Suppress("DEPRECATION")
class DeviceUiBridge @Inject constructor() {
    private val monitor = Any()
    @Volatile private var currentGeneration = 0L
    @Volatile private var service: AccessibilityService? = null
    private var target: DeviceTarget? = null
    private var revision = 0L
    private var observation: SavedObservation? = null

    val generation: Long get() = currentGeneration
    val connected: Boolean get() = service != null

    fun activate(target: DeviceTarget, expectedGeneration: Long = generation): Long = synchronized(monitor) {
        if (service == null) throw DeviceFailure("ACCESSIBILITY_DISCONNECTED")
        if (currentGeneration != expectedGeneration) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
        this.target = target.copy(signers = target.signers.toSet())
        invalidateGeneration()
        currentGeneration
    }

    fun clear() {
        synchronized(monitor) {
            target = null
            invalidateGeneration()
        }
    }

    internal fun attach(source: AccessibilityService) {
        synchronized(monitor) {
            service = source
            target = null
            invalidateGeneration()
        }
    }

    internal fun detach(source: AccessibilityService) {
        synchronized(monitor) {
            if (service !== source) return
            service = null
            target = null
            invalidateGeneration()
        }
    }

    internal fun interrupt(source: AccessibilityService) {
        synchronized(monitor) {
            if (service !== source) return
            target = null
            invalidateGeneration()
        }
    }

    internal fun invalidate(source: AccessibilityService) {
        synchronized(monitor) {
            if (service !== source) return
            revision++
            observation = null
        }
    }

    suspend fun observe(target: DeviceTarget, check: () -> Unit): DeviceObservation =
        withContext(Dispatchers.Main.immediate) {
            check()
            observe(lease(target), check)
        }

    suspend fun perform(
        target: DeviceTarget,
        observationId: String,
        nodeId: String?,
        action: String,
        text: String?,
        check: () -> Unit,
    ): DeviceActionOutcome = withContext(Dispatchers.Main.immediate) {
        check()
        DeviceUiPolicy.validateAction(action, nodeId, text)
        val lease = lease(target)
        var dispatched = false
        var accepted: Boolean? = null
        try {
            val saved = guarded(lease, check) {
                val saved = observation?.takeIf { it.value.id == observationId }
                    ?: throw DeviceFailure("OBSERVATION_STALE")
                DeviceUiPolicy.requireFresh(saved.value.elapsedRealtime, SystemClock.elapsedRealtime())
                withSnapshot(lease) { fresh, _ ->
                    requireSameWindow(saved.snapshot, fresh)
                    if (action != "back") {
                        val expected = saved.nodes[nodeId] ?: throw DeviceFailure("NODE_NOT_FOUND")
                        if (fresh.nodes.singleOrNull { it.node.path == expected.node.path } != expected) {
                            throw DeviceFailure("NODE_CHANGED")
                        }
                    }
                }
                saved
            }
            try {
                guarded(lease, check) {
                    DeviceUiPolicy.requireFresh(saved.value.elapsedRealtime, SystemClock.elapsedRealtime())
                    withSnapshot(lease) { fresh, root ->
                        requireSameWindow(saved.snapshot, fresh)
                        if (action == "back") {
                            requireForeground(lease, fresh.window)
                            DeviceUiPolicy.requireFresh(saved.value.elapsedRealtime, SystemClock.elapsedRealtime())
                            consumeObservation()
                            dispatched = true
                            accepted = lease.service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        } else {
                            val expected = saved.nodes[nodeId] ?: throw DeviceFailure("NODE_NOT_FOUND")
                            val actual = fresh.nodes.singleOrNull { it.node.path == expected.node.path }
                                ?: throw DeviceFailure("NODE_CHANGED")
                            if (actual != expected) throw DeviceFailure("NODE_CHANGED")
                            withNode(root, expected.node.path) { node ->
                                if (!node.refresh()) throw DeviceFailure("NODE_CHANGED")
                                val rechecked = readNode(node, expected.node.path, fresh.window, lease.target, DeviceUiBudget())
                                if (rechecked != expected) throw DeviceFailure("NODE_CHANGED")
                                val actionId = actionId(action)
                                if (!actual.visible || !actual.node.enabled || actionId !in actual.actions ||
                                    (action == "click" && !actual.node.clickable) ||
                                    (action == "setText" && !actual.node.editable) ||
                                    (action.startsWith("scroll") && !actual.node.scrollable) ||
                                    !actual.node.bounds.inside(fresh.window.bounds)
                                ) throw DeviceFailure("ACTION_UNAVAILABLE")
                                val arguments = if (action == "setText") Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                                } else null
                                requireForeground(lease, fresh.window)
                                DeviceUiPolicy.requireFresh(saved.value.elapsedRealtime, SystemClock.elapsedRealtime())
                                consumeObservation()
                                dispatched = true
                                accepted = node.performAction(actionId, arguments)
                            }
                        }
                    }
                }
            } finally {
                if (dispatched) synchronized(monitor) {
                    if (service === lease.service && currentGeneration == lease.generation) {
                        revision++
                        observation = null
                    }
                }
            }
            val after = observe(renewedLease(lease), check)
            DeviceActionOutcome(dispatched = true, targetVisible = true, observation = after, accepted = accepted)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (!dispatched) throw failure
            DeviceActionOutcome(dispatched = true, targetVisible = false, accepted = accepted)
        }
    }

    suspend fun capture(target: DeviceTarget, check: () -> Unit): DeviceCapturedImage =
        withContext(Dispatchers.Main.immediate) {
            check()
            val lease = lease(target)
            if (Build.VERSION.SDK_INT < 34) throw DeviceFailure("SCREENSHOT_SCOPE_UNSUPPORTED")
            val before = observe(lease, check)
            val saved = synchronized(monitor) {
                requireLease(lease)
                observation?.takeIf { it.value.id == before.id } ?: throw DeviceFailure("OBSERVATION_STALE")
            }
            var frame: ScreenshotFrame? = null
            try {
                val captured = try {
                    withTimeout(5_000L) {
                        screenshot(lease, saved.snapshot, check).also { frame = it }
                    }
                } catch (failure: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw DeviceFailure("SCREENSHOT_TIMEOUT")
                }
                val png = withContext(Dispatchers.Default) {
                    check()
                    val bytes = ImageOutput()
                    if (!captured.bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) {
                        throw DeviceFailure("SCREENSHOT_ENCODING_FAILED")
                    }
                    check()
                    bytes.toByteArray()
                }
                guarded(lease, check) {
                    withSnapshot(lease) { fresh, _ -> requireSameScreen(saved.snapshot, fresh) }
                    DeviceCapturedImage(
                        png = png,
                        width = captured.bitmap.width,
                        height = captured.bitmap.height,
                        rotation = saved.snapshot.rotation,
                        windowId = before.windowId,
                        generation = before.generation,
                        elapsedRealtime = captured.elapsedRealtime,
                    )
                }
            } finally {
                frame?.bitmap?.recycle()
            }
        }

    private fun observe(lease: Lease, check: () -> Unit): DeviceObservation {
        val snapshot = guarded(lease, check) { withSnapshot(lease) { fresh, _ -> fresh } }
        check()
        return synchronized(monitor) {
            requireLease(lease)
            val nodes = snapshot.nodes.filter { it.visible }.associateBy { UUID.randomUUID().toString() }
            val result = DeviceObservation(
                id = UUID.randomUUID().toString(),
                packageName = lease.target.packageName,
                windowId = snapshot.window.id,
                generation = lease.generation,
                elapsedRealtime = snapshot.elapsedRealtime,
                nodes = nodes.map { (id, record) -> record.node.copy(id = id, path = record.node.path.toList()) },
                truncated = false,
            )
            observation = SavedObservation(result, snapshot, nodes)
            result
        }
    }

    private fun lease(requested: DeviceTarget): Lease = synchronized(monitor) {
        val active = target ?: throw DeviceFailure("DEVICE_SESSION_INACTIVE")
        if (requested != active) throw DeviceFailure("DEVICE_TARGET_MISMATCH")
        Lease(service ?: throw DeviceFailure("ACCESSIBILITY_DISCONNECTED"), active, currentGeneration, revision)
    }

    private fun renewedLease(previous: Lease): Lease = synchronized(monitor) {
        if (service !== previous.service || target != previous.target || currentGeneration != previous.generation) {
            throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
        }
        previous.copy(revision = revision)
    }

    private fun requireLease(lease: Lease) {
        if (service !== lease.service || target != lease.target || currentGeneration != lease.generation) {
            throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
        }
        if (revision != lease.revision) throw DeviceFailure("OBSERVATION_STALE")
    }

    private fun <T> guarded(lease: Lease, check: () -> Unit, block: () -> T): T {
        check()
        val result = try {
            synchronized(monitor) {
                requireLease(lease)
                val value = try {
                    block()
                } catch (failure: SecurityException) {
                    throw DeviceFailure("ACCESSIBILITY_DENIED")
                }
                requireLease(lease)
                value
            }
        } finally {
            check()
        }
        synchronized(monitor) { requireLease(lease) }
        return result
    }

    private fun invalidateGeneration() {
        currentGeneration++
        revision++
        observation = null
    }

    private fun consumeObservation() {
        observation = null
    }

    private fun <T> withWindow(
        lease: Lease,
        block: (DeviceUiWindow, AccessibilityWindowInfo) -> T,
    ): T {
        val keyguard = lease.service.getSystemService(KeyguardManager::class.java)
            ?: throw DeviceFailure("SCREEN_STATE_UNAVAILABLE")
        val power = lease.service.getSystemService(PowerManager::class.java)
            ?: throw DeviceFailure("SCREEN_STATE_UNAVAILABLE")
        if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked || !power.isInteractive) {
            throw DeviceFailure("SCREEN_LOCKED")
        }
        val windows = lease.service.windows ?: throw DeviceFailure("WINDOW_UNAVAILABLE")
        try {
            if (windows.size > 32) throw DeviceFailure("WINDOW_LIMIT")
            val metadata = windows.map { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                DeviceUiWindow(
                    id = window.id,
                    type = window.type,
                    active = window.isActive,
                    focused = window.isFocused,
                    layer = window.layer,
                    bounds = bounds.deviceRect(),
                    displayId = if (Build.VERSION.SDK_INT >= 30) window.displayId else 0,
                    pictureInPicture = window.isInPictureInPictureMode,
                )
            }
            val selected = DeviceUiPolicy.selectWindow(metadata)
            return block(selected, windows.single { it.id == selected.id })
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun requireForeground(lease: Lease, expected: DeviceUiWindow) {
        withWindow(lease) { fresh, _ ->
            if (expected != fresh) throw DeviceFailure("WINDOW_CHANGED")
        }
    }

    private fun <T> withSnapshot(lease: Lease, block: (Snapshot, AccessibilityNodeInfo) -> T): T =
        withWindow(lease) { selected, window ->
            val root = window.root ?: throw DeviceFailure("UI_TREE_UNAVAILABLE")
            try {
                if (!root.refresh()) throw DeviceFailure("UI_TREE_UNAVAILABLE")
                if (root.packageName?.toString() != lease.target.packageName) {
                    throw DeviceFailure("TARGET_NOT_VISIBLE")
                }
                val budget = DeviceUiBudget()
                val nodes = ArrayList<NodeRecord>()
                fun visit(node: AccessibilityNodeInfo, path: List<Int>) {
                    val count = node.childCount
                    budget.visit(path.size, count)
                    nodes += readNode(node, path, selected, lease.target, budget)
                    repeat(count) { index ->
                        val child = node.getChild(index) ?: throw DeviceFailure("UI_TREE_INCOMPLETE")
                        try {
                            visit(child, path + index)
                        } finally {
                            child.recycle()
                        }
                    }
                }
                visit(root, emptyList())
                if (nodes.none { it.visible && it.semantic }) throw DeviceFailure("CUSTOM_UI_UNSUPPORTED")
                val rotation = lease.service.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation
                    ?: throw DeviceFailure("SCREEN_STATE_UNAVAILABLE")
                requireForeground(lease, selected)
                block(Snapshot(selected, nodes, rotation, SystemClock.elapsedRealtime()), root)
            } finally {
                root.recycle()
            }
        }

    private fun readNode(
        node: AccessibilityNodeInfo,
        path: List<Int>,
        window: DeviceUiWindow,
        target: DeviceTarget,
        budget: DeviceUiBudget,
    ): NodeRecord {
        if (node.windowId != window.id || node.packageName?.toString() != target.packageName) {
            throw DeviceFailure("NODE_SCOPE_MISMATCH")
        }
        val inputType = node.inputType
        if (node.isPassword || DeviceUiPolicy.sensitiveInputType(inputType) ||
            (node.isEditable && inputType == 0) ||
            (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
        ) throw DeviceFailure("SENSITIVE_UI")
        val className = node.className?.toString()?.takeIf { it.length <= 160 }
            ?: throw DeviceFailure("CUSTOM_UI_UNSUPPORTED")
        DeviceUiPolicy.requireKnownClass(className)
        val resourceId = node.viewIdResourceName
        DeviceUiPolicy.requireResourceScope(resourceId, target.packageName)
        val text = budget.read(node.text)
        val description = budget.read(node.contentDescription)
        val semantic = DeviceUiPolicy.requireInspectable(className, node.childCount, !text.isNullOrBlank() || !description.isNullOrBlank())
        val bounds = Rect().also(node::getBoundsInScreen).deviceRect()
        val actions = node.actionList
        if (actions.size > 64) throw DeviceFailure("UI_TREE_LIMIT")
        return NodeRecord(
            node = DeviceNode(
                id = "",
                path = path,
                resourceId = resourceId,
                text = text,
                description = description,
                className = className,
                bounds = bounds,
                clickable = node.isClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                enabled = node.isEnabled,
                checked = if (node.isCheckable) node.isChecked else null,
                selected = node.isSelected,
            ),
            visible = node.isVisibleToUser,
            inputType = inputType,
            actions = actions.map { it.id }.toSet(),
            childCount = node.childCount,
            uniqueId = if (Build.VERSION.SDK_INT >= 33) node.uniqueId?.also {
                if (it.length > 512) throw DeviceFailure("UI_TREE_LIMIT")
            } else null,
            semantic = semantic,
        )
    }

    private fun <T> withNode(root: AccessibilityNodeInfo, path: List<Int>, block: (AccessibilityNodeInfo) -> T): T {
        if (path.isEmpty()) return block(root)
        var current = root
        try {
            for (index in path) {
                if (index < 0 || index >= current.childCount) throw DeviceFailure("NODE_CHANGED")
                val child = current.getChild(index) ?: throw DeviceFailure("NODE_CHANGED")
                if (current !== root) current.recycle()
                current = child
            }
            return block(current)
        } finally {
            if (current !== root) current.recycle()
        }
    }

    private fun actionId(action: String): Int = when (action) {
        "click" -> AccessibilityNodeInfo.ACTION_CLICK
        "scrollForward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        "scrollBackward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        "setText" -> AccessibilityNodeInfo.ACTION_SET_TEXT
        else -> throw DeviceFailure("UNSUPPORTED_ACTION")
    }

    private fun requireSameWindow(before: Snapshot, after: Snapshot) {
        if (before.window != after.window || before.rotation != after.rotation) throw DeviceFailure("WINDOW_CHANGED")
    }

    private fun requireSameScreen(before: Snapshot, after: Snapshot) {
        requireSameWindow(before, after)
        if (before.nodes != after.nodes) throw DeviceFailure("UI_CHANGED")
    }

    @RequiresApi(34)
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun screenshot(lease: Lease, before: Snapshot, check: () -> Unit): ScreenshotFrame =
        suspendCancellableCoroutine { continuation ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    var bitmap: Bitmap? = null
                    try {
                        val frame = screenshot.hardwareBuffer.use { buffer ->
                            check()
                            if (!continuation.isActive) {
                                check()
                                return
                            }
                            guarded(lease, check) {
                                withSnapshot(lease) { fresh, _ -> requireSameScreen(before, fresh) }
                                if (buffer.width <= 0 || buffer.height <= 0 ||
                                    buffer.width.toLong() * buffer.height > 8_388_608L
                                ) throw DeviceFailure("SCREENSHOT_TOO_LARGE")
                                val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    ?: throw DeviceFailure("SCREENSHOT_ENCODING_FAILED")
                                try {
                                    bitmap = hardware.copy(Bitmap.Config.ARGB_8888, false)
                                        ?: throw DeviceFailure("SCREENSHOT_ENCODING_FAILED")
                                } finally {
                                    hardware.recycle()
                                }
                                ScreenshotFrame(bitmap!!, SystemClock.elapsedRealtime())
                            }
                        }
                        check()
                        synchronized(monitor) { requireLease(lease) }
                        continuation.resume(frame, onCancellation = { _, abandoned, _ -> abandoned.bitmap.recycle() })
                        bitmap = null
                    } catch (failure: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    } finally {
                        bitmap?.recycle()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    try {
                        guarded(lease, check) { Unit }
                        if (continuation.isActive) continuation.resumeWithException(DeviceFailure("SCREENSHOT_FAILED"))
                    } catch (failure: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    }
                }
            }
            try {
                guarded(lease, check) {
                    withSnapshot(lease) { fresh, _ -> requireSameScreen(before, fresh) }
                    requireForeground(lease, before.window)
                    lease.service.takeScreenshotOfWindow(before.window.id, lease.service.mainExecutor, callback)
                }
            } catch (failure: Exception) {
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
        }

    private data class Lease(
        val service: AccessibilityService,
        val target: DeviceTarget,
        val generation: Long,
        val revision: Long,
    )

    private data class NodeRecord(
        val node: DeviceNode,
        val visible: Boolean,
        val inputType: Int,
        val actions: Set<Int>,
        val childCount: Int,
        val uniqueId: String?,
        val semantic: Boolean,
    )

    private data class Snapshot(
        val window: DeviceUiWindow,
        val nodes: List<NodeRecord>,
        val rotation: Int,
        val elapsedRealtime: Long,
    )

    private data class SavedObservation(
        val value: DeviceObservation,
        val snapshot: Snapshot,
        val nodes: Map<String, NodeRecord>,
    )

    private data class ScreenshotFrame(val bitmap: Bitmap, val elapsedRealtime: Long)

    private class ImageOutput : OutputStream() {
        private val output = ByteArrayOutputStream()

        override fun write(value: Int) {
            requireCapacity(1)
            output.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            requireCapacity(length)
            output.write(buffer, offset, length)
        }

        fun toByteArray(): ByteArray = output.toByteArray()

        private fun requireCapacity(length: Int) {
            if (length < 0 || length > 16_777_216 - output.size()) throw DeviceFailure("SCREENSHOT_TOO_LARGE")
        }
    }

    private fun Rect.deviceRect(): DeviceRect = DeviceRect(left, top, right, bottom)

    private fun DeviceRect.inside(other: DeviceRect): Boolean =
        right > left && bottom > top && left >= other.left && top >= other.top &&
            right <= other.right && bottom <= other.bottom
}
