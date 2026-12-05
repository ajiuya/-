package com.aicode.feature.plugin.presentation

import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginInstallOrigin
import com.aicode.feature.plugin.domain.PluginInstallOriginKind
import com.aicode.feature.plugin.domain.PluginInstallResult
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginPackageExpectation
import com.aicode.feature.plugin.domain.PluginPreviewResult
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginRepositoryConfirmationTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun manager() = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "host/registry.json"))

    @Test fun localInstallUsesPackageMetadataWithoutAnExternalSource() = runBlocking<Unit> {
        val manager = manager()
        val preview = (manager.preview(PluginCoreFixtures.archive().inputStream()) as PluginPreviewResult.Success).preview
        assertNull(preview.source.repository)
        val installed = (manager.installAndEnable(preview.token) as PluginInstallResult.Success).plugin
        assertTrue(installed.isActive)
        assertNull(installed.record.source.repository)
        assertEquals(preview.manifest.repository, installed.manifest?.repository)
    }

    @Test fun differentCatalogRepositoryStillRejectsThePackageBeforeActivation() = runBlocking<Unit> {
        val manager = manager()
        val origin = PluginInstallOrigin(PluginInstallOriginKind.INDEX, "catalog", "Catalog", "https://example.invalid/index.json",
            "https://example.invalid/other/plugin")
        val expected = PluginPackageExpectation("sample.plugin", "1.0.0", "sample", requireNotNull(origin.repository))
        val result = manager.preview(PluginCoreFixtures.archive().inputStream(), origin, expected) as PluginPreviewResult.Failure
        assertEquals(PluginErrorCode.CONTENT_CHANGED, result.errors.single().code)
        assertTrue(manager.plugins.value.isEmpty())
        assertNull(manager.capture("sample.plugin"))
    }
}
