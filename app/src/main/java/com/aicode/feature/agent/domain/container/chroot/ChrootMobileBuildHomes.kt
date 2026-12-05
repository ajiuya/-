package com.aicode.feature.agent.domain.container.chroot

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.MobileBuildFileChange
import com.aicode.feature.agent.domain.container.MobileBuildGradleFiles
import com.aicode.feature.agent.domain.container.MobileBuildTarget
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import javax.inject.Inject

internal class ChrootGradleAccessRequired(val instance: ChrootInstance, cause: IOException) :
    IOException("CHROOT Gradle requires its existing guest's access to the default home", cause)

internal class ChrootMobileBuildHomes internal constructor(
    private val files: File,
    private val uid: Int,
    private val open: (File, Boolean) -> PinnedGradleEntry
) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.filesDir.canonicalFile, Process.myUid(), ::openGradleEntry)

    fun changes(instance: ChrootInstance, mounted: ChrootFileIdentity?, settings: MobileBuildSettings,
                deferPrivateHome: Boolean = false): List<MobileBuildFileChange> {
        val marker = instance.homeMarker()
        val home = File(files, "chroot-home/${instance.id}")
        val homeIdentity = directory(home) { pinned ->
            if (mounted != null && mounted != pinned.identity) throw IOException("CHROOT Gradle home differs from the mounted instance")
            checkMarker(pinned, marker)
            pinned.identity
        }
        val stateDir = File(files, "chroot-dns/${instance.id}")
        val state = object : MobileBuildTarget {
            override val file = File(stateDir, ".mobile-build")
            override fun read() = directory(stateDir) { parent ->
                checkMarker(parent, marker)
                readFile(File(parent.path, file.name), 256)
            }
            override fun replace(expected: String?, content: String?) = directory(stateDir) { parent ->
                checkMarker(parent, marker)
                val dest = File(parent.path, file.name)
                if (readFile(dest, 256) != expected) throw IOException("CHROOT Gradle reconciliation state changed")
                replaceFile(dest, content)
            }
        }
        val previous = state.read()
        val active = "active\n$marker"
        val pending = "pending\n$marker"
        if (previous != null && previous != "" && previous != active && previous != pending) {
            throw IOException("CHROOT Gradle reconciliation state does not match the instance")
        }
        if (!settings.enabled && previous.isNullOrEmpty()) return emptyList()
        val dirs = mutableMapOf<String, ChrootFileIdentity>()
        fun target(name: String, init: Boolean) = object : MobileBuildTarget {
            override val file = File(home, if (init) ".gradle/init.d/$name" else ".gradle/$name")

            private fun parent(create: Boolean, action: (File) -> Unit): Boolean = directory(home) { pinned ->
                if (pinned.identity != homeIdentity) throw IOException("CHROOT Gradle home was replaced")
                checkMarker(pinned, marker)
                child(pinned, ".gradle", create, dirs) { gradle ->
                    if (init) child(gradle, "init.d", create, dirs) { action(File(it.path, name)); true }
                    else { action(File(gradle.path, name)); true }
                }
            }

            override fun read(): String? {
                var content: String? = null
                try { parent(false) { content = readFile(it, guestFile = true) } }
                catch (denied: AccessDeniedException) { throw ChrootGradleAccessRequired(instance, denied) }
                return content
            }

            override fun replace(expected: String?, content: String?) {
                if (content != null && content.length > MAX_CONFIG_BYTES) throw IOException("CHROOT Gradle configuration exceeds its bound")
                if (!parent(content != null) { destination ->
                        replaceFile(destination, content) {
                            if (readFile(destination, guestFile = true) != expected) throw IOException("Gradle configuration changed during update")
                        }
                    }) throw IOException("CHROOT Gradle directory changed during update")
            }
        }
        val changes = try {
            MobileBuildGradleFiles.changes(settings, target("gradle.properties", false), target(MobileBuildGradleFiles.INIT_SCRIPT_NAME, true))
        } catch (denied: ChrootGradleAccessRequired) {
            if (!deferPrivateHome) throw denied
            return if (previous == pending) emptyList() else listOf(MobileBuildFileChange(state, previous, pending))
        }
        val next = if (settings.enabled) active else ""
        val receipt = if (previous == next) emptyList() else listOf(MobileBuildFileChange(state, previous, next))
        return if (settings.enabled) receipt + changes else changes + receipt
    }

    private fun replaceFile(destination: File, content: String?, check: () -> Unit = {}) {
        if (content == null) {
            check()
            Files.delete(destination.toPath())
            return
        }
        // Stage outside all guest mounts, then publish in one rename relative to the pinned directory.
        val stage = Files.createTempFile(files.toPath(), ".ajiu-mobile-", ".tmp", PRIVATE_FILE)
        try {
            Files.write(stage, content.toByteArray(Charsets.ISO_8859_1))
            check()
            Files.move(stage, destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    private fun <T> directory(path: File, action: (PinnedGradleEntry) -> T): T {
        // Both ancestors of the instance are private to the App and never mounted into the guest.
        return open(files, true).use { root ->
            if (root.owner != uid) throw IOException("CHROOT files directory is not owned by the App")
            open(File(root.path, path.parentFile!!.name), true).use { base ->
                if (base.owner != uid) throw IOException("CHROOT instance parent is not owned by the App")
                open(File(base.path, path.name), true).use { entry ->
                    if (entry.owner != uid) throw IOException("CHROOT instance directory is not owned by the App")
                    action(entry)
                }
            }
        }
    }

    private fun checkMarker(directory: PinnedGradleEntry, expected: String) {
        if (readFile(File(directory.path, ".instance"), expected.length) != expected) {
            throw IOException("CHROOT home identity does not match the installed instance")
        }
    }

    private fun readFile(file: File, limit: Int = MAX_CONFIG_BYTES, guestFile: Boolean = false): String? {
        val entry = try { open(file, false) } catch (_: NoSuchFileException) { return null }
        return entry.use {
            if (guestFile && entry.owner == 0 && uid != 0 && entry.links == 1L) throw AccessDeniedException(file.path)
            if (entry.owner != uid || entry.links != 1L || entry.size !in 0L..limit.toLong()) {
                throw IOException("CHROOT Gradle source is not an ordinary private App file")
            }
            val bytes = ByteArray(entry.size.toInt())
            entry.path.inputStream().buffered().use { input ->
                java.io.DataInputStream(input).readFully(bytes)
                if (input.read() != -1) throw IOException("CHROOT Gradle source changed while reading")
            }
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    private fun child(parent: PinnedGradleEntry, name: String, create: Boolean, known: MutableMap<String, ChrootFileIdentity>,
                      action: (PinnedGradleEntry) -> Boolean): Boolean {
        val path = File(parent.path, name)
        val entry = try { open(path, true) } catch (missing: NoSuchFileException) {
            if (known.containsKey(name)) throw IOException("CHROOT Gradle directory disappeared", missing)
            if (!create) return false
            try { Files.createDirectory(path.toPath(), PRIVATE_DIR) } catch (_: FileAlreadyExistsException) { }
            open(path, true)
        }
        return entry.use {
            if (entry.owner == 0 && uid != 0) throw AccessDeniedException(path.path, null, "CHROOT Gradle directory belongs to guest Root")
            if (entry.owner != uid) throw IOException("CHROOT Gradle directory is not owned by the App")
            if (known.getOrPut(name) { entry.identity } != entry.identity) throw IOException("CHROOT Gradle directory was replaced")
            action(entry)
        }
    }

    private companion object {
        val PRIVATE_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val PRIVATE_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        const val MAX_CONFIG_BYTES = 8 * 1024 * 1024
    }
}

internal class PinnedGradleEntry(val path: File, val identity: ChrootFileIdentity, val owner: Int, val links: Long,
                                 val size: Long, private val descriptor: Closeable) : Closeable by descriptor

private fun openGradleEntry(path: File, directory: Boolean): PinnedGradleEntry {
    val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
    try {
        val fd = Os.open(path.path, flags, 0)
        try {
            val stat = Os.fstat(fd)
            if (if (directory) !OsConstants.S_ISDIR(stat.st_mode) else !OsConstants.S_ISREG(stat.st_mode)) {
                throw IOException("CHROOT Gradle source has an unsupported file type")
            }
            val id = ChrootFileIdentity(stat.st_dev, stat.st_ino)
            val pinned = ParcelFileDescriptor.dup(fd)
            return PinnedGradleEntry(File("/proc/self/fd/${pinned.fd}"), id, stat.st_uid, stat.st_nlink, stat.st_size, pinned)
        } finally { Os.close(fd) }
    } catch (failure: ErrnoException) {
        throw when (failure.errno) {
            OsConstants.ENOENT -> NoSuchFileException(path.path)
            OsConstants.EACCES -> AccessDeniedException(path.path)
            else -> IOException("Could not open the ordinary CHROOT Gradle source", failure)
        }
    }
}
