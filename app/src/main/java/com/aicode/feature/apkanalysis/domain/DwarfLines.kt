package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

internal data class DwarfLine(val sourceFile: String, val line: Int)
internal class DwarfLines(val status: String?, val locations: Map<Long, List<DwarfLine>> = emptyMap())

private class UnsupportedDwarf(val reason: String) : Exception()

internal fun ElfTables.dwarfLines(addressSize: Int, pcs: List<Long>, checkpoint: () -> Unit): DwarfLines {
    return try {
        val ids = mutableMapOf<String, Int>()
        sections { id, name, _ ->
            when (name) {
                ".debug_line", ".debug_line_str", ".debug_str", ".zdebug_line", ".zdebug_line_str", ".zdebug_str" ->
                    if (ids.put(name, id) != null) throw InvalidApk()
            }
        }
        val views = mutableMapOf<String, ByteBuffer>()
        fun view(name: String): ByteBuffer = views.getOrPut(name) {
            if (".z${name.drop(1)}" in ids) throw UnsupportedDwarf("compressed_line_table")
            val id = ids[name] ?: throw InvalidApk()
            uncompressedDebugSection(id) ?: throw UnsupportedDwarf("compressed_line_table")
        }
        if (".debug_line" !in ids && ".zdebug_line" !in ids) return DwarfLines("missing_line_table")
        val reader = DwarfLineReader(addressSize, pcs, checkpoint, ::view)
        DwarfLines(null, reader.read(view(".debug_line")))
    } catch (error: UnsupportedDwarf) {
        DwarfLines(error.reason)
    } catch (_: InvalidApk) {
        DwarfLines("invalid_line_table")
    } catch (_: ApkLimitExceeded) {
        DwarfLines("line_table_limit")
    }
}

private class LineCursor(private val bytes: ByteBuffer, private var pos: Int = 0, private val end: Int = bytes.limit()) {
    fun hasData() = pos < end

    private fun take(size: Long): Int {
        if (size < 0 || size > end - pos) throw InvalidApk()
        val start = pos
        pos += size.toInt()
        return start
    }

    fun block(size: Long): LineCursor {
        val start = take(size)
        return LineCursor(bytes, start, pos)
    }

    fun u8() = bytes.get(take(1)).toInt() and 255
    fun u16() = bytes.getShort(take(2)).toInt() and 0xffff
    fun u32() = bytes.getInt(take(4)).toLong() and 0xffff_ffffL
    fun word(width: Int) = if (width == 4) u32() else bytes.getLong(take(8)).also { if (it < 0) throw InvalidApk() }

    fun uleb(): Long {
        var value = 0L
        for (shift in 0..56 step 7) {
            val byte = u8()
            value = value or ((byte and 127).toLong() shl shift)
            if (byte < 128) return value
        }
        throw InvalidApk()
    }

    fun lineDelta(): Long {
        var value = 0L
        for (shift in 0..28 step 7) {
            val byte = u8()
            value = value or ((byte and 127).toLong() shl shift)
            if (byte < 128) {
                if (byte and 64 != 0) value = value or (-1L shl (shift + 7))
                if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) throw InvalidApk()
                return value
            }
        }
        throw InvalidApk()
    }

    fun stringBytes(limit: Int): ByteArray {
        val start = pos
        while (u8() != 0) if (pos - start > limit) throw ApkLimitExceeded()
        val copy = bytes.duplicate()
        copy.position(start)
        return ByteArray(pos - start - 1).also { copy.get(it) }
    }
}

private val standardOperands = intArrayOf(0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1)

