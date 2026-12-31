package com.aicode.feature.apkanalysis.domain

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val ASSET_LIMIT = 4L * 1024 * 1024
private const val PIXEL_LIMIT = 4L * 1024 * 1024
private const val THUMB_EDGE = 512
private const val THUMB_BYTES = 24 * 1024
private val previewTag = Regex("[A-Za-z_][A-Za-z0-9_.$-]{0,95}")
private val resourceReference = Regex("[@?](?:0x[0-9a-fA-F]{8}|\\+?(?:android:)?[a-z]+/[a-zA-Z0-9_]+)")
private val fileResourceTypes = setOf("anim", "animator", "color", "drawable", "font", "interpolator", "layout", "menu", "mipmap", "navigation", "raw", "transition", "xml")
private val previewScalar = Regex("-?[0-9]+(?:\\.[0-9]+)?(?:dp|dip|sp|px|pt|mm|in|%)?|#[0-9a-fA-F]{3,8}|0x[0-9a-fA-F]{1,8}|true|false|match_parent|wrap_content|fill_parent|vertical|horizontal|visible|invisible|gone|normal|italic")
private val previewAttributes = setOf("width", "height", "viewportWidth", "viewportHeight", "alpha", "fillColor", "strokeColor",
    "strokeWidth", "fillAlpha", "strokeAlpha", "rotation", "tint", "color", "orientation", "layout_width", "layout_height",
    "layout_weight", "padding", "visibility", "fontWeight", "fontStyle", "weight", "style", "viewBox")

private data class ImageHeader(val format: String, val width: Int, val height: Int) {
    init {
        if (width <= 0 || height <= 0) throw ApkDecodeFailed()
        if (width > 8192 || height > 8192 || width.toLong() * height > PIXEL_LIMIT) throw ApkLimitExceeded()
    }
}

private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 255
private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff

private fun ByteBuffer.pngHeader(checkpoint: () -> Unit): ImageHeader {
    if (limit() < 33 || getLong(0) != 0x89504e470d0a1a0auL.toLong() || getInt(8) != 13 || getInt(12) != 0x49484452) throw ApkDecodeFailed()
    val header = ImageHeader("png", getInt(16), getInt(20))
    val depths = when (u8(25)) {
        0 -> setOf(1, 2, 4, 8, 16)
        2, 4, 6 -> setOf(8, 16)
        3 -> setOf(1, 2, 4, 8)
        else -> throw ApkDecodeFailed()
    }
    if (u8(24) !in depths || u16(26) != 0 || u8(28) > 1) throw ApkDecodeFailed()
    var at = 8
    var pixels = false
    val crc = CRC32()
    var chunks = 0
    while (at <= limit() - 12) {
        if (chunks++ >= 8192) throw ApkLimitExceeded()
        checkpoint()
        val size = getInt(at)
        if (size !in 0..limit() - at - 12) throw ApkDecodeFailed()
        crc.reset()
        crc.update(array(), at + 4, size + 4)
        if (crc.value.toInt() != getInt(at + 8 + size)) throw ApkDecodeFailed()
        when (getInt(at + 4)) {
            0x49484452 -> if (at != 8) throw ApkDecodeFailed()
            0x6163544c, 0x6663544c, 0x66644154 -> throw ApkDecodeFailed()
            0x49444154 -> if (size > 0) pixels = true
            0x49454e44 -> if (pixels && size == 0 && at + 12 == limit()) return header else throw ApkDecodeFailed()
        }
        at += size + 12
    }
    throw ApkDecodeFailed()
}

private fun ByteBuffer.jpegHeader(checkpoint: () -> Unit): ImageHeader {
    if (limit() < 16 || u16(0) != 0xffd8 || u16(limit() - 2) != 0xffd9) throw ApkDecodeFailed()
    var at = 2
    var header: ImageHeader? = null
    var markers = 0
    while (at <= limit() - 4) {
        if (markers++ >= 8192) throw ApkLimitExceeded()
        checkpoint()
        if (u8(at++) != 255) throw ApkDecodeFailed()
        val marker = u8(at++)
        if (marker == 255) { at--; continue }
        val size = u16(at)
        if (size !in 2..limit() - at) throw ApkDecodeFailed()
        if (marker in 0xc0..0xc2) {
            if (header != null || size < 11 || u8(at + 2) != 8 || size != 8 + 3 * u8(at + 7)) throw ApkDecodeFailed()
            header = ImageHeader("jpeg", u16(at + 5), u16(at + 3))
        }
        if (marker == 0xda) return header?.takeIf { size >= 8 && at + size < limit() - 2 } ?: throw ApkDecodeFailed()
        at += size
    }
    throw ApkDecodeFailed()
}

