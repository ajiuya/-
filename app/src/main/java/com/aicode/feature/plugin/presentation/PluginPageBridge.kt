package com.aicode.feature.plugin.presentation

import android.net.Uri
import android.os.SystemClock
import android.webkit.WebView
import com.aicode.core.util.FileLogger
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.plugin.domain.PluginJson
import com.aicode.feature.plugin.runtime.PluginProcessException
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.FileContextKeyMismatch
import com.aicode.feature.plugin.runtime.pluginDiagnosticCodes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class PluginPageBridge(
    private val webView: WebView,
    private val assets: PluginPageAssets,
    scope: CoroutineScope,
    private val checkCurrent: () -> Unit,
    private val call: suspend (String, JsonObject) -> JsonElement,
    private val onInvalid: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val postReply: (String) -> Unit = { webView.evaluateJavascript(it, null) }
) : AutoCloseable {
    private val requests = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val closed = AtomicBoolean(false)
    private val generation = AtomicLong()
    private class Request(val id: String, val method: String, val params: JsonObject)
    private val admission = Mutex()
    private val actions = Mutex()
    // 只串行到首次挂起；较慢的完整性校验不能使后到的请求抢先进入宿主。
    private val orderedCalls = ioDispatcher.limitedParallelism(1)
    private val busyThrough = mutableMapOf<String, Long>()
    private var received = 0L
    private var inFlight = 0

    fun onMessage(view: WebView, sourceOrigin: Uri, mainFrame: Boolean, message: String) {
        val deadline = SystemClock.elapsedRealtime() + ACTION_WAIT_MS
        if (closed.get() || view !== webView || !mainFrame || !assets.isOrigin(sourceOrigin) ||
            !assets.isEntry(view.url) || message.length > 64 * 1024
        ) return
        if (!requests.isActive || inFlight >= 32) return
        val owner = generation.get()
        val sequence = ++received
        inFlight++
        requests.launch {
            try {
                val request = admission.withLock {
                    if (closed.get()) return@launch
                    val parsed = withContext(ioDispatcher) { parse(message) } ?: return@launch
                    if (closed.get() || generation.get() != owner || !assets.isEntry(view.url)) return@launch
                    busyThrough.values.removeAll { it < sequence }
                    if (parsed.id in busyThrough) return@launch
                    busyThrough[parsed.id] = Long.MAX_VALUE
                    parsed
                }
                try {
                    execute(owner, request, deadline)
                } finally {
                    // 解析期间原调用可能已结束，已收到但尚未解析的同 ID 请求仍是重复请求。
                    busyThrough[request.id] = received
                }
            } finally {
                inFlight--
            }
        }
    }

    private fun parse(message: String): Request? {
        val request = try { PluginJson.parse(message, maxDepth = 32) as? JsonObject } catch (_: Exception) { null } ?: return null
        val id = request["id"] as? JsonPrimitive ?: return null
        if ((!id.isString && (id === JsonNull || id.booleanOrNull != null)) ||
            id.content.isBlank() || id.content.length > 128
        ) return null
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (method.isBlank() || method.length > 128) return null
        return Request(id.content, method, request["params"] as? JsonObject ?: return null)
    }

    private suspend fun execute(owner: Long, request: Request, deadline: Long) {
        val id = request.id
        val method = request.method
        val action = method == "plugin.invoke"
        try {
            val ready = !action || withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                actions.lock(request)
            } != null
            currentCoroutineContext().ensureActive()
            checkOpen(owner)
            if (action && !assets.isEntry(webView.url)) return
            val response = if (!ready) null else withContext(orderedCalls) {
                checkOpen(owner)
                checkCurrent()
                checkOpen(owner)
                ensureActive()
                if (action && SystemClock.elapsedRealtime() >= deadline) return@withContext null
                val result = call(method, request.params)
                checkOpen(owner)
                checkCurrent()
                buildJsonObject { put("ok", true); put("data", result) }
            }
            deliver(owner, id, response ?: error("PLUGIN_BUSY", method, queued = true))
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            invalidate(owner)
        } catch (_: PluginCaptureException) {
            invalidate(owner)
        } catch (failure: PluginProcessException) {
            if (failure.code in STALE_CODES) invalidate(owner)
            else deliver(owner, id, error(failure.code, method))
        } catch (failure: PluginHostException) {
            if (failure.code in STALE_CODES && failure !is FileContextKeyMismatch) invalidate(owner)
            else deliver(owner, id, error(failure.code, method))
        } catch (_: ContainerNotInitializedException) {
            deliver(owner, id, error(ContainerNotInitializedException.CODE, method))
        } catch (_: Exception) {
            deliver(owner, id, error("INTERNAL", method))
        } finally {
            if (action && actions.holdsLock(request)) actions.unlock(request)
        }
    }

    private fun invalidate(owner: Long) {
        if (requests.isActive && !closed.get() && generation.compareAndSet(owner, owner + 1)) {
            requests.coroutineContext.cancelChildren()
            onInvalid()
        }
    }

    private fun checkOpen(owner: Long) {
        if (closed.get() || generation.get() != owner) throw CancellationException("Plugin page is closed")
    }

    private suspend fun deliver(owner: Long, id: String, response: JsonObject) {
        if (!requests.isActive || closed.get() || generation.get() != owner) return
        val script = try {
            withContext(ioDispatcher) { replyScript(id, response).also { checkCurrent() } }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            invalidate(owner)
            return
        } catch (_: Exception) {
            invalidate(owner)
            return
        }
        if (requests.isActive && !closed.get() && generation.get() == owner && assets.isEntry(webView.url)) {
            postReply(script)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        generation.incrementAndGet()
        requests.cancel()
    }

    private suspend fun error(code: String, method: String, queued: Boolean = false): JsonObject {
        if (code in pluginDiagnosticCodes) {
            val stage = if (queued) "queue" else "call"
            withContext(ioDispatcher) {
                runCatching { FileLogger.w("PluginPageBridge", "stage=$stage code=$code") }
            }
        }
        return buildJsonObject {
            put("ok", false)
            put("error", buildJsonObject {
                val safeCode = code.take(80)
                val messageRes = runtimeProblem(code, "", method).messageRes
                put("code", safeCode)
                put("message", if (messageRes == com.aicode.R.string.plugin_error_runtime) {
                    webView.context.getString(com.aicode.R.string.plugin_error_runtime_code, safeCode)
                } else {
                    webView.context.getString(messageRes)
                })
            })
        }
    }

    companion object {
        private const val ACTION_WAIT_MS = 120_000L
        private val STALE_CODES = setOf("STALE_CAPTURE", "CONTENT_CHANGED", "STALE_CONTEXT", "CONTEXT_CHANGED", "PLUGIN_DISABLED", "NOT_INSTALLED")
        internal fun quote(value: String): String = JsonPrimitive(value).toString()
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

        internal fun replyScript(id: String, response: JsonObject): String {
            return "window.__aicodeResolve && window.__aicodeResolve(${quote(id)},${quote(response.toString())});"
        }
    }
}
