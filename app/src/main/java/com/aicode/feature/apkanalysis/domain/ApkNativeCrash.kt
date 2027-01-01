package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val pcFrame = Regex("""^(?:#\d{1,5}\s+)?pc\s+(?:0[xX])?([0-9a-fA-F]{1,16})\s+(\S+)""")
private val buildIdLabel = Regex("""\bBuild[ -]?Id\b""", RegexOption.IGNORE_CASE)
private val buildIdValue = Regex("""^\s*[:=]\s*([0-9a-fA-F]{2,256})(?=[)\s]|$)""")
private val abiLabel = Regex("""^ABI:\s*['"]?([a-zA-Z0-9_-]+)""")

private fun ElfHeader.matchesAbi(abi: String) = endian == "LE" && when (abi) {
    "arm64-v8a" -> bits == 64 && machine == "AArch64"
    "armeabi-v7a", "armeabi" -> bits == 32 && machine == "ARM"
    "x86" -> bits == 32 && machine == "x86"
    "x86_64" -> bits == 64 && machine == "x86_64"
    "riscv64" -> bits == 64 && machine == "RISC-V"
    else -> false
}

private fun String.traceAbi() = when (this) {
    "arm64", "arm64-v8a" -> "arm64-v8a"
    "arm", "armeabi", "armeabi-v7a" -> "armeabi-v7a"
    else -> this
}

private data class PcFrame(val index: Int, val pc: Long, val hasBuildId: Boolean)
private data class FunctionRange(val name: String, val start: Long, val size: Long)

private fun ApkStudy.framesFor(lib: ApkLibrary, buildId: String): List<PcFrame> {
    val frames = mutableListOf<PcFrame>()
    val path = lib.file.path
    val abi = lib.abi.traceAbi()
    var count = 0
    for (line in requireNotNull(request.stackTrace).lineSequence()) {
        checkpoint()
        val text = line.trim()
        val declared = abiLabel.find(text)?.groupValues?.get(1)
        if (declared != null && declared.traceAbi() != abi) {
            page.skip(path, "stack_abi_mismatch")
            return emptyList()
        }
        val match = pcFrame.find(text) ?: continue
        if (++count > 128) {
            page.skip(path, "frame_limit")
            return emptyList()
        }
        val (hex, location) = match.destructured
        val module = location.substringAfterLast('!').trimStart('/')
        if (module.substringAfterLast('/') != path.substringAfterLast('/')) continue
        val parent = module.substringBeforeLast('/', "")
        val dir = parent.substringAfterLast('/')
        if (parent.substringBeforeLast('/', "").substringAfterLast('/') == "lib" && dir.traceAbi() != abi) {
            page.skip(path, "frame_abi_mismatch")
            continue
        }
        val pc = hex.toLongOrNull(16)
        if (pc == null || lib.header?.bits == 32 && pc > 0xffff_ffffL) {
            page.skip(path, "pc_out_of_range")
            continue
        }
        val labels = buildIdLabel.findAll(text, match.range.last + 1).take(2).toList()
        if (labels.isNotEmpty()) {
            val suffix = text.substring(labels.first().range.last + 1)
            val id = buildIdValue.find(suffix)?.groupValues?.get(1)
            if (labels.size != 1 || !buildId.equals(id, ignoreCase = true)) {
                page.skip(path, "frame_build_id_mismatch")
                continue
            }
        }
        frames.add(PcFrame(count - 1, pc, labels.isNotEmpty()))
    }
    if (count == 0) throw InvalidDexPosition()
    if (frames.isEmpty()) page.skip(path, "no_matching_frames")
    return frames
}

private fun ElfTables.functionRanges(
    data: ByteBuffer, header: ElfHeader, pcs: List<Long>,
): Map<Long, Map<FunctionRange, String>> {
    val wide = header.bits == 64
    val found = pcs.associateWith { linkedMapOf<FunctionRange, String>() }
    var remaining = 4096
    var nameChars = 512_000
    fun word(at: Int) = if (wide) data.getLong(at) else data.getInt(at).toLong() and 0xffff_ffffL
    for (table in listOf(2, 11)) {
        records(table, if (wide) 24 else 16) { at, pool ->
            val info = data.get(at + if (wide) 4 else 12).toInt()
            val section = data.getShort(at + if (wide) 6 else 14).toInt() and 0xffff
            if (info and 15 != 2 || section == 0 || section >= 0xff00) return@records true
            if (section >= header.sectionHeaders) throw InvalidApk()
            val value = word(at + if (wide) 8 else 4)
            val start = if (header.machine == "ARM") value and -2L else value
            val size = word(at + if (wide) 16 else 8)
            val ceiling = if (wide) Long.MAX_VALUE else 0x1_0000_0000L
            if (start < 0 || size < 0 || size > ceiling - start) throw InvalidApk()
            if (size == 0L) return@records true
            val search = pcs.binarySearch(start)
            var i = if (search >= 0) search else search.inv()
            if (i == pcs.size || pcs[i] - start >= size) return@records true
            val name = text(pool, data.getInt(at).toLong() and 0xffff_ffffL)
            if (name.isEmpty() || name.any(Char::isISOControl)) return@records true
            nameChars -= name.length
            if (nameChars < 0) throw ApkLimitExceeded()
            val range = FunctionRange(name, start, size)
            while (i < pcs.size && pcs[i] - start < size) {
                if (--remaining < 0) throw ApkLimitExceeded()
                found.getValue(pcs[i++]).getOrPut(range) { if (table == 2) ".symtab" else ".dynsym" }
            }
            true
        }
    }
    return found
}

