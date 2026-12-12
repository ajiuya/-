package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.session.WeightedLruCache
import java.util.Collections

internal class AgentConfigParseCache<T>(private val parsedBytes: (T) -> Long) {
    private data class Directory(val root: String, val identity: String)
    private data class Entry<T>(val revision: String, val files: Map<String, String>, val values: List<T>)

    private val entries = WeightedLruCache<Directory, Entry<T>>(maxEntries = 16, maxBytes = 16L * 1024 * 1024)

    @Synchronized
    fun get(root: String, snapshot: AgentConfigSnapshot, parse: (Map<String, String>) -> List<T>): List<T> {
        val directory = Directory(root, snapshot.identity)
        val cached = entries[directory]
        if (cached != null && cached.revision == snapshot.revision && cached.files == snapshot.files) {
            return cached.values
        }

        entries.remove(directory)
        val files = Collections.unmodifiableMap(LinkedHashMap(snapshot.files))
        val values = Collections.unmodifiableList(parse(files).toList())
        val bytes = 256L + agentConfigTextBytes(root, snapshot.identity, snapshot.revision) +
            files.entries.sumOf { (path, text) -> 512L + agentConfigTextBytes(path, text) } +
            values.sumOf(parsedBytes)
        entries.put(directory, Entry(snapshot.revision, files, values), bytes)
        return values
    }
}

internal fun agentConfigTextBytes(vararg fields: String?): Long = fields.sumOf { 2L * it.orEmpty().length }

internal fun agentConfigToolBytes(tools: List<String>): Long = tools.sumOf { 48L + 2L * it.length }
