package com.aicode.feature.apkanalysis.domain

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private const val ANY_DENSITY = 0xfffe
private const val NO_DENSITY = 0xffff

private fun ResourceConfig.octet(at: Int): Int {
    val pos = at * 2
    if (pos + 1 >= raw.length) return 0
    return (raw[pos].digitToInt(16) shl 4) or raw[pos + 1].digitToInt(16)
}

private val ResourceConfig.smallestWidth get() = octet(30) or (octet(31) shl 8)
private val ResourceConfig.direction get() = when (orientation) { 1 -> "port"; 2 -> "land"; else -> null }
private val ResourceConfig.dark get() = when (nightMode) { 0x10 -> false; 0x20 -> true; else -> null }

private fun ResourceConfig.unsupported(): Boolean {
    val size = raw.length / 2
    if (size % 4 != 0 || octet(8) == 0 && (octet(9) != 0 || octet(10) != 0 || octet(11) != 0)) return true
    for (index in 4 until size) {
        when (index) {
            in 8..11, 14, 15, 24, 25, 30, 31, in 36..39 -> continue
            12 -> if (orientation !in 0..2) return true
            29 -> if (octet(index) != nightMode || nightMode == 0x30) return true
            else -> if (octet(index) != 0) return true
        }
    }
    return false
}

private fun compareDensity(a: Int, b: Int, target: Int?): Int {
    if (a == b) return 0
    if (target == null) return (a == 0).compareTo(b == 0)
    if (a == ANY_DENSITY || b == ANY_DENSITY) return (a == ANY_DENSITY).compareTo(b == ANY_DENSITY)
    val first = if (a == 0) 160 else a
    val second = if (b == 0) 160 else b
    if (first == second) return if (target >= 160) a.compareTo(b) else b.compareTo(a)
    val low = minOf(first, second)
    val high = maxOf(first, second)
    val preferHigh = target >= high || target > low && (2L * low - target) * high <= target.toLong() * target
    return if ((first == high) == preferHigh) 1 else -1
}

private data class ResourceCandidate(val row: ResourceValue, val localeRank: Int, val unsupported: Boolean) {
    fun compare(other: ResourceCandidate, request: ApkQuery): Int {
        val a = row.config
        val b = other.row.config
        fun priority(value: Int, supplied: Boolean) = if (supplied || value == 0) value else -1
        fun rank(x: Int, y: Int, supplied: Boolean) = priority(x, supplied).compareTo(priority(y, supplied))
        return localeRank.compareTo(other.localeRank).takeIf { it != 0 }
            ?: rank(a.smallestWidth, b.smallestWidth, request.smallestWidthDp != null).takeIf { it != 0 }
            ?: rank(if (a.direction == null) 0 else 1, if (b.direction == null) 0 else 1, request.orientation != null).takeIf { it != 0 }
            ?: rank(if (a.dark == null) 0 else 1, if (b.dark == null) 0 else 1, request.night != null).takeIf { it != 0 }
            ?: compareDensity(a.density, b.density, request.density).takeIf { it != 0 }
            ?: rank(a.sdk, b.sdk, request.sdk != null).takeIf { it != 0 }
            ?: other.unsupported.compareTo(unsupported)
    }
}

private class ResourceResolver(private val study: ApkStudy, private val table: ApkResourceTable) {
    private val request = study.request
    private val page = study.page
    private val locale = request.locale?.let(Locale::forLanguageTag)
    private var remaining = 200_000

    private fun ResourceConfig.localeRank(issues: MutableSet<String>): Int? {
        if (this.locale.isEmpty()) return 0
        val actual = Locale.forLanguageTag(this.locale)
        if (actual.language.isEmpty() || !actual.toLanguageTag().equals(this.locale, true)) {
            issues.add("unsupported_locale")
            return -1
        }
        val target = this@ResourceResolver.locale ?: run { issues.add("locale_unspecified"); return -1 }
        if (target.language != actual.language) return null
        if (actual == target) return 6
        fun Locale.scriptHint(): String = if (script.isNotEmpty() || language != "zh") script else when (country) {
            "TW", "HK", "MO" -> "Hant"
            "CN", "SG" -> "Hans"
            else -> ""
        }
        val script = actual.scriptHint()
        val wanted = target.scriptHint()
        if (script.isNotEmpty() && wanted.isNotEmpty() && script != wanted) return null
        if (actual.country.isNotEmpty() && actual.country != target.country) return 1
        return 2 + (if (script.isNotEmpty() && script == wanted) 1 else 0) + (if (actual.country.isNotEmpty()) 2 else 0)
    }

    private fun candidate(row: ResourceValue, issues: MutableSet<String>): ResourceCandidate? {
        val c = row.config
        if (request.sdk != null && c.sdk > request.sdk ||
            request.smallestWidthDp != null && c.smallestWidth > request.smallestWidthDp ||
            request.orientation != null && c.direction != null && c.direction != request.orientation ||
            request.night != null && c.dark != null && c.dark != request.night) return null
        val localeRank = c.localeRank(issues) ?: return null
        if (request.sdk == null && c.sdk > 0) issues.add("sdk_unspecified")
        if (request.smallestWidthDp == null && c.smallestWidth > 0) issues.add("smallest_width_unspecified")
        if (request.orientation == null && c.direction != null) issues.add("orientation_unspecified")
        if (request.night == null && c.dark != null) issues.add("night_unspecified")
        if (request.density == null && c.density != 0) issues.add("density_unspecified")
        val unsupported = c.unsupported()
        if (unsupported) issues.add("unsupported_qualifiers")
        return ResourceCandidate(row, localeRank, unsupported)
    }

