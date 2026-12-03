package com.aicode.feature.settings.data.remote

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class SponsorCatalogTest {
    @Test
    fun sanitizesEveryActionAndImageUrlAndKeepsDefaultForUsersOnly() {
        val parsed = requireNotNull(SponsorCatalog.parseSponsorCatalog("""
            {"methods":[
                {"id":"unsafe","url":"https://user:secret@127.0.0.1/pay","qrImageUrl":"file:///tmp/qr.png"},
                {"id":"valid","url":"HTTPS://example.test/pay","qrImageUrl":"https://example.test/qr.png"}
            ],"users":[
                {"name":" alice ","url":"javascript:alert(1)","avatar":"https://user@example.test/avatar"},
                {"name":"bob","url":"https://example.test/bob","avatar":"https://example.test/bob.png"},
                {"name":" "}
            ],"unknown":true}
        """.trimIndent()))
        assertEquals(listOf("valid"), parsed.methods.map { it.id })
        assertEquals("https://example.test/pay", parsed.methods.single().url)
        assertEquals("https://example.test/qr.png", parsed.methods.single().qrImageUrl)
        assertEquals(listOf("alice", "bob"), parsed.users.map { it.name })
        assertNull(parsed.users.first().url)
        assertNull(parsed.users.first().avatar)
        assertEquals("https://example.test/bob.png", parsed.users.last().avatar)
        val usersOnly = requireNotNull(SponsorCatalog.parseSponsorCatalog("""{"users":[{"name":"alice"}]}"""))
        assertEquals(SponsorCatalog.DEFAULT_METHODS, usersOnly.methods)
        for (url in listOf("ftp://example.test/a", "https://@example.test", "https://user:pwd@example.test", "https://example.test/a\nb", "https://", "https:example.test", "//example.test")) {
            assertNull(url, sponsorHttpUrl(url))
        }
    }

    @Test
    fun invalidDocumentsAndUtf8OverLimitAreRejected() {
        for (raw in listOf(null, " ", "{not-json", "[]", "{}", """{"methods":[],"users":[]}""")) {
            assertNull(SponsorCatalog.parseSponsorCatalog(raw))
        }
        val oversized = """{"users":[{"name":"${"界".repeat(SponsorCatalog.MAX_JSON_BYTES / 2)}"}]}"""
        assertTrue(oversized.length < SponsorCatalog.MAX_JSON_BYTES)
        assertNull(SponsorCatalog.parseSponsorCatalog(oversized))
    }

    @Test(timeout = 10_000)
    fun triesNextNodeForWrongContentInvalidJsonAndHttpError() = runBlocking {
        val factory = SponsorCallFactory()
        val catalog = SponsorCatalog.create(factory, (1..4).map { "http://127.0.0.1/node$it" })
        val result = async { catalog.fetchLatest() }
        val html = "<html>not a directory</html>".toResponseBody("text/html".toMediaType())
        factory.nextCall().respond(html)
        factory.nextCall().respond("{not-json".toResponseBody("application/json".toMediaType()))
        factory.nextCall().respond("unavailable".toResponseBody(), code = 503)
        val last = factory.nextCall()
        assertTrue(last.request().cacheControl.noCache)
        assertTrue(last.request().cacheControl.noStore)
        last.respond("""{"users":[{"name":"upstream"}]}""".toResponseBody("text/plain; charset=utf-8".toMediaType()))
        assertEquals("upstream", withTimeout(2_000) { result.await() }.getOrThrow().users.single().name)
        assertEquals(4, factory.count.get())
    }

    @Test(timeout = 10_000)
    fun boundedReadRejectsDeclaredAndUnknownOversizeAndClosesBodies() = runBlocking {
        val factory = SponsorCallFactory()
        val limit = SponsorCatalog.MAX_JSON_BYTES
        for ((body, maxRead) in listOf(
            SponsorCountingBody(limit * 3, declaredLength = (limit + 1).toLong()) to 0,
            SponsorCountingBody(limit * 3) to (limit + 8192),
            SponsorCountingBody(100, mediaType = "text/html") to 0
        )) {
            val pending = async { SponsorCatalog.create(factory, listOf("http://127.0.0.1/catalog")).fetchLatest() }
            factory.nextCall().respond(body)
            assertTrue(withTimeout(2_000) { pending.await() }.isFailure)
            assertTrue(body.closed.get())
            assertTrue("Read must stop near the limit", body.bytesRead.get() <= maxRead)
        }
        val prefix = """{"users":[{"name":"exact"}]}""".toByteArray()
        val exact = ByteArray(limit) { ' '.code.toByte() }.also { prefix.copyInto(it) }
        val body = SponsorCountingBody(limit, payload = exact)
        val pending = async { SponsorCatalog.create(factory, listOf("http://127.0.0.1/exact")).fetchLatest() }
        factory.nextCall().respond(body)
        assertEquals("exact", pending.await().getOrThrow().users.single().name)
        assertEquals(limit, body.bytesRead.get())
        assertTrue(body.closed.get())
    }

    @Test(timeout = 10_000)
    fun cancellationWhileWaitingCancelsCallAndClosesLateResponseWithoutTryingNextNode() = runBlocking {
        val factory = SponsorCallFactory()
        val catalog = SponsorCatalog.create(factory, listOf("http://127.0.0.1/one", "http://127.0.0.1/two"))
        val pending = async { catalog.fetchLatest() }
        val call = factory.nextCall()
        pending.cancel(CancellationException("leave page"))
        withTimeout(2_000) { pending.join() }
        assertTrue(call.isCanceled())
        val late = SponsorCountingBody(100)
        call.respond(late)
        assertTrue(late.closed.get())
        assertEquals(0, late.bytesRead.get())
        assertEquals(1, factory.count.get())
        assertTrue(pending.isCancelled)
    }

    @Test(timeout = 10_000)
    fun cancellationDuringBodyReadCancelsTransportAndClosesStream() = runBlocking<Unit> {
        val factory = SponsorCallFactory()
        val catalog = SponsorCatalog.create(factory, listOf("http://127.0.0.1/one", "http://127.0.0.1/two"))
        val pending = async { catalog.fetchLatest() }
        val call = factory.nextCall()
        val body = BlockingBody(call.cancelSignal)
        val callbackFailure = AtomicReference<Throwable?>()
        val thread = Thread {
            try { call.respond(body) } catch (error: Throwable) { callbackFailure.set(error) }
        }.apply { isDaemon = true; start() }
        try {
            withTimeout(2_000) { body.readStarted.await() }
            pending.cancel(CancellationException("refresh replaced"))
            withTimeout(2_000) { pending.join(); body.readClosed.await() }
            assertTrue(call.isCanceled())
            assertTrue(body.closed.get())
            assertEquals(1, factory.count.get())
            assertTrue(pending.isCancelled)
        } finally {
            call.cancel()
            withContext(Dispatchers.IO) { thread.join(2_000) }
        }
        assertFalse(thread.isAlive)
        callbackFailure.get()?.let { throw AssertionError("Mock callback failed", it) }
    }

    @Test
    fun repositoryDataRetainsUpstreamDefaultAndInitialSupporter() {
        val file = listOf(File("data/sponsors.json"), File("../data/sponsors.json")).first { it.isFile }
        val data = requireNotNull(SponsorCatalog.parseSponsorCatalog(file.readText()))
        assertTrue(data.methods.any { it.url == SponsorCatalog.DEFAULT_AFDIAN_URL })
        assertTrue(data.users.any { it.name == "arsnyeon" })
    }

    private class BlockingBody(private val cancelled: CountDownLatch) : ResponseBody() {
        val readStarted = CompletableDeferred<Unit>()
        val readClosed = CompletableDeferred<Unit>()
        val closed = AtomicBoolean()
        private val input = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                readStarted.complete(Unit)
                check(cancelled.await(3, TimeUnit.SECONDS)) { "Call cancellation must unblock the stream" }
                throw IOException("cancelled stream")
            }
            override fun close() { closed.set(true); readClosed.complete(Unit) }
            override fun timeout(): Timeout = Timeout.NONE
        }.buffer()
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = -1L
        override fun source(): BufferedSource = input
    }
}