private fun ByteBuffer.webpHeader(checkpoint: () -> Unit): ImageHeader {
    order(ByteOrder.LITTLE_ENDIAN)
    if (limit() < 26 || getInt(0) != 0x46464952 || getInt(4) != limit() - 8 || getInt(8) != 0x50424557) throw ApkDecodeFailed()
    var at = 12
    var canvas: ImageHeader? = null
    var image: ImageHeader? = null
    var chunks = 0
    while (at <= limit() - 8) {
        if (chunks++ >= 8192) throw ApkLimitExceeded()
        checkpoint()
        val size = getInt(at + 4)
        val start = at + 8
        if (size !in 0..limit() - start) throw ApkDecodeFailed()
        when (getInt(at)) {
            0x58385056 -> {
                if (at != 12 || size != 10 || u8(start) and 2 != 0) throw ApkDecodeFailed()
                canvas = ImageHeader("webp", (getInt(start + 4) and 0xffffff) + 1, (getInt(start + 6) ushr 8) + 1)
            }
            0x4c385056 -> {
                if (image != null || size < 5 || u8(start) != 0x2f) throw ApkDecodeFailed()
                val bits = getInt(start + 1)
                image = ImageHeader("webp", (bits and 0x3fff) + 1, ((bits ushr 14) and 0x3fff) + 1)
            }
            0x20385056 -> {
                if (image != null || size < 10 || (getInt(start + 2) ushr 8) != 0x2a019d) throw ApkDecodeFailed()
                image = ImageHeader("webp", u16(start + 6) and 0x3fff, u16(start + 8) and 0x3fff)
            }
            0x4d494e41, 0x464d4e41 -> throw ApkDecodeFailed()
        }
        at = start + size + (size and 1)
    }
    if (at != limit() || canvas != null && canvas != image) throw ApkDecodeFailed()
    return image ?: throw ApkDecodeFailed()
}

private fun ImageHeader.thumbnail(input: ByteArray, maxBytes: Int, checkpoint: () -> Unit): JsonObject? {
    if (Build.VERSION.SDK_INT < 26 || maxBytes <= 0) return null
    try {
        checkpoint()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        BitmapFactory.decodeByteArray(input, 0, input.size, options)
        if (options.outMimeType != "image/$format" || options.outWidth != width || options.outHeight != height) return null
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = 1
        while (maxOf(width, height) > THUMB_EDGE * options.inSampleSize) options.inSampleSize *= 2
        checkpoint()
        val decoded = BitmapFactory.decodeByteArray(input, 0, input.size, options) ?: return null
        var scaled = decoded
        try {
            if (decoded.width !in 1..THUMB_EDGE || decoded.height !in 1..THUMB_EDGE) return null
            val output = ByteArrayOutputStream()
            while (true) {
                checkpoint()
                output.reset()
                if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, output)) return null
                checkpoint()
                if (output.size() in 1..maxBytes) return buildJsonObject {
                    put("thumbnailPng", Base64.getEncoder().encodeToString(output.toByteArray()))
                    put("thumbnailWidth", scaled.width)
                    put("thumbnailHeight", scaled.height)
                }
                if (maxOf(scaled.width, scaled.height) <= 16) return null
                val previous = scaled
                scaled = Bitmap.createScaledBitmap(decoded, maxOf(1, previous.width / 2), maxOf(1, previous.height / 2), true)
                if (previous !== decoded) previous.recycle()
            }
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    } catch (_: OutOfMemoryError) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
}

