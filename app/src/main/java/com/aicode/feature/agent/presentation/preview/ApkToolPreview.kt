package com.aicode.feature.agent.presentation.preview

import com.aicode.feature.apkanalysis.domain.ApkTool
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

private const val MAX_REPORT_BYTES = 64 * 1024
private const val MAX_THUMB_BYTES = 24 * 1024
private const val MAX_THUMB_EDGE = 512
private val reportTags = setOf("html", "head", "title", "meta", "body", "h1", "h2", "h3", "p", "table", "thead", "tbody",
    "tfoot", "tr", "th", "td", "b", "strong", "em", "span", "code", "br")

internal val ToolPreviewTarget.isApkAssetPreview get() = name == ApkTool.ASSET_PREVIEW.id
internal val ToolPreviewTarget.isApkReport get() = name == ApkTool.REPORT.id

private fun ToolPreviewTarget.apkPreviewData(safety: ToolPreviewSafety, section: String): JsonObject? {
    if (stage != ToolPreviewStage.COMPLETED || safety.bodyHidden || !safety.argumentsComplete) return null
    val envelope = parsePreviewObject(content) ?: return null
    if (envelope["status"] != JsonPrimitive("success") || "error" in envelope) return null
    val data = envelope["data"] as? JsonObject ?: return null
    if ("error" in data || data["password"] == JsonPrimitive(true) ||
        "status" in data && data["status"] != JsonPrimitive("success")) return null
    for (source in listOf(safety.parsed, data)) {
        if ("section" in source && source["section"] != JsonPrimitive(section)) return null
    }
    for (key in listOf("path", "entry")) {
        val path = data[key] ?: continue
        if (path !is JsonPrimitive || !path.isString || isSensitivePreviewPath(path.content)) return null
        if (key in safety.parsed && safety.parsed[key] != path) return null
    }
    return data
}

private fun JsonObject.withoutStudyPaths(field: String): JsonObject {
    val fields = toMutableMap()
    (get("items") as? JsonArray)?.let { rows ->
        fields["items"] = JsonArray(rows.take(32).map { if (it is JsonObject) JsonObject(it - field) else it })
    }
    (get("gaps") as? JsonArray)?.let { gaps ->
        fields["gaps"] = JsonArray(gaps.take(32).map { gap ->
            val text = (gap as? JsonPrimitive)?.content
            if (text != null && text.startsWith("~/workspace/")) JsonPrimitive(text.substringAfterLast(": ", "…")) else gap
        })
    }
    return JsonObject(fields)
}

internal fun ToolPreviewTarget.apkPreviewText(raw: String): String {
    val pathField = when (name) {
        ApkTool.SOURCE_LINK.id -> "sourcePath"
        ApkTool.SPLIT_VIEW.id -> "apk"
        else -> null
    }
    if (pathField == null && !isApkAssetPreview && !isApkReport) return raw
    val envelope = parsePreviewObject(raw) ?: return raw
    val data = envelope["data"] as? JsonObject ?: return raw
    if (pathField != null) return JsonObject(envelope + ("data" to data.withoutStudyPaths(pathField))).toString()
    val text = (data["html"] as? JsonPrimitive)?.content
    if ("thumbnailPng" !in data && (text == null || text.length <= 8_192)) return raw
    val fields = data.toMutableMap()
    if ("thumbnailPng" in fields) fields["thumbnailPng"] = JsonPrimitive("…")
    if (text != null && text.length > 8_192) fields["html"] = JsonPrimitive(text.take(8_192).safeUnicodeEnd() + "…")
    return JsonObject(envelope + ("data" to JsonObject(fields))).toString()
}

internal data class ApkReportBlock(
    val text: String = "",
    val heading: Boolean = false,
    val fields: List<Pair<String, String>> = emptyList(),
)

private fun Element.reportText(): String {
    val text = text()
    val bounded = text.take(1_024).safeUnicodeEnd()
    return safeToolPreviewText(bounded) + if (text.length > bounded.length) "…" else ""
}

