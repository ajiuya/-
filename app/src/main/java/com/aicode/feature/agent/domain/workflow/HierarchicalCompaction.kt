package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.context.CompactionPhase
import com.aicode.feature.agent.domain.context.CompactionStreamState
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.provider.AIProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object HierarchicalCompaction {
    data class Result(val summary: String, val leafBlocks: Int, val completedMerges: Int, val mergeLevels: Int)

    private data class LeafBlock(val cursor: CompactionText.Cursor, val budget: Int, val tokens: Int, val request: List<AgentMessage>)
    private data class SummaryPart(val text: String, val offset: Int)
    private data class ReduceBlock(val cursor: ReduceCursor, val parts: List<SummaryPart>, val request: List<AgentMessage>, val budget: Int)

    suspend fun summarize(
        source: List<String>,
        previousSummary: String?,
        system: String,
        leafTemplate: String,
        mergeTemplate: String,
        summaryBudget: Int,
        contextKnown: Boolean,
        configuredLimit: Int,
        outputLimit: Int,
        longHistory: Boolean,
        streamPolicy: CompactionStreamPolicy,
        streamSession: CompactionStreamSession,
        provider: AIProvider,
        onStreamUpdate: suspend (CompactionPhase, CompactionStreamUpdate) -> Unit,
        onAttempt: suspend (CompactionStreamAttempt) -> Unit,
        onLeafSuccess: suspend (Long, Int) -> Unit,
        onMergeSuccess: suspend (Int, Int) -> Unit,
        onMergeStarted: suspend (Int) -> Unit = {},
        reasoningEffort: String? = ReasoningEffort.LOW.apiValue,
        parallelProvider: AIProvider? = null,
        rootCursor: CompactionText.Cursor = CompactionText.Cursor(source),
    ): Result {
        require(!rootCursor.finished)
        val effectiveConfiguredLimit = if (longHistory) CompactionSummaryPolicy.MAX_LONG_MATERIAL_TOKENS else configuredLimit
        val initialCap = if (longHistory) {
            CompactionSummaryPolicy.longMaterialCap(summaryBudget, contextKnown, effectiveConfiguredLimit)
        } else {
            CompactionSummaryPolicy.materialCap(summaryBudget, contextKnown, effectiveConfiguredLimit)
        }
        fun plan(cursor: CompactionText.Cursor, number: Int, limit: Int) = CompactionSummaryPolicy.planIndependent(
            system, leafTemplate, summaryBudget, contextKnown, limit, outputLimit,
            cursor.totalCharacters - cursor.consumedCharacters, number, longHistory,
        )
        suspend fun boundaries(from: CompactionText.Cursor, first: Int): List<CompactionText.Cursor> {
            val ends = mutableListOf<CompactionText.Cursor>()
            var remaining = from
            while (!remaining.finished) {
                currentCoroutineContext().ensureActive()
                if (ends.size >= streamPolicy.maxAttempts) throw CompactionStreamException("compaction_budget_unreachable")
                val limit = plan(remaining, first + ends.size, initialCap).materialBudget
                if (limit <= 0) throw CompactionStreamException("compaction_budget_unreachable")
                remaining = remaining.fork().apply { next(limit) }
                ends += remaining
            }
            return ends
        }

        val secondary = parallelProvider?.let { streamSession.secondary() }
        val ends = if (secondary == null) emptyList() else boundaries(rootCursor, 1)
        val split = ends.size / 2
        val middle = ends.getOrNull(split - 1)
        val progressLock = Mutex()
        val streams = arrayOfNulls<CompactionStreamUpdate>(2)
        var completedCharacters = rootCursor.consumedCharacters
        var block = 0
        suspend fun checkLeafBudget(projected: List<String>, requiredLeaves: Int) {
            val mergeBudget = streamPolicy.maxAttempts.toLong() - streamSession.attempts - requiredLeaves
            if (mergeBudget < 0) throw CompactionStreamException("compaction_budget_unreachable")
            val minimumMerges = estimateMinimumMergeCalls(
                buildList {
                    previousSummary?.takeIf(String::isNotBlank)?.let(::add)
                    addAll(projected)
                    repeat(requiredLeaves) { add("x") }
                },
                system, mergeTemplate, summaryBudget, outputLimit, mergeBudget,
            )
            if (minimumMerges > mergeBudget) throw CompactionStreamException("compaction_budget_unreachable")
        }
        suspend fun summarizeRange(cursor: CompactionText.Cursor, lane: Int, session: CompactionStreamSession,
                                   adapter: AIProvider): List<String> {
            val summaries = mutableListOf<String>()
            var leafLimit = initialCap
            while (!cursor.finished) {
                currentCoroutineContext().ensureActive()
                val number = if (middle == null) summaries.size + 1 else summaries.size * 2 + lane + 1
                fun prepare(limit: Int): LeafBlock {
                    val planned = plan(cursor, number, limit)
                    if (planned.materialBudget <= 0) throw CompactionStreamException("compaction_budget_unreachable")
                    val candidate = cursor.fork()
                    val chunk = candidate.next(planned.materialBudget)
                    val request = listOf(AgentMessage.UserMessage(content = CompactionSummaryPolicy.independentRequestContent(
                        planned.instruction, number, chunk, cursor.consumedCharacters)))
                    check(CompactionText.estimateRequest(system, emptyList(), request) <= summaryBudget) {
                        "Independent summary block exceeds its input budget"
                    }
                    return LeafBlock(candidate, planned.materialBudget, CompactionText.tokens(chunk), request)
                }
                var pendingLimit = session.materialBudget(leafLimit)
                var pending = prepare(pendingLimit)
                suspend fun checkRemaining() {
                    if (!session.replaying) {
                        checkLeafBudget(summaries, 1 + boundaries(pending.cursor, number + 1).size)
                    }
                }
                checkRemaining()
                val summary = session.summarize(
                    stream = { adapter.completeStream(system, pending.request, emptyList(), reasoningEffort = reasoningEffort) },
                    retryLocalTimeouts = (adapter as? com.aicode.feature.agent.domain.provider.OpenAIAdapter)?.useResponseWebSocket != true,
                    onUpdate = { update -> progressLock.withLock {
                        streams[lane] = update
                        val sibling = streams[1 - lane]
                        val active = if (sibling?.state == CompactionStreamState.RETRYING) sibling else update
                        onStreamUpdate(CompactionPhase.SUMMARIZING, active.copy(
                            attempts = streamSession.attempts, elapsedMs = streamSession.elapsedMs,
                            receivedCharacters = streams.sumOf { it?.receivedCharacters ?: 0L },
                        ))
                    } },
                    onAttempt = onAttempt,
                    requestFingerprint = { CompactionFingerprint().add(system).add((pending.request.single() as AgentMessage.UserMessage).content).finish() },
                    materialBudget = { pendingLimit },
                    onRetry = { error ->
                        if (error.code == "compaction_http_499" || error.code == "compaction_truncated") {
                            val smallerLimit = maxOf(128, minOf(pending.budget, pending.tokens) / 2)
                            if (smallerLimit >= pending.budget) throw error
                            val smaller = prepare(smallerLimit)
                            if (smaller.cursor.consumedCharacters >= pending.cursor.consumedCharacters) throw error
                            pending = smaller
                            pendingLimit = smallerLimit
                            leafLimit = smallerLimit
                        }
                        checkRemaining()
                    },
                )
                currentCoroutineContext().ensureActive()
                val characters = pending.cursor.consumedCharacters - cursor.consumedCharacters
                cursor.commitFrom(pending.cursor)
                session.commitBlock()
                summaries += summary
                progressLock.withLock {
                    streams[lane] = null
                    completedCharacters += characters
                    onLeafSuccess(completedCharacters, ++block)
                }
                leafLimit = minOf(initialCap, pendingLimit * 2)
            }
            return summaries
        }
        val leaves = if (middle == null || secondary == null) {
            summarizeRange(rootCursor, 0, streamSession, provider)
        } else coroutineScope {
            if (!streamSession.replaying && !secondary.replaying) checkLeafBudget(emptyList(), ends.size)
            // 固定原文分界，任一侧截断缩块都不能移动另一侧的游标和检查点。
            val firstRange = rootCursor.fork(middle.consumedCharacters)
            val right = async { summarizeRange(middle, 1, secondary, parallelProvider) }
            val left = summarizeRange(firstRange, 0, streamSession, provider)
            left + right.await()
        }

        val nodes = buildList {
            previousSummary?.takeIf(String::isNotBlank)?.let(::add)
            addAll(leaves)
        }.toMutableList()
        var merges = 0
        var level = 0
        while (nodes.size > 1) {
            currentCoroutineContext().ensureActive()
            level++
            if (level > 32) throw CompactionStreamException("compaction_block_limit")
            onMergeStarted(level)
            val next = mutableListOf<String>()
            var first = 0
            var reduceBlock = 0
            while (first < nodes.size) {
                currentCoroutineContext().ensureActive()
                val count = minOf(CompactionSummaryPolicy.MAX_REDUCE_UNITS, nodes.size - first)
                if (count == 1) {
                    next += nodes[first]
                    first++
                    continue
                }
                if (!streamSession.replaying && streamSession.attempts >= streamPolicy.maxAttempts) throw CompactionStreamException("compaction_budget_unreachable")
                reduceBlock++
                val group = nodes.subList(first, first + count).toList()
                val cursor = ReduceCursor(group)
                var reduceLimit = CompactionSummaryPolicy.MAX_MATERIAL_TOKENS
                val outputs = mutableListOf<String>()
                suspend fun checkMergeBudget(pending: ReduceBlock) {
                    if (streamSession.replaying) return
                    val available = streamPolicy.maxAttempts - streamSession.attempts
                    var required = 1L
                    val projected = (next + outputs).toMutableList()
                    projected += "x"
                    suspend fun appendRemaining(remaining: ReduceCursor, material: List<String>, groupBlock: Int) {
                        while (!remaining.finished) {
                            currentCoroutineContext().ensureActive()
                            if (required >= available) throw CompactionStreamException("compaction_budget_unreachable")
                            val candidate = prepareReduceBlock(remaining, material, system, mergeTemplate,
                                summaryBudget, outputLimit, level, groupBlock, CompactionSummaryPolicy.MAX_MATERIAL_TOKENS)
                            remaining.commitFrom(candidate.cursor)
                            required++
                            projected += "x"
                        }
                    }
                    appendRemaining(pending.cursor.fork(), group, reduceBlock)
                    var remainingFirst = first + count
                    var remainingBlock = reduceBlock
                    while (remainingFirst < nodes.size) {
                        currentCoroutineContext().ensureActive()
                        val size = minOf(CompactionSummaryPolicy.MAX_REDUCE_UNITS, nodes.size - remainingFirst)
                        val material = nodes.subList(remainingFirst, remainingFirst + size).toList()
                        if (size == 1) projected += material.single()
                        else appendRemaining(ReduceCursor(material), material, ++remainingBlock)
                        remainingFirst += size
                    }
                    val futureBudget = available - required
                    if (futureBudget < 0 || estimateMinimumMergeCalls(projected, system, mergeTemplate,
                            summaryBudget, outputLimit, futureBudget, level) > futureBudget) {
                        throw CompactionStreamException("compaction_budget_unreachable")
                    }
                }
                while (!cursor.finished) {
                    currentCoroutineContext().ensureActive()
                    fun prepare(limit: Int) = prepareReduceBlock(cursor, group, system, mergeTemplate,
                        summaryBudget, outputLimit, level, reduceBlock, limit)
                    var pendingLimit = streamSession.materialBudget(reduceLimit)
                    var pending = prepare(pendingLimit)
                    checkMergeBudget(pending)
                    val summary = streamSession.summarize(
                        stream = { provider.completeStream(system, pending.request, emptyList(), reasoningEffort = reasoningEffort) },
                        retryLocalTimeouts = (provider as? com.aicode.feature.agent.domain.provider.OpenAIAdapter)?.useResponseWebSocket != true,
                        onUpdate = { onStreamUpdate(CompactionPhase.MERGING, it) },
                        onAttempt = onAttempt,
                        requestFingerprint = { CompactionFingerprint().add(system).add((pending.request.single() as AgentMessage.UserMessage).content).finish() },
                        materialBudget = { pendingLimit },
                        onRetry = { error ->
                            if (error.code == "compaction_http_499" || error.code == "compaction_truncated") {
                                val smallerLimit = maxOf(128, minOf(pending.budget, pending.parts.sumOf { CompactionText.tokens(it.text) }) / 2)
                                if (smallerLimit < pending.budget) {
                                    val smaller = prepare(smallerLimit)
                                    if (smaller.cursor.position < pending.cursor.position) {
                                        pending = smaller
                                        pendingLimit = smallerLimit
                                        reduceLimit = minOf(reduceLimit, smallerLimit)
                                    } else throw error
                                } else throw error
                            }
                            checkMergeBudget(pending)
                        },
                    )
                    currentCoroutineContext().ensureActive()
                    cursor.commitFrom(pending.cursor)
                    streamSession.commitBlock()
                    outputs += summary
                    reduceLimit = minOf(CompactionSummaryPolicy.MAX_MATERIAL_TOKENS, pending.budget * 2)
                    merges++
                    onMergeSuccess(merges, level)
                }
                next += outputs
                first += count
            }
            if (next.size >= nodes.size && next.sumOf { CompactionText.tokens(it).toLong() } >=
                nodes.sumOf { CompactionText.tokens(it).toLong() }) {
                throw CompactionStreamException("compaction_budget_unreachable")
            }
            nodes.clear()
            nodes.addAll(next)
        }
        currentCoroutineContext().ensureActive()
        return Result(nodes.single(), block, merges, level)
    }

    private fun prepareReduceBlock(
        cursor: ReduceCursor,
        group: List<String>,
        system: String,
        template: String,
        summaryBudget: Int,
        outputLimit: Int,
        level: Int,
        block: Int,
        limit: Int,
    ): ReduceBlock {
        val plan = CompactionSummaryPolicy.planReduce(system, template, summaryBudget, outputLimit,
            level, block, cursor.offset, group.size, group.sumOf { CompactionText.tokens(it).toLong() }, configuredLimit = limit)
        if (plan.materialBudget <= 0) throw CompactionStreamException("compaction_budget_unreachable")
        val candidate = cursor.fork()
        val materialOffset = cursor.offset
        val parts = candidate.next(CompactionSummaryPolicy.MAX_REDUCE_UNITS, plan.materialBudget) { proposed ->
            if (proposed.sumOf { CompactionText.tokens(it.text).toLong() } > plan.materialBudget) return@next false
            val request = CompactionSummaryPolicy.reduceRequestContent(plan.instruction, level,
                block, proposed.map(SummaryPart::text), materialOffset)
            CompactionText.estimateRequest(system, emptyList(), listOf(AgentMessage.UserMessage(content = request))) <= summaryBudget
        }
        val request = listOf(AgentMessage.UserMessage(content = CompactionSummaryPolicy.reduceRequestContent(
            plan.instruction, level, block, parts.map(SummaryPart::text), materialOffset)))
        check(CompactionText.estimateRequest(system, emptyList(), request) <= summaryBudget) { "Merge block exceeds its input budget" }
        return ReduceBlock(candidate, parts, request, plan.materialBudget)
    }

    private suspend fun estimateMinimumMergeCalls(
        initialNodes: List<String>,
        system: String,
        mergeTemplate: String,
        summaryBudget: Int,
        outputLimit: Int,
        maximumCalls: Long,
        initialLevel: Int = 0,
    ): Long {
        var nodes = initialNodes
        var calls = 0L
        var level = initialLevel
        while (nodes.size > 1) {
            currentCoroutineContext().ensureActive()
            level++
            if (level > 32) return maximumCalls + 1
            val next = mutableListOf<String>()
            var first = 0
            var block = 0
            while (first < nodes.size) {
                currentCoroutineContext().ensureActive()
                val count = minOf(CompactionSummaryPolicy.MAX_REDUCE_UNITS, nodes.size - first)
                if (count == 1) {
                    next += nodes[first]
                    first++
                    continue
                }
                block++
                val group = nodes.subList(first, first + count).toList()
                val cursor = ReduceCursor(group)
                while (!cursor.finished) {
                    currentCoroutineContext().ensureActive()
                    val candidate = prepareReduceBlock(cursor, group, system, mergeTemplate, summaryBudget,
                        outputLimit, level, block, CompactionSummaryPolicy.MAX_MATERIAL_TOKENS)
                    cursor.commitFrom(candidate.cursor)
                    next += "x"
                    calls++
                    if (calls > maximumCalls) return calls
                }
                first += count
            }
            nodes = next
        }
        return calls
    }

    private class ReduceCursor private constructor(
        private val units: List<String>,
        private val parent: ReduceCursor?,
        private val parentRevision: Long,
    ) {
        constructor(units: List<String>) : this(units.toList(), null, 0)

        private var index = 0
        private var characterOffset = 0
        private var revision = 0L
        val finished: Boolean get() = index >= units.size
        val position: Long get() = index.toLong() * (Int.MAX_VALUE.toLong() + 1) + characterOffset
        val offset: Long get() = units.take(index).sumOf { it.length.toLong() } + characterOffset

        fun fork(): ReduceCursor = ReduceCursor(units, this, revision).also {
            it.index = index
            it.characterOffset = characterOffset
        }

        fun commitFrom(candidate: ReduceCursor) {
            require(candidate.parent === this && candidate.parentRevision == revision) { "Merge cursor is stale" }
            require(candidate.position > position) { "Merge cursor made no progress" }
            index = candidate.index
            characterOffset = candidate.characterOffset
            revision++
        }

        fun next(maxUnits: Int, budget: Int, fits: (List<SummaryPart>) -> Boolean): List<SummaryPart> {
            require(maxUnits > 0 && budget > 0)
            val result = mutableListOf<SummaryPart>()
            while (!finished && result.size < maxUnits) {
                val source = units[index]
                val remaining = source.substring(characterOffset)
                fun part(text: String, size: Int): SummaryPart = SummaryPart(
                    text = "[summary-unit ${index + 1}, character-offset $characterOffset]\n$text" +
                        if (size < remaining.length) "\n[unit continues]" else "",
                    offset = characterOffset,
                )
                val complete = part(remaining, remaining.length)
                if (CompactionText.tokens(complete.text) <= budget && fits(result + complete)) {
                    result += complete
                    index++
                    characterOffset = 0
                    continue
                }
                if (result.isNotEmpty()) break
                var low = 0
                var high = remaining.length
                while (low < high) {
                    val mid = low + (high - low + 1) / 2
                    val candidate = part(remaining.substring(0, mid), mid)
                    if (CompactionText.tokens(candidate.text) <= budget && fits(listOf(candidate))) low = mid else high = mid - 1
                }
                if (low > 0 && low < remaining.length && remaining[low - 1].isHighSurrogate() && remaining[low].isLowSurrogate()) low--
                check(low > 0) { "A summary fragment cannot fit in the merge input budget" }
                result += part(remaining.substring(0, low), low)
                characterOffset += low
                if (characterOffset == source.length) {
                    index++
                    characterOffset = 0
                }
                break
            }
            check(result.isNotEmpty()) { "Merge cursor made no progress" }
            revision++
            return result
        }
    }
}
