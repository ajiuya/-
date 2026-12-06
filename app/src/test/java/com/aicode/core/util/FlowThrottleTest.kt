package com.aicode.core.util

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FlowThrottleTest {
    @Test
    fun firstValueIsImmediateBurstsKeepOnlyTheLatestAndTheLastValueIsNeverDropped() = runTest {
        val upstream = MutableSharedFlow<Int>(extraBufferCapacity = 16)
        val seen = mutableListOf<Int>()
        val job = launch { upstream.throttleLatest(32).collect { seen += it } }
        runCurrent()

        upstream.emit(1)
        runCurrent()
        assertEquals(listOf(1), seen)

        // 节流窗口内的突发只保留最新值，并在窗口结束时发出。
        upstream.emit(2)
        upstream.emit(3)
        upstream.emit(4)
        runCurrent()
        assertEquals(listOf(1), seen)
        advanceTimeBy(33)
        runCurrent()
        assertEquals(listOf(1, 4), seen)

        // 安静超过一个周期后，新值不再额外等待。
        advanceTimeBy(100)
        upstream.emit(5)
        runCurrent()
        assertEquals(listOf(1, 4, 5), seen)
        job.cancel()
    }

    @Test
    fun completingUpstreamStillDeliversTheFinalValue() = runTest {
        // t=0 立即发出；t=5/10 的值在窗口内合并为最新的 "abc"；上游结束前的最后一个值一定会发出。
        val values = flow {
            emit("a")
            delay(5); emit("ab")
            delay(5); emit("abc")
            delay(40); emit("abcd")
        }.throttleLatest(32).toList()
        assertEquals(listOf("a", "abc", "abcd"), values)
    }
}
