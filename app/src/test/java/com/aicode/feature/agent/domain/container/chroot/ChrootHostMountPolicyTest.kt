package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ChrootHostMountPolicyTest {
    private val uid = 1_010_445
    private val root = "/storage/emulated/10"
    private val provider = "content://com.android.externalstorage.documents"
    private val tree = "$provider/tree/primary%3A"
    private val policy = ChrootHostMountPolicy

    private fun directory(relative: String, inode: Long, readOnly: Boolean = true) = ChrootHostDirectory(
        tree + relative.replace("/", "%2F"), "$root/$relative", 17L, inode, readOnly
    )

    @Test fun mapsPrimaryTreeToTheUidStorageAndUsesOnlyTheLeafForTheTarget() {
        val uri = tree + "Documents%2FNotes%20%2B%20%E6%96%87"
        val leaf = "Notes + \u6587"
        for ((appUid, user) in listOf(10_445 to 0, uid to 10)) {
            val source = "/storage/emulated/$user/Documents/$leaf"
            assertEquals(source, policy.sourceForTree(uri, appUid))
            assertEquals("/mnt/host/$leaf", policy.targetFor(source, appUid))
        }
        assertEquals("$root/Documents/a+b", policy.sourceForTree(tree + "Documents%2Fa+b", uid))
        assertEquals("/mnt/host/Android", policy.targetFor("$root/Documents/Android", uid))
    }

    @Test fun rejectsOtherAuthoritiesVolumesAndNonTreeOrDecoratedUris() {
        val valid = tree + "Docs"
        for (uri in listOf(
            valid.replace("content:", "file:"), valid.replace("externalstorage", "downloads"),
            valid.replace("://", "://user@"), valid.replace("/tree", ":443/tree"),
            "$provider/document/primary%3ADocs", "$valid/document/primary%3ADocs",
            "$tree/Docs", tree + "Docs/Notes", "$valid?query", "$valid#fragment",
            "$provider/tree/0123-4567%3ADocs", "$provider/tree/raw%3ADocs", tree, tree + "%ZZ"
        )) {
            assertThrows(uri, IllegalArgumentException::class.java) { policy.sourceForTree(uri, uid) }
        }
    }

    @Test fun validatesDecodedComponentsAndRestrictsTheSourceToTheExactUserRoot() {
        for (suffix in listOf("aNdRoId%2Fdata", "Android", "%2FDocs", "Docs%2F", "Docs%2F%2FNotes",
            "Docs%2F%2E", "Docs%2F%2E%2E%2FNotes", "Docs%5CNotes", "Docs%00Notes", "Docs%7FNotes")) {
            assertThrows(suffix, IllegalArgumentException::class.java) { policy.sourceForTree(tree + suffix, uid) }
        }
        for (source in listOf(root, "$root/", "/storage/emulated/100/Docs", "/storage/emulated/0/Docs",
            "/sdcard/Docs", "/data/local/tmp/Docs", "$root/a/../b", "$root/a//b", "$root/a\nb")) {
            assertThrows(source, IllegalArgumentException::class.java) { policy.targetFor(source, uid) }
        }
        assertThrows(IllegalArgumentException::class.java) { policy.targetFor("/storage/emulated/0/Docs", 9999) }
        val maxLeaf = "a" + "\u00e9".repeat(127)
        assertEquals("/mnt/host/$maxLeaf", policy.targetFor("$root/$maxLeaf", uid))
        assertThrows(IllegalArgumentException::class.java) { policy.targetFor("$root/${maxLeaf}b", uid) }
    }

    @Test fun persistedListRequiresMatchingTreeAndPositiveIdentityAndAtMostEightSelections() {
        val eight = (1L..7L).map { directory("Notes$it", it, readOnly = it % 2 == 0L) } + directory("Docs/root", 8)
        policy.validateList(eight, uid)
        assertThrows(IllegalArgumentException::class.java) { policy.validateList(eight + directory("More", 9), uid) }
        val first = eight.first()
        for (bad in listOf(first.copy(treeUri = tree + "Other"), first.copy(sourcePath = "/storage/emulated/0/Notes1"),
            first.copy(device = 0), first.copy(inode = -1))) {
            assertThrows(IllegalArgumentException::class.java) { policy.validateList(listOf(bad), uid) }
        }
    }

    @Test fun rejectsSameLeafNestedSourcesAndIdentityAliasesRegardlessOfOrderOrMode() {
        val selected = directory("Docs/Notes", 11)
        for (other in listOf(directory("Music/Notes", 12), directory("Music/notes", 12),
            directory("DOCS/notes/Sub", 12), directory("Pictures", selected.inode))) {
            val pair = listOf(selected, other.copy(readOnly = false))
            for (order in listOf(pair, pair.reversed())) {
                assertThrows(IllegalArgumentException::class.java) { policy.validateList(order, uid) }
            }
        }
        policy.validateList(listOf(selected, directory("Docs/Notes2", 12), directory("Music", 11).copy(device = 18)), uid)
    }

    @Test fun workspaceIsIncludedInOverlapAndIdentityChecksButNotTheEightFolderBudget() {
        val folders = (1L..8L).map {
            ChrootMount(ChrootMountKind.DIRECTORY, true, "$root/Docs/Notes$it", "/mnt/host/Notes$it", ChrootFileIdentity(17, it))
        }
        val workspace = ChrootMount(ChrootMountKind.DIRECTORY, false, "$root/Projects", "/root/workspace", ChrootFileIdentity(17, 99))
        policy.validateCombination(folders + workspace)
        val ninth = folders.first().copy(source = "$root/Other", target = "/mnt/host/Other", identity = ChrootFileIdentity(17, 9))
        assertThrows(IllegalArgumentException::class.java) { policy.validateCombination(folders + ninth) }
        for (overlap in listOf(workspace.copy(source = "$root/docs"), workspace.copy(source = "$root/docs/NOTES1"),
            workspace.copy(source = "$root/docs/NOTES1/project"), workspace.copy(identity = folders.first().identity))) {
            for (order in listOf(folders + overlap, listOf(overlap) + folders)) {
                assertThrows(IllegalArgumentException::class.java) { policy.validateCombination(order) }
            }
        }
    }
}
