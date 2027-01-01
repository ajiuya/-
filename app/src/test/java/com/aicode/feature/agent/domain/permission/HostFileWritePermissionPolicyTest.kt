package com.aicode.feature.agent.domain.permission

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.container.ChrootHostDirectory
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.chroot.ChrootHostMountPolicy
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionNamespace
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product-policy regressions, first frozen/red against the pre-change public API. */
class HostFileWritePermissionPolicyTest {
    private companion object {
        const val SESSION = "write-policy-session"
        const val INSTANCE_ID = "0123456789abcdef01234567"
        const val HOST_WRITE_PREFIX = "host-write-session-v1:"
    }

    private class Fixture(includeWorkspace: Boolean = true) {
        val mode = ExecutionModeHolder()
        val settings = mockk<ContainerSettingsRepository>()
        val workspaceSelections = MutableStateFlow(WorkspaceRepository.Selection(Workspace("project", "/root/workspace/project")))
        val workspaces = mockk<WorkspaceRepository>()
        var directoryIdentity: ChrootFileIdentity? = ChrootFileIdentity(101, 202)
        val directoryReader = mockk<ChrootWorkspaceIdentityReader> { coEvery { read(any()) } answers { directoryIdentity } }
        var rootState = RootAccessState(true, 42, "root-authority")
        var shizukuIdentity: ShizukuIdentity? = ShizukuIdentity(2000, "shell-connection")
        val root = mockk<RootCommandManager> { coEvery { accessSnapshot() } answers { rootState } }
        val shizuku = mockk<ShizukuManager> { every { accessSnapshot() } answers { shizukuIdentity } }
        val grants = mockk<SessionPermissionGrantRepository> { coEvery { isAllowed(any(), any()) } returns false }
        var effectiveRules: List<PermissionRule> = emptyList()
        val rules = mockk<PermissionRulesRepository> { coEvery { loadEffectiveForCurrentProject() } answers { effectiveRules } }
        val formatArgs = mutableMapOf<Int, List<String>>()
        val context = mockk<Context> {
            every { getString(any()) } answers { "resource:${firstArg<Int>()}" }
            every { getString(any(), *anyVararg()) } answers {
                formatArgs[firstArg<Int>()] = secondArg<Array<Any?>>().map { it.toString() }
                "resource:${firstArg<Int>()}"
            }
        }
        private val repositoryIdentity = Any()
        var selection = 1L
        var configuration = 1L
        var profile = ContainerProfile.BUILTIN_ALPINE.copy(
            id = "chroot-profile", isBuiltin = false, localRuntime = LocalContainerRuntime.CHROOT,
            chrootInstance = ChrootInstance(INSTANCE_ID, 10, 20, 30)
        )
        val engine = ToolPermissionPolicyEngine(rules, grants, context, root, shizuku, mode, settings,
            if (includeWorkspace) workspaces else null, workspaceIdentityReader = directoryReader)

