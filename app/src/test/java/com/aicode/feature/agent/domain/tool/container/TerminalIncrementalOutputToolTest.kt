package com.aicode.feature.agent.domain.tool.container

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.ToolStreamEvent
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TerminalCloseResult
import com.aicode.feature.terminal.domain.TerminalTaskRecord
import com.aicode.feature.terminal.domain.TerminalTaskScope
import com.aicode.feature.terminal.domain.TerminalTaskStatus
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class TerminalIncrementalOutputToolTest {
    private val dispatcher = StandardTestDispatcher()
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "incremental-owner")
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = localizedContext(Locale.SIMPLIFIED_CHINESE)
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.v(any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkObject(FileLogger)
    }

    @Test
    fun fullSchemaDescribesTheBoundedSnapshotWithoutAddingCapabilities() {
        val fixture = fixture()
        val parameter = fixture.tool.parameters.getValue("full")
        assertEquals(ParameterType.BOOLEAN, parameter.type)
        assertFalse(parameter.required)
        assertTrue(parameter.description.contains("默认 false"))
        assertTrue(parameter.description.contains("有界"))
        assertEquals(setOf(ToolCapability.READ_WORKSPACE), fixture.tool.effectiveCapabilities(readArgs()))
        assertEquals(setOf(ToolCapability.READ_WORKSPACE), fixture.tool.effectiveCapabilities(args("read", "history_id" to HISTORY_ID)))
        assertTrue(fixture.provider.calls.isEmpty())
    }

    @Test
    fun startReadSendReadShareOneCursorAcrossBothPublicEntryPoints() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            assertEquals("started\n", output(invoke(fixture, entry, args("start", "command" to "fake-start"))))
            assertNoNew(invoke(fixture, entry.other()), "started\n")
            assertEquals("sent\n", output(invoke(fixture, entry.other(), args("send", "tab_id" to TAB, "input" to "fake-send"))))
            assertNoNew(invoke(fixture, entry), "started\nsent\n")
        }
    }

    @Test
    fun sendIncludesUnreadOutputThatArrivedBeforeSendingInput() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old\n")
            assertEquals("old\n", output(invoke(fixture, entry.other())))
            state.output = "old\nunread\n"
            val sent = invoke(fixture, entry, args("send", "tab_id" to TAB, "input" to "next", "submit" to false))
            assertEquals("unread\nsent\n", output(sent))
            assertTrue(fixture.provider.calls.contains("send:$TAB:next:false"))
            assertNoNew(invoke(fixture, entry.other()), "old\nunread\nsent\n")
        }
    }

    @Test
    fun sendWithoutAnEarlierReadReturnsAllAvailableOutput() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            fixture.provider.put(owner, "unread-before-send\n")
            assertEquals("unread-before-send\nsent\n", output(invoke(fixture, entry,
                args("send", "tab_id" to TAB, "input" to "next"))))
            assertNoNew(invoke(fixture, entry.other()), "unread-before-send\nsent\n")
        }
    }

    @Test
    fun startAlwaysReturnsTheFullSnapshotEvenWhenTheTabIdHasAnOlderCursor() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            fixture.provider.startOutput = "old-new"
            assertEquals("old-new", output(invoke(fixture, entry, args("start", "command" to "replacement"))))
            assertNoNew(invoke(fixture, entry.other()), "old-new")
        }
    }

    @Test
    fun fullReadReturnsAndMarksTheCurrentSnapshotIncludingUnreadGrowth() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old\n")
            assertEquals("old\n", output(invoke(fixture, entry.other())))
            state.output = "old\nnew\n"
            assertEquals("old\nnew\n", output(invoke(fixture, entry, readArgs("full" to true))))
            assertNoNew(invoke(fixture, entry.other()), "old\nnew\n")
            assertEquals("old\nnew\n", output(invoke(fixture, entry.other(), readArgs("full" to true))))
        }
    }

    @Test
    fun boundedSnapshotRolloverAndScreenRewriteUseTheSharedDeltaRules() = runTest(dispatcher) {
        val fixture = fixture()
        val state = fixture.provider.put(owner, "head:abc")
        assertEquals("head:abc", output(invoke(fixture, Entry.CONTEXT)))
        state.output = "abcXYZ"
        assertEquals("XYZ", output(invoke(fixture, Entry.STREAM)))
        state.output = "screen rewritten"
        assertEquals("screen rewritten", output(invoke(fixture, Entry.CONTEXT)))
        assertNoNew(invoke(fixture, Entry.STREAM), "screen rewritten")
    }

    @Test
    fun filterMatchesOnlyThisReadAndFullCanRevisitConsumedLines() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "keep old\r\nnoise\r\n")
            assertEquals(state.output, output(invoke(fixture, entry.other())))
            state.output = state.output + "keep new\nnoise last"
            assertEquals("keep new", output(invoke(fixture, entry, readArgs("filter" to "^keep"))))
            assertEquals("keep old\nkeep new", output(invoke(fixture, entry.other(),
                readArgs("full" to true, "filter" to "^keep"))))
            assertNoNew(invoke(fixture, entry), requireNotNull(state.output))
        }
    }

    @Test
    fun invalidFilterDoesNotReadOrConsumeThePendingSnapshot() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = "old-unread"
            val before = fixture.provider.calls.toList()
            assertError(invoke(fixture, entry, readArgs("filter" to "[")), "INVALID_REGEX")
            assertEquals(before, fixture.provider.calls)
            assertEquals("-unread", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun noMatchReportsThisReadsLineCountConsumesItAndAllowsFullReview() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "previous\n")
            assertEquals("previous\n", output(invoke(fixture, entry.other())))
            state.output = "previous\ninfo a\r\nwarn b\rerror c"
            val result = invoke(fixture, entry, readArgs("filter" to "MISSING"))
            assertEquals(context.getString(R.string.tool_terminal_filter_no_matches, "MISSING", 3), text(result))
            assertNoNew(invoke(fixture, entry.other()), requireNotNull(state.output))
            assertEquals("warn b", output(invoke(fixture, entry, readArgs("filter" to "^warn", "full" to true))))
        }
    }

    @Test
    fun emptySnapshotDoesNotEraseTheLastDeliveredCursorAndEmptyFilterReadsZeroLines() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = ""
            assertEquals(context.getString(R.string.tool_terminal_empty_output, TAB), text(invoke(fixture, entry)))
            assertEquals(context.getString(R.string.tool_terminal_filter_no_matches, "^$", 0),
                text(invoke(fixture, entry.other(), readArgs("filter" to "^$"))))
            state.output = "old-new"
            assertEquals("-new", output(invoke(fixture, entry)))
        }
    }

    @Test
    fun nullAndThrowingReadsLeaveTheCursorAvailableForTheNextSuccessfulRead() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = null
            assertTrue(invoke(fixture, entry) is ToolResult.Error)
            state.output = "old-unread"
            fixture.provider.readFailure = IOException("capture failed")
            expectFailure(IOException::class.java) { invoke(fixture, entry) }
            fixture.provider.readFailure = null
            assertEquals("-unread", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun failedSendAndThrowingSendDoNotMarkUnreturnedOutput() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = "old-unread"
            fixture.provider.sendAccepted = false
            assertTrue(invoke(fixture, entry, args("send", "tab_id" to TAB, "input" to "no-send")) is ToolResult.Error)
            fixture.provider.sendAccepted = true
            fixture.provider.sendFailure = IOException("input failed")
            expectFailure(IOException::class.java) {
                invoke(fixture, entry, args("send", "tab_id" to TAB, "input" to "throw"))
            }
            fixture.provider.sendFailure = null
            assertEquals("-unread", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun failedAndUnauthorizedStartsLeaveTheExistingReadPositionUntouched() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = "old-unread"
            fixture.provider.startFailure = IOException("start failed")
            assertTrue(invoke(fixture, entry, args("start", "command" to "fail")) is ToolResult.Error)
            fixture.provider.startFailure = LocalRuntimeAuthorizationRequired()
            assertError(invoke(fixture, entry, args("start", "command" to "unauthorized")), "LOCAL_RUNTIME_AUTHORIZATION_REQUIRED")
            assertEquals("-unread", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun nullCaptureAfterSendingIsAnErrorAndDoesNotResetTheCursor() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            state.output = "old-unread"
            fixture.provider.onSend = { state.output = null }
            assertTrue(invoke(fixture, entry, args("send", "tab_id" to TAB, "input" to "send")) is ToolResult.Error)
            fixture.provider.onSend = null
            state.output = "old-unread-sent"
            assertEquals("-unread-sent", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun cancellationDuringStartOrSendCaptureDoesNotConsumeProgress() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            for (action in listOf("start", "send")) {
                val fixture = fixture()
                val state = fixture.provider.put(owner, "old")
                assertEquals("old", output(invoke(fixture, Entry.CONTEXT)))
                state.output = "old-unread"
                fixture.provider.startOutput = "old-unread"
                fixture.provider.startRunning = true
                fixture.provider.sendSuffix = "-sent"
                var delivered = false
                val capture = launch {
                    invoke(fixture, entry, captureArgs(action))
                    delivered = true
                }
                runCurrent()
                advanceTimeBy(200)
                runCurrent()
                capture.cancelAndJoin()
                assertFalse(delivered)
                assertEquals(if (action == "start") "-unread" else "-unread-sent", output(invoke(fixture, entry.other())))
            }
        }
    }

    @Test
    fun aProgressCollectorFailureDoesNotConsumeStartOrSendOutput() = runTest(dispatcher) {
        for (action in listOf("start", "send")) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, Entry.CONTEXT)))
            state.output = "old-unread"
            fixture.provider.startOutput = "old-unread"
            fixture.provider.sendSuffix = "-sent"
            var sawProgress = false
            expectFailure(IOException::class.java) {
                fixture.tool.executeStream(captureArgs(action), agentContext()).collect {
                    if (it is ToolStreamEvent.Progress) {
                        sawProgress = true
                        throw IOException("progress delivery failed")
                    }
                }
            }
            assertTrue(sawProgress)
            assertEquals(if (action == "start") "-unread" else "-unread-sent", output(invoke(fixture, Entry.CONTEXT)))
        }
    }

    @Test
    fun failedCompletedDeliveryDoesNotConsumeReadFullFilterStartOrSend() = runTest(dispatcher) {
        val requests = listOf(
            readArgs(),
            readArgs("full" to true),
            readArgs("filter" to "unread"),
            readArgs("full" to true, "filter" to "MISSING"),
            captureArgs("start"),
            captureArgs("send")
        )
        for (request in requests) {
            for (cancel in listOf(false, true)) {
                val fixture = fixture()
                val state = fixture.provider.put(owner, "old")
                assertEquals("old", output(invoke(fixture, Entry.CONTEXT)))
                state.output = "old-unread"
                fixture.provider.startOutput = "old-unread"
                fixture.provider.sendSuffix = "-sent"
                var completed = false
                val failure = if (cancel) CancellationException("completed cancelled") else IOException("completed failed")
                expectFailure(failure.javaClass) {
                    fixture.tool.executeStream(request, agentContext()).collect {
                        if (it is ToolStreamEvent.Completed) {
                            completed = true
                            throw failure
                        }
                    }
                }
                assertTrue(completed)
                val expected = if (request["action"] == JsonPrimitive("send")) "-unread-sent" else "-unread"
                assertEquals(expected, output(invoke(fixture, Entry.CONTEXT)))
            }
        }
    }

    @Test
    fun lateCompletedCommitCannotMoveTheCursorBackAfterANewerDeliveredRead() = runTest(dispatcher) {
        for (full in listOf(false, true)) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "base")
            assertEquals("base", output(invoke(fixture, Entry.CONTEXT)))
            state.output = "base-first"
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val earlier = launch {
                fixture.tool.executeStream(readArgs("full" to full), agentContext()).collect {
                    if (it is ToolStreamEvent.Completed) {
                        assertEquals(if (full) "base-first" else "-first", output(it.result))
                        entered.complete(Unit)
                        release.await()
                    }
                }
            }
            entered.await()
            state.output = "base-first-second"
            assertEquals("-first-second", output(invoke(fixture, Entry.CONTEXT)))
            release.complete(Unit)
            earlier.join()
            state.output = "base-first-second-third"
            assertEquals("-third", output(invoke(fixture, Entry.STREAM)))
        }
    }

    @Test
    fun cancellingASuspendedCompletedCollectorLeavesTheReadUnconsumed() = runTest(dispatcher) {
        val fixture = fixture()
        val state = fixture.provider.put(owner, "base")
        assertEquals("base", output(invoke(fixture, Entry.CONTEXT)))
        state.output = "base-unread"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reading = launch {
            fixture.tool.executeStream(readArgs("full" to true), agentContext()).collect {
                if (it is ToolStreamEvent.Completed) {
                    entered.complete(Unit)
                    release.await()
                }
            }
        }
        entered.await()
        reading.cancelAndJoin()
        assertEquals("-unread", output(invoke(fixture, Entry.CONTEXT)))
    }

    @Test
    fun cancellationWhileReturningFromMainDoesNotCommitPreparedOrdinaryResults() = runTest(dispatcher) {
        for (action in listOf("read", "start", "send")) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, Entry.CONTEXT)))
            state.output = "old-unread"
            fixture.provider.startOutput = "old-unread"
            fixture.provider.sendSuffix = "-sent"
            var readingJob: Job? = null
            var delivered = false
            fixture.provider.onRead = { readingJob!!.cancel(CancellationException("return cancelled")) }
            val reading = launch {
                readingJob = currentCoroutineContext()[Job]
                invoke(fixture, Entry.CONTEXT, if (action == "read") readArgs() else captureArgs(action))
                delivered = true
            }
            reading.join()
            assertTrue(reading.isCancelled)
            assertFalse(delivered)
            fixture.provider.onRead = null
            assertEquals(if (action == "send") "-unread-sent" else "-unread", output(invoke(fixture, Entry.STREAM)))
        }
    }

    @Test
    fun sourceInvalidationAfterSnapshotPreventsDeliveryAndDoesNotConsume() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            var valid = true
            val execution = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A") {
                if (!valid) throw CancellationException("source replaced")
            }
            val state = fixture.provider.put(owner, "old", execution = execution)
            assertEquals("old", output(invoke(fixture, entry.other(), execution = execution)))
            state.output = "old-unread"
            fixture.provider.onRead = { valid = false }
            expectFailure(CancellationException::class.java) {
                invoke(fixture, entry, readArgs("full" to true), execution = execution)
            }
            valid = true
            fixture.provider.onRead = null
            assertEquals("-unread", output(invoke(fixture, entry.other(), execution = execution)))
        }
    }

    @Test
    fun sourceAndAuthorizationAreRecheckedAfterCompletedDeliveryBeforeCommit() = runTest(dispatcher) {
        for (authorizationFailure in listOf(false, true)) {
            val fixture = fixture()
            var valid = true
            val execution = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A") {
                if (!valid) {
                    if (authorizationFailure) throw LocalRuntimeAuthorizationRequired()
                    throw CancellationException("source replaced during delivery")
                }
            }
            val state = fixture.provider.put(owner, "old", execution = execution)
            assertEquals("old", output(invoke(fixture, Entry.CONTEXT, execution = execution)))
            state.output = "old-unread"
            val failureClass = if (authorizationFailure) LocalRuntimeAuthorizationRequired::class.java else CancellationException::class.java
            expectFailure(failureClass) {
                withContext(execution) {
                    fixture.tool.executeStream(readArgs(), agentContext()).collect {
                        if (it is ToolStreamEvent.Completed) valid = false
                    }
                }
            }
            valid = true
            assertEquals("-unread", output(invoke(fixture, Entry.CONTEXT, execution = execution)))
        }
    }

    @Test
    fun equalTabIdsAreIsolatedByOwnerModeSourceIdentityAndTheAbsentContextNamespace() = runTest(dispatcher) {
        val fixture = fixture()
        val sibling = RuntimeOwner(RuntimeOwnerKind.AGENT, "sibling-owner")
        val executions = listOf(null,
            incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A"),
            incrementalExecution(ExecutionMode.REMOTE_SSH, "source-A"),
            incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-B"))
        for (caller in listOf(owner, sibling)) {
            for (execution in executions) {
                fixture.provider.put(caller, "same-snapshot", execution = execution)
                assertEquals("same-snapshot", output(invoke(fixture, Entry.CONTEXT, caller = caller, execution = execution)))
            }
        }
        for (caller in listOf(owner, sibling)) {
            for (execution in executions) {
                assertNoNew(invoke(fixture, Entry.STREAM, caller = caller, execution = execution), "same-snapshot")
            }
        }
    }

    @Test
    fun equivalentNewExecutionCapturesReuseTheSameSourceCursor() = runTest(dispatcher) {
        val fixture = fixture()
        val first = incrementalExecution(ExecutionMode.REMOTE_SSH, "same-source")
        val second = incrementalExecution(ExecutionMode.REMOTE_SSH, "same-source")
        fixture.provider.put(owner, "same-snapshot", execution = first)
        assertEquals("same-snapshot", output(invoke(fixture, Entry.STREAM, execution = first)))
        assertNoNew(invoke(fixture, Entry.CONTEXT, execution = second), "same-snapshot")
    }

    @Test
    fun listingPrunesOnlyTheCurrentOwnerAndExecutionSource() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val sibling = RuntimeOwner(RuntimeOwnerKind.AGENT, "sibling-owner")
            val source = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A")
            val other = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-B")
            val remote = incrementalExecution(ExecutionMode.REMOTE_SSH, "source-A")
            val scopes = listOf(owner to null, owner to source, owner to other, owner to remote, sibling to source)
            for ((caller, execution) in scopes) {
                fixture.provider.put(caller, "old", execution = execution)
                assertEquals("old", output(invoke(fixture, entry, caller = caller, execution = execution)))
            }
            fixture.provider.put(owner, "retained", id = "term-2", execution = source)
            assertEquals("retained", output(invoke(fixture, entry, args("read", "tab_id" to "term-2"), execution = source)))
            val removed = requireNotNull(fixture.provider.remove(owner, execution = source))
            assertTrue(invoke(fixture, entry, args("read"), execution = source) is ToolResult.Success)
            fixture.provider.restore(owner, removed, source)
            assertEquals("old", output(invoke(fixture, entry.other(), execution = source)))
            for ((caller, execution) in scopes.filter { it != (owner to source) }) {
                assertNoNew(invoke(fixture, entry.other(), caller = caller, execution = execution), "old")
            }
            assertEquals(context.getString(R.string.tool_terminal_no_new_output, "term-2", 1),
                text(invoke(fixture, entry.other(), args("read", "tab_id" to "term-2"), execution = source)))
        }
    }

    @Test
    fun listingSuspendedForHistoryDoesNotPruneANewlyDeliveredTabsCursor() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val execution = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.resolver.capture() } coAnswers {
                entered.complete(Unit)
                release.await()
                null
            }
            val listing = launch {
                assertTrue(invoke(fixture, entry, args("read"), execution = execution) is ToolResult.Success)
            }
            entered.await()
            assertEquals(listOf("list"), fixture.provider.calls)
            fixture.provider.put(owner, "delivered while listing waits", execution = execution)
            assertEquals("delivered while listing waits", output(invoke(fixture, entry.other(), execution = execution)))
            release.complete(Unit)
            listing.join()
            assertNoNew(invoke(fixture, entry, execution = execution), "delivered while listing waits")
            assertNoNew(invoke(fixture, entry.other(), execution = execution), "delivered while listing waits")
        }
    }

    @Test
    fun failedCloseAndUnknownCleanupKeepTheCursorWhenTheTabRemains() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            for (outcome in listOf("null", "throw", "UNKNOWN")) {
                val fixture = fixture()
                val state = fixture.provider.put(owner, "old")
                assertEquals("old", output(invoke(fixture, entry.other())))
                state.output = "old-unread"
                fixture.provider.removeOnClose = false
                when (outcome) {
                    "null" -> {
                        fixture.provider.closeResult = null
                        assertError(invoke(fixture, entry, args("close", "tab_id" to TAB)), "TERMINAL_NOT_FOUND")
                    }
                    "throw" -> {
                        fixture.provider.closeFailure = IOException("close failed")
                        expectFailure(IOException::class.java) { invoke(fixture, entry, args("close", "tab_id" to TAB)) }
                    }
                    else -> {
                        fixture.provider.closeResult = TerminalCloseResult(LocalRuntimeCleanup.UNKNOWN)
                        val closed = data(invoke(fixture, entry, args("close", "tab_id" to TAB))) as JsonObject
                        assertEquals(setOf("closed_tabs", "missing_tabs", "cleanup_status"), closed.keys)
                        assertEquals(JsonObject(mapOf(TAB to JsonPrimitive("UNKNOWN"))), closed["cleanup_status"])
                    }
                }
                assertEquals("-unread", output(invoke(fixture, entry.other())))
            }
        }
    }

    @Test
    fun actualRemovalClearsOnlyTheClosedScopeEvenIfTheCloseResultIsMissing() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            for (missingResult in listOf(false, true)) {
                val fixture = fixture()
                val source = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-A")
                val other = incrementalExecution(ExecutionMode.LOCAL_PROOT, "source-B")
                val state = fixture.provider.put(owner, "old", execution = source)
                fixture.provider.put(owner, "other", execution = other)
                assertEquals("old", output(invoke(fixture, entry.other(), execution = source)))
                assertEquals("other", output(invoke(fixture, entry.other(), execution = other)))
                if (missingResult) fixture.provider.closeResult = null
                val result = invoke(fixture, entry, args("close", "tab_id" to TAB), execution = source)
                if (missingResult) assertError(result, "TERMINAL_NOT_FOUND") else assertTrue(result is ToolResult.Success)
                fixture.provider.restore(owner, state, source)
                assertEquals("old", output(invoke(fixture, entry.other(), execution = source)))
                assertNoNew(invoke(fixture, entry.other(), execution = other), "other")
            }
        }
    }

    @Test
    fun confirmedDisappearanceDuringCaptureClearsTheOldCursor() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val state = fixture.provider.put(owner, "old")
            assertEquals("old", output(invoke(fixture, entry.other())))
            fixture.provider.onSend = { fixture.provider.remove(owner) }
            assertTrue(invoke(fixture, entry, args("send", "tab_id" to TAB, "input" to "last")) is ToolResult.Error)
            fixture.provider.restore(owner, state)
            assertEquals("oldsent\n", output(invoke(fixture, entry.other())))
        }
    }

    @Test
    fun emptyTaskDeltasPreserveUnknownKnownExitCleanupAndHistoryMetadata() = runTest(dispatcher) {
        for (entry in Entry.entries) {
            val fixture = fixture()
            val tab = TabInfo(TAB, "task", true, false, "fake", historyId = HISTORY_ID, historyError = "history_io_error",
                runtimeOwner = owner, taskStatus = "UNKNOWN", cleanupStatus = "PENDING", exitKnown = false)
            val state = fixture.provider.put(owner, "[command exited: 0]", task = tab)
            assertEquals("[command exited: 0]", output(invoke(fixture, entry.other())))
            val unknown = data(invoke(fixture, entry)) as JsonObject
            assertEquals(JsonPrimitive(""), unknown["output"])
            assertEquals(JsonPrimitive(false), unknown["running"])
            assertEquals(JsonPrimitive("UNKNOWN"), unknown["task_status"])
            assertEquals(JsonPrimitive(false), unknown["exit_known"])
            assertFalse(unknown.containsKey("exit_code"))
            assertEquals(JsonPrimitive("PENDING"), unknown["cleanup_status"])
            assertEquals(JsonPrimitive(HISTORY_ID), unknown["history_id"])
            assertEquals(JsonPrimitive("history_io_error"), unknown["history_error"])
            state.tab = tab.copy(taskStatus = "FINISHED", cleanupStatus = "COMPLETE", exitKnown = true, exitCode = 23)
            val finished = data(invoke(fixture, entry.other())) as JsonObject
            assertEquals(JsonPrimitive(""), finished["output"])
            assertEquals(JsonPrimitive("FINISHED"), finished["task_status"])
            assertEquals(JsonPrimitive(true), finished["exit_known"])
            assertEquals(JsonPrimitive(23), finished["exit_code"])
            assertEquals(JsonPrimitive("COMPLETE"), finished["cleanup_status"])
            assertEquals(JsonPrimitive(HISTORY_ID), finished["history_id"])
            assertEquals(JsonPrimitive("history_io_error"), finished["history_error"])
        }
    }

    @Test
    fun repeatedArchivedReadsUseTheFullReadOnlyRecordWithoutConsumingLiveOutput() = runTest(dispatcher) {
        val fixture = fixture()
        val historyScope = TerminalTaskScope("profile", "a".repeat(64), "/rootfs", "rootfs:inode", "/workspace", "workspace:inode")
        val raw = "INFO saved\nERROR saved\n[command exited: 0]"
        val record = TerminalTaskRecord(HISTORY_ID, "term-$HISTORY_ID", "saved", owner.scopeId, historyScope,
            startedAt = 100L, updatedAt = 200L, status = TerminalTaskStatus.UNKNOWN, output = raw, outputRevision = 1L)
        fixture.files.records[HISTORY_ID] = record
        fixture.historyScope = historyScope
        val state = fixture.provider.put(owner, "live", id = "term-$HISTORY_ID")
        val liveRead = args("read", "tab_id" to "term-$HISTORY_ID")
        assertEquals("live", output(invoke(fixture, Entry.CONTEXT, liveRead)))
        state.output = "live-unread"
        val before = fixture.provider.calls.toList()
        fixture.provider.readFailure = IOException("live provider must not be touched")
        for (entry in Entry.entries) {
            for (full in listOf(false, true)) {
                val archived = data(invoke(fixture, entry, args("read", "history_id" to HISTORY_ID, "full" to full))) as JsonObject
                assertEquals(JsonPrimitive(raw), archived["output"])
                assertEquals(JsonPrimitive(true), archived["read_only"])
                assertEquals(JsonPrimitive("UNKNOWN"), archived["status"])
                assertFalse(archived.containsKey("running"))
                assertFalse(archived.containsKey("exit_code"))
                assertEquals("ERROR saved", output(invoke(fixture, entry,
                    args("read", "history_id" to HISTORY_ID, "full" to full, "filter" to "^ERROR"))))
            }
        }
        assertEquals(before, fixture.provider.calls)
        assertEquals(record, fixture.files.records[HISTORY_ID])
        assertFalse(fixture.files.calls.any { it.startsWith("write:") || it.startsWith("delete:") })
        fixture.provider.readFailure = null
        assertEquals("-unread", output(invoke(fixture, Entry.STREAM, liveRead)))
    }

    @Test
    fun resourcePromptsResolveInBothLanguagesAndTheToolUsesTheirFormatting() = runTest(dispatcher) {
        val translated = mutableListOf<List<String>>()
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH)) {
            val localized = localizedContext(locale)
            val fixture = fixture(localized)
            val state = fixture.provider.put(owner, "line 1\nline 2")
            assertEquals(state.output, output(invoke(fixture, Entry.CONTEXT)))
            val unchanged = text(invoke(fixture, Entry.STREAM))
            assertEquals(localized.getString(R.string.tool_terminal_no_new_output, TAB, 2), unchanged)
            state.output = ""
            val empty = text(invoke(fixture, Entry.CONTEXT))
            assertEquals(localized.getString(R.string.tool_terminal_empty_output, TAB), empty)
            state.output = "fresh\r\nlines"
            val noMatch = text(invoke(fixture, Entry.STREAM, readArgs("filter" to "MISSING")))
            assertEquals(localized.getString(R.string.tool_terminal_filter_no_matches, "MISSING", 2), noMatch)
            assertTrue(unchanged.contains(TAB) && unchanged.contains("2") && unchanged.contains("full=true"))
            assertTrue(empty.contains(TAB))
            assertTrue(noMatch.contains("MISSING") && noMatch.contains("2") && noMatch.contains("full=true"))
            translated += listOf(unchanged, empty, noMatch)
        }
        translated[0].zip(translated[1]).forEach { (chinese, english) -> assertNotEquals(chinese, english) }
    }

    private fun fixture(context: Context = this.context) = TerminalIncrementalOutputFixture(context, dispatcher)

    private suspend fun invoke(
        fixture: TerminalIncrementalOutputFixture,
        entry: Entry,
        request: Map<String, JsonElement> = readArgs(),
        caller: RuntimeOwner = owner,
        execution: WorkspaceExecutionContext? = null
    ): ToolResult {
        suspend fun call(): ToolResult = when (entry) {
            Entry.CONTEXT -> fixture.tool.executeWithContext(request, agentContext(caller))
            Entry.STREAM -> {
                val events = fixture.tool.executeStream(request, agentContext(caller)).toList()
                assertEquals(1, events.count { it is ToolStreamEvent.Completed })
                (events.last() as ToolStreamEvent.Completed).result
            }
        }
        return if (execution == null) call() else withContext(execution) { call() }
    }

    private fun agentContext(caller: RuntimeOwner = owner) = AgentContext(null, null, "/workspace", null, sessionId = caller.scopeId)

    private fun captureArgs(action: String): Map<String, JsonElement> = if (action == "start")
        args("start", "command" to "fake-start") else args("send", "tab_id" to TAB, "input" to "fake-send")

    private fun readArgs(vararg fields: Pair<String, Any>) = args("read", "tab_id" to TAB, *fields)

    private fun args(action: String, vararg fields: Pair<String, Any>): Map<String, JsonElement> =
        mapOf("action" to JsonPrimitive(action)) + fields.associate { (name, value) ->
            name to when (value) {
                is Boolean -> JsonPrimitive(value)
                is String -> JsonPrimitive(value)
                else -> error("Unsupported fixture argument")
            }
        }

    private fun data(result: ToolResult): JsonElement {
        assertTrue("Expected success, got $result", result is ToolResult.Success)
        return (result as ToolResult.Success).data
    }

    private fun output(result: ToolResult): String = data(result).let {
        if (it is JsonObject) it.getValue("output").jsonPrimitive.content else it.jsonPrimitive.content
    }

    private fun text(result: ToolResult): String {
        val value = data(result)
        assertTrue("Expected a plain text result, got $value", value is JsonPrimitive)
        return value.jsonPrimitive.content
    }

    private fun assertNoNew(result: ToolResult, snapshot: String) {
        assertEquals(context.getString(R.string.tool_terminal_no_new_output, TAB, snapshot.lineSequence().count()), text(result))
    }

    private fun assertError(result: ToolResult, code: String) {
        assertTrue("Expected $code, got $result", result is ToolResult.Error)
        assertEquals(code, (result as ToolResult.Error).code)
    }

    private suspend fun expectFailure(type: Class<out Throwable>, block: suspend () -> Unit) {
        var failure: Throwable? = null
        try { block() } catch (caught: Throwable) { failure = caught }
        if (failure == null) fail("Expected ${type.simpleName}")
        assertTrue("Expected ${type.simpleName}, got $failure", type.isInstance(failure))
    }

    private fun localizedContext(locale: Locale): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val configuration = Configuration(base.resources.configuration).apply { setLocale(locale) }
        return base.createConfigurationContext(configuration)
    }

    private enum class Entry {
        CONTEXT, STREAM;
        fun other(): Entry = if (this == CONTEXT) STREAM else CONTEXT
    }

    private companion object {
        const val TAB = "term-1"
        const val HISTORY_ID = "11111111-1111-4111-8111-111111111111"
    }
}
