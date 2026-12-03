package com.aicode.feature.plugin.domain

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginThreeAxisManifestTest {
    @get:Rule val temporary = TemporaryFolder()
    private val runtime = """{"type":"javascript","entry":"main.js"}"""
    private val backend = """{"id":"remote","title":"Remote","handlers":{"fs":"fs","exec":"exec"}}"""
    private val workflow = """{"id":"agent","title":"Agent","handlers":{"startTurn":"start","cancelTurn":"cancel"}}"""
    private val sessions = """{"id":"history","title":"History","handlers":{"readMessages":"messages"}}"""
    private fun parse(contributions: String, withRuntime: Boolean = true) = PluginManifestParser.parse(PluginCoreFixtures.manifest(contributions, if (withRuntime) runtime else null))
    private fun rejected(contributions: String, code: PluginErrorCode = PluginErrorCode.FIELD_INVALID) {
        val result = parse(contributions) as ManifestParseResult.Failure
        assertEquals(code, result.errors.first().code)
    }

    @Test fun threeAxesLoadTogetherAndRetainAllSixExistingSessionCallbacks() {
        val legacy = """"sessionSources":[{"id":"legacy","title":"Legacy","handlers":{"listSessions":"list","readSession":"read","sendMessage":"send","interruptSession":"interrupt","createSession":"create","refresh":"refresh"}}]"""
        val text = PluginCoreFixtures.manifest(""""executionBackends":[$backend],"workflows":[$workflow],"sessions":[$sessions],$legacy""", runtime)
        val manifest = PluginCoreFixtures.manifestValue(text)
        assertEquals(4, manifest.contributionCount)
        assertEquals(PluginExecutionBackendCapabilitiesRef(), manifest.executionBackends.single().capabilities)
        assertEquals(PluginSessionSourceHandlersRef("list", "read", "send", "interrupt", "create", "refresh"), manifest.sessionSources.single().handlers)
        val root = temporary.newFolder()
        PluginCoreFixtures.tree(root, text, mapOf("main.js" to ""))
        val content = (PluginContentLoader.load(root, manifest) as ContentLoadResult.Ok).content
        assertEquals("sample.plugin:remote", content.executionBackends.single().key)
        assertEquals("sample.plugin:agent", content.workflows.single().key)
        assertEquals("sample.plugin:history", content.externalSessions.single().key)
        assertSame(content.runtime, content.executionBackends.single().runtime)
        assertEquals(1, content.sessionSources.size)
    }

    @Test fun missingRuntimeAndEveryRequiredCapabilityHandlerAreRejected() {
        for ((axis, entry) in listOf("executionBackends" to backend, "workflows" to workflow, "sessions" to sessions)) {
            assertEquals(PluginErrorCode.FIELD_MISSING, (parse("\"$axis\":[$entry]", false) as ManifestParseResult.Failure).errors.first().code)
        }
        rejected("\"executionBackends\":[${backend.replace("\"fs\":\"fs\",", "")}]", PluginErrorCode.FIELD_MISSING)
        rejected("\"executionBackends\":[${backend.replace(",\"exec\":\"exec\"", "")}]", PluginErrorCode.FIELD_MISSING)
        rejected("\"executionBackends\":[${backend.replace("\"handlers\"", "\"capabilities\":{\"terminal\":true},\"handlers\"")}]", PluginErrorCode.FIELD_MISSING)
        for (capability in listOf("compaction", "titleGeneration")) {
            rejected("\"workflows\":[${workflow.replace("\"handlers\"", "\"capabilities\":{\"$capability\":true},\"handlers\"")}]", PluginErrorCode.FIELD_MISSING)
        }
    }

    @Test fun backendFalseCapabilitiesDoNotGrantOtherFieldsOrSnakeCaseAliases() {
        val empty = """{"id":"empty","title":"Empty","capabilities":{"filesystem":false,"command":false},"handlers":{}}"""
        assertTrue(parse("\"executionBackends\":[$empty]") is ManifestParseResult.Success)
        for (capability in listOf("fileWatch", "portForward")) {
            rejected("\"executionBackends\":[${backend.replace("\"handlers\"", "\"capabilities\":{\"$capability\":true},\"handlers\"")}]")
        }
        for (location in listOf("workspace_dir", "app_private_dir", "workspaceDir")) {
            rejected("\"executionBackends\":[${backend.replace("\"handlers\"", "\"capabilities\":{\"projectConfigLocation\":\"$location\"},\"handlers\"")}]")
        }
        rejected("\"executionBackends\":[${backend.replace("\"title\"", "\"name\"")}]", PluginErrorCode.UNSUPPORTED_FIELD)
        rejected("\"workflows\":[${workflow.replace("\"handlers\"", "\"capabilities\":{\"tools\":\"false\"},\"handlers\"")}]")
    }

    @Test fun eachAxisHasIndependentBoundAndSessionAliasesCannotCollide() {
        for ((axis, entry) in listOf("executionBackends" to backend, "workflows" to workflow, "sessions" to sessions)) {
            val entries = (0..32).map { entry.replaceFirst(Regex("\"id\":\"[^\"]+\""), "\"id\":\"item$it\"") }
            assertTrue(parse("\"$axis\":[${entries.take(32).joinToString(",")}]") is ManifestParseResult.Success)
            rejected("\"$axis\":[${entries.joinToString(",")}]")
            rejected("\"$axis\":[$entry,$entry]", PluginErrorCode.DUPLICATE_ID)
        }
        rejected(""""sessions":[$sessions],"sessionSources":[{"id":"HISTORY","title":"Old","handlers":{"listSessions":"list","readSession":"read"}}]""", PluginErrorCode.DUPLICATE_ID)
    }

    @Test fun installedContributionsStayDisabledUntilTrustAndOldCaptureDiesOnReenable() = runBlocking<Unit> {
        val manager = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "state/registry.json"))
        val text = PluginCoreFixtures.manifest(""""executionBackends":[$backend],"workflows":[$workflow],"sessions":[$sessions]""", runtime)
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(text, listOf("main.js" to byteArrayOf())))
        assertTrue(manager.executionBackends().isEmpty())
        assertTrue(manager.workflows().isEmpty())
        assertTrue(manager.externalSessions().isEmpty())
        val first = PluginCoreFixtures.activate(manager)
        assertEquals(1, manager.executionBackends().size)
        assertEquals(1, manager.workflows().size)
        assertEquals(1, manager.externalSessions().size)
        manager.disable(first.id)
        assertTrue(manager.externalSessions().isEmpty())
        PluginCoreFixtures.activate(manager)
        assertThrows(PluginCaptureException::class.java) { first.checkActive() }
        assertNotEquals(first.activationEpoch, manager.executionBackends().single().capture.activationEpoch)
    }
}
