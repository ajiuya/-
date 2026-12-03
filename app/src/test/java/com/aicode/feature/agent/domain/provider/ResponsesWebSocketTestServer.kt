package com.aicode.feature.agent.domain.provider

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class ResponsesWebSocketTestServer(
    private val sseBody: String,
    private val onCreate: (Connection, JsonObject) -> Unit
) : Closeable {
    data class Request(val connectionId: Int, val method: String, val path: String, val headers: Map<String, String>, val body: String)
    data class Create(val connectionId: Int, val payload: JsonObject)

    val requests = CopyOnWriteArrayList<Request>()
    val creates = CopyOnWriteArrayList<Create>()
    val url: String get() = "http://127.0.0.1:${server.localPort}/"
    val handshakeCount: Int get() = requests.count { it.headers["upgrade"].equals("websocket", ignoreCase = true) }
    val httpCount: Int get() = requests.size - handshakeCount

    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 8_000 }
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val closing = AtomicBoolean(false)
    private val failure = AtomicReference<Throwable?>(null)
    private val thread = Thread({
        try {
            repeat(8) { index ->
                if (closing.get()) return@Thread
                server.accept().use { socket ->
                    sockets.add(socket)
                    try {
                        if (!closing.get()) serve(socket, index + 1)
                    } finally {
                        sockets.remove(socket)
                    }
                }
            }
        } catch (error: Throwable) {
            if (!closing.get()) failure.compareAndSet(null, error)
        }
    }, "responses-websocket-test-server").apply { isDaemon = true; start() }

    inner class Connection internal constructor(private val socket: Socket) {
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val output = DataOutputStream(socket.getOutputStream().buffered())
        private val disconnected = CountDownLatch(1)

        fun sendText(text: String) = writeFrame(1, text.toByteArray(StandardCharsets.UTF_8))
        fun sendClose() = writeFrame(8, byteArrayOf(3, -24))
        fun disconnect() = socket.close()
        fun awaitDisconnected(): Boolean = disconnected.await(2, TimeUnit.SECONDS)
        internal fun markDisconnected() = disconnected.countDown()

        internal fun readFrame(): Pair<Int, ByteArray>? {
            val first = input.read()
            if (first == -1) return null
            require(first and 0xf0 == 0x80) { "Fixture requires a complete uncompressed frame" }
            val second = input.readUnsignedByte()
            require(second and 0x80 != 0) { "Client WebSocket frames must be masked" }
            val length = when (val shortLength = second and 0x7f) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> shortLength.toLong()
            }
            require(length in 0..262_144L) { "Fixture frame size exceeded" }
            val mask = ByteArray(4).also(input::readFully)
            val payload = ByteArray(length.toInt()).also(input::readFully)
            payload.indices.forEach { payload[it] = (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
            return (first and 0x0f) to payload
        }

        internal fun writeFrame(opcode: Int, payload: ByteArray) = synchronized(output) {
            require(payload.size <= 262_144)
            output.writeByte(0x80 or opcode)
            when {
                payload.size < 126 -> output.writeByte(payload.size)
                payload.size <= 65_535 -> {
                    output.writeByte(126)
                    output.writeShort(payload.size)
                }
                else -> {
                    output.writeByte(127)
                    output.writeLong(payload.size.toLong())
                }
            }
            output.write(payload)
            output.flush()
        }
    }

    private fun serve(socket: Socket, connectionId: Int) {
        socket.soTimeout = 5_000
        val input = DataInputStream(socket.getInputStream())
        val head = ByteArrayOutputStream()
        var terminator = 0
        for (index in 0 until 16_384) {
            val next = input.readUnsignedByte()
            head.write(next)
            terminator = (terminator shl 8) or next
            if (terminator == 0x0d0a0d0a) break
        }
        require(terminator == 0x0d0a0d0a) { "HTTP headers exceeded fixture limit" }
        val lines = head.toString(StandardCharsets.US_ASCII.name()).split("\r\n")
        val first = lines.first().split(' ')
        require(first.size == 3)
        val headers = lines.drop(1).filter { it.isNotEmpty() }.associate { line ->
            val colon = line.indexOf(':')
            require(colon > 0)
            line.substring(0, colon).lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
        }
        val bodyLength = headers["content-length"]?.toInt() ?: 0
        require(bodyLength in 0..262_144)
        val body = ByteArray(bodyLength).also(input::readFully).toString(StandardCharsets.UTF_8)
        requests.add(Request(connectionId, first[0], first[1], headers, body))
        if (!headers["upgrade"].equals("websocket", ignoreCase = true)) {
            val bytes = sseBody.toByteArray(StandardCharsets.UTF_8)
            socket.getOutputStream().apply {
                write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
                write(bytes)
                flush()
            }
            return
        }
        require(first[0] == "GET" && headers["sec-websocket-version"] == "13")
        require(headers["connection"].orEmpty().contains("upgrade", ignoreCase = true))
        val key = requireNotNull(headers["sec-websocket-key"])
        require(Base64.getDecoder().decode(key).size == 16)
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII)
        ))
        socket.getOutputStream().apply {
            write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
            flush()
        }
        val connection = Connection(socket)
        try {
            repeat(32) {
                val (opcode, payload) = connection.readFrame() ?: return
                when (opcode) {
                    1 -> {
                        val json = JsonParser.parseString(payload.toString(StandardCharsets.UTF_8)).asJsonObject
                        require(json.get("type")?.asString == "response.create")
                        creates.add(Create(connectionId, json))
                        onCreate(connection, json)
                    }
                    8 -> {
                        connection.writeFrame(8, payload)
                        return
                    }
                    9 -> connection.writeFrame(10, payload)
                    10 -> Unit
                    else -> error("Unsupported fixture opcode: $opcode")
                }
            }
            error("WebSocket exceeded fixture frame limit")
        } catch (_: SocketException) {
            Unit
        } finally {
            connection.markDisconnected()
        }
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        server.close()
        sockets.forEach { runCatching { it.close() } }
        thread.join(2_000)
        check(!thread.isAlive) { "WebSocket fixture thread did not stop" }
        failure.get()?.let { throw AssertionError("WebSocket fixture failed", it) }
    }
}
