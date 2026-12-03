package com.aicode.feature.agent.presentation.draft

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RemoteConnectionConfig
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.RemoteProtocol
import com.aicode.feature.workspace.domain.model.Workspace
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentDraftSourceResolverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dataStoreOwners = mutableListOf<Job>()

    @After fun closeDataStores() = runBlocking {
        dataStoreOwners.forEach { it.cancelAndJoin() }
    }

    @Test fun newWorkspaceSelectionsAndNewRepositoriesKeepTheSameStableIdentity() = runBlocking {
        val store = MemoryDataStore()
        val model = model(localProfile(), store)
        val workspace = Workspace("project", "/workspace/project")
        val firstSelection = WorkspaceRepository.Selection(workspace)
        val nextSelection = WorkspaceRepository.Selection(workspace)
        assertNotEquals(firstSelection.id, nextSelection.id)
        val first = model.resolver.capture(requireNotNull(firstSelection.workspace).path)
        assertEquals(first.identity, model.resolver.capture(requireNotNull(nextSelection.workspace).path).identity)
        model.settings.upsertCustomProfile(localProfile("inactive"))
        assertTrue(model.settings.profileConfigurationRevision > 1L)
        assertEquals(first.identity, model.resolver.capture(workspace.path).identity)

        val restarted = SourceModel(ContainerSettingsRepository(store))
        assertEquals(0L, restarted.settings.activeProfileSelectionRevision)
        assertEquals(0L, restarted.settings.profileConfigurationRevision)
        assertEquals(0L, restarted.mode.modeSelectionRevision)
        assertEquals(first.identity, restarted.resolver.capture(workspace.path).identity)
        assertTrue(first.identity.matches(Regex("[0-9a-f]{64}")))
        assertFalse(first.identity.contains("workspace"))
    }

    @Test fun privateDataStoreReopenDoesNotIncludeProcessRevisionsInTheHash() = runBlocking {
        val file = File(temporary.newFolder(), "draft-source.preferences_pb")
        val firstStore = diskDataStore(file)
        val firstModel = model(localProfile(), firstStore)
        firstModel.mode.setMode(ExecutionMode.REMOTE_SSH)
        firstModel.mode.setMode(ExecutionMode.LOCAL_PROOT)
        firstModel.settings.setActiveProfile("temporary")
        firstModel.settings.setActiveProfile("profile")
        val identity = firstModel.resolver.capture("/workspace").identity
        dataStoreOwners.last().cancelAndJoin()

        val reopened = SourceModel(ContainerSettingsRepository(diskDataStore(file)))
        assertEquals(0L, reopened.settings.activeProfileSelectionRevision)
        assertEquals(0L, reopened.settings.profileConfigurationRevision)
        assertEquals(0L, reopened.mode.modeSelectionRevision)
        assertEquals(identity, reopened.resolver.capture("/workspace").identity)
    }

    @Test fun builtinFlagSeparatesSameIdProfilesWithOtherwiseIdenticalConfiguration() = runBlocking {
        val profile = localProfile()
        val custom = model(profile).resolver.capture("/workspace")
        val builtin = model(profile.copy(isBuiltin = true)).resolver.capture("/workspace")
        assertNotEquals(custom.identity, builtin.identity)
    }

    @Test fun builtinAndCustomIdentitiesRemainSeparateAfterReopeningPrivateDataStores() = runBlocking {
        val identities = listOf(false, true).map { isBuiltin ->
            val file = File(temporary.newFolder(), "draft-source.preferences_pb")
            val firstModel = model(localProfile().copy(isBuiltin = isBuiltin), diskDataStore(file))
            val identity = firstModel.resolver.capture("/workspace").identity
            dataStoreOwners.last().cancelAndJoin()

            val reopened = SourceModel(ContainerSettingsRepository(diskDataStore(file)))
            assertEquals(0L, reopened.settings.activeProfileSelectionRevision)
            assertEquals(0L, reopened.settings.profileConfigurationRevision)
            assertEquals(identity, reopened.resolver.capture("/workspace").identity)
            identity
        }
        assertNotEquals(identities[0], identities[1])
    }

    @Test fun environmentInsertionOrderAndDisplayMetadataDoNotChangeTheIdentity() = runBlocking {
        val original = localProfile().copy(env = linkedMapOf("Z" to "last", "A" to "first"))
        val reordered = original.copy(
            name = "renamed",
            createdAt = 999L,
            env = linkedMapOf("A" to "first", "Z" to "last")
        )
        val first = model(original).resolver.capture("/workspace")
        val second = model(reordered).resolver.capture("/workspace")
        assertEquals(first.identity, second.identity)
    }

    @Test fun executionConfigurationAndEachChrootInstanceFieldSeparateIdentities() = runBlocking {
        val original = localProfile().copy(
            localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("instance", 11L, 22L, 33L),
            extraBindings = listOf("/one:/mnt/one", "/two:/mnt/two"),
            extraArgs = listOf("--first", "--second"),
            env = mapOf("TOKEN" to "fixture-env-value")
        )
        val instance = original.chrootInstance!!
        val variants = listOf(
            original.copy(id = "other-profile"),
            original.copy(rootfsSource = RootfsSource.Asset("other-image.bin")),
            original.copy(rootfsSource = RootfsSource.LocalFile("content://images/replaced")),
            original.copy(shellPath = "/bin/bash"),
            original.copy(shellPath = null),
            original.copy(extraBindings = original.extraBindings.reversed()),
            original.copy(extraArgs = original.extraArgs.reversed()),
            original.copy(env = mapOf("TOKEN" to "fixture-env-replacement")),
            original.copy(localRuntime = LocalContainerRuntime.PROOT),
            original.copy(chrootInstance = null),
            original.copy(chrootInstance = instance.copy(id = "replacement")),
            original.copy(chrootInstance = instance.copy(device = 12L)),
            original.copy(chrootInstance = instance.copy(inode = 23L)),
            original.copy(chrootInstance = instance.copy(installGeneration = 34L))
        )
        val baseline = model(original).resolver.capture("/workspace").identity
        variants.forEachIndexed { index, profile ->
            val changed = model(profile).resolver.capture("/workspace").identity
            assertNotEquals("Execution variant $index", baseline, changed)
        }
    }

    @Test fun localProotModeStillSeparatesProotAndChrootWithoutInvokingARuntime() = runBlocking {
        val model = model(localProfile())
        val proot = model.resolver.capture("/workspace")
        model.settings.upsertCustomProfile(localProfile().copy(localRuntime = LocalContainerRuntime.CHROOT))
        val chroot = model.resolver.capture("/workspace")
        assertEquals(ExecutionMode.LOCAL_PROOT, model.mode.currentMode())
        assertNotEquals(proot.identity, chroot.identity)
        assertCancelled { proot.checkCurrent() }
        verify { model.connection wasNot Called }
        coVerify(exactly = 0) { model.dao.getConnectionById(any()) }
    }

    @Test fun workspacePathsAreNormalizedLexicallyAndDifferentPathsSeparateIdentities() = runBlocking {
        val model = model(localProfile())
        val normalized = model.resolver.capture("/not-present/project").identity
        assertEquals(normalized, model.resolver.capture("//not-present/./a/../project/").identity)
        assertEquals(
            model.resolver.capture("/project").identity,
            model.resolver.capture("/../../project").identity
        )
        assertNotEquals(normalized, model.resolver.capture("/not-present/other").identity)
        model.resolver.capture("/legal space/line\nbreak/back\\slash").checkCurrent()
        assertTrue(runCatching { model.resolver.capture("relative") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { model.resolver.capture("/invalid\u0000path") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun missingSelectedProfileAndMissingBuiltinAreRejectedWithoutFallback() = runBlocking {
        val model = model(localProfile().copy(env = mapOf("TOKEN" to "fixture-private-env")))
        model.settings.setActiveProfile("missing")
        val failure = runCatching { model.resolver.capture("/workspace") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(failure?.message.orEmpty().contains("fixture-private-env"))
        val empty = SourceModel(ContainerSettingsRepository(MemoryDataStore()))
        assertTrue(runCatching { empty.resolver.capture("/workspace") }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun selectedProfileMustMatchTheCurrentExecutionMode() = runBlocking {
        val model = model(localProfile())
        model.mode.setMode(ExecutionMode.REMOTE_SSH)
        assertTrue(runCatching { model.resolver.capture("/workspace") }.exceptionOrNull() is IllegalStateException)
        coVerify(exactly = 0) { model.dao.getConnectionById(any()) }
    }

    @Test fun sameRemotePathIsSeparatedByHostPortUsernameProtocolAndConnectionId() = runBlocking {
        val original = remoteEntity()
        val baseline = remoteModel(original).resolver.capture("/same/path").identity
        val endpoints = listOf(
            original.copy(host = "other.example"),
            original.copy(port = 2222),
            original.copy(username = "other-user"),
            original.copy(protocol = RemoteProtocol.FTP),
            original.copy(id = "other-connection")
        )
        endpoints.forEachIndexed { index, endpoint ->
            assertNotEquals(
                "Endpoint variant $index", baseline,
                remoteModel(endpoint).resolver.capture("/same/path").identity
            )
        }
        val differentRoot = remoteModel(original, remoteProfile().copy(
            rootfsSource = RootfsSource.RemoteSsh(original.id, "/another/root")
        ))
        assertNotEquals(baseline, differentRoot.resolver.capture("/same/path").identity)
    }

    @Test fun endpointEditsAndDeletionInvalidateAnOldSourceBeforeChangesAreCollected() = runBlocking {
        val original = remoteEntity()
        val changedEndpoints = listOf(
            original.copy(host = "replacement.example"),
            original.copy(port = 2200),
            original.copy(username = "replacement-user"),
            original.copy(protocol = RemoteProtocol.FTP),
            original.copy(id = "replacement-id")
        )
        changedEndpoints.forEach { endpoint ->
            val model = remoteModel(original)
            val source = model.resolver.capture("/workspace")
            model.endpoints.value = listOf(endpoint)
            assertSourceFailure { source.checkCurrent() }
        }
        val model = remoteModel(original)
        val source = model.resolver.capture("/workspace")
        model.endpoints.value = emptyList()
        assertSourceFailure { source.checkCurrent() }
    }

    @Test fun changingEndpointDuringCaptureFailsClosed() = runBlocking {
        val model = remoteModel()
        val original = remoteEntity()
        var reads = 0
        coEvery { model.dao.getConnectionById(original.id) } answers {
            if (++reads == 1) original else original.copy(host = "changed.example")
        }
        assertCancelled { model.resolver.capture("/workspace") }
        assertEquals(2, reads)
    }

    @Test fun missingRemoteConnectionAndInvalidRemoteProfileAreRejectedOffline() = runBlocking {
        val model = remoteModel()
        model.endpoints.value = emptyList()
        assertTrue(runCatching { model.resolver.capture("/workspace") }.exceptionOrNull() is IllegalStateException)
        model.settings.upsertCustomProfile(remoteProfile().copy(rootfsSource = RootfsSource.Asset("not-ssh")))
        assertTrue(runCatching { model.resolver.capture("/workspace") }.exceptionOrNull() is IllegalStateException)
        coVerify(exactly = 0) { model.connection.connect(any<RemoteConnectionConfig>()) }
    }

    @Test fun modeRoundTripInvalidatesOldSourcesEvenWithoutObservingChanges() = runBlocking {
        val model = model(localProfile())
        val first = model.resolver.capture("/workspace")
        model.mode.setMode(ExecutionMode.REMOTE_SSH)
        model.mode.setMode(ExecutionMode.LOCAL_PROOT)
        assertCancelled { first.checkCurrent() }
        assertEquals(first.identity, model.resolver.capture("/workspace").identity)
    }

    @Test fun profileSelectionRoundTripInvalidatesOldSourcesEvenWithoutObservingChanges() = runBlocking {
        val model = model(localProfile())
        model.settings.upsertCustomProfile(localProfile("other"))
        val first = model.resolver.capture("/workspace")
        model.settings.setActiveProfile("other")
        model.settings.setActiveProfile("profile")
        assertCancelled { first.checkCurrent() }
        assertEquals(first.identity, model.resolver.capture("/workspace").identity)
    }

    @Test fun configurationRoundTripInvalidatesOldSourcesButRestoresTheirStableKey() = runBlocking {
        val profile = localProfile()
        val model = model(profile)
        val first = model.resolver.capture("/workspace")
        model.settings.upsertCustomProfile(profile.copy(env = mapOf("EDITOR" to "changed")))
        model.settings.upsertCustomProfile(profile)
        assertCancelled { first.checkCurrent() }
        assertEquals(first.identity, model.resolver.capture("/workspace").identity)
    }

    @Test fun verificationRereadsRepositoryContentsEvenIfItsLocalRevisionsHaveNotAdvanced() = runBlocking {
        val store = MemoryDataStore()
        val model = model(localProfile(), store)
        val first = model.resolver.capture("/workspace")
        val revision = model.settings.profileConfigurationRevision
        val otherRepository = ContainerSettingsRepository(store)
        otherRepository.upsertCustomProfile(localProfile().copy(shellPath = "/bin/bash"))
        assertEquals(revision, model.settings.profileConfigurationRevision)
        assertCancelled { first.checkCurrent() }
    }

    @Test fun connectedChannelDisconnectAndReconnectInvalidateOldTokensButKeepTheStableKey() = runBlocking {
        val model = remoteModel()
        val firstTransport = model.connect()
        val first = model.resolver.capture("/workspace")
        first.checkCurrent()
        verify(atLeast = 1) { model.connection.checkIdentity(firstTransport) }
        model.disconnect()
        assertCancelled { first.checkCurrent() }
        val secondTransport = model.connect()
        assertNotEquals(firstTransport.generation, secondTransport.generation)
        assertCancelled { first.checkCurrent() }
        assertEquals(first.identity, model.resolver.capture("/workspace").identity)
    }

    @Test fun identityGenerationFencesReconnectEvenWhenConnectionStateWasConflated() = runBlocking {
        val model = remoteModel()
        model.connect()
        val first = model.resolver.capture("/workspace")
        model.connect()
        assertEquals(ConnectionState.CONNECTED, model.connectionState.value)
        assertCancelled { first.checkCurrent() }
    }

    @Test fun liveIdentityValidationIsNotReplacedByOnlyReadingItsFlow() = runBlocking {
        val model = remoteModel()
        val identity = model.connect()
        val first = model.resolver.capture("/workspace")
        every { model.connection.checkIdentity(identity) } throws CancellationException("fixture channel revoked")
        assertCancelled { first.checkCurrent() }
    }

    @Test fun offlineCaptureIsUsableAndConnectingLaterInvalidatesItsToken() = runBlocking {
        val model = remoteModel()
        val first = model.resolver.capture("/workspace")
        first.checkCurrent()
        verify(exactly = 0) { model.connection.captureIdentity() }
        verify(exactly = 0) { model.connection.checkIdentity(any()) }
        model.connect()
        assertCancelled { first.checkCurrent() }
        assertEquals(first.identity, model.resolver.capture("/workspace").identity)
        coVerify(exactly = 0) { model.connection.connect(any<RemoteConnectionConfig>()) }
        coVerify(exactly = 0) { model.connection.connect() }
        coVerify(exactly = 0) { model.connection.acquireSftp(any()) }
        verify(exactly = 0) { model.connection.startExecSession(any<String>()) }
        verify(exactly = 0) { model.connection.config }
    }

    @Test fun offlineCapturesDoNotDecryptOrHashAuthenticationCiphertext() = runBlocking {
        mockkObject(KeystoreCipher)
        try {
            every { KeystoreCipher.decryptString(any()) } throws AssertionError("Unexpected credential access")
            every { KeystoreCipher.decryptBytes(any()) } throws AssertionError("Unexpected credential access")
            val model = remoteModel()
            val first = model.resolver.capture("/workspace")
            model.endpoints.value = listOf(remoteEntity().copy(
                name = "renamed connection",
                authType = "key",
                authData = "different-fixture-ciphertext",
                passphrase = "different-fixture-passphrase",
                sortOrder = 99,
                createdAt = 999L
            ))
            first.checkCurrent()
            assertEquals(first.identity, model.resolver.capture("/workspace").identity)
            verify(exactly = 0) { KeystoreCipher.decryptString(any()) }
            verify(exactly = 0) { KeystoreCipher.decryptBytes(any()) }
            verify(exactly = 0) { model.connection.captureIdentity() }
            coVerify(exactly = 0) { model.connection.connect(any<RemoteConnectionConfig>()) }
        } finally {
            unmockkObject(KeystoreCipher)
        }
    }

    @Test fun changesEmitsInitiallyBeforeWaitingForRepositoryFlows() = runBlocking {
        val model = model(localProfile())
        every { model.dao.getAllConnections() } returns flow { throw IOException("fixture flow unavailable") }
        assertEquals(Unit, model.resolver.changes.first())
        coVerify(exactly = 0) { model.dao.getConnectionById(any()) }
    }

    @Test fun changesPropagatesRepositoryFlowFailures() = runBlocking {
        val model = model(localProfile())
        val failure = IOException("fixture flow unavailable")
        every { model.dao.getAllConnections() } returns flow { throw failure }
        val propagated = requireNotNull(runCatching { model.resolver.changes.collect {} }.exceptionOrNull())
        assertEquals(IOException::class.java, propagated.javaClass)
        assertEquals(failure.message, propagated.message)
        assertSame(failure, propagated.cause ?: propagated)
    }

    @Test fun changesObservesRevisionsConfigurationAndChannelGeneration() = runTest {
        val model = remoteModel()
        var events = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            model.resolver.changes.collect { events++ }
        }
        runCurrent()
        assertTrue(events > 0)
        var before = events
        model.mode.setMode(ExecutionMode.LOCAL_PROOT)
        model.mode.setMode(ExecutionMode.REMOTE_SSH)
        runCurrent()
        assertTrue(events > before)

        before = events
        model.settings.setActiveProfile("missing")
        model.settings.setActiveProfile("profile")
        runCurrent()
        assertTrue(events > before)

        before = events
        model.settings.upsertCustomProfile(remoteProfile().copy(shellPath = "/bin/bash"))
        runCurrent()
        assertTrue(events > before)

        before = events
        model.endpoints.value = listOf(remoteEntity().copy(host = "changed.example"))
        runCurrent()
        assertTrue(events > before)

        before = events
        model.connect()
        runCurrent()
        assertTrue(events > before)

        before = events
        model.connect()
        runCurrent()
        assertTrue(events > before)
    }

    @Test fun connectionEventsProjectAwayAuthenticationAndDisplayFields() = runTest {
        val model = remoteModel()
        var events = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            model.resolver.changes.collect { events++ }
        }
        runCurrent()
        val before = events
        model.endpoints.value = listOf(remoteEntity().copy(
            name = "new display name",
            authData = "changed-fixture-ciphertext",
            authType = "key",
            passphrase = "changed-fixture-passphrase",
            createdAt = 9L,
            sortOrder = 8
        ))
        runCurrent()
        assertEquals(before, events)
        model.endpoints.value = listOf(model.endpoints.value.single().copy(username = "other-user"))
        runCurrent()
        assertTrue(events > before)
    }

    @Test fun captureAndVerificationPropagateRepositoryFailuresAndCancellation() = runBlocking {
        val model = remoteModel()
        val first = model.resolver.capture("/workspace")
        val ioFailure = IOException("fixture repository unavailable")
        coEvery { model.dao.getConnectionById(any()) } throws ioFailure
        assertSame(ioFailure, runCatching { model.resolver.capture("/workspace") }.exceptionOrNull())
        assertSame(ioFailure, runCatching { first.checkCurrent() }.exceptionOrNull())
        val cancellation = CancellationException("fixture cancelled")
        coEvery { model.dao.getConnectionById(any()) } throws cancellation
        assertSame(cancellation, runCatching { model.resolver.capture("/workspace") }.exceptionOrNull())
        assertSame(cancellation, runCatching { first.checkCurrent() }.exceptionOrNull())
    }

    private suspend fun model(
        profile: ContainerProfile,
        store: DataStore<Preferences> = MemoryDataStore()
    ): SourceModel = SourceModel(ContainerSettingsRepository(store)).apply {
        settings.upsertCustomProfile(profile)
        settings.setActiveProfile(profile.id)
        mode.setMode(profile.mode)
    }

    private suspend fun remoteModel(
        endpoint: RemoteConnectionEntity = remoteEntity(),
        profile: ContainerProfile = remoteProfile(endpoint.id)
    ): SourceModel = model(profile).apply { endpoints.value = listOf(endpoint) }

    private fun diskDataStore(file: File): DataStore<Preferences> {
        val owner = SupervisorJob()
        dataStoreOwners += owner
        return PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
    }

    private suspend fun assertCancelled(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected cancellation, received ${failure?.javaClass?.simpleName}", failure is CancellationException)
    }

    private suspend fun assertSourceFailure(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue(failure is CancellationException || failure is IllegalStateException)
    }

    private fun localProfile(id: String = "profile") = ContainerProfile(
        id = id,
        name = "Test container",
        rootfsSource = RootfsSource.LocalFile("content://images/test"),
        shellPath = "/bin/sh",
        isBuiltin = false,
        createdAt = 1L
    )

    private fun remoteProfile(connectionId: String = "connection") = localProfile().copy(
        mode = ExecutionMode.REMOTE_SSH,
        rootfsSource = RootfsSource.RemoteSsh(connectionId, "/remote/root")
    )

    private fun remoteEntity() = RemoteConnectionEntity(
        id = "connection",
        name = "Test connection",
        protocol = RemoteProtocol.SFTP,
        host = "host.example",
        port = 22,
        username = "user",
        authData = "fixture-ciphertext",
        passphrase = "fixture-passphrase"
    )

    private class MemoryDataStore : DataStore<Preferences> {
        private val preferences = MutableStateFlow(emptyPreferences())
        private val mutation = Mutex()
        override val data: Flow<Preferences> = preferences.asStateFlow()

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = mutation.withLock {
            transform(preferences.value).also { preferences.value = it }
        }
    }

    private class SourceModel(val settings: ContainerSettingsRepository) {
        val mode = ExecutionModeHolder()
        val endpoints = MutableStateFlow<List<RemoteConnectionEntity>>(emptyList())
        val dao = mockk<RemoteConnectionDao>()
        val connection = mockk<RemoteSshConnection>()
        val connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
        val identityState = MutableStateFlow<RemoteConnectionIdentity?>(null)
        val resolver: AttachmentDraftSourceResolver

        init {
            every { dao.getAllConnections() } returns endpoints
            coEvery { dao.getConnectionById(any()) } answers {
                endpoints.value.singleOrNull { it.id == firstArg<String>() }
            }
            every { connection.connectionState } returns connectionState
            every { connection.identityState } returns identityState
            every { connection.checkIdentity(any()) } answers {
                if (identityState.value !== firstArg<RemoteConnectionIdentity>() || connectionState.value != ConnectionState.CONNECTED) {
                    throw CancellationException("Fixture channel changed")
                }
            }
            resolver = AttachmentDraftSourceResolver(mode, settings, dao, connection)
        }

        fun connect(): RemoteConnectionIdentity = RemoteConnectionIdentity(mockk(), "/home/user").also {
            identityState.value = it
            connectionState.value = ConnectionState.CONNECTED
        }

        fun disconnect() {
            identityState.value = null
            connectionState.value = ConnectionState.DISCONNECTED
        }
    }
}
