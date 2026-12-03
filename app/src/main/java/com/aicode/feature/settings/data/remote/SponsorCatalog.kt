package com.aicode.feature.settings.data.remote

import android.content.Context
import com.aicode.core.net.RepoDataFetcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

@Serializable
data class SponsorCatalogData(
    val methods: List<SponsorMethod> = emptyList(),
    val users: List<SponsorUser> = emptyList()
)

@Serializable
data class SponsorMethod(
    val id: String,
    val name: Map<String, String> = emptyMap(),
    val subtitle: Map<String, String> = emptyMap(),
    val url: String? = null,
    val qrImageUrl: String? = null,
    val icon: String? = null
)

@Serializable
data class SponsorUser(
    val name: String,
    val avatar: String? = null,
    val url: String? = null
)

@Singleton
class SponsorCatalog private constructor(
    private val client: Call.Factory,
    private val candidateUrls: () -> List<String>
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        RepoDataFetcher.DEFAULT_CLIENT,
        { RepoDataFetcher(context, owner = "jieapi", repo = "aicode", branch = "main").buildCandidateUrls(REMOTE_PATH) }
    )

    suspend fun fetchLatest(): Result<SponsorCatalogData> = withContext(Dispatchers.IO) {
        for (candidate in candidateUrls()) {
            currentCoroutineContext().ensureActive()
            val url = sponsorHttpUrl(candidate) ?: continue
            try {
                val bytes = fetchSponsorBytes(client, url, MAX_JSON_BYTES, image = false)
                currentCoroutineContext().ensureActive()
                val parsed = parseSponsorCatalog(bytes.toString(Charsets.UTF_8)) ?: continue
                currentCoroutineContext().ensureActive()
                return@withContext Result.success(parsed)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
        Result.failure(IOException("Sponsor directory unavailable"))
    }

    companion object {
        const val REMOTE_PATH = "data/sponsors.json"
        const val DEFAULT_AFDIAN_URL = "https://ifdian.net/a/jieapi"
        internal const val MAX_JSON_BYTES = 1024 * 1024
        private val parserJson = Json { ignoreUnknownKeys = true }

        internal val DEFAULT_METHODS = listOf(
            SponsorMethod(id = "afdian", url = DEFAULT_AFDIAN_URL, icon = "heart")
        )

        internal fun create(client: Call.Factory, candidateUrls: List<String>): SponsorCatalog =
            SponsorCatalog(client) { candidateUrls }

        internal fun parseSponsorCatalog(raw: String?): SponsorCatalogData? {
            if (raw.isNullOrBlank() || raw.length > MAX_JSON_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
            val parsed = try {
                parserJson.decodeFromString<SponsorCatalogData>(raw)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val methods = parsed.methods.mapNotNull { method ->
                if (method.id.isBlank()) return@mapNotNull null
                val url = sponsorHttpUrl(method.url)?.toString()
                val qr = sponsorHttpUrl(method.qrImageUrl)?.toString()
                if (url == null && qr == null) return@mapNotNull null
                method.copy(id = method.id.trim(), url = url, qrImageUrl = qr)
            }.distinctBy { it.id }
            val users = parsed.users.filter { it.name.isNotBlank() }.map { user ->
                user.copy(
                    name = user.name.trim(),
                    avatar = sponsorHttpUrl(user.avatar)?.toString(),
                    url = sponsorHttpUrl(user.url)?.toString()
                )
            }
            if (methods.isEmpty() && users.isEmpty()) return null
            return SponsorCatalogData(methods = methods.ifEmpty { DEFAULT_METHODS }, users = users)
        }
    }
}

internal fun sponsorHttpUrl(raw: String?): HttpUrl? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (text.any { it.isWhitespace() || it.isISOControl() }) return null
    if (!text.startsWith("https://", ignoreCase = true) && !text.startsWith("http://", ignoreCase = true)) return null
    if ('@' in text.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')) return null
    val url = text.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return url
}

internal suspend fun fetchSponsorBytes(
    client: Call.Factory,
    url: HttpUrl,
    maxBytes: Int,
    image: Boolean
): ByteArray = suspendCancellableCoroutine { continuation ->
    val request = Request.Builder()
        .url(url)
        .cacheControl(CacheControl.Builder().noCache().noStore().build())
        .header("User-Agent", "aicode-android")
        .get()
        .build()
    val call = client.newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                val bytes = response.use {
                    if (!continuation.isActive) return
                    if (!it.isSuccessful || sponsorHttpUrl(it.request.url.toString()) == null) {
                        throw IOException("Sponsor response unavailable")
                    }
                    val body = it.body ?: throw IOException("Empty sponsor response")
                    val type = body.contentType()
                    val validType = type == null || if (image) {
                        type.type == "image"
                    } else {
                        (type.type == "application" && (type.subtype == "json" || type.subtype.endsWith("+json"))) ||
                            (type.type == "text" && type.subtype == "plain")
                    }
                    if (!validType || body.contentLength() > maxBytes) throw IOException("Invalid sponsor response")
                    val output = ByteArrayOutputStream()
                    body.byteStream().use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            if (!continuation.isActive) return
                            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
                            if (count < 0) break
                            if (count > maxBytes - output.size()) throw IOException("Sponsor response too large")
                            output.write(buffer, 0, count)
                        }
                    }
                    if (output.size() == 0) throw IOException("Empty sponsor response")
                    output.toByteArray()
                }
                if (continuation.isActive) continuation.resume(bytes)
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    })
}
