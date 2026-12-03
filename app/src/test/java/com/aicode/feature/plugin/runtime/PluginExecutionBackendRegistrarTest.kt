package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginExecutionBackendRegistrarTest {
    @get:Rule val temporary = TemporaryFolder()
    private val runtime = mockk<PluginRuntimeManager>()
    private val gateway = mockk<PluginHostGateway>()
    private val backends = ExecutionBackendRegistry()
    private val workspaces = PluginWorkspaceRegistry(backends)

    private suspend fun manager(): PluginManager {
        val manager = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "state/registry.json"))
        val manifest = PluginCoreFixtures.manifest(""""executionBackends":[{"id":"remote","title":"Remote","handlers":{"fs":"fs","exec":"exec"}}]""",
            """{"type":"javascript","entry":"main.js"}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("main.js" to byteArrayOf())))
        return manager
    }

    @Test fun declarationSyncNeverStartsRuntimeOrRequestsNativeAuthorization() = runBlocking<Unit> {
        val manager = manager()
        val registrar = PluginExecutionBackendRegistrar(manager, runtime, backends, workspaces, Provider { gateway })
        registrar.syncAll()
        assertTrue(backends.backends.value.isEmpty())
        PluginCoreFixtures.activate(manager)
        registrar.syncAll()
        val first = backends.publication("sample.plugin:remote")
        assertNotNull(first)
        registrar.syncAll()
        assertSame(first, backends.publication("sample.plugin:remote"))
        verify { runtime wasNot Called; gateway wasNot Called }
    }

    @Test fun disableAndFastReenableRequireANewPublicationEvenWhenTheStableReferenceIsEqual() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.activate(manager)
        val registrar = PluginExecutionBackendRegistrar(manager, runtime, backends, workspaces, Provider { gateway })
        registrar.syncAll()
        val first = requireNotNull(backends.publication("sample.plugin:remote"))
        backends.setActiveBackend(first.backend.id)
        manager.disable("sample.plugin")
        assertNull(backends.activeBackend.value)
        assertEquals(first.backend.id, backends.activeBackendId.value)
        PluginCoreFixtures.activate(manager)
        registrar.syncAll()
        val fresh = requireNotNull(backends.publication("sample.plugin:remote"))
        assertNotSame(first, fresh)
        assertEquals(first.backend.instanceId, fresh.backend.instanceId)
        assertThrows(CancellationException::class.java) { first.checkCurrent() }
        assertSame(fresh, backends.publication(fresh.backend.id))
        verify { runtime wasNot Called; gateway wasNot Called }
    }
}
