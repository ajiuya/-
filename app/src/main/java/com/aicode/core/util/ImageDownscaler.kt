package com.aicode.core.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import com.aicode.core.ui.calculateInSampleSize
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CancellationException

/**
 * 发给模型的图片先缩小再编码。
 *
 * 模型侧会把超过长边上限（Anthropic 约 1568px）的图缩小后再看，原图多传的字节不带来任何信息，
 * 却会在每一轮历史回放里重复占用请求体。只处理发给模型的副本，工作区里的原文件不动。
 */
object ImageDownscaler {
    const val MAX_EDGE = 1568
    private const val SMALL_BYTES = 300 * 1024
    private const val JPEG_QUALITY = 85
    private const val OOM_RETRIES = 2

    class Result(val mimeType: String, val bytes: ByteArray)

    /** 长边不超过 [maxEdge] 的等比目标尺寸；已在范围内返回原尺寸。 */
    internal fun fitWithin(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    /** 解码不了、动图、已经够小或重编码后更大时，原样返回。 */
    fun downscale(bytes: ByteArray, mimeType: String): Result = downscaleCore(
        sourceSize = bytes.size.toLong(),
        mimeType = mimeType,
        decode = { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) },
        readOrientation = { readOrientation(bytes) },
        readOriginalBytes = { bytes },
        checkActive = {}
    ) ?: Result(mimeType, bytes)

    fun downscaleFile(
        file: File,
        mimeType: String,
        maxFallbackBytes: Long,
        maxSourceBytes: Long,
        checkActive: () -> Unit = {}
    ): Result? {
        require(maxFallbackBytes in 0..Int.MAX_VALUE.toLong())
        require(maxSourceBytes >= 0)
        checkActive()
        if (!file.isFile) return null
        val size = file.length()
        if (size <= 0 || size > maxSourceBytes) return null
        val result = downscaleCore(
            sourceSize = size,
            mimeType = mimeType,
            decode = { BitmapFactory.decodeFile(file.absolutePath, it) },
            readOrientation = { readOrientation(file) },
            readOriginalBytes = {
                readOriginalBytes(file, minOf(maxFallbackBytes, maxSourceBytes), checkActive)
            },
            checkActive = checkActive
        )
        checkActive()
        return result?.takeIf { file.length() <= maxSourceBytes }
    }

    private fun readOriginalBytes(file: File, maxBytes: Long, checkActive: () -> Unit): ByteArray? {
        checkActive()
        if (file.length() > maxBytes) return null
        return file.inputStream().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                checkActive()
                val length = minOf(buffer.size.toLong(), maxBytes - total + 1).toInt()
                val count = input.read(buffer, 0, length)
                checkActive()
                if (count < 0) break
                if (count == 0) return null
                total += count
                if (total > maxBytes) return null
                output.write(buffer, 0, count)
            }
            checkActive()
            output.toByteArray()
        }
    }

    private fun downscaleCore(
        sourceSize: Long,
        mimeType: String,
        decode: (BitmapFactory.Options) -> Bitmap?,
        readOrientation: () -> Int,
        readOriginalBytes: () -> ByteArray?,
        checkActive: () -> Unit
    ): Result? {
        val scaled = try {
            checkActive()
            if (mimeType.equals("image/gif", ignoreCase = true)) null else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                decode(bounds)
                checkActive()
                val width = bounds.outWidth
                val height = bounds.outHeight
                if (width <= 0 || height <= 0 ||
                    maxOf(width, height) <= MAX_EDGE && sourceSize <= SMALL_BYTES
                ) null else encodeSampled(sourceSize, mimeType, width, height, decode, readOrientation, checkActive)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
        if (scaled != null) return scaled
        return try {
            checkActive()
            readOriginalBytes()?.let { Result(mimeType, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeSampled(
        sourceSize: Long,
        mimeType: String,
        width: Int,
        height: Int,
        decode: (BitmapFactory.Options) -> Bitmap?,
        readOrientation: () -> Int,
        checkActive: () -> Unit
    ): Result? {
        var sample = calculateInSampleSize(width, height, MAX_EDGE)
        repeat(OOM_RETRIES + 1) {
            var decoded: Bitmap? = null
            var oriented: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                checkActive()
                decoded = decode(BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
                checkActive()
                val orientation = readOrientation()
                checkActive()
                oriented = applyOrientation(decoded, orientation)
                checkActive()
                scaled = if (maxOf(oriented.width, oriented.height) > MAX_EDGE) {
                    val (w, h) = fitWithin(oriented.width, oriented.height)
                    Bitmap.createScaledBitmap(oriented, w, h, true)
                } else oriented
                checkActive()
                val keepAlpha = scaled.hasAlpha() && !mimeType.equals("image/jpeg", ignoreCase = true)
                val out = ByteArrayOutputStream()
                val format = if (keepAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                if (!scaled.compress(format, JPEG_QUALITY, out)) return null
                checkActive()
                val encoded = out.toByteArray()
                return if (encoded.size >= sourceSize) null
                    else Result(if (keepAlpha) "image/png" else "image/jpeg", encoded)
            } catch (_: OutOfMemoryError) {
                sample *= 2
            } finally {
                if (scaled !== oriented && scaled !== decoded) scaled?.recycle()
                if (oriented !== decoded) oriented?.recycle()
                decoded?.recycle()
            }
        }
        return null
    }

    /** 重编码会丢掉 EXIF，朝向必须先落到像素上，否则手机竖拍的照片会横着发给模型。 */
    private fun readOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun readOrientation(file: File): Int = try {
        ExifInterface(file.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /** 缩小后的 base64 与实际 mime。 */
    fun downscaleToBase64(bytes: ByteArray, mimeType: String): Pair<String, String> {
        val result = downscale(bytes, mimeType)
        return result.mimeType to Base64.getEncoder().encodeToString(result.bytes)
    }

    fun downscaleFileToBase64(
        file: File,
        mimeType: String,
        maxFallbackBytes: Long,
        maxSourceBytes: Long,
        checkActive: () -> Unit = {}
    ): Pair<String, String>? {
        val result = downscaleFile(file, mimeType, maxFallbackBytes, maxSourceBytes, checkActive) ?: return null
        checkActive()
        val base64 = Base64.getEncoder().encodeToString(result.bytes)
        checkActive()
        return result.mimeType to base64
    }
}
