package com.aicode.feature.agent.domain.provider

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

internal class KeyRoutingWireFixture(vararg replies: Reply) : Closeable {
    class Reply(
        val body: String,
        val status: Int = 200,
        val streaming: Boolean = false,
        val flushPrefix: String? = null,
        val continueAfterPrefix: CountDownLatch? = null
    ) {
        init {
            require((flushPrefix == null) == (continueAfterPrefix == null))
            require(flushPrefix == null || body.startsWith(flushPrefix))
        }
    }

    class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: JsonObject
    )

    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val recorded = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val failure = AtomicReference<Throwable?>()
    private val responseGates = replies.mapNotNull { it.continueAfterPrefix }
    @Volatile private var activeSocket: Socket? = null
    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    val baseUrl = "http://127.0.0.1:${server.localPort}/"

    private val worker = Thread {
        try {
            var index = 0
            while (!server.isClosed) {
                server.accept().use { socket ->
                    activeSocket = socket
                    socket.soTimeout = 3_000
                    val input = socket.getInputStream().buffered()
                    val start = readLine(input).split(' ')
                    check(start.size >= 2)
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = readLine(input)
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val size = headers["content-length"]?.toInt() ?: 0
                    check(size in 0..1_048_576)
                    val bytes = ByteArray(size)
                    var offset = 0
                    while (offset < size) {
                        val count = input.read(bytes, offset, size - offset)
                        if (count < 0) throw EOFException("Incomplete local request body")
                        offset += count
                    }
                    recorded.add(RecordedRequest(start[0], start[1], headers, JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject))
                    val reply = replies.getOrNull(index++) ?: Reply("{\"error\":{\"message\":\"Unexpected local request\"}}", 500)
                    val payload = reply.body.toByteArray(Charsets.UTF_8)
                    val type = if (reply.streaming) "text/event-stream" else "application/json"
                    val reason = if (reply.status == 200) "OK" else "Rejected"
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 ${reply.status} $reason\r\nContent-Type: $type\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        val prefix = reply.flushPrefix?.toByteArray(Charsets.UTF_8)
                        if (prefix == null) {
                            write(payload)
                            flush()
                        } else {
                            write(payload, 0, prefix.size)
                            flush()
                            check(requireNotNull(reply.continueAfterPrefix).await(2, TimeUnit.SECONDS)) {
                                "Stream content was not consumed before the fixture failure"
                            }
                            write(payload, prefix.size, payload.size - prefix.size)
                            flush()
                        }
                    }
                    activeSocket = null
                }
            }
        } catch (e: SocketException) {
            if (!server.isClosed) failure.set(e)
        } catch (e: Throwable) {
            failure.set(e)
        }
    }.apply { isDaemon = true; name = "key-routing-loopback"; start() }

    fun <T> api(type: Class<T>): T = Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(client)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(type)

    fun requests(): List<RecordedRequest> {
        failure.get()?.let { throw AssertionError("Local HTTP fixture failed", it) }
        return synchronized(recorded) { recorded.toList() }
    }

    override fun close() {
        server.close()
        activeSocket?.close()
        responseGates.forEach { it.countDown() }
        worker.join(2_000)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
        check(!worker.isAlive) { "Local HTTP fixture did not stop" }
        failure.get()?.let { throw AssertionError("Local HTTP fixture failed", it) }
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val next = input.read()
            if (next < 0) throw EOFException("Incomplete local request headers")
            if (next == 10) return line.toString().removeSuffix("\r")
            check(line.length < 65_536)
            line.append(next.toChar())
        }
    }
}
