package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun MethodReference.descriptor(): String {
    val params = parameterTypes
    if (params.size > 512) throw ApkLimitExceeded()
    return buildString {
        append('(')
        for (param in params) {
            if (param.length > 512 || length + param.length > 8192) throw ApkLimitExceeded()
            append(param)
        }
        append(')')
        append(returnType)
    }
}

internal fun AnalysisPage.indexedReferences(parts: List<DexAnalysisIndex>) {
    for (part in parts) {
        if (!part.callsComplete || !part.classesComplete) skip(part.dex, "partial_references")
        instructionsScanned += part.instructions
        part.references(request) { caller, address, opcode, kind, target ->
            add {
                val method = part.method(caller)
                put("kind", kind)
                put("dex", part.dex)
                put("methodIndex", caller)
                put("className", method.owner)
                put("methodName", method.name)
                put("descriptor", method.descriptor)
                put("address", address)
                put("opcode", dexOpcode(opcode, "040")?.mnemonic?.uppercase()?.replace('-', '_')?.replace('/', '_'))
                if (target != null) {
                    put("memberName", target.name)
                    put("targetDescriptor", target.descriptor)
                }
            }
        }
    }
}

internal fun ApkReport.references(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val page = ApkPage(request)
    var dexScanned = 0
    var xmlScanned = 0
    var skipped = 0
    var instructions = 0
    var budgetReached = false
    ZipFile(file).use { zip ->
        if (request.tool == ApkTool.RESOURCE_REF && request.section != "dex") {
            var remaining = 16L * 1024 * 1024
            val entries = if (request.entry == null) archive.files.filter {
                it.path == "AndroidManifest.xml" || it.path.startsWith("res/") && it.path.endsWith(".xml")
            } else listOf(archive.files.singleOrNull { it.path == request.entry } ?: throw ApkEntryMissing())
            for (entry in entries) {
                checkpoint()
                if (entry.bytes > XML_ENTRY_LIMIT) { skipped++; continue }
                if (xmlScanned >= 1024 || entry.bytes > remaining) { budgetReached = true; break }
                remaining -= entry.bytes
                xmlScanned++
                val xml = if (entry.path == "AndroidManifest.xml") archive.binaryManifest else
                    parseBinaryXml(zip.readApkEntry(entry.path, XML_ENTRY_LIMIT, checkpoint), checkpoint)
                if (xml == null) { skipped++; continue }
                for ((i, node) in xml.elements.withIndex()) {
                    if (i % 128 == 0) checkpoint()
                    for (attr in node.attributes) {
                        if (attr.referenceId != request.resourceId) continue
                        if (!page.add { buildJsonObject {
                            put("kind", "xml_attribute")
                            put("entry", entry.path)
                            put("index", i)
                            put("element", node.name)
                            put("attribute", attr.name)
                            put("namespace", attr.namespace)
                        } }) return@use
                    }
                }
            }
        }
        if (request.section == "xml") return@use
        var remaining = DEX_BATCH_BYTES
        var methods = 0
        for (entry in archive.dex) {
            checkpoint()
            val size = entry.file.bytes
            if (entry.header == null || size > MAX_DEX_BYTES) {
                skipped++
                continue
            }
            if (size > remaining) { budgetReached = true; break }
            remaining -= size
            val bytes = try {
                zip.readAnalysisDex(entry, checkpoint)
            } catch (_: InvalidApk) {
                skipped++
                continue
            } catch (_: ApkLimitExceeded) {
                skipped++
                continue
            }
            dexScanned++
            try {
                for (cls in DexBackedDexFile(null, bytes).classes) {
                    checkpoint()
                    for (method in cls.methods) {
                        if (methods++ % 256 == 0) checkpoint()
                        if (methods > 150_000) { budgetReached = true; return@use }
                        val body = method.implementation ?: continue
                        val bodySize = body.instructionsSize
                        if (bodySize !in 0..524_288) { skipped++; continue }
                        var address = 0
                        for (insn in body.instructions) {
                            if (instructions == 2_000_000) { budgetReached = true; return@use }
                            if (instructions++ % 256 == 0) checkpoint()
                            val width = insn.codeUnits
                            if (width <= 0 || width > bodySize - address) throw InvalidApk()
                            if ((insn.opcode == Opcode.CONST || insn.opcode == Opcode.CONST_HIGH16) &&
                                (insn as? NarrowLiteralInstruction)?.narrowLiteral == request.resourceId && !page.add { buildJsonObject {
                                put("kind", "integer_candidate")
                                put("dex", entry.file.path)
                                put("methodIndex", method.methodIndex)
                                put("className", method.definingClass.removePrefix("L").removeSuffix(";").replace('/', '.'))
                                put("methodName", method.name)
                                put("descriptor", method.descriptor())
                                put("address", address)
                                put("opcode", insn.opcode.toString())
                            } }) return@use
                            address += width
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                skipped++
            }
        }
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        if (request.resourceId != null) put("resourceId", request.resourceId.resourceHex())
        put("xmlScanned", xmlScanned)
        put("dexScanned", dexScanned)
        put("instructionsScanned", instructions)
        put("skipped", skipped)
        put("budgetReached", budgetReached)
        put("complete", page.nextOffset == null && skipped == 0 && !budgetReached)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
    }
}
