package com.aicode.feature.apkanalysis.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class ElfSection(val nameOffset: Long, val type: Int, val offset: Int, val size: Long, val link: Int, val stride: Long)
internal data class ElfSymbol(val name: String, val imported: Boolean, val binding: Int, val type: Int, val size: Long)

internal class ElfTableBudget(private var records: Int, private var stringBytes: Int) {
    fun visit(count: Int) {
        records -= count
        if (records < 0) throw ApkLimitExceeded()
    }

    fun text(bytes: Int) {
        stringBytes -= bytes
        if (stringBytes < 0) throw ApkLimitExceeded()
    }
}

// File offsets come only from the validated ELF section/program tables, never from mapped virtual addresses.
internal class ElfTables(
    bytes: ByteBuffer, private val header: ElfHeader, private val checkpoint: () -> Unit,
    private val shared: ElfTableBudget?,
) {
    constructor(bytes: ByteBuffer, header: ElfHeader, checkpoint: () -> Unit) : this(bytes, header, checkpoint, null)

    private val wide = header.bits == 64
    private val data = bytes.duplicate().order(if (header.endian == "LE") ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
    private var nameBudget = 8_000_000
    private var entries = 200_000

    private fun u16(at: Int) = data.getShort(at).toInt() and 0xffff
    private fun u32(at: Int) = data.getInt(at).toLong() and 0xffff_ffffL
    private fun word(at: Int) = if (wide) data.getLong(at).also { if (it < 0) throw InvalidApk() } else u32(at)
    private fun offset(at: Int, size: Long): Int {
        val value = word(at)
        if (value > data.limit().toLong() || size > data.limit() - value) throw InvalidApk()
        return value.toInt()
    }

    private val sectionStart = offset(if (wide) 40 else 32, 0)
    private val sectionStride = u16(if (wide) 58 else 46)
    private val names = u16(if (wide) 62 else 50)
    private fun section(id: Int): ElfSection {
        if (id !in 0 until header.sectionHeaders) throw InvalidApk()
        val at = sectionStart + id * sectionStride
        val type = data.getInt(at + 4)
        val size = word(at + if (wide) 32 else 20)
        val start = offset(at + if (wide) 24 else 16, if (type == 8) 0 else size)
        return ElfSection(u32(at), type, start, size, data.getInt(at + if (wide) 40 else 24), word(at + if (wide) 56 else 36))
    }

    internal fun uncompressedDebugSection(id: Int): ByteBuffer? {
        val item = section(id)
        if (item.type != 1 || item.size == 0L) throw InvalidApk()
        val flagsAt = sectionStart + id * sectionStride + 8
        val flags = if (wide) data.getLong(flagsAt) else u32(flagsAt)
        if (flags and 0x800L != 0L) return null
        val end = item.offset + item.size.toInt()
        fun overlaps(start: Int, size: Long) = size > 0 && start < end && item.offset < start + size
        if (item.offset < (if (wide) 64 else 52) || overlaps(sectionStart, header.sectionHeaders.toLong() * sectionStride) ||
            overlaps(offset(if (wide) 32 else 28, 0), header.programHeaders.toLong() * u16(if (wide) 54 else 42))) throw InvalidApk()
        repeat(header.sectionHeaders) { index ->
            if (index % 128 == 0) checkpoint()
            if (index != id) {
                val other = section(index)
                if (other.type != 8 && overlaps(other.offset, other.size)) throw InvalidApk()
            }
        }
        val view = data.duplicate()
        view.position(item.offset)
        view.limit(end)
        return view.slice().order(data.order())
    }

    internal fun text(pool: ElfSection, index: Long): String {
        if (pool.type != 3 || index !in 0 until pool.size) throw InvalidApk()
        val start = pool.offset + index.toInt()
        val end = pool.offset + pool.size.toInt()
        var cursor = start
        while (cursor < end && data.get(cursor) != 0.toByte()) {
            if (cursor - start >= 4096 || --nameBudget < 0) throw ApkLimitExceeded()
            cursor++
        }
        if (cursor == end) throw InvalidApk()
        shared?.text(cursor - start)
        data.position(start)
        return String(ByteArray(cursor - start).also { data.get(it) }, Charsets.UTF_8)
    }

    fun sections(visit: (Int, String, ElfSection) -> Unit) {
        shared?.visit(header.sectionHeaders)
        val pool = if (names == 0) null else section(names)
        repeat(header.sectionHeaders) { id ->
            if (id % 128 == 0) checkpoint()
            val item = section(id)
            visit(id, pool?.let { text(it, item.nameOffset) }.orEmpty(), item)
        }
    }

    fun segments(visit: (Int, Long, Int, Long, Long) -> Unit) {
        shared?.visit(header.programHeaders)
        val start = offset(if (wide) 32 else 28, 0)
        val stride = u16(if (wide) 54 else 42)
        repeat(header.programHeaders) { id ->
            if (id % 128 == 0) checkpoint()
            val at = start + id * stride
            val size = word(at + if (wide) 32 else 16)
            val memorySize = word(at + if (wide) 40 else 20)
            val fileOffset = offset(at + if (wide) 8 else 4, size)
            visit(id, u32(at), fileOffset, size, memorySize)
        }
    }

    internal fun records(type: Int, stride: Int, visit: (Int, ElfSection) -> Boolean): Boolean {
        shared?.visit(header.sectionHeaders)
        var found = false
        repeat(header.sectionHeaders) { id ->
            if (id % 128 == 0) checkpoint()
            val section = section(id)
            if (section.type != type) return@repeat
            if (section.stride != stride.toLong() || section.size % stride != 0L) throw InvalidApk()
            val pool = section(section.link)
            if (pool.type != 3) throw InvalidApk()
            found = true
            val count = (section.size / stride).toInt()
            entries -= count
            if (entries < 0) throw ApkLimitExceeded()
            shared?.visit(count)
            for (i in 0 until count) {
                if (i % 256 == 0) checkpoint()
                if (!visit(section.offset + i * stride, pool)) break
            }
        }
        return found
    }

    fun dynamicNames(needed: ((String) -> Unit)?, soname: ((String) -> Unit)?) = records(6, if (wide) 16 else 8) { at, pool ->
        val tag = if (wide) data.getLong(at) else data.getInt(at).toLong()
        val visitor = when (tag) {
            1L -> needed
            14L -> soname
            else -> null
        }
        visitor?.invoke(text(pool, word(at + if (wide) 8 else 4)))
        tag != 0L
    }

    fun dependencies(visit: (String) -> Unit) = dynamicNames(visit, null)

    fun soname(): String? {
        var result: String? = null
        dynamicNames(null) { result = it }
        return result
    }

    fun buildId(offset: Int, length: Long): String? {
        var at = offset
        val end = offset + length.toInt()
        while (at <= end - 12) {
            if (--entries < 0) throw ApkLimitExceeded()
            shared?.visit(1)
            if (entries % 256 == 0) checkpoint()
            val name = u32(at)
            val size = u32(at + 4)
            val start = at + 12L + ((name + 3) and -4L)
            val next = start + ((size + 3) and -4L)
            if (next > end) throw InvalidApk()
            if (name == 4L && u32(at + 8) == 3L && data.get(at + 12) == 71.toByte() &&
                data.get(at + 13) == 78.toByte() && data.get(at + 14) == 85.toByte() && data.get(at + 15) == 0.toByte()) {
                if (size !in 1L..128L) throw ApkLimitExceeded()
                data.position(start.toInt())
                return ByteArray(size.toInt()).also { data.get(it) }.digestHex()
            }
            at = next.toInt()
        }
        return null
    }

    fun versions(visit: (String, String?, String) -> Unit) {
        sections { _, _, item ->
            val needed = item.type == 0x6ffffffe
            if (!needed && item.type != 0x6ffffffd) return@sections
            val pool = section(item.link)
            val end = item.offset + item.size.toInt()
            val headerSize = if (needed) 16 else 20
            val auxSize = if (needed) 16 else 8
            var at = item.offset
            while (at < end) {
                checkpoint()
                if (at > end - headerSize || u16(at) != 1) throw InvalidApk()
                val count = u16(at + if (needed) 2 else 6)
                val library = if (needed) text(pool, u32(at + 4)) else null
                val first = u32(at + headerSize - 8)
                val next = u32(at + headerSize - 4)
                if (next > end - at || next != 0L && next < headerSize || first < headerSize || first > end - at || count == 0) throw InvalidApk()
                // Linkers may place all auxiliary records after the last version header.
                var aux = at + first.toInt()
                repeat(count) { n ->
                    if (--entries < 0) throw ApkLimitExceeded()
                    shared?.visit(1)
                    if (aux > end - auxSize) throw InvalidApk()
                    visit(if (needed) "needed" else if (n == 0) "definition" else "parent", library,
                        text(pool, u32(aux + auxSize - 8)))
                    val delta = u32(aux + auxSize - 4)
                    if (n + 1 < count) {
                        if (delta !in auxSize.toLong()..(end - aux).toLong()) throw InvalidApk()
                        aux += delta.toInt()
                    } else if (delta != 0L) throw InvalidApk()
                }
                if (next == 0L) break
                at += next.toInt()
            }
        }
    }

    fun symbols(debug: Boolean = false, visit: (ElfSymbol) -> Unit) = records(if (debug) 2 else 11, if (wide) 24 else 16) { at, pool ->
        val info = data.get(at + if (wide) 4 else 12).toInt() and 255
        val binding = info ushr 4
        val visibility = data.get(at + if (wide) 5 else 13).toInt() and 3
        val index = u16(at + if (wide) 6 else 14)
        if (index == 0xffff || index >= header.sectionHeaders && index < 0xff00) throw InvalidApk()
        if (debug || binding != 0 && (index == 0 || visibility == 0 || visibility == 3)) {
            val name = text(pool, u32(at))
            if (name.isNotEmpty()) visit(ElfSymbol(name, index == 0, binding, info and 15, word(at + if (wide) 16 else 8)))
        }
        true
    }
}
