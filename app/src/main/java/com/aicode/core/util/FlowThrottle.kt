package com.aicode.core.util

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform

/**
 * 最新值节流：首个值立即发出，之后每 [periodMillis] 至多发出一次；节流期间到达的值只保留最新一个，
 * 上游安静后最后一个值一定会发出（不像 sample 那样可能吞掉末尾）。
 *
 * 用于流式增量这类高频状态：下游（如 UI 重组）只关心最新内容，逐个处理中间值只会白白消耗主线程。
 */
fun <T> Flow<T>.throttleLatest(periodMillis: Long): Flow<T> {
    require(periodMillis > 0) { "periodMillis must be positive" }
    return conflate().transform { value ->
        emit(value)
        delay(periodMillis)
    }
}
