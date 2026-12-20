package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.model.SpeedTier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.generalDataStore by preferencesDataStore(
    name = "general_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

data class StreamRecoverySettings(
    val enabled: Boolean = false,
    val limit: Int = 3,
    val waitForNetwork: Boolean = true,
    val showStatus: Boolean = true,
    val checkProxy: Boolean = true,
    val subagentsEnabled: Boolean = false
) {
    fun enabledFor(subagent: Boolean): Boolean = if (subagent) subagentsEnabled else enabled
}

/** App 启动（含切换工作区）时进入哪个会话。 */
enum class StartupSessionMode {
    /** 新开会话：复用当前工作区里还没发过消息的空会话，否则新建。 */
    NEW_SESSION,

    /** 打开最近会话：直接进入最近更新的会话，该工作区还没有会话时才新建。 */
    RECENT_SESSION
}

/**
 * 「偏好设置」里的用户偏好。
 *
 * 目前八项：拉取模型成功后是否自动移除远端已不存在的本地模型（默认开启）、
 * 启动时进入新会话还是最近会话（默认新开会话）、首字 / 数据块间隔超时（秒）、
 * 网络请求的最大重试次数（默认 6）、回车发送、自动压缩阈值、
 * sendFile 单个文件大小上限（默认 100MB），
 * 以及移除外部本地工作区时是否一并删除其聊天记录（默认关闭）。
 * DataStore 用法与 [KeepaliveSettingsRepository] 一致。
 */
@Singleton
class GeneralSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        const val DEFAULT_SFTP_CHANNEL_LIMIT = 3
        const val MIN_SFTP_CHANNEL_LIMIT = 1
        const val MAX_SFTP_CHANNEL_LIMIT = 20
        private val SFTP_CHANNEL_LIMIT_KEY = intPreferencesKey("sftp_channel_limit")
        const val DEFAULT_TYPEWRITER_CHARS_PER_SECOND = 30
        const val MIN_TYPEWRITER_CHARS_PER_SECOND = 30
        const val MAX_TYPEWRITER_CHARS_PER_SECOND = 350
        private val TYPEWRITER_CHARS_PER_SECOND_KEY = intPreferencesKey("typewriter_chars_per_second")
        private val SPEED_TIER_KEY = stringPreferencesKey("speed_tier")
        private val AUTO_REMOVE_STALE_MODELS_KEY = booleanPreferencesKey("auto_remove_stale_models")
        private val STARTUP_SESSION_MODE_KEY = stringPreferencesKey("startup_session_mode")
        private val FIRST_BYTE_TIMEOUT_SEC_KEY = intPreferencesKey("first_byte_timeout_sec")
        private val STREAM_IDLE_TIMEOUT_SEC_KEY = intPreferencesKey("stream_idle_timeout_sec")
        private val MAX_NETWORK_RETRIES_KEY = intPreferencesKey("max_network_retries")
        private val STREAM_RECOVERY = booleanPreferencesKey("stream_recovery")
        private val SUBAGENT_STREAM_RECOVERY = booleanPreferencesKey("subagent_stream_recovery")
        private val STREAM_LIMIT = intPreferencesKey("stream_recovery_limit")
        private val STREAM_WAIT = booleanPreferencesKey("stream_recovery_wait")
        private val STREAM_STATUS = booleanPreferencesKey("stream_recovery_status")
        private val PROXY_FAILURE_CHECK = booleanPreferencesKey("proxy_failure_check")
        private val ENTER_TO_SEND_KEY = booleanPreferencesKey("enter_to_send")
        private val AUTO_EXPAND_REASONING_KEY = booleanPreferencesKey("auto_expand_reasoning")
        private val COMPACTION_THRESHOLD_PERCENT_KEY = intPreferencesKey("compaction_threshold_percent")
        private val COMPACTION_REASONING_EFFORT_KEY = stringPreferencesKey("compaction_reasoning_effort")
        private val SENDFILE_MAX_SIZE_MB_KEY = intPreferencesKey("sendfile_max_size_mb")
        private val GOAL_MAX_TURNS_KEY = intPreferencesKey("goal_max_turns")
        private val GOAL_MAX_TOKENS_KEY = intPreferencesKey("goal_max_tokens")
        private val DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY = booleanPreferencesKey("delete_external_workspace_sessions")
        /** 「提示词」页使用说明公告已展示内容的哈希；无值或与当前内容哈希不一致时重新弹出。 */
        private val PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY = stringPreferencesKey("prompts_announcement_shown_hash")

        /** 首字超时默认 5 分钟，与原硬编码值一致。 */
        private const val DEFAULT_FIRST_BYTE_TIMEOUT_SEC = 300

        /** 数据块间隔超时默认 5 分钟：服务端静默时能自行断开并重试，避免本轮永久停在「执行中」。 */
        private const val DEFAULT_STREAM_IDLE_TIMEOUT_SEC = 300

        /** 网络重试次数默认 6，与原硬编码值一致。 */
        private const val DEFAULT_MAX_NETWORK_RETRIES = 6

        /** 自动压缩阈值默认 85%。 */
        private const val DEFAULT_COMPACTION_THRESHOLD_PERCENT = 85

        /** sendFile 单个文件大小上限默认 100MB，与原硬编码值一致。 */
        private const val DEFAULT_SENDFILE_MAX_SIZE_MB = 100

        /** goal 自主循环最大续跑轮数默认 50。 */
        private const val DEFAULT_GOAL_MAX_TURNS = 50

        /** goal 自主循环 token 预算默认 500k（按输入+输出累计）。 */
        private const val DEFAULT_GOAL_MAX_TOKENS = 500_000
    }

    private fun recoverySettings(prefs: androidx.datastore.preferences.core.Preferences): StreamRecoverySettings {
        val defaults = StreamRecoverySettings()
        return StreamRecoverySettings(
            enabled = prefs[STREAM_RECOVERY] ?: defaults.enabled,
            subagentsEnabled = prefs[SUBAGENT_STREAM_RECOVERY] ?: defaults.subagentsEnabled,
            limit = (prefs[STREAM_LIMIT] ?: defaults.limit).coerceIn(1, 3),
            waitForNetwork = prefs[STREAM_WAIT] ?: defaults.waitForNetwork,
            showStatus = prefs[STREAM_STATUS] ?: defaults.showStatus,
            checkProxy = prefs[PROXY_FAILURE_CHECK] ?: defaults.checkProxy
        )
    }

    val streamRecoveryFlow = context.generalDataStore.data.map(::recoverySettings)

    suspend fun updateStreamRecovery(change: (StreamRecoverySettings) -> StreamRecoverySettings) {
        context.generalDataStore.edit { prefs ->
            val settings = change(recoverySettings(prefs))
            prefs[STREAM_RECOVERY] = settings.enabled
            prefs[SUBAGENT_STREAM_RECOVERY] = settings.subagentsEnabled
            prefs[STREAM_LIMIT] = settings.limit.coerceIn(1, 3)
            prefs[STREAM_WAIT] = settings.waitForNetwork
            prefs[STREAM_STATUS] = settings.showStatus
            prefs[PROXY_FAILURE_CHECK] = settings.checkProxy
        }
    }

    val sftpChannelLimitFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[SFTP_CHANNEL_LIMIT_KEY] ?: DEFAULT_SFTP_CHANNEL_LIMIT)
            .coerceIn(MIN_SFTP_CHANNEL_LIMIT, MAX_SFTP_CHANNEL_LIMIT)
    }

    suspend fun setSftpChannelLimit(limit: Int) {
        context.generalDataStore.edit {
            it[SFTP_CHANNEL_LIMIT_KEY] = limit.coerceIn(MIN_SFTP_CHANNEL_LIMIT, MAX_SFTP_CHANNEL_LIMIT)
        }
    }

    val typewriterCharsPerSecondFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[TYPEWRITER_CHARS_PER_SECOND_KEY] ?: DEFAULT_TYPEWRITER_CHARS_PER_SECOND)
            .coerceIn(MIN_TYPEWRITER_CHARS_PER_SECOND, MAX_TYPEWRITER_CHARS_PER_SECOND)
    }

    suspend fun typewriterCharsPerSecond(): Int = typewriterCharsPerSecondFlow.first()

    suspend fun setTypewriterCharsPerSecond(value: Int) {
        context.generalDataStore.edit {
            it[TYPEWRITER_CHARS_PER_SECOND_KEY] = value.coerceIn(
                MIN_TYPEWRITER_CHARS_PER_SECOND, MAX_TYPEWRITER_CHARS_PER_SECOND
            )
        }
    }

    /** 拉取模型后自动对齐本地列表的开关流；未设置时回退到 true（默认开启）。 */
    val autoRemoveStaleModelsFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[AUTO_REMOVE_STALE_MODELS_KEY] ?: true }

    suspend fun setAutoRemoveStaleModels(enabled: Boolean) {
        context.generalDataStore.edit { it[AUTO_REMOVE_STALE_MODELS_KEY] = enabled }
    }

    /** 启动时会话偏好流；未设置或值无法识别时回退到 [StartupSessionMode.NEW_SESSION]。 */
    val startupSessionModeFlow: Flow<StartupSessionMode> = context.generalDataStore.data.map { prefs ->
        when (prefs[STARTUP_SESSION_MODE_KEY]) {
            StartupSessionMode.RECENT_SESSION.name -> StartupSessionMode.RECENT_SESSION
            else -> StartupSessionMode.NEW_SESSION
        }
    }

    suspend fun setStartupSessionMode(mode: StartupSessionMode) {
        context.generalDataStore.edit { it[STARTUP_SESSION_MODE_KEY] = mode.name }
    }

    /** 切换到工作区前读一次偏好，避免在会话初始化路径上多开一条收集流。 */
    suspend fun startupSessionMode(): StartupSessionMode = startupSessionModeFlow.first()

    /** 备份快照：当前自动对齐开关。 */
    suspend fun autoRemoveStaleModelsSnapshot(): Boolean = autoRemoveStaleModelsFlow.first()

    /** 备份快照：当前启动时会话偏好名。 */
    suspend fun startupSessionModeSnapshot(): String = startupSessionModeFlow.first().name

    /** 从备份还原自动对齐开关。 */
    suspend fun restoreAutoRemoveStaleModels(enabled: Boolean) = setAutoRemoveStaleModels(enabled)

    /** 从备份还原启动时会话偏好；旧备份无此字段（null）或值无法识别时回退新开会话。 */
    suspend fun restoreStartupSessionMode(mode: String?) {
        setStartupSessionMode(
            StartupSessionMode.entries.firstOrNull { it.name == mode } ?: StartupSessionMode.NEW_SESSION
        )
    }

    /** 首字超时（秒）；0 表示不限制，未设置时回退到 300 秒。 */
    val firstByteTimeoutSecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[FIRST_BYTE_TIMEOUT_SEC_KEY] ?: DEFAULT_FIRST_BYTE_TIMEOUT_SEC).coerceAtLeast(0)
    }

    /** 流式响应相邻数据块间隔超时（秒）；0 表示不限制，未设置时回退到 300 秒。 */
    val streamIdleTimeoutSecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[STREAM_IDLE_TIMEOUT_SEC_KEY] ?: DEFAULT_STREAM_IDLE_TIMEOUT_SEC).coerceAtLeast(0)
    }

    suspend fun setFirstByteTimeoutSec(sec: Int) {
        context.generalDataStore.edit { it[FIRST_BYTE_TIMEOUT_SEC_KEY] = sec.coerceAtLeast(0) }
    }

    suspend fun setStreamIdleTimeoutSec(sec: Int) {
        context.generalDataStore.edit { it[STREAM_IDLE_TIMEOUT_SEC_KEY] = sec.coerceAtLeast(0) }
    }

    /** 装配 provider 前读取一次首字超时（毫秒）；0 表示不限制。 */
    suspend fun firstByteTimeoutMs(): Long = firstByteTimeoutSecFlow.first() * 1000L

    /** 装配 provider 前读取一次数据块间隔超时（毫秒）；0 表示不限制。 */
    suspend fun streamIdleTimeoutMs(): Long = streamIdleTimeoutSecFlow.first() * 1000L

    /** 备份快照：两个超时设置（秒）。 */
    suspend fun firstByteTimeoutSecSnapshot(): Int = firstByteTimeoutSecFlow.first()

    suspend fun streamIdleTimeoutSecSnapshot(): Int = streamIdleTimeoutSecFlow.first()

    suspend fun restoreFirstByteTimeoutSec(sec: Int) = setFirstByteTimeoutSec(sec)

    suspend fun restoreStreamIdleTimeoutSec(sec: Int) = setStreamIdleTimeoutSec(sec)

    /** 网络请求最大重试次数（不含首次请求）；0 表示不重试，未设置时回退到 6。 */
    val maxNetworkRetriesFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[MAX_NETWORK_RETRIES_KEY] ?: DEFAULT_MAX_NETWORK_RETRIES).coerceAtLeast(0)
    }

    suspend fun setMaxNetworkRetries(count: Int) {
        context.generalDataStore.edit { it[MAX_NETWORK_RETRIES_KEY] = count.coerceAtLeast(0) }
    }

    /** 装配 provider 前读取一次最大重试次数。 */
    suspend fun maxNetworkRetries(): Int = maxNetworkRetriesFlow.first()

    /** 备份快照：最大重试次数。 */
    suspend fun maxNetworkRetriesSnapshot(): Int = maxNetworkRetriesFlow.first()

    suspend fun restoreMaxNetworkRetries(count: Int) = setMaxNetworkRetries(count)

    /** 回车键是否直接发送消息；默认关闭（回车换行，由发送按钮发送）。 */
    val enterToSendFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[ENTER_TO_SEND_KEY] ?: false }

    suspend fun setEnterToSend(enabled: Boolean) {
        context.generalDataStore.edit { it[ENTER_TO_SEND_KEY] = enabled }
    }

    val autoExpandReasoningFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[AUTO_EXPAND_REASONING_KEY] ?: false }

    suspend fun autoExpandReasoning(): Boolean = autoExpandReasoningFlow.first()

    suspend fun setAutoExpandReasoning(enabled: Boolean) {
        context.generalDataStore.edit { it[AUTO_EXPAND_REASONING_KEY] = enabled }
    }

    /** 自动压缩触发阈值（上下文窗口的百分比）；默认 90，限定 1..100。 */
    val compactionThresholdPercentFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[COMPACTION_THRESHOLD_PERCENT_KEY] ?: DEFAULT_COMPACTION_THRESHOLD_PERCENT).coerceIn(1, 100)
    }

    suspend fun setCompactionThresholdPercent(percent: Int) {
        context.generalDataStore.edit { it[COMPACTION_THRESHOLD_PERCENT_KEY] = percent.coerceIn(1, 100) }
    }

    /** 压缩前读取一次触发阈值百分比。 */
    suspend fun compactionThresholdPercent(): Int = compactionThresholdPercentFlow.first()

    private fun parseCompactionReasoningEffort(value: String?): ReasoningEffort =
        ReasoningEffort.fromApiValue(value?.lowercase()) ?: ReasoningEffort.LOW

    val compactionReasoningEffortFlow: Flow<ReasoningEffort> = context.generalDataStore.data.map {
        parseCompactionReasoningEffort(it.asMap()[COMPACTION_REASONING_EFFORT_KEY] as? String)
    }

    suspend fun compactionReasoningEffort(): ReasoningEffort = compactionReasoningEffortFlow.first()

    suspend fun setCompactionReasoningEffort(effort: ReasoningEffort) {
        context.generalDataStore.edit { it[COMPACTION_REASONING_EFFORT_KEY] = effort.name }
    }

    /** 备份快照：回车发送开关与压缩设置。 */
    suspend fun enterToSendSnapshot(): Boolean = enterToSendFlow.first()

    suspend fun compactionThresholdPercentSnapshot(): Int = compactionThresholdPercentFlow.first()

    suspend fun compactionReasoningEffortSnapshot(): String = compactionReasoningEffort().name

    suspend fun restoreEnterToSend(enabled: Boolean) = setEnterToSend(enabled)

    suspend fun restoreCompactionThresholdPercent(percent: Int) = setCompactionThresholdPercent(percent)

    suspend fun restoreCompactionReasoningEffort(value: String) =
        setCompactionReasoningEffort(parseCompactionReasoningEffort(value))

    /** sendFile 单个文件大小上限（MB）；默认 100，下限 1，不设上限。 */
    val sendFileMaxSizeMbFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[SENDFILE_MAX_SIZE_MB_KEY] ?: DEFAULT_SENDFILE_MAX_SIZE_MB).coerceAtLeast(1)
    }

    suspend fun setSendFileMaxSizeMb(mb: Int) {
        context.generalDataStore.edit { it[SENDFILE_MAX_SIZE_MB_KEY] = mb.coerceAtLeast(1) }
    }

    /** goal 自主循环最大续跑轮数；默认 50，下限 1。 */
    val goalMaxTurnsFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[GOAL_MAX_TURNS_KEY] ?: DEFAULT_GOAL_MAX_TURNS).coerceAtLeast(1)
    }

    suspend fun setGoalMaxTurns(turns: Int) {
        context.generalDataStore.edit { it[GOAL_MAX_TURNS_KEY] = turns.coerceAtLeast(1) }
    }

    /** 启动 goal 循环前读取一次轮次上限。 */
    suspend fun goalMaxTurns(): Int = goalMaxTurnsFlow.first()

    /** goal 自主循环 token 预算（输入+输出累计）；默认 500000，下限 1000。 */
    val goalMaxTokensFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[GOAL_MAX_TOKENS_KEY] ?: DEFAULT_GOAL_MAX_TOKENS).coerceAtLeast(1000)
    }

    suspend fun setGoalMaxTokens(tokens: Int) {
        context.generalDataStore.edit { it[GOAL_MAX_TOKENS_KEY] = tokens.coerceAtLeast(1000) }
    }

    /** 启动 goal 循环前读取一次 token 预算。 */
    suspend fun goalMaxTokens(): Int = goalMaxTokensFlow.first()

    /** 执行 sendFile 前读取一次单个文件大小上限（MB）。 */
    suspend fun sendFileMaxSizeMb(): Int = sendFileMaxSizeMbFlow.first()

    /** 备份快照：sendFile 单个文件大小上限。 */
    suspend fun sendFileMaxSizeMbSnapshot(): Int = sendFileMaxSizeMbFlow.first()

    suspend fun restoreSendFileMaxSizeMb(mb: Int) = setSendFileMaxSizeMb(mb)

    /** 移除外部本地工作区时是否一并删除其聊天记录；默认关闭（仅解除关联、保留聊天记录）。 */
    val deleteExternalWorkspaceSessionsFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY] ?: false }

    suspend fun setDeleteExternalWorkspaceSessions(enabled: Boolean) {
        context.generalDataStore.edit { it[DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY] = enabled }
    }

    /** 移除外部工作区前读取一次该偏好。 */
    suspend fun deleteExternalWorkspaceSessions(): Boolean = deleteExternalWorkspaceSessionsFlow.first()

    /** 「提示词」页公告已展示内容的哈希；无值表示从未展示过。 */
    val promptsAnnouncementShownHashFlow: Flow<String?> = context.generalDataStore.data.map { prefs ->
        prefs[PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY]
    }

    suspend fun markPromptsAnnouncementShown(hash: String) {
        context.generalDataStore.edit { it[PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY] = hash }
    }

    /** 备份快照：外部工作区聊天记录处理偏好。 */
    suspend fun deleteExternalWorkspaceSessionsSnapshot(): Boolean = deleteExternalWorkspaceSessionsFlow.first()

    suspend fun restoreDeleteExternalWorkspaceSessions(enabled: Boolean) = setDeleteExternalWorkspaceSessions(enabled)

    val speedTierFlow: Flow<SpeedTier> = context.generalDataStore.data.map {
        SpeedTier.fromStorageValue(it.asMap()[SPEED_TIER_KEY] as? String)
    }

    suspend fun setSpeedTier(tier: SpeedTier) {
        context.generalDataStore.edit { it[SPEED_TIER_KEY] = tier.storageValue }
    }

    suspend fun speedTier(): SpeedTier = speedTierFlow.first()
}