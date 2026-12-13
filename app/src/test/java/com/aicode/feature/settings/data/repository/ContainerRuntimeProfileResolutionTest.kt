package com.aicode.feature.settings.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.NativeExecutionBackendPublication
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RootfsSource
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerRuntimeProfileResolutionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val owners = mutableListOf<Job>()

    @After fun closeStores() = runBlocking<Unit> {
        owners.forEach { it.cancelAndJoin() }
    }

    @Test fun actualLocalAndRemotePluginCapabilitiesResolveFromTheSameContainerSnapshot() = runBlocking<Unit> {
        for (runtime in LocalContainerRuntime.entries) {
            val settings = ContainerSettingsRepository(store())
            val selected = local("selected").copy(localRuntime = runtime)
            val default = local("default")
            settings.upsertCustomProfile(default)
            settings.upsertCustomProfile(selected)
            settings.setActiveProfile(selected.id)
            settings.setDefaultContainerId(default.id)
            val backends = LocalServiceBackendFixture()
            val native = settings.captureRuntimeProfileSnapshot(backends.registry)
            assertEquals(selected, native.profile)
            assertFalse(native.useDefault)
            backends.select(backends.plugin(remote = false, localId = "device"))
            assertEquals(selected, settings.captureRuntimeProfileSnapshot(backends.registry).profile)
            backends.select(backends.plugin(remote = true))
            val remote = settings.captureRuntimeProfileSnapshot(backends.registry)
            assertTrue(remote.useDefault)
            assertEquals(default, remote.profile)
            assertEquals(selected.id, remote.containerSnapshot.selectedProfileId)
            assertEquals(default.id, remote.containerSnapshot.defaultContainerId)
            assertThrows(CancellationException::class.java) { native.checkCurrent() }
            backends.select(backends.ssh)
            assertEquals(default, settings.captureRuntimeProfileSnapshot(backends.registry).profile)
        }
    }

    @Test fun missingRemoteOrNonNativeDefaultsFallBackToTheFirstNativeLocalProfile() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val first = local("first")
        val later = local("later")
        val ssh = remote("ssh")
        val invalidLocal = local("invalid").copy(rootfsSource = RootfsSource.RemoteSsh("channel", "/remote"))
        listOf(later, first, invalidLocal, ssh).forEach { settings.upsertCustomProfile(it) }
        settings.setActiveProfile(ssh.id)
        val backends = LocalServiceBackendFixture()
        backends.select(backends.ssh)
        for (defaultId in listOf("deleted", ssh.id, invalidLocal.id)) {
            settings.setDefaultContainerId(defaultId)
            val captured = settings.captureRuntimeProfileSnapshot(backends.registry)
            assertEquals(first, captured.profile)
            assertEquals(defaultId, captured.containerSnapshot.defaultContainerId)
            assertEquals(listOf(ssh, invalidLocal, first, later), captured.containerSnapshot.profiles)
        }
    }

    @Test fun aMissingSelectedProfileUsesTheValidDefaultRatherThanAnUnrelatedFirstProfile() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val default = local("default")
        val first = local("first")
        settings.upsertCustomProfile(default)
        settings.upsertCustomProfile(first)
        settings.setDefaultContainerId(default.id)
        settings.setActiveProfile("deleted")
        val captured = settings.captureRuntimeProfileSnapshot(LocalServiceBackendFixture().registry)
        assertEquals(first, captured.containerSnapshot.activeProfile)
        assertEquals(default, captured.profile)
    }

    @Test fun emptyAndRemoteOnlyListsUseTheBuiltinDescriptorWithoutPersistingProfiles() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        settings.setActiveProfile("deleted")
        settings.setDefaultContainerId("deleted")
        val backends = LocalServiceBackendFixture()
        val revision = settings.profileConfigurationRevision
        val empty = settings.captureRuntimeProfileSnapshot(backends.registry)
        assertEquals(ContainerProfile.BUILTIN_ALPINE, empty.profile)
        assertThrows(UnsupportedOperationException::class.java) { (empty.profile.extraArgs as MutableList<String>).add("changed") }
        assertThrows(UnsupportedOperationException::class.java) { (empty.profile.env as MutableMap<String, String>)["CHANGED"] = "true" }
        assertTrue(settings.customProfilesFlow.first().isEmpty())
        assertEquals(revision, settings.profileConfigurationRevision)
        val ssh = remote("ssh")
        settings.upsertCustomProfile(ssh)
        settings.setActiveProfile(ssh.id)
        backends.select(backends.ssh)
        assertEquals(ContainerProfile.BUILTIN_ALPINE, settings.captureRuntimeProfileSnapshot(backends.registry).profile)
        assertEquals(listOf(ssh), settings.customProfilesFlow.first())
    }

    @Test fun chrootRemovalPrefersTheConfiguredLocalThenTheFirstLocalEvenWhenSshIsFirst() = runBlocking<Unit> {
        for (installed in listOf(false, true)) for (deleteDefault in listOf(false, true)) {
            val settings = ContainerSettingsRepository(store())
            val removed = local("removed").copy(localRuntime = LocalContainerRuntime.CHROOT,
                chrootInstance = if (installed) ChrootInstance("0123456789abcdef01234567", 7, 8, 9) else null)
            val preferred = local("preferred")
            val first = local("first")
            val ssh = remote("ssh")
            listOf(preferred, first, ssh, removed).forEach { settings.upsertCustomProfile(it) }
            settings.setActiveProfile(removed.id)
            settings.setDefaultContainerId(if (deleteDefault) removed.id else preferred.id)
            val before = settings.captureProfileSnapshot()
            val expected = if (deleteDefault) first else preferred
            assertEquals(expected, before.chrootRemovalFallback(removed))
            var revoked = 0
            settings.registerConfigurationRevocation { revoked++ }

            if (installed) settings.publishChrootInstance(before, removed, null)
            else settings.removeUninstalledChrootProfile(before, removed) { settings.checkProfileSnapshot(before) }

            val after = settings.captureProfileSnapshot()
            assertEquals(listOf(ssh, first, preferred), after.profiles)
            assertEquals(expected.id, after.selectedProfileId)
            assertEquals(expected.id, after.defaultContainerId)
            assertEquals(expected, after.activeProfile)
            assertEquals(expected, settings.activeProfileFlow.first())
            assertEquals(before.selectionRevision + 1, after.selectionRevision)
            assertEquals(before.configurationRevision + 1, after.configurationRevision)
            assertEquals(1, revoked)
        }
    }

    @Test fun remoteOnlyChrootFallbackIsReviewedAndALateCompletionCannotSwitchBackAfterReselection() = runBlocking<Unit> {
        for (installed in listOf(false, true)) {
            val settings = ContainerSettingsRepository(store())
            val removed = local("removed").copy(localRuntime = LocalContainerRuntime.CHROOT,
                chrootInstance = if (installed) ChrootInstance("0123456789abcdef01234567", 7, 8, 9) else null)
            val ssh = remote("ssh")
            val other = remote("different-ssh")
            listOf(other, ssh, removed).forEach { settings.upsertCustomProfile(it) }
            settings.setActiveProfile(removed.id)
            settings.setDefaultContainerId(removed.id)
            val before = settings.captureProfileSnapshot()
            assertEquals(ssh, before.chrootRemovalFallback(removed))
            if (installed) settings.publishChrootInstance(before, removed, null)
            else settings.removeUninstalledChrootProfile(before, removed) {}
            val after = settings.captureProfileSnapshot()
            assertEquals(listOf(ssh, other), after.profiles)
            assertEquals(ssh.id, after.selectedProfileId)
            assertEquals(ContainerProfile.BUILTIN_ID, after.defaultContainerId)
            val changes = mutableListOf<ExecutionMode>()
            settings.finishChrootRemoval(before, removed, null) { changes += it }
            assertEquals(listOf(ExecutionMode.REMOTE_SSH), changes)
            settings.setActiveProfile(other.id)
            settings.setActiveProfile(ssh.id)
            settings.finishChrootRemoval(before, removed, null) { changes += it }
            assertEquals(listOf(ExecutionMode.REMOTE_SSH), changes)
        }
    }

    @Test fun lastChrootIsUnpublishedWhenOnlySshRemainsAndAnEmptyListDoesNotReviveIt() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val chroot = local("device").copy(localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("0123456789abcdef01234567", 7, 8, 9))
        val ssh = remote("ssh")
        settings.upsertCustomProfile(ssh)
        settings.upsertCustomProfile(chroot)
        settings.setActiveProfile(chroot.id)
        val registry = ExecutionBackendRegistry()
        val modes = ExecutionModeHolder()
        val preferences = mockk<ExecutionModeRepository>(relaxUnitFun = true)
        every { preferences.selectedBackendIdFlow } returns flowOf(null)
        val connection = mockk<RemoteSshConnection>()
        val identity = MutableStateFlow<RemoteConnectionIdentity?>(null)
        every { connection.identityState } returns identity
        every { connection.config } returns null
        val publisher = NativeExecutionBackendPublication(registry, settings, modes, preferences, connection,
            mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
        val scope = publisher.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(publisher) as CoroutineScope
        try {
            publisher.start()
            val localId = ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
            withTimeout(5_000) { registry.activeBackend.first { it?.id == localId } }
            val old = checkNotNull(registry.publication(localId))
            assertEquals(chroot, (old.owner as ContainerProfileSnapshot).activeProfile)
            val before = settings.captureProfileSnapshot()
            settings.publishChrootInstance(before, chroot, null)
            settings.finishChrootRemoval(before, chroot, null) { modes.setMode(it) }
            val remote = withTimeout(5_000) {
                registry.snapshots.first { it.selection.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID }
            }
            assertNull(remote.selection.publication)
            assertFalse(remote.publications.any { it.backend.id == localId })
            assertNull(registry.publication(localId))
            val cached = mockk<RemoteConnectionConfig>()
            every { cached.host } returns "fixture.invalid"
            every { cached.port } returns 22
            every { cached.username } returns "fixture"
            every { connection.config } returns cached
            identity.value = mockk<RemoteConnectionIdentity>()
            val sshId = ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
            withTimeout(5_000) { registry.activeBackend.first { it?.id == sshId } }
            identity.value = null
            settings.deleteCustomProfile(ssh.id)
            modes.setMode(ExecutionMode.LOCAL_PROOT)
            val empty = withTimeout(5_000) { registry.snapshots.first { it.selection.publication?.backend?.id == localId } }
            assertEquals(listOf(localId), empty.publications.map { it.backend.id })
            assertNull(registry.publication(sshId))
            val fallback = checkNotNull(empty.selection.publication)
            assertEquals(ContainerProfile.BUILTIN_ALPINE, (fallback.owner as ContainerProfileSnapshot).activeProfile)
            assertTrue(settings.customProfilesFlow.first().isEmpty())
            assertThrows(CancellationException::class.java) { old.checkCurrent() }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun changingTheFirstSshAfterRemovalReviewDoesNotSelectAnUnreviewedConnection() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val removed = local("removed").copy(localRuntime = LocalContainerRuntime.CHROOT)
        val first = remote("first")
        val other = remote("other")
        listOf(other, first, removed).forEach { settings.upsertCustomProfile(it) }
        settings.setActiveProfile(removed.id)
        val before = settings.captureProfileSnapshot()
        settings.reorderCustomProfiles(listOf(removed.id, other.id, first.id))
        assertTrue(runCatching {
            settings.removeUninstalledChrootProfile(before, removed) {}
        }.exceptionOrNull() is CancellationException)
        assertEquals(removed, settings.activeProfileFlow.first())
    }

    @Test fun completingRemovalCannotWriteTheOldModeAfterAnotherProfileIsSelected() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val removed = local("removed").copy(localRuntime = LocalContainerRuntime.CHROOT)
        val ssh = remote("first")
        val other = remote("other")
        listOf(other, ssh, removed).forEach { settings.upsertCustomProfile(it) }
        settings.setActiveProfile(removed.id)
        val before = settings.captureProfileSnapshot()
        settings.removeUninstalledChrootProfile(before, removed) {}
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completion = async {
            settings.finishChrootRemoval(before, removed, null) { mode ->
                assertEquals(ExecutionMode.REMOTE_SSH, mode)
                entered.complete(Unit)
                release.await()
                assertEquals(ssh.id, settings.activeProfileIdFlow.first())
            }
        }
        withTimeout(5_000) { entered.await() }
        val next = async(start = CoroutineStart.UNDISPATCHED) { settings.setActiveProfile(other.id) }
        try {
            assertFalse(next.isCompleted)
        } finally { release.complete(Unit) }
        withTimeout(5_000) { completion.await(); next.await() }
        assertEquals(other.id, settings.activeProfileIdFlow.first())
    }

    @Test fun ordinaryDeletionPublishesProfilesSelectionAndTheFirstLocalDefaultInOneMutation() = runBlocking<Unit> {
        val backing = store()
        val edits = AtomicInteger()
        val tracked = object : DataStore<Preferences> {
            override val data = backing.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = backing.updateData {
                transform(it).also { edits.incrementAndGet() }
            }
        }
        val settings = ContainerSettingsRepository(tracked)
        val deleted = local("deleted")
        val ssh = remote("ssh")
        val fallback = local("first-local")
        val builtin = ContainerProfile.BUILTIN_ALPINE.copy(createdAt = 1L)
        listOf(builtin, fallback, ssh, deleted).forEach { settings.upsertCustomProfile(it) }
        settings.setActiveProfile(deleted.id)
        settings.setDefaultContainerId(deleted.id)
        val before = settings.captureProfileSnapshot()
        val editsBefore = edits.get()
        val revocations = mutableListOf<Pair<Long, Long>>()
        settings.registerConfigurationRevocation {
            revocations += settings.activeProfileSelectionRevision to settings.profileConfigurationRevision
        }

        settings.deleteCustomProfile(deleted.id)

        val after = settings.captureProfileSnapshot()
        assertEquals(1, edits.get() - editsBefore)
        assertEquals(listOf(ssh, fallback, builtin), after.profiles)
        assertEquals(ssh.id, after.selectedProfileId)
        assertEquals(fallback.id, after.defaultContainerId)
        assertEquals(fallback, after.resolveRuntimeProfile(useDefault = true))
        assertEquals(before.selectionRevision + 1, after.selectionRevision)
        assertEquals(before.configurationRevision + 1, after.configurationRevision)
        assertEquals(listOf(after.selectionRevision to after.configurationRevision), revocations)
        assertThrows(CancellationException::class.java) { settings.checkProfileSnapshot(before) }
    }

    @Test fun deletingOnlyTheDefaultPreservesSelectionAndDeletingTheLastLocalDoesNotRebuildTheList() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val deleted = local("deleted")
        val ssh = remote("ssh")
        settings.upsertCustomProfile(deleted)
        settings.upsertCustomProfile(ssh)
        settings.setActiveProfile(ssh.id)
        settings.setDefaultContainerId(deleted.id)
        val before = settings.captureProfileSnapshot()
        settings.deleteCustomProfile(deleted.id)
        val remaining = settings.captureProfileSnapshot()
        assertEquals(ssh.id, remaining.selectedProfileId)
        assertEquals(before.selectionRevision, remaining.selectionRevision)
        assertEquals(ContainerProfile.BUILTIN_ID, remaining.defaultContainerId)
        assertEquals(before.configurationRevision + 1, remaining.configurationRevision)
        settings.deleteCustomProfile(ssh.id)
        val empty = settings.captureProfileSnapshot()
        assertEquals(ContainerProfile.BUILTIN_ID, empty.selectedProfileId)
        assertEquals(ContainerProfile.BUILTIN_ID, empty.defaultContainerId)
        assertTrue(empty.profiles.isEmpty())
        assertEquals(ContainerProfile.BUILTIN_ALPINE, empty.resolveRuntimeProfile(false))
        settings.deleteCustomProfile("unknown")
        settings.checkProfileSnapshot(empty)
    }

    @Test fun defaultFallbackOrderChangesRevokeSourcesEvenWhenTheSelectedProfileDoesNotMove() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        val profiles = listOf("a", "b", "c").mapIndexed { index, id -> local(id).copy(createdAt = index + 1L) }
        profiles.forEach { settings.upsertCustomProfile(it) }
        settings.setActiveProfile("c")
        settings.setDefaultContainerId("deleted")
        val initial = settings.captureProfileSnapshot()
        settings.reorderCustomProfiles(listOf("a", "c", "b"))
        val reordered = settings.captureProfileSnapshot()
        assertEquals("c", reordered.activeProfile.id)
        assertEquals("a", reordered.resolveRuntimeProfile(true).id)
        assertEquals(initial.selectionRevision, reordered.selectionRevision)
        assertEquals(initial.configurationRevision + 1, reordered.configurationRevision)
        assertThrows(CancellationException::class.java) { settings.checkProfileSnapshot(initial) }
        settings.ensureProfileDisplayOrder()
        val migrated = settings.captureProfileSnapshot()
        assertEquals("c", migrated.resolveRuntimeProfile(true).id)
        assertEquals(initial.selectionRevision, migrated.selectionRevision)
        assertEquals(reordered.configurationRevision + 1, migrated.configurationRevision)
        assertThrows(CancellationException::class.java) { settings.checkProfileSnapshot(reordered) }
    }

    @Test fun backendRoundTripsAndSameIdRepublicationsInvalidateCapturedRuntimeProfiles() = runBlocking<Unit> {
        val settings = ContainerSettingsRepository(store())
        settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE)
        val backends = LocalServiceBackendFixture()
        val remote = backends.plugin(remote = true)
        backends.select(remote)
        val initial = settings.captureRuntimeProfileSnapshot(backends.registry)
        backends.select(backends.local)
        backends.select(remote)
        assertThrows(CancellationException::class.java) { initial.checkCurrent() }
        val returned = settings.captureRuntimeProfileSnapshot(backends.registry)
        assertEquals(initial.profile, returned.profile)
        assertNotEquals(initial.backendSelectionRevision, returned.backendSelectionRevision)
        backends.plugin(remote = true)
        assertThrows(CancellationException::class.java) { returned.checkCurrent() }
    }

    @Test fun deletionKeepsOldSnapshotsRevokedWhilePersistenceAndCaptureAreQueued() = runBlocking<Unit> {
        val backing = store()
        val pause = AtomicBoolean()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wrapped = object : DataStore<Preferences> {
            override val data = backing.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = backing.updateData {
                transform(it).also {
                    if (pause.get()) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            }
        }
        val settings = ContainerSettingsRepository(wrapped)
        val first = local("first")
        val deleted = local("deleted")
        settings.upsertCustomProfile(first)
        settings.upsertCustomProfile(deleted)
        settings.setActiveProfile(deleted.id)
        settings.setDefaultContainerId(deleted.id)
        val before = settings.captureProfileSnapshot()
        pause.set(true)
        val deletion = async { settings.deleteCustomProfile(deleted.id) }
        withTimeout(5_000) { entered.await() }
        val capture = async(start = CoroutineStart.UNDISPATCHED) { settings.captureProfileSnapshot() }
        try {
            assertThrows(CancellationException::class.java) { settings.checkProfileSnapshot(before) }
            assertFalse(capture.isCompleted)
        } finally { release.complete(Unit) }
        withTimeout(5_000) { deletion.await() }
        val after = withTimeout(5_000) { capture.await() }
        assertEquals(listOf(first), after.profiles)
        assertEquals(first.id, after.selectedProfileId)
        assertEquals(first.id, after.defaultContainerId)
        assertEquals(before.selectionRevision + 1, after.selectionRevision)
        assertEquals(before.configurationRevision + 1, after.configurationRevision)
    }

    @Test fun aFailedDeletionDoesNotPublishFallbackIdsRevisionsOrRevocation() = runBlocking<Unit> {
        val backing = store()
        var failWrites = false
        val wrapped = object : DataStore<Preferences> {
            override val data = backing.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = backing.updateData {
                val next = transform(it)
                if (failWrites) throw IOException("fixture persistence unavailable")
                next
            }
        }
        val settings = ContainerSettingsRepository(wrapped)
        val deleted = local("deleted")
        settings.upsertCustomProfile(deleted)
        settings.setActiveProfile(deleted.id)
        settings.setDefaultContainerId(deleted.id)
        val before = settings.captureProfileSnapshot()
        var revocations = 0
        settings.registerConfigurationRevocation { revocations++ }
        failWrites = true
        assertTrue(runCatching { settings.deleteCustomProfile(deleted.id) }.exceptionOrNull() is IOException)
        val after = settings.captureProfileSnapshot()
        assertEquals(before.profiles, after.profiles)
        assertEquals(before.selectedProfileId, after.selectedProfileId)
        assertEquals(before.defaultContainerId, after.defaultContainerId)
        assertEquals(before.selectionRevision, after.selectionRevision)
        assertEquals(before.configurationRevision, after.configurationRevision)
        assertEquals(0, revocations)
        settings.checkProfileSnapshot(before)
    }

    private fun store(): DataStore<Preferences> {
        val owner = SupervisorJob()
        owners += owner
        return PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            File(temporary.newFolder(), "container.preferences_pb")
        }
    }

    private fun local(id: String) = ContainerProfile.BUILTIN_ALPINE.copy(id = id, name = id, isBuiltin = false,
        rootfsSource = RootfsSource.LocalFile("content://images/$id"), createdAt = 1L)

    private fun remote(id: String) = local(id).copy(mode = ExecutionMode.REMOTE_SSH,
        rootfsSource = RootfsSource.RemoteSsh("channel", "/remote"))
}
