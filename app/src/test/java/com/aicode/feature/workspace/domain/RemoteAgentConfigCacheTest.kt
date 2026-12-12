package com.aicode.feature.workspace.domain

import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteAgentConfigCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val directory get() = File(temporary.root, "definitions")
    private val deviceKey by lazy { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

    private fun encrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey)
        return cipher.iv + cipher.doFinal(data)
    }

    private fun decrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deviceKey, GCMParameterSpec(128, data.copyOf(12)))
        return cipher.doFinal(data, 12, data.size - 12)
    }

    private fun disk() = RemoteAgentConfigDiskStore({ directory }, ::encrypt, ::decrypt)

    private fun key(workspace: String = "/project", profile: RemoteAgentConfigProfile = RemoteAgentConfigProfile("a", 1)) = RemoteAgentConfigKey(
        RemoteAgentConfigServer("host.example", 22, "user", "/home/user"), RemoteConnectionIdentity(mockk(), "/home/user"),
        workspace, profile, AgentConfigKind.AGENTS, "~/.aicode/agents", "/home/user/.aicode/agents"
    )

    private class Transport : RemoteAgentConfigTransport {
        var contents = mapOf("one.md" to "original")
        var identityCheck: (RemoteAgentConfigKey) -> Unit = {}
        var onManifest: suspend () -> Unit = {}
        var onBodies: suspend () -> Unit = {}
        val manifests = AtomicInteger()
        val bodyBatches = mutableListOf<Set<String>>()
        override fun checkIdentity(key: RemoteAgentConfigKey) = identityCheck(key)
        override suspend fun manifest(key: RemoteAgentConfigKey): Map<String, RemoteAgentConfigFingerprint> {
            manifests.incrementAndGet()
            onManifest()
            return contents.mapValues { (_, body) -> RemoteAgentConfigFingerprint(RemoteAgentConfigProtocol.sha256(body.toByteArray()), body.toByteArray().size) }
        }
        override suspend fun bodies(key: RemoteAgentConfigKey, expected: Map<String, RemoteAgentConfigFingerprint>): Map<String, String> {
            synchronized(bodyBatches) { bodyBatches += expected.keys.toSet() }
            onBodies()
            return expected.keys.associateWith { contents.getValue(it) }
        }
    }

    @Test fun restartAndReconnectRevalidateTheManifestWithoutDownloadingUnchangedBodies() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            fun engine() = RemoteAgentConfigCacheEngine(transport, scope, store = disk())
            val original = key()
            val first = engine().directory(original, false)
            val reconnected = original.copy(connection = RemoteConnectionIdentity(mockk(), original.server.home))
            val restarted = engine().directory(reconnected, false)
            assertNotEquals(first.identity, restarted.identity)
            assertEquals(first.files, restarted.files)
            assertEquals(2, transport.manifests.get())
            assertEquals(listOf(setOf("one.md")), transport.bodyBatches)
        } finally { scope.cancel() }
    }

    @Test fun restartReusesOnlyMatchingPathsSizesAndDigestsAndRequiresOnlineValidation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val key = key()
            val transport = Transport()
            fun engine() = RemoteAgentConfigCacheEngine(transport, scope, store = disk())
            transport.contents = mapOf("一.md" to "完整正文", "same.md" to "Aa", "removed.md" to "gone")
            engine().directory(key, false)
            val record = directory.listFiles()!!.single()
            val initial = record.readBytes()
            assertEquals("${key.diskIdentity}.snapshot", record.name)
            assertFalse(initial.decodeToString().contains("完整正文"))
            assertTrue(decrypt(initial).decodeToString().contains("完整正文"))
            transport.onManifest = { throw IOException("offline") }
            assertTrue(runCatching { engine().directory(key, false) }.exceptionOrNull() is IOException)
            assertArrayEquals(initial, record.readBytes())
            transport.onManifest = {}
            transport.contents = mapOf("一.md" to "完整正文", "same.md" to "BB", "added.md" to "gone")
            val refreshed = engine().directory(key, true)
            assertEquals(transport.contents.mapKeys { "${key.root}/${it.key}" }, refreshed.files)
            assertEquals(setOf("same.md", "added.md"), transport.bodyBatches.last())
            assertFalse(decrypt(record.readBytes()).decodeToString().contains("removed.md"))
            transport.contents = emptyMap()
            assertTrue(engine().directory(key, false).files.isEmpty())
            assertFalse(decrypt(record.readBytes()).decodeToString().contains("完整正文"))
            assertEquals(2, transport.bodyBatches.size)
        } finally { scope.cancel() }
    }

    @Test fun diskPartitionsStableSourcesButNotRuntimeGenerationsAndRejectsSwappedRecords() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val a = key()
            val other = listOf(a.copy(server = a.server.copy(host = "other")), a.copy(server = a.server.copy(port = 2222)),
                a.copy(server = a.server.copy(username = "other")), a.copy(server = a.server.copy(home = "/another")),
                a.copy(workspace = "/second"), a.copy(profile = a.profile.copy(id = "other")),
                a.copy(kind = AgentConfigKind.SKILLS), a.copy(root = "~/workspace/.aicode/agents"),
                a.copy(remoteRoot = "/other/.aicode/agents"))
            fun engine() = RemoteAgentConfigCacheEngine(transport, scope, store = disk())
            val first = engine().directory(a, false)
            val next = a.copy(profile = a.profile.copy(epoch = 3, modeRevision = 4, configurationRevision = 2, workspaceSelection = "new"))
            assertNotEquals(first.identity, engine().directory(next, true).identity)
            assertEquals(1, transport.bodyBatches.size)
            val bytes = directory.listFiles()!!.single().readBytes()
            for ((index, key) in other.withIndex()) {
                val target = File(directory, "${key.diskIdentity}.snapshot")
                assertFalse(target.exists())
                target.writeBytes(bytes)
                engine().directory(key, false)
                assertEquals(index + 2, transport.bodyBatches.size)
            }
        } finally { scope.cancel() }
    }

    @Test fun corruptedUnavailableAndOversizedDiskEntriesNeverReplaceLiveResultsWithStaleData() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val key = key()
            suspend fun read(store: RemoteAgentConfigDiskStore) = RemoteAgentConfigCacheEngine(transport, scope, store = store)
                .directory(key, false).files.values.single()
            assertEquals("original", read(disk()))
            val file = directory.listFiles()!!.single()
            val original = file.readBytes()
            file.writeBytes(original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
            assertEquals("original", read(disk()))
            assertEquals("original", read(disk()))
            assertEquals(2, transport.bodyBatches.size)
            val repaired = file.readBytes()
            transport.contents = mapOf("one.md" to "new")
            val unavailable = RemoteAgentConfigDiskStore({ directory }, { throw IOException("key unavailable") }, { byteArrayOf() })
            assertEquals("new", read(unavailable))
            assertEquals("new", read(RemoteAgentConfigDiskStore({ directory }, ::encrypt, ::decrypt, maxBytes = 32)))
            assertEquals("new", read(RemoteAgentConfigDiskStore({ file }, ::encrypt, ::decrypt)))
            assertArrayEquals(repaired, file.readBytes())
            assertEquals(listOf(file), directory.listFiles()!!.toList())
            assertEquals("new", read(disk()))
            assertEquals(6, transport.bodyBatches.size)
        } finally { scope.cancel() }
    }

    @Test fun entryAndByteLimitsKeepOnlyOwnedRecordsAndIgnoreDirectoryLinks() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val target = temporary.newFolder("target")
            Files.createSymbolicLink(directory.toPath(), target.toPath())
            try {
                assertEquals("original", RemoteAgentConfigCacheEngine(transport, scope, store = disk()).directory(key(), false).files.values.single())
                assertTrue(target.listFiles()!!.isEmpty())
            } finally { Files.delete(directory.toPath()) }
            val store = RemoteAgentConfigDiskStore({ directory }, ::encrypt, ::decrypt, maxEntries = 2)
            val engine = RemoteAgentConfigCacheEngine(transport, scope, store = store)
            val first = key()
            engine.directory(first, true)
            val limit = directory.listFiles()!!.single().length()
            val unrelated = File(directory, "another.tmp").apply { writeText("keep") }
            val partial = File(directory, "snapshot-123.tmp").apply { writeBytes(byteArrayOf(1)) }
            repeat(3) { engine.directory(first.copy(workspace = "/workspace$it"), true) }
            assertEquals(2, directory.listFiles()!!.count { it.extension == "snapshot" })
            assertFalse(partial.exists())
            val tight = RemoteAgentConfigDiskStore({ directory }, ::encrypt, ::decrypt, maxBytes = limit)
            RemoteAgentConfigCacheEngine(transport, scope, store = tight).directory(first.copy(workspace = "/last"), true)
            assertEquals(limit, directory.listFiles()!!.single { it.extension == "snapshot" }.length())
            assertEquals("keep", unrelated.readText())
        } finally { scope.cancel() }
    }

    @Test fun invalidationInsideDiskPreparationNeverPublishesLateDataOrReusesTheOldFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        try {
            val key = key()
            val transport = Transport()
            val entered = CompletableDeferred<Unit>()
            val store = RemoteAgentConfigDiskStore({ directory }, {
                if (entered.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
                encrypt(it)
            }, ::decrypt)
            val engine = RemoteAgentConfigCacheEngine(transport, scope, store = store)
            val old = async { runCatching { engine.directory(key, false) }.exceptionOrNull() }
            withTimeout(5_000) { entered.await() }
            engine.invalidate(key.server, key.remoteRoot)
            val second = CompletableDeferred<Unit>()
            transport.contents = mapOf("one.md" to "latest")
            transport.onManifest = { second.complete(Unit) }
            val fresh = async { engine.directory(key, true) }
            withTimeout(5_000) { second.await() }
            release.countDown()
            assertTrue(old.await() is CancellationException)
            assertEquals("latest", fresh.await().files.values.single())
            assertTrue(decrypt(directory.listFiles()!!.single().readBytes()).decodeToString().endsWith("latest"))
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun cancelledFlightRetainsQuotaUntilCleanupFinishes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        try {
            val key = key()
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope, maxFlights = 1)
            val started = CompletableDeferred<Unit>()
            transport.onManifest = {
                started.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
            }
            val old = async { runCatching { engine.directory(key, false) }.exceptionOrNull() }
            withTimeout(5_000) { started.await() }
            engine.invalidate(key.server, key.remoteRoot)
            transport.onManifest = {}
            assertTrue(runCatching { engine.directory(key, true) }.exceptionOrNull() is IOException)
            assertEquals(1, transport.manifests.get())
            release.complete(Unit)
            assertTrue(old.await() is CancellationException)
            assertEquals("original", engine.directory(key, true).files.values.single())
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun rejectedForceWhileAnotherDirectoryCleansUpMakesTheWarmEntryStale() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        try {
            val a = key()
            val b = a.copy(root = "~/workspace/.aicode/agents", remoteRoot = "/project/.aicode/agents")
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope, clockMillis = { 0 }, maxFlights = 1)
            assertEquals("original", engine.directory(a, false).files.values.single())
            val reading = CompletableDeferred<Unit>()
            transport.onManifest = {
                reading.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
            }
            val old = async { runCatching { engine.directory(b, true) }.exceptionOrNull() }
            withTimeout(5_000) { reading.await() }
            engine.invalidate(b.server, b.remoteRoot)
            transport.onManifest = {}
            assertTrue(runCatching { engine.directory(a, true) }.exceptionOrNull() is IOException)
            release.complete(Unit)
            assertTrue(old.await() is CancellationException)
            transport.contents = mapOf("one.md" to "current")
            assertEquals("current", engine.directory(a, false).files.values.single())
            assertEquals(3, transport.manifests.get())
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun forcedRefreshDoesNotJoinCompletedFlightWhileFirstWaiterIsQueued() = runBlocking {
        val queued = StandardTestDispatcher()
        val worker = StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + worker)
        val transport = Transport()
        val engine = RemoteAgentConfigCacheEngine(transport, scope, clockMillis = { 0 }, maxFlights = 1)
        val key = key()
        try {
            val first = async(queued, start = CoroutineStart.UNDISPATCHED) {
                runCatching { engine.directory(key, true) }.exceptionOrNull()
            }
            worker.scheduler.runCurrent()
            assertFalse(first.isCompleted)
            transport.contents = mapOf("one.md" to "second")
            val next = async(start = CoroutineStart.UNDISPATCHED) { engine.directory(key, true) }
            worker.scheduler.runCurrent()
            queued.scheduler.runCurrent()
            assertEquals("second", next.await().files.values.single())
            assertTrue(first.await() is CancellationException)
            assertEquals(2, transport.manifests.get())
        } finally { scope.cancel(); queued.scheduler.runCurrent() }
    }

    @Test fun lostSourceAtDiskCommitLeavesThePreviousCiphertextIntact() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val key = key()
            val engine = RemoteAgentConfigCacheEngine(transport, scope, store = disk())
            engine.directory(key, false)
            val record = directory.listFiles()!!.single()
            val before = record.readBytes()
            transport.contents = mapOf("one.md" to "updated")
            transport.identityCheck = {
                if (directory.listFiles()!!.any { it.extension == "tmp" }) throw CancellationException("source changed")
            }
            val failure = runCatching { engine.directory(key, true) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(listOf(record), directory.listFiles()!!.toList())
            assertArrayEquals(before, record.readBytes())
            transport.identityCheck = {}
            transport.onManifest = { throw IOException("offline") }
            assertTrue(runCatching { engine.directory(key, false) }.exceptionOrNull() is IOException)
        } finally { scope.cancel() }
    }

    @Test fun warmTtlAndForcedRefreshFetchOnlyChangedBodies() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var now = 0L
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope, { now })
            val key = key()
            val first = engine.directory(key, false)
            now = 1999
            assertSame(first, engine.directory(key, false))
            assertEquals(1, transport.manifests.get())
            now = 2000
            assertEquals(first, engine.directory(key, false))
            assertEquals(2, transport.manifests.get())
            engine.directory(key, true)
            assertEquals(3, transport.manifests.get())
            assertEquals(listOf(setOf("one.md")), transport.bodyBatches)
            transport.contents = mapOf("one.md" to "original", "two.md" to "new")
            val updated = engine.directory(key, true)
            assertEquals(setOf("two.md"), transport.bodyBatches.last())
            assertEquals(2, updated.files.size)
        } finally { scope.cancel() }
    }

    @Test fun changeWithinBatchIsRejectedAndFailedForceCannotWarmOldSnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val key = key()
            engine.directory(key, false)
            transport.contents = mapOf("one.md" to "changed")
            transport.onBodies = { transport.contents = mapOf("one.md" to "corrupt") }
            assertTrue(runCatching { engine.directory(key, true) }.exceptionOrNull() is IOException)
            transport.onManifest = { throw IOException("offline") }
            assertTrue(runCatching { engine.directory(key, false) }.exceptionOrNull() is IOException)
        } finally { scope.cancel() }
    }

    @Test fun invalidationDuringReadCannotPublishOrReviveOnFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val key = key()
            engine.directory(key, false)
            transport.contents = mapOf("one.md" to "new")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            transport.onBodies = { entered.complete(Unit); release.await() }
            val refresh = async { runCatching { engine.directory(key, true) }.exceptionOrNull() }
            entered.await()
            engine.invalidate(key.server, "${key.remoteRoot}/one.md")
            release.complete(Unit)
            assertTrue(refresh.await() is CancellationException)
            transport.onManifest = { throw IOException("offline") }
            assertTrue(runCatching { engine.directory(key, false) }.exceptionOrNull() is IOException)
        } finally { scope.cancel() }
    }

    @Test fun globalInvalidationReachesOtherWorkspaceAliasesButNotOtherServers() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val first = key()
            val second = first.copy(workspace = "/another")
            val other = first.copy(server = first.server.copy(host = "other.example"))
            engine.directory(first, false); engine.directory(second, false)
            val unaffected = engine.directory(other, false)
            engine.invalidate(first.server, "${first.remoteRoot}/one.md")
            transport.onManifest = { throw IOException("offline") }
            assertSame(unaffected, engine.directory(other, false))
            assertTrue(runCatching { engine.directory(first, false) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { engine.directory(second, false) }.exceptionOrNull() is IOException)
        } finally { scope.cancel() }
    }

    @Test fun evictedOrNeverLoadedDirectoriesHaveNoOldStateToResurrectAfterInvalidate() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope, maxEntries = 1)
            val first = key()
            engine.directory(first, false)
            engine.directory(first.copy(workspace = "/evict"), false)
            engine.invalidate(first.server, "${first.remoteRoot}/one.md", listOf(first.remoteRoot))
            transport.onManifest = { throw IOException("offline") }
            assertTrue(runCatching { engine.directory(first, false) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { engine.directory(first.copy(workspace = "/never"), false) }.exceptionOrNull() is IOException)
        } finally { scope.cancel() }
    }

    @Test fun identityReconnectAndProfileEpochMustNotBorrowWarmSnapshots() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val first = key()
            var active = first
            transport.identityCheck = { if (it != active) throw CancellationException("stale") }
            val old = engine.directory(first, false)
            val profileB = first.copy(profile = RemoteAgentConfigProfile("b", 2))
            active = profileB
            assertNotEquals(old.identity, engine.directory(active, false).identity)
            active = first.copy(profile = RemoteAgentConfigProfile("a", 3))
            assertNotEquals(old.identity, engine.directory(active, false).identity)
            active = active.copy(connection = RemoteConnectionIdentity(mockk(), first.server.home))
            assertNotEquals(old.identity, engine.directory(active, false).identity)
            assertTrue(runCatching { engine.directory(first, false) }.exceptionOrNull() is CancellationException)
            assertEquals(4, transport.manifests.get())
        } finally { scope.cancel() }
    }

    @Test fun parallelWaitersShareOneFlightAndOnlyLastCancellationClosesItsOperation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val entered = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            transport.onManifest = { entered.complete(Unit); try { awaitCancellation() } finally { closed.complete(Unit) } }
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val key = key()
            val first = async(start = CoroutineStart.UNDISPATCHED) { engine.directory(key, false) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { engine.directory(key, true) }
            entered.await()
            first.cancelAndJoin()
            assertFalse(closed.isCompleted)
            assertEquals(1, transport.manifests.get())
            second.cancelAndJoin()
            closed.await()
        } finally { scope.cancel() }
    }

    @Test fun unrelatedFileDoesNotExpireWarmDirectory() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = Transport()
            val engine = RemoteAgentConfigCacheEngine(transport, scope)
            val key = key()
            val snapshot = engine.directory(key, false)
            engine.invalidate(key.server, "/project/readme.txt")
            assertSame(snapshot, engine.directory(key, false))
            assertEquals(1, transport.manifests.get())
            assertEquals(0L, engine.revision)
        } finally { scope.cancel() }
    }
}
