package com.aicode.feature.agent.domain.tool.engineering

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.analysis.AnalysisChanged
import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.FILE_LIMIT
import com.aicode.feature.agent.domain.analysis.analysisBytes
import com.aicode.feature.agent.domain.analysis.workspaceFile
import com.aicode.feature.agent.domain.checkpoint.CheckpointManager
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AbstractContextualTool
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.agent.domain.tool.engineeringWrites
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.RootRead
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal const val HOME = WorkspacePathMapper.CONTAINER_ROOT
internal typealias Args = Map<String, JsonElement>
internal fun Args.string(key: String): String = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException(key)
internal fun Args.optional(key: String) = if (key in this) string(key) else null
internal fun Args.number(key: String, default: Int, range: IntRange): Int {
    if (key !in this) return default
    return (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in range } ?: throw IllegalArgumentException(key)
}
internal fun Args.flag(key: String): Boolean = if (key !in this) false else
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: throw IllegalArgumentException(key)
internal fun Args.paths(): List<String> {
    val entries = get("paths") as? JsonArray ?: throw IllegalArgumentException()
    require(entries.size in 1..32)
    return entries.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(::workspaceFile) ?: throw IllegalArgumentException() }.distinct()
}
internal class EngineeringSession(
    val files: FileAccessProvider, val root: RootRead, val context: AgentContext, val ref: WorkspaceRef,
    val identity: String, val checkpoint: () -> Unit, private val checkSource: () -> Unit = checkpoint,
) {
    fun checkPath(path: String, restoring: Boolean = false) {
        require(workspaceFile(path))
        if (restoring) checkSource() else checkpoint()
        require(files.resolvePath(path) == files.resolvePath(HOME).trimEnd('/') + path.removePrefix(HOME))
    }
    fun read(path: String, limit: Long = FILE_LIMIT): String {
        checkPath(path)
        return root.analysisBytes(path, limit, checkpoint).decodeToString(throwOnInvalidSequence = true).also { require('\u0000' !in it) }
    }
}

private fun parametersFor(name: String) = buildMap<String, ToolParameter> {
    fun text(key: String, help: String, required: Boolean = false) { put(key, ToolParameter(key, ParameterType.STRING, help, required)) }
    fun number(key: String, help: String, required: Boolean = false) { put(key, ToolParameter(key, ParameterType.INTEGER, help, required)) }
    fun flag(key: String, help: String) { put(key, ToolParameter(key, ParameterType.BOOLEAN, help, false)) }
    fun array(key: String, help: String, required: Boolean = true) { put(key, ToolParameter(key, ParameterType.ARRAY, help, required)) }
    when (name) {
        "gitDiff" -> {
            text("path", "Optional literal file under ~/workspace. Defaults to tracked changes at workspace root.")
            flag("staged", "Compare the index to HEAD. Default compares worktree to index.")
            number("hunk", "Only this 1-based hunk within the filtered diff.")
        }
        "androidEnv" -> text("path", "Module build.gradle or build.gradle.kts under ~/workspace. Defaults to app or root.")
        "runTests" -> {
            text("task", "Exact Gradle JVM test task including module, such as :app:testUniversalDebugUnitTest.", true)
            array("tests", "Optional fully qualified test classes or class.method selectors. No shell syntax.", false)
            number("timeout", "Seconds, 1..1800, default 600.")
        }
        "verifyChanges" -> {
            array("paths", "Changed workspace files to compare against the evidence.")
            text("buildLog", "Saved Gradle log file under ~/workspace.")
            text("testReport", "Saved JUnit XML report file under ~/workspace.")
        }
        "batchEdit" -> put("edits", ToolParameter("edits", ParameterType.ARRAY, "Ordered exact replacements on existing workspace files. Up to 32 edits.", itemsSchema = mapOf(
            "type" to "object", "required" to listOf("path", "old_string", "new_string"),
            "properties" to mapOf("path" to mapOf("type" to "string"), "old_string" to mapOf("type" to "string"),
                "new_string" to mapOf("type" to "string"), "replace_all" to mapOf("type" to "boolean")))))
        "structuredEdit" -> {
            text("path", "Existing JSON, XML, YAML or TOML workspace file.", true)
            array("fields", "Field path segments. Use array indices from 0, XML roots and tags such as resources, string[name=title] or @attr.")
            text("value", "New scalar text. Existing string, number or boolean type is preserved.", true)
        }
        "renameSymbol" -> {
            text("path", "Kotlin or Java file containing the declaration.", true)
            number("line", "1-based declaration name line.", true)
            text("symbol", "Existing simple name.", true)
            text("newName", "New simple identifier.", true)
        }
        "symbolIndex", "composeTree", "roomSchema", "testSelector" -> {
            text("path", "Kotlin/Java scan root, default ~/workspace.")
            if (name == "testSelector") array("paths", "Changed source files inside path.")
            else text("symbol", "Optional exact declaration name filter.")
            if (name == "composeTree") number("depth", "Maximum expansion depth, 1..8, default 4.")
        }
    }
    if (name in engineeringWrites) {
        flag("apply", "Default false returns a preview. Set true only after readFile on all targets and reviewing the preview.")
        text("previewSha256", "Required on apply. Copy previewSha256 with exactly the same input.")
    }
    if (name in setOf("gitDiff", "gitStatus", "symbolIndex", "composeTree", "roomSchema", "testSelector")) {
        number("offset", "Copy nextOffset for the next page.")
        number("limit", "Items per page, 1..100.")
        text("expectedSha256", "Copy sha256 for offset > 0. Keep the same tool, workspace and filters; restart at offset 0 if they change.")
    }
}

