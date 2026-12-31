package com.aicode.feature.apkanalysis.domain

import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun sizeCategory(path: String) = when {
    path == "AndroidManifest.xml" -> "manifest"
    dexPath.matches(path) -> "dex"
    libraryPath.matches(path) -> "native"
    path == "resources.arsc" || path.startsWith("res/") -> "resources"
    path.startsWith("assets/") -> "assets"
    path.startsWith("META-INF/", ignoreCase = true) -> "metadata"
    else -> "other"
}

private enum class SizeChange { ADDED, REMOVED, MODIFIED, COMPRESSION_ONLY, UNCHANGED }

private fun sizeChange(before: ApkFile?, after: ApkFile?, old: ElfHeader?, new: ElfHeader?) = when {
    before == null -> SizeChange.ADDED
    after == null -> SizeChange.REMOVED
    old != null && new != null && old != new -> SizeChange.MODIFIED
    before == after -> SizeChange.UNCHANGED
    before.bytes == after.bytes && before.crc32 != null && before.crc32 == after.crc32 -> SizeChange.COMPRESSION_ONLY
    else -> SizeChange.MODIFIED
}

private fun percentChange(before: Long, after: Long) = if (before > 0) (after - before) * 100.0 / before else null

private fun ElfHeader.evidence() = buildJsonObject {
    put("machine", machine)
    put("bits", bits)
    put("endian", endian)
    put("segments", programHeaders)
    put("sections", sectionHeaders)
}

private class SizeRow(
    val name: String,
    val beforeBytes: Long,
    val afterBytes: Long,
    val beforePackedBytes: Long,
    val afterPackedBytes: Long,
    val details: JsonObjectBuilder.() -> Unit,
) {
    fun json() = buildJsonObject {
        details(this)
        put("beforeBytes", beforeBytes)
        put("afterBytes", afterBytes)
        put("deltaBytes", afterBytes - beforeBytes)
        put("bytesDeltaPercent", percentChange(beforeBytes, afterBytes))
        put("beforePackedBytes", beforePackedBytes)
        put("afterPackedBytes", afterPackedBytes)
        put("deltaPackedBytes", afterPackedBytes - beforePackedBytes)
        put("packedDeltaPercent", percentChange(beforePackedBytes, afterPackedBytes))
    }
}

private class SizeTotals {
    var beforePacked = 0L
    var afterPacked = 0L
    private var beforeBytes = 0L
    private var afterBytes = 0L
    private var added = 0
    private var removed = 0
    private var modified = 0
    private var compressionOnly = 0
    private var compressionOnlyDelta = 0L
    private var unchanged = 0

    fun record(before: ApkFile?, after: ApkFile?, change: SizeChange) {
        beforePacked += before?.packedBytes ?: 0L
        afterPacked += after?.packedBytes ?: 0L
        beforeBytes += before?.bytes ?: 0L
        afterBytes += after?.bytes ?: 0L
        when (change) {
            SizeChange.ADDED -> added++
            SizeChange.REMOVED -> removed++
            SizeChange.MODIFIED -> modified++
            SizeChange.COMPRESSION_ONLY -> {
                compressionOnly++
                compressionOnlyDelta += requireNotNull(after).packedBytes - requireNotNull(before).packedBytes
            }
            SizeChange.UNCHANGED -> unchanged++
        }
    }

    fun row(name: String = "", dimension: String? = null) = SizeRow(name, beforeBytes, afterBytes, beforePacked, afterPacked) {
        if (dimension != null) put(dimension, name)
        val common = modified + compressionOnly + unchanged
        put("beforeFiles", removed + common)
        put("afterFiles", added + common)
        put("added", added)
        put("removed", removed)
        put("modified", modified)
        put("compressionOnly", compressionOnly)
        put("compressionOnlyDeltaPackedBytes", compressionOnlyDelta)
        put("unchanged", unchanged)
    }
}

