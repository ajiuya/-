package com.aicode.feature.plugin.presentation

import com.aicode.feature.plugin.runtime.PluginFileWatchApi
import com.aicode.feature.plugin.runtime.PluginFileWatchEvent
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PluginPageFileSubscriptions(
    private val api: PluginFileWatchApi,
    private val context: PluginInvocationContext,
    scope: CoroutineScope,
    private val deliver: (String, JsonElement, () -> Boolean) -> Unit
) : AutoCloseable {
    private val pageId = UUID.randomUUID().toString()
    @Volatile private var closed = false
    private val collector: Job = scope.launch {
        api.events.collect { event ->
            if (closed || event.pageId != pageId || event.sourceContext !== context) return@collect
            try {
                val payload = withContext(Dispatchers.IO) {
                    context.checkIntegrity()
                    event.payload()
                }
                if (closed || !api.isCurrent(event)) return@collect
                deliver("fs.changed", payload) { !closed && api.isCurrent(event) }
            } catch (_: Exception) { close() }
        }
    }

    private fun PluginFileWatchEvent.payload(): JsonObject {
        val changes = mutableListOf<JsonObject>()
        fun body(truncated: Boolean) = buildJsonObject {
            put("subscriptionId", subscriptionId)
            put("path", path)
            if (errorCode != null) {
                put("error", buildJsonObject {
                    put("code", errorCode)
                    put("message", "File watch is unavailable")
                })
            } else {
                put("contextKey", sourceContext.contextKey)
                put("truncated", truncated)
                put("changes", JsonArray(changes))
            }
        }
        if (errorCode != null || batch.changes.isEmpty()) return body(batch.truncated)
        var remaining = PluginPageScripts.MAX_BATCH_CHARS - PluginPageScripts.encode("fs.changed", body(false)).length
        for (change in batch.changes) {
            val item = buildJsonObject {
                put("path", change.containerPath); put("kind", change.kind.name.lowercase())
            }
            // 明细在外层脚本字符串内，不重复计算引号，但要包含 JSON 数组分隔符。
            remaining -= PluginPageBridge.quote(item.toString()).length - 2 + if (changes.isEmpty()) 0 else 1
            if (remaining < 0) return body(true)
            changes += item
        }
        return body(batch.truncated)
    }

    suspend fun call(method: String, params: JsonObject): JsonElement {
        if (closed) throw PluginHostException("CONTEXT_CHANGED", "Page was closed")
        return when (method) {
            "fs.watch" -> api.watch(context, pageId, params) { !closed }
            "fs.unwatch" -> api.unwatchRequest(context, pageId, params)
            else -> throw PluginHostException("METHOD_NOT_SUPPORTED", "Unsupported file watch method")
        }
    }
    fun setVisible(visible: Boolean) { if (!closed) api.setPageVisible(pageId, visible) }
    override fun close() { if (closed) return; closed = true; collector.cancel(); api.closePage(pageId) }
}
