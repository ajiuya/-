package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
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

private fun ApkQuery.match(instruction: Instruction, owner: String?): String? {
    if (resourceId != null) {
        if (instruction.opcode != Opcode.CONST && instruction.opcode != Opcode.CONST_HIGH16) return null
        return "integer_candidate".takeIf { (instruction as? NarrowLiteralInstruction)?.narrowLiteral == resourceId }
    }
    val ref = (instruction as? ReferenceInstruction)?.reference ?: return null
    return when (ref) {
        is TypeReference -> "type".takeIf { section == "class" && ref.type.trimStart('[') == owner }
        is MethodReference -> "method".takeIf { ref.definingClass == owner && (section == "class" ||
            section == "method" && memberName == ref.name && (descriptor == null || descriptor == ref.descriptor())) }
        is FieldReference -> "field".takeIf { ref.definingClass == owner && (section == "class" ||
            section == "field" && memberName == ref.name && (descriptor == null || descriptor == ref.type)) }
        else -> null
    }
}

internal fun ApkReport.references(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val page = ApkPage(request)
    var dexScanned = 0
    var xmlScanned = 0
    var skipped = 0
    var instructions = 0
    var budgetReached = false
    val owner = request.className?.dexDescriptor()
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
                            val kind = request.match(insn, owner)
                            if (kind != null && !page.add { buildJsonObject {
                                put("kind", kind)
                                put("dex", entry.file.path)
                                put("methodIndex", method.methodIndex)
                                put("className", method.definingClass.removePrefix("L").removeSuffix(";").replace('/', '.'))
                                put("methodName", method.name)
                                put("descriptor", method.descriptor())
                                put("address", address)
                                put("opcode", insn.opcode.toString())
                                when (val ref = (insn as? ReferenceInstruction)?.reference) {
                                    is MethodReference -> { put("memberName", ref.name); put("targetDescriptor", ref.descriptor()) }
                                    is FieldReference -> { put("memberName", ref.name); put("targetDescriptor", ref.type) }
                                }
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
