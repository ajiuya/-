package com.aicode.feature.agent.domain.container.chroot

import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Reference identity distinguishes launches even when their native request numbers coincide. */
internal class ChrootPendingWriteReview(
    val sessionId: String,
    val launchId: String,
    val review: ChrootWriteReview
)

@Singleton
internal class ChrootWriteReviews @Inject constructor() {
    private val waiting = LinkedHashMap<ChrootPendingWriteReview, CompletableDeferred<Boolean>>()
    private val published = MutableStateFlow<List<ChrootPendingWriteReview>>(emptyList())
    val pending = published.asStateFlow()

    @Synchronized
    internal fun open(request: ChrootPendingWriteReview): Deferred<Boolean>? {
        if (waiting.size >= 32 || waiting.keys.any { it.launchId == request.launchId }) return null
        val choice = CompletableDeferred<Boolean>()
        waiting[request] = choice
        publish()
        return choice
    }

    fun resolve(sessionId: String, pending: ChrootPendingWriteReview, allowOnce: Boolean): Boolean {
        if (sessionId != pending.sessionId) return false
        val choice = remove(pending) ?: return false
        return choice.complete(allowOnce)
    }

    internal fun withdraw(request: ChrootPendingWriteReview) {
        remove(request)?.cancel()
    }

    @Synchronized
    private fun remove(request: ChrootPendingWriteReview): CompletableDeferred<Boolean>? =
        waiting.remove(request)?.also { publish() }

    private fun publish() {
        published.value = Collections.unmodifiableList(ArrayList(waiting.keys))
    }
}
