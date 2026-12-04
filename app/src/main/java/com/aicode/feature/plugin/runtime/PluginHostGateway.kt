package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.R
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.ShellCommandParser
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginOperationGrantRepository
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.LocalFolderGrantRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.google.gson.Gson
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

@Singleton
class PluginHostGateway @Inject constructor(
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val androidApp: android.content.Context,
    private val plugins: PluginManager,
    private val workspaces: WorkspaceRepository,
    private val executionFactory: WorkspaceExecutionContextFactory,
    private val modes: ExecutionModeHolder,
    private val settings: ContainerSettingsRepository,
    private val connection: RemoteSshConnection,
    private val localFolders: LocalFolderGrantRepository,
    private val fileBridge: PluginFileBridge,
    private val commands: CommandEngine,
    private val policy: ToolPermissionPolicyEngine,
    private val tools: ToolRegistry,
    private val approvals: PluginApprovalCoordinator,
    private val capabilities: PluginCapabilityRepository,
    private val operationGrants: PluginOperationGrantRepository,
    private val extensions: Set<@JvmSuppressWildcards PluginHostApi>,
    private val launches: PluginLaunchCaptureFactory? = null,
    private val backends: ExecutionBackendRegistry? = null,
    private val workflowEvents: PluginWorkflowEventBus? = null,
    private val sessionHost: PluginSessionHostService? = null,
    private val workspaceHost: PluginWorkspaceHostService? = null
) {
    private val environmentChanges = combine(workspaces.selection, modes.modeSelectionRevisions,
        settings.activeProfileSelectionRevisions, connection.identityState, localFolders.snapshots) { _, _, _, _, _ -> Unit }
    private val changes: Flow<Unit> = merge(environmentChanges, settings.profileConfigurationRevisions.map { Unit },
        plugins.snapshot.map { Unit }, capabilities.grants.map { Unit },
        backends?.selectionRevisions?.map { Unit } ?: kotlinx.coroutines.flow.emptyFlow(),
        backends?.publicationRevisions?.map { Unit } ?: kotlinx.coroutines.flow.emptyFlow(),
        backends?.backends?.map { Unit } ?: kotlinx.coroutines.flow.emptyFlow())
    private data class SourceIdentity(val pluginId: String, val installRevision: String, val contentHash: String,
        val activationEpoch: Long, val workspace: Any, val sessionId: String?, val mode: ExecutionMode, val modeRevision: Long,
        val profileRevision: Long, val configurationRevision: Long, val rootsRevision: Long, val remote: RemoteConnectionIdentity?,
        val workspaceRef: WorkspaceRef?, val backendRevision: Long?, val publication: Any?)
    private data class BackgroundIdentity(val id: String, val revision: String, val hash: String, val epoch: Long)
    private data class BackendSourceIdentity(val plugin: BackgroundIdentity, val ref: WorkspaceRef?, val path: String,
        val publication: Any, val revision: Long?, val invocation: String)
    private data class InvocationSourceIdentity(val target: Any, val launchFingerprint: String)

    private val backgroundAuthorities = linkedMapOf<BackgroundIdentity, Any>()
    private var workspaceSourceSelection: Any? = null
    private var workspaceSourceEpoch = 0L

    suspend fun captureContext(
        capture: PluginCapture, sessionId: String? = null, workspacePath: String? = null,
        agentContext: AgentContext? = null
    ): PluginInvocationContext = withContext(Dispatchers.IO) {
        capture.checkCurrent()
        localFolders.awaitReady()
        val grants = localFolders.snapshot()
        val mode = modes.currentMode()
        val modeRevision = modes.modeSelectionRevision
        val profileRevision = settings.activeProfileSelectionRevision
        val configurationRevision = settings.profileConfigurationRevision
        val remote = if (mode == ExecutionMode.REMOTE_SSH) connection.identityState.value else null
        val selection = workspaces.selection.value
        val selectedWorkspace = selection.workspace?.takeIf { it.available }
        val targetRef = selectedWorkspace?.ref
        val pluginTarget = selectedWorkspace?.type == WorkspaceType.PLUGIN || targetRef?.backendKind == WorkspaceRef.BackendKind.PLUGIN
        if (pluginTarget && targetRef?.backendKind != WorkspaceRef.BackendKind.PLUGIN) {
            throw PluginHostException("CONTEXT_CHANGED", "The selected plugin workspace has no stable reference")
        }
        val backendRevision = backends?.selectionRevision
        val activeBackend = backends?.activeBackend?.value
        val publication = activeBackend?.let { backends?.publication(it.id) }
        if (pluginTarget && (publication == null || activeBackend?.instanceId != targetRef?.backendInstanceId)) {
            throw PluginHostException("CONTEXT_CHANGED", "The selected plugin backend is unavailable")
        }
        val selected = selectedWorkspace?.path.orEmpty()
        val fixed = workspacePath ?: selected
        if (fixed != selected || agentContext != null && (fixed.isBlank() || sessionId.isNullOrBlank())) {
            throw PluginHostException("CONTEXT_CHANGED", "The requested workspace is not selected")
        }
        val workspaceEpoch = synchronized(backgroundAuthorities) {
            if (workspaceSourceSelection !== selection) {
                workspaceSourceSelection = selection
                workspaceSourceEpoch++
            }
            workspaceSourceEpoch
        }
        val source = SourceIdentity(capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch,
            selection, sessionId, mode, modeRevision, profileRevision, configurationRevision, grants.revision, remote,
            targetRef, backendRevision, publication)
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, PluginFiles.sha256(listOf(capture.id, capture.installRevision,
            capture.contentHash, capture.activationEpoch, fixed, sessionId, mode.name, modeRevision, profileRevision,
            configurationRevision, grants.revision, remote, workspaceEpoch).joinToString("\u0000").toByteArray(Charsets.UTF_8)))
        val checkSource: () -> Unit = {
            capture.checkActive()
            if (modes.currentMode() != mode || modes.modeSelectionRevision != modeRevision ||
                settings.activeProfileSelectionRevision != profileRevision || settings.profileConfigurationRevision != configurationRevision ||
                workspaces.selection.value !== selection || mode == ExecutionMode.REMOTE_SSH && connection.identityState.value != remote ||
                backends?.selectionRevision != backendRevision || backends?.activeBackend?.value !== activeBackend) {
                throw CancellationException("Plugin execution source changed")
            }
            grants.checkCurrent()
            publication?.checkCurrent()
        }
        val execution = if (fixed.isEmpty()) null else executionFactory.freeze(agentContext?.projectMemoryCapture,
            runtimeOwner = owner, checkSource = checkSource)
        if (execution != null) {
            val matches = if (pluginTarget) execution.workspaceRef == targetRef &&
                execution.executionBackend?.instanceId == targetRef?.backendInstanceId && execution.workspacePath == fixed else when (mode) {
                ExecutionMode.LOCAL_PROOT -> execution.localRuntimeCapture?.workspacePath?.let {
                    java.io.File(it).canonicalFile == java.io.File(fixed).canonicalFile
                } ?: (execution.localMapping?.workspaceRoot == java.io.File(fixed).canonicalFile)
                ExecutionMode.REMOTE_SSH -> execution.remoteSource?.let { it.workspaceRoot.trimEnd('/') == fixed.trimEnd('/') && it.identity == remote } == true
            }
            if (execution.mode != mode || execution.runtimeOwner != owner || !matches) throw PluginHostException("CONTEXT_CHANGED", "Workspace binding does not match the selected root")
        }
        val needsLaunch = pluginTarget || mode == ExecutionMode.REMOTE_SSH || execution == null
        val launch = if (needsLaunch) launches?.capture(capture,
            PluginFiles.sha256(source.toString().toByteArray(Charsets.UTF_8)), checkSource) else null
        if (pluginTarget && launch == null) {
            throw PluginHostException("CONTEXT_REQUIRED", "An independent local plugin launch source is required")
        }
        checkSource()
        val definition = agentContext?.agentDefinition
        val stableTarget = targetRef?.stableKey ?: listOf(mode.name, fixed,
            (execution?.profileSnapshot?.activeProfile ?: execution?.localMapping?.profile)?.let {
                PluginFiles.sha256(it.toString().toByteArray(Charsets.UTF_8)) }.orEmpty(),
            if (remote == null) "" else connection.config?.let { "${it.host}:${it.port}:${it.username}:${remote.home}" }.orEmpty()).joinToString("|")
        PluginInvocationContext(capture, execution, fixed, sessionId, plugins.dataDirectory(capture.id), changes,
            { name -> definition?.allowsTool(name) != false },
            launch?.let { InvocationSourceIdentity(source, it.sourceFingerprint) } ?: source,
            persistentIdentity = stableTarget, runtimeOwner = owner,
            workspaceRef = execution?.workspaceRef ?: targetRef, launchCapture = launch,
            sourceCheck = checkSource).also { it.checkIntegrity() }
    }

    internal suspend fun captureBackendContext(
        capture: PluginCapture,
        ref: WorkspaceRef,
        workspacePath: String,
        sessionId: String? = null,
        checkCurrent: () -> Unit
    ): PluginInvocationContext {
        if (ref.backendKind != WorkspaceRef.BackendKind.PLUGIN || ref.pluginId != capture.id || workspacePath.isBlank()) {
            throw PluginHostException("CONTEXT_CHANGED", "The plugin backend owner does not match the target reference")
        }
        return captureBackendSource(capture, ref, workspacePath, sessionId, checkCurrent)
    }

    internal suspend fun captureBackendDiscoveryContext(
        capture: PluginCapture,
        checkCurrent: () -> Unit
    ): PluginInvocationContext = captureBackendSource(capture, null, "", null, checkCurrent)

    private suspend fun captureBackendSource(
        capture: PluginCapture,
        ref: WorkspaceRef?,
        workspacePath: String,
        sessionId: String?,
        checkCurrent: () -> Unit
    ): PluginInvocationContext = withContext(Dispatchers.IO) {
        capture.checkCurrent()
        checkCurrent()
        val registry = backends ?: throw PluginHostException("CONTEXT_REQUIRED", "The execution backend registry is unavailable")
        val publication = ref?.let { target ->
            val backend = registry.findInstance(target.backendInstanceId)
                ?: throw PluginHostException("CONTEXT_CHANGED", "The plugin backend is unavailable")
            registry.publication(backend.id)
                ?: throw PluginHostException("CONTEXT_CHANGED", "The plugin backend publication is unavailable")
        }
        val mode = modes.currentMode()
        val modeRevision = modes.modeSelectionRevision
        val backendRevision = registry.selectionRevision
        val remote = connection.identityState.value
        val source = BackendSourceIdentity(
            BackgroundIdentity(capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch),
            ref, workspacePath, publication ?: capture, backendRevision, java.util.UUID.randomUUID().toString()
        )
        val checkSource = {
            capture.checkActive()
            checkCurrent()
            publication?.checkCurrent()
            if (registry.selectionRevision != backendRevision || modes.currentMode() != mode ||
                modes.modeSelectionRevision != modeRevision || connection.identityState.value != remote) {
                throw CancellationException("Plugin backend native launch source changed")
            }
        }
        val launch = (launches ?: throw PluginHostException("CONTEXT_REQUIRED", "A local plugin launch capture factory is required"))
            .capture(capture, PluginFiles.sha256(source.toString().toByteArray(Charsets.UTF_8)), checkSource)
        checkSource()
        PluginInvocationContext(capture, null, workspacePath, sessionId, plugins.dataDirectory(capture.id), changes,
            allowsTool = { it in BACKEND_OPERATIONS }, sourceIdentity = InvocationSourceIdentity(source, launch.sourceFingerprint),
            persistentIdentity = ref?.stableKey.orEmpty(), runtimeOwner = launch.runtimeOwner,
            workspaceRef = ref, launchCapture = launch, hostExecutionAllowed = false,
            sourceCheck = checkSource).also { it.checkIntegrity() }
    }

    suspend fun captureBackgroundContext(capture: PluginCapture, capability: PluginCapability? = null): PluginInvocationContext =
        captureBackgroundContext(capture, capability, null)

    internal suspend fun captureBackgroundContext(
        capture: PluginCapture, capability: PluginCapability?, overlayGrantToken: String?
    ): PluginInvocationContext = withContext(Dispatchers.IO) {
        capture.checkCurrent()
        capabilities.ensureLoaded()
        if (overlayGrantToken != null && capability != PluginCapability.OVERLAY) invalid()
        val checkCapability = {
            if (capability != null && !capabilities.checkGranted(capture, capability) ||
                overlayGrantToken != null && capabilities.grants.value["${capture.id}:${PluginCapability.OVERLAY.name}"]?.token != overlayGrantToken) {
                throw CancellationException("Background capability revoked")
            }
        }
        if (capability != null && !capabilities.checkGranted(capture, capability)) throw PluginHostException("CAPABILITY_REQUIRED", "Background capability is not granted")
        checkCapability()
        val identity = BackgroundIdentity(capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch)
        val authority = synchronized(backgroundAuthorities) {
            val live = plugins.snapshot.value.plugins.filter { it.isActive }.map {
                BackgroundIdentity(it.record.id, it.record.installRevision, it.record.contentHash, it.record.activationEpoch)
            }.toSet()
            backgroundAuthorities.keys.retainAll(live)
            if (backgroundAuthorities.size >= 256 && identity !in backgroundAuthorities) throw PluginHostException("BUSY", "Background plugin limit reached")
            backgroundAuthorities.getOrPut(identity) { Any() }
        }
        val auto = capability == PluginCapability.AUTOSTART && !capture.cleanup && capabilities.checkGranted(capture, PluginCapability.AUTOSTART)
        val checkSource = {
            capture.checkActive()
            checkCapability()
            if (auto && !capabilities.checkGranted(capture, PluginCapability.AUTOSTART)) throw CancellationException("Background capability revoked")
        }
        val launch = launches?.capture(capture, "background:${capture.id}:${capture.installRevision}:${capture.activationEpoch}", checkSource)
        checkSource()
        PluginInvocationContext(capture, null, "", null, plugins.dataDirectory(capture.id),
            merge(plugins.snapshot.map { Unit }, capabilities.grants.map { Unit },
                settings.activeProfileSelectionRevisions.map { Unit }, settings.profileConfigurationRevisions.map { Unit }),
            { name -> name !in setOf("Bash", "terminal", "Root", "Shizuku", "readFile", "writeFile", "editFile", "list", "search") },
            launch?.let { InvocationSourceIdentity(identity, it.sourceFingerprint) } ?: identity, background = true,
            persistentIdentity = "plugin-background:${capture.id}:${capture.installRevision}",
            allowIdleCallbacks = auto, backgroundAuthority = authority,
            runtimeOwner = launch?.runtimeOwner ?: RuntimeOwner(RuntimeOwnerKind.PLUGIN, PluginFiles.sha256(
                listOf("background", capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch).joinToString("\u0000").toByteArray(Charsets.UTF_8))),
            launchCapture = launch, sourceCheck = checkSource).also { it.checkIntegrity() }
    }

    suspend fun requireCapability(context: PluginInvocationContext, capability: PluginCapability) {
        context.checkIntegrity()
        capabilities.ensureLoaded()
        if (!capabilities.checkGranted(context.capture, capability)) {
            throw PluginHostException("CAPABILITY_REQUIRED", "Grant this capability in native plugin settings")
        }
        context.checkIntegrity()
    }

    suspend fun call(context: PluginInvocationContext, method: String, params: JsonObject): JsonElement = withContext(Dispatchers.IO) {
        if (method.length !in 1..128 || params.toString().length > MAX_MESSAGE_CHARS) invalid()
        val api = canonicalMethod(method)
        if (context.capture.cleanup && (api !in setOf("fs.read", "fs.readBinary", "fs.list", "fs.stat", "fs.write", "fs.writeBinary", "fs.append", "fs.mkdir", "fs.delete", "fs.rename", "fs.copy") ||
                listOfNotNull(params["path"], params["from"], params["to"]).any { value ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.startsWith("data://") != true
                })) throw PluginHostException("SYSTEM_PROTECTED", "Cleanup can only access this plugin's data")
        context.whileCurrent {
            when (api) {
                "toast" -> {
                    val text = string(params, "message", 1000)
                    withContext(Dispatchers.Main.immediate) {
                        context.checkCurrent()
                        android.widget.Toast.makeText(androidApp, text, android.widget.Toast.LENGTH_SHORT).show()
                    }
                    JsonObject(mapOf("ok" to JsonPrimitive(true)))
                }
                "context" -> buildJsonObject {
                    put("pluginId", context.capture.id); put("version", context.capture.manifest.version.toString())
                    put("pluginApi", "1.0.0"); context.sessionId?.let { put("sessionId", it) }
                }
                "fs.read", "fs.readBinary", "fs.list", "fs.stat", "fs.write", "fs.writeBinary",
                "fs.append", "fs.mkdir", "fs.delete", "fs.rename", "fs.copy" -> fileBridge.call(context, api, params) { name, args, op, details ->
                    val copySource = args["from"]?.takeIf { api == "fs.copy" }
                    authorizeWithSessionIdentity(context, name, args, op, details, params) {
                        if (copySource != null) checkPolicy(context, "readFile", buildJsonObject { put("path", copySource) })
                    }
                }
                "workflow.emit" -> (workflowEvents ?: unsupportedHost()).emit(context, params)
                "sessions.upsert" -> (sessionHost ?: unsupportedHost()).upsert(context, params)
                "sessions.replaceAll" -> (sessionHost ?: unsupportedHost()).replaceAll(context, params)
                "sessions.remove" -> (sessionHost ?: unsupportedHost()).remove(context, params)
                "sessions.setLoading" -> (sessionHost ?: unsupportedHost()).setExternalLoading(context, params)
                "sessions.setError" -> (sessionHost ?: unsupportedHost()).setExternalError(context, params)
                "sessions.setThinking" -> (sessionHost ?: unsupportedHost()).setExternalThinking(context, params)
                "workspaces.upsert", "workspaces.remove", "workspaces.set" ->
                    (workspaceHost ?: unsupportedHost()).call(context, api, params)
                "tools.list" -> listTools(context, params)
                "tools.execute" -> {
                    if (params.keys.any { it !in setOf("name", "arguments", "timeoutMs") }) invalid()
                    val name = string(params, "name", 64)
                    val args = params["arguments"]?.let { it as? JsonObject ?: invalid() } ?: JsonObject(emptyMap())
                    val limit = duration(params, "timeoutMs", 120_000, 1_800_000)
                    executeTool(context, name, args, limit)
                }
                "bash" -> bash(context, params)
                else -> {
                    if (api in PROTECTED_METHODS) throw PluginHostException("SYSTEM_PROTECTED", "User decisions cannot be delegated to plugin scripts")
                    val matching = extensions.filter { api in it.methods }
                    if (matching.size != 1) throw PluginHostException("METHOD_NOT_SUPPORTED", "This host API is not supported")
                    matching.single().call(context, api, params)
                }
            }.also { if (it.toString().length > MAX_MESSAGE_CHARS) throw PluginHostException("OUTPUT_TOO_LARGE", "Host output exceeds its limit") }
        }
    }

    private fun listTools(context: PluginInvocationContext, params: JsonObject): JsonObject {
        val includeSchema = params["includeSchema"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull ?: invalid() } ?: false
        return buildJsonObject {
            put("tools", JsonArray(tools.getAvailableTools().filter { context.hostExecutionAllowed && bridgeToolAllowed(it.name) && context.allowsTool(it.name) }.map { tool ->
                buildJsonObject {
                    put("name", tool.name); put("type", "builtin"); put("description", tool.description)
                    put("permissionPolicy", "ask")
                    if (includeSchema) put("inputSchema", Json.parseToJsonElement(gson.toJson(tool.toJsonSchema())))
                }
            }))
        }
    }

    private suspend fun executeTool(context: PluginInvocationContext, name: String, args: JsonObject, timeoutMs: Long): JsonElement {
        if (!context.hostExecutionAllowed || !bridgeToolAllowed(name) || !context.allowsTool(name)) forbidden()
        val execution = context.execution ?: throw PluginHostException("CONTEXT_REQUIRED", "A ready workspace is required")
        val tool = tools.getTool(name) ?: throw PluginHostException("TOOL_NOT_FOUND", "Tool is unavailable")
        val result = withContext(execution) {
            withTimeoutOrNull(timeoutMs) {
                if (name == "Bash") {
                    val output = bash(context, args)
                    buildJsonObject { put("status", "success"); put("data", output.getValue("output")) }
                } else {
                    if (com.aicode.feature.agent.domain.tool.ToolCapability.EXTERNAL_TOOL !in tool.capabilities && args.keys.any { it !in tool.parameters }) invalid()
                    val browserWorkspaceToken = if (name == "browser") workspaces.bindBrowserWorkspace(execution) else null
                    authorize(context, name, args, PluginApprovalOperation.EXECUTE_TOOL, "$name\n$args")
                    if (tools.getTool(name) !== tool) throw PluginHostException("CONTEXT_CHANGED", "Tool registration changed")
                    val value: ToolResult = tool.executeWithContext(args, AgentContext(currentFile = null, selectedCode = null,
                        projectRoot = context.workspacePath, language = null, sessionId = context.sessionId,
                        browserWorkspaceToken = browserWorkspaceToken))
                    Json.parseToJsonElement(value.toTransportString())
                }
            } ?: throw PluginHostException("TOOL_TIMEOUT", "Tool call timed out")
        }
        return result
    }

    private suspend fun bash(context: PluginInvocationContext, params: JsonObject): JsonObject {
        if (!context.hostExecutionAllowed) forbidden()
        if (params.keys.any { it !in setOf("command", "timeout", "elevate") }) forbidden()
        val command = string(params, "command", PluginApprovalCoordinator.MAX_DETAILS)
        if (command.isBlank()) forbidden()
        params["elevate"]?.let { (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull ?: invalid() }
        val seconds = duration(params, "timeout", 120, 1800)
        val execution = context.execution ?: throw PluginHostException("CONTEXT_REQUIRED", "A ready workspace is required")
        try {
            return withContext(execution) {
                authorize(context, "Bash", params, PluginApprovalOperation.EXECUTE_COMMAND, params.toString())
                if (commands.notReadyHint() != null) {
                    execution.checkCurrent()
                    val profile = execution.profileSnapshot?.activeProfile ?: execution.localMapping?.profile
                    if (execution.mode == ExecutionMode.LOCAL_PROOT && execution.localRuntimeCapture == null &&
                        profile?.mode == ExecutionMode.LOCAL_PROOT && !profile.isChroot) {
                        val installed = commands.isContainerInstalled()
                        execution.checkCurrent()
                        if (!installed) throw ContainerNotInitializedException()
                    }
                    throw PluginHostException("RUNTIME_UNAVAILABLE", "Execution environment is not ready")
                }
                val result = commands.runCommandSyncUnbounded(command, context.workspacePath, seconds * 1000)
                if (result.outputTruncated) throw PluginHostException("OUTPUT_TOO_LARGE", "Command output exceeds its limit")
                buildJsonObject { put("output", result.output); put("exitCode", result.exitCode); put("truncated", false) }
            }
        } catch (_: ContainerNotInitializedException) {
            throw PluginHostException(ContainerNotInitializedException.CODE, androidApp.getString(R.string.common_container_not_initialized))
        }
    }

    internal suspend fun checkPolicy(context: PluginInvocationContext, name: String, args: JsonObject): ToolPermissionPolicyEngine.EvalResult {
        context.checkCurrent()
        if (!context.allowsTool(name)) forbidden()
        val pluginRef = context.workspaceRef?.takeIf { it.backendKind == WorkspaceRef.BackendKind.PLUGIN }
        val decision = if (pluginRef != null || context.background || !context.hostExecutionAllowed || context.execution == null) {
            policy.evaluatePlugin(name, args, context.sessionId, pluginRef, context.sourceIdentity, context::checkCurrent,
                globalOnly = pluginRef == null || context.background, workspacePath = context.workspacePath)
        } else policy.evaluate(name, args, context.sessionId)
        context.checkCurrent()
        if (decision.verdict == ToolPermissionPolicyEngine.Verdict.DENY || decision.rootGeneration != null) {
            throw PluginHostException("SYSTEM_DENIED", "The host policy denied this operation")
        }
        return decision
    }

    suspend fun authorize(context: PluginInvocationContext, name: String, args: JsonObject,
        operation: PluginApprovalOperation, details: String, additionalPolicy: suspend () -> Unit = {}) =
        authorizeWithSessionIdentity(context, name, args, operation, details, args, additionalPolicy)

    internal suspend fun authorizeWithSessionIdentity(context: PluginInvocationContext, name: String, args: JsonObject,
        operation: PluginApprovalOperation, details: String, sessionArguments: JsonElement,
        additionalPolicy: suspend () -> Unit = {}) {
        if (context.capture.cleanup) {
            context.checkIntegrity()
            if (name !in setOf("readFile", "writeFile", "list") ||
                listOfNotNull(args["path"], args["from"], args["to"]).any { (it as? JsonPrimitive)?.content?.startsWith("data://") != true }) {
                throw PluginHostException("SYSTEM_PROTECTED", "Cleanup has no host-operation authority")
            }
            return
        }
        val reviewed = checkPolicy(context, name, args)
        additionalPolicy()
        val sessionScope = context.sessionApprovalScope(name, args, reviewed, sessionArguments)
        val validateSession: suspend () -> Unit = {
            val current = checkPolicy(context, name, args)
            additionalPolicy()
            if (context.sessionApprovalScope(name, args, current, sessionArguments) != sessionScope) {
                throw PluginHostException("CONTEXT_CHANGED", "The approval source or identity changed")
            }
        }
        if (operationGrants.isAllowed(context, name, args)) {
            checkPolicy(context, name, args); additionalPolicy()
            return
        }
        val canRemember = operationGrants.canRemember(context, name)
        val allowed = approvals.awaitApproval(context.capture.id, context.capture.manifest.name.resolve(Locale.getDefault().toLanguageTag()),
            operation, context.approvalDetails(details), context.changes, context::checkCurrent,
            canAlwaysAllow = canRemember, scopeSummary = name, sourceIdentity = context.sourceIdentity,
            sessionScope = sessionScope, validateSession = validateSession) {
                checkPolicy(context, name, args); additionalPolicy()
                operationGrants.remember(context, name, args)
            }
        if (!allowed) throw PluginHostException("USER_REJECTED", "This operation was not approved")
        context.checkIntegrity()
        checkPolicy(context, name, args); additionalPolicy()
    }

    private fun duration(value: JsonObject, key: String, default: Long, max: Long): Long = value[key]?.let {
        (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.longOrNull?.takeIf { n -> n in 1..max } ?: invalid()
    } ?: default

    private fun string(params: JsonObject, key: String, limit: Int): String = (params[key] as? JsonPrimitive)?.takeIf {
        it.isString && it.content.length in 1..limit && '\u0000' !in it.content
    }?.content ?: invalid()

    private fun bridgeToolAllowed(name: String): Boolean = !name.startsWith("plugin__") && name !in setOf(
        "Root", "Shizuku", "submitPlan", "askUserQuestion", "goalStatus", "todo", "task", "messageParent", "terminal")

    private fun unsupportedHost(): Nothing = throw PluginHostException("METHOD_NOT_SUPPORTED", "This host API is not supported")
    private fun forbidden(): Nothing = throw PluginHostException("TOOL_NOT_ALLOWED", "This operation is not available through the plugin bridge")
    private fun invalid(): Nothing = throw PluginHostException("PARAM_INVALID", "Invalid plugin host parameters")
    companion object {
        private const val MAX_MESSAGE_CHARS = 2 * 1024 * 1024
        private val BACKEND_OPERATIONS = setOf("Bash", "readFile", "writeFile", "list", "search", "terminal",
            "workspaces.create", "workspaces.delete", "workspaces.upsert", "workspaces.remove", "workspaces.set")
        private val PROTECTED_METHODS = setOf("tools.resolve", "chat.resolveToolApproval", "chat.resolveQuestion", "chat.resolvePlanApproval")
        private val gson = Gson()

        internal fun canonicalMethod(method: String): String = when (method) {
            "log.write" -> "log"
            else -> method.removePrefix("host.")
        }
    }
}
