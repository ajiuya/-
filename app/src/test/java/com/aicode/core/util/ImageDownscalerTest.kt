package com.aicode.core.util

import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageDownscalerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun imageWithinLimitKeepsItsSize() {
        assertEquals(1200 to 800, ImageDownscaler.fitWithin(1200, 800))
    }

    @Test
    fun longEdgeIsScaledDownKeepingAspectRatio() {
        assertEquals(1568 to 1176, ImageDownscaler.fitWithin(4000, 3000))
        assertEquals(1176 to 1568, ImageDownscaler.fitWithin(3000, 4000))
    }

    @Test
    fun extremeAspectRatioNeverCollapsesToZero() {
        assertEquals(1568 to 1, ImageDownscaler.fitWithin(100_000, 10))
    }

    @Test
    fun missingEmptyAndDirectorySourcesReturnNullWithoutRemovingAnything() {
        val missing = File(temporary.root, "missing.jpg")
        val empty = temporary.newFile("empty.jpg")
        val directory = temporary.newFolder("folder.jpg")
        for (file in listOf(missing, empty, directory)) {
            assertNull(ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT))
        }
        assertTrue(empty.isFile)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun gifFallbackAcceptsFiveMiBMinusOneAndExactButRejectsPlusOne() {
        val file = temporary.newFile("animation.gif")
        for (size in listOf(UPLOAD_LIMIT - 1, UPLOAD_LIMIT, UPLOAD_LIMIT + 1)) {
            RandomAccessFile(file, "rw").use { it.setLength(size) }
            val result = ImageDownscaler.downscaleFile(file, "image/gif", UPLOAD_LIMIT, SOURCE_LIMIT)
            if (size > UPLOAD_LIMIT) assertNull(result) else {
                assertEquals("image/gif", result?.mimeType)
                assertEquals(size, result?.bytes?.size?.toLong())
            }
            assertEquals(size, file.length())
        }
    }

    @Test
    fun fallbackBoundsActualReadEvenWhenFileLengthUnderreportsItsContents() {
        val original = temporary.newFile("growing.gif")
        RandomAccessFile(original, "rw").use { it.setLength(SOURCE_LIMIT) }
        val underreported = object : File(original.path) {
            override fun length(): Long = 1
        }
        var checks = 0

        assertNull(ImageDownscaler.downscaleFile(underreported, "image/gif", 32, SOURCE_LIMIT) { checks++ })

        assertTrue("The oversized fallback must stop within the first chunk", checks in 1..12)
        assertEquals(SOURCE_LIMIT, original.length())
    }

    @Test
    fun fallbackRejectsAFileThatGrowsAfterItsLengthCheck() {
        val file = temporary.newFile("changed.gif").apply { writeBytes(byteArrayOf(1)) }
        var checks = 0
        val result = ImageDownscaler.downscaleFile(file, "image/gif", 32, SOURCE_LIMIT) {
            if (++checks == 5) RandomAccessFile(file, "rw").use { it.setLength(33) }
        }

        assertNull(result)
        assertEquals(33L, file.length())
    }

    @Test
    fun sourceBudgetAndFallbackBudgetAreIndependentAndExplicit() {
        val file = temporary.newFile("source.gif")
        RandomAccessFile(file, "rw").use { it.setLength(SOURCE_LIMIT + 1) }
        assertNull(ImageDownscaler.downscaleFile(file, "image/gif", SOURCE_LIMIT, SOURCE_LIMIT))
        assertTrue(file.isFile)
        assertThrows(IllegalArgumentException::class.java) {
            ImageDownscaler.downscaleFile(file, "image/gif", Long.MAX_VALUE, SOURCE_LIMIT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImageDownscaler.downscaleFile(file, "image/gif", UPLOAD_LIMIT, -1)
        }
    }

    @Test
    fun base64FileEntryRetainsGifMimeAndOriginalBytes() {
        val bytes = "GIF89a-test-payload".toByteArray()
        val file = temporary.newFile("small.gif").apply { writeBytes(bytes) }

        val encoded = requireNotNull(ImageDownscaler.downscaleFileToBase64(file, "image/gif", UPLOAD_LIMIT, SOURCE_LIMIT))

        assertEquals("image/gif", encoded.first)
        assertArrayEquals(bytes, Base64.getDecoder().decode(encoded.second))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun cancellationDuringFallbackKeepsItsTypeAndStopsReading() {
        val file = temporary.newFile("cancelled.gif")
        RandomAccessFile(file, "rw").use { it.setLength(UPLOAD_LIMIT) }
        val cancelled = CancellationException("fallback owner cancelled")
        var checks = 0

        val failure = assertThrows(CancellationException::class.java) {
            ImageDownscaler.downscaleFile(file, "image/gif", UPLOAD_LIMIT, SOURCE_LIMIT) {
                if (++checks == 6) throw cancelled
            }
        }

        assertSame(cancelled, failure)
        assertEquals(6, checks)
        assertEquals(UPLOAD_LIMIT, file.length())
    }

    private companion object {
        const val UPLOAD_LIMIT = 5L * 1024 * 1024
        const val SOURCE_LIMIT = 40L * 1024 * 1024
    }
}
