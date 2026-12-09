package com.aicode.feature.agent.domain.container

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LinuxContainerEngineInitializationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val storeOwner = SupervisorJob()
    private val collectors = CopyOnWriteArrayList<Job>()
    private val settings by lazy {
        ContainerSettingsRepository(PreferenceDataStoreFactory.create(scope = CoroutineScope(storeOwner + Dispatchers.IO)) {
            File(temporary.newFolder(), "container.preferences_pb")
        })
    }
    private val context = mockk<Context>()
    private val localRuntime = mockk<LocalRuntimeCommands>()
    private val installer = mockk<ContainerInstaller>(relaxed = true)
    private val osDetector = mockk<ContainerOsDetector>(relaxed = true)
    private val home = PathHomeResolver(ExecutionModeHolder(), mockk())
    private val installed = ConcurrentHashMap.newKeySet<ContainerProfile>()
    private val cachedOs = ConcurrentHashMap<String, String>()
    private val requests = Channel<Installation>(Channel.UNLIMITED)
    private val allRequests = CopyOnWriteArrayList<Installation>()
    private val docsCalls = AtomicInteger()
    private lateinit var engine: LinuxContainerEngine
    private lateinit var files: File
    private var process: (String, ContainerProfile) -> Process = { command, profile ->
        OutputProcess(if (command == "echo \$HOME") "/root\n" else "${profile.id}-os\n")
    }

    private class Installation(
        val profile: ContainerProfile,
        val job: Job,
        val progress: (ContainerInitState) -> Unit
    ) {
        val release = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        var failure: Exception? = null
    }

    @Before fun prepare() = runBlocking {
        files = temporary.newFolder("files")
        every { context.getString(R.string.common_container_not_initialized) } returns "Open the terminal for this container to initialize it"
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } just Runs
        every { FileLogger.v(any(), any()) } just Runs
        every { FileLogger.i(any(), any()) } just Runs
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { FileLogger.e(any(), any(), any()) } just Runs
        val profiles = settings.activeProfileFlow
        mockkObject(settings)
        every { settings.activeProfileFlow } returns profiles.onStart { trackCollector() }
        every { installer.isInstalledFor(any()) } answers { firstArg<ContainerProfile>() in installed }
        every { installer.rootfsDirFor(any()) } answers { File(files, firstArg<ContainerProfile>().id) }
        every { installer.aicodeDir } returns File(files, "aicode")
        every { installer.extractDocs() } answers { docsCalls.incrementAndGet(); Unit }
        every { osDetector.cachedOs(any()) } answers { cachedOs[firstArg<String>()] }
        every { osDetector.cacheOs(any(), any()) } answers { cachedOs[firstArg<String>()] = secondArg(); Unit }
        coEvery { installer.withInstalledRootfs(any(), any(), any()) } coAnswers {
            val profile = firstArg<ContainerProfile>()
            val check = secondArg<() -> Unit>()
            check()
            if (profile !in installed) false else {
                installer.repairRootfsCompatibility(installer.rootfsDirFor(profile))
                check()
                thirdArg<suspend () -> Unit>()()
                check()
                true
            }
        }
        coEvery { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            val installation = Installation(firstArg(), currentCoroutineContext().job, thirdArg())
            allRequests += installation
            installation.progress(ContainerInitState.ExtractingRootfs(1))
            requests.send(installation)
            try {
                withContext(NonCancellable) { installation.release.await() }
                installation.failure?.let { throw it }
                installed += installation.profile
                installation.progress(ContainerInitState.Ready)
            } finally {
                installation.exited.complete(Unit)
            }
        }
        engine = LinuxContainerEngine(context, installer, osDetector, settings, home, mockk(relaxed = true), localRuntime)
        mockkObject(engine, recordPrivateCalls = true)
        every { engine["startContainerProcess"](any<String>(), isNull<String>(), any<ContainerProfile>()) } answers {
            process(firstArg(), thirdArg())
        }
        Unit
    }

    @After fun close() = runBlocking {
        allRequests.forEach { it.release.complete(Unit) }
        allRequests.forEach { withTimeout(5_000) { it.job.join() } }
        collectors.forEach { it.cancelAndJoin() }
        storeOwner.cancelAndJoin()
        unmockkObject(engine, settings, FileLogger)
    }

    @Test fun sameOwnerWaitersShareOneInstallationAndCancellationDoesNotStopIt() = runBlocking {
        val profile = profile("a")
        select(profile)
        val first = async { engine.ensureInstalled() }
        val installation = nextInstallation()
        val second = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        first.cancelAndJoin()
        assertFalse(installation.exited.isCompleted)
        assertTrue(installation.job.isActive)
        assertFalse(second.isCompleted)
        coVerify(exactly = 1) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }

        installation.release.complete(Unit)
        withTimeout(5_000) { second.await() }

        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
        assertEquals("/root", home.containerHome)
        assertEquals(mapOf("a" to "a-os"), cachedOs)
        coVerify(exactly = 1) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun cancellingEveryWaiterStillLetsInstallationReachReadyWithoutBackgroundCommands() = runBlocking {
        val a = profile("a")
        select(a)
        val waiter = async { engine.ensureInstalled() }
        val installation = nextInstallation()
        waiter.cancelAndJoin()
        assertFalse(installation.exited.isCompleted)
        installation.release.complete(Unit)
        withTimeout(5_000) { installation.job.join() }

        assertTrue(a in installed)
        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        verify(exactly = 0) { engine["startContainerProcess"](any<String>(), isNull<String>(), any<ContainerProfile>()) }
        engine.ensureInstalled()
        assertEquals("/root", home.containerHome)
        coVerify(exactly = 1) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun failureAfterEveryWaiterWasCancelledIsVisibleAndTheNextEntryRetries() = runBlocking {
        val a = profile("a")
        select(a)
        val waiter = async { engine.ensureInstalled() }
        val installation = nextInstallation()
        val failure = IllegalStateException("fixture background failure")
        installation.failure = failure
        waiter.cancelAndJoin()
        installation.release.complete(Unit)
        withTimeout(5_000) { installation.job.join() }
        assertEquals(ContainerInitState.Failed(failure.message!!), engine.initProgress.value)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        val retry = async { engine.ensureInstalled() }
        val retried = nextInstallation()
        assertEquals(a, retried.profile)
        retried.release.complete(Unit)
        withTimeout(5_000) { retry.await() }
        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
        coVerify(exactly = 2) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun currentOwnersInstallationFailureIsPropagatedWithoutPublishingReady() = runBlocking {
        val a = profile("a")
        select(a)
        val waiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val installation = nextInstallation()
        val failure = SyntheticFailure("fixture extraction failure")
        installation.failure = failure
        installation.release.complete(Unit)

        assertSame(failure, withTimeout(5_000) { waiter.await() })
        assertEquals(ContainerInitState.Failed(failure.message!!), engine.initProgress.value)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
    }

    @Test fun differentProfilesWaitForTheOldWriterAndDiscardItsProgressAndFailure() = runBlocking {
        val a = profile("a")
        val b = profile("b")
        settings.upsertCustomProfile(b)
        select(a)
        val oldWaiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val old = nextInstallation()
        old.failure = IllegalStateException("old source failed")
        settings.setActiveProfile(b.id)
        awaitProfile(b)
        val nextWaiter = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        assertFalse(nextWaiter.isCompleted)
        assertEquals(1, allRequests.size)
        old.progress(ContainerInitState.ExtractingRootfs(999))
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)

        old.release.complete(Unit)
        assertTrue(withTimeout(5_000) { oldWaiter.await() } is CancellationException)
        val next = nextInstallation()
        assertEquals(b, next.profile)
        assertTrue(old.exited.isCompleted)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        next.release.complete(Unit)
        withTimeout(5_000) { nextWaiter.await() }
        assertEquals(mapOf("b" to "b-os"), cachedOs)
    }

    @Test fun cancelledBackgroundJobStillOwnsItsBlockingWriterUntilCompleted() = runBlocking {
        val a = profile("a")
        val b = profile("b")
        settings.upsertCustomProfile(b)
        select(a)
        val oldWaiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val old = nextInstallation()
        old.job.cancel(CancellationException("fixture cancelled while blocking"))
        assertFalse(old.job.isActive)
        assertFalse(old.job.isCompleted)
        settings.setActiveProfile(b.id)
        awaitProfile(b)
        val nextWaiter = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        assertEquals(1, allRequests.size)
        assertFalse(old.exited.isCompleted)

        old.release.complete(Unit)
        assertTrue(withTimeout(5_000) { oldWaiter.await() } is CancellationException)
        val next = nextInstallation()
        assertTrue(old.job.isCompleted)
        assertEquals(b, next.profile)
        next.release.complete(Unit)
        withTimeout(5_000) { nextWaiter.await() }
    }

    @Test fun sameIdEditCannotReuseTheOldInitializationOwner() = runBlocking {
        val original = profile("a")
        select(original)
        val oldWaiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val old = nextInstallation()
        val edited = original.copy(rootfsSource = RootfsSource.LocalFile("content://fixtures/replacement"), env = mapOf("REV" to "new"))
        settings.upsertCustomProfile(edited)
        awaitProfile(edited)
        val newWaiter = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        old.progress(ContainerInitState.Failed("stale"))
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        assertEquals(1, allRequests.size)
        old.release.complete(Unit)
        assertTrue(withTimeout(5_000) { oldWaiter.await() } is CancellationException)
        val next = nextInstallation()
        assertEquals(edited, next.profile)
        next.release.complete(Unit)
        withTimeout(5_000) { newWaiter.await() }
        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
    }

    @Test fun selectionRoundTripDoesNotResurrectAnOldOwnerEvenWhenTheProfileIsEqual() = runBlocking {
        val a = profile("a")
        select(a)
        val oldWaiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val old = nextInstallation()
        old.failure = IllegalStateException("failure belonging to the old revision")
        settings.setActiveProfile("b")
        settings.setActiveProfile("a")
        awaitProfile(a)
        val currentWaiter = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        assertEquals(1, allRequests.size)
        old.progress(ContainerInitState.Ready)
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        old.release.complete(Unit)
        assertTrue(withTimeout(5_000) { oldWaiter.await() } is CancellationException)
        val fresh = nextInstallation()
        assertEquals(a, fresh.profile)
        fresh.release.complete(Unit)
        withTimeout(5_000) { currentWaiter.await() }
    }

    @Test fun configurationRoundTripDoesNotReuseAnEqualProfilesOldRevision() = runBlocking {
        val a = profile("a")
        select(a)
        val oldWaiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val old = nextInstallation()
        old.failure = IllegalStateException("old configuration")
        settings.upsertCustomProfile(a.copy(extraArgs = listOf("--new-fixture-argument")))
        settings.upsertCustomProfile(a)
        awaitProfile(a)
        val currentWaiter = async(start = CoroutineStart.UNDISPATCHED) { engine.ensureInstalled() }
        awaitDocs(2)
        old.release.complete(Unit)
        assertTrue(withTimeout(5_000) { oldWaiter.await() } is CancellationException)
        val fresh = nextInstallation()
        fresh.release.complete(Unit)
        withTimeout(5_000) { currentWaiter.await() }
        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
    }

    @Test fun oldHomeOutputCannotPopulateTheNewSourcesSingleCacheSlot() = runBlocking {
        val a = profile("a")
        val b = profile("b")
        settings.upsertCustomProfile(b)
        select(a)
        installed += a
        val gate = OutputGate()
        process = { command, _ ->
            assertEquals("echo \$HOME", command)
            OutputProcess("/home/old-source\n", gate)
        }
        val waiter = async(Dispatchers.Default) { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        try {
            withTimeout(5_000) { gate.entered.await() }
            settings.setActiveProfile(b.id)
            awaitProfile(b)
        } finally {
            gate.release.complete(Unit)
        }
        assertTrue(withTimeout(5_000) { waiter.await() } is CancellationException)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
    }

    @Test fun oldOsOutputCannotBeCachedUnderEitherOldOrNewProfileAfterASelectionChange() = runBlocking {
        val a = profile("a")
        val b = profile("b")
        settings.upsertCustomProfile(b)
        select(a)
        installed += a
        val gate = OutputGate()
        process = { command, _ -> OutputProcess(if (command == "echo \$HOME") "/root\n" else "alpine\n", gate.takeIf { command != "echo \$HOME" }) }
        val waiter = async(Dispatchers.Default) { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        try {
            withTimeout(5_000) { gate.entered.await() }
            assertEquals("/root", home.containerHome)
            settings.setActiveProfile(b.id)
            awaitProfile(b)
            assertNull(home.containerHome)
        } finally {
            gate.release.complete(Unit)
        }
        assertTrue(withTimeout(5_000) { waiter.await() } is CancellationException)
        assertTrue(cachedOs.isEmpty())
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
    }

    @Test fun cancellationFromEitherMetadataCommandPropagatesWithoutPublishingReady() = runBlocking {
        val a = profile("a")
        select(a)
        installed += a
        for (cancelHome in listOf(true, false)) {
            val cancellation = SyntheticCancellation("fixture metadata cancelled: home=$cancelHome")
            process = { command, _ ->
                if (cancelHome || command != "echo \$HOME") throw cancellation
                OutputProcess("/root\n")
            }
            assertSame(cancellation, runCatching { engine.ensureInstalled() }.exceptionOrNull())
            assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        }
        assertTrue(cachedOs.isEmpty())
        verify(exactly = 0) { FileLogger.w("LinuxContainerEngine", "查容器 \$HOME 失败", any()) }
        verify(exactly = 0) { FileLogger.w("LinuxContainerEngine", "容器系统识别失败: a", any()) }
    }

    @Test fun homeChangeKeepsTheExistingMappingGuardAndDoesNotRecaptureAStaleContext() = runBlocking {
        val a = profile("a")
        select(a)
        installed += a
        val workspace = mockk<WorkspaceRepository>()
        val workspaceRoot = File(files, "workspace")
        every { workspace.currentPath() } returns workspaceRoot.path
        every { workspace.selection } returns MutableStateFlow(WorkspaceRepository.Selection(null))
        val ids = settings.activeProfileIdFlow
        every { settings.activeProfileIdFlow } returns ids.onStart { trackCollector() }
        val mapper = WorkspacePathMapper(workspace, installer, settings, home)
        withTimeout(5_000) { mapper.runtimeProfileState.first { it.ready && it.profile == a } }
        val snapshot = settings.captureProfileSnapshot()
        val mapping = mapper.captureExecutionMapping(snapshot)
        val frozen = WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "fixture", mockk(), mapping, null, profileSnapshot = snapshot
        ) { settings.checkProfileSnapshot(snapshot); mapper.checkExecutionMapping(mapping) }
        process = { _, _ -> OutputProcess("/home/new\n") }

        assertTrue(runCatching { withContext(frozen) { engine.ensureInstalled() } }.exceptionOrNull() is CancellationException)
        assertEquals("/home/new", home.containerHome)
        assertThrows(CancellationException::class.java) { frozen.checkCurrent() }
        assertTrue(cachedOs.isEmpty())
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        coVerify(exactly = 0) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun missingRootfsRaisesTypedFailuresBeforeEveryCommandOrProcessWithoutInstalling() = runBlocking {
        select(profile("uninitialized"))
        val entries: List<suspend () -> Any?> = listOf(
            { engine.requireInitialized() },
            { engine.runCommandSync("must-not-run", null, 1000) },
            { engine.runCommandSyncWithExit("must-not-run", null, 1000) },
            { engine.runCommandSyncUnbounded("must-not-run", null, 1000) },
            { engine.runCommandStream("must-not-run", null, 1000).toList() },
            { engine.buildProotInvocation("must-not-run", null) },
            { engine.startStdioProcess("python", emptyList(), null) }
        )
        for (entry in entries) {
            val failure = runCatching { entry() }.exceptionOrNull()
            assertTrue(failure.toString(), failure is ContainerNotInitializedException)
            assertEquals("Open the terminal for this container to initialize it", failure?.message)
        }
        assertNull(engine.runCommandSyncIfReady("must-not-run", null, 1000))
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        assertTrue(allRequests.isEmpty())
        coVerify(exactly = 0) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
        verify(exactly = 0) { installer.extractDocs() }
        verify(exactly = 0) { engine["startContainerProcess"](any<String>(), isNull<String>(), any<ContainerProfile>()) }
    }

    @Test fun staleSourceWinsOverMissingRootfsBeforeAndAfterTheInstallationRead() = runBlocking {
        val selected = profile("source")
        select(selected)
        var current = false
        val snapshot = settings.captureProfileSnapshot()
        val mapping = WorkspacePathMapper.ExecutionMapping(selected, File(files, "workspace"), File(files, selected.id), File(files, "aicode"), "/root")
        val frozen = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "fixture", mockk(), mapping, null,
            profileSnapshot = snapshot) { if (!current) throw CancellationException("Profile source changed") }
        assertTrue(runCatching { withContext(frozen) { engine.requireInitialized() } }.exceptionOrNull() is CancellationException)
        verify(exactly = 0) { installer.isInstalledFor(selected) }
        current = true
        every { installer.isInstalledFor(selected) } answers { current = false; false }
        assertTrue(runCatching { withContext(frozen) { engine.runCommandSyncWithExit("must-not-run", null, 1000) } }
            .exceptionOrNull() is CancellationException)
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        assertTrue(allRequests.isEmpty())
        verify(exactly = 0) { engine["startContainerProcess"](any<String>(), isNull<String>(), any<ContainerProfile>()) }
    }

    @Test fun rootfsDisappearingDuringExecutionStillPropagatesTypedFailureInsteadOfText() = runBlocking {
        val selected = profile("disappearing")
        select(selected)
        installed += selected
        process = { _, _ -> throw ContainerNotInitializedException("Rootfs disappeared") }
        val failure = runCatching { engine.runCommandSyncWithExit("must-not-run", null, 1000) }.exceptionOrNull()
        assertTrue(failure is ContainerNotInitializedException)
        assertEquals("Rootfs disappeared", failure?.message)
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        assertTrue(allRequests.isEmpty())
    }

    @Test fun installedRootfsWithProgramFailureIsNeverReportedAsUninitialized() = runBlocking {
        val selected = profile("installed")
        select(selected)
        installed += selected
        engine.requireInitialized()
        process = { _, _ -> throw java.io.IOException("proot executable not found") }
        val failure = engine.runCommandSyncWithExit("pwd", null, 1000)
        assertEquals("Error: proot executable not found", failure.output)
        assertNull(failure.exitCode)
        assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        assertTrue(allRequests.isEmpty())
    }

    @Test fun initializationThatReturnsWithoutRootfsFailsTypedAndCannotKeepReady() = runBlocking {
        val selected = profile("missing-after-init")
        select(selected)
        coEvery { installer.withInstalledRootfs(any(), any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            installed.remove(firstArg<ContainerProfile>())
            false
        }
        val waiter = async { runCatching { engine.ensureInstalled() }.exceptionOrNull() }
        val installation = nextInstallation()
        installation.release.complete(Unit)
        val failure = withTimeout(5_000) { waiter.await() }
        assertTrue(failure is ContainerNotInitializedException)
        assertEquals(ContainerInitState.Failed("Open the terminal for this container to initialize it"), engine.initProgress.value)
        assertNull(home.containerHome)
        assertTrue(cachedOs.isEmpty())
        verify(exactly = 0) { engine["startContainerProcess"](any<String>(), isNull<String>(), any<ContainerProfile>()) }
    }

    @Test fun chrootCaptureExecutesWithoutConsultingOrInitializingProot() = runBlocking {
        val selected = profile("chroot").copy(localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("a".repeat(24), 1, 2, 1))
        select(selected)
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "plugin-source")
        val capture = LocalRuntimeCapture(owner, selected.id, 0, requireNotNull(selected.chrootInstance), "/workspace", "/root", "digest", Any(), selected) {}
        val frozen = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "chroot", mockk(), null, null,
            runtimeOwner = owner, localRuntimeCapture = capture) {}
        coEvery { localRuntime.exec(capture, "pwd", null, 1000, false) } returns CommandResult("/workspace", 0)
        every { localRuntime.execStream(capture, "pwd", null, 1000) } returns flowOf(CommandEvent.Line("/workspace"), CommandEvent.Exit(0))
        withContext(frozen) {
            engine.requireInitialized()
            assertEquals(CommandResult("/workspace", 0), engine.runCommandSyncWithExit("pwd", null, 1000))
            assertEquals(listOf(CommandEvent.Line("/workspace"), CommandEvent.Exit(0)), engine.runCommandStream("pwd", null, 1000).toList())
            engine.ensureInstalled()
        }
        assertEquals(ContainerInitState.Ready, engine.initProgress.value)
        verify(exactly = 0) { installer.isInstalledFor(any()) }
        verify(exactly = 0) { installer.extractDocs() }
        coVerify(exactly = 0) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun invalidChrootRootAndSourceFailuresCannotBecomeMissingProotOrPublishReady() = runBlocking {
        val selected = profile("chroot-invalid").copy(localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("b".repeat(24), 1, 2, 1))
        select(selected)
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "plugin-source")
        for (failure in listOf(LocalRuntimeAuthorizationRequired(), java.io.IOException("CHROOT instance invalid"),
            CancellationException("Root disabled or source changed"))) {
            val capture = LocalRuntimeCapture(owner, selected.id, 0, requireNotNull(selected.chrootInstance), "/workspace", "/root", "digest", Any(), selected) { throw failure }
            val frozen = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "chroot", mockk(), null, null,
                runtimeOwner = owner, localRuntimeCapture = capture) {}
            val actual = runCatching { withContext(frozen) { engine.ensureInstalled() } }.exceptionOrNull()
            assertEquals(failure.javaClass, actual?.javaClass)
            assertEquals(failure.message, actual?.message)
            assertFalse(actual is ContainerNotInitializedException)
            assertEquals(ContainerInitState.Idle, engine.initProgress.value)
        }
        verify(exactly = 0) { installer.isInstalledFor(any()) }
        coVerify(exactly = 0) { installer.installRootfsIfNeed(any<ContainerProfile>(), any(), any()) }
    }

    @Test fun unboundedPreservesUtf8LongLineMiddleCrLfNoLfAndNonzeroExit() = runBlocking {
        val selected = profile("complete-output")
        select(selected)
        installed += selected
        val expected = "首\r\n" + "甲😀乙".repeat(30_000) + "中段必须保留\r\n" + "尾".repeat(30_000)
        process = { _, _ -> OutputProcess(expected, exitCode = 7) }
        val result = engine.runCommandSyncUnbounded("fixture-output", null, 5_000)
        assertEquals(expected, result.output)
        assertEquals(7, result.exitCode)
        assertFalse(result.outputTruncated)
        assertTrue(allRequests.isEmpty())
    }

    @Test fun unboundedOverflowRetainsTheEngineLimitSignal() = runBlocking {
        val selected = profile("output-limit")
        select(selected)
        installed += selected
        process = { _, _ -> OutputProcess("x".repeat(MAX_UNBOUNDED_CHARS + 1)) }
        val result = engine.runCommandSyncUnbounded("fixture-overflow", null, 5_000)
        assertTrue(result.outputTruncated)
        assertTrue(result.output.contains("输出过长"))
    }

    @Test fun cancellingUnboundedSilentReadClosesInputAndDoesNotStartAnotherProcess() = runBlocking {
        val selected = profile("cancel-output")
        select(selected)
        installed += selected
        val entered = CompletableDeferred<Unit>()
        val released = java.util.concurrent.CountDownLatch(1)
        val starts = AtomicInteger()
        process = { _, _ ->
            starts.incrementAndGet()
            object : Process() {
                private val input = object : InputStream() {
                    override fun read(): Int {
                        entered.complete(Unit)
                        check(released.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "input remained blocked" }
                        return -1
                    }
                    override fun close() { released.countDown() }
                }
                override fun getInputStream(): InputStream = input
                override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun waitFor(): Int = 0
                override fun exitValue(): Int = 0
                override fun isAlive(): Boolean = released.count != 0L
                override fun destroy() { input.close() }
            }
        }
        val call = async(Dispatchers.IO) { engine.runCommandSyncUnbounded("silent", null, 10_000) }
        try {
            withTimeout(3_000) { entered.await() }
            withTimeout(3_000) { call.cancelAndJoin() }
            assertTrue(call.isCancelled)
            assertEquals(0L, released.count)
            assertEquals(1, starts.get())
        } finally {
            released.countDown()
            withContext(NonCancellable) { withTimeout(3_000) { call.cancelAndJoin() } }
        }
    }

    @Test fun cancellingOrdinarySyncInterruptsSilentReadAndPreservesTheCancellationCause() = runBlocking {
        val selected = profile("cancel-sync")
        select(selected)
        installed += selected
        val running = CancellableProcess()
        val starts = AtomicInteger()
        process = { command, captured ->
            assertEquals("silent-sync", command)
            assertEquals(selected, captured)
            starts.incrementAndGet()
            running
        }
        val observed = CompletableDeferred<Throwable?>()
        val cause = SyntheticCancellation("ordinary sync cancelled").apply { initCause(IOException("fixture cause")) }
        val call = launch(Dispatchers.IO) {
            observed.complete(runCatching { engine.runCommandSync("silent-sync", null, 10_000) }.exceptionOrNull())
        }
        try {
            withTimeout(3_000) { running.readEntered.await() }
            call.cancel(cause)
            withTimeout(3_000) { call.join() }
            assertSame(cause, withTimeout(3_000) { observed.await() })
            withTimeout(3_000) {
                running.readInterrupted.await()
                running.forciblyDestroyed.await()
                running.inputClosed.await()
            }
            assertEquals(1, starts.get())
            assertTrue(allRequests.isEmpty())
        } finally {
            running.release.countDown()
            withContext(NonCancellable) { withTimeout(3_000) { call.cancelAndJoin() } }
        }
    }

    @Test fun cancellingStreamInterruptsIdleReadWithoutAnExitOrAnErrorEvent() = runBlocking {
        val selected = profile("cancel-stream")
        select(selected)
        installed += selected
        val running = CancellableProcess(prefix = "ready\n")
        val starts = AtomicInteger()
        process = { _, captured ->
            assertEquals(selected, captured)
            starts.incrementAndGet()
            running
        }
        val events = CopyOnWriteArrayList<CommandEvent>()
        val ready = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<Throwable?>()
        val cause = SyntheticCancellation("stream cancelled").apply { initCause(IOException("fixture stream cause")) }
        val call = launch(Dispatchers.IO) {
            observed.complete(runCatching {
                engine.runCommandStream("silent-stream", null, 10_000).collect {
                    events += it
                    if (it == CommandEvent.Line("ready")) ready.complete(Unit)
                }
            }.exceptionOrNull())
        }
        try {
            withTimeout(3_000) { ready.await(); running.readEntered.await() }
            call.cancel(cause)
            withTimeout(3_000) { call.join() }
            assertSame(cause, withTimeout(3_000) { observed.await() })
            withTimeout(3_000) {
                running.readInterrupted.await()
                running.forciblyDestroyed.await()
                running.inputClosed.await()
            }
            assertEquals(listOf(CommandEvent.Line("ready")), events.toList())
            assertTrue(events.none { it is CommandEvent.Exit })
            assertEquals(1, starts.get())
            assertTrue(allRequests.isEmpty())
        } finally {
            running.release.countDown()
            withContext(NonCancellable) { withTimeout(3_000) { call.cancelAndJoin() } }
        }
    }

    @Test fun cancellingSyncAndStreamAfterEofInterruptsWaitForWithoutPublishingSuccess() = runBlocking {
        val selected = profile("cancel-wait")
        select(selected)
        installed += selected
        val starts = AtomicInteger()
        for (stream in listOf(false, true)) {
            val running = CancellableProcess(blockWaitFor = true)
            process = { _, captured ->
                assertEquals(selected, captured)
                starts.incrementAndGet()
                running
            }
            val events = CopyOnWriteArrayList<CommandEvent>()
            val observed = CompletableDeferred<Throwable?>()
            val cause = SyntheticCancellation("waitFor cancelled: stream=$stream")
                .apply { initCause(IOException("fixture waitFor cause")) }
            val call = launch(Dispatchers.IO) {
                observed.complete(runCatching {
                    if (stream) engine.runCommandStream("wait-for", null, 10_000).collect { events += it }
                    else engine.runCommandSyncWithExit("wait-for", null, 10_000)
                }.exceptionOrNull())
            }
            try {
                withTimeout(3_000) { running.waitEntered.await() }
                call.cancel(cause)
                withTimeout(3_000) { call.join() }
                assertSame(cause, withTimeout(3_000) { observed.await() })
                withTimeout(3_000) {
                    running.waitInterrupted.await()
                    running.forciblyDestroyed.await()
                    running.inputClosed.await()
                }
                assertTrue(events.none { it is CommandEvent.Exit })
                assertTrue(events.isEmpty())
            } finally {
                running.release.countDown()
                withContext(NonCancellable) { withTimeout(3_000) { call.cancelAndJoin() } }
            }
        }
        assertEquals(2, starts.get())
        assertTrue(allRequests.isEmpty())
    }

    private suspend fun trackCollector() {
        var job = currentCoroutineContext().job
        while (job.parent != null) job = requireNotNull(job.parent)
        collectors += job
    }

    private suspend fun select(profile: ContainerProfile) {
        settings.upsertCustomProfile(profile)
        settings.setActiveProfile(profile.id)
        awaitProfile(profile)
    }

    private suspend fun awaitProfile(profile: ContainerProfile) = withTimeout(5_000) {
        while (engine.defaultShell() != profile.shellPath) yield()
    }

    private suspend fun awaitDocs(count: Int) = withTimeout(5_000) {
        while (docsCalls.get() < count) yield()
    }

    private suspend fun nextInstallation(): Installation = withTimeout(5_000) { requests.receive() }

    private fun profile(id: String) = ContainerProfile(
        id = id, name = id, rootfsSource = RootfsSource.LocalFile("content://fixtures/$id"),
        shellPath = "/fixture/shell-$id", isBuiltin = false, createdAt = 123L
    )

    private class SyntheticFailure(message: String) : IllegalStateException(message) {
        private val fixtureIdentity = Any()
    }

    private class SyntheticCancellation(message: String) : CancellationException(message) {
        private val fixtureIdentity = Any()
    }

    private class CancellableProcess(
        private val blockWaitFor: Boolean = false,
        prefix: String = ""
    ) : Process() {
        val readEntered = CompletableDeferred<Unit>()
        val waitEntered = CompletableDeferred<Unit>()
        val readInterrupted = CompletableDeferred<Unit>()
        val waitInterrupted = CompletableDeferred<Unit>()
        val forciblyDestroyed = CompletableDeferred<Unit>()
        val inputClosed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        private val prefixInput = ByteArrayInputStream(prefix.toByteArray())
        private val input = object : InputStream() {
            override fun read(): Int {
                if (prefixInput.available() > 0) return prefixInput.read()
                if (!blockWaitFor) block(readEntered, readInterrupted)
                return -1
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (prefixInput.available() > 0) return prefixInput.read(bytes, offset, length)
                return read()
            }
            override fun close() { inputClosed.complete(Unit) }
        }
        private fun block(entered: CompletableDeferred<Unit>, interrupted: CompletableDeferred<Unit>) {
            entered.complete(Unit)
            try {
                check(release.await(10, TimeUnit.SECONDS)) { "blocking process operation was not released" }
            } catch (failure: InterruptedException) {
                interrupted.complete(Unit)
                throw IOException("interrupted process operation", failure)
            }
        }
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int {
            if (blockWaitFor) block(waitEntered, waitInterrupted)
            return 0
        }
        override fun exitValue(): Int = 0
        override fun isAlive(): Boolean = !forciblyDestroyed.isCompleted
        override fun destroy() = Unit
        override fun destroyForcibly(): Process {
            forciblyDestroyed.complete(Unit)
            return this
        }
    }

    private class OutputGate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class OutputProcess(text: String, gate: OutputGate? = null, private val exitCode: Int = 0) : Process() {
        private val input = object : ByteArrayInputStream(text.toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (gate != null) {
                    gate.entered.complete(Unit)
                    runBlocking { withTimeout(5_000) { gate.release.await() } }
                }
                return super.read(bytes, offset, length)
            }
        }
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = exitCode
        override fun exitValue(): Int = exitCode
        override fun isAlive(): Boolean = false
        override fun destroy() = Unit
    }
}
