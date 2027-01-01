package com.aicode.feature.apkanalysis.domain

import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class ReferenceConfig(config: ResourceConfig) {
    private val orientation = config.orientation.takeIf { it in 1..3 }
    private val nightMode = config.nightMode.takeIf { it == 0x10 || it == 0x20 }
    private val locale = Locale.forLanguageTag(config.locale).takeIf { it.language.length in 2..3 }

    fun conflictsWith(other: ReferenceConfig): Boolean {
        if (orientation != null && other.orientation != null && orientation != other.orientation) return true
        if (nightMode != null && other.nightMode != null && nightMode != other.nightMode) return true
        if (locale == null || other.locale == null) return false
        return locale.language != other.locale.language ||
            locale.script.isNotEmpty() && other.locale.script.isNotEmpty() && locale.script != other.locale.script ||
            locale.country.isNotEmpty() && other.locale.country.isNotEmpty() && locale.country != other.locale.country
    }
}

internal fun ApkReport.resourceValues(request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val table = archive.resourceTable ?: if (archive.files.none { it.path == "resources.arsc" }) throw ApkEntryMissing() else throw ApkDecodeFailed()
    val names = table.resources.associate { it.id to it.name }
    val roots = names.keys.filter { id ->
        val name = names.getValue(id)
        if (request.resourceId != null) id.toInt() == request.resourceId
        else name == request.query || name.substringAfter(':') == request.query || name.substringAfter('/') == request.query
    }
    if (roots.isEmpty()) throw ApkEntryMissing()
    val page = ApkPage(request)
    val path = linkedMapOf<Long, ReferenceConfig>()
    var budget = 8192
    var limited = false
    var cycle = false
    var external = false
    fun walk(id: Long) {
        checkpoint()
        for (value in table.values[id].orEmpty()) {
            if (page.nextOffset != null || limited) break
            if (--budget < 0) { limited = true; break }
            if (budget % 256 == 0) checkpoint()
            val config = ReferenceConfig(value.config)
            if (path.values.any { it.conflictsWith(config) }) continue
            val target = value.parent ?: value.reference
            val circular = target == id || target in path
            val unresolved = target != null && target !in names
            if (circular) cycle = true
            if (unresolved) external = true
            page.add { buildJsonObject {
                put("resourceId", id.toInt().resourceHex())
                put("name", names[id])
                put("depth", path.size)
                put("locale", value.config.locale)
                put("density", value.config.density)
                put("sdk", value.config.sdk)
                put("configuration", value.config.raw)
                put("dataType", value.type)
                put("value", value.value)
                if (value.attribute != null) {
                    put("attributeId", value.attribute.toInt().resourceHex())
                    put("attributeName", names[value.attribute])
                }
                if (target != null) {
                    put("relation", when {
                        value.parent != null -> "parent"
                        value.type == 2 || value.type == 8 -> "theme_attribute"
                        else -> "reference"
                    })
                    put("targetId", target.toInt().resourceHex())
                    put("targetName", names[target])
                    put("cycle", circular)
                    put("unresolved", unresolved)
                }
            } }
            if (request.section == "references" && page.nextOffset == null && target != null && !circular && !unresolved) {
                if (path.size >= 8) limited = true else {
                    path[id] = config
                    walk(target)
                    path.remove(id)
                }
            }
        }
    }
    for (id in roots) {
        walk(id)
        if (page.nextOffset != null || limited) break
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        put("matchedResources", roots.size)
        put("cycle", cycle)
        put("unresolved", external)
        put("budgetReached", limited)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("complete", !limited && page.nextOffset == null && (request.section != "references" || !external && !cycle))
    }
}