        fun snapshot() = ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), selection, configuration, repositoryIdentity)

        fun execution(includeFrozenWorkspace: Boolean = true): WorkspaceExecutionContext {
            val selection = workspaceSelections.value
            val path = selection.workspace?.path.orEmpty()
            return WorkspaceExecutionContext(
                mode.currentMode(), "frozen-cache", mockk(), null, null,
                profileSnapshot = snapshot(),
                runtimeWorkspaceSource = if (includeFrozenWorkspace) WorkspacePathMapper.WorkspaceSource(File(path), path, selection) else null,
                checkSource = {}
            )
        }

        init {
            every { workspaces.selection } returns workspaceSelections
            coEvery { settings.captureProfileSnapshot() } answers { snapshot() }
            every { settings.checkProfileSnapshot(any()) } answers {
                val captured = firstArg<ContainerProfileSnapshot>()
                if (captured.repositoryIdentity !== repositoryIdentity || captured.selectionRevision != selection || captured.configurationRevision != configuration) {
                    throw CancellationException("Profile changed")
                }
            }
        }
    }

    private fun commandArgs(command: String, tool: String = "Bash"): Map<String, JsonElement> = buildMap {
        put("command", JsonPrimitive(command))
        if (tool == "terminal") put("action", JsonPrimitive("start"))
    }

    private fun assertWriteAsk(result: EvalResult, label: String) {
        assertEquals(label, Verdict.ASK, result.verdict)
        assertFalse("$label is an approval, not channel loss", result.channelUnavailable)
        assertNotNull("$label has an approval title", result.askTitle)
        assertNotNull("$label explains the review", result.approvalNote)
    }

    private fun assertHostSessionAsk(result: EvalResult, label: String): String {
        assertWriteAsk(result, label)
        assertEquals(label, PermissionNamespace.HOST, result.permissionSource?.namespace)
        val grant = result.sessionGrant.orEmpty()
        assertTrue("$label uses a versioned host-write grant", grant.startsWith(HOST_WRITE_PREFIX))
        return grant
    }

    private fun assertChrootSessionAsk(result: EvalResult, label: String): String {
        assertWriteAsk(result, label)
        assertEquals(label, PermissionNamespace.CHROOT_GUEST, result.permissionSource?.namespace)
        assertNotNull(label, result.permissionSource?.workspaceIdentity)
        val grant = result.sessionGrant.orEmpty()
        assertTrue(label, grant.matches(Regex("$HOST_WRITE_PREFIX[0-9a-f]{64}")))
        assertNotNull(label, result.hostWriteRootGeneration)
        assertFalse(label, result.hostWriteRootAuthorityId.isNullOrBlank())
        assertNull(label, result.rootGeneration)
        assertNull(label, result.rootAuthorityId)
        assertNull(label, result.shizukuIdentity)
        val note = if (result.hostSystemUncertainties.isEmpty()) {
            assertTrue(label, result.hostSystemTargets.any { it.startsWith("WRITE:") || it.startsWith("READ_WRITE:") })
            R.string.tool_chroot_system_write_once
        } else R.string.tool_chroot_system_uncertain_once
        assertEquals(label, "resource:$note", result.approvalNote)
        return grant
    }

    private fun assertChrootReadOnlyAllow(result: EvalResult, label: String) {
        assertEquals(label, Verdict.ALLOW, result.verdict)
        assertEquals(label, PermissionNamespace.CHROOT_GUEST, result.permissionSource?.namespace)
        assertFalse(label, result.channelUnavailable)
        assertTrue(label, result.hostSystemUncertainties.isEmpty())
        assertFalse(label, result.hostSystemTargets.any { it.startsWith("WRITE:") || it.startsWith("READ_WRITE:") })
        assertNull(label, result.askTitle)
        assertNull(label, result.approvalNote)
        assertNull(label, result.sessionGrant)
        assertNull(label, result.hostWriteRootGeneration)
        assertNull(label, result.hostWriteRootAuthorityId)
        assertNull(label, result.rootGeneration)
        assertNull(label, result.rootAuthorityId)
        assertNull(label, result.shizukuIdentity)
    }

    @Test fun sharedChatCannotReuseHostGrantsAfterChangingLocalContainers() = runTest {
        val fixture = Fixture()
        val path = "/root/workspace/project"
        for (tool in listOf("Root", "Shizuku")) {
            val issued = mutableSetOf<String>()
            for (profile in listOf("proot", "chroot", "proot")) {
                val workspace = Workspace("project", path, ref = WorkspaceRef.nativeLocal(profile, path))
                fixture.workspaceSelections.value = WorkspaceRepository.Selection(workspace)
                val result = fixture.engine.evaluate(tool, commandArgs("touch /system/example"), SESSION)
                assertTrue(issued.add(assertHostSessionAsk(result, tool)))
            }
        }
    }

    @Test fun readWritePolicyRegression_hostChannelSystemReadsAllowWithTrueAuthority() = runTest {
        val fixture = Fixture()
        for (tool in listOf("Root", "Shizuku")) {
            for (command in listOf("cat /system/build.prop", "cat < /system/build.prop", "cat /sys/class/power_supply/battery/status")) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION)
                assertEquals("$tool: $command", Verdict.ALLOW, result.verdict)
                assertNull(result.sessionGrant)
                assertEquals(PermissionNamespace.HOST, result.permissionSource?.namespace)
                assertTrue(result.hostSystemTargets.isNotEmpty())
                if (tool == "Root") {
                    assertEquals(42L, result.rootGeneration)
                    assertEquals("root-authority", result.rootAuthorityId)
                    assertNull(result.shizukuIdentity)
                } else {
                    assertEquals(fixture.shizukuIdentity, result.shizukuIdentity)
                    assertNull(result.rootGeneration)
                    assertNull(result.rootAuthorityId)
                }
            }
        }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun classifierSyntaxFailureDeniesOnlyTheAffectedCallAndGrantsNothing() = runTest {
        val fixture = Fixture()
        val execution = fixture.execution()
        val command = "awk '\$5==\"/root\" {print}' /proc/self/mountinfo"
        mockkObject(HostSystemFileAccessClassifier)
        try {
            every { HostSystemFileAccessClassifier.assessCommand(command, any()) } throws
                java.util.regex.PatternSyntaxException("syntax", "sensitive input", 60)
            val denied = fixture.engine.evaluate("terminal", commandArgs(command, "terminal"), SESSION, execution)
            assertEquals(Verdict.DENY, denied.verdict)
            assertEquals("resource:${R.string.tool_command_classification_failed}", denied.denyReason)
            assertEquals(PermissionNamespace.CHROOT_GUEST, denied.permissionSource?.namespace)
            assertFalse(denied.channelUnavailable)
            assertNull(denied.sessionGrant)
            val next = fixture.engine.evaluate("Bash", commandArgs("cat /proc/self/mountinfo"), SESSION, execution)
            assertEquals(Verdict.ALLOW, next.verdict)
            assertEquals(setOf("READ:/proc/self/mountinfo"), next.hostSystemTargets)
        } finally {
            unmockkObject(HostSystemFileAccessClassifier)
        }
        coVerify(exactly = 0) { fixture.grants.allow(any(), any()) }
    }

    @Test fun readWritePolicyRegression_chrootHostInterfaceReadsAllowWithoutRootLookup() = runTest {
        val fixture = Fixture()
        fixture.rootState = RootAccessState(false, 43, "")
        for (tool in listOf("Bash", "terminal")) {
            val result = fixture.engine.evaluate(tool, commandArgs("cat /proc/sys/kernel/hostname", tool), SESSION, fixture.execution())
            assertEquals(tool, Verdict.ALLOW, result.verdict)
            assertEquals(setOf("READ:/proc/sys/kernel/hostname"), result.hostSystemTargets)
            assertEquals(PermissionNamespace.CHROOT_GUEST, result.permissionSource?.namespace)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
            assertNull(result.hostWriteRootGeneration)
            assertNull(result.hostWriteRootAuthorityId)
            assertNull(result.sessionGrant)
        }
        coVerify(exactly = 0) { fixture.directoryReader.read(any()) }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun pythonReadOnlyHeredocRegression_chrootDiagnosticsAllowWithoutApprovalAuthority() = runTest {
        val fixture = Fixture()
        fixture.rootState = RootAccessState(false, 43, "")
        for ((label, command) in PythonReadOnlyDiagnosticFixtures.readOnlyCases) {
            val result = fixture.engine.evaluate("Bash", commandArgs(command), SESSION, fixture.execution())
            assertChrootReadOnlyAllow(result, label)
        }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        verify(exactly = 0) { fixture.shizuku.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        coVerify(exactly = 0) { fixture.grants.allow(any(), any()) }
    }

    @Test fun pythonReadOnlyHeredocRegression_hostChannelsKeepReviewForTheSameDiagnostics() = runTest {
        val fixture = Fixture()
        for ((tool, command) in listOf(
            "Root" to PythonReadOnlyDiagnosticFixtures.procScan,
            "Shizuku" to PythonReadOnlyDiagnosticFixtures.fixedPid,
            "Root" to PythonReadOnlyDiagnosticFixtures.guestDirectory
        )) {
            val result = fixture.engine.evaluate(tool, commandArgs(command), SESSION, fixture.execution())
            assertHostSessionAsk(result, tool)
            assertTrue(tool, result.hostSystemUncertainties.isNotEmpty())
            assertNull(result.hostWriteRootGeneration)
            assertNull(result.hostWriteRootAuthorityId)
        }
        coVerify(exactly = 0) { fixture.settings.captureProfileSnapshot() }
    }

    @Test fun pythonReadOnlyHeredocRegression_onlyActualCommandFieldsControlReview() = runTest {
        val fixture = Fixture()
        val read = PythonReadOnlyDiagnosticFixtures.procScan
        val write = PythonReadOnlyDiagnosticFixtures.readThenHostWrite
        for (readonly in listOf(true, false)) {
            val actual = if (readonly) read else write
            val ignored = if (readonly) write else read
            val cases = listOf(
                "Bash" to (commandArgs(actual) + ("input" to JsonPrimitive(ignored))),
                "terminal" to (commandArgs(actual, "terminal") + ("input" to JsonPrimitive(ignored))),
                "terminal" to mapOf(
                    "action" to JsonPrimitive("send"), "input" to JsonPrimitive(actual),
                    "command" to JsonPrimitive(ignored), "tab_id" to JsonPrimitive("term-1")
                )
            )
            for ((tool, args) in cases) {
                val label = "$tool ${args["action"]} readonly=$readonly"
                val result = fixture.engine.evaluate(tool, args, SESSION, fixture.execution())
                if (readonly) assertChrootReadOnlyAllow(result, label) else {
                    assertChrootSessionAsk(result, label)
                    assertEquals(42L, result.hostWriteRootGeneration)
                    assertEquals("root-authority", result.hostWriteRootAuthorityId)
                }
            }
        }
        coVerify(exactly = 3) { fixture.root.accessSnapshot() }
        coVerify(exactly = 3) { fixture.grants.isAllowed(SESSION, any()) }
    }

    @Test fun pythonReadOnlyHeredocRegression_trailingUnknownCallRequiresSourceBoundHostReview() = runTest {
        val fixture = Fixture()
        val result = fixture.engine.evaluate("Bash", commandArgs(PythonReadOnlyDiagnosticFixtures.readThenUnknownCall), SESSION, fixture.execution())
        assertChrootSessionAsk(result, "read before unknown call")
        assertTrue(result.hostSystemUncertainties.isNotEmpty())
        assertEquals(42L, result.hostWriteRootGeneration)
        assertEquals("root-authority", result.hostWriteRootAuthorityId)
        coVerify(exactly = 1) { fixture.root.accessSnapshot() }
        coVerify(exactly = 1) { fixture.grants.isAllowed(SESSION, requireNotNull(result.sessionGrant)) }
    }

    @Test fun pythonReadOnlyHeredocRegression_ambiguousBoundariesRetainHostReview() = runTest {
        val fixture = Fixture()
        for ((label, command) in PythonReadOnlyDiagnosticFixtures.ambiguousBoundaries) {
            for (tool in listOf("Bash", "terminal")) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertChrootSessionAsk(result, "$tool: $label")
                assertTrue(result.hostSystemUncertainties.isNotEmpty())
                assertEquals(42L, result.hostWriteRootGeneration)
                assertEquals("root-authority", result.hostWriteRootAuthorityId)
            }
        }
        coVerify(exactly = 2 * PythonReadOnlyDiagnosticFixtures.ambiguousBoundaries.size) {
            fixture.grants.isAllowed(SESSION, any())
        }
    }

    @Test fun pythonReadOnlyHeredocRegression_explicitDenyPrecedesReadOnlyRecognition() = runTest {
        val fixture = Fixture()
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        for ((tool, args, pattern) in listOf(
            Triple("Bash", commandArgs(PythonReadOnlyDiagnosticFixtures.procScan), "python3"),
            Triple("terminal", commandArgs(PythonReadOnlyDiagnosticFixtures.fixedPid, "terminal"), "*"),
            Triple("terminal", mapOf(
                "action" to JsonPrimitive("send"), "input" to JsonPrimitive(PythonReadOnlyDiagnosticFixtures.procScan),
                "command" to JsonPrimitive("id"), "tab_id" to JsonPrimitive("term-1")
            ), "python3")
        )) {
            fixture.effectiveRules = listOf(PermissionRule(tool, pattern, PermissionDecision.DENY))
            val result = fixture.engine.evaluate(tool, args, SESSION, fixture.execution())
            assertEquals("$tool: $pattern", Verdict.DENY, result.verdict)
            assertFalse(result.channelUnavailable)
            assertNull(result.sessionGrant)
            assertNull(result.hostWriteRootGeneration)
            assertNull(result.hostWriteRootAuthorityId)
        }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        coVerify(exactly = 0) { fixture.settings.captureProfileSnapshot() }
        verify(exactly = 0) { fixture.settings.checkProfileSnapshot(any()) }
    }

    @Test fun readWritePolicyRegression_chrootInteractiveSendAndKeyAllowOrdinaryInputWithoutRootLookup() = runTest {
        val fixture = Fixture()
        val cases = listOf(
            mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("cat /sys/probe"),
                "command" to JsonPrimitive("touch /sys/ignored"), "tab_id" to JsonPrimitive("term-1")),
            mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("id"), "tab_id" to JsonPrimitive("term-1")),
            mapOf("action" to JsonPrimitive("key"), "key" to JsonPrimitive("enter"), "tab_id" to JsonPrimitive("term-1"))
        )
        fixture.rootState = RootAccessState(false, 43, "")
        for (args in cases) {
            val result = fixture.engine.evaluate("terminal", args, SESSION, fixture.execution())
            assertEquals(Verdict.ALLOW, result.verdict)
            assertNull(result.hostWriteRootGeneration)
            assertNull(result.hostWriteRootAuthorityId)
            assertTrue(result.ordinaryGuestUncertainties.contains("interactive-input"))
            assertTrue(result.hostSystemUncertainties.isEmpty())
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
            assertNull(result.sessionGrant)
        }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_chrootStructuredSystemReadsAllowAndWritesOfferSourceGrant() = runTest {
        val fixture = Fixture()
        val reads: List<Pair<String, Map<String, JsonElement>>> = listOf(
            "readFile" to mapOf("path" to JsonPrimitive("/proc/sys/kernel/hostname")),
            "sendFile" to mapOf("paths" to JsonArray(listOf(JsonPrimitive("/sys/probe")))),
            "viewImage" to mapOf("images" to JsonArray(listOf(JsonPrimitive("/sys/probe")))),
            "list" to mapOf("args" to JsonPrimitive("-la /proc/sys")),
            "search" to mapOf("args" to JsonPrimitive("-n -e pattern /sys"))
        )
        for ((tool, args) in reads) {
            val result = fixture.engine.evaluate(tool, args, SESSION, fixture.execution())
            assertEquals(tool, Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
            assertTrue(result.hostSystemTargets.isNotEmpty())
        }
        val writes: List<Pair<String, Map<String, JsonElement>>> = listOf(
            "writeFile" to mapOf("path" to JsonPrimitive("/sys/probe"), "content" to JsonPrimitive("value")),
            "editFile" to mapOf("path" to JsonPrimitive("/sys/probe")),
            "generateImage" to mapOf("output_path" to JsonPrimitive("/sys/probe"))
        )
        for ((tool, args) in writes) {
            val result = fixture.engine.evaluate(tool, args, SESSION, fixture.execution())
            assertChrootSessionAsk(result, tool)
            assertEquals(setOf("WRITE:/sys/probe"), result.hostSystemTargets)
            assertEquals(42L, result.hostWriteRootGeneration)
            assertEquals("root-authority", result.hostWriteRootAuthorityId)
        }
        coVerify(exactly = writes.size) { fixture.grants.isAllowed(SESSION, any()) }
    }

    @Test fun readWritePolicyRegression_explicitSystemWritesOfferSeparateHostAndChrootSessionScopes() = runTest {
        val fixture = Fixture()
        for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
            for (command in listOf("touch /sys/probe", "printf value > /proc/sys/kernel/hostname", "dd of=/dev/block/boot")) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertTrue(result.hostSystemTargets.any { it.startsWith("WRITE:") || it.startsWith("READ_WRITE:") })
                if (tool in setOf("Bash", "terminal")) {
                    assertChrootSessionAsk(result, "$tool: $command")
                    assertEquals(42L, result.hostWriteRootGeneration)
                    assertEquals("root-authority", result.hostWriteRootAuthorityId)
                } else {
                    assertHostSessionAsk(result, "$tool: $command")
                    assertNull(result.hostWriteRootGeneration)
                    assertNull(result.hostWriteRootAuthorityId)
                }
            }
        }
    }

    @Test fun readWritePolicyRegression_unknownGuestScriptsAndDynamicWritersAllowWhileHostChannelsAsk() = runTest {
        val fixture = Fixture()
        for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
            for (command in listOf(
                "sh /root/opaque-script.sh",
                "python3 /root/opaque-script.py",
                "touch \"\$TARGET\"",
                "printf value > \"\$TARGET\"",
                "cd \"\$DIRECTORY\"; touch relative-probe"
            )) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                if (tool in setOf("Root", "Shizuku")) {
                    assertHostSessionAsk(result, "$tool: $command")
                } else {
                    assertEquals("$tool: $command", Verdict.ALLOW, result.verdict)
                    assertTrue("diagnostics survive guest ALLOW", result.ordinaryGuestUncertainties.isNotEmpty())
                    assertTrue(result.hostSystemUncertainties.isEmpty())
                    assertNull(result.sessionGrant)
                    assertNull(result.hostWriteRootGeneration)
                }
            }
        }
    }

    @Test fun chrootPolicy_guestBuildsScriptsRelativeWritesAndTextAllowWithoutApprovalAuthority() = runTest {
        val fixture = Fixture()
        fixture.rootState = RootAccessState(false, 43, "")
        val commands = listOf(
            "apt update", "apt-get install -y make", "npm install", "git status", "make all", "./gradlew assembleDebug",
            "python3 -c 'print(1)'", "node build.js", "awk '{print}' input.txt", "sh /root/opaque.sh",
            "./custom-build.sh", "touch relative", "printf x >build/output", "echo x >\"\$TARGET\"",
            "cd \"\$DIRECTORY\" && touch result", "touch /etc/guest", "touch /usr/local/guest", "mkdir /var/lib/guest",
            "echo '/system'", "printf '%s' '/sys/kernel'", "echo /system && npm install",
            "sh -c 'echo /system; npm install'", "cat /system/build.prop", "cp /system/source ./copy",
            "printf x >/dev/null", "python3 -c 'open(\"/dev/null\", \"w\").write(\"x\")'"
        )
        for (tool in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertEquals("$tool: $command", Verdict.ALLOW, result.verdict)
                assertEquals(PermissionNamespace.CHROOT_GUEST, result.permissionSource?.namespace)
                assertNull(result.sessionGrant)
                assertNull(result.approvalNote)
                assertNull(result.hostWriteRootGeneration)
                assertNull(result.hostWriteRootAuthorityId)
                assertNull(result.rootGeneration)
            }
        }
        for (path in listOf("relative/output", "/etc/guest", "/usr/local/guest", "/var/lib/guest")) {
            val result = fixture.engine.evaluate("writeFile", mapOf(
                "path" to JsonPrimitive(path), "content" to JsonPrimitive("touch /system/probe")
            ), SESSION, fixture.execution())
            assertEquals(path, Verdict.ALLOW, result.verdict)
        }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun chrootPolicy_selectedSafDirectoryIsOrdinaryAtBothSourceAndMountPaths() = runTest {
        val fixture = Fixture()
        val tree = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FNotes"
        val selected = ChrootHostDirectory(tree, ChrootHostMountPolicy.sourceForTree(tree, 10_445), 7, 11, readOnly = false)
        fixture.profile = fixture.profile.copy(chrootHostDirectories = listOf(selected))
        fixture.rootState = RootAccessState(false, 43, "")
        for (directory in listOf(selected.sourcePath, selected.targetPath)) {
            val path = "$directory/note.txt"
            val calls = listOf(
                "writeFile" to mapOf("path" to JsonPrimitive(path), "content" to JsonPrimitive("note")),
                "terminal" to commandArgs("touch '$path'", "terminal"),
                "terminal" to mapOf("action" to JsonPrimitive("send"), "tab_id" to JsonPrimitive("term-1"),
                    "input" to JsonPrimitive("sh /root/build.sh '$path'"))
            )
            for ((tool, args) in calls) {
                val initial = fixture.engine.evaluate(tool, args, SESSION)
                assertEquals(initial, fixture.engine.evaluate(tool, args, SESSION, fixture.execution()))
                assertEquals("$tool: $path", Verdict.ALLOW, initial.verdict)
                assertEquals(PermissionNamespace.CHROOT_GUEST, initial.permissionSource?.namespace)
                assertTrue(initial.hostSystemTargets.isEmpty())
                assertTrue(initial.hostSystemUncertainties.isEmpty())
                assertNull(initial.askTitle)
                assertNull(initial.approvalNote)
                assertNull(initial.sessionGrant)
                assertNull(initial.hostWriteRootGeneration)
                assertNull(initial.hostWriteRootAuthorityId)
            }
        }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun chrootPolicy_hostHintedWritesAndOpaqueCodeStillRequireBoundReview() = runTest {
        val fixture = Fixture()
        val commands = listOf(
            "touch /system/probe", "cp /tmp/input /vendor/probe", "exec 3<>/system/probe",
            "ln /system/source /tmp/link", "echo x >/system/\$NAME", "touch /data/system/\$NAME",
            "cd /system/\$PART && touch probe", "python3 -c 'open(\"/system/probe\", \"w\").write(\"x\")'",
            "node -e 'require(\"fs\").writeFileSync(\"/sys/kernel/probe\", \"x\")'",
            "awk 'BEGIN {print 1 > \"/proc/sys/kernel/probe\"}'", "unknown-program --output=/system/probe",
            "./custom-script /vendor/probe", "sh /root/opaque.sh /system/probe", "python3 build.py /dev/block/boot",
            "sh -c 'echo x >\"\$1\"' sh /system/probe", "sh <<'EOF'\necho x >/system/probe\nEOF",
            "env BASH_ENV=/system/startup bash -c id", "sed 'w /system/probe' input"
        )
        for (tool in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertChrootSessionAsk(result, "$tool: $command")
                assertEquals(42L, result.hostWriteRootGeneration)
                assertEquals("root-authority", result.hostWriteRootAuthorityId)
                assertNull(result.rootGeneration)
                assertNull(result.rootAuthorityId)
            }
        }
        val typed = fixture.engine.evaluate("writeFile", mapOf("path" to JsonPrimitive("/system/\$LITERAL")), SESSION)
        assertChrootSessionAsk(typed, "typed Android path")
        assertEquals(setOf("WRITE:/system/\$LITERAL"), typed.hostSystemTargets)
    }

    @Test fun chrootPolicy_interactiveHostHintsStillAskAndExplicitDenyStillWins() = runTest {
        val fixture = Fixture()
        for (input in listOf("echo x >/system/\$NAME", "touch /sys/probe", "open('/system/probe', 'w')")) {
            val args = mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive(input), "tab_id" to JsonPrimitive("term-1"))
            assertChrootSessionAsk(fixture.engine.evaluate("terminal", args, SESSION), input)
        }
        for ((tool, args, pattern) in listOf(
            Triple("Bash", commandArgs("npm install"), "npm"),
            Triple("terminal", mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("npm install")), "npm"),
            Triple("terminal", mapOf("action" to JsonPrimitive("key"), "key" to JsonPrimitive("enter")), "*")
        )) {
            fixture.effectiveRules = listOf(PermissionRule(tool, pattern, PermissionDecision.DENY))
            coEvery { fixture.grants.isAllowed(any(), any()) } returns true
            assertEquals(tool, Verdict.DENY, fixture.engine.evaluate(tool, args, SESSION).verdict)
        }
    }

    @Test fun chrootPolicy_guestDiagnosticsRemainFrozenAndDoNotPolluteHostWriteApprovalNote() = runTest {
        val fixture = Fixture()
        val args = commandArgs("npm install; touch /system/probe")
        val initial = fixture.engine.evaluate("Bash", args, SESSION)
        val actual = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
        assertChrootSessionAsk(initial, "guest build followed by host write")
        assertEquals(initial, actual)
        assertEquals(setOf("unknown-executable"), initial.ordinaryGuestUncertainties)
        assertTrue(initial.hostSystemUncertainties.isEmpty())
        assertEquals(listOf("WRITE:/system/probe"), fixture.formatArgs[R.string.tool_chroot_system_write_once])
        assertTrue(runCatching { (initial.ordinaryGuestUncertainties as MutableSet<String>).clear() }.isFailure)
    }

    @Test fun reviewFix_terminalSendCaseAndWhitespaceCannotAvoidHostReview() = runTest {
        val fixture = Fixture()
        for (action in listOf("send", "SEND", " send ", "\tSeNd\n")) {
            val args = mapOf(
                "action" to JsonPrimitive(action), "input" to JsonPrimitive("touch /sys/probe"),
                "command" to JsonPrimitive("echo ignored"), "tab_id" to JsonPrimitive("term-1")
            )
            val result = fixture.engine.evaluate("terminal", args, SESSION, fixture.execution())
            assertChrootSessionAsk(result, action)
            assertEquals(setOf("WRITE:/sys/probe"), result.hostSystemTargets)
            assertEquals(42L, result.hostWriteRootGeneration)
            assertEquals("root-authority", result.hostWriteRootAuthorityId)
            val guest = fixture.engine.evaluate("terminal", args + ("input" to JsonPrimitive("npm install")), SESSION, fixture.execution())
            assertEquals(action, Verdict.ALLOW, guest.verdict)
            assertTrue(guest.hostSystemUncertainties.isEmpty())
            assertTrue(guest.ordinaryGuestUncertainties.contains("interactive-input"))
            assertNull(guest.hostWriteRootGeneration)
        }
    }

    @Test fun reviewFix_leadingEnvironmentHostHintsBindCodeReviewButNotPrintedText() = runTest {
        val fixture = Fixture()
        for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
            for (command in listOf(
                "TARGET=/sys/probe sh -c 'echo x >\"\$TARGET\"'",
                "TARGET=/system/probe python3 -c 'import os; open(os.environ[\"TARGET\"], \"w\").write(\"x\")'",
                "TARGET=/vendor/probe sh /root/opaque.sh", "TARGET=/system/probe ./opaque-script"
            )) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertTrue(result.hostSystemUncertainties.isNotEmpty())
                if (tool in setOf("Bash", "terminal")) {
                    assertChrootSessionAsk(result, "$tool: $command")
                    assertEquals(42L, result.hostWriteRootGeneration)
                } else assertHostSessionAsk(result, "$tool: $command")
            }
        }
        for (tool in listOf("Bash", "terminal")) {
            for (command in listOf(
                "TARGET=/system/probe echo ordinary", "TARGET=/system/probe echo x >relative",
                "TARGET=/tmp/probe sh -c 'echo x >\"\$TARGET\"'"
            )) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                assertEquals("$tool: $command", Verdict.ALLOW, result.verdict)
                assertTrue(result.hostSystemUncertainties.isEmpty())
                assertNull(result.hostWriteRootGeneration)
            }
        }
    }

    @Test fun reviewFix_hereDocumentReviewUsesOnlyItsOwnBodyWhileHostChannelsStayStrict() = runTest {
        val fixture = Fixture()
        val cases = listOf(
            "echo /system; python3 <<'EOF'\nprint(1)\nEOF" to false,
            "cat <<'TEXT'; python3 <<'CODE'\n/system/probe\nTEXT\nprint(1)\nCODE" to false,
            "python3 <<'CODE'; cat <<'TEXT'\nprint(1)\nCODE\n/system/probe\nTEXT" to false,
            "cat <<'TEXT'; sh <<'CODE'\nordinary data\nTEXT\necho x >/system/probe\nCODE" to true,
            "python3 <<'EOF'\nopen('/system/probe', 'w')\nEOF" to true
        )
        for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
            for ((command, hostHinted) in cases) {
                val result = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION, fixture.execution())
                if (hostHinted || tool in setOf("Root", "Shizuku")) {
                    if (tool in setOf("Root", "Shizuku")) assertHostSessionAsk(result, "$tool: $command")
                    else assertChrootSessionAsk(result, "$tool: $command")
                    assertTrue(result.hostSystemUncertainties.isNotEmpty())
                } else {
                    assertEquals("$tool: $command", Verdict.ALLOW, result.verdict)
                    assertTrue(result.hostSystemUncertainties.isEmpty())
                    assertTrue(result.ordinaryGuestUncertainties.isNotEmpty())
                    assertNull(result.hostWriteRootGeneration)
                }
            }
        }
    }

    @Test fun readWritePolicyRegression_hostChannelsShareCapturedKeyAcrossWritesAndUnknownCommands() = runTest {
        for (tool in listOf("Root", "Shizuku")) {
            val fixture = Fixture()
            val capturedKeys = mutableListOf<String>()
            coEvery { fixture.grants.isAllowed(SESSION, capture(capturedKeys)) } returns false
            val commands = listOf("touch /sys/probe-one", "printf value > /proc/sys/kernel/hostname", "sh /root/opaque-script.sh")
            val keys = commands.map { command ->
                assertHostSessionAsk(fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION), "$tool: $command")
            }
            assertEquals("one lookup per source approval", keys, capturedKeys)
            assertEquals("commands and targets do not split a source-wide grant", 1, keys.toSet().size)
            val key = keys.first()
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            for (command in listOf("touch /sys/probe-two", "printf next > /proc/sys/kernel/domainname", "sh /root/another-opaque-script.sh")) {
                val allowed = fixture.engine.evaluate(tool, commandArgs(command, tool), SESSION)
                assertEquals("$tool: $command", Verdict.ALLOW, allowed.verdict)
                assertNull(allowed.sessionGrant)
                assertFalse(allowed.channelUnavailable)
            }
        }
    }

    @Test fun chrootPolicy_sourceGrantCoversNewCommandsTargetsAndUncertaintyWithFreshProof() = runTest {
        val fixture = Fixture()
        for (tool in listOf("Bash", "terminal", "writeFile", "editFile", "generateImage")) {
            val cases = when (tool) {
                "Bash", "terminal" -> listOf(
                    "touch /sys/probe-one", "touch /sys/probe-two",
                    "npm install; cat /system/build.prop; sh /root/opaque-script.sh /system/probe"
                ).map { commandArgs(it, tool) }
                else -> listOf("/sys/probe-one", "/sys/probe-two").map { path ->
                    mapOf((if (tool == "generateImage") "output_path" else "path") to JsonPrimitive(path))
                }
            }
            val reviews = cases.map { args -> fixture.engine.evaluate(tool, args, SESSION) }
            val key = reviews.map { assertChrootSessionAsk(it, tool) }.distinct().single()
            if (tool in setOf("Bash", "terminal")) {
                assertEquals(setOf("READ:/system/build.prop"), reviews.last().hostSystemTargets)
                assertTrue(reviews.last().hostSystemUncertainties.isNotEmpty())
                assertTrue(reviews.last().ordinaryGuestUncertainties.isNotEmpty())
            }
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            for ((args, reviewed) in cases.zip(reviews).drop(1)) {
                val allowed = fixture.engine.evaluate(tool, args, SESSION)
                assertEquals(tool, reviewed.copy(verdict = Verdict.ALLOW, sessionGrant = null, approvalNote = null, askTitle = null), allowed)
                assertEquals(allowed, fixture.engine.evaluate(tool, args, SESSION, fixture.execution()))
            }
        }
        coVerify(exactly = 0) { fixture.grants.allow(any(), any()) }
    }

    @Test fun readWritePolicyRegression_scopeKeyIsHashedAndNeverContainsCommandOrTargetSecrets() = runTest {
        val fixture = Fixture()
        val secret = "private-command-marker-not-a-source-field"
        val result = fixture.engine.evaluate("Root", commandArgs("printf '$secret' > /sys/private-target-marker"), SESSION)
        val key = assertHostSessionAsk(result, "secret-bearing command")
        assertFalse(key.contains(secret))
        assertFalse(key.contains("private-target-marker"))
        assertFalse(key.contains("root-authority"))
        assertTrue("scope material is a hash, not concatenated identifiers", key.removePrefix(HOST_WRITE_PREFIX).matches(Regex("[0-9a-fA-F]{64}")))
    }

    @Test fun readWritePolicyRegression_differentToolsAndSessionsDoNotInheritSourceGrant() = runTest {
        val fixture = Fixture()
        val rootKey = assertHostSessionAsk(fixture.engine.evaluate("Root", commandArgs("touch /sys/probe"), SESSION), "Root")
        coEvery { fixture.grants.isAllowed(SESSION, rootKey) } returns true
        assertEquals(Verdict.ALLOW, fixture.engine.evaluate("Root", commandArgs("touch /sys/next"), SESSION).verdict)
        assertHostSessionAsk(fixture.engine.evaluate("Root", commandArgs("touch /sys/next"), "another-session"), "another session")
        val shizukuKey = assertHostSessionAsk(fixture.engine.evaluate("Shizuku", commandArgs("touch /sys/probe"), SESSION), "Shizuku")
        assertNotEquals(rootKey, shizukuKey)
        val keys = mutableSetOf(rootKey, shizukuKey)
        for ((tool, args) in listOf(
            "Bash" to commandArgs("touch /sys/probe"), "terminal" to commandArgs("touch /sys/probe", "terminal"),
            "writeFile" to mapOf("path" to JsonPrimitive("/sys/probe")), "editFile" to mapOf("path" to JsonPrimitive("/sys/probe"))
        )) {
            val key = assertChrootSessionAsk(fixture.engine.evaluate(tool, args, SESSION), tool)
            assertTrue(tool, keys.add(key))
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            assertEquals(Verdict.ALLOW, fixture.engine.evaluate(tool, args, SESSION).verdict)
            val other = fixture.engine.evaluate(tool, args + ("sessionId" to JsonPrimitive(SESSION)), "another-session")
            assertNotEquals(key, assertChrootSessionAsk(other, "other session for $tool"))
        }
    }

    @Test fun readWritePolicyRegression_rootGenerationAndAuthorityChangesRequireFreshGrant() = runTest {
        val mutations: List<Pair<String, (RootAccessState) -> RootAccessState>> = listOf(
            "generation" to { state -> state.copy(generation = state.generation + 1) },
            "authority" to { state -> state.copy(authorityId = "replacement-authority") }
        )
        for ((label, mutate) in mutations) {
            val fixture = Fixture()
            val key = assertHostSessionAsk(fixture.engine.evaluate("Root", commandArgs("touch /sys/probe"), SESSION), "before $label")
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            fixture.rootState = mutate(fixture.rootState)
            val changedKey = assertHostSessionAsk(fixture.engine.evaluate("Root", commandArgs("touch /sys/next"), SESSION), "after $label")
            assertNotEquals(label, key, changedKey)
        }
    }

    @Test fun readWritePolicyRegression_shizukuUidAndConnectionChangesRequireFreshGrant() = runTest {
        for (identity in listOf(ShizukuIdentity(0, "shell-connection"), ShizukuIdentity(2000, "replacement-connection"))) {
            val fixture = Fixture()
            val key = assertHostSessionAsk(fixture.engine.evaluate("Shizuku", commandArgs("touch /sys/probe"), SESSION), "original Shizuku")
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            fixture.shizukuIdentity = identity
            val changedKey = assertHostSessionAsk(fixture.engine.evaluate("Shizuku", commandArgs("touch /sys/next"), SESSION), "changed Shizuku")
            assertNotEquals(key, changedKey)
        }
    }

    @Test fun readWritePolicyRegression_chrootProfileRevisionsInstanceAndModeAbaChangeTheApprovalSource() = runTest {
        val mutations: List<Pair<String, Fixture.() -> Unit>> = listOf(
            "selection revision" to { selection += 2 },
            "configuration revision" to { configuration++ },
            "profile identity" to { profile = profile.copy(id = "another-profile") },
            "instance identity" to { profile = profile.copy(chrootInstance = ChrootInstance("89abcdef0123456789abcdef", 10, 20, 30)) },
            "instance device" to { profile = profile.copy(chrootInstance = ChrootInstance(INSTANCE_ID, 11, 20, 30)) },
            "instance inode" to { profile = profile.copy(chrootInstance = ChrootInstance(INSTANCE_ID, 10, 21, 30)) },
            "install generation" to { profile = profile.copy(chrootInstance = ChrootInstance(INSTANCE_ID, 10, 20, 31)) },
            "mode ABA" to { mode.setMode(ExecutionMode.REMOTE_SSH); mode.setMode(ExecutionMode.LOCAL_PROOT) }
        )
        for ((label, mutate) in mutations) {
            val fixture = Fixture()
            val args = commandArgs("touch /sys/probe")
            val before = fixture.engine.evaluate("Bash", args, SESSION)
            val key = assertChrootSessionAsk(before, "before $label")
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            fixture.mutate()
            val after = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
            assertNotEquals(label, key, assertChrootSessionAsk(after, "after $label"))
            assertNotEquals(label, before.permissionSource, after.permissionSource)
            assertEquals(label, before.hostSystemTargets, after.hostSystemTargets)
            coVerify(exactly = 2) { fixture.grants.isAllowed(SESSION, any()) }
        }
    }

    @Test fun readWritePolicyRegression_chrootHostWritesAlsoBindCurrentRootGenerationAndAuthority() = runTest {
        for (state in listOf(RootAccessState(true, 43, "root-authority"), RootAccessState(true, 42, "replacement-authority"))) {
            val fixture = Fixture()
            val args = commandArgs("touch /sys/probe")
            val before = fixture.engine.evaluate("Bash", args, SESSION)
            val key = assertChrootSessionAsk(before, "original CHROOT authority")
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            fixture.rootState = state
            val after = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
            assertNotEquals(key, assertChrootSessionAsk(after, "changed CHROOT authority"))
            assertEquals(42L, before.hostWriteRootGeneration)
            assertEquals("root-authority", before.hostWriteRootAuthorityId)
            assertEquals(state.generation, after.hostWriteRootGeneration)
            assertEquals(state.authorityId, after.hostWriteRootAuthorityId)
            assertEquals(before.permissionSource, after.permissionSource)
            coVerify(exactly = 2) { fixture.grants.isAllowed(SESSION, any()) }
        }
    }

    @Test fun readWritePolicyRegression_chrootRootOffOnRequiresFreshGrantBoundToNewGeneration() = runTest {
        val fixture = Fixture()
        val before = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION)
        val key = assertChrootSessionAsk(before, "before Root off")
        coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
        assertEquals(42L, before.hostWriteRootGeneration)
        fixture.rootState = RootAccessState(false, 43, "root-authority")
        val disabled = fixture.engine.evaluate("Bash", commandArgs("touch /sys/next"), SESSION)
        assertEquals(Verdict.DENY, disabled.verdict)
        assertTrue(disabled.channelUnavailable)
        assertNull(disabled.sessionGrant)
        fixture.rootState = RootAccessState(true, 44, "root-authority")
        val after = fixture.engine.evaluate("Bash", commandArgs("sh /root/opaque-script.sh /system/probe"), SESSION)
        assertNotEquals(key, assertChrootSessionAsk(after, "after Root on"))
        assertEquals(44L, after.hostWriteRootGeneration)
        assertEquals(before.hostWriteRootAuthorityId, after.hostWriteRootAuthorityId)
        assertTrue(after.hostSystemUncertainties.isNotEmpty())
        coVerify(exactly = 2) { fixture.grants.isAllowed(SESSION, any()) }
    }

    @Test fun readWritePolicyRegression_trueHostSourcesDoNotChangeWhenGuestSelectionChanges() = runTest {
        for (tool in listOf("Root", "Shizuku")) {
            val fixture = Fixture()
            val key = assertHostSessionAsk(fixture.engine.evaluate(tool, commandArgs("touch /sys/probe", tool), SESSION), "original $tool")
            fixture.selection += 2
            fixture.configuration++
            fixture.profile = ContainerProfile.BUILTIN_ALPINE
            fixture.mode.setMode(ExecutionMode.REMOTE_SSH)
            val changedWorkspaceKey = assertHostSessionAsk(fixture.engine.evaluate(tool, commandArgs("touch /sys/next", tool), SESSION), "same host $tool")
            assertEquals(key, changedWorkspaceKey)
            coVerify(exactly = 0) { fixture.directoryReader.read(any()) }
            coVerify(exactly = 0) { fixture.settings.captureProfileSnapshot() }
            verify(exactly = 0) { fixture.settings.checkProfileSnapshot(any()) }
        }
    }

    @Test fun readWritePolicyRegression_explicitDenyPrecedesAnyBroadGrantAndAuthorityLookup() = runTest {
        for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
            for (pattern in listOf("*", "touch")) {
                val fixture = Fixture()
                fixture.effectiveRules = listOf(PermissionRule(tool, pattern, PermissionDecision.DENY))
                coEvery { fixture.grants.isAllowed(any(), any()) } returns true
                val result = fixture.engine.evaluate(tool, commandArgs("touch /sys/probe", tool), SESSION)
                assertEquals("$tool: $pattern", Verdict.DENY, result.verdict)
                assertFalse(result.channelUnavailable)
                assertNull(result.sessionGrant)
                coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
                coVerify(exactly = 0) { fixture.directoryReader.read(any()) }
                coVerify(exactly = 0) { fixture.root.accessSnapshot() }
                verify(exactly = 0) { fixture.shizuku.accessSnapshot() }
            }
        }
        val fixture = Fixture()
        fixture.effectiveRules = listOf(PermissionRule("writeFile", "*", PermissionDecision.DENY))
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        assertEquals(Verdict.DENY, fixture.engine.evaluate("writeFile", mapOf("path" to JsonPrimitive("/sys/probe")), SESSION).verdict)
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_readonlyAllowAndBroadGrantNeverBypassRealHostAuthority() = runTest {
        for (state in listOf(RootAccessState(false, 43, "root-authority"), RootAccessState(true, 44, ""), RootAccessState(true, 44, " \t"))) {
            val fixture = Fixture()
            fixture.rootState = state
            coEvery { fixture.grants.isAllowed(any(), any()) } returns true
            for (command in listOf("cat /system/build.prop", "touch /sys/probe", "sh /root/opaque-script.sh")) {
                val result = fixture.engine.evaluate("Root", commandArgs(command), SESSION)
                assertEquals(command, Verdict.DENY, result.verdict)
                assertTrue(result.channelUnavailable)
                assertNull(result.sessionGrant)
            }
            coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        }
        val fixture = Fixture()
        fixture.shizukuIdentity = null
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        for (command in listOf("cat /system/build.prop", "touch /sys/probe", "sh /root/opaque-script.sh")) {
            val result = fixture.engine.evaluate("Shizuku", commandArgs(command), SESSION)
            assertEquals(command, Verdict.DENY, result.verdict)
            assertTrue(result.channelUnavailable)
            assertNull(result.shizukuIdentity)
        }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_chrootHostWritesAndHostLinkedUnknownRejectUnavailableRootBeforeGrant() = runTest {
        for (state in listOf(RootAccessState(false, 43, "root-authority"), RootAccessState(true, 44, ""))) {
            val fixture = Fixture()
            fixture.rootState = state
            coEvery { fixture.grants.isAllowed(any(), any()) } returns true
            for (command in listOf("touch /sys/probe", "sh /root/opaque-script.sh /system/probe", "echo x >/system/\$NAME")) {
                val result = fixture.engine.evaluate("Bash", commandArgs(command), SESSION)
                assertEquals(command, Verdict.DENY, result.verdict)
                assertTrue(result.channelUnavailable)
                assertNull(result.sessionGrant)
                assertNull(result.rootGeneration)
                assertNull(result.rootAuthorityId)
            }
            coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        }
    }

    @Test fun readWritePolicyRegression_provenGuestOperationsRemainIndependentOfRootAccess() = runTest {
        val fixture = Fixture()
        fixture.rootState = RootAccessState(false, 43, "")
        for (command in listOf("id", "cat /etc/passwd", "touch /usr/bin/guest-probe", "rm -rf /etc/guest-probe")) {
            val result = fixture.engine.evaluate("Bash", commandArgs(command), SESSION)
            assertEquals(command, Verdict.ALLOW, result.verdict)
            assertTrue(result.hostSystemTargets.isEmpty())
            assertNull(result.sessionGrant)
        }
        val typedGuest = fixture.engine.evaluate("writeFile", mapOf(
            "path" to JsonPrimitive("/etc/guest-probe"), "content" to JsonPrimitive("/sys/this-is-only-content")
        ), SESSION)
        assertEquals(Verdict.ALLOW, typedGuest.verdict)
        assertTrue(typedGuest.hostSystemTargets.isEmpty())
        coVerify(exactly = 0) { fixture.directoryReader.read(any()) }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_absentSessionCannotAcquireOrUseBroadScopeGrant() = runTest {
        val fixture = Fixture()
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        for (session in listOf(null, "", "  ")) {
            for (tool in listOf("Root", "Shizuku", "Bash", "terminal")) {
                val result = fixture.engine.evaluate(tool, commandArgs("touch /sys/probe", tool), session)
                assertEquals("$tool session=$session", Verdict.ASK, result.verdict)
                assertNull(result.sessionGrant)
            }
        }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_legacyExactAndChannelGrantsNeverAuthorizeNewHostScope() = runTest {
        val fixture = Fixture()
        val command = "touch /sys/probe"
        val legacy = setOf("root:$command", "elevate:$command", "tool:Root", "tool:Shizuku", "tool:Shizuku:2000:shell-connection")
        val capturedKeys = mutableListOf<String>()
        coEvery { fixture.grants.isAllowed(SESSION, capture(capturedKeys)) } answers { secondArg<String>() in legacy }
        val hostKeys = listOf("Root", "Shizuku").map { tool ->
            assertHostSessionAsk(fixture.engine.evaluate(tool, commandArgs(command, tool) + ("elevate" to JsonPrimitive(true)), SESSION), tool)
        }
        val chrootKeys = listOf("Bash", "terminal").map { tool ->
            assertChrootSessionAsk(fixture.engine.evaluate(tool, commandArgs(command, tool) + ("elevate" to JsonPrimitive(true)), SESSION), tool)
        }
        assertEquals(hostKeys + chrootKeys, capturedKeys)
        assertTrue(capturedKeys.all { it.startsWith(HOST_WRITE_PREFIX) && it !in legacy })
    }

    @Test fun readWritePolicyRegression_initialAndActualChrootWriteAssessmentsRetainEqualFrozenProof() = runTest {
        val fixture = Fixture()
        val args = commandArgs("cat /system/build.prop; touch /sys/probe; sh /root/opaque-script.sh /system/probe")
        val initial = fixture.engine.evaluate("Bash", args, SESSION)
        val actual = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
        assertEquals(initial, actual)
        for (result in listOf(initial, actual)) {
            assertChrootSessionAsk(result, "CHROOT proof")
            assertEquals(fixture.workspaceSelections.value.id, result.permissionSource?.workspaceSelectionId)
            assertEquals(fixture.profile.chrootInstance, result.permissionSource?.chrootInstance)
            assertEquals(42L, result.hostWriteRootGeneration)
            assertEquals("root-authority", result.hostWriteRootAuthorityId)
            assertEquals(setOf("READ:/system/build.prop", "WRITE:/sys/probe"), result.hostSystemTargets)
            assertEquals(setOf("opaque-shell-input"), result.hostSystemUncertainties)
            assertTrue(runCatching { (result.hostSystemTargets as MutableSet<String>).clear() }.isFailure)
            assertTrue(runCatching { (result.hostSystemUncertainties as MutableSet<String>).clear() }.isFailure)
        }
        assertEquals(listOf("WRITE:/sys/probe\nopaque-shell-input"), fixture.formatArgs[R.string.tool_chroot_system_uncertain_once])
        coVerify(exactly = 2) { fixture.grants.isAllowed(SESSION, requireNotNull(initial.sessionGrant)) }
    }

    @Test fun readWritePolicyRegression_chrootProofFreezesWorkspacePathAndAuthorityAsDistinctFields() = runTest {
        val fixture = Fixture()
        var livePath = "/root/workspace/a:b"
        val workspace = mockk<Workspace> {
            every { path } answers { livePath }
            every { available } returns true
            every { type } returns WorkspaceType.INTERNAL
        }
        fixture.workspaceSelections.value = WorkspaceRepository.Selection(workspace)
        fixture.rootState = fixture.rootState.copy(authorityId = "c")
        val args = commandArgs("touch /sys/probe")
        val first = fixture.engine.evaluate("Bash", args, SESSION)
        val key = assertChrootSessionAsk(first, "colon in workspace path")
        coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
        livePath = "/root/workspace/a"
        val newPath = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
        assertNotEquals(key, assertChrootSessionAsk(newPath, "path changed in the same selection"))
        fixture.rootState = fixture.rootState.copy(authorityId = "b:c")
        val second = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
        assertNotEquals(key, assertChrootSessionAsk(second, "colon in authority"))
        assertEquals(first.permissionSource?.workspaceSelectionId, second.permissionSource?.workspaceSelectionId)
        assertEquals("/root/workspace/a:b", first.permissionSource?.workspacePath)
        assertEquals("c", first.hostWriteRootAuthorityId)
        assertEquals("/root/workspace/a", second.permissionSource?.workspacePath)
        assertEquals("b:c", second.hostWriteRootAuthorityId)
        coVerify(exactly = 3) { fixture.grants.isAllowed(SESSION, any()) }
    }

    @Test fun readWritePolicyRegression_knownWriteApprovalNoteNeverAsksForReadEvidence() = runTest {
        val fixture = Fixture()
        val result = fixture.engine.evaluate("Root", commandArgs("cat /system/build.prop; touch /sys/probe"), SESSION)
        assertHostSessionAsk(result, "read and write evidence")
        assertTrue(result.hostSystemUncertainties.isEmpty())
        assertEquals("resource:${R.string.tool_host_system_file_confirmation_reason}", result.approvalNote)
        assertEquals(listOf("WRITE:/sys/probe"), fixture.formatArgs[R.string.tool_host_system_file_confirmation_reason])
        assertTrue(result.hostSystemTargets.contains("READ:/system/build.prop"))
    }

    @Test fun readWritePolicyRegression_chrootWorkspaceSelectionAbaChangesTheApprovalSource() = runTest {
        val fixture = Fixture()
        val original = fixture.workspaceSelections.value
        val first = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION)
        val key = assertChrootSessionAsk(first, "original workspace selection")
        coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
        assertEquals(original.id, first.permissionSource?.workspaceSelectionId)
        fixture.workspaceSelections.value = WorkspaceRepository.Selection(Workspace("other", "/root/workspace/other"))
        fixture.workspaceSelections.value = WorkspaceRepository.Selection(original.workspace)
        val changed = fixture.engine.evaluate("Bash", commandArgs("sh /root/opaque-script.sh /system/probe"), SESSION)
        assertNotEquals(key, assertChrootSessionAsk(changed, "workspace selection ABA"))
        assertEquals(first.permissionSource?.workspacePath, changed.permissionSource?.workspacePath)
        assertEquals(fixture.workspaceSelections.value.id, changed.permissionSource?.workspaceSelectionId)
        assertNotEquals(first.permissionSource?.workspaceSelectionId, changed.permissionSource?.workspaceSelectionId)
        coVerify(exactly = 2) { fixture.grants.isAllowed(SESSION, any()) }
    }

    @Test fun chrootPolicy_replacedDirectoryNeedsFreshGrantDespiteUnchangedSelectionAndPath() = runTest {
        for (replacement in listOf(ChrootFileIdentity(102, 202), ChrootFileIdentity(101, 203))) {
            val fixture = Fixture()
            val args = commandArgs("touch /sys/probe")
            val first = fixture.engine.evaluate("Bash", args, SESSION)
            val key = assertChrootSessionAsk(first, "original directory")
            val original = requireNotNull(first.permissionSource)
            assertEquals(fixture.directoryIdentity, original.workspaceIdentity)
            coEvery { fixture.grants.isAllowed(SESSION, key) } returns true
            val allowed = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
            assertEquals(Verdict.ALLOW, allowed.verdict)
            assertEquals(original, allowed.permissionSource)

            fixture.directoryIdentity = replacement
            val changed = fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
            assertNotEquals(key, assertChrootSessionAsk(changed, "replacement directory"))
            assertEquals(original.copy(workspaceIdentity = replacement), changed.permissionSource)
            assertNotEquals(original.workspaceIdentity, changed.permissionSource?.workspaceIdentity)
        }
    }

    @Test fun chrootPolicy_unverifiableDirectoryCannotConsultOrOfferASessionGrant() = runTest {
        val fixture = Fixture()
        fixture.directoryIdentity = null
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        val result = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION, fixture.execution())
        assertWriteAsk(result, "unavailable workspace identity")
        assertNull(result.sessionGrant)
        assertNull(result.permissionSource?.workspaceIdentity)
        assertEquals(42L, result.hostWriteRootGeneration)
        coVerify(exactly = 1) { fixture.directoryReader.read("/root/workspace/project") }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun chrootPolicy_directoryChangeDuringGrantLookupCannotReturnAllow() = runTest {
        for (after in listOf(null, ChrootFileIdentity(101, 203))) {
            val fixture = Fixture()
            val args = commandArgs("touch /sys/probe")
            val initial = fixture.engine.evaluate("Bash", args, SESSION)
            val key = assertChrootSessionAsk(initial, "initial directory")
            coEvery { fixture.grants.isAllowed(SESSION, key) } answers { fixture.directoryIdentity = after; true }
            assertTrue(runCatching {
                fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
            }.exceptionOrNull() is CancellationException)
            coVerify(exactly = 0) { fixture.grants.allow(any(), any()) }
        }
    }

    @Test fun readWritePolicyRegression_chrootWorkspaceChangeDuringCaptureRejectsTornSource() = runTest {
        val fixture = Fixture()
        coEvery { fixture.settings.captureProfileSnapshot() } answers {
            val original = fixture.workspaceSelections.value
            fixture.workspaceSelections.value = WorkspaceRepository.Selection(Workspace("other", "/root/workspace/other"))
            fixture.workspaceSelections.value = WorkspaceRepository.Selection(original.workspace)
            fixture.snapshot()
        }
        assertTrue(runCatching {
            fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION)
        }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_profileOrWorkspaceChangeDuringRootLookupRejectsTornApproval() = runTest {
        for (changeProfile in listOf(false, true)) {
            val fixture = Fixture()
            coEvery { fixture.root.accessSnapshot() } answers {
                if (changeProfile) fixture.configuration++ else {
                    fixture.workspaceSelections.value = WorkspaceRepository.Selection(fixture.workspaceSelections.value.workspace)
                }
                fixture.rootState
            }
            assertTrue(runCatching {
                fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION)
            }.exceptionOrNull() is CancellationException)
            coVerify(exactly = 1) { fixture.root.accessSnapshot() }
            coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        }
    }

    @Test fun chrootPolicy_sourceChangeDuringGrantLookupCannotReturnAllow() = runTest {
        val fixture = Fixture()
        val args = commandArgs("touch /sys/probe")
        val key = assertChrootSessionAsk(fixture.engine.evaluate("Bash", args, SESSION), "initial scope")
        coEvery { fixture.grants.isAllowed(SESSION, key) } answers {
            fixture.workspaceSelections.value = WorkspaceRepository.Selection(fixture.workspaceSelections.value.workspace)
            true
        }
        assertTrue(runCatching {
            fixture.engine.evaluate("Bash", args, SESSION, fixture.execution())
        }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { fixture.grants.allow(any(), any()) }
    }

    @Test fun readWritePolicyRegression_frozenWorkspaceCannotBeReplacedWithCurrentSelection() = runTest {
        val fixture = Fixture()
        val frozen = fixture.execution()
        fixture.workspaceSelections.value = WorkspaceRepository.Selection(Workspace("other", "/root/workspace/other"))
        assertTrue(runCatching {
            fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION, frozen)
        }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun chrootPolicy_invalidNonblankInstanceIdWithValidMetadataOffersOnlyOnce() = runTest {
        for (id in listOf(INSTANCE_ID.dropLast(1), INSTANCE_ID.uppercase(), INSTANCE_ID.dropLast(1) + "g")) {
            val fixture = Fixture()
            fixture.profile = fixture.profile.copy(chrootInstance = requireNotNull(fixture.profile.chrootInstance).copy(id = id))
            coEvery { fixture.grants.isAllowed(any(), any()) } returns true
            val result = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION, fixture.execution())
            assertWriteAsk(result, id)
            assertEquals(id, result.permissionSource?.chrootInstance?.id)
            assertNull(result.sessionGrant)
            assertEquals(42L, result.hostWriteRootGeneration)
            coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        }
    }

    @Test fun readWritePolicyRegression_incompleteChrootScopeOffersOnlyOnceWithoutGrantLookup() = runTest {
        val missingWorkspace = Fixture(includeWorkspace = false)
        val missingInstances = listOf(null, ChrootInstance(" ", 1, 2, 3), ChrootInstance(INSTANCE_ID, 0, 2, 3),
            ChrootInstance(INSTANCE_ID, 1, 0, 3), ChrootInstance(INSTANCE_ID, 1, 2, 0)).map { instance ->
            Fixture().also { it.profile = it.profile.copy(chrootInstance = instance) }
        }
        val missingPaths = listOf(null, Workspace("blank", " "), Workspace("offline", "/project", available = false),
            Workspace("plugin", "/project", WorkspaceType.PLUGIN), Workspace("remote", "/project", WorkspaceType.REMOTE)).map { workspace ->
            Fixture().also { it.workspaceSelections.value = WorkspaceRepository.Selection(workspace) }
        }
        for (fixture in missingInstances + missingPaths + missingWorkspace) {
            coEvery { fixture.grants.isAllowed(any(), any()) } returns true
            val result = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION)
            assertEquals(Verdict.ASK, result.verdict)
            assertNull(result.sessionGrant)
            assertEquals(42L, result.hostWriteRootGeneration)
            assertFalse(result.channelUnavailable)
            coVerify(exactly = 0) { fixture.directoryReader.read(any()) }
            coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
        }
        val fixture = Fixture()
        coEvery { fixture.grants.isAllowed(any(), any()) } returns true
        val noFrozenWorkspace = fixture.engine.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION, fixture.execution(includeFrozenWorkspace = false))
        assertEquals(Verdict.ASK, noFrozenWorkspace.verdict)
        assertNull(noFrozenWorkspace.sessionGrant)
        for ((mode, settings) in listOf(fixture.mode to null, null to fixture.settings)) {
            val incomplete = ToolPermissionPolicyEngine(fixture.rules, fixture.grants, fixture.context, fixture.root, fixture.shizuku,
                mode, settings, fixture.workspaces)
            val result = incomplete.evaluate("Bash", commandArgs("touch /sys/probe"), SESSION, fixture.execution())
            assertEquals(Verdict.ASK, result.verdict)
            assertNull(result.sessionGrant)
            assertEquals(42L, result.hostWriteRootGeneration)
        }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_uncertaintyEvidenceIsFrozenAndApprovalNoteExcludesReadTargets() = runTest {
        val fixture = Fixture()
        val result = fixture.engine.evaluate("Root", commandArgs("cat /system/build.prop; sh /root/opaque-script.sh"), SESSION)
        assertHostSessionAsk(result, "unknown script with read evidence")
        assertTrue(result.hostSystemUncertainties.isNotEmpty())
        val frozen = result.hostSystemUncertainties.toSet()
        assertTrue(runCatching {
            @Suppress("UNCHECKED_CAST")
            (result.hostSystemUncertainties as MutableSet<String>).add("injected-uncertainty")
        }.isFailure)
        assertEquals(frozen, result.hostSystemUncertainties)
        assertEquals("resource:${R.string.tool_host_system_file_uncertain_reason}", result.approvalNote)
        val noteEvidence = fixture.formatArgs[R.string.tool_host_system_file_uncertain_reason].orEmpty().joinToString()
        assertTrue(noteEvidence.isNotBlank())
        assertFalse(noteEvidence.contains("READ:/system/build.prop"))
        assertTrue(result.hostSystemTargets.contains("READ:/system/build.prop"))
    }

    @Test fun chrootPolicy_pluginReviewKeepsItsOwnSourceAndReasonWhenAChrootProfileIsSelected() = runTest {
        val fixture = Fixture()
        val identity = Any()
        val checkSource = {}
        coEvery { fixture.rules.loadEffectiveForPlugin(null, null, identity, checkSource, true) } returns emptyList()
        val result = fixture.engine.evaluatePlugin("Bash", JsonObject(commandArgs("sudo id")), SESSION, null, identity, checkSource, true)
        assertEquals(Verdict.ASK, result.verdict)
        assertEquals(PermissionNamespace.PLUGIN, result.permissionSource?.namespace)
        assertTrue(result.permissionSource?.pluginSourceIdentity === identity)
        assertEquals("resource:${R.string.tool_root_confirmation_reason}", result.approvalNote)
        assertNull(result.hostWriteRootGeneration)
        assertNull(result.hostWriteRootAuthorityId)
        assertNull(result.sessionGrant)
        coVerify(exactly = 0) { fixture.settings.captureProfileSnapshot() }
        coVerify(exactly = 0) { fixture.root.accessSnapshot() }
        coVerify(exactly = 0) { fixture.grants.isAllowed(any(), any()) }
    }

    @Test fun readWritePolicyRegression_hostTargetEvidenceIsFrozen() = runTest {
        val fixture = Fixture()
        val result = fixture.engine.evaluate("Root", commandArgs("touch /sys/probe"), SESSION)
        assertEquals(setOf("WRITE:/sys/probe"), result.hostSystemTargets)
        assertTrue(runCatching {
            @Suppress("UNCHECKED_CAST")
            (result.hostSystemTargets as MutableSet<String>).add("WRITE:/sys/injected")
        }.isFailure)
        assertEquals(setOf("WRITE:/sys/probe"), result.hostSystemTargets)
    }
}
