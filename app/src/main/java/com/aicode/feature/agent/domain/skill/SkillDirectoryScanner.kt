package com.aicode.feature.agent.domain.skill

import com.aicode.core.util.FileLogger
import com.aicode.feature.workspace.domain.AgentConfigKind
import com.aicode.feature.workspace.domain.AgentConfigParseCache
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.agentConfigTextBytes
import com.aicode.feature.workspace.domain.agentConfigToolBytes
import java.util.Collections
import kotlinx.coroutines.CancellationException

/**
 * 目录型技能源的共享扫描逻辑：递归查找 SKILL.md / CLAUDE.md，
 * 每个含指令文件的目录解析为一个 Skill。
 *
 * 目录经 [FileAccessProvider] 以容器路径访问，本地与远程（SSH）同一套逻辑。
 */
object SkillDirectoryScanner {
    private const val TAG = "SkillDirectoryScanner"

    /** 允许一定的嵌套深度（比如 repo/skills/my-skill/SKILL.md）。 */
    private const val MAX_DEPTH = 4
    private const val SKILL_FILE = "SKILL.md"
    private const val CLAUDE_FILE = "CLAUDE.md"
    private val parsedSnapshots = AgentConfigParseCache<Skill> { skill ->
        agentConfigTextBytes(skill.name, skill.description, skill.dirPath, skill.instructions) +
            agentConfigToolBytes(skill.requiredTools)
    }

    /**
     * 扫描 [root] 目录下所有合法技能，按名称排序。
     * 目录不存在时返回空列表；扫描过程异常（IO 失败、远程工作区未连接等）时降级为空列表并记日志，
     * 不向上抛——技能扫描失败不该让调用方（工作区切换、AI 请求）崩溃。
     */
    fun scan(provider: FileAccessProvider, root: String, forceRefresh: Boolean = false): List<Skill> {
        provider.agentConfigSnapshot(root, AgentConfigKind.SKILLS, forceRefresh)?.let { snapshot ->
            return parsedSnapshots.get(root, snapshot) { files ->
                files.map { (path, text) ->
                    val dir = path.substringBeforeLast('/')
                    val skill = SkillParser.parseText(text, dir.substringAfterLast('/').ifBlank { dir })
                    skill.copy(dirPath = dir, requiredTools = Collections.unmodifiableList(skill.requiredTools.toList()))
                }.sortedBy { it.name.lowercase() }
            }
        }
        return runCatching {
            val dirs = provider.listFilesRecursive(root, MAX_DEPTH)
                .filter { relative ->
                    val name = relative.substringAfterLast('/')
                    name.equals(SKILL_FILE, ignoreCase = true) || name.equals(CLAUDE_FILE, ignoreCase = true)
                }
                .map { it.substringBeforeLast('/', "") }
                .distinct()

            val base = root.trimEnd('/')
            dirs.mapNotNull { relative ->
                val dirPath = if (relative.isEmpty()) base else "$base/$relative"
                SkillParser.parse(provider, dirPath)
            }.sortedBy { it.name.lowercase() }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            FileLogger.w(TAG, "扫描技能目录失败: $root", e)
            emptyList()
        }
    }
}
