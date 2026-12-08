package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ChrootHostViewInvocation private constructor(
    private val capture: LocalRuntimeCapture,
    private val checkCurrent: () -> Unit
) : AbstractCoroutineContextElement(Key) {
    private val consumed = AtomicBoolean()

    fun consume(current: LocalRuntimeCapture): Boolean {
        checkCurrent()
        capture.checkCurrent()
        require(current === capture) { "Host file view execution source changed" }
        return consumed.compareAndSet(false, true)
    }

    companion object Key : CoroutineContext.Key<ChrootHostViewInvocation> {
        fun forCall(capture: LocalRuntimeCapture, sessionId: String, checkCurrent: () -> Unit): ChrootHostViewInvocation {
            require(capture.owner.kind == RuntimeOwnerKind.AGENT && capture.owner.scopeId == sessionId)
            capture.checkCurrent()
            checkCurrent()
            return ChrootHostViewInvocation(capture, checkCurrent)
        }
    }
}

internal object ChrootHostViewPolicy {
    const val GUEST_ROOT = "/run/ajiu-host"
    private val systemRoots = setOf(
        "/system", "/system_ext", "/vendor", "/product", "/odm", "/oem", "/apex", "/metadata", "/persist",
        "/data/system", "/data/misc", "/data/property"
    )

    private val excludedTrees = setOf(
        "/data/misc/keystore", "/data/misc/vold", "/data/misc/gatekeeper", "/data/misc/credstore", "/data/misc/keychain"
    )
    private val excludedFiles = setOf(
        "/data/system/locksettings.db", "/data/system/locksettings.db-wal", "/data/system/locksettings.db-shm",
        "/data/system/password.key", "/data/system/gesture.key", "/data/system/gatekeeper.password.key",
        "/data/system/gatekeeper.pattern.key"
    )

    fun permitsWriteLabel(path: String): Boolean = systemRoots.any { path.startsWith("$it/") } &&
        path !in excludedFiles && excludedTrees.none { path == it || path.startsWith("$it/") } &&
        path.drop(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." } && '\\' !in path
}
