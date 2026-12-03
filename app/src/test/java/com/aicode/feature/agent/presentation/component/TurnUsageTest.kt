package com.aicode.feature.agent.presentation.component

import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 每轮任务的 token 合计口径（[computeTurnUsage]）：**1 轮 n 步求和**，只挂在轮末那条助手消息上。
 */
class TurnUsageTest {

    private fun user(id: String, ts: Long, marker: Boolean = false) = AgentUIMessage(
        id = id,
        role = MessageRole.USER,
        content = "hi",
        timestamp = ts,
        isCompactionMarker = marker
    )

    private fun assistant(
        id: String,
        ts: Long,
        input: Int = 0,
        output: Int = 0,
        cached: Int = 0,
        summary: Boolean = false
    ) = AgentUIMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        content = "ok",
        timestamp = ts,
        inputTokens = input,
        outputTokens = output,
        cachedInputTokens = cached,
        isContextSummary = summary
    )

    private fun tool(id: String, ts: Long) = AgentUIMessage(
        id = id,
        role = MessageRole.TOOL,
        content = "result",
        timestamp = ts,
        toolName = "Bash"
    )

    @Test
    fun sums_every_step_of_the_turn() {
        // 一轮三步（assistant → tool → assistant → tool → assistant）：用量是三条之和
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 1_000, output = 100, cached = 400),
            tool("t1", 3_000),
            assistant("a2", 4_000, input = 2_000, output = 200, cached = 900),
            tool("t2", 5_000),
            assistant("a3", 6_000, input = 3_000, output = 300, cached = 1_500)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertEquals(1, usage.size)
        // 中间步骤不单独挂统计
        assertNull(usage["a1"])
        assertNull(usage["a2"])
        val total = usage.getValue("a3")
        assertEquals(6_000, total.inputTokens)
        assertEquals(600, total.outputTokens)
        assertEquals(2_800, total.cachedInputTokens)
    }

    @Test
    fun each_turn_has_its_own_total() {
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 100, output = 10),
            user("u2", 3_000),
            assistant("a2", 4_000, input = 500, output = 50),
            tool("t1", 5_000),
            assistant("a3", 6_000, input = 700, output = 70)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertEquals(100, usage.getValue("a1").inputTokens)
        assertEquals(1_200, usage.getValue("a3").inputTokens)
        assertEquals(120, usage.getValue("a3").outputTokens)
    }

    @Test
    fun unfinished_turn_has_no_total() {
        val messages = listOf(user("u1", 1_000), assistant("a1", 2_000, input = 100))
        assertTrue(computeTurnUsage(messages, lastTurnFinished = false).isEmpty())
    }

    @Test
    fun compaction_summary_does_not_count_into_the_turn() {
        val messages = listOf(
            user("u1", 1_000),
            assistant("a1", 2_000, input = 100, output = 10),
            user("marker", 3_000, marker = true),
            assistant("summary", 3_001, input = 5_000, output = 500, summary = true),
            assistant("a2", 9_000, input = 200, output = 20)
        )
        val usage = computeTurnUsage(messages, lastTurnFinished = true)
        assertNull(usage["summary"])
        val total = usage.getValue("a2")
        assertEquals(300, total.inputTokens)
        assertEquals(30, total.outputTokens)
    }

    @Test
    fun backgroundNotificationDoesNotDiscardEarlierUsage() {
        val messages = listOf(user("u1", 1_000), assistant("a1", 2_000, input = 100),
            user("notice", 3_000).copy(isBackgroundNotification = true), assistant("a2", 4_000, input = 200))
        assertEquals(300, computeTurnUsage(messages, true).getValue("a2").inputTokens)
    }

    @Test
    fun measuredLeadingDurationDoesNotPretendLoadedTokensAreTheWholeTurn() {
        val messages = listOf(assistant("a1", 2_000, input = 100).copy(turnDurationMs = 3_000))
        assertTrue(computeTurnUsage(messages, true).isEmpty())
    }

    @Test
    fun assistant_without_a_preceding_user_message_has_no_total() {
        val messages = listOf(assistant("a1", 2_000, input = 100))
        assertTrue(computeTurnUsage(messages, lastTurnFinished = true).isEmpty())
    }

    private fun timedAssistant(
        id: String,
        ts: Long,
        output: Int,
        ttfb: Int? = 100,
        window: Int? = 1_000
    ) = assistant(id, ts, output = output).copy(ttfbMillis = ttfb, generationWindowMillis = window)

    @Test
    fun outputSpeedWeightsAllOutputCallsByTheirGenerationWindows() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("a1", 2_000, output = 100, ttfb = 8_000, window = 1_000),
            tool("t1", 90_000),
            timedAssistant("a2", 120_000, output = 300, ttfb = 20_000, window = 9_000)
                .copy(turnDurationMs = 119_000)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = true)

        assertEquals(setOf("a2"), usage.keys)
        assertEquals(400, usage.getValue("a2").outputTokens)
        assertEquals(40.0, requireNotNull(usage.getValue("a2").outputTokensPerSecond), 0.000001)
    }

    @Test
    fun anyOutputCallMissingTtfbOrGenerationWindowMakesTheWholeTurnSpeedUnknown() {
        for ((ttfb, window) in listOf(null to 1_000, 100 to null, null to null)) {
            for (incompleteFirst in listOf(true, false)) {
                val complete = timedAssistant("complete", 2_000, output = 100)
                val incomplete = timedAssistant("incomplete", 3_000, output = 200, ttfb = ttfb, window = window)
                val calls = if (incompleteFirst) listOf(incomplete, complete) else listOf(complete, incomplete)
                val usage = computeTurnUsage(listOf(user("u1", 1_000)) + calls, lastTurnFinished = true)

                assertEquals(300, usage.getValue(calls.last().id).outputTokens)
                assertNull(usage.getValue(calls.last().id).outputTokensPerSecond)
            }
        }
    }

    @Test
    fun negativeTtfbAndNonPositiveGenerationWindowsMakeOutputSpeedUnknown() {
        for ((ttfb, window) in listOf(-1 to 1_000, 0 to 0, 100 to -1)) {
            val messages = listOf(
                user("u1", 1_000),
                timedAssistant("complete", 2_000, output = 100),
                timedAssistant("invalid", 3_000, output = 200, ttfb = ttfb, window = window)
            )

            assertNull(computeTurnUsage(messages, true).getValue("invalid").outputTokensPerSecond)
        }
    }

    @Test
    fun zeroOutputCallsDoNotRequireTimingOrContributeGenerationWindows() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("missing", 2_000, output = 0, ttfb = null, window = null),
            timedAssistant("output", 3_000, output = 40, ttfb = 0, window = 2_000),
            timedAssistant("invalid", 4_000, output = 0, ttfb = -1, window = -1),
            timedAssistant("zero-tail", 5_000, output = 0, ttfb = 900, window = Int.MAX_VALUE)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = true)

        assertEquals(setOf("zero-tail"), usage.keys)
        assertEquals(40, usage.getValue("zero-tail").outputTokens)
        assertEquals(20.0, requireNotNull(usage.getValue("zero-tail").outputTokensPerSecond), 0.000001)
    }

    @Test
    fun turnWithoutAnyOutputCallHasUnknownSpeedEvenWithCompleteTiming() {
        val messages = listOf(user("u1", 1_000), timedAssistant("a1", 2_000, output = 0))

        assertNull(computeTurnUsage(messages, lastTurnFinished = true).getValue("a1").outputTokensPerSecond)
    }

    @Test
    fun unfinishedTurnDoesNotPublishSpeedAndKeepsThePreviousFinishedTurn() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("finished", 2_000, output = 30),
            user("u2", 3_000),
            timedAssistant("running", 4_000, output = 80, window = 2_000)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = false)

        assertEquals(setOf("finished"), usage.keys)
        assertEquals(30.0, requireNotNull(usage.getValue("finished").outputTokensPerSecond), 0.000001)
        assertNull(usage["running"])
    }

    @Test
    fun speedUsesLongSumsWhenOutputTokensAndWindowsExceedTheIntRange() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("a1", 2_000, output = Int.MAX_VALUE, window = Int.MAX_VALUE),
            timedAssistant("a2", 3_000, output = Int.MAX_VALUE, window = Int.MAX_VALUE - 1)
        )
        val expected = 4_294_967_294L * 1_000.0 / 4_294_967_293L

        assertEquals(expected, requireNotNull(computeTurnUsage(messages, true).getValue("a2").outputTokensPerSecond), 0.000000001)
    }

    @Test
    fun compactionMarkersSummariesAndFailuresDoNotSplitOrInvalidateSpeed() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("a1", 2_000, output = 100, window = 1_000),
            user("marker", 3_000, marker = true),
            assistant("summary", 3_001, output = 500, summary = true),
            assistant("failure", 3_002, output = 500).copy(isCompactionFailure = true),
            timedAssistant("a2", 4_000, output = 300, window = 9_000)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = true)

        assertEquals(setOf("a2"), usage.keys)
        assertEquals(400, usage.getValue("a2").outputTokens)
        assertEquals(40.0, requireNotNull(usage.getValue("a2").outputTokensPerSecond), 0.000001)
    }

    @Test
    fun backgroundNotificationsKeepAllOutputCallsInTheSameTurn() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("a1", 2_000, output = 100, window = 1_000),
            user("notice", 3_000).copy(isBackgroundNotification = true),
            timedAssistant("a2", 4_000, output = 300, window = 9_000)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = true)

        assertEquals(setOf("a2"), usage.keys)
        assertEquals(40.0, requireNotNull(usage.getValue("a2").outputTokensPerSecond), 0.000001)
    }

    @Test
    fun recoveryContinuationKeepsTheOriginalTurnAndUnrelatedInputStartsANewOne() {
        val messages = listOf(
            user("u1", 1_000),
            timedAssistant("a1", 2_000, output = 100, window = 1_000),
            user("resume", 3_000).copy(continuationOfMessageId = "u1"),
            timedAssistant("a2", 4_000, output = 300, window = 9_000),
            user("u2", 5_000),
            timedAssistant("a3", 6_000, output = 90, window = 3_000)
        )

        val usage = computeTurnUsage(messages, lastTurnFinished = true)

        assertEquals(setOf("a2", "a3"), usage.keys)
        assertEquals(400, usage.getValue("a2").outputTokens)
        assertEquals(40.0, requireNotNull(usage.getValue("a2").outputTokensPerSecond), 0.000001)
        assertEquals(90, usage.getValue("a3").outputTokens)
        assertEquals(30.0, requireNotNull(usage.getValue("a3").outputTokensPerSecond), 0.000001)
    }
}
