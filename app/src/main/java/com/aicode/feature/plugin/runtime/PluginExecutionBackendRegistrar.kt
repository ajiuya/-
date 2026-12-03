package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.plugin.domain.PluginManager
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import com.aicode.core.util.FileLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Singleton
class PluginExecutionBackendRegistrar @Inject constructor(
    private val plugins: PluginManager,
    private val runtime: PluginRuntimeManager,
    private val backends: ExecutionBackendRegistry,
    private val workspaces: PluginWorkspaceRegistry,
    private val gateway: Provider<PluginHostGateway>
) {
    private val lock = Any()
    private val publications = LinkedHashMap<String, ExecutionBackendRegistry.Publication>()
    private val revocations = plugins.registerRevocationListener { id -> removeAll(id) }
    private val started = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            plugins.ensureLoaded()
            plugins.snapshot.collectLatest {
                try { syncAll() }
                catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
                catch (failure: Exception) { FileLogger.w("PluginBackendRegistrar", "Plugin backend publication failed", failure) }
            }
        }
    }

    suspend fun syncAll() {
        plugins.ensureLoaded()
        val contributions = plugins.executionBackends()
        synchronized(lock) {
            val wanted = contributions.map { it.value.key }.toSet()
            publications.values.toList().filter { it.backend.id !in wanted }.forEach(::remove)
            contributions.forEach { contribution ->
                val capture = contribution.capture
                val previous = publications[contribution.value.key]
                val adapter = previous?.backend as? PluginExecutionBackendAdapter
                if (adapter != null && adapter.capture.installRevision == capture.installRevision &&
                    adapter.capture.contentHash == capture.contentHash && adapter.capture.activationEpoch == capture.activationEpoch) {
                    previous.checkCurrent()
                    return@forEach
                }
                previous?.let(::remove)
                val owner = Any()
                lateinit var created: PluginExecutionBackendAdapter
                created = PluginExecutionBackendAdapter(contribution.value, capture, runtime, gateway, {
                    if (backends.find(contribution.value.key) !== created) {
                        throw kotlinx.coroutines.CancellationException("Plugin backend publication changed")
                    }
                })
                val publication = backends.publish(created, owner, capture::checkActive)
                publications[created.id] = publication
            }
        }
    }

    fun removeAll(pluginId: String) = synchronized(lock) {
        publications.values.toList().filter { (it.backend as? PluginExecutionBackendAdapter)?.capture?.id == pluginId }.forEach(::remove)
    }

    private fun remove(publication: ExecutionBackendRegistry.Publication) {
        publications.remove(publication.backend.id, publication)
        workspaces.revoke(publication)
        backends.revoke(publication)
    }
}
