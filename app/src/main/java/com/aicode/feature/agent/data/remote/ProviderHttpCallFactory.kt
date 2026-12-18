package com.aicode.feature.agent.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.ModelHttpRequest
import com.aicode.core.net.TransportFault
import com.aicode.core.net.transportFault
import okhttp3.Call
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
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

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
        val tagged = request.newBuilder().tag(ModelHttpRequest::class.java, ModelHttpRequest).build()
        if (!request.url.isHttps || mayRewriteUrl()) return client.newCall(tagged)
        val cooldown = currentCooldown(Origin(request.url)) ?: return automatic.newCall(tagged)
        return http1.newCall(tagged.newBuilder().tag(Cooldown::class.java, cooldown).build())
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
