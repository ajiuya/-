package com.aicode.feature.devicedebug.domain

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs

data class DeviceVisualComparison(val data: JsonObject, val png: ByteArray)

object DeviceVisualDiff {
    private const val MAX_PNG_BYTES = 8 * 1024 * 1024
    private const val MAX_PIXELS = 6_000_000L
    private const val MAX_EDGE = 8192
    private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    fun compare(
        before: DeviceCapturedImage,
        after: DeviceCapturedImage,
        channelThreshold: Int = 16,
    ): DeviceVisualComparison {
        if (channelThreshold !in 0..255) throw DeviceFailure("DEVICE_INVALID_ARGUMENTS")
        if (before.width != after.width || before.height != after.height || before.rotation != after.rotation) {
            throw DeviceFailure("DEVICE_IMAGE_INCOMPATIBLE")
        }
        if (before.rotation !in 0..3) throw DeviceFailure("DEVICE_IMAGE_INVALID")
        var first: Bitmap? = null
        var second: Bitmap? = null
        var mask: Bitmap? = null
        try {
            validate(before)
            validate(after)
            first = decode(before)
            second = decode(after)
            val width = before.width
            val height = before.height
            mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val beforeRow = IntArray(width)
            val afterRow = IntArray(width)
            val diffRow = IntArray(width)
            var changed = 0L
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            for (y in 0 until height) {
                first.getPixels(beforeRow, 0, width, 0, y, width, 1)
                second.getPixels(afterRow, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    val different = different(beforeRow[x], afterRow[x], channelThreshold)
                    diffRow[x] = if (different) 0xffff00ff.toInt() else 0
                    if (different) {
                        changed++
                        if (x < left) left = x
                        if (y < top) top = y
                        if (x > right) right = x
                        if (y > bottom) bottom = y
                    }
                }
                mask.setPixels(diffRow, 0, width, 0, y, width, 1)
            }
            val png = LimitedOutput().use { output ->
                if (!mask.compress(Bitmap.CompressFormat.PNG, 100, output)) throw DeviceFailure("DEVICE_IMAGE_INVALID")
                output.toByteArray()
            }
            val total = width.toLong() * height
            val data = buildJsonObject {
                put("width", width)
                put("height", height)
                put("rotation", before.rotation)
                put("channelThreshold", channelThreshold)
                put("comparison", "max_absolute_rgba_channel_gt_threshold")
                put("totalPixels", total)
                put("changedPixels", changed)
                put("changedRatio", changed.toDouble() / total)
                put("bounds", if (changed == 0L) JsonNull else buildJsonObject {
                    put("left", left)
                    put("top", top)
                    put("right", right + 1)
                    put("bottom", bottom + 1)
                })
                put("boundsRightBottomExclusive", true)
                put("diffStyle", "opaque_magenta_changed_transparent_unchanged")
                put("mimeType", "image/png")
                put("pngBytes", png.size)
            }
            return DeviceVisualComparison(data, png)
        } catch (_: OutOfMemoryError) {
            throw DeviceFailure("DEVICE_IMAGE_TOO_LARGE")
        } catch (_: IllegalArgumentException) {
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        } catch (_: IllegalStateException) {
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        } catch (_: IOException) {
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        } finally {
            mask?.recycle()
            second?.recycle()
            first?.recycle()
        }
    }

    private fun validate(image: DeviceCapturedImage) {
        if (image.width <= 0 || image.height <= 0) throw DeviceFailure("DEVICE_IMAGE_INVALID")
        if (image.width > MAX_EDGE || image.height > MAX_EDGE || image.width.toLong() * image.height > MAX_PIXELS ||
            image.png.size > MAX_PNG_BYTES) throw DeviceFailure("DEVICE_IMAGE_TOO_LARGE")
        if (image.png.size < pngSignature.size || pngSignature.indices.any { image.png[it] != pngSignature[it] }) {
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image.png, 0, image.png.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outMimeType != "image/png") {
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        }
        if (bounds.outWidth > MAX_EDGE || bounds.outHeight > MAX_EDGE || bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) {
            throw DeviceFailure("DEVICE_IMAGE_TOO_LARGE")
        }
        if (bounds.outWidth != image.width || bounds.outHeight != image.height) throw DeviceFailure("DEVICE_IMAGE_INVALID")
    }

    private fun decode(image: DeviceCapturedImage): Bitmap {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
            inSampleSize = 1
        }
        val bitmap = BitmapFactory.decodeByteArray(image.png, 0, image.png.size, options)
            ?: throw DeviceFailure("DEVICE_IMAGE_INVALID")
        if (bitmap.width != image.width || bitmap.height != image.height || bitmap.allocationByteCount.toLong() > MAX_PIXELS * 4) {
            bitmap.recycle()
            throw DeviceFailure("DEVICE_IMAGE_INVALID")
        }
        return bitmap
    }

    private fun different(before: Int, after: Int, threshold: Int): Boolean {
        var shift = 0
        while (shift <= 24) {
            if (abs((before ushr shift and 255) - (after ushr shift and 255)) > threshold) return true
            shift += 8
        }
        return false
    }

    private class LimitedOutput : ByteArrayOutputStream(32 * 1024) {
        override fun write(value: Int) {
            if (count >= MAX_PNG_BYTES) throw DeviceFailure("DEVICE_IMAGE_TOO_LARGE")
            super.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > MAX_PNG_BYTES - count) throw DeviceFailure("DEVICE_IMAGE_TOO_LARGE")
            super.write(bytes, offset, length)
        }
    }
}
