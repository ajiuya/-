package com.aicode.feature.settings.presentation

import android.net.Uri
import androidx.lifecycle.ViewModel
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.runtime.ChrootInspection
import java.util.UUID
import com.aicode.R
import com.aicode.core.util.FileLogger
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.chroot.ChrootRemovalBusyException
import com.aicode.feature.agent.domain.container.chroot.ChrootRemovalDiagnostic
import com.aicode.feature.agent.domain.container.chroot.ChrootRemovalException
import com.aicode.feature.agent.domain.container.chroot.ChrootRemovalPhase
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorization
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeRemoval
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeState
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeUserActions
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.settings.data.repository.ChrootImportCopy
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.ExecutionModeRepository
import com.aicode.feature.settings.data.repository.RootAccessSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

internal enum class ChrootInstanceAction {
    CREATE, STOP, REMOVE, REPAIR_JOURNAL, RECOVER_REMOVE, INSPECT, RECONCILE, EXPORT, RESTORE;

    val transfer: Boolean get() = this == EXPORT || this == RESTORE

    val removesProfile: Boolean get() = this == REMOVE || this == RECOVER_REMOVE
}

/** Shared by the list, edit sheet and both stages of explicit user confirmation. */
internal fun ChrootInstanceAction.isAvailable(
    profile: ContainerProfile,
    state: LocalRuntimeState?,
    root: RootAccessState
): Boolean {
    if (!profile.isChroot || state == null || state.busy || state.instance != profile.chrootInstance) return false
    val rootAvailable = root.enabled && state.rootEnabled
    val healthy = state.journalHealthy && !state.recoveryRequired && !state.removalPending && !state.unpublishedInstall
    return when (this) {
        ChrootInstanceAction.CREATE -> rootAvailable && healthy && state.instance == null
        ChrootInstanceAction.RESTORE -> rootAvailable && healthy && state.instance == null && !profile.isBuiltin &&
            profile.chrootHostDirectories.isEmpty() && !profile.shareHostRoot && profile.env.isEmpty()
        ChrootInstanceAction.EXPORT, ChrootInstanceAction.INSPECT, ChrootInstanceAction.RECONCILE ->
            rootAvailable && state.instance != null && state.journalHealthy && state.activeLaunches == 0 && state.authorizedOwners == 0 &&
                when (this) {
                    ChrootInstanceAction.EXPORT -> healthy
                    ChrootInstanceAction.RECONCILE -> state.installationReconciliationAvailable
                    else -> true
                }
        ChrootInstanceAction.STOP -> healthy && state.instance != null
        ChrootInstanceAction.REMOVE -> rootAvailable && healthy
        ChrootInstanceAction.REPAIR_JOURNAL -> rootAvailable && state.journalRepairAvailable
        ChrootInstanceAction.RECOVER_REMOVE -> rootAvailable && state.instance != null &&
            (state.journalHealthy || state.journalRepairAvailable)
    }
}

internal fun chrootRemovalAction(state: LocalRuntimeState?): ChrootInstanceAction =
    if (state?.instance != null && (state.recoveryRequired || !state.journalHealthy || state.removalPending)) {
        ChrootInstanceAction.RECOVER_REMOVE
    } else ChrootInstanceAction.REMOVE

internal sealed interface ChrootConfirmation {
    val rootState: RootAccessState

    data class Instance(
        val action: ChrootInstanceAction,
        val profile: ContainerProfile,
        override val rootState: RootAccessState,
        val snapshot: ContainerProfileSnapshot,
        val importCopy: ChrootImportCopy? = null
    ) : ChrootConfirmation

    data class Authorization(val authorization: LocalRuntimeAuthorization) : ChrootConfirmation {
        override val rootState: RootAccessState get() = authorization.rootState
    }
}

