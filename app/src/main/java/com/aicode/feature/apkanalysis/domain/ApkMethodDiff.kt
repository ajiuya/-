package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.ValueType
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethod
import com.android.tools.smali.dexlib2.dexbacked.instruction.DexBackedInstruction
import com.android.tools.smali.dexlib2.formatter.DexFormattedWriter
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.UnknownInstruction
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import java.io.File
import java.io.IOException
import java.io.Writer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class MethodKey(val owner: String, val name: String, val descriptor: String)
internal data class CodeLine(val address: Int, val text: String)
internal class MethodStamp(
    val dex: String, val index: Int, val digest: ByteArray, val lines: List<CodeLine>? = null, val codeUnits: Int = 0,
)
internal class ApkMethodIndex {
    val methods = linkedMapOf<MethodKey, MethodStamp?>()
    var skippedDex = 0
    var ambiguous = 0
    var budgetReached = false
    val complete get() = skippedDex == 0 && ambiguous == 0 && !budgetReached
}

private fun compareInstructions(
    old: List<CodeLine>, new: List<CodeLine>, page: ApkPage, checkpoint: () -> Unit,
): Boolean {
    var start = 0
    var endOld = old.size
    var endNew = new.size
    while (start < minOf(endOld, endNew) && old[start].text == new[start].text) start++
    while (endOld > start && endNew > start && old[endOld - 1].text == new[endNew - 1].text) { endOld--; endNew-- }
    val rows = endOld - start + 1
    val cols = endNew - start + 1
    val lcs = if (rows.toLong() * cols <= 1_000_000) IntArray(rows * cols) else null
    if (lcs != null) for (i in rows - 2 downTo 0) {
        if (i % 64 == 0) checkpoint()
        for (j in cols - 2 downTo 0) {
            val k = i * cols + j
            lcs[k] = if (old[start + i].text == new[start + j].text) 1 + lcs[k + cols + 1]
                else maxOf(lcs[k + 1], lcs[k + cols])
        }
    }
    var i = start
    var j = start
    while (i < endOld || j < endNew) {
        checkpoint()
        if (lcs != null && i < endOld && j < endNew && old[i].text == new[j].text) { i++; j++; continue }
        val k = (i - start) * cols + j - start
        val remove = j == endNew || i < endOld && (lcs == null || lcs[k + cols] >= lcs[k + 1])
        val line = if (remove) old[i++] else new[j++]
        if (!page.add { buildJsonObject {
            put("change", if (remove) "removed" else "added")
            put("address", line.address)
            put("instruction", line.text)
        } }) break
    }
    return lcs != null
}

private fun MessageDigest.number(value: Int) {
    for (shift in 0..24 step 8) update((value ushr shift).toByte())
}

private class ReferenceText : Writer() {
    private val text = StringBuilder()
    private val formatter = object : DexFormattedWriter(this@ReferenceText) {
        override fun writeCallSite(callSite: CallSiteReference) {
            super.writeCallSite(object : CallSiteReference by callSite {
                override fun getName() = "call_site"
            })
        }

        override fun writeEncodedValue(value: EncodedValue) {
            write(ValueType.getValueTypeName(value.valueType))
            write(":")
            super.writeEncodedValue(value)
        }
    }
    private var remaining = DEX_BATCH_BYTES

    override fun write(buffer: CharArray, offset: Int, length: Int) {
        if (length > remaining || length > 262_144 - text.length) throw ApkLimitExceeded()
        remaining -= length
        text.append(buffer, offset, length)
    }

    override fun close() = Unit
    override fun flush() = Unit

    fun format(reference: Reference): String {
        text.setLength(0)
        formatter.writeReference(reference)
        return text.toString()
    }
}

private fun MessageDigest.symbol(value: String) {
    if (value.length > 262_144) throw ApkLimitExceeded()
    val bytes = value.toByteArray()
    number(bytes.size)
    update(bytes)
}

