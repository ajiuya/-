package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Singleton
class PluginWorkspaceHostService @Inject constructor(
    private val backends: ExecutionBackendRegistry,
    private val workspaces: PluginWorkspaceRegistry,
    private val gateway: Provider<PluginHostGateway>
) {
    val methods = setOf("workspaces.upsert", "workspaces.remove", "workspaces.set")

    suspend fun call(context: PluginInvocationContext, method: String, params: JsonObject): JsonElement {
        context.checkIntegrity()
        if (method !in methods) invalid()
        val allowed = if (method == "workspaces.remove") setOf("backendId", "workspaceIds") else setOf("backendId", "workspaces")
        if (params.keys.any { it !in allowed }) invalid()
        val id = (params["backendId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
        val publication = backends.publication(id) ?: throw PluginHostException("BACKEND_NOT_FOUND", "Plugin backend is unavailable")
        val adapter = publication.backend as? PluginExecutionBackendAdapter ?: forbidden()
        if (adapter.capture.id != context.capture.id || adapter.capture.installRevision != context.capture.installRevision ||
            adapter.capture.contentHash != context.capture.contentHash || adapter.capture.activationEpoch != context.capture.activationEpoch) forbidden()
        val items = if (method != "workspaces.remove") adapter.parseWorkspaces(params["workspaces"]) else emptyList()
        val ids = if (method == "workspaces.remove") {
            val raw = params["workspaceIds"] as? JsonArray ?: invalid()
            if (raw.size > PluginExecutionBackendAdapter.MAX_WORKSPACES) invalid()
            raw.map { (it as? JsonPrimitive)?.takeIf { value -> value.isString && value.content.isNotBlank() && value.content.length <= 1024 }?.content ?: invalid() }
        } else emptyList()
        val commit = workspaces.preparePush(publication, context, method, items, ids)
        gateway.get().authorize(context, method, params, PluginApprovalOperation.EXECUTE_TOOL, params.toString())
        context.checkIntegrity()
        commit()
        return buildJsonObject { put("ok", true); put("count", if (method == "workspaces.remove") ids.size else items.size) }
    }

    private fun invalid(): Nothing = throw PluginHostException("PARAM_INVALID", "Invalid workspace registration")
    private fun forbidden(): Nothing = throw PluginHostException("FORBIDDEN", "Backend does not belong to this plugin capture")
}
