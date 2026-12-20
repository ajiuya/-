package com.aicode.feature.agent.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.ModelHttpRequest
import com.aicode.core.net.TransportFault
import com.aicode.core.net.transportFault
import kotlinx.coroutines.asContextElement
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.CoroutineContext

private val subagentConnections = ThreadLocal<SubagentHttpPool?>()

internal class SubagentHttpPool : AutoCloseable {
    private var routeId = AppProxy.embedded?.routeId
    private var pool = ConnectionPool(1, 30, TimeUnit.SECONDS)
    val context: CoroutineContext = subagentConnections.asContextElement(this)

    @Synchronized
    fun scopedClient(client: OkHttpClient): OkHttpClient {
        // OkHttp 可在调用动态 ProxySelector 前复用已有连接，不能只清理主池。
        val current = AppProxy.embedded?.routeId
        if (current !== routeId) {
            pool.evictAll()
            pool = ConnectionPool(1, 30, TimeUnit.SECONDS)
            routeId = current
        }
        return client.newBuilder().connectionPool(pool).addNetworkInterceptor { chain ->
            if (current !== AppProxy.embedded?.routeId && client.proxy == null && client.proxySelector === AppProxy.selector) {
                val url = chain.request().url
                val actual = chain.connection()?.route()?.proxy
                val selected = AppProxy.withRequestUrl(url) { AppProxy.selector.select(url.toUri()).single() }
                if (actual != selected || AppProxy.embeddedFor(url) != null && actual !== selected) {
                    throw ProtocolException("Proxy route changed")
                }
            }
            chain.proceed(chain.request())
        }.build()
    }

    @Synchronized
    override fun close() = pool.evictAll()
}

/** Selects a protocol for each new model call. Selecting a transport never submits an extra request. */
internal class ProviderHttpCallFactory(
    private val client: OkHttpClient,
    private val mayRewriteUrl: () -> Boolean = { false },
    private val nanoTime: () -> Long = System::nanoTime
) : Call.Factory {
    private data class Origin(val scheme: String, val host: String, val port: Int, val routeId: Any?) {
        constructor(url: HttpUrl) : this(url.scheme, url.host, url.port, AppProxy.embeddedFor(url)?.routeId)
    }

    private class Cooldown(val origin: Origin, val deadline: Long)

    private val cooldowns = LinkedHashMap<Origin, Cooldown>()
    private val automatic = client.newBuilder()
        .addNetworkInterceptor { chain -> observeExchange(chain) }
        .build()
    private val http1 = client.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .addInterceptor { chain ->
            val cooldown = chain.call().request().tag(Cooldown::class.java)!!
            try {
                chain.proceed(chain.request()).also { response ->
                    if (Origin(response.request.url) != cooldown.origin || response.code == 421 || response.code == 505) {
                        resumeNegotiation(cooldown)
                    }
                }
            } catch (error: IOException) {
                // The endpoint may only accept HTTP/2. Let the next budgeted attempt negotiate again.
                val protocolRejected = generateSequence<Throwable>(error) { it.cause }.take(5).any { cause ->
                    cause is SSLException && cause.message.orEmpty().replace('_', ' ')
                        .contains("no application protocol", ignoreCase = true)
                }
                if (!chain.call().isCanceled() && protocolRejected) resumeNegotiation(cooldown)
                throw error
            }
        }
        .build()

    override fun newCall(request: Request): Call {
        val manageProtocol = request.url.isHttps && !mayRewriteUrl()
        val cooldown = if (manageProtocol) currentCooldown(Origin(request.url)) else null
        val selected = when {
            !manageProtocol -> client
            cooldown != null -> http1
            else -> automatic
        }
        val pool = subagentConnections.get()
        val tagged = request.newBuilder()
            .tag(ModelHttpRequest::class.java, ModelHttpRequest)
            .tag(ModelHttpRequest.Isolated::class.java, if (pool != null) ModelHttpRequest.Isolated else null)
            .tag(Cooldown::class.java, cooldown)
            .build()
        val scoped = pool?.scopedClient(selected) ?: selected
        return scoped.newCall(tagged)
    }

    private fun observeExchange(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val call = chain.call()
        val origin = Origin(request.url)
        // A hook or redirect can send an exchange to a different origin.
        val connection = chain.connection()
        if (!request.url.isHttps || connection?.protocol() != Protocol.HTTP_2 ||
            origin != Origin(call.request().url) ||
            origin.routeId !== AppProxy.actualEmbedded(request.url, connection.route().proxy)?.routeId) return chain.proceed(request)

        val response = try {
            chain.proceed(request)
        } catch (error: IOException) {
            recordFailure(call, origin, error)
            throw error
        }
        if (!response.isSuccessful) return response
        val body = response.body ?: return response
        val monitoredSource = object : ForwardingSource(body.source()) {
            @Volatile private var closedByCaller = false

            override fun close() {
                closedByCaller = true
                super.close()
            }

            override fun read(sink: Buffer, byteCount: Long): Long = try {
                super.read(sink, byteCount)
            } catch (error: IOException) {
                if (!closedByCaller) recordFailure(call, origin, error)
                throw error
            }
        }.buffer()
        return response.newBuilder().body(object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source(): BufferedSource = monitoredSource
        }).build()
    }

    @Synchronized
    private fun resumeNegotiation(cooldown: Cooldown) {
        cooldowns.remove(cooldown.origin, cooldown)
    }

    @Synchronized
    private fun currentCooldown(origin: Origin): Cooldown? {
        val cooldown = cooldowns[origin] ?: return null
        if (cooldown.deadline - nanoTime() > 0) return cooldown
        cooldowns.remove(origin)
        return null
    }

    @Synchronized
    private fun coolDown(origin: Origin) {
        val now = nanoTime()
        cooldowns.entries.removeAll { it.value.deadline - now <= 0 }
        cooldowns.remove(origin)
        cooldowns[origin] = Cooldown(origin, now + COOLDOWN_NANOS)
        if (cooldowns.size > MAX_ORIGINS) cooldowns.remove(cooldowns.keys.first())
    }

    private fun recordFailure(call: Call, origin: Origin, error: IOException) {
        if (call.isCanceled() || origin != Origin(call.request().url)) return
        val fault = error.transportFault()
        if (fault == TransportFault.RESET || (origin.routeId != null && fault == TransportFault.STREAM_CANCEL)) {
            coolDown(origin)
        }
    }

    private companion object {
        val COOLDOWN_NANOS = TimeUnit.MINUTES.toNanos(5)
        const val MAX_ORIGINS = 32
    }
}
