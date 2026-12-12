package com.aicode.feature.agent.presentation.component

import com.mikepenz.markdown.model.State as MarkdownParseState
import com.mikepenz.markdown.model.parseMarkdownFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MarkdownRenderCacheTest {
    private suspend fun parsed(text: String) =
        parseMarkdownFlow(content = text).first { it is MarkdownParseState.Success } as MarkdownParseState.Success

    @Test
    fun exactSourcesAreChargedOnceIndentationStaysDistinctAndOversizeStillReachesItsConsumer() = runTest {
        val state = parseMarkdownFlow(content = "**all text**").first { it is MarkdownParseState.Success } as MarkdownParseState.Success
        val weight = markdownAstWeight(state.content, state)
        val cache = MarkdownRenderCache(maxEntries = 2, maxWeight = weight, parse = { state })
        cache.put(state)
        cache.put(state)
        assertSame(state, cache.get(state.content))
        assertNull(cache.get("    ${state.content}"))
        assertEquals(1, cache.stats().entries)
        assertEquals(weight, cache.stats().weight)
        val oversize = MarkdownRenderCache(maxEntries = 2, maxWeight = weight - 1, parse = { state })
        assertSame(state, oversize.resolve(state.content))
        assertNull(oversize.get(state.content))
        assertEquals(0L, oversize.stats().weight)
        assertEquals("**all text**", state.content)
        val exact = MarkdownRenderCache()
        val plainTask = async { exact.resolve("text") }
        val indentedTask = async { exact.resolve("    text") }
        val plain = plainTask.await() as MarkdownParseState.Success
        val indented = indentedTask.await() as MarkdownParseState.Success
        assertEquals("text", plain.content)
        assertEquals("    text", indented.content)
        assertNotEquals(plain.node.children.first().type, indented.node.children.first().type)
        assertSame(plain, exact.get("text"))
        assertSame(indented, exact.get("    text"))
        assertEquals(2, exact.stats().entries)
    }

    @Test
    fun independentHistoryIsNotEvictedWhenAReplyStartsWithItsEntireText() = runTest {
        val cache = MarkdownRenderCache(maxEntries = 8)
        val history = "A message shared across replies. ".repeat(5)
        val original = cache.resolve(history) as MarkdownParseState.Success
        cache.resolve(history + "unrelated new message")
        assertSame(original, cache.get(history))
    }

    @Test
    fun streamingPrefixesCollapseToTheLongestWithoutEvictingHistory() = runTest {
        val history = parsed("history message ".repeat(8))
        val short = parsed("ok")
        val cache = MarkdownRenderCache(maxEntries = 3)
        cache.put(history)
        cache.put(short)
        val reply = "streaming reply body ".repeat(20)
        // 一条回复流式增长时的多个中间前缀：容量只有 3，若全部保留会把历史消息挤掉。
        for (length in listOf(80, 160, 240, 320, reply.length)) {
            cache.put(parsed(reply.take(length)), streamKey = "reply:content")
        }
        assertSame(history, cache.get(history.content))
        assertSame(short, cache.get("ok"))
        assertNotNull(cache.get(reply))
        assertNull(cache.get(reply.take(320)))
        assertEquals(3, cache.stats().entries)
        // 独立的短消息即使是新文本的前缀也保留。
        cache.put(parsed("ok" + " then a much longer follow-up message".repeat(3)))
        assertSame(short, cache.get("ok"))
    }

    @Test
    fun exactHitsShareOneSnapshotUntilTheLastOwnerMovesOn() = runTest {
        val cache = MarkdownRenderCache(maxEntries = 2)
        val text = "common starting text ".repeat(5)
        val first = cache.resolve(text, "reply:content") as MarkdownParseState.Success
        assertSame(first, cache.resolve(text, "reply:reasoning"))
        assertEquals(1, cache.stats().entries)
        assertEquals(markdownAstWeight(text, first), cache.stats().weight)

        val next = cache.resolve(text + "more", "reply:content") as MarkdownParseState.Success
        assertSame(first, cache.get(text))
        assertSame(first, cache.getBestPrefix(text + "thinking", "reply:reasoning"))
        assertNull(cache.getBestPrefix(text + "thinking", "other:content"))
        assertSame(next, cache.resolve(next.content, "reply:reasoning"))
        assertNull(cache.get(text))
        assertEquals(1, cache.stats().entries)
        assertEquals(markdownAstWeight(next.content, next), cache.stats().weight)
    }

    @Test
    fun manyShortLivedOwnersPromoteOneSharedSnapshotToBoundedHistory() = runTest {
        val cache = MarkdownRenderCache(maxEntries = 2)
        val shared = parsed("common prefix")
        val next = parsed("next snapshot")
        cache.put(shared, "0:content")
        repeat(128) { assertSame(shared, cache.resolve(shared.content, "$it:content")) }
        assertEquals(1, cache.stats().entries)
        assertEquals(markdownAstWeight(shared.content, shared), cache.stats().weight)
        assertNull(cache.getBestPrefix(shared.content + " more", "0:content"))
        assertNull(cache.getBestPrefix(shared.content + " more", "127:content"))
        repeat(128) { cache.put(next, "$it:content") }
        assertSame(shared, cache.get(shared.content))
        assertSame(next, cache.get(next.content))
        cache.put(parsed("another history entry"))
        assertNull(cache.get(shared.content))
        assertEquals(2, cache.stats().entries)
    }

    @Test
    fun hittingHistoryReleasesThePreviousFrameAndFinalizingAnExactHitProtectsIt() = runTest {
        val cache = MarkdownRenderCache(maxEntries = 3)
        val text = "independent history ".repeat(6)
        val history = cache.resolve(text)
        cache.resolve("old", "reply:content")
        assertSame(history, cache.resolve(text, "reply:content"))
        assertNull(cache.get("old"))
        val final = cache.resolve(text + "continued", "reply:content")
        assertSame(history, cache.get(text))
        assertSame(final, cache.resolve(text + "continued"))
        cache.resolve("replacement", "reply:content")
        assertSame(final, cache.get(text + "continued"))
        assertSame(history, cache.get(text))
    }

    @Test
    fun sharedParseRegistersBothStreamsButNotACancelledHistoryConsumer() = runTest {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val shared = parsed("shared snapshot")
        var calls = 0
        val cache = MarkdownRenderCache(parse = {
            calls++
            entered.complete(Unit)
            finish.await()
            shared
        })
        val cancelled = async { cache.resolve(shared.content) }
        entered.await()
        val body = async(start = CoroutineStart.UNDISPATCHED) { cache.resolve(shared.content, "a:content") }
        val reasoning = async(start = CoroutineStart.UNDISPATCHED) { cache.resolve(shared.content, "b:reasoning") }
        cancelled.cancelAndJoin()
        finish.complete(Unit)
        assertSame(shared, body.await())
        assertSame(shared, reasoning.await())
        assertEquals(1, calls)
        cache.put(parsed("new body"), "a:content")
        assertSame(shared, cache.get(shared.content))
        cache.put(parsed("new reasoning"), "b:reasoning")
        assertNull(cache.get(shared.content))
    }

    @Test
    fun oversizeReplacementIsDeliveredButLeavesThePreviousStreamSnapshotAvailable() = runTest {
        val previous = parsed("short")
        val large = parsed("short " + "x".repeat(1024))
        val budget = markdownAstWeight(previous.content, previous)
        val cache = MarkdownRenderCache(maxEntries = 1, maxWeight = budget, parse = { large })
        cache.put(previous, "reply:content")
        assertSame(large, cache.resolve(large.content, "reply:content"))
        assertNull(cache.get(large.content))
        assertSame(previous, cache.getBestPrefix(large.content, "reply:content"))
        assertEquals(budget, cache.stats().weight)
    }

    @Test
    fun sameAstRequestSharesParserAndCancellingOneConsumerDoesNotCancelAnother() = runTest {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val state = parseMarkdownFlow(content = "# title\n\nbody").first { it is MarkdownParseState.Success } as MarkdownParseState.Success
        var calls = 0
        val cache = MarkdownRenderCache(parse = { calls++; entered.complete(Unit); finish.await(); state })
        val first = async { cache.resolve(state.content) }
        entered.await()
        val second = async { cache.resolve(state.content) }
        kotlinx.coroutines.yield()
        first.cancelAndJoin()
        finish.complete(Unit)
        assertSame(state, second.await())
        assertEquals(1, calls)
    }
}
