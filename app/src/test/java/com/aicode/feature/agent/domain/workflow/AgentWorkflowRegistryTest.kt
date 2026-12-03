package com.aicode.feature.agent.domain.workflow

import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWorkflowRegistryTest {
    private val builtin = mockk<AgentWorkflow>()
    private val registry = AgentWorkflowRegistry()

    @Test fun absentBindingSelectsBuiltinAndMissingExplicitBindingFails() {
        assertSame(builtin, registry.resolve(null, builtin))
        assertSame(builtin, registry.resolve(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID, builtin))
        try { registry.resolve("demo.plugin:gone", builtin); throw AssertionError("Missing workflow must fail") }
        catch (failure: WorkflowNotFoundException) { assertEquals("demo.plugin:gone", failure.workflowId) }
    }

    @Test fun lateOldRevocationCannotRemoveReplacementPublication() {
        val old = Any()
        val replacement = Any()
        val first = mockk<AgentWorkflow>()
        val second = mockk<AgentWorkflow>()
        val descriptor = WorkflowDescriptor("demo.plugin:flow", "Flow", "demo.plugin")
        registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to first), old) { }
        registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to second), replacement) { }
        registry.unregisterPlugin("demo.plugin", old)
        assertSame(second, registry.resolve(descriptor.id, builtin))
        registry.unregisterPlugin("demo.plugin", replacement)
        assertEquals(listOf(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID), registry.workflows.value.map { it.id })
    }

    @Test fun stalePublicationCannotResolveOrOverwriteNewWorkflow() {
        val descriptor = WorkflowDescriptor("demo.plugin:flow", "Flow", "demo.plugin")
        val current = mockk<AgentWorkflow>()
        registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to current), Any()) { }
        try {
            registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to mockk()), Any()) { throw CancellationException("stale") }
            throw AssertionError("Stale publication must fail")
        } catch (_: CancellationException) { }
        assertSame(current, registry.resolve(descriptor.id, builtin))
    }

    @Test fun foreignAndBuiltinIdsCannotBeRegisteredAndValidationIsAtomic() {
        val descriptor = WorkflowDescriptor("demo.plugin:flow", "Flow", "demo.plugin")
        val current = mockk<AgentWorkflow>()
        registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to current), Any()) { }
        for (id in listOf("foreign.plugin:flow", AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID)) {
            try {
                registry.syncPluginWorkflows("demo.plugin", listOf(descriptor.copy(id = id) to mockk()), Any()) { }
                throw AssertionError("Foreign registration must fail")
            } catch (_: IllegalArgumentException) { }
        }
        assertSame(current, registry.resolve(descriptor.id, builtin))
    }

    @Test fun revokedCaptureFailsBeforeReturningPreviouslyRegisteredAdapter() {
        var active = true
        val descriptor = WorkflowDescriptor("demo.plugin:flow", "Flow", "demo.plugin")
        registry.syncPluginWorkflows("demo.plugin", listOf(descriptor to mockk()), Any()) {
            if (!active) throw CancellationException("revoked")
        }
        active = false
        try { registry.resolve(descriptor.id, builtin); throw AssertionError("Revoked workflow must fail") }
        catch (_: CancellationException) { }
        assertTrue(registry.workflows.value.any { it.id == descriptor.id })
    }
}
