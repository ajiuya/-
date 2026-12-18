package com.aicode.feature.agent.domain.container.chroot

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.root.RootAuthorityCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ProtocolException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ChrootRuntimeManager internal constructor(
    private val authority: RootAuthorityCoordinator,
    private val factory: ChrootProcessFactory,
    private val recovery: ChrootRecoveryRepository,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val controlFactory: (ChrootLaunch) -> ChrootControlTransport,
    private val clock: () -> Long,
    private val diagnostics: ChrootRuntimeDiagnostics? = null,
    private val cleanupTimeoutMs: Long = ChrootRuntimeTimeouts.CLEANUP_TIMEOUT_MS,
    private val writeReviews: ChrootWriteReviews = ChrootWriteReviews(),
    private val heartbeatDispatcher: CoroutineDispatcher = sharedHeartbeatDispatcher,
    private val heartbeatMountDispatcher: CoroutineDispatcher = sharedHeartbeatMountDispatcher,
    private val heartbeatWarning: (String) -> Unit = { FileLogger.w("ChrootRuntime", it) }
) {
    @Inject
    constructor(
        authority: RootAuthorityCoordinator,
        factory: ChrootRuntimeProcessFactory,
        recovery: ChrootRecoveryRepository,
        diagnostics: ChrootRuntimeDiagnostics,
        writeReviews: ChrootWriteReviews
    ) : this(
        authority, factory, recovery, CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.IO,
        { ChrootControlChannel(it.token(), it.appIdentity.uid, it.reviewedFile, it.reviewedHostDirectory) }, { System.nanoTime() / 1_000_000L },
        diagnostics, writeReviews = writeReviews
    )

    private data class Configuration(val revision: Long, val instanceId: String, val rootfs: ChrootFileIdentity)

    private data class Lease(
        val id: String,
        val owner: String,
        val profile: String,
        val configuration: Configuration,
        val root: RootAccessState,
        val epoch: Long
    )

    private data class Permit(val lease: Lease, val digest: String, val revision: Long)

    private enum class HeartbeatEvent { DELAYED, LEASE_EXPIRED, DISPATCH_FAILED, RENEWAL_TIMEOUT }

    private class Execution(val lease: Lease, val spec: ChrootLaunch, val checkSource: () -> Unit,
        val checkMountAccess: (() -> Unit)?, clock: () -> Long) {
        val stopAudit = ChrootStopAuditRecorder(clock)
        val resources = ChrootResources()
        var watchedAt = -1L
        lateinit var handle: ChrootLaunchHandle
        val prepared = CompletableDeferred<Unit>()
        val inputLock = ReentrantLock()
        var eofRequested = false
        var eofSent = false
        @Volatile var process: Process? = null
        @Volatile var control: ChrootControlTransport? = null
        @Volatile var stopOnly = false
        @Volatile var goAtMonotonicMs: Long? = null
        val go get() = goAtMonotonicMs != null
        var heartbeatJob: Job? = null
        val needsHeartbeat get() = go && !stopOnly && !finished && !exitReceived
        @Volatile var finished = false
        @Volatile var startupStage = ChrootRuntimeFailureStage.HELPER_CAPTURE
        @Volatile var journalFailure: ChrootJournalFailure? = null
        var intentReserved = false
        var journaled = false
        var birthAttempted = false
        var ready = false
        var controlAuthenticated = false
        var nativeStopReceived = false
        var lastReviewId = 0L
        var pendingWrite: ChrootPendingWriteReview? = null
        var reviewJob: Job? = null
        var stopSent = false
        @Volatile var exitReceived = false
        var cleanupEvidence: ChrootCleanupResult? = null
        var stdoutEnded = false
        var helperErrorsEnded = false
        var wrapperExited = false
        var wrapperStatusVerified = false
        var stopScheduled = false
        var stopTrigger: ChrootStopTrigger? = null
        @Volatile var completionEvidence: ChrootCompletionEvidence? = null
    }

    private val leases = mutableMapOf<String, Lease>()
    private val permits = mutableMapOf<String, Permit>()
    private val configurations = mutableMapOf<String, Configuration>()
    private val active = mutableMapOf<String, Execution>()
    private val revocationPending = mutableSetOf<Execution>()
    private val uncertainInstances = mutableSetOf<String>()
    private val localBlocked = MutableStateFlow<Set<String>>(emptySet())
    private var activationEpoch = 0L
    private var exhausted = false
    private var journalMaintenance = false
    val stateRevision = MutableStateFlow(0L)
    private val observers = mutableMapOf<String, Int>()

    private fun watchLocked(task: Execution, now: Long, enable: Boolean) {
        if (!task.go || task.exitReceived || task.finished || task.stopOnly || !canRunLocked(task)) return
        if (enable && task.watchedAt >= 0 && now - task.watchedAt in 0 until 6000L) return
        val sent = runCatching {
            task.control?.trySend(ChrootFrameType.WATCH, byteArrayOf(if (enable) 1 else 0))
        }.getOrNull()
        task.watchedAt = if (enable && sent == true) now else -1L
    }

    internal fun observeResources(instanceId: String) = flow {
        authority.withLock { observers[instanceId] = (observers[instanceId] ?: 0) + 1 }
        try {
            while (true) {
                val samples = authority.withLock {
                    val now = clock()
                    active.values.filter { it.spec.instanceId == instanceId && it.go && !it.exitReceived && !it.stopOnly && !it.finished }
                        .map { task -> watchLocked(task, now, true); task.resources.current(now) }
                }
                emit(ChrootResources.aggregate(samples))
                delay(1000L)
            }
        } finally {
            authority.withLock {
                val remaining = observers.getValue(instanceId) - 1
                if (remaining > 0) observers[instanceId] = remaining else {
                    observers.remove(instanceId)
                    active.values.filter { it.spec.instanceId == instanceId && it.watchedAt >= 0 }
                        .forEach { watchLocked(it, clock(), false) }
                }
            }
        }
    }.flowOn(dispatcher)

    private fun changedLocked() {
        stateRevision.value = if (stateRevision.value == Long.MAX_VALUE) 0L else stateRevision.value + 1L
    }

    data class InstanceState(val activeLaunches: Int, val authorizedOwners: Int, val blocked: Boolean)

    fun instanceState(instanceId: String): InstanceState = authority.withLock { current ->
        InstanceState(
            active.values.count { it.spec.instanceId == instanceId },
            leases.values.filter { it.configuration.instanceId == instanceId && validLeaseLocked(it, current) }
                .map { it.owner }.distinct().size,
            !availableLocked()
        )
    }

    fun hasActiveLaunch(leaseId: String): Boolean = authority.withLock {
        active.values.any { it.lease.id == leaseId }
    }

    fun hasUnverifiedCleanup(instanceId: String): Boolean = authority.withLock {
        instanceId in uncertainInstances || instanceId in recovery.blockedInstances.value
    }

    fun failureSummary(instanceId: String): String? = diagnostics?.let { store ->
        (store.latestForLaunches(instanceId, recovery.unknownLaunchIds(instanceId)) ?: store.latestUnknown(instanceId))?.let {
            it.summary() + if (store.isHealthy) "" else ";diagnosticPersistence=UNAVAILABLE"
        }
    }

    suspend fun stopAndAwaitInstance(instanceId: String): List<ChrootCleanupResult> {
        val handles = authority.withLock {
            stopInstance(instanceId)
            active.values.filter { it.spec.instanceId == instanceId }.map { it.handle }
        }
        return handles.map { it.awaitCleanup() }
    }

    /** Stops known launches and prevents new leases/permits while a user repairs the journal. */
    suspend fun <T> withJournalMaintenance(block: suspend () -> T): T {
        val pending = authority.withLock {
            check(!journalMaintenance) { "Runtime journal maintenance is already active" }
            journalMaintenance = true
            leases.clear()
            permits.clear()
            active.values.toList().also { executions ->
                executions.forEach { markStopOnlyLocked(it, ChrootStopReason.JOURNAL_MAINTENANCE) }
                scope.launch(dispatcher) { executions.forEach { stopExecution(it) } }
                changedLocked()
            }
        }
        try {
            withTimeout(ChrootRuntimeTimeouts.CLEANUP_AWAIT_TIMEOUT_MS) { pending.forEach { it.handle.awaitCleanup() } }
            authority.withLock { check(active.isEmpty()) { "Runtime launches have not settled" } }
            return block()
        } finally {
            authority.withLock { journalMaintenance = false; changedLocked() }
        }
    }

    val accessState get() = authority.accessState
    val blockedInstances = combine(recovery.blockedInstances, localBlocked) { journal, local -> journal + local }
        .stateIn(scope, SharingStarted.Eagerly, recovery.blockedInstances.value)

    init {
        authority.registerRevocation(
            onRevoke = {
                leases.clear()
                permits.clear()
                changedLocked()
                if (activationEpoch == Long.MAX_VALUE) exhausted = true else activationEpoch++
                val pending = active.values.toList()
                pending.forEach { markStopOnlyLocked(it, ChrootStopReason.ROOT_AUTHORITY_REVOKED) }
                revocationPending.addAll(pending)
                scope.launch(dispatcher) { pending.forEach { stopExecution(it) } }
            },
            awaitStopped = {
                val pending = authority.withLock { revocationPending.toList() }
                pending.forEach { it.handle.awaitCleanup() }
                authority.withLock { revocationPending.removeAll(pending.toSet()) }
            }
        )
    }

    // Compatibility for explicit lifecycle/device callers; a lease is an internal capability, not a UI approval.
    suspend fun activateFromUser(
        ownerIdentity: String,
        profileId: String,
        configurationRevision: Long,
        instanceId: String,
        rootfsIdentity: ChrootFileIdentity,
        expectedRootState: RootAccessState
    ): String? = allowBinding(ownerIdentity, profileId, configurationRevision, instanceId, rootfsIdentity, expectedRootState)

    suspend fun allowBinding(
        ownerIdentity: String,
        profileId: String,
        configurationRevision: Long,
        instanceId: String,
        rootfsIdentity: ChrootFileIdentity,
        expectedRootState: RootAccessState,
        checkCurrent: () -> Unit = {}
    ): String? {
        if (ownerIdentity.isBlank() || ownerIdentity.length > 512 || profileId.isBlank() ||
            configurationRevision < 0 || !NONCE.matches(instanceId) || !expectedRootState.enabled
        ) return null
        authority.accessSnapshot()
        return authority.withCurrent(expectedRootState.authorityId, expectedRootState.generation) {
            checkCurrent()
            if (!availableLocked() || exhausted) return@withCurrent null
            val next = Configuration(configurationRevision, instanceId, rootfsIdentity)
            val previous = configurations[profileId]
            if (previous != null && (configurationRevision < previous.revision ||
                    (configurationRevision == previous.revision && previous != next))) return@withCurrent null
            if (previous != null && previous != next) revokeMatchingLocked(ChrootStopReason.PROFILE_REVOKED) { it.profile == profileId }
            configurations[profileId] = next
            UUID.randomUUID().toString().also { id ->
                leases[id] = Lease(id, ownerIdentity, profileId, next, expectedRootState, activationEpoch)
                changedLocked()
            }
        }
    }

    suspend fun authorize(leaseId: String, launch: ChrootLaunch, profileRevision: Long): String? {
        authority.accessSnapshot()
        // Disk lookups must not delay Root revocation while the authority gate is held.
        if (!recovery.isHealthy.value || withContext(Dispatchers.IO) { recovery.containsLaunchId(launch.launchId) }) return null
        return authority.withLock { current ->
            val lease = leases[leaseId] ?: return@withLock null
            if (!validLeaseLocked(lease, current) || !matches(lease, launch, profileRevision) ||
                !availableLocked() || launch.launchId in active) return@withLock null
            UUID.randomUUID().toString().also { permits[it] = Permit(lease, launch.digest, profileRevision) }
        }
    }

    suspend fun launch(
        leaseId: String,
        permitId: String,
        spec: ChrootLaunch,
        checkSource: () -> Unit
    ): ChrootLaunchHandle? = launch(leaseId, permitId, spec, null, checkSource)

    suspend fun launch(
        leaseId: String,
        permitId: String,
        spec: ChrootLaunch,
        checkMountAccess: (() -> Unit)?,
        checkSource: () -> Unit
    ): ChrootLaunchHandle? {
        authority.accessSnapshot()
        if (!recovery.isHealthy.value || withContext(Dispatchers.IO) { recovery.containsLaunchId(spec.launchId) }) return null
        val execution = authority.withLock { current ->
            val permit = permits.remove(permitId) ?: return@withLock null
            val lease = leases[leaseId] ?: return@withLock null
            if (permit.lease != lease || permit.digest != spec.digest || !validLeaseLocked(lease, current) ||
                !matches(lease, spec, permit.revision) || !availableLocked() ||
                spec.launchId in active ||
                (checkMountAccess == null && spec.mounts.any { ChrootHostMountPolicy.isHostTarget(it.target) }) ||
                !sourceValid(checkSource)) return@withLock null
            Execution(lease, spec, checkSource, checkMountAccess, clock).also { execution ->
                execution.handle = ChrootLaunchHandle(
                    spec.instanceId, spec.launchId,
                    { sendInput(execution, ChrootFrameType.STDIN, it) },
                    { requestInputEof(execution) },
                    { columns, rows -> sendControl(execution, ChrootFrameType.RESIZE, ChrootWireProtocol.resize(columns, rows)) },
                    { signal -> sendControl(execution, ChrootFrameType.SIGNAL, byteArrayOf(signal.toByte())) },
                    { requestStop(execution, null) },
                    { execution.stopAudit.recordReason(ChrootStopReason.from(it)) }
                )
                active[spec.launchId] = execution
                changedLocked()
            }
        } ?: return null
        scope.launch(dispatcher) { startExecution(execution) }
        return execution.handle
    }

    fun isLeaseCurrent(leaseId: String): Boolean = authority.withLock { current ->
        leases[leaseId]?.let { validLeaseLocked(it, current) && availableLocked() } == true
    }

    fun revokeLease(leaseId: String) = authority.withLock { revokeMatchingLocked(ChrootStopReason.LEASE_REVOKED) { it.id == leaseId } }

    fun revokeOwner(ownerIdentity: String) = authority.withLock { revokeMatchingLocked(ChrootStopReason.OWNER_REVOKED) { it.owner == ownerIdentity } }

    fun revokeProfile(profileId: String) = authority.withLock { revokeMatchingLocked(ChrootStopReason.PROFILE_REVOKED) { it.profile == profileId } }

    fun stopInstance(instanceId: String) = authority.withLock {
        revokeMatchingLocked(ChrootStopReason.INSTANCE_STOP) { it.configuration.instanceId == instanceId }
        active.values.filter { it.spec.instanceId == instanceId }.forEach {
            markStopOnlyLocked(it, ChrootStopReason.INSTANCE_STOP)
            scope.launch(dispatcher) { stopExecution(it) }
        }
        Unit
    }

    private fun availableLocked(): Boolean = !journalMaintenance && recovery.isHealthy.value

    private fun validLeaseLocked(lease: Lease, current: RootAccessState): Boolean = !exhausted && current.enabled &&
        current.authorityId == lease.root.authorityId && current.generation == lease.root.generation &&
        lease.epoch == activationEpoch && leases[lease.id] == lease && configurations[lease.profile] == lease.configuration

    private fun matches(lease: Lease, spec: ChrootLaunch, revision: Long): Boolean =
        lease.owner == spec.ownerIdentity && lease.configuration.revision == revision &&
            lease.configuration.instanceId == spec.instanceId && lease.configuration.rootfs == spec.rootfsIdentity

    private fun revokeMatchingLocked(reason: ChrootStopReason, predicate: (Lease) -> Boolean) {
        val revoked = leases.values.filter(predicate).mapTo(hashSetOf()) { it.id }
        revoked.forEach(leases::remove)
        permits.entries.removeAll { it.value.lease.id in revoked }
        active.values.filter { it.lease.id in revoked }.forEach {
            markStopOnlyLocked(it, reason)
            scope.launch(dispatcher) { stopExecution(it) }
        }
        if (revoked.isNotEmpty()) changedLocked()
    }

    private suspend fun startExecution(execution: Execution) {
        try {
            if (execution.stopOnly || execution.finished) {
                finishUnstarted(execution)
                return
            }
            execution.startupStage = ChrootRuntimeFailureStage.HELPER_CAPTURE
            val helper = factory.captureHelper()
            val reserved = authority.withLock {
                if (execution.stopOnly || execution.finished) false else {
                    execution.intentReserved = true
                    true
                }
            }
            if (!reserved) {
                finishUnstarted(execution)
                return
            }
            execution.startupStage = ChrootRuntimeFailureStage.INTENT_JOURNAL
            recovery.recordIntent(
                execution.spec.instanceId, execution.spec.launchId, execution.spec.rootfsIdentity,
                execution.spec.ownerIdentity, execution.lease.root.generation
            )
            authority.withLock { execution.journaled = true }
            execution.startupStage = ChrootRuntimeFailureStage.CONTROL_LISTENER
            val control = controlFactory(execution.spec)
            execution.control = control
            execution.startupStage = ChrootRuntimeFailureStage.PROCESS_START
            val process = authority.withCurrent(execution.lease.root.authorityId, execution.lease.root.generation) {
                if (!canRunLocked(execution)) null else {
                    execution.birthAttempted = true
                    factory.startChecked(helper) {
                        authority.withLock { canRunLocked(execution) }
                    }.also { execution.process = it }
                }
            }
            if (process == null) {
                control.close()
                finishUnstarted(execution)
                return
            }
            execution.startupStage = ChrootRuntimeFailureStage.STARTING_JOURNAL
            recovery.recordPhase(execution.spec.launchId, ChrootRecoveryPhase.STARTING)
            scope.launch(dispatcher) { readFrames(execution, process) }
            scope.launch(dispatcher) { readHelperErrors(execution, process) }
            scope.launch(dispatcher) {
                awaitHelperExit(process) { execution.finished }
                if (!process.isAlive) {
                    val wrapperStatus = runCatching { process.exitValue() }.getOrNull()
                    execution.stopAudit.recordReason(if (wrapperStatus == 0) ChrootStopReason.HELPER_EXIT else ChrootStopReason.HELPER_EXIT_FAILED)
                    if (wrapperStatus != 0) {
                        recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_EXIT_STATUS)
                    }
                    authority.withLock {
                        execution.wrapperExited = true
                        discardWriteReviewLocked(execution)
                        execution.wrapperStatusVerified = wrapperStatus == 0
                    }
                    if (wrapperStatus != 0) requestStop(execution, ChrootStopReason.HELPER_EXIT_FAILED)
                    scheduleStopDeadline(execution, ChrootStopTrigger.HELPER_EXIT)
                    tryFinish(execution)
                }
            }
            scope.launch(dispatcher) {
                delay(START_TIMEOUT_MS)
                val startupIncomplete = authority.withLock {
                    !execution.go && !execution.finished &&
                        !(execution.stopOnly && execution.controlAuthenticated && execution.ready && execution.stopSent)
                }
                if (startupIncomplete) {
                    execution.stopAudit.recordReason(ChrootStopReason.STARTUP_FAILED)
                    recordFailure(execution, ChrootRuntimeFailureKind.TIMEOUT, execution.startupStage)
                    failChannel(execution, ChrootStopReason.STARTUP_FAILED)
                }
            }
            execution.startupStage = ChrootRuntimeFailureStage.LAUNCH_WRITE
            ChrootWireProtocol.write(process.outputStream, ChrootFrameType.LAUNCH, execution.spec.payload())
            withTimeout(START_TIMEOUT_MS) {
                execution.startupStage = ChrootRuntimeFailureStage.CONTROL_HANDSHAKE
                control.awaitHelper()
                authority.withLock { execution.controlAuthenticated = true }
                execution.startupStage = ChrootRuntimeFailureStage.PREPARED_READY
                execution.prepared.await()
            }
            // An already-dispatched helper still needs its authenticated control channel and
            // native READY to stop cleanly. Cancellation never grants GO or resets the stop budget.
            if (execution.finished) return
            if (execution.stopOnly) {
                stopExecution(execution)
                return
            }
            execution.startupStage = ChrootRuntimeFailureStage.GO
            // Android SAF and filesystem queries must not hold the Root authority lock or delay revocation.
            if (execution.checkMountAccess != null && !sourceValid(execution.checkMountAccess)) {
                requestStop(execution, ChrootStopReason.SOURCE_REVOKED)
                return
            }
            var goAttempted = false
            val sent = authority.withCurrent(execution.lease.root.authorityId, execution.lease.root.generation) {
                if (execution.stopOnly || execution.finished) false else {
                    goAttempted = true
                    if (!canRunLocked(execution) || !execution.ready) false
                    else attemptControl(execution, ChrootFrameType.GO).also { sent ->
                        if (sent) {
                            execution.goAtMonotonicMs = clock().coerceAtLeast(0L)
                            execution.heartbeatJob = scope.launch(heartbeatDispatcher, start = CoroutineStart.LAZY) {
                                maintainLease(execution)
                            }
                            // EXIT is consumed under the same authority gate. Publish successful
                            // startup before a fast task can complete and resolve readiness false.
                            execution.handle.markReady()
                            if (execution.spec.instanceId in observers) watchLocked(execution, clock(), true)
                        }
                    }
                }
            } == true
            if (!sent) {
                if (goAttempted && !execution.finished) {
                    execution.stopAudit.recordReason(ChrootStopReason.STARTUP_FAILED)
                    recordFailure(execution, ChrootRuntimeFailureKind.STARTUP, ChrootRuntimeFailureStage.GO)
                }
                requestStop(execution, ChrootStopReason.STARTUP_FAILED)
                return
            }
            startHeartbeat(execution)
            flushInputEof(execution)
            execution.startupStage = ChrootRuntimeFailureStage.RUNNING_JOURNAL
            recovery.recordPhase(execution.spec.launchId, ChrootRecoveryPhase.RUNNING)
        } catch (_: TimeoutCancellationException) {
            execution.stopAudit.recordReason(ChrootStopReason.STARTUP_FAILED)
            recordFailure(execution, ChrootRuntimeFailureKind.TIMEOUT, execution.startupStage)
            if (execution.process == null) finishUnstarted(execution) else failChannel(execution, ChrootStopReason.STARTUP_FAILED)
        } catch (_: CancellationException) {
            execution.stopAudit.recordReason(ChrootStopReason.CALLER_CANCELLED)
            recordFailure(execution, ChrootRuntimeFailureKind.CANCELLED, execution.startupStage)
            if (execution.process == null) finishUnstarted(execution) else failChannel(execution, ChrootStopReason.CALLER_CANCELLED)
        } catch (failure: Exception) {
            val kind = if (execution.startupStage in setOf(ChrootRuntimeFailureStage.LAUNCH_WRITE,
                    ChrootRuntimeFailureStage.CONTROL_HANDSHAKE, ChrootRuntimeFailureStage.GO)) {
                ChrootRuntimeFailureKind.TRANSPORT
            } else {
                ChrootRuntimeFailureKind.STARTUP
            }
            execution.stopAudit.recordReason(ChrootStopReason.STARTUP_FAILED)
            recordFailure(execution, ChrootRuntimeFailure.local(kind, execution.startupStage, failure as? ChrootJournalException))
            if (execution.process == null) finishUnstarted(execution) else failChannel(execution, ChrootStopReason.STARTUP_FAILED)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun startHeartbeat(execution: Execution) {
        val job = checkNotNull(execution.heartbeatJob)
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause == null || !scope.isActive || !execution.needsHeartbeat) return@invokeOnCompletion
            failHeartbeat(execution, HeartbeatEvent.DISPATCH_FAILED)
        }
        job.start()
    }

    private fun failHeartbeat(execution: Execution, event: HeartbeatEvent) {
        val failed = authority.withLock {
            if (!execution.needsHeartbeat) return@withLock false
            execution.stopAudit.recordControl(ChrootControlKind.HEARTBEAT, ChrootControlSendResult.NOT_ATTEMPTED)
            markStopOnlyLocked(execution, ChrootStopReason.HEARTBEAT_SEND_FAILED)
            true
        }
        if (failed) {
            val kind = if (event == HeartbeatEvent.RENEWAL_TIMEOUT) ChrootRuntimeFailureKind.TIMEOUT else ChrootRuntimeFailureKind.TRANSPORT
            recordFailure(execution, kind, ChrootRuntimeFailureStage.CONTROL_WRITE)
            scope.launch(dispatcher) { stopExecution(execution) }
            warnHeartbeat(execution, event)
        }
    }

    private suspend fun CoroutineScope.maintainLease(execution: Execution) {
        val interval = ChrootRuntimeTimeouts.heartbeatIntervalMs(execution.spec.leaseMs)
        var lastSent = checkNotNull(execution.goAtMonotonicMs)
        var due = lastSent + interval
        var nextWarning = 0L
        while (execution.needsHeartbeat) {
            delay((due - clock()).coerceIn(1L, interval))
            if (!execution.needsHeartbeat) return
            due = clock() + interval
            val check = execution.checkMountAccess
            val valid = if (check == null) true else {
                val validation = async(heartbeatMountDispatcher) { runInterruptible { sourceValid(check) } }
                val remaining = execution.spec.leaseMs - (clock() - lastSent)
                withTimeoutOrNull(remaining) { validation.await() }
            }
            currentCoroutineContext().ensureActive()
            if (!execution.needsHeartbeat) return
            if (valid == null || clock() - lastSent >= execution.spec.leaseMs) {
                failHeartbeat(execution, HeartbeatEvent.RENEWAL_TIMEOUT)
                return
            }
            if (!valid) {
                requestStop(execution, ChrootStopReason.SOURCE_REVOKED)
                return
            }
            if (!sendControl(execution, ChrootFrameType.HEARTBEAT)) return
            val sent = checkNotNull(execution.stopAudit.snapshot().lastHeartbeatMonotonicMs)
            if (sent - lastSent >= interval + 1_000L && sent >= nextWarning) {
                warnHeartbeat(execution, HeartbeatEvent.DELAYED, sent, lastSent)
                nextWarning = sent + 60_000L
            }
            lastSent = sent
        }
    }

    private fun warnHeartbeat(
        execution: Execution,
        event: HeartbeatEvent,
        at: Long = clock(),
        previous: Long? = execution.stopAudit.snapshot().lastHeartbeatMonotonicMs ?: execution.goAtMonotonicMs
    ) {
        val lease = execution.spec.leaseMs
        val interval = ChrootRuntimeTimeouts.heartbeatIntervalMs(lease)
        val message = "heartbeat=$event mode=${execution.spec.ioMode} leaseMs=$lease intervalMs=$interval observedAtMonotonicMs=$at" +
            (previous?.let { " gapMs=${(at - it).coerceAtLeast(0L)}" } ?: "")
        scope.launch(dispatcher) { runCatching { heartbeatWarning(message) } }
    }

    private fun canRunLocked(execution: Execution): Boolean {
        if (execution.stopOnly || execution.finished) return false
        val current = authority.accessState.value
        val reason = when {
            !current.enabled || current.authorityId != execution.lease.root.authorityId ||
                current.generation != execution.lease.root.generation -> ChrootStopReason.ROOT_AUTHORITY_REVOKED
            active[execution.spec.launchId] !== execution || !validLeaseLocked(execution.lease, current) -> ChrootStopReason.LEASE_REVOKED
            !recovery.isHealthy.value -> ChrootStopReason.JOURNAL_UNAVAILABLE
            !sourceValid(execution.checkSource) -> ChrootStopReason.SOURCE_REVOKED
            else -> null
        }
        if (reason != null) {
            markStopOnlyLocked(execution, reason)
            scope.launch(dispatcher) { stopExecution(execution) }
        }
        return reason == null && !execution.stopOnly && !execution.finished
    }

    private fun sendControl(execution: Execution, type: ChrootFrameType, body: ByteArray = byteArrayOf()): Boolean {
        val kind = controlKind(type)
        val signal = if (type == ChrootFrameType.SIGNAL) body.single().toInt() else null
        var attempted = false
        val sent = authority.withCurrent(execution.lease.root.authorityId, execution.lease.root.generation) {
            if (type == ChrootFrameType.HEARTBEAT && !execution.needsHeartbeat) return@withCurrent null
            if (!canRunLocked(execution) || !execution.go || execution.exitReceived) false else {
                signal?.let { execution.stopAudit.recordReason(ChrootStopReason.EXPLICIT_SIGNAL) }
                attempted = true
                attemptControl(execution, type, body)
            }
        }
        if (sent == null && type == ChrootFrameType.HEARTBEAT && !execution.needsHeartbeat) return false
        if (!attempted) execution.stopAudit.recordControl(kind, ChrootControlSendResult.NOT_ATTEMPTED, signal)
        if (sent != true && !execution.finished) {
            val reason = if (type == ChrootFrameType.HEARTBEAT) ChrootStopReason.HEARTBEAT_SEND_FAILED else ChrootStopReason.CONTROL_SEND_FAILED
            execution.stopAudit.recordReason(reason)
            recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.CONTROL_WRITE)
            requestStop(execution, reason)
        }
        return sent == true
    }

    private fun attemptControl(execution: Execution, type: ChrootFrameType, body: ByteArray = byteArrayOf()): Boolean {
        val result = try {
            val transport = execution.control
            if (transport == null) ChrootControlSendResult.NOT_ATTEMPTED
            else if (transport.trySend(type, body)) ChrootControlSendResult.SENT else ChrootControlSendResult.REJECTED
        } catch (_: Exception) {
            ChrootControlSendResult.ERROR
        }
        execution.stopAudit.recordControl(controlKind(type), result,
            if (type == ChrootFrameType.SIGNAL) body.single().toInt() else null)
        return result == ChrootControlSendResult.SENT
    }

    private fun controlKind(type: ChrootFrameType): ChrootControlKind = when (type) {
        ChrootFrameType.GO -> ChrootControlKind.GO
        ChrootFrameType.SIGNAL -> ChrootControlKind.SIGNAL
        ChrootFrameType.RESIZE -> ChrootControlKind.RESIZE
        ChrootFrameType.HEARTBEAT -> ChrootControlKind.HEARTBEAT
        ChrootFrameType.STOP -> ChrootControlKind.STOP
        ChrootFrameType.WRITE_DECISION -> ChrootControlKind.WRITE_DECISION
        else -> throw IllegalArgumentException("Invalid runtime control type")
    }

    private fun requestInputEof(execution: Execution) {
        if (!authority.withLock { canRunLocked(execution) }) return
        execution.inputLock.lock()
        try {
            if (execution.stopOnly || execution.finished || execution.exitReceived) return
            execution.eofRequested = true
            flushInputEofLocked(execution)
        } finally {
            execution.inputLock.unlock()
        }
    }

    private fun flushInputEof(execution: Execution) {
        execution.inputLock.lock()
        try {
            flushInputEofLocked(execution)
        } finally {
            execution.inputLock.unlock()
        }
    }

    private fun flushInputEofLocked(execution: Execution) {
        if (!execution.eofRequested || execution.eofSent || !execution.go ||
            execution.stopOnly || execution.finished || execution.exitReceived) return
        try {
            val process = execution.process ?: throw IOException("Runtime input is unavailable")
            ChrootWireProtocol.write(process.outputStream, ChrootFrameType.STDIN_EOF)
            execution.eofSent = true
        } catch (_: Exception) {
            execution.stopAudit.recordReason(ChrootStopReason.INPUT_IO_FAILED)
            recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.INPUT_WRITE)
            requestStop(execution, ChrootStopReason.INPUT_IO_FAILED)
            throw IOException("Runtime input channel is unavailable")
        }
    }

    private fun sendInput(execution: Execution, type: ChrootFrameType, body: ByteArray) {
        if (!authority.withLock { canRunLocked(execution) && execution.go }) throw IOException("Runtime input is unavailable")
        execution.inputLock.lock()
        try {
            if (execution.stopOnly || execution.finished || !execution.go || execution.eofRequested) {
                throw IOException("Runtime input is unavailable")
            }
            val process = execution.process ?: throw IOException("Runtime input is unavailable")
            ChrootWireProtocol.write(process.outputStream, type, body)
        } catch (_: Exception) {
            execution.stopAudit.recordReason(ChrootStopReason.INPUT_IO_FAILED)
            recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.INPUT_WRITE)
            requestStop(execution, ChrootStopReason.INPUT_IO_FAILED)
            throw IOException("Runtime input channel is unavailable")
        } finally {
            execution.inputLock.unlock()
        }
    }

    private fun discardWriteReviewLocked(execution: Execution) {
        val request = execution.pendingWrite ?: return
        execution.pendingWrite = null
        writeReviews.withdraw(request)
        execution.reviewJob?.cancel()
        execution.reviewJob = null
    }

    private fun reviewingLocked(execution: Execution): Boolean =
        execution.spec.reviewedFileView && execution.controlAuthenticated && execution.ready && execution.go &&
            !execution.exitReceived && !execution.nativeStopReceived && !execution.wrapperExited && !execution.stdoutEnded &&
            canRunLocked(execution)

    private fun beginWriteReviewLocked(execution: Execution, review: ChrootWriteReview): Boolean {
        if (!reviewingLocked(execution) || execution.pendingWrite != null || review.id <= execution.lastReviewId) return false
        val owner = execution.lease.owner
        if (owner != execution.spec.ownerIdentity || !owner.startsWith("chat:")) return false
        val file = execution.spec.reviewedFile
        if (execution.spec.reviewedHostDirectory) {
            if (!ChrootHostViewPolicy.permitsWriteLabel(review.path)) return false
        } else if (file == null || file.readOnly || review.path != file.path) return false
        val request = ChrootPendingWriteReview(owner.removePrefix("chat:"), execution.spec.launchId, review)
        val started = clock()
        val choice = writeReviews.open(request) ?: return false
        execution.pendingWrite = request
        execution.lastReviewId = review.id
        // The frame reader must keep draining EXIT, STOP_REASON and EOF while the user decides.
        execution.reviewJob = scope.launch(dispatcher) {
            try {
                val allow = withTimeoutOrNull(REVIEW_TIMEOUT_MS) { choice.await() } == true
                if (allow && execution.checkMountAccess != null && !sourceValid(execution.checkMountAccess)) {
                    requestStop(execution, ChrootStopReason.SOURCE_REVOKED)
                    return@launch
                }
                val failed = authority.withLock {
                    if (execution.pendingWrite !== request || !reviewingLocked(execution)) return@withLock false
                    val validTime = clock() - started in 0L until REVIEW_TIMEOUT_MS
                    val body = ChrootWireProtocol.writeDecision(review.id, allow && validTime)
                    writeReviews.withdraw(request)
                    execution.pendingWrite = null
                    execution.reviewJob = null
                    (!attemptControl(execution, ChrootFrameType.WRITE_DECISION, body)).also {
                        if (it) markStopOnlyLocked(execution, ChrootStopReason.CONTROL_SEND_FAILED)
                    }
                }
                if (failed) {
                    recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.CONTROL_WRITE)
                    stopExecution(execution)
                }
            } finally {
                authority.withLock {
                    if (execution.pendingWrite === request) {
                        execution.pendingWrite = null
                        execution.reviewJob = null
                        writeReviews.withdraw(request)
                    }
                }
            }
        }
        return true
    }

    private suspend fun readFrames(execution: Execution, process: Process) {
        var stage = ChrootRuntimeFailureStage.FRAME_READ
        try {
            while (!execution.finished) {
                stage = ChrootRuntimeFailureStage.FRAME_READ
                val frame = ChrootWireProtocol.read(process.inputStream)
                if (frame == null) {
                    val complete = authority.withLock {
                        execution.stdoutEnded = true
                        execution.cleanupEvidence != null && execution.ready
                    }
                    if (complete) tryFinish(execution) else {
                        execution.stopAudit.recordReason(ChrootStopReason.OUTPUT_IO_FAILED)
                        recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDOUT_EOF)
                        failChannel(execution, ChrootStopReason.OUTPUT_IO_FAILED)
                    }
                    return
                }
                stage = ChrootRuntimeFailureStage.FRAME_SEQUENCE
                if (frame.type == ChrootFrameType.ERROR) {
                    val failure = ChrootRuntimeFailure.nativeError(frame.body)
                    execution.stopAudit.recordReason(if (failure.nativeFailureObserved) ChrootStopReason.NATIVE_FAILURE else ChrootStopReason.PROTOCOL_FAILED)
                    recordNativeFailure(execution, failure)
                    recordFailure(execution, failure)
                }
                var observedFailure: ChrootRuntimeFailure? = null
                val accepted = authority.withLock {
                    if (execution.finished || execution.cleanupEvidence != null) return@withLock false
                    when (frame.type) {
                        ChrootFrameType.READY -> {
                            if (execution.ready || execution.nativeStopReceived) false else if (!MessageDigest.isEqual(frame.body, execution.spec.token())) {
                                observedFailure = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.PROTOCOL, ChrootRuntimeFailureStage.READY_TOKEN)
                                false
                            } else {
                                execution.ready = true
                                execution.prepared.complete(Unit)
                                true
                            }
                        }
                        ChrootFrameType.STATS -> if (!execution.go || execution.exitReceived) false else {
                            execution.resources.accept(frame.body, clock())
                            true
                        }
                        ChrootFrameType.WRITE_REVIEW -> beginWriteReviewLocked(execution, ChrootWireProtocol.writeReview(frame.body))
                        ChrootFrameType.STDOUT, ChrootFrameType.STDERR -> execution.go && !execution.exitReceived &&
                            execution.handle.appendOutput(frame.type == ChrootFrameType.STDERR, frame.body).also {
                                if (!it) observedFailure = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.PROTOCOL, ChrootRuntimeFailureStage.OUTPUT_BUFFER)
                            }
                        ChrootFrameType.EXIT -> {
                            val cancelledBeforeGo = execution.stopOnly && execution.controlAuthenticated &&
                                execution.ready && execution.stopSent && !execution.go
                            if (execution.exitReceived || (!execution.go && !cancelledBeforeGo)) false else {
                                val result = ChrootWireProtocol.exit(frame.body)
                                execution.stopAudit.recordReason(if (result.signal == null) ChrootStopReason.NATURAL_EXIT else ChrootStopReason.TASK_SIGNAL_EXIT)
                                execution.exitReceived = true
                                execution.heartbeatJob?.cancel()
                                discardWriteReviewLocked(execution)
                                // The bootstrap can exit after STOP without ever executing the
                                // requested command. Its exit is not a successful task execution.
                                execution.handle.completeTask(if (execution.go) ChrootTaskResult.Exited(result)
                                    else ChrootTaskResult.Unknown)
                                true
                            }
                        }
                        ChrootFrameType.CLEANUP -> {
                            if (!execution.ready || (!execution.exitReceived && !execution.stopOnly)) false else {
                                execution.cleanupEvidence = ChrootWireProtocol.cleanup(frame.body)
                                if (execution.cleanupEvidence == ChrootCleanupResult.UNKNOWN) {
                                    observedFailure = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.CLEANUP, ChrootRuntimeFailureStage.CLEANUP_EVIDENCE)
                                }
                                markStopOnlyLocked(execution, ChrootStopReason.CLEANUP_RECEIVED)
                                true
                            }
                        }
                        ChrootFrameType.STOP_REASON -> execution.stopAudit.recordNativeStop(ChrootWireProtocol.stopReason(frame.body)).also {
                            if (it) {
                                execution.nativeStopReceived = true
                                markStopOnlyLocked(execution, ChrootStopReason.NATIVE_STOP)
                            }
                        }
                        else -> false
                    }.also { valid ->
                        if (!valid) markStopOnlyLocked(execution, ChrootStopReason.PROTOCOL_FAILED)
                    }
                }
                observedFailure?.let { recordFailure(execution, it) }
                if (!accepted) {
                    execution.stopAudit.recordReason(ChrootStopReason.PROTOCOL_FAILED)
                    recordFailure(execution, ChrootRuntimeFailureKind.PROTOCOL, ChrootRuntimeFailureStage.FRAME_SEQUENCE)
                    failChannel(execution, ChrootStopReason.PROTOCOL_FAILED)
                    return
                }
                if (frame.type == ChrootFrameType.STOP_REASON) {
                    scope.launch(dispatcher) { stopExecution(execution) }
                    if (execution.stopAudit.snapshot().nativeStop?.reason == ChrootNativeStopReason.LEASE_EXPIRED) {
                        warnHeartbeat(execution, HeartbeatEvent.LEASE_EXPIRED)
                    }
                }
                if (frame.type == ChrootFrameType.CLEANUP || frame.type == ChrootFrameType.EXIT) {
                    scheduleStopDeadline(execution,
                        if (frame.type == ChrootFrameType.EXIT) ChrootStopTrigger.TASK_EXIT else ChrootStopTrigger.CLEANUP)
                    tryFinish(execution)
                }
            }
        } catch (failure: Exception) {
            val kind = if (failure is ProtocolException) ChrootRuntimeFailureKind.PROTOCOL else ChrootRuntimeFailureKind.TRANSPORT
            val reason = if (kind == ChrootRuntimeFailureKind.PROTOCOL) ChrootStopReason.PROTOCOL_FAILED else ChrootStopReason.OUTPUT_IO_FAILED
            execution.stopAudit.recordReason(reason)
            recordFailure(execution, kind, stage)
            failChannel(execution, reason)
        }
    }

    private fun readHelperErrors(execution: Execution, process: Process) {
        try {
            val input = process.errorStream
            val first = input.read()
            if (first >= 0) {
                execution.stopAudit.recordReason(ChrootStopReason.OUTPUT_IO_FAILED)
                recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDERR)
                requestStop(execution, ChrootStopReason.OUTPUT_IO_FAILED)
                try {
                    val available = input.available()
                    if (available in 0..254) {
                        val bytes = ByteArray(available + 1)
                        bytes[0] = first.toByte()
                        if (available == 0 || input.read(bytes, 1, available) == available) {
                            ChrootRuntimeFailure.nativeStderr(bytes)?.let { recordNativeFailure(execution, it) }
                        }
                    }
                } finally {
                    completeFinal(execution, ChrootCleanupResult.UNKNOWN)
                }
            } else {
                authority.withLock { execution.helperErrorsEnded = true }
                tryFinish(execution)
            }
        } catch (_: Exception) {
            if (!execution.finished) {
                execution.stopAudit.recordReason(ChrootStopReason.OUTPUT_IO_FAILED)
                recordFailure(execution, ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDERR_READ)
                failChannel(execution, ChrootStopReason.OUTPUT_IO_FAILED)
            }
        }
    }

    private fun requestStop(execution: Execution, reason: ChrootStopReason?) {
        authority.withLock { markStopOnlyLocked(execution, reason) }
        scope.launch(dispatcher) { stopExecution(execution) }
    }

    private fun markStopOnlyLocked(execution: Execution, reason: ChrootStopReason?) {
        reason?.let { execution.stopAudit.recordReason(it) }
        execution.stopOnly = true
        execution.heartbeatJob?.cancel()
        discardWriteReviewLocked(execution)
        (execution.process as? ChrootBrokerProcess)?.cancelPendingLaunch()
        execution.handle.markStopOnly()
    }

    private fun stopExecution(execution: Execution) {
        var claimedBeforeIntent = false
        val undispatched = authority.withLock {
            if (execution.finished) return@withLock null
            if (!execution.intentReserved) {
                claimedBeforeIntent = claimFinalLocked(execution, ChrootCleanupResult.VERIFIED)
                true
            } else if ((execution.process as? ChrootBrokerProcess)?.wasCancelledBeforeDispatch == true) true
            else {
                // STOP before native READY can abort enrollment and cannot provide the existing
                // cleanup proof. Keep both listener and stdin alive while the cancelled startup
                // reaches READY, without allowing GO. The original deadline still bounds this wait.
                if (execution.controlAuthenticated && execution.ready && !execution.stopSent) {
                    val control = execution.control
                    val sent = attemptControl(execution, ChrootFrameType.STOP)
                    execution.stopSent = sent
                    if (!sent) runCatching { control?.close() }
                }
                false
            }
        } ?: return
        if (claimedBeforeIntent) publishFinal(execution, ChrootCleanupResult.VERIFIED)
        else if (undispatched) completeFinal(execution, ChrootCleanupResult.VERIFIED)
        else scheduleStopDeadline(execution)
    }

    private fun scheduleStopDeadline(execution: Execution, trigger: ChrootStopTrigger = ChrootStopTrigger.STOP) {
        val schedule = authority.withLock {
            if (execution.finished || execution.stopScheduled) false else {
                execution.stopScheduled = true
                execution.stopTrigger = trigger
                true
            }
        }
        if (schedule) scope.launch(dispatcher) {
            val deadline = clock() + cleanupTimeoutMs
            delay((deadline - clock()).coerceIn(1L, cleanupTimeoutMs))
            val decision = authority.withLock {
                if (execution.finished) null else {
                    // EOF/status collectors may have published their proof just before this
                    // deadline without yet reaching tryFinish. Decide and claim under one gate.
                    val complete = completionResultLocked(execution)
                    val result = complete ?: ChrootCleanupResult.UNKNOWN
                    if (complete == null) execution.completionEvidence = completionEvidenceLocked(execution)
                    if (claimFinalLocked(execution, result)) result to (complete == null) else null
                }
            } ?: return@launch
            if (decision.second) {
                recordFailure(execution, ChrootRuntimeFailureKind.TIMEOUT, ChrootRuntimeFailureStage.STOP_DEADLINE)
            }
            publishFinal(execution, decision.first)
        }
    }

    private fun completionEvidenceLocked(execution: Execution): ChrootCompletionEvidence {
        var flags = 0
        if (execution.ready) flags = flags or ChrootCompletionEvidence.READY
        if (execution.go) flags = flags or ChrootCompletionEvidence.GO
        if (execution.exitReceived) flags = flags or ChrootCompletionEvidence.TASK_EXIT
        if (execution.cleanupEvidence != null) flags = flags or ChrootCompletionEvidence.CLEANUP_SEEN
        if (execution.cleanupEvidence == ChrootCleanupResult.VERIFIED) flags = flags or ChrootCompletionEvidence.CLEANUP_VERIFIED
        if (execution.stdoutEnded) flags = flags or ChrootCompletionEvidence.STDOUT_ENDED
        if (execution.helperErrorsEnded) flags = flags or ChrootCompletionEvidence.STDERR_ENDED
        if (execution.wrapperExited) flags = flags or ChrootCompletionEvidence.HELPER_EXITED
        if (execution.wrapperStatusVerified) flags = flags or ChrootCompletionEvidence.HELPER_STATUS_VERIFIED
        return ChrootCompletionEvidence(checkNotNull(execution.stopTrigger), flags)
    }

    private fun recordFailure(execution: Execution, kind: ChrootRuntimeFailureKind, stage: ChrootRuntimeFailureStage) =
        recordFailure(execution, ChrootRuntimeFailure.local(kind, stage))

    private fun recordFailure(execution: Execution, failure: ChrootRuntimeFailure) {
        val journalObserved = failure.journalFailure?.let { journal ->
            synchronized(execution) {
                if (execution.journalFailure == null) {
                    execution.journalFailure = journal
                    true
                } else false
            }
        } == true
        if (execution.handle.recordFailure(failure) || journalObserved) reportDiagnostic(execution)
    }

    private fun recordNativeFailure(execution: Execution, failure: ChrootRuntimeFailure) {
        if (execution.handle.recordNativeFailure(failure)) reportDiagnostic(execution)
    }

    private fun reportDiagnostic(execution: Execution, cleanup: ChrootCleanupResult? = null) {
        val store = diagnostics ?: return
        val failure = execution.handle.failure.value?.let {
            if (it.journalFailure == null) it.copy(journalFailure = execution.journalFailure) else it
        }
        val nativeFailure = execution.handle.nativeFailure.value
        val cleanupEvidence = cleanup ?: execution.handle.cleanupState.value
        val completionEvidence = execution.completionEvidence
        val stopAudit = execution.stopAudit.snapshot()
        // Never put diagnostic disk I/O inside the authority gate or delay STOP/UNKNOWN publication.
        scope.launch(dispatcher) {
            store.record(execution.spec.instanceId, execution.spec.launchId, failure, nativeFailure, cleanupEvidence, completionEvidence, stopAudit)
        }
    }

    private fun failChannel(execution: Execution, reason: ChrootStopReason) {
        requestStop(execution, reason)
        // Only the broker's successful pending->cancelled CAS proves no START was committed.
        // A dead/failed process, missing descriptor reply or absent PID is not such proof.
        val undispatched = (execution.process as? ChrootBrokerProcess)?.wasCancelledBeforeDispatch == true
        completeFinal(execution, if (undispatched) ChrootCleanupResult.VERIFIED else ChrootCleanupResult.UNKNOWN)
    }

    private fun completionResultLocked(execution: Execution): ChrootCleanupResult? =
        if (execution.finished || !execution.stdoutEnded || !execution.helperErrorsEnded || !execution.wrapperExited) null
        else if (!execution.wrapperStatusVerified) ChrootCleanupResult.UNKNOWN
        else execution.cleanupEvidence ?: ChrootCleanupResult.UNKNOWN

    private fun tryFinish(execution: Execution) {
        val result = authority.withLock {
            completionResultLocked(execution)?.takeIf { claimFinalLocked(execution, it) }
        } ?: return
        publishFinal(execution, result)
    }

    private fun finishUnstarted(execution: Execution) {
        if (execution.process != null || execution.birthAttempted) {
            failChannel(execution, ChrootStopReason.STARTUP_FAILED)
            return
        }
        completeFinal(execution, ChrootCleanupResult.VERIFIED)
    }

    private fun claimFinalLocked(execution: Execution, proposed: ChrootCleanupResult): Boolean {
        if (execution.finished) return false
        execution.finished = true
        markStopOnlyLocked(execution, null)
        if (proposed == ChrootCleanupResult.UNKNOWN) {
            uncertainInstances.add(execution.spec.instanceId)
            localBlocked.value = uncertainInstances.toSet()
        }
        return true
    }

    private fun completeFinal(execution: Execution, proposed: ChrootCleanupResult) {
        if (authority.withLock { claimFinalLocked(execution, proposed) }) publishFinal(execution, proposed)
    }

    private fun publishFinal(execution: Execution, proposed: ChrootCleanupResult) {
        scope.launch(dispatcher) {
            var result = proposed
            try {
                if (execution.journaled) recovery.recordCleanup(execution.spec.launchId, result)
            } catch (failure: Exception) {
                recordFailure(execution, ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.CLEANUP,
                    ChrootRuntimeFailureStage.CLEANUP_JOURNAL, failure as? ChrootJournalException))
                result = ChrootCleanupResult.UNKNOWN
            }
            authority.withLock {
                if (result == ChrootCleanupResult.UNKNOWN) {
                    uncertainInstances.add(execution.spec.instanceId)
                    localBlocked.value = uncertainInstances.toSet()
                }
                if (active[execution.spec.launchId] === execution) active.remove(execution.spec.launchId)
                changedLocked()
            }
            runCatching { execution.control?.close() }
            execution.handle.completeTask(ChrootTaskResult.Unknown)
            execution.handle.completeCleanup(result)
            reportDiagnostic(execution, result)
            val process = execution.process
            if (result == ChrootCleanupResult.VERIFIED && process != null && !process.isAlive) {
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            } else if (result == ChrootCleanupResult.UNKNOWN && process != null) {
                scope.launch(dispatcher) { runCatching { process.outputStream.close() } }
                scope.launch(dispatcher) { runCatching { process.inputStream.close() } }
                scope.launch(dispatcher) { runCatching { process.errorStream.close() } }
            }
        }
    }

    private fun sourceValid(check: () -> Unit): Boolean = try {
        check()
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Wait for the helper wrapper to exit or the launch to finish. The broker process latches its exit, so a
     * long-running CHROOT terminal blocks one IO thread instead of waking a dispatcher every 20 ms for hours.
     * Other Process implementations keep the original short poll.
     */
    private suspend fun awaitHelperExit(process: Process, finished: () -> Boolean) {
        if (process is ChrootBrokerProcess) {
            while (!finished()) {
                val exited = runInterruptible(Dispatchers.IO) { process.waitFor(HELPER_EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }
                if (exited) return
            }
        } else {
            while (process.isAlive && !finished()) delay(20L)
        }
    }

    private companion object {
        val sharedHeartbeatDispatcher: CoroutineDispatcher by lazy {
            ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(64),
                { task -> Thread(task, "chroot-heartbeat").apply { isDaemon = true } })
                .apply { allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()
        }
        const val MAX_BROKER_JOBS = 32
        val sharedHeartbeatMountDispatcher: CoroutineDispatcher by lazy {
            ThreadPoolExecutor(0, MAX_BROKER_JOBS, 30L, TimeUnit.SECONDS, SynchronousQueue(),
                { task -> Thread(task, "chroot-heartbeat-mount").apply { isDaemon = true } }).asCoroutineDispatcher()
        }
        const val START_TIMEOUT_MS = 5_000L
        const val REVIEW_TIMEOUT_MS = 120_000L
        const val HELPER_EXIT_WAIT_MS = 500L
        val NONCE = Regex("[0-9a-f]{24}")
    }
}
