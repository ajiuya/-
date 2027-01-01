package com.aicode.feature.agent.domain.container.chroot

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.workspace.domain.UriPathResolver
import java.io.File
import java.io.IOException

/** Android-side half of a phone-directory selection. Only the dropped native opener can authorize the bind. */
internal object ChrootHostDirectories {
    fun validateList(directories: List<ChrootHostDirectory>, uid: Int) = ChrootHostMountPolicy.validateList(directories, uid)

    class MissingGrant : IOException("CHROOT phone folder picker did not grant the requested access")
    class ReadOnlyVolume : IOException("CHROOT phone folder is on a read-only volume")

    fun select(context: Context, uri: Uri, readOnly: Boolean, resultFlags: Int): ChrootHostDirectory {
        checkPickerFlags(readOnly, resultFlags)
        val source = resolve(context, uri)
        checkPickerAccess(context, uri, readOnly)
        val identity = inspect(source, readOnly)
        return ChrootHostDirectory(uri.toString(), source, identity.device, identity.inode, readOnly)
    }

    private fun flags(readOnly: Boolean): Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
        (if (readOnly) 0 else Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

    fun pickerFlags(readOnly: Boolean) = flags(readOnly) or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION

    fun checkPickerFlags(readOnly: Boolean, resultFlags: Int) {
        val required = pickerFlags(readOnly)
        if ((resultFlags and required) != required) throw MissingGrant()
    }

    private fun checkPickerAccess(context: Context, uri: Uri, readOnly: Boolean) {
        if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), flags(readOnly)) != PackageManager.PERMISSION_GRANTED) {
            throw MissingGrant()
        }
    }

    fun verifySelection(context: Context, entry: ChrootHostDirectory) {
        val uri = Uri.parse(entry.treeUri)
        checkPickerAccess(context, uri, entry.readOnly)
        checkIdentity(context, entry, uri)
    }

    /** Only entries explicitly picked in this draft are passed here, after the user clicks Save. */
    fun persistSelections(context: Context, entries: Collection<ChrootHostDirectory>) {
        if (entries.isEmpty()) return
        val selected = entries.toList()
        validateList(selected, Process.myUid())
        selected.forEach { verifySelection(context, it) }
        for (entry in selected) {
            context.contentResolver.takePersistableUriPermission(Uri.parse(entry.treeUri), flags(entry.readOnly))
        }
        verifyAll(context, selected)
    }

    fun verify(context: Context, directory: ChrootHostDirectory) = verifyAll(context, listOf(directory))

    fun verifyAll(context: Context, directories: List<ChrootHostDirectory>) {
        if (directories.isEmpty()) return
        validateList(directories, Process.myUid())
        val grants = context.contentResolver.persistedUriPermissions
        for (entry in directories) {
            val uri = Uri.parse(entry.treeUri)
            if (grants.none { it.uri == uri && it.isReadPermission && (entry.readOnly || it.isWritePermission) }) {
                throw IOException("CHROOT phone folder permission was lost; remove the folder or select it again")
            }
            checkIdentity(context, entry, uri)
        }
    }

    private fun checkIdentity(context: Context, entry: ChrootHostDirectory, uri: Uri) {
        val path = resolve(context, uri)
        if (path != entry.sourcePath || inspect(path, entry.readOnly) != ChrootFileIdentity(entry.device, entry.inode)) {
            throw IOException("CHROOT phone folder identity changed; remove the folder or select it again")
        }
    }

    private fun resolve(context: Context, uri: Uri): String {
        val uid = Process.myUid()
        val path = ChrootHostMountPolicy.sourceForTree(uri.toString(), uid)
        require(DocumentsContract.isTreeUri(uri) &&
            DocumentsContract.buildTreeDocumentUri(ChrootHostMountPolicy.PROVIDER, DocumentsContract.getTreeDocumentId(uri)) == uri &&
            Environment.getExternalStorageDirectory().absolutePath == ChrootHostMountPolicy.sharedRoot(uid) &&
            UriPathResolver.toFilePath(context, uri) == path) { "CHROOT requires a folder in primary shared storage" }
        return path
    }

    private fun inspect(path: String, readOnly: Boolean): ChrootFileIdentity = try {
        val file = File(path)
        if (file.canonicalPath != path) throw IOException("CHROOT phone folder is not a canonical directory")
        var component: File? = file.parentFile
        while (component != null) {
            if (!OsConstants.S_ISDIR(Os.lstat(component.path).st_mode)) throw IOException("Invalid CHROOT phone folder ancestor")
            component = component.parentFile
        }
        val before = Os.lstat(path)
        if (!OsConstants.S_ISDIR(before.st_mode)) throw IOException("CHROOT requires a directory")
        val access = OsConstants.R_OK or OsConstants.X_OK or (if (readOnly) 0 else OsConstants.W_OK)
        if (!Os.access(path, access)) {
            if (!readOnly && (Os.statvfs(path).f_flag and OsConstants.ST_RDONLY.toLong()) != 0L) throw ReadOnlyVolume()
            throw IOException("CHROOT cannot access the selected folder")
        }
        val fd = Os.open(path, OsConstants.O_NONBLOCK or OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev != before.st_dev || stat.st_ino != before.st_ino || stat.st_mode != before.st_mode) {
                throw IOException("CHROOT phone folder identity or access changed")
            }
            if (!readOnly && (Os.fstatvfs(fd).f_flag and OsConstants.ST_RDONLY.toLong()) != 0L) throw ReadOnlyVolume()
            ChrootFileIdentity(stat.st_dev, stat.st_ino)
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        if (!readOnly && e.errno == OsConstants.EROFS) throw ReadOnlyVolume()
        throw IOException("CHROOT cannot open the selected phone folder as the app; check storage access or reselect it", e)
    }

    /** Emulated storage may fold names differently from the guest. Check real ancestor IDs as well as spellings. */
    fun checkDisjointMounts(mounts: List<ChrootMount>) {
        val selected = mounts.filter { ChrootHostMountPolicy.isHostTarget(it.target) }
        if (selected.isEmpty()) return
        ChrootHostMountPolicy.validateCombination(mounts)
        val selectedIds = selected.mapTo(HashSet()) { it.identity }
        val mountIds = mounts.mapTo(HashSet()) { it.identity }
        for (mount in mounts) {
            val others = if (ChrootHostMountPolicy.isHostTarget(mount.target)) mountIds else selectedIds
            var ancestor = File(mount.source).parentFile
            while (ancestor != null) {
                val stat = Os.lstat(ancestor.path)
                if (!OsConstants.S_ISDIR(stat.st_mode) || ChrootFileIdentity(stat.st_dev, stat.st_ino) in others) {
                    throw IOException("A CHROOT phone folder overlaps another mount; select a separate folder")
                }
                ancestor = ancestor.parentFile
            }
        }
    }
}
