package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.Adaptors.MethodDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.dexbacked.DexBackedClassDef
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethod
import jadx.api.JadxArgs
import jadx.api.JadxDecompiler
import jadx.api.impl.AnnotatedCodeWriter
import jadx.api.plugins.JadxPlugin
import jadx.api.plugins.input.ICodeLoader
import jadx.api.plugins.input.data.IClassData
import jadx.api.plugins.loader.JadxPluginLoader
import jadx.core.plugins.files.IJadxFilesGetter
import jadx.plugins.input.dex.DexInputPlugin
import java.io.Closeable
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.function.Consumer
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_SOURCE_CHARS = 512 * 1024
internal const val MAX_CODE_DEX_CLASSES = 30_000
internal const val MAX_CODE_METHODS = 4096
internal const val MAX_CODE_UNITS = 131_072
internal const val MAX_CODE_METHOD_UNITS = 32_768

private data class Listing(
    val text: String, val incomplete: Boolean, val warnings: Int = 0, val context: JsonObject? = null,
)

internal class CodeTarget(
    val path: String, val bytes: ByteArray, val index: Int, val cls: DexBackedClassDef,
    val selected: DexBackedMethod?, val methods: Int, val units: Int,
)

internal fun String.dexDescriptor() = "L${replace('.', '/')};"

internal fun DexBackedDexFile.classTypeAt(index: Int): String? {
    val type = buffer.readSmallUint(classSection.getOffset(index))
    val string = buffer.readSmallUint(typeSection.getOffset(type))
    val reader = dataBuffer.readerAt(buffer.readSmallUint(stringSection.getOffset(string)))
    val length = reader.readSmallUleb128()
    return if (length in 3..514) reader.readString(length) else null
}

internal fun DexBackedClassDef.declaredMethods(): Sequence<DexBackedMethod> = sequence {
    yieldAll(getDirectMethods(false))
    yieldAll(getVirtualMethods(false))
}

internal fun <T> ApkReport.withCodeTarget(
    file: File, request: ApkQuery, checkpoint: () -> Unit,
    read: (CodeTarget) -> T,
): T {
    val path = requireNotNull(request.dex)
    val type = requireNotNull(request.className).dexDescriptor()
    val entry = archive.dex.singleOrNull { it.file.path == path } ?: throw ApkEntryMissing()
    if ((entry.header ?: throw InvalidApk()).classes > MAX_CODE_DEX_CLASSES) throw ApkLimitExceeded()
    val bytes = ZipFile(file).use { it.readAnalysisDex(entry, checkpoint) }
    return try {
        val dex = DexBackedDexFile(null, bytes)
        val smali = request.tool == ApkTool.SMALI
        var index = -1
        for (i in dex.classSection.indices) {
            if (i % 128 == 0) checkpoint()
            if (dex.classTypeAt(i) != type) continue
            if (index != -1) throw InvalidApk()
            index = i
            if (smali) break
        }
        if (index == -1) throw ApkEntryMissing()
        val cls = dex.classSection[index]
        var units = 0
        var count = 0
        var selected: DexBackedMethod? = null
        val methods = if (smali || request.section == "related") cls.methods.asSequence() else cls.declaredMethods()
        for (method in methods) {
            checkpoint()
            if (++count > MAX_CODE_METHODS) throw ApkLimitExceeded()
            if (request.methodIndex != null) {
                if (request.methodIndex == method.methodIndex) {
                    if (!smali && selected != null) throw InvalidApk()
                    selected = method
                } else if (smali) continue
            }
            val size = method.implementation?.instructionsSize ?: 0
            if (size < 0) throw InvalidApk()
            if (size > MAX_CODE_METHOD_UNITS || size > MAX_CODE_UNITS - units) throw ApkLimitExceeded()
            units += size
        }
        if (request.methodIndex != null && selected == null) throw ApkEntryMissing()
        read(CodeTarget(path, bytes, index, cls, selected, count, units))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        throw ApkDecodeFailed()
    } catch (_: StackOverflowError) {
        throw ApkDecodeFailed()
    } catch (_: LinkageError) {
        throw ApkDecodeFailed()
    }
}

