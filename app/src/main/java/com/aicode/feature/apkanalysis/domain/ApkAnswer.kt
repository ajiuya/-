package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ApkPage(
    private val limit: Int,
    private val offset: Int = 0,
    inlineOnly: Boolean = true,
    metadata: JsonObject? = null,
) {
    constructor(request: ApkQuery) : this(request.limit, request.offset, request.inlineOnly)

    private val rows = ArrayList<JsonElement>(limit)
    private var remaining = 52 * 1024
    private var inlineChars = if (inlineOnly) 34_000 else Int.MAX_VALUE
    var matched = 0
        private set
    val nextOffset get() = (offset + rows.size).takeIf { it < matched }
    val items get() = JsonArray(rows)

    init {
        if (metadata != null) {
            val text = metadata.toString()
            remaining = minOf(remaining, 62 * 1024 - text.toByteArray().size)
            inlineChars = minOf(inlineChars, 38_000 - text.length)
            if (remaining < 0 || inlineChars < 0) throw ApkLimitExceeded()
        }
    }

    fun add(row: () -> JsonElement): Boolean {
        if (matched < offset) {
            matched++
            return true
        }
        if (rows.size < limit && remaining >= 0 && inlineChars >= 0) {
            val value = row()
            val text = value.toString()
            remaining -= text.toByteArray().size
            inlineChars -= text.length
            if (remaining >= 0 && inlineChars >= 0) rows.add(value) else if (rows.isEmpty()) throw ApkLimitExceeded()
        }
        matched++
        return nextOffset == null
    }
}

private fun ApkFile.details() = buildJsonObject {
    put("path", path)
    put("bytes", bytes)
    put("packedBytes", packedBytes)
}

private fun ApkResource.hexId() = "0x${id.toString(16).padStart(8, '0')}"

