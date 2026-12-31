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

internal fun ApkReport.codeView(file: File, request: ApkQuery, checkpoint: () -> Unit): JsonObject {
    val path = requireNotNull(request.dex)
    val type = requireNotNull(request.className).dexDescriptor()
    val entry = archive.dex.singleOrNull { it.file.path == path } ?: throw ApkEntryMissing()
    if ((entry.header ?: throw InvalidApk()).classes > 30_000) throw ApkLimitExceeded()
    val bytes = ZipFile(file).use { it.readAnalysisDex(entry, checkpoint) }
    val listing = try {
        val cls = DexBackedDexFile(null, bytes).classes.firstOrNull { checkpoint(); it.type == type }
            ?: throw ApkEntryMissing()
        var units = 0L
        var count = 0
        var selected: DexBackedMethod? = null
        for (method in cls.methods) {
            checkpoint()
            if (++count > 4096) throw ApkLimitExceeded()
            if (request.methodIndex != null && request.methodIndex != method.methodIndex) continue
            if (request.methodIndex != null) selected = method
            val size = method.implementation?.instructionsSize ?: 0
            if (size < 0) throw InvalidApk()
            units += size
            if (size > 32_768 || units > 131_072) throw ApkLimitExceeded()
        }
        if (request.methodIndex != null && selected == null) throw ApkEntryMissing()
        if (request.tool == ApkTool.DECOMPILE) decompile(file, bytes, path, type, checkpoint)
        else smali(cls, selected, checkpoint)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        throw ApkDecodeFailed()
    } catch (_: StackOverflowError) {
        throw ApkDecodeFailed()
    } catch (_: LinkageError) {
        throw ApkDecodeFailed()
    }
    checkpoint()
    if (listing.text.isBlank()) throw ApkDecodeFailed()
    if (listing.text.length > MAX_SOURCE_CHARS) throw ApkLimitExceeded()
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

private fun decompile(file: File, bytes: ByteArray, path: String, type: String, checkpoint: () -> Unit): Listing {
    val args = JadxArgs().apply {
        setThreadsCount(1)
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
            val java = jadx.classes.singleOrNull()?.code ?: throw ApkDecodeFailed()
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
