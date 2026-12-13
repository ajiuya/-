package com.aicode.feature.plugin.runtime

import android.system.Os
import android.system.OsConstants
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.plugin.data.PluginFiles
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.json.Json
import com.aicode.feature.settings.data.repository.ContainerRuntimeProfileSnapshot
import com.aicode.feature.settings.data.repository.ExecutionMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

open class PluginProcessException(val code: String, override val message: String) : Exception(message)

private val launcherCodes = setOf(
    "PLUGIN_RUNTIME_MISSING", "PLUGIN_RUNTIME_UNAVAILABLE", "PLUGIN_START_FAILED", "PLUGIN_DEPENDENCY_TOOL",
    "PLUGIN_EXITED", "PLUGIN_CLEANUP_UNKNOWN"
)
internal val pluginDiagnosticCodes = launcherCodes + setOf("PLUGIN_BUSY", "PLUGIN_TIMEOUT")

internal fun pluginPeerErrorCode(code: String?): String =
    code?.takeIf { it.length in 1..64 && it !in launcherCodes } ?: "PLUGIN_ERROR"

internal class IsolatedPluginTimeout :
    PluginProcessException("PLUGIN_TIMEOUT", "Plugin invocation timed out")

class PluginRequestNotSentException internal constructor() :
    PluginProcessException("PLUGIN_IPC_UNAVAILABLE", "Binary IPC was not negotiated; request was not sent")

class PluginRuntimeContext private constructor(
    val workspacePath: String,
    val sessionId: String?,
    val invocationId: String,
    internal val authorityIdentity: Any,
    internal val allowIdleCallbacks: Boolean,
    internal val sourceIdentity: Any?,
    internal val runtimeOwner: RuntimeOwner?,
    internal val localRuntimeCapture: LocalRuntimeCapture?,
    internal val runtimeProfile: ContainerProfile?,
    internal val nativeLaunchRoot: String?,
    internal val checkProcess: () -> Unit,
    val checkCurrent: () -> Unit
) {
    constructor(workspacePath: String, sessionId: String?, invocationId: String, checkCurrent: () -> Unit) :
        this(workspacePath, sessionId, invocationId, Any(), false, null, null, null, null, null, checkCurrent, checkCurrent)

    internal fun withExecutionSource(source: Any, owner: RuntimeOwner, capture: LocalRuntimeCapture?, profile: ContainerProfile?,
        checkProcess: () -> Unit = this.checkProcess): PluginRuntimeContext {
        require(capture == null || capture.owner == owner)
        return PluginRuntimeContext(workspacePath, sessionId, invocationId, authorityIdentity, allowIdleCallbacks,
            source, owner, capture, profile, nativeLaunchRoot, checkProcess, checkCurrent)
    }

    internal fun withBackgroundAuthority(identity: Any): PluginRuntimeContext =
        PluginRuntimeContext(workspacePath, sessionId, invocationId, identity, allowIdleCallbacks,
            sourceIdentity, runtimeOwner, localRuntimeCapture, runtimeProfile, nativeLaunchRoot, checkProcess, checkCurrent)

    internal fun withIdleCallbacks(): PluginRuntimeContext =
        PluginRuntimeContext(workspacePath, sessionId, invocationId, authorityIdentity, true,
            sourceIdentity, runtimeOwner, localRuntimeCapture, runtimeProfile, nativeLaunchRoot, checkProcess, checkCurrent)

    internal fun withNativeLaunchRoot(root: String): PluginRuntimeContext {
        require(root.isNotBlank())
        return PluginRuntimeContext(workspacePath, sessionId, invocationId, authorityIdentity, allowIdleCallbacks,
            sourceIdentity, runtimeOwner, localRuntimeCapture, runtimeProfile, root, checkProcess, checkCurrent)
    }

    internal fun sharesProcess(other: PluginRuntimeContext): Boolean = authorityIdentity === other.authorityIdentity &&
        sourceIdentity === other.sourceIdentity && runtimeOwner == other.runtimeOwner &&
        localRuntimeCapture === other.localRuntimeCapture && runtimeProfile == other.runtimeProfile &&
        nativeLaunchRoot == other.nativeLaunchRoot && workspacePath == other.workspacePath &&
        sessionId == other.sessionId && allowIdleCallbacks == other.allowIdleCallbacks

    internal fun sharesInvocation(other: PluginRuntimeContext): Boolean = sharesProcess(other) && invocationId == other.invocationId

    internal fun guarded(checkCurrent: () -> Unit): PluginRuntimeContext =
        PluginRuntimeContext(workspacePath, sessionId, invocationId, authorityIdentity, allowIdleCallbacks,
            sourceIdentity, runtimeOwner, localRuntimeCapture, runtimeProfile, nativeLaunchRoot, checkProcess, checkCurrent)
}

internal const val PLUGIN_MAX_PROCESSES = 4
internal const val PLUGIN_MAX_INVOCATIONS = 32
internal const val PLUGIN_MAX_HOST_REQUESTS = 32
internal const val PLUGIN_MAX_LINE_BYTES = 1024 * 1024
internal const val PLUGIN_MAX_OUTPUT_BYTES = 8L * 1024 * 1024
internal const val PLUGIN_MAX_INPUT_BYTES = 16L * 1024 * 1024
internal const val PLUGIN_MAX_STDERR_BYTES = 1024L * 1024

