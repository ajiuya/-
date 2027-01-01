package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.ApkReportLabel.*
import java.io.File
import java.util.zip.ZipException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal enum class ApkReportLabel(val english: String) {
    LANG("en"), TITLE("Offline APK report"), EMPTY("No records to display."), UNKNOWN("Unknown"),
    PACKAGE("Package"), PACKAGE_NAME("Package name"), VERSION_NAME("Version"), VERSION_CODE("Version code"),
    MIN_SDK("Minimum SDK"), TARGET_SDK("Target SDK"), PERMISSIONS("Permissions"), COMPONENTS("Components"),
    KIND("Kind"), COUNT("Count"), EXAMPLE("Example name"), SIZE("Size"), APK_BYTES("APK bytes"), FILES("Files"),
    PACKED("Compressed bytes"), EXPANDED("Uncompressed bytes"), OTHER("Other"),
    SIZE_NOTE("ZIP entry sizes exclude overhead such as the directory and signing block."),
    CODE("Code"), DEX_FILES("DEX files"), INDEXED("Indexed"), CLASSES("Classes"), METHOD_IDS("Method IDs"),
    FIELD_IDS("Field IDs"), INSTRUCTIONS("Instructions scanned"), NATIVE("Native libraries"),
    CODE_NOTE("Member IDs are summed across DEX headers and include references, not just definitions."),
    RESOURCES("Resources"), RESOURCE_FILES("Resource files"), RESOURCE_IDS("Resource IDs"), CONFIGS("Configurations"),
    DEPENDENCIES("Dependency hints"), NAME("Name"), EVIDENCE("Evidence"), DEFINED_CLASS("Defined class"),
    PACKAGING("Packaging"), VERSION_FILE("Version file"), GAPS("Gaps and limitations"),
    OMITTED("Names or versions outside the permitted format were omitted."),
    MANIFEST_GAP("Package declarations could not be read."), COMPONENT_GAP("Some component names could not be resolved."),
    PERMISSION_GAP("Some permission names could not be resolved."),
    RESOURCE_GAP("The resource table could not be indexed. Only archive entries were counted."),
    DEX_GAP("DEX coverage is partial. Class, member and instruction counts reflect readable data only."),
    ELF_GAP("Some native library headers could not be read."),
    DEPENDENCY_GAP("Some dependency hints could not be read or exceeded the display budget."),
    LIMITS("This static report does not verify signatures. Dependency hints do not confirm runtime use.");
}

private val reportIdentifier = Regex("[A-Za-z_][A-Za-z0-9_.$-]{0,159}")
private val dependencyId = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}(?::[A-Za-z_][A-Za-z0-9_.-]{0,63})?")
private val versionNumber = Regex("[0-9]{1,9}(?:\\.[0-9]{1,9}){0,4}(?:[-.]?(?:alpha|beta|rc|debug|release|snapshot)[0-9]{0,4})?", RegexOption.IGNORE_CASE)
private val sensitiveLabel = Regex("token|secret|password|passwd|api[_-]?key|credential|authorization|bearer|private[_-]?key|access[_-]?key|[a-z0-9_]{32,}", RegexOption.IGNORE_CASE)

private fun StringBuilder.cell(tag: String, text: String) {
    append('<').append(tag).append('>')
    for (c in text) when (c) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&#39;")
        else -> append(c)
    }
    append("</").append(tag).append('>')
}

private fun ApkArchive.volumeRows(checkpoint: () -> Unit): List<JsonObject> {
    val groups = listOf("dex", "native", "resources", "assets", "other")
    val counts = IntArray(groups.size)
    val expanded = LongArray(groups.size)
    val packed = LongArray(groups.size)
    for ((i, item) in files.withIndex()) {
        if (i % 256 == 0) checkpoint()
        val group = when {
            dexPath.matches(item.path) -> 0
            libraryPath.matches(item.path) -> 1
            item.path.startsWith("res/") || item.path == "resources.arsc" -> 2
            item.path.startsWith("assets/") -> 3
            else -> 4
        }
        counts[group]++
        expanded[group] += item.bytes
        packed[group] += item.packedBytes
    }
    return groups.mapIndexed { i, group -> buildJsonObject {
        put("group", group)
        put("files", counts[i])
        put("bytes", expanded[i])
        put("packedBytes", packed[i])
    } }
}

private fun JsonObject.text(key: String) = get(key)?.takeUnless { it == JsonNull }?.jsonPrimitive?.content

