package com.aicode.feature.agent.domain.tool

import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.apkanalysis.domain.ApkTool
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val engineeringWrites = setOf("batchEdit", "structuredEdit", "renameSymbol")
internal val engineeringReads = setOf("gitStatus", "gitDiff", "androidEnv", "testSelector", "verifyChanges", "symbolIndex", "composeTree", "roomSchema")

internal val engineeringReadIds = engineeringReads.map { it.lowercase() }.toSet()
internal val engineeringWriteIds = engineeringWrites.map { it.lowercase() }.toSet()
internal val deviceToolsById = DeviceToolsCatalog.names.associateBy { it.lowercase() }

private val groups = linkedMapOf(
    "git" to setOf("gitStatus", "gitDiff"),
    "android" to setOf("androidEnv", "composeTree", "roomSchema", "resourceTrace", "androidCrash"),
    "apk" to ApkTool.ids,
    "device" to DeviceToolsCatalog.names,
    "edit" to engineeringWrites,
    "test" to setOf("testSelector", "runTests", "verifyChanges", "testReport", "buildDiagnostics", "gradleInsight"),
    "code" to (ProjectTool.ids - setOf("resourceTrace", "androidCrash", "testReport", "buildDiagnostics", "gradleInsight") + "symbolIndex"),
)
private val groupOf = groups.flatMap { (group, tools) -> tools.map { it to group } }.toMap()
private val packagedAndroidTools = Regex("(?i)${ApkTool.COMPOSE_TREE.id}|${ApkTool.ROOM_SCHEMA.id}")
private val hints = mapOf(
    "git" to Regex("(?i)\\bgit\\b|暂存|未提交|工作区差异"),
    "android" to Regex("(?i)\\b(?:compose|room|android sdk|ndk|anr)\\b|资源引用|崩溃日志|安卓环境"),
    "apk" to Regex(
        """(?i)(?<![a-z0-9_])(?:apks?|xapk|aab|smali|dex|android\s+app\s+bundle|perfetto|pftrace|""" +
            """chrome\s+trace|tombstone|art\s+thread\s+dump|(?:android|dumpsys)\s+meminfo)(?![a-z0-9_])|安装包分析|反编译""",
    ),
    "device" to Regex(
        """(?i)真机|(?:设备|手机)(?:界面|截图|调试)|控件层级|(?<![a-z0-9_])(?:android\s+ui\s+tests?|""" +
            """(?:real|physical)\s+(?:android\s+)?device|device\s+(?:screenshot|ui\s+tree))(?![a-z0-9_])""",
    ),
    "edit" to Regex("(?i)\\brename\\b|重命名|批量修改|跨文件替换|结构化编辑"),
    "test" to Regex("(?i)\\b(?:junit|gradle|gradlew)\\b|单测|运行测试|测试报告|编译错误|构建失败"),
    "code" to Regex("调用链|调用关系|函数定义|查找引用|影响范围|相似代码|符号索引|项目结构"),
)

internal class LoadToolsTool(
    internal val origin: LoadToolsTool? = null,
    private val catalog: Map<String, Set<String>> = emptyMap(),
) : AgentTool() {
    override val name = "loadTools"
    override val capabilities = emptySet<ToolCapability>()
    override val description = "Enable tool groups for later requests in this turn. No tool runs. Wait for the next request. " +
        catalog.entries.joinToString(". ") { (group, names) -> "$group=${names.joinToString(",")}" }
    override val parameters = mapOf("groups" to ToolParameter("groups", ParameterType.ARRAY, "One or more available groups.",
        itemsSchema = mapOf("type" to "string", "enum" to catalog.keys.ifEmpty { groups.keys }.toList())))

    fun selection(args: Map<String, JsonElement>): Set<String>? {
        val array = args["groups"] as? JsonArray ?: return null
        if (args.size != 1 || array.size !in 1..catalog.size) return null
        val names = array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null }
        return names.toSet().takeIf { it.size == names.size && catalog.keys.containsAll(names) }
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val selected = selection(args) ?: return ToolResult.Error("Choose groups from the available catalog.", "INVALID_TOOL_GROUP")
        return ToolResult.Success(buildJsonObject {
            put("availableNextRequest", JsonArray(selected.flatMap { catalog.getValue(it) }.map(::JsonPrimitive)))
        })
    }
}

internal class ToolSelection(private val allowed: List<AgentTool>, request: String) {
    private val permitted = allowed.map { it.name }.toSet()
    private val catalog = groups.mapValues { (_, names) -> names.intersect(permitted) }.filterValues { it.isNotEmpty() }
    private val loader = allowed.filterIsInstance<LoadToolsTool>().singleOrNull()?.let { LoadToolsTool(it, catalog) }
    private val enabled = mutableSetOf<String>()
    var offered: List<AgentTool> = allowed
        private set

    init {
        if (loader != null) {
            val input = request.take(8192)
            for ((key, names) in catalog) {
                val text = if (key == "android") packagedAndroidTools.replace(input, " ") else input
                if (names.any { text.contains(it, ignoreCase = true) } || hints.getValue(key).containsMatchIn(text)) enabled.add(key)
            }
            refresh()
        }
    }

    fun activate(args: Map<String, JsonElement>) {
        val selected = loader?.selection(args) ?: return
        if (enabled.addAll(selected)) refresh()
    }

    fun forContinuation(registry: ToolRegistry): ToolSelection {
        val current = allowed.filter { registry.getTool(it.name) === it }
        // Losing the loader must not turn previously hidden tools into standalone offers.
        if (loader != null && current.none { it === loader.origin }) {
            return ToolSelection(current.filter { it in offered }, "")
        }
        return ToolSelection(current, "").also { next ->
            if (next.enabled.addAll(enabled.intersect(next.catalog.keys))) next.refresh()
        }
    }

    private fun refresh() {
        offered = allowed.mapNotNull { tool ->
            val group = groupOf[tool.name]
            when {
                tool is LoadToolsTool -> loader?.takeIf { catalog.isNotEmpty() }
                group == null || group in enabled -> tool
                else -> null
            }
        }
    }
}