private fun textElements(bytes: ByteArray, checkpoint: () -> Unit): List<ApkManifestElement> {
    if (bytes.size > 512 * 1024) throw ApkLimitExceeded()
    val text = try { bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF") }
        catch (_: CharacterCodingException) { throw ApkDecodeFailed() }
    if ("<!DOCTYPE" in text || "<!ENTITY" in text) throw ApkDecodeFailed()
    val elements = mutableListOf<ApkManifestElement>()
    var depth = 0
    var attributesLeft = 50_000
    val handler = object : DefaultHandler() {
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()
        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            checkpoint()
            attributesLeft -= attributes.length
            if (depth >= 128 || elements.size >= 10_000 || attributesLeft < 0 || attributes.length > 200 || qName.length > 512) throw ApkLimitExceeded()
            val attrs = List(attributes.length) { i ->
                val name = attributes.getQName(i).substringAfter(':')
                val value = attributes.getValue(i)
                if (name.length > 512 || value.length > 4096) throw ApkLimitExceeded()
                ApkManifestAttribute(null, name, value)
            }
            elements.add(ApkManifestElement(depth++, null, qName.substringAfter(':'), attrs))
        }
        override fun endElement(uri: String?, localName: String?, qName: String) { depth-- }
    }
    try {
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }
        factory.newSAXParser().parse(InputSource(StringReader(text)), handler)
    } catch (_: SAXException) {
        throw ApkDecodeFailed()
    } catch (_: ParserConfigurationException) {
        throw ApkDecodeFailed()
    }
    if (elements.isEmpty()) throw ApkDecodeFailed()
    return elements
}

private fun ApkPage.xmlStructure(entry: String, resourceType: String?, bytes: ByteArray, checkpoint: () -> Unit): JsonObject {
    val binary = bytes.firstOrNull()?.toInt() == 3
    val nodes = if (binary) parseBinaryXml(bytes, checkpoint)?.elements ?: throw ApkDecodeFailed() else textElements(bytes, checkpoint)
    val root = nodes.first().name
    val kind = when {
        resourceType == "layout" -> "layout"
        root in setOf("vector", "animated-vector", "svg") -> "vector"
        root == "font-family" -> "font"
        resourceType == null && (entry.startsWith("res/layout/") || entry.startsWith("res/layout-") ||
            root.endsWith("Layout") || root == "layout") -> "layout"
        else -> "xml"
    }
    val parents = IntArray(128)
    var paths = 0
    for ((index, node) in nodes.withIndex()) {
        if (index % 128 == 0) checkpoint()
        if (node.name == "path") paths++
        add { buildJsonObject {
            put("index", index)
            put("depth", node.depth)
            if (node.depth > 0) put("parent", parents[node.depth - 1])
            put("name", node.name.takeIf(previewTag::matches))
            put("attributeCount", node.attributes.size)
            val attrs = node.attributes.asSequence().mapNotNull { attr ->
                if (!previewTag.matches(attr.name)) return@mapNotNull null
                val value = attr.value
                when {
                    attr.referenceId != null -> (if (value.startsWith('?')) "?" else "@") + attr.referenceId.resourceHex()
                    attr.name in previewAttributes && value.length <= 32 && previewScalar.matches(value) -> value
                    value.length <= 48 && resourceReference.matches(value) -> value
                    else -> null
                }?.let { attr.name to it }
            }.take(10).toList()
            put("attributes", buildJsonObject { for ((name, value) in attrs) put(name, value) })
            node.attributes.firstOrNull { it.name == "pathData" || it.name == "d" }?.let { put("pathDataLength", it.value.length) }
        } }
        parents[node.depth] = index
    }
    return buildJsonObject {
        put("kind", kind)
        put("format", if (binary) "axml" else "xml")
        put("root", root.takeIf(previewTag::matches))
        put("nodeCount", nodes.size)
        if (kind == "vector") put("pathCount", paths)
    }
}

