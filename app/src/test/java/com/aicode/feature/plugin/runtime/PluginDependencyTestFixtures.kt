package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginInstallOrigin
import com.aicode.feature.plugin.domain.PluginPreviewResult
import com.aicode.feature.plugin.domain.PluginInstallResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.plugin.data.PluginFiles
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers

internal class PluginDependencyTestFixture(root: File) {
    val registryFile = File(root, "registry.json")
    val manager = PluginManager(File(root, "plugins"), registryFile)
    val launches = CopyOnWriteArrayList<PluginLocalLaunch>()
    var now = 1_000L
    private val selectionRevision = java.util.concurrent.atomic.AtomicLong()
    val rootfs = File(root, "local-rootfs").apply { mkdirs(); File(this, ".installed").writeText("fixture-install-1") }
    @Volatile var localProfile = ContainerProfile.BUILTIN_ALPINE
        set(value) { field = value; selectionRevision.incrementAndGet() }
    var onStart: (PluginLocalLaunch) -> Process = { DependencyFakeProcess() }
    var onTargetCheck: () -> Unit = {}
    private val factory = object : PluginRuntimeProcessFactory {
        override suspend fun captureProfile() = localProfile
        override suspend fun captureDependencyTarget(profile: ContainerProfile?, capture: LocalRuntimeCapture?): PluginDependencyTarget {
            val frozen = localProfile
            val revision = selectionRevision.get()
            if (profile != null && profile != frozen) throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "profile changed")
            if (frozen.isChroot && capture == null) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "missing captured source")
            val identity = PluginDependencyTarget.rootfsIdentity(rootfs, ".installed")
            return PluginDependencyTarget(frozen, identity) {
                if (localProfile != frozen || selectionRevision.get() != revision ||
                    PluginDependencyTarget.rootfsIdentity(rootfs, ".installed") != identity) {
                    throw PluginProcessException("PLUGIN_DEPENDENCY_TARGET_CHANGED", "container changed")
                }
                capture?.checkCurrent()
                onTargetCheck()
            }
        }
        override fun containerPath(file: File) = file.path
        override suspend fun start(launch: PluginLocalLaunch): Process {
            launches += launch
            return onStart(launch)
        }
    }
    val runtime = PluginRuntimeManager(manager, factory, Dispatchers.IO)
    val preparer = PluginDependencyPreparer(manager, runtime) { now }

    suspend fun install(
        tool: String = "npm",
        version: String = "1.0.0",
        lock: Boolean = false,
        input: String = if (tool == "npm") "package.json" else "requirements.txt",
        entry: String = if (tool == "npm") "src/main.cjs" else "src/main.py",
        extra: Map<String, String> = emptyMap(),
        command: List<String>? = null,
        source: PluginInstallOrigin = PluginInstallOrigin(),
        repository: String = "https://example.com/sample/plugin"
    ): PluginCapture {
        val type = if (tool == "npm") "javascript" else "python"
        val baseManifest = PluginCoreFixtures.manifest(
            runtime = """{"type":"$type","entry":"$entry","dependencies":{"tool":"$tool","file":"$input"}${command?.let { ",\"command\":" + JsonArray(it.map(::JsonPrimitive)) }.orEmpty()}}""",
            version = version
        )
        val manifest = PluginCoreFixtures.replaceField(baseManifest, "repository", JsonPrimitive(repository))
        val files = linkedMapOf(
            input to if (tool == "npm") """{"name":"fixture-dependencies","version":"1.0.0","dependencies":{"fixture-dep":"1.0.0"}}""" else "fixture-dep==1.0.0\n",
            "src/main.cjs" to "const value = require('fixture-dep'); module.exports = value;",
            "src/main.mjs" to "import value from 'fixture-dep'; export default value;",
            "src/main.py" to "import fixture_dep\n"
        )
        if (lock) files["package-lock.json"] = """{"name":"fixture-dependencies","version":"1.0.0","lockfileVersion":3,"packages":{}}"""
        files.putAll(extra)
        val archive = PluginCoreFixtures.archive(manifest, files.map { (name, content) -> name to content.toByteArray() })
        val preview = (manager.preview(archive.inputStream(), source) as PluginPreviewResult.Success).preview
        check(manager.install(preview.token) is PluginInstallResult.Success)
        return PluginCoreFixtures.activate(manager)
    }

    suspend fun prepare(capture: PluginCapture): PluginDependencyResult {
        val request = requireNotNull(preparer.describe(capture))
        return preparer.prepareDependencies(capture, preparer.confirm(request), request.inputDigest)
    }

    fun selection(capture: PluginCapture): PluginDependencyStore.Selection =
        PluginDependencyStore(manager.dependencyCacheDirectory(capture)).verify(capture, manager.dependencyDirectory(capture))

    suspend fun close() {
        runtime.close()
        runtime.awaitClosed()
    }
}

internal class DependencyFakeProcess(
    private val exitCode: Int = 0,
    private val stdout: InputStream = byteArrayOf().inputStream(),
    private val stderr: InputStream = byteArrayOf().inputStream(),
    initiallyAlive: Boolean = false
) : Process() {
    private val alive = AtomicBoolean(initiallyAlive)
    val destroyed = CountDownLatch(1)
    val waiting = CountDownLatch(1)
    val inputClosed = AtomicBoolean()
    private val stdin = object : ByteArrayOutputStream() {
        override fun close() { inputClosed.set(true); super.close() }
    }
    override fun getOutputStream() = stdin
    override fun getInputStream() = stdout
    override fun getErrorStream() = stderr
    override fun isAlive() = alive.get()
    override fun waitFor(): Int {
        if (alive.get()) check(destroyed.await(10, TimeUnit.SECONDS))
        return exitCode
    }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waiting.countDown()
        return !alive.get() || destroyed.await(timeout, unit)
    }
    override fun exitValue(): Int {
        if (alive.get()) throw IllegalThreadStateException("still alive")
        return exitCode
    }
    override fun destroy() { alive.set(false); destroyed.countDown() }
    override fun destroyForcibly(): Process { destroy(); return this }
}

internal class DependencyBlockingInput : InputStream() {
    val entered = CountDownLatch(1)
    val closed = CountDownLatch(1)
    override fun read(): Int {
        entered.countDown()
        check(closed.await(10, TimeUnit.SECONDS)) { "stream was not closed" }
        return -1
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = read()
    override fun close() { closed.countDown() }
}

internal class DependencySizedInput(private var remaining: Long) : InputStream() {
    override fun read(): Int = if (remaining-- > 0) 0 else -1
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val count = minOf(remaining, length.toLong()).toInt()
        bytes.fill(0, offset, offset + count)
        remaining -= count
        return count
    }
}
