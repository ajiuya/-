package com.aicode.feature.settings.data.remote

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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
import org.robolectric.shadows.ShadowBinder

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class XrayProbeServiceTest {
    private val ids = List(9) { UUID(0, it.toLong()).toString() }
    private val first = intArrayOf(48, 186, 36, XrayCore.TIMED_OUT, XrayCore.FAILED, XrayCore.BAD_RESPONSE, 0, 21)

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
                assertEquals(Process.myUid(), request.sendingUid)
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
        data.putIntArray("delays", delays.copyOf())
    })

    private fun Messenger.progress(index: Int, vararg delays: Int) = send(Message.obtain().apply {
        what = -2
        arg1 = index
        data.putIntArray("delays", delays)
    })

    private fun TestScope.deliverReplies() {
        testScheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        testScheduler.runCurrent()
    }

    private fun assertBatch(update: XrayProbeUpdate, offset: Int, delays: IntArray) {
        val batch = update as XrayProbeUpdate.Batch
        assertEquals(offset, batch.offset)
        assertArrayEquals(delays, batch.delays)
    }

    private fun TestScope.assertRejected(
        kind: String,
        target: XrayProbe = XrayProbe.LATENCY,
        before: (Messenger) -> Unit = {},
        invalid: (Messenger) -> Unit
    ) {
        lateinit var reply: Messenger
        val context = Binding {
            reply = it
            before(it)
        }.apply { backup = target == XrayProbe.ROUTE }
        val nodes = if (context.backup) ids.take(1) else ids
        val updates = mutableListOf<XrayProbeUpdate>()
        var error: Throwable? = null
        val task = launch {
            error = runCatching { probeXrayNodes(context, nodes, target).toList(updates) }.exceptionOrNull()
        }
        deliverReplies()
        assertTrue(kind, task.isActive)
        val accepted = updates.toList()
        invalid(reply)
        deliverReplies()
        assertTrue(kind, task.isCompleted)
        assertTrue(kind, error is IOException || error is IllegalStateException)
        assertEquals(kind, accepted, updates)
        assertEquals(kind, 1, context.requests)
        assertEquals(kind, 1, context.unbound)
    }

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
        val context = Binding { receiver ->
            receiver.result(0, first)
            receiver.result(1, intArrayOf(29))
        }
        val updates = mutableListOf<XrayProbeUpdate>()
        val task = launch { probeXrayNodes(context, ids).toList(updates) }
        deliverReplies()
        task.join()
        assertEquals(1, context.requests)
        assertEquals(1, context.unbound)
        assertEquals(2, updates.size)
        assertBatch(updates[0], 0, first)
        assertBatch(updates[1], 8, intArrayOf(29))
    }

    @Test
    fun fastNodesPublishOutOfOrderBeforeTheirBatchAndUseAbsoluteIndices() = runTest {
        lateinit var reply: Messenger
        val context = Binding {
            reply = it
            it.progress(7, 21)
            it.progress(2, 36)
        }
        val updates = mutableListOf<XrayProbeUpdate>()
        val task = launch { probeXrayNodes(context, ids).toList(updates) }
        deliverReplies()
        assertEquals(listOf(XrayProbeUpdate.Progress(7, 21), XrayProbeUpdate.Progress(2, 36)), updates)
        assertTrue(task.isActive)
        assertEquals(0, context.unbound)

        reply.result(0, first)
        reply.progress(8, XrayCore.TIMED_OUT)
        reply.result(1, intArrayOf(XrayCore.TIMED_OUT))
        deliverReplies()
        task.join()
        assertEquals(5, updates.size)
        assertBatch(updates[2], 0, first)
        assertEquals(XrayProbeUpdate.Progress(8, XrayCore.TIMED_OUT), updates[3])
        assertBatch(updates[4], 8, intArrayOf(XrayCore.TIMED_OUT))
        assertEquals(1, context.unbound)
    }

    @Test
    fun progressForEveryRemainingNodeCannotReplaceTheFinalBatch() = runTest {
        val context = Binding {
            it.result(0, first)
            it.progress(8, 29)
        }
        val updates = mutableListOf<XrayProbeUpdate>()
        var error: Throwable? = null
        val task = launch {
            error = runCatching { probeXrayNodes(context, ids).toList(updates) }.exceptionOrNull()
        }
        deliverReplies()
        assertTrue(task.isActive)
        assertEquals(0, context.unbound)
        task.join()
        assertTrue(error is IOException)
        assertEquals(2, updates.size)
        assertBatch(updates[0], 0, first)
        assertEquals(XrayProbeUpdate.Progress(8, 29), updates[1])
        assertEquals(1, context.unbound)
    }

    @Test
    fun rejectsInvalidProgressAndConflictingFinalDelays() = runTest {
        assertRejected("negative index") { it.progress(-1, 21) }
        assertRejected("future batch") { it.progress(8, 21) }
        assertRejected("previous batch", before = { it.result(0, first) }) { it.progress(7, 21) }
        assertRejected("past last node", before = { it.result(0, first) }) { it.progress(9, 21) }
        assertRejected("duplicate", before = { it.progress(7, 21) }) { it.progress(7, 21) }
        assertRejected("missing delay") { it.send(Message.obtain().apply { what = -2 }) }
        assertRejected("empty delays") { it.progress(0) }
        assertRejected("multiple delays") { it.progress(0, 21, 22) }
        assertRejected("conflicting final", before = { it.progress(7, 22) }) { it.result(0, first) }
        assertRejected("backup progress", XrayProbe.ROUTE) { it.progress(0, 21) }
    }

    @Test
    fun rejectsProgressAndBatchesFromOtherUids() = runTest {
        for (kind in listOf("progress", "batch")) {
            assertRejected(kind) {
                val uid = Binder.getCallingUid()
                try {
                    ShadowBinder.setCallingUid(Process.myUid() + 1)
                    if (kind == "progress") it.progress(7, 21) else it.result(0, first)
                } finally {
                    ShadowBinder.setCallingUid(uid)
                }
            }
        }
    }

    @Test
    fun backupValidationIsRequestedSeparatelyFromLatencyTests() = runTest {
        val context = Binding { it.result(0, intArrayOf(18)) }.apply { backup = true }
        val updates = mutableListOf<XrayProbeUpdate>()
        val job = launch { probeXrayNodes(context, ids.take(1), XrayProbe.ROUTE).toList(updates) }
        deliverReplies()
        job.join()
        assertEquals(1, context.unbound)
        assertBatch(updates.single(), 0, intArrayOf(18))
    }

    @Test
    fun rejectsWrongSizeAndSequenceAndNeverReplaysAfterDisconnect() = runTest {
        assertRejected("size") { it.result(0, intArrayOf(7)) }
        assertRejected("order") { it.result(1, first) }
        assertRejected("service error") { it.send(Message.obtain().apply { what = -1 }) }
        for (kind in listOf("disconnect", "timeout", "no-bind", "refused")) {
            val context = Binding {}.apply {
                connect = kind != "no-bind"
                accepted = kind != "refused"
            }
            var error: Throwable? = null
            val updates = mutableListOf<XrayProbeUpdate>()
            val task = launch { error = runCatching { probeXrayNodes(context, ids).toList(updates) }.exceptionOrNull() }
            deliverReplies()
            if (kind == "disconnect") {
                context.connection.onServiceDisconnected(context.component)
                testScheduler.runCurrent()
                assertTrue(kind, task.isCompleted)
            }
            task.join()
            assertTrue(kind, error is IOException || error is IllegalStateException)
            assertTrue(kind, updates.isEmpty())
            assertEquals(if (context.connect && context.accepted) 1 else 0, context.requests)
            assertEquals(if (context.accepted) 1 else 0, context.unbound)
        }
    }

    @Test
    fun cancellationDetachesAndLateReplyCannotPublish() = runTest {
        lateinit var reply: Messenger
        val context = Binding { reply = it }
        val updates = mutableListOf<XrayProbeUpdate>()
        val task = launch { probeXrayNodes(context, ids).toList(updates) }
        deliverReplies()
        task.cancel()
        task.join()
        reply.progress(7, 21)
        reply.result(0, first)
        reply.result(1, intArrayOf(29))
        deliverReplies()
        assertTrue(updates.isEmpty())
        assertEquals(1, context.unbound)
    }
}