internal fun ToolPreviewTarget.apkReportBlocks(safety: ToolPreviewSafety): List<ApkReportBlock> {
    if (!isApkReport) return emptyList()
    val data = apkPreviewData(safety, "html") ?: return emptyList()
    val html = (data["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return emptyList()
    if (html.length > MAX_REPORT_BYTES || html.isBlank() || html.toByteArray().size > MAX_REPORT_BYTES ||
        html.count { it == '<' } > 2_048) return emptyList()
    val document = try { Jsoup.parse(html) } catch (_: IllegalArgumentException) { return emptyList() }
    if (document.getAllElements().any { it !== document && it.normalName() !in reportTags }) return emptyList()
    val blocks = mutableListOf<ApkReportBlock>()
    for (block in document.body().children()) {
        if (blocks.size >= 256) return emptyList()
        when (block.normalName()) {
            "h1", "h2", "h3", "p" -> {
                val text = block.reportText()
                if (text.isNotBlank()) blocks += ApkReportBlock(text, heading = block.normalName() != "p")
            }
            "table" -> {
                if (block.getElementsByTag("table").size > 1) return emptyList()
                var labels = emptyList<String>()
                for (row in block.getElementsByTag("tr")) {
                    val cells = row.children()
                    if (cells.isEmpty()) continue
                    if (blocks.size >= 256 || cells.size > 8 || cells.any { it.normalName() != "td" && it.normalName() != "th" }) return emptyList()
                    if (cells.all { it.normalName() == "th" }) {
                        labels = cells.map { it.reportText() }
                        if (labels.any { it.length > 128 }) return emptyList()
                    } else if (labels.size == cells.size) {
                        val fields = labels.zip(cells) { label, cell ->
                            label to safeToolPreviewText("$label: ${cell.reportText()}").removePrefix("$label: ")
                        }
                        blocks += ApkReportBlock(fields = fields)
                    } else {
                        blocks += ApkReportBlock(cells.joinToString(" · ") { it.reportText() })
                    }
                }
            }
            else -> return emptyList()
        }
    }
    return blocks
}

private fun ByteArray.isStaticPng(data: JsonObject): Boolean {
    val input = ByteBuffer.wrap(this)
    if (size < 33 || input.long != 0x89504e470d0a1a0auL.toLong() || input.getInt(8) != 13 || input.getInt(12) != 0x49484452) return false
    val width = input.getInt(16)
    val height = input.getInt(20)
    if (width !in 1..MAX_THUMB_EDGE || height !in 1..MAX_THUMB_EDGE) return false
    if ("thumbnailWidth" in data && data["thumbnailWidth"] != JsonPrimitive(width) ||
        "thumbnailHeight" in data && data["thumbnailHeight"] != JsonPrimitive(height)) return false
    val crc = CRC32()
    var hasData = false
    while (input.remaining() >= 12) {
        val length = input.int
        if (length !in 0..input.remaining() - 8) return false
        val start = input.position()
        val type = String(this, start, 4, Charsets.US_ASCII)
        crc.reset()
        crc.update(this, start, length + 4)
        input.position(start + 4 + length)
        if (input.int != crc.value.toInt()) return false
        when (type) {
            "acTL", "fcTL", "fdAT" -> return false
            "IHDR" -> if (start != 12) return false
            "IDAT" -> if (length > 0) hasData = true
            "IEND" -> return hasData && length == 0 && !input.hasRemaining()
        }
    }
    return false
}

internal fun ToolPreviewTarget.apkThumbnailBytes(safety: ToolPreviewSafety): ByteArray? {
    if (!isApkAssetPreview) return null
    val data = apkPreviewData(safety, "preview") ?: return null
    if ("kind" in data && data["kind"] != JsonPrimitive("bitmap")) return null
    val encoded = (data["thumbnailPng"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (encoded.length !in 4..MAX_THUMB_BYTES / 3 * 4 || encoded.length % 4 != 0) return null
    val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return null }
    if (bytes.size > MAX_THUMB_BYTES || Base64.getEncoder().encodeToString(bytes) != encoded) return null
    return bytes.takeIf { it.isStaticPng(data) }
}
