package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.put

private val memorySpace = Regex("\\s+")
private val memoryAreas = setOf(
    "Native Heap", "Dalvik Heap", "Dalvik Other", "Stack", "Ashmem", "Gfx dev", "Other dev", ".so mmap",
    ".jar mmap", ".apk mmap", ".ttf mmap", ".dex mmap", ".oat mmap", ".art mmap", "Other mmap", "EGL mtrack",
    "GL mtrack", "Other mtrack", "Unknown", "TOTAL",
)
private val summaryAreas = setOf("Java Heap", "Native Heap", "Code", "Stack", "Graphics", "Private Other", "System", "Unknown")
private val totalValue = Regex("(TOTAL PSS|TOTAL RSS|TOTAL SWAP PSS|TOTAL SWAP \\(KB\\)|TOTAL SWAP|TOTAL):\\s*([0-9]+)")
private val procValue = Regex("([A-Za-z_]+):\\s*([0-9]+)\\s+(?:kB|KB|KiB)")
private val procKeys = setOf(
    "MemTotal", "MemFree", "MemAvailable", "Buffers", "Cached", "SwapCached", "SwapTotal", "SwapFree", "Active",
    "Inactive", "Dirty", "Shmem", "Slab", "VmPeak", "VmSize", "VmHWM", "VmRSS", "VmData", "VmStk", "VmExe",
    "VmLib", "VmSwap", "RssAnon", "RssFile", "RssShmem", "Rss", "Pss", "Pss_Anon", "Pss_File", "Pss_Shmem",
    "Shared_Clean", "Shared_Dirty", "Private_Clean", "Private_Dirty", "Anonymous", "Swap", "SwapPss",
)

private fun detailFields(header: List<String>): List<String>? {
    if (header.take(3) != listOf("Pss", "Private", "Private") || header.takeLast(3) != listOf("Heap", "Heap", "Heap")) return null
    if (header.size !in 6..8) return null
    val fields = mutableListOf("pssKb", "privateDirtyKb", "privateCleanKb")
    for (name in header.drop(3).dropLast(3)) fields.add(when (name) {
        "SwapPss" -> "swapPssKb"
        "Swapped", "Swap" -> "swapKb"
        "Rss" -> "rssKb"
        else -> return null
    })
    return fields.takeIf { it.distinct().size == it.size }
}

internal fun ApkStudy.memoryProfile() {
    var snapshot = 0
    var headerSeen = false
    var detail: List<String>? = null
    var metrics = 0
    fun record(source: String, area: String, values: Map<String, Long>) {
        if (values.isEmpty()) {
            page.skip("memory", "invalid_values")
            return
        }
        if (++metrics > 16_384) {
            page.skip("memory", "metric_count_limit")
            return
        }
        page.add {
            put("snapshot", snapshot)
            put("source", source)
            put("category", area)
            for ((name, value) in values) put(name, value)
        }
    }
    traceLines { line ->
        if (line.isEmpty()) return@traceLines
        when {
            line.startsWith("** MEMINFO in pid ") -> {
                if (headerSeen || metrics > 0) snapshot++
                headerSeen = true
                detail = null
            }
            line.startsWith("Pss ") || line.startsWith("Pss\t") -> detail = detailFields(line.split(memorySpace, limit = 9))
            line.startsWith("TOTAL ") && ':' in line || line.startsWith("TOTAL:") -> {
                val values = linkedMapOf<String, Long>()
                var end = 0
                for (match in totalValue.findAll(line)) {
                    if (line.substring(end, match.range.first).isNotBlank()) break
                    val field = when (match.groupValues[1]) {
                        "TOTAL PSS", "TOTAL" -> "pssKb"
                        "TOTAL RSS" -> "rssKb"
                        "TOTAL SWAP PSS" -> "swapPssKb"
                        else -> "swapKb"
                    }
                    if (field in values) break
                    values[field] = match.groupValues[2].toLongOrNull() ?: break
                    end = match.range.last + 1
                }
                if (end != line.length) page.skip("memory", "invalid_totals") else record("dumpsys_summary", "TOTAL", values)
            }
            ':' in line -> {
                val area = line.substringBefore(':')
                when (area) {
                    in summaryAreas -> {
                        val columns = line.substringAfter(':').trim().split(memorySpace, limit = 3)
                        val pss = columns.first().toLongOrNull()
                        val rss = columns.getOrNull(1)?.toLongOrNull()
                        if (pss == null || pss < 0 || columns.size > 2 || columns.size == 2 && (rss == null || rss < 0)) {
                            page.skip("memory", "invalid_summary_values")
                        } else record("dumpsys_summary", area, buildMap {
                            if (area == "Unknown" && rss == null) put("rssKb", pss) else put("pssKb", pss)
                            if (rss != null) put("rssKb", rss)
                        })
                    }
                    in procKeys -> {
                        val value = procValue.matchEntire(line)?.groupValues?.get(2)?.toLongOrNull()
                        if (value != null) record("proc", area, mapOf("valueKb" to value))
                        else page.skip("memory", "invalid_value_or_unit")
                    }
                }
            }
            else -> {
                val start = line.indexOfFirst { it.isDigit() || it == '-' }
                if (start <= 0 || !line[start - 1].isWhitespace()) return@traceLines
                val area = line.substring(0, start).trimEnd()
                if (area !in memoryAreas) return@traceLines
                val columns = line.substring(start).split(memorySpace, limit = 9)
                val values = columns.mapNotNull { it.toLongOrNull()?.takeIf { value -> value >= 0 } }
                if (values.size != columns.size) {
                    page.skip("memory", "invalid_detail_values")
                    return@traceLines
                }
                val fields = detail
                val keys = when {
                    fields == null -> null
                    values.size == fields.size -> fields
                    values.size == fields.size + 3 -> fields + listOf("heapSizeKb", "heapAllocKb", "heapFreeKb")
                    else -> null
                }
                if (keys == null) {
                    page.skip("memory", "unknown_detail_columns")
                    if (values.size >= 3) record("dumpsys_detail", area, mapOf("pssKb" to values.first()))
                } else record("dumpsys_detail", area, keys.zip(values).toMap())
            }
        }
    }
    if (metrics == 0) page.skip("memory", "no_supported_metrics")
}
