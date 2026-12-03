package com.aicode.feature.settings.data.remote

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer

internal class SponsorCallFactory : Call.Factory {
    private val queued = Channel<SponsorTestCall>(Channel.UNLIMITED)
    val count = AtomicInteger()

    override fun newCall(request: Request): Call = SponsorTestCall(request) { call ->
        count.incrementAndGet()
        check(queued.trySend(call).isSuccess)
    }

    suspend fun nextCall(): SponsorTestCall = withTimeout(2_000) { queued.receive() }
}

internal class SponsorTestCall(
    private val request: Request,
    private val onEnqueue: (SponsorTestCall) -> Unit
) : Call {
    private lateinit var callback: Callback
    private val cancelled = AtomicBoolean()
    private val executed = AtomicBoolean()
    val cancelSignal = CountDownLatch(1)

    override fun request(): Request = request
    override fun execute(): Response = error("Only asynchronous calls are supported")
    override fun enqueue(responseCallback: Callback) {
        check(executed.compareAndSet(false, true))
        callback = responseCallback
        onEnqueue(this)
    }
    override fun cancel() { cancelled.set(true); cancelSignal.countDown() }
    override fun isExecuted(): Boolean = executed.get()
    override fun isCanceled(): Boolean = cancelled.get()
    override fun timeout(): Timeout = Timeout.NONE
    override fun clone(): Call = SponsorTestCall(request, onEnqueue)

    fun respond(body: ResponseBody, code: Int = 200) {
        callback.onResponse(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("test response").body(body).build())
    }

    fun fail() { callback.onFailure(this, IOException("private transport detail")) }
}

internal class SponsorCountingBody(
    private val totalBytes: Int,
    private val mediaType: String = "application/json",
    private val declaredLength: Long = -1L,
    private val payload: ByteArray? = null
) : ResponseBody() {
    val bytesRead = AtomicInteger()
    val closed = AtomicBoolean()
    private val input = object : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            val offset = bytesRead.get()
            val count = minOf(byteCount, (totalBytes - offset).toLong()).toInt()
            if (count <= 0) return -1L
            if (payload == null) sink.write(ByteArray(count) { ' '.code.toByte() })
            else sink.write(payload, offset, count)
            bytesRead.addAndGet(count)
            return count.toLong()
        }
        override fun close() { closed.set(true) }
        override fun timeout(): Timeout = Timeout.NONE
    }.buffer()

    override fun contentType() = mediaType.toMediaType()
    override fun contentLength(): Long = declaredLength
    override fun source(): BufferedSource = input
}