private class DwarfLineReader(
    private val addressSize: Int, private val pcs: List<Long>, private val checkpoint: () -> Unit,
    private val section: (String) -> ByteBuffer,
) {
    private val hits = mutableMapOf<Long, MutableList<DwarfLine>>()
    private var entries = 100_000
    private var instructions = 2_000_000
    private var stringBytes = 4_000_000

    fun read(bytes: ByteBuffer): Map<Long, List<DwarfLine>> {
        if (bytes.limit() > (16 shl 20)) throw ApkLimitExceeded()
        val table = LineCursor(bytes)
        var units = 0
        while (table.hasData()) {
            checkpoint()
            if (++units > 16_384) throw ApkLimitExceeded()
            val size = table.u32()
            val wide = size == 0xffff_ffffL
            if (!wide && size >= 0xffff_fff0L) throw InvalidApk()
            val unit = table.block(if (wide) table.word(8) else size)
            readUnit(unit, if (wide) 8 else 4)
        }
        return hits
    }

    private fun entry() {
        if (--entries < 0) throw ApkLimitExceeded()
        if (entries % 64 == 0) checkpoint()
    }

    private fun text(cursor: LineCursor): String {
        val bytes = cursor.stringBytes(minOf(4096, stringBytes))
        stringBytes -= bytes.size
        val value = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw InvalidApk()
        }
        if (value.any(Char::isISOControl)) throw InvalidApk()
        return value
    }

    private fun basename(path: String): String {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        if (name.isBlank() || name == "." || name == ".." || ':' in name) throw InvalidApk()
        if (name.length > 255) throw ApkLimitExceeded()
        return name
    }

    private fun legacyFile(input: LineCursor, name: String, directories: Int): String {
        entry()
        if (input.uleb() > directories) throw InvalidApk()
        input.uleb()
        input.uleb()
        return basename(name)
    }

    private fun path(input: LineCursor, form: Long, offsetSize: Int): String {
        if (form == 0x08L) return text(input)
        val pool = when (form) {
            0x0eL -> section(".debug_str")
            0x1fL -> section(".debug_line_str")
            else -> throw UnsupportedDwarf("unsupported_line_form")
        }
        val at = input.word(offsetSize)
        if (at >= pool.limit()) throw InvalidApk()
        return text(LineCursor(pool, at.toInt()))
    }

    private fun versionFiveEntries(input: LineCursor, offsetSize: Int, directories: Int?, files: MutableList<String>): Int {
        val columns = input.u8()
        if (columns > 8) throw ApkLimitExceeded()
        val forms = linkedMapOf<Long, Long>()
        repeat(columns) { if (forms.put(input.uleb(), input.uleb()) != null) throw InvalidApk() }
        val count = input.uleb()
        if (count > entries) throw ApkLimitExceeded()
        if (count > 0 && 1L !in forms) throw InvalidApk()
        repeat(count.toInt()) {
            entry()
            for ((kind, form) in forms) when (kind) {
                1L -> {
                    val name = path(input, form, offsetSize)
                    if (directories != null) files.add(basename(name))
                }
                2L, 3L, 4L -> {
                    val value = when (form) {
                        0x0bL -> input.u8().toLong()
                        0x05L -> input.u16().toLong()
                        0x06L -> input.u32()
                        0x07L -> input.word(8)
                        0x0fL -> input.uleb()
                        else -> throw UnsupportedDwarf("unsupported_line_form")
                    }
                    if (kind == 2L && (directories == null || value >= directories)) throw InvalidApk()
                }
                5L -> if (form == 0x1eL) input.block(16) else throw UnsupportedDwarf("unsupported_line_form")
                else -> throw UnsupportedDwarf("unsupported_line_form")
            }
        }
        return count.toInt()
    }

    private fun readUnit(program: LineCursor, offsetSize: Int) {
        val version = program.u16()
        if (version !in 2..5) throw UnsupportedDwarf("unsupported_line_version")
        if (version == 5) {
            if (program.u8() != addressSize) throw InvalidApk()
            if (program.u8() != 0) throw UnsupportedDwarf("unsupported_line_segment")
        }
        val header = program.block(program.word(offsetSize))
        val minimum = header.u8()
        val maxOps = if (version >= 4) header.u8() else 1
        if (minimum == 0 || maxOps == 0 || header.u8() > 1) throw InvalidApk()
        if (maxOps != 1) throw UnsupportedDwarf("unsupported_line_vliw")
        val lineBase = header.u8().toByte().toInt()
        val lineRange = header.u8()
        val opcodeBase = header.u8()
        if (lineRange == 0 || opcodeBase < (if (version == 2) 10 else 13)) throw InvalidApk()
        repeat(opcodeBase - 1) { index ->
            val length = header.u8()
            if (index < standardOperands.size && length != standardOperands[index]) throw InvalidApk()
        }
        val files = mutableListOf<String>()
        var directories = 0
        if (version == 5) {
            directories = versionFiveEntries(header, offsetSize, null, files)
            versionFiveEntries(header, offsetSize, directories, files)
        } else {
            while (text(header).isNotEmpty()) {
                entry()
                directories++
            }
            while (true) {
                val name = text(header)
                if (name.isEmpty()) break
                files.add(legacyFile(header, name, directories))
            }
        }
        if (header.hasData()) throw InvalidApk()

        val ceiling = if (addressSize == 4) 0xffff_ffffL else Long.MAX_VALUE
        val fileBase = if (version == 5) 0 else 1
        var address = 0L
        var line = 1L
        var file = 1 - fileBase
        var previous = -1L
        var previousLine = 0
        var previousFile = 0
        var ended = true
        fun advance(count: Long, scale: Int) {
            if (count > (ceiling - address) / scale) throw InvalidApk()
            address += count * scale
        }
        fun changeLine(delta: Long) {
            line += delta
            if (line !in 0L..Int.MAX_VALUE.toLong()) throw InvalidApk()
        }
        fun emit(end: Boolean) {
            if (previous >= 0 && previous < address && previousLine > 0) {
                record(previous, address, files[previousFile], previousLine)
            }
            if (end) {
                address = 0
                line = 1
                file = 1 - fileBase
                previous = -1
                ended = true
            } else {
                if (file !in files.indices) throw InvalidApk()
                previous = address
                previousLine = line.toInt()
                previousFile = file
            }
        }
        while (program.hasData()) {
            if (--instructions < 0) throw ApkLimitExceeded()
            if (instructions % 256 == 0) checkpoint()
            ended = false
            when (val op = program.u8()) {
                0 -> {
                    val ext = program.block(program.uleb())
                    when (ext.u8()) {
                        1 -> emit(true)
                        2 -> {
                            val next = ext.word(addressSize)
                            if (next < address) throw InvalidApk()
                            address = next
                        }
                        3 -> {
                            if (version == 5) throw UnsupportedDwarf("unsupported_line_opcode")
                            files.add(legacyFile(ext, text(ext), directories))
                        }
                        4 -> ext.uleb()
                        else -> throw UnsupportedDwarf("unsupported_line_opcode")
                    }
                    if (ext.hasData()) throw InvalidApk()
                }
                in opcodeBase..255 -> {
                    val adjusted = op - opcodeBase
                    advance((adjusted / lineRange).toLong(), minimum)
                    changeLine((lineBase + adjusted % lineRange).toLong())
                    emit(false)
                }
                1 -> emit(false)
                2 -> advance(program.uleb(), minimum)
                3 -> changeLine(program.lineDelta())
                4 -> {
                    val index = program.uleb() - fileBase
                    if (index < 0 || index >= files.size) throw InvalidApk()
                    file = index.toInt()
                }
                5, 12 -> program.uleb()
                6, 7, 10, 11 -> Unit
                8 -> advance(((255 - opcodeBase) / lineRange).toLong(), minimum)
                9 -> advance(program.u16().toLong(), 1)
                else -> throw UnsupportedDwarf("unsupported_line_opcode")
            }
        }
        if (!ended) throw InvalidApk()
    }

    private fun record(start: Long, end: Long, name: String, line: Int) {
        if (end <= pcs.first() || start > pcs.last()) return
        val index = pcs.binarySearch(start)
        var i = if (index < 0) index.inv() else index
        while (i < pcs.size && pcs[i] < end) {
            val lines = hits.getOrPut(pcs[i++]) { mutableListOf() }
            if (lines.size >= 8) throw ApkLimitExceeded()
            lines.add(DwarfLine(name, line))
        }
    }
}
