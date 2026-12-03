package com.aicode.feature.git.domain

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitIdentityScopeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val modes = ExecutionModeHolder()
    private val workspace = mockk<WorkspaceRepository>()
    private val engine = mockk<CommandEngine>()
    private val factory = mockk<WorkspaceExecutionContextFactory>()
    private val settings = mockk<ContainerSettingsRepository>()
    private val commands = mutableListOf<Pair<String, String?>>()
    private lateinit var home: File
    private lateinit var root: File
    private lateinit var selection: MutableStateFlow<WorkspaceRepository.Selection>
    private lateinit var repository: GitRepository

    private fun shell(command: String, cwd: File = root): CommandResult {
        val builder = ProcessBuilder("sh", "-c", command).directory(cwd).redirectErrorStream(true)
        builder.environment().apply {
            keys.filter { it.startsWith("GIT_") }.forEach(::remove)
            put("HOME", home.absolutePath)
            put("XDG_CONFIG_HOME", File(home, "xdg").absolutePath)
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_TERMINAL_PROMPT", "0")
        }
        val process = builder.start()
        try {
            assertTrue("Git fixture timed out", process.waitFor(5, TimeUnit.SECONDS))
            return CommandResult(process.inputStream.bufferedReader().use { it.readText() }, process.exitValue())
        } finally {
            process.destroyForcibly()
        }
    }

    private fun config(scope: String, key: String, cwd: File = root): String =
        shell("git config $scope --get $key", cwd).output.trim()

    @Before fun prepare() {
        home = temporary.newFolder("home")
        root = temporary.newFolder("workspace")
        assertEquals(0, shell("git init -q").exitCode)
        selection = MutableStateFlow(WorkspaceRepository.Selection(Workspace("fixture", root.absolutePath, WorkspaceType.INTERNAL)))
        every { workspace.selection } returns selection
        every { workspace.currentPath() } answers { selection.value.workspace!!.path }
        every { settings.activeProfileSelectionRevision } returns 0L
        every { settings.profileConfigurationRevision } returns 0L
        coEvery { factory.freeze(any(), any(), any()) } answers {
            val check = thirdArg<(() -> Unit)?>() ?: {}
            check()
            WorkspaceExecutionContext(modes.currentMode(), "git-identity-fixture", mockk(), null, null,
                runtimeOwner = secondArg<RuntimeOwner?>(), checkSource = check)
        }
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            commands += firstArg<String>() to secondArg<String?>()
            shell(firstArg(), File(requireNotNull(secondArg<String?>())))
        }
        repository = GitRepository(engine, workspace, modes, factory, settings)
    }

    @Test fun existingLocalNameKeepsBothNewIdentityFieldsLocalAndGlobalUntouched() = runTest {
        assertEquals(0, shell("git config --global user.name 'global name'; git config --global user.email global@example.invalid; git config --local user.name 'old local'").exitCode)
        repository.setUserIdentity("new local", "local@example.invalid")
        assertEquals("new local", config("--local", "user.name"))
        assertEquals("local@example.invalid", config("--local", "user.email"))
        assertEquals("global name", config("--global", "user.name"))
        assertEquals("global@example.invalid", config("--global", "user.email"))
    }

    @Test fun existingLocalEmailKeepsBothFieldsLocalWhenLocalNameIsMissing() = runTest {
        assertEquals(0, shell("git config --local user.email old@example.invalid").exitCode)
        repository.setUserIdentity("new name", "new@example.invalid")
        assertEquals("new name", config("--local", "user.name"))
        assertEquals("new@example.invalid", config("--local", "user.email"))
        assertFalse(File(home, ".gitconfig").exists())
    }

    @Test fun missingLocalIdentityWritesBothFieldsToGlobalConfig() = runTest {
        repository.setUserIdentity("global saved", "global-saved@example.invalid")
        assertEquals("global saved", config("--global", "user.name"))
        assertEquals("global-saved@example.invalid", config("--global", "user.email"))
        assertEquals("", config("--local", "user.name"))
        assertEquals("", config("--local", "user.email"))
    }

    @Test fun blankNameIsPreservedAndEmailUsesExistingNamesLocalScope() = runTest {
        assertEquals(0, shell("git config --local user.name 'keep local name'").exitCode)
        repository.setUserIdentity("  ", "new@example.invalid")
        assertEquals("keep local name", config("--local", "user.name"))
        assertEquals("new@example.invalid", config("--local", "user.email"))
        assertFalse(File(home, ".gitconfig").exists())
    }

    @Test fun blankEmailIsPreservedAndNameUsesExistingEmailsLocalScope() = runTest {
        assertEquals(0, shell("git config --local user.email keep@example.invalid").exitCode)
        repository.setUserIdentity("new name", " ")
        assertEquals("new name", config("--local", "user.name"))
        assertEquals("keep@example.invalid", config("--local", "user.email"))
        assertFalse(File(home, ".gitconfig").exists())
    }

    @Test fun entirelyBlankIdentityDoesNotRunGitOrCreateConfiguration() = runTest {
        repository.setUserIdentity(" ", "")
        assertTrue(commands.isEmpty())
        assertFalse(File(home, ".gitconfig").exists())
    }

    @Test fun staleSelectedRepositoryCannotWriteOutsideTheCurrentWorkspace() = runTest {
        val sibling = temporary.newFolder("workspace-other")
        assertEquals(0, shell("git init -q; git config --local user.name 'sibling name'", sibling).exitCode)
        assertEquals(0, shell("git config --local user.email original@example.invalid").exitCode)
        repository.setRepoPath(sibling.absolutePath)
        val operation = repository.captureOperation()
        repository.setUserIdentity("current workspace", "current@example.invalid", operation)
        assertEquals(root.absolutePath, operation.repoRoot)
        assertEquals("current workspace", config("--local", "user.name"))
        assertEquals("sibling name", config("--local", "user.name", sibling))
        assertEquals("", config("--local", "user.email", sibling))
        assertTrue(commands.all { it.second == root.absolutePath })
    }

    @Test fun selectedChildRepositoryControlsBothReadbackAndWriteScope() = runTest {
        val child = File(root, "child repo").apply { mkdirs() }
        assertEquals(0, shell("git init -q; git config --local user.email child-old@example.invalid", child).exitCode)
        repository.setRepoPath(child.absolutePath)
        val operation = repository.captureOperation()
        repository.setUserIdentity("child saved", "child@example.invalid", operation)
        assertEquals("child saved", repository.getUserName(operation))
        assertEquals("child@example.invalid", repository.getUserEmail(operation))
        assertEquals("", config("--local", "user.name"))
        assertEquals("", config("--local", "user.email"))
        assertTrue(commands.all { it.second == child.absolutePath })
    }
}
