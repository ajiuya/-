package com.aicode.feature.apkanalysis.domain

import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ApkStudy.duplicate() {
    if (request.section != "code") {
        duplicateEntries()
        duplicateValues()
    }
    if (request.section != "files") duplicateMethods()
}

private fun ApkStudy.duplicateEntries() {
    val sizes = hashSetOf<Long>()
    val repeated = hashSetOf<Long>()
    val wanted = hashSetOf<Long>()
    for (entry in archive.files) {
        checkpoint()
        if (!sizes.add(entry.bytes)) repeated.add(entry.bytes)
        if (entry.path.contains(request.query, true)) wanted.add(entry.bytes)
    }
    val first = hashMapOf<String, ApkFile>()
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = 128L * 1024 * 1024
    ZipFile(file).use { zip ->
        for (entry in archive.files) {
            checkpoint()
            if (entry.bytes !in repeated || entry.bytes !in wanted) continue
            if (entry.bytes > remaining) {
                page.skip(entry.path, "duplicate_bytes_limit")
                continue
            }
            remaining -= entry.bytes
            digest.reset()
            try {
                val item = zip.getEntry(entry.path) ?: throw InvalidApk()
                zip.getInputStream(item).use { input ->
                    var left = entry.bytes
                    while (left > 0) {
                        checkpoint()
                        val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (count <= 0) throw InvalidApk()
                        digest.update(buffer, 0, count)
                        left -= count
                    }
                    if (input.read() != -1) throw InvalidApk()
                }
            } catch (limit: ApkLimitExceeded) {
                throw limit
            } catch (_: IOException) {
                page.skip(entry.path, "unreadable_entry")
                continue
            }
            val sha = digest.digest().digestHex()
            val previous = first.putIfAbsent(sha, entry) ?: continue
            if (entry.bytes != previous.bytes || !entry.path.contains(request.query, true) &&
                !previous.path.contains(request.query, true)) continue
            page.add {
                put("kind", if (entry.path.startsWith("res/") || previous.path.startsWith("res/")) "resource_file" else "file")
                put("entry", entry.path)
                put("duplicateOf", previous.path)
                put("bytes", entry.bytes)
                put("contentSha256", sha)
                put("evidence", "uncompressed_sha256_and_size")
            }
        }
    }
}

private data class ValueSet(val type: String, val values: List<ResourceValue>)

private fun ApkStudy.duplicateValues() {
    val table = archive.resourceTable
    if (table == null) {
        if (archive.files.any { it.path == "resources.arsc" }) page.skip("resources.arsc", "unreadable_table")
        return
    }
    val simple = setOf("string", "color", "bool", "integer", "dimen", "fraction")
    val first = hashMapOf<ValueSet, ApkResource>()
    var remaining = 12_000_000
    fun ApkResource.matches() = name.contains(request.query, true) || id.toInt().resourceHex().contains(request.query, true)
    for ((i, resource) in table.resources.withIndex()) {
        if (i % 128 == 0) checkpoint()
        val type = resource.name.substringAfter(':').substringBefore('/')
        if (type !in simple) continue
        val rows = table.values[resource.id] ?: continue
        if (rows.size > 512) {
            page.skip("resources.arsc", "configuration_limit")
            continue
        }
        if (rows.isEmpty() || rows.size != resource.configurations || rows.any {
                it.type <= 0 || it.reference != null || it.type == 3 && type != "string"
            }) continue
        remaining -= rows.sumOf { it.value.length + it.config.raw.length }
        if (remaining < 0 || first.size >= 50_000) return page.skip("resources.arsc", "duplicate_value_limit")
        val key = ValueSet(type, if (rows.size > 1) rows.sortedBy { it.config.raw } else rows)
        val previous = first.putIfAbsent(key, resource) ?: continue
        if (!resource.matches() && !previous.matches()) continue
        page.add {
            put("kind", "resource_value")
            put("resourceId", resource.id.toInt().resourceHex())
            put("name", resource.name)
            put("duplicateOf", previous.id.toInt().resourceHex())
            put("duplicateName", previous.name)
            put("configurations", resource.configurations)
            put("evidence", "same_decoded_scalar_values_by_type_and_configuration")
        }
    }
}

private data class MethodBody(val descriptor: String, val sha256: String)

private fun ApkStudy.duplicateMethods() {
    val index = archive.indexMethods(file, request.copy(query = ""), checkpoint)
    page.dexTotal = archive.dex.size
    if (index.skippedDex > 0) page.skip("dex", "unreadable_or_oversized_dex:${index.skippedDex}")
    if (index.budgetReached) page.skip("dex", "method_digest_limit")
    if (index.ambiguous > 0) page.ambiguous = true
    val observed = hashSetOf<String>()
    val first = hashMapOf<MethodBody, MethodKey>()
    fun MethodKey.matches() = request.query.isEmpty() || "$owner.$name$descriptor".contains(request.query, true)
    for ((i, entry) in index.methods.entries.withIndex()) {
        if (i % 128 == 0) checkpoint()
        val method = entry.key
        val stamp = entry.value ?: continue
        observed.add(stamp.dex)
        if (stamp.codeUnits == 0) continue
        val body = MethodBody(method.descriptor, stamp.digest.digestHex())
        val previous = first.putIfAbsent(body, method) ?: continue
        if (!method.matches() && !previous.matches()) continue
        page.add {
            val original = requireNotNull(index.methods[previous])
            put("kind", "code")
            put("dex", stamp.dex)
            put("methodIndex", stamp.index)
            methodFields(method)
            put("codeUnits", stamp.codeUnits)
            put("trivial", stamp.codeUnits <= 2)
            put("duplicateOf", buildJsonObject {
                put("dex", original.dex)
                put("methodIndex", original.index)
                methodFields(previous)
            })
            put("normalizedSha256", body.sha256)
            put("evidence", "same_descriptor_and_normalized_dex_body")
        }
    }
    page.dexScanned = if (index.budgetReached) observed.size else page.dexTotal - index.skippedDex
}
