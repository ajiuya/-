package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AnalysisPage(val request: ApkQuery) {
    private val page = ApkPage(request)
    private val gaps = linkedSetOf<String>()
    private val skipped = linkedSetOf<String>()
    var dexTotal = 0
    var dexScanned = 0
    var indexHits = 0
    var budgetReached = false
    var dynamicCalls = 0
    var ambiguous = false
    var pathLength: Int? = null
    var nextDex: Int? = null
    var nextCandidate: Int? = null
    var candidateCacheHits = 0
    val reusable get() = skipped.isEmpty() && !budgetReached && !ambiguous && dynamicCalls == 0
    private val decoded = mutableMapOf<String, java.util.BitSet>()
    private var unrecognized: String? = null
    var instructionsScanned = 0L
    val resourceIds = hashSetOf<Int>()

    fun decodedDex(dex: String) {
        decoded.getOrPut(dex) { java.util.BitSet() }
    }

    fun decodedMethod(dex: String, index: Int) {
        decoded.getOrPut(dex) { java.util.BitSet() }.set(index)
    }

    fun unrecognized(reason: String) {
        unrecognized = reason
        skip("semantics", reason)
    }

    fun skip(entry: String, reason: String) {
        skipped.add(entry)
        if (gaps.size < 12) gaps.add("${entry.take(100)}: $reason")
        if (reason.endsWith("limit")) budgetReached = true
    }

    fun add(row: JsonObjectBuilder.() -> Unit) {
        page.add { buildJsonObject(row) }
    }

    fun result(hash: String) = buildJsonObject {
        put("sha256", hash)
        put("section", request.section)
        put("offset", request.offset)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("dexTotal", dexTotal)
        put("dexScanned", dexScanned)
        put("indexHits", indexHits)
        if (dexTotal > 0) put("coveragePercent", dexScanned * 100 / dexTotal)
        if (request.tool.resumable) {
            put("startDex", request.startDex)
            put("nextDex", nextDex.takeIf { page.nextOffset == null && nextCandidate == null })
            if (request.startDex > 0 || nextDex != null) put("scope", "dex_batch")
        }
        if (request.tool == ApkTool.ASYNC_TRACE) {
            put("candidateCacheHits", candidateCacheHits)
            put("startCandidate", request.startCandidate)
            put("nextCandidate", nextCandidate.takeIf { page.nextOffset == null })
        }
        if (request.tool.semanticBatch || request.tool == ApkTool.VALUE_TRACE) {
            put("coverageScope", "dex_index_only")
            put("dexDecoded", decoded.size)
            unrecognized?.let { put("unrecognizedReason", it) }
            if (request.tool.semanticBatch) put("dexBatchBytes", request.semanticScanBytes)
            if (request.tool == ApkTool.ASYNC_TRACE || request.tool == ApkTool.VALUE_TRACE) {
                put("decodedMethods", decoded.values.sumOf { it.cardinality() })
            }
            put("semanticStatus", when {
                unrecognized != null -> "unrecognized"
                skipped.isNotEmpty() || ambiguous || budgetReached || dynamicCalls != 0 ||
                    nextDex != null || nextCandidate != null || request.startDex > 0 || request.startCandidate > 0 -> "partial"
                page.matched == 0 -> "no_matches"
                else -> "candidates"
            })
        }
        if (request.tool == ApkTool.XREF) {
            put("instructionsScanned", instructionsScanned)
            put("xmlScanned", 0)
        }
        put("skipped", skipped.size)
        put("gaps", JsonArray(gaps.map(::JsonPrimitive)))
        put("budgetReached", budgetReached)
        if (request.tool.graph) {
            put("depth", request.depth)
            put("ambiguousDefinitions", ambiguous)
        }
        if (request.tool == ApkTool.CALL_GRAPH) {
            put("dispatch", "declared_targets_only")
            if (request.destination != null) put("pathLength", pathLength)
            put("unresolvedInvokeCustom", dynamicCalls)
        }
        if (request.tool == ApkTool.NATIVE && request.section == "jni") put("binding", "name_candidates_only")
        request.tool.studyFields?.let { fields ->
            if ("depth" in fields) put("depth", request.depth)
            if (ambiguous) put("ambiguousDefinitions", true)
            if (dynamicCalls > 0) put("unresolvedInvokeCustom", dynamicCalls)
            put("evidenceScope", when (request.tool) {
                ApkTool.STARTUP -> "manifest_and_declared_calls_only"
                ApkTool.LIFECYCLE -> "manifest_callbacks_and_declared_calls_only"
                ApkTool.ROOM_SCHEMA -> "room_ddl_and_migration_candidates_only"
                ApkTool.API_COMPAT -> "signatures_without_guard_analysis"
                ApkTool.DEAD_CODE, ApkTool.UNUSED_RESOURCES -> "static_candidates_not_safe_deletion_proof"
                ApkTool.MEMORY_PROFILE, ApkTool.PERFORMANCE_TRACE, ApkTool.ANR_TRACE, ApkTool.THREAD_GRAPH -> "supplied_report_only"
                ApkTool.REGRESSION_TRACE, ApkTool.NATIVE_CRASH -> "frame_candidates_not_causation"
                else -> "static_candidates_only"
            })
        }
        when (request.tool) {
            ApkTool.UI_TRACE -> put("evidenceScope", "layout_references_and_static_candidates_only")
            ApkTool.COMPONENT_GRAPH -> put("evidenceScope", "manifest_and_intramethod_explicit_candidates_only")
            ApkTool.DEPENDENCY_GRAPH -> {
                put("ambiguousDefinitions", ambiguous)
                when (request.section) {
                    "packages" -> {
                        put("dispatch", "declared_targets_only")
                        put("unresolvedInvokeCustom", dynamicCalls)
                    }
                    "native" -> put("binding", "packaged_abi_and_needed_names_only")
                    else -> put("evidenceScope", "declared_inheritance_only")
                }
            }
            else -> Unit
        }
        put("complete", page.nextOffset == null && nextDex == null && nextCandidate == null && skipped.isEmpty() &&
            !(request.tool.semanticBatch && (request.startDex > 0 || request.startCandidate > 0)) &&
            !budgetReached && !ambiguous && dynamicCalls == 0)
    }
}

