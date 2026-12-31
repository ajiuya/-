package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal const val MAX_MAPPING_BYTES = 64L * 1024 * 1024

internal enum class ApkTool(val id: String, val sections: List<String>) {
    INFO("apkInfo", listOf("summary", "manifest", "permissions", "components", "signers")),
    RESOURCES("apkResources", listOf("files", "resources", "libraries")),
    DEX("apkDex", listOf("dex", "classes", "members", "methods", "instructions")),
    DECOMPILE("apkDecompile", listOf("java", "related", "paired")),
    SMALI("apkSmali", listOf("smali")),
    XREF("apkXref", listOf("class", "method", "field")),
    XML("apkXml", listOf("xml")),
    RESOURCE_REF("apkResourceRef", listOf("all", "xml", "dex")),
    DIFF("apkDiff", listOf("summary", "permissions", "components", "files", "dex", "resources", "libraries")),
    METHOD_DIFF("apkMethodDiff", listOf("changes", "added", "removed", "modified", "instructions")),
    STRINGS("apkStrings", listOf("all", "dex", "resources")),
    FIND("apkFind", listOf("all", "class", "method", "field", "string", "resource")),
    CALL_GRAPH("apkCallGraph", listOf("callers", "callees", "path")),
    CLASS_TREE("apkClassTree", listOf("parents", "children", "interfaces", "implementations")),
    NATIVE("apkNative", listOf("libraries", "dependencies", "imports", "exports", "jni", "sections", "segments", "metadata", "symbols", "versions")),
    CONTROL_FLOW("apkControlFlow", listOf("blocks", "edges")),
    RETRACE("apkRetrace", listOf("class", "member", "stack")),
    RESOURCE_VALUES("apkResourceValues", listOf("values", "references")),
    SDK_DETECT("apkSdkDetect", listOf("all", "frameworks", "libraries")),
    VERIFY("apkVerify", listOf("verification")),
    SPLIT("apkSplit", listOf("packages")),
    DATA_FLOW("apkDataFlow", listOf("definitions", "uses")),
    UI_TRACE("apkUiTrace", listOf("all", "xml", "dex")),
    CRASH_TRACE("apkCrashTrace", listOf("stack")),
    SIZE_DIFF("apkSizeDiff", listOf("summary", "categories", "abi", "files", "libraries")),
    COMPONENT_GRAPH("apkComponentGraph", listOf("all", "manifest", "navigation")),
    DEPENDENCY_GRAPH("apkDependencyGraph", listOf("packages", "inheritance", "native")),
    ASSET_PREVIEW("apkAssetPreview", listOf("preview", "structure")),
    REPORT("apkReport", listOf("html"));

    val codeView get() = this == DECOMPILE || this == SMALI
    val comparesPackages get() = this == DIFF || this == METHOD_DIFF || this == SIZE_DIFF
    val search get() = this == STRINGS || this == FIND
    val graph get() = this == CALL_GRAPH || this == CLASS_TREE
    val hasFilter get() = this == INFO || this == RESOURCES || this == DEX || comparesPackages || search ||
        this == NATIVE || this == RESOURCE_VALUES || this == SDK_DETECT || this == UI_TRACE ||
        this == COMPONENT_GRAPH || this == DEPENDENCY_GRAPH
    val needsMethod get() = this == CONTROL_FLOW || this == DATA_FLOW
    val needsDex get() = codeView || needsMethod
    val usesDex get() = needsDex || this == DEX || this == XREF || this == RESOURCE_REF || search || graph || this == SDK_DETECT
    val resumable get() = search || this == XREF || this == SDK_DETECT || this == UI_TRACE ||
        this == CRASH_TRACE || this == COMPONENT_GRAPH || this == DEPENDENCY_GRAPH

    companion object {
        val ids = entries.map { it.id }.toSet()
        val lowercaseIds = ids.map { it.lowercase() }.toSet()
    }
}

internal class ApkSourceChanged : IOException("APK content changed")
internal class ApkEntryMissing : IOException("APK entry or definition missing")
internal class ApkDecodeFailed : IOException("Could not decode selected APK content")

