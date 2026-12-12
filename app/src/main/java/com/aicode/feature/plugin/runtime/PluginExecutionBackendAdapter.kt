package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandEvent
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ProjectConfigLocation
import com.aicode.feature.agent.domain.container.WorkspaceDiscoveryMode
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.terminal.domain.TerminalCloseResult
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginExecutionBackendDefinition
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TerminalResourceOwner
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.terminal.domain.TerminalTabStatus
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.FileEntry
import com.aicode.feature.workspace.domain.FileReadTooLargeException
import com.aicode.feature.workspace.domain.identityCheckedRead
import com.aicode.feature.workspace.domain.readBytesBounded
import com.aicode.feature.workspace.domain.sha256Fingerprint
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class PluginExecutionBackendAdapter(
    val definition: PluginExecutionBackendDefinition,
    val capture: PluginCapture,
    private val runtime: PluginRuntimeManager,
    private val gateway: Provider<PluginHostGateway>,
    private val checkPublication: () -> Unit,
    languageTag: String = Locale.getDefault().toLanguageTag()
) : ExecutionBackend {
    override val id: String = definition.key
    override val instanceId: String = WorkspaceRef.pluginBackendId(definition.pluginId, definition.localId)
    override val displayName: String = definition.title.resolve(languageTag)
    override val capabilities = BackendCapabilities(
        definition.capabilities.filesystem, definition.capabilities.command, definition.capabilities.terminal,
        false, false, definition.capabilities.isRemoteEnvironment,
        WorkspaceDiscoveryMode.valueOf(definition.capabilities.workspaceDiscovery.uppercase(Locale.ROOT)),
        if (definition.capabilities.projectConfigLocation == "workspaceDir") ProjectConfigLocation.WORKSPACE_DIR else ProjectConfigLocation.APP_PRIVATE_DIR
    )
    override val commandEngine: CommandEngine get() = unbound()
    override val fileAccess: FileAccessProvider get() = unbound()
    override val terminalSessionProvider: TerminalSessionProvider? get() = if (capabilities.terminal) unbound() else null

    private fun unbound(): Nothing = throw PluginHostException("CONTEXT_REQUIRED", "A frozen plugin workspace is required")

    fun checkCurrent() {
        capture.checkActive()
        checkPublication()
        capture.checkActive()
    }

    fun bind(context: PluginInvocationContext): ExecutionBackend = bind(context,
        context.workspaceRef ?: throw PluginHostException("CONTEXT_REQUIRED", "A captured workspace reference is required"))

    fun bind(context: PluginInvocationContext, workspaceRef: WorkspaceRef): ExecutionBackend {
        require(workspaceRef.backendInstanceId == instanceId)
        if (workspaceRef.backendKind != WorkspaceRef.BackendKind.PLUGIN || context.capture.id != capture.id ||
            context.capture.installRevision != capture.installRevision || context.capture.contentHash != capture.contentHash ||
            context.capture.activationEpoch != capture.activationEpoch) {
            throw PluginHostException("CONTEXT_CHANGED", "Plugin workspace authority changed")
        }
        checkCurrent()
        context.checkIntegrity()
        if (context.workspaceRef != workspaceRef) throw PluginHostException("CONTEXT_CHANGED", "Workspace reference does not match the captured source")
        return Bound(context, workspaceRef)
    }

    suspend fun scan(context: PluginInvocationContext): List<Workspace> {
        val handler = definition.handlers.workspaceList ?: return emptyList()
        checkCurrent()
        context.checkIntegrity()
        if (context.capture.id != capture.id || context.capture.installRevision != capture.installRevision ||
            context.capture.contentHash != capture.contentHash || context.capture.activationEpoch != capture.activationEpoch) {
            throw PluginHostException("CONTEXT_CHANGED", "Workspace scan belongs to another plugin capture")
        }
        val response = context.whileCurrent {
            runtime.invoke(capture = capture, runtime = definition.runtime, handler = handler,
                args = buildJsonObject { put("backendId", id) }, context = context.runtimeContext(),
                hostRequest = { method, params -> gateway.get().call(context, method, params) }, method = METHOD)
        } as? JsonObject ?: invalid("Invalid workspace scan response")
        checkCurrent()
        context.checkIntegrity()
        return parseWorkspaces(response["workspaces"] ?: response["items"])
    }

    fun parseWorkspaces(raw: JsonElement?): List<Workspace> {
        val array = raw as? JsonArray ?: invalid("workspaces must be an array")
        if (array.size > MAX_WORKSPACES) invalid("Too many workspaces")
        val seen = HashSet<String>()
        return array.map { item ->
            val value = item as? JsonObject ?: invalid("Invalid workspace")
            if (value.keys.any { it !in setOf("id", "name", "path", "available", "group", "capabilities") }) invalid("Unknown workspace field")
            val localId = requiredString(value, "id", 1024)
            if (!seen.add(localId)) invalid("Duplicate workspace id")
            val caps = value["capabilities"]?.let { it as? JsonObject ?: invalid("Invalid workspace capabilities") } ?: EMPTY
            if (caps.keys.any { it !in setOf("createChild", "delete", "git") }) invalid("Unknown workspace capability")
            val ref = WorkspaceRef.plugin(definition.pluginId, definition.localId, localId)
            Workspace(requiredString(value, "name", 200), requiredString(value, "path", 8192), WorkspaceType.PLUGIN,
                boolean(value, "available", true), localId, id, instanceId, optionalString(value, "group", 200).orEmpty(),
                boolean(caps, "createChild", true), boolean(caps, "delete", true), boolean(caps, "git", true), ref)
        }
    }

    inner class Bound internal constructor(val context: PluginInvocationContext, val workspaceRef: WorkspaceRef) : ExecutionBackend {
        override val id get() = this@PluginExecutionBackendAdapter.id
        override val instanceId get() = this@PluginExecutionBackendAdapter.instanceId
        override val displayName get() = this@PluginExecutionBackendAdapter.displayName
        override val capabilities get() = this@PluginExecutionBackendAdapter.capabilities
        override val commandEngine: CommandEngine = Commands()
        override val fileAccess: FileAccessProvider = Files()
        override val terminalSessionProvider: TerminalSessionProvider? = if (capabilities.terminal) Terminals() else null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun checkCurrent() { this@PluginExecutionBackendAdapter.checkCurrent(); context.checkIntegrity() }

        private fun args(values: JsonObject): JsonObject = buildJsonObject {
            values.forEach { (key, value) -> put(key, value) }
            put("backendId", id); put("workspaceId", workspaceRef.workspaceId)
        }

        private suspend fun invoke(handler: String, values: JsonObject, payload: ByteArray = ByteArray(0), timeoutMs: Long = 120_000L, binary: Boolean = false): BinaryResult {
            checkCurrent()
            return context.whileCurrent {
                val result = if (binary) {
                    runtime.invokeBinary(capture = capture, runtime = definition.runtime, handler = handler, args = args(values),
                        context = context.runtimeContext(), hostRequest = { method, params -> gateway.get().call(context, method, params) },
                        method = METHOD, timeoutMs = timeoutMs, payload = payload)
                } else {
                    val value = runtime.invoke(capture = capture, runtime = definition.runtime, handler = handler, args = args(values),
                        context = context.runtimeContext(), hostRequest = { method, params -> gateway.get().call(context, method, params) },
                        method = METHOD, timeoutMs = timeoutMs)
                    BinaryResult(value as? JsonObject ?: invalid("Backend response must be an object"))
                }
                result.also { checkCurrent() }
            }
        }

        private fun stream(handler: String, values: JsonObject, timeoutMs: Long = 120_000L): Flow<BinaryStreamChunk> = channelFlow {
            checkCurrent()
            context.whileCurrent {
                runtime.invokeStream(capture = capture, runtime = definition.runtime, handler = handler, args = args(values),
                    context = context.runtimeContext(), hostRequest = { method, params -> gateway.get().call(context, method, params) },
                    method = METHOD, timeoutMs = timeoutMs).collect { checkCurrent(); send(it) }
            }
        }

        private suspend fun authorize(
            tool: String, values: JsonObject, operation: PluginApprovalOperation, handler: String, dispatch: String = "sync",
            payload: ByteArray? = null, additionalEndpoints: List<Pair<String, JsonObject>> = emptyList(),
            sessionTarget: JsonElement? = EMPTY
        ) {
            checkCurrent()
            val arguments = args(values)
            val primary = if (tool == "terminal") JsonObject(arguments + ("action" to values.getValue("op"))) else arguments
            val endpoints = listOf(tool to primary) + additionalEndpoints.map { (name, target) -> name to args(target) }
            val request = buildJsonObject { put("dispatch", dispatch); put("handler", handler); put("args", arguments) }
            val details = payload?.let { JsonObject(request + ("bytes" to JsonPrimitive(it.size))) } ?: request
            val sessionArguments = sessionTarget?.let { target ->
                buildJsonObject {
                    put("request", request); put("workspacePath", context.workspacePath)
                    if (target != EMPTY) put("target", target)
                    payload?.let { put("payloadFingerprint", sha256Fingerprint(it)) }
                }
            }
            gateway.get().authorizeOperations(context, endpoints, operation, details.toString(), sessionArguments)
            checkCurrent()
        }

        suspend fun createWorkspace(name: String, parentId: String? = null): Workspace {
            val handler = definition.handlers.workspaceCreate ?: unsupported()
            val values = buildJsonObject { put("name", name); parentId?.let { put("parentId", it) } }
            authorize("workspaces.create", values, PluginApprovalOperation.WRITE_FILES, handler)
            val result = meta(invoke(handler, values))
            return parseWorkspaces(JsonArray(listOf(result["workspace"] ?: result))).single()
        }

        suspend fun deleteWorkspace(): Boolean {
            val handler = definition.handlers.workspaceDelete ?: unsupported()
            authorize("workspaces.delete", EMPTY, PluginApprovalOperation.DELETE_FILES, handler)
            return acknowledged(meta(invoke(handler, EMPTY)))
        }

        suspend fun selectWorkspace(): Boolean {
            val handler = definition.handlers.workspaceSelect ?: return true
            return acknowledged(meta(invoke(handler, EMPTY)))
        }

        private inner class Commands : CommandEngine {
            private val progress = MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
            override val initProgress: StateFlow<ContainerInitState> = progress.asStateFlow()
            private var ready = definition.handlers.execHealth == null && capabilities.command
            override fun isContainerInstalled(): Boolean { checkCurrent(); return ready }
            override fun isProvisioned(): Boolean = isContainerInstalled()
            override fun defaultShell(): String = "/bin/sh"
            override fun notReadyHint(): String? { checkCurrent(); return if (capabilities.command) null else "Plugin backend commands are unavailable" }
            override suspend fun ensureInstalled() {
                checkCurrent()
                if (!capabilities.command) unsupported()
                definition.handlers.execHealth?.let { handler ->
                    val result = meta(invoke(handler, EMPTY))
                    if (!boolean(result, "ready", false)) throw PluginHostException("BACKEND_NOT_READY", "Plugin backend is not ready")
                }
                ready = true
                progress.value = ContainerInitState.Ready
            }
            private fun values(command: String, projectPath: String?, timeoutMs: Long, unbounded: Boolean) = buildJsonObject {
                require(timeoutMs in 1..CommandEngine.MAX_TIMEOUT_MS)
                put("command", command); projectPath?.let { put("projectPath", it) }; put("timeoutMs", timeoutMs); put("unbounded", unbounded)
            }
            private suspend fun execute(command: String, projectPath: String?, timeoutMs: Long, unbounded: Boolean): CommandResult {
                if (!capabilities.command) unsupported()
                val handler = definition.handlers.exec ?: unsupported()
                val values = values(command, projectPath, timeoutMs, unbounded)
                authorize("Bash", values, PluginApprovalOperation.EXECUTE_COMMAND, handler)
                val result = meta(invoke(handler, values, timeoutMs = timeoutMs))
                val text = optionalString(result, "output", MAX_OUTPUT_CHARS).orEmpty()
                return CommandResult(text, nullableInt(result, "exitCode"), boolean(result, "truncated", false))
            }
            override suspend fun runCommandSync(command: String, projectPath: String?, timeoutMs: Long): String = execute(command, projectPath, timeoutMs, false).output
            override suspend fun runCommandSyncWithExit(command: String, projectPath: String?, timeoutMs: Long): CommandResult = execute(command, projectPath, timeoutMs, false)
            override suspend fun runCommandSyncUnbounded(command: String, projectPath: String?, timeoutMs: Long): CommandResult = execute(command, projectPath, timeoutMs, true)
            override suspend fun runCommandSyncIfReady(command: String, projectPath: String?, timeoutMs: Long): CommandResult? =
                if (isContainerInstalled()) execute(command, projectPath, timeoutMs, false) else null
            override fun runCommandStream(command: String, projectPath: String?, timeoutMs: Long): Flow<CommandEvent> = flow {
                val handler = definition.handlers.execStream
                if (handler == null) {
                    val result = execute(command, projectPath, timeoutMs, false)
                    result.output.lineSequence().forEach { emit(CommandEvent.Line(it)) }
                    emit(CommandEvent.Exit(result.exitCode))
                    return@flow
                }
                if (!capabilities.command) unsupported()
                val values = values(command, projectPath, timeoutMs, false)
                authorize("Bash", values, PluginApprovalOperation.EXECUTE_COMMAND, handler, dispatch = "stream")
                var exit = false
                val pendingBytes = ByteArrayOutputStream()
                suspend fun flushBytes() {
                    if (pendingBytes.size() == 0) return
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(pendingBytes.toByteArray())).toString()
                    pendingBytes.reset()
                    emit(CommandEvent.Line(text.removeSuffix("\r")))
                }
                try {
                    stream(handler, values, timeoutMs).collect { chunk ->
                        val value = (chunk.meta["result"] as? JsonObject) ?: chunk.meta
                        if (exit && (chunk.payload.isNotEmpty() || value["text"] != null || "exitCode" in value)) invalid("Command data followed its exit")
                        val text = optionalString(value, "text", MAX_OUTPUT_CHARS)
                        if (text != null) {
                            flushBytes()
                            text.lineSequence().forEach { emit(CommandEvent.Line(it)) }
                        } else for (byte in chunk.payload) {
                            if (byte.toInt() == 10) {
                                if (pendingBytes.size() == 0) emit(CommandEvent.Line("")) else flushBytes()
                            } else {
                                if (pendingBytes.size() >= MAX_OUTPUT_CHARS) invalid("Command output line is too large")
                                pendingBytes.write(byte.toInt())
                            }
                        }
                        if (value["type"] == JsonPrimitive("exit") || "exitCode" in value) {
                            flushBytes()
                            exit = true
                            emit(CommandEvent.Exit(nullableInt(value, "exitCode")))
                        }
                    }
                    flushBytes()
                } catch (_: PluginRequestNotSentException) {
                    val result = execute(command, projectPath, timeoutMs, false)
                    result.output.lineSequence().forEach { emit(CommandEvent.Line(it)) }
                    emit(CommandEvent.Exit(result.exitCode))
                    return@flow
                }
                if (!exit) emit(CommandEvent.Exit(null))
            }
        }

        private inner class Files : FileAccessProvider {
            override fun cacheIdentity(): String { checkCurrent(); return "$instanceId:${capture.installRevision}:${capture.contentHash}:${capture.activationEpoch}:${context.invocationId}:${workspaceRef.stableKey}" }
            private fun handler(): String = if (capabilities.filesystem) definition.handlers.fs ?: unsupported() else unsupported()
            private fun values(op: String, path: String, extra: JsonObject = EMPTY) = buildJsonObject {
                put("op", op); put("path", path); extra.forEach { (key, value) -> put(key, value) }
            }
            private fun call(op: String, path: String, extra: JsonObject = EMPTY, payload: ByteArray = ByteArray(0), mutation: Boolean = false): BinaryResult = runBlocking(Dispatchers.IO + WorkspaceExecutionContext.blockingContext()) {
                val values = values(op, path, extra)
                val handler = handler()
                val binary = op == "writeFile" || op == "writeBytes"
                if (mutation) {
                    val additionalEndpoints = buildList {
                        extra["newPath"]?.let { add("writeFile" to JsonObject(values + ("path" to it))) }
                        if (op == "copy") add("readFile" to values)
                    }
                    val operation = if (op.startsWith("delete")) PluginApprovalOperation.DELETE_FILES else PluginApprovalOperation.WRITE_FILES
                    authorize("writeFile", values, operation, handler, if (binary) "binary" else "sync",
                        payload = payload.takeIf { binary }, additionalEndpoints = additionalEndpoints)
                } else authorize("readFile", values, PluginApprovalOperation.READ_FILES, handler)
                try {
                    invoke(handler, values, payload, binary = binary).also { if (mutation) acknowledged(meta(it)) }
                } catch (failure: PluginProcessException) {
                    when (failure.code) {
                        "NOT_FOUND", "ENOENT" -> throw NoSuchFileException(path)
                        "FILE_EXISTS", "EEXIST" -> throw FileAlreadyExistsException(path)
                        "TOO_LARGE", "PAYLOAD_TOO_LARGE" -> throw FileReadTooLargeException(MAX_FILE_BYTES)
                        else -> throw IOException(failure.message, failure)
                    }
                }
            }
            private fun stat(path: String) = meta(call("stat", path))
            override fun openRead(path: String): InputStream {
                checkCurrent()
                val input = PipedInputStream(64 * 1024)
                val output = PipedOutputStream(input)
                val failure = AtomicReference<Throwable?>()
                val job = scope.launch {
                    try {
                        val handler = handler()
                        val values = values("readStream", path)
                        authorize("readFile", values, PluginApprovalOperation.READ_FILES, handler, dispatch = "stream")
                        stream(handler, values).collect { chunk ->
                            if (chunk.payload.isNotEmpty()) runInterruptible(Dispatchers.IO) { output.write(chunk.payload) }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                    finally { output.close() }
                }
                val cancellation = WorkspaceExecutionContext.current()?.onCancellation {
                    job.cancel(); runCatching { input.close() }; runCatching { output.close() }
                }
                val wrapped = object : InputStream() {
                    override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255 }
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        checkCurrent(); failure.get()?.let { throw it }
                        return input.read(bytes, offset, length).also { checkCurrent(); failure.get()?.let { error -> throw error } }
                    }
                    override fun close() { cancellation?.dispose(); job.cancel(); input.close(); output.close() }
                }
                return identityCheckedRead(wrapped, ::checkCurrent)
            }
            override fun readBytes(path: String): ByteArray = readBytes(path, MAX_FILE_BYTES)
            override fun readBytes(path: String, maxBytes: Long): ByteArray = openRead(path).use { it.readBytesBounded(maxBytes) }
            override fun readFile(path: String): String = readBytes(path).toString(Charsets.UTF_8)
            override fun readLines(path: String): Sequence<String> = sequence {
                openRead(path).bufferedReader().use { reader ->
                    val line = StringBuilder()
                    while (true) {
                        val ch = reader.read()
                        if (ch < 0) { if (line.isNotEmpty()) yield(line.toString()); break }
                        if (ch == 10) { yield(line.toString().removeSuffix("\r")); line.setLength(0) }
                        else if (line.length < 65536) line.append(ch.toChar())
                    }
                }
            }
            override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) {
                call("writeFile", path, buildJsonObject { put("overwrite", overwrite); put("encoding", encoding.name()) }, content.toByteArray(encoding), true)
            }
            override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) {
                call("writeBytes", path, buildJsonObject { put("overwrite", overwrite) }, bytes.copyOf(), true)
            }
            override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long = runBlocking(Dispatchers.IO + WorkspaceExecutionContext.blockingContext()) {
                val handler = handler()
                val values = values("writeStream", path, buildJsonObject { put("overwrite", overwrite); put("writeId", UUID.randomUUID().toString()) })
                authorize("writeFile", values, PluginApprovalOperation.WRITE_FILES, handler, dispatch = "upload", sessionTarget = null)
                var sent = 0L
                val bytes = flow {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCurrent()
                        val count = runInterruptible(Dispatchers.IO) { input.read(buffer) }
                        if (count < 0) break
                        if (count == 0) throw IOException("File input made no progress")
                        sent += count
                        emit(buffer.copyOf(count))
                    }
                }
                val result = context.whileCurrent {
                    runtime.uploadBinary(capture = capture, runtime = definition.runtime, handler = handler, args = args(values),
                        context = context.runtimeContext(), hostRequest = { method, params -> gateway.get().call(context, method, params) },
                        method = METHOD, payload = bytes)
                }
                checkCurrent()
                val metadata = meta(result)
                acknowledged(metadata)
                val written = (metadata["bytesWritten"] as? JsonPrimitive)?.longOrNull ?: invalid("Missing bytesWritten")
                if (written != sent) throw IOException("Plugin file upload size mismatch")
                written
            }
            override fun exists(path: String): Boolean = boolean(stat(path), "exists", false)
            override fun isDirectory(path: String): Boolean = boolean(stat(path), "isDirectory", false)
            override fun isFile(path: String): Boolean = boolean(stat(path), "isFile", false)
            override fun fileSize(path: String): Long = nonnegativeLong(stat(path), "size")
            override fun lastModified(path: String): Long = nonnegativeLong(stat(path), "lastModified")
            override fun fingerprint(path: String): String? {
                if (!isFile(path)) return null
                return sha256Fingerprint(readBytes(path))
            }
            override fun permissions(path: String): String = requiredString(meta(call("permissions", path)), "permissions", 64)
            override fun listFiles(path: String): List<FileEntry> {
                val entries = meta(call("listFiles", path))["entries"] as? JsonArray ?: invalid("Missing directory entries")
                if (entries.size > 10000) invalid("Too many directory entries")
                return entries.map { element ->
                    val value = element as? JsonObject ?: invalid("Invalid directory entry")
                    val name = requiredString(value, "name", 1024)
                    if (name in setOf(".", "..") || '/' in name || '\\' in name) invalid("Invalid directory entry name")
                    FileEntry(name, boolean(value, "isDirectory", false), nonnegativeLong(value, "size"),
                        nonnegativeLong(value, "lastModified"), null, optionalString(value, "permissions", 64) ?: "---")
                }
            }
            override fun listFilesRecursive(path: String, maxDepth: Int): List<String> {
                require(maxDepth in 0..64)
                val paths = meta(call("listFilesRecursive", path, buildJsonObject { put("maxDepth", maxDepth) }))["paths"] as? JsonArray
                    ?: invalid("Missing recursive paths")
                if (paths.size > 10000) invalid("Too many recursive paths")
                return paths.map { item ->
                    val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("Invalid relative path")
                    if (text.startsWith('/') || text.split('/').any { it in setOf("", ".", "..") } || '\\' in text) invalid("Invalid relative path")
                    text
                }
            }
            override fun resolvePath(path: String, followFinalLink: Boolean): String =
                requiredString(meta(call("resolvePath", path, buildJsonObject { put("followFinalLink", followFinalLink) })), "path", 8192)
            override fun copyToLocal(path: String): File {
                val temporary = File.createTempFile("plugin-backend-", ".copy", context.dataDirectory)
                return try { openRead(path).use { source -> temporary.outputStream().use { source.copyTo(it) } }; checkCurrent(); temporary }
                catch (failure: Throwable) { temporary.delete(); throw failure }
            }
            override fun delete(path: String) { call("delete", path, mutation = true) }
            override fun deleteRecursively(path: String) { call("deleteRecursively", path, mutation = true) }
            override fun mkdirs(path: String) { call("mkdirs", path, mutation = true) }
            override fun rename(path: String, newPath: String) { call("rename", path, buildJsonObject { put("newPath", newPath) }, mutation = true) }
            override fun copy(path: String, newPath: String, overwrite: Boolean) {
                call("copy", path, buildJsonObject { put("newPath", newPath); put("overwrite", overwrite) }, mutation = true)
            }
            override fun move(path: String, newPath: String, overwrite: Boolean) {
                call("move", path, buildJsonObject { put("newPath", newPath); put("overwrite", overwrite) }, mutation = true)
            }
            override fun parentPath(path: String): String? = path.trimEnd('/').let { if (it.isEmpty() || '/' !in it) null else it.substringBeforeLast('/').ifEmpty { "/" } }
            override fun toDisplayPath(path: String): String = path
        }

        private inner class Terminals : TerminalSessionProvider {
            private val tabs = LinkedHashMap<String, BackendTerminalTab>()
            private val finished = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 16)
            private val pending = LinkedHashMap<String, TabFinishedEvent>()
            override val tabFinishedEvents: SharedFlow<TabFinishedEvent> = finished.asSharedFlow()
            private fun handler(): String = definition.handlers.terminal ?: unsupported()
            private fun lookup(id: String, owner: TerminalResourceOwner? = null): BackendTerminalTab? {
                checkCurrent()
                return synchronized(tabs) { tabs[id]?.takeIf { it.owner == owner } }
            }
            private fun call(op: String, tab: BackendTerminalTab? = null, extra: JsonObject = EMPTY): JsonObject =
                runBlocking(Dispatchers.IO + WorkspaceExecutionContext.blockingContext()) { terminalCall(op, tab, extra) }

            private suspend fun terminalCall(op: String, tab: BackendTerminalTab?, extra: JsonObject): JsonObject {
                val values = buildJsonObject { put("op", op); tab?.let { put("tabId", it.remoteId) }; extra.forEach { (key, value) -> put(key, value) } }
                val handler = handler()
                if (op in setOf("send", "write", "writeBytes", "close")) {
                    authorize("terminal", values, PluginApprovalOperation.EXECUTE_COMMAND, handler, sessionTarget = tab?.let { JsonPrimitive(it.id) })
                }
                return meta(invoke(handler, values))
            }
            private suspend fun start(command: String, title: String?, notify: Boolean, sessionId: String?, owner: TerminalResourceOwner?, runtimeOwner: RuntimeOwner? = null, onOutput: ((ByteArray) -> Unit)? = null): String {
                val values = buildJsonObject {
                    put("op", "start"); put("command", command); title?.let { put("title", it) }; put("notify", notify)
                    sessionId?.let { put("sourceSessionId", it) }; owner?.let { put("ownerPluginId", it.pluginId) }
                }
                val handler = handler()
                val sessionTarget = when {
                    onOutput != null -> null
                    runtimeOwner != null -> buildJsonObject { put("ownerKind", runtimeOwner.kind.name); put("ownerScope", runtimeOwner.scopeId) }
                    else -> EMPTY
                }
                authorize("terminal", values, PluginApprovalOperation.EXECUTE_COMMAND, handler, sessionTarget = sessionTarget)
                val remote = requiredString(meta(invoke(handler, values)), "tabId", 1024)
                val id = UUID.randomUUID().toString()
                val tab = BackendTerminalTab(id, remote, owner, runtimeOwner, title ?: id, command)
                synchronized(tabs) { tabs[id] = tab }
                tab.streamJob = scope.launch {
                    var ended = false
                    var exitCode: Int? = null
                    var explicitlyUnknown = false
                    try {
                        stream(handler, buildJsonObject { put("op", "stream"); put("tabId", remote) }).collect { chunk ->
                            if (chunk.payload.isNotEmpty()) onOutput?.invoke(chunk.payload)
                            val value = (chunk.meta["result"] as? JsonObject) ?: chunk.meta
                            if ("exitCode" in value) exitCode = nullableInt(value, "exitCode")
                            if ("exitKnown" in value && !boolean(value, "exitKnown", false)) explicitlyUnknown = true
                            if (chunk.ended) ended = true
                        }
                        val known = ended && exitCode != null && !explicitlyUnknown
                        val knownCode = exitCode.takeIf { known }
                        tab.lastStatus = TerminalTabStatus(false, knownCode, known, if (known) "EXITED" else "UNKNOWN")
                        if (notify && ended) {
                            val event = TabFinishedEvent(id, tab.title, command, knownCode ?: -1, sessionId,
                                sourceMode = "PLUGIN", channelGeneration = "${capture.installRevision}:${capture.activationEpoch}", exitKnown = known)
                            synchronized(pending) { pending[event.deliveryId] = event }
                            finished.emit(event)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        tab.lastStatus = TerminalTabStatus(false, null, false, "UNKNOWN", "UNKNOWN")
                    }
                }
                return id
            }
            override suspend fun startBackgroundCommand(command: String, title: String?, notify: Boolean, sourceSessionId: String?): String =
                start(command, title, notify, sourceSessionId, null)
            override suspend fun startPluginCommand(command: String, title: String?, owner: TerminalResourceOwner, onOutput: (ByteArray) -> Unit): String {
                return start(command, title, false, context.sessionId, owner, onOutput = onOutput)
            }
            override fun pluginTabStatus(id: String, owner: TerminalResourceOwner): TerminalTabStatus? = lookup(id, owner)?.let(::status)
            private fun status(tab: BackendTerminalTab): TerminalTabStatus {
                checkCurrent()
                val result = call("status", tab)
                if ("running" !in result) return tab.lastStatus ?: TerminalTabStatus(false, null, false, "UNKNOWN", "UNKNOWN")
                val code = nullableInt(result, "exitCode")
                return TerminalTabStatus(boolean(result, "running", false), code,
                    boolean(result, "exitKnown", code != null) && code != null, optionalString(result, "taskStatus", 32), optionalString(result, "cleanupStatus", 32))
            }
            override fun pendingFinishedEvents(): List<TabFinishedEvent> = synchronized(pending) { pending.values.toList() }
            override fun acknowledgeFinishedEvent(event: TabFinishedEvent) { synchronized(pending) { pending.remove(event.deliveryId, event) } }
            override suspend fun startOwnedBackgroundCommand(command: String, title: String?, notify: Boolean, owner: RuntimeOwner): String {
                require(owner.kind == RuntimeOwnerKind.AGENT)
                return start(command, title, notify, owner.scopeId, null, owner)
            }
            override fun listOwnedTabs(owner: RuntimeOwner): List<TabInfo> = listTabs().filter { it.runtimeOwner == owner }
            override fun listAllOwnedTabs(owner: RuntimeOwner): List<TabInfo> = listOwnedTabs(owner)
            override suspend fun closeOwnedTab(id: String, owner: RuntimeOwner): TerminalCloseResult? {
                val tab = lookup(id)?.takeIf { it.runtimeOwner == owner } ?: return null
                return if (close(id, tab)) TerminalCloseResult(LocalRuntimeCleanup.VERIFIED) else null
            }
            override fun writePluginInput(id: String, owner: TerminalResourceOwner, text: String, appendNewline: Boolean): Boolean =
                lookup(id, owner)?.let { acknowledged(call("send", it, buildJsonObject { put("input", text); put("appendNewline", appendNewline) })) } ?: false
            override fun interruptPluginTab(id: String, owner: TerminalResourceOwner): Boolean = lookup(id, owner)?.let { bytes(it, byteArrayOf(3)) } ?: false
            override suspend fun closePluginTab(id: String, owner: TerminalResourceOwner): Boolean = lookup(id, owner)?.let { close(id, it) } ?: false
            override fun sendInput(id: String, input: String, appendNewline: Boolean): Boolean =
                lookup(id)?.let { acknowledged(call("send", it, buildJsonObject { put("input", input); put("appendNewline", appendNewline) })) } ?: false
            override fun writeToTab(id: String, text: String): Boolean = lookup(id)?.let { acknowledged(call("write", it, buildJsonObject { put("text", text) })) } ?: false
            private fun bytes(tab: BackendTerminalTab, payload: ByteArray): Boolean = runBlocking(Dispatchers.IO + WorkspaceExecutionContext.blockingContext()) {
                val values = buildJsonObject { put("op", "writeBytes"); put("tabId", tab.remoteId) }
                val handler = handler()
                authorize("terminal", values, PluginApprovalOperation.EXECUTE_COMMAND, handler, dispatch = "binary",
                    payload = payload, sessionTarget = JsonPrimitive(tab.id))
                acknowledged(meta(invoke(handler, values, payload, binary = true)))
            }
            override fun writeBytesToTab(id: String, vararg bytes: Int): Boolean = lookup(id)?.let { bytes(it, ByteArray(bytes.size) { bytes[it].toByte() }) } ?: false
            override fun getTabOutput(id: String): String? = lookup(id)?.let { optionalString(call("read", it), "output", MAX_OUTPUT_CHARS) }
            override fun listTabs(): List<TabInfo> = synchronized(tabs) { tabs.toList() }.filter { it.second.owner == null }.map { (id, tab) ->
                val status = status(tab)
                TabInfo(id, tab.title, true, status.running, tab.command, runtimeOwner = tab.runtimeOwner,
                    taskStatus = status.taskStatus, cleanupStatus = status.cleanupStatus, exitCode = status.exitCode, exitKnown = status.exitKnown)
            }
            private suspend fun close(id: String, tab: BackendTerminalTab): Boolean = tab.closeGate.withLock {
                if (!tab.closeAcknowledged) {
                    val result = terminalCall("close", tab, EMPTY)
                    if (result["ok"] != JsonPrimitive(true) || result["cleanupStatus"] != JsonPrimitive("VERIFIED")) return@withLock false
                    tab.closeAcknowledged = true
                }
                val stream = tab.streamJob ?: return@withLock false
                if (withTimeoutOrNull(5_000) { stream.cancelAndJoin() } == null) return@withLock false
                checkCurrent()
                synchronized(tabs) { tabs.remove(id, tab) }
                true
            }
            override fun closeTab(id: String): Boolean = lookup(id)?.let {
                runBlocking(Dispatchers.IO + WorkspaceExecutionContext.blockingContext()) { close(id, it) }
            } ?: false
        }
    }

    private class BackendTerminalTab(val id: String, val remoteId: String, val owner: TerminalResourceOwner?,
        val runtimeOwner: RuntimeOwner?, val title: String, val command: String) {
        val closeGate = Mutex()
        var closeAcknowledged = false
        @Volatile var streamJob: Job? = null
        @Volatile var lastStatus: TerminalTabStatus? = null
    }

    companion object {
        const val METHOD = "backend.invoke"
        const val MAX_WORKSPACES = 500
        private const val MAX_FILE_BYTES = 16L * 1024 * 1024
        private const val MAX_OUTPUT_CHARS = 2 * 1024 * 1024
        private val EMPTY = JsonObject(emptyMap())
        private fun unsupported(): Nothing = throw PluginHostException("BACKEND_UNSUPPORTED", "The plugin backend does not provide this capability")
        private fun invalid(message: String): Nothing = throw PluginHostException("INVALID_RESPONSE", message)
        private fun requiredString(value: JsonObject, key: String, maximum: Int): String = optionalString(value, key, maximum)?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
            ?: invalid("Missing or invalid $key")
        private fun optionalString(value: JsonObject, key: String, maximum: Int): String? = value[key]?.takeIf { it != JsonNull }?.let {
            (it as? JsonPrimitive)?.takeIf { text -> text.isString && text.content.length <= maximum }?.content ?: invalid("Invalid $key")
        }
        private fun boolean(value: JsonObject, key: String, default: Boolean): Boolean = value[key]?.let {
            (it as? JsonPrimitive)?.takeUnless { bool -> bool.isString }?.booleanOrNull ?: invalid("Invalid $key")
        } ?: default
        private fun nullableInt(value: JsonObject, key: String): Int? = value[key]?.takeIf { it != JsonNull }?.let {
            (it as? JsonPrimitive)?.takeUnless { number -> number.isString }?.intOrNull ?: invalid("Invalid $key")
        }
        private fun nonnegativeLong(value: JsonObject, key: String): Long = value[key]?.let {
            (it as? JsonPrimitive)?.takeUnless { number -> number.isString }?.longOrNull?.takeIf { number -> number >= 0 } ?: invalid("Invalid $key")
        } ?: 0L
        private fun meta(result: BinaryResult): JsonObject = (result.meta["result"] as? JsonObject) ?: result.meta
        private fun acknowledged(value: JsonObject): Boolean {
            if (value["ok"] != JsonPrimitive(true)) throw PluginHostException("BACKEND_REJECTED", "Plugin backend did not acknowledge the operation")
            return true
        }
    }
}
