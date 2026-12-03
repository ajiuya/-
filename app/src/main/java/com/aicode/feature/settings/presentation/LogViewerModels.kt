package com.aicode.feature.settings.presentation

enum class LogSourceTab { APP, AI, CRASH }

enum class LogLevelFilter { ALL, ERROR, WARN_PLUS, INFO_PLUS }

enum class LogSearchMode { FILTER, FIND }

data class LogFileItem(
    val fileName: String,
    val displayName: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val subLabel: String? = null,
    val identity: String = ""
)

data class AiLogBlock(
    val id: String,
    val seq: Int,
    val requestTime: String,
    val providerModel: String,
    val methodUrl: String,
    val responseHeader: String? = null,
    val responseTime: String? = null,
    val isError: Boolean = false,
    val isStream: Boolean = false,
    val byteRanges: List<LongRange> = emptyList(),
    val approxBytes: Long = 0L,
    val fileIdentity: String = ""
)

data class AiLogDetail(
    val requestBody: String,
    val responseBody: String?,
    val rawText: String,
    val truncated: Boolean = false
)

data class TailLinesResult(
    val visibleLines: List<String>,
    val totalLines: Int,
    val hasMoreEarlier: Boolean,
    val truncated: Boolean = false
)

data class LogViewerUiState(
    val source: LogSourceTab = LogSourceTab.APP,
    val files: List<LogFileItem> = emptyList(),
    val selectedFileName: String? = null,
    val selectedFileIdentity: String? = null,
    val filterServerName: String? = null,
    val filterTag: String? = null,
    val levelFilter: LogLevelFilter = LogLevelFilter.ALL,
    val maxVisibleLines: Int = INITIAL_LOG_LINES,
    val maxVisibleAiBlocks: Int = INITIAL_AI_BLOCKS,
    val content: String = "",
    val aiBlocks: List<AiLogBlock> = emptyList(),
    val aiBlockDetails: Map<String, AiLogDetail> = emptyMap(),
    val aiDetailsLoading: Set<String> = emptySet(),
    val totalLines: Int = 0,
    val shownLines: Int = 0,
    val hasMoreEarlier: Boolean = false,
    val truncated: Boolean = false,
    val loading: Boolean = false,
    val operationRunning: Boolean = false,
    val error: String? = null
) {
    companion object {
        const val INITIAL_LOG_LINES = 800
        const val LOG_LINES_PAGE_STEP = 1000
        const val MAX_LOG_LINES = 10_000
        const val INITIAL_AI_BLOCKS = 25
        const val AI_BLOCKS_PAGE_STEP = 25
        const val MAX_AI_BLOCKS = 1000
        const val MAX_PREVIEW_CHARS = 1024 * 1024
        const val MAX_DETAIL_CHARS = 1024 * 1024
        const val MAX_DETAIL_CACHE_CHARS = 2 * 1024 * 1024
    }
}
