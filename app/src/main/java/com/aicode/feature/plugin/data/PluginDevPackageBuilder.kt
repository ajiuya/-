package com.aicode.feature.plugin.data

import com.aicode.feature.plugin.domain.PluginManifestParser
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object PluginDevPackageBuilder {
    private val skipped = setOf(".git", "node_modules", ".venv", "__pycache__", ".idea")

    private class LimitedArchiveOutputStream(output: OutputStream, private val limit: Long) : FilterOutputStream(output) {
        private var written = 0L

        override fun write(value: Int) {
            require(written < limit) { "development archive limit" }
            out.write(value)
            written++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            require(length.toLong() <= limit - written) { "development archive limit" }
            out.write(bytes, offset, length)
            written += length
        }
    }
    suspend fun zip(sourceDir: File, target: File, limits: PluginPackageReader.Limits = PluginPackageReader.Limits()) {
        val root = sourceDir.absoluteFile.toPath().normalize()
        PluginFiles.checkDirectoryChain(root)
        require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "development directory required" }
        val destination = target.absoluteFile.toPath().normalize()
        require(!destination.startsWith(root)) { "development archive must be outside source" }
        PluginFiles.checkDirectoryChain(destination.parent)
        require(!Files.isSymbolicLink(destination)) { "development archive symlink forbidden" }
        var count = 0
        var total = 0L
        var owned = false
        try {
            currentCoroutineContext().ensureActive()
            val output = Files.newOutputStream(destination, CREATE, TRUNCATE_EXISTING, WRITE, NOFOLLOW_LINKS).also { owned = true }
            ZipOutputStream(LimitedArchiveOutputStream(output.buffered(), limits.maxArchiveBytes)).use { zip ->
                suspend fun visit(directory: File, prefix: String) {
                    currentCoroutineContext().ensureActive()
                    PluginFiles.checkDirectoryChain(directory.toPath())
                    val children = directory.listFiles()?.sortedBy { it.name } ?: error("directory unavailable")
                    for (child in children) {
                        currentCoroutineContext().ensureActive()
                        if (child.name in skipped) continue
                        val relative = prefix + child.name
                        require(PluginManifestParser.isSafeRelativePath(relative)) { "unsafe development path" }
                        require(!Files.isSymbolicLink(child.toPath())) { "development symlink forbidden" }
                        if (Files.isDirectory(child.toPath(), NOFOLLOW_LINKS)) visit(child, "$relative/")
                        else {
                            val file = PluginFiles.checkedFile(root.toFile(), relative).toPath()
                            val before = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                            require(++count <= limits.maxEntries) { "development file limit" }
                            zip.putNextEntry(ZipEntry(relative))
                            var written = 0L
                            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    require(size > 0) { "development read stalled" }
                                    written += size
                                    total += size
                                    require(written <= limits.maxEntryBytes) { "development entry byte limit" }
                                    require(total <= limits.maxTotalBytes) { "development byte limit" }
                                    zip.write(buffer, 0, size)
                                }
                            }
                            PluginFiles.checkedFile(root.toFile(), relative)
                            val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                            require(before.fileKey() == after.fileKey() && before.size() == after.size() &&
                                before.lastModifiedTime() == after.lastModifiedTime()) { "development file changed" }
                            zip.closeEntry()
                        }
                    }
                }
                visit(root.toFile(), "")
            }
            currentCoroutineContext().ensureActive()
            require(Files.size(destination) <= limits.maxArchiveBytes) { "development archive limit" }
        } catch (error: Exception) {
            if (owned) runCatching { Files.deleteIfExists(destination) }
            throw error
        }
    }
}
