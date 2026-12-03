package com.aicode.feature.plugin.data.index

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginIndexCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = mockk<Context>()
    private val packageManager = mockk<PackageManager>()
    private val settings = mockk<PluginStoreSettingsRepository>()
    private val requests = CopyOnWriteArrayList<String>()
    private val source = PluginIndexSource("fixture", "Fixture", INDEX_URL, false)
    private lateinit var files: File

    @Before fun setUp(): Unit {
        files = temporary.newFolder("files")
        every { context.filesDir } returns files
        every { context.cacheDir } returns temporary.newFolder("cache")
        every { context.packageManager } returns packageManager
        every { context.packageName } returns "com.aicode.test"
        every { packageManager.getPackageInfo("com.aicode.test", 0) } returns PackageInfo().apply { versionName = "1.13.0" }
        every { settings.downloadMirror } returns flowOf("")
    }

    @Test fun indexFreshnessExpiresAtOneHourAndRejectsMissingFutureOrOverflowTimes() {
        val now = TimeUnit.DAYS.toMillis(30)
        val hour = TimeUnit.HOURS.toMillis(1)
        assertTrue(isPluginIndexCacheFresh(now, now))
        assertTrue(isPluginIndexCacheFresh(now - hour + 1, now))
        assertFalse(isPluginIndexCacheFresh(now - hour, now))
        assertFalse(isPluginIndexCacheFresh(now - hour - 1, now))
        assertFalse(isPluginIndexCacheFresh(0, now))
        assertFalse(isPluginIndexCacheFresh(-1, now))
        assertFalse(isPluginIndexCacheFresh(now + 1, now))
        assertFalse(isPluginIndexCacheFresh(1, Long.MAX_VALUE))
        assertFalse(isPluginIndexCacheFresh(Long.MAX_VALUE, Long.MIN_VALUE))
    }

    @Test fun readCachedIndexRejectsMissingEmptyOversizedAndInvalidFilesWithoutHttp(): Unit = runBlocking {
        val client = client { throw IOException("cache reads must not use HTTP") }
        assertNull(client.readCachedIndex(source))
        assertFalse(cacheFile().parentFile.exists())
        for (bytes in listOf(byteArrayOf(), "invalid".toByteArray(), ByteArray(PluginIndexParser.MAX_INDEX_BYTES + 1))) {
            writeCache(bytes, System.currentTimeMillis())
            assertNull(client.readCachedIndex(source))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun freshDiskCacheSkipsHttpAndReportsItsMtimeInsteadOfSourceMetadata(): Unit = runBlocking {
        val modified = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5)
        val cached = writeCache(document("cached").toByteArray(), modified)
        val client = client { throw IOException("fresh cache must not use HTTP") }
        val read = client.readCachedIndex(source)
        assertNotNull(read)
        assertFalse(read!!.stale)
        assertEquals(cached.lastModified(), read.fetchedAt)
        val snapshot = client.fetchIndex(source.copy(lastFetchedAt = 1))
        assertEquals("sample.cached", snapshot.index.plugins.single().id)
        assertFalse(snapshot.stale)
        assertEquals(cached.lastModified(), snapshot.fetchedAt)
        assertTrue(requests.isEmpty())
    }

    @Test fun expiredAndFutureDiskTimesFetchEvenWhenSourceMetadataClaimsFresh(): Unit = runBlocking {
        val client = client { json(document("remote")) }
        val now = System.currentTimeMillis()
        for (modified in listOf(now - TimeUnit.HOURS.toMillis(2), now + TimeUnit.DAYS.toMillis(1))) {
            val cached = writeCache(document("cached").toByteArray(), modified)
            val previous = client.readCachedIndex(source)
            assertNotNull(previous)
            assertTrue(previous!!.stale)
            assertEquals(cached.lastModified(), previous.fetchedAt)
            val snapshot = client.fetchIndex(source.copy(lastFetchedAt = now))
            assertFalse(snapshot.stale)
            assertEquals("sample.remote", snapshot.index.plugins.single().id)
            assertEquals(cached.lastModified(), snapshot.fetchedAt)
            assertTrue(isPluginIndexCacheFresh(snapshot.fetchedAt, System.currentTimeMillis()))
        }
        assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
        assertEquals(listOf(cacheFile().name), cacheFile().parentFile.list()!!.toList())
    }

    @Test fun forcedFetchBypassesFreshDiskCacheAndPublishesValidatedReplacement(): Unit = runBlocking {
        val cached = writeCache(document("cached").toByteArray(), System.currentTimeMillis())
        val client = client { json(document("forced")) }
        val snapshot = client.fetchIndex(source, forceRefresh = true)
        assertFalse(snapshot.stale)
        assertEquals("sample.forced", snapshot.index.plugins.single().id)
        assertEquals(cached.lastModified(), snapshot.fetchedAt)
        assertEquals("sample.forced", client.readCachedIndex(source)!!.index.plugins.single().id)
        assertEquals(listOf(INDEX_URL), requests.toList())
    }

    @Test fun expiredCacheSurvivesNetworkAndValidationFailuresWithoutNewTimestamp(): Unit = runBlocking {
        val old = document("cached").toByteArray()
        val modified = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)
        for (invalidBody in listOf(false, true)) {
            val cached = writeCache(old, modified)
            val client = client { if (invalidBody) json("{broken") else throw IOException("offline") }
            val snapshot = client.fetchIndex(source)
            assertTrue(snapshot.stale)
            assertEquals("sample.cached", snapshot.index.plugins.single().id)
            assertEquals(modified, snapshot.fetchedAt)
            assertEquals(modified, cached.lastModified())
            assertArrayEquals(old, cached.readBytes())
        }
        assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
    }

    @Test fun freshCorruptCacheFetchesButCannotBecomeFallbackIfHttpFails(): Unit = runBlocking {
        val cached = writeCache("{broken".toByteArray(), System.currentTimeMillis())
        val recovered = client { json(document("recovered")) }.fetchIndex(source)
        assertEquals("sample.recovered", recovered.index.plugins.single().id)
        assertFalse(recovered.stale)
        cached.writeText("{broken")
        val client = client { throw IOException("offline") }
        val failure = runCatching { client.fetchIndex(source) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IOException)
        assertNull(client.readCachedIndex(source))
        assertEquals("{broken", cached.readText())
        assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
    }

    @Test fun forcedFailureRetainsGoodCacheButStillReportsRefreshFailure(): Unit = runBlocking {
        val old = document("cached").toByteArray()
        val cached = writeCache(old, System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5))
        val modified = cached.lastModified()
        for (invalidBody in listOf(false, true)) {
            val client = client { if (invalidBody) json("{broken") else throw IOException("offline") }
            val failure = runCatching { client.fetchIndex(source, forceRefresh = true) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is IOException)
            assertArrayEquals(old, cached.readBytes())
            assertEquals(modified, cached.lastModified())
        }
        assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
    }

    @Test fun cancelledIndexRefreshNeverReturnsStaleFallback(): Unit = runBlocking {
        val old = document("cached").toByteArray()
        val cached = writeCache(old, System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2))
        every { settings.downloadMirror } returns flow { throw CancellationException("cancel fixture") }
        val client = client { throw IOException("HTTP must not start") }
        val failure = runCatching { client.fetchIndex(source) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is CancellationException)
        assertArrayEquals(old, cached.readBytes())
        assertEquals(listOf(cached.name), cached.parentFile.list()!!.toList())
        assertTrue(requests.isEmpty())
    }

    @Test fun cancelledCommitCannotOverwriteNewerRefreshOfSameNormalizedCacheKey(): Unit = runBlocking {
        withContext(Dispatchers.IO) {
            val alias = (1..32).map { index -> source.copy(indexUrl = "https://example.invalid/plugins/$index/../index.json") }
                .first { candidate ->
                    PluginIndexSourceRepository.sourceId(candidate.indexUrl) == PluginIndexSourceRepository.sourceId(source.indexUrl) &&
                        (candidate.indexUrl.hashCode() and 15) != (source.indexUrl.hashCode() and 15)
                }
            assertEquals(PluginIndexSourceRepository.sourceId(source.indexUrl), PluginIndexSourceRepository.sourceId(alias.indexUrl))
            val atMove = CompletableDeferred<Unit>()
            val releaseMove = CountDownLatch(1)
            val moveCalls = AtomicInteger()
            val commits = AtomicInteger()
            val startedCalls = AtomicInteger()
            val responses = AtomicInteger()
            val listener = object : EventListener() {
                override fun callStart(call: Call) { startedCalls.incrementAndGet() }
            }
            val client = client(listener) { json(document(if (responses.getAndIncrement() == 0) "old" else "new")) }
            val destination = cacheFile().toPath()
            var older: Deferred<PluginIndexSnapshot>? = null
            var newer: Deferred<PluginIndexSnapshot>? = null
            try {
                mockkStatic(Files::class)
                every { Files.move(any<Path>(), eq(destination), ATOMIC_MOVE, REPLACE_EXISTING) } answers {
                    if (moveCalls.getAndIncrement() == 0) {
                        atMove.complete(Unit)
                        if (!releaseMove.await(5, TimeUnit.SECONDS)) throw IOException("test commit gate timed out")
                    }
                    callOriginal().also { commits.incrementAndGet() }
                }
                val first = async { client.fetchIndex(source, forceRefresh = true) }
                older = first
                withTimeout(5000) { atMove.await() }
                assertEquals(1, startedCalls.get())
                assertFalse(cacheFile().exists())
                first.cancel()
                val second = async(start = CoroutineStart.UNDISPATCHED) { client.fetchIndex(alias, forceRefresh = true) }
                newer = second
                assertEquals("new request must wait until the old commit leaves its lock", 1, startedCalls.get())
                assertFalse(second.isCompleted)
                releaseMove.countDown()
                val refreshed = withTimeout(5000) { second.await() }
                withTimeout(5000) { first.join() }
                assertTrue(first.isCancelled)
                assertEquals(2, commits.get())
                assertEquals("sample.new", refreshed.index.plugins.single().id)
                assertEquals("sample.new", client.readCachedIndex(source)!!.index.plugins.single().id)
                assertEquals("sample.new", PluginIndexParser.parse(cacheFile().readBytes()).plugins.single().id)
                assertEquals("sample.new", client.fetchIndex(source).index.plugins.single().id)
                assertEquals(2, startedCalls.get())
                assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
                assertEquals(listOf(cacheFile().name), cacheFile().parentFile.list()!!.toList())
            } finally {
                releaseMove.countDown()
                try {
                    withContext(NonCancellable) {
                        withTimeout(5000) { older?.cancelAndJoin(); newer?.cancelAndJoin() }
                    }
                } finally { unmockkStatic(Files::class) }
            }
        }
    }

    @Test fun cancellingFirstHttpRequestReleasesIndexLockAndLateResponseCannotReplaceNewCache(): Unit = runBlocking {
        withContext(Dispatchers.IO) {
            writeCache(document("cached").toByteArray(), System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2))
            val atResponse = CompletableDeferred<Unit>()
            val releaseResponse = CountDownLatch(1)
            val oldBodyClosed = CountDownLatch(1)
            val startedCalls = AtomicInteger()
            val responses = AtomicInteger()
            val oldCall = AtomicReference<Call>()
            val listener = object : EventListener() {
                override fun callStart(call: Call) {
                    if (startedCalls.incrementAndGet() == 1) oldCall.set(call)
                }
            }
            val client = client(listener) {
                if (responses.getAndIncrement() != 0) json(document("new"))
                else {
                    atResponse.complete(Unit)
                    if (!releaseResponse.await(5, TimeUnit.SECONDS)) throw IOException("test response gate timed out")
                    object : ResponseBody() {
                        private val input = object : ForwardingSource(Buffer().writeUtf8(document("old"))) {
                            override fun close() {
                                try { super.close() } finally { oldBodyClosed.countDown() }
                            }
                        }.buffer()
                        override fun contentType() = "application/json".toMediaType()
                        override fun contentLength(): Long = -1
                        override fun source() = input
                    }
                }
            }
            val first = async { client.fetchIndex(source, forceRefresh = true) }
            var newer: Deferred<PluginIndexSnapshot>? = null
            try {
                withTimeout(5000) { atResponse.await() }
                val second = async(start = CoroutineStart.UNDISPATCHED) { client.fetchIndex(source, forceRefresh = true) }
                newer = second
                assertEquals(1, startedCalls.get())
                first.cancelAndJoin()
                assertTrue(first.isCancelled)
                assertTrue(oldCall.get().isCanceled())
                assertEquals("sample.new", withTimeout(5000) { second.await() }.index.plugins.single().id)
                releaseResponse.countDown()
                assertTrue(oldBodyClosed.await(5, TimeUnit.SECONDS))
                assertEquals("sample.new", client.readCachedIndex(source)!!.index.plugins.single().id)
                assertEquals("sample.new", PluginIndexParser.parse(cacheFile().readBytes()).plugins.single().id)
                assertEquals("sample.new", client.fetchIndex(source).index.plugins.single().id)
                assertEquals(2, startedCalls.get())
                assertEquals(listOf(INDEX_URL, INDEX_URL), requests.toList())
                assertEquals(listOf(cacheFile().name), cacheFile().parentFile.list()!!.toList())
            } finally {
                releaseResponse.countDown()
                withContext(NonCancellable) {
                    withTimeout(5000) { first.cancelAndJoin(); newer?.cancelAndJoin() }
                }
            }
        }
    }

    private fun cacheFile(): File = File(files, "plugin-index-cache/${PluginIndexSourceRepository.sourceId(INDEX_URL)}.json")
    private fun writeCache(bytes: ByteArray, modified: Long): File = cacheFile().apply {
        parentFile.mkdirs()
        writeBytes(bytes)
        assertTrue(setLastModified(modified))
    }
    private fun document(suffix: String): String = """{"schema_version":1,"plugins":[{"id":"sample.$suffix","name":"$suffix","description":"Fixture","author":"sample","repository":"https://github.com/sample/plugin"}]}"""
    private fun json(text: String): ResponseBody = text.toResponseBody("application/json".toMediaType())
    private fun client(listener: EventListener = EventListener.NONE, reply: (Request) -> ResponseBody): PluginIndexClient {
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            requests += request.url.toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply(request)).build()
        }
        return PluginIndexClient(context, OkHttpClient.Builder().eventListener(listener).addInterceptor(interceptor).build(), settings)
    }

    private companion object {
        const val INDEX_URL = "https://example.invalid/plugins/index.json"
    }
}