internal fun ApkReport.sizeDiff(base: ApkReport, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val summary = request.section == "summary"
    val categories = summary || request.section == "categories"
    val libraries = request.section == "libraries"
    val abi = request.section == "abi"
    fun ApkArchive.libraryIndex() = this.libraries.associateBy {
        checkpoint()
        it.file.path
    }
    val oldLibraries = base.archive.libraryIndex()
    val newLibraries = archive.libraryIndex()
    val totals = SizeTotals()
    val groups = mutableMapOf<String, SizeTotals>()
    val rows = mutableListOf<SizeRow>()
    fun String.hit() = contains(request.query, ignoreCase = true)
    fun record(before: ApkFile?, after: ApkFile?) {
        checkpoint()
        val path = (after ?: requireNotNull(before)).path
        val old = oldLibraries[path]
        val new = newLibraries[path]
        val library = new ?: old
        val change = sizeChange(before, after, old?.header, new?.header)
        totals.record(before, after, change)
        if ((abi || libraries) && library == null) return
        if (categories || abi) {
            val key = if (abi) requireNotNull(library).abi else sizeCategory(path)
            groups.getOrPut(key) { SizeTotals() }.record(before, after, change)
            return
        }
        if (change == SizeChange.UNCHANGED) return
        if (!path.hit() && !(libraries && (old?.header?.machine?.hit() == true || new?.header?.machine?.hit() == true))) return
        rows.add(SizeRow(path, before?.bytes ?: 0L, after?.bytes ?: 0L, before?.packedBytes ?: 0L, after?.packedBytes ?: 0L) {
            put("path", path)
            put("category", sizeCategory(path))
            put("change", change.name.lowercase())
            put("beforeCrc32", before?.crc32)
            put("afterCrc32", after?.crc32)
            if (libraries && library != null) {
                put("abi", library.abi)
                put("beforeElfAvailable", old?.let { it.header != null })
                put("afterElfAvailable", new?.let { it.header != null })
                old?.header?.let { put("beforeElf", it.evidence()) }
                new?.header?.let { put("afterElf", it.evidence()) }
            }
        })
    }
    val previous = HashMap<String, ApkFile>()
    for (file in base.archive.files) {
        checkpoint()
        previous[file.path] = file
    }
    for (file in archive.files) record(previous.remove(file.path), file)
    for (file in previous.values) record(file, null)
    val beforeOverhead = base.bytes - totals.beforePacked
    val afterOverhead = bytes - totals.afterPacked
    if (categories) groups["overhead"] = SizeTotals().apply {
        beforePacked = beforeOverhead
        afterPacked = afterOverhead
    }
    for ((key, group) in groups) {
        checkpoint()
        if (key.hit()) rows.add(group.row(key, if (abi) "abi" else "category"))
    }
    var comparisons = 0
    val order = compareByDescending<SizeRow> { abs(it.afterPackedBytes - it.beforePackedBytes) }
        .thenByDescending { abs(it.afterBytes - it.beforeBytes) }.thenBy { it.name }
    rows.sortWith { a, b ->
        if (comparisons++ % 1024 == 0) checkpoint()
        order.compare(a, b)
    }
    return buildJsonObject {
        put("section", request.section)
        put("baseSha256", base.sha256)
        put("sha256", sha256)
        put("fileComparison", "zip_sizes_declared_crc32_and_available_elf_headers")
        put("order", "absolute_packed_delta_then_absolute_expanded_delta_then_name")
        put("packedSizesExceedApk", beforeOverhead < 0 || afterOverhead < 0)
        if (summary) {
            put("beforeApkBytes", base.bytes)
            put("afterApkBytes", bytes)
            put("deltaApkBytes", bytes - base.bytes)
            put("apkDeltaPercent", percentChange(base.bytes, bytes))
            put("entries", totals.row().json())
            put("categories", JsonArray(rows.map { it.json() }))
        } else {
            val page = ApkPage(request)
            for ((i, row) in rows.withIndex()) {
                if (i % 256 == 0) checkpoint()
                if (!page.add { row.json() }) break
            }
            put("offset", request.offset)
            put("matched", rows.size)
            put("items", page.items)
            put("nextOffset", page.nextOffset)
        }
    }
}