private fun MessageDigest.methodStamp(
    method: DexBackedMethod, bytes: ByteArray, references: ReferenceText, checkpoint: () -> Unit,
    lines: MutableList<CodeLine>?,
): ByteArray {
    reset()
    number(method.accessFlags)
    val code = method.implementation ?: return digest()
    number(code.registerCount)
    number(code.instructionsSize)
    var units = 0
    var chars = 1_000_000
    for ((index, instruction) in code.instructions.withIndex()) {
        if (index % 256 == 0) checkpoint()
        if (instruction is UnknownInstruction) throw InvalidApk()
        val start = (instruction as DexBackedInstruction).instructionStart
        val width = instruction.codeUnits
        if (width !in 1..(code.instructionsSize - units) || start !in 0..bytes.size - width * 2) throw InvalidApk()
        val first = (instruction as? ReferenceInstruction)?.let { references.format(it.reference) }
        val second = (instruction as? DualReferenceInstruction)?.let { references.format(it.reference2) }
        if (lines != null) {
            if (width > 512 || lines.size >= 32768 || (first?.length ?: 0) + (second?.length ?: 0) > 4096) throw ApkLimitExceeded()
            val text = buildString {
                append(instruction.opcode.toString())
                for (i in 0 until width) {
                    if (i == 2 && instruction.opcode == Opcode.CONST_STRING_JUMBO) continue
                    append(' ')
                    when {
                        i == 1 && first != null -> append(first)
                        i == 3 && second != null -> append(second)
                        else -> {
                            val pos = start + i * 2
                            val word = (bytes[pos].toInt() and 255) or ((bytes[pos + 1].toInt() and 255) shl 8)
                            append(word.toString(16).padStart(4, '0'))
                        }
                    }
                }
            }
            chars -= text.length
            if (chars < 0) throw ApkLimitExceeded()
            lines.add(CodeLine(units, text))
        }
        units += width
        if (first == null) {
            update(bytes, start, width * 2)
            continue
        }
        // Word 1 is a pool index. Invoke instructions keep registers in word 2 and may have another index in word 3.
        update(bytes, start, 2)
        symbol(first)
        if (width >= 3 && instruction.opcode != Opcode.CONST_STRING_JUMBO) update(bytes, start + 4, 2)
        if (second != null) symbol(second)
    }
    if (units != code.instructionsSize) throw InvalidApk()
    val blocks = code.tryBlocks
    if (blocks.size > 4096) throw ApkLimitExceeded()
    number(blocks.size)
    for (block in blocks) {
        checkpoint()
        number(block.startCodeAddress)
        number(block.codeUnitCount)
        val handlers = block.exceptionHandlers
        if (handlers.size > 512) throw ApkLimitExceeded()
        number(handlers.size)
        for (handler in handlers) {
            symbol(handler.exceptionType.orEmpty())
            number(handler.handlerCodeAddress)
        }
    }
    return digest()
}

internal fun ApkArchive.indexMethods(file: File, request: ApkQuery, checkpoint: () -> Unit): ApkMethodIndex =
    indexMethods(file, request, checkpoint, null)

