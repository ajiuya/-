package com.aicode.feature.terminal.domain

import android.app.Application
import android.os.Looper
import com.termux.terminal.SessionBackend
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalSessionIoThreadsTest {
    /** Deliberately delay EOF until well after the channel has reported exit. */
    private class DelayedEof : SessionBackend {
        val reading = CountDownLatch(1)
        val eof = CountDownLatch(1)
        val exit = CountDownLatch(1)
        override fun getInputStream() = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                eof.await(10, TimeUnit.SECONDS)
                return -1
            }
        }
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun resize(columns: Int, rows: Int) = Unit
        override fun waitForExit(): Int { exit.await(10, TimeUnit.SECONDS); return 0 }
        override fun close() { exit.countDown() }
    }

    @Test fun aClosedChannelIsNotAStoppedReaderAndAnotherSessionsThreadsDoNotCount() {
        val channels = listOf(DelayedEof(), DelayedEof())
        val sessions = channels.map { TerminalSession(256, mockk<TerminalSessionClient>(relaxed = true), it) }
        fun drainExit(session: TerminalSession) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (session.isRunning && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertFalse(session.isRunning)
        }
        try {
            sessions.forEach { assertFalse(it.awaitIoThreads(0)); it.updateSize(80, 24) }
            channels.forEach { assertTrue(it.reading.await(5, TimeUnit.SECONDS)) }
            val first = sessions.first()
            first.finishIfRunning()
            drainExit(first)
            assertFalse(first.awaitIoThreads(25))
            channels.first().eof.countDown()
            assertTrue(first.awaitIoThreads(5000))
            assertTrue(first.awaitIoThreads(0))
            assertFalse(sessions.last().awaitIoThreads(0))
        } finally {
            channels.forEach { it.eof.countDown(); it.close() }
            sessions.filter { it.pid != 0 }.forEach { drainExit(it); assertTrue(it.awaitIoThreads(5000)) }
        }
    }
}
