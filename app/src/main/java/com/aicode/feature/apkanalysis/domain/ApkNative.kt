package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.put

private data class NativeDeclaration(val dex: String, val id: Int, val method: MethodKey)

internal fun String.isJniExportName() = startsWith("Java_") || this == "JNI_OnLoad" || this == "JNI_OnUnload"

internal data class NativeMetadata(val buildId: String?, val hasSymbolTable: Boolean, val hasDebugInfo: Boolean)

internal fun ElfTables.metadata(): NativeMetadata {
    var id: String? = null
    var hasSymbols = false
    var hasDebugInfo = false
    sections { _, name, item ->
        if (item.type == 7 && id == null) id = buildId(item.offset, item.size)
        if (item.type == 2) hasSymbols = true
        if (name.startsWith(".debug_") || name.startsWith(".zdebug_")) hasDebugInfo = true
    }
    if (id == null) segments { _, type, start, size, _ ->
        if (type == 4L && id == null) id = buildId(start, size)
    }
    return NativeMetadata(id, hasSymbols, hasDebugInfo)
}

private fun jniName(value: String): String = buildString {
    for (c in value) when (c) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9' -> append(c)
        '.', '/' -> append('_')
        '_' -> append("_1")
        ';' -> append("_2")
        '[' -> append("_3")
        else -> append("_0").append(c.code.toString(16).padStart(4, '0'))
    }
}

private fun AnalysisPage.declarations(parts: List<DexAnalysisIndex>): Map<String, List<NativeDeclaration>> {
    val result = mutableMapOf<String, MutableList<NativeDeclaration>>()
    var remaining = 1_000_000
    for (part in parts) {
        if (!part.membersComplete) skip(part.dex, "partial_members")
        part.methods(nativeOnly = true) { id, method, _ ->
            if (remaining <= 0) return@methods
            val short = "Java_${jniName(method.owner)}_${jniName(method.name)}"
            val long = short + "__" + jniName(method.descriptor.substringAfter('(').substringBefore(')'))
            remaining -= short.length + long.length + 32
            if (remaining <= 0) {
                skip(part.dex, "jni_limit")
                return@methods
            }
            val declaration = NativeDeclaration(part.dex, id, method)
            result.getOrPut(short) { mutableListOf() }.add(declaration)
            result.getOrPut(long) { mutableListOf() }.add(declaration)
        }
    }
    return result
}

internal fun AnalysisPage.nativeLibraries(
    file: File, archive: ApkArchive, checkpoint: () -> Unit, index: () -> List<DexAnalysisIndex>,
) {
    fun String.hit() = contains(request.query, ignoreCase = true)
    if (request.section == "libraries") {
        for (lib in archive.libraries) {
            checkpoint()
            if (!lib.file.path.hit() && lib.header?.machine?.hit() != true) continue
            if (lib.header == null) skip(lib.file.path, "header_unavailable")
            add {
                put("entry", lib.file.path)
                put("abi", lib.abi)
                put("bytes", lib.file.bytes)
                put("bits", lib.header?.bits)
                put("machine", lib.header?.machine)
                put("endian", lib.header?.endian)
                put("segments", lib.header?.programHeaders)
                put("sections", lib.header?.sectionHeaders)
            }
        }
        return
    }
    val lib = archive.libraries.singleOrNull { it.file.path == request.entry } ?: throw ApkEntryMissing()
    val path = lib.file.path
    val header = lib.header ?: return skip(path, "header_unavailable")
    if (lib.file.bytes > DEX_BATCH_BYTES) return skip(path, "library_size")
    val data = ZipFile(file).use { it.entryBuffer(lib.file, requireNotNull(file.parentFile), checkpoint) }
    val jni = request.section == "jni"
    val candidates = if (jni) declarations(index()) else emptyMap()
    try {
        val tables = ElfTables(data, header, checkpoint)
        when (request.section) {
            "metadata" -> {
                val soname = tables.soname()
                if (header.sectionHeaders == 0) skip(path, "no_section_table")
                val (buildId, hasSymbols, hasDebugInfo) = tables.metadata()
                if (path.hit() || buildId?.hit() == true || soname?.hit() == true) add {
                    put("entry", path)
                    put("buildId", buildId)
                    put("soname", soname)
                    put("hasSymbolTable", hasSymbols)
                    put("hasDebugInfo", hasDebugInfo)
                }
            }
            "versions" -> {
                if (header.sectionHeaders == 0) skip(path, "no_section_table")
                tables.versions { kind, library, version ->
                    if (version.hit() || library?.hit() == true) add {
                        put("kind", kind)
                        put("library", library)
                        put("version", version)
                    }
                }
            }
            "sections" -> {
                if (header.sectionHeaders == 0) skip(path, "no_section_table")
                tables.sections { id, name, item ->
                    if (name.hit()) add {
                        put("index", id)
                        put("name", name)
                        put("type", item.type)
                        put("offset", item.offset)
                        put("bytes", item.size)
                        put("fileBacked", item.type != 8)
                    }
                }
            }
            "segments" -> tables.segments { id, type, offset, size, memory ->
                val kind = when (type) {
                    1L -> "LOAD"
                    2L -> "DYNAMIC"
                    3L -> "INTERP"
                    4L -> "NOTE"
                    7L -> "TLS"
                    else -> "0x${type.toString(16)}"
                }
                if (kind.hit()) add {
                    put("index", id)
                    put("type", kind)
                    put("offset", offset)
                    put("fileBytes", size)
                    put("memoryBytes", memory)
                }
            }
            "dependencies" -> if (!tables.dependencies { name ->
                if (name.hit()) add { put("needed", name) }
            }) skip(path, "no_dynamic_section")
            else -> {
                var links = 0
                val debug = request.section == "symbols"
                val found = tables.symbols(debug) { symbol ->
                    if (!debug && symbol.imported != (request.section == "imports")) return@symbols
                    val name = symbol.name
                    if (jni && !name.isJniExportName()) return@symbols
                    val matches = candidates[name].orEmpty()
                    if (matches.isEmpty() && name.hit()) add {
                        put("symbol", name)
                        put("size", symbol.size)
                        put("type", symbol.type)
                        put("binding", symbol.binding)
                        if (debug) put("imported", symbol.imported)
                        if (jni) put("candidates", 0)
                    }
                    for (candidate in matches) {
                        if (++links > 40_000) throw ApkLimitExceeded()
                        if (name.hit() || candidate.method.owner.hit() || candidate.method.name.hit()) add {
                            put("symbol", name)
                            put("candidates", matches.size)
                            put("dex", candidate.dex)
                            put("methodIndex", candidate.id)
                            methodFields(candidate.method)
                        }
                    }
                }
                if (!found) skip(path, if (debug) "no_static_symbols" else "no_dynamic_symbols")
            }
        }
    } catch (_: InvalidApk) {
        skip(path, "malformed_elf")
    } catch (_: ApkLimitExceeded) {
        skip(path, "elf_limit")
    }
}
