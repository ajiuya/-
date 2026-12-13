package com.aicode.feature.workspace.data.repository

import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.runtime.PluginDependencyTarget
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

internal object PluginLaunchDirectory {
    private const val NAME = ".ajiu-plugin-launch"
    private const val MAX_BYTES = 1024 * 1024

    private fun digest(value: String) = PluginFiles.sha256(value.toByteArray(Charsets.UTF_8))

    private fun identity(directory: File) = PluginDependencyTarget.directoryIdentity(directory)

    private fun owner(projects: File, projectsId: String, baseId: String) =
        File(projects.parentFile, "$NAME-${digest("$projectsId:$baseId")}")

    fun isReserved(projects: File, name: String): Boolean {
        if (name != NAME) return false
        return synchronized(this) {
            val base = File(projects, NAME)
            try {
                Files.isDirectory(base.toPath(), NOFOLLOW_LINKS) &&
                    Files.isRegularFile(owner(projects, identity(projects), identity(base)).toPath(), NOFOLLOW_LINKS)
            } catch (_: Exception) { false }
        }
    }

    class Capture(val directory: File, val identity: String, val checkCurrent: () -> Unit)

    @Synchronized
    fun prepare(projects: File, pluginId: String, installRevision: String): Capture {
        val files = requireNotNull(projects.parentFile)
        PluginFiles.checkDirectoryChain(files.toPath())
        if (!projects.isAbsolute || projects.name != "projects" || projects != projects.canonicalFile) {
            throw IOException("Invalid plugin workspace root")
        }
        if (Files.notExists(projects.toPath(), NOFOLLOW_LINKS)) {
            try { Files.createDirectory(projects.toPath()) } catch (_: FileAlreadyExistsException) { }
        }
        val projectsId = identity(projects)
        val base = File(projects, NAME)
        val create = Files.notExists(base.toPath(), NOFOLLOW_LINKS)
        if (create) Files.createDirectory(base.toPath())
        val baseId = identity(base)
        val marker = owner(projects, projectsId, baseId)
        if (create) Files.createFile(marker.toPath())
        val entries = PluginFiles.readRegularText(files, marker.name, MAX_BYTES)
        fun checkParent() {
            if (identity(projects) != projectsId || identity(base) != baseId ||
                !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)) throw IOException("Plugin workspace parent changed")
        }
        checkParent()
        val key = digest("${pluginId.length}:$pluginId${installRevision.length}:$installRevision")
        val directory = File(base, key)
        val existing = entries.lineSequence().firstOrNull { it.startsWith("$key:") }
        if (existing == null) {
            if (entries.length + 256 > MAX_BYTES) throw IOException("Plugin workspace registry is full")
            Files.createDirectory(directory.toPath())
        }
        val directoryId = identity(directory)
        val record = "$key:$directoryId"
        fun verify() {
            checkParent()
            if (identity(directory) != directoryId) throw IOException("Plugin workspace identity changed")
        }
        verify()
        if (existing == null) {
            val bytes = "$entries$record\n".toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_BYTES) throw IOException("Plugin workspace registry is full")
            val temporary = File(files, "$NAME-${UUID.randomUUID()}.tmp")
            Files.write(temporary.toPath(), bytes, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            verify()
            Files.move(temporary.toPath(), marker.toPath(), ATOMIC_MOVE)
            verify()
        } else if (existing != record) throw IOException("Plugin workspace was replaced")
        return Capture(directory, "${marker.name}:$directoryId", ::verify)
    }
}
