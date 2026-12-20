package com.aicode.feature.agent.domain.subagent

import com.aicode.feature.agent.data.local.entity.SubAgentInteractionEntity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 子代理事件类型。收发消息不影响活跃集合；指令开始与取消只审计，不派发工作。
 */
enum class SubAgentEventType {
    SPAWNED, COMPLETED, FAILED, STOPPED,

    /**
     * 子代理会话已被 task(action="del") 删除（含全部消息）。与 STOPPED 的区别：
     * 收集方不得再给该会话补送通知/起后续轮次（会话已不存在，只会烧一轮 LLM 并落孤儿消息），
     * 而应清掉其全部运行时状态。
     */
    DELETED,

    /** 主会话向子代理发来一条消息（发送方是父会话）。 */
    MESSAGE_FROM_PARENT,

    /** 子代理向主会话发来一条消息（发送方是子会话）。 */
    MESSAGE_FROM_SUB,

    STARTED,
    INSTRUCTION_CANCELLED,
    INTERRUPTED
}

private val subAgentEventClock = AtomicLong(0L)

private fun nextSubAgentEventTimestamp(): Long =
    subAgentEventClock.updateAndGet { previous -> maxOf(System.currentTimeMillis(), previous + 1) }

/**
 * 子代理生命周期事件。
 *
 * @property subSessionId 子代理会话 id。
 * @property parentSessionId 父会话 id（子会话记录里 parentId）。
 * @property type 事件类型。
 * @property detail 附加说明：SPAWNED 为任务指令；COMPLETED/FAILED 为子代理最终输出/错误信息；
 *   MESSAGE_FROM_PARENT / MESSAGE_FROM_SUB 为消息正文。
 */
data class SubAgentEvent(
    val subSessionId: String,
    val parentSessionId: String,
    val type: SubAgentEventType,
    val detail: String = "",
    val eventId: String = UUID.randomUUID().toString(),
    val timestamp: Long = nextSubAgentEventTimestamp(),
    val origin: String? = null,
    val sourceMessageId: String? = null,
    val instructionId: String? = null,
    val runMessageIds: Set<String> = emptySet(),
    val generation: Long? = null,
    val parentGeneration: Long? = null,
    val runId: String? = null,
    val stopTarget: SubAgentStopTarget? = null,
    val spawnChannelGeneration: String? = null
) {
    internal val stoppedByParent: Boolean get() = type == SubAgentEventType.STOPPED && origin == "PARENT"
}

// Identity is per admission, including retries of the same request. Never restore it from history.
class SubAgentStopTarget internal constructor(
    internal val requestId: String?,
    @Volatile internal var runId: String? = null,
    internal val spawnId: String? = null
) {
    internal val spawnRegistration = spawnId?.let { CompletableDeferred<Boolean>() }
    @Volatile internal var stopped = false
}

/**
 * 子代理事件总线：TaskTool 发出 SPAWNED（子代理已创建），ViewModel 收集后自动
 * 在子会话上启动 AI 工作流；子会话工作流结束时 ViewModel 再发 COMPLETED/FAILED，
 * 父会话据此注入后台通知（类比 terminal 的 notify=true 异步回调）。
 *
 * 同时维护活跃子代理会话 id 集合，供 TaskTool 查询并发上限（最多 9 个运行中）。
 * 活跃集合与预留计数都在 [slotLock] 内更新：同一批工具并行执行时多个 task(create)
 * 会并发触达这里，读-改-写不持锁会丢更新（多占或漏占名额）。
 */
