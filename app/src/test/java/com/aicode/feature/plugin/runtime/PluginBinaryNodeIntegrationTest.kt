package com.aicode.feature.plugin.runtime

import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginBinaryNodeIntegrationTest {
    @Test(timeout = 60_000)
    fun realSdkRejectsInvalidAuthenticationAndAcceptsOneValidHandshake() = runBlocking<Unit> {
        withPeer { peer ->
            val rejected = peer.channel(rejectedToken = true)
            assertEquals("PLUGIN_IPC_AUTH_FAILED", processFailure { rejected.connect() }.code)
            withTimeout(5_000) { rejected.awaitClosed() }
            assertFalse(rejected.isConnected)
            val before = peer.snapshot()
            assertEquals(0, before.integer("ready"))
            assertEquals(JsonObject(emptyMap()), before["methods"])

            val channel = peer.channel()
            channel.connect()
            channel.connect()
            assertTrue(channel.isConnected)
            val params = buildJsonObject { put("authenticated", true) }
            val result = channel.request("fixture.json", params, timeoutMs = 8_000)
            assertEquals(params, result.meta["result"]!!.jsonObject["params"])
            val after = peer.snapshot()
            assertEquals(1, after.integer("ready"))
            assertEquals(1, after.methodCount("fixture.json"))
            assertEquals(2, peer.connections.get())
            assertEquals(1, peer.closures.get())
        }
    }

    @Test(timeout = 60_000)
    fun realSdkPreservesUnicodeJsonAndJsonResponseLargerThanAChunk() = runBlocking<Unit> {
        withPeer { peer ->
            val channel = peer.channel()
            channel.connect()
            val params = buildJsonObject {
                put("text", "你好，UDS\nquoted: \"value\"")
                put("nested", buildJsonObject { put("enabled", true); put("number", 42) })
                put("values", JsonArray(listOf(JsonPrimitive("雪"), JsonPrimitive(7))))
            }
            val small = channel.request("fixture.json", params, timeoutMs = 8_000)
            assertEquals(buildJsonObject { put("params", params); put("streamId", 1) }, small.meta["result"])
            assertArrayEquals(ByteArray(0), small.payload)

            val large = channel.request("fixture.largeJson", timeoutMs = 8_000)
            assertTrue(large.payload.size > PluginBinaryCodec.DEFAULT_CHUNK_BYTES)
            assertEquals(JsonPrimitive("json"), large.meta["encoding"])
            assertEquals(JsonPrimitive(true), large.meta["streamed"])
            assertEquals(buildJsonObject {
                put("text", "测".repeat(60_000))
                put("nested", buildJsonObject { put("value", "完整 JSON") })
            }, Json.parseToJsonElement(large.payload.toString(Charsets.UTF_8)))
            val counts = peer.snapshot()
            assertEquals(1, counts.methodCount("fixture.json"))
            assertEquals(1, counts.methodCount("fixture.largeJson"))
            assertEquals(JsonArray(emptyList()), counts["errors"])
        }
    }

    @Test(timeout = 60_000)
    fun realSdkReassemblesLargeBinaryRequestsAndHostReassemblesItsResponse() = runBlocking<Unit> {
        withPeer { peer ->
            val channel = peer.channel()
            channel.connect()
            val payload = largePayload()
            val result = channel.request("fixture.binary", payload = payload, timeoutMs = 8_000)
            assertTrue(payload.size > 3 * PluginBinaryCodec.DEFAULT_CHUNK_BYTES)
            assertArrayEquals(payload, result.payload)
            assertEquals(JsonPrimitive(payload.size), result.meta["bytes"])
            assertEquals(JsonPrimitive(sha256(payload)), result.meta["sha256"])
            assertEquals(JsonPrimitive(true), result.meta["streamed"])
            val counts = peer.snapshot()
            assertEquals(1, counts.methodCount("fixture.binary"))
            assertEquals(1, counts.integer("ready"))
            assertEquals(JsonArray(emptyList()), counts["errors"])
        }
    }

    @Test(timeout = 60_000)
    fun realSdkReverseJsonAndChunkedBinaryRequestsUseCapturedHostCallbacksExactlyOnce() = runBlocking<Unit> {
        withPeer { peer ->
            val authority = Any()
            val calls = CopyOnWriteArrayList<HostCall>()
            val releases = AtomicInteger()
            val released = CompletableDeferred<Unit>()
            val hostJson = buildJsonObject { put("source", "宿主 JSON"); put("accepted", true) }
            val channel = peer.channel(snapshot = authority, prepare = { captured, method, params ->
                BinaryHostRequest({}, { payload ->
                    calls += HostCall(captured, method, params, payload.copyOf())
                    if (method == "host.fixture.json") {
                        BinaryResult(buildJsonObject { put("result", hostJson) })
                    } else {
                        val reversed = payload.reversedArray()
                        BinaryResult(buildJsonObject {
                            put("origin", "host")
                            put("sha256", sha256(reversed))
                        }, reversed)
                    }
                }, { if (releases.incrementAndGet() == 2) released.complete(Unit) })
            })
            channel.connect()
            val jsonParams = buildJsonObject { put("case", "reverse-json"); put("text", "保留参数") }
            val json = channel.request("fixture.reverseJson", jsonParams, timeoutMs = 10_000)
            assertEquals(buildJsonObject { put("callback", hostJson) }, json.meta["result"])

            val payload = largePayload()
            val binaryParams = buildJsonObject { put("case", "reverse-binary"); put("size", payload.size) }
            val binary = channel.request("fixture.reverseBinary", binaryParams, payload, timeoutMs = 10_000)
            val expected = payload.reversedArray()
            assertArrayEquals(expected, binary.payload)
            assertEquals(JsonPrimitive(expected.size), binary.meta["bytes"])
            val hostMeta = binary.meta["hostMeta"]!!.jsonObject
            assertEquals(JsonPrimitive("host"), hostMeta["origin"])
            assertEquals(JsonPrimitive(sha256(expected)), hostMeta["sha256"])
            withTimeout(5_000) { released.await() }
            assertEquals(2, calls.size)
            assertEquals(2, releases.get())
            assertSame(authority, calls[0].snapshot)
            assertSame(authority, calls[1].snapshot)
            assertEquals("host.fixture.json", calls[0].method)
            assertEquals(jsonParams, calls[0].params)
            assertArrayEquals(ByteArray(0), calls[0].payload)
            assertEquals("host.fixture.binary", calls[1].method)
            assertEquals(binaryParams, calls[1].params)
            assertArrayEquals(payload, calls[1].payload)
            val counts = peer.snapshot()
            assertEquals(2, counts.integer("callbacks"))
            assertEquals(1, counts.methodCount("fixture.reverseJson"))
            assertEquals(1, counts.methodCount("fixture.reverseBinary"))
            assertEquals(JsonArray(emptyList()), counts["errors"])
        }
    }

    @Test(timeout = 60_000)
    fun realSdkAndHostEventsPreserveNameJsonPayloadAndRawBytes() = runBlocking<Unit> {
        withPeer { peer ->
            val authority = Any()
            val received = CopyOnWriteArrayList<PeerEvent>()
            val arrived = CompletableDeferred<Unit>()
            val channel = peer.channel(snapshot = authority, onEvent = { captured, name, payload, raw ->
                received += PeerEvent(captured, name, payload, raw.copyOf())
                arrived.complete(Unit)
            })
            channel.connect()
            val result = channel.request("fixture.event", timeoutMs = 8_000)
            assertEquals(buildJsonObject { put("emitted", true) }, result.meta["result"])
            withTimeout(5_000) { arrived.await() }
            assertEquals(1, received.size)
            val event = received.single()
            assertSame(authority, event.snapshot)
            assertEquals("fixture.event", event.name)
            assertEquals(buildJsonObject {
                put("text", "SDK 事件"); put("sequence", 7)
                put("nested", buildJsonObject { put("ok", true) })
            }, event.payload)
            assertArrayEquals(byteArrayOf(0, -1, 1, -128), event.raw)

            val hostPayload = buildJsonObject { put("text", "宿主事件"); put("sequence", 8) }
            val hostRaw = byteArrayOf(-1, 0, 127, -128, 2)
            channel.sendEvent("host.event", hostPayload, hostRaw)
            peer.awaitMessage("event-received")
            val counts = peer.snapshot()
            assertEquals(JsonArray(listOf(buildJsonObject {
                put("name", "host.event"); put("payload", hostPayload)
                put("bytes", hostRaw.size); put("sha256", sha256(hostRaw))
            })), counts["events"])
            assertEquals(1, counts.methodCount("fixture.event"))
            assertEquals(1, received.size)
            assertEquals(JsonArray(emptyList()), counts["errors"])
        }
    }

    @Test(timeout = 60_000)
    fun cancellingARealPendingRequestAbortsSdkWorkOnceWithoutReconnectOrReplay() = runBlocking<Unit> {
        withPeer { peer ->
            val channel = peer.channel()
            channel.connect()
            val pending = async { channel.request("fixture.wait", timeoutMs = 15_000) }
            peer.awaitMessage("waiting")
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            withTimeout(5_000) { channel.awaitClosed() }
            peer.awaitMessage("pending-aborted")
            assertEquals("PLUGIN_CANCELLED", processFailure { channel.request("fixture.json") }.code)
            assertEquals("PLUGIN_CANCELLED", processFailure { channel.connect() }.code)
            channel.close()
            val counts = peer.snapshot()
            assertEquals(1, counts.methodCount("fixture.wait"))
            assertEquals(0, counts.methodCount("fixture.json"))
            assertEquals(1, counts.integer("pendingStarted"))
            assertEquals(1, counts.integer("pendingAborted"))
            assertEquals(1, counts.integer("ready"))
            assertEquals(1, counts.integer("closed"))
            assertEquals(1, peer.connections.get())
            assertEquals(1, peer.closures.get())
            assertFalse(channel.isConnected)
            assertTrue(peer.isAlive)
        }
    }

    @Test(timeout = 60_000)
    fun earlyStreamUnsubscribeDeliversOneChunkAndReleasesRealSdkIteratorOnce() = runBlocking<Unit> {
        withPeer { peer ->
            val channel = peer.channel()
            channel.connect()
            val chunks = channel.openStream("fixture.stream", timeoutMs = 15_000).take(1).toList()
            assertEquals(1, chunks.size)
            assertEquals(buildJsonObject { put("index", 0) }, chunks.single().meta)
            assertArrayEquals("first-真实-chunk".toByteArray(Charsets.UTF_8), chunks.single().payload)
            assertFalse(chunks.single().ended)
            withTimeout(5_000) { channel.awaitClosed() }
            peer.awaitMessage("stream-returned")
            assertEquals("PLUGIN_CANCELLED", processFailure { channel.request("fixture.stream") }.code)
            assertEquals("PLUGIN_CANCELLED", processFailure { channel.connect() }.code)
            val counts = peer.snapshot()
            assertEquals(1, counts.methodCount("fixture.stream"))
            assertEquals(1, counts.integer("streamStarted"))
            assertEquals(1, counts.integer("streamYielded"))
            assertEquals(1, counts.integer("streamAborted"))
            assertEquals(1, counts.integer("streamReturned"))
            assertEquals(1, counts.integer("closed"))
            assertEquals(1, peer.connections.get())
            assertEquals(1, peer.closures.get())
            assertFalse(channel.isConnected)
        }
    }

    @Test(timeout = 60_000)
    fun realNodeProcessExitFailsPendingRequestAndNeverReconnectsOrReplaysIt() = runBlocking<Unit> {
        withPeer { peer ->
            val channel = peer.channel()
            channel.connect()
            val pending = async { processFailure { channel.request("fixture.wait", timeoutMs = 15_000) } }
            peer.awaitMessage("waiting")
            peer.command("exit")
            val stopped = peer.awaitMessage("stopped")["counts"]!!.jsonObject
            peer.awaitExit()
            assertFalse(peer.isAlive)
            assertEquals("PLUGIN_EXITED", pending.await().code)
            withTimeout(5_000) { channel.awaitClosed() }
            assertEquals("PLUGIN_EXITED", processFailure { channel.connect() }.code)
            assertEquals("PLUGIN_EXITED", processFailure { channel.request("fixture.wait") }.code)
            channel.close()
            assertEquals(1, stopped.methodCount("fixture.wait"))
            assertEquals(1, stopped.integer("pendingStarted"))
            assertEquals(1, stopped.integer("pendingAborted"))
            assertEquals(1, stopped.integer("ready"))
            assertEquals(1, peer.connections.get())
            assertEquals(1, peer.closures.get())
            assertFalse(channel.isConnected)
        }
    }

    private data class HostCall(val snapshot: Any?, val method: String, val params: JsonObject, val payload: ByteArray)
    private data class PeerEvent(val snapshot: Any?, val name: String, val payload: JsonElement, val raw: ByteArray)

    private suspend fun withPeer(block: suspend (NodePeer) -> Unit) {
        val peer = NodePeer.start()
        var failure: Throwable? = null
        try { block(peer) }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            try { peer.dispose() }
            catch (cleanup: Throwable) { if (failure == null) throw cleanup else failure.addSuppressed(cleanup) }
        }
    }

    private suspend fun processFailure(block: suspend () -> Unit): PluginProcessException {
        try { block() }
        catch (error: PluginProcessException) { return error }
        throw AssertionError("Expected a typed IPC failure")
    }

    private class NodePeer private constructor(private val owned: Path, private val ownedIdentity: Any?, private val process: Process) {
        val connections = AtomicInteger()
        val closures = AtomicInteger()
        val isAlive: Boolean get() = process.isAlive
        private val channels = CopyOnWriteArrayList<PluginBinaryChannel>()
        private val messages = LinkedBlockingQueue<String>(256)
        private val readerFailure = AtomicReference<Throwable?>()
        private val stderrBytes = AtomicInteger()
        private val control = process.outputStream.bufferedWriter(Charsets.UTF_8)
        private val stdoutReader = thread(name = "plugin-ipc-node-stdout", isDaemon = true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    while (true) {
                        val line = input.readLine() ?: break
                        check(messages.offer(line)) { "Fixture notification queue overflow" }
                    }
                }
            } catch (error: Throwable) { readerFailure.compareAndSet(null, error) }
        }
        private val stderrReader = thread(name = "plugin-ipc-node-stderr", isDaemon = true) {
            try {
                process.errorStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        stderrBytes.addAndGet(count)
                    }
                }
            } catch (error: Throwable) { readerFailure.compareAndSet(null, error) }
        }

        fun channel(
            rejectedToken: Boolean = false,
            snapshot: Any? = null,
            prepare: (Any?, String, JsonObject) -> BinaryHostRequest = { _, _, _ ->
                BinaryHostRequest({}, { throw PluginProcessException("FIXTURE_UNEXPECTED_CALLBACK", "Unexpected callback") })
            },
            onEvent: (Any?, String, JsonElement, ByteArray) -> Unit = { _, _, _, _ -> }
        ): PluginBinaryChannel {
            val tokenFile = owned.resolve(if (rejectedToken) "rejected-token" else "token")
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(tokenFile, NOFOLLOW_LINKS))
            val token = Files.readAllBytes(tokenFile).toString(Charsets.UTF_8)
            return PluginBinaryChannel(
                connector = BinaryConnector {
                    connections.incrementAndGet()
                    unixConnection(owned.resolve("s"))
                },
                ipcToken = token,
                captureInvocation = { snapshot },
                prepareRequest = prepare,
                onEvent = onEvent,
                onClosed = { closures.incrementAndGet() },
                handshakeTimeoutMs = 5_000,
                partialTimeoutMs = 5_000
            ).also { channels += it }
        }

        fun command(command: String) {
            control.write(buildJsonObject { put("command", command) }.toString())
            control.newLine()
            control.flush()
        }

        suspend fun awaitMessage(type: String): JsonObject = withContext(Dispatchers.IO) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                readerFailure.get()?.let { throw AssertionError("Fixture notification reader failed", it) }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw AssertionError("Timed out waiting for Node fixture notification: $type")
                val line = messages.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: throw AssertionError("Missing Node fixture notification: $type; alive=${process.isAlive}; stderrBytes=${stderrBytes.get()}")
                val message = Json.parseToJsonElement(line).jsonObject
                if (message["type"] == JsonPrimitive("fatal")) throw AssertionError("Node fixture reported ${message["code"]}")
                if (message["type"] == JsonPrimitive(type)) return@withContext message
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable notification loop")
        }

        suspend fun snapshot(): JsonObject {
            command("snapshot")
            return awaitMessage("snapshot")["counts"]!!.jsonObject
        }

        suspend fun awaitExit() = withContext(Dispatchers.IO) {
            assertTrue("Owned Node fixture did not exit within its deadline", process.waitFor(5, TimeUnit.SECONDS))
            assertEquals("Owned Node fixture exited abnormally", 0, process.exitValue())
        }

        suspend fun dispose() = withContext(NonCancellable) {
            var cleanupFailure: Throwable? = null
            fun record(error: Throwable) {
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
            }
            try {
                channels.forEach { it.close() }
                withTimeout(5_000) { channels.forEach { it.awaitClosed() } }
            } catch (error: Throwable) { record(error) }
            try {
                if (process.isAlive) command("exit")
                awaitExit()
            } catch (error: Throwable) {
                record(error)
                withContext(Dispatchers.IO) {
                    if (process.isAlive) process.destroy()
                    if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
                    if (!process.waitFor(3, TimeUnit.SECONDS)) record(AssertionError("Owned Node process survived forced termination"))
                }
            }
            if (!process.isAlive) {
                try {
                    withContext(Dispatchers.IO) { stdoutReader.join(3_000); stderrReader.join(3_000) }
                    assertFalse("Fixture stdout reader was not released", stdoutReader.isAlive)
                    assertFalse("Fixture stderr reader was not released", stderrReader.isAlive)
                    readerFailure.get()?.let { throw AssertionError("Fixture reader failed", it) }
                    assertEquals("Fixture wrote unexpected stderr bytes", 0, stderrBytes.get())
                } catch (error: Throwable) { record(error) }
                runCatching { control.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                try { removeOwnedDirectory(owned, ownedIdentity) }
                catch (error: Throwable) { record(error) }
            }
            cleanupFailure?.let { throw it }
        }

        companion object {
            suspend fun start(): NodePeer {
                assertEquals("These integration tests require Linux UDS", "Linux", System.getProperty("os.name"))
                val javaVersion = System.getProperty("java.specification.version").substringAfterLast('.').toInt()
                assertTrue("These integration tests require JDK 17 or later", javaVersion >= 17)
                val repo = repositoryRoot()
                val configuredNode = System.getProperty("aicode.pluginIpc.node")
                val node = if (configuredNode.isNullOrBlank()) repo.resolve("app/build/test-runtimes/node-v22.22.1-linux-arm64/bin/node")
                    else Paths.get(configuredNode).toAbsolutePath().normalize()
                assertTrue("Missing executable Node; set test JVM property aicode.pluginIpc.node", Files.isRegularFile(node) && Files.isExecutable(node))
                assertTrue("Missing SDK dist; build plugins/sdk before this integration test", Files.isRegularFile(repo.resolve("plugins/sdk/dist/index.js")))
                assertTrue("Missing SDK IPC dist; build plugins/sdk before this integration test", Files.isRegularFile(repo.resolve("plugins/sdk/dist/ipc.js")))
                val fixture = repo.resolve("app/src/test/resources/plugin-ipc/sdk-uds-peer.cjs")
                assertTrue("Missing real SDK UDS fixture", Files.isRegularFile(fixture))
                val owned = Files.createTempDirectory("aicode-node-ipc-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
                val identity = Files.readAttributes(owned, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
                var peer: NodePeer? = null
                try {
                    assertTrue("Temporary UDS path exceeds the Linux socket boundary", owned.resolve("s").toString().toByteArray(Charsets.UTF_8).size <= 100)
                    val process = ProcessBuilder(node.toString(), fixture.toString(), repo.toString(), owned.toString())
                        .directory(repo.toFile()).start()
                    peer = NodePeer(owned, identity, process)
                    assertEquals(JsonPrimitive(PluginBinaryCodec.DEFAULT_CHUNK_BYTES), peer.awaitMessage("listening")["chunkBytes"])
                    assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(owned.resolve("s"), NOFOLLOW_LINKS))
                    return peer
                } catch (error: Throwable) {
                    try { if (peer != null) peer.dispose() else removeOwnedDirectory(owned, identity) }
                    catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                    throw error
                }
            }

            private fun repositoryRoot(): Path {
                System.getProperty("aicode.pluginIpc.repoRoot")?.takeIf { it.isNotBlank() }?.let {
                    val path = Paths.get(it).toAbsolutePath().normalize()
                    assertTrue("aicode.pluginIpc.repoRoot must identify the repository", Files.isRegularFile(path.resolve("plugins/sdk/package.json")))
                    return path
                }
                var candidate: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
                while (candidate != null) {
                    if (Files.isRegularFile(candidate.resolve("plugins/sdk/package.json"))) return candidate
                    candidate = candidate.parent
                }
                throw AssertionError("Cannot find repository from user.dir; set test JVM property aicode.pluginIpc.repoRoot")
            }

            private fun unixConnection(socketPath: Path): BinarySocketConnection {
                val family = Class.forName("java.net.StandardProtocolFamily").enumConstants
                    .first { (it as Enum<*>).name == "UNIX" } as ProtocolFamily
                val address = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", Path::class.java)
                    .invoke(null, socketPath) as SocketAddress
                val socket = SocketChannel::class.java.getMethod("open", ProtocolFamily::class.java).invoke(null, family) as SocketChannel
                try {
                    socket.configureBlocking(true)
                    socket.connect(address)
                    return object : BinarySocketConnection {
                        override val inputStream = object : InputStream() {
                            override fun read(): Int {
                                val single = ByteArray(1)
                                return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
                            }
                            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                                if (length == 0) 0 else socket.read(ByteBuffer.wrap(bytes, offset, length))
                        }
                        override val outputStream = object : OutputStream() {
                            override fun write(value: Int) { write(byteArrayOf(value.toByte())) }
                            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                val buffer = ByteBuffer.wrap(bytes, offset, length)
                                while (buffer.hasRemaining()) socket.write(buffer)
                            }
                        }
                        override fun close() { socket.close() }
                    }
                } catch (error: Throwable) {
                    socket.close()
                    throw error
                }
            }

            private fun removeOwnedDirectory(owned: Path, identity: Any?) {
                assertTrue("Refusing cleanup after owned directory replacement", Files.isDirectory(owned, NOFOLLOW_LINKS))
                assertTrue("Linux fixture directory identity is unavailable", identity != null)
                assertEquals("Refusing cleanup after owned directory identity changed", identity,
                    Files.readAttributes(owned, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey())
                Files.newDirectoryStream(owned).use { entries ->
                    for (entry in entries) {
                        assertTrue("Unexpected file in owned fixture directory", entry.fileName.toString() in setOf("token", "rejected-token", "s"))
                        assertFalse("Refusing cleanup of a directory created by the fixture", Files.isDirectory(entry, NOFOLLOW_LINKS))
                        Files.delete(entry)
                    }
                }
                Files.delete(owned)
                assertFalse("Owned fixture directory was not removed", Files.exists(owned, NOFOLLOW_LINKS))
            }
        }
    }

    private companion object {
        fun largePayload() = ByteArray(3 * PluginBinaryCodec.DEFAULT_CHUNK_BYTES + 37) { ((it * 31 + 19) and 255).toByte() }
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        fun JsonObject.integer(key: String) = getValue(key).jsonPrimitive.int
        fun JsonObject.methodCount(method: String) = getValue("methods").jsonObject[method]?.jsonPrimitive?.int ?: 0
    }
}