private fun ApkPage.fontStructure(data: ByteBuffer, checkpoint: () -> Unit): JsonObject {
    if (data.limit() < 12) throw ApkDecodeFailed()
    val format = when (data.getInt(0)) {
        0x00010000, 0x74727565 -> "ttf"
        0x4f54544f -> "otf"
        else -> throw ApkDecodeFailed()
    }
    val count = data.u16(4)
    if (count > 256) throw ApkLimitExceeded()
    if (count == 0 || count > (data.limit() - 12) / 16) throw ApkDecodeFailed()
    val seen = hashSetOf<String>()
    var glyphs: Int? = null
    var units: Int? = null
    var weight: Int? = null
    repeat(count) { index ->
        checkpoint()
        val at = 12 + index * 16
        val tag = String(data.array(), at, 4, Charsets.US_ASCII)
        val start = data.getInt(at + 8)
        val size = data.getInt(at + 12)
        if (tag.any { it !in ' '..'~' } || !seen.add(tag) || start !in 12 + count * 16..data.limit() ||
            size !in 0..data.limit() - start) throw ApkDecodeFailed()
        when (tag) {
            "maxp" -> if (size >= 6) glyphs = data.u16(start + 4)
            "head" -> if (size >= 20) units = data.u16(start + 18)
            "OS/2" -> if (size >= 6) weight = data.u16(start + 4)
        }
        add { buildJsonObject { put("tag", tag); put("offset", start); put("bytes", size) } }
    }
    return buildJsonObject {
        put("kind", "font")
        put("format", format)
        put("tableCount", count)
        put("glyphCount", glyphs)
        put("unitsPerEm", units)
        put("weight", weight)
    }
}

private data class PreviewConfigurations(val source: String, val resourceType: String? = null)

private fun ApkArchive.previewConfigurations(
    entry: String, page: ApkPage, gaps: MutableSet<String>, checkpoint: () -> Unit,
): PreviewConfigurations {
    if (!entry.startsWith("res/")) return PreviewConfigurations("none")
    val filesByPath = HashMap<String, ApkFile>(files.size)
    for ((i, item) in files.withIndex()) {
        if (i % 256 == 0) checkpoint()
        if (item.path.startsWith("res/") && ':' !in item.path && '\\' !in item.path &&
            item.path.split('/').none { it.isBlank() || it == "." || it == ".." }) filesByPath[item.path] = item
    }
    val table = resourceTable
    if (table == null && files.any { it.path == "resources.arsc" }) gaps.add("resource_table_unavailable")
    val types = mutableSetOf<String>()
    var visited = 0
    if (table != null) for (resource in table.resources) {
        if (visited++ % 256 == 0) checkpoint()
        val type = resource.name.substringAfter(':').substringBefore('/')
        if (type !in fileResourceTypes) continue
        val values = table.values[resource.id] ?: continue
        if (values.none {
            if (visited++ % 256 == 0) checkpoint()
            it.type == 3 && it.attribute == null && it.value == entry
        }) continue
        types.add(type)
        for (value in values) {
            if (visited++ % 256 == 0) checkpoint()
            val item = filesByPath[value.value]
            if (value.type != 3 || value.attribute != null || item == null) {
                gaps.add("unresolved_configuration")
                continue
            }
            val config = value.config
            page.add { buildJsonObject {
                put("resourceId", resource.id.toInt().resourceHex())
                put("entry", item.path)
                put("selected", item.path == entry)
                put("bytes", item.bytes)
                put("locale", config.locale.takeIf { it.all { c -> c.isLetterOrDigit() || c == '-' } })
                put("orientation", when (config.orientation) { 0 -> "default"; 1 -> "portrait"; 2 -> "landscape"; 3 -> "square"; else -> "unknown" })
                put("theme", when (config.nightMode) { 0 -> "default"; 0x10 -> "light"; 0x20 -> "dark"; else -> "unknown" })
                put("density", config.density)
                put("sdk", config.sdk)
            } }
        }
    }
    if (page.matched > 0) return PreviewConfigurations("resource_table", types.singleOrNull())
    val directory = entry.substringAfter('/').substringBefore('/')
    val prefix = directory.substringBefore('-')
    val name = entry.substringAfterLast('/').substringBefore('.')
    if (prefix !in fileResourceTypes || entry.count { it == '/' } != 2) return PreviewConfigurations("none")
    val language = Regex("[a-z]{2}|b\\+[a-zA-Z0-9+]{2,32}")
    for ((i, item) in files.withIndex()) {
        if (i % 256 == 0) checkpoint()
        if (item.path !in filesByPath || item.path.substringAfterLast('/').substringBefore('.') != name || item.path.count { it == '/' } != 2) continue
        val folder = item.path.substringAfter('/').substringBefore('/')
        if (folder.substringBefore('-') != prefix) continue
        page.add { buildJsonObject {
            val qualifiers = folder.split('-').drop(1)
            val locale = qualifiers.firstOrNull(language::matches)?.removePrefix("b+")?.replace('+', '-')
            val region = qualifiers.firstOrNull { it.length == 3 && it.startsWith('r') && it.drop(1).all(Char::isUpperCase) }
            put("entry", item.path)
            put("selected", item.path == entry)
            put("bytes", item.bytes)
            put("locale", listOfNotNull(locale, region?.drop(1)).joinToString("-"))
            put("orientation", when { "land" in qualifiers -> "landscape"; "port" in qualifiers -> "portrait"; else -> "default" })
            put("theme", when { "night" in qualifiers -> "dark"; "notnight" in qualifiers -> "light"; else -> "default" })
        } }
    }
    return PreviewConfigurations(if (page.matched > 0) "directory_hint" else "none")
}

