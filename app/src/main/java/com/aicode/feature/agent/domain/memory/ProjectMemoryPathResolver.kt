package com.aicode.feature.agent.domain.memory

import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

class ProjectMemoryPathResolver @Inject constructor() {
    fun resolve(identity: ProjectMemoryIdentity, rawPath: String): String? = freeze(identity)(rawPath)

    fun freeze(identity: ProjectMemoryIdentity): (String) -> String? {
        val normalized = ProjectMemoryIdentityResolver.normalize(identity)
        val lexical = normalized.mode == "remote_ssh" || normalized.mode == "plugin"
        val original = identity.projectRoot
        val root = if (lexical) normalized.projectRoot else File(original).canonicalPath
        val pluginRef = if (normalized.mode == "plugin") {
            WorkspaceRef(requireNotNull(normalized.backendInstanceId), requireNotNull(normalized.workspaceId))
        } else null
        val execution = if (pluginRef != null) WorkspaceExecutionContext.current() else null
        fun checkPluginSource() {
            if (pluginRef == null) return
            val installed = WorkspaceExecutionContext.current()
            if (execution != null && installed != null && execution !== installed) {
                throw CancellationException("Plugin memory path execution changed")
            }
            val source = execution ?: installed ?: return
            source.checkCurrent()
            if (source.workspaceRef != pluginRef || source.workspacePath == null ||
                ProjectMemoryIdentityResolver.normalizeRoot(source.workspacePath) != root
            ) throw CancellationException("Plugin memory path workspace changed")
        }
        checkPluginSource()
        return resolver@ { raw ->
            checkPluginSource()
            if (raw.isBlank() || raw.length > 4096 || raw.any { it.isISOControl() || it == '\\' }) return@resolver null
            if (!lexical && File(original).canonicalPath != root) return@resolver null
            val path = when {
                raw == "~/workspace" -> root
                raw.startsWith("~/workspace/") -> "$root/${raw.removePrefix("~/workspace/")}"
                !lexical && raw == "/root/workspace" -> root
                !lexical && raw.startsWith("/root/workspace/") -> "$root/${raw.removePrefix("/root/workspace/")}"
                raw.startsWith('~') -> return@resolver null
                raw.startsWith('/') -> raw
                else -> "$root/$raw"
            }
            try {
                val resolved = if (lexical) ProjectMemoryIdentityResolver.normalizeRoot(path) else File(path).canonicalPath
                resolved.takeIf { ProjectMemoryIdentityResolver.containsRoot(root, it) }
            } catch (_: java.io.IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
