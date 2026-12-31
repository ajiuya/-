package com.aicode.feature.agent.domain.analysis

import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LogDiagnosticsTest {
    private fun request(tool: ProjectTool) = ProjectQuery.parse(tool, mapOf("path" to JsonPrimitive("~/workspace/log.txt")))!!
    private fun report(text: String, tool: ProjectTool = ProjectTool.CRASH) = request(tool).diagnose(text.toByteArray()) {}
    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }

    @Test fun extractsCompilerAndAndroidResourceLocations() {
        val result = report("""
            > Task :app:compileDebugKotlin FAILED
            e: file:///root/workspace/Foo.kt:7:11 Unresolved reference: name
            w: /root/workspace/Foo.kt: (9, 13): unused
            src/Test.java:30: error: cannot find symbol
            ERROR: /src/res/layout/home.xml:6: AAPT: error: resource not found.
            unrelated stdout
        """.trimIndent(), ProjectTool.BUILD)
        assertEquals(JsonPrimitive(3), result["errors"])
        assertEquals(JsonPrimitive(1), result["warnings"])
        assertEquals(JsonPrimitive(11), result.rows()[0]["column"])
        assertEquals(JsonPrimitive(9), result.rows()[1]["line"])
        assertEquals(JsonPrimitive(13), result.rows()[1]["column"])
        assertEquals(JsonPrimitive("src/Test.java"), result.rows()[2]["file"])
        assertEquals(JsonPrimitive(6), result.rows()[3]["line"])
        assertFalse(result.toString().contains("unrelated"))
    }

    @Test fun compilerNotesAndInformationWithLocationsAreNotErrors() {
        val result = report("""
            src/Main.java:12: Note: unchecked operations
            src/Main.java:13:5: info: inlined here
            info: src/Main.java:14: details
            src/Main.java:15: warning: unused
        """.trimIndent(), ProjectTool.BUILD)
        assertEquals(JsonPrimitive(0), result["errors"])
        assertEquals(JsonPrimitive(1), result["warnings"])
        assertEquals(JsonPrimitive(15), result.rows().single()["line"])
    }

    @Test fun keepsGradleFailureContextAndHidesCredentials() {
        val result = report("""
            * Where:
            Build file '/src/app/build.gradle.kts' line: 42
            * What went wrong:
            Execution failed for task ':app:compileDebugJavaWithJavac'.
            > SDK location not found.
            Caused by: IOException Authorization: Bearer hidden-value
            * Try:
            ordinary text
        """.trimIndent(), ProjectTool.BUILD)
        assertEquals(JsonPrimitive(42), result.rows().first()["line"])
        assertTrue(result.toString().contains("SDK location"))
        assertFalse(result.toString().contains("hidden-value"))
        assertFalse(result.toString().contains("ordinary text"))
    }

    @Test fun preservesUnknownTaskStatusAndRejectsOversizeOrCancelledInputs() {
        val request = ProjectQuery.parse(ProjectTool.BUILD, mapOf("history_id" to JsonPrimitive("history-1")))!!
        val result = request.diagnose("BUILD SUCCESSFUL".toByteArray(), "UNKNOWN", null) {}
        assertEquals(JsonPrimitive("UNKNOWN"), result["taskStatus"])
        assertEquals(JsonNull, result["exitCode"])
        assertThrows(AnalysisLimit::class.java) { request.diagnose(ByteArray(MAX_LOG_BYTES.toInt() + 1)) {} }
        assertThrows(CancellationException::class.java) { request.diagnose(byteArrayOf(32)) { throw CancellationException() } }
        assertEquals(JsonPrimitive(false), report("x".repeat(4200))["complete"])
    }

    @Test fun skipsStackFramesAndUnrelatedLinesInsideGradleFailures() {
        val log = """
            * What went wrong:
            Execution failed for task ':app:check'.
            > Could not resolve dependency with apiToken=hidden-value
            private detail
            at dev.test.Main.build(Main.java:12)
            * Try:
            w: Main.kt:5:4 old option
        """.trimIndent()
        val result = report(log, ProjectTool.BUILD)
        assertEquals(JsonPrimitive(2), result["errors"])
        assertEquals(JsonPrimitive(1), result["warnings"])
        for (value in listOf("hidden-value", "private detail", "Main.java")) assertFalse(result.toString().contains(value))
    }

    @Test fun historicalPagesPinTaskStateAndMarkPartialSnapshots() {
        val args = mapOf("history_id" to JsonPrimitive("history"), "limit" to JsonPrimitive(1))
        val input = "error: first\nwarning: second".toByteArray()
        val request = ProjectQuery.parse(ProjectTool.BUILD, args)!!
        val first = request.diagnose(input, "RUNNING", null, partialHistory = true) {}
        assertEquals(JsonPrimitive(false), first["complete"])
        val next = ProjectQuery.parse(ProjectTool.BUILD, args + mapOf("offset" to first.getValue("nextOffset"),
            "expectedSha256" to first.getValue("sha256")))!!
        val second = next.diagnose(input, "RUNNING", null, partialHistory = true) {}
        assertEquals(JsonPrimitive("second"), second.rows().single()["message"])
        assertThrows(AnalysisChanged::class.java) { next.diagnose(input, "FINISHED", 1, partialHistory = true) {} }
    }

    @Test fun followsJavaExceptionChainAndReportsCandidateFrames() {
        val result = report("""
            01-01 10:30:00.123 123 123 E AndroidRuntime: FATAL EXCEPTION: main
            E/AndroidRuntime( 123): Process: com.example, PID: 123
            E/AndroidRuntime( 123): java.lang.RuntimeException: failed
            E/AndroidRuntime( 123): at android.os.Handler.dispatch(Handler.java:99)
            E/AndroidRuntime( 123): Caused by: java.lang.IllegalStateException: token=private-data
            E/AndroidRuntime( 123): at com.example.Home.load(Home.kt:18)
        """.trimIndent())
        assertEquals(JsonPrimitive("com.example"), result["process"])
        assertEquals(JsonPrimitive("java.lang.IllegalStateException"), result["deepestException"])
        assertEquals(JsonPrimitive("com.example.Home.load"), result["firstAppFrameCandidate"])
        assertEquals(JsonPrimitive(18), result.rows().last()["line"])
        assertFalse(result.toString().contains("private-data"))
    }

    @Test fun pairsNativeFatalWithOnlyItsOwnTombstone() {
        val fatal = "F libc: Fatal signal 11 (SIGSEGV), code 1 in tid 123, pid 120"
        val summary = "F DEBUG: signal 11 (SIGSEGV), code 1"
        val crash = "$fatal\nF DEBUG: Cmdline: dev.demo\nF DEBUG: pid: 120, tid: 123\n$summary"
        val result = report(crash)
        assertEquals(JsonPrimitive(false), result["multipleReports"])
        assertEquals(JsonPrimitive("dev.demo"), result["process"])
        assertEquals(JsonPrimitive("signal"), result.rows().single()["kind"])
        assertEquals(JsonPrimitive(true), report("$crash\n$crash")["multipleReports"])
        assertEquals(JsonPrimitive(true), report("$fatal\nF DEBUG: pid: 221, tid: 222\n$summary")["multipleReports"])
        assertEquals(JsonPrimitive(true), report("$summary\n$summary")["multipleReports"])
    }

    @Test fun distinguishesAnrMainThreadAndNativeFrames() {
        val anr = report("""
            ANR in dev.demo (dev.demo/.Main)
            Reason: Input dispatching timed out
            "worker" prio=5 tid=4 Waiting
            at dev.demo.Worker.waitForTask(Worker.java:21)
            "main" prio=5 tid=1 Blocked
            at dev.demo.Screen.render(Screen.kt:9)
        """.trimIndent())
        assertEquals(JsonPrimitive("anr"), anr["format"])
        assertEquals(JsonPrimitive("dev.demo.Screen.render"), anr["firstAppFrameCandidate"])
        val native = report("""
            signal 11 (SIGSEGV), code 1
            Abort message: 'failed password=private-value'
            #00 pc 00001abc /data/app/lib/arm64/libdemo.so (render+20)
        """.trimIndent())
        assertEquals(JsonPrimitive("native"), native["format"])
        assertEquals(JsonPrimitive("libdemo.so"), native.rows().last()["library"])
        assertFalse(native.toString().contains("private-value"))
        assertEquals(JsonPrimitive("unknown"), report("not a report")["format"])
    }
}