internal data class ApkQuery(
    val path: String,
    val section: String,
    val query: String,
    val offset: Int,
    val limit: Int,
    val expectedSha256: String?,
    val dex: String?,
    val className: String?,
    val methodIndex: Int?,
    val tool: ApkTool,
    val entry: String?,
    val memberName: String?,
    val descriptor: String?,
    val resourceId: Int?,
    val basePath: String?,
    val expectedBaseSha256: String?,
    val depth: Int = 2,
    val packagePrefix: String? = null,
    val destination: MethodKey? = null,
    val stackTrace: String? = null,
    val splitPaths: List<String> = emptyList(),
    val expectedSetSha256: String? = null,
    val expectedSignerSha256: String? = null,
    val startDex: Int = 0,
    val context: Int = 0,
    val alsoQuery: List<String> = emptyList(),
    val register: Int? = null,
    val address: Int? = null,
    val mappingPath: String? = null,
    val expectedMappingSha256: String? = null,
) {
    val instructionDiff get() = tool == ApkTool.METHOD_DIFF && section == "instructions"
    val inlineOnly get() = when (tool) {
        ApkTool.DATA_FLOW, ApkTool.UI_TRACE, ApkTool.CRASH_TRACE, ApkTool.SIZE_DIFF, ApkTool.COMPONENT_GRAPH,
        ApkTool.DEPENDENCY_GRAPH, ApkTool.ASSET_PREVIEW, ApkTool.REPORT -> true
        ApkTool.DECOMPILE -> section == "related" || section == "paired"
        else -> false
    }
    val inputLimit get() = if (tool == ApkTool.RETRACE) MAX_MAPPING_BYTES else MAX_APK_BYTES
    val terms get() = listOf(query) + alsoQuery
    val searchResources get() = tool.search && (startDex == 0 || context > 0) && dex == null && section in setOf("all", "resource", "resources")
    companion object {
        private val keys = setOf("path", "section", "query", "offset", "limit", "expectedSha256", "dex", "className",
            "methodIndex", "entry", "memberName", "descriptor", "resourceId", "basePath", "expectedBaseSha256",
            "depth", "packagePrefix", "targetClassName", "targetMemberName", "targetDescriptor", "stackTrace",
            "splitPaths", "expectedSetSha256", "expectedSignerSha256", "startDex", "context", "alsoQuery",
            "register", "address", "mappingPath", "expectedMappingSha256")
        private val mappingExtensions = setOf("txt", "map", "mapping")
        private val hash = Regex("[a-fA-F0-9]{64}")

        fun parse(tool: ApkTool, args: Map<String, JsonElement>): ApkQuery? {
            fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun int(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (args.keys.any { it !in keys }) return null
            fun workspacePath(value: String) = value.length <= 4096 && value.startsWith("~/workspace/") && validSegments(value)
            fun texts(key: String, max: Int): List<String>? {
                if (key !in args) return emptyList()
                val values = args[key] as? JsonArray ?: return null
                if (values.size !in 1..max) return null
                return values.map { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: return null }
            }
            fun fingerprint(key: String) = text(key)?.takeIf(hash::matches)?.lowercase()
            fun label(key: String, max: Int = 512) = text(key)?.takeIf {
                it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)
            }
            val path = text("path")?.takeIf(::workspacePath) ?: return null
            val suffix = path.substringAfterLast('.').lowercase()
            when (tool) {
                ApkTool.RETRACE -> if (suffix !in mappingExtensions) return null
                ApkTool.SPLIT -> if (suffix !in setOf("apk", "apks", "xapk")) return null
                else -> if (suffix != "apk") return null
            }
            if (!tool.hasFilter && "query" in args) return null
            if (tool == ApkTool.REPORT && ("limit" in args || "offset" in args)) return null
            val section = if ("section" in args) text("section") ?: return null else tool.sections.first()
            if (section !in tool.sections) return null
            val query = if ("query" in args) text("query") ?: return null else ""
            val offset = if ("offset" in args) int("offset") ?: return null else 0
            val limit = if ("limit" in args) int("limit") ?: return null else 20
            val expected = if ("expectedSha256" in args) fingerprint("expectedSha256") ?: return null else null
            if (offset < 0 || limit !in 1..20 || query.length > 128 || query.any(Char::isISOControl)) return null
            if ((offset > 0 || section == "instructions") && expected == null) return null
            if ((section == "summary" || tool == ApkTool.VERIFY || tool == ApkTool.REPORT) &&
                (offset != 0 || query.isNotEmpty())) return null
            val mapping = if ("mappingPath" in args) text("mappingPath")?.takeIf {
                tool == ApkTool.CRASH_TRACE && workspacePath(it) && it.substringAfterLast('.').lowercase() in mappingExtensions
            } ?: return null else null
            val mappingHash = if ("expectedMappingSha256" in args) fingerprint("expectedMappingSha256") ?: return null else null
            if ((mapping != null && expected != null) != (mappingHash != null)) return null
            val register = if ("register" in args) int("register")?.takeIf {
                tool == ApkTool.DATA_FLOW && it in 0..0xffff
            } ?: return null else null
            val address = if ("address" in args) int("address")?.takeIf {
                tool == ApkTool.DATA_FLOW && it in 0 until 32_768
            } ?: return null else null
            val splitPaths = texts("splitPaths", 31) ?: return null
            if (splitPaths.isNotEmpty() && (tool != ApkTool.SPLIT || suffix != "apk" ||
                    splitPaths.any { !workspacePath(it) || !it.endsWith(".apk", true) } ||
                    (splitPaths + path).distinct().size != splitPaths.size + 1)) return null
            val setHash = if ("expectedSetSha256" in args) fingerprint("expectedSetSha256") ?: return null else null
            if (setHash != null && (splitPaths.isEmpty() || expected == null) ||
                splitPaths.isNotEmpty() && offset > 0 && setHash == null) return null
            val signer = if ("expectedSignerSha256" in args) fingerprint("expectedSignerSha256")?.takeIf {
                tool == ApkTool.VERIFY
            } ?: return null else null
            val also = texts("alsoQuery", 3) ?: return null
            if (also.isNotEmpty() && (!tool.search || also.any { it.length > 128 || it.isBlank() || it.any(Char::isISOControl) })) return null
            val context = if ("context" in args) int("context")?.takeIf { tool == ApkTool.STRINGS && it in 0..4 } ?: return null else 0
            val stack = if ("stackTrace" in args) text("stackTrace")?.takeIf {
                section == "stack" && it.isNotBlank() && it.length <= 16_384 && it.none { c -> c.isISOControl() && c !in "\n\r\t" }
            } ?: return null else null
            if (section == "stack" && stack == null) return null
            if ((section == "methods" || tool.search) && query.isBlank()) return null
            if (!tool.graph && ("depth" in args || "packagePrefix" in args)) return null
            val depth = if ("depth" in args) int("depth")?.takeIf { it in 1..4 } ?: return null else 2
            val prefix = if ("packagePrefix" in args) label("packagePrefix", 256)?.removeSuffix(".")?.takeIf {
                it.split('.').all { part -> part.isNotBlank() } && '/' !in it && ';' !in it
            } ?: return null else null
            val dex = if ("dex" in args) text("dex") ?: return null else null
            if (dex != null && (!tool.usesDex || tool == ApkTool.DEX && section == "dex" || section == "xml" ||
                    dex.length > 64 || !dexPath.matches(dex))) return null
            if (tool.needsDex && dex == null || dex != null && section in setOf("resource", "resources", "libraries")) return null
            val start = if ("startDex" in args) int("startDex")?.takeIf {
                tool.resumable && dex == null && expected != null && it in 1..32767 &&
                    section !in setOf("resource", "resources", "libraries", "xml", "manifest", "native")
            } ?: return null else 0
            val diff = tool == ApkTool.METHOD_DIFF && section == "instructions"
            if (diff && query.isNotEmpty()) return null
            val needsClass = tool.needsDex || tool == ApkTool.XREF || tool.graph || section == "members" ||
                tool == ApkTool.RETRACE && section != "stack" || diff || tool == ApkTool.METHOD_DIFF && "className" in args
            val member = if (needsClass) label("className")?.takeIf { '/' !in it && ';' !in it } ?: return null else null
            if (!needsClass && "className" in args) return null
            val index = if (tool == ApkTool.DEX && section == "instructions" || tool.needsMethod || section == "paired" ||
                tool.codeView && "methodIndex" in args) {
                if (dex == null || query.isNotEmpty() || offset >= DEX_BATCH_BYTES / 2) return null
                int("methodIndex")?.takeIf { it in 0..0xffff } ?: return null
            } else null
            if (index == null && "methodIndex" in args || index != null && expected == null) return null
            val needsName = tool == ApkTool.XREF && section != "class" || tool == ApkTool.CALL_GRAPH || diff || section == "member"
            if (!needsName && ("memberName" in args || "descriptor" in args)) return null
            val name = if (needsName) label("memberName") ?: return null else null
            val descriptor = if ("descriptor" in args) {
                if (tool == ApkTool.RETRACE) return null
                label("descriptor", MAX_METHOD_SIGNATURE_LENGTH) ?: return null
            } else null
            if (descriptor != null && (descriptor.startsWith('(') != (section == "method" || tool == ApkTool.CALL_GRAPH || diff))) return null
            if (diff && descriptor == null) return null
            val destination = if (section == "path") {
                if (descriptor == null) return null
                MethodKey(label("targetClassName")?.takeIf { '/' !in it && ';' !in it } ?: return null,
                    label("targetMemberName") ?: return null,
                    label("targetDescriptor", MAX_METHOD_SIGNATURE_LENGTH)?.takeIf { it.startsWith('(') } ?: return null)
            } else {
                if (args.keys.any { it.startsWith("target") }) return null
                null
            }
            val library = tool == ApkTool.NATIVE && section != "libraries"
            val asset = tool == ApkTool.ASSET_PREVIEW
            if ((library || asset) && "entry" !in args) return null
            if ("entry" in args && !library && !asset && tool != ApkTool.XML && !(tool == ApkTool.RESOURCE_REF && section == "xml")) return null
            val entry = if ("entry" in args) text("entry")?.takeIf {
                it.length <= 512 && validSegments(it) && when {
                    library -> libraryPath.matches(it)
                    asset -> ':' !in it && (it.startsWith("res/") || it.startsWith("assets/"))
                    else -> it == "AndroidManifest.xml" || it.startsWith("res/") && it.endsWith(".xml")
                }
            } ?: return null else null
            val byResource = tool == ApkTool.RESOURCE_VALUES || tool == ApkTool.UI_TRACE
            if (byResource && (("query" in args) == ("resourceId" in args) || "query" in args && query.isBlank())) return null
            val resource = if (tool == ApkTool.RESOURCE_REF || byResource && "resourceId" in args) {
                val id = text("resourceId") ?: return null
                if (!Regex("0[xX][a-fA-F0-9]{8}").matches(id)) return null
                id.substring(2).toUInt(16).toInt().takeIf { it ushr 24 != 0 } ?: return null
            } else null
            if (resource == null && "resourceId" in args) return null
            if (!tool.comparesPackages && ("basePath" in args || "expectedBaseSha256" in args)) return null
            val base = if (tool.comparesPackages) text("basePath")?.takeIf {
                it != path && workspacePath(it) && it.endsWith(".apk", true)
            } ?: return null else null
            val baseHash = if ("expectedBaseSha256" in args) fingerprint("expectedBaseSha256") ?: return null else null
            if (base != null && (expected == null) != (baseHash == null)) return null
            return ApkQuery(path, section, query, offset, limit, expected, dex, member, index, tool, entry,
                name, descriptor, resource, base, baseHash, depth, prefix, destination, stack, splitPaths, setHash, signer, start, context, also,
                register, address, mapping, mappingHash)
        }

        private fun validSegments(value: String) = value.none { it.isISOControl() || it == '\\' } &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." }
    }

    fun inspect(
        cache: File,
        open: () -> InputStream,
        checkpoint: () -> Unit,
        openBase: (() -> InputStream)? = null,
        indexSource: String = "",
        openSplit: ((String) -> InputStream)? = null,
        openMapping: (() -> InputStream)? = null,
        reportLabels: (ApkReportLabel) -> String = { it.english },
        signerFingerprints: (File) -> List<String>?,
    ): JsonObject {
        fun report(file: File, hash: String): ApkReport {
            val values = tool == ApkTool.RESOURCE_VALUES || tool == ApkTool.UI_TRACE || tool == ApkTool.ASSET_PREVIEW
            val archive = inspectApkArchive(
                file, indexClasses = section == "classes", memberClassName = className.takeIf { section == "members" },
                indexResources = searchResources || tool == ApkTool.RESOURCES && section == "resources" || values || tool == ApkTool.REPORT,
                selectedDex = dex.takeUnless { section == "related" },
                stringQuery = query.takeIf { searchResources || tool == ApkTool.UI_TRACE && it.isNotEmpty() },
                extraQueries = alsoQuery, collectValues = values,
                methodQuery = query.takeIf { section == "methods" }, methodLimit = limit,
                codeDexPath = dex, codeMethodIndex = methodIndex.takeIf { section == "instructions" },
                decodeInstructions = section == "instructions", offset = offset, checkpoint = checkpoint,
            )
            checkpoint()
            val certs = if (section == "signers" || section == "summary" && tool != ApkTool.SIZE_DIFF) signerFingerprints(file) else null
            checkpoint()
            val methods = if (tool == ApkTool.METHOD_DIFF) archive.indexMethods(file, this, checkpoint) else null
            return ApkReport(hash, file.length(), archive, certs, methods)
        }
        try {
            val baseline = if (tool.comparesPackages) withApkSnapshot(cache, requireNotNull(openBase), checkpoint) { file, hash ->
                if (expectedBaseSha256 != null && expectedBaseSha256 != hash) throw ApkSourceChanged()
                report(file, hash)
            } else null
            return withApkSnapshot(cache, open, checkpoint, inputLimit) { file, hash ->
                if (expectedSha256 != null && expectedSha256 != hash) throw ApkSourceChanged()
                val current by lazy { report(file, hash) }
                val result = when (tool) {
                    ApkTool.RETRACE -> retrace(file, hash, checkpoint)
                    ApkTool.SPLIT -> splitPackages(file, hash, openSplit, checkpoint)
                    ApkTool.VERIFY -> current.verifySignatures(file, this, checkpoint)
                    ApkTool.RESOURCE_VALUES -> current.resourceValues(this, checkpoint)
                    ApkTool.CONTROL_FLOW -> current.controlFlow(file, this, checkpoint)
                    ApkTool.DATA_FLOW -> current.dataFlow(file, this, checkpoint)
                    ApkTool.CRASH_TRACE -> if (mappingPath == null) {
                        current.crashTrace(file, this, indexSource, null, null, checkpoint)
                    } else withApkSnapshot(cache, requireNotNull(openMapping), checkpoint, MAX_MAPPING_BYTES) { mapping, mappingHash ->
                        if (expectedMappingSha256 != null && expectedMappingSha256 != mappingHash) throw ApkSourceChanged()
                        current.crashTrace(file, this, indexSource, mapping, mappingHash, checkpoint)
                    }
                    ApkTool.SIZE_DIFF -> current.sizeDiff(requireNotNull(baseline), this, checkpoint)
                    ApkTool.ASSET_PREVIEW -> current.assetPreview(file, this, checkpoint)
                    ApkTool.REPORT -> current.localizedHtmlReport(file, this, indexSource, reportLabels, checkpoint)
                    ApkTool.DECOMPILE, ApkTool.SMALI -> if (section == "related" || section == "paired") {
                        current.codeContext(file, this, indexSource, checkpoint)
                    } else current.codeView(file, this, checkpoint)
                    ApkTool.RESOURCE_REF -> current.references(file, this, checkpoint)
                    ApkTool.XML -> current.xmlView(file, this, checkpoint)
                    ApkTool.UI_TRACE, ApkTool.COMPONENT_GRAPH, ApkTool.DEPENDENCY_GRAPH,
                    ApkTool.SDK_DETECT, ApkTool.XREF,
                    ApkTool.STRINGS, ApkTool.FIND, ApkTool.CALL_GRAPH, ApkTool.CLASS_TREE, ApkTool.NATIVE ->
                        current.analyze(file, this, indexSource, checkpoint)
                    ApkTool.DIFF -> current.diff(requireNotNull(baseline), this, checkpoint)
                    ApkTool.METHOD_DIFF -> current.methodDiff(requireNotNull(baseline), this, checkpoint)
                    else -> current.answer(this, checkpoint)
                }
                val encoded = result.toString()
                // ToolOutputStore archives data longer than its inline character budget on the execution backend.
                if (inlineOnly && encoded.length > 40_000 || encoded.toByteArray().size > 64 * 1024) throw ApkLimitExceeded()
                checkpoint()
                result
            }
        } catch (_: ZipException) {
            throw InvalidApk()
        }
    }
}
