package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.aicode.core.ui.MARKDOWN_MAX_EDGE
import com.aicode.core.ui.THUMBNAIL_MAX_EDGE
import com.aicode.feature.settings.data.remote.SponsorCallFactory
import com.aicode.feature.settings.data.remote.SponsorCountingBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBitmapFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class SponsorImageLoaderTest {
    @Test(timeout = 10_000)
    fun sharedImageSurvivesOneConsumerCancellationAndReturnsTheSameSampledBitmap() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val factory = SponsorCallFactory()
            val loader = SponsorImageLoader(scope, factory)
            val first = async(start = CoroutineStart.UNDISPATCHED) { loader.load(URL, THUMBNAIL_MAX_EDGE) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(URL, THUMBNAIL_MAX_EDGE) }
            val call = factory.nextCall()
            first.cancelAndJoin()
            assertFalse(call.isCanceled())
            call.respond(png(720, 360).toResponseBody("image/png".toMediaType()))
            val image = requireNotNull(withTimeout(2_000) { second.await() })
            assertEquals(180, image.width)
            assertEquals(90, image.height)
            assertSame(image, loader.load(URL, THUMBNAIL_MAX_EDGE))
            assertEquals(1, factory.count.get())
            assertFalse(image.asAndroidBitmap().isRecycled)
        } finally { scope.cancel() }
    }

    @Test(timeout = 10_000)
    fun lastConsumerCancellationCancelsTransportAndLateResponseCannotDecodeOrFillCache() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val factory = SponsorCallFactory()
            val decodes = AtomicInteger()
            val loader = SponsorImageLoader(scope, factory) { _, _, _ -> decodes.incrementAndGet(); null }
            val first = async(start = CoroutineStart.UNDISPATCHED) { loader.load(URL, THUMBNAIL_MAX_EDGE) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(URL, THUMBNAIL_MAX_EDGE) }
            val call = factory.nextCall()
            first.cancelAndJoin()
            assertFalse(call.isCanceled())
            second.cancelAndJoin()
            assertTrue(call.isCanceled())
            val late = SponsorCountingBody(100, mediaType = "image/png")
            call.respond(late)
            assertTrue(late.closed.get())
            assertEquals(0, late.bytesRead.get())
            assertEquals(0, decodes.get())
            val retry = async { loader.load(URL, THUMBNAIL_MAX_EDGE) }
            factory.nextCall().respond(byteArrayOf(1, 2, 3).toResponseBody("image/png".toMediaType()))
            assertNull(withTimeout(2_000) { retry.await() })
            assertEquals(2, factory.count.get())
            assertEquals(1, decodes.get())
        } finally { scope.cancel() }
    }

    @Test(timeout = 10_000)
    fun oversizedBodiesAndHtmlAreRejectedBeforeDecodeAndFailedLoadsRemainRetryable() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val factory = SponsorCallFactory()
            val decodes = AtomicInteger()
            val loader = SponsorImageLoader(scope, factory) { _, _, _ -> decodes.incrementAndGet(); null }
            val limit = SponsorImageLoader.MAX_IMAGE_BYTES
            for ((body, maxRead) in listOf(
                SponsorCountingBody(limit * 2, "image/png", (limit + 1).toLong()) to 0,
                SponsorCountingBody(limit * 2, "image/png") to (limit + 8192),
                SponsorCountingBody(100, "text/html") to 0
            )) {
                val image = async { loader.load(URL, MARKDOWN_MAX_EDGE) }
                factory.nextCall().respond(body)
                assertNull(withTimeout(2_000) { image.await() })
                assertTrue(body.closed.get())
                assertTrue(body.bytesRead.get() <= maxRead)
            }
            assertEquals(0, decodes.get())
            assertEquals(3, factory.count.get())
            assertNull(loader.load("https://user:secret@127.0.0.1/image", THUMBNAIL_MAX_EDGE))
            assertNull(loader.load("file:///tmp/image", MARKDOWN_MAX_EDGE))
            assertEquals(3, factory.count.get())
        } finally { scope.cancel() }
    }

    @Test(timeout = 10_000)
    fun imageContentAndPixelCapRejectInvalidOrExtremeImages() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        try {
            val factory = SponsorCallFactory()
            val loader = SponsorImageLoader(scope, factory)
            for (bytes in listOf("not an image".toByteArray(), png(12_000, 1))) {
                val result = async { loader.load(URL, THUMBNAIL_MAX_EDGE) }
                factory.nextCall().respond(bytes.toResponseBody("image/png".toMediaType()))
                assertNull(withTimeout(2_000) { result.await() })
            }
            val qr = async { loader.load(URL, MARKDOWN_MAX_EDGE) }
            factory.nextCall().respond(png(2048, 2048).toResponseBody("image/png".toMediaType()))
            val image = requireNotNull(withTimeout(2_000) { qr.await() })
            assertEquals(1024, image.width)
            assertEquals(1024, image.height)
        } finally {
            scope.cancel()
            ShadowBitmapFactory.setAllowInvalidImageData(true)
        }
    }

    @Test(timeout = 10_000)
    fun byteBudgetEvictsOlderImagesWithoutRecyclingDeliveredBitmaps() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val factory = SponsorCallFactory()
            val loader = SponsorImageLoader(scope, factory)
            val bytes = png(1024, 1024)
            val delivered = ArrayList<androidx.compose.ui.graphics.ImageBitmap>()
            for (index in 1..3) {
                val pending = async { loader.load("$URL/$index", MARKDOWN_MAX_EDGE) }
                factory.nextCall().respond(bytes.toResponseBody("image/png".toMediaType()))
                delivered += requireNotNull(withTimeout(2_000) { pending.await() })
            }
            assertSame(delivered.last(), loader.load("$URL/3", MARKDOWN_MAX_EDGE))
            val firstAgain = async { loader.load("$URL/1", MARKDOWN_MAX_EDGE) }
            factory.nextCall().respond(bytes.toResponseBody("image/png".toMediaType()))
            assertNotSame(delivered.first(), withTimeout(2_000) { firstAgain.await() })
            assertEquals(4, factory.count.get())
            assertTrue(delivered.all { !it.asAndroidBitmap().isRecycled })
        } finally { scope.cancel() }
    }

    @Test(timeout = 10_000)
    fun eitherTrimPreservesSharedFlightAcrossCancellationAndReentryButBlocksRefill() = runBlocking {
        for (clearAll in listOf(false, true)) {
            val factory = SponsorCallFactory()
            val loader = SponsorImageLoader(this, factory)
            loader.registerForMemoryPressure().use {
                fun request() = async(start = CoroutineStart.UNDISPATCHED) { loader.load(URL, THUMBNAIL_MAX_EDGE) }
                val leaving = request()
                val waiting = request()
                val call = factory.nextCall()
                SponsorImageLoader.trimActive(clearAll)
                leaving.cancelAndJoin()
                assertFalse(call.isCanceled())
                val returning = request()
                assertEquals(2, loader.stats().consumers)
                call.respond(png(32, 32).toResponseBody("image/png".toMediaType()))
                val delivered = requireNotNull(withTimeout(2_000) { waiting.await() })
                assertSame(delivered, withTimeout(2_000) { returning.await() })
                assertEquals(0, loader.stats().entries)
                assertEquals(0, loader.stats().inFlight)

                val last = request()
                val abandoned = factory.nextCall()
                SponsorImageLoader.trimActive(clearAll)
                last.cancelAndJoin()
                assertTrue(abandoned.isCanceled())
                val fresh = fetchImage(loader, factory)
                abandoned.respond(png(16, 16).toResponseBody("image/png".toMediaType()))
                assertNotSame(delivered, fresh)
                assertSame(fresh, loader.load(URL, THUMBNAIL_MAX_EDGE))
                assertEquals(3, factory.count.get())
                assertFalse(delivered.asAndroidBitmap().isRecycled)
            }
        }
    }

    @Test(timeout = 10_000)
    fun releasingOnePageClearsItsCacheAndStopsOnlyItsPressureCallbacks() = runBlocking {
        val factory = SponsorCallFactory()
        val first = SponsorImageLoader(this, factory)
        val second = SponsorImageLoader(this, factory)
        val registration = first.registerForMemoryPressure()
        try {
            second.registerForMemoryPressure().use {
                val original = fetchImage(first, factory)
                val other = fetchImage(second, factory)
                assertNotSame(original, other)
                registration.close()
                assertEquals(0L, first.stats().completedWeight)
                assertSame(other, second.load(URL, THUMBNAIL_MAX_EDGE))
                assertFalse(original.asAndroidBitmap().isRecycled)

                val detached = fetchImage(first, factory)
                SponsorImageLoader.trimActive(clearAll = true)
                assertSame(detached, first.load(URL, THUMBNAIL_MAX_EDGE))
                assertEquals(0, second.stats().entries)
                first.registerForMemoryPressure().use {
                    registration.close()
                    assertSame(detached, first.load(URL, THUMBNAIL_MAX_EDGE))
                    fetchImage(second, factory)
                    SponsorImageLoader.trimActive(clearAll = true)
                    assertEquals(0, first.stats().entries)
                    assertEquals(0, second.stats().entries)
                }
            }
        } finally { registration.close() }
    }

    private suspend fun CoroutineScope.fetchImage(loader: SponsorImageLoader, factory: SponsorCallFactory): ImageBitmap {
        val pending = async { loader.load(URL, THUMBNAIL_MAX_EDGE) }
        factory.nextCall().respond(png(32, 32).toResponseBody("image/png".toMediaType()))
        return requireNotNull(withTimeout(2_000) { pending.await() })
    }

    private fun png(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 0, output))
            bitmap.recycle()
            output.toByteArray()
        }
    }

    companion object {
        private const val URL = "http://127.0.0.1/avatar"
    }
}
