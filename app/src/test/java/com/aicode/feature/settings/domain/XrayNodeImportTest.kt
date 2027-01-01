package com.aicode.feature.settings.domain

import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.repository.XrayNodeStore
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class XrayNodeImportTest {
    @get:Rule val temp = TemporaryFolder()

    private val file get() = File(temp.root, "node.enc")
    private val uuid = UUID(0L, 1L).toString()
    private val key = "A".repeat(43)
    private val password = "fixture-only"
    private val detail = "fixture-storage-diagnostic"
    private val vless = "vless://$uuid@node.example.test:443?security=reality&flow=xtls-rprx-vision&pbk=$key"
    private val trojan = "trojan://$password@edge.example.test:443?security=tls"
    private val vmessJson = """{"v":"2","ps":"Beta","add":"vm.example.test","port":"8080","id":"$uuid","net":"ws"}"""
    private val vmess = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.encodeToByteArray())
    private val sensitive = listOf("vless://", "vmess://", "trojan://", vmess.substringAfter("://"), uuid, key, password, detail)
    private var rejectRead = false
    private var rejectWrite = false

    private fun numberedNode(index: Int) = "trojan://$password@edge$index.example.test:443#Edge$index"

    private fun TestScope.openManager(
        encrypt: (ByteArray) -> ByteArray = { it.reversedArray() },
        decrypt: (ByteArray) -> ByteArray = { it.reversedArray() }
    ): XrayProxyManager {
        val store = XrayNodeStore(file, encrypt = {
            if (rejectWrite) throw IOException(detail)
            encrypt(it)
        }, decrypt = {
            if (rejectRead) throw IOException(detail)
            decrypt(it)
        })
        return XrayProxyManager(
            store = store,
            core = XrayCore { error("Unexpected core call") },
            scope = this,
            publish = { error("Unexpected route change") },
            measure = { _, _, _ -> error("Unexpected probe") },
            measureAll = { error("Unexpected batch probe") }
        ).also { testScheduler.runCurrent() }
    }

    private fun TestScope.settled(
        manager: XrayProxyManager,
        error: XrayError? = null,
        line: Int? = null,
        imported: Int? = null,
        skipped: Int = 0,
        unreadable: Boolean = false
    ): XrayState {
        testScheduler.runCurrent()
        val state = manager.state.value
        val text = state.toString()
        assertFalse(sensitive.any { it in text })
        assertFalse(state.running)
        assertFalse(state.busy)
        assertEquals(unreadable, state.unreadable)
        assertEquals(error, state.error)
        assertEquals(line, state.errorLine)
        assertEquals(imported, state.imported)
        assertEquals(skipped, state.skipped)
        if (state.nodes.isEmpty()) {
            assertNull(state.selectedId)
            assertNull(state.name)
        } else {
            assertEquals(state.nodes.size, state.nodes.distinctBy { it.id }.size)
            assertEquals(state.nodes.single { it.id == state.selectedId }.name, state.name)
        }
        return state
    }

    private fun assertSameNodes(expected: XrayState, actual: XrayState) {
        assertEquals(expected.nodes, actual.nodes)
        assertEquals(expected.selectedId, actual.selectedId)
    }

    @Test
    fun vmessWebSocketExportsReloadAndDeduplicateByPath() = runTest {
        fun link(path: String, name: String, extended: Boolean = true): String {
            val json = buildJsonObject {
                put("v", "2"); put("ps", name); put("add", "192.0.2.8"); put("port", "8080")
                put("id", uuid); put("aid", "0"); put("scy", "auto"); put("tls", "")
                put("net", "ws"); put("type", "none"); put("host", "ws.example.test"); put("path", path)
                if (extended) {
                    put("insecure", "0"); put("pcs", ""); put("vcn", "")
                }
            }
            return "vmess://" + Base64.getEncoder().encodeToString(json.toString().encodeToByteArray())
        }
        val first = link("/one", "线路一")
        val second = link("/two", "线路二")
        val manager = openManager()
        manager.add("$first\n\n$second")
        val added = settled(manager, imported = 2)
        assertEquals(listOf("线路一", "线路二"), added.nodes.map { it.name })
        val restored = openManager()
        assertSameNodes(added, settled(restored))
        restored.add(link("/one", "Alias", extended = false))
        assertSameNodes(added, settled(restored, imported = 0, skipped = 1))
    }

    @Test
    fun vmessTcpHttpReloadsAndDistinguishesRequestHeaders() = runTest {
        fun link(host: String, path: String) = "vmess://" + Base64.getEncoder().encodeToString(
            """{"v":"2","add":"[2001:db8::8]","port":"80","id":"$uuid","net":"tcp","type":"http","host":"$host","path":"$path"}"""
                .encodeToByteArray()
        )
        val first = link("one.example.test", "/")
        val second = link("two.example.test", "/")
        val third = link("one.example.test", "/other")
        val manager = openManager()
        manager.add("$first#One\n$second#Two\n$third#Three\n$first#Alias")
        val added = settled(manager, imported = 3, skipped = 1)
        assertEquals(listOf("One", "Two", "Three"), added.nodes.map { it.name })
        val reloaded = openManager()
        assertSameNodes(added, settled(reloaded))
        reloaded.add(link("one.example.test", ""))
        assertSameNodes(added, settled(reloaded, imported = 0, skipped = 1))
    }

    @Test
    fun tlsWebSocketWithUnderscoreSniReloadsAndDeduplicatesEncodedAliases() = runTest {
        val link = "vless://$uuid@node.example.test:443?path=%2Fsocket%2Fus&security=tls&encryption=none" +
            "&host=cdn-us1.example.test&fp=safari&type=ws&sni=cdn_us1.example.test"
        val label = "%F0%9F%87%BA%F0%9F%87%B8%E6%B5%8B%E8%AF%95"
        val first = "$link#${label}02%7CCTCU%7C0.1x"
        val second = "$link#${label}01%7CCTCU%7C0.1x"
        val manager = openManager()
        manager.add("$first\n\n$second")
        val imported = settled(manager, imported = 1, skipped = 1)
        assertEquals("\uD83C\uDDFA\uD83C\uDDF8测试02|CTCU|0.1x", imported.nodes.single().name)

        val restored = openManager()
        assertSameNodes(imported, settled(restored))
        restored.add("$second\n$first")
        assertSameNodes(imported, settled(restored, imported = 0, skipped = 2))
    }

    @Test
    fun expandedTransportsAndShadowsocksSurviveReloadAndDeduplicateByOutbound() = runTest {
        val manager = openManager()
        val login = "aes-128-gcm:$password"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(login.encodeToByteArray())
        val legacy = Base64.getEncoder().encodeToString("$login@ss.example.test:8388".encodeToByteArray())
        val links = listOf(
            "$vless#Alpha", "$vmess#Beta", "$trojan&type=grpc&serviceName=example#Gamma",
            "vless://$uuid@node.example.test:443?security=tls&type=ws&path=%2Fchat#East | 2",
            "ss://$encoded@ss.example.test:8388#Delta", "ss://$legacy#Duplicate"
        )
        manager.add(links.joinToString("\n"))
        val result = settled(manager, imported = 5, skipped = 1)
        assertEquals(listOf("Alpha", "Beta", "Gamma", "East | 2", "Delta"), result.nodes.map { it.label })
        val restored = settled(openManager())
        assertSameNodes(result, restored)
        assertFalse(encoded in restored.toString())
        assertFalse(legacy in restored.toString())
    }

    @Test
    fun trojanBatchWithBothCertificateFlagsSurvivesReloadAndDeduplicates() = runTest {
        val manager = openManager()
        val first = "trojan://$uuid@edge.example.test:31001?security=tls&insecure=0&headerType=" +
            "&fp=firefox&type=tcp&allowInsecure=0&sni=192.0.2.7"
        val second = first.replace("31001", "31002").replace("firefox", "edge")
        val third = second.replace("31002", "31003").replace("192.0.2.7", "edge.example.test")
        manager.add("$first#%E6%B5%8B%E8%AF%95%20A\n\n$second#B\n\n$third#C")
        val imported = settled(manager, imported = 3)
        assertEquals(listOf("测试 A", "B", "C"), imported.nodes.map { it.name })

        val restored = openManager()
        assertSameNodes(imported, settled(restored))
        restored.add(first.replace("&insecure=0", ""))
        assertSameNodes(imported, settled(restored, imported = 0, skipped = 1))
    }

    @Test
    fun mixedBatchIgnoresBlankLinesAndKeepsFirstAliasOfEachOutbound() = runTest {
        val manager = openManager()
        manager.add("\r\n  $vless#Alpha  \r\n\t\r\n$vmess\r\n$vless&type=raw#Alias\r\n$trojan#Gamma\r\n")
        val first = settled(manager, imported = 3, skipped = 1)
        assertEquals(listOf("Alpha", "Beta", "Gamma"), first.nodes.map { it.name })
        assertEquals(first.nodes.first().id, first.selectedId)

        val restored = openManager()
        assertSameNodes(first, settled(restored))
        restored.add("$vmess#Other\n$trojan&type=tcp#Renamed")
        assertSameNodes(first, settled(restored, imported = 0, skipped = 2))
    }

    @Test
    fun selectionSurvivesRestartAndAppendDisambiguatesEqualNamesWithoutReordering() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess")
        val first = settled(manager, imported = 2)
        val beta = first.nodes.last().id
        manager.select(beta)
        val selected = settled(manager)
        assertEquals(first.nodes, selected.nodes)
        assertEquals(beta, selected.selectedId)

        val restored = openManager()
        assertSameNodes(selected, settled(restored))
        restored.add("$vless#Ignored\n$vless&fp=firefox#Alpha")
        val appended = settled(restored, imported = 1, skipped = 1)
        assertEquals(listOf("Alpha", "Beta", "Alpha"), appended.nodes.map { it.name })
        assertEquals(first.nodes.map { it.id }, appended.nodes.take(2).map { it.id })
        assertEquals(beta, appended.selectedId)
        assertEquals(3, appended.nodes.map { it.label }.distinct().size)
        assertSameNodes(appended, settled(openManager()))
    }

    @Test
    fun legacyUtf8LinkRemainsSelectedAfterFirstAppendAndRestart() = runTest {
        val legacy = "$vless#Café".encodeToByteArray().reversedArray()
        file.writeBytes(legacy)
        val manager = openManager()
        val original = settled(manager)
        assertEquals("Café", original.nodes.single().name)
        assertArrayEquals(legacy, file.readBytes())

        manager.add("$vless#Alias\n$vmess")
        val upgraded = settled(manager, imported = 1, skipped = 1)
        assertEquals(listOf("Café", "Beta"), upgraded.nodes.map { it.name })
        assertEquals(original.selectedId, upgraded.selectedId)
        assertSameNodes(upgraded, settled(openManager()))
    }

    @Test
    fun invalidUnsupportedAndOverlongLinesReportPhysicalPositionAndAbortWholeBatch() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha")
        val original = settled(manager, imported = 1)
        val before = file.readBytes()
        for ((bad, error) in listOf(
            "$vless#%" to XrayError.INVALID_LINK,
            "unsupported://node.example.test" to XrayError.UNSUPPORTED_PROTOCOL,
            "$trojan&type=kcp" to XrayError.UNSUPPORTED_TRANSPORT,
            "$trojan&allowInsecure=1" to XrayError.UNSUPPORTED_SECURITY,
            "$trojan&insecure=1&allowInsecure=0" to XrayError.UNSUPPORTED_SECURITY,
            "$vless&type=ws" to XrayError.UNSUPPORTED,
            "$vless#".padEnd(8193, 'x') to XrayError.LIMIT
        )) {
            manager.add("\r\n$vmess\r\n  \r\n$bad\r\n$trojan#Gamma")
            assertSameNodes(original, settled(manager, error, line = 4))
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test
    fun acceptsExactLinkAndBatchLimitsButRejectsOneExtraCharacterBeforeWriting() = runTest {
        val manager = openManager()
        val batch = (1..32).joinToString("\n") { numberedNode(it).padEnd(if (it == 1) 8192 else 8191, 'x') }
        assertEquals(XrayNodeStore.MAX_IMPORT_CHARS, batch.length)
        manager.add("$batch\n")
        assertTrue(settled(manager, XrayError.LIMIT).nodes.isEmpty())
        assertFalse(file.exists())

        manager.add(batch)
        val imported = settled(manager, imported = 32)
        assertEquals(32, imported.nodes.size)
        assertSameNodes(imported, settled(openManager()))
    }

    @Test
    fun nodeLimitCountsDistinctOutboundsAndNeverCommitsAPartialBatch() = runTest {
        val manager = openManager()
        val max = XrayNodeStore.MAX_NODES
        assertEquals(64, max)
        manager.add((1 until max).joinToString("\n", transform = ::numberedNode))
        val initial = settled(manager, imported = max - 1)
        val before = file.readBytes()
        manager.add("${numberedNode(1)}\n${numberedNode(max)}\n${numberedNode(max + 1)}")
        assertSameNodes(initial, settled(manager, XrayError.LIMIT, line = 3))
        assertArrayEquals(before, file.readBytes())

        manager.add("${numberedNode(max)}\n${numberedNode(1)}")
        val full = settled(manager, imported = 1, skipped = 1)
        assertEquals(max, full.nodes.size)
        assertSameNodes(full, settled(openManager()))
    }

    @Test
    fun replacementRejectsAnotherOutboundButAllowsRenamingAndEditingTheSelectedNode() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$trojan#Gamma")
        val original = settled(manager, imported = 2)
        val id = original.nodes.first().id
        val before = file.readBytes()
        manager.replace(id, "$trojan&type=tcp#Other")
        assertSameNodes(original, settled(manager, XrayError.DUPLICATE))
        assertArrayEquals(before, file.readBytes())

        manager.replace(id, "$vless#Renamed")
        assertEquals("Renamed", settled(manager).name)
        manager.replace(id, vmess)
        val edited = settled(manager)
        assertEquals(id, edited.selectedId)
        assertEquals(original.nodes.map { it.id }, edited.nodes.map { it.id })
        assertEquals(listOf("Beta", "Gamma"), edited.nodes.map { it.name })
        assertSameNodes(edited, settled(openManager()))
    }

    @Test
    fun deleteByIdPreservesSelectionAndClearsOnlyTheDeletedBackupAfterCommit() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val (a, b, c) = settled(manager, imported = 3).nodes
        manager.select(c.id)
        settled(manager)
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(b.id)
        val initial = settled(manager)
        val before = file.readBytes()
        rejectWrite = true
        manager.delete(b.id)
        assertEquals(initial.copy(error = XrayError.STORAGE), settled(manager, XrayError.STORAGE))
        assertArrayEquals(before, file.readBytes())
        rejectWrite = false
        manager.delete(a.id)
        val remaining = settled(manager)
        assertEquals(listOf(b, c), remaining.nodes)
        assertEquals(c.id, remaining.selectedId)
        assertEquals(b.id, remaining.backupId)
        manager.delete(b.id)
        assertNull(settled(manager).backupId)
        manager.delete(a.id)
        assertEquals(listOf(c), settled(manager).nodes)
        val restored = settled(openManager())
        assertNull(restored.backupId)
        assertEquals(c.id, restored.selectedId)
        assertEquals(listOf(c), restored.nodes)
    }

    @Test
    fun deletingStoppedSelectionNeverLeavesTheNewSelectionAsItsOwnBackup() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val (a, b, c) = settled(manager, imported = 3).nodes
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(b.id)
        assertEquals(b.id, settled(manager).backupId)
        manager.delete(a.id)
        val remaining = settled(manager)
        assertEquals(listOf(b, c), remaining.nodes)
        assertEquals(b.id, remaining.selectedId)
        assertNull(remaining.backupId)
        val restored = settled(openManager())
        assertSameNodes(remaining, restored)
        assertNull(restored.backupId)
    }

    @Test
    fun deletingSelectedNodeKeepsRemainingNodesAndLastDeletionClearsStorage() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val original = settled(manager, imported = 3)
        val middle = original.nodes[1].id
        manager.select(middle)
        assertEquals(middle, settled(manager).selectedId)
        manager.delete(middle)
        val remaining = settled(manager)
        assertEquals(original.nodes.filterNot { it.id == middle }, remaining.nodes)

        val restored = openManager()
        assertSameNodes(remaining, settled(restored))
        restored.delete(remaining.selectedId)
        val last = settled(restored).nodes.single()
        restored.delete(last.id)
        assertTrue(settled(restored).nodes.isEmpty())
        assertFalse(file.exists())
        assertTrue(settled(openManager()).nodes.isEmpty())
    }

    @Test
    fun batchDeleteByIdPreservesOrderSelectionAndBackupWithOneSaveDespiteEqualNames() = runTest {
        var saves = 0
        val manager = openManager(encrypt = {
            saves++
            it.reversedArray()
        })
        manager.add("$vless#Alpha\n$vmess\n$trojan#Alpha\n${numberedNode(2)}\n${numberedNode(1)}")
        val (a, b, c, d, e) = settled(manager, imported = 5).nodes
        assertEquals(a.name, c.name)
        manager.select(c.id)
        settled(manager)
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(b.id)
        assertEquals(b.id, settled(manager).backupId)
        val before = saves

        manager.deleteNodes(setOf(d.id, a.id))
        val remaining = settled(manager)
        assertEquals(1, saves - before)
        assertEquals(listOf(b.id, c.id, e.id), remaining.nodes.map { it.id })
        assertEquals(c.id, remaining.selectedId)
        assertEquals(b.id, remaining.backupId)
        val restored = settled(openManager())
        assertSameNodes(remaining, restored)
        assertEquals(b.id, restored.backupId)
    }

    @Test
    fun batchDeleteOfStoppedSelectionPicksFirstSurvivorAndClearsPromotedBackup() = runTest {
        val manager = openManager()
        manager.add((1..5).joinToString("\n", transform = ::numberedNode))
        val (a, b, c, d, e) = settled(manager, imported = 5).nodes
        manager.select(c.id)
        assertEquals(c.id, settled(manager).selectedId)
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(d.id)
        assertEquals(d.id, settled(manager).backupId)

        manager.deleteNodes(setOf(a.id, c.id))
        val remaining = settled(manager)
        assertEquals(listOf(b, d, e), remaining.nodes)
        assertEquals(b.id, remaining.selectedId)
        assertEquals(d.id, remaining.backupId)

        manager.deleteNodes(setOf(b.id, e.id))
        val last = settled(manager)
        assertEquals(listOf(d), last.nodes)
        assertEquals(d.id, last.selectedId)
        assertNull(last.backupId)
        val restored = settled(openManager())
        assertSameNodes(last, restored)
        assertNull(restored.backupId)
    }

    @Test
    fun batchDeleteRejectsEmptyAndPartlyUnknownSetsWithoutWriting() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val (a, _, c) = settled(manager, imported = 3).nodes
        manager.select(c.id)
        val initial = settled(manager)
        val before = file.readBytes()
        rejectWrite = true
        for (ids in listOf(emptySet<String>(), setOf(a.id, UUID(0L, 2L).toString(), c.id))) {
            manager.deleteNodes(ids)
            assertEquals(initial, settled(manager))
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test
    fun batchDeleteOfSelectionAndBackupUpdatesMemoryAndDiskOnlyAfterSuccessfulWrite() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val (a, b, c) = settled(manager, imported = 3).nodes
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(b.id)
        val initial = settled(manager)
        assertEquals(b.id, initial.backupId)
        val before = file.readBytes()
        val ids = setOf(a.id, b.id)

        rejectWrite = true
        manager.deleteNodes(ids)
        assertEquals(initial.copy(error = XrayError.STORAGE), settled(manager, XrayError.STORAGE))
        assertArrayEquals(before, file.readBytes())

        rejectWrite = false
        manager.deleteNodes(ids)
        val remaining = settled(manager)
        assertEquals(listOf(c), remaining.nodes)
        assertNull(remaining.backupId)
        val restored = settled(openManager())
        assertSameNodes(remaining, restored)
        assertNull(restored.backupId)
    }

    @Test
    fun batchDeleteAllClearsStorageAndStaysStopped() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess\n$trojan#Gamma")
        val nodes = settled(manager, imported = 3).nodes
        manager.setRouteChecks(true)
        settled(manager)
        manager.setBackup(nodes.last().id)
        assertEquals(nodes.last().id, settled(manager).backupId)

        rejectWrite = true
        manager.deleteNodes(nodes.map { it.id }.toSet())
        val cleared = settled(manager)
        assertTrue(cleared.nodes.isEmpty())
        assertNull(cleared.backupId)
        assertFalse(file.exists())
        assertTrue(settled(openManager()).nodes.isEmpty())
    }

    @Test
    fun decryptionFailureBlocksImportAndPreservesCiphertextUntilExplicitClear() = runTest {
        val original = "$vless#Alpha".encodeToByteArray().reversedArray()
        file.writeBytes(original)
        rejectRead = true
        val manager = openManager()
        val damaged = settled(manager, XrayError.STORAGE, unreadable = true)
        assertTrue(damaged.nodes.isEmpty())
        manager.add(vmess)
        assertSameNodes(damaged, settled(manager, XrayError.STORAGE, unreadable = true))
        assertArrayEquals(original, file.readBytes())

        manager.delete(null)
        assertTrue(settled(manager).nodes.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun failedWritesNeverChangeSelectionOrNodesInMemoryOrOnDisk() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess")
        val original = settled(manager, imported = 2)
        val before = file.readBytes()
        rejectWrite = true
        for (edit in listOf<() -> Unit>(
            { manager.add("$trojan#Gamma") },
            { manager.select(original.nodes.last().id) },
            { manager.replace(original.nodes.first().id, "$vless#Renamed") },
            { manager.delete(original.selectedId) }
        )) {
            edit()
            assertSameNodes(original, settled(manager, XrayError.STORAGE))
            assertArrayEquals(before, file.readBytes())
        }
        rejectWrite = false
        assertSameNodes(original, settled(openManager()))
    }

    @Test
    fun emptyDecryptionOrInvalidCiphertextSizeNeverOverwritesTheOriginal() = runTest {
        val original = "$vless#Alpha".encodeToByteArray().reversedArray()
        file.writeBytes(original)
        val unreadable = openManager(decrypt = { ByteArray(0) })
        settled(unreadable, XrayError.STORAGE, unreadable = true)
        unreadable.add(vmess)
        settled(unreadable, XrayError.STORAGE, unreadable = true)
        assertArrayEquals(original, file.readBytes())
        for (size in listOf(0, 2 * 1024 * 1024 + 1)) {
            val manager = openManager(encrypt = { ByteArray(size) })
            val before = settled(manager)
            manager.add(vmess)
            assertSameNodes(before, settled(manager, XrayError.STORAGE))
            assertArrayEquals(original, file.readBytes())
        }
    }

    @Test
    fun generatedLabelsCannotCollideWithNumberedAliases() = runTest {
        val manager = openManager()
        manager.add("$vless#Alpha\n$vmess#Alpha\n$trojan#1%20%C2%B7%20Alpha")
        val imported = settled(manager, imported = 3)
        assertEquals(3, imported.nodes.map { it.label }.distinct().size)
        assertSameNodes(imported, settled(openManager()))
    }

    @Test
    fun fallbackAddressDoesNotExposeRealityShortId() = runTest {
        val manager = openManager()
        manager.add(vless.replace("node.example.test", "deadbeef.example.test") + "&sid=deadbeef")
        val imported = settled(manager, imported = 1)
        assertEquals("VLESS", imported.name)
        assertFalse("deadbeef" in imported.toString())
        assertSameNodes(imported, settled(openManager()))
    }

    @Test
    fun credentialsRepeatedInAliasesStayOutOfStateAfterRestart() = runTest {
        val manager = openManager()
        manager.add("$vless#$key\n$vmess#$uuid\n$trojan#$password")
        val imported = settled(manager, imported = 3)
        assertEquals(3, imported.nodes.size)
        assertSameNodes(imported, settled(openManager()))
    }
}
