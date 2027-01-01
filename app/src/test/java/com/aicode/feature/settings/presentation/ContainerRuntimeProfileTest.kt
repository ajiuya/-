package com.aicode.feature.settings.presentation

import android.content.Intent
import com.aicode.R
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ContainerImageEntry
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.chroot.ChrootHostDirectories
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeState
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.DownloadedImageRecord
import com.aicode.feature.settings.presentation.component.ChrootHostDirectoryDraft
import com.aicode.feature.settings.presentation.component.buildContainerProfile
import com.aicode.feature.settings.presentation.component.chrootStatusResource
import com.aicode.feature.settings.presentation.component.containerProfileSubmitLabel
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerRuntimeProfileTest {
    private val instance = ChrootInstance("0123456789abcdef01234567", 5, 19, 1234)

    @Test
    fun newChrootIsSeparateFromBuiltinProotAndNeverInheritsProotFlagsOrBindings() {
        val created = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true))
        assertTrue(created.isChroot)
        assertFalse(created.isBuiltin)
        assertEquals(RootfsSource.Asset("alpine-rootfs.bin"), created.rootfsSource)
        assertTrue(created.extraArgs.isEmpty())
        assertTrue(created.extraBindings.isEmpty())
        assertNull(created.chrootInstance)
        assertEquals(LocalContainerRuntime.PROOT, ContainerProfile.BUILTIN_ALPINE.localRuntime)
        assertEquals(ContainerProfile.DEFAULT_PROOT_ARGS, ContainerProfile.BUILTIN_ALPINE.extraArgs)
    }

    private fun directory(relative: String, inode: Long, readOnly: Boolean = true) = ChrootHostDirectory(
        "content://com.android.externalstorage.documents/tree/primary%3A${relative.replace("/", "%2F")}",
        "/storage/emulated/0/$relative", 9, inode, readOnly
    )

    @Test
    fun newAndEditedHostFoldersAreSnapshotsAndOnlyChrootReceivesThem() {
        val ro = directory("Examples/Read", 61)
        val rw = directory("Documents/Write", 62, readOnly = false)
        val form = mutableListOf(ro, rw)
        val created = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true, directories = form))
        form.clear()
        assertEquals(listOf(ro, rw), created.chrootHostDirectories)
        assertEquals(listOf("/mnt/host/Read", "/mnt/host/Write"), created.chrootHostDirectories.map { it.targetPath })
        val original = created.copy(id = "selected", chrootInstance = instance)
        assertEquals(created.chrootHostDirectories, requireNotNull(build(initial = original, runtime = LocalContainerRuntime.CHROOT)).chrootHostDirectories)
        val removed = requireNotNull(build(initial = original, runtime = LocalContainerRuntime.CHROOT, directories = emptyList()))
        assertTrue(removed.chrootHostDirectories.isEmpty())
        assertEquals(instance, removed.chrootInstance)
        val proot = requireNotNull(build(pickedUri = "file:///image", directories = listOf(rw)))
        assertTrue(proot.chrootHostDirectories.isEmpty())
        assertEquals(listOf("/outside:/mnt/outside"), proot.extraBindings)
        assertTrue(requireNotNull(build(mode = ExecutionMode.REMOTE_SSH, runtime = LocalContainerRuntime.CHROOT,
            directories = listOf(rw))).chrootHostDirectories.isEmpty())
    }

    @Test
    fun clearingAHostRootRequestKeepsTheInstanceAndSelectedFolder() {
        val folder = directory("Documents/root", 65)
        val original = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true, directories = listOf(folder)))
        assertFalse(original.shareHostRoot)
        val draft = original.copy(chrootInstance = instance, shareHostRoot = true)
        assertNull(build(initial = draft, runtime = LocalContainerRuntime.CHROOT))
        val repaired = requireNotNull(build(initial = draft, runtime = LocalContainerRuntime.CHROOT, shareHostRoot = false))
        assertFalse(repaired.shareHostRoot)
        assertEquals(instance, repaired.chrootInstance)
        assertEquals(listOf(folder), repaired.chrootHostDirectories)
    }

    @Test
    fun invalidHostFolderCombinationsDoNotBuildAChrootProfile() {
        val first = directory("Examples/Read", 61)
        for (other in listOf(first, directory("Other/Read", 62), directory("Examples/Read/Child", 63),
            directory("Different", 61))) {
            assertNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true, directories = listOf(first, other)))
        }
        assertNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true,
            directories = (1..9).map { directory("Folder$it", it.toLong()) }))
    }

    @Test
    fun pickerConsumesOnlyTheCurrentRequestAndCannotSilentlyUpgradeAReadOnlyFolder() {
        val ro = directory("Read", 61)
        val draft = ChrootHostDirectoryDraft(emptyList())
        draft.start(readOnly = true)
        val cancelled = requireNotNull(draft.pending)
        draft.finish(cancelled)
        draft.start(readOnly = true)
        val current = requireNotNull(draft.pending)
        draft.accept(cancelled, ro.copy(readOnly = false), 10_123)
        assertEquals(current, draft.pending)
        assertTrue(draft.directories.isEmpty())
        draft.accept(current, ro.copy(readOnly = false), 10_123)
        assertEquals(R.string.container_chroot_host_pick_failed, draft.error)
        draft.start(readOnly = true)
        draft.accept(requireNotNull(draft.pending), ro, 10_123)
        draft.start(readOnly = false)
        draft.remove(ro)
        draft.accept(requireNotNull(draft.pending), ro.copy(readOnly = false), 10_123)
        assertEquals(R.string.container_chroot_host_list_invalid, draft.error)
        assertEquals(listOf(ro), draft.directories)
        draft.remove(ro)
        draft.start(readOnly = false)
        draft.accept(requireNotNull(draft.pending), ro.copy(readOnly = false), 10_123)
        assertEquals(listOf(ro.copy(readOnly = false)), draft.directories)
    }

    @Test
    fun explicitUpgradeAtCapacityKeepsOrderAndPersistsOnlyTheReselectedFolderOnSave() {
        val folders = (1..8).map { directory("Folder$it", it.toLong()) }
        val draft = ChrootHostDirectoryDraft(folders)
        val original = folders[3]
        val writable = original.copy(readOnly = false)
        draft.start(false)
        assertNull(draft.pending)
        draft.setWritable(original, true)
        val request = requireNotNull(draft.pending)
        assertEquals(original, request.original)
        assertFalse(request.readOnly)
        draft.setWritable(folders.first(), true)
        draft.remove(original)
        assertEquals(request, draft.pending)
        assertEquals(folders, draft.directories)
        assertTrue(draft.freezeForSave(draft.directories).selected.isEmpty())
        draft.accept(request, writable, 10_123)
        assertNull(draft.error)
        assertNull(draft.pending)
        assertEquals(folders.toMutableList().apply { set(3, writable) }, draft.directories)
        val review = draft.freezeForSave(draft.directories)
        assertEquals(folders - original, review.existing)
        assertEquals(listOf(writable), review.selected)
        val persisted = mutableListOf<ChrootHostDirectory>()
        assertEquals(R.string.container_chroot_summary_stale, review.persistIfCurrent({ false }, {}, { persisted += it }))
        assertTrue(persisted.isEmpty())
        assertNull(review.persistIfCurrent({ true }, {}, { persisted += it }))
        assertEquals(listOf(writable), persisted)
        draft.setWritable(writable, false)
        assertNull(draft.pending)
        assertEquals(folders, draft.directories)
        assertEquals(listOf(original), draft.freezeForSave(draft.directories).selected)
        assertEquals(listOf(writable), review.selected)
    }

    @Test
    fun downgradingAnExistingFolderNeedsNoNewGrantAndANewFolderOnlyKeepsReadAccess() {
        val existing = directory("Reports", 60, readOnly = false)
        val added = directory("Notes", 61, readOnly = false)
        val draft = ChrootHostDirectoryDraft(listOf(existing))
        draft.start(false)
        draft.accept(requireNotNull(draft.pending), added, 10_123)
        draft.setWritable(existing, false)
        draft.setWritable(added, false)
        assertNull(draft.pending)
        val review = draft.freezeForSave(draft.directories)
        assertEquals(listOf(existing.copy(readOnly = true)), review.existing)
        assertEquals(listOf(added.copy(readOnly = true)), review.selected)
        assertTrue(draft.freezeForSave(listOf(existing, added)).selected.isEmpty())
        draft.setWritable(existing, true)
        assertNull(draft.pending)
    }

    @Test
    fun cancelledStaleAndMismatchedUpgradeResultsCannotReplaceTheOriginalEvenAtTheSamePath() {
        val original = directory("Documents/Notes", 61)
        val writable = original.copy(readOnly = false)
        val draft = ChrootHostDirectoryDraft(listOf(original))
        draft.setWritable(original, true)
        val cancelled = requireNotNull(draft.pending)
        draft.finish(cancelled, R.string.container_chroot_host_pick_cancelled)
        assertEquals(R.string.container_chroot_host_pick_cancelled, draft.error)
        for (wrong in listOf(writable.copy(treeUri = writable.treeUri.replace("%2F", "%2f")),
            writable.copy(sourcePath = "/storage/emulated/0/Other"), writable.copy(device = 10),
            writable.copy(inode = 62), directory("Other", 73, readOnly = false))) {
            draft.setWritable(original, true)
            val current = requireNotNull(draft.pending)
            draft.accept(cancelled, writable, 10_123)
            assertEquals(current, draft.pending)
            draft.accept(current, wrong, 10_123)
            assertEquals(R.string.container_chroot_host_wrong_folder, draft.error)
            assertEquals(original, draft.errorDirectory)
            assertEquals(listOf(original), draft.directories)
            assertTrue(draft.freezeForSave(draft.directories).selected.isEmpty())
        }
    }

    @Test
    fun writeUpgradeRequiresFreshReadWriteAndPersistableGrantsAndSurfacesAccessFailures() {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val persistable = Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        assertEquals(read or persistable, ChrootHostDirectories.pickerFlags(true))
        assertEquals(read or write or persistable, ChrootHostDirectories.pickerFlags(false))
        ChrootHostDirectories.checkPickerFlags(true, read or persistable)
        ChrootHostDirectories.checkPickerFlags(false, read or write or persistable)
        for (flags in listOf(read or write, read or persistable, write or persistable)) {
            assertThrows(ChrootHostDirectories.MissingGrant::class.java) { ChrootHostDirectories.checkPickerFlags(false, flags) }
        }
        val original = directory("Notes", 61)
        val draft = ChrootHostDirectoryDraft(listOf(original))
        for ((cause, reason) in listOf(ChrootHostDirectories.MissingGrant() to R.string.container_chroot_host_grant_missing,
            SecurityException() to R.string.container_chroot_host_access_denied,
            ChrootHostDirectories.ReadOnlyVolume() to R.string.container_chroot_host_volume_read_only)) {
            draft.setWritable(original, true)
            draft.fail(requireNotNull(draft.pending), cause)
            assertEquals(reason, draft.error)
            assertNull(draft.pending)
            assertEquals(listOf(original), draft.directories)
            assertTrue(draft.freezeForSave(draft.directories).selected.isEmpty())
        }
    }

    @Test
    fun saveReviewIncludesOnlyAcceptedPickerEntriesStillPresentWithTheirExactIdentityAndMode() {
        val existing = directory("Phone", 71)
        val changed = existing.copy(inode = 72, readOnly = false)
        val second = directory("Notes", 73)
        val draft = ChrootHostDirectoryDraft(listOf(existing))
        fun review() = draft.freezeForSave(draft.directories)
        assertEquals(listOf(existing), review().existing)
        assertTrue(review().selected.isEmpty())
        draft.start(false)
        draft.accept(requireNotNull(draft.pending), changed, 10_123)
        assertEquals(R.string.container_chroot_host_list_invalid, draft.error)
        assertTrue(review().selected.isEmpty())
        draft.remove(existing)
        draft.start(false)
        val cancelled = requireNotNull(draft.pending)
        draft.finish(cancelled)
        draft.accept(cancelled, changed, 10_123)
        assertTrue(review().selected.isEmpty())
        draft.start(false)
        draft.accept(requireNotNull(draft.pending), changed, 10_123)
        draft.start(true)
        draft.accept(requireNotNull(draft.pending), second, 10_123)
        val frozen = review()
        assertEquals(listOf(changed, second), frozen.selected)
        assertTrue(draft.freezeForSave(emptyList()).selected.isEmpty())
        assertTrue(draft.freezeForSave(listOf(existing, changed.copy(readOnly = true))).selected.isEmpty())
        draft.remove(changed)
        assertEquals(listOf(second), review().selected)
        assertEquals(listOf(changed, second), frozen.selected)
    }

    @Test
    fun finalSaveRechecksOldGrantsAndStalenessAndNeverPersistsInitialFolders() {
        val original = directory("Phone", 71)
        val added = directory("Notes", 73, readOnly = false)
        val draft = ChrootHostDirectoryDraft(listOf(original))
        draft.start(false)
        draft.accept(requireNotNull(draft.pending), added, 10_123)
        val review = draft.freezeForSave(draft.directories)
        var calls = 0
        val persist: (List<ChrootHostDirectory>) -> Unit = { assertEquals(listOf(added), it); calls++ }
        assertEquals(R.string.container_chroot_summary_stale, review.persistIfCurrent({ false }, { error("unexpected check") }, persist))
        assertEquals(R.string.container_chroot_host_save_failed, review.persistIfCurrent({ true }, { throw SecurityException() }, persist))
        var current = true
        assertEquals(R.string.container_chroot_summary_stale, review.persistIfCurrent({ current }, { current = false }, persist))
        assertEquals(0, calls)
        assertEquals(R.string.container_chroot_host_save_failed, review.persistIfCurrent({ true }, {}, { throw SecurityException() }))
        assertNull(review.persistIfCurrent({ true }, { assertEquals(original, it) }, persist))
        current = true
        assertEquals(R.string.container_chroot_summary_stale, review.persistIfCurrent({ current }, {}, { current = false; persist(it) }))
        assertEquals(2, calls)
        draft.remove(added)
        assertNull(draft.freezeForSave(draft.directories).persistIfCurrent({ true }, { assertEquals(original, it) }, persist))
        assertEquals(2, calls)
    }

    @Test
    fun downloadedUbuntuAndDebianUseTheExplicitRuntimeWithoutImplicitInstanceCreation() {
        for (uri in listOf("file:///private/rootfs_images/ubuntu-base-arm64.tar.gz", "file:///private/rootfs_images/debian-arm64.tar.xz")) {
            val chroot = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, pickedUri = uri, args = emptyList()))
            assertTrue(chroot.isChroot)
            assertFalse(chroot.isBuiltin)
            assertEquals(RootfsSource.LocalFile(uri), chroot.rootfsSource)
            assertTrue(chroot.extraArgs.isEmpty())
            assertTrue(chroot.extraBindings.isEmpty())
            assertNull(chroot.chrootInstance)
            val proot = requireNotNull(build(runtime = LocalContainerRuntime.PROOT, pickedUri = uri, args = emptyList()))
            assertFalse(proot.isChroot)
            assertEquals(RootfsSource.LocalFile(uri), proot.rootfsSource)
            assertEquals(ContainerProfile.DEFAULT_PROOT_ARGS, proot.extraArgs)
            assertNull(proot.chrootInstance)
        }
    }

    @Test
    fun editingKeepsTheExactChrootInstanceRuntimeSourceAndCreationTime() {
        val original = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, pickedUri = "file:///private/rootfs_images/import_image"))
            .copy(id = "existing", chrootInstance = instance, createdAt = 400)
        val edited = requireNotNull(build(initial = original, runtime = LocalContainerRuntime.CHROOT, pickedUri = (original.rootfsSource as RootfsSource.LocalFile).uri))
        assertEquals(instance, edited.chrootInstance)
        assertEquals(original.rootfsSource, edited.rootfsSource)
        assertEquals(original.localRuntime, edited.localRuntime)
        assertEquals(400L, edited.createdAt)
        assertNull(build(initial = original, runtime = LocalContainerRuntime.PROOT, pickedUri = "file:///private/rootfs_images/import_image"))
        assertNull(build(initial = original, runtime = LocalContainerRuntime.CHROOT, pickedUri = "file:///private/rootfs_images/other_image"))
        assertNull(build(initial = original, mode = ExecutionMode.REMOTE_SSH, runtime = LocalContainerRuntime.CHROOT))
    }

    @Test
    fun existingProotCannotBeConvertedAndDefaultProotAndSshBehaviorArePreserved() {
        val imported = requireNotNull(build(pickedUri = "file:///private/rootfs_images/import_image", args = emptyList()))
        assertFalse(imported.isChroot)
        assertEquals(ContainerProfile.DEFAULT_PROOT_ARGS, imported.extraArgs)
        assertNull(build(initial = imported, runtime = LocalContainerRuntime.CHROOT, pickedUri = "file:///private/rootfs_images/import_image"))
        val builtin = requireNotNull(build(initial = ContainerProfile.BUILTIN_ALPINE))
        assertTrue(builtin.isBuiltin)
        assertEquals(ContainerProfile.BUILTIN_ALPINE.rootfsSource, builtin.rootfsSource)
        val ssh = requireNotNull(build(mode = ExecutionMode.REMOTE_SSH, runtime = LocalContainerRuntime.CHROOT))
        assertEquals(ExecutionMode.REMOTE_SSH, ssh.mode)
        assertEquals(RootfsSource.RemoteSsh("existing-channel", "/workspace"), ssh.rootfsSource)
        assertEquals(LocalContainerRuntime.PROOT, ssh.localRuntime)
        assertNull(ssh.chrootInstance)
        assertTrue(ssh.extraArgs.isEmpty())
    }

    @Test
    fun unknownAndUnhealthyStatesNeverAppearAsInstalledStoppedOrReady() {
        val installed = LocalRuntimeState(instance, true, true, false, 0, 0, false)
        assertEquals(R.string.container_chroot_status_unauthorized, chrootStatusResource(installed, null))
        assertEquals(R.string.container_chroot_status_not_installed, chrootStatusResource(installed.copy(instance = null), null))
        assertEquals(R.string.container_chroot_status_active, chrootStatusResource(installed.copy(activeLaunches = 1), null))
        assertNotEquals(R.string.container_chroot_status_stopped, chrootStatusResource(installed.copy(busy = false, activeLaunches = 1, authorizedOwners = 1), null))
        assertEquals(R.string.container_chroot_status_unauthorized, chrootStatusResource(installed.copy(authorizedOwners = 1), null))
        assertEquals(R.string.container_chroot_status_busy, chrootStatusResource(installed.copy(busy = true), null))
        assertEquals(R.string.container_chroot_status_installing, chrootStatusResource(installed, ChrootInstanceAction.CREATE))
        assertEquals(R.string.container_chroot_status_cleanup, chrootStatusResource(installed, ChrootInstanceAction.STOP))
        assertEquals(R.string.container_chroot_status_unknown, chrootStatusResource(installed.copy(recoveryRequired = true, activeLaunches = 1), null))
        assertEquals(R.string.container_chroot_status_unknown, chrootStatusResource(installed.copy(journalHealthy = false, authorizedOwners = 1), null))
    }

    @Test
    fun unpublishedInstallDoesNotSuggestRuntimeRepairOrAllowRemovalOfAnUnregisteredProfile() {
        val fresh = requireNotNull(build(runtime = LocalContainerRuntime.CHROOT, useBundled = true))
        val root = com.aicode.feature.agent.domain.root.RootAccessState(true, 7, "test-authority")
        val blocked = LocalRuntimeState(null, true, true, true, 0, 0, false, unpublishedInstall = true)
        assertEquals(R.string.container_chroot_status_unpublished, chrootStatusResource(blocked, null))
        assertEquals(R.string.container_chroot_status_unknown,
            chrootStatusResource(blocked.copy(unpublishedInstall = false, journalHealthy = false), null))
        assertEquals(R.string.container_chroot_status_installing,
            chrootStatusResource(blocked, ChrootInstanceAction.CREATE))
        ChrootInstanceAction.entries.forEach { assertFalse(it.isAvailable(fresh, blocked, root)) }
    }

    @Test
    fun newProfileIdentityUsesUuidAndDeepFreezesAllMutableFormCollections() {
        val bindings = mutableListOf("/selected:/workspace")
        val args = mutableListOf("--kill-on-exit")
        val env = mutableMapOf("SELECTED" to "value")
        val draft = requireNotNull(build(pickedUri = "file:///private/selected.tar.gz")).copy(
            extraBindings = bindings, extraArgs = args, env = env
        )
        val first = newContainerProfile(draft)
        val second = newContainerProfile(draft)
        assertNotEquals(first.id, second.id)
        assertEquals(first.id.removePrefix("custom-"), UUID.fromString(first.id.removePrefix("custom-")).toString())
        assertTrue(first.createdAt > 0)
        bindings.clear()
        args += "--changed"
        env["SELECTED"] = "changed"
        assertEquals(listOf("/selected:/workspace"), first.extraBindings)
        assertEquals(listOf("--kill-on-exit"), first.extraArgs)
        assertEquals(mapOf("SELECTED" to "value"), first.env)
    }

    @Test
    fun downloadedRequestPreservesSelectedRuntimeDiskVersionAndUriWithoutCreatingAnInstance() {
        val entry = ContainerImageEntry("debian-12", "Debian", "12", path = "unused")
        val record = DownloadedImageRecord(entry.id, "file:///private/rootfs_images/debian-12.15.tar.xz", "12.15")
        for (runtime in LocalContainerRuntime.entries) {
            val addition = downloadedContainerProfileAddition(entry, record, record.fileUri, runtime, "12.99")
            assertEquals(runtime, addition.profile.localRuntime)
            assertEquals(RootfsSource.LocalFile(record.fileUri), addition.profile.rootfsSource)
            assertTrue(addition.profile.name.contains("12.15"))
            assertFalse(addition.profile.name.contains("12.99"))
            assertEquals(record, addition.downloadedImage)
            assertFalse(addition.setAsDefault)
            assertNull(addition.profile.chrootInstance)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun downloadRequestRejectsAReplacedSourceInsteadOfUsingLatestUri() {
        val entry = ContainerImageEntry("debian-12", "Debian", "12", path = "unused")
        val record = DownloadedImageRecord(entry.id, "file:///private/replaced.tar.xz", "12.15")
        downloadedContainerProfileAddition(entry, record, "file:///private/selected.tar.xz", LocalContainerRuntime.CHROOT, null)
    }

    @Test
    fun addCreateLabelIsExplicitOnlyForNewChrootAtBothEntrancesNeverEditsOrProot() {
        assertEquals(R.string.container_chroot_add_and_create, containerProfileSubmitLabel(true, true))
        assertEquals(R.string.container_chroot_add_and_create, containerProfileSubmitLabel(true, true, download = true))
        assertEquals(R.string.common_save, containerProfileSubmitLabel(false, true))
        assertEquals(R.string.common_add, containerProfileSubmitLabel(true, false))
        assertEquals(R.string.container_download_import, containerProfileSubmitLabel(true, false, download = true))
        assertEquals(R.string.container_importing, containerProfileSubmitLabel(true, true, importing = true))
    }

    private fun build(
        initial: ContainerProfile? = null,
        mode: ExecutionMode = ExecutionMode.LOCAL_PROOT,
        runtime: LocalContainerRuntime = LocalContainerRuntime.PROOT,
        useBundled: Boolean = false,
        pickedUri: String? = null,
        args: List<String> = listOf("--kill-on-exit"),
        directories: List<ChrootHostDirectory>? = null,
        shareHostRoot: Boolean = initial?.shareHostRoot == true
    ) = buildContainerProfile(
        initial = initial, mode = mode, runtime = runtime, useBundledImage = useBundled,
        name = "example", shellPath = "/bin/sh", bindings = listOf("/outside:/mnt/outside"), args = args,
        env = mapOf("EXAMPLE" to "value"), pickedUri = pickedUri, selectedConnId = "existing-channel", remotePath = "/workspace",
        chrootHostDirectories = directories, hostDirectoryUid = if (directories == null) null else 10_123,
        shareHostRoot = shareHostRoot
    )
}
