package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginPackageReader
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginManifestParser
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred

sealed interface PluginDependencyResult {
    data class Ready(val hash: String) : PluginDependencyResult
    data class MissingRuntime(val message: String) : PluginDependencyResult
    data class Failed(val message: String, val code: String? = null) : PluginDependencyResult
}

data class PluginDependencyRequest(
    val requestId: String,
    val pluginId: String,
    val installRevision: String,
    val activationEpoch: Long,
    val inputDigest: String,
    val tool: String,
    val expiresAt: Long
)

@Singleton
class PluginDependencyPreparer internal constructor(
    private val pluginManager: PluginManager,
    private val runtimeManager: PluginRuntimeManager,
    private val launches: PluginLaunchCaptureFactory?,
    private val clock: () -> Long
) {
    @Inject constructor(pluginManager: PluginManager, runtimeManager: PluginRuntimeManager, launches: PluginLaunchCaptureFactory) :
        this(pluginManager, runtimeManager, launches, System::currentTimeMillis)

    constructor(pluginManager: PluginManager, runtimeManager: PluginRuntimeManager) :
        this(pluginManager, runtimeManager, null, System::currentTimeMillis)

    internal constructor(pluginManager: PluginManager, runtimeManager: PluginRuntimeManager, clock: () -> Long) :
        this(pluginManager, runtimeManager, null, clock)

    private class Lease(private val expiresAt: Long, private val clock: () -> Long) {
        private enum class State { PENDING, IN_USE, CLOSED }
        @Volatile private var state = State.PENDING

        fun checkCurrent() {
            val current = state
            if (current == State.CLOSED || current == State.PENDING && clock() >= expiresAt) {
                throw CancellationException("Dependency preparation source expired")
            }
        }

        fun consume() { state = State.IN_USE }
        fun close() { state = State.CLOSED }
    }

    private class Pending(val request: PluginDependencyRequest, val target: PluginDependencyTarget,
        val capture: PluginCapture, val lease: Lease)
    private val lock = Any()
    private var describing = 0
    private val requests = mutableMapOf<String, Pending>()
    private val confirmations = mutableMapOf<String, Pending>()

    suspend fun describe(capture: PluginCapture): PluginDependencyRequest? = withContext(Dispatchers.IO) {
        capture.checkCurrent()
        if (capture.content.runtime?.dependencies == null) return@withContext null
        if (capture.cleanup) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "An active plugin is required to prepare dependencies")
        val inputs = PluginDependencyImage.inputs(capture)
        val request = PluginDependencyRequest(UUID.randomUUID().toString(), capture.id, capture.installRevision,
            capture.activationEpoch, inputs.digest, inputs.tool, clock() + 5 * 60_000)
        val lease = Lease(request.expiresAt, clock)
        synchronized(lock) {
            prune()
            if (requests.size + confirmations.size + describing >= 32) throw PluginProcessException("PLUGIN_DEPENDENCY_BUSY", "Dependency confirmation limit reached")
            describing++
        }
        try {
            val source = launches?.captureDependencySource(capture, request, lease::checkCurrent)
            val target = runtimeManager.captureDependencyTarget(source)
            capture.checkCurrent()
            currentCoroutineContext().ensureActive()
            lease.checkCurrent()
            synchronized(lock) { requests[request.requestId] = Pending(request, target, capture, lease) }
            request
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        } finally {
            synchronized(lock) { describing-- }
        }
    }

    fun confirm(request: PluginDependencyRequest): String = synchronized(lock) {
        prune()
        val pending = requests.remove(request.requestId)
        try {
            if (pending == null || pending.request != request || request.expiresAt <= clock()) {
                throw PluginProcessException("PLUGIN_CONFIRMATION_REQUIRED", "A current native dependency confirmation is required")
            }
            pending.capture.checkActive()
            pending.target.source?.snapshot?.checkCurrent()
            UUID.randomUUID().toString().also { confirmations[it] = pending }
        } catch (failure: Throwable) {
            pending?.lease?.close()
            throw failure
        }
    }

    suspend fun prepareDependencies(
        capture: PluginCapture,
        confirmedToken: String,
        expectedDigest: String
    ): PluginDependencyResult = withContext(Dispatchers.IO) {
        val pending = synchronized(lock) { prune(); confirmations.remove(confirmedToken) }
        if (pending == null || pending.request.expiresAt <= clock() || capture.cleanup ||
            pending.capture.contentHash != capture.contentHash || pending.capture.installDir != capture.installDir ||
            pending.request.pluginId != capture.id || pending.request.installRevision != capture.installRevision ||
            pending.request.activationEpoch != capture.activationEpoch || pending.request.inputDigest != expectedDigest) {
            pending?.lease?.close()
            return@withContext PluginDependencyResult.Failed("A current one-use native dependency confirmation is required", "PLUGIN_CONFIRMATION_REQUIRED")
        }
        pending.lease.consume()
        try {
            runtimeManager.withDependencyPreparation(capture, pending.target) {
                if (pending.request.expiresAt <= clock()) {
                    return@withDependencyPreparation PluginDependencyResult.Failed("Dependency confirmation expired while waiting", "PLUGIN_CONFIRMATION_REQUIRED")
                }
                checkCurrent()
                val dependency = capture.content.runtime?.dependencies
                    ?: return@withDependencyPreparation PluginDependencyResult.Failed("Dependency declaration changed", "PLUGIN_DEPENDENCY_CHANGED")
                val inputs = PluginDependencyImage.inputs(capture)
                if (inputs.digest != expectedDigest) {
                    return@withDependencyPreparation PluginDependencyResult.Failed("Dependency inputs changed; confirm the new request", "PLUGIN_DEPENDENCY_CHANGED")
                }
                val store = PluginDependencyStore(pluginManager.dependencyCacheDirectory(capture))
                if (pluginManager.areDependenciesPrepared(capture)) {
                    val selected = store.verify(capture, pluginManager.dependencyDirectory(capture))
                    checkCurrent()
                    if (selected.target == pending.target.fingerprint) {
                        return@withDependencyPreparation PluginDependencyResult.Ready(dependency.sha256)
                    }
                }
                val key = store.key(capture, inputs, pending.target)
                val generation = store.find(key, inputs, pending.target) ?: store.create(key, inputs)
                try {
                    if (!generation.complete) {
                        store.prepareInstallInputs(capture, generation, inputs)
                        checkCurrent()
                        val directory = if (generation.shared) generation.directory else generation.image(capture)
                        val command = if (inputs.tool == "npm") {
                            listOf("npm") + if (inputs.hasLock) {
                                listOf("ci", "--no-audit", "--no-fund")
                            } else listOf("install", "--no-audit", "--no-fund", "--package-lock=false")
                        } else {
                            listOf("python3", "-m", "pip", "install", "--disable-pip-version-check", "--no-input", "--target",
                                containerPath(generation.output("pip")), "-r", inputs.relativeFile)
                        }
                        val result = run(directory, command, inputs.tool)
                        checkCurrent()
                        if (result != 0) return@withDependencyPreparation PluginDependencyResult.Failed(
                            "Dependency preparation failed (exit $result)", "PLUGIN_DEPENDENCY_FAILED")
                        if (PluginDependencyImage.inputs(capture).digest != expectedDigest) {
                            return@withDependencyPreparation PluginDependencyResult.Failed(
                                "Dependency inputs changed during preparation", "PLUGIN_DEPENDENCY_CHANGED")
                        }
                        store.complete(capture, generation, inputs, pending.target)
                    }
                    checkCurrent()
                    val selection = store.bind(capture, generation, inputs, pending.target)
                    checkCurrent()
                    val preparationContext = currentCoroutineContext()
                    preparationContext.ensureActive()
                    when (pluginManager.markDependenciesPrepared(capture, dependency.sha256, selection.bindingHash) {
                        preparationContext.ensureActive()
                        checkCurrent()
                        store.verify(capture, selection.directory, pending.target.fingerprint)
                        checkCurrent()
                    }) {
                        is PluginOperationResult.Failure -> PluginDependencyResult.Failed(
                            "Plugin changed before dependency preparation completed", "PLUGIN_DEPENDENCY_CHANGED")
                        PluginOperationResult.Success -> PluginDependencyResult.Ready(dependency.sha256)
                    }
                } finally {
                    if (cleanupVerified) runCatching { store.discardIncomplete(generation) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ContainerNotInitializedException) {
            PluginDependencyResult.Failed(error.message.orEmpty(), ContainerNotInitializedException.CODE)
        } catch (error: PluginProcessException) {
            if (error.code == "PLUGIN_RUNTIME_MISSING") {
                PluginDependencyResult.MissingRuntime("A required command was not found in the selected local container")
            } else PluginDependencyResult.Failed(error.message.take(240), error.code)
        } catch (error: PluginHostException) {
            PluginDependencyResult.Failed(error.message.orEmpty().take(240), error.code)
        } catch (_: Exception) {
            PluginDependencyResult.Failed("Dependency preparation failed; review the local runtime and confirm again", "PLUGIN_DEPENDENCY_FAILED")
        } finally {
            pending.lease.close()
        }
    }

    private fun prune() {
        val now = clock()
        fun expired(pending: Pending): Boolean {
            if (pending.request.expiresAt > now) return false
            pending.lease.close()
            return true
        }
        requests.values.removeAll(::expired)
        confirmations.values.removeAll(::expired)
    }
}

internal object PluginDependencyImage {
    private val packageLimits = PluginPackageReader.Limits()
    data class Inputs(val digest: String, val tool: String, val relativeFile: String, val hasLock: Boolean, val shared: Boolean)

    fun inputs(capture: PluginCapture): Inputs {
        val dependency = capture.content.runtime?.dependencies
            ?: throw PluginProcessException("PLUGIN_DEPENDENCY_CHANGED", "Plugin has no dependency declaration")
        val relative = capture.installDir.toPath().relativize(dependency.file.toPath()).joinToString("/")
        val bytes = PluginFiles.readRegular(capture.installDir, relative, 4 * 1024 * 1024)
        if (PluginFiles.sha256(bytes) != dependency.sha256) throw PluginProcessException("PLUGIN_DEPENDENCY_CHANGED", "Dependency input changed")
        if (dependency.tool == "npm" && relative != "package.json") {
            throw PluginProcessException("PLUGIN_DEPENDENCY_INPUT", "npm dependencies must declare the package-root package.json")
        }
        if (dependency.tool !in setOf("npm", "pip")) throw PluginProcessException("PLUGIN_DEPENDENCY_TOOL", "Unsupported dependency tool")
        val hasLock = dependency.tool == "npm" && capture.record.fileHashes.containsKey("package-lock.json")
        val lockBytes = if (hasLock) PluginFiles.readRegular(capture.installDir, "package-lock.json", 4 * 1024 * 1024).also {
            if (PluginFiles.sha256(it) != capture.record.fileHashes.getValue("package-lock.json")) {
                throw PluginProcessException("PLUGIN_DEPENDENCY_CHANGED", "Dependency lock changed")
            }
        } else null
        val shared = capture.manifest.runtime?.command == null && if (dependency.tool == "npm") {
            ordinaryNpm(capture, bytes, lockBytes)
        } else ordinaryPip(capture, PluginFiles.utf8(bytes))
        val digest = PluginFiles.sha256(buildString {
            append("plugin-dependency-inputs-v2\n").append(dependency.tool).append('\n')
            append(if (shared) "declaration" else capture.contentHash).append('\n')
            append(relative).append(':').append(dependency.sha256).append('\n')
            if (hasLock) append("package-lock.json:").append(capture.record.fileHashes.getValue("package-lock.json")).append('\n')
        }.toByteArray(Charsets.UTF_8))
        return Inputs(digest, dependency.tool, relative, hasLock, shared)
    }

    private fun ordinaryNpm(capture: PluginCapture, bytes: ByteArray, lock: ByteArray?): Boolean {
        if (capture.record.fileHashes.keys.any { it.substringAfterLast('/') in setOf(".npmrc", "npm-shrinkwrap.json", "binding.gyp") ||
                it.split('/').contains("node_modules") }) return false
        fun ordinary(element: JsonElement, dependencyValues: Boolean = false): Boolean = when (element) {
            is JsonObject -> element.all { (key, value) ->
                key !in setOf("scripts", "workspaces", "bundleDependencies", "bundledDependencies", "config") &&
                    !(key in setOf("link", "hasInstallScript") && (value as? JsonPrimitive)?.content != "false") &&
                    (key !in setOf("resolved", "version") || value !is JsonPrimitive ||
                        (!value.content.contains(Regex("(?i)(file:|link:|git[+:]|workspace:|https?://(?![^/]+/))")) &&
                            !value.content.startsWith("/") && !value.content.startsWith("."))) &&
                    ordinary(value, key in setOf("dependencies", "devDependencies", "optionalDependencies", "peerDependencies", "overrides", "resolutions") || dependencyValues)
            }
            is JsonArray -> element.all { ordinary(it, dependencyValues) }
            is JsonPrimitive -> !dependencyValues || element.content.matches(Regex("[A-Za-z0-9*^~<>=| .+!_-]+"))
        }
        return try {
            val pkg = PluginJson.parse(PluginFiles.utf8(bytes)) as? JsonObject ?: return false
            ordinary(pkg) && (lock == null || ordinary(PluginJson.parse(PluginFiles.utf8(lock))))
        } catch (_: Exception) { false }
    }

    private fun ordinaryPip(capture: PluginCapture, text: String): Boolean = text.lineSequence().all { line ->
        val requirement = line.substringBefore(" #").trim()
        val token = requirement.takeWhile { it.isLetterOrDigit() || it in "._-" }
        val packaged = capture.record.fileHashes.keys.any { it == token || it.startsWith("$token/") }
        val archive = listOf(".whl", ".zip", ".tgz", ".tar", ".tar.gz", ".tar.bz2", ".tar.xz", ".tbz2", ".txz")
            .any { requirement.substringBefore(';').trim().endsWith(it, ignoreCase = true) }
        requirement.isEmpty() || requirement.startsWith('#') || !packaged && !archive &&
            requirement.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*(\\[[A-Za-z0-9,._-]+])?\\s*([<>=!~].*)?(\\s*;.*)?")) &&
                requirement.none { it in "@/\\\\" } && !requirement.contains(Regex("\\s-")) && !requirement.contains("${'$'}{")
    }

    fun copy(capture: PluginCapture, directory: File): File {
        capture.checkCurrent()
        val image = File(directory, "image")
        return copyTo(capture, image)
    }

    fun copyTo(capture: PluginCapture, image: File): File {
        capture.checkCurrent()
        if (Files.exists(image.toPath(), NOFOLLOW_LINKS)) {
            throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Plugin image destination already exists")
        }
        PluginFiles.ensureDirectory(image)
        return copyFiles(capture, image)
    }

    fun copyFiles(capture: PluginCapture, image: File): File {
        PluginFiles.checkDirectoryChain(image.absoluteFile.toPath().normalize())
        var total = 0L
        if (capture.record.fileHashes.size > packageLimits.maxEntries) throw PluginProcessException("PLUGIN_IMAGE_LIMIT", "Plugin image entry limit reached")
        capture.record.fileHashes.forEach { (relative, expected) ->
            capture.checkActive()
            val bytes = PluginFiles.readRegular(capture.installDir, relative, packageLimits.maxEntryBytes.toInt())
            total += bytes.size
            if (total > packageLimits.maxTotalBytes || PluginFiles.sha256(bytes) != expected) {
                throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Plugin image source changed or exceeded the byte limit")
            }
            val target = File(image, relative)
            PluginFiles.ensureDirectory(target.parentFile)
            Files.newOutputStream(target.toPath(), CREATE_NEW, WRITE).use { it.write(bytes) }
        }
        capture.checkCurrent()
        checkFiles(capture, image)
        return image
    }

    fun verify(capture: PluginCapture, directory: File): File {
        if (directory.parentFile?.name != "bindings") {
            throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "A current dependency binding is required")
        }
        return PluginDependencyStore(directory.parentFile.parentFile).verify(capture, directory).image
    }

    fun checkFiles(capture: PluginCapture, image: File, allowNpmOutput: Boolean = true) {
        PluginFiles.checkDirectoryChain(image.absoluteFile.toPath().normalize())
        var total = 0L
        if (capture.record.fileHashes.size > packageLimits.maxEntries) throw PluginProcessException("PLUGIN_IMAGE_LIMIT", "Plugin image entry limit reached")
        capture.record.fileHashes.forEach { (relative, expected) ->
            capture.checkActive()
            val bytes = PluginFiles.readRegular(image, relative, packageLimits.maxEntryBytes.toInt())
            total += bytes.size
            if (total > packageLimits.maxTotalBytes || PluginFiles.sha256(bytes) != expected) {
                throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Plugin image file changed; reinstall the plugin")
            }
        }
        val expected = capture.record.fileHashes.keys
        val npm = allowNpmOutput && capture.content.runtime?.dependencies?.tool == "npm"
        var entries = 0
        val maximumNodes = packageLimits.maxEntries * PluginManifestParser.MAX_PATH_DEPTH + 2
        Files.walkFileTree(image.toPath(), object : SimpleFileVisitor<Path>() {
            private fun relative(path: Path) = image.toPath().relativize(path).joinToString("/")
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                capture.checkActive()
                if (++entries > maximumNodes) throw PluginProcessException("PLUGIN_IMAGE_LIMIT", "Plugin image entry limit reached")
                if (dir == image.toPath()) return FileVisitResult.CONTINUE
                val name = relative(dir)
                if (npm && name == "node_modules") return FileVisitResult.SKIP_SUBTREE
                if (expected.none { it.startsWith("$name/") }) {
                    throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Plugin image contains an undeclared directory")
                }
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                capture.checkActive()
                if (++entries > maximumNodes) throw PluginProcessException("PLUGIN_IMAGE_LIMIT", "Plugin image entry limit reached")
                val name = relative(file)
                if (name !in expected || attrs.isSymbolicLink || !attrs.isRegularFile) {
                    throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Plugin image contains an undeclared file")
                }
                return FileVisitResult.CONTINUE
            }
        })
    }
}

