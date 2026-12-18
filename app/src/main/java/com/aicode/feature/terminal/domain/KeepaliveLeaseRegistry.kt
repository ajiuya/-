package com.aicode.feature.terminal.domain

internal class KeepaliveLeaseRegistry(private val nowMillis: () -> Long) {
    private data class Lease(val cpu: Boolean, val network: Boolean, val expiresAt: Long? = null)

    data class Snapshot(
        val persistent: Boolean,
        val ownerCount: Int,
        val serviceRequired: Boolean,
        val cpuRequired: Boolean,
        val wifiRequired: Boolean,
        val foreground: Boolean,
        val startPending: Boolean,
        val suspended: Boolean,
        val recoveryAttempts: Int = 0,
        val recoveryPending: Boolean = false,
        val recoveryExhausted: Boolean = false,
        val cpuLockHeld: Boolean = false,
        val wifiLockHeld: Boolean = false,
        val cpuLockRetryAttempts: Int = 0,
        val cpuLockRetryPending: Boolean = false,
        val cpuLockRetryExhausted: Boolean = false,
        val wifiLockRetryAttempts: Int = 0,
        val wifiLockRetryPending: Boolean = false,
        val wifiLockRetryExhausted: Boolean = false
    ) {
        val protected: Boolean get() = serviceRequired && foreground
        val activeRequired: Boolean get() = cpuRequired || wifiRequired
    }

    private val owners = mutableMapOf<String, Lease>()
    private var persistent = false
    private var persistentRevision = 0L
    private var foreground = false
    private var startPending = false
    private var suspended = false
    private var recoveryAttempts = 0
    private var recoveryPending = false
    private var recoveryExhausted = false
    private var cpuLockHeld = false
    private var wifiLockHeld = false
    private var cpuLockRetryAttempts = 0
    private var cpuLockRetryPending = false
    private var cpuLockRetryExhausted = false
    private var wifiLockRetryAttempts = 0
    private var wifiLockRetryPending = false
    private var wifiLockRetryExhausted = false

    @Synchronized
    fun acquire(owner: String, cpu: Boolean, network: Boolean) {
        require(owner.isNotBlank())
        owners[owner] = Lease(cpu, network)
    }

    @Synchronized
    fun acquireTimed(owner: String, durationMillis: Long, network: Boolean = true): Long {
        require(owner.isNotBlank())
        require(durationMillis > 0)
        val expiresAt = nowMillis() + durationMillis
        owners[owner] = Lease(cpu = true, network = network, expiresAt = expiresAt)
        return expiresAt
    }

    @Synchronized
    fun updateInputNetwork(owner: String, network: Boolean) {
        val current = owners[owner] ?: return
        if (current.expiresAt != null && current.expiresAt > nowMillis()) owners[owner] = current.copy(network = network)
    }

    @Synchronized
    fun expire(owner: String, expiresAt: Long): Boolean {
        if (owners[owner]?.expiresAt != expiresAt || nowMillis() < expiresAt) return false
        owners.remove(owner)
        return true
    }

    @Synchronized
    fun release(owner: String) {
        owners.remove(owner)
    }

    @Synchronized
    fun setPersistent(enabled: Boolean) {
        persistent = enabled
        persistentRevision++
    }

    @Synchronized
    fun persistentRevision(): Long = persistentRevision

    @Synchronized
    fun restorePersistent(expectedRevision: Long): Boolean {
        if (persistentRevision != expectedRevision) return false
        persistent = true
        persistentRevision++
        return true
    }

    @Synchronized
    fun setSuspended(value: Boolean) {
        suspended = value
    }

    @Synchronized
    fun markStartRequested() {
        startPending = true
    }

    @Synchronized
    fun markForeground() {
        foreground = true
        startPending = false
    }

    @Synchronized
    fun markUnavailable() {
        foreground = false
        startPending = false
    }

    @Synchronized
    fun setLockState(
        cpuHeld: Boolean,
        wifiHeld: Boolean,
        cpuRetryAttempts: Int,
        cpuRetryPending: Boolean,
        cpuRetryExhausted: Boolean,
        wifiRetryAttempts: Int,
        wifiRetryPending: Boolean,
        wifiRetryExhausted: Boolean
    ) {
        this.cpuLockHeld = cpuHeld
        this.wifiLockHeld = wifiHeld
        this.cpuLockRetryAttempts = cpuRetryAttempts
        this.cpuLockRetryPending = cpuRetryPending
        this.cpuLockRetryExhausted = cpuRetryExhausted
        this.wifiLockRetryAttempts = wifiRetryAttempts
        this.wifiLockRetryPending = wifiRetryPending
        this.wifiLockRetryExhausted = wifiRetryExhausted
    }

    @Synchronized
    fun setRecoveryState(attempts: Int, pending: Boolean, exhausted: Boolean = false) {
        recoveryAttempts = attempts
        recoveryPending = pending
        recoveryExhausted = exhausted
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val now = nowMillis()
        owners.entries.removeAll { (_, lease) -> lease.expiresAt?.let { it <= now } == true }
        val required = !suspended && (persistent || owners.isNotEmpty())
        return Snapshot(
            persistent = persistent,
            ownerCount = owners.size,
            serviceRequired = required,
            cpuRequired = required && owners.values.any { it.cpu },
            wifiRequired = required && owners.values.any { it.network },
            foreground = foreground,
            startPending = startPending,
            suspended = suspended,
            recoveryAttempts = recoveryAttempts,
            recoveryPending = recoveryPending,
            recoveryExhausted = recoveryExhausted,
            cpuLockHeld = cpuLockHeld,
            wifiLockHeld = wifiLockHeld,
            cpuLockRetryAttempts = cpuLockRetryAttempts,
            cpuLockRetryPending = cpuLockRetryPending,
            cpuLockRetryExhausted = cpuLockRetryExhausted,
            wifiLockRetryAttempts = wifiLockRetryAttempts,
            wifiLockRetryPending = wifiLockRetryPending,
            wifiLockRetryExhausted = wifiLockRetryExhausted
        )
    }
}
