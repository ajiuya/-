package com.aicode.feature.agent.domain.tool.container

import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.settings.data.repository.ExecutionMode
import javax.inject.Inject
import javax.inject.Singleton

internal data class TerminalOutputScope(
    val owner: RuntimeOwner,
    val mode: ExecutionMode?,
    val sourceIdentity: String?
)

@Singleton
class TerminalOutputCursor internal constructor(
    private val maxEntries: Int,
    private val maxBytes: Long
) {
    @Inject
    constructor() : this(64, 4L * 1024 * 1024)

    internal class PendingRead internal constructor(
        val output: String,
        private val commitAction: (TerminalOutputCursor) -> Boolean
    ) {
        internal fun commitTo(cursor: TerminalOutputCursor): Boolean = commitAction(cursor)
    }

    private data class Key(val scope: TerminalOutputScope, val tabId: String)
    private class Entry(var snapshot: String = "", var version: Any = Any())

    private val entries = LinkedHashMap<Key, Entry>()
    private var cachedBytes = 0L

    init {
        require(maxEntries > 0 && maxBytes > 0)
    }

    @Synchronized
    internal fun prepare(
        scope: TerminalOutputScope,
        tabId: String,
        current: String,
        full: Boolean = false
    ): PendingRead {
        val key = Key(scope, tabId)
        // A first read needs an entry identity so clear/eviction can invalidate its token.
        val entry = entries.remove(key) ?: Entry()
        entries[key] = entry
        trim()
        val version = entry.version
        val output = if (full) current else outputDelta(entry.snapshot, current)
        return PendingRead(output) { cursor ->
            cursor === this && commitCurrent(key, entry, version, current)
        }
    }

    internal fun commit(read: PendingRead): Boolean = read.commitTo(this)

    @Synchronized
    internal fun clear(scope: TerminalOutputScope, tabId: String) {
        entries.remove(Key(scope, tabId))?.let { cachedBytes -= textBytes(it.snapshot) }
    }

    @Synchronized
    internal fun retainOnly(scope: TerminalOutputScope, tabIds: Set<String>) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (key.scope == scope && key.tabId !in tabIds) {
                cachedBytes -= textBytes(entry.snapshot)
                iterator.remove()
            }
        }
    }

    @Synchronized
    private fun commitCurrent(key: Key, entry: Entry, version: Any, current: String): Boolean {
        if (current.isEmpty() || entries[key] !== entry || entry.version !== version) return false
        cachedBytes -= textBytes(entry.snapshot)
        entries.remove(key)
        val bytes = textBytes(current)
        if (bytes > maxBytes) return true
        entry.snapshot = current
        entry.version = Any()
        entries[key] = entry
        cachedBytes += bytes
        trim()
        return true
    }

    private fun trim() {
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries || cachedBytes > maxBytes) {
            cachedBytes -= textBytes(iterator.next().value.snapshot)
            iterator.remove()
        }
    }

    private fun textBytes(text: String): Long = text.length.toLong() * 2
}

internal fun outputDelta(previous: String, current: String): String {
    if (current.isEmpty() || current == previous) return ""
    if (previous.isEmpty()) return current
    if (current.startsWith(previous)) return current.substring(previous.length)

    val maxOverlap = minOf(previous.length, current.length)
    val fallback = IntArray(maxOverlap)
    var matched = 0
    for (index in 1 until maxOverlap) {
        while (matched > 0 && current[index] != current[matched]) {
            matched = fallback[matched - 1]
        }
        if (current[index] == current[matched]) matched++
        fallback[index] = matched
    }

    matched = 0
    for (index in previous.length - maxOverlap until previous.length) {
        while (matched > 0 && (matched == maxOverlap || previous[index] != current[matched])) {
            matched = fallback[matched - 1]
        }
        if (previous[index] == current[matched]) matched++
    }
    return current.substring(matched)
}