internal fun ApkReport.answer(request: ApkQuery, checkpoint: () -> Unit): JsonObject = buildJsonObject {
    val index = archive
    val xml = index.binaryManifest
    val manifest = xml?.declarations()
    put("section", request.section)
    put("sha256", sha256)
    put("offset", request.offset)
    fun String.hit() = contains(request.query, ignoreCase = true)
    fun <T> page(rows: List<T>, matches: (T) -> Boolean, render: (T) -> JsonElement) {
        val page = ApkPage(request)
        for ((i, row) in rows.withIndex()) {
            if (i % 256 == 0) checkpoint()
            if (request.query.isNotEmpty() && !matches(row)) continue
            page.add { render(row) }
        }
        put("items", page.items)
        put("matched", page.matched)
        put("nextOffset", page.nextOffset)
    }
    when (request.section) {
        "summary" -> {
            put("bytes", bytes)
            put("manifestAvailable", manifest != null)
            put("packageName", manifest?.packageName)
            put("versionName", manifest?.versionName)
            put("versionCode", manifest?.versionCode)
            put("minSdk", manifest?.minSdk)
            put("targetSdk", manifest?.targetSdk)
            put("permissions", manifest?.takeIf { it.permissionsComplete }?.permissions?.size)
            put("components", manifest?.takeIf { it.componentsComplete }?.components?.size)
            put("files", index.files.size)
            put("resources", index.resourceCount)
            put("assets", index.assetCount)
            put("dexFiles", index.dex.size)
            put("classesInReadableHeaders", index.classCount)
            put("unreadDexHeaders", index.dex.count { it.header == null })
            put("nativeLibraries", index.libraries.size)
            put("abis", JsonArray(index.abis.take(32).map(::JsonPrimitive)))
            put("abisTruncated", index.abis.size > 32)
            put("frameworkHints", JsonArray(index.frameworks.map(::JsonPrimitive)))
            put("signersAvailable", signerSha256 != null)
            put("certificateSha256", JsonArray(signerSha256.orEmpty().map(::JsonPrimitive)))
            put("signatureVerification", "not_performed")
        }
        "signers" -> {
            put("available", signerSha256 != null)
            put("signatureVerification", "not_performed")
            page(signerSha256.orEmpty(), { it.hit() }) { buildJsonObject { put("certificateSha256", it) } }
        }
        "permissions" -> {
            put("available", manifest != null)
            put("complete", manifest?.permissionsComplete == true)
            page(manifest?.permissions.orEmpty(), { it.hit() }, ::JsonPrimitive)
        }
        "components" -> {
            put("available", manifest != null)
            put("complete", manifest?.componentsComplete == true)
            page(manifest?.components.orEmpty(), { it.kind.hit() || it.name.hit() }) { component ->
                buildJsonObject { put("kind", component.kind); put("name", component.name) }
            }
        }
        "manifest" -> {
            put("available", xml != null)
            page(xml?.elements.orEmpty(), { node -> node.name.hit() || node.attributes.any { it.name.hit() } }) { node ->
                buildJsonObject {
                    put("name", node.name)
                    put("namespace", node.namespace)
                    put("depth", node.depth)
                    put("attributes", JsonArray(node.attributes.map { attr -> buildJsonObject {
                        put("name", attr.name)
                        put("namespace", attr.namespace)
                        if (attr.name != "value") put("value", attr.value)
                    } }))
                }
            }
        }
        "files" -> page(index.files, { it.path.hit() }, ApkFile::details)
        "resources" -> {
            put("available", index.resourceTable != null)
            page(index.resourceTable?.resources.orEmpty(), { it.name.hit() || it.hexId().hit() || it.id.toString() == request.query }) { resource ->
                buildJsonObject {
                    put("id", resource.hexId())
                    put("name", resource.name)
                    put("configurations", resource.configurations)
                }
            }
        }
        "libraries" -> page(index.libraries, { it.file.path.hit() || it.abi.hit() || it.header?.machine?.hit() == true }) { lib ->
            buildJsonObject {
                lib.file.details().forEach { (key, value) -> put(key, value) }
                put("abi", lib.abi)
                put("elfAvailable", lib.header != null)
                put("bits", lib.header?.bits)
                put("machine", lib.header?.machine)
                put("endian", lib.header?.endian)
            }
        }
        "dex" -> page(index.dex, { it.file.path.hit() }) { entry ->
            buildJsonObject {
                put("dex", entry.file.path)
                put("bytes", entry.file.bytes)
                put("headerAvailable", entry.header != null)
                put("version", entry.header?.version)
                put("classes", entry.header?.classes)
                put("methodIds", entry.header?.methods)
                put("fieldIds", entry.header?.fields)
            }
        }
        "classes" -> {
            put("complete", index.classesComplete)
            page(index.classes, { it.name.hit() }) { item -> buildJsonObject {
                put("name", item.name)
                put("dex", item.dex)
            } }
        }
        "members" -> {
            val members = requireNotNull(index.memberIndex)
            put("className", members.requestedClass)
            put("dex", members.dex)
            put("classFound", members.classFound)
            put("lookupComplete", members.lookupComplete)
            put("complete", members.complete)
            page(members.items, { it.signature.hit() || it.kind.hit() }) { item -> buildJsonObject {
                put("kind", item.kind)
                put("signature", item.signature)
                put("accessFlags", item.accessFlags)
                if (item.methodIndex != null) put("methodIndex", item.methodIndex)
            } }
        }
        "methods" -> {
            val scan = requireNotNull(index.methodSearch)
            put("methodIdsScanned", scan.methodIdsScanned)
            put("hasGaps", scan.hasGaps)
            put("definitionsComplete", scan.definitionsComplete)
            val page = ApkPage(request.limit)
            for (item in scan.hits) if (!page.add { buildJsonObject {
                put("dex", item.dex)
                put("methodIndex", item.methodIndex)
                put("ownerClass", item.ownerClass)
                put("name", item.name)
                put("signature", item.signature)
                put("definition", item.definition)
                put("accessFlags", item.accessFlags)
            } }) break
            put("nextOffset", scan.hits.getOrNull(page.items.size)?.globalIndex ?: scan.nextIndex)
            put("items", page.items)
        }
        "instructions" -> {
            val code = index.methodCodeScan?.code
            val decoded = code?.instructions
            val rows = decoded?.rows.orEmpty()
            val metadata = buildJsonObject {
                put("available", code != null)
                put("status", code?.status)
                put("dex", request.dex)
                put("methodIndex", request.methodIndex)
                put("ownerClass", code?.ownerClass)
                put("name", code?.name)
                put("signature", code?.signature)
                put("registers", code?.registers)
                put("instructionUnits", code?.instructionUnits)
            }
            metadata.forEach { (key, value) -> put(key, value) }
            val page = ApkPage(request.limit, metadata = metadata)
            for (row in rows) if (!page.add { buildJsonObject {
                put("address", row.address)
                put("mnemonic", row.mnemonic)
                put("operands", row.operands)
                if (row.target != null) put("target", row.target)
                val labels = row.references.filter { it.pool != DexPool.STRING }.mapNotNull { it.label }
                if (labels.isNotEmpty()) put("references", JsonArray(labels.map(::JsonPrimitive)))
            } }) break
            val more = rows.getOrNull(page.items.size)?.address ?: decoded?.nextUnitOffset
            put("nextOffset", more)
            put("stopReason", decoded?.stopReason?.takeIf { more == null })
            put("items", page.items)
        }
    }
}
