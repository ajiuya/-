package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun ApkReport.version(manifest: ApkManifest?) = buildJsonObject {
    put("packageName", manifest?.packageName)
    put("versionName", manifest?.versionName)
    put("versionCode", manifest?.versionCode)
    put("minSdk", manifest?.minSdk)
    put("targetSdk", manifest?.targetSdk)
    put("bytes", bytes)
    put("classesInReadableHeaders", archive.classCount)
    put("unreadDexHeaders", archive.dex.count { it.header == null })
    put("signersAvailable", signerSha256 != null)
    put("certificateSha256", JsonArray(signerSha256.orEmpty().map(::JsonPrimitive)))
}

private fun ApkArchive.entriesFor(section: String): List<ApkFile> = when (section) {
    "dex" -> dex.map { it.file }
    "libraries" -> libraries.map { it.file }
    "resources" -> files.filter { it.path == "resources.arsc" || it.path.startsWith("res/") || it.path.startsWith("assets/") }
    else -> files
}

internal fun ApkReport.diff(base: ApkReport, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val before = base.archive.binaryManifest?.declarations()
    val after = archive.binaryManifest?.declarations()
    val page = ApkPage(request)
    val summary = request.section == "summary"
    fun changes(section: String): JsonObject = buildJsonObject {
        val declarations = section == "permissions" || section == "components"
        fun names(manifest: ApkManifest?): Set<String>? = when (section) {
            "permissions" -> manifest?.takeIf { it.permissionsComplete }?.permissions?.toSet()
            "components" -> manifest?.takeIf { it.componentsComplete }?.components?.map { "${it.kind} ${it.name}" }?.toSet()
            else -> null
        }
        val oldFiles = if (declarations) emptyMap() else base.archive.entriesFor(section).associateBy { it.path }
        val newFiles = if (declarations) emptyMap() else archive.entriesFor(section).associateBy { it.path }
        val old = if (declarations) names(before) else oldFiles.keys
        val new = if (declarations) names(after) else newFiles.keys
        put("available", old != null && new != null)
        if (old == null || new == null) return@buildJsonObject
        var added = 0
        var removed = 0
        var modified = 0
        for (key in (old + new).sorted()) {
            checkpoint()
            if (request.query.isNotEmpty() && !key.contains(request.query, true)) continue
            val left = oldFiles[key]
            val right = newFiles[key]
            val change = when {
                key !in old -> { added++; "added" }
                key !in new -> { removed++; "removed" }
                left != right -> { modified++; "modified" }
                else -> continue
            }
            if (!summary && page.nextOffset == null) page.add {
                buildJsonObject {
                    put("name", key)
                    put("change", change)
                    if (!declarations) {
                        put("beforeBytes", left?.bytes)
                        put("afterBytes", right?.bytes)
                        put("beforePackedBytes", left?.packedBytes)
                        put("afterPackedBytes", right?.packedBytes)
                        put("beforeCrc32", left?.crc32)
                        put("afterCrc32", right?.crc32)
                    }
                }
            }
        }
        put("added", added)
        put("removed", removed)
        put("modified", modified)
    }
    return buildJsonObject {
        put("section", request.section)
        put("baseSha256", base.sha256)
        put("sha256", sha256)
        put("fileComparison", "zip_sizes_and_declared_crc32")
        if (summary) {
            put("before", base.version(before))
            put("after", version(after))
            put("samePackage", if (before != null && after != null) before.packageName == after.packageName else null)
            put("sameSignerSet", if (base.signerSha256 != null && signerSha256 != null) {
                base.signerSha256.toSet() == signerSha256.toSet()
            } else null)
            put("signatureVerification", "not_performed")
            for (key in ApkTool.DIFF.sections.drop(1)) put(key, changes(key))
        } else {
            put("changes", changes(request.section))
            put("items", page.items)
            put("nextOffset", page.nextOffset)
        }
    }
}