private fun Listing.checked(checkpoint: () -> Unit): Listing {
    checkpoint()
    if (text.isBlank()) throw ApkDecodeFailed()
    if (text.length > MAX_SOURCE_CHARS) throw ApkLimitExceeded()
    return this
}

internal fun ApkReport.codeView(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val path = requireNotNull(request.dex)
    val listing = withCodeTarget(file, request, checkpoint) { target ->
        if (request.tool == ApkTool.DECOMPILE) {
            val key = target.selected?.codeKey(requireNotNull(request.className))
            decompile(file, target, key, checkpoint)
        } else smali(target.cls, target.selected, checkpoint).checked(checkpoint)
    }
    val page = ApkPage(request)
    for ((index, line) in listing.text.lineSequence().withIndex()) {
        if (index % 256 == 0) checkpoint()
        if (!page.add { buildJsonObject {
            put("line", index + 1)
            val end = if (line.length > 4096 && line[4095].isHighSurrogate()) 4095 else 4096
            put("text", line.take(end))
            if (line.length > end) put("truncated", true)
        } }) break
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("dex", path)
        put("className", request.className)
        put("methodIndex", request.methodIndex)
        put("language", request.section)
        put("engine", if (request.tool == ApkTool.DECOMPILE) "jadx" else "baksmali")
        put("incomplete", listing.incomplete)
        put("warnings", listing.warnings)
        listing.context?.let { put("jadxContext", it) }
        put("items", page.items)
        put("nextOffset", page.nextOffset)
    }
}

