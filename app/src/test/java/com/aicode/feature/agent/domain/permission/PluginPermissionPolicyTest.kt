package com.aicode.feature.agent.domain.permission

import android.content.Context
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.RemoteSshConnection
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionNamespace
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ProjectAicodeRoot
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.FilterReader
import java.io.IOException
import java.io.Reader
import java.nio.channels.Channels
import java.nio.channels.ReadableByteChannel
import java.nio.charset.CharsetDecoder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginPermissionPolicyTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val first = WorkspaceRef.plugin("fixture.first", "backend", "workspace")
    private val second = WorkspaceRef.plugin("fixture.second", "backend", "workspace")

    private inner class Fixture {
        val filesDir = temporary.newFolder()
        val context = mockk<Context> {
            every { filesDir } returns this@Fixture.filesDir
            every { getString(any()) } answers { "resource:${firstArg<Int>()}" }
            every { getString(any(), *anyVararg()) } answers { "resource:${firstArg<Int>()}" }
        }
        val workspaces = mockk<WorkspaceRepository> {
            every { current } returns MutableStateFlow<Workspace?>(null)
            every { selection } returns MutableStateFlow(WorkspaceRepository.Selection(null))
        }
        val settings = mockk<ContainerSettingsRepository> {
            every { activeProfileSelectionRevisions } returns MutableStateFlow(0L)
            every { profileConfigurationRevisions } returns MutableStateFlow(0L)
        }
        val remote = mockk<RemoteSshConnection> {
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
            every { identityState } returns MutableStateFlow(null)
        }
        val mapper = mockk<WorkspacePathMapper> {
            every { runtimeProfileState } returns MutableStateFlow(
                WorkspacePathMapper.RuntimeProfileState(ContainerProfile.BUILTIN_ALPINE, false, 0L)
            )
        }
        val modes = ExecutionModeHolder().apply { setMode(ExecutionMode.REMOTE_SSH) }
        val root = mockk<RootCommandManager> {
            coEvery { accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        }
        val shizuku = mockk<ShizukuManager> {
            every { accessSnapshot() } returns ShizukuIdentity(2000, "shell-source")
        }
        val grants = mockk<SessionPermissionGrantRepository> {
            coEvery { isAllowed(any(), any()) } returns true
        }
        val projectRoot = ProjectAicodeRoot(workspaces, modes, mockk(), remote)
        val repository = PermissionRulesRepository(context, workspaces, projectRoot, mockk(), mapper, modes, settings, remote)
        val engine = ToolPermissionPolicyEngine(repository, grants, context, root, shizuku, modes, settings, workspaces, remote)
        val identity = Any()
        val generation = AtomicInteger(1)
        val checkSource: () -> Unit = {
            if (generation.get() != 1) throw CancellationException("Captured plugin source changed")
        }
        val globalFile = File(filesDir, "aicode/permissions.json")

        init {
            clearMocks(workspaces, settings, remote, mapper, answers = false, recordedCalls = true)
        }

        fun projectFile(ref: WorkspaceRef = first, path: String = "/same/path"): File =
            File(filesDir, "aicode/projects/${projectRoot.pluginProjectKey(ref, path)}/permissions.json")

        fun write(file: File, vararg rules: PermissionRule) {
            file.parentFile!!.mkdirs()
            file.writeText(Json.encodeToString(PermissionFile.serializer(), rules.toList().toPermissionFile()))
        }

        suspend fun evaluate(
            name: String,
            args: JsonObject = JsonObject(emptyMap()),
            ref: WorkspaceRef? = first,
            globalOnly: Boolean = false,
            path: String? = "/same/path",
            source: Any = identity
        ) = engine.evaluatePlugin(name, args, "session", ref, source, checkSource, globalOnly, path)

        fun assertNoNativeSourceLookups() {
            verify(exactly = 0) { workspaces.currentPath() }
            verify(exactly = 0) { workspaces.selection }
            verify(exactly = 0) { workspaces.current }
            coVerify(exactly = 0) { settings.captureProfileSnapshot() }
            verify(exactly = 0) { settings.checkProfileSnapshot(any()) }
            verify(exactly = 0) { remote.config }
            verify(exactly = 0) { remote.identityState }
        }
    }

    private fun command(command: String, elevate: Boolean = false) = JsonObject(buildMap {
        put("command", JsonPrimitive(command))
        if (elevate) put("elevate", JsonPrimitive(true))
    })

    @Test
    fun samePathUsesOnlyTheCapturedBackendProjectAndNeverTheCurrentNativeProject() = runBlocking {
        val fixture = Fixture()
        val nativePath = temporary.newFolder().absolutePath
        fixture.write(File(nativePath, ".aicode/permissions.json"), PermissionRule("list", "*", PermissionDecision.DENY))
        fixture.write(fixture.projectFile(first, nativePath), PermissionRule("writeFile", "*", PermissionDecision.DENY))
        fixture.write(fixture.projectFile(second, nativePath), PermissionRule("readFile", "*", PermissionDecision.DENY))

        assertEquals(Verdict.DENY, fixture.evaluate("writeFile", ref = first, path = nativePath).verdict)
        assertEquals(Verdict.ALLOW, fixture.evaluate("readFile", ref = first, path = nativePath).verdict)
        assertEquals(Verdict.ALLOW, fixture.evaluate("writeFile", ref = second, path = nativePath).verdict)
        assertEquals(Verdict.DENY, fixture.evaluate("readFile", ref = second, path = nativePath).verdict)
        assertEquals(Verdict.ALLOW, fixture.evaluate("list", ref = first, path = nativePath).verdict)
        assertEquals(Verdict.DENY, fixture.evaluate("writeFile", ref = first, path = nativePath).verdict)
        assertNotEquals(fixture.projectFile(first, nativePath), fixture.projectFile(second, nativePath))
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun globalDenyAppliesToEveryPluginSourceWhileLegacyAllowCannotOverrideIt() = runBlocking {
        val fixture = Fixture()
        fixture.write(fixture.globalFile, PermissionRule("writeFile", "*", PermissionDecision.DENY),
            PermissionRule("Bash", "git push", PermissionDecision.DENY))
        fixture.write(fixture.projectFile(), PermissionRule("writeFile", "*", PermissionDecision.ALLOW),
            PermissionRule("Bash", "git push", PermissionDecision.ALLOW))
        for (ref in listOf(first, second)) {
            assertEquals(Verdict.DENY, fixture.evaluate("writeFile", ref = ref).verdict)
            assertEquals(Verdict.DENY, fixture.evaluate("Bash", command("sh -c 'git push origin main'"), ref).verdict)
            assertEquals(Verdict.ALLOW, fixture.evaluate("Bash", command("git status"), ref).verdict)
        }
        assertEquals(Verdict.DENY, fixture.evaluate("writeFile", ref = null, globalOnly = true, path = null).verdict)
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun discoveryBackgroundAndEmptyTargetsReadOnlyGlobalRulesAndIgnorePayloadScopeClaims() = runBlocking {
        val fixture = Fixture()
        fixture.write(fixture.globalFile, PermissionRule("writeFile", "*", PermissionDecision.DENY))
        fixture.projectFile().apply { parentFile!!.mkdirs(); writeText("{broken-project}") }
        val forged = JsonObject(mapOf("globalOnly" to JsonPrimitive(false), "workspacePath" to JsonPrimitive("/native/project")))
        for (ref in listOf(null, first)) {
            val read = fixture.evaluate("readFile", forged, ref, globalOnly = true, path = null)
            assertEquals(Verdict.ALLOW, read.verdict)
            assertEquals(PermissionNamespace.PLUGIN, read.permissionSource?.namespace)
            assertTrue(read.permissionSource?.pluginGlobalOnly == true)
            assertNull(read.permissionSource?.workspacePath)
            assertEquals(Verdict.DENY, fixture.evaluate("writeFile", forged, ref, globalOnly = true, path = "").verdict)
        }
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun projectScopeRequiresACapturedPluginRefAndPathInsteadOfFallingBackToNativeSelection() = runBlocking {
        val fixture = Fixture()
        for ((ref, path) in listOf(null to "/same/path", first to null, first to "", WorkspaceRef.nativeLocal("profile", "/same/path") to "/same/path")) {
            val failure = runCatching { fixture.evaluate("readFile", ref = ref, path = path) }.exceptionOrNull()
            assertTrue("$ref/$path was accepted", failure is IllegalArgumentException)
        }
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun terminalStartAndSendUseTheSamePluginRulesAndSendExaminesInputInsteadOfCommand() = runBlocking {
        val fixture = Fixture()
        fixture.write(fixture.projectFile(), PermissionRule("terminal", "git push", PermissionDecision.DENY))
        val start = JsonObject(mapOf("action" to JsonPrimitive("start"), "command" to JsonPrimitive("git push origin main")))
        val send = JsonObject(mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("git push origin main"),
            "command" to JsonPrimitive("git status")))
        val safeSend = JsonObject(mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("git status"),
            "command" to JsonPrimitive("git push origin main")))
        assertEquals(Verdict.DENY, fixture.evaluate("terminal", start).verdict)
        assertEquals(Verdict.DENY, fixture.evaluate("terminal", send).verdict)
        assertEquals(Verdict.ALLOW, fixture.evaluate("terminal", safeSend).verdict)
        assertEquals(Verdict.ALLOW, fixture.evaluate("terminal", start, second).verdict)
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun shellElevationAndRootChecksArePreservedWithoutReusingNativeSessionGrants() = runBlocking {
        val fixture = Fixture()
        fixture.write(fixture.projectFile(), PermissionRule("Bash", "*", PermissionDecision.ALLOW))
        assertEquals(Verdict.DENY, fixture.evaluate("Bash", command("rm -rf /etc")).verdict)
        val elevated = fixture.evaluate("Bash", command("rm -rf /etc", elevate = true))
        val root = fixture.evaluate("Bash", command("sudo id"))
        for (decision in listOf(elevated, root)) {
            assertEquals(Verdict.ASK, decision.verdict)
            assertNull(decision.sessionGrant)
            assertNull(decision.rootGeneration)
            assertEquals(PermissionNamespace.PLUGIN, decision.permissionSource?.namespace)
        }
        assertEquals(Verdict.ALLOW, fixture.evaluate("Bash", command("id")).verdict)
        fixture.write(fixture.globalFile, PermissionRule("Bash", "rm", PermissionDecision.DENY))
        assertEquals(Verdict.DENY, fixture.evaluate("Bash", command("rm -rf /etc", elevate = true)).verdict)
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun permissionProofBindsBothStableRefAndLiveSourceInsteadOfOnlyThePluginId() = runBlocking {
        val fixture = Fixture()
        val initial = fixture.evaluate("Bash", command("sudo id"))
        val repeated = fixture.evaluate("Bash", command("sudo id"))
        val replaced = fixture.evaluate("Bash", command("sudo id"), source = Any())
        val differentBackend = fixture.evaluate("Bash", command("sudo id"), ref = second)
        val global = fixture.evaluate("Bash", command("sudo id"), globalOnly = true)
        assertEquals(initial.permissionSource, repeated.permissionSource)
        assertNotEquals(initial.permissionSource, replaced.permissionSource)
        assertNotEquals(initial.permissionSource, differentBackend.permissionSource)
        assertNotEquals(initial.permissionSource, global.permissionSource)
        assertSame(fixture.identity, initial.permissionSource?.pluginSourceIdentity)
        assertEquals(first, initial.permissionSource?.pluginWorkspaceRef)
        assertNull(initial.permissionSource?.selectedProfileId)
        assertNull(initial.permissionSource?.mode)
        assertNull(initial.sessionGrant)
    }

    @Test
    fun rootAndShizukuStillUseRealHostIdentityAndExplicitDenyPrecedesChannelChecks() = runBlocking {
        val fixture = Fixture()
        coEvery { fixture.root.accessSnapshot() } returns RootAccessState(false, 43, "root-authority")
        val unavailable = fixture.evaluate("Root", command("id"), ref = null, globalOnly = true, path = null)
        assertEquals(Verdict.DENY, unavailable.verdict)
        assertTrue(unavailable.channelUnavailable)
        coEvery { fixture.root.accessSnapshot() } returns RootAccessState(true, 44, "root-authority")
        val read = fixture.evaluate("Root", command("cat /etc/hosts"), ref = null, globalOnly = true, path = null)
        assertEquals(Verdict.ALLOW, read.verdict)
        assertEquals(44L, read.rootGeneration)
        assertEquals("root-authority", read.rootAuthorityId)
        assertEquals(PermissionNamespace.HOST, read.permissionSource?.namespace)
        val write = fixture.evaluate("Shizuku", command("touch /system/probe"))
        assertEquals(Verdict.ASK, write.verdict)
        assertEquals(ShizukuIdentity(2000, "shell-source"), write.shizukuIdentity)
        assertTrue(write.hostSystemTargets.contains("WRITE:/system/probe"))
        assertNull(write.sessionGrant)
        every { fixture.shizuku.accessSnapshot() } returns null
        fixture.write(fixture.globalFile, PermissionRule("Shizuku", "*", PermissionDecision.DENY))
        val denied = fixture.evaluate("Shizuku", command("id"))
        assertEquals(Verdict.DENY, denied.verdict)
        assertFalse(denied.channelUnavailable)
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun revokedSourceBeforeReadOrAfterSuspendingHostSnapshotCannotDeliverAnAllow() = runBlocking {
        val fixture = Fixture()
        fixture.generation.incrementAndGet()
        assertTrue(runCatching { fixture.evaluate("readFile") }.exceptionOrNull() is CancellationException)
        fixture.generation.set(1)
        coEvery { fixture.root.accessSnapshot() } answers {
            fixture.generation.addAndGet(2)
            RootAccessState(true, 42, "root-authority")
        }
        assertTrue(runCatching { fixture.evaluate("Root", command("id")) }.exceptionOrNull() is CancellationException)
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun sourceAbaDuringRealPolicyFileReadRejectsLateDeliveryInProjectAndGlobalScopes() = runBlocking {
        for (globalOnly in listOf(false, true)) {
            val fixture = Fixture()
            val target = if (globalOnly) fixture.globalFile else fixture.projectFile()
            fixture.write(target, PermissionRule("writeFile", "*", PermissionDecision.DENY))
            val once = AtomicBoolean(true)
            mockkStatic(Channels::class)
            every { Channels.newReader(any<ReadableByteChannel>(), any<CharsetDecoder>(), -1) } answers {
                val delegate = callOriginal() as Reader
                object : FilterReader(delegate) {
                    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                        val count = delegate.read(buffer, offset, length)
                        if (count > 0 && once.compareAndSet(true, false)) fixture.generation.addAndGet(2)
                        return count
                    }
                    override fun close() = delegate.close()
                }
            }
            try {
                val failure = runCatching { fixture.evaluate("readFile", globalOnly = globalOnly) }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertFalse(once.get())
            } finally {
                unmockkStatic(Channels::class)
            }
            fixture.assertNoNativeSourceLookups()
        }
    }

    @Test
    fun pluginProjectCannotFollowSymlinksIntoAnotherPluginOrNativeWorkspace() = runBlocking {
        val fixture = Fixture()
        fixture.write(fixture.projectFile(second), PermissionRule("readFile", "*", PermissionDecision.DENY))
        fixture.projectFile(first).parentFile!!.parentFile!!.mkdirs()
        Files.createSymbolicLink(fixture.projectFile(first).parentFile!!.toPath(), fixture.projectFile(second).parentFile!!.toPath())

        assertTrue(runCatching { fixture.evaluate("readFile") }.exceptionOrNull() is IOException)
        assertEquals(Verdict.DENY, fixture.evaluate("readFile", ref = second).verdict)
        fixture.assertNoNativeSourceLookups()
    }

    @Test
    fun malformedProjectAndGlobalRulesFailClosedWithoutAnEmptyFallback() = runBlocking {
        val fixture = Fixture()
        val project = fixture.projectFile().apply { parentFile!!.mkdirs(); writeText("{malformed}") }
        assertTrue(runCatching { fixture.evaluate("readFile") }.isFailure)
        fixture.write(project, PermissionRule("readFile", "*", PermissionDecision.DENY))
        assertEquals(Verdict.DENY, fixture.evaluate("readFile").verdict)
        fixture.globalFile.writeText("{malformed}")
        assertTrue(runCatching { fixture.evaluate("readFile", ref = null, globalOnly = true, path = null) }.isFailure)
        assertTrue(runCatching { fixture.evaluate("writeFile") }.isFailure)
        fixture.assertNoNativeSourceLookups()
    }
}
