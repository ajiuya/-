package com.aicode.feature.agent.domain.container

import java.io.InputStream
import java.io.InputStreamReader

internal inline fun readCommandOutputChunks(input: InputStream, append: (String) -> Unit) {
    InputStreamReader(input, Charsets.UTF_8).use { reader ->
        val buffer = CharArray(8192)
        var carried = 0
        while (true) {
            val count = reader.read(buffer, carried, buffer.size - carried)
            if (count < 0) {
                if (carried > 0) append(String(buffer, 0, carried))
                break
            }
            val length = carried + count
            if (length == 0) continue
            carried = if (buffer[length - 1].isHighSurrogate()) 1 else 0
            if (length > carried) append(String(buffer, 0, length - carried))
            if (carried > 0) buffer[0] = buffer[length - 1]
        }
    }
}
