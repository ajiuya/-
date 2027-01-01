package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkTraceLogsTest {
    @get:Rule val cache = TemporaryFolder()

    private fun apk(copies: Int = 1): ByteArray {
        val dex = DexCodeFixture.dexCode(insns = intArrayOf(14), referencedName = "ref").bytes
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            zip.closeEntry()
            repeat(copies) { n ->
                zip.putNextEntry(ZipEntry(if (n == 0) "classes.dex" else "classes${n + 1}.dex"))
                zip.write(dex)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun inspect(
        tool: ApkTool, log: ByteArray, ext: String = "txt", apkBytes: ByteArray = apk(), limit: Int = 20,
        previous: JsonObject? = null, checkpoint: () -> Unit = {},
    ): JsonObject {
        val path = "~/workspace/secret_record.$ext"
        val query = ApkQuery.parse(tool, buildJsonObject {
            put("path", "~/workspace/demo.apk")
            put("logPath", path)
            put("limit", limit)
            if (previous != null) {
                put("offset", previous.getValue("nextOffset"))
                put("expectedSha256", previous.getValue("sha256"))
                put("expectedSetSha256", previous.getValue("setSha256"))
            }
        })!!
        val result = query.inspect(cache.root, { apkBytes.inputStream() }, checkpoint, openSplit = {
            assertEquals(path, it)
            log.inputStream()
        }) { null }
        assertFalse(result.toString().contains("secret"))
        return result
    }

    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.gap(name: String) {
        assertEquals(JsonPrimitive(false), get("complete"))
        assertTrue(getValue("gaps").toString().contains(name))
    }

    private val dump = """
        ----- pid 991 at 2026-01-01 10:00:00 -----
        Cmd line: secret_process
        "main" prio=5 tid=1 Blocked
          | group="secret" sysTid=991
          at com.example.Owner.target(secret.kt:45)
          - waiting to lock <0x00000abc> (a secret.lock) held by thread 17
          at com.example.Owner.ref(secret.java:20)
          at android.os.MessageQueue.nativePollOnce(Native Method)
        "secret worker" daemon prio=5 tid=17 Waiting
          | sysTid=992
          at com.example.Owner.target(secret.java:29)
          - locked <0xABC> (a secret.lock)
          - waiting to lock <0x0123> (a secret.lock)
        "secret other" prio=5 tid=9 Runnable
          - locked <0x123> (a secret.lock)
        ----- end 991 -----
    """.trimIndent()

    @Test fun limitsFramesToMainAndMatchesOnlyApkDefinitionsWithoutEchoingLocations() {
        val result = inspect(ApkTool.ANR_TRACE, dump.toByteArray(), "trace")
        assertEquals(JsonPrimitive("frames"), result["section"])
        val rows = result.items()
        assertEquals(3, rows.size)
        val frame = rows[0]
        assertEquals(JsonPrimitive("main"), frame["thread"])
        assertEquals(JsonPrimitive("Blocked"), frame["state"])
        assertEquals(JsonPrimitive(45), frame["line"])
        assertEquals(JsonPrimitive(17), frame["ownerTid"])
        assertEquals(JsonPrimitive("monitor_enter"), frame["relation"])
        assertEquals(JsonPrimitive(0), frame["waitFrame"])
        assertEquals(JsonPrimitive("com.example.Owner"), frame["className"])
        assertEquals(JsonPrimitive("target"), frame["memberName"])
        assertEquals(JsonPrimitive("(I)V"), frame["descriptor"])
        assertEquals(JsonPrimitive(0), frame["methodIndex"])
        assertEquals(JsonPrimitive("classes.dex"), frame["dex"])
        assertEquals(JsonPrimitive(0), rows[1]["methodCandidates"])
        assertFalse("memberName" in rows[1])
        assertEquals(JsonPrimitive("looper_poll"), rows[2]["platformSite"])
        result.gap("unresolved_frame")
        val dup = inspect(ApkTool.ANR_TRACE, dump.toByteArray(), apkBytes = apk(2))
        dup.gap("multiple_method_candidates")
        assertEquals(JsonPrimitive(2), dup.items()[0]["methodCandidates"])
        assertFalse("methodIndex" in dup.items()[0])
    }

    @Test fun joinsHoldersByArtTidOrObjectWithinOneDumpOnlyAndDoesNotInventOwners() {
        val other = """
            ----- pid 992 at 2026-01-01 10:00:01 -----
            "main" prio=5 tid=1 Blocked
              - waiting to lock <0xabc> (a secret.lock)
            "secret other" prio=5 tid=9 Waiting
              - waiting on <0x123> (a secret.lock)
              - locked <0x123> (a secret.lock)
        """.trimIndent()
        val result = inspect(ApkTool.THREAD_GRAPH, "$dump\n$other".toByteArray(), "log")
        assertEquals(JsonPrimitive("waits"), result["section"])
        assertFalse(result.toString().contains("0x"))
        val edges = result.items()
        assertEquals(4, edges.size)
        assertEquals(JsonPrimitive(1), edges[0]["waiterTid"])
        assertEquals(JsonPrimitive(17), edges[0]["ownerTid"])
        assertEquals(JsonPrimitive("held_by_thread"), edges[0]["ownerEvidence"])
        assertEquals(edges[0]["ownerThread"], edges[1]["waiterThread"])
        assertEquals(JsonPrimitive(9), edges[1]["ownerTid"])
        assertEquals(JsonPrimitive("locked_marker"), edges[1]["ownerEvidence"])
        assertEquals(JsonPrimitive(1), edges[2]["dump"])
        assertEquals(JsonNull, edges[2]["ownerTid"])
        assertEquals(JsonPrimitive("monitor_wait"), edges[3]["relation"])
        assertEquals(JsonNull, edges[3]["ownerTid"])
        result.gap("owner_unknown")
        val conflict = inspect(ApkTool.THREAD_GRAPH, dump.replace("held by thread 17", "held by thread 9").toByteArray())
        conflict.gap("conflicting_lock_evidence")
        assertEquals(JsonNull, conflict.items()[0]["ownerThread"])
    }

    @Test fun readsDumpsysColumnsAndProcKilobytesWithoutAddingDifferentMeasurements() {
        val log = """
            ** MEMINFO in pid 551 [secret.application] **
                             Pss  Private  Private  SwapPss      Rss     Heap     Heap     Heap
                           Total    Dirty    Clean    Dirty    Total     Size    Alloc     Free
                          ------   ------   ------   ------   ------   ------   ------   ------
              Native Heap   6144     6000       10       20     8000    16384    10240     6144
              Dalvik Heap   4096     3980       11       23     5000    16384     8000     8384
                   .so mmap  500      100       40       12     3000
                   TOTAL   10740    10080       61       55    16000    32768    18240    14528
            App Summary
                              Pss(KB)                     Rss(KB)
                Java Heap:       3991                        5000
                 Graphics:         80                          84
                TOTAL PSS:      10740            TOTAL RSS: 16000      TOTAL SWAP PSS: 55
            DATABASES secret.db
            ** MEMINFO in pid 552 [secret.secondary] **
            VmRSS:    65536 kB
            MemAvailable:    9000000 kB
            Private_Dirty: 123 kB
            secret: 100 kB
        """.trimIndent()
        val result = inspect(ApkTool.MEMORY_PROFILE, log.toByteArray())
        assertEquals(JsonPrimitive("memory"), result["section"])
        val rows = result.items()
        assertEquals(10, rows.size)
        val native = rows.first()
        assertEquals(JsonPrimitive("Native Heap"), native["category"])
        assertEquals(JsonPrimitive(6144), native["pssKb"])
        assertEquals(JsonPrimitive(6000), native["privateDirtyKb"])
        assertEquals(JsonPrimitive(20), native["swapPssKb"])
        assertEquals(JsonPrimitive(8000), native["rssKb"])
        assertEquals(JsonPrimitive(10240), native["heapAllocKb"])
        assertFalse("heapSizeKb" in rows[2])
        assertEquals(JsonPrimitive("dumpsys_summary"), rows[4]["source"])
        assertEquals(JsonPrimitive(3991), rows[4]["pssKb"])
        assertEquals(JsonPrimitive(10740), rows[6]["pssKb"])
        assertEquals(JsonPrimitive(16000), rows[6]["rssKb"])
        assertEquals(JsonPrimitive(55), rows[6]["swapPssKb"])
        assertEquals(JsonPrimitive(1), rows[7]["snapshot"])
        assertEquals(JsonPrimitive(65536), rows[7]["valueKb"])
        assertEquals(JsonPrimitive(123), rows.last()["valueKb"])
        assertEquals(JsonPrimitive(true), result["complete"])
        val invalid = inspect(ApkTool.MEMORY_PROFILE, "VmRSS: 12 MB\nJava Heap: -1".toByteArray())
        assertTrue(invalid.items().isEmpty())
        invalid.gap("no_supported_metrics")
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var n = value
        while (n > 127) {
            out.write(n.toInt() and 127 or 128)
            n = n ushr 7
        }
        out.write(n.toInt())
        return out.toByteArray()
    }
    private fun field(number: Int, value: Long) = varint(number * 8L) + varint(value)
    private fun field(number: Int, bytes: ByteArray) = varint(number * 8L + 2) + varint(bytes.size.toLong()) + bytes
    private fun packet(time: Long, body: ByteArray, sequence: Long = 42) = field(1, field(8, time) + field(10, sequence) + body)

    @Test fun decodesPerfettoTrackEventsWithInternedNamesNestedSlicesAndTrackDefaults() {
        val names = field(12, field(2, field(1, 7) + field(2, "com.example.Owner.target".toByteArray())))
        val defaults = field(59, field(11, field(11, 321)) + field(58, 6))
        val begin = field(11, field(9, 1) + field(10, 7))
        val end = field(11, field(9, 2))
        val secret = field(23, "secret.dynamic.label".toByteArray())
        val instant = field(11, field(9, 3) + field(11, 654) + field(23, "Lcom/example/Owner;->target(I)V".toByteArray()))
        val trace = packet(0, field(13, 1) + defaults) + packet(1000, begin + field(13, 2) + names) +
            packet(1010, field(11, field(9, 1) + secret)) + packet(1030, instant) + packet(1060, end) +
            packet(1800, field(11, field(9, 2) + field(11, 321)))
        val apk = apk()
        val result = inspect(ApkTool.PERFORMANCE_TRACE, trace, "perfetto-trace", apk)
        val rows = result.items()
        assertEquals(JsonPrimitive("events"), result["section"])
        assertEquals(3, rows.size)
        assertEquals(JsonPrimitive("perfetto"), rows.first()["format"])
        assertEquals(JsonPrimitive("slice"), rows.first()["kind"])
        assertEquals(JsonPrimitive(1000), rows.first()["timestampNs"])
        assertEquals(JsonPrimitive(800), rows.first()["durationNs"])
        assertEquals(JsonPrimitive("target"), rows.first()["memberName"])
        assertEquals(JsonPrimitive("classes.dex"), rows.first()["dex"])
        assertEquals(JsonPrimitive(50), rows[1]["durationNs"])
        assertEquals(JsonPrimitive(0), rows[1]["methodCandidates"])
        assertEquals(JsonPrimitive("instant"), rows.last()["kind"])
        assertEquals(JsonPrimitive(1), rows.last()["methodCandidates"])
        assertNotEquals(rows.first()["track"], rows.last()["track"])
        val first = inspect(ApkTool.PERFORMANCE_TRACE, trace, "pftrace", apk, limit = 1)
        assertEquals(JsonPrimitive(1), first["nextOffset"])
        val second = inspect(ApkTool.PERFORMANCE_TRACE, trace, "pftrace", apk, limit = 1, previous = first)
        assertEquals(rows[1], second.items().single())
        assertThrows(ApkSourceChanged::class.java) {
            inspect(ApkTool.PERFORMANCE_TRACE, trace + packet(3000, instant), "pftrace", apk, previous = first)
        }
    }

    @Test fun resolvesIncrementalSdkClockOnlyWithBootAnchorAndRejectsOutOfSequenceTimestamps() {
        val boot = field(1, field(1, 6) + field(2, 1_000_000))
        val delta = field(1, field(1, 64) + field(2, 1000) + field(3, 1) + field(4, 1000))
        val state = field(1, field(10, 42) + field(13, 1) + field(6, boot + delta) + field(59, field(58, 64)))
        val begin = field(11, field(9, 1) + field(23, "com.example.Owner.target".toByteArray()))
        val end = field(11, field(9, 2))
        val result = inspect(ApkTool.PERFORMANCE_TRACE, state + packet(3, begin) + packet(21, end), "perfetto")
        val row = result.items().single()
        assertEquals(JsonPrimitive(6), row["clockId"])
        assertEquals(JsonPrimitive(1_003_000), row["timestampNs"])
        assertEquals(JsonPrimitive(21_000), row["durationNs"])
        assertEquals(JsonPrimitive(true), result["complete"])
        val unanchored = inspect(ApkTool.PERFORMANCE_TRACE, state + packet(3, field(58, 64) + begin, 41), "perfetto")
        assertTrue(unanchored.items().isEmpty())
        unanchored.gap("unsupported_clock")
    }

    @Test fun clearsPerfettoInterningPerSequenceAndDoesNotPairMissingOrBrokenSlices() {
        val names = field(12, field(2, field(1, 5) + field(2, "com.example.Owner.target".toByteArray())))
        val use = field(11, field(9, 3) + field(10, 5))
        val trace = packet(100, field(13, 1) + names + use) + packet(200, use, 43) + packet(300, field(13, 1) + use) +
            packet(400, field(11, field(9, 1))) + packet(500, field(42, 1) + field(11, field(9, 2)))
        val result = inspect(ApkTool.PERFORMANCE_TRACE, trace, "trace")
        assertEquals(listOf(1, 0, 0, 0).map(::JsonPrimitive), result.items().map { it["methodCandidates"] })
        assertEquals(JsonNull, result.items().last()["durationNs"])
        result.gap("unresolved_name_iid")
        result.gap("unmatched_slice_begin")
        result.gap("unmatched_slice_end")
        val broken = inspect(ApkTool.PERFORMANCE_TRACE, byteArrayOf(10, 5, 8, 1), "perfetto")
        assertTrue(broken.items().isEmpty())
        broken.gap("malformed_trace")
        val unsupported = inspect(ApkTool.PERFORMANCE_TRACE, packet(100, field(50, "secret".toByteArray())), "trace")
        unsupported.gap("compressed_packets_unsupported")
    }

    @Test fun readsChromeEventsInMicrosecondsWithoutEchoingNamesArgumentsOrMetadata() {
        val json = """{"traceEvents":[
            {"name":"secret_thread","ph":"M","args":{"name":"secret"}},
            {"name":"com.example.Owner#target","ph":"B","pid":2,"tid":5,"ts":1.5},
            {"name":"secret","ph":"X","pid":2,"tid":6,"ts":2.5,"dur":12.25,"args":{"secret":"secret"}},
            {"ph":"E","pid":2,"tid":5,"ts":7.75},
            {"ph":"X","name":"secret","ts":22,"dur":-1}
        ]}"""
        val result = inspect(ApkTool.PERFORMANCE_TRACE, json.toByteArray(), "json")
        val rows = result.items()
        assertEquals(2, rows.size)
        assertEquals(JsonPrimitive("chrome_trace"), rows[0]["format"])
        assertEquals(JsonPrimitive(1500), rows[0]["timestampNs"])
        assertEquals(JsonPrimitive(6250), rows[0]["durationNs"])
        assertEquals(JsonPrimitive("target"), rows[0]["memberName"])
        assertEquals(JsonPrimitive(12250), rows[1]["durationNs"])
        result.gap("invalid_or_unsupported_time")
    }

    @Test fun marksUnsupportedAndBoundedInputsAndPreservesCancellation() {
        inspect(ApkTool.ANR_TRACE, "secret\nat com.example.Owner.target(secret.kt:1)".toByteArray()).gap("main_thread_not_found")
        inspect(ApkTool.THREAD_GRAPH, "secret".toByteArray()).gap("no_supported_waits")
        val overflow = inspect(ApkTool.MEMORY_PROFILE, ("a".repeat(9000) + "\nVmRSS: 1 kB").toByteArray())
        overflow.gap("line_size_limit")
        assertEquals(JsonPrimitive(true), overflow["budgetReached"])
        val deep = inspect(ApkTool.PERFORMANCE_TRACE, ("[".repeat(80) + "]".repeat(80)).toByteArray(), "json")
        assertEquals(JsonPrimitive(true), deep["budgetReached"])
        val cancel = CancellationException("stop")
        val thrown = assertThrows(CancellationException::class.java) {
            inspect(ApkTool.ANR_TRACE, dump.toByteArray()) {
                if (cache.root.resolve("apk-index").isDirectory) throw cancel
            }
        }
        assertSame(cancel, thrown)
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }
}
