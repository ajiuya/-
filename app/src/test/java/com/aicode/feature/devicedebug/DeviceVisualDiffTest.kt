package com.aicode.feature.devicedebug

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.aicode.feature.devicedebug.domain.DeviceCapturedImage
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceVisualDiff
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceVisualDiffTest {
    private fun image(width: Int = 2, height: Int = 2, pixels: IntArray = IntArray(width * height) { Color.BLACK }): DeviceCapturedImage {
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val png = try {
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        return DeviceCapturedImage(png, width, height, 0, 1, 1, 10)
    }

    private fun failure(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(DeviceFailure::class.java, block).code)
    }

    @Test fun identicalImagesHaveZeroRatioNullBoundsAndTransparentPng() {
        val original = image()
        val bytes = original.png.copyOf()
        val result = DeviceVisualDiff.compare(original, original.copy(elapsedRealtime = 20))
        assertEquals(JsonPrimitive(0), result.data["changedPixels"])
        assertEquals(JsonPrimitive(0.0), result.data["changedRatio"])
        assertEquals(JsonNull, result.data["bounds"])
        assertArrayEquals(bytes, original.png)
        val mask = requireNotNull(BitmapFactory.decodeByteArray(result.png, 0, result.png.size))
        try {
            assertEquals(2, mask.width)
            assertEquals(2, mask.height)
            assertEquals(0, Color.alpha(mask.getPixel(0, 0)))
        } finally {
            mask.recycle()
        }
    }

    @Test fun pixelChangesProduceExactRatioExclusiveBoundsAndMagentaMask() {
        val before = image(3, 2)
        val pixels = IntArray(6) { Color.BLACK }.apply { this[1] = Color.WHITE; this[5] = Color.RED }
        val after = image(3, 2, pixels)
        val result = DeviceVisualDiff.compare(before, after)
        assertEquals(JsonPrimitive(2), result.data["changedPixels"])
        assertEquals(JsonPrimitive(2.0 / 6), result.data["changedRatio"])
        val bounds = result.data.getValue("bounds").jsonObject
        assertEquals(JsonPrimitive(1), bounds["left"])
        assertEquals(JsonPrimitive(0), bounds["top"])
        assertEquals(JsonPrimitive(3), bounds["right"])
        assertEquals(JsonPrimitive(2), bounds["bottom"])
        assertEquals(JsonPrimitive(true), result.data["boundsRightBottomExclusive"])
        val mask = requireNotNull(BitmapFactory.decodeByteArray(result.png, 0, result.png.size))
        try {
            assertEquals(Color.MAGENTA, mask.getPixel(1, 0))
            assertEquals(Color.MAGENTA, mask.getPixel(2, 1))
            assertEquals(0, Color.alpha(mask.getPixel(0, 0)))
        } finally {
            mask.recycle()
        }
    }

    @Test fun thresholdIsStrictPerChannelAndIncludesAlpha() {
        val before = image(1, 1)
        val boundary = image(1, 1, intArrayOf(Color.rgb(16, 0, 0)))
        val changed = image(1, 1, intArrayOf(Color.rgb(17, 0, 0)))
        assertEquals(JsonPrimitive(0), DeviceVisualDiff.compare(before, boundary).data["changedPixels"])
        assertEquals(JsonPrimitive(1), DeviceVisualDiff.compare(before, changed).data["changedPixels"])
        assertEquals(JsonPrimitive(1), DeviceVisualDiff.compare(before, boundary, 0).data["changedPixels"])
        val alpha = image(1, 1, intArrayOf(Color.argb(200, 0, 0, 0)))
        assertEquals(JsonPrimitive(1), DeviceVisualDiff.compare(before, alpha, 16).data["changedPixels"])
        assertEquals(JsonPrimitive(0), DeviceVisualDiff.compare(before, alpha, 255).data["changedPixels"])
    }

    @Test fun validatesDimensionsRotationAndThresholdBeforeComparing() {
        val source = image()
        failure("DEVICE_IMAGE_INCOMPATIBLE") { DeviceVisualDiff.compare(source, source.copy(width = 3)) }
        failure("DEVICE_IMAGE_INCOMPATIBLE") { DeviceVisualDiff.compare(source, source.copy(rotation = 1)) }
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(source.copy(rotation = 4), source.copy(rotation = 4)) }
        failure("DEVICE_INVALID_ARGUMENTS") { DeviceVisualDiff.compare(source, source, -1) }
        failure("DEVICE_INVALID_ARGUMENTS") { DeviceVisualDiff.compare(source, source, 256) }
        val invalid = source.copy(width = 0)
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(invalid, invalid) }
    }

    @Test fun rejectsCorruptNonPngAndMetadataMismatchWithoutTrustingDeclaredSize() {
        val source = image()
        val corrupt = source.copy(png = "not a png".toByteArray())
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(corrupt, corrupt) }
        val signatureOnly = source.copy(png = source.png.copyOf(8))
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(signatureOnly, signatureOnly) }
        val mismatch = source.copy(width = 1)
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(mismatch, mismatch) }
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            ByteArrayOutputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output); output.toByteArray() }
        } finally {
            bitmap.recycle()
        }
        val notPng = source.copy(png = jpeg)
        failure("DEVICE_IMAGE_INVALID") { DeviceVisualDiff.compare(notPng, notPng) }
    }

    @Test fun limitsEncodedBytesDeclaredPixelsAndActualDecodedBounds() {
        val source = image()
        val hugePixels = source.copy(width = 3000, height = 3000)
        failure("DEVICE_IMAGE_TOO_LARGE") { DeviceVisualDiff.compare(hugePixels, hugePixels) }
        val hugeEdge = source.copy(width = 8193, height = 1)
        failure("DEVICE_IMAGE_TOO_LARGE") { DeviceVisualDiff.compare(hugeEdge, hugeEdge) }
        val hugeBytes = source.copy(png = ByteArray(8 * 1024 * 1024 + 1))
        failure("DEVICE_IMAGE_TOO_LARGE") { DeviceVisualDiff.compare(hugeBytes, hugeBytes) }
        mockkStatic(BitmapFactory::class)
        try {
            every { BitmapFactory.decodeByteArray(any<ByteArray>(), any(), any(), any<BitmapFactory.Options>()) } answers {
                val options = arg<BitmapFactory.Options>(3)
                assertTrue(options.inJustDecodeBounds)
                options.outWidth = 9000
                options.outHeight = 9000
                options.outMimeType = "image/png"
                null
            }
            failure("DEVICE_IMAGE_TOO_LARGE") { DeviceVisualDiff.compare(source, source) }
        } finally {
            unmockkStatic(BitmapFactory::class)
        }
    }

    @Test fun mapsDecodeOomAndRecyclesPreviouslyDecodedBitmap() {
        val source = image(1, 1)
        val decoded = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        var fullDecodes = 0
        mockkStatic(BitmapFactory::class)
        try {
            every { BitmapFactory.decodeByteArray(any<ByteArray>(), any(), any(), any<BitmapFactory.Options>()) } answers {
                val options = arg<BitmapFactory.Options>(3)
                if (options.inJustDecodeBounds) {
                    options.outWidth = 1
                    options.outHeight = 1
                    options.outMimeType = "image/png"
                    null
                } else if (fullDecodes++ == 0) decoded else throw OutOfMemoryError("simulated")
            }
            failure("DEVICE_IMAGE_TOO_LARGE") { DeviceVisualDiff.compare(source, source) }
            assertEquals(2, fullDecodes)
            assertTrue(decoded.isRecycled)
        } finally {
            unmockkStatic(BitmapFactory::class)
            if (!decoded.isRecycled) decoded.recycle()
        }
    }
}
