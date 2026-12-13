package com.aicode.feature.settings.data.repository

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.chroot.openHostChrootEntry
import com.aicode.feature.agent.domain.root.RootMemoryDataStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChrootImportCopyTest {
    @get:Rule val temporary = TemporaryFolder()

    private inner class Fixture(installed: Boolean = false) {
        val files = temporary.newFolder()
        val images = File(files, "rootfs_images").apply { mkdir() }
        val id = "custom-${UUID.randomUUID()}"
        val image = File(images, "import_$id.gz").apply { writeText("private copy") }
        val store = RootMemoryDataStore()
        var beforeRecheck: () -> Unit = {}
        val repository = ContainerSettingsRepository(store, filesDir = files, openImportDirectory = { directory ->
            openHostChrootEntry(directory, true).also { pinned ->
                try { beforeRecheck() } catch (failure: Throwable) { pinned.close(); throw failure }
            }
        })
        val profile = ContainerProfile(id, "test", source(image), null, isBuiltin = false,
            createdAt = 1, localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = if (installed) ChrootInstance("0123456789abcdef01234567", 7, 8, 9) else null)

        fun source(file: File) = RootfsSource.LocalFile(file.toURI().toString())

        suspend fun prepare(value: ContainerProfile = profile): ContainerProfileSnapshot {
            repository.upsertCustomProfile(value)
            repository.setActiveProfile(value.id)
            return repository.captureProfileSnapshot()
        }

        suspend fun publishRemoval(snapshot: ContainerProfileSnapshot) {
            if (profile.chrootInstance != null) repository.publishChrootInstance(snapshot, profile, null)
            else repository.removeUninstalledChrootProfile(snapshot, profile) {}
        }
    }

    @Test fun onlyTheReviewedPrivateCopyIsRemovedAfterSuccessfulPublication() = runBlocking<Unit> {
        for (installed in listOf(false, true)) with(Fixture(installed)) {
            val original = File(files, "original.gz").apply { writeText("user original") }
            val download = File(images, "download_test.tar.gz").apply { writeText("download") }
            repository.upsertDownloadedImage(DownloadedImageRecord("test", source(download).uri))
            val before = prepare()
            val copy = checkNotNull(repository.reviewChrootImportCopy(before, profile))
            assertEquals("private copy", image.readText())
            repository.finishChrootRemoval(before, profile, copy) { error("not removed") }
            assertTrue(image.exists())
            publishRemoval(before)
            assertTrue(image.exists())
            repository.finishChrootRemoval(before, profile, copy) { assertEquals(ExecutionMode.LOCAL_PROOT, it) }
            assertFalse(image.exists())
            assertEquals("user original", original.readText())
            assertEquals("download", download.readText())
        }
    }

    @Test fun aDeletedDownloadCannotKeepAnUnrelatedImportButAChangedReferenceStillDoes() = runBlocking<Unit> {
        for (replaced in listOf(false, true)) with(Fixture()) {
            val previous = File(images, "download_previous_1_1000.tar.gz")
            val other = profile.copy(id = "other", rootfsSource = source(previous))
            repository.upsertCustomProfile(other)
            val before = prepare()
            val copy = checkNotNull(repository.reviewChrootImportCopy(before, profile))
            publishRemoval(before)
            if (replaced) Files.createSymbolicLink(previous.toPath(), image.toPath())
            repository.finishChrootRemoval(before, profile, copy) {}
            assertEquals(replaced, image.exists())
            assertEquals(listOf(other), repository.captureProfileSnapshot().profiles)
            if (replaced) assertEquals("private copy", previous.readText())
        }
    }

    @Test fun sharedPathsAliasesAndAmbiguousReferencesAreRetained() = runBlocking<Unit> {
        for (kind in listOf("same", "encoded", "alias", "download", "unreadable", "unknown")) with(Fixture()) {
            val uri = source(image).uri
            when (kind) {
                "download" -> repository.upsertDownloadedImage(DownloadedImageRecord("test", uri))
                "unreadable" -> store.edit { it[stringPreferencesKey("downloaded_images_json")] = "invalid" }
                else -> {
                    val reference = when (kind) {
                        "encoded" -> uri.replace("import_", "%69mport_")
                        "alias" -> source(Files.createSymbolicLink(File(images, "alias").toPath(), image.toPath()).toFile()).uri
                        "unknown" -> "not a URI"
                        else -> uri
                    }
                    repository.upsertCustomProfile(profile.copy(id = "other", localRuntime = LocalContainerRuntime.PROOT,
                        rootfsSource = RootfsSource.LocalFile(reference)))
                }
            }
            val before = prepare()
            assertNull(kind, repository.reviewChrootImportCopy(before, profile))
            publishRemoval(before)
            repository.finishChrootRemoval(before, profile, null) {}
            assertTrue(kind, image.isFile)
        }
    }

    @Test fun downloadsOriginalsWrongOwnersTraversalAndLinksAreNeverCandidates() = runBlocking<Unit> {
        for (kind in listOf("download", "wrong-id", "outside", "content", "query", "traversal", "directory", "file-link", "directory-link", "hardlink")) with(Fixture()) {
            val another = File(temporary.newFolder(), "rootfs_images").apply { mkdir() }
            val original = File(another, image.name).apply { writeText("original") }
            val candidate = when (kind) {
                "download" -> source(File(images, "download_$id.gz").apply { writeText("download") })
                "wrong-id" -> source(File(images, "import_another.gz").apply { writeText("another") })
                "outside" -> source(original)
                "content" -> RootfsSource.LocalFile("content://test${image.absolutePath}")
                "query" -> RootfsSource.LocalFile(source(image).uri + "?test")
                "traversal" -> source(File(images, "../rootfs_images/${image.name}"))
                "directory" -> source(File(images, "import_$id.xz").apply { mkdir() })
                "file-link" -> source(Files.createSymbolicLink(File(images, "import_$id.xz").toPath(), original.toPath()).toFile())
                "directory-link" -> {
                    Files.move(images.toPath(), File(files, "old").toPath())
                    Files.createSymbolicLink(images.toPath(), another.toPath())
                    source(image)
                }
                else -> {
                    Files.createLink(File(images, "other").toPath(), image.toPath())
                    source(image)
                }
            }
            val selected = profile.copy(rootfsSource = candidate)
            val before = prepare(selected)
            assertNull(kind, repository.reviewChrootImportCopy(before, selected))
            assertEquals("original", original.readText())
            assertTrue(kind, image.exists())
        }
    }

    @Test fun unavailableOrReplacedParentPreservesBothTheOriginalAndReplacement() = runBlocking<Unit> {
        for (replace in listOf(false, true)) with(Fixture()) {
            val before = prepare()
            val copy = checkNotNull(repository.reviewChrootImportCopy(before, profile))
            publishRemoval(before)
            val moved = File(files, "previous")
            var opened = false
            beforeRecheck = {
                opened = true
                if (!replace) throw IOException("directory unavailable")
                Files.move(images.toPath(), moved.toPath())
                assertTrue(images.mkdir())
                image.writeText("replacement")
            }
            repository.finishChrootRemoval(before, profile, copy) {}
            assertTrue(opened)
            assertEquals("private copy", File(if (replace) moved else images, image.name).readText())
            if (replace) assertEquals("replacement", image.readText())
        }
    }

    @Test fun failureReplacementAndLateReferencesPreserveTheFile() = runBlocking<Unit> {
        for (kind in listOf("failed", "replaced", "symlink", "hardlink", "modified", "late-reference", "late-download", "unreadable")) with(Fixture()) {
            val before = prepare()
            val copy = checkNotNull(repository.reviewChrootImportCopy(before, profile))
            if (kind == "failed") {
                store.failWrites = true
                assertTrue(runCatching { publishRemoval(before) }.exceptionOrNull() is IOException)
            } else publishRemoval(before)
            when (kind) {
                "replaced", "symlink" -> {
                    val previous = File(images, "previous")
                    Files.move(image.toPath(), previous.toPath())
                    if (kind == "replaced") image.writeText("private copy")
                    else Files.createSymbolicLink(image.toPath(), previous.toPath())
                }
                "hardlink" -> Files.createLink(File(images, "another").toPath(), image.toPath())
                "modified" -> image.writeText("different content")
                "late-reference" -> repository.upsertCustomProfile(profile.copy(id = "new"))
                "late-download" -> repository.upsertDownloadedImage(DownloadedImageRecord("test", source(image).uri))
                "unreadable" -> store.edit { it[stringPreferencesKey("downloaded_images_json")] = "invalid" }
            }
            repository.finishChrootRemoval(before, profile, copy) {}
            assertTrue(kind, image.exists())
        }
    }
}
