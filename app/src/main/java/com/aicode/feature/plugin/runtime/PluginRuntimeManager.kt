package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Singleton
class PluginRuntimeManager internal constructor(
    private val pluginManager: PluginManager,
    private val processFactory: PluginRuntimeProcessFactory,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) : AutoCloseable {
    @Inject constructor(
        pluginManager: PluginManager,
        installer: ContainerInstaller,
        engine: LinuxContainerEngine,
        containerSettingsRepository: ContainerSettingsRepository,
        runtimeCommands: LocalRuntimeCommands,
        executionBackends: ExecutionBackendRegistry
    ) : this(pluginManager, LocalPluginProcessFactory(installer, engine, containerSettingsRepository, runtimeCommands, executionBackends))

    private data class Identity(val id: String, val revision: String, val hash: String, val epoch: Long)
    private class Lane(val mutex: Mutex = Mutex(), var users: Int = 0)
    private class Entry(
        val identity: Identity,
        val profile: ContainerProfile,
        val resident: Boolean,
        val checkCurrent: () -> Unit,
        var lastUsed: Long,
        var resource: PluginOwnedProcess? = null,
        var closing: Boolean = false,
        var busy: Int = 0,
        var invocationContext: PluginRuntimeContext? = null
    ) {
        var idle = CompletableDeferred<Unit>().apply { complete(Unit) }
        val released = CompletableDeferred<LocalRuntimeCleanup>()
    }

    private class InvocationLease(val entry: Entry, val context: PluginRuntimeContext, val verify: () -> Unit)

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val invocations = PluginRequestBudget(PLUGIN_MAX_INVOCATIONS)
    private val hostRequests = PluginRequestBudget(PLUGIN_MAX_HOST_REQUESTS)
    private val lanes = mutableMapOf<String, Lane>()
    private val entries = mutableSetOf<Entry>()
    private val uncertain = mutableSetOf<Entry>()
    private val hasEntries = MutableStateFlow(false)
    private var closed = false
    private val quiescenceRegistration = pluginManager.registerRuntimeQuiescence { closePluginAndAwait(it) }
    private val revocationRegistration = pluginManager.registerRevocationListener { closePlugin(it) }

    init {
        scope.launch {
            pluginManager.snapshot.collect {
                val captured = synchronized(lock) { entries.toList() }
                captured.filter { runCatching { it.checkCurrent() }.isFailure }.forEach { retire(it) }
            }
        }
        scope.launch {
            hasEntries.collectLatest { active ->
                if (!active) return@collectLatest
                while (isActive) {
                    delay(1_000)
                    val owned = synchronized(lock) { entries.filterNot { it.closing } }
                    owned.forEach { entry ->
                        val stale = runCatching { entry.checkCurrent() }.isFailure
                        val idle = synchronized(lock) { entry.busy == 0 && !entry.resident && clock() - entry.lastUsed >= 10 * 60_000 }
                        if (stale || idle) retire(entry)
                    }
                }
            }
        }
    }

    suspend fun invoke(
        capture: PluginCapture,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        method: String = "tool.invoke",
        timeoutMs: Long = 120_000L
    ): JsonElement = withContext(dispatcher) {
        withInvocationRuntime(capture, runtime, handler, context, method, timeoutMs) { transport, checked ->
            transport.request(method, invocationParams(handler, args), checked, hostRequest, timeoutMs)
        }
    }

    suspend fun invokeBinary(
        capture: PluginCapture,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        method: String = "backend.invoke",
        timeoutMs: Long = 120_000L,
        payload: ByteArray = ByteArray(0)
    ): BinaryResult = withContext(dispatcher) {
        withInvocationRuntime(capture, runtime, handler, context, method, timeoutMs) { transport, checked ->
            transport.requestBinary(method, invocationParams(handler, args), checked, hostRequest, timeoutMs, payload)
        }
    }

    fun invokeStream(
        capture: PluginCapture,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        method: String = "backend.invoke",
        timeoutMs: Long = 120_000L,
        payload: ByteArray = ByteArray(0)
    ): Flow<BinaryStreamChunk> = flow {
        withInvocationRuntime(capture, runtime, handler, context, method, timeoutMs) { transport, checked ->
            transport.requestStream(method, invocationParams(handler, args), checked, hostRequest, timeoutMs, payload).collect { emit(it) }
        }
    }

    suspend fun uploadBinary(
        capture: PluginCapture,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        method: String = "backend.invoke",
        timeoutMs: Long = 120_000L,
        payload: Flow<ByteArray>
    ): BinaryResult = withContext(dispatcher) {
        withInvocationRuntime(capture, runtime, handler, context, method, timeoutMs) { transport, checked ->
            transport.uploadBinary(method, invocationParams(handler, args), checked, hostRequest, timeoutMs, payload)
        }
    }

    private fun invocationParams(handler: String, args: JsonObject) = buildJsonObject {
        put("handler", handler); put("args", args)
    }

    private suspend fun <T> withInvocationRuntime(
        capture: PluginCapture,
        runtime: PluginRuntime,
        handler: String,
        context: PluginRuntimeContext,
        method: String,
        timeoutMs: Long,
        block: suspend (PluginProcessTransport, PluginRuntimeContext) -> T
    ): T {
        if (method !in setOf("tool.invoke", "ui.invoke", "hook.invoke", "backend.invoke", "workflow.invoke", "sessions.invoke") || capture.cleanup && method != "hook.invoke" || handler.isBlank() || handler.length > 256 || timeoutMs !in 1..120_000L) {
            throw PluginProcessException("PLUGIN_ARGUMENT_INVALID", "Plugin invocation arguments are invalid")
        }
        return withLane(capture.id, prepare = {
            capture.checkCurrent()
            if (!declaresHandler(capture, method, handler)) {
                throw PluginProcessException("PLUGIN_HANDLER_UNDECLARED", "Plugin handler is not declared for this invocation method")
            }
            context.checkCurrent()
            if (context.runtimeOwner?.kind != com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN ||
                context.sourceIdentity == null) {
                throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "A plugin execution source owner is required")
            }
            if (runtime != capture.content.runtime || runtime.pluginId != capture.id || runtime.installDir != capture.installDir) {
                throw PluginProcessException("PLUGIN_CAPTURE_MISMATCH", "Plugin runtime does not belong to the capture")
            }
            if (!pluginManager.areDependenciesPrepared(capture)) {
                throw PluginProcessException("PLUGIN_DEPENDENCIES_REQUIRED", "Confirm dependency preparation in native plugin settings before invoking")
            }
            val profile = context.runtimeProfile ?: processFactory.captureProfile()
            if (profile.isChroot && ((context.nativeLaunchRoot ?: context.workspacePath).isBlank() || context.localRuntimeCapture == null)) {
                throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "A captured plugin workspace runtime authorization is required")
            }
            val target = if (runtime.dependencies != null) processFactory.captureDependencyTarget(profile, context.localRuntimeCapture) else null
            target?.checkCurrent?.invoke()
            val dependencyDir = if (runtime.dependencies != null) pluginManager.dependencyDirectory(capture) else null
            val bindingHash = if (runtime.dependencies != null) pluginManager.dependencyBindingHash(capture) else null
            val store = if (runtime.dependencies != null) PluginDependencyStore(pluginManager.dependencyCacheDirectory(capture)) else null
            fun verifyDependencies(): PluginDependencyStore.Selection? {
                target?.checkCurrent?.invoke()
                if (runtime.dependencies == null) return null
                if (pluginManager.dependencyBindingHash(capture) != bindingHash) {
                    throw PluginProcessException("PLUGIN_DEPENDENCY_CHANGED", "The selected dependency generation changed")
                }
                return requireNotNull(store).verify(capture, requireNotNull(dependencyDir), requireNotNull(target).fingerprint)
            }
            val selection = verifyDependencies()
            val executionDirectory = selection?.image ?: runtime.installDir
            val identity = identity(capture)
            fun acquireLocked(candidate: Entry): Boolean {
                val transport = candidate.resource as? PluginProcessTransport ?: return false
                if (candidate.closing || !transport.tryKeepAlive()) return false
                if (candidate.busy == 0) candidate.idle = CompletableDeferred()
                candidate.busy++
                candidate.invocationContext = context
                candidate.lastUsed = clock()
                return true
            }
            val previous = synchronized(lock) { entries.firstOrNull { it.identity.id == capture.id } }
            var entry = previous
            if (previous != null) {
                val replace = synchronized(lock) {
                    val transport = previous.resource as? PluginProcessTransport
                    val prior = previous.invocationContext
                    val sameRuntime = previous.identity == identity && previous.profile == profile
                    if ((previous.busy > 0 || transport?.hasLiveCallbacks == true) &&
                        (!sameRuntime || prior?.sharesInvocation(context) != true)) {
                        throw PluginProcessException("PLUGIN_BUSY", "Plugin process is serving another captured invocation")
                    }
                    !sameRuntime || prior?.sharesProcess(context) != true || !acquireLocked(previous)
                }
                if (replace) {
                    retire(previous)
                    when (withTimeoutOrNull(2_000) { previous.released.await() }) {
                        LocalRuntimeCleanup.VERIFIED -> Unit
                        null -> throw PluginProcessException("PLUGIN_BUSY", "Previous plugin resources are still closing")
                        else -> throw PluginProcessException("PLUGIN_CLEANUP_UNKNOWN", "Previous plugin cleanup could not be verified")
                    }
                    capture.checkCurrent()
                    context.checkCurrent()
                    verifyDependencies()
                    entry = null
                }
            }
            if (entry == null) {
                capture.checkCurrent()
                context.checkCurrent()
                val data = pluginManager.dataDirectory(capture.id)
                if (!data.isDirectory && !data.mkdirs()) throw PluginProcessException("PLUGIN_DATA_UNAVAILABLE", "Plugin private data is unavailable")
                val environment = buildMap {
                    put("AICODE_PLUGIN_ID", capture.id)
                    put("AICODE_PLUGIN_VERSION", capture.manifest.version.toString())
                    put("AICODE_DATA_DIR", processFactory.containerPath(data))
                    put("AICODE_WORKSPACE", context.workspacePath)
                    runtime.dependencies?.let {
                        if (it.tool == "pip") put("PYTHONPATH", processFactory.containerPath(requireNotNull(selection).python))
                    }
                }
                val launch = PluginLocalLaunch(profile, processFactory.containerPath(executionDirectory), runtime.command.toList(), environment,
                    context.runtimeOwner, context.localRuntimeCapture) {
                    capture.checkCurrent()
                    context.checkCurrent()
                    verifyDependencies()
                    context.checkCurrent()
                }
                val created = reserve(identity, profile, runtime.resident) {
                    capture.checkActive()
                    context.checkProcess()
                    target?.checkCurrent?.invoke()
                }
                var ipc: PluginIpcConfig? = null
                try {
                    ipc = processFactory.createIpcConfig()
                    val configuredLaunch = ipc?.let { config -> launch.copy(environment = launch.environment + mapOf(
                        "AICODE_IPC_SOCKET" to config.containerSocketPath, "AICODE_IPC_TOKEN" to config.token)) } ?: launch
                    val transport = PluginProcessTransport(
                        processFactory = { processFactory.start(configuredLaunch) },
                        checkStart = {
                            context.checkProcess()
                            capture.checkCurrent()
                            verifyDependencies()
                            context.checkProcess()
                        },
                        verifyLauncher = processFactory::verifyLauncher,
                        hostBudget = hostRequests,
                        dispatcher = dispatcher,
                        ipcConfig = ipc,
                        resident = created.resident,
                        onCleanup = { release(created, it) }
                    )
                    attach(created, transport)
                } catch (error: Exception) {
                    val cleanup = if (ipc?.let { runCatching { it.cleanup() }.getOrDefault(false) } != false)
                        LocalRuntimeCleanup.VERIFIED else LocalRuntimeCleanup.UNKNOWN
                    releaseUnstarted(created, cleanup)
                    throw error
                }
                if (!synchronized(lock) { acquireLocked(created) }) {
                    throw PluginProcessException("PLUGIN_CLOSED", "Plugin process closed during startup")
                }
                entry = created
            }
            val owned = requireNotNull(entry)
            val checked = context.guarded {
                capture.checkActive()
                context.checkCurrent()
            }
            InvocationLease(owned, checked) {
                capture.checkCurrent()
                verifyDependencies()
                context.checkCurrent()
            }
        }) { lease ->
            val owned = lease.entry
            val transport = owned.resource as PluginProcessTransport
            var verified = false
            var notSent = false
            try {
                block(transport, lease.context).also {
                    lease.verify()
                    verified = true
                }
            } catch (proof: PluginRequestNotSentException) {
                notSent = true
                throw proof
            } catch (isolated: IsolatedPluginTimeout) {
                if (!owned.resident || transport.isClosed) retire(owned)
                throw isolated
            } catch (cancelled: CancellationException) {
                if (owned.resident || transport.isClosed || runCatching { lease.verify() }.isFailure) retire(owned)
                throw cancelled
            } catch (error: Exception) {
                retire(owned)
                throw error
            } finally {
                if (!verified && runCatching { lease.verify() }.isFailure) retire(owned)
                synchronized(lock) {
                    check(--owned.busy >= 0)
                    owned.lastUsed = clock()
                    if (!owned.resident && !notSent && owned.busy == 0) transport.closeWhenQuiescent()
                    if (owned.busy == 0) owned.idle.complete(Unit)
                }
            }
        }
    }

    private fun declaresHandler(capture: PluginCapture, method: String, handler: String): Boolean {
        if (capture.cleanup) return method == "hook.invoke" && capture.manifest.hooks.any {
            it.handler == handler && it.mode == com.aicode.feature.plugin.domain.PluginHookModes.OBSERVE &&
                it.event in setOf(com.aicode.feature.plugin.domain.PluginHookEvents.PLUGIN_DISABLED,
                    com.aicode.feature.plugin.domain.PluginHookEvents.PLUGIN_UNINSTALLED)
        }
        return when (method) {
            "backend.invoke" -> capture.manifest.executionBackends.any { ref -> ref.handlers.let {
                handler in listOfNotNull(it.fs, it.exec, it.execStream, it.execHealth, it.terminal,
                    it.workspaceList, it.workspaceCreate, it.workspaceDelete, it.workspaceSelect)
            } }
            "workflow.invoke" -> capture.manifest.workflows.any { ref -> ref.handlers.let {
                handler in listOfNotNull(it.startTurn, it.cancelTurn, it.compact, it.generateTitle)
            } }
            "sessions.invoke" -> capture.manifest.sessions.any { ref -> ref.handlers.let {
                handler in listOfNotNull(it.readMessages, it.refresh, it.createSession, it.deleteSession, it.renameSession, it.pinSession)
            } }
            else -> true
        }
    }

    internal suspend fun captureLocalProfile(): ContainerProfile = withContext(dispatcher) {
        val profile = processFactory.captureProfile()
        if (profile.mode != ExecutionMode.LOCAL_PROOT) {
            throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "Dependency preparation requires a local container")
        }
        profile.copy(
            extraBindings = java.util.Collections.unmodifiableList(ArrayList(profile.extraBindings)),
            extraArgs = java.util.Collections.unmodifiableList(ArrayList(profile.extraArgs)),
            env = java.util.Collections.unmodifiableMap(LinkedHashMap(profile.env))
        )
    }

    internal suspend fun captureDependencyTarget(source: PluginDependencySource? = null): PluginDependencyTarget = withContext(dispatcher) {
        val launch = source?.launch
        source?.snapshot?.checkCurrent()
        launch?.checkCurrent()
        val target = processFactory.captureDependencyTarget(source?.snapshot?.profile, launch?.localRuntimeCapture)
        if (target.profile.mode != ExecutionMode.LOCAL_PROOT) {
            throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "Dependency preparation requires a local container")
        }
        if (source != null && target.profile != source.snapshot.profile) {
            throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "Local container changed; confirm dependency preparation again")
        }
        if (target.profile.isChroot && launch?.localRuntimeCapture == null) {
            throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "A captured plugin workspace runtime authorization is required")
        }
        target.checkCurrent()
        source?.snapshot?.checkCurrent()
        if (launch == null) target else PluginDependencyTarget(target.profile, target.rootIdentity, source) {
            launch.checkCurrent()
            target.checkCurrent()
        }
    }

    internal inner class DependencyPreparationScope internal constructor(
        private val capture: PluginCapture,
        private val target: PluginDependencyTarget
    ) {
        var cleanupVerified: Boolean = true
            private set

        fun checkCurrent() {
            synchronized(lock) { if (closed) throw PluginProcessException("PLUGIN_CLOSED", "Plugin runtime is closed") }
            capture.checkCurrent()
            target.checkCurrent()
            capture.checkActive()
            synchronized(lock) { if (closed) throw PluginProcessException("PLUGIN_CLOSED", "Plugin runtime is closed") }
        }

        fun containerPath(file: File): String = processFactory.containerPath(file)

        suspend fun run(directory: File, command: List<String>, tool: String): Int {
            checkCurrent()
            val source = target.source?.launch
            val launch = PluginLocalLaunch(target.profile, containerPath(directory), command.toList(), emptyMap(),
                runtimeOwner = source?.runtimeOwner, localRuntimeCapture = source?.localRuntimeCapture,
                dependencyTool = tool, checkSource = ::checkCurrent)
            val owned = reserve(identity(capture), target.profile, false, ::checkCurrent)
            var process: PluginPreparationProcess? = null
            cleanupVerified = false
            try {
                val created = PluginPreparationProcess(
                    start = { checkCurrent(); processFactory.start(launch) },
                    checkCurrent = ::checkCurrent,
                    dispatcher = dispatcher,
                    onClosed = {},
                    verifyLauncher = processFactory::verifyLauncher,
                    onCleanup = { release(owned, it) }
                )
                process = created
                attach(owned, created)
                return created.run().also { checkCurrent() }
            } finally {
                retire(owned)
                releaseUnstarted(owned)
                val created = process
                cleanupVerified = created == null || created.cleanupVerified
            }
        }
    }

    internal suspend fun <T> withDependencyPreparation(
        capture: PluginCapture,
        target: PluginDependencyTarget,
        block: suspend DependencyPreparationScope.() -> T
    ): T = withContext(dispatcher) {
        val preparation = DependencyPreparationScope(capture, target)
        withLane(capture.id, checkCurrent = preparation::checkCurrent) {
            preparation.checkCurrent()
            val currentTarget = captureDependencyTarget(target.source)
            if (currentTarget.profile != target.profile || currentTarget.fingerprint != target.fingerprint) {
                throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "Local container changed; confirm dependency preparation again")
            }
            preparation.checkCurrent()
            val previous = synchronized(lock) { entries.filter { it.identity.id == capture.id } }
            if (synchronized(lock) { previous.any { (it.resource as? PluginProcessTransport)?.hasLiveCallbacks == true } }) {
                throw PluginProcessException("PLUGIN_BUSY", "Plugin process is serving a host callback")
            }
            previous.forEach { retire(it) }
            withTimeoutOrNull(2_000) { previous.forEach { it.released.await() } }
            if (synchronized(lock) { uncertain.any { it.identity.id == capture.id } }) {
                throw PluginProcessException("PLUGIN_CLEANUP_UNKNOWN", "Previous plugin cleanup could not be verified")
            }
            if (synchronized(lock) { entries.any { it.identity.id == capture.id } }) {
                throw PluginProcessException("PLUGIN_BUSY", "Previous plugin resources are still closing")
            }
            preparation.checkCurrent()
            preparation.block()
        }
    }

    private suspend fun <T> withLane(id: String, checkCurrent: () -> Unit, block: suspend () -> T): T =
        withLane(id, block, checkCurrent) { it }

    private suspend fun <T, R> withLane(
        id: String,
        prepare: suspend () -> T,
        waitForInvocations: (() -> Unit)? = null,
        execute: suspend (T) -> R
    ): R {
        if (!invocations.acquire()) throw PluginProcessException("PLUGIN_BUSY", "Plugin invocation limit reached")
        val lane = synchronized(lock) { lanes.getOrPut(id) { Lane() }.also { it.users++ } }
        try {
            suspend fun prepareWhenIdle(): T {
                while (true) {
                    val waiting = lane.mutex.withLock {
                        synchronized(lock) { if (closed) throw PluginProcessException("PLUGIN_CLOSED", "Plugin runtime is closed") }
                        waitForInvocations?.invoke()
                        val pending = if (waitForInvocations == null) emptyList() else synchronized(lock) {
                            entries.filter { it.identity.id == id && it.busy > 0 }.map { it.idle }
                        }
                        if (pending.isEmpty()) return prepare()
                        pending
                    }
                    waiting.forEach { it.await() }
                }
            }
            return execute(prepareWhenIdle())
        } finally {
            synchronized(lock) {
                lane.users--
                if (lane.users == 0 && lanes[id] === lane) lanes.remove(id)
            }
            invocations.release()
            if (synchronized(lock) { closed && entries.isEmpty() && uncertain.isEmpty() && lanes.isEmpty() }) unregister()
        }
    }

    private fun identity(capture: PluginCapture) = Identity(capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch)

    private fun reserve(identity: Identity, profile: ContainerProfile, resident: Boolean, checkCurrent: () -> Unit): Entry = synchronized(lock) {
        if (closed) throw PluginProcessException("PLUGIN_CLOSED", "Plugin runtime is closed")
        checkCurrent()
        if (entries.any { it.identity.id == identity.id }) {
            throw PluginProcessException("PLUGIN_BUSY", "Previous plugin resources are still closing")
        }
        if (entries.size + uncertain.size >= PLUGIN_MAX_PROCESSES) throw PluginProcessException("PLUGIN_BUSY", "Local plugin process limit reached")
        Entry(identity, profile, resident, checkCurrent, clock()).also {
            entries.add(it)
            hasEntries.value = true
        }
    }

    private fun attach(entry: Entry, resource: PluginOwnedProcess) {
        val shouldClose = synchronized(lock) {
            entry.resource = resource
            entry.closing || closed
        }
        if (shouldClose) resource.close()
    }

    private fun retire(entry: Entry) {
        val resource = synchronized(lock) {
            entry.closing = true
            entry.resource
        }
        resource?.close()
    }

    private fun release(entry: Entry, cleanup: LocalRuntimeCleanup = LocalRuntimeCleanup.VERIFIED) = synchronized(lock) {
        entries.remove(entry)
        if (cleanup == LocalRuntimeCleanup.UNKNOWN) uncertain.add(entry)
        hasEntries.value = entries.isNotEmpty()
        entry.released.complete(cleanup)
        if (closed && entries.isEmpty() && uncertain.isEmpty() && lanes.isEmpty()) unregister()
        Unit
    }

    private fun releaseUnstarted(entry: Entry, cleanup: LocalRuntimeCleanup = LocalRuntimeCleanup.VERIFIED) {
        synchronized(lock) { if (entry.resource == null) release(entry, cleanup) }
    }

    fun closePlugin(pluginId: String) {
        synchronized(lock) { entries.filter { it.identity.id == pluginId } }.forEach { retire(it) }
    }

    internal suspend fun closePluginAndAwait(pluginId: String, timeoutMs: Long = 5_000L): Boolean {
        require(timeoutMs in 1..120_000L)
        return withTimeoutOrNull(timeoutMs) {
            val lane = synchronized(lock) { lanes.getOrPut(pluginId) { Lane() }.also { it.users++ } }
            try {
                closePlugin(pluginId)
                lane.mutex.withLock {
                    while (true) {
                        val remaining = synchronized(lock) { entries.filter { it.identity.id == pluginId } }
                        if (remaining.isEmpty()) break
                        remaining.forEach { retire(it) }
                        if (remaining.any { it.released.await() != LocalRuntimeCleanup.VERIFIED }) return@withLock false
                    }
                    synchronized(lock) { uncertain.none { it.identity.id == pluginId } }
                }
            } finally {
                synchronized(lock) {
                    lane.users--
                    if (lane.users == 0 && lanes[pluginId] === lane) lanes.remove(pluginId)
                }
            }
        } ?: false
    }

    internal fun closeCapture(capture: PluginCapture) {
        val expected = identity(capture)
        synchronized(lock) { entries.filter { it.identity == expected } }.forEach { retire(it) }
    }

    override fun close() {
        val remaining = synchronized(lock) { closed = true; entries.toList() }
        remaining.forEach { retire(it) }
        scope.cancel()
        if (synchronized(lock) { entries.isEmpty() && uncertain.isEmpty() && lanes.isEmpty() }) unregister()
    }

    private fun unregister() {
        quiescenceRegistration.close()
        revocationRegistration.close()
    }

    internal suspend fun awaitClosed() {
        synchronized(lock) { entries.toList() }.forEach { it.released.await() }
        if (synchronized(lock) { closed && entries.isEmpty() && uncertain.isEmpty() && lanes.isEmpty() }) unregister()
    }
}

