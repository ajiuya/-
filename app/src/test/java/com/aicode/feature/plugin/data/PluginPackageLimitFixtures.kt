package com.aicode.feature.plugin.data

import com.aicode.feature.plugin.domain.PluginCoreFixtures
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object PluginPackageLimitFixtures {
    fun archive(
        file: File,
        files: List<Pair<String, Long>>,
        manifest: String = PluginCoreFixtures.manifest(contributions = "\"shizuku\":{\"purpose\":\"Package limit fixture\"}"),
        stored: Boolean = false
    ): File {
        val buffer = ByteArray(64 * 1024)
        fun chunks(size: Long, write: (ByteArray, Int) -> Unit) {
            var remaining = size
            while (remaining > 0) {
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                write(buffer, count)
                remaining -= count
            }
        }
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            val manifestBytes = manifest.toByteArray(Charsets.UTF_8)
            val entry = ZipEntry("plugin.json")
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = manifestBytes.size.toLong()
                entry.crc = CRC32().apply { update(manifestBytes) }.value
            }
            zip.putNextEntry(entry)
            zip.write(manifestBytes)
            zip.closeEntry()
            files.forEach { (name, size) ->
                val payload = ZipEntry(name)
                if (stored) {
                    payload.method = ZipEntry.STORED
                    payload.size = size
                    payload.crc = CRC32().apply { chunks(size) { bytes, count -> update(bytes, 0, count) } }.value
                }
                zip.putNextEntry(payload)
                chunks(size) { bytes, count -> zip.write(bytes, 0, count) }
                zip.closeEntry()
            }
        }
        return file
    }

    fun sizedFile(file: File, size: Long): File {
        file.parentFile.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        return file
    }
}
