package com.aicode.feature.settings.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.SessionManagementException
import com.aicode.feature.agent.domain.session.SessionManagementFailure
import com.aicode.feature.agent.domain.session.WORKSPACE_MOVE_PENDING
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.backup.domain.BackupManager
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.WorkspaceType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class SessionManagementViewModel internal constructor(
    context: Context,
    private val sessionUseCase: SessionUseCase,
    private val messageDao: AgentMessageDao,
    private val workspaceRepository: WorkspaceRepository,
    private val runtime: AgentRunManager,
    private val backupManager: BackupManager,
    private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {
    @Inject constructor(
        @ApplicationContext context: Context,
        sessionUseCase: SessionUseCase,
        messageDao: AgentMessageDao,
        workspaceRepository: WorkspaceRepository,
        runtime: AgentRunManager,
        backupManager: BackupManager
    ) : this(context, sessionUseCase, messageDao, workspaceRepository, runtime, backupManager, Dispatchers.IO)

    private companion object {
        const val SEARCH_DELAY_MS = 220L
        const val SEARCH_LIMIT = 80
        const val MESSAGE_PAGE_SIZE = 60
    }

    private val projectsRoot = File(context.filesDir, "projects").absolutePath
    private val _state = MutableStateFlow(SessionManagementState())
    val state = _state.asStateFlow()
    private val eventChannel = Channel<SessionManagementEvent>(Channel.UNLIMITED)
    val events = eventChannel.receiveAsFlow()
    private var activeScope: CoroutineScope? = null
    private var searchJob: Job? = null
    private var detailJob: Job? = null
    private var searchRevision = 0L
    private var detailRevision = 0L
    private var entities = emptyList<ChatSessionEntity>()
    private var runtimeProtected = emptySet<String>()
    private var currentSessionId: String? = null
    private var messageCursor: Pair<Long, String>? = null

    fun start(currentSessionId: String? = null) {
        this.currentSessionId = currentSessionId
        if (activeScope != null) return
        val scope = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        activeScope = scope
        _state.update { it.copy(loading = true, mutationRunning = false) }
        scope.launch {
            sessionUseCase.getAllSessionsFlow().catch { error ->
                if (error is CancellationException) throw error
                _state.update { it.copy(loading = false, error = SessionManagementError.DATA) }
            }.collect { rows ->
                val oldDetail = _state.value.detail.session
                entities = rows
                rebuild()
                scheduleSearch()
                if (oldDetail != null) {
                    val fresh = rows.firstOrNull { it.id == oldDetail.id }
                    when {
                        fresh == null -> closeDetail()
                        !sameManagedSessionWorkspace(fresh, oldDetail) || fresh.workspacePath != oldDetail.workspacePath || fresh.executionGeneration != oldDetail.executionGeneration ->
                            openDetail(fresh.id)
                        else -> _state.update { it.copy(detail = it.detail.copy(session = fresh, children = descendants(fresh.id))) }
                    }
                }
            }
        }
        scope.launch {
            messageDao.getSessionMessageCountsFlow().catch { error ->
                if (error is CancellationException) throw error
                _state.update { it.copy(error = SessionManagementError.DATA) }
            }.collect { rows ->
                _state.update { it.copy(messageCounts = rows.associate { row -> row.sessionId to row.messageCount }) }
            }
        }
        scope.launch {
            combine(workspaceRepository.workspaces, workspaceRepository.current) { _, _ -> Unit }
                .collect { rebuild(); scheduleSearch() }
        }
        scope.launch {
            val active = combine(
                runtime.agentStates, runtime.queuedRequests, runtime.runningCommandSessions,
                runtime.compactingSessions, runtime.runningTools
            ) { states, queued, commands, compacting, tools ->
                buildSet {
                    states.forEach { (id, value) -> if (value is AgentUIState.Loading || value is AgentUIState.Streaming) add(id) }
                    queued.forEach { (id, requests) -> if (requests.isNotEmpty()) add(id) }
                    addAll(commands)
                    compacting.forEach { (id, value) -> if (value) add(id) }
                    tools.forEach { (id, value) -> if (value.isNotEmpty()) add(id) }
                }
            }
            combine(active, runtime.approvalSessionIds, runtime.recoveryBusySessions, runtime.preparingTools) {
                    busy, approvals, recovering, preparing ->
                busy + approvals + recovering + preparing.keys
            }.collect { ids ->
                runtimeProtected = ids
                rebuild()
            }
        }
        scheduleSearch()
        _state.value.detail.session?.let { openDetail(it.id) }
    }

    fun stop() {
        searchRevision++
        detailRevision++
        activeScope?.coroutineContext?.get(Job)?.cancel()
        activeScope = null
        searchJob = null
        detailJob = null
        _state.update { it.copy(searching = false, mutationRunning = false, detail = it.detail.copy(loading = false)) }
    }

    fun updateCurrentSession(sessionId: String?) {
        currentSessionId = sessionId
    }

    private fun rebuild() {
        val buckets = buildWorkspaceBuckets(
            workspaceRepository.workspaces.value, workspaceRepository.current.value, entities, projectsRoot
        )
        val blocked = runtimeProtected + entities.filter { it.autoDispatchBlockedReason != null }.map { it.id }
        _state.update {
            it.copy(
                buckets = buckets,
                filteredBuckets = filterWorkspaceBuckets(buckets, it.filter, it.query),
                childCounts = sessionChildCounts(entities),
                protectedIds = protectedSessionTreeIds(blocked.toSet(), entities),
                cleanupPendingIds = entities.filter { row -> row.autoDispatchBlockedReason == WORKSPACE_MOVE_PENDING }.map { row -> row.id }.toSet(),
                loading = false
            )
        }
    }

    fun setFilter(filter: SessionScopeFilter) {
        _state.update { it.copy(filter = filter) }
        rebuild()
        scheduleSearch()
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        rebuild()
        scheduleSearch()
    }

    fun retry() {
        clearError()
        stop()
        start(currentSessionId)
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    private fun scheduleSearch() {
        val revision = ++searchRevision
        searchJob?.cancel()
        val query = _state.value.query.trim()
        _state.update { it.copy(hits = emptyList(), searchLimited = false, searching = query.isNotEmpty()) }
        val scope = activeScope ?: return
        if (query.isEmpty()) return
        val allowedKeys = _state.value.buckets.filter { it.matchesScope(_state.value.filter) }.mapTo(hashSetOf()) { it.key }
        val allowedSessions = entities.filter { it.managementWorkspaceKey in allowedKeys }.associateBy { it.id }
        searchJob = scope.launch {
            try {
                delay(SEARCH_DELAY_MS)
                val rows = withContext(ioDispatcher) {
                    messageDao.searchAllWorkspaces(escapeSessionSearch(query), SEARCH_LIMIT + 1)
                }
                currentCoroutineContext().ensureActive()
                if (revision != searchRevision) return@launch
                val allowed = rows.filter { hit ->
                    val captured = allowedSessions[hit.sessionId] ?: return@filter false
                    captured.workspacePath == hit.workspacePath && sameSessionSource(captured)
                }
                val hits = allowed.take(SEARCH_LIMIT).map {
                    val session = allowedSessions.getValue(it.sessionId)
                    SessionMessageSearchHit(it.messageId, it.sessionId, it.sessionTitle, it.workspacePath,
                        sessionSearchSnippet(it.content, query), it.timestamp, session.workspaceRef, session.managementWorkspaceKey)
                }
                _state.update { it.copy(hits = hits, searching = false, searchLimited = allowed.size > SEARCH_LIMIT) }
            } catch (error: CancellationException) {
                if (revision == searchRevision) _state.update { it.copy(searching = false) }
                throw error
            } catch (_: Exception) {
                if (revision == searchRevision) {
                    _state.update { it.copy(searching = false, error = SessionManagementError.SEARCH) }
                }
            }
        }
    }

    fun openDetail(sessionId: String) {
        val session = entities.firstOrNull { it.id == sessionId } ?: return
        detailJob?.cancel()
        detailRevision++
        messageCursor = null
        _state.update { it.copy(detail = SessionDetailState(session = session, children = descendants(sessionId), hasMore = true)) }
        loadMoreMessages()
    }

    fun closeDetail() {
        detailRevision++
        detailJob?.cancel()
        messageCursor = null
        _state.update { it.copy(detail = SessionDetailState()) }
    }

    fun loadMoreMessages() {
        val scope = activeScope ?: return
        val detail = _state.value.detail
        val session = detail.session ?: return
        if (detail.loading || !detail.hasMore) return
        val revision = detailRevision
        val cursor = messageCursor ?: (Long.MIN_VALUE to "")
        _state.update { it.copy(detail = it.detail.copy(loading = true, error = false)) }
        detailJob = scope.launch {
            try {
                val rows = withContext(ioDispatcher) {
                    messageDao.getPageBySessionAfter(session.id, cursor.first, cursor.second, MESSAGE_PAGE_SIZE + 1)
                }
                currentCoroutineContext().ensureActive()
                if (revision != detailRevision || !sameSessionSource(session)) return@launch
                val page = rows.take(MESSAGE_PAGE_SIZE)
                page.lastOrNull()?.let { messageCursor = it.timestamp to it.id }
                val visible = page.filter { !it.isContextSummary && !it.isCompactionMarker }
                    .filter { it.role in setOf("USER", "ASSISTANT", "TOOL") }.map { it.toManagedMessage() }
                _state.update {
                    it.copy(detail = it.detail.copy(
                        messages = (it.detail.messages + visible).distinctBy { message -> message.id },
                        loading = false, hasMore = rows.size > MESSAGE_PAGE_SIZE, error = false
                    ))
                }
            } catch (error: CancellationException) {
                if (revision == detailRevision) _state.update { it.copy(detail = it.detail.copy(loading = false)) }
                throw error
            } catch (_: Exception) {
                if (revision == detailRevision) _state.update { it.copy(detail = it.detail.copy(loading = false, error = true)) }
            }
        }
    }

    private fun descendants(sessionId: String): List<ChatSessionEntity> {
        val ids = sessionTreeIds(setOf(sessionId), entities) - sessionId
        return entities.filter { it.id in ids }.sortedWith(managedSessionOrder)
    }

    private fun sameSessionSource(session: ChatSessionEntity): Boolean = entities.any {
        it.id == session.id && sameManagedSessionWorkspace(it, session) && it.workspacePath == session.workspacePath && it.executionGeneration == session.executionGeneration
    }

    fun canManage(sessionId: String): Boolean {
        val session = entities.firstOrNull { it.id == sessionId } ?: return false
        return !session.hasInvalidWorkspaceIdentity && _state.value.buckets.any { it.matches(session) && !it.isReadOnly }
    }

    fun canMutateTree(sessionIds: Set<String>): Boolean {
        if (sessionIds.isEmpty() || sessionIds.any { !canManage(it) }) return false
        val tree = sessionTreeIds(sessionIds, entities)
        val byId = entities.associateBy { it.id }
        if (entities.any { child -> child.parentId in tree && byId[child.parentId]?.let { !sameManagedSessionWorkspace(it, child) } == true }) return false
        return tree.all(::canManage) && tree.none { it in _state.value.protectedIds }
    }

    fun moveTargets(sessionIds: Set<String>): List<WorkspaceBucket> {
        val source = entities.filter { it.id in sessionIds }
        if (source.size != sessionIds.size || sessionIds.isEmpty()) return emptyList()
        return _state.value.buckets.filter { bucket ->
            val target = bucket.workspace
            target != null && target.available && (target.type != WorkspaceType.PLUGIN || target.ref != null) &&
                bucket.key == target.managementWorkspaceKey && source.none { sameManagedTarget(it, target) }
        }
    }

    fun captureMoveTarget(bucket: WorkspaceBucket): ManagedMoveTarget? {
        val workspace = bucket.workspace?.takeIf { it.available && bucket.key == it.managementWorkspaceKey &&
            (it.type != WorkspaceType.PLUGIN || it.ref != null) } ?: return null
        return try {
            val validateSource = workspaceRepository.captureManagementTarget(workspace)
            val validate = {
                validateSource()
                if (workspaceRepository.workspaces.value.none { it.available && it.managementWorkspaceKey == workspace.managementWorkspaceKey && it == workspace }) {
                    throw CancellationException("Managed workspace target changed")
                }
                validateSource()
            }
            validate()
            ManagedMoveTarget(workspace, validate)
        } catch (error: CancellationException) {
            _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }
            null
        } catch (_: Exception) {
            _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }
            null
        }
    }

    fun requestOpen(sessionId: String) {
        val scope = activeScope ?: return
        val session = entities.firstOrNull { it.id == sessionId && it.parentId == null } ?: return
        val bucket = _state.value.buckets.firstOrNull { it.matches(session) && it.canOpen } ?: return
        val workspace = bucket.workspace ?: return
        val targetBucket = _state.value.buckets.firstOrNull { it.key == workspace.managementWorkspaceKey && it.workspace == workspace } ?: return
        val target = captureMoveTarget(targetBucket) ?: return
        scope.launch {
            try {
                if (!targetIsCurrent(target.validate)) return@launch
                val fresh = withContext(ioDispatcher) { sessionUseCase.getSessionById(sessionId) }
                if (!targetIsCurrent(target.validate)) return@launch
                if (fresh == null || fresh.parentId != null || !bucket.matches(fresh) || fresh.workspacePath != session.workspacePath ||
                    fresh.executionGeneration != session.executionGeneration || !sameSessionSource(session)) return@launch
                eventChannel.trySend(SessionManagementEvent.Open(target.workspace, sessionId, target.validate))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.update { it.copy(error = SessionManagementError.OPERATION) }
            }
        }
    }

    fun moveSessions(sessionIds: Set<String>, target: ManagedMoveTarget) {
        val source = entities.filter { it.id in sessionIds }
        val selected = currentSessionId
        val followId = selected?.let { current -> sessionIds.firstOrNull { current in sessionTreeIds(setOf(it), entities) } }
        mutate(sessionIds) {
            if (!targetIsCurrent(target.validate)) throw SessionManagementException(SessionManagementFailure.INVALID_TARGET, sessionIds)
            if (source.size != sessionIds.size || !source.all(::sameSessionSource)) {
                throw SessionManagementException(SessionManagementFailure.CHANGED, sessionIds)
            }
            if (source.any { sameManagedTarget(it, target.workspace) }) throw SessionManagementException(SessionManagementFailure.INVALID_TARGET, sessionIds)
            val ref = target.workspace.ref
            val affected = if (ref == null) runtime.moveSessionsForManagement(sessionIds, target.workspace.path, target.validate)
                else runtime.moveSessionsForManagement(sessionIds, target.workspace.path, ref, target.validate)
            if (affected.isNotEmpty()) {
                eventChannel.trySend(SessionManagementEvent.Changed(affected))
                closeDetailIfAffected(affected)
                if (followId != null && followId in affected && targetIsCurrent(target.validate)) {
                    eventChannel.trySend(SessionManagementEvent.Open(target.workspace, followId, target.validate))
                }
            }
        }
    }

    fun deleteSessions(sessionIds: Set<String>) {
        mutate(sessionIds) {
            val affected = runtime.deleteSessionsForManagement(sessionIds)
            if (affected.isNotEmpty()) {
                eventChannel.trySend(SessionManagementEvent.Changed(affected))
                closeDetailIfAffected(affected)
            }
        }
    }

    fun renameSession(sessionId: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        mutate(setOf(sessionId), protectTree = false) {
            sessionUseCase.updateTitle(sessionId, trimmed)
        }
    }

    fun togglePinned(session: ChatSessionEntity) {
        if (!sameSessionSource(session)) { _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }; return }
        mutate(setOf(session.id), protectTree = false) {
            sessionUseCase.updatePinned(session.id, !session.isPinned)
        }
    }

    private fun mutate(sessionIds: Set<String>, protectTree: Boolean = true, block: suspend () -> Unit) {
        val scope = activeScope ?: return
        if (_state.value.mutationRunning) return
        if (sessionIds.isEmpty() || sessionIds.any { !canManage(it) }) {
            _state.update { it.copy(error = SessionManagementError.OPERATION) }
            return
        }
        if (protectTree && !canMutateTree(sessionIds)) {
            _state.update { it.copy(error = SessionManagementError.PROTECTED) }
            return
        }
        val source = entities.filter { it.id in sessionIds }
        _state.update { it.copy(mutationRunning = true, error = null) }
        scope.launch {
            try {
                if (source.size != sessionIds.size || source.any { !sameSessionSource(it) }) {
                    _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }
                    return@launch
                }
                if (sessionIds.any { !canManage(it) } || (protectTree && !canMutateTree(sessionIds))) {
                    _state.update { it.copy(error = SessionManagementError.PROTECTED) }
                    return@launch
                }
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: SessionManagementException) {
                handleManagementFailure(error)
            } catch (_: Exception) {
                _state.update { it.copy(error = SessionManagementError.OPERATION) }
            } finally {
                _state.update { it.copy(mutationRunning = false) }
            }
        }
    }

    fun retryPendingMoveCleanup() {
        val scope = activeScope ?: return
        if (_state.value.mutationRunning) return
        val ids = entities.filter { it.parentId == null && it.id in _state.value.cleanupPendingIds }.map { it.id }.toSet()
        if (ids.isEmpty()) return
        _state.update { it.copy(mutationRunning = true, error = null) }
        scope.launch {
            try {
                val affected = runtime.retryPendingWorkspaceMoveForManagement(ids)
                eventChannel.trySend(SessionManagementEvent.Changed(affected))
                _state.update { it.copy(cleanupPendingIds = it.cleanupPendingIds - affected) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: SessionManagementException) {
                handleManagementFailure(error)
            } catch (_: Exception) {
                _state.update { it.copy(error = SessionManagementError.OPERATION) }
            } finally {
                _state.update { it.copy(mutationRunning = false) }
            }
        }
    }

    private fun handleManagementFailure(error: SessionManagementException) {
        val mapped = when (error.failure) {
            SessionManagementFailure.INVALID_SELECTION -> SessionManagementError.INVALID_SELECTION
            SessionManagementFailure.SESSION_NOT_FOUND -> SessionManagementError.NOT_FOUND
            SessionManagementFailure.ROOT_REQUIRED -> SessionManagementError.ROOT_REQUIRED
            SessionManagementFailure.BUSY -> SessionManagementError.PROTECTED
            SessionManagementFailure.CHANGED, SessionManagementFailure.INVALID_TARGET -> SessionManagementError.TARGET_CHANGED
            SessionManagementFailure.STORAGE_FAILURE -> SessionManagementError.STORAGE
            SessionManagementFailure.CLEANUP_PENDING -> SessionManagementError.CLEANUP_PENDING
        }
        if (error.failure == SessionManagementFailure.CLEANUP_PENDING) {
            eventChannel.trySend(SessionManagementEvent.Changed(error.sessionIds))
            closeDetailIfAffected(error.sessionIds)
        }
        _state.update { it.copy(error = mapped, cleanupPendingIds = if (mapped == SessionManagementError.CLEANUP_PENDING) error.sessionIds else it.cleanupPendingIds) }
    }

    fun targetIsCurrent(validate: () -> Unit): Boolean = try {
        validate()
        true
    } catch (_: CancellationException) {
        _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }
        false
    } catch (_: Exception) {
        _state.update { it.copy(error = SessionManagementError.TARGET_CHANGED) }
        false
    }

    private fun closeDetailIfAffected(ids: Set<String>) {
        if (_state.value.detail.session?.id in ids) closeDetail()
    }

    fun exportSession(sessionId: String, openOutput: suspend () -> OutputStream?) {
        val scope = activeScope ?: return
        scope.launch {
            try {
                withContext(ioDispatcher) {
                    val output = openOutput() ?: throw IllegalStateException("Output unavailable")
                    output.use { backupManager.exportSession(sessionId, it) }
                }
                eventChannel.trySend(SessionManagementEvent.Exported(true))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                eventChannel.trySend(SessionManagementEvent.Exported(false))
            }
        }
    }
}
