package com.aicode.core.net

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import okhttp3.Authenticator
import okhttp3.Credentials

internal class LoopbackProxy private constructor(val httpPort: Int, val socksPort: Int) {
    val routeId = Any()
    val username = "local"
    val password = UUID.randomUUID().toString()
    val http = Proxy(Proxy.Type.HTTP, InetSocketAddress(HOST, httpPort))
    val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress(HOST, socksPort))

    suspend fun awaitReady(deadlineNanos: Long) {
        fun remainingMs() = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        fun timeout() = remainingMs().takeIf { it > 0 }?.coerceAtMost(200)?.toInt()
            ?: throw SocketTimeoutException()
        while (remainingMs() > 0) {
            try {
                // 仅协商认证方式，不发送凭据和目标地址，也不触发出站请求。
                Socket(Proxy.NO_PROXY).use { socket ->
                    socket.connect(socks.address(), timeout())
                    socket.getOutputStream().write(byteArrayOf(5, 1, 2))
                    socket.soTimeout = timeout()
                    val input = socket.getInputStream()
                    if (input.read() != 5) throw IOException()
                    socket.soTimeout = timeout()
                    if (input.read() != 2) throw IOException()
                }
                if (httpPort != 0) Socket(Proxy.NO_PROXY).use { it.connect(http.address(), timeout()) }
                return
            } catch (_: IOException) {
                delay(remainingMs().coerceIn(0, 50))
            }
        }
        throw SocketTimeoutException()
    }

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

        // 端口 0 不能监听，恢复期间不把流量交给旧端口的下一位占用者。
        val unavailable: LoopbackProxy by lazy { LoopbackProxy(0, 0) }

        fun allocate(): LoopbackProxy {
            val address = InetAddress.getByName(HOST)
            return ServerSocket(0, 1, address).use { http ->
                ServerSocket(0, 1, address).use { socks -> LoopbackProxy(http.localPort, socks.localPort) }
            }
        }

        fun allocateProbes(count: Int): List<LoopbackProxy> {
            val address = InetAddress.getByName(HOST)
            val listeners = mutableListOf<ServerSocket>()
            return try {
                // 选齐整批端口后再释放，避免系统在同一批内重复分配刚关闭的端口。
                repeat(count) { listeners += ServerSocket(0, 1, address) }
                listeners.map { LoopbackProxy(0, it.localPort) }
            } finally {
                listeners.forEach { it.close() }
            }
        }
    }
}
