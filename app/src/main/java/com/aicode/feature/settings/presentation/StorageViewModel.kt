package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress
import com.aicode.feature.settings.domain.model.CleanupKind
import com.aicode.feature.settings.domain.model.DeviceSpace
import com.aicode.feature.settings.domain.model.StorageCategory
import com.aicode.feature.settings.domain.model.StorageDetailKey
import com.aicode.feature.settings.domain.model.StorageEntry
import com.aicode.feature.settings.domain.service.StorageUsageScanner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class StorageUiState(
    /** 已算出的分类；扫描中时逐项填充，缺项界面显示「统计中」。 */
    val entries: Map<StorageCategory, StorageEntry> = emptyMap(),
    val scanning: Boolean = false,
    val deviceSpace: DeviceSpace = DeviceSpace(0, 0),
    val expanded: Set<StorageCategory> = emptySet(),
    val cleaning: Boolean = false,
    val selectedCleanup: Set<CleanupKind> = setOf(CleanupKind.Caches, CleanupKind.Logs),
    /** 上一次清理释放的字节数，非空时界面给出提示。 */
    val freedBytes: Long? = null,
    val error: Int? = null
) {
    val totalBytes: Long get() = entries.values.sumOf { it.bytes }

    /** 各可清理项当前大小；未统计完的项按 0 计，界面据此禁用按钮。 */
    val cleanableSizes: Map<CleanupKind, Long>
        get() = mapOf(
            CleanupKind.Caches to (entries[StorageCategory.Caches]?.bytes ?: 0L),
            CleanupKind.Logs to (entries[StorageCategory.Logs]?.bytes ?: 0L),
            CleanupKind.ToolOutput to aiConfigDetail(StorageDetailKey.TOOL_OUTPUT),
            CleanupKind.VisionSessions to aiConfigDetail(StorageDetailKey.VISION_SESSIONS)
        )

    val selectedBytes: Long
        get() = cleanableSizes.filterKeys { it in selectedCleanup }.values.sum()

    private fun aiConfigDetail(key: String): Long =
        entries[StorageCategory.AiConfig]?.details?.firstOrNull { it.key == key }?.bytes ?: 0L
}

@HiltViewModel
class StorageViewModel @Inject constructor(
    private val scanner: StorageUsageScanner
) : ViewModel() {

    private val _state = MutableStateFlow(StorageUiState())
    val state: StateFlow<StorageUiState> = _state.asStateFlow()

    /** 单独持有扫描协程：清理完成后触发的重扫不能把清理自身也取消掉。 */
    private var scanJob: Job? = null

    init {
        refresh()
    }

    fun refresh(clearMessage: Boolean = true) {
        scanJob?.cancel()
        _state.update {
            it.copy(
                entries = emptyMap(),
                scanning = true,
                deviceSpace = scanner.deviceSpace(),
                freedBytes = if (clearMessage) null else it.freedBytes,
                error = if (clearMessage) null else it.error
            )
        }
        scanJob = viewModelScope.launch {
            scanner.scan().collect { entry ->
                _state.update { s -> s.copy(entries = s.entries + (entry.category to entry)) }
            }
            _state.update { it.copy(scanning = false) }
        }
    }

    fun toggleExpanded(category: StorageCategory) {
        _state.update {
            val expanded = if (category in it.expanded) it.expanded - category else it.expanded + category
            it.copy(expanded = expanded)
        }
    }

    fun toggleCleanup(kind: CleanupKind) {
        _state.update {
            if (it.cleaning) return@update it
            val selected = if (kind in it.selectedCleanup) it.selectedCleanup - kind else it.selectedCleanup + kind
            it.copy(selectedCleanup = selected)
        }
    }

    internal suspend fun refreshApkIndex() {
        val entry = scanner.apkIndexEntry()
        _state.update { it.copy(entries = it.entries + (entry.category to entry)) }
    }

    fun cleanApkIndex() {
        if ((_state.value.entries[StorageCategory.ApkIndex]?.bytes ?: 0L) <= 0L) return
        runCleanup { scanner.cleanApkIndex() }
    }

    fun clean(kinds: List<CleanupKind>) {
        if (kinds.isEmpty()) return
        val targets = kinds.distinct()
        runCleanup { targets.sumOf { scanner.clean(it) } }
    }

    private fun runCleanup(operation: suspend () -> Long) {
        if (_state.value.cleaning) return
        _state.update { it.copy(cleaning = true, freedBytes = null, error = null) }
        viewModelScope.launch {
            try {
                val freed = operation()
                _state.update { it.copy(freedBytes = freed) }
                refresh(clearMessage = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ApkAnalysisProgress.Busy) {
                _state.update { it.copy(error = R.string.apk_cache_busy) }
            } catch (_: Exception) {
                _state.update { it.copy(error = R.string.storage_cleanup_failed) }
            } finally {
                _state.update { it.copy(cleaning = false) }
            }
        }
    }
}
