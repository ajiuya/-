package com.aicode.feature.devicedebug.domain

import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DeviceUserRejected : RuntimeException("USER_REJECTED")

@Singleton
class DeviceApproval @Inject constructor(
    private val permissions: ToolPermissionManager,
) {
    suspend fun confirm(context: AgentContext, toolName: String, title: String, details: String, check: () -> Unit): PermissionChoice {
        val session = context.sessionId?.takeIf(String::isNotBlank) ?: throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        check()
        val request = PendingToolPermission(
            id = UUID.randomUUID().toString(), toolName = toolName, title = title,
            summary = details, details = details, argsPreview = "{}", sessionId = session, reviewInApp = true,
            allowDeviceSession = toolName == "deviceSession",
        )
        val choice = coroutineScope {
            val decision = async(start = CoroutineStart.UNDISPATCHED) {
                permissions.awaitApproval(request)
            }
            val monitor = launch {
                while (isActive) {
                    delay(150)
                    try {
                        check()
                    } catch (_: Exception) {
                        permissions.revoke(request.id)
                        currentCoroutineContext().ensureActive()
                        throw ExecutionSourceChangedException()
                    }
                }
            }
            try {
                decision.await()
            } finally {
                permissions.revoke(request.id)
                monitor.cancelAndJoin()
            }
        }
        check()
        if (choice != PermissionChoice.ONCE && !(toolName == "deviceSession" && choice == PermissionChoice.ALWAYS_SESSION)) {
            throw DeviceUserRejected()
        }
        return choice
    }
}
