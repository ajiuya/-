package com.aicode.feature.agent.domain.tool

import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.apkanalysis.domain.ApkTool
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ToolSelectionTest {
    private class Stub(override val name: String) : AgentTool() {
        override val parameters = emptyMap<String, ToolParameter>()
        override val description = "Example $name"
        override suspend fun execute(args: Map<String, JsonElement>) = ToolResult.Success(JsonPrimitive(true))
    }
    private val basic = listOf("readFile", "editFile", "Bash", "mcp__demo__query", "plugin__demo__read")
    private val all = listOf(LoadToolsTool()) + (basic + ProjectTool.ids + ApkTool.ids + engineeringReads + engineeringWrites +
        "runTests" + DeviceToolsCatalog.names).map(::Stub)
    private val registry = ToolRegistry().apply { all.forEach { register(it.name, it) } }
    private fun args(vararg names: String) = mapOf("groups" to JsonArray(names.map(::JsonPrimitive)))
    private fun ToolSelection.names() = offered.map { it.name }

    @Test fun simultaneousTurnsKeepCatalogsSeparateAndResetOnNewInput() = runBlocking {
        (0 until 32).map { index -> async(Dispatchers.Default) {
            val selected = ToolSelection(all, "hello")
            val test = index % 2 == 0
            selected.activate(args(if (test) "test" else "git"))
            assertEquals(test, "runTests" in selected.names())
            assertEquals(!test, "gitStatus" in selected.names())
            assertEquals(listOf("loadTools") + basic, ToolSelection(all, "hello").names())
        } }.awaitAll()
        Unit
    }

    @Test fun loadingIsTurnLocalAndNeverMutatesAnOfferedBatch() = runBlocking {
        val a = ToolSelection(all, "hello")
        val b = ToolSelection(all, "hello")
        val batch = a.offered
        assertEquals(listOf("loadTools") + basic, a.names())
        assertNull(registry.forInvocation("gitDiff", batch))
        val load = registry.forInvocation("loadTools", batch)!!
        assertTrue(load.execute(args("git", "test")) is ToolResult.Success)
        assertFalse("gitDiff" in a.names())
        a.activate(args("git", "test"))
        assertNotNull(registry.forInvocation("gitDiff", a.offered))
        assertNull(registry.forInvocation("gitDiff", batch))
        assertTrue("runTests" in a.names())
        assertFalse("runTests" in b.names())
        val names = a.names()
        a.activate(args("test"))
        assertEquals(names, a.names())
        registry.register("gitDiff", Stub("gitDiff"))
        assertNull(registry.forInvocation("gitDiff", a.offered))
    }

    @Test fun filteredRolesCanNeverDiscoverOrActivateUnlistedTools() = runBlocking {
        val selection = ToolSelection(all.filter { it.name in setOf("loadTools", "gitStatus", "readFile") }, "hello")
        val load = selection.offered.first()
        assertFalse(load.description.contains("gitDiff"))
        assertTrue(load.execute(args("test")) is ToolResult.Error)
        selection.activate(args("git", "test"))
        assertFalse("gitStatus" in selection.names())
        selection.activate(args("git"))
        assertNull(registry.forInvocation("gitDiff", selection.offered))
        assertTrue("gitStatus" in selection.names())
        val subset = all.filter { it.name in setOf("readFile", "gitDiff") }
        assertEquals(subset, ToolSelection(subset, "hello").offered)
    }

    @Test fun continuationRetainsLoadedGroupsButNotReplacedToolsOrNewPermissions() {
        val initial = ToolSelection(all, "hello")
        initial.activate(args("git"))
        registry.register("gitDiff", Stub("gitDiff"))
        val next = initial.forContinuation(registry)
        assertTrue("gitStatus" in next.names())
        assertFalse("gitDiff" in next.names())
        assertFalse("runTests" in next.names())
        assertNotNull(registry.forInvocation("loadTools", next.offered))
        registry.register("loadTools", LoadToolsTool())
        val withoutLoader = next.forContinuation(registry)
        assertFalse("loadTools" in withoutLoader.names())
        assertTrue("gitStatus" in withoutLoader.names())
        assertFalse("runTests" in withoutLoader.names())
        assertFalse("gitStatus" in ToolSelection(all, "hello").names())
    }

    @Test fun packageAndRuntimeReportHintsLoadTheApkGroupWithoutSourceAliases() {
        val expected = ToolSelection(all, "hello").apply { activate(args("apk")) }.names()
        assertEquals(ApkTool.ids, expected.toSet() - basic - "loadTools")
        for (request in listOf("分析安装包 demo.apk", "解读AAB模块", "查看 release.aab 交付方式", "Android App Bundle",
            "sample.apks", "应用.xapk", "检查Perfetto事件", "launch.pftrace", "startup.perfetto-trace", "Chrome trace JSON",
            "tombstone", "ART thread dump", "dumpsys meminfo", "Android meminfo", "用 APKROOMSCHEMA 看表") + ApkTool.ids) {
            assertEquals(request, expected, ToolSelection(all, request).names())
        }
    }

    @Test fun deviceHintsAndNamesAreIndependentOfStaticAnalysis() {
        val expected = ToolSelection(all, "hello").apply { activate(args("device")) }.names()
        assertEquals(DeviceToolsCatalog.names, expected.toSet() - basic - "loadTools")
        for (request in listOf("真机调试", "检查设备界面", "读取控件层级", "设备截图", "手机截图", "运行 Android UI test",
            "physical Android device", "device screenshot") + DeviceToolsCatalog.names) {
            assertEquals(request, expected, ToolSelection(all, request).names())
        }
        for (request in listOf("APK 静态分析", "反编译 demo.apk", "分析 crash.log", "Android SDK", "Compose UI", "test report")) {
            assertTrue(request, ToolSelection(all, request).names().none { it in DeviceToolsCatalog.names })
        }
    }

    @Test fun loadingDeviceOnlyAffectsTheNextRequestAndNeverAddsUnlistedTools() = runBlocking {
        val limited = all.filter { it.name in setOf("loadTools", "readFile", "deviceInfo") }
        val selection = ToolSelection(limited, "hello")
        val batch = selection.offered
        val load = registry.forInvocation("loadTools", batch)!!
        assertTrue(load.description.contains("device=deviceInfo"))
        assertFalse(load.description.contains("deviceAction"))
        assertTrue(load.execute(args("device")) is ToolResult.Success)
        assertNull(registry.forInvocation("deviceInfo", selection.offered))
        selection.activate(args("device"))
        assertNull(registry.forInvocation("deviceInfo", batch))
        assertNotNull(registry.forInvocation("deviceInfo", selection.offered))
        assertNull(registry.forInvocation("deviceAction", selection.offered))
        assertEquals(selection.names(), selection.forContinuation(registry).names())
        val unavailable = ToolSelection(all.filterNot { it.name in DeviceToolsCatalog.names }, "真机调试")
        assertFalse(unavailable.offered.first().description.contains("device="))
        assertTrue(unavailable.offered.first().execute(args("device")) is ToolResult.Error)
    }

    @Test fun sourceQueriesRemainIndependentOfApkStudyTools() {
        for (request in listOf("用composeTree读取源码", "roomSchema 查看表", "Compose tree in Home.kt", "Room migrations", "检查 ANR 日志")) {
            val offered = ToolSelection(all, request).names()
            assertTrue(request, "composeTree" in offered && "roomSchema" in offered)
            assertTrue(request, offered.none { it in ApkTool.ids })
        }
        for (request in listOf("Kotlin 协程", "看启动流程", "trace.json", "bundle.js", "AABuilder", "PerfettoConfig", "cat /proc/meminfo")) {
            assertTrue(request, ToolSelection(all, request).names().none { it in ApkTool.ids })
        }
        val mixed = ToolSelection(all, "对比 apkComposeTree 与 composeTree").names()
        assertTrue("apkComposeTree" in mixed && "composeTree" in mixed)
    }

    @Test fun studyHintsAndExplicitLoadingStayInsideTheRoleCatalog() {
        val allowed = all.filter { it.name in setOf("loadTools", "apkBundle", "composeTree", "readFile") }
        val selection = ToolSelection(allowed, "分析 release.aab")
        assertEquals(setOf("loadTools", "apkBundle", "readFile"), selection.names().toSet())
        assertFalse(selection.offered.first().description.contains("apkPerformanceTrace"))
        selection.activate(args("apk"))
        assertEquals(selection.names(), selection.forContinuation(registry).names())
        assertFalse("apkPerformanceTrace" in selection.names())
    }

    @Test fun allGroupsAreDiscoverableAndIntentLoadsOnlyTheNeededSchemas() {
        val selection = ToolSelection(all, "查看 Git 差异")
        assertTrue("gitDiff" in selection.names())
        assertFalse("apkInfo" in selection.names())
        selection.activate(args("code", "apk", "android", "test", "edit", "device"))
        assertEquals(all.map { it.name }, selection.names())
        val explicit = ToolSelection(all, "用 roomSchema 看下数据库")
        assertTrue("roomSchema" in explicit.names())
        assertFalse("runTests" in explicit.names())
    }
}