internal fun ApkReport.assetPreview(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    checkpoint()
    val entry = request.entry ?: throw ApkEntryMissing()
    val item = archive.files.firstOrNull { it.path == entry } ?: throw ApkEntryMissing()
    if (item.bytes > ASSET_LIMIT || item.packedBytes > 2 * ASSET_LIMIT) throw ApkLimitExceeded()
    val bytes = ZipFile(file).use { it.readApkEntry(entry, ASSET_LIMIT, checkpoint) }
    if (item.crc32 != null && CRC32().apply { update(bytes) }.value != item.crc32) throw InvalidApk()
    val data = ByteBuffer.wrap(bytes)
    val rows = ApkPage(request)
    val configs = ApkPage(request)
    val gaps = linkedSetOf<String>()
    val preview = archive.previewConfigurations(entry, configs, gaps, checkpoint)
    var header: ImageHeader? = null
    val details = when (val extension = entry.substringAfterLast('.').lowercase()) {
        "xml", "svg" -> rows.xmlStructure(entry, preview.resourceType, bytes, checkpoint)
        "ttf", "otf" -> rows.fontStructure(data, checkpoint)
        else -> {
            val dimensions = when (extension) {
                "png" -> data.pngHeader(checkpoint)
                "jpg", "jpeg" -> data.jpegHeader(checkpoint)
                "webp" -> data.webpHeader(checkpoint)
                else -> throw ApkDecodeFailed()
            }
            header = dimensions
            buildJsonObject {
                put("kind", "bitmap")
                put("format", dimensions.format)
                put("width", dimensions.width)
                put("height", dimensions.height)
            }
        }
    }
    val items = rows.items
    val configurations = configs.items
    val available = minOf(
        maxOf(items.size, configurations.size),
        if (rows.nextOffset == null) request.limit else items.size,
        if (configs.nextOffset == null) request.limit else configurations.size,
    )
    var count = 0
    var chars = 34_000
    var remaining = 52 * 1024
    while (count < available) {
        val pair = listOfNotNull(items.getOrNull(count), configurations.getOrNull(count)).joinToString(",")
        val length = pair.toByteArray().size
        if (pair.length + 2 > chars || length + 2 > remaining) break
        chars -= pair.length + 2
        remaining -= length + 2
        count++
    }
    if (count == 0 && available > 0) throw ApkLimitExceeded()
    val next = (request.offset + count).takeIf { it < maxOf(rows.matched, configs.matched) }
    val thumbnail = if (request.section == "preview" && header != null) {
        val budget = minOf(THUMB_BYTES, (minOf(chars, remaining) + 2048) / 4 * 3)
        header.thumbnail(bytes, budget, checkpoint).also { if (it == null) gaps.add("thumbnail_unavailable") }
    } else null
    val result = buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        put("entry", entry)
        put("bytes", item.bytes)
        put("packedBytes", item.packedBytes)
        details.forEach { (key, value) -> put(key, value) }
        thumbnail?.forEach { (key, value) -> put(key, value) }
        put("configurationSource", preview.source)
        put("configurationCount", configs.matched)
        put("configurations", JsonArray(configurations.take(count)))
        put("items", JsonArray(items.take(count)))
        put("offset", request.offset)
        put("nextOffset", next)
        put("gaps", JsonArray(gaps.map(::JsonPrimitive)))
        put("complete", next == null && gaps.isEmpty())
    }
    checkpoint()
    val encoded = result.toString()
    if (encoded.length > 40_000 || encoded.toByteArray().size > 64 * 1024) throw ApkLimitExceeded()
    return result
}
