package com.aicode.feature.plugin.runtime

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.LocalServiceBackendFixture
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPluginProfileResolutionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val owners = mutableListOf<Job>()

    @After fun closeStores() = runBlocking<Unit> {
        owners.forEach { it.cancelAndJoin() }
    }

    private inner class Fixture {
        val owner = SupervisorJob().also { owners += it }
        val settings = ContainerSettingsRepository(PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            File(temporary.newFolder(), "container.preferences_pb")
        })
        val backends = LocalServiceBackendFixture()
        val installer = mockk<ContainerInstaller>()
        val engine = mockk<LinuxContainerEngine>()
        val commands = mockk<LocalRuntimeCommands>()
        val root = temporary.newFolder()
        var installed = true
        val factory = LocalPluginProcessFactory(installer, engine, settings, commands, backends.registry)

        init {
            every { installer.isInstalledFor(any()) } answers { installed }
            every { installer.rootfsDirFor(any()) } answers {
                File(root, firstArg<ContainerProfile>().id).apply {
                    if (!exists()) {
                        mkdir()
                        File(this, ".installed").writeText("installed")
                        File(this, ".installed_custom").writeText("installed")
                    }
                }
            }
            every { engine.notReadyHintFor(any()) } returns null
        }

        suspend fun configure(): Pair<ContainerProfile, ContainerProfile> {
            val selected = local("selected")
            val default = local("default")
            settings.upsertCustomProfile(default)
            settings.upsertCustomProfile(selected)
            settings.setActiveProfile(selected.id)
            settings.setDefaultContainerId(default.id)
            return selected to default
        }
    }

    @Test fun realProcessProfileAndDependencyTargetFollowTheSameActualBackendCapabilities() = runBlocking<Unit> {
        val fixture = Fixture()
        val (selected, default) = fixture.configure()
        assertEquals(selected, fixture.factory.captureProfile())
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
        fixture.backends.select(fixture.backends.plugin(remote = true))
        assertEquals(default, fixture.factory.captureProfile())
        val remoteTarget = fixture.factory.captureDependencyTarget()
        assertEquals(default, remoteTarget.profile)
        fixture.backends.select(fixture.backends.plugin(remote = false, localId = "device"))
        assertThrows(CancellationException::class.java) { remoteTarget.checkCurrent() }
        assertEquals(selected, fixture.factory.captureProfile())
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
    }

    @Test fun deletedDefaultsFallBackToTheFirstNativeLocalWithoutInitializingAnything() = runBlocking<Unit> {
        val fixture = Fixture()
        val first = local("first")
        val ssh = local("ssh").copy(mode = ExecutionMode.REMOTE_SSH, rootfsSource = RootfsSource.RemoteSsh("channel", "/remote"))
        fixture.settings.upsertCustomProfile(first)
        fixture.settings.upsertCustomProfile(ssh)
        fixture.settings.setActiveProfile(ssh.id)
        fixture.settings.setDefaultContainerId("deleted")
        fixture.backends.select(fixture.backends.ssh)
        assertEquals(first, fixture.factory.captureProfile())
        assertEquals(first, fixture.factory.captureDependencyTarget().profile)
        fixture.installed = false
        assertTrue(runCatching { fixture.factory.captureProfile() }.exceptionOrNull() is ContainerNotInitializedException)
        assertTrue(runCatching { fixture.factory.captureDependencyTarget() }.exceptionOrNull() is ContainerNotInitializedException)
        verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.commands.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun frozenDependencyTargetsRejectConfigurationChangesEvenWhenTheResolvedProfileIsTheSame() = runBlocking<Unit> {
        val fixture = Fixture()
        val (selected, default) = fixture.configure()
        val before = fixture.factory.captureDependencyTarget()
        fixture.settings.setDefaultContainerId("deleted")
        assertEquals(selected, fixture.factory.captureDependencyTarget().profile)
        assertThrows(CancellationException::class.java) { before.checkCurrent() }
        val changed = fixture.factory.captureDependencyTarget()
        fixture.settings.setDefaultContainerId(default.id)
        assertThrows(CancellationException::class.java) { changed.checkCurrent() }
        val current = fixture.factory.captureDependencyTarget()
        File(fixture.installer.rootfsDirFor(selected), ".installed_custom").writeText("reinstalled")
        val failure = assertThrows(PluginProcessException::class.java) { current.checkCurrent() }
        assertEquals("PLUGIN_DEPENDENCY_TARGET_CHANGED", failure.code)
    }

    @Test fun chrootDependencyTargetsRejectMissingOwnersOtherInstancesProfilesAndConfigurationRevisions() = runBlocking<Unit> {
        val fixture = Fixture()
        val instance = ChrootInstance("phone", 1L, 2L, 3L)
        val profile = local("chroot").copy(localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = instance)
        fixture.settings.upsertCustomProfile(profile)
        fixture.settings.setActiveProfile(profile.id)
        val revision = fixture.settings.profileConfigurationRevision
        val owner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "dependency-source")
        fun capture(kind: RuntimeOwnerKind = RuntimeOwnerKind.PLUGIN, id: String = profile.id,
            sourceInstance: ChrootInstance = instance, configuration: Long = revision, sourceProfile: ContainerProfile = profile) =
            LocalRuntimeCapture(if (kind == RuntimeOwnerKind.PLUGIN) owner else RuntimeOwner(kind, "other-source"),
                id, configuration, sourceInstance, "/native/projects", "/root", "digest", Any(), sourceProfile) {}
        assertEquals("PLUGIN_CONTEXT_REQUIRED", (runCatching { fixture.factory.captureDependencyTarget() }.exceptionOrNull() as PluginProcessException).code)
        val mismatches = listOf(capture(kind = RuntimeOwnerKind.AGENT), capture(id = "other"),
            capture(sourceInstance = instance.copy(installGeneration = 4L)), capture(configuration = revision + 1),
            capture(sourceProfile = profile.copy(env = mapOf("CHANGED" to "true"))))
        for (mismatch in mismatches) {
            val failure = runCatching { fixture.factory.captureDependencyTarget(profile, mismatch) }.exceptionOrNull()
            assertEquals("PLUGIN_CAPTURE_MISMATCH", (failure as PluginProcessException).code)
        }
        val target = fixture.factory.captureDependencyTarget(profile, capture())
        assertEquals(profile, target.profile)
        target.checkCurrent()
        fixture.settings.upsertCustomProfile(profile.copy(chrootInstance = instance.copy(installGeneration = 4L)))
        assertThrows(CancellationException::class.java) { target.checkCurrent() }
        verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.commands.startStdio(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun realDependencyConfirmationKeepsTheDescribedTargetFrozenAcrossConfigurationChanges() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.configure()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val runtime = PluginRuntimeManager(plugin.manager, fixture.factory, Dispatchers.IO)
        try {
            val preparer = PluginDependencyPreparer(plugin.manager, runtime)
            val capture = plugin.install()
            val request = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(request)
            fixture.settings.setDefaultContainerId("deleted")
            assertTrue(runCatching { preparer.prepareDependencies(capture, token, request.inputDigest) }.exceptionOrNull() is CancellationException)
            val reused = preparer.prepareDependencies(capture, token, request.inputDigest) as PluginDependencyResult.Failed
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", reused.code)
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            verify(exactly = 0) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        } finally {
            runtime.close()
            runtime.awaitClosed()
            plugin.close()
        }
    }

    @Test fun aConfigurationChangeDuringRealTargetPreparationClosesTheProcessWithoutPublishingDependencies() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.configure()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val runtime = PluginRuntimeManager(plugin.manager, fixture.factory, Dispatchers.IO)
        val process = DependencyFakeProcess(stdout = "R".byteInputStream(), initiallyAlive = true)
        try {
            every { fixture.installer.aicodeDir } returns plugin.registryFile.parentFile
            every { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) } returns process
            coEvery { fixture.installer.withInstalledRootfs(any(), any(), any()) } coAnswers {
                secondArg<() -> Unit>()()
                thirdArg<suspend () -> Unit>()()
                secondArg<() -> Unit>()()
                true
            }
            val preparer = PluginDependencyPreparer(plugin.manager, runtime)
            val capture = plugin.install()
            val request = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(request)
            val preparing = async(Dispatchers.IO) { runCatching { preparer.prepareDependencies(capture, token, request.inputDigest) }.exceptionOrNull() }
            assertTrue(withContext(Dispatchers.IO) { process.waiting.await(5, TimeUnit.SECONDS) })
            fixture.settings.setDefaultContainerId("deleted")
            assertTrue(withTimeout(10_000) { preparing.await() } is CancellationException)
            assertFalse(process.isAlive)
            assertTrue(process.inputClosed.get())
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            verify(exactly = 1) { fixture.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        } finally {
            process.destroy()
            runtime.close()
            runtime.awaitClosed()
            plugin.close()
        }
    }

    @Test fun injectedPreparationKeepsTheInstalledProotTargetWithoutCapturingAnyWorkspace() = runBlocking<Unit> {
        val source = Fixture()
        source.configure()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val workspaces = mockk<WorkspaceRepository>()
        val launches = PluginLaunchCaptureFactory(source.settings, workspaces, source.installer, source.commands, source.backends.registry)
        val runtime = PluginRuntimeManager(plugin.manager, source.factory)
        try {
            val capture = plugin.install()
            val preparer = PluginDependencyPreparer(plugin.manager, runtime, launches)
            val request = requireNotNull(preparer.describe(capture))
            source.installed = false
            val result = preparer.prepareDependencies(capture, preparer.confirm(request), request.inputDigest)
            assertEquals(ContainerNotInitializedException.CODE, (result as PluginDependencyResult.Failed).code)
            verify(exactly = 0) { workspaces.pluginLaunchRoot(); workspaces.pluginLaunchProjects }
            coVerify(exactly = 0) { source.commands.capture(any(), any(), any(), any(), any(), any()) }
            verify(exactly = 0) { source.engine.startStdioProcess(any(), any(), any(), any(), any()) }
        } finally {
            runtime.close()
            runtime.awaitClosed()
            plugin.close()
        }
    }

    private inner class ChrootPreparation {
        val source = Fixture()
        val plugin = PluginDependencyTestFixture(temporary.newFolder())
        val projects = temporary.newFolder().resolve("projects").canonicalFile
        val profile = local("phone").copy(localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance("0123456789abcdef01234567", 1L, 2L, 3L))
        val workspaces = mockk<WorkspaceRepository>()
        val launches = PluginLaunchCaptureFactory(source.settings, workspaces, source.installer, source.commands, source.backends.registry)
        val runtime = PluginRuntimeManager(plugin.manager, object : PluginRuntimeProcessFactory by source.factory {
            override fun createIpcConfig(): PluginIpcConfig? = null
        })
        val preparer = PluginDependencyPreparer(plugin.manager, runtime, launches)
        val captured = CopyOnWriteArrayList<LocalRuntimeCapture>()
        val started = CopyOnWriteArrayList<LocalRuntimeCapture>()
        var onRuntimeCheck: () -> Unit = {}
        var onStart: (List<String>, Map<String, String>) -> PluginCleanupProcess = { _, _ ->
            PluginCleanupProcess(DependencyFakeProcess(stdout = "R".byteInputStream()), LocalRuntimeCleanup.VERIFIED)
        }

        init {
            every { source.installer.aicodeDir } returns requireNotNull(plugin.registryFile.parentFile)
            every { workspaces.pluginLaunchProjects } returns projects
            every { source.engine.notReadyHintFor(profile) } returns "No ambient workspace capture"
            coEvery { source.commands.capture(any(), any(), any(), any(), any(), any()) } answers {
                val current = firstArg<ContainerProfile>()
                val owner = arg<RuntimeOwner>(3)
                val path = File(arg<String>(2))
                val check = arg<() -> Unit>(5)
                assertEquals(RuntimeOwnerKind.PLUGIN, owner.kind)
                assertEquals(arg<String>(4), owner.scopeId)
                assertEquals(projects, path.parentFile.parentFile)
                assertTrue(path.isDirectory && path.name.matches(Regex("[0-9a-f]{64}")))
                LocalRuntimeCapture(owner, current.id, secondArg(), requireNotNull(current.chrootInstance),
                    path.path, "/root", owner.scopeId, Any(), current) { check(); onRuntimeCheck() }.also { captured += it }
            }
            coEvery { source.commands.startStdio(any(), any(), any(), any(), any(), any()) } answers {
                val current = firstArg<LocalRuntimeCapture>()
                current.checkCurrent()
                started += current
                assertEquals("/bin/sh", secondArg<String>())
                onStart(thirdArg(), arg(4))
            }
        }

        suspend fun prepare(capture: PluginCapture): PluginDependencyResult {
            val request = requireNotNull(preparer.describe(capture))
            return preparer.prepareDependencies(capture, preparer.confirm(request), request.inputDigest)
        }
    }

    private suspend fun withChroot(block: suspend ChrootPreparation.() -> Unit) {
        val fixture = ChrootPreparation()
        try {
            fixture.source.settings.upsertCustomProfile(fixture.profile)
            fixture.source.settings.setActiveProfile(fixture.profile.id)
            fixture.block()
            verify(exactly = 0) { fixture.source.engine.startStdioProcess(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { fixture.source.installer.isInstalledFor(any()) }
            verify(exactly = 0) { fixture.workspaces.currentPath() }
        } finally {
            fixture.runtime.close()
            fixture.runtime.awaitClosed()
            fixture.plugin.close()
        }
    }

    @Test fun chrootPreparationCannotBypassAMissingOrUnavailablePluginCapture() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val unbound = PluginDependencyPreparer(plugin.manager, runtime)
            val missing = runCatching { unbound.describe(capture) }.exceptionOrNull()
            assertEquals("PLUGIN_CONTEXT_REQUIRED", (missing as PluginProcessException).code)
            coEvery { source.commands.capture(any(), any(), any(), any(), any(), any()) } throws IOException("unavailable")
            val unavailable = runCatching { preparer.describe(capture) }.exceptionOrNull()
            assertEquals("PLUGIN_RUNTIME_UNAVAILABLE", (unavailable as PluginHostException).code)
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            assertTrue(started.isEmpty())
        }
    }

    @Test fun cleanupOnlyAndExpiredCapturesCannotAuthorizeAChrootInstaller() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val cleanup = PluginCapture(capture.record, capture.manifest, capture.content, capture.installDir,
                { capture.checkCurrent() }, { capture.checkActive() }, cleanup = true)
            val denied = runCatching { preparer.describe(cleanup) }.exceptionOrNull()
            assertEquals("PLUGIN_CONTEXT_REQUIRED", (denied as PluginProcessException).code)
            assertTrue(captured.isEmpty())
            val clocked = PluginDependencyPreparer(plugin.manager, runtime, launches) { plugin.now }
            val request = requireNotNull(clocked.describe(capture))
            val token = clocked.confirm(request)
            plugin.now = request.expiresAt
            assertThrows(CancellationException::class.java) { captured.single().checkCurrent() }
            val expired = clocked.prepareDependencies(capture, token, request.inputDigest)
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", (expired as PluginDependencyResult.Failed).code)
            assertTrue(started.isEmpty())
        }
    }

    @Test fun chrootNpmAndPipUseTheDescribedCaptureAndTheBoundImageWorksForAnIndependentInvocation() = runBlocking<Unit> {
        for (tool in listOf("npm", "pip")) withChroot {
            val capture = plugin.install(tool = tool, lock = tool == "npm")
            val ordinary = launches.capture(capture, "ordinary") { capture.checkActive() }
            val context = PluginInvocationContext(capture, null, "", null, plugin.manager.dataDirectory(capture.id), emptyFlow(),
                sourceIdentity = Any(), launchCapture = ordinary) { capture.checkActive() }
            suspend fun invoke() = runtime.invoke(capture, requireNotNull(capture.content.runtime), "run", JsonObject(emptyMap()),
                context.runtimeContext(), { _, _ -> error("unexpected host request") })
            try {
                val blocked = runCatching { invoke() }.exceptionOrNull()
                assertEquals("PLUGIN_DEPENDENCIES_REQUIRED", (blocked as PluginProcessException).code)
                val request = requireNotNull(preparer.describe(capture))
                val described = captured.last()
                assertNotEquals(ordinary.runtimeOwner, described.owner)
                val token = preparer.confirm(request)
                assertTrue(started.isEmpty())
                val artifact = if (tool == "npm") "node_modules/fixture-dep/index.js" else "python/fixture_dep.py"
                var installArgs = emptyList<String>()
                onStart = { args, env ->
                    assertTrue(env.isEmpty())
                    installArgs = args
                    val cwd = plugin.manager.dependencyCacheDirectory(capture).walkTopDown().single {
                        it.isDirectory && source.factory.containerPath(it) == args[3]
                    }
                    File(cwd, artifact).apply { parentFile.mkdirs(); writeText("fixture output") }
                    PluginCleanupProcess(DependencyFakeProcess(stdout = "R".byteInputStream()), LocalRuntimeCleanup.VERIFIED)
                }
                val result = preparer.prepareDependencies(capture, token, request.inputDigest)
                assertTrue(result.toString(), result is PluginDependencyResult.Ready)
                assertSame(described, started.single())
                assertThrows(CancellationException::class.java) { described.checkCurrent() }
                val selection = plugin.selection(capture)
                val directory = source.factory.containerPath(requireNotNull(selection.python.parentFile))
                assertEquals(directory, installArgs[3])
                if (tool == "npm") {
                    assertEquals(listOf("npm", "ci", "--no-audit", "--no-fund"), installArgs.drop(4))
                } else {
                    assertEquals(listOf("python3", "-m", "pip", "install"), installArgs.drop(4).take(4))
                    assertEquals("$directory/python", installArgs[installArgs.indexOf("--target") + 1])
                }
                assertTrue(prepare(capture) is PluginDependencyResult.Ready)
                assertNotEquals(described.owner, captured.last().owner)
                assertEquals(selection, plugin.selection(capture))
                assertEquals("fixture output", File(selection.python.parentFile, artifact).readText())
                assertEquals(1, started.size)
                val peer = PluginFakeProcess().apply { raw("R".toByteArray()) }
                onStart = { args, env ->
                    assertEquals(source.factory.containerPath(selection.image), args[3])
                    assertEquals(requireNotNull(capture.content.runtime).command, args.drop(4))
                    assertEquals(if (tool == "pip") "$directory/python" else null, env["PYTHONPATH"])
                    PluginCleanupProcess(peer, LocalRuntimeCleanup.VERIFIED)
                }
                val invocation = async(Dispatchers.IO) { invoke() }
                val message = peer.message()
                peer.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", requireNotNull(message["id"])); put("result", "ok") })
                assertEquals(JsonPrimitive("ok"), withTimeout(5_000) { invocation.await() })
                assertSame(ordinary.localRuntimeCapture, started.last())
                assertEquals(2, started.size)
            } finally { context.close() }
        }
    }

    @Test fun chrootTicketsRejectSelectionRoundTripsDigestChangesAndStalePluginRevisions() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val stale = requireNotNull(preparer.describe(capture))
            source.backends.select(source.backends.ssh)
            source.backends.select(source.backends.local)
            assertThrows(CancellationException::class.java) { preparer.confirm(stale) }
            val request = requireNotNull(preparer.describe(capture))
            val wrongDigest = preparer.confirm(request)
            val sourceCapture = captured.last()
            val wrong = preparer.prepareDependencies(capture, wrongDigest, "wrong")
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", (wrong as PluginDependencyResult.Failed).code)
            assertThrows(CancellationException::class.java) { sourceCapture.checkCurrent() }
            val reused = preparer.prepareDependencies(capture, wrongDigest, request.inputDigest)
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", (reused as PluginDependencyResult.Failed).code)
            val confirmed = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(confirmed)
            source.settings.setDefaultContainerId("changed")
            val changed = runCatching { preparer.prepareDependencies(capture, token, confirmed.inputDigest) }
            assertTrue(changed.exceptionOrNull() is CancellationException)
            val old = requireNotNull(preparer.describe(capture))
            val oldToken = preparer.confirm(old)
            val updated = plugin.install(version = "1.1.0")
            assertNotEquals(capture.installRevision, updated.installRevision)
            val rejected = preparer.prepareDependencies(updated, oldToken, old.inputDigest)
            assertEquals("PLUGIN_CONFIRMATION_REQUIRED", (rejected as PluginDependencyResult.Failed).code)
            val disabled = requireNotNull(preparer.describe(updated))
            plugin.manager.disable(updated.id)
            assertThrows(PluginCaptureException::class.java) { preparer.confirm(disabled) }
            assertTrue(started.isEmpty())
            assertNull(plugin.manager.plugins.value.single().record.dependencyBindingHash)
        }
    }

    @Test fun chrootRevocationDuringCleanupPreventsPublishingAnOtherwiseSuccessfulInstall() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val gate = CompletableDeferred<Unit>()
            val process = PluginCleanupProcess(DependencyFakeProcess(stdout = "R".byteInputStream()), LocalRuntimeCleanup.VERIFIED, gate)
            onStart = { _, _ -> process }
            val preparing = async(Dispatchers.IO) { runCatching { prepare(capture) } }
            try {
                withTimeout(5_000) { process.stopped.await() }
                source.settings.upsertCustomProfile(profile.copy(chrootInstance = requireNotNull(profile.chrootInstance).copy(installGeneration = 4L)))
            } finally { gate.complete(Unit) }
            assertTrue(withTimeout(5_000) { preparing.await() }.exceptionOrNull() is CancellationException)
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            assertFalse(plugin.manager.dependencyCacheDirectory(capture).walkTopDown().any { it.name == "generation-complete.json" })
            assertEquals(1, started.size)
        }
    }

    @Test fun aQueuedChrootPreparationCannotRecaptureAfterABackendRoundTrip() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val first = requireNotNull(preparer.describe(capture))
            val next = requireNotNull(preparer.describe(capture))
            val token = preparer.confirm(next)
            val delegate = DependencyFakeProcess(stdout = "R".byteInputStream(), initiallyAlive = true)
            onStart = { _, _ -> PluginCleanupProcess(delegate, LocalRuntimeCleanup.VERIFIED) }
            withContext(Dispatchers.IO) {
                val running = async { runCatching { preparer.prepareDependencies(capture, preparer.confirm(first), first.inputDigest) } }
                try {
                    assertTrue(delegate.waiting.await(5, TimeUnit.SECONDS))
                    val queued = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { preparer.prepareDependencies(capture, token, next.inputDigest) }
                    }
                    assertFalse(queued.isCompleted)
                    source.backends.select(source.backends.ssh)
                    source.backends.select(source.backends.local)
                    delegate.destroy()
                    assertTrue(withTimeout(5_000) { running.await() }.exceptionOrNull() is CancellationException)
                    assertTrue(withTimeout(5_000) { queued.await() }.exceptionOrNull() is CancellationException)
                } finally { delegate.destroy() }
            }
            assertEquals(2, captured.size)
            assertSame(captured.first(), started.single())
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
        }
    }

    @Test fun chrootRevocationAtRegistryPublicationRollsBackAndRequiresFreshConfirmation() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install()
            val before = plugin.registryFile.readBytes()
            onRuntimeCheck = {
                if (!plugin.registryFile.readBytes().contentEquals(before)) throw CancellationException("CHROOT binding revoked")
            }
            val attempt = runCatching { prepare(capture) }
            assertTrue(attempt.exceptionOrNull() is CancellationException)
            assertArrayEquals(before, plugin.registryFile.readBytes())
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            onRuntimeCheck = {}
            assertTrue(prepare(capture) is PluginDependencyResult.Ready)
            assertEquals(1, started.size)
        }
    }

    @Test fun unknownChrootCleanupKeepsTheIncompleteGenerationUnpublishedAndBlocksAnotherInstall() = runBlocking<Unit> {
        withChroot {
            val capture = plugin.install(tool = "pip")
            val process = PluginCleanupProcess(DependencyFakeProcess(stdout = "R".byteInputStream()), LocalRuntimeCleanup.UNKNOWN)
            onStart = { _, _ -> process }
            assertEquals("PLUGIN_BUSY", (prepare(capture) as PluginDependencyResult.Failed).code)
            assertEquals(LocalRuntimeCleanup.UNKNOWN, process.cleanupState.value)
            assertFalse(plugin.manager.areDependenciesPrepared(capture))
            val cache = plugin.manager.dependencyCacheDirectory(capture)
            assertTrue(cache.walkTopDown().any { it.name == "requirements.txt" })
            assertFalse(cache.walkTopDown().any { it.name == "generation-complete.json" || it.name == "dependency-binding.json" })
            assertFalse(runtime.closePluginAndAwait(capture.id))
            assertEquals("PLUGIN_CLEANUP_UNKNOWN", (prepare(capture) as PluginDependencyResult.Failed).code)
            assertEquals(1, started.size)
        }
    }

    private fun local(id: String) = ContainerProfile.BUILTIN_ALPINE.copy(id = id, name = id, isBuiltin = false,
        rootfsSource = RootfsSource.LocalFile("content://images/$id"), createdAt = 1L)
}