internal fun ApkReport.analyze(file: File, request: ApkQuery, source: String, checkpoint: () -> Unit): JsonObject {
    val page = AnalysisPage(request)
    val index by lazy { indexDex(file, source, page, checkpoint) }
    when (request.tool) {
        ApkTool.STRINGS, ApkTool.FIND -> {
            if (request.searchResources) page.findResources(archive, checkpoint)
            if (request.section != "resources" && request.section != "resource") {
                ZipFile(file).use { page.findDex(index, it, file, archive, checkpoint) }
            }
        }
        ApkTool.SDK_DETECT -> page.detectSdk(file, archive, if (request.section == "libraries") emptyList() else index, checkpoint)
        ApkTool.UI_TRACE -> page.uiTrace(file, archive, if (request.section == "xml") emptyList() else index, checkpoint)
        ApkTool.COMPONENT_GRAPH -> page.componentGraph(file, archive, if (request.section == "manifest") emptyList() else index, checkpoint)
        ApkTool.DEPENDENCY_GRAPH -> page.dependencyGraph(file, archive, if (request.section == "native") emptyList() else index, checkpoint)
        ApkTool.XREF -> page.indexedReferences(index)
        ApkTool.CLASS_TREE -> page.classTree(index)
        ApkTool.CALL_GRAPH -> page.callGraph(index)
        ApkTool.NATIVE -> page.nativeLibraries(file, archive, checkpoint) { index }
        else -> error("Unsupported APK analysis")
    }
    return page.result(sha256)
}

internal fun JsonObjectBuilder.methodFields(method: MethodKey) {
    put("className", method.owner)
    put("memberName", method.name)
    put("descriptor", method.descriptor)
}

internal fun JsonObjectBuilder.snippet(value: String, query: String) {
    val start = (value.indexOf(query, ignoreCase = true) - 64).coerceAtLeast(0)
    val end = minOf(value.length, start + 320)
    val left = if (start > 0 && value[start].isLowSurrogate()) start - 1 else start
    val right = if (end < value.length && value[end].isLowSurrogate()) end + 1 else end
    put("text", value.substring(left, right))
    put("truncated", left > 0 || right < value.length)
}

private fun AnalysisPage.findResources(archive: ApkArchive, checkpoint: () -> Unit) {
    val table = archive.resourceTable
    if (table == null) {
        if (archive.files.any { it.path == "resources.arsc" }) skip("resources.arsc", "unreadable_table")
        return
    }
    val terms = request.terms
    for ((i, resource) in table.resources.withIndex()) {
        if (i % 256 == 0) checkpoint()
        val id = resource.id.toInt().resourceHex()
        val text = resource.value?.takeIf { ":string/" in resource.name }
        val query = terms.firstOrNull { term -> text?.contains(term, true) == true || request.tool == ApkTool.FIND &&
            (resource.name.contains(term, true) || id.contains(term, true) || resource.id.toString() == term) } ?: continue
        if (request.context > 0) resourceIds.add(resource.id.toInt())
        if (request.startDex > 0) continue
        add {
            put("kind", "resource")
            put("resourceId", id)
            put("name", resource.name)
            put("configurations", resource.configurations)
            if (text != null) snippet(text, query)
        }
    }
}

