package com.aicode.feature.agent.domain.container

import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteSftpFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import kotlinx.coroutines.CancellationException
import io.mockk.Runs
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RemoteSshEngineTest {
    private val connection = mockk<RemoteSshConnection>()
    private val command = mockk<Session.Command>(relaxed = true)
    private val engine = RemoteSshEngine(connection)

    @Before
    fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } just Runs
        every { FileLogger.v(any(), any()) } just Runs
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
        every { connection.isConnected() } returns true
        every { connection.gitCredentialEnvironmentPrefix(any()) } returns ""
        every { connection.startExecSession(any()) } returns command
        every { command.inputStream } returns ByteArrayInputStream(byteArrayOf())
        every { command.errorStream } returns ByteArrayInputStream(byteArrayOf())
        every { command.outputStream } returns ByteArrayOutputStream()
        every { command.exitStatus } returns 7
    }

    @After
    fun release() {
        try { verify(exactly = 0) { command.signal(any()) } }
        finally { unmockkObject(FileLogger) }
    }

    @Test
    fun syncPumpsStderrBeforeStdoutCanReachEofAndPreservesEveryLine() = runBlocking {
        val drained = CountDownLatch(1)
        val errors = (0 until 500).joinToString("\n", postfix = "\n") { "err-$it" }
        every { command.inputStream } returns object : InputStream() {
            override fun read(): Int {
                check(drained.await(3, TimeUnit.SECONDS)) { "stderr was not pumped concurrently" }
                return -1
            }
        }
        every { command.errorStream } returns object : ByteArrayInputStream(errors.toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, length).also { if (it < 0) drained.countDown() }
        }
        try {
            val result = engine.runCommandSyncWithExit("fake", null, 5_000)
            assertEquals(errors, result.output)
            assertEquals(7, result.exitCode)
            assertFalse(result.outputTruncated)
            verify(exactly = 1) { command.join() }
            verify(exactly = 1) { command.close() }
        } finally {
            drained.countDown()
        }
    }

    @Test
    fun streamingAlsoIncludesStderrAndKeepsEachStreamInOrder() = runBlocking {
        val stdoutRead = CountDownLatch(1)
        val stderrRead = CountDownLatch(1)
        fun gated(text: String, entered: CountDownLatch, other: CountDownLatch): InputStream =
            object : ByteArrayInputStream(text.toByteArray()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown()
                    check(other.await(3, TimeUnit.SECONDS)) { "other stream did not start" }
                    return super.read(bytes, offset, length)
                }
            }
        every { command.inputStream } returns gated("out-1\nout-2\n", stdoutRead, stderrRead)
        every { command.errorStream } returns gated("err-1\nerr-2\n", stderrRead, stdoutRead)
        try {
            val events = engine.runCommandStream("fake", null, 5_000).toList()
            val lines = events.filterIsInstance<CommandEvent.Line>().map { it.text }
            assertEquals(listOf("out-1", "out-2"), lines.filter { it.startsWith("out-") })
            assertEquals(listOf("err-1", "err-2"), lines.filter { it.startsWith("err-") })
            assertEquals(CommandEvent.Exit(7), events.last())
            verify(exactly = 1) { command.close() }
        } finally {
            stdoutRead.countDown()
            stderrRead.countDown()
        }
    }

    @Test
    fun bothStreamsAreBoundedPerLineAndSyncRetainsTheOutputCap() = runBlocking {
        val huge = "x".repeat(100_000) + "\n"
        every { command.inputStream } returns ByteArrayInputStream(huge.toByteArray())
        every { command.errorStream } returns ByteArrayInputStream("stderr-tail\n".toByteArray())
        val result = engine.runCommandSyncWithExit("fake", null, 5_000)
        assertTrue(result.outputTruncated)
        assertTrue(result.output.length < 41_000)
        assertTrue(result.output.contains("[该行输出过长，已截断]"))
    }

    @Test
    fun cancellingSyncClosesBothRawStreamsBeforeWaitingForReaders() = runBlocking {
        val stdout = BlockingInput()
        val stderr = BlockingInput()
        every { command.inputStream } returns stdout
        every { command.errorStream } returns stderr
        val job = launch(Dispatchers.IO) { engine.runCommandSyncWithExit("fake", null, 10_000) }
        try {
            assertTrue(withContext(Dispatchers.IO) { stdout.entered.await(3, TimeUnit.SECONDS) })
            assertTrue(withContext(Dispatchers.IO) { stderr.entered.await(3, TimeUnit.SECONDS) })
            withTimeout(3_000) { job.cancelAndJoin() }
            assertEquals(0L, stdout.closed.count)
            assertEquals(0L, stderr.closed.count)
            verify(exactly = 1) { command.close() }
        } finally {
            stdout.close()
            stderr.close()
            withContext(NonCancellable) { withTimeout(3_000) { job.cancelAndJoin() } }
        }
    }

    @Test
    fun cancellingStreamUnblocksBothPumpsWithoutEmittingAnExitEvent() = runBlocking {
        val stdout = BlockingInput()
        val stderr = BlockingInput()
        every { command.inputStream } returns stdout
        every { command.errorStream } returns stderr
        val events = mutableListOf<CommandEvent>()
        val job = launch(Dispatchers.IO) { engine.runCommandStream("fake", null, 10_000).collect { events += it } }
        try {
            assertTrue(withContext(Dispatchers.IO) { stdout.entered.await(3, TimeUnit.SECONDS) })
            assertTrue(withContext(Dispatchers.IO) { stderr.entered.await(3, TimeUnit.SECONDS) })
            withTimeout(3_000) { job.cancelAndJoin() }
            assertTrue(events.none { it is CommandEvent.Exit })
            assertEquals(0L, stderr.closed.count)
            verify(exactly = 1) { command.close() }
        } finally {
            stdout.close()
            stderr.close()
            withContext(NonCancellable) { withTimeout(3_000) { job.cancelAndJoin() } }
        }
    }

    @Test
    fun pumpFailureClosesTheOtherBlockedPumpAndPropagatesSyncFailure() = runBlocking {
        val stdout = BlockingInput()
        every { command.inputStream } returns stdout
        every { command.errorStream } returns object : InputStream() {
            override fun read(): Int {
                check(stdout.entered.await(3, TimeUnit.SECONDS))
                throw IOException("stderr failure")
            }
        }
        try {
            val failure = runCatching { engine.runCommandSyncWithExit("fake", null, 5_000) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(0L, stdout.closed.count)
            verify(exactly = 1) { command.close() }
        } finally {
            stdout.close()
        }
    }

    @Test
    fun timeoutCoversAStderrReadAfterStdoutEof() = runBlocking {
        val stderr = BlockingInput()
        every { command.errorStream } returns stderr
        try {
            val result = engine.runCommandSyncWithExit("fake", null, 100)
            assertNull(result.exitCode)
            assertTrue(result.output.contains("超时"))
            assertEquals(0L, stderr.closed.count)
            verify(exactly = 1) { command.close() }
        } finally {
            stderr.close()
        }
    }

    @Test
    fun timeoutRemainsActiveAfterBothEofsUntilExitStatusIsReadyEvenWhenIsOpenIsFalse() = runBlocking {
        val closed = CountDownLatch(1)
        every { command.isOpen } returns false
        every { command.close() } answers { closed.countDown() }
        every { command.join() } answers { check(closed.await(3, TimeUnit.SECONDS)) { "join lost watchdog" } }
        try {
            val result = engine.runCommandSyncWithExit("fake", null, 100)
            assertNull(result.exitCode)
            assertTrue(result.output.contains("超时"))
            verify(exactly = 1) { command.close() }
        } finally {
            closed.countDown()
        }
    }

    @Test
    fun streamingWatchdogAlsoCoversJoinAfterEof() = runBlocking {
        val closed = CountDownLatch(1)
        every { command.isOpen } returns false
        every { command.close() } answers { closed.countDown() }
        every { command.join() } answers { check(closed.await(3, TimeUnit.SECONDS)) { "join lost watchdog" } }
        try {
            val events = engine.runCommandStream("fake", null, 100).toList()
            assertEquals(CommandEvent.Exit(null), events.last())
            assertTrue(events.filterIsInstance<CommandEvent.Line>().any { it.text.contains("超时") })
            verify(exactly = 1) { command.close() }
        } finally {
            closed.countDown()
        }
    }

    @Test
    fun resourceCloseIsIdempotentAndOneCloseFailureDoesNotSkipOtherHandles() = runBlocking {
        val stdoutClosed = CountDownLatch(1)
        val stderrClosed = CountDownLatch(1)
        val stdinClosed = CountDownLatch(1)
        every { command.inputStream } returns object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() {
                stdoutClosed.countDown()
                throw IOException("stdout close")
            }
        }
        every { command.errorStream } returns object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { stderrClosed.countDown() }
        }
        every { command.outputStream } returns object : ByteArrayOutputStream() {
            override fun close() { stdinClosed.countDown() }
        }
        val resources = SshCommandResources(command)
        resources.close()
        resources.close()
        assertFalse(resources.closeAndAwait())
        assertFalse(resources.closeAndAwait())
        assertEquals(0L, stdoutClosed.count)
        assertEquals(0L, stderrClosed.count)
        assertEquals(0L, stdinClosed.count)
        verify(exactly = 1) { command.close() }
    }

    @Test
    fun syncAndStreamBothPrependTheSharedCredentialEnvironment() = runBlocking {
        val prefix = "export GIT_CONFIG_COUNT=1; export GIT_CONFIG_KEY_0='includeIf.gitdir:/workspace/.path'; "
        every { connection.gitCredentialEnvironmentPrefix(null) } returns prefix
        engine.runCommandSyncWithExit("git status", null, 5_000)
        engine.runCommandStream("git log", null, 5_000).toList()
        verify(exactly = 1) { connection.startExecSession(prefix + "git status") }
        verify(exactly = 1) { connection.startExecSession(prefix + "git log") }
        verify(exactly = 2) { connection.gitCredentialEnvironmentPrefix(null) }
    }

    @Test
    fun capturedExecutionUsesItsIdentityAndWorkspaceForSharedEnvironmentAndExec() = runBlocking {
        val identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
        val session = mockk<Session>(relaxed = true)
        val prefix = "export FIXTURE_SHARED_CONFIG=1; "
        val root = "/remote/workspace [literal]"
        val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "fixture", mockk(), null,
            RemoteSftpFileAccess.ExecutionSource(identity, root, RemoteAgentConfigProfile("fixture", 0))) {}
        every { identity.owner.startSession() } returns session
        every { connection.checkIdentity(identity) } just Runs
        every { connection.gitCredentialEnvironmentPrefix(identity) } returns prefix
        every { session.exec(any()) } returns command
        withContext(execution) {
            engine.runCommandSyncWithExit("git status", "/unrelated/current/path", 5_000)
        }
        verify(exactly = 1) { connection.gitCredentialEnvironmentPrefix(identity) }
        verify(exactly = 1) { session.exec(prefix + "cd '/remote/workspace [literal]' && git status") }
        verify(exactly = 0) { connection.startExecSession(any()) }
    }

    @Test
    fun expiredCapturedExecutionCannotObtainPrefixOrOpenANewExecChannel() = runBlocking {
        val identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
        val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "fixture", mockk(), null,
            RemoteSftpFileAccess.ExecutionSource(identity, "/workspace", RemoteAgentConfigProfile("fixture", 0))) {
            throw CancellationException("Workspace changed")
        }
        val observed = runCatching {
            withContext(execution) { engine.runCommandSyncWithExit("git status", "/workspace", 5_000) }
        }.exceptionOrNull()
        assertTrue(observed is CancellationException)
        verify(exactly = 0) { connection.gitCredentialEnvironmentPrefix(any()) }
        verify(exactly = 0) { connection.startExecSession(any()) }
    }

    @Test
    fun unboundedPreservesUtf8LongLineMiddleCrLfAndMissingFinalNewline() = runBlocking {
        val expected = "首\r\n" + "甲😀乙".repeat(40_000) + "完整中段\r\n" + "尾".repeat(30_000)
        every { command.inputStream } returns object : ByteArrayInputStream(expected.toByteArray(Charsets.UTF_8)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(length, 11))
        }
        val result = engine.runCommandSyncUnbounded("fake", null, 5_000)
        assertEquals(expected, result.output)
        assertEquals(7, result.exitCode)
        assertFalse(result.outputTruncated)
        verify(exactly = 1) { command.join() }
        verify(exactly = 1) { command.close() }
    }

    @Test
    fun unboundedStillDrainsStderrConcurrentlyAndPreservesItsNoLfTail() = runBlocking {
        val errors = "错😀\r\n".repeat(20_000) + "stderr-no-lf"
        val drained = CountDownLatch(1)
        every { command.inputStream } returns object : InputStream() {
            override fun read(): Int {
                check(drained.await(3, TimeUnit.SECONDS)) { "stderr was not pumped" }
                return -1
            }
        }
        every { command.errorStream } returns object : ByteArrayInputStream(errors.toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, length).also { if (it < 0) drained.countDown() }
        }
        try {
            val result = engine.runCommandSyncUnbounded("fake", null, 5_000)
            assertEquals(errors, result.output)
            assertEquals(7, result.exitCode)
            assertFalse(result.outputTruncated)
        } finally {
            drained.countDown()
        }
    }

    @Test
    fun unboundedOverflowCannotClaimThatOutputIsComplete() = runBlocking {
        every { command.inputStream } returns ByteArrayInputStream(ByteArray(MAX_UNBOUNDED_CHARS + 1) { 'a'.code.toByte() })
        val result = engine.runCommandSyncUnbounded("fake", null, 5_000)
        assertTrue(result.outputTruncated)
        assertTrue(result.output.contains("输出过长"))
        assertEquals(7, result.exitCode)
    }

    @Test
    fun cancellingUnboundedClosesBothPumpsWithoutRetryingTheCommand() = runBlocking {
        val stdout = BlockingInput()
        val stderr = BlockingInput()
        every { command.inputStream } returns stdout
        every { command.errorStream } returns stderr
        val job = launch(Dispatchers.IO) { engine.runCommandSyncUnbounded("fake", null, 10_000) }
        try {
            assertTrue(withContext(Dispatchers.IO) { stdout.entered.await(3, TimeUnit.SECONDS) })
            assertTrue(withContext(Dispatchers.IO) { stderr.entered.await(3, TimeUnit.SECONDS) })
            withTimeout(3_000) { job.cancelAndJoin() }
            assertEquals(0L, stdout.closed.count)
            assertEquals(0L, stderr.closed.count)
            verify(exactly = 1) { connection.startExecSession("fake") }
            verify(exactly = 1) { command.close() }
        } finally {
            stdout.close()
            stderr.close()
            withContext(NonCancellable) { withTimeout(3_000) { job.cancelAndJoin() } }
        }
    }

    @Test
    fun cancellationCallerIsNotHeldByABlockedChannelCloseAndKeepsItsOriginalCause() = runBlocking {
        val stdout = InterruptibleInput()
        val close = BlockingCall()
        val rawClosed = CountDownLatch(1)
        val observed = CompletableDeferred<Throwable?>()
        val cause = SyntheticCancellation("caller cancelled").apply { initCause(IOException("fixture cancellation cause")) }
        every { command.inputStream } returns stdout
        every { command.isOpen } returns true
        every { command.close() } answers { close.block() }
        every { command.outputStream } returns object : ByteArrayOutputStream() {
            override fun close() { rawClosed.countDown() }
        }
        val call = launch(Dispatchers.IO) {
            observed.complete(runCatching { engine.runCommandSyncWithExit("cancel-close", null, 10_000) }.exceptionOrNull())
        }
        val cancelReturned = CompletableDeferred<Unit>()
        var cancelling: Job? = null
        try {
            await(stdout.read.entered)
            cancelling = launch(Dispatchers.IO) {
                try { call.cancel(cause) } finally { cancelReturned.complete(Unit) }
            }
            withTimeout(3_000) { cancelReturned.await() }
            await(close.entered)
            assertEquals(1L, close.release.count)
            await(stdout.read.interrupted)
            withTimeout(3_000) { call.join() }
            assertSame(cause, withTimeout(3_000) { observed.await() })
            assertEquals(1L, rawClosed.count)
            verify(exactly = 0) { command.signal(any()) }
            verify(exactly = 1) { connection.startExecSession("cancel-close") }
            coVerify(exactly = 0) { connection.disconnect() }
        } finally {
            close.release.countDown()
            stdout.close()
            withContext(NonCancellable) {
                withTimeout(3_000) {
                    call.cancelAndJoin()
                    cancelling?.cancelAndJoin()
                }
                await(rawClosed)
            }
        }
    }

    @Test
    fun cancellingJoinInterruptsWrappedIoFailureWithoutAnExitOrAnErrorEvent() = runBlocking {
        val join = InterruptibleCall()
        val cleanupJoin = BlockingCall()
        val joins = AtomicInteger()
        val rawClosed = CountDownLatch(1)
        val observed = CompletableDeferred<Throwable?>()
        val events = CopyOnWriteArrayList<CommandEvent>()
        val cause = SyntheticCancellation("cancel join").apply { initCause(IOException("join cancellation cause")) }
        every { command.isOpen } returns true
        every { command.join() } answers {
            if (joins.incrementAndGet() == 1) join.block() else cleanupJoin.block()
        }
        every { command.outputStream } returns object : ByteArrayOutputStream() {
            override fun close() { rawClosed.countDown() }
        }
        val call = launch(Dispatchers.IO) {
            observed.complete(runCatching {
                engine.runCommandStream("cancel-join", null, 10_000).collect { events += it }
            }.exceptionOrNull())
        }
        try {
            await(join.entered)
            call.cancel(cause)
            await(join.interrupted)
            await(cleanupJoin.entered)
            withTimeout(3_000) { call.join() }
            assertSame(cause, withTimeout(3_000) { observed.await() })
            assertTrue(events.none { it is CommandEvent.Exit })
            assertTrue(events.filterIsInstance<CommandEvent.Line>().none { it.text.contains("命令执行异常") })
            assertEquals(1L, rawClosed.count)
            verify(exactly = 0) { command.signal(any()) }
            verify(exactly = 1) { command.close() }
            verify(exactly = 2) { command.join() }
            verify(exactly = 1) { connection.startExecSession("cancel-join") }
            coVerify(exactly = 0) { connection.disconnect() }
        } finally {
            join.release.countDown()
            cleanupJoin.release.countDown()
            withContext(NonCancellable) {
                withTimeout(3_000) { call.cancelAndJoin() }
                await(rawClosed)
            }
        }
    }

    @Test
    fun sourceCancellationInterruptsSilentReadWithoutClosingSharedConnectionOrRestarting() = runBlocking {
        for (path in CommandPath.entries) {
            val source = Job()
            val sourceCause = SyntheticCancellation("captured source revoked").apply { initCause(IOException("source cause")) }
            val identity = RemoteConnectionIdentity(mockk(relaxed = true), "/home/source")
            val session = mockk<Session>(relaxed = true)
            val execution = WorkspaceExecutionContext(
                ExecutionMode.REMOTE_SSH, "source", mockk(), null,
                RemoteSftpFileAccess.ExecutionSource(identity, "/workspace", RemoteAgentConfigProfile("source", 0)),
                cancellationJob = source
            ) {}
            val stdout = InterruptibleInput()
            val close = BlockingCall()
            val sourceCancelReturned = CompletableDeferred<Unit>()
            val rawClosed = CountDownLatch(1)
            val observed = CompletableDeferred<Throwable?>()
            val events = CopyOnWriteArrayList<CommandEvent>()
            every { identity.owner.startSession() } returns session
            every { connection.checkIdentity(identity) } just Runs
            every { session.exec(any()) } returns command
            every { command.inputStream } returns stdout
            every { command.isOpen } returns true
            every { command.close() } answers { close.block() }
            every { command.errorStream } returns object : ByteArrayInputStream(byteArrayOf()) {
                override fun close() { rawClosed.countDown() }
            }
            val call = launch(Dispatchers.IO + execution) {
                observed.complete(runCatching { execute(path, "source-cancel-$path", 10_000, events) }.exceptionOrNull())
            }
            var cancelling: Job? = null
            try {
                await(stdout.read.entered)
                cancelling = launch(Dispatchers.IO) {
                    try { source.cancel(sourceCause) }
                    finally { sourceCancelReturned.complete(Unit) }
                }
                withTimeout(3_000) { sourceCancelReturned.await() }
                await(close.entered)
                await(stdout.read.interrupted)
                close.release.countDown()
                withTimeout(3_000) { call.join() }
                val failure = withTimeout(3_000) { observed.await() }
                assertTrue(failure is CancellationException)
                assertTrue(generateSequence(failure) { it.cause }.any { it === sourceCause })
                assertTrue(events.none { it is CommandEvent.Exit })
                assertTrue(events.filterIsInstance<CommandEvent.Line>().none { it.text.contains("命令执行异常") })
                assertEquals(0L, rawClosed.count)
                verify(exactly = 1) { session.exec("source-cancel-$path") }
                verify(exactly = 0) { identity.owner.close() }
                verify(exactly = 0) { identity.owner.disconnect() }
            } finally {
                close.release.countDown()
                source.cancel()
                stdout.close()
                withContext(NonCancellable) {
                    withTimeout(3_000) { call.cancelAndJoin(); cancelling?.cancelAndJoin() }
                    await(rawClosed)
                }
            }
        }
        verify(exactly = 0) { command.signal(any()) }
        verify(exactly = 3) { command.close() }
        verify(exactly = 0) { connection.startExecSession(any()) }
        coVerify(exactly = 0) { connection.disconnect() }
    }

    @Test
    fun syncReadTimeoutRemainsBoundedWhenTerminationJoinBlocks() = runBlocking {
        assertTimeoutWithBlockedCleanup(CommandPath.SYNC, blockRead = true, blockCleanupJoin = true)
    }

    @Test
    fun unboundedReadTimeoutRemainsBoundedWhenChannelCloseBlocks() = runBlocking {
        assertTimeoutWithBlockedCleanup(CommandPath.UNBOUNDED, blockRead = true, blockCleanupJoin = false)
    }

    @Test
    fun streamingJoinTimeoutRemainsBoundedWhenChannelCloseBlocks() = runBlocking {
        assertTimeoutWithBlockedCleanup(CommandPath.STREAM, blockRead = false, blockCleanupJoin = false)
    }

    @Test
    fun normalEofWaitsForExitStatusBeforeAnyPathCanReportSuccess() = runBlocking {
        for (path in CommandPath.entries) {
            val join = InterruptibleCall()
            val events = CopyOnWriteArrayList<CommandEvent>()
            every { command.join() } answers { join.block() }
            every { command.exitStatus } answers {
                check(join.release.count == 0L) { "exit status was sampled before join completed" }
                7
            }
            val call = async(Dispatchers.IO) { execute(path, "eof-$path", 5_000, events) }
            try {
                await(join.entered)
                assertFalse(call.isCompleted)
                assertTrue(events.none { it is CommandEvent.Exit })
                join.release.countDown()
                assertEquals(7, withTimeout(3_000) { call.await() }.exitCode)
            } finally {
                join.release.countDown()
                withContext(NonCancellable) { withTimeout(3_000) { call.cancelAndJoin() } }
            }
        }
    }

    @Test
    fun normalCompletionClosesChannelBeforeBorrowedRawStreamsWithoutSendingTerm() = runBlocking {
        for (path in CommandPath.entries) {
            val closed = CopyOnWriteArrayList<String>()
            tracedStreams(closed)
            every { command.isOpen } returns true
            every { command.close() } answers { closed += "channel"; Unit }
            every { command.exitStatus } returns 0
            val result = execute(path, "normal-$path", 5_000)
            assertEquals(0, result.exitCode)
            assertEquals(listOf("channel", "stdout", "stderr", "stdin"), closed.toList())
            verify(exactly = 1) { connection.startExecSession("normal-$path") }
        }
        verify(exactly = 0) { command.signal(any()) }
        verify(exactly = 3) { command.join() }
        verify(exactly = 3) { command.close() }
        coVerify(exactly = 0) { connection.disconnect() }
    }

    @Test
    fun incompleteNormalCleanupCannotTurnACapturedZeroExitIntoSuccess() = runBlocking {
        for (path in CommandPath.entries) {
            val close = BlockingCall()
            val rawClosed = CountDownLatch(1)
            every { command.isOpen } returns true
            every { command.exitStatus } returns 0
            every { command.close() } answers { close.block() }
            every { command.outputStream } returns object : ByteArrayOutputStream() {
                override fun close() { rawClosed.countDown() }
            }
            val call = async(Dispatchers.IO) { execute(path, "incomplete-$path", 5_000) }
            try {
                await(close.entered)
                val result = withTimeout(3_000) { call.await() }
                assertNull(result.exitCode)
                assertFalse(result.output.contains("超时"))
                assertEquals(1L, close.release.count)
                assertEquals(1L, rawClosed.count)
                verify(exactly = 1) { connection.startExecSession("incomplete-$path") }
            } finally {
                close.release.countDown()
                withContext(NonCancellable) {
                    withTimeout(3_000) { call.cancelAndJoin() }
                    await(rawClosed)
                }
            }
        }
        verify(exactly = 0) { command.signal(any()) }
        coVerify(exactly = 0) { connection.disconnect() }
    }

    @Test
    fun failedChannelCloseKeepsRawStreamsBorrowedAndReportsIncompleteCleanup() = runBlocking {
        val closed = CopyOnWriteArrayList<String>()
        tracedStreams(closed)
        every { command.isOpen } returns true
        every { command.close() } answers { closed += "channel"; throw IOException("channel close failure") }
        val resources = SshCommandResources(command)
        resources.close()
        resources.close()
        assertFalse(resources.closeAndAwait())
        assertFalse(resources.closeAndAwait())
        assertEquals(listOf("channel"), closed.toList())
        verify(exactly = 0) { command.signal(any()) }
        verify(exactly = 1) { command.close() }
        coVerify(exactly = 0) { connection.disconnect() }
    }

    @Test
    fun failedChannelCloseCannotReportSuccessOrCloseTheSharedConnectionInAnyPath() = runBlocking {
        for (path in CommandPath.entries) {
            val closed = CopyOnWriteArrayList<String>()
            tracedStreams(closed)
            every { command.exitStatus } returns 0
            every { command.close() } answers { closed += "channel"; throw IOException("channel close failure") }
            val result = execute(path, "close-failure-$path", 5_000)
            assertNull(result.exitCode)
            assertEquals(listOf("channel"), closed.toList())
            verify(exactly = 1) { connection.startExecSession("close-failure-$path") }
        }
        verify(exactly = 0) { command.signal(any()) }
        verify(exactly = 3) { command.close() }
        coVerify(exactly = 0) { connection.disconnect() }
    }

    @Test
    fun terminationWaitsForTheChannelHandshakeBeforeClosingRawStreamsWithoutSendingSignals() = runBlocking {
        for (open in listOf(true, false)) {
            val closed = CopyOnWriteArrayList<String>()
            tracedStreams(closed)
            every { command.isOpen } returns open
            every { command.close() } answers { closed += "channel"; Unit }
            every { command.join() } answers { closed += "joined"; Unit }
            val resources = SshCommandResources(command)
            resources.close()
            assertTrue(resources.closeAndAwait())
            assertEquals(listOf("channel", "joined", "stdout", "stderr", "stdin"), closed.toList())
        }
        verify(exactly = 0) { command.signal(any()) }
        verify(exactly = 2) { command.close() }
        verify(exactly = 2) { command.join() }
    }

    private suspend fun assertTimeoutWithBlockedCleanup(
        path: CommandPath,
        blockRead: Boolean,
        blockCleanupJoin: Boolean
    ) = coroutineScope {
        val stdout = InterruptibleInput()
        val join = InterruptibleCall()
        val cleanup = BlockingCall()
        val rawClosed = CountDownLatch(1)
        if (blockRead) every { command.inputStream } returns stdout
        else every { command.join() } answers { join.block() }
        every { command.isOpen } returns true
        if (blockCleanupJoin) every { command.join() } answers { cleanup.block() }
        else every { command.close() } answers { cleanup.block() }
        every { command.exitStatus } returns 0
        every { command.outputStream } returns object : ByteArrayOutputStream() {
            override fun close() { rawClosed.countDown() }
        }
        val call = async(Dispatchers.IO) { execute(path, "blocked-cleanup", 100) }
        try {
            await(if (blockRead) stdout.read.entered else join.entered)
            await(cleanup.entered)
            val result = withTimeout(3_000) { call.await() }
            await(if (blockRead) stdout.read.interrupted else join.interrupted)
            assertNull(result.exitCode)
            assertTrue(result.output.contains("超时"))
            assertEquals(1L, cleanup.release.count)
            assertEquals(1L, rawClosed.count)
            verify(exactly = 0) { command.exitStatus }
            verify(exactly = 0) { command.signal(any()) }
            verify(exactly = 1) { connection.startExecSession("blocked-cleanup") }
            coVerify(exactly = 0) { connection.disconnect() }
        } finally {
            cleanup.release.countDown()
            join.release.countDown()
            stdout.close()
            withContext(NonCancellable) {
                withTimeout(3_000) { call.cancelAndJoin() }
                await(rawClosed)
            }
        }
    }

    private enum class CommandPath { SYNC, UNBOUNDED, STREAM }

    private suspend fun execute(
        path: CommandPath,
        text: String,
        timeout: Long,
        events: MutableList<CommandEvent> = CopyOnWriteArrayList()
    ): CommandResult = when (path) {
        CommandPath.SYNC -> engine.runCommandSyncWithExit(text, null, timeout)
        CommandPath.UNBOUNDED -> engine.runCommandSyncUnbounded(text, null, timeout)
        CommandPath.STREAM -> {
            engine.runCommandStream(text, null, timeout).collect { events += it }
            val exit = events.filterIsInstance<CommandEvent.Exit>().single()
            CommandResult(events.filterIsInstance<CommandEvent.Line>().joinToString("\n") { it.text }, exit.code)
        }
    }

    private fun tracedStreams(closed: MutableList<String>) {
        fun input(name: String) = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { closed += name }
        }
        every { command.inputStream } returns input("stdout")
        every { command.errorStream } returns input("stderr")
        every { command.outputStream } returns object : ByteArrayOutputStream() {
            override fun close() { closed += "stdin" }
        }
    }

    private suspend fun await(latch: CountDownLatch) {
        assertTrue("fixture signal did not arrive", withContext(Dispatchers.IO) { latch.await(3, TimeUnit.SECONDS) })
    }

    private class SyntheticCancellation(message: String) : CancellationException(message) {
        private val fixtureIdentity = Any()
    }

    private class BlockingCall {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun block() {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "blocking cleanup was not released" }
        }
    }

    private class InterruptibleCall {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        fun block() {
            entered.countDown()
            try {
                check(release.await(10, TimeUnit.SECONDS)) { "blocking operation was not released" }
            } catch (failure: InterruptedException) {
                interrupted.countDown()
                throw IOException("interrupted SSH operation", failure)
            }
        }
    }

    private class InterruptibleInput : InputStream() {
        val read = InterruptibleCall()
        override fun read(): Int { read.block(); return -1 }
        override fun close() { read.release.countDown() }
    }

    private class BlockingInput : InputStream() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override fun read(): Int {
            entered.countDown()
            check(closed.await(3, TimeUnit.SECONDS)) { "raw stream was not closed" }
            throw IOException("closed")
        }
        override fun close() { closed.countDown() }
    }
}
