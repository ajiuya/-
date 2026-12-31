package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class StudyInput(val role: String, val path: String, val maxBytes: Long, val expected: String? = null)

internal fun ApkQuery.studyInputs() = buildList {
    basePath?.let { add(StudyInput("base", it, MAX_APK_BYTES, expectedBaseSha256)) }
    mappingPath?.let { add(StudyInput("mapping", it, MAX_MAPPING_BYTES, expectedMappingSha256)) }
    for (part in splitPaths) add(StudyInput("split", part, MAX_APK_BYTES))
    for (source in sourcePaths) add(StudyInput("source", source, 1L shl 20))
    symbolsPath?.let { add(StudyInput("symbols", it, 64L shl 20)) }
    apiPath?.let { add(StudyInput("api", it, 12L shl 20)) }
    logPath?.let {
        val binary = tool == ApkTool.PERFORMANCE_TRACE && !it.endsWith(".json", true)
        add(StudyInput("log", it, (if (binary) 32L else 4L) shl 20))
    }
}

internal fun ApkQuery.inspectStudy(
    file: File, hash: String, indexSource: String, openExtra: ((String) -> InputStream)?,
    openBase: (() -> InputStream)?, openMapping: (() -> InputStream)?, checkpoint: () -> Unit,
): JsonObject {
    val inputs = studyInputs()
    val extras = linkedMapOf<String, File>()
    val digest = MessageDigest.getInstance("SHA-256")
    fun append(value: String?) {
        if (value != null) {
            digest.update(1.toByte())
            digest.update(value.toByteArray())
        }
        digest.update(0.toByte())
    }
    // A page belongs to the selected inputs in order, not just the primary APK.
    listOf(indexSource, tool.id, path, hash, section, query, className, memberName, descriptor, depth.toString(),
        resourceId?.toString(), locale, density?.toString(), sdk?.toString(), night?.toString(), orientation,
        smallestWidthDp?.toString(), entry, stackTrace).forEach(::append)
    var baseHash: String? = null
    var mappingHash: String? = null
    fun capture(index: Int, remaining: Long): JsonObject {
        checkpoint()
        if (index < inputs.size) {
            val input = inputs[index]
            val open = {
                when (input.role) {
                    "base" -> requireNotNull(openBase)()
                    "mapping" -> requireNotNull(openMapping)()
                    else -> requireNotNull(openExtra)(input.path)
                }
            }
            return withApkSnapshot(requireNotNull(file.parentFile), open, checkpoint, minOf(remaining, input.maxBytes)) { copy, sha ->
                if (input.expected != null && input.expected != sha) throw ApkSourceChanged()
                if (copy.length() == 0L) throw ApkDecodeFailed()
                if (input.role == "base") baseHash = sha
                if (input.role == "mapping") mappingHash = sha
                append(input.role)
                append(input.path)
                append(sha)
                extras[input.path] = copy
                capture(index + 1, remaining - copy.length())
            }
        }
        val setHash = digest.digest().digestHex()
        if (expectedSetSha256 != null && expectedSetSha256 != setHash) throw ApkSourceChanged()
        val start = System.nanoTime()
        val study = ApkStudy(this, file, hash, indexSource, extras) {
            checkpoint()
            if (System.nanoTime() - start > 90_000_000_000L) throw ApkLimitExceeded()
        }
        val result = study.run()
        return buildJsonObject {
            result.forEach { (key, value) -> put(key, value) }
            put("setSha256", setHash)
            baseHash?.let { put("baseSha256", it) }
            mappingHash?.let { put("mappingSha256", it) }
        }
    }
    return capture(0, if (tool == ApkTool.SPLIT_VIEW) MAX_APK_BYTES - file.length() else MAX_APK_BYTES)
}

internal class ApkStudy(
    val request: ApkQuery,
    val file: File,
    val hash: String,
    private val indexSource: String,
    val extras: Map<String, File>,
    val checkpoint: () -> Unit,
) {
    val page = AnalysisPage(request)
    val report by lazy {
        val values = when (request.tool) {
            ApkTool.NAVIGATION, ApkTool.RESOURCE_RESOLVE, ApkTool.UNUSED_RESOURCES -> true
            ApkTool.DUPLICATE -> request.section != "code"
            else -> false
        }
        val archive = inspectApkArchive(file, indexClasses = false, indexResources = values, collectValues = values, checkpoint = checkpoint)
        ApkReport(hash, file.length(), archive, null)
    }
    val archive get() = report.archive
    val parts by lazy { report.indexDex(file, indexSource, page, checkpoint) }

    fun run(): JsonObject {
        if (request.tool != ApkTool.BUNDLE && request.tool != ApkTool.SPLIT_VIEW) report
        when (request.tool) {
            ApkTool.VALUE_TRACE -> valueTrace()
            ApkTool.ASYNC_TRACE -> asyncTrace()
            ApkTool.KOTLIN -> kotlinView()
            ApkTool.COMPOSE_TREE -> composeTree()
            ApkTool.NAVIGATION -> navigation()
            ApkTool.SOURCE_LINK -> sourceLink()
            ApkTool.NATIVE_CRASH -> nativeCrash()
            ApkTool.ROOM_SCHEMA -> roomSchema()
            ApkTool.STARTUP -> startup()
            ApkTool.API_COMPAT -> apiCompat()
            ApkTool.RESOURCE_RESOLVE -> resourceResolve()
            ApkTool.SPLIT_VIEW -> splitView()
            ApkTool.ANR_TRACE -> anrTrace()
            ApkTool.THREAD_GRAPH -> threadGraph()
            ApkTool.LIFECYCLE -> lifecycle()
            ApkTool.ARCHITECTURE -> architecture()
            ApkTool.MODULE_MAP -> moduleMap()
            ApkTool.DEAD_CODE -> deadCode()
            ApkTool.UNUSED_RESOURCES -> unusedResources()
            ApkTool.DUPLICATE -> duplicate()
            ApkTool.MEMORY_PROFILE -> memoryProfile()
            ApkTool.PERFORMANCE_TRACE -> performanceTrace()
            ApkTool.REGRESSION_TRACE -> regressionTrace()
            ApkTool.BUNDLE -> bundle()
            else -> error("Unsupported study")
        }
        checkpoint()
        return page.result(hash)
    }
}
