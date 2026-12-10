package com.aicode.feature.agent.domain.permission

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ChrootWorkspaceIdentityReader internal constructor(
    private val readUnixIdentity: (Path) -> ChrootFileIdentity?,
    private val readAndroidIdentity: (Path) -> ChrootFileIdentity?
) {
    @Inject constructor() : this(::unixIdentity, ::androidIdentity)

    suspend fun read(path: String): ChrootFileIdentity? = withContext(Dispatchers.IO) {
        try {
            directoryIdentity(path)
        } catch (_: IOException) {
            null
        } catch (_: ErrnoException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    private fun directoryIdentity(path: String): ChrootFileIdentity? {
        val directory = Paths.get(path)
        if (!directory.isAbsolute || directory.toString() != path || directory.normalize() != directory) return null
        var prefix = directory.root ?: return null
        for (name in directory) {
            prefix = prefix.resolve(name)
            if (!Files.isDirectory(prefix, NOFOLLOW_LINKS)) return null
        }
        val identity = try {
            readUnixIdentity(directory)
        } catch (_: UnsupportedOperationException) {
            readAndroidIdentity(directory)
        }
        return identity?.takeIf { directory.toRealPath() == directory }
    }
}

private fun unixIdentity(directory: Path): ChrootFileIdentity? {
    val attributes = Files.readAttributes(directory, "unix:dev,ino,isDirectory", NOFOLLOW_LINKS)
    if (attributes["isDirectory"] != true) return null
    val device = (attributes["dev"] as? Number)?.toLong() ?: return null
    val inode = (attributes["ino"] as? Number)?.toLong() ?: return null
    return if (device > 0 && inode > 0) ChrootFileIdentity(device, inode) else null
}

private fun androidIdentity(directory: Path): ChrootFileIdentity? {
    val stat = Os.lstat(directory.toString())
    if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev <= 0 || stat.st_ino <= 0) return null
    return ChrootFileIdentity(stat.st_dev, stat.st_ino)
}
