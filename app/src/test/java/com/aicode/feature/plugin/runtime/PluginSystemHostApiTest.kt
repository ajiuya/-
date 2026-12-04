package com.aicode.feature.plugin.runtime

import android.content.Context
import com.aicode.feature.agent.domain.shizuku.ShizukuCommandResult
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuOutputTooLargeException
import com.aicode.feature.plugin.domain.PluginCapability
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class PluginSystemHostApiTest {
    private val context = mockk<PluginInvocationContext>(relaxed = true)
    private val gateway = mockk<PluginHostGateway>()
    private val shizuku = mockk<ShizukuManager>()
    private val identity = ShizukuIdentity(2000, "approved-shell-connection")
    private val command = "printf fixture"
    private val params = buildJsonObject { put("command", command); put("timeout", 30) }
    private val api = PluginSystemHostApi(mockk<Context>(), Provider { gateway }, mockk(), mockk(), shizuku)

    private fun ready() {
        every { shizuku.accessSnapshot() } returns identity
        coEvery { gateway.requireCapability(context, PluginCapability.SHIZUKU) } returns Unit
        coEvery { gateway.authorize(context, "Shizuku", any(), PluginApprovalOperation.EXECUTE_COMMAND, command, any()) } returns Unit
    }

    @Test fun fullUtf8OutputKeepsItsMiddleLongLineCrLfAndNonzeroExit() = runBlocking {
        ready()
        val expected = "首\r\n" + "甲😀".repeat(30_000) + "MIDDLE-UNCHANGED\r\n" + "尾".repeat(30_000)
        coEvery { shizuku.runPluginCommandUnbounded(command, 30_000, identity) } returns ShizukuCommandResult(expected, 7)
        val result = api.call(context, "shizuku.exec", params) as kotlinx.serialization.json.JsonObject
        assertEquals(expected, result.getValue("output").jsonPrimitive.content)
        assertEquals(7, result.getValue("exitCode").jsonPrimitive.int)
        assertFalse(result.getValue("truncated").jsonPrimitive.boolean)
        coVerify(exactly = 1) { shizuku.runPluginCommandUnbounded(command, 30_000, identity) }
        coVerify(exactly = 0) { shizuku.runCommand(any(), any()) }
    }

    @Test fun approvalDoesNotReplaceTheCapturedConnectionWithANewShellIdentity() = runBlocking {
        ready()
        val changed = ShizukuIdentity(2000, "replacement-connection")
        var current = identity
        every { shizuku.accessSnapshot() } answers { current }
        coEvery { gateway.authorize(context, "Shizuku", any(), PluginApprovalOperation.EXECUTE_COMMAND, command, any()) } coAnswers {
            current = changed
        }
        val failure = IllegalStateException("Shizuku identity changed")
        coEvery { shizuku.runPluginCommandUnbounded(command, 30_000, identity) } throws failure
        assertSame(failure, runCatching { api.call(context, "shizuku.exec", params) }.exceptionOrNull())
        coVerify(exactly = 1) { shizuku.runPluginCommandUnbounded(command, 30_000, identity) }
        coVerify(exactly = 0) { shizuku.runPluginCommandUnbounded(any(), any(), changed) }
        coVerify(exactly = 0) { shizuku.runCommand(any(), any()) }
    }

    @Test fun rootConnectionIsRejectedBeforePluginApprovalOrExecution() = runBlocking {
        ready()
        every { shizuku.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        val failure = runCatching { api.call(context, "shizuku.exec", params) }.exceptionOrNull() as PluginHostException
        assertEquals("SHIZUKU_NOT_READY", failure.code)
        coVerify(exactly = 0) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { shizuku.runPluginCommandUnbounded(any(), any(), any()) }
    }

    @Test fun engineLimitFailureIsAnOutputTooLargeErrorInsteadOfTruncatedFalse() = runBlocking {
        ready()
        coEvery { shizuku.runPluginCommandUnbounded(command, 30_000, identity) } throws ShizukuOutputTooLargeException()
        val failure = runCatching { api.call(context, "shizuku.exec", params) }.exceptionOrNull() as PluginHostException
        assertEquals("OUTPUT_TOO_LARGE", failure.code)
        coVerify(exactly = 1) { shizuku.runPluginCommandUnbounded(command, 30_000, identity) }
        coVerify(exactly = 0) { shizuku.runCommand(any(), any()) }
    }
}
