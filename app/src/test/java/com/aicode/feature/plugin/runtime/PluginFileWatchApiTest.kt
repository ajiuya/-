package com.aicode.feature.plugin.runtime

import com.aicode.core.watch.ChangeKind
import com.aicode.core.watch.ChangeRoot
import com.aicode.core.watch.FileChange
import com.aicode.core.watch.FileChangeBatch
import com.aicode.core.watch.FileChangeHub
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.presentation.PluginPageFileSubscriptions
import com.aicode.feature.plugin.presentation.PluginPageScripts
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.FileBackendRouting
import com.aicode.feature.workspace.domain.LocalFileAccess
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginFileWatchApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val data by lazy { temporary.newFolder("data") }
    private val capture by lazy { PluginCapture(PluginRecord("fixture.watcher", "1.0.0", true, 1,
        archiveSha256 = "archive", manifestSha256 = "manifest", fileHashes = emptyMap(), installRevision = "revision", contentHash = "hash"),
        mockk(), PluginContent(), temporary.newFolder("install"), {}, {}) }
    private fun context(source: Any = "same", execution: WorkspaceExecutionContext? = null, workspacePath: String = "") =
        PluginInvocationContext(capture, execution, workspacePath, null, data, MutableSharedFlow(), sourceIdentity = source,
            runtimeOwner = execution?.runtimeOwner) {}
    private fun watch(id: String) = buildJsonObject { put("subscriptionId", id); put("path", "data://") }

    @Test fun watchRejectsAStaleContextKeyBeforeStrictParameterParsing() = runBlocking<Unit> {
        val hub = mockk<FileChangeHub>()
        val gateway = mockk<PluginHostGateway>()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        val service = PluginFileWatchApi(Provider { gateway }, PluginFileBridge(FileBackendRouting()), hub)
        val owner = context()
        try {
            val stale = buildJsonObject {
                put("subscriptionId", "watch")
                put("path", "data://")
                put("contextKey", "not-the-current-key")
            }
            try {
                service.watch(owner, "page", stale)
                fail("Expected stale context")
            } catch (failure: PluginHostException) {
                assertEquals("STALE_CONTEXT", failure.code)
            }
            val unknown = buildJsonObject {
                put("subscriptionId", "watch")
                put("path", "data://")
                put("unknown", true)
            }
            try {
                service.watch(owner, "page", unknown)
                fail("Expected strict parameter failure")
            } catch (failure: PluginHostException) {
                assertEquals("PARAM_INVALID", failure.code)
            }
        } finally {
            owner.close()
        }
    }

    @Test fun closingDuringAuthorizationCannotLeaveALateWatchRegistered() = runBlocking<Unit> {
        val source = MutableSharedFlow<FileChangeBatch>()
        val hub = mockk<FileChangeHub>()
        every { hub.watchHostDir(any(), any(), any(), any(), any(), any(), any()) } returns source
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = mockk<PluginHostGateway>()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        val service = PluginFileWatchApi(Provider { gateway }, PluginFileBridge(FileBackendRouting()), hub)
        val owner = context()
        val page = PluginPageFileSubscriptions(service, owner, this) { _, _, _ -> fail("Closed page received changes") }
        try {
            val pending = async { runCatching { page.call("fs.watch", watch("one")) } }
            withTimeout(5000) { entered.await() }
            page.close()
            release.complete(Unit)
            val result = withTimeout(5000) { pending.await() }
            assertEquals("CONTEXT_CHANGED", (result.exceptionOrNull() as PluginHostException).code)
            assertEquals(0, source.subscriptionCount.value)
            verify(exactly = 0) { hub.watchHostDir(any(), any(), any(), any(), any(), any(), any()) }
        } finally { release.complete(Unit); page.close(); owner.close() }
    }

    @Test fun pageLifetimeOutlivesWatchCallAndInvisiblePageReleasesAndResumesOwnedRoot() = runBlocking<Unit> {
        val hub = mockk<FileChangeHub>()
        val source = MutableSharedFlow<FileChangeBatch>()
        every { hub.watchHostDir(any(), any(), any(), any(), any(), any(), any()) } returns source
        val gateway = mockk<PluginHostGateway>()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        val service = PluginFileWatchApi(Provider { gateway }, PluginFileBridge(FileBackendRouting()), hub)
        val received = Channel<PluginFileWatchEvent>(Channel.UNLIMITED)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) { service.events.collect { received.send(it) } }
        try {
            val owner = context()
            service.watch(owner, "page-uuid", watch("one"))
            withTimeout(5000) { source.subscriptionCount.first { it == 1 } }
            val batch = FileChangeBatch(listOf(FileChange(ChangeRoot.OTHER, data.resolve("a").path, "data://a", ChangeKind.CREATED)))
            source.emit(batch)
            val event = withTimeout(5000) { received.receive() }
            assertSame(owner, event.sourceContext); assertSame(batch, event.batch); assertTrue(service.isCurrent(event))
            source.emit(FileChangeBatch(listOf(FileChange(ChangeRoot.OTHER, data.resolve("a").path, "data:///a", ChangeKind.MODIFIED))))
            assertEquals("data://a", withTimeout(5000) { received.receive() }.batch.changes.single().containerPath)
            try {
                service.unwatchRequest(owner, "page-uuid", buildJsonObject {
                    put("subscriptionId", "one"); put("contextKey", "stale")
                })
                fail("A stale unwatch must not remove the subscription")
            } catch (failure: PluginHostException) { assertEquals("STALE_CONTEXT", failure.code) }
            assertTrue(service.isCurrent(event))
            service.setPageVisible("page-uuid", false)
            assertFalse(service.isCurrent(event))
            withTimeout(5000) { source.subscriptionCount.first { it == 0 } }
            service.setPageVisible("page-uuid", true)
            withTimeout(5000) { source.subscriptionCount.first { it == 1 } }
            assertFalse(service.isCurrent(event))
            source.emit(batch)
            assertTrue(service.isCurrent(withTimeout(5000) { received.receive() }))
            service.closePage("page-uuid")
            withTimeout(5000) { source.subscriptionCount.first { it == 0 } }
            verify(exactly = 2) { hub.watchHostDir(data, "data://", any(), false, any(), any(), any()) }
        } finally { service.closePage("page-uuid"); observer.cancelAndJoin() }
    }

    @Test fun guestDirectoryWithoutAWatchBackendIsRejectedInsteadOfOpeningAnSshWatch() = runBlocking<Unit> {
        val fixture = PluginChrootFileFixture(temporary.newFolder("guest"), temporary.newFolder("host"),
            com.aicode.feature.workspace.domain.LocalFolderSnapshot.EMPTY)
        val owner = context(execution = fixture.execution, workspacePath = fixture.hostWorkspace.path)
        val service = PluginFileWatchApi(Provider { error("Unavailable watch must not prompt") },
            PluginFileBridge(FileBackendRouting()), mockk())
        try {
            service.watch(owner, "page", buildJsonObject {
                put("subscriptionId", "one"); put("path", "/root/workspace"); put("contextKey", owner.contextKey)
            })
            fail("Guest-only directory has no host or SSH monitor")
        } catch (failure: PluginHostException) {
            assertEquals("WATCH_UNAVAILABLE", failure.code)
        } finally { service.closePage("page"); owner.close() }
    }

    @Test fun pageChangesCarryContextKeyAndLogicalPathWithoutHostPhysicalPaths() = runBlocking<Unit> {
        val hub = mockk<FileChangeHub>()
        val source = MutableSharedFlow<FileChangeBatch>()
        every { hub.watchHostDir(any(), any(), any(), any(), any(), any(), any()) } returns source
        val gateway = mockk<PluginHostGateway>()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        val service = PluginFileWatchApi(Provider { gateway }, PluginFileBridge(FileBackendRouting()), hub)
        val workspace = temporary.newFolder("watch-workspace")
        val rootfs = temporary.newFolder("watch-rootfs")
        val aicode = temporary.newFolder("watch-aicode")
        workspace.resolve("watch-sentinel").mkdir()
        val mapper = mockk<WorkspacePathMapper>()
        every { mapper.resolveFile(any(), any()) } answers {
            val path = firstArg<String>()
            val entry = when {
                path == "~/workspace" -> workspace
                path.startsWith("~/workspace/") -> File(workspace, path.removePrefix("~/workspace/"))
                path.startsWith('/') -> File(rootfs, path.removePrefix("/"))
                else -> File(workspace, path)
            }
            if (secondArg<Boolean>()) entry.canonicalFile else File(entry.parentFile.canonicalFile, entry.name)
        }
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "watch-fixture", LocalFileAccess(mapper),
            WorkspacePathMapper.ExecutionMapping(ContainerProfile.BUILTIN_ALPINE, workspace, rootfs, aicode, "/root"), null) {}
        val owner = context(execution = execution, workspacePath = workspace.path)
        val delivered = Channel<Pair<JsonObject, () -> Boolean>>(Channel.UNLIMITED)
        val page = PluginPageFileSubscriptions(service, owner, this) { method, payload, current ->
            if (method == "fs.changed") delivered.trySend(payload.jsonObject to current)
        }
        try {
            page.call("fs.watch", buildJsonObject {
                put("subscriptionId", "watch")
                put("path", "watch-sentinel")
                put("contextKey", owner.contextKey)
            })
            withTimeout(5000) { source.subscriptionCount.first { it == 1 } }
            source.emit(FileChangeBatch(listOf(FileChange(ChangeRoot.OTHER, workspace.resolve("watch-sentinel/child").path,
                "~/workspace/watch-sentinel/child", ChangeKind.CREATED))))
            val (event, stillCurrent) = withTimeout(5000) { delivered.receive() }
            assertTrue(stillCurrent())
            assertEquals(owner.contextKey, event["contextKey"]?.jsonPrimitive?.content)
            assertEquals("~/workspace/watch-sentinel", event["path"]?.jsonPrimitive?.content)
            assertTrue(event.toString().contains("~/workspace/watch-sentinel/child"))
            assertFalse(event.toString().contains(workspace.path))
            page.setVisible(false)
            assertFalse(stillCurrent())
            withTimeout(5000) { source.subscriptionCount.first { it == 0 } }
            page.setVisible(true)
            withTimeout(5000) { source.subscriptionCount.first { it == 1 } }
            assertFalse(stillCurrent())
            val names = List(512) { "item-$it-" + "汉\"\u2028".repeat(40) }
            source.emit(FileChangeBatch(names.map { name -> FileChange(ChangeRoot.OTHER, name,
                "~/workspace/watch-sentinel/$name", ChangeKind.CREATED) }))
            val (large, current) = withTimeout(5000) { delivered.receive() }
            assertTrue(current())
            assertEquals("true", large.getValue("truncated").jsonPrimitive.content)
            assertEquals(owner.contextKey, large.getValue("contextKey").jsonPrimitive.content)
            assertEquals("watch", large.getValue("subscriptionId").jsonPrimitive.content)
            val changes = large.getValue("changes").jsonArray
            assertTrue(changes.size in 1 until names.size)
            assertEquals(names.take(changes.size).map { "~/workspace/watch-sentinel/$it" },
                changes.map { it.jsonObject.getValue("path").jsonPrimitive.content })
            assertTrue(PluginPageScripts.encode("fs.changed", large).length <= 64 * 1024)
            page.call("fs.unwatch", buildJsonObject { put("subscriptionId", "watch") })
            assertFalse(current())
        } finally {
            page.close()
            owner.close()
            delivered.close()
        }
    }

    @Test fun replacementGenerationAndForeignSourceCannotUseOriginalSubscription() = runBlocking<Unit> {
        val hub = mockk<FileChangeHub>()
        val source = MutableSharedFlow<FileChangeBatch>()
        every { hub.watchHostDir(any(), any(), any(), any(), any(), any(), any()) } returns source
        val gateway = mockk<PluginHostGateway>()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        val service = PluginFileWatchApi(Provider { gateway }, PluginFileBridge(FileBackendRouting()), hub)
        val received = Channel<PluginFileWatchEvent>(Channel.UNLIMITED)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) { service.events.collect { received.send(it) } }
        try {
            val owner = context()
            service.watch(owner, "page", watch("same"))
            withTimeout(5000) { source.subscriptionCount.first { it == 1 } }
            source.emit(FileChangeBatch(emptyList(), true))
            val old = withTimeout(5000) { received.receive() }
            assertTrue(service.isCurrent(old))
            try { service.unwatch(context("different"), "page", "same"); fail("Foreign owner cannot unsubscribe") }
            catch (failure: PluginHostException) { assertEquals("WATCH_NOT_FOUND", failure.code) }
            service.watch(context(), "page", watch("same"))
            assertFalse(service.isCurrent(old))
            service.unwatch(context(), "page", "same")
            withTimeout(5000) { source.subscriptionCount.first { it == 0 } }
        } finally { service.closePage("page"); observer.cancelAndJoin() }
    }
}
