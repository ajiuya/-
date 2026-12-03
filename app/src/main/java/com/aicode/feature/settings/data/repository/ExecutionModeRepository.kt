package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.executionModeDataStore by preferencesDataStore(
    name = "execution_mode_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/** 执行环境模式。 */
enum class ExecutionMode {
    /** 本地容器通道；名称为持久化兼容保留，实际 PRoot/CHROOT 由 ContainerProfile.localRuntime 决定。 */
    LOCAL_PROOT,
    /** 远程 SSH 服务器。 */
    REMOTE_SSH
}

/**
 * 持久化当前执行通道（本地容器 / 远程 SSH）；本地运行时类型由容器配置提供。
 *
 * 远程连接参数不再在此持久化，改由
 * [com.aicode.feature.agent.domain.container.ActiveRemoteConnectionResolver] 按当前激活容器 profile 实时解析。
 * 切换模式时由 DI 层据此注入对应的 [com.aicode.feature.agent.domain.container.CommandEngine]
 * 与 [com.aicode.feature.workspace.domain.FileAccessProvider] 实现。
 */
@Singleton
class ExecutionModeRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val MODE_KEY = stringPreferencesKey("execution_mode")
        val BACKEND_KEY = stringPreferencesKey("execution_backend")
    }

    /** 当前执行通道；无值时默认本地，具体运行时取所选容器配置（默认 PRoot）。 */
    val executionModeFlow: Flow<ExecutionMode> = context.executionModeDataStore.data.map { prefs ->
        prefs[MODE_KEY]?.let {
            runCatching { ExecutionMode.valueOf(it) }.getOrNull()
        } ?: ExecutionMode.LOCAL_PROOT
    }

    val selectedBackendIdFlow: Flow<String?> = context.executionModeDataStore.data.map { it[BACKEND_KEY] }

    suspend fun setSelectedBackendId(id: String?) {
        require(id == null || id.isNotBlank() && id.length <= 256 && id.none(Char::isISOControl))
        context.executionModeDataStore.edit { if (id == null) it.remove(BACKEND_KEY) else it[BACKEND_KEY] = id }
    }

    suspend fun setExecutionMode(mode: ExecutionMode) {
        context.executionModeDataStore.edit { it[MODE_KEY] = mode.name }
    }
}

/**
 * 归一化远程工作区根路径。旧版把默认值硬编码为 `/home/<用户名>/workspace`（对 home 不在
 * `/home/<用户名>` 的用户，如 root 的 `/root`，是错的）；`~/workspace` 则是符号链接占用的路径，
 * 不能当工作区根（会与链接相撞形成自引用）。这两类残留值与空值一律改回默认值。
 */
internal fun normalizeRemoteWorkspacePath(stored: String?, username: String): String {
    val v = stored?.trim().orEmpty()
    return if (v.isEmpty() || v == "/home/$username/workspace" || v == "~/workspace") {
        DEFAULT_REMOTE_WORKSPACE_ROOT
    } else {
        v
    }
}

/**
 * 远程工作区根目录的默认值。**不能用 `~/workspace`**——那是「当前工作区」符号链接占用的路径，
 * 同名会让根目录与链接相撞。
 */
internal const val DEFAULT_REMOTE_WORKSPACE_ROOT = "~/.aicode/workspaces"