    private data class Match(val value: ResourceValue, val eligible: Int, val ties: Int)

    private fun best(id: Long, issues: MutableSet<String>): Match? {
        var winner: ResourceCandidate? = null
        var multipleDensities = false
        var ties = 0
        var eligible = 0
        for (row in table.values[id].orEmpty()) {
            if (--remaining < 0) { page.skip("resources.arsc", "resolution_limit"); return null }
            if (remaining % 128 == 0) study.checkpoint()
            if (row.attribute != null) continue
            val option = candidate(row, issues) ?: continue
            eligible++
            val order = winner?.let {
                if (it.row.config.density != row.config.density) multipleDensities = true
                option.compare(it, request)
            } ?: 1
            if (order > 0) { winner = option; ties = 1 } else if (order == 0) ties++
        }
        val match = winner ?: return null
        val selected = match.row
        if (match.localeRank == 1) issues.add("locale_region_fallback")
        if (match.localeRank in 1..5 && locale?.script.isNullOrEmpty() && Locale.forLanguageTag(selected.config.locale).script.isNotEmpty()) {
            issues.add("locale_script_inference")
        }
        if (ties > 1) issues.add("tied_configurations")
        val density = selected.config.density
        if (request.density != null && multipleDensities && density != ANY_DENSITY &&
            (if (density == 0) 160 else density) != request.density) {
            issues.add(if (density == NO_DENSITY) "nodpi_fallback" else "density_scaling_estimate")
        }
        return Match(selected, eligible, ties)
    }

    fun resolve(resource: ApkResource, ambiguousName: Boolean) {
        val issues = linkedSetOf<String>()
        if (ambiguousName) issues.add("ambiguous_name")
        if (locale != null && !locale.toLanguageTag().equals(request.locale, true)) issues.add("unsupported_requested_locale")
        val id = resource.id.toInt().resourceHex()
        val selected = best(resource.id, issues)
        if (selected == null) {
            if (!page.budgetReached) page.skip(id, "no_matching_configuration")
            return
        }
        val config = selected.value.config
        var last = selected.value
        val path = linkedSetOf(resource.id)
        while (last.type == 1 && last.reference != null) {
            val target = last.reference ?: break
            if (target in path) { issues.add("reference_cycle"); break }
            if (path.size >= 9) { page.skip(id, "reference_depth_limit"); issues.add("reference_depth_limit"); break }
            if (target !in table.values) { issues.add("external_or_missing_reference"); break }
            val next = best(target, issues)
            if (next == null) { issues.add("unresolved_reference"); break }
            path.add(target)
            last = next.value
        }
        when (last.type) {
            -1 -> issues.add("complex_resource")
            2, 8 -> issues.add("theme_attribute")
            7 -> issues.add("dynamic_reference")
        }
        if (issues.isNotEmpty()) page.skip(id, "uncertain_resolution")
        page.add {
            put("resourceId", id)
            put("name", resource.name)
            put("value", selected.value.value)
            put("dataType", selected.value.type)
            put("configuration", config.raw)
            put("locale", config.locale)
            put("orientation", config.direction)
            put("night", config.dark)
            put("smallestWidthDp", config.smallestWidth)
            put("density", config.density)
            put("sdk", config.sdk)
            put("configurations", resource.configurations)
            put("matchingConfigurations", selected.eligible)
            put("bestMatchCount", selected.ties)
            put("uncertain", issues.isNotEmpty())
            put("uncertainty", JsonArray(issues.map(::JsonPrimitive)))
            if (selected.value.reference != null) {
                put("targetId", selected.value.reference.toInt().resourceHex())
                put("referenceChain", JsonArray(path.map { JsonPrimitive(it.toInt().resourceHex()) }))
                if (last.reference == null && last.type >= 0) {
                    put("resolvedValue", last.value)
                    put("resolvedConfiguration", last.config.raw)
                }
            }
        }
    }
}

internal fun ApkStudy.resourceResolve() {
    val table = archive.resourceTable ?: run {
        val entry = archive.files.firstOrNull { it.path == "resources.arsc" } ?: throw ApkEntryMissing()
        if (entry.bytes > 32L * 1024 * 1024) return page.skip(entry.path, "table_size_limit")
        throw ApkDecodeFailed()
    }
    val term = request.query.removePrefix("@")
    val query = when {
        term.startsWith("R.") -> term.drop(2).replaceFirst('.', '/')
        ".R." in term -> term.substringBefore(".R.") + ":" + term.substringAfter(".R.").replaceFirst('.', '/')
        else -> term
    }
    val matches = table.resources.filterIndexed { i, resource ->
        if (i % 256 == 0) checkpoint()
        if (request.resourceId != null) resource.id.toInt() == request.resourceId else
            resource.name == query || resource.name.substringAfter(':') == query || resource.name.substringAfter('/') == query
    }
    if (matches.isEmpty()) throw ApkEntryMissing()
    val resolver = ResourceResolver(this, table)
    for ((index, resource) in matches.withIndex()) {
        if (index >= 1024) { page.skip("resources.arsc", "matched_name_limit"); break }
        checkpoint()
        resolver.resolve(resource, matches.size > 1)
        if (page.budgetReached) break
    }
}
