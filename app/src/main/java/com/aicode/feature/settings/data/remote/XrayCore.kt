package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.IOException
import java.util.concurrent.TimeUnit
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

internal fun measureXrayLatency(proxy: LoopbackProxy): Long {
    val client = OkHttpClient.Builder()
        .proxy(proxy.http)
        .proxyAuthenticator(proxy.authenticator)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    val call = client.newCall(Request.Builder().url(AppProxy.PROBE_URL).build())
    val start = System.nanoTime()
    return try {
        call.execute().use { response ->
            if (response.code != 204) throw IOException()
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start).coerceAtLeast(1)
        }
    } finally {
        client.connectionPool.evictAll()
    }
}
