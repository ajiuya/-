package com.aicode.feature.agent.data.remote.openai

import com.aicode.feature.agent.domain.provider.StreamApiException
import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import retrofit2.Converter
import retrofit2.Retrofit
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.lang.reflect.Type

internal class ChatCompletionRequestConverterFactory(
    private val gson: Gson,
    private val maxBytes: Long = 16L * 1024 * 1024,
    private val tooLargeMessage: (Long) -> String
) : Converter.Factory() {
    private val adapter = gson.getAdapter(ChatCompletionRequest::class.java)
    private val mediaType = "application/json; charset=UTF-8".toMediaType()

    override fun requestBodyConverter(
        type: Type,
        parameterAnnotations: Array<out Annotation>,
        methodAnnotations: Array<out Annotation>,
        retrofit: Retrofit
    ): Converter<*, RequestBody>? {
        if (type != ChatCompletionRequest::class.java) return null
        return Converter<ChatCompletionRequest, RequestBody> { request ->
            val buffer = Buffer()
            val output = ByteLimitedOutputStream(buffer, maxBytes, tooLargeMessage)
            // Gson 可能一次写入整段附件；先分块，避免编码器分配等长的临时字符数组。
            val writer = gson.newJsonWriter(OutputStreamWriter(output, Charsets.UTF_8).buffered(4096))
            adapter.write(writer, request)
            writer.close()
            buffer.readByteString().toRequestBody(mediaType)
        }
    }
}

internal class ByteLimitedOutputStream(
    private val buffer: Buffer,
    private val maxBytes: Long,
    private val tooLargeMessage: (Long) -> String
) : OutputStream() {
    override fun write(b: Int) {
        checkCapacity(1)
        buffer.writeByte(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        checkCapacity(len)
        buffer.write(b, off, len)
    }

    private fun checkCapacity(count: Int) {
        if (count > maxBytes - buffer.size) {
            throw StreamApiException("request_too_large", tooLargeMessage(maxBytes))
        }
    }
}
