package com.aicode.core.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.aicode.core.util.FileLogger
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ThumbnailCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun isolateCacheAndRejectUnexpectedDecodeWarnings() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } answers {
            throw AssertionError("Unexpected image decode warning: ${secondArg<String>()}", thirdArg<Throwable?>())
        }
        ThumbnailCache.trim(clearAll = true)
    }

    @After
    fun releaseCacheReferencesAndMocks() {
        ThumbnailCache.trim(clearAll = true)
        unmockkObject(FileLogger)
    }

    @Test
    fun sameQualityConsumersShareBitmapAndChargeItsActualAllocation() = runBlocking {
        val file = File.createTempFile("thumbnail-cache-test-", ".png")
        try {
            val original = Bitmap.createBitmap(720, 360, Bitmap.Config.ARGB_8888)
            file.outputStream().use { original.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val before = ThumbnailCache.stats().completedWeight
            val one = async { ThumbnailCache.load(file.absolutePath) }
            val two = async { ThumbnailCache.load(file.absolutePath) }
            val bitmap = requireNotNull(one.await())
            assertSame(bitmap, two.await())
            assertSame(bitmap, ThumbnailCache.peek(file.absolutePath))
            assertTrue(bitmap.width >= THUMBNAIL_MAX_EDGE)
            val allocation = bitmap.asAndroidBitmap().allocationByteCount.toLong()
            assertEquals(allocation + 128L + file.absolutePath.length * 2L,
                ThumbnailCache.stats().completedWeight - before)
            assertFalse(bitmap.asAndroidBitmap().isRecycled)
            assertTrue(ThumbnailCache.stats().entries <= 96)
            assertTrue(ThumbnailCache.stats().completedWeight <= 64L * 1024 * 1024)
        } finally { file.delete() }
    }

    @Test
    fun existingDecodeQualityAndViewerPixelPolicyAreUnchanged() {
        assertEquals(180, THUMBNAIL_MAX_EDGE)
        assertEquals(1024, MARKDOWN_MAX_EDGE)
        assertEquals(4, calculateInSampleSize(720, 360, THUMBNAIL_MAX_EDGE))
        assertEquals(2, calculateInSampleSize(4000, 300, MARKDOWN_MAX_EDGE))
        assertEquals(2, calculateInSampleSize(3000, 3000, 2048, 4_000_000L))
    }

    @Test
    fun halfTrimReducesAllocationBudgetByAccessOrderWithoutRecyclingDeliveredBitmaps() = runBlocking {
        val firstFile = createImage("one.png", 64, 32)
        val secondFile = createImage("two.png", 64, 32)
        val first = requireNotNull(ThumbnailCache.load(firstFile.absolutePath))
        val second = requireNotNull(ThumbnailCache.load(secondFile.absolutePath))
        val firstBitmap = first.asAndroidBitmap()
        val secondBitmap = second.asAndroidBitmap()
        val firstWeight = 128L + firstFile.absolutePath.length * 2L + firstBitmap.allocationByteCount
        val secondWeight = 128L + secondFile.absolutePath.length * 2L + secondBitmap.allocationByteCount
        val before = ThumbnailCache.stats()
        assertEquals(2, before.entries)
        assertEquals(firstWeight + secondWeight, before.completedWeight)
        assertSame(first, ThumbnailCache.peek(firstFile.absolutePath))

        ThumbnailCache.trim(clearAll = false)

        val trimmed = ThumbnailCache.stats()
        assertEquals(1, trimmed.entries)
        assertEquals(firstWeight, trimmed.completedWeight)
        assertTrue(trimmed.completedWeight <= before.completedWeight / 2)
        assertTrue(trimmed.completedWeight < before.completedWeight)
        assertSame(first, ThumbnailCache.peek(firstFile.absolutePath))
        assertNull(ThumbnailCache.peek(secondFile.absolutePath))
        assertFalse(firstBitmap.isRecycled)
        assertFalse(secondBitmap.isRecycled)
        assertEquals(64, firstBitmap.width)
        assertEquals(32, firstBitmap.height)
        assertEquals(64, secondBitmap.width)
        assertEquals(32, secondBitmap.height)
        val reloaded = requireNotNull(ThumbnailCache.load(secondFile.absolutePath))
        assertNotSame(second, reloaded)
        assertNotSame(secondBitmap, reloaded.asAndroidBitmap())
        assertEquals(second.width, reloaded.width)
        assertEquals(second.height, reloaded.height)
        assertSame(reloaded, ThumbnailCache.peek(secondFile.absolutePath))
        assertEquals(2, ThumbnailCache.stats().entries)
        assertEquals(before.completedWeight, ThumbnailCache.stats().completedWeight)
        assertEquals(0, ThumbnailCache.stats().inFlight)
        assertEquals(0, ThumbnailCache.stats().consumers)
        assertFalse(secondBitmap.isRecycled)
    }

    @Test
    fun fullTrimEmptiesBudgetWithoutRecyclingAndSubsequentLoadCreatesANewBitmap() = runBlocking {
        val file = createImage("full.png", 96, 48)
        val delivered = requireNotNull(ThumbnailCache.load(file.absolutePath))
        val bitmap = delivered.asAndroidBitmap()
        val before = ThumbnailCache.stats()
        assertEquals(1, before.entries)
        assertTrue(before.completedWeight > 0L)
        assertSame(delivered, ThumbnailCache.peek(file.absolutePath))

        ThumbnailCache.trim(clearAll = true)
        ThumbnailCache.trim(clearAll = true)

        assertNull(ThumbnailCache.peek(file.absolutePath))
        assertEquals(0, ThumbnailCache.stats().entries)
        assertEquals(0L, ThumbnailCache.stats().completedWeight)
        assertFalse(bitmap.isRecycled)
        assertEquals(96, bitmap.width)
        assertEquals(48, bitmap.height)
        val reloaded = requireNotNull(ThumbnailCache.load(file.absolutePath))
        assertNotSame(delivered, reloaded)
        assertNotSame(bitmap, reloaded.asAndroidBitmap())
        assertEquals(delivered.width, reloaded.width)
        assertEquals(delivered.height, reloaded.height)
        assertSame(reloaded, ThumbnailCache.peek(file.absolutePath))
        assertEquals(1, ThumbnailCache.stats().entries)
        assertEquals(before.completedWeight, ThumbnailCache.stats().completedWeight)
        assertEquals(0, ThumbnailCache.stats().inFlight)
        assertEquals(0, ThumbnailCache.stats().consumers)
        assertFalse(bitmap.isRecycled)
    }

    private fun createImage(name: String, width: Int, height: Int): File {
        val file = temporaryFolder.newFile(name)
        val original = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        original.eraseColor(0xff123456.toInt())
        file.outputStream().use { assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return file
    }
}