internal class PluginPreparationProcess(
    private val start: suspend () -> Process,
    private val checkCurrent: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onClosed: () -> Unit,
    private val verifyLauncher: (java.io.InputStream) -> Unit = {},
    private val onCleanup: (LocalRuntimeCleanup) -> Unit = {}
) : PluginOwnedProcess {
    private val lock = Any()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val stopped = CompletableDeferred<LocalRuntimeCleanup>()
    private var process: Process? = null
    private var closed = false
    @Volatile private var disposalVerified = true
    @Volatile var cleanupVerified = false
        private set

    suspend fun run(): Int {
        try {
            return withTimeoutOrNull(10 * 60_000L) {
                scope.async {
                    var acquired: Process? = null
                    try {
                        synchronized(lock) { if (closed) throw CancellationException("Dependency preparation closed") }
                        currentCoroutineContext().ensureActive()
                        checkCurrent()
                        val target = start()
                        acquired = target
                        currentCoroutineContext().ensureActive()
                        checkCurrent()
                        synchronized(lock) {
                            if (closed) throw CancellationException("Dependency preparation closed")
                            process = target
                            acquired = null
                        }
                        target.outputStream.close()
                        coroutineScope {
                            val output = async {
                                val stdout = target.inputStream
                                verifyLauncher(stdout)
                                drain(stdout, PLUGIN_MAX_OUTPUT_BYTES)
                            }
                            val errors = async { drain(target.errorStream, PLUGIN_MAX_STDERR_BYTES) }
                            try {
                                while (!target.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                                    currentCoroutineContext().ensureActive()
                                    checkCurrent()
                                    delay(10)
                                }
                                output.await()
                                errors.await()
                                checkCurrent()
                                target.exitValue()
                            } catch (error: Exception) {
                                // A failed drain must close the process before structured children can join a blocked peer stream.
                                withContext(NonCancellable) { dispose(target) }
                                throw error
                            }
                        }
                    } finally {
                        acquired?.let { withContext(NonCancellable) { dispose(it) } }
                    }
                }.await()
            } ?: throw PluginProcessException("PLUGIN_TIMEOUT", "Dependency preparation timed out")
        } finally {
            close()
            val stopped = withContext(NonCancellable) {
                withTimeoutOrNull(5_000) { awaitClosed(); true } ?: false
            }
            if (!stopped || !cleanupVerified) {
                throw PluginProcessException("PLUGIN_BUSY", "Dependency process shutdown could not be verified")
            }
        }
    }

    private suspend fun drain(input: java.io.InputStream, maximum: Long) {
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            checkCurrent()
            val count = input.read(buffer)
            checkCurrent()
            if (count < 0) return
            if (count == 0) throw PluginProcessException("PLUGIN_STREAM_STALLED", "Dependency process stream made no progress")
            total += count
            if (total > maximum) throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "Dependency output exceeded the byte limit")
        }
    }

    override fun close() {
        synchronized(lock) { if (closed) return; closed = true }
        scope.launch {
            val self = currentCoroutineContext()[Job]
            val children = owner.children.filter { it !== self }.toList()
            children.forEach { it.cancel() }
            synchronized(lock) { process }?.let { dispose(it) }
            children.joinAll()
            synchronized(lock) { process = null }
            cleanupVerified = disposalVerified
            val result = if (cleanupVerified) LocalRuntimeCleanup.VERIFIED else LocalRuntimeCleanup.UNKNOWN
            try { onCleanup(result) } finally {
                try { onClosed() } finally { stopped.complete(result); owner.cancel() }
            }
        }
    }

    override suspend fun awaitClosed(): LocalRuntimeCleanup = stopped.await()

    private suspend fun dispose(target: Process) {
        if (target is LocalRuntimeProcess) {
            runCatching { target.stop() }
            runCatching { target.outputStream.close() }
            runCatching { target.inputStream.close() }
            runCatching { target.errorStream.close() }
            val result = runCatching { withTimeoutOrNull(10_000L) { target.awaitCleanup() } }.getOrNull()
            if (result != LocalRuntimeCleanup.VERIFIED) disposalVerified = false
            return
        }
        runCatching { target.destroy() }
        runCatching { if (target.isAlive) target.destroyForcibly() }
        runCatching { target.outputStream.close() }
        runCatching { target.inputStream.close() }
        runCatching { target.errorStream.close() }
        while (runCatching { target.isAlive }.getOrDefault(true)) {
            runCatching { target.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS) }
            if (runCatching { target.isAlive }.getOrDefault(true)) delay(250)
        }
    }
}
