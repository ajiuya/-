package com.aicode.feature.settings.domain.service

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KeyEntryDashboardRoutingTest {
    private val engine = mockk<CommandEngine>()
    private val workspace = mockk<WorkspaceRepository>()
    private val files = mockk<FileAccessProvider>()
    private val home = mockk<PathHomeResolver>()
    private val rotator = spyk(ProviderKeyRotator())
    private val commands = mutableListOf<String>()
    private val runner = ProviderDashboardRunner(engine, rotator, workspace, files, home)
    private val config = AIProviderConfig(
        id = "entry-dashboard", name = "Synthetic entry dashboard", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/root", defaultModel = "wire-model",
        multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18021/first"),
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18022/second")
        ),
        keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN, dashboardScriptPath = "entry-panel.sh",
        scriptParams = mapOf("route" to "{{PROVIDER_API_KEY}}|{{BASE_URL}}|{{MODEL}}")
    )

    @Before
    fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { home.aicodeRoot() } returns "/fixture/.aicode"
        every { workspace.currentPath() } returns "/fixture/workspace"
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            commands += firstArg<String>()
            CommandResult("{\"type\":\"AdaptiveCard\",\"body\":[]}", 0)
        }
    }

    @After
    fun release() {
        try {
            verify { files wasNot Called }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun currentSecondSameTokenEntryControlsEnvironmentAndPlaceholderWithoutAdvancingRotation() = runTest {
        assertEquals(config.apiKeys[0], rotator.activeEntry(config, "earlier"))
        assertEquals(config.apiKeys[1], rotator.activeEntry(config, "current"))
        repeat(3) { assertTrue(runner.runScript(config).isSuccess) }
        assertEquals(3, commands.size)
        commands.forEach { assertCommandEntry(it, config.apiKeys[1]) }
        verify(exactly = 3) { rotator.currentEntry(config) }
        verify(exactly = 2) { rotator.activeEntry(any(), any()) }
        assertEquals(config.apiKeys[0], rotator.activeEntry(config, "later"))
        assertEquals(config.apiKeys[1], rotator.activeEntry(config, "current"))
        coVerify(exactly = 3) {
            engine.runCommandSyncUnbounded(any(), projectPath = "/fixture/workspace", timeoutMs = 15_000L)
        }
    }

    @Test
    fun coldDashboardReadsFirstEntryWithoutAllocatingChatOrMovingRoundRobin() = runTest {
        repeat(3) { assertTrue(runner.runScript(config).isSuccess) }
        commands.forEach { assertCommandEntry(it, config.apiKeys[0]) }
        verify(exactly = 0) { rotator.activeEntry(any(), any()) }
        assertEquals(config.apiKeys[0], rotator.activeEntry(config, "first-chat"))
        assertEquals(config.apiKeys[1], rotator.activeEntry(config, "second-chat"))
    }

    @Test
    fun failedSecondEntryMovesDashboardToFirstAddressWithoutCoolingItsSameTokenSibling() = runTest {
        rotator.activeEntry(config, "earlier")
        rotator.activeEntry(config, "current")
        assertTrue(rotator.reportEntryFailure(config.id, "current", config.apiKeys[1].id) != null)
        assertTrue(runner.runScript(config).isSuccess)
        assertCommandEntry(commands.single(), config.apiKeys[0])
        assertEquals(config.apiKeys[0], rotator.currentEntry(config))
        assertEquals(config.apiKeys[0], rotator.activeEntry(config, "later"))
    }

    @Test
    fun reorderedSameTokenListKeepsCurrentEntryInsteadOfLookingUpItsFirstTokenMatch() = runTest {
        rotator.activeEntry(config, "earlier")
        rotator.activeEntry(config, "current")
        val reversed = config.copy(apiKeys = config.apiKeys.reversed())
        assertTrue(runner.runScript(reversed).isSuccess)
        assertCommandEntry(commands.single(), config.apiKeys[1])
        assertEquals(config.apiKeys[1], rotator.currentEntry(reversed))
    }

    @Test
    fun selectedSameTokenInvalidAddressFailsBeforeScriptExecution() = runTest {
        val invalid = config.copy(apiKeys = listOf(config.apiKeys[0], config.apiKeys[1].copy(baseUrl = "ftp://127.0.0.1/invalid")))
        rotator.activeEntry(invalid, "earlier")
        assertEquals(invalid.apiKeys[1], rotator.activeEntry(invalid, "current"))
        val result = runner.runScript(invalid)
        assertTrue(result.isFailure)
        assertEquals("Invalid provider key base URL", result.exceptionOrNull()?.message)
        assertTrue(commands.isEmpty())
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun disabledMultiKeyRestoresSingleTokenAndDefaultAddressForBothScriptFields() = runTest {
        rotator.activeEntry(config, "earlier")
        rotator.activeEntry(config, "current")
        assertTrue(runner.runScript(config.copy(multiKeyEnabled = false)).isSuccess)
        assertCommandEntry(commands.single(), ProviderKey("fake-single", baseUrl = config.baseUrl))
    }

    @Test
    fun sameTokenCurrentAddressAndPlaceholdersRemainShellEscaped() = runTest {
        val quoted = config.copy(apiKeys = listOf(
            ProviderKey("fake'quoted", baseUrl = "http://127.0.0.1:18021/first"),
            ProviderKey("fake'quoted", baseUrl = "http://127.0.0.1:18022/second?label=o'h")
        ))
        rotator.activeEntry(quoted, "earlier")
        rotator.activeEntry(quoted, "current")
        assertTrue(runner.runScript(quoted).isSuccess)
        assertCommandEntry(commands.single(), quoted.apiKeys[1])
    }

    private fun assertCommandEntry(command: String, entry: ProviderKey) {
        fun escaped(value: String) = "'" + value.replace("'", "'\\''") + "'"
        assertTrue(command.contains("AICODE_PROVIDER_API_KEY=${escaped(entry.value)}"))
        assertTrue(command.contains("AICODE_PROVIDER_BASE_URL=${escaped(entry.baseUrl)}"))
        assertTrue(command.contains("AICODE_KEY_ROUTE=${escaped("${entry.value}|${entry.baseUrl}|wire-model")}"))
        assertTrue(command.endsWith("bash \"/fixture/.aicode/scripts/entry-panel.sh\""))
    }
}
