package com.aicode.feature.devicedebug.domain

import android.content.Context
import android.os.SystemClock
import com.aicode.R
import com.aicode.core.util.ApkInstaller
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.apkanalysis.domain.ANDROID_NAMESPACE
import com.aicode.feature.apkanalysis.domain.literal
import com.aicode.feature.apkanalysis.domain.parseBinaryManifest
import com.aicode.feature.apkanalysis.domain.readApkEntry
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.android.apksig.ApkVerifier
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val APK_LIMIT = 256L * 1024 * 1024
private const val INSTALL_TTL_MILLIS = 15 * 60 * 1000L
private val installCacheFilePattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.apk")

private data class DeviceInstall(
    val id: String,
    val owner: String,
    val sourceIdentity: String,
    val selection: Any,
    val file: File,
    val sha256: String,
    val packageName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val createdMillis: Long,
    val targetBeforeInstall: DeviceTarget?,
    val checkSource: () -> Unit,
    var requested: Boolean = false,
    var dispatchAttempted: Boolean = false,
    var started: Boolean = false,
)

@Singleton
class DeviceInstallManager @Inject internal constructor(
    @param:ApplicationContext private val app: Context,
    private val reader: WorkspaceRootRead,
    private val packages: DevicePackages,
    private val sessions: DeviceSessionManager,
    private val approvals: DeviceApproval,
    private val workspaces: WorkspaceRepository,
) {
    private val installs = linkedMapOf<String, DeviceInstall>()
    private val cacheDirectory get() = File(app.cacheDir, "device-debug-install")

    init {
        cleanupOrphans()
    }

    internal suspend fun prepare(path: String, context: AgentContext, execution: WorkspaceExecutionContext, check: () -> Unit): JsonObject {
        cleanup()
        val owner = context.sessionId?.takeIf(String::isNotBlank) ?: throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        val home = WorkspacePathMapper.CONTAINER_ROOT
        if (!path.startsWith("$home/") || !path.endsWith(".apk", ignoreCase = true) || path.split('/').any { it == ".." || it == "." }) {
            throw DeviceFailure("INVALID_ARGUMENTS")
        }
        check()
        val selection = workspaces.selection.value
        val directory = cacheDirectory.apply {
            mkdirs()
            if (!Files.isDirectory(toPath(), NOFOLLOW_LINKS)) throw DeviceFailure("DEVICE_INSTALL_CACHE")
        }
        val id = UUID.randomUUID().toString()
        val file = File(directory, "$id.apk")
        try {
            val root = reader.capture(home, execution, kotlin.coroutines.coroutineContext, retainDirectoryWorker = false)
            val digest = MessageDigest.getInstance("SHA-256")
            root.openRead(path, APK_LIMIT).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        check()
                        val size = input.read(buffer)
                        if (size < 0) break
                        total += size
                        if (total > APK_LIMIT) throw DeviceFailure("DEVICE_APK_LIMIT")
                        output.write(buffer, 0, size)
                        digest.update(buffer, 0, size)
                    }
                }
            }
            root.checkCurrent()
            check()
            val archive = packages.archive(file.absolutePath)
            packages.validateTarget(archive)
            if (archive.splitNames?.isNotEmpty() == true || archive.applicationInfo?.splitSourceDirs?.isNotEmpty() == true) throw DeviceFailure("DEVICE_SINGLE_APK_REQUIRED")
            requireStandaloneApk(file, check)
            val verified = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(26).build().verify()
            check()
            if (!verified.isVerified) throw DeviceFailure("DEVICE_SIGNATURE_INVALID")
            val signers = verified.signerCertificates.map { deviceDigest(it.encoded) }.toSet()
            val identity = packages.identity(archive)
            if (signers.isEmpty() || signers != identity.signers) throw DeviceFailure("DEVICE_SIGNATURE_INVALID")
            val existing = installedTarget(archive.packageName)
            if (existing != null && (existing.signers != signers || existing.versionCode > identity.versionCode)) throw DeviceFailure("DEVICE_UPDATE_IDENTITY_MISMATCH")
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check()
            execution.checkCurrent()
            if (workspaces.selection.value !== selection) throw DeviceFailure("DEVICE_INSTALL_SOURCE_CHANGED")
            val install = DeviceInstall(id, owner, execution.fileCacheIdentity, selection, file, hash, archive.packageName,
                identity.versionCode, signers.toSet(), SystemClock.elapsedRealtime(), existing?.copy(signers = existing.signers.toSet()),
                execution::checkStableSource)
            file.setLastModified(System.currentTimeMillis())
            synchronized(installs) {
                cleanup()
                installs.values.filter { it.owner == owner && !it.requested }.forEach { deleteCopy(it.file) }
                installs.entries.removeAll { it.value.owner == owner && !it.value.requested }
                if (installs.size >= 4) throw DeviceFailure("DEVICE_INSTALL_LIMIT")
                installs[id] = install
            }
            return describe(install, "prepared")
        } catch (failure: Throwable) {
            deleteCopy(file)
            throw failure
        }
    }

    internal suspend fun install(id: String, context: AgentContext, execution: WorkspaceExecutionContext, check: () -> Unit): JsonObject {
        val install = current(id, context, execution)
        synchronized(installs) {
            if (install.requested) throw DeviceFailure("DEVICE_INSTALL_ALREADY_REQUESTED")
        }
        val expectedSize = install.file.length()
        val verify = {
            check()
            if (current(id, context, execution) !== install || install.file.length() != expectedSize) throw DeviceFailure("DEVICE_INSTALL_SOURCE_CHANGED")
            if (installedTarget(install.packageName) != install.targetBeforeInstall) throw DeviceFailure("DEVICE_UPDATE_IDENTITY_MISMATCH")
            check()
            if (current(id, context, execution) !== install) throw DeviceFailure("DEVICE_INSTALL_SOURCE_CHANGED")
        }
        verify()
        if (hash(install.file, check) != install.sha256) throw DeviceFailure("DEVICE_INSTALL_SOURCE_CHANGED")
        verify()
        approvals.confirm(context, "deviceInstall", app.getString(R.string.device_debug_install_title),
            app.getString(R.string.device_debug_install_details, install.packageName, install.versionCode, install.sha256,
                install.signers.sorted().joinToString("\n")), verify)
        verify()
        if (hash(install.file, check) != install.sha256) throw DeviceFailure("DEVICE_INSTALL_SOURCE_CHANGED")
        if (!ApkInstaller.canInstall(app)) throw DeviceFailure("DEVICE_INSTALL_PERMISSION_REQUIRED")
        sessions.stop(context)
        verify()
        synchronized(installs) {
            if (install.requested) throw DeviceFailure("DEVICE_INSTALL_ALREADY_REQUESTED")
            install.requested = true
        }
        return when (ApkInstaller.install(app, install.file, systemInstallerOnly = true, beforeDispatch = {
            verify()
            synchronized(installs) { install.dispatchAttempted = true }
        })) {
            ApkInstaller.Result.STARTED -> {
                synchronized(installs) { install.started = true }
                describe(install, "awaiting_system_installation")
            }
            ApkInstaller.Result.NEED_PERMISSION -> throw DeviceFailure("DEVICE_INSTALL_PERMISSION_REQUIRED")
            ApkInstaller.Result.NO_HANDLER -> throw DeviceFailure(
                if (install.dispatchAttempted) "DEVICE_INSTALL_OUTCOME_UNKNOWN" else "DEVICE_INSTALLER_UNAVAILABLE"
            )
        }
    }

    internal fun status(id: String, context: AgentContext, execution: WorkspaceExecutionContext): JsonObject {
        val install = current(id, context, execution)
        val target = installedTarget(install.packageName)
        val matched = target?.let { it.versionCode == install.versionCode && it.signers == install.signers } == true
        return describe(install, when {
            matched -> "installed_identity_matches"
            install.started -> "awaiting_system_installation"
            install.dispatchAttempted -> "installation_outcome_unknown"
            install.requested -> "installation_not_started"
            else -> "prepared"
        })
    }

    private fun current(id: String, context: AgentContext, execution: WorkspaceExecutionContext): DeviceInstall {
        val known = synchronized(installs) { installs.containsKey(id) }
        cleanup()
        val install = synchronized(installs) { installs[id] }
            ?: throw DeviceFailure(if (known) "DEVICE_INSTALL_EXPIRED" else "DEVICE_INSTALL_UNKNOWN")
        if (install.owner != context.sessionId) throw DeviceFailure("DEVICE_INSTALL_EXPIRED")
        try {
            execution.checkCurrent()
            if (install.sourceIdentity != execution.fileCacheIdentity) throw DeviceFailure("DEVICE_INSTALL_EXPIRED")
        } catch (failure: Exception) {
            synchronized(installs) {
                if (installs[id] === install) installs.remove(id)
                deleteCopy(install.file)
            }
            throw DeviceFailure("DEVICE_INSTALL_EXPIRED")
        }
        return install
    }

    private fun installedTarget(packageName: String): DeviceTarget? = try {
        packages.target(packageName)
    } catch (failure: DeviceFailure) {
        if (failure.code != "DEVICE_APP_NOT_INSTALLED") throw failure
        null
    }

    private fun cleanup() = synchronized(installs) {
        val now = SystemClock.elapsedRealtime()
        val selection = workspaces.selection.value
        val expired = installs.values.filter { install ->
            now - install.createdMillis !in 0..INSTALL_TTL_MILLIS || install.selection !== selection ||
                try { install.checkSource(); false } catch (_: Exception) { true }
        }
        expired.forEach { install ->
            installs.remove(install.id)
            deleteCopy(install.file)
        }
        cleanupOrphans()
    }

    private fun cleanupOrphans() = synchronized(installs) {
        val directory = cacheDirectory
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return@synchronized
        val retained = installs.values.map { it.file.name }.toSet()
        val now = System.currentTimeMillis()
        directory.listFiles()?.forEach { file ->
            if (file.name !in retained && installCacheFilePattern.matches(file.name) &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && now - file.lastModified() !in 0..INSTALL_TTL_MILLIS) {
                deleteCopy(file)
            }
        }
    }

    private fun deleteCopy(file: File) {
        if (file.parentFile == cacheDirectory && installCacheFilePattern.matches(file.name) &&
            Files.isDirectory(cacheDirectory.toPath(), NOFOLLOW_LINKS) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
            file.delete()
        }
    }

    private fun requireStandaloneApk(file: File, check: () -> Unit) {
        val manifest = ZipFile(file).use { zip ->
            parseBinaryManifest(zip.readApkEntry("AndroidManifest.xml", 4L * 1024 * 1024, check), check)
        } ?: throw DeviceFailure("DEVICE_SINGLE_APK_REQUIRED")
        val root = manifest.elements.first()
        if (root.namespace != null || root.attributes.any { it.namespace == null && it.name in setOf("split", "configForSplit") } ||
            manifest.elements.any { it.depth == 1 && it.namespace == null && it.name == "uses-split" }) {
            throw DeviceFailure("DEVICE_SINGLE_APK_REQUIRED")
        }
        val flags = manifest.elements.filter { node ->
            (node === root || node.depth == 1 && node.namespace == null && node.name == "application") &&
                node.attributes.any { it.namespace == ANDROID_NAMESPACE && it.name == "isSplitRequired" }
        }
        if (flags.isNotEmpty() && flags.singleOrNull()?.literal("isSplitRequired") !in setOf("false", "0")) {
            throw DeviceFailure("DEVICE_SINGLE_APK_REQUIRED")
        }
        val types = root.attributes.filter { it.namespace == ANDROID_NAMESPACE && it.name == "requiredSplitTypes" }
        if (types.isNotEmpty() && types.singleOrNull()?.let { it.referenceId == null && it.value.isEmpty() } != true) {
            throw DeviceFailure("DEVICE_SINGLE_APK_REQUIRED")
        }
    }

    private fun describe(install: DeviceInstall, state: String) = buildJsonObject {
        put("device", "current_phone"); put("installId", install.id); put("state", state)
        put("packageName", install.packageName); put("versionCode", install.versionCode); put("sha256", install.sha256)
        put("signerSha256", JsonArray(install.signers.sorted().map(::JsonPrimitive)))
        put("userConfirmationRequired", state == "awaiting_system_installation")
    }

    private fun hash(file: File, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                check()
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