internal class LocalPluginProcessFactory(
    private val installer: ContainerInstaller,
    private val engine: LinuxContainerEngine,
    private val settings: ContainerSettingsRepository,
    private val runtimeCommands: LocalRuntimeCommands,
    private val executionBackends: ExecutionBackendRegistry
) : PluginRuntimeProcessFactory {
    override suspend fun captureProfile(): ContainerProfile {
        val source = settings.captureRuntimeProfileSnapshot(executionBackends)
        val profile = source.profile
        if (profile.mode == ExecutionMode.LOCAL_PROOT && !profile.isChroot && !installer.isInstalledFor(profile)) {
            throw ContainerNotInitializedException()
        }
        if (profile.mode != ExecutionMode.LOCAL_PROOT || engine.notReadyHintFor(profile) != null) {
            throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "The selected local container is not ready")
        }
        source.checkCurrent()
        return profile
    }

    override suspend fun captureDependencyTarget(profile: ContainerProfile?, capture: LocalRuntimeCapture?): PluginDependencyTarget {
        val source = settings.captureRuntimeProfileSnapshot(executionBackends)
        val frozen = source.profile
        if (profile != null && profile != frozen) {
            throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "The selected local dependency container changed")
        }
        if (frozen.isChroot) {
            if (capture == null) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "A captured plugin workspace runtime authorization is required")
            fun checkCapture() {
                source.checkCurrent()
                capture.checkCurrent()
                if (capture.owner.kind != com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN ||
                    capture.profileId != frozen.id || capture.instance != frozen.chrootInstance ||
                    capture.configurationRevision != source.containerSnapshot.configurationRevision ||
                    capture.profile != null && capture.profile != frozen) {
                    throw PluginProcessException("PLUGIN_CAPTURE_MISMATCH", "Dependency runtime capture belongs to another container")
                }
                source.checkCurrent()
            }
            checkCapture()
            val instance = capture.instance
            return PluginDependencyTarget(frozen, "chroot:${instance.id}:${instance.device}:${instance.inode}:${instance.installGeneration}", ::checkCapture)
        }
        if (!installer.isInstalledFor(frozen)) throw ContainerNotInitializedException()
        val rawRoot = installer.rootfsDirFor(frozen)
        val rootfs = File(rawRoot.parentFile.canonicalFile, rawRoot.name)
        val marker = if (frozen.isBuiltin) ".installed" else ".installed_custom"
        val identity = PluginDependencyTarget.rootfsIdentity(rootfs, marker)
        fun checkTarget() {
            source.checkCurrent()
            if (!installer.isInstalledFor(frozen)) throw ContainerNotInitializedException()
            if (PluginDependencyTarget.rootfsIdentity(rootfs, marker) != identity) {
                throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "The local container installation changed")
            }
            source.checkCurrent()
        }
        checkTarget()
        return PluginDependencyTarget(frozen, identity, ::checkTarget)
    }

    override fun containerPath(file: File): String {
        val root = installer.aicodeDir.canonicalFile.toPath()
        val path = file.canonicalFile.toPath()
        if (!path.startsWith(root)) throw PluginProcessException("PLUGIN_PATH_INVALID", "Plugin path is outside the local configuration directory")
        val relative = root.relativize(path).toString().replace(File.separatorChar, '/')
        return "/root/.aicode" + if (relative.isEmpty()) "" else "/$relative"
    }

    override fun createIpcConfig(): PluginIpcConfig = PluginIpcConfig.create(File(installer.aicodeDir, "plugins"), containerPath = ::containerPath)

    override fun verifyLauncher(stdout: java.io.InputStream) {
        when (stdout.read()) {
            'R'.code -> Unit
            'M'.code -> throw PluginProcessException("PLUGIN_RUNTIME_MISSING", "A required command was not found in the selected local container")
            'T'.code -> throw PluginProcessException("PLUGIN_DEPENDENCY_TOOL", "The dependency tool check failed")
            else -> throw PluginProcessException("PLUGIN_START_FAILED", "The local launcher did not confirm startup")
        }
    }

    override suspend fun start(launch: PluginLocalLaunch): Process {
        launch.checkSource()
        if (launch.profile.isChroot) {
            val capture = launch.localRuntimeCapture
                ?: throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "A captured plugin workspace runtime authorization is required")
            if (capture.owner.kind != com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind.PLUGIN ||
                capture.owner != launch.runtimeOwner || capture.profileId != launch.profile.id ||
                capture.instance != launch.profile.chrootInstance || capture.profile != null && capture.profile != launch.profile) {
                throw PluginProcessException("PLUGIN_CAPTURE_MISMATCH", "Plugin runtime capture belongs to another source")
            }
            return runtimeCommands.startStdio(capture, "/bin/sh", launch.launcherArguments(), extraEnv = launch.environment)
        }
        var acquired: Process? = null
        try {
            val installed = installer.withInstalledRootfs(launch.profile, launch.checkSource) {
                launch.checkSource()
                acquired = engine.startStdioProcess(
                    program = "/bin/sh",
                    programArgs = launch.launcherArguments(),
                    projectPath = null,
                    extraEnv = launch.environment,
                    profile = launch.profile
                )
            }
            if (!installed) {
                launch.checkSource()
                throw ContainerNotInitializedException()
            }
            return requireNotNull(acquired).also { acquired = null }
        } finally {
            acquired?.let { process ->
                withContext(NonCancellable) {
                    runCatching { process.destroy() }
                    runCatching { if (process.isAlive) process.destroyForcibly() }
                    runCatching { process.outputStream.close() }
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                    while (runCatching { process.isAlive }.getOrDefault(true)) {
                        runCatching { process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        if (runCatching { process.isAlive }.getOrDefault(true)) delay(250)
                    }
                }
            }
        }
    }
}
