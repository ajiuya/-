package com.aicode.feature.agent.domain.tool

import android.content.Context
import com.aicode.R
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 按会话记录「这个会话最后一次看到的文件内容指纹」，用于写前版本校验（乐观并发控制）。
 *
 * ### 解决什么
 *
 * 锁（[WorkspaceFileLock]）只能覆盖「同时刻」的并发：A 持有锁写完后释放，B 再拿锁写的
 * 是**B 自己那份过期内容**——锁拦不住这种「跨时刻」的覆盖，因为 B 的读发生在很久以前
 * （LLM 推理窗口是秒到分钟级，期间文件可能已被改过多次）。
 *
 * 校验的是**内容**而不是锁，因此它对锁管不到的写入同样有效：容器内 `sed -i`、远端其他
 * 进程、用户编辑器保存，都会让内容变化，从而被检出。
 *
 * ### 协议
 *
 * - **读**：`readFile` 成功后 [recordRead] 当前指纹。
 * - **写**：写前比对 [get] 与当前指纹；不一致即拒绝（返回 `STALE_FILE`），
 *   由模型重新读取后重试。
 * - **没读过就写**（[get] 返回 null）**放行**：新文件、覆盖配置等场景模型不会先读，
 *   一律拒绝会打断正常流程。此时代价是漏判一次过期写，但那种情况本来也无从判断。
 *
 * ### 为什么按会话隔离
 *
 * 会话 A 读过的版本对会话 B 没有意义（B 可能压根没读过该文件）。按 `sessionId` 分桶，
 * 才能表达「**你**手上的内容过期了」这一语义。
 *
 * ### 容量
 *
 * 每个会话最多保留 [MAX_ENTRIES_PER_SESSION] 条，按访问序 LRU 淘汰。LLM 会话可能持续
 * 数小时并碰过成千上万个文件，不设上限就是内存泄漏。
 */
@Singleton
class FileVersionRegistry @Inject constructor() {

    private data class FileVersion(val fingerprint: String?, val readSinceRecovery: Boolean)

    /**
     * sessionId → (逻辑路径 → 指纹)。
     *
     * 内层用**访问序** LinkedHashMap 并在超出上限时淘汰最久未用的条目；因为要维持访问序，
     * 内层所有访问都在 `synchronized` 下进行（[get] 用无副作用的定位，见其注释）。
     */
    private val sessions = ConcurrentHashMap<String, SessionVersions>()

    /**
     * 记录 [sessionId] 最后一次看到的 [key] 的内容指纹。
     *
     * [sessionId] 为 null/空白时静默跳过（无会话上下文的调用，如后台任务，不参与校验）。
     */
    fun record(sessionId: String?, key: String, fingerprint: String) {
        val sid = sessionId?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty()) return
        val map = sessions.computeIfAbsent(sid) { SessionVersions() }
        synchronized(map) {
            map[key] = FileVersion(fingerprint, map[key]?.readSinceRecovery == true)
        }
    }

    fun beginRecovery(sessionId: String) {
        val map = sessions[sessionId.trim()] ?: return
        synchronized(map) { map.entries.removeAll { it.value.fingerprint != null } }
    }

    fun recordRead(sessionId: String?, key: String, fingerprint: String) {
        val sid = sessionId?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty() || fingerprint.isBlank()) return
        val map = sessions.computeIfAbsent(sid) { SessionVersions() }
        synchronized(map) { map[key] = FileVersion(fingerprint, readSinceRecovery = true) }
    }

    fun wasReadSinceRecovery(sessionId: String?, key: String): Boolean {
        val sid = sessionId?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty()) return false
        val map = sessions[sid] ?: return false
        synchronized(map) { return map[key]?.readSinceRecovery == true }
    }

    /** 取 [sessionId] 记录的 [key] 指纹；从未记录过返回 null。 */
    fun get(sessionId: String?, key: String): String? {
        val sid = sessionId?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty()) return null
        val map = sessions[sid] ?: return null
        synchronized(map) { return map[key]?.fingerprint }
    }

    /**
     * 登记一次**不属于任何 AI 会话**的写入（典型是编辑器保存）。
     *
     * 这里刻意不按会话分桶：编辑器是用户本人的操作，用户改完文件后，**所有**会话手上的
     * 版本都已过期，因此每个已存在的会话桶都要更新。只记在"通配桶"里会漏判——写前校验查的是
     * 自己会话的桶。
     */
    fun recordExternal(key: String, fingerprint: String) {
        if (key.isEmpty()) return
        for (map in sessions.values) {
            synchronized(map) {
                if (!map.unresolved(key)) map[key] = FileVersion(fingerprint, readSinceRecovery = false)
            }
        }
    }

    // A failed batch must revoke its read proof without making an unresolved conflict look like an untracked file.
    internal fun invalidateWrite(sessionId: String, key: String) {
        val map = sessions.computeIfAbsent(sessionId.trim()) { SessionVersions() }
        synchronized(map) { map[key] = FileVersion(null, false) }
    }

    internal fun hasUnresolvedWrite(sessionId: String, key: String): Boolean {
        val map = sessions[sessionId.trim()] ?: return false
        synchronized(map) { return map.unresolved(key) }
    }

    /** 忘记某会话对某路径的记录（如文件被删除、或回滚后需要重新建立基线）。 */
    fun forget(sessionId: String, key: String) {
        val map = sessions[sessionId.trim()] ?: return
        synchronized(map) { map.remove(key) }
    }

    /** 会话结束时清空其全部记录，避免长期驻留。 */
    fun clearSession(sessionId: String) {
        sessions.remove(sessionId.trim())
    }

    /** 当前跟踪的会话数，供测试与诊断使用。 */
    fun trackedSessionCount(): Int = sessions.size

    /** 某会话当前记录条数，供测试与诊断使用。 */
    fun trackedEntryCount(sessionId: String): Int {
        val map = sessions[sessionId] ?: return 0
        synchronized(map) { return map.size }
    }

    private class SessionVersions : LinkedHashMap<String, FileVersion>(16, 0.75f, true) {
        private var evictedConflict = false

        fun unresolved(key: String) = get(key)?.let { it.fingerprint == null } ?: evictedConflict

        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FileVersion>): Boolean {
            if (size <= MAX_ENTRIES_PER_SESSION) return false
            if (eldest.value.fingerprint != null) return true
            val tracked = entries.firstOrNull { it.value.fingerprint != null }
            if (tracked != null) {
                remove(tracked.key)
                return false
            }
            // Only an entire bucket of unresolved writes can force a conflict out of the bounded registry.
            evictedConflict = true
            return true
        }
    }

    private companion object {
        /**
         * 单会话最多保留的「路径 → 指纹」条数。512 条足够覆盖一次任务实际会回改的文件数；
         * 超出的部分按 LRU 淘汰，最坏后果是那部分文件退化成「没读过就写」的放行语义，
         * 而不是误报冲突。
         */
        const val MAX_ENTRIES_PER_SESSION = 512
    }
}

const val RECOVERY_READ_REQUIRED_CODE = "RECOVERY_READ_REQUIRED"

fun recoveryReadRequiredMessage(context: Context?, displayPath: String): String =
    context?.getString(R.string.recovery_file_read_required, displayPath)
        ?: "Before modifying an existing file in a recovered session, read the file again to obtain a valid content version, then retry. (File: $displayPath)"
