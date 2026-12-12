package com.aicode.feature.plugin.presentation

import android.os.Handler
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PluginPageScripts(
    private val handler: Handler,
    private val evaluate: (String) -> Unit
) : AutoCloseable {
    companion object {
        const val MAX_BATCH_CHARS = 64 * 1024

        fun encode(name: String, payload: JsonElement): String {
            val data = buildJsonObject { put("name", name); put("payload", payload) }
            return "try{window.__aicodeEvent(${PluginPageBridge.quote(data.toString())})}catch(e){}"
        }
    }

    private class Event(val script: String, val current: () -> Boolean)
    private val pending = ArrayDeque<Event>()
    private var queuedChars = 0
    private var closed = false
    private val dispatch = Runnable { flush() }

    fun event(name: String, payload: JsonElement, current: () -> Boolean = { true }) {
        if (closed) return
        val script = encode(name, payload)
        if (name == "ui.lifecycle") {
            immediate(script)
            return
        }
        pending.addLast(Event(script, current))
        queuedChars += script.length
        if (pending.size == 1) handler.postDelayed(dispatch, 16L)
        if (pending.size >= 256 || queuedChars >= 512 * 1024) flush()
    }

    // Promise 微任务必须先于后续事件执行，不能把回复拼到同一个脚本中。
    fun immediate(script: String) {
        flush()
        if (!closed) evaluate(script)
    }

    private fun flush() {
        if (pending.isEmpty()) return
        handler.removeCallbacks(dispatch)
        queuedChars = 0
        while (pending.isNotEmpty() && !closed) {
            val batch = StringBuilder()
            var count = 0
            while (pending.isNotEmpty() && count < 32) {
                val event = pending.first()
                if (count > 0 && batch.length + 2 + event.script.length > MAX_BATCH_CHARS) break
                pending.removeFirst()
                if (!event.current()) continue
                if (count++ > 0) batch.append(";\n")
                batch.append(event.script)
            }
            if (batch.isNotEmpty() && !closed) evaluate(batch.toString())
        }
    }

    override fun close() {
        closed = true
        handler.removeCallbacks(dispatch)
        pending.clear()
        queuedChars = 0
    }
}
