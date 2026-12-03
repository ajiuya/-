package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.WorkflowCapabilities
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.plugin.domain.PluginManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@Singleton
class PluginWorkflowRegistrar @Inject constructor(
    private val plugins: PluginManager,
    private val runtime: PluginRuntimeManager,
    private val events: PluginWorkflowEventBus,
    private val gateway: Provider<PluginHostGateway>,
    private val registry: AgentWorkflowRegistry
) {
    private val started = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val owners = linkedMapOf<String, Any>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            plugins.ensureLoaded()
            plugins.snapshot.collectLatest {
                try { syncAll() } catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
            }
        }
    }

    fun syncAll() = synchronized(owners) {
        val snapshot = plugins.snapshot.value
        val grouped = plugins.workflows().groupBy { it.capture.id }
        owners.keys.filterNot { it in grouped }.toList().forEach { id ->
            owners.remove(id)?.let { registry.unregisterPlugin(id, it) }
        }
        grouped.forEach { (id, contributions) ->
            val token = Any()
            val check = {
                if (plugins.snapshot.value !== snapshot) throw CancellationException("Workflow publication changed")
                contributions.forEach { it.capture.checkActive() }
            }
            val entries: List<Pair<WorkflowDescriptor, AgentWorkflow>> = contributions.map { contribution ->
                val definition = contribution.value
                val descriptor = WorkflowDescriptor(definition.key, definition.title.resolve(Locale.getDefault().toLanguageTag()),
                    id, WorkflowCapabilities(definition.capabilities.streaming, definition.capabilities.tools,
                        definition.capabilities.compaction, definition.capabilities.titleGeneration))
                descriptor to PluginAgentWorkflowAdapter(contribution.capture, definition, runtime, events, gateway, check)
            }
            registry.syncPluginWorkflows(id, entries, token, check)
            owners.put(id, token)?.let { registry.unregisterPlugin(id, it) }
        }
    }
}
