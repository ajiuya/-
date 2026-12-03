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
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DashboardRunnerKeyRoutingTest {
    private val engine = mockk<CommandEngine>()
    private val workspace = mockk<WorkspaceRepository>()
    private val files = mockk<FileAccessProvider>()
    private val home = mockk<PathHomeResolver>()
    private val rotator = ProviderKeyRotator()
    private val commands = mutableListOf<String>()
    private val runner = ProviderDashboardRunner(engine, rotator, workspace, files, home)
    private val config = AIProviderConfig(
        id = "dashboard-fixture", name = "Synthetic provider", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/root", defaultModel = "fake-model",
        multiKeyEnabled = true,
        apiKeys = listOf(
            ProviderKey("fake-first", baseUrl = "https://first.example.test/a"),
            ProviderKey("fake-second", baseUrl = "https://second.example.test/b")
        ),
        keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
        dashboardScriptPath = "synthetic-panel.sh",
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
    fun environmentAndPlaceholdersUseTheCurrentKeyAndItsAddress() = runTest {
        assertEquals("fake-first", rotator.activeKey(config, "chat-first"))
        assertEquals("fake-second", rotator.activeKey(config, "chat-second"))

        assertTrue(runner.runScript(config).isSuccess)

        val command = commands.single()
        assertTrue(command.contains("AICODE_PROVIDER_API_KEY='fake-second'"))
        assertTrue(command.contains("AICODE_PROVIDER_BASE_URL='https://second.example.test/b'"))
        assertTrue(command.contains("AICODE_KEY_ROUTE='fake-second|https://second.example.test/b|fake-model'"))
        assertTrue(command.endsWith("bash \"/fixture/.aicode/scripts/synthetic-panel.sh\""))
        coVerify(exactly = 1) {
            engine.runCommandSyncUnbounded(any(), projectPath = "/fixture/workspace", timeoutMs = 15_000L)
        }
    }

    @Test
    fun repeatedDashboardReadsDoNotAdvanceRoundRobinOrBindAChat() = runTest {
        assertEquals("fake-first", rotator.activeKey(config, "chat-first"))
        repeat(3) { assertTrue(runner.runScript(config).isSuccess) }
        commands.forEach { assertTrue(it.contains("AICODE_PROVIDER_API_KEY='fake-first'")) }
        assertEquals("fake-second", rotator.activeKey(config, "new-chat"))
        assertEquals("fake-first", rotator.activeKey(config, "chat-first"))
    }

    @Test
    fun dashboardWithoutPriorChatUsesFirstUsableKey() = runTest {
        val snapshot = config.copy(apiKeys = listOf(ProviderKey("")) + config.apiKeys)
        assertTrue(runner.runScript(snapshot).isSuccess)
        assertTrue(commands.single().contains("AICODE_KEY_ROUTE='fake-first|https://first.example.test/a|fake-model'"))
        assertEquals("fake-first", rotator.activeKey(snapshot, "first-chat"))
    }

    @Test
    fun emptyOverrideUsesProviderDefaultForBothAddressFields() = runTest {
        val snapshot = config.copy(apiKeys = listOf(ProviderKey("fake-first", baseUrl = "  ")))
        assertTrue(runner.runScript(snapshot).isSuccess)
        assertTrue(commands.single().contains("AICODE_PROVIDER_BASE_URL='https://default.example.test/root'"))
        assertTrue(commands.single().contains("AICODE_KEY_ROUTE='fake-first|https://default.example.test/root|fake-model'"))
    }

    @Test
    fun disabledMultiKeyUsesSingleKeyAndDefaultAddressEvenAfterSelection() = runTest {
        rotator.activeKey(config, "first-chat")
        rotator.activeKey(config, "second-chat")
        assertTrue(runner.runScript(config.copy(multiKeyEnabled = false)).isSuccess)
        assertTrue(commands.single().contains("AICODE_KEY_ROUTE='fake-single|https://default.example.test/root|fake-model'"))
    }

    @Test
    fun addressAndParameterQuotesRemainShellEscaped() = runTest {
        val snapshot = config.copy(
            apiKeys = listOf(ProviderKey("fake'quoted", baseUrl = "https://route.example.test/api?label=o'h")),
            scriptParams = mapOf("route" to "{{PROVIDER_API_KEY}}|{{BASE_URL}}")
        )
        assertTrue(runner.runScript(snapshot).isSuccess)
        val command = commands.single()
        assertTrue(command.contains("AICODE_PROVIDER_API_KEY='fake'\\''quoted'"))
        assertTrue(command.contains("AICODE_PROVIDER_BASE_URL='https://route.example.test/api?label=o'\\''h'"))
        assertTrue(command.contains("AICODE_KEY_ROUTE='fake'\\''quoted|https://route.example.test/api?label=o'\\''h'"))
    }

    @Test
    fun invalidCurrentKeyAddressFailsBeforeExecutingScript() = runTest {
        val snapshot = config.copy(apiKeys = listOf(ProviderKey("fake-invalid", baseUrl = "ftp://invalid.example.test/")))
        val result = runner.runScript(snapshot)
        assertTrue(result.isFailure)
        assertEquals("Invalid provider key base URL", result.exceptionOrNull()?.message)
        assertTrue(commands.isEmpty())
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun absentScriptDoesNotExecuteAnyCommand() = runTest {
        assertTrue(runner.runScript(config.copy(dashboardScriptPath = " ")).isSuccess)
        assertTrue(commands.isEmpty())
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }
}
