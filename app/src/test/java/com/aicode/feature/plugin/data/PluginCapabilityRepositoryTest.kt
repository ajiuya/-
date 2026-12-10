package com.aicode.feature.plugin.data

import com.aicode.feature.plugin.domain.*
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.plugin.runtime.PluginDependencyImage
import com.aicode.feature.plugin.runtime.PluginDependencyStore
import com.aicode.feature.plugin.runtime.PluginDependencyTarget
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginCapabilityRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private var now = 10_000L
    private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private fun manager() = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "host/registry.json")) { now }
    private fun file() = File(temporary.root, "host/capabilities.enc")
    private fun encrypt(bytes: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(bytes)
    }
    private fun repository(manager: PluginManager) = PluginCapabilityRepository(file(), manager,
        { error("legacy capabilities must not be encrypted") }, { error("legacy capabilities must not be decrypted") }) { now }
    private fun assertAllGranted(repository: PluginCapabilityRepository, capture: PluginCapture) {
        assertEquals(PluginCapability.entries.size, repository.grants.value.size)
        for (capability in PluginCapability.entries) {
            assertTrue(repository.checkGranted(capture, capability))
            val grant = requireNotNull(repository.grants.value["${capture.id}:${capability.name}"])
            assertEquals(capture.id, grant.pluginId)
            assertEquals(capture.installRevision, grant.installRevision)
            assertEquals(capture.contentHash, grant.contentHash)
            assertEquals(capture.activationEpoch, grant.activationEpoch)
            assertEquals(capture.record.source, grant.source)
            assertEquals(capability, grant.capability)
            assertEquals(capture.manifest.capabilityPurpose(capability), grant.purpose)
            assertTrue(PluginRegistryStore.isRevision(grant.token))
        }
    }
    private fun legacyChallenge(capture: PluginCapture, capability: PluginCapability) = PluginNativeCapabilityChallenge(
        UUID.randomUUID().toString(), capture.id, capture.installRevision, capture.contentHash, capture.activationEpoch,
        capability, requireNotNull(capture.manifest.capabilityPurpose(capability)), capture.record.source,
        now + PluginCapabilityRepository.CHALLENGE_TTL
    )
    private fun assertTrustRequired(result: PluginOperationResult) {
        assertTrue(result is PluginOperationResult.Failure)
        assertEquals(listOf(PluginErrorCode.TRUST_REQUIRED), (result as PluginOperationResult.Failure).errors.map { it.code })
    }

    @Test fun enablingPluginSynchronouslyGrantsAllDeclaredCapabilities() = runBlocking<Unit> {
        val manager = manager()
        val repository = repository(manager)
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        assertTrue(repository.grants.value.isEmpty())
        val capture = PluginCoreFixtures.activate(manager)
        assertAllGranted(repository, capture)
        assertTrue(repository.grants.value.values.all { it.grantedAt == now })
        assertFalse(file().exists())
    }

    @Test fun installAndEnablePublishesAllDeclaredGrantsBeforeReturning() = runBlocking<Unit> {
        val manager = manager()
        val repository = repository(manager)
        val preview = (manager.preview(PluginFullContributionFixtures.archive().inputStream()) as PluginPreviewResult.Success).preview
        val result = manager.installAndEnable(preview.token) as PluginInstallResult.Success
        assertTrue(result.plugin.isActive)
        assertAllGranted(repository, requireNotNull(manager.capture(result.plugin.record.id)))
        assertFalse(file().exists())
    }

    @Test fun existingActivePluginGetsContentBoundGrantsWithoutNativeChallenges() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        assertAllGranted(repository, capture)
        val original = repository.grants.value
        for (capability in PluginCapability.entries) {
            repeat(2) {
                assertNull(repository.prepareGrant(capture, capability))
                assertTrue(repository.checkGranted(capture, capability))
            }
            val token = requireNotNull(original["${capture.id}:${capability.name}"]).token
            repeat(2) { assertTrustRequired(repository.confirmGrant(token)) }
        }
        assertTrustRequired(repository.confirmGrant("invented"))
        assertEquals(original, repository.grants.value)
    }

    @Test fun capabilityTokensStayInMemoryAndAreNeverWrittenToTheRegistryOrLegacyStore() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        repository.ensureLoaded()
        val original = repository.grants.value
        assertAllGranted(repository, capture)
        assertFalse(file().exists())
        val registry = File(temporary.root, "host/registry.json").readText()
        original.values.forEach { assertFalse(registry.contains(it.token)) }
        val reloaded = repository(manager)
        reloaded.ensureLoaded()
        assertAllGranted(reloaded, capture)
        original.forEach { (key, grant) -> assertNotEquals(grant.token, reloaded.grants.value[key]?.token) }
        assertFalse(file().exists())
    }

    @Test fun loadingExistingActiveRegistryDefaultsAllDeclaredCapabilitiesWithoutLegacyFile() = runBlocking<Unit> {
        val originalManager = manager()
        PluginCoreFixtures.install(originalManager, PluginFullContributionFixtures.archive())
        val original = PluginCoreFixtures.activate(originalManager)
        val manager = manager()
        val repository = repository(manager)
        assertTrue(repository.grants.value.isEmpty())
        repository.ensureLoaded()
        val capture = requireNotNull(manager.capture(original.id))
        assertEquals(original.installRevision, capture.installRevision)
        assertEquals(original.activationEpoch, capture.activationEpoch)
        assertAllGranted(repository, capture)
        assertFalse(file().exists())
    }

    @Test fun refreshAndRepeatedLoadReuseTokensAndGrantedAtForTheSameFullIdentity() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        repeat(3) {
            now += 1_000
            manager.refresh()
            repository.ensureLoaded()
            assertAllGranted(repository, capture)
            assertEquals(original, repository.grants.value)
        }
        assertEquals(6, original.values.map { it.token }.distinct().size)
    }

    @Test fun snapshotObserversSeeDefaultGrantsDuringActivePublication() = runBlocking<Unit> {
        val manager = manager()
        val repository = repository(manager)
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        var observed = false
        val registration = manager.registerSnapshotListener { snapshot ->
            snapshot.plugins.firstOrNull { it.isActive }?.let { plugin ->
                val capture = requireNotNull(manager.capture(plugin.record.id))
                observed = PluginCapability.entries.all { repository.checkGranted(capture, it) } && repository.grants.value.size == 6
            }
        }
        try {
            PluginCoreFixtures.activate(manager)
            assertTrue(observed)
        } finally { registration.close() }
    }

    @Test fun undeclaredCapabilitiesCannotBeRequestedEvenAfterOrdinaryTrust() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager)
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        repository.ensureLoaded()
        for (capability in PluginCapability.entries) {
            assertNull(repository.prepareGrant(capture, capability))
            assertFalse(repository.checkGranted(capture, capability))
        }
        assertTrustRequired(repository.confirmGrant("invented"))
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test fun disablingClearsGrantsAndReenableDefaultsNewTokensWithoutRevivingOldLeases() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        val stale = legacyChallenge(old, PluginCapability.SHIZUKU)
        assertEquals(PluginOperationResult.Success, manager.disable(old.id))
        assertTrue(repository.grants.value.isEmpty())
        for (capability in PluginCapability.entries) assertFalse(repository.checkGranted(old, capability))
        assertNull(repository.prepareGrant(old, PluginCapability.SHIZUKU))
        assertTrustRequired(repository.confirmGrant(stale.nativeToken))
        manager.refresh()
        assertTrue(repository.grants.value.isEmpty())
        val stoppedManager = manager()
        val stopped = repository(stoppedManager)
        stopped.ensureLoaded()
        assertNull(stoppedManager.capture(old.id))
        assertTrue(stopped.grants.value.isEmpty())
        val enabled = PluginCoreFixtures.activate(manager)
        assertEquals(old.installRevision, enabled.installRevision)
        assertNotEquals(old.activationEpoch, enabled.activationEpoch)
        assertAllGranted(repository, enabled)
        original.forEach { (key, grant) -> assertNotEquals(grant.token, repository.grants.value[key]?.token) }
        for (capability in PluginCapability.entries) assertFalse(repository.checkGranted(old, capability))
        val current = repository.grants.value
        assertTrustRequired(repository.confirmGrant(stale.nativeToken))
        assertEquals(current, repository.grants.value)
        val reloaded = repository(manager)
        reloaded.ensureLoaded()
        assertAllGranted(reloaded, enabled)
    }

    @Test fun sameVersionSameHashReinstallDefaultsFreshGrantsButCannotInheritOldTokensOrChallenges() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        val pending = legacyChallenge(old, PluginCapability.OVERLAY)
        assertEquals(PluginOperationResult.Success, repository.revoke(old.id, PluginCapability.BACKUP))
        assertFalse(repository.checkGranted(old, PluginCapability.BACKUP))
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        assertTrue(repository.grants.value.isEmpty())
        assertNull(repository.prepareGrant(old, PluginCapability.OVERLAY))
        val replacement = PluginCoreFixtures.activate(manager)
        assertEquals(old.contentHash, replacement.contentHash)
        assertNotEquals(old.installRevision, replacement.installRevision)
        assertNotEquals(old.activationEpoch, replacement.activationEpoch)
        assertAllGranted(repository, replacement)
        original.forEach { (key, grant) -> assertNotEquals(grant.token, repository.grants.value[key]?.token) }
        for (capability in PluginCapability.entries) assertFalse(repository.checkGranted(old, capability))
        val current = repository.grants.value
        assertTrustRequired(repository.confirmGrant(pending.nativeToken))
        assertEquals(current, repository.grants.value)
    }

    @Test fun expiredForgedAndTamperedChallengesCannotProduceOrRestoreAGrant() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val expired = legacyChallenge(capture, PluginCapability.BACKUP)
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id, PluginCapability.BACKUP))
        now = expired.expiresAt
        assertTrustRequired(repository.confirmGrant(expired.nativeToken))
        assertFalse(repository.checkGranted(capture, PluginCapability.BACKUP))
        assertNull(repository.prepareGrant(capture, PluginCapability.BACKUP))
        val pending = legacyChallenge(capture, PluginCapability.SHIZUKU)
        val tampered = pending.copy(nativeToken = UUID.randomUUID().toString(), purpose = "forged purpose")
        assertTrustRequired(repository.confirmGrant(tampered.nativeToken))
        assertEquals(5, repository.grants.value.size)
        File(capture.installDir, "extra/unreferenced.js").appendText("changed")
        assertTrustRequired(repository.confirmGrant(pending.nativeToken))
        assertNull(repository.prepareGrant(capture, PluginCapability.SHIZUKU))
        assertTrue(runCatching { capture.checkCurrent() }.isFailure)
        for (capability in PluginCapability.entries) assertFalse(repository.checkGranted(capture, capability))
        assertTrue(repository.grants.value.isEmpty())
        manager.refresh()
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test fun explicitRevokeOnlyAffectsTheSelectedCapabilityAndBlocksSameEpochRefreshAndLegacyApis() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id, PluginCapability.MODEL_ACCESS))
        for (capability in PluginCapability.entries) {
            assertEquals(capability != PluginCapability.MODEL_ACCESS, repository.checkGranted(capture, capability))
        }
        repeat(2) {
            now += 1_000
            repository.ensureLoaded()
            manager.refresh()
            assertNull(repository.prepareGrant(capture, PluginCapability.MODEL_ACCESS))
            assertTrustRequired(repository.confirmGrant(requireNotNull(original["${capture.id}:MODEL_ACCESS"]).token))
            assertFalse(repository.checkGranted(capture, PluginCapability.MODEL_ACCESS))
            assertEquals(original.filterValues { it.capability != PluginCapability.MODEL_ACCESS }, repository.grants.value)
        }
        assertFalse(file().exists())
        assertEquals(PluginOperationResult.Success, manager.disable(capture.id))
        val enabled = PluginCoreFixtures.activate(manager)
        assertAllGranted(repository, enabled)
        assertFalse(repository.checkGranted(capture, PluginCapability.MODEL_ACCESS))
    }

    @Test fun revokingAllBlocksEveryDeclaredCapabilityUntilANewActivationEpoch() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id))
        manager.refresh()
        repository.ensureLoaded()
        for (capability in PluginCapability.entries) {
            assertNull(repository.prepareGrant(capture, capability))
            assertFalse(repository.checkGranted(capture, capability))
        }
        original.values.forEach { assertTrustRequired(repository.confirmGrant(it.token)) }
        assertTrue(repository.grants.value.isEmpty())
        assertEquals(PluginOperationResult.Success, manager.disable(capture.id))
        val enabled = PluginCoreFixtures.activate(manager)
        assertAllGranted(repository, enabled)
        original.forEach { (key, grant) -> assertNotEquals(grant.token, repository.grants.value[key]?.token) }
    }

    @Test fun revokeBeforeRepositoryLoadBlocksTheLoadedIdentityWithoutTouchingLegacyStorage() = runBlocking<Unit> {
        val originalManager = manager()
        PluginCoreFixtures.install(originalManager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(originalManager)
        val manager = manager()
        val repository = repository(manager)
        assertEquals(PluginOperationResult.Success, repository.revoke(old.id, PluginCapability.OVERLAY))
        val capture = requireNotNull(manager.capture(old.id))
        assertEquals(old.activationEpoch, capture.activationEpoch)
        manager.refresh()
        assertFalse(repository.checkGranted(capture, PluginCapability.OVERLAY))
        assertTrue(repository.checkGranted(capture, PluginCapability.BACKUP))
        assertEquals(5, repository.grants.value.size)
        assertFalse(file().exists())
    }

    @Test fun cleanupCaptureCanNeverReceiveOrReuseCapabilities() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        assertAllGranted(repository, capture)
        var called = false
        manager.registerLifecycleSink { event ->
            called = true
            assertTrue(event.capture.cleanup)
            assertFalse(repository.checkGranted(event.capture, PluginCapability.BACKUP))
            assertNull(repository.prepareGrant(event.capture, PluginCapability.BACKUP))
            assertTrustRequired(repository.confirmGrant(legacyChallenge(event.capture, PluginCapability.BACKUP).nativeToken))
            assertTrue(repository.grants.value.isEmpty())
        }
        assertEquals(PluginOperationResult.Success, manager.disable(capture.id))
        assertTrue(called)
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test fun damagedLegacyEncryptedStoreIsIgnoredAndPreservedWithoutCipherAccess() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val damaged = encrypt("not a capability document".toByteArray()).apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        file().writeBytes(damaged)
        val repository = repository(manager)
        repository.ensureLoaded()
        assertAllGranted(repository, capture)
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id, PluginCapability.BACKUP))
        manager.refresh()
        assertFalse(repository.checkGranted(capture, PluginCapability.BACKUP))
        assertArrayEquals(damaged, file().readBytes())
        assertEquals(PluginOperationResult.Success, manager.disable(capture.id))
        assertTrue(repository.grants.value.isEmpty())
        assertArrayEquals(damaged, file().readBytes())
    }

    @Test fun legacyStoreSymlinkAndTargetAreNeverFollowedReplacedOrDeleted() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val outside = temporary.newFile().apply { writeText("keep") }
        Files.createSymbolicLink(file().toPath(), outside.toPath())
        val repository = repository(manager)
        repository.ensureLoaded()
        assertAllGranted(repository, capture)
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id))
        manager.refresh()
        assertTrue(repository.grants.value.isEmpty())
        assertTrue(Files.isSymbolicLink(file().toPath()))
        assertEquals(outside.toPath(), Files.readSymbolicLink(file().toPath()))
        assertEquals("keep", outside.readText())
        assertEquals(PluginOperationResult.Success, manager.disable(capture.id))
        assertAllGranted(repository, PluginCoreFixtures.activate(manager))
        assertTrue(Files.isSymbolicLink(file().toPath()))
        assertEquals("keep", outside.readText())
    }

    @Test fun legacyStoragePathIsNotInspectedAndItsParentIsNeverCreated() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val legacy = object : File(temporary.root, "unused-parent/capabilities.enc") {
            override fun toPath(): java.nio.file.Path = error("legacy path must not be inspected")
            override fun exists(): Boolean = error("legacy path must not be inspected")
            override fun getCanonicalFile(): File = error("legacy path must not be inspected")
        }
        val repository = PluginCapabilityRepository(legacy, manager,
            { error("legacy encrypt") }, { error("legacy decrypt") }) { now }
        repository.ensureLoaded()
        assertAllGranted(repository, capture)
        assertNull(repository.prepareGrant(capture, PluginCapability.BACKUP))
        assertTrustRequired(repository.confirmGrant("invented"))
        assertEquals(PluginOperationResult.Success, repository.revoke(capture.id))
        manager.refresh()
        assertTrue(repository.grants.value.isEmpty())
        assertFalse(File(temporary.root, "unused-parent").exists())
    }

    @Test fun validLegacyGrantsArePreservedButTheirTokensAreNeverReused() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val legacy = PluginCapabilityGrant(UUID.randomUUID().toString(), capture.id, capture.installRevision,
            capture.contentHash, capture.activationEpoch, PluginCapability.BACKUP,
            requireNotNull(capture.manifest.capabilityPurpose(PluginCapability.BACKUP)), capture.record.source, now - 1_000)
        val document = """{"schema":1,"grants":[${Json.encodeToString(PluginCapabilityGrant.serializer(), legacy)}]}"""
        val encrypted = encrypt(document.toByteArray())
        file().writeBytes(encrypted)
        val repository = repository(manager)
        repository.ensureLoaded()
        assertAllGranted(repository, capture)
        val grant = requireNotNull(repository.grants.value[legacy.key])
        assertNotEquals(legacy.token, grant.token)
        assertEquals(now, grant.grantedAt)
        manager.refresh()
        assertEquals(grant, repository.grants.value[legacy.key])
        assertArrayEquals(encrypted, file().readBytes())
    }

    @Test fun legacyGrantsCannotAuthorizeUndeclaredOrDisabledPlugins() = runBlocking<Unit> {
        val manager = manager()
        val installed = PluginCoreFixtures.install(manager)
        val capture = PluginCoreFixtures.activate(manager)
        val forged = PluginCapabilityGrant(UUID.randomUUID().toString(), capture.id, capture.installRevision,
            capture.contentHash, capture.activationEpoch, PluginCapability.MODEL_ACCESS, "undeclared purpose", capture.record.source, now)
        val document = """{"schema":1,"grants":[${Json.encodeToString(PluginCapabilityGrant.serializer(), forged)}]}"""
        val encrypted = encrypt(document.toByteArray())
        file().writeBytes(encrypted)
        val repository = repository(manager)
        repository.ensureLoaded()
        assertTrue(repository.grants.value.isEmpty())
        assertFalse(repository.checkGranted(capture, PluginCapability.MODEL_ACCESS))
        assertNull(repository.prepareGrant(capture, PluginCapability.MODEL_ACCESS))
        assertEquals(PluginOperationResult.Success, manager.disable(installed.record.id))
        val reloadedManager = manager()
        val reloaded = repository(reloadedManager)
        reloaded.ensureLoaded()
        assertNull(reloadedManager.capture(installed.record.id))
        assertTrue(reloaded.grants.value.isEmpty())
        assertArrayEquals(encrypted, file().readBytes())
    }

    @Test fun corruptRegistryStillFailsClosedEvenWithUntouchedLegacyCapabilityData() = runBlocking<Unit> {
        val originalManager = manager()
        PluginCoreFixtures.install(originalManager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(originalManager)
        val legacy = encrypt("legacy".toByteArray())
        file().writeBytes(legacy)
        val registry = File(temporary.root, "host/registry.json")
        val corrupt = "{invalid registry".toByteArray()
        registry.writeBytes(corrupt)
        val manager = manager()
        val repository = repository(manager)
        repository.ensureLoaded()
        assertEquals(PluginLoadState.FAILED, manager.snapshot.value.loadState)
        assertTrue(repository.grants.value.isEmpty())
        assertNull(manager.capture(old.id))
        assertFalse(repository.checkGranted(old, PluginCapability.MODEL_ACCESS))
        val revoked = repository.revoke(old.id) as PluginOperationResult.Failure
        assertEquals(listOf(PluginErrorCode.REGISTRY_CORRUPT), revoked.errors.map { it.code })
        assertArrayEquals(corrupt, registry.readBytes())
        assertArrayEquals(legacy, file().readBytes())
    }

    @Test fun registrySymlinkStillFailsClosedWithoutChangingItsTargetOrLegacyStore() = runBlocking<Unit> {
        val originalManager = manager()
        PluginCoreFixtures.install(originalManager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(originalManager)
        val registry = File(temporary.root, "host/registry.json")
        val contents = registry.readBytes()
        val target = temporary.newFile("registry-target.json")
        Files.move(registry.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        Files.createSymbolicLink(registry.toPath(), target.toPath())
        file().writeText("keep legacy")
        val manager = manager()
        val repository = repository(manager)
        repository.ensureLoaded()
        assertEquals(PluginLoadState.FAILED, manager.snapshot.value.loadState)
        assertTrue(repository.grants.value.isEmpty())
        assertNull(manager.capture(old.id))
        assertTrue(Files.isSymbolicLink(registry.toPath()))
        assertArrayEquals(contents, target.readBytes())
        assertEquals("keep legacy", file().readText())
    }

    @Test fun invalidPackageCannotReceiveGrantsOnRefreshOrManagerReload() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        assertAllGranted(repository, old)
        File(old.installDir, "extra/unreferenced.js").appendText("changed")
        manager.refresh()
        assertEquals(PluginStatus.INVALID, manager.plugins.value.single().status)
        assertNull(manager.capture(old.id))
        assertTrue(repository.grants.value.isEmpty())
        val reloadedManager = manager()
        val reloaded = repository(reloadedManager)
        reloaded.ensureLoaded()
        assertEquals(PluginStatus.INVALID, reloadedManager.plugins.value.single().status)
        assertNull(reloadedManager.capture(old.id))
        assertTrue(reloaded.grants.value.isEmpty())
        assertFalse(file().exists())
    }

    @Test fun grantsRejectEveryChangedIdentityFieldAndCannotBeCreatedFromForgedCaptures() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        val records = listOf(
            capture.record.copy(id = "other.plugin"),
            capture.record.copy(installRevision = UUID.randomUUID().toString()),
            capture.record.copy(contentHash = "0".repeat(64)),
            capture.record.copy(activationEpoch = capture.activationEpoch + 1),
            capture.record.copy(origin = PluginInstallOriginKind.DEVELOPMENT)
        )
        val changedPurpose = capture.manifest.copy(modelAccess = requireNotNull(capture.manifest.modelAccess).copy(purpose = "changed purpose"))
        val captures = records.map { PluginCapture(it, capture.manifest, capture.content, capture.installDir, {}, {}) } +
            PluginCapture(capture.record, changedPurpose, capture.content, capture.installDir, {}, {}) +
            PluginCapture(capture.record, capture.manifest.copy(modelAccess = null), capture.content, capture.installDir, {}, {})
        for (forged in captures) {
            assertFalse(repository.checkGranted(forged, PluginCapability.MODEL_ACCESS))
            assertNull(repository.prepareGrant(forged, PluginCapability.MODEL_ACCESS))
            assertTrustRequired(repository.confirmGrant(UUID.randomUUID().toString()))
            assertEquals(original, repository.grants.value)
        }
        assertAllGranted(repository, capture)
    }

    @Test fun backupRestoreFenceAndBackupInstallNeverProduceGrantsOrRestorePriorActivation() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        val preview = (manager.previewForBackup(PluginFullContributionFixtures.archive().inputStream()) as PluginPreviewResult.Success).preview
        manager.withBackupRestoreFence(old.id, old.installRevision) { fence ->
            assertTrue(repository.grants.value.isEmpty())
            assertNull(manager.capture(old.id))
            manager.refresh()
            assertTrue(repository.grants.value.isEmpty())
            assertNull(repository.prepareGrant(old, PluginCapability.BACKUP))
            assertTrustRequired(repository.confirmGrant(legacyChallenge(old, PluginCapability.BACKUP).nativeToken))
            val restored = (manager.installForBackup(preview.token, fence) as PluginInstallResult.Success).plugin
            assertFalse(restored.isActive)
            assertFalse(restored.record.enabled)
            assertNull(manager.capture(old.id))
            assertTrue(repository.grants.value.isEmpty())
            repository.ensureLoaded()
            manager.refresh()
            assertTrue(repository.grants.value.isEmpty())
        }
        manager.refresh()
        assertNull(manager.capture(old.id))
        assertTrue(repository.grants.value.isEmpty())
        val reloadedManager = manager()
        val reloaded = repository(reloadedManager)
        reloaded.ensureLoaded()
        assertNull(reloadedManager.capture(old.id))
        assertTrue(reloaded.grants.value.isEmpty())
        val activated = PluginCoreFixtures.activate(manager)
        assertAllGranted(repository, activated)
        original.forEach { (key, grant) -> assertNotEquals(grant.token, repository.grants.value[key]?.token) }
        assertFalse(repository.checkGranted(old, PluginCapability.BACKUP))
    }

    @Test fun failedBackupFenceCannotRevivePriorGrantsAfterRelease() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        assertAllGranted(repository, old)
        val failure = runCatching {
            manager.withBackupRestoreFence(old.id, old.installRevision) {
                assertTrue(repository.grants.value.isEmpty())
                throw java.io.IOException("fixture")
            }
        }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        manager.refresh()
        assertNull(manager.capture(old.id))
        assertFalse(repository.checkGranted(old, PluginCapability.BACKUP))
        assertTrue(repository.grants.value.isEmpty())
    }

    @Test fun reentrantNewerDisabledSnapshotCannotBeOverwrittenByAnOlderActiveCallback() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        var nested = false
        var rejected = false
        val listener = manager.registerSnapshotListener { snapshot ->
            if (!nested && snapshot.plugins.any { it.isActive }) {
                nested = true
                val capture = requireNotNull(manager.capture("sample.plugin"))
                File(capture.installDir, "extra/unreferenced.js").appendText("changed")
                rejected = runCatching { capture.checkCurrent() }.isFailure
            }
        }
        val repository = repository(manager)
        try {
            val trust = manager.prepareTrust("sample.plugin")
            assertTrue(trust.errors.isEmpty())
            assertTrue(manager.enable("sample.plugin", trust.token) is PluginOperationResult.Failure)
            assertTrue(nested)
            assertTrue(rejected)
            assertNull(manager.capture("sample.plugin"))
            assertTrue(repository.grants.value.isEmpty())
            manager.refresh()
            assertTrue(repository.grants.value.isEmpty())
        } finally { listener.close() }
    }

    @Test fun immediateGrantCollectorCanCheckManagerWhileConcurrentSnapshotReconciles() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        val entered = CountDownLatch(1)
        val snapshotPublished = CountDownLatch(1)
        val revision = manager.snapshot.value.revision
        val listener = manager.registerSnapshotListener { snapshot ->
            if (snapshot.revision > revision) snapshotPublished.countDown()
        }
        var sawSnapshot = false
        var grantedDuringCollection = false
        val collector = launch(Dispatchers.Unconfined) {
            repository.grants.collect { values ->
                if (values.size == 5) {
                    entered.countDown()
                    sawSnapshot = snapshotPublished.await(5, TimeUnit.SECONDS)
                    if (sawSnapshot) grantedDuringCollection = repository.checkGranted(capture, PluginCapability.BACKUP)
                }
            }
        }
        val revocation = async(Dispatchers.IO) { repository.revoke(capture.id, PluginCapability.MODEL_ACCESS) }
        val refresh = async(Dispatchers.IO) {
            check(entered.await(5, TimeUnit.SECONDS)) { "grant collector fixture timed out" }
            manager.refresh()
        }
        try {
            assertEquals(PluginOperationResult.Success, revocation.await())
            refresh.await()
            assertTrue(sawSnapshot)
            assertTrue(grantedDuringCollection)
            assertFalse(repository.checkGranted(capture, PluginCapability.MODEL_ACCESS))
            assertEquals(original.filterValues { it.capability != PluginCapability.MODEL_ACCESS }, repository.grants.value)
        } finally {
            snapshotPublished.countDown()
            collector.cancelAndJoin()
            listener.close()
            revocation.await()
            refresh.await()
        }
    }

    @Test fun delayedIdOnlyRevocationNotificationCannotClearANewerActivation() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val old = PluginCoreFixtures.activate(manager)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val listener = manager.registerRevocationListener {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "late revocation fixture timed out" }
        }
        val repository = repository(manager)
        val script = File(old.installDir, "extra/unreferenced.js")
        val originalScript = script.readBytes()
        script.appendText("changed")
        val invalidation = async(Dispatchers.IO) { runCatching { old.checkCurrent() }.isFailure }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(repository.grants.value.isEmpty())
            script.writeBytes(originalScript)
            val current = PluginCoreFixtures.activate(manager)
            assertNotEquals(old.activationEpoch, current.activationEpoch)
            assertAllGranted(repository, current)
            val fresh = repository.grants.value
            release.countDown()
            assertTrue(invalidation.await())
            assertEquals(fresh, repository.grants.value)
            assertAllGranted(repository, current)
            assertFalse(repository.checkGranted(old, PluginCapability.MODEL_ACCESS))
        } finally {
            release.countDown()
            listener.close()
            invalidation.await()
        }
    }

    @Test fun preparingDependenciesPreservesDefaultGrantsWithoutIssuingNewTokens() = runBlocking<Unit> {
        val manager = manager()
        PluginCoreFixtures.install(manager, PluginFullContributionFixtures.archive())
        val capture = PluginCoreFixtures.activate(manager)
        val repository = repository(manager)
        val original = repository.grants.value
        manager.dependencyDirectory(capture)
        val inputs = PluginDependencyImage.inputs(capture)
        val target = PluginDependencyTarget(ContainerProfile.BUILTIN_ALPINE, "capability-fixture") {}
        val store = PluginDependencyStore(manager.dependencyCacheDirectory(capture))
        val generation = store.create(store.key(capture, inputs, target), inputs)
        store.prepareInstallInputs(capture, generation, inputs)
        store.complete(capture, generation, inputs, target)
        val binding = store.bind(capture, generation, inputs, target)
        assertEquals(PluginOperationResult.Success, manager.markDependenciesPrepared(capture, bindingHash = binding.bindingHash) {
            store.verify(capture, binding.directory, target.fingerprint)
        })
        assertTrue(manager.areDependenciesPrepared(capture))
        assertAllGranted(repository, capture)
        assertEquals(original, repository.grants.value)
        assertFalse(file().exists())
    }
}
