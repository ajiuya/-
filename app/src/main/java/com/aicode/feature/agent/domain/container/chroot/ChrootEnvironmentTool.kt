package com.aicode.feature.agent.domain.container.chroot

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

internal class ChrootEnvironmentTool(readAsset: (String) -> String) {
    companion object {
        const val BIN = "/root/.aicode/bin/chroot"
        fun interactiveCommand(shell: String) = listOf("/bin/sh", "$BIN/aicode", "--first-run", shell)
        private val scenarios = listOf("common", "base", "node", "python", "java", "go", "rust", "php")
    }

    // The shared PRoot assets may still be extracting when the first CHROOT launch freezes its mounts.
    private val entry by lazy {
        buildString {
            appendLine("#!/bin/sh")
            for (name in scenarios) appendLine(readAsset("aicode/lib/scenarios/$name.sh"))
            for (name in listOf("android", "mirrors", "menu")) appendLine(readAsset("aicode/chroot/$name.sh"))
        }.toByteArray()
    }

    private val current by lazy { ByteArray(entry.size) }

    @Synchronized
    fun prepare(root: File, uid: Int) {
        val script = entry
        val directory = prepareChrootAppDirectory(root, uid, "aicode", "bin", "chroot").toPath()
        val target = directory.resolve("aicode")
        val original = identity(target, uid)
        if (original != null && Files.isExecutable(target) && Files.size(target) == script.size.toLong() &&
            DataInputStream(Files.newInputStream(target, NOFOLLOW_LINKS)).use { input ->
                input.readFully(current)
                script.contentEquals(current) && input.read() == -1
            } && identity(target, uid) == original) return

        val mode = PosixFilePermissions.fromString("rwxr-xr-x")
        val staging = Files.createTempFile(directory, ".env-", ".tmp")
        try {
            Files.write(staging, script, NOFOLLOW_LINKS, WRITE)
            Files.setPosixFilePermissions(staging, mode)
            val published = identity(staging, uid) ?: throw IOException("CHROOT environment tool missing")
            if (identity(target, uid) != original) throw IOException("CHROOT environment tool changed")
            Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING)
            if (identity(target, uid) != published) throw IOException("CHROOT environment tool publication changed")
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    private fun identity(path: Path, uid: Int): ChrootFileIdentity? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        val attrs = Files.readAttributes(path, "unix:uid,dev,ino,nlink,isRegularFile", NOFOLLOW_LINKS)
        if (attrs["isRegularFile"] != true || (attrs["uid"] as Number).toInt() != uid ||
            (attrs["nlink"] as Number).toInt() != 1) throw IOException("Invalid CHROOT environment tool source")
        return ChrootFileIdentity((attrs["dev"] as Number).toLong(), (attrs["ino"] as Number).toLong())
    }
}
