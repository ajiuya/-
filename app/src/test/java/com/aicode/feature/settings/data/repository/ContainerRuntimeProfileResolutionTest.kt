package com.aicode.feature.settings.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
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
import kotlinx.coroutines.flow.first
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
