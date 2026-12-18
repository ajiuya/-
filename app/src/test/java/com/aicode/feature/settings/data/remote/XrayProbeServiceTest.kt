package com.aicode.feature.settings.data.remote

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class XrayProbeServiceTest {
    private val ids = List(6) { UUID(0, it.toLong()).toString() }

    private inner class Binding(val respond: (Messenger) -> Unit) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        lateinit var connection: ServiceConnection
        val component = ComponentName(this, XrayProbeService::class.java)
        var unbound = 0
        var requests = 0
        var connect = true
        var accepted = true
        var backup = false

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(component, service.component)
            assertNull(service.extras)
            assertEquals(Context.BIND_AUTO_CREATE, flags)
            connection = conn
            val target = Messenger(Handler(Looper.getMainLooper()) { request ->
                requests++
                assertEquals(setOf("nodes"), request.data.keySet())
                assertEquals(if (backup) 1 else 0, request.what)
                assertEquals(if (backup) ids.take(1) else ids, request.data.getStringArrayList("nodes"))
                respond(request.replyTo)
                true
            })
            if (!accepted) return false
            if (connect) conn.onServiceConnected(component, target.binder)
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            assertSame(connection, conn)
            unbound++
        }
    }

    private fun Messenger.result(index: Int, delays: IntArray) = send(Message.obtain().apply {
        what = index
        data.putIntArray("delays", delays)
    })

    @Test
    fun privateServiceRejectsMainProcessBinding() {
        val service = Robolectric.buildService(XrayProbeService::class.java).create()
        try {
            assertNull(service.get().onBind(Intent()))
        } finally {
            service.destroy()
        }
    }

    @Test
    fun transfersOnlyNodeIdsReturnsOrderedBatchesAndUnbindsOnce() = runTest {
        val first = intArrayOf(48, 186, 36, XrayCore.TIMED_OUT, XrayCore.FAILED)
        val context = Binding { receiver ->
            receiver.result(0, first)
            receiver.result(1, intArrayOf(29))
        }
        val groups = mutableListOf<IntArray>()
        val task = launch { probeXrayNodes(context, ids).toList(groups) }
        testScheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        task.join()
        assertEquals(1, context.requests)
        assertEquals(1, context.unbound)
        assertEquals(2, groups.size)
        assertArrayEquals(first, groups[0])
        assertArrayEquals(intArrayOf(29), groups[1])
    }

    @Test
    fun backupValidationIsRequestedSeparatelyFromLatencyTests() = runTest {
        val context = Binding { it.result(0, intArrayOf(18)) }.apply { backup = true }
        val groups = mutableListOf<IntArray>()
        val job = launch { probeXrayNodes(context, ids.take(1), XrayProbe.ROUTE).toList(groups) }
        testScheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        job.join()
        assertEquals(1, context.unbound)
        assertArrayEquals(intArrayOf(18), groups.single())
    }

    @Test
    fun rejectsWrongSizeAndSequenceAndNeverReplaysAfterDisconnect() = runTest {
        for (kind in listOf("size", "order", "disconnect", "timeout", "no-bind", "refused")) {
            val context = Binding { receiver ->
                when (kind) {
                    "size" -> receiver.result(0, intArrayOf(7))
                    "order" -> receiver.result(1, IntArray(5))
                }
            }.apply {
                connect = kind != "no-bind"
                accepted = kind != "refused"
            }
            var error: Throwable? = null
            val groups = mutableListOf<IntArray>()
            val task = launch { error = runCatching { probeXrayNodes(context, ids).toList(groups) }.exceptionOrNull() }
            testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            if (kind == "disconnect") context.connection.onServiceDisconnected(context.component)
            task.join()
            assertTrue(kind, error is IOException || error is IllegalStateException)
            assertTrue(kind, groups.isEmpty())
            assertEquals(if (context.connect && context.accepted) 1 else 0, context.requests)
            assertEquals(if (context.accepted) 1 else 0, context.unbound)
        }
    }

    @Test
    fun cancellationDetachesAndLateReplyCannotPublish() = runTest {
        lateinit var reply: Messenger
        val context = Binding { reply = it }
        val groups = mutableListOf<IntArray>()
        val task = launch { probeXrayNodes(context, ids).toList(groups) }
        testScheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        task.cancel()
        task.join()
        reply.result(0, IntArray(5))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(groups.isEmpty())
        assertEquals(1, context.unbound)
    }
}