internal fun ApkStudy.nativeCrash() {
    val lib = archive.libraries.singleOrNull { it.file.path == request.entry } ?: throw ApkEntryMissing()
    val entry = lib.file.path
    val header = lib.header ?: return page.skip(entry, "header_unavailable")
    if (lib.file.bytes > DEX_BATCH_BYTES) return page.skip(entry, "library_size_limit")
    if (!header.matchesAbi(lib.abi)) return page.skip(entry, "library_abi_mismatch")
    val symbols = extras.getValue(requireNotNull(request.symbolsPath))
    if (symbols.length() < 52) return page.skip(entry, "invalid_symbols_elf")
    val data = symbols.inputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.channel.size()) }
    val prefix = ByteArray(minOf(data.limit(), 64)).also { data.duplicate().get(it) }
    val symbolHeader = parseElfHeader(prefix, data.limit().toLong()) ?: return page.skip(entry, "invalid_symbols_elf")
    if (!symbolHeader.matchesAbi(lib.abi)) return page.skip(entry, "symbols_abi_mismatch")
    try {
        val buildId = ZipFile(file).use { zip ->
            val bytes = zip.entryBuffer(lib.file, requireNotNull(file.parentFile), checkpoint)
            ElfTables(bytes, header, checkpoint).metadata().buildId
        } ?: return page.skip(entry, "missing_library_build_id")
        val tables = ElfTables(data, symbolHeader, checkpoint)
        val metadata = tables.metadata()
        val symbolId = metadata.buildId ?: return page.skip(entry, "missing_symbols_build_id")
        if (symbolId != buildId) return page.skip(entry, "symbols_build_id_mismatch")
        val frames = framesFor(lib, buildId)
        if (frames.isEmpty()) return
        val pcs = frames.map { it.pc }.distinct().sorted()
        val ranges = tables.functionRanges(data.order(ByteOrder.LITTLE_ENDIAN), symbolHeader, pcs)
        val debug = if (metadata.hasDebugInfo) tables.dwarfLines(symbolHeader.bits / 8, pcs, checkpoint)
            else DwarfLines("missing_line_table")
        if (debug.status != null && debug.status != "missing_line_table") page.skip(entry, debug.status)
        for (frame in frames) {
            val candidates = ranges.getValue(frame.pc)
            val lines = debug.locations[frame.pc].orEmpty()
            val location = lines.singleOrNull()
            val lineStatus = debug.status ?: when (lines.size) {
                0 -> "line_not_found"
                1 -> "matched"
                else -> "multiple_lines"
            }
            if (candidates.isEmpty()) page.skip(entry, "no_function_range")
            if (candidates.size > 1 || lines.size > 1) page.ambiguous = true
            val rows: Collection<FunctionRange?> = if (candidates.isEmpty()) listOf(null) else candidates.keys
            for (range in rows) {
                checkpoint()
                page.add {
                    put("frame", frame.index)
                    put("entry", entry)
                    put("abi", lib.abi)
                    put("buildId", buildId)
                    put("frameBuildIdVerified", frame.hasBuildId)
                    put("pc", "0x${frame.pc.toString(16)}")
                    put("candidates", candidates.size)
                    put("symbol", range?.name)
                    put("symbolStart", range?.let { "0x${it.start.toString(16)}" })
                    put("symbolOffset", range?.let { frame.pc - it.start })
                    put("symbolSize", range?.size)
                    put("table", range?.let { candidates[it] })
                    put("lineStatus", lineStatus)
                    put("lineCandidates", lines.size)
                    put("sourceFile", location?.sourceFile)
                    put("line", location?.line)
                    if (lines.size > 1) put("lines", JsonArray(lines.map { candidate -> buildJsonObject {
                        put("sourceFile", candidate.sourceFile)
                        put("line", candidate.line)
                    } }))
                }
            }
        }
    } catch (_: InvalidApk) {
        page.skip(entry, "malformed_elf")
    } catch (_: ApkLimitExceeded) {
        page.skip(entry, "elf_limit")
    }
}
