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
private data class Listing(val text: String, val incomplete: Boolean, val warnings: Int = 0)

internal fun String.dexDescriptor() = "L${replace('.', '/')};"

internal fun <T> ApkReport.withCodeTarget(
    file: File, request: ApkQuery, checkpoint: () -> Unit,
    read: (ByteArray, DexBackedClassDef, DexBackedMethod?) -> T,
): T {
    val path = requireNotNull(request.dex)
    val type = requireNotNull(request.className).dexDescriptor()
    val entry = archive.dex.singleOrNull { it.file.path == path } ?: throw ApkEntryMissing()
    if ((entry.header ?: throw InvalidApk()).classes > 30_000) throw ApkLimitExceeded()
    val bytes = ZipFile(file).use { it.readAnalysisDex(entry, checkpoint) }
    return try {
        val classes = DexBackedDexFile(null, bytes).classes
        val context = request.section == "paired" || request.section == "related"
        val cls = if (context) classes.singleOrNull { checkpoint(); it.type == type }
        else classes.firstOrNull { checkpoint(); it.type == type }
        if (cls == null) throw ApkEntryMissing()
        var units = 0L
        var count = 0
        var selected: DexBackedMethod? = null
        for (method in cls.methods) {
            checkpoint()
            if (++count > 4096) throw ApkLimitExceeded()
            if (request.methodIndex != null) {
                if (request.methodIndex == method.methodIndex) {
                    if (context && selected != null) throw InvalidApk()
                    selected = method
                } else if (request.tool == ApkTool.SMALI) continue
            }
            val size = method.implementation?.instructionsSize ?: 0
            if (size < 0) throw InvalidApk()
            units += size
            if (size > 32_768 || units > 131_072) throw ApkLimitExceeded()
        }
        if (request.methodIndex != null && selected == null) throw ApkEntryMissing()
        read(bytes, cls, selected)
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
    val listing = withCodeTarget(file, request, checkpoint) { bytes, cls, selected ->
        if (request.tool == ApkTool.DECOMPILE) decompile(file, bytes, path, cls.type, selected, checkpoint)
        else smali(cls, selected, checkpoint)
    }.checked(checkpoint)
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
        put("items", page.items)
        put("nextOffset", page.nextOffset)
    }
}

internal fun ApkReport.pairedCode(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val path = requireNotNull(request.dex)
    val owner = requireNotNull(request.className)
    val (key, javaView, smaliView) = withCodeTarget(file, request, checkpoint) { bytes, cls, selected ->
        val method = selected ?: throw ApkEntryMissing()
        val identity = method.codeKey(owner)
        val java = decompile(file, bytes, path, cls.type, method, checkpoint).checked(checkpoint)
        Triple(identity, java, smali(cls, method, checkpoint).checked(checkpoint))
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
        put("complete", page.nextOffset == null && !javaView.incomplete && !smaliView.incomplete)
    }
}

private fun decompile(
    file: File, bytes: ByteArray, path: String, type: String, selected: DexBackedMethod?, checkpoint: () -> Unit,
): Listing {
    val args = JadxArgs().apply {
        setThreadsCount(1)
        if (selected != null) setCodeWriterProvider(::AnnotatedCodeWriter)
        setSkipResources(true)
        setSkipFilesSave(true)
        setMoveInnerClasses(false)
        setInlineAnonymousClasses(false)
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
            val input = DexInputPlugin().loadDex(bytes, path)
            // Filter before JADX builds its class graph, so unrelated classes stay outside the analysis.
            jadx.addCustomCodeLoader(object : ICodeLoader by input {
                override fun visitClasses(consumer: Consumer<IClassData>) {
                    input.visitClasses { item ->
                        checkpoint()
                        if (item.type == type) consumer.accept(item)
                    }
                }
            })
            jadx.load()
            checkpoint()
            val cls = jadx.classes.singleOrNull() ?: throw ApkDecodeFailed()
            val source = cls.code
            if (source.length > MAX_SOURCE_CHARS) throw ApkLimitExceeded()
            val java = if (selected == null) source else {
                val method = cls.searchMethodByShortId(selected.name + selected.descriptor()) ?: throw ApkDecodeFailed()
                if (method.defPos <= 0) throw ApkDecodeFailed()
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
