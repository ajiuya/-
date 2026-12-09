package com.aicode.feature.plugin.data.index

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import com.aicode.feature.plugin.domain.LocalizedText
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginIndexDownloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = mockk<Context>()
    private val packageManager = mockk<PackageManager>()
    private val settings = mockk<PluginStoreSettingsRepository>()
    private lateinit var cache: File

    @Before fun setUp(): Unit {
        every { context.filesDir } returns temporary.newFolder("files")
        cache = temporary.newFolder("cache")
        every { context.cacheDir } returns cache
        every { context.packageManager } returns packageManager
        every { context.packageName } returns "com.aicode.test"
        every { packageManager.getPackageInfo("com.aicode.test", 0) } returns PackageInfo().apply { versionName = "1.13.0" }
        every { settings.downloadMirror } returns flowOf("")
    }

    @Test fun downloadAcceptsExactly64MiBButRejectsAdvertisedOrStreamedOverflow(): Unit = runBlocking {
        val maximum = 64L * 1024 * 1024
        assertEquals(maximum, PluginIndexClient.MAX_ARCHIVE_BYTES)
        val exactClient = client { generatedBody(maximum) }
        exactClient.download(asset(maximum)).use { downloaded ->
            assertEquals(maximum, downloaded.file.length())
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            downloaded.file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }, downloaded.archiveSha256)
        }
        val advertised = runCatching { exactClient.download(asset(maximum + 1)) }.exceptionOrNull()
        assertTrue(advertised is IOException)
        assertEquals("archive size limit", advertised?.message)
        val oversized = client { generatedBody(maximum + 1) }
        val streamed = runCatching { oversized.download(asset(maximum)) }.exceptionOrNull()
        assertTrue(streamed is IOException)
        assertEquals("response byte limit", streamed?.message)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun progressIsMonotonicWhileStreamingUnknownLengthAndDigestMatchesFile(): Unit = runBlocking {
        val bytes = ByteArray(160 * 1024 + 3) { (it % 251).toByte() }
        val progress = CopyOnWriteArrayList<Pair<Long, Long>>()
        val partialSizes = CopyOnWriteArrayList<Pair<Long, Long>>()
        val client = client { unknownLength(bytes) }
        val asset = asset(bytes.size.toLong())
        val downloaded = client.download(asset) { downloadedBytes, totalBytes ->
            if (downloadedBytes > 0) partialSizes += downloadedBytes to (cache.listFiles()?.singleOrNull()?.length() ?: -1)
            progress += downloadedBytes to totalBytes
        }
        val file = downloaded.file
        downloaded.use {
            assertEquals(asset, it.asset)
            assertEquals(PluginFiles.sha256(bytes), it.archiveSha256)
            assertArrayEquals(bytes, it.file.readBytes())
            assertEquals(PACKAGE_URL, it.downloadUrl)
        }
        assertEquals(0L to bytes.size.toLong(), progress.first())
        assertEquals(bytes.size.toLong() to bytes.size.toLong(), progress.last())
        assertTrue(progress.size > 2)
        assertTrue(progress.zipWithNext().all { (before, after) -> before.first < after.first })
        assertTrue(progress.all { it.second == bytes.size.toLong() && it.first <= it.second })
        assertEquals(progress.size - 1, partialSizes.size)
        assertTrue(partialSizes.all { it.first == it.second })
        assertFalse(file.exists())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun streamingPastAdvertisedAssetSizeFailsBeforePublishingExcessProgress(): Unit = runBlocking {
        val client = client { unknownLength(byteArrayOf(1, 2, 3, 4)) }
        val progress = CopyOnWriteArrayList<Pair<Long, Long>>()
        val failure = runCatching { client.download(asset(3)) { done, total -> progress += done to total } }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IOException)
        assertEquals("response byte limit", failure?.message)
        assertEquals(listOf(0L to 3L), progress.toList())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun zipDisablesCumulativeTimeoutWhileIndexAndReleaseKeep120Seconds(): Unit = runBlocking {
        val configurations = CopyOnWriteArrayList<Pair<String, Triple<Long, Int, Int>>>()
        val client = client { chain ->
            val url = chain.request().url.toString()
            configurations += url to Triple(chain.call().timeout().timeoutNanos(), chain.connectTimeoutMillis(), chain.readTimeoutMillis())
            when (url) {
                INDEX_URL -> """{"schema_version":1,"plugins":[]}""".toResponseBody("application/json".toMediaType())
                RELEASE_URL -> """{"assets":[{"name":"sample.plugin_1.0.0.zip","browser_download_url":"$PACKAGE_URL","size":1}]}""".toResponseBody("application/json".toMediaType())
                PACKAGE_URL -> byteArrayOf(1).toResponseBody()
                else -> throw IOException("unexpected URL: $url")
            }
        }
        client.fetchIndex(PluginIndexSource("fixture", "Fixture", INDEX_URL, false), forceRefresh = true)
        val plugin = PluginIndexPlugin("sample.plugin", LocalizedText.single("Plugin"), LocalizedText.single("Fixture"),
            "sample", "https://github.com/sample/plugin")
        val resolved = client.resolveRelease(plugin)
        client.download(resolved).use { assertEquals(1L, it.file.length()) }
        assertEquals(listOf(
            INDEX_URL to Triple(TimeUnit.SECONDS.toNanos(120), 15_000, 30_000),
            RELEASE_URL to Triple(TimeUnit.SECONDS.toNanos(120), 15_000, 30_000),
            PACKAGE_URL to Triple(0L, 15_000, 30_000)
        ), configurations.toList())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun midStreamCancellationCancelsCallClosesBodyAndRemovesPartialFile(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseProgress = CountDownLatch(1)
        val bodyClosed = CountDownLatch(1)
        val activeCall = AtomicReference<Call>()
        val client = client { chain ->
            activeCall.set(chain.call())
            unknownLength(ByteArray(160 * 1024), bodyClosed)
        }
        val task = async {
            client.download(asset(160L * 1024)) { done, _ ->
                if (done > 0) {
                    started.complete(Unit)
                    if (!releaseProgress.await(5, TimeUnit.SECONDS)) throw IOException("test progress gate timed out")
                }
            }.use { fail("cancelled package must not be delivered") }
        }
        try {
            withTimeout(5000) { started.await() }
            assertTrue(cache.listFiles()!!.single().length() > 0)
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
            assertTrue(activeCall.get().isCanceled())
            assertTrue(cache.listFiles()!!.isEmpty())
            releaseProgress.countDown()
            assertTrue(bodyClosed.await(5, TimeUnit.SECONDS))
            assertTrue(cache.listFiles()!!.isEmpty())
        } finally {
            releaseProgress.countDown()
            task.cancelAndJoin()
        }
    }

    @Test fun cancellationBeforeResponseCannotRecreateDeletedTemporaryFile(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseResponse = CountDownLatch(1)
        val bodyClosed = CountDownLatch(1)
        val activeCall = AtomicReference<Call>()
        val client = client { chain ->
            activeCall.set(chain.call())
            started.complete(Unit)
            if (!releaseResponse.await(5, TimeUnit.SECONDS)) throw IOException("test response gate timed out")
            unknownLength(byteArrayOf(1), bodyClosed)
        }
        val task = async { client.download(asset(1)).use { fail("cancelled package must not be delivered") } }
        try {
            withTimeout(5000) { started.await() }
            assertEquals(1, cache.listFiles()!!.size)
            task.cancelAndJoin()
            assertTrue(activeCall.get().isCanceled())
            assertTrue(cache.listFiles()!!.isEmpty())
            releaseResponse.countDown()
            assertTrue(bodyClosed.await(5, TimeUnit.SECONDS))
            assertTrue(cache.listFiles()!!.isEmpty())
        } finally {
            releaseResponse.countDown()
            task.cancelAndJoin()
        }
    }

    @Test fun promptCancellationDuringResultHandoffRemovesCompletedPackage(): Unit = runBlocking {
        val queued = LinkedBlockingQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queued.add(block) }
        }
        val client = client { byteArrayOf(1, 2, 3).toResponseBody() }
        val task = async(dispatcher + Job(), start = CoroutineStart.UNDISPATCHED) {
            client.download(asset(3)).use { fail("cancelled handoff must not deliver the package") }
        }
        try {
            val resume = queued.poll(5, TimeUnit.SECONDS)
            assertNotNull("completed IO must queue delivery to caller", resume)
            assertArrayEquals(byteArrayOf(1, 2, 3), cache.listFiles()!!.single().readBytes())
            task.cancel(CancellationException("cancel at withContext return"))
            resume!!.run()
            assertTrue(task.isCompleted)
            assertTrue(task.isCancelled)
            assertTrue(cache.listFiles()!!.isEmpty())
        } finally {
            task.cancel()
            while (true) (queued.poll() ?: break).run()
        }
    }

    private fun asset(size: Long) = PluginReleaseAsset("1.0.0", "sample.plugin_1.0.0.zip", PACKAGE_URL, size)
    private fun unknownLength(bytes: ByteArray, closed: CountDownLatch? = null): ResponseBody = object : ResponseBody() {
        private val input = object : ForwardingSource(Buffer().write(bytes)) {
            override fun close() {
                try { super.close() } finally { closed?.countDown() }
            }
        }.buffer()
        override fun contentType() = "application/zip".toMediaType()
        override fun contentLength(): Long = -1
        override fun source() = input
    }
    private fun generatedBody(size: Long): ResponseBody = object : ResponseBody() {
        private val input = object : Source {
            private var remaining = size
            private val zeros = ByteArray(64 * 1024)
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (remaining == 0L) return -1
                val count = minOf(remaining, byteCount, zeros.size.toLong()).toInt()
                sink.write(zeros, 0, count)
                remaining -= count
                return count.toLong()
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        override fun contentType() = "application/zip".toMediaType()
        override fun contentLength(): Long = -1
        override fun source() = input
    }
    private fun client(reply: (Interceptor.Chain) -> ResponseBody): PluginIndexClient {
        val interceptor = Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply(chain)).build()
        }
        val base = OkHttpClient.Builder().connectTimeout(1, TimeUnit.MILLISECONDS).readTimeout(1, TimeUnit.MILLISECONDS)
            .callTimeout(1, TimeUnit.MILLISECONDS).addInterceptor(interceptor).build()
        return PluginIndexClient(context, base, settings)
    }

    private companion object {
        const val INDEX_URL = "https://example.invalid/plugins/index.json"
        const val PACKAGE_URL = "https://example.invalid/sample.plugin_1.0.0.zip"
        const val RELEASE_URL = "https://api.github.com/repos/sample/plugin/releases/latest"
    }
}
