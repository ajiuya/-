package com.aicode.feature.agent.domain.container

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.schmizz.sshj.sftp.SFTPClient
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

internal class SftpChannelPool(
    private val openChannel: suspend (RemoteConnectionIdentity) -> SFTPClient,
    private val checkIdentity: (RemoteConnectionIdentity) -> Unit,
    private val isOpen: (SFTPClient) -> Boolean,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    initialLimit: Int = 3,
    private val idleTimeoutMillis: Long = 30_000
) {
    private sealed interface Ownership
    private class Reservation(val epoch: Long) : Ownership
    private class Entry(
        val client: SFTPClient,
        val identity: RemoteConnectionIdentity,
        val epoch: Long,
        var idleSince: Long = 0
    ) : Ownership

    private class Request(
        val identity: RemoteConnectionIdentity,
        val epoch: Long,
        val context: CoroutineContext
    ) {
        var offer = CompletableDeferred<Ownership>()
        var owned: Ownership? = null
        var failure: Throwable? = null
    }

    private class Effects {
        val closes = mutableListOf<SFTPClient>()
        val offers = mutableListOf<Pair<CompletableDeferred<Ownership>, Ownership>>()
        val failures = mutableListOf<Pair<CompletableDeferred<Ownership>, Throwable>>()
    }

    private val lock = Any()
    private var limit = initialLimit.also { require(it > 0) }
    private var epoch = 0L
    private var identity: RemoteConnectionIdentity? = null
    private val entries = mutableSetOf<Entry>()
    private val reservations = mutableSetOf<Reservation>()
    private val idle = ArrayDeque<Entry>()
    private val queue = ArrayDeque<Request>()
    private val requests = mutableSetOf<Request>()

    init {
        require(idleTimeoutMillis >= 0)
    }

    suspend fun acquire(identity: RemoteConnectionIdentity): Lease {
        val context = currentCoroutineContext()
        val effects = Effects()
        val request = synchronized(lock) {
            context.ensureActive()
            checkIdentity(identity)
            if (this.identity !== identity) {
                resetLocked(effects)
                this.identity = identity
            }
            Request(identity, epoch, context).also {
                requests += it
                queue.addLast(it)
                dispatchLocked(effects)
            }
        }
        try {
            finish(effects)
            while (true) {
                val entry = when (val owned = request.offer.await()) {
                    is Reservation -> create(request, owned)
                    is Entry -> owned
                }
                val open = try {
                    isOpen(entry.client)
                } catch (failure: Throwable) {
                    discard(request, entry)
                    throw failure
                }
                if (!open) {
                    retry(request, entry)
                    continue
                }
                return synchronized(lock) {
                    checkRequestLocked(request)
                    if (request.owned !== entry || entry !in entries) {
                        throw CancellationException("SFTP channel ownership changed")
                    }
                    Lease(entry.client, identity) { invalid -> release(entry, invalid) }.also {
                        request.owned = null
                        requests.remove(request)
                    }
                }
            }
        } finally {
            reclaim(request)
        }
    }

    fun updateLimit(limit: Int) {
        require(limit > 0)
        val effects = Effects()
        synchronized(lock) {
            this.limit = limit
            trimIdleLocked(effects)
            dispatchLocked(effects)
        }
        finish(effects)
    }

    fun reset() {
        val effects = Effects()
        synchronized(lock) { resetLocked(effects) }
        finish(effects)
    }

    fun sweepIdle() {
        val now = nowMillis()
        val effects = Effects()
        synchronized(lock) {
            if (entries.size > 1) {
                idle.firstOrNull { now - it.idleSince >= idleTimeoutMillis }
                    ?.let { retireLocked(it, effects) }
            }
        }
        finish(effects)
    }

    private suspend fun create(request: Request, reservation: Reservation): Entry {
        synchronized(lock) {
            checkRequestLocked(request)
            if (request.owned !== reservation || reservation !in reservations) {
                throw CancellationException("SFTP channel reservation expired")
            }
        }
        val client = openChannel(request.identity)
        val effects = Effects()
        try {
            return synchronized(lock) {
                checkRequestLocked(request)
                if (reservation.epoch != epoch || request.owned !== reservation || !reservations.remove(reservation)) {
                    throw CancellationException("SFTP channel reservation expired")
                }
                Entry(client, request.identity, epoch).also {
                    entries += it
                    request.owned = it
                }
            }
        } catch (failure: Throwable) {
            effects.closes += client
            try {
                finish(effects)
            } catch (closeFailure: Throwable) {
                if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private fun retry(request: Request, entry: Entry) {
        val effects = Effects()
        try {
            synchronized(lock) {
                if (request.owned === entry) {
                    request.owned = null
                    retireLocked(entry, effects)
                }
                checkRequestLocked(request)
                request.offer = CompletableDeferred()
                queue.addLast(request)
                dispatchLocked(effects)
            }
        } finally {
            finish(effects)
        }
    }

    private fun discard(request: Request, entry: Entry) {
        val effects = Effects()
        synchronized(lock) {
            if (request.owned === entry) {
                request.owned = null
                retireLocked(entry, effects)
                dispatchLocked(effects)
            }
        }
        finish(effects)
    }

    private fun reclaim(request: Request) {
        val now = nowMillis()
        val effects = Effects()
        synchronized(lock) {
            queue.remove(request)
            requests.remove(request)
            when (val owned = request.owned) {
                is Reservation -> reservations.remove(owned)
                is Entry -> {
                    if (request.failure != null) retireLocked(owned, effects)
                    else returnLocked(owned, now, effects)
                }
                null -> Unit
            }
            request.owned = null
            dispatchLocked(effects)
        }
        finish(effects)
    }

    private fun release(entry: Entry, invalid: Boolean) {
        val now = nowMillis()
        val effects = Effects()
        synchronized(lock) {
            if (invalid) retireLocked(entry, effects)
            else returnLocked(entry, now, effects)
            dispatchLocked(effects)
        }
        finish(effects)
    }

    private fun returnLocked(entry: Entry, now: Long, effects: Effects) {
        if (entry !in entries) return
        if (entry.epoch != epoch || entry.identity !== identity || entries.size + reservations.size > limit) {
            retireLocked(entry, effects)
        } else {
            entry.idleSince = now
            idle.addLast(entry)
        }
    }

    private fun retireLocked(entry: Entry, effects: Effects) {
        if (!entries.remove(entry)) return
        idle.remove(entry)
        effects.closes += entry.client
    }

    private fun trimIdleLocked(effects: Effects) {
        while (entries.size + reservations.size > limit && idle.isNotEmpty()) {
            retireLocked(idle.first, effects)
        }
    }

    private fun dispatchLocked(effects: Effects) {
        while (queue.isNotEmpty()) {
            val request = queue.first
            try {
                checkRequestLocked(request)
            } catch (failure: Throwable) {
                queue.removeFirst()
                requests.remove(request)
                request.failure = failure
                effects.failures += request.offer to failure
                continue
            }
            val owned = if (idle.isNotEmpty()) {
                idle.removeFirst()
            } else if (entries.size + reservations.size < limit) {
                Reservation(epoch).also { reservations += it }
            } else {
                break
            }
            queue.removeFirst()
            request.owned = owned
            effects.offers += request.offer to owned
        }
    }

    private fun checkRequestLocked(request: Request) {
        request.failure?.let { throw it }
        request.context.ensureActive()
        if (request.epoch != epoch || request.identity !== identity) {
            throw CancellationException("SFTP pool generation changed")
        }
        try {
            checkIdentity(request.identity)
        } catch (failure: Throwable) {
            request.failure = failure
            throw failure
        }
    }

    private fun resetLocked(effects: Effects) {
        epoch++
        identity = null
        effects.closes += entries.map { it.client }
        requests.forEach {
            val failure = CancellationException("SFTP pool reset")
            it.failure = failure
            it.owned = null
            effects.failures += it.offer to failure
        }
        entries.clear()
        reservations.clear()
        idle.clear()
        queue.clear()
        requests.clear()
    }

    private fun finish(effects: Effects) {
        var fatal: Throwable? = null
        effects.closes.forEach {
            try {
                it.close()
            } catch (failure: Throwable) {
                if (failure is CancellationException || failure is Error) {
                    if (fatal == null) fatal = failure
                    else if (fatal !== failure) fatal!!.addSuppressed(failure)
                }
            }
        }
        effects.failures.forEach { (offer, failure) -> offer.completeExceptionally(failure) }
        effects.offers.forEach { (offer, owned) -> offer.complete(owned) }
        fatal?.let { throw it }
    }

    internal class Lease internal constructor(
        val client: SFTPClient,
        val identity: RemoteConnectionIdentity,
        private val release: (Boolean) -> Unit
    ) : AutoCloseable {
        private val returned = AtomicBoolean()

        override fun close() {
            if (returned.compareAndSet(false, true)) release(false)
        }

        fun invalidate() {
            if (returned.compareAndSet(false, true)) release(true)
        }
    }
}
