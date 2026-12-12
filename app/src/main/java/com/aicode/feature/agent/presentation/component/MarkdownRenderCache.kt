package com.aicode.feature.agent.presentation.component

import com.aicode.core.ui.KeyedDeferredCache
import com.aicode.core.ui.WeightedLruCache
import com.mikepenz.markdown.model.State as MarkdownParseState
import com.mikepenz.markdown.model.parseMarkdownFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import org.intellij.markdown.ast.ASTNode
import java.lang.ref.WeakReference

internal class MarkdownRenderCache(
    private val maxEntries: Int = 80,
    private val maxWeight: Long = MarkdownCacheBudget.AST,
    private val parse: suspend (String) -> MarkdownParseState = { text ->
        parseMarkdownFlow(content = text).first { it !is MarkdownParseState.Loading }
    },
) {
    private data class Source(val text: String) {
        var historical = false
        val streamOwners = mutableSetOf<String>()
    }

    private class Snapshot(val source: Source, val state: MarkdownParseState.Success) {
        val weight = markdownAstWeight(source.text, state)
    }

    private class Displayed(val streamKey: String?, value: PreparedMarkdown) : WeakReference<PreparedMarkdown>(value)

    private val parsedStates = WeightedLruCache<Source, Snapshot>(maxEntries, maxWeight) { _, snapshot -> snapshot.weight }
    private val displayed = ArrayDeque<Displayed>()
    private val tasks = KeyedDeferredCache<String, MarkdownParseState>(
        CoroutineScope(SupervisorJob() + Dispatchers.Default), maxEntries, retain = { false },
    )

    fun get(text: String): MarkdownParseState.Success? = parsedStates[Source(text)]?.state

    fun getBestPrefix(text: String, streamKey: String? = null): MarkdownParseState.Success? =
        get(text) ?: streamKey?.let { owner ->
            parsedStates.best { source ->
                if (owner in source.streamOwners && text.startsWith(source.text)) source.text.length else -1
            }?.state
        }

    private fun Source.claim(streamKey: String?) {
        if (streamKey != null) {
            if (streamKey in streamOwners) return
            parsedStates.removeKeys { old ->
                old.streamOwners.remove(streamKey) && !old.historical && old.streamOwners.isEmpty()
            }
            if (!historical && streamOwners.size < MAX_STREAM_OWNERS_PER_SOURCE) {
                streamOwners += streamKey
                return
            }
        }
        historical = true
        streamOwners.clear()
    }

    fun put(state: MarkdownParseState.Success, streamKey: String? = null): MarkdownParseState.Success =
        synchronized(parsedStates) {
            val key = Source(state.content)
            val cached = parsedStates[key]
            val snapshot = cached ?: Snapshot(key, state)
            if (snapshot.weight > maxWeight) return@synchronized state
            snapshot.source.claim(streamKey)
            if (cached == null) parsedStates.put(key, snapshot)
            snapshot.state
        }

    suspend fun resolve(text: String, streamKey: String? = null): MarkdownParseState {
        currentCoroutineContext().ensureActive()
        synchronized(parsedStates) {
            parsedStates[Source(text)]?.let { cached ->
                cached.source.claim(streamKey)
                return cached.state
            }
        }
        val state = tasks.get(text) { get(text) ?: parse(text) }
        currentCoroutineContext().ensureActive()
        return if (state is MarkdownParseState.Success) put(state, streamKey) else state
    }

    @Synchronized
    fun rememberDisplayed(value: PreparedMarkdown, streamKey: String? = null) {
        displayed.removeAll { it.get() == null || (streamKey != null && it.streamKey == streamKey) }
        displayed.addLast(Displayed(streamKey, value))
        while (displayed.size > maxEntries) displayed.removeFirst()
    }

    @Synchronized
    fun displayedPrefix(raw: String, textSizePx: Float, colorArgb: Int, streamKey: String? = null): PreparedMarkdown? =
        displayed.mapNotNull { frame ->
            frame.get()?.takeIf {
                it.textSizePx == textSizePx && it.colorArgb == colorArgb &&
                    (raw == it.raw || (streamKey != null && streamKey == frame.streamKey && raw.startsWith(it.raw)))
            }
        }.maxByOrNull { it.raw.length }

    fun stats() = parsedStates.stats()

    private companion object {
        const val MAX_STREAM_OWNERS_PER_SOURCE = 16
    }
}

internal fun markdownAstWeight(key: String, state: MarkdownParseState.Success): Long {
    var nodes = 0L
    val stack = ArrayDeque<ASTNode>()
    stack.add(state.node)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        nodes++
        node.children.forEach(stack::add)
    }
    return 512L + 2L * (key.length.toLong() + state.content.length) + 192L * nodes
}
