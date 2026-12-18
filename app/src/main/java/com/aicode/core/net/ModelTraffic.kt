package com.aicode.core.net

import com.aicode.core.util.FileLogger
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Response

internal object ModelHttpRequest

internal class ModelTraffic(private val now: () -> Long = System::nanoTime) {
    private var route: LoopbackProxy? = null
    private var signal: (() -> Unit)? = null
    private var changing = false
    private val users = mutableSetOf<Any>()
    private val failed = WeakHashMap<Connection, Boolean>()
    private var signalledAt: Long? = null

    @Synchronized
    fun watch(proxy: LoopbackProxy?, onFailure: (() -> Unit)? = null) {
        route = proxy
        signal = onFailure
        changing = false
        users.clear()
        failed.clear()
        signalledAt = null
    }

    @Synchronized
    fun enter(proxy: LoopbackProxy?, token: Any) {
        if (proxy != null && route === proxy && !changing) users.add(token)
    }

    @Synchronized
    fun leave(token: Any) {
        users.remove(token)
    }

    @Synchronized
    fun checkAvailable(proxy: LoopbackProxy?) {
        if (proxy != null && proxy === route && changing) throw ConnectException("Proxy route changing")
    }

    @Synchronized
    fun reserveChange(proxy: LoopbackProxy): Boolean {
        if (proxy !== route || changing || users.isNotEmpty()) return false
        changing = true
        return true
    }

    @Synchronized
    fun endChange(proxy: LoopbackProxy) {
        if (proxy === route) changing = false
    }

    @Synchronized
    fun report(proxy: LoopbackProxy, connection: Connection?) {
        if (route !== proxy || changing || signal == null) return
        // 同一条 HTTP/2 连接上的多个流可能同时失败；握手失败尚无 Connection。
        if (connection != null && failed.put(connection, true) != null) return
        val time = now()
        if (signalledAt?.let { time - it < TimeUnit.SECONDS.toNanos(10) } == true) return
        signalledAt = time
        signal?.invoke()
    }
}

internal class RouteEventListener(private val traffic: ModelTraffic = AppProxy.modelTraffic) : EventListener() {
    private val token = Any()
    private var start = 0L
    private var connecting = 0L
    private var connectMs: Long? = null
    private var connection: Connection? = null
    private var protocol: Protocol? = null
    private var route = "unknown"
    private var local: LoopbackProxy? = null
    private var phase = "request"
    private var accepted = true

    override fun callStart(call: Call) {
        start = System.nanoTime()
    }

    private fun bind(call: Call, proxy: Proxy) {
        local = AppProxy.actualEmbedded(call.request().url, proxy)
        route = when {
            local != null -> "xray_${proxy.type()}"
            proxy.type() == Proxy.Type.DIRECT -> "direct"
            else -> "other_${proxy.type()}"
        }
        if (call.request().tag(ModelHttpRequest::class.java) != null) traffic.enter(local, token)
        accepted = true
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connecting = System.nanoTime()
        connectMs = null
        connection = null
        protocol = null
        phase = "connect"
        bind(call, proxy)
    }

    override fun secureConnectStart(call: Call) { phase = "tls" }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        this.protocol = protocol
        connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connecting)
    }

    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
        connectEnd(call, inetSocketAddress, proxy, protocol)
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        this.connection = connection
        protocol = connection.protocol()
        phase = "exchange"
        bind(call, connection.route().proxy)
        connection.socket().applyTcpKeepAlive()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        phase = "body"
        accepted = response.isSuccessful
    }

    override fun callFailed(call: Call, ioe: IOException) = finish(call, ioe)
    override fun callEnd(call: Call) = finish(call, null)

    private fun finish(call: Call, error: IOException?) {
        traffic.leave(token)
        val canceled = call.isCanceled()
        val fault = error?.transportFault()
        val proxy = local
        if (!canceled && accepted && fault != null && proxy != null && proxy === AppProxy.embedded &&
            call.request().tag(ModelHttpRequest::class.java) != null &&
            (fault != TransportFault.STREAM_CANCEL || protocol == Protocol.HTTP_2)) {
            traffic.report(proxy, connection)
        }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val stage = if (error == null) "callEnd" else "callFailed"
        val connectionId = connection?.let { System.identityHashCode(it).toString(16) } ?: "none"
        FileLogger.i("OkHttp", "call=${System.identityHashCode(call).toString(16)} route=$route connection=$connectionId " +
            "protocol=${protocol ?: "unknown"} phase=$phase stage=$stage canceled=$canceled totalMs=$elapsed" +
            (connectMs?.let { " connectMs=$it" } ?: "") + if (error == null) "" else " fault=${fault ?: "other"}")
    }
}
