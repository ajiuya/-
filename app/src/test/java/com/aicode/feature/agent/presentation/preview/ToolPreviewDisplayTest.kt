package com.aicode.feature.agent.presentation.preview

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.graphics.Color
import com.aicode.R
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.component.formatToolResult
import com.aicode.feature.agent.presentation.component.toolActionPlaceholderRes
import com.aicode.feature.agent.presentation.component.toolRunningLabelRes
import com.aicode.feature.apkanalysis.domain.ApkQuery
import com.aicode.feature.apkanalysis.domain.ApkTool
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import com.aicode.feature.devicedebug.domain.deviceParameters
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ToolPreviewDisplayTest {
    private data class Case(val args: String, val visible: String)
    private val apkHash = "a".repeat(64)
    private val cases = linkedMapOf(
        "readFile" to Case("""{"path":"/work/public.kt","start_line":2,"end_line":9}""", "public.kt"),
        "apkInfo" to Case("""{"path":"~/workspace/demo.apk","section":"manifest"}""", "demo.apk"),
        "apkResources" to Case("""{"path":"~/workspace/sample.apk","section":"resources"}""", "sample.apk"),
        "apkDex" to Case("""{"path":"~/workspace/app.apk","section":"members","className":"demo.App"}""", "app.apk"),
        "apkDecompile" to Case("""{"path":"~/workspace/app.apk","dex":"classes.dex","className":"demo.Home"}""", "demo.Home"),
        "apkSmali" to Case("""{"path":"~/workspace/app.apk","dex":"classes2.dex","className":"demo.App"}""", "classes2.dex"),
        "apkXref" to Case("""{"path":"~/workspace/app.apk","section":"field","className":"demo.App","memberName":"count"}""", "count"),
        "apkXml" to Case("""{"path":"~/workspace/app.apk","entry":"res/layout/home.xml"}""", "home.xml"),
        "apkResourceRef" to Case("""{"path":"~/workspace/app.apk","resourceId":"0x7f010000"}""", "0x7f010000"),
        "apkDiff" to Case("""{"path":"~/workspace/app.apk","basePath":"~/workspace/old.apk"}""", "old.apk"),
        "apkMethodDiff" to Case("""{"path":"~/workspace/app.apk","basePath":"~/workspace/old.apk","className":"dev.Demo"}""", "dev.Demo"),
        "apkStrings" to Case("""{"path":"~/workspace/app.apk","query":"Welcome"}""", "Welcome"),
        "apkFind" to Case("""{"path":"~/workspace/app.apk","section":"class","query":"Greeter"}""", "Greeter"),
        "apkCallGraph" to Case("""{"path":"~/workspace/app.apk","className":"demo.App","memberName":"run","packagePrefix":"demo.ui"}""", "demo.ui"),
        "apkClassTree" to Case("""{"path":"~/workspace/app.apk","section":"parents","className":"demo.Base"}""", "demo.Base"),
        "apkNative" to Case("""{"path":"~/workspace/app.apk","section":"exports","entry":"lib/arm64-v8a/libdemo.so"}""", "libdemo.so"),
        "apkControlFlow" to Case("""{"path":"~/workspace/app.apk","section":"edges","className":"demo.App","methodIndex":12}""", "demo.App"),
        "apkRetrace" to Case("""{"path":"~/workspace/mapping.txt","className":"a.b"}""", "mapping.txt"),
        "apkResourceValues" to Case("""{"path":"~/workspace/sample.apk","query":"string/app_name"}""", "app_name"),
        "apkSdkDetect" to Case("""{"path":"~/workspace/app.apk","query":"Flutter"}""", "Flutter"),
        "apkVerify" to Case("""{"path":"~/workspace/app.apk"}""", "app.apk"),
        "apkSplit" to Case("""{"path":"~/workspace/app.apks"}""", "app.apks"),
        "apkDataFlow" to Case("""{"path":"~/workspace/app.apk","section":"uses","dex":"classes.dex","className":"demo.App","methodIndex":12,"register":4,"address":0,"expectedSha256":"$apkHash"}""", "register: 4"),
        "apkUiTrace" to Case("""{"path":"~/workspace/app.apk","section":"xml","resourceId":"0x7f010010"}""", "0x7f010010"),
        "apkComponentGraph" to Case("""{"path":"~/workspace/app.apk","section":"navigation","query":"demo.Home"}""", "navigation"),
        "apkDependencyGraph" to Case("""{"path":"~/workspace/app.apk","section":"inheritance","startDex":2,"expectedSha256":"$apkHash"}""", "startDex: 2"),
        "apkCrashTrace" to Case("""{"path":"~/workspace/app.apk","section":"stack","stackTrace":"at demo.PrivateFrame.run(App.kt:42)"}""", "section: stack"),
        "apkSizeDiff" to Case("""{"path":"~/workspace/app.apk","basePath":"~/workspace/old.apk","section":"abi"}""", "old.apk"),
        "apkAssetPreview" to Case("""{"path":"~/workspace/app.apk","entry":"assets/banner.png","section":"structure"}""", "banner.png"),
        "apkReport" to Case("""{"path":"~/workspace/app.apk","section":"html"}""", "html"),
        "apkValueTrace" to Case("""{"path":"~/workspace/app.apk","section":"arguments","className":"demo.App","memberName":"run","descriptor":"(I)V","depth":3}""", "descriptor: (I)V"),
        "apkAsyncTrace" to Case("""{"path":"~/workspace/app.apk","section":"coroutines","query":"refresh","startDex":2,"dexLimit":1,"startCandidate":436,"expectedSha256":"$apkHash","expectedSetSha256":"$apkHash","mappingPath":"~/workspace/hidden.map","expectedMappingSha256":"$apkHash"}""", "coroutines"),
        "apkKotlin" to Case("""{"path":"~/workspace/app.apk","section":"metadata","className":"demo.Home"}""", "demo.Home"),
        "apkComposeTree" to Case("""{"path":"~/workspace/app.apk","section":"tree","query":"HomeScreen","depth":2}""", "depth: 2"),
        "apkNavigation" to Case("""{"path":"~/workspace/app.apk","section":"code","query":"settings"}""", "settings"),
        "apkSourceLink" to Case("""{"path":"~/workspace/app.apk","section":"source","className":"demo.App","sourcePaths":["~/workspace/Main.kt"],"mappingPath":"~/workspace/r8.txt"}""", "demo.App"),
        "apkNativeCrash" to Case("""{"path":"~/workspace/app.apk","section":"frames","entry":"lib/arm64-v8a/libapp.so","symbolsPath":"~/workspace/native.debug","stackTrace":"#00 pc 1234 libapp.so"}""", "libapp.so"),
        "apkRoomSchema" to Case("""{"path":"~/workspace/app.apk","section":"migrations","query":"User"}""", "migrations"),
        "apkStartup" to Case("""{"path":"~/workspace/app.apk","section":"chain","depth":4}""", "depth: 4"),
        "apkApiCompat" to Case("""{"path":"~/workspace/app.apk","section":"calls","sdk":28,"apiPath":"~/workspace/api.xml"}""", "sdk: 28"),
        "apkResourceResolve" to Case("""{"path":"~/workspace/app.apk","section":"values","resourceId":"0x7f010010","locale":"zh-CN","density":320,"sdk":31,"night":true,"orientation":"land","smallestWidthDp":600}""", "smallestWidthDp: 600"),
        "apkSplitView" to Case("""{"path":"~/workspace/app.apk","section":"classes","query":"demo.App","splitPaths":["~/workspace/features.apk"]}""", "demo.App"),
        "apkAnrTrace" to Case("""{"path":"~/workspace/app.apk","section":"frames","logPath":"~/workspace/anr.txt"}""", "section: frames"),
        "apkThreadGraph" to Case("""{"path":"~/workspace/app.apk","section":"waits","logPath":"~/workspace/threads.log"}""", "section: waits"),
        "apkLifecycle" to Case("""{"path":"~/workspace/app.apk","section":"callbacks","query":"onCreate"}""", "onCreate"),
        "apkArchitecture" to Case("""{"path":"~/workspace/app.apk","section":"layers","query":"Repository"}""", "layers"),
        "apkModuleMap" to Case("""{"path":"~/workspace/app.apk","section":"modules","query":"feature"}""", "feature"),
        "apkDeadCode" to Case("""{"path":"~/workspace/app.apk","section":"methods","query":"helper"}""", "helper"),
        "apkUnusedResources" to Case("""{"path":"~/workspace/app.apk","section":"resources","query":"icon"}""", "icon"),
        "apkDuplicate" to Case("""{"path":"~/workspace/app.apk","section":"files","query":"assets"}""", "assets"),
        "apkMemoryProfile" to Case("""{"path":"~/workspace/app.apk","section":"memory","logPath":"~/workspace/meminfo.txt"}""", "section: memory"),
        "apkPerformanceTrace" to Case("""{"path":"~/workspace/app.apk","section":"events","logPath":"~/workspace/startup.pftrace"}""", "section: events"),
        "apkRegressionTrace" to Case("""{"path":"~/workspace/app.apk","section":"frames","basePath":"~/workspace/baseline.apk","stackTrace":"at demo.App.run(App.kt:42)"}""", "section: frames"),
        "apkBundle" to Case("""{"path":"~/workspace/release.aab","section":"delivery","query":"feature","offset":1,"limit":2,"expectedSha256":"$apkHash","expectedSetSha256":"$apkHash"}""", "release.aab"),
        "codeOutline" to Case("""{"path":"~/workspace/App.kt"}""", "App.kt"),
        "findDefinition" to Case("""{"symbol":"App","language":"kotlin"}""", "App"),
        "findReferences" to Case("""{"symbol":"loadData","language":"java"}""", "loadData"),
        "buildDiagnostics" to Case("""{"history_id":"build-history-1"}""", "build-history-1"),
        "androidCrash" to Case("""{"path":"~/workspace/crash.log"}""", "crash.log"),
        "projectMap" to Case("""{"path":"~/workspace/core"}""", "core"),
        "codeContext" to Case("""{"symbol":"load","target":"~/workspace/Screen.kt"}""", "Screen.kt"),
        "callHierarchy" to Case("""{"symbol":"main","direction":"callees"}""", "callees"),
        "changeImpact" to Case("""{"symbol":"refresh","depth":3}""", "refresh"),
        "findSimilarCode" to Case("""{"symbol":"showDialog","line":12}""", "showDialog"),
        "gradleInsight" to Case("""{"query":"androidx.core"}""", "androidx.core"),
        "resourceTrace" to Case("""{"resource":"string/app_name"}""", "app_name"),
        "testReport" to Case("""{"path":"~/workspace/TEST-app.xml"}""", "TEST-app.xml"),
        "loadTools" to Case("""{"groups":["android"]}""", "android"),
        "gitStatus" to Case("""{"limit":24}""", "24"),
        "gitDiff" to Case("""{"path":"~/workspace/App.kt","staged":true}""", "App.kt"),
        "androidEnv" to Case("""{"path":"~/workspace/app/build.gradle"}""", "build.gradle"),
        "testSelector" to Case("""{"paths":["~/workspace/View.kt"]}""", "View.kt"),
        "runTests" to Case("""{"task":":app:testDebugUnitTest"}""", "testDebugUnitTest"),
        "verifyChanges" to Case("""{"testReport":"~/workspace/TEST-suite.xml"}""", "TEST-suite.xml"),
        "batchEdit" to Case("""{"edits":[{"path":"~/workspace/Book.kt"}]}""", "Book.kt"),
        "structuredEdit" to Case("""{"path":"~/workspace/config.json","fields":["flag"]}""", "config.json"),
        "renameSymbol" to Case("""{"symbol":"Old","newName":"NewName"}""", "NewName"),
        "symbolIndex" to Case("""{"symbol":"Screen"}""", "Screen"),
        "composeTree" to Case("""{"symbol":"RootView"}""", "RootView"),
        "roomSchema" to Case("""{"symbol":"UserDao"}""", "UserDao"),
        "sendFile" to Case("""{"paths":["/work/report.pdf"],"names":["final.pdf"]}""", "report.pdf"),
        "viewImage" to Case("""{"images":["/work/photo.png"],"detail":"high"}""", "photo.png"),
        "writeFile" to Case("""{"path":"/work/a","content":"actual new source","overwrite":false}""", "actual new source"),
        "editFile" to Case("""{"path":"/work/a","edits":[{"old_string":"before","new_string":"after","replace_all":true}]}""", "after"),
        "generateImage" to Case("""{"prompt":"blue lake","size":"1024x1024","n":1}""", "blue lake"),
        "Bash" to Case("""{"command":"printf hello","timeout":12}""", "printf hello"),
        "Shizuku" to Case("""{"command":"wm size","timeout":10}""", "wm size"),
        "Root" to Case("""{"command":"id","elevate":true}""", "elevate: true"),
        "terminal" to Case("""{"action":"send","tab_id":"term-1","input":"printf real","submit":false}""", "printf real"),
        "list" to Case("""{"args":"-la /work"}""", "-la /work"),
        "search" to Case("""{"args":"-n public /work"}""", "-n public /work"),
        "history" to Case("""{"action":"search","query":"public caller history","limit":5}""", "public caller history"),
        "chatHistory" to Case("""{"action":"read","message_id":"original-input","body_limit":768}""", "original-input"),
        "loadSkill" to Case("""{"skill_name":"dev-god"}""", "dev-god"),
        "askUserQuestion" to Case("""{"questions":[{"question":"Choose a color?","header":"Color","options":[{"label":"Blue","description":"Ocean"}],"multiSelect":false}]}""", "Choose a color?"),
        "manageMcp" to Case("""{"action":"add_stdio","server_name":"public-server","command":"node","args":["server.js"]}""", "public-server"),
        "websearch" to Case("""{"query":"latest Kotlin","queries":["Kotlin official"]}""", "Kotlin official"),
        "webfetch" to Case("""{"url":"https://example.test/page","format":"text"}""", "example.test/page"),
        "media" to Case("""{"action":"prepare","items":[{"name":"Episode 1","url":"https://example.test/1.mp4","kind":"video"}]}""", "Episode 1"),
        "mediasearch" to Case("""{"queries":["public archives"],"sources":["commons"],"limit":5}""", "public archives"),
        "mediacatalog" to Case("""{"api":"https://example.test/api","query":"nature","episodes":[{"name":"Episode 2","url":"https://example.test/2.mp4"}]}""", "Episode 2"),
        "videosearch" to Case("""{"action":"detail","source":"catalog-a","id":"film-1","page":2}""", "film-1"),
        "goalStatus" to Case("""{"action":"complete","reason":"Verified result"}""", "Verified result"),
        "todo" to Case("""{"items":[{"subject":"Run tests","description":"Model regression","status":"in_progress","priority":1}]}""", "Run tests"),
        "memory" to Case("""{"action":"save","name":"architecture","scope":"project","content":"public architecture","project_id":"project-a"}""", "public architecture"),
        "task" to Case("""{"action":"create","agent":"Reviewer","description":"Review files","prompt":"Inspect public files"}""", "Inspect public files"),
        "messageParent" to Case("""{"message":"Tests completed"}""", "Tests completed"),
        "browser" to Case("""{"action":"navigate","url":"https://example.test","tabId":"tab-1"}""", "example.test"),
        "deviceSession" to Case("""{"action":"bind","packageName":"demo.test"}""", "demo.test"),
        "deviceInfo" to Case("{}", ""),
        "deviceApps" to Case("""{"packageName":"demo.test"}""", "demo.test"),
        "deviceScreenshot" to Case("{}", ""),
        "deviceUiTree" to Case("{}", ""),
        "deviceAction" to Case("""{"observationId":"obs-1","nodeId":"node-2","action":"setText","text":"private-input"}""", "node-2"),
        "deviceWait" to Case("""{"resourceId":"demo.test:id/save","condition":"enabled","timeoutMs":1500}""", "demo.test:id/save"),
        "deviceInstall" to Case("""{"action":"prepare","path":"~/workspace/debug.apk"}""", "debug.apk"),
        "deviceLaunch" to Case("{}", ""),
        "deviceLogcat" to Case("""{"limit":100}""", "limit: 100"),
        "deviceCrashTrace" to Case("{}", ""),
        "devicePerformance" to Case("{}", ""),
        "deviceUiTest" to Case("""{"steps":[{"action":"observe"},{"action":"setText","resourceId":"demo.test:id/query","text":"private-input"}]}""", "steps: 2"),
        "deviceVisualDiff" to Case("""{"beforeId":"img-a","afterId":"img-b","channelThreshold":15}""", "img-b"),
        "virtualDisplay" to Case("""{"action":"tap","observation_id":"obs-1","node_id":"button-2","x":15,"y":30}""", "button-2"),
        "ffmpeg" to Case("""{"action":"clip","input":"/work/in.mp4","output":"/work/out.mp4","startTime":"00:01:00","duration":"20"}""", "00:01:00"),
        "scheduleTask" to Case("""{"action":"create","label":"Daily report","prompt":"Summarize work","hour":9,"minute":30,"enabled":true}""", "Daily report"),
    )
    private fun target(name: String = "Bash", args: String = "{}", content: String = "", stage: ToolPreviewStage = ToolPreviewStage.RUNNING) =
        ToolPreviewTarget("id", name, args, content, stage)

    @Test fun allProfilesRenderKnownFieldsBeforeOutputAndActualResultsAfterward() {
        assertEquals(125, cases.size)
        assertEquals(cases.keys, toolPreviewProfiles.keys)
        assertEquals(ApkTool.ids, cases.keys.filter { it.startsWith("apk") }.toSet())
        for (name in ApkTool.ids) assertEquals(name, "files", toolPreviewProfileOf(name).family)
        cases.forEach { (name, case) ->
            val waiting = buildToolPreviewDisplay(target(name, case.args))
            if (case.visible.isEmpty()) {
                assertTrue(name, toolPreviewProfileOf(name).fields.isEmpty())
                assertEquals(name, "", waiting.copyText)
                assertEquals(name, "{}", waiting.taskArgs)
            } else assertTrue("$name: ${waiting.copyText}", waiting.copyText.contains(case.visible))
            assertEquals("", waiting.result)
            val finished = buildToolPreviewDisplay(target(name, case.args,
                """{"status":"success","data":{"output":"first\n  indented\nlast"}}""", ToolPreviewStage.COMPLETED))
            assertEquals("$name", "first\n  indented\nlast", finished.result)
            assertEquals(finished.result, finished.body)
            assertEquals(ToolPreviewDiff(), finished.diff)
        }
    }

    @Test fun deviceProfilesHaveOnlyDeclaredPublicFieldsAndSpecificLabels() {
        assertEquals(DeviceToolsCatalog.names, cases.keys.filter { it.startsWith("device") }.toSet())
        for (name in DeviceToolsCatalog.names) {
            val profile = toolPreviewProfileOf(name)
            assertEquals(name, "device", profile.family)
            assertEquals(name, deviceParameters(name).keys - "text", profile.fields)
            assertEquals(name, ToolPreviewKind.TEXT, target(name).kind)
            assertNotEquals(name, R.string.chat_tool_action_generic, toolActionPlaceholderRes(name))
            assertNotEquals(name, R.string.chat_status_calling_tool, toolRunningLabelRes(name))
            assertEquals(name, toolActionPlaceholderRes(name), toolActionPlaceholderRes(name.uppercase()))
            assertEquals(name, toolRunningLabelRes(name), toolRunningLabelRes(name.uppercase()))
        }
    }

    @Test fun deviceInputsAreNotPreviewedOrCopiedButActualResultsRemainVisible() {
        for (name in listOf("deviceAction", "deviceUiTest")) {
            val raw = cases.getValue(name).args
            val input = """{"tool_title":"private-input","description":"private-input",${raw.drop(1)}"""
            for (stage in ToolPreviewStage.entries) {
                val failed = stage == ToolPreviewStage.FAILED
                val output = if (failed) """{"status":"error","message":"cancelled"}"""
                    else """{"status":"success","data":{"output":"real result"}}"""
                val tool = target(name, input, output, stage).copy(actionTitle = "private-input")
                assertNull(safePreviewActionTitle(tool))
                val display = buildToolPreviewDisplay(tool)
                val detail = toolDetailBodyOf(display, "not executed", "hidden", "empty")
                val copy = toolPreviewCopyText(display.command, detail, display.actionSummary)
                for (text in listOf(display.parameterText, display.taskArgs, display.body, display.copyText, detail, copy)) {
                    assertFalse("$name: $stage", text.contains("private-input"))
                    assertFalse("$name: $stage", text.contains("demo.test:id/query"))
                }
                if (name == "deviceUiTest") assertEquals("""{"steps":2}""", display.taskArgs)
                else assertEquals("setText", display.actionSummary)
                if (stage == ToolPreviewStage.PREPARING) assertEquals("", display.result)
                else {
                    val expected = if (failed) "cancelled" else "real result"
                    assertEquals(expected, display.result)
                    assertTrue(display.copyText.contains(expected))
                    assertTrue(copy.contains(expected))
                }
            }
            val partial = target(name, raw.substringBefore("private-input") + "private-input", stage = ToolPreviewStage.PREPARING)
            assertFalse(safePreviewArgs(partial).toString().contains("private-input"))
            assertFalse(buildToolPreviewDisplay(partial).copyText.contains("private-input"))
        }
        val projected = target("deviceUiTest", """{"steps":2}""")
        assertEquals("steps: 2", buildToolPreviewDisplay(projected).copyText)
        for (malformed in listOf("""{"steps":"private-input"}""", """{"steps":{"text":"private-input"}}""")) {
            assertEquals("{}", buildToolPreviewDisplay(target("DEVICEUITEST", malformed)).taskArgs)
        }
    }

    @Test fun apkStudySummariesUseOnlyPublicFieldsOfValidQueries() {
        val privateInputs = setOf("logPath", "symbolsPath", "apiPath", "mappingPath", "sourcePaths", "splitPaths", "basePath",
            "stackTrace", "expectedSha256", "expectedSetSha256", "expectedMappingSha256", "expectedBaseSha256")
        for (tool in ApkTool.entries) {
            val fields = tool.studyFields ?: continue
            val args = cases.getValue(tool.id).args
            val input = Json.parseToJsonElement(args) as JsonObject
            assertNotNull(tool.id, ApkQuery.parse(tool, input))
            assertEquals(tool.id, setOf("path", "section", "offset", "limit") + (fields - privateInputs), toolPreviewProfileOf(tool.id).fields)
            assertEquals(tool.id, JsonObject(input - privateInputs), safePreviewArgs(target(tool.id, args)))
        }
    }

    @Test fun decompilePreviewShowsTheSelectedView() {
        for (section in listOf("related", "paired")) {
            val args = """{"path":"~/workspace/app.apk","dex":"classes.dex","className":"demo.Home","methodIndex":0,"section":"$section","expectedSha256":"$apkHash"}"""
            val display = buildToolPreviewDisplay(target("apkDecompile", args))
            assertTrue(display.parameterText.contains("section: $section"))
            assertFalse(display.copyText.contains(apkHash))
        }
    }

    @Test fun apkStackFramesStayOutOfArgumentsDetailsAndCopy() {
        for (name in listOf("apkCrashTrace", "apkRetrace", "apkNativeCrash", "apkRegressionTrace")) {
            val path = if (name == "apkRetrace") "mapping.txt" else "app.apk"
            val section = if (name == "apkCrashTrace" || name == "apkRetrace") "stack" else "frames"
            val args = """{"path":"~/workspace/$path","section":"$section","stackTrace":"at demo.PrivateFrame.run(App.kt:42)"}"""
            for (stage in listOf(ToolPreviewStage.PREPARING, ToolPreviewStage.RUNNING, ToolPreviewStage.COMPLETED)) {
                val input = if (stage == ToolPreviewStage.PREPARING) args.dropLast(2) else args
                val display = buildToolPreviewDisplay(target(name, input, stage = stage))
                for (text in listOf(display.parameterText, display.taskArgs, display.body, display.copyText)) {
                    assertFalse("$name: $stage", text.contains("PrivateFrame"))
                }
            }
        }
    }

    @Test fun historyReadShowsMessageTextInTheCardAndPreview() {
        val name = "chatHistory"
        val response = """{"status":"success","data":{"message_id":"original-input","role":"user","content":"导出格式用 CSV","has_more":false}}"""
        val preview = buildToolPreviewDisplay(target(name, cases.getValue(name).args, response, ToolPreviewStage.COMPLETED))
        assertEquals("导出格式用 CSV", formatToolResult(response))
        assertEquals("导出格式用 CSV", preview.result)
        assertEquals(R.string.chat_tool_action_read_history, toolActionPlaceholderRes(name))
        assertEquals(R.string.chat_status_reading_history, toolRunningLabelRes(name))
    }

    @Test fun kindsFollowRc2InsteadOfTreatingEveryTextLookingToolAsText() {
        for (name in listOf("Bash", "terminal", "Root", "Shizuku")) assertEquals(ToolPreviewKind.COMMAND, target(name).kind)
        for (name in listOf("editFile", "writeFile")) assertEquals(ToolPreviewKind.FILE, target(name).kind)
        for (name in listOf("readFile", "search", "list", "webfetch") + ProjectTool.ids + cases.keys.filter { it.startsWith("apk") }) {
            assertEquals(name, ToolPreviewKind.TEXT, target(name).kind)
        }
        for (name in listOf("websearch", "loadSkill", "mcp__inspect")) assertEquals(ToolPreviewKind.GENERAL, target(name).kind)
        assertEquals(ToolPreviewKind.GENERAL, target("browser", """{"action":"getText"}""").kind)
        assertEquals(ToolPreviewKind.BROWSER, target("browser", """{"action":"hover"}""").kind)
        assertEquals(ToolPreviewKind.BROWSER, target("browser", "{}" ).kind)
        assertEquals(ToolPreviewKind.BROWSER, target("browser", """{"action":""}""").kind)
    }

    @Test fun sensitiveBaseAndLayoutPathsAlsoHideTheApkPreview() {
        for ((name, args) in listOf(
            "apkDiff" to """{"path":"~/workspace/app.apk","basePath":"~/workspace/secret/old.apk"}""",
            "apkXml" to """{"path":"~/workspace/app.apk","entry":"res/xml/credentials.xml"}""",
            "apkMethodDiff" to """{"path":"~/workspace/app.apk","basePath":"~/workspace/secret/old.apk"}""",
            "apkSizeDiff" to """{"path":"~/workspace/app.apk","basePath":"~/workspace/secret/old.apk"}""",
            "apkAssetPreview" to """{"path":"~/workspace/app.apk","entry":"assets/credentials.xml"}""",
            "buildDiagnostics" to """{"path":"~/workspace/secret/build.log"}""",
            "androidCrash" to """{"path":"~/workspace/secret/crash.log"}""",
            "codeOutline" to """{"path":"~/workspace/secret/User.kt"}""",
            "codeContext" to """{"symbol":"save","target":"~/workspace/secret/User.kt"}""",
            "findSimilarCode" to """{"symbol":"save","target":"~/workspace/secret/User.kt"}""",
            "testReport" to """{"path":"~/workspace/secret/TEST-app.xml"}""",
        )) {
            val display = buildToolPreviewDisplay(target(name, args, "hidden-body", ToolPreviewStage.COMPLETED))
            assertTrue(name, display.bodyHidden)
            for (text in listOf("hidden-body", "old.apk", "credentials.xml")) assertFalse(display.copyText.contains(text))
        }
    }

    @Test fun unknownMcpAndSubmitPlanUseOnlyGenericSafeFields() {
        for (name in listOf("brandNewTool", "mcp__server__inspect", "submitPlan")) {
            val display = buildToolPreviewDisplay(target(name,
                """{"action":"inspect","query":"public query","plan":"private-plan","unknownBlob":{"query":"private-nested"},"token":"hidden-value"}""",
                """{"items":[{"title":"public item","token":"private-result","reasoning":["private-thought"]}]}"""))
            assertTrue(display.parameterText.contains("public query"))
            assertTrue(display.result.contains("public item"))
            for (hidden in listOf("private-plan", "private-nested", "hidden-value", "private-result", "private-thought")) assertFalse(display.copyText.contains(hidden))
        }
    }

    @Test fun actionIsKeptBeforeTheParameterDisplayLimit() {
        val args = JsonObject((1..24).associate { "field$it" to JsonPrimitive("value$it") } +
            ("action" to JsonPrimitive("start")))

        val fields = previewParameterFields(args)

        assertEquals(24, fields.size)
        assertEquals(ToolPreviewField("action", "start"), fields.first())
    }

    @Test fun detailAndCopyNeverRecoverUnredactedArgumentsOrSensitiveFileBodies() {
        val tool = target(args = """{"command":"curl --token private-command","headers":{"X-Example":"private-header"}}""",
            content = "Authorization: Bearer private-output")
        val before = tool.copy()
        val display = buildToolPreviewDisplay(tool)
        for (text in listOf(display.command, display.parameterText, display.result, display.copyText, display.taskArgs, display.taskResult)) {
            assertFalse(text, text.contains("private-"))
        }
        assertEquals(before, tool)
        val sensitive = buildToolPreviewDisplay(target("editFile",
            """{"path":".env","edits":[{"old_string":"old-private","new_string":"new-private"}]}""", "unlabelled-private", ToolPreviewStage.PREPARING))
        assertTrue(sensitive.bodyHidden)
        assertEquals(ToolPreviewDiff(), sensitive.diff)
        assertFalse(sensitive.copyText.contains("private"))
    }

    @Test fun sensitiveBodiesKeepOnlyTheSafeTopLevelActionInDetailAndCopy() {
        val tool = target("terminal",
            """{"action":"send","tab_id":"term-1","input":"cat /work/.env","notify":true}""",
            "unlabelled private output").copy(actionTitle = "Read /work/.env")

        val display = buildToolPreviewDisplay(tool)

        assertTrue(display.bodyHidden)
        assertEquals("send", display.actionSummary)
        assertTrue(display.parameterText.startsWith("action: send"))
        assertTrue(display.parameterText.contains("tab_id: term-1"))
        assertTrue(display.parameterText.contains("notify: true"))
        assertTrue(display.copyText.contains("action: send"))
        assertFalse(display.copyText.contains("/work/.env"))
        assertFalse(display.copyText.contains("private output"))
        assertEquals("Read file", safePreviewActionTitle(tool.copy(actionTitle = "Read file")))
        assertNull(safePreviewActionTitle(tool))
    }

    @Test fun commandsKeepMultilineWhitespaceAndOneCopyWithoutRepeatingParametersAfterResult() {
        val command = "  printf first\nprintf second\n  "
        val args = JsonObject(mapOf("command" to JsonPrimitive(command), "timeout" to JsonPrimitive(20))).toString()
        val display = buildToolPreviewDisplay(target(args = args, content = "first\nsecond"))
        assertEquals(command, display.command)
        assertEquals("$ $command\n\nfirst\nsecond", display.copyText)
        assertFalse(display.copyText.contains("timeout"))
    }

    @Test fun fileDiffAndStructuredResultHunksUseRealSafeContentWithoutSuccessLookingFailureDiff() {
        val write = buildToolPreviewDisplay(target("writeFile", """{"path":"/work/a","content":"one\ntwo","overwrite":false}"""))
        assertEquals("path: /work/a\noverwrite: false\n\n+ one\n+ two", write.body)
        val edits = """{"path":"a.kt","edits":[{"old_string":"before","new_string":"after","replace_all":true}]}"""
        val edit = buildToolPreviewDisplay(target("editFile", edits))
        assertEquals(ToolPreviewDiff("before", "after"), edit.diff)
        assertTrue(edit.parameterText.contains("replace_all: true"))
        val result = buildToolPreviewDisplay(target("editFile", edits,
            """{"status":"success","data":{"path":"a.kt","hunks":[{"start_line":8,"diff":"-old\n+new"},{"start_line":22,"diff":"-before\n+after"}]}}"""))
        assertEquals(listOf(8, 22), result.resultHunks.map { it.startLine })
        assertTrue(result.copyText.contains("-old\n+new"))
        val failed = buildToolPreviewDisplay(target("editFile", edits, "failure", ToolPreviewStage.FAILED))
        assertEquals(ToolPreviewDiff(), failed.diff)
        assertEquals("failure", failed.result)
    }

    @Test fun preparedDraftsHaveOnlyReceivedArgumentsAndNeverOutputImagesOrExecution() {
        val tool = target("writeFile", """{"path":"a.kt","content":"first\nsecond""", "not-executed", ToolPreviewStage.PREPARING)
        val display = buildToolPreviewDisplay(tool)
        assertEquals("first\nsecond", display.diff.added)
        assertEquals("", display.result)
        assertEquals("", display.taskResult)
        assertFalse(display.copyText.contains("not-executed"))
        assertTrue(toolDetailBodyOf(display, "not executed", "hidden", "empty").startsWith("not executed\n"))
    }

    @Test fun outputNormalizationKeepsNestedEnvelopeWarningsPartialAndUnknownBodies() {
        assertEquals("a\nb", normalizeToolOutput("""{"status":"success","data":"{\"status\":\"success\",\"data\":{\"stdout\":\"a\\nb\"}}"}"""))
        val partial = normalizeToolOutput("""{"status":"partial","message":"partial warning","data":{"output":"real output"}}""")
        assertTrue(partial.contains("real output"))
        assertTrue(partial.contains("partial warning"))
        assertEquals("denied", normalizeToolOutput("""{"status":"error","message":"denied"}"""))
        assertEquals("plain\n    output", normalizeToolOutput("plain\n    output"))
        assertEquals("{broken", normalizeToolOutput("{broken"))
    }

    @Test fun commandOutputIsBoundedAtTheTailAndCopyDoesNotShrinkToEightVisibleLines() {
        val output = "old-head\n" + "line\n".repeat(60_000) + "new-tail"
        val display = buildToolPreviewDisplay(target(content = output))
        assertTrue(display.truncated)
        assertFalse(display.copyText.contains("old-head"))
        assertTrue(display.result.endsWith("new-tail"))
        assertTrue(display.result.lineSequence().count() > 8)
        assertTrue(display.copyText.length <= PREVIEW_TEXT_LIMIT * 3)
        assertEquals("b\nc", previewTailLines("a\nb\nc\n", 2))
    }

    @Test fun detailBlocksKeepEveryCharacterEmptyLineAndUnicodePairWithinABoundedLayout() {
        for (raw in listOf("", "\n", "\n\n", "line\n", "line\n\nnext\n", " \t indented\r\n", "x".repeat(1023) + "\uD83D\uDE80" + "y".repeat(8_000),
            List(1_000) { "line $it\n" }.joinToString(""))) {
            val blocks = toolDetailTextBlocks(AnnotatedString(raw))
            assertEquals(raw, blocks.joinToString("") { it.text.text + if (it.newlineAfter) "\n" else "" })
            assertTrue(blocks.all { it.text.length <= 1_024 && it.text.text.count { c -> c == '\n' } <= 16 })
            assertTrue(blocks.none { it.text.firstOrNull()?.isLowSurrogate() == true || it.text.lastOrNull()?.isHighSurrogate() == true })
        }
    }

    @Test fun detailBlocksPreserveDiffStylesAcrossChunkBoundariesAndCopyRemainsWhole() {
        val body = "- " + "removed ".repeat(180) + "\n+ " + "added ".repeat(180)
        val display = ToolPreviewDisplay("editFile", ToolPreviewStage.COMPLETED, result = body,
            resultHunks = listOf(com.aicode.feature.agent.presentation.component.EditHunk(1, body)))
        val blocks = display.terminalBody
        assertTrue(blocks.size > 2)
        assertEquals(body, blocks.joinToString("") { it.text.text + if (it.newlineAfter) "\n" else "" })
        assertEquals(body, display.copyText)
        assertSame(blocks, display.terminalBody)
        val colored = toolDetailTextBlocks(AnnotatedString("a".repeat(2_048),
            spanStyles = listOf(AnnotatedString.Range(SpanStyle(color = Color.Red), 1_020, 1_030))))
        assertEquals(1, colored[0].text.spanStyles.size)
        assertEquals(1, colored[1].text.spanStyles.size)
        assertEquals(1_020, colored[0].text.spanStyles.single().start)
        assertEquals(6, colored[1].text.spanStyles.single().end)
    }

    @Test fun schedulePrefillUsesReferencedWhitelistAndCannotCreateAnExecutableCall() {
        val display = buildToolPreviewDisplay(target("scheduleTask",
            """{"action":"update","taskId":"schedule-a","providerId":"provider-a","reasoningEffort":"low","prefillToolCall":{"toolName":"Bash","arguments":{"command":"printf ok; token=private-command","timeout":20,"mystery":"private-unknown","env":{"RANDOM":"private-env"}}}}"""))
        for (visible in listOf("provider-a", "reasoningEffort: low", "Bash", "printf ok", "timeout: 20")) assertTrue(visible, display.parameterText.contains(visible))
        for (hidden in listOf("private-command", "private-unknown", "private-env")) assertFalse(display.copyText.contains(hidden))
    }

    @Test fun persistedImagesAndBrowserScreenshotPathsStayWithTheirOwnCall() {
        for (name in listOf("viewImage", "generateImage", "virtualDisplay", "task", "deviceScreenshot", "deviceVisualDiff", "deviceUiTest")) {
            val msg = AgentUIMessage(name, MessageRole.TOOL, "result", toolName = name, toolArgs = "{}",
                attachments = listOf(AgentAttachment("a.png", "/work/a.png", "/private/cache/a.png", "image/png", 4, true)))
            assertEquals("/private/cache/a.png", buildToolPreviewTargets(listOf(msg), emptyList(), emptyList()).single().imagePath)
            assertNull(target(name, content = """{"filePath":"/work/guess.png"}""", stage = ToolPreviewStage.COMPLETED).imagePath)
        }
        val shot = target("browser", """{"action":"screenshot","tabId":"tab-1"}""",
            """{"status":"success","data":{"status":"captured","filePath":"/work/own.png"}}""", ToolPreviewStage.COMPLETED)
        assertEquals("/work/own.png", browserScreenshotPath(shot))
        assertNull(browserScreenshotPath(shot.copy(stage = ToolPreviewStage.RUNNING)))
        assertNull(browserScreenshotPath(shot.copy(stage = ToolPreviewStage.FAILED)))
        assertNull(browserScreenshotPath(shot.copy(arguments = """{"action":"click"}""")))
    }

    @Test fun browserFramesRequireAnExecutedSafeCallAndExplicitExistingTabRouting() {
        val tool = target("browser", """{"action":"click","tabId":"tab-7"}""")
        assertEquals("tab-7", browserPreviewTabId(tool))
        for (args in listOf("{}", """{"action":"click"}""", """{"action":"getText","tabId":"tab-7"}""",
            """{"action":"fill","tabId":"tab-7","selector":"#password","value":"hidden"}""")) assertNull(browserPreviewTabId(tool.copy(arguments = args)))
        assertNull(browserPreviewTabId(tool.copy(stage = ToolPreviewStage.PREPARING)))
        assertNull(browserPreviewTabId(tool.copy(stage = ToolPreviewStage.COMPLETED)))
    }

    @Test fun samplingBoundsThumbnailAndDetailsIndependently() {
        assertEquals(1, previewImageSampleSize(100, 200, 480))
        assertEquals(64, previewImageSampleSize(8_000, 16_000, 480))
        assertEquals(8, previewImageSampleSize(8_000, 16_000, 2048))
        assertTrue(previewImageSampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 480) > 1)
    }

    @Test fun partialArgsDoNotSearchUnknownNestedObjectsForPublicFields() {
        val display = buildToolPreviewDisplay(target("mcp__new", """{"unknown":{"query":"must-not-dump"},"action":"inspect"""))
        assertFalse(display.parameterText.contains("must-not-dump"))
        assertTrue("Public partial fields: ${display.parameterText}", display.parameterText.contains("inspect"))
        val safe = safePreviewArgs(target("mcp__new", """{"query":{"custom":"must-not-dump","query":"visible"}}"""))
        assertFalse(safe.toString().contains("must-not-dump"))
        assertTrue(safe.toString().contains("visible"))
        assertNotNull(Json.parseToJsonElement(safe.toString()) as? JsonObject)
    }
}
