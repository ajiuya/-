package com.aicode.feature.apkanalysis.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

internal object ApkAnalysisProgress {
    sealed interface Stage {
        data object Analyzing : Stage
        data class Dex(val current: Int, val total: Int) : Stage
    }

    class Busy : IllegalStateException()

    val gate = Mutex()
    private val stage = MutableStateFlow<Stage?>(null)
    val state = stage.asStateFlow()

    fun begin() {
        stage.value = Stage.Analyzing
    }

    fun processingDex(current: Int, total: Int) {
        if (stage.value != null) stage.value = Stage.Dex(current, total)
    }

    fun finishDex() {
        if (stage.value is Stage.Dex) stage.value = Stage.Analyzing
    }

    fun reset() {
        stage.value = null
    }

    fun <T> whileIdle(action: () -> T): T {
        if (!gate.tryLock()) throw Busy()
        return try {
            action()
        } finally {
            gate.unlock()
        }
    }
}
