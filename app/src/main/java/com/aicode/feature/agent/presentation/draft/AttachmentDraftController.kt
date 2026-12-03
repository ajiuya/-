package com.aicode.feature.agent.presentation.draft

import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal enum class AttachmentDraftError { LOAD, SAVE, SUBMIT, DELETE }

internal data class AttachmentDraftState(
    val key: AttachmentDraftKey? = null,
    val generation: Long = 0,
    val revision: Long = 0,
    val attachments: List<PendingUploadAttachment> = emptyList(),
    val loading: Boolean = false,
    val submitting: Boolean = false,
    val error: AttachmentDraftError? = null
) {
    val ready: Boolean get() = key != null && !loading && error != AttachmentDraftError.LOAD
}

internal class AttachmentDraftController(
    private val store: AttachmentDraftStore,
    private val scope: CoroutineScope
) {
    private data class Item(val id: String, val value: PendingUploadAttachment)
    private class Entry {
        var items: List<Item> = emptyList()
        var revision = 0L
        var persistedRevision = -1L
        var loaded = false
        var error: AttachmentDraftError? = null
        var uploadEpoch = 0L
        var submission: Submission? = null
        var acceptedIds: Set<String> = emptySet()
    }

    internal class Upload internal constructor(
        internal val key: AttachmentDraftKey,
        internal val generation: Long,
        internal val epoch: Long,
        internal val source: AttachmentDraftSource
    )

    internal class Submission internal constructor(
        internal val key: AttachmentDraftKey,
        internal val generation: Long,
        internal val itemIds: Set<String>,
        internal val revision: Long,
        val source: AttachmentDraftSource,
        internal val token: String
    ) {
        internal var settled = false
    }

    private data class PendingSubmission(
        val token: String,
        val acceptedIds: Set<String>? = null,
        val cleanupFailed: Boolean = false
    )

    private companion object {
        val submissions = java.util.WeakHashMap<AttachmentDraftStore, MutableStateFlow<Map<AttachmentDraftKey, PendingSubmission>>>()
    }

    private val pendingSubmissions = submissions.getOrPut(store) { MutableStateFlow(emptyMap()) }
    private val entries = mutableMapOf<AttachmentDraftKey, Entry>()
    private val deletedSessions = mutableSetOf<String>()
    private val resettingSessions = mutableSetOf<String>()
    private val failedDeletes = mutableSetOf<String>()
    private var generation = 0L
    private var selectedKey: AttachmentDraftKey? = null
    private var selectedSource: AttachmentDraftSource? = null
    private var active = true
    private val _state = MutableStateFlow(AttachmentDraftState())
    val state = _state.asStateFlow()
    private val acceptedIds = mutableMapOf<AttachmentDraftKey, Set<String>>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pendingSubmissions.collect {
                val key = selectedKey ?: return@collect
                entries[key]?.let { entry -> publish(key, entry) }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.accepted.collect { accepted ->
                acceptedIds[accepted.key] = acceptedIds[accepted.key].orEmpty() + accepted.itemIds
                val entry = entries[accepted.key] ?: return@collect
                entry.acceptedIds = entry.acceptedIds - accepted.itemIds
                val persisted = entry.persistedRevision == entry.revision
                val remaining = entry.items.filterNot { it.id in accepted.itemIds }
                if (remaining.size != entry.items.size) {
                    entry.items = remaining
                    entry.revision++
                    if (persisted) entry.persistedRevision = entry.revision
                }
                publish(accepted.key, entry)
                evictSaved(accepted.key)
            }
        }
    }

    fun invalidate(loading: Boolean = true) {
        generation++
        val previous = selectedKey
        selectedKey = null
        selectedSource = null
        _state.value = AttachmentDraftState(generation = generation, loading = loading,
            error = AttachmentDraftError.DELETE.takeIf { failedDeletes.isNotEmpty() })
        if (previous != null) evictSaved(previous)
    }

    fun failLoading() {
        if (active) _state.value = _state.value.copy(loading = false, error = AttachmentDraftError.LOAD)
    }

    fun bind(key: AttachmentDraftKey, source: AttachmentDraftSource) {
        if (!active || key.sessionId in deletedSessions) return
        selectedKey = key
        selectedSource = source
        if (key.sessionId in resettingSessions) {
            _state.value = AttachmentDraftState(key = key, generation = generation, loading = true,
                error = AttachmentDraftError.DELETE.takeIf { key.sessionId in failedDeletes })
            return
        }
        val entry = entries.getOrPut(key) { Entry() }
        publish(key, entry)
        if (entry.loaded) return
        val binding = generation
        val revision = entry.revision
        scope.launch {
            try {
                source.checkCurrent()
                val restored = store.read(key)
                source.checkCurrent()
                if (!active || binding != generation || selectedKey != key || key.sessionId in deletedSessions ||
                    entries[key] !== entry || entry.loaded || entry.revision != revision) return@launch
                entry.items = restored.filterNot { it.id in acceptedIds[key].orEmpty() }.map { stored ->
                    Item(stored.id, PendingUploadAttachment(
                        stored.attachment.fileName, stored.attachment.containerPath, stored.attachment.localPath,
                        stored.attachment.mimeType, stored.attachment.sizeBytes, stored.image
                    ))
                }
                entry.loaded = true
                entry.persistedRevision = entry.revision
                entry.error = null
                if (binding == generation) publish(key, entry)
                evictSaved(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (active && binding == generation && selectedKey == key && entries[key] === entry &&
                    !entry.loaded && entry.revision == revision) {
                    entry.error = AttachmentDraftError.LOAD
                    if (binding == generation) publish(key, entry)
                }
            }
        }
    }

    fun retry() {
        if (failedDeletes.isNotEmpty()) {
            failedDeletes.toList().forEach { deleteSessionRecord(it, permanently = it in deletedSessions) }
            return
        }
        val key = selectedKey ?: return
        val source = selectedSource ?: return
        val entry = entries[key] ?: return
        if (entry.error == AttachmentDraftError.LOAD) {
            entry.error = null
            bind(key, source)
        } else if (entry.error == AttachmentDraftError.SAVE) {
            if (entry.acceptedIds.isNotEmpty()) clearAccepted(key, entry.acceptedIds)
            else persist(key, entry)
        }
    }

    fun captureUpload(): Upload? {
        val key = selectedKey ?: return null
        val entry = entries[key] ?: return null
        if (!state.value.ready || state.value.submitting) return null
        return Upload(key, generation, entry.uploadEpoch, selectedSource ?: return null)
    }

    fun checkUpload(upload: Upload) {
        if (!active || selectedKey != upload.key || generation != upload.generation ||
            upload.key.sessionId in deletedSessions || entries[upload.key]?.uploadEpoch != upload.epoch) {
            throw CancellationException("Attachment draft changed")
        }
    }

    suspend fun verifyUpload(upload: Upload) {
        checkUpload(upload)
        upload.source.checkCurrent()
        checkUpload(upload)
    }

    fun add(upload: Upload, attachment: PendingUploadAttachment) {
        checkUpload(upload)
        val entry = requireNotNull(entries[upload.key])
        check(entry.loaded && entry.error != AttachmentDraftError.LOAD)
        require(entry.items.size < 8)
        entry.items = entry.items + Item(UUID.randomUUID().toString(), attachment)
        entry.revision++
        entry.error = null
        publish(upload.key, entry)
        persist(upload.key, entry)
    }

    fun remove(index: Int) {
        val key = selectedKey ?: return
        val entry = entries[key] ?: return
        if (!state.value.ready || index !in entry.items.indices) return
        entry.items = entry.items.filterIndexed { i, _ -> i != index }
        entry.revision++
        entry.error = null
        publish(key, entry)
        persist(key, entry)
    }

    fun replace(attachments: List<PendingUploadAttachment>) {
        val key = selectedKey ?: return
        val entry = entries[key] ?: return
        if (!state.value.ready) return
        require(attachments.size <= 8)
        entry.items = attachments.map { Item(UUID.randomUUID().toString(), it) }
        entry.uploadEpoch++
        entry.revision++
        entry.error = null
        publish(key, entry)
        persist(key, entry)
    }

    fun beginSubmission(expected: AttachmentDraftState): Submission? {
        val key = selectedKey ?: return null
        val source = selectedSource ?: return null
        val entry = entries[key] ?: return null
        if (!active || !expected.ready || expected != state.value || entry.submission != null ||
            entry.acceptedIds.isNotEmpty() || key in pendingSubmissions.value) return null
        val token = UUID.randomUUID().toString()
        return Submission(key, generation, entry.items.mapTo(mutableSetOf()) { it.id }, entry.revision, source, token).also {
            entry.submission = it
            if (entry.error == AttachmentDraftError.SUBMIT) entry.error = null
            pendingSubmissions.value = pendingSubmissions.value + (key to PendingSubmission(token))
            entry.uploadEpoch++
            publish(key, entry)
        }
    }

    fun isPending(submission: Submission): Boolean = active &&
        submission.key.sessionId !in deletedSessions && entries[submission.key]?.submission === submission

    fun finishSubmission(submission: Submission, acceptedSessionId: String?) {
        if (submission.settled) return
        submission.settled = true
        val key = submission.key
        val entry = entries[key]?.takeIf { it.submission === submission }
        entry?.submission = null
        if (acceptedSessionId == key.sessionId) {
            if (pendingSubmissions.value[key]?.token == submission.token) {
                pendingSubmissions.value = pendingSubmissions.value +
                    (key to PendingSubmission(submission.token, submission.itemIds))
            }
            acceptedIds[key] = acceptedIds[key].orEmpty() + submission.itemIds
            if (entry != null) {
                if (entry.error == AttachmentDraftError.SUBMIT) entry.error = null
                entry.acceptedIds = entry.acceptedIds + submission.itemIds
                val remaining = entry.items.filterNot { it.id in submission.itemIds }
                if (remaining.size != entry.items.size) {
                    entry.items = remaining
                    entry.revision++
                }
            }
            if (submission.itemIds.isNotEmpty()) clearAccepted(key, submission.itemIds)
            else releaseSubmission(key, submission.token)
        } else {
            releaseSubmission(key, submission.token)
            if (entry != null) entry.error = AttachmentDraftError.SUBMIT
        }
        if (entry != null) {
            publish(key, entry)
            evictSaved(key)
        }
    }

    private fun releaseSubmission(key: AttachmentDraftKey, token: String?) {
        if (token != null && pendingSubmissions.value[key]?.token == token) {
            pendingSubmissions.value = pendingSubmissions.value - key
        }
    }

    private fun clearAccepted(key: AttachmentDraftKey, ids: Set<String>) {
        val token = pendingSubmissions.value[key]?.token
        // Acceptance belongs to the process-owned request and can outlive this screen.
        CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val persisted = withContext(NonCancellable) { store.removeAccepted(key, ids) }
                releaseSubmission(key, token)
                val entry = entries[key] ?: return@launch
                entry.acceptedIds = entry.acceptedIds - ids
                if (entry.items.mapTo(mutableSetOf()) { it.id } == persisted) {
                    entry.persistedRevision = entry.revision
                    entry.error = null
                }
                publish(key, entry)
                evictSaved(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                pendingSubmissions.value[key]?.takeIf { it.token == token }?.let { pending ->
                    pendingSubmissions.value = pendingSubmissions.value + (key to pending.copy(cleanupFailed = true))
                }
                entries[key]?.let { entry ->
                    entry.error = AttachmentDraftError.SAVE
                    publish(key, entry)
                }
            }
        }
    }

    fun clear() {
        replace(emptyList())
    }

    fun clearSessionForMove(sessionId: String) {
        resettingSessions += sessionId
        entries.keys.filter { it.sessionId == sessionId }.forEach(entries::remove)
        pendingSubmissions.value = pendingSubmissions.value.filterKeys { it.sessionId != sessionId }
        if (selectedKey?.sessionId == sessionId) invalidate(loading = false)
        deleteSessionRecord(sessionId, permanently = false)
    }

    fun removeSession(sessionId: String) {
        deletedSessions += sessionId
        resettingSessions -= sessionId
        entries.keys.filter { it.sessionId == sessionId }.forEach(entries::remove)
        pendingSubmissions.value = pendingSubmissions.value.filterKeys { it.sessionId != sessionId }
        if (selectedKey?.sessionId == sessionId) invalidate(loading = false)
        deleteSessionRecord(sessionId)
    }

    private fun deleteSessionRecord(sessionId: String, permanently: Boolean = true) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(NonCancellable) { store.removeSession(sessionId, permanently) }
                failedDeletes -= sessionId
                resettingSessions -= sessionId
                if (!permanently && sessionId !in deletedSessions && active) {
                    val key = selectedKey?.takeIf { it.sessionId == sessionId }
                    val source = selectedSource
                    if (key != null && source != null) bind(key, source)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failedDeletes += sessionId
            }
            if (active) {
                val key = selectedKey
                val entry = key?.let(entries::get)
                if (key != null && entry != null) publish(key, entry)
                else _state.value = _state.value.copy(error = AttachmentDraftError.DELETE.takeIf { failedDeletes.isNotEmpty() })
            }
        }
    }

    fun close() {
        active = false
        generation++
        selectedKey = null
        selectedSource = null
        entries.clear()
    }

    private fun persist(key: AttachmentDraftKey, entry: Entry) {
        val revision = entry.revision
        val snapshot = entry.items.map { item ->
            val value = item.value
            AttachmentDraftItem(AgentAttachment(value.fileName, value.containerPath, value.localPath,
                value.mimeType, value.sizeBytes, value.image != null), value.image, item.id)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Finish the queued atomic write even when navigating away clears this ViewModel.
                withContext(NonCancellable) { store.write(key, snapshot) }
                val writtenIds = snapshot.map { it.id }.filterNot { it in acceptedIds[key].orEmpty() }
                if (entries[key] === entry && (entry.revision == revision || entry.items.map { it.id } == writtenIds)) {
                    entry.persistedRevision = entry.revision
                    entry.error = null
                    publish(key, entry)
                    evictSaved(key)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (active && entries[key] === entry && entry.revision == revision) {
                    entry.error = AttachmentDraftError.SAVE
                    publish(key, entry)
                }
            }
        }
    }

    private fun publish(key: AttachmentDraftKey, entry: Entry) {
        if (!active || selectedKey != key) return
        pendingSubmissions.value[key]?.takeIf { it.cleanupFailed }?.let { pending ->
            entry.acceptedIds = entry.acceptedIds + pending.acceptedIds.orEmpty()
            entry.error = AttachmentDraftError.SAVE
        }
        _state.value = AttachmentDraftState(key, generation, entry.revision,
            entry.items.map { it.value }, !entry.loaded && entry.error != AttachmentDraftError.LOAD,
            entry.submission != null || entry.acceptedIds.isNotEmpty() || key in pendingSubmissions.value,
            entry.error ?: AttachmentDraftError.DELETE.takeIf { failedDeletes.isNotEmpty() })
    }

    private fun evictSaved(key: AttachmentDraftKey) {
        val entry = entries[key] ?: return
        if (selectedKey != key && key !in pendingSubmissions.value && entry.loaded && entry.submission == null &&
            entry.acceptedIds.isEmpty() && entry.error == null &&
            entry.persistedRevision == entry.revision) entries.remove(key)
    }
}
