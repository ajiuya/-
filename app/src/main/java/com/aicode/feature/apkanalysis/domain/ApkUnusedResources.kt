package com.aicode.feature.apkanalysis.domain

import java.io.IOException
import java.util.zip.ZipFile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ApkStudy.unusedResources() {
    val table = archive.resourceTable ?: return page.skip("resources.arsc",
        if (archive.files.any { it.path == "resources.arsc" }) "unreadable_table" else "missing_table")
    if (table.values.size != table.resources.size) return page.skip("resources.arsc", "incomplete_values")
    val unseen = hashSetOf<Int>()
    val fields = hashSetOf<String>()
    val attrs = hashSetOf<String>()
    var partial = false
    var symbolChars = 8_000_000
    fun gap(entry: String, reason: String) {
        partial = true
        page.skip(entry, reason)
    }
    fun remember(target: MutableSet<String>, key: String, entry: String) {
        if (symbolChars < 0 || key in target) return
        symbolChars -= key.length
        if (symbolChars < 0 || target.size >= 100_000) {
            symbolChars = -1
            gap(entry, "resource_symbol_limit")
        } else target.add(key)
    }
    for ((i, item) in table.resources.withIndex()) {
        if (i % 256 == 0) checkpoint()
        unseen.add(item.id.toInt())
    }
    var values = 0
    for (variants in table.values.values) for (value in variants) {
        if (values++ % 256 == 0) checkpoint()
        value.reference?.let { unseen.remove(it.toInt()) }
        value.attribute?.let { unseen.remove(it.toInt()) }
        value.parent?.let { unseen.remove(it.toInt()) }
    }
    val tableHits = table.resources.size - unseen.size
    var xmlScanned = 0
    fun consumeXml(entry: String, xml: ApkBinaryManifest?) {
        if (xml == null) return gap(entry, "unreadable_binary_xml")
        xmlScanned++
        for ((i, node) in xml.elements.withIndex()) {
            if (i % 64 == 0) checkpoint()
            for (attr in node.attributes) {
                attr.referenceId?.let { unseen.remove(it) }
                if (attr.namespace != null && attr.namespace != ANDROID_NAMESPACE) remember(attrs, attr.name, entry)
            }
        }
    }
    consumeXml("AndroidManifest.xml", archive.binaryManifest)
    ZipFile(file).use { zip ->
        var remaining = 16L * 1024 * 1024
        var entries = 0
        for (entry in archive.files) {
            checkpoint()
            val path = entry.path
            if (!path.startsWith("res/") || !path.endsWith(".xml", true)) continue
            if (entry.bytes > XML_ENTRY_LIMIT) {
                gap(path, "xml_entry_limit")
                continue
            }
            if (++entries > 1024 || entry.bytes > remaining) {
                gap(path, "xml_batch_limit")
                break
            }
            remaining -= entry.bytes
            val xml = try {
                parseBinaryXml(zip.readApkEntry(path, XML_ENTRY_LIMIT, checkpoint), checkpoint)
            } catch (limit: ApkLimitExceeded) {
                throw limit
            } catch (_: IOException) {
                null
            }
            consumeXml(path, xml)
        }
    }
    val xmlHits = table.resources.size - unseen.size - tableHits
    var literalSites = 0
    var dynamicLookup = false
    var targetChars = 24_000_000
    for (part in parts) {
        checkpoint()
        if (!part.callsComplete) gap(part.dex, "partial_references")
        page.dynamicCalls += part.dynamicCalls
        part.resourceSites(unseen) { _, _, id ->
            unseen.remove(id)
            literalSites++
        }
        if (symbolChars >= 0) part.staticIntReads { owner, name ->
            val type = owner.substringAfterLast('.').takeIf { it.startsWith("R\$") } ?: return@staticIntReads
            remember(fields, "${owner.substringBeforeLast('.', "")}:${type.substring(2)}/$name", part.dex)
        }
        if (!dynamicLookup && targetChars >= 0) {
            val visited = BooleanArray(part.count)
            part.sites(strings = false) { _, _, _, target, _ ->
                if (dynamicLookup || visited[target] || targetChars < 0) return@sites
                visited[target] = true
                val method = part.method(target)
                targetChars -= method.owner.length + method.name.length + method.descriptor.length
                if (targetChars < 0) gap(part.dex, "lookup_scan_limit")
                if (method.owner == "android.content.res.Resources" && method.name == "getIdentifier") {
                    dynamicLookup = true
                    page.skip(part.dex, "dynamic_resource_lookup")
                }
            }
        }
    }
    val incomplete = partial || parts.size != archive.dex.size || page.dynamicCalls > 0
    var fieldHits = 0
    var attrHits = 0
    for ((i, item) in table.resources.withIndex()) {
        if (i % 256 == 0) checkpoint()
        val id = item.id.toInt()
        if (id !in unseen) continue
        val name = item.name.substringAfter(':')
        if (name.startsWith("attr/") && name.substringAfter('/') in attrs) {
            unseen.remove(id)
            attrHits++
        } else if ("${item.name.substringBefore(':')}:${name.replace('.', '_')}" in fields) {
            unseen.remove(id)
            fieldHits++
        }
    }
    val excluded = buildJsonObject {
        put("tableReferences", tableHits)
        put("xmlReferences", xmlHits)
        put("dexIntegerCandidates", literalSites)
        put("xmlAttributeNames", attrHits)
        put("staticRFieldNames", fieldHits)
    }
    for ((i, item) in table.resources.withIndex()) {
        if (i % 256 == 0) checkpoint()
        val id = item.id.toInt()
        if (id !in unseen) continue
        val query = request.query
        if (!item.name.contains(query, true) && !id.resourceHex().contains(query, true) && !item.id.toString().contains(query)) continue
        page.add {
            put("kind", "unused_resource_candidate")
            put("resourceId", id.resourceHex())
            put("name", item.name)
            put("configurations", item.configurations)
            put("evidence", "no_incoming_reference_in_scanned_table_xml_or_dex")
            put("xmlScanned", xmlScanned)
            put("tableValuesScanned", values)
            put("excludedIdsByFirstEvidence", excluded)
            put("partialScan", incomplete)
            put("getIdentifierObserved", dynamicLookup)
            put("confidence", if (incomplete || dynamicLookup) "low" else "static_only")
        }
    }
}
