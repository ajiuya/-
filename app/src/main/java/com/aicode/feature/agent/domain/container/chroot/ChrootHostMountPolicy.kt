package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import java.net.URI

/** The same narrow source/target contract is enforced independently by the native LAUNCH parser. */
internal object ChrootHostMountPolicy {
    const val MAX_DIRECTORIES = 8
    const val PROVIDER = "com.android.externalstorage.documents"

    fun sharedRoot(uid: Int): String {
        require(uid >= 10_000)
        return "/storage/emulated/${uid / 100_000}"
    }

    fun targetFor(source: String, uid: Int): String {
        val prefix = sharedRoot(uid) + "/"
        require(source.startsWith(prefix) && source.length <= 4096 && source.toByteArray().size <= 4096)
        val relative = source.substring(prefix.length)
        require(relative.none { it < ' ' || it == '\u007f' || it == '\\' })
        require(Charsets.UTF_8.newEncoder().canEncode(relative))
        require(relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." && it.toByteArray().size <= 255 })
        require(!relative.substringBefore('/').equals("Android", ignoreCase = true))
        return ChrootHostDirectory.TARGET_PREFIX + relative.substringAfterLast('/')
    }

    fun isHostTarget(target: String): Boolean = target.startsWith(ChrootHostDirectory.TARGET_PREFIX)

    /** Don't accept another document, a child-of-tree URI, or a provider's opaque document ID. */
    fun sourceForTree(tree: String, uid: Int): String {
        require(tree.length <= 3 * 4096 + 128)
        val uri = try { URI(tree) } catch (e: java.net.URISyntaxException) {
            throw IllegalArgumentException("Invalid CHROOT directory selection", e)
        }
        require(uri.scheme == "content" && uri.rawAuthority == PROVIDER && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.rawPath.startsWith("/tree/") && '/' !in uri.rawPath.removePrefix("/tree/"))
        val document = uri.path.removePrefix("/tree/")
        require(document.startsWith("primary:"))
        return (sharedRoot(uid) + "/" + document.removePrefix("primary:")).also { targetFor(it, uid) }
    }

    fun validateList(directories: List<ChrootHostDirectory>, uid: Int) {
        require(directories.size <= MAX_DIRECTORIES)
        val mounts = directories.map {
            require(it.sourcePath == sourceForTree(it.treeUri, uid))
            ChrootMount(ChrootMountKind.DIRECTORY, it.readOnly, it.sourcePath, it.targetPath, ChrootFileIdentity(it.device, it.inode))
        }
        validateCombination(mounts)
    }

    fun validateCombination(mounts: List<ChrootMount>) {
        require(mounts.none { it.kind == ChrootMountKind.HOST_ROOT_DIRECTORY || it.source == "/" }) {
            "Shared CHROOT tasks do not accept host root mounts"
        }
        require(mounts.count { isHostTarget(it.target) } <= MAX_DIRECTORIES)
        for ((i, item) in mounts.withIndex()) {
            for (j in 0 until i) {
                val other = mounts[j]
                if (!isHostTarget(item.target) && !isHostTarget(other.target)) continue
                // Emulated storage can case-fold, unlike the guest's rootfs. Keep even RO/RW aliases disjoint.
                require(!item.target.equals(other.target, ignoreCase = true) && item.identity != other.identity &&
                    !within(item.source, other.source) && !within(other.source, item.source)) {
                    "CHROOT phone directories must have distinct names and cannot overlap other mounts"
                }
            }
        }
    }

    private fun within(path: String, parent: String): Boolean = path.equals(parent, ignoreCase = true) ||
        path.startsWith("$parent/", ignoreCase = true)
}
