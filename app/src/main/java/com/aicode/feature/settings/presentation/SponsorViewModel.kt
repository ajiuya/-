package com.aicode.feature.settings.presentation

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.feature.settings.data.remote.SponsorCatalog
import com.aicode.feature.settings.data.remote.SponsorCatalogData
import com.aicode.feature.settings.data.remote.SponsorMethod
import com.aicode.feature.settings.data.remote.SponsorUser
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class SponsorUiState(
    val methods: List<SponsorMethod> = SponsorCatalog.DEFAULT_METHODS,
    val users: List<SponsorUser> = emptyList(),
    val isRefreshing: Boolean = false,
    @param:StringRes val errorMessage: Int? = null
)

@HiltViewModel
class SponsorViewModel private constructor(
    private val loadCatalog: suspend () -> Result<SponsorCatalogData>
) : ViewModel() {
    @Inject
    constructor(catalog: SponsorCatalog) : this(catalog::fetchLatest)

    private val _uiState = MutableStateFlow(SponsorUiState())
    val uiState: StateFlow<SponsorUiState> = _uiState.asStateFlow()
    private var refreshJob: Job? = null
    private var refreshGeneration = 0L

    @MainThread
    fun fetchLatest() = refresh(clearExistingUsers = true)

    @MainThread
    fun refresh(clearExistingUsers: Boolean = false) {
        val generation = ++refreshGeneration
        refreshJob?.cancel()
        _uiState.update {
            it.copy(
                users = if (clearExistingUsers) emptyList() else it.users,
                isRefreshing = true,
                errorMessage = null
            )
        }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                loadCatalog()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
            val context = currentCoroutineContext()
            context.ensureActive()
            if (refreshGeneration != generation || refreshJob !== context.job) return@launch
            val failure = result.exceptionOrNull()
            if (failure is CancellationException) throw failure
            val data = result.getOrNull()
            _uiState.update {
                if (data == null) {
                    it.copy(isRefreshing = false, errorMessage = R.string.sponsor_refresh_failed_short)
                } else {
                    it.copy(methods = data.methods, users = data.users, isRefreshing = false, errorMessage = null)
                }
            }
        }
        refreshJob = job
        job.start()
    }

    companion object {
        internal fun create(loadCatalog: suspend () -> Result<SponsorCatalogData>): SponsorViewModel =
            SponsorViewModel(loadCatalog)
    }
}