internal fun ApkArchive.indexMethods(
    file: File, request: ApkQuery, checkpoint: () -> Unit, wanted: Map<String, Set<String>>?,
): ApkMethodIndex {
    val result = ApkMethodIndex()
    val digest = MessageDigest.getInstance("SHA-256")
    val references = ReferenceText()
    var bytesLeft = if (request.instructionDiff || wanted != null) 4 * DEX_BATCH_BYTES else DEX_BATCH_BYTES
    var textLeft = 4_000_000
    var unitsLeft = 4_000_000
    var visited = 0
    ZipFile(file).use { zip ->
        for (entry in dex) {
            checkpoint()
            if (entry.header == null || entry.file.bytes > MAX_DEX_BYTES) {
                result.skippedDex++
                continue
            }
            if (entry.file.bytes > bytesLeft) { result.budgetReached = true; break }
            bytesLeft -= entry.file.bytes
            try {
                val bytes = zip.readAnalysisDex(entry, checkpoint)
                for (cls in DexBackedDexFile(null, bytes).classes) {
                    checkpoint()
                    val owner = cls.type.removePrefix("L").removeSuffix(";").replace('/', '.')
                    if (owner.length > 512) throw ApkLimitExceeded()
                    if (request.className != null && request.className != owner) continue
                    val members = wanted?.get(owner)
                    if (wanted != null && members == null) continue
                    for (method in cls.methods) {
                        if (visited++ % 128 == 0) checkpoint()
                        if (visited > 250_000) { result.budgetReached = true; return@use }
                        val name = method.name
                        if (members != null && name !in members) continue
                        if (name.length > 512 || method.returnType.length > 512) throw ApkLimitExceeded()
                        if (request.instructionDiff && name != request.memberName) continue
                        val desc = method.descriptor()
                        if (request.instructionDiff && desc != request.descriptor) continue
                        if (request.query.isNotEmpty() && !"$owner.$name$desc".contains(request.query, true)) continue
                        val key = MethodKey(owner, name, desc)
                        if (key in result.methods) {
                            if (result.methods.put(key, null) != null) result.ambiguous++
                            continue
                        }
                        val units = method.implementation?.instructionsSize ?: 0
                        if (units !in 0..524_288) throw InvalidApk()
                        textLeft -= owner.length + name.length + desc.length
                        unitsLeft -= units
                        if (result.methods.size >= 50_000 || textLeft < 0 || unitsLeft < 0) {
                            result.budgetReached = true
                            return@use
                        }
                        val lines = if (request.instructionDiff) mutableListOf<CodeLine>() else null
                        val hash = digest.methodStamp(method, bytes, references, checkpoint, lines)
                        result.methods[key] = MethodStamp(entry.file.path, method.methodIndex, hash, lines, units)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ApkLimitExceeded) {
                result.budgetReached = true
                result.skippedDex++
            } catch (_: IOException) {
                result.skippedDex++
            } catch (_: RuntimeException) {
                result.skippedDex++
            }
        }
    }
    return result
}

internal fun ApkReport.methodDiff(base: ApkReport, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val old = requireNotNull(base.methods)
    val new = requireNotNull(methods)
    val page = ApkPage(request)
    if (request.instructionDiff) {
        val key = MethodKey(request.className!!, request.memberName!!, request.descriptor!!)
        val left = old.methods[key]
        val right = new.methods[key]
        val available = left != null && right != null
        val aligned = available && compareInstructions(left!!.lines!!, right!!.lines!!, page, checkpoint)
        return buildJsonObject {
            put("sha256", sha256)
            put("baseSha256", base.sha256)
            put("section", request.section)
            methodFields(key)
            put("baseDex", left?.dex)
            put("dex", right?.dex)
            put("available", available)
            put("uncertain", !old.complete || !new.complete)
            put("aligned", aligned)
            put("items", page.items)
            put("nextOffset", page.nextOffset)
            put("complete", old.complete && new.complete && available && aligned && page.nextOffset == null)
        }
    }
    val counts = linkedMapOf("added" to 0, "removed" to 0, "modified" to 0, "uncertain" to 0)
    val keys = (old.methods.keys + new.methods.keys).sortedWith(compareBy(MethodKey::owner, MethodKey::name, MethodKey::descriptor))
    for (key in keys) {
        checkpoint()
        val left = old.methods[key]
        val right = new.methods[key]
        val change = when {
            left == null && !old.complete || right == null && !new.complete -> "uncertain"
            left == null -> "added"
            right == null -> "removed"
            !left.digest.contentEquals(right.digest) -> "modified"
            else -> continue
        }
        counts[change] = counts.getValue(change) + 1
        if (request.section != "changes" && request.section != change || page.nextOffset != null) continue
        page.add { buildJsonObject {
            put("change", change)
            put("className", key.owner)
            put("methodName", key.name)
            put("descriptor", key.descriptor)
            put("baseDex", left?.dex)
            put("baseMethodIndex", left?.index)
            put("dex", right?.dex)
            put("methodIndex", right?.index)
        } }
    }
    fun coverage(index: ApkMethodIndex) = buildJsonObject {
        put("methods", index.methods.size - index.ambiguous)
        put("ambiguous", index.ambiguous)
        put("skippedDex", index.skippedDex)
        put("budgetReached", index.budgetReached)
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("baseSha256", base.sha256)
        put("section", request.section)
        put("complete", old.complete && new.complete)
        put("before", coverage(old))
        put("after", coverage(new))
        for ((key, value) in counts) put(key, value)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
    }
}
