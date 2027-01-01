package com.aicode.feature.agent.presentation.preview

import com.aicode.feature.apkanalysis.domain.ApkTool
import java.util.Locale

internal data class ToolPreviewProfile(val family: String, val fields: Set<String>)
private fun profile(family: String, vararg fields: String) = ToolPreviewProfile(family, fields.toSet())

private val apkStudyPreviewFields = setOf(
    "query", "className", "memberName", "descriptor", "depth", "entry", "resourceId",
    "locale", "density", "sdk", "night", "orientation", "smallestWidthDp",
    "sourceLine", "sourceColumn", "dexLimit", "startDex", "startCandidate",
)

internal val toolPreviewProfiles: Map<String, ToolPreviewProfile> = linkedMapOf(
    "readFile" to profile("files", "path", "file", "filePath", "start_line", "end_line"),
    "apkInfo" to profile("files", "path", "section", "query", "offset", "limit"),
    "apkResources" to profile("files", "path", "section", "query", "offset", "limit"),
    "apkDex" to profile("files", "path", "section", "query", "dex", "className", "methodIndex", "offset", "limit"),
    "apkDecompile" to profile("files", "path", "section", "dex", "className", "methodIndex", "offset", "limit"),
    "apkControlFlow" to profile("files", "path", "section", "dex", "className", "methodIndex", "offset", "limit"),
    "apkDataFlow" to profile("files", "path", "section", "dex", "className", "methodIndex", "register", "address", "offset", "limit"),
    "apkUiTrace" to profile("files", "path", "section", "query", "resourceId", "startDex", "offset", "limit"),
    "apkComponentGraph" to profile("files", "path", "section", "query", "startDex", "offset", "limit"),
    "apkDependencyGraph" to profile("files", "path", "section", "query", "startDex", "offset", "limit"),
    "apkCrashTrace" to profile("files", "path", "section", "startDex", "offset", "limit"),
    "apkAssetPreview" to profile("files", "path", "section", "entry", "offset", "limit"),
    "apkReport" to profile("files", "path", "section"),
    "apkRetrace" to profile("files", "path", "section", "className", "memberName", "offset", "limit"),
    "apkResourceValues" to profile("files", "path", "section", "resourceId", "query", "offset", "limit"),
    "apkSdkDetect" to profile("files", "path", "section", "query", "dex", "startDex", "offset", "limit"),
    "apkVerify" to profile("files", "path", "section"),
    "apkSplit" to profile("files", "path", "splitPaths", "offset", "limit"),
    "apkSmali" to profile("files", "path", "dex", "className", "methodIndex", "offset", "limit"),
    "apkXref" to profile("files", "path", "section", "dex", "className", "memberName", "descriptor", "startDex", "offset", "limit"),
    "apkXml" to profile("files", "path", "entry", "offset", "limit"),
    "apkResourceRef" to profile("files", "path", "resourceId", "section", "entry", "dex", "offset", "limit"),
    "apkDiff" to profile("files", "path", "basePath", "section", "query", "offset", "limit"),
    "apkSizeDiff" to profile("files", "path", "basePath", "section", "query", "offset", "limit"),
    "apkMethodDiff" to profile("files", "path", "basePath", "className", "memberName", "descriptor", "section", "query", "offset", "limit"),
    "apkStrings" to profile("files", "path", "section", "query", "alsoQuery", "context", "dex", "startDex", "offset", "limit"),
    "apkFind" to profile("files", "path", "section", "query", "alsoQuery", "dex", "startDex", "offset", "limit"),
    "apkCallGraph" to profile("files", "path", "section", "dex", "className", "memberName", "descriptor", "targetClassName", "targetMemberName", "targetDescriptor", "depth", "packagePrefix", "offset", "limit"),
    "apkClassTree" to profile("files", "path", "section", "dex", "className", "depth", "packagePrefix", "offset", "limit"),
    "apkNative" to profile("files", "path", "entry", "section", "query", "offset", "limit"),
    "codeOutline" to profile("files", "path", "offset", "limit"),
    "findDefinition" to profile("files", "path", "symbol", "language", "offset", "limit"),
    "findReferences" to profile("files", "path", "symbol", "language", "offset", "limit"),
    "buildDiagnostics" to profile("files", "path", "history_id", "offset", "limit"),
    "androidCrash" to profile("files", "path", "offset", "limit"),
    "projectMap" to profile("files", "path", "offset", "limit"),
    "codeContext" to profile("files", "path", "symbol", "target", "line", "language", "offset", "limit"),
    "callHierarchy" to profile("files", "path", "symbol", "direction", "depth", "language", "offset", "limit"),
    "changeImpact" to profile("files", "path", "symbol", "depth", "language", "offset", "limit"),
    "findSimilarCode" to profile("files", "path", "symbol", "target", "line", "language", "offset", "limit"),
    "gradleInsight" to profile("files", "path", "query", "offset", "limit"),
    "resourceTrace" to profile("files", "path", "resource", "offset", "limit"),
    "testReport" to profile("files", "path", "offset", "limit"),
    "loadTools" to profile("skills", "groups"),
    "gitStatus" to profile("files", "offset", "limit"),
    "gitDiff" to profile("files", "path", "staged", "hunk", "offset", "limit"),
    "androidEnv" to profile("files", "path"),
    "testSelector" to profile("files", "path", "paths", "offset", "limit"),
    "runTests" to profile("commands", "task", "tests", "timeout"),
    "verifyChanges" to profile("files", "paths", "buildLog", "testReport"),
    "batchEdit" to profile("edits", "apply", "edits", "path", "replace_all"),
    "structuredEdit" to profile("edits", "path", "apply", "fields"),
    "renameSymbol" to profile("edits", "path", "line", "symbol", "newName", "apply"),
    "symbolIndex" to profile("files", "path", "symbol", "offset", "limit"),
    "composeTree" to profile("files", "path", "symbol", "depth", "offset", "limit"),
    "roomSchema" to profile("files", "path", "symbol", "offset", "limit"),
    "sendFile" to profile("files", "paths", "names", "path", "file", "filePath", "caption"),
    "viewImage" to profile("images", "images", "id", "prompt", "detail"),
    "writeFile" to profile("edits", "path", "file", "filePath", "content", "overwrite"),
    "editFile" to profile("edits", "path", "file", "filePath", "functionName", "functionLine", "edits", "old_string", "new_string", "replace_all"),
    "generateImage" to profile("images", "prompt", "size", "n", "quality", "background", "moderation", "style", "output_format", "output_path"),
    "Bash" to profile("commands", "command", "cmd", "script", "timeout", "elevate"),
    "Shizuku" to profile("commands", "command", "cmd", "script", "timeout"),
    "Root" to profile("commands", "command", "cmd", "script", "timeout", "elevate"),
    "terminal" to profile("commands", "action", "command", "title", "tab_id", "tab_ids", "input", "key", "submit", "filter", "notify", "elevate"),
    "list" to profile("files", "args"),
    "search" to profile("files", "args", "query", "path"),
    "history" to profile("memory", "action", "query", "limit", "cursor", "message_id", "tool_call_id", "body_offset", "body_limit", "expected_version"),
    "chatHistory" to profile("memory", "action", "query", "role", "limit", "cursor", "message_id", "body_offset", "body_limit"),
    "loadSkill" to profile("skills", "skill_name"),
    "askUserQuestion" to profile("questions", "questions", "question", "header", "options", "label", "description", "multiSelect"),
    "manageMcp" to profile("mcp", "action", "server_name", "command", "args", "url", "scope"),
    "websearch" to profile("web", "query", "queries"),
    "webfetch" to profile("web", "url", "format"),
    "media" to profile("media", "action", "mode", "src", "title", "items", "name", "url", "kind", "api", "query", "root", "referer"),
    "mediasearch" to profile("media", "query", "queries", "sources", "limit", "title"),
    "mediacatalog" to profile("media", "api", "query", "episodes", "name", "title", "url", "kind", "referer"),
    "videosearch" to profile("media", "action", "query", "sources", "source", "id", "page", "limit", "title"),
    "goalStatus" to profile("goal", "action", "reason"),
    "todo" to profile("todo", "items", "subject", "description", "id", "content", "status", "priority"),
    "memory" to profile("memory", "action", "name", "scope", "description", "content", "edits", "old_string", "new_string", "replace_all", "query", "project_root", "project_id", "entry_id", "revision", "aliases", "limit", "offset", "body_offset", "body_limit", "expected_version", "replace_oversize"),
    "task" to profile("tasks", "action", "id", "description", "prompt", "agent", "tier", "tasks", "message"),
    "messageParent" to profile("tasks", "message"),
    "browser" to profile("browser", "action", "url", "tabId", "tab_id", "selector", "ref", "text", "value", "script", "key", "direction", "path", "timeout", "waitUntil", "x", "y", "accept", "level", "clear", "condition", "maxDepth"),
    "deviceSession" to profile("device", "action", "packageName"),
    "deviceInfo" to profile("device"),
    "deviceApps" to profile("device", "packageName"),
    "deviceScreenshot" to profile("device"),
    "deviceUiTree" to profile("device"),
    "deviceAction" to profile("device", "action", "observationId", "nodeId"),
    "deviceWait" to profile("device", "resourceId", "condition", "timeoutMs"),
    "deviceInstall" to profile("device", "action", "path", "installId"),
    "deviceLaunch" to profile("device"),
    "deviceLogcat" to profile("device", "limit"),
    "deviceCrashTrace" to profile("device"),
    "devicePerformance" to profile("device"),
    "deviceUiTest" to profile("device", "steps"),
    "deviceVisualDiff" to profile("device", "beforeId", "afterId", "channelThreshold"),
    "virtualDisplay" to profile("device", "action", "displayId", "include_screenshot", "packageName", "uri", "observation_id", "node_id", "x", "y", "x1", "y1", "x2", "y2", "durationMs", "direction", "text", "key"),
    "ffmpeg" to profile("media", "action", "input", "output", "customArgs", "startTime", "duration", "crf", "preset", "width", "timeout"),
    "scheduleTask" to profile("schedule", "action", "taskId", "label", "prompt", "hour", "minute", "repeat", "days", "afterMinutes", "intervalMinutes", "maxRuns", "afterTask", "startDate", "endDate", "targetSession", "targetSessionId", "targetMessageId", "providerId", "modelId", "reasoningEffort", "prefillToolCall", "enabled", "confirmRunNow"),
).apply {
    for (tool in ApkTool.entries) {
        val fields = tool.studyFields ?: continue
        val summary = setOf("path", "section", "offset", "limit") + fields.intersect(apkStudyPreviewFields)
        put(tool.id, ToolPreviewProfile("files", summary))
    }
}
private val unknownProfile = profile("other", "action", "path", "file", "filePath", "query", "command", "cmd", "script", "url", "tab_id", "tabId", "selector", "filter", "direction", "packageName")
internal fun toolPreviewProfileOf(name: String): ToolPreviewProfile =
    toolPreviewProfiles.entries.firstOrNull { it.key.equals(name.trim(), true) }?.value ?: unknownProfile

private val browserFrameActions = setOf(
    "navigate", "newtab", "click", "fill", "select", "hover", "press", "evaluate", "wait",
    "back", "forward", "goback", "goforward", "reload", "scroll", "selecttab",
)
internal fun wantsBrowserFrames(arguments: String): Boolean {
    val action = previewTopLevelString(arguments, "action")?.trim()?.lowercase(Locale.ROOT)
    return action.isNullOrEmpty() || action in browserFrameActions
}
internal fun producesBrowserScreenshot(arguments: String): Boolean =
    previewTopLevelString(arguments, "action").equals("screenshot", true)
