package com.aicode.feature.devicedebug.domain

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal class DeviceLease(
    val id: String,
    val owner: String,
    val selection: Any,
    val sourceIdentity: String,
    val target: DeviceTarget,
    val serviceGeneration: Long,
    val shizukuIdentity: ShizukuIdentity?,
    val startedMillis: Long,
    val startedNanos: Long,
    val allowSession: Boolean = false,
    val shizukuGeneration: Long = 0L,
) {
    val screenshots = linkedMapOf<String, DeviceCapturedImage>()
    var launch: kotlinx.serialization.json.JsonObject? = null
}

@Singleton
class DeviceSessionManager @Inject constructor(
    @param:ApplicationContext private val app: Context,
    private val workspaces: WorkspaceRepository,
    private val packages: DevicePackages,
    private val bridge: DeviceUiBridge,
    private val approvals: DeviceApproval,
    private val shizuku: ShizukuManager,
) {
    internal val operations = Mutex()
    private val lock = Any()
    private var serial = 0L
    private var active: DeviceLease? = null
    private var pendingOwner: String? = null
    private val mutablePackage = MutableStateFlow<String?>(null)
    val activePackage = mutablePackage.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            workspaces.selection.collect { selection ->
                synchronized(lock) {
                    if (active?.selection?.let { it !== selection } == true) stopLocked()
                }
            }
        }
    }

    internal fun requireSource(execution: WorkspaceExecutionContext) {
        execution.checkCurrent()
        if (execution.workspaceRef?.backendKind !in setOf(WorkspaceRef.BackendKind.NATIVE_LOCAL, WorkspaceRef.BackendKind.NATIVE_SSH) ||
            workspaces.selection.value.workspace?.available != true || execution.workspaceRef != workspaces.currentWorkspaceRef()) {
            throw ExecutionSourceChangedException()
        }
    }

    internal suspend fun bind(packageName: String, context: AgentContext, execution: WorkspaceExecutionContext): DeviceLease {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        try { requireSource(execution) } catch (failure: Exception) {
            invalidateSource(context, execution)
            throw failure
        }
        val owner = context.sessionId?.takeIf(String::isNotBlank) ?: throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        if (!bridge.connected) {
            invalidateSource(context, execution)
            throw DeviceFailure("DEVICE_ACCESSIBILITY_REQUIRED")
        }
        val selection = workspaces.selection.value
        val target = try { packages.target(packageName) } catch (failure: Exception) {
            invalidateSource(context, execution)
            throw failure
        }
        val shizukuGeneration = shizuku.identityGeneration
        val identity = shizuku.identity.value
        val (snapshot, previous, generation) = synchronized(lock) {
            if (active?.let { it.serviceGeneration != bridge.generation || it.shizukuIdentity != identity ||
                    it.shizukuGeneration != shizukuGeneration } == true) stopLocked()
            if (active?.owner?.let { it != owner } == true || pendingOwner?.let { it != owner } == true) throw DeviceFailure("DEVICE_BUSY")
            if (active?.let { it.selection !== selection || it.sourceIdentity != execution.fileCacheIdentity || it.target != target } == true) stopLocked()
            pendingOwner = owner
            serial++
            Triple(serial, active, bridge.generation)
        }
        val check = {
            caller.ensureActive()
            try { requireSource(execution) } catch (failure: Exception) {
                synchronized(lock) { if (serial == snapshot && active === previous) stopLocked() }
                throw failure
            }
            synchronized(lock) {
                if (serial != snapshot || active !== previous || pendingOwner != owner) throw ExecutionSourceChangedException()
            }
            if (workspaces.selection.value !== selection || !bridge.connected || bridge.generation != generation ||
                packages.target(packageName) != target || shizuku.identityGeneration != shizukuGeneration) {
                throw ExecutionSourceChangedException()
            }
        }
        try {
            check()
            val reusable = previous?.takeIf { it.allowSession }
            val choice = if (reusable != null) {
                this.check(reusable, execution)
                PermissionChoice.ALWAYS_SESSION
            } else {
                approvals.confirm(context, "deviceSession", app.getString(R.string.device_debug_approval_title),
                    app.getString(R.string.device_debug_approval_details, packageName, target.versionCode, target.signers.sorted().joinToString("\n")), check)
            }
            check()
            shizuku.refreshState()
            check()
            return synchronized(lock) {
                caller.ensureActive()
                if (serial != snapshot || active !== previous || pendingOwner != owner) throw ExecutionSourceChangedException()
                if (reusable != null) {
                    this.check(reusable, execution)
                    check()
                    requireSource(execution)
                    caller.ensureActive()
                    if (serial != snapshot || active !== reusable || pendingOwner != owner ||
                        !bridge.connected || bridge.generation != reusable.serviceGeneration ||
                        shizuku.identity.value != reusable.shizukuIdentity || shizuku.identityGeneration != reusable.shizukuGeneration) {
                        throw ExecutionSourceChangedException()
                    }
                    pendingOwner = null
                    serial++
                    return@synchronized reusable
                }
                if (shizuku.identity.value != identity || shizuku.identityGeneration != shizukuGeneration) throw ExecutionSourceChangedException()
                val activatedGeneration = bridge.activate(target, generation)
                val activatedTarget = packages.target(packageName)
                requireSource(execution)
                caller.ensureActive()
                if (serial != snapshot || active !== previous || pendingOwner != owner ||
                    workspaces.selection.value !== selection || activatedTarget != target ||
                    !bridge.connected || bridge.generation != activatedGeneration ||
                    shizuku.identity.value != identity || shizuku.identityGeneration != shizukuGeneration) {
                    throw ExecutionSourceChangedException()
                }
                val lease = DeviceLease(UUID.randomUUID().toString(), owner, selection, execution.fileCacheIdentity,
                    target, activatedGeneration, identity, System.currentTimeMillis(), System.nanoTime(),
                    allowSession = choice == PermissionChoice.ALWAYS_SESSION, shizukuGeneration = shizukuGeneration)
                active?.screenshots?.clear()
                active = lease
                pendingOwner = null
                serial++
                mutablePackage.value = target.packageName
                lease
            }
        } catch (failure: Exception) {
            synchronized(lock) { if (serial == snapshot && active === previous) stopLocked() }
            throw failure
        } finally {
            synchronized(lock) { if (serial == snapshot) pendingOwner = null }
        }
    }

    internal fun current(context: AgentContext, execution: WorkspaceExecutionContext): DeviceLease {
        val lease = synchronized(lock) { active } ?: throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        if (lease.owner != context.sessionId) throw DeviceFailure("DEVICE_SESSION_REQUIRED")
        check(lease, execution)
        return lease
    }

    internal fun check(lease: DeviceLease, execution: WorkspaceExecutionContext) {
        try { requireSource(execution) } catch (failure: Exception) {
            synchronized(lock) { if (active === lease) stopLocked() }
            throw failure
        }
        val current = synchronized(lock) { active === lease }
        if (!current) throw DeviceFailure("DEVICE_SESSION_EXPIRED")
        val identityMatches = try { packages.target(lease.target.packageName) == lease.target } catch (_: DeviceFailure) { false }
        if (workspaces.selection.value !== lease.selection || execution.fileCacheIdentity != lease.sourceIdentity ||
            !bridge.connected || bridge.generation != lease.serviceGeneration ||
            shizuku.identity.value != lease.shizukuIdentity || shizuku.identityGeneration != lease.shizukuGeneration || !identityMatches) {
            synchronized(lock) { if (active === lease) stopLocked() }
            throw DeviceFailure("DEVICE_SESSION_EXPIRED")
        }
    }

    internal fun invalidateSource(context: AgentContext, execution: WorkspaceExecutionContext) {
        synchronized(lock) {
            if (active?.owner == context.sessionId && active?.sourceIdentity == execution.fileCacheIdentity) stopLocked()
        }
    }

    internal fun stop(context: AgentContext) {
        synchronized(lock) {
            if ((active != null && active?.owner != context.sessionId) ||
                (pendingOwner != null && pendingOwner != context.sessionId)) throw DeviceFailure("DEVICE_SESSION_REQUIRED")
            if (active != null || pendingOwner != null) stopLocked()
        }
    }

    fun stopAll() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        serial++
        active?.screenshots?.clear()
        active = null
        pendingOwner = null
        mutablePackage.value = null
        bridge.clear()
    }

    internal fun screenshot(lease: DeviceLease, image: DeviceCapturedImage): String = synchronized(lock) {
        if (active !== lease) throw DeviceFailure("DEVICE_SESSION_EXPIRED")
        if (image.png.size > 8 * 1024 * 1024 || image.generation != lease.serviceGeneration) throw DeviceFailure("DEVICE_IMAGE_LIMIT")
        if (lease.screenshots.size >= 4) lease.screenshots.remove(lease.screenshots.keys.first())
        UUID.randomUUID().toString().also { lease.screenshots[it] = image }
    }

    internal fun images(lease: DeviceLease, beforeId: String, afterId: String): Pair<DeviceCapturedImage, DeviceCapturedImage> = synchronized(lock) {
        if (active !== lease) throw DeviceFailure("DEVICE_SESSION_EXPIRED")
        val before = lease.screenshots[beforeId] ?: throw DeviceFailure("DEVICE_SCREENSHOT_UNKNOWN")
        val after = lease.screenshots[afterId] ?: throw DeviceFailure("DEVICE_SCREENSHOT_UNKNOWN")
        before to after
    }
}