@Singleton
class SubAgentEventBus private constructor(
    private val journal: SubAgentInteractionJournal?,
    private val _events: MutableSharedFlow<SubAgentEvent>
) {
    @Inject
    constructor(journal: SubAgentInteractionJournal) : this(journal, MutableSharedFlow(extraBufferCapacity = 64))

    constructor() : this(null, MutableSharedFlow(extraBufferCapacity = 64))
    val events: SharedFlow<SubAgentEvent> = _events.asSharedFlow()

    private val slotLock = Any()
    private class Binding(val target: SubAgentStopTarget, val reserved: Boolean = false)
    private val targets = ConcurrentHashMap<String, Binding>()

    internal fun bindRequest(id: String, job: Job, target: SubAgentStopTarget): Boolean {
        val binding = Binding(target)
        val bound = targets.compute(id) { _, current ->
            val reserved = current?.takeIf { it.reserved }?.target
            if (target.stopped || reserved !== target.takeIf { it.spawnId != null }) current else binding
        }
        if (bound !== binding) return false
        job.invokeOnCompletion {
            if (target.spawnId == null) targets.remove(id, binding)
            else {
                synchronized(slotLock) {
                    if (targets.remove(id, binding)) _activeSubSessionIds.update { it - id }
                }
                target.spawnRegistration?.complete(false)
            }
        }
        return true
    }

    internal fun stopTarget(id: String): SubAgentStopTarget = targets[id]?.target ?: SubAgentStopTarget(null)

    internal fun pendingSpawn(id: String): SubAgentStopTarget? = targets[id]?.takeIf { it.reserved }?.target

    internal fun spawnTarget(event: SubAgentEvent): SubAgentStopTarget? =
        pendingSpawn(event.subSessionId)?.takeIf { it.spawnId == event.eventId && !it.stopped }

    internal fun releaseSpawn(event: SubAgentEvent) = synchronized(slotLock) {
        val id = event.subSessionId
        val binding = targets[id] ?: return@synchronized
        if (binding.reserved && binding.target.spawnId == event.eventId && targets.remove(id, binding)) {
            _activeSubSessionIds.update { it - id }
            binding.target.spawnRegistration?.complete(false)
        }
    }

    internal fun ownsStop(event: SubAgentEvent): Boolean {
        val target = event.stopTarget ?: return false
        return targets[event.subSessionId]?.target === target
    }

    /** 当前活跃（运行中）的子代理会话 id 集合。 */
    private val _activeSubSessionIds = MutableStateFlow<Set<String>>(emptySet())
    val activeSubSessionIds: StateFlow<Set<String>> = _activeSubSessionIds.asStateFlow()

    /** 已通过 [tryReserveSlots] 占住、尚未落到具体会话 id 上的名额数。 */
    @Volatile private var reservedSlots = 0

    /** 运行中的子代理数量（含已预留未创建的）。 */
    val activeCount: Int get() = synchronized(slotLock) { _activeSubSessionIds.value.size + reservedSlots }

    /** 是否已达并发上限（含已预留未创建的）。 */
    val isFull: Boolean get() = activeCount >= MAX_RUNNING

    /**
     * 为一次批量创建原子地占住 [count] 个并发名额：检查与占位在同一锁内完成，
     * 并行的 task(create) 不会双双通过检查后超额创建。占位后随每个子会话 emit(SPAWNED)
     * 转为正式活跃；创建中途失败用 [releaseSlots] 归还剩余名额。
     */
    fun tryReserveSlots(count: Int): Boolean {
        if (count <= 0) return true
        synchronized(slotLock) {
            val active = _activeSubSessionIds.value.size
            if (active + reservedSlots + count > MAX_RUNNING) return false
            reservedSlots += count
            return true
        }
    }

    /** 归还 [tryReserveSlots] 占住但未用掉的名额（每个 SPAWNED 自动消耗一个）。 */
    fun releaseSlots(count: Int) {
        if (count <= 0) return
        synchronized(slotLock) {
            reservedSlots = (reservedSlots - count).coerceAtLeast(0)
        }
    }

    /**
     * 直接把某个子代理移出活跃集合，不广播事件；返回它此前是否处于活跃状态。
     *
     * 用户在界面上手动停止或删除运行中的子会话时走这条路径：不能改用 [emit]，
     * 因为 ViewModel 收到 STOPPED 事件后又会回调 stopAgentSession，形成无限循环。
     * 返回值同时用于区分「用户手动终止」与「TaskTool 已处理过」（后者返回 false），
     * 避免向父代理重复投递通知。
     */
    fun release(subSessionId: String): Boolean = synchronized(slotLock) {
        targets[subSessionId]?.takeIf { it.reserved }?.let {
            if (targets.remove(subSessionId, it)) it.target.spawnRegistration?.complete(false)
        }
        var wasActive = false
        _activeSubSessionIds.update { current ->
            wasActive = subSessionId in current
            if (wasActive) current - subSessionId else current
        }
        wasActive
    }

    fun markStarted(subSessionId: String) = synchronized(slotLock) {
        _activeSubSessionIds.update { it + subSessionId }
    }

    fun tryMarkStarted(subSessionId: String): Boolean = synchronized(slotLock) {
        val active = _activeSubSessionIds.value
        if (subSessionId in active) return@synchronized true
        if (active.size + reservedSlots >= MAX_RUNNING) return@synchronized false
        _activeSubSessionIds.value = active + subSessionId
        true
    }

    suspend fun recordForDisplay(
        event: SubAgentEvent,
        finish: (suspend () -> Boolean)? = null
    ): SubAgentInteractionEntity? = persist(event, finish)

    suspend fun emit(
        event: SubAgentEvent,
        onSpawnSlotConsumed: (() -> Unit)? = null,
        finish: (suspend () -> Boolean)? = null
    ) {
        val target = if (event.stoppedByParent) event.stopTarget ?: stopTarget(event.subSessionId) else null
        val event = if (target != null) event.copy(stopTarget = target, runId = event.runId ?: target.runId) else event
        if (target != null) {
            val current = targets[event.subSessionId]?.target
            if (current == null) {
                if (target.requestId != null || event.subSessionId !in activeSubSessionIds.value) return
            } else if (current !== target) return
            if (target.stopped || event.runId != null && event.runId != target.runId) return
        }
        val entry = if (target != null && journal != null) journal.recordParentStopOnce(event) ?: return
            else persist(event, finish)
        if (target != null && ownsStop(event)) {
            if (entry?.kind != SubAgentEventType.COMPLETED.name) {
                target.stopped = true
                target.spawnRegistration?.complete(false)
            }
        } else if (entry != null && journal?.isCurrent(entry) == false) {
            if (event.type == SubAgentEventType.SPAWNED) {
                releaseSlots(1)
                onSpawnSlotConsumed?.invoke()
            }
            return
        }
        if (event.type == SubAgentEventType.STARTED || event.type == SubAgentEventType.INSTRUCTION_CANCELLED) return
        synchronized(slotLock) {
            // 同步维护活跃集合；SPAWNED 同时把一个预留名额转为正式活跃
            when (event.type) {
                SubAgentEventType.SPAWNED -> {
                    if (event.subSessionId in _activeSubSessionIds.value) return
                    val binding = Binding(SubAgentStopTarget(UUID.randomUUID().toString(), spawnId = event.eventId), reserved = true)
                    if (targets.putIfAbsent(event.subSessionId, binding) != null) return
                    _activeSubSessionIds.update { it + event.subSessionId }
                    reservedSlots = (reservedSlots - 1).coerceAtLeast(0)
                }
                SubAgentEventType.COMPLETED, SubAgentEventType.FAILED,
                SubAgentEventType.STOPPED, SubAgentEventType.DELETED, SubAgentEventType.INTERRUPTED -> {
                    if (target != null && !ownsStop(event) && (target.requestId != null || targets.containsKey(event.subSessionId))) return
                    if (target == null) release(event.subSessionId)
                    else _activeSubSessionIds.update { it - event.subSessionId }
                    if (event.type == SubAgentEventType.DELETED) {
                        targets.remove(event.subSessionId)?.target?.spawnRegistration?.complete(false)
                    }
                }
                SubAgentEventType.MESSAGE_FROM_PARENT, SubAgentEventType.MESSAGE_FROM_SUB,
                SubAgentEventType.STARTED, SubAgentEventType.INSTRUCTION_CANCELLED -> Unit
            }
        }
        val settled = if (entry?.kind == SubAgentEventType.COMPLETED.name && event.type != SubAgentEventType.COMPLETED) {
            event.copy(type = SubAgentEventType.COMPLETED, detail = "", origin = entry.origin, sourceMessageId = entry.sourceMessageId)
        } else event
        try {
            // 缓冲区已满时 emit 可以挂起；此时名额已转交，创建方不能再归还同一个名额。
            if (event.type == SubAgentEventType.SPAWNED) onSpawnSlotConsumed?.invoke()
            _events.emit(if (entry == null) settled else settled.copy(
                generation = entry.generation, parentGeneration = entry.parentGeneration, runId = entry.runId
            ))
        } catch (failure: Throwable) {
            if (event.type == SubAgentEventType.SPAWNED) releaseSpawn(event)
            throw failure
        }
    }

    private suspend fun persist(
        event: SubAgentEvent,
        finish: (suspend () -> Boolean)?
    ): SubAgentInteractionEntity? {
        val persistentJournal = journal
        if (persistentJournal != null) return persistentJournal.record(event, finish)
        if (finish != null && !finish()) throw kotlinx.coroutines.CancellationException("Subagent run no longer owned")
        return null
    }

    companion object {

        /** 同时运行的子代理上限。判定以此为准，工具层只引用不自己再写一份。 */
        const val MAX_RUNNING = 9
    }
}
