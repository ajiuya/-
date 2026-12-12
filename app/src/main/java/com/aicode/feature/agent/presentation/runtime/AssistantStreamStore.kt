package com.aicode.feature.agent.presentation.runtime

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一次生成的不可分割快照。原生 streamId 即最终 ID；旧插件到提交时才提供 messageId。 */
internal data class AssistantStream(
    val sessionId: String,
    val streamId: String,
    val content: String? = null,
    val reasoning: String? = null,
    val timing: Pair<Long, Long?>? = null,
    val messageId: String? = null,
    val persisted: Boolean = false,
    val committedBy: Long = Long.MAX_VALUE
) {
    val live: Boolean get() = messageId == null
    fun beforePage(firstTimestamp: Long?): Boolean = persisted && firstTimestamp != null && committedBy < firstTimestamp
}

/**
 * 每个会话最多一个在途回复。已提交的快照只用于弥合 Room 查询和异步 UI 投影之间的间隔，
 * 不进入下一轮模型输入。没有 UI（后台运行）也不允许交接缓存无限增长。
 */
internal class AssistantStreamStore(
    private val maxPending: Int = 8,
    private val maxChars: Long = 1_000_000L
) {
    private val mutable = MutableStateFlow<Map<String, List<AssistantStream>>>(emptyMap())
    val snapshots = mutable.asStateFlow()
    private val pending = ArrayDeque<AssistantStream>()
    private var chars = 0L
    private val AssistantStream.weight get() = content.orEmpty().length.toLong() + reasoning.orEmpty().length

    fun active(sessionId: String): AssistantStream? = snapshots.value[sessionId]?.lastOrNull()?.takeIf { it.live }

    @Synchronized
    fun update(sessionId: String, id: String?, transform: (AssistantStream) -> AssistantStream) {
        val previous = active(sessionId)?.takeIf { id == null || it.streamId == id }
            ?: AssistantStream(sessionId, id ?: UUID.randomUUID().toString())
        replaceCurrent(sessionId, transform(previous))
    }

    /** 在写入之前公布最终 ID，防止观察者先看到 Room 的新行、后看到插件的 ID 映射。 */
    @Synchronized
    fun settle(sessionId: String, messageId: String, content: String, reasoning: String?): AssistantStream {
        val previous = active(sessionId) ?: AssistantStream(sessionId, messageId)
        return previous.copy(content = content, reasoning = reasoning, messageId = messageId).also {
            replaceCurrent(sessionId, it)
        }
    }

    @Synchronized
    fun persisted(frame: AssistantStream, committedBy: Long = Long.MAX_VALUE) {
        val sessionId = frame.sessionId
        if (mutable.value[sessionId]?.lastOrNull() !== frame || frame.live || frame.persisted) return
        val committed = frame.copy(persisted = true, committedBy = committedBy)
        pending.addLast(committed)
        chars += committed.weight
        val updated = mutable.value.toMutableMap()
        updated[sessionId] = updated.getValue(sessionId).dropLast(1) + committed
        while (pending.size > maxPending || chars > maxChars) {
            val oldest = pending.removeFirst()
            chars -= oldest.weight
            updated.exclude(oldest)
        }
        mutable.value = updated
    }

    @Synchronized
    fun acknowledge(frame: AssistantStream) {
        if (!frame.persisted || !pending.removeAll { it === frame }) return
        chars -= frame.weight
        mutable.value = mutable.value.toMutableMap().apply { exclude(frame) }
    }

    private fun MutableMap<String, List<AssistantStream>>.exclude(frame: AssistantStream) {
        val rest = getValue(frame.sessionId).filterNot { it === frame }
        if (rest.isEmpty()) remove(frame.sessionId) else put(frame.sessionId, rest)
    }

    @Synchronized
    fun clearCurrent(sessionId: String) = replaceCurrent(sessionId, null)

    private fun replaceCurrent(sessionId: String, frame: AssistantStream?) {
        val previous = mutable.value[sessionId].orEmpty()
        val retained = if (previous.lastOrNull()?.persisted == false) previous.dropLast(1) else previous
        val result = if (frame == null) retained else retained + frame
        mutable.value = if (result.isEmpty()) mutable.value - sessionId else mutable.value + (sessionId to result)
    }

    @Synchronized
    fun clearSession(sessionId: String) {
        pending.removeAll { it.sessionId == sessionId }
        chars = pending.sumOf { it.weight }
        mutable.value = mutable.value - sessionId
    }

    @Synchronized
    fun clearAll() {
        pending.clear()
        chars = 0
        mutable.value = emptyMap()
    }
}
