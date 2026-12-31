package com.aicode.feature.agent.domain.permission

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.model.WorkspaceType
import kotlinx.coroutines.flow.MutableStateFlow
import com.aicode.feature.agent.domain.root.RootCommandManager
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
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

class ToolPermissionPolicyEngineTest {

    private val formatArgs = mutableMapOf<Int, List<String>>()
    private val rootManager = mockk<RootCommandManager> {
        coEvery { accessSnapshot() } returns RootAccessState(false, 0)
    }
    private val shizukuManager = mockk<ShizukuManager> {
        every { accessSnapshot() } returns ShizukuIdentity(2000, "shell-connection")
    }
    private val grants = mockk<SessionPermissionGrantRepository> {
        coEvery { isAllowed(any(), any()) } returns false
    }
    private val context = mockk<Context> {
        every { getString(any()) } answers { "resource:${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers {
            formatArgs[firstArg<Int>()] = secondArg<Array<Any?>>().map { it.toString() }
            "resource:${firstArg<Int>()}"
        }
    }

    private val modes = ExecutionModeHolder()
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("work", "/work")))
    private val workspaces = mockk<WorkspaceRepository> { every { selection } returns this@ToolPermissionPolicyEngineTest.selection }
    private val profiles = mockk<ContainerSettingsRepository> {
        coEvery { captureProfileSnapshot() } returns ContainerProfileSnapshot(ContainerProfile.BUILTIN_ID, ContainerProfile.BUILTIN_ID,
            listOf(ContainerProfile.BUILTIN_ALPINE), 1, 1, Any())
        every { checkProfileSnapshot(any()) } returns Unit
    }

    private fun engine(vararg rules: PermissionRule): ToolPermissionPolicyEngine {
        val repository = mockk<PermissionRulesRepository> {
            coEvery { loadEffectiveForCurrentProject() } returns rules.toList()
        }
        return ToolPermissionPolicyEngine(repository, grants, context, rootManager, shizukuManager, modes, profiles, workspaces)
    }

    @Test fun engineeringToolsCheckTheirOwnAndUnderlyingDenials() = runTest {
        val deny = PermissionDecision.DENY
        val task = mapOf("task" to JsonPrimitive(":app:testDebugUnitTest"))
        for (pattern in listOf("*", "./gradlew", "gradlew :app:testDebugUnitTest")) {
            val policy = engine(PermissionRule("Bash", pattern, deny))
            assertEquals(Verdict.DENY, policy.evaluate("runTests", task).verdict)
        }
        assertEquals(Verdict.DENY, engine(PermissionRule("runTests", "*", deny)).evaluate("runTests", task).verdict)
        val git = engine(PermissionRule("Bash", "git diff --cached", deny))
        assertEquals(Verdict.DENY, git.evaluate("gitDiff", mapOf("staged" to JsonPrimitive(true))).verdict)
        assertEquals(Verdict.DENY, engine().evaluate("runTests", commandArgs("echo bad")).verdict)
        val edits = engine(PermissionRule("editFile", "*", deny))
        for (name in listOf("batchEdit", "structuredEdit", "renameSymbol")) {
            assertEquals(Verdict.DENY, edits.evaluate(name, emptyMap()).verdict)
        }
    }

    private fun commandArgs(
        command: String,
        toolName: String = "Bash",
        elevate: Boolean = false
    ): Map<String, JsonElement> = buildMap {
        put("command", JsonPrimitive(command))
        if (toolName == "terminal") put("action", JsonPrimitive("start"))
        if (elevate) put("elevate", JsonPrimitive(true))
    }

    private fun shellCalls(command: String): List<Pair<String, Map<String, JsonElement>>> = listOf(
        "Bash" to commandArgs(command),
        "terminal" to commandArgs(command, "terminal"),
        "terminal" to mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive(command))
    )

    private suspend fun forEachLegacyShellCall(
        commands: List<String>,
        check: suspend (mode: ExecutionMode, command: String, toolName: String, args: Map<String, JsonElement>) -> Unit
    ) {
        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            modes.setMode(mode)
            for (command in commands) {
                for ((toolName, args) in shellCalls(command)) check(mode, command, toolName, args)
            }
        }
    }

    private fun assertDefaultAllowHostIdentity(
        result: ToolPermissionPolicyEngine.EvalResult,
        shizukuIdentity: ShizukuIdentity? = null
    ) {
        if (shizukuIdentity == null) {
            assertEquals(42L, result.rootGeneration)
            assertEquals("root-authority", result.rootAuthorityId)
            assertNull(result.shizukuIdentity)
        } else {
            assertEquals(shizukuIdentity, result.shizukuIdentity)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
    }

    private fun assertHostWriteReview(result: ToolPermissionPolicyEngine.EvalResult, label: String = "host review") {
        assertEquals(label, Verdict.ASK, result.verdict)
        assertNotNull(label, result.sessionGrant)
        assertTrue(label, result.sessionGrant.orEmpty().startsWith(SessionPermissionGrantRepository.HOST_WRITE_GRANT_PREFIX))
        assertNotNull(label, result.askTitle)
        assertNotNull(label, result.approvalNote)
        assertNull(result.denyReason)
    }

    private fun assertCommandGrant(result: ToolPermissionPolicyEngine.EvalResult, command: String) {
        val grant = requireNotNull(result.sessionGrant)
        assertTrue(grant.matches(Regex("command-session-v1:[0-9a-f]{64}")))
        assertFalse(grant.contains(command))
        assertNotNull(result.permissionSource)
    }

    private fun keepOnlyLegacyGrants() {
        coEvery { grants.isAllowed(any(), match { it.startsWith(SessionPermissionGrantRepository.HOST_WRITE_GRANT_PREFIX) }) } returns false
    }

    @Test
    fun defaultAllowHostSystem_rootIdAllowsWithFrozenAuthority() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")

        val result = engine().evaluate("Root", commandArgs("id"), "s1")

        assertEquals(Verdict.ALLOW, result.verdict)
        assertNull(result.sessionGrant)
        assertNull(result.denyReason)
        assertNull(result.askTitle)
        assertDefaultAllowHostIdentity(result)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun defaultAllowHostSystem_rootOrdinaryFileOperationsAllow() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val evaluator = engine()
        for (command in listOf(
            "cat /data/local/tmp/ajiu-default-allow.txt",
            "touch /sdcard/Download/ajiu-default-allow.txt",
            "printf ready > /data/local/tmp/ajiu-default-allow.txt"
        )) {
            val result = evaluator.evaluate("Root", commandArgs(command), "s1")

            assertEquals(command, Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
            assertNull(result.denyReason)
            assertDefaultAllowHostIdentity(result)
        }
    }

    @Test
    fun hostWritePolicy_opaqueScriptsAndDynamicWritersNeedReview() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val identity = ShizukuIdentity(2000, "shell-connection")
        val evaluator = engine()
        for (toolName in listOf("Root", "Shizuku")) {
            for (command in listOf(
                "sh /data/local/tmp/unknown-script.sh",
                "sh -c '\$AJIU_UNKNOWN_SCRIPT'",
                "rm -rf \"\$TARGET\"",
                "sh -c 'su -c id'"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command), "s1")

                val knownReadonly = command == "sh -c 'su -c id'"
                if (knownReadonly) {
                    assertEquals("$toolName: $command", Verdict.ALLOW, result.verdict)
                    assertNull(result.sessionGrant)
                    assertTrue(result.hostSystemUncertainties.isEmpty())
                } else {
                    assertHostWriteReview(result, "$toolName: $command")
                    assertTrue(result.hostSystemUncertainties.isNotEmpty())
                }
                assertNull(result.denyReason)
                assertDefaultAllowHostIdentity(result, identity.takeIf { toolName == "Shizuku" })
            }
        }
    }

    @Test
    fun hostWritePolicy_unclassifiedPmAmRequireReviewWithRealIdentity() = runTest {
        val evaluator = engine()
        for (identity in listOf(
            ShizukuIdentity(2000, "shell-connection"),
            ShizukuIdentity(0, "root-connection")
        )) {
            every { shizukuManager.accessSnapshot() } returns identity
            for (command in listOf("pm list packages", "am get-current-user")) {
                val result = evaluator.evaluate("Shizuku", commandArgs(command), "s1")

                assertHostWriteReview(result, "$identity: $command")
                assertTrue(result.hostSystemUncertainties.isNotEmpty())
                assertDefaultAllowHostIdentity(result, identity)
            }
        }
        coVerify(exactly = 0) { rootManager.accessSnapshot() }
    }

    @Test
    fun hostWritePolicy_directReadsAllowAndWritesOfferSourceGrantWithFrozenIdentity() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val evaluator = engine()
        for ((toolName, identity) in listOf(
            "Root" to null,
            "Shizuku" to ShizukuIdentity(2000, "shell-connection"),
            "Shizuku" to ShizukuIdentity(0, "root-connection")
        )) {
            if (identity != null) every { shizukuManager.accessSnapshot() } returns identity
            for (command in listOf(
                "cat /system/build.prop",
                "touch /vendor/ajiu-default-allow.conf",
                "cat < /system/build.prop",
                "printf ready > /system/ajiu-default-allow.conf",
                "cat /sys/class/power_supply/battery/status",
                "touch /sys/ajiu-default-allow"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command), "s1")

                if (command.startsWith("cat")) {
                    assertEquals("$toolName $identity: $command", Verdict.ALLOW, result.verdict)
                    assertNull(result.sessionGrant)
                    assertNull(result.askTitle)
                    assertNull(result.approvalNote)
                } else {
                    assertHostWriteReview(result, "$toolName $identity: $command")
                }
                assertNull(result.denyReason)
                assertDefaultAllowHostIdentity(result, identity)
            }
        }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun defaultAllowHostSystem_hostFileAskCannotBeBypassedByElevationOrLegacyGrants() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        // Legacy channel/exact/elevation grants never stand in for the new source-wide approval.
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for ((toolName, identity) in listOf(
            "Root" to null,
            "Shizuku" to ShizukuIdentity(2000, "shell-connection"),
            "Shizuku" to ShizukuIdentity(0, "root-connection")
        )) {
            if (identity != null) every { shizukuManager.accessSnapshot() } returns identity
            for (command in listOf("cat /system/build.prop", "printf ready > /sys/ajiu-default-allow")) {
                for (elevate in listOf(false, true)) {
                    val result = evaluator.evaluate(toolName, commandArgs(command, elevate = elevate), "s1")

                    if (command.startsWith("cat")) {
                        assertEquals("$toolName $identity: $command elevate=$elevate", Verdict.ALLOW, result.verdict)
                        assertNull(result.sessionGrant)
                    } else {
                        assertHostWriteReview(result, "$toolName $identity: $command elevate=$elevate")
                    }
                    assertNull(result.denyReason)
                    assertDefaultAllowHostIdentity(result, identity)
                }
            }
        }
    }

    @Test
    fun defaultAllowHostSystem_literalPathsAndExecutableLocationsDoNotAsk() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val evaluator = engine()
        for ((toolName, identity) in listOf(
            "Root" to null,
            "Shizuku" to ShizukuIdentity(2000, "shell-connection"),
            "Shizuku" to ShizukuIdentity(0, "root-connection")
        )) {
            if (identity != null) every { shizukuManager.accessSnapshot() } returns identity
            for (command in listOf("echo '/system/x'", "printf '%s' '/sys/x'", "/system/bin/id")) {
                val result = evaluator.evaluate(toolName, commandArgs(command), "s1")

                assertEquals("$toolName $identity: $command", Verdict.ALLOW, result.verdict)
                assertNull(result.sessionGrant)
                assertNull(result.denyReason)
                assertDefaultAllowHostIdentity(result, identity)
            }
        }
    }

    @Test
    fun ordinaryTools_withoutDeny_areAutomaticallyAllowed() = runTest {
        val evaluator = engine()
        val calls = listOf(
            "readFile" to emptyMap(),
            "writeFile" to emptyMap(),
            "editFile" to emptyMap(),
            "mcp__server__write" to emptyMap(),
            "task" to mapOf("action" to JsonPrimitive("read")),
            "task" to mapOf("action" to JsonPrimitive("del")),
            "terminal" to mapOf("action" to JsonPrimitive("read")),
            "terminal" to mapOf("action" to JsonPrimitive("close")),
            "customTool" to emptyMap()
        )

        for ((toolName, args) in calls) {
            val result = evaluator.evaluate(toolName, args)

            assertEquals("$toolName $args", Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
            assertNull(result.denyReason)
        }
    }

    @Test
    fun ordinaryShellCommands_withoutDeny_areAutomaticallyAllowed() = runTest {
        val evaluator = engine()
        val commands = listOf(
            "ls -la",
            "git push origin main",
            "ls && rm file.txt",
            "rm -rf ~/workspace/build",
            "echo \$(whoami)",
            "echo `date`",
            "ls \$(pwd)",
            "(echo hello)"
        )

        for (toolName in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName))

                assertEquals("$toolName: $command", Verdict.ALLOW, result.verdict)
                assertNull(result.sessionGrant)
            }
        }
    }

    @Test
    fun dataArguments_allowSearchAndPrintWithoutTreatingPatternsAsCommands() = runTest {
        val commands = listOf(
            "grep -rn 'rm -rf' \$(git ls-files)",
            "rg -- '-delete' \$(git ls-files)",
            "(printf '%s' 'rm -rf /system/x')",
            "grep -rn ' rm -rf ' \$(git ls-files)",
            "(printf '%s' ' rm -rf /system/x')",
            "(echo rm -rf /etc)",
            "egrep ' rm -rf ' \$(git ls-files)",
            "fgrep -- '-delete' \$(git ls-files)",
            "/usr/bin/grep rm \$(git ls-files)",
            "PATTERN=rm grep rm \$(git ls-files)",
            "(printf '%s' ' dd if=input of=output'; echo -delete)",
            "find . -delete"
        )
        val evaluator = engine()

        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            modes.setMode(mode)
            for (toolName in listOf("Bash", "terminal")) {
                for (command in commands) {
                    val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")

                    assertEquals("$mode $toolName: $command", Verdict.ALLOW, result.verdict)
                    assertEquals(mode, result.permissionSource?.mode)
                    assertNull(result.denyReason)
                    assertNull(result.sessionGrant)
                }
            }
            val send = evaluator.evaluate("terminal", mapOf(
                "action" to JsonPrimitive("send"),
                "input" to JsonPrimitive("rg -- '-delete' \$(git ls-files)")
            ), "s1")
            assertEquals(mode.toString(), Verdict.ALLOW, send.verdict)
            assertNull(send.sessionGrant)
        }
        coVerify(exactly = 0) { rootManager.accessSnapshot() }
    }

    @Test
    fun dataArguments_doNotHideNestedCommandsOrFileOutput() = runTest {
        val commands = listOf(
            "grep rm \$(rm -rf /etc)",
            "echo \$(find . -delete)",
            "find \$(pwd) -exec rm -rf {} \\;",
            "sh -c 'rm -rf /etc'",
            "(rg rm .)>result.txt",
            "echo \$(date)>../outside",
            "grep rm `rm -rf /etc`",
            "echo \$(echo \$(rm -rf /etc))",
            "echo \$(printf '%s' ' rm -rf ')",
            "(echo '\$(rm -rf build)')",
            "grep rm \$(cat >result.txt)"
        )
        val evaluator = engine()

        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            modes.setMode(mode)
            for (toolName in listOf("Bash", "terminal")) {
                for (command in commands) {
                    val label = "$mode $toolName: $command"
                    val denied = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")
                    assertEquals(label, Verdict.DENY, denied.verdict)
                    assertEquals(label, "resource:${R.string.tool_safety_denied_with_elevation}", denied.denyReason)
                    assertNull(denied.sessionGrant)

                    val elevated = evaluator.evaluate(toolName, commandArgs(command, toolName, elevate = true), "s1")
                    assertEquals(label, Verdict.ASK, elevated.verdict)
                    assertEquals(label, "resource:${R.string.tool_elevation_confirmation_title}", elevated.askTitle)
                    assertEquals(label, "resource:${R.string.tool_elevation_confirmation_reason}", elevated.approvalNote)
                    assertNull(elevated.denyReason)
                    if (mode == ExecutionMode.LOCAL_PROOT) assertCommandGrant(elevated, command)
                    else assertNull(elevated.sessionGrant)
                }
            }
        }
    }

    @Test
    fun dataArguments_preserveDangerChecksForOtherProgramsAndIncompleteSyntax() = runTest {
        val commands = listOf(
            "(printf '%s\\n' ' rm -rf build') | sh",
            "pre=--pre; rg \"\$pre\" rm needle file.txt",
            "echo \$(pwd) # '\nrm -rf build\n# '",
            "empty=; sh \$empty <<'EOF'\nrm -rf build\nEOF",
            "if true; then printf '%s' ' rm -rf build'; fi",
            "xargs rm -rf \$(pwd)",
            "eval ' rm -rf ' \$(pwd)",
            "awk 'BEGIN { system(\" rm -rf build\") }' \$(pwd)",
            "python -c 'import os; os.system(\" rm -rf build\")' \$(pwd)",
            "unknown-tool ' rm -rf ' \$(pwd)",
            "env printf '%s' ' rm -rf ' \$(pwd)",
            "busybox echo ' rm -rf ' \$(pwd)",
            "sh -c 'echo rm -rf /etc' \$(pwd)",
            "rg --pre ' rm -rf ' \$(git ls-files)",
            "rg --hostname-bin=' rm -rf ' \$(git ls-files)",
            "(printf '%s' ' -delete'",
            "grep rm \$(pwd",
            "grep rm `pwd",
            "printf '%s' ' -delete' ; (printf '%s' missing",
            "printf '%s' ' -delete'\\",
            "printf '%s' ' -delete",
            "(printf '%s' ' -delete'))"
        )
        val evaluator = engine()

        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            modes.setMode(mode)
            for (toolName in listOf("Bash", "terminal")) {
                for (command in commands) {
                    val label = "$mode $toolName: $command"
                    val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")

                    assertEquals(label, Verdict.DENY, result.verdict)
                    assertEquals(label, "resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
                    assertNull(result.sessionGrant)
                    val elevated = evaluator.evaluate(toolName, commandArgs(command, toolName, elevate = true), "s1")
                    assertEquals(label, Verdict.ASK, elevated.verdict)
                    assertEquals(label, "resource:${R.string.tool_elevation_confirmation_title}", elevated.askTitle)
                }
            }
        }
    }

    @Test
    fun dataArguments_preserveSessionExactCommandAndElevationRequirements() = runTest {
        val evaluator = engine()
        val pairs = listOf(
            "grep rm \$(rm -rf /etc)" to "grep rm \$(rm -rf /usr)",
            "(printf '%s\\n' ' rm -rf build') | sh" to "(printf '%s\\n' ' rm -rf build-other') | sh",
            "pre=--pre; rg \"\$pre\" rm needle file.txt" to "pre=--pre; rg \"\$pre\" rm needle other.txt",
            "echo \$(pwd) # '\nrm -rf build\n# '" to "echo \$(pwd) # '\nrm -rf build-other\n# '",
            "empty=; sh \$empty <<'EOF'\nrm -rf build\nEOF" to "empty=; sh \$empty <<'EOF'\nrm -rf build-other\nEOF"
        )
        for ((command, otherCommand) in pairs) {
            val approval = evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1")
            assertEquals(command, Verdict.ASK, approval.verdict)
            assertCommandGrant(approval, command)
            coEvery { grants.isAllowed("s1", requireNotNull(approval.sessionGrant)) } returns true

            assertEquals(command, Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1").verdict)
            assertEquals(command, Verdict.DENY, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
            assertEquals(command, Verdict.ASK, evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s2").verdict)
            val other = evaluator.evaluate("Bash", commandArgs(otherCommand, elevate = true), "s1")
            assertEquals(otherCommand, Verdict.ASK, other.verdict)
            assertCommandGrant(other, otherCommand)
            assertNotEquals(approval.sessionGrant, other.sessionGrant)
            assertEquals(command, Verdict.ASK, evaluator.evaluate("terminal", commandArgs(command, "terminal", elevate = true), "s1").verdict)
        }
    }

    @Test
    fun dataArguments_neverBypassExplicitDenyAcrossShellTools() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        for (toolName in listOf("Bash", "terminal", "Root", "Shizuku")) {
            for ((pattern, command) in listOf(
                "*" to "rg -- '-delete' \$(git ls-files)",
                "grep" to "grep -rn 'rm -rf' \$(git ls-files)",
                "rm" to "grep rm \$(rm -rf /etc)",
                "find" to "echo \$(find . -delete)",
                "sh" to "(printf '%s\\n' ' rm -rf build') | sh",
                "rg" to "pre=--pre; rg \"\$pre\" rm needle file.txt",
                "echo" to "echo \$(pwd) # '\nrm -rf build\n# '",
                "sh" to "empty=; sh \$empty <<'EOF'\nrm -rf build\nEOF"
            )) {
                val evaluator = engine(PermissionRule(toolName, pattern, PermissionDecision.DENY))
                for (elevate in listOf(false, true)) {
                    val result = evaluator.evaluate(toolName, commandArgs(command, toolName, elevate), "s1")

                    assertEquals("$toolName $pattern elevate=$elevate", Verdict.DENY, result.verdict)
                    val reason = if (pattern == "*") R.string.tool_permission_rule_denied
                        else R.string.tool_command_rule_denied_detail
                    assertEquals("resource:$reason", result.denyReason)
                    assertNull(result.sessionGrant)
                    assertNull(result.rootAuthorityId)
                    assertNull(result.shizukuIdentity)
                }
            }
        }
    }

    @Test
    fun standardStreamRedirects_allowExactLiteralOutputsAndRecognizedNesting() = runTest {
        val evaluator = engine()
        val commands = listOf(
            "printf ready > /dev/stdout", "printf ready >/dev/stderr", "id 2>/dev/stderr",
            "id >\t/dev/stdout\tid", "id 2>/dev/stderr\nid",
            "id >>'/dev/stdout'", "id 2>>\"/dev/stderr\"", "id >/dev/'stdout'",
            "id >|/dev/stdout", "id &>/dev/stderr", "id &>>/dev/stdout",
            "id >&/dev/stdout", "id >&/dev/stderr", "id >/dev/stdout 2>/dev/stderr",
            "(id) >/dev/stdout 2>&1", "(id 2>/dev/stderr)", "{ id >/dev/stdout; }",
            "echo \"\$(id 2>/dev/stderr)\"", "echo `id >/dev/stdout`",
            "sh -c 'id >/dev/stdout'", "sh -c '(id 2>>/dev/stderr)'"
        )
        forEachLegacyShellCall(commands) { mode, _, toolName, args ->
            val label = "$mode $toolName: $args"
            val result = evaluator.evaluate(toolName, args, "s1")
            assertEquals(label, Verdict.ALLOW, result.verdict)
            assertEquals(label, mode, result.permissionSource?.mode)
            assertNull(label, result.denyReason)
            assertNull(label, result.askTitle)
            assertNull(label, result.sessionGrant)
        }
        coVerify(exactly = 0) { grants.isAllowed(any(), any()) }
    }

    @Test
    fun standardStreamRedirects_keepUnsafeOutputsAndOtherRestrictedTargetsBehindElevation() = runTest {
        val evaluator = engine()
        val commands = listOf(
            "id >/tmp/probe", "id 2>>'/dev/stderr.log'", "id >/dev/stdout/child",
            "id >/dev/stdout\r\nid", "id >/dev/stderr\u3000more", "id >\u3000/dev/stderr",
            "id >/dev/./stdout", "id >//dev/stderr", "id >/dev/stdin", "id >/dev/fd/1", "id >/proc/self/fd/2",
            "id <>/dev/stdout", "id 2<>/dev/stderr", "id 2>&/dev/stdout", "id {fd}>/dev/stderr",
            "id >/dev/std*", "id >\"/dev/stdout\$SUFFIX\"", "id >\$(printf /dev/stderr)",
            "id >'/dev/stdout", "id >/dev/stderr\\", "id >>>/dev/stdout", "id >/dev/stderr >",
            "id >/tmp/probe 2>/dev/stderr", "id >/dev/stdout 2>/tmp/probe", "id >/dev/stderr; id >/tmp/probe",
            "(id >probe.txt) 2>/dev/stderr", "echo \"\$(id >/tmp/probe)\" >/dev/stdout",
            "sh -c 'id >/dev/stdout 2>/tmp/probe'", "rm -rf /tmp 2>/dev/stderr", "(find . -delete) >/dev/stdout"
        )
        forEachLegacyShellCall(commands) { mode, command, toolName, args ->
            val label = "$mode $toolName: $args"
            val denied = evaluator.evaluate(toolName, args, "s1")
            assertEquals(label, Verdict.DENY, denied.verdict)
            assertEquals(label, "resource:${R.string.tool_safety_denied_with_elevation}", denied.denyReason)
            assertNull(label, denied.sessionGrant)

            val elevated = evaluator.evaluate(toolName, args + ("elevate" to JsonPrimitive(true)), "s1")
            assertEquals(label, Verdict.ASK, elevated.verdict)
            assertEquals(label, "resource:${R.string.tool_elevation_confirmation_title}", elevated.askTitle)
            assertEquals(label, "resource:${R.string.tool_elevation_confirmation_reason}", elevated.approvalNote)
            assertNull(label, elevated.denyReason)
            if (mode == ExecutionMode.LOCAL_PROOT) assertCommandGrant(elevated, command)
            else assertNull(label, elevated.sessionGrant)
        }
    }

    @Test
    fun standardStreamRedirects_preserveExplicitDenyPriority() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val commands = listOf("id >/dev/stdout", "2>/dev/stderr id", "sh -c 'id 2>>/dev/stderr'")
        for ((pattern, reason) in listOf(
            "*" to R.string.tool_permission_rule_denied,
            "id" to R.string.tool_command_rule_denied_detail
        )) {
            val evaluator = engine(
                PermissionRule("Bash", pattern, PermissionDecision.DENY),
                PermissionRule("terminal", pattern, PermissionDecision.DENY)
            )
            forEachLegacyShellCall(commands) { mode, _, toolName, args ->
                val label = "$mode $toolName $pattern: $args"
                val result = evaluator.evaluate(toolName, args + ("elevate" to JsonPrimitive(true)), "s1")
                assertEquals(label, Verdict.DENY, result.verdict)
                assertEquals(label, "resource:$reason", result.denyReason)
                assertNull(label, result.sessionGrant)
            }
        }
    }

    @Test
    fun standardStreamRedirects_preserveRootApprovalForPrivilegedCommands() = runTest {
        val evaluator = engine()
        val commands = listOf("sudo id >/dev/stdout", "su -c 'id 2>/dev/stderr'")
        forEachLegacyShellCall(commands) { mode, command, toolName, args ->
            val label = "$mode $toolName: $args"
            val result = evaluator.evaluate(toolName, args, "s1")
            assertEquals(label, Verdict.ASK, result.verdict)
            assertEquals(label, "resource:${R.string.tool_root_confirmation_title}", result.askTitle)
            assertEquals(label, "resource:${R.string.tool_root_confirmation_reason}", result.approvalNote)
            assertNull(label, result.denyReason)
            if (mode == ExecutionMode.LOCAL_PROOT) assertCommandGrant(result, command)
            else assertNull(label, result.sessionGrant)
        }
    }

    @Test
    fun standardStreamRedirects_requireNativeChatAndNativeWorkspaceAtExecution() = runTest {
        val evaluator = engine()
        val profile = profiles.captureProfileSnapshot()
        val args = commandArgs("id 2>/dev/stderr")
        for (mode in listOf(ExecutionMode.LOCAL_PROOT, ExecutionMode.REMOTE_SSH)) {
            modes.setMode(mode)
            selection.value = WorkspaceRepository.Selection(Workspace("work", "/work",
                if (mode == ExecutionMode.REMOTE_SSH) WorkspaceType.REMOTE else WorkspaceType.INTERNAL))
            fun frozen(kind: RuntimeOwnerKind) = WorkspaceExecutionContext(mode, "work", mockk(), null, null,
                runtimeOwner = RuntimeOwner(kind, "s1"), profileSnapshot = profile) {}
            val initial = evaluator.evaluate("Bash", args, "s1")
            assertEquals(Verdict.ALLOW, initial.verdict)
            assertEquals(initial, evaluator.evaluate("Bash", args, "s1", frozen(RuntimeOwnerKind.AGENT)))
            assertEquals(Verdict.DENY, evaluator.evaluate("Bash", args, "s1", delegated = true).verdict)
            assertEquals(Verdict.DENY, evaluator.evaluate("Bash", args, "s1", frozen(RuntimeOwnerKind.AGENT), delegated = true).verdict)
            assertEquals(Verdict.DENY, evaluator.evaluate("Bash", args, null, frozen(RuntimeOwnerKind.PLUGIN)).verdict)
            assertEquals(Verdict.DENY, evaluator.evaluate("Bash", args, "s1", frozen(RuntimeOwnerKind.PLUGIN)).verdict)
            val ref = WorkspaceRef.plugin("sample.plugin", "sample", "id")
            selection.value = WorkspaceRepository.Selection(Workspace("work", "/work", WorkspaceType.PLUGIN, ref = ref))
            assertEquals(Verdict.DENY, evaluator.evaluate("Bash", args, "s1").verdict)
        }
    }

    @Test
    fun standardStreamRedirects_keepPluginAbsoluteOutputPolicy() = runTest {
        val identity = Any()
        val checkSource = {}
        val repository = mockk<PermissionRulesRepository> {
            coEvery { loadEffectiveForPlugin(null, null, identity, checkSource, true) } returns emptyList()
        }
        val evaluator = ToolPermissionPolicyEngine(repository, grants, context, rootManager, shizukuManager, modes, profiles, workspaces)
        for (command in listOf("id >/dev/stdout", "id 2>>'/dev/stderr'", "sh -c 'id >/dev/stdout'")) {
            for ((toolName, args) in shellCalls(command)) {
                val label = "$toolName: $args"
                val denied = evaluator.evaluatePlugin(toolName, JsonObject(args), "s1", null, identity, checkSource, true)
                assertEquals(label, Verdict.DENY, denied.verdict)
                assertEquals(label, "resource:${R.string.tool_safety_denied_with_elevation}", denied.denyReason)
                assertEquals(label, ToolPermissionPolicyEngine.PermissionNamespace.PLUGIN, denied.permissionSource?.namespace)
                assertNull(label, denied.sessionGrant)

                val elevated = evaluator.evaluatePlugin(
                    toolName, JsonObject(args + ("elevate" to JsonPrimitive(true))), "s1", null, identity, checkSource, true
                )
                assertEquals(label, Verdict.ASK, elevated.verdict)
                assertEquals(label, "resource:${R.string.tool_elevation_confirmation_title}", elevated.askTitle)
                assertNull(label, elevated.sessionGrant)
            }
        }
        coVerify(exactly = 0) { grants.isAllowed(any(), any()) }
    }

    @Test
    fun nullRedirects_allowOrdinaryGroupedAndReadOnlySubstitutionProbes() = runTest {
        val commands = listOf(
            "uname -a; id 2>/dev/null; command -v sh 2>/dev/null",
            "id >/dev/null", "id 2>>'/dev/null'", "id >\"/dev/null\"",
            "id >/dev/'null'", "id &>/dev/null", "id &>>/dev/null", "id >&/dev/null",
            "(uname -a; id 2>/dev/null)", "(id) >/dev/null 2>&1", "{ id 2>/dev/null; }",
            "(id 2>&1)", "(id 2>&-)", "(id >/dev/null 2>&1)",
            "echo \"\$(id 2>/dev/null)\"", "echo `id 2>/dev/null`", "ls \$(pwd) 2>/dev/null",
            "sh -c '(id 2>/dev/null)'", "(printf '%s' '>')", "echo \"\$(printf '>')\"",
            "if true; then id 2>/dev/null; fi", "echo \"\$(echo \"\$(id 2>/dev/null)\")\""
        )
        val evaluator = engine()

        for (toolName in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")

                assertEquals("$toolName: $command", Verdict.ALLOW, result.verdict)
                assertNull(result.denyReason)
                assertNull(result.sessionGrant)
            }
        }
        assertEquals(Verdict.ALLOW, evaluator.evaluate(
            "terminal",
            mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("(id 2>/dev/null)")),
            "s1"
        ).verdict)
    }

    @Test
    fun nullRedirects_doNotMaskFileWritesDynamicTargetsOrUnknownRedirects() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val commands = listOf(
            "id >/dev/nullsuffix", "id 2>>'/dev/nullsuffix'", "id >\"/tmp/probe\"", "id <>/etc/passwd",
            "id >/etc/passwd 2>/dev/null", "id 2>/dev/null >/tmp/probe",
            "id >/dev/null; id > /etc/passwd", "(id > /tmp/probe) 2>/dev/null",
            "(id > probe.txt) 2>/dev/null", "{ id > probe.txt; } 2>/dev/null",
            "echo \"\$(id > /etc/passwd)\" 2>/dev/null", "echo `id >/tmp/probe` 2>/dev/null",
            "sh -c 'id >/etc/passwd' 2>/dev/null", "id >\$TARGET 2>/dev/null",
            "id >/dev/null\$SUFFIX", "id >\"/dev/null\$(printf '')\"", "id >`printf /dev/null`",
            "id 2>&\$FD >/dev/null", "id 2>&/dev/null", "id >/dev/null >", "id >/dev/null\\",
            "id {fd}>/dev/null", "if true; then id > probe.txt; fi 2>/dev/null",
            "echo \"\$(echo \"\$(id >/tmp/probe)\")\" 2>/dev/null"
        )
        val evaluator = engine()

        for (toolName in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")

                assertEquals("$toolName: $command", Verdict.DENY, result.verdict)
                assertEquals("resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
                assertNull(result.sessionGrant)
            }
        }
    }

    @Test
    fun nullRedirects_doNotMaskDangerousDeletionsOrDestructiveSubstitutions() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val evaluator = engine()
        for (command in listOf(
            "rm -rf / 2>/dev/null", "2>/dev/null rm -rf /etc", "(rm -rf /etc 2>/dev/null)",
            "id >/dev/null; rm -rf /root/workspace", "rm -rf \$(pwd)/build 2>/dev/null",
            "rm -rf `pwd`/build 2>/dev/null", "rm -rf \"\$TARGET\" 2>/dev/null",
            "'/bin/rm' -rf \"\$TARGET\" 2>/dev/null", "(rm -rf build) 2>/dev/null",
            "echo \"\$(rm -rf /tmp/build)\" 2>/dev/null", "echo `rm -rf /tmp/build` >/dev/null",
            "(dd if=input of=output) 2>/dev/null", "(find . -delete) >/dev/null",
            "{ rm -rf /etc; } 2>/dev/null", "if true; then rm -rf build 2>/dev/null; fi",
            "echo \"\$(id)\"; rm -rf build 2>/dev/null"
        )) {
            assertEquals(command, Verdict.DENY, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
        }
    }

    @Test
    fun nullRedirects_preserveExplicitDenyPriorityAcrossShellTools() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        for (toolName in listOf("Bash", "terminal", "Shizuku", "Root")) {
            val evaluator = engine(PermissionRule(toolName, "id", PermissionDecision.DENY))
            for (command in listOf(
                "id 2>/dev/null", "2>/dev/null id", "(id 2>/dev/null)", "echo \"\$(id 2>/dev/null)\"",
                "id >/etc/passwd 2>/dev/null", "{ id 2>/dev/null; }", "if true; then id 2>/dev/null; fi"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName, elevate = true), "s1")

                assertEquals("$toolName: $command", Verdict.DENY, result.verdict)
                assertEquals("resource:${R.string.tool_command_rule_denied_detail}", result.denyReason)
                assertNull(result.sessionGrant)
            }
        }
    }

    @Test
    fun nullRedirects_preserveLegacyShellApprovalsAndDefaultAllowHostChannels() = runTest {
        val evaluator = engine()
        val command = "sudo id 2>/dev/null"
        val approval = evaluator.evaluate("Bash", commandArgs(command), "s1")
        assertEquals(Verdict.ASK, approval.verdict)
        assertCommandGrant(approval, command)

        coEvery { grants.isAllowed("s1", requireNotNull(approval.sessionGrant)) } returns true
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
        assertEquals(Verdict.ASK, evaluator.evaluate("Bash", commandArgs(command), "s2").verdict)
        val otherCommand = "sudo id 2>>/dev/null"
        val other = evaluator.evaluate("Bash", commandArgs(otherCommand), "s1")
        assertEquals(Verdict.ASK, other.verdict)
        assertCommandGrant(other, otherCommand)
        assertNotEquals(approval.sessionGrant, other.sessionGrant)

        val shizuku = evaluator.evaluate("Shizuku", commandArgs("id 2>/dev/null"), "s1")
        assertEquals(Verdict.ALLOW, shizuku.verdict)
        assertNull(shizuku.sessionGrant)
        assertEquals(ShizukuIdentity(2000, "shell-connection"), shizuku.shizukuIdentity)
        coEvery { grants.isAllowed("s1", "tool:Shizuku:2000:shell-connection") } returns true
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Shizuku", commandArgs("id 2>/dev/null"), "s1").verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Shizuku", commandArgs(command, elevate = true), "s1").verdict)

        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        for ((rootCommand, verdict) in listOf(
            "id 2>/dev/null" to Verdict.ALLOW,
            "rm -rf /data 2>/dev/null" to Verdict.ALLOW
        )) {
            val result = evaluator.evaluate("Root", commandArgs(rootCommand, elevate = true), "s1")
            assertEquals(rootCommand, verdict, result.verdict)
            assertEquals(42L, result.rootGeneration)
            assertEquals("root-authority", result.rootAuthorityId)
            assertNull(result.sessionGrant)
        }
        // The mock explicitly approves every key, including the new host-write source scope.
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Root", commandArgs("rm -rf /data 2>/dev/null"), "s1").verdict)
    }

    @Test
    fun legacyAllowRules_doNotChangeOrdinaryOrPrivilegedVerdicts() = runTest {
        val evaluator = engine(
            PermissionRule("writeFile", "*", PermissionDecision.ALLOW),
            PermissionRule("Bash", "git pull", PermissionDecision.ALLOW),
            PermissionRule("Bash", "sudo", PermissionDecision.ALLOW),
            PermissionRule("Bash", "rm -rf", PermissionDecision.ALLOW),
            PermissionRule("Shizuku", "*", PermissionDecision.ALLOW)
        )

        assertEquals(Verdict.ALLOW, evaluator.evaluate("writeFile", emptyMap()).verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("git pull origin main")).verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("git clone repository")).verdict)
        assertEquals(Verdict.ASK, evaluator.evaluate("Bash", commandArgs("sudo id"), "s1").verdict)
        assertHostWriteReview(evaluator.evaluate("Shizuku", commandArgs("pm list packages"), "s1"), "unclassified pm")
        assertEquals(Verdict.DENY, evaluator.evaluate("Bash", commandArgs("rm -rf /"), "s1").verdict)
    }

    @Test
    fun wholeToolDeny_overridesAllowSessionGrantsAndElevation() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        val cases = listOf(
            "Bash" to commandArgs("sudo id", elevate = true),
            "terminal" to commandArgs("sudo id", "terminal", elevate = true),
            "terminal" to mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("su -c id")),
            "terminal" to mapOf("action" to JsonPrimitive("read")),
            "Shizuku" to commandArgs("pm list packages", elevate = true),
            "Root" to commandArgs("id", elevate = true),
            "readFile" to emptyMap(),
            "writeFile" to emptyMap(),
            "mcp__server__write" to emptyMap(),
            "task" to mapOf("action" to JsonPrimitive("del"))
        )

        for ((toolName, args) in cases) {
            val result = engine(
                PermissionRule(toolName, "*", PermissionDecision.ALLOW),
                PermissionRule(toolName, "*", PermissionDecision.DENY)
            ).evaluate(toolName, args, "s1")

            assertEquals("$toolName $args", Verdict.DENY, result.verdict)
            assertNotNull(result.denyReason)
            assertNull(result.sessionGrant)
        }
    }

    @Test
    fun wholeToolDeny_appliesWhenShellCommandIsMissingOrEmpty() = runTest {
        for (toolName in listOf("Bash", "terminal", "Shizuku")) {
            val evaluator = engine(PermissionRule(toolName, "*", PermissionDecision.DENY))
            val missingCommand = if (toolName == "terminal") {
                mapOf("action" to JsonPrimitive("start"))
            } else {
                emptyMap()
            }

            assertEquals(toolName, Verdict.DENY, evaluator.evaluate(toolName, missingCommand).verdict)
            assertEquals(toolName, Verdict.DENY, evaluator.evaluate(toolName, commandArgs("", toolName)).verdict)
        }
    }

    @Test
    fun commandSegmentDeny_overridesRootShizukuAndElevationGrants() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val cases = listOf(
            Triple("Bash", "git push", "sudo id && git push origin main"),
            Triple("terminal", "git push", "sudo id && git push origin main"),
            Triple("Shizuku", "pm", "ls && pm list packages"),
            Triple("Bash", "rm", "rm -rf /"),
            Triple("terminal", "rm", "rm -rf \$(pwd)/build")
        )

        for ((toolName, pattern, command) in cases) {
            val result = engine(
                PermissionRule(toolName, "*", PermissionDecision.ALLOW),
                PermissionRule(toolName, pattern, PermissionDecision.DENY)
            ).evaluate(toolName, commandArgs(command, toolName, elevate = true), "s1")

            assertEquals("$toolName: $command", Verdict.DENY, result.verdict)
            assertNull(result.sessionGrant)
        }
    }

    @Test
    fun terminalSend_checksInputCommandAgainstDenyRules() = runTest {
        val result = engine(PermissionRule("terminal", "git push", PermissionDecision.DENY)).evaluate(
            "terminal",
            mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("echo ready; git push origin main")),
            "s1"
        )

        assertEquals(Verdict.DENY, result.verdict)
    }

    @Test
    fun terminalActions_checkOnlyTheCommandFieldThatWillBeExecuted() = runTest {
        val evaluator = engine(PermissionRule("terminal", "git push", PermissionDecision.DENY))
        for ((action, executableKey, ignoredKey) in listOf(
            Triple("start", "command", "input"),
            Triple("send", "input", "command")
        )) {
            val denied = evaluator.evaluate(
                "terminal",
                mapOf(
                    "action" to JsonPrimitive(action),
                    executableKey to JsonPrimitive("git push origin main"),
                    ignoredKey to JsonPrimitive("echo ready")
                ),
                "s1"
            )
            val allowed = evaluator.evaluate(
                "terminal",
                mapOf(
                    "action" to JsonPrimitive(action),
                    executableKey to JsonPrimitive("echo ready"),
                    ignoredKey to JsonPrimitive("sudo id")
                ),
                "s1"
            )

            assertEquals(action, Verdict.DENY, denied.verdict)
            assertEquals(action, Verdict.ALLOW, allowed.verdict)
        }
    }

    @Test
    fun denyRules_areScopedToToolAndCommandTokenPrefix() = runTest {
        val evaluator = engine(
            PermissionRule("Bash", "git push", PermissionDecision.DENY),
            PermissionRule("writeFile", "*", PermissionDecision.DENY)
        )

        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("git pull origin main")).verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("echo 'git push origin main'")).verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("terminal", commandArgs("git push origin main", "terminal")).verdict)
        assertEquals(Verdict.ALLOW, evaluator.evaluate("readFile", emptyMap()).verdict)
    }

    @Test
    fun shellDeny_reportsMatchedRuleAndOffendingSegment() = runTest {
        val result = engine(PermissionRule("Bash", "git push", PermissionDecision.DENY)).evaluate(
            "Bash",
            commandArgs("ls && git push origin main")
        )

        assertEquals(Verdict.DENY, result.verdict)
        assertEquals("resource:${R.string.tool_command_rule_denied_detail}", result.denyReason)
        assertEquals(
            listOf("Bash(git push)", "git push origin main"),
            formatArgs[R.string.tool_command_rule_denied_detail]
        )
    }

    @Test
    fun shizuku_unclassifiedCommandOffersReviewAndKeepsRealIdentity() = runTest {
        val result = engine().evaluate("Shizuku", commandArgs("pm list packages"), "s1")

        assertHostWriteReview(result)
        assertTrue(result.hostSystemUncertainties.isNotEmpty())
        assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
        assertNull(result.rootGeneration)
        assertNull(result.rootAuthorityId)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun shizukuLegacyGrant_cannotApproveUnclassifiedCommandsInAnySession() = runTest {
        coEvery { grants.isAllowed("s1", "tool:Shizuku:2000:shell-connection") } returns true
        val evaluator = engine()

        for (command in listOf("pm list packages", "am get-current-user")) {
            val result = evaluator.evaluate("Shizuku", commandArgs(command), "s1")
            assertHostWriteReview(result, command)
            assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
        assertHostWriteReview(evaluator.evaluate("Shizuku", commandArgs("pm list packages"), "s2"), "other session")
    }

    @Test
    fun rootCommands_includingWrappers_offerExactCommandSessionGrant() = runTest {
        val commands = listOf(
            "sudo id",
            "su -c id",
            "/usr/bin/sudo id",
            "/system/bin/su -c id",
            "FOO=bar sudo id",
            "env FOO=bar sudo id",
            "command sudo id",
            "exec su -c id",
            "sh -c 'sudo id'",
            "/bin/bash -lc 'su -c id'"
        )
        val evaluator = engine()

        for (toolName in listOf("Bash", "terminal")) {
            for (command in commands) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")

                assertEquals("$toolName: $command", Verdict.ASK, result.verdict)
                assertCommandGrant(result, command)
                assertEquals("resource:${R.string.tool_root_confirmation_title}", result.askTitle)
                assertEquals("resource:${R.string.tool_root_confirmation_reason}", result.approvalNote)
            }
        }
    }

    @Test
    fun terminalSend_rootCommandOffersExactInputGrant() = runTest {
        val result = engine().evaluate(
            "terminal",
            mapOf("action" to JsonPrimitive("send"), "input" to JsonPrimitive("su -c id")),
            "s1"
        )

        assertEquals(Verdict.ASK, result.verdict)
        assertCommandGrant(result, "su -c id")
    }

    @Test
    fun rootGrant_isScopedToSessionAndExactFullCommand() = runTest {
        val evaluator = engine()
        val approval = evaluator.evaluate("Bash", commandArgs("sudo id"), "s1")
        coEvery { grants.isAllowed("s1", requireNotNull(approval.sessionGrant)) } returns true

        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("sudo id"), "s1").verdict)
        for (command in listOf("sudo id -u", "sudo id && echo extra", "sudo  id", "sudo id ")) {
            val result = evaluator.evaluate("Bash", commandArgs(command), "s1")

            assertEquals(command, Verdict.ASK, result.verdict)
            assertCommandGrant(result, command)
        }
        assertEquals(Verdict.ASK, evaluator.evaluate("Bash", commandArgs("sudo id"), "s2").verdict)
    }

    @Test
    fun chrootHostWriteGrantCannotAuthorizeProotCommandsAndIsRevokedWithItsSession() = runTest {
        val repository = mockk<PermissionRulesRepository> { coEvery { loadEffectiveForCurrentProject() } returns emptyList() }
        val stored = SessionPermissionGrantRepository(context)
        val reader = mockk<ChrootWorkspaceIdentityReader> { coEvery { read("/work") } returns ChrootFileIdentity(101, 202) }
        val evaluator = ToolPermissionPolicyEngine(repository, stored, context, rootManager, shizukuManager, modes, profiles, workspaces,
            workspaceIdentityReader = reader)
        val chroot = ContainerProfile.BUILTIN_ALPINE.copy(id = "chroot", isBuiltin = false,
            localRuntime = LocalContainerRuntime.CHROOT, chrootInstance = ChrootInstance("0123456789abcdef01234567", 1, 2, 3))
        var profile = chroot
        val owner = Any()
        coEvery { profiles.captureProfileSnapshot() } answers { ContainerProfileSnapshot(profile.id, profile.id, listOf(profile), 1, 1, owner) }
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val command = "sudo touch /sys/probe"
        val request = evaluator.evaluate("Bash", commandArgs(command), "s1")
        assertHostWriteReview(request)
        stored.allow("s1", requireNotNull(request.sessionGrant))
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("touch /sys/next"), "s1").verdict)
        assertHostWriteReview(evaluator.evaluate("Bash", commandArgs(command), "s2"))

        profile = ContainerProfile.BUILTIN_ALPINE
        val proot = evaluator.evaluate("Bash", commandArgs(command), "s1")
        assertEquals(Verdict.ASK, proot.verdict)
        assertCommandGrant(proot, command)
        assertNull(proot.hostWriteRootGeneration)

        stored.revokeSession("s1")
        profile = chroot
        assertEquals(request, evaluator.evaluate("Bash", commandArgs(command), "s1"))
    }

    @Test
    fun sudoAndSuAsOrdinaryArguments_doNotRequireApproval() = runTest {
        val evaluator = engine()
        for (command in listOf("echo sudo", "echo su", "echo sudoer", "printf '%s' 'sudo id'", "sh -c 'echo sudo'")) {
            val result = evaluator.evaluate("Bash", commandArgs(command), "s1")

            assertEquals(command, Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
        }
    }

    @Test
    fun catastrophicRm_protectsRootSystemHomeAndWorkspaceRoots() = runTest {
        val commandsByReason = listOf(
            R.string.tool_safety_delete_root to listOf("rm -rf /", "rm -rf /*", "rm -rf /foo/../"),
            R.string.tool_safety_delete_wildcard to listOf("rm -rf .", "rm -rf ../*"),
            R.string.tool_safety_delete_system to listOf(
                "rm -rf /etc", "rm -rf /usr/bin", "rm -rf /srv", "rm -rf /mnt", "rm -rf \${HOME}/foo",
                "rm -rf //etc", "rm -rf /./etc", "rm -rf /etc/../etc", "rm -rf /tmp/../etc",
                "rm -rf /et*", "rm -rf /usr*"
            ),
            R.string.tool_safety_delete_tmp to listOf("rm -rf /tmp", "rm -rf /tmp/*"),
            R.string.tool_safety_delete_home to listOf("rm -rf ~", "rm -rf \$HOME", "rm -rf ~/workspace/.."),
            R.string.tool_safety_delete_workspace to listOf(
                "rm -rf workspace", "rm -rf workspace/*", "rm -rf ~/workspace", "rm -rf ~/workspace/*",
                "rm -rf /root/workspace"
            )
        )
        val evaluator = engine()

        for ((reason, commands) in commandsByReason) {
            for (command in commands) {
                val result = evaluator.evaluate("Bash", commandArgs(command), "s1")

                assertEquals(command, Verdict.DENY, result.verdict)
                assertEquals("resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
                assertEquals(listOf("resource:$reason"), formatArgs[R.string.tool_safety_denied_with_elevation])
                assertNull(result.sessionGrant)
            }
        }
    }

    @Test
    fun ordinaryRm_allowsWorkspaceSubdirectoriesAndTemporaryBuildDirectories() = runTest {
        val evaluator = engine()
        for (command in listOf("rm file.txt", "rm -rf ~/workspace/build", "rm -rf /root/workspace/app/src", "rm -rf workspace/build", "rm -rf /tmp/build")) {
            assertEquals(command, Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs(command)).verdict)
        }
    }

    @Test
    fun opaqueDestructiveCommands_withoutElevationAreDenied() = runTest {
        val evaluator = engine()
        for (command in listOf("rm -rf \$(pwd)/build", "rm -rf `pwd`/build", "(rm -rf build)", "cat > /etc/passwd")) {
            val result = evaluator.evaluate("Bash", commandArgs(command), "s1")

            assertEquals(command, Verdict.DENY, result.verdict)
            assertEquals("resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
            assertTrue(command, formatArgs[R.string.tool_safety_dynamic_command]?.single()?.isNotBlank() == true)
            assertNull(result.sessionGrant)
        }
    }

    @Test
    fun opaqueDestructiveDeny_reportsTriggeringConstruct() = runTest {
        val result = engine().evaluate("Bash", commandArgs("rm -rf \$(pwd)/build"))

        assertEquals(Verdict.DENY, result.verdict)
        assertEquals("resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
        assertEquals(listOf("resource:${R.string.tool_safety_blocker_command_substitution}"), formatArgs[R.string.tool_safety_dynamic_command])
        verify(exactly = 1) { context.getString(R.string.tool_safety_blocker_command_substitution) }
    }

    @Test
    fun opaqueDestructiveDeny_localizesEveryBlockerKindAndItsRawDetail() = runTest {
        val cases = listOf(
            Triple("rm -rf \$(pwd)/build", R.string.tool_safety_blocker_command_substitution, emptyList<String>()),
            Triple("rm -rf `pwd`/build", R.string.tool_safety_blocker_backtick_substitution, emptyList()),
            Triple("(rm -rf build)", R.string.tool_safety_blocker_subshell_or_group, emptyList()),
            Triple("id >/etc/passwd", R.string.tool_safety_blocker_absolute_output_redirect, listOf("/etc/passwd")),
            Triple("id >\"\${TARGET}\"", R.string.tool_safety_blocker_dynamic_output_redirect, listOf("\${TARGET}")),
            Triple("id 2>&/dev/null", R.string.tool_safety_blocker_unknown_output_redirect, listOf(">&/dev/null")),
            Triple("rm -rf \"\$TARGET\"", R.string.tool_safety_blocker_dynamic_argument, listOf("\$TARGET")),
            Triple("id >", R.string.tool_safety_blocker_missing_redirect_target, listOf(">")),
            Triple("id {fd}>/dev/null", R.string.tool_safety_blocker_unknown_file_descriptor, listOf("{fd}")),
            Triple("{ rm -rf build; }", R.string.tool_safety_blocker_compound_command, emptyList()),
            Triple("rm -rf build\\", R.string.tool_safety_blocker_unterminated_escape, emptyList()),
            Triple("rm -rf 'build", R.string.tool_safety_blocker_unterminated_quote, emptyList())
        )
        val evaluator = engine()

        for ((command, resource, expectedArgs) in cases) {
            formatArgs.clear()
            val result = evaluator.evaluate("Bash", commandArgs(command), "s1")

            assertEquals(command, Verdict.DENY, result.verdict)
            assertEquals(command, "resource:${R.string.tool_safety_denied_with_elevation}", result.denyReason)
            assertEquals(command, listOf("resource:$resource"), formatArgs[R.string.tool_safety_dynamic_command])
            if (expectedArgs.isEmpty()) {
                verify(exactly = 1) { context.getString(resource) }
                assertNull(command, formatArgs[resource])
            } else {
                verify(exactly = 1) { context.getString(resource, expectedArgs.single()) }
                assertEquals(command, expectedArgs, formatArgs[resource])
            }
            assertNull(command, result.sessionGrant)
        }
    }

    @Test
    fun opaqueDestructiveDeny_joinsLocalizedBlockersWithNewlines() = runTest {
        val result = engine().evaluate("Bash", commandArgs("id >/etc/hosts; (id >/etc/passwd)"))

        assertEquals(Verdict.DENY, result.verdict)
        assertEquals(
            listOf(
                "resource:${R.string.tool_safety_blocker_absolute_output_redirect}\n" +
                    "resource:${R.string.tool_safety_blocker_subshell_or_group}\n" +
                    "resource:${R.string.tool_safety_blocker_absolute_output_redirect}"
            ),
            formatArgs[R.string.tool_safety_dynamic_command]
        )
        verify(exactly = 1) { context.getString(R.string.tool_safety_blocker_absolute_output_redirect, "/etc/hosts") }
        verify(exactly = 1) { context.getString(R.string.tool_safety_blocker_absolute_output_redirect, "/etc/passwd") }
        verify(exactly = 1) { context.getString(R.string.tool_safety_blocker_subshell_or_group) }
    }

    @Test
    fun hostOpaqueReview_doesNotChangeLegacyBashDestructiveProtection() = runTest {
        coEvery { grants.isAllowed("s1", "tool:Shizuku:2000:shell-connection") } returns true
        coEvery { grants.isAllowed("s1", "root:sudo cat > /etc/passwd") } returns true
        val evaluator = engine()

        assertHostWriteReview(evaluator.evaluate("Shizuku", commandArgs("rm -rf \$(pwd)/build"), "s1"), "dynamic host writer")
        assertEquals(Verdict.DENY, evaluator.evaluate("Bash", commandArgs("sudo cat > /etc/passwd"), "s1").verdict)
    }

    @Test
    fun elevation_asksAndOffersExactCommandGrantForCatastrophicAndOpaqueCommands() = runTest {
        val evaluator = engine()
        for (command in listOf("rm -rf /", "rm -rf \$(pwd)/build", "cat > /etc/passwd")) {
            val result = evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1")

            assertEquals(command, Verdict.ASK, result.verdict)
            assertCommandGrant(result, command)
            assertNotNull(result.askTitle)
            assertNotNull(result.approvalNote)
            assertNull(result.denyReason)
        }
    }

    @Test
    fun elevationGrant_requiresSameSessionExactCommandAndExplicitElevation() = runTest {
        val pairs = listOf(
            "rm -rf /" to "rm -rf /etc",
            "rm -rf \$(pwd)/build" to "rm -rf \$(pwd)/build-other",
            "cat > /etc/passwd" to "cat > /etc/hosts",
            "cat > /etc/passwd 2>/dev/null" to "cat > /etc/hosts 2>/dev/null",
            "rm -rf \$(pwd)/build 2>/dev/null" to "rm -rf \$(pwd)/build-other 2>/dev/null"
        )
        val evaluator = engine()

        for ((command, otherCommand) in pairs) {
            val approval = evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1")
            coEvery { grants.isAllowed("s1", requireNotNull(approval.sessionGrant)) } returns true

            assertEquals(command, Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1").verdict)
            assertEquals(command, Verdict.DENY, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
            assertEquals(command, Verdict.ASK, evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s2").verdict)
            val other = evaluator.evaluate("Bash", commandArgs(otherCommand, elevate = true), "s1")
            assertEquals(otherCommand, Verdict.ASK, other.verdict)
            assertCommandGrant(other, otherCommand)
            assertNotEquals(approval.sessionGrant, other.sessionGrant)
        }
    }

    @Test
    fun inlineRootCommands_requireApproval() = runTest {
        val evaluator = engine()
        for (command in listOf("echo \$(sudo id)", "echo `su -c id`", "(sudo id)", "echo \"\$(sudo id)\"")) {
            val result = evaluator.evaluate("Bash", commandArgs(command), "s1")
            assertEquals(command, Verdict.ASK, result.verdict)
            assertCommandGrant(result, command)
        }
    }

    @Test
    fun wrappedCatastrophicCommands_requireExplicitElevationBeforeAnyGrant() = runTest {
        val evaluator = engine()
        val commands = listOf(
            "sudo rm -rf /etc",
            "sudo -u root rm -rf /etc",
            "env FOO=bar command sudo rm -rf /etc",
            "sh -c 'rm -rf /etc'",
            "su -c 'rm -rf /etc'",
            "echo \$(rm -rf /etc)",
            "(rm -rf /etc)"
        )
        for (command in commands) {
            coEvery { grants.isAllowed("s1", "root:$command") } returns true
            val requested = evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1")
            coEvery { grants.isAllowed("s1", requireNotNull(requested.sessionGrant)) } returns true
            assertEquals(command, Verdict.DENY, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
            assertEquals(command, Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s1").verdict)
            val approval = evaluator.evaluate("Bash", commandArgs(command, elevate = true), "s2")
            assertEquals(command, Verdict.ASK, approval.verdict)
            assertCommandGrant(approval, command)
        }
    }

    @Test
    fun wrappedAndInlineCommandSegments_respectDeny() = runTest {
        val evaluator = engine(PermissionRule("Bash", "git push", PermissionDecision.DENY))
        for (command in listOf("sudo git push origin main", "sh -c 'git push origin main'", "echo \$(git push origin main)")) {
            assertEquals(command, Verdict.DENY, evaluator.evaluate("Bash", commandArgs(command), "s1").verdict)
        }
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Bash", commandArgs("echo 'git push origin main'"), "s1").verdict)
    }

    @Test
    fun hostRootChannel_closedDeniesEvenWithPriorSessionGrants() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val result = engine().evaluate("Root", commandArgs("id", elevate = true), "s1")
        assertEquals(Verdict.DENY, result.verdict)
        assertEquals("resource:${R.string.root_access_disabled}", result.denyReason)
    }

    @Test
    fun hostRootChannel_defaultsToAllowAndCarriesEnableGeneration() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val result = engine().evaluate("Root", commandArgs("id"), "s1")
        assertEquals(Verdict.ALLOW, result.verdict)
        assertNull(result.sessionGrant)
        assertEquals(42L, result.rootGeneration)
        assertEquals("root-authority", result.rootAuthorityId)
        assertNull(result.shizukuIdentity)
        assertNull(result.askTitle)
        assertNull(result.approvalNote)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun hostRootDenyRulesOverrideTheEnabledChannel() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        val evaluator = engine(PermissionRule("Root", "id", PermissionDecision.DENY))
        assertEquals(Verdict.DENY, evaluator.evaluate("Root", commandArgs("id -u", elevate = true), "s1").verdict)
    }

    @Test
    fun hostRootRecognizableSystemWritesAskButOrdinaryStorageAllowsWithoutElevation() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 9, "root-authority")
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        for (path in listOf("/data", "/sdcard", "/storage/emulated/0", "/system", "/vendor")) {
            val command = "rm -rf $path"
            val expected = if (path in setOf("/sdcard", "/storage/emulated/0")) Verdict.ALLOW else Verdict.ASK
            assertEquals(path, expected, engine().evaluate("Root", commandArgs(command), "s1").verdict)
            val result = engine().evaluate("Root", commandArgs(command, elevate = true), "s1")
            assertEquals(path, expected, result.verdict)
            if (expected == Verdict.ASK) assertHostWriteReview(result, path) else assertNull(result.sessionGrant)
            assertEquals(9L, result.rootGeneration)
            assertEquals("root-authority", result.rootAuthorityId)
        }
    }

    @Test
    fun shizukuSuReferencesAllowButNeverManufactureRootIdentity() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        for (command in listOf(
            "su -c id", "sudo id", "echo \$(su -c id)",
            "if true; then /system/bin/su -c id; fi",
            "if true; then /system/bin/su</dev/null -c id; fi",
            "for n in 1; do su -c id; done",
            "sh -c 'if true; then su -c id; fi'"
        )) {
            val result = engine().evaluate("Shizuku", commandArgs(command, elevate = true), "s1")
            assertEquals(command, Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
            assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
    }

    @Test
    fun hostRootLegacyGrant_doesNotAffectAllowWithFrozenAuthorityMetadata() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns true
        val evaluator = engine()

        for (command in listOf("id", "pm list packages", "su -c id", "echo sudo")) {
            val result = evaluator.evaluate("Root", commandArgs(command), "s1")
            if (command == "pm list packages") assertHostWriteReview(result, command) else {
                assertEquals(command, Verdict.ALLOW, result.verdict)
                assertNull(result.sessionGrant)
            }
            assertEquals(42L, result.rootGeneration)
            assertEquals("root-authority", result.rootAuthorityId)
            assertNull(result.shizukuIdentity)
        }
    }

    @Test
    fun hostRootOrdinaryCommands_doNotNeedGrantsInEitherSession() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns true
        val evaluator = engine()

        assertEquals(Verdict.ALLOW, evaluator.evaluate("Root", commandArgs("id"), "s1").verdict)
        val other = evaluator.evaluate("Root", commandArgs("id"), "s2")
        assertEquals(Verdict.ALLOW, other.verdict)
        assertNull(other.sessionGrant)
        assertEquals(42L, other.rootGeneration)
        assertEquals("root-authority", other.rootAuthorityId)
    }

    @Test
    fun hostRootCloseAndReopen_returnsOnlyTheCurrentGeneration() = runTest {
        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns true
        val evaluator = engine()
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Root", commandArgs("id"), "s1").verdict)

        coEvery { rootManager.accessSnapshot() } returns RootAccessState(false, 43, "root-authority")
        val closed = evaluator.evaluate("Root", commandArgs("id"), "s1")
        assertEquals(Verdict.DENY, closed.verdict)
        assertNull(closed.sessionGrant)

        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 44, "root-authority")
        val reopened = evaluator.evaluate("Root", commandArgs("id"), "s1")
        assertEquals(Verdict.ALLOW, reopened.verdict)
        assertNull(reopened.sessionGrant)
        assertEquals(44L, reopened.rootGeneration)
        assertEquals("root-authority", reopened.rootAuthorityId)
    }

    @Test
    fun hostRootAllow_usesActualLocalAuthorityRatherThanPriorGrantMetadata() = runTest {
        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns true
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "other-local-authority")

        val result = engine().evaluate("Root", commandArgs("id"), "s1")

        assertEquals(Verdict.ALLOW, result.verdict)
        assertNull(result.sessionGrant)
        assertEquals("other-local-authority", result.rootAuthorityId)
        assertEquals(42L, result.rootGeneration)
    }

    @Test
    fun hostRootChannel_requiresLoadedNonBlankAuthorityEvenWithAllGrants() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        val evaluator = engine()
        for (authority in listOf("", " ", "\t")) {
            coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, authority)
            val result = evaluator.evaluate("Root", commandArgs("id", elevate = true), "s1")
            assertEquals(authority, Verdict.DENY, result.verdict)
            assertEquals("resource:${R.string.root_access_disabled}", result.denyReason)
            assertNull(result.sessionGrant)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
    }

    @Test
    fun legacyPrivilegedGrants_doNotReplaceEitherHostChannelsActualIdentity() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        for (legacy in listOf("tool:Shizuku", "root:id", "root:su -c id", "tool:Root", "root:root-authority:42")) {
            coEvery { grants.isAllowed("s1", legacy) } returns true
        }
        val evaluator = engine()

        val root = evaluator.evaluate("Root", commandArgs("id"), "s1")
        val shizukuRoot = evaluator.evaluate("Shizuku", commandArgs("id"), "s1")
        assertEquals(Verdict.ALLOW, root.verdict)
        assertNull(root.sessionGrant)
        assertEquals(42L, root.rootGeneration)
        assertEquals("root-authority", root.rootAuthorityId)
        assertEquals(Verdict.ALLOW, shizukuRoot.verdict)
        assertNull(shizukuRoot.sessionGrant)
        assertEquals(ShizukuIdentity(0, "root-connection"), shizukuRoot.shizukuIdentity)
    }

    @Test
    fun independentRootAndRootShizuku_allowsRetainDistinctAuthorityTypes() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        val evaluator = engine()
        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns true

        assertEquals(Verdict.ALLOW, evaluator.evaluate("Root", commandArgs("id"), "s1").verdict)
        val shizukuRoot = evaluator.evaluate("Shizuku", commandArgs("id"), "s1")
        assertEquals(Verdict.ALLOW, shizukuRoot.verdict)
        assertNull(shizukuRoot.sessionGrant)
        assertNull(shizukuRoot.rootGeneration)
        assertNull(shizukuRoot.rootAuthorityId)
        assertEquals(ShizukuIdentity(0, "root-connection"), shizukuRoot.shizukuIdentity)

        coEvery { grants.isAllowed("s1", "tool:Root:root-authority:42") } returns false
        coEvery { grants.isAllowed("s1", "tool:Shizuku:0:root-connection") } returns true
        assertEquals(Verdict.ALLOW, evaluator.evaluate("Shizuku", commandArgs("id"), "s1").verdict)
        val root = evaluator.evaluate("Root", commandArgs("id"), "s1")
        assertEquals(Verdict.ALLOW, root.verdict)
        assertEquals(42L, root.rootGeneration)
        assertEquals("root-authority", root.rootAuthorityId)
        assertNull(root.shizukuIdentity)
    }

    @Test
    fun shizukuIdentityChange_returnsActualUidEvenOnMatchingConnectionId() = runTest {
        coEvery { grants.isAllowed("s1", "tool:Shizuku") } returns true
        coEvery { grants.isAllowed("s1", "tool:Shizuku:2000:shell-connection") } returns true
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "shell-connection")

        val result = engine().evaluate("Shizuku", commandArgs("id"), "s1")

        assertEquals(Verdict.ALLOW, result.verdict)
        assertNull(result.sessionGrant)
        assertEquals(ShizukuIdentity(0, "shell-connection"), result.shizukuIdentity)
        assertNull(result.askTitle)
        assertNull(result.approvalNote)
    }

    @Test
    fun shizukuConnectionChanges_denyUnknownAndCarryOnlyActualNewConnection() = runTest {
        val evaluator = engine()
        for (uid in listOf(2000, 0)) {
            coEvery { grants.isAllowed("s1", "tool:Shizuku:$uid:first-connection") } returns true
            every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(uid, "first-connection")
            assertEquals(Verdict.ALLOW, evaluator.evaluate("Shizuku", commandArgs("id"), "s1").verdict)

            every { shizukuManager.accessSnapshot() } returns null
            assertEquals(Verdict.DENY, evaluator.evaluate("Shizuku", commandArgs("id"), "s1").verdict)

            every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(uid, "second-connection")
            val changed = evaluator.evaluate("Shizuku", commandArgs("id"), "s1")
            assertEquals(Verdict.ALLOW, changed.verdict)
            assertNull(changed.sessionGrant)
            assertEquals(ShizukuIdentity(uid, "second-connection"), changed.shizukuIdentity)
        }
    }

    @Test
    fun shizukuUnknownIdentity_deniesDespiteExistingSessionGrants() = runTest {
        every { shizukuManager.accessSnapshot() } returns null
        coEvery { grants.isAllowed(any(), any()) } returns true
        val evaluator = engine()
        for (command in listOf("id", "su -c id", "rm -rf /data")) {
            val result = evaluator.evaluate("Shizuku", commandArgs(command, elevate = true), "s1")
            assertEquals(command, Verdict.DENY, result.verdict)
            assertEquals("resource:${R.string.shizuku_identity_unavailable}", result.denyReason)
            assertNull(result.sessionGrant)
            assertNull(result.shizukuIdentity)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
    }

    @Test
    fun rootShizuku_allowsRootReferencesButKeepsFrozenRootIdentity() = runTest {
        val identity = ShizukuIdentity(0, "root-connection")
        every { shizukuManager.accessSnapshot() } returns identity
        val evaluator = engine()
        for (command in listOf("id", "su -c id", "sudo id", "echo sudo", "echo \$(su -c id)", "sh -c 'su -c id'")) {
            val result = evaluator.evaluate("Shizuku", commandArgs(command), "s1")
            assertEquals(command, Verdict.ALLOW, result.verdict)
            assertNull(result.sessionGrant)
            assertEquals(identity, result.shizukuIdentity)
            assertNull(result.rootGeneration)
            assertNull(result.rootAuthorityId)
        }
    }

    @Test
    fun rootShizuku_systemWritesAskRegardlessOfElevationAndOrdinaryStorageAllows() = runTest {
        val identity = ShizukuIdentity(0, "root-connection")
        every { shizukuManager.accessSnapshot() } returns identity
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for (path in listOf("/data", "/sdcard", "/storage/emulated/0", "/system", "/vendor", "/product", "/odm", "/metadata", "/persist")) {
            for (command in listOf("rm -rf $path", "su -c 'rm -rf $path'")) {
                val expected = if (path in setOf("/sdcard", "/storage/emulated/0")) Verdict.ALLOW else Verdict.ASK
                val ordinary = evaluator.evaluate("Shizuku", commandArgs(command), "s1")
                assertEquals(command, expected, ordinary.verdict)
                assertNull(ordinary.denyReason)
                if (expected == Verdict.ASK) assertHostWriteReview(ordinary, command) else assertNull(ordinary.sessionGrant)
                assertEquals(identity, ordinary.shizukuIdentity)

                val elevated = evaluator.evaluate("Shizuku", commandArgs(command, elevate = true), "s1")
                assertEquals(command, expected, elevated.verdict)
                if (expected == Verdict.ASK) assertHostWriteReview(elevated, command) else assertNull(elevated.sessionGrant)
                assertEquals(identity, elevated.shizukuIdentity)
                if (expected == Verdict.ASK) {
                    assertEquals("resource:${R.string.tool_host_system_file_confirmation_title}", elevated.askTitle)
                    assertNotNull(elevated.approvalNote)
                } else {
                    assertNull(elevated.askTitle)
                    assertNull(elevated.approvalNote)
                }
            }
        }
    }

    @Test
    fun shizukuShellLegacyGrantsAndElevation_doNotBypassWritesOrUnknownReview() = runTest {
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for (command in listOf("rm -rf /", "cat > /etc/passwd", "rm -rf \$(pwd)/build")) {
            assertHostWriteReview(evaluator.evaluate("Shizuku", commandArgs(command), "s1"), command)
            val result = evaluator.evaluate("Shizuku", commandArgs(command, elevate = true), "s1")
            assertHostWriteReview(result, command)
            assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
        }
    }

    @Test
    fun rootShizuku_denyRulesPrecedeRootIdentityAndAlwaysGrants() = runTest {
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        coEvery { grants.isAllowed(any(), any()) } returns true
        for (pattern in listOf("*", "id")) {
            val result = engine(PermissionRule("Shizuku", pattern, PermissionDecision.DENY))
                .evaluate("Shizuku", commandArgs("su -c id", elevate = true), "s1")
            assertEquals(pattern, Verdict.DENY, result.verdict)
            assertNull(result.sessionGrant)
            assertNull(result.shizukuIdentity)
        }
    }

    @Test
    fun hostRootRelativeRm_unknownDirectoryNeedsSourceReviewWithoutElevation() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for (toolName in listOf("Root", "Shizuku")) {
            for (command in listOf(
                "rm file.txt", "rm -rf build", "rm -f data/local/tmp/scratch",
                "rm -rf ../data", "rm -rf data/../data", "rm -rf ./data/local/tmp/scratch"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command), "s1")
                assertHostWriteReview(result, "$toolName: $command")
                assertTrue(result.hostSystemTargets.isEmpty())
                assertTrue(result.hostSystemUncertainties.isNotEmpty())
            }
        }
    }

    @Test
    fun hostRootRelativeRm_elevationDoesNotBypassReviewOrChangeFrozenIdentity() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val identity = ShizukuIdentity(0, "root-connection")
        every { shizukuManager.accessSnapshot() } returns identity
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for (toolName in listOf("Root", "Shizuku")) {
            for (command in listOf(
                "rm file.txt", "rm -rf build", "rm -f data/local/tmp/scratch",
                "rm -rf ../data", "rm -rf data/../data", "rm -rf ./data/local/tmp/scratch"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command, elevate = true), "s1")
                assertHostWriteReview(result, "$toolName: $command")
                assertTrue(result.hostSystemUncertainties.isNotEmpty())
                if (toolName == "Root") {
                    assertEquals(42L, result.rootGeneration)
                    assertEquals("root-authority", result.rootAuthorityId)
                    assertNull(result.shizukuIdentity)
                } else {
                    assertEquals(identity, result.shizukuIdentity)
                    assertNull(result.rootGeneration)
                    assertNull(result.rootAuthorityId)
                }
            }
        }
    }

    @Test
    fun hostRootRelativeRm_ambiguousDirectoryChangesNeedReviewEvenWithoutRecognizableTargets() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        coEvery { grants.isAllowed(any(), any()) } returns true
        keepOnlyLegacyGrants()
        val evaluator = engine()
        for (toolName in listOf("Root", "Shizuku")) {
            for ((command, expected) in listOf(
                "cd /; rm -f data/local/tmp/scratch" to Verdict.ASK,
                "cd /data && rm -f local/tmp/scratch" to Verdict.ALLOW,
                "cd /tmp; rm -f ../data/local/tmp/scratch" to Verdict.ASK,
                "sh -c 'cd /; rm -f data/local/tmp/scratch'" to Verdict.ASK,
                "su -c 'cd /; rm -f data/local/tmp/scratch'" to Verdict.ASK,
                "cd /; command rm -f data/local/tmp/scratch" to Verdict.ASK,
                "cd /system; rm -f probe" to Verdict.ASK,
                "sh -c 'cd /sys; command rm -f probe'" to Verdict.ASK
            )) {
                for (elevate in listOf(false, true)) {
                    val result = evaluator.evaluate(toolName, commandArgs(command, elevate = elevate), "s1")
                    assertEquals("$toolName: $command elevate=$elevate", expected, result.verdict)
                    assertNull(result.denyReason)
                    if (expected == Verdict.ASK) assertHostWriteReview(result, command) else assertNull(result.sessionGrant)
                    assertEquals(expected == Verdict.ASK, result.hostSystemTargets.isNotEmpty() || result.hostSystemUncertainties.isNotEmpty())
                }
            }
        }
    }

    @Test
    fun hostRootRelativeRm_explicitDenyPrecedesElevationAndAlwaysGrants() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        every { shizukuManager.accessSnapshot() } returns ShizukuIdentity(0, "root-connection")
        coEvery { grants.isAllowed(any(), any()) } returns true
        for (toolName in listOf("Root", "Shizuku")) {
            val evaluator = engine(PermissionRule(toolName, "rm", PermissionDecision.DENY))
            for (elevate in listOf(false, true)) {
                val result = evaluator.evaluate(toolName, commandArgs("cd /; rm -f data/local/tmp/scratch", elevate = elevate), "s1")
                assertEquals("$toolName elevate=$elevate", Verdict.DENY, result.verdict)
                assertEquals("resource:${R.string.tool_command_rule_denied_detail}", result.denyReason)
                assertNull(result.sessionGrant)
                assertNull(result.rootGeneration)
                assertNull(result.rootAuthorityId)
                assertNull(result.shizukuIdentity)
            }
        }
    }

    @Test
    fun hostRootAbsoluteOrdinaryRm_doesNotNeedElevationOrAnyLegacyGrant() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val identity = ShizukuIdentity(0, "root-connection")
        every { shizukuManager.accessSnapshot() } returns identity
        val evaluator = engine()
        for ((toolName, grant) in listOf(
            "Root" to "tool:Root:root-authority:42",
            "Shizuku" to "tool:Shizuku:0:root-connection"
        )) {
            for (command in listOf(
                "rm -f /tmp/build/scratch", "rm -rf /root/workspace/build",
                "cd /data; rm -f /tmp/build/scratch"
            )) {
                coEvery { grants.isAllowed("s1", grant) } returns false
                val approval = evaluator.evaluate(toolName, commandArgs(command), "s1")
                assertEquals("$toolName: $command", Verdict.ALLOW, approval.verdict)
                assertNull(approval.sessionGrant)

                coEvery { grants.isAllowed("s1", grant) } returns true
                for (elevate in listOf(false, true)) {
                    val result = evaluator.evaluate(toolName, commandArgs(command, elevate = elevate), "s1")
                    assertEquals("$toolName: $command elevate=$elevate", Verdict.ALLOW, result.verdict)
                    assertNull(result.denyReason)
                    assertNull(result.sessionGrant)
                    if (toolName == "Root") {
                        assertEquals(42L, result.rootGeneration)
                        assertEquals("root-authority", result.rootAuthorityId)
                        assertNull(result.shizukuIdentity)
                    } else {
                        assertEquals(identity, result.shizukuIdentity)
                        assertNull(result.rootGeneration)
                        assertNull(result.rootAuthorityId)
                    }
                }
            }
        }
    }

    @Test
    fun relativeRm_legacyShellAllowsButShizukuUnknownDirectoryNeedsReview() = runTest {
        val evaluator = engine()
        for (toolName in listOf("Bash", "terminal", "Shizuku")) {
            for (command in listOf(
                "rm file.txt", "rm -rf build", "rm -f data/local/tmp/scratch",
                "rm -rf ../data", "rm -rf data/../data", "cd /; rm -f data/local/tmp/scratch"
            )) {
                val result = evaluator.evaluate(toolName, commandArgs(command, toolName), "s1")
                assertNull(result.denyReason)
                if (toolName == "Shizuku") {
                    assertHostWriteReview(result, "$toolName: $command")
                    assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
                } else {
                    assertEquals("$toolName: $command", Verdict.ALLOW, result.verdict)
                    assertNull(result.sessionGrant)
                }
            }
        }
        coEvery { grants.isAllowed("s1", "tool:Shizuku:2000:shell-connection") } returns true
        for (elevate in listOf(false, true)) {
            val result = evaluator.evaluate("Shizuku", commandArgs("cd /; rm -f data/local/tmp/scratch", elevate = elevate), "s1")
            assertHostWriteReview(result, "legacy grant does not approve unknown directory")
            assertEquals(ShizukuIdentity(2000, "shell-connection"), result.shizukuIdentity)
            assertNull(result.denyReason)
        }
    }

    @Test
    fun approvalWithoutSessionId_neverOffersSessionGrant() = runTest {
        coEvery { rootManager.accessSnapshot() } returns RootAccessState(true, 42, "root-authority")
        val evaluator = engine()
        val calls = listOf(
            "Root" to commandArgs("touch /sys/probe"),
            "Shizuku" to commandArgs("touch /sys/probe"),
            "Bash" to commandArgs("sudo id"),
            "terminal" to commandArgs("su -c id", "terminal"),
            "Bash" to commandArgs("rm -rf /", elevate = true),
            "Bash" to commandArgs("rm -rf \$(pwd)/build", elevate = true)
        )

        for (sessionId in listOf(null, "", "  ")) {
            for ((toolName, args) in calls) {
                val result = evaluator.evaluate(toolName, args, sessionId)

                assertEquals("$toolName $args session=$sessionId", Verdict.ASK, result.verdict)
                assertNull(result.sessionGrant)
            }
        }
    }
}
