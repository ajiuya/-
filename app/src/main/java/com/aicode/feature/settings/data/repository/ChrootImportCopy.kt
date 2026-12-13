package com.aicode.feature.settings.data.repository

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.chroot.PinnedChrootEntry
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal class ChrootImportCopy private constructor(private val path: Path, private val identity: Identity) {
    private data class Identity(
        val directory: Any,
        val file: Any,
        val size: Long,
        val modified: FileTime,
        val changed: FileTime
    )

    fun deleteIfUnchanged(
        filesDir: File,
        profile: ContainerProfile,
        others: List<ContainerProfile>,
        downloads: List<DownloadedImageRecord>,
        openDirectory: (File) -> PinnedChrootEntry
    ) {
        openDirectory(path.parent.toFile()).use { pinned ->
            val current = capture(filesDir, profile, others, downloads) ?: return
            if (current.path != path || current.identity != identity) return
            val directory = pinned.path.toPath()
            val parent = Files.readAttributes(directory, BasicFileAttributes::class.java)
            if (!parent.isDirectory || parent.fileKey() != identity.directory) return
            val candidate = directory.resolve(path.fileName)
            val file = Files.readAttributes(candidate, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!file.isRegularFile || file.fileKey() != identity.file || file.size() != identity.size ||
                file.lastModifiedTime() != identity.modified ||
                Files.getAttribute(candidate, "unix:ctime", NOFOLLOW_LINKS) != identity.changed ||
                (Files.getAttribute(candidate, "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() != 1L) return
            Files.delete(candidate)
        }
    }

    companion object {
        private val profileId = Regex("custom-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

        fun capture(
            filesDir: File,
            profile: ContainerProfile,
            others: List<ContainerProfile>,
            downloads: List<DownloadedImageRecord>
        ): ChrootImportCopy? {
            if (!profile.isChroot || profile.isBuiltin || !profileId.matches(profile.id)) return null
            val source = profile.rootfsSource as? RootfsSource.LocalFile ?: return null
            val base = filesDir.toPath().toAbsolutePath()
            val directory = base.resolve("rootfs_images")
            val path = localPath(source.uri) ?: return null
            val name = path.fileName.toString()
            val expected = "import_${profile.id}"
            if (path.parent != directory || (name != expected && !name.startsWith("$expected."))) return null
            var ancestor = directory.root
            for (part in directory) {
                ancestor = ancestor.resolve(part)
                if (!Files.readAttributes(ancestor, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) return null
            }
            val owner = Files.getOwner(base, NOFOLLOW_LINKS)
            if (Files.getOwner(directory, NOFOLLOW_LINKS) != owner || Files.getOwner(path, NOFOLLOW_LINKS) != owner) return null
            val file = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!file.isRegularFile || (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() != 1L) return null
            fun mayShare(value: String): Boolean {
                val other = localPath(value) ?: return true
                if (other == path || other.parent != directory) return true
                if (other.fileName.toString().startsWith("download_") && Files.notExists(other, NOFOLLOW_LINKS)) return false
                val attributes = Files.readAttributes(other, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                return !attributes.isRegularFile || attributes.fileKey() == null || attributes.fileKey() == file.fileKey()
            }
            if (others.any { (it.rootfsSource as? RootfsSource.LocalFile)?.uri?.let(::mayShare) == true } ||
                downloads.any { mayShare(it.fileUri) }) return null
            val identity = Identity(
                Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey() ?: return null,
                file.fileKey() ?: return null, file.size(), file.lastModifiedTime(),
                Files.getAttribute(path, "unix:ctime", NOFOLLOW_LINKS) as? FileTime ?: return null
            )
            return ChrootImportCopy(path, identity)
        }

        private fun localPath(value: String): Path? {
            val uri = URI(value)
            if (uri.scheme != "file" || uri.authority != null || uri.rawQuery != null || uri.rawFragment != null) return null
            return File(uri).toPath().takeIf { it.isAbsolute && it == it.normalize() && it.toString() == uri.path }
        }
    }
}
