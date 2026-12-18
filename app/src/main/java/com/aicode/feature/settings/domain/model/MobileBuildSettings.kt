package com.aicode.feature.settings.domain.model

data class MobileBuildSettings(
    val enabled: Boolean = false,
    val gradleHeapMb: Int = 3072,
    val daemonEnabled: Boolean = false,
    val parallelEnabled: Boolean = false,
    val maxWorkers: Int = 1,
    val testHeapMb: Int = 3072,
    val kotlinIncrementalEnabled: Boolean = false,
    val configurationCacheEnabled: Boolean = false,
    val testMaxParallelForks: Int = 1
) {
    companion object {
        val GRADLE_HEAP_OPTIONS = listOf(2048, 2560, 3072, 3584, 4096, 4608, 5120)
        val WORKER_OPTIONS = (1..4).toList()
        val TEST_FORK_OPTIONS = listOf(1, 2)
        val TEST_HEAP_OPTIONS = GRADLE_HEAP_OPTIONS
    }
}
