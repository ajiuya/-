package com.aicode.feature.settings.data.repository

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.NativeExecutionBackend
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.mockk

internal class LocalServiceBackendFixture {
    val registry = ExecutionBackendRegistry()
    val local = publish(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
        WorkspaceRef.nativeLocal(ContainerProfile.BUILTIN_ID, "/work").backendInstanceId, false)
    val ssh = publish(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID,
        WorkspaceRef.nativeSsh("host", 22, "user", "/work").backendInstanceId, true)

    init {
        check(registry.setActiveBackend(local.id))
    }

    fun plugin(remote: Boolean, localId: String = "cloud"): ExecutionBackend =
        publish("sample.runtime:$localId", WorkspaceRef.pluginBackendId("sample.runtime", localId), remote)

    fun select(backend: ExecutionBackend) {
        check(registry.setActiveBackend(backend.id))
    }

    private fun publish(id: String, instanceId: String, remote: Boolean): ExecutionBackend =
        NativeExecutionBackend(id, instanceId, id, BackendCapabilities(isRemoteEnvironment = remote), mockk(), mockk(), null)
            .also { registry.publish(it, Any()) {} }
}
