package com.aicode.feature.plugin.data.index

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginLogoCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = mockk<Context>()
    private val packageManager = mockk<PackageManager>()
    private val settings = mockk<PluginStoreSettingsRepository>()
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var cache: File
    private var width = 1
    private var height = 1

    @Before fun setUp(): Unit {
        every { context.filesDir } returns temporary.newFolder("files")
        cache = temporary.newFolder("cache")
        every { context.cacheDir } returns cache
        every { context.packageManager } returns packageManager
        every { context.packageName } returns "com.aicode.test"
        every { packageManager.getPackageInfo("com.aicode.test", 0) } returns PackageInfo().apply { versionName = "1.13.0" }
        every { settings.downloadMirror } returns flowOf("")
        mockkStatic(BitmapFactory::class)
        every { BitmapFactory.decodeFile(any<String>(), any<BitmapFactory.Options>()) } answers {
            val options = secondArg<BitmapFactory.Options>()
            assertTrue(options.inJustDecodeBounds)
            val valid = File(firstArg<String>()).readBytes().contentEquals(PNG)
            options.outWidth = if (valid) width else -1
            options.outHeight = if (valid) height else -1
            null
        }
    }

    @After fun tearDown() { unmockkStatic(BitmapFactory::class) }

    @Test fun logoFreshnessExpiresAtSevenDaysAndRejectsInvalidOrFutureTimes() {
        val now = TimeUnit.DAYS.toMillis(30)
        val week = TimeUnit.DAYS.toMillis(7)
        assertTrue(isPluginLogoCacheFresh(now, now))
        assertTrue(isPluginLogoCacheFresh(now - week + 1, now))
        assertFalse(isPluginLogoCacheFresh(now - week, now))
        assertFalse(isPluginLogoCacheFresh(now - week - 1, now))
        assertFalse(isPluginLogoCacheFresh(0, now))
        assertFalse(isPluginLogoCacheFresh(-1, now))
        assertFalse(isPluginLogoCacheFresh(now + 1, now))
        assertFalse(isPluginLogoCacheFresh(1, Long.MAX_VALUE))
        assertFalse(isPluginLogoCacheFresh(Long.MAX_VALUE, Long.MIN_VALUE))
    }

    @Test fun freshLogoUsesUrlDigestAndDiskTimeWithoutHttp(): Unit = runBlocking {
        val client = client { throw IOException("fresh logo must not use HTTP") }
        assertNull(client.readPluginLogoCache(LOGO_URL))
        assertFalse(File(cache, "plugin-store-icons").exists())
        val cached = writeLogo(PNG, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
        val entry = client.readPluginLogoCache(LOGO_URL)
        assertNotNull(entry)
        assertTrue(entry!!.isFresh)
        assertEquals(cached, entry.file)
        assertEquals(cached.lastModified(), entry.lastModified)
        assertEquals(64, cached.name.length)
        assertEquals(entry, client.refreshPluginLogo(LOGO_URL))
        assertTrue(requests.isEmpty())
    }

    @Test fun expiredAndFutureLogosRefreshAndPublishFreshAtomicFiles(): Unit = runBlocking {
        val client = client { PNG.toResponseBody("image/png".toMediaType()) }
        val now = System.currentTimeMillis()
        for (modified in listOf(now - TimeUnit.DAYS.toMillis(8), now + TimeUnit.DAYS.toMillis(1))) {
            val cached = writeLogo(PNG, modified)
            val previous = client.readPluginLogoCache(LOGO_URL)
            assertNotNull(previous)
            assertFalse(previous!!.isFresh)
            val updated = client.refreshPluginLogo(LOGO_URL)
            assertNotNull(updated)
            assertTrue(updated!!.isFresh)
            assertEquals(cached.lastModified(), updated.lastModified)
            assertArrayEquals(PNG, updated.file.readBytes())
            assertEquals(listOf(cached.name), cached.parentFile.list()!!.toList())
        }
        assertEquals(listOf(LOGO_URL, LOGO_URL), requests.toList())
    }

    @Test fun staleLegalLogoSurvivesOfflineAndCorruptRefreshWithoutTimestampChange(): Unit = runBlocking {
        val modified = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)
        val cached = writeLogo(PNG, modified)
        for (invalidBody in listOf(false, true)) {
            val client = client { if (invalidBody) "invalid image".toResponseBody() else throw IOException("offline") }
            val entry = client.refreshPluginLogo(LOGO_URL)
            assertNotNull(entry)
            assertFalse(entry!!.isFresh)
            assertEquals(cached, entry.file)
            assertEquals(modified, entry.lastModified)
            assertEquals(modified, cached.lastModified())
            assertArrayEquals(PNG, cached.readBytes())
            assertEquals(listOf(cached.name), cached.parentFile.list()!!.toList())
        }
        assertEquals(listOf(LOGO_URL, LOGO_URL), requests.toList())
    }

    @Test fun corruptCacheIsNeverReturnedAndCanBeRepairedByValidDownload(): Unit = runBlocking {
        val cached = writeLogo("broken".toByteArray(), System.currentTimeMillis())
        val offline = client { throw IOException("offline") }
        assertNull(offline.readPluginLogoCache(LOGO_URL))
        assertNull(offline.refreshPluginLogo(LOGO_URL))
        assertEquals("broken", cached.readText())
        val repaired = client { PNG.toResponseBody() }.refreshPluginLogo(LOGO_URL)
        assertNotNull(repaired)
        assertTrue(repaired!!.isFresh)
        assertArrayEquals(PNG, repaired.file.readBytes())
        assertEquals(listOf(cached.name), cached.parentFile.list()!!.toList())
        assertEquals(listOf(LOGO_URL, LOGO_URL), requests.toList())
    }

    @Test fun imageBoundsRejectZeroOversizedEdgesAndPixelCountWithoutFullDecode(): Unit = runBlocking {
        writeLogo(PNG, System.currentTimeMillis())
        val client = client { throw IOException("bounds checks must not use HTTP") }
        for ((testWidth, testHeight, valid) in listOf(
            Triple(4000, 4000, true), Triple(8192, 1, true), Triple(4000, 4001, false),
            Triple(8193, 1, false), Triple(1, 8193, false), Triple(0, 1, false),
            Triple(1, -1, false), Triple(Int.MAX_VALUE, Int.MAX_VALUE, false)
        )) {
            width = testWidth
            height = testHeight
            assertEquals("$width x $height", valid, client.readPluginLogoCache(LOGO_URL) != null)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun emptyAndOversizedDiskLogosAreRejectedBeforeBitmapDecode(): Unit = runBlocking {
        val cached = writeLogo(byteArrayOf(), System.currentTimeMillis())
        val client = client { throw IOException("cache reads must not use HTTP") }
        assertNull(client.readPluginLogoCache(LOGO_URL))
        RandomAccessFile(cached, "rw").use { it.setLength(MAX_LOGO_BYTES + 1) }
        assertNull(client.readPluginLogoCache(LOGO_URL))
        verify(exactly = 0) { BitmapFactory.decodeFile(any<String>(), any<BitmapFactory.Options>()) }
        assertTrue(requests.isEmpty())
    }

    @Test fun logoTransferEnforcesFiveMiBLimitForKnownAndStreamingLengths(): Unit = runBlocking {
        for (knownLength in listOf(true, false)) {
            val client = client {
                object : ResponseBody() {
                    private val buffer = if (knownLength) Buffer() else Buffer().write(ByteArray((MAX_LOGO_BYTES + 1).toInt()))
                    override fun contentType() = "image/png".toMediaType()
                    override fun contentLength(): Long = if (knownLength) MAX_LOGO_BYTES + 1 else -1
                    override fun source() = buffer
                }
            }
            assertNull(client.refreshPluginLogo(LOGO_URL))
            assertNull(client.readPluginLogoCache(LOGO_URL))
            assertTrue(File(cache, "plugin-store-icons").listFiles()!!.isEmpty())
        }
        verify(exactly = 0) { BitmapFactory.decodeFile(any<String>(), any<BitmapFactory.Options>()) }
        assertEquals(listOf(LOGO_URL, LOGO_URL), requests.toList())
    }

    @Test fun unsafeAndOverlongLogoUrlsNeverReachHttpOrCreateCache(): Unit = runBlocking {
        val client = client { throw IOException("unsafe URL must not use HTTP") }
        for (url in listOf("http://example.invalid/logo.png", "https://user:password@example.invalid/logo.png",
            "https://example.invalid:80/logo.png", "$LOGO_URL#fragment", "$LOGO_URL?${"x".repeat(4096)}")) {
            assertNull(client.readPluginLogoCache(url))
            assertNull(client.refreshPluginLogo(url))
        }
        assertTrue(requests.isEmpty())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun concurrentSameUrlRefreshesShareOneCachedDownload(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = client {
            entered.complete(Unit)
            if (!release.await(5, TimeUnit.SECONDS)) throw IOException("test response gate timed out")
            PNG.toResponseBody()
        }
        val downloads = (1..8).map { async { client.refreshPluginLogo(LOGO_URL) } }
        try {
            withTimeout(5000) { entered.await() }
            assertEquals(1, File(cache, "plugin-store-icons").listFiles()!!.count { it.name.endsWith(".tmp") })
            release.countDown()
            val entries = withTimeout(5000) { downloads.awaitAll() }
            assertTrue(entries.all { it?.isFresh == true })
            assertEquals(1, entries.map { it!!.file }.distinct().size)
            assertEquals(listOf(LOGO_URL), requests.toList())
            assertEquals(listOf(logoFile(LOGO_URL).name), File(cache, "plugin-store-icons").list()!!.toList())
        } finally {
            release.countDown()
            downloads.forEach { it.cancel() }
        }
    }

    @Test fun concurrentDifferentUrlsUseDistinctTemporaryAndPublishedFiles(): Unit = runBlocking {
        val firstStripe = LOGO_URL.hashCode() and 15
        val second = (1..32).map { "$LOGO_URL?v=$it" }.first { (it.hashCode() and 15) != firstStripe }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val client = client {
            entered.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) throw IOException("test response gate timed out")
            PNG.toResponseBody()
        }
        val downloads = listOf(LOGO_URL, second).map { async { client.refreshPluginLogo(it) } }
        try {
            withTimeout(5000) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                }
            }
            val pending = File(cache, "plugin-store-icons").listFiles()!!.filter { it.name.endsWith(".tmp") }
            assertEquals(2, pending.size)
            assertEquals(2, pending.map { it.name }.distinct().size)
            release.countDown()
            val entries = withTimeout(5000) { downloads.awaitAll() }
            assertTrue(entries.all { it?.isFresh == true })
            assertEquals(2, entries.map { it!!.file }.distinct().size)
            assertEquals(setOf(LOGO_URL, second), requests.toSet())
            assertEquals(2, requests.size)
            assertEquals(setOf(logoFile(LOGO_URL).name, logoFile(second).name), File(cache, "plugin-store-icons").list()!!.toSet())
        } finally {
            release.countDown()
            downloads.forEach { it.cancel() }
        }
    }

    @Test fun cancelledStaleLogoRefreshPropagatesAndRemovesExclusiveTemporaryFile(): Unit = runBlocking {
        val modified = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)
        val cached = writeLogo(PNG, modified)
        every { settings.downloadMirror } returns flow { throw CancellationException("cancel fixture") }
        val client = client { throw IOException("HTTP must not start") }
        val failure = runCatching { client.refreshPluginLogo(LOGO_URL) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is CancellationException)
        assertArrayEquals(PNG, cached.readBytes())
        assertEquals(modified, cached.lastModified())
        assertEquals(listOf(cached.name), cached.parentFile.list()!!.toList())
        assertTrue(requests.isEmpty())
    }

    private fun logoFile(url: String): File = File(cache, "plugin-store-icons/" + MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) })
    private fun writeLogo(bytes: ByteArray, modified: Long): File = logoFile(LOGO_URL).apply {
        parentFile.mkdirs()
        writeBytes(bytes)
        assertTrue(setLastModified(modified))
    }
    private fun client(reply: (Request) -> ResponseBody): PluginIndexClient {
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            requests += request.url.toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply(request)).build()
        }
        return PluginIndexClient(context, OkHttpClient.Builder().addInterceptor(interceptor).build(), settings)
    }

    private companion object {
        const val LOGO_URL = "https://example.invalid/logo.png"
        const val MAX_LOGO_BYTES = 5L * 1024 * 1024
        val PNG: ByteArray = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aOuoAAAAASUVORK5CYII=")
    }
}