private fun JsonObject.toReportHtml(sha256: String, gaps: Collection<ApkReportLabel>, labels: (ApkReportLabel) -> String) = buildString {
    val language = labels(LANG).takeIf { it == "en" || it == "zh-CN" } ?: "en"
    fun display(row: JsonObject, key: String): String {
        val value = row.text(key) ?: return labels(UNKNOWN)
        return when (key) {
            "group" -> when (value) {
                "dex" -> "DEX"
                "native" -> labels(NATIVE)
                "resources" -> labels(RESOURCES)
                "assets" -> "Assets"
                else -> labels(OTHER)
            }
            "evidence" -> when (value) {
                "defined_class" -> labels(DEFINED_CLASS)
                "packaging" -> labels(PACKAGING)
                "version_file" -> labels(VERSION_FILE)
                else -> labels(UNKNOWN)
            }
            else -> value
        }
    }
    fun table(heading: ApkReportLabel, rows: String?, vararg columns: Pair<String, ApkReportLabel?>) {
        cell("h2", labels(heading))
        val items = if (rows == null) listOf(this@toReportHtml) else getValue(rows).jsonArray.map { it.jsonObject }
        if (items.isEmpty()) {
            cell("p", labels(EMPTY))
            return
        }
        append("<table><thead><tr>")
        for ((_, label) in columns) cell("th", label?.let(labels) ?: "Assets")
        append("</tr></thead><tbody>")
        for (row in items) {
            append("<tr>")
            for ((key, _) in columns) cell("td", display(row, key))
            append("</tr>")
        }
        append("</tbody></table>")
    }
    append("<!doctype html><html lang=\"").append(language).append("\"><head><meta charset=\"utf-8\">")
    append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; base-uri 'none'; form-action 'none'; script-src 'none'\">")
    cell("title", labels(TITLE))
    append("</head><body>")
    cell("h1", labels(TITLE))
    cell("p", "SHA-256: $sha256")
    table(PACKAGE, null, "packageName" to PACKAGE_NAME, "versionName" to VERSION_NAME, "versionCode" to VERSION_CODE,
        "minSdk" to MIN_SDK, "targetSdk" to TARGET_SDK, "permissions" to PERMISSIONS, "components" to COMPONENTS)
    table(COMPONENTS, "componentKinds", "kind" to KIND, "count" to COUNT, "example" to EXAMPLE)
    table(SIZE, "volumes", "group" to KIND, "files" to FILES, "packedBytes" to PACKED, "bytes" to EXPANDED)
    cell("p", "${labels(APK_BYTES)}: ${text("bytes")}. ${labels(SIZE_NOTE)}")
    table(CODE, null, "dexFiles" to DEX_FILES, "dexScanned" to INDEXED, "classesInReadableHeaders" to CLASSES,
        "methodIds" to METHOD_IDS, "fieldIds" to FIELD_IDS, "instructionsScanned" to INSTRUCTIONS, "nativeLibraries" to NATIVE)
    cell("p", labels(CODE_NOTE))
    table(RESOURCES, null, "resources" to RESOURCE_FILES, "assets" to null, "resourceIds" to RESOURCE_IDS, "configurations" to CONFIGS)
    table(DEPENDENCIES, "dependencies", "sdk" to NAME, "version" to VERSION_NAME, "evidence" to EVIDENCE)
    cell("h2", labels(GAPS))
    for (message in gaps.distinct()) cell("p", labels(message))
    cell("p", labels(LIMITS))
    append("</body></html>")
}

internal fun ApkReport.htmlReport(file: File, request: ApkQuery, source: String, checkpoint: () -> Unit): JsonObject =
    localizedHtmlReport(file, request, source, { it.english }, checkpoint)

