package com.aicode.feature.git.domain

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.git.domain.model.GitGraph
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class GitRepositoryGraphOrderingIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class History(
        val directory: File,
        val hashes: Map<String, String>,
        val parents: Map<String, List<String>>
    )

    @Test
    fun graphAndAppendKeepClockSkewedHistoryInTopologicalOrder() = runTest {
        val history = createClockSkewedHistory()
        val defaultOrder = git(history.directory, "log", "--format=%H").lineSequence()
            .filter { it.isNotBlank() }.toList()
        val forkPosition = defaultOrder.indexOf(history.hashes.getValue("F"))
        assertEquals(history.hashes.values.toSet(), defaultOrder.toSet())
        assertTrue(
            "The clock-skewed fixture must expose a parent before one of its children without --topo-order",
            listOf("A", "B").any { forkPosition < defaultOrder.indexOf(history.hashes.getValue(it)) }
        )
        val engine = mockk<CommandEngine>()
        val workspace = mockk<WorkspaceRepository>()
        val commands = mutableListOf<String>()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            val command = firstArg<String>()
            val directory = File(requireNotNull(secondArg<String?>())).canonicalFile
            assertEquals(history.directory.canonicalFile, directory)
            commands += command
            execute(directory, listOf("/bin/sh", "-c", command))
        }
        val repo = gitRepositoryForTest(engine, workspace, ExecutionModeHolder(), history.directory.absolutePath)

        val oneShot = repo.graph(limit = 10)
        val first = repo.graph(limit = 2)
        val second = repo.graphAppend(first.commits, limit = 2)
        val last = repo.graphAppend(second.commits, limit = 2)

        assertEquals(listOf(2, 4, 5), listOf(first, second, last).map { it.commits.size })
        assertTrue(first.hasMore)
        assertTrue(second.hasMore)
        assertFalse(last.hasMore)
        assertFalse(oneShot.hasMore)
        assertEquals(oneShot.commits.take(2), first.commits)
        assertEquals(oneShot.commits.take(4), second.commits)
        assertEquals(oneShot, last)
        assertEquals(history.hashes.values.toSet(), last.commits.map { it.hash }.toSet())
        assertEquals(5, last.commits.map { it.hash }.distinct().size)
        for (graph in listOf(oneShot, first, second, last)) {
            assertParentsAfterChildren(graph, history)
        }
        assertEquals(4, commands.size)
        assertTrue(commands.all { it.contains("--topo-order") })
    }

    private fun assertParentsAfterChildren(graph: GitGraph, history: History) {
        val positions = graph.commits.mapIndexed { index, commit -> commit.hash to index }.toMap()
        for (commit in graph.commits) {
            assertEquals(history.parents.getValue(commit.hash), commit.parents)
            for (parent in commit.parents) {
                positions[parent]?.let { parentPosition ->
                    assertTrue("A child must appear before its parent", positions.getValue(commit.hash) < parentPosition)
                }
            }
        }
    }

    private fun createClockSkewedHistory(): History {
        val directory = temporary.newFolder("repo")
        git(directory, "init", "--quiet")
        val tree = git(directory, "mktree").trim()
        fun commit(subject: String, date: String, vararg parents: String): String {
            val arguments = listOf(
                "git", "-c", "user.name=Graph Fixture", "-c", "user.email=graph-fixture@example.invalid",
                "-c", "commit.gpgSign=false", "commit-tree", tree
            ) + parents.flatMap { listOf("-p", it) } + listOf("-m", subject)
            return execute(
                directory,
                arguments,
                mapOf("GIT_AUTHOR_DATE" to date, "GIT_COMMITTER_DATE" to date)
            ).output.trim()
        }
        val root = commit("R", "2020-01-01T00:00:00+0000")
        val fork = commit("F", "2020-01-05T00:00:00+0000", root)
        val a = commit("A", "2020-01-02T00:00:00+0000", fork)
        val b = commit("B", "2020-01-03T00:00:00+0000", fork)
        val merge = commit("M", "2020-01-06T00:00:00+0000", a, b)
        git(directory, "update-ref", "refs/heads/main", merge)
        git(directory, "symbolic-ref", "HEAD", "refs/heads/main")
        return History(
            directory,
            mapOf("R" to root, "F" to fork, "A" to a, "B" to b, "M" to merge),
            mapOf(root to emptyList(), fork to listOf(root), a to listOf(fork), b to listOf(fork), merge to listOf(a, b))
        )
    }

    private fun git(directory: File, vararg arguments: String): String =
        execute(directory, listOf("git") + arguments).output

    private fun execute(
        directory: File,
        arguments: List<String>,
        environment: Map<String, String> = emptyMap()
    ): CommandResult {
        val builder = ProcessBuilder(arguments).directory(directory).redirectErrorStream(true)
        builder.environment().apply {
            keys.filter { it.startsWith("GIT_") }.forEach { remove(it) }
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_TEMPLATE_DIR", "")
            put("GIT_AUTHOR_NAME", "Graph Fixture")
            put("GIT_AUTHOR_EMAIL", "graph-fixture@example.invalid")
            put("GIT_COMMITTER_NAME", "Graph Fixture")
            put("GIT_COMMITTER_EMAIL", "graph-fixture@example.invalid")
            putAll(environment)
        }
        val process = builder.start()
        return try {
            process.outputStream.close()
            assertTrue("Timed out running Git in the isolated fixture", process.waitFor(10, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val result = CommandResult(output, process.exitValue())
            assertEquals("Git fixture command failed: $output", 0, result.exitCode)
            result
        } finally {
            process.destroyForcibly()
        }
    }
}