internal data class ChrootSettingsUiState(
    val states: Map<String, LocalRuntimeState> = emptyMap(),
    val rootState: RootAccessState = RootAccessState(),
    val pendingAuthorizations: List<LocalRuntimeAuthorization> = emptyList(),
    val confirmation: ChrootConfirmation? = null,
    val workingProfileId: String? = null,
    val workingAction: ChrootInstanceAction? = null,
    val error: Int? = null,
    val addition: ContainerProfileAdditionUiState? = null,
    val info: Int? = null,
    val inspection: ChrootInspection? = null,
    val transferred: Long = 0L,
    val errorDiagnostic: String? = null
)

@HiltViewModel
internal class ChrootSettingsViewModel @Inject constructor(
    private val runtime: LocalRuntimeUserActions,
    private val containers: ContainerSettingsRepository,
    private val rootSettings: RootAccessSettingsRepository,
    private val modeSettings: ExecutionModeRepository,
    private val modeHolder: ExecutionModeHolder
) : ViewModel() {
    private val _uiState = MutableStateFlow(ChrootSettingsUiState())
    val uiState = _uiState.asStateFlow()
    private var additionJob: Job? = null
    private var transferJob: Job? = null

    fun vitals(profile: ContainerProfile) = runtime.observeChrootVitals(profile)

    fun requestRestore(name: String) {
        if (name.isBlank() || name.length > 80 || name.any(Char::isISOControl) || _uiState.value.confirmation != null) return
        val profile = ContainerProfile(UUID.randomUUID().toString(), name.trim(), RootfsSource.LocalFile("chroot-snapshot:arm64-v8a"),
            null, isBuiltin = false, localRuntime = LocalContainerRuntime.CHROOT, createdAt = System.currentTimeMillis())
        runAction(profile.id, null) {
            val snapshot = containers.captureProfileSnapshot()
            val root = rootSettings.snapshot()
            require(snapshot.profiles.none { it.id == profile.id } && ChrootInstanceAction.RESTORE.isAvailable(profile, runtime.state(profile), root))
            containers.checkProfileSnapshot(snapshot)
            _uiState.update { it.copy(confirmation = ChrootConfirmation.Instance(ChrootInstanceAction.RESTORE, profile, root, snapshot)) }
        }
    }

    fun cancelTransfer() { if (_uiState.value.workingAction?.transfer == true) transferJob?.cancel() }

    init {
        viewModelScope.launch {
            combine(containers.customProfilesFlow, runtime.changes, rootSettings.state) {
                    profiles, _, root -> profiles to root
            }.collect { (profiles, root) ->
                _uiState.update { state ->
                    state.copy(
                        states = profiles.filter { it.isChroot }.associate { it.id to runtime.state(it) },
                        rootState = root,
                        pendingAuthorizations = emptyList()
                    )
                }
            }
        }
    }

    /**
     * Add/Import is itself the reviewed creation consent. This is never invoked by a collector,
     * profile restoration or an edit. Existing manual lifecycle confirmations remain separate.
     */
    fun addProfileFromUser(addition: ContainerProfileAddition, rootAtConsent: RootAccessState) {
        if (_uiState.value.workingProfileId != null || _uiState.value.confirmation != null ||
            _uiState.value.addition?.profileId == addition.profile.id) return
        val request = addition.copy(profile = immutableContainerProfile(addition.profile))
        val profile = request.profile
        _uiState.update { it.copy(addition = ContainerProfileAdditionUiState(profile.id, profile.name, profile.isChroot)) }
        additionJob = runAction(
            profile.id,
            null,
            onFailure = { reason ->
                _uiState.update { state -> state.copy(addition = state.addition?.let {
                    it.copy(error = if (it.saved) reason else R.string.container_profile_add_failed)
                }) }
            },
            onCancelled = {
                _uiState.update { state -> state.copy(addition = state.addition?.copy(cancelled = true)) }
            }
        ) {
            // The typed request is not authority: independently reject existing identities/instances.
            val before = containers.captureProfileSnapshot()
            require(before.profiles.none { it.id == profile.id } && profile.chrootInstance == null)
            val expectedRoot = if (profile.isChroot) {
                rootSettings.snapshot().also {
                    if (it != rootAtConsent) throw CancellationException("Root authority changed after Add")
                }
            } else null
            val persisted = persistContainerProfileAddition(containers, request) {
                _uiState.update { state -> state.copy(addition = state.addition?.copy(saved = true)) }
            }
            currentCoroutineContext().ensureActive()
            if (profile.isChroot) {
                val snapshot = containers.captureProfileSnapshot()
                val fresh = snapshot.profiles.singleOrNull { it.id == profile.id }
                    ?: throw CancellationException("Added configuration disappeared")
                if (fresh != persisted) throw CancellationException("Added configuration changed")
                require(fresh.isChroot && !fresh.isBuiltin && fresh.chrootInstance == null)
                val root = checkNotNull(expectedRoot)
                if (rootSettings.snapshot() != root) throw CancellationException("Root authority changed during Add")
                if (!root.enabled) throw AddRootDisabled()
                val state = runtime.state(fresh)
                if (state.unpublishedInstall) throw UnpublishedInstall()
                require(state.rootEnabled && state.journalHealthy && !state.recoveryRequired && !state.busy && state.instance == null) {
                    "CHROOT authority or cleanup state is unavailable"
                }
                containers.checkProfileSnapshot(snapshot)
                currentCoroutineContext().ensureActive()
                _uiState.update { it.copy(workingAction = ChrootInstanceAction.CREATE,
                    addition = it.addition?.copy(creatingInstance = true)) }
                // Runtime verifies actual system Root and owns publication. Never upsert an instance here.
                runtime.createInstanceFromUser(fresh, root)
            }
            _uiState.update { it.copy(addition = it.addition?.copy(completed = true)) }
        }
    }

    fun rejectChangedAddition() {
        if (_uiState.value.workingProfileId != null) return
        _uiState.update { it.copy(addition = ContainerProfileAdditionUiState(
            "", "", false, inProgress = false, error = R.string.container_chroot_summary_stale
        )) }
    }

    /** Cancels only the explicit add job; a suspended save must not dispatch a late creation. */
    fun cancelAddition() {
        if (_uiState.value.addition?.inProgress == true) additionJob?.cancel()
    }

    fun clearAdditionResult() {
        if (_uiState.value.addition?.inProgress != true) _uiState.update { it.copy(addition = null) }
    }

    fun requestInstanceAction(profileId: String, action: ChrootInstanceAction) {
        runAction(profileId, null, reportRemovalFailure = action.removesProfile) {
            val snapshot = containers.captureProfileSnapshot()
            val profile = snapshot.profiles.firstOrNull { it.id == profileId && it.isChroot }
                ?: error("CHROOT profile is no longer available")
            val root = rootSettings.snapshot()
            val state = runtime.state(profile)
            require(action != ChrootInstanceAction.RESTORE)
            val reviewedAction = if (action == ChrootInstanceAction.REMOVE) chrootRemovalAction(state) else action
            if (state.unpublishedInstall && reviewedAction != ChrootInstanceAction.REPAIR_JOURNAL) throw UnpublishedInstall()
            require(reviewedAction.isAvailable(profile, state, root)) { "CHROOT action is unavailable" }
            val copy = if (reviewedAction.removesProfile) {
                require(snapshot.selectedProfileId != profile.id || snapshot.chrootRemovalFallback(profile) != null)
                containers.reviewChrootImportCopy(snapshot, profile)
            } else null
            containers.checkProfileSnapshot(snapshot)
            _uiState.update { it.copy(confirmation = ChrootConfirmation.Instance(reviewedAction, profile, root, snapshot, copy)) }
        }
    }

    // Kept for existing settings callbacks. Actual execution sources now bind under runtime policy.
    @Suppress("UNUSED_PARAMETER")
    fun requestAuthorization(request: LocalRuntimeAuthorization) = Unit

    fun cancelConfirmation() {
        if (_uiState.value.workingProfileId == null) _uiState.update { it.copy(confirmation = null) }
    }

    // Both result dialogs use the existing settings dismissal callback.
    fun clearError() = _uiState.update { it.copy(error = null, info = null, inspection = null, errorDiagnostic = null) }

    fun confirm() = confirmAction(null, null)

    fun confirmTransfer(uri: Uri, password: CharArray) = confirmAction(uri, password)

    private fun confirmAction(uri: Uri?, password: CharArray?) {
        val confirmation = _uiState.value.confirmation as? ChrootConfirmation.Instance
        if (confirmation == null || _uiState.value.workingProfileId != null || confirmation.action.transfer != (uri != null && password != null)) {
            password?.fill('\u0000')
            return
        }
        _uiState.update { it.copy(confirmation = null, transferred = 0) }
        val job = runAction(confirmation.profile.id, confirmation.action, onCancelled = {
            if (confirmation.action.transfer) _uiState.update { it.copy(error = R.string.chroot_transfer_cancelled) }
        }) {
            if (confirmation.action.removesProfile) {
                FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.ROOT_STATE.name};event=BEGIN")
            }
            require(rootSettings.snapshot() == confirmation.rootState) { "Root authority changed; review a new summary" }
            if (confirmation.action.removesProfile) {
                FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.ROOT_STATE.name};event=END")
            }
            containers.checkProfileSnapshot(confirmation.snapshot)
            val profile = confirmation.profile
            if (confirmation.action.removesProfile) {
                FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.PROFILE_SNAPSHOT.name};event=BEGIN")
                val current = containers.captureProfileSnapshot()
                FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.PROFILE_SNAPSHOT.name};event=END")
                containers.checkProfileSnapshot(confirmation.snapshot)
                if (current.chrootRemovalFallback(profile) != confirmation.snapshot.chrootRemovalFallback(profile)) {
                    throw CancellationException("CHROOT removal fallback changed after review")
                }
            }
            val state = runtime.state(profile)
            if (state.unpublishedInstall && confirmation.action != ChrootInstanceAction.REPAIR_JOURNAL) throw UnpublishedInstall()
            require(confirmation.action.isAvailable(profile, state, confirmation.rootState)) { "CHROOT action is no longer available" }
            when (confirmation.action) {
                ChrootInstanceAction.INSPECT -> {
                    val report = runtime.inspectChrootFromUser(profile, confirmation.rootState)
                    _uiState.update { it.copy(inspection = report) }
                }
                ChrootInstanceAction.RECONCILE -> {
                    runtime.reconcileChrootFromUser(profile, confirmation.rootState)
                    _uiState.update { it.copy(info = R.string.chroot_maintenance_done) }
                }
                ChrootInstanceAction.EXPORT, ChrootInstanceAction.RESTORE -> {
                    val document = requireNotNull(uri)
                    val secret = requireNotNull(password)
                    val progress: (Long) -> Unit = { bytes ->
                        _uiState.update { if (it.workingProfileId == profile.id && bytes / 1048576 != it.transferred / 1048576) it.copy(transferred = bytes) else it }
                    }
                    if (confirmation.action == ChrootInstanceAction.EXPORT) {
                        runtime.exportChrootFromUser(profile, confirmation.rootState, document, secret, progress)
                    } else {
                        require(confirmation.snapshot.profiles.none { it.id == profile.id })
                        runtime.restoreChrootFromUser(profile, confirmation.rootState, document, secret, progress)
                    }
                    _uiState.update { it.copy(info = R.string.chroot_maintenance_done) }
                }
                ChrootInstanceAction.CREATE -> runtime.createInstanceFromUser(profile, confirmation.rootState)
                ChrootInstanceAction.STOP -> {
                    require(runtime.stopInstance(checkNotNull(state.instance)) == LocalRuntimeCleanup.VERIFIED) {
                        "CHROOT stop did not verify complete cleanup"
                    }
                }
                ChrootInstanceAction.REMOVE -> {
                    runtime.removeInstanceFromUser(profile, confirmation.rootState)
                    finishRemoval(confirmation)
                }
                ChrootInstanceAction.REPAIR_JOURNAL -> runtime.repairJournalFromUser(profile, confirmation.rootState)
                ChrootInstanceAction.RECOVER_REMOVE -> {
                    when (runtime.recoverAndRemoveInstanceFromUser(profile, confirmation.rootState)) {
                        LocalRuntimeRemoval.REMOVED -> finishRemoval(confirmation)
                        LocalRuntimeRemoval.RETRY_REQUIRED -> _uiState.update {
                            it.copy(info = R.string.container_chroot_removal_pending)
                        }
                    }
                }
            }
        }
        if (password != null) {
            transferJob = job
            if (job == null) password.fill('\u0000') else job.invokeOnCompletion { password.fill('\u0000') }
        }
    }

    private suspend fun finishRemoval(confirmation: ChrootConfirmation.Instance) {
        currentCoroutineContext().ensureActive()
        try {
            FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.FINISH_CONFIGURATION.name};event=BEGIN")
            containers.finishChrootRemoval(confirmation.snapshot, confirmation.profile, confirmation.importCopy) { mode ->
                modeSettings.setExecutionMode(mode)
                modeHolder.setMode(mode)
            }
            FileLogger.i("ChrootInstance", "action=${confirmation.action.name};phase=${ChrootRemovalPhase.FINISH_CONFIGURATION.name};event=END")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw ChrootRemovalException(ChrootRemovalDiagnostic.fromFailure(
                ChrootRemovalPhase.FINISH_CONFIGURATION, failure), failure)
        }
    }

    private class AddRootDisabled : IllegalStateException()
    private class UnpublishedInstall : IllegalStateException()

    private fun runAction(
        profileId: String,
        action: ChrootInstanceAction?,
        onFailure: ((Int) -> Unit)? = null,
        onCancelled: (() -> Unit)? = null,
        reportRemovalFailure: Boolean = action?.removesProfile == true,
        block: suspend () -> Unit
    ): Job? {
        if (_uiState.value.workingProfileId != null) return null
        _uiState.update { it.copy(workingProfileId = profileId, workingAction = action, error = null, info = null, errorDiagnostic = null) }
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fun fail(reason: Int, diagnostic: String? = null) {
                if (onFailure != null) onFailure(reason) else _uiState.update { it.copy(error = reason, errorDiagnostic = diagnostic) }
            }
            try {
                if (reportRemovalFailure) {
                    FileLogger.i("ChrootInstance", "action=${action?.name ?: "REVIEW"};phase=${ChrootRemovalPhase.REVIEW.name};event=BEGIN")
                }
                currentCoroutineContext().ensureActive()
                block()
                if (reportRemovalFailure) {
                    FileLogger.i("ChrootInstance", "action=${action?.name ?: "REVIEW"};phase=${ChrootRemovalPhase.REVIEW.name};event=END")
                }
            } catch (failure: CancellationException) {
                if (currentCoroutineContext()[Job]?.isActive != true) {
                    onCancelled?.invoke()
                    throw failure
                }
                fail(R.string.container_chroot_summary_stale)
            } catch (failure: Exception) {
                val diagnostic = if (reportRemovalFailure) {
                    ChrootRemovalDiagnostic.fromFailure(ChrootRemovalPhase.REVIEW, failure).summary().also {
                        FileLogger.w("ChrootInstance", "action=${action?.name ?: "REVIEW"};$it")
                    }
                } else null
                fail(when (failure) {
                    is AddRootDisabled -> R.string.container_chroot_root_disabled
                    is UnpublishedInstall -> R.string.container_chroot_status_unpublished
                    is ChrootRemovalBusyException -> R.string.container_chroot_removal_busy
                    else -> if (action?.transfer == true) R.string.chroot_transfer_error else R.string.container_chroot_operation_failed
                }, diagnostic)
            } finally {
                _uiState.update { state -> state.copy(
                    workingProfileId = null,
                    workingAction = null,
                    addition = state.addition?.let {
                        if (it.profileId == profileId) it.copy(inProgress = false, creatingInstance = false) else it
                    }
                ) }
            }
        }
    }
}
