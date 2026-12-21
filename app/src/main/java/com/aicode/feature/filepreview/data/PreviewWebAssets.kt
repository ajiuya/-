package com.aicode.feature.filepreview.data

import android.content.res.AssetManager
import android.net.Uri
import android.webkit.WebResourceResponse
import com.aicode.feature.filepreview.domain.PreviewLimits
import com.aicode.feature.filepreview.domain.PreviewTypes
import com.aicode.feature.filepreview.domain.readPreviewText
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface PreviewWebRoute {
    data class Local(val relative: String) : PreviewWebRoute
    data class Asset(val name: String) : PreviewWebRoute
    data object External : PreviewWebRoute
    data object Denied : PreviewWebRoute
}

internal class PreviewWebAssets(
    private val source: PreviewSource,
    path: String,
    private val markdown: Boolean,
    private val assets: AssetManager,
    private val dark: Boolean,
    private val entryMime: String = "",
    private val onError: (Int) -> Unit,
) : AutoCloseable {
    private val token = UUID.randomUUID().toString()
    private val host = "preview-$token.invalid"
    internal val origin = "https://$host"
    private val prefix = "/$token/"
    private val assetBase = "$origin${prefix}markdown/"
    private val closed = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val streams = ConcurrentHashMap.newKeySet<InputStream>()
    private val documentPath = path.substringBefore('#')
    private val entryUrlPath = run {
        val root = source.entryPath.substringBeforeLast('/', "") + "/"
        require(documentPath.startsWith(root))
        val relative = documentPath.removePrefix(root)
        require(relative.isNotEmpty())
        "${prefix}files/${Uri.encode(relative, "/")}"
    }
    val entryUrl = "$origin$entryUrlPath" + if ('#' in path) "#${Uri.encode(path.substringAfter('#'))}" else ""

    internal fun classify(url: String): PreviewWebRoute {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return PreviewWebRoute.Denied
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme !in setOf("http", "https") || uri.host.isNullOrEmpty() ||
            uri.rawUserInfo != null || url.any { it <= ' ' || it == '\\' }
        ) return PreviewWebRoute.Denied
        if (!uri.host.equals(host, ignoreCase = true)) {
            return if (uri.host.lowercase().endsWith(".invalid")) {
                PreviewWebRoute.Denied
            } else {
                PreviewWebRoute.External
            }
        }
        if (scheme != "https" || uri.port != -1) return PreviewWebRoute.Denied
        val rawPath = uri.rawPath ?: return PreviewWebRoute.Denied
        if (!rawPath.startsWith(prefix)) return PreviewWebRoute.Denied
        val suffix = rawPath.removePrefix(prefix)
        if (suffix.startsWith("markdown/")) {
            val name = suffix.removePrefix("markdown/")
            return if (name in MARKDOWN_ASSETS) PreviewWebRoute.Asset(name) else PreviewWebRoute.Denied
        }
        if (!suffix.startsWith("files/")) return PreviewWebRoute.Denied
        val relative = suffix.removePrefix("files/")
        val decoded = Uri.decode(relative)
        if (decoded.isEmpty() || decoded.startsWith('/') ||
            decoded.any { it <= '\u001f' || it == '\u007f' || it in "\\:?#" } ||
            decoded.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) return PreviewWebRoute.Denied
        if ('%' in decoded) {
            // 只有本次生成的入口 URL 能包含字面百分号；空相对路径指向已校验的入口自身。
            if (documentPath != source.entryPath || rawPath != entryUrlPath) return PreviewWebRoute.Denied
            return PreviewWebRoute.Local("")
        }
        return PreviewWebRoute.Local(relative)
    }

    internal fun isCurrentAnchor(url: String): Boolean {
        if (classify(url) !is PreviewWebRoute.Local) return false
        return try {
            val target = URI(url)
            target.rawFragment != null && target.rawPath == entryUrlPath && target.rawQuery == null
        } catch (_: Exception) {
            false
        }
    }

    internal fun localLink(url: String): String? {
        val route = classify(url) as? PreviewWebRoute.Local ?: return null
        if (!isAvailable()) return null
        return try {
            source.checkCurrent()
            val resolved = source.resolve(route.relative, source.entryPath)
            source.checkCurrent()
            val fragment = URI(url).rawFragment
            if (fragment == null) resolved else "$resolved#${Uri.decode(fragment)}"
        } catch (_: Exception) {
            if (!source.valid.value) reportError(410)
            null
        }
    }

    internal fun intercept(url: String, method: String = "GET", mainFrame: Boolean = false): WebResourceResponse {
        if (!isAvailable()) return failure(410)
        if (method != "GET") return failure(403)
        return when (val route = classify(url)) {
            is PreviewWebRoute.Local -> serveLocal(route, mainFrame)
            is PreviewWebRoute.Asset -> {
                if (!markdown || mainFrame) return failure(403)
                try {
                    source.checkCurrent()
                    val bytes = readBounded(assets.open("markdown/${route.name}"), PreviewLimits.RESOURCE_BYTES, checkSource = false)
                    source.checkCurrent()
                    response(assetMime(route.name), bytes, checkSource = false)
                } catch (_: Exception) {
                    reportError(404)
                    failure(404)
                }
            }
            PreviewWebRoute.External, PreviewWebRoute.Denied -> failure(403)
        }
    }

    private fun serveLocal(route: PreviewWebRoute.Local, mainFrame: Boolean): WebResourceResponse {
        return try {
            source.checkCurrent()
            val resolved = source.resolve(route.relative, source.entryPath)
            source.checkCurrent()
            if (mainFrame && resolved != documentPath) return failure(403)
            val mime = PreviewTypes.mime(resolved, if (resolved == documentPath) entryMime else "")
            if (mainFrame && !markdown && mime !in setOf("text/html", "application/xhtml+xml")) return failDocument(415)
            if (!mainFrame && (mime.startsWith("audio/") || mime.startsWith("video/") ||
                    mime in setOf("text/html", "application/xhtml+xml", "application/pdf"))
            ) return failure(403)
            val limit = if (mainFrame || mime.startsWith("text/")) {
                PreviewLimits.TEXT_BYTES
            } else {
                PreviewLimits.RESOURCE_BYTES
            }
            val bytes = readBounded(source.openRead(resolved), limit)
            source.checkCurrent()
            if (!isAvailable()) return failure(410)
            if (mainFrame && markdown) {
                val template = readBounded(assets.open("markdown/preview.html"), PreviewLimits.TEXT_BYTES, checkSource = false)
                    .toString(Charsets.UTF_8)
                source.checkCurrent()
                val text = readPreviewText(ByteArrayInputStream(bytes), bytes.size).text
                val html = markdownHtml(
                    template, text, assetBase, dark,
                    highlightCode = bytes.size <= PreviewLimits.MARKDOWN_HIGHLIGHT_BYTES,
                )
                response("text/html", html.toByteArray(Charsets.UTF_8))
            } else {
                response(mime, bytes)
            }
        } catch (_: PreviewResourceTooLarge) {
            if (mainFrame) reportError(413)
            failure(413)
        } catch (_: Exception) {
            if (mainFrame || !source.valid.value) reportError(404)
            failure(404)
        }
    }

    private fun readBounded(input: InputStream, limit: Int, checkSource: Boolean = true): ByteArray {
        return track(input, checkSource).use { stream ->
            val output = ByteArrayOutputStream(minOf(limit, 16 * 1024))
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = stream.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                if (count < 0) break
                if (count == 0) throw IOException("Preview read made no progress")
                output.write(buffer, 0, count)
                if (output.size() > limit) throw PreviewResourceTooLarge()
            }
            output.toByteArray()
        }
    }

    private fun response(mime: String, bytes: ByteArray, checkSource: Boolean = true): WebResourceResponse {
        if (!isAvailable()) return failure(410)
        return WebResourceResponse(
            mime,
            if (mime.startsWith("text/") || mime in setOf("application/javascript", "application/json", "image/svg+xml")) "UTF-8" else null,
            200,
            "OK",
            RESPONSE_HEADERS,
            track(ByteArrayInputStream(bytes), checkSource),
        )
    }

    private fun track(input: InputStream, checkSource: Boolean): InputStream {
        val stream = object : InputStream() {
            private val streamClosed = AtomicBoolean(false)
            private fun checkOpen() {
                if (streamClosed.get() || !isAvailable()) throw IOException("Preview closed")
                if (checkSource) source.checkCurrent()
            }
            private fun <T> readChecked(read: () -> T): T = try {
                checkOpen()
                read().also { checkOpen() }
            } catch (cancelled: CancellationException) {
                // Chromium handles IOException from response streams, but cancellation escaping JNI is fatal.
                throw IOException("Preview read cancelled", cancelled)
            }
            override fun read(): Int = readChecked { input.read() }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                readChecked { input.read(buffer, offset, length) }
            override fun skip(count: Long): Long = readChecked { input.skip(count) }
            override fun available(): Int = readChecked { input.available() }
            override fun close() {
                if (streamClosed.compareAndSet(false, true)) {
                    streams.remove(this)
                    try {
                        input.close()
                    } catch (cancelled: CancellationException) {
                        throw IOException("Preview read cancelled", cancelled)
                    }
                }
            }
        }
        streams.add(stream)
        if (!isAvailable()) {
            stream.close()
            throw IOException("Preview closed")
        }
        return stream
    }

    private fun isAvailable(): Boolean = !closed.get() && source.valid.value

    private fun failDocument(status: Int): WebResourceResponse {
        reportError(status)
        return failure(status)
    }

    private fun reportError(status: Int) {
        if (!closed.get() && errorReported.compareAndSet(false, true)) onError(status)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            streams.toList().forEach { runCatching { it.close() } }
        }
    }

    private class PreviewResourceTooLarge : IOException()

    companion object {
        internal val MARKDOWN_ASSETS = setOf(
            "marked.min.js", "purify.min.js", "highlight.min.js",
            "github-markdown-dark.css", "github-markdown-light.css",
            "highlight-github-dark.min.css", "highlight-github.min.css",
        )
        internal const val CONTENT_SECURITY_POLICY = "default-src 'none'; " +
            "script-src 'self' 'unsafe-inline'; script-src-attr 'unsafe-inline'; " +
            "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; " +
            "connect-src 'none'; form-action 'none'; object-src 'none'; frame-src 'none'; " +
            "child-src 'none'; worker-src 'none'; media-src 'none'; manifest-src 'none'; " +
            "base-uri 'none'; frame-ancestors 'none'; sandbox allow-scripts allow-same-origin"
        private val RESPONSE_HEADERS = mapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
            "Content-Security-Policy" to CONTENT_SECURITY_POLICY,
            "Referrer-Policy" to "no-referrer",
            "X-DNS-Prefetch-Control" to "off",
            "Permissions-Policy" to "camera=(), microphone=(), geolocation=(), payment=(), usb=()",
            "Cross-Origin-Resource-Policy" to "same-origin",
        )

        internal fun markdownHtml(
            template: String,
            text: String,
            assetBase: String,
            dark: Boolean,
            highlightCode: Boolean = true,
        ): String {
            val source = JsonPrimitive(text).toString()
                .replace("<", "\\u003c")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
            return template
                .replace("__ASSET_BASE__", assetBase)
                .replace("__MD_CSS__", if (dark) "github-markdown-dark.css" else "github-markdown-light.css")
                .replace("__HL_CSS__", if (dark) "highlight-github-dark.min.css" else "highlight-github.min.css")
                .replace("__HIGHLIGHT_SCRIPT__", if (highlightCode) "<script src=\"${assetBase}highlight.min.js\"></script>" else "")
                .replace("__HIGHLIGHT_ENABLED__", highlightCode.toString())
                .replace("__BG__", if (dark) "#0d1117" else "#ffffff")
                .replace("__MD_JSON__", source)
        }

        private fun assetMime(name: String): String =
            if (name.endsWith(".css")) "text/css" else "application/javascript"

        private fun failure(status: Int): WebResourceResponse = WebResourceResponse(
            "text/plain", "UTF-8", status,
            when (status) {
                410 -> "Gone"
                413 -> "Payload Too Large"
                415 -> "Unsupported Media Type"
                404 -> "Not Found"
                else -> "Forbidden"
            },
            RESPONSE_HEADERS,
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
