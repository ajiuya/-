package com.aicode.feature.agent.domain.workflow

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WorkflowCapabilities(
    val streaming: Boolean = true,
    val tools: Boolean = true,
    val compaction: Boolean = false,
    val titleGeneration: Boolean = false
)

data class WorkflowDescriptor(
    val id: String,
    val displayName: String,
    val pluginId: String? = null,
    val capabilities: WorkflowCapabilities = WorkflowCapabilities()
)

class WorkflowNotFoundException(val workflowId: String) : IllegalStateException("WORKFLOW_NOT_FOUND: $workflowId")

@Singleton
class AgentWorkflowRegistry @Inject constructor() {
    private data class Entry(val descriptor: WorkflowDescriptor, val workflow: AgentWorkflow, val ownerToken: Any, val checkCurrent: () -> Unit)
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private val builtin = WorkflowDescriptor(BUILTIN_WORKFLOW_ID, "Agent")
    private val mutableWorkflows = MutableStateFlow(listOf(builtin))
    val workflows: StateFlow<List<WorkflowDescriptor>> = mutableWorkflows.asStateFlow()

    fun resolve(workflowId: String?, builtinWorkflow: AgentWorkflow): AgentWorkflow {
        if (workflowId.isNullOrBlank() || workflowId == BUILTIN_WORKFLOW_ID) return builtinWorkflow
        return synchronized(lock) {
            val entry = entries[workflowId] ?: throw WorkflowNotFoundException(workflowId)
            entry.checkCurrent()
            entry.workflow
        }
    }

    fun resolvePlugin(workflowId: String): AgentWorkflow = synchronized(lock) {
        val entry = entries[workflowId] ?: throw WorkflowNotFoundException(workflowId)
        entry.checkCurrent()
        entry.workflow
    }

    fun findDescriptor(workflowId: String?): WorkflowDescriptor? = synchronized(lock) {
        if (workflowId == BUILTIN_WORKFLOW_ID) builtin else entries[workflowId]?.let { it.checkCurrent(); it.descriptor }
    }

    fun syncPluginWorkflows(pluginId: String, workflows: List<Pair<WorkflowDescriptor, AgentWorkflow>>, ownerToken: Any, checkCurrent: () -> Unit) {
        require(pluginId.isNotBlank())
        require(workflows.map { it.first.id }.distinct().size == workflows.size)
        require(workflows.all { it.first.id.startsWith("$pluginId:") && it.first.id.length > pluginId.length + 1 && it.first.pluginId == pluginId })
        synchronized(lock) {
            checkCurrent()
            entries.entries.removeAll { it.value.descriptor.pluginId == pluginId }
            workflows.forEach { (descriptor, workflow) -> entries[descriptor.id] = Entry(descriptor, workflow, ownerToken, checkCurrent) }
            publish()
        }
    }

    fun unregisterPlugin(pluginId: String, ownerToken: Any) = synchronized(lock) {
        entries.entries.removeAll { it.value.descriptor.pluginId == pluginId && it.value.ownerToken === ownerToken }
        publish()
    }

    private fun publish() { mutableWorkflows.value = listOf(builtin) + entries.values.map { it.descriptor } }

    companion object { const val BUILTIN_WORKFLOW_ID = "builtin:stateful-agent" }
}
