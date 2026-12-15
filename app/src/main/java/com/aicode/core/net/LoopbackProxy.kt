package com.aicode.core.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.UUID
import okhttp3.Authenticator
import okhttp3.Credentials

internal class LoopbackProxy private constructor(val httpPort: Int, val socksPort: Int) {
    val username = "local"
    val password = UUID.randomUUID().toString()
    val http = Proxy(Proxy.Type.HTTP, InetSocketAddress(HOST, httpPort))

    val authenticator = Authenticator { route, response ->
        if (route?.proxy != http || response.code != 407 || response.request.header("Proxy-Authorization") != null) {
            null
        } else {
            response.request.newBuilder()
                .header("Proxy-Authorization", Credentials.basic(username, password))
                .build()
        }
    }

    fun environment(noProxy: String): Map<String, String> {
        val authority = "$username:$password@$HOST"
        val httpUrl = "http://$authority:$httpPort"
        val socksUrl = "socks5h://$authority:$socksPort"
        return mapOf(
            "HTTP_PROXY" to httpUrl, "http_proxy" to httpUrl,
            "HTTPS_PROXY" to httpUrl, "https_proxy" to httpUrl,
            "ALL_PROXY" to socksUrl, "all_proxy" to socksUrl,
            "NO_PROXY" to noProxy, "no_proxy" to noProxy
        )
    }

    companion object {
        const val HOST = "127.0.0.1"

        fun allocate(): LoopbackProxy {
            val address = InetAddress.getByName(HOST)
            return ServerSocket(0, 1, address).use { http ->
                ServerSocket(0, 1, address).use { socks -> LoopbackProxy(http.localPort, socks.localPort) }
            }
        }
    }
}