internal fun ApkReport.pairedCode(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val path = requireNotNull(request.dex)
    val owner = requireNotNull(request.className)
    val (key, javaView, smaliView) = withCodeTarget(file, request, checkpoint) { target ->
        val method = target.selected ?: throw ApkEntryMissing()
        val identity = method.codeKey(owner)
        val java = decompile(file, target, identity, checkpoint)
        Triple(identity, java, smali(target.cls, method, checkpoint).checked(checkpoint))
    }
    val page = ApkPage(request)
    val listings = listOf("java" to javaView, "smali" to smaliView)
    val starts = IntArray(listings.size)
    blocks@ while (listings.indices.any { starts[it] < listings[it].second.text.length }) {
        for ((i, entry) in listings.withIndex()) {
            checkpoint()
            val (language, listing) = entry
            val text = listing.text
            val start = starts[i]
            if (start >= text.length) continue
            var end = minOf(start + 2048, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            if (!page.add { buildJsonObject {
                put("language", language)
                put("engine", if (language == "java") "jadx" else "baksmali")
                put("memberName", key.name)
                put("descriptor", key.descriptor)
                put("startChar", start)
                put("text", text.substring(start, end))
                put("incomplete", listing.incomplete)
            } }) break@blocks
            starts[i] = end
        }
    }
    return buildJsonObject {
        put("sha256", sha256)
        put("section", request.section)
        put("dex", path)
        put("className", owner)
        put("methodIndex", request.methodIndex)
        put("alignment", "method_only")
        put("offset", request.offset)
        put("items", page.items)
        put("nextOffset", page.nextOffset)
        put("incomplete", javaView.incomplete || smaliView.incomplete)
        put("warnings", javaView.warnings + smaliView.warnings)
        put("jadxContext", requireNotNull(javaView.context))
        put("complete", page.nextOffset == null && !javaView.incomplete && !smaliView.incomplete)
    }
}

private fun ApkReport.decompile(
    file: File, target: CodeTarget, selected: MethodKey?, checkpoint: () -> Unit,
): Listing {
    val context = JadxContext(target, checkpoint)
    val listing = context.load(file, archive) { parts, check ->
        renderJava(file, target, parts, selected, check).checked(checkpoint)
    }
    return listing.copy(incomplete = listing.incomplete || context.degraded, context = context.status())
}

private fun renderJava(
    file: File, target: CodeTarget, parts: Collection<JadxPart>, selected: MethodKey?, checkpoint: () -> Unit,
): Listing {
    checkpoint()
    val args = JadxArgs().apply {
        setThreadsCount(1)
        if (selected != null) setCodeWriterProvider(::AnnotatedCodeWriter)
        setSkipResources(true)
        setSkipFilesSave(true)
        setMoveInnerClasses(false)
        setInlineAnonymousClasses(false)
        setAllowInlineKotlinLambda(false)
        setInlineMethods(false)
        setPluginLoader(object : JadxPluginLoader {
            override fun load() = emptyList<JadxPlugin>()
            override fun close() = Unit
        })
    }
    // JADX deletes the entire temp directory on close. Give it only this invocation's private directory.
    val temp = Files.createTempDirectory(file.toPath().parent, "apk-jadx-")
    Closeable { Files.deleteIfExists(temp) }.use {
        args.setFilesGetter(object : IJadxFilesGetter {
            override fun getTempDir() = temp
            override fun getCacheDir() = temp
            override fun getConfigDir() = temp
        })
        JadxDecompiler(args).use { jadx ->
            val dex = DexInputPlugin()
            for (part in parts) {
                checkpoint()
                val input = dex.loadDex(part.bytes, part.path)
                jadx.addCustomCodeLoader(object : ICodeLoader by input {
                    override fun visitClasses(consumer: Consumer<IClassData>) {
                        var index = 0
                        var accepted = 0
                        input.visitClasses { item ->
                            if (index % 128 == 0) checkpoint()
                            val expected = part.classes[index++]
                            if (expected != null) {
                                checkpoint()
                                if (item.type != expected || item.inputFileName != part.path) throw ApkDecodeFailed()
                                consumer.accept(item)
                                accepted++
                            }
                        }
                        if (accepted != part.classes.size) throw ApkDecodeFailed()
                    }
                })
            }
            jadx.load()
            checkpoint()
            val loaded = jadx.root.classes.associate { it.rawName.dexDescriptor() to it.inputFileName }
            for (part in parts) if (part.classes.values.any { loaded[it] != part.path }) throw ApkDecodeFailed()
            val type = target.cls.type
            val cls = jadx.classes.singleOrNull {
                it.rawName.dexDescriptor() == type && it.classNode.inputFileName == target.path
            } ?: throw ApkDecodeFailed()
            val source = cls.code
            if (source.length > MAX_SOURCE_CHARS) throw ApkLimitExceeded()
            val java = if (selected == null) source else {
                val id = selected.name + selected.descriptor
                val method = cls.methods.singleOrNull { it.methodNode.methodInfo.shortId == id } ?: throw ApkDecodeFailed()
                if (method.declaringClass != cls || method.defPos <= 0) throw ApkDecodeFailed()
                method.codeStr ?: throw ApkDecodeFailed()
            }
            return Listing(java, jadx.errorsCount > 0 || java.contains("Method not decompiled:"), jadx.warnsCount)
        }
    }
}

private fun smali(cls: DexBackedClassDef, selected: DexBackedMethod?, checkpoint: () -> Unit): Listing {
    val definition = ClassDefinition(BaksmaliOptions().apply { accessorComments = false }, cls)
    val text = StringBuilder()
    val output = object : Writer() {
        override fun write(chars: CharArray, off: Int, len: Int) {
            checkpoint()
            if (len > MAX_SOURCE_CHARS - text.length) throw ApkLimitExceeded()
            text.append(chars, off, len)
        }
        override fun flush() = Unit
        override fun close() = Unit
    }
    BaksmaliWriter(output).use { writer ->
        val code = selected?.implementation
        when {
            selected == null -> definition.writeTo(writer)
            code == null -> MethodDefinition.writeEmptyMethodTo(writer, selected, definition)
            else -> MethodDefinition(definition, selected, code).writeTo(writer)
        }
    }
    return Listing(text.toString(), definition.hadValidationErrors())
}
