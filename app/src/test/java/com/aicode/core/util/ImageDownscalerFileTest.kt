package com.aicode.core.util

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.registerInstanceFactory
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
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
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageDownscalerFileTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun smallJpegAndPngKeepOriginalBytesAndMime() {
        for ((format, mime) in listOf(Bitmap.CompressFormat.JPEG to "image/jpeg", Bitmap.CompressFormat.PNG to "image/png")) {
            val file = bitmapFile(format, 64, 32)
            val bytes = file.readBytes()

            val result = requireNotNull(ImageDownscaler.downscaleFile(file, mime, UPLOAD_LIMIT, SOURCE_LIMIT))

            assertEquals(mime, result.mimeType)
            assertArrayEquals(bytes, result.bytes)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test
    fun corruptFilesFallbackOnlyWithinTheExplicitBudget() {
        val file = temporary.newFile("broken.jpg").apply { writeText("not-an-image") }
        val bytes = file.readBytes()

        assertArrayEquals(bytes, ImageDownscaler.downscaleFile(file, "image/jpeg", bytes.size.toLong(), SOURCE_LIMIT)?.bytes)
        assertNull(ImageDownscaler.downscaleFile(file, "image/jpeg", bytes.size.toLong() - 1, SOURCE_LIMIT))
        assertArrayEquals(bytes, ImageDownscaler.downscale(bytes, "image/jpeg").bytes)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun transparentLargePngRetainsAlphaAndPngMimeAfterShrinking() {
        val file = bitmapFile(Bitmap.CompressFormat.PNG, 2400, 1200, alpha = true)
        pad(file)
        val original = file.readBytes()

        val result = requireNotNull(ImageDownscaler.downscaleFile(file, "image/png", UPLOAD_LIMIT, SOURCE_LIMIT))

        assertEquals("image/png", result.mimeType)
        assertDimensions(result, 1568, 784)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size))
        try {
            assertTrue(decoded.hasAlpha())
            assertTrue(Color.alpha(decoded.getPixel(0, 0)) in 1..254)
        } finally {
            decoded.recycle()
        }
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun jpegOutputHasTheActualMimeAndMatchesTheByteArrayEntry() {
        val file = bitmapFile(Bitmap.CompressFormat.JPEG, 2400, 1200)
        pad(file)
        val original = file.readBytes()
        val expected = ImageDownscaler.downscale(original, "image/jpeg")

        val result = requireNotNull(ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT))

        assertEquals("image/jpeg", result.mimeType)
        assertDimensions(result, 1568, 784)
        assertEquals(expected.mimeType, result.mimeType)
        assertArrayEquals(expected.bytes, result.bytes)
        assertTrue(result.bytes.size < original.size)
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun opaquePngIsEncodedAsJpegAndReportsItsActualOutputMime() {
        val file = bitmapFile(Bitmap.CompressFormat.PNG, 2400, 1200)
        pad(file)
        val original = file.readBytes()

        val result = requireNotNull(ImageDownscaler.downscaleFile(file, "image/png", UPLOAD_LIMIT, SOURCE_LIMIT))

        assertEquals("image/jpeg", result.mimeType)
        assertDimensions(result, 1568, 784)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size, bounds)
        assertEquals(result.mimeType, bounds.outMimeType)
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun exifRotationIsAppliedToPixelsAndDoesNotModifyTheOriginalFile() {
        val file = bitmapFile(Bitmap.CompressFormat.JPEG, 2400, 1200)
        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        pad(file)
        val original = file.readBytes()

        val result = requireNotNull(ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT))

        assertEquals("image/jpeg", result.mimeType)
        assertDimensions(result, 784, 1568)
        assertArrayEquals(original, file.readBytes())
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
    }

    @Test
    fun longScreenshotUsesLongEdgeSamplingBeforeAllocatingPixels() {
        val file = bitmapFile(Bitmap.CompressFormat.PNG, 64, 32)
        pad(file)
        val decoded = fakeBitmap(1250, 1)
        withBitmapMocks(file) {
            val samples = mutableListOf<Int>()
            stubDecode(file, 80_000, 10) { options ->
                samples += options.inSampleSize
                decoded
            }

            val result = ImageDownscaler.downscaleFile(file, "image/png", UPLOAD_LIMIT, SOURCE_LIMIT)

            assertNotNull(result)
            assertEquals(1, samples.size)
            assertTrue("A long screenshot must not decode at full resolution", samples.single() > 1)
            verify(exactly = 1) { decoded.recycle() }
            verify(exactly = 0) { BitmapFactory.decodeByteArray(any<ByteArray>(), any(), any(), any()) }
        }
    }

    @Test
    fun largerReencodingFallsBackToOriginalOnlyWhenFallbackBudgetAllowsIt() {
        val file = bitmapFile(Bitmap.CompressFormat.JPEG, 64, 32)
        pad(file)
        val original = file.readBytes()
        val first = fakeBitmap(1000, 750)
        val second = fakeBitmap(1000, 750)
        for (bitmap in listOf(first, second)) {
            every { bitmap.compress(any(), any(), any()) } answers {
                thirdArg<OutputStream>().write(ByteArray(original.size + 1))
                true
            }
        }
        withBitmapMocks(file) {
            var decodes = 0
            stubDecode(file, 4000, 3000) { if (decodes++ == 0) first else second }

            val allowed = ImageDownscaler.downscaleFile(file, "image/jpeg", original.size.toLong(), SOURCE_LIMIT)
            val rejected = ImageDownscaler.downscaleFile(file, "image/jpeg", original.size.toLong() - 1, SOURCE_LIMIT)

            assertArrayEquals(original, allowed?.bytes)
            assertNull(rejected)
            verify(exactly = 1) { first.recycle() }
            verify(exactly = 1) { second.recycle() }
            assertArrayEquals(original, file.readBytes())
        }
    }

    @Test
    fun decodeOomRetriesWithALargerSampleAndReleasesTheSuccessfulBitmapOnce() {
        val file = bitmapFile(Bitmap.CompressFormat.JPEG, 64, 32)
        pad(file)
        val decoded = fakeBitmap(1000, 750)
        withBitmapMocks(file) {
            val samples = mutableListOf<Int>()
            stubDecode(file, 4000, 3000) { options ->
                samples += options.inSampleSize
                if (samples.size == 1) throw OutOfMemoryError("synthetic decode OOM")
                decoded
            }

            assertNotNull(ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT))

            assertEquals(2, samples.size)
            assertEquals(samples[0] * 2, samples[1])
            verify(exactly = 1) { decoded.recycle() }
        }
    }

    @Test
    fun repeatedDecodeOomHasAFixedAttemptBudgetAndBoundedFallback() {
        val file = bitmapFile(Bitmap.CompressFormat.JPEG, 64, 32)
        pad(file)
        withBitmapMocks(file) {
            val samples = mutableListOf<Int>()
            stubDecode(file, 4000, 3000) { options ->
                samples += options.inSampleSize
                throw OutOfMemoryError("synthetic persistent OOM")
            }

            assertNull(ImageDownscaler.downscaleFile(file, "image/jpeg", 32, SOURCE_LIMIT))

            assertEquals(3, samples.size)
            assertTrue(samples.zipWithNext().all { (before, after) -> after > before })
            assertTrue(file.isFile)
        }
    }

    @Test
    fun oomDuringOrientationScalingAndCompressionReleasesEveryAllocatedIntermediateBeforeRetry() {
        for (stage in AllocationStage.entries) {
            val file = rotatedFile()
            withBitmapMocks(file) {
                val allocated = mutableListOf<Bitmap>()
                val samples = mutableListOf<Int>()
                var decodes = 0
                stubDecode(file, 4000, 3000) { options ->
                    samples += options.inSampleSize
                    decodes++
                    fakeBitmap(2000, 1500).also { allocated += it }
                }
                every { Bitmap.createBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Int>(), any<Int>(), any<Matrix>(), any<Boolean>()) } answers {
                    if (stage == AllocationStage.ORIENTED && decodes == 1) throw OutOfMemoryError("orientation OOM")
                    fakeBitmap(1500, 2000).also { allocated += it }
                }
                every { Bitmap.createScaledBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Boolean>()) } answers {
                    if (stage == AllocationStage.SCALED && decodes == 1) throw OutOfMemoryError("scaling OOM")
                    fakeBitmap(1176, 1568).also { bitmap ->
                        allocated += bitmap
                        if (stage == AllocationStage.COMPRESSED && decodes == 1) {
                            every { bitmap.compress(any(), any(), any()) } throws OutOfMemoryError("compression OOM")
                        }
                    }
                }

                assertNotNull(stage.name, ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT))

                assertEquals(stage.name, 2, decodes)
                assertTrue(samples[1] > samples[0])
                allocated.forEach { bitmap -> verify(exactly = 1) { bitmap.recycle() } }
            }
        }
    }

    @Test
    fun cancellationAfterEachAllocationReleasesAllOwnedBitmapsWithoutFallbackOrRetry() {
        for (stage in listOf(1, 2, 3)) {
            val file = rotatedFile()
            val cancelled = CancellationException("cancel after allocation $stage")
            withBitmapMocks(file) {
                val allocated = mutableListOf<Bitmap>()
                stubDecode(file, 4000, 3000) {
                    fakeBitmap(2000, 1500).also { allocated += it }
                }
                every { Bitmap.createBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Int>(), any<Int>(), any<Matrix>(), any<Boolean>()) } answers {
                    fakeBitmap(1500, 2000).also { allocated += it }
                }
                every { Bitmap.createScaledBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Boolean>()) } answers {
                    fakeBitmap(1176, 1568).also { allocated += it }
                }

                val failure = assertThrows(CancellationException::class.java) {
                    ImageDownscaler.downscaleFile(file, "image/jpeg", UPLOAD_LIMIT, SOURCE_LIMIT) {
                        if (allocated.size == stage) throw cancelled
                    }
                }

                assertSame(cancelled, failure)
                assertEquals(stage, allocated.size)
                allocated.forEach { bitmap -> verify(exactly = 1) { bitmap.recycle() } }
                verify(exactly = 2) { BitmapFactory.decodeFile(file.absolutePath, any<BitmapFactory.Options>()) }
            }
        }
    }

    @Test
    fun ordinaryExceptionAfterOrientationAlsoReleasesDecodedAndOrientedBitmaps() {
        val file = rotatedFile()
        val decoded = fakeBitmap(2000, 1500)
        val oriented = fakeBitmap(1500, 2000)
        withBitmapMocks(file) {
            stubDecode(file, 4000, 3000) { decoded }
            every { Bitmap.createBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Int>(), any<Int>(), any<Matrix>(), any<Boolean>()) } returns oriented
            every { Bitmap.createScaledBitmap(any<Bitmap>(), any<Int>(), any<Int>(), any<Boolean>()) } throws
                IllegalStateException("synthetic scaling failure")

            assertNull(ImageDownscaler.downscaleFile(file, "image/jpeg", 32, SOURCE_LIMIT))

            verify(exactly = 1) { decoded.recycle() }
            verify(exactly = 1) { oriented.recycle() }
        }
    }

    private fun fakeBitmap(width: Int, height: Int): Bitmap = mockk<Bitmap>().also { bitmap ->
        every { bitmap.width } returns width
        every { bitmap.height } returns height
        every { bitmap.hasAlpha() } returns false
        every { bitmap.recycle() } just Runs
        every { bitmap.compress(any(), any(), any()) } answers {
            thirdArg<OutputStream>().write(byteArrayOf(1, 2, 3))
            true
        }
    }

    private fun stubDecode(file: File, width: Int, height: Int, decode: (BitmapFactory.Options) -> Bitmap?) {
        every { BitmapFactory.decodeFile(file.absolutePath, any<BitmapFactory.Options>()) } answers {
            val options = secondArg<BitmapFactory.Options>()
            if (options.inJustDecodeBounds) {
                options.outWidth = width
                options.outHeight = height
                null
            } else decode(options)
        }
    }

    private fun withBitmapMocks(file: File, block: () -> Unit) {
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inJustDecodeBounds = true })
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).recycle()
        val matrixFactory = registerInstanceFactory { Matrix() }
        try {
            mockkStatic(BitmapFactory::class, Bitmap::class)
            try {
                block()
            } finally {
                unmockkStatic(BitmapFactory::class, Bitmap::class)
            }
        } finally {
            matrixFactory.deregister()
        }
    }

    private fun rotatedFile(): File = bitmapFile(Bitmap.CompressFormat.JPEG, 64, 32).apply {
        ExifInterface(absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        pad(this)
    }

    private fun bitmapFile(format: Bitmap.CompressFormat, width: Int, height: Int, alpha: Boolean = false): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(if (alpha) Color.argb(128, 20, 80, 200) else Color.RED)
            bitmap.setHasAlpha(alpha)
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(format, 95, output))
            return temporary.newFile().apply { writeBytes(output.toByteArray()) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun pad(file: File) {
        RandomAccessFile(file, "rw").use { it.setLength(maxOf(file.length(), 600_000L)) }
    }

    private fun assertDimensions(result: ImageDownscaler.Result, width: Int, height: Int) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size, bounds)
        assertEquals(width, bounds.outWidth)
        assertEquals(height, bounds.outHeight)
    }

    private enum class AllocationStage { ORIENTED, SCALED, COMPRESSED }

    private companion object {
        const val UPLOAD_LIMIT = 5L * 1024 * 1024
        const val SOURCE_LIMIT = 40L * 1024 * 1024
    }
}