internal fun ApkReport.localizedHtmlReport(
    file: File, request: ApkQuery, source: String, labels: (ApkReportLabel) -> String, checkpoint: () -> Unit,
): JsonObject {
    checkpoint()
    val gaps = linkedMapOf<String, ApkReportLabel>()
    fun safe(value: String?, pattern: Regex): String? {
        if (value == null || pattern.matches(value) && !sensitiveLabel.containsMatchIn(value)) return value
        gaps["metadata_omitted"] = OMITTED
        return null
    }
    val manifest = archive.binaryManifest?.declarations()
    if (manifest == null) gaps["manifest_unavailable"] = MANIFEST_GAP
    if (manifest?.componentsComplete == false) gaps["partial_components"] = COMPONENT_GAP
    if (manifest?.permissionsComplete == false) gaps["partial_permissions"] = PERMISSION_GAP
    val components = manifest?.components.orEmpty().groupBy { it.kind }.map { (kind, entries) -> buildJsonObject {
        put("kind", kind)
        put("count", entries.size)
        put("example", safe(entries.first().name, reportIdentifier))
    } }
    val volumes = archive.volumeRows(checkpoint)
    val table = archive.resourceTable
    if (table == null && archive.files.any { it.path == "resources.arsc" }) gaps["resource_table_unavailable"] = RESOURCE_GAP
    var configurations = 0L
    for ((i, resource) in table?.resources.orEmpty().withIndex()) {
        if (i % 256 == 0) checkpoint()
        configurations += resource.configurations
    }
    val page = AnalysisPage(request.copy(tool = ApkTool.SDK_DETECT, section = "all", limit = 20))
    val parts = indexDex(file, source, page, checkpoint)
    val headers = archive.dex.mapNotNull { it.header }
    if (headers.size < archive.dex.size) gaps["unreadable_headers"] = DEX_GAP
    if (parts.size < archive.dex.size) gaps["partial_index"] = DEX_GAP
    if (parts.any { !it.classesComplete }) gaps["partial_classes"] = DEX_GAP
    if (parts.any { !it.callsComplete }) gaps["partial_code"] = DEX_GAP
    if (archive.libraries.any { it.header == null }) gaps["unreadable_elf"] = ELF_GAP
    try {
        page.detectSdk(file, archive, parts, checkpoint)
    } catch (_: ZipException) {
        gaps["unreadable_metadata"] = DEPENDENCY_GAP
    } catch (_: InvalidApk) {
        gaps["unreadable_metadata"] = DEPENDENCY_GAP
    }
    checkpoint()
    val detection = page.result(sha256)
    if (detection["nextOffset"] != JsonNull) gaps["dependency_limit"] = DEPENDENCY_GAP
    if (page.budgetReached) gaps["budget_reached"] = DEPENDENCY_GAP
    if (detection["complete"] != JsonPrimitive(true) || detection["skipped"] != JsonPrimitive(0)) gaps["partial_dependencies"] = DEPENDENCY_GAP
    val dependencies = detection.getValue("items").jsonArray.mapNotNull { element ->
        val row = element.jsonObject
        val evidence = row.getValue("evidence").jsonPrimitive.content
        val sdk = row.getValue("sdk").jsonPrimitive.content
        val label = if (evidence == "version_file") safe(sdk, dependencyId) ?: return@mapNotNull null else sdk
        buildJsonObject {
            put("sdk", label)
            put("evidence", evidence)
            put("version", safe(row.text("version"), versionNumber))
        }
    }
    val summary = buildJsonObject {
        put("packageName", safe(manifest?.packageName, reportIdentifier))
        put("versionName", safe(manifest?.versionName, versionNumber))
        put("versionCode", manifest?.versionCode?.takeIf { it >= 0 })
        put("minSdk", manifest?.minSdk?.takeIf { it > 0 })
        put("targetSdk", manifest?.targetSdk?.takeIf { it > 0 })
        put("permissions", manifest?.takeIf { it.permissionsComplete }?.permissions?.size)
        put("components", manifest?.takeIf { it.componentsComplete }?.components?.size)
        put("componentKinds", JsonArray(components))
        put("bytes", bytes)
        put("files", archive.files.size)
        put("volumes", JsonArray(volumes))
        put("dexFiles", archive.dex.size)
        put("dexScanned", page.dexScanned)
        put("classesInReadableHeaders", archive.classCount)
        put("methodIds", headers.sumOf { it.methods.toLong() })
        put("fieldIds", headers.sumOf { it.fields.toLong() })
        put("instructionsScanned", parts.sumOf { it.instructions.toLong() })
        put("nativeLibraries", archive.libraries.size)
        put("resources", archive.resourceCount)
        put("assets", archive.assetCount)
        put("resourceIds", table?.resources?.size)
        put("configurations", configurations.takeIf { table != null })
        put("dependencies", JsonArray(dependencies))
    }
    val result = buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        put("summary", summary)
        put("indexHits", page.indexHits)
        put("skipped", detection.getValue("skipped"))
        put("budgetReached", page.budgetReached)
        put("gaps", JsonArray(gaps.keys.map(::JsonPrimitive)))
        put("complete", gaps.isEmpty())
        put("html", summary.toReportHtml(sha256, gaps.values, labels))
    }
    checkpoint()
    val encoded = result.toString()
    if (encoded.length > 40_000 || encoded.toByteArray().size > 64 * 1024) throw ApkLimitExceeded()
    return result
}
