package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.isConnectionReset
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import libXray.LibXray
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class XrayProbe(val url: String, val batchSize: Int) {
    LATENCY("http://connectivitycheck.gstatic.com/generate_204", 8),
    ROUTE(AppProxy.PROBE_URL, 5)
}

internal class XrayCore(private val invoke: (String) -> String = { LibXray.invoke(it) }) {
    private fun inbound(proxy: LoopbackProxy, protocol: String, tag: String? = null) = buildJsonObject {
        if (tag != null) put("tag", tag)
        put("listen", LoopbackProxy.HOST)
        put("port", if (protocol == "socks") proxy.socksPort else proxy.httpPort)
        put("protocol", protocol)
        putJsonObject("settings") {
            if (protocol == "socks") {
                put("auth", "password")
                put("udp", false)
            }
            putJsonArray("accounts") {
                addJsonObject {
                    put("user", proxy.username)
                    put("pass", proxy.password)
                }
            }
        }
    }

    fun start(node: XrayNode, proxy: LoopbackProxy) = start(buildJsonObject {
        putJsonObject("log") { put("logLevel", "none") }
        putJsonArray("inbounds") {
            add(inbound(proxy, "http"))
            add(inbound(proxy, "socks"))
        }
        putJsonArray("outbounds") { add(node.outbound()) }
    })

    fun startProbes(nodes: List<XrayNode>, proxies: List<LoopbackProxy>) = start(buildJsonObject {
        putJsonObject("log") { put("logLevel", "none") }
        putJsonArray("inbounds") {
            proxies.forEachIndexed { index, proxy -> add(inbound(proxy, "socks", "in-$index")) }
        }
        putJsonArray("outbounds") {
            // 未命中路由时 Xray 默认使用首个出站，不能误用第一条节点的结果。
            addJsonObject { put("protocol", "blackhole") }
            nodes.forEachIndexed { index, node ->
                add(JsonObject(node.outbound() + ("tag" to JsonPrimitive("out-$index"))))
            }
        }
        putJsonObject("routing") {
            putJsonArray("rules") {
                for (index in nodes.indices) addJsonObject {
                    put("type", "field")
                    putJsonArray("inboundTag") { add(JsonPrimitive("in-$index")) }
                    put("outboundTag", "out-$index")
                }
            }
        }
    })

    private fun start(config: JsonObject) {
        call("runXray", buildJsonObject { put("xrayJson", config.toString()) })
        check(running())
    }

    fun pingBatch(nodes: List<XrayNode>): IntArray {
        require(nodes.size in 1..XrayProbe.ROUTE.batchSize)
        val payload = buildJsonObject {
            put("url", XrayProbe.ROUTE.url)
            put("timeout", BATCH_TIMEOUT_SECONDS)
            putJsonArray("configs") {
                for (node in nodes) addJsonObject {
                    val config = buildJsonObject { putJsonArray("outbounds") { add(node.outbound()) } }
                    put("xrayJson", config.toString())
                }
            }
        }
        val results = call("pingBatch", payload).getValue("results").jsonArray
        check(results.size == nodes.size)
        return IntArray(nodes.size) { index ->
            val item = results[index].jsonObject
            val success = item.getValue("success").jsonPrimitive.boolean
            val delay = item.getValue("delay").jsonPrimitive.int
            // libXray 失败时的 10000 / 11000 是状态码，成功时 0 也是有效毫秒数。
            when {
                success && delay in 0..BATCH_TIMEOUT_SECONDS * 1000 -> delay
                !success && delay == 11_000 -> TIMED_OUT
                else -> FAILED
            }
        }
    }

    fun stop() {
        call("stopXray")
        check(!running())
    }

    fun running() = call("getXrayState").getValue("running").jsonPrimitive.boolean

    private fun call(method: String, payload: JsonObject? = null): JsonObject {
        val request = buildJsonObject {
            put("apiVersion", LibXray.LibXrayAPIVersion)
            put("method", method)
            if (payload != null) put("payload", payload)
        }
        val result = Json.parseToJsonElement(invoke(request.toString())).jsonObject
        // 原生 error 可能含节点字段，不把响应附到异常或日志。
        check(result.getValue("success").jsonPrimitive.boolean)
        return result.getValue("data").jsonObject
    }

    companion object {
        const val BATCH_TIMEOUT_SECONDS = 5
        const val FAILED = -1
        const val TIMED_OUT = -2
        const val BAD_RESPONSE = -3
        const val INTERRUPTED = -4
        const val LISTENER_FAILED = -5
        const val START_FAILED = -6
    }
}

internal fun IOException.isTransientProbeFailure(): Boolean {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(6)
    if (causes.any {
            it is InterruptedIOException || it is ProtocolException || it is CertificateException || it is SSLException ||
                it is SocketException && it.message.orEmpty().contains("auth", ignoreCase = true)
        }) return false
    return causes.any {
        it is ConnectException || it is IOException && it.isConnectionReset() ||
            it is SocketException && it.message.equals("SOCKS: Connection refused", ignoreCase = true)
    }
}

internal suspend fun probeManualLatency(
    proxy: LoopbackProxy,
    deadline: Long,
    maxRetries: Int,
    measure: suspend (LoopbackProxy, Long, XrayProbe) -> Long
): Long {
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remaining <= 0) throw SocketTimeoutException()
        try {
            val latency = measure(proxy, remaining, XrayProbe.LATENCY)
            currentCoroutineContext().ensureActive()
            if (deadline - System.nanoTime() <= 0) throw SocketTimeoutException()
            return latency
        } catch (e: IOException) {
            if (retries >= maxRetries || !e.isTransientProbeFailure()) throw e
            val pause = 200L shl retries++
            if (deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(pause)) throw e
            delay(pause)
        }
    }
}

internal suspend fun measureXrayLatency(
    proxy: LoopbackProxy,
    timeoutMs: Long,
    target: XrayProbe,
    builder: OkHttpClient.Builder = OkHttpClient.Builder()
): Long {
    val client = builder
        .proxy(proxy.socks)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        // 在 OkHttp 对 503 + Retry-After: 0 自动发起后续请求前检查原始响应。
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code != 204) {
                response.close()
                throw ProtocolException()
            }
            response
        }
        .build()
    val request = Request.Builder().url(target.url).header("Cache-Control", "no-cache").build()
    val call = client.newCall(request)
    val start = System.nanoTime()
    return try {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                AppProxy.withProbeAuthentication(proxy) {
                    call.execute().use {
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start).coerceAtLeast(1)
                    }
                }
            })
        }
    } finally {
        client.connectionPool.evictAll()
    }
}
