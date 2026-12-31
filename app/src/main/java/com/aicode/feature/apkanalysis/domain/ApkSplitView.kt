package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private data class SplitSource(
    val path: String,
    val apk: File,
    val fingerprint: String,
    val split: String?,
    val dex: List<ApkDex>,
    val table: ApkFile?,
) {
    fun fields(row: JsonObjectBuilder) = with(row) {
        put("apk", path)
        put("apkSha256", fingerprint)
        put("split", split)
        put("base", split == null)
        put("sameVerifiedSigners", true)
    }
}

private fun ApkStudy.verifiedSources(): List<SplitSource> {
    val sources = mutableListOf<SplitSource>()
    var expanded = 1024L * 1024 * 1024
    var entries = 65_536
    val query = request.copy(tool = ApkTool.SPLIT, section = "packages", expectedSetSha256 = null, offset = 0, limit = 1)
    val result = query.splitPackages(file, hash, { extras.getValue(it).inputStream() }, checkpoint) { path, sha, split, archive ->
        entries -= archive.files.size
        expanded -= archive.files.sumOf { it.bytes }
        if (expanded < 0 || entries < 0) throw ApkLimitExceeded()
        val apk = if (path == request.path) file else extras.getValue(path)
        if (archive.files.sumOf { it.packedBytes } > apk.length()) throw InvalidApk()
        val xml = archive.binaryManifest
        val root = xml?.elements?.firstOrNull()
        if (root != null && root.attributes.any { it.namespace == null && it.name == "configForSplit" } &&
            (split == null || root.literal("configForSplit", null) == null)) throw InvalidApk()
        if (split != null && root?.literal("split", null) != split || xml?.elements?.any {
                it.depth == 1 && it.namespace == null && it.name == "uses-split" && it.literal("name") == null
            } == true) throw InvalidApk()
        sources.add(SplitSource(path, apk, sha, split, archive.dex, archive.files.firstOrNull { it.path == "resources.arsc" }))
    }
    val baseAssigned = sources.first().split == null && sources.drop(1).none { it.split == null }
    if (!baseAssigned) page.skip("split_set", "invalid_base_assignment")
    if (result["consistent"] != JsonPrimitive(true)) {
        fun yes(key: String) = result[key] == JsonPrimitive(true)
        if (!yes("samePackage")) page.skip("split_set", "package_mismatch_or_unknown")
        if (!yes("sameVersion")) page.skip("split_set", "version_mismatch_or_unknown")
        if (!yes("uniqueSplits")) page.skip("split_set", "duplicate_or_unknown_split")
        if (!yes("splitRequirementsKnown")) page.skip("split_set", "unknown_split_requirements")
        if (yes("missingRequiredSplit")) page.skip("split_set", "missing_dependency_or_split_type")
        if (yes("dependencyCycle")) page.skip("split_set", "dependency_cycle")
        if (!yes("sameVerifiedSigners")) page.skip("split_set", "signer_mismatch_or_unverified")
        return emptyList()
    }
    return if (baseAssigned) sources else emptyList()
}

private fun ZipFile.splitBytes(item: ApkFile, checkpoint: () -> Unit): ByteArray {
    val bytes = readApkEntry(item.path, item.bytes, checkpoint)
    if (item.crc32 != null && CRC32().apply { update(bytes) }.value != item.crc32) throw InvalidApk()
    return bytes
}

internal fun ApkStudy.splitView() {
    val sources = verifiedSources()
    var dexBytes = 2 * DEX_BATCH_BYTES
    var tableBytes = 64L * 1024 * 1024
    val term = request.query
    for (source in sources) {
        checkpoint()
        ZipFile(source.apk).use { zip ->
            if (request.section != "resources") {
                page.dexTotal += source.dex.size
                for (dex in source.dex) {
                    checkpoint()
                    val entry = dex.file
                    val header = dex.header
                    if (header == null) { page.skip(source.path, "unreadable_dex_header"); continue }
                    if (header.classes == 0) { page.dexScanned++; continue }
                    if (entry.bytes > minOf(MAX_DEX_BYTES, dexBytes)) { page.skip(source.path, "dex_bytes_limit"); continue }
                    dexBytes -= entry.bytes
                    val names = readDexClassNames(zip.splitBytes(entry, checkpoint), 30_000, checkpoint)
                    if (names == null) { page.skip(source.path, "unreadable_classes"); continue }
                    if (names.size < header.classes) page.skip(source.path, "class_count_limit") else page.dexScanned++
                    for ((i, name) in names.withIndex()) {
                        if (i % 256 == 0) checkpoint()
                        if (term.isNotEmpty() && !name.contains(term, ignoreCase = true)) continue
                        page.add {
                            source.fields(this)
                            put("kind", "class")
                            put("className", name)
                            put("dex", entry.path)
                        }
                    }
                }
            }
            if (request.section == "classes") return@use
            val item = source.table ?: return@use
            if (item.bytes > minOf(32L * 1024 * 1024, tableBytes)) {
                page.skip(source.path, "resource_bytes_limit")
                return@use
            }
            tableBytes -= item.bytes
            val table = parseResourceTable(zip.splitBytes(item, checkpoint), term.takeIf { it.isNotEmpty() }, checkpoint = checkpoint)
            if (table == null) { page.skip(source.path, "unreadable_table"); return@use }
            for ((i, resource) in table.resources.withIndex()) {
                if (i % 256 == 0) checkpoint()
                val id = resource.id.toInt().resourceHex()
                if (term.isNotEmpty() && resource.value == null && !resource.name.contains(term, true) &&
                    !id.contains(term, true) && resource.id.toString() != term) continue
                page.add {
                    source.fields(this)
                    put("kind", "resource")
                    put("resourceId", id)
                    put("name", resource.name)
                    put("configurations", resource.configurations)
                    if (term.isNotEmpty() && resource.value != null) snippet(resource.value, term)
                }
            }
        }
    }
}
