package com.aicode.feature.agent.domain.workflow

import com.aicode.core.net.NetworkStatus
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.provider.ResponsesWebSocketOutcomeUnknownException
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.StreamIdleTimeoutException
import com.aicode.feature.agent.domain.provider.UnexpectedStreamEndException
import com.aicode.feature.settings.data.repository.StreamRecoverySettings
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.apkanalysis.domain.ApkTool
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamContinuationTest {
    private val settings = MutableStateFlow(StreamRecoverySettings(enabled = true))
    private val network = MutableStateFlow(NetworkStatus.Snapshot(isOnline = false))

    @Test
    fun changingDisplayMetadataDoesNotAuthorizeAnotherStartButReadingExistingOutputIsAllowed() {
        val call = ToolCall("old", "terminal", mapOf("action" to JsonPrimitive("start"), "command" to JsonPrimitive("build")))
        val changed = call.copy(id = "new", arguments = call.arguments + ("tool_title" to JsonPrimitive("other")))
        assertTrue(changed.repeatsAction(listOf(call)))
        val read = call.copy(arguments = mapOf("action" to JsonPrimitive("read"), "tab_id" to JsonPrimitive("term-1")))
        assertFalse(read.repeatsAction(listOf(read)))
    }

    @Test
    fun analysisQueriesRemainReadOnlyDuringContinuation() {
        for (name in setOf("runTests", "renameSymbol", "batchEdit", "structuredEdit")) {
            val write = ToolCall("action", name, emptyMap())
            assertTrue(name, write.repeatsAction(listOf(write)))
        }
        for (name in ApkTool.ids + ProjectTool.ids + com.aicode.feature.agent.domain.tool.engineeringReads + "loadTools") {
            val query = ToolCall("read", name, mapOf("path" to JsonPrimitive("~/workspace/demo.apk")))
            assertFalse(name, query.repeatsAction(listOf(query)))
        }
    }

    @Test
    fun onlyKnownTransportBreaksQualify() {
        assertTrue(IOException("stream was reset: CANCEL").isRecoverableStreamBreak())
        assertTrue(StreamIdleTimeoutException(300).isRecoverableStreamBreak())
        assertTrue(UnexpectedStreamEndException("missing terminal").isRecoverableStreamBreak())
        assertFalse(SSLHandshakeException("connection closed").isRecoverableStreamBreak())
        assertFalse(IOException("Canceled").isRecoverableStreamBreak())
        assertFalse(StreamApiException("rate_limit_error", "connection reset").isRecoverableStreamBreak())
        assertFalse(ResponsesWebSocketOutcomeUnknownException(IOException("connection closed")).isRecoverableStreamBreak())
    }

    @Test
    fun blockedNetworkCannotWakeContinuationAndTimeoutIsBounded() = runTest {
        var waits = 0
        val result = async { waitForContinuation(1, settings, network) { waits++ } }
        testScheduler.advanceTimeBy(2_000)
        network.value = NetworkStatus.Snapshot(blocked = true)
        testScheduler.advanceTimeBy(1_000)
        assertFalse(result.isCompleted)
        network.value = NetworkStatus.Snapshot()
        assertEquals(settings.value, result.await())
        assertEquals(1, waits)
        network.value = NetworkStatus.Snapshot(isOnline = false)
        assertNull(waitForContinuation(2, settings, network) { waits++ })
        assertEquals(63_000L, testScheduler.currentTime)
    }

    @Test
    fun childUsesItsOwnOptInIncludingDuringNetworkWait() = runTest {
        assertNull(waitForContinuation(1, settings, network, subagent = true) {})
        settings.value = StreamRecoverySettings(subagentsEnabled = true)
        assertNull(waitForContinuation(1, settings, network) {})
        var waits = 0
        val pending = async { waitForContinuation(1, settings, network, subagent = true) { waits++ } }
        testScheduler.runCurrent()
        assertEquals(1, waits)
        settings.value = StreamRecoverySettings(enabled = true)
        assertNull(pending.await())
        assertEquals(0L, testScheduler.currentTime)
        network.value = NetworkStatus.Snapshot()
        settings.value = StreamRecoverySettings(subagentsEnabled = true)
        assertEquals(settings.value, waitForContinuation(1, settings, network, subagent = true) {})
    }

    @Test
    fun stoppingOrDisablingWhileWaitingDoesNotSendAfterNetworkReturns() = runTest {
        var sends = 0
        suspend fun attempt() {
            waitForContinuation(1, settings, network) {}?.let { sends++ }
        }
        val stopped = async { attempt() }
        testScheduler.runCurrent()
        stopped.cancelAndJoin()
        val disabled = async { attempt() }
        testScheduler.runCurrent()
        settings.value = settings.value.copy(enabled = false)
        disabled.await()
        settings.value = StreamRecoverySettings(enabled = true, waitForNetwork = false)
        attempt()
        network.value = NetworkStatus.Snapshot()
        assertNull(waitForContinuation(4, settings, network) {})
        assertEquals(0, sends)
        assertEquals(0L, testScheduler.currentTime)
    }
}
