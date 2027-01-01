package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val XML_ENTRY_LIMIT = 4L * 1024 * 1024
internal fun Int.resourceHex() = "0x${toUInt().toString(16).padStart(8, '0')}"

internal fun ApkReport.xmlView(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val entry = request.entry ?: "AndroidManifest.xml"
    val xml = if (entry == "AndroidManifest.xml") archive.binaryManifest else ZipFile(file).use { zip ->
        parseBinaryXml(zip.readApkEntry(entry, XML_ENTRY_LIMIT, checkpoint), checkpoint)
    }
    if (xml == null) throw ApkDecodeFailed()
    val page = ApkPage(request)
    val parents = mutableListOf<Int>()
    for ((i, node) in xml.elements.withIndex()) {
        checkpoint()
        while (parents.size > node.depth) parents.removeAt(parents.lastIndex)
        if (!page.add {
            buildJsonObject {
                put("index", i)
                put("parent", parents.lastOrNull())
                put("depth", node.depth)
                put("name", node.name)
                put("namespace", node.namespace)
                put("attributes", JsonArray(node.attributes.map { attr -> buildJsonObject {
                    put("namespace", attr.namespace)
                    put("name", attr.name)
                    if (node.name != "meta-data" || attr.name != "value") put("value", attr.value)
                    if (attr.referenceId != null) put("resourceId", attr.referenceId.resourceHex())
                } }))
            }
        }) break
        parents.add(i)
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("entry", entry)
        put("nodeCount", xml.elements.size)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
    }
}
