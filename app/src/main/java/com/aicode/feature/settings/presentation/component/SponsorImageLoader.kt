package com.aicode.feature.settings.presentation.component

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.aicode.core.net.RepoDataFetcher
import com.aicode.core.ui.KeyedDeferredCache
import com.aicode.core.ui.MARKDOWN_MAX_EDGE
import com.aicode.core.ui.THUMBNAIL_MAX_EDGE
import com.aicode.core.ui.calculateInSampleSize
import com.aicode.core.ui.decodeSampledBitmap
import com.aicode.feature.settings.data.remote.fetchSponsorBytes
import com.aicode.feature.settings.data.remote.sponsorHttpUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.util.WeakHashMap

internal class SponsorImageLoader(
    scope: CoroutineScope,
    private val client: Call.Factory = RepoDataFetcher.DEFAULT_CLIENT,
    private val decode: (ByteArray, Int, Long) -> ImageBitmap? = ::decodeSponsorImage
) {
    private data class Key(val url: String, val maxEdge: Int)
    private val cache = KeyedDeferredCache<Key, ImageBitmap?>(
        scope = scope,
        maxEntries = 64,
        retain = { it != null },
        maxWeight = 8L * 1024 * 1024,
        weigh = { key, image ->
            128L + key.url.length * 2L + (image?.asAndroidBitmap()?.allocationByteCount?.toLong() ?: 0L)
        }
    )

    internal fun registerForMemoryPressure(): AutoCloseable {
        val registration = Any()
        synchronized(activeLoaders) { activeLoaders[this] = registration }
        return AutoCloseable {
            if (synchronized(activeLoaders) { activeLoaders.remove(this, registration) }) {
                cache.trim(clearAll = true)
            }
        }
    }

    internal fun stats() = cache.stats()

    suspend fun load(url: String?, maxEdge: Int): ImageBitmap? {
        val cleanUrl = sponsorHttpUrl(url) ?: return null
        val edge = if (maxEdge <= THUMBNAIL_MAX_EDGE) THUMBNAIL_MAX_EDGE else MARKDOWN_MAX_EDGE
        return cache.get(Key(cleanUrl.toString(), edge)) {
            withContext(Dispatchers.IO) {
                try {
                    val bytes = fetchSponsorBytes(client, cleanUrl, MAX_IMAGE_BYTES, image = true)
                    currentCoroutineContext().ensureActive()
                    decode(bytes, edge, pixelCap(edge)).also { currentCoroutineContext().ensureActive() }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            }
        }
    }

    companion object {
        private val activeLoaders = WeakHashMap<SponsorImageLoader, Any>()

        internal fun trimActive(clearAll: Boolean) {
            val caches = synchronized(activeLoaders) { activeLoaders.keys.map { it.cache } }
            caches.forEach { it.trim(clearAll) }
        }

        internal const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
        internal fun pixelCap(maxEdge: Int): Long = maxEdge.toLong() * maxEdge * 4
    }
}

private fun decodeSponsorImage(bytes: ByteArray, maxEdge: Int, maxPixels: Long): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge, maxPixels)
    val sampledWidth = (bounds.outWidth.toLong() + sample - 1) / sample
    val sampledHeight = (bounds.outHeight.toLong() + sample - 1) / sample
    if (maxOf(sampledWidth, sampledHeight) > maxEdge * 2L || sampledWidth * sampledHeight > maxPixels) return null
    return decodeSampledBitmap(bytes, maxEdge, maxPixels)?.takeIf {
        it.width.toLong() * it.height <= maxPixels
    }
}
