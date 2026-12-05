package com.aicode.feature.plugin.domain

import com.aicode.feature.plugin.data.PluginFiles
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginInstallAndEnableTest {
    @get:Rule val temporary = TemporaryFolder()
    private val id = "sample.plugin"
    private val root get() = File(temporary.root, "plugins")
    private fun manager() = PluginManager(root, File(temporary.root, "host/registry.json"))

    private suspend fun stage(manager: PluginManager, version: String = "1.0.0"): PluginPreview =
        (manager.preview(PluginCoreFixtures.archive(PluginCoreFixtures.manifest(version = version)).inputStream()) as PluginPreviewResult.Success).preview

    @Test fun explicitInstallationEnablesOnlyItsVerifiedRevisionAndRemainsDisabledAfterManualStop() = runBlocking<Unit> {
        val manager = manager()
        val events = mutableListOf<PluginLifecycleKind>()
        manager.registerLifecycleSink { events += it.kind; it.capture.checkCurrent() }
        val preview = stage(manager)
        manager.refresh()
        assertTrue(manager.plugins.value.isEmpty())
        assertTrue(events.isEmpty())

        val first = (manager.installAndEnable(preview.token) as PluginInstallResult.Success).plugin
        assertTrue(first.isActive)
        assertEquals(preview.contentHash, first.record.trustHash)
        assertEquals(first.record.installRevision, manager.capture(id)?.installRevision)
        assertEquals(listOf(PluginLifecycleKind.INSTALLED, PluginLifecycleKind.ENABLED), events)
        assertTrue(manager.installAndEnable(preview.token) is PluginInstallResult.Failure)
        assertTrue(manager().also { it.ensureLoaded() }.plugins.value.single().isActive)
        assertEquals(PluginOperationResult.Success, manager.disable(id))
        manager.refresh()
        assertNull(manager.capture(id))
        assertFalse(manager().also { it.ensureLoaded() }.plugins.value.single().isActive)

        val updated = (manager.installAndEnable(stage(manager, "1.1.0").token) as PluginInstallResult.Success).plugin
        assertTrue(updated.isActive)
        assertNotEquals(first.record.installRevision, updated.record.installRevision)
        assertEquals("1.1.0", updated.record.version)
    }

    @Test fun corruptStagingOrAStopAfterPreviewCannotReplaceOrReactivateAnInstallation() = runBlocking<Unit> {
        val manager = manager()
        val original = (manager.installAndEnable(stage(manager).token) as PluginInstallResult.Success).plugin
        val corrupt = stage(manager, "2.0.0")
        File(File(root, "staging").listFiles()!!.single(), "skills/hello.md").writeText("changed")
        val rejected = manager.installAndEnable(corrupt.token) as PluginInstallResult.Failure
        assertEquals(PluginErrorCode.CONTENT_CHANGED, rejected.errors.single().code)
        assertNull(rejected.installed)
        assertEquals(original.record.installRevision, manager.capture(id)?.installRevision)

        val stale = stage(manager, "2.0.0")
        assertEquals(PluginOperationResult.Success, manager.disable(id))
        val stopped = manager.installAndEnable(stale.token) as PluginInstallResult.Failure
        assertEquals(PluginErrorCode.STALE_CAPTURE, stopped.errors.single().code)
        assertNull(stopped.installed)
        assertEquals(original.record.installRevision, manager.plugins.value.single().record.installRevision)
        assertNull(manager.capture(id))
    }

    @Test fun stopBetweenCommitAndActivationLeavesTheNewRevisionInstalledAndSilent() = runBlocking<Unit> {
        val manager = manager()
        val preview = stage(manager)
        val events = mutableListOf<PluginLifecycleKind>()
        manager.registerLifecycleSink { events += it.kind }
        var interrupted = false
        var stop: Job? = null
        manager.registerSnapshotListener { snapshot ->
            if (!interrupted && snapshot.plugins.singleOrNull()?.status == PluginStatus.DISABLED) {
                interrupted = true
                stop = launch(start = CoroutineStart.UNDISPATCHED) { manager.disable(id) }
            }
        }.use {
            val result = manager.installAndEnable(preview.token) as PluginInstallResult.Failure
            stop!!.join()
            assertEquals(PluginErrorCode.STALE_CAPTURE, result.errors.single().code)
            assertEquals(preview.contentHash, result.installed?.record?.contentHash)
            assertFalse(requireNotNull(result.installed).isActive)
            assertNull(manager.capture(id))
            assertTrue(events.isEmpty())
        }
        assertFalse(manager().also { it.ensureLoaded() }.plugins.value.single().isActive)
    }

    @Test fun uninstallDuringTheFirstLifecycleEventCannotReportEnabledOrRunTheNextEvent() = runBlocking<Unit> {
        val manager = manager()
        val preview = stage(manager)
        val events = mutableListOf<PluginLifecycleKind>()
        manager.registerLifecycleSink { event ->
            events += event.kind
            if (event.kind == PluginLifecycleKind.INSTALLED) manager.uninstall(id)
        }
        val result = manager.installAndEnable(preview.token) as PluginInstallResult.Failure
        assertEquals(PluginErrorCode.STALE_CAPTURE, result.errors.single().code)
        assertNull(result.installed)
        assertNull(manager.capture(id))
        assertEquals(listOf(PluginLifecycleKind.INSTALLED, PluginLifecycleKind.UNINSTALLED), events)
    }

    @Test fun changedBytesAfterCommitFailTheActivationCheckBeforeAnyHookRuns() = runBlocking<Unit> {
        val manager = manager()
        val preview = stage(manager)
        val events = mutableListOf<PluginLifecycleKind>()
        manager.registerLifecycleSink { events += it.kind }
        manager.registerSnapshotListener { snapshot ->
            val plugin = snapshot.plugins.singleOrNull() ?: return@registerSnapshotListener
            if (!plugin.isActive) File(root, "installed/$id/${plugin.record.installRevision}/skills/hello.md").writeText("changed")
        }.use {
            val result = manager.installAndEnable(preview.token) as PluginInstallResult.Failure
            assertEquals(PluginErrorCode.CONTENT_CHANGED, result.errors.single().code)
            assertFalse(requireNotNull(result.installed).isActive)
            assertNull(manager.capture(id))
            assertTrue(events.isEmpty())
        }
    }

    @Test fun indexInstallationKeepsPublisherAndArchiveChecksAndUsesTheCatalogSourceWithoutUserInput() = runBlocking<Unit> {
        val manager = manager()
        val bytes = PluginCoreFixtures.archive()
        val origin = PluginInstallOrigin(PluginInstallOriginKind.INDEX, "index", "Catalog", "https://example.invalid/index.json", "https://example.com/sample/plugin")
        val expected = PluginPackageExpectation(id, "1.0.0", "sample", requireNotNull(origin.repository), PluginFiles.sha256(bytes))
        for (wrong in listOf(expected.copy(id = "other.plugin"), expected.copy(publisher = "other"),
            expected.copy(version = "2.0.0"), expected.copy(repository = "https://example.invalid/other/plugin"),
            expected.copy(archiveSha256 = "0".repeat(64)))) {
            val result = manager.preview(bytes.inputStream(), origin, wrong) as PluginPreviewResult.Failure
            assertEquals(PluginErrorCode.CONTENT_CHANGED, result.errors.single().code)
            assertTrue(manager.plugins.value.isEmpty())
        }
        val preview = (manager.preview(bytes.inputStream(), origin, expected) as PluginPreviewResult.Success).preview
        val installed = (manager.installAndEnable(preview.token) as PluginInstallResult.Success).plugin
        assertEquals(origin, installed.record.source)
        assertEquals(expected.archiveSha256, installed.record.archiveSha256)
        assertTrue(installed.isActive)
    }
}
