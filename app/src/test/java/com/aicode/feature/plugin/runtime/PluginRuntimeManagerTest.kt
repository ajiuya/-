package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginRuntimeManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val empty = JsonObject(emptyMap())
    private fun plugins() = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "host/registry.json"))
    private suspend fun active(manager: PluginManager, id: String = "sample.plugin", resident: Boolean = true): PluginCapture {
        val manifest = PluginCoreFixtures.manifest(id = id,
            runtime = """{"type":"javascript","entry":"main.js","resident":$resident}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("main.js" to "// fake never runs".toByteArray())))
        return PluginCoreFixtures.activate(manager, id)
    }
    private fun context(session: String = "one", check: () -> Unit = {}) = PluginRuntimeContext("/workspace", session, "invocation", check)
        .withExecutionSource("test-source:$session", com.aicode.feature.agent.domain.container.runtime.RuntimeOwner(
            com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN, "test-source:$session"), null, null)
    private suspend fun invoke(runtime: PluginRuntimeManager, capture: PluginCapture, context: PluginRuntimeContext = context(),
        host: suspend (String, JsonObject) -> JsonElement = { _, _ -> JsonPrimitive("host") }): JsonElement =
        runtime.invoke(capture, requireNotNull(capture.content.runtime), "run", empty, context, host)
    private fun answer(process: PluginFakeProcess, message: JsonObject) = process.send(buildJsonObject {
        put("jsonrpc", "2.0"); put("id", requireNotNull(message["id"])); put("result", "done")
    })
    private suspend fun failure(block: suspend () -> Unit): PluginProcessException = try { block(); error("failure expected") }
        catch (error: PluginProcessException) { error }

    @Test(timeout = 20_000) fun sameAuthorityResidentReusesProcessWithFrozenLaunchMetadata() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val context = context()
        try {
            val first = async { invoke(runtime, capture, context) }
            val process = withTimeout(5_000) { factory.started.receive() }
            answer(process, process.message())
            assertEquals(JsonPrimitive("done"), first.await())
            val second = async { invoke(runtime, capture, context) }
            answer(process, process.message())
            second.await()
            assertEquals(1, factory.launches.size)
            assertEquals(capture.installDir.absolutePath, factory.launches.single().workingDirectory)
            assertEquals(listOf("node", "main.js"), factory.launches.single().command)
            assertEquals(capture.id, factory.launches.single().environment["AICODE_PLUGIN_ID"])
            assertTrue(process.isAlive)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun pageChildrenShareOnlyTheProcessUntilTheirParentCloses() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val page = PluginInvocationContext(capture, null, "/workspace", null, plugins.dataDirectory(capture.id),
            kotlinx.coroutines.flow.emptyFlow(), sourceIdentity = Any(), runtimeOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "page")) {}
        try {
            val child = page.child()
            val firstContext = child.runtimeContext()
            val first = async { invoke(runtime, capture, firstContext) }
            val process = withTimeout(5_000) { factory.started.receive() }
            val message = process.message()
            val sibling = page.child()
            assertEquals("PLUGIN_BUSY", failure { invoke(runtime, capture, sibling.runtimeContext()) }.code)
            answer(process, message)
            first.await()
            child.close()
            assertThrows(kotlinx.coroutines.CancellationException::class.java) { firstContext.checkCurrent() }
            firstContext.checkProcess()
            assertFalse(firstContext.sharesInvocation(sibling.runtimeContext()))
            val second = async { invoke(runtime, capture, sibling.runtimeContext()) }
            answer(process, process.message())
            assertEquals(JsonPrimitive("done"), second.await())
            sibling.close()
            assertEquals(1, factory.launches.size)
            page.close()
            assertThrows(kotlinx.coroutines.CancellationException::class.java) { firstContext.checkProcess() }
            withTimeout(5_000) { runtime.awaitClosed() }
            assertFalse(process.isAlive)
        } finally { page.close(); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun idleProcessIsNotReusedAcrossExecutionSourcesWithSharedAuthority() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val original = context()
        try {
            val first = async { invoke(runtime, capture, original) }
            val process = withTimeout(5_000) { factory.started.receive() }
            answer(process, process.message())
            first.await()
            val changed = original.withExecutionSource(Any(), requireNotNull(original.runtimeOwner), null, null)
            val second = async { invoke(runtime, capture, changed) }
            val replacement = withTimeout(5_000) { factory.started.receive() }
            assertFalse(process.isAlive)
            answer(replacement, replacement.message())
            assertEquals(JsonPrimitive("done"), second.await())
            assertEquals(2, factory.launches.size)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun resolvedContainerChangeCannotUseTheResidentAsAnImplicitChrootCapture() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val changing = object : PluginRuntimeProcessFactory by factory {
            var selected = ContainerProfile.BUILTIN_ALPINE
            override suspend fun captureProfile() = selected
        }
        val runtime = PluginRuntimeManager(plugins, changing)
        val source = context()
        try {
            val first = async { invoke(runtime, capture, source) }
            val process = withTimeout(5_000) { factory.started.receive() }
            answer(process, process.message())
            first.await()
            changing.selected = changing.selected.copy(id = "other")
            val second = async { invoke(runtime, capture, source) }
            val replacement = withTimeout(5_000) { factory.started.receive() }
            assertFalse(process.isAlive)
            answer(replacement, replacement.message())
            second.await()
            changing.selected = changing.selected.copy(localRuntime = com.aicode.feature.agent.domain.container.LocalContainerRuntime.CHROOT)
            assertEquals("PLUGIN_CONTEXT_REQUIRED", failure { invoke(runtime, capture, source) }.code)
            assertTrue(replacement.messages.tryReceive().isFailure)
            assertEquals(2, factory.launches.size)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun nonresidentHandoffWaitsForCleanupAndRechecksTheSource() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins, resident = false)
        for (outcome in listOf("verified", "unknown", "stale")) {
            val gate = CompletableDeferred<Unit>()
            val started = kotlinx.coroutines.channels.Channel<PluginCleanupProcess>(2)
            val factory = object : PluginRuntimeProcessFactory {
                override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
                override fun containerPath(file: File) = file.absolutePath
                override suspend fun start(launch: PluginLocalLaunch) = PluginCleanupProcess(
                    result = if (outcome == "unknown") LocalRuntimeCleanup.UNKNOWN else LocalRuntimeCleanup.VERIFIED,
                    cleanupGate = gate).also { started.send(it) }
            }
            val runtime = PluginRuntimeManager(plugins, factory)
            val secondChecked = CompletableDeferred<Unit>()
            val current = AtomicBoolean(true)
            val secondStarted = AtomicBoolean(false)
            val source = context {
                if (secondStarted.get()) secondChecked.complete(Unit)
                if (!current.get()) throw PluginProcessException("STALE", "source changed")
            }
            try {
                val first = async { invoke(runtime, capture, source) }
                val process = withTimeout(5_000) { started.receive() }
                answer(process.delegate as PluginFakeProcess, process.delegate.message())
                first.await()
                process.stopped.await()
                secondStarted.set(true)
                val next = async { runCatching { invoke(runtime, capture, source) } }
                secondChecked.await()
                assertNull(kotlinx.coroutines.withTimeoutOrNull(100) { next.await() })
                assertTrue(started.tryReceive().isFailure)
                if (outcome == "stale") current.set(false)
                gate.complete(Unit)
                if (outcome == "verified") {
                    val replacement = withTimeout(5_000) { started.receive() }
                    answer(replacement.delegate as PluginFakeProcess, replacement.delegate.message())
                    assertEquals(JsonPrimitive("done"), next.await().getOrThrow())
                } else {
                    val error = next.await().exceptionOrNull() as PluginProcessException
                    assertEquals(if (outcome == "unknown") "PLUGIN_CLEANUP_UNKNOWN" else "STALE", error.code)
                    assertTrue(started.tryReceive().isFailure)
                }
            } finally { gate.complete(Unit); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
        }
    }

    @Test(timeout = 20_000) fun residentRetainsOnlyTheTimedOutRequestIdAndNeverRestartsForTheNextOutboundCall() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val context = context()
        try {
            val slow = async { failure {
                runtime.invoke(capture, requireNotNull(capture.content.runtime), "run", empty, context, { _, _ -> empty }, timeoutMs = 1_000)
            } }
            val process = withTimeout(5_000) { factory.started.receive() }
            val first = process.message()
            val queued = async { invoke(runtime, capture, context) }
            val timeout = slow.await()
            assertTrue(timeout is IsolatedPluginTimeout)
            assertEquals("PLUGIN_TIMEOUT", timeout.code)
            val second = process.message()
            assertNotEquals(first["id"], second["id"])
            process.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", first.getValue("id")); put("result", "late")
            })
            answer(process, second)
            assertEquals(JsonPrimitive("done"), queued.await())
            assertEquals(1, factory.launches.size)
            assertTrue(process.isAlive)
            assertTrue(runtime.closePluginAndAwait(capture.id))
            assertFalse(process.isAlive)
            assertTrue(process.stdinClosed.get() && process.outputClosed.get() && process.errorClosed.get())
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun nonresidentDeadlineAndResidentRemoteTimeoutCodeBothRetireTheProcess() = runBlocking<Unit> {
        val plugins = plugins()
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            for (resident in listOf(false, true)) {
                val capture = active(plugins, if (resident) "sample.resident" else "sample.once", resident)
                val slow = async { failure {
                    runtime.invoke(capture, requireNotNull(capture.content.runtime), "run", empty, context(), { _, _ -> empty }, timeoutMs = 1_000)
                } }
                val process = withTimeout(5_000) { factory.started.receive() }
                val first = process.message()
                if (resident) process.send(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", first.getValue("id"))
                    put("error", buildJsonObject { put("code", "PLUGIN_TIMEOUT") })
                })
                val failure = slow.await()
                assertEquals("PLUGIN_TIMEOUT", failure.code)
                assertFalse(failure is IsolatedPluginTimeout)
                withTimeout(5_000) { runtime.awaitClosed() }
                assertFalse(process.isAlive)
                assertTrue(process.stdinClosed.get() && process.outputClosed.get() && process.errorClosed.get())
            }
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun newAuthoritySameWorkspaceAndSessionRestartsResident() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val first = async { invoke(runtime, capture, context("same")) }
            val old = withTimeout(5_000) { factory.started.receive() }
            answer(old, old.message())
            first.await()
            val second = async { invoke(runtime, capture, context("same")) }
            val current = withTimeout(5_000) { factory.started.receive() }
            assertNotSame(old, current)
            assertFalse(old.isAlive)
            answer(current, current.message())
            second.await()
            assertEquals(2, factory.launches.size)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun sessionSwitchCannotDeliverOldReverseRequestIntoNewSession() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        var oldCallbacks = 0
        var newCallbacks = 0
        try {
            val first = async { invoke(runtime, capture, context("old"), host = { _, _ -> oldCallbacks++; JsonPrimitive("old") }) }
            val old = withTimeout(5_000) { factory.started.receive() }
            answer(old, old.message())
            first.await()
            val second = async { invoke(runtime, capture, context("new"), host = { _, _ -> newCallbacks++; JsonPrimitive("new") }) }
            val current = withTimeout(5_000) { factory.started.receive() }
            assertFalse(old.isAlive)
            val request = current.message()
            current.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", "host"); put("method", "fs.readText"); put("params", empty)
            })
            assertEquals(JsonPrimitive("new"), current.message()["result"])
            answer(current, request)
            second.await()
            assertEquals(0, oldCallbacks)
            assertEquals(1, newCallbacks)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun disableSnapshotClosesResidentAndOldCaptureCannotInvoke() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val call = async { invoke(runtime, capture) }
            val process = withTimeout(5_000) { factory.started.receive() }
            answer(process, process.message())
            call.await()
            plugins.disable(capture.id)
            withTimeout(5_000) { runtime.awaitClosed() }
            assertFalse(process.isAlive)
            assertTrue(runCatching { invoke(runtime, capture) }.isFailure)
            assertEquals(1, factory.processes.size)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun identicalSameVersionReplacementNeverUsesOldResident() = runBlocking<Unit> {
        val plugins = plugins()
        val oldCapture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val first = async { invoke(runtime, oldCapture) }
            val old = withTimeout(5_000) { factory.started.receive() }
            answer(old, old.message())
            first.await()
            val newCapture = active(plugins)
            assertNotEquals(oldCapture.installRevision, newCapture.installRevision)
            withTimeout(5_000) { runtime.awaitClosed() }
            val second = async { invoke(runtime, newCapture) }
            val current = withTimeout(5_000) { factory.started.receive() }
            assertFalse(old.isAlive)
            answer(current, current.message())
            second.await()
            assertEquals(2, factory.processes.size)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun revokeDuringLateFactoryStartDisposesReturnedProcessBeforeReleasingSlot() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        factory.beforeStart = { entered.complete(Unit); check(release.await(5, TimeUnit.SECONDS)) }
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val call = async { runCatching { invoke(runtime, capture) } }
            withTimeout(5_000) { entered.await() }
            plugins.disable(capture.id)
            release.countDown()
            assertTrue(call.await().isFailure)
            withTimeout(5_000) { runtime.awaitClosed() }
            assertEquals(1, factory.processes.size)
            assertFalse(factory.processes.single().isAlive)
        } finally { release.countDown(); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun globalProcessSlotsAreBoundedUntilResourcesActuallyClose() = runBlocking<Unit> {
        val plugins = plugins()
        val captures = (1..5).map { active(plugins, "sample.plugin$it") }
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            for (capture in captures.take(4)) {
                val call = async { invoke(runtime, capture) }
                val process = withTimeout(5_000) { factory.started.receive() }
                answer(process, process.message())
                call.await()
            }
            assertEquals("PLUGIN_BUSY", failure { invoke(runtime, captures.last()) }.code)
            assertEquals(4, factory.processes.size)
            runtime.closePlugin(captures.first().id)
            assertTrue(factory.processes.first().waitFor(5, TimeUnit.SECONDS))
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun runtimeMismatchAndChangedBundleFailBeforeProcessFactoryRuns() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val altered = requireNotNull(capture.content.runtime).copy(command = listOf("sh", "other.js"))
            assertEquals("PLUGIN_CAPTURE_MISMATCH", failure {
                runtime.invoke(capture, altered, "run", empty, context(), { _, _ -> empty })
            }.code)
            File(capture.installDir, "main.js").writeText("tampered")
            assertTrue(runCatching { invoke(runtime, capture) }.isFailure)
            assertTrue(factory.processes.isEmpty())
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun staleWorkspaceContextClosesResidentWithoutWaitingForNextRpc() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val current = AtomicBoolean(true)
        val context = context(check = { if (!current.get()) throw PluginProcessException("STALE", "source changed") })
        try {
            val call = async { invoke(runtime, capture, context) }
            val process = withTimeout(5_000) { factory.started.receive() }
            answer(process, process.message())
            call.await()
            current.set(false)
            withTimeout(5_000) { runtime.awaitClosed() }
            assertFalse(process.isAlive)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }
    @Test(timeout = 20_000) fun anUnknownCleanupRemainsUnknownAfterANewProcessIsVerified() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val started = kotlinx.coroutines.channels.Channel<PluginCleanupProcess>(4)
        var launches = 0
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override suspend fun start(launch: PluginLocalLaunch): Process = PluginCleanupProcess(result =
                if (launches++ == 0) com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN
                else com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.VERIFIED).also { started.send(it) }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val first = async { invoke(runtime, capture) }
            val old = withTimeout(5_000) { started.receive() }
            answer(old.delegate as PluginFakeProcess, old.delegate.message())
            first.await()
            assertFalse(runtime.closePluginAndAwait(capture.id))
            val second = async { invoke(runtime, capture) }
            val replacement = withTimeout(5_000) { started.receive() }
            answer(replacement.delegate as PluginFakeProcess, replacement.delegate.message())
            second.await()
            assertNotSame(old, replacement)
            assertFalse(runtime.closePluginAndAwait(capture.id))
            assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.VERIFIED, replacement.cleanupState.value)
            assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN, old.cleanupState.value)
            assertEquals(2, launches)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun oneUnknownResourceDoesNotBlockAnotherHealthyPluginWithinTheProcessLimit() = runBlocking<Unit> {
        val plugins = plugins()
        val stale = active(plugins, "fixture.old")
        val healthy = active(plugins, "fixture.healthy")
        val started = kotlinx.coroutines.channels.Channel<PluginCleanupProcess>(4)
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override suspend fun start(launch: PluginLocalLaunch): Process = PluginCleanupProcess(result =
                if (launch.environment["AICODE_PLUGIN_ID"] == stale.id) com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN
                else com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.VERIFIED).also { started.send(it) }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        try {
            val first = async { invoke(runtime, stale) }
            val old = withTimeout(5_000) { started.receive() }
            answer(old.delegate as PluginFakeProcess, old.delegate.message())
            first.await()
            assertFalse(runtime.closePluginAndAwait(stale.id))
            val second = async { invoke(runtime, healthy) }
            val current = withTimeout(5_000) { started.receive() }
            answer(current.delegate as PluginFakeProcess, current.delegate.message())
            assertEquals(JsonPrimitive("done"), second.await())
            assertTrue(runtime.closePluginAndAwait(healthy.id))
            assertFalse(runtime.closePluginAndAwait(stale.id))
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test fun launcherQuotesOnlyFixedScriptAndForwardsUserValuesAsArgv() {
        val launch = PluginLocalLaunch(ContainerProfile.BUILTIN_ALPINE, "/tmp/with spaces;$(no)",
            listOf("node", "entry.js", "\"; rm injected"), emptyMap())
        val args = launch.launcherArguments()
        assertFalse(args[1].contains("injected"))
        assertFalse(args[1].contains("with spaces"))
        assertEquals("/tmp/with spaces;$(no)", args[3])
        assertEquals(listOf("node", "entry.js", "\"; rm injected"), args.drop(4))
    }
    @Test fun guardedContextPreservesOnlyHostObjectIdentityNotStringEquality() {
        val first = context()
        val guarded = first.guarded {}
        val identicalStrings = context()
        assertSame(first.authorityIdentity, guarded.authorityIdentity)
        assertNotSame(first.authorityIdentity, identicalStrings.authorityIdentity)
        assertEquals(first.sessionId, identicalStrings.sessionId)
        assertEquals(first.invocationId, identicalStrings.invocationId)
    }
}
