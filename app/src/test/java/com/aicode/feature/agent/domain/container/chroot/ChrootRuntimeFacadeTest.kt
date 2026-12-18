package com.aicode.feature.agent.domain.container.chroot

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.MobileBuildConfigurator
import com.aicode.feature.agent.domain.container.MobileBuildInitScriptConflict
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorization
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeRemoval
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.root.RootAuthorityCoordinator
import com.aicode.feature.agent.domain.root.RootMemoryDataStore
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.RootAccessSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.Runs
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ChrootRuntimeFacadeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val instance = ChrootInstance("0123456789abcdef01234567", 5, 19, 42)
    private val profile = ContainerProfile("profile", "fixture", RootfsSource.Asset("alpine-rootfs.bin"),
        null, isBuiltin = false, localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
    private val workspace = "/data/user/0/com.ajiu/files/projects/fixture"
    private val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "session-1")

    private data class Fixture(
        val facade: ChrootRuntimeFacade,
        val manager: ChrootRuntimeManager,
        val authority: RootAuthorityCoordinator,
        val factory: ChrootProcessFactory,
        val sources: ChrootAppSourceCapture,
        val scope: CoroutineScope,
        val revision: MutableStateFlow<Long>,
        val revokeConfiguration: () -> Unit,
        val runtimeFactory: ChrootRuntimeProcessFactory,
        val session: MutableStateFlow<ChrootRuntimeSession?>,
        val revokeSession: () -> Unit,
        val installer: ChrootInstanceInstaller,
        val failedInstances: MutableStateFlow<Set<String>>,
        val settings: ContainerSettingsRepository,
        val snapshot: ContainerProfileSnapshot,
        val unpublishedInstalls: MutableStateFlow<Set<String>>,
        val recovery: ChrootRecoveryRepository,
        val diagnostics: ChrootRuntimeDiagnostics,
        val removalPending: MutableStateFlow<Set<String>>,
        val storedProfiles: MutableStateFlow<List<ContainerProfile>>
    ) : AutoCloseable {
        override fun close() { scope.cancel() }
    }

    private suspend fun TestScope.fixture(
        profile: ContainerProfile = this@ChrootRuntimeFacadeTest.profile,
        recoveryFile: File = File(temporary.newFolder(), "runtime.bin"),
        installerFactory: ((RootAuthorityCoordinator, CoroutineScope) -> ChrootInstanceInstaller)? = null,
        controlFactory: (ChrootLaunch) -> ChrootControlTransport = { error("No background request may start a control channel") },
        mobileBuild: MobileBuildConfigurator? = null,
        startupMessage: (Int) -> String = { "CHROOT runtime could not start the requested task" }
    ): Fixture {
        val rootRepository = RootAccessSettingsRepository(RootMemoryDataStore(), backgroundScope)
        val authority = RootAuthorityCoordinator(rootRepository, backgroundScope)
        authority.setEnabled(true)
        authority.accessSnapshot()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val recovery = ChrootRecoveryRepository(recoveryFile)
        val factory = mockk<ChrootProcessFactory>()
        every { factory.startChecked(any(), any()) } answers {
            if (!secondArg<() -> Boolean>()()) throw ChrootRuntimeUnavailable("Fixture runtime request expired before dispatch")
            factory.start(firstArg())
        }
        val diagnostics = ChrootRuntimeDiagnostics(File(temporary.newFolder(), "failures.bin"))
        val manager = ChrootRuntimeManager(authority, factory, recovery, scope, Dispatchers.IO,
            controlFactory, { System.nanoTime() / 1_000_000 }, diagnostics)
        val installer = installerFactory?.invoke(authority, scope) ?: mockk<ChrootInstanceInstaller>()
        val failedInstances = MutableStateFlow<Set<String>>(emptySet())
        val unpublishedInstalls = MutableStateFlow<Set<String>>(emptySet())
        val removalPending = MutableStateFlow<Set<String>>(emptySet())
        if (installerFactory == null) {
            every { installer.isHealthy } returns MutableStateFlow(true)
            every { installer.failedInstances } returns failedInstances
            every { installer.unpublishedInstalls } returns unpublishedInstalls
            every { installer.removalPending } returns removalPending
            every { installer.prepareHome(any(), true) } answers {
                File("/data/user/0/com.ajiu/files/chroot-home/${firstArg<ChrootInstance>().id}")
            }
        }
        val revision = MutableStateFlow(7L)
        val settings = mockk<ContainerSettingsRepository>()
        val storedProfiles = MutableStateFlow(listOf(profile))
        every { settings.customProfilesFlow } returns storedProfiles
        every { settings.profileConfigurationRevision } answers { revision.value }
        every { settings.profileConfigurationRevisions } returns revision
        val snapshot = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 1L, revision.value, Any())
        coEvery { settings.captureProfileSnapshot() } returns snapshot
        every { settings.checkProfileSnapshot(snapshot) } answers {
            if (snapshot.configurationRevision != revision.value) throw CancellationException("profile changed")
        }
        coEvery { settings.publishChrootInstance(snapshot, profile, any(), any()) } coAnswers {
            arg<() -> Unit>(3).invoke()
            settings.checkProfileSnapshot(snapshot)
            val installed = thirdArg<ChrootInstance?>()
            arg<() -> Unit>(3).invoke()
            storedProfiles.value = if (installed == null) storedProfiles.value.filterNot { it.id == profile.id }
            else storedProfiles.value.map { if (it.id == profile.id) it.copy(chrootInstance = installed) else it }
            revision.value++
        }
        val configurationRevocation = AtomicReference<() -> Unit>({})
        every { settings.registerConfigurationRevocation(any()) } answers {
            configurationRevocation.set(firstArg())
            AutoCloseable { configurationRevocation.set({}) }
        }
        val runtimeFactory = mockk<ChrootRuntimeProcessFactory>()
        val session = MutableStateFlow<ChrootRuntimeSession?>(null)
        every { runtimeFactory.currentSession } returns session
        val sessionRevocation = AtomicReference<() -> Unit>({})
        every { runtimeFactory.registerSessionRevocation(any()) } answers {
            sessionRevocation.set(firstArg())
            AutoCloseable { sessionRevocation.set({}) }
        }
        every { runtimeFactory.checkSession(any()) } answers {
            val expected = firstArg<ChrootRuntimeSession>()
            if (session.value !== expected || authority.accessState.value != expected.rootState || !expected.rootState.enabled) {
                throw CancellationException("session revoked")
            }
        }
        coEvery { runtimeFactory.ensureFromUser(any()) } coAnswers {
            val expected = firstArg<RootAccessState>()
            if (!expected.enabled || authority.accessSnapshot() != expected) throw CancellationException("Root changed")
            session.value ?: ChrootRuntimeSession("user-session", expected).also { session.value = it }
        }
        coEvery { runtimeFactory.ensureSession(any()) } coAnswers {
            session.value ?: ChrootRuntimeSession("policy-session", firstArg()).also { session.value = it }
        }
        val sources = mockk<ChrootAppSourceCapture>()
        every { sources.capture(profile, workspace) } returns ChrootAppSources(profile, workspace,
            "/data/user/0/com.ajiu/files/chroot-home/${instance.id}", ChrootAppIdentity(10445, 10445, listOf(3003)),
            emptyList(), "nameserver 223.5.5.5\n")
        return Fixture(ChrootRuntimeFacade(authority, manager, recovery, installer, settings, runtimeFactory, sources::capture,
            temporary.newFolder(), scope, mobileBuild, startupMessage = startupMessage),
            manager, authority, factory, sources, scope, revision, { configurationRevocation.get().invoke() },
            runtimeFactory, session, { session.value = null; sessionRevocation.get().invoke() },
            installer, failedInstances, settings, snapshot, unpublishedInstalls, recovery, diagnostics, removalPending, storedProfiles)
    }

    private data class PreviousHome(
        val files: File,
        val home: File,
        val dns: File,
        val gitSource: File,
        val userFile: File
    ) {
        val gitTarget get() = File(home, ".aicode/git-auth")
    }

    private fun previousHome(): PreviousHome {
        val files = temporary.newFolder()
        val directoryMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val fileMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        fun directory(path: String) = Files.createDirectories(File(files, path).toPath(), directoryMode).toFile()
        fun file(path: String, content: String): File = File(files, path).also {
            Files.createFile(it.toPath(), fileMode)
            it.writeText(content, Charsets.US_ASCII)
        }
        val home = directory("chroot-home/${instance.id}")
        val dnsDirectory = directory("chroot-dns/${instance.id}")
        val marker = "${instance.id}\n${instance.device}\n${instance.inode}\n${instance.installGeneration}\n"
        file("chroot-home/${instance.id}/.instance", marker)
        file("chroot-dns/${instance.id}/.instance", marker)
        directory("chroot-home/${instance.id}/workspace")
        listOf("skills", "agents", "memory", "docs", "bin", "lib", "plugins", "scripts", "prompts.custom", "tool-output")
            .forEach { directory("chroot-home/${instance.id}/.aicode/$it") }
        val userFile = file("chroot-home/${instance.id}/user-data", "keep previous instance data\n")
        val dns = file("${dnsDirectory.relativeTo(files).path}/resolv.conf", "nameserver 192.0.2.53\nnameserver 2001:db8::53\n")
        val gitSource = directory("aicode/git-auth")
        file("aicode/git-auth/fixture.conf", "synthetic authentication fixture\n")
        return PreviousHome(files, home, dns, gitSource, userFile)
    }

    private fun PreviousHome.installer(authority: RootAuthorityCoordinator, scope: CoroutineScope): ChrootInstanceInstaller =
        ChrootInstanceInstaller(authority, ChrootArchiveWriter(),
            { _, _ -> throw AssertionError("Home preparation must not start an installer helper") },
            { throw AssertionError("Home preparation must not open a rootfs archive") },
            files, File(files, "installer.bin"), scope, Dispatchers.IO, { instance.installGeneration }, { 10445 })

    private fun fileIdentity(file: File): ChrootFileIdentity {
        val attributes = Files.readAttributes(file.toPath(), "unix:dev,ino", NOFOLLOW_LINKS)
        return ChrootFileIdentity((attributes["dev"] as Number).toLong(), (attributes["ino"] as Number).toLong())
    }

    private fun Fixture.observePreviousHome(previous: PreviousHome): LinkedBlockingQueue<List<ChrootMount>> {
        val reads = LinkedBlockingQueue<List<ChrootMount>>()
        every { sources.capture(profile, workspace) } answers {
            assertTrue("prepareHome must create the target before source capture", Files.isDirectory(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
            val mounts = listOf(
                ChrootMount(ChrootMountKind.DIRECTORY, false, previous.home.path, "/root", fileIdentity(previous.home)),
                ChrootMount(ChrootMountKind.FILE, true, previous.dns.path, "/etc/resolv.conf", fileIdentity(previous.dns)),
                ChrootMount(ChrootMountKind.DIRECTORY, true, previous.gitSource.path, "/root/.aicode/git-auth", fileIdentity(previous.gitSource))
            )
            reads.add(mounts)
            ChrootAppSources(profile, workspace, previous.home.path, ChrootAppIdentity(10445, 10445, listOf(3003)),
                mounts, previous.dns.readText(Charsets.US_ASCII))
        }
        return reads
    }

    @Test fun captureUpgradesPreviousHomeWithRealInstallerBeforeFreezingMountsAndPreservesRepeatedIdentities() = runTest {
        val previous = previousHome()
        val homeIdentity = fileIdentity(previous.home)
        val dnsIdentity = fileIdentity(previous.dns)
        val userIdentity = fileIdentity(previous.userFile)
        val dns = previous.dns.readBytes()
        val userData = previous.userFile.readBytes()
        val homeMarker = File(previous.home, ".instance").readBytes()
        val dnsMarker = File(previous.dns.parentFile, ".instance").readBytes()
        assertTrue(runCatching { fileIdentity(previous.gitTarget) }.exceptionOrNull() is NoSuchFileException)
        fixture(installerFactory = { authority, scope -> previous.installer(authority, scope) }).use { fixture ->
            val reads = fixture.observePreviousHome(previous)

            val first = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}

            first.checkCurrent()
            assertEquals(previous.home.path, first.homePath)
            assertTrue(Files.isDirectory(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
            val targetIdentity = fileIdentity(previous.gitTarget)
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
            assertEquals(Files.getOwner(previous.files.toPath(), NOFOLLOW_LINKS), Files.getOwner(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
            repeat(2) {
                val repeated = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                repeated.checkCurrent()
                assertEquals(first.digest, repeated.digest)
                assertSame(first.binding, repeated.binding)
                assertEquals(homeIdentity, fileIdentity(previous.home))
                assertEquals(targetIdentity, fileIdentity(previous.gitTarget))
                assertEquals(userIdentity, fileIdentity(previous.userFile))
                assertEquals(dnsIdentity, fileIdentity(previous.dns))
                assertArrayEquals(userData, previous.userFile.readBytes())
                assertArrayEquals(dns, previous.dns.readBytes())
                assertArrayEquals(homeMarker, File(previous.home, ".instance").readBytes())
                assertArrayEquals(dnsMarker, File(previous.dns.parentFile, ".instance").readBytes())
            }
            assertTrue(reads.isNotEmpty())
            reads.forEach { mounts ->
                val mount = mounts.single { it.target == "/root/.aicode/git-auth" }
                assertTrue(mount.readOnly)
                assertEquals(ChrootMountKind.DIRECTORY, mount.kind)
                assertEquals(previous.gitSource.path, mount.source)
                assertEquals(fileIdentity(previous.gitSource), mount.identity)
                assertEquals(targetIdentity, fileIdentity(File(previous.home, mount.target.removePrefix("/root/"))))
            }
            assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertFalse(File(previous.files, "installer.bin").exists())
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
        }
    }

    @Test fun concurrentCapturesUpgradeTheSamePreviousHomeWithRealInstallerAndBothBindingsRemainCurrent() = runTest {
        val previous = previousHome()
        val homeIdentity = fileIdentity(previous.home)
        val dnsIdentity = fileIdentity(previous.dns)
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        fixture(installerFactory = { authority, scope -> previous.installer(authority, scope) }).use { fixture ->
            fixture.session.value = ChrootRuntimeSession("concurrent-home-upgrade", fixture.authority.accessSnapshot())
            val reads = fixture.observePreviousHome(previous)
            val owners = listOf(owner, RuntimeOwner(RuntimeOwnerKind.PLUGIN, "concurrent-upgrade"))
            val calls = owners.map { capturedOwner ->
                async(Dispatchers.IO) {
                    val entered = AtomicBoolean()
                    fixture.facade.capture(profile, 7, workspace, capturedOwner, "source-1") {
                        if (entered.compareAndSet(false, true)) {
                            ready.countDown()
                            if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("Concurrent captures were not released")
                        }
                    }
                }
            }
            try {
                awaitIo { assertTrue(ready.await(5, TimeUnit.SECONDS)) }
                assertTrue(runCatching { fileIdentity(previous.gitTarget) }.exceptionOrNull() is NoSuchFileException)
                release.countDown()
                val captures = awaitIo { calls.awaitAll() }
                assertEquals(owners, captures.map { it.owner })
                captures.forEach { it.checkCurrent() }
                assertNotEquals(captures[0].digest, captures[1].digest)
                assertEquals(homeIdentity, fileIdentity(previous.home))
                assertEquals(dnsIdentity, fileIdentity(previous.dns))
                assertEquals("keep previous instance data\n", previous.userFile.readText())
                assertTrue(Files.isDirectory(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
                assertTrue(reads.size >= 2)
                reads.forEach { mounts ->
                    val mount = mounts.single { it.target == "/root/.aicode/git-auth" }
                    assertTrue(mount.readOnly)
                    assertTrue(Files.isDirectory(File(previous.home, mount.target.removePrefix("/root/")).toPath(), NOFOLLOW_LINKS))
                }
                assertEquals(2, fixture.manager.instanceState(instance.id).authorizedOwners)
                assertFalse(File(previous.files, "installer.bin").exists())
                verify(exactly = 0) { fixture.factory.captureHelper() }
                verify(exactly = 0) { fixture.factory.start(any()) }
            } finally {
                release.countDown()
                calls.forEach { it.cancel() }
            }
        }
    }

    @Test fun captureRejectsPreviousHomeMarkerSymlinkAndOwnerFailuresBeforeSourcesOrHelperStart() = runTest {
        for (change in listOf("home-marker", "dns-marker", "symlink", "owner")) {
            val previous = previousHome()
            val outside = temporary.newFolder()
            val sentinel = File(outside, "sentinel").apply { writeText("keep outside data") }
            val homeMarker = File(previous.home, ".instance")
            val dnsMarker = File(previous.dns.parentFile, ".instance")
            when (change) {
                "home-marker" -> homeMarker.writeText("mismatched instance\n")
                "dns-marker" -> dnsMarker.writeText("mismatched instance\n")
                "symlink" -> Files.createSymbolicLink(previous.gitTarget.toPath(), outside.toPath())
            }
            val homeBytes = homeMarker.readBytes()
            val dnsBytes = dnsMarker.readBytes()
            val dnsIdentity = fileIdentity(previous.dns)
            val targetIdentity = if (change == "symlink") fileIdentity(previous.gitTarget) else null
            fixture(installerFactory = { authority, scope -> previous.installer(authority, scope) }).use { fixture ->
                val reads = fixture.observePreviousHome(previous)
                try {
                    if (change == "owner") {
                        val otherOwner = UserPrincipal { "fixture-other-owner" }
                        assertNotEquals(Files.getOwner(previous.files.toPath(), NOFOLLOW_LINKS), otherOwner)
                        mockkStatic(Files::class)
                        every { Files.getOwner(previous.home.toPath(), NOFOLLOW_LINKS) } returns otherOwner
                    }
                    val failure = runCatching {
                        fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                    }.exceptionOrNull()
                    assertTrue("$change must fail home preparation: $failure", failure is IOException)
                    assertTrue(reads.isEmpty())
                    assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
                    assertArrayEquals(homeBytes, homeMarker.readBytes())
                    assertArrayEquals(dnsBytes, dnsMarker.readBytes())
                    assertEquals(dnsIdentity, fileIdentity(previous.dns))
                    assertEquals("keep previous instance data\n", previous.userFile.readText())
                    assertEquals("keep outside data", sentinel.readText())
                    assertEquals(listOf("sentinel"), outside.list()!!.toList())
                    if (change == "symlink") {
                        assertTrue(Files.isSymbolicLink(previous.gitTarget.toPath()))
                        assertEquals(outside.toPath(), Files.readSymbolicLink(previous.gitTarget.toPath()))
                        assertEquals(targetIdentity, fileIdentity(previous.gitTarget))
                    } else assertFalse(Files.exists(previous.gitTarget.toPath(), NOFOLLOW_LINKS))
                    verify(exactly = 0) { fixture.sources.capture(profile, workspace) }
                    verify(exactly = 0) { fixture.factory.captureHelper() }
                    verify(exactly = 0) { fixture.factory.start(any()) }
                    coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
                    coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
                } finally {
                    if (change == "owner") unmockkStatic(Files::class)
                }
            }
        }
    }

    @Test fun sourceAndRevisionGuardsRejectCaptureBeforePreparingHomeOrStartingHelpers() = runTest {
        for (change in listOf("source", "revision")) {
            fixture().use { fixture ->
                val failure = runCatching {
                    fixture.facade.capture(profile, 7, workspace, owner, "source-1") {
                        if (change == "source") throw CancellationException("source changed before preparation")
                        fixture.revision.value = 8
                    }
                }.exceptionOrNull()
                assertTrue("$change must reject before preparing home", failure is CancellationException)
                assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
                verify(exactly = 0) { fixture.installer.prepareHome(any(), any()) }
                verify(exactly = 0) { fixture.sources.capture(profile, workspace) }
                verify(exactly = 0) { fixture.factory.captureHelper() }
                verify(exactly = 0) { fixture.factory.start(any()) }
                coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
            }
        }
    }

    @Test fun defaultAllowChrootFirstCaptureReturnsCurrentBindingWithoutPendingAuthorization() = runTest {
        fixture().use { fixture ->
            val root = fixture.authority.accessSnapshot()
            assertTrue(root.enabled)
            // Only the broker session exists; this owner has never been manually authorized.
            val session = ChrootRuntimeSession("policy-session", root)
            fixture.session.value = session
            assertTrue(fixture.facade.state(profile).installed)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)

            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}

            capture.checkCurrent()
            assertEquals(owner, capture.owner)
            assertEquals(profile.id, capture.profileId)
            assertEquals(7L, capture.configurationRevision)
            assertEquals(instance, capture.instance)
            assertEquals(workspace, capture.workspacePath)
            assertTrue(capture.digest.isNotBlank())
            assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(1, fixture.facade.state(profile).authorizedOwners)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertSame(session, fixture.session.value)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun defaultAllowChrootSecondOwnerGetsAnIndependentBindingWithoutManualAuthorization() = runTest {
        fixture().use { fixture ->
            fixture.session.value = ChrootRuntimeSession("policy-session", fixture.authority.accessSnapshot())
            val other = RuntimeOwner(RuntimeOwnerKind.PLUGIN, owner.scopeId)

            val first = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            val second = fixture.facade.capture(profile, 7, workspace, other, "source-1") {}

            first.checkCurrent()
            second.checkCurrent()
            assertEquals(owner, first.owner)
            assertEquals(other, second.owner)
            assertNotEquals(first.digest, second.digest)
            assertFalse(first.binding === second.binding)
            assertEquals(2, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(2, fixture.facade.state(profile).authorizedOwners)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())

            fixture.facade.revokeOwner(owner)
            assertTrue(runCatching { first.checkCurrent() }.exceptionOrNull() is CancellationException)
            second.checkCurrent()
            assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(1, fixture.facade.state(profile).authorizedOwners)
            val repeated = fixture.facade.capture(profile, 7, workspace, other, "source-1") {}
            repeated.checkCurrent()
            assertEquals(second.digest, repeated.digest)
            assertSame(second.binding, repeated.binding)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun defaultAllowChrootRootOffRejectsWithoutPendingAuthorizationOrBootstrap() = runTest {
        fixture().use { fixture ->
            fixture.authority.setEnabled(false)
            assertFalse(fixture.facade.state(profile).rootEnabled)
            assertNull(fixture.session.value)

            val failure = runCatching {
                fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            }.exceptionOrNull()

            assertTrue(failure is IOException || failure is CancellationException)
            assertFalse(failure is LocalRuntimeAuthorizationRequired)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertNull(fixture.session.value)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(0, fixture.facade.state(profile).authorizedOwners)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun unknownCleanupRemainsAuditEvidenceButDoesNotBlockCaptureOrStart() = runTest {
        val launchId = "89abcdef0123456789abcdef"
        val process = TaskProcess()
        val currentLaunch = AtomicReference<ChrootLaunch>()
        val went = AtomicBoolean()
        fixture(controlFactory = { spec ->
            currentLaunch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                    if (type == ChrootFrameType.GO && went.compareAndSet(false, true)) {
                        process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(0).array())
                        process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                        process.finish()
                    }
                    return true
                }
                override fun close() = Unit
            }
        }).use { fixture ->
            val root = fixture.authority.accessSnapshot()
            fixture.recovery.recordIntent(instance.id, launchId, ChrootFileIdentity(instance.device, instance.inode),
                owner.identity, root.generation)
            fixture.recovery.recordCleanup(launchId, ChrootCleanupResult.UNKNOWN)
            val recorded = fixture.recovery.snapshot().single()
            fixture.diagnostics.record(instance.id, launchId,
                ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDERR),
                ChrootRuntimeFailure.nativeError("code=runtime_failed;stage=supervision;errno=22".toByteArray()),
                ChrootCleanupResult.UNKNOWN)
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, currentLaunch.get().token())
                process
            }

            try {
                assertEquals(ChrootRecoveryPhase.UNKNOWN, recorded.phase)
                assertTrue(fixture.recovery.canStart(instance.id))
                assertTrue(fixture.facade.state(profile).installed)
                assertFalse(fixture.facade.state(profile).recoveryRequired)
                val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                val task = awaitIo { fixture.facade.startStdio(capture, "/bin/true", emptyList()) }
                assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeTaskResult.Exited(0, null),
                    awaitIo { task.awaitTaskExit() })
                assertEquals(LocalRuntimeCleanup.VERIFIED, awaitIo { task.awaitCleanup() })
                capture.checkCurrent()
                assertTrue(went.get())
                assertEquals(owner.identity, currentLaunch.get().ownerIdentity)
                assertEquals(recorded, fixture.recovery.snapshot().single { it.launchId == launchId })
                assertTrue(fixture.manager.hasUnverifiedCleanup(instance.id))
                assertTrue(fixture.manager.failureSummary(instance.id).orEmpty().contains("failure=TRANSPORT/HELPER_STDERR"))
                assertTrue(fixture.manager.failureSummary(instance.id).orEmpty().contains("cleanup=UNKNOWN"))
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
                assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
                verify(exactly = 1) { fixture.factory.start(any()) }
                coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            } finally { process.finish() }
        }
    }

    @Test fun unknownCleanupDiagnosticRemainsBoundedAndNeverCreatesRecoveryEvidence() = runTest {
        for (diagnosticCleanup in listOf(null, ChrootCleanupResult.UNKNOWN)) {
            fixture().use { fixture ->
                val launchId = "89abcdef0123456789abcdef"
                fixture.recovery.recordIntent(instance.id, launchId, ChrootFileIdentity(instance.device, instance.inode),
                    owner.identity, fixture.authority.accessSnapshot().generation)
                fixture.recovery.recordCleanup(launchId, ChrootCleanupResult.UNKNOWN)
                val recorded = fixture.recovery.snapshot()
                fixture.diagnostics.record(instance.id, launchId,
                    ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDERR),
                    ChrootRuntimeFailure.nativeError("code=runtime_failed;stage=supervision;errno=22".toByteArray()),
                    diagnosticCleanup)

                val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                capture.checkCurrent()
                val summary = fixture.manager.failureSummary(instance.id).orEmpty()
                assertTrue(summary.contains("failure=TRANSPORT/HELPER_STDERR"))
                assertTrue(summary.contains("native=runtime_failed/supervision;errno=22"))
                assertTrue(summary.contains("cleanup=${diagnosticCleanup?.name ?: "UNRECORDED"}"))
                assertEquals(recorded, fixture.recovery.snapshot())
                assertEquals(ChrootRecoveryPhase.UNKNOWN, fixture.recovery.snapshot().single().phase)
                assertTrue(fixture.recovery.canStart(instance.id))
                assertFalse(fixture.facade.state(profile).recoveryRequired)
                assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
                verify(exactly = 0) { fixture.factory.start(any()) }
                coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
            }
        }
    }

    @Test fun installerPendingAndActiveRemovalStillRejectCapture() = runTest {
        fixture().use { fixture ->
            fixture.failedInstances.value = setOf(instance.id)
            assertTrue(fixture.facade.state(profile).recoveryRequired)
            val pendingFailure = runCatching {
                fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            }.exceptionOrNull()
            assertTrue(pendingFailure is IOException)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
        }

        fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, any(), any(), any(), any()) } coAnswers {
                arg<() -> Unit>(3).invoke()
                entered.complete(Unit)
                release.await()
                fixture.removalPending.value = setOf(instance.id)
                LocalRuntimeRemoval.RETRY_REQUIRED
            }
            val removing = async(Dispatchers.IO) {
                runCatching { fixture.facade.removeInstanceFromUser(profile, fixture.authority.accessSnapshot()) }
            }
            try {
                awaitIo { entered.await() }
                assertTrue(fixture.facade.state(profile).busy)
                val busyFailure = runCatching {
                    fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                }.exceptionOrNull()
                assertTrue(busyFailure is IOException)
                assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
                verify(exactly = 0) { fixture.sources.capture(profile, workspace) }
            } finally {
                release.complete(Unit)
            }
            assertTrue(awaitIo { removing.await() }.exceptionOrNull() is IOException)
            assertTrue(fixture.facade.state(profile).removalPending)
        }
    }

    private class TaskProcess : Process() {
        private val bytes = LinkedBlockingQueue<Int>()
        private val alive = AtomicBoolean(true)
        private val stdout = object : InputStream() {
            override fun read(): Int = bytes.take()
            override fun close() { bytes.offer(-1) }
        }
        private val stdin = ByteArrayOutputStream()
        fun frame(type: ChrootFrameType, body: ByteArray) {
            ByteArrayOutputStream().also { ChrootWireProtocol.write(it, type, body) }.toByteArray()
                .forEach { bytes.offer(it.toInt() and 255) }
        }
        fun finish() { alive.set(false); stdout.close() }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = stdin
        override fun isAlive(): Boolean = alive.get()
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int = throw AssertionError("Wrapper status is not a guest task exit")
        override fun destroy() = finish()
    }

    private val homeIdentity = ChrootFileIdentity(instance.device, instance.inode)

    private suspend fun TestScope.mobileBuildFixture(
        configurator: MobileBuildConfigurator,
        profile: ContainerProfile = this@ChrootRuntimeFacadeTest.profile,
        controlFactory: (ChrootLaunch) -> ChrootControlTransport = { error("No task should start") }
    ): Fixture {
        val mount = ChrootMount(ChrootMountKind.DIRECTORY, false,
            "/data/user/0/com.ajiu/files/chroot-home/${instance.id}", "/root", homeIdentity)
        coEvery { configurator.withChrootLaunch<ChrootLaunchHandle>(any()) } coAnswers {
            arg<suspend () -> ChrootLaunchHandle>(0)()
        }
        return fixture(profile, mobileBuild = configurator, controlFactory = controlFactory, startupMessage = {
            when (it) {
                com.aicode.R.string.mobile_build_init_conflict -> "Mobile build conflict"
                com.aicode.R.string.mobile_build_chroot_sync_failed -> "Sync failed"
                else -> "CHROOT startup failed"
            }
        }).also { fixture ->
            every { fixture.sources.capture(profile, workspace) } returns ChrootAppSources(profile, workspace,
                mount.source, ChrootAppIdentity(10445, 10445, listOf(3003)), listOf(mount), "nameserver 223.5.5.5\n")
        }
    }

    @Test fun conflictingMobileBuildInitScriptStopsTheChrootTaskBeforeNativeLaunch() = runTest {
        val configurator = mockk<MobileBuildConfigurator>()
        every { configurator.prepareMountedHome(profile, homeIdentity) } throws MobileBuildInitScriptConflict()
        mobileBuildFixture(configurator).use { fixture ->
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            val failure = awaitIo {
                runCatching { fixture.facade.startStdio(capture, "/bin/true", emptyList()) }.exceptionOrNull()
            }
            assertTrue(failure is ChrootMobileBuildSyncException)
            assertEquals("Mobile build conflict", failure?.message)
            assertTrue(failure?.cause is MobileBuildInitScriptConflict)
            assertNull((failure as ChrootMobileBuildSyncException).recovery)
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
            verify(exactly = 1) { configurator.prepareMountedHome(profile, homeIdentity) }
        }
    }

    @Test fun damagedPropertiesAllowOnlyOneFixedRecoveryPtyForTheFailedInteractiveBinding() = runTest {
        val profile = this@ChrootRuntimeFacadeTest.profile.copy(env = mapOf("ENV" to "/root/auto.sh", "BASH_ENV" to "/root/auto.sh"))
        val configurator = mockk<MobileBuildConfigurator>()
        every { configurator.prepareMountedHome(profile, homeIdentity) } throws IOException("Invalid mobile build property block")
        val process = TaskProcess()
        val launch = AtomicReference<ChrootLaunch>()
        mobileBuildFixture(configurator, profile) { spec ->
            launch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray) = true
                override fun close() = Unit
            }
        }.use { fixture ->
            val facade = fixture.facade
            val terminal = RuntimeOwner(RuntimeOwnerKind.TERMINAL, "term-1")
            suspend fun capture() = facade.capture(profile, 7, workspace, terminal, "source-1") {}
            val current = capture()
            val interactive = ChrootEnvironmentTool.interactiveCommand("/bin/sh")
            suspend fun rejected(block: suspend () -> LocalRuntimeProcess): ChrootMobileBuildSyncException {
                val failure = awaitIo { runCatching { block() }.exceptionOrNull() }
                assertTrue(failure is ChrootMobileBuildSyncException)
                assertEquals("Sync failed", failure?.message)
                return failure as ChrootMobileBuildSyncException
            }
            val agent = facade.capture(profile, 7, workspace, owner, "source-1") {}
            assertNull(rejected { facade.startPty(agent, interactive) }.recovery)
            assertNull(rejected { facade.startPty(current, listOf("/bin/sh", "-c", "true")) }.recovery)
            assertNull(rejected { facade.startFileWorker(current) }.recovery)
            val old = checkNotNull(rejected { facade.startPty(current, interactive) }.recovery)
            val recovery = checkNotNull(rejected { facade.startPty(current, interactive) }.recovery)
            val different = facade.capture(profile, 7, workspace, terminal, "source-2") {}
            assertTrue(runCatching { facade.startMobileBuildRecoveryPty(current, old, 80, 24) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { facade.startMobileBuildRecoveryPty(different, recovery, 80, 24) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { facade.startMobileBuildRecoveryPty(agent, recovery, 80, 24) }.exceptionOrNull() is IllegalArgumentException)
            verify(exactly = 0) { fixture.factory.captureHelper() }
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, launch.get().token())
                process
            }
            try {
                val task = facade.startMobileBuildRecoveryPty(capture(), recovery, 80, 24)
                task.retainForTerminal(current::checkCurrent)
                assertEquals(ChrootIoMode.PTY, launch.get().ioMode)
                assertEquals(60_000, launch.get().leaseMs)
                assertEquals(listOf("/bin/sh", "-i"), launch.get().argv)
                assertEquals("/root", launch.get().cwd)
                assertEquals("/root/auto.sh", current.profile?.env?.get("ENV"))
                assertTrue("HOME=/root" in launch.get().environment)
                assertFalse(launch.get().environment.any { it.startsWith("ENV=") || it.startsWith("BASH_ENV=") })
                assertEquals(terminal.identity, launch.get().ownerIdentity)
                verify(exactly = 5) { configurator.prepareMountedHome(profile, homeIdentity) }
                assertTrue(runCatching { facade.startMobileBuildRecoveryPty(current, recovery, 80, 24) }.exceptionOrNull() is IOException)
                assertNull(rejected { facade.startStdio(current, "/bin/true", emptyList()) }.recovery)
                process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).array())
                process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                process.finish()
                assertEquals(LocalRuntimeCleanup.VERIFIED, awaitIo { task.awaitCleanup() })
                val stale = checkNotNull(rejected { facade.startPty(current, interactive) }.recovery)
                facade.revokeOwner(terminal)
                assertTrue(runCatching { facade.startMobileBuildRecoveryPty(current, stale, 80, 24) }.exceptionOrNull() is CancellationException)
                assertTrue(runCatching { facade.startMobileBuildRecoveryPty(capture(), stale, 80, 24) }.exceptionOrNull() is IOException)
                verify(exactly = 1) { fixture.factory.start(any()) }
            } finally { process.finish() }
        }
    }

    @Test fun failureAfterVerifiedGradleAccessRepairStillBlocksTheOriginalTask() = runTest {
        for (error in listOf(MobileBuildInitScriptConflict(), IOException("invalid block"))) {
            val configurator = mockk<MobileBuildConfigurator>()
            every { configurator.prepareMountedHome(profile, homeIdentity) } throws
                ChrootGradleAccessRequired(instance, IOException("permissions")) andThenThrows error
            val process = TaskProcess()
            val launch = AtomicReference<ChrootLaunch>()
            mobileBuildFixture(configurator) { spec ->
                launch.set(spec)
                object : ChrootControlTransport {
                    override suspend fun awaitHelper() = Unit
                    override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                        if (type == ChrootFrameType.GO) {
                            process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).array())
                            process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                            process.finish()
                        }
                        return true
                    }
                    override fun close() = Unit
                }
            }.use { fixture ->
                every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
                every { fixture.factory.start(any()) } answers {
                    process.frame(ChrootFrameType.READY, launch.get().token())
                    process
                }
                try {
                    val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                    val failure = awaitIo {
                        runCatching { fixture.facade.startStdio(capture, "/bin/true", emptyList()) }.exceptionOrNull()
                    }
                    assertTrue(failure is ChrootMobileBuildSyncException)
                    assertSame(error, failure?.cause)
                    assertEquals(if (error is MobileBuildInitScriptConflict) "Mobile build conflict" else "Sync failed", failure?.message)
                    assertEquals(chrootGradleAccessCommand(instance, 10445, homeIdentity), launch.get().argv)
                    assertEquals(5_000, launch.get().commandTimeoutMs)
                    verify(exactly = 2) { configurator.prepareMountedHome(profile, homeIdentity) }
                    verify(exactly = 1) { fixture.factory.start(any()) }
                } finally { process.finish() }
            }
        }
    }

    @Test fun defaultAllowChrootCaptureRemainsLaunchableAfterItsIssuanceTicketIsReleased() = runTest {
        val process = TaskProcess()
        val launch = AtomicReference<ChrootLaunch>()
        val went = AtomicBoolean()
        fixture(controlFactory = { spec ->
            launch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                    if (type == ChrootFrameType.GO && went.compareAndSet(false, true)) {
                        process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(0).array())
                        process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                        process.finish()
                    }
                    return true
                }
                override fun close() = Unit
            }
        }).use { fixture ->
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, launch.get().token())
                process
            }
            try {
                val captured = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                val repeated = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                assertSame(captured.binding, repeated.binding)
                val task = awaitIo { fixture.facade.startStdio(captured, "/bin/true", emptyList()) }
                assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeTaskResult.Exited(0, null),
                    awaitIo { task.awaitTaskExit() })
                assertEquals(LocalRuntimeCleanup.VERIFIED, awaitIo { task.awaitCleanup() })
                captured.checkCurrent()
                assertTrue(went.get())
                assertEquals(owner.identity, launch.get().ownerIdentity)
                assertEquals(10445, launch.get().appIdentity.uid)
                verify(exactly = 1) { fixture.factory.start(any()) }
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            } finally { process.finish() }
        }
    }

    @Test fun unboundedExecPreservesLargeUtf8LongLineMiddleCrLfNoLfAndNonzeroExit() = runTest {
        val expected = "首\r\n" + "字😀".repeat(24_000) + "中段原样\r\n" + "尾".repeat(30_000)
        val process = TaskProcess()
        val launch = AtomicReference<ChrootLaunch>()
        val went = AtomicBoolean()
        fixture(controlFactory = { spec ->
            launch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                    if (type == ChrootFrameType.GO && went.compareAndSet(false, true)) {
                        expected.toByteArray(Charsets.UTF_8).asList().chunked(4093).forEach {
                            process.frame(ChrootFrameType.STDOUT, it.toByteArray())
                        }
                        process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(7).array())
                        process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                        process.finish()
                    }
                    return true
                }
                override fun close() = Unit
            }
        }).use { fixture ->
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, launch.get().token())
                process
            }
            try {
                val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                val result = awaitIo { fixture.facade.exec(capture, "fixture-output", null, 10_000, unbounded = true) }
                assertEquals(ChrootIoMode.STDIO, launch.get().ioMode)
                assertEquals(15_000, launch.get().leaseMs)
                assertEquals(10_000, launch.get().commandTimeoutMs)
                assertEquals(expected, result.output)
                assertEquals(7, result.exitCode)
                assertFalse(result.outputTruncated)
                verify(exactly = 1) { fixture.factory.start(any()) }
            } finally { process.finish() }
        }
    }

    @Test fun callerCancellationStillStopsStdioAndFileWorkerWithoutTerminalHandoff() = runTest {
        for (kind in listOf("stdio", "worker", "reviewed")) {
            val process = TaskProcess()
            val launch = AtomicReference<ChrootLaunch>()
            val stopped = CompletableDeferred<Unit>()
            fixture(controlFactory = { spec ->
                launch.set(spec)
                object : ChrootControlTransport {
                    override suspend fun awaitHelper() = Unit
                    override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                        if (type == ChrootFrameType.STOP) stopped.complete(Unit)
                        return true
                    }
                    override fun close() = Unit
                }
            }).use { fixture ->
                every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
                every { fixture.factory.start(any()) } answers {
                    process.frame(ChrootFrameType.READY, launch.get().token())
                    process
                }
                val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                val returned = CompletableDeferred<LocalRuntimeProcess>()
                val caller = async {
                    val task = when (kind) {
                        "worker" -> fixture.facade.startFileWorker(capture)
                        "reviewed" -> fixture.facade.startReviewedStdio(capture,
                            ChrootReviewedFile("/system/etc/hosts", ChrootFileIdentity(5, 20), ChrootFileIdentity(5, 21), readOnly = true),
                            "/bin/sh", emptyList())
                        else -> fixture.facade.startStdio(capture, "/bin/sh", emptyList())
                    }
                    returned.complete(task)
                    awaitCancellation()
                }
                try {
                    val task = awaitIo { returned.await() }
                    assertEquals(ChrootIoMode.STDIO, launch.get().ioMode)
                    assertEquals(15_000, launch.get().leaseMs)
                    assertEquals(0, launch.get().commandTimeoutMs)
                    assertEquals(kind == "reviewed", launch.get().reviewedFileView)
                    assertFalse(stopped.isCompleted)
                    assertTrue(runCatching { task.retainForTerminal(capture::checkCurrent) }.exceptionOrNull() is IllegalStateException)
                    caller.cancel()
                    awaitIo { stopped.await() }
                    assertNull(task.taskState.value)
                    assertNull(task.cleanupState.value)
                    process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(15).array())
                    process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                    process.finish()
                    assertEquals(LocalRuntimeCleanup.VERIFIED, awaitIo { task.awaitCleanup() })
                    capture.checkCurrent()
                } finally {
                    caller.cancel()
                    process.finish()
                }
            }
        }
    }

    @Test fun promptCancellationAtStartReturnStopsAndAwaitsCleanupBeforeCompletingTheCaller() = runTest {
        val process = TaskProcess()
        val launch = AtomicReference<ChrootLaunch>()
        val readyToReturn = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val stopped = CompletableDeferred<Unit>()
        val startOwner = AtomicReference<Job>()
        val execution = AtomicReference<WorkspaceExecutionContext>()
        fixture(controlFactory = { spec ->
            launch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                    if (type == ChrootFrameType.GO) readyToReturn.set(true)
                    if (type == ChrootFrameType.STOP) stopped.complete(Unit)
                    return true
                }
                override fun close() = Unit
            }
        }).use { fixture ->
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, launch.get().token())
                process
            }
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {
                if (readyToReturn.get() && WorkspaceExecutionContext.current() === execution.get() && cancelled.compareAndSet(false, true)) {
                    startOwner.get().cancel()
                }
            }
            execution.set(WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "fixture", mockk(), null, null,
                runtimeOwner = owner, localRuntimeCapture = capture) {})
            val caller = async(requireNotNull(execution.get())) {
                startOwner.set(requireNotNull(currentCoroutineContext()[Job]))
                fixture.facade.startStdio(capture, "/bin/sh", emptyList())
            }
            try {
                awaitIo { stopped.await() }
                assertTrue(cancelled.get())
                assertFalse(caller.isCompleted)
                process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(15).array())
                process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                process.finish()
                assertTrue(runCatching { caller.await() }.exceptionOrNull() is CancellationException)
                assertEquals(0, fixture.manager.instanceState(instance.id).activeLaunches)
                assertEquals(ChrootRecoveryPhase.CLOSED, fixture.recovery.snapshot().single().phase)
            } finally {
                caller.cancel()
                process.finish()
            }
        }
    }

    @Test fun terminalHandoffKeepsPtyAfterCallerCancellationButOwnerRevocationStillStopsIt() = runTest {
        val process = TaskProcess()
        val launch = AtomicReference<ChrootLaunch>()
        val stopped = CompletableDeferred<Unit>()
        fixture(controlFactory = { spec ->
            launch.set(spec)
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray): Boolean {
                    if (type == ChrootFrameType.STOP) stopped.complete(Unit)
                    return true
                }
                override fun close() = Unit
            }
        }).use { fixture ->
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.READY, launch.get().token())
                process
            }
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            val returned = CompletableDeferred<LocalRuntimeProcess>()
            val caller = async {
                val task = fixture.facade.startPty(capture, listOf("/bin/sh", "-i"))
                task.retainForTerminal(capture::checkCurrent)
                returned.complete(task)
                awaitCancellation()
            }
            try {
                val task = awaitIo { returned.await() }
                assertEquals(ChrootIoMode.PTY, launch.get().ioMode)
                assertEquals(0, launch.get().commandTimeoutMs)
                assertEquals(60_000, launch.get().leaseMs)
                caller.cancel()
                caller.join()
                assertFalse(stopped.isCompleted)
                assertTrue(task.isAlive)
                assertTrue(task.signal(2))
                fixture.facade.revokeOwner(owner)
                awaitIo { stopped.await() }
                assertNull(task.cleanupState.value)
                process.frame(ChrootFrameType.EXIT, ByteBuffer.allocate(8).putInt(0).putInt(15).array())
                process.frame(ChrootFrameType.CLEANUP, byteArrayOf(0))
                process.finish()
                assertEquals(LocalRuntimeCleanup.VERIFIED, awaitIo { task.awaitCleanup() })
                assertTrue(runCatching { capture.checkCurrent() }.exceptionOrNull() is CancellationException)
            } finally {
                caller.cancel()
                process.finish()
            }
        }
    }

    @Test fun defaultAllowChrootLegacyNativeFailureIsLocalizedOnlyAfterTheControlledLaunch() = runTest {
        val process = TaskProcess()
        fixture(controlFactory = {
            object : ChrootControlTransport {
                override suspend fun awaitHelper() = Unit
                override fun trySend(type: ChrootFrameType, body: ByteArray) = true
                override fun close() = Unit
            }
        }, startupMessage = { resource ->
            if (resource == com.aicode.R.string.container_chroot_legacy_instance) {
                "This instance uses the legacy read-only format"
            } else "CHROOT runtime could not start the requested task"
        }).use { fixture ->
            every { fixture.factory.captureHelper() } returns ChrootHelperIdentity("/trusted/helper", 1, 2, 3, "a".repeat(64))
            every { fixture.factory.start(any()) } answers {
                process.frame(ChrootFrameType.ERROR,
                    "code=prepare_failed;stage=legacy_readonly_instance;errno=95".toByteArray())
                process.finish()
                process
            }
            try {
                val captured = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
                verify(exactly = 0) { fixture.factory.start(any()) }
                val failure = awaitIo { runCatching { fixture.facade.startStdio(captured, "/bin/true", emptyList()) }.exceptionOrNull() }
                assertTrue(failure is IOException)
                assertTrue(failure?.message.orEmpty().contains("legacy read-only format"))
                assertFalse(fixture.manager.instanceState(instance.id).blocked)
                assertFalse(fixture.facade.state(profile).recoveryRequired)
                coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
            } finally { process.finish() }
        }
    }

    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        withTimeout(5_000) { block() }
    }

    @Test fun defaultAllowChrootColdSessionUsesNeutralPolicyEnsureAndSingleflightsTheSameDigest() = runTest {
        fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                entered.complete(Unit)
                release.await()
                ChrootRuntimeSession("cold-policy-session", firstArg()).also { fixture.session.value = it }
            }
            val calls = List(12) {
                async(Dispatchers.IO) { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }
            }
            try {
                awaitIo { entered.await() }
                assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
                release.complete(Unit)
                val captures = awaitIo { calls.awaitAll() }
                captures.forEach { capture ->
                    capture.checkCurrent()
                    assertEquals(owner, capture.owner)
                    assertEquals(captures.first().digest, capture.digest)
                    assertSame(captures.first().binding, capture.binding)
                }
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
                assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
                coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
                coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
                verify(exactly = 0) { fixture.factory.start(any()) }
            } finally { release.complete(Unit) }
        }
    }

    @Test fun defaultAllowChrootEveryRevocationDuringEnsurePreventsLateBindingPublication() = runTest {
        for (revocation in listOf("owner", "stop", "configuration", "session", "root", "source")) {
            fixture().use { fixture ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val sourceCurrent = AtomicBoolean(true)
                coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                    entered.complete(Unit)
                    release.await()
                    ChrootRuntimeSession("late-policy-session", firstArg()).also { fixture.session.value = it }
                }
                val call = async(Dispatchers.IO) {
                    runCatching {
                        fixture.facade.capture(profile, 7, workspace, owner, "source-1") {
                            if (!sourceCurrent.get()) throw CancellationException("source changed")
                        }
                    }
                }
                try {
                    awaitIo { entered.await() }
                    when (revocation) {
                        "owner" -> fixture.facade.revokeOwner(owner)
                        "stop" -> assertEquals(LocalRuntimeCleanup.VERIFIED, fixture.facade.stopInstance(instance))
                        "configuration" -> fixture.revokeConfiguration() // Selection changes need not increment configuration revision.
                        "session" -> fixture.revokeSession()
                        "root" -> { fixture.authority.setEnabled(false); fixture.authority.setEnabled(true) }
                        "source" -> sourceCurrent.set(false)
                    }
                    release.complete(Unit)
                    val failure = awaitIo { call.await() }.exceptionOrNull()
                    assertTrue("$revocation must reject the waiting capture", failure is CancellationException || failure is IOException)
                    assertFalse(failure is LocalRuntimeAuthorizationRequired)
                    assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
                    assertEquals(0, fixture.facade.state(profile).authorizedOwners)
                    assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
                    coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
                    coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
                    verify(exactly = 0) { fixture.factory.captureHelper() }
                    verify(exactly = 0) { fixture.factory.start(any()) }
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test fun defaultAllowChrootAnOldEnsureCannotRemoveOrReplaceTheNextIssuanceFlight() = runTest {
        fixture().use { fixture ->
            val oldEntered = CompletableDeferred<Unit>()
            val oldRelease = CompletableDeferred<Unit>()
            val nextEntered = CompletableDeferred<Unit>()
            val nextRelease = CompletableDeferred<Unit>()
            val ensures = AtomicInteger()
            coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                if (ensures.incrementAndGet() == 1) { oldEntered.complete(Unit); oldRelease.await() }
                else { nextEntered.complete(Unit); nextRelease.await() }
                fixture.session.value ?: ChrootRuntimeSession("replacement-policy", firstArg()).also { fixture.session.value = it }
            }
            val old = async(Dispatchers.IO) {
                runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }
            }
            try {
                awaitIo { oldEntered.await() }
                fixture.facade.revokeOwner(owner)
                val next = async(Dispatchers.IO) { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }
                awaitIo { nextEntered.await() }
                oldRelease.complete(Unit)
                assertTrue(awaitIo { old.await() }.exceptionOrNull() is CancellationException)
                assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
                val followerReady = CompletableDeferred<Unit>()
                val followerChecks = AtomicInteger()
                val follower = async(Dispatchers.IO) {
                    fixture.facade.capture(profile, 7, workspace, owner, "source-1") {
                        if (followerChecks.incrementAndGet() == 3) followerReady.complete(Unit)
                    }
                }
                awaitIo { followerReady.await() }
                nextRelease.complete(Unit)
                val captures = awaitIo { listOf(next, follower).awaitAll() }
                captures.forEach { it.checkCurrent() }
                assertSame(captures[0].binding, captures[1].binding)
                assertEquals(2, ensures.get())
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            } finally { oldRelease.complete(Unit); nextRelease.complete(Unit) }
        }
    }

    @Test fun defaultAllowChrootAJoinedCallerStillChecksItsOwnSourceAfterEnsure() = runTest {
        fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val joined = CompletableDeferred<Unit>()
            val current = AtomicBoolean(true)
            val checks = AtomicInteger()
            coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                entered.complete(Unit)
                release.await()
                ChrootRuntimeSession("joined-policy", firstArg()).also { fixture.session.value = it }
            }
            val first = async(Dispatchers.IO) { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }
            try {
                awaitIo { entered.await() }
                val follower = async(Dispatchers.IO) {
                    runCatching {
                        fixture.facade.capture(profile, 7, workspace, owner, "source-1") {
                            if (!current.get()) throw CancellationException("joined source revoked")
                            if (checks.incrementAndGet() == 3) joined.complete(Unit)
                        }
                    }
                }
                awaitIo { joined.await() }
                current.set(false)
                release.complete(Unit)
                awaitIo { first.await() }.checkCurrent()
                assertTrue(awaitIo { follower.await() }.exceptionOrNull() is CancellationException)
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
                coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
            } finally { release.complete(Unit) }
        }
    }

    @Test fun defaultAllowChrootRevokingAnotherOwnerDoesNotCancelAnIndependentIssuance() = runTest {
        fixture().use { fixture ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val other = RuntimeOwner(RuntimeOwnerKind.FILE, "file-owner")
            coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                entered.complete(Unit)
                release.await()
                ChrootRuntimeSession("independent-owner", firstArg()).also { fixture.session.value = it }
            }
            val waiting = async(Dispatchers.IO) { fixture.facade.capture(profile, 7, workspace, other, "file-source") {} }
            try {
                awaitIo { entered.await() }
                fixture.facade.revokeOwner(owner)
                release.complete(Unit)
                val capture = awaitIo { waiting.await() }
                capture.checkCurrent()
                assertEquals(other, capture.owner)
                assertEquals(1, fixture.manager.instanceState(instance.id).authorizedOwners)
            } finally { release.complete(Unit) }
        }
    }

    @Test fun defaultAllowChrootDigestSeparatesFixedRootGuestPolicyFromOldCapturedSemantics() = runTest {
        fixture().use { fixture ->
            val root = fixture.authority.accessSnapshot()
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            fun expected(policy: String?): String {
                val bytes = ByteArrayOutputStream()
                DataOutputStream(bytes).use { output ->
                    fun text(value: String) { val encoded = value.toByteArray(); output.writeInt(encoded.size); output.write(encoded) }
                    if (policy != null) text(policy)
                    text(owner.identity); text(profile.id); output.writeLong(7); text("source-1")
                    text(instance.id); output.writeLong(instance.device); output.writeLong(instance.inode); output.writeLong(instance.installGeneration)
                    text(root.authorityId); output.writeLong(root.generation); output.writeBoolean(root.enabled)
                    text(profile.shellPath.orEmpty()); text(workspace); text(capture.homePath); text("nameserver 223.5.5.5\n")
                    output.writeInt(10445); output.writeInt(10445); output.writeInt(3003); output.writeInt(-1)
                    profile.env.toSortedMap().forEach { (key, value) -> text(key); text(value) }
                    output.writeInt(-1)
                    output.writeInt(-1)
                }
                return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            assertEquals(expected("root-guest-rw-git-auth-v2"), capture.digest)
            assertNotEquals(expected("root-guest-rw-v1"), capture.digest)
            assertNotEquals(expected(null), capture.digest)
        }
    }

    @Test fun proxyChangesAlterTheDigestAndRejectOldCapturesBeforeHelperStart() = runTest {
        fixture().use { fixture ->
            val original = fixture.sources.capture(profile, workspace)
            every { fixture.sources.capture(profile, workspace) } returns original.copy(
                proxyEnvironment = mapOf("HTTP_PROXY" to "http://first.example:3128", "NO_PROXY" to "localhost")
            )
            val first = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            every { fixture.sources.capture(profile, workspace) } returns original.copy(
                proxyEnvironment = mapOf("HTTP_PROXY" to "http://second.example:3128", "NO_PROXY" to "localhost")
            )
            val second = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            assertNotEquals(first.digest, second.digest)
            val failure = runCatching { fixture.facade.startStdio(first, "/bin/true", emptyList()) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            second.checkCurrent()
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun defaultAllowChrootReadOnlyMountIdentityChangesInvalidateTheCapturedLaunchBeforeHelperStart() = runTest {
        fixture().use { fixture ->
            val original = fixture.sources.capture(profile, workspace)
            val dns = ChrootMount(ChrootMountKind.FILE, true, "/private/resolv.conf", "/etc/resolv.conf", ChrootFileIdentity(9, 10))
            val mounts = mutableListOf(dns)
            every { fixture.sources.capture(profile, workspace) } returns original.copy(mounts = mounts)
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            mounts[0] = dns.copy(readOnly = false)
            val failure = runCatching { fixture.facade.startStdio(capture, "/bin/true", emptyList()) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun defaultAllowChrootMissingRealSuAndUnhealthyInstallerNeverBecomeAuthorizationRequests() = runTest {
        fixture().use { fixture ->
            coEvery { fixture.runtimeFactory.ensureSession(any()) } throws ChrootRuntimeUnavailable("Existing device root is unavailable")
            val failure = runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }.exceptionOrNull()
            assertTrue(failure is ChrootRuntimeUnavailable)
            assertFalse(failure is LocalRuntimeAuthorizationRequired)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
        fixture().use { fixture ->
            every { fixture.installer.isHealthy } returns MutableStateFlow(false)
            assertTrue(runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }.exceptionOrNull() is IOException)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun unpublishedRootInstallationBlocksFreshProfileStateAndCreateBeforeUserRootStart() = runTest {
        val fresh = profile.copy(chrootInstance = null)
        fixture(fresh).use { fixture ->
            val initial = fixture.facade.state(fresh)
            assertFalse(initial.installed)
            assertFalse(initial.recoveryRequired)
            assertFalse(initial.busy)
            assertEquals(0, initial.activeLaunches)
            fixture.unpublishedInstalls.value = setOf(instance.id)
            val state = fixture.facade.state(fresh)
            assertTrue(state.recoveryRequired)
            assertFalse(state.installed)
            assertTrue(runCatching { fixture.facade.createInstanceFromUser(fresh, fixture.authority.accessSnapshot()) }.isFailure)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            coVerify(exactly = 0) { fixture.installer.installFromUser(any(), any(), any(), any()) }
        }
    }

    @Test fun policyBindingsAreMemoryOnlyAndNeverPublishOwnerConfirmationRequests() = runTest {
        fixture().use { fixture ->
            repeat(70) { index ->
                fixture.facade.capture(profile, 7, workspace,
                    RuntimeOwner(RuntimeOwnerKind.AGENT, "session-$index"), "workspace-generation-1") {}.checkCurrent()
            }
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertEquals(70, fixture.manager.instanceState(instance.id).authorizedOwners)
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
            coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
        }
        fixture().use { restarted ->
            assertEquals(0, restarted.manager.instanceState(instance.id).authorizedOwners)
            assertTrue(restarted.facade.pendingAuthorizations.value.isEmpty())
        }
    }

    @Test fun bindingsRemainExactOwnerAndSourceWithoutBorrowingAnotherGeneration() = runTest {
        fixture().use { fixture ->
            val captured = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            captured.checkCurrent()
            val repeated = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            assertEquals(captured.digest, repeated.digest)
            assertSame(captured.binding, repeated.binding)
            val nextSource = fixture.facade.capture(profile, 7, workspace, owner, "source-2") {}
            val otherKind = fixture.facade.capture(profile, 7, workspace,
                RuntimeOwner(RuntimeOwnerKind.PLUGIN, owner.scopeId), "source-1") {}
            nextSource.checkCurrent()
            otherKind.checkCurrent()
            assertNotEquals(captured.digest, nextSource.digest)
            assertNotEquals(captured.digest, otherKind.digest)
            assertFalse(captured.binding === nextSource.binding)
            assertFalse(captured.binding === otherKind.binding)
            assertEquals(2, fixture.facade.state(profile).authorizedOwners)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            verify(exactly = 0) { fixture.factory.captureHelper() }
        }
    }

    @Test fun staleSourcesCannotBindAndRevokedCaptureFailsSynchronously() = runTest {
        fixture().use { fixture ->
            val current = AtomicBoolean(false)
            val check = { if (!current.get()) throw CancellationException("source changed") }
            assertTrue(runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1", check) }
                .exceptionOrNull() is CancellationException)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
            current.set(true)
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1", check)
            capture.checkCurrent()
            fixture.facade.revokeOwner(owner)
            assertTrue(runCatching { capture.checkCurrent() }.exceptionOrNull() is CancellationException)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(0, fixture.facade.state(profile).authorizedOwners)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
        }
    }

    @Test fun brokerReconnectionInTheSameRootGenerationCannotReviveAnOldLease() = runTest {
        fixture().use { fixture ->
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            val original = fixture.session.value!!
            fixture.revokeSession()
            assertTrue(runCatching { capture.checkCurrent() }.exceptionOrNull() is CancellationException)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            fixture.session.value = ChrootRuntimeSession("replacement-session", original.rootState)
            assertTrue(runCatching { capture.checkCurrent() }.isFailure)
            val replacement = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            replacement.checkCurrent()
            assertFalse(capture.binding === replacement.binding)
            assertTrue(runCatching { capture.checkCurrent() }.isFailure)
            coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
        }
    }

    @Test fun fileBackendCreationAndCacheIdentityNeverStartAWorker() = runTest {
        fixture().use { fixture ->
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            val access = fixture.facade.fileAccess(capture)
            assertEquals(capture.digest, access.cacheIdentity())
            verify(exactly = 0) { fixture.factory.captureHelper() }
            verify(exactly = 0) { fixture.factory.start(any()) }
            fixture.facade.revokeOwner(owner)
            assertTrue(runCatching { access.cacheIdentity() }.exceptionOrNull() is CancellationException)
        }
    }

    @Test fun legacyOrForgedAuthorizationTokensCannotMintBindingsAndMountedIdentityIsRechecked() = runTest {
        fixture().use { fixture ->
            val forged = LocalRuntimeAuthorization(RuntimeOwner(RuntimeOwnerKind.PLUGIN, "other"), profile.id,
                7, instance, fixture.authority.accessSnapshot(), workspace, "/private/home", "forged-digest",
                emptyList(), "source-1", Any())
            assertTrue(runCatching { fixture.facade.prepareAuthorization(forged) }.isFailure)
            assertTrue(runCatching { fixture.facade.authorizeFromUser(forged) }.isFailure)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureSession(any()) }
            coEvery { fixture.runtimeFactory.ensureSession(any()) } coAnswers {
                every { fixture.sources.capture(profile, workspace) } returns ChrootAppSources(profile, workspace,
                    "/data/user/0/com.ajiu/files/chroot-home/${instance.id}", ChrootAppIdentity(10445, 10445, listOf(3003)),
                    listOf(ChrootMount(ChrootMountKind.DIRECTORY, false, workspace, "/root/workspace",
                        ChrootFileIdentity(99, 101))), "nameserver 223.5.5.5\n")
                ChrootRuntimeSession("changed-sources", firstArg()).also { fixture.session.value = it }
            }
            assertTrue(runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }
                .exceptionOrNull() is CancellationException)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
        }
    }

    @Test fun instanceCreationPassesTheConfirmedSessionAndPublishesOnceInsideTheInstallerTransaction() = runTest {
        val fresh = profile.copy(chrootInstance = null)
        fixture(fresh).use { fixture ->
            val root = fixture.authority.accessSnapshot()
            val confirmed = ChrootRuntimeSession("confirmed-create", root)
            fixture.session.value = confirmed
            coEvery { fixture.installer.installFromUser(fresh, root, any(), any()) } coAnswers {
                assertSame(confirmed, thirdArg<ChrootRuntimeSession?>())
                arg<suspend (ChrootInstance) -> Unit>(3).invoke(instance)
                instance
            }
            assertEquals(instance, fixture.facade.createInstanceFromUser(fresh, root))
            coVerify(exactly = 1) {
                fixture.installer.installFromUser(fresh, root, match { it === confirmed }, any())
            }
            coVerify(exactly = 1) { fixture.settings.publishChrootInstance(fixture.snapshot, fresh, instance, any()) }
        }
    }

    @Test fun instanceRemovalUsesRecoveryPathWithoutVerifiedHistoricalCleanup() = runTest {
        fixture().use { fixture ->
            fixture.recordUnknown()
            val recorded = fixture.recovery.snapshot()
            val root = fixture.authority.accessSnapshot()
            val confirmed = ChrootRuntimeSession("confirmed-remove", root)
            fixture.session.value = confirmed
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                assertSame(confirmed, thirdArg<ChrootRuntimeSession>())
                arg<() -> Unit>(3).invoke()
                arg<suspend () -> Unit>(4).invoke()
                LocalRuntimeRemoval.REMOVED
            }

            fixture.facade.removeInstanceFromUser(profile, root)

            assertEquals(recorded, fixture.recovery.snapshot())
            assertTrue(fixture.storedProfiles.value.isEmpty())
            coVerify(exactly = 1) {
                fixture.installer.recoverAndRemoveFromUser(instance, root, match { it === confirmed }, any(), any())
            }
            coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
            coVerify(exactly = 1) { fixture.settings.publishChrootInstance(fixture.snapshot, profile, null, any()) }
        }
    }

    private fun interruptedJournal(): File {
        val file = File(temporary.newFolder(), "runtime.bin")
        val committed = ChrootLegacyRecoveryJournal(file)
        committed.recordIntent(instance.id, "89abcdef0123456789abcdef", ChrootFileIdentity(instance.device, instance.inode),
            owner.identity, 7)
        committed.recordCleanup("89abcdef0123456789abcdef", ChrootCleanupResult.UNKNOWN)
        File(file.path + ".pending").writeBytes(file.readBytes().copyOf(17))
        return file
    }

    private fun Fixture.recordUnknown() {
        recovery.recordIntent(instance.id, "89abcdef0123456789abcdef", ChrootFileIdentity(instance.device, instance.inode),
            owner.identity, authority.accessState.value.generation)
        recovery.recordCleanup("89abcdef0123456789abcdef", ChrootCleanupResult.UNKNOWN)
    }

    @Test fun unknownRecoveryRemovalKeepsTheProfileUntilTheInstallerPublishesVerifiedRemoval() = runTest {
        fixture().use { fixture ->
            fixture.recordUnknown()
            val recorded = fixture.recovery.snapshot()
            val root = fixture.authority.accessSnapshot()
            val confirmed = ChrootRuntimeSession("confirmed-recovery", root)
            fixture.session.value = confirmed
            var result = LocalRuntimeRemoval.RETRY_REQUIRED
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                arg<() -> Unit>(3).invoke()
                assertSame(confirmed, thirdArg<ChrootRuntimeSession>())
                assertEquals(recorded, fixture.recovery.snapshot())
                assertFalse(fixture.facade.state(profile).recoveryRequired)
                assertTrue(fixture.facade.state(profile).busy)
                if (result == LocalRuntimeRemoval.REMOVED) {
                    arg<suspend () -> Unit>(4).invoke()
                    fixture.removalPending.value = emptySet()
                } else {
                    fixture.removalPending.value = setOf(instance.id)
                }
                result
            }

            fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}.checkCurrent()
            assertTrue(runCatching { fixture.facade.removeInstanceFromUser(profile, root) }.exceptionOrNull() is IOException)
            coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
            coVerify(exactly = 1) { fixture.installer.recoverAndRemoveFromUser(instance, root, match { it === confirmed }, any(), any()) }

            assertEquals(LocalRuntimeRemoval.RETRY_REQUIRED, fixture.facade.recoverAndRemoveInstanceFromUser(profile, root))
            assertEquals(listOf(profile), fixture.storedProfiles.value)
            assertTrue(fixture.facade.state(profile).removalPending)
            assertFalse(fixture.facade.state(profile).busy)
            assertEquals(recorded, fixture.recovery.snapshot())
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }

            result = LocalRuntimeRemoval.REMOVED
            assertEquals(LocalRuntimeRemoval.REMOVED, fixture.facade.recoverAndRemoveInstanceFromUser(profile, root))
            assertTrue(fixture.storedProfiles.value.isEmpty())
            assertEquals(fixture.snapshot.configurationRevision + 1, fixture.revision.value)
            assertTrue(runCatching { fixture.settings.checkProfileSnapshot(fixture.snapshot) }.exceptionOrNull() is CancellationException)
            assertFalse(fixture.facade.state(profile).removalPending)
            assertEquals(recorded, fixture.recovery.snapshot())
            assertTrue(fixture.recovery.canStart(instance.id))
            coVerify(exactly = 3) { fixture.installer.recoverAndRemoveFromUser(instance, root, match { it === confirmed }, any(), any()) }
            coVerify(exactly = 1) { fixture.settings.publishChrootInstance(fixture.snapshot, profile, null, any()) }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun journalRepairPreservesUnknownAuditAndRoutesNormalRemovalThroughRetry() = runTest {
        val file = interruptedJournal()
        val before = file.readBytes()
        val pending = File(file.path + ".pending")
        val interrupted = pending.readBytes()
        fixture(recoveryFile = file).use { fixture ->
            val root = fixture.authority.accessSnapshot()
            val recorded = fixture.recovery.snapshot()
            assertFalse(fixture.facade.state(profile).journalHealthy)
            assertTrue(fixture.facade.state(profile).journalRepairAvailable)
            assertTrue(fixture.facade.state(profile).recoveryRequired)
            assertTrue(runCatching { fixture.facade.capture(profile, 7, workspace, owner, "source-1") {} }.exceptionOrNull() is IOException)
            assertArrayEquals(before, file.readBytes())
            assertArrayEquals(interrupted, pending.readBytes())
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }

            fixture.facade.repairJournalFromUser(profile, root)

            assertTrue(fixture.facade.state(profile).journalHealthy)
            assertFalse(fixture.facade.state(profile).journalRepairAvailable)
            assertFalse(fixture.facade.state(profile).recoveryRequired)
            assertFalse(fixture.facade.state(profile).busy)
            assertEquals(recorded, fixture.recovery.snapshot())
            assertFalse(pending.exists())
            assertTrue(fixture.recovery.canStart(instance.id))
            fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}.checkCurrent()
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                arg<() -> Unit>(3).invoke()
                fixture.removalPending.value = setOf(instance.id)
                LocalRuntimeRemoval.RETRY_REQUIRED
            }
            assertTrue(runCatching { fixture.facade.removeInstanceFromUser(profile, root) }.exceptionOrNull() is IOException)
            assertEquals(recorded, fixture.recovery.snapshot())
            assertEquals(listOf(profile), fixture.storedProfiles.value)
            coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
            coVerify(exactly = 1) { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) }
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun recoveryRemovalLogsNormalPhaseOrderAndOnlyPublishesForRemovedResult() = runTest {
        mockkObject(FileLogger)
        try {
            val events = mutableListOf<String>()
            every { FileLogger.i("ChrootInstance", capture(events)) } just Runs
            for (result in LocalRuntimeRemoval.entries) {
                events.clear()
                fixture().use { fixture ->
                    val root = fixture.authority.accessSnapshot()
                    coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                        arg<() -> Unit>(3).invoke()
                        if (result == LocalRuntimeRemoval.REMOVED) arg<suspend () -> Unit>(4).invoke()
                        result
                    }
                    assertEquals(result, fixture.facade.recoverAndRemoveInstanceFromUser(profile, root))
                    val expected = mutableListOf(
                        "action=RECOVER_REMOVE;phase=JOURNAL_CHECK;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=JOURNAL_CHECK;event=END",
                        "action=RECOVER_REMOVE;phase=REVIEW;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=REVIEW;event=END",
                        "action=RECOVER_REMOVE;phase=ROOT_SESSION;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=ROOT_SESSION;event=END",
                        "action=RECOVER_REMOVE;phase=STOP_TASKS;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=STOP_TASKS;event=END",
                        "action=RECOVER_REMOVE;phase=REVIEW;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=REVIEW;event=END",
                        "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=BEGIN"
                    )
                    if (result == LocalRuntimeRemoval.REMOVED) expected += listOf(
                        "action=RECOVER_REMOVE;phase=PUBLISH_INSTANCE;event=BEGIN",
                        "action=RECOVER_REMOVE;phase=PUBLISH_INSTANCE;event=END"
                    )
                    expected += "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=END"
                    assertEquals(expected, events)
                    assertFalse(fixture.facade.state(profile).busy)
                    coVerify(exactly = if (result == LocalRuntimeRemoval.REMOVED) 1 else 0) {
                        fixture.settings.publishChrootInstance(fixture.snapshot, profile, null, any())
                    }
                }
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test fun suspendedNativeRemovalLogsBeginWithoutEndAndCallerCancellationReleasesBusy() = runTest {
        mockkObject(FileLogger)
        try {
            every { FileLogger.i(any(), any()) } just Runs
            fixture().use { fixture ->
                val root = fixture.authority.accessSnapshot()
                val entered = CompletableDeferred<Unit>()
                coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                val removing = async(Dispatchers.IO) { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }
                try {
                    awaitIo { entered.await() }
                    assertTrue(fixture.facade.state(profile).busy)
                    verify(exactly = 1) { FileLogger.i("ChrootInstance", "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=BEGIN") }
                    verify(exactly = 0) { FileLogger.i("ChrootInstance", "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=END") }
                    coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
                } finally {
                    removing.cancelAndJoin()
                }
                assertTrue(runCatching { removing.await() }.exceptionOrNull() is CancellationException)
                assertFalse(fixture.facade.state(profile).busy)
                assertEquals(listOf(profile), fixture.storedProfiles.value)
                verify(exactly = 0) { FileLogger.i("ChrootInstance", "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=END") }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test fun publicationCallbackCannotMarkNativeRemovalCompleteBeforeInstallerReturns() = runTest {
        mockkObject(FileLogger)
        try {
            every { FileLogger.i(any(), any()) } just Runs
            fixture().use { fixture ->
                val root = fixture.authority.accessSnapshot()
                coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                    arg<suspend () -> Unit>(4).invoke()
                    throw IOException("credential=private")
                }
                val failure = runCatching { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }.exceptionOrNull()
                assertTrue(failure is ChrootRemovalException)
                assertEquals("phase=PUBLISH_INSTANCE;reason=CHECK_FAILED", (failure as ChrootRemovalException).diagnostic.summary())
                verify(exactly = 1) { FileLogger.i("ChrootInstance", "action=RECOVER_REMOVE;phase=PUBLISH_INSTANCE;event=END") }
                verify(exactly = 0) { FileLogger.i("ChrootInstance", "action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=END") }
                assertFalse(fixture.facade.state(profile).busy)
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test fun recoveryRemovalDiagnosticsDistinguishRootDispatchAndPublicationWithoutLeakingExceptionText() = runTest {
        mockkObject(FileLogger)
        try {
            val events = mutableListOf<String>()
            every { FileLogger.i("ChrootInstance", capture(events)) } just Runs
            for (failedPhase in listOf(ChrootRemovalPhase.ROOT_SESSION, ChrootRemovalPhase.NATIVE_REMOVE,
                ChrootRemovalPhase.PUBLISH_INSTANCE)) {
                events.clear()
                fixture().use { fixture ->
                    val root = fixture.authority.accessSnapshot()
                    if (failedPhase == ChrootRemovalPhase.ROOT_SESSION) {
                        coEvery { fixture.runtimeFactory.ensureFromUser(any()) } throws IOException("credential=private")
                    } else {
                        coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                            if (failedPhase == ChrootRemovalPhase.NATIVE_REMOVE) throw IOException("credential=private")
                            arg<suspend () -> Unit>(4).invoke()
                            LocalRuntimeRemoval.REMOVED
                        }
                        coEvery { fixture.settings.publishChrootInstance(any(), any(), any(), any()) } throws IOException("credential=private")
                    }
                    val failure = runCatching { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }.exceptionOrNull()
                    assertTrue(failure is ChrootRemovalException)
                    assertEquals("phase=${failedPhase.name};reason=CHECK_FAILED", (failure as ChrootRemovalException).diagnostic.summary())
                    assertFalse(failure.message.orEmpty().contains("private"))
                    assertTrue(events.contains("action=RECOVER_REMOVE;phase=${failedPhase.name};event=BEGIN"))
                    assertFalse(events.contains("action=RECOVER_REMOVE;phase=${failedPhase.name};event=END"))
                    assertFalse(events.contains("action=RECOVER_REMOVE;phase=NATIVE_REMOVE;event=END"))
                    assertTrue(events.all { it.matches(Regex("action=RECOVER_REMOVE;phase=[A-Z_]+;event=(BEGIN|END)")) })
                    assertEquals(listOf(profile), fixture.storedProfiles.value)
                    assertFalse(fixture.facade.state(profile).busy)
                    verify(exactly = 0) { fixture.factory.start(any()) }
                }
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test fun recoveryRemovalInternalTimeoutIsDiagnosticButCallerTimeoutRemainsCancellation() = runTest {
        for (callerTimeout in listOf(false, true)) {
            fixture().use { fixture ->
                val root = fixture.authority.accessSnapshot()
                coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                    if (callerTimeout) awaitCancellation() else withTimeout(20) { awaitCancellation() }
                }
                val failure = runCatching {
                    if (callerTimeout) withTimeout(200) { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }
                    else fixture.facade.recoverAndRemoveInstanceFromUser(profile, root)
                }.exceptionOrNull()
                if (callerTimeout) assertTrue(failure is TimeoutCancellationException)
                else {
                    assertTrue(failure is ChrootRemovalException)
                    assertEquals("phase=NATIVE_REMOVE;reason=TIMEOUT", (failure as ChrootRemovalException).diagnostic.summary())
                }
                assertEquals(listOf(profile), fixture.storedProfiles.value)
                assertFalse(fixture.facade.state(profile).busy)
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun recoveryRemovalPreservesTypedNativeEvidenceAcrossFacade() = runTest {
        fixture().use { fixture ->
            val root = fixture.authority.accessSnapshot()
            val diagnostic = ChrootRemovalDiagnostic.native("recovery_proc_task_references", 13, 5, "cleanup_unknown")
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } throws
                ChrootRemovalException(diagnostic, IOException("credential=private"))
            val failure = runCatching { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }.exceptionOrNull()
            assertTrue(failure is ChrootRemovalException)
            assertSame(diagnostic, (failure as ChrootRemovalException).diagnostic)
            assertEquals(listOf(profile), fixture.storedProfiles.value)
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
        }
    }

    @Test fun recoveryRemovalRepairsInterruptedJournalBeforeDispatchWithoutConvertingUnknownToSuccess() = runTest {
        val file = interruptedJournal()
        fixture(recoveryFile = file).use { fixture ->
            val recorded = fixture.recovery.snapshot()
            val root = fixture.authority.accessSnapshot()
            coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                arg<() -> Unit>(3).invoke()
                assertTrue(fixture.recovery.isHealthy.value)
                assertFalse(fixture.recovery.canRepairInterruptedWrite.value)
                assertEquals(recorded, fixture.recovery.snapshot())
                assertTrue(fixture.recovery.canStart(instance.id))
                assertFalse(File(file.path + ".pending").exists())
                LocalRuntimeRemoval.RETRY_REQUIRED
            }
            assertEquals(LocalRuntimeRemoval.RETRY_REQUIRED, fixture.facade.recoverAndRemoveInstanceFromUser(profile, root))
            coVerify(exactly = 1) { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) }
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            assertEquals(listOf(profile), fixture.storedProfiles.value)
            assertEquals(recorded, fixture.recovery.snapshot())
        }
    }

    @Test fun corruptUnrepairableJournalRejectsRepairAndRecoveryWithoutRootBootstrapOrDeletingEvidence() = runTest {
        val file = File(temporary.newFolder(), "runtime.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val pending = File(file.path + ".pending").apply { writeBytes(byteArrayOf(9)) }
        fixture(recoveryFile = file).use { fixture ->
            val root = fixture.authority.accessSnapshot()
            assertFalse(fixture.facade.state(profile).journalHealthy)
            assertFalse(fixture.facade.state(profile).journalRepairAvailable)
            assertTrue(runCatching { fixture.facade.repairJournalFromUser(profile, root) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { fixture.facade.recoverAndRemoveInstanceFromUser(profile, root) }.exceptionOrNull() is IOException)
            assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
            assertArrayEquals(byteArrayOf(9), pending.readBytes())
            assertFalse(fixture.facade.state(profile).busy)
            assertEquals(listOf(profile), fixture.storedProfiles.value)
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
        }
    }

    @Test fun changedRootConfigurationOrSessionBeforeRepairPreservesBothJournalFiles() = runTest {
        for (change in listOf("root", "configuration", "session")) {
            val file = interruptedJournal()
            val before = file.readBytes()
            val pending = File(file.path + ".pending")
            val interrupted = pending.readBytes()
            fixture(recoveryFile = file).use { fixture ->
                val root = fixture.authority.accessSnapshot()
                coEvery { fixture.runtimeFactory.ensureFromUser(root) } coAnswers {
                    val confirmed = ChrootRuntimeSession("before-repair", root)
                    fixture.session.value = confirmed
                    when (change) {
                        "root" -> fixture.authority.setEnabled(false)
                        "configuration" -> fixture.revision.value++
                        "session" -> fixture.revokeSession()
                    }
                    confirmed
                }
                assertTrue("$change must reject repair", runCatching {
                    fixture.facade.repairJournalFromUser(profile, root)
                }.exceptionOrNull() is CancellationException)
                assertArrayEquals(before, file.readBytes())
                assertArrayEquals(interrupted, pending.readBytes())
                assertFalse(fixture.recovery.isHealthy.value)
                assertFalse(fixture.facade.state(profile).busy)
                assertTrue(fixture.recovery.canRepairInterruptedWrite.value)
                coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun staleRootConfigurationOrSessionRejectsRecoveryBeforeInstallerDispatch() = runTest {
        for (change in listOf("disabled-root", "root-generation", "configuration", "session")) {
            fixture().use { fixture ->
                fixture.recordUnknown()
                val recorded = fixture.recovery.snapshot()
                val root = fixture.authority.accessSnapshot()
                coEvery { fixture.runtimeFactory.ensureFromUser(root) } coAnswers {
                    val confirmed = ChrootRuntimeSession("before-recovery", root)
                    fixture.session.value = confirmed
                    when (change) {
                        "disabled-root" -> fixture.authority.setEnabled(false)
                        "root-generation" -> {
                            fixture.authority.setEnabled(false)
                            fixture.authority.setEnabled(true)
                        }
                        "configuration" -> fixture.revision.value++
                        "session" -> fixture.session.value = ChrootRuntimeSession("replacement", root)
                    }
                    confirmed
                }
                assertTrue("$change must reject recovery", runCatching {
                    fixture.facade.recoverAndRemoveInstanceFromUser(profile, root)
                }.exceptionOrNull() is CancellationException)
                assertEquals(recorded, fixture.recovery.snapshot())
                assertEquals(listOf(profile), fixture.storedProfiles.value)
                assertFalse(fixture.facade.state(profile).busy)
                coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun recoveryGuardRejectsRootConfigurationOrSessionChangedDuringInstallerTransaction() = runTest {
        for (change in listOf("root", "configuration", "session")) {
            fixture().use { fixture ->
                fixture.recordUnknown()
                val root = fixture.authority.accessSnapshot()
                val recorded = fixture.recovery.snapshot()
                coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                    arg<() -> Unit>(3).invoke()
                    when (change) {
                        "root" -> fixture.authority.setEnabled(false)
                        "configuration" -> fixture.revision.value++
                        "session" -> fixture.session.value = ChrootRuntimeSession("replacement", root)
                    }
                    arg<() -> Unit>(3).invoke()
                    arg<suspend () -> Unit>(4).invoke()
                    LocalRuntimeRemoval.REMOVED
                }
                assertTrue("$change must prevent publication", runCatching {
                    fixture.facade.recoverAndRemoveInstanceFromUser(profile, root)
                }.exceptionOrNull() is CancellationException)
                assertEquals(listOf(profile), fixture.storedProfiles.value)
                assertEquals(recorded, fixture.recovery.snapshot())
                assertFalse(fixture.facade.state(profile).busy)
                coVerify(exactly = 1) { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun publicationGuardsRejectRootOrSessionChangedAfterTheRepositoryCallBegins() = runTest {
        for (operation in listOf("create", "remove", "recover")) {
            for (change in listOf("root", "session")) {
                val selected = if (operation == "create") profile.copy(chrootInstance = null) else profile
                fixture(selected).use { fixture ->
                    if (operation == "recover") fixture.recordUnknown()
                    val root = fixture.authority.accessSnapshot()
                    var guardChecks = 0
                    coEvery { fixture.settings.publishChrootInstance(fixture.snapshot, selected, any(), any()) } coAnswers {
                        val guard = arg<() -> Unit>(3)
                        guard()
                        guardChecks++
                        fixture.settings.checkProfileSnapshot(fixture.snapshot)
                        if (change == "root") fixture.authority.setEnabled(false)
                        else fixture.session.value = ChrootRuntimeSession("replacement-during-publication", root)
                        guardChecks++
                        guard()
                        throw AssertionError("Changed authority must not reach persistence")
                    }
                    when (operation) {
                        "create" -> coEvery { fixture.installer.installFromUser(selected, root, any(), any()) } coAnswers {
                            arg<suspend (ChrootInstance) -> Unit>(3).invoke(instance)
                            instance
                        }
                        "remove" -> coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                            arg<() -> Unit>(3).invoke()
                            arg<suspend () -> Unit>(4).invoke()
                            LocalRuntimeRemoval.REMOVED
                        }
                        "recover" -> coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                            arg<() -> Unit>(3).invoke()
                            arg<suspend () -> Unit>(4).invoke()
                            LocalRuntimeRemoval.REMOVED
                        }
                    }
                    val failure = runCatching {
                        when (operation) {
                            "create" -> fixture.facade.createInstanceFromUser(selected, root)
                            "remove" -> fixture.facade.removeInstanceFromUser(selected, root)
                            else -> fixture.facade.recoverAndRemoveInstanceFromUser(selected, root)
                        }
                    }.exceptionOrNull()
                    assertTrue("$operation / $change must reject publication: $failure", failure is CancellationException)
                    assertEquals(2, guardChecks)
                    assertEquals(listOf(selected), fixture.storedProfiles.value)
                    assertEquals(fixture.snapshot.configurationRevision, fixture.revision.value)
                    assertFalse(fixture.facade.state(selected).busy)
                    coVerify(exactly = 1) { fixture.settings.publishChrootInstance(fixture.snapshot, selected, any(), any()) }
                    if (operation == "remove") {
                        coVerify(exactly = 1) { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) }
                        coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
                    }
                }
            }
        }
    }

    @Test fun changedProfileIdentityAndUnavailableRootCannotDispatchRecoveryRemoval() = runTest {
        for (change in listOf("profile", "disabled-root", "root-generation")) {
            fixture().use { fixture ->
                fixture.recordUnknown()
                val expected = fixture.authority.accessSnapshot()
                when (change) {
                    "profile" -> coEvery { fixture.settings.captureProfileSnapshot() } returns ContainerProfileSnapshot(
                        profile.id, profile.id, listOf(profile.copy(chrootInstance = instance.copy(installGeneration = 43))),
                        1, fixture.revision.value, Any())
                    "disabled-root" -> fixture.authority.setEnabled(false)
                    "root-generation" -> {
                        fixture.authority.setEnabled(false)
                        fixture.authority.setEnabled(true)
                    }
                }
                assertTrue(runCatching { fixture.facade.recoverAndRemoveInstanceFromUser(profile, expected) }
                    .exceptionOrNull() is CancellationException)
                assertEquals(listOf(profile), fixture.storedProfiles.value)
                coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun uninstalledHealthyProfileRemovalOnlyDeletesItsConfigurationWithoutStartingRootOrInstaller() = runTest {
        val fresh = profile.copy(chrootInstance = null)
        fixture(fresh).use { fixture ->
            val root = fixture.authority.accessSnapshot()
            coEvery { fixture.settings.removeUninstalledChrootProfile(fixture.snapshot, fresh, any()) } coAnswers {
                assertTrue(fixture.facade.state(fresh).busy)
                thirdArg<() -> Unit>().invoke()
                fixture.storedProfiles.value = emptyList()
            }

            fixture.facade.removeInstanceFromUser(fresh, root)

            assertTrue(fixture.storedProfiles.value.isEmpty())
            assertFalse(fixture.facade.state(fresh).busy)
            assertTrue(fixture.recovery.snapshot().isEmpty())
            coVerify(exactly = 1) { fixture.settings.removeUninstalledChrootProfile(fixture.snapshot, fresh, any()) }
            coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
            coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
            coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { fixture.factory.start(any()) }
        }
    }

    @Test fun uninstalledRemovalRejectsStaleRootSnapshotUnpublishedInstallsAndUnhealthyRecords() = runTest {
        val fresh = profile.copy(chrootInstance = null)
        for (change in listOf("disabled-root", "root-generation", "configuration", "profile", "unpublished", "installer", "journal")) {
            val file = File(temporary.newFolder(), "runtime.bin")
            if (change == "journal") file.writeBytes(byteArrayOf(1, 2, 3))
            fixture(fresh, recoveryFile = file).use { fixture ->
                val expected = fixture.authority.accessSnapshot()
                when (change) {
                    "disabled-root" -> fixture.authority.setEnabled(false)
                    "root-generation" -> {
                        fixture.authority.setEnabled(false)
                        fixture.authority.setEnabled(true)
                    }
                    "configuration" -> fixture.revision.value++
                    "profile" -> coEvery { fixture.settings.captureProfileSnapshot() } returns ContainerProfileSnapshot(
                        fresh.id, fresh.id, listOf(fresh.copy(env = mapOf("CHANGED" to "true"))), 1, fixture.revision.value, Any())
                    "unpublished" -> fixture.unpublishedInstalls.value = setOf(instance.id)
                    "installer" -> every { fixture.installer.isHealthy } returns MutableStateFlow(false)
                }
                val failure = runCatching { fixture.facade.removeInstanceFromUser(fresh, expected) }.exceptionOrNull()
                assertTrue("$change must block configuration removal: $failure", failure is IOException || failure is CancellationException)
                assertEquals(listOf(fresh), fixture.storedProfiles.value)
                assertFalse(fixture.facade.state(fresh).busy)
                coVerify(exactly = 0) { fixture.settings.removeUninstalledChrootProfile(any(), any(), any()) }
                coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
                coVerify(exactly = 0) { fixture.installer.removeFromUser(any(), any(), any(), any()) }
                coVerify(exactly = 0) { fixture.installer.recoverAndRemoveFromUser(any(), any(), any(), any(), any()) }
            }
        }
    }

    @Test fun uninstalledRemovalRechecksRootSnapshotAndUnpublishedInstallsInsideTheRepositoryTransaction() = runTest {
        val fresh = profile.copy(chrootInstance = null)
        for (change in listOf("root", "configuration", "unpublished")) {
            fixture(fresh).use { fixture ->
                val root = fixture.authority.accessSnapshot()
                coEvery { fixture.settings.removeUninstalledChrootProfile(fixture.snapshot, fresh, any()) } coAnswers {
                    when (change) {
                        "root" -> fixture.authority.setEnabled(false)
                        "configuration" -> fixture.revision.value++
                        "unpublished" -> fixture.unpublishedInstalls.value = setOf(instance.id)
                    }
                    thirdArg<() -> Unit>().invoke()
                    fixture.storedProfiles.value = emptyList()
                }
                val failure = runCatching { fixture.facade.removeInstanceFromUser(fresh, root) }.exceptionOrNull()
                assertTrue("$change must block the transaction: $failure", failure is IOException || failure is CancellationException)
                assertEquals(listOf(fresh), fixture.storedProfiles.value)
                assertFalse(fixture.facade.state(fresh).busy)
                coVerify(exactly = 1) { fixture.settings.removeUninstalledChrootProfile(fixture.snapshot, fresh, any()) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun sameRootReconnectionAtTheInstallerBoundaryRetainsTheOriginalSession() = runTest {
        for (remove in listOf(false, true)) {
            val selected = if (remove) profile else profile.copy(chrootInstance = null)
            fixture(selected).use { fixture ->
                val root = fixture.authority.accessSnapshot()
                val confirmed = ChrootRuntimeSession("confirmed-transaction", root)
                fixture.session.value = confirmed
                val checkedSession = AtomicReference<ChrootRuntimeSession?>()
                fun changeConnection(expected: ChrootRuntimeSession?) {
                    checkedSession.set(expected)
                    fixture.revokeSession()
                    fixture.session.value = ChrootRuntimeSession("replacement-session", confirmed.rootState)
                    fixture.runtimeFactory.checkSession(requireNotNull(expected))
                }
                if (remove) {
                    coEvery { fixture.installer.recoverAndRemoveFromUser(instance, root, any(), any(), any()) } coAnswers {
                        changeConnection(thirdArg())
                        LocalRuntimeRemoval.REMOVED
                    }
                } else {
                    coEvery { fixture.installer.installFromUser(selected, root, any(), any()) } coAnswers {
                        changeConnection(thirdArg())
                        arg<suspend (ChrootInstance) -> Unit>(3).invoke(instance)
                        instance
                    }
                }
                val failure = runCatching {
                    if (remove) fixture.facade.removeInstanceFromUser(selected, root)
                    else fixture.facade.createInstanceFromUser(selected, root)
                }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertSame(confirmed, checkedSession.get())
                assertNotEquals(confirmed.id, fixture.session.value!!.id)
                assertEquals(confirmed.rootState, fixture.session.value!!.rootState)
                coVerify(exactly = 1) { fixture.runtimeFactory.ensureFromUser(root) }
                coVerify(exactly = 0) { fixture.settings.publishChrootInstance(any(), any(), any(), any()) }
            }
        }
    }

    @Test fun configurationAndRootRevocationCannotReuseAnOldCapture() = runTest {
        fixture().use { fixture ->
            val capture = fixture.facade.capture(profile, 7, workspace, owner, "source-1") {}
            fixture.revision.value = 8
            fixture.revokeConfiguration()
            assertTrue(runCatching { capture.checkCurrent() }.exceptionOrNull() is CancellationException)
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertEquals(0, fixture.facade.state(profile).authorizedOwners)
            fixture.authority.setEnabled(false)
            assertFalse(fixture.facade.state(profile).rootEnabled)
            assertTrue(fixture.facade.pendingAuthorizations.value.isEmpty())
            assertEquals(0, fixture.manager.instanceState(instance.id).authorizedOwners)
            assertTrue(runCatching { fixture.facade.capture(profile, 8, workspace, owner, "source-1") {} }.isFailure)
            coVerify(exactly = 1) { fixture.runtimeFactory.ensureSession(any()) }
            coVerify(exactly = 0) { fixture.runtimeFactory.ensureFromUser(any()) }
        }
    }
}