internal class PluginOutputBudget(
    private val maximum: Long = PLUGIN_MAX_OUTPUT_BYTES,
    private val code: String = "PLUGIN_OUTPUT_LIMIT"
) {
    private var total = 0L

    @Synchronized fun checkAvailable(bytes: Int) {
        if (bytes < 0 || total + bytes > maximum) {
            throw PluginProcessException(code, "Plugin I/O exceeded the byte limit")
        }
    }

    @Synchronized fun consume(bytes: Int) { checkAvailable(bytes); total += bytes }
}

internal class PluginRequestBudget(private val maximum: Int) {
    private val count = AtomicInteger()

    fun acquire(): Boolean {
        while (true) {
            val current = count.get()
            if (current >= maximum) return false
            if (count.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        check(count.decrementAndGet() >= 0)
    }
}

internal data class PluginLocalLaunch(
    val profile: ContainerProfile,
    val workingDirectory: String,
    val command: List<String>,
    val environment: Map<String, String>,
    val runtimeOwner: RuntimeOwner? = null,
    val localRuntimeCapture: LocalRuntimeCapture? = null,
    val dependencyTool: String? = null,
    val checkSource: () -> Unit = {}
) {
    init {
        require(profile.mode == ExecutionMode.LOCAL_PROOT)
        require(command.isNotEmpty() && command.first().isNotBlank())
    }

    fun launcherArguments(): List<String> {
        val checkTool = when (dependencyTool) {
            "npm" -> "command -v node >/dev/null 2>&1 || { printf M; exit 127; }; "
            "pip" -> "python3 -m pip --version >/dev/null 2>&1 || { printf T; exit 1; }; "
            null -> ""
            else -> throw PluginProcessException("PLUGIN_DEPENDENCY_TOOL", "Unsupported dependency tool")
        }
        // Consume exactly one shell status byte before any plugin output, including a program's own exit 127.
        val script = "cd -- \"\$1\" || exit 1; shift; command -v \"\$1\" >/dev/null 2>&1 || { printf M; exit 127; }; " +
            checkTool + "printf R && exec \"\$@\""
        return listOf("-c", script, "plugin-launcher", workingDirectory) + command
    }
}

internal interface PluginOwnedProcess {
    fun close()
    suspend fun awaitClosed(): LocalRuntimeCleanup
}

internal class PluginDependencySource(
    val snapshot: ContainerRuntimeProfileSnapshot,
    val launch: PluginLaunchCapture?
) {
    init {
        require(if (snapshot.profile.isChroot) launch?.profile == snapshot.profile else launch == null)
    }
}

internal class PluginDependencyTarget(
    val profile: ContainerProfile,
    val rootIdentity: String,
    val source: PluginDependencySource?,
    val checkCurrent: () -> Unit
) {
    constructor(profile: ContainerProfile, rootIdentity: String, checkCurrent: () -> Unit) :
        this(profile, rootIdentity, null, checkCurrent)

    val fingerprint: String = PluginFiles.sha256((Json.encodeToString(ContainerProfile.serializer(),
        profile.copy(env = profile.env.toSortedMap())) + "\n" + rootIdentity).toByteArray(Charsets.UTF_8))

    companion object {
        fun directoryIdentity(directory: File): String {
            PluginFiles.checkDirectoryChain(directory.absoluteFile.toPath().normalize())
            val attributes = Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.isSymbolicLink) {
                throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Dependency directory identity is unavailable")
            }
            return fileIdentity(directory, attributes, directory = true)
        }

        fun rootfsIdentity(rootfs: File, markerName: String): String {
            val directory = directoryIdentity(rootfs)
            val bytes = PluginFiles.readRegular(rootfs, markerName, 4096)
            val attributes = Files.readAttributes(File(rootfs, markerName).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.isSymbolicLink || directoryIdentity(rootfs) != directory) {
                throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "Container installation identity changed")
            }
            val markerIdentity = fileIdentity(File(rootfs, markerName), attributes, directory = false)
            return PluginFiles.sha256((rootfs.absolutePath + "\n" + directory + "\n" + markerIdentity + "\n" +
                attributes.creationTime() + "\n" + attributes.lastModifiedTime() + "\n" + PluginFiles.sha256(bytes)).toByteArray(Charsets.UTF_8))
        }

        private fun fileIdentity(file: File, attributes: BasicFileAttributes, directory: Boolean): String =
            attributes.fileKey()?.toString() ?: Os.lstat(file.absolutePath).let { stat ->
                if (if (directory) !OsConstants.S_ISDIR(stat.st_mode) else !OsConstants.S_ISREG(stat.st_mode)) {
                    throw PluginProcessException("PLUGIN_IMAGE_CHANGED", "Dependency file identity changed")
                }
                "${stat.st_dev}:${stat.st_ino}"
            }
    }
}

internal interface PluginRuntimeProcessFactory {
    suspend fun captureProfile(): ContainerProfile
    suspend fun captureDependencyTarget(profile: ContainerProfile? = null, capture: LocalRuntimeCapture? = null): PluginDependencyTarget {
        throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "A verified local dependency target is required")
    }
    fun containerPath(file: File): String
    fun createIpcConfig(): PluginIpcConfig? = null
    fun verifyLauncher(stdout: java.io.InputStream) = Unit
    suspend fun start(launch: PluginLocalLaunch): Process
}
