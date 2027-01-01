package com.aicode.feature.devicedebug

import com.aicode.feature.devicedebug.domain.DeviceDiagnostics
import com.aicode.feature.devicedebug.domain.DeviceFailure
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DeviceDiagnosticsTest {
    private val since = 1_700_000_000_123L
    private val uid = 10123
    private val frameHeader = "Flags,IntendedVsync,Vsync,OldestInputEvent,NewestInputEvent,HandleInputStart,AnimationStart,PerformTraversalsStart,DrawStart,SyncQueued,SyncStart,IssueDrawCommandsStart,SwapBuffers,FrameCompleted,"

    private fun log(message: String, identity: String = uid.toString(), millis: Long = since, pid: Int = 123, tag: String = "AndroidRuntime"): String =
        "${millis / 1000}.${(millis % 1000).toString().padStart(3, '0')} $identity $pid $pid E $tag: $message"
    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.reports() = getValue("reports").jsonArray.map { it.jsonObject }
    private fun frame(start: Long, duration: Long, flags: Long = 0): String =
        listOf(flags, start, start, Long.MAX_VALUE, 0, start + 1, start + 2, start + 3, start + 4,
            start + 5, start + 6, start + 7, start + 8, start + duration).joinToString(",", postfix = ",")
    private fun profile(vararg rows: String) = "---PROFILEDATA---\n$frameHeader\n${rows.joinToString("\n")}\n---PROFILEDATA---"

    @Test fun logcatRequiresBothMatchingUidAndInclusiveSessionTime() {
        val result = DeviceDiagnostics.logs(listOf(
            "--------- beginning of main",
            log("old", millis = since - 1),
            log("other app", identity = "10124"),
            log("boundary", identity = "u0_a123"),
            log("new", millis = since + 1),
        ).joinToString("\n"), uid, since)
        assertEquals(listOf("boundary", "new"), result.items().map { (it.getValue("message") as JsonPrimitive).content })
        val coverage = result.getValue("coverage").jsonObject
        assertEquals(JsonPrimitive(1), coverage["filteredOtherUid"])
        assertEquals(JsonPrimitive(1), coverage["filteredBeforeSession"])
        assertEquals(JsonPrimitive(since), coverage["sampleStartEpochMillis"])
        assertEquals(JsonPrimitive(false), coverage["complete"])
        assertEquals(JsonPrimitive(false), result["absenceIsEvidence"])
    }

    @Test fun supportsMultiUserAndroidUidsAndRejectsAmbiguousOrOutOfRangeIdentities() {
        val target = 1_010_123
        val result = DeviceDiagnostics.logs(listOf(
            log("multi user", "u10_a123"), log("wrong user", "u0_a123"),
            log("named system", "system"), log("isolated", "u0_i123"),
            log("app offset overflow", "u0_a10000"), log("uid overflow", "u99999_a9999"),
            log("unsigned sentinel", "4294967295"), log("negative", "-1"),
        ).joinToString("\n"), target, since)
        assertEquals(JsonPrimitive(target), result.items().single()["uid"])
        assertEquals(JsonPrimitive(6), result.getValue("coverage").jsonObject["unrecognizedLines"])
        assertEquals(1, DeviceDiagnostics.logs(log("highest app index", "u0_a9999"), 19999, since).items().size)
        assertEquals(1, DeviceDiagnostics.logs(log("numeric boundary", "2147483646"), Int.MAX_VALUE - 1, since).items().size)
    }

    @Test fun rejectsThreadtimeMissingUidContinuationsAndOverflowWithoutGuessing() {
        val raw = listOf(
            "11-14 12:00:00.123 10123 123 123 E AndroidRuntime: private threadtime",
            "1700000000.123 123 123 E AndroidRuntime: private missing uid",
            "    at dev.other.Screen.load(Screen.kt:2)",
            "9999999999999999.999 10123 123 123 E AndroidRuntime: overflow",
            log("invalid pid", pid = 0),
            log("NUL\u0000suffix"),
            log("accepted"),
        ).joinToString("\n")
        val result = DeviceDiagnostics.logs(raw, uid, since)
        assertEquals(JsonPrimitive("accepted"), result.items().single()["message"])
        assertEquals(JsonPrimitive(6), result.getValue("coverage").jsonObject["unrecognizedLines"])
        assertFalse(result.toString().contains("private threadtime"))
        assertFalse(result.toString().contains("dev.other"))
        assertTrue(result.toString().contains("unrecognized_lines_rejected"))
    }

    @Test fun fractionalEpochIsNotRoundedAcrossSessionBoundary() {
        val result = DeviceDiagnostics.logs("1700000000.122999999 10123 123 123 E Test: old\n" +
            "1700000000.123000001 10123 123 123 E Test: current", uid, since)
        assertEquals(JsonPrimitive("current"), result.items().single()["message"])
    }

    @Test fun redactsSecretsAuthenticationHeadersTokensAndPrivatePathsBeforeOutput() {
        val secrets = listOf(
            "Authorization: Bearer bearer-value", "Proxy-Authorization: Basic basic-value",
            "cookie: session=cookie-value", "refreshToken=refresh-value", "api_key=api-value",
            "password=pass-value", "https://name:url-pass@example.test", "https://example.test?q=query-value",
            "sk-1234567890secret", "ghp_1234567890secret", "eyJ1234567890.jwt.part", "-----BEGIN PRIVATE KEY-----",
        )
        val paths = listOf("/data/user/0/dev.demo/files/person.txt", "/storage/emulated/0/DCIM/person.jpg",
            "/home/person/private.txt", "file:///root/secret.txt", "C:\\Users\\person\\secret.txt")
        val raw = (secrets.map { log("request $it") } + paths.map { log("read $it") }).joinToString("\n")
        val result = DeviceDiagnostics.logs(raw, uid, since)
        assertEquals(secrets.size + paths.size, result.items().size)
        for (value in listOf("bearer-value", "basic-value", "cookie-value", "refresh-value", "api-value", "pass-value",
            "url-pass", "query-value", "1234567890secret", "eyJ1234567890", "person", "secret.txt")) {
            assertFalse(value, result.toString().contains(value))
        }
        assertEquals(JsonPrimitive(secrets.size + paths.size), result["redactedCount"])
    }

    @Test fun redactsPemBodiesOpaqueCredentialsAndSecretTaggedMessagesPerPid() {
        val raw = listOf(
            log("-----BEGIN PRIVATE KEY-----"),
            log("MIIC" + "A".repeat(40)),
            log("at dev.private.Key.material(Key.kt:7)"),
            log("other pid status", pid = 124),
            log("-----END PRIVATE KEY-----"),
            log("normal status"),
            log("opaque" + "B".repeat(40)),
            log("header-value-without-label", tag = "Authorization"),
        ).joinToString("\n")
        val result = DeviceDiagnostics.logs(raw, uid, since)
        val output = result.toString()
        for (value in listOf("MIIC", "dev.private.Key", "BBBB", "header-value-without-label")) assertFalse(output.contains(value))
        assertTrue(output.contains("other pid status"))
        assertTrue(output.contains("normal status"))
        assertTrue(DeviceDiagnostics.crash(raw, uid, since).reports().isEmpty())
    }

    @Test fun boundsLogLineMessageCountAndUtf8OutputBudgets() {
        val long = log("中".repeat(4000))
        val result = DeviceDiagnostics.logs((1..80).joinToString("\n") { long }, uid, since)
        assertEquals(JsonPrimitive(true), result["truncated"])
        assertTrue(result.toString().toByteArray().size < 64 * 1024)
        assertTrue(result.items().all { (it.getValue("message") as JsonPrimitive).content.length <= 2048 })
        val limited = DeviceDiagnostics.logs((1..5).joinToString("\n") { log("row $it") }, uid, since, 2)
        assertEquals(2, limited.items().size)
        assertEquals(JsonPrimitive(3), limited["omittedCount"])
        val oversized = DeviceDiagnostics.logs(log("x".repeat(9000)) + "\n" + log("safe"), uid, since)
        assertEquals(JsonPrimitive("safe"), oversized.items().single()["message"])
        assertEquals(JsonPrimitive(1), oversized.getValue("coverage").jsonObject.getValue("input").jsonObject["oversizedLines"])
        val many = DeviceDiagnostics.logs((1..4010).joinToString("\n") { log("row") }, uid, since)
        assertEquals(JsonPrimitive(true), many.getValue("coverage").jsonObject.getValue("input").jsonObject["lineLimited"])
        val bytes = DeviceDiagnostics.logs("x".repeat(2 * 1024 * 1024 + 1) + "\n" + log("not scanned"), uid, since)
        assertTrue(bytes.items().isEmpty())
        assertEquals(JsonPrimitive(true), bytes.getValue("coverage").jsonObject.getValue("input").jsonObject["byteLimited"])
    }

    @Test fun rejectsInvalidArgumentsAndRetainsAnExplicitAbsenceNotice() {
        for (bad in listOf(-1, Int.MAX_VALUE)) {
            assertEquals("DEVICE_INVALID_ARGUMENTS", assertThrows(DeviceFailure::class.java) {
                DeviceDiagnostics.logs("", bad, since)
            }.code)
        }
        assertThrows(DeviceFailure::class.java) { DeviceDiagnostics.logs("", uid, -1) }
        assertThrows(DeviceFailure::class.java) { DeviceDiagnostics.logs("", uid, since, 0) }
        assertThrows(DeviceFailure::class.java) { DeviceDiagnostics.logs("", uid, since, 201) }
        assertThrows(DeviceFailure::class.java) { DeviceDiagnostics.frames("", -1) }
        assertThrows(DeviceFailure::class.java) { DeviceDiagnostics.memory("", "dev.demo; other") }
        val result = DeviceDiagnostics.logs("", uid, since)
        assertTrue(result.items().isEmpty())
        assertTrue(result.toString().contains("Not observed does not mean absent"))
    }

    @Test fun crashReusesExistingParserOnlyAfterUidTimeAndPrivacyFiltering() {
        val result = DeviceDiagnostics.crash(listOf(
            log("FATAL EXCEPTION: old", millis = since - 1),
            log("FATAL EXCEPTION: other app", identity = "10124"),
            log("FATAL EXCEPTION: main"),
            log("Process: dev.demo, PID: 123"),
            log("java.lang.RuntimeException: failed /data/user/0/dev.demo/secret.txt"),
            log("Caused by: java.lang.IllegalStateException: access_token=private-value"),
            log("at dev.demo.Home.load(Home.kt:18)"),
        ).joinToString("\n"), uid, since)
        assertEquals(JsonPrimitive("ProjectQuery.CRASH.diagnose"), result["parser"])
        val diagnosis = result.reports().single().getValue("diagnosis").jsonObject
        assertEquals(JsonPrimitive("dev.demo"), diagnosis["process"])
        assertEquals(JsonPrimitive("java.lang.IllegalStateException"), diagnosis["deepestException"])
        assertEquals(JsonPrimitive("dev.demo.Home.load"), diagnosis["firstAppFrameCandidate"])
        assertFalse(result.toString().contains("private-value"))
        assertFalse(result.toString().contains("secret.txt"))
        assertEquals(JsonPrimitive(false), diagnosis["multipleReports"])
    }

    @Test fun crashKeepsPidsSeparateAndNeverTreatsSystemOrWorkbenchHistoryAsTheApp() {
        val result = DeviceDiagnostics.crash(listOf(
            log("FATAL EXCEPTION: main"), log("Process: dev.first, PID: 123"),
            log("java.lang.IllegalStateException: first"),
            log("FATAL EXCEPTION: main", pid = 124), log("Process: dev.second, PID: 124", pid = 124),
            log("java.lang.NullPointerException: second", pid = 124),
            log("ANR in dev.demo", identity = "1000", tag = "ActivityManager"),
            "workbench exit history reason=CRASH: java.lang.OutOfMemoryError",
        ).joinToString("\n"), uid, since)
        assertEquals(2, result.reports().size)
        assertEquals(listOf("dev.first", "dev.second"), result.reports().map {
            (it.getValue("diagnosis").jsonObject.getValue("process") as JsonPrimitive).content
        })
        assertFalse(result.toString().contains("workbench"))
        assertTrue(result.toString().contains("uid_filter_excludes_system_anr"))
        val noApp = DeviceDiagnostics.crash(log("ANR in dev.demo", identity = "1000", tag = "ActivityManager"), uid, since)
        assertTrue(noApp.reports().isEmpty())
    }

    @Test fun marksCrashParserPaginationRatherThanClaimingCompleteStacks() {
        val raw = listOf(log("FATAL EXCEPTION: main"), log("java.lang.RuntimeException: failed")) +
            (1..30).map { log("at dev.demo.Home.frame$it(Home.kt:$it)") }
        val result = DeviceDiagnostics.crash(raw.joinToString("\n"), uid, since)
        assertEquals(JsonPrimitive(true), result["truncated"])
        assertEquals(JsonPrimitive(1), result["pagedProcessCount"])
        assertTrue(result.toString().toByteArray().size < 64 * 1024)
    }

    @Test fun memoryMatchesExactPackageHeadersAndParsesOnlyExplicitValues() {
        val raw = """
            TOTAL PSS: 999999
            ** MEMINFO in pid 90 [dev.other] **
            TOTAL PSS: 888888 TOTAL RSS: 888889
            ** MEMINFO in pid 123 [dev.demo] **
                             Pss  Private  Private  SwapPss     Rss     Heap     Heap     Heap
                           Total    Dirty    Clean    Dirty   Total     Size    Alloc     Free
                          ------   ------   ------   ------  ------   ------   ------   ------
              Native Heap    100       90        1        0      200      300      250       50
              Dalvik Heap    400      390        1        0      500      600      450      150
                    TOTAL   1000      900       10        0     2000      900      700      200
            App Summary
                                   Pss(KB)                        Rss(KB)
                                    ------                         ------
                       Java Heap:      400                            500
                     Native Heap:       91                            191
                         TOTAL PSS:   1000            TOTAL RSS:     2000       TOTAL SWAP PSS: 0
            ** MEMINFO in pid 124 [dev.demo:remote] **
            TOTAL PSS: 777777 TOTAL RSS: 777778
        """.trimIndent()
        val result = DeviceDiagnostics.memory(raw, "dev.demo")
        val report = result.reports().single()
        val metrics = report.getValue("metrics").jsonObject
        assertEquals(JsonPrimitive(123), report["pid"])
        for ((key, value) in mapOf("totalPssKb" to 1000, "totalRssKb" to 2000, "nativeHeapSizeKb" to 300,
            "nativeHeapAllocKb" to 250, "nativeHeapFreeKb" to 50, "dalvikHeapSizeKb" to 600, "summaryJavaHeapPssKb" to 400,
            "nativeHeapPssKb" to 100, "summaryNativeHeapPssKb" to 91, "summaryNativeHeapRssKb" to 191)) {
            assertEquals(key, JsonPrimitive(value), metrics[key])
        }
        assertEquals(JsonArray(emptyList()), report["missing"])
        assertEquals(JsonPrimitive("parsed"), result["status"])
        assertFalse(result.toString().contains("888888"))
        assertFalse(result.toString().contains("777777"))
    }

    @Test fun unknownMemoryTotalsAndHeapLayoutStayMissingInsteadOfZero() {
        val result = DeviceDiagnostics.memory("""
            ** MEMINFO in pid 123 [dev.demo] **
            TOTAL PSS: not-a-number TOTAL RSS: -1
            Native Heap 1 2 3 4 5 6
            ** MEMINFO in pid broken [dev.other] **
            TOTAL PSS: 345 TOTAL RSS: 456
        """.trimIndent(), "dev.demo")
        val report = result.reports().single()
        assertTrue(report.getValue("metrics").jsonObject.isEmpty())
        assertTrue(report.getValue("missing").jsonArray.contains(JsonPrimitive("totalPssKb")))
        assertEquals(JsonPrimitive("missing"), report["status"])
        assertFalse(result.toString().contains("345"))
        val none = DeviceDiagnostics.memory("TOTAL PSS: 1\n** MEMINFO in pid 10 [dev.demo.extra] **\nTOTAL PSS: 2", "dev.demo")
        assertTrue(none.reports().isEmpty())
        assertEquals(JsonPrimitive("missing"), none["status"])
    }

    @Test fun conflictingMemoryValuesAreInvalidAndSeparateTargetReportsAreNotSummed() {
        val result = DeviceDiagnostics.memory("""
            ** MEMINFO in pid 123 [dev.demo] **
            TOTAL PSS: 100 TOTAL RSS: 200
            TOTAL PSS: 101
            ** MEMINFO in pid 124 [dev.demo] **
            TOTAL PSS: 300 TOTAL RSS: 400
        """.trimIndent(), "dev.demo")
        assertEquals(2, result.reports().size)
        val first = result.reports()[0]
        assertFalse(first.getValue("metrics").jsonObject.containsKey("totalPssKb"))
        assertTrue(first.getValue("invalid").jsonArray.contains(JsonPrimitive("totalPssKb")))
        assertEquals(JsonPrimitive(300), result.reports()[1].getValue("metrics").jsonObject["totalPssKb"])
    }

    @Test fun framestatsUsesValidSessionTimingsAndExcludesFlagsAndDuplicates() {
        val start = 1_000_000_000L
        val result = DeviceDiagnostics.frames(profile(
            frame(start - 100_000_000, 10_000_000), frame(start, 10_000_000),
            frame(start + 20_000_000, 20_000_000), frame(start + 20_000_000, 20_000_000),
            frame(start + 50_000_000, 10_000_000, 1),
        ), start)
        assertEquals(JsonPrimitive(2), result["frameCount"])
        val filtered = result.getValue("filtered").jsonObject
        assertEquals(JsonPrimitive(1), filtered["beforeSession"])
        assertEquals(JsonPrimitive(1), filtered["nonzeroFlags"])
        assertEquals(JsonPrimitive(1), filtered["duplicates"])
        val jank = result.getValue("jank").jsonObject
        assertEquals(JsonPrimitive(1), jank["count"])
        assertEquals(JsonPrimitive(0.5), jank["ratio"])
        assertEquals(JsonPrimitive(40_000_000), result.getValue("sampleWindow").jsonObject["spanNanos"])
        assertFalse(result.containsKey("fps"))
        assertEquals(JsonPrimitive("CLOCK_MONOTONIC"), result["clock"])
    }

    @Test fun framestatsRejectsInvalidOrderingSentinelsAndUnrecognizedCumulativeSummaries() {
        val start = 1_000_000_000L
        val reversed = frame(start, 10_000_000).split(',').toMutableList().apply { this[9] = (start - 1).toString() }.joinToString(",")
        val sentinel = frame(start, 10_000_000).split(',').toMutableList().apply { this[13] = Long.MAX_VALUE.toString() }.joinToString(",")
        val result = DeviceDiagnostics.frames(profile(reversed, sentinel, frame(start, 0), frame(start, 60_000_000_001)), start)
        assertEquals(JsonPrimitive(0), result["frameCount"])
        assertEquals(JsonPrimitive(4), result.getValue("filtered").jsonObject["malformed"])
        assertEquals(JsonNull, result.getValue("durationStatsNanos").jsonObject["mean"])
        assertEquals(JsonNull, result.getValue("jank").jsonObject["ratio"])
        val cumulative = DeviceDiagnostics.frames("Total frames rendered: 100\nJanky frames: 10 (10%)\n50th percentile: 5ms", start)
        assertEquals(JsonPrimitive("missing"), cumulative["status"])
        assertEquals(JsonPrimitive(0), cumulative["frameCount"])
        val noColumns = DeviceDiagnostics.frames("---PROFILEDATA---\nFlags,IntendedVsync,FrameCompleted\n0,1,2\n---PROFILEDATA---", 0)
        assertEquals(JsonPrimitive("missing"), noColumns["status"])
    }

    @Test fun framestatsSupportsReorderedKnownColumnsAndBoundsSamples() {
        val start = 1_000_000_000L
        val header = frameHeader.removeSuffix(",").split(',')
        val row = frame(start, 20_000_000).removeSuffix(",").split(',')
        val reordered = "---PROFILEDATA---\n${header.reversed().joinToString(",")}\n${row.reversed().joinToString(",")}\n---PROFILEDATA---"
        assertEquals(JsonPrimitive(1), DeviceDiagnostics.frames(reordered, start)["frameCount"])
        val many = DeviceDiagnostics.frames(profile(*(1..310).map { frame(start + it * 30_000_000L, 10_000_000) }.toTypedArray()), start)
        assertEquals(JsonPrimitive(300), many["frameCount"])
        assertEquals(JsonPrimitive(10), many.getValue("filtered").jsonObject["sampleLimit"])
        assertEquals(JsonPrimitive(true), many["truncated"])
        assertTrue(many.toString().toByteArray().size < 64 * 1024)
    }
}
