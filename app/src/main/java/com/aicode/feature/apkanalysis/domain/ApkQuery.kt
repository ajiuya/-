package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal enum class ApkTool(val id: String, val sections: List<String>) {
    INFO("apkInfo", listOf("summary", "manifest", "permissions", "components", "signers")),
    RESOURCES("apkResources", listOf("files", "resources", "libraries")),
    DEX("apkDex", listOf("dex", "classes", "members", "methods", "instructions")),
    DECOMPILE("apkDecompile", listOf("java")),
    SMALI("apkSmali", listOf("smali")),
    XREF("apkXref", listOf("class", "method", "field")),
    XML("apkXml", listOf("xml")),
    RESOURCE_REF("apkResourceRef", listOf("all", "xml", "dex")),
    DIFF("apkDiff", listOf("summary", "permissions", "components", "files", "dex", "resources", "libraries")),
    METHOD_DIFF("apkMethodDiff", listOf("changes", "added", "removed", "modified"));

    val codeView get() = this == DECOMPILE || this == SMALI
    val comparesPackages get() = this == DIFF || this == METHOD_DIFF
    val hasFilter get() = this == INFO || this == RESOURCES || this == DEX || comparesPackages
    val usesDex get() = codeView || this == DEX || this == XREF || this == RESOURCE_REF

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
) {
    companion object {
        private val keys = setOf("path", "section", "query", "offset", "limit", "expectedSha256", "dex", "className",
            "methodIndex", "entry", "memberName", "descriptor", "resourceId", "basePath", "expectedBaseSha256")
        private val hash = Regex("[a-fA-F0-9]{64}")

        fun parse(tool: ApkTool, args: Map<String, JsonElement>): ApkQuery? {
            fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun int(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (args.keys.any { it !in keys }) return null
            fun apkPath(key: String) = text(key)?.takeIf {
                it.length <= 4096 && it.startsWith("~/workspace/") && it.endsWith(".apk", true) && validSegments(it)
            }
            fun fingerprint(key: String) = text(key)?.takeIf(hash::matches)?.lowercase()
            fun label(key: String, max: Int = 512) = text(key)?.takeIf {
                it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)
            }
            val path = apkPath("path") ?: return null
            if (!tool.hasFilter && "query" in args) return null
            val section = if ("section" in args) text("section") ?: return null else tool.sections.first()
            if (section !in tool.sections) return null
            val query = if ("query" in args) text("query") ?: return null else ""
            val offset = if ("offset" in args) int("offset") ?: return null else 0
            val limit = if ("limit" in args) int("limit") ?: return null else 20
            val expected = if ("expectedSha256" in args) fingerprint("expectedSha256") ?: return null else null
            if (offset < 0 || limit !in 1..20 || query.length > 128 || query.any(Char::isISOControl)) return null
            if ((offset > 0 || section == "instructions") && expected == null) return null
            if (section == "summary" && (offset != 0 || query.isNotEmpty())) return null
            if (section == "methods" && query.isBlank()) return null
            val dex = if ("dex" in args) text("dex") ?: return null else null
            if (dex != null && (!tool.usesDex || tool == ApkTool.DEX && section == "dex" || section == "xml" ||
                    dex.length > 64 || !dexPath.matches(dex))) return null
            if (tool.codeView && dex == null) return null
            val needsClass = tool.codeView || tool == ApkTool.XREF || section == "members" ||
                tool == ApkTool.METHOD_DIFF && "className" in args
            val member = if (needsClass) label("className")?.takeIf { '/' !in it && ';' !in it } ?: return null else null
            if (!needsClass && "className" in args) return null
            val index = if (section == "instructions" || tool == ApkTool.SMALI && "methodIndex" in args) {
                if (dex == null || query.isNotEmpty() || offset >= DEX_BATCH_BYTES / 2) return null
                int("methodIndex")?.takeIf { it in 0..0xffff } ?: return null
            } else null
            if (index == null && "methodIndex" in args || index != null && expected == null) return null
            val needsName = tool == ApkTool.XREF && section != "class"
            if (!needsName && ("memberName" in args || "descriptor" in args)) return null
            val name = if (needsName) label("memberName") ?: return null else null
            val descriptor = if ("descriptor" in args) label("descriptor", 2048) ?: return null else null
            if (descriptor != null && (descriptor.startsWith('(') != (section == "method"))) return null
            if ("entry" in args && tool != ApkTool.XML && !(tool == ApkTool.RESOURCE_REF && section == "xml")) return null
            val entry = if ("entry" in args) text("entry")?.takeIf {
                it == "AndroidManifest.xml" || it.startsWith("res/") && it.endsWith(".xml") && it.length <= 512 && validSegments(it)
            } ?: return null else null
            val resource = if (tool == ApkTool.RESOURCE_REF) {
                val id = text("resourceId") ?: return null
                if (!Regex("0[xX][a-fA-F0-9]{8}").matches(id)) return null
                id.substring(2).toUInt(16).toInt().takeIf { it ushr 24 != 0 } ?: return null
            } else null
            if (resource == null && "resourceId" in args) return null
            if (!tool.comparesPackages && ("basePath" in args || "expectedBaseSha256" in args)) return null
            val base = if (tool.comparesPackages) apkPath("basePath")?.takeIf { it != path } ?: return null else null
            val baseHash = if ("expectedBaseSha256" in args) fingerprint("expectedBaseSha256") ?: return null else null
            if (base != null && (expected == null) != (baseHash == null)) return null
            return ApkQuery(path, section, query, offset, limit, expected, dex, member, index, tool, entry,
                name, descriptor, resource, base, baseHash)
        }

        private fun validSegments(value: String) = value.none { it.isISOControl() || it == '\\' } &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." }
    }

    fun inspect(
        cache: File,
        open: () -> InputStream,
        checkpoint: () -> Unit,
        openBase: (() -> InputStream)? = null,
        signerFingerprints: (File) -> List<String>?,
    ): JsonObject {
        fun report(file: File, hash: String): ApkReport {
            val archive = inspectApkArchive(
                file, indexClasses = section == "classes", memberClassName = className.takeIf { section == "members" },
                indexResources = tool == ApkTool.RESOURCES && section == "resources", selectedDex = dex,
                methodQuery = query.takeIf { section == "methods" }, methodLimit = limit,
                codeDexPath = dex, codeMethodIndex = methodIndex.takeIf { section == "instructions" },
                decodeInstructions = section == "instructions", offset = offset, checkpoint = checkpoint,
            )
            checkpoint()
            val certs = if (section == "signers" || section == "summary") signerFingerprints(file) else null
            checkpoint()
            val methods = if (tool == ApkTool.METHOD_DIFF) archive.indexMethods(file, this, checkpoint) else null
            return ApkReport(hash, file.length(), archive, certs, methods)
        }
        try {
            val baseline = if (tool.comparesPackages) withApkSnapshot(cache, requireNotNull(openBase), checkpoint) { file, hash ->
                if (expectedBaseSha256 != null && expectedBaseSha256 != hash) throw ApkSourceChanged()
                report(file, hash)
            } else null
            return withApkSnapshot(cache, open, checkpoint) { file, hash ->
                if (expectedSha256 != null && expectedSha256 != hash) throw ApkSourceChanged()
                val current = report(file, hash)
                val result = when (tool) {
                    ApkTool.DECOMPILE, ApkTool.SMALI -> current.codeView(file, this, checkpoint)
                    ApkTool.XREF, ApkTool.RESOURCE_REF -> current.references(file, this, checkpoint)
                    ApkTool.XML -> current.xmlView(file, this, checkpoint)
                    ApkTool.DIFF -> current.diff(requireNotNull(baseline), this, checkpoint)
                    ApkTool.METHOD_DIFF -> current.methodDiff(requireNotNull(baseline), this, checkpoint)
                    else -> current.answer(this, checkpoint)
                }
                if (result.toString().toByteArray().size > 64 * 1024) throw ApkLimitExceeded()
                checkpoint()
                result
            }
        } catch (_: ZipException) {
            throw InvalidApk()
        }
    }
}
