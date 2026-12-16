package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.domain.model.XrayNode
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import libXray.LibXray
import okhttp3.OkHttpClient
import okhttp3.Request

internal class XrayCore(private val invoke: (String) -> String = { LibXray.invoke(it) }) {
    fun start(node: XrayNode, proxy: LoopbackProxy) {
        val config = buildJsonObject {
            putJsonObject("log") { put("logLevel", "none") }
            putJsonArray("inbounds") {
                for ((protocol, port) in listOf("http" to proxy.httpPort, "socks" to proxy.socksPort)) {
                    addJsonObject {
                        put("listen", LoopbackProxy.HOST)
                        put("port", port)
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
                }
            }
            putJsonArray("outbounds") { add(node.outbound()) }
        }
        call("runXray", config)
        check(running())
    }

    fun stop() {
        call("stopXray")
        check(!running())
    }

    private fun running() = call("getXrayState").getValue("running").jsonPrimitive.boolean

    private fun call(method: String, config: JsonObject? = null): JsonObject {
        val request = buildJsonObject {
            put("apiVersion", LibXray.LibXrayAPIVersion)
            put("method", method)
            if (config != null) putJsonObject("payload") { put("xrayJson", config.toString()) }
        }
        val result = Json.parseToJsonElement(invoke(request.toString())).jsonObject
        // 原生 error 可能含节点字段，不把响应附到异常或日志。
        check(result.getValue("success").jsonPrimitive.boolean)
        return result.getValue("data").jsonObject
    }
}

internal suspend fun measureXrayLatency(
    proxy: LoopbackProxy,
    timeoutMs: Long,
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
    val call = client.newCall(Request.Builder().url(AppProxy.PROBE_URL).build())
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
