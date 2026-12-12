package com.aicode.feature.plugin.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginOverlayPositionRepository
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginPage
import com.aicode.feature.plugin.presentation.PluginPageFileSubscriptions
import com.aicode.feature.plugin.presentation.PluginPageSession
import com.aicode.feature.plugin.runtime.PluginActions
import com.aicode.feature.plugin.runtime.PluginFileWatchApi
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginRuntimeManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

@Singleton
class PluginOverlayManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val plugins: PluginManager,
    private val capabilities: PluginCapabilityRepository,
    private val positions: PluginOverlayPositionRepository,
    private val foreground: AppForegroundMonitor,
    private val gateway: Provider<PluginHostGateway>,
    private val actions: Provider<PluginActions>,
    private val runtime: Provider<PluginRuntimeManager>,
    private val watches: PluginFileWatchApi
) {
    private data class Entry(
        val window: PluginOverlayWindow,
        val capture: PluginCapture,
        val grantToken: String,
        val invocation: PluginInvocationContext,
        val generation: Long
    )
    private val windows = linkedMapOf<String, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = Mutex()
    private val generation = AtomicLong()
    @Volatile private var hasWindows = false
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: true

    init {
        scope.launch {
            foreground.isForeground.collect { value ->
                gate.withLock {
                    closeStaleLocked()
                    windows.values.toList().forEach { entry ->
                        try { entry.window.setForeground(value) }
                        catch (_: Exception) { detachExpected(entry.window.overlayId, entry.window) }
                    }
                }
            }
        }
        scope.launch { plugins.snapshot.collect { closeStale() } }
        scope.launch { capabilities.grants.collect { closeStale() } }
    }

    fun hasOverlays(): Boolean = hasWindows
    fun isAppForeground(): Boolean = foreground.current()
    fun onServiceStarted() = Unit
    fun onServiceStopped() { closeAll() }
    fun onScreenStateChanged(value: Boolean) {
        scope.launch {
            gate.withLock {
                screenOn = value
                closeStaleLocked()
                windows.values.toList().forEach { entry ->
                    try { entry.window.setScreenOn(value) }
                    catch (_: Exception) { detachExpected(entry.window.overlayId, entry.window) }
                }
            }
        }
    }

    suspend fun create(invocation: PluginInvocationContext, params: JsonObject): JsonObject {
        val expectedGeneration = generation.get()
        return gate.withLock {
            withContext(Dispatchers.IO) { invocation.checkIntegrity() }
            capabilities.ensureLoaded()
            gateway.get().requireCapability(invocation, PluginCapability.OVERLAY)
            val token = capabilities.grants.value["${invocation.capture.id}:${PluginCapability.OVERLAY.name}"]?.token
                ?: throw PluginHostException("CAPABILITY_REQUIRED", "Overlay capability is required")
            checkAuthority(invocation.capture, token)
            checkGeneration(expectedGeneration)
            checkSystemPermission()
            val declaration = invocation.capture.content.overlay ?: throw PluginHostException("OVERLAY_NOT_DECLARED", "Overlay was not declared")
            val surfaceId = string(params, "surface", false)
            val surface = (if (surfaceId == null) declaration.surfaces.firstOrNull() else declaration.surfaces.firstOrNull { it.localId == surfaceId })
                ?: throw PluginHostException("SURFACE_NOT_FOUND", "Overlay surface was not declared")
            val width = integer(params, "width", surface.width, 48..720)
            val height = integer(params, "height", surface.height, 48..1200)
            val policy = string(params, "visibilityPolicy", false) ?: "always"
            if (policy !in PluginOverlayPolicy.policies) throw PluginHostException("PARAM_INVALID", "Invalid overlay visibility policy")
            val saved = positions.get(invocation.capture.id, surface.localId)
            var captured: PluginInvocationContext? = null
            var session: PluginPageSession? = null
            var subscriptions: PluginPageFileSubscriptions? = null
            var window: PluginOverlayWindow? = null
            var retained = false
            try {
                val background = gateway.get().captureBackgroundContext(invocation.capture, PluginCapability.OVERLAY, token)
                captured = background
                withContext(Dispatchers.IO) { invocation.checkIntegrity(); background.checkIntegrity() }
                val result = withContext(Dispatchers.Main.immediate) {
                    fun checkWindow() {
                        invocation.checkCurrent()
                        background.checkCurrent()
                        checkAuthority(invocation.capture, token)
                        checkGeneration(expectedGeneration)
                        checkSystemPermission()
                    }
                    checkWindow()
                    windows[surface.key]?.let { entry ->
                        if (isCurrent(entry) && entry.grantToken == token) return@withContext entry.window.describe()
                        detachExpected(surface.key, entry.window)
                    }
                    if (windows.size >= 8 || windows.values.count { it.capture.id == invocation.capture.id } >= 3) throw PluginHostException("OVERLAY_LIMIT", "Overlay limit reached")
                    val density = context.resources.displayMetrics.density
                    val page = PluginPage(surface.pluginId, surface.localId, LocalizedText.single(surface.localId), null, surface.pageFile, "circle", surface.installDir, surface.pluginVersion)
                    val layout = WindowManager.LayoutParams((width * density).toInt(), (height * density).toInt(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = integer(params, "x", saved?.x ?: 0, 0..Int.MAX_VALUE)
                        y = integer(params, "y", saved?.y ?: 0, 0..Int.MAX_VALUE)
                        val point = PluginOverlayPolicy.clamp(x, y, this.width, this.height, context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels)
                        x = point.first; y = point.second
                    }
                    val pageSession = PluginPageSession(context, invocation.capture, page, false, {
                        background.checkCurrent()
                        checkAuthority(invocation.capture, token)
                        checkGeneration(expectedGeneration)
                    }, { method, args ->
                        if (method == "fs.watch" || method == "fs.unwatch") subscriptions?.call(method, args)
                            ?: throw PluginHostException("CONTEXT_CHANGED", "Overlay page closed")
                        else pageCall(background, surface.key, requireNotNull(window), method, args)
                    }, { window?.let { closeExpected(surface.key, it) } })
                    session = pageSession
                    subscriptions = PluginPageFileSubscriptions(watches, background, scope, pageSession::postEvent)
                    val created = PluginOverlayWindow(context, surface.pluginId, surface.key, windowManager, layout, pageSession, surface.draggable, surface.snap, policy, foreground.current(), screenOn,
                        { x, y -> scope.launch(Dispatchers.IO) { positions.save(surface.pluginId, surface.localId, x, y) } },
                        { window?.let { closeExpected(surface.key, it) } },
                        { subscriptions?.setVisible(it) }, {
                            try { subscriptions?.close() } finally { subscriptions = null; background.close() }
                        }, {
                            background.checkCurrent()
                            checkAuthority(invocation.capture, token)
                            checkGeneration(expectedGeneration)
                            checkSystemPermission()
                        })
                    window = created
                    ContextCompat.startForegroundService(context, Intent(context, PluginOverlayService::class.java))
                    checkWindow()
                    windowManager.addView(created, layout)
                    checkWindow()
                    windows[surface.key] = Entry(created, invocation.capture, token, background, expectedGeneration)
                    hasWindows = true
                    pageSession.start()
                    if (windows[surface.key]?.window !== created) throw PluginHostException("PAGE_UNSUPPORTED", "Secure overlay page could not start")
                    checkWindow()
                    created.describe()
                }
                retained = window != null
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SecurityException) {
                if (!Settings.canDrawOverlays(context)) checkSystemPermission()
                throw PluginHostException("OVERLAY_SERVICE_FAILED", "Could not create overlay service: ${failure.javaClass.simpleName}")
            } finally {
                if (!retained) withContext(NonCancellable + Dispatchers.Main.immediate) {
                    val created = window
                    if (created != null) {
                        if (!detachExpected(created.overlayId, created)) {
                            try {
                                if (!created.isDisposed) {
                                    runCatching { windowManager.removeViewImmediate(created) }
                                    created.dispose()
                                }
                            } finally { stopServiceIfEmpty() }
                        }
                    } else {
                        try { subscriptions?.close() }
                        finally {
                            try { session?.close() } finally { captured?.close() }
                        }
                    }
                }
            }
        }
    }

    suspend fun close(invocation: PluginInvocationContext, params: JsonObject): JsonObject = gate.withLock {
        withContext(Dispatchers.Main.immediate) {
            val window = owned(invocation, params, requireSystemPermission = false)
            detachExpected(window.overlayId, window)
            buildJsonObject { put("ok", true) }
        }
    }

    suspend fun update(invocation: PluginInvocationContext, params: JsonObject): JsonObject = gate.withLock {
        withContext(Dispatchers.Main.immediate) {
            val window = owned(invocation, params)
            params["visible"]?.let { window.setVisible((it as? JsonPrimitive)?.booleanOrNull ?: invalid()) }
            params["visibilityPolicy"]?.let { val value = (it as? JsonPrimitive)?.contentOrNull ?: invalid(); if (value !in PluginOverlayPolicy.policies) invalid(); window.setVisibilityPolicy(value) }
            if ("dx" in params || "dy" in params) window.moveBy(number(params, "dx", 0f), number(params, "dy", 0f))
            if ("width" in params || "height" in params) {
                val current = window.describe()
                window.resize(integer(params, "width", (current["width"] as JsonPrimitive).floatOrNull!!.toInt(), 48..720), integer(params, "height", (current["height"] as JsonPrimitive).floatOrNull!!.toInt(), 48..1200))
            }
            window.describe()
        }
    }

    suspend fun postMessage(invocation: PluginInvocationContext, params: JsonObject): JsonObject = gate.withLock {
        withContext(Dispatchers.Main.immediate) {
            owned(invocation, params).postMessage(params["payload"] ?: JsonNull)
            buildJsonObject { put("ok", true) }
        }
    }

    suspend fun revokePermissionAndClosePlugin(pluginId: String): PluginOperationResult = try {
        capabilities.revoke(pluginId, PluginCapability.OVERLAY)
    } finally {
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            gate.withLock { closePluginLocked(pluginId) }
        }
    }

    fun closePlugin(pluginId: String) { scope.launch { gate.withLock { closePluginLocked(pluginId) } } }
    fun closeAll() {
        generation.incrementAndGet()
        scope.launch { gate.withLock { windows.values.toList().forEach { detachExpected(it.window.overlayId, it.window) } } }
    }
    private fun closePluginLocked(pluginId: String) {
        windows.values.filter { it.capture.id == pluginId }.forEach { detachExpected(it.window.overlayId, it.window) }
    }
    private suspend fun closeStale() { gate.withLock { closeStaleLocked() } }
    private fun closeStaleLocked() {
        windows.values.toList().filterNot(::isCurrent).forEach { detachExpected(it.window.overlayId, it.window) }
    }
    private fun isCurrent(entry: Entry): Boolean = try {
        entry.invocation.checkCurrent()
        checkAuthority(entry.capture, entry.grantToken)
        checkGeneration(entry.generation)
        checkSystemPermission()
        true
    } catch (_: Exception) { false }

    private fun closeExpected(id: String, expectedWindow: PluginOverlayWindow) {
        if (Looper.myLooper() == Looper.getMainLooper()) detachExpected(id, expectedWindow)
        else scope.launch { detachExpected(id, expectedWindow) }
    }
    private fun detachExpected(id: String, expectedWindow: PluginOverlayWindow): Boolean {
        if (windows[id]?.window !== expectedWindow) return false
        windows.remove(id)
        hasWindows = windows.isNotEmpty()
        try {
            runCatching { windowManager.removeViewImmediate(expectedWindow) }
            expectedWindow.dispose()
        } finally { stopServiceIfEmpty() }
        return true
    }
    private fun stopServiceIfEmpty() {
        if (windows.isEmpty()) context.stopService(Intent(context, PluginOverlayService::class.java))
    }
    private fun checkAuthority(capture: PluginCapture, token: String) {
        capture.checkActive()
        if (!capabilities.checkGranted(capture, PluginCapability.OVERLAY) ||
            capabilities.grants.value["${capture.id}:${PluginCapability.OVERLAY.name}"]?.token != token) {
            throw PluginHostException("CAPABILITY_REQUIRED", "Overlay capability was revoked")
        }
    }
    private fun checkGeneration(expected: Long) {
        if (generation.get() != expected) throw CancellationException("Overlay service stopped or overlays were closed")
    }
    private fun checkSystemPermission() {
        if (!Settings.canDrawOverlays(context)) throw PluginHostException("OVERLAY_SYSTEM_PERMISSION_MISSING", "System overlay permission is required")
    }
    private fun owned(
        invocation: PluginInvocationContext, params: JsonObject, expectedWindow: PluginOverlayWindow? = null,
        requireSystemPermission: Boolean = true
    ): PluginOverlayWindow {
        invocation.checkCurrent()
        val id = string(params, "overlayId", false) ?: string(params, "surface", false)?.let { "${invocation.capture.id}:$it" } ?: invalid()
        val entry = windows[id] ?: throw PluginHostException("OVERLAY_NOT_FOUND", "Overlay not found")
        if (entry.capture.id != invocation.capture.id) throw PluginHostException("OVERLAY_DENIED", "Overlay belongs to another plugin")
        if (expectedWindow != null && entry.window !== expectedWindow) throw PluginHostException("CONTEXT_CHANGED", "Overlay page closed")
        try {
            entry.invocation.checkCurrent()
            checkAuthority(entry.capture, entry.grantToken)
            checkGeneration(entry.generation)
        } catch (failure: Exception) {
            detachExpected(id, entry.window)
            throw failure
        }
        if (requireSystemPermission) checkSystemPermission()
        return entry.window
    }

    private suspend fun pageCall(invocation: PluginInvocationContext, id: String, expectedWindow: PluginOverlayWindow, method: String, params: JsonObject): JsonElement {
        val local = setOf("overlay.self", "overlay.setDragRegion", "overlay.moveBy", "overlay.resize", "overlay.setVisibilityPolicy", "overlay.close", "ui.close", "ui.overlay", "overlay.postMessage")
        if (method !in local) return actions.get().call(invocation, method, params)
        withContext(Dispatchers.IO) { invocation.checkIntegrity() }
        return gate.withLock {
            withContext(Dispatchers.Main.immediate) {
                val window = owned(invocation, buildJsonObject { put("overlayId", id) }, expectedWindow,
                    requireSystemPermission = method !in setOf("overlay.close", "ui.close"))
                when (method) {
                    "overlay.self" -> window.describe()
                    "overlay.setDragRegion" -> { window.setDragRegion(RectF(number(params, "left", 0f), number(params, "top", 0f), number(params, "left", 0f) + number(params, "width", 0f), number(params, "top", 0f) + number(params, "height", 0f))); JsonNull }
                    "overlay.moveBy" -> { window.moveBy(number(params, "dx", 0f), number(params, "dy", 0f)); JsonNull }
                    "overlay.resize" -> { window.resize(integer(params, "width", 240, 48..720), integer(params, "height", 320, 48..1200), (params["animate"] as? JsonPrimitive)?.booleanOrNull == true, (params["x"] as? JsonPrimitive)?.floatOrNull, (params["y"] as? JsonPrimitive)?.floatOrNull); JsonNull }
                    "overlay.setVisibilityPolicy" -> { val policy = string(params, "policy", true)!!; if (policy !in PluginOverlayPolicy.policies) invalid(); window.setVisibilityPolicy(policy); JsonNull }
                    "overlay.close", "ui.close" -> { detachExpected(id, window); JsonNull }
                    "ui.overlay" -> throw PluginHostException("METHOD_NOT_SUPPORTED", "Overlay surfaces do not host page modals")
                    else -> {
                        val payload = params["payload"] ?: JsonNull
                        val entry = windows.getValue(id)
                        scope.launch(Dispatchers.IO) {
                            try {
                                invocation.checkCurrent()
                                checkAuthority(entry.capture, entry.grantToken)
                                checkGeneration(entry.generation)
                                val process = invocation.capture.content.runtime ?: return@launch
                                runtime.get().invoke(invocation.capture, process, "overlay.message", buildJsonObject { put("overlayId", id); put("payload", payload) }, invocation.runtimeContext(), { name, arguments -> gateway.get().call(invocation, name, arguments) }, method = "ui.invoke")
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { }
                        }
                        JsonNull
                    }
                }
            }
        }
    }
    private fun string(params: JsonObject, key: String, required: Boolean): String? {
        val raw = params[key] ?: return if (required) invalid() else null
        return (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 256 } ?: invalid()
    }
    private fun integer(params: JsonObject, key: String, default: Int, range: IntRange): Int =
        if (key !in params) default else (params[key] as? JsonPrimitive)?.intOrNull?.takeIf { it in range } ?: invalid()
    private fun number(params: JsonObject, key: String, default: Float): Float =
        if (key !in params) default else (params[key] as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() && kotlin.math.abs(it) <= 10000 } ?: invalid()
    private fun invalid(): Nothing = throw PluginHostException("PARAM_INVALID", "Invalid overlay parameters")
}