internal val descriptions = linkedMapOf(
    "gitStatus" to "Read branch and staged, unstaged and untracked changes at the workspace Git root.",
    "gitDiff" to "Read a bounded, redacted Git patch with files, hunk numbers and line positions.",
    "androidEnv" to "Check Android build prerequisites and installed versions without installing or starting Gradle.",
    "batchEdit" to "Preview and apply multiple exact file edits with version checks and recovery reporting.",
    "structuredEdit" to "Precisely update one existing scalar in JSON, XML, YAML or TOML. Preview first.",
    "testSelector" to "Suggest Kotlin/Java tests based on changed files, declarations and references. Heuristic only.",
    "runTests" to "Execute an explicit Gradle test task in the trusted workspace with optional class or method filters. Runs project code.",
    "verifyChanges" to "Assess changed files against saved build and test evidence. Missing or stale reports cannot establish success.",
    "symbolIndex" to "List indexed Kotlin and Java declarations, owners, positions and file fingerprints with incremental reuse.",
    "renameSymbol" to "Preview and apply a conservative symbol rename across the workspace. Ambiguous references prevent writes.",
    "composeTree" to "Trace static calls between Compose functions. Use symbol to choose the root. Candidate edges only.",
    "roomSchema" to "Extract Room entities, columns, DAOs, database versions and migration candidates from source.",
)

class EngineeringTools @Inject internal constructor(
    @param:ApplicationContext private val app: Context,
    private val workspaces: WorkspaceRepository,
    private val reader: WorkspaceRootRead,
    private val engine: CommandEngine,
    lock: WorkspaceFileLock,
    versions: FileVersionRegistry,
    snapshots: CheckpointManager,
) {
    private val index = SymbolIndex()
    private val writer = ChangeWriter(lock, versions, snapshots::beforeFileModified)
    private val scanGate = Mutex()
    val tools: List<AgentTool> = descriptions.map { (name, description) -> Tool(name, description) }

    private inner class Tool(override val name: String, override val description: String) : AbstractContextualTool() {
        override val parameters = parametersFor(name)
        override val capabilities = when {
            name in engineeringWrites -> setOf(ToolCapability.READ_WORKSPACE, ToolCapability.WRITE_WORKSPACE)
            name in commandTools -> setOf(ToolCapability.READ_WORKSPACE, ToolCapability.EXECUTE_COMMANDS)
            else -> setOf(ToolCapability.READ_WORKSPACE)
        }
        override val permissionPolicy = if (name in engineeringWrites || name in commandTools) ToolPermissionPolicy.ASK else ToolPermissionPolicy.AUTO_APPROVE

        override suspend fun executeWithContext(args: Args, context: AgentContext): ToolResult = withContext(Dispatchers.IO) {
            val execution = coroutineContext[WorkspaceExecutionContext]
            val ref = execution?.workspaceRef
            val workspace = workspaces.selection.value.workspace
            if (execution == null || ref == null || ref.backendKind == WorkspaceRef.BackendKind.PLUGIN || ref != workspaces.currentWorkspaceRef() ||
                workspace?.available != true || (name == "gitStatus" || name == "gitDiff") && !workspace.canGit) {
                return@withContext error(R.string.tool_analysis_workspace, "ANALYSIS_WORKSPACE_UNAVAILABLE")
            }
            val checkSource = {
                execution.checkCurrent()
                if (ref != workspaces.currentWorkspaceRef() || workspace !== workspaces.selection.value.workspace) throw CancellationException("Workspace changed")
            }
            val checkpoint = { coroutineContext.ensureActive(); checkSource() }
            try {
                require(args.keys.all { it in parameters } && parameters.values.none { it.required && it.name !in args })
                checkpoint()
                val root = reader.capture(HOME, execution, coroutineContext, retainDirectoryWorker = false)
                val session = EngineeringSession(execution.fileAccess, root, context, ref, execution.fileCacheIdentity, checkpoint, checkSource)
                val result = when (name) {
                    in commandTools -> session.command(name, args, engine, workspace.path)
                    "verifyChanges" -> session.verify(args)
                    in engineeringWrites -> scanGate.withLock { writer.execute(session, name, args) }
                    else -> scanGate.withLock { ToolResult.Success(index.query(session, name, args)) }
                }
                root.checkCurrent()
                checkpoint()
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: LocalRuntimeAuthorizationRequired) {
                throw e
            } catch (_: AnalysisChanged) {
                error(R.string.tool_analysis_changed, "ANALYSIS_SOURCE_CHANGED")
            } catch (_: AnalysisLimit) {
                error(R.string.tool_analysis_limit, "ANALYSIS_LIMIT")
            } catch (_: IllegalArgumentException) {
                error(R.string.tool_engineering_args, "INVALID_ARGUMENTS")
            } catch (_: Exception) {
                error(R.string.tool_engineering_failed, "ENGINEERING_FAILED")
            }
        }
    }
    private fun error(id: Int, code: String) = ToolResult.Error(app.getString(id), code)
}
