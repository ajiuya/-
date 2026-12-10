package com.aicode.feature.plugin.data

import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapabilityAccess
import com.aicode.feature.plugin.domain.PluginCapabilityGrant
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginInstallOrigin
import com.aicode.feature.plugin.domain.PluginLoadState
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginManifestParser
import com.aicode.feature.plugin.domain.PluginNativeCapabilityChallenge
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.capabilityPurpose
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

@Singleton
class PluginCapabilityRepository internal constructor(
    private val manager: PluginManager,
    private val clock: () -> Long
) : PluginCapabilityAccess {
    @Inject constructor(manager: PluginManager) : this(manager, System::currentTimeMillis)

    // Legacy fixture compatibility only; storage and cipher parameters are never accessed.
    @Suppress("UNUSED_PARAMETER")
    internal constructor(
        file: File,
        manager: PluginManager,
        encrypt: (ByteArray) -> ByteArray,
        decrypt: (ByteArray) -> ByteArray,
        clock: () -> Long = System::currentTimeMillis
    ) : this(manager, clock)

    private val capLock = Any()
    private var currentPublication = Publication(0, emptyMap())
    private val mutablePublication = MutableStateFlow(currentPublication)
    override val grants: StateFlow<Map<String, PluginCapabilityGrant>> = Grants(mutablePublication)
    private var currentIdentities: Map<String, Identity> = emptyMap()
    private val revoked = HashSet<Identity>()
    private var loadState = PluginLoadState.INITIAL
    private var snapshotRevision = -1L

    private data class Publication(val version: Long, val values: Map<String, PluginCapabilityGrant>)

    private data class Identity(
        val pluginId: String,
        val installRevision: String,
        val contentHash: String,
        val activationEpoch: Long,
        val source: PluginInstallOrigin,
        val capability: PluginCapability,
        val purpose: String
    ) {
        val key: String get() = "$pluginId:${capability.name}"
        fun matches(record: PluginRecord): Boolean = record.id == pluginId &&
            record.installRevision == installRevision && record.contentHash == contentHash &&
            record.activationEpoch == activationEpoch && record.source == source
        fun matches(grant: PluginCapabilityGrant): Boolean = grant.pluginId == pluginId &&
            grant.installRevision == installRevision && grant.contentHash == contentHash &&
            grant.activationEpoch == activationEpoch && grant.source == source &&
            grant.capability == capability && grant.purpose == purpose
        fun grant(token: String, grantedAt: Long) = PluginCapabilityGrant(token, pluginId, installRevision,
            contentHash, activationEpoch, capability, purpose, source, grantedAt)
    }

    init {
        manager.registerSnapshotListener(::reconcile)
    }

    override suspend fun ensureLoaded() {
        manager.ensureLoaded()
    }

    override suspend fun prepareGrant(capture: PluginCapture, capability: PluginCapability): PluginNativeCapabilityChallenge? = withContext(Dispatchers.IO) {
        ensureLoaded()
        if (capture.cleanup || capture.manifest.capabilityPurpose(capability) == null) return@withContext null
        if (!runCatching { capture.checkCurrent() }.isSuccess) return@withContext null
        null
    }

    override suspend fun confirmGrant(nativeToken: String): PluginOperationResult {
        ensureLoaded()
        return failure(PluginErrorCode.TRUST_REQUIRED)
    }

    override suspend fun revoke(pluginId: String, capability: PluginCapability?): PluginOperationResult {
        if (!PluginManifestParser.isValidPluginId(pluginId)) return failure(PluginErrorCode.FIELD_INVALID)
        ensureLoaded()
        val (publication, result) = synchronized(capLock) {
            revoked += currentIdentities.values.filter { it.pluginId == pluginId && (capability == null || it.capability == capability) }
            val publication = stage(currentPublication.values.filterValues { it.pluginId != pluginId || (capability != null && it.capability != capability) })
            publication to if (loadState == PluginLoadState.FAILED) failure(PluginErrorCode.REGISTRY_CORRUPT) else PluginOperationResult.Success
        }
        publish(publication)
        return result
    }

    override fun checkGranted(capture: PluginCapture, capability: PluginCapability): Boolean {
        if (capture.cleanup || !runCatching { capture.checkActive() }.isSuccess) return false
        val grant = grants.value["${capture.id}:${capability.name}"] ?: return false
        return grant.installRevision == capture.installRevision && grant.contentHash == capture.contentHash &&
            grant.activationEpoch == capture.activationEpoch && grant.source == capture.record.source &&
            grant.purpose == capture.manifest.capabilityPurpose(capability)
    }

    private fun reconcile(snapshot: PluginSnapshot) {
        val identities = LinkedHashMap<String, Identity>()
        if (snapshot.loadState == PluginLoadState.LOADED) {
            snapshot.plugins.filter { it.isActive }.forEach { plugin ->
                val record = plugin.record
                val manifest = requireNotNull(plugin.manifest)
                PluginCapability.entries.forEach capabilityLoop@ { capability ->
                    val purpose = manifest.capabilityPurpose(capability) ?: return@capabilityLoop
                    val identity = Identity(record.id, record.installRevision, record.contentHash,
                        record.activationEpoch, record.source, capability, purpose)
                    identities[identity.key] = identity
                }
            }
        }
        val publication = synchronized(capLock) {
            if (snapshot.revision <= snapshotRevision) return
            snapshotRevision = snapshot.revision
            loadState = snapshot.loadState
            currentIdentities = identities
            val records = snapshot.plugins.associate { it.record.id to it.record }
            revoked.removeAll { identity -> records[identity.pluginId]?.let(identity::matches) != true }
            val previous = currentPublication.values
            val next = LinkedHashMap<String, PluginCapabilityGrant>()
            identities.forEach { (key, identity) ->
                if (identity !in revoked) {
                    next[key] = previous[key]?.takeIf(identity::matches)
                        ?: identity.grant(UUID.randomUUID().toString(), clock())
                }
            }
            stage(next)
        }
        publish(publication)
    }

    private fun stage(values: Map<String, PluginCapabilityGrant>): Publication =
        Publication(currentPublication.version + 1, java.util.Collections.unmodifiableMap(LinkedHashMap(values)))
            .also { currentPublication = it }

    private fun publish(publication: Publication) {
        while (true) {
            val previous = mutablePublication.value
            if (previous.version >= publication.version) return
            if (mutablePublication.compareAndSet(previous, publication)) return
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private class Grants(private val source: StateFlow<Publication>) : StateFlow<Map<String, PluginCapabilityGrant>> {
        override val value: Map<String, PluginCapabilityGrant> get() = source.value.values
        override val replayCache: List<Map<String, PluginCapabilityGrant>> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<Map<String, PluginCapabilityGrant>>): Nothing {
            var initialized = false
            var previous: Map<String, PluginCapabilityGrant>? = null
            return source.collect(object : FlowCollector<Publication> {
                override suspend fun emit(value: Publication) {
                    val selected = value.values
                    if (!initialized || previous != selected) {
                        initialized = true
                        previous = selected
                        collector.emit(selected)
                    }
                }
            })
        }
    }

    private fun failure(code: PluginErrorCode) = PluginOperationResult.Failure(listOf(PluginError(code)))

    companion object {
        const val CHALLENGE_TTL = 2 * 60 * 1000L
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
    }
}