private fun AnalysisPage.findDex(
    parts: List<DexAnalysisIndex>, zip: ZipFile, file: File, archive: ApkArchive, checkpoint: () -> Unit,
) {
    val section = request.section
    fun want(kind: String) = section == kind || section == "all"
    val terms = request.terms
    fun String.hit() = terms.any { contains(it, ignoreCase = true) }
    for (part in parts) {
        val dex = part.dex
        val table by lazy {
            val entry = archive.dex.first { it.file.path == dex }
            val buffer = zip.entryBuffer(entry.file, requireNotNull(file.parentFile), checkpoint)
            DexMethodTable.open(buffer, DexMethodBudget(), checkpoint) ?: throw InvalidApk()
        }
        if (request.tool == ApkTool.FIND) {
            if (want("class")) {
                if (!part.classesComplete) skip(dex, "partial_classes")
                part.relations { owner, _, iface ->
                    if (!iface && owner.hit()) add {
                        put("kind", "class")
                        put("dex", dex)
                        put("className", owner)
                    }
                }
            }
            if ((want("field") || want("method")) && !part.membersComplete) skip(dex, "partial_members")
            if (want("method")) part.methods { id, method, flags ->
                if (method.owner.hit() || method.name.hit() || method.descriptor.hit()) add {
                    put("kind", "method")
                    put("dex", dex)
                    put("methodIndex", id)
                    methodFields(method)
                    put("accessFlags", flags)
                }
            }
            if (want("field")) part.fields { owner, name, type ->
                if (owner.hit() || name.hit() || type.hit()) add {
                    put("kind", "field")
                    put("dex", dex)
                    put("className", owner)
                    put("memberName", name)
                    put("descriptor", type)
                }
            }
        }
        if (want("string") || section == "dex") {
            if (!part.stringsComplete) skip(dex, "partial_literals")
            part.sites(strings = true) { caller, address, opcode, _, text ->
                if (text != null && text.hit()) add {
                    put("kind", "string")
                    put("dex", dex)
                    put("methodIndex", caller)
                    methodFields(part.method(caller))
                    put("address", address)
                    put("opcode", dexOpcode(opcode, "040")?.mnemonic)
                    snippet(text, terms.first { text.contains(it, true) })
                    if (request.context > 0) put("context", table.nearby(part.codeOffset(caller), address, request.context, checkpoint))
                }
            }
            if (resourceIds.isNotEmpty()) part.resourceSites(resourceIds) { caller, address, id ->
                add {
                    put("kind", "integer_candidate")
                    put("resourceId", id.resourceHex())
                    put("dex", dex)
                    put("methodIndex", caller)
                    methodFields(part.method(caller))
                    put("address", address)
                    put("context", table.nearby(part.codeOffset(caller), address, request.context, checkpoint))
                }
            }
        }
    }
}

private fun DexMethodTable.nearby(offset: Int, address: Int, radius: Int, checkpoint: () -> Unit): JsonArray {
    val body = codeItem(offset, checkpoint) ?: throw InvalidApk()
    val before = ArrayDeque<Int>()
    var pc = 0
    while (pc < address) {
        if (pc % 128 == 0) checkpoint()
        before.addLast(pc)
        if (before.size > radius) before.removeFirst()
        val width = dexItemWidth(pc, body.size, header.version, body.word(pc), body::word)
        if (width == 0) throw InvalidApk()
        pc += width
    }
    val result = mutableListOf<JsonObject>()
    pc = before.firstOrNull() ?: pc
    while (pc < body.size && result.size < before.size + radius + 1) {
        val word = body.word(pc)
        val width = dexItemWidth(pc, body.size, header.version, word, body::word)
        if (width == 0) break
        result.add(buildJsonObject {
            put("address", pc)
            put("opcode", if (word and 255 == 0 && word != 0) "payload" else dexOpcode(word and 255, header.version)?.mnemonic)
            put("units", (pc until pc + minOf(5, width)).joinToString(" ") { body.word(it).toString(16).padStart(4, '0') })
        })
        pc += width
    }
    return JsonArray(result)
}
