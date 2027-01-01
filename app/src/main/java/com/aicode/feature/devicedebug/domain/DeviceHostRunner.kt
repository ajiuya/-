package com.aicode.feature.devicedebug.domain

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionNamespace
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuShellService
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

@Singleton
class DeviceHostRunner @Inject constructor(
    private val policy: ToolPermissionPolicyEngine,
    private val shizuku: ShizukuManager,
    private val approval: DeviceApproval,
    @param:ApplicationContext private val appContext: Context,
) {
    suspend fun run(command: String, context: AgentContext, check: () -> Unit): String {
        requireAllowedCommand(command)
        val session = context.sessionId?.takeIf(String::isNotBlank) ?: throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        val owner = currentCoroutineContext()
        val execution = WorkspaceExecutionContext.current()
        fun checkSource() {
            owner.ensureActive()
            check()
            if (WorkspaceExecutionContext.current() !== execution) throw ExecutionSourceChangedException()
            execution?.checkCurrent()
        }
        checkSource()
        val args = mapOf("command" to JsonPrimitive(command), "timeout" to JsonPrimitive(TIMEOUT_SECONDS))
        val reviewed = freeze(policy.evaluate("Shizuku", args, session, execution))
        requireAvailable(reviewed)
        val identity = reviewed.shizukuIdentity ?: throw DeviceFailure("SHIZUKU_NOT_READY")
        fun checkLive() {
            checkSource()
            if (shizuku.accessSnapshot() != identity) throw ExecutionSourceChangedException()
        }
        checkLive()
        val needsApproval = reviewed.verdict == Verdict.ASK || reviewed.hostSystemUncertainties.isNotEmpty() ||
            reviewed.hostSystemTargets.any { it.startsWith("WRITE:") || it.startsWith("READ_WRITE:") }
        if (needsApproval) {
            approval.confirm(
                context, "Shizuku", reviewed.askTitle ?: appContext.getString(R.string.shizuku_confirmation_title),
                listOf(command, reviewed.approvalNote ?: appContext.getString(R.string.shizuku_confirmation_details, TIMEOUT_SECONDS))
                    .joinToString("\n\n"), ::checkLive
            )
        }
        checkLive()
        val current = freeze(policy.evaluate("Shizuku", args, session, execution))
        if (current.channelUnavailable) throw ExecutionSourceChangedException()
        requireAvailable(current)
        checkProof(reviewed, current, needsApproval)
        checkLive()
        val permit = shizuku.authorize(session, command, identity) ?: throw ExecutionSourceChangedException()
        try {
            checkLive()
            val result = withTimeoutOrNull(TIMEOUT_MS) {
                shizuku.runApprovedCommand(command, TIMEOUT_MS, session, permit)
            } ?: throw DeviceFailure("SHIZUKU_COMMAND_TIMEOUT")
            checkLive()
            if (result.exitCode != 0) throw DeviceFailure(
                if (result.exitCode == ShizukuShellService.EXIT_TIMEOUT) "SHIZUKU_COMMAND_TIMEOUT" else "SHIZUKU_COMMAND_FAILED"
            )
            return result.output
        } finally {
            shizuku.revokePermit(permit)
        }
    }

    private fun requireAvailable(evaluation: EvalResult) {
        if (evaluation.channelUnavailable) throw DeviceFailure("SHIZUKU_NOT_READY")
        if (evaluation.verdict == Verdict.DENY) throw DeviceFailure("SYSTEM_DENIED")
        val identity = evaluation.shizukuIdentity
        if (identity == null || identity.uid !in setOf(0, 2000) || identity.connectionId.isBlank()) {
            throw DeviceFailure("SHIZUKU_NOT_READY")
        }
        val source = evaluation.permissionSource ?: throw ExecutionSourceChangedException()
        if (source.namespace != PermissionNamespace.HOST ||
            source.pluginSourceIdentity != null || evaluation.rootGeneration != null ||
            evaluation.rootAuthorityId != null || evaluation.hostWriteRootGeneration != null ||
            evaluation.hostWriteRootAuthorityId != null
        ) throw ExecutionSourceChangedException()
    }

    private fun checkProof(reviewed: EvalResult, current: EvalResult, approved: Boolean) {
        if (reviewed.permissionSource != current.permissionSource ||
            reviewed.hostSystemTargets != current.hostSystemTargets ||
            reviewed.hostSystemUncertainties != current.hostSystemUncertainties ||
            reviewed.hostWriteRootGeneration != current.hostWriteRootGeneration ||
            reviewed.hostWriteRootAuthorityId != current.hostWriteRootAuthorityId ||
            reviewed.rootGeneration != current.rootGeneration || reviewed.rootAuthorityId != current.rootAuthorityId ||
            reviewed.shizukuIdentity != current.shizukuIdentity || (current.verdict == Verdict.ASK && !approved)
        ) throw ExecutionSourceChangedException()
    }

    private fun freeze(evaluation: EvalResult) = evaluation.copy(
        hostSystemTargets = evaluation.hostSystemTargets.toSet(),
        hostSystemUncertainties = evaluation.hostSystemUncertainties.toSet(),
    )

    private fun requireAllowedCommand(command: String) {
        val uid = LOGCAT.matchEntire(command)?.groupValues?.get(1)?.toIntOrNull()
        if (uid != null && uid >= 10_000) return
        val packageName = MEMINFO.matchEntire(command)?.groupValues?.get(1)
            ?: GFXINFO.matchEntire(command)?.groupValues?.get(1)
        if (packageName != null && packageName.length <= 255 && PACKAGE.matches(packageName)) return
        throw DeviceFailure("DEVICE_HOST_COMMAND_NOT_ALLOWED")
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
        const val TIMEOUT_MS = TIMEOUT_SECONDS * 1_000
        val LOGCAT = Regex("/system/bin/logcat -d -b main -b crash --uid=([1-9][0-9]{4,9}) -v epoch,uid -t 1000")
        val MEMINFO = Regex("/system/bin/dumpsys meminfo ([A-Za-z0-9_.]+)")
        val GFXINFO = Regex("/system/bin/dumpsys gfxinfo ([A-Za-z0-9_.]+) framestats")
        val PACKAGE = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*){1,30}")
    }
}
